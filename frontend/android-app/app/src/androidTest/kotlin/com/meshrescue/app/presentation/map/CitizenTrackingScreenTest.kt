package com.meshrescue.app.presentation.map

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.meshrescue.app.core.designsystem.MeshRescueTheme
import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.BackendSyncState
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderResponseStatus
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CitizenTrackingScreenTest {

  @get:Rule val composeTestRule = createAndroidComposeRule<ComponentActivity>()

  private fun citizenRequest(
    deliveryState: MeshDeliveryState,
    status: EmergencyStatus = EmergencyStatus.SAVED_LOCALLY,
  ): EmergencyRequest =
    EmergencyRequest(
      id = "req-ui-1",
      category = EmergencyCategory.RESCUE,
      severity = EmergencySeverity.CRITICAL,
      affectedPeople = 3,
      locationNote = "North Pier 9",
      details = "Flooded first floor",
      status = status,
      createdAtEpochMs = 1_735_700_000_000L,
      updatedAtEpochMs = 1_735_700_000_000L,
      originDeviceId = "citizen-dev-1",
      originMessageId = "msg-ui-1",
      inboundTrustState = InboundTrustState.LOCAL_ORIGIN,
      meshDeliveryState = deliveryState,
      hopCount = 1,
    )

  private fun verifiedTracking(status: ResponderResponseStatus): CitizenEmergencyTracking =
    CitizenEmergencyTracking(
      emergencyRequestId = "req-ui-1",
      responderDeviceId = "responder-dev-abc123",
      verifiedAuthorityState = InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER,
      responseStatus = status,
      receivedAtEpochMs = 1_735_700_120_000L,
      statusUpdateMessageId = "upd-${status.name}",
      sequenceNumber = status.rank.toLong(),
      statusUpdatedAtEpochMs = 1_735_700_115_000L,
    )

  @Test
  fun queuedState_displaysFiveStepTimelineWithoutVerifiedResponderReceipt() {
    val req = citizenRequest(MeshDeliveryState.QUEUED_FOR_RELAY)
    val item = TrackedEmergencyItem(req, null, buildCitizenTrackingPresentation(req, null))

    composeTestRule.setContent {
      MeshRescueTheme {
        RequestDetailScreen(
          uiState = RequestDetailUiState(requestId = req.id, isLoading = false, item = item),
          onBackClick = {},
          onToggleResolved = {},
          onDeleteRequest = {},
          onDismissError = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Delivery Timeline").assertExists()
    composeTestRule.onNodeWithText("Saved locally").assertExists()
    assertTrue(composeTestRule.onAllNodesWithText("Waiting for nearby device").fetchSemanticsNodes().isNotEmpty())
    composeTestRule.onNodeWithText("Relayed through mesh").assertExists()
    composeTestRule.onNodeWithText("Received by responder").assertExists()
    composeTestRule.onNodeWithText("Synced to gateway").assertExists()
    composeTestRule.onNodeWithText(
      "No verified responder update has arrived yet. Local saving or peer relaying does not guarantee responder receipt.",
    ).assertExists()

    assertTrue(composeTestRule.onAllNodesWithText("Verified Responder Progress").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Agency Verified").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Acknowledged").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Response in progress").fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun relayedAndUnverifiedStatus_neverShowsVerifiedResponderProgress() {
    val req = citizenRequest(MeshDeliveryState.RELAYED_TO_PEER, status = EmergencyStatus.IN_PROGRESS)
    val item = TrackedEmergencyItem(req, null, buildCitizenTrackingPresentation(req, null))

    composeTestRule.setContent {
      MeshRescueTheme {
        RequestsScreen(
          uiState =
            RequestsUiState(
              requests = listOf(req),
              trackedItems = listOf(item),
              totalSavedCount = 1,
            ),
          onFilterSelected = {},
          onCreateEmergencyClick = {},
          onToggleResolved = {},
          onDeleteRequest = {},
          onDismissError = {},
        )
      }
    }

    assertTrue(composeTestRule.onAllNodesWithText("Relayed through mesh").fetchSemanticsNodes().isNotEmpty())
    composeTestRule.onNodeWithText(
      "Relayed Through Mesh (Unconfirmed)",
    ).assertExists()

    assertTrue(composeTestRule.onAllNodesWithText("Verified Responder").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Verified Responder Progress").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Response in progress").fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun verifiedPersistedTracking_rendersAcknowledgedInProgressAndResolved() {
    val req = citizenRequest(MeshDeliveryState.CONFIRMED_BY_RESPONDER)
    val tracking = verifiedTracking(ResponderResponseStatus.RESOLVED)
    val item = TrackedEmergencyItem(req, tracking, buildCitizenTrackingPresentation(req, tracking))

    composeTestRule.setContent {
      MeshRescueTheme {
        RequestDetailScreen(
          uiState = RequestDetailUiState(requestId = req.id, isLoading = false, item = item),
          onBackClick = {},
          onToggleResolved = {},
          onDeleteRequest = {},
          onDismissError = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Verified Responder Progress").assertExists()
    composeTestRule.onNodeWithText("Agency Verified").assertExists()
    composeTestRule.onNodeWithText("Acknowledged").assertExists()
    composeTestRule.onNodeWithText("Response in progress").assertExists()
    assertTrue(composeTestRule.onAllNodesWithText("Resolved").fetchSemanticsNodes().isNotEmpty())
  }

  @Test
  fun expiredDeliveryState_displaysFailedExpiredPresentation() {
    val req = citizenRequest(MeshDeliveryState.EXPIRED_UNDELIVERED)
    val item = TrackedEmergencyItem(req, null, buildCitizenTrackingPresentation(req, null))

    composeTestRule.setContent {
      MeshRescueTheme {
        RequestDetailScreen(
          uiState = RequestDetailUiState(requestId = req.id, isLoading = false, item = item),
          onBackClick = {},
          onToggleResolved = {},
          onDeleteRequest = {},
          onDismissError = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Delivery Failed / Expired").assertExists()
    composeTestRule.onNodeWithText("Delivery Expired Before Confirmation").assertExists()
    assertTrue(composeTestRule.onAllNodesWithText("Verified Responder Progress").fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun backendGatewaySync_distinguishesGatewayUploadFromResponderVerification() {
    val req = citizenRequest(MeshDeliveryState.QUEUED_FOR_RELAY)
    val syncRecord =
      BackendSyncRecord(
        emergencyRequestId = req.id,
        originMessageId = req.originMessageId,
        originDeviceId = req.originDeviceId,
        syncState = BackendSyncState.SYNCED_TO_GATEWAY,
        lastHttpStatus = 201,
        serverReceiptId = "srv-rec-101",
        syncedAtEpochMs = 1_735_700_120_000L,
        updatedAtEpochMs = 1_735_700_120_000L,
      )
    val item =
      TrackedEmergencyItem(
        request = req,
        tracking = null,
        presentation = buildCitizenTrackingPresentation(req, null, syncRecord, isInternetConnected = true),
        backendSync = syncRecord,
      )

    composeTestRule.setContent {
      MeshRescueTheme {
        RequestDetailScreen(
          uiState = RequestDetailUiState(requestId = req.id, isLoading = false, item = item),
          onBackClick = {},
          onToggleResolved = {},
          onDeleteRequest = {},
          onDismissError = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Online Gateway Sync").assertExists()
    assertTrue(composeTestRule.onAllNodesWithText("Synced to gateway").fetchSemanticsNodes().isNotEmpty())
    composeTestRule.onNodeWithText(
      "Uploaded to the online rescue gateway. Server receipt confirms upload only and does not prove responder receipt or agency verification.",
    ).assertExists()
    assertTrue(composeTestRule.onAllNodesWithText("Verified Responder Progress").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Agency Verified").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Acknowledged").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Response in progress").fetchSemanticsNodes().isEmpty())
  }
}
