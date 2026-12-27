package com.meshrescue.app.communication.bluetooth

import android.Manifest
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleScannerManagerTest {

  private class FakeScannerBackend(
    private val returnNullHandle: Boolean = false,
    private val failSynchronouslyErrorCode: Int? = null,
    private val throwOnStop: Boolean = false,
  ) : BleScannerBackend {
    data class StartedScanCall(
      val generation: Long,
      val scanMode: BleScanMode,
      val callbacks: BleScannerCallbacks,
    )

    val startedCalls = Collections.synchronizedList(mutableListOf<StartedScanCall>())
    val stoppedGenerations = Collections.synchronizedList(mutableListOf<Long>())

    override fun startScan(
      generation: Long,
      scanMode: BleScanMode,
      callbacks: BleScannerCallbacks,
    ): BleScannerHandle? {
      startedCalls.add(StartedScanCall(generation, scanMode, callbacks))
      if (returnNullHandle) return null
      if (failSynchronouslyErrorCode != null) {
        callbacks.onScanFailed(generation, failSynchronouslyErrorCode)
      }
      return object : BleScannerHandle {
        override fun stop() {
          stoppedGenerations.add(generation)
          if (throwOnStop) throw IllegalStateException("Simulated stopScan failure")
        }
      }
    }
  }

  private fun scanReadySystemState(
    sdkInt: Int = 34,
    isBluetoothEnabled: Boolean = true,
    isLocationEnabled: Boolean = true,
    canScanPermission: Boolean = true,
    hasBleFeature: Boolean = true,
  ): BleSystemState {
    val perms =
      if (canScanPermission) {
        if (sdkInt >= 31) {
          setOf(Manifest.permission.BLUETOOTH_SCAN)
        } else {
          setOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
      } else {
        emptySet()
      }
    val permissionStatus =
      BlePermissionPolicy.evaluate(
        sdkInt = sdkInt,
        isBluetoothEnabled = isBluetoothEnabled,
        isLocationEnabled = isLocationEnabled,
        isPermissionGranted = { it in perms },
      )
    val capabilityStatus =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = hasBleFeature,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = isBluetoothEnabled,
          hasLeScanner = hasBleFeature && isBluetoothEnabled,
          hasLeAdvertiser = true,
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

  @Test
  fun permissionLocationAndCapabilityChecks_handleLegacyAndAndroid12CompatibilityWithoutLeakingQuota() {
    val rateLimiter = BleScanRateLimiter(clockMs = { 10_000L })
    val backend = FakeScannerBackend()
    val discovery = PeerDiscoveryManager(clockMs = { 10_000L })
    var state = scanReadySystemState(sdkInt = 29, isLocationEnabled = false)

    val manager =
      BleScannerManager(
        systemStateProvider = { state },
        backend = backend,
        rateLimiter = rateLimiter,
        peerDiscoveryManager = discovery,
      )

    // API 29 Location OFF blocks scan without consuming rate limiter slots
    assertFalse(manager.startScanning())
    assertTrue(manager.state.value is BleScannerState.Unavailable)
    assertEquals(0, rateLimiter.activeStartsInWindow())
    assertTrue(backend.startedCalls.isEmpty())

    // API 29 Location ON + FINE_LOCATION succeeds
    state = scanReadySystemState(sdkInt = 29, isLocationEnabled = true)
    assertTrue(manager.startScanning(BleScanMode.LOW_POWER))
    assertTrue(manager.state.value is BleScannerState.Scanning)
    manager.stopScanning()

    // Android 12+ (API 33) with Location OFF still succeeds because neverForLocation is declared
    state = scanReadySystemState(sdkInt = 33, isLocationEnabled = false)
    assertTrue(manager.startScanning(BleScanMode.BALANCED))
    assertTrue(manager.state.value is BleScannerState.Scanning)
    manager.stopScanning()

    // Missing BLUETOOTH_SCAN on API 34 blocks scan without touching rate limiter
    val activeBeforeBlocked = rateLimiter.activeStartsInWindow()
    state = scanReadySystemState(sdkInt = 34, canScanPermission = false)
    assertFalse(manager.startScanning())
    assertTrue(manager.state.value is BleScannerState.Unavailable)
    assertEquals(activeBeforeBlocked, rateLimiter.activeStartsInWindow())

    // Bluetooth OFF blocks scan
    state = scanReadySystemState(sdkInt = 34, isBluetoothEnabled = false)
    assertFalse(manager.startScanning())
    assertTrue(manager.state.value is BleScannerState.Unavailable)
  }

  @Test
  fun duplicateSuppressionRateLimitThrottlingRollbackAndModeSwitchThrottle_workSafely() {
    var nowMs = 1_000L
    val rateLimiter = BleScanRateLimiter(maxStartsPerWindow = 5, windowMs = 30_000L, clockMs = { nowMs })
    val backend = FakeScannerBackend()
    val discovery = PeerDiscoveryManager(clockMs = { nowMs })
    val manager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = backend,
        rateLimiter = rateLimiter,
        peerDiscoveryManager = discovery,
      )

    // Start LOW_POWER -> consumes 1 slot; duplicate start is a no-op (still 1 slot)
    assertTrue(manager.startScanning(BleScanMode.LOW_POWER))
    assertTrue(manager.startScanning(BleScanMode.LOW_POWER))
    assertEquals(1, rateLimiter.activeStartsInWindow())
    assertEquals(1, backend.startedCalls.size)

    // Consume remaining 4 slots across mode switches/restarts
    repeat(4) { idx ->
      nowMs += 100L
      val mode =
        when (idx % 3) {
          0 -> BleScanMode.BALANCED
          1 -> BleScanMode.LOW_LATENCY
          else -> BleScanMode.LOW_POWER
        }
      assertTrue(manager.startScanning(mode))
    }
    assertEquals(5, rateLimiter.activeStartsInWindow())
    assertTrue(manager.state.value is BleScannerState.Scanning)

    // Switching mode when rate limiter is exhausted cleanly stops existing handle and enters Throttled
    val stoppedBeforeThrottle = backend.stoppedGenerations.size
    nowMs += 100L
    assertFalse(manager.startScanning(BleScanMode.LOW_LATENCY))
    val throttled = manager.state.value as BleScannerState.Throttled
    assertTrue(throttled.retryAfterMs > 0L)
    assertEquals(stoppedBeforeThrottle + 1, backend.stoppedGenerations.size)

    // Rollback on synchronous backend failure (null handle) frees the acquired rate-limiter slot
    nowMs += 35_000L
    val failingBackend = FakeScannerBackend(returnNullHandle = true)
    val failingManager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = failingBackend,
        rateLimiter = rateLimiter,
        peerDiscoveryManager = discovery,
      )
    assertEquals(0, rateLimiter.activeStartsInWindow())
    assertFalse(failingManager.startScanning(BleScanMode.LOW_POWER))
    assertTrue(failingManager.state.value is BleScannerState.Unavailable)
    assertEquals(0, rateLimiter.activeStartsInWindow())
  }

  @Test
  fun validSightingsPopulatePeerDiscoveryWithoutTrustAndMalformedPacketsAreIgnored() {
    val backend = FakeScannerBackend()
    val discovery = PeerDiscoveryManager(clockMs = { 5_000L })
    val manager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = backend,
        rateLimiter = BleScanRateLimiter(clockMs = { 5_000L }),
        peerDiscoveryManager = discovery,
      )

    assertTrue(manager.startScanning(BleScanMode.BALANCED))
    val active = manager.state.value as BleScannerState.Scanning
    val callback = backend.startedCalls.single().callbacks

    val validBytes1 =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(
          hasCritical = true,
          isVerifiedResponder = true, // Spoofed unauthenticated flag
          hasInternetGateway = true,
          ephemeralNodeTag = 0x10203040,
          inventoryDigest32 = 0x50607080,
          wifiDirectReady = true,
          powerTier = BleAdPowerTier.SOS_BURST,
          queueCountBucket = 12,
        ),
      )
    val validBytes2 =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(
          ephemeralNodeTag = 0x01020304,
          inventoryDigest32 = 0x090A0B0C,
        ),
      )

    // Malformed payloads, missing data, or blank addresses must be ignored
    callback.onScanSighting(active.generation, BleRawScanSighting("AA:BB:CC:DD:EE:01", -60, byteArrayOf(0x10)))
    val reservedBitBytes = validBytes1.copyOf().apply { this[9] = (this[9].toInt() or 0x80).toByte() }
    callback.onScanSighting(active.generation, BleRawScanSighting("AA:BB:CC:DD:EE:02", -60, reservedBitBytes))
    callback.onScanSighting(active.generation, BleRawScanSighting("  ", -60, validBytes1))
    callback.onScanSighting(active.generation, BleRawScanSighting("AA:BB:CC:DD:EE:03", -60, null))
    assertTrue(discovery.peers.value.isEmpty())

    // Multiple valid sightings (as delivered in batch results) update PeerDiscoveryManager with null verifiedPeerDeviceId
    callback.onScanSighting(active.generation, BleRawScanSighting("AA:BB:CC:DD:EE:04", -55, validBytes1))
    callback.onScanSighting(active.generation, BleRawScanSighting("AA:BB:CC:DD:EE:05", -68, validBytes2))
    assertEquals(2, discovery.peers.value.size)

    val peer1 = discovery.getPeer("AA:BB:CC:DD:EE:04")
    assertNotNull(peer1)
    assertNull(peer1!!.verifiedPeerDeviceId)
    assertTrue(peer1.unauthenticatedHints.hasCritical)
    assertEquals(0x10203040, peer1.ephemeralTag)
    assertNull(discovery.getPeer("AA:BB:CC:DD:EE:05")!!.verifiedPeerDeviceId)
  }

  @Test
  fun staleCallbacksDuringRestartAndStopExceptions_cannotCorruptScannerState() {
    val backend = FakeScannerBackend()
    val discovery = PeerDiscoveryManager(clockMs = { 5_000L })
    val manager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = backend,
        rateLimiter = BleScanRateLimiter(clockMs = { 5_000L }),
        peerDiscoveryManager = discovery,
      )

    val validBytes =
      BleAdvertisementCodec.encodeServiceData(
        BleAdvertisementPayload(ephemeralNodeTag = 1, inventoryDigest32 = 2),
      )

    // Start gen 1, then switch to BALANCED (gen 2)
    assertTrue(manager.startScanning(BleScanMode.LOW_POWER))
    val call1 = backend.startedCalls[0]
    assertTrue(manager.startScanning(BleScanMode.BALANCED))
    val call2 = backend.startedCalls[1]
    val activeGen2 = manager.state.value as BleScannerState.Scanning
    assertEquals(BleScanMode.BALANCED, activeGen2.scanMode)

    // Stale gen-1 sighting & scan failure while gen-2 is actively scanning MUST be ignored
    call1.callbacks.onScanSighting(call1.generation, BleRawScanSighting("AA:BB:CC:DD:EE:10", -50, validBytes))
    call1.callbacks.onScanFailed(call1.generation, 2)
    assertTrue(discovery.peers.value.isEmpty())
    assertEquals(activeGen2, manager.state.value)

    // Synchronous onScanFailed inside backend.startScan stops returned handle & preserves Failed
    val syncFailBackend = FakeScannerBackend(failSynchronouslyErrorCode = 4)
    val syncFailManager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = syncFailBackend,
        rateLimiter = BleScanRateLimiter(clockMs = { 5_000L }),
        peerDiscoveryManager = discovery,
      )
    assertFalse(syncFailManager.startScanning(BleScanMode.LOW_POWER))
    assertEquals(4, (syncFailManager.state.value as BleScannerState.Failed).errorCode)
    assertEquals(1, syncFailBackend.stoppedGenerations.size)

    // Exceptions from backend stop() never leave active state behind
    val throwingBackend = FakeScannerBackend(throwOnStop = true)
    val throwingManager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = throwingBackend,
        rateLimiter = BleScanRateLimiter(clockMs = { 5_000L }),
        peerDiscoveryManager = discovery,
      )
    assertTrue(throwingManager.startScanning(BleScanMode.LOW_POWER))
    throwingManager.stopScanning()
    assertEquals(BleScannerState.Stopped, throwingManager.state.value)
    assertEquals(1, throwingBackend.stoppedGenerations.size)

    // System state dropping Bluetooth OFF transitions to Unavailable
    assertTrue(throwingManager.startScanning(BleScanMode.LOW_POWER))
    throwingManager.onSystemStateChanged(scanReadySystemState(isBluetoothEnabled = false))
    assertTrue(throwingManager.state.value is BleScannerState.Unavailable)
  }

  @Test
  fun concurrentScanningSightingsAndStops_completeCleanlyWithoutLeaks() {
    val activeHandles = AtomicInteger(0)
    val maxActiveHandles = AtomicInteger(0)
    val clock = AtomicLong(1_000L)
    val discovery = PeerDiscoveryManager(clockMs = { clock.get() })
    val rateLimiter = BleScanRateLimiter(maxStartsPerWindow = 100, windowMs = 1_000L, clockMs = { clock.get() })
    val stressBackend =
      object : BleScannerBackend {
        override fun startScan(
          generation: Long,
          scanMode: BleScanMode,
          callbacks: BleScannerCallbacks,
        ): BleScannerHandle {
          val count = activeHandles.incrementAndGet()
          maxActiveHandles.updateAndGet { prev -> maxOf(prev, count) }
          val sampleBytes =
            BleAdvertisementCodec.encodeServiceData(
              BleAdvertisementPayload(ephemeralNodeTag = generation.toInt(), inventoryDigest32 = 99),
            )
          callbacks.onScanSighting(generation, BleRawScanSighting("PEER_${generation % 10}", -60, sampleBytes))
          return object : BleScannerHandle {
            override fun stop() {
              activeHandles.decrementAndGet()
            }
          }
        }
      }

    val manager =
      BleScannerManager(
        systemStateProvider = { scanReadySystemState() },
        backend = stressBackend,
        rateLimiter = rateLimiter,
        peerDiscoveryManager = discovery,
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
            clock.addAndGet(50L)
            when ((worker + iter) % 3) {
              0 -> manager.startScanning(BleScanMode.LOW_POWER)
              1 -> manager.startScanning(BleScanMode.BALANCED)
              else -> manager.stopScanning()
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
    manager.stopScanning()

    assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
    assertEquals(1, maxActiveHandles.get())
    assertEquals(0, activeHandles.get())
    assertEquals(BleScannerState.Stopped, manager.state.value)
  }
}
