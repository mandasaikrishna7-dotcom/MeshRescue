package com.meshrescue.app.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.communication.sync.BackendGatewayAuthManager
import com.meshrescue.app.communication.sync.BackendGatewayUiState
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.UserRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
  val selectedRole: UserRole = UserRole.CITIZEN,
  val bleRadioEnabled: Boolean = false,
  val wifiDirectEnabled: Boolean = false,
  val backgroundSyncEnabled: Boolean = false,
  val gateway: BackendGatewayUiState = BackendGatewayUiState(),
)

class SettingsViewModel(
  private val sessionRepository: SessionStateRepository,
  private val gatewayAuthManager: BackendGatewayAuthManager? = null,
) : ViewModel() {

  private val fallbackGatewayState = MutableStateFlow(BackendGatewayUiState())

  val uiState: StateFlow<SettingsUiState> =
    combine(
      sessionRepository.selectedRole,
      gatewayAuthManager?.uiState ?: fallbackGatewayState,
    ) { role, gatewayState ->
      SettingsUiState(
        selectedRole = role,
        backgroundSyncEnabled = gatewayState.baseUrl.isNotBlank() && gatewayState.isAuthenticated,
        gateway = gatewayState,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = SettingsUiState(),
    )

  init {
    if (gatewayAuthManager != null) {
      viewModelScope.launch {
        gatewayAuthManager.refreshState()
      }
    }
  }

  fun onRoleSelected(role: UserRole) {
    sessionRepository.selectRole(role)
  }

  fun onSaveBackendUrl(url: String) {
    gatewayAuthManager ?: return
    viewModelScope.launch {
      gatewayAuthManager.saveBaseUrl(url)
    }
  }

  fun onCheckBackendHealth() {
    gatewayAuthManager ?: return
    viewModelScope.launch {
      gatewayAuthManager.checkHealth()
    }
  }

  fun onSignInBackend(
    email: String,
    password: String,
  ) {
    gatewayAuthManager ?: return
    viewModelScope.launch {
      gatewayAuthManager.signIn(email, password)
    }
  }

  fun onRegisterCitizenBackend(
    email: String,
    password: String,
  ) {
    gatewayAuthManager ?: return
    viewModelScope.launch {
      gatewayAuthManager.registerCitizen(email, password)
    }
  }

  fun onSignOutBackend() {
    gatewayAuthManager ?: return
    viewModelScope.launch {
      gatewayAuthManager.signOut()
    }
  }

  fun onSyncPendingNow() {
    gatewayAuthManager ?: return
    viewModelScope.launch {
      gatewayAuthManager.syncPendingNow()
    }
  }
}
