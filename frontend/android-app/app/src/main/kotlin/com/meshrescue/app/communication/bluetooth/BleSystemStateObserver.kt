package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class BleAdapterState {
  ON,
  OFF,
  TURNING_ON,
  TURNING_OFF,
  UNAVAILABLE,
}

/**
 * Unified snapshot of Bluetooth adapter state, runtime permissions, Location Mode, and
 * independent Central/Advertiser/GATT-Server hardware readiness across Android API 24–36.
 */
data class BleSystemState(
  val adapterState: BleAdapterState,
  val permissionStatus: BlePermissionStatus,
  val capabilityStatus: BleCapabilityStatus,
  val advertiseStartFailureCode: Int? = null,
) {
  val isBluetoothEnabled: Boolean
    get() = adapterState == BleAdapterState.ON && permissionStatus.isBluetoothEnabled

  val canScan: Boolean
    get() = isBluetoothEnabled && permissionStatus.canScan && capabilityStatus.centralSupported

  val canAdvertise: Boolean
    get() =
      isBluetoothEnabled &&
        permissionStatus.canAdvertise &&
        capabilityStatus.hasBleFeature &&
        capabilityStatus.hasBluetoothAdapter &&
        capabilityStatus.advertisingSupported

  val isLocationEnabled: Boolean
    get() = permissionStatus.isLocationEnabled

  val operatingMode: BleOperatingMode
    get() = capabilityStatus.operatingMode
}

/**
 * Reads authoritative Bluetooth adapter, permission, and capability state from the host environment.
 */
interface BleSystemStateSource {
  fun readSystemState(advertiseStartFailureCode: Int? = null): BleSystemState
}

/**
 * Subscribes to OS broadcast or test signals indicating Bluetooth or Location Mode changes.
 */
fun interface BleSignalRegistrar {
  fun register(onSignal: (signalAction: String?) -> Unit): AutoCloseable
}

/**
 * Thread-safe Bluetooth & Location system-state monitor with idempotent lifecycle cleanup.
 *
 * Tracks the previous [BleAdapterState] and clears transient [advertiseStartFailureCode] only on
 * meaningful adapter enable/disable transitions while performing a single authoritative read per
 * steady-state broadcast.
 */
open class BleSystemStateObserver(
  private val stateSource: BleSystemStateSource,
  private val signalRegistrar: BleSignalRegistrar = BleSignalRegistrar { AutoCloseable {} },
) {
  private val lock = Any()
  private var activeRegistration: AutoCloseable? = null
  private var advertiseStartFailureCode: Int? = null
  private val initialState = stateSource.readSystemState(null)
  private var previousAdapterState: BleAdapterState = initialState.adapterState
  private val _state = MutableStateFlow(initialState)
  val state: StateFlow<BleSystemState> = _state.asStateFlow()

  val isObserving: Boolean
    get() = synchronized(lock) { activeRegistration != null }

  fun start(): BleSystemState =
    synchronized(lock) {
      if (activeRegistration == null) {
        activeRegistration =
          signalRegistrar.register { signalAction ->
            handleSignal(signalAction)
          }
      }
      refreshLocked()
    }

  fun refresh(): BleSystemState =
    synchronized(lock) {
      refreshLocked()
    }

  fun reportAdvertiseStartFailure(errorCode: Int?): BleSystemState =
    synchronized(lock) {
      advertiseStartFailureCode = errorCode
      refreshLocked()
    }

  fun stop() {
    synchronized(lock) {
      val registration = activeRegistration ?: return
      activeRegistration = null
      try {
        registration.close()
      } catch (_: Exception) {
        // Ignore already-unregistered receiver exceptions during cleanup.
      }
    }
  }

  private fun handleSignal(signalAction: String?) {
    synchronized(lock) {
      val observed = stateSource.readSystemState(advertiseStartFailureCode)
      val newAdapterState = observed.adapterState
      val priorAdapterState = previousAdapterState

      val meaningfulAdapterTransition =
        signalAction == BluetoothAdapter.ACTION_STATE_CHANGED &&
          newAdapterState != priorAdapterState &&
          (
            newAdapterState == BleAdapterState.OFF ||
              newAdapterState == BleAdapterState.TURNING_OFF ||
              (newAdapterState == BleAdapterState.ON && priorAdapterState != BleAdapterState.ON)
          )

      val finalState =
        if (meaningfulAdapterTransition && advertiseStartFailureCode != null) {
          advertiseStartFailureCode = null
          stateSource.readSystemState(null)
        } else {
          observed
        }

      previousAdapterState = finalState.adapterState
      _state.value = finalState
    }
  }

  private fun refreshLocked(): BleSystemState {
    val updated = stateSource.readSystemState(advertiseStartFailureCode)
    previousAdapterState = updated.adapterState
    _state.value = updated
    return updated
  }
}

/**
 * Android API 24–36 implementation backed by [BlePermissionChecker], [BleCapabilityChecker],
 * and non-exported dynamic [BroadcastReceiver] registration for Bluetooth & Location state changes.
 */
class AndroidBleSystemStateSource(
  context: Context,
  private val permissionChecker: BlePermissionChecker = BlePermissionChecker(context),
  private val capabilityChecker: BleCapabilityChecker = BleCapabilityChecker(context, permissionChecker),
) : BleSystemStateSource {
  private val appContext = context.applicationContext

  @SuppressLint("MissingPermission")
  override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState {
    val permissionStatus = permissionChecker.evaluate()
    val capabilityStatus =
      capabilityChecker.evaluate(
        probeGattServer = false,
        advertiseStartFailureCode = advertiseStartFailureCode,
      )
    val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter = manager?.adapter
    val adapterState =
      if (adapter == null) {
        BleAdapterState.UNAVAILABLE
      } else {
        try {
          when (adapter.state) {
            BluetoothAdapter.STATE_ON -> BleAdapterState.ON
            BluetoothAdapter.STATE_OFF -> BleAdapterState.OFF
            BluetoothAdapter.STATE_TURNING_ON -> BleAdapterState.TURNING_ON
            BluetoothAdapter.STATE_TURNING_OFF -> BleAdapterState.TURNING_OFF
            else -> if (permissionStatus.isBluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF
          }
        } catch (_: SecurityException) {
          if (permissionStatus.isBluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF
        }
      }

    return BleSystemState(
      adapterState = adapterState,
      permissionStatus = permissionStatus,
      capabilityStatus = capabilityStatus,
      advertiseStartFailureCode = advertiseStartFailureCode,
    )
  }
}

class AndroidBleSystemStateObserver(
  context: Context,
  permissionChecker: BlePermissionChecker = BlePermissionChecker(context),
  capabilityChecker: BleCapabilityChecker = BleCapabilityChecker(context, permissionChecker),
) : BleSystemStateObserver(
    stateSource = AndroidBleSystemStateSource(context, permissionChecker, capabilityChecker),
    signalRegistrar = createAndroidRegistrar(context.applicationContext),
  ) {
  companion object {
    private fun createAndroidRegistrar(appContext: Context): BleSignalRegistrar =
      BleSignalRegistrar { onSignal ->
        val expectedLocationAction =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            LocationManager.MODE_CHANGED_ACTION
          } else {
            @Suppress("DEPRECATION")
            LocationManager.PROVIDERS_CHANGED_ACTION
          }
        val filter =
          IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(expectedLocationAction)
          }
        val receiver =
          object : BroadcastReceiver() {
            override fun onReceive(
              context: Context?,
              intent: Intent?,
            ) {
              val action = intent?.action ?: return
              if (action == BluetoothAdapter.ACTION_STATE_CHANGED || action == expectedLocationAction) {
                onSignal(action)
              }
            }
          }
        ContextCompat.registerReceiver(
          appContext,
          receiver,
          filter,
          ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        AutoCloseable {
          try {
            appContext.unregisterReceiver(receiver)
          } catch (_: IllegalArgumentException) {
            // Receiver was already unregistered.
          }
        }
      }
  }
}
