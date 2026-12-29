package com.meshrescue.app.presentation.volunteer

import com.meshrescue.app.communication.messaging.AuthorityCapability
import com.meshrescue.app.communication.messaging.BundledAgencyTrustVerifier
import com.meshrescue.app.communication.messaging.ResponderAuthorityValidator
import com.meshrescue.app.communication.messaging.ResponderCredential
import com.meshrescue.app.communication.messaging.ResponderCredentialProvider
import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.communication.messaging.UnprovisionedResponderCredentialProvider
import com.meshrescue.app.communication.messaging.VolunteerMissionCoordinator
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.dao.VolunteerMissionDao
import com.meshrescue.app.data.local.dao.VolunteerProfileDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.local.entity.VolunteerMissionEntity
import com.meshrescue.app.data.local.entity.VolunteerProfileEntity
import com.meshrescue.app.data.repository.PersistentSessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.model.VolunteerMissionStatus
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VolunteerViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  private class InMemoryFixture {
    val profileEntity = MutableStateFlow<VolunteerProfileEntity?>(null)
    val emergencies = linkedMapOf<String, EmergencyEntity>()
    val missions = linkedMapOf<String, VolunteerMissionEntity>()
    val outbox = linkedMapOf<String, MeshOutboxEntity>()
    val seen = linkedMapOf<String, SeenMessageEntity>()
    val failOutbox = AtomicBoolean(false)

    val emergencyFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())
    val missionFlow = MutableStateFlow<Map<String, VolunteerMissionEntity>>(emptyMap())

    val profileDao =
      object : VolunteerProfileDao {
        override fun observeProfile(profileId: String): Flow<VolunteerProfileEntity?> = profileEntity
        override suspend fun getProfile(profileId: String): VolunteerProfileEntity? = profileEntity.value
        override suspend fun upsert(entity: VolunteerProfileEntity) {
          profileEntity.value = entity
        }
      }

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
          val eSnap = emergencies.toMap()
          val mSnap = missions.toMap()
          val oSnap = outbox.toMap()
          val sSnap = seen.toMap()
          return try {
            block()
          } catch (t: Throwable) {
            emergencies.clear(); emergencies.putAll(eSnap)
            missions.clear(); missions.putAll(mSnap)
            outbox.clear(); outbox.putAll(oSnap)
            seen.clear(); seen.putAll(sSnap)
            emergencyFlow.value = emergencies.toMap()
            missionFlow.value = missions.toMap()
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

        override suspend fun updateMeshDeliveryState(id: String, meshDeliveryState: String, updatedAtEpochMs: Long) = 1
      }

    val missionDao =
      object : VolunteerMissionDao {
        override fun observeAll(): Flow<List<VolunteerMissionEntity>> =
          missionFlow.map { m -> m.values.sortedByDescending { it.updatedAtEpochMs } }

        override suspend fun getByRequestId(correlationRequestId: String): VolunteerMissionEntity? =
          missions[correlationRequestId]

        override suspend fun insertIfAbsent(entity: VolunteerMissionEntity): Long {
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
          if (failOutbox.get()) error("Simulated outbox SQLite write failure")
          outbox[entity.messageId] = entity
        }

        override suspend fun update(entity: MeshOutboxEntity) = 0
        override suspend fun getById(messageId: String) = outbox[messageId]
        override suspend fun getPendingReadyByPriority(nowEpochMs: Long, limit: Int) = emptyList<MeshOutboxEntity>()
        override suspend fun getAllActive() = outbox.values.toList()
        override fun observeActive() = MutableStateFlow(outbox.values.toList())
        override suspend fun updateState(messageId: String, state: String) = 0
        override suspend fun markConfirmedByMessageId(messageId: String, correlationRequestId: String) = 0
        override suspend fun countOtherActiveForRequest(correlationRequestId: String, excludeMessageId: String) = 0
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

        override suspend fun exists(messageId: String) = messageId in seen
        override suspend fun getAllMessageIds() = seen.keys.toList()
        override suspend fun deleteExpired(nowEpochMs: Long) = 0
      }

    fun seedEmergency(
      id: String = UuidV7Generator().nextId(),
      severity: EmergencySeverity = EmergencySeverity.CRITICAL,
      location: String = "Harbor Bridge",
    ): EmergencyEntity {
      val entity =
        EmergencyEntity(
          id = id,
          category = EmergencyCategory.RESCUE.name,
          severity = severity.name,
          affectedPeople = 3,
          locationNote = location,
          details = "Stranded on roof",
          status = EmergencyStatus.SAVED_LOCALLY.name,
          createdAtEpochMs = 1_735_600_000_000L,
          updatedAtEpochMs = 1_735_600_000_000L,
          originDeviceId = "citizen-origin-device",
          originMessageId = UuidV7Generator().nextId(),
          inboundTrustState = InboundTrustState.MESH_RECEIVED_UNVERIFIED.name,
          meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY.name,
          hopCount = 1,
          syncSequence = 1L,
        )
      emergencies[id] = entity
      emergencyFlow.value = emergencies.toMap()
      return entity
    }
  }

  @Test
  fun viewModel_observesIncomingRequestsAcceptsStartsAndResolvesWithVerifiedAuthority() = runTest {
    val wallMs = AtomicLong(1_735_600_010_000L)
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responderSigner = SoftwareEcdsaMessageSigner()
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        subjectDeviceId = responderSigner.deviceId,
        subjectPublicKey = responderSigner.publicKeyBytes,
        assignedRole = UserRole.VOLUNTEER,
        capabilities = setOf(AuthorityCapability.RESPONDER_RECEIPT),
        issuedAtEpochMs = wallMs.get() - 10_000L,
        expiresAtEpochMs = wallMs.get() + 600_000L,
        rootSigner = agencyRoot::sign,
      )
    val trustVerifier = BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), wallMs::get)
    val fixture = InMemoryFixture()
    val sessionRepo =
      PersistentSessionStateRepository(
        volunteerProfileDao = fixture.profileDao,
        timeProvider = wallMs::get,
        ioDispatcher = testDispatcher,
        coroutineScope = backgroundScope,
      )
    val coordinator =
      VolunteerMissionCoordinator(
        emergencyDao = fixture.emergencyDao,
        volunteerMissionDao = fixture.missionDao,
        meshOutboxDao = fixture.outboxDao,
        seenMessageDao = fixture.seenDao,
        transactionRunner = fixture.txRunner,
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
      )

    val viewModel = VolunteerViewModel(sessionRepo, coordinator)
    val uiJob = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }
    val req = fixture.seedEmergency()

    // Observes incoming request cleanly and detects verified authority.
    assertFalse(viewModel.uiState.value.isLoading)
    assertTrue(viewModel.uiState.value.authorityStatus.isVerified)
    assertEquals(listOf(req.id), viewModel.uiState.value.incomingRequests.map { it.id })
    assertTrue(viewModel.uiState.value.activeMissions.isEmpty())

    // Accept mission -> moves from incoming to active with honest "queued (not delivered yet)" feedback.
    viewModel.acceptMission(req.id)
    assertTrue(viewModel.uiState.value.incomingRequests.isEmpty())
    assertEquals(1, viewModel.uiState.value.activeMissions.size)
    val active1 = viewModel.uiState.value.activeMissions.single()
    assertEquals(VolunteerMissionStatus.ACKNOWLEDGED, active1.missionStatus)
    assertTrue(active1.isVerifiedAuthority)
    assertTrue(active1.ackStatus is ResponderAckStatus.Queued)
    assertTrue(viewModel.uiState.value.actionFeedback!!.contains("queued", ignoreCase = true))
    assertTrue(viewModel.uiState.value.actionFeedback!!.contains("not delivered yet", ignoreCase = true))

    // Start response -> IN_PROGRESS.
    viewModel.startMission(req.id)
    assertEquals(
      VolunteerMissionStatus.IN_PROGRESS,
      viewModel.uiState.value.activeMissions.single().missionStatus,
    )

    // Resolve -> moves out of activeMissions into completedMissions.
    viewModel.resolveMission(req.id)
    assertTrue(viewModel.uiState.value.activeMissions.isEmpty())
    assertEquals(1, viewModel.uiState.value.completedMissions.size)
    assertEquals(
      VolunteerMissionStatus.RESOLVED,
      viewModel.uiState.value.completedMissions.single().missionStatus,
    )

    uiJob.cancel()
  }

  @Test
  fun viewModel_unverifiedAuthorityClearlyRepresentedAndDoesNotClaimCitizenNotified() = runTest {
    val fixture = InMemoryFixture()
    val responderSigner = SoftwareEcdsaMessageSigner()
    val sessionRepo =
      PersistentSessionStateRepository(
        volunteerProfileDao = fixture.profileDao,
        timeProvider = { 5_000L },
        ioDispatcher = testDispatcher,
        coroutineScope = backgroundScope,
      )
    val coordinator =
      VolunteerMissionCoordinator(
        emergencyDao = fixture.emergencyDao,
        volunteerMissionDao = fixture.missionDao,
        meshOutboxDao = fixture.outboxDao,
        seenMessageDao = fixture.seenDao,
        transactionRunner = fixture.txRunner,
        messageSigner = responderSigner,
        authorityValidator =
          ResponderAuthorityValidator(
            UnprovisionedResponderCredentialProvider,
            BundledAgencyTrustVerifier(),
          ),
        wallClockProvider = { 5_000L },
        elapsedRealtimeProvider = { 5_000L },
      )

    // Even switching Settings preview role to VOLUNTEER must NOT elevate authority!
    sessionRepo.selectRole(UserRole.VOLUNTEER)

    val viewModel = VolunteerViewModel(sessionRepo, coordinator)
    val uiJob = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }
    val req = fixture.seedEmergency()

    assertFalse(viewModel.uiState.value.authorityStatus.isVerified)
    assertTrue(
      viewModel.uiState.value.authorityStatus.label.contains("Unverified", ignoreCase = true),
    )

    viewModel.acceptMission(req.id)
    val active = viewModel.uiState.value.activeMissions.single()
    assertFalse(active.isVerifiedAuthority)
    assertTrue(active.ackStatus is ResponderAckStatus.SkippedUnverified)
    val feedback = viewModel.uiState.value.actionFeedback!!
    assertFalse(feedback.contains("Citizen notified", ignoreCase = true))
    assertTrue(feedback.contains("not agency verified", ignoreCase = true))
    assertEquals(0, fixture.outbox.size)

    uiJob.cancel()
  }

  @Test
  fun viewModel_surfacesActionErrorsAndPersistsReadinessAcrossRecreation() = runTest(StandardTestDispatcher()) {
    val fixture = InMemoryFixture()
    val agencyRoot = SoftwareEcdsaMessageSigner()
    val responderSigner = SoftwareEcdsaMessageSigner()
    val wallMs = 5_000L
    val cert =
      BundledAgencyTrustVerifier.buildSignedCertificate(
        responderSigner.deviceId,
        responderSigner.publicKeyBytes,
        UserRole.VOLUNTEER,
        setOf(AuthorityCapability.RESPONDER_RECEIPT),
        1_000L,
        10_000L,
        agencyRoot::sign,
      )
    val sessionRepo1 =
      PersistentSessionStateRepository(
        volunteerProfileDao = fixture.profileDao,
        timeProvider = { 9_000L },
        ioDispatcher = StandardTestDispatcher(testScheduler),
        coroutineScope = backgroundScope,
      )
    val coordinator =
      VolunteerMissionCoordinator(
        emergencyDao = fixture.emergencyDao,
        volunteerMissionDao = fixture.missionDao,
        meshOutboxDao = fixture.outboxDao,
        seenMessageDao = fixture.seenDao,
        transactionRunner = fixture.txRunner,
        messageSigner = responderSigner,
        authorityValidator =
          ResponderAuthorityValidator(
            object : ResponderCredentialProvider {
              override suspend fun getResponderCredential() = ResponderCredential(UserRole.VOLUNTEER, cert)
            },
            BundledAgencyTrustVerifier(listOf(agencyRoot.publicKeyBytes), { wallMs }),
          ),
        wallClockProvider = { wallMs },
        elapsedRealtimeProvider = { 5_000L },
      )

    val viewModel = VolunteerViewModel(sessionRepo1, coordinator)
    val uiJob = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
    runCurrent()

    // 1. Outbox failure during accept -> surfaces clear actionError, keeps incoming list intact.
    val req = fixture.seedEmergency()
    fixture.failOutbox.set(true)
    viewModel.acceptMission(req.id)
    runCurrent()
    assertNotNull(viewModel.uiState.value.actionError)
    assertNull(viewModel.uiState.value.actionFeedback)
    assertEquals(1, viewModel.uiState.value.incomingRequests.size)
    assertTrue(viewModel.uiState.value.activeMissions.isEmpty())

    // 2. Missing request error surfaces cleanly.
    fixture.failOutbox.set(false)
    viewModel.dismissActionMessages()
    assertNull(viewModel.uiState.value.actionError)
    viewModel.startMission("missing-id")
    runCurrent()
    assertNotNull(viewModel.uiState.value.actionError)

    // 3. Readiness availability & capabilities persist across repository recreation.
    viewModel.onAvailabilityChanged(true)
    viewModel.onCapabilityToggled("Search & Rescue")
    sessionRepo1.awaitPendingWrites()
    runCurrent()
    assertTrue(viewModel.uiState.value.isAvailable)
    assertTrue("Search & Rescue" in viewModel.uiState.value.selectedCapabilities)

    val sessionRepo2 =
      PersistentSessionStateRepository(
        volunteerProfileDao = fixture.profileDao,
        ioDispatcher = StandardTestDispatcher(testScheduler),
        coroutineScope = backgroundScope,
      )
    val restored = sessionRepo2.reloadFromStore()
    assertTrue(restored.isAvailable)
    assertTrue("Search & Rescue" in restored.capabilities)

    uiJob.cancel()
  }
}
