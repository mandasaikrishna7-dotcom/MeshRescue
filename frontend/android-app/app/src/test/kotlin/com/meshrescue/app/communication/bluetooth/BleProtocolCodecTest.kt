package com.meshrescue.app.communication.bluetooth

import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import com.meshrescue.app.communication.bluetooth.proto.BleAuthFrame
import com.meshrescue.app.communication.bluetooth.proto.BleInventoryFrame
import com.meshrescue.app.communication.bluetooth.proto.BlePeerRole
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckFrame
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckStatus
import com.meshrescue.app.communication.bluetooth.proto.BleWireEnvelope
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.EnvelopeVerificationResult
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageType
import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.UserRole
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleProtocolCodecTest {
  private val uuidGen = UuidV7Generator(timeProvider = { 1_735_200_000_000L })
  private val securityProcessor = EnvelopeSecurityProcessor()

  @Test
  fun centralizedConstants_matchApprovedSpecification() {
    assertEquals("6868e600-b21b-48dc-9c40-d771ed0f2266", BleProtocolConstants.MESHRESCUE_SERVICE_UUID.toString())
    assertEquals("5fdc10de-a603-445d-9450-50e0c3ba04f2", BleProtocolConstants.CHAR_PEER_AUTH_UUID.toString())
    assertEquals("36dd740c-fc9e-430f-ac14-d12d1aae081e", BleProtocolConstants.CHAR_INVENTORY_UUID.toString())
    assertEquals("7eb35e52-80e8-4380-80c0-3eae2d957fb8", BleProtocolConstants.CHAR_DATA_TX_UUID.toString())
    assertEquals("544e291d-4d43-4361-abb8-6d8a0352583f", BleProtocolConstants.CHAR_DATA_RX_UUID.toString())
    assertEquals("45c338b0-1bdc-4a7b-9a5b-1d22c85c53dc", BleProtocolConstants.CHAR_TRANSFER_ACK_UUID.toString())

    assertEquals(1, BleProtocolConstants.PROTOCOL_VERSION_1)
    assertEquals(12, BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES)
    assertEquals(2_048, BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES)
    assertEquals(2_060, BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES)
    assertEquals(2_088, BleProtocolConstants.MAX_ENCRYPTED_CONTROL_BYTES)
    assertEquals(4_096, BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES)
    assertEquals(4_108, BleProtocolConstants.MAX_OUTER_WIRE_FRAME_BYTES)
    assertEquals(4_136, BleProtocolConstants.MAX_ENCRYPTED_LINK_UNIT_BYTES)
    assertEquals(28, BleProtocolConstants.AES_GCM_OVERHEAD_BYTES)
    assertEquals(14, BleProtocolConstants.ATT_MIN_CHUNK_DATA_BYTES)
    assertEquals(296, BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA)
    assertEquals(150, BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL)
    assertEquals(148, BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH)
    assertEquals(64, BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME)
    assertEquals(4, BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION)
    assertEquals(2_048, BleProtocolConstants.MAX_FRAMES_PER_SESSION)
    assertEquals(300_000L, BleProtocolConstants.MAX_SESSION_DURATION_MS)
    assertEquals(4_000L, BleProtocolConstants.HANDSHAKE_TIMEOUT_MS)
    assertEquals(60_000L, BleProtocolConstants.PEER_FAILURE_COOLDOWN_MS)
  }

  @Test
  fun wireEnvelope_roundTripsPreservingOriginPacketBytesVerbatim() {
    val originSigner = SoftwareEcdsaMessageSigner()
    val relayerSigner = SoftwareEcdsaMessageSigner()
    val request = sampleEmergencyRequest(uuidGen.nextId())
    val hop0 =
      securityProcessor.createSignedEnvelope(
        messageId = uuidGen.nextId(),
        correlationRequestId = request.id,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = 1_735_200_000_000L,
        initialTtlSeconds = 3_600L,
        maxHops = 6,
        sequenceNumber = 1L,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(request),
        signer = originSigner,
      )
    val hop1 = securityProcessor.forwardEnvelope(hop0, newRemainingTtlSeconds = 3_590L, relayerSigner = relayerSigner)

    val wireBytes = BleProtocolCodec.encodeWireEnvelope(hop1)
    val outerBytes = BleProtocolCodec.encodeOuterFrame(BleFrameType.MESH_ENVELOPE, wireBytes)
    val decodedOuter = BleProtocolCodec.decodeOuterFrame(outerBytes)
    assertEquals(BleFrameType.MESH_ENVELOPE, decodedOuter.frameType)
    assertEquals(BleProtocolConstants.PROTOCOL_VERSION_1, decodedOuter.protocolVersion)

    val decodedEnvelope = BleProtocolCodec.decodeWireEnvelope(decodedOuter.payloadBytes)
    assertArrayEquals(hop1.originPacketRawBytes, decodedEnvelope.originPacketRawBytes)
    assertEquals(hop1.originPacket, decodedEnvelope.originPacket)
    assertEquals(hop1.hopHeader, decodedEnvelope.hopHeader)
    assertEquals(EnvelopeVerificationResult.Valid, securityProcessor.verifyEnvelope(decodedEnvelope))
  }

  @Test
  fun allAuthInventoryAndTransferAckVariants_roundTripCleanly() {
    val client = SoftwareEcdsaMessageSigner()
    val server = SoftwareEcdsaMessageSigner()
    val nonce = ByteArray(16) { it.toByte() }
    val hash = ByteArray(32) { (it + 1).toByte() }
    val sig = client.sign(hash)
    val sessionCtx = ByteArray(18) { 0x42 }

    val authVariants =
      listOf(
        BleAuthFrame
          .newBuilder()
          .setHelloInit(
            BleAuthFrame.HelloInit
              .newBuilder()
              .setProtocolVersion(1)
              .setRole(BlePeerRole.BLE_PEER_ROLE_CLIENT)
              .setClientDeviceId(client.deviceId)
              .setClientIdentityPublicKey(ByteString.copyFrom(client.publicKeyBytes))
              .setClientEphemeralPublicKey(ByteString.copyFrom(client.publicKeyBytes))
              .setClientNonce(ByteString.copyFrom(nonce))
              .setClientCapabilitiesMask(0x03)
              .setSessionContext(ByteString.copyFrom(sessionCtx))
              .build(),
          ).build(),
        BleAuthFrame
          .newBuilder()
          .setHelloChallenge(
            BleAuthFrame.HelloChallenge
              .newBuilder()
              .setRole(BlePeerRole.BLE_PEER_ROLE_SERVER)
              .setServerDeviceId(server.deviceId)
              .setServerIdentityPublicKey(ByteString.copyFrom(server.publicKeyBytes))
              .setServerEphemeralPublicKey(ByteString.copyFrom(server.publicKeyBytes))
              .setServerNonce(ByteString.copyFrom(nonce))
              .setServerCapabilitiesMask(0x01)
              .setServerTranscriptSignature(ByteString.copyFrom(sig))
              .build(),
          ).build(),
        BleAuthFrame
          .newBuilder()
          .setHelloProve(
            BleAuthFrame.HelloProve
              .newBuilder()
              .setClientTranscriptSignature(ByteString.copyFrom(sig))
              .build(),
          ).build(),
        confirmAuthFrame("MR_OK_V1", hash) { builder, inner -> builder.setHelloConfirm(BleAuthFrame.HelloConfirm.newBuilder().setConfirmMagic(inner.first).setTranscriptHash(inner.second)) },
        confirmAuthFrame("MR_ACK_V1", hash) { builder, inner -> builder.setHelloConfirmAck(BleAuthFrame.HelloConfirmAck.newBuilder().setConfirmMagic(inner.first).setTranscriptHash(inner.second)) },
        confirmAuthFrame("MR_COMPLETE_V1", hash) { builder, inner -> builder.setHelloConfirmComplete(BleAuthFrame.HelloConfirmComplete.newBuilder().setConfirmMagic(inner.first).setTranscriptHash(inner.second)) },
        confirmAuthFrame("MR_FINAL_ACK_V1", hash) { builder, inner -> builder.setHelloConfirmFinalAck(BleAuthFrame.HelloConfirmFinalAck.newBuilder().setConfirmMagic(inner.first).setTranscriptHash(inner.second)) },
        confirmAuthFrame("MR_SESSION_READY_V1", hash) { builder, inner -> builder.setHelloSessionReady(BleAuthFrame.HelloSessionReady.newBuilder().setConfirmMagic(inner.first).setTranscriptHash(inner.second)) },
      )

    authVariants.forEach { variant ->
      val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, BleProtocolCodec.encodeAuthFrame(variant))
      val decodedOuter = BleProtocolCodec.decodeOuterFrame(outer, BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES)
      assertEquals(variant, BleProtocolCodec.decodeAuthFrame(decodedOuter.payloadBytes))
    }

    val idBytes = ByteString.copyFrom(UuidV7Generator.toBytes(uuidGen.nextId()))
    val summary =
      BleInventoryFrame
        .newBuilder()
        .setSummary(
          BleInventoryFrame.InventorySummary
            .newBuilder()
            .setInventoryDigest32(0x12345678)
            .addCriticalMessageIds(idBytes)
            .addCandidateMessageIds(idBytes)
            .setPageIndex(0)
            .setHasMorePages(false)
            .build(),
        ).build()
    val want =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .addWantedMessageIds(idBytes)
            .setRoundIndex(1)
            .build(),
        ).build()

    listOf(summary, want).forEach { inv ->
      val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.INVENTORY, BleProtocolCodec.encodeInventoryFrame(inv))
      val decodedOuter = BleProtocolCodec.decodeOuterFrame(outer, BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES)
      assertEquals(inv, BleProtocolCodec.decodeInventoryFrame(decodedOuter.payloadBytes))
    }

    val validStatuses =
      listOf(
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED,
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_DUPLICATE_ALREADY_SEEN,
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_INVALID,
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_EXPIRED,
      )
    validStatuses.forEach { status ->
      val ack = BleTransferAckFrame.newBuilder().setMessageId(idBytes).setStatus(status).build()
      val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.TRANSFER_ACK, BleProtocolCodec.encodeTransferAckFrame(ack))
      val decodedOuter = BleProtocolCodec.decodeOuterFrame(outer, BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES)
      assertEquals(ack, BleProtocolCodec.decodeTransferAckFrame(decodedOuter.payloadBytes))
    }
  }

  @Test
  fun outerFrameValidation_rejectsUnknownTypeUnsupportedVersionBadMagicAndBadCrc() {
    val ackBytes =
      BleProtocolCodec.encodeTransferAckFrame(
        BleTransferAckFrame
          .newBuilder()
          .setMessageId(ByteString.copyFrom(UuidV7Generator.toBytes(uuidGen.nextId())))
          .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED)
          .build(),
      )
    val validOuter = BleProtocolCodec.encodeOuterFrame(BleFrameType.TRANSFER_ACK, ackBytes)

    // Invalid magic
    val badMagic = validOuter.copyOf().apply { this[1] = 'X'.code.toByte() }
    assertThrows(IllegalArgumentException::class.java) { BleProtocolCodec.decodeOuterFrame(badMagic) }

    // Unknown frame type
    val unknownType = validOuter.copyOf().apply { this[2] = 0x7F.toByte() }
    assertThrows(IllegalArgumentException::class.java) { BleProtocolCodec.decodeOuterFrame(unknownType) }

    // Unsupported protocol version
    val badVersion = validOuter.copyOf().apply { this[3] = 2.toByte() }
    assertThrows(IllegalArgumentException::class.java) { BleProtocolCodec.decodeOuterFrame(badVersion) }

    // Corrupted CRC32
    val badCrc = validOuter.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0x01).toByte() }
    assertThrows(IllegalArgumentException::class.java) { BleProtocolCodec.decodeOuterFrame(badCrc) }

    // Length mismatch (trailing byte)
    val withTrailing = validOuter + byteArrayOf(0x00)
    assertThrows(IllegalArgumentException::class.java) { BleProtocolCodec.decodeOuterFrame(withTrailing) }

    // Oversized declared payloadLen before allocation (even in a short frame)
    val spoofedHugeLen =
      ByteArray(12).apply {
        val buf = ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN)
        buf.put(BleProtocolConstants.OUTER_FRAME_MAGIC_0)
        buf.put(BleProtocolConstants.OUTER_FRAME_MAGIC_1)
        buf.put(BleFrameType.MESH_ENVELOPE.code)
        buf.put(1.toByte())
        buf.putInt(Int.MAX_VALUE)
        buf.putInt(0)
      }
    assertThrows(IllegalArgumentException::class.java) { BleProtocolCodec.decodeOuterFrame(spoofedHugeLen) }
  }

  @Test
  fun controlAndDataBoundaries_acceptMaxAndRejectOverLimitBeforeParsing() {
    // Exact 2,048 B control payload -> 2,060 B outer frame succeeds; 2,049 B fails
    val maxControlPayload = ByteArray(BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) { 0x11 }
    val maxControlOuter = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, maxControlPayload)
    assertEquals(BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES, maxControlOuter.size)
    assertEquals(
      BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES,
      BleProtocolCodec.decodeOuterFrame(maxControlOuter, BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES).payloadBytes.size,
    )

    val overControlPayload = ByteArray(BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES + 1) { 0x11 }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, overControlPayload)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeOuterFrame(ByteArray(BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES + 1), BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES)
    }

    // Exact 4,096 B data payload -> 4,108 B outer frame succeeds; 4,097 B fails
    val maxDataPayload = ByteArray(BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES) { 0x22 }
    val maxDataOuter = BleProtocolCodec.encodeOuterFrame(BleFrameType.MESH_ENVELOPE, maxDataPayload)
    assertEquals(BleProtocolConstants.MAX_OUTER_WIRE_FRAME_BYTES, maxDataOuter.size)
    assertEquals(
      BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES,
      BleProtocolCodec.decodeOuterFrame(maxDataOuter).payloadBytes.size,
    )

    val overDataPayload = ByteArray(BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES + 1) { 0x22 }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeOuterFrame(BleFrameType.MESH_ENVELOPE, overDataPayload)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeWireEnvelope(overDataPayload)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(overControlPayload)
    }

    // Chunk header bounds check before allocation
    val validChunk =
      ByteBuffer
        .allocate(6)
        .order(ByteOrder.BIG_ENDIAN)
        .putShort(1)
        .putShort(0)
        .putShort(BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA.toShort())
        .array()
    assertEquals(296, BleProtocolCodec.parseChunkHeader(validChunk).totalChunks)

    val overMaxChunk =
      ByteBuffer
        .allocate(6)
        .order(ByteOrder.BIG_ENDIAN)
        .putShort(1)
        .putShort(0)
        .putShort((BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA + 1).toShort())
        .array()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(overMaxChunk)
    }
  }

  @Test
  fun malformedProtobufAndConstraintViolations_areRejected() {
    // Truncated/malformed protobuf wire bytes
    assertThrows(InvalidProtocolBufferException::class.java) {
      BleProtocolCodec.decodeWireEnvelope(byteArrayOf(0x0A, 0x7F, 0x01, 0x02))
    }

    // Empty oneof variants / UNSPECIFIED enum status
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(BleAuthFrame.getDefaultInstance().toByteArray().let { byteArrayOf(0x08, 0x00) })
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(byteArrayOf(0x08, 0x00))
    }
    val unspecifiedAck =
      BleTransferAckFrame
        .newBuilder()
        .setMessageId(ByteString.copyFrom(UuidV7Generator.toBytes(uuidGen.nextId())))
        .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_UNSPECIFIED)
        .build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeTransferAckFrame(unspecifiedAck)
    }

    // Exceeding WANT_IDS > 64 or round > 4
    val validId = ByteString.copyFrom(UuidV7Generator.toBytes(uuidGen.nextId()))
    val tooManyWantIds =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .apply { repeat(BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME + 1) { addWantedMessageIds(validId) } }
            .setRoundIndex(1)
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(tooManyWantIds)
    }

    val invalidRound =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .addWantedMessageIds(validId)
            .setRoundIndex(BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION + 1)
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(invalidRound)
    }
  }

  @Test
  fun unknownProtobufFields_withinBoundsPreserveForwardCompatibility() {
    val signer = SoftwareEcdsaMessageSigner()
    val request = sampleEmergencyRequest(uuidGen.nextId())
    val envelope =
      securityProcessor.createSignedEnvelope(
        messageId = uuidGen.nextId(),
        correlationRequestId = request.id,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = 1_735_200_000_000L,
        initialTtlSeconds = 3_600L,
        maxHops = 6,
        sequenceNumber = 1L,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(request),
        signer = signer,
      )

    // Append unknown varint field #50: tag = (50 << 3) | 0 = 400 -> varint [0x90, 0x03], value = 0x2A
    val wireWithUnknownField = BleProtocolCodec.encodeWireEnvelope(envelope) + byteArrayOf(0x90.toByte(), 0x03, 0x2A)
    assertTrue(wireWithUnknownField.size <= BleProtocolConstants.MAX_BLE_ENVELOPE_BYTES)

    val decoded = BleProtocolCodec.decodeWireEnvelope(wireWithUnknownField)
    assertArrayEquals(envelope.originPacketRawBytes, decoded.originPacketRawBytes)
    assertEquals(envelope.hopHeader, decoded.hopHeader)
    assertEquals(EnvelopeVerificationResult.Valid, securityProcessor.verifyEnvelope(decoded))

    val ackBytesWithUnknown =
      BleProtocolCodec.encodeTransferAckFrame(
        BleTransferAckFrame
          .newBuilder()
          .setMessageId(ByteString.copyFrom(UuidV7Generator.toBytes(request.id)))
          .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED)
          .build(),
      ) + byteArrayOf(0x90.toByte(), 0x03, 0x07)
    val decodedAck = BleProtocolCodec.decodeTransferAckFrame(ackBytesWithUnknown)
    assertEquals(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED, decodedAck.status)
  }

  private fun confirmAuthFrame(
    magic: String,
    hash: ByteArray,
    setter: (BleAuthFrame.Builder, Pair<ByteString, ByteString>) -> BleAuthFrame.Builder,
  ): BleAuthFrame =
    setter(
      BleAuthFrame.newBuilder(),
      ByteString.copyFromUtf8(magic) to ByteString.copyFrom(hash),
    ).build()

  private fun sampleEmergencyRequest(id: String) =
    EmergencyRequest(
      id = id,
      category = EmergencyCategory.RESCUE,
      severity = EmergencySeverity.CRITICAL,
      affectedPeople = 2,
      locationNote = "Pier 4",
      details = "Stranded on roof",
      status = EmergencyStatus.SAVED_LOCALLY,
      createdAtEpochMs = 1_735_200_000_000L,
      updatedAtEpochMs = 1_735_200_000_000L,
    )
}
