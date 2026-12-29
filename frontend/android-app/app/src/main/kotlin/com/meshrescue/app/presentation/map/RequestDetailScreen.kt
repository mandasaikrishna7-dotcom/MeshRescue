package com.meshrescue.app.presentation.map

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.core.util.formatLocalTime
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.StatusTone
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

@Composable
fun RequestDetailRouteScreen(
  requestId: String,
  emergencyRepository: EmergencyRepository,
  onBackClick: () -> Unit,
  modifier: Modifier = Modifier,
  internetConnectedFlow: Flow<Boolean> = flowOf(false),
  viewModel: RequestDetailViewModel =
    viewModel(key = "request-detail-$requestId") {
      RequestDetailViewModel(
        requestId = requestId,
        emergencyRepository = emergencyRepository,
        internetConnectedFlow = internetConnectedFlow,
      )
    },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()

  LaunchedEffect(uiState.isDeleted) {
    if (uiState.isDeleted) {
      onBackClick()
    }
  }

  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Emergency Tracking",
      subtitle = "Persistent delivery & responder verification",
      showBackButton = true,
      onBackClick = onBackClick,
    )
    RequestDetailScreen(
      uiState = uiState,
      onBackClick = onBackClick,
      onToggleResolved = viewModel::onToggleResolved,
      onDeleteRequest = viewModel::onDeleteRequest,
      onDismissError = viewModel::dismissError,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RequestDetailScreen(
  uiState: RequestDetailUiState,
  onBackClick: () -> Unit,
  onToggleResolved: () -> Unit,
  onDeleteRequest: () -> Unit,
  onDismissError: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors

  MeshResponsiveScrollColumn(modifier = modifier) {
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

    val item = uiState.item
    if (item == null) {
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
            text = if (uiState.isLoading) "Loading Emergency Tracking" else "Emergency Request Not Found",
            style = MaterialTheme.typography.titleSmall,
            color = colors.textPrimary,
          )
          Text(
            text =
              if (uiState.isLoading) {
                "Reading persisted Room status and verified responder records."
              } else {
                "This emergency request is no longer in local Room storage."
              },
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
          )
          OutlinedButton(onClick = onBackClick) {
            Text("Back to Requests", color = colors.textPrimary)
          }
        }
      }
      return@MeshResponsiveScrollColumn
    }

    val request = item.request
    val presentation = item.presentation
    val severityTone =
      when (request.severity) {
        EmergencySeverity.CRITICAL -> StatusTone.EMERGENCY
        EmergencySeverity.HIGH -> StatusTone.WARNING
        EmergencySeverity.MODERATE -> StatusTone.SAFE
      }

    Card(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(MeshRadius.lg),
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
            style = MaterialTheme.typography.titleMedium,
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
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
          verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
        ) {
          MeshStatusPill(
            text = presentation.statusBadgeText,
            tone = presentation.statusBadgeTone,
          )
          MeshStatusPill(
            text =
              if (presentation.isLocalCitizenRequest) "Created Locally" else "Received via Mesh",
            tone = StatusTone.MUTED,
          )
        }
        Text(
          text = "Created: ${formatLocalTime(request.createdAtEpochMs)} • Hops: ${request.hopCount}",
          style = MaterialTheme.typography.labelSmall,
          color = colors.textMuted,
        )

        if (presentation.isLocalCitizenRequest) {
          Spacer(modifier = Modifier.height(MeshSpacing.xs))
          CitizenDeliveryTimelineSection(
            presentation = presentation,
            compact = false,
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
          horizontalArrangement = Arrangement.End,
        ) {
          TextButton(onClick = onToggleResolved) {
            Text(
              text =
                if (request.status == EmergencyStatus.RESOLVED) "Reopen" else "Mark Resolved",
              color = colors.safeTeal,
            )
          }
          TextButton(onClick = onDeleteRequest) {
            Text("Delete", color = colors.emergencyRed)
          }
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
}
