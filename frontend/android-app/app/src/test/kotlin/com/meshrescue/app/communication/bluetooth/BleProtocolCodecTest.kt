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
import java.util.zip.CRC32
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
  fun outerFrameCodec_rejectsTruncatedEmptyPayloadBadEncodeVersionsAndDefaultControlLimit() {
    // 1. Truncated frame (< 12 bytes)
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeOuterFrame(ByteArray(BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES - 1))
    }

    // 2. 12-byte frame with payloadLen = 0 and valid header + CRC32
    val zeroPayloadFrame = buildRawOuterFrame(BleFrameType.AUTH.code, BleProtocolConstants.PROTOCOL_VERSION_1, ByteArray(0))
    assertEquals(BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES, zeroPayloadFrame.size)
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeOuterFrame(zeroPayloadFrame)
    }

    // 3. encodeOuterFrame rejects unsupported protocol versions 0 and 2
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeOuterFrame(BleFrameType.TRANSFER_ACK, byteArrayOf(0x01), protocolVersion = 0)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeOuterFrame(BleFrameType.TRANSFER_ACK, byteArrayOf(0x01), protocolVersion = 2)
    }

    // 4. encodeOuterFrame rejects an empty payload
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, ByteArray(0))
    }

    // 5. decodeOuterFrame enforces default 2,060-byte control cap when expectedMaxOuterBytes is omitted
    val oversizedAuthOuter =
      buildRawOuterFrame(
        frameTypeCode = BleFrameType.AUTH.code,
        version = BleProtocolConstants.PROTOCOL_VERSION_1,
        payloadBytes = ByteArray(BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES + 1) { 0x11 },
      )
    assertEquals(BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES + 1, oversizedAuthOuter.size)
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeOuterFrame(oversizedAuthOuter)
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
  fun inventorySummary_rejectsMoreThan64CombinedCriticalAndCandidateIds() {
    val overLimitSummary =
      BleInventoryFrame
        .newBuilder()
        .setSummary(
          BleInventoryFrame.InventorySummary
            .newBuilder()
            .setInventoryDigest32(0x01020304)
            .apply {
              repeat(32) { addCriticalMessageIds(newBinaryUuid()) }
              repeat(33) { addCandidateMessageIds(newBinaryUuid()) }
            }.setPageIndex(0)
            .setHasMorePages(false)
            .build(),
        ).build()

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(overLimitSummary)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(overLimitSummary.toByteArray())
    }
  }

  @Test
  fun wantIds_acceptsExactly64MessageIdsAtRound4() {
    val maxValidWantIds =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .apply {
              repeat(BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
                addWantedMessageIds(newBinaryUuid())
              }
            }.setRoundIndex(BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION)
            .build(),
        ).build()

    val encoded = BleProtocolCodec.encodeInventoryFrame(maxValidWantIds)
    val decoded = BleProtocolCodec.decodeInventoryFrame(encoded)
    assertEquals(maxValidWantIds, decoded)
    assertEquals(64, decoded.wantIds.wantedMessageIdsCount)
    assertEquals(4, decoded.wantIds.roundIndex)
  }

  @Test
  fun wantIds_rejectsZeroMessageIds() {
    val emptyWantIds =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .setRoundIndex(1)
            .build(),
        ).build()

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(emptyWantIds)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(emptyWantIds.toByteArray())
    }
  }

  @Test
  fun wantIds_rejectsZeroRoundIndex() {
    val zeroRoundWantIds =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .addWantedMessageIds(newBinaryUuid())
            .setRoundIndex(0)
            .build(),
        ).build()

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(zeroRoundWantIds)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(zeroRoundWantIds.toByteArray())
    }
  }

  @Test
  fun transferAckFrame_rejectsInvalidBinaryUuidLengthOnEncodeAndDecode() {
    val malformedAck =
      BleTransferAckFrame
        .newBuilder()
        .setMessageId(ByteString.copyFrom(ByteArray(15) { 0x01 }))
        .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED)
        .build()

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeTransferAckFrame(malformedAck)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeTransferAckFrame(malformedAck.toByteArray())
    }
  }

  @Test
  fun inventorySummary_rejectsInvalidCriticalAndCandidateBinaryUuidLengths() {
    val badUuid = ByteString.copyFrom(ByteArray(15) { 0x02 })

    val badCriticalSummary =
      BleInventoryFrame
        .newBuilder()
        .setSummary(
          BleInventoryFrame.InventorySummary
            .newBuilder()
            .setInventoryDigest32(0x11223344)
            .addCriticalMessageIds(badUuid)
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(badCriticalSummary)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(badCriticalSummary.toByteArray())
    }

    val badCandidateSummary =
      BleInventoryFrame
        .newBuilder()
        .setSummary(
          BleInventoryFrame.InventorySummary
            .newBuilder()
            .setInventoryDigest32(0x11223344)
            .addCriticalMessageIds(newBinaryUuid())
            .addCandidateMessageIds(badUuid)
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(badCandidateSummary)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(badCandidateSummary.toByteArray())
    }
  }

  @Test
  fun wantIds_rejectsInvalidBinaryUuidLengthOnEncodeAndDecode() {
    val badWantIds =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .addWantedMessageIds(newBinaryUuid())
            .addWantedMessageIds(ByteString.copyFrom(ByteArray(15) { 0x03 }))
            .setRoundIndex(1)
            .build(),
        ).build()

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeInventoryFrame(badWantIds)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeInventoryFrame(badWantIds.toByteArray())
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

  @Test
  fun authFrame_unknownProtobufFieldsWithinBoundsPreserveForwardCompatibility() {
    val authFrame =
      BleAuthFrame
        .newBuilder()
        .setHelloInit(validHelloInitBuilder().build())
        .build()

    // Append unknown varint field #50: tag = (50 << 3) | 0 = 400 -> varint [0x90, 0x03], value = 0x2A
    val unknownFieldBytes = byteArrayOf(0x90.toByte(), 0x03, 0x2A)
    val encodedWithUnknown = BleProtocolCodec.encodeAuthFrame(authFrame) + unknownFieldBytes
    assertTrue(encodedWithUnknown.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES)

    val decoded = BleProtocolCodec.decodeAuthFrame(encodedWithUnknown)
    assertEquals(BleAuthFrame.VariantCase.HELLO_INIT, decoded.variantCase)
    assertEquals(authFrame.helloInit, decoded.helloInit)

    val reencoded = BleProtocolCodec.encodeAuthFrame(decoded)
    assertArrayEquals(encodedWithUnknown, reencoded)
  }

  @Test
  fun inventoryFrame_unknownProtobufFieldsWithinBoundsPreserveForwardCompatibility() {
    val summaryFrame =
      BleInventoryFrame
        .newBuilder()
        .setSummary(
          BleInventoryFrame.InventorySummary
            .newBuilder()
            .setInventoryDigest32(0x13572468)
            .addCriticalMessageIds(newBinaryUuid())
            .addCandidateMessageIds(newBinaryUuid())
            .setPageIndex(1)
            .setHasMorePages(true)
            .build(),
        ).build()

    // Append unknown varint field #50: tag = (50 << 3) | 0 = 400 -> varint [0x90, 0x03], value = 0x2A
    val unknownFieldBytes = byteArrayOf(0x90.toByte(), 0x03, 0x2A)
    val summaryWithUnknown = BleProtocolCodec.encodeInventoryFrame(summaryFrame) + unknownFieldBytes
    assertTrue(summaryWithUnknown.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES)

    val decodedSummary = BleProtocolCodec.decodeInventoryFrame(summaryWithUnknown)
    assertEquals(BleInventoryFrame.VariantCase.SUMMARY, decodedSummary.variantCase)
    assertEquals(summaryFrame.summary, decodedSummary.summary)
    assertArrayEquals(summaryWithUnknown, BleProtocolCodec.encodeInventoryFrame(decodedSummary))

    val wantIdsFrame =
      BleInventoryFrame
        .newBuilder()
        .setWantIds(
          BleInventoryFrame.WantIds
            .newBuilder()
            .addWantedMessageIds(newBinaryUuid())
            .setRoundIndex(2)
            .build(),
        ).build()
    val wantWithUnknown = BleProtocolCodec.encodeInventoryFrame(wantIdsFrame) + unknownFieldBytes
    assertTrue(wantWithUnknown.size <= BleProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES)

    val decodedWant = BleProtocolCodec.decodeInventoryFrame(wantWithUnknown)
    assertEquals(BleInventoryFrame.VariantCase.WANT_IDS, decodedWant.variantCase)
    assertEquals(wantIdsFrame.wantIds, decodedWant.wantIds)
    assertArrayEquals(wantWithUnknown, BleProtocolCodec.encodeInventoryFrame(decodedWant))
  }

  @Test
  fun parseChunkHeader_rejectsShortInputZeroTotalChunksAndOutOfBoundsIndex() {
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(ByteArray(BleProtocolConstants.CHUNK_HEADER_BYTES - 1))
    }

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(buildChunkHeaderBytes(streamId = 1, chunkIndex = 0, totalChunks = 0))
    }

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(buildChunkHeaderBytes(streamId = 1, chunkIndex = 4, totalChunks = 4))
    }

    val valid = BleProtocolCodec.parseChunkHeader(buildChunkHeaderBytes(streamId = 0xABCD, chunkIndex = 3, totalChunks = 4))
    assertEquals(ChunkHeader(streamId = 0xABCD, chunkIndex = 3, totalChunks = 4), valid)
  }

  @Test
  fun parseChunkHeader_enforcesDefaultMaxEncryptedDataChunkCount() {
    val maxDataHeader =
      BleProtocolCodec.parseChunkHeader(
        buildChunkHeaderBytes(
          streamId = 42,
          chunkIndex = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA - 1,
          totalChunks = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA,
        ),
      )
    assertEquals(
      ChunkHeader(
        streamId = 42,
        chunkIndex = 295,
        totalChunks = 296,
      ),
      maxDataHeader,
    )

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(
        buildChunkHeaderBytes(
          streamId = 42,
          chunkIndex = 0,
          totalChunks = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_DATA + 1,
        ),
      )
    }
  }

  @Test
  fun parseChunkHeader_enforcesEncryptedAndUnencryptedControlChunkLimits() {
    val maxEncryptedControl =
      BleProtocolCodec.parseChunkHeader(
        chunkBytes =
          buildChunkHeaderBytes(
            streamId = 7,
            chunkIndex = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL - 1,
            totalChunks = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL,
          ),
        maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL,
      )
    assertEquals(
      ChunkHeader(streamId = 7, chunkIndex = 149, totalChunks = 150),
      maxEncryptedControl,
    )

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(
        chunkBytes =
          buildChunkHeaderBytes(
            streamId = 7,
            chunkIndex = 0,
            totalChunks = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL + 1,
          ),
        maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_ENCRYPTED_CONTROL,
      )
    }

    val maxUnencryptedControl =
      BleProtocolCodec.parseChunkHeader(
        chunkBytes =
          buildChunkHeaderBytes(
            streamId = 8,
            chunkIndex = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH - 1,
            totalChunks = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH,
          ),
        maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH,
      )
    assertEquals(
      ChunkHeader(streamId = 8, chunkIndex = 147, totalChunks = 148),
      maxUnencryptedControl,
    )

    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.parseChunkHeader(
        chunkBytes =
          buildChunkHeaderBytes(
            streamId = 8,
            chunkIndex = 0,
            totalChunks = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH + 1,
          ),
        maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH,
      )
    }
  }

  @Test
  fun wireEnvelope_rejectsNegativeHopCountOnEncodeAndDecode() {
    val validEnvelope = createValidEnvelope()
    val validProto = BleWireEnvelope.parseFrom(BleProtocolCodec.encodeWireEnvelope(validEnvelope))

    val invalidEncode = validEnvelope.copy(hopHeader = validEnvelope.hopHeader.copy(hopCount = -1))
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeWireEnvelope(invalidEncode)
    }

    val invalidDecodeBytes = validProto.toBuilder().setHopCount(-1).build().toByteArray()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeWireEnvelope(invalidDecodeBytes)
    }
  }

  @Test
  fun wireEnvelope_rejectsZeroRemainingTtlSecondsOnEncodeAndDecode() {
    val validEnvelope = createValidEnvelope()
    val validProto = BleWireEnvelope.parseFrom(BleProtocolCodec.encodeWireEnvelope(validEnvelope))

    val invalidEncode = validEnvelope.copy(hopHeader = validEnvelope.hopHeader.copy(remainingTtlSeconds = 0L))
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeWireEnvelope(invalidEncode)
    }

    val invalidDecodeBytes = validProto.toBuilder().setRemainingTtlSeconds(0L).build().toByteArray()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeWireEnvelope(invalidDecodeBytes)
    }
  }

  @Test
  fun wireEnvelope_rejectsInvalidPreviousHopHeaderHashLengthOnEncodeAndDecode() {
    val validEnvelope = createValidEnvelope()
    val validProto = BleWireEnvelope.parseFrom(BleProtocolCodec.encodeWireEnvelope(validEnvelope))
    val badHash = ByteArray(BleProtocolConstants.SHA256_HASH_BYTES - 1) { 0x5A }

    val invalidEncode = validEnvelope.copy(hopHeader = validEnvelope.hopHeader.copy(previousHopHeaderHash = badHash))
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeWireEnvelope(invalidEncode)
    }

    val invalidDecodeBytes =
      validProto
        .toBuilder()
        .setPreviousHopHeaderHash(ByteString.copyFrom(badHash))
        .build()
        .toByteArray()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeWireEnvelope(invalidDecodeBytes)
    }
  }

  @Test
  fun wireEnvelope_rejectsEmptyOriginPacketRawBytesOnEncodeAndDecode() {
    val validEnvelope = createValidEnvelope()
    val validProto = BleWireEnvelope.parseFrom(BleProtocolCodec.encodeWireEnvelope(validEnvelope))

    val invalidEncode = validEnvelope.copy(originPacketRawBytes = ByteArray(0))
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeWireEnvelope(invalidEncode)
    }

    val invalidDecodeBytes =
      validProto
        .toBuilder()
        .setOriginPacketRawBytes(ByteString.EMPTY)
        .build()
        .toByteArray()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeWireEnvelope(invalidDecodeBytes)
    }
  }

  @Test
  fun authFrame_rejectsInvalidPeerRolesInHelloInitAndHelloChallenge() {
    val badInit =
      BleAuthFrame
        .newBuilder()
        .setHelloInit(
          validHelloInitBuilder()
            .setRole(BlePeerRole.BLE_PEER_ROLE_SERVER)
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeAuthFrame(badInit)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(badInit.toByteArray())
    }

    val badChallenge =
      BleAuthFrame
        .newBuilder()
        .setHelloChallenge(
          validHelloChallengeBuilder()
            .setRole(BlePeerRole.BLE_PEER_ROLE_CLIENT)
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeAuthFrame(badChallenge)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(badChallenge.toByteArray())
    }
  }

  @Test
  fun authFrame_rejectsHelloInitProtocolVersionOtherThan1() {
    listOf(0, 2).forEach { badVersion ->
      val badInit =
        BleAuthFrame
          .newBuilder()
          .setHelloInit(
            validHelloInitBuilder()
              .setProtocolVersion(badVersion)
              .build(),
          ).build()
      assertThrows(IllegalArgumentException::class.java) {
        BleProtocolCodec.encodeAuthFrame(badInit)
      }
      assertThrows(IllegalArgumentException::class.java) {
        BleProtocolCodec.decodeAuthFrame(badInit.toByteArray())
      }
    }
  }

  @Test
  fun authFrame_rejectsInvalidNonceLengthInHelloInitAndHelloChallenge() {
    val badInit =
      BleAuthFrame
        .newBuilder()
        .setHelloInit(
          validHelloInitBuilder()
            .setClientNonce(ByteString.copyFrom(ByteArray(BleProtocolConstants.HANDSHAKE_NONCE_BYTES - 1) { 0x11 }))
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeAuthFrame(badInit)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(badInit.toByteArray())
    }

    val badChallenge =
      BleAuthFrame
        .newBuilder()
        .setHelloChallenge(
          validHelloChallengeBuilder()
            .setServerNonce(ByteString.copyFrom(ByteArray(BleProtocolConstants.HANDSHAKE_NONCE_BYTES + 1) { 0x22 }))
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeAuthFrame(badChallenge)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(badChallenge.toByteArray())
    }
  }

  @Test
  fun authFrame_rejectsInvalidSessionContextLength() {
    val badInit =
      BleAuthFrame
        .newBuilder()
        .setHelloInit(
          validHelloInitBuilder()
            .setSessionContext(ByteString.copyFrom(ByteArray(BleProtocolConstants.SESSION_CONTEXT_BYTES - 1) { 0x33 }))
            .build(),
        ).build()
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.encodeAuthFrame(badInit)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleProtocolCodec.decodeAuthFrame(badInit.toByteArray())
    }
  }

  @Test
  fun authFrame_rejectsInvalidTranscriptHashLengthAcrossConfirmationFrames() {
    val badHash = ByteArray(BleProtocolConstants.SHA256_HASH_BYTES - 1) { 0x44 }
    val invalidFrames =
      listOf(
        confirmAuthFrame("MR_OK_V1", badHash) { b, p -> b.setHelloConfirm(BleAuthFrame.HelloConfirm.newBuilder().setConfirmMagic(p.first).setTranscriptHash(p.second)) },
        confirmAuthFrame("MR_ACK_V1", badHash) { b, p -> b.setHelloConfirmAck(BleAuthFrame.HelloConfirmAck.newBuilder().setConfirmMagic(p.first).setTranscriptHash(p.second)) },
        confirmAuthFrame("MR_COMPLETE_V1", badHash) { b, p -> b.setHelloConfirmComplete(BleAuthFrame.HelloConfirmComplete.newBuilder().setConfirmMagic(p.first).setTranscriptHash(p.second)) },
        confirmAuthFrame("MR_FINAL_ACK_V1", badHash) { b, p -> b.setHelloConfirmFinalAck(BleAuthFrame.HelloConfirmFinalAck.newBuilder().setConfirmMagic(p.first).setTranscriptHash(p.second)) },
        confirmAuthFrame("MR_SESSION_READY_V1", badHash) { b, p -> b.setHelloSessionReady(BleAuthFrame.HelloSessionReady.newBuilder().setConfirmMagic(p.first).setTranscriptHash(p.second)) },
      )

    invalidFrames.forEach { badFrame ->
      assertThrows(IllegalArgumentException::class.java) {
        BleProtocolCodec.encodeAuthFrame(badFrame)
      }
      assertThrows(IllegalArgumentException::class.java) {
        BleProtocolCodec.decodeAuthFrame(badFrame.toByteArray())
      }
    }
  }

  private fun validHelloInitBuilder(): BleAuthFrame.HelloInit.Builder {
    val client = SoftwareEcdsaMessageSigner()
    return BleAuthFrame.HelloInit
      .newBuilder()
      .setProtocolVersion(BleProtocolConstants.PROTOCOL_VERSION_1)
      .setRole(BlePeerRole.BLE_PEER_ROLE_CLIENT)
      .setClientDeviceId(client.deviceId)
      .setClientIdentityPublicKey(ByteString.copyFrom(client.publicKeyBytes))
      .setClientEphemeralPublicKey(ByteString.copyFrom(client.publicKeyBytes))
      .setClientNonce(ByteString.copyFrom(ByteArray(BleProtocolConstants.HANDSHAKE_NONCE_BYTES) { 0x01 }))
      .setClientCapabilitiesMask(0x03)
      .setSessionContext(ByteString.copyFrom(ByteArray(BleProtocolConstants.SESSION_CONTEXT_BYTES) { 0x02 }))
  }

  private fun validHelloChallengeBuilder(): BleAuthFrame.HelloChallenge.Builder {
    val server = SoftwareEcdsaMessageSigner()
    val sig = server.sign(ByteArray(BleProtocolConstants.SHA256_HASH_BYTES) { 0x05 })
    return BleAuthFrame.HelloChallenge
      .newBuilder()
      .setRole(BlePeerRole.BLE_PEER_ROLE_SERVER)
      .setServerDeviceId(server.deviceId)
      .setServerIdentityPublicKey(ByteString.copyFrom(server.publicKeyBytes))
      .setServerEphemeralPublicKey(ByteString.copyFrom(server.publicKeyBytes))
      .setServerNonce(ByteString.copyFrom(ByteArray(BleProtocolConstants.HANDSHAKE_NONCE_BYTES) { 0x03 }))
      .setServerCapabilitiesMask(0x01)
      .setServerTranscriptSignature(ByteString.copyFrom(sig))
  }

  private fun createValidEnvelope() =
    run {
      val signer = SoftwareEcdsaMessageSigner()
      val request = sampleEmergencyRequest(uuidGen.nextId())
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
    }

  private fun buildChunkHeaderBytes(
    streamId: Int,
    chunkIndex: Int,
    totalChunks: Int,
  ): ByteArray =
    ByteBuffer
      .allocate(BleProtocolConstants.CHUNK_HEADER_BYTES)
      .order(ByteOrder.BIG_ENDIAN)
      .putShort((streamId and 0xFFFF).toShort())
      .putShort((chunkIndex and 0xFFFF).toShort())
      .putShort((totalChunks and 0xFFFF).toShort())
      .array()

  private fun newBinaryUuid(): ByteString =
    ByteString.copyFrom(UuidV7Generator.toBytes(uuidGen.nextId()))

  private fun buildRawOuterFrame(
    frameTypeCode: Byte,
    version: Int,
    payloadBytes: ByteArray,
  ): ByteArray {
    val totalLength = BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES + payloadBytes.size
    val out = ByteArray(totalLength)
    val buffer = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
    buffer.put(BleProtocolConstants.OUTER_FRAME_MAGIC_0)
    buffer.put(BleProtocolConstants.OUTER_FRAME_MAGIC_1)
    buffer.put(frameTypeCode)
    buffer.put((version and 0xFF).toByte())
    buffer.putInt(payloadBytes.size)
    buffer.put(payloadBytes)
    val crc =
      CRC32().run {
        update(out, 0, BleProtocolConstants.OUTER_FRAME_HEADER_BYTES + payloadBytes.size)
        value
      }
    buffer.putInt(crc.toInt())
    return out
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
