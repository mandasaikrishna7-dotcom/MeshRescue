package com.meshrescue.app.communication

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.meshrescue.app.communication.bluetooth.BleAdPowerTier
import com.meshrescue.app.communication.bluetooth.BleAdapterState
import com.meshrescue.app.communication.bluetooth.BleAdvertiseRequest
import com.meshrescue.app.communication.bluetooth.BleAdvertisementPayload
import com.meshrescue.app.communication.bluetooth.BleAdvertiserCallbacks
import com.meshrescue.app.communication.bluetooth.BleAdvertiserHandle
import com.meshrescue.app.communication.bluetooth.BleAdvertiserManager
import com.meshrescue.app.communication.bluetooth.BleAdvertiserBackend
import com.meshrescue.app.communication.bluetooth.BleBatteryState
import com.meshrescue.app.communication.bluetooth.BleBatteryStateProvider
import com.meshrescue.app.communication.bluetooth.BleCapabilityPolicy
import com.meshrescue.app.communication.bluetooth.BleCharacteristicRole
import com.meshrescue.app.communication.bluetooth.BleConnectionManager
import com.meshrescue.app.communication.bluetooth.BleDutyCycleConfig
import com.meshrescue.app.communication.bluetooth.BleGattClient
import com.meshrescue.app.communication.bluetooth.BleGattClientBackend
import com.meshrescue.app.communication.bluetooth.BleGattClientBackendCallbacks
import com.meshrescue.app.communication.bluetooth.BleGattClientHandle
import com.meshrescue.app.communication.bluetooth.BleGattInboundSink
import com.meshrescue.app.communication.bluetooth.BleGattLinkTransport
import com.meshrescue.app.communication.bluetooth.BleGattServer
import com.meshrescue.app.communication.bluetooth.BleGattServerBackend
import com.meshrescue.app.communication.bluetooth.BleGattServerBackendCallbacks
import com.meshrescue.app.communication.bluetooth.BleGattServerHandle
import com.meshrescue.app.communication.bluetooth.BleGattSession
import com.meshrescue.app.communication.bluetooth.BleHardwareSnapshot
import com.meshrescue.app.communication.bluetooth.BleInventorySyncAdapter
import com.meshrescue.app.communication.bluetooth.BlePermissionPolicy
import com.meshrescue.app.communication.bluetooth.BlePowerPolicy
import com.meshrescue.app.communication.bluetooth.BleProtocolConstants
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleRuntimeDesiredMode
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
import com.meshrescue.app.communication.messaging.AckType
import com.meshrescue.app.communication.messaging.BundledAgencyTrustVerifier
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.IncomingMessageOutcome
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.communication.wifi.JavaNetWifiDirectSocketFactory
import com.meshrescue.app.communication.wifi.WifiDirectCapabilityPolicy
import com.meshrescue.app.communication.wifi.WifiDirectHardwareSnapshot
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.communication.wifi.WifiDirectPermissionPolicy
import com.meshrescue.app.communication.wifi.WifiDirectSyncExchange
import com.meshrescue.app.communication.wifi.WifiDirectSystemState
import com.meshrescue.app.communication.wifi.WifiDirectSystemStateObserver
import com.meshrescue.app.communication.wifi.WifiDirectSystemStateSource
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import com.meshrescue.app.data.local.database.RoomTransactionRunner
import com.meshrescue.app.data.repository.RoomEmergencyRepository
import com.meshrescue.app.data.repository.RoomMeshQueueRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.MeshDeliveryState
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MultiDeviceMeshDeliveryReliabilityAndroidTest {

  private lateinit var dbA: MeshRescueDatabase
  private lateinit var dbB: MeshRescueDatabase

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    dbA = Room.inMemoryDatabaseBuilder(context, MeshRescueDatabase::class.java).allowMainThreadQueries().build()
    dbB = Room.inMemoryDatabaseBuilder(context, MeshRescueDatabase::class.java).allowMainThreadQueries().build()
  }

  @After
  fun tearDown() {
    dbA.close()
    dbB.close()
  }

  @Test
  fun roomPersistenceSyncAckAndDuplicateProtection_workEndToEndAcrossTwoDevices() =
    runBlocking {
      val clock = 1_735_500_000_000L
      val signerA = SoftwareEcdsaMessageSigner()
      val signerB = SoftwareEcdsaMessageSigner()

      val queueA = RoomMeshQueueRepository(dbA.emergencyDao(), dbA.meshOutboxDao(), dbA.seenMessageDao(), dbA.deliveryAckDao(), dbA.peerRelayDao(), RoomTransactionRunner(dbA))
      val queueB = RoomMeshQueueRepository(dbB.emergencyDao(), dbB.meshOutboxDao(), dbB.seenMessageDao(), dbB.deliveryAckDao(), dbB.peerRelayDao(), RoomTransactionRunner(dbB))

      val emergencyRepoA =
        RoomEmergencyRepository(
          emergencyDao = dbA.emergencyDao(),
          meshOutboxDao = dbA.meshOutboxDao(),
          seenMessageDao = dbA.seenMessageDao(),
          transactionRunner = RoomTransactionRunner(dbA),
          messageSigner = signerA,
          elapsedRealtimeProvider = { clock },
        )

      val routerA = MeshRouter(queueA, signerA, EnvelopeSecurityProcessor(), BundledAgencyTrustVerifier(), UuidV7Generator(), { clock }, { clock })
      val routerB = MeshRouter(queueB, signerB, EnvelopeSecurityProcessor(), BundledAgencyTrustVerifier(), UuidV7Generator(), { clock }, { clock })

      val createdReq =
        EmergencyRequest(
          id = UuidV7Generator().nextId(),
          category = EmergencyCategory.RESCUE,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 3,
          locationNote = "SecretBridge-Coordinates-1234",
          details = "SensitiveEmergencyPayload-NeedsRescue",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = clock,
          updatedAtEpochMs = clock,
        )
      assertTrue(emergencyRepoA.saveRequest(createdReq).isSuccess)
      assertEquals(1, queueA.getAllActiveMessages().size)

      val factory = JavaNetWifiDirectSocketFactory()
      val serverSocket = factory.openServerSocket(0, 1, InetAddress.getLoopbackAddress())
      try {
        val port = serverSocket.localPort
        val exchangeA = WifiDirectSyncExchange(signerA, routerA, { queueA.isDuplicateMessage(it) })
        val exchangeB = WifiDirectSyncExchange(signerB, routerB, { queueB.isDuplicateMessage(it) })

        val srv = async(Dispatchers.IO) {
          serverSocket.accept(5_000).use { sock -> exchangeB.runSession(sock, isClientRole = false, sessionPort = port) }
        }
        val cli = async(Dispatchers.IO) {
          factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
            exchangeA.runSession(sock, isClientRole = true, sessionPort = port)
          }
        }
        val (outA, outB) = listOf(cli, srv).awaitAll()
        assertEquals(1, outA.sentMessagesCount)
        assertEquals(1, outB.receivedMessagesCount)

        // Room DB on Device B now contains both emergency request and forwarding outbox record.
        val storedOnB = dbB.emergencyDao().getById(createdReq.id)
        assertNotNull(storedOnB)
        assertEquals(createdReq.details, storedOnB!!.details)
        assertEquals(1, queueB.getAllActiveMessages().size)

        // Device A's request advanced strictly to RELAYED_TO_PEER via transport ACK.
        assertEquals(MeshDeliveryState.RELAYED_TO_PEER.name, dbA.emergencyDao().getById(createdReq.id)!!.meshDeliveryState)

        // Duplicate transfer attempt into Device B via MeshRouter is rejected without duplication.
        val dupOutcome = routerB.processIncomingEnvelope(routerA.getNextOutboundBatch(10).ifEmpty {
          routerB.getNextOutboundBatch(10)
        }.first())
        assertTrue(dupOutcome is IncomingMessageOutcome.RejectedDuplicate)
        assertEquals(1, dbB.emergencyDao().observeAll().first().size)
      } finally {
        serverSocket.close()
      }
    }

  @Test
  fun bleAndWifiDirectIndependenceAndDiagnostics_redactSensitiveDataAndKeepWorkingWhenOtherStops() =
    runBlocking {
      val clock = 1_735_500_000_000L
      val signerA = SoftwareEcdsaMessageSigner()
      val queueA = RoomMeshQueueRepository(dbA.emergencyDao(), dbA.meshOutboxDao(), dbA.seenMessageDao(), dbA.deliveryAckDao(), dbA.peerRelayDao(), RoomTransactionRunner(dbA))
      val emergencyRepoA =
        RoomEmergencyRepository(
          emergencyDao = dbA.emergencyDao(),
          meshOutboxDao = dbA.meshOutboxDao(),
          seenMessageDao = dbA.seenMessageDao(),
          transactionRunner = RoomTransactionRunner(dbA),
          messageSigner = signerA,
          elapsedRealtimeProvider = { clock },
        )
      val routerA = MeshRouter(queueA, signerA, EnvelopeSecurityProcessor(), BundledAgencyTrustVerifier(), UuidV7Generator(), { clock }, { clock })

      val sensitiveDetails = "SECRET-SOS-PAYLOAD-TEXT"
      val sensitiveLocation = "PRIVATE-GPS-37.7749"
      assertTrue(
        emergencyRepoA.saveRequest(
          EmergencyRequest(
            id = UuidV7Generator().nextId(),
            category = EmergencyCategory.MEDICAL,
            severity = EmergencySeverity.CRITICAL,
            affectedPeople = 1,
            locationNote = sensitiveLocation,
            details = sensitiveDetails,
            status = EmergencyStatus.SAVED_LOCALLY,
            createdAtEpochMs = clock,
            updatedAtEpochMs = clock,
          ),
        ).isSuccess,
      )

      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val readyBleSys =
        BleSystemState(
          adapterState = BleAdapterState.ON,
          permissionStatus = BlePermissionPolicy.evaluate(34, true, true) { true },
          capabilityStatus = BleCapabilityPolicy.evaluate(
            BleHardwareSnapshot(true, true, true, true, true, true, GattServerSupportState.SUPPORTED),
          ),
        )
      val bleObserver = BleSystemStateObserver(object : BleSystemStateSource {
        override fun readSystemState(advertiseStartFailureCode: Int?) = readyBleSys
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

      val listenerBridge = MutableBleGattServerListener()
      val gattServer = BleGattServer({ bleObserver.state.value }, object : BleGattServerBackend {
        override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle = object : BleGattServerHandle {
          override fun addPrimaryMeshRescueService() = true.also {
            callbacks.onServiceAdded(this, BluetoothGatt.GATT_SUCCESS, com.meshrescue.app.communication.bluetooth.BleProtocolConstants.MESHRESCUE_SERVICE_UUID)
          }
          override fun sendResponse(deviceToken: Any, requestId: Int, status: Int, offset: Int, value: ByteArray?) = true
          override fun notifyCharacteristicChanged(deviceToken: Any, role: BleCharacteristicRole, confirm: Boolean, value: ByteArray) = true
          override fun cancelConnection(deviceToken: Any) {}
          override fun clearServicesAndClose() {}
        }
      }, listenerBridge)
      val gattClient = BleGattClient({ bleObserver.state.value }, discovery, object : BleGattClientBackend {
        override fun connect(peerAddress: String, callbacks: BleGattClientBackendCallbacks): BleGattClientHandle? = null
      })
      val bleConnMgr = BleConnectionManager(
        identitySigner = signerA,
        syncAdapter = BleInventorySyncAdapter(routerA, signerA.deviceId, { queueA.isDuplicateMessage(it) }),
        systemStateProvider = { bleObserver.state.value },
        peerDiscoveryManager = discovery,
        gattClient = gattClient,
        gattServer = gattServer,
        coroutineScope = scope,
      ).also { listenerBridge.setDelegate(it.serverListener) }
      val bleRuntime = BleRuntimeController(
        systemStateObserver = bleObserver,
        advertiserManager = advertiser,
        scannerManager = scanner,
        peerDiscoveryManager = discovery,
        powerPolicy = BlePowerPolicy(),
        batteryStateProvider = object : BleBatteryStateProvider {
          override fun readBatteryState() = BleBatteryState(90, false, false)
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
        identitySigner = signerA,
        meshRouter = routerA,
        isMessageAlreadyKnown = { queueA.isDuplicateMessage(it) },
        systemStateObserver = wifiObs,
        backend = object : com.meshrescue.app.communication.wifi.WifiDirectBackend {
          override fun openChannel(generation: Long, callbacks: com.meshrescue.app.communication.wifi.WifiDirectBackendCallbacks) = null
        },
        coroutineScope = scope,
      )

      val diagnostics = MeshDiagnosticsMonitor(bleRuntime, bleConnMgr, wifiMgr, queueA)

      try {
        assertTrue(bleRuntime.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
        // Wi-Fi Direct channel unavailable -> does NOT break active BLE!
        assertTrue(wifiMgr.start(startDiscoveryIfReady = false))
        val snap = diagnostics.snapshot()
        assertTrue(snap.bluetoothAvailable)
        assertTrue(snap.bluetoothEnabled)
        assertEquals(1, snap.pendingMessageCount)
        assertEquals(ActiveMeshTransport.BLE_ONLY, snap.activeTransport)

        val serialized = snap.toString()
        assertFalse(serialized.contains(sensitiveDetails))
        assertFalse(serialized.contains(sensitiveLocation))
        assertFalse(serialized.contains(signerA.publicKeyBytes.joinToString("")))
      } finally {
        bleRuntime.shutdown()
        wifiMgr.shutdown()
        scope.cancel()
      }
    }
}
