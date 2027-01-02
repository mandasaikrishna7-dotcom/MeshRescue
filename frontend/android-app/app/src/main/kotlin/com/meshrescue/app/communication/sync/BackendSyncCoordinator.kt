package com.meshrescue.app.communication.sync

import com.meshrescue.app.data.local.dao.BackendSyncDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.BackendSyncEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.domain.model.BackendSyncState
import com.meshrescue.app.domain.model.InboundTrustState
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class BackendSyncBatchResult(
  val attemptedCount: Int = 0,
  val syncedCount: Int = 0,
  val duplicateCount: Int = 0,
  val retryScheduledCount: Int = 0,
  val authRequiredCount: Int = 0,
  val permanentFailureCount: Int = 0,
  val deferredOffline: Boolean = false,
  val rateLimited: Boolean = false,
) {
  val requiresWorkManagerRetry: Boolean
    get() = retryScheduledCount > 0 || rateLimited
}

/**
 * Coordinates durable, idempotent synchronization of locally-created citizen emergencies to the
 * online MeshRescue backend.
 *
 * Security & offline invariants:
 * - Never blocks local Room persistence or BLE/Wi-Fi Direct mesh delivery.
 * - Never modifies `emergency_requests.mesh_delivery_state` or original signed SOS packets.
 * - Never marks responder verification or responder acknowledgement on server receipt.
 * - Serializes batch execution with a [Mutex] plus SQLite `claimForSyncing()` CAS updates so
 *   concurrent workers cannot submit the same emergency request simultaneously.
 */
class BackendSyncCoordinator(
  private val emergencyDao: EmergencyDao,
  private val backendSyncDao: BackendSyncDao,
  private val transactionRunner: DatabaseTransactionRunner,
  private val apiClient: BackendSyncApiClient,
  private val authProvider: BackendAuthProvider,
  private val connectivityObserver: InternetConnectivityObserver,
  private val baseUrlProvider: () -> String?,
  private val clock: () -> Long = System::currentTimeMillis,
  private val maxBatchSize: Int = DEFAULT_BATCH_SIZE,
  private val maxRetryAttempts: Int = DEFAULT_MAX_RETRY_ATTEMPTS,
  private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
  private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
  private val staleSyncingTimeoutMs: Long = DEFAULT_STALE_SYNCING_TIMEOUT_MS,
) {
  private val executionMutex = Mutex()

  suspend fun hasPendingWork(): Boolean = backendSyncDao.countPendingWork() > 0

  suspend fun onAuthenticationRestored() {
    backendSyncDao.resetAuthBlockedRetries(clock())
  }

  /**
   * Refreshes citizen gateway response & volunteer assignment metadata from
   * `GET /api/v1/sync/status/{originMessageId}` so citizens see assigned volunteer updates even
   * after returning offline.
   */
  suspend fun refreshCitizenSyncedStatuses(): Int =
    executionMutex.withLock {
      if (!connectivityObserver.refresh() || baseUrlProvider().isNullOrBlank()) return@withLock 0
      val authState = authProvider.getValidBearerToken()
      if (authState !is BackendAuthState.Authenticated) return@withLock 0

      val records = backendSyncDao.getSyncedRecordsForStatusRefresh(maxBatchSize)
      if (records.isEmpty()) return@withLock 0

      var updatedCount = 0
      for (record in records) {
        when (val statusRes = apiClient.getSyncStatus(record.originMessageId, authState.bearerToken)) {
          is BackendSyncStatusResult.Found -> {
            val dto = statusRes.response
            val now = clock()
            val updatedAtMs =
              dto.assignmentUpdatedAt?.let {
                try {
                  Instant.parse(it).toEpochMilli()
                } catch (_: Exception) {
                  null
                }
              }
            val changed =
              dto.assignmentStatus != record.assignmentStatus ||
                dto.assignedVolunteerEmail != record.assignedVolunteerLabel
            if (changed) {
              backendSyncDao.upsert(
                record.copy(
                  assignmentStatus = dto.assignmentStatus,
                  assignedVolunteerLabel = dto.assignedVolunteerEmail,
                  assignmentUpdatedAtEpochMs = updatedAtMs ?: now,
                  updatedAtEpochMs = now,
                ),
              )
              updatedCount++
            }
          }
          is BackendSyncStatusResult.AuthRequired -> break
          else -> Unit
        }
      }
      updatedCount
    }

  suspend fun synchronizePending(): BackendSyncBatchResult =
    executionMutex.withLock {
      val now = clock()
      backendSyncDao.recoverStaleSyncing(
        staleBeforeEpochMs = now - staleSyncingTimeoutMs,
        nextRetryAtEpochMs = now,
      )

      val eligible = backendSyncDao.getEligiblePending(nowEpochMs = now, limit = maxBatchSize)
      if (eligible.isEmpty()) {
        return@withLock BackendSyncBatchResult()
      }

      if (!connectivityObserver.refresh()) {
        return@withLock BackendSyncBatchResult(deferredOffline = true)
      }

      if (baseUrlProvider().isNullOrBlank()) {
        return@withLock BackendSyncBatchResult(deferredOffline = true)
      }

      val authState = authProvider.getValidBearerToken()
      if (authState !is BackendAuthState.Authenticated) {
        val summary =
          when (authState) {
            is BackendAuthState.Expired -> "AUTH_EXPIRED"
            is BackendAuthState.Missing -> "AUTH_REQUIRED"
          }
        for (record in eligible) {
          backendSyncDao.upsert(
            record.copy(
              syncState = BackendSyncState.RETRY_PENDING.name,
              nextRetryAtEpochMs = now + AUTH_RETRY_DELAY_MS,
              lastAttemptAtEpochMs = now,
              lastHttpStatus = 401,
              lastErrorSummary = summary,
              updatedAtEpochMs = now,
            ),
          )
        }
        return@withLock BackendSyncBatchResult(authRequiredCount = eligible.size)
      }

      var attempted = 0
      var synced = 0
      var duplicates = 0
      var retries = 0
      var authRequired = 0
      var permanentFailures = 0
      var rateLimited = false

      for (candidate in eligible) {
        val attemptAt = clock()
        val claimedRows =
          transactionRunner.runInTransaction {
            backendSyncDao.claimForSyncing(candidate.emergencyRequestId, attemptAt)
          }
        if (claimedRows == 0) continue

        val emergencyEntity = emergencyDao.getById(candidate.emergencyRequestId)
        if (emergencyEntity == null) {
          backendSyncDao.deleteByEmergencyId(candidate.emergencyRequestId)
          continue
        }
        val emergency = emergencyEntity.toDomain()
        if (emergency.inboundTrustState != InboundTrustState.LOCAL_ORIGIN ||
          emergency.originMessageId.isBlank() ||
          emergency.originDeviceId.isBlank()
        ) {
          backendSyncDao.upsert(
            candidate.copy(
              syncState = BackendSyncState.PERMANENT_FAILURE.name,
              lastAttemptAtEpochMs = attemptAt,
              lastErrorSummary = "NON_LOCAL_OR_MISSING_ORIGIN",
              updatedAtEpochMs = attemptAt,
            ),
          )
          permanentFailures++
          continue
        }

        val requestDto =
          BackendEmergencySyncRequestDto(
            originMessageId = candidate.originMessageId,
            originDeviceId = candidate.originDeviceId,
            category = emergency.category.name,
            severity = emergency.severity.name,
            affectedPeople = emergency.affectedPeople.coerceIn(1, 10_000),
            locationNote = emergency.locationNote.trim().ifBlank { null }?.take(256),
            latitude = null,
            longitude = null,
            details = emergency.details.trim().take(2000).ifBlank { "Emergency assistance requested" },
            originCreatedAt = Instant.ofEpochMilli(emergency.createdAtEpochMs).toString(),
          )

        attempted++
        val apiResult =
          try {
            apiClient.synchronizeEmergency(requestDto, authState.bearerToken)
          } catch (cancel: CancellationException) {
            // Restore retry-pending state cleanly on worker cancellation without losing record.
            backendSyncDao.upsert(
              candidate.copy(
                syncState = BackendSyncState.RETRY_PENDING.name,
                nextRetryAtEpochMs = attemptAt,
                lastAttemptAtEpochMs = attemptAt,
                updatedAtEpochMs = attemptAt,
              ),
            )
            throw cancel
          }

        val finishTime = clock()
        when (apiResult) {
          is BackendSyncApiResult.Accepted -> {
            markSynced(candidate, apiResult.response, apiResult.httpStatus, finishTime)
            synced++
          }

          is BackendSyncApiResult.Duplicate -> {
            markSynced(candidate, apiResult.response, apiResult.httpStatus, finishTime)
            duplicates++
          }

          is BackendSyncApiResult.Conflict -> {
            val resolved = resolveConflictWithStatusCheck(candidate, apiResult, authState.bearerToken, finishTime)
            when (resolved) {
              ConflictResolution.DUPLICATE_SYNCED -> duplicates++
              ConflictResolution.AUTH_REQUIRED -> {
                authRequired++
                break
              }
              ConflictResolution.RETRY_LATER -> retries++
              ConflictResolution.PERMANENT_CONFLICT -> permanentFailures++
            }
          }

          is BackendSyncApiResult.AuthRequired -> {
            backendSyncDao.upsert(
              candidate.copy(
                syncState = BackendSyncState.RETRY_PENDING.name,
                nextRetryAtEpochMs = finishTime + AUTH_RETRY_DELAY_MS,
                lastAttemptAtEpochMs = finishTime,
                lastHttpStatus = apiResult.httpStatus,
                lastErrorSummary = apiResult.summary,
                updatedAtEpochMs = finishTime,
              ),
            )
            authRequired++
            break
          }

          is BackendSyncApiResult.RateLimited -> {
            val nextRetryCount = candidate.retryCount + 1
            val retryAfterMs = apiResult.retryAfterSeconds?.times(1000L)
            val delayMs =
              maxOf(
                computeBackoffMs(candidate.retryCount),
                retryAfterMs ?: 0L,
              ).coerceAtMost(maxBackoffMs)
            markRetryOrPermanent(
              candidate = candidate,
              nextRetryCount = nextRetryCount,
              delayMs = delayMs,
              httpStatus = apiResult.httpStatus,
              summary = apiResult.summary,
              now = finishTime,
            )
            rateLimited = true
            retries++
            break
          }

          is BackendSyncApiResult.TransientFailure -> {
            val nextRetryCount = candidate.retryCount + 1
            val delayMs = computeBackoffMs(candidate.retryCount)
            val movedToPermanent =
              markRetryOrPermanent(
                candidate = candidate,
                nextRetryCount = nextRetryCount,
                delayMs = delayMs,
                httpStatus = apiResult.httpStatus,
                summary = apiResult.summary,
                now = finishTime,
              )
            if (movedToPermanent) permanentFailures++ else retries++
          }

          is BackendSyncApiResult.PermanentRejected -> {
            backendSyncDao.upsert(
              candidate.copy(
                syncState = BackendSyncState.PERMANENT_FAILURE.name,
                retryCount = candidate.retryCount + 1,
                lastAttemptAtEpochMs = finishTime,
                lastHttpStatus = apiResult.httpStatus,
                lastErrorSummary = apiResult.summary,
                updatedAtEpochMs = finishTime,
              ),
            )
            permanentFailures++
          }
        }
      }

      BackendSyncBatchResult(
        attemptedCount = attempted,
        syncedCount = synced,
        duplicateCount = duplicates,
        retryScheduledCount = retries,
        authRequiredCount = authRequired,
        permanentFailureCount = permanentFailures,
        rateLimited = rateLimited,
      )
    }

  private suspend fun resolveConflictWithStatusCheck(
    candidate: BackendSyncEntity,
    conflict: BackendSyncApiResult.Conflict,
    bearerToken: String,
    now: Long,
  ): ConflictResolution {
    val parsed = conflict.parsedResponse
    if (parsed != null &&
      parsed.syncStatus.equals(BackendSyncState.SYNCED_TO_GATEWAY.name, ignoreCase = true) &&
      parsed.originDeviceId == candidate.originDeviceId
    ) {
      markSynced(candidate, parsed, conflict.httpStatus, now)
      return ConflictResolution.DUPLICATE_SYNCED
    }

    return when (val statusRes = apiClient.getSyncStatus(candidate.originMessageId, bearerToken)) {
      is BackendSyncStatusResult.Found -> {
        val statusDto = statusRes.response
        if (statusDto.syncStatus.equals(BackendSyncState.SYNCED_TO_GATEWAY.name, ignoreCase = true) &&
          statusDto.originDeviceId == candidate.originDeviceId
        ) {
          transactionRunner.runInTransaction {
            backendSyncDao.upsert(
              candidate.copy(
                syncState = BackendSyncState.SYNCED_TO_GATEWAY.name,
                lastAttemptAtEpochMs = now,
                lastHttpStatus = conflict.httpStatus,
                lastErrorSummary = null,
                serverReceiptId = statusDto.emergencyId ?: statusDto.messageId,
                serverEmergencyId = statusDto.emergencyId,
                syncedAtEpochMs = candidate.syncedAtEpochMs ?: now,
                updatedAtEpochMs = now,
              ),
            )
          }
          ConflictResolution.DUPLICATE_SYNCED
        } else {
          backendSyncDao.upsert(
            candidate.copy(
              syncState = BackendSyncState.PERMANENT_FAILURE.name,
              retryCount = candidate.retryCount + 1,
              lastAttemptAtEpochMs = now,
              lastHttpStatus = 409,
              lastErrorSummary = "ORIGIN_IDENTITY_CONFLICT",
              updatedAtEpochMs = now,
            ),
          )
          ConflictResolution.PERMANENT_CONFLICT
        }
      }
      is BackendSyncStatusResult.AuthRequired -> {
        backendSyncDao.upsert(
          candidate.copy(
            syncState = BackendSyncState.RETRY_PENDING.name,
            nextRetryAtEpochMs = now + AUTH_RETRY_DELAY_MS,
            lastAttemptAtEpochMs = now,
            lastHttpStatus = statusRes.httpStatus,
            lastErrorSummary = statusRes.summary,
            updatedAtEpochMs = now,
          ),
        )
        ConflictResolution.AUTH_REQUIRED
      }
      is BackendSyncStatusResult.NotFound -> {
        backendSyncDao.upsert(
          candidate.copy(
            syncState = BackendSyncState.PERMANENT_FAILURE.name,
            retryCount = candidate.retryCount + 1,
            lastAttemptAtEpochMs = now,
            lastHttpStatus = 409,
            lastErrorSummary = conflict.summary,
            updatedAtEpochMs = now,
          ),
        )
        ConflictResolution.PERMANENT_CONFLICT
      }
      is BackendSyncStatusResult.Error -> {
        val nextRetryCount = candidate.retryCount + 1
        val movedToPermanent =
          markRetryOrPermanent(
            candidate = candidate,
            nextRetryCount = nextRetryCount,
            delayMs = computeBackoffMs(candidate.retryCount),
            httpStatus = statusRes.httpStatus ?: 409,
            summary = statusRes.summary,
            now = now,
          )
        if (movedToPermanent) ConflictResolution.PERMANENT_CONFLICT else ConflictResolution.RETRY_LATER
      }
    }
  }

  private suspend fun markSynced(
    candidate: BackendSyncEntity,
    response: BackendEmergencySyncResponseDto,
    httpStatus: Int,
    now: Long,
  ) {
    transactionRunner.runInTransaction {
      backendSyncDao.upsert(
        candidate.copy(
          syncState = BackendSyncState.SYNCED_TO_GATEWAY.name,
          lastAttemptAtEpochMs = now,
          lastHttpStatus = httpStatus,
          lastErrorSummary = null,
          serverReceiptId = response.emergencyId ?: response.messageId,
          serverEmergencyId = response.emergencyId,
          syncedAtEpochMs = candidate.syncedAtEpochMs ?: now,
          updatedAtEpochMs = now,
        ),
      )
    }
  }

  private suspend fun markRetryOrPermanent(
    candidate: BackendSyncEntity,
    nextRetryCount: Int,
    delayMs: Long,
    httpStatus: Int?,
    summary: String,
    now: Long,
  ): Boolean {
    val exhausted = nextRetryCount >= maxRetryAttempts
    backendSyncDao.upsert(
      candidate.copy(
        syncState =
          if (exhausted) {
            BackendSyncState.PERMANENT_FAILURE.name
          } else {
            BackendSyncState.RETRY_PENDING.name
          },
        retryCount = nextRetryCount,
        nextRetryAtEpochMs = if (exhausted) Long.MAX_VALUE else now + delayMs,
        lastAttemptAtEpochMs = now,
        lastHttpStatus = httpStatus,
        lastErrorSummary = summary,
        updatedAtEpochMs = now,
      ),
    )
    return exhausted
  }

  private fun computeBackoffMs(currentRetryCount: Int): Long {
    val shift = currentRetryCount.coerceIn(0, 10)
    val raw = baseBackoffMs shl shift
    return minOf(if (raw <= 0L) maxBackoffMs else raw, maxBackoffMs)
  }

  private enum class ConflictResolution {
    DUPLICATE_SYNCED,
    AUTH_REQUIRED,
    RETRY_LATER,
    PERMANENT_CONFLICT,
  }

  companion object {
    const val DEFAULT_BATCH_SIZE = 10
    const val DEFAULT_MAX_RETRY_ATTEMPTS = 8
    const val DEFAULT_BASE_BACKOFF_MS = 30_000L
    const val DEFAULT_MAX_BACKOFF_MS = 1_800_000L
    const val DEFAULT_STALE_SYNCING_TIMEOUT_MS = 60_000L
    const val AUTH_RETRY_DELAY_MS = 300_000L
  }
}
