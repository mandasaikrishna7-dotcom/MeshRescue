package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleGattServerTest {

    data class RecordedResponse(
        val deviceToken: Any,
        val requestId: Int,
        val status: Int,
        val offset: Int,
        val value: ByteArray?,
    )

    data class RecordedNotification(
        val deviceToken: Any,
        val role: BleCharacteristicRole,
        val confirm: Boolean,
        val value: ByteArray,
    )

    private class FakeGattServerHandle(
        val id: Int,
        var onAddService: ((FakeGattServerHandle, BleGattServerBackendCallbacks) -> Boolean)? = null,
        var onNotify: ((FakeGattServerHandle, Any, BleCharacteristicRole, Boolean, ByteArray, BleGattServerBackendCallbacks) -> Boolean)? = null,
    ) : BleGattServerHandle {
        lateinit var callbacks: BleGattServerBackendCallbacks
        val addServiceCalls = AtomicInteger(0)
        val clearAndCloseCount = AtomicInteger(0)
        val cancelledDevices = CopyOnWriteArrayList<Any>()
        val sentResponses = CopyOnWriteArrayList<RecordedResponse>()
        val sentNotifications = CopyOnWriteArrayList<RecordedNotification>()

        override fun addPrimaryMeshRescueService(): Boolean {
            addServiceCalls.incrementAndGet()
            return onAddService?.invoke(this, callbacks) ?: true
        }

        override fun sendResponse(
            deviceToken: Any,
            requestId: Int,
            status: Int,
            offset: Int,
            value: ByteArray?,
        ): Boolean {
            sentResponses.add(RecordedResponse(deviceToken, requestId, status, offset, value?.copyOf()))
            return true
        }

        override fun notifyCharacteristicChanged(
            deviceToken: Any,
            role: BleCharacteristicRole,
            confirm: Boolean,
            value: ByteArray,
        ): Boolean {
            sentNotifications.add(RecordedNotification(deviceToken, role, confirm, value.copyOf()))
            return onNotify?.invoke(this, deviceToken, role, confirm, value.copyOf(), callbacks) ?: true
        }

        override fun cancelConnection(deviceToken: Any) {
            cancelledDevices.add(deviceToken)
        }

        override fun clearServicesAndClose() {
            clearAndCloseCount.incrementAndGet()
        }
    }

    private class FakeGattServerBackend(
        private val onBeforeReturn: ((attempt: Int, handle: FakeGattServerHandle, cb: BleGattServerBackendCallbacks) -> Unit)? = null,
        private val handleFactory: (attempt: Int) -> FakeGattServerHandle? = { attempt -> FakeGattServerHandle(attempt) },
    ) : BleGattServerBackend {
        val openCalls = AtomicInteger(0)
        val createdHandles = CopyOnWriteArrayList<FakeGattServerHandle>()

        override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle? {
            val attempt = openCalls.incrementAndGet()
            val handle = handleFactory(attempt) ?: return null
            handle.callbacks = callbacks
            createdHandles.add(handle)
            onBeforeReturn?.invoke(attempt, handle, callbacks)
            return handle
        }
    }

    private fun readySystemState(
        bluetoothEnabled: Boolean = true,
        canConnect: Boolean = true,
        hasBleFeature: Boolean = true,
        gattServerState: GattServerSupportState = GattServerSupportState.SUPPORTED,
    ): BleSystemState = BleSystemState(
        adapterState = if (bluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF,
        permissionStatus = BlePermissionPolicy.evaluate(
            sdkInt = 34,
            isBluetoothEnabled = bluetoothEnabled,
            isLocationEnabled = true,
            isPermissionGranted = { perm ->
                when (perm) {
                    android.Manifest.permission.BLUETOOTH_CONNECT -> canConnect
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
                hasLeAdvertiser = hasBleFeature && bluetoothEnabled,
                isMultipleAdvertisementSupported = true,
                gattServerSupportState = gattServerState,
            ),
        ),
    )

    private suspend fun startServerSuccessfully(
        scope: CoroutineScope,
        systemStateProvider: () -> BleSystemState = { readySystemState() },
        listener: BleGattServerListener? = null,
        maxClients: Int = BleProtocolConstants.MAX_CONCURRENT_INCOMING_GATT,
        notificationTimeoutMs: Long = 5_000L,
        onNotify: ((FakeGattServerHandle, Any, BleCharacteristicRole, Boolean, ByteArray, BleGattServerBackendCallbacks) -> Boolean)? = null,
    ): Triple<BleGattServer, FakeGattServerHandle, BleGattServerStartResult.Started> {
        val handle = FakeGattServerHandle(id = 1, onNotify = onNotify).apply {
            onAddService = { h, cb ->
                scope.launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
        }
        val server = BleGattServer(
            systemStateProvider = systemStateProvider,
            backend = FakeGattServerBackend { handle },
            listener = listener,
            maxConnectedClients = maxClients,
            notificationTimeoutMs = notificationTimeoutMs,
        )
        val started = server.start() as BleGattServerStartResult.Started
        return Triple(server, handle, started)
    }

    @Test
    fun startLifecycle_waitsForOnServiceAddedAndPreventsDuplicateStart() = runTest {
        val handle = FakeGattServerHandle(id = 1)
        val server = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { handle },
        )

        val states = mutableListOf<BleGattServerLifecycleState>()
        val collectJob = launch { server.state.collect { states.add(it.lifecycleState) } }

        val startJob = async { server.start() }
        runCurrent()
        assertEquals(BleGattServerLifecycleState.STARTING, server.state.value.lifecycleState)
        assertFalse(server.state.value.isRunning)

        // Duplicate start while STARTING must be rejected without opening a second server.
        val dupWhileStarting = server.start()
        assertTrue(dupWhileStarting is BleGattServerStartResult.AlreadyActive)
        assertEquals(1, handle.addServiceCalls.get())

        handle.callbacks.onServiceAdded(handle, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID)
        val result = startJob.await()
        assertTrue(result is BleGattServerStartResult.Started)
        assertEquals(BleGattServerLifecycleState.RUNNING, server.state.value.lifecycleState)
        assertTrue(server.state.value.isRunning)

        // Duplicate start while RUNNING must also return AlreadyActive.
        assertTrue(server.start() is BleGattServerStartResult.AlreadyActive)

        assertTrue(states.contains(BleGattServerLifecycleState.STOPPED))
        assertTrue(states.contains(BleGattServerLifecycleState.STARTING))
        assertTrue(states.contains(BleGattServerLifecycleState.RUNNING))

        server.stop()
        assertEquals(BleGattServerLifecycleState.STOPPED, server.state.value.lifecycleState)
        assertEquals(1, handle.clearAndCloseCount.get())
        collectJob.cancel()
    }

    @Test
    fun serviceRegistrationFailureAndTimeout_closeServerCleanlyWithoutPartialState() = runTest {
        // Case 1: onServiceAdded returns GATT_FAILURE.
        val failHandle = FakeGattServerHandle(id = 1).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_FAILURE, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
        }
        val s1 = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { failHandle },
        )
        val r1 = s1.start() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.SERVICE_REGISTRATION_FAILED, r1.reason)
        assertEquals(1, failHandle.clearAndCloseCount.get())
        assertEquals(BleGattServerLifecycleState.STOPPED, s1.state.value.lifecycleState)

        // Case 2: onServiceAdded times out -> closes server cleanly and leaves STOPPED.
        val timeoutHandle = FakeGattServerHandle(id = 2)
        val s2 = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { timeoutHandle },
            serviceAddTimeoutMs = 400L,
        )
        val d2 = async { s2.start() }
        runCurrent()
        advanceTimeBy(401L)
        runCurrent()
        val r2 = d2.await() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.SERVICE_REGISTRATION_TIMEOUT, r2.reason)
        assertEquals(1, timeoutHandle.clearAndCloseCount.get())
        assertEquals(BleGattServerLifecycleState.STOPPED, s2.state.value.lifecycleState)
    }

    @Test
    fun restartAndStaleCallbackRejection_oldHandleCallbacksNeverAffectNewServerGeneration() = runTest {
        val h1 = FakeGattServerHandle(id = 1).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
        }
        val h2 = FakeGattServerHandle(id = 2).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
        }
        val backend = FakeGattServerBackend(handleFactory = { attempt -> if (attempt == 1) h1 else h2 })
        val server = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = backend,
        )

        val gen1 = (server.start() as BleGattServerStartResult.Started).serverGeneration
        assertEquals(1L, gen1)
        h1.callbacks.onConnectionStateChange(h1, "dev-1", "AA:BB:CC:DD:EE:01", 0, BluetoothProfile.STATE_CONNECTED)
        assertEquals(1, server.activeClientCount())

        server.stop(BleGattServerStopReason.RESTARTED, "Restarting")
        assertEquals(0, server.activeClientCount())
        assertEquals(1, h1.clearAndCloseCount.get())

        val gen2 = (server.start() as BleGattServerStartResult.Started).serverGeneration
        assertEquals(2L, gen2)

        // Late callbacks bound to old h1 MUST NOT mutate or connect clients on gen2.
        h1.callbacks.onConnectionStateChange(h1, "dev-stale", "FF:EE:DD:CC:BB:AA", 0, BluetoothProfile.STATE_CONNECTED)
        h1.callbacks.onMtuChanged(h1, "dev-1", "AA:BB:CC:DD:EE:01", 512)
        h1.callbacks.onCharacteristicWriteRequest(
            handle = h1,
            deviceToken = "dev-1",
            deviceAddress = "AA:BB:CC:DD:EE:01",
            requestId = 1,
            serviceUuid = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
            characteristicUuid = BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false,
            responseNeeded = true,
            offset = 0,
            value = byteArrayOf(1, 2, 3),
        )
        assertEquals(0, server.activeClientCount())
        assertTrue(h2.sentResponses.isEmpty())
    }

    @Test
    fun readWriteValidation_checksServiceCharPermissionsOffsetsWriteTypeAndPayloadLengths() = runTest {
        val inboundChunks = CopyOnWriteArrayList<Pair<BleCharacteristicRole, ByteArray>>()
        val connectedClients = CopyOnWriteArrayList<BleGattServerClientConnection>()
        val listener = object : BleGattServerListener {
            override fun onClientConnected(client: BleGattServerClientConnection) {
                connectedClients.add(client)
                client.attachInboundSink(
                    object : BleGattInboundSink {
                        override fun onIncomingChunk(
                            characteristicRole: BleCharacteristicRole,
                            chunkBytes: ByteArray,
                        ): Boolean {
                            inboundChunks.add(characteristicRole to chunkBytes)
                            return true
                        }

                        override fun onLinkClosed(reason: String) = Unit
                    },
                )
            }
        }

        val (server, handle, _) = startServerSuccessfully(scope = this, listener = listener)
        val devToken = "client-token-1"
        val devAddr = "11:22:33:44:55:01"
        handle.callbacks.onConnectionStateChange(handle, devToken, devAddr, 0, BluetoothProfile.STATE_CONNECTED)
        assertEquals(1, connectedClients.size)

        // 1. Reading unreadable characteristics (PEER_AUTH / DATA_RX) -> GATT_READ_NOT_PERMITTED.
        handle.callbacks.onCharacteristicReadRequest(
            handle, devToken, devAddr, 10, 0,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
        )
        assertEquals(BluetoothGatt.GATT_READ_NOT_PERMITTED, handle.sentResponses.last().status)

        // Reading readable characteristic (INVENTORY) with non-zero offset -> GATT_INVALID_OFFSET.
        handle.callbacks.onCharacteristicReadRequest(
            handle, devToken, devAddr, 11, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_INVENTORY_UUID,
        )
        assertEquals(BluetoothGatt.GATT_INVALID_OFFSET, handle.sentResponses.last().status)

        // Valid read of INVENTORY at offset 0 returns GATT_SUCCESS + empty defensive array.
        handle.callbacks.onCharacteristicReadRequest(
            handle, devToken, devAddr, 12, 0,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_INVENTORY_UUID,
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        assertArrayEquals(ByteArray(0), handle.sentResponses.last().value)

        // 2. Writing read-only DATA_TX -> GATT_WRITE_NOT_PERMITTED.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 20,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(1, 2),
        )
        assertEquals(BluetoothGatt.GATT_WRITE_NOT_PERMITTED, handle.sentResponses.last().status)

        // 3. Unknown characteristic UUID or wrong service UUID -> GATT_REQUEST_NOT_SUPPORTED.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 21,
            UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"), BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(1, 2),
        )
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, handle.sentResponses.last().status)

        // 4. Prepared write or non-zero offset rejected; onExecuteWrite(true) rejected.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 22,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = true, responseNeeded = true, offset = 0, value = byteArrayOf(1, 2),
        )
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, handle.sentResponses.last().status)

        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 23,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 2, value = byteArrayOf(1, 2),
        )
        assertEquals(BluetoothGatt.GATT_INVALID_OFFSET, handle.sentResponses.last().status)

        handle.callbacks.onExecuteWrite(handle, devToken, devAddr, 24, execute = true)
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, handle.sentResponses.last().status)

        // 5. Empty payload or oversized payload (> MTU 23 - 3 = 20 bytes) -> GATT_INVALID_ATTRIBUTE_LENGTH.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 25,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = ByteArray(0),
        )
        assertEquals(BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, handle.sentResponses.last().status)

        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 26,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = ByteArray(21),
        )
        assertEquals(BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, handle.sentResponses.last().status)

        // 6. Write Without Response (responseNeeded = false) must NOT forward to inbound sink.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 27,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = false, offset = 0, value = byteArrayOf(9, 9),
        )
        assertTrue(inboundChunks.isEmpty())

        // 7. Valid 20-byte write forwards defensive copy and succeeds.
        val validPayload = ByteArray(20) { it.toByte() }
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devToken, devAddr, 28,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = validPayload,
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        assertEquals(1, inboundChunks.size)
        assertEquals(BleCharacteristicRole.PEER_AUTH, inboundChunks[0].first)
        assertArrayEquals(validPayload, inboundChunks[0].second)
        server.stop()
    }

    @Test
    fun cccdValidation_enforcesAllowedSubscriptionModesOffsetsLengthsAndUnsubscribe() = runTest {
        val (server, handle, _) = startServerSuccessfully(scope = this)
        val devToken = "client-cccd"
        val devAddr = "11:22:33:44:55:02"
        handle.callbacks.onConnectionStateChange(handle, devToken, devAddr, 0, BluetoothProfile.STATE_CONNECTED)
        val client = server.getClientConnection(devAddr)!!

        // 1. DATA_RX has no CCCD -> GATT_REQUEST_NOT_SUPPORTED.
        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x02, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, handle.sentResponses.last().status)

        // 2. PEER_AUTH supports INDICATE only -> ENABLE_NOTIFICATION [0x01, 0x00] rejected.
        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 2,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, handle.sentResponses.last().status)
        assertFalse(client.isSubscribed(BleCharacteristicRole.PEER_AUTH))

        // 3. Invalid bitmask [0x03, 0x00], wrong length, or non-zero offset rejected.
        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 3,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x03, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, handle.sentResponses.last().status)

        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 4,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01),
        )
        assertEquals(BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, handle.sentResponses.last().status)

        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 5,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 1,
            value = byteArrayOf(0x01, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_INVALID_OFFSET, handle.sentResponses.last().status)

        // 4. DATA_TX accepts NOTIFICATION [0x01, 0x00], PEER_AUTH accepts INDICATION [0x02, 0x00].
        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 6,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        assertEquals(BleGattSubscriptionMode.NOTIFICATION, client.subscriptionMode(BleCharacteristicRole.DATA_TX))

        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 7,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x02, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        assertEquals(BleGattSubscriptionMode.INDICATION, client.subscriptionMode(BleCharacteristicRole.PEER_AUTH))

        // Descriptor read returns client's own subscription bytes.
        handle.callbacks.onDescriptorReadRequest(
            handle, devToken, devAddr, 8, 0,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID, BleGattProfile.CCCD_UUID,
        )
        assertArrayEquals(byteArrayOf(0x01, 0x00), handle.sentResponses.last().value)

        // 5. Unsubscribe [0x00, 0x00] clears subscription.
        handle.callbacks.onDescriptorWriteRequest(
            handle, devToken, devAddr, 9,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x00, 0x00),
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        assertNull(client.subscriptionMode(BleCharacteristicRole.DATA_TX))
        server.stop()
    }

    @Test
    fun multipleClients_isolateSubscriptionsMtuInboundSinksAndNotificationSerialization() = runTest {
        val currentInFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val devA = "dev-A"
        val addrA = "AA:00:00:00:00:01"
        val devB = "dev-B"
        val addrB = "AA:00:00:00:00:02"
        val devC = "dev-C"
        val addrC = "AA:00:00:00:00:03"
        val addressByToken = mapOf(devA to addrA, devB to addrB)

        val isolatedHandle = FakeGattServerHandle(id = 99).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
            onNotify = { h, token, _, _, _, cb ->
                val inFlight = currentInFlight.incrementAndGet()
                maxInFlight.updateAndGet { prev -> maxOf(prev, inFlight) }
                launch {
                    delay(5L)
                    currentInFlight.decrementAndGet()
                    cb.onNotificationSent(h, token, addressByToken.getValue(token as String), BluetoothGatt.GATT_SUCCESS)
                }
                true
            }
        }
        val multiServer = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { isolatedHandle },
            maxConnectedClients = 2,
        )
        assertTrue(multiServer.start() is BleGattServerStartResult.Started)

        isolatedHandle.callbacks.onConnectionStateChange(isolatedHandle, devA, addrA, 0, BluetoothProfile.STATE_CONNECTED)
        isolatedHandle.callbacks.onConnectionStateChange(isolatedHandle, devB, addrB, 0, BluetoothProfile.STATE_CONNECTED)
        // Third client beyond maxConnectedClients=2 is rejected cleanly.
        isolatedHandle.callbacks.onConnectionStateChange(isolatedHandle, devC, addrC, 0, BluetoothProfile.STATE_CONNECTED)
        assertEquals(listOf<Any>(devC), isolatedHandle.cancelledDevices)
        assertEquals(2, multiServer.activeClientCount())

        val clientA = multiServer.getClientConnection(addrA)!!
        val clientB = multiServer.getClientConnection(addrB)!!

        // Attach distinct inbound sinks and confirm Client A / Client B data stays strictly isolated.
        val sinkAChunks = CopyOnWriteArrayList<Pair<BleCharacteristicRole, ByteArray>>()
        val sinkAClosed = CopyOnWriteArrayList<String>()
        val sinkBChunks = CopyOnWriteArrayList<Pair<BleCharacteristicRole, ByteArray>>()
        val sinkBClosed = CopyOnWriteArrayList<String>()
        assertTrue(
            clientA.attachInboundSink(
                object : BleGattInboundSink {
                    override fun onIncomingChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ): Boolean {
                        sinkAChunks.add(characteristicRole to chunkBytes)
                        return true
                    }

                    override fun onLinkClosed(reason: String) {
                        sinkAClosed.add(reason)
                    }
                },
            ),
        )
        assertTrue(
            clientB.attachInboundSink(
                object : BleGattInboundSink {
                    override fun onIncomingChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ): Boolean {
                        sinkBChunks.add(characteristicRole to chunkBytes)
                        return true
                    }

                    override fun onLinkClosed(reason: String) {
                        sinkBClosed.add(reason)
                    }
                },
            ),
        )

        val payloadForA = byteArrayOf(0x0A, 0x0B, 0x0C)
        val payloadForB = byteArrayOf(0x1A, 0x1B, 0x1C)
        isolatedHandle.callbacks.onCharacteristicWriteRequest(
            isolatedHandle, devA, addrA, 100,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = payloadForA,
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, isolatedHandle.sentResponses.last().status)
        isolatedHandle.callbacks.onCharacteristicWriteRequest(
            isolatedHandle, devB, addrB, 101,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_INVENTORY_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = payloadForB,
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, isolatedHandle.sentResponses.last().status)
        assertEquals(1, sinkAChunks.size)
        assertEquals(BleCharacteristicRole.DATA_RX, sinkAChunks[0].first)
        assertArrayEquals(payloadForA, sinkAChunks[0].second)
        assertEquals(1, sinkBChunks.size)
        assertEquals(BleCharacteristicRole.INVENTORY, sinkBChunks[0].first)
        assertArrayEquals(payloadForB, sinkBChunks[0].second)

        // Independent MTU per client.
        isolatedHandle.callbacks.onMtuChanged(isolatedHandle, devA, addrA, 247)
        isolatedHandle.callbacks.onMtuChanged(isolatedHandle, devB, addrB, 64)
        assertEquals(247, clientA.attMtu)
        assertEquals(64, clientB.attMtu)

        // Client A subscribes to PEER_AUTH (INDICATE) and DATA_TX (INDICATE);
        // Client B subscribes ONLY to DATA_TX (NOTIFY).
        isolatedHandle.callbacks.onDescriptorWriteRequest(
            isolatedHandle, devA, addrA, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x02, 0x00),
        )
        isolatedHandle.callbacks.onDescriptorWriteRequest(
            isolatedHandle, devA, addrA, 2,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x02, 0x00),
        )
        isolatedHandle.callbacks.onDescriptorWriteRequest(
            isolatedHandle, devB, addrB, 3,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )

        // Client B MUST NOT receive PEER_AUTH notification because Client B did not subscribe.
        try {
            clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.PEER_AUTH, byteArrayOf(1, 2))
            fail("Expected IllegalStateException for unsubscribed Client B")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        assertFalse(clientB.isSubscribed(BleCharacteristicRole.PEER_AUTH))

        // Concurrent sends from Client A (INDICATE) and Client B (NOTIFY) serialize 1-in-flight!
        currentInFlight.set(0)
        maxInFlight.set(0)
        val sends = listOf(
            async { clientA.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(1, 1)) },
            async { clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(2, 2)) },
            async { clientA.transport.sendCharacteristicChunk(BleCharacteristicRole.PEER_AUTH, byteArrayOf(3, 3)) },
            async { clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(4, 4)) },
        )
        sends.awaitAll()

        assertEquals(1, maxInFlight.get())
        assertEquals(4, isolatedHandle.sentNotifications.size)
        assertTrue(isolatedHandle.sentNotifications.filter { it.deviceToken == devA }.all { it.confirm })
        assertTrue(isolatedHandle.sentNotifications.filter { it.deviceToken == devB }.all { !it.confirm })
        multiServer.stop()
    }

    @Test
    fun notificationFailureTimeoutBluetoothOffAndPermissionRevoked_cleanUpWithoutLeavingStaleState() = runTest {
        val btOn = AtomicBoolean(true)
        val permOk = AtomicBoolean(true)
        var notifyStatus = BluetoothGatt.GATT_FAILURE

        // 1. Async notification failure status propagates without killing unrelated connected client.
        val failOnceHandle = FakeGattServerHandle(id = 1).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
            onNotify = { h, token, _, _, _, cb ->
                launch { cb.onNotificationSent(h, token, "AA:11:22:33:44:01", notifyStatus) }
                true
            }
        }
        val s1 = BleGattServer(
            systemStateProvider = { readySystemState(bluetoothEnabled = btOn.get(), canConnect = permOk.get()) },
            backend = FakeGattServerBackend { failOnceHandle },
            notificationTimeoutMs = 400L,
        )
        assertTrue(s1.start() is BleGattServerStartResult.Started)
        val dev = "dev-1"
        val addr = "AA:11:22:33:44:01"
        failOnceHandle.callbacks.onConnectionStateChange(failOnceHandle, dev, addr, 0, BluetoothProfile.STATE_CONNECTED)
        failOnceHandle.callbacks.onDescriptorWriteRequest(
            failOnceHandle, dev, addr, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x02, 0x00),
        )
        val client = s1.getClientConnection(addr)!!
        try {
            client.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x01))
            fail("Expected GattStatusException")
        } catch (err: GattStatusException) {
            assertEquals(BluetoothGatt.GATT_FAILURE, err.status)
        }
        assertTrue(s1.state.value.isRunning)

        // 2. Ambiguous notification timeout marks QUEUE_FATAL_TEARDOWN / resets server safely.
        failOnceHandle.onNotify = { _, _, _, _, _, _ -> true } // never fires onNotificationSent!
        val timeoutJob = async {
            runCatching {
                client.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x02))
            }
        }
        advanceTimeBy(401L)
        runCurrent()
        assertTrue(timeoutJob.await().exceptionOrNull() is GattOperationTimeoutException)
        assertEquals(BleGattServerLifecycleState.STOPPED, s1.state.value.lifecycleState)
        assertEquals(BleGattServerStopReason.QUEUE_FATAL_TEARDOWN, s1.state.value.lastStopReason)
        assertTrue(s1.state.value.lastQueueRequiredReset)
        assertEquals(1, failOnceHandle.clearAndCloseCount.get())
        assertEquals(0, s1.activeClientCount())

        // 3. Bluetooth disabled and permission revocation tear down cleanly.
        val (s2, h2, _) = startServerSuccessfully(scope = this, systemStateProvider = { readySystemState(btOn.get(), permOk.get()) })
        h2.callbacks.onConnectionStateChange(h2, "d2", "AA:11:22:33:44:02", 0, BluetoothProfile.STATE_CONNECTED)
        assertEquals(1, s2.activeClientCount())
        s2.onSystemStateChanged(readySystemState(bluetoothEnabled = false))
        assertEquals(BleGattServerLifecycleState.STOPPED, s2.state.value.lifecycleState)
        assertEquals(BleGattServerStopReason.BLUETOOTH_DISABLED, s2.state.value.lastStopReason)
        assertEquals(0, s2.activeClientCount())
        assertEquals(1, h2.clearAndCloseCount.get())

        val (s3, h3, _) = startServerSuccessfully(scope = this)
        h3.callbacks.onConnectionStateChange(h3, "d3", "AA:11:22:33:44:03", 0, BluetoothProfile.STATE_CONNECTED)
        s3.onSystemStateChanged(readySystemState(canConnect = false))
        assertEquals(BleGattServerStopReason.PERMISSION_REVOKED, s3.state.value.lastStopReason)
        assertEquals(0, s3.activeClientCount())
        assertEquals(1, h3.clearAndCloseCount.get())

        // 4. Shutdown prevents subsequent restart.
        s3.shutdown()
        val postShutdown = s3.start() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.SHUTDOWN, postShutdown.reason)
    }

    @Test
    fun clientDisconnectDuringInFlightNotification_forwardsCallbackAndAdvancesHealthyClientB() = runTest {
        val devA = "dev-in-flight-A"
        val addrA = "CC:00:00:00:00:01"
        val devB = "dev-healthy-B"
        val addrB = "CC:00:00:00:00:02"
        val clientAFirstNotifySent = CompletableDeferred<Unit>()
        val clientBSent = CopyOnWriteArrayList<ByteArray>()

        val handle = FakeGattServerHandle(id = 77).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
            onNotify = { h, token, _, _, value, cb ->
                if (token == devA) {
                    // Hold Client A's notification in flight without firing onNotificationSent yet.
                    clientAFirstNotifySent.complete(Unit)
                    true
                } else {
                    clientBSent.add(value.copyOf())
                    launch { cb.onNotificationSent(h, token, addrB, BluetoothGatt.GATT_SUCCESS) }
                    true
                }
            }
        }

        val disconnectedEvents = CopyOnWriteArrayList<Pair<String, BleGattDisconnectReason>>()
        val server = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { handle },
            listener = object : BleGattServerListener {
                override fun onClientConnected(client: BleGattServerClientConnection) = Unit

                override fun onClientDisconnected(
                    client: BleGattServerClientConnection,
                    reason: BleGattDisconnectReason,
                ) {
                    disconnectedEvents.add(client.deviceAddress to reason)
                }
            },
            notificationTimeoutMs = 5_000L,
        )
        assertTrue(server.start() is BleGattServerStartResult.Started)

        handle.callbacks.onConnectionStateChange(handle, devA, addrA, 0, BluetoothProfile.STATE_CONNECTED)
        handle.callbacks.onConnectionStateChange(handle, devB, addrB, 0, BluetoothProfile.STATE_CONNECTED)
        handle.callbacks.onDescriptorWriteRequest(
            handle, devA, addrA, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x02, 0x00),
        )
        handle.callbacks.onDescriptorWriteRequest(
            handle, devB, addrB, 2,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )

        val clientA = server.getClientConnection(addrA)!!
        val clientB = server.getClientConnection(addrB)!!

        // 1. Client A starts an in-flight indication; Client A #2 and Client B queue behind it.
        val clientAInFlightJob = async {
            clientA.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0xA1.toByte()))
        }
        clientAFirstNotifySent.await()
        val clientAQueuedJob = async {
            runCatching {
                clientA.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0xA2.toByte()))
            }
        }
        val clientBQueuedJob = async {
            clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0xB1.toByte()))
        }
        runCurrent()

        // 2. Client A remotely disconnects BEFORE its in-flight onNotificationSent fires.
        handle.callbacks.onConnectionStateChange(handle, devA, addrA, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(1, server.activeClientCount())
        assertNull(server.getClientConnection(addrA))
        assertNotNull(server.getClientConnection(addrB))
        assertEquals(listOf(addrA to BleGattDisconnectReason.REMOTE_DISCONNECTED), disconnectedEvents)

        // Client A's queued second op is cancelled cleanly without stalling the server.
        assertTrue(clientAQueuedJob.await().exceptionOrNull() is GattQueueClosedException)
        assertTrue(clientBSent.isEmpty())

        // 3. Stale/mismatched handle or wrong deviceToken callbacks MUST NOT advance the queue.
        val bogusHandle = FakeGattServerHandle(id = 999)
        handle.callbacks.onNotificationSent(bogusHandle, devA, addrA, BluetoothGatt.GATT_SUCCESS)
        handle.callbacks.onNotificationSent(handle, "wrong-device-token", addrA, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse(clientAInFlightJob.isCompleted)
        assertTrue(clientBSent.isEmpty())

        // 4. Legitimate late onNotificationSent for disconnected Client A MUST advance Client B!
        handle.callbacks.onNotificationSent(handle, devA, addrA, BluetoothGatt.GATT_SUCCESS)
        clientAInFlightJob.await()
        clientBQueuedJob.await()

        assertEquals(1, clientBSent.size)
        assertArrayEquals(byteArrayOf(0xB1.toByte()), clientBSent[0])
        assertTrue(server.state.value.isRunning)
        assertEquals(1, server.activeClientCount())
        server.stop()
    }

    @Test
    fun remoteDisconnectClientA_leavesHealthyClientBInteractive() = runTest {
        val devA = "dev-disc-A"
        val addrA = "DD:00:00:00:00:01"
        val devB = "dev-stay-B"
        val addrB = "DD:00:00:00:00:02"
        val sinkAClosed = CopyOnWriteArrayList<String>()
        val sinkBClosed = CopyOnWriteArrayList<String>()
        val sinkBChunks = CopyOnWriteArrayList<ByteArray>()

        val handle = FakeGattServerHandle(id = 88).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
            onNotify = { h, token, _, _, _, cb ->
                launch { cb.onNotificationSent(h, token, addrB, BluetoothGatt.GATT_SUCCESS) }
                true
            }
        }
        val disconnected = CopyOnWriteArrayList<Pair<String, BleGattDisconnectReason>>()
        val server = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { handle },
            listener = object : BleGattServerListener {
                override fun onClientConnected(client: BleGattServerClientConnection) = Unit

                override fun onClientDisconnected(
                    client: BleGattServerClientConnection,
                    reason: BleGattDisconnectReason,
                ) {
                    disconnected.add(client.deviceAddress to reason)
                }
            },
        )
        assertTrue(server.start() is BleGattServerStartResult.Started)

        handle.callbacks.onConnectionStateChange(handle, devA, addrA, 0, BluetoothProfile.STATE_CONNECTED)
        handle.callbacks.onConnectionStateChange(handle, devB, addrB, 0, BluetoothProfile.STATE_CONNECTED)
        val clientA = server.getClientConnection(addrA)!!
        val clientB = server.getClientConnection(addrB)!!
        clientA.attachInboundSink(
            object : BleGattInboundSink {
                override fun onIncomingChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray) = true
                override fun onLinkClosed(reason: String) {
                    sinkAClosed.add(reason)
                }
            },
        )
        clientB.attachInboundSink(
            object : BleGattInboundSink {
                override fun onIncomingChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray): Boolean {
                    sinkBChunks.add(chunkBytes)
                    return true
                }

                override fun onLinkClosed(reason: String) {
                    sinkBClosed.add(reason)
                }
            },
        )

        handle.callbacks.onDescriptorWriteRequest(
            handle, devB, addrB, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )

        handle.callbacks.onConnectionStateChange(handle, devA, addrA, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(1, sinkAClosed.size)
        assertTrue(sinkBClosed.isEmpty())
        assertEquals(listOf(addrA to BleGattDisconnectReason.REMOTE_DISCONNECTED), disconnected)
        assertEquals(1, server.activeClientCount())

        // Client B continues inbound writes and outbound notifications unaffected.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, devB, addrB, 2,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(0x55),
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        assertEquals(1, sinkBChunks.size)
        clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x66))
        assertEquals(1, handle.sentNotifications.size)
        server.stop()
    }

    @Test
    fun inboundSinkMissingOrRejecting_returnsGattFailureAndInvalidOrOversizedMtuHandledSafely() = runTest {
        val disconnected = CopyOnWriteArrayList<Pair<String, BleGattDisconnectReason>>()
        val closedSinks = CopyOnWriteArrayList<String>()
        val (server, handle, _) = startServerSuccessfully(
            scope = this,
            listener = object : BleGattServerListener {
                override fun onClientConnected(client: BleGattServerClientConnection) = Unit

                override fun onClientDisconnected(
                    client: BleGattServerClientConnection,
                    reason: BleGattDisconnectReason,
                ) {
                    disconnected.add(client.deviceAddress to reason)
                }
            },
        )
        val dev1 = "dev-mtu-1"
        val addr1 = "EE:00:00:00:00:01"
        handle.callbacks.onConnectionStateChange(handle, dev1, addr1, 0, BluetoothProfile.STATE_CONNECTED)

        // 1. Write before any inbound sink is attached -> GATT_FAILURE.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, dev1, addr1, 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(0x01),
        )
        assertEquals(BluetoothGatt.GATT_FAILURE, handle.sentResponses.last().status)

        // 2. Sink returning false -> GATT_FAILURE; MTU > 512 clamped to 512 (max payload 509).
        val client1 = server.getClientConnection(addr1)!!
        val returnFalse = AtomicBoolean(true)
        assertTrue(
            client1.attachInboundSink(
                object : BleGattInboundSink {
                    override fun onIncomingChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ): Boolean = !returnFalse.get()

                    override fun onLinkClosed(reason: String) {
                        closedSinks.add(reason)
                    }
                },
            ),
        )
        handle.callbacks.onCharacteristicWriteRequest(
            handle, dev1, addr1, 2,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(0x02),
        )
        assertEquals(BluetoothGatt.GATT_FAILURE, handle.sentResponses.last().status)

        returnFalse.set(false)
        handle.callbacks.onMtuChanged(handle, dev1, addr1, 600)
        assertEquals(BleProtocolConstants.ATT_PREFERRED_MTU, client1.attMtu)

        // 509-byte payload succeeds under clamped MTU 512; 510-byte payload fails with GATT_INVALID_ATTRIBUTE_LENGTH.
        handle.callbacks.onCharacteristicWriteRequest(
            handle, dev1, addr1, 3,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = ByteArray(509),
        )
        assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)

        handle.callbacks.onCharacteristicWriteRequest(
            handle, dev1, addr1, 4,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = ByteArray(510),
        )
        assertEquals(BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, handle.sentResponses.last().status)

        // 3. MTU below 23 disconnects client with INVALID_MTU and cancels platform connection.
        handle.callbacks.onMtuChanged(handle, dev1, addr1, 22)
        assertEquals(0, server.activeClientCount())
        assertEquals(listOf<Any>(dev1), handle.cancelledDevices)
        assertEquals(1, closedSinks.size)
        assertEquals(listOf(addr1 to BleGattDisconnectReason.INVALID_MTU), disconnected)
        server.stop()
    }

    @Test
    fun addServiceFalse_securityExceptions_andStartingAbortCases_cleanUpDeterministically() = runTest {
        // 1. addPrimaryMeshRescueService returning false.
        val addFalseHandle = FakeGattServerHandle(id = 10).apply {
            onAddService = { _, _ -> false }
        }
        val s1 = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { addFalseHandle },
        )
        val r1 = s1.start() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.SERVICE_REGISTRATION_FAILED, r1.reason)
        assertEquals(1, addFalseHandle.clearAndCloseCount.get())
        assertEquals(BleGattServerLifecycleState.STOPPED, s1.state.value.lifecycleState)

        // 2. SecurityException in openServer.
        val sOpenSec = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = object : BleGattServerBackend {
                override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle? {
                    throw SecurityException("Missing BLUETOOTH_CONNECT")
                }
            },
        )
        val rOpenSec = sOpenSec.start() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.PERMISSION_REVOKED, rOpenSec.reason)

        // 3. SecurityException in addPrimaryMeshRescueService.
        val addSecHandle = FakeGattServerHandle(id = 11).apply {
            onAddService = { _, _ -> throw SecurityException("Revoked during addService") }
        }
        val sAddSec = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { addSecHandle },
        )
        val rAddSec = sAddSec.start() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.PERMISSION_REVOKED, rAddSec.reason)
        assertEquals(1, addSecHandle.clearAndCloseCount.get())

        // 4. SecurityException in notifyCharacteristicChanged stops server with PERMISSION_REVOKED.
        val (sNotifySec, notifySecHandle, _) = startServerSuccessfully(
            scope = this,
            onNotify = { _, _, _, _, _, _ -> throw SecurityException("Revoked before notify") },
        )
        notifySecHandle.callbacks.onConnectionStateChange(notifySecHandle, "d-sec", "AA:AA:AA:AA:AA:01", 0, BluetoothProfile.STATE_CONNECTED)
        notifySecHandle.callbacks.onDescriptorWriteRequest(
            notifySecHandle, "d-sec", "AA:AA:AA:AA:AA:01", 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )
        val notifyClient = sNotifySec.getClientConnection("AA:AA:AA:AA:AA:01")!!
        val notifyOutcome = runCatching {
            notifyClient.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x07))
        }
        assertTrue(notifyOutcome.exceptionOrNull()?.cause is SecurityException)
        assertEquals(BleGattServerStopReason.PERMISSION_REVOKED, sNotifySec.state.value.lastStopReason)
        assertEquals(BleGattServerLifecycleState.STOPPED, sNotifySec.state.value.lifecycleState)
        assertEquals(1, notifySecHandle.clearAndCloseCount.get())

        // 5. Bluetooth OFF during STARTING.
        val btOffStartingHandle = FakeGattServerHandle(id = 12)
        val sBtOff = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { btOffStartingHandle },
        )
        val btOffJob = async { sBtOff.start() }
        runCurrent()
        assertEquals(BleGattServerLifecycleState.STARTING, sBtOff.state.value.lifecycleState)
        sBtOff.onSystemStateChanged(readySystemState(bluetoothEnabled = false))
        val btOffResult = btOffJob.await() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.BLUETOOTH_DISABLED, btOffResult.reason)
        assertEquals(1, btOffStartingHandle.clearAndCloseCount.get())
        assertEquals(BleGattServerLifecycleState.STOPPED, sBtOff.state.value.lifecycleState)

        // 6. Permission revoked during STARTING.
        val permStartingHandle = FakeGattServerHandle(id = 13)
        val sPermOff = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { permStartingHandle },
        )
        val permOffJob = async { sPermOff.start() }
        runCurrent()
        assertEquals(BleGattServerLifecycleState.STARTING, sPermOff.state.value.lifecycleState)
        sPermOff.onSystemStateChanged(readySystemState(canConnect = false))
        val permOffResult = permOffJob.await() as BleGattServerStartResult.Failed
        assertEquals(BleGattServerStopReason.PERMISSION_REVOKED, permOffResult.reason)
        assertEquals(1, permStartingHandle.clearAndCloseCount.get())
        assertEquals(BleGattServerLifecycleState.STOPPED, sPermOff.state.value.lifecycleState)
    }

    @Test
    fun staleCallbacksAfterShutdownWrongHandleRejectionAndCancellationDuringStarting_failSafely() = runTest {
        // 1. Cancellation during STARTING closes handle and leaves server reusable.
        val cancelHandle = FakeGattServerHandle(id = 20)
        val restartHandle = FakeGattServerHandle(id = 21).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
        }
        val cancelServer = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend(handleFactory = { attempt -> if (attempt == 1) cancelHandle else restartHandle }),
        )
        val startJob = async { cancelServer.start() }
        runCurrent()
        assertEquals(BleGattServerLifecycleState.STARTING, cancelServer.state.value.lifecycleState)
        startJob.cancel()
        try {
            startJob.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertEquals(1, cancelHandle.clearAndCloseCount.get())
        assertEquals(BleGattServerLifecycleState.STOPPED, cancelServer.state.value.lifecycleState)
        assertTrue(cancelServer.start() is BleGattServerStartResult.Started)

        // 2. Mismatched handle on read/write/descriptor fallback rejection paths never sends response.
        val mismatchedHandle = FakeGattServerHandle(id = 22)
        restartHandle.callbacks.onCharacteristicWriteRequest(
            mismatchedHandle, "dev-x", "AA:BB:CC:DD:00:01", 1,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(0x01),
        )
        restartHandle.callbacks.onDescriptorWriteRequest(
            mismatchedHandle, "dev-x", "AA:BB:CC:DD:00:01", 2,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )
        restartHandle.callbacks.onCharacteristicReadRequest(
            mismatchedHandle, "dev-x", "AA:BB:CC:DD:00:01", 3, 0,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_INVENTORY_UUID,
        )
        assertTrue(mismatchedHandle.sentResponses.isEmpty())

        // 3. Stale callbacks after shutdown() without restart are completely ignored.
        cancelServer.shutdown()
        assertEquals(1, restartHandle.clearAndCloseCount.get())
        val responsesBefore = restartHandle.sentResponses.size
        restartHandle.callbacks.onServiceAdded(restartHandle, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID)
        restartHandle.callbacks.onConnectionStateChange(restartHandle, "dev-late", "FF:00:00:00:00:01", 0, BluetoothProfile.STATE_CONNECTED)
        restartHandle.callbacks.onMtuChanged(restartHandle, "dev-late", "FF:00:00:00:00:01", 512)
        restartHandle.callbacks.onCharacteristicReadRequest(
            restartHandle, "dev-late", "FF:00:00:00:00:01", 10, 0,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_INVENTORY_UUID,
        )
        restartHandle.callbacks.onCharacteristicWriteRequest(
            restartHandle, "dev-late", "FF:00:00:00:00:01", 11,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_RX_UUID,
            preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(0x01),
        )
        restartHandle.callbacks.onDescriptorReadRequest(
            restartHandle, "dev-late", "FF:00:00:00:00:01", 12, 0,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID, BleGattProfile.CCCD_UUID,
        )
        restartHandle.callbacks.onDescriptorWriteRequest(
            restartHandle, "dev-late", "FF:00:00:00:00:01", 13,
            BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
            BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
            value = byteArrayOf(0x01, 0x00),
        )
        restartHandle.callbacks.onExecuteWrite(restartHandle, "dev-late", "FF:00:00:00:00:01", 14, execute = true)
        restartHandle.callbacks.onNotificationSent(restartHandle, "dev-late", "FF:00:00:00:00:01", BluetoothGatt.GATT_SUCCESS)
        assertEquals(responsesBefore, restartHandle.sentResponses.size)
        assertEquals(0, cancelServer.activeClientCount())
        assertEquals(BleGattServerLifecycleState.STOPPED, cancelServer.state.value.lifecycleState)
    }

    @Test
    fun attachSession_completesFullHandshakeAndMessageSyncAndClosesOnDisconnect() = runTest(StandardTestDispatcher()) {
        val clientRepo = TestMeshQueueRepository()
        val serverRepo = TestMeshQueueRepository()
        val clientSigner = SoftwareEcdsaMessageSigner()
        val serverSigner = SoftwareEcdsaMessageSigner()
        val clock = AtomicLong(1_735_300_000_000L)
        val clientRouter = MeshRouter(
            queueRepository = clientRepo,
            signer = clientSigner,
            wallClockProvider = { clock.get() },
            elapsedRealtimeProvider = { 10_000L },
        )
        val serverRouter = MeshRouter(
            queueRepository = serverRepo,
            signer = serverSigner,
            wallClockProvider = { clock.get() },
            elapsedRealtimeProvider = { 10_000L },
        )

        val uuidGen = UuidV7Generator()
        val msgId = uuidGen.nextId()
        val reqId = uuidGen.nextId()
        val emergencyReq = EmergencyRequest(
            id = reqId,
            category = EmergencyCategory.MEDICAL,
            severity = EmergencySeverity.CRITICAL,
            affectedPeople = 1,
            locationNote = "North Bridge",
            details = "Need urgent medical evacuation via BleGattServer",
            status = EmergencyStatus.SAVED_LOCALLY,
            createdAtEpochMs = clock.get(),
            updatedAtEpochMs = clock.get(),
            originDeviceId = clientSigner.deviceId,
            meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
        )
        val envelope = EnvelopeSecurityProcessor().createSignedEnvelope(
            messageId = msgId,
            correlationRequestId = reqId,
            senderRole = UserRole.CITIZEN,
            messageType = MessageType.SOS_ALERT,
            priority = MessagePriority.CRITICAL,
            originCreatedAtEpochMs = clock.get(),
            initialTtlSeconds = 3_600L,
            maxHops = 5,
            sequenceNumber = 1L,
            payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(emergencyReq),
            signer = clientSigner,
        )
        clientRepo.requests[reqId] = emergencyReq
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(envelope, clock.get(), 10_000L, OutboxState.PENDING))

        val clientAddress = "AA:BB:CC:DD:EE:99"
        val clientToken = "peer-client-token"
        lateinit var clientSession: BleGattSession
        val attachedServerSession = CompletableDeferred<BleGattSession>()
        val handle = FakeGattServerHandle(id = 300).apply {
            onAddService = { h, cb ->
                launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                true
            }
            onNotify = { h, token, role, _, value, cb ->
                val delivered = value.copyOf()
                launch {
                    clientSession.onIncomingChunk(role, delivered)
                    cb.onNotificationSent(h, token, clientAddress, BluetoothGatt.GATT_SUCCESS)
                }
                true
            }
        }
        val gattServer = BleGattServer(
            systemStateProvider = { readySystemState() },
            backend = FakeGattServerBackend { handle },
            listener = object : BleGattServerListener {
                override fun onClientConnected(client: BleGattServerClientConnection) = Unit

                override fun onClientMtuChanged(client: BleGattServerClientConnection, attMtu: Int) {
                    if (attMtu == 247 && !attachedServerSession.isCompleted) {
                        val session = BleGattSession(
                            linkTransport = client.transport,
                            identitySigner = serverSigner,
                            syncAdapter = BleInventorySyncAdapter(
                                meshRouter = serverRouter,
                                localDeviceId = serverSigner.deviceId,
                                isMessageAlreadyKnown = { id -> serverRepo.isDuplicateMessage(id) },
                            ),
                            coroutineScope = this@runTest,
                            clockMs = { clock.get() },
                        )
                        assertTrue(client.attachSession(session, this@runTest))
                        attachedServerSession.complete(session)
                    }
                }
            },
        )
        assertTrue(gattServer.start() is BleGattServerStartResult.Started)

        handle.callbacks.onConnectionStateChange(handle, clientToken, clientAddress, 0, BluetoothProfile.STATE_CONNECTED)
        handle.callbacks.onMtuChanged(handle, clientToken, clientAddress, 247)
        for ((reqIdCounter, spec) in listOf(
            BleProtocolConstants.CHAR_PEER_AUTH_UUID to byteArrayOf(0x02, 0x00),
            BleProtocolConstants.CHAR_INVENTORY_UUID to byteArrayOf(0x02, 0x00),
            BleProtocolConstants.CHAR_DATA_TX_UUID to byteArrayOf(0x01, 0x00),
            BleProtocolConstants.CHAR_TRANSFER_ACK_UUID to byteArrayOf(0x02, 0x00),
        ).withIndex()) {
            handle.callbacks.onDescriptorWriteRequest(
                handle, clientToken, clientAddress, reqIdCounter + 1,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, spec.first,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = spec.second,
            )
            assertEquals(BluetoothGatt.GATT_SUCCESS, handle.sentResponses.last().status)
        }

        val serverSession = attachedServerSession.await()
        assertTrue(serverSession.start())
        var writeReqId = 100
        clientSession = BleGattSession(
            linkTransport = object : BleGattLinkTransport {
                override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
                override val attMtu: Int = 247

                override suspend fun sendCharacteristicChunk(
                    characteristicRole: BleCharacteristicRole,
                    chunkBytes: ByteArray,
                ) {
                    handle.callbacks.onCharacteristicWriteRequest(
                        handle = handle,
                        deviceToken = clientToken,
                        deviceAddress = clientAddress,
                        requestId = ++writeReqId,
                        serviceUuid = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
                        characteristicUuid = BleGattProfile.uuidForCharacteristicRole(characteristicRole),
                        preparedWrite = false,
                        responseNeeded = true,
                        offset = 0,
                        value = chunkBytes.copyOf(),
                    )
                }

                override suspend fun closeLink(reason: String) = Unit
            },
            identitySigner = clientSigner,
            syncAdapter = BleInventorySyncAdapter(
                meshRouter = clientRouter,
                localDeviceId = clientSigner.deviceId,
                isMessageAlreadyKnown = { id -> clientRepo.isDuplicateMessage(id) },
            ),
            coroutineScope = this,
            clockMs = { clock.get() },
        )

        assertTrue(clientSession.start())
        runCurrent()

        assertEquals(serverSigner.deviceId, clientSession.awaitAuthenticated())
        assertEquals(clientSigner.deviceId, serverSession.awaitAuthenticated())

        val syncJobs = listOf(
            async { clientSession.synchronizeInventoryAndTransfer() },
            async { serverSession.synchronizeInventoryAndTransfer() },
        )
        runCurrent()
        advanceTimeBy(300L)
        runCurrent()
        syncJobs.awaitAll()

        assertTrue(serverRepo.seen.containsKey(msgId))
        assertTrue(serverRepo.requests.containsKey(reqId))

        // Remote disconnect closes the attached server session via attachSession's onLinkClosed bridge.
        handle.callbacks.onConnectionStateChange(handle, clientToken, clientAddress, 0, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertEquals(BleSessionState.CLOSED, serverSession.snapshot.value.state)

        clientSession.close(BleSessionCloseCategory.COMPLETED, "Done")
        runCurrent()
        assertEquals(BleSessionState.CLOSED, clientSession.snapshot.value.state)
        gattServer.stop()
    }

    @Test
    fun attachSessionDisconnectDuringInFlightNotification_closesSessionWithoutTearingDownHealthyClientB() =
        runTest(StandardTestDispatcher()) {
            val devA = "dev-session-A"
            val addrA = "F1:00:00:00:00:01"
            val devB = "dev-healthy-B"
            val addrB = "F1:00:00:00:00:02"

            val clientRepo = TestMeshQueueRepository()
            val serverRepo = TestMeshQueueRepository()
            val clientSigner = SoftwareEcdsaMessageSigner()
            val serverSigner = SoftwareEcdsaMessageSigner()
            val clock = AtomicLong(1_735_300_000_000L)
            val clientRouter = MeshRouter(
                queueRepository = clientRepo,
                signer = clientSigner,
                wallClockProvider = { clock.get() },
                elapsedRealtimeProvider = { 10_000L },
            )
            val serverRouter = MeshRouter(
                queueRepository = serverRepo,
                signer = serverSigner,
                wallClockProvider = { clock.get() },
                elapsedRealtimeProvider = { 10_000L },
            )

            val clientANotifyStarted = CompletableDeferred<Unit>()
            val clientBSentPayloads = CopyOnWriteArrayList<ByteArray>()
            val handle = FakeGattServerHandle(id = 400).apply {
                onAddService = { h, cb ->
                    launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                    true
                }
                onNotify = { h, token, _, _, value, cb ->
                    if (token == devA) {
                        // Keep Client A's notification in flight without delivering onNotificationSent yet.
                        if (!clientANotifyStarted.isCompleted) {
                            clientANotifyStarted.complete(Unit)
                        }
                        true
                    } else {
                        clientBSentPayloads.add(value.copyOf())
                        launch { cb.onNotificationSent(h, token, addrB, BluetoothGatt.GATT_SUCCESS) }
                        true
                    }
                }
            }

            val server = BleGattServer(
                systemStateProvider = { readySystemState() },
                backend = FakeGattServerBackend { handle },
                maxConnectedClients = 2,
                notificationTimeoutMs = 5_000L,
            )
            assertTrue(server.start() is BleGattServerStartResult.Started)

            handle.callbacks.onConnectionStateChange(handle, devA, addrA, 0, BluetoothProfile.STATE_CONNECTED)
            handle.callbacks.onConnectionStateChange(handle, devB, addrB, 0, BluetoothProfile.STATE_CONNECTED)
            handle.callbacks.onMtuChanged(handle, devA, addrA, 247)
            handle.callbacks.onMtuChanged(handle, devB, addrB, 247)
            for ((idx, spec) in listOf(
                BleProtocolConstants.CHAR_PEER_AUTH_UUID to byteArrayOf(0x02, 0x00),
                BleProtocolConstants.CHAR_INVENTORY_UUID to byteArrayOf(0x02, 0x00),
                BleProtocolConstants.CHAR_DATA_TX_UUID to byteArrayOf(0x01, 0x00),
                BleProtocolConstants.CHAR_TRANSFER_ACK_UUID to byteArrayOf(0x02, 0x00),
            ).withIndex()) {
                handle.callbacks.onDescriptorWriteRequest(
                    handle, devA, addrA, idx + 1,
                    BleProtocolConstants.MESHRESCUE_SERVICE_UUID, spec.first,
                    BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                    value = spec.second,
                )
            }
            handle.callbacks.onDescriptorWriteRequest(
                handle, devB, addrB, 10,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x02, 0x00),
            )

            val clientA = server.getClientConnection(addrA)!!
            val clientB = server.getClientConnection(addrB)!!
            val sessionA = BleGattSession(
                linkTransport = clientA.transport,
                identitySigner = serverSigner,
                syncAdapter = BleInventorySyncAdapter(
                    meshRouter = serverRouter,
                    localDeviceId = serverSigner.deviceId,
                    isMessageAlreadyKnown = { id -> serverRepo.isDuplicateMessage(id) },
                ),
                coroutineScope = this,
                clockMs = { clock.get() },
            )
            assertTrue(clientA.attachSession(sessionA, this))
            assertTrue(sessionA.start())

            var writeSeq = 0
            val clientPeerSession = BleGattSession(
                linkTransport = object : BleGattLinkTransport {
                    override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
                    override val attMtu: Int = 247

                    override suspend fun sendCharacteristicChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ) {
                        handle.callbacks.onCharacteristicWriteRequest(
                            handle = handle,
                            deviceToken = devA,
                            deviceAddress = addrA,
                            requestId = ++writeSeq,
                            serviceUuid = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
                            characteristicUuid = BleGattProfile.uuidForCharacteristicRole(characteristicRole),
                            preparedWrite = false,
                            responseNeeded = true,
                            offset = 0,
                            value = chunkBytes.copyOf(),
                        )
                    }

                    override suspend fun closeLink(reason: String) = Unit
                },
                identitySigner = clientSigner,
                syncAdapter = BleInventorySyncAdapter(
                    meshRouter = clientRouter,
                    localDeviceId = clientSigner.deviceId,
                    isMessageAlreadyKnown = { id -> clientRepo.isDuplicateMessage(id) },
                ),
                coroutineScope = this,
                clockMs = { clock.get() },
            )
            assertTrue(clientPeerSession.start())

            // Wait until Client A's attached session initiates HELLO_CHALLENGE outbound notification.
            runCurrent()
            clientANotifyStarted.await()

            // Client B queues an outbound notification behind Client A's in-flight notification.
            val clientBSendJob = async {
                clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x42, 0x43))
            }
            runCurrent()
            assertTrue(clientBSentPayloads.isEmpty())

            // Client A disconnects BEFORE onNotificationSent; attachSession closes & cancels sessionA.
            handle.callbacks.onConnectionStateChange(handle, devA, addrA, 0, BluetoothProfile.STATE_DISCONNECTED)
            runCurrent()

            assertEquals(BleSessionState.CLOSED, sessionA.snapshot.value.state)
            assertTrue(server.state.value.isRunning)
            assertFalse(server.state.value.lastQueueRequiredReset)
            assertEquals(1, server.activeClientCount())
            assertNotNull(server.getClientConnection(addrB))

            // Delivering Client A's late onNotificationSent completes A cleanly & advances Client B!
            handle.callbacks.onNotificationSent(handle, devA, addrA, BluetoothGatt.GATT_SUCCESS)
            runCurrent()
            clientBSendJob.await()

            assertEquals(1, clientBSentPayloads.size)
            assertArrayEquals(byteArrayOf(0x42, 0x43), clientBSentPayloads[0])
            assertTrue(server.state.value.isRunning)
            assertFalse(server.state.value.lastQueueRequiredReset)
            assertEquals(1, server.activeClientCount())

            clientPeerSession.close(BleSessionCloseCategory.COMPLETED, "Cleanup")
            runCurrent()
            server.stop()
        }

    @Test
    fun inFlightServerNotification_shutdownAbortsImmediately_andTimeoutStillTriggersFailClosedTeardown() =
        runTest(StandardTestDispatcher()) {
            // 1. Server shutdown immediately aborts an in-flight notification waiter without waiting for timeout.
            val handle1 = FakeGattServerHandle(id = 501).apply {
                onAddService = { h, cb ->
                    launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                    true
                }
            }
            val server1 = BleGattServer(
                systemStateProvider = { readySystemState() },
                backend = FakeGattServerBackend { handle1 },
                notificationTimeoutMs = 5_000L,
            )
            assertTrue(server1.start() is BleGattServerStartResult.Started)
            handle1.callbacks.onConnectionStateChange(handle1, "d1", "F2:00:00:00:00:01", 0, BluetoothProfile.STATE_CONNECTED)
            handle1.callbacks.onDescriptorWriteRequest(
                handle1, "d1", "F2:00:00:00:00:01", 1,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00),
            )
            val c1 = server1.getClientConnection("F2:00:00:00:00:01")!!
            val send1 = async {
                runCatching {
                    c1.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x01))
                }
            }
            runCurrent()
            assertEquals(1, handle1.sentNotifications.size)
            assertFalse(send1.isCompleted)

            // Shutdown at t = 0 (far below 5,000ms) must abort send1 immediately.
            server1.shutdown()
            runCurrent()
            assertTrue(send1.isCompleted)
            assertTrue(send1.await().exceptionOrNull() is GattQueueClosedException)
            assertEquals(BleGattServerStopReason.SHUTDOWN, server1.state.value.lastStopReason)

            // 2. Notification timeout triggers fail-closed QUEUE_FATAL_TEARDOWN even after attached session closed.
            val serverRepo = TestMeshQueueRepository()
            val clientRepo = TestMeshQueueRepository()
            val serverSigner = SoftwareEcdsaMessageSigner()
            val clientSigner = SoftwareEcdsaMessageSigner()
            val clock = AtomicLong(1_735_300_000_000L)
            val notifyStarted = CompletableDeferred<Unit>()
            val handle2 = FakeGattServerHandle(id = 502).apply {
                onAddService = { h, cb ->
                    launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                    true
                }
                onNotify = { _, _, _, _, _, _ ->
                    if (!notifyStarted.isCompleted) notifyStarted.complete(Unit)
                    true // Never fires onNotificationSent!
                }
            }
            val server2 = BleGattServer(
                systemStateProvider = { readySystemState() },
                backend = FakeGattServerBackend { handle2 },
                notificationTimeoutMs = 400L,
            )
            assertTrue(server2.start() is BleGattServerStartResult.Started)
            val dev2 = "d2"
            val addr2 = "F2:00:00:00:00:02"
            handle2.callbacks.onConnectionStateChange(handle2, dev2, addr2, 0, BluetoothProfile.STATE_CONNECTED)
            handle2.callbacks.onMtuChanged(handle2, dev2, addr2, 247)
            handle2.callbacks.onDescriptorWriteRequest(
                handle2, dev2, addr2, 2,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x02, 0x00),
            )
            val c2 = server2.getClientConnection(addr2)!!
            val session2 = BleGattSession(
                linkTransport = c2.transport,
                identitySigner = serverSigner,
                syncAdapter = BleInventorySyncAdapter(
                    MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { 10_000L }),
                    serverSigner.deviceId,
                ),
                coroutineScope = this,
                clockMs = { clock.get() },
            )
            assertTrue(c2.attachSession(session2, this))
            assertTrue(session2.start())
            var w2 = 0
            val peer2 = BleGattSession(
                linkTransport = object : BleGattLinkTransport {
                    override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
                    override val attMtu: Int = 247
                    override suspend fun sendCharacteristicChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray) {
                        handle2.callbacks.onCharacteristicWriteRequest(
                            handle2, dev2, addr2, ++w2, BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
                            BleGattProfile.uuidForCharacteristicRole(characteristicRole),
                            preparedWrite = false, responseNeeded = true, offset = 0, value = chunkBytes.copyOf(),
                        )
                    }
                    override suspend fun closeLink(reason: String) = Unit
                },
                identitySigner = clientSigner,
                syncAdapter = BleInventorySyncAdapter(
                    MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { 10_000L }),
                    clientSigner.deviceId,
                ),
                coroutineScope = this,
                clockMs = { clock.get() },
            )
            assertTrue(peer2.start())
            runCurrent()
            notifyStarted.await()

            handle2.callbacks.onConnectionStateChange(handle2, dev2, addr2, 0, BluetoothProfile.STATE_DISCONNECTED)
            runCurrent()
            assertEquals(BleSessionState.CLOSED, session2.snapshot.value.state)
            assertTrue(server2.state.value.isRunning)

            // Genuinely missing onNotificationSent must still hit notificationTimeoutMs -> QUEUE_FATAL_TEARDOWN.
            advanceTimeBy(401L)
            runCurrent()
            assertEquals(BleGattServerLifecycleState.STOPPED, server2.state.value.lifecycleState)
            assertEquals(BleGattServerStopReason.QUEUE_FATAL_TEARDOWN, server2.state.value.lastStopReason)
            assertTrue(server2.state.value.lastQueueRequiredReset)

            peer2.close(BleSessionCloseCategory.COMPLETED, "Done")
            runCurrent()
        }

    @Test
    fun cancellationBeforeNativeInitiation_doesNotStartNotification_andStaleCallbackCannotCompleteNewerServerOp() =
        runTest(StandardTestDispatcher()) {
            val h1 = FakeGattServerHandle(id = 601).apply {
                onAddService = { h, cb ->
                    launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                    true
                }
            }
            val h2 = FakeGattServerHandle(id = 602).apply {
                onAddService = { h, cb ->
                    launch { cb.onServiceAdded(h, BluetoothGatt.GATT_SUCCESS, BleProtocolConstants.MESHRESCUE_SERVICE_UUID) }
                    true
                }
            }
            val backend = FakeGattServerBackend(handleFactory = { attempt -> if (attempt == 1) h1 else h2 })
            val server = BleGattServer(
                systemStateProvider = { readySystemState() },
                backend = backend,
                maxConnectedClients = 3,
                notificationTimeoutMs = 5_000L,
            )

            // 1. Cancellation before initiation (both while queued and before calling enqueue) never invokes notify.
            assertTrue(server.start() is BleGattServerStartResult.Started)
            val addrA = "F3:00:00:00:00:01"
            val addrB = "F3:00:00:00:00:02"
            h1.callbacks.onConnectionStateChange(h1, "dev-a", addrA, 0, BluetoothProfile.STATE_CONNECTED)
            h1.callbacks.onConnectionStateChange(h1, "dev-b", addrB, 0, BluetoothProfile.STATE_CONNECTED)
            h1.callbacks.onDescriptorWriteRequest(
                h1, "dev-a", addrA, 1,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00),
            )
            h1.callbacks.onDescriptorWriteRequest(
                h1, "dev-b", addrB, 2,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00),
            )
            val clientA = server.getClientConnection(addrA)!!
            val clientB = server.getClientConnection(addrB)!!

            val sendA = async {
                clientA.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x11))
            }
            runCurrent()
            assertEquals(1, h1.sentNotifications.size)

            val cancelledQueuedB = async {
                clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x22))
            }
            runCurrent()
            cancelledQueuedB.cancel()
            runCurrent()

            // Complete A; cancelled queued B must NOT start a notification, and B remains usable afterward.
            h1.callbacks.onNotificationSent(h1, "dev-a", addrA, BluetoothGatt.GATT_SUCCESS)
            runCurrent()
            sendA.await()
            assertTrue(cancelledQueuedB.isCancelled)
            assertEquals(1, h1.sentNotifications.size)
            assertTrue(server.state.value.isRunning)

            // Already-cancelled coroutine calling sendCharacteristicChunk does not invoke notify.
            val preCancelledJob = launch {
                clientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x33))
            }
            preCancelledJob.cancel()
            runCurrent()
            assertEquals(1, h1.sentNotifications.size)

            // 2. Restart server to gen 2; stale h1 callback cannot complete gen 2 operation using same deviceToken/address.
            server.stop(BleGattServerStopReason.RESTARTED, "Restarting")
            assertTrue(server.start() is BleGattServerStartResult.Started)

            h2.callbacks.onConnectionStateChange(h2, "dev-b", addrB, 0, BluetoothProfile.STATE_CONNECTED)
            h2.callbacks.onDescriptorWriteRequest(
                h2, "dev-b", addrB, 3,
                BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x02, 0x00),
            )
            val gen2ClientB = server.getClientConnection(addrB)!!
            val gen2Send = async {
                gen2ClientB.transport.sendCharacteristicChunk(BleCharacteristicRole.DATA_TX, byteArrayOf(0x44))
            }
            runCurrent()
            assertEquals(1, h2.sentNotifications.size)

            // Stale callback from h1 handle (even with matching dev-b/addrB) AND h2 invoking with h1 must be ignored.
            h1.callbacks.onNotificationSent(h1, "dev-b", addrB, BluetoothGatt.GATT_SUCCESS)
            h2.callbacks.onNotificationSent(h1, "dev-b", addrB, BluetoothGatt.GATT_SUCCESS)
            runCurrent()
            assertFalse(gen2Send.isCompleted)

            // Genuine h2 callback completes gen 2 operation cleanly.
            h2.callbacks.onNotificationSent(h2, "dev-b", addrB, BluetoothGatt.GATT_SUCCESS)
            runCurrent()
            gen2Send.await()
            server.stop()
        }

    private class TestMeshQueueRepository : MeshQueueRepository {
        val outbox = Collections.synchronizedMap(LinkedHashMap<String, MeshOutboxRecord>())
        val seen = Collections.synchronizedMap(LinkedHashMap<String, SeenMessageRecord>())
        val requests = Collections.synchronizedMap(LinkedHashMap<String, EmergencyRequest>())
        val peerRelays = Collections.synchronizedSet(LinkedHashSet<Pair<String, String>>())
        private val outboxFlow = MutableStateFlow<List<MeshOutboxRecord>>(emptyList())

        override suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit> {
            outbox[record.messageId] = record
            outboxFlow.value = outbox.values.toList()
            return Result.success(Unit)
        }

        override suspend fun getMessagesByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxRecord> =
            outbox.values
                .filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }
                .sortedWith(compareBy<MeshOutboxRecord> { it.priority.rank }.thenBy { it.createdAtEpochMs })
                .take(limit)

        override suspend fun getAllActiveMessages(): List<MeshOutboxRecord> =
            outbox.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }

        override fun observeActiveMessages(): Flow<List<MeshOutboxRecord>> = outboxFlow

        override suspend fun isDuplicateMessage(messageId: String): Boolean = seen.containsKey(messageId)

        override suspend fun recordSeenMessage(record: SeenMessageRecord): Boolean =
            if (seen.containsKey(record.messageId)) false else {
                seen[record.messageId] = record
                true
            }

        override suspend fun recordReceivedEmergencyMessage(
            request: EmergencyRequest,
            seenRecord: SeenMessageRecord,
            forwardRecord: MeshOutboxRecord?,
        ): Result<Boolean> {
            if (seen.containsKey(seenRecord.messageId)) return Result.success(false)
            seen[seenRecord.messageId] = seenRecord
            requests[request.id] = request
            if (forwardRecord != null) {
                outbox[forwardRecord.messageId] = forwardRecord
                outboxFlow.value = outbox.values.toList()
            }
            return Result.success(true)
        }

        override suspend fun recordAcknowledgement(
            ackId: String,
            ack: DeliveryAckPayload,
            ackByDeviceId: String,
            localDeviceId: String,
            seenRecord: SeenMessageRecord,
            forwardAckRecord: MeshOutboxRecord?,
            updatedLocalDeliveryState: MeshDeliveryState?,
            confirmScope: AckConfirmationScope,
        ): Result<AckPersistenceOutcome> {
            seen[seenRecord.messageId] = seenRecord
            return Result.success(AckPersistenceOutcome(messageInserted = true, ackTupleInserted = true))
        }

        override suspend fun getAcknowledgementsForRequest(correlationRequestId: String): List<DeliveryAckRecord> =
            emptyList()

        override suspend fun markMessageExpired(
            messageId: String,
            correlationRequestId: String?,
            markEmergencyExpired: Boolean,
            nowEpochMs: Long,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun markMessageRelayedToPeer(
            messageId: String,
            peerDeviceId: String,
            correlationRequestId: String,
            updateEmergencyToRelayed: Boolean,
            nowEpochMs: Long,
        ): Result<Unit> {
            peerRelays.add(messageId to peerDeviceId)
            outbox[messageId]?.let { rec -> outbox[messageId] = rec.copy(state = OutboxState.RELAYED) }
            return Result.success(Unit)
        }

        override suspend fun hasRelayedToPeer(messageId: String, peerDeviceId: String): Boolean =
            peerRelays.contains(messageId to peerDeviceId)

        override suspend fun scheduleRetry(
            messageId: String,
            retryCount: Int,
            nextAttemptAtEpochMs: Long,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun updateTtlCheckpoint(
            messageId: String,
            remainingTtlSeconds: Long,
            hopSignature: ByteArray,
            relayerDeviceId: String,
            relayerPublicKey: ByteArray,
            checkpointElapsedMs: Long,
            checkpointWallMs: Long,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun purgeExpired(nowEpochMs: Long, outboxRetentionCutoffEpochMs: Long): Result<Int> =
            Result.success(0)
    }
}
