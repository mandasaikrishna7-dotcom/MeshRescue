package com.meshrescue.app.communication.messaging

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.UserRole
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeSecurityProcessorTest {
  private val processor = EnvelopeSecurityProcessor()
  private val uuidGen = UuidV7Generator(timeProvider = { 1_735_200_000_000L })

  @Test
  fun signAndVerify_succeedsForOriginAndForwardedHopChain() {
    val originSigner = SoftwareEcdsaMessageSigner()
    val relayerSigner = SoftwareEcdsaMessageSigner()

    val request = sampleRequest()
    val payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(request)
    val hop0 =
      processor.createSignedEnvelope(
        messageId = uuidGen.nextId(),
        correlationRequestId = request.id,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = 1_735_200_000_000L,
        initialTtlSeconds = 3600L,
        maxHops = 6,
        sequenceNumber = 1L,
        payloadBytes = payloadBytes,
        signer = originSigner,
      )

    assertEquals(EnvelopeVerificationResult.Valid, processor.verifyEnvelope(hop0))

    val hop1 = processor.forwardEnvelope(hop0, newRemainingTtlSeconds = 3595L, relayerSigner = relayerSigner)
    assertEquals(1, hop1.hopHeader.hopCount)
    assertEquals(relayerSigner.deviceId, hop1.hopHeader.relayerDeviceId)
    assertEquals(hop0.originPacket, hop1.originPacket)
    assertArrayEquals(hop0.originPacketRawBytes, hop1.originPacketRawBytes)
    assertEquals(EnvelopeVerificationResult.Valid, processor.verifyEnvelope(hop1))
  }

  @Test
  fun verifyEnvelope_rejectsTamperedOriginPayloadTtlHopCountSignerMismatchAndAlteredRawBytes() {
    val originSigner = SoftwareEcdsaMessageSigner()
    val otherSigner = SoftwareEcdsaMessageSigner()
    val payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(sampleRequest())
    val valid =
      processor.createSignedEnvelope(
        messageId = uuidGen.nextId(),
        correlationRequestId = sampleRequest().id,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = 1_735_200_000_000L,
        initialTtlSeconds = 3600L,
        maxHops = 5,
        sequenceNumber = 1L,
        payloadBytes = payloadBytes,
        signer = originSigner,
      )

    val tamperedPayload = valid.originPacket.payloadBytes.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0xFF).toByte() }
    val tamperedOrigin = valid.copy(originPacket = valid.originPacket.copy(payloadBytes = tamperedPayload), originPacketRawBytes = null)
    assertTrue(processor.verifyEnvelope(tamperedOrigin) is EnvelopeVerificationResult.Invalid)

    val inflatedTtl = valid.copy(hopHeader = valid.hopHeader.copy(remainingTtlSeconds = 9999L))
    assertTrue(processor.verifyEnvelope(inflatedTtl) is EnvelopeVerificationResult.Invalid)

    val tamperedHopCount = valid.copy(hopHeader = valid.hopHeader.copy(hopCount = 1))
    assertTrue(processor.verifyEnvelope(tamperedHopCount) is EnvelopeVerificationResult.Invalid)

    val exceededMaxHops = valid.copy(hopHeader = valid.hopHeader.copy(hopCount = 6))
    assertTrue(processor.verifyEnvelope(exceededMaxHops) is EnvelopeVerificationResult.Invalid)

    // Signer mismatch: hop header claims originSigner's deviceId/pubKey but hopSignature signed by otherSigner
    val mismatchedSig =
      otherSigner.sign(
        CanonicalMessageCodec.encodeHopPreImage(
          messageId = valid.originPacket.messageId,
          hopCount = 0,
          remainingTtlSeconds = 3600L,
          relayerDeviceId = originSigner.deviceId,
          relayerPublicKey = originSigner.publicKeyBytes,
          previousHopHeaderHash = valid.hopHeader.previousHopHeaderHash,
        ),
      )
    val signerMismatchEnv = valid.copy(hopHeader = valid.hopHeader.copy(hopSignature = mismatchedSig))
    assertTrue(processor.verifyEnvelope(signerMismatchEnv) is EnvelopeVerificationResult.Invalid)

    // Altered originPacketRawBytes that no longer matches originPacket
    val alteredRawBytes = valid.originPacketRawBytes!!.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0x01).toByte() }
    val alteredRawEnv = valid.copy(originPacketRawBytes = alteredRawBytes)
    assertTrue(processor.verifyEnvelope(alteredRawEnv) is EnvelopeVerificationResult.Invalid)
  }

  @Test(expected = IllegalArgumentException::class)
  fun decodeOriginPacket_rejectsUnknownPriorityRank() {
    val originSigner = SoftwareEcdsaMessageSigner()
    val valid =
      processor.createSignedEnvelope(
        messageId = uuidGen.nextId(),
        correlationRequestId = sampleRequest().id,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = 1_735_200_000_000L,
        initialTtlSeconds = 3600L,
        maxHops = 5,
        sequenceNumber = 1L,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(sampleRequest()),
        signer = originSigner,
      )
    val raw = valid.originPacketRawBytes!!.copyOf()
    // Offset of priority byte in canonical origin packet:
    // 20 (tag) + 4 (version) + 16 (msgId) + 16 (corrId) + 2 + 32 (devId) + 2 + 91 (pubKey) + 1 (role) + 2 + 0 (cert) + 1 (msgType) = 187
    val priorityOffset =
      "MESHRESCUE_V1_ORIGIN".length +
        4 +
        16 +
        16 +
        2 +
        originSigner.deviceId.toByteArray(Charsets.UTF_8).size +
        2 +
        originSigner.publicKeyBytes.size +
        1 +
        2 +
        0 +
        1
    raw[priorityOffset] = 99.toByte()
    CanonicalMessageCodec.decodeOriginPacket(raw)
  }

  @Test
  fun bundledAgencyTrustVerifier_validatesCertAndRejectsTrailingBytesOrExpiredOrWrongRoot() {
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val wrongRoot = SoftwareEcdsaMessageSigner()
    val volunteer = SoftwareEcdsaMessageSigner()
    val now = 1_735_200_000_000L

    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = volunteer.deviceId,
        subjectPublicKey = volunteer.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = now - 10_000L,
        expiresAtEpochMs = now + 100_000L,
        rootSigner = agencyRoot::sign,
      )

    val verifier =
      BundledAgencyTrustVerifier(
        bundledRootPublicKeys = listOf(agencyRoot.publicKeyBytes),
        timeProvider = { now },
      )

    val packet =
      processor.createSignedEnvelope(
        messageId = uuidGen.nextId(),
        correlationRequestId = sampleRequest().id,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = cert,
        messageType = MessageType.REQUEST_STATUS_UPDATE,
        priority = MessagePriority.HIGH,
        originCreatedAtEpochMs = now,
        initialTtlSeconds = 3600L,
        maxHops = 4,
        sequenceNumber = 1L,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(sampleRequest()),
        signer = volunteer,
      ).originPacket

    val authResult = verifier.evaluateAuthority(packet)
    assertEquals(InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER, authResult.trustState)
    assertEquals(setOf(AuthorityCapability.RESPONDER_RECEIPT), authResult.capabilities)

    // Altering capability mask inside signed V2 cert must invalidate root signature
    val tamperedCert = cert.copyOf()
    // Layout: 10 (magic) + 4 (bodyLen) + 2 + idLen + 2 + pubLen + 1 (role) + 4 (capabilityMask int)
    val capOffset =
      10 +
        4 +
        2 +
        volunteer.deviceId.toByteArray(Charsets.UTF_8).size +
        2 +
        volunteer.publicKeyBytes.size +
        1 +
        3 // lowest byte of int32 capabilityMask
    tamperedCert[capOffset] = (tamperedCert[capOffset].toInt() or AuthorityCapability.GATEWAY_SYNC.bit).toByte()
    val tamperedResult = verifier.evaluateAuthority(packet.copy(authorityCert = tamperedCert))
    assertEquals(InboundTrustState.MESH_RECEIVED_UNVERIFIED, tamperedResult.trustState)
    assertTrue(tamperedResult.capabilities.isEmpty())

    // Legacy V1 cert must grant RESPONDER_RECEIPT only, never GATEWAY_SYNC
    val legacyCert =
      BundledAgencyTrustVerifier.buildLegacyV1Certificate(
        subjectDeviceId = volunteer.deviceId,
        subjectPublicKey = volunteer.publicKeyBytes,
        assignedRole = UserRole.ADMIN,
        issuedAtEpochMs = now - 10_000L,
        expiresAtEpochMs = now + 100_000L,
        rootSigner = agencyRoot::sign,
      )
    val legacyResult =
      verifier.evaluateAuthority(
        processor.createSignedEnvelope(
          messageId = uuidGen.nextId(),
          correlationRequestId = sampleRequest().id,
          senderRole = UserRole.ADMIN,
          authorityCert = legacyCert,
          messageType = MessageType.REQUEST_STATUS_UPDATE,
          priority = MessagePriority.HIGH,
          originCreatedAtEpochMs = now,
          initialTtlSeconds = 3600L,
          maxHops = 4,
          sequenceNumber = 2L,
          payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(sampleRequest()),
          signer = volunteer,
        ).originPacket,
      )
    assertEquals(InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER, legacyResult.trustState)
    assertEquals(setOf(AuthorityCapability.RESPONDER_RECEIPT), legacyResult.capabilities)

    // Expired cert must be rejected
    val expiredVerifier =
      BundledAgencyTrustVerifier(
        bundledRootPublicKeys = listOf(agencyRoot.publicKeyBytes),
        timeProvider = { now + 200_000L },
      )
    assertEquals(InboundTrustState.MESH_RECEIVED_UNVERIFIED, expiredVerifier.evaluateAuthority(packet).trustState)

    // Empty root list must remain unverified
    val emptyRootVerifier = BundledAgencyTrustVerifier(emptyList(), timeProvider = { now })
    assertEquals(InboundTrustState.MESH_RECEIVED_UNVERIFIED, emptyRootVerifier.evaluateTrust(packet))

    // Wrong root key must remain unverified
    val wrongRootVerifier = BundledAgencyTrustVerifier(listOf(wrongRoot.publicKeyBytes), timeProvider = { now })
    assertEquals(InboundTrustState.MESH_RECEIVED_UNVERIFIED, wrongRootVerifier.evaluateTrust(packet))

    // Malformed V2 cert with trailing unexpected bytes inside body (even if signed by root) must be rejected
    val bodyWithTrailing =
      ByteArrayOutputStream().apply {
        DataOutputStream(this).use { out ->
          val idUtf8 = volunteer.deviceId.toByteArray(Charsets.UTF_8)
          out.writeShort(idUtf8.size)
          out.write(idUtf8)
          out.writeShort(volunteer.publicKeyBytes.size)
          out.write(volunteer.publicKeyBytes)
          out.writeByte(UserRole.VOLUNTEER.ordinal)
          out.writeInt(AuthorityCapability.RESPONDER_RECEIPT.bit)
          out.writeLong(now - 10_000L)
          out.writeLong(now + 100_000L)
          out.writeByte(0x42) // trailing unexpected byte
        }
      }.toByteArray()
    val sigOverMalformedBody = agencyRoot.sign(bodyWithTrailing)
    val malformedCert =
      ByteArrayOutputStream().apply {
        DataOutputStream(this).use { out ->
          out.write(BundledAgencyTrustVerifier.CERT_MAGIC_V2)
          out.writeInt(bodyWithTrailing.size)
          out.write(bodyWithTrailing)
          out.writeShort(sigOverMalformedBody.size)
          out.write(sigOverMalformedBody)
        }
      }.toByteArray()

    assertEquals(
      InboundTrustState.MESH_RECEIVED_UNVERIFIED,
      verifier.evaluateTrust(packet.copy(authorityCert = malformedCert)),
    )
    assertNotEquals(agencyRoot.deviceId, volunteer.deviceId)
  }

  private fun sampleRequest() =
    EmergencyRequest(
      id = "019404a0-0000-7000-8000-000000000001",
      category = EmergencyCategory.RESCUE,
      severity = EmergencySeverity.CRITICAL,
      affectedPeople = 3,
      locationNote = "North Bridge",
      details = "Collapsed walkway",
      status = EmergencyStatus.SAVED_LOCALLY,
      createdAtEpochMs = 1_735_200_000_000L,
      updatedAtEpochMs = 1_735_200_000_000L,
    )
}
