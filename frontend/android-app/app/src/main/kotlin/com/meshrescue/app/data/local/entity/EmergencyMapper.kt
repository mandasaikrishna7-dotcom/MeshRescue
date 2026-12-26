package com.meshrescue.app.data.local.entity

import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus

fun EmergencyEntity.toDomain(): EmergencyRequest =
  EmergencyRequest(
    id = id,
    category = parseEnumOrDefault(category, EmergencyCategory.OTHER),
    severity = parseEnumOrDefault(severity, EmergencySeverity.HIGH),
    affectedPeople = affectedPeople.coerceAtLeast(1),
    locationNote = locationNote,
    details = details,
    status = parseEnumOrDefault(status, EmergencyStatus.SAVED_LOCALLY),
    createdAtEpochMs = createdAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
  )

fun EmergencyRequest.toEntity(): EmergencyEntity =
  EmergencyEntity(
    id = id,
    category = category.name,
    severity = severity.name,
    affectedPeople = affectedPeople.coerceAtLeast(1),
    locationNote = locationNote,
    details = details,
    status = status.name,
    createdAtEpochMs = createdAtEpochMs,
    updatedAtEpochMs = updatedAtEpochMs,
  )

private inline fun <reified T : Enum<T>> parseEnumOrDefault(
  raw: String,
  default: T,
): T = enumValues<T>().firstOrNull { it.name == raw } ?: default
