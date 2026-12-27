package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
  tableName = "mesh_outbox",
  indices = [
    Index(name = "index_mesh_outbox_state_priority_created", value = ["state", "priority", "created_at_epoch_ms"]),
    Index(name = "index_mesh_outbox_correlation_request_id", value = ["correlation_request_id"]),
  ],
)
data class MeshOutboxEntity(
  @PrimaryKey
  @ColumnInfo(name = "message_id")
  val messageId: String,
  @ColumnInfo(name = "correlation_request_id")
  val correlationRequestId: String,
  @ColumnInfo(name = "priority")
  val priority: Int,
  @ColumnInfo(name = "message_type")
  val messageType: String,
  @ColumnInfo(name = "origin_packet_raw_bytes")
  val originPacketRawBytes: ByteArray,
  @ColumnInfo(name = "hop_count")
  val hopCount: Int,
  @ColumnInfo(name = "max_hops")
  val maxHops: Int,
  @ColumnInfo(name = "initial_ttl_seconds")
  val initialTtlSeconds: Long,
  @ColumnInfo(name = "remaining_ttl_seconds")
  val remainingTtlSeconds: Long,
  @ColumnInfo(name = "previous_hop_header_hash")
  val previousHopHeaderHash: ByteArray,
  @ColumnInfo(name = "relayer_device_id")
  val relayerDeviceId: String,
  @ColumnInfo(name = "relayer_public_key")
  val relayerPublicKey: ByteArray,
  @ColumnInfo(name = "hop_signature")
  val hopSignature: ByteArray,
  @ColumnInfo(name = "created_at_epoch_ms")
  val createdAtEpochMs: Long,
  @ColumnInfo(name = "received_elapsed_ms")
  val receivedElapsedMs: Long,
  @ColumnInfo(name = "last_checkpoint_elapsed_ms")
  val lastCheckpointElapsedMs: Long,
  @ColumnInfo(name = "last_checkpoint_wall_ms")
  val lastCheckpointWallMs: Long,
  @ColumnInfo(name = "retry_count")
  val retryCount: Int,
  @ColumnInfo(name = "next_attempt_at_epoch_ms")
  val nextAttemptAtEpochMs: Long,
  @ColumnInfo(name = "state")
  val state: String,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is MeshOutboxEntity) return false
    return messageId == other.messageId &&
      correlationRequestId == other.correlationRequestId &&
      priority == other.priority &&
      messageType == other.messageType &&
      originPacketRawBytes.contentEquals(other.originPacketRawBytes) &&
      hopCount == other.hopCount &&
      maxHops == other.maxHops &&
      initialTtlSeconds == other.initialTtlSeconds &&
      remainingTtlSeconds == other.remainingTtlSeconds &&
      previousHopHeaderHash.contentEquals(other.previousHopHeaderHash) &&
      relayerDeviceId == other.relayerDeviceId &&
      relayerPublicKey.contentEquals(other.relayerPublicKey) &&
      hopSignature.contentEquals(other.hopSignature) &&
      createdAtEpochMs == other.createdAtEpochMs &&
      receivedElapsedMs == other.receivedElapsedMs &&
      lastCheckpointElapsedMs == other.lastCheckpointElapsedMs &&
      lastCheckpointWallMs == other.lastCheckpointWallMs &&
      retryCount == other.retryCount &&
      nextAttemptAtEpochMs == other.nextAttemptAtEpochMs &&
      state == other.state
  }

  override fun hashCode(): Int {
    var result = messageId.hashCode()
    result = 31 * result + correlationRequestId.hashCode()
    result = 31 * result + priority
    result = 31 * result + messageType.hashCode()
    result = 31 * result + originPacketRawBytes.contentHashCode()
    result = 31 * result + hopCount
    result = 31 * result + maxHops
    result = 31 * result + initialTtlSeconds.hashCode()
    result = 31 * result + remainingTtlSeconds.hashCode()
    result = 31 * result + previousHopHeaderHash.contentHashCode()
    result = 31 * result + relayerDeviceId.hashCode()
    result = 31 * result + relayerPublicKey.contentHashCode()
    result = 31 * result + hopSignature.contentHashCode()
    result = 31 * result + createdAtEpochMs.hashCode()
    result = 31 * result + receivedElapsedMs.hashCode()
    result = 31 * result + lastCheckpointElapsedMs.hashCode()
    result = 31 * result + lastCheckpointWallMs.hashCode()
    result = 31 * result + retryCount
    result = 31 * result + nextAttemptAtEpochMs.hashCode()
    result = 31 * result + state.hashCode()
    return result
  }
}

@Entity(tableName = "seen_messages")
data class SeenMessageEntity(
  @PrimaryKey
  @ColumnInfo(name = "message_id")
  val messageId: String,
  @ColumnInfo(name = "first_seen_at_epoch_ms")
  val firstSeenAtEpochMs: Long,
  @ColumnInfo(name = "remaining_ttl_at_seen_seconds")
  val remainingTtlAtSeenSeconds: Long,
  @ColumnInfo(name = "last_checkpoint_wall_ms")
  val lastCheckpointWallMs: Long,
)

@Entity(
  tableName = "delivery_acks",
  indices = [
    Index(
      name = "index_delivery_acks_unique_tuple",
      value = ["target_message_id", "ack_type", "ack_by_device_id"],
      unique = true,
    ),
    Index(
      name = "index_delivery_acks_correlation_request_id",
      value = ["correlation_request_id"],
    ),
  ],
)
data class DeliveryAckEntity(
  @PrimaryKey
  @ColumnInfo(name = "ack_id")
  val ackId: String,
  @ColumnInfo(name = "target_message_id")
  val targetMessageId: String,
  @ColumnInfo(name = "correlation_request_id")
  val correlationRequestId: String,
  @ColumnInfo(name = "ack_type")
  val ackType: String,
  @ColumnInfo(name = "ack_by_device_id")
  val ackByDeviceId: String,
  @ColumnInfo(name = "created_at_epoch_ms")
  val createdAtEpochMs: Long,
)

@Entity(
  tableName = "peer_relays",
  primaryKeys = ["message_id", "peer_device_id"],
)
data class PeerRelayEntity(
  @ColumnInfo(name = "message_id")
  val messageId: String,
  @ColumnInfo(name = "peer_device_id")
  val peerDeviceId: String,
  @ColumnInfo(name = "relayed_at_epoch_ms")
  val relayedAtEpochMs: Long,
)
