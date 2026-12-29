package com.meshrescue.app.data.repository

import android.os.SystemClock
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageSigner
import com.meshrescue.app.communication.messaging.MessageType
import com.meshrescue.app.communication.messaging.OutboxState
import com.meshrescue.app.communication.messaging.SeenMessageRecord
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.BackendSyncDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.ResponderTrackingDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.BackendSyncEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.BackendSyncState
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class RoomEmergencyRepository(
  private val emergencyDao: EmergencyDao,
  private val meshOutboxDao: MeshOutboxDao,
  private val seenMessageDao: SeenMessageDao,
  private val transactionRunner: DatabaseTransactionRunner,
  private val messageSigner: MessageSigner,
  private val securityProcessor: EnvelopeSecurityProcessor = EnvelopeSecurityProcessor(),
  private val uuidGenerator: UuidV7Generator = UuidV7Generator(),
  private val elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime,
  private val roleProvider: () -> UserRole = { UserRole.CITIZEN },
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val responderTrackingDao: ResponderTrackingDao? = null,
  private val backendSyncDao: BackendSyncDao? = null,
) : EmergencyRepository {

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> =
    emergencyDao
      .observeAll()
      .map { entities -> entities.map { it.toDomain() } }
      .flowOn(ioDispatcher)

  override fun observeResponseTracking(): Flow<Map<String, CitizenEmergencyTracking>> =
    responderTrackingDao
      ?.observeAll()
      ?.map { entities -> entities.associate { it.emergencyRequestId to it.toDomain() } }
      ?.flowOn(ioDispatcher)
      ?: super.observeResponseTracking()

  override fun observeResponseTrackingForRequest(emergencyRequestId: String): Flow<CitizenEmergencyTracking?> =
    responderTrackingDao
      ?.observeByEmergencyId(emergencyRequestId)
      ?.map { entity -> entity?.toDomain() }
      ?.flowOn(ioDispatcher)
      ?: super.observeResponseTrackingForRequest(emergencyRequestId)

  override suspend fun getResponseTrackingForRequest(emergencyRequestId: String): CitizenEmergencyTracking? =
    withContext(ioDispatcher) {
      responderTrackingDao?.getByEmergencyId(emergencyRequestId)?.toDomain()
    }

  override fun observeBackendSync(): Flow<Map<String, BackendSyncRecord>> =
    backendSyncDao
      ?.observeAll()
      ?.map { entities -> entities.associate { it.emergencyRequestId to it.toDomain() } }
      ?.flowOn(ioDispatcher)
      ?: super.observeBackendSync()

  override fun observeBackendSyncForRequest(emergencyRequestId: String): Flow<BackendSyncRecord?> =
    backendSyncDao
      ?.observeByEmergencyId(emergencyRequestId)
      ?.map { entity -> entity?.toDomain() }
      ?.flowOn(ioDispatcher)
      ?: super.observeBackendSyncForRequest(emergencyRequestId)

  override suspend fun getBackendSyncForRequest(emergencyRequestId: String): BackendSyncRecord? =
    withContext(ioDispatcher) {
      backendSyncDao?.getByEmergencyId(emergencyRequestId)?.toDomain()
    }

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    withContext(ioDispatcher) {
      emergencyDao.getById(id)?.toDomain()
    }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> =
    runDatabaseWrite {
      val nowElapsed = elapsedRealtimeProvider()
      val messageId = uuidGenerator.nextId()
      val priority = priorityForSeverity(request.severity)
      val messageType =
        if (request.severity == EmergencySeverity.CRITICAL) {
          MessageType.SOS_ALERT
        } else {
          MessageType.EMERGENCY_REQUEST
        }
      val initialTtlSeconds = ttlForPriority(priority)
      val maxHops = maxHopsForPriority(priority)
      val sequence = maxOf(1L, request.syncSequence + 1L)

      val persistedRequest =
        request.copy(
          originDeviceId = messageSigner.deviceId,
          originMessageId = messageId,
          inboundTrustState = InboundTrustState.LOCAL_ORIGIN,
          meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
          hopCount = 0,
          syncSequence = sequence,
        )

      val payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(persistedRequest)
      val envelope =
        securityProcessor.createSignedEnvelope(
          messageId = messageId,
          correlationRequestId = persistedRequest.id,
          senderRole = roleProvider(),
          authorityCert = null,
          messageType = messageType,
          priority = priority,
          originCreatedAtEpochMs = persistedRequest.createdAtEpochMs,
          initialTtlSeconds = initialTtlSeconds,
          maxHops = maxHops,
          sequenceNumber = sequence,
          payloadBytes = payloadBytes,
          signer = messageSigner,
        )
      val outboxRecord =
        MeshRouter.envelopeToOutboxRecord(
          envelope = envelope,
          nowWall = persistedRequest.createdAtEpochMs,
          nowElapsed = nowElapsed,
          state = OutboxState.PENDING,
        )
      val outboxEntity = outboxRecord.toEntity()
      val seenEntity =
        SeenMessageRecord(
          messageId = messageId,
          firstSeenAtEpochMs = persistedRequest.createdAtEpochMs,
          remainingTtlAtSeenSeconds = initialTtlSeconds,
          lastCheckpointWallMs = persistedRequest.createdAtEpochMs,
        ).toEntity()

      val syncEntity =
        if (backendSyncDao != null) {
          BackendSyncEntity(
            emergencyRequestId = persistedRequest.id,
            originMessageId = persistedRequest.originMessageId,
            originDeviceId = persistedRequest.originDeviceId,
            syncState = BackendSyncState.PENDING.name,
            retryCount = 0,
            nextRetryAtEpochMs = 0L,
            updatedAtEpochMs = persistedRequest.createdAtEpochMs,
          )
        } else {
          null
        }

      transactionRunner.runInTransaction {
        emergencyDao.insert(persistedRequest.toEntity())
        meshOutboxDao.insert(outboxEntity)
        seenMessageDao.insertIfAbsent(seenEntity)
        if (syncEntity != null) {
          backendSyncDao?.insertIfAbsent(syncEntity)
        }
      }
    }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> =
    runDatabaseWrite {
      val updatedRows = emergencyDao.update(request.toEntity())
      if (updatedRows == 0) {
        throw NoSuchElementException("Emergency request not found: ${request.id}")
      }
    }

  override suspend fun deleteRequest(id: String): Result<Unit> =
    runDatabaseWrite {
      transactionRunner.runInTransaction {
        val deletedRows = emergencyDao.deleteById(id)
        if (deletedRows == 0) {
          throw NoSuchElementException("Emergency request not found: $id")
        }
        backendSyncDao?.deleteByEmergencyId(id)
      }
    }

  private fun priorityForSeverity(severity: EmergencySeverity): MessagePriority =
    when (severity) {
      EmergencySeverity.CRITICAL -> MessagePriority.CRITICAL
      EmergencySeverity.HIGH -> MessagePriority.HIGH
      EmergencySeverity.MODERATE -> MessagePriority.NORMAL
    }

  private fun ttlForPriority(priority: MessagePriority): Long =
    when (priority) {
      MessagePriority.CRITICAL -> 86_400L // 24 hours
      MessagePriority.HIGH -> 43_200L // 12 hours
      MessagePriority.NORMAL -> 21_600L // 6 hours
      MessagePriority.LOW -> 7_200L // 2 hours
    }

  private fun maxHopsForPriority(priority: MessagePriority): Int =
    when (priority) {
      MessagePriority.CRITICAL -> 6
      MessagePriority.HIGH -> 5
      MessagePriority.NORMAL -> 4
      MessagePriority.LOW -> 3
    }

  private suspend inline fun runDatabaseWrite(crossinline block: suspend () -> Unit): Result<Unit> =
    withContext(ioDispatcher) {
      try {
        block()
        Result.success(Unit)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Result.failure(e)
      }
    }
}
