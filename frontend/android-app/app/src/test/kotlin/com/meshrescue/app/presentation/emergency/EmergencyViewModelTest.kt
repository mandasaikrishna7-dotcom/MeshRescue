package com.meshrescue.app.presentation.emergency

import com.meshrescue.app.data.repository.InMemorySessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencySeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class EmergencyViewModelTest {
  @Test
  fun sosPreset_defaultsToCriticalSeverity() {
    val repository = InMemorySessionStateRepository()
    val viewModel = EmergencyViewModel(sessionRepository = repository, initialSosPreset = true)

    assertEquals(EmergencySeverity.CRITICAL, viewModel.uiState.value.severity)
  }

  @Test
  fun submitLocalDraft_requiresLocationAndDetails() {
    val repository = InMemorySessionStateRepository()
    val viewModel = EmergencyViewModel(sessionRepository = repository, initialSosPreset = true)

    viewModel.submitLocalDraft()

    assertNotNull(viewModel.uiState.value.locationError)
    assertNotNull(viewModel.uiState.value.detailsError)
    assertEquals(0, repository.sessionDrafts.value.size)
  }

  @Test
  fun submitLocalDraft_savesValidDraftToSessionRepository() {
    val repository = InMemorySessionStateRepository()
    val viewModel = EmergencyViewModel(sessionRepository = repository, initialSosPreset = true)

    viewModel.onCategorySelected(EmergencyCategory.MEDICAL)
    viewModel.onIncrementAffected()
    viewModel.onLocationChanged("Main Hall Gate B")
    viewModel.onDetailsChanged("Two injured civilians need first aid")
    viewModel.submitLocalDraft()

    assertNull(viewModel.uiState.value.locationError)
    assertNull(viewModel.uiState.value.detailsError)
    assertNotNull(viewModel.uiState.value.lastSavedDraft)
    assertEquals(1, repository.sessionDrafts.value.size)
    assertEquals("Main Hall Gate B", repository.sessionDrafts.value.first().locationNote)
    assertEquals(2, repository.sessionDrafts.value.first().affectedPeople)
  }
}
