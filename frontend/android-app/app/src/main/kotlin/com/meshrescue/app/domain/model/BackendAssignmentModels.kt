package com.meshrescue.app.domain.model

enum class BackendAssignmentStatus(val label: String) {
  ASSIGNED("Assigned"),
  ACCEPTED("Accepted"),
  REJECTED("Rejected"),
  EN_ROUTE("En Route"),
  ARRIVED("Arrived"),
  RESOLVED("Resolved"),
  CANCELLED("Cancelled");

  fun isActive(): Boolean =
    this == ASSIGNED || this == ACCEPTED || this == EN_ROUTE || this == ARRIVED

  fun canVolunteerTransitionTo(target: BackendAssignmentStatus): Boolean =
    when (this) {
      ASSIGNED -> target == ACCEPTED || target == REJECTED
      ACCEPTED -> target == EN_ROUTE || target == ARRIVED || target == RESOLVED
      EN_ROUTE -> target == ARRIVED || target == RESOLVED
      ARRIVED -> target == RESOLVED
      REJECTED, RESOLVED, CANCELLED -> false
    }

  companion object {
    fun fromNameOrNull(raw: String?): BackendAssignmentStatus? =
      enumValues<BackendAssignmentStatus>().firstOrNull { it.name == raw }
  }
}

data class BackendAssignedEmergency(
  val assignmentId: String,
  val emergencyId: String,
  val originMessageId: String,
  val originDeviceId: String,
  val category: String,
  val severity: String,
  val affectedPeople: Int,
  val locationNote: String,
  val details: String,
  val emergencyStatus: String,
  val assignmentStatus: BackendAssignmentStatus,
  val notes: String? = null,
  val rejectionReason: String? = null,
  val assignedAtIso: String,
  val updatedAtIso: String,
  val pendingSyncCount: Int = 0,
)
