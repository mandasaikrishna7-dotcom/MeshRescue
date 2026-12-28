package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.meshrescue.app.communication.discovery.MeshPeer
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Explicit lifecycle states for an Android BLE GATT client connection managed by [BleGattClient].
 *
 * Reaching [READY] indicates only that service discovery, ATT MTU setup, and CCCD subscriptions
 * succeeded. It never implies peer cryptographic authentication ([BleGattSession]) or message
 * delivery confirmation (`MeshRouter`).
 */
enum class BleGattClientConnectionState {
    DISCONNECTED,
    CONNECTING,
    DISCOVERING_SERVICES,
    NEGOTIATING_MTU,
    ENABLING_NOTIFICATIONS,
    READY,
    CLOSING,
}

/**
 * Reason a GATT client connection failed or closed.
 */
enum class BleGattDisconnectReason {
    COMPLETED,
    CLIENT_DISCONNECTED,
    REMOTE_DISCONNECTED,
    CONNECT_TIMEOUT,
    GATT_CONNECT_FAILED,
    SERVICE_DISCOVERY_FAILED,
    SERVICE_VALIDATION_FAILED,
    INVALID_MTU,
    CCCD_CONFIGURATION_FAILED,
    QUEUE_FATAL_TEARDOWN,
    PROTOCOL_VIOLATION,
    PERMISSION_REVOKED,
    BLUETOOTH_DISABLED,
    SHUTDOWN,
}

/**
 * Observable snapshot of [BleGattClient]'s current connection state.
 */
data class BleGattClientState(
    val connectionState: BleGattClientConnectionState = BleGattClientConnectionState.DISCONNECTED,
    val activePeerAddress: String? = null,
    val connectionGeneration: Long = 0L,
    val negotiatedMtu: Int = BleProtocolConstants.ATT_MIN_MTU,
    val isReadyForSession: Boolean = false,
    val lastDisconnectReason: BleGattDisconnectReason? = null,
    val lastErrorMessage: String? = null,
    val lastQueueRequiredTeardown: Boolean = false,
)

/**
 * Validation result for the remote MeshRescue primary GATT service and its five characteristics.
 */
data class BleGattServiceValidationResult(
    val isValid: Boolean,
    val failureReason: String? = null,
)

/**
 * Validates that a discovered [android.bluetooth.BluetoothGattService] conforms to the MeshRescue
 * Stage 1 GATT service layout before any session traffic or subscriptions begin.
 */
object BleGattServiceValidator {

    fun validateDiscoveredService(
        service: android.bluetooth.BluetoothGattService?,
    ): BleGattServiceValidationResult {
        if (service == null) {
            return BleGattServiceValidationResult(
                isValid = false,
                failureReason = "Primary MeshRescue GATT service not found",
            )
        }
        if (service.uuid != BleProtocolConstants.MESHRESCUE_SERVICE_UUID) {
            return BleGattServiceValidationResult(
                isValid = false,
                failureReason = "Unexpected service UUID ${service.uuid}",
            )
        }
        if (service.type != android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY) {
            return BleGattServiceValidationResult(
                isValid = false,
                failureReason = "MeshRescue GATT service is not primary (type=${service.type})",
            )
        }

        for (spec in BleGattProfile.characteristicSpecs) {
            val characteristic = BleGattProfile.findCharacteristic(service, spec.role)
                ?: return BleGattServiceValidationResult(
                    isValid = false,
                    failureReason = "Missing required characteristic ${spec.role} (${spec.uuid})",
                )
            val props = characteristic.properties
            when (spec.role) {
                BleCharacteristicRole.PEER_AUTH,
                BleCharacteristicRole.INVENTORY,
                BleCharacteristicRole.TRANSFER_ACK,
                -> {
                    if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 ||
                        (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0
                    ) {
                        return BleGattServiceValidationResult(
                            isValid = false,
                            failureReason = "Characteristic ${spec.role} lacks required WRITE+INDICATE properties ($props)",
                        )
                    }
                }
                BleCharacteristicRole.DATA_TX -> {
                    val hasIndicateOrNotify =
                        (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 ||
                            (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    if (!hasIndicateOrNotify) {
                        return BleGattServiceValidationResult(
                            isValid = false,
                            failureReason = "Characteristic DATA_TX lacks INDICATE or NOTIFY property ($props)",
                        )
                    }
                }
                BleCharacteristicRole.DATA_RX -> {
                    if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                        return BleGattServiceValidationResult(
                            isValid = false,
                            failureReason = "Characteristic DATA_RX lacks WRITE property ($props)",
                        )
                    }
                }
            }

            if (spec.requiresCccd && BleGattProfile.findCccd(characteristic) == null) {
                return BleGattServiceValidationResult(
                    isValid = false,
                    failureReason = "Characteristic ${spec.role} missing required 0x2902 CCCD descriptor",
                )
            }
        }
        return BleGattServiceValidationResult(isValid = true)
    }
}

/**
 * Receiver interface for ATT characteristic notifications/indications forwarded after the GATT
 * client reaches [BleGattClientConnectionState.READY]. All incoming bytes are routed directly into
 * [BleGattSession.onIncomingChunk] without bypassing framing or cryptographic verification.
 */
interface BleGattInboundSink {
    fun onIncomingChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray): Boolean
    fun onLinkClosed(reason: String)
}

/**
 * Result of calling [BleGattClient.connect].
 */
sealed interface BleGattConnectResult {
    data class Connected(
        val peerAddress: String,
        val connectionGeneration: Long,
        val negotiatedMtu: Int,
        val transport: BleGattLinkTransport,
    ) : BleGattConnectResult

    data class RejectedDuplicate(
        val peerAddress: String,
        val currentState: BleGattClientConnectionState,
    ) : BleGattConnectResult

    data class Busy(
        val activePeerAddress: String,
        val currentState: BleGattClientConnectionState,
    ) : BleGattConnectResult

    data class Ineligible(
        val reason: String,
    ) : BleGattConnectResult

    data class Failed(
        val reason: BleGattDisconnectReason,
        val message: String,
    ) : BleGattConnectResult
}

/**
 * Backend callbacks fired by an individual [BleGattClientHandle] and bound to a single connection
 * attempt generation.
 */
interface BleGattClientBackendCallbacks {
    fun onConnectionStateChange(
        handle: BleGattClientHandle,
        status: Int,
        newState: Int,
    )

    fun onServicesDiscovered(handle: BleGattClientHandle, status: Int)
    fun onMtuChanged(handle: BleGattClientHandle, mtu: Int, status: Int)
    fun onCharacteristicRead(
        handle: BleGattClientHandle,
        characteristicUuid: UUID,
        value: ByteArray,
        status: Int,
    )

    fun onCharacteristicWrite(
        handle: BleGattClientHandle,
        characteristicUuid: UUID,
        status: Int,
    )

    fun onDescriptorRead(
        handle: BleGattClientHandle,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        value: ByteArray,
        status: Int,
    )

    fun onDescriptorWrite(
        handle: BleGattClientHandle,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        status: Int,
    )

    fun onCharacteristicChanged(
        handle: BleGattClientHandle,
        characteristicUuid: UUID,
        value: ByteArray,
    )
}

/**
 * Minimal per-connection Android `BluetoothGatt` abstraction enabling API 24-36 integration and
 * deterministic JVM unit testing without mocked Android framework classes.
 */
interface BleGattClientHandle {
    fun discoverServices(): Boolean
    fun requestMtu(mtu: Int): Boolean
    fun validateMeshRescueServiceContract(): BleGattServiceValidationResult
    fun cccdValueForSubscription(role: BleCharacteristicRole): ByteArray?
    fun enableNotificationAndWriteCccd(role: BleCharacteristicRole, cccdValue: ByteArray): Boolean
    fun readCharacteristic(role: BleCharacteristicRole): Boolean
    fun writeCharacteristic(role: BleCharacteristicRole, value: ByteArray): Boolean
    fun disconnectAndClose()
}

/**
 * Factory opening low-level LE GATT client connections.
 */
interface BleGattClientBackend {
    fun connect(
        peerAddress: String,
        callbacks: BleGattClientBackendCallbacks,
    ): BleGattClientHandle?
}

/**
 * Atomic per-attempt holder binding one exact `BluetoothGatt` instance ([G]) to a fresh
 * `BluetoothGattCallback` without dropping callbacks that race with `device.connectGatt(...)`
 * return.
 *
 * - While `connectGatt(...)` is in progress and no instance is bound yet, the first callback from
 *   this callback instance atomically binds its exact [G] reference (`===`).
 * - All subsequent callbacks reject any different [G] instance (`candidate === bound`).
 * - Once closed or finished with a null/failed `connectGatt(...)`, stale callbacks can never bind.
 */
internal class GattInstanceBinder<G : Any> {
    data class FinishResult<G : Any>(
        val activeGatt: G?,
        val abandonedGattToClose: G?,
    )

    private val lock = Any()
    private var boundGatt: G? = null
    private var connectInProgress: Boolean = true
    private var closed: Boolean = false

    fun bindOrMatchCallbackGatt(candidate: G): Boolean =
        synchronized(lock) {
            if (closed) return false
            val existing = boundGatt
            if (existing != null) {
                return candidate === existing
            }
            if (!connectInProgress) {
                return false
            }
            boundGatt = candidate
            true
        }

    fun finishConnectCall(returnedGatt: G?): FinishResult<G> =
        synchronized(lock) {
            connectInProgress = false
            val previouslyBound = boundGatt
            if (closed) {
                boundGatt = null
                val toClose = previouslyBound ?: returnedGatt
                return FinishResult(activeGatt = null, abandonedGattToClose = toClose)
            }
            if (returnedGatt == null) {
                closed = true
                boundGatt = null
                return FinishResult(activeGatt = null, abandonedGattToClose = previouslyBound)
            }
            if (previouslyBound == null) {
                boundGatt = returnedGatt
                return FinishResult(activeGatt = returnedGatt, abandonedGattToClose = null)
            }
            if (previouslyBound !== returnedGatt) {
                // Defensive fail-closed if an unexpected second handle appeared.
                closed = true
                boundGatt = null
                return FinishResult(activeGatt = null, abandonedGattToClose = returnedGatt)
            }
            FinishResult(activeGatt = returnedGatt, abandonedGattToClose = null)
        }

    fun currentOrNull(): G? =
        synchronized(lock) {
            if (closed) null else boundGatt
        }

    fun markClosedAndDetach(): G? =
        synchronized(lock) {
            closed = true
            connectInProgress = false
            val existing = boundGatt
            boundGatt = null
            existing
        }
}

/**
 * Real Android `BluetoothDevice.connectGatt(..., TRANSPORT_LE)` backend compatible across API 24-36.
 */
class AndroidBleGattClientBackend(
    context: Context,
) : BleGattClientBackend {
    private val appContext = context.applicationContext

    @SuppressLint("MissingPermission")
    override fun connect(
        peerAddress: String,
        callbacks: BleGattClientBackendCallbacks,
    ): BleGattClientHandle? {
        if (!BluetoothAdapter.checkBluetoothAddress(peerAddress)) {
            return null
        }
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return null
        val isEnabled =
            try {
                adapter.isEnabled
            } catch (_: SecurityException) {
                return null
            }
        if (!isEnabled) {
            return null
        }

        val device: BluetoothDevice =
            try {
                adapter.getRemoteDevice(peerAddress)
            } catch (_: IllegalArgumentException) {
                return null
            }
            // Note: SecurityException from getRemoteDevice or connectGatt propagates so caller
            // classifies PERMISSION_REVOKED cleanly without penalizing the remote peer.

        val gattBinder = GattInstanceBinder<BluetoothGatt>()
        val handle = AndroidBleGattClientHandle(gattBinder)

        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onConnectionStateChange(handle, status, newState)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onServicesDiscovered(handle, status)
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onMtuChanged(handle, mtu, status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onCharacteristicRead(
                    handle,
                    characteristic.uuid,
                    value.copyOf(),
                    status,
                )
            }

            @Deprecated("Deprecated in Java")
            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onCharacteristicRead(
                    handle,
                    characteristic.uuid,
                    BleGattProfile.readCharacteristicValueLegacy(characteristic),
                    status,
                )
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onCharacteristicWrite(handle, characteristic.uuid, status)
            }

            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
                value: ByteArray,
            ) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                val charUuid = descriptor.characteristic?.uuid ?: return
                callbacks.onDescriptorRead(
                    handle,
                    charUuid,
                    descriptor.uuid,
                    value.copyOf(),
                    status,
                )
            }

            @Deprecated("Deprecated in Java")
            @Suppress("DEPRECATION")
            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                val charUuid = descriptor.characteristic?.uuid ?: return
                callbacks.onDescriptorRead(
                    handle,
                    charUuid,
                    descriptor.uuid,
                    BleGattProfile.readDescriptorValueLegacy(descriptor),
                    status,
                )
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                val charUuid = descriptor.characteristic?.uuid ?: return
                callbacks.onDescriptorWrite(handle, charUuid, descriptor.uuid, status)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onCharacteristicChanged(handle, characteristic.uuid, value.copyOf())
            }

            @Deprecated("Deprecated in Java")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
                if (!gattBinder.bindOrMatchCallbackGatt(gatt)) return
                callbacks.onCharacteristicChanged(
                    handle,
                    characteristic.uuid,
                    BleGattProfile.readCharacteristicValueLegacy(characteristic),
                )
            }
        }

        val returnedGatt: BluetoothGatt? =
            try {
                device.connectGatt(
                    appContext,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                )
            } catch (sec: SecurityException) {
                val early = gattBinder.markClosedAndDetach()
                closeRawGattSafely(early)
                throw sec
            } catch (_: IllegalArgumentException) {
                val early = gattBinder.markClosedAndDetach()
                closeRawGattSafely(early)
                return null
            }

        val finish = gattBinder.finishConnectCall(returnedGatt)
        closeRawGattSafely(finish.abandonedGattToClose)
        if (finish.activeGatt == null) {
            return null
        }
        return handle
    }

    private class AndroidBleGattClientHandle(
        private val gattBinder: GattInstanceBinder<BluetoothGatt>,
    ) : BleGattClientHandle {

        @SuppressLint("MissingPermission")
        override fun discoverServices(): Boolean =
            gattBinder.currentOrNull()?.discoverServices() == true

        @SuppressLint("MissingPermission")
        override fun requestMtu(mtu: Int): Boolean =
            gattBinder.currentOrNull()?.requestMtu(mtu) == true

        override fun validateMeshRescueServiceContract(): BleGattServiceValidationResult {
            val gatt = gattBinder.currentOrNull()
                ?: return BleGattServiceValidationResult(false, "BluetoothGatt closed")
            return BleGattServiceValidator.validateDiscoveredService(
                BleGattProfile.findMeshRescueService(gatt),
            )
        }

        override fun cccdValueForSubscription(role: BleCharacteristicRole): ByteArray? {
            val gatt = gattBinder.currentOrNull() ?: return null
            val characteristic = BleGattProfile.findCharacteristic(gatt, role) ?: return null
            return BleGattProfile.cccdValueForSubscription(
                characteristic = characteristic,
                enabled = true,
                preferIndication = true,
            )
        }

        @SuppressLint("MissingPermission")
        override fun enableNotificationAndWriteCccd(
            role: BleCharacteristicRole,
            cccdValue: ByteArray,
        ): Boolean {
            val gatt = gattBinder.currentOrNull() ?: return false
            val characteristic = BleGattProfile.findCharacteristic(gatt, role) ?: return false
            val cccd = BleGattProfile.findCccd(characteristic) ?: return false
            if (!BleGattProfile.setCharacteristicNotificationCompat(gatt, characteristic, true)) {
                return false
            }
            return BleGattProfile.writeDescriptorCompat(gatt, cccd, cccdValue)
        }

        @SuppressLint("MissingPermission")
        override fun readCharacteristic(role: BleCharacteristicRole): Boolean {
            val gatt = gattBinder.currentOrNull() ?: return false
            val characteristic = BleGattProfile.findCharacteristic(gatt, role) ?: return false
            return BleGattProfile.readCharacteristicCompat(gatt, characteristic)
        }

        @SuppressLint("MissingPermission")
        override fun writeCharacteristic(role: BleCharacteristicRole, value: ByteArray): Boolean {
            val gatt = gattBinder.currentOrNull() ?: return false
            val characteristic = BleGattProfile.findCharacteristic(gatt, role) ?: return false
            return BleGattProfile.writeCharacteristicCompat(
                gatt = gatt,
                characteristic = characteristic,
                value = value,
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            )
        }

        override fun disconnectAndClose() {
            val gatt = gattBinder.markClosedAndDetach() ?: return
            closeRawGattSafely(gatt)
        }
    }

    companion object {
        @SuppressLint("MissingPermission")
        private fun closeRawGattSafely(gatt: BluetoothGatt?) {
            if (gatt == null) return
            try {
                gatt.disconnect()
            } catch (_: Exception) {
                // Always proceed to gatt.close() even if disconnect fails or permission was revoked.
            }
            try {
                gatt.close()
            } catch (_: Exception) {
                // Best-effort cleanup of Android BLE client slot.
            }
        }
    }
}

/**
 * Android BLE GATT Client adapter managing a single outbound GATT connection lifecycle:
 * 1. Verifies peer discovery & eligibility via [PeerDiscoveryManager] and system readiness.
 * 2. Prevents duplicate concurrent connections to the same peer (or while another link is active).
 * 3. Binds callbacks to a fresh, non-reusable connection generation + exact [BleGattClientHandle]
 *    identity (never using a MAC address as a connection token).
 * 4. Serializes service discovery, MTU negotiation (512 with safe 23 fallback), CCCD
 *    notifications/indications, and characteristic writes via a per-connection [GattOperationQueue].
 * 5. Enforces fail-closed teardown (`gatt.close()`, never reusing the queue) whenever the queue
 *    enters [GattQueueState.FATAL_TEARDOWN_REQUIRED], permission is revoked, Bluetooth disables,
 *    a `SecurityException` occurs, or the service shuts down.
 * 6. Forwards received notifications/indications strictly through a bounded [BleGattLinkTransport] /
 *    [BleGattSession] without granting authentication or delivery confirmation on GATT success.
 */
class BleGattClient(
    private val systemStateProvider: () -> BleSystemState,
    private val peerDiscoveryManager: PeerDiscoveryManager,
    private val backend: BleGattClientBackend,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val connectTimeoutMs: Long = BleProtocolConstants.CONNECT_TIMEOUT_MS,
    private val discoverServicesTimeoutMs: Long = BleProtocolConstants.DISCOVER_SERVICES_TIMEOUT_MS,
    private val mtuRequestTimeoutMs: Long = BleProtocolConstants.MTU_REQUEST_TIMEOUT_MS,
    private val operationTimeoutMs: Long = GattOperationQueue.DEFAULT_OPERATION_TIMEOUT_MS,
) : AutoCloseable {

    init {
        require(connectTimeoutMs > 0L) { "connectTimeoutMs must be > 0" }
        require(discoverServicesTimeoutMs > 0L) { "discoverServicesTimeoutMs must be > 0" }
        require(mtuRequestTimeoutMs > 0L) { "mtuRequestTimeoutMs must be > 0" }
        require(operationTimeoutMs > 0L) { "operationTimeoutMs must be > 0" }
    }

    /**
     * Unique, non-reusable connection identity combining monotonic [generation] and exact handle
     * reference equality. Never compares MAC addresses.
     */
    private class GattConnectionToken(
        val generation: Long,
        val handle: BleGattClientHandle,
    )

    private class LocalRadioUnavailableException(
        val reason: BleGattDisconnectReason,
        message: String,
    ) : Exception(message)

    private class ActiveConnection(
        val generation: Long,
        val peerAddress: String,
        var connectionState: BleGattClientConnectionState = BleGattClientConnectionState.CONNECTING,
        var handle: BleGattClientHandle? = null,
        var queue: GattOperationQueue? = null,
        var callbackRouter: GattConnectionCallbackRouter<Any>? = null,
        var token: GattConnectionToken? = null,
        var negotiatedMtu: Int = BleProtocolConstants.ATT_MIN_MTU,
        var inboundSink: BleGattInboundSink? = null,
        var closed: Boolean = false,
        var finalCloseReason: BleGattDisconnectReason? = null,
        var finalCloseMessage: String? = null,
        val connectedDeferred: CompletableDeferred<Int> = CompletableDeferred(),
    )

    private val stateLock = Any()
    private var isShutDown: Boolean = false
    private var nextGeneration: Long = 1L
    private var activeConnection: ActiveConnection? = null

    private val _state = MutableStateFlow(BleGattClientState())
    val state: StateFlow<BleGattClientState> = _state.asStateFlow()

    /**
     * Connects to [peer] after verifying discovery eligibility, sets up the MeshRescue service,
     * ATT MTU, and required CCCD subscriptions, and returns a [BleGattLinkTransport] bound to this
     * exact connection generation.
     */
    suspend fun connect(peer: MeshPeer): BleGattConnectResult {
        val sys = systemStateProvider()
        val nowMs = clockMs()
        val trackedPeer =
            if (peer.peerAddress.isBlank()) null else peerDiscoveryManager.getPeer(peer.peerAddress)

        // Enforce discovery, cooldown, protocol version, and OS permission/radio readiness first,
        // while keeping stateLock free of external calls.
        val conn: ActiveConnection
        synchronized(stateLock) {
            if (isShutDown) {
                return BleGattConnectResult.Failed(
                    BleGattDisconnectReason.SHUTDOWN,
                    "BleGattClient is shut down",
                )
            }
            val current = activeConnection
            if (current != null) {
                return if (current.peerAddress == peer.peerAddress) {
                    BleGattConnectResult.RejectedDuplicate(
                        peerAddress = peer.peerAddress,
                        currentState = current.connectionState,
                    )
                } else {
                    BleGattConnectResult.Busy(
                        activePeerAddress = current.peerAddress,
                        currentState = current.connectionState,
                    )
                }
            }
            when {
                peer.peerAddress.isBlank() ->
                    return BleGattConnectResult.Ineligible("Peer address must not be blank")
                !sys.isBluetoothEnabled ->
                    return BleGattConnectResult.Ineligible("Bluetooth adapter is disabled")
                !sys.capabilityStatus.hasBleFeature || !sys.capabilityStatus.hasBluetoothAdapter ->
                    return BleGattConnectResult.Ineligible("BLE hardware/adapter unavailable")
                !sys.permissionStatus.canConnectGatt ->
                    return BleGattConnectResult.Ineligible("Missing BLE connect runtime permission")
                trackedPeer == null ->
                    return BleGattConnectResult.Ineligible("Peer ${peer.peerAddress} is not currently discovered")
                trackedPeer.isInCooldown(nowMs) ->
                    return BleGattConnectResult.Ineligible("Peer ${peer.peerAddress} is in cooldown")
                trackedPeer.unauthenticatedHints.protocolVersion != BleProtocolConstants.PROTOCOL_VERSION_1 ->
                    return BleGattConnectResult.Ineligible(
                        "Unsupported advertised protocol version ${trackedPeer.unauthenticatedHints.protocolVersion}",
                    )
            }

            val gen = nextGeneration++
            conn = ActiveConnection(
                generation = gen,
                peerAddress = trackedPeer.peerAddress,
                connectionState = BleGattClientConnectionState.CONNECTING,
            )
            activeConnection = conn
            publishStateLocked()
        }

        val backendCallbacks = createBackendCallbacksFor(conn)
        var connectSecurityFailure = false
        val openedHandle =
            try {
                backend.connect(conn.peerAddress, backendCallbacks)
            } catch (_: SecurityException) {
                connectSecurityFailure = true
                null
            } catch (_: Exception) {
                null
            }

        if (openedHandle == null) {
            val failureReason =
                if (connectSecurityFailure) {
                    BleGattDisconnectReason.PERMISSION_REVOKED
                } else {
                    checkLocalRadioFailureReason() ?: BleGattDisconnectReason.GATT_CONNECT_FAILED
                }
            val msg = when (failureReason) {
                BleGattDisconnectReason.PERMISSION_REVOKED ->
                    "BLE connect permission revoked during connectGatt"
                BleGattDisconnectReason.BLUETOOTH_DISABLED ->
                    "Bluetooth adapter disabled during connectGatt"
                BleGattDisconnectReason.SHUTDOWN ->
                    "BleGattClient shut down during connectGatt"
                else -> "connectGatt returned null or threw for ${conn.peerAddress}"
            }
            return failOrReturnExistingClose(
                conn = conn,
                defaultReason = failureReason,
                message = msg,
                recordFailure = failureReason == BleGattDisconnectReason.GATT_CONNECT_FAILED,
            )
        }

        val boundSuccessfully = synchronized(stateLock) {
            if (isShutDown || activeConnection !== conn || conn.closed) {
                false
            } else {
                val token = GattConnectionToken(conn.generation, openedHandle)
                val queue = GattOperationQueue(
                    connectionToken = token,
                    defaultTimeoutMs = operationTimeoutMs,
                )
                val router = GattConnectionCallbackRouter<Any>(
                    boundConnection = token,
                    queue = queue,
                )
                conn.handle = openedHandle
                conn.token = token
                conn.queue = queue
                conn.callbackRouter = router
                true
            }
        }
        if (!boundSuccessfully) {
            openedHandle.disconnectAndClose()
            val alreadyClosed = synchronized(stateLock) { conn.closed }
            if (alreadyClosed) {
                return connectionClosedResult(conn)
            }
            val fallbackReason =
                checkLocalRadioFailureReason() ?: BleGattDisconnectReason.SHUTDOWN
            closeConnection(
                conn = conn,
                reason = fallbackReason,
                message = "Connection was aborted while opening GATT handle",
                recordFailure = false,
            )
            return BleGattConnectResult.Failed(
                fallbackReason,
                "Connection was aborted while opening GATT handle",
            )
        }

        try {
            val connectStatus = withTimeoutOrNull(connectTimeoutMs) {
                conn.connectedDeferred.await()
            }
            if (connectStatus == null) {
                val localReason = checkLocalRadioFailureReason()
                return failOrReturnExistingClose(
                    conn = conn,
                    defaultReason = localReason ?: BleGattDisconnectReason.CONNECT_TIMEOUT,
                    message = if (localReason != null) {
                        "Local radio unavailable while connecting ($localReason)"
                    } else {
                        "GATT connection timed out after ${connectTimeoutMs}ms"
                    },
                    recordFailure = localReason == null,
                )
            }
            if (connectStatus != GattOperationQueue.GATT_SUCCESS) {
                val abortReason =
                    checkLocalRadioFailureReason() ?: BleGattDisconnectReason.GATT_CONNECT_FAILED
                return failOrReturnExistingClose(
                    conn = conn,
                    defaultReason = abortReason,
                    message = "GATT connection failed with status=$connectStatus",
                    recordFailure = abortReason == BleGattDisconnectReason.GATT_CONNECT_FAILED,
                )
            }

            // Step 1: Discover MeshRescue GATT service and validate all 5 characteristics + CCCDs.
            val queue = conn.queue ?: error("Queue missing for active connection")
            if (!transitionStateIfActive(conn, BleGattClientConnectionState.DISCOVERING_SERVICES)) {
                return connectionClosedResult(conn)
            }
            try {
                queue.discoverServices(discoverServicesTimeoutMs) {
                    requireRadioReadyOrThrow(conn)
                    openedHandle.discoverServices()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val (reason, penalizePeer) =
                    classifyFailureOutcome(queue, t, BleGattDisconnectReason.SERVICE_DISCOVERY_FAILED)
                return failOrReturnExistingClose(
                    conn = conn,
                    defaultReason = reason,
                    message = t.message ?: "Service discovery failed",
                    recordFailure = penalizePeer,
                )
            }

            val validation = openedHandle.validateMeshRescueServiceContract()
            if (!validation.isValid) {
                val msg = validation.failureReason ?: "MeshRescue GATT service validation failed"
                return failOrReturnExistingClose(
                    conn = conn,
                    defaultReason = BleGattDisconnectReason.SERVICE_VALIDATION_FAILED,
                    message = msg,
                    recordFailure = true,
                )
            }

            // Step 2: Request ATT preferred MTU (512), falling back safely to 23 on rejection
            // while failing closed on queue timeout, teardown, or local radio/permission loss.
            if (!transitionStateIfActive(conn, BleGattClientConnectionState.NEGOTIATING_MTU)) {
                return connectionClosedResult(conn)
            }
            val settledMtu = try {
                val negotiated = queue.requestMtu(mtuRequestTimeoutMs) {
                    requireRadioReadyOrThrow(conn)
                    openedHandle.requestMtu(BleProtocolConstants.ATT_PREFERRED_MTU)
                }
                if (negotiated < BleProtocolConstants.ATT_MIN_MTU) {
                    return failOrReturnExistingClose(
                        conn = conn,
                        defaultReason = BleGattDisconnectReason.INVALID_MTU,
                        message = "Peer negotiated invalid ATT MTU $negotiated (< ${BleProtocolConstants.ATT_MIN_MTU})",
                        recordFailure = true,
                    )
                }
                minOf(negotiated, BleProtocolConstants.ATT_PREFERRED_MTU)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val localReason = findLocalFailureReason(t)
                if (localReason != null) {
                    return failOrReturnExistingClose(
                        conn = conn,
                        defaultReason = localReason,
                        message = t.message ?: "Local radio/permission lost during MTU negotiation",
                        recordFailure = false,
                    )
                }
                if (synchronized(stateLock) { conn.closed } || queue.requiresConnectionTeardown()) {
                    val (reason, penalizePeer) =
                        classifyFailureOutcome(queue, t, BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN)
                    return failOrReturnExistingClose(
                        conn = conn,
                        defaultReason = reason,
                        message = t.message ?: "MTU negotiation failed",
                        recordFailure = penalizePeer,
                    )
                }
                // Explicit peer rejection or synchronous unsupported MTU: fall back cleanly to MTU = 23.
                BleProtocolConstants.ATT_MIN_MTU
            }

            synchronized(stateLock) {
                if (activeConnection !== conn || conn.closed) {
                    return connectionClosedResult(conn)
                }
                conn.negotiatedMtu = settledMtu
                publishStateLocked()
            }

            // Step 3: Enable local notifications & write 0x2902 CCCDs sequentially through queue.
            if (!transitionStateIfActive(conn, BleGattClientConnectionState.ENABLING_NOTIFICATIONS)) {
                return connectionClosedResult(conn)
            }
            for (role in SUBSCRIPTION_ROLES) {
                val charUuid = BleGattProfile.uuidForCharacteristicRole(role)
                try {
                    queue.configureNotificationOrIndication(charUuid, operationTimeoutMs) {
                        requireRadioReadyOrThrow(conn)
                        val cccdValue = openedHandle.cccdValueForSubscription(role)
                            ?: return@configureNotificationOrIndication false
                        openedHandle.enableNotificationAndWriteCccd(role, cccdValue)
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val (reason, penalizePeer) =
                        classifyFailureOutcome(queue, t, BleGattDisconnectReason.CCCD_CONFIGURATION_FAILED)
                    return failOrReturnExistingClose(
                        conn = conn,
                        defaultReason = reason,
                        message = "Failed enabling $role CCCD: ${t.message}",
                        recordFailure = penalizePeer,
                    )
                }
            }

            // Step 4: Mark READY for BleGattSession (not yet peer-authenticated!).
            if (!transitionStateIfActive(conn, BleGattClientConnectionState.READY)) {
                return connectionClosedResult(conn)
            }

            val transport = ClientLinkTransport(conn)
            return BleGattConnectResult.Connected(
                peerAddress = conn.peerAddress,
                connectionGeneration = conn.generation,
                negotiatedMtu = settledMtu,
                transport = transport,
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                closeConnection(
                    conn = conn,
                    reason = checkLocalRadioFailureReason()
                        ?: BleGattDisconnectReason.CLIENT_DISCONNECTED,
                    message = "Connection attempt cancelled",
                    recordFailure = false,
                )
            }
            throw ce
        }
    }

    /**
     * Attaches an inbound sink (for example backed by [BleGattSession.onIncomingChunk]) to the
     * active connection if it matches [connectionGeneration].
     */
    fun attachInboundSink(
        connectionGeneration: Long,
        sink: BleGattInboundSink,
    ): Boolean = synchronized(stateLock) {
        val conn = activeConnection ?: return false
        if (conn.generation != connectionGeneration || conn.closed) {
            return false
        }
        conn.inboundSink = sink
        true
    }

    /**
     * Convenience helper wiring a [BleGattSession] directly as the inbound sink for
     * [connectionGeneration].
     */
    fun attachSession(
        connectionGeneration: Long,
        session: BleGattSession,
        sessionScope: CoroutineScope,
    ): Boolean = attachInboundSink(
        connectionGeneration = connectionGeneration,
        sink = object : BleGattInboundSink {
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

    /**
     * Pushes refreshed OS permission / Bluetooth adapter state so an active connection is torn
     * down immediately if Bluetooth turns off or `BLUETOOTH_CONNECT` is revoked.
     */
    fun onSystemStateChanged(systemState: BleSystemState) {
        val active = synchronized(stateLock) { activeConnection } ?: return
        when {
            !systemState.isBluetoothEnabled ->
                closeConnection(
                    conn = active,
                    reason = BleGattDisconnectReason.BLUETOOTH_DISABLED,
                    message = "Bluetooth adapter turned off",
                    recordFailure = false,
                )
            !systemState.permissionStatus.canConnectGatt ->
                closeConnection(
                    conn = active,
                    reason = BleGattDisconnectReason.PERMISSION_REVOKED,
                    message = "BLE connect permission revoked",
                    recordFailure = false,
                )
        }
    }

    /**
     * Disconnects and cleans up the current active connection cleanly (reusable for future
     * connections until [shutdown] / [close] is called).
     */
    fun disconnect(reason: String = "Client requested disconnect") {
        val active = synchronized(stateLock) { activeConnection } ?: return
        closeConnection(
            conn = active,
            reason = BleGattDisconnectReason.CLIENT_DISCONNECTED,
            message = reason,
            recordFailure = false,
        )
    }

    /**
     * Permanently shuts down this [BleGattClient] and closes any active connection and queue.
     */
    fun shutdown(reason: String = "BleGattClient shut down") {
        val active: ActiveConnection?
        synchronized(stateLock) {
            if (isShutDown) return
            isShutDown = true
            active = activeConnection
        }
        if (active != null) {
            closeConnection(
                conn = active,
                reason = BleGattDisconnectReason.SHUTDOWN,
                message = reason,
                recordFailure = false,
            )
        }
    }

    override fun close() {
        shutdown()
    }

    private fun createBackendCallbacksFor(conn: ActiveConnection): BleGattClientBackendCallbacks =
        object : BleGattClientBackendCallbacks {
            override fun onConnectionStateChange(
                handle: BleGattClientHandle,
                status: Int,
                newState: Int,
            ) {
                val valid = synchronized(stateLock) {
                    activeConnection === conn &&
                        !conn.closed &&
                        (conn.handle == null || conn.handle === handle)
                }
                if (!valid) return

                if (status != GattOperationQueue.GATT_SUCCESS ||
                    newState == BluetoothProfile.STATE_DISCONNECTED
                ) {
                    val isReady = synchronized(stateLock) {
                        conn.connectionState == BleGattClientConnectionState.READY
                    }
                    if (!conn.connectedDeferred.isCompleted) {
                        val failCode = if (status != GattOperationQueue.GATT_SUCCESS) status else -1
                        conn.connectedDeferred.complete(failCode)
                    } else {
                        closeConnection(
                            conn = conn,
                            reason = BleGattDisconnectReason.REMOTE_DISCONNECTED,
                            message = "GATT disconnected (status=$status, newState=$newState)",
                            recordFailure = !isReady,
                        )
                    }
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    conn.connectedDeferred.complete(GattOperationQueue.GATT_SUCCESS)
                }
            }

            override fun onServicesDiscovered(handle: BleGattClientHandle, status: Int) {
                val routerAndToken = routerAndTokenIfMatches(conn, handle) ?: return
                routerAndToken.first.onServicesDiscovered(routerAndToken.second, status)
            }

            override fun onMtuChanged(handle: BleGattClientHandle, mtu: Int, status: Int) {
                val routerAndToken = routerAndTokenIfMatches(conn, handle) ?: return
                routerAndToken.first.onMtuChanged(routerAndToken.second, mtu, status)
            }

            override fun onCharacteristicRead(
                handle: BleGattClientHandle,
                characteristicUuid: UUID,
                value: ByteArray,
                status: Int,
            ) {
                val routerAndToken = routerAndTokenIfMatches(conn, handle) ?: return
                routerAndToken.first.onCharacteristicRead(
                    routerAndToken.second,
                    characteristicUuid,
                    value,
                    status,
                )
            }

            override fun onCharacteristicWrite(
                handle: BleGattClientHandle,
                characteristicUuid: UUID,
                status: Int,
            ) {
                val routerAndToken = routerAndTokenIfMatches(conn, handle) ?: return
                routerAndToken.first.onCharacteristicWrite(
                    routerAndToken.second,
                    characteristicUuid,
                    status,
                )
            }

            override fun onDescriptorRead(
                handle: BleGattClientHandle,
                characteristicUuid: UUID,
                descriptorUuid: UUID,
                value: ByteArray,
                status: Int,
            ) {
                val routerAndToken = routerAndTokenIfMatches(conn, handle) ?: return
                routerAndToken.first.onDescriptorRead(
                    routerAndToken.second,
                    characteristicUuid,
                    descriptorUuid,
                    value,
                    status,
                )
            }

            override fun onDescriptorWrite(
                handle: BleGattClientHandle,
                characteristicUuid: UUID,
                descriptorUuid: UUID,
                status: Int,
            ) {
                val routerAndToken = routerAndTokenIfMatches(conn, handle) ?: return
                routerAndToken.first.onDescriptorWrite(
                    routerAndToken.second,
                    characteristicUuid,
                    descriptorUuid,
                    status,
                )
            }

            override fun onCharacteristicChanged(
                handle: BleGattClientHandle,
                characteristicUuid: UUID,
                value: ByteArray,
            ) {
                val sinkAndMtu = synchronized(stateLock) {
                    if (activeConnection !== conn || conn.closed || conn.handle !== handle) {
                        return
                    }
                    if (conn.connectionState != BleGattClientConnectionState.READY) {
                        null
                    } else {
                        conn.inboundSink to conn.negotiatedMtu
                    }
                }
                if (sinkAndMtu == null) {
                    closeConnection(
                        conn = conn,
                        reason = BleGattDisconnectReason.PROTOCOL_VIOLATION,
                        message = "Received unsolicited characteristic indication before READY",
                        recordFailure = true,
                    )
                    return
                }
                val (sink, mtu) = sinkAndMtu
                val role = BleGattProfile.characteristicRoleForUuid(characteristicUuid)
                if (role == null || role !in INBOUND_CLIENT_ROLES) {
                    closeConnection(
                        conn = conn,
                        reason = BleGattDisconnectReason.PROTOCOL_VIOLATION,
                        message = "Inbound notification on unexpected characteristic $characteristicUuid",
                        recordFailure = true,
                    )
                    return
                }
                val maxAttPayload = mtu - BleProtocolConstants.ATT_HEADER_OVERHEAD_BYTES
                if (value.isEmpty() || value.size > maxAttPayload) {
                    closeConnection(
                        conn = conn,
                        reason = BleGattDisconnectReason.PROTOCOL_VIOLATION,
                        message = "Inbound chunk size ${value.size} outside 1..$maxAttPayload",
                        recordFailure = true,
                    )
                    return
                }
                if (sink != null) {
                    sink.onIncomingChunk(role, value.copyOf())
                }
            }
        }

    private inner class ClientLinkTransport(
        private val conn: ActiveConnection,
    ) : BleGattLinkTransport {
        override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
        override val attMtu: Int = conn.negotiatedMtu

        override suspend fun sendCharacteristicChunk(
            characteristicRole: BleCharacteristicRole,
            chunkBytes: ByteArray,
        ) {
            require(characteristicRole in OUTBOUND_CLIENT_ROLES) {
                "Client cannot write outbound chunk to $characteristicRole"
            }
            val maxAttPayload = attMtu - BleProtocolConstants.ATT_HEADER_OVERHEAD_BYTES
            require(chunkBytes.isNotEmpty() && chunkBytes.size <= maxAttPayload) {
                "Outbound chunk length ${chunkBytes.size} must be in 1..$maxAttPayload"
            }

            // Fail fast and tear down if Bluetooth turned off or permission was revoked before enqueue.
            val preCheckFailure = checkLocalRadioFailureReason()
            if (preCheckFailure != null) {
                closeConnection(
                    conn = conn,
                    reason = preCheckFailure,
                    message = "Local radio/permission unavailable before GATT write ($preCheckFailure)",
                    recordFailure = false,
                )
                throw IllegalStateException("GATT client link closed: $preCheckFailure")
            }

            val (queue, handle) = synchronized(stateLock) {
                if (isShutDown || activeConnection !== conn || conn.closed ||
                    conn.connectionState != BleGattClientConnectionState.READY
                ) {
                    throw IllegalStateException("GATT client link is not READY")
                }
                val q = conn.queue ?: throw IllegalStateException("GATT queue unavailable")
                val h = conn.handle ?: throw IllegalStateException("GATT handle unavailable")
                q to h
            }

            val payloadCopy = chunkBytes.copyOf()
            val charUuid = BleGattProfile.uuidForCharacteristicRole(characteristicRole)
            try {
                queue.writeCharacteristic(charUuid, operationTimeoutMs) {
                    requireRadioReadyOrThrow(conn)
                    handle.writeCharacteristic(characteristicRole, payloadCopy)
                }
            } catch (t: Throwable) {
                if (t is CancellationException && !queue.requiresConnectionTeardown()) {
                    throw t
                }
                val localReason = findLocalFailureReason(t)
                val closeReason = when {
                    localReason != null -> localReason
                    queue.requiresConnectionTeardown() -> BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN
                    else -> BleGattDisconnectReason.REMOTE_DISCONNECTED
                }
                closeConnection(
                    conn = conn,
                    reason = closeReason,
                    message = t.message ?: "GATT write failed ($closeReason)",
                    recordFailure = false,
                )
                throw t
            }
        }

        override suspend fun closeLink(reason: String) {
            closeConnection(
                conn = conn,
                reason = BleGattDisconnectReason.COMPLETED,
                message = reason,
                recordFailure = false,
            )
        }
    }

    private fun routerAndTokenIfMatches(
        conn: ActiveConnection,
        handle: BleGattClientHandle,
    ): Pair<GattConnectionCallbackRouter<Any>, GattConnectionToken>? =
        synchronized(stateLock) {
            if (activeConnection !== conn || conn.closed || conn.handle !== handle) {
                return null
            }
            val router = conn.callbackRouter ?: return null
            val token = conn.token ?: return null
            router to token
        }

    private fun checkLocalRadioFailureReason(): BleGattDisconnectReason? {
        val shutDownNow = synchronized(stateLock) { isShutDown }
        if (shutDownNow) {
            return BleGattDisconnectReason.SHUTDOWN
        }
        val sys = systemStateProvider()
        return when {
            !sys.isBluetoothEnabled -> BleGattDisconnectReason.BLUETOOTH_DISABLED
            !sys.permissionStatus.canConnectGatt -> BleGattDisconnectReason.PERMISSION_REVOKED
            else -> null
        }
    }

    private fun requireRadioReadyOrThrow(conn: ActiveConnection) {
        val localReason = checkLocalRadioFailureReason()
        if (localReason != null) {
            throw LocalRadioUnavailableException(
                reason = localReason,
                message = "Local BLE radio/permission unavailable ($localReason)",
            )
        }
        val connStillActive = synchronized(stateLock) {
            !isShutDown && activeConnection === conn && !conn.closed
        }
        if (!connStillActive) {
            throw IllegalStateException("Connection ${conn.generation} is no longer active")
        }
    }

    private fun findLocalFailureReason(throwable: Throwable): BleGattDisconnectReason? {
        val cause = throwable.cause
        return when {
            throwable is SecurityException || cause is SecurityException ->
                BleGattDisconnectReason.PERMISSION_REVOKED
            throwable is LocalRadioUnavailableException -> throwable.reason
            cause is LocalRadioUnavailableException -> cause.reason
            else -> checkLocalRadioFailureReason()
        }
    }

    private fun classifyFailureOutcome(
        queue: GattOperationQueue,
        throwable: Throwable,
        defaultReason: BleGattDisconnectReason,
    ): Pair<BleGattDisconnectReason, Boolean> {
        val localReason = findLocalFailureReason(throwable)
        if (localReason != null) {
            return localReason to false
        }
        val isTeardown = queue.requiresConnectionTeardown() ||
            throwable is GattOperationTimeoutException ||
            (throwable as? GattQueueClosedException)?.requiresConnectionTeardown == true
        return if (isTeardown) {
            BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN to true
        } else {
            defaultReason to true
        }
    }

    private fun transitionStateIfActive(
        conn: ActiveConnection,
        nextState: BleGattClientConnectionState,
    ): Boolean = synchronized(stateLock) {
        if (isShutDown || activeConnection !== conn || conn.closed) {
            return false
        }
        conn.connectionState = nextState
        publishStateLocked()
        true
    }

    private fun closeConnection(
        conn: ActiveConnection,
        reason: BleGattDisconnectReason,
        message: String,
        recordFailure: Boolean,
    ) {
        val queueToClose: GattOperationQueue?
        val handleToClose: BleGattClientHandle?
        val sinkToNotify: BleGattInboundSink?
        val fatalTeardown: Boolean

        synchronized(stateLock) {
            if (activeConnection !== conn || conn.closed) {
                return
            }
            conn.closed = true
            conn.finalCloseReason = reason
            conn.finalCloseMessage = message
            conn.connectionState = BleGattClientConnectionState.CLOSING
            queueToClose = conn.queue
            handleToClose = conn.handle
            sinkToNotify = conn.inboundSink
            conn.inboundSink = null
            fatalTeardown = queueToClose?.requiresConnectionTeardown() == true
            publishStateLocked()
        }

        if (!conn.connectedDeferred.isCompleted) {
            conn.connectedDeferred.complete(-1)
        }
        queueToClose?.close(
            reason = message,
            requiresConnectionTeardown = fatalTeardown || reason == BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN,
        )
        handleToClose?.disconnectAndClose()
        try {
            sinkToNotify?.onLinkClosed(message)
        } catch (_: Exception) {
            // Best-effort notification to attached session.
        }
        if (recordFailure) {
            peerDiscoveryManager.recordConnectionFailure(conn.peerAddress)
        }

        synchronized(stateLock) {
            if (activeConnection === conn) {
                activeConnection = null
            }
            _state.value = BleGattClientState(
                connectionState = BleGattClientConnectionState.DISCONNECTED,
                activePeerAddress = null,
                connectionGeneration = conn.generation,
                negotiatedMtu = conn.negotiatedMtu,
                isReadyForSession = false,
                lastDisconnectReason = reason,
                lastErrorMessage = message,
                lastQueueRequiredTeardown = fatalTeardown ||
                    reason == BleGattDisconnectReason.QUEUE_FATAL_TEARDOWN,
            )
        }
    }

    private fun failOrReturnExistingClose(
        conn: ActiveConnection,
        defaultReason: BleGattDisconnectReason,
        message: String,
        recordFailure: Boolean,
    ): BleGattConnectResult.Failed {
        val alreadyClosed = synchronized(stateLock) { conn.closed }
        if (alreadyClosed) {
            return connectionClosedResult(conn)
        }
        closeConnection(
            conn = conn,
            reason = defaultReason,
            message = message,
            recordFailure = recordFailure,
        )
        return BleGattConnectResult.Failed(defaultReason, message)
    }

    private fun connectionClosedResult(conn: ActiveConnection): BleGattConnectResult.Failed =
        synchronized(stateLock) {
            val reason = conn.finalCloseReason
                ?: _state.value.lastDisconnectReason
                ?: BleGattDisconnectReason.CLIENT_DISCONNECTED
            val msg = conn.finalCloseMessage
                ?: _state.value.lastErrorMessage
                ?: "Connection ${conn.generation} closed"
            BleGattConnectResult.Failed(reason, msg)
        }

    private fun publishStateLocked() {
        val conn = activeConnection
        if (conn == null) {
            _state.value = _state.value.copy(
                connectionState = BleGattClientConnectionState.DISCONNECTED,
                activePeerAddress = null,
                isReadyForSession = false,
            )
        } else {
            _state.value = BleGattClientState(
                connectionState = conn.connectionState,
                activePeerAddress = conn.peerAddress,
                connectionGeneration = conn.generation,
                negotiatedMtu = conn.negotiatedMtu,
                isReadyForSession = conn.connectionState == BleGattClientConnectionState.READY,
                lastDisconnectReason = null,
                lastErrorMessage = null,
                lastQueueRequiredTeardown = conn.queue?.requiresConnectionTeardown() == true,
            )
        }
    }

    companion object {
        private val SUBSCRIPTION_ROLES = listOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_TX,
            BleCharacteristicRole.TRANSFER_ACK,
        )

        private val OUTBOUND_CLIENT_ROLES = setOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_RX,
            BleCharacteristicRole.TRANSFER_ACK,
        )

        private val INBOUND_CLIENT_ROLES = setOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_TX,
            BleCharacteristicRole.TRANSFER_ACK,
        )
    }
}
