package com.meshrescue.app.presentation.volunteer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meshrescue.app.communication.messaging.VolunteerMissionCoordinator
import com.meshrescue.app.communication.sync.BackendAssignmentSyncCoordinator
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.core.designsystem.MeshSize
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.core.util.formatLocalTime
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.BackendAssignedEmergency
import com.meshrescue.app.domain.model.BackendAssignmentStatus
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.VolunteerMission
import com.meshrescue.app.domain.model.VolunteerMissionStatus
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshSectionHeader
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.StatusTone
import com.meshrescue.app.presentation.components.toMeshDeliveryDisplay

@Composable
fun VolunteerRouteScreen(
  sessionRepository: SessionStateRepository,
  missionCoordinator: VolunteerMissionCoordinator? = null,
  backendAssignmentCoordinator: BackendAssignmentSyncCoordinator? = null,
  showBackButton: Boolean,
  onBackClick: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: VolunteerViewModel =
    viewModel {
      VolunteerViewModel(
        sessionRepository = sessionRepository,
        missionCoordinator = missionCoordinator,
        backendAssignmentCoordinator = backendAssignmentCoordinator,
      )
    },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Volunteer Coordination",
      subtitle = "Offline readiness & responder missions",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    VolunteerScreen(
      uiState = uiState,
      onAvailabilityChanged = viewModel::onAvailabilityChanged,
      onCapabilityToggled = viewModel::onCapabilityToggled,
      onAcceptMission = viewModel::acceptMission,
      onStartMission = viewModel::startMission,
      onResolveMission = viewModel::resolveMission,
      onRefreshBackendAssignments = viewModel::refreshBackendAssignments,
      onAcceptBackendAssignment = viewModel::acceptBackendAssignment,
      onRejectBackendAssignment = viewModel::rejectBackendAssignment,
      onMarkBackendEnRoute = viewModel::markBackendEnRoute,
      onMarkBackendArrived = viewModel::markBackendArrived,
      onResolveBackendAssignment = viewModel::resolveBackendAssignment,
      onDismissMessages = viewModel::dismissActionMessages,
    )
  }
}

@Composable
internal fun VolunteerScreen(
  uiState: VolunteerUiState,
  onAvailabilityChanged: (Boolean) -> Unit,
  onCapabilityToggled: (String) -> Unit,
  onAcceptMission: (String) -> Unit = {},
  onStartMission: (String) -> Unit = {},
  onResolveMission: (String) -> Unit = {},
  onRefreshBackendAssignments: () -> Unit = {},
  onAcceptBackendAssignment: (String) -> Unit = {},
  onRejectBackendAssignment: (String) -> Unit = {},
  onMarkBackendEnRoute: (String) -> Unit = {},
  onMarkBackendArrived: (String) -> Unit = {},
  onResolveBackendAssignment: (String) -> Unit = {},
  onDismissMessages: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  MeshResponsiveScrollColumn(modifier = modifier) {
    ResponderAuthorityBanner(authorityStatus = uiState.authorityStatus)

    Spacer(modifier = Modifier.height(MeshSpacing.md))

    if (uiState.actionError != null) {
      ActionBannerCard(
        title = "Action Error",
        message = uiState.actionError,
        tone = StatusTone.EMERGENCY,
        onDismiss = onDismissMessages,
      )
      Spacer(modifier = Modifier.height(MeshSpacing.md))
    }

    if (uiState.actionFeedback != null) {
      ActionBannerCard(
        title =
          if (uiState.authorityStatus.isVerified) {
            "Mission Action Recorded & Queued"
          } else {
            "Mission Recorded Locally"
          },
        message = uiState.actionFeedback,
        tone = if (uiState.authorityStatus.isVerified) StatusTone.SAFE else StatusTone.WARNING,
        onDismiss = onDismissMessages,
      )
      Spacer(modifier = Modifier.height(MeshSpacing.md))
    }

    VolunteerReadinessCard(
      uiState = uiState,
      onAvailabilityChanged = onAvailabilityChanged,
      onCapabilityToggled = onCapabilityToggled,
    )

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      MeshSectionHeader(
        title = "Gateway Assigned Emergencies",
        trailingLabel = "${uiState.backendAssignments.size} assigned",
        modifier = Modifier.weight(1f),
      )
      TextButton(onClick = onRefreshBackendAssignments) {
        Text("Refresh", color = MeshTheme.colors.volunteerBlue)
      }
    }
    Spacer(modifier = Modifier.height(MeshSpacing.sm))

    if (uiState.backendAssignments.isEmpty()) {
      EmptySectionCard(
        title = "No Gateway Assignments Cached",
        description =
          "Emergencies dispatched to your account by an administrator appear here and remain available offline for response updates.",
      )
    } else {
      Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
        uiState.backendAssignments.forEach { assignment ->
          BackendAssignedEmergencyCard(
            assignment = assignment,
            onAccept = { onAcceptBackendAssignment(assignment.assignmentId) },
            onReject = { onRejectBackendAssignment(assignment.assignmentId) },
            onMarkEnRoute = { onMarkBackendEnRoute(assignment.assignmentId) },
            onMarkArrived = { onMarkBackendArrived(assignment.assignmentId) },
            onResolve = { onResolveBackendAssignment(assignment.assignmentId) },
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    MeshSectionHeader(
      title = "Incoming Emergencies",
      trailingLabel = "${uiState.incomingRequests.size} available",
    )
    Spacer(modifier = Modifier.height(MeshSpacing.sm))

    when {
      uiState.isLoading -> LoadingRequestsCard()
      uiState.incomingRequests.isEmpty() ->
        EmptySectionCard(
          title = "No Available Incoming Requests",
          description =
            "Verified or peer-relayed emergency alerts received over BLE or Wi-Fi Direct will appear here for responder claim.",
        )
      else ->
        Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
          uiState.incomingRequests.forEach { request ->
            IncomingEmergencyCard(
              request = request,
              isActionInFlight = uiState.actionInFlightRequestId != null,
              isThisCardUpdating = uiState.actionInFlightRequestId == request.id,
              onAcceptMission = { onAcceptMission(request.id) },
            )
          }
        }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    MeshSectionHeader(
      title = "Active Missions",
      trailingLabel = "${uiState.activeMissions.size} active",
    )
    Spacer(modifier = Modifier.height(MeshSpacing.sm))

    if (uiState.activeMissions.isEmpty()) {
      EmptySectionCard(
        title = "No Active Responder Missions",
        description =
          "Accepted emergency requests will appear here so you can coordinate response and resolution.",
      )
    } else {
      Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
        uiState.activeMissions.forEach { mission ->
          ActiveMissionCard(
            mission = mission,
            isActionInFlight = uiState.actionInFlightRequestId != null,
            isThisCardUpdating = uiState.actionInFlightRequestId == mission.emergency.id,
            onStartMission = { onStartMission(mission.emergency.id) },
            onResolveMission = { onResolveMission(mission.emergency.id) },
          )
        }
      }
    }

    if (uiState.completedMissions.isNotEmpty()) {
      Spacer(modifier = Modifier.height(MeshSpacing.xl))

      MeshSectionHeader(
        title = "Completed Missions",
        trailingLabel = "${uiState.completedMissions.size} resolved",
      )
      Spacer(modifier = Modifier.height(MeshSpacing.sm))

      Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
        uiState.completedMissions.forEach { mission ->
          CompletedMissionCard(mission = mission)
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
}

@Composable
private fun ResponderAuthorityBanner(authorityStatus: ResponderAuthorityStatusUi) {
  val colors = MeshTheme.colors
  val (containerColor, borderColor, tone) =
    if (authorityStatus.isVerified) {
      Triple(colors.safeTealContainer, colors.safeTeal, StatusTone.SAFE)
    } else {
      Triple(colors.warningAmberContainer, colors.warningAmber, StatusTone.WARNING)
    }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = containerColor),
    border = BorderStroke(1.dp, borderColor.copy(alpha = 0.7f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = authorityStatus.label,
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
          modifier = Modifier.weight(1f),
        )
        MeshStatusPill(
          text = if (authorityStatus.isVerified) "Agency Verified" else "Not Verified",
          tone = tone,
        )
      }
      Text(
        text = authorityStatus.explanation,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textPrimary,
      )
    }
  }
}

@Composable
private fun ActionBannerCard(
  title: String,
  message: String,
  tone: StatusTone,
  onDismiss: () -> Unit,
) {
  val colors = MeshTheme.colors
  val (containerColor, borderColor, pillLabel) =
    when (tone) {
      StatusTone.EMERGENCY -> Triple(colors.emergencyRedContainer, colors.emergencyRed, "Error")
      StatusTone.SAFE -> Triple(colors.safeTealContainer, colors.safeTeal, "Queued")
      else -> Triple(colors.warningAmberContainer, colors.warningAmber, "Local Only")
    }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = containerColor),
    border = BorderStroke(1.dp, borderColor),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
          modifier = Modifier.weight(1f),
        )
        MeshStatusPill(text = pillLabel, tone = tone)
      }
      Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textPrimary,
      )
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onDismiss) {
          Text("Dismiss", color = colors.textPrimary)
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VolunteerReadinessCard(
  uiState: VolunteerUiState,
  onAvailabilityChanged: (Boolean) -> Unit,
  onCapabilityToggled: (String) -> Unit,
) {
  val colors = MeshTheme.colors
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.borderSubtle),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.md),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Volunteer Readiness",
            style = MaterialTheme.typography.titleMedium,
            color = colors.textPrimary,
          )
          Text(
            text = "Persisted offline in Room SQLite on this device.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
          )
        }
        Switch(
          checked = uiState.isAvailable,
          onCheckedChange = onAvailabilityChanged,
          colors =
            SwitchDefaults.colors(
              checkedThumbColor = colors.background,
              checkedTrackColor = colors.safeTeal,
              uncheckedThumbColor = colors.textSecondary,
              uncheckedTrackColor = colors.surfaceElevated,
            ),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        MeshStatusPill(
          text = if (uiState.isAvailable) "Ready Offline (Room)" else "Standby",
          tone = if (uiState.isAvailable) StatusTone.SAFE else StatusTone.MUTED,
        )
        Text(
          text =
            if (uiState.lastUpdatedAtEpochMs > 0L) {
              "Updated ${formatLocalTime(uiState.lastUpdatedAtEpochMs)}"
            } else {
              "Default profile"
            },
          style = MaterialTheme.typography.labelSmall,
          color = colors.textMuted,
        )
      }

      HorizontalDivider(color = colors.borderSubtle)

      Text(
        text = "Field Capabilities",
        style = MaterialTheme.typography.titleSmall,
        color = colors.textPrimary,
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
      ) {
        uiState.allCapabilities.forEach { capability ->
          val selected = capability in uiState.selectedCapabilities
          FilterChip(
            selected = selected,
            onClick = { onCapabilityToggled(capability) },
            label = { Text(capability) },
            colors =
              FilterChipDefaults.filterChipColors(
                selectedContainerColor = colors.volunteerBlueContainer,
                selectedLabelColor = colors.volunteerBlue,
                containerColor = colors.surfaceElevated,
                labelColor = colors.textSecondary,
              ),
          )
        }
      }
    }
  }
}

@Composable
private fun LoadingRequestsCard() {
  val colors = MeshTheme.colors
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.borderSubtle),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      horizontalArrangement = Arrangement.spacedBy(MeshSpacing.md),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      CircularProgressIndicator(
        modifier = Modifier.size(20.dp),
        color = colors.safeTeal,
        strokeWidth = 2.dp,
      )
      Text(
        text = "Loading persisted requests & volunteer missions...",
        style = MaterialTheme.typography.bodyMedium,
        color = colors.textSecondary,
      )
    }
  }
}

@Composable
private fun EmptySectionCard(
  title: String,
  description: String,
) {
  val colors = MeshTheme.colors
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.borderSubtle),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = colors.textPrimary,
      )
      Text(
        text = description,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IncomingEmergencyCard(
  request: EmergencyRequest,
  isActionInFlight: Boolean,
  isThisCardUpdating: Boolean,
  onAcceptMission: () -> Unit,
) {
  val colors = MeshTheme.colors
  val severityTone = severityToTone(request.severity)
  val trustTone = trustToTone(request.inboundTrustState)
  val deliveryDisplay = request.toMeshDeliveryDisplay()

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border =
      BorderStroke(
        width = 1.dp,
        color =
          if (request.severity == EmergencySeverity.CRITICAL) {
            colors.emergencyRed.copy(alpha = 0.65f)
          } else {
            colors.borderSubtle
          },
      ),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = request.category.label,
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
        )
        MeshStatusPill(text = request.severity.label, tone = severityTone)
      }

      Text(
        text = "${request.locationNote} • ${request.affectedPeople} affected",
        style = MaterialTheme.typography.bodyMedium,
        color = colors.textPrimary,
      )
      Text(
        text = request.details,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )

      Text(
        text =
          if (request.hopCount > 0) {
            "Created ${formatLocalTime(request.createdAtEpochMs)} • Hops: ${request.hopCount}"
          } else {
            "Created ${formatLocalTime(request.createdAtEpochMs)}"
          },
        style = MaterialTheme.typography.labelSmall,
        color = colors.textMuted,
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
      ) {
        MeshStatusPill(text = request.inboundTrustState.label, tone = trustTone)
        MeshStatusPill(text = deliveryDisplay.label, tone = deliveryDisplay.tone)
      }

      Button(
        onClick = onAcceptMission,
        enabled = !isActionInFlight,
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MeshSize.minTouchTarget),
        shape = RoundedCornerShape(MeshRadius.md),
        colors =
          ButtonDefaults.buttonColors(
            containerColor =
              if (request.severity == EmergencySeverity.CRITICAL) {
                colors.emergencyRed
              } else {
                colors.safeTeal
              },
            contentColor = Color.White,
          ),
      ) {
        Text(
          text = if (isThisCardUpdating) "Accepting..." else "Accept Mission",
          style = MaterialTheme.typography.labelLarge,
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveMissionCard(
  mission: VolunteerMission,
  isActionInFlight: Boolean,
  isThisCardUpdating: Boolean,
  onStartMission: () -> Unit,
  onResolveMission: () -> Unit,
) {
  val colors = MeshTheme.colors
  val emergency = mission.emergency
  val missionTone =
    when (mission.missionStatus) {
      VolunteerMissionStatus.ACKNOWLEDGED -> StatusTone.INFO
      VolunteerMissionStatus.IN_PROGRESS -> StatusTone.WARNING
      VolunteerMissionStatus.RESOLVED -> StatusTone.SAFE
    }
  val missionLabel =
    when (mission.missionStatus) {
      VolunteerMissionStatus.ACKNOWLEDGED -> "Accepted Locally"
      VolunteerMissionStatus.IN_PROGRESS -> "In Progress"
      VolunteerMissionStatus.RESOLVED -> "Resolved"
    }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surfaceElevated),
    border = BorderStroke(1.dp, colors.borderStrong),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "${emergency.category.label} (${emergency.severity.label})",
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
          modifier = Modifier.weight(1f),
        )
        MeshStatusPill(text = missionLabel, tone = missionTone)
      }

      Text(
        text = "${emergency.locationNote} • ${emergency.affectedPeople} affected",
        style = MaterialTheme.typography.bodyMedium,
        color = colors.textPrimary,
      )
      Text(
        text = emergency.details,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )

      Text(
        text =
          "Claimed ${formatLocalTime(mission.acceptedAtEpochMs)} • Updated ${formatLocalTime(mission.updatedAtEpochMs)}",
        style = MaterialTheme.typography.labelSmall,
        color = colors.textMuted,
      )

      MissionSecurityPills(mission = mission)

      HorizontalDivider(color = colors.borderSubtle)

      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
      ) {
        if (mission.missionStatus == VolunteerMissionStatus.ACKNOWLEDGED) {
          Button(
            onClick = onStartMission,
            enabled = !isActionInFlight,
            modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
            shape = RoundedCornerShape(MeshRadius.md),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = colors.volunteerBlue,
                contentColor = colors.background,
              ),
          ) {
            Text(if (isThisCardUpdating) "Updating..." else "Start Response")
          }
        }
        OutlinedButton(
          onClick = onResolveMission,
          enabled = !isActionInFlight,
          modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
          border = BorderStroke(1.dp, colors.safeTeal),
        ) {
          Text(
            text = if (isThisCardUpdating) "Updating..." else "Mark Resolved",
            color = colors.safeTeal,
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackendAssignedEmergencyCard(
  assignment: BackendAssignedEmergency,
  onAccept: () -> Unit,
  onReject: () -> Unit,
  onMarkEnRoute: () -> Unit,
  onMarkArrived: () -> Unit,
  onResolve: () -> Unit,
) {
  val colors = MeshTheme.colors
  val statusTone =
    when (assignment.assignmentStatus) {
      BackendAssignmentStatus.ASSIGNED -> StatusTone.WARNING
      BackendAssignmentStatus.ACCEPTED,
      BackendAssignmentStatus.EN_ROUTE,
      BackendAssignmentStatus.ARRIVED,
      -> StatusTone.INFO
      BackendAssignmentStatus.RESOLVED -> StatusTone.SAFE
      BackendAssignmentStatus.REJECTED,
      BackendAssignmentStatus.CANCELLED,
      -> StatusTone.MUTED
    }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border =
      BorderStroke(
        1.dp,
        if (assignment.assignmentStatus.isActive()) colors.volunteerBlue.copy(alpha = 0.7f) else colors.borderSubtle,
      ),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text =
            "${assignment.category} • ${assignment.locationNote.ifBlank { "Location not specified" }}",
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
          modifier = Modifier.weight(1f),
        )
        MeshStatusPill(text = assignment.assignmentStatus.label, tone = statusTone)
      }

      Text(
        text = assignment.details,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
      ) {
        MeshStatusPill(
          text = "Severity: ${assignment.severity}",
          tone =
            if (assignment.severity.equals("CRITICAL", ignoreCase = true)) {
              StatusTone.EMERGENCY
            } else {
              StatusTone.WARNING
            },
        )
        MeshStatusPill(
          text = "${assignment.affectedPeople} affected",
          tone = StatusTone.MUTED,
        )
        if (assignment.pendingSyncCount > 0) {
          MeshStatusPill(
            text = "${assignment.pendingSyncCount} pending sync",
            tone = StatusTone.WARNING,
          )
        }
      }

      if (!assignment.rejectionReason.isNullOrBlank()) {
        Text(
          text = "Reason: ${assignment.rejectionReason}",
          style = MaterialTheme.typography.labelSmall,
          color = colors.textMuted,
        )
      }

      if (assignment.assignmentStatus.isActive()) {
        HorizontalDivider(color = colors.borderSubtle)
        FlowRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        ) {
          when (assignment.assignmentStatus) {
            BackendAssignmentStatus.ASSIGNED -> {
              Button(
                onClick = onAccept,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                shape = RoundedCornerShape(MeshRadius.md),
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = colors.volunteerBlue,
                    contentColor = colors.background,
                  ),
              ) {
                Text("Accept")
              }
              OutlinedButton(
                onClick = onReject,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                border = BorderStroke(1.dp, colors.emergencyRed),
              ) {
                Text("Reject", color = colors.emergencyRed)
              }
            }
            BackendAssignmentStatus.ACCEPTED -> {
              Button(
                onClick = onMarkEnRoute,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                shape = RoundedCornerShape(MeshRadius.md),
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = colors.volunteerBlue,
                    contentColor = colors.background,
                  ),
              ) {
                Text("En Route")
              }
              OutlinedButton(
                onClick = onMarkArrived,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                border = BorderStroke(1.dp, colors.safeTeal),
              ) {
                Text("Arrived", color = colors.safeTeal)
              }
              OutlinedButton(
                onClick = onResolve,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                border = BorderStroke(1.dp, colors.safeTeal),
              ) {
                Text("Resolve", color = colors.safeTeal)
              }
            }
            BackendAssignmentStatus.EN_ROUTE -> {
              Button(
                onClick = onMarkArrived,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                shape = RoundedCornerShape(MeshRadius.md),
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = colors.volunteerBlue,
                    contentColor = colors.background,
                  ),
              ) {
                Text("Arrived")
              }
              OutlinedButton(
                onClick = onResolve,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                border = BorderStroke(1.dp, colors.safeTeal),
              ) {
                Text("Resolve", color = colors.safeTeal)
              }
            }
            BackendAssignmentStatus.ARRIVED -> {
              Button(
                onClick = onResolve,
                modifier = Modifier.defaultMinSize(minHeight = MeshSize.minTouchTarget),
                shape = RoundedCornerShape(MeshRadius.md),
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = colors.safeTeal,
                    contentColor = colors.background,
                  ),
              ) {
                Text("Resolve")
              }
            }
            BackendAssignmentStatus.REJECTED,
            BackendAssignmentStatus.RESOLVED,
            BackendAssignmentStatus.CANCELLED,
            -> Unit
          }
        }
      }
    }
  }
}

@Composable
private fun CompletedMissionCard(mission: VolunteerMission) {
  val colors = MeshTheme.colors
  val emergency = mission.emergency
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.safeTeal.copy(alpha = 0.5f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "${emergency.category.label} • ${emergency.locationNote}",
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
          modifier = Modifier.weight(1f),
        )
        MeshStatusPill(text = "Resolved", tone = StatusTone.SAFE)
      }
      Text(
        text = emergency.details,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )
      Text(
        text =
          "Claimed ${formatLocalTime(mission.acceptedAtEpochMs)} • Resolved ${formatLocalTime(mission.updatedAtEpochMs)}",
        style = MaterialTheme.typography.labelSmall,
        color = colors.textMuted,
      )
      MissionSecurityPills(mission = mission)
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MissionSecurityPills(mission: VolunteerMission) {
  val (authorityLabel, authorityTone) =
    if (mission.isVerifiedAuthority) {
      "Authority Verified" to StatusTone.SAFE
    } else {
      "Unverified Responder Action" to StatusTone.WARNING
    }

  val (ackLabel, ackTone) =
    when (mission.ackStatus) {
      is ResponderAckStatus.Queued ->
        "Citizen ACK Queued (Not Delivered)" to StatusTone.INFO
      is ResponderAckStatus.SkippedUnverified ->
        "ACK Unavailable (Unverified)" to StatusTone.WARNING
      is ResponderAckStatus.SkippedMissingOrigin ->
        "ACK Unavailable (No Origin ID)" to StatusTone.MUTED
    }

  val (statusLabel, statusTone) =
    if (mission.statusUpdateMessageId != null) {
      "Status Update Queued (Not Delivered)" to StatusTone.INFO
    } else {
      "Local Status Only" to StatusTone.MUTED
    }

  FlowRow(
    horizontalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
  ) {
    MeshStatusPill(text = authorityLabel, tone = authorityTone)
    MeshStatusPill(text = ackLabel, tone = ackTone)
    MeshStatusPill(text = statusLabel, tone = statusTone)
  }
}

private fun severityToTone(severity: EmergencySeverity): StatusTone =
  when (severity) {
    EmergencySeverity.CRITICAL -> StatusTone.EMERGENCY
    EmergencySeverity.HIGH -> StatusTone.WARNING
    EmergencySeverity.MODERATE -> StatusTone.SAFE
  }

private fun trustToTone(trust: InboundTrustState): StatusTone =
  when (trust) {
    InboundTrustState.LOCAL_ORIGIN -> StatusTone.INFO
    InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER -> StatusTone.SAFE
    InboundTrustState.MESH_RECEIVED_UNVERIFIED -> StatusTone.WARNING
  }

@Preview(showBackground = true)
@Composable
private fun VolunteerScreenPreview() {
  MeshRescueTheme {
    VolunteerScreen(
      uiState = VolunteerUiState(selectedCapabilities = setOf("First Aid & Triage")),
      onAvailabilityChanged = {},
      onCapabilityToggled = {},
    )
  }
}
