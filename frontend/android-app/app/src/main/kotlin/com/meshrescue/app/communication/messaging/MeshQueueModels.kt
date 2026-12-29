package com.meshrescue.app.communication.messaging

data class MeshOutboxRecord(
  val messageId: String,
  val correlationRequestId: String,
  val priority: MessagePriority,
  val messageType: MessageType,
  val originPacketRawBytes: ByteArray,
  val hopCount: Int,
  val maxHops: Int,
  val initialTtlSeconds: Long,
  val remainingTtlSeconds: Long,
  val previousHopHeaderHash: ByteArray,
  val relayerDeviceId: String,
  val relayerPublicKey: ByteArray,
  val hopSignature: ByteArray,
  val createdAtEpochMs: Long,
  val receivedElapsedMs: Long,
  val lastCheckpointElapsedMs: Long,
  val lastCheckpointWallMs: Long,
  val retryCount: Int,
  val nextAttemptAtEpochMs: Long,
  val state: OutboxState,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is MeshOutboxRecord) return false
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
    result = 31 * result + priority.hashCode()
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

data class SeenMessageRecord(
  val messageId: String,
  val firstSeenAtEpochMs: Long,
  val remainingTtlAtSeenSeconds: Long,
  val lastCheckpointWallMs: Long,
)

data class DeliveryAckRecord(
  val ackId: String,
  val targetMessageId: String,
  val correlationRequestId: String,
  val ackType: AckType,
  val ackByDeviceId: String,
  val createdAtEpochMs: Long,
)

data class AckPersistenceOutcome(
  val messageInserted: Boolean,
  val ackTupleInserted: Boolean,
  val targetMismatchReason: String? = null,
)

data class StatusUpdatePersistenceOutcome(
  val messageInserted: Boolean,
  val trackingUpdated: Boolean,
  val rejectionReason: String? = null,
)
