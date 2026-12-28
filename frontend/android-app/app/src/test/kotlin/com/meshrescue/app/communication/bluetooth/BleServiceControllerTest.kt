package com.meshrescue.app.communication.bluetooth

import android.Manifest
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleServiceControllerTest {

  private fun buildSystemState(
    sdkInt: Int = 35,
    isBluetoothEnabled: Boolean = true,
    grantedPermissions: Set<String> =
      setOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
      ),
  ): BleSystemState {
    val permissionStatus =
      BlePermissionPolicy.evaluate(
        sdkInt = sdkInt,
        isBluetoothEnabled = isBluetoothEnabled,
        isLocationEnabled = true,
        isPermissionGranted = { it in grantedPermissions },
      )
    val capabilityStatus =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = true,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = isBluetoothEnabled,
          hasLeScanner = isBluetoothEnabled,
          hasLeAdvertiser = isBluetoothEnabled,
          isMultipleAdvertisementSupported = true,
          gattServerSupportState = GattServerSupportState.UNPROBED,
        ),
      )
    return BleSystemState(
      adapterState = if (isBluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF,
      permissionStatus = permissionStatus,
      capabilityStatus = capabilityStatus,
    )
  }

  private fun createServiceHarness(
    initialState: BleSystemState,
    starterBehavior: (BleRuntimeDesiredMode, Long) -> Unit = { _, _ -> },
    stopperBehavior: () -> Unit = {},
  ): Triple<BleServiceController, BleRuntimeController, () -> BleSystemState> {
    var currentSys = initialState
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val observer =
      BleSystemStateObserver(
        stateSource =
          object : BleSystemStateSource {
            override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState = currentSys
          },
      )
    val advManager =
      BleAdvertiserManager(
        systemStateProvider = { observer.state.value },
        backend =
          object : BleAdvertiserBackend {
            override fun startAdvertising(
              generation: Long,
              powerTier: BleAdPowerTier,
              serviceData: ByteArray,
              callbacks: BleAdvertiserCallbacks,
            ): BleAdvertiserHandle =
              object : BleAdvertiserHandle {
                override fun stop() = Unit
              }.also { callbacks.onStartSuccess(generation) }
          },
        rotationScheduler =
          object : BleRotationScheduler {
            override fun schedule(delayMs: Long, task: Runnable) = BleTimerHandle {}
          },
      )
    val scanManager =
      BleScannerManager(
        systemStateProvider = { observer.state.value },
        backend =
          object : BleScannerBackend {
            override fun startScan(
              generation: Long,
              scanMode: BleScanMode,
              callbacks: BleScannerCallbacks,
            ): BleScannerHandle =
              object : BleScannerHandle {
                override fun stop() = Unit
              }
          },
        rateLimiter = BleScanRateLimiter(),
        peerDiscoveryManager = PeerDiscoveryManager(),
      )
    val runtime =
      BleRuntimeController(
        systemStateObserver = observer,
        advertiserManager = advManager,
        scannerManager = scanManager,
        peerDiscoveryManager = PeerDiscoveryManager(),
        powerPolicy = BlePowerPolicy(),
        batteryStateProvider = { BleBatteryState(80, isCharging = false, isPowerSaveMode = false) },
        coroutineScope = scope,
      )
    val controller =
      BleServiceController(
        runtimeController = runtime,
        systemStateObserver = observer,
        foregroundServiceStarter = starterBehavior,
        foregroundServiceStopper = stopperBehavior,
      )
    return Triple(controller, runtime) { currentSys }
  }

  @Test
  fun startFromUserAction_doesNotMarkRunningBeforePromotionAndHandlesRestrictions() {
    val startCalls = AtomicInteger(0)

    // 1. Missing API 34+ connectedDevice permission -> blocked before calling launcher
    val (blockedPermController, blockedRuntime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35, grantedPermissions = setOf(Manifest.permission.POST_NOTIFICATIONS)),
        starterBehavior = { _, _ -> startCalls.incrementAndGet() },
      )
    val permOutcome = blockedPermController.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    assertTrue(permOutcome is BleForegroundServiceLaunchOutcome.BlockedMissingPermission)
    assertTrue(blockedPermController.serviceStatus.value is BleServiceStatus.BlockedMissingPermission)
    assertFalse(blockedRuntime.state.value.isRuntimeStarted)
    assertFalse(blockedRuntime.state.value.isServiceActive)
    assertEquals(0, startCalls.get())
    blockedRuntime.shutdown()

    // 2. Background launch on API 34 -> BlockedBackgroundRestricted without launching service
    val (bgController, bgRuntime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 34),
        starterBehavior = { _, _ -> startCalls.incrementAndGet() },
      )
    val bgOutcome = bgController.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY, isAppInForeground = false)
    assertTrue(bgOutcome is BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted)
    assertTrue(bgController.serviceStatus.value is BleServiceStatus.BlockedBackgroundRestricted)
    assertFalse(bgRuntime.state.value.isRuntimeStarted)
    assertEquals(0, startCalls.get())
    bgRuntime.shutdown()

    // 3. Denied POST_NOTIFICATIONS on API 34 does NOT block execution eligibility; status stays Starting until promoted
    val (eligibleController, eligibleRuntime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 34, grantedPermissions = setOf(Manifest.permission.BLUETOOTH_SCAN)),
        starterBehavior = { _, _ -> startCalls.incrementAndGet() },
      )
    val okOutcome = eligibleController.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    assertTrue(okOutcome is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, okOutcome.notificationVisibility)
    val startingStatus = eligibleController.serviceStatus.value as BleServiceStatus.Starting
    assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, startingStatus.notificationVisibility)
    // Runtime is NOT claimed active prior to actual service promotion + runtime startup!
    assertFalse(eligibleRuntime.state.value.isServiceActive)
    assertFalse(eligibleRuntime.state.value.isRuntimeStarted)

    // Promotion succeeds -> Running + active runtime
    eligibleRuntime.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    eligibleController.onServicePromotedAndRuntimeStarted(
      BleRuntimeDesiredMode.SOS_URGENT_BURST,
      BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED,
    )
    assertTrue(eligibleController.serviceStatus.value is BleServiceStatus.Running)
    assertTrue(eligibleRuntime.state.value.isServiceActive)
    assertTrue(eligibleRuntime.state.value.isEmergencyDiscoveryActive)

    eligibleController.stopFromUserAction()
    assertTrue(eligibleController.serviceStatus.value is BleServiceStatus.Idle)
    assertEquals(BleRuntimeStopCause.USER_STOP, (eligibleController.serviceStatus.value as BleServiceStatus.Idle).lastStopCause)
    assertFalse(eligibleRuntime.state.value.isServiceActive)
    eligibleRuntime.shutdown()
  }

  @Test
  fun failedPromotionAndStartExceptionAndUnexpectedDestruction_cleanUpRuntimeSafely() {
    // 1. OS throws during startForegroundService -> FailedPromotion / BlockedBackgroundRestricted, runtime inactive
    val (throwingController, throwingRuntime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 34),
        starterBehavior = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowed") },
      )
    val excOutcome = throwingController.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY)
    assertTrue(excOutcome is BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted)
    assertTrue(throwingController.serviceStatus.value is BleServiceStatus.BlockedBackgroundRestricted)
    assertFalse(throwingRuntime.state.value.isRuntimeStarted)
    throwingRuntime.shutdown()

    // 2. Promotion fails inside service (e.g. InvalidForegroundServiceType) -> FailedPromotion + cleanup
    val (promoFailController, promoFailRuntime) =
      createServiceHarness(initialState = buildSystemState(sdkInt = 35))
    promoFailController.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    promoFailController.onPromotionFailed(
      BleForegroundServiceLaunchOutcome.FailedPromotion(
        reason = "InvalidForegroundServiceTypeException",
        notificationVisibility = BleFgsNotificationVisibility.VISIBLE,
      ),
    )
    assertTrue(promoFailController.serviceStatus.value is BleServiceStatus.FailedPromotion)
    assertFalse(promoFailRuntime.state.value.isServiceActive)
    assertFalse(promoFailRuntime.state.value.isEmergencyDiscoveryActive)
    assertEquals(BleRuntimeStopCause.PROMOTION_FAILED, promoFailRuntime.state.value.lastStopCause)
    promoFailRuntime.shutdown()

    // 3. Unexpected service destruction while SOS active -> Idle(SERVICE_DESTROYED_UNEXPECTED) & runtime cleared
    val (killedController, killedRuntime) =
      createServiceHarness(initialState = buildSystemState(sdkInt = 35))
    killedRuntime.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    killedController.onServicePromotedAndRuntimeStarted(
      BleRuntimeDesiredMode.SOS_URGENT_BURST,
      BleFgsNotificationVisibility.VISIBLE,
    )
    assertTrue(killedRuntime.state.value.isEmergencyDiscoveryActive)

    killedController.onUnexpectedServiceDestroyed()
    val idleAfterKill = killedController.serviceStatus.value as BleServiceStatus.Idle
    assertEquals(BleRuntimeStopCause.SERVICE_DESTROYED_UNEXPECTED, idleAfterKill.lastStopCause)
    assertFalse(killedRuntime.state.value.isServiceActive)
    assertFalse(killedRuntime.state.value.isRuntimeStarted)
    assertFalse(killedRuntime.state.value.isEmergencyDiscoveryActive)
    assertEquals(BleRuntimeDesiredMode.STOPPED, killedRuntime.state.value.desiredMode)
    killedRuntime.shutdown()
  }

  @Test
  fun notificationStopPermissionRevocationAndIdempotentStops_clearDesiredMode() {
    val stopCalls = AtomicInteger(0)
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 34),
        stopperBehavior = { stopCalls.incrementAndGet() },
      )

    assertThrows(IllegalArgumentException::class.java) {
      controller.startFromUserAction(BleRuntimeDesiredMode.STOPPED)
    }

    // Notification Stop action clears desiredMode & status
    runtime.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY)
    controller.onServicePromotedAndRuntimeStarted(BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE)
    controller.onExplicitStopCompleted()
    assertEquals(BleRuntimeDesiredMode.STOPPED, runtime.state.value.desiredMode)
    assertFalse(runtime.state.value.isServiceActive)
    assertEquals(BleRuntimeStopCause.USER_STOP, (controller.serviceStatus.value as BleServiceStatus.Idle).lastStopCause)

    // Mid-session permission revocation clears status & stops runtime
    runtime.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    controller.onServicePromotedAndRuntimeStarted(BleRuntimeDesiredMode.SOS_URGENT_BURST, BleFgsNotificationVisibility.VISIBLE)
    controller.onPermissionRevokedStop()
    assertEquals(BleRuntimeStopCause.PERMISSION_REVOKED, (controller.serviceStatus.value as BleServiceStatus.Idle).lastStopCause)
    assertFalse(runtime.state.value.isRuntimeStarted)

    // Repeated stopFromUserAction calls remain idempotent without errors
    controller.stopFromUserAction()
    controller.stopFromUserAction()
    assertEquals(2, stopCalls.get())
    runtime.shutdown()
  }

  @Test
  fun queuedStartIntent_isRejectedAfterExplicitStopAndDoesNotResurrectRuntime() {
    val launched = Collections.synchronizedList(mutableListOf<Pair<BleRuntimeDesiredMode, Long>>())
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35),
        starterBehavior = { mode, token -> launched.add(mode to token) },
      )

    val outcome = controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    assertTrue(outcome is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    val (queuedMode, queuedToken) = launched.single()
    assertTrue(controller.isLaunchTokenActive(queuedToken))

    // User stops before queued ACTION_START_MESH is delivered to MeshForegroundService.onStartCommand()
    controller.stopFromUserAction()
    assertFalse(controller.isLaunchTokenActive(queuedToken))
    assertEquals(BleRuntimeStopCause.USER_STOP, (controller.serviceStatus.value as BleServiceStatus.Idle).lastStopCause)

    // Queued ACTION_START_MESH arrives late -> MUST NOT start runtime or mark Running
    val result =
      controller.tryCompletePromotedStart(
        launchToken = queuedToken,
        mode = queuedMode,
        notificationVisibility = BleFgsNotificationVisibility.VISIBLE,
      )
    assertEquals(PromotedStartResult.CancelledOrSuperseded, result)
    assertFalse(runtime.state.value.isRuntimeStarted)
    assertFalse(runtime.state.value.isServiceActive)
    assertEquals(BleRuntimeDesiredMode.STOPPED, runtime.state.value.desiredMode)
    assertEquals(BleRuntimeStopCause.USER_STOP, (controller.serviceStatus.value as BleServiceStatus.Idle).lastStopCause)

    runtime.shutdown()
  }

  @Test
  fun modeUpgradeFailureWhileAlreadyRunning_preservesRunningStatusAndOriginalMode() {
    var shouldThrowOnUpgrade = false
    val starterCalls = AtomicInteger(0)
    val launched = Collections.synchronizedList(mutableListOf<Pair<BleRuntimeDesiredMode, Long>>())
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35),
        starterBehavior = { mode, token ->
          starterCalls.incrementAndGet()
          if (shouldThrowOnUpgrade) {
            throw IllegalArgumentException("Simulated mode upgrade launch failure")
          }
          launched.add(mode to token)
        },
      )

    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    val (firstMode, firstToken) = launched.single()
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(firstToken, firstMode, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleServiceStatus.Running(BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE), controller.serviceStatus.value)

    // Duplicate same-mode start is idempotent without firing duplicate service launch
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    assertEquals(1, starterCalls.get())

    // Background upgrade attempt while already Running returns BlockedBackgroundRestricted, keeps Running(ACTIVE_RELAY)
    val bgUpgrade = controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST, isAppInForeground = false)
    assertTrue(bgUpgrade is BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted)
    assertEquals(BleServiceStatus.Running(BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE), controller.serviceStatus.value)
    assertTrue(runtime.state.value.isServiceActive)
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, runtime.state.value.desiredMode)

    // Upgrade service launch throws while original service/runtime still running -> does NOT report FailedPromotion
    shouldThrowOnUpgrade = true
    val throwUpgrade = controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST, isAppInForeground = true)
    assertTrue(throwUpgrade is BleForegroundServiceLaunchOutcome.FailedPromotion)
    assertEquals(BleServiceStatus.Running(BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE), controller.serviceStatus.value)
    assertTrue(runtime.state.value.isServiceActive)
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, runtime.state.value.desiredMode)
    assertTrue(controller.isLaunchTokenActive(firstToken))

    controller.stopFromUserAction()
    runtime.shutdown()
  }

  @Test
  fun outcomeToStatusAndStaleFailureTokens_neverHardcodeActiveRelayOrClobberNewerSession() {
    val launched = Collections.synchronizedList(mutableListOf<Pair<BleRuntimeDesiredMode, Long>>())
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35),
        starterBehavior = { mode, token -> launched.add(mode to token) },
      )

    val ready = controller.startFromUserAction(BleRuntimeDesiredMode.PASSIVE_MONITOR) as BleForegroundServiceLaunchOutcome.ReadyOrStarted
    val oldToken = launched.single().second

    // ReadyOrStarted cannot silently hardcode ACTIVE_RELAY without requestedMode
    assertThrows(IllegalArgumentException::class.java) {
      controller.outcomeToStatus(ready, requestedMode = null)
    }
    assertEquals(
      BleServiceStatus.Running(BleRuntimeDesiredMode.PASSIVE_MONITOR, BleFgsNotificationVisibility.VISIBLE),
      controller.outcomeToStatus(ready, requestedMode = BleRuntimeDesiredMode.PASSIVE_MONITOR),
    )
    assertThrows(IllegalArgumentException::class.java) {
      controller.onPromotionFailed(ready)
    }

    // Stop and launch a new SOS session
    controller.stopFromUserAction()
    controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    val newToken = launched.last().second
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(newToken, BleRuntimeDesiredMode.SOS_URGENT_BURST, BleFgsNotificationVisibility.VISIBLE),
    )

    // Stale promotion failure from oldToken cannot clobber the active SOS session
    controller.onPromotionFailed(
      outcome = BleForegroundServiceLaunchOutcome.FailedPromotion("Stale error", BleFgsNotificationVisibility.VISIBLE),
      launchToken = oldToken,
    )
    assertTrue(controller.serviceStatus.value is BleServiceStatus.Running)
    assertEquals(BleRuntimeDesiredMode.SOS_URGENT_BURST, (controller.serviceStatus.value as BleServiceStatus.Running).mode)
    assertTrue(runtime.state.value.isServiceActive)

    controller.stopFromUserAction()
    runtime.shutdown()
  }

  @Test
  fun concurrentStartStopAndQueuedCompletions_stayConsistentAndStopWinsCleanly() {
    val allTokens = Collections.synchronizedList(mutableListOf<Pair<BleRuntimeDesiredMode, Long>>())
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35),
        starterBehavior = { mode, token -> allTokens.add(mode to token) },
      )

    val pool = Executors.newFixedThreadPool(4)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(4)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())
    val lastToken = AtomicLong(-1L)

    repeat(4) { worker ->
      pool.submit {
        try {
          startGate.await()
          repeat(60) { iter ->
            when ((worker + iter) % 3) {
              0 -> {
                val mode = if (iter % 2 == 0) BleRuntimeDesiredMode.ACTIVE_RELAY else BleRuntimeDesiredMode.SOS_URGENT_BURST
                controller.startFromUserAction(mode)
                synchronized(allTokens) {
                  allTokens.lastOrNull()?.second?.let { lastToken.set(it) }
                }
              }
              1 -> {
                val tok = lastToken.get()
                if (tok > 0L) {
                  controller.tryCompletePromotedStart(tok, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE)
                }
              }
              else -> controller.stopFromUserAction()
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
    assertTrue("Unexpected errors: $errors", errors.isEmpty())

    // Explicit final stop invalidates all previously issued tokens
    controller.stopFromUserAction()
    val snapshotTokens = synchronized(allTokens) { allTokens.toList() }
    snapshotTokens.forEach { (mode, token) ->
      assertEquals(
        PromotedStartResult.CancelledOrSuperseded,
        controller.tryCompletePromotedStart(token, mode, BleFgsNotificationVisibility.VISIBLE),
      )
    }
    assertFalse(runtime.state.value.isServiceActive)
    assertFalse(runtime.state.value.isRuntimeStarted)
    assertTrue(controller.serviceStatus.value is BleServiceStatus.Idle)
    runtime.shutdown()
  }

  @Test
  fun rapidToggleBackToOriginalRunningMode_supersedesPendingUpgradeAndRejectsQueuedSosIntent() {
    val launched = Collections.synchronizedList(mutableListOf<Pair<BleRuntimeDesiredMode, Long>>())
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35),
        starterBehavior = { mode, token -> launched.add(mode to token) },
      )

    // 1. Start and promote ACTIVE_RELAY with token 1
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    val token1 = launched.last().second
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(token1, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, runtime.state.value.desiredMode)

    // 2. Request SOS_URGENT_BURST -> creates pending token 2
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    val token2 = launched.last().second
    assertTrue(token2 > token1)
    assertTrue(controller.isLaunchTokenActive(token2))

    // 3. Before token 2 runs in service, user switches back to ACTIVE_RELAY
    //    MUST NOT short-circuit as duplicate; must issue token 3 and invalidate token 2!
    val launchCountBeforeRevert = launched.size
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    assertEquals(launchCountBeforeRevert + 1, launched.size)
    val (mode3, token3) = launched.last()
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, mode3)
    assertTrue(token3 > token2)
    assertFalse(controller.isLaunchTokenActive(token2))
    assertTrue(controller.isLaunchTokenActive(token3))

    // 4. Stale queued SOS intent (token 2) arrives -> MUST be rejected!
    assertEquals(
      PromotedStartResult.CancelledOrSuperseded,
      controller.tryCompletePromotedStart(token2, BleRuntimeDesiredMode.SOS_URGENT_BURST, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, runtime.state.value.desiredMode)
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, (controller.serviceStatus.value as BleServiceStatus.Running).mode)

    // 5. Latest valid request (token 3: ACTIVE_RELAY) completes cleanly and clears pendingUpgradeMode
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(token3, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, runtime.state.value.desiredMode)
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, (controller.serviceStatus.value as BleServiceStatus.Running).mode)

    // Subsequent identical ACTIVE_RELAY tap is once again idempotent
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    assertEquals(3, launched.size)

    controller.stopFromUserAction()
    runtime.shutdown()
  }

  @Test
  fun chainedModeSwitchAndStaleCompletionsAndPendingUpgradeStop_onlyLatestValidModeActivates() {
    val launched = Collections.synchronizedList(mutableListOf<Pair<BleRuntimeDesiredMode, Long>>())
    val (controller, runtime) =
      createServiceHarness(
        initialState = buildSystemState(sdkInt = 35),
        starterBehavior = { mode, token -> launched.add(mode to token) },
      )

    // Scenario A: Starting(ACTIVE_RELAY) -> SOS_URGENT_BURST; old completion for token 1 rejected
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    val startTok1 = launched.last().second
    assertTrue(controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST) is BleForegroundServiceLaunchOutcome.ReadyOrStarted)
    val startTok2 = launched.last().second
    assertEquals(
      PromotedStartResult.CancelledOrSuperseded,
      controller.tryCompletePromotedStart(startTok1, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE),
    )
    assertFalse(runtime.state.value.isRuntimeStarted)
    assertEquals(BleRuntimeDesiredMode.SOS_URGENT_BURST, (controller.serviceStatus.value as BleServiceStatus.Starting).mode)

    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(startTok2, BleRuntimeDesiredMode.SOS_URGENT_BURST, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleRuntimeDesiredMode.SOS_URGENT_BURST, runtime.state.value.desiredMode)

    controller.stopFromUserAction()
    launched.clear()

    // Scenario B: ACTIVE_RELAY (running) -> SOS_URGENT_BURST (pending) -> PASSIVE_MONITOR (latest)
    controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY)
    val tokA = launched.last().second
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(tokA, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE),
    )

    controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    val tokB = launched.last().second

    controller.startFromUserAction(BleRuntimeDesiredMode.PASSIVE_MONITOR)
    val tokC = launched.last().second

    // Stale SOS completion and stale tokA cannot override or clear tokC
    assertEquals(
      PromotedStartResult.CancelledOrSuperseded,
      controller.tryCompletePromotedStart(tokB, BleRuntimeDesiredMode.SOS_URGENT_BURST, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(
      PromotedStartResult.CancelledOrSuperseded,
      controller.tryCompletePromotedStart(tokA, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE),
    )
    assertTrue(controller.isLaunchTokenActive(tokC))

    // Only PASSIVE_MONITOR completes
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(tokC, BleRuntimeDesiredMode.PASSIVE_MONITOR, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleRuntimeDesiredMode.PASSIVE_MONITOR, runtime.state.value.desiredMode)
    assertEquals(BleRuntimeDesiredMode.PASSIVE_MONITOR, (controller.serviceStatus.value as BleServiceStatus.Running).mode)

    // Scenario C: Explicit Stop while a mode upgrade is pending invalidates upgrade and keeps service stopped
    controller.startFromUserAction(BleRuntimeDesiredMode.SOS_URGENT_BURST)
    val pendingUpgradeTok = launched.last().second
    assertTrue(controller.isLaunchTokenActive(pendingUpgradeTok))

    controller.stopFromUserAction()
    assertFalse(controller.isLaunchTokenActive(pendingUpgradeTok))
    assertEquals(
      PromotedStartResult.CancelledOrSuperseded,
      controller.tryCompletePromotedStart(pendingUpgradeTok, BleRuntimeDesiredMode.SOS_URGENT_BURST, BleFgsNotificationVisibility.VISIBLE),
    )
    assertFalse(runtime.state.value.isRuntimeStarted)
    assertFalse(runtime.state.value.isServiceActive)
    assertEquals(BleRuntimeDesiredMode.STOPPED, runtime.state.value.desiredMode)
    assertEquals(BleRuntimeStopCause.USER_STOP, (controller.serviceStatus.value as BleServiceStatus.Idle).lastStopCause)

    // Clean subsequent start after stop + cancelled pending upgrade works normally
    val countBeforeFreshStart = launched.size
    controller.startFromUserAction(BleRuntimeDesiredMode.ACTIVE_RELAY)
    assertEquals(countBeforeFreshStart + 1, launched.size)
    val freshTok = launched.last().second
    assertEquals(
      PromotedStartResult.Started,
      controller.tryCompletePromotedStart(freshTok, BleRuntimeDesiredMode.ACTIVE_RELAY, BleFgsNotificationVisibility.VISIBLE),
    )
    assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, runtime.state.value.desiredMode)

    controller.stopFromUserAction()
    runtime.shutdown()
  }
}
