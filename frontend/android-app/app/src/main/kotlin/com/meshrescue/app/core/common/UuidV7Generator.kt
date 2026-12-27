package com.meshrescue.app.core.common

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID

/**
 * Generates RFC 9562 UUIDv7 identifiers compatible with Android minSdk 24.
 * Layout: 48-bit Unix epoch ms | 4-bit version (7) | 12-bit monotonic rand_a | 2-bit variant | 62-bit random.
 *
 * Thread-safe and monotonic within a running process, including backward clock adjustments.
 * Monotonic ordering across process restarts cannot be guaranteed if the system clock moves
 * backwards between restarts unless the last timestamp is persisted externally.
 */
class UuidV7Generator(
  private val timeProvider: () -> Long = System::currentTimeMillis,
  private val random: SecureRandom = SecureRandom(),
) {
  private var lastTimestampMs: Long = -1L
  private var subMsCounter: Int = 0

  @Synchronized
  fun nextId(): String {
    var timestampMs = timeProvider()
    require(timestampMs >= 0L) { "UUIDv7 timestamp must be non-negative: $timestampMs" }
    require(timestampMs <= TIMESTAMP_MASK) {
      "UUIDv7 timestamp exceeds 48-bit range: $timestampMs"
    }
    if (timestampMs <= lastTimestampMs) {
      if (subMsCounter < MAX_SUB_MS_COUNTER) {
        subMsCounter++
        timestampMs = lastTimestampMs
      } else {
        timestampMs = lastTimestampMs + 1L
        subMsCounter = random.nextInt(INITIAL_COUNTER_SPREAD)
      }
    } else {
      subMsCounter = random.nextInt(INITIAL_COUNTER_SPREAD)
    }
    lastTimestampMs = timestampMs

    val msb =
      ((timestampMs and TIMESTAMP_MASK) shl 16) or
        (UUID_VERSION_7 shl 12) or
        (subMsCounter.toLong() and SUB_MS_MASK)

    val randomBits = random.nextLong()
    val lsb = UUID_VARIANT_RFC4122 or (randomBits and RAND_B_MASK)

    return UUID(msb, lsb).toString()
  }

  companion object {
    private const val TIMESTAMP_MASK = 0xFFFF_FFFF_FFFFL
    private const val UUID_VERSION_7 = 0x7L
    private const val SUB_MS_MASK = 0x0FFFL
    private const val MAX_SUB_MS_COUNTER = 0x0FFF
    private const val INITIAL_COUNTER_SPREAD = 256
    private const val UUID_VARIANT_RFC4122 = Long.MIN_VALUE // 0b10 << 62
    private const val RAND_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL

    fun toBytes(uuidString: String): ByteArray {
      val uuid = UUID.fromString(uuidString)
      return ByteBuffer
        .allocate(16)
        .putLong(uuid.mostSignificantBits)
        .putLong(uuid.leastSignificantBits)
        .array()
    }

    fun fromBytes(bytes: ByteArray): String {
      require(bytes.size == 16) { "UUID byte array must be exactly 16 bytes, was ${bytes.size}" }
      val buffer = ByteBuffer.wrap(bytes)
      val msb = buffer.long
      val lsb = buffer.long
      return UUID(msb, lsb).toString()
    }
  }
}
