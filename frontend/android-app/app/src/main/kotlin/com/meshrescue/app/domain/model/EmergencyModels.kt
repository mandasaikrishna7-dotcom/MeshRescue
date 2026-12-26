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

data class EmergencyDraft(
  val id: String,
  val category: EmergencyCategory,
  val severity: EmergencySeverity,
  val affectedPeople: Int,
  val locationNote: String,
  val details: String,
  val createdTimeLabel: String,
)
