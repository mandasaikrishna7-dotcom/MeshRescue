package com.meshrescue.app.presentation.dashboard

import com.meshrescue.app.data.repository.InMemorySessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainScreenViewModelTest {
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
  fun uiState_reflectsInitialCitizenStateAndZeroSavedRequests() = runTest {
    val emergencyRepository = FakeDashboardEmergencyRepository()
    val sessionRepository = InMemorySessionStateRepository()
    val viewModel = DashboardViewModel(emergencyRepository, sessionRepository)

    val state = viewModel.uiState.value
    assertEquals(UserRole.CITIZEN, state.activeRole)
    assertEquals(0, state.savedRequestCount)
    assertEquals(0, state.criticalRequestCount)
    assertNull(state.storageError)
  }

  @Test
  fun uiState_updatesWhenRoleOrPersistedRequestChanges() = runTest {
    val emergencyRepository = FakeDashboardEmergencyRepository()
    val sessionRepository = InMemorySessionStateRepository()
    val viewModel = DashboardViewModel(emergencyRepository, sessionRepository)
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    sessionRepository.selectRole(UserRole.VOLUNTEER)
    sessionRepository.setVolunteerAvailable(true)
    emergencyRepository.saveRequest(
      EmergencyRequest(
        id = "req-1",
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Sector 4 Clinic",
        details = "Power outage, trauma kit needed",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1000L,
        updatedAtEpochMs = 1000L,
      ),
    )

    val updated = viewModel.uiState.value
    assertEquals(UserRole.VOLUNTEER, updated.activeRole)
    assertEquals(true, updated.volunteerAvailable)
    assertEquals(1, updated.savedRequestCount)
    assertEquals(1, updated.criticalRequestCount)
    assertEquals("Sector 4 Clinic", updated.latestRequest?.locationNote)

    job.cancel()
  }

  @Test
  fun uiState_surfacesStorageErrorWithoutCrashing() = runTest {
    val failingRepository = FakeDashboardEmergencyRepository(shouldThrowOnObserve = true)
    val sessionRepository = InMemorySessionStateRepository()
    val viewModel = DashboardViewModel(failingRepository, sessionRepository)
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    assertEquals("Read failed", viewModel.uiState.value.storageError)

    job.cancel()
  }
}

private class FakeDashboardEmergencyRepository(
  private val shouldThrowOnObserve: Boolean = false,
) : EmergencyRepository {
  private val requests = MutableStateFlow<List<EmergencyRequest>>(emptyList())

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> =
    if (shouldThrowOnObserve) {
      flow { throw IllegalStateException("Read failed") }
    } else {
      requests
    }

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    requests.value.firstOrNull { it.id == id }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
    requests.value = listOf(request) + requests.value
    return Result.success(Unit)
  }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> = Result.success(Unit)

  override suspend fun deleteRequest(id: String): Result<Unit> = Result.success(Unit)
}
