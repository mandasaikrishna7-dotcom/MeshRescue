package com.meshrescue.app.presentation.navigation

import androidx.annotation.DrawableRes
import androidx.navigation3.runtime.NavKey
import com.meshrescue.app.R
import kotlinx.serialization.Serializable

@Serializable data object HomeRoute : NavKey

@Serializable data class EmergencyRoute(val isSosPreset: Boolean = false) : NavKey

@Serializable data object RequestsRoute : NavKey

@Serializable data class RequestDetailRoute(val requestId: String) : NavKey

@Serializable data object VolunteerRoute : NavKey

@Serializable data class SettingsRoute(val highlightNetworkSection: Boolean = false) : NavKey

enum class TopLevelDestination(
  val id: String,
  val label: String,
  @param:DrawableRes val iconRes: Int,
) {
  HOME(id = "home", label = "Home", iconRes = R.drawable.ic_nav_home),
  EMERGENCY(id = "emergency", label = "Emergency", iconRes = R.drawable.ic_nav_emergency),
  REQUESTS(id = "requests", label = "Requests", iconRes = R.drawable.ic_nav_requests),
  VOLUNTEER(id = "volunteer", label = "Volunteer", iconRes = R.drawable.ic_nav_volunteer),
  SETTINGS(id = "settings", label = "Settings", iconRes = R.drawable.ic_nav_settings),
}

fun NavKey.toTopLevelDestination(): TopLevelDestination =
  when (this) {
    is HomeRoute -> TopLevelDestination.HOME
    is EmergencyRoute -> TopLevelDestination.EMERGENCY
    is RequestsRoute,
    is RequestDetailRoute,
    -> TopLevelDestination.REQUESTS
    is VolunteerRoute -> TopLevelDestination.VOLUNTEER
    is SettingsRoute -> TopLevelDestination.SETTINGS
    else -> TopLevelDestination.HOME
  }

fun TopLevelDestination.defaultRoute(): NavKey =
  when (this) {
    TopLevelDestination.HOME -> HomeRoute
    TopLevelDestination.EMERGENCY -> EmergencyRoute(isSosPreset = false)
    TopLevelDestination.REQUESTS -> RequestsRoute
    TopLevelDestination.VOLUNTEER -> VolunteerRoute
    TopLevelDestination.SETTINGS -> SettingsRoute(highlightNetworkSection = false)
  }
