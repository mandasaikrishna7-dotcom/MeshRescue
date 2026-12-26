package com.meshrescue.app.presentation.navigation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.presentation.components.BottomNavItem
import com.meshrescue.app.presentation.components.MeshBottomNavigationBar
import com.meshrescue.app.presentation.dashboard.DashboardRouteScreen
import com.meshrescue.app.presentation.emergency.EmergencyRouteScreen
import com.meshrescue.app.presentation.map.RequestsRouteScreen
import com.meshrescue.app.presentation.settings.SettingsRouteScreen
import com.meshrescue.app.presentation.volunteer.VolunteerRouteScreen

@Composable
fun MainNavigation(modifier: Modifier = Modifier) {
  val backStack = rememberNavBackStack(HomeRoute)
  val currentRoute = backStack.lastOrNull() ?: HomeRoute
  val currentTopLevel = currentRoute.toTopLevelDestination()
  val canNavigateBack = backStack.size > 1

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = MeshTheme.colors.background,
    bottomBar = {
      MeshBottomNavigationBar(
        items =
          TopLevelDestination.entries.map { destination ->
            BottomNavItem(
              id = destination.id,
              label = destination.label,
              iconRes = destination.iconRes,
              isSelected = destination == currentTopLevel,
              onClick = { MeshBackStackOps.selectTopLevel(backStack, destination) },
            )
          },
      )
    },
  ) { innerPadding ->
    NavDisplay(
      backStack = backStack,
      onBack = { MeshBackStackOps.navigateBack(backStack) },
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      entryProvider =
        entryProvider {
          entry<HomeRoute> {
            DashboardRouteScreen(
              onSosClick = {
                MeshBackStackOps.openRoute(backStack, EmergencyRoute(isSosPreset = true))
              },
              onSendSosClick = {
                MeshBackStackOps.openRoute(backStack, EmergencyRoute(isSosPreset = true))
              },
              onNearbyRequestsClick = {
                MeshBackStackOps.openRoute(backStack, RequestsRoute)
              },
              onVolunteerClick = {
                MeshBackStackOps.openRoute(backStack, VolunteerRoute)
              },
              onOfflineNetworkClick = {
                MeshBackStackOps.openRoute(
                  backStack,
                  SettingsRoute(highlightNetworkSection = true),
                )
              },
            )
          }

          entry<EmergencyRoute> { route ->
            EmergencyRouteScreen(
              isSosPreset = route.isSosPreset,
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
              onViewRequestsClick = {
                MeshBackStackOps.openRoute(backStack, RequestsRoute)
              },
            )
          }

          entry<RequestsRoute> {
            RequestsRouteScreen(
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
              onCreateEmergencyClick = {
                MeshBackStackOps.openRoute(backStack, EmergencyRoute(isSosPreset = true))
              },
            )
          }

          entry<VolunteerRoute> {
            VolunteerRouteScreen(
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
            )
          }

          entry<SettingsRoute> { route ->
            SettingsRouteScreen(
              highlightNetworkSection = route.highlightNetworkSection,
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
            )
          }
        },
    )
  }
}
