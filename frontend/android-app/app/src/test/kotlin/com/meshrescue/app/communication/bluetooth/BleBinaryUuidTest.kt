package com.meshrescue.app.communication.bluetooth

import com.google.protobuf.ByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleBinaryUuidTest {

  @Test
  fun validCanonicalUuids_roundTripInBigEndianByteOrder() {
    val samples =
      listOf(
        BleProtocolConstants.MESHRESCUE_SERVICE_UUID_STRING,
        BleProtocolConstants.CHAR_PEER_AUTH_UUID_STRING,
        "0194b1e8-4f21-7abc-8123-fedcba987654",
        "00000000-0000-0000-0000-000000000000",
        "ffffffff-ffff-ffff-ffff-ffffffffffff",
      )

    for (uuid in samples) {
      assertTrue(BleBinaryUuid.isValidCanonicalUuid(uuid))
      val bytes = BleBinaryUuid.toBytes(uuid)
      assertEquals(16, bytes.size)
      assertEquals(uuid, BleBinaryUuid.fromBytes(bytes))

      val byteString = BleBinaryUuid.toByteString(uuid)
      assertEquals(16, byteString.size())
      assertEquals(uuid, BleBinaryUuid.fromByteString(byteString))
    }

    // Verify exact big-endian byte layout: first 4 bytes == 0x0194b1e8, last 4 bytes == 0x987654...
    val known = "01020304-0506-0708-090a-0b0c0d0e0f10"
    val expectedBytes =
      byteArrayOf(
        0x01, 0x02, 0x03, 0x04,
        0x05, 0x06, 0x07, 0x08,
        0x09, 0x0A, 0x0B, 0x0C,
        0x0D, 0x0E, 0x0F, 0x10,
      )
    assertArrayEquals(expectedBytes, BleBinaryUuid.toBytes(known))
    assertEquals(known, BleBinaryUuid.fromBytes(expectedBytes))

    val msb = ByteBuffer.wrap(expectedBytes, 0, 8).order(ByteOrder.BIG_ENDIAN).long
    val lsb = ByteBuffer.wrap(expectedBytes, 8, 8).order(ByteOrder.BIG_ENDIAN).long
    assertEquals(0x0102030405060708L, msb)
    assertEquals(0x090A0B0C0D0E0F10L, lsb)
  }

  @Test
  fun uppercaseCanonicalUuid_isAcceptedAndNormalizesToLowercase() {
    val upper = "6868E600-B21B-48DC-9C40-D771ED0F2266"
    assertTrue(BleBinaryUuid.isValidCanonicalUuid(upper))
    val bytes = BleBinaryUuid.toBytes(upper)
    assertEquals(BleProtocolConstants.MESHRESCUE_SERVICE_UUID_STRING, BleBinaryUuid.fromBytes(bytes))
  }

  @Test
  fun malformedUuidStringsAndInvalidByteLengths_areRejected() {
    val malformedStrings =
      listOf(
        "",
        "   ",
        "1-2-3-4-5", // java.util.UUID.fromString accepts this; BleBinaryUuid MUST reject it
        "6868e600b21b48dc9c40d771ed0f2266", // 32 chars without hyphens
        "6868e600-b21b-48dc-9c40-d771ed0f226", // 35 chars
        "6868e600-b21b-48dc-9c40-d771ed0f22660", // 37 chars
        " 6868e600-b21b-48dc-9c40-d771ed0f2266", // leading space
        "6868e600-b21b-48dc-9c40-d771ed0f2266 ", // trailing space
        "6868e600_b21b-48dc-9c40-d771ed0f2266", // wrong separator
        "6868e600-b21b-48dc-9c40-d771ed0f226g", // non-hex char
        "6868e600-b21b0-48dc-9c40-d771ed0f226", // shifted hyphen
        "-0102030-0506-0708-090a-0b0c0d0e0f10", // hyphen in hex slot
      )

    for (bad in malformedStrings) {
      assertFalse("Expected rejection for '$bad'", BleBinaryUuid.isValidCanonicalUuid(bad))
      assertThrows("Expected toBytes failure for '$bad'", IllegalArgumentException::class.java) {
        BleBinaryUuid.toBytes(bad)
      }
      assertThrows("Expected toByteString failure for '$bad'", IllegalArgumentException::class.java) {
        BleBinaryUuid.toByteString(bad)
      }
    }

    for (badLen in listOf(0, 1, 8, 15, 17, 32)) {
      val badBytes = ByteArray(badLen)
      assertThrows("Expected fromBytes rejection for len=$badLen", IllegalArgumentException::class.java) {
        BleBinaryUuid.fromBytes(badBytes)
      }
      assertThrows("Expected fromByteString rejection for len=$badLen", IllegalArgumentException::class.java) {
        BleBinaryUuid.fromByteString(ByteString.copyFrom(badBytes))
      }
    }
  }
}
