package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothProfile
import com.meshrescue.app.communication.discovery.MeshPeer
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleGattClientTest {

    private class FakeGattHandle(
        val id: Int,
        var onDiscoverServices: ((FakeGattHandle, BleGattClientBackendCallbacks) -> Boolean)? = null,
        var onRequestMtu: ((FakeGattHandle, Int, BleGattClientBackendCallbacks) -> Boolean)? = null,
        var onEnableCccd: ((FakeGattHandle, BleCharacteristicRole, ByteArray, BleGattClientBackendCallbacks) -> Boolean)? = null,
        var onWriteChar: ((FakeGattHandle, BleCharacteristicRole, ByteArray, BleGattClientBackendCallbacks) -> Boolean)? = null,
    ) : BleGattClientHandle {
        lateinit var callbacks: BleGattClientBackendCallbacks
        val disconnectCloseCount = AtomicInteger(0)
        val cccdSubscriptionOrder = CopyOnWriteArrayList<BleCharacteristicRole>()
        val writtenChunks = CopyOnWriteArrayList<Pair<BleCharacteristicRole, ByteArray>>()
        var serviceValidationResult = BleGattServiceValidationResult(isValid = true)
        var dataTxIndicateSupported = true

        override fun discoverServices(): Boolean =
            onDiscoverServices?.invoke(this, callbacks) ?: true

        override fun requestMtu(mtu: Int): Boolean =
            onRequestMtu?.invoke(this, mtu, callbacks) ?: true

        override fun validateMeshRescueServiceContract(): BleGattServiceValidationResult =
            serviceValidationResult

        override fun cccdValueForSubscription(role: BleCharacteristicRole): ByteArray? =
            when (role) {
                BleCharacteristicRole.PEER_AUTH,
                BleCharacteristicRole.INVENTORY,
                BleCharacteristicRole.TRANSFER_ACK,
                -> byteArrayOf(0x02, 0x00)
                BleCharacteristicRole.DATA_TX ->
                    if (dataTxIndicateSupported) byteArrayOf(0x02, 0x00) else byteArrayOf(0x01, 0x00)
                BleCharacteristicRole.DATA_RX -> null
            }

        override fun enableNotificationAndWriteCccd(
            role: BleCharacteristicRole,
            cccdValue: ByteArray,
        ): Boolean {
            cccdSubscriptionOrder.add(role)
            return onEnableCccd?.invoke(this, role, cccdValue.copyOf(), callbacks) ?: true
        }

        override fun readCharacteristic(role: BleCharacteristicRole): Boolean = true

        override fun writeCharacteristic(role: BleCharacteristicRole, value: ByteArray): Boolean {
            writtenChunks.add(role to value.copyOf())
            return onWriteChar?.invoke(this, role, value.copyOf(), callbacks) ?: true
        }

        override fun disconnectAndClose() {
            disconnectCloseCount.incrementAndGet()
        }
    }

    private class FakeGattBackend(
        private val onBeforeReturnHandle: ((attempt: Int, handle: FakeGattHandle, callbacks: BleGattClientBackendCallbacks) -> Unit)? = null,
        private val handleFactory: (attempt: Int) -> FakeGattHandle? = { attempt -> FakeGattHandle(attempt) },
    ) : BleGattClientBackend {
        val connectCalls = CopyOnWriteArrayList<String>()
        val createdHandles = CopyOnWriteArrayList<FakeGattHandle>()
        private val attemptCounter = AtomicInteger(0)

        override fun connect(
            peerAddress: String,
            callbacks: BleGattClientBackendCallbacks,
        ): BleGattClientHandle? {
            connectCalls.add(peerAddress)
            val attempt = attemptCounter.incrementAndGet()
            val handle = handleFactory(attempt) ?: return null
            handle.callbacks = callbacks
            createdHandles.add(handle)
            onBeforeReturnHandle?.invoke(attempt, handle, callbacks)
            return handle
        }
    }

    private fun readySystemState(
        bluetoothEnabled: Boolean = true,
        canConnect: Boolean = true,
        hasBleFeature: Boolean = true,
    ): BleSystemState = BleSystemState(
        adapterState = if (bluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF,
        permissionStatus = BlePermissionPolicy.evaluate(
            sdkInt = 34,
            isBluetoothEnabled = bluetoothEnabled,
            isLocationEnabled = true,
            isPermissionGranted = { perm ->
                when (perm) {
                    android.Manifest.permission.BLUETOOTH_CONNECT -> canConnect
                    android.Manifest.permission.BLUETOOTH_SCAN -> true
                    else -> true
                }
            },
        ),
        capabilityStatus = BleCapabilityPolicy.evaluate(
            BleHardwareSnapshot(
                hasBleFeature = hasBleFeature,
                hasBluetoothAdapter = hasBleFeature,
                isBluetoothEnabled = bluetoothEnabled,
                hasLeScanner = hasBleFeature && bluetoothEnabled,
                hasLeAdvertiser = false,
                isMultipleAdvertisementSupported = false,
                gattServerSupportState = GattServerSupportState.UNSUPPORTED,
            ),
        ),
    )

    private fun discoverEligiblePeer(
        discovery: PeerDiscoveryManager,
        address: String = "AA:BB:CC:DD:EE:01",
    ): MeshPeer = discovery.onAdvertisementSeen(
        peerAddress = address,
        rssi = -55,
        hints = BleAdvertisementPayload(
            protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
            hasCritical = true,
            hasPendingRelay = true,
            isVerifiedResponder = false,
            hasInternetGateway = false,
            ephemeralNodeTag = 0x12345678,
            inventoryDigest32 = 0x0A0B0C0D,
            wifiDirectReady = false,
            powerTier = BleAdPowerTier.ACTIVE_RELAY,
            queueCountBucket = 3,
        ),
    )

    private fun configureAutoSuccessHandle(
        handle: FakeGattHandle,
        scope: kotlinx.coroutines.CoroutineScope,
        mtu: Int = 247,
    ) {
        handle.onDiscoverServices = { h, cb ->
            scope.launch { cb.onServicesDiscovered(h, GattOperationQueue.GATT_SUCCESS) }
            true
        }
        handle.onRequestMtu = { h, _, cb ->
            scope.launch { cb.onMtuChanged(h, mtu, GattOperationQueue.GATT_SUCCESS) }
            true
        }
        handle.onEnableCccd = { h, role, _, cb ->
            scope.launch {
                cb.onDescriptorWrite(
                    h,
                    BleGattProfile.uuidForCharacteristicRole(role),
                    BleGattProfile.CCCD_UUID,
                    GattOperationQueue.GATT_SUCCESS,
                )
            }
            true
        }
        handle.onWriteChar = { h, role, _, cb ->
            scope.launch {
                cb.onCharacteristicWrite(
                    h,
                    BleGattProfile.uuidForCharacteristicRole(role),
                    GattOperationQueue.GATT_SUCCESS,
                )
            }
            true
        }
    }

    @Test
    fun gattInstanceBinder_handlesEarlyBindRejectsMismatchAndBlocksStaleBindingAfterClose() {
        // Equal-by-equals() wrapper verifying strict reference identity (===).
        class EqualBox(val tag: String) {
            override fun equals(other: Any?): Boolean = other is EqualBox && other.tag == tag
            override fun hashCode(): Int = tag.hashCode()
        }

        // 1. Early callback arrives before finishConnectCall returns: binds gatt1 atomically.
        val binder1 = GattInstanceBinder<EqualBox>()
        val gatt1 = EqualBox("same-mac")
        val equalButDifferentGatt = EqualBox("same-mac")
        assertTrue(binder1.bindOrMatchCallbackGatt(gatt1))
        assertFalse(binder1.bindOrMatchCallbackGatt(equalButDifferentGatt))

        val finish1 = binder1.finishConnectCall(gatt1)
        assertSame(gatt1, finish1.activeGatt)
        assertNull(finish1.abandonedGattToClose)
        assertTrue(binder1.bindOrMatchCallbackGatt(gatt1))
        assertFalse(binder1.bindOrMatchCallbackGatt(equalButDifferentGatt))

        // 2. Early callback bound gatt1, then finishConnectCall(null) returns abandoned handle to close
        //    and blocks any late callbacks from binding.
        val binder2 = GattInstanceBinder<EqualBox>()
        assertTrue(binder2.bindOrMatchCallbackGatt(gatt1))
        val finish2 = binder2.finishConnectCall(null)
        assertNull(finish2.activeGatt)
        assertSame(gatt1, finish2.abandonedGattToClose)
        assertFalse(binder2.bindOrMatchCallbackGatt(gatt1))

        // 3. markClosedAndDetach before any callback prevents stale binding afterward.
        val binder3 = GattInstanceBinder<EqualBox>()
        assertNull(binder3.markClosedAndDetach())
        assertFalse(binder3.bindOrMatchCallbackGatt(gatt1))
        val finish3 = binder3.finishConnectCall(gatt1)
        assertNull(finish3.activeGatt)
        assertSame(gatt1, finish3.abandonedGattToClose)
    }

    @Test
    fun earlyCallback_stateConnectedBeforeBackendConnectReturns_completesCleanly() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        val handle = FakeGattHandle(id = 1)
        configureAutoSuccessHandle(handle, scope = this, mtu = 512)

        val backend = FakeGattBackend(
            handleFactory = { handle },
            onBeforeReturnHandle = { _, h, cb ->
                // Synchronous STATE_CONNECTED before backend.connect returns handle.
                cb.onConnectionStateChange(
                    h,
                    GattOperationQueue.GATT_SUCCESS,
                    BluetoothProfile.STATE_CONNECTED,
                )
            },
        )
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )

        val result = client.connect(peer)
        assertTrue(result is BleGattConnectResult.Connected)
        assertEquals(512, (result as BleGattConnectResult.Connected).negotiatedMtu)
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)
    }

    @Test
    fun earlyCallback_connectedThenDisconnectedBeforeConnectReturns_closesAndPreservesRemoteDisconnected() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        val handle = FakeGattHandle(id = 1)
        val backend = FakeGattBackend(
            handleFactory = { handle },
            onBeforeReturnHandle = { _, h, cb ->
                cb.onConnectionStateChange(
                    h,
                    GattOperationQueue.GATT_SUCCESS,
                    BluetoothProfile.STATE_CONNECTED,
                )
                cb.onConnectionStateChange(
                    h,
                    GattOperationQueue.GATT_SUCCESS,
                    BluetoothProfile.STATE_DISCONNECTED,
                )
            },
        )
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )

        val result = client.connect(peer) as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.REMOTE_DISCONNECTED, result.reason)
        assertEquals(1, handle.disconnectCloseCount.get())
        assertEquals(1, discovery.getPeer(peer.peerAddress)!!.retryCount)
    }

    @Test
    fun callbackFromDifferentGattInstance_isRejectedWithoutAffectingActiveConnection() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        val handle = FakeGattHandle(id = 1)
        val wrongHandle = FakeGattHandle(id = 99)
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { handle },
            clockMs = { nowMs.get() },
        )

        val deferred = async { client.connect(peer) }
        runCurrent()

        // Different handle must not move CONNECTING or close connection.
        handle.callbacks.onConnectionStateChange(wrongHandle, 133, BluetoothProfile.STATE_DISCONNECTED)
        handle.callbacks.onConnectionStateChange(wrongHandle, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertEquals(BleGattClientConnectionState.CONNECTING, client.state.value.connectionState)

        handle.callbacks.onConnectionStateChange(handle, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertEquals(BleGattClientConnectionState.DISCOVERING_SERVICES, client.state.value.connectionState)

        // Wrong handle cannot complete service discovery, MTU, notification, or close.
        handle.callbacks.onServicesDiscovered(wrongHandle, 0)
        handle.callbacks.onMtuChanged(wrongHandle, 200, 0)
        handle.callbacks.onCharacteristicChanged(wrongHandle, BleProtocolConstants.CHAR_DATA_TX_UUID, byteArrayOf(1))
        runCurrent()
        assertEquals(BleGattClientConnectionState.DISCOVERING_SERVICES, client.state.value.connectionState)
        assertEquals(0, handle.disconnectCloseCount.get())

        // Now complete normally using the real handle.
        handle.callbacks.onServicesDiscovered(handle, 0)
        runCurrent()
        handle.callbacks.onMtuChanged(handle, 247, 0)
        runCurrent()
        handle.callbacks.onDescriptorWrite(handle, BleProtocolConstants.CHAR_PEER_AUTH_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()
        handle.callbacks.onDescriptorWrite(handle, BleProtocolConstants.CHAR_INVENTORY_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()
        handle.callbacks.onDescriptorWrite(handle, BleProtocolConstants.CHAR_DATA_TX_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()
        handle.callbacks.onDescriptorWrite(handle, BleProtocolConstants.CHAR_TRANSFER_ACK_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()

        val result = deferred.await() as BleGattConnectResult.Connected
        assertEquals(247, result.negotiatedMtu)
    }

    @Test
    fun cancellationDuringBindingRace_closesCapturedHandleSafely() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        val handle = FakeGattHandle(id = 1)
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend(
                handleFactory = { handle },
                onBeforeReturnHandle = { _, h, cb ->
                    cb.onConnectionStateChange(h, 0, BluetoothProfile.STATE_CONNECTED)
                },
            ),
            clockMs = { nowMs.get() },
        )

        val job = async { client.connect(peer) }
        runCurrent()
        job.cancel()
        runCurrent()

        assertEquals(1, handle.disconnectCloseCount.get())
        assertEquals(BleGattClientConnectionState.DISCONNECTED, client.state.value.connectionState)
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)
    }

    @Test
    fun earlyCloseDuringBackendConnect_preservesBluetoothDisabledPermissionRevokedAndClientDisconnected() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        // 1. BLUETOOTH_DISABLED during backend.connect.
        val h1 = FakeGattHandle(id = 1)
        lateinit var c1: BleGattClient
        c1 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend(
                handleFactory = { h1 },
                onBeforeReturnHandle = { _, _, _ ->
                    c1.onSystemStateChanged(readySystemState(bluetoothEnabled = false))
                },
            ),
            clockMs = { nowMs.get() },
        )
        val r1 = c1.connect(peer) as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.BLUETOOTH_DISABLED, r1.reason)
        assertEquals(1, h1.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // 2. PERMISSION_REVOKED during backend.connect.
        val h2 = FakeGattHandle(id = 2)
        lateinit var c2: BleGattClient
        c2 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend(
                handleFactory = { h2 },
                onBeforeReturnHandle = { _, _, _ ->
                    c2.onSystemStateChanged(readySystemState(canConnect = false))
                },
            ),
            clockMs = { nowMs.get() },
        )
        val r2 = c2.connect(peer) as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.PERMISSION_REVOKED, r2.reason)
        assertEquals(1, h2.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // 3. CLIENT_DISCONNECTED during backend.connect.
        val h3 = FakeGattHandle(id = 3)
        lateinit var c3: BleGattClient
        c3 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend(
                handleFactory = { h3 },
                onBeforeReturnHandle = { _, _, _ ->
                    c3.disconnect("Caller aborted mid-connectGatt")
                },
            ),
            clockMs = { nowMs.get() },
        )
        val r3 = c3.connect(peer) as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.CLIENT_DISCONNECTED, r3.reason)
        assertEquals(1, h3.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)
    }

    @Test
    fun remoteDisconnectDuringMidSetupPhases_recordsFailureOncePerAttempt() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        // Attempt 1: Remote disconnects during DISCOVERING_SERVICES -> retryCount becomes 1.
        val h1 = FakeGattHandle(id = 1).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onConnectionStateChange(h, 0, BluetoothProfile.STATE_DISCONNECTED) }
                true
            }
        }
        val c1 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h1 },
            clockMs = { nowMs.get() },
        )
        val d1 = async { c1.connect(peer) }
        runCurrent()
        h1.callbacks.onConnectionStateChange(h1, 0, BluetoothProfile.STATE_CONNECTED)
        val r1 = d1.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.REMOTE_DISCONNECTED, r1.reason)
        assertEquals(1, h1.disconnectCloseCount.get())
        assertEquals(1, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // Attempt 2: Remote disconnects during NEGOTIATING_MTU -> retryCount becomes 2.
        nowMs.addAndGet(120_000L)
        val h2 = FakeGattHandle(id = 2).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, 0) }
                true
            }
            onRequestMtu = { h, _, cb ->
                launch { cb.onConnectionStateChange(h, 8, BluetoothProfile.STATE_DISCONNECTED) }
                true
            }
        }
        val c2 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h2 },
            clockMs = { nowMs.get() },
        )
        val d2 = async { c2.connect(peer) }
        runCurrent()
        h2.callbacks.onConnectionStateChange(h2, 0, BluetoothProfile.STATE_CONNECTED)
        val r2 = d2.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.REMOTE_DISCONNECTED, r2.reason)
        assertEquals(1, h2.disconnectCloseCount.get())
        assertEquals(2, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // Attempt 3: Remote disconnects during ENABLING_NOTIFICATIONS -> retryCount becomes 3.
        nowMs.addAndGet(120_000L)
        val h3 = FakeGattHandle(id = 3).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, 0) }
                true
            }
            onRequestMtu = { h, _, cb ->
                launch { cb.onMtuChanged(h, 247, 0) }
                true
            }
            onEnableCccd = { h, _, _, cb ->
                launch { cb.onConnectionStateChange(h, 19, BluetoothProfile.STATE_DISCONNECTED) }
                true
            }
        }
        val c3 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h3 },
            clockMs = { nowMs.get() },
        )
        val d3 = async { c3.connect(peer) }
        runCurrent()
        h3.callbacks.onConnectionStateChange(h3, 0, BluetoothProfile.STATE_CONNECTED)
        val r3 = d3.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.REMOTE_DISCONNECTED, r3.reason)
        assertEquals(1, h3.disconnectCloseCount.get())
        assertEquals(3, discovery.getPeer(peer.peerAddress)!!.retryCount)
    }

    @Test
    fun bluetoothOffPermissionRevocationAndSecurityException_duringSetupAndReadyWrites_neverPenalizePeer() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        // 1. Bluetooth disabled just before DISCOVERING_SERVICES initiates (before onSystemStateChanged).
        val btOn = AtomicBoolean(true)
        val permOk = AtomicBoolean(true)
        val h1 = FakeGattHandle(id = 1)
        val c1 = BleGattClient(
            systemStateProvider = { readySystemState(bluetoothEnabled = btOn.get(), canConnect = permOk.get()) },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h1 },
            clockMs = { nowMs.get() },
        )
        val d1 = async { c1.connect(peer) }
        runCurrent()
        btOn.set(false)
        h1.callbacks.onConnectionStateChange(h1, 0, BluetoothProfile.STATE_CONNECTED)
        val r1 = d1.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.BLUETOOTH_DISABLED, r1.reason)
        assertEquals(1, h1.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // 2. Permission revoked during NEGOTIATING_MTU.
        btOn.set(true)
        permOk.set(true)
        val h2 = FakeGattHandle(id = 2).apply {
            onDiscoverServices = { h, cb ->
                permOk.set(false)
                launch { cb.onServicesDiscovered(h, 0) }
                true
            }
        }
        val c2 = BleGattClient(
            systemStateProvider = { readySystemState(bluetoothEnabled = btOn.get(), canConnect = permOk.get()) },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h2 },
            clockMs = { nowMs.get() },
        )
        val d2 = async { c2.connect(peer) }
        runCurrent()
        h2.callbacks.onConnectionStateChange(h2, 0, BluetoothProfile.STATE_CONNECTED)
        val r2 = d2.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.PERMISSION_REVOKED, r2.reason)
        assertEquals(1, h2.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // 3. SecurityException thrown during ENABLING_NOTIFICATIONS.
        btOn.set(true)
        permOk.set(true)
        val h3 = FakeGattHandle(id = 3).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, 0) }
                true
            }
            onRequestMtu = { h, _, cb ->
                launch { cb.onMtuChanged(h, 247, 0) }
                true
            }
            onEnableCccd = { _, _, _, _ -> throw SecurityException("Revoked in Binder") }
        }
        val c3 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h3 },
            clockMs = { nowMs.get() },
        )
        val d3 = async { c3.connect(peer) }
        runCurrent()
        h3.callbacks.onConnectionStateChange(h3, 0, BluetoothProfile.STATE_CONNECTED)
        val r3 = d3.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.PERMISSION_REVOKED, r3.reason)
        assertEquals(1, h3.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // 4. Bluetooth disabled before READY outbound write -> closes connection (never stays READY).
        btOn.set(true)
        val h4 = FakeGattHandle(id = 4)
        configureAutoSuccessHandle(h4, scope = this, mtu = 247)
        val c4 = BleGattClient(
            systemStateProvider = { readySystemState(bluetoothEnabled = btOn.get(), canConnect = permOk.get()) },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h4 },
            clockMs = { nowMs.get() },
        )
        val d4 = async { c4.connect(peer) }
        runCurrent()
        h4.callbacks.onConnectionStateChange(h4, 0, BluetoothProfile.STATE_CONNECTED)
        val conn4 = d4.await() as BleGattConnectResult.Connected
        btOn.set(false)
        try {
            conn4.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_RX, byteArrayOf(1, 2))
            fail("Expected failure when Bluetooth disabled before READY write")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        assertEquals(BleGattClientConnectionState.DISCONNECTED, c4.state.value.connectionState)
        assertEquals(BleGattDisconnectReason.BLUETOOTH_DISABLED, c4.state.value.lastDisconnectReason)
        assertFalse(c4.state.value.isReadyForSession)
        assertEquals(1, h4.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)

        // 5. SecurityException thrown during READY write -> closes with PERMISSION_REVOKED, never stays READY.
        btOn.set(true)
        val h5 = FakeGattHandle(id = 5)
        configureAutoSuccessHandle(h5, scope = this, mtu = 247)
        h5.onWriteChar = { _, _, _, _ -> throw SecurityException("Permission revoked on write") }
        val c5 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h5 },
            clockMs = { nowMs.get() },
        )
        val d5 = async { c5.connect(peer) }
        runCurrent()
        h5.callbacks.onConnectionStateChange(h5, 0, BluetoothProfile.STATE_CONNECTED)
        val conn5 = d5.await() as BleGattConnectResult.Connected
        try {
            conn5.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_RX, byteArrayOf(1, 2))
            fail("Expected SecurityException-wrapped failure")
        } catch (err: GattOperationInitiationException) {
            assertTrue(err.cause is SecurityException)
        }
        assertEquals(BleGattClientConnectionState.DISCONNECTED, c5.state.value.connectionState)
        assertEquals(BleGattDisconnectReason.PERMISSION_REVOKED, c5.state.value.lastDisconnectReason)
        assertFalse(c5.state.value.isReadyForSession)
        assertEquals(1, h5.disconnectCloseCount.get())
        assertEquals(0, discovery.getPeer(peer.peerAddress)!!.retryCount)
    }

    @Test
    fun connect_completesFullLifecycleMtuNegotiationAndSerializedCccdOrder() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        val handle = FakeGattHandle(id = 1)
        configureAutoSuccessHandle(handle, scope = this, mtu = 247)

        val backend = FakeGattBackend { handle }
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )

        val stateHistory = mutableListOf<BleGattClientConnectionState>()
        val collectJob = launch { client.state.collect { stateHistory.add(it.connectionState) } }

        val connectDeferred = async { client.connect(peer) }
        runCurrent()
        handle.callbacks.onConnectionStateChange(
            handle,
            GattOperationQueue.GATT_SUCCESS,
            BluetoothProfile.STATE_CONNECTED,
        )

        val result = connectDeferred.await()
        assertTrue(result is BleGattConnectResult.Connected)
        val connected = result as BleGattConnectResult.Connected
        assertEquals(peer.peerAddress, connected.peerAddress)
        assertEquals(247, connected.negotiatedMtu)
        assertEquals(1L, connected.connectionGeneration)
        assertEquals(BleGattClientConnectionState.READY, client.state.value.connectionState)
        assertTrue(client.state.value.isReadyForSession)

        // All four notification/indication characteristics configured serially in strict order.
        assertEquals(
            listOf(
                BleCharacteristicRole.PEER_AUTH,
                BleCharacteristicRole.INVENTORY,
                BleCharacteristicRole.DATA_TX,
                BleCharacteristicRole.TRANSFER_ACK,
            ),
            handle.cccdSubscriptionOrder,
        )

        // Outbound and inbound traffic forward through bounded transport / sink.
        val received = mutableListOf<Pair<BleCharacteristicRole, ByteArray>>()
        var closedMsg: String? = null
        assertTrue(
            client.attachInboundSink(
                connected.connectionGeneration,
                object : BleGattInboundSink {
                    override fun onIncomingChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ): Boolean {
                        received.add(characteristicRole to chunkBytes)
                        return true
                    }

                    override fun onLinkClosed(reason: String) {
                        closedMsg = reason
                    }
                },
            ),
        )

        val outChunk = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        connected.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_RX, outChunk)
        assertEquals(1, handle.writtenChunks.size)
        assertEquals(BleCharacteristicRole.DATA_RX, handle.writtenChunks[0].first)
        assertArrayEquals(outChunk, handle.writtenChunks[0].second)

        val inChunk = byteArrayOf(0x10, 0x20, 0x30)
        handle.callbacks.onCharacteristicChanged(handle, BleProtocolConstants.CHAR_DATA_TX_UUID, inChunk)
        assertEquals(1, received.size)
        assertEquals(BleCharacteristicRole.DATA_TX, received[0].first)
        assertArrayEquals(inChunk, received[0].second)

        // Connection ready never marks PeerDiscoveryManager sync success or grants verified ID.
        assertNull(discovery.getPeer(peer.peerAddress)?.verifiedPeerDeviceId)
        assertNull(discovery.getPeer(peer.peerAddress)?.lastSyncCompletedAtMs)

        connected.transport.closeLink("Session finished")
        assertEquals("Session finished", closedMsg)
        assertEquals(1, handle.disconnectCloseCount.get())
        assertEquals(BleGattClientConnectionState.DISCONNECTED, client.state.value.connectionState)
        assertTrue(stateHistory.contains(BleGattClientConnectionState.CONNECTING))
        assertTrue(stateHistory.contains(BleGattClientConnectionState.DISCOVERING_SERVICES))
        assertTrue(stateHistory.contains(BleGattClientConnectionState.NEGOTIATING_MTU))
        assertTrue(stateHistory.contains(BleGattClientConnectionState.ENABLING_NOTIFICATIONS))
        assertTrue(stateHistory.contains(BleGattClientConnectionState.READY))
        collectJob.cancel()
    }

    @Test
    fun connect_rejectsUndiscoveredCooldownAndMissingPermissionPeers() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val backend = FakeGattBackend()
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )

        val unknownPeer = MeshPeer(
            peerAddress = "AA:BB:CC:DD:EE:99",
            unauthenticatedHints = BleAdvertisementPayload(
                protocolVersion = 1,
                hasCritical = false,
                hasPendingRelay = false,
                isVerifiedResponder = false,
                hasInternetGateway = false,
                ephemeralNodeTag = 1,
                inventoryDigest32 = 1,
                wifiDirectReady = false,
                powerTier = BleAdPowerTier.ACTIVE_RELAY,
                queueCountBucket = 0,
            ),
            rssi = -70,
            firstSeenAtMs = 1_000L,
            lastSeenAtMs = 1_000L,
        )
        assertTrue(client.connect(unknownPeer) is BleGattConnectResult.Ineligible)

        val discovered = discoverEligiblePeer(discovery)
        discovery.recordAuthFailure(discovered.peerAddress) // places in 60s cooldown
        assertTrue(client.connect(discovered) is BleGattConnectResult.Ineligible)

        nowMs.addAndGet(BleProtocolConstants.PEER_FAILURE_COOLDOWN_MS + 1L)
        val noPermClient = BleGattClient(
            systemStateProvider = { readySystemState(canConnect = false) },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )
        assertTrue(noPermClient.connect(discovered) is BleGattConnectResult.Ineligible)
        assertTrue(backend.connectCalls.isEmpty())
    }

    @Test
    fun connect_preventsDuplicateConcurrentConnectionToSamePeer() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)
        val backend = FakeGattBackend()
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )

        val firstConnect = async { client.connect(peer) }
        runCurrent()
        assertEquals(BleGattClientConnectionState.CONNECTING, client.state.value.connectionState)

        val duplicateResult = client.connect(peer)
        assertTrue(duplicateResult is BleGattConnectResult.RejectedDuplicate)
        val otherPeer = discoverEligiblePeer(discovery, address = "AA:BB:CC:DD:EE:02")
        assertTrue(client.connect(otherPeer) is BleGattConnectResult.Busy)
        assertFalse(
            client.attachInboundSink(
                connectionGeneration = 999L,
                sink = object : BleGattInboundSink {
                    override fun onIncomingChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ): Boolean = false

                    override fun onLinkClosed(reason: String) = Unit
                },
            ),
        )
        assertEquals(1, backend.connectCalls.size)

        client.disconnect("Cleanup")
        val firstResult = firstConnect.await()
        assertTrue(firstResult is BleGattConnectResult.Failed)
    }

    @Test
    fun mtuRejection_fallsBackToMinimum23AndSucceeds() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)
        val handle = FakeGattHandle(id = 1).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, GattOperationQueue.GATT_SUCCESS) }
                true
            }
            onRequestMtu = { h, _, cb ->
                // Remote stack returns non-zero status rejecting MTU negotiation.
                launch { cb.onMtuChanged(h, 23, status = 133) }
                true
            }
            onEnableCccd = { h, role, _, cb ->
                launch {
                    cb.onDescriptorWrite(
                        h,
                        BleGattProfile.uuidForCharacteristicRole(role),
                        BleGattProfile.CCCD_UUID,
                        GattOperationQueue.GATT_SUCCESS,
                    )
                }
                true
            }
        }
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { handle },
            clockMs = { nowMs.get() },
        )

        val deferred = async { client.connect(peer) }
        runCurrent()
        handle.callbacks.onConnectionStateChange(
            handle,
            GattOperationQueue.GATT_SUCCESS,
            BluetoothProfile.STATE_CONNECTED,
        )

        val result = deferred.await() as BleGattConnectResult.Connected
        assertEquals(BleProtocolConstants.ATT_MIN_MTU, result.negotiatedMtu)
        assertEquals(BleProtocolConstants.ATT_MIN_MTU, result.transport.attMtu)

        // Chunk above MTU=23 payload limit (20B) must be rejected before touching BluetoothGatt.
        try {
            result.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_RX, ByteArray(21))
            fail("Expected IllegalArgumentException for oversized chunk")
        } catch (_: IllegalArgumentException) {
            // Expected bound enforcement.
        }
    }

    @Test
    fun invalidMtuBelow23AndInvalidServiceContract_closeGattAndRecordFailure() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        // Case 1: Invalid service validation (e.g., missing characteristic).
        val badServiceHandle = FakeGattHandle(id = 1).apply {
            serviceValidationResult = BleGattServiceValidationResult(false, "Missing DATA_TX")
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, GattOperationQueue.GATT_SUCCESS) }
                true
            }
        }
        val client1 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { badServiceHandle },
            clockMs = { nowMs.get() },
        )
        val d1 = async { client1.connect(peer) }
        runCurrent()
        badServiceHandle.callbacks.onConnectionStateChange(badServiceHandle, 0, BluetoothProfile.STATE_CONNECTED)
        val r1 = d1.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.SERVICE_VALIDATION_FAILED, r1.reason)
        assertEquals(1, badServiceHandle.disconnectCloseCount.get())
        assertTrue(discovery.getPeer(peer.peerAddress)!!.isInCooldown(nowMs.get()))

        // Case 2: Valid service, invalid negotiated MTU (< 23).
        nowMs.addAndGet(120_000L)
        val badMtuHandle = FakeGattHandle(id = 2).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, GattOperationQueue.GATT_SUCCESS) }
                true
            }
            onRequestMtu = { h, _, cb ->
                launch { cb.onMtuChanged(h, 20, GattOperationQueue.GATT_SUCCESS) }
                true
            }
        }
        val d2 = async {
            BleGattClient(
                systemStateProvider = { readySystemState() },
                peerDiscoveryManager = discovery,
                backend = FakeGattBackend { badMtuHandle },
                clockMs = { nowMs.get() },
            ).connect(peer)
        }
        runCurrent()
        badMtuHandle.callbacks.onConnectionStateChange(badMtuHandle, 0, BluetoothProfile.STATE_CONNECTED)
        val r2 = d2.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.INVALID_MTU, r2.reason)
        assertEquals(1, badMtuHandle.disconnectCloseCount.get())
    }

    @Test
    fun fatalQueueTeardownDuringDiscoveryOrReadyWrite_closesGattAndNeverReusesQueue() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        // Part 1: Timeout during service discovery triggers FATAL_TEARDOWN_REQUIRED and closes handle.
        val handle1 = FakeGattHandle(id = 1) // Never calls onServicesDiscovered -> times out.
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { handle1 },
            clockMs = { nowMs.get() },
            discoverServicesTimeoutMs = 500L,
        )
        val d1 = async { client.connect(peer) }
        runCurrent()
        handle1.callbacks.onConnectionStateChange(handle1, 0, BluetoothProfile.STATE_CONNECTED)
        advanceTimeBy(501L)
        runCurrent()

        val r1 = d1.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN, r1.reason)
        assertEquals(1, handle1.disconnectCloseCount.get())
        assertTrue(client.state.value.lastQueueRequiredTeardown)

        // Part 2: Reconnect after cooldown uses fresh queue & handle, then write timeout tears down.
        nowMs.addAndGet(120_000L)
        val handle2 = FakeGattHandle(id = 2).apply {
            onDiscoverServices = { h, cb ->
                launch { cb.onServicesDiscovered(h, 0) }
                true
            }
            onRequestMtu = { h, _, cb ->
                launch { cb.onMtuChanged(h, 247, 0) }
                true
            }
            onEnableCccd = { h, role, _, cb ->
                launch { cb.onDescriptorWrite(h, BleGattProfile.uuidForCharacteristicRole(role), BleGattProfile.CCCD_UUID, 0) }
                true
            }
            onWriteChar = { _, _, _, _ -> true } // Times out!
        }
        val client2 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { handle2 },
            clockMs = { nowMs.get() },
            operationTimeoutMs = 300L,
        )
        val d2 = async { client2.connect(peer) }
        runCurrent()
        handle2.callbacks.onConnectionStateChange(handle2, 0, BluetoothProfile.STATE_CONNECTED)
        val connected = d2.await() as BleGattConnectResult.Connected
        assertEquals(247, connected.negotiatedMtu)

        val writeAttempt = async {
            runCatching {
                connected.transport.sendCharacteristicChunk(
                    BleCharacteristicRole.DATA_RX,
                    byteArrayOf(0x01, 0x02),
                )
            }
        }
        advanceTimeBy(301L)
        runCurrent()
        assertTrue(writeAttempt.await().exceptionOrNull() is GattOperationTimeoutException)
        assertEquals(1, handle2.disconnectCloseCount.get())
        assertEquals(BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN, client2.state.value.lastDisconnectReason)
        assertTrue(client2.state.value.lastQueueRequiredTeardown)
    }

    @Test
    fun staleCallbacksFromPriorConnectionAfterReconnect_areCompletelyIgnored() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery, address = "11:22:33:44:55:66")

        val handle1 = FakeGattHandle(id = 1)
        val handle2 = FakeGattHandle(id = 2) // Waits until handle2's explicit callback fires.
        val backend = FakeGattBackend { attempt -> if (attempt == 1) handle1 else handle2 }
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = backend,
            clockMs = { nowMs.get() },
        )

        val conn1 = async { client.connect(peer) }
        runCurrent()
        client.disconnect("Simulated drop before reconnect")
        assertTrue(conn1.await() is BleGattConnectResult.Failed)
        assertEquals(1, handle1.disconnectCloseCount.get())

        val conn2 = async { client.connect(peer) }
        runCurrent()
        handle2.callbacks.onConnectionStateChange(handle2, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertEquals(BleGattClientConnectionState.DISCOVERING_SERVICES, client.state.value.connectionState)

        // Late callbacks from old handle1 (same peer MAC!) must NOT advance or close connection 2!
        handle1.callbacks.onServicesDiscovered(handle1, 0)
        handle1.callbacks.onConnectionStateChange(handle1, 133, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertEquals(BleGattClientConnectionState.DISCOVERING_SERVICES, client.state.value.connectionState)
        assertEquals(0, handle2.disconnectCloseCount.get())

        // Now complete connection 2 normally on handle2.
        handle2.callbacks.onServicesDiscovered(handle2, 0)
        runCurrent()
        handle2.callbacks.onMtuChanged(handle2, 512, 0)
        runCurrent()
        handle2.callbacks.onDescriptorWrite(handle2, BleProtocolConstants.CHAR_PEER_AUTH_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()
        handle2.callbacks.onDescriptorWrite(handle2, BleProtocolConstants.CHAR_INVENTORY_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()
        handle2.callbacks.onDescriptorWrite(handle2, BleProtocolConstants.CHAR_DATA_TX_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()
        handle2.callbacks.onDescriptorWrite(handle2, BleProtocolConstants.CHAR_TRANSFER_ACK_UUID, BleGattProfile.CCCD_UUID, 0)
        runCurrent()

        val result2 = conn2.await() as BleGattConnectResult.Connected
        assertEquals(2L, result2.connectionGeneration)
        assertEquals(512, result2.negotiatedMtu)
    }

    @Test
    fun bluetoothOffPermissionRevocationAndShutdown_cleanUpActiveConnectionSafely() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)

        // 1. Bluetooth turned off during connecting.
        val h1 = FakeGattHandle(id = 1)
        val c1 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h1 },
            clockMs = { nowMs.get() },
        )
        val d1 = async { c1.connect(peer) }
        runCurrent()
        c1.onSystemStateChanged(readySystemState(bluetoothEnabled = false))
        assertEquals(BleGattDisconnectReason.BLUETOOTH_DISABLED, (d1.await() as BleGattConnectResult.Failed).reason)
        assertEquals(1, h1.disconnectCloseCount.get())

        // 2. Permission revoked during connecting.
        val h2 = FakeGattHandle(id = 2)
        val c2 = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { h2 },
            clockMs = { nowMs.get() },
        )
        val d2 = async { c2.connect(peer) }
        runCurrent()
        c2.onSystemStateChanged(readySystemState(canConnect = false))
        assertEquals(BleGattDisconnectReason.PERMISSION_REVOKED, (d2.await() as BleGattConnectResult.Failed).reason)
        assertEquals(1, h2.disconnectCloseCount.get())

        // 3. Shutdown rejects future connect() attempts.
        c2.shutdown()
        assertEquals(BleGattDisconnectReason.SHUTDOWN, (c2.connect(peer) as BleGattConnectResult.Failed).reason)
    }

    @Test
    fun unsolicitedNotificationBeforeReady_triggersProtocolViolationCleanup() = runTest {
        val nowMs = AtomicLong(1_000L)
        val discovery = PeerDiscoveryManager(clockMs = { nowMs.get() })
        val peer = discoverEligiblePeer(discovery)
        val handle = FakeGattHandle(id = 1)
        val client = BleGattClient(
            systemStateProvider = { readySystemState() },
            peerDiscoveryManager = discovery,
            backend = FakeGattBackend { handle },
            clockMs = { nowMs.get() },
        )

        val d = async { client.connect(peer) }
        runCurrent()
        handle.callbacks.onConnectionStateChange(handle, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()

        // Premature notification during DISCOVERING_SERVICES must abort and close GATT.
        handle.callbacks.onCharacteristicChanged(
            handle,
            BleProtocolConstants.CHAR_INVENTORY_UUID,
            byteArrayOf(0x01, 0x02),
        )
        val res = d.await() as BleGattConnectResult.Failed
        assertEquals(BleGattDisconnectReason.PROTOCOL_VIOLATION, res.reason)
        assertEquals(1, handle.disconnectCloseCount.get())
    }
}
