package com.meshrescue.app.communication.sync

import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackendSyncCoordinatorTest {
  private val dispatcher = UnconfinedTestDispatcher()

  private class InMemorySyncStore {
    val emergencies = linkedMapOf<String, EmergencyEntity>()
    val outbox = linkedMapOf<String, MeshOutboxEntity>()
    val seen = linkedMapOf<String, SeenMessageEntity>()
    val backendSync = linkedMapOf<String, BackendSyncEntity>()

    private val emergencyFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())
    private val syncFlow = MutableStateFlow<Map<String, BackendSyncEntity>>(emptyMap())

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
          val eSnap = emergencies.toMap()
          val oSnap = outbox.toMap()
          val sSnap = seen.toMap()
          val bSnap = backendSync.toMap()
          return try {
            block()
          } catch (t: Throwable) {
            emergencies.clear(); emergencies.putAll(eSnap)
            outbox.clear(); outbox.putAll(oSnap)
            seen.clear(); seen.putAll(sSnap)
            backendSync.clear(); backendSync.putAll(bSnap)
            emergencyFlow.value = emergencies.toMap()
            syncFlow.value = backendSync.toMap()
            throw t
          }
        }
      }

    val emergencyDao =
      object : EmergencyDao {
        override suspend fun insert(entity: EmergencyEntity) {
          emergencies[entity.id] = entity
          emergencyFlow.value = emergencies.toMap()
        }

        override suspend fun update(entity: EmergencyEntity): Int {
          if (entity.id !in emergencies) return 0
          emergencies[entity.id] = entity
          emergencyFlow.value = emergencies.toMap()
          return 1
        }

        override suspend fun deleteById(id: String): Int {
          if (emergencies.remove(id) == null) return 0
          emergencyFlow.value = emergencies.toMap()
          return 1
        }

        override suspend fun getById(id: String): EmergencyEntity? = emergencies[id]

        override fun observeAll(): Flow<List<EmergencyEntity>> =
          emergencyFlow.map { m -> m.values.sortedByDescending { it.createdAtEpochMs } }

        override suspend fun updateMeshDeliveryState(
          id: String,
          meshDeliveryState: String,
          updatedAtEpochMs: Long,
        ): Int {
          val cur = emergencies[id] ?: return 0
          emergencies[id] = cur.copy(meshDeliveryState = meshDeliveryState, updatedAtEpochMs = updatedAtEpochMs)
          emergencyFlow.value = emergencies.toMap()
          return 1
        }
      }

    val outboxDao =
      object : MeshOutboxDao {
        override suspend fun insert(entity: MeshOutboxEntity) {
          outbox[entity.messageId] = entity
        }

        override suspend fun update(entity: MeshOutboxEntity): Int = 0
        override suspend fun getById(messageId: String): MeshOutboxEntity? = outbox[messageId]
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
        override fun observeAll(): Flow<List<BackendSyncEntity>> =
          syncFlow.map { m -> m.values.sortedByDescending { it.updatedAtEpochMs } }

        override fun observeByEmergencyId(emergencyRequestId: String): Flow<BackendSyncEntity?> =
          syncFlow.map { m -> m[emergencyRequestId] }

        override suspend fun getByEmergencyId(emergencyRequestId: String): BackendSyncEntity? =
          backendSync[emergencyRequestId]

        override suspend fun getByOriginIdentity(
          originMessageId: String,
          originDeviceId: String,
        ): BackendSyncEntity? =
          backendSync.values.firstOrNull {
            it.originMessageId == originMessageId && it.originDeviceId == originDeviceId
          }

        override suspend fun getEligiblePending(nowEpochMs: Long, limit: Int): List<BackendSyncEntity> =
          backendSync.values
            .filter {
              (it.syncState == BackendSyncState.PENDING.name ||
                it.syncState == BackendSyncState.RETRY_PENDING.name) &&
                it.nextRetryAtEpochMs <= nowEpochMs
            }.sortedBy { it.updatedAtEpochMs }
            .take(limit)

        override suspend fun countPendingWork(): Int =
          backendSync.values.count {
            it.syncState == BackendSyncState.PENDING.name ||
              it.syncState == BackendSyncState.RETRY_PENDING.name ||
              it.syncState == BackendSyncState.SYNCING.name
          }

        override suspend fun recoverStaleSyncing(
          staleBeforeEpochMs: Long,
          nextRetryAtEpochMs: Long,
        ): Int =
          synchronized(this) {
            var recovered = 0
            for ((id, cur) in backendSync.toMap()) {
              if (cur.syncState == BackendSyncState.SYNCING.name && cur.updatedAtEpochMs <= staleBeforeEpochMs) {
                backendSync[id] =
                  cur.copy(
                    syncState = BackendSyncState.RETRY_PENDING.name,
                    nextRetryAtEpochMs = nextRetryAtEpochMs,
                    updatedAtEpochMs = nextRetryAtEpochMs,
                  )
                recovered++
              }
            }
            if (recovered > 0) syncFlow.value = backendSync.toMap()
            recovered
          }

        override suspend fun claimForSyncing(
          emergencyRequestId: String,
          attemptAtEpochMs: Long,
        ): Int =
          synchronized(this) {
            val cur = backendSync[emergencyRequestId] ?: return@synchronized 0
            if (cur.syncState != BackendSyncState.PENDING.name &&
              cur.syncState != BackendSyncState.RETRY_PENDING.name
            ) {
              return@synchronized 0
            }
            backendSync[emergencyRequestId] =
              cur.copy(
                syncState = BackendSyncState.SYNCING.name,
                lastAttemptAtEpochMs = attemptAtEpochMs,
                updatedAtEpochMs = attemptAtEpochMs,
              )
            syncFlow.value = backendSync.toMap()
            1
          }

        override suspend fun insertIfAbsent(entity: BackendSyncEntity): Long {
          if (entity.emergencyRequestId in backendSync) return -1L
          if (backendSync.values.any {
              it.originMessageId == entity.originMessageId && it.originDeviceId == entity.originDeviceId
            }
          ) {
            return -1L
          }
          backendSync[entity.emergencyRequestId] = entity
          syncFlow.value = backendSync.toMap()
          return 1L
        }

        override suspend fun upsert(entity: BackendSyncEntity) {
          backendSync[entity.emergencyRequestId] = entity
          syncFlow.value = backendSync.toMap()
        }

        override suspend fun deleteByEmergencyId(emergencyRequestId: String): Int {
          if (backendSync.remove(emergencyRequestId) == null) return 0
          syncFlow.value = backendSync.toMap()
          return 1
        }

        override suspend fun resetAuthBlockedRetries(nowEpochMs: Long): Int =
          synchronized(this) {
            var count = 0
            for ((id, cur) in backendSync.toMap()) {
              if (cur.syncState == BackendSyncState.RETRY_PENDING.name &&
                (cur.lastHttpStatus == 401 || cur.lastHttpStatus == 403)
              ) {
                backendSync[id] =
                  cur.copy(
                    nextRetryAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                  )
                count++
              }
            }
            if (count > 0) syncFlow.value = backendSync.toMap()
            count
          }
      }
  }

  private fun createEmergency(
    store: InMemorySyncStore,
    signer: SoftwareEcdsaMessageSigner,
    nowMs: Long,
  ): Pair<RoomEmergencyRepository, String> {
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
    return repo to uuidGen.nextId()
  }

  private fun sampleRequest(
    id: String,
    nowMs: Long,
  ): EmergencyRequest =
    EmergencyRequest(
      id = id,
      category = EmergencyCategory.MEDICAL,
      severity = EmergencySeverity.CRITICAL,
      affectedPeople = 2,
      locationNote = "Harbor Clinic",
      details = "Oxygen cylinder empty",
      status = EmergencyStatus.SAVED_LOCALLY,
      createdAtEpochMs = nowMs,
      updatedAtEpochMs = nowMs,
    )

  @Test
  fun offlineSaveAndUnavailableBackend_neverImpactSosOrMeshOutbox() = runTest(dispatcher) {
    val store = InMemorySyncStore()
    val signer = SoftwareEcdsaMessageSigner()
    val nowMs = 1_735_800_000_000L
    val (repo, reqId) = createEmergency(store, signer, nowMs)
    val offline = StaticInternetConnectivityObserver(connected = false)
    val coordinator =
      com.meshrescue.app.communication.messaging.SosSubmissionCoordinator(
        emergencyRepository = repo,
        schedulingScope = null,
        requestBackendSync = { throw IllegalStateException("Backend unavailable offline") },
      )

    val result = coordinator.submitAndSchedule(sampleRequest(reqId, nowMs))
    assertTrue(result.isSuccess)
    val persisted = repo.getRequestById(reqId)!!
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, persisted.meshDeliveryState)
    assertEquals(EmergencyStatus.SAVED_LOCALLY, persisted.status)
    assertEquals(BackendSyncState.PENDING, repo.getBackendSyncForRequest(reqId)!!.syncState)

    val apiClient =
      HttpBackendSyncApiClient(
        baseUrlProvider = { "http://127.0.0.1:9" },
        ioDispatcher = dispatcher,
      )
    val syncCoordinator =
      BackendSyncCoordinator(
        emergencyDao = store.emergencyDao,
        backendSyncDao = store.backendSyncDao,
        transactionRunner = store.txRunner,
        apiClient = apiClient,
        authProvider = InMemoryBackendAuthProvider("valid-token"),
        connectivityObserver = offline,
        baseUrlProvider = { "http://127.0.0.1:9" },
        clock = { nowMs },
      )
    val batch = syncCoordinator.synchronizePending()
    assertTrue(batch.deferredOffline)
    assertEquals(0, batch.attemptedCount)
    assertEquals(BackendSyncState.PENDING, repo.getBackendSyncForRequest(reqId)!!.syncState)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, repo.getRequestById(reqId)!!.meshDeliveryState)
  }

  @Test
  fun successfulSyncAndDuplicateRetry_preserveMeshDeliveryStateAndSignedPacket() = runTest(dispatcher) {
    val store = InMemorySyncStore()
    val signer = SoftwareEcdsaMessageSigner()
    val wall = AtomicLong(1_735_800_000_000L)
    val (repo, reqId) = createEmergency(store, signer, wall.get())
    assertTrue(repo.saveRequest(sampleRequest(reqId, wall.get())).isSuccess)

    val originMsgId = repo.getRequestById(reqId)!!.originMessageId
    val originalPacketBytes = store.outbox[originMsgId]!!.originPacketRawBytes.copyOf()
    val serverEmergencyId = UuidV7Generator().nextId()
    val calls = AtomicInteger(0)

    val server =
      HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/v1/sync/emergencies") { exchange ->
          val attempt = calls.incrementAndGet()
          val authHeader = exchange.requestHeaders.getFirst("Authorization")
          assertEquals("Bearer test-jwt-token", authHeader)
          val outcome = if (attempt == 1) "ACCEPTED" else "DUPLICATE"
          val status = if (attempt == 1) 201 else 200
          val body =
            """
            {
              "outcome": "$outcome",
              "messageId": "$originMsgId",
              "originDeviceId": "${signer.deviceId}",
              "emergencyId": "$serverEmergencyId",
              "syncStatus": "SYNCED_TO_GATEWAY",
              "emergencyStatus": "SAVED_LOCALLY",
              "responderVerified": false
            }
            """.trimIndent().toByteArray(Charsets.UTF_8)
          exchange.responseHeaders.add("Content-Type", "application/json")
          exchange.sendResponseHeaders(status, body.size.toLong())
          exchange.responseBody.use { it.write(body) }
        }
        start()
      }

    try {
      val baseUrl = "http://127.0.0.1:${server.address.port}"
      val syncCoordinator =
        BackendSyncCoordinator(
          emergencyDao = store.emergencyDao,
          backendSyncDao = store.backendSyncDao,
          transactionRunner = store.txRunner,
          apiClient = HttpBackendSyncApiClient(baseUrlProvider = { baseUrl }, ioDispatcher = dispatcher),
          authProvider = InMemoryBackendAuthProvider("test-jwt-token"),
          connectivityObserver = StaticInternetConnectivityObserver(true),
          baseUrlProvider = { baseUrl },
          clock = wall::get,
        )

      val firstBatch = syncCoordinator.synchronizePending()
      assertEquals(1, firstBatch.syncedCount)
      assertFalse(syncCoordinator.hasPendingWork())

      val syncRecord = repo.observeBackendSyncForRequest(reqId).first()!!
      assertEquals(BackendSyncState.SYNCED_TO_GATEWAY, syncRecord.syncState)
      assertEquals(serverEmergencyId, syncRecord.serverEmergencyId)
      assertEquals(serverEmergencyId, syncRecord.serverReceiptId)
      assertEquals(201, syncRecord.lastHttpStatus)
      // Critical invariants: mesh delivery state, status, and signed origin packet stay untouched.
      assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, repo.getRequestById(reqId)!!.meshDeliveryState)
      assertEquals(EmergencyStatus.SAVED_LOCALLY, repo.getRequestById(reqId)!!.status)
      assertArrayEquals(originalPacketBytes, store.outbox[originMsgId]!!.originPacketRawBytes)

      // Subsequent synchronizePending must NOT re-submit already synced record.
      assertEquals(0, syncCoordinator.synchronizePending().attemptedCount)

      // Simulate idempotent duplicate server response when a retry is explicitly re-queued.
      store.backendSyncDao.upsert(syncRecord.toEntityCopyForRetryTest())
      val dupBatch = syncCoordinator.synchronizePending()
      assertEquals(1, dupBatch.duplicateCount)
      assertEquals(2, calls.get())
      assertEquals(BackendSyncState.SYNCED_TO_GATEWAY, repo.getBackendSyncForRequest(reqId)!!.syncState)
      assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, repo.getRequestById(reqId)!!.meshDeliveryState)
    } finally {
      server.stop(0)
    }
  }

  private fun com.meshrescue.app.domain.model.BackendSyncRecord.toEntityCopyForRetryTest() =
    BackendSyncEntity(
      emergencyRequestId = emergencyRequestId,
      originMessageId = originMessageId,
      originDeviceId = originDeviceId,
      syncState = BackendSyncState.RETRY_PENDING.name,
      retryCount = retryCount,
      nextRetryAtEpochMs = 0L,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  @Test
  fun authFailures401And403AndMissingToken_preservePendingRecordsAndRecoverAfterAuth() = runTest(dispatcher) {
    val store = InMemorySyncStore()
    val signer = SoftwareEcdsaMessageSigner()
    val wall = AtomicLong(1_735_800_000_000L)
    val (repo, reqId) = createEmergency(store, signer, wall.get())
    assertTrue(repo.saveRequest(sampleRequest(reqId, wall.get())).isSuccess)

    val authProvider = InMemoryBackendAuthProvider(initialToken = null)
    val httpResponseStatus = AtomicInteger(401)
    val apiClient =
      object : BackendSyncApiClient {
        override suspend fun synchronizeEmergency(
          request: BackendEmergencySyncRequestDto,
          bearerToken: String,
        ): BackendSyncApiResult =
          when (val code = httpResponseStatus.get()) {
            401, 403 -> BackendSyncApiResult.AuthRequired(code, "AUTH_REQUIRED")
            else ->
              BackendSyncApiResult.Accepted(
                BackendEmergencySyncResponseDto(
                  outcome = "ACCEPTED",
                  messageId = request.originMessageId,
                  originDeviceId = request.originDeviceId,
                  emergencyId = "srv-123",
                  syncStatus = "SYNCED_TO_GATEWAY",
                  emergencyStatus = "SAVED_LOCALLY",
                  responderVerified = false,
                ),
                201,
              )
          }

        override suspend fun getSyncStatus(originMessageId: String, bearerToken: String) =
          BackendSyncStatusResult.NotFound
      }

    val coordinator =
      BackendSyncCoordinator(
        emergencyDao = store.emergencyDao,
        backendSyncDao = store.backendSyncDao,
        transactionRunner = store.txRunner,
        apiClient = apiClient,
        authProvider = authProvider,
        connectivityObserver = StaticInternetConnectivityObserver(true),
        baseUrlProvider = { "https://api.meshrescue.example" },
        clock = wall::get,
      )

    // 1. Missing token -> no HTTP call, preserves record as RETRY_PENDING with AUTH_REQUIRED
    val missingRes = coordinator.synchronizePending()
    assertEquals(0, missingRes.attemptedCount)
    assertEquals(1, missingRes.authRequiredCount)
    assertEquals(BackendSyncState.RETRY_PENDING, repo.getBackendSyncForRequest(reqId)!!.syncState)

    // 2. 401 and 403 from backend -> keeps pending without destroying emergency or marking PERMANENT_FAILURE
    wall.addAndGet(BackendSyncCoordinator.AUTH_RETRY_DELAY_MS + 1_000L)
    authProvider.setToken("expired-or-revoked")
    httpResponseStatus.set(403)
    val forbiddenRes = coordinator.synchronizePending()
    assertEquals(1, forbiddenRes.authRequiredCount)
    assertEquals(403, repo.getBackendSyncForRequest(reqId)!!.lastHttpStatus)
    assertEquals(BackendSyncState.RETRY_PENDING, repo.getBackendSyncForRequest(reqId)!!.syncState)

    // 3. Re-authenticated later -> succeeds cleanly
    wall.addAndGet(BackendSyncCoordinator.AUTH_RETRY_DELAY_MS + 1_000L)
    httpResponseStatus.set(201)
    assertEquals(1, coordinator.synchronizePending().syncedCount)
    assertEquals(BackendSyncState.SYNCED_TO_GATEWAY, repo.getBackendSyncForRequest(reqId)!!.syncState)
  }

  @Test
  fun rateLimit429_5xxBackoff_409Duplicate_and400PermanentFailure_behaveCorrectly() = runTest(dispatcher) {
    val store = InMemorySyncStore()
    val signer = SoftwareEcdsaMessageSigner()
    val wall = AtomicLong(1_735_800_000_000L)
    val (repo, req429) = createEmergency(store, signer, wall.get())
    val req409 = UuidV7Generator(timeProvider = wall::get).nextId()
    val req400 = UuidV7Generator(timeProvider = wall::get).nextId()

    assertTrue(repo.saveRequest(sampleRequest(req429, wall.get())).isSuccess)
    wall.addAndGet(10)
    assertTrue(repo.saveRequest(sampleRequest(req409, wall.get())).isSuccess)
    wall.addAndGet(10)
    assertTrue(repo.saveRequest(sampleRequest(req400, wall.get())).isSuccess)

    val fakeClient =
      object : BackendSyncApiClient {
        var modeForReq429: BackendSyncApiResult =
          BackendSyncApiResult.RateLimited(retryAfterSeconds = 120L, summary = "HTTP_429_RATE_LIMITED")

        override suspend fun synchronizeEmergency(
          request: BackendEmergencySyncRequestDto,
          bearerToken: String,
        ): BackendSyncApiResult {
          val matchingId = store.backendSync.values.first { it.originMessageId == request.originMessageId }.emergencyRequestId
          return when (matchingId) {
            req429 -> modeForReq429
            req409 -> BackendSyncApiResult.Conflict(409, "HTTP_409_CONFLICT", parsedResponse = null)
            req400 -> BackendSyncApiResult.PermanentRejected(400, "HTTP_400_PERMANENT_REJECTION")
            else -> error("unexpected")
          }
        }

        override suspend fun getSyncStatus(
          originMessageId: String,
          bearerToken: String,
        ): BackendSyncStatusResult =
          BackendSyncStatusResult.Found(
            BackendSyncStatusResponseDto(
              messageId = originMessageId,
              originDeviceId = signer.deviceId,
              syncStatus = "SYNCED_TO_GATEWAY",
              emergencyId = "existing-srv-409",
              emergencyStatus = "SAVED_LOCALLY",
              responderVerified = false,
            ),
            200,
          )
      }

    val coordinator =
      BackendSyncCoordinator(
        emergencyDao = store.emergencyDao,
        backendSyncDao = store.backendSyncDao,
        transactionRunner = store.txRunner,
        apiClient = fakeClient,
        authProvider = InMemoryBackendAuthProvider("valid-token"),
        connectivityObserver = StaticInternetConnectivityObserver(true),
        baseUrlProvider = { "https://api.meshrescue.example" },
        clock = wall::get,
        maxRetryAttempts = 3,
      )

    // 1. 429 on first item stops batch immediately and sets retryAfter >= 120s
    val res1 = coordinator.synchronizePending()
    assertTrue(res1.rateLimited)
    assertEquals(1, res1.attemptedCount)
    val sync429 = repo.getBackendSyncForRequest(req429)!!
    assertEquals(BackendSyncState.RETRY_PENDING, sync429.syncState)
    assertEquals(429, sync429.lastHttpStatus)
    assertTrue(sync429.nextRetryAtEpochMs >= wall.get() + 120_000L)

    // 2. Remaining two items: 409 resolves as DUPLICATE via status check; 400 becomes PERMANENT_FAILURE
    val res2 = coordinator.synchronizePending()
    assertEquals(1, res2.duplicateCount)
    assertEquals(1, res2.permanentFailureCount)
    assertEquals(BackendSyncState.SYNCED_TO_GATEWAY, repo.getBackendSyncForRequest(req409)!!.syncState)
    assertEquals("existing-srv-409", repo.getBackendSyncForRequest(req409)!!.serverReceiptId)
    assertEquals(BackendSyncState.PERMANENT_FAILURE, repo.getBackendSyncForRequest(req400)!!.syncState)
    assertEquals(400, repo.getBackendSyncForRequest(req400)!!.lastHttpStatus)

    // 3. 5xx retries with exponential backoff until maxRetryAttempts -> PERMANENT_FAILURE
    fakeClient.modeForReq429 = BackendSyncApiResult.TransientFailure(503, "HTTP_503_SERVER_ERROR")
    wall.addAndGet(130_000L)
    assertEquals(1, coordinator.synchronizePending().retryScheduledCount)
    assertEquals(2, repo.getBackendSyncForRequest(req429)!!.retryCount)

    wall.addAndGet(2_000_000L)
    assertEquals(1, coordinator.synchronizePending().permanentFailureCount)
    assertEquals(BackendSyncState.PERMANENT_FAILURE, repo.getBackendSyncForRequest(req429)!!.syncState)
  }

  @Test
  fun processRestartRecoversStaleSyncing_andConcurrentWorkersCannotDoubleSubmit() =
    runTest(StandardTestDispatcher()) {
      val store = InMemorySyncStore()
      val signer = SoftwareEcdsaMessageSigner()
      val wall = AtomicLong(1_735_800_000_000L)
      val (repo, reqId) = createEmergency(store, signer, wall.get())
      assertTrue(repo.saveRequest(sampleRequest(reqId, wall.get())).isSuccess)

      // Simulate crash leaving record stuck in SYNCING 2 minutes ago
      val staleEntity =
        store.backendSync[reqId]!!.copy(
          syncState = BackendSyncState.SYNCING.name,
          updatedAtEpochMs = wall.get() - 120_000L,
        )
      store.backendSyncDao.upsert(staleEntity)

      val gate = CompletableDeferred<Unit>()
      val postCount = AtomicInteger(0)
      val slowApi =
        object : BackendSyncApiClient {
          override suspend fun synchronizeEmergency(
            request: BackendEmergencySyncRequestDto,
            bearerToken: String,
          ): BackendSyncApiResult {
            postCount.incrementAndGet()
            gate.await()
            return BackendSyncApiResult.Accepted(
              BackendEmergencySyncResponseDto(
                outcome = "ACCEPTED",
                messageId = request.originMessageId,
                originDeviceId = request.originDeviceId,
                emergencyId = "srv-concurrent",
                syncStatus = "SYNCED_TO_GATEWAY",
                emergencyStatus = "SAVED_LOCALLY",
                responderVerified = false,
              ),
              201,
            )
          }

          override suspend fun getSyncStatus(originMessageId: String, bearerToken: String) =
            BackendSyncStatusResult.NotFound
        }

      val coordinator =
        BackendSyncCoordinator(
          emergencyDao = store.emergencyDao,
          backendSyncDao = store.backendSyncDao,
          transactionRunner = store.txRunner,
          apiClient = slowApi,
          authProvider = InMemoryBackendAuthProvider("valid-token"),
          connectivityObserver = StaticInternetConnectivityObserver(true),
          baseUrlProvider = { "https://api.meshrescue.example" },
          clock = wall::get,
        )

      val w1 = async { coordinator.synchronizePending() }
      val w2 = async { coordinator.synchronizePending() }
      testScheduler.runCurrent()
      gate.complete(Unit)
      val results = listOf(w1, w2).awaitAll()

      assertEquals(1, postCount.get())
      assertEquals(1, results.sumOf { it.syncedCount })
      assertEquals(BackendSyncState.SYNCED_TO_GATEWAY, repo.getBackendSyncForRequest(reqId)!!.syncState)
    }
}
