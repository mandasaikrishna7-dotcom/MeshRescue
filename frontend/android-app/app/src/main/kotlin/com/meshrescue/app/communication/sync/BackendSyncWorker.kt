package com.meshrescue.app.communication.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.meshrescue.app.meshRescueContainer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * WorkManager worker draining eligible pending backend emergency sync records, citizen status
 * refreshes, and offline volunteer assignment updates whenever internet connectivity is satisfied.
 */
class BackendSyncWorker(
  appContext: Context,
  workerParams: WorkerParameters,
  private val coordinatorOverride: BackendSyncCoordinator? = null,
  private val assignmentCoordinatorOverride: BackendAssignmentSyncCoordinator? = null,
) : CoroutineWorker(appContext, workerParams) {

  constructor(appContext: Context, workerParams: WorkerParameters) : this(
    appContext = appContext,
    workerParams = workerParams,
    coordinatorOverride = null,
    assignmentCoordinatorOverride = null,
  )

  override suspend fun doWork(): Result =
    try {
      val container =
        if (coordinatorOverride == null || assignmentCoordinatorOverride == null) {
          applicationContext.meshRescueContainer()
        } else {
          null
        }
      val coordinator = coordinatorOverride ?: container!!.backendSyncCoordinator
      val assignmentCoordinator = assignmentCoordinatorOverride ?: container?.backendAssignmentSyncCoordinator

      var batchResult = coordinator.synchronizePending()
      var batches = 1
      while (batches < MAX_BATCHES_PER_WORK &&
        !batchResult.deferredOffline &&
        !batchResult.requiresWorkManagerRetry &&
        batchResult.authRequiredCount == 0 &&
        batchResult.attemptedCount > 0 &&
        coordinator.hasPendingWork()
      ) {
        batchResult = coordinator.synchronizePending()
        batches++
      }

      coordinator.refreshCitizenSyncedStatuses()
      assignmentCoordinator?.syncPendingResponses()
      assignmentCoordinator?.refreshAssignedMissions()

      val hasPendingResponses = assignmentCoordinator?.hasPendingResponses() == true
      when {
        batchResult.deferredOffline || batchResult.requiresWorkManagerRetry || hasPendingResponses ->
          Result.retry()
        else -> Result.success()
      }
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      Result.retry()
    }

  companion object {
    private const val MAX_BATCHES_PER_WORK = 10
  }
}

class BackendSyncScheduler(
  private val context: Context,
) {
  fun scheduleSync() {
    val constraints =
      Constraints
        .Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    val request =
      OneTimeWorkRequestBuilder<BackendSyncWorker>()
        .setConstraints(constraints)
        .setBackoffCriteria(
          BackoffPolicy.EXPONENTIAL,
          DEFAULT_WORKMANAGER_BACKOFF_SECONDS,
          TimeUnit.SECONDS,
        ).build()

    WorkManager
      .getInstance(context.applicationContext)
      .enqueueUniqueWork(
        UNIQUE_SYNC_WORK_NAME,
        ExistingWorkPolicy.KEEP,
        request,
      )
  }

  companion object {
    const val UNIQUE_SYNC_WORK_NAME = "meshrescue_backend_emergency_sync"
    private const val DEFAULT_WORKMANAGER_BACKOFF_SECONDS = 30L
  }
}
