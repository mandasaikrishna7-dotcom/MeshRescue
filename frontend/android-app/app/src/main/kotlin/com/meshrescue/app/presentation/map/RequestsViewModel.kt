package com.meshrescue.app.presentation.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class RequestsFilter(val label: String) {
  ALL("All"),
  CRITICAL("Critical SOS"),
  MEDICAL("Medical"),
  SUPPLIES("Shelter / Supplies"),
}

data class RequestsUiState(
  val selectedFilter: RequestsFilter = RequestsFilter.ALL,
  val requests: List<EmergencyRequest> = emptyList(),
  val trackedItems: List<TrackedEmergencyItem> = emptyList(),
  val trackingByRequestId: Map<String, CitizenEmergencyTracking> = emptyMap(),
  val totalSavedCount: Int = 0,
  val errorMessage: String? = null,
)

class RequestsViewModel(
  private val emergencyRepository: EmergencyRepository,
  private val timeProvider: () -> Long = System::currentTimeMillis,
  internetConnectedFlow: Flow<Boolean> = flowOf(false),
) : ViewModel() {
  private val selectedFilter = MutableStateFlow(RequestsFilter.ALL)
  private val actionError = MutableStateFlow<String?>(null)

  private val repositoryRequests =
    emergencyRepository
      .observeAllRequests()
      .map<List<EmergencyRequest>, Pair<List<EmergencyRequest>, String?>> { list -> list to null }
      .catch { throwable ->
        emit(emptyList<EmergencyRequest>() to (throwable.message ?: "Failed to read local requests."))
      }

  private val repositoryTracking =
    emergencyRepository
      .observeResponseTracking()
      .catch { emit(emptyMap()) }

  private val repositoryBackendSync =
    emergencyRepository
      .observeBackendSync()
      .catch { emit(emptyMap<String, BackendSyncRecord>()) }

  private val safeInternetFlow = internetConnectedFlow.catch { emit(false) }

  private val trackingAndSyncCombined =
    combine(repositoryTracking, repositoryBackendSync, safeInternetFlow) { tracking, sync, online ->
      Triple(tracking, sync, online)
    }

  val uiState: StateFlow<RequestsUiState> =
    combine(
      selectedFilter,
      repositoryRequests,
      trackingAndSyncCombined,
      actionError,
    ) { filter, requestsAndError, trackingSyncOnline, pendingActionError ->
      val (allRequests, loadError) = requestsAndError
      val (trackingMap, backendSyncMap, isOnline) = trackingSyncOnline
      val filtered =
        when (filter) {
          RequestsFilter.ALL -> allRequests
          RequestsFilter.CRITICAL -> allRequests.filter { it.severity == EmergencySeverity.CRITICAL }
          RequestsFilter.MEDICAL -> allRequests.filter { it.category == EmergencyCategory.MEDICAL }
          RequestsFilter.SUPPLIES -> allRequests.filter { it.category == EmergencyCategory.SUPPLIES }
        }
      val trackedItems =
        filtered.map { request ->
          val tracking = trackingMap[request.id]
          val syncRecord = backendSyncMap[request.id]
          TrackedEmergencyItem(
            request = request,
            tracking = tracking,
            presentation = buildCitizenTrackingPresentation(request, tracking, syncRecord, isOnline),
            backendSync = syncRecord,
          )
        }
      RequestsUiState(
        selectedFilter = filter,
        requests = filtered,
        trackedItems = trackedItems,
        trackingByRequestId = trackingMap,
        totalSavedCount = allRequests.size,
        errorMessage = pendingActionError ?: loadError,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = RequestsUiState(),
    )

  fun onFilterSelected(filter: RequestsFilter) {
    selectedFilter.value = filter
  }

  fun onToggleResolved(request: EmergencyRequest) {
    val nextStatus =
      if (request.status == EmergencyStatus.RESOLVED) {
        EmergencyStatus.SAVED_LOCALLY
      } else {
        EmergencyStatus.RESOLVED
      }
    val updated =
      request.copy(
        status = nextStatus,
        updatedAtEpochMs = timeProvider(),
      )
    viewModelScope.launch {
      actionError.value = null
      emergencyRepository.updateRequest(updated).onFailure { throwable ->
        actionError.value = throwable.message ?: "Unable to update request status."
      }
    }
  }

  fun onDeleteRequest(id: String) {
    viewModelScope.launch {
      actionError.value = null
      emergencyRepository.deleteRequest(id).onFailure { throwable ->
        actionError.value = throwable.message ?: "Unable to delete emergency request."
      }
    }
  }

  fun dismissError() {
    actionError.value = null
  }
}
