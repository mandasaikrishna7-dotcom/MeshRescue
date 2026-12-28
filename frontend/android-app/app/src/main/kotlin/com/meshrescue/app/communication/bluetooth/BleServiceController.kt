package com.meshrescue.app.communication.bluetooth

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface BleServiceStatus {
  data class Idle(
    val lastStopCause: BleRuntimeStopCause? = null,
    val notificationVisibility: BleFgsNotificationVisibility = BleFgsNotificationVisibility.VISIBLE,
  ) : BleServiceStatus

  data class Starting(
    val mode: BleRuntimeDesiredMode,
    val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleServiceStatus

  data class Running(
    val mode: BleRuntimeDesiredMode,
    val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleServiceStatus

  data class BlockedMissingPermission(
    val reason: String,
    val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleServiceStatus

  data class BlockedBackgroundRestricted(
    val reason: String,
    val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleServiceStatus

  data class FailedPromotion(
    val reason: String,
    val notificationVisibility: BleFgsNotificationVisibility,
  ) : BleServiceStatus
}

sealed interface PromotedStartResult {
  data object Started : PromotedStartResult

  data object CancelledOrSuperseded : PromotedStartResult

  data object RuntimeFailed : PromotedStartResult
}

/**
 * Coordinates explicit user-triggered starts/stops of [MeshForegroundService] using
 * [BleForegroundServicePolicy] and tracks accurate promotion + runtime status without marking
 * runtime active prior to service promotion.
 *
 * Uses monotonic launch tokens + [operationLock] to reject stale queued `ACTION_START_MESH`
 * intents after explicit Stop and preserves active running status if a mode upgrade fails.
 */
class BleServiceController internal constructor(
  private val runtimeController: BleRuntimeController,
  private val systemStateObserver: BleSystemStateObserver,
  private val foregroundServiceStarter: (BleRuntimeDesiredMode, Long) -> Unit,
  private val foregroundServiceStopper: () -> Unit,
) {
  internal constructor(
    runtimeController: BleRuntimeController,
    systemStateObserver: BleSystemStateObserver,
    foregroundServiceStarter: (BleRuntimeDesiredMode) -> Unit,
    foregroundServiceStopper: () -> Unit,
  ) : this(
    runtimeController = runtimeController,
    systemStateObserver = systemStateObserver,
    foregroundServiceStarter = { mode, _ -> foregroundServiceStarter(mode) },
    foregroundServiceStopper = foregroundServiceStopper,
  )

  constructor(
    context: Context,
    runtimeController: BleRuntimeController,
    systemStateObserver: BleSystemStateObserver,
  ) : this(
    runtimeController = runtimeController,
    systemStateObserver = systemStateObserver,
    foregroundServiceStarter = createAndroidServiceStarter(context.applicationContext),
    foregroundServiceStopper = createAndroidServiceStopper(context.applicationContext),
  )

  private val operationLock = Any()
  private val stateLock = Any()
  private var currentLaunchToken: Long = 0L
  private var activeLaunchToken: Long? = null
  private var pendingUpgradeMode: BleRuntimeDesiredMode? = null
  private val _serviceStatus =
    MutableStateFlow<BleServiceStatus>(
      BleServiceStatus.Idle(
        notificationVisibility =
          BleForegroundServicePolicy.notificationVisibility(systemStateObserver.state.value.permissionStatus),
      ),
    )
  val serviceStatus: StateFlow<BleServiceStatus> = _serviceStatus.asStateFlow()

  fun startFromUserAction(
    mode: BleRuntimeDesiredMode,
    isAppInForeground: Boolean = true,
  ): BleForegroundServiceLaunchOutcome {
    require(mode != BleRuntimeDesiredMode.STOPPED) {
      "Use stopFromUserAction() instead of STOPPED"
    }

    synchronized(operationLock) {
      val sys = systemStateObserver.refresh()
      val eligibility = BleForegroundServicePolicy.evaluateLaunch(sys.permissionStatus, isAppInForeground)

      val currentlyRunningStatus =
        synchronized(stateLock) {
          val statusNow = _serviceStatus.value
          if (statusNow is BleServiceStatus.Running && runtimeController.state.value.isServiceActive) {
            statusNow
          } else {
            null
          }
        }

      when (eligibility) {
        is BleForegroundServiceEligibility.MissingFgsPermission -> {
          if (currentlyRunningStatus != null) {
            synchronized(stateLock) {
              activeLaunchToken = null
              pendingUpgradeMode = null
              currentLaunchToken++
            }
            runtimeController.stop(BleRuntimeStopCause.PERMISSION_REVOKED)
            try {
              foregroundServiceStopper()
            } catch (_: Exception) {
              // Safe cleanup if service already stopped.
            }
          }
          synchronized(stateLock) {
            activeLaunchToken = null
            pendingUpgradeMode = null
            _serviceStatus.value =
              BleServiceStatus.BlockedMissingPermission(
                reason = eligibility.reason,
                notificationVisibility = eligibility.notificationVisibility,
              )
          }
          return BleForegroundServiceLaunchOutcome.BlockedMissingPermission(
            reason = eligibility.reason,
            notificationVisibility = eligibility.notificationVisibility,
          )
        }

        is BleForegroundServiceEligibility.BackgroundStartRestricted -> {
          if (currentlyRunningStatus == null) {
            synchronized(stateLock) {
              _serviceStatus.value =
                BleServiceStatus.BlockedBackgroundRestricted(
                  reason = eligibility.reason,
                  notificationVisibility = eligibility.notificationVisibility,
                )
            }
          } else {
            // Preserve the active Running status when a background upgrade request is blocked.
            synchronized(stateLock) {
              _serviceStatus.value =
                currentlyRunningStatus.copy(notificationVisibility = eligibility.notificationVisibility)
            }
          }
          return BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted(
            reason = eligibility.reason,
            notificationVisibility = eligibility.notificationVisibility,
          )
        }

        is BleForegroundServiceEligibility.Eligible -> {
          val duplicatePendingOrRunning =
            synchronized(stateLock) {
              val statusNow = _serviceStatus.value
              val currentPendingUpgrade = pendingUpgradeMode
              val sameRunning =
                statusNow is BleServiceStatus.Running &&
                  statusNow.mode == mode &&
                  runtimeController.state.value.isServiceActive &&
                  runtimeController.state.value.isRuntimeStarted &&
                  runtimeController.state.value.desiredMode == mode &&
                  activeLaunchToken != null &&
                  (currentPendingUpgrade == null || currentPendingUpgrade == mode)
              val samePendingUpgrade =
                currentlyRunningStatus != null &&
                  currentPendingUpgrade == mode &&
                  activeLaunchToken != null
              val sameStarting =
                statusNow is BleServiceStatus.Starting &&
                  statusNow.mode == mode &&
                  activeLaunchToken != null &&
                  (currentPendingUpgrade == null || currentPendingUpgrade == mode)
              if (sameRunning || samePendingUpgrade) {
                (currentlyRunningStatus ?: statusNow as? BleServiceStatus.Running)?.let { running ->
                  _serviceStatus.value =
                    running.copy(notificationVisibility = eligibility.notificationVisibility)
                }
              } else if (sameStarting) {
                _serviceStatus.value =
                  statusNow.copy(notificationVisibility = eligibility.notificationVisibility)
              }
              sameRunning || samePendingUpgrade || sameStarting
            }
          if (duplicatePendingOrRunning) {
            return BleForegroundServiceLaunchOutcome.ReadyOrStarted(eligibility)
          }

          val (issuedToken, previousToken, previousPendingMode) =
            synchronized(stateLock) {
              val prevToken = activeLaunchToken
              val prevPending = pendingUpgradeMode
              val token = ++currentLaunchToken
              activeLaunchToken = token
              if (currentlyRunningStatus == null) {
                pendingUpgradeMode = null
                _serviceStatus.value = BleServiceStatus.Starting(mode, eligibility.notificationVisibility)
              } else {
                pendingUpgradeMode = mode
              }
              Triple(token, prevToken, prevPending)
            }

          return try {
            foregroundServiceStarter(mode, issuedToken)
            BleForegroundServiceLaunchOutcome.ReadyOrStarted(eligibility)
          } catch (t: Throwable) {
            val failure = BleForegroundServicePolicy.classifyLaunchFailure(sys.permissionStatus, t)
            synchronized(stateLock) {
              val stillRunningAfterFailure =
                currentlyRunningStatus != null && runtimeController.state.value.isServiceActive
              if (stillRunningAfterFailure) {
                // Keep original Running status & token when a mode upgrade launch throws.
                if (activeLaunchToken == issuedToken) {
                  activeLaunchToken = previousToken
                  pendingUpgradeMode = previousPendingMode
                }
                _serviceStatus.value =
                  currentlyRunningStatus.copy(notificationVisibility = failure.notificationVisibility)
              } else {
                if (activeLaunchToken == issuedToken) {
                  activeLaunchToken = null
                  pendingUpgradeMode = null
                  currentLaunchToken++
                }
                _serviceStatus.value = failureOutcomeToStatus(failure)
              }
            }
            failure
          }
        }
      }
    }
  }

  fun stopFromUserAction() {
    synchronized(operationLock) {
      synchronized(stateLock) {
        activeLaunchToken = null
        pendingUpgradeMode = null
        currentLaunchToken++
      }
      runtimeController.stop(BleRuntimeStopCause.USER_STOP)
      try {
        foregroundServiceStopper()
      } catch (_: Exception) {
        // Safe cleanup if service already stopped.
      }
      val visibility =
        BleForegroundServicePolicy.notificationVisibility(systemStateObserver.state.value.permissionStatus)
      synchronized(stateLock) {
        _serviceStatus.value = BleServiceStatus.Idle(BleRuntimeStopCause.USER_STOP, visibility)
      }
    }
  }

  internal fun isLaunchTokenActive(launchToken: Long): Boolean =
    synchronized(stateLock) {
      launchToken > 0L && activeLaunchToken == launchToken
    }

  internal fun tryCompletePromotedStart(
    launchToken: Long,
    mode: BleRuntimeDesiredMode,
    notificationVisibility: BleFgsNotificationVisibility,
  ): PromotedStartResult {
    require(mode != BleRuntimeDesiredMode.STOPPED) {
      "Promoted service start requires non-STOPPED mode"
    }
    synchronized(operationLock) {
      val tokenValid =
        synchronized(stateLock) {
          launchToken > 0L && activeLaunchToken == launchToken
        }
      if (!tokenValid) {
        return PromotedStartResult.CancelledOrSuperseded
      }

      val started = runtimeController.startFromPromotedService(mode)
      if (!started) {
        return PromotedStartResult.RuntimeFailed
      }

      return synchronized(stateLock) {
        if (activeLaunchToken != launchToken || !runtimeController.state.value.isServiceActive) {
          runtimeController.stop(BleRuntimeStopCause.USER_STOP)
          PromotedStartResult.CancelledOrSuperseded
        } else {
          pendingUpgradeMode = null
          _serviceStatus.value = BleServiceStatus.Running(mode, notificationVisibility)
          PromotedStartResult.Started
        }
      }
    }
  }

  internal fun onServicePromotedAndRuntimeStarted(
    mode: BleRuntimeDesiredMode,
    notificationVisibility: BleFgsNotificationVisibility,
  ) {
    synchronized(operationLock) {
      synchronized(stateLock) {
        pendingUpgradeMode = null
        _serviceStatus.value = BleServiceStatus.Running(mode, notificationVisibility)
      }
    }
  }

  internal fun onPromotionFailed(
    outcome: BleForegroundServiceLaunchOutcome,
    launchToken: Long? = null,
  ) {
    require(outcome !is BleForegroundServiceLaunchOutcome.ReadyOrStarted) {
      "onPromotionFailed requires a failure outcome, not ReadyOrStarted"
    }
    synchronized(operationLock) {
      val shouldApply =
        synchronized(stateLock) {
          if (launchToken != null && activeLaunchToken != launchToken) {
            false
          } else {
            activeLaunchToken = null
            pendingUpgradeMode = null
            currentLaunchToken++
            true
          }
        }
      if (!shouldApply) return

      runtimeController.onPromotionFailed()
      synchronized(stateLock) {
        _serviceStatus.value = failureOutcomeToStatus(outcome)
      }
    }
  }

  internal fun onExplicitStopCompleted() {
    synchronized(operationLock) {
      synchronized(stateLock) {
        activeLaunchToken = null
        pendingUpgradeMode = null
        currentLaunchToken++
      }
      runtimeController.stop(BleRuntimeStopCause.USER_STOP)
      val visibility =
        BleForegroundServicePolicy.notificationVisibility(systemStateObserver.state.value.permissionStatus)
      synchronized(stateLock) {
        _serviceStatus.value = BleServiceStatus.Idle(BleRuntimeStopCause.USER_STOP, visibility)
      }
    }
  }

  internal fun onPermissionRevokedStop() {
    synchronized(operationLock) {
      synchronized(stateLock) {
        activeLaunchToken = null
        pendingUpgradeMode = null
        currentLaunchToken++
      }
      runtimeController.stop(BleRuntimeStopCause.PERMISSION_REVOKED)
      val visibility =
        BleForegroundServicePolicy.notificationVisibility(systemStateObserver.state.value.permissionStatus)
      synchronized(stateLock) {
        _serviceStatus.value = BleServiceStatus.Idle(BleRuntimeStopCause.PERMISSION_REVOKED, visibility)
      }
    }
  }

  internal fun onUnexpectedServiceDestroyed() {
    synchronized(operationLock) {
      synchronized(stateLock) {
        activeLaunchToken = null
        pendingUpgradeMode = null
        currentLaunchToken++
      }
      runtimeController.onUnexpectedServiceDestroyed()
      val visibility =
        BleForegroundServicePolicy.notificationVisibility(systemStateObserver.state.value.permissionStatus)
      synchronized(stateLock) {
        _serviceStatus.value =
          BleServiceStatus.Idle(BleRuntimeStopCause.SERVICE_DESTROYED_UNEXPECTED, visibility)
      }
    }
  }

  internal fun outcomeToStatus(
    outcome: BleForegroundServiceLaunchOutcome,
    requestedMode: BleRuntimeDesiredMode? = null,
  ): BleServiceStatus =
    when (outcome) {
      is BleForegroundServiceLaunchOutcome.ReadyOrStarted -> {
        val validMode =
          requestedMode?.takeIf { it != BleRuntimeDesiredMode.STOPPED }
            ?: throw IllegalArgumentException(
              "ReadyOrStarted cannot be converted to Running without an explicit non-STOPPED requestedMode",
            )
        BleServiceStatus.Running(validMode, outcome.notificationVisibility)
      }
      else -> failureOutcomeToStatus(outcome)
    }

  private fun failureOutcomeToStatus(outcome: BleForegroundServiceLaunchOutcome): BleServiceStatus =
    when (outcome) {
      is BleForegroundServiceLaunchOutcome.BlockedMissingPermission ->
        BleServiceStatus.BlockedMissingPermission(outcome.reason, outcome.notificationVisibility)
      is BleForegroundServiceLaunchOutcome.BlockedBackgroundRestricted ->
        BleServiceStatus.BlockedBackgroundRestricted(outcome.reason, outcome.notificationVisibility)
      is BleForegroundServiceLaunchOutcome.FailedPromotion ->
        BleServiceStatus.FailedPromotion(outcome.reason, outcome.notificationVisibility)
      is BleForegroundServiceLaunchOutcome.ReadyOrStarted ->
        throw IllegalArgumentException("Expected failure outcome, got ReadyOrStarted")
    }

  companion object {
    private fun createAndroidServiceStarter(appContext: Context): (BleRuntimeDesiredMode, Long) -> Unit =
      { mode, launchToken ->
        ContextCompat.startForegroundService(
          appContext,
          MeshForegroundService.createStartIntent(appContext, mode, launchToken),
        )
      }

    private fun createAndroidServiceStopper(appContext: Context): () -> Unit =
      {
        appContext.stopService(Intent(appContext, MeshForegroundService::class.java))
      }
  }
}
