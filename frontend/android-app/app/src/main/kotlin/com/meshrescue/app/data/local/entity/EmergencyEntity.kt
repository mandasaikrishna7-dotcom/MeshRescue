package com.meshrescue.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
  tableName = "emergency_requests",
  indices = [
    Index(value = ["origin_message_id"]),
    Index(value = ["origin_device_id"]),
  ],
)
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
  @ColumnInfo(name = "origin_device_id", defaultValue = "")
  val originDeviceId: String = "",
  @ColumnInfo(name = "origin_message_id", defaultValue = "")
  val originMessageId: String = "",
  @ColumnInfo(name = "inbound_trust_state", defaultValue = "LOCAL_ORIGIN")
  val inboundTrustState: String = "LOCAL_ORIGIN",
  @ColumnInfo(name = "mesh_delivery_state", defaultValue = "NOT_QUEUED")
  val meshDeliveryState: String = "NOT_QUEUED",
  @ColumnInfo(name = "hop_count", defaultValue = "0")
  val hopCount: Int = 0,
  @ColumnInfo(name = "sync_sequence", defaultValue = "0")
  val syncSequence: Long = 0L,
)
