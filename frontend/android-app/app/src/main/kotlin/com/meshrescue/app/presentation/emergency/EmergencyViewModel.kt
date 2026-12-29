package com.meshrescue.app.presentation.emergency

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.communication.messaging.SosSubmissionCoordinator
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EmergencyFormUiState(
  val category: EmergencyCategory = EmergencyCategory.RESCUE,
  val severity: EmergencySeverity = EmergencySeverity.CRITICAL,
  val affectedPeople: Int = 1,
  val locationNote: String = "",
  val details: String = "",
  val isSosPreset: Boolean = false,
  val locationError: String? = null,
  val detailsError: String? = null,
  val isSaving: Boolean = false,
  val saveError: String? = null,
  val lastSavedRequest: EmergencyRequest? = null,
)

class EmergencyViewModel(
  private val emergencyRepository: EmergencyRepository,
  private val sosSubmissionCoordinator: SosSubmissionCoordinator =
    SosSubmissionCoordinator(emergencyRepository = emergencyRepository),
  initialSosPreset: Boolean = false,
  private val timeProvider: () -> Long = System::currentTimeMillis,
  private val idGenerator: () -> String = { defaultUuidGenerator.nextId() },
) : ViewModel() {
  private val submitLock = Any()
  private var isSubmitInFlight: Boolean = false
  private var pendingRetryRequestId: String? = null
  private var pendingRetryCreatedAtEpochMs: Long? = null
  @Volatile
  private var lastSubmittedRequestId: String? = null

  private val _uiState =
    MutableStateFlow(
      EmergencyFormUiState(
        severity = if (initialSosPreset) EmergencySeverity.CRITICAL else EmergencySeverity.HIGH,
        isSosPreset = initialSosPreset,
      ),
    )
  val uiState: StateFlow<EmergencyFormUiState> = _uiState.asStateFlow()

  init {
    viewModelScope.launch {
      emergencyRepository
        .observeAllRequests()
        .catch { /* Preserve latest form/banner state if background observation hits an error. */ }
        .collect { requests ->
          val trackedId = lastSubmittedRequestId ?: return@collect
          val liveMatch = requests.firstOrNull { it.id == trackedId } ?: return@collect
          _uiState.update { current ->
            if (current.lastSavedRequest?.id == trackedId) {
              current.copy(lastSavedRequest = liveMatch)
            } else {
              current
            }
          }
        }
    }
  }

  fun onCategorySelected(category: EmergencyCategory) {
    _uiState.update { it.copy(category = category, saveError = null) }
  }

  fun onSeveritySelected(severity: EmergencySeverity) {
    _uiState.update { it.copy(severity = severity, saveError = null) }
  }

  fun onIncrementAffected() {
    _uiState.update { it.copy(affectedPeople = (it.affectedPeople + 1).coerceAtMost(999), saveError = null) }
  }

  fun onDecrementAffected() {
    _uiState.update { it.copy(affectedPeople = (it.affectedPeople - 1).coerceAtLeast(1), saveError = null) }
  }

  fun onLocationChanged(value: String) {
    _uiState.update { it.copy(locationNote = value, locationError = null, saveError = null) }
  }

  fun onDetailsChanged(value: String) {
    _uiState.update { it.copy(details = value, detailsError = null, saveError = null) }
  }

  fun retryFailedSubmission() {
    submitEmergencyRequest()
  }

  fun submitEmergencyRequest() {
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

    val request: EmergencyRequest
    synchronized(submitLock) {
      if (isSubmitInFlight || _uiState.value.isSaving) return
      isSubmitInFlight = true
      val requestId = pendingRetryRequestId ?: idGenerator().also { pendingRetryRequestId = it }
      val createdAt =
        pendingRetryCreatedAtEpochMs ?: timeProvider().also { pendingRetryCreatedAtEpochMs = it }
      val now = timeProvider()
      request =
        EmergencyRequest(
          id = requestId,
          category = current.category,
          severity = current.severity,
          affectedPeople = current.affectedPeople,
          locationNote = trimmedLocation,
          details = trimmedDetails,
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = createdAt,
          updatedAtEpochMs = now,
        )
    }

    _uiState.update { it.copy(isSaving = true, saveError = null) }

    viewModelScope.launch {
      try {
        val result = sosSubmissionCoordinator.submitAndSchedule(request)
        if (result.isSuccess) {
          val persisted = result.getOrThrow()
          synchronized(submitLock) {
            pendingRetryRequestId = null
            pendingRetryCreatedAtEpochMs = null
            isSubmitInFlight = false
          }
          lastSubmittedRequestId = persisted.id
          _uiState.update {
            it.copy(
              locationNote = "",
              details = "",
              affectedPeople = 1,
              locationError = null,
              detailsError = null,
              isSaving = false,
              saveError = null,
              lastSavedRequest = persisted,
            )
          }
        } else {
          val err = result.exceptionOrNull()
          synchronized(submitLock) {
            isSubmitInFlight = false
          }
          _uiState.update {
            it.copy(
              isSaving = false,
              saveError = err?.message ?: "Could not save and queue SOS offline.",
            )
          }
        }
      } catch (cancel: CancellationException) {
        synchronized(submitLock) {
          isSubmitInFlight = false
        }
        _uiState.update { it.copy(isSaving = false) }
        throw cancel
      } finally {
        synchronized(submitLock) {
          isSubmitInFlight = false
        }
      }
    }
  }

  fun dismissSavedBanner() {
    lastSubmittedRequestId = null
    _uiState.update { it.copy(lastSavedRequest = null) }
  }

  companion object {
    private val defaultUuidGenerator = UuidV7Generator()
  }
}
