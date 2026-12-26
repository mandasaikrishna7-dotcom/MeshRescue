package com.meshrescue.app.presentation.volunteer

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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.PlannedFeatureNoticeCard
import com.meshrescue.app.presentation.components.StatusTone

@Composable
fun VolunteerRouteScreen(
  sessionRepository: SessionStateRepository,
  showBackButton: Boolean,
  onBackClick: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: VolunteerViewModel = viewModel { VolunteerViewModel(sessionRepository) },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Volunteer Coordination",
      subtitle = "Responder readiness & capabilities",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    VolunteerScreen(
      uiState = uiState,
      onAvailabilityChanged = viewModel::onAvailabilityChanged,
      onCapabilityToggled = viewModel::onCapabilityToggled,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VolunteerScreen(
  uiState: VolunteerUiState,
  onAvailabilityChanged: (Boolean) -> Unit,
  onCapabilityToggled: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors

  MeshResponsiveScrollColumn(modifier = modifier) {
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
              text = "Responder Availability",
              style = MaterialTheme.typography.titleMedium,
              color = colors.textPrimary,
            )
            Text(
              text = "Local UI session state only — not broadcast yet.",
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

        MeshStatusPill(
          text = if (uiState.isAvailable) "Ready (Local Session)" else "Standby",
          tone = if (uiState.isAvailable) StatusTone.SAFE else StatusTone.MUTED,
        )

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

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    PlannedFeatureNoticeCard(
      title = "Assigned Rescue Tasks & Dispatch Queue",
      milestoneLabel = "Milestones 3 & 5",
      description =
        "Volunteer rescue check-ins, assigned team tasks, and responder dispatch workflows will build on top of the local Room database.",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.md))

    PlannedFeatureNoticeCard(
      title = "AI-Assisted Triage (Human-Approved Only)",
      milestoneLabel = "Milestone 7",
      description =
        "Advisory severity and resource suggestions will be reviewed here by Volunteers or Administrators before any dispatch change is committed.",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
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
