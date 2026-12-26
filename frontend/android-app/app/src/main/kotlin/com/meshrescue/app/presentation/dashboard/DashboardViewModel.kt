package com.meshrescue.app.presentation.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.data.repository.AppSessionContainer
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.UserRole
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class DashboardUiState(
  val activeRole: UserRole = UserRole.CITIZEN,
  val sessionDraftCount: Int = 0,
  val criticalDraftCount: Int = 0,
  val latestDraft: EmergencyDraft? = null,
  val volunteerAvailable: Boolean = false,
)

class DashboardViewModel(
  sessionRepository: SessionStateRepository = AppSessionContainer.sessionRepository,
) : ViewModel() {
  val uiState: StateFlow<DashboardUiState> =
    combine(
      sessionRepository.selectedRole,
      sessionRepository.sessionDrafts,
      sessionRepository.volunteerAvailable,
    ) { role, drafts, volunteerAvailable ->
      DashboardUiState(
        activeRole = role,
        sessionDraftCount = drafts.size,
        criticalDraftCount = drafts.count { it.severity == EmergencySeverity.CRITICAL },
        latestDraft = drafts.firstOrNull(),
        volunteerAvailable = volunteerAvailable,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = DashboardUiState(),
    )
}
