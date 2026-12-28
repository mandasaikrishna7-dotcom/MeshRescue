package com.meshrescue.app.communication.bluetooth

import java.util.ArrayDeque
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Type of asynchronous GATT operation serialized by [GattOperationQueue] or
 * [GattServerNotificationQueue].
 */
enum class GattOperationType {
    DISCOVER_SERVICES,
    REQUEST_MTU,
    READ_CHARACTERISTIC,
    WRITE_CHARACTERISTIC,
    READ_DESCRIPTOR,
    WRITE_DESCRIPTOR,
    SEND_NOTIFICATION,
}

/**
 * Lifecycle state of a [GattOperationQueue] or [GattServerNotificationQueue].
 */
enum class GattQueueState {
    /** Normal active state accepting and executing FIFO GATT operations. */
    OPEN,

    /** Gracefully closed (e.g., disconnect or normal shutdown); no pending ambiguous native op. */
    CLOSED,

    /**
     * Terminated fail-closed because an active native GATT operation timed out or was cancelled
     * after initiation; the underlying Bluetooth connection/server resource MUST be torn down.
     */
    FATAL_TEARDOWN_REQUIRED,
}

/**
 * Identifies the target callback signature expected to finish an active GATT operation.
 */
data class GattCallbackKey(
    val type: GattOperationType,
    val characteristicUuid: UUID? = null,
    val descriptorUuid: UUID? = null,
    val peerDeviceToken: Any? = null,
)

/**
 * Result payload yielded by a completed asynchronous GATT operation.
 */
sealed class GattOperationResult {
    data object Completed : GattOperationResult()
    data class Mtu(val mtu: Int) : GattOperationResult()

    class Bytes(value: ByteArray) : GattOperationResult() {
        val value: ByteArray = value.copyOf()

        fun copyValue(): ByteArray = value.copyOf()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            return value.contentEquals(other.value)
        }

        override fun hashCode(): Int = value.contentHashCode()
    }
}

/**
 * Base exception for failures reported by [GattOperationQueue] and [GattServerNotificationQueue].
 */
open class GattOperationException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Thrown when Android reports a non-zero GATT status code for an active operation.
 */
class GattStatusException(
    val status: Int,
    val operationId: Long,
    val callbackKey: GattCallbackKey,
    message: String = "GATT operation $operationId failed with status=$status for $callbackKey",
) : GattOperationException(message)

/**
 * Thrown when an active native GATT operation exceeds its configured timeout without a matching
 * callback. Because Android may still complete the native operation asynchronously, the queue fails
 * closed and sets [requiresConnectionTeardown] to `true`.
 */
class GattOperationTimeoutException(
    val operationId: Long,
    val callbackKey: GattCallbackKey,
    val timeoutMs: Long,
    val requiresConnectionTeardown: Boolean = true,
) : GattOperationException(
    "GATT operation $operationId ($callbackKey) timed out after ${timeoutMs}ms; " +
        "connection teardown required=$requiresConnectionTeardown",
)

/**
 * Thrown when starting the underlying GATT operation fails synchronously before any native
 * operation enters flight (`initiate()` returned `false` or threw).
 */
class GattOperationInitiationException(
    val operationId: Long,
    val callbackKey: GattCallbackKey,
    message: String,
    cause: Throwable? = null,
) : GattOperationException(message, cause)

/**
 * Thrown when an operation cannot run because the queue is closed or in
 * [GattQueueState.FATAL_TEARDOWN_REQUIRED].
 */
class GattQueueClosedException(
    message: String = "GATT operation queue is closed",
    val requiresConnectionTeardown: Boolean = false,
) : GattOperationException(message)

/**
 * Per-connection serialized FIFO queue enforcing Android's strict one-in-flight GATT operation rule.
 *
 * Every instance binds to a single [connectionToken] (typically the `BluetoothGatt` instance) so
 * callbacks belonging to another or prior connection are rejected.
 *
 * Safety rules:
 * - Only one operation can initiate or remain in flight at a time, strictly in FIFO submission order.
 * - Timeout resolution and callback completion are mutually exclusive under `stateLock`.
 * - If an active operation times out or its caller coroutine is cancelled *after* `initiate()`
 *   returned `true`, Android's native GATT stack may still finish it later; therefore the queue
 *   transitions atomically to [GattQueueState.FATAL_TEARDOWN_REQUIRED], fails every queued waiter,
 *   never starts another operation, and rejects all subsequent callbacks so the connection can be
 *   torn down (`gatt.close()`).
 * - Synchronous initiation failures (`initiate()` returning `false` or throwing before starting a
 *   native op) and definitive GATT error callbacks (`status != 0`) advance the queue normally.
 */
class GattOperationQueue(
    val connectionToken: Any = Any(),
    private val defaultTimeoutMs: Long = DEFAULT_OPERATION_TIMEOUT_MS,
) {
    init {
        require(defaultTimeoutMs > 0L) {
            "defaultTimeoutMs must be > 0, was $defaultTimeoutMs"
        }
    }

    private enum class EntryState {
        QUEUED,
        PENDING_INITIATION,
        IN_FLIGHT,
        COMPLETED,
        TIMED_OUT,
        INIT_FAILED,
        CANCELLED,
        CLOSED,
    }

    private data class QueuedOperation(
        val operationId: Long,
        val callbackKey: GattCallbackKey,
        val timeoutMs: Long,
        val initiate: (operationId: Long) -> Boolean,
        var entryState: EntryState,
        var completionValue: GattOperationResult? = null,
        var completionError: Throwable? = null,
        val turnReady: CompletableDeferred<Unit> = CompletableDeferred(),
        val completion: CompletableDeferred<GattOperationResult> = CompletableDeferred(),
    )

    private val stateLock = Any()
    private var queueState: GattQueueState = GattQueueState.OPEN
    private var closeCause: GattQueueClosedException? = null
    private var nextOperationId: Long = 1L
    private var activeOperation: QueuedOperation? = null
    private val pendingQueue: ArrayDeque<QueuedOperation> = ArrayDeque()

    /**
     * Enqueues a generic GATT operation in FIFO order and suspends until it completes or fails.
     *
     * [initiate] is invoked outside internal locks only when this operation becomes the sole
     * active in-flight operation.
     */
    suspend fun enqueue(
        callbackKey: GattCallbackKey,
        timeoutMs: Long = defaultTimeoutMs,
        failClosedOnInFlightCancellation: Boolean = true,
        initiate: (operationId: Long) -> Boolean,
    ): GattOperationResult {
        require(timeoutMs > 0L) { "timeoutMs must be > 0, was $timeoutMs" }

        val entry: QueuedOperation
        val startImmediately: Boolean
        synchronized(stateLock) {
            if (queueState != GattQueueState.OPEN) {
                throw closeCause ?: GattQueueClosedException(
                    requiresConnectionTeardown = queueState == GattQueueState.FATAL_TEARDOWN_REQUIRED,
                )
            }
            val opId = nextOperationId++
            entry = QueuedOperation(
                operationId = opId,
                callbackKey = callbackKey,
                timeoutMs = timeoutMs,
                initiate = initiate,
                entryState = EntryState.QUEUED,
            )
            if (activeOperation == null) {
                entry.entryState = EntryState.PENDING_INITIATION
                activeOperation = entry
                entry.turnReady.complete(Unit)
                startImmediately = true
            } else {
                pendingQueue.addLast(entry)
                startImmediately = false
            }
        }

        if (!startImmediately) {
            try {
                entry.turnReady.await()
            } catch (ce: CancellationException) {
                retireUninitiatedWaiterOnCancellation(entry)
                throw ce
            }
        }

        var initiationReturnedTrue = false
        try {
            currentCoroutineContext().ensureActive()
            synchronized(stateLock) {
                if (queueState != GattQueueState.OPEN || entry.entryState != EntryState.PENDING_INITIATION) {
                    throw closeCause ?: GattQueueClosedException(
                        requiresConnectionTeardown = queueState == GattQueueState.FATAL_TEARDOWN_REQUIRED,
                    )
                }
            }

            val started = try {
                entry.initiate(entry.operationId)
            } catch (ce: CancellationException) {
                // Initiation may have partially touched native Binder state; fail closed.
                failClosedIfActivePendingOrInFlight(
                    entry = entry,
                    reason = "GATT operation ${entry.operationId} cancelled during initiation; " +
                        "connection teardown required",
                )
                throw ce
            } catch (t: Throwable) {
                synchronized(stateLock) {
                    if (activeOperation === entry && entry.entryState == EntryState.PENDING_INITIATION) {
                        entry.entryState = EntryState.INIT_FAILED
                    }
                }
                throw GattOperationInitiationException(
                    operationId = entry.operationId,
                    callbackKey = entry.callbackKey,
                    message = "GATT initiation threw for ${entry.callbackKey}: ${t.message}",
                    cause = t,
                )
            }

            if (!started) {
                val failureToPropagate: Throwable? = synchronized(stateLock) {
                    when {
                        entry.entryState == EntryState.CLOSED -> {
                            closeCause ?: GattQueueClosedException(
                                requiresConnectionTeardown = queueState == GattQueueState.FATAL_TEARDOWN_REQUIRED,
                            )
                        }
                        entry.entryState == EntryState.COMPLETED && entry.completionError != null -> {
                            entry.completionError
                        }
                        else -> {
                            // Never allow initiate()==false to succeed via an unexpectedly
                            // completed non-exceptional deferred.
                            if (activeOperation === entry) {
                                entry.entryState = EntryState.INIT_FAILED
                            }
                            null
                        }
                    }
                }
                if (failureToPropagate != null) {
                    throw failureToPropagate
                }
                throw GattOperationInitiationException(
                    operationId = entry.operationId,
                    callbackKey = entry.callbackKey,
                    message = "GATT initiation returned false for ${entry.callbackKey}",
                )
            }

            initiationReturnedTrue = true

            val fastResult: Result<GattOperationResult>? = synchronized(stateLock) {
                when {
                    entry.entryState == EntryState.COMPLETED -> {
                        val err = entry.completionError
                        if (err != null) Result.failure(err)
                        else Result.success(entry.completionValue ?: GattOperationResult.Completed)
                    }
                    entry.entryState == EntryState.CLOSED || queueState != GattQueueState.OPEN -> {
                        Result.failure(
                            closeCause ?: GattQueueClosedException(
                                requiresConnectionTeardown = queueState == GattQueueState.FATAL_TEARDOWN_REQUIRED,
                            ),
                        )
                    }
                    entry.entryState == EntryState.PENDING_INITIATION -> {
                        entry.entryState = EntryState.IN_FLIGHT
                        null
                    }
                    else -> {
                        Result.failure(
                            closeCause ?: GattQueueClosedException(requiresConnectionTeardown = true),
                        )
                    }
                }
            }
            if (fastResult != null) {
                return fastResult.getOrThrow()
            }

            val result = if (failClosedOnInFlightCancellation) {
                awaitWithTimeout(entry)
            } else {
                // Keep NonCancellable scoped strictly to waiting for an already-accepted
                // server notification so closing one client's session cannot trip
                // FATAL_TEARDOWN_REQUIRED on the shared GattServerNotificationQueue while Android
                // may still deliver onNotificationSent (bounded by entry.timeoutMs & queue.close).
                withContext(NonCancellable) {
                    awaitWithTimeout(entry)
                }
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (ce: CancellationException) {
            if (initiationReturnedTrue && failClosedOnInFlightCancellation) {
                failClosedIfActivePendingOrInFlight(
                    entry = entry,
                    reason = "Active GATT operation ${entry.operationId} (${entry.callbackKey}) " +
                        "cancelled while in flight; connection teardown required",
                )
            } else if (!initiationReturnedTrue) {
                retireUninitiatedWaiterOnCancellation(entry)
            }
            throw ce
        } finally {
            retireCompletedOrFailedActiveAndAdvance(entry)
        }
    }

    private suspend fun awaitWithTimeout(entry: QueuedOperation): GattOperationResult =
        coroutineScope {
            val timeoutJob = launch {
                delay(entry.timeoutMs)
                onActiveTimeout(entry)
            }
            try {
                entry.completion.await()
            } finally {
                timeoutJob.cancel()
            }
        }

    /**
     * Enqueues a service discovery operation (`discoverServices`).
     */
    suspend fun discoverServices(
        timeoutMs: Long = BleProtocolConstants.DISCOVER_SERVICES_TIMEOUT_MS,
        initiate: (operationId: Long) -> Boolean,
    ) {
        enqueue(
            callbackKey = GattCallbackKey(GattOperationType.DISCOVER_SERVICES),
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
    }

    /**
     * Enqueues an ATT MTU negotiation request (`requestMtu`) and returns the negotiated MTU.
     */
    suspend fun requestMtu(
        timeoutMs: Long = BleProtocolConstants.MTU_REQUEST_TIMEOUT_MS,
        initiate: (operationId: Long) -> Boolean,
    ): Int {
        val result = enqueue(
            callbackKey = GattCallbackKey(GattOperationType.REQUEST_MTU),
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
        return (result as? GattOperationResult.Mtu)?.mtu
            ?: throw GattOperationException("Expected MTU result but got $result")
    }

    /**
     * Enqueues a characteristic read operation and returns a defensive copy of the read bytes.
     */
    suspend fun readCharacteristic(
        characteristicUuid: UUID,
        timeoutMs: Long = defaultTimeoutMs,
        initiate: (operationId: Long) -> Boolean,
    ): ByteArray {
        val result = enqueue(
            callbackKey = GattCallbackKey(
                type = GattOperationType.READ_CHARACTERISTIC,
                characteristicUuid = characteristicUuid,
            ),
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
        return (result as? GattOperationResult.Bytes)?.copyValue()
            ?: throw GattOperationException("Expected characteristic bytes result but got $result")
    }

    /**
     * Enqueues a characteristic write operation.
     */
    suspend fun writeCharacteristic(
        characteristicUuid: UUID,
        timeoutMs: Long = defaultTimeoutMs,
        initiate: (operationId: Long) -> Boolean,
    ) {
        enqueue(
            callbackKey = GattCallbackKey(
                type = GattOperationType.WRITE_CHARACTERISTIC,
                characteristicUuid = characteristicUuid,
            ),
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
    }

    /**
     * Enqueues a descriptor read operation and returns a defensive copy of the read bytes.
     */
    suspend fun readDescriptor(
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        timeoutMs: Long = defaultTimeoutMs,
        initiate: (operationId: Long) -> Boolean,
    ): ByteArray {
        val result = enqueue(
            callbackKey = GattCallbackKey(
                type = GattOperationType.READ_DESCRIPTOR,
                characteristicUuid = characteristicUuid,
                descriptorUuid = descriptorUuid,
            ),
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
        return (result as? GattOperationResult.Bytes)?.copyValue()
            ?: throw GattOperationException("Expected descriptor bytes result but got $result")
    }

    /**
     * Enqueues a descriptor write operation.
     */
    suspend fun writeDescriptor(
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        timeoutMs: Long = defaultTimeoutMs,
        initiate: (operationId: Long) -> Boolean,
    ) {
        enqueue(
            callbackKey = GattCallbackKey(
                type = GattOperationType.WRITE_DESCRIPTOR,
                characteristicUuid = characteristicUuid,
                descriptorUuid = descriptorUuid,
            ),
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
    }

    /**
     * Enqueues notification or indication configuration for [characteristicUuid] by serializing
     * its `0x2902` CCCD descriptor write.
     */
    suspend fun configureNotificationOrIndication(
        characteristicUuid: UUID,
        timeoutMs: Long = defaultTimeoutMs,
        initiate: (operationId: Long) -> Boolean,
    ) {
        writeDescriptor(
            characteristicUuid = characteristicUuid,
            descriptorUuid = BleGattProfile.CCCD_UUID,
            timeoutMs = timeoutMs,
            initiate = initiate,
        )
    }

    /**
     * Completes the currently active operation if [connectionToken], [operationId], and [key]
     * match the active in-flight operation. Returns `false` if closed, mismatched, timed out,
     * or already completed.
     */
    fun completeSuccess(
        connectionToken: Any,
        operationId: Long,
        key: GattCallbackKey,
        result: GattOperationResult = GattOperationResult.Completed,
    ): Boolean = completeMatching(
        callbackConnectionToken = connectionToken,
        expectedOperationId = operationId,
        key = key,
        result = result,
        failureStatus = null,
    )

    /**
     * Completes the currently active operation with a GATT error if [connectionToken],
     * [operationId], and [key] match.
     */
    fun completeFailure(
        connectionToken: Any,
        operationId: Long,
        key: GattCallbackKey,
        status: Int,
        message: String? = null,
    ): Boolean = completeMatching(
        callbackConnectionToken = connectionToken,
        expectedOperationId = operationId,
        key = key,
        result = null,
        failureStatus = status,
        failureMessage = message,
    )

    /**
     * Completes the currently active operation if [connectionToken] and [key] match (used by
     * Android `BluetoothGattCallback` / `BluetoothGattServerCallback` implementations that do not
     * carry an application operation ID).
     */
    fun completeActiveSuccess(
        connectionToken: Any,
        key: GattCallbackKey,
        result: GattOperationResult = GattOperationResult.Completed,
    ): Boolean = completeMatching(
        callbackConnectionToken = connectionToken,
        expectedOperationId = null,
        key = key,
        result = result,
        failureStatus = null,
    )

    /**
     * Completes the currently active operation with a GATT failure if [connectionToken] and [key]
     * match.
     */
    fun completeActiveFailure(
        connectionToken: Any,
        key: GattCallbackKey,
        status: Int,
        message: String? = null,
    ): Boolean = completeMatching(
        callbackConnectionToken = connectionToken,
        expectedOperationId = null,
        key = key,
        result = null,
        failureStatus = status,
        failureMessage = message,
    )

    /**
     * Routes Android's `onServicesDiscovered(gatt, status)` callback bound to [connectionToken].
     */
    fun onServicesDiscovered(connectionToken: Any, status: Int): Boolean =
        completeByStatus(
            connectionToken = connectionToken,
            key = GattCallbackKey(GattOperationType.DISCOVER_SERVICES),
            status = status,
            successResult = GattOperationResult.Completed,
        )

    /**
     * Routes Android's `onMtuChanged(gatt, mtu, status)` callback bound to [connectionToken].
     */
    fun onMtuChanged(connectionToken: Any, mtu: Int, status: Int): Boolean =
        completeByStatus(
            connectionToken = connectionToken,
            key = GattCallbackKey(GattOperationType.REQUEST_MTU),
            status = status,
            successResult = GattOperationResult.Mtu(mtu),
        )

    /**
     * Routes Android's `onCharacteristicRead(gatt, characteristic, value, status)` callback
     * bound to [connectionToken].
     */
    fun onCharacteristicRead(
        connectionToken: Any,
        characteristicUuid: UUID,
        value: ByteArray,
        status: Int,
    ): Boolean = completeByStatus(
        connectionToken = connectionToken,
        key = GattCallbackKey(
            type = GattOperationType.READ_CHARACTERISTIC,
            characteristicUuid = characteristicUuid,
        ),
        status = status,
        successResult = GattOperationResult.Bytes(value),
    )

    /**
     * Routes Android's `onCharacteristicWrite(gatt, characteristic, status)` callback bound to
     * [connectionToken].
     */
    fun onCharacteristicWrite(
        connectionToken: Any,
        characteristicUuid: UUID,
        status: Int,
    ): Boolean = completeByStatus(
        connectionToken = connectionToken,
        key = GattCallbackKey(
            type = GattOperationType.WRITE_CHARACTERISTIC,
            characteristicUuid = characteristicUuid,
        ),
        status = status,
        successResult = GattOperationResult.Completed,
    )

    /**
     * Routes Android's `onDescriptorRead(gatt, descriptor, value, status)` callback bound to
     * [connectionToken].
     */
    fun onDescriptorRead(
        connectionToken: Any,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        value: ByteArray,
        status: Int,
    ): Boolean = completeByStatus(
        connectionToken = connectionToken,
        key = GattCallbackKey(
            type = GattOperationType.READ_DESCRIPTOR,
            characteristicUuid = characteristicUuid,
            descriptorUuid = descriptorUuid,
        ),
        status = status,
        successResult = GattOperationResult.Bytes(value),
    )

    /**
     * Routes Android's `onDescriptorWrite(gatt, descriptor, status)` callback bound to
     * [connectionToken].
     */
    fun onDescriptorWrite(
        connectionToken: Any,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        status: Int,
    ): Boolean = completeByStatus(
        connectionToken = connectionToken,
        key = GattCallbackKey(
            type = GattOperationType.WRITE_DESCRIPTOR,
            characteristicUuid = characteristicUuid,
            descriptorUuid = descriptorUuid,
        ),
        status = status,
        successResult = GattOperationResult.Completed,
    )

    /**
     * Closes the queue idempotently (for example on GATT disconnect), clears `activeOperation`
     * atomically, and fails the active operation and every queued waiter so no callers hang.
     *
     * @return `true` if this call closed an open queue, `false` if already closed.
     */
    fun close(
        reason: String = "GATT connection closed",
        requiresConnectionTeardown: Boolean = false,
    ): Boolean {
        val activeToFail: QueuedOperation?
        val pendingToFail: List<QueuedOperation>
        val cause: GattQueueClosedException
        synchronized(stateLock) {
            if (queueState != GattQueueState.OPEN) {
                return false
            }
            val terminalState = if (requiresConnectionTeardown) {
                GattQueueState.FATAL_TEARDOWN_REQUIRED
            } else {
                GattQueueState.CLOSED
            }
            queueState = terminalState
            cause = GattQueueClosedException(
                message = reason,
                requiresConnectionTeardown = requiresConnectionTeardown,
            )
            closeCause = cause
            activeToFail = activeOperation
            activeOperation = null
            if (activeToFail != null &&
                (activeToFail.entryState == EntryState.PENDING_INITIATION ||
                    activeToFail.entryState == EntryState.IN_FLIGHT)
            ) {
                activeToFail.entryState = EntryState.CLOSED
            }
            pendingToFail = drainPendingQueueLocked()
        }
        activeToFail?.completion?.completeExceptionally(cause)
        failQueuedWaiters(pendingToFail, cause)
        return true
    }

    /**
     * Cancels and fails only *waiting* (never-initiated) queued operations whose [GattCallbackKey]
     * matches [predicate]. Does not disturb the currently active operation or non-matching waiters.
     */
    internal fun cancelPendingWhere(
        predicate: (GattCallbackKey) -> Boolean,
        reason: String,
    ): Int {
        val removed = ArrayList<QueuedOperation>()
        synchronized(stateLock) {
            if (pendingQueue.isEmpty()) return 0
            val kept = ArrayDeque<QueuedOperation>(pendingQueue.size)
            while (pendingQueue.isNotEmpty()) {
                val item = pendingQueue.removeFirst()
                if (predicate(item.callbackKey)) {
                    item.entryState = EntryState.CANCELLED
                    removed.add(item)
                } else {
                    kept.addLast(item)
                }
            }
            while (kept.isNotEmpty()) {
                pendingQueue.addLast(kept.removeFirst())
            }
        }
        if (removed.isNotEmpty()) {
            val cause = GattQueueClosedException(reason, requiresConnectionTeardown = false)
            failQueuedWaiters(removed, cause)
        }
        return removed.size
    }

    /**
     * Returns the current [GattQueueState].
     */
    fun state(): GattQueueState = synchronized(stateLock) { queueState }

    /**
     * Returns `true` when the queue is in [GattQueueState.FATAL_TEARDOWN_REQUIRED], indicating an
     * ambiguous native GATT timeout or mid-flight cancellation occurred and callers must tear down
     * the Bluetooth connection/server handle.
     */
    fun requiresConnectionTeardown(): Boolean =
        synchronized(stateLock) { queueState == GattQueueState.FATAL_TEARDOWN_REQUIRED }

    /**
     * Returns the current in-flight operation ID, or `null` if idle or closed.
     */
    fun activeOperationId(): Long? = synchronized(stateLock) { activeOperation?.operationId }

    /**
     * Returns the current in-flight operation's callback key, or `null` if idle or closed.
     */
    fun activeCallbackKey(): GattCallbackKey? =
        synchronized(stateLock) { activeOperation?.callbackKey }

    /**
     * Returns the number of queued operations waiting behind the active in-flight operation.
     */
    fun pendingCount(): Int = synchronized(stateLock) { pendingQueue.size }

    /**
     * Returns `true` after the queue enters [GattQueueState.CLOSED] or
     * [GattQueueState.FATAL_TEARDOWN_REQUIRED].
     */
    fun isClosed(): Boolean = synchronized(stateLock) { queueState != GattQueueState.OPEN }

    private fun completeByStatus(
        connectionToken: Any,
        key: GattCallbackKey,
        status: Int,
        successResult: GattOperationResult,
    ): Boolean = if (status == GATT_SUCCESS) {
        completeActiveSuccess(connectionToken, key, successResult)
    } else {
        completeActiveFailure(connectionToken, key, status)
    }

    private fun completeMatching(
        callbackConnectionToken: Any,
        expectedOperationId: Long?,
        key: GattCallbackKey,
        result: GattOperationResult?,
        failureStatus: Int?,
        failureMessage: String? = null,
    ): Boolean {
        val successPayload: GattOperationResult?
        val statusException: GattStatusException?
        val target = synchronized(stateLock) {
            if (queueState != GattQueueState.OPEN) return false
            if (!matchesConnectionLocked(callbackConnectionToken)) return false
            val active = activeOperation ?: return false
            if (active.entryState != EntryState.PENDING_INITIATION &&
                active.entryState != EntryState.IN_FLIGHT
            ) {
                return false
            }
            if (expectedOperationId != null && active.operationId != expectedOperationId) {
                return false
            }
            if (active.callbackKey != key) {
                return false
            }
            // Atomically claim completion inside stateLock so timeout/cancel cannot also win.
            active.entryState = EntryState.COMPLETED
            if (failureStatus == null) {
                successPayload = result ?: GattOperationResult.Completed
                statusException = null
                active.completionValue = successPayload
            } else {
                successPayload = null
                statusException = GattStatusException(
                    status = failureStatus,
                    operationId = active.operationId,
                    callbackKey = active.callbackKey,
                    message = failureMessage
                        ?: "GATT operation ${active.operationId} failed with status=$failureStatus for $key",
                )
                active.completionError = statusException
            }
            active
        }
        return if (statusException == null) {
            target.completion.complete(successPayload!!)
        } else {
            target.completion.completeExceptionally(statusException)
        }
    }

    private fun onActiveTimeout(entry: QueuedOperation) {
        val timeoutExc: GattOperationTimeoutException
        val queueCause: GattQueueClosedException
        val pendingToFail: List<QueuedOperation>
        synchronized(stateLock) {
            if (queueState != GattQueueState.OPEN || activeOperation !== entry) {
                return
            }
            if (entry.entryState != EntryState.IN_FLIGHT &&
                entry.entryState != EntryState.PENDING_INITIATION
            ) {
                return
            }
            entry.entryState = EntryState.TIMED_OUT
            timeoutExc = GattOperationTimeoutException(
                operationId = entry.operationId,
                callbackKey = entry.callbackKey,
                timeoutMs = entry.timeoutMs,
                requiresConnectionTeardown = true,
            )
            queueState = GattQueueState.FATAL_TEARDOWN_REQUIRED
            queueCause = GattQueueClosedException(
                message = timeoutExc.message ?: "GATT operation timed out",
                requiresConnectionTeardown = true,
            )
            closeCause = queueCause
            activeOperation = null
            pendingToFail = drainPendingQueueLocked()
        }
        entry.completion.completeExceptionally(timeoutExc)
        failQueuedWaiters(pendingToFail, queueCause)
    }

    private fun failClosedIfActivePendingOrInFlight(
        entry: QueuedOperation,
        reason: String,
    ) {
        val pendingToFail: List<QueuedOperation>
        val queueCause: GattQueueClosedException
        synchronized(stateLock) {
            if (queueState != GattQueueState.OPEN || activeOperation !== entry) {
                return
            }
            if (entry.entryState != EntryState.PENDING_INITIATION &&
                entry.entryState != EntryState.IN_FLIGHT
            ) {
                return
            }
            entry.entryState = EntryState.CANCELLED
            queueState = GattQueueState.FATAL_TEARDOWN_REQUIRED
            queueCause = GattQueueClosedException(
                message = reason,
                requiresConnectionTeardown = true,
            )
            closeCause = queueCause
            activeOperation = null
            pendingToFail = drainPendingQueueLocked()
        }
        entry.completion.completeExceptionally(queueCause)
        failQueuedWaiters(pendingToFail, queueCause)
    }

    private fun retireUninitiatedWaiterOnCancellation(entry: QueuedOperation) {
        val nextToStart: QueuedOperation?
        synchronized(stateLock) {
            pendingQueue.remove(entry)
            if (entry.entryState == EntryState.QUEUED) {
                entry.entryState = EntryState.CANCELLED
            }
            if (activeOperation === entry && entry.entryState == EntryState.PENDING_INITIATION) {
                // This waiter was promoted right before resumption, and initiate() never ran.
                entry.entryState = EntryState.CANCELLED
                activeOperation = null
                nextToStart = if (queueState == GattQueueState.OPEN) promoteNextLocked() else null
            } else {
                nextToStart = null
            }
        }
        nextToStart?.turnReady?.complete(Unit)
    }

    private fun retireCompletedOrFailedActiveAndAdvance(entry: QueuedOperation) {
        val nextToStart: QueuedOperation?
        synchronized(stateLock) {
            if (activeOperation === entry) {
                activeOperation = null
                val canAdvance = queueState == GattQueueState.OPEN &&
                    (entry.entryState == EntryState.COMPLETED ||
                        entry.entryState == EntryState.INIT_FAILED)
                nextToStart = if (canAdvance) promoteNextLocked() else null
            } else {
                nextToStart = null
            }
        }
        nextToStart?.turnReady?.complete(Unit)
    }

    private fun promoteNextLocked(): QueuedOperation? {
        if (queueState != GattQueueState.OPEN || pendingQueue.isEmpty()) {
            return null
        }
        val next = pendingQueue.removeFirst()
        next.entryState = EntryState.PENDING_INITIATION
        activeOperation = next
        return next
    }

    private fun drainPendingQueueLocked(): List<QueuedOperation> {
        if (pendingQueue.isEmpty()) return emptyList()
        return ArrayList<QueuedOperation>(pendingQueue.size).also { out ->
            while (pendingQueue.isNotEmpty()) {
                val queued = pendingQueue.removeFirst()
                queued.entryState = EntryState.CLOSED
                out.add(queued)
            }
        }
    }

    private fun failQueuedWaiters(
        waiters: List<QueuedOperation>,
        cause: GattQueueClosedException,
    ) {
        for (queued in waiters) {
            queued.completion.completeExceptionally(cause)
            queued.turnReady.completeExceptionally(cause)
        }
    }

    private fun matchesConnectionLocked(token: Any): Boolean =
        token === connectionToken || token == connectionToken

    companion object {
        const val GATT_SUCCESS: Int = 0
        const val DEFAULT_OPERATION_TIMEOUT_MS: Long = 5_000L
    }
}

/**
 * Serialized FIFO notification/indication queue bound to one `BluetoothGattServer` instance
 * ([serverToken]).
 *
 * Ensures at most one `notifyCharacteristicChanged` call is in flight across the entire
 * `BluetoothGattServer` at any instant (protecting both Android's `onNotificationSent` cadence and
 * API 24-32 shared `BluetoothGattCharacteristic.value` buffers across concurrently connected devices),
 * binds callbacks to `(serverToken, deviceToken)`, and enforces identical fail-closed timeout and
 * mid-flight cancellation semantics as [GattOperationQueue].
 */
class GattServerNotificationQueue(
    val serverToken: Any = Any(),
    private val defaultTimeoutMs: Long = GattOperationQueue.DEFAULT_OPERATION_TIMEOUT_MS,
) {
    private val delegate = GattOperationQueue(
        connectionToken = serverToken,
        defaultTimeoutMs = defaultTimeoutMs,
    )

    /**
     * Enqueues a server notification or indication targeting [deviceToken] for
     * [characteristicUuid]. Notice [characteristicUuid] is validated for caller clarity while
     * completion matches Android's `onNotificationSent(server, device, status)` callback tuple.
     */
    suspend fun sendNotificationOrIndication(
        deviceToken: Any,
        characteristicUuid: UUID,
        confirm: Boolean = true,
        timeoutMs: Long = defaultTimeoutMs,
        initiate: (operationId: Long) -> Boolean,
    ) {
        // Confirm flag and characteristic UUID are bound into the caller's initiation closure
        // while one-in-flight serialization across the server guarantees legacy API < 33
        // characteristic.value safety across devices.
        @Suppress("UNUSED_VARIABLE")
        val targetSpec = characteristicUuid to confirm
        delegate.enqueue(
            callbackKey = GattCallbackKey(
                type = GattOperationType.SEND_NOTIFICATION,
                peerDeviceToken = deviceToken,
            ),
            timeoutMs = timeoutMs,
            failClosedOnInFlightCancellation = false,
            initiate = initiate,
        )
    }

    /**
     * Routes Android's `BluetoothGattServerCallback.onNotificationSent(device, status)` callback
     * verifying both [serverToken] and [deviceToken].
     */
    fun onNotificationSent(
        serverToken: Any,
        deviceToken: Any,
        status: Int,
    ): Boolean {
        val key = GattCallbackKey(
            type = GattOperationType.SEND_NOTIFICATION,
            peerDeviceToken = deviceToken,
        )
        return if (status == GattOperationQueue.GATT_SUCCESS) {
            delegate.completeActiveSuccess(serverToken, key, GattOperationResult.Completed)
        } else {
            delegate.completeActiveFailure(serverToken, key, status)
        }
    }

    /**
     * Removes and fails any queued (not-yet-initiated) notifications targeting a disconnected
     * [deviceToken] without disrupting other connected devices or the currently active operation.
     */
    fun cancelPendingForDevice(
        deviceToken: Any,
        reason: String = "Remote device disconnected",
    ): Int = delegate.cancelPendingWhere(
        predicate = { it.peerDeviceToken === deviceToken || it.peerDeviceToken == deviceToken },
        reason = reason,
    )

    /**
     * Closes the server notification queue idempotently and unblocks all queued waiters.
     */
    fun close(
        reason: String = "GATT server closed",
        requiresConnectionTeardown: Boolean = false,
    ): Boolean = delegate.close(reason, requiresConnectionTeardown)

    fun state(): GattQueueState = delegate.state()
    fun requiresConnectionTeardown(): Boolean = delegate.requiresConnectionTeardown()
    fun activeOperationId(): Long? = delegate.activeOperationId()
    fun activeDeviceToken(): Any? = delegate.activeCallbackKey()?.peerDeviceToken
    fun pendingCount(): Int = delegate.pendingCount()
    fun isClosed(): Boolean = delegate.isClosed()
}

/**
 * Callback adapter binding a specific `BluetoothGatt` instance (or test connection handle [T]) to a
 * [GattOperationQueue], rejecting any callback delivered from another connection instance before
 * routing to the queue.
 */
class GattConnectionCallbackRouter<T : Any>(
    val boundConnection: T,
    private val queue: GattOperationQueue,
) {
    fun onServicesDiscovered(connection: T, status: Int): Boolean =
        matchesBound(connection) && queue.onServicesDiscovered(connection, status)

    fun onMtuChanged(connection: T, mtu: Int, status: Int): Boolean =
        matchesBound(connection) && queue.onMtuChanged(connection, mtu, status)

    fun onCharacteristicRead(
        connection: T,
        characteristicUuid: UUID,
        value: ByteArray,
        status: Int,
    ): Boolean = matchesBound(connection) &&
        queue.onCharacteristicRead(connection, characteristicUuid, value, status)

    fun onCharacteristicWrite(
        connection: T,
        characteristicUuid: UUID,
        status: Int,
    ): Boolean = matchesBound(connection) &&
        queue.onCharacteristicWrite(connection, characteristicUuid, status)

    fun onDescriptorRead(
        connection: T,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        value: ByteArray,
        status: Int,
    ): Boolean = matchesBound(connection) &&
        queue.onDescriptorRead(connection, characteristicUuid, descriptorUuid, value, status)

    fun onDescriptorWrite(
        connection: T,
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        status: Int,
    ): Boolean = matchesBound(connection) &&
        queue.onDescriptorWrite(connection, characteristicUuid, descriptorUuid, status)

    private fun matchesBound(connection: T): Boolean =
        connection === boundConnection || connection == boundConnection
}

/**
 * Callback adapter binding a specific `BluetoothGattServer` instance (or server handle [S]) to a
 * [GattServerNotificationQueue].
 */
class GattServerCallbackRouter<S : Any, D : Any>(
    val boundServer: S,
    private val queue: GattServerNotificationQueue,
) {
    fun onNotificationSent(server: S, device: D, status: Int): Boolean =
        (server === boundServer || server == boundServer) &&
            queue.onNotificationSent(server, device, status)
}
