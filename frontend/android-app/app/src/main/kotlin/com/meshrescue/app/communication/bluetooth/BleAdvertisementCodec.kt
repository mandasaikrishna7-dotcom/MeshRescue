package com.meshrescue.app.communication.bluetooth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Unauthenticated power-tier hint encoded in bits 6..5 of the legacy `0x21` `capabilityAndQueue` byte
 * (corresponding to the four adaptive power tiers in `docs/architecture/ble-communication.md` §13).
 */
enum class BleAdPowerTier(val code: Int) {
  PASSIVE_STANDBY(0),
  BATTERY_SAVER(1),
  ACTIVE_RELAY(2),
  SOS_BURST(3),
  ;

  companion object {
    fun fromCodeOrNull(code: Int): BleAdPowerTier? = entries.firstOrNull { it.code == code }
  }
}

/**
 * Decoded or outbound 10-byte MeshRescue legacy `0x21` service-data payload.
 *
 * All hint fields (`hasCritical`, `hasPendingRelay`, `isVerifiedResponder`, `hasInternetGateway`,
 * `inventoryDigest32`, `wifiDirectReady`, `powerTier`, `queueCountBucket`) are strictly
 * **unauthenticated scheduling hints** and never grant responder trust or queue completeness.
 */
data class BleAdvertisementPayload(
  val protocolVersion: Int = BleProtocolConstants.PROTOCOL_VERSION_1,
  val hasCritical: Boolean = false,
  val hasPendingRelay: Boolean = false,
  val isVerifiedResponder: Boolean = false,
  val hasInternetGateway: Boolean = false,
  val ephemeralNodeTag: Int,
  val inventoryDigest32: Int,
  val wifiDirectReady: Boolean = false,
  val powerTier: BleAdPowerTier = BleAdPowerTier.PASSIVE_STANDBY,
  val queueCountBucket: Int = 0,
) {
  init {
    require(protocolVersion == BleProtocolConstants.PROTOCOL_VERSION_1) {
      "Unsupported BLE advertisement protocolVersion: $protocolVersion"
    }
    require(queueCountBucket in 0..15) {
      "queueCountBucket must be in 0..15, was $queueCountBucket"
    }
  }
}

/**
 * Encodes and decodes the 10-byte service-data portion of MeshRescue's 31-byte legacy `0x21`
 * BLE advertisement (`docs/architecture/ble-communication.md` §4):
 *
 * - Byte `0`: `versionAndFlags` (`[7..4] = protocolVersion (1)`, `[3..0] = flags`)
 *   - bit `0` (`0x01`): `hasCritical`
 *   - bit `1` (`0x02`): `hasPendingRelay`
 *   - bit `2` (`0x04`): `isVerifiedResponder`
 *   - bit `3` (`0x08`): `hasInternetGateway`
 * - Bytes `1..4`: `ephemeralNodeTag` (`uint32` big-endian)
 * - Bytes `5..8`: `inventoryDigest32` (`int32` big-endian)
 * - Byte `9`: `capabilityAndQueue`
 *   - bit `7` (`0x80`): reserved (`0`; rejected if non-zero)
 *   - bits `6..5`: `BleAdPowerTier` (`0..3`)
 *   - bit `4` (`0x10`): `wifiDirectReady`
 *   - bits `3..0`: `queueCountBucket` (`0..15`)
 */
object BleAdvertisementCodec {
  private const val FLAG_HAS_CRITICAL = 0x01
  private const val FLAG_HAS_PENDING_RELAY = 0x02
  private const val FLAG_IS_VERIFIED_RESPONDER = 0x04
  private const val FLAG_HAS_INTERNET_GATEWAY = 0x08

  private const val CAP_RESERVED_BIT_MASK = 0x80
  private const val CAP_WIFI_DIRECT_READY = 0x10
  private const val CAP_POWER_TIER_SHIFT = 5
  private const val CAP_POWER_TIER_MASK = 0x03
  private const val LOWER_NIBBLE_MASK = 0x0F

  fun encodeServiceData(payload: BleAdvertisementPayload): ByteArray {
    val flags =
      (if (payload.hasCritical) FLAG_HAS_CRITICAL else 0) or
        (if (payload.hasPendingRelay) FLAG_HAS_PENDING_RELAY else 0) or
        (if (payload.isVerifiedResponder) FLAG_IS_VERIFIED_RESPONDER else 0) or
        (if (payload.hasInternetGateway) FLAG_HAS_INTERNET_GATEWAY else 0)

    val versionAndFlags = ((payload.protocolVersion and LOWER_NIBBLE_MASK) shl 4) or (flags and LOWER_NIBBLE_MASK)
    val capabilityAndQueue =
      ((payload.powerTier.code and CAP_POWER_TIER_MASK) shl CAP_POWER_TIER_SHIFT) or
        (if (payload.wifiDirectReady) CAP_WIFI_DIRECT_READY else 0) or
        (payload.queueCountBucket and LOWER_NIBBLE_MASK)

    val out = ByteArray(BleProtocolConstants.ADV_SERVICE_DATA_BYTES)
    val buffer = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
    buffer.put(versionAndFlags.toByte())
    buffer.putInt(payload.ephemeralNodeTag)
    buffer.putInt(payload.inventoryDigest32)
    buffer.put(capabilityAndQueue.toByte())
    return out
  }

  fun decodeServiceData(serviceData: ByteArray): BleAdvertisementPayload {
    require(serviceData.size == BleProtocolConstants.ADV_SERVICE_DATA_BYTES) {
      "BLE service data must be exact ${BleProtocolConstants.ADV_SERVICE_DATA_BYTES} bytes, was ${serviceData.size}"
    }

    val buffer = ByteBuffer.wrap(serviceData).order(ByteOrder.BIG_ENDIAN)
    val versionAndFlags = buffer.get().toInt() and 0xFF
    val version = (versionAndFlags ushr 4) and LOWER_NIBBLE_MASK
    require(version == BleProtocolConstants.PROTOCOL_VERSION_1) {
      "Unsupported BLE advertisement version: $version"
    }

    val flags = versionAndFlags and LOWER_NIBBLE_MASK
    val ephemeralNodeTag = buffer.int
    val inventoryDigest32 = buffer.int
    val capabilityAndQueue = buffer.get().toInt() and 0xFF

    require((capabilityAndQueue and CAP_RESERVED_BIT_MASK) == 0) {
      "Invalid non-zero reserved bit in capabilityAndQueue byte: 0x${capabilityAndQueue.toString(16)}"
    }

    val powerTierCode = (capabilityAndQueue ushr CAP_POWER_TIER_SHIFT) and CAP_POWER_TIER_MASK
    val powerTier =
      BleAdPowerTier.fromCodeOrNull(powerTierCode)
        ?: throw IllegalArgumentException("Invalid power tier code: $powerTierCode")

    return BleAdvertisementPayload(
      protocolVersion = version,
      hasCritical = (flags and FLAG_HAS_CRITICAL) != 0,
      hasPendingRelay = (flags and FLAG_HAS_PENDING_RELAY) != 0,
      isVerifiedResponder = (flags and FLAG_IS_VERIFIED_RESPONDER) != 0,
      hasInternetGateway = (flags and FLAG_HAS_INTERNET_GATEWAY) != 0,
      ephemeralNodeTag = ephemeralNodeTag,
      inventoryDigest32 = inventoryDigest32,
      wifiDirectReady = (capabilityAndQueue and CAP_WIFI_DIRECT_READY) != 0,
      powerTier = powerTier,
      queueCountBucket = capabilityAndQueue and LOWER_NIBBLE_MASK,
    )
  }

  fun queueBucketForCount(queueCount: Int): Int =
    when {
      queueCount <= 0 -> 0
      queueCount >= 15 -> 15
      else -> queueCount
    }
}

/**
 * Generates and rotates random 32-bit `ephemeralNodeTag` values every `EPHEMERAL_TAG_ROTATION_MS`
 * (15 minutes) using `java.security.SecureRandom`.
 */
class EphemeralNodeTagRotator(
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val random: SecureRandom = SecureRandom(),
) {
  private val lock = Any()
  private var currentTag: Int = random.nextInt()
  private var lastRotatedAtMs: Long = clockMs()

  fun currentTag(): Int =
    synchronized(lock) {
      val now = clockMs()
      if ((now - lastRotatedAtMs) >= BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS) {
        rotateLocked(now)
      }
      currentTag
    }

  fun rotateNow(): Int =
    synchronized(lock) {
      rotateLocked(clockMs())
    }

  private fun rotateLocked(nowMs: Long): Int {
    val previous = currentTag
    var next: Int
    do {
      next = random.nextInt()
    } while (next == previous)
    currentTag = next
    lastRotatedAtMs = nowMs
    return next
  }
}
