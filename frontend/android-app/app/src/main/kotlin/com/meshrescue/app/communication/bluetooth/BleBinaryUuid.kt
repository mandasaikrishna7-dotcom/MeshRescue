package com.meshrescue.app.communication.bluetooth

import com.google.protobuf.ByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Strict big-endian 16-byte binary UUID converter for `BleInventoryFrame` and
 * `BleTransferAckFrame` identifiers.
 *
 * Unlike `java.util.UUID.fromString`, which accepts non-canonical short-group inputs such as
 * `"1-2-3-4-5"`, [toBytes] and [toByteString] require an exact 36-character RFC 4122/9562
 * canonical `8-4-4-4-12` hexadecimal representation.
 */
object BleBinaryUuid {
  const val UUID_STRING_LENGTH = 36

  fun toBytes(uuidString: String): ByteArray {
    val parsed = parseStrictCanonicalUuid(uuidString)
    return ByteBuffer
      .allocate(BleProtocolConstants.UUID_BINARY_BYTES)
      .order(ByteOrder.BIG_ENDIAN)
      .putLong(parsed.mostSignificantBits)
      .putLong(parsed.leastSignificantBits)
      .array()
  }

  fun fromBytes(bytes: ByteArray): String {
    require(bytes.size == BleProtocolConstants.UUID_BINARY_BYTES) {
      "Binary UUID must be exactly ${BleProtocolConstants.UUID_BINARY_BYTES} bytes, was ${bytes.size}"
    }
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    val msb = buffer.long
    val lsb = buffer.long
    return UUID(msb, lsb).toString()
  }

  fun toByteString(uuidString: String): ByteString = ByteString.copyFrom(toBytes(uuidString))

  fun fromByteString(byteString: ByteString): String {
    require(byteString.size() == BleProtocolConstants.UUID_BINARY_BYTES) {
      "Binary UUID ByteString must be exactly ${BleProtocolConstants.UUID_BINARY_BYTES} bytes, was ${byteString.size()}"
    }
    return fromBytes(byteString.toByteArray())
  }

  fun isValidCanonicalUuid(uuidString: String): Boolean {
    if (uuidString.length != UUID_STRING_LENGTH) return false
    for (i in 0 until UUID_STRING_LENGTH) {
      val c = uuidString[i]
      if (i == 8 || i == 13 || i == 18 || i == 23) {
        if (c != '-') return false
      } else if (!isHexDigit(c)) {
        return false
      }
    }
    return true
  }

  private fun parseStrictCanonicalUuid(uuidString: String): UUID {
    require(isValidCanonicalUuid(uuidString)) {
      "Malformed canonical UUID string (expected 36-char 8-4-4-4-12 hex): '$uuidString'"
    }
    return UUID.fromString(uuidString)
  }

  private fun isHexDigit(c: Char): Boolean =
    (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')
}
