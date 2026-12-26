package com.meshrescue.app.presentation.emergency

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EmergencyFormUiState(
  val category: EmergencyCategory = EmergencyCategory.RESCUE,
  val severity: EmergencySeverity = EmergencySeverity.CRITICAL,
  val affectedPeople: Int = 1,
  val locationNote: String = "",
  val details: String = "",
  val locationError: String? = null,
  val detailsError: String? = null,
  val isSaving: Boolean = false,
  val saveError: String? = null,
  val lastSavedRequest: EmergencyRequest? = null,
)

class EmergencyViewModel(
  private val emergencyRepository: EmergencyRepository,
  initialSosPreset: Boolean = false,
  private val timeProvider: () -> Long = System::currentTimeMillis,
  private val idGenerator: () -> String = { UUID.randomUUID().toString() },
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
    _uiState.update { it.copy(locationNote = value, locationError = null, saveError = null) }
  }

  fun onDetailsChanged(value: String) {
    _uiState.update { it.copy(details = value, detailsError = null, saveError = null) }
  }

  fun submitEmergencyRequest() {
    val current = _uiState.value
    if (current.isSaving) return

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

    val now = timeProvider()
    val request =
      EmergencyRequest(
        id = idGenerator(),
        category = current.category,
        severity = current.severity,
        affectedPeople = current.affectedPeople,
        locationNote = trimmedLocation,
        details = trimmedDetails,
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = now,
        updatedAtEpochMs = now,
      )

    _uiState.update { it.copy(isSaving = true, saveError = null) }

    viewModelScope.launch {
      emergencyRepository
        .saveRequest(request)
        .onSuccess {
          _uiState.update {
            it.copy(
              locationNote = "",
              details = "",
              affectedPeople = 1,
              locationError = null,
              detailsError = null,
              isSaving = false,
              saveError = null,
              lastSavedRequest = request,
            )
          }
        }.onFailure { throwable ->
          _uiState.update {
            it.copy(
              isSaving = false,
              saveError =
                throwable.message ?: "Could not save emergency request to local database.",
            )
          }
        }
    }
  }

  fun dismissSavedBanner() {
    _uiState.update { it.copy(lastSavedRequest = null) }
  }
}
