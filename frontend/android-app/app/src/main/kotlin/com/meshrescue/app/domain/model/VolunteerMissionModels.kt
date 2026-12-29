package com.meshrescue.app.domain.model

enum class VolunteerMissionStatus {
  ACKNOWLEDGED,
  IN_PROGRESS,
  RESOLVED,
}

sealed interface ResponderAckStatus {
  data class Queued(
    val ackMessageId: String,
    val targetMessageId: String,
    val targetOriginDeviceId: String,
  ) : ResponderAckStatus

  data class SkippedUnverified(val reason: String) : ResponderAckStatus

  data class SkippedMissingOrigin(val reason: String) : ResponderAckStatus
}

data class VolunteerMission(
  val emergency: EmergencyRequest,
  val responderDeviceId: String,
  val missionStatus: VolunteerMissionStatus,
  val acceptedAtEpochMs: Long,
  val updatedAtEpochMs: Long,
  val isVerifiedAuthority: Boolean,
  val ackStatus: ResponderAckStatus,
  val statusUpdateMessageId: String? = null,
)

sealed interface MissionActionResult {
  data class Success(
    val mission: VolunteerMission,
    val wasAlreadyApplied: Boolean = false,
  ) : MissionActionResult

  data class NotFound(val requestId: String) : MissionActionResult

  data class Conflict(
    val requestId: String,
    val reason: String,
  ) : MissionActionResult

  data class InvalidTransition(
    val requestId: String,
    val currentStatus: String,
    val targetStatus: String,
    val reason: String,
  ) : MissionActionResult

  data class Failure(
    val requestId: String,
    val reason: String,
    val cause: Throwable? = null,
  ) : MissionActionResult
}
