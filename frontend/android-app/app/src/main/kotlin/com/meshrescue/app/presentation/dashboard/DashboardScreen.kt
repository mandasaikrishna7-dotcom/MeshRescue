package com.meshrescue.app.presentation.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meshrescue.app.R
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.domain.model.EmergencyDraft
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshSectionHeader
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.QuickActionCard
import com.meshrescue.app.presentation.components.SosHeroButton
import com.meshrescue.app.presentation.components.StatusTone

@Composable
fun DashboardRouteScreen(
  onSosClick: () -> Unit,
  onSendSosClick: () -> Unit,
  onNearbyRequestsClick: () -> Unit,
  onVolunteerClick: () -> Unit,
  onOfflineNetworkClick: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: DashboardViewModel = viewModel { DashboardViewModel() },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  DashboardScreen(
    uiState = uiState,
    onSosClick = onSosClick,
    onSendSosClick = onSendSosClick,
    onNearbyRequestsClick = onNearbyRequestsClick,
    onVolunteerClick = onVolunteerClick,
    onOfflineNetworkClick = onOfflineNetworkClick,
    modifier = modifier,
  )
}

@Composable
internal fun DashboardScreen(
  uiState: DashboardUiState,
  onSosClick: () -> Unit,
  onSendSosClick: () -> Unit,
  onNearbyRequestsClick: () -> Unit,
  onVolunteerClick: () -> Unit,
  onOfflineNetworkClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  MeshResponsiveScrollColumn(modifier = modifier) {
    DashboardHeader(activeRole = uiState.activeRole)

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    EmergencyNetworkStatusCard(
      volunteerAvailable = uiState.volunteerAvailable,
      activeRole = uiState.activeRole,
    )

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    SosHeroButton(onClick = onSosClick)

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    MeshSectionHeader(
      title = "Quick Actions",
      trailingLabel = "All active",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.md))

    QuickActionsGrid(
      onSendSosClick = onSendSosClick,
      onNearbyRequestsClick = onNearbyRequestsClick,
      onVolunteerClick = onVolunteerClick,
      onOfflineNetworkClick = onOfflineNetworkClick,
    )

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    MeshSectionHeader(
      title = "Emergency Activity Summary",
      trailingLabel = "Session only",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.md))

    ActivitySummaryCard(
      sessionDraftCount = uiState.sessionDraftCount,
      criticalDraftCount = uiState.criticalDraftCount,
      latestDraft = uiState.latestDraft,
    )

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
}

@Composable
private fun DashboardHeader(activeRole: UserRole) {
  val colors = MeshTheme.colors
  Row(
    modifier = Modifier.fillMaxWidth().padding(top = MeshSpacing.xs),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(MeshSpacing.md),
      modifier = Modifier.weight(1f),
    ) {
      Box(
        modifier =
          Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(MeshRadius.md))
            .background(colors.emergencyRedContainer),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          painter = painterResource(R.drawable.ic_shield_alert),
          contentDescription = null,
          tint = colors.emergencyRed,
          modifier = Modifier.size(24.dp),
        )
      }
      Column {
        Text(
          text = stringResource(R.string.app_name),
          style = MaterialTheme.typography.headlineSmall,
          color = colors.textPrimary,
        )
        Text(
          text = "Offline-First Emergency Response",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )
      }
    }

    MeshStatusPill(
      text = activeRole.label,
      tone =
        when (activeRole) {
          UserRole.CITIZEN -> StatusTone.SAFE
          UserRole.VOLUNTEER -> StatusTone.INFO
          UserRole.ADMIN -> StatusTone.WARNING
        },
    )
  }
}

@Composable
private fun EmergencyNetworkStatusCard(
  volunteerAvailable: Boolean,
  activeRole: UserRole,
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
        Text(
          text = "System & Network Status",
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
        )
        MeshStatusPill(text = "Device Ready", tone = StatusTone.SAFE)
      }

      HorizontalDivider(color = colors.borderSubtle)

      StatusRow(
        label = "Backend API Sync",
        value = "Offline Mode (Not Configured)",
        tone = StatusTone.WARNING,
      )
      StatusRow(
        label = "Mesh Transport (BLE / Wi-Fi)",
        value = "Planned (Milestone 4)",
        tone = StatusTone.MUTED,
      )
      StatusRow(
        label = "Local Persistence (Room)",
        value = "Session Preview (Milestone 2)",
        tone = StatusTone.MUTED,
      )
      if (activeRole == UserRole.VOLUNTEER) {
        StatusRow(
          label = "Responder Readiness",
          value = if (volunteerAvailable) "Available (Local)" else "Standby",
          tone = if (volunteerAvailable) StatusTone.SAFE else StatusTone.MUTED,
        )
      }
    }
  }
}

@Composable
private fun StatusRow(
  label: String,
  value: String,
  tone: StatusTone,
) {
  val colors = MeshTheme.colors
  val dotColor =
    when (tone) {
      StatusTone.SAFE -> colors.safeTeal
      StatusTone.WARNING -> colors.warningAmber
      StatusTone.EMERGENCY -> colors.emergencyRed
      StatusTone.INFO -> colors.volunteerBlue
      StatusTone.MUTED -> colors.textMuted
    }

  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = colors.textSecondary,
      modifier = Modifier.weight(1f),
    )
    Text(
      text = value,
      style = MaterialTheme.typography.labelMedium,
      color = dotColor,
    )
  }
}

@Composable
private fun QuickActionsGrid(
  onSendSosClick: () -> Unit,
  onNearbyRequestsClick: () -> Unit,
  onVolunteerClick: () -> Unit,
  onOfflineNetworkClick: () -> Unit,
) {
  val colors = MeshTheme.colors
  BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
    val useFourColumns = maxWidth >= 600.dp
    if (useFourColumns) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MeshSpacing.md),
      ) {
        QuickActionCard(
          title = "Send SOS",
          subtitle = "Open emergency form",
          iconRes = R.drawable.ic_nav_emergency,
          accentColor = colors.emergencyRed,
          onClick = onSendSosClick,
          modifier = Modifier.weight(1f),
        )
        QuickActionCard(
          title = "Nearby Requests",
          subtitle = "View drafts & map",
          iconRes = R.drawable.ic_nav_requests,
          accentColor = colors.safeTeal,
          onClick = onNearbyRequestsClick,
          modifier = Modifier.weight(1f),
        )
        QuickActionCard(
          title = "Volunteer",
          subtitle = "Responder tools",
          iconRes = R.drawable.ic_nav_volunteer,
          accentColor = colors.volunteerBlue,
          onClick = onVolunteerClick,
          modifier = Modifier.weight(1f),
        )
        QuickActionCard(
          title = "Offline Network",
          subtitle = "Mesh & sync status",
          iconRes = R.drawable.ic_mesh_signal,
          accentColor = colors.warningAmber,
          onClick = onOfflineNetworkClick,
          modifier = Modifier.weight(1f),
        )
      }
    } else {
      Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.md),
        ) {
          QuickActionCard(
            title = "Send SOS",
            subtitle = "Open emergency form",
            iconRes = R.drawable.ic_nav_emergency,
            accentColor = colors.emergencyRed,
            onClick = onSendSosClick,
            modifier = Modifier.weight(1f),
          )
          QuickActionCard(
            title = "Nearby Requests",
            subtitle = "View drafts & map",
            iconRes = R.drawable.ic_nav_requests,
            accentColor = colors.safeTeal,
            onClick = onNearbyRequestsClick,
            modifier = Modifier.weight(1f),
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.md),
        ) {
          QuickActionCard(
            title = "Volunteer",
            subtitle = "Responder tools",
            iconRes = R.drawable.ic_nav_volunteer,
            accentColor = colors.volunteerBlue,
            onClick = onVolunteerClick,
            modifier = Modifier.weight(1f),
          )
          QuickActionCard(
            title = "Offline Network",
            subtitle = "Mesh & sync status",
            iconRes = R.drawable.ic_mesh_signal,
            accentColor = colors.warningAmber,
            onClick = onOfflineNetworkClick,
            modifier = Modifier.weight(1f),
          )
        }
      }
    }
  }
}

@Composable
private fun ActivitySummaryCard(
  sessionDraftCount: Int,
  criticalDraftCount: Int,
  latestDraft: EmergencyDraft?,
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
        horizontalArrangement = Arrangement.spacedBy(MeshSpacing.md),
      ) {
        SummaryMetricTile(
          label = "Session Drafts",
          value = sessionDraftCount.toString(),
          accentColor = colors.safeTeal,
          modifier = Modifier.weight(1f),
        )
        SummaryMetricTile(
          label = "Critical SOS",
          value = criticalDraftCount.toString(),
          accentColor = colors.emergencyRed,
          modifier = Modifier.weight(1f),
        )
        SummaryMetricTile(
          label = "Mesh Peers",
          value = "--",
          accentColor = colors.textMuted,
          modifier = Modifier.weight(1f),
        )
      }

      HorizontalDivider(color = colors.borderSubtle)

      if (latestDraft == null) {
        Text(
          text =
            "No emergency drafts recorded in this session yet. Persistent local alerts (Room) and live peer-to-peer relays will appear here once storage and mesh transport milestones are implemented.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )
      } else {
        Text(
          text = "Latest Local Draft: ${latestDraft.category.label} (${latestDraft.severity.label})",
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
        )
        Text(
          text =
            "${latestDraft.locationNote} • ${latestDraft.affectedPeople} affected • Saved at ${latestDraft.createdTimeLabel} (session memory only)",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )
      }
    }
  }
}

@Composable
private fun SummaryMetricTile(
  label: String,
  value: String,
  accentColor: androidx.compose.ui.graphics.Color,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors
  Column(
    modifier =
      modifier
        .clip(RoundedCornerShape(MeshRadius.sm))
        .background(colors.surfaceElevated)
        .padding(MeshSpacing.md),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(
      text = value,
      style = MaterialTheme.typography.headlineSmall,
      color = accentColor,
    )
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = colors.textSecondary,
    )
  }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun DashboardScreenPreview() {
  MeshRescueTheme {
    DashboardScreen(
      uiState = DashboardUiState(),
      onSosClick = {},
      onSendSosClick = {},
      onNearbyRequestsClick = {},
      onVolunteerClick = {},
      onOfflineNetworkClick = {},
    )
  }
}
