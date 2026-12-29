package com.meshrescue.app.presentation.emergency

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import com.meshrescue.app.communication.messaging.SosSubmissionCoordinator
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.core.designsystem.MeshSize
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.repository.EmergencyRepository
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.PlannedFeatureNoticeCard
import com.meshrescue.app.presentation.components.StatusTone
import com.meshrescue.app.presentation.components.toMeshDeliveryDisplay

@Composable
fun EmergencyRouteScreen(
  emergencyRepository: EmergencyRepository,
  sosSubmissionCoordinator: SosSubmissionCoordinator =
    SosSubmissionCoordinator(emergencyRepository = emergencyRepository),
  isSosPreset: Boolean,
  showBackButton: Boolean,
  onBackClick: () -> Unit,
  onReturnToDashboardClick: () -> Unit = onBackClick,
  onViewRequestsClick: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: EmergencyViewModel =
    viewModel(key = "emergency_$isSosPreset") {
      EmergencyViewModel(
        emergencyRepository = emergencyRepository,
        sosSubmissionCoordinator = sosSubmissionCoordinator,
        initialSosPreset = isSosPreset,
      )
    },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = if (isSosPreset) "Emergency SOS Report" else "Emergency Report",
      subtitle = "Offline Room queue & signed mesh delivery",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    EmergencyScreen(
      uiState = uiState,
      onCategorySelected = viewModel::onCategorySelected,
      onSeveritySelected = viewModel::onSeveritySelected,
      onIncrementAffected = viewModel::onIncrementAffected,
      onDecrementAffected = viewModel::onDecrementAffected,
      onLocationChanged = viewModel::onLocationChanged,
      onDetailsChanged = viewModel::onDetailsChanged,
      onSubmitRequest = viewModel::submitEmergencyRequest,
      onRetrySubmit = viewModel::retryFailedSubmission,
      onReturnToDashboardClick = onReturnToDashboardClick,
      onViewRequestsClick = onViewRequestsClick,
      onDismissBanner = viewModel::dismissSavedBanner,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmergencyScreen(
  uiState: EmergencyFormUiState,
  onCategorySelected: (EmergencyCategory) -> Unit,
  onSeveritySelected: (EmergencySeverity) -> Unit,
  onIncrementAffected: () -> Unit,
  onDecrementAffected: () -> Unit,
  onLocationChanged: (String) -> Unit,
  onDetailsChanged: (String) -> Unit,
  onSubmitRequest: () -> Unit,
  onRetrySubmit: () -> Unit = onSubmitRequest,
  onReturnToDashboardClick: () -> Unit = {},
  onViewRequestsClick: () -> Unit,
  onDismissBanner: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors

  MeshResponsiveScrollColumn(modifier = modifier) {
    val savedRequest = uiState.lastSavedRequest
    if (savedRequest != null) {
      val deliveryDisplay = savedRequest.toMeshDeliveryDisplay()
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        colors = CardDefaults.cardColors(containerColor = colors.safeTealContainer),
        border = BorderStroke(1.dp, colors.safeTeal.copy(alpha = 0.6f)),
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
              text = deliveryDisplay.heading,
              style = MaterialTheme.typography.titleSmall,
              color = colors.textPrimary,
            )
            MeshStatusPill(text = deliveryDisplay.label, tone = deliveryDisplay.tone)
          }
          Text(
            text =
              "${savedRequest.category.label} request at ${savedRequest.locationNote} (${savedRequest.severity.label}). ${deliveryDisplay.citizenExplanation}",
            style = MaterialTheme.typography.bodySmall,
            color = colors.textPrimary,
          )
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
          ) {
            OutlinedButton(
              onClick = onReturnToDashboardClick,
              border = BorderStroke(1.dp, colors.safeTeal),
            ) {
              Text("Return to Dashboard", color = colors.safeTeal)
            }
            OutlinedButton(
              onClick = onViewRequestsClick,
              border = BorderStroke(1.dp, colors.borderStrong),
            ) {
              Text("View Request", color = colors.textPrimary)
            }
            TextButton(onClick = onDismissBanner) {
              Text("Dismiss", color = colors.textSecondary)
            }
          }
        }
      }
      Spacer(modifier = Modifier.height(MeshSpacing.lg))
    }

    if (uiState.saveError != null) {
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MeshRadius.md),
        colors = CardDefaults.cardColors(containerColor = colors.emergencyRedContainer),
        border = BorderStroke(1.dp, colors.emergencyRed),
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
              text = "Submission Failed",
              style = MaterialTheme.typography.titleSmall,
              color = colors.textPrimary,
            )
            MeshStatusPill(text = "Failed", tone = StatusTone.EMERGENCY)
          }
          Text(
            text = uiState.saveError,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textPrimary,
          )
          OutlinedButton(
            onClick = onRetrySubmit,
            enabled = !uiState.isSaving,
            border = BorderStroke(1.dp, colors.emergencyRed),
          ) {
            Text("Retry Submission", color = colors.emergencyRed)
          }
        }
      }
      Spacer(modifier = Modifier.height(MeshSpacing.lg))
    }

    Card(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(MeshRadius.md),
      colors = CardDefaults.cardColors(containerColor = colors.surface),
      border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(MeshSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(MeshSpacing.lg),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm)) {
          Text(
            text = "Emergency Type",
            style = MaterialTheme.typography.titleSmall,
            color = colors.textPrimary,
          )
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
          ) {
            EmergencyCategory.entries.forEach { category ->
              val selected = uiState.category == category
              FilterChip(
                selected = selected,
                onClick = { onCategorySelected(category) },
                label = { Text(category.label) },
                colors =
                  FilterChipDefaults.filterChipColors(
                    selectedContainerColor = colors.safeTealContainer,
                    selectedLabelColor = colors.safeTeal,
                    containerColor = colors.surfaceElevated,
                    labelColor = colors.textSecondary,
                  ),
              )
            }
          }
        }

        Column(verticalArrangement = Arrangement.spacedBy(MeshSpacing.sm)) {
          Text(
            text = "Urgency Level",
            style = MaterialTheme.typography.titleSmall,
            color = colors.textPrimary,
          )
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MeshSpacing.xs),
          ) {
            EmergencySeverity.entries.forEach { severity ->
              val selected = uiState.severity == severity
              val accent =
                when (severity) {
                  EmergencySeverity.CRITICAL -> colors.emergencyRed
                  EmergencySeverity.HIGH -> colors.warningAmber
                  EmergencySeverity.MODERATE -> colors.safeTeal
                }
              val container =
                when (severity) {
                  EmergencySeverity.CRITICAL -> colors.emergencyRedContainer
                  EmergencySeverity.HIGH -> colors.warningAmberContainer
                  EmergencySeverity.MODERATE -> colors.safeTealContainer
                }
              FilterChip(
                selected = selected,
                onClick = { onSeveritySelected(severity) },
                label = { Text(severity.label) },
                colors =
                  FilterChipDefaults.filterChipColors(
                    selectedContainerColor = container,
                    selectedLabelColor = accent,
                    containerColor = colors.surfaceElevated,
                    labelColor = colors.textSecondary,
                  ),
              )
            }
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "People Affected",
              style = MaterialTheme.typography.titleSmall,
              color = colors.textPrimary,
            )
            Text(
              text = "Estimated count at location",
              style = MaterialTheme.typography.bodySmall,
              color = colors.textSecondary,
            )
          }
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
          ) {
            OutlinedButton(
              onClick = onDecrementAffected,
              enabled = uiState.affectedPeople > 1 && !uiState.isSaving,
              modifier = Modifier.defaultMinSize(minWidth = MeshSize.minTouchTarget, minHeight = MeshSize.minTouchTarget),
              border = BorderStroke(1.dp, colors.borderStrong),
            ) {
              Text("-", color = colors.textPrimary)
            }
            Text(
              text = uiState.affectedPeople.toString(),
              style = MaterialTheme.typography.titleMedium,
              color = colors.textPrimary,
              modifier = Modifier.padding(horizontal = MeshSpacing.sm),
            )
            OutlinedButton(
              onClick = onIncrementAffected,
              enabled = !uiState.isSaving,
              modifier = Modifier.defaultMinSize(minWidth = MeshSize.minTouchTarget, minHeight = MeshSize.minTouchTarget),
              border = BorderStroke(1.dp, colors.borderStrong),
            ) {
              Text("+", color = colors.textPrimary)
            }
          }
        }

        val fieldColors =
          OutlinedTextFieldDefaults.colors(
            focusedBorderColor = colors.safeTeal,
            unfocusedBorderColor = colors.borderStrong,
            focusedLabelColor = colors.safeTeal,
            unfocusedLabelColor = colors.textSecondary,
            focusedTextColor = colors.textPrimary,
            unfocusedTextColor = colors.textPrimary,
            cursorColor = colors.safeTeal,
            errorBorderColor = colors.emergencyRed,
            errorLabelColor = colors.emergencyRed,
          )

        OutlinedTextField(
          value = uiState.locationNote,
          onValueChange = onLocationChanged,
          label = { Text("Location / Landmark") },
          placeholder = { Text("e.g., North Bridge Entrance, Floor 2") },
          isError = uiState.locationError != null,
          supportingText = {
            Text(
              text =
                uiState.locationError
                  ?: "Manual entry — automatic GPS coordinates planned in a later milestone.",
            )
          },
          singleLine = true,
          colors = fieldColors,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = uiState.details,
          onValueChange = onDetailsChanged,
          label = { Text("Situation & Immediate Needs") },
          placeholder = { Text("Describe injuries, hazards, access barriers, or supplies needed") },
          isError = uiState.detailsError != null,
          supportingText = uiState.detailsError?.let { errorText -> { Text(errorText) } },
          minLines = 3,
          maxLines = 5,
          colors = fieldColors,
          modifier = Modifier.fillMaxWidth(),
        )

        Button(
          onClick = onSubmitRequest,
          enabled = !uiState.isSaving,
          modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp),
          shape = RoundedCornerShape(MeshRadius.md),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = colors.emergencyRed,
              contentColor = Color.White,
            ),
        ) {
          Text(
            text =
              when {
                uiState.isSaving -> "Saving & Signing Offline..."
                uiState.isSosPreset -> "Send Emergency SOS Offline"
                else -> "Submit Emergency Request"
              },
            style = MaterialTheme.typography.labelLarge,
          )
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    PlannedFeatureNoticeCard(
      title = "Offline Signed Mesh Queue",
      milestoneLabel = "BLE & Wi-Fi Direct",
      description =
        "Your SOS is saved locally in Room, signed with your device key, and queued for peer-to-peer BLE and Wi-Fi Direct forwarding whenever nearby devices are in range.",
    )

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
}

@Preview(showBackground = true)
@Composable
private fun EmergencyScreenPreview() {
  MeshRescueTheme {
    EmergencyScreen(
      uiState = EmergencyFormUiState(),
      onCategorySelected = {},
      onSeveritySelected = {},
      onIncrementAffected = {},
      onDecrementAffected = {},
      onLocationChanged = {},
      onDetailsChanged = {},
      onSubmitRequest = {},
      onViewRequestsClick = {},
      onDismissBanner = {},
    )
  }
}
