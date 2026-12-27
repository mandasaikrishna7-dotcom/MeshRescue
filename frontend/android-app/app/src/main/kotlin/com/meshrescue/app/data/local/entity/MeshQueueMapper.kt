package com.meshrescue.app.data.local.entity

import com.meshrescue.app.communication.messaging.AckType
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.MeshOutboxRecord
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageType
import com.meshrescue.app.communication.messaging.OutboxState
import com.meshrescue.app.communication.messaging.SeenMessageRecord

fun MeshOutboxRecord.toEntity(): MeshOutboxEntity =
  MeshOutboxEntity(
    messageId = messageId,
    correlationRequestId = correlationRequestId,
    priority = priority.rank,
    messageType = messageType.name,
    originPacketRawBytes = originPacketRawBytes,
    hopCount = hopCount,
    maxHops = maxHops,
    initialTtlSeconds = initialTtlSeconds,
    remainingTtlSeconds = remainingTtlSeconds,
    previousHopHeaderHash = previousHopHeaderHash,
    relayerDeviceId = relayerDeviceId,
    relayerPublicKey = relayerPublicKey,
    hopSignature = hopSignature,
    createdAtEpochMs = createdAtEpochMs,
    receivedElapsedMs = receivedElapsedMs,
    lastCheckpointElapsedMs = lastCheckpointElapsedMs,
    lastCheckpointWallMs = lastCheckpointWallMs,
    retryCount = retryCount,
    nextAttemptAtEpochMs = nextAttemptAtEpochMs,
    state = state.name,
  )

fun MeshOutboxEntity.toRecord(): MeshOutboxRecord =
  MeshOutboxRecord(
    messageId = messageId,
    correlationRequestId = correlationRequestId,
    priority = MessagePriority.fromRank(priority),
    messageType =
      enumValues<MessageType>().firstOrNull { it.name == messageType }
        ?: MessageType.EMERGENCY_REQUEST,
    originPacketRawBytes = originPacketRawBytes,
    hopCount = hopCount,
    maxHops = maxHops,
    initialTtlSeconds = initialTtlSeconds,
    remainingTtlSeconds = remainingTtlSeconds,
    previousHopHeaderHash = previousHopHeaderHash,
    relayerDeviceId = relayerDeviceId,
    relayerPublicKey = relayerPublicKey,
    hopSignature = hopSignature,
    createdAtEpochMs = createdAtEpochMs,
    receivedElapsedMs = receivedElapsedMs,
    lastCheckpointElapsedMs = lastCheckpointElapsedMs,
    lastCheckpointWallMs = lastCheckpointWallMs,
    retryCount = retryCount,
    nextAttemptAtEpochMs = nextAttemptAtEpochMs,
    state = enumValues<OutboxState>().firstOrNull { it.name == state } ?: OutboxState.PENDING,
  )

fun SeenMessageRecord.toEntity(): SeenMessageEntity =
  SeenMessageEntity(
    messageId = messageId,
    firstSeenAtEpochMs = firstSeenAtEpochMs,
    remainingTtlAtSeenSeconds = remainingTtlAtSeenSeconds,
    lastCheckpointWallMs = lastCheckpointWallMs,
  )

fun DeliveryAckEntity.toRecord(): DeliveryAckRecord =
  DeliveryAckRecord(
    ackId = ackId,
    targetMessageId = targetMessageId,
    correlationRequestId = correlationRequestId,
    ackType = enumValues<AckType>().firstOrNull { it.name == ackType } ?: AckType.PEER_RELAY,
    ackByDeviceId = ackByDeviceId,
    createdAtEpochMs = createdAtEpochMs,
  )
