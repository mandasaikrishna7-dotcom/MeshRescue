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
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackendGatewayAuthManagerTest {
  private val dispatcher = StandardTestDispatcher()

  @Test
  fun loginRegisterAndHealth_roundTripAgainstHttpAuthEndpoints() =
    runTest(dispatcher) {
      val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext("/api/v1/health") { exchange ->
        val body =
          """{"status":"UP","service":"meshrescue-rescue-api","offlineFirstPrimary":true,"database":"UP","timestamp":"2026-12-29T18:00:00Z"}"""
            .toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      server.createContext("/api/v1/auth/login") { exchange ->
        val reqBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()
        if (reqBody.contains("GoodPass!2026")) {
          val ok =
            """{"accessToken":"jwt-login-ok","tokenType":"Bearer","expiresInSeconds":3600,"expiresAt":"2099-01-01T00:00:00Z","userId":"11111111-1111-4111-8111-111111111111","email":"citizen@meshrescue.org","role":"CITIZEN"}"""
              .toByteArray(Charsets.UTF_8)
          exchange.sendResponseHeaders(200, ok.size.toLong())
          exchange.responseBody.use { it.write(ok) }
        } else {
          val err =
            """{"status":401,"error":"Unauthorized","message":"Invalid email or password"}"""
              .toByteArray(Charsets.UTF_8)
          exchange.sendResponseHeaders(401, err.size.toLong())
          exchange.responseBody.use { it.write(err) }
        }
      }
      server.createContext("/api/v1/auth/register") { exchange ->
        val ok =
          """{"accessToken":"jwt-reg-ok","tokenType":"Bearer","expiresInSeconds":3600,"expiresAt":"2099-01-01T00:00:00Z","userId":"22222222-2222-4222-8222-222222222222","email":"new@meshrescue.org","role":"CITIZEN"}"""
            .toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(201, ok.size.toLong())
        exchange.responseBody.use { it.write(ok) }
      }
      server.start()

      try {
        var storedUrl: String? = null
        val urlStore =
          object : BackendBaseUrlStore {
            override fun getBaseUrl(): String? = storedUrl

            override fun setBaseUrl(baseUrl: String?) {
              storedUrl = baseUrl
            }
          }
        val tokenStore = InMemoryBackendAuthProvider()
        val authApiClient =
          HttpBackendAuthApiClient(
            baseUrlProvider = { storedUrl },
            ioDispatcher = dispatcher,
          )
        var readyCount = 0
        var scheduledCount = 0
        val manager =
          BackendGatewayAuthManager(
            baseUrlStore = urlStore,
            tokenStore = tokenStore,
            authApiClient = authApiClient,
            onAuthenticationReady = { readyCount++ },
            scheduleBackgroundSync = { scheduledCount++ },
          )

        assertFalse(manager.saveBaseUrl("ftp://invalid-host"))
        assertTrue(manager.saveBaseUrl("http://127.0.0.1:${server.address.port}/"))

        manager.checkHealth()
        assertEquals("UP (meshrescue-rescue-api · DB UP)", manager.uiState.value.healthSummary)

        assertFalse(manager.signIn("citizen@meshrescue.org", "WrongPass"))
        assertEquals("Invalid email or password", manager.uiState.value.errorMessage)
        assertEquals(BackendAuthState.Missing(), tokenStore.getValidBearerToken())

        assertTrue(manager.signIn("citizen@meshrescue.org", "GoodPass!2026"))
        val auth = tokenStore.getValidBearerToken() as BackendAuthState.Authenticated
        assertEquals("jwt-login-ok", auth.bearerToken)
        assertEquals(1, readyCount)
        assertEquals(1, scheduledCount)

        manager.signOut()
        assertEquals(BackendAuthState.Missing(), tokenStore.getValidBearerToken())
        assertFalse(manager.uiState.value.isAuthenticated)

        assertTrue(manager.registerCitizen("new@meshrescue.org", "CitizenStrongPass!1"))
        val regAuth = tokenStore.getValidBearerToken() as BackendAuthState.Authenticated
        assertEquals("jwt-reg-ok", regAuth.bearerToken)
        assertEquals("CITIZEN", tokenStore.getAccountRole())
      } finally {
        server.stop(0)
      }
    }

  @Test
  fun offlineSosWorksWithoutAuthAndResumesImmediatelyWhenValidAuthReturns() =
    runTest(dispatcher) {
      var nowMs = 1_700_000_000_000L
      val harness = LocalSyncHarness()
      val signer = SoftwareEcdsaMessageSigner()
      val uuidGen = UuidV7Generator(timeProvider = { nowMs })
      val repository =
        RoomEmergencyRepository(
          emergencyDao = harness.emergencyDao,
          meshOutboxDao = harness.outboxDao,
          seenMessageDao = harness.seenDao,
          transactionRunner = harness.txRunner,
          messageSigner = signer,
          uuidGenerator = uuidGen,
          elapsedRealtimeProvider = { 10_000L },
          ioDispatcher = dispatcher,
          backendSyncDao = harness.backendSyncDao,
        )

      val savedId = uuidGen.nextId()
      val request =
        EmergencyRequest(
          id = savedId,
          category = EmergencyCategory.MEDICAL,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 2,
          locationNote = "North Bridge",
          details = "Need trauma kit",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = nowMs,
          updatedAtEpochMs = nowMs,
          inboundTrustState = InboundTrustState.LOCAL_ORIGIN,
        )
      repository.saveRequest(request)

      // Local SOS persistence and offline mesh outbox succeeded before any backend login.
      val initialMeshState = harness.emergencies[savedId]?.meshDeliveryState
      assertNotNull(harness.emergencies[savedId])
      assertEquals(1, harness.outbox.size)

      var url: String? = "https://rescue.example.org"
      val urlStore =
        object : BackendBaseUrlStore {
          override fun getBaseUrl(): String? = url

          override fun setBaseUrl(baseUrl: String?) {
            url = baseUrl
          }
        }
      val tokenStore = InMemoryBackendAuthProvider(clock = { nowMs })
      val syncApi =
        object : BackendSyncApiClient {
          override suspend fun synchronizeEmergency(
            request: BackendEmergencySyncRequestDto,
            bearerToken: String,
          ): BackendSyncApiResult =
            if (bearerToken == "valid-citizen-jwt") {
              BackendSyncApiResult.Accepted(
                response =
                  BackendEmergencySyncResponseDto(
                    outcome = "ACCEPTED",
                    messageId = request.originMessageId,
                    originDeviceId = request.originDeviceId,
                    emergencyId = "99999999-9999-4999-8999-999999999999",
                    syncStatus = "SYNCED_TO_GATEWAY",
                    emergencyStatus = "SAVED_LOCALLY",
                    responderVerified = false,
                  ),
                httpStatus = 201,
              )
            } else {
              BackendSyncApiResult.AuthRequired(401, "HTTP_401_UNAUTHORIZED")
            }

          override suspend fun getSyncStatus(
            originMessageId: String,
            bearerToken: String,
          ): BackendSyncStatusResult = BackendSyncStatusResult.NotFound
        }

      val coordinator =
        BackendSyncCoordinator(
          emergencyDao = harness.emergencyDao,
          backendSyncDao = harness.backendSyncDao,
          transactionRunner = harness.txRunner,
          apiClient = syncApi,
          authProvider = tokenStore,
          connectivityObserver = StaticInternetConnectivityObserver(true),
          baseUrlProvider = { url },
          clock = { nowMs },
        )

      // Attempt sync before signing in -> safely leaves record RETRY_PENDING without blocking offline mesh.
      val beforeAuth = coordinator.synchronizePending()
      assertEquals(1, beforeAuth.authRequiredCount)
      assertEquals(BackendSyncState.RETRY_PENDING.name, harness.backendSync[savedId]?.syncState)
      assertEquals(initialMeshState, harness.emergencies[savedId]?.meshDeliveryState)

      // Sign in via BackendGatewayAuthManager shortly after (inside AUTH_RETRY_DELAY_MS!).
      val fakeAuthApi =
        object : BackendAuthApiClient {
          override suspend fun login(email: String, password: String) =
            BackendAuthApiResult.Success(
              BackendAuthTokenResponseDto(
                accessToken = "valid-citizen-jwt",
                tokenType = "Bearer",
                expiresInSeconds = 3600,
                expiresAt = "2099-01-01T00:00:00Z",
                userId = "11111111-1111-4111-8111-111111111111",
                email = email,
                role = "CITIZEN",
              ),
            )

          override suspend fun registerCitizen(email: String, password: String) = login(email, password)

          override suspend fun checkHealth() =
            BackendHealthCheckResult.Healthy(
              BackendHealthResponseDto("UP", "meshrescue-rescue-api", true, "UP"),
            )
        }

      nowMs += 5_000L
      val authManager =
        BackendGatewayAuthManager(
          baseUrlStore = urlStore,
          tokenStore = tokenStore,
          authApiClient = fakeAuthApi,
          onAuthenticationReady = { coordinator.onAuthenticationRestored() },
          scheduleBackgroundSync = {},
          clock = { nowMs },
        )

      assertTrue(authManager.signIn("citizen@meshrescue.org", "StrongPass!2026"))

      // Even before 5-minute auth backoff elapsed, onAuthenticationRestored() allows immediate sync!
      val afterAuth = coordinator.synchronizePending()
      assertEquals(1, afterAuth.syncedCount)
      assertEquals(BackendSyncState.SYNCED_TO_GATEWAY.name, harness.backendSync[savedId]?.syncState)
      assertEquals(initialMeshState, harness.emergencies[savedId]?.meshDeliveryState)
    }

  private class LocalSyncHarness {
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

        override suspend fun update(entity: EmergencyEntity): Int {
          if (entity.id !in emergencies) return 0
          emergencies[entity.id] = entity
          emergencyFlowUpdate()
          return 1
        }

        private fun emergencyFlowUpdate() {
          emergenciesFlow.value = emergencies.toMap()
        }

        override suspend fun deleteById(id: String): Int {
          val removed = if (emergencies.remove(id) != null) 1 else 0
          if (removed > 0) emergencyFlowUpdate()
          return removed
        }

        override suspend fun getById(id: String): EmergencyEntity? = emergencies[id]

        override fun observeAll(): Flow<List<EmergencyEntity>> =
          emergenciesFlow.map { it.values.toList() }

        override suspend fun updateMeshDeliveryState(
          id: String,
          meshDeliveryState: String,
          updatedAtEpochMs: Long,
        ): Int = 0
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
          backendSyncFlow.map { it.values.toList() }

        override fun observeByEmergencyId(emergencyRequestId: String): Flow<BackendSyncEntity?> =
          backendSyncFlow.map { it[emergencyRequestId] }

        override suspend fun getByEmergencyId(emergencyRequestId: String) =
          backendSync[emergencyRequestId]

        override suspend fun getByOriginIdentity(originMessageId: String, originDeviceId: String) =
          backendSync.values.firstOrNull {
            it.originMessageId == originMessageId && it.originDeviceId == originDeviceId
          }

        override suspend fun getEligiblePending(nowEpochMs: Long, limit: Int): List<BackendSyncEntity> =
          backendSync.values
            .filter {
              (it.syncState == BackendSyncState.PENDING.name ||
                it.syncState == BackendSyncState.RETRY_PENDING.name) &&
                it.nextRetryAtEpochMs <= nowEpochMs
            }.take(limit)

        override suspend fun countPendingWork(): Int = backendSync.size

        override suspend fun recoverStaleSyncing(staleBeforeEpochMs: Long, nextRetryAtEpochMs: Long) = 0

        override suspend fun claimForSyncing(emergencyRequestId: String, attemptAtEpochMs: Long): Int {
          val cur = backendSync[emergencyRequestId] ?: return 0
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

        override suspend fun deleteByEmergencyId(emergencyRequestId: String): Int =
          if (backendSync.remove(emergencyRequestId) != null) 1 else 0

        override suspend fun resetAuthBlockedRetries(nowEpochMs: Long): Int {
          var count = 0
          for ((id, cur) in backendSync.toMap()) {
            if (cur.syncState == BackendSyncState.RETRY_PENDING.name &&
              (cur.lastHttpStatus == 401 || cur.lastHttpStatus == 403)
            ) {
              backendSync[id] = cur.copy(nextRetryAtEpochMs = nowEpochMs)
              count++
            }
          }
          if (count > 0) backendSyncFlow.value = backendSync.toMap()
          return count
        }
      }
  }
}
