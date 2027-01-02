package com.meshrescue.app.data.local.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.dao.BackendAssignmentDao
import com.meshrescue.app.data.local.dao.BackendSyncDao
import com.meshrescue.app.data.local.dao.DeliveryAckDao
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.dao.MeshOutboxDao
import com.meshrescue.app.data.local.dao.PeerRelayDao
import com.meshrescue.app.data.local.dao.ResponderTrackingDao
import com.meshrescue.app.data.local.dao.SeenMessageDao
import com.meshrescue.app.data.local.dao.VolunteerMissionDao
import com.meshrescue.app.data.local.dao.VolunteerProfileDao
import com.meshrescue.app.data.local.entity.BackendAssignmentEntity
import com.meshrescue.app.data.local.entity.BackendSyncEntity
import com.meshrescue.app.data.local.entity.DeliveryAckEntity
import com.meshrescue.app.data.local.entity.EmergencyEntity
import com.meshrescue.app.data.local.entity.MeshOutboxEntity
import com.meshrescue.app.data.local.entity.PeerRelayEntity
import com.meshrescue.app.data.local.entity.PendingAssignmentResponseEntity
import com.meshrescue.app.data.local.entity.ResponderTrackingEntity
import com.meshrescue.app.data.local.entity.SeenMessageEntity
import com.meshrescue.app.data.local.entity.VolunteerMissionEntity
import com.meshrescue.app.data.local.entity.VolunteerProfileEntity

@Database(
  entities = [
    EmergencyEntity::class,
    MeshOutboxEntity::class,
    SeenMessageEntity::class,
    DeliveryAckEntity::class,
    PeerRelayEntity::class,
    VolunteerProfileEntity::class,
    VolunteerMissionEntity::class,
    ResponderTrackingEntity::class,
    BackendSyncEntity::class,
    BackendAssignmentEntity::class,
    PendingAssignmentResponseEntity::class,
  ],
  version = 7,
  exportSchema = true,
)
abstract class MeshRescueDatabase : RoomDatabase() {
  abstract fun emergencyDao(): EmergencyDao

  abstract fun meshOutboxDao(): MeshOutboxDao

  abstract fun seenMessageDao(): SeenMessageDao

  abstract fun deliveryAckDao(): DeliveryAckDao

  abstract fun peerRelayDao(): PeerRelayDao

  abstract fun volunteerProfileDao(): VolunteerProfileDao

  abstract fun volunteerMissionDao(): VolunteerMissionDao

  abstract fun responderTrackingDao(): ResponderTrackingDao

  abstract fun backendSyncDao(): BackendSyncDao

  abstract fun backendAssignmentDao(): BackendAssignmentDao

  companion object {
    const val DATABASE_NAME = "meshrescue.db"

    val MIGRATION_1_2 =
      object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            "ALTER TABLE emergency_requests ADD COLUMN origin_device_id TEXT NOT NULL DEFAULT ''",
          )
          db.execSQL(
            "ALTER TABLE emergency_requests ADD COLUMN inbound_trust_state TEXT NOT NULL DEFAULT 'LOCAL_ORIGIN'",
          )
          db.execSQL(
            "ALTER TABLE emergency_requests ADD COLUMN mesh_delivery_state TEXT NOT NULL DEFAULT 'NOT_QUEUED'",
          )
          db.execSQL(
            "ALTER TABLE emergency_requests ADD COLUMN hop_count INTEGER NOT NULL DEFAULT 0",
          )
          db.execSQL(
            "ALTER TABLE emergency_requests ADD COLUMN sync_sequence INTEGER NOT NULL DEFAULT 0",
          )

          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `mesh_outbox` (
              `message_id` TEXT NOT NULL,
              `correlation_request_id` TEXT NOT NULL,
              `priority` INTEGER NOT NULL,
              `message_type` TEXT NOT NULL,
              `origin_packet_raw_bytes` BLOB NOT NULL,
              `hop_count` INTEGER NOT NULL,
              `max_hops` INTEGER NOT NULL,
              `initial_ttl_seconds` INTEGER NOT NULL,
              `remaining_ttl_seconds` INTEGER NOT NULL,
              `previous_hop_header_hash` BLOB NOT NULL,
              `relayer_device_id` TEXT NOT NULL,
              `relayer_public_key` BLOB NOT NULL,
              `hop_signature` BLOB NOT NULL,
              `created_at_epoch_ms` INTEGER NOT NULL,
              `received_elapsed_ms` INTEGER NOT NULL,
              `last_checkpoint_elapsed_ms` INTEGER NOT NULL,
              `last_checkpoint_wall_ms` INTEGER NOT NULL,
              `retry_count` INTEGER NOT NULL,
              `next_attempt_at_epoch_ms` INTEGER NOT NULL,
              `state` TEXT NOT NULL,
              PRIMARY KEY(`message_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_mesh_outbox_state_priority_created` ON `mesh_outbox` (`state`, `priority`, `created_at_epoch_ms`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_mesh_outbox_correlation_request_id` ON `mesh_outbox` (`correlation_request_id`)",
          )

          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `seen_messages` (
              `message_id` TEXT NOT NULL,
              `first_seen_at_epoch_ms` INTEGER NOT NULL,
              `remaining_ttl_at_seen_seconds` INTEGER NOT NULL,
              `last_checkpoint_wall_ms` INTEGER NOT NULL,
              PRIMARY KEY(`message_id`)
            )
            """.trimIndent(),
          )

          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `delivery_acks` (
              `ack_id` TEXT NOT NULL,
              `target_message_id` TEXT NOT NULL,
              `correlation_request_id` TEXT NOT NULL,
              `ack_type` TEXT NOT NULL,
              `ack_by_device_id` TEXT NOT NULL,
              `created_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`ack_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_delivery_acks_unique_tuple` ON `delivery_acks` (`target_message_id`, `ack_type`, `ack_by_device_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_delivery_acks_correlation_request_id` ON `delivery_acks` (`correlation_request_id`)",
          )

          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `peer_relays` (
              `message_id` TEXT NOT NULL,
              `peer_device_id` TEXT NOT NULL,
              `relayed_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`message_id`, `peer_device_id`)
            )
            """.trimIndent(),
          )
        }
      }

    val MIGRATION_2_3 =
      object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            "ALTER TABLE emergency_requests ADD COLUMN origin_message_id TEXT NOT NULL DEFAULT ''",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_emergency_requests_origin_message_id` ON `emergency_requests` (`origin_message_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_emergency_requests_origin_device_id` ON `emergency_requests` (`origin_device_id`)",
          )
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `volunteer_profile` (
              `profile_id` TEXT NOT NULL,
              `is_available` INTEGER NOT NULL,
              `capabilities_serialized` TEXT NOT NULL,
              `updated_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`profile_id`)
            )
            """.trimIndent(),
          )
        }
      }

    val MIGRATION_3_4 =
      object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `volunteer_missions` (
              `correlation_request_id` TEXT NOT NULL,
              `responder_device_id` TEXT NOT NULL,
              `mission_status` TEXT NOT NULL,
              `accepted_at_epoch_ms` INTEGER NOT NULL,
              `updated_at_epoch_ms` INTEGER NOT NULL,
              `is_verified_authority` INTEGER NOT NULL,
              `ack_status` TEXT NOT NULL,
              `ack_reason` TEXT NOT NULL,
              `ack_message_id` TEXT,
              `status_update_message_id` TEXT,
              PRIMARY KEY(`correlation_request_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_volunteer_missions_mission_status` ON `volunteer_missions` (`mission_status`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_volunteer_missions_responder_device_id` ON `volunteer_missions` (`responder_device_id`)",
          )
        }
      }

    val MIGRATION_4_5 =
      object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `emergency_response_tracking` (
              `emergency_request_id` TEXT NOT NULL,
              `responder_device_id` TEXT NOT NULL,
              `verified_authority_state` TEXT NOT NULL,
              `response_status` TEXT NOT NULL,
              `received_at_epoch_ms` INTEGER NOT NULL,
              `status_update_message_id` TEXT NOT NULL,
              `sequence_number` INTEGER NOT NULL,
              `status_updated_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`emergency_request_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_emergency_response_tracking_responder_device_id` ON `emergency_response_tracking` (`responder_device_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_emergency_response_tracking_status_update_message_id` ON `emergency_response_tracking` (`status_update_message_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_emergency_response_tracking_response_status` ON `emergency_response_tracking` (`response_status`)",
          )
        }
      }

    val MIGRATION_5_6 =
      object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `backend_sync_records` (
              `emergency_request_id` TEXT NOT NULL,
              `origin_message_id` TEXT NOT NULL,
              `origin_device_id` TEXT NOT NULL,
              `sync_state` TEXT NOT NULL,
              `retry_count` INTEGER NOT NULL,
              `next_retry_at_epoch_ms` INTEGER NOT NULL,
              `last_attempt_at_epoch_ms` INTEGER,
              `last_http_status` INTEGER,
              `last_error_summary` TEXT,
              `server_receipt_id` TEXT,
              `server_emergency_id` TEXT,
              `synced_at_epoch_ms` INTEGER,
              `updated_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`emergency_request_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_backend_sync_origin_msg_device` ON `backend_sync_records` (`origin_message_id`, `origin_device_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_backend_sync_state_next_retry` ON `backend_sync_records` (`sync_state`, `next_retry_at_epoch_ms`)",
          )
        }
      }

    val MIGRATION_6_7 =
      object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL("ALTER TABLE `backend_sync_records` ADD COLUMN `assignment_status` TEXT")
          db.execSQL("ALTER TABLE `backend_sync_records` ADD COLUMN `assigned_volunteer_label` TEXT")
          db.execSQL("ALTER TABLE `backend_sync_records` ADD COLUMN `assignment_updated_at_epoch_ms` INTEGER")
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `backend_assignments` (
              `assignment_id` TEXT NOT NULL,
              `emergency_id` TEXT NOT NULL,
              `origin_message_id` TEXT NOT NULL,
              `origin_device_id` TEXT NOT NULL,
              `category` TEXT NOT NULL,
              `severity` TEXT NOT NULL,
              `affected_people` INTEGER NOT NULL,
              `location_note` TEXT NOT NULL,
              `details` TEXT NOT NULL,
              `emergency_status` TEXT NOT NULL,
              `assignment_status` TEXT NOT NULL,
              `notes` TEXT,
              `rejection_reason` TEXT,
              `assigned_at_iso` TEXT NOT NULL,
              `updated_at_iso` TEXT NOT NULL,
              `synced_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`assignment_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_backend_assignments_emergency_id` ON `backend_assignments` (`emergency_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_backend_assignments_status` ON `backend_assignments` (`assignment_status`)",
          )
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `pending_volunteer_responses` (
              `client_event_id` TEXT NOT NULL,
              `assignment_id` TEXT NOT NULL,
              `target_status` TEXT NOT NULL,
              `note` TEXT,
              `occurred_at_iso` TEXT NOT NULL,
              `sync_state` TEXT NOT NULL,
              `retry_count` INTEGER NOT NULL,
              `next_retry_at_epoch_ms` INTEGER NOT NULL,
              `last_error` TEXT,
              `created_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`client_event_id`)
            )
            """.trimIndent(),
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_pending_vol_resp_assignment` ON `pending_volunteer_responses` (`assignment_id`)",
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_pending_vol_resp_state_retry` ON `pending_volunteer_responses` (`sync_state`, `next_retry_at_epoch_ms`)",
          )
        }
      }

    @Volatile
    private var instance: MeshRescueDatabase? = null

    fun getInstance(context: Context): MeshRescueDatabase =
      instance
        ?: synchronized(this) {
          instance
            ?: Room
              .databaseBuilder(
                context.applicationContext,
                MeshRescueDatabase::class.java,
                DATABASE_NAME,
              ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
              .build()
              .also { created -> instance = created }
        }
  }
}
