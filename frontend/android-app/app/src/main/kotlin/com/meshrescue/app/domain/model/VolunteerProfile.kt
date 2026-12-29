package com.meshrescue.app.domain.model

data class VolunteerProfile(
  val isAvailable: Boolean = false,
  val capabilities: Set<String> = DEFAULT_CAPABILITIES,
  val updatedAtEpochMs: Long = 0L,
) {
  companion object {
    val DEFAULT_CAPABILITIES: Set<String> = setOf("First Aid & Triage")
  }
}
