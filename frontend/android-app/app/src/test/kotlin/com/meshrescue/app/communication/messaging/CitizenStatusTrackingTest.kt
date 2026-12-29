package com.meshrescue.app.communication.messaging

import com.meshrescue.app.communication.bluetooth.BleBinaryUuid
import com.meshrescue.app.communication.bluetooth.BleInventorySyncAdapter
import com.meshrescue.app.communication.bluetooth.BleProtocolCodec
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckStatus
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.DeliveryAckDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.PeerRelayDao
import com.meshrescue.app.data.local.dao.ResponderTrackingDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.ResponderTrackingEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.repository.RoomEmergencyRepository
import com.meshrescue.app.data.repository.RoomMeshQueueRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderResponseStatus
import com.meshrescue.app.domain.model.UserRole
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CitizenStatusTrackingTest {
  private val dispatcher = UnconfinedTestDispatcher()
  private val securityProcessor = EnvelopeSecurityProcessor()

  private class AtomicTrackingStore {
    val emergencies = linkedMapOf<String, EmergencyEntity>()
    val outbox = linkedMapOf<String, MeshOutboxEntity>()
    val seen = linkedMapOf<String, SeenMessageEntity>()
    val acks = linkedMapOf<String, DeliveryAckEntity>()
    val relays = linkedSetOf<Pair<String, String>>()
    val tracking = linkedMapOf<String, ResponderTrackingEntity>()

    val failOnTrackingUpsert = AtomicBoolean(false)
    val failOnEmergencyUpdate = AtomicBoolean(false)

    val emergencyFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())
    val outboxFlow = MutableStateFlow<List<MeshOutboxEntity>>(emptyList())
    val trackingFlow = MutableStateFlow<Map<String, ResponderTrackingEntity>>(emptyMap())

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
          val eSnap = emergencies.toMap()
          val oSnap = outbox.toMap()
          val sSnap = seen.toMap()
          val aSnap = acks.toMap()
          val rSnap = relays.toSet()
          val tSnap = tracking.toMap()
          return try {
            block()
          } catch (t: Throwable) {
            emergencies.clear(); emergencies.putAll(eSnap)
            outbox.clear(); outbox.putAll(oSnap)
            seen.clear(); seen.putAll(sSnap)
            acks.clear(); acks.putAll(aSnap)
            relays.clear(); relays.addAll(rSnap)
            tracking.clear(); tracking.putAll(tSnap)
            emergencyFlow.value = emergencies.toMap()
            outboxFlow.value = outbox.values.toList()
            trackingFlow.value = tracking.toMap()
            throw t
          }
        }
      }

    val emergencyDao =
      object : EmergencyDao {
        override suspend fun insert(entity: EmergencyEntity) {
          emergencies[entity.id] = entity
          emergencyFlow.value = emergencies.toMap()
        }

        override suspend fun update(entity: EmergencyEntity): Int {
          if (failOnEmergencyUpdate.get()) error("Simulated emergencyDao.update failure")
          if (entity.id !in emergencies) return 0
          emergencies[entity.id] = entity
          emergencyFlow.value = emergencies.toMap()
          return 1
        }

        override suspend fun deleteById(id: String): Int {
          if (emergencies.remove(id) == null) return 0
          emergencyFlow.value = emergencies.toMap()
          return 1
        }

        override suspend fun getById(id: String): EmergencyEntity? = emergencies[id]

        override fun observeAll(): Flow<List<EmergencyEntity>> =
          emergencyFlow.map { m -> m.values.sortedByDescending { it.createdAtEpochMs } }

        override suspend fun updateMeshDeliveryState(
          id: String,
          meshDeliveryState: String,
          updatedAtEpochMs: Long,
        ): Int {
          val cur = emergencies[id] ?: return 0
          emergencies[id] = cur.copy(meshDeliveryState = meshDeliveryState, updatedAtEpochMs = updatedAtEpochMs)
          emergencyFlow.value = emergencies.toMap()
          return 1
        }
      }

    val outboxDao =
      object : MeshOutboxDao {
        override suspend fun insert(entity: MeshOutboxEntity) {
          outbox[entity.messageId] = entity
          outboxFlow.value = outbox.values.toList()
        }

        override suspend fun update(entity: MeshOutboxEntity): Int {
          if (entity.messageId !in outbox) return 0
          outbox[entity.messageId] = entity
          outboxFlow.value = outbox.values.toList()
          return 1
        }

        override suspend fun getById(messageId: String): MeshOutboxEntity? = outbox[messageId]

        override suspend fun getPendingReadyByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxEntity> =
          outbox.values
            .filter { (it.state == "PENDING" || it.state == "RELAYED") && it.nextAttemptAtEpochMs <= nowEpochMs }
            .sortedWith(compareBy<MeshOutboxEntity> { it.priority }.thenBy { it.createdAtEpochMs })
            .take(limit)

        override suspend fun getAllActive(): List<MeshOutboxEntity> =
          outbox.values.filter { it.state == "PENDING" || it.state == "RELAYED" }

        override fun observeActive(): Flow<List<MeshOutboxEntity>> = outboxFlow

        override suspend fun updateState(messageId: String, state: String): Int {
          val cur = outbox[messageId] ?: return 0
          outbox[messageId] = cur.copy(state = state)
          outboxFlow.value = outbox.values.toList()
          return 1
        }

        override suspend fun markConfirmedByMessageId(messageId: String, correlationRequestId: String): Int {
          val cur = outbox[messageId] ?: return 0
          if (cur.correlationRequestId != correlationRequestId || (cur.state != "PENDING" && cur.state != "RELAYED")) {
            return 0
          }
          outbox[messageId] = cur.copy(state = "CONFIRMED")
          outboxFlow.value = outbox.values.toList()
          return 1
        }

        override suspend fun countOtherActiveForRequest(correlationRequestId: String, excludeMessageId: String): Int =
          outbox.values.count {
            it.correlationRequestId == correlationRequestId &&
              it.messageId != excludeMessageId &&
              it.messageType in setOf(MessageType.SOS_ALERT.name, MessageType.EMERGENCY_REQUEST.name) &&
              (it.state == "PENDING" || it.state == "RELAYED")
          }

        override suspend fun updateRetrySchedule(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long) = 0

        override suspend fun updateCheckpoint(
          messageId: String,
          remainingTtlSeconds: Long,
          hopSignature: ByteArray,
          relayerDeviceId: String,
          relayerPublicKey: ByteArray,
          lastCheckpointElapsedMs: Long,
          lastCheckpointWallMs: Long,
        ) = 0

        override suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long) = 0
      }

    val seenDao =
      object : SeenMessageDao {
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
      object : DeliveryAckDao {
        override suspend fun insertIgnore(entity: DeliveryAckEntity): Long {
          acks[entity.ackId] = entity
          return 1L
        }

        override suspend fun getForRequest(correlationRequestId: String) =
          acks.values.filter { it.correlationRequestId == correlationRequestId }

        override suspend fun exists(targetMessageId: String, ackType: String, ackByDeviceId: String) = false
      }

    val peerRelayDao =
      object : PeerRelayDao {
        override suspend fun insertIgnore(entity: PeerRelayEntity): Long =
          if (relays.add(entity.messageId to entity.peerDeviceId)) 1L else -1L

        override suspend fun exists(messageId: String, peerDeviceId: String) =
          relays.contains(messageId to peerDeviceId)

        override suspend fun getRelayedPeerIds(messageId: String) = emptyList<String>()
      }

    val trackingDao =
      object : ResponderTrackingDao {
        override fun observeAll(): Flow<List<ResponderTrackingEntity>> =
          trackingFlow.map { m -> m.values.sortedByDescending { it.receivedAtEpochMs } }

        override fun observeByEmergencyId(emergencyRequestId: String): Flow<ResponderTrackingEntity?> =
          trackingFlow.map { m -> m[emergencyRequestId] }

        override suspend fun getByEmergencyId(emergencyRequestId: String): ResponderTrackingEntity? =
          tracking[emergencyRequestId]

        override suspend fun upsert(entity: ResponderTrackingEntity) {
          if (failOnTrackingUpsert.get()) error("Simulated responderTrackingDao.upsert failure")
          tracking[entity.emergencyRequestId] = entity
          trackingFlow.value = tracking.toMap()
        }
      }
  }

  private inner class CitizenHarness(
    agencyRootKeys: List<ByteArray>,
    val wallMs: AtomicLong = AtomicLong(1_735_600_100_000L),
  ) {
    val store = AtomicTrackingStore()
    val signer = SoftwareEcdsaMessageSigner()
    val uuidGen = UuidV7Generator(timeProvider = wallMs::get)
    val emergencyRepo =
      RoomEmergencyRepository(
        emergencyDao = store.emergencyDao,
        meshOutboxDao = store.outboxDao,
        seenMessageDao = store.seenDao,
        transactionRunner = store.txRunner,
        messageSigner = signer,
        uuidGenerator = uuidGen,
        elapsedRealtimeProvider = { 10_000L },
        ioDispatcher = dispatcher,
        responderTrackingDao = store.trackingDao,
      )
    val queueRepo =
      RoomMeshQueueRepository(
        emergencyDao = store.emergencyDao,
        meshOutboxDao = store.outboxDao,
        seenMessageDao = store.seenDao,
        deliveryAckDao = store.ackDao,
        peerRelayDao = store.peerRelayDao,
        transactionRunner = store.txRunner,
        ioDispatcher = dispatcher,
        responderTrackingDao = store.trackingDao,
      )
    val router =
      MeshRouter(
        queueRepository = queueRepo,
        signer = signer,
        authorityVerifier = BundledAgencyTrustVerifier(agencyRootKeys, wallMs::get),
        uuidGenerator = uuidGen,
        wallClockProvider = wallMs::get,
        elapsedRealtimeProvider = { 10_000L },
      )
    val bleAdapter =
      BleInventorySyncAdapter(
        meshRouter = router,
        localDeviceId = signer.deviceId,
        isMessageAlreadyKnown = { queueRepo.isDuplicateMessage(it) },
      )
  }

  private suspend fun saveCitizenSos(harness: CitizenHarness): Pair<String, String> {
    val reqId = harness.uuidGen.nextId()
    val req =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Pier 4 Gate",
        details = "Blocked stairwell, oxygen required",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = harness.wallMs.get(),
        updatedAtEpochMs = harness.wallMs.get(),
      )
    assertTrue(harness.emergencyRepo.saveRequest(req).isSuccess)
    val originMsgId = harness.emergencyRepo.getRequestById(reqId)!!.originMessageId
    assertTrue(originMsgId.isNotBlank())
    return reqId to originMsgId
  }

  private fun buildStatusEnvelope(
    responder: MessageSigner,
    authorityCert: ByteArray?,
    senderRole: UserRole = UserRole.VOLUNTEER,
    correlationRequestId: String,
    targetOriginMessageId: String,
    targetOriginDeviceId: String,
    status: EmergencyStatus,
    sequenceNumber: Long,
    nowMs: Long,
    ttlSeconds: Long = 3_600L,
    envelopeCorrelationId: String = correlationRequestId,
    messageId: String = UuidV7Generator().nextId(),
  ): MeshEnvelope {
    val payloadBytes =
      CanonicalMessageCodec.encodeStatusUpdatePayload(
        StatusUpdatePayload(
          correlationRequestId = correlationRequestId,
          targetOriginMessageId = targetOriginMessageId,
          targetOriginDeviceId = targetOriginDeviceId,
          status = status,
          updatedAtEpochMs = nowMs,
        ),
      )
    return securityProcessor.createSignedEnvelope(
      messageId = messageId,
      correlationRequestId = envelopeCorrelationId,
      senderRole = senderRole,
      authorityCert = authorityCert,
      messageType = MessageType.REQUEST_STATUS_UPDATE,
      priority = MessagePriority.HIGH,
      originCreatedAtEpochMs = nowMs,
      initialTtlSeconds = ttlSeconds,
      maxHops = 5,
      sequenceNumber = sequenceNumber,
      payloadBytes = payloadBytes,
      signer = responder,
    )
  }

  @Test
  fun validResponderStatusUpdates_persistTrackingAndAdvanceFromAckToResolved() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responder = SoftwareEcdsaMessageSigner()
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = responder.deviceId,
        subjectPublicKey = responder.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs.get() - 10_000L,
        expiresAtEpochMs = wallMs.get() + 600_000L,
        rootSigner = agencyRoot::sign,
      )
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)

    // 1. RESPONDER_RECEIVED ACK creates initial RECEIVED_BY_RESPONDER tracking state.
    val ackId = UuidV7Generator().nextId()
    val ackEnv =
      securityProcessor.createSignedEnvelope(
        messageId = ackId,
        correlationRequestId = reqId,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = cert,
        messageType = MessageType.DELIVERY_ACK,
        priority = MessagePriority.HIGH,
        originCreatedAtEpochMs = wallMs.get(),
        initialTtlSeconds = 3_600L,
        maxHops = 6,
        sequenceNumber = wallMs.get(),
        payloadBytes =
          CanonicalMessageCodec.encodeAckPayload(
            DeliveryAckPayload(
              targetMessageId = originMsgId,
              correlationRequestId = reqId,
              targetOriginDeviceId = citizen.signer.deviceId,
              ackType = AckType.RESPONDER_RECEIVED,
              ackCreatedAtEpochMs = wallMs.get(),
            ),
          ),
        signer = responder,
      )
    assertTrue(citizen.router.processIncomingEnvelope(ackEnv) is IncomingMessageOutcome.Accepted)
    val afterAck = citizen.emergencyRepo.observeResponseTrackingForRequest(reqId).first()
    assertNotNull(afterAck)
    assertEquals(ResponderResponseStatus.RECEIVED_BY_RESPONDER, afterAck!!.responseStatus)
    assertEquals(responder.deviceId, afterAck.responderDeviceId)
    assertEquals(InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER, afterAck.verifiedAuthorityState)
    assertEquals(ackId, afterAck.statusUpdateMessageId)

    // 2. ACKNOWLEDGED -> IN_PROGRESS -> RESOLVED status updates.
    val steps =
      listOf(
        Triple(EmergencyStatus.ACKNOWLEDGED, 2L, ResponderResponseStatus.ACKNOWLEDGED),
        Triple(EmergencyStatus.IN_PROGRESS, 3L, ResponderResponseStatus.IN_PROGRESS),
        Triple(EmergencyStatus.RESOLVED, 4L, ResponderResponseStatus.RESOLVED),
      )
    for ((targetStatus, seq, expectedTrackingStatus) in steps) {
      val t = wallMs.addAndGet(5_000L)
      val updateEnv =
        buildStatusEnvelope(
          responder = responder,
          authorityCert = cert,
          correlationRequestId = reqId,
          targetOriginMessageId = originMsgId,
          targetOriginDeviceId = citizen.signer.deviceId,
          status = targetStatus,
          sequenceNumber = seq,
          nowMs = t,
        )
      val outcome = citizen.router.processIncomingEnvelope(updateEnv)
      assertTrue(outcome is IncomingMessageOutcome.Accepted)
      // Status updates targeting this device are short-circuited (not relayed further).
      assertFalse((outcome as IncomingMessageOutcome.Accepted).forwardedForRelay)

      val tracking = citizen.emergencyRepo.getResponseTrackingForRequest(reqId)
      assertNotNull(tracking)
      assertEquals(expectedTrackingStatus, tracking!!.responseStatus)
      assertEquals(responder.deviceId, tracking.responderDeviceId)
      assertEquals(InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER, tracking.verifiedAuthorityState)
      assertEquals(t, tracking.receivedAtEpochMs)
      assertEquals(updateEnv.originPacket.messageId, tracking.statusUpdateMessageId)
      assertEquals(seq, tracking.sequenceNumber)
      assertEquals(targetStatus, citizen.emergencyRepo.getRequestById(reqId)!!.status)
    }
  }

  @Test
  fun missingCertificate_roleClaimAlone_isRejectedAndDoesNotAdvanceTracking() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val spoofedVolunteer = SoftwareEcdsaMessageSigner()
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)

    val noCertUpdate =
      buildStatusEnvelope(
        responder = spoofedVolunteer,
        authorityCert = null,
        senderRole = UserRole.VOLUNTEER,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    val outcome = citizen.router.processIncomingEnvelope(noCertUpdate)
    assertTrue(outcome is IncomingMessageOutcome.RejectedInvalid)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(reqId))
    assertEquals(EmergencyStatus.SAVED_LOCALLY, citizen.emergencyRepo.getRequestById(reqId)!!.status)
    assertFalse(citizen.store.seen.containsKey(noCertUpdate.originPacket.messageId))
  }

  @Test
  fun invalidAuthorityCertificates_wrongRootExpiredAndWrongDevice_areRejected() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val wrongRoot = SoftwareEcdsaMessageSigner()
    val responder = SoftwareEcdsaMessageSigner()
    val otherDevice = SoftwareEcdsaMessageSigner()
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)

    val invalidCerts =
      listOf(
        // Wrong root key
        BundledAgencyTrustVerifier.buildSignedCertificate(
          responder.deviceId, responder.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 5_000L, wallMs.get() + 60_000L, wrongRoot::sign,
        ),
        // Expired certificate
        BundledAgencyTrustVerifier.buildSignedCertificate(
          responder.deviceId, responder.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 60_000L, wallMs.get() - 1L, agencyRoot::sign,
        ),
        // Bound to different device/public key
        BundledAgencyTrustVerifier.buildSignedCertificate(
          otherDevice.deviceId, otherDevice.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 5_000L, wallMs.get() + 60_000L, agencyRoot::sign,
        ),
      )

    invalidCerts.forEachIndexed { idx, badCert ->
      val env =
        buildStatusEnvelope(
          responder = responder,
          authorityCert = badCert,
          correlationRequestId = reqId,
          targetOriginMessageId = originMsgId,
          targetOriginDeviceId = citizen.signer.deviceId,
          status = EmergencyStatus.ACKNOWLEDGED,
          sequenceNumber = 2L + idx,
          nowMs = wallMs.get(),
        )
      assertTrue(citizen.router.processIncomingEnvelope(env) is IncomingMessageOutcome.RejectedInvalid)
    }

    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(reqId))
    assertEquals(EmergencyStatus.SAVED_LOCALLY, citizen.emergencyRepo.getRequestById(reqId)!!.status)
  }

  @Test
  fun missingResponderReceiptCapability_gatewayOnlyCert_isRejected() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val gatewayOnly = SoftwareEcdsaMessageSigner()
    val gatewayOnlyCert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = gatewayOnly.deviceId,
        subjectPublicKey = gatewayOnly.publicKeyBytes,
        assignedRole = UserRole.ADMIN,
        capabilities = setOf(AuthorityCapability.GATEWAY_SYNC),
        issuedAtEpochMs = wallMs.get() - 10_000L,
        expiresAtEpochMs = wallMs.get() + 60_000L,
        rootSigner = agencyRoot::sign,
      )
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)

    val env =
      buildStatusEnvelope(
        responder = gatewayOnly,
        authorityCert = gatewayOnlyCert,
        senderRole = UserRole.ADMIN,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    val outcome = citizen.router.processIncomingEnvelope(env)
    assertTrue(outcome is IncomingMessageOutcome.RejectedInvalid)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(reqId))
    assertEquals(EmergencyStatus.SAVED_LOCALLY, citizen.emergencyRepo.getRequestById(reqId)!!.status)
  }

  @Test
  fun wrongTargetEmergency_andCorrelationMismatch_areRejected() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responder = SoftwareEcdsaMessageSigner()
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        responder.deviceId, responder.publicKeyBytes, UserRole.VOLUNTEER,
        setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 10_000L, wallMs.get() + 60_000L, agencyRoot::sign,
      )
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)
    val nonExistentReqId = citizen.uuidGen.nextId()

    // 1. Targets unknown emergency ID claiming this citizen device
    val unknownReqUpdate =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = nonExistentReqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    assertTrue(citizen.router.processIncomingEnvelope(unknownReqUpdate) is IncomingMessageOutcome.RejectedInvalid)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(nonExistentReqId))

    // 2. Envelope correlationRequestId disagrees with payload.correlationRequestId
    val mismatchedCorr =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
        envelopeCorrelationId = nonExistentReqId,
      )
    assertTrue(citizen.router.processIncomingEnvelope(mismatchedCorr) is IncomingMessageOutcome.RejectedInvalid)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(reqId))
    assertEquals(EmergencyStatus.SAVED_LOCALLY, citizen.emergencyRepo.getRequestById(reqId)!!.status)
  }

  @Test
  fun wrongCitizenOriginIdentity_isRejectedAndRelayedForeignEmergencyIsProtected() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responder = SoftwareEcdsaMessageSigner()
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        responder.deviceId, responder.publicKeyBytes, UserRole.VOLUNTEER,
        setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 10_000L, wallMs.get() + 60_000L, agencyRoot::sign,
      )
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)

    // 1. Right reqId + right originDeviceId, wrong targetOriginMessageId
    val wrongOriginMsgUpdate =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = citizen.uuidGen.nextId(),
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    assertTrue(citizen.router.processIncomingEnvelope(wrongOriginMsgUpdate) is IncomingMessageOutcome.RejectedInvalid)

    // 2. Right reqId + right originMsgId, wrong targetOriginDeviceId (mismatch against local emergency)
    val wrongCitizenIdUpdate =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = "other-citizen-device-id",
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    assertTrue(citizen.router.processIncomingEnvelope(wrongCitizenIdUpdate) is IncomingMessageOutcome.RejectedInvalid)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(reqId))

    // 3. Foreign relayed emergency stored on this device cannot be updated claiming this citizen's identity
    val otherCitizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (foreignReqId, foreignOriginMsgId) = saveCitizenSos(otherCitizen)
    val foreignEnvelope = otherCitizen.router.getNextOutboundBatch().single()
    assertTrue(citizen.router.processIncomingEnvelope(foreignEnvelope) is IncomingMessageOutcome.Accepted)

    val spoofedClaimLocal =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = foreignReqId,
        targetOriginMessageId = foreignOriginMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    assertTrue(citizen.router.processIncomingEnvelope(spoofedClaimLocal) is IncomingMessageOutcome.RejectedInvalid)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(foreignReqId))

    // 4. Genuine multi-hop relay of foreign status update never enters this device's citizen tracking
    val legitimateForeignUpdate =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = foreignReqId,
        targetOriginMessageId = foreignOriginMsgId,
        targetOriginDeviceId = otherCitizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    val relayOutcome = citizen.router.processIncomingEnvelope(legitimateForeignUpdate)
    assertTrue(relayOutcome is IncomingMessageOutcome.Accepted)
    assertTrue((relayOutcome as IncomingMessageOutcome.Accepted).forwardedForRelay)
    assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(foreignReqId))
  }

  @Test
  fun duplicateReplayStaleAndInvalidTransitions_areRejected() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_100_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responder = SoftwareEcdsaMessageSigner()
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        responder.deviceId, responder.publicKeyBytes, UserRole.VOLUNTEER,
        setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 10_000L, wallMs.get() + 60_000L, agencyRoot::sign,
      )
    val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
    val (reqId, originMsgId) = saveCitizenSos(citizen)

    // Advance to IN_PROGRESS at seq=3
    val ackEnv =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 2L,
        nowMs = wallMs.get(),
      )
    assertTrue(citizen.router.processIncomingEnvelope(ackEnv) is IncomingMessageOutcome.Accepted)

    // Duplicate exact messageId -> RejectedDuplicate
    assertTrue(citizen.router.processIncomingEnvelope(ackEnv) is IncomingMessageOutcome.RejectedDuplicate)

    val inProgressEnv =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.IN_PROGRESS,
        sequenceNumber = 3L,
        nowMs = wallMs.addAndGet(1_000L),
      )
    assertTrue(citizen.router.processIncomingEnvelope(inProgressEnv) is IncomingMessageOutcome.Accepted)

    // 1. Backward transition IN_PROGRESS -> ACKNOWLEDGED (even with higher seq) is RejectedInvalid
    val backwardToAck =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.ACKNOWLEDGED,
        sequenceNumber = 4L,
        nowMs = wallMs.addAndGet(1_000L),
      )
    assertTrue(citizen.router.processIncomingEnvelope(backwardToAck) is IncomingMessageOutcome.RejectedInvalid)

    // 2. Same status transition (IN_PROGRESS -> IN_PROGRESS) with new messageId is RejectedInvalid
    val repeatInProgress =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.IN_PROGRESS,
        sequenceNumber = 5L,
        nowMs = wallMs.addAndGet(1_000L),
      )
    assertTrue(citizen.router.processIncomingEnvelope(repeatInProgress) is IncomingMessageOutcome.RejectedInvalid)

    // 3. Stale sequenceNumber (seq=2 <= 3 even advancing toward RESOLVED) is RejectedInvalid
    val staleSequenceResolve =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.RESOLVED,
        sequenceNumber = 2L,
        nowMs = wallMs.addAndGet(1_000L),
      )
    assertTrue(citizen.router.processIncomingEnvelope(staleSequenceResolve) is IncomingMessageOutcome.RejectedInvalid)

    // 4. Unsupported status (CANCELLED) crafted in raw payload is RejectedInvalid
    val rawCancelled = ByteArrayOutputStream()
    DataOutputStream(rawCancelled).use { out ->
      out.write("MR_PAY_STS_V1".toByteArray(Charsets.US_ASCII))
      out.write(UuidV7Generator.toBytes(reqId))
      out.write(UuidV7Generator.toBytes(originMsgId))
      val idBytes = citizen.signer.deviceId.toByteArray(Charsets.UTF_8)
      out.writeShort(idBytes.size)
      out.write(idBytes)
      out.writeByte(EmergencyStatus.CANCELLED.ordinal)
      out.writeLong(wallMs.get())
    }
    val cancelledEnv =
      securityProcessor.createSignedEnvelope(
        messageId = citizen.uuidGen.nextId(),
        correlationRequestId = reqId,
        senderRole = UserRole.VOLUNTEER,
        authorityCert = cert,
        messageType = MessageType.REQUEST_STATUS_UPDATE,
        priority = MessagePriority.HIGH,
        originCreatedAtEpochMs = wallMs.get(),
        initialTtlSeconds = 3_600L,
        maxHops = 5,
        sequenceNumber = 6L,
        payloadBytes = rawCancelled.toByteArray(),
        signer = responder,
      )
    assertTrue(citizen.router.processIncomingEnvelope(cancelledEnv) is IncomingMessageOutcome.RejectedInvalid)

    // 5. Expired hop TTL is RejectedExpired
    val expiredEnv =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.RESOLVED,
        sequenceNumber = 7L,
        nowMs = wallMs.get(),
      ).let { valid ->
        valid.copy(hopHeader = valid.hopHeader.copy(remainingTtlSeconds = 0L))
      }
    assertTrue(citizen.router.processIncomingEnvelope(expiredEnv) is IncomingMessageOutcome.RejectedExpired)

    // Final valid RESOLVED at seq=8 succeeds, then backward RESOLVED -> IN_PROGRESS is rejected.
    val resolveEnv =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.RESOLVED,
        sequenceNumber = 8L,
        nowMs = wallMs.addAndGet(1_000L),
      )
    assertTrue(citizen.router.processIncomingEnvelope(resolveEnv) is IncomingMessageOutcome.Accepted)

    val backwardAfterResolve =
      buildStatusEnvelope(
        responder = responder,
        authorityCert = cert,
        correlationRequestId = reqId,
        targetOriginMessageId = originMsgId,
        targetOriginDeviceId = citizen.signer.deviceId,
        status = EmergencyStatus.IN_PROGRESS,
        sequenceNumber = 9L,
        nowMs = wallMs.addAndGet(1_000L),
      )
    assertTrue(citizen.router.processIncomingEnvelope(backwardAfterResolve) is IncomingMessageOutcome.RejectedInvalid)
    assertEquals(ResponderResponseStatus.RESOLVED, citizen.emergencyRepo.getResponseTrackingForRequest(reqId)!!.responseStatus)
  }

  @Test
  fun persistenceFailureRollsBackAtomically_andAckSentOnlyAfterDurablePersistence_andOriginalPacketPreserved() =
    runTest(dispatcher) {
      val wallMs = AtomicLong(1_735_600_100_000L)
      val agencyRoot = SoftwareEcdsaMessageSigner()
      val responder = SoftwareEcdsaMessageSigner()
      val cert =
        BundledAgencyTrustVerifier.buildSignedCertificate(
          responder.deviceId, responder.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), wallMs.get() - 10_000L, wallMs.get() + 60_000L, agencyRoot::sign,
        )
      val citizen = CitizenHarness(listOf(agencyRoot.publicKeyBytes), wallMs)
      val (reqId, originMsgId) = saveCitizenSos(citizen)
      val originalBytesBefore = citizen.store.outbox[originMsgId]!!.originPacketRawBytes.copyOf()

      // 1. Unverified status update arriving over BLE wire receives REJECTED_INVALID ACK (never ACCEPTED).
      val unverifiedUpdate =
        buildStatusEnvelope(
          responder = SoftwareEcdsaMessageSigner(),
          authorityCert = null,
          senderRole = UserRole.VOLUNTEER,
          correlationRequestId = reqId,
          targetOriginMessageId = originMsgId,
          targetOriginDeviceId = citizen.signer.deviceId,
          status = EmergencyStatus.ACKNOWLEDGED,
          sequenceNumber = 2L,
          nowMs = wallMs.get(),
        )
      val unverifiedBleRes =
        citizen.bleAdapter.receiveWireEnvelope(
          BleProtocolCodec.encodeWireEnvelope(unverifiedUpdate),
        )
      assertTrue(unverifiedBleRes.outcome is IncomingMessageOutcome.RejectedInvalid)
      assertEquals(
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_INVALID,
        unverifiedBleRes.ackFrame.status,
      )
      assertEquals(
        unverifiedUpdate.originPacket.messageId,
        BleBinaryUuid.fromByteString(unverifiedBleRes.ackFrame.messageId),
      )

      // 2. Persistence failure during valid update rolls back seen_messages + tracking + emergency,
      //    and BLE adapter emits REJECTED_INVALID ACK (never ACCEPTED).
      val validUpdate =
        buildStatusEnvelope(
          responder = responder,
          authorityCert = cert,
          correlationRequestId = reqId,
          targetOriginMessageId = originMsgId,
          targetOriginDeviceId = citizen.signer.deviceId,
          status = EmergencyStatus.ACKNOWLEDGED,
          sequenceNumber = 2L,
          nowMs = wallMs.addAndGet(1_000L),
        )
      citizen.store.failOnEmergencyUpdate.set(true)
      val failedBleRes =
        citizen.bleAdapter.receiveWireEnvelope(
          BleProtocolCodec.encodeWireEnvelope(validUpdate),
        )
      assertTrue(failedBleRes.outcome is IncomingMessageOutcome.RejectedInvalid)
      assertEquals(
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_INVALID,
        failedBleRes.ackFrame.status,
      )
      assertNull(citizen.emergencyRepo.getResponseTrackingForRequest(reqId))
      assertEquals(EmergencyStatus.SAVED_LOCALLY, citizen.emergencyRepo.getRequestById(reqId)!!.status)
      assertFalse(citizen.store.seen.containsKey(validUpdate.originPacket.messageId))

      // 3. Recovery retry once DB succeeds persists tracking and returns BLE ACCEPTED ACK.
      citizen.store.failOnEmergencyUpdate.set(false)
      val recoveredBleRes =
        citizen.bleAdapter.receiveWireEnvelope(
          BleProtocolCodec.encodeWireEnvelope(validUpdate),
        )
      assertTrue(recoveredBleRes.outcome is IncomingMessageOutcome.Accepted)
      assertEquals(
        BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED,
        recoveredBleRes.ackFrame.status,
      )
      assertEquals(
        ResponderResponseStatus.ACKNOWLEDGED,
        citizen.emergencyRepo.getResponseTrackingForRequest(reqId)!!.responseStatus,
      )

      // 4. Original SOS packet bytes and citizen metadata remain strictly untouched.
      val outboxAfter = citizen.store.outbox[originMsgId]!!
      assertArrayEquals(originalBytesBefore, outboxAfter.originPacketRawBytes)
      val reqAfter = citizen.emergencyRepo.getRequestById(reqId)!!
      assertEquals(citizen.signer.deviceId, reqAfter.originDeviceId)
      assertEquals(originMsgId, reqAfter.originMessageId)
      assertEquals(InboundTrustState.LOCAL_ORIGIN, reqAfter.inboundTrustState)
      assertEquals("Pier 4 Gate", reqAfter.locationNote)
      assertEquals("Blocked stairwell, oxygen required", reqAfter.details)
    }
}
