package com.meshrescue.app.data.repository

import com.meshrescue.app.domain.model.UserRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Holds session-only UI preferences (active role preview and volunteer readiness toggles).
 * Emergency requests are persisted separately in Room via [com.meshrescue.app.domain.repository.EmergencyRepository].
 */
interface SessionStateRepository {
  val selectedRole: StateFlow<UserRole>
  val volunteerAvailable: StateFlow<Boolean>
  val volunteerCapabilities: StateFlow<Set<String>>

  fun selectRole(role: UserRole)

  fun setVolunteerAvailable(available: Boolean)

  fun toggleVolunteerCapability(capability: String)
}

class InMemorySessionStateRepository : SessionStateRepository {
  private val _selectedRole = MutableStateFlow(UserRole.CITIZEN)
  override val selectedRole: StateFlow<UserRole> = _selectedRole.asStateFlow()

  private val _volunteerAvailable = MutableStateFlow(false)
  override val volunteerAvailable: StateFlow<Boolean> = _volunteerAvailable.asStateFlow()

  private val _volunteerCapabilities = MutableStateFlow(setOf("First Aid & Triage"))
  override val volunteerCapabilities: StateFlow<Set<String>> = _volunteerCapabilities.asStateFlow()

  override fun selectRole(role: UserRole) {
    _selectedRole.value = role
  }

  override fun setVolunteerAvailable(available: Boolean) {
    _volunteerAvailable.value = available
  }

  override fun toggleVolunteerCapability(capability: String) {
    _volunteerCapabilities.update { current ->
      if (capability in current) current - capability else current + capability
    }
  }
}
