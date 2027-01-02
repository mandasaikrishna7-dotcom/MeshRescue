package com.meshrescue.app

import android.app.Application
import android.content.Context
import com.meshrescue.app.data.repository.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

class MeshRescueApplication : Application() {
  lateinit var appContainer: AppContainer
    private set

  private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  override fun onCreate() {
    super.onCreate()
    appContainer = AppContainer(this)
    appContainer.internetConnectivityObserver.startObserving()
    startupScope.launch {
      try {
        if (appContainer.backendSyncCoordinator.hasPendingWork() ||
          appContainer.backendAssignmentSyncCoordinator.hasPendingResponses()
        ) {
          appContainer.backendSyncScheduler.scheduleSync()
        }
      } catch (_: Exception) {
        // Offline / startup recovery failure never impacts local app operation.
      }
    }
    startupScope.launch {
      appContainer.internetConnectivityObserver.isConnected
        .drop(1)
        .filter { it }
        .collect {
          try {
            if (appContainer.backendSyncCoordinator.hasPendingWork() ||
              appContainer.backendAssignmentSyncCoordinator.hasPendingResponses()
            ) {
              appContainer.backendSyncScheduler.scheduleSync()
            }
          } catch (_: Exception) {
            // Connectivity observer fallback never interrupts local operation.
          }
        }
    }
  }
}

fun Context.meshRescueContainer(): AppContainer =
  (applicationContext as MeshRescueApplication).appContainer
