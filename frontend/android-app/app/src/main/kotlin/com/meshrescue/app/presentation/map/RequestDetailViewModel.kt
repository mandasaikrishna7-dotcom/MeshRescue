package com.meshrescue.app.presentation.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyRequest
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

data class RequestDetailUiState(
  val requestId: String = "",
  val isLoading: Boolean = true,
  val item: TrackedEmergencyItem? = null,
  val isDeleted: Boolean = false,
  val errorMessage: String? = null,
)

class RequestDetailViewModel(
  private val requestId: String,
  private val emergencyRepository: EmergencyRepository,
  private val timeProvider: () -> Long = System::currentTimeMillis,
  internetConnectedFlow: Flow<Boolean> = flowOf(false),
) : ViewModel() {
  private val actionError = MutableStateFlow<String?>(null)
  private val deletedFlag = MutableStateFlow(false)

  private val requestFlow =
    emergencyRepository
      .observeAllRequests()
      .map<List<EmergencyRequest>, Pair<EmergencyRequest?, String?>> { list ->
        list.firstOrNull { it.id == requestId } to null
      }
      .catch { throwable ->
        emit(null to (throwable.message ?: "Unable to read emergency request."))
      }

  private val trackingFlow =
    emergencyRepository
      .observeResponseTrackingForRequest(requestId)
      .map<CitizenEmergencyTracking?, CitizenEmergencyTracking?> { it }
      .catch { emit(null) }

  private val backendSyncFlow =
    emergencyRepository
      .observeBackendSyncForRequest(requestId)
      .map<BackendSyncRecord?, BackendSyncRecord?> { it }
      .catch { emit(null) }

  private val safeInternetFlow = internetConnectedFlow.catch { emit(false) }

  private val trackingAndSyncCombined =
    combine(trackingFlow, backendSyncFlow, safeInternetFlow) { tracking, sync, online ->
      Triple(tracking, sync, online)
    }

  val uiState: StateFlow<RequestDetailUiState> =
    combine(
      requestFlow,
      trackingAndSyncCombined,
      deletedFlag,
      actionError,
    ) { requestAndError, trackingSyncOnline, isDeleted, pendingError ->
      val (request, loadError) = requestAndError
      val (tracking, syncRecord, isOnline) = trackingSyncOnline
      val trackedItem =
        request?.let {
          TrackedEmergencyItem(
            request = it,
            tracking = tracking,
            presentation = buildCitizenTrackingPresentation(it, tracking, syncRecord, isOnline),
            backendSync = syncRecord,
          )
        }
      RequestDetailUiState(
        requestId = requestId,
        isLoading = false,
        item = trackedItem,
        isDeleted = isDeleted,
        errorMessage = pendingError ?: loadError,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = RequestDetailUiState(requestId = requestId, isLoading = true),
    )

  fun onToggleResolved() {
    val current = uiState.value.item?.request ?: return
    val nextStatus =
      if (current.status == EmergencyStatus.RESOLVED) {
        EmergencyStatus.SAVED_LOCALLY
      } else {
        EmergencyStatus.RESOLVED
      }
    viewModelScope.launch {
      actionError.value = null
      emergencyRepository
        .updateRequest(
          current.copy(
            status = nextStatus,
            updatedAtEpochMs = timeProvider(),
          ),
        ).onFailure { throwable ->
          actionError.value = throwable.message ?: "Unable to update local status."
        }
    }
  }

  fun onDeleteRequest() {
    viewModelScope.launch {
      actionError.value = null
      emergencyRepository
        .deleteRequest(requestId)
        .onSuccess { deletedFlag.value = true }
        .onFailure { throwable ->
          actionError.value = throwable.message ?: "Unable to delete emergency request."
        }
    }
  }

  fun dismissError() {
    actionError.value = null
  }
}
