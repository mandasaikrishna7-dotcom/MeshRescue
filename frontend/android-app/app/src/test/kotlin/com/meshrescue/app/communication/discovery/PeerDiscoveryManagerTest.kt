package com.meshrescue.app.communication.discovery

import com.meshrescue.app.communication.bluetooth.BleAdPowerTier
import com.meshrescue.app.communication.bluetooth.BleAdvertisementCodec
import com.meshrescue.app.communication.bluetooth.BleAdvertisementPayload
import com.meshrescue.app.communication.bluetooth.BleProtocolConstants
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerDiscoveryManagerTest {

  @Test
  fun duplicateSightings_updateWithoutDuplicatingEntriesAndNeverGrantTrust() {
    var nowMs = 1_000L
    val manager = PeerDiscoveryManager(clockMs = { nowMs })

    val claimResponderBytes =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(
          hasCritical = false,
          isVerifiedResponder = true, // Spoofed/unauthenticated flag in ad
          hasInternetGateway = true,
          ephemeralNodeTag = 0x11223344,
          inventoryDigest32 = 0x55667788,
          wifiDirectReady = true,
          powerTier = BleAdPowerTier.ACTIVE_RELAY,
          queueCountBucket = 4,
        ),
      )

    val decoded = manager.onRawServiceDataSeen("AA:BB:CC:DD:EE:01", rssi = -72, serviceData = claimResponderBytes)
    assertNotNull(decoded)
    assertEquals(1, manager.peers.value.size)
    val first = manager.peers.value.single()
    // Ad flags never bind cryptographic identity or trust
    assertNull(first.verifiedPeerDeviceId)
    assertTrue(first.unauthenticatedHints.isVerifiedResponder)

    // Duplicate sighting from same address updates RSSI & timestamp in place
    nowMs = 5_000L
    val updatedBytes =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(
          hasCritical = true,
          isVerifiedResponder = false,
          ephemeralNodeTag = 0x11223345,
          inventoryDigest32 = 0x99AABBCC.toInt(),
          queueCountBucket = 5,
        ),
      )
    manager.onRawServiceDataSeen("AA:BB:CC:DD:EE:01", rssi = -54, serviceData = updatedBytes)
    assertEquals(1, manager.peers.value.size)
    val updated = manager.peers.value.single()
    assertEquals(1_000L, updated.firstSeenAtMs)
    assertEquals(5_000L, updated.lastSeenAtMs)
    assertEquals(-54, updated.rssi)
    assertEquals(0x11223345, updated.ephemeralTag)
    assertNull(updated.verifiedPeerDeviceId)

    // Malformed service data is rejected cleanly and does not pollute registry
    assertNull(manager.onRawServiceDataSeen("AA:BB:CC:DD:EE:02", rssi = -60, serviceData = byteArrayOf(0x10, 0x01)))
    assertEquals(1, manager.peers.value.size)
  }

  @Test
  fun backoffCooldownAndExpiry_behaveCorrectlyForFailuresSyncAndCriticalOverride() {
    var nowMs = 10_000L
    val manager =
      PeerDiscoveryManager(
        clockMs = { nowMs },
        connectionBackoffJitterProvider = { 250L },
      )
    val normalAd = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 10, hasCritical = false)
    val criticalAd = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 11, hasCritical = true)

    manager.onAdvertisementSeen("PEER_A", -65, normalAd)
    assertEquals(1, manager.getEligiblePeersForConnection().size)

    // Exponential backoff: 5s -> 15s -> 45s -> 120s (+ 250ms jitter)
    val fail1 = manager.recordConnectionFailure("PEER_A")!!
    assertEquals(1, fail1.retryCount)
    assertEquals(10_000L + 5_000L + 250L, fail1.failureCooldownUntilMs)
    assertTrue(manager.getEligiblePeersForConnection().isEmpty())

    // Spoofing hasCritical=true cannot bypass failure/auth penalty!
    nowMs += 1_000L
    manager.onAdvertisementSeen("PEER_A", -60, criticalAd)
    assertTrue(manager.getEligiblePeersForConnection().isEmpty())

    nowMs = 10_000L + 5_250L
    assertEquals(1, manager.getEligiblePeersForConnection().size)

    val fail2 = manager.recordConnectionFailure("PEER_A")!!
    assertEquals(2, fail2.retryCount)
    assertEquals(nowMs + 15_000L + 250L, fail2.failureCooldownUntilMs)

    // Explicit auth failure enforces 60s penalty
    val authFail = manager.recordAuthFailure("PEER_A")!!
    assertEquals(nowMs + BleProtocolConstants.PEER_FAILURE_COOLDOWN_MS, authFail.failureCooldownUntilMs)

    // Successful sync resets retryCount, clears failure cooldown, starts 45s post-sync cooldown
    nowMs += 60_000L
    val synced = manager.recordSyncSuccess("PEER_A", verifiedPeerDeviceId = "device-abc")!!
    assertEquals(0, synced.retryCount)
    assertEquals("device-abc", synced.verifiedPeerDeviceId)
    assertTrue(synced.isInCooldown(nowMs))
    // Re-seeing same peer while sync-cooled stays suppressed unless hasCritical flips false -> true
    manager.onAdvertisementSeen("PEER_A", -60, normalAd)
    assertTrue(manager.getEligiblePeersForConnection().isEmpty())
    nowMs += 1_000L
    manager.onAdvertisementSeen("PEER_A", -60, criticalAd)
    assertEquals(1, manager.getEligiblePeersForConnection().size)

    // Peer expiry pruning removes stale peers at >= maxStaleAgeMs
    nowMs += 179_999L
    assertEquals(0, manager.pruneExpiredPeers(maxStaleAgeMs = 180_000L))
    nowMs += 1L
    assertEquals(1, manager.pruneExpiredPeers(maxStaleAgeMs = 180_000L))
    assertTrue(manager.peers.value.isEmpty())
  }

  @Test
  fun tieBreakRules_compareUnsignedEphemeralTagsAndPostAuthDeviceIds() {
    val manager = PeerDiscoveryManager(equalTagJitterProvider = { 750L })

    // Unsigned comparison: 0x0000_0001 < 0x8000_0001 (even though 0x8000_0001 < 0 as signed Int)
    val lowTagWins = manager.evaluatePreAuthTieBreak(localEphemeralTag = 1, remoteEphemeralTag = 0x80000001.toInt())
    assertEquals(PreAuthTieBreakDecision.INITIATE_IMMEDIATELY, lowTagWins.decision)
    assertEquals(0L, lowTagWins.delayMs)

    val highTagWaits = manager.evaluatePreAuthTieBreak(localEphemeralTag = 0x80000001.toInt(), remoteEphemeralTag = 1)
    assertEquals(PreAuthTieBreakDecision.WAIT_BEFORE_INITIATE, highTagWaits.decision)
    assertEquals(1_200L, highTagWaits.delayMs)

    val equalTag = manager.evaluatePreAuthTieBreak(localEphemeralTag = 0x12345678, remoteEphemeralTag = 0x12345678)
    assertEquals(PreAuthTieBreakDecision.EQUAL_TAG_JITTER_AND_ROTATE, equalTag.decision)
    assertEquals(750L, equalTag.delayMs)

    // Post-auth tie-break keeps Central on lexicographically smaller verified deviceId
    assertTrue(manager.shouldKeepClientLinkPostAuth("00aa", "00bb"))
    assertFalse(manager.shouldKeepClientLinkPostAuth("00bb", "00aa"))
  }

  @Test
  fun concurrentRegistryUpdates_remainThreadSafeWithoutLostUpdatesOrExceptions() {
    var clock = 1_000L
    val manager = PeerDiscoveryManager(clockMs = { clock })
    val pool = Executors.newFixedThreadPool(8)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(8)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(8) { worker ->
      pool.submit {
        try {
          startGate.await()
          repeat(100) { iter ->
            val addr = "PEER_${worker}_${iter % 10}"
            val ad =
              BleAdvertisementPayload(
                ephemeralNodeTag = worker * 1_000 + iter,
                inventoryDigest32 = iter,
                hasCritical = iter % 2 == 0,
              )
            manager.onAdvertisementSeen(addr, rssi = -50 - (iter % 30), hints = ad)
            if (iter % 5 == 0) manager.recordConnectionFailure(addr)
            if (iter % 7 == 0) manager.recordSyncSuccess(addr)
            manager.getEligiblePeersForConnection()
          }
        } catch (t: Throwable) {
          errors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    startGate.countDown()
    assertTrue(doneGate.await(15, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertTrue("Unexpected concurrency exceptions: $errors", errors.isEmpty())
    assertEquals(80, manager.peers.value.size)
  }

  @Test
  fun backoffProgression_coversAllStages45sAnd120sAndSaturatesRetryCount() {
    var nowMs = 1_000L
    val manager =
      PeerDiscoveryManager(
        clockMs = { nowMs },
        connectionBackoffJitterProvider = { 500L },
      )
    val ad = BleAdvertisementPayload(ephemeralNodeTag = 42, inventoryDigest32 = 99)
    manager.onAdvertisementSeen("PEER_BACKOFF", rssi = -60, hints = ad)

    // Stage 0: 5_000 + 500 -> retryCount = 1
    val s1 = manager.recordConnectionFailure("PEER_BACKOFF")!!
    assertEquals(1, s1.retryCount)
    assertEquals(nowMs + 5_500L, s1.failureCooldownUntilMs)

    // Stage 1: 15_000 + 500 -> retryCount = 2
    nowMs += 6_000L
    val s2 = manager.recordConnectionFailure("PEER_BACKOFF")!!
    assertEquals(2, s2.retryCount)
    assertEquals(nowMs + 15_500L, s2.failureCooldownUntilMs)

    // Stage 2: 45_000 + 500 -> retryCount = 3
    nowMs += 16_000L
    val s3 = manager.recordConnectionFailure("PEER_BACKOFF")!!
    assertEquals(3, s3.retryCount)
    assertEquals(nowMs + 45_500L, s3.failureCooldownUntilMs)

    // Stage 3: 120_000 + 500 -> retryCount = 4
    nowMs += 46_000L
    val s4 = manager.recordConnectionFailure("PEER_BACKOFF")!!
    assertEquals(4, s4.retryCount)
    assertEquals(nowMs + 120_500L, s4.failureCooldownUntilMs)

    // Subsequent failures remain capped at 120s backoff and saturate at MAX_RETRY_COUNT
    repeat(10) {
      nowMs += 121_000L
      val saturated = manager.recordConnectionFailure("PEER_BACKOFF")!!
      assertEquals(nowMs + 120_500L, saturated.failureCooldownUntilMs)
      assertTrue(saturated.retryCount <= PeerDiscoveryManager.MAX_RETRY_COUNT)
    }
    assertEquals(PeerDiscoveryManager.MAX_RETRY_COUNT, manager.getPeer("PEER_BACKOFF")!!.retryCount)

    // Even additional connection or auth failures cannot overflow past MAX_RETRY_COUNT
    nowMs += 121_000L
    assertEquals(PeerDiscoveryManager.MAX_RETRY_COUNT, manager.recordConnectionFailure("PEER_BACKOFF")!!.retryCount)
    assertEquals(PeerDiscoveryManager.MAX_RETRY_COUNT, manager.recordAuthFailure("PEER_BACKOFF")!!.retryCount)
  }

  @Test
  fun verifiedIdentityBindingAndPeriodicSyncBoundary_behaveAccurately() {
    var nowMs = 5_000L
    val manager = PeerDiscoveryManager(clockMs = { nowMs })
    val ad = BleAdvertisementPayload(ephemeralNodeTag = 7, inventoryDigest32 = 8)

    assertNull(manager.bindVerifiedIdentity("MISSING_PEER", "device-1"))

    val unseenPeer = manager.onAdvertisementSeen("PEER_SYNC", rssi = -55, hints = ad)
    assertTrue(unseenPeer.needsPeriodicFullSync(nowMs))

    val bound = manager.bindVerifiedIdentity("PEER_SYNC", "device-verified-1")!!
    assertEquals("device-verified-1", bound.verifiedPeerDeviceId)

    // Completing sync without overriding preserves verifiedPeerDeviceId and sets 300_000 ms interval
    val synced = manager.recordSyncSuccess("PEER_SYNC", verifiedPeerDeviceId = null)!!
    assertEquals("device-verified-1", synced.verifiedPeerDeviceId)
    assertFalse(synced.needsPeriodicFullSync(nowMs))
    assertFalse(synced.needsPeriodicFullSync(nowMs + BleProtocolConstants.PERIODIC_FULL_SYNC_INTERVAL_MS - 1L))
    assertTrue(synced.needsPeriodicFullSync(nowMs + BleProtocolConstants.PERIODIC_FULL_SYNC_INTERVAL_MS))
  }

  @Test
  fun mixedAgePruningAndSchedulingComparatorOrdering_areDeterministic() {
    var nowMs = 1_000L
    val manager = PeerDiscoveryManager(clockMs = { nowMs })
    val normalWeak = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 1, hasCritical = false)
    val criticalWeak = BleAdvertisementPayload(ephemeralNodeTag = 2, inventoryDigest32 = 2, hasCritical = true)

    // Seen at t=1_000, t=10_000, t=10_001
    manager.onAdvertisementSeen("PEER_OLD", rssi = -40, hints = normalWeak)
    nowMs = 10_000L
    manager.onAdvertisementSeen("PEER_BOUNDARY_EXPIRED", rssi = -50, hints = normalWeak)
    nowMs = 10_001L
    manager.onAdvertisementSeen("PEER_SURVIVING", rssi = -70, hints = normalWeak)

    // At t=190_000, peers seen at 1_000 (age 189_000) and 10_000 (age 180_000) are pruned; 10_001 (age 179_999) survives
    nowMs = 190_000L
    val removed = manager.pruneExpiredPeers(maxStaleAgeMs = 180_000L)
    assertEquals(2, removed)
    assertNull(manager.getPeer("PEER_OLD"))
    assertNull(manager.getPeer("PEER_BOUNDARY_EXPIRED"))
    assertNotNull(manager.getPeer("PEER_SURVIVING"))

    manager.clear()

    // Verify full 4-level SCHEDULING_COMPARATOR: hasCritical DESC -> rssi DESC -> lastSeenAtMs DESC -> peerAddress ASC
    nowMs = 1_000L
    manager.onAdvertisementSeen("P_CRIT_OLD", rssi = -70, hints = criticalWeak)
    nowMs = 2_000L
    manager.onAdvertisementSeen("P_CRIT_NEW_B", rssi = -70, hints = criticalWeak)
    manager.onAdvertisementSeen("P_CRIT_NEW_A", rssi = -70, hints = criticalWeak)
    manager.onAdvertisementSeen("P_CRIT_STRONG", rssi = -50, hints = criticalWeak)
    manager.onAdvertisementSeen("P_NORM_STRONG", rssi = -30, hints = normalWeak)
    manager.onAdvertisementSeen("P_NORM_COOLDOWN", rssi = -20, hints = normalWeak)
    manager.recordConnectionFailure("P_NORM_COOLDOWN")

    val eligibleAddresses = manager.getEligiblePeersForConnection().map { it.peerAddress }
    assertEquals(
      listOf("P_CRIT_STRONG", "P_CRIT_NEW_A", "P_CRIT_NEW_B", "P_CRIT_OLD", "P_NORM_STRONG"),
      eligibleAddresses,
    )

    // StateFlow snapshot appends cooled-down peers after all eligible peers
    val snapshotAddresses = manager.peers.value.map { it.peerAddress }
    assertEquals(
      listOf("P_CRIT_STRONG", "P_CRIT_NEW_A", "P_CRIT_NEW_B", "P_CRIT_OLD", "P_NORM_STRONG", "P_NORM_COOLDOWN"),
      snapshotAddresses,
    )
  }

  @Test
  fun boundedCapacityAndEviction_protectsVerifiedAndRecentPeersAndIgnoresUntrustedHints() {
    var nowMs = 1_000L
    val manager =
      PeerDiscoveryManager(
        clockMs = { nowMs },
        maxPeers = 3,
        evictionStaleAgeMs = 60_000L,
      )
    val plainAd = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 1)
    val spoofedPriorityAd =
      BleAdvertisementPayload(
        hasCritical = true,
        isVerifiedResponder = true,
        hasInternetGateway = true,
        wifiDirectReady = true,
        powerTier = BleAdPowerTier.SOS_BURST,
        queueCountBucket = 15,
        ephemeralNodeTag = 999,
        inventoryDigest32 = 999,
      )

    // Peer 1: cryptographically verified (oldest seen, weaker RSSI, but verified!)
    manager.onAdvertisementSeen("VERIFIED_PEER", rssi = -85, hints = plainAd)
    manager.bindVerifiedIdentity("VERIFIED_PEER", "verified-device-1")

    // Peer 2: unverified peer claiming critical/responder/gateway hints at t=2_000
    nowMs = 2_000L
    manager.onAdvertisementSeen("SPOOFED_OLD_UNVERIFIED", rssi = -40, hints = spoofedPriorityAd)

    // Peer 3: recently seen unverified peer at t=3_000
    nowMs = 3_000L
    manager.onAdvertisementSeen("RECENT_UNVERIFIED", rssi = -60, hints = plainAd)

    // Updating an existing address at full capacity does not evict anyone
    nowMs = 3_500L
    manager.onAdvertisementSeen("RECENT_UNVERIFIED", rssi = -58, hints = plainAd)
    assertEquals(3, manager.peers.value.size)

    // Inserting a 4th peer at t=4_000 must evict SPOOFED_OLD_UNVERIFIED despite its fake hints & high RSSI
    nowMs = 4_000L
    manager.onAdvertisementSeen("NEW_PEER", rssi = -70, hints = plainAd)
    assertEquals(3, manager.peers.value.size)
    assertNull(manager.getPeer("SPOOFED_OLD_UNVERIFIED"))
    assertNotNull(manager.getPeer("VERIFIED_PEER"))
    assertNotNull(manager.getPeer("RECENT_UNVERIFIED"))
    assertNotNull(manager.getPeer("NEW_PEER"))

    // Once VERIFIED_PEER becomes stale (age >= 60_000), stale eviction reclaims it before live peers
    nowMs = 62_000L
    manager.onAdvertisementSeen("RECENT_UNVERIFIED", rssi = -60, hints = plainAd)
    manager.onAdvertisementSeen("NEW_PEER", rssi = -70, hints = plainAd)
    manager.onAdvertisementSeen("FRESH_PEER", rssi = -65, hints = plainAd)
    assertEquals(3, manager.peers.value.size)
    assertNull(manager.getPeer("VERIFIED_PEER"))
    assertNotNull(manager.getPeer("FRESH_PEER"))
  }

  @Test
  fun invalidBlankIdentifiersAndInvalidConstructorOrPruningParams_areRejected() {
    assertThrows(IllegalArgumentException::class.java) { PeerDiscoveryManager(maxPeers = 0) }
    assertThrows(IllegalArgumentException::class.java) { PeerDiscoveryManager(evictionStaleAgeMs = 0L) }

    val manager = PeerDiscoveryManager()
    val ad = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 1)
    val raw = BleAdvertisementCodec.encodeServiceData(ad)
    manager.onAdvertisementSeen("VALID_PEER", rssi = -60, hints = ad)

    assertThrows(IllegalArgumentException::class.java) { manager.onAdvertisementSeen("  ", -60, ad) }
    assertThrows(IllegalArgumentException::class.java) { manager.onRawServiceDataSeen("", -60, raw) }
    assertThrows(IllegalArgumentException::class.java) { manager.recordConnectionFailure("") }
    assertThrows(IllegalArgumentException::class.java) { manager.recordAuthFailure("\t") }
    assertThrows(IllegalArgumentException::class.java) { manager.recordSyncSuccess("") }
    assertThrows(IllegalArgumentException::class.java) { manager.recordSyncSuccess("VALID_PEER", "") }
    assertThrows(IllegalArgumentException::class.java) { manager.bindVerifiedIdentity("", "dev") }
    assertThrows(IllegalArgumentException::class.java) { manager.bindVerifiedIdentity("VALID_PEER", " ") }
    assertThrows(IllegalArgumentException::class.java) { manager.getPeer("") }
    assertThrows(IllegalArgumentException::class.java) { manager.shouldKeepClientLinkPostAuth("", "dev-b") }
    assertThrows(IllegalArgumentException::class.java) { manager.shouldKeepClientLinkPostAuth("dev-a", " ") }
    assertThrows(IllegalArgumentException::class.java) { manager.pruneExpiredPeers(maxStaleAgeMs = 0L) }
  }

  @Test
  fun concurrentUpdatesAndPruningUnderBoundedCapacity_preserveInvariants() {
    val clock = AtomicLong(1_000L)
    val maxPeers = 32
    val manager =
      PeerDiscoveryManager(
        clockMs = { clock.get() },
        maxPeers = maxPeers,
        evictionStaleAgeMs = 15_000L,
      )
    val pool = Executors.newFixedThreadPool(8)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(8)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(8) { worker ->
      pool.submit {
        try {
          startGate.await()
          repeat(150) { iter ->
            val now = clock.addAndGet(50L)
            val addr = "FLOOD_${worker}_${iter % 40}"
            val ad =
              BleAdvertisementPayload(
                hasCritical = iter % 3 == 0,
                isVerifiedResponder = iter % 2 == 0,
                ephemeralNodeTag = worker * 1_000 + iter,
                inventoryDigest32 = iter,
              )
            manager.onAdvertisementSeen(addr, rssi = -40 - (iter % 45), hints = ad)
            if (iter % 4 == 0) manager.recordConnectionFailure(addr)
            if (iter % 9 == 0) manager.bindVerifiedIdentity(addr, "dev-$worker-${iter % 5}")
            if (iter % 11 == 0) manager.recordSyncSuccess(addr)
            if (iter % 10 == 0) manager.pruneExpiredPeers(maxStaleAgeMs = 15_000L)
            manager.getEligiblePeersForConnection()

            val snapshot = manager.peers.value
            if (snapshot.size > maxPeers) {
              throw AssertionError("Registry exceeded maxPeers ($maxPeers): ${snapshot.size}")
            }
            if (snapshot.any { it.retryCount < 0 || it.retryCount > PeerDiscoveryManager.MAX_RETRY_COUNT }) {
              throw AssertionError("Invalid retryCount at t=$now")
            }
          }
        } catch (t: Throwable) {
          errors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    startGate.countDown()
    assertTrue(doneGate.await(15, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
    assertTrue(manager.peers.value.size <= maxPeers)
  }
}
