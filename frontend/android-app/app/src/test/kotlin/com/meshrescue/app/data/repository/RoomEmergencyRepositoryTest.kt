package com.meshrescue.app.data.repository

import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.database.DatabaseTransactionRunner
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomEmergencyRepositoryTest {
  private val dispatcher = UnconfinedTestDispatcher()

  @Test
  fun saveRequest_persistsEmergencyOutboxAndSeenMessageAtomically() = runTest(dispatcher) {
    val fixture = createFixture()
    val requestId = "019404a0-0000-7000-8000-000000000001"
    val request = sampleRequest(id = requestId, createdAt = 1000L)

    val saveResult = fixture.repository.saveRequest(request)
    assertTrue(saveResult.isSuccess)

    val loaded = fixture.repository.getRequestById(request.id)
    assertEquals(requestId, loaded?.id)
    assertEquals(MeshDeliveryState.QUEUED_FOR_RELAY, loaded?.meshDeliveryState)
    assertEquals(InboundTrustState.LOCAL_ORIGIN, loaded?.inboundTrustState)
    assertEquals(1, fixture.outboxMap.size)
    val outboxEntry = fixture.outboxMap.values.single()
    assertTrue(loaded!!.originDeviceId.isNotEmpty())
    assertEquals(outboxEntry.messageId, loaded.originMessageId)
    assertTrue(loaded.originMessageId.isNotEmpty())
    assertEquals(requestId, outboxEntry.correlationRequestId)
    assertEquals(1, fixture.seenMap.size)
  }

  @Test
  fun saveRequest_rollsBackEmergencyWhenOutboxInsertFails() = runTest(dispatcher) {
    val fixture = createFixture(throwOnOutboxWrite = true)
    val request = sampleRequest(id = "019404a0-0000-7000-8000-000000000002", createdAt = 1000L)

    val result = fixture.repository.saveRequest(request)
    assertTrue(result.isFailure)
    assertNull(fixture.repository.getRequestById(request.id))
    assertEquals(0, fixture.emergencyMap.size)
    assertEquals(0, fixture.outboxMap.size)
    assertEquals(0, fixture.seenMap.size)
  }

  @Test
  fun observeAllRequests_returnsNewestFirst() = runTest(dispatcher) {
    val fixture = createFixture()

    fixture.repository.saveRequest(sampleRequest(id = "019404a0-0000-7000-8000-000000000001", createdAt = 1000L))
    fixture.repository.saveRequest(sampleRequest(id = "019404a0-0000-7000-8000-000000000002", createdAt = 2000L))

    val observed = fixture.repository.observeAllRequests().first()
    assertEquals(
      listOf("019404a0-0000-7000-8000-000000000002", "019404a0-0000-7000-8000-000000000001"),
      observed.map { it.id },
    )
  }

  @Test
  fun updateRequest_updatesStoredRecordAndRejectsMissingId() = runTest(dispatcher) {
    val fixture = createFixture()
    val initial = sampleRequest(id = "019404a0-0000-7000-8000-000000000001", createdAt = 1000L)
    fixture.repository.saveRequest(initial)

    val saved = fixture.repository.getRequestById(initial.id)!!
    val updated = saved.copy(status = EmergencyStatus.RESOLVED, updatedAtEpochMs = 2500L)
    assertTrue(fixture.repository.updateRequest(updated).isSuccess)
    assertEquals(EmergencyStatus.RESOLVED, fixture.repository.getRequestById(initial.id)?.status)

    val missingResult = fixture.repository.updateRequest(sampleRequest(id = "missing", createdAt = 1000L))
    assertTrue(missingResult.isFailure)
  }

  @Test
  fun deleteRequest_removesRecordAndRejectsMissingId() = runTest(dispatcher) {
    val fixture = createFixture()
    val id = "019404a0-0000-7000-8000-000000000001"
    fixture.repository.saveRequest(sampleRequest(id = id, createdAt = 1000L))

    assertTrue(fixture.repository.deleteRequest(id).isSuccess)
    assertNull(fixture.repository.getRequestById(id))

    val missingDelete = fixture.repository.deleteRequest(id)
    assertTrue(missingDelete.isFailure)
  }

  @Test
  fun entityMapper_fallsBackSafelyOnUnknownEnumStrings() {
    val entity =
      EmergencyEntity(
        id = "legacy-1",
        category = "UNKNOWN_CAT",
        severity = "UNKNOWN_SEV",
        affectedPeople = 0,
        locationNote = "Old Dock",
        details = "Legacy record",
        status = "UNKNOWN_STATUS",
        createdAtEpochMs = 500L,
        updatedAtEpochMs = 500L,
        inboundTrustState = "UNKNOWN_TRUST",
        meshDeliveryState = "UNKNOWN_DELIVERY",
      )

    val domain = entity.toDomain()
    assertEquals(EmergencyCategory.OTHER, domain.category)
    assertEquals(EmergencySeverity.HIGH, domain.severity)
    assertEquals(EmergencyStatus.SAVED_LOCALLY, domain.status)
    assertEquals(InboundTrustState.LOCAL_ORIGIN, domain.inboundTrustState)
    assertEquals(MeshDeliveryState.NOT_QUEUED, domain.meshDeliveryState)
    assertEquals("", domain.originMessageId)
    assertEquals("", domain.originDeviceId)
    assertEquals(1, domain.affectedPeople)

    val withOrigin =
      entity.copy(
        originDeviceId = "dev-origin-1",
        originMessageId = "019404a0-0000-7000-8000-000000000099",
      )
    val roundTripped = withOrigin.toDomain().let { it.copy() }
    assertEquals("dev-origin-1", roundTripped.originDeviceId)
    assertEquals("019404a0-0000-7000-8000-000000000099", roundTripped.originMessageId)
  }

  private fun createFixture(throwOnOutboxWrite: Boolean = false): TestFixture {
    val emergencyMap = linkedMapOf<String, EmergencyEntity>()
    val outboxMap = linkedMapOf<String, MeshOutboxEntity>()
    val seenMap = linkedMapOf<String, SeenMessageEntity>()
    val emergencyFlow = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())

    val txRunner =
      object : DatabaseTransactionRunner {
        override suspend fun <T> runInTransaction(block: suspend () -> T): T {
          val eSnap = emergencyMap.toMap()
          val oSnap = outboxMap.toMap()
          val sSnap = seenMap.toMap()
          return try {
            block()
          } catch (t: Throwable) {
            emergencyMap.clear()
            emergencyMap.putAll(eSnap)
            outboxMap.clear()
            outboxMap.putAll(oSnap)
            seenMap.clear()
            seenMap.putAll(sSnap)
            emergencyFlow.value = emergencyMap.toMap()
            throw t
          }
        }
      }

    val emergencyDao =
      object : EmergencyDao {
        override suspend fun insert(entity: EmergencyEntity) {
          emergencyMap[entity.id] = entity
          emergencyFlow.value = emergencyMap.toMap()
        }

        override suspend fun update(entity: EmergencyEntity): Int {
          if (entity.id !in emergencyMap) return 0
          emergencyMap[entity.id] = entity
          emergencyFlow.value = emergencyMap.toMap()
          return 1
        }

        override suspend fun deleteById(id: String): Int {
          if (emergencyMap.remove(id) == null) return 0
          emergencyFlow.value = emergencyMap.toMap()
          return 1
        }

        override suspend fun getById(id: String): EmergencyEntity? = emergencyMap[id]

        override fun observeAll(): Flow<List<EmergencyEntity>> =
          emergencyFlow.map { map -> map.values.sortedByDescending { it.createdAtEpochMs } }

        override suspend fun updateMeshDeliveryState(
          id: String,
          meshDeliveryState: String,
          updatedAtEpochMs: Long,
        ): Int = 0
      }

    val outboxDao =
      object : MeshOutboxDao {
        override suspend fun insert(entity: MeshOutboxEntity) {
          if (throwOnOutboxWrite) error("Simulated SQLite outbox write failure")
          outboxMap[entity.messageId] = entity
        }

        override suspend fun update(entity: MeshOutboxEntity): Int = 0

        override suspend fun getById(messageId: String): MeshOutboxEntity? = outboxMap[messageId]

        override suspend fun getPendingReadyByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxEntity> =
          emptyList()

        override suspend fun getAllActive(): List<MeshOutboxEntity> = emptyList()

        override fun observeActive(): Flow<List<MeshOutboxEntity>> = MutableStateFlow(emptyList())

        override suspend fun updateState(messageId: String, state: String): Int = 0

        override suspend fun markConfirmedByMessageId(
          messageId: String,
          correlationRequestId: String,
        ): Int = 0

        override suspend fun countOtherActiveForRequest(
          correlationRequestId: String,
          excludeMessageId: String,
        ): Int = 0

        override suspend fun updateRetrySchedule(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long): Int = 0

        override suspend fun updateCheckpoint(
          messageId: String,
          remainingTtlSeconds: Long,
          hopSignature: ByteArray,
          relayerDeviceId: String,
          relayerPublicKey: ByteArray,
          lastCheckpointElapsedMs: Long,
          lastCheckpointWallMs: Long,
        ): Int = 0

        override suspend fun deleteExpiredOlderThan(cutoffEpochMs: Long): Int = 0
      }

    val seenDao =
      object : SeenMessageDao {
        override suspend fun insertIfAbsent(entity: SeenMessageEntity): Long {
          if (entity.messageId in seenMap) return -1L
          seenMap[entity.messageId] = entity
          return 1L
        }

        override suspend fun exists(messageId: String): Boolean = messageId in seenMap

        override suspend fun getAllMessageIds(): List<String> = seenMap.keys.toList()

        override suspend fun deleteExpired(nowEpochMs: Long): Int = 0
      }

    val repository =
      RoomEmergencyRepository(
        emergencyDao = emergencyDao,
        meshOutboxDao = outboxDao,
        seenMessageDao = seenDao,
        transactionRunner = txRunner,
        messageSigner = SoftwareEcdsaMessageSigner(),
        uuidGenerator = UuidV7Generator(timeProvider = { 1_735_200_000_000L }),
        elapsedRealtimeProvider = { 1000L },
        ioDispatcher = dispatcher,
      )
    return TestFixture(repository, emergencyMap, outboxMap, seenMap)
  }

  private class TestFixture(
    val repository: RoomEmergencyRepository,
    val emergencyMap: LinkedHashMap<String, EmergencyEntity>,
    val outboxMap: LinkedHashMap<String, MeshOutboxEntity>,
    val seenMap: LinkedHashMap<String, SeenMessageEntity>,
  )

  private fun sampleRequest(
    id: String,
    createdAt: Long,
  ) = EmergencyRequest(
    id = id,
    category = EmergencyCategory.MEDICAL,
    severity = EmergencySeverity.CRITICAL,
    affectedPeople = 3,
    locationNote = "Central Square",
    details = "Medical supplies urgently needed",
    status = EmergencyStatus.SAVED_LOCALLY,
    createdAtEpochMs = createdAt,
    updatedAtEpochMs = createdAt,
  )
}
