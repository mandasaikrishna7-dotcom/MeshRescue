package com.meshrescue.app.communication.messaging

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.data.local.entity.toRecord
import com.meshrescue.app.data.repository.RoomEmergencyRepository
import com.meshrescue.app.data.repository.RoomMeshQueueRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.UserRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MeshRouterTest {
  private val dispatcher = UnconfinedTestDispatcher()
  private val securityProcessor = EnvelopeSecurityProcessor()

  @Test
  fun getNextOutboundBatch_returnsMessagesOrderedByPriorityThenTimestamp() = runTest(dispatcher) {
    var wallMs = 1_735_200_000_000L
    val elapsedMs = 10_000L
    val node = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })

    val lowEnv = createEnvelope(node.signer, node.uuidGen.nextId(), MessagePriority.LOW, wallMs, ttl = 3600L)
    wallMs += 10
    val normalEnv = createEnvelope(node.signer, node.uuidGen.nextId(), MessagePriority.NORMAL, wallMs, ttl = 3600L)
    wallMs += 10
    val criticalEnv = createEnvelope(node.signer, node.uuidGen.nextId(), MessagePriority.CRITICAL, wallMs, ttl = 3600L)
    wallMs += 10
    val highEnv = createEnvelope(node.signer, node.uuidGen.nextId(), MessagePriority.HIGH, wallMs, ttl = 3600L)

    node.queueRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(lowEnv, wallMs - 30, elapsedMs, OutboxState.PENDING))
    node.queueRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(normalEnv, wallMs - 20, elapsedMs, OutboxState.PENDING))
    node.queueRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(criticalEnv, wallMs - 10, elapsedMs, OutboxState.PENDING))
    node.queueRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(highEnv, wallMs, elapsedMs, OutboxState.PENDING))

    val batch = node.router.getNextOutboundBatch(limit = 10)
    assertEquals(
      listOf(MessagePriority.CRITICAL, MessagePriority.HIGH, MessagePriority.NORMAL, MessagePriority.LOW),
      batch.map { it.originPacket.priority },
    )
  }

  @Test
  fun postRebootTtlRecovery_persistsCheckpointNeverRestoresTtlHandlesSecondRebootAndExpires() = runTest(dispatcher) {
    var wallMs = 1_735_200_000_000L
    var elapsedMs = 50_000L
    val node = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })

    val env = createEnvelope(node.signer, node.uuidGen.nextId(), MessagePriority.CRITICAL, wallMs, ttl = 300L)
    node.queueRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, wallMs, elapsedMs, OutboxState.PENDING))

    // Normal read after 10s dwell produces valid re-signed hop header with matching signer fields
    elapsedMs = 60_000L
    wallMs += 10_000L
    val dwellBatch = node.router.getNextOutboundBatch()
    assertEquals(1, dwellBatch.size)
    assertEquals(290L, dwellBatch.first().hopHeader.remainingTtlSeconds)
    assertEquals(EnvelopeVerificationResult.Valid, securityProcessor.verifyEnvelope(dwellBatch.first()))

    // Checkpoint stays at elapsed=50_000L from enqueue, so let's run expireStaleMessages or simulate reboot from 50_000L
    // Reboot #1: elapsed resets to 1_000L (< 50_000L), wall jumped +20s -> deducts 20s + 60s = 80s -> 300 - 80 = 220s
    elapsedMs = 1_000L
    wallMs += 10_000L // total +20s since enqueue wallMs
    val afterReboot1 = node.router.getNextOutboundBatch()
    assertEquals(1, afterReboot1.size)
    assertEquals(220L, afterReboot1.first().hopHeader.remainingTtlSeconds)
    assertEquals(EnvelopeVerificationResult.Valid, securityProcessor.verifyEnvelope(afterReboot1.first()))
    // Verify checkpoint was persisted immediately in Room
    assertEquals(220L, node.store.outbox[env.originPacket.messageId]?.remainingTtlSeconds)
    assertEquals(1_000L, node.store.outbox[env.originPacket.messageId]?.lastCheckpointElapsedMs)

    // Repeated queue read immediately after reboot must NOT re-apply reboot penalty or increase TTL
    elapsedMs = 1_500L
    val immediateRepeat = node.router.getNextOutboundBatch()
    assertEquals(1, immediateRepeat.size)
    assertEquals(220L, immediateRepeat.first().hopHeader.remainingTtlSeconds)
    assertEquals(EnvelopeVerificationResult.Valid, securityProcessor.verifyEnvelope(immediateRepeat.first()))

    // Elapsed realtime eventually passes the old pre-reboot checkpoint (50_000L): TTL must NOT restore!
    elapsedMs = 61_000L // +60s since post-reboot checkpoint (1_000L)
    wallMs += 60_000L
    val afterPassingOldCheckpoint = node.router.getNextOutboundBatch()
    assertEquals(1, afterPassingOldCheckpoint.size)
    assertEquals(160L, afterPassingOldCheckpoint.first().hopHeader.remainingTtlSeconds)

    // Reboot #2: elapsed drops below post-reboot checkpoint (1_000L), wall +50s -> base 220s - (50s + 60s) = 110s
    // (Wait: checkpoint in store was 220L at wallMs_reboot1; wallMs is now +110s since reboot1 -> 220 - (110 + 60) = 50s!)
    elapsedMs = 500L
    wallMs += 50_000L
    val afterReboot2 = node.router.getNextOutboundBatch()
    assertEquals(1, afterReboot2.size)
    assertEquals(50L, afterReboot2.first().hopHeader.remainingTtlSeconds)
    assertEquals(50L, node.store.outbox[env.originPacket.messageId]?.remainingTtlSeconds)

    // Reboot #3 expires remaining 50s TTL (< 60s penalty) -> must mark EXPIRED and emit nothing
    elapsedMs = 100L
    val expiredBatch = node.router.getNextOutboundBatch()
    assertTrue(expiredBatch.isEmpty())
    assertEquals(OutboxState.EXPIRED.name, node.store.outbox[env.originPacket.messageId]?.state)
  }

  @Test
  fun postRebootTtlRecovery_suppressesSendWhenCheckpointPersistenceFails() = runTest(dispatcher) {
    var wallMs = 1_735_200_000_000L
    var elapsedMs = 50_000L
    val node = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })

    val env = createEnvelope(node.signer, node.uuidGen.nextId(), MessagePriority.CRITICAL, wallMs, ttl = 300L)
    node.queueRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, wallMs, elapsedMs, OutboxState.PENDING))

    // Simulate reboot + checkpoint write failure
    elapsedMs = 1_000L
    wallMs += 10_000L
    node.store.failCheckpointUpdate = true

    val batch = node.router.getNextOutboundBatch()
    assertTrue("Must not emit message when reboot checkpoint fails", batch.isEmpty())
  }

  @Test
  fun maxHopBoundary_acceptsAtMaxWithoutForwardingAndRejectsAboveMax() = runTest(dispatcher) {
    val wallMs = 1_735_200_000_000L
    val elapsedMs = 5_000L
    val origin = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val relayer = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val finalReceiver = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })

    // maxHops = 2: hop 0 -> hop 1 (below max), hop 1 -> hop 2 (at max), hop 2 accepted locally & not forwarded
    val hop0 = createEnvelope(origin.signer, origin.uuidGen.nextId(), MessagePriority.CRITICAL, wallMs, ttl = 600L, maxHops = 2)
    val hop1 = securityProcessor.forwardEnvelope(hop0, newRemainingTtlSeconds = 595L, relayerSigner = relayer.signer)

    // Hop 1 is immediately below maxHops (2) -> accepted AND forwarded as hop 2
    val outcomeAtHop1 = finalReceiver.router.processIncomingEnvelope(hop1)
    assertTrue(outcomeAtHop1 is IncomingMessageOutcome.Accepted)
    assertTrue((outcomeAtHop1 as IncomingMessageOutcome.Accepted).forwardedForRelay)
    assertEquals(2, finalReceiver.store.outbox[hop0.originPacket.messageId]?.hopCount)

    // Fresh receiver receiving hop 2 (equal to maxHops = 2) -> accepted locally, NOT forwarded further
    val freshReceiverAtMax = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val hop2 = securityProcessor.forwardEnvelope(hop1, newRemainingTtlSeconds = 590L, relayerSigner = finalReceiver.signer)
    val outcomeAtHop2 = freshReceiverAtMax.router.processIncomingEnvelope(hop2)
    assertTrue(outcomeAtHop2 is IncomingMessageOutcome.Accepted)
    assertFalse((outcomeAtHop2 as IncomingMessageOutcome.Accepted).forwardedForRelay)
    assertFalse(freshReceiverAtMax.store.outbox.containsKey(hop0.originPacket.messageId))

    // Envelope claiming hopCount = 3 (above maxHops = 2) -> rejected
    val overMax =
      hop2.copy(
        originPacket = hop2.originPacket.copy(messageId = origin.uuidGen.nextId()),
        hopHeader = hop2.hopHeader.copy(hopCount = 3),
        originPacketRawBytes = null,
      )
    assertTrue(freshReceiverAtMax.router.processIncomingEnvelope(overMax) is IncomingMessageOutcome.RejectedMaxHops)
  }

  @Test
  fun incomingAckSecurity_rejectsUnverifiedResponderAndGatewayAcksAndPreservesRetries() = runTest(dispatcher) {
    val wallMs = 1_735_200_000_000L
    val elapsedMs = 20_000L
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val wrongRoot = SoftwareEcdsaMessageSigner()

    val nodeA =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    val roguePeer = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val verifiedResponder = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })

    val reqId = nodeA.uuidGen.nextId()
    val request =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Pier 9",
        details = "Trapped",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(request).isSuccess)
    val originalMsgId = nodeA.router.getNextOutboundBatch().first().originPacket.messageId

    // 1. Unverified RESPONDER_RECEIVED ACK (no cert) must be rejected and NOT confirm outbox
    val unverifiedRespAck =
      roguePeer.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = null,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(unverifiedRespAck) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[originalMsgId]?.state)
    assertEquals(1, nodeA.router.getNextOutboundBatch().size)

    // 2. Unverified GATEWAY_SYNCED ACK (signed by wrong root) must be rejected and NOT confirm outbox
    val wrongCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = roguePeer.signer.deviceId,
        subjectPublicKey = roguePeer.signer.publicKeyBytes,
        assignedRole = UserRole.ADMIN,
        capabilities = setOf(AuthorityCapability.GATEWAY_SYNC),
        issuedAtEpochMs = wallMs - 1_000L,
        expiresAtEpochMs = wallMs + 60_000L,
        rootSigner = wrongRoot::sign,
      )
    val unverifiedGatewayAck =
      roguePeer.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.ADMIN,
        authorityCert = wrongCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(unverifiedGatewayAck) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[originalMsgId]?.state)

    // 2b. Verified VOLUNTEER with RESPONDER_RECEIPT only CANNOT issue GATEWAY_SYNCED
    val responderOnlyCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = verifiedResponder.signer.deviceId,
        subjectPublicKey = verifiedResponder.signer.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs - 1_000L,
        expiresAtEpochMs = wallMs + 60_000L,
        rootSigner = agencyRoot::sign,
      )
    val spoofedGatewayByVolunteer =
      verifiedResponder.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderOnlyCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(spoofedGatewayByVolunteer) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[originalMsgId]?.state)

    // 2c. Legacy V1 ADMIN cert WITHOUT explicit gateway capability CANNOT issue GATEWAY_SYNCED
    val legacyV1Cert =
      BundledAgencyTrustVerifier.buildLegacyV1Certificate(
        subjectDeviceId = verifiedResponder.signer.deviceId,
        subjectPublicKey = verifiedResponder.signer.publicKeyBytes,
        assignedRole = UserRole.ADMIN,
        issuedAtEpochMs = wallMs - 1_000L,
        expiresAtEpochMs = wallMs + 60_000L,
        rootSigner = agencyRoot::sign,
      )
    val legacyGatewayAttempt =
      verifiedResponder.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.ADMIN,
        authorityCert = legacyV1Cert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(legacyGatewayAttempt) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[originalMsgId]?.state)

    // 3. Invalid signature on ACK must be rejected and NOT stop retries
    val invalidSigAck =
      unverifiedGatewayAck.copy(
        hopHeader =
          unverifiedGatewayAck.hopHeader.copy(
            hopSignature = ByteArray(70) { 0x11 },
          ),
      )
    assertTrue(nodeA.router.processIncomingEnvelope(invalidSigAck) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(1, nodeA.router.getNextOutboundBatch().size)

    // 4. PEER_RELAY ACK advances to RELAYED_TO_PEER (receipt only), keeping outbox active for retries
    val peerRelayAck =
      roguePeer.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.PEER_RELAY,
        senderRole = UserRole.CITIZEN,
      ).getOrThrow()
    val peerAckOutcome = nodeA.router.processIncomingEnvelope(peerRelayAck)
    assertTrue(peerAckOutcome is IncomingMessageOutcome.Accepted)
    assertEquals(MeshDeliveryState.RELAYED_TO_PEER, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[originalMsgId]?.state)

    // 5. Verified RESPONDER_RECEIVED ACK confirms delivery and stops SOS retry
    val verifiedRespAck =
      verifiedResponder.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderOnlyCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(verifiedRespAck) is IncomingMessageOutcome.Accepted)
    assertEquals(MeshDeliveryState.CONFIRMED_BY_RESPONDER, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[originalMsgId]?.state)
    assertTrue(nodeA.router.getNextOutboundBatch().isEmpty())

    // 5b. Duplicate ACK with new messageId for same (target, type, ackBy) does not duplicate delivery_acks
    val dupTupleAck =
      verifiedResponder.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderOnlyCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(dupTupleAck) is IncomingMessageOutcome.Accepted)
    assertEquals(1, nodeA.store.acks.values.count { it.ackType == AckType.RESPONDER_RECEIVED.name })

    // 6. Verified GATEWAY_SYNCED ACK with explicit GATEWAY_SYNC capability advances to SYNCED_TO_GATEWAY
    val gatewaySigner = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val gatewayCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = gatewaySigner.signer.deviceId,
        subjectPublicKey = gatewaySigner.signer.publicKeyBytes,
        assignedRole = UserRole.ADMIN,
        capabilities = setOf(AuthorityCapability.GATEWAY_SYNC),
        issuedAtEpochMs = wallMs - 1_000L,
        expiresAtEpochMs = wallMs + 60_000L,
        rootSigner = agencyRoot::sign,
      )
    val verifiedGatewayAck =
      gatewaySigner.router.createAndQueueDeliveryAck(
        targetMessageId = originalMsgId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.ADMIN,
        authorityCert = gatewayCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(verifiedGatewayAck) is IncomingMessageOutcome.Accepted)
    assertEquals(MeshDeliveryState.SYNCED_TO_GATEWAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
  }

  @Test
  fun ackScoping_m1AckDoesNotConfirmM2WithSameCorrelationAndWrongTargetOriginIsRejected() = runTest(dispatcher) {
    var wallMs = 1_735_200_000_000L
    val elapsedMs = 20_000L
    val agencyRoot = SoftwareEcdsaMessageSigner()

    val nodeA =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    val responder = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val responderCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = responder.signer.deviceId,
        subjectPublicKey = responder.signer.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs - 1_000L,
        expiresAtEpochMs = wallMs + 100_000L,
        rootSigner = agencyRoot::sign,
      )

    val reqId = nodeA.uuidGen.nextId()
    val requestV1 =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Gate 1",
        details = "Initial SOS",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(requestV1).isSuccess)
    val m1Id = nodeA.store.outbox.keys.first()

    // Later update M2 for the SAME correlationRequestId
    wallMs += 5_000L
    val requestV2 = requestV1.copy(details = "Updated: 3 people trapped", updatedAtEpochMs = wallMs, createdAtEpochMs = wallMs, syncSequence = 1L)
    assertTrue(nodeA.emergencyRepo.saveRequest(requestV2).isSuccess)
    val m2Id = nodeA.store.outbox.keys.first { it != m1Id }

    // 1. ACK targeting wrong originDeviceId for reqId must be rejected
    val wrongOriginAck =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = m1Id,
        correlationRequestId = reqId,
        targetOriginDeviceId = "deadbeef00000000deadbeef00000000",
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(wrongOriginAck) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[m2Id]?.state)

    // 2. ACK with wrong correlationRequestId for existing targetMessageId must be rejected
    val wrongCorrelationAck =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = m1Id,
        correlationRequestId = nodeA.uuidGen.nextId(),
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(wrongCorrelationAck) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[m2Id]?.state)

    // 3. ACK for unknown local targetMessageId must be rejected and preserve retries
    val unknownTargetAck =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = nodeA.uuidGen.nextId(),
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(unknownTargetAck) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(2, nodeA.router.getNextOutboundBatch().size)

    // 4. ACK for M1 confirms ONLY M1 and must NOT confirm newer M2
    val ackForM1 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = m1Id,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackForM1) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[m2Id]?.state)
    // Emergency state must NOT advance to CONFIRMED_BY_RESPONDER while newer M2 is still pending
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(listOf(m2Id), nodeA.router.getNextOutboundBatch().map { it.originPacket.messageId })

    // 5. ACK for M2 confirms M2 and advances emergency to CONFIRMED_BY_RESPONDER
    val ackForM2 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = m2Id,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackForM2) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[m2Id]?.state)
    assertEquals(MeshDeliveryState.CONFIRMED_BY_RESPONDER, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
  }

  @Test
  fun gatewayAckScoping_usesExactTargetProtectsFutureAndDelayedAcksAndRelayDeduplicatesForwarding() = runTest(dispatcher) {
    var wallMs = 1_735_200_000_000L
    val elapsedMs = 20_000L
    val agencyRoot = SoftwareEcdsaMessageSigner()

    val nodeA =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    val relayB =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    // Gateway clock is far ahead (+24h) to test future ackCreatedAtEpochMs resistance
    var gatewayClockMs = wallMs + 86_400_000L
    val gateway =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { gatewayClockMs },
        elapsedProvider = { elapsedMs },
      )
    val gatewayCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = gateway.signer.deviceId,
        subjectPublicKey = gateway.signer.publicKeyBytes,
        assignedRole = UserRole.ADMIN,
        capabilities = setOf(AuthorityCapability.GATEWAY_SYNC),
        issuedAtEpochMs = wallMs - 10_000L,
        expiresAtEpochMs = gatewayClockMs + 86_400_000L,
        rootSigner = agencyRoot::sign,
      )

    val reqId = nodeA.uuidGen.nextId()
    val reqV1 =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "East Wing",
        details = "Smoke reported",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(reqV1).isSuccess)
    val m1Id = nodeA.store.outbox.keys.first()

    // Gateway creates an ACK for M1 BEFORE M2 exists, with a future ackCreatedAtEpochMs
    val gatewayAckM1FutureClock =
      gateway.router.createAndQueueDeliveryAck(
        targetMessageId = m1Id,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.ADMIN,
        authorityCert = gatewayCert,
      ).getOrThrow()

    // Node A creates newer M2 at wallMs + 10s, and relays ONLY M2 to relayB (relayB does not have M1)
    wallMs += 10_000L
    val reqV2 = reqV1.copy(details = "Fire spreading, 4 trapped", updatedAtEpochMs = wallMs, createdAtEpochMs = wallMs, syncSequence = 1L)
    assertTrue(nodeA.emergencyRepo.saveRequest(reqV2).isSuccess)
    val m2Id = nodeA.store.outbox.keys.first { it != m1Id }
    val m2EnvelopeFromA = nodeA.router.getNextOutboundBatch().first { it.originPacket.messageId == m2Id }
    assertTrue(relayB.router.processIncomingEnvelope(m2EnvelopeFromA) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.PENDING.name, relayB.store.outbox[m2Id]?.state)

    // Intermediate relayB receives gateway ACK for M1: relays ACK once, MUST NOT confirm M2 in relayB outbox!
    val relayAckOutcome1 = relayB.router.processIncomingEnvelope(gatewayAckM1FutureClock)
    assertTrue(relayAckOutcome1 is IncomingMessageOutcome.Accepted)
    assertTrue((relayAckOutcome1 as IncomingMessageOutcome.Accepted).forwardedForRelay)
    assertEquals(OutboxState.PENDING.name, relayB.store.outbox[m2Id]?.state)
    val outboxCountAfterFirstAckOnB = relayB.store.outbox.size

    // Duplicate ACK on relayB with NEW messageId for same (m1Id, GATEWAY_SYNCED, gateway) MUST NOT enqueue duplicate forward
    val dupTupleAckForB =
      gateway.router.createAndQueueDeliveryAck(
        targetMessageId = m1Id,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.ADMIN,
        authorityCert = gatewayCert,
      ).getOrThrow()
    val relayDupOutcome = relayB.router.processIncomingEnvelope(dupTupleAckForB)
    assertTrue(relayDupOutcome is IncomingMessageOutcome.Accepted)
    assertFalse((relayDupOutcome as IncomingMessageOutcome.Accepted).forwardedForRelay)
    assertEquals(outboxCountAfterFirstAckOnB, relayB.store.outbox.size)
    assertEquals(1, relayB.store.acks.size)

    // Node A receives the delayed + future-timestamped GATEWAY_SYNCED ACK for M1:
    // MUST confirm ONLY M1; M2 MUST remain PENDING and continue retrying!
    assertTrue(nodeA.router.processIncomingEnvelope(gatewayAckM1FutureClock) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[m2Id]?.state)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertEquals(listOf(m2Id), nodeA.router.getNextOutboundBatch().map { it.originPacket.messageId })

    // Independent GATEWAY_SYNCED ACK for M2 confirms M2 and advances emergency to SYNCED_TO_GATEWAY
    gatewayClockMs += 5_000L
    val gatewayAckM2 =
      gateway.router.createAndQueueDeliveryAck(
        targetMessageId = m2Id,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.GATEWAY_SYNCED,
        senderRole = UserRole.ADMIN,
        authorityCert = gatewayCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(gatewayAckM2) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[m2Id]?.state)
    assertEquals(MeshDeliveryState.SYNCED_TO_GATEWAY, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)
    assertTrue(nodeA.router.getNextOutboundBatch().isEmpty())
  }

  @Test
  fun deliveryStateAdvancement_outOfOrderEqualAndRollbackTimestampsWaitForAllActiveIncidentMessages() = runTest(dispatcher) {
    var wallMs = 1_735_200_000_000L
    val elapsedMs = 20_000L
    val agencyRoot = SoftwareEcdsaMessageSigner()

    val nodeA =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    val peerRelay = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val responder = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val responderCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = responder.signer.deviceId,
        subjectPublicKey = responder.signer.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs - 10_000L,
        expiresAtEpochMs = wallMs + 100_000L,
        rootSigner = agencyRoot::sign,
      )

    // Unrelated second incident with a PENDING outbox message must NOT block the target incident
    val otherReqId = nodeA.uuidGen.nextId()
    val otherRequest =
      EmergencyRequest(
        id = otherReqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.HIGH,
        affectedPeople = 1,
        locationNote = "West Dock",
        details = "Unrelated incident remains pending",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(otherRequest).isSuccess)
    val otherMsgId = nodeA.store.outbox.keys.first()

    // Case 1 & 2 & 5: M1 (RELAYED) and M2 (PENDING) share correlation ID; M2 ACK arrives FIRST
    val reqOutOfOrderId = nodeA.uuidGen.nextId()
    val reqV1 =
      EmergencyRequest(
        id = reqOutOfOrderId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Gate A",
        details = "Initial",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(reqV1).isSuccess)
    val m1Id = nodeA.store.outbox.keys.first { it != otherMsgId }

    wallMs += 5_000L
    val reqV2 = reqV1.copy(details = "Followup", createdAtEpochMs = wallMs, updatedAtEpochMs = wallMs, syncSequence = 1L)
    assertTrue(nodeA.emergencyRepo.saveRequest(reqV2).isSuccess)
    val m2Id = nodeA.store.outbox.keys.first { it != otherMsgId && it != m1Id }

    // Transition M1 from PENDING -> RELAYED and emergency -> RELAYED_TO_PEER while M2 is queued
    nodeA.router.recordPeerRelaySuccess(m1Id, peerRelay.signer.deviceId, reqOutOfOrderId, isLocalOrigin = true)
    assertEquals(OutboxState.RELAYED.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(MeshDeliveryState.RELAYED_TO_PEER, nodeA.emergencyRepo.getRequestById(reqOutOfOrderId)?.meshDeliveryState)

    // M2 ACK arrives first: M2 becomes CONFIRMED, M1 stays RELAYED, emergency must NOT advance to CONFIRMED_BY_RESPONDER
    val ackM2 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = m2Id,
        correlationRequestId = reqOutOfOrderId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackM2) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[m2Id]?.state)
    assertEquals(OutboxState.RELAYED.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(MeshDeliveryState.RELAYED_TO_PEER, nodeA.emergencyRepo.getRequestById(reqOutOfOrderId)?.meshDeliveryState)

    // M1 ACK arrives afterward -> both confirmed -> incident advances (despite otherReqId still PENDING)
    val ackM1 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = m1Id,
        correlationRequestId = reqOutOfOrderId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackM1) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[m1Id]?.state)
    assertEquals(MeshDeliveryState.CONFIRMED_BY_RESPONDER, nodeA.emergencyRepo.getRequestById(reqOutOfOrderId)?.meshDeliveryState)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[otherMsgId]?.state)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(otherReqId)?.meshDeliveryState)

    // Case 3: Identical created_at_epoch_ms for two messages sharing a correlation ID
    val sameTimeReqId = nodeA.uuidGen.nextId()
    val sameTimeReq =
      EmergencyRequest(
        id = sameTimeReqId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Gate B",
        details = "Same-ms message 1",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(sameTimeReq).isSuccess)
    val eq1Id = nodeA.store.outbox.keys.first { it !in setOf(otherMsgId, m1Id, m2Id) }
    assertTrue(
      nodeA.emergencyRepo.saveRequest(
        sameTimeReq.copy(details = "Same-ms message 2", syncSequence = 1L),
      ).isSuccess,
    )
    val eq2Id = nodeA.store.outbox.keys.first { it !in setOf(otherMsgId, m1Id, m2Id, eq1Id) }
    assertEquals(nodeA.store.outbox[eq1Id]?.createdAtEpochMs, nodeA.store.outbox[eq2Id]?.createdAtEpochMs)

    val ackEq1 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = eq1Id,
        correlationRequestId = sameTimeReqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackEq1) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[eq1Id]?.state)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[eq2Id]?.state)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(sameTimeReqId)?.meshDeliveryState)

    val ackEq2 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = eq2Id,
        correlationRequestId = sameTimeReqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackEq2) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[eq2Id]?.state)
    assertEquals(MeshDeliveryState.CONFIRMED_BY_RESPONDER, nodeA.emergencyRepo.getRequestById(sameTimeReqId)?.meshDeliveryState)

    // Case 4: Wall-clock rollback so M2 has an EARLIER created_at_epoch_ms than M1; confirming M1 must NOT ignore M2
    val rollbackReqId = nodeA.uuidGen.nextId()
    val t1 = wallMs + 10_000L
    val rbReqV1 =
      EmergencyRequest(
        id = rollbackReqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 3,
        locationNote = "Gate C",
        details = "Before clock rollback",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = t1,
        updatedAtEpochMs = t1,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(rbReqV1).isSuccess)
    val rb1Id = nodeA.store.outbox.keys.first { it !in setOf(otherMsgId, m1Id, m2Id, eq1Id, eq2Id) }

    val t2RolledBack = t1 - 5_000L
    assertTrue(
      nodeA.emergencyRepo.saveRequest(
        rbReqV1.copy(details = "After clock rollback", createdAtEpochMs = t2RolledBack, updatedAtEpochMs = t2RolledBack, syncSequence = 1L),
      ).isSuccess,
    )
    val rb2Id = nodeA.store.outbox.keys.first { it !in setOf(otherMsgId, m1Id, m2Id, eq1Id, eq2Id, rb1Id) }
    assertTrue(nodeA.store.outbox[rb2Id]!!.createdAtEpochMs < nodeA.store.outbox[rb1Id]!!.createdAtEpochMs)

    val ackRb1 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = rb1Id,
        correlationRequestId = rollbackReqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackRb1) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[rb1Id]?.state)
    assertEquals(OutboxState.PENDING.name, nodeA.store.outbox[rb2Id]?.state)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, nodeA.emergencyRepo.getRequestById(rollbackReqId)?.meshDeliveryState)

    val ackRb2 =
      responder.router.createAndQueueDeliveryAck(
        targetMessageId = rb2Id,
        correlationRequestId = rollbackReqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = responderCert,
      ).getOrThrow()
    assertTrue(nodeA.router.processIncomingEnvelope(ackRb2) is IncomingMessageOutcome.Accepted)
    assertEquals(OutboxState.CONFIRMED.name, nodeA.store.outbox[rb2Id]?.state)
    assertEquals(MeshDeliveryState.CONFIRMED_BY_RESPONDER, nodeA.emergencyRepo.getRequestById(rollbackReqId)?.meshDeliveryState)
  }

  @Test
  fun processIncomingEnvelope_concurrentDuplicateRaceReportsOnlyOneAccepted() = runTest(dispatcher) {
    val wallMs = 1_735_200_000_000L
    val elapsedMs = 10_000L
    val origin = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })
    val receiver = createNode(wallProvider = { wallMs }, elapsedProvider = { elapsedMs })

    // Hold both concurrent calls inside isDuplicateMessage until both pass the pre-check
    val gate = CompletableDeferred<Unit>()
    var arrivals = 0
    val racingQueueRepo =
      object : com.meshrescue.app.domain.repository.MeshQueueRepository by receiver.queueRepo {
        override suspend fun isDuplicateMessage(messageId: String): Boolean {
          arrivals++
          if (arrivals == 2) {
            gate.complete(Unit)
          }
          gate.await()
          return false // simulate both passing check-then-act simultaneously
        }
      }
    val racingRouter =
      MeshRouter(
        queueRepository = racingQueueRepo,
        signer = receiver.signer,
        uuidGenerator = receiver.uuidGen,
        wallClockProvider = { wallMs },
        elapsedRealtimeProvider = { elapsedMs },
      )

    val env = createEnvelope(origin.signer, origin.uuidGen.nextId(), MessagePriority.CRITICAL, wallMs, ttl = 600L)
    val outcomes =
      listOf(
        async { racingRouter.processIncomingEnvelope(env) },
        async { racingRouter.processIncomingEnvelope(env) },
      ).awaitAll()

    assertEquals(1, outcomes.count { it is IncomingMessageOutcome.Accepted })
    assertEquals(1, outcomes.count { it is IncomingMessageOutcome.RejectedDuplicate })
  }

  @Test
  fun endToEndSimulation_forwardsFromAToBToCAndRoutesAckBackToA() = runTest(dispatcher) {
    val wallMs = 1_735_200_000_000L
    val elapsedMs = 20_000L
    val agencyRoot = SoftwareEcdsaMessageSigner()

    val nodeA =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    val nodeB =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )
    val nodeC =
      createNode(
        bundledRootKeys = listOf(agencyRoot.publicKeyBytes),
        wallProvider = { wallMs },
        elapsedProvider = { elapsedMs },
      )

    // 1. Device A saves an EmergencyRequest atomically
    val reqId = nodeA.uuidGen.nextId()
    val request =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Old Ferry Terminal",
        details = "Two trapped, medical oxygen needed",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
      )
    assertTrue(nodeA.emergencyRepo.saveRequest(request).isSuccess)

    // 2. Device A sends to Device B
    val msgFromA = nodeA.router.getNextOutboundBatch().first()
    val bReceive = nodeB.router.processIncomingEnvelope(msgFromA)
    assertTrue((bReceive as IncomingMessageOutcome.Accepted).forwardedForRelay)
    nodeA.router.recordPeerRelaySuccess(msgFromA.originPacket.messageId, nodeB.signer.deviceId, reqId, isLocalOrigin = true)
    assertFalse(nodeA.router.shouldSendToPeer(msgFromA.originPacket.messageId, nodeB.signer.deviceId))
    assertEquals(MeshDeliveryState.RELAYED_TO_PEER, nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState)

    // 3. Device B forwards to Device C preserving A's original signed packet byte-for-byte
    val msgFromB = nodeB.router.getNextOutboundBatch().first()
    assertEquals(1, msgFromB.hopHeader.hopCount)
    assertEquals(nodeB.signer.deviceId, msgFromB.hopHeader.relayerDeviceId)
    assertArrayEquals(msgFromA.originPacketRawBytes, msgFromB.originPacketRawBytes)
    assertTrue(msgFromB.hopHeader.remainingTtlSeconds < msgFromA.hopHeader.remainingTtlSeconds)

    val cReceive = nodeC.router.processIncomingEnvelope(msgFromB)
    assertTrue(cReceive is IncomingMessageOutcome.Accepted)
    assertEquals("Old Ferry Terminal", nodeC.emergencyRepo.getRequestById(reqId)?.locationNote)

    // 4. Device C (Verified Volunteer) sends DELIVERY_ACK -> B -> A
    val certC =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = nodeC.signer.deviceId,
        subjectPublicKey = nodeC.signer.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs - 10_000L,
        expiresAtEpochMs = wallMs + 100_000L,
        rootSigner = agencyRoot::sign,
      )
    assertTrue(
      nodeC.router.createAndQueueDeliveryAck(
        targetMessageId = msgFromA.originPacket.messageId,
        correlationRequestId = reqId,
        targetOriginDeviceId = nodeA.signer.deviceId,
        ackType = AckType.RESPONDER_RECEIVED,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = certC,
      ).isSuccess,
    )

    val cOutboundAck = nodeC.router.getNextOutboundBatch().first { it.originPacket.messageType == MessageType.DELIVERY_ACK }
    val bAckOutcome = nodeB.router.processIncomingEnvelope(cOutboundAck)
    assertTrue((bAckOutcome as IncomingMessageOutcome.Accepted).forwardedForRelay)

    val bOutboundAck = nodeB.router.getNextOutboundBatch().first { it.originPacket.messageType == MessageType.DELIVERY_ACK }
    val aAckOutcome = nodeA.router.processIncomingEnvelope(bOutboundAck)
    assertTrue(aAckOutcome is IncomingMessageOutcome.Accepted)
    assertFalse((aAckOutcome as IncomingMessageOutcome.Accepted).forwardedForRelay)
    assertEquals(
      MeshDeliveryState.CONFIRMED_BY_RESPONDER,
      nodeA.emergencyRepo.getRequestById(reqId)?.meshDeliveryState,
    )
  }

  private fun createEnvelope(
    signer: MessageSigner,
    messageId: String,
    priority: MessagePriority,
    nowMs: Long,
    ttl: Long,
    maxHops: Int = 6,
  ): MeshEnvelope {
    val req =
      EmergencyRequest(
        id = messageId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Sector 1",
        details = "Help needed",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = nowMs,
        updatedAtEpochMs = nowMs,
      )
    return securityProcessor.createSignedEnvelope(
      messageId = messageId,
      correlationRequestId = req.id,
      senderRole = UserRole.CITIZEN,
      messageType = MessageType.SOS_ALERT,
      priority = priority,
      originCreatedAtEpochMs = nowMs,
      initialTtlSeconds = ttl,
      maxHops = maxHops,
      sequenceNumber = 1L,
      payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
      signer = signer,
    )
  }

  private fun createNode(
    bundledRootKeys: List<ByteArray> = emptyList(),
    wallProvider: () -> Long,
    elapsedProvider: () -> Long,
  ): SimulatedNode {
    val store = InMemoryRoomStore()
    val signer = SoftwareEcdsaMessageSigner()
    val uuidGen = UuidV7Generator(timeProvider = wallProvider)
    val queueRepo =
      RoomMeshQueueRepository(
        emergencyDao = store.emergencyDao,
        meshOutboxDao = store.outboxDao,
        seenMessageDao = store.seenDao,
        deliveryAckDao = store.ackDao,
        peerRelayDao = store.peerRelayDao,
        transactionRunner = store.transactionRunner,
        ioDispatcher = dispatcher,
      )
    val emergencyRepo =
      RoomEmergencyRepository(
        emergencyDao = store.emergencyDao,
        meshOutboxDao = store.outboxDao,
        seenMessageDao = store.seenDao,
        transactionRunner = store.transactionRunner,
        messageSigner = signer,
        uuidGenerator = uuidGen,
        elapsedRealtimeProvider = elapsedProvider,
        ioDispatcher = dispatcher,
      )
    val router =
      MeshRouter(
        queueRepository = queueRepo,
        signer = signer,
        authorityVerifier = BundledAgencyTrustVerifier(bundledRootKeys, wallProvider),
        uuidGenerator = uuidGen,
        wallClockProvider = wallProvider,
        elapsedRealtimeProvider = elapsedProvider,
      )
    return SimulatedNode(store, signer, uuidGen, queueRepo, emergencyRepo, router)
  }

  private class SimulatedNode(
    val store: InMemoryRoomStore,
    val signer: MessageSigner,
    val uuidGen: UuidV7Generator,
    val queueRepo: RoomMeshQueueRepository,
    val emergencyRepo: RoomEmergencyRepository,
    val router: MeshRouter,
  )
}

private class InMemoryRoomStore {
  val emergencies = linkedMapOf<String, EmergencyEntity>()
  val outbox = linkedMapOf<String, MeshOutboxEntity>()
  val seen = linkedMapOf<String, SeenMessageEntity>()
  val acks = linkedMapOf<String, DeliveryAckEntity>()
  val peerRelays = linkedMapOf<Pair<String, String>, PeerRelayEntity>()
  var failCheckpointUpdate: Boolean = false

  private val emergencyFlow = MutableStateFlow<List<EmergencyEntity>>(emptyList())
  private val outboxFlow = MutableStateFlow<List<MeshOutboxEntity>>(emptyList())

  val transactionRunner =
    object : DatabaseTransactionRunner {
      override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
    }

  val emergencyDao =
    object : com.meshrescue.app.data.local.dao.EmergencyDao {
      override suspend fun insert(entity: EmergencyEntity) {
        emergencies[entity.id] = entity
        emergencyFlow.value = emergencies.values.sortedByDescending { it.createdAtEpochMs }
      }

      override suspend fun update(entity: EmergencyEntity): Int {
        if (entity.id !in emergencies) return 0
        emergencies[entity.id] = entity
        emergencyFlow.value = emergencies.values.sortedByDescending { it.createdAtEpochMs }
        return 1
      }

      override suspend fun deleteById(id: String): Int = if (emergencies.remove(id) != null) 1 else 0

      override suspend fun getById(id: String): EmergencyEntity? = emergencies[id]

      override fun observeAll(): Flow<List<EmergencyEntity>> = emergencyFlow

      override suspend fun updateMeshDeliveryState(
        id: String,
        meshDeliveryState: String,
        updatedAtEpochMs: Long,
      ): Int {
        val current = emergencies[id] ?: return 0
        emergencies[id] =
          current.copy(meshDeliveryState = meshDeliveryState, updatedAtEpochMs = updatedAtEpochMs)
        emergencyFlow.value = emergencies.values.sortedByDescending { it.createdAtEpochMs }
        return 1
      }
    }

  val outboxDao =
    object : com.meshrescue.app.data.local.dao.MeshOutboxDao {
      override suspend fun insert(entity: MeshOutboxEntity) {
        outbox[entity.messageId] = entity
        outboxFlow.value = activeSorted()
      }

      override suspend fun update(entity: MeshOutboxEntity): Int {
        if (entity.messageId !in outbox) return 0
        outbox[entity.messageId] = entity
        outboxFlow.value = activeSorted()
        return 1
      }

      override suspend fun getById(messageId: String): MeshOutboxEntity? = outbox[messageId]

      override suspend fun getPendingReadyByPriority(
        nowEpochMs: Long,
        limit: Int,
      ): List<MeshOutboxEntity> =
        activeSorted()
          .filter { it.nextAttemptAtEpochMs <= nowEpochMs }
          .take(limit)

      override suspend fun getAllActive(): List<MeshOutboxEntity> = activeSorted()

      override fun observeActive(): Flow<List<MeshOutboxEntity>> = outboxFlow

      override suspend fun updateState(
        messageId: String,
        state: String,
      ): Int {
        val existing = outbox[messageId] ?: return 0
        outbox[messageId] = existing.copy(state = state)
        outboxFlow.value = activeSorted()
        return 1
      }

      override suspend fun markConfirmedByMessageId(
        messageId: String,
        correlationRequestId: String,
      ): Int {
        val existing = outbox[messageId] ?: return 0
        if (existing.correlationRequestId != correlationRequestId ||
          existing.state !in setOf("PENDING", "RELAYED")
        ) {
          return 0
        }
        outbox[messageId] = existing.copy(state = OutboxState.CONFIRMED.name)
        outboxFlow.value = activeSorted()
        return 1
      }

      override suspend fun countOtherActiveForRequest(
        correlationRequestId: String,
        excludeMessageId: String,
      ): Int =
        outbox.values.count {
          it.correlationRequestId == correlationRequestId &&
            it.messageId != excludeMessageId &&
            it.messageType in setOf(MessageType.SOS_ALERT.name, MessageType.EMERGENCY_REQUEST.name) &&
            it.state in setOf("PENDING", "RELAYED")
        }

      override suspend fun updateRetrySchedule(
        messageId: String,
        retryCount: Int,
        nextAttemptAtEpochMs: Long,
      ): Int {
        val existing = outbox[messageId] ?: return 0
        outbox[messageId] = existing.copy(retryCount = retryCount, nextAttemptAtEpochMs = nextAttemptAtEpochMs)
        return 1
      }

      override suspend fun updateCheckpoint(
        messageId: String,
        remainingTtlSeconds: Long,
        hopSignature: ByteArray,
        relayerDeviceId: String,
        relayerPublicKey: ByteArray,
        lastCheckpointElapsedMs: Long,
        lastCheckpointWallMs: Long,
      ): Int {
        if (failCheckpointUpdate) error("Simulated checkpoint write failure")
        val existing = outbox[messageId] ?: return 0
        outbox[messageId] =
          existing.copy(
            remainingTtlSeconds = remainingTtlSeconds,
            hopSignature = hopSignature,
            relayerDeviceId = relayerDeviceId,
            relayerPublicKey = relayerPublicKey,
            lastCheckpointElapsedMs = lastCheckpointElapsedMs,
            lastCheckpointWallMs = lastCheckpointWallMs,
          )
        return 1
      }

      override suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long): Int = 0

      private fun activeSorted(): List<MeshOutboxEntity> =
        outbox.values
          .filter { it.state in setOf("PENDING", "RELAYED") }
          .sortedWith(compareBy<MeshOutboxEntity> { it.priority }.thenBy { it.createdAtEpochMs })
    }

  val seenDao =
    object : com.meshrescue.app.data.local.dao.SeenMessageDao {
      override suspend fun insertIfAbsent(entity: SeenMessageEntity): Long {
        if (entity.messageId in seen) return -1L
        seen[entity.messageId] = entity
        return 1L
      }

      override suspend fun exists(messageId: String): Boolean = messageId in seen

      override suspend fun getAllMessageIds(): List<String> = seen.keys.toList()

      override suspend fun deleteExpired(nowEpochMs: Long): Int = 0
    }

  val ackDao =
    object : com.meshrescue.app.data.local.dao.DeliveryAckDao {
      override suspend fun insertIgnore(entity: DeliveryAckEntity): Long {
        val dup =
          acks.values.any {
            it.targetMessageId == entity.targetMessageId &&
              it.ackType == entity.ackType &&
              it.ackByDeviceId == entity.ackByDeviceId
          }
        if (dup) return -1L
        acks[entity.ackId] = entity
        return 1L
      }

      override suspend fun getForRequest(correlationRequestId: String): List<DeliveryAckEntity> =
        acks.values.filter { it.correlationRequestId == correlationRequestId }

      override suspend fun exists(
        targetMessageId: String,
        ackType: String,
        ackByDeviceId: String,
      ): Boolean =
        acks.values.any {
          it.targetMessageId == targetMessageId &&
            it.ackType == ackType &&
            it.ackByDeviceId == ackByDeviceId
        }
    }

  val peerRelayDao =
    object : com.meshrescue.app.data.local.dao.PeerRelayDao {
      override suspend fun insertIgnore(entity: PeerRelayEntity): Long {
        val key = entity.messageId to entity.peerDeviceId
        if (key in peerRelays) return -1L
        peerRelays[key] = entity
        return 1L
      }

      override suspend fun exists(
        messageId: String,
        peerDeviceId: String,
      ): Boolean = (messageId to peerDeviceId) in peerRelays

      override suspend fun getRelayedPeerIds(messageId: String): List<String> =
        peerRelays.keys.filter { it.first == messageId }.map { it.second }
    }
}
