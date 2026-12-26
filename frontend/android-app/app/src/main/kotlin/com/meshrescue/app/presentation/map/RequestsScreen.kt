package com.meshrescue.app.presentation.map

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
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
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshSectionHeader
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.PlannedFeatureNoticeCard
import com.meshrescue.app.presentation.components.StatusTone

@Composable
fun RequestsRouteScreen(
  showBackButton: Boolean,
  onBackClick: () -> Unit,
  onCreateEmergencyClick: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: RequestsViewModel = viewModel { RequestsViewModel() },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Nearby Requests & Map",
      subtitle = "Local session drafts & offline map area",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    RequestsScreen(
      uiState = uiState,
      onFilterSelected = viewModel::onFilterSelected,
      onCreateEmergencyClick = onCreateEmergencyClick,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RequestsScreen(
  uiState: RequestsUiState,
  onFilterSelected: (RequestsFilter) -> Unit,
  onCreateEmergencyClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors

  MeshResponsiveScrollColumn(modifier = modifier) {
    OfflineMapPlaceholderCard()

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    MeshSectionHeader(
      title = "Requests Feed",
      trailingLabel = "${uiState.totalSessionCount} local",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.sm))

    FlowRow(
      horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
      verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
    ) {
      RequestsFilter.entries.forEach { filter ->
        FilterChip(
          selected = uiState.selectedFilter == filter,
          onClick = { onFilterSelected(filter) },
          label = { Text(filter.label) },
          colors =
            FilterChipDefaults.filterChipColors(
              selectedContainerColor = colors.safeTealContainer,
              selectedLabelColor = colors.safeTeal,
              containerColor = colors.surface,
              labelColor = colors.textSecondary,
            ),
        )
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.md))

    if (uiState.drafts.isEmpty()) {
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.borderSubtle),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
        ) {
          Text(
            text = "No Local Requests Matching Filter",
            style = MaterialTheme.typography.titleSmall,
            color = colors.textPrimary,
          )
          Text(
            text =
              "Peer-discovered requests over BLE/Wi-Fi Direct are not active yet. Any emergency draft you save on this device will appear here for testing.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
          )
          Spacer(modifier = Modifier.height(MeshSpacing.xs))
          OutlinedButton(
            onClick = onCreateEmergencyClick,
            border = BorderStroke(1.dp, colors.emergencyRed),
          ) {
            Text("Create Local Emergency Draft", color = colors.emergencyRed)
          }
        }
      }
    } else {
      Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
        uiState.drafts.forEach { draft ->
          SessionDraftCard(draft = draft)
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    PlannedFeatureNoticeCard(
      title = "Peer-to-Peer Nearby Discovery",
      milestoneLabel = "Milestone 4",
      description =
        "Multi-hop emergency alerts received from nearby devices will populate this feed automatically with hop count and expiration status.",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
}

@Composable
private fun OfflineMapPlaceholderCard() {
  val colors = MeshTheme.colors
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.lg),
    colors = CardDefaults.cardColors(containerColor = colors.surfaceElevated),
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
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
        ) {
          Box(
            modifier =
              Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(MeshRadius.sm))
                .background(colors.safeTealContainer),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              painter = painterResource(R.drawable.ic_location_pin),
              contentDescription = null,
              tint = colors.safeTeal,
              modifier = Modifier.size(20.dp),
            )
          }
          Text(
            text = "Offline Tactical Map",
            style = MaterialTheme.typography.titleMedium,
            color = colors.textPrimary,
          )
        }
        MeshStatusPill(text = "Planned • Milestone 5", tone = StatusTone.MUTED)
      }

      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(132.dp)
            .clip(RoundedCornerShape(MeshRadius.md))
            .background(colors.background),
        contentAlignment = Alignment.Center,
      ) {
        Column(
          modifier = Modifier.padding(MeshSpacing.lg),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        ) {
          Icon(
            painter = painterResource(R.drawable.ic_nav_requests),
            contentDescription = null,
            tint = colors.textMuted,
            modifier = Modifier.size(28.dp),
          )
          Text(
            text = "Offline map tiles & GPS pins not integrated yet",
            style = MaterialTheme.typography.titleSmall,
            color = colors.textSecondary,
          )
          Text(
            text = "Will display cached vector maps, shelters, and peer SOS coordinates.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
          )
        }
      }
    }
  }
}

@Composable
private fun SessionDraftCard(draft: EmergencyDraft) {
  val colors = MeshTheme.colors
  val tone =
    when (draft.severity) {
      EmergencySeverity.CRITICAL -> StatusTone.EMERGENCY
      EmergencySeverity.HIGH -> StatusTone.WARNING
      EmergencySeverity.MODERATE -> StatusTone.SAFE
    }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(MeshRadius.md),
    colors = CardDefaults.cardColors(containerColor = colors.surface),
    border = BorderStroke(1.dp, colors.borderSubtle),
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
          text = draft.category.label,
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
        )
        MeshStatusPill(text = draft.severity.label, tone = tone)
      }
      Text(
        text = "${draft.locationNote} • ${draft.affectedPeople} affected",
        style = MaterialTheme.typography.bodyMedium,
        color = colors.textPrimary,
      )
      Text(
        text = draft.details,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )
      Text(
        text = "Local Session Draft • Created at ${draft.createdTimeLabel} • Not synced",
        style = MaterialTheme.typography.labelSmall,
        color = colors.textMuted,
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
private fun RequestsScreenPreview() {
  MeshRescueTheme {
    RequestsScreen(
      uiState = RequestsUiState(),
      onFilterSelected = {},
      onCreateEmergencyClick = {},
    )
  }
}
