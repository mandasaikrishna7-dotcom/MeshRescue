package com.meshrescue.app.communication.discovery

import com.meshrescue.app.communication.bluetooth.BleAdvertisementCodec
import com.meshrescue.app.communication.bluetooth.BleAdvertisementPayload
import com.meshrescue.app.communication.bluetooth.BleProtocolConstants
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PreAuthTieBreakDecision {
  INITIATE_IMMEDIATELY,
  WAIT_BEFORE_INITIATE,
  EQUAL_TAG_JITTER_AND_ROTATE,
}

data class PreAuthTieBreakResult(
  val decision: PreAuthTieBreakDecision,
  val delayMs: Long,
)

/**
 * Thread-safe pure Kotlin peer discovery registry managing BLE advertisement sightings,
 * bounded peer capacity, expiry/pruning, exponential failure backoff with retry saturation,
 * cooldowns, and deterministic connection tie-breaking.
 *
 * Capacity & eviction policy:
 * - Registry size is bounded by [maxPeers] (default [DEFAULT_MAX_PEERS]).
 * - Updating an already-tracked [MeshPeer.peerAddress] never triggers eviction.
 * - Inserting a new address when `size >= maxPeers` deterministically evicts one lowest-retention
 *   peer: stale peers (`age >= evictionStaleAgeMs`) first, then unverified peers before
 *   cryptographically verified peers ([MeshPeer.verifiedPeerDeviceId]), never-synced before
 *   previously synced ([MeshPeer.lastSyncCompletedAtMs]), oldest [MeshPeer.lastSeenAtMs], weakest
 *   [MeshPeer.rssi], oldest [MeshPeer.firstSeenAtMs], and lexicographically smallest `peerAddress`.
 * - Unauthenticated advertisement hints (`hasCritical`, `isVerifiedResponder`, etc.) never grant
 *   eviction protection or trust.
 */
class PeerDiscoveryManager(
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val random: SecureRandom = SecureRandom(),
  private val connectionBackoffJitterProvider: () -> Long = { random.nextInt(MAX_BACKOFF_JITTER_MS + 1).toLong() },
  private val equalTagJitterProvider: () -> Long = {
    EQUAL_TAG_MIN_JITTER_MS + random.nextInt((EQUAL_TAG_MAX_JITTER_MS - EQUAL_TAG_MIN_JITTER_MS + 1).toInt()).toLong()
  },
  private val maxPeers: Int = DEFAULT_MAX_PEERS,
  private val evictionStaleAgeMs: Long = DEFAULT_PEER_STALE_AGE_MS,
) {
  init {
    require(maxPeers >= 1) { "maxPeers must be >= 1, was $maxPeers" }
    require(evictionStaleAgeMs >= 1L) { "evictionStaleAgeMs must be >= 1, was $evictionStaleAgeMs" }
  }

  private val lock = Any()
  private val peerMap = LinkedHashMap<String, MeshPeer>()
  private val _peers = MutableStateFlow<List<MeshPeer>>(emptyList())
  val peers: StateFlow<List<MeshPeer>> = _peers.asStateFlow()

  fun onRawServiceDataSeen(
    peerAddress: String,
    rssi: Int,
    serviceData: ByteArray,
  ): BleAdvertisementPayload? {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    val decoded =
      try {
        BleAdvertisementCodec.decodeServiceData(serviceData)
      } catch (_: IllegalArgumentException) {
        return null
      }
    onAdvertisementSeen(peerAddress, rssi, decoded)
    return decoded
  }

  fun onAdvertisementSeen(
    peerAddress: String,
    rssi: Int,
    hints: BleAdvertisementPayload,
  ): MeshPeer {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    return synchronized(lock) {
      val now = clockMs()
      val existing = peerMap[peerAddress]
      val updated =
        if (existing == null) {
          if (peerMap.size >= maxPeers) {
            evictOneForNewPeerLocked(now)
          }
          MeshPeer(
            peerAddress = peerAddress,
            unauthenticatedHints = hints,
            rssi = rssi,
            firstSeenAtMs = now,
            lastSeenAtMs = now,
          )
        } else {
          // Only post-sync cooldown can be waived if unauthenticated hasCritical flips false -> true;
          // failure/auth cooldown penalties remain enforced.
          val clearedSyncCooldown =
            if (!existing.unauthenticatedHints.hasCritical && hints.hasCritical) {
              0L
            } else {
              existing.syncCooldownUntilMs
            }
          existing.copy(
            unauthenticatedHints = hints,
            rssi = rssi,
            lastSeenAtMs = now,
            syncCooldownUntilMs = clearedSyncCooldown,
          )
        }
      peerMap[peerAddress] = updated
      publishSnapshotLocked(now)
      updated
    }
  }

  fun recordConnectionFailure(peerAddress: String): MeshPeer? {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    return synchronized(lock) {
      val existing = peerMap[peerAddress] ?: return null
      val now = clockMs()
      val sanitizedRetryCount = existing.retryCount.coerceAtLeast(0)
      val baseBackoff = CONNECTION_BACKOFF_STEPS_MS[minOf(sanitizedRetryCount, CONNECTION_BACKOFF_STEPS_MS.lastIndex)]
      val jitter = connectionBackoffJitterProvider().coerceIn(0L, MAX_BACKOFF_JITTER_MS.toLong())
      val updated =
        existing.copy(
          retryCount = nextSaturatedRetryCount(sanitizedRetryCount),
          failureCooldownUntilMs = maxOf(existing.failureCooldownUntilMs, now + baseBackoff + jitter),
        )
      peerMap[peerAddress] = updated
      publishSnapshotLocked(now)
      updated
    }
  }

  fun recordAuthFailure(peerAddress: String): MeshPeer? {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    return synchronized(lock) {
      val existing = peerMap[peerAddress] ?: return null
      val now = clockMs()
      val updated =
        existing.copy(
          retryCount = nextSaturatedRetryCount(existing.retryCount),
          failureCooldownUntilMs =
            maxOf(existing.failureCooldownUntilMs, now + BleProtocolConstants.PEER_FAILURE_COOLDOWN_MS),
        )
      peerMap[peerAddress] = updated
      publishSnapshotLocked(now)
      updated
    }
  }

  fun recordSyncSuccess(
    peerAddress: String,
    verifiedPeerDeviceId: String? = null,
  ): MeshPeer? {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    if (verifiedPeerDeviceId != null) {
      require(verifiedPeerDeviceId.isNotBlank()) { "verifiedPeerDeviceId must not be blank" }
    }
    return synchronized(lock) {
      val existing = peerMap[peerAddress] ?: return null
      val now = clockMs()
      val updated =
        existing.copy(
          verifiedPeerDeviceId = verifiedPeerDeviceId ?: existing.verifiedPeerDeviceId,
          retryCount = 0,
          failureCooldownUntilMs = 0L,
          syncCooldownUntilMs = now + BleProtocolConstants.POST_SYNC_COOLDOWN_MS,
          lastSyncCompletedAtMs = now,
        )
      peerMap[peerAddress] = updated
      publishSnapshotLocked(now)
      updated
    }
  }

  fun bindVerifiedIdentity(
    peerAddress: String,
    verifiedPeerDeviceId: String,
  ): MeshPeer? {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    require(verifiedPeerDeviceId.isNotBlank()) { "verifiedPeerDeviceId must not be blank" }
    return synchronized(lock) {
      val existing = peerMap[peerAddress] ?: return null
      val updated = existing.copy(verifiedPeerDeviceId = verifiedPeerDeviceId)
      peerMap[peerAddress] = updated
      publishSnapshotLocked(clockMs())
      updated
    }
  }

  fun getPeer(peerAddress: String): MeshPeer? {
    require(peerAddress.isNotBlank()) { "peerAddress must not be blank" }
    return synchronized(lock) { peerMap[peerAddress] }
  }

  fun getEligiblePeersForConnection(): List<MeshPeer> =
    synchronized(lock) {
      val now = clockMs()
      peerMap.values
        .filter { !it.isInCooldown(now) }
        .sortedWith(SCHEDULING_COMPARATOR)
    }

  fun pruneExpiredPeers(maxStaleAgeMs: Long = DEFAULT_PEER_STALE_AGE_MS): Int {
    require(maxStaleAgeMs >= 1L) { "maxStaleAgeMs must be >= 1" }
    return synchronized(lock) {
      val now = clockMs()
      var removed = 0
      val iterator = peerMap.entries.iterator()
      while (iterator.hasNext()) {
        val entry = iterator.next()
        if ((now - entry.value.lastSeenAtMs) >= maxStaleAgeMs) {
          iterator.remove()
          removed++
        }
      }
      if (removed > 0) {
        publishSnapshotLocked(now)
      }
      removed
    }
  }

  fun evaluatePreAuthTieBreak(
    localEphemeralTag: Int,
    remoteEphemeralTag: Int,
  ): PreAuthTieBreakResult {
    val localUnsigned = localEphemeralTag.toLong() and 0xFFFF_FFFFL
    val remoteUnsigned = remoteEphemeralTag.toLong() and 0xFFFF_FFFFL
    return when {
      localUnsigned < remoteUnsigned ->
        PreAuthTieBreakResult(PreAuthTieBreakDecision.INITIATE_IMMEDIATELY, delayMs = 0L)
      localUnsigned > remoteUnsigned ->
        PreAuthTieBreakResult(
          PreAuthTieBreakDecision.WAIT_BEFORE_INITIATE,
          delayMs = PRE_AUTH_TIE_BREAK_WAIT_MS,
        )
      else ->
        PreAuthTieBreakResult(
          PreAuthTieBreakDecision.EQUAL_TAG_JITTER_AND_ROTATE,
          delayMs = equalTagJitterProvider().coerceIn(EQUAL_TAG_MIN_JITTER_MS, EQUAL_TAG_MAX_JITTER_MS),
        )
    }
  }

  fun shouldKeepClientLinkPostAuth(
    localDeviceId: String,
    verifiedPeerDeviceId: String,
  ): Boolean {
    require(localDeviceId.isNotBlank() && verifiedPeerDeviceId.isNotBlank()) {
      "Device IDs must not be blank"
    }
    return localDeviceId < verifiedPeerDeviceId
  }

  fun clear() =
    synchronized(lock) {
      peerMap.clear()
      _peers.value = emptyList()
    }

  private fun evictOneForNewPeerLocked(nowMs: Long) {
    val candidate = peerMap.values.minWithOrNull(evictionComparator(nowMs)) ?: return
    peerMap.remove(candidate.peerAddress)
  }

  private fun evictionComparator(nowMs: Long): Comparator<MeshPeer> =
    compareByDescending<MeshPeer> { (nowMs - it.lastSeenAtMs) >= evictionStaleAgeMs }
      .thenBy { it.verifiedPeerDeviceId != null }
      .thenBy { it.lastSyncCompletedAtMs != null }
      .thenBy { it.lastSeenAtMs }
      .thenBy { it.rssi }
      .thenBy { it.firstSeenAtMs }
      .thenBy { it.peerAddress }

  private fun nextSaturatedRetryCount(currentRetryCount: Int): Int {
    val sanitized = currentRetryCount.coerceAtLeast(0)
    return if (sanitized >= MAX_RETRY_COUNT) MAX_RETRY_COUNT else sanitized + 1
  }

  private fun publishSnapshotLocked(nowMs: Long) {
    val sorted =
      peerMap.values.sortedWith(
        compareBy<MeshPeer> { it.isInCooldown(nowMs) }.then(SCHEDULING_COMPARATOR),
      )
    _peers.value = sorted
  }

  companion object {
    const val DEFAULT_MAX_PEERS = 256
    const val DEFAULT_PEER_STALE_AGE_MS = 180_000L
    const val MAX_RETRY_COUNT = 10
    const val PRE_AUTH_TIE_BREAK_WAIT_MS = 1_200L
    const val EQUAL_TAG_MIN_JITTER_MS = 300L
    const val EQUAL_TAG_MAX_JITTER_MS = 1_500L
    const val MAX_BACKOFF_JITTER_MS = 1_000
    val CONNECTION_BACKOFF_STEPS_MS = longArrayOf(5_000L, 15_000L, 45_000L, 120_000L)

    private val SCHEDULING_COMPARATOR =
      compareByDescending<MeshPeer> { it.unauthenticatedHints.hasCritical }
        .thenByDescending { it.rssi }
        .thenByDescending { it.lastSeenAtMs }
        .thenBy { it.peerAddress }
  }
}
