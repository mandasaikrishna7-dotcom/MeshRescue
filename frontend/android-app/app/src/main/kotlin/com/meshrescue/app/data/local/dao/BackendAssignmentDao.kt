package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.meshrescue.app.data.local.entity.BackendAssignmentEntity
import com.meshrescue.app.data.local.entity.PendingAssignmentResponseEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BackendAssignmentDao {
  @Query("SELECT * FROM backend_assignments ORDER BY synced_at_epoch_ms DESC")
  fun observeAllAssigned(): Flow<List<BackendAssignmentEntity>>

  @Query("SELECT * FROM backend_assignments WHERE assignment_id = :assignmentId LIMIT 1")
  suspend fun getAssignedById(assignmentId: String): BackendAssignmentEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertAssigned(entity: BackendAssignmentEntity)

  @Query(
    """
    SELECT * FROM pending_volunteer_responses
    WHERE sync_state IN ('PENDING', 'RETRY_PENDING')
    ORDER BY created_at_epoch_ms ASC
    """,
  )
  fun observePendingResponses(): Flow<List<PendingAssignmentResponseEntity>>

  @Query(
    """
    SELECT * FROM pending_volunteer_responses
    WHERE sync_state IN ('PENDING', 'RETRY_PENDING')
      AND next_retry_at_epoch_ms <= :nowEpochMs
    ORDER BY created_at_epoch_ms ASC
    LIMIT :limit
    """,
  )
  suspend fun getEligiblePendingResponses(
    nowEpochMs: Long,
    limit: Int = 20,
  ): List<PendingAssignmentResponseEntity>

  @Query(
    """
    SELECT COUNT(*) FROM pending_volunteer_responses
    WHERE sync_state IN ('PENDING', 'RETRY_PENDING')
    """,
  )
  suspend fun countPendingResponses(): Int

  @Query(
    """
    SELECT COUNT(*) FROM pending_volunteer_responses
    WHERE assignment_id = :assignmentId
      AND sync_state IN ('PENDING', 'RETRY_PENDING')
    """,
  )
  suspend fun countPendingForAssignment(assignmentId: String): Int

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertPendingResponseIfAbsent(entity: PendingAssignmentResponseEntity): Long

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertPendingResponse(entity: PendingAssignmentResponseEntity)

  @Query(
    """
    UPDATE pending_volunteer_responses
    SET next_retry_at_epoch_ms = :nowEpochMs
    WHERE sync_state = 'RETRY_PENDING'
    """,
  )
  suspend fun resetPendingRetrySchedules(nowEpochMs: Long): Int
}
