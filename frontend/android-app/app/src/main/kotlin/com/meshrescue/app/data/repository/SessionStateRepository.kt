package com.meshrescue.app.data.repository

import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.UserRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Holds in-memory session state for Milestone 1B navigation and form interactions.
 * Persistent Room storage (Milestone 2) and peer/backend sync (Milestones 4 & 6) are not active yet.
 */
interface SessionStateRepository {
  val selectedRole: StateFlow<UserRole>
  val sessionDrafts: StateFlow<List<EmergencyDraft>>
  val volunteerAvailable: StateFlow<Boolean>
  val volunteerCapabilities: StateFlow<Set<String>>

  fun selectRole(role: UserRole)

  fun addEmergencyDraft(draft: EmergencyDraft)

  fun setVolunteerAvailable(available: Boolean)

  fun toggleVolunteerCapability(capability: String)
}

class InMemorySessionStateRepository : SessionStateRepository {
  private val _selectedRole = MutableStateFlow(UserRole.CITIZEN)
  override val selectedRole: StateFlow<UserRole> = _selectedRole.asStateFlow()

  private val _sessionDrafts = MutableStateFlow<List<EmergencyDraft>>(emptyList())
  override val sessionDrafts: StateFlow<List<EmergencyDraft>> = _sessionDrafts.asStateFlow()

  private val _volunteerAvailable = MutableStateFlow(false)
  override val volunteerAvailable: StateFlow<Boolean> = _volunteerAvailable.asStateFlow()

  private val _volunteerCapabilities = MutableStateFlow(setOf("First Aid & Triage"))
  override val volunteerCapabilities: StateFlow<Set<String>> = _volunteerCapabilities.asStateFlow()

  override fun selectRole(role: UserRole) {
    _selectedRole.value = role
  }

  override fun addEmergencyDraft(draft: EmergencyDraft) {
    _sessionDrafts.update { current -> listOf(draft) + current }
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

object AppSessionContainer {
  val sessionRepository: SessionStateRepository by lazy { InMemorySessionStateRepository() }
}
