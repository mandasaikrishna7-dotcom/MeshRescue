package com.meshrescue.app.communication.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleRuntimeControllerTest {

  private class RecordingAdvertiserBackend(
    private val autoSucceed: Boolean = true,
    private val failWithErrorCode: Int? = null,
  ) : BleAdvertiserBackend {
    val activeCount = AtomicInteger(0)
    val maxActive = AtomicInteger(0)
    val startedRequests = Collections.synchronizedList(mutableListOf<BleAdPowerTier>())
    val startedPayloads = Collections.synchronizedList(mutableListOf<BleAdvertisementPayload>())
    val startedCallbacks = Collections.synchronizedList(mutableListOf<Pair<Long, BleAdvertiserCallbacks>>())

    override fun startAdvertising(
      generation: Long,
      powerTier: BleAdPowerTier,
      serviceData: ByteArray,
      callbacks: BleAdvertiserCallbacks,
    ): BleAdvertiserHandle {
      val active = activeCount.incrementAndGet()
      maxActive.updateAndGet { maxOf(it, active) }
      startedRequests.add(powerTier)
      BleAdvertisementCodec.decodeServiceData(serviceData)?.let { startedPayloads.add(it) }
      startedCallbacks.add(generation to callbacks)
      if (failWithErrorCode != null) {
        callbacks.onStartFailure(generation, failWithErrorCode)
      } else if (autoSucceed) {
        callbacks.onStartSuccess(generation)
      }
      return object : BleAdvertiserHandle {
        override fun stop() {
          activeCount.decrementAndGet()
        }
      }
    }
  }

  private class RecordingScannerBackend(
    private val autoFailErrorCode: Int? = null,
  ) : BleScannerBackend {
    val activeCount = AtomicInteger(0)
    val maxActive = AtomicInteger(0)
    val startedModes = Collections.synchronizedList(mutableListOf<BleScanMode>())
    val startedCallbacks = Collections.synchronizedList(mutableListOf<Pair<Long, BleScannerCallbacks>>())

    override fun startScan(
      generation: Long,
      scanMode: BleScanMode,
      callbacks: BleScannerCallbacks,
    ): BleScannerHandle {
      val active = activeCount.incrementAndGet()
      maxActive.updateAndGet { maxOf(it, active) }
      startedModes.add(scanMode)
      startedCallbacks.add(generation to callbacks)
      if (autoFailErrorCode != null) {
        callbacks.onScanFailed(generation, autoFailErrorCode)
      }
      return object : BleScannerHandle {
        override fun stop() {
          activeCount.decrementAndGet()
        }
      }
    }
  }

  private class FakeRotationScheduler : BleRotationScheduler {
    override fun schedule(
      delayMs: Long,
      task: Runnable,
    ): BleTimerHandle = BleTimerHandle {}
  }

  private fun buildSystemState(
    sdkInt: Int = 34,
    isBluetoothEnabled: Boolean = true,
    isLocationEnabled: Boolean = true,
    grantedPermissions: Set<String> =
      setOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
      ),
    hasAdvertiser: Boolean = true,
    advertiseStartFailureCode: Int? = null,
  ): BleSystemState {
    val permissionStatus =
      BlePermissionPolicy.evaluate(
        sdkInt = sdkInt,
        isBluetoothEnabled = isBluetoothEnabled,
        isLocationEnabled = isLocationEnabled,
        isPermissionGranted = { it in grantedPermissions },
      )
    val capabilityStatus =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = true,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = isBluetoothEnabled,
          hasLeScanner = isBluetoothEnabled,
          hasLeAdvertiser = hasAdvertiser && isBluetoothEnabled,
          isMultipleAdvertisementSupported = hasAdvertiser,
          gattServerSupportState = GattServerSupportState.UNPROBED,
          advertiseStartFailureCode = advertiseStartFailureCode,
        ),
      )
    return BleSystemState(
      adapterState = if (isBluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF,
      permissionStatus = permissionStatus,
      capabilityStatus = capabilityStatus,
      advertiseStartFailureCode = advertiseStartFailureCode,
    )
  }

  private data class Harness(
    val controller: BleRuntimeController,
    val observer: BleSystemStateObserver,
    val advertiserBackend: RecordingAdvertiserBackend,
    val scannerBackend: RecordingScannerBackend,
    val advertiserManager: BleAdvertiserManager,
    val scannerManager: BleScannerManager,
    val peerDiscoveryManager: PeerDiscoveryManager,
    val emitSignal: (String?) -> Unit,
    val setSystemState: (BleSystemState) -> Unit,
    val setBatteryState: (BleBatteryState) -> Unit,
    val clockMs: AtomicLong,
  )

  private fun createHarness(
    scope: CoroutineScope,
    initialSystemState: BleSystemState = buildSystemState(),
    initialBatteryState: BleBatteryState = BleBatteryState(80, isCharging = false, isPowerSaveMode = false),
    autoFailAdvertiseCode: Int? = null,
    autoSucceedAdvertise: Boolean = true,
    advertiseSummaryFlow: kotlinx.coroutines.flow.Flow<BleAdvertiseRequest>? = null,
    cachedSummaryRef: java.util.concurrent.atomic.AtomicReference<BleAdvertiseRequest> =
      java.util.concurrent.atomic.AtomicReference(BleAdvertiseRequest()),
  ): Harness {
    val clock = AtomicLong(1_000L)
    var sysState = initialSystemState
    var batteryState = initialBatteryState
    var signalCb: ((String?) -> Unit)? = null

    val observer =
      BleSystemStateObserver(
        stateSource =
          object : BleSystemStateSource {
            override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState =
              buildSystemState(
                sdkInt = sysState.permissionStatus.sdkInt,
                isBluetoothEnabled = sysState.adapterState == BleAdapterState.ON,
                isLocationEnabled = sysState.isLocationEnabled,
                grantedPermissions =
                  buildSet {
                    if (sysState.permissionStatus.missingScanPermissions.isEmpty()) {
                      if (sysState.permissionStatus.sdkInt >= 31) add(Manifest.permission.BLUETOOTH_SCAN)
                      else add(Manifest.permission.ACCESS_FINE_LOCATION)
                    }
                    if (sysState.permissionStatus.missingAdvertisePermissions.isEmpty() &&
                      sysState.permissionStatus.sdkInt >= 31
                    ) {
                      add(Manifest.permission.BLUETOOTH_ADVERTISE)
                    }
                    if (sysState.permissionStatus.missingConnectPermissions.isEmpty() &&
                      sysState.permissionStatus.sdkInt >= 31
                    ) {
                      add(Manifest.permission.BLUETOOTH_CONNECT)
                    }
                    if (sysState.permissionStatus.canShowNotifications &&
                      sysState.permissionStatus.sdkInt >= 33
                    ) {
                      add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                  },
                hasAdvertiser = sysState.capabilityStatus.advertisingSupported || sysState.advertiseStartFailureCode != null,
                advertiseStartFailureCode = advertiseStartFailureCode,
              )
          },
        signalRegistrar =
          BleSignalRegistrar { onSignal ->
            signalCb = onSignal
            AutoCloseable {}
          },
      )

    val advBackend =
      RecordingAdvertiserBackend(
        autoSucceed = autoSucceedAdvertise,
        failWithErrorCode = autoFailAdvertiseCode,
      )
    val scanBackend = RecordingScannerBackend()
    val discovery = PeerDiscoveryManager(clockMs = { clock.get() })
    val rateLimiter = BleScanRateLimiter(clockMs = { clock.get() })
    val advertiser =
      BleAdvertiserManager(
        systemStateProvider = { observer.state.value },
        backend = advBackend,
        tagRotator = EphemeralNodeTagRotator(clockMs = { clock.get() }),
        onAdvertiseStartFailureChanged = { observer.reportAdvertiseStartFailure(it) },
        clockMs = { clock.get() },
        rotationScheduler = FakeRotationScheduler(),
      )
    val scanner =
      BleScannerManager(
        systemStateProvider = { observer.state.value },
        backend = scanBackend,
        rateLimiter = rateLimiter,
        peerDiscoveryManager = discovery,
      )
    val controller =
      BleRuntimeController(
        systemStateObserver = observer,
        advertiserManager = advertiser,
        scannerManager = scanner,
        peerDiscoveryManager = discovery,
        powerPolicy = BlePowerPolicy(),
        batteryStateProvider = { batteryState },
        coroutineScope = scope,
        advertiseRequestProvider = { cachedSummaryRef.get() },
        advertiseSummaryFlow = advertiseSummaryFlow,
        onAdvertiseSummaryUpdated = { summary -> cachedSummaryRef.set(summary) },
      )

    return Harness(
      controller = controller,
      observer = observer,
      advertiserBackend = advBackend,
      scannerBackend = scanBackend,
      advertiserManager = advertiser,
      scannerManager = scanner,
      peerDiscoveryManager = discovery,
      emitSignal = { action -> signalCb?.invoke(action) },
      setSystemState = { newSys -> sysState = newSys },
      setBatteryState = { newBat -> batteryState = newBat },
      clockMs = clock,
    )
  }

  @Test
  fun startStopAreIdempotentAndStopDoesNotPermanentlyShutdownController() =
    runTest(StandardTestDispatcher()) {
      val h = createHarness(this)

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertTrue(h.controller.state.value.isRuntimeStarted)
      assertTrue(h.controller.state.value.isServiceActive)
      assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, h.controller.state.value.desiredMode)
      assertEquals(1, h.scannerBackend.startedModes.size)
      assertEquals(1, h.advertiserBackend.startedRequests.size)

      // Duplicate start(ACTIVE_RELAY) must NOT duplicate scans or ads
      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(1, h.scannerBackend.startedModes.size)
      assertEquals(1, h.advertiserBackend.startedRequests.size)

      // Reversible stop clears desired mode & stops radios, leaving controller reusable
      h.controller.stop(BleRuntimeStopCause.USER_STOP)
      runCurrent()
      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertFalse(h.controller.state.value.isServiceActive)
      assertEquals(BleRuntimeDesiredMode.STOPPED, h.controller.state.value.desiredMode)
      assertEquals(BleRuntimeStopCause.USER_STOP, h.controller.state.value.lastStopCause)
      assertEquals(0, h.scannerBackend.activeCount.get())
      assertEquals(0, h.advertiserBackend.activeCount.get())

      // Restarting after stop works cleanly
      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      assertTrue(h.controller.state.value.isEmergencyDiscoveryActive)
      assertEquals(BleScanMode.BALANCED, h.scannerBackend.startedModes.last())

      h.controller.stop()
      runCurrent()
    }

  @Test
  fun centralOnlyOperation_continuesScanningWhenAdvertisingPermissionDeniedOrFailed() =
    runTest(StandardTestDispatcher()) {
      // Missing BLUETOOTH_ADVERTISE on API 34 -> Central-only scanning works cleanly
      val noAdvPerms =
        buildSystemState(
          sdkInt = 34,
          grantedPermissions = setOf(Manifest.permission.BLUETOOTH_SCAN),
          hasAdvertiser = false,
        )
      val h1 = createHarness(this, initialSystemState = noAdvPerms)

      assertTrue(h1.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertTrue(h1.controller.state.value.isRuntimeStarted)
      assertTrue(h1.controller.state.value.isCentralOnlyDegraded)
      assertTrue(h1.controller.state.value.scannerState is BleScannerState.Scanning)
      assertTrue(h1.advertiserBackend.startedRequests.isEmpty())
      h1.controller.stop()
      runCurrent()

      // Runtime advertise failure keeps scanner active without tight failure retry loops
      val h2 = createHarness(this, autoFailAdvertiseCode = 4)
      assertTrue(h2.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      assertTrue(h2.controller.state.value.isCentralOnlyDegraded)
      assertTrue(h2.controller.state.value.scannerState is BleScannerState.Scanning)
      assertTrue(h2.controller.state.value.advertiserState is BleAdvertiserState.Failed)
      assertEquals(1, h2.advertiserBackend.startedRequests.size)

      h2.controller.stop()
      runCurrent()
    }

  @Test
  fun bluetoothOffPausesRadiosWhileKeepingIntentAndResumesOnlyIfNotStopped() =
    runTest(StandardTestDispatcher()) {
      val h = createHarness(this)

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(1, h.scannerBackend.activeCount.get())
      assertEquals(1, h.advertiserBackend.activeCount.get())

      // BT turns OFF -> radios pause, desired mode preserved while service remains active
      h.setSystemState(buildSystemState(isBluetoothEnabled = false))
      h.emitSignal(BluetoothAdapter.ACTION_STATE_CHANGED)
      runCurrent()
      assertTrue(h.controller.state.value.isPausedBluetoothOff)
      assertTrue(h.controller.state.value.isServiceActive)
      assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, h.controller.state.value.desiredMode)
      assertEquals(0, h.scannerBackend.activeCount.get())
      assertEquals(0, h.advertiserBackend.activeCount.get())

      // BT turns ON -> radios resume automatically because service + intent are still active
      h.setSystemState(buildSystemState(isBluetoothEnabled = true))
      h.emitSignal(BluetoothAdapter.ACTION_STATE_CHANGED)
      runCurrent()
      assertFalse(h.controller.state.value.isPausedBluetoothOff)
      assertTrue(h.controller.state.value.scannerState is BleScannerState.Scanning)
      assertTrue(h.controller.state.value.advertiserState is BleAdvertiserState.Advertising)
      assertEquals(2, h.scannerBackend.startedModes.size)
      assertEquals(2, h.advertiserBackend.startedRequests.size)

      // Now stop explicitly while BT turns OFF -> turning BT ON later must NOT resume
      h.controller.stop(BleRuntimeStopCause.USER_STOP)
      runCurrent()
      assertEquals(BleRuntimeDesiredMode.STOPPED, h.controller.state.value.desiredMode)

      h.setSystemState(buildSystemState(isBluetoothEnabled = false))
      h.controller.refreshSystemState()
      h.setSystemState(buildSystemState(isBluetoothEnabled = true))
      h.controller.refreshSystemState()
      runCurrent()

      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertEquals(BleRuntimeDesiredMode.STOPPED, h.controller.state.value.desiredMode)
      assertEquals(2, h.scannerBackend.startedModes.size)
      assertEquals(2, h.advertiserBackend.startedRequests.size)
    }

  @Test
  fun batterySaverThrottlesSosWhilePreservingEmergencyOperationAndDutyCycleRespectsRateLimit() =
    runTest(StandardTestDispatcher()) {
      val h =
        createHarness(
          scope = this,
          initialBatteryState = BleBatteryState(batteryPercent = 80, isCharging = false, isPowerSaveMode = false),
        )

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      assertEquals(BleEffectivePowerTier.SOS_URGENT_BURST, h.controller.state.value.powerDecision!!.effectiveTier)
      assertTrue(h.controller.state.value.isEmergencyDiscoveryActive)
      assertEquals(BleScanMode.BALANCED, h.scannerBackend.startedModes.last())
      assertEquals(BleAdPowerTier.SOS_BURST, h.advertiserBackend.startedRequests.last())

      // During scan window (at +30s), scanner stops for 60s rest; drop battery to 12% unplugged
      h.setBatteryState(BleBatteryState(batteryPercent = 12, isCharging = false, isPowerSaveMode = false))
      h.clockMs.addAndGet(30_000L)
      advanceTimeBy(30_000L)
      runCurrent()
      assertEquals(0, h.scannerBackend.activeCount.get())

      // After 60s rest (+90s total), next cycle re-reads 12% -> engages SOS_BATTERY_SAVER_THROTTLED
      h.clockMs.addAndGet(60_000L)
      advanceTimeBy(60_000L)
      runCurrent()
      val throttledState = h.controller.state.value
      val throttledDecision = throttledState.powerDecision!!
      assertEquals(BleEffectivePowerTier.SOS_BATTERY_SAVER_THROTTLED, throttledDecision.effectiveTier)
      assertTrue(throttledDecision.isBatterySaverEngaged)
      assertTrue(throttledState.isEmergencyDiscoveryActive)
      assertEquals(BleScanMode.LOW_POWER, h.scannerBackend.startedModes.last())
      assertEquals(BleAdPowerTier.BATTERY_SAVER, h.advertiserBackend.startedRequests.last())

      h.controller.stop()
      runCurrent()
    }

  @Test
  fun unexpectedServiceDestructionAndStaleCallbacks_clearActiveStateAndCannotCorrupt() =
    runTest(StandardTestDispatcher()) {
      val h = createHarness(this, autoSucceedAdvertise = false)

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      val oldAdv = h.advertiserBackend.startedCallbacks.single()
      val oldScan = h.scannerBackend.startedCallbacks.single()
      assertTrue(h.controller.state.value.advertiserState is BleAdvertiserState.Starting)
      assertTrue(h.controller.state.value.scannerState is BleScannerState.Scanning)

      // OS unexpectedly destroys service -> clears active, desiredMode, emergency status
      h.controller.onUnexpectedServiceDestroyed()
      runCurrent()
      assertFalse(h.controller.state.value.isServiceActive)
      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertFalse(h.controller.state.value.isEmergencyDiscoveryActive)
      assertEquals(BleRuntimeDesiredMode.STOPPED, h.controller.state.value.desiredMode)
      assertEquals(BleRuntimeStopCause.SERVICE_DESTROYED_UNEXPECTED, h.controller.state.value.lastStopCause)
      assertEquals(0, h.scannerBackend.activeCount.get())

      // Stale callbacks arriving after service destruction must NOT change state or inject peers
      oldAdv.second.onStartSuccess(oldAdv.first)
      oldScan.second.onScanFailed(oldScan.first, 4)
      val validAdBytes =
        BleAdvertisementCodec.encodeServiceData(
          BleAdvertisementPayload(ephemeralNodeTag = 99, inventoryDigest32 = 100),
        )
      oldScan.second.onScanSighting(oldScan.first, BleRawScanSighting("AA:BB:CC:DD:EE:01", -55, validAdBytes))
      runCurrent()

      assertEquals(BleAdvertiserState.Stopped, h.controller.state.value.advertiserState)
      assertEquals(BleScannerState.Stopped, h.controller.state.value.scannerState)
      assertEquals(0, h.peerDiscoveryManager.peers.value.size)

      // Permission revocation mid-session stops runtime cleanly
      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      h.setSystemState(buildSystemState(sdkInt = 35, grantedPermissions = emptySet()))
      h.controller.refreshSystemState()
      runCurrent()
      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertEquals(BleRuntimeStopCause.PERMISSION_REVOKED, h.controller.state.value.lastStopCause)
    }

  @Test
  fun concurrentLifecycleTransitionsAndShutdown_remainSerializedAndLeakFree() {
    val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val h = createHarness(scope = realScope)
    val pool = Executors.newFixedThreadPool(6)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(6)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(6) { worker ->
      pool.submit {
        try {
          startGate.await()
          repeat(60) { iter ->
            h.clockMs.addAndGet(100L)
            when ((worker + iter) % 5) {
              0 -> h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY)
              1 -> h.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST)
              2 -> h.controller.refreshSystemState()
              3 -> h.controller.stop(BleRuntimeStopCause.USER_STOP)
              else -> h.controller.onUnexpectedServiceDestroyed()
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
    h.controller.shutdown()
    realScope.cancel()

    assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
    assertTrue(h.scannerBackend.maxActive.get() <= 1)
    assertTrue(h.advertiserBackend.maxActive.get() <= 1)
    assertEquals(0, h.scannerBackend.activeCount.get())
    assertEquals(0, h.advertiserBackend.activeCount.get())
    assertFalse(h.controller.state.value.isRuntimeStarted)
    assertFalse(h.controller.state.value.isServiceActive)
  }

  @Test
  fun dutyCycleStopInterleaving_preventsOldJobFromStartingRadiosAfterDestroy() {
    val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val h = createHarness(scope = realScope)
    val arrivedBeforeRadioStart = CountDownLatch(1)
    val allowOldJobResume = CountDownLatch(1)

    h.controller.beforeDutyCycleRadioStartHook = { gen ->
      if (gen == 1L) {
        arrivedBeforeRadioStart.countDown()
        allowOldJobResume.await(5, TimeUnit.SECONDS)
      }
    }

    assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
    assertTrue("Duty-cycle job did not reach hook", arrivedBeforeRadioStart.await(5, TimeUnit.SECONDS))
    val dutyJob = h.controller.activeDutyCycleJobForTest()!!

    val scanStartsBeforeStop = h.scannerBackend.startedModes.size
    val advStartsBeforeStop = h.advertiserBackend.startedRequests.size
    assertEquals(0, scanStartsBeforeStop)

    // Unexpected destruction happens right before old duty-cycle job touches radios
    h.controller.onUnexpectedServiceDestroyed()
    assertFalse(h.controller.state.value.isRuntimeStarted)
    assertFalse(h.controller.state.value.isServiceActive)
    assertEquals(0, h.scannerBackend.activeCount.get())
    assertEquals(0, h.advertiserBackend.activeCount.get())

    allowOldJobResume.countDown()
    runBlocking {
      dutyJob.join()
    }

    assertEquals(scanStartsBeforeStop, h.scannerBackend.startedModes.size)
    assertEquals(advStartsBeforeStop, h.advertiserBackend.startedRequests.size)
    assertEquals(0, h.scannerBackend.activeCount.get())
    assertEquals(0, h.advertiserBackend.activeCount.get())

    h.controller.shutdown()
    realScope.cancel()
  }

  @Test
  fun oldDutyCycleJob_cannotStopNewerSessionScannerAtRestBoundary() {
    val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val shortConfig =
      BleDutyCycleConfig(
        scanMode = BleScanMode.LOW_POWER,
        advertisePowerTier = BleAdPowerTier.BATTERY_SAVER,
        scanWindowMs = 1_000L,
        restWindowMs = 6_500L,
      )
    val fastPolicy =
      BlePowerPolicy(
        sosUrgentConfig = shortConfig.copy(scanMode = BleScanMode.BALANCED, advertisePowerTier = BleAdPowerTier.SOS_BURST),
        sosThrottledConfig = shortConfig,
        activeRelayConfig = shortConfig,
        passiveMonitorConfig = shortConfig,
        batterySaverGuardConfig = shortConfig,
      )

    var sysState = buildSystemState()
    val observer =
      BleSystemStateObserver(
        stateSource =
          object : BleSystemStateSource {
            override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState = sysState
          },
      )
    val advBackend = RecordingAdvertiserBackend()
    val scanBackend = RecordingScannerBackend()
    val discovery = PeerDiscoveryManager()
    val rateLimiter = BleScanRateLimiter()
    val controller =
      BleRuntimeController(
        systemStateObserver = observer,
        advertiserManager =
          BleAdvertiserManager(
            systemStateProvider = { observer.state.value },
            backend = advBackend,
            rotationScheduler = FakeRotationScheduler(),
          ),
        scannerManager =
          BleScannerManager(
            systemStateProvider = { observer.state.value },
            backend = scanBackend,
            rateLimiter = rateLimiter,
            peerDiscoveryManager = discovery,
          ),
        peerDiscoveryManager = discovery,
        powerPolicy = fastPolicy,
        batteryStateProvider = { BleBatteryState(80, isCharging = false, isPowerSaveMode = false) },
        coroutineScope = realScope,
      )

    val arrivedBeforeRestStop = CountDownLatch(1)
    val allowOldRestStop = CountDownLatch(1)
    controller.beforeDutyCycleRestStopHook = { gen ->
      if (gen == 1L) {
        arrivedBeforeRestStop.countDown()
        allowOldRestStop.await(5, TimeUnit.SECONDS)
      }
    }

    assertTrue(controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
    assertTrue("Gen 1 duty-cycle job did not reach rest stop hook", arrivedBeforeRestStop.await(5, TimeUnit.SECONDS))
    val gen1Job = controller.activeDutyCycleJobForTest()!!
    assertEquals(1, scanBackend.activeCount.get())

    // Replace gen 1 with a brand-new SOS session (gen 2) actively scanning
    controller.stop()
    assertTrue(controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))

    // Wait briefly until gen 2 scanner starts (startScanning runs in gen 2 duty cycle)
    val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (scanBackend.activeCount.get() < 1 && System.nanoTime() < deadlineNs) {
      Thread.sleep(5)
    }
    assertEquals(1, scanBackend.activeCount.get())
    val gen2ScanStarts = scanBackend.startedModes.size

    // Release gen 1 at its rest stop point; it MUST NOT stop gen 2's scanner
    allowOldRestStop.countDown()
    runBlocking {
      gen1Job.join()
    }

    assertEquals(1, scanBackend.activeCount.get())
    assertEquals(gen2ScanStarts, scanBackend.startedModes.size)
    assertTrue(controller.state.value.scannerState is BleScannerState.Scanning)
    assertEquals(BleScanMode.BALANCED, (controller.state.value.scannerState as BleScannerState.Scanning).scanMode)

    controller.shutdown()
    realScope.cancel()
  }

  @Test
  fun observerStartupRace_bluetoothOffBetweenStartAndCollectIsNotLost() =
    runTest(StandardTestDispatcher()) {
      val h = createHarness(this)

      // 1. Signal emitted right after systemStateObserver.start() before collector launches
      h.controller.afterObserverStartBeforeLaunchHook = {
        h.setSystemState(buildSystemState(isBluetoothEnabled = false))
        h.emitSignal(BluetoothAdapter.ACTION_STATE_CHANGED)
      }
      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertTrue(h.controller.state.value.isPausedBluetoothOff)
      assertEquals(0, h.scannerBackend.activeCount.get())
      assertEquals(0, h.advertiserBackend.activeCount.get())
      h.controller.stop()
      runCurrent()

      // 2. Signal emitted after startFromPromotedService queues obsJob, BEFORE obsJob runs .collect()
      h.controller.afterObserverStartBeforeLaunchHook = null
      h.setSystemState(buildSystemState(isBluetoothEnabled = true))
      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      // Now obsJob has not executed its initial collect() yet on StandardTestDispatcher; flip BT OFF now!
      h.setSystemState(buildSystemState(isBluetoothEnabled = false))
      h.emitSignal(BluetoothAdapter.ACTION_STATE_CHANGED)
      runCurrent()

      assertTrue(h.controller.state.value.isPausedBluetoothOff)
      assertEquals(0, h.scannerBackend.activeCount.get())
      assertEquals(0, h.advertiserBackend.activeCount.get())

      h.controller.stop()
      runCurrent()
    }

  @Test
  fun bluetoothOffThenUnexpectedDestructionThenBluetoothOn_doesNotResume() =
    runTest(StandardTestDispatcher()) {
      val h = createHarness(this)

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(1, h.scannerBackend.startedModes.size)
      assertEquals(1, h.advertiserBackend.startedRequests.size)

      // BT turns OFF while service active
      h.setSystemState(buildSystemState(isBluetoothEnabled = false))
      h.emitSignal(BluetoothAdapter.ACTION_STATE_CHANGED)
      runCurrent()
      assertTrue(h.controller.state.value.isPausedBluetoothOff)
      assertEquals(BleRuntimeDesiredMode.ACTIVE_RELAY, h.controller.state.value.desiredMode)

      // OS destroys service while BT is still OFF
      h.controller.onUnexpectedServiceDestroyed()
      runCurrent()
      assertFalse(h.controller.state.value.isServiceActive)
      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertEquals(BleRuntimeDesiredMode.STOPPED, h.controller.state.value.desiredMode)
      assertEquals(BleRuntimeStopCause.SERVICE_DESTROYED_UNEXPECTED, h.controller.state.value.lastStopCause)

      // BT turns ON later -> must NOT resume
      h.setSystemState(buildSystemState(isBluetoothEnabled = true))
      h.emitSignal(BluetoothAdapter.ACTION_STATE_CHANGED)
      h.controller.refreshSystemState()
      runCurrent()

      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertFalse(h.controller.state.value.isServiceActive)
      assertEquals(BleRuntimeDesiredMode.STOPPED, h.controller.state.value.desiredMode)
      assertEquals(1, h.scannerBackend.startedModes.size)
      assertEquals(1, h.advertiserBackend.startedRequests.size)
    }

  @Test
  fun batteryRecoveryRelayThrottlingAndOsPowerSaverTransitions_updateRadioConfigs() =
    runTest(StandardTestDispatcher()) {
      // 1. SOS recovery: 12% unplugged -> charging at 80% restores full SOS_URGENT_BURST
      val h1 =
        createHarness(
          scope = this,
          initialBatteryState = BleBatteryState(12, isCharging = false, isPowerSaveMode = false),
        )
      assertTrue(h1.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      assertEquals(BleEffectivePowerTier.SOS_BATTERY_SAVER_THROTTLED, h1.controller.state.value.powerDecision!!.effectiveTier)

      h1.setBatteryState(BleBatteryState(80, isCharging = true, isPowerSaveMode = false))
      h1.controller.refreshSystemState()
      assertEquals(BleEffectivePowerTier.SOS_URGENT_BURST, h1.controller.state.value.powerDecision!!.effectiveTier)
      assertEquals(BleAdPowerTier.SOS_BURST, h1.advertiserBackend.startedRequests.last())
      h1.controller.stop()
      runCurrent()

      // 2. ACTIVE_RELAY throttling under low battery
      val h2 =
        createHarness(
          scope = this,
          initialBatteryState = BleBatteryState(70, isCharging = false, isPowerSaveMode = false),
        )
      assertTrue(h2.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(BleEffectivePowerTier.ACTIVE_RELAY, h2.controller.state.value.powerDecision!!.effectiveTier)
      assertEquals(BleScanMode.BALANCED, h2.scannerBackend.startedModes.last())

      h2.setBatteryState(BleBatteryState(10, isCharging = false, isPowerSaveMode = false))
      h2.clockMs.addAndGet(30_000L)
      advanceTimeBy(30_000L)
      runCurrent()
      assertEquals(BleEffectivePowerTier.BATTERY_SAVER_GUARD, h2.controller.state.value.powerDecision!!.effectiveTier)
      assertEquals(BleScanMode.LOW_POWER, h2.scannerBackend.startedModes.last())
      assertEquals(BleAdPowerTier.BATTERY_SAVER, h2.advertiserBackend.startedRequests.last())
      h2.controller.stop()
      runCurrent()

      // 3. PASSIVE_MONITOR + OS Power Saver toggle while service active
      val h3 =
        createHarness(
          scope = this,
          initialBatteryState = BleBatteryState(90, isCharging = false, isPowerSaveMode = false),
        )
      assertTrue(h3.controller.startFromPromotedService(BleRuntimeDesiredMode.PASSIVE_MONITOR))
      runCurrent()
      assertEquals(BleEffectivePowerTier.PASSIVE_MONITOR, h3.controller.state.value.powerDecision!!.effectiveTier)

      h3.setBatteryState(BleBatteryState(90, isCharging = false, isPowerSaveMode = true))
      h3.controller.refreshSystemState()
      assertEquals(BleEffectivePowerTier.BATTERY_SAVER_GUARD, h3.controller.state.value.powerDecision!!.effectiveTier)
      assertEquals(BleAdPowerTier.BATTERY_SAVER, h3.advertiserBackend.startedRequests.last())

      h3.setBatteryState(BleBatteryState(90, isCharging = false, isPowerSaveMode = false))
      h3.controller.refreshSystemState()
      assertEquals(BleEffectivePowerTier.PASSIVE_MONITOR, h3.controller.state.value.powerDecision!!.effectiveTier)
      h3.controller.stop()
      runCurrent()
    }

  @Test
  fun terminalShutdown_rejectsSubsequentStartsAndIgnoresStaleCallbacks() =
    runTest(StandardTestDispatcher()) {
      val h = createHarness(this, autoSucceedAdvertise = false)
      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()

      val staleAdv = h.advertiserBackend.startedCallbacks.single()
      val staleScan = h.scannerBackend.startedCallbacks.single()

      h.controller.shutdown()
      runCurrent()

      assertFalse(h.controller.state.value.isRuntimeStarted)
      assertFalse(h.controller.state.value.isServiceActive)
      assertEquals(BleRuntimeStopCause.SHUTDOWN, h.controller.state.value.lastStopCause)

      // Subsequent start attempts after terminal shutdown are rejected
      assertFalse(h.controller.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      assertFalse(h.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      assertFalse(h.controller.state.value.isRuntimeStarted)

      // Stale callbacks arriving after shutdown cannot alter Stopped state or inject peers
      staleAdv.second.onStartSuccess(staleAdv.first)
      staleScan.second.onScanFailed(staleScan.first, 4)
      val adBytes = BleAdvertisementCodec.encodeServiceData(BleAdvertisementPayload(ephemeralNodeTag = 55, inventoryDigest32 = 12))
      staleScan.second.onScanSighting(staleScan.first, BleRawScanSighting("11:22:33:44:55:66", -50, adBytes))
      runCurrent()

      assertEquals(BleAdvertiserState.Stopped, h.controller.state.value.advertiserState)
      assertEquals(BleScannerState.Stopped, h.controller.state.value.scannerState)
      assertEquals(0, h.peerDiscoveryManager.peers.value.size)
    }

  @Test
  fun outboxSummaryRestoration_reconstructsSummaryAfterRestartAndClearsWhenDrained() =
    runTest(StandardTestDispatcher()) {
      // Simulate process recreation: in-memory cache is initially empty, while persisted DB flow
      // emits 1 active CRITICAL outbox summary.
      val restoredSummary =
        BleAdvertiseRequest(
          hasCritical = true,
          hasPendingRelay = true,
          inventoryDigest32 = 0x1A2B3C4D,
          queueCountBucket = 1,
        )
      val outboxSummaryFlow = kotlinx.coroutines.flow.MutableStateFlow(restoredSummary)
      val cachedSummary = java.util.concurrent.atomic.AtomicReference(BleAdvertiseRequest())
      val h =
        createHarness(
          scope = this,
          advertiseSummaryFlow = outboxSummaryFlow,
          cachedSummaryRef = cachedSummary,
        )

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()

      val restoredPayload = h.advertiserBackend.startedPayloads.last()
      assertTrue(restoredPayload.hasCritical)
      assertTrue(restoredPayload.hasPendingRelay)
      assertEquals(0x1A2B3C4D, restoredPayload.inventoryDigest32)
      assertEquals(1, restoredPayload.queueCountBucket)
      assertEquals(restoredSummary, cachedSummary.get())

      // Now simulate all queued outbox items becoming CONFIRMED/EXPIRED -> flags must clear.
      outboxSummaryFlow.value = BleAdvertiseRequest()
      runCurrent()

      val clearedPayload = h.advertiserBackend.startedPayloads.last()
      assertFalse(clearedPayload.hasCritical)
      assertFalse(clearedPayload.hasPendingRelay)
      assertEquals(0, clearedPayload.inventoryDigest32)
      assertEquals(0, clearedPayload.queueCountBucket)
      assertEquals(BleAdvertiseRequest(), cachedSummary.get())

      h.controller.stop()
      runCurrent()
    }

  @Test
  fun outboxSummaryFlowError_failsSafelyWithoutFabricatedFlags() =
    runTest(StandardTestDispatcher()) {
      val failingFlow =
        kotlinx.coroutines.flow.flow<BleAdvertiseRequest> {
          throw IllegalStateException("SQLite read error")
        }
      val cachedSummary =
        java.util.concurrent.atomic.AtomicReference(
          BleAdvertiseRequest(hasCritical = true, hasPendingRelay = true, queueCountBucket = 3, inventoryDigest32 = 99),
        )
      val h =
        createHarness(
          scope = this,
          advertiseSummaryFlow = failingFlow,
          cachedSummaryRef = cachedSummary,
        )

      assertTrue(h.controller.startFromPromotedService(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()

      // Must fail closed to empty flags, never fabricating SOS urgency.
      val payload = h.advertiserBackend.startedPayloads.last()
      assertFalse(payload.hasCritical)
      assertFalse(payload.hasPendingRelay)
      assertEquals(0, payload.queueCountBucket)
      assertEquals(0, payload.inventoryDigest32)

      h.controller.stop()
      runCurrent()
    }
}
