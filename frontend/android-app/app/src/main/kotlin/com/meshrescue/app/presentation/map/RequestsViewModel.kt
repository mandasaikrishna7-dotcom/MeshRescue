package com.meshrescue.app.presentation.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.data.repository.AppSessionContainer
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.EmergencySeverity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

enum class RequestsFilter(val label: String) {
  ALL("All"),
  CRITICAL("Critical SOS"),
  MEDICAL("Medical"),
  SUPPLIES("Shelter / Supplies"),
}

data class RequestsUiState(
  val selectedFilter: RequestsFilter = RequestsFilter.ALL,
  val drafts: List<EmergencyDraft> = emptyList(),
  val totalSessionCount: Int = 0,
)

class RequestsViewModel(
  sessionRepository: SessionStateRepository = AppSessionContainer.sessionRepository,
) : ViewModel() {
  private val selectedFilter = MutableStateFlow(RequestsFilter.ALL)

  val uiState: StateFlow<RequestsUiState> =
    combine(
      selectedFilter,
      sessionRepository.sessionDrafts,
    ) { filter, drafts ->
      val filtered =
        when (filter) {
          RequestsFilter.ALL -> drafts
          RequestsFilter.CRITICAL -> drafts.filter { it.severity == EmergencySeverity.CRITICAL }
          RequestsFilter.MEDICAL -> drafts.filter { it.category == EmergencyCategory.MEDICAL }
          RequestsFilter.SUPPLIES -> drafts.filter { it.category == EmergencyCategory.SUPPLIES }
        }
      RequestsUiState(
        selectedFilter = filter,
        drafts = filtered,
        totalSessionCount = drafts.size,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = RequestsUiState(),
    )

  fun onFilterSelected(filter: RequestsFilter) {
    selectedFilter.value = filter
  }
}
