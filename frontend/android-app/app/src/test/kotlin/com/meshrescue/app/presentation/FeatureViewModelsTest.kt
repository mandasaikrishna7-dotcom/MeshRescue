package com.meshrescue.app.presentation

import com.meshrescue.app.data.repository.InMemorySessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.presentation.map.RequestsFilter
import com.meshrescue.app.presentation.map.RequestsViewModel
import com.meshrescue.app.presentation.settings.SettingsViewModel
import com.meshrescue.app.presentation.volunteer.VolunteerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
  fun requestsViewModel_filtersSessionDrafts() = runTest {
    val repository = InMemorySessionStateRepository()
    repository.addEmergencyDraft(
      EmergencyDraft(
        id = "1",
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Ward A",
        details = "Medical aid",
        createdTimeLabel = "10:00",
      ),
    )
    repository.addEmergencyDraft(
      EmergencyDraft(
        id = "2",
        category = EmergencyCategory.SUPPLIES,
        severity = EmergencySeverity.MODERATE,
        affectedPeople = 5,
        locationNote = "Depot B",
        details = "Water needed",
        createdTimeLabel = "10:05",
      ),
    )

    val viewModel = RequestsViewModel(repository)
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    assertEquals(2, viewModel.uiState.value.drafts.size)

    viewModel.onFilterSelected(RequestsFilter.CRITICAL)
    assertEquals(1, viewModel.uiState.value.drafts.size)
    assertEquals("1", viewModel.uiState.value.drafts.first().id)

    viewModel.onFilterSelected(RequestsFilter.SUPPLIES)
    assertEquals(1, viewModel.uiState.value.drafts.size)
    assertEquals("2", viewModel.uiState.value.drafts.first().id)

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
