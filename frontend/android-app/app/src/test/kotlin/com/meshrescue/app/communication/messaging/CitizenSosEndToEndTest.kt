package com.meshrescue.app.communication.messaging

import android.Manifest
import com.meshrescue.app.communication.bluetooth.BleAdvertiseRequest
import com.meshrescue.app.communication.bluetooth.BleForegroundServiceEligibility
import com.meshrescue.app.communication.bluetooth.BleForegroundServicePolicy
import com.meshrescue.app.communication.bluetooth.BlePermissionPolicy
import com.meshrescue.app.communication.wifi.WifiDirectBackend
import com.meshrescue.app.communication.wifi.WifiDirectBackendCallbacks
import com.meshrescue.app.communication.wifi.WifiDirectCapabilityPolicy
import com.meshrescue.app.communication.wifi.WifiDirectHandle
import com.meshrescue.app.communication.wifi.WifiDirectHardwareSnapshot
import com.meshrescue.app.communication.wifi.WifiDirectLifecycleState
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.communication.wifi.WifiDirectPermissionPolicy
import com.meshrescue.app.communication.wifi.WifiDirectSignalRegistrar
import com.meshrescue.app.communication.wifi.WifiDirectSystemState
import com.meshrescue.app.communication.wifi.WifiDirectSystemStateObserver
import com.meshrescue.app.communication.wifi.WifiDirectSystemStateSource
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.DeliveryAckDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.PeerRelayDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.repository.RoomEmergencyRepository
import com.meshrescue.app.data.repository.RoomMeshQueueRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.MeshDeliveryState
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CitizenSosEndToEndTest {

  private val dispatcher = UnconfinedTestDispatcher()

  private inner class InMemoryStackFixture(
    signer: MessageSigner = SoftwareEcdsaMessageSigner(),
    throwOnOutboxInsert: AtomicBoolean = AtomicBoolean(false),
    wallMs: Long = 1_735_600_000_000L,
  ) {
    val emergencyMap = linkedMapOf<String, EmergencyEntity>()
    val outboxMap = linkedMapOf<String, MeshOutboxEntity>()
    val seenMap = linkedMapOf<String, SeenMessageEntity>()
    val ackMap = linkedMapOf<String, DeliveryAckEntity>()
    val relaySet = linkedSetOf<Pair<String, String>>()

    private val emergencyFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())
    private val outboxFlow = MutableStateFlow<List<MeshOutboxEntity>>(emptyList())

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
          val eSnap = emergencyMap.toMap()
          val oSnap = outboxMap.toMap()
          val sSnap = seenMap.toMap()
          val aSnap = ackMap.toMap()
          val rSnap = relaySet.toSet()
          return try {
            block()
          } catch (t: Throwable) {
            emergencyMap.clear(); emergencyMap.putAll(eSnap)
            outboxMap.clear(); outboxMap.putAll(oSnap)
            seenMap.clear(); seenMap.putAll(sSnap)
            ackMap.clear(); ackMap.putAll(aSnap)
            relaySet.clear(); relaySet.addAll(rSnap)
            emergencyFlow.value = emergencyMap.toMap()
            outboxFlow.value = outboxMap.values.toList()
            throw t
          }
        }
      }

    val emergencyDao =
      object : EmergencyDao {
        override suspend fun insert(entity: EmergencyEntity) {
          emergencyMap[entity.id] = entity
          emergencyFlow.value = emergencyMap.toMap()
        }

        override suspend fun update(entity: EmergencyEntity): Int {
          if (entity.id !in emergencyMap) return 0
          emergencyMap[entity.id] = entity
          emergencyFlow.value = emergencyMap.toMap()
          return 1
        }

        override suspend fun deleteById(id: String): Int {
          if (emergencyMap.remove(id) == null) return 0
          emergencyFlow.value = emergencyMap.toMap()
          return 1
        }

        override suspend fun getById(id: String): EmergencyEntity? = emergencyMap[id]

        override fun observeAll(): Flow<List<EmergencyEntity>> =
          emergencyFlow.map { m -> m.values.sortedByDescending { it.createdAtEpochMs } }

        override suspend fun updateMeshDeliveryState(id: String, meshDeliveryState: String, updatedAtEpochMs: Long): Int {
          val cur = emergencyMap[id] ?: return 0
          emergencyMap[id] = cur.copy(meshDeliveryState = meshDeliveryState, updatedAtEpochMs = updatedAtEpochMs)
          emergencyFlow.value = emergencyMap.toMap()
          return 1
        }
      }

    val outboxDao =
      object : MeshOutboxDao {
        override suspend fun insert(entity: MeshOutboxEntity) {
          if (throwOnOutboxInsert.get()) error("Simulated outbox write failure")
          outboxMap[entity.messageId] = entity
          outboxFlow.value = outboxMap.values.toList()
        }

        override suspend fun update(entity: MeshOutboxEntity): Int {
          if (entity.messageId !in outboxMap) return 0
          outboxMap[entity.messageId] = entity
          outboxFlow.value = outboxMap.values.toList()
          return 1
        }

        override suspend fun getById(messageId: String): MeshOutboxEntity? = outboxMap[messageId]

        override suspend fun getPendingReadyByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxEntity> =
          outboxMap.values
            .filter { (it.state == "PENDING" || it.state == "RELAYED") && it.nextAttemptAtEpochMs <= nowEpochMs }
            .sortedWith(compareBy<MeshOutboxEntity> { it.priority }.thenBy { it.createdAtEpochMs })
            .take(limit)

        override suspend fun getAllActive(): List<MeshOutboxEntity> =
          outboxMap.values.filter { it.state == "PENDING" || it.state == "RELAYED" }

        override fun observeActive(): Flow<List<MeshOutboxEntity>> = outboxFlow

        override suspend fun updateState(messageId: String, state: String): Int {
          val cur = outboxMap[messageId] ?: return 0
          outboxMap[messageId] = cur.copy(state = state)
          outboxFlow.value = outboxMap.values.toList()
          return 1
        }

        override suspend fun markConfirmedByMessageId(messageId: String, correlationRequestId: String): Int {
          val cur = outboxMap[messageId] ?: return 0
          if (cur.correlationRequestId != correlationRequestId || (cur.state != "PENDING" && cur.state != "RELAYED")) return 0
          outboxMap[messageId] = cur.copy(state = "CONFIRMED")
          outboxFlow.value = outboxMap.values.toList()
          return 1
        }

        override suspend fun countOtherActiveForRequest(correlationRequestId: String, excludeMessageId: String): Int =
          outboxMap.values.count {
            it.correlationRequestId == correlationRequestId &&
              it.messageId != excludeMessageId &&
              it.messageType in setOf(MessageType.SOS_ALERT.name, MessageType.EMERGENCY_REQUEST.name) &&
              (it.state == "PENDING" || it.state == "RELAYED")
          }

        override suspend fun updateRetrySchedule(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long): Int = 1

        override suspend fun updateCheckpoint(
          messageId: String,
          remainingTtlSeconds: Long,
          hopSignature: ByteArray,
          relayerDeviceId: String,
          relayerPublicKey: ByteArray,
          lastCheckpointElapsedMs: Long,
          lastCheckpointWallMs: Long,
        ): Int = 1

        override suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long): Int = 0
      }

    val seenDao =
      object : SeenMessageDao {
        override suspend fun insertIfAbsent(entity: SeenMessageEntity): Long {
          if (entity.messageId in seenMap) return -1L
          seenMap[entity.messageId] = entity
          return 1L
        }

        override suspend fun exists(messageId: String): Boolean = messageId in seenMap
        override suspend fun getAllMessageIds(): List<String> = seenMap.keys.toList()
        override suspend fun deleteExpired(nowEpochMs: Long): Int = 0
      }

    val ackDao =
      object : DeliveryAckDao {
        override suspend fun insertIgnore(entity: DeliveryAckEntity): Long {
          ackMap[entity.ackId] = entity
          return 1L
        }
        override suspend fun getForRequest(correlationRequestId: String) =
          ackMap.values.filter { it.correlationRequestId == correlationRequestId }
        override suspend fun exists(targetMessageId: String, ackType: String, ackByDeviceId: String) = false
      }

    val peerRelayDao =
      object : PeerRelayDao {
        override suspend fun insertIgnore(entity: PeerRelayEntity): Long =
          if (relaySet.add(entity.messageId to entity.peerDeviceId)) 1L else -1L
        override suspend fun exists(messageId: String, peerDeviceId: String): Boolean =
          relaySet.contains(messageId to peerDeviceId)
        override suspend fun getRelayedPeerIds(messageId: String): List<String> =
          relaySet.filter { it.first == messageId }.map { it.second }
      }

    val emergencyRepository =
      RoomEmergencyRepository(
        emergencyDao = emergencyDao,
        meshOutboxDao = outboxDao,
        seenMessageDao = seenDao,
        transactionRunner = txRunner,
        messageSigner = signer,
        elapsedRealtimeProvider = { wallMs },
        ioDispatcher = dispatcher,
      )

    val meshQueueRepository =
      RoomMeshQueueRepository(
        emergencyDao = emergencyDao,
        meshOutboxDao = outboxDao,
        seenMessageDao = seenDao,
        deliveryAckDao = ackDao,
        peerRelayDao = peerRelayDao,
        transactionRunner = txRunner,
        ioDispatcher = dispatcher,
      )

    val meshRouter =
      MeshRouter(
        queueRepository = meshQueueRepository,
        signer = signer,
        wallClockProvider = { wallMs },
        elapsedRealtimeProvider = { wallMs },
      )
  }

  @Test
  fun submitAndSchedule_createsSignedEnvelopeRoutesViaMeshRouterAndNotifiesTransports() = runTest(dispatcher) {
    val signer = SoftwareEcdsaMessageSigner()
    val fixture = InMemoryStackFixture(signer = signer)
    val advertised = AtomicReference<BleAdvertiseRequest?>(null)
    val urgentServiceCalls = AtomicInteger(0)
    val bleRefreshCalls = AtomicInteger(0)
    val wifiSyncCalls = AtomicInteger(0)

    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = fixture.emergencyRepository,
        meshQueueRepository = fixture.meshQueueRepository,
        onAdvertiseSummaryUpdated = { hasCrit, hasPending, bucket, digest ->
          advertised.set(
            BleAdvertiseRequest(
              hasCritical = hasCrit,
              hasPendingRelay = hasPending,
              inventoryDigest32 = digest,
              queueCountBucket = bucket,
            ),
          )
        },
        tryStartUrgentBleService = { urgentServiceCalls.incrementAndGet() },
        isBleRuntimeActive = { true },
        refreshBleRuntime = { bleRefreshCalls.incrementAndGet() },
        requestWifiDirectSync = { wifiSyncCalls.incrementAndGet() },
      )

    val req =
      EmergencyRequest(
        id = UuidV7Generator().nextId(),
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 4,
        locationNote = "North Tower Roof",
        details = "Trapped on roof, need evacuation",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
      )

    val res = coordinator.submitAndSchedule(req)
    assertTrue(res.isSuccess)
    val persisted = res.getOrThrow()
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, persisted.meshDeliveryState)
    assertEquals(1, fixture.emergencyMap.size)
    assertEquals(1, fixture.outboxMap.size)
    assertEquals(1, fixture.seenMap.size)

    // MeshRouter emits valid cryptographically signed envelope.
    val batch = fixture.meshRouter.getNextOutboundBatch(10)
    assertEquals(1, batch.size)
    val envelope = batch.single()
    assertEquals(MessageType.SOS_ALERT, envelope.originPacket.messageType)
    assertEquals(MessagePriority.CRITICAL, envelope.originPacket.priority)
    assertEquals(signer.deviceId, envelope.originPacket.originDeviceId)
    assertTrue(
      EnvelopeSecurityProcessor().verifyEnvelope(envelope) is EnvelopeVerificationResult.Valid,
    )

    // BLE & Wi-Fi Direct runtime signals triggered cleanly without claiming responder delivery.
    assertTrue(advertised.get()!!.hasCritical)
    assertTrue(advertised.get()!!.hasPendingRelay)
    assertEquals(1, advertised.get()!!.queueCountBucket)
    assertEquals(1, urgentServiceCalls.get())
    assertEquals(1, bleRefreshCalls.get())
    assertEquals(1, wifiSyncCalls.get())
  }

  @Test
  fun submitAndSchedule_succeedsOfflineWhenTransportUnavailableAndPreventsDuplicateRequestId() = runTest(dispatcher) {
    val fixture = InMemoryStackFixture()
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = fixture.emergencyRepository,
        meshQueueRepository = fixture.meshQueueRepository,
        onAdvertiseSummaryUpdated = { _, _, _, _ -> },
        tryStartUrgentBleService = { throw SecurityException("Missing BLUETOOTH_CONNECT") },
        isBleRuntimeActive = { false },
        refreshBleRuntime = { error("Should not run") },
        requestWifiDirectSync = { throw IllegalStateException("Wi-Fi disabled") },
      )

    val stableId = UuidV7Generator().nextId()
    val req =
      EmergencyRequest(
        id = stableId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Old Market",
        details = "Severe bleeding, completely offline",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
      )

    // Missing permissions / disabled radios must NOT fail offline SOS save/queue!
    val first = coordinator.submitAndSchedule(req)
    assertTrue(first.isSuccess)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, first.getOrThrow().meshDeliveryState)
    assertEquals(1, fixture.emergencyMap.size)
    assertEquals(1, fixture.outboxMap.size)

    // Submitting duplicate ID again MUST remain idempotent with zero duplicate outbox messages!
    val duplicate = coordinator.submitAndSchedule(req)
    assertTrue(duplicate.isSuccess)
    assertEquals(1, fixture.emergencyMap.size)
    assertEquals(1, fixture.outboxMap.size)
  }

  @Test
  fun signingFailure_preventsEmergencyOrOutboxPersistenceAndSkipsTransportWake() = runTest(dispatcher) {
    val failingSigner =
      object : MessageSigner {
        override val deviceId: String = "broken-device"
        override val publicKeyBytes: ByteArray = ByteArray(91)
        override fun sign(data: ByteArray): ByteArray {
          throw GeneralSecurityException("Android Keystore key unavailable")
        }
      }
    val fixture = InMemoryStackFixture(signer = failingSigner)
    val notified = AtomicInteger(0)
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = fixture.emergencyRepository,
        meshQueueRepository = fixture.meshQueueRepository,
        onAdvertiseSummaryUpdated = { _, _, _, _ -> notified.incrementAndGet() },
        tryStartUrgentBleService = { notified.incrementAndGet() },
        isBleRuntimeActive = { false },
        refreshBleRuntime = {},
        requestWifiDirectSync = {},
      )

    val req =
      EmergencyRequest(
        id = UuidV7Generator().nextId(),
        category = EmergencyCategory.HAZARD,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Power Substation",
        details = "Transformer fire",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
      )

    val res = coordinator.submitAndSchedule(req)
    assertTrue(res.isFailure)
    assertEquals(0, fixture.emergencyMap.size)
    assertEquals(0, fixture.outboxMap.size)
    assertEquals(0, fixture.seenMap.size)
    assertEquals(0, notified.get())
  }

  @Test
  fun outboxFailureRollbackThenRetry_recoversWithoutDuplicates() = runTest(dispatcher) {
    val failOutbox = AtomicBoolean(true)
    val fixture = InMemoryStackFixture(throwOnOutboxInsert = failOutbox)
    val syncCalls = AtomicInteger(0)
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = fixture.emergencyRepository,
        meshQueueRepository = fixture.meshQueueRepository,
        onAdvertiseSummaryUpdated = { _, _, _, _ -> },
        tryStartUrgentBleService = {},
        isBleRuntimeActive = { false },
        refreshBleRuntime = {},
        requestWifiDirectSync = { syncCalls.incrementAndGet() },
      )

    val req =
      EmergencyRequest(
        id = UuidV7Generator().nextId(),
        category = EmergencyCategory.SUPPLIES,
        severity = EmergencySeverity.HIGH,
        affectedPeople = 10,
        locationNote = "School Yard",
        details = "Potable water exhausted",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
      )

    val failed = coordinator.submitAndSchedule(req)
    assertTrue(failed.isFailure)
    assertNull(fixture.emergencyRepository.getRequestById(req.id))
    assertEquals(0, fixture.outboxMap.size)
    assertEquals(0, syncCalls.get())

    failOutbox.set(false)
    val retried = coordinator.submitAndSchedule(req)
    assertTrue(retried.isSuccess)
    assertEquals(1, fixture.emergencyMap.size)
    assertEquals(1, fixture.outboxMap.size)
    assertEquals(1, syncCalls.get())
  }

  @Test
  fun wifiDirectStartsAndSyncsIndependentlyWhenBlePermissionDenied() = runTest(StandardTestDispatcher()) {
    val signer = SoftwareEcdsaMessageSigner()
    val fixture = InMemoryStackFixture(signer = signer)
    val discoverCalls = AtomicInteger(0)
    val fakeWifiHandle =
      object : WifiDirectHandle {
        override fun discoverPeers(generation: Long): Boolean {
          discoverCalls.incrementAndGet()
          return true
        }
        override fun stopPeerDiscovery(generation: Long) = Unit
        override fun requestPeers(generation: Long) = Unit
        override fun connect(generation: Long, peerAddress: String, groupOwnerIntent: Int): Boolean = true
        override fun cancelConnect(generation: Long) = Unit
        override fun requestConnectionInfo(generation: Long) = Unit
        override fun removeGroup(generation: Long) = Unit
        override fun close() = Unit
      }
    val wifiReadyState =
      WifiDirectSystemState(
        permissionStatus =
          WifiDirectPermissionPolicy.evaluate(
            sdkInt = 34,
            isWifiEnabled = true,
            isLocationEnabled = true,
            isPermissionGranted = { it == Manifest.permission.NEARBY_WIFI_DEVICES },
          ),
        capabilityStatus =
          WifiDirectCapabilityPolicy.evaluate(
            WifiDirectHardwareSnapshot(
              hasWifiDirectFeature = true,
              hasWifiP2pManager = true,
              isWifiEnabled = true,
              isP2pEnabledInSystem = true,
            ),
          ),
      )
    val wifiObserver =
      WifiDirectSystemStateObserver(
        stateSource =
          object : WifiDirectSystemStateSource {
            override fun readSystemState(p2pEnabledHint: Boolean?): WifiDirectSystemState = wifiReadyState
          },
      )
    val wifiManager =
      WifiDirectManager(
        identitySigner = signer,
        meshRouter = fixture.meshRouter,
        isMessageAlreadyKnown = { id -> fixture.meshQueueRepository.isDuplicateMessage(id) },
        systemStateObserver = wifiObserver,
        backend =
          object : WifiDirectBackend {
            override fun openChannel(generation: Long, callbacks: WifiDirectBackendCallbacks): WifiDirectHandle =
              fakeWifiHandle
          },
        coroutineScope = this,
        autoConnectDiscoveredPeers = true,
        autoConnectPollIntervalMs = 60_000L,
        ioDispatcher = StandardTestDispatcher(testScheduler),
      )

    // BLE permissions are completely denied on API 34 -> BLE FGS launch MUST NOT proceed.
    val deniedBlePerms =
      BlePermissionPolicy.evaluate(
        sdkInt = 34,
        isBluetoothEnabled = true,
        isLocationEnabled = true,
        isPermissionGranted = { false },
      )
    val bleLaunchAttempts = AtomicInteger(0)
    val coordinator =
      SosSubmissionCoordinator(
        emergencyRepository = fixture.emergencyRepository,
        meshQueueRepository = fixture.meshQueueRepository,
        tryStartUrgentBleService = {
          val eligibility = BleForegroundServicePolicy.evaluateLaunch(deniedBlePerms, isAppInForeground = true)
          if (eligibility is BleForegroundServiceEligibility.Eligible) {
            bleLaunchAttempts.incrementAndGet()
          }
        },
        requestWifiDirectSync = { isCritical ->
          wifiManager.requestSyncNow()
          if (isCritical && wifiManager.state.value.lifecycleState == WifiDirectLifecycleState.STOPPED) {
            wifiManager.start(startDiscoveryIfReady = true)
          }
        },
      )

    val sos =
      EmergencyRequest(
        id = UuidV7Generator().nextId(),
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 3,
        locationNote = "Station Platform",
        details = "BLE denied, Wi-Fi Direct available",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
      )

    val result = coordinator.submitAndSchedule(sos)
    testScheduler.runCurrent()

    assertTrue(result.isSuccess)
    assertEquals(0, bleLaunchAttempts.get())
    assertEquals(1, discoverCalls.get())
    assertEquals(WifiDirectLifecycleState.DISCOVERING, wifiManager.state.value.lifecycleState)

    wifiManager.shutdown()
    testScheduler.runCurrent()
  }

  @Test
  fun submitAndSchedule_rethrowsCancellationBeforeCommitAndSurvivesCallerCancelAfterCommit() = runTest {
    // 1. CancellationException inside repository save must NOT be swallowed.
    val preCommitCancelRepo =
      object : com.meshrescue.app.domain.repository.EmergencyRepository {
        override fun observeAllRequests(): Flow<List<EmergencyRequest>> = MutableStateFlow(emptyList())
        override suspend fun getRequestById(id: String): EmergencyRequest? = null
        override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
          throw CancellationException("Caller cancelled during save")
        }
        override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> = Result.success(Unit)
        override suspend fun deleteRequest(id: String): Result<Unit> = Result.success(Unit)
      }
    val preCommitCoordinator = SosSubmissionCoordinator(emergencyRepository = preCommitCancelRepo)
    var caughtCancellation = false
    try {
      preCommitCoordinator.submitAndSchedule(
        EmergencyRequest(
          id = UuidV7Generator().nextId(),
          category = EmergencyCategory.MEDICAL,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 1,
          locationNote = "Ward A",
          details = "Cancel test",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = 1_000L,
          updatedAtEpochMs = 1_000L,
        ),
      )
    } catch (_: CancellationException) {
      caughtCancellation = true
    }
    assertTrue("CancellationException must propagate cleanly", caughtCancellation)

    // 2. Once Room commits, cancelling the Activity/ViewModel caller scope must NOT abort
    // application-scoped transport scheduling.
    val fixture = InMemoryStackFixture()
    val appScope = TestScope(StandardTestDispatcher(testScheduler))
    val scheduledOnAppScope = AtomicInteger(0)
    val gate = CompletableDeferred<Unit>()
    val postCommitCoordinator =
      SosSubmissionCoordinator(
        emergencyRepository = fixture.emergencyRepository,
        meshQueueRepository = fixture.meshQueueRepository,
        schedulingScope = appScope,
        requestWifiDirectSync = { scheduledOnAppScope.incrementAndGet() },
      )

    val callerJob =
      launch {
        postCommitCoordinator.submitAndSchedule(
          EmergencyRequest(
            id = UuidV7Generator().nextId(),
            category = EmergencyCategory.HAZARD,
            severity = EmergencySeverity.CRITICAL,
            affectedPeople = 2,
            locationNote = "Building C",
            details = "Fire alarm",
            status = EmergencyStatus.SAVED_LOCALLY,
            createdAtEpochMs = 2_000L,
            updatedAtEpochMs = 2_000L,
          ),
        )
        gate.complete(Unit)
      }
    gate.await()
    callerJob.cancel()
    appScope.advanceUntilIdle()

    assertEquals(1, fixture.emergencyMap.size)
    assertEquals(1, fixture.outboxMap.size)
    assertEquals(1, scheduledOnAppScope.get())
  }

  @Test
  fun meshRouterReceive_preservesExactOriginMessageIdAndOriginDeviceIdDistinctFromRequestId() = runTest(dispatcher) {
    val originSigner = SoftwareEcdsaMessageSigner()
    val originFixture = InMemoryStackFixture(signer = originSigner)
    val receiverFixture = InMemoryStackFixture(signer = SoftwareEcdsaMessageSigner())

    val requestId = UuidV7Generator().nextId()
    val req =
      EmergencyRequest(
        id = requestId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 5,
        locationNote = "Bridge Pier 3",
        details = "Structural collapse",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
      )
    assertTrue(originFixture.emergencyRepository.saveRequest(req).isSuccess)
    val originStored = originFixture.emergencyRepository.getRequestById(requestId)!!
    val envelope = originFixture.meshRouter.getNextOutboundBatch(1).single()

    // Origin request ID differs from envelope origin.messageId.
    assertEquals(requestId, originStored.id)
    assertEquals(envelope.originPacket.messageId, originStored.originMessageId)
    assertEquals(originSigner.deviceId, originStored.originDeviceId)

    // Receiving peer captures the exact original origin.messageId without generating a replacement ID.
    val outcome = receiverFixture.meshRouter.processIncomingEnvelope(envelope)
    assertTrue(outcome is IncomingMessageOutcome.Accepted)
    val receivedStored = receiverFixture.emergencyRepository.getRequestById(requestId)!!
    assertEquals(requestId, receivedStored.id)
    assertEquals(envelope.originPacket.messageId, receivedStored.originMessageId)
    assertEquals(originSigner.deviceId, receivedStored.originDeviceId)
  }
}
