package com.meshrescue.app.communication.messaging

import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.UserRole

enum class MessageType {
  SOS_ALERT,
  EMERGENCY_REQUEST,
  REQUEST_STATUS_UPDATE,
  DELIVERY_ACK,
}

enum class MessagePriority(val rank: Int) {
  CRITICAL(0),
  HIGH(1),
  NORMAL(2),
  LOW(3),
  ;

  companion object {
    fun fromRank(rank: Int): MessagePriority =
      entries.firstOrNull { it.rank == rank } ?: NORMAL
  }
}

enum class AckType {
  PEER_RELAY,
  RESPONDER_RECEIVED,
  GATEWAY_SYNCED,
}

enum class OutboxState {
  PENDING,
  RELAYED,
  CONFIRMED,
  EXPIRED,
}

data class EmergencyPayload(
  val requestId: String,
  val category: EmergencyCategory,
  val severity: EmergencySeverity,
  val affectedPeople: Int,
  val locationNote: String,
  val details: String,
  val status: EmergencyStatus,
  val updatedAtEpochMs: Long,
)

data class DeliveryAckPayload(
  val targetMessageId: String,
  val correlationRequestId: String,
  val targetOriginDeviceId: String,
  val ackType: AckType,
  val ackCreatedAtEpochMs: Long,
)

data class StatusUpdatePayload(
  val correlationRequestId: String,
  val targetOriginMessageId: String,
  val targetOriginDeviceId: String,
  val status: EmergencyStatus,
  val updatedAtEpochMs: Long,
)

data class OriginSignedPacket(
  val protocolVersion: Int = PROTOCOL_VERSION_1,
  val messageId: String,
  val correlationRequestId: String,
  val originDeviceId: String,
  val originPublicKey: ByteArray,
  val senderRole: UserRole,
  val authorityCert: ByteArray? = null,
  val messageType: MessageType,
  val priority: MessagePriority,
  val originCreatedAtEpochMs: Long,
  val initialTtlSeconds: Long,
  val maxHops: Int,
  val sequenceNumber: Long,
  val payloadBytes: ByteArray,
  val originSignature: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is OriginSignedPacket) return false
    return protocolVersion == other.protocolVersion &&
      messageId == other.messageId &&
      correlationRequestId == other.correlationRequestId &&
      originDeviceId == other.originDeviceId &&
      originPublicKey.contentEquals(other.originPublicKey) &&
      senderRole == other.senderRole &&
      nullableBytesEqual(authorityCert, other.authorityCert) &&
      messageType == other.messageType &&
      priority == other.priority &&
      originCreatedAtEpochMs == other.originCreatedAtEpochMs &&
      initialTtlSeconds == other.initialTtlSeconds &&
      maxHops == other.maxHops &&
      sequenceNumber == other.sequenceNumber &&
      payloadBytes.contentEquals(other.payloadBytes) &&
      originSignature.contentEquals(other.originSignature)
  }

  override fun hashCode(): Int {
    var result = protocolVersion
    result = 31 * result + messageId.hashCode()
    result = 31 * result + correlationRequestId.hashCode()
    result = 31 * result + originDeviceId.hashCode()
    result = 31 * result + originPublicKey.contentHashCode()
    result = 31 * result + senderRole.hashCode()
    result = 31 * result + (authorityCert?.contentHashCode() ?: 0)
    result = 31 * result + messageType.hashCode()
    result = 31 * result + priority.hashCode()
    result = 31 * result + originCreatedAtEpochMs.hashCode()
    result = 31 * result + initialTtlSeconds.hashCode()
    result = 31 * result + maxHops
    result = 31 * result + sequenceNumber.hashCode()
    result = 31 * result + payloadBytes.contentHashCode()
    result = 31 * result + originSignature.contentHashCode()
    return result
  }

  companion object {
    const val PROTOCOL_VERSION_1 = 1
  }
}

data class MutableHopHeader(
  val hopCount: Int,
  val remainingTtlSeconds: Long,
  val relayerDeviceId: String,
  val relayerPublicKey: ByteArray,
  val previousHopHeaderHash: ByteArray,
  val hopSignature: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is MutableHopHeader) return false
    return hopCount == other.hopCount &&
      remainingTtlSeconds == other.remainingTtlSeconds &&
      relayerDeviceId == other.relayerDeviceId &&
      relayerPublicKey.contentEquals(other.relayerPublicKey) &&
      previousHopHeaderHash.contentEquals(other.previousHopHeaderHash) &&
      hopSignature.contentEquals(other.hopSignature)
  }

  override fun hashCode(): Int {
    var result = hopCount
    result = 31 * result + remainingTtlSeconds.hashCode()
    result = 31 * result + relayerDeviceId.hashCode()
    result = 31 * result + relayerPublicKey.contentHashCode()
    result = 31 * result + previousHopHeaderHash.contentHashCode()
    result = 31 * result + hopSignature.contentHashCode()
    return result
  }
}

data class MeshEnvelope(
  val originPacket: OriginSignedPacket,
  val hopHeader: MutableHopHeader,
  val originPacketRawBytes: ByteArray? = null,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is MeshEnvelope) return false
    return originPacket == other.originPacket &&
      hopHeader == other.hopHeader &&
      nullableBytesEqual(originPacketRawBytes, other.originPacketRawBytes)
  }

  override fun hashCode(): Int {
    var result = originPacket.hashCode()
    result = 31 * result + hopHeader.hashCode()
    result = 31 * result + (originPacketRawBytes?.contentHashCode() ?: 0)
    return result
  }
}

private fun nullableBytesEqual(
  first: ByteArray?,
  second: ByteArray?,
): Boolean =
  when {
    first === second -> true
    first == null || second == null -> false
    else -> first.contentEquals(second)
  }
