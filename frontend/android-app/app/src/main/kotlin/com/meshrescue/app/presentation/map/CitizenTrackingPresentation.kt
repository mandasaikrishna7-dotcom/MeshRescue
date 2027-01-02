package com.meshrescue.app.presentation.map

import com.meshrescue.app.domain.model.BackendAssignmentStatus
import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.BackendSyncState
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.ResponderResponseStatus
import com.meshrescue.app.presentation.components.StatusTone

enum class DeliveryTimelineStepId(val label: String) {
  SAVED_LOCALLY("Saved locally"),
  WAITING_FOR_NEARBY_DEVICE("Waiting for nearby device"),
  RELAYED_THROUGH_MESH("Relayed through mesh"),
  RECEIVED_BY_RESPONDER("Received by responder"),
  SYNCED_TO_GATEWAY("Synced to gateway"),
}

enum class TimelineStepState(val statusTag: String) {
  COMPLETED("Done"),
  ACTIVE("Current"),
  PENDING("Pending"),
  EXPIRED("Expired"),
}

data class DeliveryTimelineStep(
  val id: DeliveryTimelineStepId,
  val label: String,
  val detail: String,
  val state: TimelineStepState,
)

enum class ResponderProgressStage(
  val label: String,
  val rank: Int,
) {
  ACKNOWLEDGED("Acknowledged", 2),
  IN_PROGRESS("Response in progress", 3),
  RESOLVED("Resolved", 4),
}

data class BackendSyncPresentation(
  val label: String,
  val tone: StatusTone,
  val detail: String,
  val serverReceiptSummary: String? = null,
  val timestampEpochMs: Long? = null,
  val isTimestampRetry: Boolean = false,
  val assignmentStatusLabel: String? = null,
  val assignedVolunteerLabel: String? = null,
)

data class CitizenTrackingPresentation(
  val isLocalCitizenRequest: Boolean,
  val statusBadgeText: String,
  val statusBadgeTone: StatusTone,
  val headline: String,
  val explanation: String,
  val headlineTone: StatusTone,
  val hasVerifiedResponderReceipt: Boolean,
  val timelineSteps: List<DeliveryTimelineStep>,
  val verifiedTracking: CitizenEmergencyTracking?,
  val activeResponderStage: ResponderProgressStage?,
  val noResponderUpdateNotice: String?,
  val failedOrExpiredNotice: String?,
  val localResolutionNote: String?,
  val backendSync: BackendSyncPresentation? = null,
)

data class TrackedEmergencyItem(
  val request: EmergencyRequest,
  val tracking: CitizenEmergencyTracking?,
  val presentation: CitizenTrackingPresentation,
  val backendSync: BackendSyncRecord? = null,
)

/**
 * Maps persisted Room emergency & response tracking records into citizen-facing status and
 * timeline state without ever treating queued, relayed, or server-synced data as responder delivery.
 */
fun buildCitizenTrackingPresentation(
  request: EmergencyRequest,
  tracking: CitizenEmergencyTracking?,
  backendSync: BackendSyncRecord? = null,
  isInternetConnected: Boolean = false,
): CitizenTrackingPresentation {
  if (request.inboundTrustState != InboundTrustState.LOCAL_ORIGIN) {
    return CitizenTrackingPresentation(
      isLocalCitizenRequest = false,
      statusBadgeText = "Peer Relay (Unverified)",
      statusBadgeTone = StatusTone.MUTED,
      headline = "Relayed Request From Nearby Peer",
      explanation =
        "Received over the offline mesh without verified agency authority. Stored locally for relay and triage.",
      headlineTone = StatusTone.MUTED,
      hasVerifiedResponderReceipt = false,
      timelineSteps = emptyList(),
      verifiedTracking = null,
      activeResponderStage = null,
      noResponderUpdateNotice = "Not originated on this device; no verified responder confirmation applies here.",
      failedOrExpiredNotice = null,
      localResolutionNote = null,
    )
  }

  val verifiedTracking =
    tracking?.takeIf {
      it.verifiedAuthorityState == InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER
    }
  val hasResponderReceipt =
    verifiedTracking != null ||
      request.meshDeliveryState == MeshDeliveryState.CONFIRMED_BY_RESPONDER ||
      request.meshDeliveryState == MeshDeliveryState.SYNCED_TO_GATEWAY
  val hasGatewaySync = request.meshDeliveryState == MeshDeliveryState.SYNCED_TO_GATEWAY
  val isRelayed =
    request.meshDeliveryState == MeshDeliveryState.RELAYED_TO_PEER || hasResponderReceipt
  val isExpired = request.meshDeliveryState == MeshDeliveryState.EXPIRED_UNDELIVERED
  val isQueued = request.meshDeliveryState == MeshDeliveryState.QUEUED_FOR_RELAY

  val activeResponderStage =
    when (verifiedTracking?.responseStatus) {
      ResponderResponseStatus.ACKNOWLEDGED -> ResponderProgressStage.ACKNOWLEDGED
      ResponderResponseStatus.IN_PROGRESS -> ResponderProgressStage.IN_PROGRESS
      ResponderResponseStatus.RESOLVED -> ResponderProgressStage.RESOLVED
      ResponderResponseStatus.RECEIVED_BY_RESPONDER,
      null,
      -> null
    }

  val timelineSteps =
    listOf(
      DeliveryTimelineStep(
        id = DeliveryTimelineStepId.SAVED_LOCALLY,
        label = DeliveryTimelineStepId.SAVED_LOCALLY.label,
        detail = "Saved offline in Room storage on this device.",
        state = TimelineStepState.COMPLETED,
      ),
      DeliveryTimelineStep(
        id = DeliveryTimelineStepId.WAITING_FOR_NEARBY_DEVICE,
        label = DeliveryTimelineStepId.WAITING_FOR_NEARBY_DEVICE.label,
        detail =
          when {
            isRelayed -> "Nearby peer discovered for offline mesh exchange."
            isExpired -> "Delivery window expired before reaching a nearby peer."
            isQueued -> "Queued offline. Waiting for a nearby MeshRescue device."
            else -> "Saved locally; waiting to enter the offline mesh outbox."
          },
        state =
          when {
            isRelayed -> TimelineStepState.COMPLETED
            isExpired -> TimelineStepState.EXPIRED
            isQueued -> TimelineStepState.ACTIVE
            else -> TimelineStepState.ACTIVE
          },
      ),
      DeliveryTimelineStep(
        id = DeliveryTimelineStepId.RELAYED_THROUGH_MESH,
        label = DeliveryTimelineStepId.RELAYED_THROUGH_MESH.label,
        detail =
          when {
            hasResponderReceipt -> "Relayed across the mesh to a verified responder."
            request.meshDeliveryState == MeshDeliveryState.RELAYED_TO_PEER ->
              "Transferred to a peer carrier; this is not responder receipt yet."
            isExpired -> "Expired before a peer relay confirmation was recorded."
            else -> "Not relayed to another peer device yet."
          },
        state =
          when {
            hasResponderReceipt -> TimelineStepState.COMPLETED
            request.meshDeliveryState == MeshDeliveryState.RELAYED_TO_PEER -> TimelineStepState.ACTIVE
            isExpired -> TimelineStepState.EXPIRED
            else -> TimelineStepState.PENDING
          },
      ),
      DeliveryTimelineStep(
        id = DeliveryTimelineStepId.RECEIVED_BY_RESPONDER,
        label = DeliveryTimelineStepId.RECEIVED_BY_RESPONDER.label,
        detail =
          when {
            verifiedTracking != null -> "Cryptographically verified agency responder update received."
            hasResponderReceipt -> "Verified responder receipt ACK recorded."
            isExpired -> "Delivery failed/expired before verified responder receipt arrived."
            else -> "No verified responder receipt has arrived yet."
          },
        state =
          when {
            hasResponderReceipt -> TimelineStepState.COMPLETED
            isExpired -> TimelineStepState.EXPIRED
            else -> TimelineStepState.PENDING
          },
      ),
      DeliveryTimelineStep(
        id = DeliveryTimelineStepId.SYNCED_TO_GATEWAY,
        label = DeliveryTimelineStepId.SYNCED_TO_GATEWAY.label,
        detail =
          when {
            hasGatewaySync -> "Gateway sync confirmation recorded."
            isExpired && !hasResponderReceipt -> "Delivery expired before gateway synchronization."
            else -> "Waiting for an internet gateway confirmation."
          },
        state =
          when {
            hasGatewaySync -> TimelineStepState.COMPLETED
            isExpired && !hasResponderReceipt -> TimelineStepState.EXPIRED
            else -> TimelineStepState.PENDING
          },
      ),
    )

  val (badgeText, badgeTone, headline, explanation) =
    when {
      activeResponderStage == ResponderProgressStage.RESOLVED ->
        Quad(
          "Resolved",
          StatusTone.SAFE,
          "Resolved by Verified Responder",
          "A verified agency responder marked this emergency response as resolved.",
        )
      activeResponderStage == ResponderProgressStage.IN_PROGRESS ->
        Quad(
          "Response in progress",
          StatusTone.INFO,
          "Response in Progress",
          "A verified agency responder is actively responding to your request.",
        )
      activeResponderStage == ResponderProgressStage.ACKNOWLEDGED ->
        Quad(
          "Acknowledged",
          StatusTone.SAFE,
          "Acknowledged by Responder",
          "A verified agency responder has acknowledged your emergency request.",
        )
      hasGatewaySync ->
        Quad(
          "Synced to gateway",
          StatusTone.SAFE,
          "Synced to Gateway",
          "Your emergency reached an internet gateway with verified confirmation.",
        )
      hasResponderReceipt ->
        Quad(
          "Received by responder",
          StatusTone.SAFE,
          "Received by Responder",
          "Verified responder receipt arrived. Waiting for responder mission acknowledgement.",
        )
      isExpired ->
        Quad(
          "Delivery Expired",
          StatusTone.EMERGENCY,
          "Delivery Expired Before Confirmation",
          "Your SOS message lifetime expired before a verified responder confirmation arrived.",
        )
      request.meshDeliveryState == MeshDeliveryState.RELAYED_TO_PEER ->
        Quad(
          "Relayed through mesh",
          StatusTone.INFO,
          "Relayed Through Mesh (Unconfirmed)",
          "Passed to a nearby peer device for carrying. Responders have not confirmed receipt yet.",
        )
      isQueued ->
        Quad(
          "Waiting for nearby device",
          StatusTone.WARNING,
          "Saved Offline & Queued",
          "Waiting for a nearby MeshRescue peer. Queued offline does not mean delivered to responders.",
        )
      else ->
        Quad(
          "Saved locally",
          StatusTone.MUTED,
          "Saved Locally Only",
          "Stored on this device only. Waiting to enter the offline mesh relay queue.",
        )
    }

  val noResponderUpdateNotice =
    when {
      activeResponderStage != null -> null
      hasResponderReceipt ->
        "Verified responder receipt confirmed, but no acknowledgement or field status update has arrived yet."
      isExpired -> null
      else ->
        "No verified responder update has arrived yet. Local saving or peer relaying does not guarantee responder receipt."
    }

  val failedOrExpiredNotice =
    if (isExpired && !hasResponderReceipt) {
      "Delivery expired before responder or gateway confirmation. Your request remains saved locally; submit a new SOS if you still need urgent assistance."
    } else if (isExpired && hasResponderReceipt) {
      "Follow-up message lifetime expired after initial responder receipt."
    } else {
      null
    }

  val localResolutionNote =
    if (verifiedTracking == null && request.status == EmergencyStatus.RESOLVED) {
      "Marked resolved locally on this device (no verified responder resolution packet recorded)."
    } else {
      null
    }

  val backendSyncPresentation = buildBackendSyncPresentation(backendSync, isInternetConnected)

  return CitizenTrackingPresentation(
    isLocalCitizenRequest = true,
    statusBadgeText = badgeText,
    statusBadgeTone = badgeTone,
    headline = headline,
    explanation = explanation,
    headlineTone = badgeTone,
    hasVerifiedResponderReceipt = hasResponderReceipt,
    timelineSteps = timelineSteps,
    verifiedTracking = verifiedTracking,
    activeResponderStage = activeResponderStage,
    noResponderUpdateNotice = noResponderUpdateNotice,
    failedOrExpiredNotice = failedOrExpiredNotice,
    localResolutionNote = localResolutionNote,
    backendSync = backendSyncPresentation,
  )
}

private fun buildBackendSyncPresentation(
  record: BackendSyncRecord?,
  isInternetConnected: Boolean,
): BackendSyncPresentation =
  when (record?.syncState) {
    null,
    BackendSyncState.NOT_SYNCED,
    ->
      BackendSyncPresentation(
        label = "Not synced",
        tone = StatusTone.MUTED,
        detail = "Saved locally on this device; not queued for online gateway upload.",
      )
    BackendSyncState.PENDING ->
      if (!isInternetConnected) {
        BackendSyncPresentation(
          label = "Waiting for internet",
          tone = StatusTone.WARNING,
          detail =
            "Saved offline and queued. Will upload automatically when internet access and valid authentication are available.",
        )
      } else {
        BackendSyncPresentation(
          label = "Upload queued",
          tone = StatusTone.INFO,
          detail = "Queued for background upload to the online rescue gateway.",
        )
      }
    BackendSyncState.SYNCING ->
      BackendSyncPresentation(
        label = "Synchronizing",
        tone = StatusTone.INFO,
        detail = "Uploading emergency record to the online rescue gateway.",
      )
    BackendSyncState.SYNCED_TO_GATEWAY -> {
      val parsedAssignStatus = BackendAssignmentStatus.fromNameOrNull(record.assignmentStatus)
      val statusLabel = parsedAssignStatus?.label ?: record.assignmentStatus
      val volunteerLabel = record.assignedVolunteerLabel?.takeIf { it.isNotBlank() }
      BackendSyncPresentation(
        label = "Synced to gateway",
        tone = StatusTone.SAFE,
        detail =
          if (volunteerLabel != null && statusLabel != null) {
            "Assigned via rescue gateway to $volunteerLabel ($statusLabel)."
          } else {
            "Uploaded to the online rescue gateway. Server receipt confirms upload only and does not prove responder receipt or agency verification."
          },
        serverReceiptSummary =
          record.serverReceiptId?.takeIf { it.isNotBlank() }?.let { "Gateway Receipt: ${it.take(12)}..." },
        timestampEpochMs = record.assignmentUpdatedAtEpochMs ?: record.syncedAtEpochMs,
        assignmentStatusLabel = statusLabel,
        assignedVolunteerLabel = volunteerLabel,
      )
    }
    BackendSyncState.RETRY_PENDING -> {
      val isAuthIssue =
        record.lastHttpStatus == 401 ||
          record.lastHttpStatus == 403 ||
          record.lastErrorSummary == "AUTH_REQUIRED" ||
          record.lastErrorSummary == "AUTH_EXPIRED"
      if (isAuthIssue) {
        BackendSyncPresentation(
          label = "Authentication required",
          tone = StatusTone.WARNING,
          detail =
            "Valid authentication credentials are required before uploading online. Your SOS remains saved locally and active in mesh.",
          timestampEpochMs = record.lastAttemptAtEpochMs,
        )
      } else {
        BackendSyncPresentation(
          label = "Retry scheduled",
          tone = StatusTone.WARNING,
          detail =
            "Online upload deferred after attempt ${record.retryCount} (${record.lastErrorSummary ?: "temporary error"}). Automatic retry scheduled.",
          timestampEpochMs = record.nextRetryAtEpochMs.takeIf { it > 0L },
          isTimestampRetry = true,
        )
      }
    }
    BackendSyncState.PERMANENT_FAILURE ->
      BackendSyncPresentation(
        label = "Permanent rejection",
        tone = StatusTone.EMERGENCY,
        detail =
          "Online upload rejected (${record.lastErrorSummary ?: "permanent validation error"}). Your local SOS and offline mesh relay remain intact.",
        timestampEpochMs = record.lastAttemptAtEpochMs,
      )
  }

private data class Quad(
  val a: String,
  val b: StatusTone,
  val c: String,
  val d: String,
)
