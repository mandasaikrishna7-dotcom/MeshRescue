package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Explicit lifecycle states for the MeshRescue Android BLE GATT Server adapter.
 *
 * Reaching [RUNNING] indicates only that `openGattServer()` and `addService()` succeeded and
 * `onServiceAdded(GATT_SUCCESS)` fired for the exact MeshRescue service. Connected clients are
 * never considered authenticated peers until [BleGattSession] completes mutual authentication.
 */
enum class BleGattServerLifecycleState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
}

/**
 * Reason the BLE GATT server stopped or failed to start.
 */
enum class BleGattServerStopReason {
    USER_STOPPED,
    RESTARTED,
    SERVICE_REGISTRATION_FAILED,
    SERVICE_REGISTRATION_TIMEOUT,
    SERVER_UNAVAILABLE,
    QUEUE_FATAL_TEARDOWN,
    BLUETOOTH_DISABLED,
    PERMISSION_REVOKED,
    SHUTDOWN,
}

/**
 * Client subscription mode enabled via the `0x2902` CCCD descriptor.
 */
enum class BleGattSubscriptionMode {
    NOTIFICATION,
    INDICATION,
}

/**
 * Snapshot of one connected remote client tracked by [BleGattServer].
 */
data class BleGattServerClientSnapshot(
    val clientConnectionId: Long,
    val deviceAddress: String,
    val attMtu: Int,
    val subscribedCharacteristics: Map<BleCharacteristicRole, BleGattSubscriptionMode>,
)

/**
 * Observable snapshot of [BleGattServer] lifecycle and connected clients.
 */
data class BleGattServerState(
    val lifecycleState: BleGattServerLifecycleState = BleGattServerLifecycleState.STOPPED,
    val serverGeneration: Long = 0L,
    val connectedClients: List<BleGattServerClientSnapshot> = emptyList(),
    val lastStopReason: BleGattServerStopReason? = null,
    val lastErrorMessage: String? = null,
    val lastQueueRequiredReset: Boolean = false,
) {
    val isRunning: Boolean
        get() = lifecycleState == BleGattServerLifecycleState.RUNNING
}

/**
 * Result of calling [BleGattServer.start].
 */
sealed interface BleGattServerStartResult {
    data class Started(
        val serverGeneration: Long,
    ) : BleGattServerStartResult

    data class AlreadyActive(
        val currentState: BleGattServerLifecycleState,
        val serverGeneration: Long,
    ) : BleGattServerStartResult

    data class Failed(
        val reason: BleGattServerStopReason,
        val message: String,
    ) : BleGattServerStartResult
}

/**
 * Optional observer hooks notified when remote GATT clients connect, subscribe, negotiate MTU, or
 * disconnect (for higher-level `BleGattSession` wiring in a future connection manager).
 */
interface BleGattServerListener {
    fun onClientConnected(client: BleGattServerClientConnection)
    fun onClientMtuChanged(client: BleGattServerClientConnection, attMtu: Int) {}
    fun onClientSubscriptionChanged(
        client: BleGattServerClientConnection,
        characteristicRole: BleCharacteristicRole,
        mode: BleGattSubscriptionMode?,
    ) {}

    fun onClientDisconnected(
        client: BleGattServerClientConnection,
        reason: BleGattDisconnectReason,
    ) {}
}

/**
 * Control and transport surface for one connected GATT client at the [BleGattServer] boundary.
 *
 * Outbound traffic uses [transport] (`BleGattLinkTransport`, role = [BleHandshakeRole.SERVER]);
 * inbound characteristic writes forward through [attachSession] / [attachInboundSink] directly into
 * [BleGattSession] without bypassing framing, handshake, or replay checks.
 */
interface BleGattServerClientConnection {
    val clientConnectionId: Long
    val serverGeneration: Long
    val deviceAddress: String
    val attMtu: Int
    val transport: BleGattLinkTransport

    fun subscriptionMode(role: BleCharacteristicRole): BleGattSubscriptionMode?
    fun isSubscribed(role: BleCharacteristicRole): Boolean
    fun attachInboundSink(sink: BleGattInboundSink): Boolean
    fun attachSession(session: BleGattSession, sessionScope: CoroutineScope): Boolean
    fun disconnectClient(reason: String = "Server disconnected client")
}

/**
 * Backend callbacks fired by an opened [BleGattServerHandle].
 */
interface BleGattServerBackendCallbacks {
    fun onServiceAdded(
        handle: BleGattServerHandle,
        status: Int,
        serviceUuid: UUID,
    )

    fun onConnectionStateChange(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        status: Int,
        newState: Int,
    )

    fun onMtuChanged(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        mtu: Int,
    )

    fun onCharacteristicReadRequest(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
        offset: Int,
        serviceUuid: UUID?,
        characteristicUuid: UUID,
    )

    fun onCharacteristicWriteRequest(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
        serviceUuid: UUID?,
        characteristicUuid: UUID,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?,
    )

    fun onDescriptorReadRequest(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
        offset: Int,
        serviceUuid: UUID?,
        characteristicUuid: UUID?,
        descriptorUuid: UUID,
    )

    fun onDescriptorWriteRequest(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
        serviceUuid: UUID?,
        characteristicUuid: UUID?,
        descriptorUuid: UUID,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?,
    )

    fun onExecuteWrite(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
        execute: Boolean,
    )

    fun onNotificationSent(
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        status: Int,
    )
}

/**
 * Per-server handle abstracting Android `BluetoothGattServer` operations for API 24-36 compatibility
 * and deterministic JVM testing.
 */
interface BleGattServerHandle {
    fun addPrimaryMeshRescueService(): Boolean
    fun sendResponse(
        deviceToken: Any,
        requestId: Int,
        status: Int,
        offset: Int,
        value: ByteArray?,
    ): Boolean

    fun notifyCharacteristicChanged(
        deviceToken: Any,
        role: BleCharacteristicRole,
        confirm: Boolean,
        value: ByteArray,
    ): Boolean

    fun cancelConnection(deviceToken: Any)
    fun clearServicesAndClose()
}

/**
 * Factory opening low-level Android `BluetoothGattServer` instances.
 */
interface BleGattServerBackend {
    fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle?
}

/**
 * Real Android `BluetoothManager.openGattServer(...)` backend compatible across API 24-36.
 */
class AndroidBleGattServerBackend(
    context: Context,
) : BleGattServerBackend {
    private val appContext = context.applicationContext

    @SuppressLint("MissingPermission")
    override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle? {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return null
        val adapter = manager.adapter ?: return null
        if (!adapter.isEnabled) {
            return null
        }

        val serverBinder = GattInstanceBinder<BluetoothGattServer>()
        val registeredService = BleGattProfile.buildPrimaryGattService()
        val handle = AndroidBleGattServerHandle(
            serverBinder = serverBinder,
            service = registeredService,
        )

        val gattServerCallback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
                if (!handle.isActiveOrOpening()) return
                val uuid = service?.uuid ?: return
                callbacks.onServiceAdded(handle, status, uuid)
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice?,
                status: Int,
                newState: Int,
            ) {
                if (!handle.isActiveOrOpening() || device == null) return
                val address = safeAddress(device) ?: return
                callbacks.onConnectionStateChange(handle, device, address, status, newState)
            }

            override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) {
                if (!handle.isActiveOrOpening() || device == null) return
                val address = safeAddress(device) ?: return
                callbacks.onMtuChanged(handle, device, address, mtu)
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice?,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic?,
            ) {
                if (!handle.isActiveOrOpening() || device == null || characteristic == null) return
                val address = safeAddress(device) ?: return
                callbacks.onCharacteristicReadRequest(
                    handle = handle,
                    deviceToken = device,
                    deviceAddress = address,
                    requestId = requestId,
                    offset = offset,
                    serviceUuid = characteristic.service?.uuid,
                    characteristicUuid = characteristic.uuid,
                )
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice?,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic?,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (!handle.isActiveOrOpening() || device == null || characteristic == null) return
                val address = safeAddress(device) ?: return
                callbacks.onCharacteristicWriteRequest(
                    handle = handle,
                    deviceToken = device,
                    deviceAddress = address,
                    requestId = requestId,
                    serviceUuid = characteristic.service?.uuid,
                    characteristicUuid = characteristic.uuid,
                    preparedWrite = preparedWrite,
                    responseNeeded = responseNeeded,
                    offset = offset,
                    value = value?.copyOf(),
                )
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice?,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor?,
            ) {
                if (!handle.isActiveOrOpening() || device == null || descriptor == null) return
                val address = safeAddress(device) ?: return
                callbacks.onDescriptorReadRequest(
                    handle = handle,
                    deviceToken = device,
                    deviceAddress = address,
                    requestId = requestId,
                    offset = offset,
                    serviceUuid = descriptor.characteristic?.service?.uuid,
                    characteristicUuid = descriptor.characteristic?.uuid,
                    descriptorUuid = descriptor.uuid,
                )
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice?,
                requestId: Int,
                descriptor: BluetoothGattDescriptor?,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (!handle.isActiveOrOpening() || device == null || descriptor == null) return
                val address = safeAddress(device) ?: return
                callbacks.onDescriptorWriteRequest(
                    handle = handle,
                    deviceToken = device,
                    deviceAddress = address,
                    requestId = requestId,
                    serviceUuid = descriptor.characteristic?.service?.uuid,
                    characteristicUuid = descriptor.characteristic?.uuid,
                    descriptorUuid = descriptor.uuid,
                    preparedWrite = preparedWrite,
                    responseNeeded = responseNeeded,
                    offset = offset,
                    value = value?.copyOf(),
                )
            }

            override fun onExecuteWrite(
                device: BluetoothDevice?,
                requestId: Int,
                execute: Boolean,
            ) {
                if (!handle.isActiveOrOpening() || device == null) return
                val address = safeAddress(device) ?: return
                callbacks.onExecuteWrite(handle, device, address, requestId, execute)
            }

            override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
                if (!handle.isActiveOrOpening() || device == null) return
                val address = safeAddress(device) ?: return
                callbacks.onNotificationSent(handle, device, address, status)
            }

            private fun safeAddress(device: BluetoothDevice): String? =
                try {
                    device.address?.takeIf { it.isNotBlank() }
                } catch (_: SecurityException) {
                    null
                }
        }

        val openedServer: BluetoothGattServer? =
            try {
                manager.openGattServer(appContext, gattServerCallback)
            } catch (sec: SecurityException) {
                handle.markOpeningFinished()
                val early = serverBinder.markClosedAndDetach()
                closeRawServerSafely(early)
                throw sec
            } catch (_: UnsupportedOperationException) {
                handle.markOpeningFinished()
                val early = serverBinder.markClosedAndDetach()
                closeRawServerSafely(early)
                return null
            }

        handle.markOpeningFinished()
        val finish = serverBinder.finishConnectCall(openedServer)
        closeRawServerSafely(finish.abandonedGattToClose)
        if (finish.activeGatt == null) {
            return null
        }
        return handle
    }

    private class AndroidBleGattServerHandle(
        private val serverBinder: GattInstanceBinder<BluetoothGattServer>,
        private val service: BluetoothGattService,
    ) : BleGattServerHandle {

        @Volatile
        private var opening: Boolean = true

        fun markOpeningFinished() {
            opening = false
        }

        fun isActiveOrOpening(): Boolean = opening || serverBinder.currentOrNull() != null

        @SuppressLint("MissingPermission")
        override fun addPrimaryMeshRescueService(): Boolean {
            val server = serverBinder.currentOrNull() ?: return false
            return server.addService(service)
        }

        @SuppressLint("MissingPermission")
        override fun sendResponse(
            deviceToken: Any,
            requestId: Int,
            status: Int,
            offset: Int,
            value: ByteArray?,
        ): Boolean {
            val server = serverBinder.currentOrNull() ?: return false
            val device = deviceToken as? BluetoothDevice ?: return false
            val payload = value?.copyOf()
            return try {
                server.sendResponse(device, requestId, status, offset, payload)
            } catch (_: SecurityException) {
                false
            }
        }

        @SuppressLint("MissingPermission")
        override fun notifyCharacteristicChanged(
            deviceToken: Any,
            role: BleCharacteristicRole,
            confirm: Boolean,
            value: ByteArray,
        ): Boolean {
            val server = serverBinder.currentOrNull() ?: return false
            val device = deviceToken as? BluetoothDevice ?: return false
            val characteristic = BleGattProfile.findCharacteristic(service, role) ?: return false
            return BleGattProfile.notifyCharacteristicChangedCompat(
                server = server,
                device = device,
                characteristic = characteristic,
                confirm = confirm,
                value = value,
            )
        }

        @SuppressLint("MissingPermission")
        override fun cancelConnection(deviceToken: Any) {
            val server = serverBinder.currentOrNull() ?: return
            val device = deviceToken as? BluetoothDevice ?: return
            try {
                server.cancelConnection(device)
            } catch (_: Exception) {
                // Best-effort connection cancellation.
            }
        }

        override fun clearServicesAndClose() {
            opening = false
            val server = serverBinder.markClosedAndDetach()
            closeRawServerSafely(server)
        }
    }

    companion object {
        @SuppressLint("MissingPermission")
        private fun closeRawServerSafely(server: BluetoothGattServer?) {
            if (server == null) return
            try {
                server.clearServices()
            } catch (_: Exception) {
                // Proceed to close even if permission was revoked or adapter disabled.
            }
            try {
                server.close()
            } catch (_: Exception) {
                // Best-effort cleanup of Android GATT server registration.
            }
        }
    }
}

/**
 * Android BLE GATT Server adapter hosting the MeshRescue primary GATT service ([BleGattProfile]),
 * enforcing strict request/CCCD/payload/subscription validation across multiple concurrent clients,
 * serializing server notifications/indications via [GattServerNotificationQueue], and routing
 * incoming chunks directly into [BleGattSession] without bypassing security or framing.
 */
class BleGattServer(
    private val systemStateProvider: () -> BleSystemState,
    private val backend: BleGattServerBackend,
    private val listener: BleGattServerListener? = null,
    private val maxConnectedClients: Int = BleProtocolConstants.MAX_CONCURRENT_INCOMING_GATT,
    private val serviceAddTimeoutMs: Long = BleProtocolConstants.DISCOVER_SERVICES_TIMEOUT_MS,
    private val notificationTimeoutMs: Long = GattOperationQueue.DEFAULT_OPERATION_TIMEOUT_MS,
) : AutoCloseable {

    init {
        require(maxConnectedClients >= 1) { "maxConnectedClients must be >= 1" }
        require(serviceAddTimeoutMs > 0L) { "serviceAddTimeoutMs must be > 0" }
        require(notificationTimeoutMs > 0L) { "notificationTimeoutMs must be > 0" }
    }

    /**
     * Non-reusable server identity combining monotonic [generation] and exact handle identity.
     */
    private class ServerInstanceToken(
        val generation: Long,
        val handle: BleGattServerHandle,
    )

    private class LocalRadioUnavailableException(
        val reason: BleGattServerStopReason,
        message: String,
    ) : Exception(message)

    private class ActiveServerInstance(
        val generation: Long,
        var lifecycleState: BleGattServerLifecycleState = BleGattServerLifecycleState.STARTING,
        var handle: BleGattServerHandle? = null,
        var token: ServerInstanceToken? = null,
        var notificationQueue: GattServerNotificationQueue? = null,
        var notificationRouter: GattServerCallbackRouter<Any, Any>? = null,
        var closed: Boolean = false,
        var stopReason: BleGattServerStopReason? = null,
        var stopMessage: String? = null,
        val serviceAddedDeferred: CompletableDeferred<Int> = CompletableDeferred(),
        val clientsByAddress: LinkedHashMap<String, ConnectedClient> = LinkedHashMap(),
    )

    private inner class ConnectedClient(
        val instance: ActiveServerInstance,
        override val clientConnectionId: Long,
        override val deviceAddress: String,
        val deviceToken: Any,
        override var attMtu: Int = BleProtocolConstants.ATT_MIN_MTU,
        val subscriptions: MutableMap<BleCharacteristicRole, BleGattSubscriptionMode> = LinkedHashMap(),
        var inboundSink: BleGattInboundSink? = null,
        var closed: Boolean = false,
    ) : BleGattServerClientConnection {

        override val serverGeneration: Long = instance.generation
        override val transport: BleGattLinkTransport = ServerClientLinkTransport(this)

        override fun subscriptionMode(role: BleCharacteristicRole): BleGattSubscriptionMode? =
            synchronized(stateLock) {
                if (closed || instance.closed) null else subscriptions[role]
            }

        override fun isSubscribed(role: BleCharacteristicRole): Boolean =
            subscriptionMode(role) != null

        override fun attachInboundSink(sink: BleGattInboundSink): Boolean =
            synchronized(stateLock) {
                if (closed || instance.closed || activeServer !== instance) {
                    return false
                }
                if (instance.lifecycleState != BleGattServerLifecycleState.RUNNING) {
                    return false
                }
                inboundSink = sink
                true
            }

        override fun attachSession(session: BleGattSession, sessionScope: CoroutineScope): Boolean =
            attachInboundSink(
                object : BleGattInboundSink {
                    override fun onIncomingChunk(
                        characteristicRole: BleCharacteristicRole,
                        chunkBytes: ByteArray,
                    ): Boolean = session.onIncomingChunk(characteristicRole, chunkBytes)

                    override fun onLinkClosed(reason: String) {
                        sessionScope.launch {
                            session.close(BleSessionCloseCategory.LINK_ERROR, reason)
                        }
                    }
                },
            )

        override fun disconnectClient(reason: String) {
            disconnectClientInternal(
                client = this,
                disconnectReason = BleGattDisconnectReason.CLIENT_DISCONNECTED,
                message = reason,
                cancelPlatformConnection = true,
            )
        }
    }

    private inner class ServerClientLinkTransport(
        private val client: ConnectedClient,
    ) : BleGattLinkTransport {
        override val role: BleHandshakeRole = BleHandshakeRole.SERVER
        override val attMtu: Int
            get() = synchronized(stateLock) { client.attMtu }

        override suspend fun sendCharacteristicChunk(
            characteristicRole: BleCharacteristicRole,
            chunkBytes: ByteArray,
        ) {
            currentCoroutineContext().ensureActive()
            require(characteristicRole in OUTBOUND_SERVER_ROLES) {
                "Server cannot send outbound chunk on $characteristicRole"
            }

            val instance = client.instance
            val currentMtu: Int
            val subscriptionMode: BleGattSubscriptionMode?
            val queue: GattServerNotificationQueue
            val handle: BleGattServerHandle

            synchronized(stateLock) {
                if (isShutDown || activeServer !== instance || instance.closed ||
                    instance.lifecycleState != BleGattServerLifecycleState.RUNNING
                ) {
                    throw IllegalStateException("GATT server is not RUNNING")
                }
                if (client.closed) {
                    throw IllegalStateException("GATT client ${client.deviceAddress} is disconnected")
                }
                currentMtu = client.attMtu
                subscriptionMode = client.subscriptions[characteristicRole]
                queue = instance.notificationQueue
                    ?: throw IllegalStateException("Server notification queue unavailable")
                handle = instance.handle
                    ?: throw IllegalStateException("Server handle unavailable")
            }

            val maxAttPayload = currentMtu - BleProtocolConstants.ATT_HEADER_OVERHEAD_BYTES
            require(chunkBytes.isNotEmpty() && chunkBytes.size <= maxAttPayload) {
                "Outbound chunk length ${chunkBytes.size} must be in 1..$maxAttPayload"
            }

            if (subscriptionMode == null) {
                throw IllegalStateException(
                    "Client ${client.deviceAddress} is not subscribed to $characteristicRole",
                )
            }

            val preCheckStop = checkLocalRadioStopReason()
            if (preCheckStop != null) {
                stopInstanceInternal(
                    instance = instance,
                    reason = preCheckStop,
                    message = "Local radio/permission unavailable before server notification ($preCheckStop)",
                    requiresReset = false,
                )
                throw IllegalStateException("GATT server stopped: $preCheckStop")
            }

            val confirm = subscriptionMode == BleGattSubscriptionMode.INDICATION
            val payloadCopy = chunkBytes.copyOf()
            val charUuid = BleGattProfile.uuidForCharacteristicRole(characteristicRole)

            try {
                queue.sendNotificationOrIndication(
                    deviceToken = client.deviceToken,
                    characteristicUuid = charUuid,
                    confirm = confirm,
                    timeoutMs = notificationTimeoutMs,
                ) {
                    val localStop = checkLocalRadioStopReason()
                    if (localStop != null) {
                        throw LocalRadioUnavailableException(
                            reason = localStop,
                            message = "Local BLE radio/permission unavailable ($localStop)",
                        )
                    }
                    val modeNow = synchronized(stateLock) {
                        if (isShutDown || activeServer !== instance || instance.closed ||
                            instance.lifecycleState != BleGattServerLifecycleState.RUNNING ||
                            client.closed
                        ) {
                            null
                        } else {
                            client.subscriptions[characteristicRole]
                        }
                    } ?: return@sendNotificationOrIndication false
                    val confirmNow = modeNow == BleGattSubscriptionMode.INDICATION
                    handle.notifyCharacteristicChanged(
                        deviceToken = client.deviceToken,
                        role = characteristicRole,
                        confirm = confirmNow,
                        value = payloadCopy,
                    )
                }
            } catch (ce: CancellationException) {
                if (queue.requiresConnectionTeardown()) {
                    stopInstanceInternal(
                        instance = instance,
                        reason = BleGattServerStopReason.QUEUE_FATAL_TEARDOWN,
                        message = ce.message ?: "Server notification queue requires reset",
                        requiresReset = true,
                    )
                }
                throw ce
            } catch (t: Throwable) {
                val localStop = findLocalStopReason(t)
                if (localStop != null) {
                    stopInstanceInternal(
                        instance = instance,
                        reason = localStop,
                        message = t.message ?: "Server stopped due to $localStop",
                        requiresReset = false,
                    )
                } else if (queue.requiresConnectionTeardown()) {
                    stopInstanceInternal(
                        instance = instance,
                        reason = BleGattServerStopReason.QUEUE_FATAL_TEARDOWN,
                        message = t.message ?: "Server notification queue requires reset",
                        requiresReset = true,
                    )
                }
                throw t
            }
        }

        override suspend fun closeLink(reason: String) {
            disconnectClientInternal(
                client = client,
                disconnectReason = BleGattDisconnectReason.COMPLETED,
                message = reason,
                cancelPlatformConnection = true,
            )
        }
    }

    private val stateLock = Any()
    private var isShutDown: Boolean = false
    private var nextServerGeneration: Long = 1L
    private var nextClientConnectionId: Long = 1L
    private var activeServer: ActiveServerInstance? = null

    private val _state = MutableStateFlow(BleGattServerState())
    val state: StateFlow<BleGattServerState> = _state.asStateFlow()

    /**
     * Opens a new `BluetoothGattServer`, registers the MeshRescue primary service from
     * [BleGattProfile], and suspends until `onServiceAdded` confirms success or fails/times out.
     */
    suspend fun start(): BleGattServerStartResult {
        val sys = systemStateProvider()
        val instance: ActiveServerInstance
        synchronized(stateLock) {
            if (isShutDown) {
                return BleGattServerStartResult.Failed(
                    BleGattServerStopReason.SHUTDOWN,
                    "BleGattServer is shut down",
                )
            }
            val current = activeServer
            if (current != null && !current.closed) {
                return BleGattServerStartResult.AlreadyActive(
                    currentState = current.lifecycleState,
                    serverGeneration = current.generation,
                )
            }
            when {
                !sys.isBluetoothEnabled ->
                    return BleGattServerStartResult.Failed(
                        BleGattServerStopReason.BLUETOOTH_DISABLED,
                        "Bluetooth adapter is disabled",
                    )
                !sys.capabilityStatus.hasBleFeature ||
                    !sys.capabilityStatus.hasBluetoothAdapter ||
                    sys.capabilityStatus.gattServerSupportState == GattServerSupportState.UNSUPPORTED ->
                    return BleGattServerStartResult.Failed(
                        BleGattServerStopReason.SERVER_UNAVAILABLE,
                        "BLE GATT server unsupported on this device",
                    )
                !sys.permissionStatus.canHostGattServer ->
                    return BleGattServerStartResult.Failed(
                        BleGattServerStopReason.PERMISSION_REVOKED,
                        "Missing BLE connect runtime permission for GATT server",
                    )
            }

            val gen = nextServerGeneration++
            instance = ActiveServerInstance(
                generation = gen,
                lifecycleState = BleGattServerLifecycleState.STARTING,
            )
            activeServer = instance
            publishStateLocked()
        }

        val backendCallbacks = createBackendCallbacksFor(instance)
        var securityDenied = false
        val openedHandle =
            try {
                backend.openServer(backendCallbacks)
            } catch (_: SecurityException) {
                securityDenied = true
                null
            } catch (_: Exception) {
                null
            }

        if (openedHandle == null) {
            val failReason =
                if (securityDenied) {
                    BleGattServerStopReason.PERMISSION_REVOKED
                } else {
                    checkLocalRadioStopReason() ?: BleGattServerStopReason.SERVER_UNAVAILABLE
                }
            val msg = when (failReason) {
                BleGattServerStopReason.PERMISSION_REVOKED ->
                    "BLE permission denied opening GATT server"
                BleGattServerStopReason.BLUETOOTH_DISABLED ->
                    "Bluetooth disabled opening GATT server"
                BleGattServerStopReason.SHUTDOWN ->
                    "BleGattServer shut down while opening"
                else -> "openGattServer returned null or unsupported"
            }
            return failOrReturnExistingStop(instance, failReason, msg)
        }

        val boundSuccessfully = synchronized(stateLock) {
            if (isShutDown || activeServer !== instance || instance.closed) {
                false
            } else {
                val token = ServerInstanceToken(instance.generation, openedHandle)
                val queue = GattServerNotificationQueue(
                    serverToken = token,
                    defaultTimeoutMs = notificationTimeoutMs,
                )
                val router = GattServerCallbackRouter<Any, Any>(
                    boundServer = token,
                    queue = queue,
                )
                instance.handle = openedHandle
                instance.token = token
                instance.notificationQueue = queue
                instance.notificationRouter = router
                true
            }
        }
        if (!boundSuccessfully) {
            openedHandle.clearServicesAndClose()
            return existingStopResult(instance)
        }

        try {
            val addQueued =
                try {
                    val preStop = checkLocalRadioStopReason()
                    if (preStop != null) {
                        return failOrReturnExistingStop(
                            instance,
                            preStop,
                            "Local radio/permission lost before addService",
                        )
                    }
                    openedHandle.addPrimaryMeshRescueService()
                } catch (_: SecurityException) {
                    return failOrReturnExistingStop(
                        instance,
                        BleGattServerStopReason.PERMISSION_REVOKED,
                        "SecurityException adding MeshRescue GATT service",
                    )
                }

            if (!addQueued) {
                val failReason = checkLocalRadioStopReason()
                    ?: BleGattServerStopReason.SERVICE_REGISTRATION_FAILED
                return failOrReturnExistingStop(
                    instance,
                    failReason,
                    "BluetoothGattServer.addService returned false",
                )
            }

            val addStatus = withTimeoutOrNull(serviceAddTimeoutMs) {
                instance.serviceAddedDeferred.await()
            }
            if (addStatus == null) {
                val failReason = checkLocalRadioStopReason()
                    ?: BleGattServerStopReason.SERVICE_REGISTRATION_TIMEOUT
                return failOrReturnExistingStop(
                    instance,
                    failReason,
                    "Timed out awaiting onServiceAdded after ${serviceAddTimeoutMs}ms",
                )
            }
            if (addStatus != BluetoothGatt.GATT_SUCCESS) {
                val failReason = checkLocalRadioStopReason()
                    ?: BleGattServerStopReason.SERVICE_REGISTRATION_FAILED
                return failOrReturnExistingStop(
                    instance,
                    failReason,
                    "onServiceAdded failed with status=$addStatus",
                )
            }

            synchronized(stateLock) {
                if (isShutDown || activeServer !== instance || instance.closed) {
                    return existingStopResult(instance)
                }
                instance.lifecycleState = BleGattServerLifecycleState.RUNNING
                publishStateLocked()
            }

            return BleGattServerStartResult.Started(serverGeneration = instance.generation)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                stopInstanceInternal(
                    instance = instance,
                    reason = checkLocalRadioStopReason() ?: BleGattServerStopReason.USER_STOPPED,
                    message = "GATT server start cancelled",
                    requiresReset = false,
                )
            }
            throw ce
        }
    }

    /**
     * Stops the active GATT server idempotently while keeping this [BleGattServer] instance
     * reusable for future [start] calls (incrementing `serverGeneration` on restart).
     */
    fun stop(
        reason: BleGattServerStopReason = BleGattServerStopReason.USER_STOPPED,
        message: String = "GATT server stopped",
    ) {
        val current = synchronized(stateLock) { activeServer } ?: return
        stopInstanceInternal(
            instance = current,
            reason = reason,
            message = message,
            requiresReset = false,
        )
    }

    /**
     * Permanently shuts down this [BleGattServer] and tears down any active server and clients.
     */
    fun shutdown(message: String = "BleGattServer shut down") {
        val current: ActiveServerInstance?
        synchronized(stateLock) {
            if (isShutDown) return
            isShutDown = true
            current = activeServer
        }
        if (current != null) {
            stopInstanceInternal(
                instance = current,
                reason = BleGattServerStopReason.SHUTDOWN,
                message = message,
                requiresReset = false,
            )
        } else {
            synchronized(stateLock) {
                _state.value = _state.value.copy(
                    lifecycleState = BleGattServerLifecycleState.STOPPED,
                    connectedClients = emptyList(),
                    lastStopReason = BleGattServerStopReason.SHUTDOWN,
                    lastErrorMessage = message,
                )
            }
        }
    }

    override fun close() {
        shutdown()
    }

    /**
     * Pushes refreshed OS adapter/permission state so the running server stops cleanly when
     * Bluetooth disables or `BLUETOOTH_CONNECT` is revoked.
     */
    fun onSystemStateChanged(systemState: BleSystemState) {
        val current = synchronized(stateLock) { activeServer } ?: return
        when {
            !systemState.isBluetoothEnabled ->
                stopInstanceInternal(
                    instance = current,
                    reason = BleGattServerStopReason.BLUETOOTH_DISABLED,
                    message = "Bluetooth adapter turned off",
                    requiresReset = false,
                )
            !systemState.permissionStatus.canHostGattServer ->
                stopInstanceInternal(
                    instance = current,
                    reason = BleGattServerStopReason.PERMISSION_REVOKED,
                    message = "BLE GATT server connect permission revoked",
                    requiresReset = false,
                )
        }
    }

    /**
     * Returns the connected client handle for [deviceAddress], or `null` if not connected.
     */
    fun getClientConnection(deviceAddress: String): BleGattServerClientConnection? =
        synchronized(stateLock) {
            val instance = activeServer ?: return null
            if (instance.closed) return null
            instance.clientsByAddress[deviceAddress]?.takeIf { !it.closed }
        }

    /**
     * Returns the number of currently connected remote GATT clients.
     */
    fun activeClientCount(): Int =
        synchronized(stateLock) {
            val instance = activeServer ?: return 0
            if (instance.closed) 0 else instance.clientsByAddress.size
        }

    private fun createBackendCallbacksFor(
        instance: ActiveServerInstance,
    ): BleGattServerBackendCallbacks =
        object : BleGattServerBackendCallbacks {
            override fun onServiceAdded(
                handle: BleGattServerHandle,
                status: Int,
                serviceUuid: UUID,
            ) {
                val valid = synchronized(stateLock) {
                    activeServer === instance &&
                        !instance.closed &&
                        instance.lifecycleState == BleGattServerLifecycleState.STARTING &&
                        (instance.handle == null || instance.handle === handle)
                }
                if (!valid) return

                if (serviceUuid != BleProtocolConstants.MESHRESCUE_SERVICE_UUID) {
                    if (!instance.serviceAddedDeferred.isCompleted) {
                        instance.serviceAddedDeferred.complete(BluetoothGatt.GATT_FAILURE)
                    }
                    return
                }
                if (!instance.serviceAddedDeferred.isCompleted) {
                    instance.serviceAddedDeferred.complete(status)
                }
            }

            override fun onConnectionStateChange(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                status: Int,
                newState: Int,
            ) {
                if (!isRunningMatchingHandle(instance, handle)) return
                if (deviceAddress.isBlank()) return

                if (newState == BluetoothProfile.STATE_CONNECTED &&
                    status == BluetoothGatt.GATT_SUCCESS
                ) {
                    var replacedClient: ConnectedClient? = null
                    var rejectedAtCapacity = false
                    var newClient: ConnectedClient? = null

                    synchronized(stateLock) {
                        if (!isRunningMatchingHandleLocked(instance, handle)) return
                        val existing = instance.clientsByAddress.remove(deviceAddress)
                        if (existing != null) {
                            existing.closed = true
                            replacedClient = existing
                        }
                        if (instance.clientsByAddress.size >= maxConnectedClients) {
                            rejectedAtCapacity = true
                        } else {
                            val created = ConnectedClient(
                                instance = instance,
                                clientConnectionId = nextClientConnectionId++,
                                deviceAddress = deviceAddress,
                                deviceToken = deviceToken,
                            )
                            instance.clientsByAddress[deviceAddress] = created
                            newClient = created
                        }
                        publishStateLocked()
                    }

                    replacedClient?.let { old ->
                        instance.notificationQueue?.cancelPendingForDevice(
                            old.deviceToken,
                            "Client reconnected",
                        )
                        notifySinkClosedSafe(old.inboundSink, "Client reconnected")
                        notifyListenerDisconnectedSafe(old, BleGattDisconnectReason.REMOTE_DISCONNECTED)
                    }

                    if (rejectedAtCapacity) {
                        handle.cancelConnection(deviceToken)
                        return
                    }

                    newClient?.let { created ->
                        try {
                            listener?.onClientConnected(created)
                        } catch (_: Exception) {
                            // Isolate listener errors from Binder thread.
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED ||
                    status != BluetoothGatt.GATT_SUCCESS
                ) {
                    val disconnected = synchronized(stateLock) {
                        if (activeServer !== instance || instance.closed) return
                        val c = instance.clientsByAddress.remove(deviceAddress) ?: return
                        c.closed = true
                        publishStateLocked()
                        c
                    }
                    instance.notificationQueue?.cancelPendingForDevice(
                        disconnected.deviceToken,
                        "Remote GATT client disconnected (status=$status)",
                    )
                    notifySinkClosedSafe(
                        disconnected.inboundSink,
                        "Remote GATT client disconnected (status=$status)",
                    )
                    notifyListenerDisconnectedSafe(
                        disconnected,
                        BleGattDisconnectReason.REMOTE_DISCONNECTED,
                    )
                }
            }

            override fun onMtuChanged(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                mtu: Int,
            ) {
                if (!isRunningMatchingHandle(instance, handle)) return
                if (mtu < BleProtocolConstants.ATT_MIN_MTU) {
                    val clientToDrop = synchronized(stateLock) {
                        if (!isRunningMatchingHandleLocked(instance, handle)) null
                        else instance.clientsByAddress[deviceAddress]?.takeIf { !it.closed }
                    }
                    if (clientToDrop != null) {
                        disconnectClientInternal(
                            client = clientToDrop,
                            disconnectReason = BleGattDisconnectReason.INVALID_MTU,
                            message = "Client negotiated invalid ATT MTU $mtu (< ${BleProtocolConstants.ATT_MIN_MTU})",
                            cancelPlatformConnection = true,
                        )
                    }
                    return
                }
                val settledMtu = minOf(mtu, BleProtocolConstants.ATT_PREFERRED_MTU)
                val updatedClient = synchronized(stateLock) {
                    if (!isRunningMatchingHandleLocked(instance, handle)) return
                    val client = instance.clientsByAddress[deviceAddress] ?: return
                    if (client.closed) return
                    client.attMtu = settledMtu
                    publishStateLocked()
                    client
                }
                try {
                    listener?.onClientMtuChanged(updatedClient, settledMtu)
                } catch (_: Exception) {
                    // Isolate listener errors.
                }
            }

            override fun onCharacteristicReadRequest(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                requestId: Int,
                offset: Int,
                serviceUuid: UUID?,
                characteristicUuid: UUID,
            ) {
                val client = getRunningClientOrRejectRead(
                    instance = instance,
                    handle = handle,
                    deviceToken = deviceToken,
                    deviceAddress = deviceAddress,
                    requestId = requestId,
                ) ?: return

                if (serviceUuid != null && serviceUuid != BleProtocolConstants.MESHRESCUE_SERVICE_UUID) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return
                }
                val role = BleGattProfile.characteristicRoleForUuid(characteristicUuid)
                if (role == null) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return
                }
                val spec = BleGattProfile.specForRole(role)
                if ((spec.permissions and BluetoothGattCharacteristic.PERMISSION_READ) == 0) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
                    return
                }
                if (offset != 0) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_INVALID_OFFSET, 0, null)
                    return
                }
                // Return fresh empty payload rather than exposing any shared cached value across clients.
                if (client.closed) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return
                }
                handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
            }

            override fun onCharacteristicWriteRequest(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                requestId: Int,
                serviceUuid: UUID?,
                characteristicUuid: UUID,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                val client = findRunningClientOrSendFailure(
                    instance = instance,
                    handle = handle,
                    deviceToken = deviceToken,
                    deviceAddress = deviceAddress,
                    requestId = requestId,
                    responseNeeded = responseNeeded,
                ) ?: return

                if (serviceUuid != null && serviceUuid != BleProtocolConstants.MESHRESCUE_SERVICE_UUID) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                    return
                }
                val role = BleGattProfile.characteristicRoleForUuid(characteristicUuid)
                if (role == null) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                    return
                }
                val spec = BleGattProfile.specForRole(role)
                val writable = (spec.permissions and BluetoothGattCharacteristic.PERMISSION_WRITE) != 0 &&
                    (spec.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                if (!writable) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_WRITE_NOT_PERMITTED)
                    return
                }
                if (!responseNeeded) {
                    // MeshRescue writable characteristics require Write With Response (PROPERTY_WRITE);
                    // drop Write Without Response rather than forwarding unacknowledged commands.
                    return
                }
                if (preparedWrite) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return
                }
                if (offset != 0) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_INVALID_OFFSET, 0, null)
                    return
                }
                if (value == null || value.isEmpty()) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
                    return
                }
                val maxAttPayload = synchronized(stateLock) {
                    client.attMtu - BleProtocolConstants.ATT_HEADER_OVERHEAD_BYTES
                }
                if (value.size > maxAttPayload) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
                    return
                }

                val sink = synchronized(stateLock) {
                    if (client.closed || instance.closed || !isRunningMatchingHandleLocked(instance, handle)) {
                        null
                    } else {
                        client.inboundSink
                    }
                }
                if (sink == null) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return
                }

                val accepted = try {
                    sink.onIncomingChunk(role, value.copyOf())
                } catch (_: Exception) {
                    false
                }
                if (!accepted) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return
                }
                handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }

            override fun onDescriptorReadRequest(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                requestId: Int,
                offset: Int,
                serviceUuid: UUID?,
                characteristicUuid: UUID?,
                descriptorUuid: UUID,
            ) {
                val client = getRunningClientOrRejectRead(
                    instance = instance,
                    handle = handle,
                    deviceToken = deviceToken,
                    deviceAddress = deviceAddress,
                    requestId = requestId,
                ) ?: return

                if (serviceUuid != null && serviceUuid != BleProtocolConstants.MESHRESCUE_SERVICE_UUID) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return
                }
                if (descriptorUuid != BleGattProfile.CCCD_UUID) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return
                }
                val role = characteristicUuid?.let { BleGattProfile.characteristicRoleForUuid(it) }
                if (role == null || !BleGattProfile.requiresCccd(role)) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return
                }
                if (offset != 0) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_INVALID_OFFSET, 0, null)
                    return
                }
                val currentBytes = synchronized(stateLock) {
                    if (client.closed) null
                    else when (client.subscriptions[role]) {
                        BleGattSubscriptionMode.INDICATION -> ENABLE_INDICATION_CCCD_BYTES.copyOf()
                        BleGattSubscriptionMode.NOTIFICATION -> ENABLE_NOTIFICATION_CCCD_BYTES.copyOf()
                        null -> DISABLE_CCCD_BYTES.copyOf()
                    }
                }
                if (currentBytes == null) {
                    handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return
                }
                handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_SUCCESS, 0, currentBytes)
            }

            override fun onDescriptorWriteRequest(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                requestId: Int,
                serviceUuid: UUID?,
                characteristicUuid: UUID?,
                descriptorUuid: UUID,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                val client = findRunningClientOrSendFailure(
                    instance = instance,
                    handle = handle,
                    deviceToken = deviceToken,
                    deviceAddress = deviceAddress,
                    requestId = requestId,
                    responseNeeded = responseNeeded,
                ) ?: return

                if (serviceUuid != null && serviceUuid != BleProtocolConstants.MESHRESCUE_SERVICE_UUID) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                    return
                }
                if (descriptorUuid != BleGattProfile.CCCD_UUID) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                    return
                }
                val role = characteristicUuid?.let { BleGattProfile.characteristicRoleForUuid(it) }
                if (role == null || !BleGattProfile.requiresCccd(role)) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                    return
                }
                if (preparedWrite) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                    return
                }
                if (offset != 0) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_INVALID_OFFSET)
                    return
                }
                if (value == null || value.size != CCCD_VALUE_BYTES) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH)
                    return
                }

                val spec = BleGattProfile.specForRole(role)
                val supportsIndicate = (spec.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                val supportsNotify = (spec.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0

                val requestedMode: BleGattSubscriptionMode?
                val statusCode: Int
                when {
                    value.contentEquals(ENABLE_INDICATION_CCCD_BYTES) -> {
                        if (supportsIndicate) {
                            requestedMode = BleGattSubscriptionMode.INDICATION
                            statusCode = BluetoothGatt.GATT_SUCCESS
                        } else {
                            requestedMode = null
                            statusCode = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                        }
                    }
                    value.contentEquals(ENABLE_NOTIFICATION_CCCD_BYTES) -> {
                        if (supportsNotify) {
                            requestedMode = BleGattSubscriptionMode.NOTIFICATION
                            statusCode = BluetoothGatt.GATT_SUCCESS
                        } else {
                            requestedMode = null
                            statusCode = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                        }
                    }
                    value.contentEquals(DISABLE_CCCD_BYTES) -> {
                        requestedMode = null
                        statusCode = BluetoothGatt.GATT_SUCCESS
                    }
                    else -> {
                        respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                        return
                    }
                }

                if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, statusCode)
                    return
                }

                val updated = synchronized(stateLock) {
                    if (!isRunningMatchingHandleLocked(instance, handle) || client.closed) {
                        false
                    } else {
                        if (requestedMode == null) {
                            client.subscriptions.remove(role)
                        } else {
                            client.subscriptions[role] = requestedMode
                        }
                        publishStateLocked()
                        true
                    }
                }
                if (!updated) {
                    respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_FAILURE)
                    return
                }

                respondIfNeeded(handle, deviceToken, requestId, responseNeeded, BluetoothGatt.GATT_SUCCESS)
                try {
                    listener?.onClientSubscriptionChanged(client, role, requestedMode)
                } catch (_: Exception) {
                    // Isolate listener errors.
                }
            }

            override fun onExecuteWrite(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                requestId: Int,
                execute: Boolean,
            ) {
                if (!isRunningMatchingHandle(instance, handle)) return
                val status = if (execute) BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED else BluetoothGatt.GATT_SUCCESS
                handle.sendResponse(deviceToken, requestId, status, 0, null)
            }

            override fun onNotificationSent(
                handle: BleGattServerHandle,
                deviceToken: Any,
                deviceAddress: String,
                status: Int,
            ) {
                val (router, serverToken) = synchronized(stateLock) {
                    if (!isRunningMatchingHandleLocked(instance, handle)) return
                    val router = instance.notificationRouter ?: return
                    val serverToken = instance.token ?: return
                    router to serverToken
                }
                // Forward even if the client already disconnected so an in-flight notification
                // completes in the shared GattServerNotificationQueue instead of stalling others.
                router.onNotificationSent(serverToken, deviceToken, status)
            }
        }

    private fun getRunningClientOrRejectRead(
        instance: ActiveServerInstance,
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
    ): ConnectedClient? = findRunningClientOrSendFailure(
        instance = instance,
        handle = handle,
        deviceToken = deviceToken,
        deviceAddress = deviceAddress,
        requestId = requestId,
        responseNeeded = true,
    )

    private fun findRunningClientOrSendFailure(
        instance: ActiveServerInstance,
        handle: BleGattServerHandle,
        deviceToken: Any,
        deviceAddress: String,
        requestId: Int,
        responseNeeded: Boolean,
    ): ConnectedClient? {
        val (client, sendFailure) = synchronized(stateLock) {
            if (!isRunningMatchingHandleLocked(instance, handle)) {
                val matchesActiveHandle = responseNeeded &&
                    !isShutDown &&
                    activeServer === instance &&
                    !instance.closed &&
                    instance.handle === handle
                null to matchesActiveHandle
            } else {
                val found = instance.clientsByAddress[deviceAddress]?.takeIf { !it.closed }
                found to (found == null && responseNeeded)
            }
        }
        if (client == null && sendFailure) {
            handle.sendResponse(deviceToken, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
        }
        return client
    }

    private fun respondIfNeeded(
        handle: BleGattServerHandle,
        deviceToken: Any,
        requestId: Int,
        responseNeeded: Boolean,
        status: Int,
    ) {
        if (responseNeeded) {
            handle.sendResponse(deviceToken, requestId, status, 0, null)
        }
    }

    private fun isRunningMatchingHandle(
        instance: ActiveServerInstance,
        handle: BleGattServerHandle,
    ): Boolean = synchronized(stateLock) {
        isRunningMatchingHandleLocked(instance, handle)
    }

    private fun isRunningMatchingHandleLocked(
        instance: ActiveServerInstance,
        handle: BleGattServerHandle,
    ): Boolean =
        !isShutDown &&
            activeServer === instance &&
            !instance.closed &&
            instance.lifecycleState == BleGattServerLifecycleState.RUNNING &&
            instance.handle === handle

    private fun checkLocalRadioStopReason(): BleGattServerStopReason? {
        if (synchronized(stateLock) { isShutDown }) {
            return BleGattServerStopReason.SHUTDOWN
        }
        val sys = systemStateProvider()
        return when {
            !sys.isBluetoothEnabled -> BleGattServerStopReason.BLUETOOTH_DISABLED
            !sys.permissionStatus.canHostGattServer -> BleGattServerStopReason.PERMISSION_REVOKED
            else -> null
        }
    }

    private fun findLocalStopReason(throwable: Throwable): BleGattServerStopReason? {
        val cause = throwable.cause
        return when {
            throwable is SecurityException || cause is SecurityException ->
                BleGattServerStopReason.PERMISSION_REVOKED
            throwable is LocalRadioUnavailableException -> throwable.reason
            cause is LocalRadioUnavailableException -> cause.reason
            else -> checkLocalRadioStopReason()
        }
    }

    private fun disconnectClientInternal(
        client: ConnectedClient,
        disconnectReason: BleGattDisconnectReason,
        message: String,
        cancelPlatformConnection: Boolean,
    ) {
        val instance = client.instance
        val handleToCancel: BleGattServerHandle?
        val queueToCancel: GattServerNotificationQueue?

        synchronized(stateLock) {
            if (client.closed || activeServer !== instance || instance.closed) {
                return
            }
            client.closed = true
            instance.clientsByAddress.remove(client.deviceAddress)
            handleToCancel = if (cancelPlatformConnection) instance.handle else null
            queueToCancel = instance.notificationQueue
            publishStateLocked()
        }

        queueToCancel?.cancelPendingForDevice(client.deviceToken, message)
        if (handleToCancel != null) {
            handleToCancel.cancelConnection(client.deviceToken)
        }
        notifySinkClosedSafe(client.inboundSink, message)
        notifyListenerDisconnectedSafe(client, disconnectReason)
    }

    private fun stopInstanceInternal(
        instance: ActiveServerInstance,
        reason: BleGattServerStopReason,
        message: String,
        requiresReset: Boolean,
    ) {
        val handleToClose: BleGattServerHandle?
        val queueToClose: GattServerNotificationQueue?
        val clientsToNotify: List<ConnectedClient>
        val fatalQueueReset: Boolean

        synchronized(stateLock) {
            if (activeServer !== instance || instance.closed) {
                return
            }
            instance.closed = true
            instance.stopReason = reason
            instance.stopMessage = message
            instance.lifecycleState = BleGattServerLifecycleState.STOPPING
            handleToClose = instance.handle
            queueToClose = instance.notificationQueue
            clientsToNotify = instance.clientsByAddress.values.toList()
            for (c in clientsToNotify) {
                c.closed = true
            }
            instance.clientsByAddress.clear()
            fatalQueueReset = requiresReset || (queueToClose?.requiresConnectionTeardown() == true)
            publishStateLocked()
        }

        if (!instance.serviceAddedDeferred.isCompleted) {
            instance.serviceAddedDeferred.complete(-1)
        }
        queueToClose?.close(
            reason = message,
            requiresConnectionTeardown = fatalQueueReset,
        )
        handleToClose?.clearServicesAndClose()

        val clientDisconnectReason = when (reason) {
            BleGattServerStopReason.BLUETOOTH_DISABLED -> BleGattDisconnectReason.BLUETOOTH_DISABLED
            BleGattServerStopReason.PERMISSION_REVOKED -> BleGattDisconnectReason.PERMISSION_REVOKED
            BleGattServerStopReason.SHUTDOWN -> BleGattDisconnectReason.SHUTDOWN
            BleGattServerStopReason.QUEUE_FATAL_TEARDOWN -> BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN
            else -> BleGattDisconnectReason.CLIENT_DISCONNECTED
        }
        for (client in clientsToNotify) {
            notifySinkClosedSafe(client.inboundSink, message)
            notifyListenerDisconnectedSafe(client, clientDisconnectReason)
        }

        synchronized(stateLock) {
            if (activeServer === instance) {
                activeServer = null
            }
            _state.value = BleGattServerState(
                lifecycleState = BleGattServerLifecycleState.STOPPED,
                serverGeneration = instance.generation,
                connectedClients = emptyList(),
                lastStopReason = reason,
                lastErrorMessage = message,
                lastQueueRequiredReset = fatalQueueReset,
            )
        }
    }

    private fun failOrReturnExistingStop(
        instance: ActiveServerInstance,
        defaultReason: BleGattServerStopReason,
        message: String,
    ): BleGattServerStartResult.Failed {
        val alreadyClosed = synchronized(stateLock) { instance.closed }
        if (alreadyClosed) {
            return existingStopResult(instance)
        }
        stopInstanceInternal(
            instance = instance,
            reason = defaultReason,
            message = message,
            requiresReset = false,
        )
        return BleGattServerStartResult.Failed(defaultReason, message)
    }

    private fun existingStopResult(instance: ActiveServerInstance): BleGattServerStartResult.Failed =
        synchronized(stateLock) {
            val reason = instance.stopReason ?: BleGattServerStopReason.USER_STOPPED
            val msg = instance.stopMessage ?: "GATT server stopped ($reason)"
            BleGattServerStartResult.Failed(reason, msg)
        }

    private fun notifySinkClosedSafe(sink: BleGattInboundSink?, reason: String) {
        if (sink == null) return
        try {
            sink.onLinkClosed(reason)
        } catch (_: Exception) {
            // Best-effort notification.
        }
    }

    private fun notifyListenerDisconnectedSafe(
        client: ConnectedClient,
        reason: BleGattDisconnectReason,
    ) {
        try {
            listener?.onClientDisconnected(client, reason)
        } catch (_: Exception) {
            // Isolate listener errors.
        }
    }

    private fun publishStateLocked() {
        val instance = activeServer
        if (instance == null) {
            _state.value = _state.value.copy(
                lifecycleState = BleGattServerLifecycleState.STOPPED,
                connectedClients = emptyList(),
            )
        } else {
            val clients = instance.clientsByAddress.values
                .filter { !it.closed }
                .map { client ->
                    BleGattServerClientSnapshot(
                        clientConnectionId = client.clientConnectionId,
                        deviceAddress = client.deviceAddress,
                        attMtu = client.attMtu,
                        subscribedCharacteristics = client.subscriptions.toMap(),
                    )
                }
            _state.value = BleGattServerState(
                lifecycleState = instance.lifecycleState,
                serverGeneration = instance.generation,
                connectedClients = clients,
                lastStopReason = null,
                lastErrorMessage = null,
                lastQueueRequiredReset = instance.notificationQueue?.requiresConnectionTeardown() == true,
            )
        }
    }

    companion object {
        private const val CCCD_VALUE_BYTES = 2
        private val DISABLE_CCCD_BYTES = byteArrayOf(0x00, 0x00)
        private val ENABLE_NOTIFICATION_CCCD_BYTES = byteArrayOf(0x01, 0x00)
        private val ENABLE_INDICATION_CCCD_BYTES = byteArrayOf(0x02, 0x00)

        private val OUTBOUND_SERVER_ROLES = setOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_TX,
            BleCharacteristicRole.TRANSFER_ACK,
        )
    }
}
