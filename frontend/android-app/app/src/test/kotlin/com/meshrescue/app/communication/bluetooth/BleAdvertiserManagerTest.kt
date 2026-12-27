package com.meshrescue.app.communication.bluetooth

import android.Manifest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAdvertiserManagerTest {

  private class FakeAdvertiserBackend(
    private val autoSucceed: Boolean = true,
    private val returnNullHandle: Boolean = false,
    private val failSynchronouslyErrorCode: Int? = null,
    private val throwOnStop: Boolean = false,
  ) : BleAdvertiserBackend {
    data class StartedCall(
      val generation: Long,
      val powerTier: BleAdPowerTier,
      val serviceData: ByteArray,
      val callbacks: BleAdvertiserCallbacks,
    )

    val startedCalls = Collections.synchronizedList(mutableListOf<StartedCall>())
    val stoppedGenerations = Collections.synchronizedList(mutableListOf<Long>())

    override fun startAdvertising(
      generation: Long,
      powerTier: BleAdPowerTier,
      serviceData: ByteArray,
      callbacks: BleAdvertiserCallbacks,
    ): BleAdvertiserHandle? {
      startedCalls.add(StartedCall(generation, powerTier, serviceData.copyOf(), callbacks))
      if (returnNullHandle) return null
      if (failSynchronouslyErrorCode != null) {
        callbacks.onStartFailure(generation, failSynchronouslyErrorCode)
      } else if (autoSucceed) {
        callbacks.onStartSuccess(generation)
      }
      return object : BleAdvertiserHandle {
        override fun stop() {
          stoppedGenerations.add(generation)
          if (throwOnStop) throw IllegalStateException("Simulated stop failure")
        }
      }
    }
  }

  private class FakeRotationScheduler : BleRotationScheduler {
    data class ScheduledTask(
      val delayMs: Long,
      val task: Runnable,
      var cancelled: Boolean = false,
      var executed: Boolean = false,
    )

    val scheduledTasks = Collections.synchronizedList(mutableListOf<ScheduledTask>())
    var shutdownCalls = 0

    override fun schedule(
      delayMs: Long,
      task: Runnable,
    ): BleTimerHandle {
      val entry = ScheduledTask(delayMs, task)
      scheduledTasks.add(entry)
      return BleTimerHandle { entry.cancelled = true }
    }

    override fun shutdown() {
      shutdownCalls++
      scheduledTasks.forEach { it.cancelled = true }
    }

    fun activeTasks(): List<ScheduledTask> = scheduledTasks.filter { !it.cancelled && !it.executed }

    fun fireLatestActiveTask(): Boolean {
      val entry = activeTasks().lastOrNull() ?: return false
      entry.executed = true
      entry.task.run()
      return true
    }
  }

  private fun readySystemState(
    adapterState: BleAdapterState = BleAdapterState.ON,
    isBluetoothEnabled: Boolean = true,
    canAdvertisePermission: Boolean = true,
    hasBleFeature: Boolean = true,
    hasAdvertiser: Boolean = true,
    advertiseStartFailureCode: Int? = null,
  ): BleSystemState {
    val perms =
      if (canAdvertisePermission) {
        setOf(Manifest.permission.BLUETOOTH_ADVERTISE)
      } else {
        emptySet()
      }
    val permissionStatus =
      BlePermissionPolicy.evaluate(
        sdkInt = 34,
        isBluetoothEnabled = isBluetoothEnabled,
        isLocationEnabled = true,
        isPermissionGranted = { it in perms },
      )
    val capabilityStatus =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = hasBleFeature,
          hasBluetoothAdapter = adapterState != BleAdapterState.UNAVAILABLE,
          isBluetoothEnabled = isBluetoothEnabled,
          hasLeScanner = true,
          hasLeAdvertiser = hasAdvertiser && isBluetoothEnabled,
          isMultipleAdvertisementSupported = true,
          gattServerSupportState = GattServerSupportState.UNPROBED,
          advertiseStartFailureCode = advertiseStartFailureCode,
        ),
      )
    return BleSystemState(
      adapterState = adapterState,
      permissionStatus = permissionStatus,
      capabilityStatus = capabilityStatus,
      advertiseStartFailureCode = advertiseStartFailureCode,
    )
  }

  @Test
  fun permissionAndCapabilityChecks_blockAdvertisingBeforeCallingBackend() {
    val backend = FakeAdvertiserBackend()
    val scheduler = FakeRotationScheduler()
    var state = readySystemState(isBluetoothEnabled = false, adapterState = BleAdapterState.OFF)
    val manager =
      BleAdvertiserManager(
        systemStateProvider = { state },
        backend = backend,
        rotationScheduler = scheduler,
      )

    assertFalse(manager.startAdvertising(BleAdvertiseRequest()))
    assertTrue(manager.state.value is BleAdvertiserState.Unavailable)
    assertTrue(backend.startedCalls.isEmpty())
    assertTrue(scheduler.scheduledTasks.isEmpty())

    state = readySystemState(canAdvertisePermission = false)
    assertFalse(manager.startAdvertising(BleAdvertiseRequest()))
    assertTrue(manager.state.value is BleAdvertiserState.Unavailable)
    assertTrue(backend.startedCalls.isEmpty())

    state = readySystemState(hasBleFeature = false)
    assertFalse(manager.startAdvertising(BleAdvertiseRequest()))
    assertTrue(manager.state.value is BleAdvertiserState.Unavailable)
    assertTrue(backend.startedCalls.isEmpty())
  }

  @Test
  fun automaticRotation_rotatesAt15MinRestartsAndSchedulesRemainingTimeOnMidWindowRestart() {
    var clockMs = 10_000L
    val backend = FakeAdvertiserBackend(autoSucceed = true)
    val scheduler = FakeRotationScheduler()
    val rotator = EphemeralNodeTagRotator(clockMs = { clockMs })
    val manager =
      BleAdvertiserManager(
        systemStateProvider = { readySystemState() },
        backend = backend,
        tagRotator = rotator,
        clockMs = { clockMs },
        rotationScheduler = scheduler,
      )

    // Initial start schedules exact 15-minute timer (900_000 ms)
    val req1 = BleAdvertiseRequest(hasCritical = true, inventoryDigest32 = 42, queueCountBucket = 3)
    assertTrue(manager.startAdvertising(req1))
    val state1 = manager.state.value as BleAdvertiserState.Advertising
    assertEquals(1, scheduler.activeTasks().size)
    assertEquals(BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS, scheduler.activeTasks().single().delayMs)

    // Updating hints 5 minutes later cancels old timer and schedules for REMAINING 10 minutes (600_000 ms)
    clockMs += 300_000L
    val req2 = req1.copy(queueCountBucket = 7)
    assertTrue(manager.startAdvertising(req2))
    assertEquals(2, backend.startedCalls.size)
    assertEquals(listOf(state1.generation), backend.stoppedGenerations)
    val state2 = manager.state.value as BleAdvertiserState.Advertising
    assertEquals(state1.ephemeralNodeTag, state2.ephemeralNodeTag)
    assertTrue(scheduler.scheduledTasks[0].cancelled)
    assertEquals(1, scheduler.activeTasks().size)
    assertEquals(600_000L, scheduler.activeTasks().single().delayMs)

    // At 15-minute boundary, scheduler fires automatically WITHOUT calling refreshIfTagRotated()
    clockMs += 600_000L
    assertTrue(scheduler.fireLatestActiveTask())
    assertEquals(3, backend.startedCalls.size)
    assertTrue(backend.stoppedGenerations.contains(state2.generation))
    val state3 = manager.state.value as BleAdvertiserState.Advertising
    assertNotEquals(state2.ephemeralNodeTag, state3.ephemeralNodeTag)
    assertEquals(7, BleAdvertisementCodec.decodeServiceData(state3.serviceData).queueCountBucket)
    // After successful restart, next 15-minute rotation is armed automatically
    assertEquals(1, scheduler.activeTasks().size)
    assertEquals(BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS, scheduler.activeTasks().single().delayMs)

    // Duplicate start with same request & tag does NOT consume restarts or alter timer
    assertTrue(manager.startAdvertising(req2))
    assertEquals(3, backend.startedCalls.size)

    manager.shutdown()
    assertEquals(BleAdvertiserState.Stopped, manager.state.value)
    assertTrue(scheduler.activeTasks().isEmpty())
    assertEquals(1, scheduler.shutdownCalls)
  }

  @Test
  fun pendingRotationIsCancelledOnStopDisableFailureAndStaleTasksNeverRestart() {
    var clockMs = 1_000L
    val backend = FakeAdvertiserBackend(autoSucceed = true)
    val scheduler = FakeRotationScheduler()
    val rotator = EphemeralNodeTagRotator(clockMs = { clockMs })
    var sys = readySystemState()
    val manager =
      BleAdvertiserManager(
        systemStateProvider = { sys },
        backend = backend,
        tagRotator = rotator,
        clockMs = { clockMs },
        rotationScheduler = scheduler,
      )

    // 1. Stop cancels timer, and even invoking captured runnable manually does not restart
    assertTrue(manager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 1)))
    val staleTimerTask1 = scheduler.activeTasks().single().task
    manager.stopAdvertising()
    assertEquals(BleAdvertiserState.Stopped, manager.state.value)
    assertTrue(scheduler.activeTasks().isEmpty())
    clockMs += BleProtocolConstants.EPHEMERAL_TAG_ROTATION_MS
    staleTimerTask1.run()
    assertEquals(1, backend.startedCalls.size)
    assertEquals(BleAdvertiserState.Stopped, manager.state.value)

    // 2. Repeated adapter OFF signals cancel timer & rotate tag ONLY ONCE on enabled->disabled transition
    assertTrue(manager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 2)))
    val staleTimerTask2 = scheduler.activeTasks().single().task
    val tagWhileActive = rotator.currentTag()

    sys = readySystemState(adapterState = BleAdapterState.TURNING_OFF, isBluetoothEnabled = false)
    manager.onSystemStateChanged(sys)
    val tagAfterFirstDisable = rotator.currentTag()
    assertNotEquals(tagWhileActive, tagAfterFirstDisable)
    assertTrue(scheduler.activeTasks().isEmpty())
    assertTrue(manager.state.value is BleAdvertiserState.Unavailable)

    // Repeated OFF notifications must NOT keep rotating tag
    sys = readySystemState(adapterState = BleAdapterState.OFF, isBluetoothEnabled = false)
    manager.onSystemStateChanged(sys)
    manager.onSystemStateChanged(sys)
    assertEquals(tagAfterFirstDisable, rotator.currentTag())

    staleTimerTask2.run()
    assertEquals(2, backend.startedCalls.size)

    // 3. Async start failure cancels timer
    sys = readySystemState(adapterState = BleAdapterState.ON, isBluetoothEnabled = true)
    val manualBackend = FakeAdvertiserBackend(autoSucceed = false)
    var failureCode: Int? = null
    val asyncManager =
      BleAdvertiserManager(
        systemStateProvider = { sys },
        backend = manualBackend,
        onAdvertiseStartFailureChanged = { failureCode = it },
        clockMs = { clockMs },
        rotationScheduler = scheduler,
      )
    assertTrue(asyncManager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 3)))
    val started = manualBackend.startedCalls.single()
    started.callbacks.onStartSuccess(started.generation)
    val capturedTask = scheduler.activeTasks().single().task
    assertTrue(scheduler.activeTasks().size == 1)

    started.callbacks.onStartFailure(started.generation, 4)
    assertEquals(4, failureCode)
    assertTrue(asyncManager.state.value is BleAdvertiserState.Failed)
    assertTrue(scheduler.activeTasks().isEmpty())
    capturedTask.run()
    assertEquals(1, manualBackend.startedCalls.size)
  }

  @Test
  fun staleCallbacksCannotOverwriteRestartedAdvertisingAndStopExceptionsAreSafe() {
    val backend = FakeAdvertiserBackend(autoSucceed = false)
    val scheduler = FakeRotationScheduler()
    var lastReportedFailure: Int? = null
    val sys = readySystemState()
    val manager =
      BleAdvertiserManager(
        systemStateProvider = { sys },
        backend = backend,
        onAdvertiseStartFailureChanged = { lastReportedFailure = it },
        rotationScheduler = scheduler,
      )

    // Start gen 1 -> stays Starting
    assertTrue(manager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 1)))
    val call1 = backend.startedCalls[0]

    // Restart with updated payload (gen 2) while gen 1 is still Starting -> completes gen 2 to Advertising
    assertTrue(manager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 2)))
    val call2 = backend.startedCalls[1]
    call2.callbacks.onStartSuccess(call2.generation)
    val activeGen2 = manager.state.value as BleAdvertiserState.Advertising
    assertEquals(call2.generation, activeGen2.generation)

    // Stale callbacks from gen 1 MUST NOT overwrite gen 2 Advertising state or report failure
    call1.callbacks.onStartFailure(call1.generation, 4)
    call1.callbacks.onStartSuccess(call1.generation)
    assertEquals(activeGen2, manager.state.value)
    assertNull(lastReportedFailure)

    // Permission loss mid-advertising stops cleanly
    val revokedState = readySystemState(canAdvertisePermission = false)
    manager.onSystemStateChanged(revokedState)
    assertTrue(manager.state.value is BleAdvertiserState.Unavailable)
    assertTrue(scheduler.activeTasks().isEmpty())

    // Synchronous onStartFailure inside startAdvertising stops returned handle and keeps Failed state
    val syncFailBackend = FakeAdvertiserBackend(autoSucceed = false, failSynchronouslyErrorCode = 3)
    val syncFailManager =
      BleAdvertiserManager(
        systemStateProvider = { readySystemState() },
        backend = syncFailBackend,
        onAdvertiseStartFailureChanged = { lastReportedFailure = it },
      )
    assertFalse(syncFailManager.startAdvertising(BleAdvertiseRequest()))
    assertEquals(3, (syncFailManager.state.value as BleAdvertiserState.Failed).errorCode)
    assertEquals(1, syncFailBackend.stoppedGenerations.size)

    // Exceptions from backend stop() never leave stale state behind
    val throwingBackend = FakeAdvertiserBackend(autoSucceed = true, throwOnStop = true)
    val throwingManager =
      BleAdvertiserManager(
        systemStateProvider = { readySystemState() },
        backend = throwingBackend,
        rotationScheduler = FakeRotationScheduler(),
      )
    assertTrue(throwingManager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 5)))
    throwingManager.stopAdvertising()
    assertEquals(BleAdvertiserState.Stopped, throwingManager.state.value)
    assertEquals(1, throwingBackend.stoppedGenerations.size)

    // Can still start again cleanly after throwing stop()
    assertTrue(throwingManager.startAdvertising(BleAdvertiseRequest(inventoryDigest32 = 6)))
    assertTrue(throwingManager.state.value is BleAdvertiserState.Advertising)
  }

  @Test
  fun nullBackendHandleInvalidRequestAndConcurrentOperations_areHandledSafely() {
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertiseRequest(queueCountBucket = 16)
    }
    assertThrows(IllegalArgumentException::class.java) {
      BleAdvertiseRequest(queueCountBucket = -1)
    }

    val nullBackend = FakeAdvertiserBackend(returnNullHandle = true)
    val nullManager = BleAdvertiserManager(systemStateProvider = { readySystemState() }, backend = nullBackend)
    assertFalse(nullManager.startAdvertising(BleAdvertiseRequest()))
    assertTrue(nullManager.state.value is BleAdvertiserState.Unavailable)

    val activeCount = AtomicInteger(0)
    val maxObservedActive = AtomicInteger(0)
    val stressBackend =
      object : BleAdvertiserBackend {
        override fun startAdvertising(
          generation: Long,
          powerTier: BleAdPowerTier,
          serviceData: ByteArray,
          callbacks: BleAdvertiserCallbacks,
        ): BleAdvertiserHandle {
          val nowActive = activeCount.incrementAndGet()
          maxObservedActive.updateAndGet { prev -> maxOf(prev, nowActive) }
          callbacks.onStartSuccess(generation)
          return object : BleAdvertiserHandle {
            override fun stop() {
              activeCount.decrementAndGet()
            }
          }
        }
      }
    val clock = AtomicLong(1_000L)
    val stressManager =
      BleAdvertiserManager(
        systemStateProvider = { readySystemState() },
        backend = stressBackend,
        tagRotator = EphemeralNodeTagRotator(clockMs = { clock.get() }, random = SecureRandom()),
        clockMs = { clock.get() },
      )

    val pool = Executors.newFixedThreadPool(6)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(6)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(6) { worker ->
      pool.submit {
        try {
          startGate.await()
          repeat(100) { iter ->
            clock.addAndGet(100_000L)
            when ((worker + iter) % 4) {
              0 -> stressManager.startAdvertising(BleAdvertiseRequest(queueCountBucket = iter % 16))
              1 -> stressManager.refreshIfTagRotated()
              2 -> stressManager.rotateTagAndRestart()
              else -> stressManager.stopAdvertising()
            }
          }
        } catch (t: Throwable) {
          errors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    startGate.countDown()
    assertTrue(doneGate.await(15, TimeUnit.SECONDS))
    pool.shutdownNow()
    stressManager.shutdown()

    assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
    assertEquals(1, maxObservedActive.get())
    assertEquals(0, activeCount.get())
    assertEquals(BleAdvertiserState.Stopped, stressManager.state.value)
  }
}
