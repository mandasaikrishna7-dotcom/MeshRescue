package com.meshrescue.app.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.data.repository.AppSessionContainer
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.UserRole
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class SettingsUiState(
  val selectedRole: UserRole = UserRole.CITIZEN,
  val bleRadioEnabled: Boolean = false,
  val wifiDirectEnabled: Boolean = false,
  val backgroundSyncEnabled: Boolean = false,
)

class SettingsViewModel(
  private val sessionRepository: SessionStateRepository = AppSessionContainer.sessionRepository,
) : ViewModel() {
  val uiState: StateFlow<SettingsUiState> =
    sessionRepository.selectedRole
      .map { role -> SettingsUiState(selectedRole = role) }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState(),
      )

  fun onRoleSelected(role: UserRole) {
    sessionRepository.selectRole(role)
  }
}
