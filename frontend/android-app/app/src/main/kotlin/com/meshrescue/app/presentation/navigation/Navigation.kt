package com.meshrescue.app.presentation.navigation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.meshrescue.app.core.designsystem.MeshTheme
import com.meshrescue.app.meshRescueContainer
import com.meshrescue.app.presentation.components.BottomNavItem
import com.meshrescue.app.presentation.components.MeshBottomNavigationBar
import com.meshrescue.app.presentation.dashboard.DashboardRouteScreen
import com.meshrescue.app.presentation.emergency.EmergencyRouteScreen
import com.meshrescue.app.presentation.map.RequestDetailRouteScreen
import com.meshrescue.app.presentation.map.RequestsRouteScreen
import com.meshrescue.app.presentation.settings.SettingsRouteScreen
import com.meshrescue.app.presentation.volunteer.VolunteerRouteScreen

@Composable
fun MainNavigation(modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val appContainer = remember(context) { context.meshRescueContainer() }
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
      entryDecorators =
        listOf(
          rememberSaveableStateHolderNavEntryDecorator(),
          rememberViewModelStoreNavEntryDecorator(),
        ),
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      entryProvider =
        entryProvider {
          entry<HomeRoute> {
            DashboardRouteScreen(
              emergencyRepository = appContainer.emergencyRepository,
              sessionRepository = appContainer.sessionStateRepository,
              diagnosticsFlow = appContainer.meshDiagnosticsMonitor.observe(),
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
              emergencyRepository = appContainer.emergencyRepository,
              sosSubmissionCoordinator = appContainer.sosSubmissionCoordinator,
              isSosPreset = route.isSosPreset,
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
              onReturnToDashboardClick = {
                MeshBackStackOps.selectTopLevel(backStack, TopLevelDestination.HOME)
              },
              onViewRequestsClick = {
                MeshBackStackOps.openRoute(backStack, RequestsRoute)
              },
            )
          }

          entry<RequestsRoute> {
            RequestsRouteScreen(
              emergencyRepository = appContainer.emergencyRepository,
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
              onCreateEmergencyClick = {
                MeshBackStackOps.openRoute(backStack, EmergencyRoute(isSosPreset = true))
              },
              onOpenRequestDetail = { requestId ->
                MeshBackStackOps.openRoute(backStack, RequestDetailRoute(requestId))
              },
              internetConnectedFlow = appContainer.internetConnectivityObserver.isConnected,
            )
          }

          entry<RequestDetailRoute> { route ->
            RequestDetailRouteScreen(
              requestId = route.requestId,
              emergencyRepository = appContainer.emergencyRepository,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
              internetConnectedFlow = appContainer.internetConnectivityObserver.isConnected,
            )
          }

          entry<VolunteerRoute> {
            VolunteerRouteScreen(
              sessionRepository = appContainer.sessionStateRepository,
              missionCoordinator = appContainer.volunteerMissionCoordinator,
              backendAssignmentCoordinator = appContainer.backendAssignmentSyncCoordinator,
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
            )
          }

          entry<SettingsRoute> { route ->
            SettingsRouteScreen(
              sessionRepository = appContainer.sessionStateRepository,
              gatewayAuthManager = appContainer.backendGatewayAuthManager,
              highlightNetworkSection = route.highlightNetworkSection,
              showBackButton = canNavigateBack,
              onBackClick = { MeshBackStackOps.navigateBack(backStack) },
            )
          }
        },
    )
  }
}
