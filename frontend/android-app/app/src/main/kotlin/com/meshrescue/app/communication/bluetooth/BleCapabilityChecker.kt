package com.meshrescue.app.communication.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager

enum class GattServerSupportState {
  SUPPORTED,
  UNSUPPORTED,
  DISABLED_BLUETOOTH_OFF,
  MISSING_PERMISSION,
  UNPROBED,
}

enum class BleOperatingMode {
  DUAL_ROLE,
  CENTRAL_AND_GATT_SERVER_ONLY,
  CENTRAL_AND_ADVERTISER_ONLY,
  CENTRAL_ONLY,
  UNAVAILABLE,
}

/**
 * Hardware and OS capability snapshot used to evaluate Central, Advertiser,
 * and GATT Server readiness independently.
 */
data class BleHardwareSnapshot(
  val hasBleFeature: Boolean,
  val hasBluetoothAdapter: Boolean,
  val isBluetoothEnabled: Boolean,
  val hasLeScanner: Boolean,
  val hasLeAdvertiser: Boolean,
  val isMultipleAdvertisementSupported: Boolean,
  val gattServerSupportState: GattServerSupportState,
  val advertiseStartFailureCode: Int? = null,
)

data class BleCapabilityStatus(
  val hasBleFeature: Boolean,
  val hasBluetoothAdapter: Boolean,
  val isBluetoothEnabled: Boolean,
  val centralSupported: Boolean,
  val advertisingSupported: Boolean,
  val multipleAdvertisementSupported: Boolean,
  val gattServerSupportState: GattServerSupportState,
  val gattServerSupported: Boolean,
  val canOperateCentralOnly: Boolean,
  val operatingMode: BleOperatingMode,
)

/**
 * Evaluates Central scanning, BLE advertising, and GATT Server capabilities independently.
 * Does not treat `isMultipleAdvertisementSupported()` as the sole peripheral gate and preserves
 * Central-only operation when peripheral roles are unavailable.
 */
object BleCapabilityPolicy {
  fun evaluate(snapshot: BleHardwareSnapshot): BleCapabilityStatus {
    val centralReady =
      snapshot.hasBleFeature &&
        snapshot.hasBluetoothAdapter &&
        snapshot.isBluetoothEnabled &&
        snapshot.hasLeScanner

    val advertisingReady =
      snapshot.hasBleFeature &&
        snapshot.hasBluetoothAdapter &&
        snapshot.isBluetoothEnabled &&
        snapshot.hasLeAdvertiser &&
        snapshot.advertiseStartFailureCode == null

    val gattServerReady =
      snapshot.hasBleFeature &&
        snapshot.hasBluetoothAdapter &&
        snapshot.isBluetoothEnabled &&
        snapshot.gattServerSupportState == GattServerSupportState.SUPPORTED

    val operatingMode =
      when {
        !centralReady -> BleOperatingMode.UNAVAILABLE
        advertisingReady && gattServerReady -> BleOperatingMode.DUAL_ROLE
        gattServerReady -> BleOperatingMode.CENTRAL_AND_GATT_SERVER_ONLY
        advertisingReady -> BleOperatingMode.CENTRAL_AND_ADVERTISER_ONLY
        else -> BleOperatingMode.CENTRAL_ONLY
      }

    return BleCapabilityStatus(
      hasBleFeature = snapshot.hasBleFeature,
      hasBluetoothAdapter = snapshot.hasBluetoothAdapter,
      isBluetoothEnabled = snapshot.isBluetoothEnabled,
      centralSupported = centralReady,
      advertisingSupported = advertisingReady,
      multipleAdvertisementSupported = snapshot.isMultipleAdvertisementSupported,
      gattServerSupportState = snapshot.gattServerSupportState,
      gattServerSupported = gattServerReady,
      canOperateCentralOnly = centralReady,
      operatingMode = operatingMode,
    )
  }
}

/**
 * Probes Android BLE Central, Advertising, and GATT Server hardware/OS support independently.
 */
class BleCapabilityChecker(
  context: Context,
  private val permissionChecker: BlePermissionChecker = BlePermissionChecker(context),
) {
  private val appContext = context.applicationContext

  fun evaluate(
    probeGattServer: Boolean = false,
    advertiseStartFailureCode: Int? = null,
  ): BleCapabilityStatus = BleCapabilityPolicy.evaluate(captureSnapshot(probeGattServer, advertiseStartFailureCode))

  @SuppressLint("MissingPermission")
  fun captureSnapshot(
    probeGattServer: Boolean = false,
    advertiseStartFailureCode: Int? = null,
  ): BleHardwareSnapshot {
    val hasBleFeature = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter = manager?.adapter
    val hasAdapter = adapter != null
    val isEnabled =
      try {
        adapter?.isEnabled == true
      } catch (_: SecurityException) {
        false
      }

    val hasScanner =
      if (hasBleFeature && isEnabled) {
        try {
          adapter?.bluetoothLeScanner != null
        } catch (_: SecurityException) {
          false
        }
      } else {
        false
      }

    val hasAdvertiser =
      if (hasBleFeature && isEnabled) {
        try {
          adapter?.bluetoothLeAdvertiser != null
        } catch (_: SecurityException) {
          false
        }
      } else {
        false
      }

    val multiAdvSupported =
      if (hasBleFeature && adapter != null) {
        try {
          adapter.isMultipleAdvertisementSupported
        } catch (_: SecurityException) {
          false
        }
      } else {
        false
      }

    val gattState =
      resolveGattServerState(
        hasBleFeature = hasBleFeature,
        hasAdapter = hasAdapter,
        isEnabled = isEnabled,
        manager = manager,
        probeGattServer = probeGattServer,
      )

    return BleHardwareSnapshot(
      hasBleFeature = hasBleFeature,
      hasBluetoothAdapter = hasAdapter,
      isBluetoothEnabled = isEnabled,
      hasLeScanner = hasScanner,
      hasLeAdvertiser = hasAdvertiser,
      isMultipleAdvertisementSupported = multiAdvSupported,
      gattServerSupportState = gattState,
      advertiseStartFailureCode = advertiseStartFailureCode,
    )
  }

  @SuppressLint("MissingPermission")
  private fun resolveGattServerState(
    hasBleFeature: Boolean,
    hasAdapter: Boolean,
    isEnabled: Boolean,
    manager: BluetoothManager?,
    probeGattServer: Boolean,
  ): GattServerSupportState {
    if (!hasBleFeature || !hasAdapter || manager == null) {
      return GattServerSupportState.UNSUPPORTED
    }
    if (!isEnabled) {
      return GattServerSupportState.DISABLED_BLUETOOTH_OFF
    }
    if (!probeGattServer) {
      return GattServerSupportState.UNPROBED
    }
    if (!permissionChecker.evaluate().canHostGattServer) {
      return GattServerSupportState.MISSING_PERMISSION
    }

    var probedServer: android.bluetooth.BluetoothGattServer? = null
    return try {
      probedServer =
        manager.openGattServer(
          appContext,
          object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(
              device: BluetoothDevice?,
              status: Int,
              newState: Int,
            ) = Unit
          },
        )
      if (probedServer != null) {
        GattServerSupportState.SUPPORTED
      } else {
        GattServerSupportState.UNSUPPORTED
      }
    } catch (_: SecurityException) {
      GattServerSupportState.MISSING_PERMISSION
    } catch (_: UnsupportedOperationException) {
      GattServerSupportState.UNSUPPORTED
    } finally {
      try {
        probedServer?.close()
      } catch (_: Exception) {
        // Ignore cleanup exceptions on unsupported OEM stacks.
      }
    }
  }
}
