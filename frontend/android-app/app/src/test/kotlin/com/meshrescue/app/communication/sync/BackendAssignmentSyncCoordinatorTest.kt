package com.meshrescue.app.communication.sync

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.BackendAssignmentDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.BackendAssignmentEntity
import com.meshrescue.app.data.local.entity.PendingAssignmentResponseEntity
import com.meshrescue.app.domain.model.BackendAssignmentStatus
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackendAssignmentSyncCoordinatorTest {
  private class InMemoryAssignmentStore {
    val assigned = linkedMapOf<String, BackendAssignmentEntity>()
    val pending = linkedMapOf<String, PendingAssignmentResponseEntity>()

    private val assignedFlow = MutableStateFlow<List<BackendAssignmentEntity>>(emptyList())
    private val pendingFlow = MutableStateFlow<List<PendingAssignmentResponseEntity>>(emptyList())

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
      }

    val dao =
      object : BackendAssignmentDao {
        override fun observeAllAssigned(): Flow<List<BackendAssignmentEntity>> = assignedFlow

        override suspend fun getAssignedById(assignmentId: String): BackendAssignmentEntity? =
          assigned[assignmentId]

        override suspend fun upsertAssigned(entity: BackendAssignmentEntity) {
          assigned[entity.assignmentId] = entity
          assignedFlow.value = assigned.values.sortedByDescending { it.syncedAtEpochMs }
        }

        override fun observePendingResponses(): Flow<List<PendingAssignmentResponseEntity>> =
          pendingFlow.map { list ->
            list.filter {
              it.syncState == PendingAssignmentResponseEntity.STATE_PENDING ||
                it.syncState == PendingAssignmentResponseEntity.STATE_RETRY_PENDING
            }
          }

        override suspend fun getEligiblePendingResponses(
          nowEpochMs: Long,
          limit: Int,
        ): List<PendingAssignmentResponseEntity> =
          pending.values
            .filter {
              (it.syncState == PendingAssignmentResponseEntity.STATE_PENDING ||
                it.syncState == PendingAssignmentResponseEntity.STATE_RETRY_PENDING) &&
                it.nextRetryAtEpochMs <= nowEpochMs
            }.sortedBy { it.createdAtEpochMs }
            .take(limit)

        override suspend fun countPendingResponses(): Int =
          pending.values.count {
            it.syncState == PendingAssignmentResponseEntity.STATE_PENDING ||
              it.syncState == PendingAssignmentResponseEntity.STATE_RETRY_PENDING
          }

        override suspend fun countPendingForAssignment(assignmentId: String): Int =
          pending.values.count {
            it.assignmentId == assignmentId &&
              (it.syncState == PendingAssignmentResponseEntity.STATE_PENDING ||
                it.syncState == PendingAssignmentResponseEntity.STATE_RETRY_PENDING)
          }

        override suspend fun insertPendingResponseIfAbsent(
          entity: PendingAssignmentResponseEntity,
        ): Long {
          if (entity.clientEventId in pending) return -1L
          pending[entity.clientEventId] = entity
          pendingFlow.value = pending.values.sortedBy { it.createdAtEpochMs }
          return 1L
        }

        override suspend fun upsertPendingResponse(entity: PendingAssignmentResponseEntity) {
          pending[entity.clientEventId] = entity
          pendingFlow.value = pending.values.sortedBy { it.createdAtEpochMs }
        }

        override suspend fun resetPendingRetrySchedules(nowEpochMs: Long): Int {
          var updated = 0
          pending.entries.forEach { (id, item) ->
            if (item.syncState == PendingAssignmentResponseEntity.STATE_RETRY_PENDING) {
              pending[id] = item.copy(nextRetryAtEpochMs = nowEpochMs)
              updated++
            }
          }
          pendingFlow.value = pending.values.sortedBy { it.createdAtEpochMs }
          return updated
        }
      }
  }

  private fun sampleAssignment(
    id: String = "asgn-1",
    status: BackendAssignmentStatus = BackendAssignmentStatus.ASSIGNED,
  ): BackendAssignmentEntity =
    BackendAssignmentEntity(
      assignmentId = id,
      emergencyId = "emg-1",
      originMessageId = "msg-1",
      originDeviceId = "citizen-dev-1",
      category = "MEDICAL",
      severity = "CRITICAL",
      affectedPeople = 2,
      locationNote = "Harbor Pier 4",
      details = "Need urgent trauma kit",
      emergencyStatus = "SYNCED_TO_GATEWAY",
      assignmentStatus = status.name,
      notes = "Respond when ready",
      rejectionReason = null,
      assignedAtIso = "2026-01-01T00:00:00Z",
      updatedAtIso = "2026-01-01T00:00:00Z",
      syncedAtEpochMs = 1_735_700_000_000L,
    )

  @Test
  fun offlineTransitions_persistLocallyAndSyncIdempotentlyWhenOnline() = runTest {
    val store = InMemoryAssignmentStore()
    store.dao.upsertAssigned(sampleAssignment())

    val online = MutableStateFlow(false)
    val connectivityObserver =
      object : InternetConnectivityObserver {
        override val isConnected: StateFlow<Boolean> = online
        override fun refresh(): Boolean = online.value
      }

    val recordedRespondCalls = mutableListOf<Pair<String, BackendVolunteerRespondRequestDto>>()
    val scheduledCount = AtomicInteger(0)
    val apiClient =
      object : BackendAssignmentApiClient {
        override suspend fun fetchMyAssignments(bearerToken: String): BackendAssignmentFetchResult =
          BackendAssignmentFetchResult.Success(emptyList())

        override suspend fun respondToAssignment(
          assignmentId: String,
          request: BackendVolunteerRespondRequestDto,
          bearerToken: String,
        ): BackendAssignmentRespondResult {
          recordedRespondCalls += assignmentId to request
          return BackendAssignmentRespondResult.Success(
            BackendAssignmentResponseDto(
              id = assignmentId,
              emergencyId = "emg-1",
              volunteerUserId = "vol-user-1",
              volunteerEmail = "vol1@meshrescue.org",
              assignedByUserId = "admin-1",
              assignmentStatus = request.status,
              assignedAt = "2026-01-01T00:00:00Z",
              updatedAt = request.occurredAt,
              emergency =
                BackendAssignedEmergencyDetailsDto(
                  id = "emg-1",
                  originMessageId = "msg-1",
                  originDeviceId = "citizen-dev-1",
                  category = "MEDICAL",
                  severity = "CRITICAL",
                  affectedPeople = 2,
                  locationNote = "Harbor Pier 4",
                  details = "Need urgent trauma kit",
                  emergencyStatus =
                    when (request.status) {
                      "ACCEPTED" -> "ACKNOWLEDGED"
                      "EN_ROUTE", "ARRIVED" -> "IN_PROGRESS"
                      "RESOLVED" -> "RESOLVED"
                      else -> "SAVED_LOCALLY"
                    },
                  createdAt = "2026-01-01T00:00:00Z",
                  updatedAt = request.occurredAt,
                ),
            ),
          )
        }

        override suspend fun updateAvailability(
          request: BackendVolunteerAvailabilityRequestDto,
          bearerToken: String,
        ): Boolean = true
      }

    val wall = AtomicLong(1_735_700_010_000L)
    val coordinator =
      BackendAssignmentSyncCoordinator(
        assignmentDao = store.dao,
        transactionRunner = store.txRunner,
        apiClient = apiClient,
        authProvider = InMemoryBackendAuthProvider("vol-jwt"),
        connectivityObserver = connectivityObserver,
        baseUrlProvider = { "https://api.meshrescue.example" },
        scheduleBackgroundSync = { scheduledCount.incrementAndGet() },
        uuidGenerator = UuidV7Generator(),
        clock = { wall.addAndGet(1000L) },
      )

    // Invalid jump straight from ASSIGNED -> RESOLVED is rejected
    val invalid = coordinator.submitResponseAction("asgn-1", BackendAssignmentStatus.RESOLVED)
    assertTrue(invalid is VolunteerAssignmentActionResult.Rejected)

    // Full valid offline progression while internet is disconnected
    assertTrue(
      coordinator.submitResponseAction("asgn-1", BackendAssignmentStatus.ACCEPTED)
        is VolunteerAssignmentActionResult.Queued,
    )
    assertTrue(
      coordinator.submitResponseAction("asgn-1", BackendAssignmentStatus.EN_ROUTE)
        is VolunteerAssignmentActionResult.Queued,
    )
    assertTrue(
      coordinator.submitResponseAction("asgn-1", BackendAssignmentStatus.ARRIVED)
        is VolunteerAssignmentActionResult.Queued,
    )
    assertTrue(
      coordinator.submitResponseAction("asgn-1", BackendAssignmentStatus.RESOLVED)
        is VolunteerAssignmentActionResult.Queued,
    )
    assertEquals(4, scheduledCount.get())
    assertTrue(coordinator.hasPendingResponses())

    val offlineMissions = coordinator.observeAssignedMissions().first()
    assertEquals(1, offlineMissions.size)
    assertEquals(BackendAssignmentStatus.RESOLVED, offlineMissions[0].assignmentStatus)
    assertEquals(4, offlineMissions[0].pendingSyncCount)

    // Sync while offline returns 0 without hitting network
    assertEquals(0, coordinator.syncPendingResponses())
    assertTrue(recordedRespondCalls.isEmpty())

    // Go online and flush queued transitions in FIFO order with unique clientEventId per transition
    online.value = true
    assertEquals(4, coordinator.syncPendingResponses())
    assertEquals(4, recordedRespondCalls.size)
    assertEquals(
      listOf("ACCEPTED", "EN_ROUTE", "ARRIVED", "RESOLVED"),
      recordedRespondCalls.map { it.second.status },
    )
    assertEquals(4, recordedRespondCalls.map { it.second.clientEventId }.toSet().size)
    assertFalse(coordinator.hasPendingResponses())

    // Repeating sync never re-sends already-synced events
    assertEquals(0, coordinator.syncPendingResponses())
    assertEquals(4, recordedRespondCalls.size)
  }

  @Test
  fun refreshAssignedMissions_doesNotOverwriteAssignmentWithPendingLocalUpdates() = runTest {
    val store = InMemoryAssignmentStore()
    store.dao.upsertAssigned(sampleAssignment("asgn-2", BackendAssignmentStatus.ASSIGNED))
    val online = MutableStateFlow(true)
    val apiClient =
      object : BackendAssignmentApiClient {
        override suspend fun fetchMyAssignments(bearerToken: String): BackendAssignmentFetchResult =
          BackendAssignmentFetchResult.Success(
            listOf(
              BackendAssignmentResponseDto(
                id = "asgn-2",
                emergencyId = "emg-1",
                volunteerUserId = "vol-user-1",
                assignedByUserId = "admin-1",
                assignmentStatus = "ASSIGNED",
                assignedAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
              ),
            ),
          )

        override suspend fun respondToAssignment(
          assignmentId: String,
          request: BackendVolunteerRespondRequestDto,
          bearerToken: String,
        ): BackendAssignmentRespondResult =
          BackendAssignmentRespondResult.TransientError(503, "HTTP_503")

        override suspend fun updateAvailability(
          request: BackendVolunteerAvailabilityRequestDto,
          bearerToken: String,
        ): Boolean = true
      }

    val coordinator =
      BackendAssignmentSyncCoordinator(
        assignmentDao = store.dao,
        transactionRunner = store.txRunner,
        apiClient = apiClient,
        authProvider = InMemoryBackendAuthProvider("vol-jwt"),
        connectivityObserver =
          object : InternetConnectivityObserver {
            override val isConnected: StateFlow<Boolean> = online
            override fun refresh(): Boolean = online.value
          },
        baseUrlProvider = { "https://api.meshrescue.example" },
      )

    // Locally reject while server still reports ASSIGNED
    assertTrue(
      coordinator.submitResponseAction("asgn-2", BackendAssignmentStatus.REJECTED, "Ambulance busy")
        is VolunteerAssignmentActionResult.Queued,
    )
    assertTrue(coordinator.refreshAssignedMissions())
    assertEquals(
      BackendAssignmentStatus.REJECTED.name,
      store.dao.getAssignedById("asgn-2")!!.assignmentStatus,
    )
    assertEquals("Ambulance busy", store.dao.getAssignedById("asgn-2")!!.rejectionReason)
  }
}
