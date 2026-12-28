package com.meshrescue.app.communication.bluetooth

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GattOperationQueueTest {

    @Test
    fun fifoOrdering_executesOperationsStrictlyInSubmissionOrder() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val startedOrder = mutableListOf<String>()
        val startedIds = mutableListOf<Long>()

        val firstGate = CompletableDeferred<Long>()
        val secondGate = CompletableDeferred<Long>()
        val thirdGate = CompletableDeferred<Long>()

        val job1 = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_PEER_AUTH_UUID) { opId ->
                startedOrder.add("op1")
                startedIds.add(opId)
                firstGate.complete(opId)
                true
            }
        }
        val firstOpId = firstGate.await()

        val job2 = async {
            queue.readCharacteristic(BleProtocolConstants.CHAR_INVENTORY_UUID) { opId ->
                startedOrder.add("op2")
                startedIds.add(opId)
                secondGate.complete(opId)
                true
            }
        }
        val job3 = async {
            queue.configureNotificationOrIndication(BleProtocolConstants.CHAR_DATA_TX_UUID) { opId ->
                startedOrder.add("op3")
                startedIds.add(opId)
                thirdGate.complete(opId)
                true
            }
        }

        runCurrent()
        assertEquals(listOf("op1"), startedOrder)
        assertEquals(2, queue.pendingCount())
        assertEquals(firstOpId, queue.activeOperationId())

        assertTrue(
            queue.onCharacteristicWrite(
                gattToken,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        job1.await()

        val secondOpId = secondGate.await()
        runCurrent()
        assertEquals(listOf("op1", "op2"), startedOrder)
        assertEquals(1, queue.pendingCount())
        assertEquals(secondOpId, queue.activeOperationId())

        val readPayload = byteArrayOf(0x01, 0x02, 0x03)
        assertTrue(
            queue.onCharacteristicRead(
                gattToken,
                BleProtocolConstants.CHAR_INVENTORY_UUID,
                readPayload,
                status = 0,
            ),
        )
        assertArrayEquals(readPayload, job2.await())

        thirdGate.await()
        runCurrent()
        assertEquals(listOf("op1", "op2", "op3"), startedOrder)
        assertEquals(0, queue.pendingCount())

        assertTrue(
            queue.onDescriptorWrite(
                gattToken,
                BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID,
                status = 0,
            ),
        )
        job3.await()
        assertNull(queue.activeOperationId())
        assertTrue(startedIds[0] < startedIds[1] && startedIds[1] < startedIds[2])
        assertEquals(GattQueueState.OPEN, queue.state())
    }

    @Test
    fun concurrencySerialization_neverExceedsOneInFlightOperation() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val currentInFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        val jobs = (1..20).map { idx ->
            async {
                queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                    val inFlight = currentInFlight.incrementAndGet()
                    maxInFlight.updateAndGet { prev -> maxOf(prev, inFlight) }
                    launch {
                        delay(10L)
                        currentInFlight.decrementAndGet()
                        queue.onCharacteristicWrite(
                            gattToken,
                            BleProtocolConstants.CHAR_DATA_RX_UUID,
                            status = 0,
                        )
                    }
                    true
                }
                idx
            }
        }

        val completed = jobs.awaitAll()
        assertEquals((1..20).toList(), completed)
        assertEquals(1, maxInFlight.get())
        assertEquals(0, currentInFlight.get())
        assertNull(queue.activeOperationId())
    }

    @Test
    fun timeout_failsClosedRequiresTeardownFailsQueuedWaitersAndRejectsSameKeyAndroidCallback() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 1_000L)
        val op1Started = CompletableDeferred<Long>()
        val op2Initiated = AtomicBoolean(false)

        val job1 = async {
            runCatching {
                queue.writeCharacteristic(
                    BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                    timeoutMs = 500L,
                ) { opId ->
                    op1Started.complete(opId)
                    true
                }
            }
        }
        val op1Id = op1Started.await()

        val job2 = async {
            runCatching {
                queue.writeCharacteristic(
                    BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                    timeoutMs = 1_000L,
                ) {
                    op2Initiated.set(true)
                    true
                }
            }
        }

        advanceTimeBy(499L)
        runCurrent()
        assertEquals(op1Id, queue.activeOperationId())
        assertEquals(GattQueueState.OPEN, queue.state())

        advanceTimeBy(2L)
        runCurrent()

        val err1 = job1.await().exceptionOrNull()
        assertTrue(err1 is GattOperationTimeoutException)
        assertTrue((err1 as GattOperationTimeoutException).requiresConnectionTeardown)
        assertEquals(op1Id, err1.operationId)

        // Queued same-key operation MUST NOT start after ambiguous timeout.
        assertFalse(op2Initiated.get())
        val err2 = job2.await().exceptionOrNull()
        assertTrue(err2 is GattQueueClosedException)
        assertTrue((err2 as GattQueueClosedException).requiresConnectionTeardown)

        // Queue is permanently terminal and requires connection teardown.
        assertEquals(GattQueueState.FATAL_TEARDOWN_REQUIRED, queue.state())
        assertTrue(queue.isClosed())
        assertTrue(queue.requiresConnectionTeardown())
        assertNull(queue.activeOperationId())
        assertEquals(0, queue.pendingCount())

        // Delayed Android callback for the same characteristic must be rejected.
        assertFalse(
            queue.onCharacteristicWrite(
                gattToken,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )

        // Subsequent operations cannot recover the tainted queue.
        try {
            queue.discoverServices { true }
            fail("Expected GattQueueClosedException")
        } catch (expected: GattQueueClosedException) {
            assertTrue(expected.requiresConnectionTeardown)
        }
    }

    @Test
    fun activeCancellationAfterInitiation_failsClosedAndRejectsSameKeyAndroidCallback() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val op1Started = CompletableDeferred<Unit>()
        val op2Initiated = AtomicBoolean(false)

        val job1 = launch {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                op1Started.complete(Unit)
                true
            }
        }
        op1Started.await()

        val job2 = async {
            runCatching {
                queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                    op2Initiated.set(true)
                    true
                }
            }
        }

        runCurrent()
        assertEquals(1, queue.pendingCount())

        // Cancelling active op1 mid-flight leaves an ambiguous native op in Android.
        job1.cancel(CancellationException("Caller cancelled mid-flight"))
        runCurrent()

        assertEquals(GattQueueState.FATAL_TEARDOWN_REQUIRED, queue.state())
        assertTrue(queue.requiresConnectionTeardown())
        assertTrue(queue.isClosed())
        assertNull(queue.activeOperationId())
        assertFalse(op2Initiated.get())

        val err2 = job2.await().exceptionOrNull()
        assertTrue(err2 is GattQueueClosedException)
        assertTrue((err2 as GattQueueClosedException).requiresConnectionTeardown)

        // Delayed same-key callback must be rejected.
        assertFalse(
            queue.onCharacteristicWrite(
                gattToken,
                BleProtocolConstants.CHAR_DATA_RX_UUID,
                status = 0,
            ),
        )
    }

    @Test
    fun cancellingQueuedCallerBeforeInitiation_removesWaiterAndPreservesOpenQueue() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val firstStarted = CompletableDeferred<Unit>()
        val thirdStarted = CompletableDeferred<Unit>()

        val job1 = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_PEER_AUTH_UUID) {
                firstStarted.complete(Unit)
                true
            }
        }
        firstStarted.await()

        val job2 = async {
            queue.readCharacteristic(BleProtocolConstants.CHAR_INVENTORY_UUID) {
                fail("Cancelled queued operation must not initiate")
                true
            }
        }
        val job3 = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                thirdStarted.complete(Unit)
                true
            }
        }

        runCurrent()
        assertEquals(2, queue.pendingCount())

        job2.cancel(CancellationException("Queued caller timed out locally"))
        runCurrent()
        assertEquals(1, queue.pendingCount())
        assertEquals(GattQueueState.OPEN, queue.state())

        assertTrue(
            queue.onCharacteristicWrite(
                gattToken,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        job1.await()

        thirdStarted.await()
        assertTrue(
            queue.onCharacteristicWrite(
                gattToken,
                BleProtocolConstants.CHAR_DATA_RX_UUID,
                status = 0,
            ),
        )
        job3.await()
        assertEquals(GattQueueState.OPEN, queue.state())
    }

    @Test
    fun duplicateCallbacks_secondCallbackReturnsFalseAndDoesNotAffectNextSameKeyOp() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val op1Started = CompletableDeferred<Unit>()
        val op2Started = CompletableDeferred<Unit>()

        val job1 = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                op1Started.complete(Unit)
                true
            }
        }
        op1Started.await()

        // First callback completes op1; immediate duplicate before coroutine yields returns false.
        assertTrue(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        assertFalse(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        job1.await()

        // Idle duplicate also returns false.
        assertFalse(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )

        val job2 = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                op2Started.complete(Unit)
                true
            }
        }
        op2Started.await()

        assertTrue(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        assertFalse(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        job2.await()
    }

    @Test
    fun timeoutVsCallbackRace_isMutuallyExclusiveAcrossConcurrentIterations() = runBlocking {
        withContext(Dispatchers.Default) {
            repeat(150) { iteration ->
                val gattToken = "race-$iteration"
                val timeoutMs = 2L
                val queue = GattOperationQueue(
                    connectionToken = gattToken,
                    defaultTimeoutMs = timeoutMs,
                )
                val initiated = CompletableDeferred<Unit>()
                val callbackAccepted = AtomicBoolean(false)

                val opJob = async {
                    runCatching {
                        queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID, timeoutMs) {
                            initiated.complete(Unit)
                            true
                        }
                    }
                }
                initiated.await()

                val racerJob = launch {
                    delay(if (iteration % 2 == 0) 1L else 2L)
                    callbackAccepted.set(
                        queue.onCharacteristicWrite(
                            gattToken,
                            BleProtocolConstants.CHAR_DATA_RX_UUID,
                            status = 0,
                        ),
                    )
                }

                val opResult = opJob.await()
                racerJob.join()

                if (callbackAccepted.get()) {
                    assertTrue(
                        "Iteration $iteration: callback accepted yet op failed: ${opResult.exceptionOrNull()}",
                        opResult.isSuccess,
                    )
                    assertEquals(GattQueueState.OPEN, queue.state())
                    assertFalse(queue.requiresConnectionTeardown())
                } else {
                    val err = opResult.exceptionOrNull()
                    assertTrue(
                        "Iteration $iteration: callback rejected yet expected timeout, got $err",
                        err is GattOperationTimeoutException,
                    )
                    assertEquals(GattQueueState.FATAL_TEARDOWN_REQUIRED, queue.state())
                    assertTrue(queue.requiresConnectionTeardown())
                }
            }
        }
    }

    @Test
    fun closeDuringInitiation_failsOperationImmediatelyAndRejectsLateCallback() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 10_000L)

        val job1 = async {
            runCatching {
                queue.writeCharacteristic(BleProtocolConstants.CHAR_PEER_AUTH_UUID) {
                    // Disconnect closes the queue mid-initiation before initiate returns true.
                    assertTrue(queue.close("Disconnected during initiation"))
                    true
                }
            }
        }

        runCurrent()
        val err1 = job1.await().exceptionOrNull()
        assertTrue(err1 is GattQueueClosedException)
        assertNull(queue.activeOperationId())
        assertTrue(queue.isClosed())
        assertFalse(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_PEER_AUTH_UUID, status = 0),
        )
    }

    @Test
    fun concurrentEnqueueVsClose_neverHangsAndLeavesQueueEmpty() = runBlocking {
        withContext(Dispatchers.Default) {
            repeat(50) { round ->
                val token = "concurrent-$round"
                val queue = GattOperationQueue(connectionToken = token, defaultTimeoutMs = 5_000L)
                val jobs = (1..16).map {
                    async {
                        runCatching {
                            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) { opId ->
                                launch {
                                    delay(1L)
                                    queue.completeSuccess(
                                        connectionToken = token,
                                        operationId = opId,
                                        key = GattCallbackKey(
                                            GattOperationType.WRITE_CHARACTERISTIC,
                                            BleProtocolConstants.CHAR_DATA_RX_UUID,
                                        ),
                                    )
                                }
                                true
                            }
                        }
                    }
                }
                delay(1L)
                assertTrue(queue.close("Concurrent close"))
                assertFalse(queue.close("Idempotent second close"))
                val results = jobs.awaitAll()
                results.forEach { result ->
                    if (result.isFailure) {
                        assertTrue(result.exceptionOrNull() is GattQueueClosedException)
                    }
                }
                assertTrue(queue.isClosed())
                assertNull(queue.activeOperationId())
                assertEquals(0, queue.pendingCount())
            }
        }
    }

    @Test
    fun callbacksAfterDisconnectClose_allReturnFalse() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val started = CompletableDeferred<Long>()

        val job = async {
            runCatching {
                queue.writeCharacteristic(BleProtocolConstants.CHAR_PEER_AUTH_UUID) { opId ->
                    started.complete(opId)
                    true
                }
            }
        }
        val activeId = started.await()

        assertTrue(queue.close("Disconnected"))
        advanceUntilIdle()
        assertTrue(job.await().exceptionOrNull() is GattQueueClosedException)

        assertFalse(queue.onServicesDiscovered(gattToken, status = 0))
        assertFalse(queue.onMtuChanged(gattToken, mtu = 247, status = 0))
        assertFalse(
            queue.onCharacteristicRead(
                gattToken,
                BleProtocolConstants.CHAR_INVENTORY_UUID,
                byteArrayOf(1),
                status = 0,
            ),
        )
        assertFalse(
            queue.onCharacteristicWrite(
                gattToken,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        assertFalse(
            queue.onDescriptorRead(
                gattToken,
                BleProtocolConstants.CHAR_INVENTORY_UUID,
                BleGattProfile.CCCD_UUID,
                byteArrayOf(1),
                status = 0,
            ),
        )
        assertFalse(
            queue.onDescriptorWrite(
                gattToken,
                BleProtocolConstants.CHAR_DATA_TX_UUID,
                BleGattProfile.CCCD_UUID,
                status = 0,
            ),
        )
        assertFalse(
            queue.completeSuccess(
                gattToken,
                activeId,
                GattCallbackKey(
                    GattOperationType.WRITE_CHARACTERISTIC,
                    BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                ),
            ),
        )
        assertFalse(
            queue.completeFailure(
                gattToken,
                activeId,
                GattCallbackKey(
                    GattOperationType.WRITE_CHARACTERISTIC,
                    BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                ),
                status = 133,
            ),
        )
    }

    @Test
    fun wrongConnectionTokenAndCallbackRouter_rejectMismatchedConnection() = runTest {
        val gattA = Any()
        val gattB = Any()
        val queue = GattOperationQueue(connectionToken = gattA, defaultTimeoutMs = 5_000L)
        val router = GattConnectionCallbackRouter(boundConnection = gattA, queue = queue)
        val started = CompletableDeferred<Long>()

        val job = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) { opId ->
                started.complete(opId)
                true
            }
        }
        val activeId = started.await()

        // Wrong connection token directly and via callback router must be ignored.
        assertFalse(
            queue.onCharacteristicWrite(gattB, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        assertFalse(
            router.onCharacteristicWrite(gattB, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        assertEquals(activeId, queue.activeOperationId())

        // Correct connection completes it cleanly.
        assertTrue(
            router.onCharacteristicWrite(gattA, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 0),
        )
        job.await()
        assertNull(queue.activeOperationId())
    }

    @Test
    fun oldConnectionCallbackAfterReconnect_rejectedByClosedOldQueueAndBoundNewQueue() = runTest {
        val oldConn = Any()
        val newConn = Any()
        val oldQueue = GattOperationQueue(connectionToken = oldConn, defaultTimeoutMs = 5_000L)
        val oldStarted = CompletableDeferred<Unit>()
        val oldJob = async {
            runCatching {
                oldQueue.writeCharacteristic(BleProtocolConstants.CHAR_PEER_AUTH_UUID) {
                    oldStarted.complete(Unit)
                    true
                }
            }
        }
        oldStarted.await()
        oldQueue.close("Link dropped before reconnect")
        assertTrue(oldJob.await().exceptionOrNull() is GattQueueClosedException)

        val newQueue = GattOperationQueue(connectionToken = newConn, defaultTimeoutMs = 5_000L)
        val newRouter = GattConnectionCallbackRouter(boundConnection = newConn, queue = newQueue)
        val newStarted = CompletableDeferred<Long>()
        val newJob = async {
            newQueue.writeCharacteristic(BleProtocolConstants.CHAR_PEER_AUTH_UUID) { opId ->
                newStarted.complete(opId)
                true
            }
        }
        val newOpId = newStarted.await()

        // Delayed callback carrying oldConn must fail on both oldQueue and newQueue/newRouter.
        assertFalse(
            oldQueue.onCharacteristicWrite(
                oldConn,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        assertFalse(
            newQueue.onCharacteristicWrite(
                oldConn,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        assertFalse(
            newRouter.onCharacteristicWrite(
                oldConn,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        assertEquals(newOpId, newQueue.activeOperationId())

        assertTrue(
            newRouter.onCharacteristicWrite(
                newConn,
                BleProtocolConstants.CHAR_PEER_AUTH_UUID,
                status = 0,
            ),
        )
        newJob.await()
    }

    @Test
    fun synchronousInitiationFailuresAndStatusError_advanceQueueSafely() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val secondStarted = CompletableDeferred<Unit>()
        val thirdStarted = CompletableDeferred<Unit>()

        // 1. initiate returns false even if a broken caller invoked completeSuccess synchronously.
        val job1 = async {
            runCatching {
                queue.readDescriptor(
                    characteristicUuid = BleProtocolConstants.CHAR_INVENTORY_UUID,
                    descriptorUuid = BleGattProfile.CCCD_UUID,
                ) { opId ->
                    queue.completeSuccess(
                        connectionToken = gattToken,
                        operationId = opId,
                        key = GattCallbackKey(
                            GattOperationType.READ_DESCRIPTOR,
                            BleProtocolConstants.CHAR_INVENTORY_UUID,
                            BleGattProfile.CCCD_UUID,
                        ),
                        result = GattOperationResult.Bytes(byteArrayOf(0x02)),
                    )
                    false
                }
            }
        }
        // 2. Non-zero status error propagates GattStatusException and advances.
        val job2 = async {
            runCatching {
                queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                    secondStarted.complete(Unit)
                    true
                }
            }
        }
        // 3. Third op completes cleanly.
        val job3 = async {
            queue.discoverServices {
                thirdStarted.complete(Unit)
                true
            }
        }

        val err1 = job1.await().exceptionOrNull()
        assertTrue(err1 is GattOperationInitiationException)

        secondStarted.await()
        assertTrue(
            queue.onCharacteristicWrite(gattToken, BleProtocolConstants.CHAR_DATA_RX_UUID, status = 133),
        )
        val err2 = job2.await().exceptionOrNull()
        assertTrue(err2 is GattStatusException)
        assertEquals(133, (err2 as GattStatusException).status)

        thirdStarted.await()
        assertTrue(queue.onServicesDiscovered(gattToken, status = 0))
        job3.await()
        assertEquals(GattQueueState.OPEN, queue.state())
    }

    @Test
    fun synchronousCallbackInsideInitiate_completesWithoutStalling() = runTest {
        val gattToken = Any()
        val queue = GattOperationQueue(connectionToken = gattToken, defaultTimeoutMs = 5_000L)
        val syncRead = byteArrayOf(0x7F, 0x10)

        val readJob = async {
            queue.readCharacteristic(BleProtocolConstants.CHAR_INVENTORY_UUID) {
                assertTrue(
                    queue.onCharacteristicRead(
                        gattToken,
                        BleProtocolConstants.CHAR_INVENTORY_UUID,
                        syncRead,
                        status = 0,
                    ),
                )
                true
            }
        }
        val writeJob = async {
            queue.writeCharacteristic(BleProtocolConstants.CHAR_DATA_RX_UUID) {
                assertTrue(
                    queue.onCharacteristicWrite(
                        gattToken,
                        BleProtocolConstants.CHAR_DATA_RX_UUID,
                        status = 0,
                    ),
                )
                true
            }
        }

        assertArrayEquals(syncRead, readJob.await())
        writeJob.await()
        assertNull(queue.activeOperationId())
    }

    @Test
    fun serverNotificationQueue_enforcesFifoAndOneInFlightAcrossDevices() = runTest {
        val server = Any()
        val wrongServer = Any()
        val deviceA = "AA:BB:CC:DD:EE:01"
        val deviceB = "AA:BB:CC:DD:EE:02"
        val serverQueue = GattServerNotificationQueue(serverToken = server, defaultTimeoutMs = 5_000L)
        val router = GattServerCallbackRouter<Any, Any>(boundServer = server, queue = serverQueue)
        val currentInFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val sendOrder = mutableListOf<String>()

        val jobs = (1..12).map { index ->
            val targetDevice = if (index % 2 == 1) deviceA else deviceB
            async {
                serverQueue.sendNotificationOrIndication(
                    deviceToken = targetDevice,
                    characteristicUuid = BleProtocolConstants.CHAR_DATA_TX_UUID,
                    confirm = true,
                ) {
                    val inFlight = currentInFlight.incrementAndGet()
                    maxInFlight.updateAndGet { prev -> maxOf(prev, inFlight) }
                    sendOrder.add("$index:$targetDevice")
                    launch {
                        delay(5L)
                        // Wrong server or wrong device must never complete the indication.
                        val otherDevice = if (targetDevice == deviceA) deviceB else deviceA
                        assertFalse(router.onNotificationSent(wrongServer, targetDevice, status = 0))
                        assertFalse(router.onNotificationSent(server, otherDevice, status = 0))
                        currentInFlight.decrementAndGet()
                        assertTrue(router.onNotificationSent(server, targetDevice, status = 0))
                    }
                    true
                }
                index
            }
        }

        assertEquals((1..12).toList(), jobs.awaitAll())
        assertEquals(1, maxInFlight.get())
        assertEquals(0, currentInFlight.get())
        assertEquals(12, sendOrder.size)
        assertNull(serverQueue.activeOperationId())
        assertEquals(GattQueueState.OPEN, serverQueue.state())
    }

    @Test
    fun serverNotificationQueue_timeoutAndDisconnectCleanupFailSafely() = runTest {
        val server = Any()
        val deviceA = "AA:BB:CC:DD:EE:01"
        val deviceB = "AA:BB:CC:DD:EE:02"
        val deviceC = "AA:BB:CC:DD:EE:03"

        // Part 1: cancelPendingForDevice removes disconnected deviceB waiters while active A & C finish.
        val healthyQueue = GattServerNotificationQueue(serverToken = server, defaultTimeoutMs = 5_000L)
        val firstActive = CompletableDeferred<Unit>()
        val jobA = async {
            healthyQueue.sendNotificationOrIndication(
                deviceToken = deviceA,
                characteristicUuid = BleProtocolConstants.CHAR_PEER_AUTH_UUID,
            ) {
                firstActive.complete(Unit)
                true
            }
        }
        firstActive.await()
        val jobB = async {
            runCatching {
                healthyQueue.sendNotificationOrIndication(
                    deviceToken = deviceB,
                    characteristicUuid = BleProtocolConstants.CHAR_DATA_TX_UUID,
                ) {
                    fail("Disconnected deviceB notification must not initiate")
                    true
                }
            }
        }
        val cStarted = CompletableDeferred<Unit>()
        val jobC = async {
            healthyQueue.sendNotificationOrIndication(
                deviceToken = deviceC,
                characteristicUuid = BleProtocolConstants.CHAR_DATA_TX_UUID,
            ) {
                cStarted.complete(Unit)
                true
            }
        }

        runCurrent()
        assertEquals(1, healthyQueue.cancelPendingForDevice(deviceB, "Device B disconnected"))
        assertTrue(jobB.await().exceptionOrNull() is GattQueueClosedException)

        assertTrue(healthyQueue.onNotificationSent(server, deviceA, status = 0))
        jobA.await()
        cStarted.await()
        assertTrue(healthyQueue.onNotificationSent(server, deviceC, status = 0))
        jobC.await()
        assertEquals(GattQueueState.OPEN, healthyQueue.state())

        // Part 2: Indication timeout fails closed, fails queued waiters, and rejects late callback.
        val timeoutQueue = GattServerNotificationQueue(serverToken = server, defaultTimeoutMs = 400L)
        val activeTimed = CompletableDeferred<Unit>()
        val timeoutJob1 = async {
            runCatching {
                timeoutQueue.sendNotificationOrIndication(
                    deviceToken = deviceA,
                    characteristicUuid = BleProtocolConstants.CHAR_DATA_TX_UUID,
                ) {
                    activeTimed.complete(Unit)
                    true
                }
            }
        }
        activeTimed.await()
        val queuedOnTimedOutServer = async {
            runCatching {
                timeoutQueue.sendNotificationOrIndication(
                    deviceToken = deviceB,
                    characteristicUuid = BleProtocolConstants.CHAR_DATA_TX_UUID,
                ) { true }
            }
        }

        advanceTimeBy(401L)
        runCurrent()

        val err1 = timeoutJob1.await().exceptionOrNull()
        assertTrue(err1 is GattOperationTimeoutException)
        assertTrue((err1 as GattOperationTimeoutException).requiresConnectionTeardown)
        val err2 = queuedOnTimedOutServer.await().exceptionOrNull()
        assertTrue(err2 is GattQueueClosedException)
        assertTrue((err2 as GattQueueClosedException).requiresConnectionTeardown)
        assertEquals(GattQueueState.FATAL_TEARDOWN_REQUIRED, timeoutQueue.state())
        assertTrue(timeoutQueue.requiresConnectionTeardown())
        assertFalse(timeoutQueue.onNotificationSent(server, deviceA, status = 0))
        assertFalse(timeoutQueue.close("Already failed closed"))
    }

    @Test
    fun gattProfileSpecs_andApi24To36DispatchHelpers_matchProtocolAndProtectByteArrays() {
        assertEquals(5, BleGattProfile.characteristicSpecs.size)
        assertEquals(
            BleCharacteristicRole.entries.toSet(),
            BleGattProfile.characteristicSpecs.map { it.role }.toSet(),
        )

        val peerAuth = BleGattProfile.specForRole(BleCharacteristicRole.PEER_AUTH)
        assertEquals(BleProtocolConstants.CHAR_PEER_AUTH_UUID, peerAuth.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            peerAuth.properties,
        )
        assertEquals(BluetoothGattCharacteristic.PERMISSION_WRITE, peerAuth.permissions)
        assertTrue(peerAuth.requiresCccd)

        val inventory = BleGattProfile.specForRole(BleCharacteristicRole.INVENTORY)
        assertEquals(BleProtocolConstants.CHAR_INVENTORY_UUID, inventory.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            inventory.properties,
        )
        assertEquals(
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            inventory.permissions,
        )
        assertTrue(inventory.requiresCccd)

        val dataTx = BleGattProfile.specForRole(BleCharacteristicRole.DATA_TX)
        assertEquals(BleProtocolConstants.CHAR_DATA_TX_UUID, dataTx.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_INDICATE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            dataTx.properties,
        )
        assertEquals(BluetoothGattCharacteristic.PERMISSION_READ, dataTx.permissions)
        assertTrue(dataTx.requiresCccd)

        val dataRx = BleGattProfile.specForRole(BleCharacteristicRole.DATA_RX)
        assertEquals(BleProtocolConstants.CHAR_DATA_RX_UUID, dataRx.uuid)
        assertEquals(BluetoothGattCharacteristic.PROPERTY_WRITE, dataRx.properties)
        assertEquals(BluetoothGattCharacteristic.PERMISSION_WRITE, dataRx.permissions)
        assertFalse(dataRx.requiresCccd)
        assertEquals(0, dataRx.cccdPermissions)

        val transferAck = BleGattProfile.specForRole(BleCharacteristicRole.TRANSFER_ACK)
        assertEquals(BleProtocolConstants.CHAR_TRANSFER_ACK_UUID, transferAck.uuid)
        assertEquals(
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            transferAck.properties,
        )
        assertEquals(
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            transferAck.permissions,
        )
        assertTrue(transferAck.requiresCccd)

        for (spec in BleGattProfile.characteristicSpecs) {
            assertEquals(spec.role, BleGattProfile.characteristicRoleForUuid(spec.uuid))
            assertEquals(spec.uuid, BleGattProfile.uuidForCharacteristicRole(spec.role))
            assertEquals(spec.requiresCccd, BleGattProfile.requiresCccd(spec.role))
            if (spec.requiresCccd) {
                assertEquals(
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    spec.cccdPermissions,
                )
            }
        }
        assertNull(
            BleGattProfile.characteristicRoleForUuid(UUID.fromString("00000000-0000-0000-0000-000000000000")),
        )

        // Verify API 24-32 vs API 33-36 overload branching and defensive copies.
        assertFalse(BleGattProfile.usesApi33TypedGattOverloads(24))
        assertFalse(BleGattProfile.usesApi33TypedGattOverloads(32))
        assertTrue(BleGattProfile.usesApi33TypedGattOverloads(33))
        assertTrue(BleGattProfile.usesApi33TypedGattOverloads(36))

        var legacyWrites = 0
        var modernWrites = 0
        var modernStatus = BluetoothStatusCodes.SUCCESS
        val inputPayload = byteArrayOf(0x11, 0x22, 0x33)
        var capturedPayload: ByteArray? = null

        val bridge = object : GattWriteAndNotifyBridge {
            override fun writeCharacteristicModern(value: ByteArray, writeType: Int): Int {
                modernWrites++
                capturedPayload = value
                return modernStatus
            }

            override fun writeCharacteristicLegacy(value: ByteArray, writeType: Int): Boolean {
                legacyWrites++
                capturedPayload = value
                return true
            }

            override fun writeDescriptorModern(value: ByteArray): Int = modernStatus
            override fun writeDescriptorLegacy(value: ByteArray): Boolean = true
            override fun notifyCharacteristicChangedModern(confirm: Boolean, value: ByteArray): Int =
                modernStatus
            override fun notifyCharacteristicChangedLegacy(confirm: Boolean, value: ByteArray): Boolean =
                true
        }

        assertTrue(
            BleGattProfile.dispatchWriteCharacteristic(
                sdkInt = 32,
                value = inputPayload,
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                bridge = bridge,
            ),
        )
        assertEquals(1, legacyWrites)
        assertEquals(0, modernWrites)
        // Mutating caller buffer after dispatch must not alter captured defensive copy.
        inputPayload[0] = 0x99.toByte()
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), capturedPayload)

        assertTrue(
            BleGattProfile.dispatchWriteCharacteristic(
                sdkInt = 33,
                value = byteArrayOf(0x44),
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                bridge = bridge,
            ),
        )
        assertEquals(1, modernWrites)

        modernStatus = 201 // Non-SUCCESS status must translate to false.
        assertFalse(
            BleGattProfile.dispatchWriteCharacteristic(
                sdkInt = 36,
                value = byteArrayOf(0x44),
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                bridge = bridge,
            ),
        )
        assertFalse(
            BleGattProfile.dispatchWriteDescriptor(
                sdkInt = 36,
                value = byteArrayOf(0x02, 0x00),
                bridge = bridge,
            ),
        )
        assertFalse(
            BleGattProfile.dispatchNotifyCharacteristicChanged(
                sdkInt = 36,
                confirm = true,
                value = byteArrayOf(0x55),
                bridge = bridge,
            ),
        )
        assertTrue(
            BleGattProfile.dispatchNotifyCharacteristicChanged(
                sdkInt = 24,
                confirm = true,
                value = byteArrayOf(0x55),
                bridge = bridge,
            ),
        )
    }
}
