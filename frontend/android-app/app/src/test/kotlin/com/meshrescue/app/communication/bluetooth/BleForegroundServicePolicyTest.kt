package com.meshrescue.app.communication.bluetooth

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleForegroundServicePolicyTest {

  private fun evalPermissions(
    sdkInt: Int,
    isBluetoothEnabled: Boolean = true,
    isLocationEnabled: Boolean = true,
    granted: Set<String>,
  ): BlePermissionStatus =
    BlePermissionPolicy.evaluate(
      sdkInt = sdkInt,
      isBluetoothEnabled = isBluetoothEnabled,
      isLocationEnabled = isLocationEnabled,
      isPermissionGranted = { it in granted },
    )

  @Test
  fun api24To30_evaluatesFgsAndLocationModeSeparationWithoutConnectedDevicePreApi29() {
    listOf(24, 28, 29, 30).forEach { sdk ->
      // Legacy FINE_LOCATION granted, Location Mode OFF -> scan blocked, advertise + FGS ready
      val locationOff =
        evalPermissions(
          sdkInt = sdk,
          isLocationEnabled = false,
          granted = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
        )
      val eligible =
        BleForegroundServicePolicy.evaluateLaunch(locationOff, isAppInForeground = false)
          as BleForegroundServiceEligibility.Eligible
      assertEquals(sdk >= 29, eligible.requiresConnectedDeviceType)
      assertEquals(BleFgsNotificationVisibility.VISIBLE, eligible.notificationVisibility)
      assertTrue(eligible.hasScanPermission)
      assertTrue(eligible.hasAdvertisePermission)
      assertTrue(eligible.hasAnyRadioPermission)
      assertFalse(eligible.canScan)
      assertTrue(eligible.canAdvertise)
      assertTrue(eligible.isRadioCurrentlyActiveReady)
    }
  }

  @Test
  fun api31To33_distinguishesFgsEligibilityFromActualBleRadioPermissionsAndPostNotifications() {
    // API 31–33 with ZERO BLE permissions granted -> OS FGS launch allowed, but hasAnyRadioPermission == false
    listOf(31, 32, 33).forEach { sdk ->
      val zeroBlePerms =
        evalPermissions(
          sdkInt = sdk,
          granted = emptySet(),
        )
      val zeroBleEligible =
        BleForegroundServicePolicy.evaluateLaunch(zeroBlePerms, isAppInForeground = true)
          as BleForegroundServiceEligibility.Eligible
      assertTrue(zeroBleEligible.requiresConnectedDeviceType)
      assertFalse(zeroBleEligible.hasScanPermission)
      assertFalse(zeroBleEligible.hasAdvertisePermission)
      assertFalse(zeroBleEligible.hasConnectPermission)
      assertFalse(zeroBleEligible.hasAnyRadioPermission)
      assertFalse(zeroBleEligible.isRadioCurrentlyActiveReady)

      // Background start blocked on API 31–33
      val bgResult = BleForegroundServicePolicy.evaluateLaunch(zeroBlePerms, isAppInForeground = false)
      assertTrue(bgResult is BleForegroundServiceEligibility.BackgroundStartRestricted)
    }

    // API 33: POST_NOTIFICATIONS denied suppresses notification drawer visibility only
    val api33NoNotif =
      evalPermissions(
        sdkInt = 33,
        granted = setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE),
      )
    val api33Result =
      BleForegroundServicePolicy.evaluateLaunch(api33NoNotif, isAppInForeground = true)
        as BleForegroundServiceEligibility.Eligible
    assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, api33Result.notificationVisibility)
    assertTrue(api33Result.hasAnyRadioPermission)
    assertTrue(api33Result.canScan)
    assertTrue(api33Result.canAdvertise)
  }

  @Test
  fun api34To36_enforcesConnectedDevicePermissionsPreservesCentralOnlyAndKeepsNotificationVisibilitySeparate() {
    listOf(34, 35, 36).forEach { sdk ->
      // Only POST_NOTIFICATIONS -> MissingFgsPermission (with VISIBLE notification status preserved)
      val onlyNotifications =
        evalPermissions(
          sdkInt = sdk,
          granted = setOf(Manifest.permission.POST_NOTIFICATIONS),
        )
      val launchDenied = BleForegroundServicePolicy.evaluateLaunch(onlyNotifications, isAppInForeground = true)
      assertTrue(launchDenied is BleForegroundServiceEligibility.MissingFgsPermission)
      assertEquals(BleFgsNotificationVisibility.VISIBLE, launchDenied.notificationVisibility)
      assertTrue(BleForegroundServicePolicy.evaluatePromotion(onlyNotifications) is BleForegroundServiceEligibility.MissingFgsPermission)

      // Background launch rejected with SUPPRESSED visibility preserved when POST_NOTIFICATIONS denied
      val scanOnlyNoNotif = evalPermissions(sdkInt = sdk, granted = setOf(Manifest.permission.BLUETOOTH_SCAN))
      val bgDenied = BleForegroundServicePolicy.evaluateLaunch(scanOnlyNoNotif, isAppInForeground = false)
      assertTrue(bgDenied is BleForegroundServiceEligibility.BackgroundStartRestricted)
      assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, bgDenied.notificationVisibility)

      // Central-only: BLUETOOTH_SCAN granted, BLUETOOTH_ADVERTISE denied -> Eligible with Central active
      val centralOnly =
        BleForegroundServicePolicy.evaluateLaunch(scanOnlyNoNotif, isAppInForeground = true)
          as BleForegroundServiceEligibility.Eligible
      assertTrue(centralOnly.hasScanPermission)
      assertFalse(centralOnly.hasAdvertisePermission)
      assertTrue(centralOnly.hasAnyRadioPermission)
      assertTrue(centralOnly.canScan)
      assertFalse(centralOnly.canAdvertise)
      assertTrue(centralOnly.isRadioCurrentlyActiveReady)
      assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, centralOnly.notificationVisibility)

      // Single CONNECT permission also satisfies API 34+ promotion
      val connectOnly = evalPermissions(sdkInt = sdk, granted = setOf(Manifest.permission.BLUETOOTH_CONNECT))
      val promoOk = BleForegroundServicePolicy.evaluatePromotion(connectOnly) as BleForegroundServiceEligibility.Eligible
      assertTrue(promoOk.hasConnectPermission)
      assertTrue(promoOk.hasAnyRadioPermission)
    }
  }

  @Test
  fun bluetoothOffSeparatesGrantedPermissionsFromRadioActiveAndFailureClassificationIsAccurate() {
    val btOffAllPerms =
      evalPermissions(
        sdkInt = 35,
        isBluetoothEnabled = false,
        granted =
          setOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
          ),
      )
    val eligible =
      BleForegroundServicePolicy.evaluateLaunch(btOffAllPerms, isAppInForeground = true)
        as BleForegroundServiceEligibility.Eligible
    assertFalse(eligible.isBluetoothEnabled)
    assertTrue(eligible.hasScanPermission)
    assertTrue(eligible.hasAdvertisePermission)
    assertTrue(eligible.hasConnectPermission)
    assertTrue(eligible.hasAnyRadioPermission)
    assertFalse(eligible.canScan)
    assertFalse(eligible.canAdvertise)
    assertFalse(eligible.isRadioCurrentlyActiveReady)
    assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, eligible.notificationVisibility)

    // SecurityException -> BlockedMissingPermission with exact notificationVisibility
    val secOutcome = BleForegroundServicePolicy.classifyLaunchFailure(btOffAllPerms, SecurityException("Missing"))
    assertTrue(secOutcome is BleForegroundServiceLaunchOutcome.BlockedMissingPermission)
    assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, secOutcome.notificationVisibility)

    // ForegroundServiceStartNotAllowedException (deterministic injected matcher on API 31+) -> BlockedBackgroundRestricted
    val bgException = RuntimeException("Start not allowed from background")
    val api31BgOutcome =
      BleForegroundServicePolicy.classifyLaunchFailure(
        permissionStatus = btOffAllPerms,
        throwable = bgException,
        api31StartNotAllowedMatcher = { it === bgException },
      )
    assertTrue(api31BgOutcome is BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted)

    // Unknown / type promotion failure (e.g. InvalidForegroundServiceTypeException / RuntimeException) -> FailedPromotion
    val unknownOutcome = BleForegroundServicePolicy.classifyLaunchFailure(btOffAllPerms, IllegalArgumentException("Bad type"))
    assertTrue(unknownOutcome is BleForegroundServiceLaunchOutcome.FailedPromotion)
    assertEquals(BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED, unknownOutcome.notificationVisibility)

    // API < 31 never triggers API 31+ background matcher even if an exception matches predicate
    val api29Perms = evalPermissions(sdkInt = 29, granted = setOf(Manifest.permission.ACCESS_FINE_LOCATION))
    var matcherCalledOnApi29 = false
    val api29Outcome =
      BleForegroundServicePolicy.classifyLaunchFailure(
        permissionStatus = api29Perms,
        throwable = IllegalStateException("Promotion failed"),
        api31StartNotAllowedMatcher = {
          matcherCalledOnApi29 = true
          true
        },
      )
    assertFalse("API 29 must never evaluate API 31+ background-start matcher", matcherCalledOnApi29)
    assertTrue(api29Outcome is BleForegroundServiceLaunchOutcome.FailedPromotion)
    assertEquals(BleFgsNotificationVisibility.VISIBLE, api29Outcome.notificationVisibility)
  }
}
