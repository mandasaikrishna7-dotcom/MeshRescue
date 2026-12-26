package com.meshrescue.app.presentation

import com.meshrescue.app.data.repository.InMemorySessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.presentation.map.RequestsFilter
import com.meshrescue.app.presentation.map.RequestsViewModel
import com.meshrescue.app.presentation.settings.SettingsViewModel
import com.meshrescue.app.presentation.volunteer.VolunteerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FeatureViewModelsTest {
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
  fun requestsViewModel_filtersUpdatesAndDeletesRequests() = runTest {
    val repository = FakeRequestsEmergencyRepository()
    repository.saveRequest(
      EmergencyRequest(
        id = "1",
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Ward A",
        details = "Medical aid",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1000L,
        updatedAtEpochMs = 1000L,
      ),
    )
    repository.saveRequest(
      EmergencyRequest(
        id = "2",
        category = EmergencyCategory.SUPPLIES,
        severity = EmergencySeverity.MODERATE,
        affectedPeople = 5,
        locationNote = "Depot B",
        details = "Water needed",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 2000L,
        updatedAtEpochMs = 2000L,
      ),
    )

    val viewModel = RequestsViewModel(repository, timeProvider = { 5000L })
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    assertEquals(2, viewModel.uiState.value.requests.size)

    viewModel.onFilterSelected(RequestsFilter.CRITICAL)
    assertEquals(1, viewModel.uiState.value.requests.size)
    assertEquals("1", viewModel.uiState.value.requests.first().id)

    viewModel.onFilterSelected(RequestsFilter.SUPPLIES)
    assertEquals(1, viewModel.uiState.value.requests.size)
    assertEquals("2", viewModel.uiState.value.requests.first().id)

    viewModel.onFilterSelected(RequestsFilter.ALL)
    val target = viewModel.uiState.value.requests.first { it.id == "1" }
    viewModel.onToggleResolved(target)
    assertEquals(
      EmergencyStatus.RESOLVED,
      viewModel.uiState.value.requests.first { it.id == "1" }.status,
    )

    viewModel.onDeleteRequest("2")
    assertEquals(1, viewModel.uiState.value.requests.size)
    assertEquals("1", viewModel.uiState.value.requests.first().id)

    job.cancel()
  }

  @Test
  fun volunteerViewModel_togglesAvailabilityAndCapabilities() = runTest {
    val repository = InMemorySessionStateRepository()
    val viewModel = VolunteerViewModel(repository)
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    assertFalse(viewModel.uiState.value.isAvailable)
    viewModel.onAvailabilityChanged(true)
    assertTrue(viewModel.uiState.value.isAvailable)

    viewModel.onCapabilityToggled("Search & Rescue")
    assertTrue("Search & Rescue" in viewModel.uiState.value.selectedCapabilities)

    job.cancel()
  }

  @Test
  fun settingsViewModel_updatesSelectedRole() = runTest {
    val repository = InMemorySessionStateRepository()
    val viewModel = SettingsViewModel(repository)
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    assertEquals(UserRole.CITIZEN, viewModel.uiState.value.selectedRole)
    viewModel.onRoleSelected(UserRole.ADMIN)
    assertEquals(UserRole.ADMIN, viewModel.uiState.value.selectedRole)

    job.cancel()
  }
}

private class FakeRequestsEmergencyRepository : EmergencyRepository {
  private val state = MutableStateFlow<List<EmergencyRequest>>(emptyList())

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> = state

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    state.value.firstOrNull { it.id == id }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> {
    state.value = (listOf(request) + state.value).sortedByDescending { it.createdAtEpochMs }
    return Result.success(Unit)
  }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> {
    state.value = state.value.map { if (it.id == request.id) request else it }
    return Result.success(Unit)
  }

  override suspend fun deleteRequest(id: String): Result<Unit> {
    state.value = state.value.filterNot { it.id == id }
    return Result.success(Unit)
  }
}
