package com.meshrescue.app.presentation.volunteer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meshrescue.app.communication.messaging.ResponderAuthorityEvaluation
import com.meshrescue.app.communication.messaging.VolunteerMissionCoordinator
import com.meshrescue.app.communication.sync.BackendAssignmentSyncCoordinator
import com.meshrescue.app.communication.sync.VolunteerAssignmentActionResult
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.BackendAssignedEmergency
import com.meshrescue.app.domain.model.BackendAssignmentStatus
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.MissionActionResult
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.VolunteerMission
import com.meshrescue.app.domain.model.VolunteerMissionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ResponderAuthorityStatusUi(
  val isVerified: Boolean = false,
  val label: String = "Unverified Responder",
  val explanation: String =
    "No agency-signed responder certificate provisioned. Role preview is local only — missions record locally without verified citizen ACKs.",
)

data class VolunteerUiState(
  val isLoading: Boolean = false,
  val isAvailable: Boolean = false,
  val selectedCapabilities: Set<String> = emptySet(),
  val lastUpdatedAtEpochMs: Long = 0L,
  val incomingRequests: List<EmergencyRequest> = emptyList(),
  val activeMissions: List<VolunteerMission> = emptyList(),
  val completedMissions: List<VolunteerMission> = emptyList(),
  val backendAssignments: List<BackendAssignedEmergency> = emptyList(),
  val actionInFlightRequestId: String? = null,
  val actionError: String? = null,
  val actionFeedback: String? = null,
  val authorityStatus: ResponderAuthorityStatusUi = ResponderAuthorityStatusUi(),
  val allCapabilities: List<String> =
    listOf(
      "First Aid & Triage",
      "Search & Rescue",
      "Supply Logistics",
      "Mesh Relay Node",
    ),
)

class VolunteerViewModel(
  private val sessionRepository: SessionStateRepository,
  private val missionCoordinator: VolunteerMissionCoordinator? = null,
  private val authorityEvaluator: (suspend () -> ResponderAuthorityEvaluation)? =
    missionCoordinator?.let { coord -> { coord.evaluateResponderAuthority() } },
  private val backendAssignmentCoordinator: BackendAssignmentSyncCoordinator? = null,
) : ViewModel() {
  private val capabilityCatalog =
    listOf(
      "First Aid & Triage",
      "Search & Rescue",
      "Supply Logistics",
      "Mesh Relay Node",
    )

  private val actionLock = Any()
  private val _actionInFlightRequestId = MutableStateFlow<String?>(null)
  val actionInFlightRequestId: StateFlow<String?> = _actionInFlightRequestId.asStateFlow()

  private val _actionError = MutableStateFlow<String?>(null)
  val actionError: StateFlow<String?> = _actionError.asStateFlow()

  private val _actionFeedback = MutableStateFlow<String?>(null)
  val actionFeedback: StateFlow<String?> = _actionFeedback.asStateFlow()

  private val _responderAuthorityStatus = MutableStateFlow(ResponderAuthorityStatusUi())
  val responderAuthorityStatus: StateFlow<ResponderAuthorityStatusUi> =
    _responderAuthorityStatus.asStateFlow()

  private val coordinatorLoadError = MutableStateFlow<String?>(null)

  val incomingRequests: StateFlow<List<EmergencyRequest>> =
    (
      missionCoordinator
        ?.observeAvailableIncomingRequests()
        ?.catch { throwable ->
          coordinatorLoadError.value = throwable.message ?: "Unable to load incoming emergencies."
          emit(emptyList())
        }
        ?: flowOf(emptyList())
    ).stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  private val allMissionsFlow =
    (
      missionCoordinator
        ?.observeAllMissions()
        ?.map<List<VolunteerMission>, Pair<List<VolunteerMission>, Boolean>> { list -> list to false }
        ?.catch { throwable ->
          coordinatorLoadError.value = throwable.message ?: "Unable to load volunteer missions."
          emit(emptyList<VolunteerMission>() to false)
        }
        ?: flowOf(emptyList<VolunteerMission>() to false)
    )

  val activeMissions: StateFlow<List<VolunteerMission>> =
    allMissionsFlow
      .map { (missions, _) ->
        missions.filter { it.missionStatus != VolunteerMissionStatus.RESOLVED }
      }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList(),
      )

  val completedMissions: StateFlow<List<VolunteerMission>> =
    allMissionsFlow
      .map { (missions, _) ->
        missions.filter { it.missionStatus == VolunteerMissionStatus.RESOLVED }
      }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList(),
      )

  val isLoading: StateFlow<Boolean> =
    allMissionsFlow
      .map { (_, loading) -> loading }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = missionCoordinator != null,
      )

  private val readinessFlow =
    combine(
      sessionRepository.volunteerAvailable,
      sessionRepository.volunteerCapabilities,
      sessionRepository.volunteerProfileUpdatedAtEpochMs,
    ) { available, selected, updatedAt ->
      Triple(available, selected, updatedAt)
    }

  private val actionStatusFlow =
    combine(
      _actionInFlightRequestId,
      _actionError,
      _actionFeedback,
      coordinatorLoadError,
      _responderAuthorityStatus,
    ) { inFlight, actionErr, feedback, loadErr, authority ->
      ActionUiBundle(
        inFlightRequestId = inFlight,
        error = actionErr ?: loadErr,
        feedback = feedback,
        authority = authority,
      )
    }

  private val incomingWithLoadingFlow =
    if (missionCoordinator != null) {
      missionCoordinator
        .observeAvailableIncomingRequests()
        .map<List<EmergencyRequest>, Pair<List<EmergencyRequest>, Boolean>> { list -> list to false }
        .catch { throwable ->
          coordinatorLoadError.value = throwable.message ?: "Unable to load incoming emergencies."
          emit(emptyList<EmergencyRequest>() to false)
        }
    } else {
      flowOf(emptyList<EmergencyRequest>() to false)
    }

  private val backendAssignmentsFlow =
    (
      backendAssignmentCoordinator
        ?.observeAssignedMissions()
        ?.catch { emit(emptyList()) }
        ?: flowOf(emptyList())
    )

  val uiState: StateFlow<VolunteerUiState> =
    combine(
      readinessFlow,
      incomingWithLoadingFlow,
      allMissionsFlow,
      backendAssignmentsFlow,
      actionStatusFlow,
    ) { readiness, incomingPair, missionsPair, backendAssigned, actionStatus ->
      val (available, selected, updatedAt) = readiness
      val (incoming, incomingLoading) = incomingPair
      val (allMissions, missionsLoading) = missionsPair
      val active = allMissions.filter { it.missionStatus != VolunteerMissionStatus.RESOLVED }
      val completed = allMissions.filter { it.missionStatus == VolunteerMissionStatus.RESOLVED }
      VolunteerUiState(
        isLoading = incomingLoading || missionsLoading,
        isAvailable = available,
        selectedCapabilities = selected,
        lastUpdatedAtEpochMs = updatedAt,
        incomingRequests = incoming,
        activeMissions = active,
        completedMissions = completed,
        backendAssignments = backendAssigned,
        actionInFlightRequestId = actionStatus.inFlightRequestId,
        actionError = actionStatus.error,
        actionFeedback = actionStatus.feedback,
        authorityStatus = actionStatus.authority,
        allCapabilities = capabilityCatalog,
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = VolunteerUiState(isLoading = missionCoordinator != null),
    )

  init {
    refreshAuthorityStatus()
    refreshBackendAssignments()
  }

  fun refreshAuthorityStatus() {
    val evaluator = authorityEvaluator ?: return
    viewModelScope.launch {
      try {
        when (val evaluation = evaluator()) {
          is ResponderAuthorityEvaluation.Verified ->
            _responderAuthorityStatus.value =
              ResponderAuthorityStatusUi(
                isVerified = true,
                label = "Responder Authority Verified",
                explanation =
                  "Agency-signed ${evaluation.assignedRole.label} certificate with RESPONDER_RECEIPT capability active. Actions queue signed ACKs & status updates for offline mesh relay (delivery depends on peer sync).",
              )
          is ResponderAuthorityEvaluation.Unavailable ->
            _responderAuthorityStatus.value =
              ResponderAuthorityStatusUi(
                isVerified = false,
                label = "Unverified Responder Mode",
                explanation =
                  "${evaluation.reason}. Role preview is local only — missions are saved locally without verified citizen receipt ACKs.",
              )
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        _responderAuthorityStatus.value =
          ResponderAuthorityStatusUi(
            isVerified = false,
            label = "Unverified Responder Mode",
            explanation =
              e.message ?: "Unable to verify responder certificate; actions remain local/unverified.",
          )
      }
    }
  }

  fun onAvailabilityChanged(available: Boolean) {
    sessionRepository.setVolunteerAvailable(available)
    backendAssignmentCoordinator?.let { coord ->
      viewModelScope.launch {
        coord.syncAvailability(available, sessionRepository.volunteerCapabilities.value)
      }
    }
  }

  fun onCapabilityToggled(capability: String) {
    sessionRepository.toggleVolunteerCapability(capability)
    backendAssignmentCoordinator?.let { coord ->
      viewModelScope.launch {
        coord.syncAvailability(
          sessionRepository.volunteerAvailable.value,
          sessionRepository.volunteerCapabilities.value,
        )
      }
    }
  }

  fun refreshBackendAssignments() {
    val coord = backendAssignmentCoordinator ?: return
    viewModelScope.launch {
      try {
        coord.syncPendingResponses()
        coord.refreshAssignedMissions()
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: Exception) {
        // Offline / unauthenticated refresh never disrupts cached local assignments.
      }
    }
  }

  fun acceptBackendAssignment(assignmentId: String) =
    submitBackendAssignmentStatus(assignmentId, BackendAssignmentStatus.ACCEPTED)

  fun rejectBackendAssignment(assignmentId: String, reason: String? = null) =
    submitBackendAssignmentStatus(assignmentId, BackendAssignmentStatus.REJECTED, reason)

  fun markBackendEnRoute(assignmentId: String) =
    submitBackendAssignmentStatus(assignmentId, BackendAssignmentStatus.EN_ROUTE)

  fun markBackendArrived(assignmentId: String) =
    submitBackendAssignmentStatus(assignmentId, BackendAssignmentStatus.ARRIVED)

  fun resolveBackendAssignment(assignmentId: String) =
    submitBackendAssignmentStatus(assignmentId, BackendAssignmentStatus.RESOLVED)

  private fun submitBackendAssignmentStatus(
    assignmentId: String,
    targetStatus: BackendAssignmentStatus,
    note: String? = null,
  ) {
    val coord = backendAssignmentCoordinator ?: return
    _actionError.value = null
    _actionFeedback.value = null
    viewModelScope.launch {
      when (val result = coord.submitResponseAction(assignmentId, targetStatus, note)) {
        is VolunteerAssignmentActionResult.Queued ->
          _actionFeedback.value =
            "Assignment marked ${targetStatus.label}. Saved locally and queued for backend sync."
        is VolunteerAssignmentActionResult.Rejected ->
          _actionError.value = result.reason
      }
    }
  }

  fun acceptMission(requestId: String) {
    executeMissionAction(requestId, actionName = "accepted") { coord ->
      coord.acceptMission(requestId)
    }
  }

  fun startMission(requestId: String) {
    executeMissionAction(requestId, actionName = "marked in progress") { coord ->
      coord.startMission(requestId)
    }
  }

  fun resolveMission(requestId: String) {
    executeMissionAction(requestId, actionName = "resolved") { coord ->
      coord.resolveMission(requestId)
    }
  }

  fun dismissActionMessages() {
    _actionError.value = null
    _actionFeedback.value = null
    coordinatorLoadError.value = null
  }

  private fun executeMissionAction(
    requestId: String,
    actionName: String,
    block: suspend (VolunteerMissionCoordinator) -> MissionActionResult,
  ) {
    val coord = missionCoordinator
    if (coord == null) {
      _actionError.value = "Mission coordinator is unavailable."
      return
    }
    synchronized(actionLock) {
      if (_actionInFlightRequestId.value != null) return
      _actionInFlightRequestId.value = requestId
    }
    _actionError.value = null
    _actionFeedback.value = null

    viewModelScope.launch {
      try {
        when (val result = block(coord)) {
          is MissionActionResult.Success -> {
            _actionFeedback.value = formatSuccessFeedback(actionName, result)
            refreshAuthorityStatus()
          }
          is MissionActionResult.Conflict ->
            _actionError.value = result.reason
          is MissionActionResult.InvalidTransition ->
            _actionError.value = result.reason
          is MissionActionResult.NotFound ->
            _actionError.value = "Emergency request ${result.requestId} is no longer available locally."
          is MissionActionResult.Failure ->
            _actionError.value = result.reason
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (e: Exception) {
        _actionError.value = e.message ?: "Mission action failed."
      } finally {
        synchronized(actionLock) {
          if (_actionInFlightRequestId.value == requestId) {
            _actionInFlightRequestId.value = null
          }
        }
      }
    }
  }

  private fun formatSuccessFeedback(
    actionName: String,
    result: MissionActionResult.Success,
  ): String {
    val mission = result.mission
    if (result.wasAlreadyApplied) {
      return "Mission already $actionName locally (no duplicate queue items created)."
    }
    val ackDetail =
      when (val ack = mission.ackStatus) {
        is ResponderAckStatus.Queued ->
          "Citizen receipt ACK queued for offline relay (not delivered yet)."
        is ResponderAckStatus.SkippedMissingOrigin ->
          "Verified citizen ACK unavailable (${ack.reason})."
        is ResponderAckStatus.SkippedUnverified ->
          "Responder authority not agency verified — no verified citizen ACK emitted."
      }
    val statusDetail =
      if (mission.statusUpdateMessageId != null) {
        " Status update queued for mesh relay (not delivered yet)."
      } else {
        " Status recorded locally only."
      }
    return "Mission $actionName locally. $ackDetail$statusDetail"
  }

  private data class ActionUiBundle(
    val inFlightRequestId: String?,
    val error: String?,
    val feedback: String?,
    val authority: ResponderAuthorityStatusUi,
  )
}
