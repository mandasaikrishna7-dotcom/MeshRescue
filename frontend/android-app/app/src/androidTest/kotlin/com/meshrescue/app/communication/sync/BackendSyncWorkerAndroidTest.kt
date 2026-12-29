package com.meshrescue.app.communication.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.meshrescue.app.data.local.dao.BackendSyncDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.BackendSyncEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackendSyncWorkerAndroidTest {

  @Test
  fun backendSyncWorker_returnsSuccessWhenNothingPending() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val emptyCoordinator =
      BackendSyncCoordinator(
        emergencyDao =
          object : EmergencyDao {
            override suspend fun insert(entity: EmergencyEntity) = Unit
            override suspend fun update(entity: EmergencyEntity) = 0
            override suspend fun deleteById(id: String) = 0
            override suspend fun getById(id: String): EmergencyEntity? = null
            override fun observeAll(): Flow<List<EmergencyEntity>> = MutableStateFlow(emptyList())
            override suspend fun updateMeshDeliveryState(id: String, meshDeliveryState: String, updatedAtEpochMs: Long) = 0
          },
        backendSyncDao =
          object : BackendSyncDao {
            override fun observeAll(): Flow<List<BackendSyncEntity>> = MutableStateFlow(emptyList())
            override fun observeByEmergencyId(emergencyRequestId: String): Flow<BackendSyncEntity?> = MutableStateFlow(null)
            override suspend fun getByEmergencyId(emergencyRequestId: String): BackendSyncEntity? = null
            override suspend fun getByOriginIdentity(originMessageId: String, originDeviceId: String): BackendSyncEntity? = null
            override suspend fun getEligiblePending(nowEpochMs: Long, limit: Int) = emptyList<BackendSyncEntity>()
            override suspend fun countPendingWork() = 0
            override suspend fun recoverStaleSyncing(staleBeforeEpochMs: Long, nextRetryAtEpochMs: Long) = 0
            override suspend fun claimForSyncing(emergencyRequestId: String, attemptAtEpochMs: Long) = 0
            override suspend fun insertIfAbsent(entity: BackendSyncEntity) = 1L
            override suspend fun upsert(entity: BackendSyncEntity) = Unit
            override suspend fun deleteByEmergencyId(emergencyRequestId: String) = 0
            override suspend fun resetAuthBlockedRetries(nowEpochMs: Long) = 0
          },
        transactionRunner =
          object : DatabaseTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
          },
        apiClient =
          object : BackendSyncApiClient {
            override suspend fun synchronizeEmergency(request: BackendEmergencySyncRequestDto, bearerToken: String) =
              BackendSyncApiResult.TransientFailure(503, "unused")
            override suspend fun getSyncStatus(originMessageId: String, bearerToken: String) =
              BackendSyncStatusResult.NotFound
          },
        authProvider = InMemoryBackendAuthProvider(null),
        connectivityObserver = StaticInternetConnectivityObserver(false),
        baseUrlProvider = { null },
      )

    val worker =
      TestListenableWorkerBuilder<BackendSyncWorker>(context)
        .setWorkerFactory(
          object : androidx.work.WorkerFactory() {
            override fun createWorker(
              appContext: Context,
              workerClassName: String,
              workerParameters: androidx.work.WorkerParameters,
            ): ListenableWorker =
              BackendSyncWorker(appContext, workerParameters, emptyCoordinator)
          },
        ).build()

    val result = worker.doWork()
    assertEquals(ListenableWorker.Result.success(), result)
  }

  @Test
  fun keystoreAuthTokenStore_encryptsPersistsDetectsExpiryAndClears() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    var currentMs = 1_000_000L
    val store =
      AndroidKeystoreAuthTokenStore(
        context = context,
        prefsName = "test_meshrescue_auth_prefs",
        keyAlias = "test_meshrescue_auth_key_v1",
        clock = { currentMs },
      )
    store.clearToken()

    assertEquals(BackendAuthState.Missing(), store.getValidBearerToken())

    store.saveToken(
      bearerToken = "jwt-token-sample",
      expiresAtEpochMs = 1_060_000L,
      accountEmail = "citizen@meshrescue.org",
      accountRole = "CITIZEN",
    )

    val validState = store.getValidBearerToken() as BackendAuthState.Authenticated
    assertEquals("jwt-token-sample", validState.bearerToken)
    assertEquals("citizen@meshrescue.org", store.getAccountEmail())
    assertEquals("CITIZEN", store.getAccountRole())

    currentMs = 1_060_000L
    assertEquals(BackendAuthState.Expired(1_060_000L), store.getValidBearerToken())

    store.clearToken()
    assertEquals(BackendAuthState.Missing(), store.getValidBearerToken())
    assertEquals(null, store.getAccountEmail())
  }
}
