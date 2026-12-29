package com.meshrescue.app.communication.messaging

import com.meshrescue.app.communication.bluetooth.BleAdPowerTier
import com.meshrescue.app.communication.bluetooth.BleAdvertiseRequest
import com.meshrescue.app.communication.bluetooth.BleForegroundServiceEligibility
import com.meshrescue.app.communication.bluetooth.BleForegroundServicePolicy
import com.meshrescue.app.communication.bluetooth.BleInventorySyncAdapter
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleRuntimeDesiredMode
import com.meshrescue.app.communication.bluetooth.BleServiceController
import com.meshrescue.app.communication.bluetooth.BleServiceStatus
import com.meshrescue.app.communication.bluetooth.BleSystemStateObserver
import com.meshrescue.app.communication.wifi.WifiDirectLifecycleState
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Reconstructs legacy `0x21` BLE advertisement summary metadata from authoritative persisted
 * `mesh_outbox` rows without exposing emergency contents, locations, signatures, or keys.
 */
object BleOutboxSummaryBuilder {
  fun fromActiveMessages(
    activeMessages: List<MeshOutboxRecord>,
    wifiDirectReady: Boolean = false,
    powerTier: BleAdPowerTier = BleAdPowerTier.PASSIVE_STANDBY,
  ): BleAdvertiseRequest {
    val hasCritical = activeMessages.any { it.priority == MessagePriority.CRITICAL }
    val hasPendingRelay = activeMessages.isNotEmpty()
    val queueBucket = minOf(15, activeMessages.size)
    val digest32 = BleInventorySyncAdapter.computeInventoryDigest32(activeMessages.map { it.messageId })
    return BleAdvertiseRequest(
      hasCritical = hasCritical,
      hasPendingRelay = hasPendingRelay,
      inventoryDigest32 = digest32,
      wifiDirectReady = wifiDirectReady,
      powerTier = powerTier,
      queueCountBucket = queueBucket,
    )
  }
}

/**
 * Single production entry point connecting Citizen SOS persistence (`RoomEmergencyRepository` +
 * durable `mesh_outbox` + `MeshRouter`) with independent BLE and Wi-Fi Direct runtimes without
 * bypassing security boundaries, creating duplicate services, or fabricating delivery status.
 */
class SosSubmissionCoordinator(
  private val emergencyRepository: EmergencyRepository,
  private val meshQueueRepository: MeshQueueRepository? = null,
  private val schedulingScope: CoroutineScope? = null,
  private val onAdvertiseSummaryUpdated: (hasCritical: Boolean, hasPendingRelay: Boolean, queueBucket: Int, digest32: Int) -> Unit = { _, _, _, _ -> },
  private val tryStartUrgentBleService: () -> Unit = {},
  private val isBleRuntimeActive: () -> Boolean = { false },
  private val refreshBleRuntime: () -> Unit = {},
  private val requestWifiDirectSync: (isCritical: Boolean) -> Unit = {},
  private val requestBackendSync: () -> Unit = {},
) {
  /**
   * Atomically persists [request] locally + signs/enqueues its origin emergency envelope in Room
   * (`emergency_requests`, `mesh_outbox`, `seen_messages`), then schedules independent BLE /
   * Wi-Fi Direct transports without failing local persistence if radios/permissions are absent.
   */
  suspend fun submitAndSchedule(request: EmergencyRequest): Result<EmergencyRequest> {
    val existing = emergencyRepository.getRequestById(request.id)
    if (existing != null) {
      scheduleTransportDispatch(existing)
      return Result.success(existing)
    }
    val saveResult = emergencyRepository.saveRequest(request)
    if (saveResult.isFailure) {
      return Result.failure(
        saveResult.exceptionOrNull() ?: IllegalStateException("Failed to save emergency request"),
      )
    }
    val persisted = emergencyRepository.getRequestById(request.id) ?: request
    scheduleTransportDispatch(persisted)
    return Result.success(persisted)
  }

  private suspend fun scheduleTransportDispatch(request: EmergencyRequest) {
    val scope = schedulingScope
    if (scope != null) {
      scope.launch {
        onEmergencyQueued(request)
      }
    } else {
      onEmergencyQueued(request)
    }
  }

  /**
   * Refreshes outbound BLE advertisement metadata and notifies independent BLE and Wi-Fi Direct
   * runtimes after an emergency request has been safely persisted and queued. Never swallows
   * [CancellationException] and never fails offline submission if local radios are unavailable.
   */
  suspend fun onEmergencyQueued(request: EmergencyRequest) {
    try {
      val active = meshQueueRepository?.getAllActiveMessages().orEmpty()
      val summary = BleOutboxSummaryBuilder.fromActiveMessages(active)
      val hasCritical =
        summary.hasCritical ||
          (meshQueueRepository == null && request.severity == EmergencySeverity.CRITICAL)
      onAdvertiseSummaryUpdated(
        hasCritical,
        summary.hasPendingRelay,
        summary.queueCountBucket,
        summary.inventoryDigest32,
      )
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      onAdvertiseSummaryUpdated(false, false, 0, 0)
    }

    if (request.severity == EmergencySeverity.CRITICAL) {
      runNonFatalSync { tryStartUrgentBleService() }
    }
    if (runNonFatalSyncWithResult { isBleRuntimeActive() } == true) {
      runNonFatalSync { refreshBleRuntime() }
    }
    runNonFatalSync { requestWifiDirectSync(request.severity == EmergencySeverity.CRITICAL) }
    runNonFatalSync { requestBackendSync() }
  }

  private inline fun runNonFatalSync(block: () -> Unit) {
    try {
      block()
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      // Transport / permission unavailability is isolated from offline SOS persistence.
    }
  }

  private inline fun <T> runNonFatalSyncWithResult(block: () -> T): T? =
    try {
      block()
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      null
    }

  companion object {
    fun createAndroid(
      emergencyRepository: EmergencyRepository,
      meshQueueRepository: MeshQueueRepository,
      schedulingScope: CoroutineScope,
      bleSystemStateObserver: BleSystemStateObserver,
      bleServiceController: BleServiceController,
      bleRuntimeController: BleRuntimeController,
      bleConnectionManager: com.meshrescue.app.communication.bluetooth.BleConnectionManager,
      wifiDirectManager: WifiDirectManager,
      updateCachedAdvertiseSummary: (BleAdvertiseRequest) -> Unit,
      wifiDirectReadyProvider: () -> Boolean,
      requestBackendSync: () -> Unit = {},
    ): SosSubmissionCoordinator =
      SosSubmissionCoordinator(
        emergencyRepository = emergencyRepository,
        meshQueueRepository = meshQueueRepository,
        schedulingScope = schedulingScope,
        onAdvertiseSummaryUpdated = { hasCritical, hasPendingRelay, queueBucket, digest32 ->
          updateCachedAdvertiseSummary(
            BleAdvertiseRequest(
              hasCritical = hasCritical,
              hasPendingRelay = hasPendingRelay,
              inventoryDigest32 = digest32,
              wifiDirectReady = wifiDirectReadyProvider(),
              queueCountBucket = queueBucket,
            ),
          )
        },
        tryStartUrgentBleService = {
          val statusNow = bleServiceController.serviceStatus.value
          val alreadySosBurst =
            (statusNow is BleServiceStatus.Running && statusNow.mode == BleRuntimeDesiredMode.SOS_URGENT_BURST) ||
              (statusNow is BleServiceStatus.Starting && statusNow.mode == BleRuntimeDesiredMode.SOS_URGENT_BURST)
          if (!alreadySosBurst) {
            val sys = bleSystemStateObserver.refresh()
            val launchEligibility = BleForegroundServicePolicy.evaluateLaunch(sys.permissionStatus, isAppInForeground = true)
            if (launchEligibility is BleForegroundServiceEligibility.Eligible) {
              bleServiceController.startFromUserAction(
                mode = BleRuntimeDesiredMode.SOS_URGENT_BURST,
                isAppInForeground = true,
              )
            }
          }
        },
        isBleRuntimeActive = { bleRuntimeController.state.value.isRuntimeStarted },
        refreshBleRuntime = {
          bleRuntimeController.refreshSystemState()
          bleConnectionManager.requestReconcile()
        },
        requestWifiDirectSync = { isCritical ->
          wifiDirectManager.requestSyncNow()
          if (isCritical && wifiDirectManager.state.value.lifecycleState == WifiDirectLifecycleState.STOPPED) {
            wifiDirectManager.start(startDiscoveryIfReady = true)
          }
        },
        requestBackendSync = requestBackendSync,
      )
  }
}
