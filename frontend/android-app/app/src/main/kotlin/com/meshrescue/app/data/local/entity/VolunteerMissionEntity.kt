package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.ResponderAckStatus
import com.meshrescue.app.domain.model.VolunteerMission
import com.meshrescue.app.domain.model.VolunteerMissionStatus

@Entity(
  tableName = "volunteer_missions",
  indices = [
    Index(value = ["mission_status"]),
    Index(value = ["responder_device_id"]),
  ],
)
data class VolunteerMissionEntity(
  @PrimaryKey
  @ColumnInfo(name = "correlation_request_id")
  val correlationRequestId: String,
  @ColumnInfo(name = "responder_device_id")
  val responderDeviceId: String,
  @ColumnInfo(name = "mission_status")
  val missionStatus: String,
  @ColumnInfo(name = "accepted_at_epoch_ms")
  val acceptedAtEpochMs: Long,
  @ColumnInfo(name = "updated_at_epoch_ms")
  val updatedAtEpochMs: Long,
  @ColumnInfo(name = "is_verified_authority")
  val isVerifiedAuthority: Boolean,
  @ColumnInfo(name = "ack_status")
  val ackStatus: String,
  @ColumnInfo(name = "ack_reason")
  val ackReason: String = "",
  @ColumnInfo(name = "ack_message_id")
  val ackMessageId: String? = null,
  @ColumnInfo(name = "status_update_message_id")
  val statusUpdateMessageId: String? = null,
) {
  companion object {
    const val ACK_STATUS_QUEUED = "QUEUED"
    const val ACK_STATUS_SKIPPED_UNVERIFIED = "SKIPPED_UNVERIFIED"
    const val ACK_STATUS_SKIPPED_MISSING_ORIGIN = "SKIPPED_MISSING_ORIGIN"
  }
}

fun VolunteerMissionEntity.toDomain(emergency: EmergencyRequest): VolunteerMission {
  val parsedStatus =
    enumValues<VolunteerMissionStatus>().firstOrNull { it.name == missionStatus }
      ?: VolunteerMissionStatus.ACKNOWLEDGED
  val parsedAckStatus =
    when (ackStatus) {
      VolunteerMissionEntity.ACK_STATUS_QUEUED -> {
        val msgId = ackMessageId
        if (!msgId.isNullOrBlank() &&
          emergency.originMessageId.isNotBlank() &&
          emergency.originDeviceId.isNotBlank()
        ) {
          ResponderAckStatus.Queued(
            ackMessageId = msgId,
            targetMessageId = emergency.originMessageId,
            targetOriginDeviceId = emergency.originDeviceId,
          )
        } else {
          ResponderAckStatus.SkippedMissingOrigin(
            ackReason.ifBlank { "Missing origin metadata for ACK record" },
          )
        }
      }
      VolunteerMissionEntity.ACK_STATUS_SKIPPED_MISSING_ORIGIN ->
        ResponderAckStatus.SkippedMissingOrigin(
          ackReason.ifBlank { "Origin message or device identity unavailable" },
        )
      else ->
        ResponderAckStatus.SkippedUnverified(
          ackReason.ifBlank { "No verified responder authority credential" },
        )
    }
  return VolunteerMission(
    emergency = emergency,
    responderDeviceId = responderDeviceId,
    missionStatus = parsedStatus,
    acceptedAtEpochMs = acceptedAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    isVerifiedAuthority = isVerifiedAuthority,
    ackStatus = parsedAckStatus,
    statusUpdateMessageId = statusUpdateMessageId,
  )
}
