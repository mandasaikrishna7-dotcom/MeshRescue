package com.meshrescue.app.communication.bluetooth

import com.google.protobuf.ByteString
import com.meshrescue.app.communication.bluetooth.proto.BleAuthFrame
import com.meshrescue.app.communication.bluetooth.proto.BleInventoryFrame
import com.meshrescue.app.communication.bluetooth.proto.BlePeerRole
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckFrame
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckStatus
import com.meshrescue.app.communication.bluetooth.proto.BleWireEnvelope
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.EcdsaCryptoUtils
import com.meshrescue.app.communication.messaging.MeshEnvelope
import com.meshrescue.app.communication.messaging.MutableHopHeader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

data class DecodedOuterFrame(
  val frameType: BleFrameType,
  val protocolVersion: Int,
  val payloadBytes: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is DecodedOuterFrame) return false
    return frameType == other.frameType &&
      protocolVersion == other.protocolVersion &&
      payloadBytes.contentEquals(other.payloadBytes)
  }

  override fun hashCode(): Int {
    var result = frameType.hashCode()
    result = 31 * result + protocolVersion
    result = 31 * result + payloadBytes.contentHashCode()
    return result
  }
}

data class ChunkHeader(
  val streamId: Int,
  val chunkIndex: Int,
  val totalChunks: Int,
)

/**
 * Bounded outer MR frame and Protobuf transport codec for Milestone 3C BLE protocol definitions.
 * Preserves Milestone 3B `OriginSignedPacket` bytes verbatim without decoding and re-serializing them.
 */
object BleProtocolCodec {

  fun maxPayloadBytesFor(frameType: BleFrameType): Int =
    when (frameType) {
      BleFrameType.AUTH,
      BleFrameType.INVENTORY,
      BleFrameType.TRANSFER_ACK,
      -> BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES
      BleFrameType.MESH_ENVELOPE -> BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES
    }

  fun maxOuterFrameBytesFor(frameType: BleFrameType): Int =
    maxPayloadBytesFor(frameType) + BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES

  /**
   * Validates the 6-byte ATT chunk header before allocating any reassembly buffers.
   */
  fun parseChunkHeader(
    chunkBytes: ByteArray,
    maxChunksAllowed: Int = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA,
  ): ChunkHeader {
    require(chunkBytes.size >= BleProtocolConstants.CHUNK_HEADER_BYTES) {
      "ATT chunk shorter than 6-byte header: ${chunkBytes.size}"
    }
    require(maxChunksAllowed in 1..BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA) {
      "Invalid maxChunksAllowed bound: $maxChunksAllowed"
    }
    val buffer = ByteBuffer.wrap(chunkBytes, 0, BleProtocolConstants.CHUNK_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
    val streamId = buffer.short.toInt() and 0xFFFF
    val chunkIndex = buffer.short.toInt() and 0xFFFF
    val totalChunks = buffer.short.toInt() and 0xFFFF

    require(totalChunks in 1..maxChunksAllowed) {
      "totalChunks out of bounds (1..$maxChunksAllowed): $totalChunks"
    }
    require(chunkIndex < totalChunks) {
      "chunkIndex $chunkIndex out of bounds for totalChunks $totalChunks"
    }
    return ChunkHeader(
      streamId = streamId,
      chunkIndex = chunkIndex,
      totalChunks = totalChunks,
    )
  }

  fun encodeOuterFrame(
    frameType: BleFrameType,
    payloadBytes: ByteArray,
    protocolVersion: Int = BleProtocolConstants.PROTOCOL_VERSION_1,
  ): ByteArray {
    require(protocolVersion == BleProtocolConstants.PROTOCOL_VERSION_1) {
      "Unsupported protocol version: $protocolVersion"
    }
    val maxPayload = maxPayloadBytesFor(frameType)
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= maxPayload) {
      "Payload size ${payloadBytes.size} out of bounds for $frameType (1..$maxPayload)"
    }

    val totalLength = BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES + payloadBytes.size
    val out = ByteArray(totalLength)
    val buffer = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
    buffer.put(BleProtocolConstants.OUTER_FRAME_MAGIC_0)
    buffer.put(BleProtocolConstants.OUTER_FRAME_MAGIC_1)
    buffer.put(frameType.code)
    buffer.put((protocolVersion and 0xFF).toByte())
    buffer.putInt(payloadBytes.size)
    buffer.put(payloadBytes)

    val crcValue = computeCrc32(out, 0, BleProtocolConstants.OUTER_FRAME_HEADER_BYTES + payloadBytes.size)
    buffer.putInt(crcValue.toInt())
    return out
  }

  fun decodeOuterFrame(
    frameBytes: ByteArray,
    expectedMaxOuterBytes: Int? = null,
  ): DecodedOuterFrame {
    val upperBound =
      if (expectedMaxOuterBytes != null) {
        minOf(expectedMaxOuterBytes, BleProtocolConstants.MAX_OUTER_WIRE_FRAME_BYTES)
      } else {
        BleProtocolConstants.MAX_OUTER_WIRE_FRAME_BYTES
      }
    require(frameBytes.size in BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES..upperBound) {
      "Outer frame size ${frameBytes.size} out of bounds (${BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES}..$upperBound)"
    }

    // Validate header magic, frameType, version, and length strictly BEFORE allocating payloadBytes.
    require(
      frameBytes[0] == BleProtocolConstants.OUTER_FRAME_MAGIC_0 &&
        frameBytes[1] == BleProtocolConstants.OUTER_FRAME_MAGIC_1,
    ) {
      "Invalid outer frame magic"
    }

    val frameType =
      BleFrameType.fromCodeOrNull(frameBytes[2])
        ?: throw IllegalArgumentException("Unknown BLE frame type: 0x${(frameBytes[2].toInt() and 0xFF).toString(16)}")

    val version = frameBytes[3].toInt() and 0xFF
    require(version == BleProtocolConstants.PROTOCOL_VERSION_1) {
      "Unsupported BLE protocol version: $version"
    }

    val headerBuffer = ByteBuffer.wrap(frameBytes).order(ByteOrder.BIG_ENDIAN)
    val payloadLen = headerBuffer.getInt(4)
    val maxPayload = maxPayloadBytesFor(frameType)
    require(payloadLen in 1..maxPayload) {
      "Declared payload length $payloadLen out of bounds for $frameType (1..$maxPayload)"
    }
    val expectedTotalBytes = BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES + payloadLen
    require(frameBytes.size == expectedTotalBytes) {
      "Outer frame length ${frameBytes.size} does not match expected $expectedTotalBytes"
    }

    val crcOffset = BleProtocolConstants.OUTER_FRAME_HEADER_BYTES + payloadLen
    val expectedCrc = headerBuffer.getInt(crcOffset).toLong() and 0xFFFF_FFFFL
    val actualCrc = computeCrc32(frameBytes, 0, crcOffset)
    require(actualCrc == expectedCrc) {
      "Outer frame CRC32 mismatch"
    }

    val payloadCopy = frameBytes.copyOfRange(BleProtocolConstants.OUTER_FRAME_HEADER_BYTES, crcOffset)
    return DecodedOuterFrame(
      frameType = frameType,
      protocolVersion = version,
      payloadBytes = payloadCopy,
    )
  }

  fun encodeWireEnvelope(envelope: MeshEnvelope): ByteArray {
    // Preserve existing OriginSignedPacket bytes verbatim; encode only if absent on a newly constructed packet.
    val originRawBytes =
      envelope.originPacketRawBytes ?: CanonicalMessageCodec.encodeOriginPacket(envelope.originPacket)
    val hop = envelope.hopHeader
    validateWireEnvelopeFields(
      originRawBytes = originRawBytes,
      hopCount = hop.hopCount,
      remainingTtlSeconds = hop.remainingTtlSeconds,
      relayerDeviceId = hop.relayerDeviceId,
      relayerPublicKey = hop.relayerPublicKey,
      previousHopHeaderHash = hop.previousHopHeaderHash,
      hopSignature = hop.hopSignature,
    )

    val proto =
      BleWireEnvelope
        .newBuilder()
        .setOriginPacketRawBytes(ByteString.copyFrom(originRawBytes))
        .setHopCount(hop.hopCount)
        .setRemainingTtlSeconds(hop.remainingTtlSeconds)
        .setRelayerDeviceId(hop.relayerDeviceId)
        .setRelayerPublicKey(ByteString.copyFrom(hop.relayerPublicKey))
        .setPreviousHopHeaderHash(ByteString.copyFrom(hop.previousHopHeaderHash))
        .setHopSignature(ByteString.copyFrom(hop.hopSignature))
        .build()

    val encoded = proto.toByteArray()
    require(encoded.size <= BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES) {
      "Serialized BleWireEnvelope ${encoded.size} exceeds ${BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES} bytes"
    }
    return encoded
  }

  fun decodeWireEnvelope(payloadBytes: ByteArray): MeshEnvelope {
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES) {
      "BleWireEnvelope payload size ${payloadBytes.size} out of bounds (1..${BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES})"
    }

    val proto = BleWireEnvelope.parseFrom(payloadBytes)
    val originRawBytes = proto.originPacketRawBytes.toByteArray()
    val relayerPubKey = proto.relayerPublicKey.toByteArray()
    val prevHash = proto.previousHopHeaderHash.toByteArray()
    val hopSig = proto.hopSignature.toByteArray()

    validateWireEnvelopeFields(
      originRawBytes = originRawBytes,
      hopCount = proto.hopCount,
      remainingTtlSeconds = proto.remainingTtlSeconds,
      relayerDeviceId = proto.relayerDeviceId,
      relayerPublicKey = relayerPubKey,
      previousHopHeaderHash = prevHash,
      hopSignature = hopSig,
    )

    val decodedOrigin = CanonicalMessageCodec.decodeOriginPacket(originRawBytes)
    return MeshEnvelope(
      originPacket = decodedOrigin,
      hopHeader =
        MutableHopHeader(
          hopCount = proto.hopCount,
          remainingTtlSeconds = proto.remainingTtlSeconds,
          relayerDeviceId = proto.relayerDeviceId,
          relayerPublicKey = relayerPubKey,
          previousHopHeaderHash = prevHash,
          hopSignature = hopSig,
        ),
      // Keep original wire bytes verbatim so forwarding never reserializes OriginSignedPacket.
      originPacketRawBytes = originRawBytes,
    )
  }

  fun encodeAuthFrame(frame: BleAuthFrame): ByteArray {
    validateAuthFrame(frame)
    val encoded = frame.toByteArray()
    require(encoded.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
      "BleAuthFrame size ${encoded.size} exceeds ${BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES} bytes"
    }
    return encoded
  }

  fun decodeAuthFrame(payloadBytes: ByteArray): BleAuthFrame {
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
      "BleAuthFrame payload size ${payloadBytes.size} out of bounds (1..${BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES})"
    }
    val parsed = BleAuthFrame.parseFrom(payloadBytes)
    validateAuthFrame(parsed)
    return parsed
  }

  fun encodeInventoryFrame(frame: BleInventoryFrame): ByteArray {
    validateInventoryFrame(frame)
    val encoded = frame.toByteArray()
    require(encoded.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
      "BleInventoryFrame size ${encoded.size} exceeds ${BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES} bytes"
    }
    return encoded
  }

  fun decodeInventoryFrame(payloadBytes: ByteArray): BleInventoryFrame {
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
      "BleInventoryFrame payload size ${payloadBytes.size} out of bounds (1..${BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES})"
    }
    val parsed = BleInventoryFrame.parseFrom(payloadBytes)
    validateInventoryFrame(parsed)
    return parsed
  }

  fun encodeTransferAckFrame(frame: BleTransferAckFrame): ByteArray {
    validateTransferAckFrame(frame)
    val encoded = frame.toByteArray()
    require(encoded.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
      "BleTransferAckFrame size ${encoded.size} exceeds ${BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES} bytes"
    }
    return encoded
  }

  fun decodeTransferAckFrame(payloadBytes: ByteArray): BleTransferAckFrame {
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
      "BleTransferAckFrame payload size ${payloadBytes.size} out of bounds (1..${BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES})"
    }
    val parsed = BleTransferAckFrame.parseFrom(payloadBytes)
    validateTransferAckFrame(parsed)
    return parsed
  }

  private fun validateWireEnvelopeFields(
    originRawBytes: ByteArray,
    hopCount: Int,
    remainingTtlSeconds: Long,
    relayerDeviceId: String,
    relayerPublicKey: ByteArray,
    previousHopHeaderHash: ByteArray,
    hopSignature: ByteArray,
  ) {
    require(originRawBytes.isNotEmpty() && originRawBytes.size <= BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES) {
      "originPacketRawBytes size ${originRawBytes.size} out of bounds"
    }
    require(hopCount >= 0) { "hopCount must be >= 0, was $hopCount" }
    require(remainingTtlSeconds > 0L) { "remainingTtlSeconds must be > 0, was $remainingTtlSeconds" }
    val relayerIdBytes = relayerDeviceId.toByteArray(Charsets.UTF_8)
    require(relayerIdBytes.isNotEmpty() && relayerIdBytes.size <= CanonicalMessageCodec.MAX_DEVICE_ID_BYTES) {
      "relayerDeviceId UTF-8 byte length out of bounds: ${relayerIdBytes.size}"
    }
    require(relayerPublicKey.isNotEmpty() && relayerPublicKey.size <= EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES) {
      "relayerPublicKey size out of bounds: ${relayerPublicKey.size}"
    }
    require(previousHopHeaderHash.size == BleProtocolConstants.SHA256_HASH_BYTES) {
      "previousHopHeaderHash must be ${BleProtocolConstants.SHA256_HASH_BYTES} bytes, was ${previousHopHeaderHash.size}"
    }
    require(hopSignature.isNotEmpty() && hopSignature.size <= EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES) {
      "hopSignature size out of bounds: ${hopSignature.size}"
    }
  }

  private fun validateAuthFrame(frame: BleAuthFrame) {
    when (frame.variantCase) {
      BleAuthFrame.VariantCase.HELLO_INIT -> {
        val init = frame.helloInit
        require(init.protocolVersion == BleProtocolConstants.PROTOCOL_VERSION_1) {
          "Unsupported HelloInit protocol version: ${init.protocolVersion}"
        }
        require(init.role == BlePeerRole.BLE_PEER_ROLE_CLIENT) {
          "HelloInit role must be CLIENT, was ${init.role}"
        }
        validateDeviceId(init.clientDeviceId)
        validatePublicKey(init.clientIdentityPublicKey)
        validatePublicKey(init.clientEphemeralPublicKey)
        require(init.clientNonce.size() == BleProtocolConstants.HANDSHAKE_NONCE_BYTES) {
          "HelloInit clientNonce must be ${BleProtocolConstants.HANDSHAKE_NONCE_BYTES} bytes"
        }
        require(init.sessionContext.size() == BleProtocolConstants.SESSION_CONTEXT_BYTES) {
          "HelloInit sessionContext must be ${BleProtocolConstants.SESSION_CONTEXT_BYTES} bytes"
        }
      }
      BleAuthFrame.VariantCase.HELLO_CHALLENGE -> {
        val challenge = frame.helloChallenge
        require(challenge.role == BlePeerRole.BLE_PEER_ROLE_SERVER) {
          "HelloChallenge role must be SERVER, was ${challenge.role}"
        }
        validateDeviceId(challenge.serverDeviceId)
        validatePublicKey(challenge.serverIdentityPublicKey)
        validatePublicKey(challenge.serverEphemeralPublicKey)
        require(challenge.serverNonce.size() == BleProtocolConstants.HANDSHAKE_NONCE_BYTES) {
          "HelloChallenge serverNonce must be ${BleProtocolConstants.HANDSHAKE_NONCE_BYTES} bytes"
        }
        validateSignature(challenge.serverTranscriptSignature)
      }
      BleAuthFrame.VariantCase.HELLO_PROVE -> {
        validateSignature(frame.helloProve.clientTranscriptSignature)
      }
      BleAuthFrame.VariantCase.HELLO_CONFIRM ->
        validateConfirmation(frame.helloConfirm.confirmMagic, frame.helloConfirm.transcriptHash)
      BleAuthFrame.VariantCase.HELLO_CONFIRM_ACK ->
        validateConfirmation(frame.helloConfirmAck.confirmMagic, frame.helloConfirmAck.transcriptHash)
      BleAuthFrame.VariantCase.HELLO_CONFIRM_COMPLETE ->
        validateConfirmation(frame.helloConfirmComplete.confirmMagic, frame.helloConfirmComplete.transcriptHash)
      BleAuthFrame.VariantCase.HELLO_CONFIRM_FINAL_ACK ->
        validateConfirmation(frame.helloConfirmFinalAck.confirmMagic, frame.helloConfirmFinalAck.transcriptHash)
      BleAuthFrame.VariantCase.HELLO_SESSION_READY ->
        validateConfirmation(frame.helloSessionReady.confirmMagic, frame.helloSessionReady.transcriptHash)
      BleAuthFrame.VariantCase.VARIANT_NOT_SET,
      null,
      -> throw IllegalArgumentException("BleAuthFrame variant is not set or unrecognized")
    }
  }

  private fun validateInventoryFrame(frame: BleInventoryFrame) {
    when (frame.variantCase) {
      BleInventoryFrame.VariantCase.SUMMARY -> {
        val summary = frame.summary
        val totalIds = summary.criticalMessageIdsCount + summary.candidateMessageIdsCount
        require(totalIds <= BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
          "InventorySummary ID count $totalIds exceeds ${BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME}"
        }
        summary.criticalMessageIdsList.forEach { validateBinaryUuid(it) }
        summary.candidateMessageIdsList.forEach { validateBinaryUuid(it) }
      }
      BleInventoryFrame.VariantCase.WANT_IDS -> {
        val want = frame.wantIds
        require(want.wantedMessageIdsCount in 1..BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
          "WantIds count ${want.wantedMessageIdsCount} out of bounds (1..${BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME})"
        }
        require(want.roundIndex in 1..BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION) {
          "WantIds roundIndex ${want.roundIndex} out of bounds (1..${BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION})"
        }
        want.wantedMessageIdsList.forEach { validateBinaryUuid(it) }
      }
      BleInventoryFrame.VariantCase.VARIANT_NOT_SET,
      null,
      -> throw IllegalArgumentException("BleInventoryFrame variant is not set or unrecognized")
    }
  }

  private fun validateTransferAckFrame(frame: BleTransferAckFrame) {
    validateBinaryUuid(frame.messageId)
    require(
      frame.status != BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_UNSPECIFIED &&
        frame.status != BleTransferAckStatus.UNRECOGNIZED,
    ) {
      "Invalid BleTransferAckStatus: ${frame.statusValue}"
    }
  }

  private fun validateDeviceId(deviceId: String) {
    val utf8 = deviceId.toByteArray(Charsets.UTF_8)
    require(utf8.isNotEmpty() && utf8.size <= CanonicalMessageCodec.MAX_DEVICE_ID_BYTES) {
      "Device ID byte length out of bounds: ${utf8.size}"
    }
  }

  private fun validatePublicKey(bytes: ByteString) {
    require(bytes.size() in 1..EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES) {
      "Public key length out of bounds: ${bytes.size()}"
    }
  }

  private fun validateSignature(bytes: ByteString) {
    require(bytes.size() in 1..EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES) {
      "Signature length out of bounds: ${bytes.size()}"
    }
  }

  private fun validateConfirmation(
    magic: ByteString,
    transcriptHash: ByteString,
  ) {
    require(magic.size() in 1..32) { "Confirmation magic length out of bounds: ${magic.size()}" }
    require(transcriptHash.size() == BleProtocolConstants.SHA256_HASH_BYTES) {
      "transcriptHash must be ${BleProtocolConstants.SHA256_HASH_BYTES} bytes, was ${transcriptHash.size()}"
    }
  }

  private fun validateBinaryUuid(bytes: ByteString) {
    require(bytes.size() == BleProtocolConstants.UUID_BINARY_BYTES) {
      "Binary UUID must be ${BleProtocolConstants.UUID_BINARY_BYTES} bytes, was ${bytes.size()}"
    }
  }

  private fun computeCrc32(
    bytes: ByteArray,
    offset: Int,
    length: Int,
  ): Long =
    CRC32().run {
      update(bytes, offset, length)
      value
    }
}
