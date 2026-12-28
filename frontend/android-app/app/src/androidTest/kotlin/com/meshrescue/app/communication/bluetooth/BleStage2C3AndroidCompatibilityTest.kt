package com.meshrescue.app.communication.bluetooth

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.meshrescue.app.MeshRescueApplication
import com.meshrescue.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleStage2C3AndroidCompatibilityTest {

  @Test
  fun manifest_declaresMeshForegroundServiceWithConnectedDeviceTypeAndNonExported() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val packageManager = context.packageManager

    @Suppress("DEPRECATION")
    val packageInfo =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageInfo(
          context.packageName,
          PackageManager.PackageInfoFlags.of(PackageManager.GET_SERVICES.toLong()),
        )
      } else {
        packageManager.getPackageInfo(context.packageName, PackageManager.GET_SERVICES)
      }

    val serviceInfo =
      packageInfo.services?.firstOrNull {
        it.name == MeshForegroundService::class.java.name
      }
    assertNotNull("MeshForegroundService must be declared in AndroidManifest", serviceInfo)
    assertFalse("MeshForegroundService must not be exported", serviceInfo!!.exported)
    assertTrue("MeshForegroundService must be enabled", serviceInfo.enabled)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      assertTrue(
        "MeshForegroundService must declare connectedDevice foregroundServiceType",
        (serviceInfo.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) != 0,
      )
    }
  }

  @Test
  fun notificationBuilderAndChannel_workAcrossModesWithoutCrash() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    MeshForegroundService.ensureNotificationChannel(context)

    val sosNotification =
      MeshForegroundService.buildNotification(
        context = context,
        desiredMode = BleRuntimeDesiredMode.SOS_URGENT_BURST,
        isBluetoothEnabled = true,
        isBatterySaverEngaged = false,
        peerCount = 3,
      )
    assertNotNull(sosNotification.contentIntent)
    assertTrue(NotificationCompat.getOngoing(sosNotification))
    assertEquals(1, sosNotification.actions.size)
    val stopAction = sosNotification.actions[0]
    assertEquals(context.getString(R.string.ble_fgs_action_stop), stopAction.title.toString())
    assertNotNull(stopAction.actionIntent)
    assertEquals(context.packageName, stopAction.actionIntent.creatorPackage)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      assertTrue(stopAction.actionIntent.isImmutable)
    }

    val stopIntent = MeshForegroundService.createStopIntent(context)
    assertEquals(MeshForegroundService.ACTION_STOP_MESH, stopIntent.action)
    assertEquals(MeshForegroundService::class.java.name, stopIntent.component?.className)

    val startIntent =
      MeshForegroundService.createStartIntent(
        context = context,
        mode = BleRuntimeDesiredMode.SOS_URGENT_BURST,
        launchToken = 42L,
      )
    assertEquals(MeshForegroundService.ACTION_START_MESH, startIntent.action)
    assertEquals(BleRuntimeDesiredMode.SOS_URGENT_BURST.name, startIntent.getStringExtra(MeshForegroundService.EXTRA_DESIRED_MODE))
    assertEquals(42L, startIntent.getLongExtra(MeshForegroundService.EXTRA_LAUNCH_TOKEN, -1L))

    val pausedNotification =
      MeshForegroundService.buildNotification(
        context = context,
        desiredMode = BleRuntimeDesiredMode.ACTIVE_RELAY,
        isBluetoothEnabled = false,
        isBatterySaverEngaged = true,
        peerCount = 0,
      )
    assertNotNull(pausedNotification.contentIntent)
  }

  @Test
  fun batteryIntentExtractors_parseValidAndMalformedBatteryExtrasSafely() {
    val chargingIntent =
      Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        putExtra(BatteryManager.EXTRA_LEVEL, 3)
        putExtra(BatteryManager.EXTRA_SCALE, 20)
        putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
      }
    assertEquals(15, AndroidBleBatteryStateProvider.extractPercentFromIntent(chargingIntent))
    assertTrue(AndroidBleBatteryStateProvider.extractChargingFromIntent(chargingIntent))

    val fullDischargingInvalid =
      Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        putExtra(BatteryManager.EXTRA_LEVEL, -1)
        putExtra(BatteryManager.EXTRA_SCALE, 0)
        putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
      }
    assertNull(AndroidBleBatteryStateProvider.extractPercentFromIntent(fullDischargingInvalid))
    assertFalse(AndroidBleBatteryStateProvider.extractChargingFromIntent(fullDischargingInvalid))
  }

  @Test
  fun appContainer_lazilyProvidesControllersWithoutAutoStartingAndHandlesStartSafely() {
    val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as MeshRescueApplication
    val runtime = app.appContainer.bleRuntimeController
    val serviceController = app.appContainer.bleServiceController

    // App startup must NOT auto-start BLE scanning, advertising, or FGS
    assertFalse(runtime.state.value.isRuntimeStarted)
    assertFalse(runtime.state.value.isServiceActive)
    assertEquals(BleRuntimeDesiredMode.STOPPED, runtime.state.value.desiredMode)

    val outcome = serviceController.startFromUserAction(BleRuntimeDesiredMode.PASSIVE_MONITOR)
    if (outcome is BleForegroundServiceLaunchOutcome.ReadyOrStarted) {
      serviceController.stopFromUserAction()
    }
    assertFalse(runtime.state.value.isServiceActive)
  }
}
