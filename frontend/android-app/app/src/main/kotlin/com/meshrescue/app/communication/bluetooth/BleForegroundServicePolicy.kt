package com.meshrescue.app.communication.bluetooth

import android.app.ForegroundServiceStartNotAllowedException
import android.os.Build
import androidx.annotation.RequiresApi

enum class BleFgsNotificationVisibility {
  VISIBLE,
  SUPPRESSED_POST_NOTIFICATIONS_DENIED,
}

sealed interface BleForegroundServiceEligibility {
  val notificationVisibility: BleFgsNotificationVisibility

  /**
   * Indicates OS foreground-service launch/promotion eligibility.
   *
   * Permission readiness ([hasScanPermission], [hasAdvertisePermission], [hasConnectPermission],
   * [hasAnyRadioPermission]) is intentionally tracked independently from current adapter/location
   * readiness ([isBluetoothEnabled], [canScan], [canAdvertise], [isRadioCurrentlyActiveReady]).
   */
  data class Eligible(
    override val notificationVisibility: BleFgsNotificationVisibility,
    val requiresConnectedDeviceType: Boolean,
    val isBluetoothEnabled: Boolean,
    val hasScanPermission: Boolean,
    val hasAdvertisePermission: Boolean,
    val hasConnectPermission: Boolean,
    val hasAnyRadioPermission: Boolean,
    val canScan: Boolean,
    val canAdvertise: Boolean,
    val isRadioCurrentlyActiveReady: Boolean,
  ) : BleForegroundServiceEligibility

  data class MissingFgsPermission(
    override val notificationVisibility: BleFgsNotificationVisibility,
    val reason: String,
  ) : BleForegroundServiceEligibility

  data class BackgroundStartRestricted(
    override val notificationVisibility: BleFgsNotificationVisibility,
    val reason: String,
  ) : BleForegroundServiceEligibility
}

sealed interface BleForegroundServiceLaunchOutcome {
  val notificationVisibility: BleFgsNotificationVisibility

  data class ReadyOrStarted(
    val eligibility: BleForegroundServiceEligibility.Eligible,
  ) : BleForegroundServiceLaunchOutcome {
    override val notificationVisibility: BleFgsNotificationVisibility
      get() = eligibility.notificationVisibility
  }

  data class BlockedMissingPermission(
    val reason: String,
    override val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleForegroundServiceLaunchOutcome

  data class BlockedBackgroundRestricted(
    val reason: String,
    override val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleForegroundServiceLaunchOutcome

  data class FailedPromotion(
    val reason: String,
    override val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleForegroundServiceLaunchOutcome
}

/**
 * Pure Kotlin API 24–36 eligibility policy for `connectedDevice` foreground services matching
 * `docs/architecture/ble-communication.md` §3 & §14 and [BlePermissionStatus].
 *
 * Key Android platform invariants enforced here:
 * - On Android 13+ (API 33+), `POST_NOTIFICATIONS` denial suppresses user-visible notification
 *   drawer display ([BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED]), but
 *   NEVER blocks `startForegroundService()` or `startForeground()`.
 * - On Android 12+ (API 31+), launching a foreground service from background without an OS
 *   exemption is rejected ([BleForegroundServiceEligibility.BackgroundStartRestricted]).
 * - On Android 14+ (API 34+, targetSdk 36), promoting a `connectedDevice` FGS requires at least
 *   one granted runtime prerequisite permission (`BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, or
 *   `BLUETOOTH_CONNECT`), checked via [BlePermissionStatus.canStartConnectedDeviceFgs].
 * - On API 31–33, OS FGS eligibility does not enforce `connectedDevice` runtime checks in
 *   `startForeground()`, so [BleForegroundServiceEligibility.Eligible.hasAnyRadioPermission]
 *   explicitly distinguishes FGS eligibility from granted BLE radio permissions.
 */
object BleForegroundServicePolicy {
  fun notificationVisibility(permissionStatus: BlePermissionStatus): BleFgsNotificationVisibility =
    if (permissionStatus.canShowNotifications) {
      BleFgsNotificationVisibility.VISIBLE
    } else {
      BleFgsNotificationVisibility.SUPPRESSED_POST_NOTIFICATIONS_DENIED
    }

  /**
   * Evaluates whether a caller may invoke `startForegroundService()` for `MeshForegroundService`.
   */
  fun evaluateLaunch(
    permissionStatus: BlePermissionStatus,
    isAppInForeground: Boolean,
  ): BleForegroundServiceEligibility {
    val visibility = notificationVisibility(permissionStatus)

    if (!permissionStatus.canStartConnectedDeviceFgs) {
      return BleForegroundServiceEligibility.MissingFgsPermission(
        notificationVisibility = visibility,
        reason =
          "API ${permissionStatus.sdkInt} connectedDevice foreground service requires at least one of BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, or BLUETOOTH_CONNECT",
      )
    }

    if (!isAppInForeground && permissionStatus.sdkInt >= Build.VERSION_CODES.S) {
      return BleForegroundServiceEligibility.BackgroundStartRestricted(
        notificationVisibility = visibility,
        reason = "API ${permissionStatus.sdkInt} prohibits starting MeshForegroundService from background",
      )
    }

    return buildEligible(permissionStatus, visibility)
  }

  /**
   * Evaluates inside `Service.onStartCommand()` whether the service may safely promote via
   * `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)`.
   */
  fun evaluatePromotion(permissionStatus: BlePermissionStatus): BleForegroundServiceEligibility {
    val visibility = notificationVisibility(permissionStatus)
    if (!permissionStatus.canStartConnectedDeviceFgs) {
      return BleForegroundServiceEligibility.MissingFgsPermission(
        notificationVisibility = visibility,
        reason =
          "API ${permissionStatus.sdkInt} connectedDevice foreground promotion missing qualifying runtime Bluetooth permission",
      )
    }
    return buildEligible(permissionStatus, visibility)
  }

  /**
   * Translates platform exceptions raised by `startForegroundService()` or `startForeground()`
   * into typed [BleForegroundServiceLaunchOutcome] without rethrowing.
   */
  fun classifyLaunchFailure(
    permissionStatus: BlePermissionStatus,
    throwable: Throwable,
  ): BleForegroundServiceLaunchOutcome =
    classifyLaunchFailure(
      permissionStatus = permissionStatus,
      throwable = throwable,
      api31StartNotAllowedMatcher = { err ->
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
          Api31ExceptionClassifier.isForegroundServiceStartNotAllowed(err)
      },
    )

  internal fun classifyLaunchFailure(
    permissionStatus: BlePermissionStatus,
    throwable: Throwable,
    api31StartNotAllowedMatcher: (Throwable) -> Boolean,
  ): BleForegroundServiceLaunchOutcome {
    val visibility = notificationVisibility(permissionStatus)
    return when {
      permissionStatus.sdkInt >= Build.VERSION_CODES.S && api31StartNotAllowedMatcher(throwable) ->
        BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted(
          reason = throwable.message ?: "ForegroundServiceStartNotAllowedException on API ${permissionStatus.sdkInt}",
          notificationVisibility = visibility,
        )

      throwable is SecurityException ->
        BleForegroundServiceLaunchOutcome.BlockedMissingPermission(
          reason = throwable.message ?: "SecurityException starting connectedDevice foreground service",
          notificationVisibility = visibility,
        )

      permissionStatus.sdkInt >= Build.VERSION_CODES.S && throwable is IllegalStateException ->
        BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted(
          reason = throwable.message ?: "IllegalStateException starting foreground service from background",
          notificationVisibility = visibility,
        )

      else ->
        BleForegroundServiceLaunchOutcome.FailedPromotion(
          reason = throwable.message ?: "Foreground service promotion failed: ${throwable::class.java.simpleName}",
          notificationVisibility = visibility,
        )
    }
  }

  private fun buildEligible(
    permissionStatus: BlePermissionStatus,
    visibility: BleFgsNotificationVisibility,
  ): BleForegroundServiceEligibility.Eligible {
    val hasScanPerm = permissionStatus.missingScanPermissions.isEmpty()
    val hasAdvertisePerm = permissionStatus.missingAdvertisePermissions.isEmpty()
    val hasConnectPerm = permissionStatus.missingConnectPermissions.isEmpty()
    val hasAnyRadioPerm = hasScanPerm || hasAdvertisePerm || hasConnectPerm
    val activeReady =
      permissionStatus.canScan || permissionStatus.canAdvertise || permissionStatus.canConnectGatt

    return BleForegroundServiceEligibility.Eligible(
      notificationVisibility = visibility,
      requiresConnectedDeviceType = permissionStatus.sdkInt >= Build.VERSION_CODES.Q,
      isBluetoothEnabled = permissionStatus.isBluetoothEnabled,
      hasScanPermission = hasScanPerm,
      hasAdvertisePermission = hasAdvertisePerm,
      hasConnectPermission = hasConnectPerm,
      hasAnyRadioPermission = hasAnyRadioPerm,
      canScan = permissionStatus.canScan,
      canAdvertise = permissionStatus.canAdvertise,
      isRadioCurrentlyActiveReady = activeReady,
    )
  }

  @RequiresApi(Build.VERSION_CODES.S)
  private object Api31ExceptionClassifier {
    fun isForegroundServiceStartNotAllowed(throwable: Throwable): Boolean =
      throwable is ForegroundServiceStartNotAllowedException
  }
}
