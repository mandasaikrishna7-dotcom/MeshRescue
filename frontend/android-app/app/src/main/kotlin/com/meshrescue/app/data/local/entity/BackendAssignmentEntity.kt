package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.meshrescue.app.domain.model.BackendAssignedEmergency
import com.meshrescue.app.domain.model.BackendAssignmentStatus

@Entity(
  tableName = "backend_assignments",
  indices = [
    Index(name = "index_backend_assignments_emergency_id", value = ["emergency_id"]),
    Index(name = "index_backend_assignments_status", value = ["assignment_status"]),
  ],
)
data class BackendAssignmentEntity(
  @PrimaryKey
  @ColumnInfo(name = "assignment_id")
  val assignmentId: String,
  @ColumnInfo(name = "emergency_id")
  val emergencyId: String,
  @ColumnInfo(name = "origin_message_id")
  val originMessageId: String,
  @ColumnInfo(name = "origin_device_id")
  val originDeviceId: String,
  @ColumnInfo(name = "category")
  val category: String,
  @ColumnInfo(name = "severity")
  val severity: String,
  @ColumnInfo(name = "affected_people")
  val affectedPeople: Int,
  @ColumnInfo(name = "location_note")
  val locationNote: String,
  @ColumnInfo(name = "details")
  val details: String,
  @ColumnInfo(name = "emergency_status")
  val emergencyStatus: String,
  @ColumnInfo(name = "assignment_status")
  val assignmentStatus: String,
  @ColumnInfo(name = "notes")
  val notes: String? = null,
  @ColumnInfo(name = "rejection_reason")
  val rejectionReason: String? = null,
  @ColumnInfo(name = "assigned_at_iso")
  val assignedAtIso: String,
  @ColumnInfo(name = "updated_at_iso")
  val updatedAtIso: String,
  @ColumnInfo(name = "synced_at_epoch_ms")
  val syncedAtEpochMs: Long,
)

@Entity(
  tableName = "pending_volunteer_responses",
  indices = [
    Index(name = "index_pending_vol_resp_assignment", value = ["assignment_id"]),
    Index(name = "index_pending_vol_resp_state_retry", value = ["sync_state", "next_retry_at_epoch_ms"]),
  ],
)
data class PendingAssignmentResponseEntity(
  @PrimaryKey
  @ColumnInfo(name = "client_event_id")
  val clientEventId: String,
  @ColumnInfo(name = "assignment_id")
  val assignmentId: String,
  @ColumnInfo(name = "target_status")
  val targetStatus: String,
  @ColumnInfo(name = "note")
  val note: String? = null,
  @ColumnInfo(name = "occurred_at_iso")
  val occurredAtIso: String,
  @ColumnInfo(name = "sync_state")
  val syncState: String,
  @ColumnInfo(name = "retry_count")
  val retryCount: Int = 0,
  @ColumnInfo(name = "next_retry_at_epoch_ms")
  val nextRetryAtEpochMs: Long = 0L,
  @ColumnInfo(name = "last_error")
  val lastError: String? = null,
  @ColumnInfo(name = "created_at_epoch_ms")
  val createdAtEpochMs: Long,
) {
  companion object {
    const val STATE_PENDING = "PENDING"
    const val STATE_RETRY_PENDING = "RETRY_PENDING"
    const val STATE_SYNCED = "SYNCED"
    const val STATE_PERMANENT_FAILURE = "PERMANENT_FAILURE"
  }
}

fun BackendAssignmentEntity.toDomain(pendingSyncCount: Int = 0): BackendAssignedEmergency =
  BackendAssignedEmergency(
    assignmentId = assignmentId,
    emergencyId = emergencyId,
    originMessageId = originMessageId,
    originDeviceId = originDeviceId,
    category = category,
    severity = severity,
    affectedPeople = affectedPeople,
    locationNote = locationNote,
    details = details,
    emergencyStatus = emergencyStatus,
    assignmentStatus =
      BackendAssignmentStatus.fromNameOrNull(assignmentStatus) ?: BackendAssignmentStatus.ASSIGNED,
    notes = notes,
    rejectionReason = rejectionReason,
    assignedAtIso = assignedAtIso,
    updatedAtIso = updatedAtIso,
    pendingSyncCount = pendingSyncCount,
  )
