package com.meshrescue.app.presentation.emergency

import androidx.lifecycle.ViewModel
import com.meshrescue.app.data.repository.AppSessionContainer
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.EmergencySeverity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class EmergencyFormUiState(
  val category: EmergencyCategory = EmergencyCategory.RESCUE,
  val severity: EmergencySeverity = EmergencySeverity.CRITICAL,
  val affectedPeople: Int = 1,
  val locationNote: String = "",
  val details: String = "",
  val locationError: String? = null,
  val detailsError: String? = null,
  val lastSavedDraft: EmergencyDraft? = null,
)

class EmergencyViewModel(
  private val sessionRepository: SessionStateRepository = AppSessionContainer.sessionRepository,
  initialSosPreset: Boolean = false,
) : ViewModel() {
  private val _uiState =
    MutableStateFlow(
      EmergencyFormUiState(
        severity = if (initialSosPreset) EmergencySeverity.CRITICAL else EmergencySeverity.HIGH,
      ),
    )
  val uiState: StateFlow<EmergencyFormUiState> = _uiState.asStateFlow()

  fun onCategorySelected(category: EmergencyCategory) {
    _uiState.update { it.copy(category = category) }
  }

  fun onSeveritySelected(severity: EmergencySeverity) {
    _uiState.update { it.copy(severity = severity) }
  }

  fun onIncrementAffected() {
    _uiState.update { it.copy(affectedPeople = (it.affectedPeople + 1).coerceAtMost(999)) }
  }

  fun onDecrementAffected() {
    _uiState.update { it.copy(affectedPeople = (it.affectedPeople - 1).coerceAtLeast(1)) }
  }

  fun onLocationChanged(value: String) {
    _uiState.update { it.copy(locationNote = value, locationError = null) }
  }

  fun onDetailsChanged(value: String) {
    _uiState.update { it.copy(details = value, detailsError = null) }
  }

  fun submitLocalDraft() {
    val current = _uiState.value
    val trimmedLocation = current.locationNote.trim()
    val trimmedDetails = current.details.trim()

    val locationError =
      if (trimmedLocation.isEmpty()) "Enter a street, building, or landmark." else null
    val detailsError =
      if (trimmedDetails.isEmpty()) "Describe the emergency or required assistance." else null

    if (locationError != null || detailsError != null) {
      _uiState.update {
        it.copy(locationError = locationError, detailsError = detailsError)
      }
      return
    }

    val timeLabel = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    val draft =
      EmergencyDraft(
        id = UUID.randomUUID().toString(),
        category = current.category,
        severity = current.severity,
        affectedPeople = current.affectedPeople,
        locationNote = trimmedLocation,
        details = trimmedDetails,
        createdTimeLabel = timeLabel,
      )
    sessionRepository.addEmergencyDraft(draft)
    _uiState.update {
      it.copy(
        locationNote = "",
        details = "",
        affectedPeople = 1,
        locationError = null,
        detailsError = null,
        lastSavedDraft = draft,
      )
    }
  }

  fun dismissSavedBanner() {
    _uiState.update { it.copy(lastSavedDraft = null) }
  }
}
