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
 * WorkManager worker draining eligible pending backend emergency sync records whenever internet
 * connectivity is satisfied. Survives process restarts without touching offline mesh queues.
 */
class BackendSyncWorker(
  appContext: Context,
  workerParams: WorkerParameters,
  private val coordinatorOverride: BackendSyncCoordinator? = null,
) : CoroutineWorker(appContext, workerParams) {

  constructor(appContext: Context, workerParams: WorkerParameters) : this(
    appContext = appContext,
    workerParams = workerParams,
    coordinatorOverride = null,
  )

  override suspend fun doWork(): Result =
    try {
      val coordinator =
        coordinatorOverride ?: applicationContext.meshRescueContainer().backendSyncCoordinator
      val batchResult = coordinator.synchronizePending()
      when {
        batchResult.deferredOffline || batchResult.requiresWorkManagerRetry -> Result.retry()
        else -> Result.success()
      }
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      Result.retry()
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
