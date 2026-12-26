package com.meshrescue.app.data.repository

import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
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
  fun saveAndGetById_persistsAndMapsDomainFields() = runTest(dispatcher) {
    val dao = FakeEmergencyDao()
    val repository = RoomEmergencyRepository(dao, dispatcher)
    val request = sampleRequest(id = "req-1", createdAt = 1000L)

    val saveResult = repository.saveRequest(request)
    assertTrue(saveResult.isSuccess)

    val loaded = repository.getRequestById("req-1")
    assertEquals(request, loaded)
  }

  @Test
  fun observeAllRequests_returnsNewestFirst() = runTest(dispatcher) {
    val dao = FakeEmergencyDao()
    val repository = RoomEmergencyRepository(dao, dispatcher)

    repository.saveRequest(sampleRequest(id = "older", createdAt = 1000L))
    repository.saveRequest(sampleRequest(id = "newer", createdAt = 2000L))

    val observed = repository.observeAllRequests().first()
    assertEquals(listOf("newer", "older"), observed.map { it.id })
  }

  @Test
  fun updateRequest_updatesStoredRecordAndRejectsMissingId() = runTest(dispatcher) {
    val dao = FakeEmergencyDao()
    val repository = RoomEmergencyRepository(dao, dispatcher)
    val initial = sampleRequest(id = "req-1", createdAt = 1000L)
    repository.saveRequest(initial)

    val updated = initial.copy(status = EmergencyStatus.RESOLVED, updatedAtEpochMs = 2500L)
    assertTrue(repository.updateRequest(updated).isSuccess)
    assertEquals(EmergencyStatus.RESOLVED, repository.getRequestById("req-1")?.status)

    val missingResult = repository.updateRequest(sampleRequest(id = "missing", createdAt = 1000L))
    assertTrue(missingResult.isFailure)
  }

  @Test
  fun deleteRequest_removesRecordAndRejectsMissingId() = runTest(dispatcher) {
    val dao = FakeEmergencyDao()
    val repository = RoomEmergencyRepository(dao, dispatcher)
    repository.saveRequest(sampleRequest(id = "req-1", createdAt = 1000L))

    assertTrue(repository.deleteRequest("req-1").isSuccess)
    assertNull(repository.getRequestById("req-1"))

    val missingDelete = repository.deleteRequest("req-1")
    assertTrue(missingDelete.isFailure)
  }

  @Test
  fun saveRequest_returnsFailureWhenDaoThrows() = runTest(dispatcher) {
    val dao = FakeEmergencyDao(shouldThrowOnWrite = true)
    val repository = RoomEmergencyRepository(dao, dispatcher)

    val result = repository.saveRequest(sampleRequest(id = "req-1", createdAt = 1000L))
    assertTrue(result.isFailure)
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
      )

    val domain = entity.toDomain()
    assertEquals(EmergencyCategory.OTHER, domain.category)
    assertEquals(EmergencySeverity.HIGH, domain.severity)
    assertEquals(EmergencyStatus.SAVED_LOCALLY, domain.status)
    assertEquals(1, domain.affectedPeople)
  }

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

private class FakeEmergencyDao(
  private val shouldThrowOnWrite: Boolean = false,
) : EmergencyDao {
  private val storage = MutableStateFlow<Map<String, EmergencyEntity>>(emptyMap())

  override suspend fun insert(entity: EmergencyEntity) {
    if (shouldThrowOnWrite) error("Simulated SQLite write error")
    storage.value = storage.value + (entity.id to entity)
  }

  override suspend fun update(entity: EmergencyEntity): Int {
    if (shouldThrowOnWrite) error("Simulated SQLite write error")
    if (entity.id !in storage.value) return 0
    storage.value = storage.value + (entity.id to entity)
    return 1
  }

  override suspend fun deleteById(id: String): Int {
    if (shouldThrowOnWrite) error("Simulated SQLite write error")
    if (id !in storage.value) return 0
    storage.value = storage.value - id
    return 1
  }

  override suspend fun getById(id: String): EmergencyEntity? = storage.value[id]

  override fun observeAll(): Flow<List<EmergencyEntity>> =
    storage.map { map -> map.values.sortedByDescending { it.createdAtEpochMs } }
}
