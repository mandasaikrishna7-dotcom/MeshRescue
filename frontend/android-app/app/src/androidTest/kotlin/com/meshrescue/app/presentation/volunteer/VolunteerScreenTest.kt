package com.meshrescue.app.presentation.volunteer

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertTrue
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.VolunteerMission
import com.meshrescue.app.domain.model.VolunteerMissionStatus
import org.junit.Rule
import org.junit.Test

class VolunteerScreenTest {

  @get:Rule val composeTestRule = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun volunteerScreen_rendersReadinessIncomingActiveCompletedAndUnverifiedIndicators() {
    val incoming =
      EmergencyRequest(
        id = "req-incoming",
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Canal Bridge",
        details = "Need trauma kit",
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = 1_735_600_000_000L,
        updatedAtEpochMs = 1_735_600_000_000L,
        originDeviceId = "citizen-1",
        originMessageId = "msg-1",
        inboundTrustState = InboundTrustState.MESH_RECEIVED_UNVERIFIED,
        meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
        hopCount = 1,
      )
    val active =
      VolunteerMission(
        emergency =
          incoming.copy(
            id = "req-active",
            category = EmergencyCategory.RESCUE,
            locationNote = "North School",
            details = "Evacuation needed",
            status = EmergencyStatus.ACKNOWLEDGED,
          ),
        responderDeviceId = "vol-1",
        missionStatus = VolunteerMissionStatus.ACKNOWLEDGED,
        acceptedAtEpochMs = 1_735_600_010_000L,
        updatedAtEpochMs = 1_735_600_010_000L,
        isVerifiedAuthority = false,
        ackStatus = ResponderAckStatus.SkippedUnverified("No cert"),
      )
    val completed =
      VolunteerMission(
        emergency =
          incoming.copy(
            id = "req-done",
            category = EmergencyCategory.SUPPLIES,
            locationNote = "Depot East",
            details = "Water delivered",
            status = EmergencyStatus.RESOLVED,
          ),
        responderDeviceId = "vol-1",
        missionStatus = VolunteerMissionStatus.RESOLVED,
        acceptedAtEpochMs = 1_735_600_005_000L,
        updatedAtEpochMs = 1_735_600_020_000L,
        isVerifiedAuthority = false,
        ackStatus = ResponderAckStatus.SkippedUnverified("No cert"),
      )

    composeTestRule.setContent {
      MeshRescueTheme {
        VolunteerScreen(
          uiState =
            VolunteerUiState(
              isLoading = false,
              isAvailable = true,
              selectedCapabilities = setOf("First Aid & Triage"),
              lastUpdatedAtEpochMs = 1_735_600_020_000L,
              incomingRequests = listOf(incoming),
              activeMissions = listOf(active),
              completedMissions = listOf(completed),
            ),
          onAvailabilityChanged = {},
          onCapabilityToggled = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Unverified Responder").assertIsDisplayed()
    composeTestRule.onNodeWithText("Volunteer Readiness").assertIsDisplayed()
    composeTestRule.onNodeWithText("Ready Offline (Room)").assertIsDisplayed()
    composeTestRule.onNodeWithText("Incoming Emergencies").assertExists()
    composeTestRule.onNodeWithText("Accept Mission").assertExists()
    composeTestRule.onNodeWithText("Active Missions").assertExists()
    composeTestRule.onNodeWithText("Start Response").assertExists()
    composeTestRule.onNodeWithText("Mark Resolved").assertExists()
    composeTestRule.onNodeWithText("Completed Missions").assertExists()
    // Completed missions must NOT expose a Reopen action in UI.
    assertTrue(composeTestRule.onAllNodesWithText("Reopen").fetchSemanticsNodes().isEmpty())
  }
}
