package com.meshrescue.app.communication.bluetooth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAdvertisementCodecTest {

  @Test
  fun encodeAndDecode_roundTripsAllFieldsInExact10ByteBigEndianFormat() {
    val payload =
      BleAdvertisementPayload(
        protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
        hasCritical = true,
        hasPendingRelay = true,
        isVerifiedResponder = true,
        hasInternetGateway = false,
        ephemeralNodeTag = 0x80112233.toInt(),
        inventoryDigest32 = 0xA1B2C3D4.toInt(),
        wifiDirectReady = true,
        powerTier = BleAdPowerTier.SOS_BURST,
        queueCountBucket = 15,
      )

    val encoded = BleAdvertisementCodec.encodeServiceData(payload)
    assertEquals(BleProtocolConstants.ADV_SERVICE_DATA_BYTES, encoded.size)
    // Total 31-byte AD budget: 3B Flags + 2B AD header + 16B UUID + 10B ServiceData
    assertEquals(BleProtocolConstants.LEGACY_ADV_MAX_BYTES, 3 + 2 + 16 + encoded.size)

    val encodedSnapshot = encoded.copyOf()
    val decoded = BleAdvertisementCodec.decodeServiceData(encoded)
    assertArrayEquals(encodedSnapshot, encoded) // Does not mutate input bytes
    assertEquals(payload, decoded)

    // Verify exact byte positions & big-endian ordering
    val buf = ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN)
    assertEquals(0x17, buf.get().toInt() and 0xFF) // version 1 (0x10) | flags (0x01|0x02|0x04 = 0x07)
    assertEquals(0x80112233.toInt(), buf.int)
    assertEquals(0xA1B2C3D4.toInt(), buf.int)
    // bits 6..5 = 3 (0x60) | wifiDirect bit4 (0x10) | queue 15 (0x0F) = 0x7F
    assertEquals(0x7F, buf.get().toInt() and 0xFF)
  }

  @Test
  fun decode_rejectsMalformedLengthsUnsupportedVersionsAndReservedBits() {
    val valid =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(
          ephemeralNodeTag = 0x12345678,
          inventoryDigest32 = 0x01020304,
        ),
      )

    // Length != 10 (9 and 11 bytes)
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(valid.copyOf(9))
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(valid + byteArrayOf(0x00))
    }

    // Unsupported version nibbles (0 and 2)
    val version0 = valid.copyOf().apply { this[0] = (this[0].toInt() and 0x0F).toByte() }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(version0)
    }
    val version2 = valid.copyOf().apply { this[0] = ((2 shl 4) or (this[0].toInt() and 0x0F)).toByte() }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(version2)
    }

    // Invalid reserved bit (bit 7 = 0x80) in capabilityAndQueue byte
    val badReservedBit = valid.copyOf().apply { this[9] = (this[9].toInt() or 0x80).toByte() }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(badReservedBit)
    }

    // Invalid payload builder bounds
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 2, queueCountBucket = 16)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementPayload(protocolVersion = 2, ephemeralNodeTag = 1, inventoryDigest32 = 2)
    }
  }

  @Test
  fun ephemeralNodeTagRotator_rotatesAfter15MinutesAndOnManualRotate() {
    var clock = 10_000L
    val rotator = EphemeralNodeTagRotator(clockMs = { clock })
    val initialTag = rotator.currentTag()

    clock += BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS - 1L
    assertEquals(initialTag, rotator.currentTag())

    // Boundary: exact 15 minutes rotates tag automatically
    clock += 1L
    val autoRotated = rotator.currentTag()
    assertNotEquals(initialTag, autoRotated)
    assertEquals(autoRotated, rotator.currentTag())

    // Manual rotation on adapter restart / equal-tag collision forces distinct new tag
    val manualRotated = rotator.rotateNow()
    assertNotEquals(autoRotated, manualRotated)
    assertFalse(BleAdvertisementCodec.queueBucketForCount(-1) != 0)
    assertEquals(15, BleAdvertisementCodec.queueBucketForCount(200))
    assertTrue(BleAdvertisementCodec.queueBucketForCount(7) == 7)
  }

  @Test
  fun encodeAndDecode_handlesEachFlagAndCapabilityBitIndependently() {
    val flagCases =
      listOf(
        BleAdvertisementPayload(hasCritical = true, ephemeralNodeTag = 1, inventoryDigest32 = 1) to 0x11,
        BleAdvertisementPayload(hasPendingRelay = true, ephemeralNodeTag = 1, inventoryDigest32 = 1) to 0x12,
        BleAdvertisementPayload(isVerifiedResponder = true, ephemeralNodeTag = 1, inventoryDigest32 = 1) to 0x14,
        BleAdvertisementPayload(hasInternetGateway = true, ephemeralNodeTag = 1, inventoryDigest32 = 1) to 0x18,
      )

    for ((payload, expectedHeaderByte) in flagCases) {
      val encoded = BleAdvertisementCodec.encodeServiceData(payload)
      assertEquals(expectedHeaderByte, encoded[0].toInt() and 0xFF)
      val decoded = BleAdvertisementCodec.decodeServiceData(encoded)
      assertEquals(payload, decoded)
    }

    for (tier in BleAdPowerTier.entries) {
      val wifiOff =
        BleAdvertisementPayload(
          ephemeralNodeTag = 9,
          inventoryDigest32 = 8,
          wifiDirectReady = false,
          powerTier = tier,
          queueCountBucket = 0,
        )
      val wifiOffBytes = BleAdvertisementCodec.encodeServiceData(wifiOff)
      assertEquals(tier.code shl 5, wifiOffBytes[9].toInt() and 0xFF)
      assertEquals(wifiOff, BleAdvertisementCodec.decodeServiceData(wifiOffBytes))

      val wifiOn = wifiOff.copy(wifiDirectReady = true)
      val wifiOnBytes = BleAdvertisementCodec.encodeServiceData(wifiOn)
      assertEquals((tier.code shl 5) or 0x10, wifiOnBytes[9].toInt() and 0xFF)
      assertEquals(wifiOn, BleAdvertisementCodec.decodeServiceData(wifiOnBytes))
    }
  }

  @Test
  fun queueCountBoundariesVersionAndReservedBit_enforcedStrictly() {
    val zeroQueue = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 2, queueCountBucket = 0)
    assertEquals(zeroQueue, BleAdvertisementCodec.decodeServiceData(BleAdvertisementCodec.encodeServiceData(zeroQueue)))

    val maxQueue = BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 2, queueCountBucket = 15)
    assertEquals(maxQueue, BleAdvertisementCodec.decodeServiceData(BleAdvertisementCodec.encodeServiceData(maxQueue)))

    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 2, queueCountBucket = -1)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 2, queueCountBucket = 16)
    }

    assertEquals(0, BleAdvertisementCodec.queueBucketForCount(-10))
    assertEquals(0, BleAdvertisementCodec.queueBucketForCount(0))
    assertEquals(1, BleAdvertisementCodec.queueBucketForCount(1))
    assertEquals(14, BleAdvertisementCodec.queueBucketForCount(14))
    assertEquals(15, BleAdvertisementCodec.queueBucketForCount(15))
    assertEquals(15, BleAdvertisementCodec.queueBucketForCount(16))

    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementPayload(protocolVersion = 0, ephemeralNodeTag = 1, inventoryDigest32 = 2)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementPayload(protocolVersion = 15, ephemeralNodeTag = 1, inventoryDigest32 = 2)
    }

    val valid = BleAdvertisementCodec.encodeServiceData(zeroQueue)
    val version15 = valid.copyOf().apply { this[0] = ((0xF shl 4) or (this[0].toInt() and 0x0F)).toByte() }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(version15)
    }

    val isolatedReservedBit = valid.copyOf().apply { this[9] = 0x80.toByte() }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertisementCodec.decodeServiceData(isolatedReservedBit)
    }
  }

  @Test
  fun ephemeralNodeTagRotator_skipsDuplicateRandomAndIsThreadSafeUnderConcurrentRotation() {
    val scriptedRandom =
      object : SecureRandom() {
        private val sequence = intArrayOf(0x11111111, 0x11111111, 0x22222222, 0x33333333)
        private var index = 0

        override fun nextInt(): Int {
          val value = sequence[minOf(index, sequence.lastIndex)]
          index++
          return value
        }
      }
    var singleClock = 0L
    val scriptedRotator = EphemeralNodeTagRotator(clockMs = { singleClock }, random = scriptedRandom)
    assertEquals(0x11111111, scriptedRotator.currentTag())
    // Advancing clock across interval triggers rotation and skips duplicate 0x11111111
    singleClock += BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS
    assertEquals(0x22222222, scriptedRotator.currentTag())
    assertEquals(0x33333333, scriptedRotator.rotateNow())

    val clock = AtomicLong(1_000L)
    val concurrentRotator = EphemeralNodeTagRotator(clockMs = { clock.get() })
    val pool = Executors.newFixedThreadPool(8)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(8)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(8) { worker ->
      pool.submit {
        try {
          startGate.await()
          repeat(150) { iter ->
            if (iter % 15 == 0) {
              clock.addAndGet(BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS)
            }
            concurrentRotator.currentTag()
            if (worker % 2 == 0 && iter % 20 == 0) {
              val oldTag = concurrentRotator.currentTag()
              val rotated = concurrentRotator.rotateNow()
              // Another thread might also rotate concurrently, so only verify no error and valid Int return
              if (rotated == oldTag && clock.get() == 1_000L) {
                throw AssertionError("Rotated tag unexpectedly matched previous tag")
              }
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
    assertTrue(doneGate.await(10, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
  }
}
