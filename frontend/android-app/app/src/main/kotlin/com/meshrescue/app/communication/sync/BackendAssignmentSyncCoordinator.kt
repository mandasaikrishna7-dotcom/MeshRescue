package com.meshrescue.app.communication.sync

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.BackendAssignmentDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.BackendAssignmentEntity
import com.meshrescue.app.data.local.entity.PendingAssignmentResponseEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.domain.model.BackendAssignedEmergency
import com.meshrescue.app.domain.model.BackendAssignmentStatus
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface VolunteerAssignmentActionResult {
  data class Queued(val assignment: BackendAssignedEmergency) : VolunteerAssignmentActionResult

  data class Rejected(val reason: String) : VolunteerAssignmentActionResult
}

/**
 * Coordinates offline-capable volunteer assignment caching, local response status transitions
 * (`ACCEPTED`, `REJECTED`, `EN_ROUTE`, `ARRIVED`, `RESOLVED`), durable retry outbox, and gateway
 * synchronization when connectivity & authentication are available.
 */
class BackendAssignmentSyncCoordinator(
  private val assignmentDao: BackendAssignmentDao,
  private val transactionRunner: DatabaseTransactionRunner,
  private val apiClient: BackendAssignmentApiClient,
  private val authProvider: BackendAuthProvider,
  private val connectivityObserver: InternetConnectivityObserver,
  private val baseUrlProvider: () -> String?,
  private val scheduleBackgroundSync: () -> Unit = {},
  private val uuidGenerator: UuidV7Generator = UuidV7Generator(),
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val executionMutex = Mutex()

  fun observeAssignedMissions(): Flow<List<BackendAssignedEmergency>> =
    combine(
      assignmentDao.observeAllAssigned(),
      assignmentDao.observePendingResponses(),
    ) { assigned, pending ->
      val pendingCounts = pending.groupingBy { it.assignmentId }.eachCount()
      assigned.map { it.toDomain(pendingSyncCount = pendingCounts[it.assignmentId] ?: 0) }
    }

  suspend fun hasPendingResponses(): Boolean = assignmentDao.countPendingResponses() > 0

  suspend fun syncAvailability(
    available: Boolean,
    capabilities: Set<String>,
  ): Boolean {
    if (!connectivityObserver.refresh() || baseUrlProvider().isNullOrBlank()) {
      return false
    }
    val auth = authProvider.getValidBearerToken()
    if (auth !is BackendAuthState.Authenticated) {
      return false
    }
    return apiClient.updateAvailability(
      BackendVolunteerAvailabilityRequestDto(
        available = available,
        capabilities = capabilities.joinToString(",").take(512),
      ),
      auth.bearerToken,
    )
  }

  /**
   * Validates transition against local cached assignment, records durable response event + updates
   * cached status in Room inside one transaction (succeeds 100% offline), then triggers sync.
   */
  suspend fun submitResponseAction(
    assignmentId: String,
    targetStatus: BackendAssignmentStatus,
    note: String? = null,
  ): VolunteerAssignmentActionResult =
    executionMutex.withLock {
      val cached = assignmentDao.getAssignedById(assignmentId)
        ?: return@withLock VolunteerAssignmentActionResult.Rejected("Assigned emergency not found locally.")
      val currentStatus =
        BackendAssignmentStatus.fromNameOrNull(cached.assignmentStatus)
          ?: BackendAssignmentStatus.ASSIGNED
      if (!currentStatus.canVolunteerTransitionTo(targetStatus)) {
        return@withLock VolunteerAssignmentActionResult.Rejected(
          "Invalid transition from ${currentStatus.name} to ${targetStatus.name}.",
        )
      }

      val now = clock()
      val nowIso = Instant.ofEpochMilli(now).toString()
      val eventId = uuidGenerator.nextId()
      val nextEmergencyStatus =
        when (targetStatus) {
          BackendAssignmentStatus.ACCEPTED -> "ACKNOWLEDGED"
          BackendAssignmentStatus.EN_ROUTE, BackendAssignmentStatus.ARRIVED -> "IN_PROGRESS"
          BackendAssignmentStatus.RESOLVED -> "RESOLVED"
          BackendAssignmentStatus.REJECTED -> "SAVED_LOCALLY"
          else -> cached.emergencyStatus
        }

      val updatedAssignment =
        cached.copy(
          assignmentStatus = targetStatus.name,
          emergencyStatus = nextEmergencyStatus,
          rejectionReason = if (targetStatus == BackendAssignmentStatus.REJECTED) note?.trim() else cached.rejectionReason,
          updatedAtIso = nowIso,
          syncedAtEpochMs = now,
        )
      val pendingEvent =
        PendingAssignmentResponseEntity(
          clientEventId = eventId,
          assignmentId = assignmentId,
          targetStatus = targetStatus.name,
          note = note?.trim()?.ifBlank { null },
          occurredAtIso = nowIso,
          syncState = PendingAssignmentResponseEntity.STATE_PENDING,
          retryCount = 0,
          nextRetryAtEpochMs = now,
          createdAtEpochMs = now,
        )

      transactionRunner.runInTransaction {
        assignmentDao.upsertAssigned(updatedAssignment)
        assignmentDao.insertPendingResponseIfAbsent(pendingEvent)
      }
      scheduleBackgroundSync()
      VolunteerAssignmentActionResult.Queued(updatedAssignment.toDomain(pendingSyncCount = 1))
    }

  suspend fun syncPendingResponses(): Int =
    executionMutex.withLock {
      val now = clock()
      val pending = assignmentDao.getEligiblePendingResponses(nowEpochMs = now, limit = 50)
      if (pending.isEmpty()) return@withLock 0
      if (!connectivityObserver.refresh() || baseUrlProvider().isNullOrBlank()) return@withLock 0
      val auth = authProvider.getValidBearerToken()
      if (auth !is BackendAuthState.Authenticated) return@withLock 0

      var syncedCount = 0
      for (event in pending) {
        val result =
          apiClient.respondToAssignment(
            assignmentId = event.assignmentId,
            request =
              BackendVolunteerRespondRequestDto(
                status = event.targetStatus,
                note = event.note,
                clientEventId = event.clientEventId,
                occurredAt = event.occurredAtIso,
              ),
            bearerToken = auth.bearerToken,
          )

        when (result) {
          is BackendAssignmentRespondResult.Success -> {
            val finish = clock()
            transactionRunner.runInTransaction {
              assignmentDao.upsertPendingResponse(
                event.copy(syncState = PendingAssignmentResponseEntity.STATE_SYNCED, lastError = null),
              )
              if (assignmentDao.countPendingForAssignment(event.assignmentId) == 0) {
                assignmentDao.upsertAssigned(result.assignment.toEntity(finish))
              }
            }
            syncedCount++
          }
          is BackendAssignmentRespondResult.AuthRequired -> {
            assignmentDao.upsertPendingResponse(
              event.copy(
                syncState = PendingAssignmentResponseEntity.STATE_RETRY_PENDING,
                nextRetryAtEpochMs = clock() + 300_000L,
                lastError = result.message,
              ),
            )
            break
          }
          is BackendAssignmentRespondResult.ConflictOrInvalid -> {
            assignmentDao.upsertPendingResponse(
              event.copy(
                syncState = PendingAssignmentResponseEntity.STATE_PERMANENT_FAILURE,
                retryCount = event.retryCount + 1,
                lastError = result.message,
              ),
            )
          }
          is BackendAssignmentRespondResult.TransientError -> {
            assignmentDao.upsertPendingResponse(
              event.copy(
                syncState = PendingAssignmentResponseEntity.STATE_RETRY_PENDING,
                retryCount = event.retryCount + 1,
                nextRetryAtEpochMs = clock() + 30_000L,
                lastError = result.message,
              ),
            )
            break
          }
        }
      }
      syncedCount
    }

  suspend fun refreshAssignedMissions(): Boolean =
    executionMutex.withLock {
      if (!connectivityObserver.refresh() || baseUrlProvider().isNullOrBlank()) return@withLock false
      val auth = authProvider.getValidBearerToken()
      if (auth !is BackendAuthState.Authenticated) return@withLock false

      when (val fetch = apiClient.fetchMyAssignments(auth.bearerToken)) {
        is BackendAssignmentFetchResult.Success -> {
          val now = clock()
          for (dto in fetch.assignments) {
            if (assignmentDao.countPendingForAssignment(dto.id) == 0) {
              assignmentDao.upsertAssigned(dto.toEntity(now))
            }
          }
          true
        }
        else -> false
      }
    }

  private fun BackendAssignmentResponseDto.toEntity(syncedAt: Long): BackendAssignmentEntity {
    val em = emergency
    return BackendAssignmentEntity(
      assignmentId = id,
      emergencyId = emergencyId,
      originMessageId = em?.originMessageId ?: "",
      originDeviceId = em?.originDeviceId ?: "",
      category = em?.category ?: "OTHER",
      severity = em?.severity ?: "MODERATE",
      affectedPeople = em?.affectedPeople ?: 1,
      locationNote = em?.locationNote ?: "",
      details = em?.details ?: notes ?: "",
      emergencyStatus = em?.emergencyStatus ?: "SAVED_LOCALLY",
      assignmentStatus = assignmentStatus,
      notes = notes,
      rejectionReason = rejectionReason,
      assignedAtIso = assignedAt,
      updatedAtIso = updatedAt,
      syncedAtEpochMs = syncedAt,
    )
  }
}
