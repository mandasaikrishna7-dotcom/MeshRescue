package com.meshrescue.app.data.repository

import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.AckType
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.MeshOutboxRecord
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageType
import com.meshrescue.app.communication.messaging.OutboxState
import com.meshrescue.app.communication.messaging.SeenMessageRecord
import com.meshrescue.app.data.local.dao.DeliveryAckDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.PeerRelayDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.data.local.entity.toRecord
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.repository.AckConfirmationScope
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class RoomMeshQueueRepository(
  private val emergencyDao: EmergencyDao,
  private val meshOutboxDao: MeshOutboxDao,
  private val seenMessageDao: SeenMessageDao,
  private val deliveryAckDao: DeliveryAckDao,
  private val peerRelayDao: PeerRelayDao,
  private val transactionRunner: DatabaseTransactionRunner,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : MeshQueueRepository {

  override suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit> =
    runSafe {
      meshOutboxDao.insert(record.toEntity())
    }

  override suspend fun getMessagesByPriority(
    nowEpochMs: Long,
    limit: Int,
  ): List<MeshOutboxRecord> =
    withContext(ioDispatcher) {
      meshOutboxDao.getPendingReadyByPriority(nowEpochMs, limit).map { it.toRecord() }
    }

  override suspend fun getAllActiveMessages(): List<MeshOutboxRecord> =
    withContext(ioDispatcher) {
      meshOutboxDao.getAllActive().map { it.toRecord() }
    }

  override fun observeActiveMessages(): Flow<List<MeshOutboxRecord>> =
    meshOutboxDao
      .observeActive()
      .map { list -> list.map { it.toRecord() } }
      .flowOn(ioDispatcher)

  override suspend fun isDuplicateMessage(messageId: String): Boolean =
    withContext(ioDispatcher) {
      seenMessageDao.exists(messageId)
    }

  override suspend fun recordSeenMessage(record: SeenMessageRecord): Boolean =
    withContext(ioDispatcher) {
      seenMessageDao.insertIfAbsent(record.toEntity()) != -1L
    }

  override suspend fun recordReceivedEmergencyMessage(
    request: EmergencyRequest,
    seenRecord: SeenMessageRecord,
    forwardRecord: MeshOutboxRecord?,
  ): Result<Boolean> =
    runSafe {
      transactionRunner.runInTransaction {
        val insertedRow = seenMessageDao.insertIfAbsent(seenRecord.toEntity())
        if (insertedRow == -1L) {
          return@runInTransaction false
        }
        val existing = emergencyDao.getById(request.id)?.toDomain()
        val merged = if (existing == null) request else mergeIncomingRequest(existing, request)
        emergencyDao.insert(merged.toEntity())
        if (forwardRecord != null) {
          meshOutboxDao.insert(forwardRecord.toEntity())
        }
        true
      }
    }

  override suspend fun recordAcknowledgement(
    ackId: String,
    ack: DeliveryAckPayload,
    ackByDeviceId: String,
    localDeviceId: String,
    seenRecord: SeenMessageRecord,
    forwardAckRecord: MeshOutboxRecord?,
    updatedLocalDeliveryState: MeshDeliveryState?,
    confirmScope: AckConfirmationScope,
  ): Result<AckPersistenceOutcome> =
    runSafe {
      transactionRunner.runInTransaction {
        if (seenMessageDao.exists(seenRecord.messageId)) {
          return@runInTransaction AckPersistenceOutcome(
            messageInserted = false,
            ackTupleInserted = false,
          )
        }

        val targetOutbox = meshOutboxDao.getById(ack.targetMessageId)
        val existingEmergency = emergencyDao.getById(ack.correlationRequestId)?.toDomain()

        if (targetOutbox != null) {
          if (targetOutbox.correlationRequestId != ack.correlationRequestId) {
            return@runInTransaction AckPersistenceOutcome(
              messageInserted = false,
              ackTupleInserted = false,
              targetMismatchReason = "ACK correlationRequestId does not match target outbox message",
            )
          }
          val outboxOriginId =
            CanonicalMessageCodec.decodeOriginPacket(targetOutbox.originPacketRawBytes).originDeviceId
          if (outboxOriginId != ack.targetOriginDeviceId) {
            return@runInTransaction AckPersistenceOutcome(
              messageInserted = false,
              ackTupleInserted = false,
              targetMismatchReason = "ACK targetOriginDeviceId does not match target message origin",
            )
          }
        }

        if (existingEmergency != null &&
          existingEmergency.originDeviceId.isNotEmpty() &&
          existingEmergency.originDeviceId != ack.targetOriginDeviceId
        ) {
          return@runInTransaction AckPersistenceOutcome(
            messageInserted = false,
            ackTupleInserted = false,
            targetMismatchReason = "ACK targetOriginDeviceId does not match emergency origin",
          )
        }

        if (ack.targetOriginDeviceId == localDeviceId) {
          if (existingEmergency == null || existingEmergency.originDeviceId != localDeviceId) {
            return@runInTransaction AckPersistenceOutcome(
              messageInserted = false,
              ackTupleInserted = false,
              targetMismatchReason = "ACK targets unknown or non-local emergency request",
            )
          }
          if (targetOutbox == null) {
            return@runInTransaction AckPersistenceOutcome(
              messageInserted = false,
              ackTupleInserted = false,
              targetMismatchReason = "ACK targets unknown local outbox message",
            )
          }
        }

        val seenInserted = seenMessageDao.insertIfAbsent(seenRecord.toEntity()) != -1L
        if (!seenInserted) {
          return@runInTransaction AckPersistenceOutcome(
            messageInserted = false,
            ackTupleInserted = false,
          )
        }
        val ackInserted =
          deliveryAckDao.insertIgnore(
            DeliveryAckEntity(
              ackId = ackId,
              targetMessageId = ack.targetMessageId,
              correlationRequestId = ack.correlationRequestId,
              ackType = ack.ackType.name,
              ackByDeviceId = ackByDeviceId,
              createdAtEpochMs = ack.ackCreatedAtEpochMs,
            ),
          ) != -1L

        if (ackInserted) {
          var canAdvanceEmergencyState = true
          when (confirmScope) {
            AckConfirmationScope.EXACT_TARGET_MESSAGE -> {
              if (ack.targetOriginDeviceId == localDeviceId &&
                targetOutbox != null &&
                existingEmergency != null &&
                existingEmergency.originDeviceId == localDeviceId
              ) {
                meshOutboxDao.markConfirmedByMessageId(
                  messageId = ack.targetMessageId,
                  correlationRequestId = ack.correlationRequestId,
                )
                val otherActiveCount =
                  meshOutboxDao.countOtherActiveForRequest(
                    correlationRequestId = ack.correlationRequestId,
                    excludeMessageId = ack.targetMessageId,
                  )
                canAdvanceEmergencyState = otherActiveCount == 0
              } else {
                canAdvanceEmergencyState = false
              }
            }
            AckConfirmationScope.NONE -> Unit
          }

          if (updatedLocalDeliveryState != null &&
            canAdvanceEmergencyState &&
            existingEmergency != null &&
            shouldAdvanceDeliveryState(existingEmergency.meshDeliveryState, updatedLocalDeliveryState)
          ) {
            emergencyDao.updateMeshDeliveryState(
              id = ack.correlationRequestId,
              meshDeliveryState = updatedLocalDeliveryState.name,
              updatedAtEpochMs = seenRecord.firstSeenAtEpochMs,
            )
          }
        }

        if (ackInserted && forwardAckRecord != null) {
          meshOutboxDao.insert(forwardAckRecord.toEntity())
        }

        AckPersistenceOutcome(
          messageInserted = true,
          ackTupleInserted = ackInserted,
        )
      }
    }

  override suspend fun getAcknowledgementsForRequest(correlationRequestId: String): List<DeliveryAckRecord> =
    withContext(ioDispatcher) {
      deliveryAckDao.getForRequest(correlationRequestId).map { it.toRecord() }
    }

  override suspend fun markMessageExpired(
    messageId: String,
    correlationRequestId: String?,
    markEmergencyExpired: Boolean,
    nowEpochMs: Long,
  ): Result<Unit> =
    runSafe {
      transactionRunner.runInTransaction {
        meshOutboxDao.updateState(messageId, OutboxState.EXPIRED.name)
        if (markEmergencyExpired && correlationRequestId != null) {
          val existing = emergencyDao.getById(correlationRequestId)?.toDomain()
          if (existing != null &&
            existing.meshDeliveryState in
            setOf(MeshDeliveryState.QUEUED_FOR_RELAY, MeshDeliveryState.RELAYED_TO_PEER)
          ) {
            emergencyDao.updateMeshDeliveryState(
              id = correlationRequestId,
              meshDeliveryState = MeshDeliveryState.EXPIRED_UNDELIVERED.name,
              updatedAtEpochMs = nowEpochMs,
            )
          }
        }
      }
    }

  override suspend fun markMessageRelayedToPeer(
    messageId: String,
    peerDeviceId: String,
    correlationRequestId: String,
    updateEmergencyToRelayed: Boolean,
    nowEpochMs: Long,
  ): Result<Unit> =
    runSafe {
      transactionRunner.runInTransaction {
        peerRelayDao.insertIgnore(
          PeerRelayEntity(
            messageId = messageId,
            peerDeviceId = peerDeviceId,
            relayedAtEpochMs = nowEpochMs,
          ),
        )
        val currentOutbox = meshOutboxDao.getById(messageId)
        if (currentOutbox != null && currentOutbox.state == OutboxState.PENDING.name) {
          meshOutboxDao.updateState(messageId, OutboxState.RELAYED.name)
        }
        if (updateEmergencyToRelayed) {
          val existing = emergencyDao.getById(correlationRequestId)?.toDomain()
          if (existing != null && existing.meshDeliveryState == MeshDeliveryState.QUEUED_FOR_RELAY) {
            emergencyDao.updateMeshDeliveryState(
              id = correlationRequestId,
              meshDeliveryState = MeshDeliveryState.RELAYED_TO_PEER.name,
              updatedAtEpochMs = nowEpochMs,
            )
          }
        }
      }
    }

  override suspend fun hasRelayedToPeer(
    messageId: String,
    peerDeviceId: String,
  ): Boolean =
    withContext(ioDispatcher) {
      peerRelayDao.exists(messageId, peerDeviceId)
    }

  override suspend fun scheduleRetry(
    messageId: String,
    retryCount: Int,
    nextAttemptAtEpochMs: Long,
  ): Result<Unit> =
    runSafe {
      meshOutboxDao.updateRetrySchedule(messageId, retryCount, nextAttemptAtEpochMs)
    }

  override suspend fun updateTtlCheckpoint(
    messageId: String,
    remainingTtlSeconds: Long,
    hopSignature: ByteArray,
    relayerDeviceId: String,
    relayerPublicKey: ByteArray,
    checkpointElapsedMs: Long,
    checkpointWallMs: Long,
  ): Result<Unit> =
    runSafe {
      val updatedRows =
        meshOutboxDao.updateCheckpoint(
          messageId = messageId,
          remainingTtlSeconds = remainingTtlSeconds,
          hopSignature = hopSignature,
          relayerDeviceId = relayerDeviceId,
          relayerPublicKey = relayerPublicKey,
          lastCheckpointElapsedMs = checkpointElapsedMs,
          lastCheckpointWallMs = checkpointWallMs,
        )
      if (updatedRows == 0) {
        throw NoSuchElementException("Outbox message not found for checkpoint: $messageId")
      }
    }

  override suspend fun purgeExpired(
    nowEpochMs: Long,
    outboxRetentionCutoffEpochMs: Long,
  ): Result<Int> =
    runSafe {
      transactionRunner.runInTransaction {
        val outboxRemoved = meshOutboxDao.deleteExpiredOlderThan(outboxRetentionCutoffEpochMs)
        val seenRemoved = seenMessageDao.deleteExpired(nowEpochMs)
        outboxRemoved + seenRemoved
      }
    }

  private fun mergeIncomingRequest(
    existing: EmergencyRequest,
    incoming: EmergencyRequest,
  ): EmergencyRequest {
    val isIncomingNewerSameOrigin =
      incoming.originDeviceId == existing.originDeviceId &&
        incoming.syncSequence > existing.syncSequence

    val isVerifiedStatusAdvance =
      incoming.inboundTrustState == InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER &&
        statusPrecedence(incoming.status) >= statusPrecedence(existing.status)

    val mergedStatus =
      when {
        isVerifiedStatusAdvance -> incoming.status
        isIncomingNewerSameOrigin -> incoming.status
        else -> existing.status
      }

    val mergedTrust =
      if (existing.inboundTrustState == InboundTrustState.LOCAL_ORIGIN) {
        InboundTrustState.LOCAL_ORIGIN
      } else if (incoming.inboundTrustState == InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER) {
        InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER
      } else {
        existing.inboundTrustState
      }

    val resolvedOriginDeviceId =
      existing.originDeviceId.ifEmpty { incoming.originDeviceId }
    val resolvedOriginMessageId =
      if (isIncomingNewerSameOrigin) {
        incoming.originMessageId.ifEmpty { existing.originMessageId }
      } else {
        existing.originMessageId.ifEmpty { incoming.originMessageId }
      }

    return if (isIncomingNewerSameOrigin) {
      incoming.copy(
        status = mergedStatus,
        originDeviceId = resolvedOriginDeviceId,
        originMessageId = resolvedOriginMessageId,
        inboundTrustState = mergedTrust,
        meshDeliveryState = existing.meshDeliveryState,
      )
    } else {
      existing.copy(
        status = mergedStatus,
        originDeviceId = resolvedOriginDeviceId,
        originMessageId = resolvedOriginMessageId,
        inboundTrustState = mergedTrust,
        updatedAtEpochMs = maxOf(existing.updatedAtEpochMs, incoming.updatedAtEpochMs),
      )
    }
  }

  private fun statusPrecedence(status: EmergencyStatus): Int =
    when (status) {
      EmergencyStatus.SAVED_LOCALLY -> 0
      EmergencyStatus.ACKNOWLEDGED -> 1
      EmergencyStatus.IN_PROGRESS -> 2
      EmergencyStatus.RESOLVED -> 3
      EmergencyStatus.CANCELLED -> 3
    }

  private fun shouldAdvanceDeliveryState(
    current: MeshDeliveryState,
    candidate: MeshDeliveryState,
  ): Boolean {
    fun rank(state: MeshDeliveryState): Int =
      when (state) {
        MeshDeliveryState.NOT_QUEUED -> 0
        MeshDeliveryState.EXPIRED_UNDELIVERED -> 1
        MeshDeliveryState.QUEUED_FOR_RELAY -> 2
        MeshDeliveryState.RELAYED_TO_PEER -> 3
        MeshDeliveryState.CONFIRMED_BY_RESPONDER -> 4
        MeshDeliveryState.SYNCED_TO_GATEWAY -> 5
      }
    return rank(candidate) > rank(current)
  }

  private suspend inline fun <T> runSafe(crossinline block: suspend () -> T): Result<T> =
    withContext(ioDispatcher) {
      try {
        Result.success(block())
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Result.failure(e)
      }
    }
}
