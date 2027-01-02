package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.meshrescue.app.data.local.entity.BackendSyncEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BackendSyncDao {
  @Query("SELECT * FROM backend_sync_records ORDER BY updated_at_epoch_ms DESC")
  fun observeAll(): Flow<List<BackendSyncEntity>>

  @Query("SELECT * FROM backend_sync_records WHERE emergency_request_id = :emergencyRequestId LIMIT 1")
  fun observeByEmergencyId(emergencyRequestId: String): Flow<BackendSyncEntity?>

  @Query("SELECT * FROM backend_sync_records WHERE emergency_request_id = :emergencyRequestId LIMIT 1")
  suspend fun getByEmergencyId(emergencyRequestId: String): BackendSyncEntity?

  @Query(
    """
    SELECT * FROM backend_sync_records
    WHERE origin_message_id = :originMessageId AND origin_device_id = :originDeviceId
    LIMIT 1
    """,
  )
  suspend fun getByOriginIdentity(
    originMessageId: String,
    originDeviceId: String,
  ): BackendSyncEntity?

  @Query(
    """
    SELECT * FROM backend_sync_records
    WHERE sync_state IN ('PENDING', 'RETRY_PENDING')
      AND next_retry_at_epoch_ms <= :nowEpochMs
    ORDER BY updated_at_epoch_ms ASC
    LIMIT :limit
    """,
  )
  suspend fun getEligiblePending(
    nowEpochMs: Long,
    limit: Int,
  ): List<BackendSyncEntity>

  @Query(
    """
    SELECT COUNT(*) FROM backend_sync_records
    WHERE sync_state IN ('PENDING', 'RETRY_PENDING', 'SYNCING')
    """,
  )
  suspend fun countPendingWork(): Int

  @Query(
    """
    UPDATE backend_sync_records
    SET sync_state = 'RETRY_PENDING',
        next_retry_at_epoch_ms = :nextRetryAtEpochMs,
        updated_at_epoch_ms = :nextRetryAtEpochMs
    WHERE sync_state = 'SYNCING' AND updated_at_epoch_ms <= :staleBeforeEpochMs
    """,
  )
  suspend fun recoverStaleSyncing(
    staleBeforeEpochMs: Long,
    nextRetryAtEpochMs: Long,
  ): Int

  @Query(
    """
    UPDATE backend_sync_records
    SET sync_state = 'SYNCING',
        last_attempt_at_epoch_ms = :attemptAtEpochMs,
        updated_at_epoch_ms = :attemptAtEpochMs
    WHERE emergency_request_id = :emergencyRequestId
      AND sync_state IN ('PENDING', 'RETRY_PENDING')
    """,
  )
  suspend fun claimForSyncing(
    emergencyRequestId: String,
    attemptAtEpochMs: Long,
  ): Int

  @Query(
    """
    UPDATE backend_sync_records
    SET next_retry_at_epoch_ms = :nowEpochMs,
        updated_at_epoch_ms = :nowEpochMs
    WHERE sync_state = 'RETRY_PENDING'
      AND last_http_status IN (401, 403)
    """,
  )
  suspend fun resetAuthBlockedRetries(nowEpochMs: Long): Int

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertIfAbsent(entity: BackendSyncEntity): Long

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(entity: BackendSyncEntity)

  @Query("DELETE FROM backend_sync_records WHERE emergency_request_id = :emergencyRequestId")
  suspend fun deleteByEmergencyId(emergencyRequestId: String): Int

  @Query(
    """
    SELECT * FROM backend_sync_records
    WHERE sync_state = 'SYNCED_TO_GATEWAY'
      AND (assignment_status IS NULL OR assignment_status NOT IN ('RESOLVED', 'CANCELLED'))
    ORDER BY updated_at_epoch_ms DESC
    LIMIT :limit
    """,
  )
  suspend fun getSyncedRecordsForStatusRefresh(limit: Int = 20): List<BackendSyncEntity> = emptyList()
}
