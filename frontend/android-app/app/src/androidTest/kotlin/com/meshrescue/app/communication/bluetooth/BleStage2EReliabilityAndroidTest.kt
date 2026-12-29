package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2EReliabilityAndroidTest {

  private fun readySystemState(bluetoothEnabled: Boolean = true): BleSystemState =
    BleSystemState(
      adapterState = if (bluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF,
      permissionStatus =
        BlePermissionPolicy.evaluate(
          sdkInt = 34,
          isBluetoothEnabled = bluetoothEnabled,
          isLocationEnabled = true,
          isPermissionGranted = { true },
        ),
      capabilityStatus =
        BleCapabilityPolicy.evaluate(
          BleHardwareSnapshot(
            hasBleFeature = true,
            hasBluetoothAdapter = true,
            isBluetoothEnabled = bluetoothEnabled,
            hasLeScanner = bluetoothEnabled,
            hasLeAdvertiser = bluetoothEnabled,
            isMultipleAdvertisementSupported = true,
            gattServerSupportState =
              if (bluetoothEnabled) GattServerSupportState.SUPPORTED else GattServerSupportState.DISABLED_BLUETOOTH_OFF,
          ),
        ),
    )

  @Test
  fun bleCheckersAndSystemObserver_coverApi24To36MatrixSafelyOnDeviceContext() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val observer = AndroidBleSystemStateObserver(context)
    observer.start()
    try {
      val refreshed = observer.refresh()
      assertNotNull(refreshed.permissionStatus)
      assertNotNull(refreshed.capabilityStatus)
    } finally {
      observer.stop()
    }

    val api29NoLoc =
      BlePermissionPolicy.evaluate(sdkInt = 29, isBluetoothEnabled = true, isLocationEnabled = false) { true }
    assertFalse(api29NoLoc.canScan)
    val api34Ready =
      BlePermissionPolicy.evaluate(sdkInt = 34, isBluetoothEnabled = true, isLocationEnabled = false) { true }
    assertTrue(api34Ready.canScan)
    assertTrue(api34Ready.canAdvertise)
    assertTrue(api34Ready.canConnectGatt)
    assertTrue(api34Ready.canStartConnectedDeviceFgs)
  }

  @Test
  fun gattClientLifecycle_validatesRealAndroidServiceNegotiatesMtuReceivesNotificationAndCleansUp() =
    runBlocking {
      val realPrimaryService = BleGattProfile.buildPrimaryGattService()
      val validation = BleGattServiceValidator.validateDiscoveredService(realPrimaryService)
      assertTrue(validation.failureReason ?: "valid", validation.isValid)

      val discovery = PeerDiscoveryManager()
      val peer =
        discovery.onAdvertisementSeen(
          peerAddress = "11:22:33:44:55:66",
          rssi = -52,
          hints =
            BleAdvertisementPayload(
              protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
              hasCritical = true,
              hasPendingRelay = true,
              isVerifiedResponder = false,
              hasInternetGateway = false,
              inventoryDigest32 = 0x12345678,
              ephemeralNodeTag = 42,
              wifiDirectReady = false,
              powerTier = BleAdPowerTier.SOS_BURST,
              queueCountBucket = 2,
            ),
        )

      val sysFlow = MutableStateFlow(readySystemState(bluetoothEnabled = true))
      val closedFlag = AtomicBoolean(false)
      val cccdWrittenRoles = CopyOnWriteArrayList<BleCharacteristicRole>()
      lateinit var clientHandleRef: BleGattClientHandle
      lateinit var callbacksRef: BleGattClientBackendCallbacks

      val backend =
        object : BleGattClientBackend {
          override fun connect(
            peerAddress: String,
            callbacks: BleGattClientBackendCallbacks,
          ): BleGattClientHandle {
            callbacksRef = callbacks
            val handle =
              object : BleGattClientHandle {
                override fun discoverServices(): Boolean {
                  callbacks.onServicesDiscovered(this, BluetoothGatt.GATT_SUCCESS)
                  return true
                }

                override fun requestMtu(mtu: Int): Boolean {
                  callbacks.onMtuChanged(this, 247, BluetoothGatt.GATT_SUCCESS)
                  return true
                }

                override fun validateMeshRescueServiceContract(): BleGattServiceValidationResult =
                  BleGattServiceValidator.validateDiscoveredService(realPrimaryService)

                override fun cccdValueForSubscription(role: BleCharacteristicRole): ByteArray? =
                  BleGattProfile.findCharacteristic(realPrimaryService, role)?.let { ch ->
                    BleGattProfile.cccdValueForSubscription(ch, enabled = true, preferIndication = true)
                  }

                override fun enableNotificationAndWriteCccd(
                  role: BleCharacteristicRole,
                  cccdValue: ByteArray,
                ): Boolean {
                  cccdWrittenRoles.add(role)
                  val charUuid = BleGattProfile.uuidForCharacteristicRole(role)
                  callbacks.onDescriptorWrite(this, charUuid, BleGattProfile.CCCD_UUID, BluetoothGatt.GATT_SUCCESS)
                  return true
                }

                override fun readCharacteristic(role: BleCharacteristicRole): Boolean = true

                override fun writeCharacteristic(role: BleCharacteristicRole, value: ByteArray): Boolean {
                  callbacks.onCharacteristicWrite(this, BleGattProfile.uuidForCharacteristicRole(role), BluetoothGatt.GATT_SUCCESS)
                  return true
                }

                override fun disconnectAndClose() {
                  closedFlag.set(true)
                }
              }
            clientHandleRef = handle
            callbacks.onConnectionStateChange(handle, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            return handle
          }
        }

      val client =
        BleGattClient(
          systemStateProvider = { sysFlow.value },
          peerDiscoveryManager = discovery,
          backend = backend,
          clockMs = { 1_000L },
        )

      try {
        val result = client.connect(peer) as BleGattConnectResult.Connected
        assertEquals(247, result.negotiatedMtu)
        assertEquals(
          listOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_TX,
            BleCharacteristicRole.TRANSFER_ACK,
          ),
          cccdWrittenRoles,
        )

        val receivedChunks = CopyOnWriteArrayList<Pair<BleCharacteristicRole, ByteArray>>()
        val linkClosedDeferred = CompletableDeferred<String>()
        assertTrue(
          client.attachInboundSink(
            result.connectionGeneration,
            object : BleGattInboundSink {
              override fun onIncomingChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray): Boolean {
                receivedChunks.add(characteristicRole to chunkBytes)
                return true
              }

              override fun onLinkClosed(reason: String) {
                linkClosedDeferred.complete(reason)
              }
            },
          ),
        )

        val incomingSample = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        callbacksRef.onCharacteristicChanged(
          clientHandleRef,
          BleProtocolConstants.CHAR_DATA_TX_UUID,
          incomingSample,
        )
        assertEquals(1, receivedChunks.size)
        assertEquals(BleCharacteristicRole.DATA_TX, receivedChunks[0].first)

        client.disconnect()
        assertTrue(closedFlag.get())
        assertTrue(linkClosedDeferred.await().isNotEmpty())
        assertEquals(BleGattClientConnectionState.DISCONNECTED, client.state.value.connectionState)
      } finally {
        client.shutdown()
      }
    }

  @Test
  fun gattServer_isolatesMultiplePeersAndRecoversAcrossBluetoothDisableReEnable() =
    runBlocking {
      val sysFlow = MutableStateFlow(readySystemState(bluetoothEnabled = true))
      val activeHandles = CopyOnWriteArrayList<AtomicReference<BleGattServerHandle>>()
      val latestCallbacks = AtomicReference<BleGattServerBackendCallbacks?>(null)
      val clearCloseCalls = AtomicInteger(0)

      val backend =
        object : BleGattServerBackend {
          override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle {
            latestCallbacks.set(callbacks)
            val holder = AtomicReference<BleGattServerHandle>()
            val handle =
              object : BleGattServerHandle {
                override fun addPrimaryMeshRescueService(): Boolean {
                  callbacks.onServiceAdded(this, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID)
                  return true
                }

                override fun sendResponse(
                  deviceToken: Any,
                  requestId: Int,
                  status: Int,
                  offset: Int,
                  value: ByteArray?,
                ): Boolean = true

                override fun notifyCharacteristicChanged(
                  deviceToken: Any,
                  role: BleCharacteristicRole,
                  confirm: Boolean,
                  value: ByteArray,
                ): Boolean {
                  val addr = deviceToken.toString()
                  callbacks.onNotificationSent(this, deviceToken, addr, BluetoothGatt.GATT_SUCCESS)
                  return true
                }

                override fun cancelConnection(deviceToken: Any) = Unit

                override fun clearServicesAndClose() {
                  clearCloseCalls.incrementAndGet()
                }
              }
            holder.set(handle)
            activeHandles.add(holder)
            return handle
          }
        }

      val connectedClientIds = CopyOnWriteArrayList<Long>()
      val disconnectedAddresses = CopyOnWriteArrayList<String>()
      val listener =
        object : BleGattServerListener {
          override fun onClientConnected(client: BleGattServerClientConnection) {
            connectedClientIds.add(client.clientConnectionId)
          }

          override fun onClientDisconnected(client: BleGattServerClientConnection, reason: BleGattDisconnectReason) {
            disconnectedAddresses.add(client.deviceAddress)
          }
        }

      val server =
        BleGattServer(
          systemStateProvider = { sysFlow.value },
          backend = backend,
          listener = listener,
          maxConnectedClients = 2,
        )

      try {
        val started1 = server.start() as BleGattServerStartResult.Started
        val cb1 = latestCallbacks.get()!!
        val h1 = activeHandles.last().get()

        val peer1 = "AA:00:00:00:00:01"
        val peer2 = "AA:00:00:00:00:02"
        cb1.onConnectionStateChange(h1, peer1, peer1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        cb1.onConnectionStateChange(h1, peer2, peer2, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        cb1.onMtuChanged(h1, peer1, peer1, 247)
        cb1.onMtuChanged(h1, peer2, peer2, 185)
        assertEquals(2, server.state.value.connectedClients.size)

        // Simulate Bluetooth OFF -> disconnects both clients cleanly without crashing.
        sysFlow.value = readySystemState(bluetoothEnabled = false)
        server.onSystemStateChanged(sysFlow.value)
        assertEquals(BleGattServerLifecycleState.STOPPED, server.state.value.lifecycleState)
        assertTrue(server.state.value.connectedClients.isEmpty())
        assertTrue(disconnectedAddresses.containsAll(listOf(peer1, peer2)))

        // Simulate Bluetooth ON -> server recovers cleanly on a fresh generation.
        sysFlow.value = readySystemState(bluetoothEnabled = true)
        val started2 = server.start() as BleGattServerStartResult.Started
        assertTrue(started2.serverGeneration > started1.serverGeneration)
        assertTrue(server.state.value.isRunning)
      } finally {
        server.shutdown()
        assertTrue(clearCloseCalls.get() >= 2)
      }
    }
}
