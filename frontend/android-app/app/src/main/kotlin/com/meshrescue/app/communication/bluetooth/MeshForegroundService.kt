package com.meshrescue.app.communication.bluetooth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.meshrescue.app.MainActivity
import com.meshrescue.app.MeshRescueApplication
import com.meshrescue.app.R
import com.meshrescue.app.communication.wifi.WifiDirectStopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Connected-device foreground service hosting user-triggered MeshRescue offline BLE radio
 * coordination (`START_NOT_STICKY`).
 *
 * Does not auto-restart after process kill, cleans up idempotently on explicit Stop or
 * unexpected OS destruction, and falls back safely if foreground promotion fails or permissions
 * are revoked mid-session.
 */
class MeshForegroundService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var stateObservationJob: Job? = null

  override fun onCreate() {
    super.onCreate()
    ensureNotificationChannel(this)
  }

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    val container = (applicationContext as? MeshRescueApplication)?.appContainer
    if (container == null) {
      cleanupUncontainerizedStop()
      return START_NOT_STICKY
    }

    if (intent == null) {
      val sys = container.bleSystemStateObserver.refresh()
      cleanupWithoutStartingRuntime(
        serviceController = container.bleServiceController,
        systemState = sys,
        unexpected = true,
      )
      return START_NOT_STICKY
    }

    when (intent.action) {
      ACTION_STOP_MESH -> {
        container.bleServiceController.onExplicitStopCompleted()
        runCatching { container.wifiDirectManager.stop(WifiDirectStopReason.USER_STOP) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
      }

      ACTION_START_MESH -> {
        val sys = container.bleSystemStateObserver.refresh()
        val launchToken = intent.getLongExtra(EXTRA_LAUNCH_TOKEN, NO_LAUNCH_TOKEN)
        val requestedMode = parseDesiredMode(intent)
        if (requestedMode == null || requestedMode == BleRuntimeDesiredMode.STOPPED) {
          cleanupWithoutStartingRuntime(
            serviceController = container.bleServiceController,
            systemState = sys,
            unexpected = true,
            launchToken = launchToken.takeIf { it > 0L },
          )
          return START_NOT_STICKY
        }

        if (!container.bleServiceController.isLaunchTokenActive(launchToken)) {
          stopPromptlyForCancelledOrInvalidStart(
            systemState = sys,
            peerCount = container.peerDiscoveryManager.peers.value.size,
          )
          return START_NOT_STICKY
        }

        val promotionEligibility = BleForegroundServicePolicy.evaluatePromotion(sys.permissionStatus)
        if (promotionEligibility !is BleForegroundServiceEligibility.Eligible) {
          val reason =
            (promotionEligibility as? BleForegroundServiceEligibility.MissingFgsPermission)?.reason
              ?: "Missing connectedDevice runtime prerequisite permission"
          container.bleServiceController.onPromotionFailed(
            outcome =
              BleForegroundServiceLaunchOutcome.BlockedMissingPermission(
                reason = reason,
                notificationVisibility = promotionEligibility.notificationVisibility,
              ),
            launchToken = launchToken,
          )
          ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
          stopSelf()
          return START_NOT_STICKY
        }

        val initialNotification =
          buildNotification(
            context = this,
            desiredMode = requestedMode,
            isBluetoothEnabled = sys.isBluetoothEnabled,
            isBatterySaverEngaged = false,
            peerCount = container.peerDiscoveryManager.peers.value.size,
          )

        val foregroundServiceType = connectedDeviceForegroundServiceType()

        try {
          ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotification, foregroundServiceType)
        } catch (t: Throwable) {
          val outcome = BleForegroundServicePolicy.classifyLaunchFailure(sys.permissionStatus, t)
          container.bleServiceController.onPromotionFailed(outcome, launchToken = launchToken)
          ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
          stopSelf()
          return START_NOT_STICKY
        }

        when (
          container.bleServiceController.tryCompletePromotedStart(
            launchToken = launchToken,
            mode = requestedMode,
            notificationVisibility = promotionEligibility.notificationVisibility,
          )
        ) {
          PromotedStartResult.Started -> {
            ensureStateObservation(container)
            when (requestedMode) {
              BleRuntimeDesiredMode.ACTIVE_RELAY,
              BleRuntimeDesiredMode.SOS_URGENT_BURST,
              -> runCatching { container.wifiDirectManager.start(startDiscoveryIfReady = true) }
              BleRuntimeDesiredMode.PASSIVE_MONITOR,
              BleRuntimeDesiredMode.STOPPED,
              -> runCatching { container.wifiDirectManager.stop(WifiDirectStopReason.USER_STOP) }
            }
            return START_NOT_STICKY
          }

          PromotedStartResult.CancelledOrSuperseded -> {
            // Stop / newer launch already invalidated this token; clean up without overwriting status.
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
          }

          PromotedStartResult.RuntimeFailed -> {
            container.bleServiceController.onPromotionFailed(
              outcome =
                BleForegroundServiceLaunchOutcome.FailedPromotion(
                  reason = "BleRuntimeController failed to start",
                  notificationVisibility = promotionEligibility.notificationVisibility,
                ),
              launchToken = launchToken,
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
          }
        }
      }

      else -> {
        val sys = container.bleSystemStateObserver.refresh()
        cleanupWithoutStartingRuntime(
          serviceController = container.bleServiceController,
          systemState = sys,
          unexpected = true,
        )
        return START_NOT_STICKY
      }
    }
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    val container = (applicationContext as? MeshRescueApplication)?.appContainer ?: return
    val runtimeState = container.bleRuntimeController.state.value
    if (!runtimeState.isRuntimeStarted || !runtimeState.systemState.permissionStatus.canStartConnectedDeviceFgs) {
      stopSelf()
    } else {
      container.bleRuntimeController.refreshSystemState()
      runCatching { container.wifiDirectManager.refreshSystemState() }
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    stateObservationJob?.cancel()
    stateObservationJob = null
    serviceScope.cancel()

    val container = (applicationContext as? MeshRescueApplication)?.appContainer
    if (container != null && container.bleRuntimeController.state.value.isServiceActive) {
      container.bleServiceController.onUnexpectedServiceDestroyed()
    }
    if (container != null) {
      runCatching { container.wifiDirectManager.stop(WifiDirectStopReason.USER_STOP) }
    }
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    super.onDestroy()
  }

  private fun ensureStateObservation(container: com.meshrescue.app.data.repository.AppContainer) {
    if (stateObservationJob?.isActive == true) return
    stateObservationJob =
      serviceScope.launch {
        container.bleRuntimeController.state.collect { runtimeState ->
          if (!runtimeState.isRuntimeStarted) {
            if (runtimeState.lastStopCause == BleRuntimeStopCause.PERMISSION_REVOKED) {
              container.bleServiceController.onPermissionRevokedStop()
              ServiceCompat.stopForeground(
                this@MeshForegroundService,
                ServiceCompat.STOP_FOREGROUND_REMOVE,
              )
              stopSelf()
            }
            return@collect
          }

          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !runtimeState.systemState.permissionStatus.canStartConnectedDeviceFgs
          ) {
            container.bleServiceController.onPermissionRevokedStop()
            ServiceCompat.stopForeground(
              this@MeshForegroundService,
              ServiceCompat.STOP_FOREGROUND_REMOVE,
            )
            stopSelf()
            return@collect
          }

          val updatedNotification =
            buildNotification(
              context = this@MeshForegroundService,
              desiredMode = runtimeState.desiredMode,
              isBluetoothEnabled = runtimeState.systemState.isBluetoothEnabled,
              isBatterySaverEngaged = runtimeState.powerDecision?.isBatterySaverEngaged == true,
              peerCount = runtimeState.discoveredPeerCount,
            )
          try {
            NotificationManagerCompat.from(this@MeshForegroundService)
              .notify(NOTIFICATION_ID, updatedNotification)
          } catch (_: SecurityException) {
            // Expected on API 33+ when POST_NOTIFICATIONS is denied; FGS keeps running.
          }
        }
      }
  }

  private fun cleanupWithoutStartingRuntime(
    serviceController: BleServiceController,
    systemState: BleSystemState,
    unexpected: Boolean,
    launchToken: Long? = null,
  ) {
    if (unexpected && (launchToken == null || serviceController.isLaunchTokenActive(launchToken))) {
      serviceController.onPromotionFailed(
        outcome =
          BleForegroundServiceLaunchOutcome.FailedPromotion(
            reason = "Unexpected or invalid start intent",
            notificationVisibility = BleForegroundServicePolicy.notificationVisibility(systemState.permissionStatus),
          ),
        launchToken = launchToken,
      )
    }
    stopPromptlyForCancelledOrInvalidStart(systemState = systemState, peerCount = 0)
  }

  private fun stopPromptlyForCancelledOrInvalidStart(
    systemState: BleSystemState,
    peerCount: Int,
  ) {
    val promotionEligibility = BleForegroundServicePolicy.evaluatePromotion(systemState.permissionStatus)
    if (promotionEligibility is BleForegroundServiceEligibility.Eligible) {
      // Satisfy Android's startForegroundService() contract briefly before immediate teardown when
      // a queued start was cancelled or invalid, avoiding ForegroundServiceDidNotStartInTimeException.
      val cleanupNotification =
        buildNotification(
          context = this,
          desiredMode = BleRuntimeDesiredMode.PASSIVE_MONITOR,
          isBluetoothEnabled = systemState.isBluetoothEnabled,
          isBatterySaverEngaged = false,
          peerCount = peerCount,
        )
      try {
        ServiceCompat.startForeground(
          this,
          NOTIFICATION_ID,
          cleanupNotification,
          connectedDeviceForegroundServiceType(),
        )
      } catch (_: Throwable) {
        // Proceed directly to stopForeground/stopSelf cleanup.
      }
    }
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun connectedDeviceForegroundServiceType(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    } else {
      0
    }

  private fun cleanupUncontainerizedStop() {
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  companion object {
    const val CHANNEL_ID = "meshrescue_ble_mesh_channel"
    const val NOTIFICATION_ID = 2001
    const val ACTION_START_MESH = "com.meshrescue.app.action.START_MESH"
    const val ACTION_STOP_MESH = "com.meshrescue.app.action.STOP_MESH"
    const val EXTRA_DESIRED_MODE = "extra_desired_mode"
    const val EXTRA_LAUNCH_TOKEN = "extra_launch_token"
    const val NO_LAUNCH_TOKEN = -1L

    fun createStartIntent(
      context: Context,
      mode: BleRuntimeDesiredMode,
      launchToken: Long = NO_LAUNCH_TOKEN,
    ): Intent =
      Intent(context, MeshForegroundService::class.java).apply {
        action = ACTION_START_MESH
        putExtra(EXTRA_DESIRED_MODE, mode.name)
        putExtra(EXTRA_LAUNCH_TOKEN, launchToken)
      }

    fun createStopIntent(context: Context): Intent =
      Intent(context, MeshForegroundService::class.java).apply {
        action = ACTION_STOP_MESH
      }

    fun ensureNotificationChannel(context: Context) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
          val channel =
            NotificationChannel(
              CHANNEL_ID,
              context.getString(R.string.ble_fgs_channel_name),
              NotificationManager.IMPORTANCE_LOW,
            ).apply {
              description = context.getString(R.string.ble_fgs_channel_description)
              setShowBadge(false)
            }
          manager.createNotificationChannel(channel)
        }
      }
    }

    fun buildNotification(
      context: Context,
      desiredMode: BleRuntimeDesiredMode,
      isBluetoothEnabled: Boolean,
      isBatterySaverEngaged: Boolean,
      peerCount: Int,
    ): Notification {
      val openAppIntent =
        PendingIntent.getActivity(
          context,
          0,
          Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          },
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val stopActionIntent =
        PendingIntent.getService(
          context,
          1,
          createStopIntent(context),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val title =
        when {
          desiredMode == BleRuntimeDesiredMode.SOS_URGENT_BURST ->
            context.getString(R.string.ble_fgs_title_sos)
          else ->
            context.getString(R.string.ble_fgs_title_relay)
        }

      val statusText =
        when {
          !isBluetoothEnabled -> context.getString(R.string.ble_fgs_status_bt_paused)
          isBatterySaverEngaged -> context.getString(R.string.ble_fgs_status_battery_saver, peerCount)
          else -> context.getString(R.string.ble_fgs_status_active, peerCount)
        }

      return NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_mesh_signal)
        .setContentTitle(title)
        .setContentText(statusText)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setContentIntent(openAppIntent)
        .addAction(
          0,
          context.getString(R.string.ble_fgs_action_stop),
          stopActionIntent,
        )
        .build()
    }

    private fun parseDesiredMode(intent: Intent): BleRuntimeDesiredMode? {
      val name = intent.getStringExtra(EXTRA_DESIRED_MODE) ?: return null
      return BleRuntimeDesiredMode.entries.firstOrNull { it.name == name }
    }
  }
}
