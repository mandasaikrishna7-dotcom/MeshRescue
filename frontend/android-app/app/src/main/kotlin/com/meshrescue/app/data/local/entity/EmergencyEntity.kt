package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "emergency_requests")
data class EmergencyEntity(
  @PrimaryKey
  @ColumnInfo(name = "id")
  val id: String,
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
  @ColumnInfo(name = "status")
  val status: String,
  @ColumnInfo(name = "created_at_epoch_ms")
  val createdAtEpochMs: Long,
  @ColumnInfo(name = "updated_at_epoch_ms")
  val updatedAtEpochMs: Long,
)
