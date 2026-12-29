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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.meshrescue.app.core.util.formatLocalTime
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshSectionHeader
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.PlannedFeatureNoticeCard
import com.meshrescue.app.presentation.components.StatusTone
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

@Composable
fun RequestsRouteScreen(
  emergencyRepository: EmergencyRepository,
  showBackButton: Boolean,
  onBackClick: () -> Unit,
  onCreateEmergencyClick: () -> Unit,
  modifier: Modifier = Modifier,
  onOpenRequestDetail: (String) -> Unit = {},
  internetConnectedFlow: Flow<Boolean> = flowOf(false),
  viewModel: RequestsViewModel =
    viewModel {
      RequestsViewModel(
        emergencyRepository = emergencyRepository,
        internetConnectedFlow = internetConnectedFlow,
      )
    },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Nearby Requests & Map",
      subtitle = "Saved local requests (Room SQLite)",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    RequestsScreen(
      uiState = uiState,
      onFilterSelected = viewModel::onFilterSelected,
      onCreateEmergencyClick = onCreateEmergencyClick,
      onToggleResolved = viewModel::onToggleResolved,
      onDeleteRequest = viewModel::onDeleteRequest,
      onDismissError = viewModel::dismissError,
      onOpenRequestDetail = onOpenRequestDetail,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RequestsScreen(
  uiState: RequestsUiState,
  onFilterSelected: (RequestsFilter) -> Unit,
  onCreateEmergencyClick: () -> Unit,
  onToggleResolved: (EmergencyRequest) -> Unit,
  onDeleteRequest: (String) -> Unit,
  onDismissError: () -> Unit,
  modifier: Modifier = Modifier,
  onOpenRequestDetail: (String) -> Unit = {},
) {
  val colors = MeshTheme.colors

  MeshResponsiveScrollColumn(modifier = modifier) {
    OfflineMapPlaceholderCard()

    Spacer(modifier = Modifier.height(MeshSpacing.xl))

    if (uiState.errorMessage != null) {
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        colors = CardDefaults.cardColors(containerColor = colors.emergencyRedContainer),
        border = BorderStroke(1.dp, colors.emergencyRed),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(MeshSpacing.md),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = uiState.errorMessage,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f),
          )
          TextButton(onClick = onDismissError) {
            Text("Dismiss", color = colors.textPrimary)
          }
        }
      }
      Spacer(modifier = Modifier.height(MeshSpacing.md))
    }

    MeshSectionHeader(
      title = "Saved Requests Feed",
      trailingLabel = "${uiState.totalSavedCount} saved",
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

    val displayedItems =
      if (uiState.trackedItems.isNotEmpty() || uiState.requests.isEmpty()) {
        uiState.trackedItems
      } else {
        uiState.requests.map { req ->
          val tracking = uiState.trackingByRequestId[req.id]
          TrackedEmergencyItem(
            request = req,
            tracking = tracking,
            presentation = buildCitizenTrackingPresentation(req, tracking),
          )
        }
      }

    if (displayedItems.isEmpty()) {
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
            text = "No Saved Requests Matching Filter",
            style = MaterialTheme.typography.titleSmall,
            color = colors.textPrimary,
          )
          Text(
            text =
              "Emergency requests saved locally and verified alerts received over BLE or Wi-Fi Direct persist offline in Room SQLite and appear here.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
          )
          Spacer(modifier = Modifier.height(MeshSpacing.xs))
          OutlinedButton(
            onClick = onCreateEmergencyClick,
            border = BorderStroke(1.dp, colors.emergencyRed),
          ) {
            Text("Create Emergency Request", color = colors.emergencyRed)
          }
        }
      }
    } else {
      Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.md)) {
        displayedItems.forEach { item ->
          SavedRequestCard(
            item = item,
            onOpenDetails = { onOpenRequestDetail(item.request.id) },
            onToggleResolved = { onToggleResolved(item.request) },
            onDelete = { onDeleteRequest(item.request.id) },
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    PlannedFeatureNoticeCard(
      title = "Offline Mesh Synchronization",
      milestoneLabel = "BLE & Wi-Fi Direct",
      description =
        "Queued emergencies synchronize with nearby peers over BLE and Wi-Fi Direct when permissions and radios allow. Verified peer alerts appear here with hop count and expiration status.",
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedRequestCard(
  item: TrackedEmergencyItem,
  onOpenDetails: () -> Unit,
  onToggleResolved: () -> Unit,
  onDelete: () -> Unit,
) {
  val request = item.request
  val presentation = item.presentation
  val colors = MeshTheme.colors
  val severityTone =
    when (request.severity) {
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
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        ) {
          MeshStatusPill(text = presentation.statusBadgeText, tone = presentation.statusBadgeTone)
          if (presentation.verifiedTracking != null) {
            MeshStatusPill(text = "Verified Responder", tone = StatusTone.SAFE)
          }
        }
        Text(
          text =
            if (request.hopCount > 0) {
              "Hops: ${request.hopCount} • ${formatLocalTime(request.createdAtEpochMs)}"
            } else {
              formatLocalTime(request.createdAtEpochMs)
            },
          style = MaterialTheme.typography.labelSmall,
          color = colors.textMuted,
        )
      }

      if (presentation.isLocalCitizenRequest) {
        CitizenDeliveryTimelineSection(
          presentation = presentation,
          compact = true,
        )
      } else {
        Text(
          text = presentation.explanation,
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )
      }

      HorizontalDivider(color = colors.borderSubtle)

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        TextButton(onClick = onOpenDetails) {
          Text("View Tracking", color = colors.volunteerBlue)
        }
        Row {
          TextButton(onClick = onToggleResolved) {
            Text(
              text =
                if (request.status == EmergencyStatus.RESOLVED) "Reopen" else "Mark Resolved",
              color = colors.safeTeal,
            )
          }
          TextButton(onClick = onDelete) {
            Text("Delete", color = colors.emergencyRed)
          }
        }
      }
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
      onToggleResolved = {},
      onDeleteRequest = {},
      onDismissError = {},
    )
  }
}
