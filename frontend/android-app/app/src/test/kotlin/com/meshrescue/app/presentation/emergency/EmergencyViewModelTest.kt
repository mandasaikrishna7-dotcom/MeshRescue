package com.meshrescue.app.presentation.emergency

import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EmergencyViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun sosPreset_defaultsToCriticalSeverity() {
    val repository = FakeEmergencyFormRepository()
    val viewModel = EmergencyViewModel(emergencyRepository = repository, initialSosPreset = true)

    assertEquals(EmergencySeverity.CRITICAL, viewModel.uiState.value.severity)
  }

  @Test
  fun submitEmergencyRequest_requiresLocationAndDetails() {
    val repository = FakeEmergencyFormRepository()
    val viewModel = EmergencyViewModel(emergencyRepository = repository, initialSosPreset = true)

    viewModel.submitEmergencyRequest()

    assertNotNull(viewModel.uiState.value.locationError)
    assertNotNull(viewModel.uiState.value.detailsError)
    assertEquals(0, repository.saved.size)
  }

  @Test
  fun submitEmergencyRequest_savesValidRequestToRepository() = runTest {
    val repository = FakeEmergencyFormRepository()
    val viewModel =
      EmergencyViewModel(
        emergencyRepository = repository,
        initialSosPreset = true,
        timeProvider = { 123456L },
        idGenerator = { "fixed-id" },
      )

    viewModel.onCategorySelected(EmergencyCategory.MEDICAL)
    viewModel.onIncrementAffected()
    viewModel.onLocationChanged("Main Hall Gate B")
    viewModel.onDetailsChanged("Two injured civilians need first aid")
    viewModel.submitEmergencyRequest()

    assertNull(viewModel.uiState.value.locationError)
    assertNull(viewModel.uiState.value.detailsError)
    assertNull(viewModel.uiState.value.saveError)
    assertNotNull(viewModel.uiState.value.lastSavedRequest)
    assertEquals(1, repository.saved.size)
    val saved = repository.saved.first()
    assertEquals("fixed-id", saved.id)
    assertEquals("Main Hall Gate B", saved.locationNote)
    assertEquals(2, saved.affectedPeople)
    assertEquals(EmergencyStatus.SAVED_LOCALLY, saved.status)
    assertEquals(123456L, saved.createdAtEpochMs)
  }

  @Test
  fun submitEmergencyRequest_surfacesErrorWhenRepositoryFails() = runTest {
    val repository = FakeEmergencyFormRepository(shouldFail = true)
    val viewModel = EmergencyViewModel(emergencyRepository = repository, initialSosPreset = true)

    viewModel.onLocationChanged("Bridge")
    viewModel.onDetailsChanged("Need rescue")
    viewModel.submitEmergencyRequest()

    assertEquals("Disk full", viewModel.uiState.value.saveError)
    assertNull(viewModel.uiState.value.lastSavedRequest)
  }
}

private class FakeEmergencyFormRepository(
  private val shouldFail: Boolean = false,
) : EmergencyRepository {
  val saved = mutableListOf<EmergencyRequest>()
  private val flow = MutableStateFlow<List<EmergencyRequest>>(emptyList())

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> = flow

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    saved.firstOrNull { it.id == id }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
    if (shouldFail) return Result.failure(IllegalStateException("Disk full"))
    saved.add(0, request)
    flow.value = saved.toList()
    return Result.success(Unit)
  }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> = Result.success(Unit)

  override suspend fun deleteRequest(id: String): Result<Unit> = Result.success(Unit)
}
