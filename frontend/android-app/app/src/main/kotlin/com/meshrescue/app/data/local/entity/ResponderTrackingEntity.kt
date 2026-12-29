package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.ResponderResponseStatus

@Entity(
  tableName = "emergency_response_tracking",
  indices = [
    Index(value = ["responder_device_id"]),
    Index(value = ["status_update_message_id"]),
    Index(value = ["response_status"]),
  ],
)
data class ResponderTrackingEntity(
  @PrimaryKey
  @ColumnInfo(name = "emergency_request_id")
  val emergencyRequestId: String,
  @ColumnInfo(name = "responder_device_id")
  val responderDeviceId: String,
  @ColumnInfo(name = "verified_authority_state")
  val verifiedAuthorityState: String,
  @ColumnInfo(name = "response_status")
  val responseStatus: String,
  @ColumnInfo(name = "received_at_epoch_ms")
  val receivedAtEpochMs: Long,
  @ColumnInfo(name = "status_update_message_id")
  val statusUpdateMessageId: String,
  @ColumnInfo(name = "sequence_number")
  val sequenceNumber: Long,
  @ColumnInfo(name = "status_updated_at_epoch_ms")
  val statusUpdatedAtEpochMs: Long,
)

fun ResponderTrackingEntity.toDomain(): CitizenEmergencyTracking =
  CitizenEmergencyTracking(
    emergencyRequestId = emergencyRequestId,
    responderDeviceId = responderDeviceId,
    verifiedAuthorityState =
      enumValues<InboundTrustState>().firstOrNull { it.name == verifiedAuthorityState }
        ?: InboundTrustState.MESH_RECEIVED_UNVERIFIED,
    responseStatus =
      enumValues<ResponderResponseStatus>().firstOrNull { it.name == responseStatus }
        ?: ResponderResponseStatus.RECEIVED_BY_RESPONDER,
    receivedAtEpochMs = receivedAtEpochMs,
    statusUpdateMessageId = statusUpdateMessageId,
    sequenceNumber = sequenceNumber,
    statusUpdatedAtEpochMs = statusUpdatedAtEpochMs,
  )

fun CitizenEmergencyTracking.toEntity(): ResponderTrackingEntity =
  ResponderTrackingEntity(
    emergencyRequestId = emergencyRequestId,
    responderDeviceId = responderDeviceId,
    verifiedAuthorityState = verifiedAuthorityState.name,
    responseStatus = responseStatus.name,
    receivedAtEpochMs = receivedAtEpochMs,
    statusUpdateMessageId = statusUpdateMessageId,
    sequenceNumber = sequenceNumber,
    statusUpdatedAtEpochMs = statusUpdatedAtEpochMs,
  )
