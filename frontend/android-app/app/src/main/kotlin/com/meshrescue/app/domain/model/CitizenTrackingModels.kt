package com.meshrescue.app.domain.model

enum class ResponderResponseStatus(
  val label: String,
  val rank: Int,
) {
  RECEIVED_BY_RESPONDER("Received by Responder", 1),
  ACKNOWLEDGED("Acknowledged", 2),
  IN_PROGRESS("In Progress", 3),
  RESOLVED("Resolved", 4),
}

data class CitizenEmergencyTracking(
  val emergencyRequestId: String,
  val responderDeviceId: String,
  val verifiedAuthorityState: InboundTrustState,
  val responseStatus: ResponderResponseStatus,
  val receivedAtEpochMs: Long,
  val statusUpdateMessageId: String,
  val sequenceNumber: Long,
  val statusUpdatedAtEpochMs: Long,
)
