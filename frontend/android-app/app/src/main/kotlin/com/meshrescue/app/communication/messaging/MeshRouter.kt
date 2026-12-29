package com.meshrescue.app.communication.messaging

import android.os.SystemClock
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.AckConfirmationScope
import com.meshrescue.app.domain.repository.MeshQueueRepository

sealed interface IncomingMessageOutcome {
  data class Accepted(
    val messageId: String,
    val forwardedForRelay: Boolean,
  ) : IncomingMessageOutcome

  data class RejectedDuplicate(val messageId: String) : IncomingMessageOutcome

  data class RejectedExpired(val messageId: String) : IncomingMessageOutcome

  data class RejectedMaxHops(val messageId: String) : IncomingMessageOutcome

  data class RejectedInvalid(val reason: String) : IncomingMessageOutcome
}

class MeshRouter(
  private val queueRepository: MeshQueueRepository,
  private val signer: MessageSigner,
  private val securityProcessor: EnvelopeSecurityProcessor = EnvelopeSecurityProcessor(),
  private val authorityVerifier: AuthorityTrustVerifier = BundledAgencyTrustVerifier(),
  private val uuidGenerator: UuidV7Generator = UuidV7Generator(),
  private val wallClockProvider: () -> Long = System::currentTimeMillis,
  private val elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime,
  private val seenCacheCapacity: Int = DEFAULT_SEEN_CACHE_CAPACITY,
) {
  private val seenLruCache =
    object : LinkedHashMap<String, Long>(seenCacheCapacity, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
        size > seenCacheCapacity
    }

  suspend fun getNextOutboundBatch(limit: Int = 25): List<MeshEnvelope> {
    val nowWall = wallClockProvider()
    val nowElapsed = elapsedRealtimeProvider()
    val candidates = queueRepository.getMessagesByPriority(nowWall, limit)
    val readyEnvelopes = mutableListOf<MeshEnvelope>()

    for (record in candidates) {
      if (record.hopCount > record.maxHops) {
        queueRepository.markMessageExpired(
          messageId = record.messageId,
          correlationRequestId = record.correlationRequestId,
          markEmergencyExpired = record.relayerDeviceId == signer.deviceId && record.hopCount == 0,
          nowEpochMs = nowWall,
        )
        continue
      }

      val rebootDetected = nowElapsed < record.lastCheckpointElapsedMs
      val effectiveTtl = computeEffectiveRemainingTtl(record, nowElapsed, nowWall)
      if (effectiveTtl <= 0L) {
        queueRepository.markMessageExpired(
          messageId = record.messageId,
          correlationRequestId = record.correlationRequestId,
          markEmergencyExpired = record.relayerDeviceId == signer.deviceId && record.hopCount == 0,
          nowEpochMs = nowWall,
        )
        continue
      }

      val originPacket =
        try {
          CanonicalMessageCodec.decodeOriginPacket(record.originPacketRawBytes)
        } catch (_: Exception) {
          queueRepository.markMessageExpired(
            messageId = record.messageId,
            correlationRequestId = record.correlationRequestId,
            markEmergencyExpired = false,
            nowEpochMs = nowWall,
          )
          continue
        }

      val needsResign = effectiveTtl != record.remainingTtlSeconds || record.relayerDeviceId != signer.deviceId
      val hopHeader =
        if (!needsResign) {
          MutableHopHeader(
            hopCount = record.hopCount,
            remainingTtlSeconds = record.remainingTtlSeconds,
            relayerDeviceId = record.relayerDeviceId,
            relayerPublicKey = record.relayerPublicKey,
            previousHopHeaderHash = record.previousHopHeaderHash,
            hopSignature = record.hopSignature,
          )
        } else {
          val preImage =
            CanonicalMessageCodec.encodeHopPreImage(
              messageId = record.messageId,
              hopCount = record.hopCount,
              remainingTtlSeconds = effectiveTtl,
              relayerDeviceId = signer.deviceId,
              relayerPublicKey = signer.publicKeyBytes,
              previousHopHeaderHash = record.previousHopHeaderHash,
            )
          MutableHopHeader(
            hopCount = record.hopCount,
            remainingTtlSeconds = effectiveTtl,
            relayerDeviceId = signer.deviceId,
            relayerPublicKey = signer.publicKeyBytes.copyOf(),
            previousHopHeaderHash = record.previousHopHeaderHash,
            hopSignature = signer.sign(preImage),
          )
        }

      if (rebootDetected) {
        val checkpointResult =
          queueRepository.updateTtlCheckpoint(
            messageId = record.messageId,
            remainingTtlSeconds = effectiveTtl,
            hopSignature = hopHeader.hopSignature,
            relayerDeviceId = hopHeader.relayerDeviceId,
            relayerPublicKey = hopHeader.relayerPublicKey,
            checkpointElapsedMs = nowElapsed,
            checkpointWallMs = nowWall,
          )
        if (checkpointResult.isFailure) {
          // Never emit a message with a stale or potentially restorable TTL if checkpointing fails.
          continue
        }
      }

      readyEnvelopes.add(
        MeshEnvelope(
          originPacket = originPacket,
          hopHeader = hopHeader,
          originPacketRawBytes = record.originPacketRawBytes,
        ),
      )
    }

    return readyEnvelopes
  }

  suspend fun processIncomingEnvelope(envelope: MeshEnvelope): IncomingMessageOutcome {
    val origin = envelope.originPacket
    val hop = envelope.hopHeader
    val nowWall = wallClockProvider()
    val nowElapsed = elapsedRealtimeProvider()

    if (isInSeenCache(origin.messageId) || queueRepository.isDuplicateMessage(origin.messageId)) {
      rememberSeen(origin.messageId, nowWall)
      return IncomingMessageOutcome.RejectedDuplicate(origin.messageId)
    }

    if (hop.hopCount < 0 || hop.hopCount > origin.maxHops) {
      return IncomingMessageOutcome.RejectedMaxHops(origin.messageId)
    }

    if (hop.remainingTtlSeconds <= 0L) {
      return IncomingMessageOutcome.RejectedExpired(origin.messageId)
    }

    val verification = securityProcessor.verifyEnvelope(envelope)
    if (verification is EnvelopeVerificationResult.Invalid) {
      return IncomingMessageOutcome.RejectedInvalid(verification.reason)
    }

    val clampedRemainingTtl =
      minOf(hop.remainingTtlSeconds, origin.initialTtlSeconds)

    val seenRecord =
      SeenMessageRecord(
        messageId = origin.messageId,
        firstSeenAtEpochMs = nowWall,
        remainingTtlAtSeenSeconds = clampedRemainingTtl,
        lastCheckpointWallMs = nowWall,
      )

    return when (origin.messageType) {
      MessageType.DELIVERY_ACK ->
        handleIncomingAck(envelope, seenRecord, clampedRemainingTtl, nowWall, nowElapsed)
      MessageType.REQUEST_STATUS_UPDATE ->
        handleIncomingStatusUpdate(envelope, seenRecord, clampedRemainingTtl, nowWall, nowElapsed)
      MessageType.SOS_ALERT,
      MessageType.EMERGENCY_REQUEST,
      -> handleIncomingEmergency(envelope, seenRecord, clampedRemainingTtl, nowWall, nowElapsed)
    }
  }

  suspend fun createAndQueueDeliveryAck(
    targetMessageId: String,
    correlationRequestId: String,
    targetOriginDeviceId: String,
    ackType: AckType,
    senderRole: UserRole = UserRole.VOLUNTEER,
    authorityCert: ByteArray? = null,
  ): Result<MeshEnvelope> {
    val nowWall = wallClockProvider()
    val nowElapsed = elapsedRealtimeProvider()
    val ackId = uuidGenerator.nextId()
    val payload =
      DeliveryAckPayload(
        targetMessageId = targetMessageId,
        correlationRequestId = correlationRequestId,
        targetOriginDeviceId = targetOriginDeviceId,
        ackType = ackType,
        ackCreatedAtEpochMs = nowWall,
      )
    val payloadBytes = CanonicalMessageCodec.encodeAckPayload(payload)
    val envelope =
      securityProcessor.createSignedEnvelope(
        messageId = ackId,
        correlationRequestId = correlationRequestId,
        senderRole = senderRole,
        authorityCert = authorityCert,
        messageType = MessageType.DELIVERY_ACK,
        priority = MessagePriority.HIGH,
        originCreatedAtEpochMs = nowWall,
        initialTtlSeconds = DEFAULT_ACK_TTL_SECONDS,
        maxHops = DEFAULT_ACK_MAX_HOPS,
        sequenceNumber = nowWall,
        payloadBytes = payloadBytes,
        signer = signer,
      )
    val outboxRecord =
      envelopeToOutboxRecord(
        envelope = envelope,
        nowWall = nowWall,
        nowElapsed = nowElapsed,
        state = OutboxState.PENDING,
      )
    val seenRecord =
      SeenMessageRecord(
        messageId = ackId,
        firstSeenAtEpochMs = nowWall,
        remainingTtlAtSeenSeconds = DEFAULT_ACK_TTL_SECONDS,
        lastCheckpointWallMs = nowWall,
      )
    rememberSeen(ackId, nowWall)
    queueRepository.recordSeenMessage(seenRecord)
    return queueRepository.enqueueMessage(outboxRecord).map { envelope }
  }

  suspend fun recordPeerRelaySuccess(
    messageId: String,
    peerDeviceId: String,
    correlationRequestId: String,
    isLocalOrigin: Boolean,
  ): Result<Unit> =
    queueRepository.markMessageRelayedToPeer(
      messageId = messageId,
      peerDeviceId = peerDeviceId,
      correlationRequestId = correlationRequestId,
      updateEmergencyToRelayed = isLocalOrigin,
      nowEpochMs = wallClockProvider(),
    )

  suspend fun shouldSendToPeer(
    messageId: String,
    peerDeviceId: String,
  ): Boolean = !queueRepository.hasRelayedToPeer(messageId, peerDeviceId)

  suspend fun scheduleTransferRetry(
    messageId: String,
    currentRetryCount: Int,
  ): Result<Long> {
    val nextRetryCount = currentRetryCount + 1
    val exponent = minOf(currentRetryCount, 4)
    val backoffMs = minOf(BASE_RETRY_BACKOFF_MS shl exponent, MAX_RETRY_BACKOFF_MS)
    val nextAttemptAt = wallClockProvider() + backoffMs
    return queueRepository.scheduleRetry(messageId, nextRetryCount, nextAttemptAt).map { nextAttemptAt }
  }

  suspend fun expireStaleMessages(): Result<Int> {
    val nowWall = wallClockProvider()
    val nowElapsed = elapsedRealtimeProvider()
    val active = queueRepository.getAllActiveMessages()
    var expiredCount = 0

    for (entry in active) {
      val effectiveTtl = computeEffectiveRemainingTtl(entry, nowElapsed, nowWall)
      if (effectiveTtl <= 0L || entry.hopCount > entry.maxHops) {
        queueRepository.markMessageExpired(
          messageId = entry.messageId,
          correlationRequestId = entry.correlationRequestId,
          markEmergencyExpired = entry.relayerDeviceId == signer.deviceId && entry.hopCount == 0,
          nowEpochMs = nowWall,
        )
        expiredCount++
      } else {
        val updatedSig =
          if (effectiveTtl == entry.remainingTtlSeconds && entry.relayerDeviceId == signer.deviceId) {
            entry.hopSignature
          } else {
            val preImage =
              CanonicalMessageCodec.encodeHopPreImage(
                messageId = entry.messageId,
                hopCount = entry.hopCount,
                remainingTtlSeconds = effectiveTtl,
                relayerDeviceId = signer.deviceId,
                relayerPublicKey = signer.publicKeyBytes,
                previousHopHeaderHash = entry.previousHopHeaderHash,
              )
            signer.sign(preImage)
          }
        queueRepository.updateTtlCheckpoint(
          messageId = entry.messageId,
          remainingTtlSeconds = effectiveTtl,
          hopSignature = updatedSig,
          relayerDeviceId = signer.deviceId,
          relayerPublicKey = signer.publicKeyBytes,
          checkpointElapsedMs = nowElapsed,
          checkpointWallMs = nowWall,
        )
      }
    }

    val purgeResult =
      queueRepository.purgeExpired(
        nowEpochMs = nowWall,
        outboxRetentionCutoffEpochMs = nowWall - EXPIRED_OUTBOX_RETENTION_MS,
      )
    return purgeResult.map { purged -> expiredCount + purged }
  }

  fun computeEffectiveRemainingTtl(
    record: MeshOutboxRecord,
    currentElapsedMs: Long,
    currentWallMs: Long,
  ): Long {
    val baseRemaining = minOf(record.remainingTtlSeconds, record.initialTtlSeconds)
    if (baseRemaining <= 0L) return 0L

    val elapsedSeconds =
      if (currentElapsedMs >= record.lastCheckpointElapsedMs) {
        (currentElapsedMs - record.lastCheckpointElapsedMs) / 1000L
      } else {
        // Device rebooted: elapsedRealtime() reset to 0, apply conservative reboot penalty.
        val wallDeltaSeconds = maxOf(0L, (currentWallMs - record.lastCheckpointWallMs) / 1000L)
        wallDeltaSeconds + MIN_REBOOT_PENALTY_SECONDS
      }

    return maxOf(0L, baseRemaining - elapsedSeconds).coerceAtMost(record.remainingTtlSeconds)
  }

  private suspend fun handleIncomingEmergency(
    envelope: MeshEnvelope,
    seenRecord: SeenMessageRecord,
    clampedRemainingTtl: Long,
    nowWall: Long,
    nowElapsed: Long,
  ): IncomingMessageOutcome {
    val origin = envelope.originPacket
    val payload =
      try {
        CanonicalMessageCodec.decodeEmergencyPayload(origin.payloadBytes)
      } catch (e: Exception) {
        return IncomingMessageOutcome.RejectedInvalid("Malformed emergency payload: ${e.message}")
      }

    val trustState =
      if (origin.originDeviceId == signer.deviceId) {
        InboundTrustState.LOCAL_ORIGIN
      } else {
        authorityVerifier.evaluateTrust(origin)
      }

    val forwardRecord = buildForwardRecordIfEligible(envelope, clampedRemainingTtl, nowWall, nowElapsed)

    val incomingRequest =
      EmergencyRequest(
        id = payload.requestId,
        category = payload.category,
        severity = payload.severity,
        affectedPeople = payload.affectedPeople,
        locationNote = payload.locationNote,
        details = payload.details,
        status = payload.status,
        createdAtEpochMs = origin.originCreatedAtEpochMs,
        updatedAtEpochMs = payload.updatedAtEpochMs,
        originDeviceId = origin.originDeviceId,
        originMessageId = origin.messageId,
        inboundTrustState = trustState,
        meshDeliveryState =
          if (forwardRecord != null) {
            MeshDeliveryState.QUEUED_FOR_RELAY
          } else {
            MeshDeliveryState.NOT_QUEUED
          },
        hopCount = envelope.hopHeader.hopCount,
        syncSequence = origin.sequenceNumber,
      )

    val result =
      queueRepository.recordReceivedEmergencyMessage(
        request = incomingRequest,
        seenRecord = seenRecord,
        forwardRecord = forwardRecord,
      )

    return if (result.isSuccess) {
      rememberSeen(origin.messageId, nowWall)
      if (result.getOrNull() == true) {
        IncomingMessageOutcome.Accepted(
          messageId = origin.messageId,
          forwardedForRelay = forwardRecord != null,
        )
      } else {
        IncomingMessageOutcome.RejectedDuplicate(origin.messageId)
      }
    } else {
      IncomingMessageOutcome.RejectedInvalid(
        result.exceptionOrNull()?.message ?: "Failed to persist incoming message",
      )
    }
  }

  private suspend fun handleIncomingAck(
    envelope: MeshEnvelope,
    seenRecord: SeenMessageRecord,
    clampedRemainingTtl: Long,
    nowWall: Long,
    nowElapsed: Long,
  ): IncomingMessageOutcome {
    val origin = envelope.originPacket
    val ackPayload =
      try {
        CanonicalMessageCodec.decodeAckPayload(origin.payloadBytes)
      } catch (e: Exception) {
        return IncomingMessageOutcome.RejectedInvalid("Malformed ACK payload: ${e.message}")
      }

    val authority = authorityVerifier.evaluateAuthority(origin)
    when (ackPayload.ackType) {
      AckType.RESPONDER_RECEIVED ->
        if (authority.trustState != InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER ||
          AuthorityCapability.RESPONDER_RECEIPT !in authority.capabilities
        ) {
          return IncomingMessageOutcome.RejectedInvalid(
            "Responder receipt capability required for ${ackPayload.ackType}",
          )
        }
      AckType.GATEWAY_SYNCED ->
        if (authority.trustState != InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER ||
          AuthorityCapability.GATEWAY_SYNC !in authority.capabilities
        ) {
          return IncomingMessageOutcome.RejectedInvalid(
            "Gateway synchronization capability required for ${ackPayload.ackType}",
          )
        }
      AckType.PEER_RELAY -> Unit
    }

    val isForThisDevice = ackPayload.targetOriginDeviceId == signer.deviceId

    val newDeliveryState =
      when (ackPayload.ackType) {
        AckType.RESPONDER_RECEIVED -> MeshDeliveryState.CONFIRMED_BY_RESPONDER
        AckType.GATEWAY_SYNCED -> MeshDeliveryState.SYNCED_TO_GATEWAY
        AckType.PEER_RELAY -> MeshDeliveryState.RELAYED_TO_PEER
      }

    val forwardRecord =
      if (isForThisDevice) {
        // Short-circuit ACK propagation once it arrives back at the target origin.
        null
      } else {
        buildForwardRecordIfEligible(envelope, clampedRemainingTtl, nowWall, nowElapsed)
      }

    val confirmScope =
      when (ackPayload.ackType) {
        AckType.RESPONDER_RECEIVED,
        AckType.GATEWAY_SYNCED,
        ->
          if (isForThisDevice) AckConfirmationScope.EXACT_TARGET_MESSAGE else AckConfirmationScope.NONE
        AckType.PEER_RELAY -> AckConfirmationScope.NONE
      }

    val result =
      queueRepository.recordAcknowledgement(
        ackId = origin.messageId,
        ack = ackPayload,
        ackByDeviceId = origin.originDeviceId,
        localDeviceId = signer.deviceId,
        seenRecord = seenRecord,
        forwardAckRecord = forwardRecord,
        updatedLocalDeliveryState = if (isForThisDevice) newDeliveryState else null,
        confirmScope = confirmScope,
      )

    return if (result.isSuccess) {
      val outcome = result.getOrNull()
      when {
        outcome?.targetMismatchReason != null ->
          IncomingMessageOutcome.RejectedInvalid(outcome.targetMismatchReason)
        outcome != null && outcome.messageInserted -> {
          rememberSeen(origin.messageId, nowWall)
          IncomingMessageOutcome.Accepted(
            messageId = origin.messageId,
            forwardedForRelay = outcome.ackTupleInserted && forwardRecord != null,
          )
        }
        else -> {
          rememberSeen(origin.messageId, nowWall)
          IncomingMessageOutcome.RejectedDuplicate(origin.messageId)
        }
      }
    } else {
      IncomingMessageOutcome.RejectedInvalid(
        result.exceptionOrNull()?.message ?: "Failed to record ACK",
      )
    }
  }

  private suspend fun handleIncomingStatusUpdate(
    envelope: MeshEnvelope,
    seenRecord: SeenMessageRecord,
    clampedRemainingTtl: Long,
    nowWall: Long,
    nowElapsed: Long,
  ): IncomingMessageOutcome {
    val origin = envelope.originPacket

    // Never trust senderRole alone; require cryptographic agency responder verification + RESPONDER_RECEIPT.
    val authority = authorityVerifier.evaluateAuthority(origin)
    if (authority.trustState != InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER ||
      AuthorityCapability.RESPONDER_RECEIPT !in authority.capabilities
    ) {
      return IncomingMessageOutcome.RejectedInvalid(
        "Verified responder authority with RESPONDER_RECEIPT capability required for status update",
      )
    }

    val statusPayload =
      try {
        CanonicalMessageCodec.decodeStatusUpdatePayload(origin.payloadBytes)
      } catch (e: Exception) {
        return IncomingMessageOutcome.RejectedInvalid("Malformed status update payload: ${e.message}")
      }

    if (statusPayload.correlationRequestId != origin.correlationRequestId) {
      return IncomingMessageOutcome.RejectedInvalid(
        "Status update correlationRequestId does not match origin envelope",
      )
    }

    if (origin.sequenceNumber <= 0L) {
      return IncomingMessageOutcome.RejectedInvalid(
        "Status update sequenceNumber must be positive",
      )
    }

    val isForThisDevice = statusPayload.targetOriginDeviceId == signer.deviceId
    val forwardRecord =
      if (isForThisDevice) {
        null
      } else {
        buildForwardRecordIfEligible(envelope, clampedRemainingTtl, nowWall, nowElapsed)
      }

    val result =
      queueRepository.recordStatusUpdate(
        updateId = origin.messageId,
        statusUpdate = statusPayload,
        responderDeviceId = origin.originDeviceId,
        authorityTrustState = authority.trustState,
        sequenceNumber = origin.sequenceNumber,
        localDeviceId = signer.deviceId,
        seenRecord = seenRecord,
        forwardRecord = forwardRecord,
        receivedAtEpochMs = nowWall,
      )

    return if (result.isSuccess) {
      val outcome = result.getOrNull()
      when {
        outcome?.rejectionReason != null ->
          IncomingMessageOutcome.RejectedInvalid(outcome.rejectionReason)
        outcome != null && outcome.messageInserted -> {
          rememberSeen(origin.messageId, nowWall)
          IncomingMessageOutcome.Accepted(
            messageId = origin.messageId,
            forwardedForRelay = !isForThisDevice && forwardRecord != null,
          )
        }
        else -> {
          rememberSeen(origin.messageId, nowWall)
          IncomingMessageOutcome.RejectedDuplicate(origin.messageId)
        }
      }
    } else {
      IncomingMessageOutcome.RejectedInvalid(
        result.exceptionOrNull()?.message ?: "Failed to record status update",
      )
    }
  }

  private fun buildForwardRecordIfEligible(
    envelope: MeshEnvelope,
    clampedRemainingTtl: Long,
    nowWall: Long,
    nowElapsed: Long,
  ): MeshOutboxRecord? {
    val nextHop = envelope.hopHeader.hopCount + 1
    if (nextHop > envelope.originPacket.maxHops) {
      return null
    }
    val forwardedTtl = clampedRemainingTtl - MIN_HOP_COST_SECONDS
    if (forwardedTtl <= 0L) {
      return null
    }

    val forwardedEnvelope =
      securityProcessor.forwardEnvelope(
        envelope = envelope,
        newRemainingTtlSeconds = forwardedTtl,
        relayerSigner = signer,
      )
    return envelopeToOutboxRecord(
      envelope = forwardedEnvelope,
      nowWall = nowWall,
      nowElapsed = nowElapsed,
      state = OutboxState.PENDING,
    )
  }

  @Synchronized
  private fun isInSeenCache(messageId: String): Boolean = seenLruCache.containsKey(messageId)

  @Synchronized
  private fun rememberSeen(
    messageId: String,
    timestampMs: Long,
  ) {
    seenLruCache[messageId] = timestampMs
  }

  companion object {
    const val DEFAULT_SEEN_CACHE_CAPACITY = 5_000
    const val MIN_HOP_COST_SECONDS = 5L
    const val MIN_REBOOT_PENALTY_SECONDS = 60L
    const val DEFAULT_ACK_TTL_SECONDS = 21_600L
    const val DEFAULT_ACK_MAX_HOPS = 6
    const val BASE_RETRY_BACKOFF_MS = 30_000L
    const val MAX_RETRY_BACKOFF_MS = 300_000L
    const val EXPIRED_OUTBOX_RETENTION_MS = 86_400_000L

    fun envelopeToOutboxRecord(
      envelope: MeshEnvelope,
      nowWall: Long,
      nowElapsed: Long,
      state: OutboxState,
    ): MeshOutboxRecord {
      val origin = envelope.originPacket
      val hop = envelope.hopHeader
      val rawBytes =
        envelope.originPacketRawBytes ?: CanonicalMessageCodec.encodeOriginPacket(origin)
      return MeshOutboxRecord(
        messageId = origin.messageId,
        correlationRequestId = origin.correlationRequestId,
        priority = origin.priority,
        messageType = origin.messageType,
        originPacketRawBytes = rawBytes,
        hopCount = hop.hopCount,
        maxHops = origin.maxHops,
        initialTtlSeconds = origin.initialTtlSeconds,
        remainingTtlSeconds = hop.remainingTtlSeconds,
        previousHopHeaderHash = hop.previousHopHeaderHash,
        relayerDeviceId = hop.relayerDeviceId,
        relayerPublicKey = hop.relayerPublicKey,
        hopSignature = hop.hopSignature,
        createdAtEpochMs = nowWall,
        receivedElapsedMs = nowElapsed,
        lastCheckpointElapsedMs = nowElapsed,
        lastCheckpointWallMs = nowWall,
        retryCount = 0,
        nextAttemptAtEpochMs = nowWall,
        state = state,
      )
    }
  }
}
