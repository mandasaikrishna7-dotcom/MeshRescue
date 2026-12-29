package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class BleRuntimeDesiredMode {
  STOPPED,
  PASSIVE_MONITOR,
  ACTIVE_RELAY,
  SOS_URGENT_BURST,
  ;

  fun toPowerIntentOrNull(): BleMeshPowerIntent? =
    when (this) {
      STOPPED -> null
      PASSIVE_MONITOR -> BleMeshPowerIntent.PASSIVE_MONITOR
      ACTIVE_RELAY -> BleMeshPowerIntent.ACTIVE_RELAY
      SOS_URGENT_BURST -> BleMeshPowerIntent.SOS_URGENT_BURST
    }
}

enum class BleRuntimeStopCause {
  USER_STOP,
  SERVICE_DESTROYED_UNEXPECTED,
  PERMISSION_REVOKED,
  PROMOTION_FAILED,
  SHUTDOWN,
}

data class BleRuntimeState(
  val desiredMode: BleRuntimeDesiredMode,
  val isServiceActive: Boolean,
  val isRuntimeStarted: Boolean,
  val isPausedBluetoothOff: Boolean,
  val isCentralOnlyDegraded: Boolean,
  val powerDecision: BlePowerDecision?,
  val systemState: BleSystemState,
  val advertiserState: BleAdvertiserState,
  val scannerState: BleScannerState,
  val discoveredPeerCount: Int,
  val notificationVisibility: BleFgsNotificationVisibility,
  val lastStopCause: BleRuntimeStopCause? = null,
) {
  val isEmergencyDiscoveryActive: Boolean
    get() =
      isRuntimeStarted &&
        desiredMode == BleRuntimeDesiredMode.SOS_URGENT_BURST &&
        !isPausedBluetoothOff &&
        (
          scannerState is BleScannerState.Scanning ||
            advertiserState is BleAdvertiserState.Advertising ||
            advertiserState is BleAdvertiserState.Starting
        )
}

/**
 * Coordinates BLE system state observation, battery-aware duty-cycled scanning, legacy `0x21`
 * advertising, Central-only degradation, Bluetooth OFF/ON recovery, and periodic peer pruning.
 *
 * Lifecycle separation:
 * - [stop] is reversible and leaves [BleAdvertiserManager], [BleScannerManager],
 *   [BleSystemStateObserver], [PeerDiscoveryManager], and [coroutineScope] intact for reuse.
 * - [shutdown] / [close] permanently tears down this controller and its owned scheduler/scope.
 */
class BleRuntimeController(
  private val systemStateObserver: BleSystemStateObserver,
  private val advertiserManager: BleAdvertiserManager,
  private val scannerManager: BleScannerManager,
  private val peerDiscoveryManager: PeerDiscoveryManager,
  private val powerPolicy: BlePowerPolicy,
  private val batteryStateProvider: BleBatteryStateProvider,
  private val coroutineScope: CoroutineScope,
  private val advertiseRequestProvider: () -> BleAdvertiseRequest = { BleAdvertiseRequest() },
  private val peerPruneIntervalMs: Long = DEFAULT_PEER_PRUNE_INTERVAL_MS,
  private val connectionManager: BleConnectionManager? = null,
  private val advertiseSummaryFlow: Flow<BleAdvertiseRequest>? = null,
  private val onAdvertiseSummaryUpdated: ((BleAdvertiseRequest) -> Unit)? = null,
) : AutoCloseable {
  init {
    require(peerPruneIntervalMs >= 1_000L) {
      "peerPruneIntervalMs must be >= 1000 ms, was $peerPruneIntervalMs"
    }
  }

  @Volatile
  internal var beforeDutyCycleRadioStartHook: ((generation: Long) -> Unit)? = null

  @Volatile
  internal var beforeDutyCycleRestStopHook: ((generation: Long) -> Unit)? = null

  @Volatile
  internal var afterObserverStartBeforeLaunchHook: ((generation: Long) -> Unit)? = null

  private val operationLock = Any()
  private val stateLock = Any()

  private var isShutDown: Boolean = false
  private var sessionGeneration: Long = 0L
  private var desiredMode: BleRuntimeDesiredMode = BleRuntimeDesiredMode.STOPPED
  private var isServiceActive: Boolean = false
  private var isRuntimeStarted: Boolean = false
  private var isPausedBluetoothOff: Boolean = false
  private var currentPowerDecision: BlePowerDecision? = null
  private var lastStopCause: BleRuntimeStopCause? = null
  private var lastReconciledSystemState: BleSystemState? = null
  private var lastObservedOutboxSummary: BleAdvertiseRequest? = null

  private var observerJob: Job? = null
  private var radioFlowSyncJob: Job? = null
  private var dutyCycleJob: Job? = null
  private var pruneJob: Job? = null

  private val _state = MutableStateFlow(buildSnapshotLocked())
  val state: StateFlow<BleRuntimeState> = _state.asStateFlow()

  fun start(mode: BleRuntimeDesiredMode): Boolean =
    startInternal(mode = mode, markServiceActive = false)

  fun startFromPromotedService(mode: BleRuntimeDesiredMode): Boolean =
    startInternal(mode = mode, markServiceActive = true)

  private fun startInternal(
    mode: BleRuntimeDesiredMode,
    markServiceActive: Boolean,
  ): Boolean {
    require(mode != BleRuntimeDesiredMode.STOPPED) {
      "Use stop() rather than start(STOPPED)"
    }

    synchronized(operationLock) {
      var shouldReconcileOnly = false
      var jobsToCancel: List<Job> = emptyList()

      val gen =
        synchronized(stateLock) {
          if (isShutDown) return false
          val sameActiveSession =
            isRuntimeStarted && desiredMode == mode && observerJob?.isActive == true
          if (sameActiveSession) {
            if (markServiceActive) {
              isServiceActive = true
            }
            lastStopCause = null
            publishSnapshotLocked()
            shouldReconcileOnly = true
            sessionGeneration
          } else {
            val nextGen = ++sessionGeneration
            jobsToCancel = detachAllJobsLocked()
            desiredMode = mode
            isServiceActive = markServiceActive
            isRuntimeStarted = true
            isPausedBluetoothOff = false
            lastStopCause = null
            lastReconciledSystemState = null
            publishSnapshotLocked()
            nextGen
          }
        }

      cancelJobs(jobsToCancel)
      if (shouldReconcileOnly) {
        val sys = systemStateObserver.refresh()
        reconcileSessionSerialized(
          expectedGeneration = gen,
          refreshedSystemState = sys,
          allowRetryAdvertiseAfterFailure = true,
        )
        return true
      }

      systemStateObserver.start()
      afterObserverStartBeforeLaunchHook?.invoke(gen)
      launchObserverAndTelemetryJobs(expectedGeneration = gen)
      val currentSys = systemStateObserver.refresh()
      reconcileSessionSerialized(
        expectedGeneration = gen,
        refreshedSystemState = currentSys,
        allowRetryAdvertiseAfterFailure = true,
      )
      return isGenerationActive(gen)
    }
  }

  /**
   * Explicitly refreshes permissions, Bluetooth state, and battery policy (e.g. from Activity
   * `onResume`). Never auto-starts the runtime if stopped.
   */
  fun refreshSystemState(): BleRuntimeState {
    synchronized(operationLock) {
      val sys = systemStateObserver.refresh()
      val activeGen =
        synchronized(stateLock) {
          if (isShutDown) return _state.value
          if (!isRuntimeStarted || desiredMode == BleRuntimeDesiredMode.STOPPED) {
            null
          } else {
            sessionGeneration
          }
        }

      if (activeGen == null) {
        advertiserManager.onSystemStateChanged(sys)
        scannerManager.onSystemStateChanged(sys)
        connectionManager?.onSystemStateChanged(sys)
        synchronized(stateLock) {
          publishSnapshotLocked()
          return _state.value
        }
      }

      reconcileSessionSerialized(expectedGeneration = activeGen, refreshedSystemState = sys)
      synchronized(stateLock) {
        return _state.value
      }
    }
  }

  fun onUnexpectedServiceDestroyed() {
    stop(BleRuntimeStopCause.SERVICE_DESTROYED_UNEXPECTED)
  }

  fun onPromotionFailed() {
    stop(BleRuntimeStopCause.PROMOTION_FAILED)
  }

  fun stop(cause: BleRuntimeStopCause = BleRuntimeStopCause.USER_STOP) {
    synchronized(operationLock) {
      stopInternalSerialized(cause = cause, markShutDown = false)
    }
  }

  fun shutdown() {
    synchronized(operationLock) {
      stopInternalSerialized(cause = BleRuntimeStopCause.SHUTDOWN, markShutDown = true)
    }
    advertiserManager.shutdown()
  }

  override fun close() {
    shutdown()
  }

  private fun stopInternalSerialized(
    cause: BleRuntimeStopCause,
    markShutDown: Boolean,
  ) {
    val jobsToCancel =
      synchronized(stateLock) {
        if (markShutDown) {
          isShutDown = true
        }
        sessionGeneration++
        desiredMode = BleRuntimeDesiredMode.STOPPED
        isServiceActive = false
        isRuntimeStarted = false
        isPausedBluetoothOff = false
        currentPowerDecision = null
        lastStopCause = cause
        lastReconciledSystemState = null
        val detached = detachAllJobsLocked()
        publishSnapshotLocked()
        detached
      }

    cancelJobs(jobsToCancel)
    if (markShutDown) {
      connectionManager?.shutdown()
    } else {
      connectionManager?.stop(toConnectionManagerStopReason(cause))
    }
    scannerManager.stopScanning()
    advertiserManager.stopAdvertising()
    systemStateObserver.stop()

    synchronized(stateLock) {
      publishSnapshotLocked()
    }
  }

  private fun reconcileSessionSerialized(
    expectedGeneration: Long,
    refreshedSystemState: BleSystemState,
    allowRetryAdvertiseAfterFailure: Boolean = false,
  ) {
    val modeNow =
      synchronized(stateLock) {
        if (isShutDown || expectedGeneration != sessionGeneration || !isRuntimeStarted) return
        desiredMode
      }
    val intent = modeNow.toPowerIntentOrNull() ?: return

    synchronized(stateLock) {
      if (expectedGeneration == sessionGeneration && !isShutDown && isRuntimeStarted) {
        lastReconciledSystemState = refreshedSystemState
      }
    }

    // If API 34+ connectedDevice runtime permission was revoked while active, shut runtime down cleanly.
    if (synchronized(stateLock) { isServiceActive } &&
      !refreshedSystemState.permissionStatus.canStartConnectedDeviceFgs
    ) {
      stopInternalSerialized(cause = BleRuntimeStopCause.PERMISSION_REVOKED, markShutDown = false)
      return
    }

    val battery = readBatterySafe()
    val decision = powerPolicy.evaluate(intent, battery)

    if (!refreshedSystemState.isBluetoothEnabled) {
      val dutyToCancel =
        synchronized(stateLock) {
          if (isShutDown || expectedGeneration != sessionGeneration) return
          isPausedBluetoothOff = true
          currentPowerDecision = decision
          val existingDuty = dutyCycleJob
          dutyCycleJob = null
          publishSnapshotLocked()
          existingDuty
        }
      dutyToCancel?.cancel()
      scannerManager.onSystemStateChanged(refreshedSystemState)
      advertiserManager.onSystemStateChanged(refreshedSystemState)
      connectionManager?.start(modeNow)
      connectionManager?.onRuntimeModeAndStateChanged(modeNow, refreshedSystemState)
      synchronized(stateLock) {
        if (expectedGeneration == sessionGeneration) {
          publishSnapshotLocked()
        }
      }
      return
    }

    val existingDutyJob =
      synchronized(stateLock) {
        if (isShutDown || expectedGeneration != sessionGeneration) return
        isPausedBluetoothOff = false
        currentPowerDecision = decision
        publishSnapshotLocked()
        dutyCycleJob
      }

    // Update advertiser immediately for current tier while preserving Central-only mode on failure.
    applyAdvertisingForSystemAndDecision(
      sys = refreshedSystemState,
      decision = decision,
      allowRetryAfterFailure = allowRetryAdvertiseAfterFailure,
    )

    // Launch or keep duty-cycle loop when Central scanning is possible; otherwise stop scanner safely.
    if (refreshedSystemState.canScan) {
      if (existingDutyJob == null || !existingDutyJob.isActive) {
        launchDutyCycleJob(expectedGeneration)
      }
    } else {
      val dutyToCancel =
        synchronized(stateLock) {
          val job = dutyCycleJob
          dutyCycleJob = null
          job
        }
      dutyToCancel?.cancel()
      scannerManager.onSystemStateChanged(refreshedSystemState)
    }

    connectionManager?.start(modeNow)
    connectionManager?.onRuntimeModeAndStateChanged(modeNow, refreshedSystemState)

    synchronized(stateLock) {
      if (expectedGeneration == sessionGeneration) {
        publishSnapshotLocked()
      }
    }
  }

  private fun applyAdvertisingForSystemAndDecision(
    sys: BleSystemState,
    decision: BlePowerDecision,
    allowRetryAfterFailure: Boolean = false,
  ) {
    if (sys.isBluetoothEnabled && sys.permissionStatus.canAdvertise && sys.capabilityStatus.hasBleFeature) {
      val failedPreviously = sys.advertiseStartFailureCode != null && advertiserManager.state.value is BleAdvertiserState.Failed
      if (!failedPreviously || allowRetryAfterFailure) {
        val baseReq = safeAdvertiseRequestProvider()
        val adjustedReq = baseReq.copy(powerTier = decision.dutyCycle.advertisePowerTier)
        advertiserManager.startAdvertising(adjustedReq)
      }
    } else {
      advertiserManager.onSystemStateChanged(sys)
    }
  }

  private fun launchObserverAndTelemetryJobs(expectedGeneration: Long) {
    val obsJob =
      coroutineScope.launch {
        systemStateObserver.state
          .collect { updatedSysState ->
            if (!isGenerationActive(expectedGeneration)) return@collect
            synchronized(operationLock) {
              val alreadyReconciled =
                synchronized(stateLock) {
                  isShutDown ||
                    expectedGeneration != sessionGeneration ||
                    !isRuntimeStarted ||
                    lastReconciledSystemState == updatedSysState
                }
              if (alreadyReconciled) return@synchronized
              reconcileSessionSerialized(
                expectedGeneration = expectedGeneration,
                refreshedSystemState = updatedSysState,
              )
            }
          }
      }

    val telemetryJob =
      coroutineScope.launch {
        launch {
          advertiserManager.state.collect {
            synchronized(stateLock) {
              if (expectedGeneration == sessionGeneration) publishSnapshotLocked()
            }
          }
        }
        launch {
          scannerManager.state.collect {
            synchronized(stateLock) {
              if (expectedGeneration == sessionGeneration) publishSnapshotLocked()
            }
          }
        }
        launch {
          peerDiscoveryManager.peers.collect {
            synchronized(stateLock) {
              if (expectedGeneration == sessionGeneration) publishSnapshotLocked()
            }
          }
        }
        advertiseSummaryFlow?.let { summaryFlow ->
          launch {
            summaryFlow
              .distinctUntilChanged()
              .catch { emit(BleAdvertiseRequest()) }
              .collect { summary ->
                if (!isGenerationActive(expectedGeneration)) return@collect
                onAdvertiseSummaryUpdated?.invoke(summary)
                synchronized(operationLock) {
                  val decisionAndSys =
                    synchronized(stateLock) {
                      if (isShutDown || expectedGeneration != sessionGeneration || !isRuntimeStarted) {
                        null
                      } else {
                        lastObservedOutboxSummary = summary
                        val sys = lastReconciledSystemState
                        val decision = currentPowerDecision
                        if (sys != null && decision != null) sys to decision else null
                      }
                    }
                  if (decisionAndSys != null && decisionAndSys.first.isBluetoothEnabled) {
                    applyAdvertisingForSystemAndDecision(
                      sys = decisionAndSys.first,
                      decision = decisionAndSys.second,
                      allowRetryAfterFailure = false,
                    )
                  }
                }
              }
          }
        }
      }

    val periodicPruneJob =
      coroutineScope.launch {
        while (isActive && isGenerationActive(expectedGeneration)) {
          delay(peerPruneIntervalMs)
          if (!isActive || !isGenerationActive(expectedGeneration)) break
          peerDiscoveryManager.pruneExpiredPeers()
        }
      }

    var obsolete = false
    synchronized(stateLock) {
      if (!isShutDown && expectedGeneration == sessionGeneration && isRuntimeStarted) {
        observerJob = obsJob
        radioFlowSyncJob = telemetryJob
        pruneJob = periodicPruneJob
      } else {
        obsolete = true
      }
    }
    if (obsolete) {
      cancelJobs(listOf(obsJob, telemetryJob, periodicPruneJob))
    }
  }

  private fun launchDutyCycleJob(expectedGeneration: Long) {
    val job =
      coroutineScope.launch {
        try {
          while (isActive && isGenerationActive(expectedGeneration)) {
            beforeDutyCycleRadioStartHook?.invoke(expectedGeneration)
            if (!isActive) break

            var stepScanWindowMs = 0L
            var stepRestWindowMs = 0L
            var shouldContinue = false

            synchronized(operationLock) {
              if (!isActive || !isGenerationActive(expectedGeneration)) {
                return@synchronized
              }

              val sys = systemStateObserver.refresh()
              val intent =
                synchronized(stateLock) {
                  if (isShutDown || expectedGeneration != sessionGeneration || !isRuntimeStarted) {
                    null
                  } else {
                    lastReconciledSystemState = sys
                    desiredMode.toPowerIntentOrNull()
                  }
                } ?: return@synchronized

              if (synchronized(stateLock) { isServiceActive } &&
                !sys.permissionStatus.canStartConnectedDeviceFgs
              ) {
                stopInternalSerialized(cause = BleRuntimeStopCause.PERMISSION_REVOKED, markShutDown = false)
                return@synchronized
              }

              val battery = readBatterySafe()
              val stepDecision = powerPolicy.evaluate(intent, battery)

              synchronized(stateLock) {
                if (isShutDown || expectedGeneration != sessionGeneration || !isRuntimeStarted) {
                  return@synchronized
                }
                currentPowerDecision = stepDecision
                isPausedBluetoothOff = !sys.isBluetoothEnabled
                publishSnapshotLocked()
              }

              if (!sys.isBluetoothEnabled) {
                scannerManager.onSystemStateChanged(sys)
                advertiserManager.onSystemStateChanged(sys)
                synchronized(stateLock) {
                  if (expectedGeneration == sessionGeneration) publishSnapshotLocked()
                }
                return@synchronized
              }

              applyAdvertisingForSystemAndDecision(sys, stepDecision)

              if (sys.canScan) {
                scannerManager.startScanning(stepDecision.dutyCycle.scanMode)
              } else {
                scannerManager.onSystemStateChanged(sys)
              }

              synchronized(stateLock) {
                if (expectedGeneration == sessionGeneration) publishSnapshotLocked()
              }

              stepScanWindowMs = stepDecision.dutyCycle.scanWindowMs
              stepRestWindowMs = stepDecision.dutyCycle.restWindowMs
              shouldContinue = true
            }

            if (!shouldContinue) break

            delay(stepScanWindowMs)
            if (!isActive || !isGenerationActive(expectedGeneration)) break

            if (stepRestWindowMs > 0L) {
              beforeDutyCycleRestStopHook?.invoke(expectedGeneration)
              if (!isActive) break

              var shouldRestDelay = false
              synchronized(operationLock) {
                if (!isActive || !isGenerationActive(expectedGeneration)) {
                  return@synchronized
                }
                scannerManager.stopScanning()
                synchronized(stateLock) {
                  if (expectedGeneration == sessionGeneration) publishSnapshotLocked()
                }
                shouldRestDelay = true
              }

              if (!shouldRestDelay) break
              delay(stepRestWindowMs)
            }
          }
        } catch (cancel: CancellationException) {
          throw cancel
        }
      }

    var obsolete = false
    synchronized(stateLock) {
      if (!isShutDown && expectedGeneration == sessionGeneration && isRuntimeStarted && dutyCycleJob == null) {
        dutyCycleJob = job
      } else {
        obsolete = true
      }
    }
    if (obsolete) {
      job.cancel()
    }
  }

  internal fun activeDutyCycleJobForTest(): Job? =
    synchronized(stateLock) {
      dutyCycleJob
    }

  private fun isGenerationActive(generation: Long): Boolean =
    synchronized(stateLock) {
      !isShutDown && generation == sessionGeneration && isRuntimeStarted
    }

  private fun readBatterySafe(): BleBatteryState =
    try {
      batteryStateProvider.readBatteryState()
    } catch (_: Exception) {
      BleBatteryState(batteryPercent = null, isCharging = false, isPowerSaveMode = false)
    }

  private fun safeAdvertiseRequestProvider(): BleAdvertiseRequest =
    try {
      val base = advertiseRequestProvider()
      val summary = synchronized(stateLock) { lastObservedOutboxSummary }
      if (summary != null) {
        summary.copy(wifiDirectReady = base.wifiDirectReady)
      } else {
        base
      }
    } catch (_: Exception) {
      BleAdvertiseRequest()
    }

  private fun detachAllJobsLocked(): List<Job> {
    val jobs = listOfNotNull(observerJob, radioFlowSyncJob, dutyCycleJob, pruneJob)
    observerJob = null
    radioFlowSyncJob = null
    dutyCycleJob = null
    pruneJob = null
    return jobs
  }

  private fun cancelJobs(jobs: List<Job>) {
    jobs.forEach { job ->
      try {
        job.cancel()
      } catch (_: Exception) {
        // Ignore cancellation errors.
      }
    }
  }

  private fun publishSnapshotLocked() {
    _state.value = buildSnapshotLocked()
  }

  private fun buildSnapshotLocked(): BleRuntimeState {
    val sys = systemStateObserver.state.value
    val advState = advertiserManager.state.value
    val scanState = scannerManager.state.value
    val peersCount = peerDiscoveryManager.peers.value.size
    val visibility = BleForegroundServicePolicy.notificationVisibility(sys.permissionStatus)
    val centralOnly =
      isRuntimeStarted &&
        !isPausedBluetoothOff &&
        sys.canScan &&
        (!sys.canAdvertise || advState is BleAdvertiserState.Unavailable || advState is BleAdvertiserState.Failed)
    return BleRuntimeState(
      desiredMode = desiredMode,
      isServiceActive = isServiceActive,
      isRuntimeStarted = isRuntimeStarted,
      isPausedBluetoothOff = isPausedBluetoothOff,
      isCentralOnlyDegraded = centralOnly,
      powerDecision = currentPowerDecision,
      systemState = sys,
      advertiserState = advState,
      scannerState = scanState,
      discoveredPeerCount = peersCount,
      notificationVisibility = visibility,
      lastStopCause = lastStopCause,
    )
  }

  private fun toConnectionManagerStopReason(cause: BleRuntimeStopCause): BleConnectionManagerStopReason =
    when (cause) {
      BleRuntimeStopCause.USER_STOP -> BleConnectionManagerStopReason.USER_STOP
      BleRuntimeStopCause.SERVICE_DESTROYED_UNEXPECTED,
      BleRuntimeStopCause.PROMOTION_FAILED,
      -> BleConnectionManagerStopReason.RUNTIME_STOPPED
      BleRuntimeStopCause.PERMISSION_REVOKED -> BleConnectionManagerStopReason.PERMISSION_REVOKED
      BleRuntimeStopCause.SHUTDOWN -> BleConnectionManagerStopReason.SHUTDOWN
    }

  companion object {
    const val DEFAULT_PEER_PRUNE_INTERVAL_MS = 60_000L
  }
}
