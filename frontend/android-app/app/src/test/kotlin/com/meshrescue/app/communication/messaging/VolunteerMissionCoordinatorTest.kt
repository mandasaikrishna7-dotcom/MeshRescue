package com.meshrescue.app.communication.messaging

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.DeliveryAckDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.PeerRelayDao
import com.meshrescue.app.data.local.dao.ResponderTrackingDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.dao.VolunteerMissionDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.ResponderTrackingEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.local.entity.VolunteerMissionEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.data.repository.RoomEmergencyRepository
import com.meshrescue.app.data.repository.RoomMeshQueueRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.MissionActionResult
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.ResponderResponseStatus
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.model.VolunteerMissionStatus
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VolunteerMissionCoordinatorTest {
  private val dispatcher = UnconfinedTestDispatcher()

  private class SharedInMemoryDatabase {
    val emergencies = linkedMapOf<String, EmergencyEntity>()
    val missions = linkedMapOf<String, VolunteerMissionEntity>()
    val outbox = linkedMapOf<String, MeshOutboxEntity>()
    val seen = linkedMapOf<String, SeenMessageEntity>()
    val acks = linkedMapOf<String, DeliveryAckEntity>()
    val relays = linkedSetOf<Pair<String, String>>()
    val tracking = linkedMapOf<String, ResponderTrackingEntity>()

    val emergencyFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())
    val missionFlow = MutableStateFlow<Map<String, VolunteerMissionEntity>>(emptyMap())
    val outboxFlow = MutableStateFlow<List<MeshOutboxEntity>>(emptyList())
    val trackingFlow = MutableStateFlow<Map<String, ResponderTrackingEntity>>(emptyMap())

    val failOnOutboxMessageType = AtomicInteger(-1) // -1=never, else ordinal of MessageType
    val failMissionInsertRace = AtomicBoolean(false)
    var onInsertIfAbsentGate: (suspend () -> Unit)? = null

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
          val eSnap = emergencies.toMap()
          val mSnap = missions.toMap()
          val oSnap = outbox.toMap()
          val sSnap = seen.toMap()
          val aSnap = acks.toMap()
          val rSnap = relays.toSet()
          val tSnap = tracking.toMap()
          return try {
            block()
          } catch (t: Throwable) {
            emergencies.clear(); emergencies.putAll(eSnap)
            missions.clear(); missions.putAll(mSnap)
            outbox.clear(); outbox.putAll(oSnap)
            seen.clear(); seen.putAll(sSnap)
            acks.clear(); acks.putAll(aSnap)
            relays.clear(); relays.addAll(rSnap)
            tracking.clear(); tracking.putAll(tSnap)
            emergencyFlow.value = emergencies.toMap()
            missionFlow.value = missions.toMap()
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

    val missionDao =
      object : VolunteerMissionDao {
        override fun observeAll(): Flow<List<VolunteerMissionEntity>> =
          missionFlow.map { m -> m.values.sortedByDescending { it.updatedAtEpochMs } }

        override suspend fun getByRequestId(correlationRequestId: String): VolunteerMissionEntity? =
          missions[correlationRequestId]

        override suspend fun insertIfAbsent(entity: VolunteerMissionEntity): Long {
          this@SharedInMemoryDatabase.onInsertIfAbsentGate?.invoke()
          if (failMissionInsertRace.get()) return -1L
          if (entity.correlationRequestId in missions) return -1L
          missions[entity.correlationRequestId] = entity
          missionFlow.value = missions.toMap()
          return 1L
        }

        override suspend fun update(entity: VolunteerMissionEntity): Int {
          if (entity.correlationRequestId !in missions) return 0
          missions[entity.correlationRequestId] = entity
          missionFlow.value = missions.toMap()
          return 1
        }
      }

    val outboxDao =
      object : MeshOutboxDao {
        override suspend fun insert(entity: MeshOutboxEntity) {
          val blockedType = failOnOutboxMessageType.get()
          if (blockedType >= 0 && entity.messageType == MessageType.entries[blockedType].name) {
            error("Simulated outbox insert failure for ${entity.messageType}")
          }
          outbox[entity.messageId] = entity
          outboxFlow.value = outbox.values.toList()
        }

        override suspend fun update(entity: MeshOutboxEntity): Int = 0
        override suspend fun getById(messageId: String): MeshOutboxEntity? = outbox[messageId]
        override suspend fun getPendingReadyByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxEntity> =
          outbox.values
            .filter { (it.state == "PENDING" || it.state == "RELAYED") && it.nextAttemptAtEpochMs <= nowEpochMs }
            .sortedWith(compareBy<MeshOutboxEntity> { it.priority }.thenBy { it.createdAtEpochMs })
            .take(limit)

        override suspend fun getAllActive(): List<MeshOutboxEntity> =
          outbox.values.filter { it.state == "PENDING" || it.state == "RELAYED" }

        override fun observeActive(): Flow<List<MeshOutboxEntity>> = outboxFlow
        override suspend fun updateState(messageId: String, state: String): Int = 0
        override suspend fun markConfirmedByMessageId(messageId: String, correlationRequestId: String): Int {
          val cur = outbox[messageId] ?: return 0
          if (cur.correlationRequestId != correlationRequestId || (cur.state != "PENDING" && cur.state != "RELAYED")) return 0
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

        override suspend fun updateRetrySchedule(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long): Int = 0
        override suspend fun updateCheckpoint(
          messageId: String,
          remainingTtlSeconds: Long,
          hopSignature: ByteArray,
          relayerDeviceId: String,
          relayerPublicKey: ByteArray,
          lastCheckpointElapsedMs: Long,
          lastCheckpointWallMs: Long,
        ): Int = 0

        override suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long): Int = 0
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

    val responderTrackingDao =
      object : ResponderTrackingDao {
        override fun observeAll(): Flow<List<ResponderTrackingEntity>> =
          trackingFlow.map { m -> m.values.sortedByDescending { it.receivedAtEpochMs } }

        override fun observeByEmergencyId(emergencyRequestId: String): Flow<ResponderTrackingEntity?> =
          trackingFlow.map { m -> m[emergencyRequestId] }

        override suspend fun getByEmergencyId(emergencyRequestId: String): ResponderTrackingEntity? =
          tracking[emergencyRequestId]

        override suspend fun upsert(entity: ResponderTrackingEntity) {
          tracking[entity.emergencyRequestId] = entity
          trackingFlow.value = tracking.toMap()
        }
      }
  }

  private fun insertRemoteEmergency(
    db: SharedInMemoryDatabase,
    requestId: String = UuidV7Generator().nextId(),
    originDeviceId: String = "citizen-device-1",
    originMessageId: String = UuidV7Generator().nextId(),
    severity: EmergencySeverity = EmergencySeverity.CRITICAL,
    status: EmergencyStatus = EmergencyStatus.SAVED_LOCALLY,
    deliveryState: MeshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
    trustState: InboundTrustState = InboundTrustState.MESH_RECEIVED_UNVERIFIED,
  ): EmergencyEntity {
    val entity =
      EmergencyEntity(
        id = requestId,
        category = EmergencyCategory.RESCUE.name,
        severity = severity.name,
        affectedPeople = 3,
        locationNote = "North Pier",
        details = "Trapped on second floor",
        status = status.name,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
        originDeviceId = originDeviceId,
        originMessageId = originMessageId,
        inboundTrustState = trustState.name,
        meshDeliveryState = deliveryState.name,
        hopCount = 1,
        syncSequence = 1L,
      )
    db.emergencies[entity.id] = entity
    db.emergencyFlow.value = db.emergencies.toMap()
    return entity
  }

  @Test
  fun validResponderCredential_acceptInProgressResolve_emitsExactAckAndAdvancesCitizenMesh() = runTest(dispatcher) {
    val wallMs = AtomicLong(1_735_600_010_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val citizenSigner = SoftwareEcdsaMessageSigner()
    val responderSigner = SoftwareEcdsaMessageSigner()

    // Citizen creates signed SOS and relays envelope to Responder.
    val citizenDb = SharedInMemoryDatabase()
    val citizenRepo =
      RoomEmergencyRepository(
        emergencyDao = citizenDb.emergencyDao,
        meshOutboxDao = citizenDb.outboxDao,
        seenMessageDao = citizenDb.seenDao,
        transactionRunner = citizenDb.txRunner,
        messageSigner = citizenSigner,
        elapsedRealtimeProvider = { 5_000L },
        ioDispatcher = dispatcher,
        responderTrackingDao = citizenDb.responderTrackingDao,
      )
    val citizenQueueRepo =
      RoomMeshQueueRepository(
        emergencyDao = citizenDb.emergencyDao,
        meshOutboxDao = citizenDb.outboxDao,
        seenMessageDao = citizenDb.seenDao,
        deliveryAckDao = citizenDb.ackDao,
        peerRelayDao = citizenDb.peerRelayDao,
        transactionRunner = citizenDb.txRunner,
        ioDispatcher = dispatcher,
        responderTrackingDao = citizenDb.responderTrackingDao,
      )
    val citizenRouter =
      MeshRouter(
        queueRepository = citizenQueueRepo,
        signer = citizenSigner,
        authorityVerifier = BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), wallMs::get),
        wallClockProvider = wallMs::get,
        elapsedRealtimeProvider = { 5_000L },
      )

    val reqId = UuidV7Generator().nextId()
    val sos =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Old Ferry Terminal",
        details = "Crush injury",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs.get(),
        updatedAtEpochMs = wallMs.get(),
      )
    assertTrue(citizenRepo.saveRequest(sos).isSuccess)
    val citizenEnvelope = citizenRouter.getNextOutboundBatch(5).single()
    val originalPacketBytes = citizenEnvelope.originPacketRawBytes!!.copyOf()

    // Responder receives Citizen SOS through MeshRouter.
    val responderDb = SharedInMemoryDatabase()
    val responderQueueRepo =
      RoomMeshQueueRepository(
        emergencyDao = responderDb.emergencyDao,
        meshOutboxDao = responderDb.outboxDao,
        seenMessageDao = responderDb.seenDao,
        deliveryAckDao = responderDb.ackDao,
        peerRelayDao = responderDb.peerRelayDao,
        transactionRunner = responderDb.txRunner,
        ioDispatcher = dispatcher,
      )
    val trustVerifier = BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), wallMs::get)
    val responderRouter =
      MeshRouter(
        queueRepository = responderQueueRepo,
        signer = responderSigner,
        authorityVerifier = trustVerifier,
        wallClockProvider = wallMs::get,
        elapsedRealtimeProvider = { 5_000L },
      )
    assertTrue(responderRouter.processIncomingEnvelope(citizenEnvelope) is IncomingMessageOutcome.Accepted)

    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = responderSigner.deviceId,
        subjectPublicKey = responderSigner.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs.get() - 60_000L,
        expiresAtEpochMs = wallMs.get() + 600_000L,
        rootSigner = agencyRoot::sign,
      )
    val transportWakeCount = AtomicInteger(0)
    val coordinator =
      VolunteerMissionCoordinator(
        emergencyDao = responderDb.emergencyDao,
        volunteerMissionDao = responderDb.missionDao,
        meshOutboxDao = responderDb.outboxDao,
        seenMessageDao = responderDb.seenDao,
        transactionRunner = responderDb.txRunner,
        messageSigner = responderSigner,
        authorityValidator =
          ResponderAuthorityValidator(
            credentialProvider =
              object : ResponderCredentialProvider {
                override suspend fun getResponderCredential() =
                  ResponderCredential(UserRole.VOLUNTEER, cert)
              },
            authorityVerifier = trustVerifier,
          ),
        wallClockProvider = wallMs::get,
        elapsedRealtimeProvider = { 5_000L },
        onOutboundQueued = { transportWakeCount.incrementAndGet() },
      )

    // Available queue shows SOS; active missions empty initially.
    assertEquals(listOf(reqId), coordinator.observeAvailableIncomingRequests().first().map { it.id })
    assertTrue(coordinator.observeActiveMissions().first().isEmpty())

    // 1. Accept mission -> persists locally, preserves citizen origin, queues exact ACK + STATUS_UPDATE.
    wallMs.set(1_735_600_020_000L)
    val acceptResult = coordinator.acceptMission(reqId)
    assertTrue(acceptResult is MissionActionResult.Success)
    val accepted = (acceptResult as MissionActionResult.Success).mission
    assertFalse(acceptResult.wasAlreadyApplied)
    assertEquals(VolunteerMissionStatus.ACKNOWLEDGED, accepted.missionStatus)
    assertTrue(accepted.isVerifiedAuthority)
    assertTrue(accepted.ackStatus is ResponderAckStatus.Queued)
    val queuedAck = accepted.ackStatus as ResponderAckStatus.Queued
    assertEquals(citizenEnvelope.originPacket.messageId, queuedAck.targetMessageId)
    assertEquals(citizenSigner.deviceId, queuedAck.targetOriginDeviceId)
    assertEquals(citizenSigner.deviceId, accepted.emergency.originDeviceId)
    assertEquals(citizenEnvelope.originPacket.messageId, accepted.emergency.originMessageId)
    assertEquals(1, transportWakeCount.get())

    // Duplicate accept is idempotent (no duplicate ACK or status update).
    val duplicateAccept = coordinator.acceptMission(reqId)
    assertTrue(duplicateAccept is MissionActionResult.Success)
    assertTrue((duplicateAccept as MissionActionResult.Success).wasAlreadyApplied)
    assertEquals(1, transportWakeCount.get())

    // Available queue is now empty; active missions holds this mission.
    assertTrue(coordinator.observeAvailableIncomingRequests().first().isEmpty())
    assertEquals(listOf(reqId), coordinator.observeActiveMissions().first().map { it.emergency.id })

    // 2. Start mission -> IN_PROGRESS.
    wallMs.set(1_735_600_030_000L)
    val startResult = coordinator.startMission(reqId)
    assertTrue(startResult is MissionActionResult.Success)
    assertEquals(VolunteerMissionStatus.IN_PROGRESS, (startResult as MissionActionResult.Success).mission.missionStatus)
    assertEquals(EmergencyStatus.IN_PROGRESS, responderDb.emergencies[reqId]!!.toDomain().status)
    assertEquals(citizenSigner.deviceId, responderDb.emergencies[reqId]!!.originDeviceId)
    assertEquals(citizenEnvelope.originPacket.messageId, responderDb.emergencies[reqId]!!.originMessageId)
    assertEquals(2, transportWakeCount.get())

    // 3. Resolve mission -> RESOLVED & removed from active missions.
    wallMs.set(1_735_600_040_000L)
    val resolveResult = coordinator.resolveMission(reqId)
    assertTrue(resolveResult is MissionActionResult.Success)
    assertEquals(VolunteerMissionStatus.RESOLVED, (resolveResult as MissionActionResult.Success).mission.missionStatus)
    assertEquals(EmergencyStatus.RESOLVED, responderDb.emergencies[reqId]!!.toDomain().status)
    assertTrue(coordinator.observeActiveMissions().first().isEmpty())
    assertEquals(3, transportWakeCount.get())

    // Original citizen packet in responder's relay outbox remained byte-for-byte untouched!
    assertArrayEquals(
      originalPacketBytes,
      responderDb.outbox[citizenEnvelope.originPacket.messageId]!!.originPacketRawBytes,
    )

    // Deliver Responder's outbound ACK + status updates to Citizen and verify trust/delivery updates!
    val responderOutbound = responderRouter.getNextOutboundBatch(20)
    assertTrue(responderOutbound.any { it.originPacket.messageType == MessageType.DELIVERY_ACK })
    assertTrue(responderOutbound.any { it.originPacket.messageType == MessageType.REQUEST_STATUS_UPDATE })
    for (env in responderOutbound) {
      if (env.originPacket.messageId != citizenEnvelope.originPacket.messageId) {
        val outcome = citizenRouter.processIncomingEnvelope(env)
        assertTrue(outcome is IncomingMessageOutcome.Accepted)
      }
    }
    val citizenUpdated = citizenRepo.getRequestById(reqId)!!
    assertEquals(MeshDeliveryState.CONFIRMED_BY_RESPONDER, citizenUpdated.meshDeliveryState)
    assertEquals(EmergencyStatus.RESOLVED, citizenUpdated.status)
    assertEquals(InboundTrustState.LOCAL_ORIGIN, citizenUpdated.inboundTrustState)
    assertEquals(
      ResponderResponseStatus.RESOLVED,
      citizenRepo.getResponseTrackingForRequest(reqId)?.responseStatus,
    )
  }

  @Test
  fun concurrentClaimConflict_allowsOneWinnerAndRejectsLoserAtomically() = runTest(StandardTestDispatcher()) {
    val db = SharedInMemoryDatabase()
    val emergency = insertRemoteEmergency(db)
    val responderA = SoftwareEcdsaMessageSigner()
    val responderB = SoftwareEcdsaMessageSigner()

    // Coordinator B passes the pre-transaction check while unclaimed, then pauses inside its
    // credential check so Coordinator A commits inside SQLite first (real SQLite TX race).
    val gateEntered = CompletableDeferred<Unit>()
    val releaseGate = CompletableDeferred<Unit>()
    val credProviderB =
      object : ResponderCredentialProvider {
        override suspend fun getResponderCredential(): ResponderCredential? {
          gateEntered.complete(Unit)
          releaseGate.await()
          return null
        }
      }

    val coordA =
      VolunteerMissionCoordinator(
        emergencyDao = db.emergencyDao,
        volunteerMissionDao = db.missionDao,
        meshOutboxDao = db.outboxDao,
        seenMessageDao = db.seenDao,
        transactionRunner = db.txRunner,
        messageSigner = responderA,
        authorityValidator = ResponderAuthorityValidator(UnprovisionedResponderCredentialProvider, BundledAgencyTrustVerifier()),
        elapsedRealtimeProvider = { 5_000L },
      )
    val coordB =
      VolunteerMissionCoordinator(
        emergencyDao = db.emergencyDao,
        volunteerMissionDao = db.missionDao,
        meshOutboxDao = db.outboxDao,
        seenMessageDao = db.seenDao,
        transactionRunner = db.txRunner,
        messageSigner = responderB,
        authorityValidator = ResponderAuthorityValidator(credProviderB, BundledAgencyTrustVerifier()),
        elapsedRealtimeProvider = { 5_000L },
      )

    // Launch Responder B first; it reads unclaimed mission then suspends before starting TX.
    val deferredB = async { coordB.acceptMission(emergency.id) }
    gateEntered.await()

    // Responder A claims & commits first.
    val resultA = coordA.acceptMission(emergency.id)
    assertTrue(resultA is MissionActionResult.Success)

    // Release Responder B -> enters TX, hits insertIfAbsent == -1L, aborts cleanly as Conflict!
    releaseGate.complete(Unit)
    val resultB = deferredB.await()
    assertTrue(resultB is MissionActionResult.Conflict)
    assertEquals(responderA.deviceId, db.missions[emergency.id]!!.responderDeviceId)
  }

  @Test
  fun invalidTransitions_rejectUnclaimedOrCompletedOrForeignMissions() = runTest(dispatcher) {
    val db = SharedInMemoryDatabase()
    val responderA = SoftwareEcdsaMessageSigner()
    val responderB = SoftwareEcdsaMessageSigner()
    val validator = ResponderAuthorityValidator(UnprovisionedResponderCredentialProvider, BundledAgencyTrustVerifier())
    val coordA =
      VolunteerMissionCoordinator(
        db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, responderA, validator,
        elapsedRealtimeProvider = { 5_000L },
      )
    val coordB =
      VolunteerMissionCoordinator(
        db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, responderB, validator,
        elapsedRealtimeProvider = { 5_000L },
      )

    // Missing ID -> NotFound
    assertTrue(coordA.acceptMission("missing-id") is MissionActionResult.NotFound)

    // Unclaimed start / resolve -> InvalidTransition
    val open = insertRemoteEmergency(db)
    assertTrue(coordA.startMission(open.id) is MissionActionResult.InvalidTransition)
    assertTrue(coordA.resolveMission(open.id) is MissionActionResult.InvalidTransition)

    // Claimed by A -> B cannot start/resolve/accept; resolved cannot start or accept
    assertTrue(coordA.acceptMission(open.id) is MissionActionResult.Success)
    assertTrue(coordB.startMission(open.id) is MissionActionResult.Conflict)
    assertTrue(coordB.resolveMission(open.id) is MissionActionResult.Conflict)
    assertTrue(coordA.resolveMission(open.id) is MissionActionResult.Success)
    assertTrue(coordA.startMission(open.id) is MissionActionResult.InvalidTransition)
    assertTrue(coordA.acceptMission(open.id) is MissionActionResult.InvalidTransition)

    // Already resolved/cancelled emergency cannot be claimed
    val cancelled = insertRemoteEmergency(db, status = EmergencyStatus.CANCELLED)
    assertTrue(coordA.acceptMission(cancelled.id) is MissionActionResult.InvalidTransition)
  }

  @Test
  fun noCertificateOrInvalidCertificate_persistsLocallyWithoutEmittingAckOrStatusUpdate() = runTest(dispatcher) {
    val db = SharedInMemoryDatabase()
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val wrongRoot = SoftwareEcdsaMessageSigner()
    val responderSigner = SoftwareEcdsaMessageSigner()
    val otherDevice = SoftwareEcdsaMessageSigner()
    val trustVerifier = BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), { 5_000L })

    // 1. No certificate provisioned (default AppContainer safety) -> no ACK, no status update, local persists!
    val req1 = insertRemoteEmergency(db)
    val noCertCoord =
      VolunteerMissionCoordinator(
        db.emergencyDao,
        db.missionDao,
        db.outboxDao,
        db.seenDao,
        db.txRunner,
        responderSigner,
        ResponderAuthorityValidator(UnprovisionedResponderCredentialProvider, trustVerifier),
        elapsedRealtimeProvider = { 5_000L },
      )
    val res1 = noCertCoord.acceptMission(req1.id)
    assertTrue(res1 is MissionActionResult.Success)
    val mission1 = (res1 as MissionActionResult.Success).mission
    assertFalse(mission1.isVerifiedAuthority)
    assertTrue(mission1.ackStatus is ResponderAckStatus.SkippedUnverified)
    assertEquals(0, db.outbox.size)
    // Local status transitions don't upgrade trust/delivery states.
    assertEquals(InboundTrustState.MESH_RECEIVED_UNVERIFIED.name, db.emergencies[req1.id]!!.inboundTrustState)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY.name, db.emergencies[req1.id]!!.meshDeliveryState)

    // 2. Invalid certs: wrong root, expired, wrong device, and missing RESPONDER_RECEIPT capability!
    val badCerts =
      listOf(
        BundledAgencyTrustVerifier.buildSignedCertificate(
          responderSigner.deviceId, responderSigner.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), 1_000L, 10_000L, wrongRoot::sign,
        ),
        BundledAgencyTrustVerifier.buildSignedCertificate(
          responderSigner.deviceId, responderSigner.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), 1_000L, 4_000L, agencyRoot::sign,
        ),
        BundledAgencyTrustVerifier.buildSignedCertificate(
          otherDevice.deviceId, otherDevice.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.RESPONDER_RECEIPT), 1_000L, 10_000L, agencyRoot::sign,
        ),
        BundledAgencyTrustVerifier.buildSignedCertificate(
          responderSigner.deviceId, responderSigner.publicKeyBytes, UserRole.VOLUNTEER,
          setOf(AuthorityCapability.GATEWAY_SYNC), 1_000L, 10_000L, agencyRoot::sign,
        ),
      )
    badCerts.forEach { cert ->
      val req = insertRemoteEmergency(db)
      val coord =
        VolunteerMissionCoordinator(
          db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, responderSigner,
          ResponderAuthorityValidator(
            object : ResponderCredentialProvider {
              override suspend fun getResponderCredential() = ResponderCredential(UserRole.VOLUNTEER, cert)
            },
            trustVerifier,
          ),
          elapsedRealtimeProvider = { 5_000L },
        )
      val res = coord.acceptMission(req.id)
      assertTrue(res is MissionActionResult.Success)
      assertFalse((res as MissionActionResult.Success).mission.isVerifiedAuthority)
      assertTrue(res.mission.ackStatus is ResponderAckStatus.SkippedUnverified)
      assertEquals(0, db.outbox.size)
    }
  }

  @Test
  fun legacyEmptyOriginMessageId_acceptsWithoutUncaughtExceptionAndSkipsAck() = runTest(dispatcher) {
    val db = SharedInMemoryDatabase()
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responderSigner = SoftwareEcdsaMessageSigner()
    val legacyEmergency = insertRemoteEmergency(db, originMessageId = "", originDeviceId = "")
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        responderSigner.deviceId, responderSigner.publicKeyBytes, UserRole.VOLUNTEER,
        setOf(AuthorityCapability.RESPONDER_RECEIPT), 1_000L, 10_000L, agencyRoot::sign,
      )
    val coord =
      VolunteerMissionCoordinator(
        db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, responderSigner,
        ResponderAuthorityValidator(
          object : ResponderCredentialProvider {
            override suspend fun getResponderCredential() = ResponderCredential(UserRole.VOLUNTEER, cert)
          },
          BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), { 5_000L }),
        ),
        elapsedRealtimeProvider = { 5_000L },
      )

    val res = coord.acceptMission(legacyEmergency.id)
    assertTrue(res is MissionActionResult.Success)
    val mission = (res as MissionActionResult.Success).mission
    assertTrue(mission.ackStatus is ResponderAckStatus.SkippedMissingOrigin)
    assertEquals("", db.emergencies[legacyEmergency.id]!!.originMessageId)
    assertEquals("", db.emergencies[legacyEmergency.id]!!.originDeviceId)
    // Only REQUEST_STATUS_UPDATE queued (zero DELIVERY_ACK created for empty originMessageId).
    assertFalse(db.outbox.values.any { it.messageType == MessageType.DELIVERY_ACK.name })
  }

  @Test
  fun ackAndStatusUpdateFailuresRollBackAtomically_andTransportWakeFailureDoesNotUndoPersistence() = runTest(dispatcher) {
    val db = SharedInMemoryDatabase()
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val realSigner = SoftwareEcdsaMessageSigner()
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        realSigner.deviceId, realSigner.publicKeyBytes, UserRole.VOLUNTEER,
        setOf(AuthorityCapability.RESPONDER_RECEIPT), 1_000L, 10_000L, agencyRoot::sign,
      )
    val trustVerifier = BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), { 5_000L })
    val credProvider =
      object : ResponderCredentialProvider {
        override suspend fun getResponderCredential() = ResponderCredential(UserRole.VOLUNTEER, cert)
      }

    // 1. ACK enqueue failure -> entire TX rolls back, returns Failure.
    val reqAckFail = insertRemoteEmergency(db)
    db.failOnOutboxMessageType.set(MessageType.DELIVERY_ACK.ordinal)
    val coordAckFail =
      VolunteerMissionCoordinator(
        db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, realSigner,
        ResponderAuthorityValidator(credProvider, trustVerifier),
        elapsedRealtimeProvider = { 5_000L },
      )
    val ackFailRes = coordAckFail.acceptMission(reqAckFail.id)
    assertTrue(ackFailRes is MissionActionResult.Failure)
    assertEquals(null, db.missions[reqAckFail.id])
    assertEquals(0, db.outbox.size)
    assertEquals(EmergencyStatus.SAVED_LOCALLY.name, db.emergencies[reqAckFail.id]!!.status)

    // 2. REQUEST_STATUS_UPDATE enqueue failure -> entire TX rolls back, returns Failure.
    db.failOnOutboxMessageType.set(MessageType.REQUEST_STATUS_UPDATE.ordinal)
    val statusQueueFail = coordAckFail.acceptMission(reqAckFail.id)
    assertTrue(statusQueueFail is MissionActionResult.Failure)
    assertEquals(null, db.missions[reqAckFail.id])
    assertEquals(0, db.outbox.size)
    db.failOnOutboxMessageType.set(-1)

    // 3. Status update signing failure -> caught cleanly, no DB changes.
    val failingSigner =
      object : MessageSigner {
        override val deviceId: String = realSigner.deviceId
        override val publicKeyBytes: ByteArray = realSigner.publicKeyBytes
        override fun sign(data: ByteArray): ByteArray = throw GeneralSecurityException("Keystore unavailable")
      }
    val coordSignFail =
      VolunteerMissionCoordinator(
        db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, failingSigner,
        ResponderAuthorityValidator(credProvider, trustVerifier),
        elapsedRealtimeProvider = { 5_000L },
      )
    val signFailRes = coordSignFail.acceptMission(reqAckFail.id)
    assertTrue(signFailRes is MissionActionResult.Failure)
    assertEquals(null, db.missions[reqAckFail.id])

    // 4. Transport wake-up failure AFTER TX commits must NOT undo local persistence!
    val coordTransportFail =
      VolunteerMissionCoordinator(
        db.emergencyDao, db.missionDao, db.outboxDao, db.seenDao, db.txRunner, realSigner,
        ResponderAuthorityValidator(credProvider, trustVerifier),
        elapsedRealtimeProvider = { 5_000L },
        onOutboundQueued = { throw IllegalStateException("Radios unavailable") },
      )
    val okDespiteTransport = coordTransportFail.acceptMission(reqAckFail.id)
    assertTrue(okDespiteTransport is MissionActionResult.Success)
    assertEquals(VolunteerMissionStatus.ACKNOWLEDGED.name, db.missions[reqAckFail.id]!!.missionStatus)
    assertEquals(2, db.outbox.size) // both ACK + STATUS_UPDATE persisted!
  }
}
