package com.meshrescue.app.presentation.dashboard

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** UI tests for [com.meshrescue.app.presentation.dashboard.DashboardScreen]. */
class MainScreenTest {

  @get:Rule val composeTestRule = createAndroidComposeRule<ComponentActivity>()

  @Before
  fun setup() {
    composeTestRule.setContent {
      MeshRescueTheme {
        DashboardScreen(
          uiState = DashboardUiState(),
          onSosClick = {},
          onSendSosClick = {},
          onNearbyRequestsClick = {},
          onVolunteerClick = {},
          onOfflineNetworkClick = {},
        )
      }
    }
  }

  @Test
  fun dashboardCoreElements_areDisplayed() {
    composeTestRule.onNodeWithText("MeshRescue").assertExists()
    composeTestRule.onNodeWithText("SOS").assertExists()
    composeTestRule.onNodeWithText("Send SOS").assertExists()
    composeTestRule.onNodeWithText("Nearby Requests").assertExists()
    composeTestRule.onNodeWithText("Volunteer").assertExists()
    composeTestRule.onNodeWithText("Offline Network").assertExists()
  }
}
