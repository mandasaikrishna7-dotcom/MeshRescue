package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.meshrescue.app.domain.model.BackendSyncRecord
import com.meshrescue.app.domain.model.BackendSyncState

@Entity(
  tableName = "backend_sync_records",
  indices = [
    Index(
      name = "index_backend_sync_origin_msg_device",
      value = ["origin_message_id", "origin_device_id"],
      unique = true,
    ),
    Index(
      name = "index_backend_sync_state_next_retry",
      value = ["sync_state", "next_retry_at_epoch_ms"],
    ),
  ],
)
data class BackendSyncEntity(
  @PrimaryKey
  @ColumnInfo(name = "emergency_request_id")
  val emergencyRequestId: String,
  @ColumnInfo(name = "origin_message_id")
  val originMessageId: String,
  @ColumnInfo(name = "origin_device_id")
  val originDeviceId: String,
  @ColumnInfo(name = "sync_state")
  val syncState: String,
  @ColumnInfo(name = "retry_count")
  val retryCount: Int = 0,
  @ColumnInfo(name = "next_retry_at_epoch_ms")
  val nextRetryAtEpochMs: Long = 0L,
  @ColumnInfo(name = "last_attempt_at_epoch_ms")
  val lastAttemptAtEpochMs: Long? = null,
  @ColumnInfo(name = "last_http_status")
  val lastHttpStatus: Int? = null,
  @ColumnInfo(name = "last_error_summary")
  val lastErrorSummary: String? = null,
  @ColumnInfo(name = "server_receipt_id")
  val serverReceiptId: String? = null,
  @ColumnInfo(name = "server_emergency_id")
  val serverEmergencyId: String? = null,
  @ColumnInfo(name = "synced_at_epoch_ms")
  val syncedAtEpochMs: Long? = null,
  @ColumnInfo(name = "updated_at_epoch_ms")
  val updatedAtEpochMs: Long,
  @ColumnInfo(name = "assignment_status")
  val assignmentStatus: String? = null,
  @ColumnInfo(name = "assigned_volunteer_label")
  val assignedVolunteerLabel: String? = null,
  @ColumnInfo(name = "assignment_updated_at_epoch_ms")
  val assignmentUpdatedAtEpochMs: Long? = null,
)

fun BackendSyncEntity.toDomain(): BackendSyncRecord =
  BackendSyncRecord(
    emergencyRequestId = emergencyRequestId,
    originMessageId = originMessageId,
    originDeviceId = originDeviceId,
    syncState =
      enumValues<BackendSyncState>().firstOrNull { it.name == syncState }
        ?: BackendSyncState.NOT_SYNCED,
    retryCount = retryCount.coerceAtLeast(0),
    nextRetryAtEpochMs = nextRetryAtEpochMs,
    lastAttemptAtEpochMs = lastAttemptAtEpochMs,
    lastHttpStatus = lastHttpStatus,
    lastErrorSummary = lastErrorSummary,
    serverReceiptId = serverReceiptId,
    serverEmergencyId = serverEmergencyId,
    syncedAtEpochMs = syncedAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    assignmentStatus = assignmentStatus,
    assignedVolunteerLabel = assignedVolunteerLabel,
    assignmentUpdatedAtEpochMs = assignmentUpdatedAtEpochMs,
  )

fun BackendSyncRecord.toEntity(): BackendSyncEntity =
  BackendSyncEntity(
    emergencyRequestId = emergencyRequestId,
    originMessageId = originMessageId,
    originDeviceId = originDeviceId,
    syncState = syncState.name,
    retryCount = retryCount.coerceAtLeast(0),
    nextRetryAtEpochMs = nextRetryAtEpochMs,
    lastAttemptAtEpochMs = lastAttemptAtEpochMs,
    lastHttpStatus = lastHttpStatus,
    lastErrorSummary = lastErrorSummary,
    serverReceiptId = serverReceiptId,
    serverEmergencyId = serverEmergencyId,
    syncedAtEpochMs = syncedAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
    assignmentStatus = assignmentStatus,
    assignedVolunteerLabel = assignedVolunteerLabel,
    assignmentUpdatedAtEpochMs = assignmentUpdatedAtEpochMs,
  )
