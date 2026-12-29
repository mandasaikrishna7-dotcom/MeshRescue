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
import com.meshrescue.app.communication.messaging.StatusUpdatePayload
import com.meshrescue.app.communication.messaging.StatusUpdatePersistenceOutcome
import com.meshrescue.app.data.local.dao.DeliveryAckDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.PeerRelayDao
import com.meshrescue.app.data.local.dao.ResponderTrackingDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.ResponderTrackingEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.data.local.entity.toRecord
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderResponseStatus
import com.meshrescue.app.domain.repository.AckConfirmationScope
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
  private val responderTrackingDao: ResponderTrackingDao? = null,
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

          if (ack.ackType == AckType.RESPONDER_RECEIVED &&
            ack.targetOriginDeviceId == localDeviceId &&
            targetOutbox != null &&
            existingEmergency != null &&
            existingEmergency.originDeviceId == localDeviceId &&
            existingEmergency.inboundTrustState == InboundTrustState.LOCAL_ORIGIN &&
            responderTrackingDao != null
          ) {
            val existingTracking = responderTrackingDao.getByEmergencyId(ack.correlationRequestId)
            val currentRank =
              existingTracking?.let { responseStatusRank(it.responseStatus) } ?: 0
            if (ResponderResponseStatus.RECEIVED_BY_RESPONDER.rank > currentRank) {
              responderTrackingDao.upsert(
                ResponderTrackingEntity(
                  emergencyRequestId = ack.correlationRequestId,
                  responderDeviceId = ackByDeviceId,
                  verifiedAuthorityState = InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER.name,
                  responseStatus = ResponderResponseStatus.RECEIVED_BY_RESPONDER.name,
                  receivedAtEpochMs = seenRecord.firstSeenAtEpochMs,
                  statusUpdateMessageId = ackId,
                  sequenceNumber = 0L,
                  statusUpdatedAtEpochMs = ack.ackCreatedAtEpochMs,
                ),
              )
            }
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

  override suspend fun recordStatusUpdate(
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
    runSafe {
      require(authorityTrustState == InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER) {
        "Only verified responder authority may be persisted for status updates"
      }
      require(sequenceNumber > 0L) { "Status update sequenceNumber must be positive" }
      val targetResponseStatus =
        toResponderResponseStatusOrNull(statusUpdate.status)
          ?: return@runSafe StatusUpdatePersistenceOutcome(
            messageInserted = false,
            trackingUpdated = false,
            rejectionReason = "Unsupported status update state: ${statusUpdate.status}",
          )

      transactionRunner.runInTransaction {
        if (seenMessageDao.exists(seenRecord.messageId)) {
          return@runInTransaction StatusUpdatePersistenceOutcome(
            messageInserted = false,
            trackingUpdated = false,
          )
        }

        val existingEmergency = emergencyDao.getById(statusUpdate.correlationRequestId)?.toDomain()
        val isForThisDevice = statusUpdate.targetOriginDeviceId == localDeviceId

        if (isForThisDevice) {
          if (existingEmergency == null) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
              rejectionReason = "Status update targets unknown emergency request",
            )
          }
          if (existingEmergency.originDeviceId != localDeviceId ||
            existingEmergency.inboundTrustState != InboundTrustState.LOCAL_ORIGIN
          ) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
              rejectionReason = "Status update does not target this device's original SOS",
            )
          }
          if (existingEmergency.originMessageId.isBlank() ||
            existingEmergency.originMessageId != statusUpdate.targetOriginMessageId
          ) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
              rejectionReason = "Status update original citizen message identity mismatch",
            )
          }

          val targetOutbox = meshOutboxDao.getById(statusUpdate.targetOriginMessageId)
          if (targetOutbox != null) {
            if (targetOutbox.correlationRequestId != statusUpdate.correlationRequestId) {
              return@runInTransaction StatusUpdatePersistenceOutcome(
                messageInserted = false,
                trackingUpdated = false,
                rejectionReason = "Original outbox correlationRequestId mismatch",
              )
            }
            val originPacket = CanonicalMessageCodec.decodeOriginPacket(targetOutbox.originPacketRawBytes)
            if (originPacket.originDeviceId != localDeviceId ||
              originPacket.messageId != statusUpdate.targetOriginMessageId ||
              originPacket.correlationRequestId != statusUpdate.correlationRequestId
            ) {
              return@runInTransaction StatusUpdatePersistenceOutcome(
                messageInserted = false,
                trackingUpdated = false,
                rejectionReason = "Original outbox packet identity mismatch",
              )
            }
          }

          val trackingDao =
            responderTrackingDao
              ?: throw IllegalStateException("ResponderTrackingDao not configured")

          if (existingEmergency.status == EmergencyStatus.CANCELLED) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
              rejectionReason = "Cannot apply responder status update to cancelled emergency",
            )
          }

          val existingTracking = trackingDao.getByEmergencyId(statusUpdate.correlationRequestId)
          val currentRank =
            maxOf(
              existingTracking?.let { responseStatusRank(it.responseStatus) } ?: 0,
              emergencyStatusToResponseRank(existingEmergency.status),
            )
          if (targetResponseStatus.rank <= currentRank) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
              rejectionReason =
                "Invalid or out-of-order status transition from rank=$currentRank to ${targetResponseStatus.name}",
            )
          }
          if (existingTracking != null &&
            existingTracking.sequenceNumber > 0L &&
            sequenceNumber <= existingTracking.sequenceNumber
          ) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
              rejectionReason =
                "Stale status update sequenceNumber=$sequenceNumber <= ${existingTracking.sequenceNumber}",
            )
          }

          val seenInserted = seenMessageDao.insertIfAbsent(seenRecord.toEntity()) != -1L
          if (!seenInserted) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
            )
          }

          trackingDao.upsert(
            ResponderTrackingEntity(
              emergencyRequestId = statusUpdate.correlationRequestId,
              responderDeviceId = responderDeviceId,
              verifiedAuthorityState = authorityTrustState.name,
              responseStatus = targetResponseStatus.name,
              receivedAtEpochMs = receivedAtEpochMs,
              statusUpdateMessageId = updateId,
              sequenceNumber = sequenceNumber,
              statusUpdatedAtEpochMs = statusUpdate.updatedAtEpochMs,
            ),
          )

          val updatedEmergency =
            existingEmergency.copy(
              status = statusUpdate.status,
              updatedAtEpochMs = maxOf(existingEmergency.updatedAtEpochMs, receivedAtEpochMs),
              syncSequence = maxOf(existingEmergency.syncSequence, sequenceNumber),
              // Explicitly preserve citizen SOS identity, trust state, delivery state, and details.
              originDeviceId = existingEmergency.originDeviceId,
              originMessageId = existingEmergency.originMessageId,
              inboundTrustState = existingEmergency.inboundTrustState,
              meshDeliveryState = existingEmergency.meshDeliveryState,
            )
          val updatedRows = emergencyDao.update(updatedEmergency.toEntity())
          if (updatedRows == 0) {
            throw IllegalStateException("Emergency request disappeared during status update transaction")
          }

          StatusUpdatePersistenceOutcome(
            messageInserted = true,
            trackingUpdated = true,
          )
        } else {
          if (existingEmergency != null) {
            if (existingEmergency.originDeviceId == localDeviceId) {
              return@runInTransaction StatusUpdatePersistenceOutcome(
                messageInserted = false,
                trackingUpdated = false,
                rejectionReason = "Status update citizen origin identity mismatch for local emergency",
              )
            }
            if (existingEmergency.originDeviceId.isNotEmpty() &&
              existingEmergency.originDeviceId != statusUpdate.targetOriginDeviceId
            ) {
              return@runInTransaction StatusUpdatePersistenceOutcome(
                messageInserted = false,
                trackingUpdated = false,
                rejectionReason = "Status update targetOriginDeviceId does not match known emergency",
              )
            }
            if (existingEmergency.originMessageId.isNotEmpty() &&
              existingEmergency.originMessageId != statusUpdate.targetOriginMessageId
            ) {
              return@runInTransaction StatusUpdatePersistenceOutcome(
                messageInserted = false,
                trackingUpdated = false,
                rejectionReason = "Status update targetOriginMessageId does not match known emergency",
              )
            }
          }

          val seenInserted = seenMessageDao.insertIfAbsent(seenRecord.toEntity()) != -1L
          if (!seenInserted) {
            return@runInTransaction StatusUpdatePersistenceOutcome(
              messageInserted = false,
              trackingUpdated = false,
            )
          }

          if (existingEmergency != null &&
            existingEmergency.status != EmergencyStatus.CANCELLED &&
            targetResponseStatus.rank > emergencyStatusToResponseRank(existingEmergency.status)
          ) {
            emergencyDao.update(
              existingEmergency.copy(
                status = statusUpdate.status,
                updatedAtEpochMs = maxOf(existingEmergency.updatedAtEpochMs, receivedAtEpochMs),
                syncSequence = maxOf(existingEmergency.syncSequence, sequenceNumber),
                originDeviceId = existingEmergency.originDeviceId,
                originMessageId = existingEmergency.originMessageId,
                inboundTrustState = existingEmergency.inboundTrustState,
                meshDeliveryState = existingEmergency.meshDeliveryState,
              ).toEntity(),
            )
          }

          if (forwardRecord != null) {
            meshOutboxDao.insert(forwardRecord.toEntity())
          }

          StatusUpdatePersistenceOutcome(
            messageInserted = true,
            trackingUpdated = false,
          )
        }
      }
    }

  override suspend fun getResponseTrackingForRequest(emergencyRequestId: String): CitizenEmergencyTracking? =
    withContext(ioDispatcher) {
      responderTrackingDao?.getByEmergencyId(emergencyRequestId)?.toDomain()
    }

  override fun observeResponseTracking(): Flow<List<CitizenEmergencyTracking>> =
    responderTrackingDao
      ?.observeAll()
      ?.map { list -> list.map { it.toDomain() } }
      ?.flowOn(ioDispatcher)
      ?: flowOf(emptyList())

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

  private fun toResponderResponseStatusOrNull(status: EmergencyStatus): ResponderResponseStatus? =
    when (status) {
      EmergencyStatus.ACKNOWLEDGED -> ResponderResponseStatus.ACKNOWLEDGED
      EmergencyStatus.IN_PROGRESS -> ResponderResponseStatus.IN_PROGRESS
      EmergencyStatus.RESOLVED -> ResponderResponseStatus.RESOLVED
      EmergencyStatus.SAVED_LOCALLY,
      EmergencyStatus.CANCELLED,
      -> null
    }

  private fun responseStatusRank(rawStatus: String): Int =
    enumValues<ResponderResponseStatus>().firstOrNull { it.name == rawStatus }?.rank ?: 0

  private fun emergencyStatusToResponseRank(status: EmergencyStatus): Int =
    when (status) {
      EmergencyStatus.SAVED_LOCALLY -> 0
      EmergencyStatus.ACKNOWLEDGED -> ResponderResponseStatus.ACKNOWLEDGED.rank
      EmergencyStatus.IN_PROGRESS -> ResponderResponseStatus.IN_PROGRESS.rank
      EmergencyStatus.RESOLVED -> ResponderResponseStatus.RESOLVED.rank
      EmergencyStatus.CANCELLED -> ResponderResponseStatus.RESOLVED.rank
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
