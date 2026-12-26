package com.meshrescue.app.presentation.dashboard

import com.meshrescue.app.data.repository.InMemorySessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.UserRole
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
  fun uiState_reflectsInitialCitizenStateAndZeroDrafts() = runTest {
    val repository = InMemorySessionStateRepository()
    val viewModel = DashboardViewModel(repository)

    val state = viewModel.uiState.value
    assertEquals(UserRole.CITIZEN, state.activeRole)
    assertEquals(0, state.sessionDraftCount)
    assertEquals(0, state.criticalDraftCount)
  }

  @Test
  fun uiState_updatesWhenRoleOrDraftChanges() = runTest {
    val repository = InMemorySessionStateRepository()
    val viewModel = DashboardViewModel(repository)
    val job = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect() }

    repository.selectRole(UserRole.VOLUNTEER)
    repository.setVolunteerAvailable(true)
    repository.addEmergencyDraft(
      EmergencyDraft(
        id = "draft-1",
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Sector 4 Clinic",
        details = "Power outage, trauma kit needed",
        createdTimeLabel = "12:00",
      ),
    )

    val updated = viewModel.uiState.value
    assertEquals(UserRole.VOLUNTEER, updated.activeRole)
    assertEquals(true, updated.volunteerAvailable)
    assertEquals(1, updated.sessionDraftCount)
    assertEquals(1, updated.criticalDraftCount)
    assertEquals("Sector 4 Clinic", updated.latestDraft?.locationNote)

    job.cancel()
  }
}
