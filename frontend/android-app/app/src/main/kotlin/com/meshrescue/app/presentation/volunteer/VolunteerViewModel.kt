package com.meshrescue.app.presentation.volunteer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.data.repository.SessionStateRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class VolunteerUiState(
  val isAvailable: Boolean = false,
  val selectedCapabilities: Set<String> = emptySet(),
  val lastUpdatedAtEpochMs: Long = 0L,
  val allCapabilities: List<String> =
    listOf(
      "First Aid & Triage",
      "Search & Rescue",
      "Supply Logistics",
      "Mesh Relay Node",
    ),
)

class VolunteerViewModel(
  private val sessionRepository: SessionStateRepository,
) : ViewModel() {
  private val capabilityCatalog =
    listOf(
      "First Aid & Triage",
      "Search & Rescue",
      "Supply Logistics",
      "Mesh Relay Node",
    )

  val uiState: StateFlow<VolunteerUiState> =
    combine(
      sessionRepository.volunteerAvailable,
      sessionRepository.volunteerCapabilities,
      sessionRepository.volunteerProfileUpdatedAtEpochMs,
    ) { available, selected, updatedAt ->
      VolunteerUiState(
        isAvailable = available,
        selectedCapabilities = selected,
        lastUpdatedAtEpochMs = updatedAt,
        allCapabilities = capabilityCatalog,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = VolunteerUiState(),
    )

  fun onAvailabilityChanged(available: Boolean) {
    sessionRepository.setVolunteerAvailable(available)
  }

  fun onCapabilityToggled(capability: String) {
    sessionRepository.toggleVolunteerCapability(capability)
  }
}
