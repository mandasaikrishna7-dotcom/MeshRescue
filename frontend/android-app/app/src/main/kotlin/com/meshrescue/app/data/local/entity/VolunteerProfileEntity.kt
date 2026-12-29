package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.meshrescue.app.domain.model.VolunteerProfile

@Entity(tableName = "volunteer_profile")
data class VolunteerProfileEntity(
  @PrimaryKey
  @ColumnInfo(name = "profile_id")
  val profileId: String = DEFAULT_PROFILE_ID,
  @ColumnInfo(name = "is_available")
  val isAvailable: Boolean = false,
  @ColumnInfo(name = "capabilities_serialized")
  val capabilitiesSerialized: String = "",
  @ColumnInfo(name = "updated_at_epoch_ms")
  val updatedAtEpochMs: Long = 0L,
) {
  companion object {
    const val DEFAULT_PROFILE_ID = "local_volunteer"
  }
}

fun VolunteerProfileEntity.toDomain(): VolunteerProfile =
  VolunteerProfile(
    isAvailable = isAvailable,
    capabilities = VolunteerCapabilityCodec.decode(capabilitiesSerialized),
    updatedAtEpochMs = updatedAtEpochMs.coerceAtLeast(0L),
  )

fun VolunteerProfile.toEntity(
  profileId: String = VolunteerProfileEntity.DEFAULT_PROFILE_ID,
): VolunteerProfileEntity =
  VolunteerProfileEntity(
    profileId = profileId,
    isAvailable = isAvailable,
    capabilitiesSerialized = VolunteerCapabilityCodec.encode(capabilities),
    updatedAtEpochMs = updatedAtEpochMs.coerceAtLeast(0L),
  )

internal object VolunteerCapabilityCodec {
  fun encode(capabilities: Set<String>): String =
    capabilities
      .asSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .sorted()
      .joinToString(separator = "\n") { item ->
        item.replace("%", "%25").replace("\n", "%0A").replace("\r", "%0D")
      }

  fun decode(raw: String): Set<String> =
    if (raw.isBlank()) {
      emptySet()
    } else {
      raw
        .split('\n')
        .asSequence()
        .map { line ->
          line.replace("%0D", "\r").replace("%0A", "\n").replace("%25", "%").trim()
        }
        .filter { it.isNotEmpty() }
        .toCollection(LinkedHashSet())
    }
}
