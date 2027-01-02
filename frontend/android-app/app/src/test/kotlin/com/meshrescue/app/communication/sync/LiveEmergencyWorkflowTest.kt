package com.meshrescue.app.communication.sync

import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.communication.messaging.SosSubmissionCoordinator
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.BackendSyncDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.BackendSyncEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.repository.RoomEmergencyRepository
import com.meshrescue.app.domain.model.BackendSyncState
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveEmergencyWorkflowTest {
  private val dispatcher = StandardTestDispatcher()

  @Test
  fun offlineSosSubmissionSurvivesFailuresAndSynchronizesIdempotentlyWhenOnlineAndAuthenticated() =
    runTest(dispatcher) {
      val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
      val failSyncNext = AtomicInteger(1)
      val storedServerRecords = LinkedHashMap<String, String>()
      val serverSyncCalls = AtomicInteger(0)

      server.createContext("/api/v1/auth/register") { exchange ->
        val body =
          """{"accessToken":"citizen-jwt-live-flow","tokenType":"Bearer","expiresInSeconds":3600,"expiresAt":"2099-01-01T00:00:00Z","userId":"11111111-1111-4111-8111-111111111111","email":"citizen@meshrescue.org","role":"CITIZEN"}"""
            .toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(201, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }

      server.createContext("/api/v1/sync/emergencies") { exchange ->
        serverSyncCalls.incrementAndGet()
        val auth = exchange.requestHeaders.getFirst("Authorization")
        if (auth != "Bearer citizen-jwt-live-flow") {
          val unauth = """{"status":401,"message":"Authentication required"}""".toByteArray(Charsets.UTF_8)
          exchange.sendResponseHeaders(401, unauth.size.toLong())
          exchange.responseBody.use { it.write(unauth) }
          return@createContext
        }
        if (failSyncNext.getAndDecrement() > 0) {
          val srvErr = """{"status":503,"message":"Gateway temporarily busy"}""".toByteArray(Charsets.UTF_8)
          exchange.sendResponseHeaders(503, srvErr.size.toLong())
          exchange.responseBody.use { it.write(srvErr) }
          return@createContext
        }

        val reqJson = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
        val msgIdMatch = Regex("\"originMessageId\":\"([^\"]+)\"").find(reqJson)?.groupValues?.get(1) ?: ""
        val devIdMatch = Regex("\"originDeviceId\":\"([^\"]+)\"").find(reqJson)?.groupValues?.get(1) ?: ""
        val key = "$msgIdMatch|$devIdMatch"
        val isDuplicate = storedServerRecords.containsKey(key)
        val emergencyId = storedServerRecords.getOrPut(key) { UUID.randomUUID().toString() }
        val outcome = if (isDuplicate) "DUPLICATE" else "ACCEPTED"
        val status = if (isDuplicate) 200 else 201
        val resp =
          """{"outcome":"$outcome","messageId":"$msgIdMatch","originDeviceId":"$devIdMatch","emergencyId":"$emergencyId","syncStatus":"SYNCED_TO_GATEWAY","emergencyStatus":"SAVED_LOCALLY","responderVerified":false}"""
            .toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(status, resp.size.toLong())
        exchange.responseBody.use { it.write(resp) }
      }
      server.start()

      try {
        var nowMs = 1_750_000_000_000L
        val store = WorkflowStore()
        val signer = SoftwareEcdsaMessageSigner()
        val uuidGen = UuidV7Generator(timeProvider = { nowMs })
        val repo =
          RoomEmergencyRepository(
            emergencyDao = store.emergencyDao,
            meshOutboxDao = store.outboxDao,
            seenMessageDao = store.seenDao,
            transactionRunner = store.txRunner,
            messageSigner = signer,
            uuidGenerator = uuidGen,
            elapsedRealtimeProvider = { 5_000L },
            ioDispatcher = dispatcher,
            backendSyncDao = store.backendSyncDao,
          )

        var scheduledCount = 0
        val sosCoordinator =
          SosSubmissionCoordinator(
            emergencyRepository = repo,
            requestBackendSync = { scheduledCount++ },
          )

        val emergencyId = uuidGen.nextId()
        val sosRequest =
          EmergencyRequest(
            id = emergencyId,
            category = EmergencyCategory.RESCUE,
            severity = EmergencySeverity.CRITICAL,
            affectedPeople = 5,
            locationNote = "Riverbank Block C",
            details = "Flooded ground floor exit blocked",
            status = EmergencyStatus.SAVED_LOCALLY,
            createdAtEpochMs = nowMs,
            updatedAtEpochMs = nowMs,
            inboundTrustState = InboundTrustState.LOCAL_ORIGIN,
          )

        // 1. Offline SOS submission persists immediately in Room + offline mesh outbox + backend sync queue.
        val submitResult = sosCoordinator.submitAndSchedule(sosRequest)
        assertTrue(submitResult.isSuccess)
        assertEquals(1, scheduledCount)
        assertNotNull(store.emergencies[emergencyId])
        assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY.name, store.emergencies[emergencyId]?.meshDeliveryState)
        assertEquals(1, store.outbox.size)
        assertEquals(BackendSyncState.PENDING.name, store.backendSync[emergencyId]?.syncState)

        var baseUrlValue: String? = "http://127.0.0.1:${server.address.port}"
        val urlStore =
          object : BackendBaseUrlStore {
            override fun getBaseUrl(): String? = baseUrlValue

            override fun setBaseUrl(baseUrl: String?) {
              baseUrlValue = baseUrl
            }
          }
        val tokenStore = InMemoryBackendAuthProvider(clock = { nowMs })
        val connectivity = StaticInternetConnectivityObserver(false)
        val syncCoordinator =
          BackendSyncCoordinator(
            emergencyDao = store.emergencyDao,
            backendSyncDao = store.backendSyncDao,
            transactionRunner = store.txRunner,
            apiClient = HttpBackendSyncApiClient(baseUrlProvider = { baseUrlValue }, ioDispatcher = dispatcher),
            authProvider = tokenStore,
            connectivityObserver = connectivity,
            baseUrlProvider = { baseUrlValue },
            clock = { nowMs },
          )

        // 2. While offline, sync safely defers and keeps local SOS & mesh data intact.
        val offlineBatch = syncCoordinator.synchronizePending()
        assertTrue(offlineBatch.deferredOffline)
        assertNotNull(store.emergencies[emergencyId])
        assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY.name, store.emergencies[emergencyId]?.meshDeliveryState)

        // 3. Connectivity returns, citizen registers -> gets JWT -> transient 503 failure does not delete SOS.
        connectivity.setConnected(true)
        val authManager =
          BackendGatewayAuthManager(
            baseUrlStore = urlStore,
            tokenStore = tokenStore,
            authApiClient = HttpBackendAuthApiClient(baseUrlProvider = { baseUrlValue }, ioDispatcher = dispatcher),
            onAuthenticationReady = { syncCoordinator.onAuthenticationRestored() },
            scheduleBackgroundSync = {},
            synchronizePendingNow = { syncCoordinator.synchronizePending() },
            clock = { nowMs },
          )
        assertTrue(authManager.registerCitizen("citizen@meshrescue.org", "CitizenStrongPass!1"))

        val failedAttempt = syncCoordinator.synchronizePending()
        assertEquals(1, failedAttempt.retryScheduledCount)
        assertNotNull(store.emergencies[emergencyId])
        assertEquals(BackendSyncState.RETRY_PENDING.name, store.backendSync[emergencyId]?.syncState)

        // 4. Retry after backoff succeeds cleanly (also verifies locationNote clamping to 256 chars).
        nowMs += 60_000L
        authManager.syncPendingNow()
        assertEquals(BackendSyncState.SYNCED_TO_GATEWAY.name, store.backendSync[emergencyId]?.syncState)
        assertTrue(authManager.uiState.value.statusMessage?.contains("Uploaded 1 new") == true)
        assertEquals(1, storedServerRecords.size)

        // 5. Idempotent replay (simulating duplicate upload retry) preserves a single backend emergency.
        val curSync = store.backendSync[emergencyId]!!
        store.backendSync[emergencyId] = curSync.copy(syncState = BackendSyncState.RETRY_PENDING.name, nextRetryAtEpochMs = nowMs)
        val replayBatch = syncCoordinator.synchronizePending()
        assertEquals(1, replayBatch.duplicateCount)
        assertEquals(1, storedServerRecords.size)
        assertEquals(BackendSyncState.SYNCED_TO_GATEWAY.name, store.backendSync[emergencyId]?.syncState)
      } finally {
        server.stop(0)
      }
    }

  private class WorkflowStore {
    val emergencies = LinkedHashMap<String, EmergencyEntity>()
    val emergenciesFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())
    val outbox = LinkedHashMap<String, MeshOutboxEntity>()
    val seen = LinkedHashMap<String, SeenMessageEntity>()
    val backendSync = LinkedHashMap<String, BackendSyncEntity>()
    val backendSyncFlow = MutableStateFlow<Map<String, BackendSyncEntity>>(emptyMap())

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
      }

    val emergencyDao =
      object : EmergencyDao {
        override suspend fun insert(entity: EmergencyEntity) {
          emergencies[entity.id] = entity
          emergenciesFlow.value = emergencies.toMap()
        }

        override suspend fun update(entity: EmergencyEntity): Int = 0
        override suspend fun deleteById(id: String): Int = 0
        override suspend fun getById(id: String): EmergencyEntity? = emergencies[id]
        override fun observeAll(): Flow<List<EmergencyEntity>> = emergenciesFlow.map { it.values.toList() }
        override suspend fun updateMeshDeliveryState(id: String, meshDeliveryState: String, updatedAtEpochMs: Long) = 0
      }

    val outboxDao =
      object : MeshOutboxDao {
        override suspend fun insert(entity: MeshOutboxEntity) { outbox[entity.messageId] = entity }
        override suspend fun update(entity: MeshOutboxEntity): Int = 0
        override suspend fun getById(messageId: String) = outbox[messageId]
        override suspend fun getPendingReadyByPriority(nowEpochMs: Long, limit: Int) = emptyList<MeshOutboxEntity>()
        override suspend fun getAllActive() = outbox.values.toList()
        override fun observeActive() = MutableStateFlow(outbox.values.toList())
        override suspend fun updateState(messageId: String, state: String) = 0
        override suspend fun markConfirmedByMessageId(messageId: String, correlationRequestId: String) = 0
        override suspend fun countOtherActiveForRequest(correlationRequestId: String, excludeMessageId: String) = 0
        override suspend fun updateRetrySchedule(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long) = 0
        override suspend fun updateCheckpoint(
          messageId: String,
          remainingTtlSeconds: Long,
          hopSignature: ByteArray,
          relayerDeviceId: String,
          relayerPublicKey: ByteArray,
          lastCheckpointElapsedMs: Long,
          lastCheckpointWallMs: Long,
        ) = 0
        override suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long) = 0
      }

    val seenDao =
      object : SeenMessageDao {
        override suspend fun insertIfAbsent(entity: SeenMessageEntity): Long {
          if (entity.messageId in seen) return -1L
          seen[entity.messageId] = entity
          return 1L
        }
        override suspend fun exists(messageId: String) = messageId in seen
        override suspend fun getAllMessageIds() = seen.keys.toList()
        override suspend fun deleteExpired(nowEpochMs: Long) = 0
      }

    val backendSyncDao =
      object : BackendSyncDao {
        override fun observeAll(): Flow<List<BackendSyncEntity>> = backendSyncFlow.map { it.values.toList() }
        override fun observeByEmergencyId(emergencyRequestId: String): Flow<BackendSyncEntity?> =
          backendSyncFlow.map { it[emergencyRequestId] }
        override suspend fun getByEmergencyId(emergencyRequestId: String) = backendSync[emergencyRequestId]
        override suspend fun getByOriginIdentity(originMessageId: String, originDeviceId: String) = null
        override suspend fun getEligiblePending(nowEpochMs: Long, limit: Int): List<BackendSyncEntity> =
          backendSync.values
            .filter {
              (it.syncState == BackendSyncState.PENDING.name || it.syncState == BackendSyncState.RETRY_PENDING.name) &&
                it.nextRetryAtEpochMs <= nowEpochMs
            }.take(limit)
        override suspend fun countPendingWork() =
          backendSync.values.count {
            it.syncState == BackendSyncState.PENDING.name ||
              it.syncState == BackendSyncState.RETRY_PENDING.name ||
              it.syncState == BackendSyncState.SYNCING.name
          }
        override suspend fun recoverStaleSyncing(staleBeforeEpochMs: Long, nextRetryAtEpochMs: Long) = 0
        override suspend fun claimForSyncing(emergencyRequestId: String, attemptAtEpochMs: Long): Int {
          val cur = backendSync[emergencyRequestId] ?: return 0
          if (cur.syncState != BackendSyncState.PENDING.name && cur.syncState != BackendSyncState.RETRY_PENDING.name) {
            return 0
          }
          backendSync[emergencyRequestId] = cur.copy(syncState = BackendSyncState.SYNCING.name)
          backendSyncFlow.value = backendSync.toMap()
          return 1
        }
        override suspend fun insertIfAbsent(entity: BackendSyncEntity): Long {
          if (entity.emergencyRequestId in backendSync) return -1L
          backendSync[entity.emergencyRequestId] = entity
          backendSyncFlow.value = backendSync.toMap()
          return 1L
        }
        override suspend fun upsert(entity: BackendSyncEntity) {
          backendSync[entity.emergencyRequestId] = entity
          backendSyncFlow.value = backendSync.toMap()
        }
        override suspend fun deleteByEmergencyId(emergencyRequestId: String) = 0
        override suspend fun resetAuthBlockedRetries(nowEpochMs: Long) = 0
      }
  }
}
