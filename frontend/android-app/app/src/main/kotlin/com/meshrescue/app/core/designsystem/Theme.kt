package com.meshrescue.app.core.designsystem

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable

private val MeshNavyColorScheme =
  darkColorScheme(
    primary = SafeTeal,
    onPrimary = NavyBackground,
    primaryContainer = SafeTealContainer,
    onPrimaryContainer = TextPrimary,
    secondary = VolunteerBlue,
    onSecondary = NavyBackground,
    secondaryContainer = VolunteerBlueContainer,
    onSecondaryContainer = TextPrimary,
    tertiary = WarningAmber,
    onTertiary = NavyBackground,
    tertiaryContainer = WarningAmberContainer,
    onTertiaryContainer = TextPrimary,
    error = EmergencyRed,
    onError = OnEmergencyRed,
    errorContainer = EmergencyRedContainer,
    onErrorContainer = TextPrimary,
    background = NavyBackground,
    onBackground = TextPrimary,
    surface = NavySurface,
    onSurface = TextPrimary,
    surfaceVariant = NavySurfaceElevated,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = NavyBackground,
    surfaceContainerLow = NavySurface,
    surfaceContainer = NavySurfaceElevated,
    surfaceContainerHigh = NavySurfaceHighest,
    surfaceContainerHighest = NavySurfaceHighest,
    outline = NavyOutline,
    outlineVariant = NavyOutlineSubtle,
  )

object MeshTheme {
  val colors: MeshExtendedColors
    @Composable
    @ReadOnlyComposable
    get() = LocalMeshColors.current
}

@Composable
fun MeshRescueTheme(
  content: @Composable () -> Unit,
) {
  val extendedColors = MeshExtendedColors()
  CompositionLocalProvider(LocalMeshColors provides extendedColors) {
    MaterialTheme(
      colorScheme = MeshNavyColorScheme,
      typography = Typography,
      content = content,
    )
  }
}
