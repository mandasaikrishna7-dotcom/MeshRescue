package com.meshrescue.app.communication.discovery

import com.meshrescue.app.communication.bluetooth.BleAdvertisementPayload
import com.meshrescue.app.communication.bluetooth.BleProtocolConstants

/**
 * Pure Kotlin peer discovery model tracking transient BLE sightings and cooldown/backoff state.
 *
 * Security boundary:
 * - [peerAddress] and [unauthenticatedHints] originate from unauthenticated BLE advertisements
 *   and must never be used to grant responder/gateway trust or mark messages delivered.
 * - [verifiedPeerDeviceId] remains null during discovery and is bound only after mutual
 *   cryptographic authentication in a live GATT session.
 */
data class MeshPeer(
  val peerAddress: String,
  val unauthenticatedHints: BleAdvertisementPayload,
  val rssi: Int,
  val firstSeenAtMs: Long,
  val lastSeenAtMs: Long,
  val verifiedPeerDeviceId: String? = null,
  val retryCount: Int = 0,
  val failureCooldownUntilMs: Long = 0L,
  val syncCooldownUntilMs: Long = 0L,
  val lastSyncCompletedAtMs: Long? = null,
) {
  val ephemeralTag: Int
    get() = unauthenticatedHints.ephemeralNodeTag

  val effectiveCooldownUntilMs: Long
    get() = maxOf(failureCooldownUntilMs, syncCooldownUntilMs)

  fun isInCooldown(nowMs: Long): Boolean = nowMs < effectiveCooldownUntilMs

  fun needsPeriodicFullSync(nowMs: Long): Boolean {
    val lastSync = lastSyncCompletedAtMs ?: return true
    return (nowMs - lastSync) >= BleProtocolConstants.PERIODIC_FULL_SYNC_INTERVAL_MS
  }
}
