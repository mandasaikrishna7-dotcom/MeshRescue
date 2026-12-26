package com.meshrescue.app.presentation.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class DashboardUiState(
  val activeRole: UserRole = UserRole.CITIZEN,
  val savedRequestCount: Int = 0,
  val criticalRequestCount: Int = 0,
  val latestRequest: EmergencyRequest? = null,
  val volunteerAvailable: Boolean = false,
  val storageError: String? = null,
)

class DashboardViewModel(
  emergencyRepository: EmergencyRepository,
  sessionRepository: SessionStateRepository,
) : ViewModel() {
  private val requestsResultFlow =
    emergencyRepository
      .observeAllRequests()
      .map<List<EmergencyRequest>, Pair<List<EmergencyRequest>, String?>> { list -> list to null }
      .catch { throwable ->
        emit(emptyList<EmergencyRequest>() to (throwable.message ?: "Unable to load local database."))
      }

  val uiState: StateFlow<DashboardUiState> =
    combine(
      sessionRepository.selectedRole,
      requestsResultFlow,
      sessionRepository.volunteerAvailable,
    ) { role, requestsAndError, volunteerAvailable ->
      val (requests, error) = requestsAndError
      DashboardUiState(
        activeRole = role,
        savedRequestCount = requests.size,
        criticalRequestCount = requests.count { it.severity == EmergencySeverity.CRITICAL },
        latestRequest = requests.firstOrNull(),
        volunteerAvailable = volunteerAvailable,
        storageError = error,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = DashboardUiState(),
    )
}
