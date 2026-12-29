package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MeshOutboxDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(entity: MeshOutboxEntity)

  @Update
  suspend fun update(entity: MeshOutboxEntity): Int

  @Query("SELECT * FROM mesh_outbox WHERE message_id = :messageId LIMIT 1")
  suspend fun getById(messageId: String): MeshOutboxEntity?

  @Query(
    """
    SELECT * FROM mesh_outbox
    WHERE state IN ('PENDING', 'RELAYED') AND next_attempt_at_epoch_ms <= :nowEpochMs
    ORDER BY priority ASC, created_at_epoch_ms ASC
    LIMIT :limit
    """,
  )
  suspend fun getPendingReadyByPriority(
    nowEpochMs: Long,
    limit: Int,
  ): List<MeshOutboxEntity>

  @Query(
    """
    SELECT * FROM mesh_outbox
    WHERE state IN ('PENDING', 'RELAYED')
    ORDER BY priority ASC, created_at_epoch_ms ASC
    """,
  )
  suspend fun getAllActive(): List<MeshOutboxEntity>

  @Query(
    """
    SELECT * FROM mesh_outbox
    WHERE state IN ('PENDING', 'RELAYED')
    ORDER BY priority ASC, created_at_epoch_ms ASC
    """,
  )
  fun observeActive(): Flow<List<MeshOutboxEntity>>

  @Query("UPDATE mesh_outbox SET state = :state WHERE message_id = :messageId")
  suspend fun updateState(
    messageId: String,
    state: String,
  ): Int

  @Query(
    """
    UPDATE mesh_outbox
    SET state = 'CONFIRMED'
    WHERE message_id = :messageId
      AND correlation_request_id = :correlationRequestId
      AND state IN ('PENDING', 'RELAYED')
    """,
  )
  suspend fun markConfirmedByMessageId(
    messageId: String,
    correlationRequestId: String,
  ): Int

  @Query(
    """
    SELECT COUNT(*)
    FROM mesh_outbox
    WHERE correlation_request_id = :correlationRequestId
      AND message_id != :excludeMessageId
      AND message_type IN ('SOS_ALERT', 'EMERGENCY_REQUEST')
      AND state IN ('PENDING', 'RELAYED')
    """,
  )
  suspend fun countOtherActiveForRequest(
    correlationRequestId: String,
    excludeMessageId: String,
  ): Int

  @Query(
    "UPDATE mesh_outbox SET retry_count = :retryCount, next_attempt_at_epoch_ms = :nextAttemptAtEpochMs WHERE message_id = :messageId",
  )
  suspend fun updateRetrySchedule(
    messageId: String,
    retryCount: Int,
    nextAttemptAtEpochMs: Long,
  ): Int

  @Query(
    """
    UPDATE mesh_outbox
    SET remaining_ttl_seconds = :remainingTtlSeconds,
        hop_signature = :hopSignature,
        relayer_device_id = :relayerDeviceId,
        relayer_public_key = :relayerPublicKey,
        last_checkpoint_elapsed_ms = :lastCheckpointElapsedMs,
        last_checkpoint_wall_ms = :lastCheckpointWallMs
    WHERE message_id = :messageId
    """,
  )
  suspend fun updateCheckpoint(
    messageId: String,
    remainingTtlSeconds: Long,
    hopSignature: ByteArray,
    relayerDeviceId: String,
    relayerPublicKey: ByteArray,
    lastCheckpointElapsedMs: Long,
    lastCheckpointWallMs: Long,
  ): Int

  @Query("DELETE FROM mesh_outbox WHERE state = 'EXPIRED' AND created_at_epoch_ms <= :cutoffEpochMs")
  suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long): Int
}

@Dao
interface SeenMessageDao {
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertIfAbsent(entity: SeenMessageEntity): Long

  @Query("SELECT EXISTS(SELECT 1 FROM seen_messages WHERE message_id = :messageId)")
  suspend fun exists(messageId: String): Boolean

  @Query("SELECT message_id FROM seen_messages")
  suspend fun getAllMessageIds(): List<String>

  @Query(
    "DELETE FROM seen_messages WHERE (last_checkpoint_wall_ms + (remaining_ttl_at_seen_seconds * 1000)) <= :nowEpochMs",
  )
  suspend fun deleteExpired(nowEpochMs: Long): Int
}

@Dao
interface DeliveryAckDao {
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertIgnore(entity: DeliveryAckEntity): Long

  @Query(
    "SELECT * FROM delivery_acks WHERE correlation_request_id = :correlationRequestId ORDER BY created_at_epoch_ms DESC",
  )
  suspend fun getForRequest(correlationRequestId: String): List<DeliveryAckEntity>

  @Query(
    """
    SELECT EXISTS(
      SELECT 1 FROM delivery_acks
      WHERE target_message_id = :targetMessageId
        AND ack_type = :ackType
        AND ack_by_device_id = :ackByDeviceId
    )
    """,
  )
  suspend fun exists(
    targetMessageId: String,
    ackType: String,
    ackByDeviceId: String,
  ): Boolean
}

@Dao
interface PeerRelayDao {
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertIgnore(entity: PeerRelayEntity): Long

  @Query(
    "SELECT EXISTS(SELECT 1 FROM peer_relays WHERE message_id = :messageId AND peer_device_id = :peerDeviceId)",
  )
  suspend fun exists(
    messageId: String,
    peerDeviceId: String,
  ): Boolean

  @Query("SELECT peer_device_id FROM peer_relays WHERE message_id = :messageId")
  suspend fun getRelayedPeerIds(messageId: String): List<String>
}
