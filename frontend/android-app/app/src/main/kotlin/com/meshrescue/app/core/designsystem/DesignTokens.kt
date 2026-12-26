package com.meshrescue.app.core.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object MeshSpacing {
  val xs = 4.dp
  val sm = 8.dp
  val md = 12.dp
  val lg = 16.dp
  val xl = 24.dp
  val xxl = 32.dp
}

object MeshRadius {
  val sm = 10.dp
  val md = 14.dp
  val lg = 20.dp
  val pill = 100.dp
}

object MeshSize {
  val minTouchTarget = 48.dp
  val sosButtonSize = 144.dp
  val maxContentWidth = 720.dp
}

@Immutable
data class MeshExtendedColors(
  val background: Color = NavyBackground,
  val surface: Color = NavySurface,
  val surfaceElevated: Color = NavySurfaceElevated,
  val surfaceHighest: Color = NavySurfaceHighest,
  val borderSubtle: Color = NavyOutlineSubtle,
  val borderStrong: Color = NavyOutline,
  val emergencyRed: Color = EmergencyRed,
  val emergencyRedContainer: Color = EmergencyRedContainer,
  val safeTeal: Color = SafeTeal,
  val safeTealContainer: Color = SafeTealContainer,
  val connectedGreen: Color = ConnectedGreen,
  val connectedGreenContainer: Color = ConnectedGreenContainer,
  val warningAmber: Color = WarningAmber,
  val warningAmberContainer: Color = WarningAmberContainer,
  val volunteerBlue: Color = VolunteerBlue,
  val volunteerBlueContainer: Color = VolunteerBlueContainer,
  val textPrimary: Color = TextPrimary,
  val textSecondary: Color = TextSecondary,
  val textMuted: Color = TextMuted,
)

val LocalMeshColors = staticCompositionLocalOf { MeshExtendedColors() }
