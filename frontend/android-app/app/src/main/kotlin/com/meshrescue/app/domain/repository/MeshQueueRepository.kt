package com.meshrescue.app.domain.repository

import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.MeshOutboxRecord
import com.meshrescue.app.communication.messaging.SeenMessageRecord
import com.meshrescue.app.communication.messaging.StatusUpdatePayload
import com.meshrescue.app.communication.messaging.StatusUpdatePersistenceOutcome
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

enum class AckConfirmationScope {
  NONE,
  EXACT_TARGET_MESSAGE,
}

interface MeshQueueRepository {
  suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit>

  suspend fun getMessagesByPriority(
    nowEpochMs: Long,
    limit: Int = 50,
  ): List<MeshOutboxRecord>

  suspend fun getAllActiveMessages(): List<MeshOutboxRecord>

  fun observeActiveMessages(): Flow<List<MeshOutboxRecord>>

  suspend fun isDuplicateMessage(messageId: String): Boolean

  suspend fun recordSeenMessage(record: SeenMessageRecord): Boolean

  suspend fun recordReceivedEmergencyMessage(
    request: EmergencyRequest,
    seenRecord: SeenMessageRecord,
    forwardRecord: MeshOutboxRecord?,
  ): Result<Boolean>

  suspend fun recordAcknowledgement(
    ackId: String,
    ack: DeliveryAckPayload,
    ackByDeviceId: String,
    localDeviceId: String,
    seenRecord: SeenMessageRecord,
    forwardAckRecord: MeshOutboxRecord?,
    updatedLocalDeliveryState: MeshDeliveryState?,
    confirmScope: AckConfirmationScope,
  ): Result<AckPersistenceOutcome>

  suspend fun recordStatusUpdate(
    updateId: String,
    statusUpdate: StatusUpdatePayload,
    responderDeviceId: String,
    authorityTrustState: InboundTrustState,
    sequenceNumber: Long,
    localDeviceId: String,
    seenRecord: SeenMessageRecord,
    forwardRecord: MeshOutboxRecord?,
    receivedAtEpochMs: Long,
  ): Result<StatusUpdatePersistenceOutcome> =
    Result.failure(UnsupportedOperationException("Status update persistence not configured"))

  suspend fun getResponseTrackingForRequest(emergencyRequestId: String): CitizenEmergencyTracking? = null

  fun observeResponseTracking(): Flow<List<CitizenEmergencyTracking>> = flowOf(emptyList())

  suspend fun getAcknowledgementsForRequest(correlationRequestId: String): List<DeliveryAckRecord>

  suspend fun markMessageExpired(
    messageId: String,
    correlationRequestId: String?,
    markEmergencyExpired: Boolean,
    nowEpochMs: Long,
  ): Result<Unit>

  suspend fun markMessageRelayedToPeer(
    messageId: String,
    peerDeviceId: String,
    correlationRequestId: String,
    updateEmergencyToRelayed: Boolean,
    nowEpochMs: Long,
  ): Result<Unit>

  suspend fun hasRelayedToPeer(
    messageId: String,
    peerDeviceId: String,
  ): Boolean

  suspend fun scheduleRetry(
    messageId: String,
    retryCount: Int,
    nextAttemptAtEpochMs: Long,
  ): Result<Unit>

  suspend fun updateTtlCheckpoint(
    messageId: String,
    remainingTtlSeconds: Long,
    hopSignature: ByteArray,
    relayerDeviceId: String,
    relayerPublicKey: ByteArray,
    checkpointElapsedMs: Long,
    checkpointWallMs: Long,
  ): Result<Unit>

  suspend fun purgeExpired(
    nowEpochMs: Long,
    outboxRetentionCutoffEpochMs: Long,
  ): Result<Int>
}
