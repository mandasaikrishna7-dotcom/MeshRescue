package com.meshrescue.app.communication.messaging

import android.os.SystemClock
import com.meshrescue.app.communication.bluetooth.BleAdvertiseRequest
import com.meshrescue.app.communication.bluetooth.BleConnectionManager
import com.meshrescue.app.communication.bluetooth.BleForegroundServiceEligibility
import com.meshrescue.app.communication.bluetooth.BleForegroundServicePolicy
import com.meshrescue.app.communication.bluetooth.BleRuntimeController
import com.meshrescue.app.communication.bluetooth.BleRuntimeDesiredMode
import com.meshrescue.app.communication.bluetooth.BleServiceController
import com.meshrescue.app.communication.bluetooth.BleServiceStatus
import com.meshrescue.app.communication.bluetooth.BleSystemStateObserver
import com.meshrescue.app.communication.wifi.WifiDirectManager
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.dao.VolunteerMissionDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.VolunteerMissionEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MissionActionResult
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.VolunteerMission
import com.meshrescue.app.domain.model.VolunteerMissionStatus
import com.meshrescue.app.domain.repository.MeshQueueRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Coordinates Volunteer emergency response missions (observing incoming requests & active missions,
 * atomic claim/triage transitions in Room, responder authority verification, `RESPONDER_RECEIVED`
 * ACK + `REQUEST_STATUS_UPDATE` outbox queueing, and isolated transport wakeup).
 */
class VolunteerMissionCoordinator(
  private val emergencyDao: EmergencyDao,
  private val volunteerMissionDao: VolunteerMissionDao,
  private val meshOutboxDao: MeshOutboxDao,
  private val seenMessageDao: SeenMessageDao,
  private val transactionRunner: DatabaseTransactionRunner,
  private val messageSigner: MessageSigner,
  private val authorityValidator: ResponderAuthorityValidator,
  private val securityProcessor: EnvelopeSecurityProcessor = EnvelopeSecurityProcessor(),
  private val uuidGenerator: UuidV7Generator = UuidV7Generator(),
  private val wallClockProvider: () -> Long = System::currentTimeMillis,
  private val elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime,
  private val schedulingScope: CoroutineScope? = null,
  private val onOutboundQueued: suspend (hasCritical: Boolean) -> Unit = {},
) {
  private class ConcurrentClaimAbortException : RuntimeException()

  suspend fun evaluateResponderAuthority(): ResponderAuthorityEvaluation =
    authorityValidator.evaluate(messageSigner)

  /**
   * Observes unclaimed, non-resolved/non-cancelled emergencies available for volunteer response,
   * ordered by severity (`CRITICAL` first) then newest first.
   */
  fun observeAvailableIncomingRequests(): Flow<List<EmergencyRequest>> =
    combine(
      emergencyDao.observeAll(),
      volunteerMissionDao.observeAll(),
    ) { emergencyEntities, missionEntities ->
      val claimedIds = missionEntities.mapTo(HashSet(missionEntities.size)) { it.correlationRequestId }
      emergencyEntities
        .asSequence()
        .map { it.toDomain() }
        .filter { req ->
          req.id !in claimedIds &&
            req.status != EmergencyStatus.RESOLVED &&
            req.status != EmergencyStatus.CANCELLED &&
            !(req.inboundTrustState == InboundTrustState.LOCAL_ORIGIN && req.originDeviceId == messageSigner.deviceId)
        }
        .sortedWith(
          compareBy<EmergencyRequest> { severitySortOrder(it.severity) }
            .thenByDescending { it.createdAtEpochMs },
        )
        .toList()
    }

  /**
   * Observes missions claimed by this local device (`ACKNOWLEDGED` or `IN_PROGRESS`), ordered by
   * severity then most recently updated.
   */
  fun observeActiveMissions(): Flow<List<VolunteerMission>> =
    combine(
      emergencyDao.observeAll(),
      volunteerMissionDao.observeAll(),
    ) { emergencyEntities, missionEntities ->
      val emergenciesById = emergencyEntities.associateBy { it.id }
      missionEntities
        .asSequence()
        .filter {
          it.responderDeviceId == messageSigner.deviceId &&
            it.missionStatus != VolunteerMissionStatus.RESOLVED.name
        }
        .mapNotNull { mission ->
          val emergency = emergenciesById[mission.correlationRequestId]?.toDomain() ?: return@mapNotNull null
          mission.toDomain(emergency)
        }
        .sortedWith(
          compareBy<VolunteerMission> { severitySortOrder(it.emergency.severity) }
            .thenByDescending { it.updatedAtEpochMs },
        )
        .toList()
    }

  /**
   * Observes all missions recorded by this local device (including `RESOLVED`).
   */
  fun observeAllMissions(): Flow<List<VolunteerMission>> =
    combine(
      emergencyDao.observeAll(),
      volunteerMissionDao.observeAll(),
    ) { emergencyEntities, missionEntities ->
      val emergenciesById = emergencyEntities.associateBy { it.id }
      missionEntities
        .asSequence()
        .filter { it.responderDeviceId == messageSigner.deviceId }
        .mapNotNull { mission ->
          val emergency = emergenciesById[mission.correlationRequestId]?.toDomain() ?: return@mapNotNull null
          mission.toDomain(emergency)
        }
        .sortedByDescending { it.updatedAtEpochMs }
        .toList()
    }

  suspend fun acceptMission(requestId: String): MissionActionResult {
    val existingEmergency =
      try {
        emergencyDao.getById(requestId)?.toDomain()
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        return MissionActionResult.Failure(requestId, e.message ?: "Failed to read emergency", e)
      } ?: return MissionActionResult.NotFound(requestId)

    val existingMission =
      try {
        volunteerMissionDao.getByRequestId(requestId)
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        return MissionActionResult.Failure(requestId, e.message ?: "Failed to read mission", e)
      }

    if (existingMission != null) {
      if (existingMission.responderDeviceId != messageSigner.deviceId) {
        return MissionActionResult.Conflict(
          requestId = requestId,
          reason = "Mission already claimed by responder ${existingMission.responderDeviceId}",
        )
      }
      return if (existingMission.missionStatus == VolunteerMissionStatus.ACKNOWLEDGED.name) {
        MissionActionResult.Success(
          mission = existingMission.toDomain(existingEmergency),
          wasAlreadyApplied = true,
        )
      } else {
        MissionActionResult.InvalidTransition(
          requestId = requestId,
          currentStatus = existingMission.missionStatus,
          targetStatus = VolunteerMissionStatus.ACKNOWLEDGED.name,
          reason = "Cannot accept mission currently in ${existingMission.missionStatus}",
        )
      }
    }

    if (existingEmergency.status == EmergencyStatus.RESOLVED ||
      existingEmergency.status == EmergencyStatus.CANCELLED
    ) {
      return MissionActionResult.InvalidTransition(
        requestId = requestId,
        currentStatus = existingEmergency.status.name,
        targetStatus = VolunteerMissionStatus.ACKNOWLEDGED.name,
        reason = "Cannot claim emergency in ${existingEmergency.status} state",
      )
    }

    val authority =
      try {
        authorityValidator.evaluate(messageSigner)
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        ResponderAuthorityEvaluation.Unavailable(e.message ?: "Authority verification error")
      }

    val nowWall = wallClockProvider()
    val nowElapsed = elapsedRealtimeProvider()
    val nextSequence = maxOf(1L, existingEmergency.syncSequence + 1L)
    val updatedEmergency =
      existingEmergency.copy(
        status = EmergencyStatus.ACKNOWLEDGED,
        updatedAtEpochMs = nowWall,
        syncSequence = nextSequence,
        // Explicitly preserve citizen origin identity, trust state, and delivery state.
        originDeviceId = existingEmergency.originDeviceId,
        originMessageId = existingEmergency.originMessageId,
        inboundTrustState = existingEmergency.inboundTrustState,
        meshDeliveryState = existingEmergency.meshDeliveryState,
      )

    var statusOutboxRecord: MeshOutboxRecord? = null
    var statusSeenRecord: SeenMessageRecord? = null
    var ackOutboxRecord: MeshOutboxRecord? = null
    var ackSeenRecord: SeenMessageRecord? = null
    var ackStatusCode = VolunteerMissionEntity.ACK_STATUS_SKIPPED_UNVERIFIED
    var ackReason = ""
    var ackMessageId: String? = null
    var statusUpdateMessageId: String? = null

    when (authority) {
      is ResponderAuthorityEvaluation.Verified -> {
        try {
          if (isValidUuid(existingEmergency.id)) {
            val statusId = uuidGenerator.nextId()
            val statusPriority = statusUpdatePriority(existingEmergency.severity)
            val statusTtl = ttlForPriority(statusPriority)
            val statusPayloadBytes =
              if (ResponderAuthorityValidator.isValidTargetOriginMetadata(
                  originMessageId = existingEmergency.originMessageId,
                  originDeviceId = existingEmergency.originDeviceId,
                )
              ) {
                CanonicalMessageCodec.encodeStatusUpdatePayload(
                  StatusUpdatePayload(
                    correlationRequestId = existingEmergency.id,
                    targetOriginMessageId = existingEmergency.originMessageId,
                    targetOriginDeviceId = existingEmergency.originDeviceId,
                    status = updatedEmergency.status,
                    updatedAtEpochMs = nowWall,
                  ),
                )
              } else {
                CanonicalMessageCodec.encodeEmergencyPayload(updatedEmergency)
              }
            val statusEnvelope =
              securityProcessor.createSignedEnvelope(
                messageId = statusId,
                correlationRequestId = existingEmergency.id,
                senderRole = authority.assignedRole,
                authorityCert = authority.authorityCertBytes,
                messageType = MessageType.REQUEST_STATUS_UPDATE,
                priority = statusPriority,
                originCreatedAtEpochMs = nowWall,
                initialTtlSeconds = statusTtl,
                maxHops = maxHopsForPriority(statusPriority),
                sequenceNumber = nextSequence,
                payloadBytes = statusPayloadBytes,
                signer = messageSigner,
              )
            statusUpdateMessageId = statusId
            statusOutboxRecord =
              MeshRouter.envelopeToOutboxRecord(
                envelope = statusEnvelope,
                nowWall = nowWall,
                nowElapsed = nowElapsed,
                state = OutboxState.PENDING,
              )
            statusSeenRecord =
              SeenMessageRecord(
                messageId = statusId,
                firstSeenAtEpochMs = nowWall,
                remainingTtlAtSeenSeconds = statusTtl,
                lastCheckpointWallMs = nowWall,
              )
          }
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (e: Exception) {
          return MissionActionResult.Failure(
            requestId = requestId,
            reason = e.message ?: "Failed to sign REQUEST_STATUS_UPDATE envelope",
            cause = e,
          )
        }

        if (ResponderAuthorityValidator.isValidTargetOriginMetadata(
            originMessageId = existingEmergency.originMessageId,
            originDeviceId = existingEmergency.originDeviceId,
          )
        ) {
          try {
            val generatedAckId = uuidGenerator.nextId()
            val ackPayload =
              DeliveryAckPayload(
                targetMessageId = existingEmergency.originMessageId,
                correlationRequestId = existingEmergency.id,
                targetOriginDeviceId = existingEmergency.originDeviceId,
                ackType = AckType.RESPONDER_RECEIVED,
                ackCreatedAtEpochMs = nowWall,
              )
            val ackEnvelope =
              securityProcessor.createSignedEnvelope(
                messageId = generatedAckId,
                correlationRequestId = existingEmergency.id,
                senderRole = authority.assignedRole,
                authorityCert = authority.authorityCertBytes,
                messageType = MessageType.DELIVERY_ACK,
                priority = MessagePriority.HIGH,
                originCreatedAtEpochMs = nowWall,
                initialTtlSeconds = MeshRouter.DEFAULT_ACK_TTL_SECONDS,
                maxHops = MeshRouter.DEFAULT_ACK_MAX_HOPS,
                sequenceNumber = nowWall,
                payloadBytes = CanonicalMessageCodec.encodeAckPayload(ackPayload),
                signer = messageSigner,
              )
            ackMessageId = generatedAckId
            ackStatusCode = VolunteerMissionEntity.ACK_STATUS_QUEUED
            ackOutboxRecord =
              MeshRouter.envelopeToOutboxRecord(
                envelope = ackEnvelope,
                nowWall = nowWall,
                nowElapsed = nowElapsed,
                state = OutboxState.PENDING,
              )
            ackSeenRecord =
              SeenMessageRecord(
                messageId = generatedAckId,
                firstSeenAtEpochMs = nowWall,
                remainingTtlAtSeenSeconds = MeshRouter.DEFAULT_ACK_TTL_SECONDS,
                lastCheckpointWallMs = nowWall,
              )
          } catch (cancel: CancellationException) {
            throw cancel
          } catch (e: Exception) {
            return MissionActionResult.Failure(
              requestId = requestId,
              reason = e.message ?: "Failed to sign RESPONDER_RECEIVED ACK envelope",
              cause = e,
            )
          }
        } else {
          ackStatusCode = VolunteerMissionEntity.ACK_STATUS_SKIPPED_MISSING_ORIGIN
          ackReason = "Missing or invalid originMessageId/originDeviceId; verified ACK skipped safely"
        }
      }

      is ResponderAuthorityEvaluation.Unavailable -> {
        ackStatusCode = VolunteerMissionEntity.ACK_STATUS_SKIPPED_UNVERIFIED
        ackReason = authority.reason
      }
    }

    val missionEntity =
      VolunteerMissionEntity(
        correlationRequestId = existingEmergency.id,
        responderDeviceId = messageSigner.deviceId,
        missionStatus = VolunteerMissionStatus.ACKNOWLEDGED.name,
        acceptedAtEpochMs = nowWall,
        updatedAtEpochMs = nowWall,
        isVerifiedAuthority = authority is ResponderAuthorityEvaluation.Verified,
        ackStatus = ackStatusCode,
        ackReason = ackReason,
        ackMessageId = ackMessageId,
        statusUpdateMessageId = statusUpdateMessageId,
      )

    try {
      transactionRunner.runInTransaction {
        val insertedRow = volunteerMissionDao.insertIfAbsent(missionEntity)
        if (insertedRow == -1L) {
          throw ConcurrentClaimAbortException()
        }
        val latestEmergency = emergencyDao.getById(requestId)?.toDomain()
          ?: throw NoSuchElementException("Emergency disappeared during claim: $requestId")
        val mergedForUpdate =
          latestEmergency.copy(
            status = EmergencyStatus.ACKNOWLEDGED,
            updatedAtEpochMs = nowWall,
            syncSequence = maxOf(nextSequence, latestEmergency.syncSequence + 1L),
            originDeviceId = latestEmergency.originDeviceId,
            originMessageId = latestEmergency.originMessageId,
            inboundTrustState = latestEmergency.inboundTrustState,
            meshDeliveryState = latestEmergency.meshDeliveryState,
          )
        val updatedRows = emergencyDao.update(mergedForUpdate.toEntity())
        if (updatedRows == 0) {
          throw ConcurrentClaimAbortException()
        }
        if (statusOutboxRecord != null && statusSeenRecord != null) {
          seenMessageDao.insertIfAbsent(statusSeenRecord.toEntity())
          meshOutboxDao.insert(statusOutboxRecord.toEntity())
        }
        if (ackOutboxRecord != null && ackSeenRecord != null) {
          seenMessageDao.insertIfAbsent(ackSeenRecord.toEntity())
          meshOutboxDao.insert(ackOutboxRecord.toEntity())
        }
      }
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: ConcurrentClaimAbortException) {
      return MissionActionResult.Conflict(
        requestId = requestId,
        reason = "Mission was claimed concurrently before this transaction committed",
      )
    } catch (e: Exception) {
      return MissionActionResult.Failure(
        requestId = requestId,
        reason = e.message ?: "Failed to persist volunteer mission claim",
        cause = e,
      )
    }

    if (ackOutboxRecord != null || statusOutboxRecord != null) {
      scheduleTransportDispatch(existingEmergency.severity == EmergencySeverity.CRITICAL)
    }

    return MissionActionResult.Success(
      mission = missionEntity.toDomain(updatedEmergency),
      wasAlreadyApplied = false,
    )
  }

  suspend fun startMission(requestId: String): MissionActionResult =
    transitionMissionStatus(requestId, VolunteerMissionStatus.IN_PROGRESS)

  suspend fun resolveMission(requestId: String): MissionActionResult =
    transitionMissionStatus(requestId, VolunteerMissionStatus.RESOLVED)

  private suspend fun transitionMissionStatus(
    requestId: String,
    targetStatus: VolunteerMissionStatus,
  ): MissionActionResult {
    val existingEmergency =
      try {
        emergencyDao.getById(requestId)?.toDomain()
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        return MissionActionResult.Failure(requestId, e.message ?: "Failed to read emergency", e)
      } ?: return MissionActionResult.NotFound(requestId)

    val existingMission =
      try {
        volunteerMissionDao.getByRequestId(requestId)
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        return MissionActionResult.Failure(requestId, e.message ?: "Failed to read mission", e)
      }
        ?: return MissionActionResult.InvalidTransition(
          requestId = requestId,
          currentStatus = existingEmergency.status.name,
          targetStatus = targetStatus.name,
          reason = "Mission must be claimed before transitioning to $targetStatus",
        )

    if (existingMission.responderDeviceId != messageSigner.deviceId) {
      return MissionActionResult.Conflict(
        requestId = requestId,
        reason = "Mission owned by another responder (${existingMission.responderDeviceId})",
      )
    }

    val currentMissionStatus =
      enumValues<VolunteerMissionStatus>().firstOrNull { it.name == existingMission.missionStatus }
    if (currentMissionStatus == targetStatus) {
      return MissionActionResult.Success(
        mission = existingMission.toDomain(existingEmergency),
        wasAlreadyApplied = true,
      )
    }

    val validTransition =
      when (targetStatus) {
        VolunteerMissionStatus.IN_PROGRESS ->
          currentMissionStatus == VolunteerMissionStatus.ACKNOWLEDGED
        VolunteerMissionStatus.RESOLVED ->
          currentMissionStatus == VolunteerMissionStatus.ACKNOWLEDGED ||
            currentMissionStatus == VolunteerMissionStatus.IN_PROGRESS
        VolunteerMissionStatus.ACKNOWLEDGED -> false
      }
    if (!validTransition) {
      return MissionActionResult.InvalidTransition(
        requestId = requestId,
        currentStatus = existingMission.missionStatus,
        targetStatus = targetStatus.name,
        reason = "Cannot transition mission from ${existingMission.missionStatus} to $targetStatus",
      )
    }

    val authority =
      try {
        authorityValidator.evaluate(messageSigner)
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        ResponderAuthorityEvaluation.Unavailable(e.message ?: "Authority verification error")
      }

    val nowWall = wallClockProvider()
    val nowElapsed = elapsedRealtimeProvider()
    val nextSequence = maxOf(1L, existingEmergency.syncSequence + 1L)
    val targetEmergencyStatus =
      when (targetStatus) {
        VolunteerMissionStatus.IN_PROGRESS -> EmergencyStatus.IN_PROGRESS
        VolunteerMissionStatus.RESOLVED -> EmergencyStatus.RESOLVED
        VolunteerMissionStatus.ACKNOWLEDGED -> EmergencyStatus.ACKNOWLEDGED
      }

    val updatedEmergency =
      existingEmergency.copy(
        status = targetEmergencyStatus,
        updatedAtEpochMs = nowWall,
        syncSequence = nextSequence,
        // Never overwrite citizen origin metadata, trust state, or delivery state.
        originDeviceId = existingEmergency.originDeviceId,
        originMessageId = existingEmergency.originMessageId,
        inboundTrustState = existingEmergency.inboundTrustState,
        meshDeliveryState = existingEmergency.meshDeliveryState,
      )

    var statusOutboxRecord: MeshOutboxRecord? = null
    var statusSeenRecord: SeenMessageRecord? = null
    var statusUpdateMessageId = existingMission.statusUpdateMessageId

    if (authority is ResponderAuthorityEvaluation.Verified && isValidUuid(existingEmergency.id)) {
      try {
        val statusId = uuidGenerator.nextId()
        val statusPriority = statusUpdatePriority(existingEmergency.severity)
        val statusTtl = ttlForPriority(statusPriority)
        val statusPayloadBytes =
          if (ResponderAuthorityValidator.isValidTargetOriginMetadata(
              originMessageId = existingEmergency.originMessageId,
              originDeviceId = existingEmergency.originDeviceId,
            )
          ) {
            CanonicalMessageCodec.encodeStatusUpdatePayload(
              StatusUpdatePayload(
                correlationRequestId = existingEmergency.id,
                targetOriginMessageId = existingEmergency.originMessageId,
                targetOriginDeviceId = existingEmergency.originDeviceId,
                status = updatedEmergency.status,
                updatedAtEpochMs = nowWall,
              ),
            )
          } else {
            CanonicalMessageCodec.encodeEmergencyPayload(updatedEmergency)
          }
        val statusEnvelope =
          securityProcessor.createSignedEnvelope(
            messageId = statusId,
            correlationRequestId = existingEmergency.id,
            senderRole = authority.assignedRole,
            authorityCert = authority.authorityCertBytes,
            messageType = MessageType.REQUEST_STATUS_UPDATE,
            priority = statusPriority,
            originCreatedAtEpochMs = nowWall,
            initialTtlSeconds = statusTtl,
            maxHops = maxHopsForPriority(statusPriority),
            sequenceNumber = nextSequence,
            payloadBytes = statusPayloadBytes,
            signer = messageSigner,
          )
        statusUpdateMessageId = statusId
        statusOutboxRecord =
          MeshRouter.envelopeToOutboxRecord(
            envelope = statusEnvelope,
            nowWall = nowWall,
            nowElapsed = nowElapsed,
            state = OutboxState.PENDING,
          )
        statusSeenRecord =
          SeenMessageRecord(
            messageId = statusId,
            firstSeenAtEpochMs = nowWall,
            remainingTtlAtSeenSeconds = statusTtl,
            lastCheckpointWallMs = nowWall,
          )
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        return MissionActionResult.Failure(
          requestId = requestId,
          reason = e.message ?: "Failed to sign $targetStatus REQUEST_STATUS_UPDATE",
          cause = e,
        )
      }
    }

    val updatedMissionEntity =
      existingMission.copy(
        missionStatus = targetStatus.name,
        updatedAtEpochMs = nowWall,
        isVerifiedAuthority = existingMission.isVerifiedAuthority || authority is ResponderAuthorityEvaluation.Verified,
        statusUpdateMessageId = statusUpdateMessageId,
      )

    try {
      transactionRunner.runInTransaction {
        val missionUpdatedRows = volunteerMissionDao.update(updatedMissionEntity)
        if (missionUpdatedRows == 0) {
          throw ConcurrentClaimAbortException()
        }
        val emergencyUpdatedRows = emergencyDao.update(updatedEmergency.toEntity())
        if (emergencyUpdatedRows == 0) {
          throw NoSuchElementException("Emergency not found during transition: $requestId")
        }
        if (statusOutboxRecord != null && statusSeenRecord != null) {
          seenMessageDao.insertIfAbsent(statusSeenRecord.toEntity())
          meshOutboxDao.insert(statusOutboxRecord.toEntity())
        }
      }
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: ConcurrentClaimAbortException) {
      return MissionActionResult.Conflict(
        requestId = requestId,
        reason = "Mission state changed concurrently",
      )
    } catch (e: Exception) {
      return MissionActionResult.Failure(
        requestId = requestId,
        reason = e.message ?: "Failed to persist mission transition to $targetStatus",
        cause = e,
      )
    }

    if (statusOutboxRecord != null) {
      scheduleTransportDispatch(existingEmergency.severity == EmergencySeverity.CRITICAL)
    }

    return MissionActionResult.Success(
      mission = updatedMissionEntity.toDomain(updatedEmergency),
      wasAlreadyApplied = false,
    )
  }

  private suspend fun scheduleTransportDispatch(hasCriticalEmergency: Boolean) {
    val scope = schedulingScope
    if (scope != null) {
      scope.launch {
        notifyTransportsSafely(hasCriticalEmergency)
      }
    } else {
      notifyTransportsSafely(hasCriticalEmergency)
    }
  }

  private suspend fun notifyTransportsSafely(hasCriticalEmergency: Boolean) {
    try {
      onOutboundQueued(hasCriticalEmergency)
    } catch (cancel: CancellationException) {
      throw cancel
    } catch (_: Exception) {
      // Transport / permission failures are strictly isolated from local Room mission persistence.
    }
  }

  private fun isValidUuid(id: String): Boolean =
    try {
      UuidV7Generator.toBytes(id)
      true
    } catch (_: Exception) {
      false
    }

  private fun severitySortOrder(severity: EmergencySeverity): Int =
    when (severity) {
      EmergencySeverity.CRITICAL -> 0
      EmergencySeverity.HIGH -> 1
      EmergencySeverity.MODERATE -> 2
    }

  private fun statusUpdatePriority(severity: EmergencySeverity): MessagePriority =
    when (severity) {
      EmergencySeverity.CRITICAL -> MessagePriority.HIGH
      EmergencySeverity.HIGH -> MessagePriority.HIGH
      EmergencySeverity.MODERATE -> MessagePriority.NORMAL
    }

  private fun ttlForPriority(priority: MessagePriority): Long =
    when (priority) {
      MessagePriority.CRITICAL -> 86_400L
      MessagePriority.HIGH -> 43_200L
      MessagePriority.NORMAL -> 21_600L
      MessagePriority.LOW -> 7_200L
    }

  private fun maxHopsForPriority(priority: MessagePriority): Int =
    when (priority) {
      MessagePriority.CRITICAL -> 6
      MessagePriority.HIGH -> 5
      MessagePriority.NORMAL -> 4
      MessagePriority.LOW -> 3
    }

  companion object {
    fun createAndroid(
      emergencyDao: EmergencyDao,
      volunteerMissionDao: VolunteerMissionDao,
      meshOutboxDao: MeshOutboxDao,
      seenMessageDao: SeenMessageDao,
      transactionRunner: DatabaseTransactionRunner,
      messageSigner: MessageSigner,
      authorityVerifier: AuthorityTrustVerifier,
      credentialProvider: ResponderCredentialProvider,
      securityProcessor: EnvelopeSecurityProcessor,
      meshQueueRepository: MeshQueueRepository,
      schedulingScope: CoroutineScope,
      bleSystemStateObserver: BleSystemStateObserver,
      bleServiceController: BleServiceController,
      bleRuntimeController: BleRuntimeController,
      bleConnectionManager: BleConnectionManager,
      wifiDirectManager: WifiDirectManager,
      updateCachedAdvertiseSummary: (BleAdvertiseRequest) -> Unit,
      wifiDirectReadyProvider: () -> Boolean,
    ): VolunteerMissionCoordinator =
      VolunteerMissionCoordinator(
        emergencyDao = emergencyDao,
        volunteerMissionDao = volunteerMissionDao,
        meshOutboxDao = meshOutboxDao,
        seenMessageDao = seenMessageDao,
        transactionRunner = transactionRunner,
        messageSigner = messageSigner,
        authorityValidator =
          ResponderAuthorityValidator(
            credentialProvider = credentialProvider,
            authorityVerifier = authorityVerifier,
          ),
        securityProcessor = securityProcessor,
        schedulingScope = schedulingScope,
        onOutboundQueued = { _ ->
          try {
            val active = meshQueueRepository.getAllActiveMessages()
            val summary =
              BleOutboxSummaryBuilder.fromActiveMessages(
                activeMessages = active,
                wifiDirectReady = wifiDirectReadyProvider(),
              )
            updateCachedAdvertiseSummary(summary)
          } catch (cancel: CancellationException) {
            throw cancel
          } catch (_: Exception) {
            updateCachedAdvertiseSummary(BleAdvertiseRequest())
          }

          val statusNow = bleServiceController.serviceStatus.value
          val bleAlreadyRunning =
            (statusNow is BleServiceStatus.Running &&
              (statusNow.mode == BleRuntimeDesiredMode.ACTIVE_RELAY ||
                statusNow.mode == BleRuntimeDesiredMode.SOS_URGENT_BURST)) ||
              (statusNow is BleServiceStatus.Starting &&
                (statusNow.mode == BleRuntimeDesiredMode.ACTIVE_RELAY ||
                  statusNow.mode == BleRuntimeDesiredMode.SOS_URGENT_BURST))
          if (!bleAlreadyRunning) {
            val sys = bleSystemStateObserver.refresh()
            val eligibility = BleForegroundServicePolicy.evaluateLaunch(sys.permissionStatus, isAppInForeground = true)
            if (eligibility is BleForegroundServiceEligibility.Eligible) {
              bleServiceController.startFromUserAction(
                mode = BleRuntimeDesiredMode.ACTIVE_RELAY,
                isAppInForeground = true,
              )
            }
          }
          if (bleRuntimeController.state.value.isRuntimeStarted) {
            bleRuntimeController.refreshSystemState()
            bleConnectionManager.requestReconcile()
          }
          wifiDirectManager.requestSyncNow()
        },
      )
  }
}
