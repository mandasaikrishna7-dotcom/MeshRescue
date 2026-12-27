package com.meshrescue.app.communication.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/**
 * Snapshot of MeshRescue BLE permissions and OS preconditions across Android API 24–36.
 */
data class BlePermissionStatus(
  val sdkInt: Int,
  val isBluetoothEnabled: Boolean,
  val requiresLocationModeForScan: Boolean,
  val isLocationEnabled: Boolean,
  val requiredScanPermissions: List<String>,
  val requiredAdvertisePermissions: List<String>,
  val requiredConnectPermissions: List<String>,
  val requiredAllBlePermissions: List<String>,
  val missingScanPermissions: List<String>,
  val missingAdvertisePermissions: List<String>,
  val missingConnectPermissions: List<String>,
  val canShowNotifications: Boolean,
  val canScan: Boolean,
  val canAdvertise: Boolean,
  val canConnectGatt: Boolean,
  val canHostGattServer: Boolean,
  val canStartConnectedDeviceFgs: Boolean,
  val isReadyForCentralOnlyMesh: Boolean,
  val isReadyForDualRoleMesh: Boolean,
)

/**
 * Pure API-level permission compatibility policy matching `docs/architecture/ble-communication.md`.
 */
object BlePermissionPolicy {
  private val CONNECTED_DEVICE_FGS_PREREQUISITES =
    listOf(
      Manifest.permission.BLUETOOTH_SCAN,
      Manifest.permission.BLUETOOTH_ADVERTISE,
      Manifest.permission.BLUETOOTH_CONNECT,
    )

  fun requiredScanPermissions(sdkInt: Int): List<String> =
    if (sdkInt >= Build.VERSION_CODES.S) {
      listOf(Manifest.permission.BLUETOOTH_SCAN)
    } else {
      listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

  fun requiredAdvertisePermissions(sdkInt: Int): List<String> =
    if (sdkInt >= Build.VERSION_CODES.S) {
      listOf(Manifest.permission.BLUETOOTH_ADVERTISE)
    } else {
      emptyList()
    }

  fun requiredConnectPermissions(sdkInt: Int): List<String> =
    if (sdkInt >= Build.VERSION_CODES.S) {
      listOf(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
      emptyList()
    }

  fun requiredAllBlePermissions(sdkInt: Int): List<String> =
    (requiredScanPermissions(sdkInt) +
      requiredAdvertisePermissions(sdkInt) +
      requiredConnectPermissions(sdkInt)).distinct()

  /**
   * API 24–30 BLE scanning relies on `ACCESS_FINE_LOCATION` and OS Location Mode.
   * API 31+ declares `neverForLocation` on `BLUETOOTH_SCAN`, removing the Location Mode requirement.
   */
  fun requiresLocationModeForScan(sdkInt: Int): Boolean =
    sdkInt < Build.VERSION_CODES.S

  fun evaluate(
    sdkInt: Int,
    isBluetoothEnabled: Boolean,
    isLocationEnabled: Boolean,
    isPermissionGranted: (String) -> Boolean,
  ): BlePermissionStatus {
    val reqScan = requiredScanPermissions(sdkInt)
    val reqAdvertise = requiredAdvertisePermissions(sdkInt)
    val reqConnect = requiredConnectPermissions(sdkInt)
    val reqAll = (reqScan + reqAdvertise + reqConnect).distinct()

    val missingScan = reqScan.filterNot(isPermissionGranted)
    val missingAdvertise = reqAdvertise.filterNot(isPermissionGranted)
    val missingConnect = reqConnect.filterNot(isPermissionGranted)

    val needsLocationMode = requiresLocationModeForScan(sdkInt)
    val notificationsVisible =
      sdkInt < Build.VERSION_CODES.TIRAMISU ||
        isPermissionGranted(Manifest.permission.POST_NOTIFICATIONS)

    // Android 14+ (API 34+) requires at least one qualifying connectedDevice permission
    // to call startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE).
    // POST_NOTIFICATIONS is NOT a prerequisite for starting an FGS.
    val canStartFgs =
      if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        CONNECTED_DEVICE_FGS_PREREQUISITES.any(isPermissionGranted)
      } else {
        true
      }

    val canScan =
      isBluetoothEnabled &&
        missingScan.isEmpty() &&
        (!needsLocationMode || isLocationEnabled)
    val canAdvertise =
      isBluetoothEnabled &&
        missingAdvertise.isEmpty()
    val canConnect =
      isBluetoothEnabled &&
        missingConnect.isEmpty()

    return BlePermissionStatus(
      sdkInt = sdkInt,
      isBluetoothEnabled = isBluetoothEnabled,
      requiresLocationModeForScan = needsLocationMode,
      isLocationEnabled = isLocationEnabled,
      requiredScanPermissions = reqScan,
      requiredAdvertisePermissions = reqAdvertise,
      requiredConnectPermissions = reqConnect,
      requiredAllBlePermissions = reqAll,
      missingScanPermissions = missingScan,
      missingAdvertisePermissions = missingAdvertise,
      missingConnectPermissions = missingConnect,
      canShowNotifications = notificationsVisible,
      canScan = canScan,
      canAdvertise = canAdvertise,
      canConnectGatt = canConnect,
      canHostGattServer = canConnect,
      canStartConnectedDeviceFgs = canStartFgs,
      isReadyForCentralOnlyMesh = canScan && canConnect && canStartFgs,
      isReadyForDualRoleMesh = canScan && canAdvertise && canConnect && canStartFgs,
    )
  }
}

/**
 * Runtime permission, Bluetooth enabled state, and Location Mode checker for Android API 24–36.
 */
class BlePermissionChecker(
  context: Context,
  private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
) {
  private val appContext = context.applicationContext

  fun evaluate(): BlePermissionStatus {
    val sdkInt = sdkIntProvider()
    val bluetoothEnabled = isBluetoothAdapterEnabled()
    val locationEnabled = isSystemLocationEnabled()
    return BlePermissionPolicy.evaluate(
      sdkInt = sdkInt,
      isBluetoothEnabled = bluetoothEnabled,
      isLocationEnabled = locationEnabled,
      isPermissionGranted = { permission ->
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
      },
    )
  }

  @SuppressLint("MissingPermission")
  private fun isBluetoothAdapterEnabled(): Boolean =
    try {
      val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
      manager?.adapter?.isEnabled == true
    } catch (_: SecurityException) {
      false
    }

  private fun isSystemLocationEnabled(): Boolean =
    try {
      val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
      locationManager != null && LocationManagerCompat.isLocationEnabled(locationManager)
    } catch (_: Exception) {
      false
    }
}
