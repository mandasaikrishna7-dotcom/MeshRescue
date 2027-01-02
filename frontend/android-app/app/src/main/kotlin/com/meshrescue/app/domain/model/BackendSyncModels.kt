package com.meshrescue.app.domain.model

enum class BackendSyncState(val label: String) {
  NOT_SYNCED("Not synced"),
  PENDING("Upload queued"),
  SYNCING("Synchronizing"),
  SYNCED_TO_GATEWAY("Synced to gateway"),
  RETRY_PENDING("Retry scheduled"),
  PERMANENT_FAILURE("Sync failed"),
}

data class BackendSyncRecord(
  val emergencyRequestId: String,
  val originMessageId: String,
  val originDeviceId: String,
  val syncState: BackendSyncState,
  val retryCount: Int = 0,
  val nextRetryAtEpochMs: Long = 0L,
  val lastAttemptAtEpochMs: Long? = null,
  val lastHttpStatus: Int? = null,
  val lastErrorSummary: String? = null,
  val serverReceiptId: String? = null,
  val serverEmergencyId: String? = null,
  val syncedAtEpochMs: Long? = null,
  val updatedAtEpochMs: Long = 0L,
  val assignmentStatus: String? = null,
  val assignedVolunteerLabel: String? = null,
  val assignmentUpdatedAtEpochMs: Long? = null,
)
