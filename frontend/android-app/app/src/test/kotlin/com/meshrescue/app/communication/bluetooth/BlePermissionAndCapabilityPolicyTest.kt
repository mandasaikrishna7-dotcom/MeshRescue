package com.meshrescue.app.communication.bluetooth

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePermissionAndCapabilityPolicyTest {

  @Test
  fun permissionPolicy_api24To30_requiresFineLocationAndLocationModeForScan() {
    listOf(24, 29, 30).forEach { sdk ->
      assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), BlePermissionPolicy.requiredScanPermissions(sdk))
      assertTrue(BlePermissionPolicy.requiredAdvertisePermissions(sdk).isEmpty())
      assertTrue(BlePermissionPolicy.requiredConnectPermissions(sdk).isEmpty())
      assertTrue(BlePermissionPolicy.requiresLocationModeForScan(sdk))

      val locationOff =
        BlePermissionPolicy.evaluate(
          sdkInt = sdk,
          isBluetoothEnabled = true,
          isLocationEnabled = false,
          isPermissionGranted = { it == Manifest.permission.ACCESS_FINE_LOCATION },
        )
      assertFalse(locationOff.canScan)
      assertTrue(locationOff.canAdvertise)
      assertTrue(locationOff.canConnectGatt)
      assertFalse(locationOff.isReadyForCentralOnlyMesh)

      val locationOn =
        BlePermissionPolicy.evaluate(
          sdkInt = sdk,
          isBluetoothEnabled = true,
          isLocationEnabled = true,
          isPermissionGranted = { it == Manifest.permission.ACCESS_FINE_LOCATION },
        )
      assertTrue(locationOn.canScan)
      assertTrue(locationOn.canShowNotifications)
      assertTrue(locationOn.canStartConnectedDeviceFgs)
      assertTrue(locationOn.isReadyForDualRoleMesh)
    }
  }

  @Test
  fun permissionPolicy_api31To32_usesNearbyBluetoothWithoutLocationMode() {
    listOf(31, 32).forEach { sdk ->
      assertEquals(listOf(Manifest.permission.BLUETOOTH_SCAN), BlePermissionPolicy.requiredScanPermissions(sdk))
      assertEquals(listOf(Manifest.permission.BLUETOOTH_ADVERTISE), BlePermissionPolicy.requiredAdvertisePermissions(sdk))
      assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), BlePermissionPolicy.requiredConnectPermissions(sdk))
      assertFalse(BlePermissionPolicy.requiresLocationModeForScan(sdk))

      val granted =
        setOf(
          Manifest.permission.BLUETOOTH_SCAN,
          Manifest.permission.BLUETOOTH_CONNECT,
        )
      val status =
        BlePermissionPolicy.evaluate(
          sdkInt = sdk,
          isBluetoothEnabled = true,
          isLocationEnabled = false,
          isPermissionGranted = { it in granted },
        )
      assertTrue(status.canScan)
      assertTrue(status.canConnectGatt)
      assertFalse(status.canAdvertise)
      assertTrue(status.canStartConnectedDeviceFgs)
      assertTrue(status.isReadyForCentralOnlyMesh)
      assertFalse(status.isReadyForDualRoleMesh)
    }
  }

  @Test
  fun permissionPolicy_api33_treatsPostNotificationsAsVisibilityOnly() {
    val bleOnly =
      setOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
      )
    val status =
      BlePermissionPolicy.evaluate(
        sdkInt = 33,
        isBluetoothEnabled = true,
        isLocationEnabled = false,
        isPermissionGranted = { it in bleOnly },
      )
    assertFalse(status.canShowNotifications)
    assertTrue(status.canStartConnectedDeviceFgs)
    assertTrue(status.isReadyForDualRoleMesh)
  }

  @Test
  fun permissionPolicy_api34To36_requiresAnySingleConnectedDevicePrerequisiteForFgs() {
    listOf(34, 35, 36).forEach { sdk ->
      val onlyNotifications =
        BlePermissionPolicy.evaluate(
          sdkInt = sdk,
          isBluetoothEnabled = true,
          isLocationEnabled = false,
          isPermissionGranted = { it == Manifest.permission.POST_NOTIFICATIONS },
        )
      assertTrue(onlyNotifications.canShowNotifications)
      assertFalse(onlyNotifications.canStartConnectedDeviceFgs)

      listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
      ).forEach { singlePermission ->
        val singleStatus =
          BlePermissionPolicy.evaluate(
            sdkInt = sdk,
            isBluetoothEnabled = true,
            isLocationEnabled = false,
            isPermissionGranted = { it == singlePermission },
          )
        assertTrue("Expected FGS allowed on API $sdk with $singlePermission", singleStatus.canStartConnectedDeviceFgs)
        assertFalse(singleStatus.canShowNotifications)
      }
    }
  }

  @Test
  fun permissionPolicy_bluetoothDisabled_blocksScanAdvertiseAndConnect() {
    val status =
      BlePermissionPolicy.evaluate(
        sdkInt = 35,
        isBluetoothEnabled = false,
        isLocationEnabled = true,
        isPermissionGranted = { true },
      )
    assertFalse(status.canScan)
    assertFalse(status.canAdvertise)
    assertFalse(status.canConnectGatt)
    assertFalse(status.canHostGattServer)
    assertTrue(status.canStartConnectedDeviceFgs)
    assertFalse(status.isReadyForCentralOnlyMesh)
  }

  @Test
  fun capabilityPolicy_evaluatesCentralAdvertiserAndGattServerIndependently() {
    val full =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = true,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = true,
          hasLeScanner = true,
          hasLeAdvertiser = true,
          isMultipleAdvertisementSupported = true,
          gattServerSupportState = GattServerSupportState.SUPPORTED,
        ),
      )
    assertTrue(full.centralSupported)
    assertTrue(full.advertisingSupported)
    assertTrue(full.gattServerSupported)
    assertEquals(BleOperatingMode.DUAL_ROLE, full.operatingMode)

    // isMultipleAdvertisementSupported=false does not falsely block advertising when advertiser exists.
    val singleInstanceAdvOnly =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = true,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = true,
          hasLeScanner = true,
          hasLeAdvertiser = true,
          isMultipleAdvertisementSupported = false,
          gattServerSupportState = GattServerSupportState.UNSUPPORTED,
        ),
      )
    assertTrue(singleInstanceAdvOnly.centralSupported)
    assertTrue(singleInstanceAdvOnly.advertisingSupported)
    assertFalse(singleInstanceAdvOnly.multipleAdvertisementSupported)
    assertFalse(singleInstanceAdvOnly.gattServerSupported)
    assertEquals(BleOperatingMode.CENTRAL_AND_ADVERTISER_ONLY, singleInstanceAdvOnly.operatingMode)

    // Runtime advertise failure + unsupported GATT server still preserves Central-only mode.
    val centralFallback =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = true,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = true,
          hasLeScanner = true,
          hasLeAdvertiser = true,
          isMultipleAdvertisementSupported = true,
          gattServerSupportState = GattServerSupportState.UNSUPPORTED,
          advertiseStartFailureCode = 4,
        ),
      )
    assertTrue(centralFallback.centralSupported)
    assertFalse(centralFallback.advertisingSupported)
    assertFalse(centralFallback.gattServerSupported)
    assertTrue(centralFallback.canOperateCentralOnly)
    assertEquals(BleOperatingMode.CENTRAL_ONLY, centralFallback.operatingMode)
  }

  @Test
  fun capabilityPolicy_missingFeatureOrBluetoothOff_reportsUnavailable() {
    val noBle =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = false,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = true,
          hasLeScanner = false,
          hasLeAdvertiser = false,
          isMultipleAdvertisementSupported = false,
          gattServerSupportState = GattServerSupportState.UNSUPPORTED,
        ),
      )
    assertFalse(noBle.canOperateCentralOnly)
    assertEquals(BleOperatingMode.UNAVAILABLE, noBle.operatingMode)

    val btOff =
      BleCapabilityPolicy.evaluate(
        BleHardwareSnapshot(
          hasBleFeature = true,
          hasBluetoothAdapter = true,
          isBluetoothEnabled = false,
          hasLeScanner = false,
          hasLeAdvertiser = false,
          isMultipleAdvertisementSupported = false,
          gattServerSupportState = GattServerSupportState.DISABLED_BLUETOOTH_OFF,
        ),
      )
    assertFalse(btOff.centralSupported)
    assertFalse(btOff.advertisingSupported)
    assertFalse(btOff.gattServerSupported)
    assertEquals(BleOperatingMode.UNAVAILABLE, btOff.operatingMode)
  }
}
