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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meshrescue.app.communication.sync.BackendGatewayAuthManager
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
  gatewayAuthManager: BackendGatewayAuthManager? = null,
  viewModel: SettingsViewModel =
    viewModel { SettingsViewModel(sessionRepository, gatewayAuthManager) },
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  Column(modifier = modifier) {
    MeshTopAppBar(
      title = "Settings & Network",
      subtitle = "Offline mesh, gateway sync & role preview",
      showBackButton = showBackButton,
      onBackClick = onBackClick,
    )
    SettingsScreen(
      uiState = uiState,
      highlightNetworkSection = highlightNetworkSection,
      onRoleSelected = viewModel::onRoleSelected,
      onSaveBackendUrl = viewModel::onSaveBackendUrl,
      onCheckBackendHealth = viewModel::onCheckBackendHealth,
      onSignInBackend = viewModel::onSignInBackend,
      onRegisterCitizenBackend = viewModel::onRegisterCitizenBackend,
      onSignOutBackend = viewModel::onSignOutBackend,
      onSyncPendingNow = viewModel::onSyncPendingNow,
    )
  }
}

@Composable
internal fun SettingsScreen(
  uiState: SettingsUiState,
  highlightNetworkSection: Boolean,
  onRoleSelected: (UserRole) -> Unit,
  modifier: Modifier = Modifier,
  onSaveBackendUrl: (String) -> Unit = {},
  onCheckBackendHealth: () -> Unit = {},
  onSignInBackend: (String, String) -> Unit = { _, _ -> },
  onRegisterCitizenBackend: (String, String) -> Unit = { _, _ -> },
  onSignOutBackend: () -> Unit = {},
  onSyncPendingNow: () -> Unit = {},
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
          MeshStatusPill(text = "BLE & Wi-Fi Ready", tone = StatusTone.SAFE)
        }

        Text(
          text =
            "Bluetooth LE and Wi-Fi Direct transports activate automatically when an SOS is queued (when permissions and device radios allow). Internet gateway sync remains disabled in offline mode.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )

        HorizontalDivider(color = colors.borderSubtle)

        DisabledTransportRow(
          title = "Bluetooth LE Discovery & Beacons",
          subtitle = "Automatic urgent burst and GATT sync on queued SOS",
          checked = uiState.bleRadioEnabled,
        )
        DisabledTransportRow(
          title = "Wi-Fi Direct Payload Relay",
          subtitle = "Independent bulk peer synchronization when radios and permissions allow",
          checked = uiState.wifiDirectEnabled,
        )
        DisabledTransportRow(
          title = "Backend Auto-Sync (Gateway API)",
          subtitle =
            when {
              uiState.gateway.baseUrl.isBlank() ->
                "Offline mode — gateway URL not configured (offline SOS still saved & meshed)"
              uiState.gateway.isTokenExpired ->
                "Session expired — sign in again to resume syncing pending SOS records"
              !uiState.gateway.isAuthenticated ->
                "Gateway configured (${uiState.gateway.baseUrl}) — sign in required to sync"
              else ->
                "Authenticated (${uiState.gateway.accountRole ?: "USER"}) — syncs when online"
            },
          checked = uiState.backgroundSyncEnabled,
        )
      }
    }

    Spacer(modifier = Modifier.height(MeshSpacing.lg))

    BackendGatewaySectionCard(
      uiState = uiState,
      onSaveBackendUrl = onSaveBackendUrl,
      onCheckBackendHealth = onCheckBackendHealth,
      onSignInBackend = onSignInBackend,
      onRegisterCitizenBackend = onRegisterCitizenBackend,
      onSignOutBackend = onSignOutBackend,
      onSyncPendingNow = onSyncPendingNow,
    )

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
private fun BackendGatewaySectionCard(
  uiState: SettingsUiState,
  onSaveBackendUrl: (String) -> Unit,
  onCheckBackendHealth: () -> Unit,
  onSignInBackend: (String, String) -> Unit,
  onRegisterCitizenBackend: (String, String) -> Unit,
  onSignOutBackend: () -> Unit,
  onSyncPendingNow: () -> Unit,
) {
  val colors = MeshTheme.colors
  val gateway = uiState.gateway
  var urlInput by rememberSaveable { mutableStateOf(gateway.baseUrl) }
  var emailInput by rememberSaveable { mutableStateOf("") }
  var passwordInput by rememberSaveable { mutableStateOf("") }

  LaunchedEffect(gateway.baseUrl) {
    if (urlInput.isBlank() && gateway.baseUrl.isNotBlank()) {
      urlInput = gateway.baseUrl
    }
  }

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
          text = "Backend Gateway Sync & Auth",
          style = MaterialTheme.typography.titleMedium,
          color = colors.textPrimary,
        )
        MeshStatusPill(
          text =
            when {
              gateway.isAuthenticated -> "Authenticated"
              gateway.isTokenExpired -> "Token Expired"
              else -> "Not Signed In"
            },
          tone =
            when {
              gateway.isAuthenticated -> StatusTone.SAFE
              gateway.isTokenExpired -> StatusTone.WARNING
              else -> StatusTone.MUTED
            },
        )
      }

      Text(
        text =
          "Optional internet sync to backend/rescue-api. Local SOS creation and BLE/Wi-Fi Direct mesh operate identically when signed out or offline.",
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
      )

      OutlinedTextField(
        value = urlInput,
        onValueChange = { urlInput = it },
        label = { Text("Gateway Base URL (e.g. http://10.0.2.2:8080)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )

      Row(horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm)) {
        Button(
          onClick = { onSaveBackendUrl(urlInput) },
          enabled = !gateway.isWorking,
          colors = ButtonDefaults.buttonColors(containerColor = colors.safeTeal),
        ) {
          Text("Save URL")
        }
        OutlinedButton(
          onClick = onCheckBackendHealth,
          enabled = !gateway.isWorking && gateway.baseUrl.isNotBlank(),
        ) {
          Text("Check Health")
        }
      }

      gateway.healthSummary?.let { healthText ->
        Text(
          text = "Gateway health: $healthText",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textSecondary,
        )
      }

      HorizontalDivider(color = colors.borderSubtle)

      if (gateway.isAuthenticated) {
        Text(
          text =
            "Signed in: ${gateway.accountEmail ?: "Authenticated account"} (${gateway.accountRole ?: "USER"}). Credentials stored encrypted in Android Keystore.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.textPrimary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm)) {
          Button(
            onClick = onSyncPendingNow,
            enabled = !gateway.isWorking,
            colors = ButtonDefaults.buttonColors(containerColor = colors.safeTeal),
          ) {
            Text(if (gateway.isWorking) "Syncing..." else "Sync Pending SOS")
          }
          OutlinedButton(
            onClick = onSignOutBackend,
            enabled = !gateway.isWorking,
          ) {
            Text("Sign Out")
          }
        }
      } else {
        OutlinedTextField(
          value = emailInput,
          onValueChange = { emailInput = it },
          label = { Text("Backend Account Email") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = passwordInput,
          onValueChange = { passwordInput = it },
          label = { Text("Password (min 8 chars for Citizen registration)") },
          singleLine = true,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(MeshSpacing.sm)) {
          Button(
            onClick = {
              onSignInBackend(emailInput, passwordInput)
              passwordInput = ""
            },
            enabled = !gateway.isWorking,
            colors = ButtonDefaults.buttonColors(containerColor = colors.safeTeal),
          ) {
            Text(if (gateway.isWorking) "Working..." else "Sign In")
          }
          OutlinedButton(
            onClick = {
              onRegisterCitizenBackend(emailInput, passwordInput)
              passwordInput = ""
            },
            enabled = !gateway.isWorking,
          ) {
            Text("Register Citizen")
          }
        }
      }

      gateway.errorMessage?.let { err ->
        Text(
          text = err,
          style = MaterialTheme.typography.bodySmall,
          color = colors.emergencyRed,
        )
      }
      gateway.statusMessage?.let { status ->
        Text(
          text = status,
          style = MaterialTheme.typography.bodySmall,
          color = colors.safeTeal,
        )
      }
    }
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
