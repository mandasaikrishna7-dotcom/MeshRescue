package com.meshrescue.app.communication

import android.bluetooth.BluetoothGatt
import com.meshrescue.app.communication.bluetooth.BleAdPowerTier
import com.meshrescue.app.communication.bluetooth.BleAdapterState
import com.meshrescue.app.communication.bluetooth.BleAdvertiserBackend
import com.meshrescue.app.communication.bluetooth.BleAdvertiserCallbacks
import com.meshrescue.app.communication.bluetooth.BleAdvertiserHandle
import com.meshrescue.app.communication.bluetooth.BleAdvertiserManager
import com.meshrescue.app.communication.bluetooth.BleBatteryState
import com.meshrescue.app.communication.bluetooth.BleBatteryStateProvider
import com.meshrescue.app.communication.bluetooth.BleCapabilityPolicy
import com.meshrescue.app.communication.bluetooth.BleCharacteristicRole
import com.meshrescue.app.communication.bluetooth.BleConnectionManager
import com.meshrescue.app.communication.bluetooth.BleConnectionManagerLifecycleState
import com.meshrescue.app.communication.bluetooth.BleConnectionManagerState
import com.meshrescue.app.communication.bluetooth.BleGattClient
import com.meshrescue.app.communication.bluetooth.BleGattClientBackend
import com.meshrescue.app.communication.bluetooth.BleGattClientBackendCallbacks
import com.meshrescue.app.communication.bluetooth.BleGattClientHandle
import com.meshrescue.app.communication.bluetooth.BleGattServer
import com.meshrescue.app.communication.bluetooth.BleGattServerBackend
import com.meshrescue.app.communication.bluetooth.BleGattServerBackendCallbacks
import com.meshrescue.app.communication.bluetooth.BleGattServerHandle
import com.meshrescue.app.communication.bluetooth.BleHardwareSnapshot
import com.meshrescue.app.communication.bluetooth.BleInventorySyncAdapter
import com.meshrescue.app.communication.bluetooth.BlePermissionPolicy
import com.meshrescue.app.communication.bluetooth.BlePowerPolicy
import com.meshrescue.app.communication.bluetooth.BleProtocolConstants
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleRuntimeDesiredMode
import com.meshrescue.app.communication.bluetooth.BleRuntimeState
import com.meshrescue.app.communication.bluetooth.BleScanMode
import com.meshrescue.app.communication.bluetooth.BleScanRateLimiter
import com.meshrescue.app.communication.bluetooth.BleScannerBackend
import com.meshrescue.app.communication.bluetooth.BleScannerCallbacks
import com.meshrescue.app.communication.bluetooth.BleScannerHandle
import com.meshrescue.app.communication.bluetooth.BleScannerManager
import com.meshrescue.app.communication.bluetooth.BleSystemState
import com.meshrescue.app.communication.bluetooth.BleSystemStateObserver
import com.meshrescue.app.communication.bluetooth.BleSystemStateSource
import com.meshrescue.app.communication.bluetooth.GattServerSupportState
import com.meshrescue.app.communication.bluetooth.MutableBleGattServerListener
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.MeshOutboxRecord
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageType
import com.meshrescue.app.communication.messaging.OutboxState
import com.meshrescue.app.communication.messaging.SeenMessageRecord
import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.communication.wifi.WifiDirectCapabilityPolicy
import com.meshrescue.app.communication.wifi.WifiDirectGroupRole
import com.meshrescue.app.communication.wifi.WifiDirectHardwareSnapshot
import com.meshrescue.app.communication.wifi.WifiDirectLifecycleState
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.communication.wifi.WifiDirectManagerState
import com.meshrescue.app.communication.wifi.WifiDirectPermissionPolicy
import com.meshrescue.app.communication.wifi.WifiDirectStopReason
import com.meshrescue.app.communication.wifi.WifiDirectSystemState
import com.meshrescue.app.communication.wifi.WifiDirectSystemStateObserver
import com.meshrescue.app.communication.wifi.WifiDirectSystemStateSource
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.AckConfirmationScope
import com.meshrescue.app.domain.repository.MeshQueueRepository
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MeshDiagnosticsAndMultiDeviceTest {

  private class InMemoryQueue : MeshQueueRepository {
    val outbox = Collections.synchronizedMap(LinkedHashMap<String, MeshOutboxRecord>())
    val seen = Collections.synchronizedMap(LinkedHashMap<String, SeenMessageRecord>())
    private val outboxFlow = MutableStateFlow<List<MeshOutboxRecord>>(emptyList())

    override suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit> {
      outbox[record.messageId] = record
      outboxFlow.value = outbox.values.toList()
      return Result.success(Unit)
    }

    override suspend fun getMessagesByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxRecord> =
      outbox.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }.take(limit)

    override suspend fun getAllActiveMessages(): List<MeshOutboxRecord> =
      outbox.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }

    override fun observeActiveMessages(): Flow<List<MeshOutboxRecord>> = outboxFlow
    override suspend fun isDuplicateMessage(messageId: String): Boolean = seen.containsKey(messageId)
    override suspend fun recordSeenMessage(record: SeenMessageRecord): Boolean = true
    override suspend fun recordReceivedEmergencyMessage(request: EmergencyRequest, seenRecord: SeenMessageRecord, forwardRecord: MeshOutboxRecord?) = Result.success(true)
    override suspend fun recordAcknowledgement(ackId: String, ack: DeliveryAckPayload, ackByDeviceId: String, localDeviceId: String, seenRecord: SeenMessageRecord, forwardAckRecord: MeshOutboxRecord?, updatedLocalDeliveryState: MeshDeliveryState?, confirmScope: AckConfirmationScope) = Result.success(AckPersistenceOutcome(true, true))
    override suspend fun getAcknowledgementsForRequest(correlationRequestId: String): List<DeliveryAckRecord> = emptyList()
    override suspend fun markMessageExpired(messageId: String, correlationRequestId: String?, markEmergencyExpired: Boolean, nowEpochMs: Long) = Result.success(Unit)
    override suspend fun markMessageRelayedToPeer(messageId: String, peerDeviceId: String, correlationRequestId: String, updateEmergencyToRelayed: Boolean, nowEpochMs: Long) = Result.success(Unit)
    override suspend fun hasRelayedToPeer(messageId: String, peerDeviceId: String) = false
    override suspend fun scheduleRetry(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long) = Result.success(Unit)
    override suspend fun updateTtlCheckpoint(messageId: String, remainingTtlSeconds: Long, hopSignature: ByteArray, relayerDeviceId: String, relayerPublicKey: ByteArray, checkpointElapsedMs: Long, checkpointWallMs: Long) = Result.success(Unit)
    override suspend fun purgeExpired(nowEpochMs: Long, outboxRetentionCutoffEpochMs: Long) = Result.success(0)
  }

  private fun sampleBleSystemState(enabled: Boolean = true): BleSystemState =
    BleSystemState(
      adapterState = if (enabled) BleAdapterState.ON else BleAdapterState.OFF,
      permissionStatus = BlePermissionPolicy.evaluate(34, enabled, true) { true },
      capabilityStatus = BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(true, true, enabled, enabled, enabled, true, GattServerSupportState.SUPPORTED),
      ),
    )

  private fun sampleRecord(
    signer: SoftwareEcdsaMessageSigner,
    state: OutboxState,
    secretText: String,
    secretLocation: String,
  ): MeshOutboxRecord {
    val gen = UuidV7Generator()
    val req =
      EmergencyRequest(
        id = gen.nextId(),
        category = EmergencyCategory.HAZARD,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 9,
        locationNote = secretLocation,
        details = secretText,
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_500_000_000L,
        updatedAtEpochMs = 1_735_500_000_000L,
        originDeviceId = signer.deviceId,
        meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
      )
    val env =
      EnvelopeSecurityProcessor().createSignedEnvelope(
        messageId = gen.nextId(),
        correlationRequestId = req.id,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = 1_735_500_000_000L,
        initialTtlSeconds = 3_600L,
        maxHops = 5,
        sequenceNumber = 1L,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
        signer = signer,
      )
    return MeshRouter.envelopeToOutboxRecord(env, 1_735_500_000_000L, 1_735_500_000_000L, state)
  }

  @Test
  fun diagnosticsSnapshotBuilder_reportsAllTransportStatesCountsAndNeverLeaksSecrets() {
    val signer = SoftwareEcdsaMessageSigner()
    val sensitiveText = "SENSITIVE_SOS_MEDICAL_DETAILS_DO_NOT_LEAK"
    val sensitiveGps = "PRIVATE_LAT_LON_99.1234"
    val records =
      listOf(
        sampleRecord(signer, OutboxState.PENDING, sensitiveText, sensitiveGps),
        sampleRecord(signer, OutboxState.PENDING, sensitiveText, sensitiveGps),
        sampleRecord(signer, OutboxState.RELAYED, sensitiveText, sensitiveGps),
      )

    val bleSys = sampleBleSystemState(enabled = true)
    val bleRuntimeActive =
      BleRuntimeState(
        desiredMode = BleRuntimeDesiredMode.ACTIVE_RELAY,
        isServiceActive = true,
        isRuntimeStarted = true,
        isPausedBluetoothOff = false,
        isCentralOnlyDegraded = false,
        powerDecision = null,
        systemState = bleSys,
        advertiserState = com.meshrescue.app.communication.bluetooth.BleAdvertiserState.Stopped,
        scannerState = com.meshrescue.app.communication.bluetooth.BleScannerState.Stopped,
        discoveredPeerCount = 1,
        notificationVisibility = com.meshrescue.app.communication.bluetooth.BleFgsNotificationVisibility.VISIBLE,
      )
    val bleConnActive =
      BleConnectionManagerState(
        lifecycleState = BleConnectionManagerLifecycleState.ACTIVE,
        desiredMode = BleRuntimeDesiredMode.ACTIVE_RELAY,
        isServerRunning = true,
        activeOutgoingCount = 1,
        totalAuthFailures = 1,
        totalConnectionFailures = 2,
      )
    val wifiActive =
      WifiDirectManagerState(
        lifecycleState = WifiDirectLifecycleState.TRANSFERRING,
        groupRole = WifiDirectGroupRole.GROUP_OWNER,
        activeSocketCount = 1,
        systemState = WifiDirectSystemState(
          WifiDirectPermissionPolicy.evaluate(34, true, true) { true },
          WifiDirectCapabilityPolicy.evaluate(WifiDirectHardwareSnapshot(true, true, true, true)),
        ),
        totalFailedAttempts = 1,
        lastStopReason = WifiDirectStopReason.CONNECT_TIMEOUT,
        lastErrorMessage = sensitiveText, // Must NEVER leak into diagnostics!
      )

    val bothSnap = MeshDiagnosticsSnapshotBuilder.build(bleRuntimeActive, bleConnActive, wifiActive, records)
    assertTrue(bothSnap.bluetoothAvailable)
    assertTrue(bothSnap.bluetoothEnabled)
    assertTrue(bothSnap.wifiDirectAvailable)
    assertTrue(bothSnap.wifiDirectReady)
    assertEquals(ActiveMeshTransport.BLE_AND_WIFI_DIRECT, bothSnap.activeTransport)
    assertEquals(2, bothSnap.pendingMessageCount)
    assertEquals(1, bothSnap.relayedMessageCount)
    assertEquals(4, bothSnap.failedTransferAttempts)
    assertTrue(bothSnap.lastFailureSummary!!.contains("WIFI_DIRECT:CONNECT_TIMEOUT"))

    val redactedString = bothSnap.toString()
    assertFalse(redactedString.contains(sensitiveText))
    assertFalse(redactedString.contains(sensitiveGps))
    assertFalse(redactedString.contains(signer.deviceId))

    val wifiOnlySnap =
      MeshDiagnosticsSnapshotBuilder.build(
        bleRuntimeActive.copy(isRuntimeStarted = false),
        BleConnectionManagerState(lifecycleState = BleConnectionManagerLifecycleState.STOPPED),
        wifiActive.copy(totalFailedAttempts = 0, lastStopReason = null),
        emptyList(),
      )
    assertEquals(ActiveMeshTransport.WIFI_DIRECT_ONLY, wifiOnlySnap.activeTransport)
    assertNull(wifiOnlySnap.lastFailureSummary)

    val noneSnap =
      MeshDiagnosticsSnapshotBuilder.build(
        bleRuntimeActive.copy(isRuntimeStarted = false, systemState = sampleBleSystemState(enabled = false)),
        BleConnectionManagerState(lifecycleState = BleConnectionManagerLifecycleState.STOPPED),
        WifiDirectManagerState(lifecycleState = WifiDirectLifecycleState.STOPPED),
        emptyList(),
      )
    assertEquals(ActiveMeshTransport.NONE, noneSnap.activeTransport)
    assertFalse(noneSnap.bluetoothEnabled)
  }

  @Test
  fun diagnosticsMonitor_observesLiveBleAndWifiDirectIndependence() =
    runBlocking {
      val clock = 1_735_500_000_000L
      val signer = SoftwareEcdsaMessageSigner()
      val repo = InMemoryQueue()
      val router = MeshRouter(repo, signer, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

      val bleSys = sampleBleSystemState(enabled = true)
      val bleObserver = BleSystemStateObserver(object : BleSystemStateSource {
        override fun readSystemState(advertiseStartFailureCode: Int?) = bleSys
      })
      val discovery = PeerDiscoveryManager()
      val advertiser = BleAdvertiserManager({ bleObserver.state.value }, object : BleAdvertiserBackend {
        override fun startAdvertising(generation: Long, powerTier: BleAdPowerTier, serviceData: ByteArray, callbacks: BleAdvertiserCallbacks): BleAdvertiserHandle {
          callbacks.onStartSuccess(generation)
          return object : BleAdvertiserHandle { override fun stop() {} }
        }
      })
      val scanner = BleScannerManager({ bleObserver.state.value }, object : BleScannerBackend {
        override fun startScan(generation: Long, scanMode: BleScanMode, callbacks: BleScannerCallbacks): BleScannerHandle {
          return object : BleScannerHandle { override fun stop() {} }
        }
      }, BleScanRateLimiter(), discovery)

      val bridge = MutableBleGattServerListener()
      val gattServer = BleGattServer({ bleObserver.state.value }, object : BleGattServerBackend {
        override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle = object : BleGattServerHandle {
          override fun addPrimaryMeshRescueService() = true.also {
            callbacks.onServiceAdded(this, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID)
          }
          override fun sendResponse(deviceToken: Any, requestId: Int, status: Int, offset: Int, value: ByteArray?) = true
          override fun notifyCharacteristicChanged(deviceToken: Any, role: BleCharacteristicRole, confirm: Boolean, value: ByteArray) = true
          override fun cancelConnection(deviceToken: Any) {}
          override fun clearServicesAndClose() {}
        }
      }, bridge)
      val gattClient = BleGattClient({ bleObserver.state.value }, discovery, object : BleGattClientBackend {
        override fun connect(peerAddress: String, callbacks: BleGattClientBackendCallbacks): BleGattClientHandle? = null
      })
      val bleConnMgr = BleConnectionManager(
        identitySigner = signer,
        syncAdapter = BleInventorySyncAdapter(router, signer.deviceId, { repo.isDuplicateMessage(it) }),
        systemStateProvider = { bleObserver.state.value },
        peerDiscoveryManager = discovery,
        gattClient = gattClient,
        gattServer = gattServer,
        coroutineScope = scope,
      ).also { bridge.setDelegate(it.serverListener) }

      val bleRuntime = BleRuntimeController(
        systemStateObserver = bleObserver,
        advertiserManager = advertiser,
        scannerManager = scanner,
        peerDiscoveryManager = discovery,
        powerPolicy = BlePowerPolicy(),
        batteryStateProvider = object : BleBatteryStateProvider {
          override fun readBatteryState() = BleBatteryState(85, false, false)
        },
        coroutineScope = scope,
        connectionManager = bleConnMgr,
      )

      val wifiObs = WifiDirectSystemStateObserver(object : WifiDirectSystemStateSource {
        override fun readSystemState(p2pEnabledHint: Boolean?) = WifiDirectSystemState(
          WifiDirectPermissionPolicy.evaluate(34, true, true) { true },
          WifiDirectCapabilityPolicy.evaluate(WifiDirectHardwareSnapshot(true, true, true, true)),
        )
      })
      val wifiMgr = WifiDirectManager(
        identitySigner = signer,
        meshRouter = router,
        isMessageAlreadyKnown = { repo.isDuplicateMessage(it) },
        systemStateObserver = wifiObs,
        backend = object : com.meshrescue.app.communication.wifi.WifiDirectBackend {
          override fun openChannel(generation: Long, callbacks: com.meshrescue.app.communication.wifi.WifiDirectBackendCallbacks) = null
        },
        coroutineScope = scope,
      )

      val monitor = MeshDiagnosticsMonitor(bleRuntime, bleConnMgr, wifiMgr, repo)
      try {
        repo.enqueueMessage(sampleRecord(signer, OutboxState.PENDING, "secret", "gps"))
        assertTrue(bleRuntime.start(BleRuntimeDesiredMode.SOS_URGENT_BURST))

        val s1 = kotlinx.coroutines.withTimeout(3_000L) {
          monitor.observe().first { it.activeTransport == ActiveMeshTransport.BLE_ONLY }
        }
        assertEquals(ActiveMeshTransport.BLE_ONLY, s1.activeTransport)
        assertEquals(1, s1.pendingMessageCount)

        wifiMgr.shutdown()
        assertEquals(WifiDirectLifecycleState.SHUT_DOWN, wifiMgr.state.value.lifecycleState)
        assertTrue(bleRuntime.state.value.isRuntimeStarted)
      } finally {
        bleRuntime.shutdown()
        wifiMgr.shutdown()
        scope.cancel()
      }
    }
}
