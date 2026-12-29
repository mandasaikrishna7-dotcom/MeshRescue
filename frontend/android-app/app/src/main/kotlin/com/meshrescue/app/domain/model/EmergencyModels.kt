package com.meshrescue.app.domain.model

enum class UserRole(
  val label: String,
  val summary: String,
) {
  CITIZEN(
    label = "Citizen",
    summary = "Send SOS requests, view local advisories, and track your active reports.",
  ),
  VOLUNTEER(
    label = "Volunteer",
    summary = "Coordinate rescue tasks, review nearby requests, and confirm triage actions.",
  ),
  ADMIN(
    label = "Administrator",
    summary = "Oversee emergency response queues, team assignments, and gateway sync.",
  ),
}

enum class EmergencyCategory(val label: String) {
  MEDICAL("Medical"),
  RESCUE("Trapped / Rescue"),
  HAZARD("Fire / Hazard"),
  SUPPLIES("Shelter / Supplies"),
  OTHER("Other"),
}

enum class EmergencySeverity(val label: String) {
  CRITICAL("Critical SOS"),
  HIGH("High Priority"),
  MODERATE("Moderate"),
}

enum class EmergencyStatus(val label: String) {
  SAVED_LOCALLY("Saved Locally"),
  ACKNOWLEDGED("Acknowledged"),
  IN_PROGRESS("In Progress"),
  RESOLVED("Resolved"),
  CANCELLED("Cancelled"),
}

enum class InboundTrustState(val label: String) {
  LOCAL_ORIGIN("Local Device"),
  MESH_RECEIVED_UNVERIFIED("Mesh Peer (Unverified)"),
  MESH_RECEIVED_VERIFIED_RESPONDER("Verified Responder"),
}

enum class MeshDeliveryState(val label: String) {
  NOT_QUEUED("Not Queued"),
  QUEUED_FOR_RELAY("Queued for Mesh Relay"),
  RELAYED_TO_PEER("Relayed to Peer"),
  CONFIRMED_BY_RESPONDER("Confirmed by Responder"),
  SYNCED_TO_GATEWAY("Synced to Gateway"),
  EXPIRED_UNDELIVERED("Expired"),
}

data class EmergencyRequest(
  val id: String,
  val category: EmergencyCategory,
  val severity: EmergencySeverity,
  val affectedPeople: Int,
  val locationNote: String,
  val details: String,
  val status: EmergencyStatus,
  val createdAtEpochMs: Long,
  val updatedAtEpochMs: Long,
  val originDeviceId: String = "",
  val originMessageId: String = "",
  val inboundTrustState: InboundTrustState = InboundTrustState.LOCAL_ORIGIN,
  val meshDeliveryState: MeshDeliveryState = MeshDeliveryState.NOT_QUEUED,
  val hopCount: Int = 0,
  val syncSequence: Long = 0L,
)
