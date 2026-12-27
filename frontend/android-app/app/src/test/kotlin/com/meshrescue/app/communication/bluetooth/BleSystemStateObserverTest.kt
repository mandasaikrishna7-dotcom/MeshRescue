package com.meshrescue.app.communication.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSystemStateObserverTest {

  private fun systemState(
    sdkInt: Int = 34,
    adapterState: BleAdapterState = BleAdapterState.ON,
    isBluetoothEnabled: Boolean = true,
    isLocationEnabled: Boolean = true,
    grantedPermissions: Set<String> =
      setOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
      ),
    hasBleFeature: Boolean = true,
    hasScanner: Boolean = true,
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
          hasBleFeature = hasBleFeature,
          hasBluetoothAdapter = adapterState != BleAdapterState.UNAVAILABLE,
          isBluetoothEnabled = isBluetoothEnabled,
          hasLeScanner = hasScanner && isBluetoothEnabled,
          hasLeAdvertiser = hasAdvertiser && isBluetoothEnabled,
          isMultipleAdvertisementSupported = true,
          gattServerSupportState =
            if (isBluetoothEnabled) GattServerSupportState.SUPPORTED else GattServerSupportState.DISABLED_BLUETOOTH_OFF,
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
  fun startStopAreIdempotentAndReflectLocationAndBluetoothTransitions() {
    var current =
      systemState(
        sdkInt = 29,
        adapterState = BleAdapterState.ON,
        isBluetoothEnabled = true,
        isLocationEnabled = false,
        grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
      )
    var triggerSignal: ((String?) -> Unit)? = null
    val registerCalls = AtomicInteger(0)
    val closeCalls = AtomicInteger(0)

    val observer =
      BleSystemStateObserver(
        stateSource =
          object : BleSystemStateSource {
            override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState =
              current.copy(advertiseStartFailureCode = advertiseStartFailureCode)
          },
        signalRegistrar =
          BleSignalRegistrar { onSignal ->
            registerCalls.incrementAndGet()
            triggerSignal = onSignal
            AutoCloseable {
              closeCalls.incrementAndGet()
              throw IllegalArgumentException("Already unregistered")
            }
          },
      )

    assertFalse(observer.state.value.canScan)
    assertTrue(observer.state.value.canAdvertise)

    val started1 = observer.start()
    val started2 = observer.start()
    assertEquals(1, registerCalls.get())
    assertTrue(observer.isObserving)
    assertFalse(started1.canScan)
    assertEquals(started1, started2)

    current =
      systemState(
        sdkInt = 29,
        adapterState = BleAdapterState.ON,
        isBluetoothEnabled = true,
        isLocationEnabled = true,
        grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
      )
    triggerSignal?.invoke("android.location.MODE_CHANGED")
    assertTrue(observer.state.value.canScan)

    current =
      systemState(
        sdkInt = 29,
        adapterState = BleAdapterState.OFF,
        isBluetoothEnabled = false,
        isLocationEnabled = true,
        grantedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
      )
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertFalse(observer.state.value.isBluetoothEnabled)
    assertFalse(observer.state.value.canScan)
    assertFalse(observer.state.value.canAdvertise)

    observer.stop()
    observer.stop()
    assertFalse(observer.isObserving)
    assertEquals(1, closeCalls.get())
  }

  @Test
  fun broadcastPerformsSingleAuthoritativeReadAndClearsFailureOnlyOnMeaningfulTransition() {
    var current = systemState(adapterState = BleAdapterState.ON, isBluetoothEnabled = true)
    var triggerSignal: ((String?) -> Unit)? = null
    val readCount = AtomicInteger(0)

    val observer =
      BleSystemStateObserver(
        stateSource =
          object : BleSystemStateSource {
            override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState {
              readCount.incrementAndGet()
              return systemState(
                adapterState = current.adapterState,
                isBluetoothEnabled = current.isBluetoothEnabled,
                isLocationEnabled = current.isLocationEnabled,
                grantedPermissions =
                  if (current.permissionStatus.canAdvertise) {
                    setOf(
                      Manifest.permission.BLUETOOTH_SCAN,
                      Manifest.permission.BLUETOOTH_ADVERTISE,
                      Manifest.permission.BLUETOOTH_CONNECT,
                    )
                  } else {
                    setOf(Manifest.permission.BLUETOOTH_SCAN)
                  },
                advertiseStartFailureCode = advertiseStartFailureCode,
              )
            }
          },
        signalRegistrar =
          BleSignalRegistrar { onSignal ->
            triggerSignal = onSignal
            AutoCloseable {}
          },
      )

    readCount.set(0)
    observer.start()
    assertEquals(1, readCount.get())

    // Steady-state ACTION_STATE_CHANGED triggers exactly 1 read
    readCount.set(0)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertEquals(1, readCount.get())

    // Report failure while ON; repeated ON broadcast or TURNING_ON does NOT clear it
    observer.reportAdvertiseStartFailure(4)
    assertEquals(4, observer.state.value.advertiseStartFailureCode)
    assertFalse(observer.state.value.canAdvertise)

    readCount.set(0)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertEquals(1, readCount.get())
    assertEquals(4, observer.state.value.advertiseStartFailureCode)

    // Non-meaningful Location broadcast while failure is active also performs 1 read and preserves failure
    readCount.set(0)
    triggerSignal?.invoke("android.location.MODE_CHANGED")
    assertEquals(1, readCount.get())
    assertEquals(4, observer.state.value.advertiseStartFailureCode)

    // Transient TURNING_OFF disables BLE and clears transient failure
    current = systemState(adapterState = BleAdapterState.TURNING_OFF, isBluetoothEnabled = false)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertNull(observer.state.value.advertiseStartFailureCode)
    assertFalse(observer.state.value.isBluetoothEnabled)

    // Subsequent OFF broadcast keeps failure null and triggers only 1 read
    current = systemState(adapterState = BleAdapterState.OFF, isBluetoothEnabled = false)
    readCount.set(0)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertEquals(1, readCount.get())
    assertNull(observer.state.value.advertiseStartFailureCode)

    // Adapter UNAVAILABLE & TURNING_ON report non-enabled states cleanly
    current = systemState(adapterState = BleAdapterState.TURNING_ON, isBluetoothEnabled = false)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertFalse(observer.state.value.isBluetoothEnabled)

    current = systemState(adapterState = BleAdapterState.UNAVAILABLE, isBluetoothEnabled = false)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertFalse(observer.state.value.isBluetoothEnabled)

    // Turning back ON becomes advertise-ready
    current = systemState(adapterState = BleAdapterState.ON, isBluetoothEnabled = true)
    triggerSignal?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
    assertTrue(observer.state.value.canAdvertise)

    // Explicit refresh detects permission revocation
    current = systemState(grantedPermissions = setOf(Manifest.permission.BLUETOOTH_SCAN))
    val refreshed = observer.refresh()
    assertFalse(refreshed.canAdvertise)
    assertTrue(refreshed.canScan)
  }

  @Test
  fun concurrentLifecycleAndSignalRefreshes_remainThreadSafe() {
    var signalCallback: ((String?) -> Unit)? = null
    val observer =
      BleSystemStateObserver(
        stateSource =
          object : BleSystemStateSource {
            override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState =
              systemState(advertiseStartFailureCode = advertiseStartFailureCode)
          },
        signalRegistrar =
          BleSignalRegistrar { onSignal ->
            signalCallback = onSignal
            AutoCloseable {}
          },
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
            when ((worker + iter) % 5) {
              0 -> observer.start()
              1 -> observer.refresh()
              2 -> observer.reportAdvertiseStartFailure(if (iter % 2 == 0) 1 else null)
              3 -> signalCallback?.invoke(BluetoothAdapter.ACTION_STATE_CHANGED)
              else -> observer.stop()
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
    assertTrue(doneGate.await(10, TimeUnit.SECONDS))
    pool.shutdownNow()
    observer.stop()
    assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
  }
}
