package com.meshrescue.app.presentation.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meshrescue.app.core.designsystem.MeshRadius
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.core.designsystem.MeshSpacing
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.data.repository.SessionStateRepository
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.presentation.components.MeshResponsiveScrollColumn
import com.meshrescue.app.presentation.components.MeshStatusPill
import com.meshrescue.app.presentation.components.MeshTopAppBar
import com.meshrescue.app.presentation.components.StatusTone

@Composable
fun SettingsRouteScreen(
  sessionRepository: SessionStateRepository,
  highlightNetworkSection: Boolean,
  showBackButton: Boolean,
  onBackClick: () -> Unit,
  modifier: Modifier = Modifier,
  viewModel: SettingsViewModel = viewModel { SettingsViewModel(sessionRepository) },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Settings & Network",
      subtitle = "Role preview & offline architecture status",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    SettingsScreen(
      uiState = uiState,
      highlightNetworkSection = highlightNetworkSection,
      onRoleSelected = viewModel::onRoleSelected,
    )
  }
}

@Composable
internal fun SettingsScreen(
  uiState: SettingsUiState,
  highlightNetworkSection: Boolean,
  onRoleSelected: (UserRole) -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MeshTheme.colors

  MeshResponsiveScrollColumn(modifier = modifier) {
    Card(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(MeshRadius.md),
      colors = CardDefaults.cardColors(containerColor = colors.surface),
      border =
        BorderStroke(
          width = if (highlightNetworkSection) 1.5.dp else 1.dp,
          color = if (highlightNetworkSection) colors.warningAmber else colors.borderSubtle,
        ),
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
            text = "Offline Mesh Network",
            style = MaterialTheme.typography.titleMedium,
            color = colors.textPrimary,
          )
          MeshStatusPill(text = "Planned • Milestone 4", tone = StatusTone.WARNING)
        }

        Text(
          text =
            "Bluetooth LE beacons, Wi-Fi Direct multi-hop relays, and Spring Boot background synchronization are not active yet. Controls below are disabled until those layers are implemented.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )

        HorizontalDivider(color = colors.borderSubtle)

        DisabledTransportRow(
          title = "Bluetooth LE Discovery & Beacons",
          subtitle = "Low-power SOS advertising & peer detection (Milestone 4)",
          checked = uiState.bleRadioEnabled,
        )
        DisabledTransportRow(
          title = "Wi-Fi Direct Payload Relay",
          subtitle = "High-bandwidth multi-hop peer packet sync (Milestone 4)",
          checked = uiState.wifiDirectEnabled,
        )
        DisabledTransportRow(
          title = "Backend Auto-Sync (Spring Boot API)",
          subtitle = "Opportunistic upload when internet returns (Milestone 6)",
          checked = uiState.backgroundSyncEnabled,
        )
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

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
            text = "Active Role (Session Preview)",
            style = MaterialTheme.typography.titleMedium,
            color = colors.textPrimary,
          )
          MeshStatusPill(text = "Interactive", tone = StatusTone.SAFE)
        }
        Text(
          text = "Switch the active role to preview role state on the Home Dashboard.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )

        Spacer(modifier = Modifier.height(MeshSpacing.xs))

        UserRole.entries.forEach { role ->
          val isSelected = uiState.selectedRole == role
          Row(
            modifier =
              Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(MeshRadius.sm))
                .clickable(role = Role.RadioButton) { onRoleSelected(role) }
                .padding(vertical = MeshSpacing.sm, horizontal = MeshSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm),
          ) {
            RadioButton(
              selected = isSelected,
              onClick = { onRoleSelected(role) },
              colors =
                RadioButtonDefaults.colors(
                  selectedColor = colors.safeTeal,
                  unselectedColor = colors.textSecondary,
                ),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = role.label,
                style = MaterialTheme.typography.titleSmall,
                color = colors.textPrimary,
              )
              Text(
                text = role.summary,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
              )
            }
          }
        }
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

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
          text = "Application Build Info",
          style = MaterialTheme.typography.titleSmall,
          color = colors.textPrimary,
        )
        Text(
          text = "MeshRescue Android • Version 1.0 • Offline-First SQLite (Room)",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))
  }
}

@Composable
private fun DisabledTransportRow(
  title: String,
  subtitle: String,
  checked: Boolean,
) {
  val colors = MeshTheme.colors
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = MeshSpacing.md)) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = colors.textPrimary,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = colors.textMuted,
      )
    }
    Switch(
      checked = checked,
      onCheckedChange = null,
      enabled = false,
      colors =
        SwitchDefaults.colors(
          disabledUncheckedThumbColor = colors.textMuted,
          disabledUncheckedTrackColor = colors.surfaceElevated,
        ),
    )
  }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
  MeshRescueTheme {
    SettingsScreen(
      uiState = SettingsUiState(),
      highlightNetworkSection = true,
      onRoleSelected = {},
    )
  }
}
