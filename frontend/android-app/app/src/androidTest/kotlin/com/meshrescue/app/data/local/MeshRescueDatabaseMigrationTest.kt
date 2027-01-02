package com.meshrescue.app.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MeshRescueDatabaseMigrationTest {
  @get:Rule
  val helper =
    MigrationTestHelper(
      InstrumentationRegistry.getInstrumentation(),
      MeshRescueDatabase::class.java,
      emptyList(),
      FrameworkSQLiteOpenHelperFactory(),
    )

  @Test
  fun migrate1To2_preservesExistingEmergencyRequestsAndCreatesMeshTables() {
    helper.createDatabase(TEST_DB_NAME, 1).apply {
      execSQL(
        """
        INSERT INTO emergency_requests (
          id, category, severity, affected_people, location_note, details, status, created_at_epoch_ms, updated_at_epoch_ms
        ) VALUES (
          'req-v1', 'RESCUE', 'CRITICAL', 4, 'Dock 7', 'Flooded street', 'SAVED_LOCALLY', 1000, 1000
        )
        """.trimIndent(),
      )
      close()
    }

    val migratedDb = helper.runMigrationsAndValidate(TEST_DB_NAME, 2, true, MeshRescueDatabase.MIGRATION_1_2)

    migratedDb.query(
      "SELECT id, origin_device_id, inbound_trust_state, mesh_delivery_state, hop_count, sync_sequence FROM emergency_requests WHERE id = 'req-v1'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("req-v1", cursor.getString(0))
      assertEquals("", cursor.getString(1))
      assertEquals("LOCAL_ORIGIN", cursor.getString(2))
      assertEquals("NOT_QUEUED", cursor.getString(3))
      assertEquals(0, cursor.getInt(4))
      assertEquals(0L, cursor.getLong(5))
    }

    migratedDb.close()
  }

  @Test
  fun migrate2To3_preservesExistingRecordsDefaultsOriginMessageIdAndCreatesVolunteerProfile() {
    helper.createDatabase(TEST_DB_NAME_V2_V3, 2).apply {
      execSQL(
        """
        INSERT INTO emergency_requests (
          id, category, severity, affected_people, location_note, details, status,
          created_at_epoch_ms, updated_at_epoch_ms, origin_device_id, inbound_trust_state,
          mesh_delivery_state, hop_count, sync_sequence
        ) VALUES (
          'req-v2', 'MEDICAL', 'CRITICAL', 2, 'Harbor Clinic', 'Need insulin', 'SAVED_LOCALLY',
          2000, 2000, 'device-abc', 'LOCAL_ORIGIN', 'QUEUED_FOR_RELAY', 0, 1
        )
        """.trimIndent(),
      )
      execSQL(
        """
        INSERT INTO seen_messages (
          message_id, first_seen_at_epoch_ms, remaining_ttl_at_seen_seconds, last_checkpoint_wall_ms
        ) VALUES ('msg-v2', 2000, 3600, 2000)
        """.trimIndent(),
      )
      close()
    }

    val migratedDb =
      helper.runMigrationsAndValidate(
        TEST_DB_NAME_V2_V3,
        3,
        true,
        MeshRescueDatabase.MIGRATION_2_3,
      )

    migratedDb.query(
      "SELECT id, origin_device_id, origin_message_id, mesh_delivery_state FROM emergency_requests WHERE id = 'req-v2'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("req-v2", cursor.getString(0))
      assertEquals("device-abc", cursor.getString(1))
      assertEquals("", cursor.getString(2))
      assertEquals("QUEUED_FOR_RELAY", cursor.getString(3))
    }

    migratedDb.query("SELECT message_id FROM seen_messages WHERE message_id = 'msg-v2'").use { cursor ->
      assertEquals(1, cursor.count)
    }

    migratedDb.execSQL(
      """
      INSERT INTO volunteer_profile (profile_id, is_available, capabilities_serialized, updated_at_epoch_ms)
      VALUES ('local_volunteer', 1, 'First Aid & Triage', 5000)
      """.trimIndent(),
    )
    migratedDb.query(
      "SELECT is_available, capabilities_serialized, updated_at_epoch_ms FROM volunteer_profile WHERE profile_id = 'local_volunteer'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals(1, cursor.getInt(0))
      assertEquals("First Aid & Triage", cursor.getString(1))
      assertEquals(5000L, cursor.getLong(2))
    }

    migratedDb.close()
  }

  @Test
  fun migrate3To4_preservesExistingDataAndCreatesVolunteerMissions() {
    helper.createDatabase(TEST_DB_NAME_V3_V4, 3).apply {
      execSQL(
        """
        INSERT INTO emergency_requests (
          id, category, severity, affected_people, location_note, details, status,
          created_at_epoch_ms, updated_at_epoch_ms, origin_device_id, origin_message_id,
          inbound_trust_state, mesh_delivery_state, hop_count, sync_sequence
        ) VALUES (
          'req-v3', 'RESCUE', 'CRITICAL', 3, 'Pier 4', 'Roof rescue', 'SAVED_LOCALLY',
          3000, 3000, 'citizen-dev', '019404a0-0000-7000-8000-000000000001',
          'MESH_RECEIVED_UNVERIFIED', 'NOT_QUEUED', 1, 1
        )
        """.trimIndent(),
      )
      execSQL(
        """
        INSERT INTO volunteer_profile (profile_id, is_available, capabilities_serialized, updated_at_epoch_ms)
        VALUES ('local_volunteer', 1, 'Search & Rescue', 3500)
        """.trimIndent(),
      )
      close()
    }

    val migratedDb =
      helper.runMigrationsAndValidate(
        TEST_DB_NAME_V3_V4,
        4,
        true,
        MeshRescueDatabase.MIGRATION_3_4,
      )

    migratedDb.query(
      "SELECT id, origin_device_id, origin_message_id FROM emergency_requests WHERE id = 'req-v3'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("req-v3", cursor.getString(0))
      assertEquals("citizen-dev", cursor.getString(1))
      assertEquals("019404a0-0000-7000-8000-000000000001", cursor.getString(2))
    }

    migratedDb.execSQL(
      """
      INSERT INTO volunteer_missions (
        correlation_request_id, responder_device_id, mission_status, accepted_at_epoch_ms,
        updated_at_epoch_ms, is_verified_authority, ack_status, ack_reason, ack_message_id,
        status_update_message_id
      ) VALUES (
        'req-v3', 'volunteer-dev', 'ACKNOWLEDGED', 4000, 4000, 1, 'QUEUED', '', 'ack-1', 'status-1'
      )
      """.trimIndent(),
    )
    migratedDb.query(
      "SELECT responder_device_id, mission_status, is_verified_authority, ack_status FROM volunteer_missions WHERE correlation_request_id = 'req-v3'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("volunteer-dev", cursor.getString(0))
      assertEquals("ACKNOWLEDGED", cursor.getString(1))
      assertEquals(1, cursor.getInt(2))
      assertEquals("QUEUED", cursor.getString(3))
    }

    migratedDb.close()
  }

  @Test
  fun migrate4To5_preservesExistingDataAndCreatesResponderTracking() {
    helper.createDatabase(TEST_DB_NAME_V4_V5, 4).apply {
      execSQL(
        """
        INSERT INTO emergency_requests (
          id, category, severity, affected_people, location_note, details, status,
          created_at_epoch_ms, updated_at_epoch_ms, origin_device_id, origin_message_id,
          inbound_trust_state, mesh_delivery_state, hop_count, sync_sequence
        ) VALUES (
          'req-v4', 'MEDICAL', 'CRITICAL', 2, 'North Dock', 'Need responder', 'SAVED_LOCALLY',
          4000, 4000, 'citizen-dev', '019404a0-0000-7000-8000-000000000002',
          'LOCAL_ORIGIN', 'QUEUED_FOR_RELAY', 0, 1
        )
        """.trimIndent(),
      )
      close()
    }

    val migratedDb =
      helper.runMigrationsAndValidate(
        TEST_DB_NAME_V4_V5,
        5,
        true,
        MeshRescueDatabase.MIGRATION_4_5,
      )

    migratedDb.query(
      "SELECT id, origin_device_id, origin_message_id FROM emergency_requests WHERE id = 'req-v4'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("req-v4", cursor.getString(0))
      assertEquals("citizen-dev", cursor.getString(1))
      assertEquals("019404a0-0000-7000-8000-000000000002", cursor.getString(2))
    }

    migratedDb.execSQL(
      """
      INSERT INTO emergency_response_tracking (
        emergency_request_id, responder_device_id, verified_authority_state,
        response_status, received_at_epoch_ms, status_update_message_id,
        sequence_number, status_updated_at_epoch_ms
      ) VALUES (
        'req-v4', 'volunteer-dev', 'MESH_RECEIVED_VERIFIED_RESPONDER',
        'ACKNOWLEDGED', 4500, 'status-v5-1', 2, 4400
      )
      """.trimIndent(),
    )
    migratedDb.query(
      "SELECT responder_device_id, verified_authority_state, response_status, received_at_epoch_ms, status_update_message_id FROM emergency_response_tracking WHERE emergency_request_id = 'req-v4'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("volunteer-dev", cursor.getString(0))
      assertEquals("MESH_RECEIVED_VERIFIED_RESPONDER", cursor.getString(1))
      assertEquals("ACKNOWLEDGED", cursor.getString(2))
      assertEquals(4500L, cursor.getLong(3))
      assertEquals("status-v5-1", cursor.getString(4))
    }

    migratedDb.close()
  }

  @Test
  fun migrate5To6_preservesExistingDataAndCreatesBackendSyncRecords() {
    helper.createDatabase(TEST_DB_NAME_V5_V6, 5).apply {
      execSQL(
        """
        INSERT INTO emergency_requests (
          id, category, severity, affected_people, location_note, details, status,
          created_at_epoch_ms, updated_at_epoch_ms, origin_device_id, origin_message_id,
          inbound_trust_state, mesh_delivery_state, hop_count, sync_sequence
        ) VALUES (
          'req-v5', 'RESCUE', 'CRITICAL', 2, 'Harbor Gate', 'Need boat', 'SAVED_LOCALLY',
          5000, 5000, 'citizen-dev', '019404a0-0000-7000-8000-000000000003',
          'LOCAL_ORIGIN', 'QUEUED_FOR_RELAY', 0, 1
        )
        """.trimIndent(),
      )
      close()
    }

    val migratedDb =
      helper.runMigrationsAndValidate(
        TEST_DB_NAME_V5_V6,
        6,
        true,
        MeshRescueDatabase.MIGRATION_5_6,
      )

    migratedDb.query(
      "SELECT id, mesh_delivery_state FROM emergency_requests WHERE id = 'req-v5'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("req-v5", cursor.getString(0))
      assertEquals("QUEUED_FOR_RELAY", cursor.getString(1))
    }

    migratedDb.execSQL(
      """
      INSERT INTO backend_sync_records (
        emergency_request_id, origin_message_id, origin_device_id, sync_state,
        retry_count, next_retry_at_epoch_ms, last_attempt_at_epoch_ms, last_http_status,
        last_error_summary, server_receipt_id, server_emergency_id, synced_at_epoch_ms,
        updated_at_epoch_ms
      ) VALUES (
        'req-v5', '019404a0-0000-7000-8000-000000000003', 'citizen-dev', 'PENDING',
        0, 0, NULL, NULL, NULL, NULL, NULL, NULL, 5000
      )
      """.trimIndent(),
    )
    migratedDb.query(
      "SELECT sync_state, retry_count FROM backend_sync_records WHERE emergency_request_id = 'req-v5'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("PENDING", cursor.getString(0))
      assertEquals(0, cursor.getInt(1))
    }

    migratedDb.close()
  }

  @Test
  fun migrate6To7_preservesSyncRecordsAndAddsAssignmentTables() {
    helper.createDatabase(TEST_DB_NAME_V6_V7, 6).apply {
      execSQL(
        """
        INSERT INTO backend_sync_records (
          emergency_request_id, origin_message_id, origin_device_id, sync_state,
          retry_count, next_retry_at_epoch_ms, last_attempt_at_epoch_ms, last_http_status,
          last_error_summary, server_receipt_id, server_emergency_id, synced_at_epoch_ms,
          updated_at_epoch_ms
        ) VALUES (
          'req-v6', '019404a0-0000-7000-8000-000000000004', 'citizen-dev', 'SYNCED_TO_GATEWAY',
          0, 0, 6000, 201, NULL, 'srv-v6', 'emg-v6', 6000, 6000
        )
        """.trimIndent(),
      )
      close()
    }

    val migratedDb =
      helper.runMigrationsAndValidate(
        TEST_DB_NAME_V6_V7,
        7,
        true,
        MeshRescueDatabase.MIGRATION_6_7,
      )

    migratedDb.query(
      "SELECT sync_state, assignment_status, assigned_volunteer_label, assignment_updated_at_epoch_ms FROM backend_sync_records WHERE emergency_request_id = 'req-v6'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("SYNCED_TO_GATEWAY", cursor.getString(0))
      assertEquals(true, cursor.isNull(1))
      assertEquals(true, cursor.isNull(2))
      assertEquals(true, cursor.isNull(3))
    }

    migratedDb.execSQL(
      """
      INSERT INTO backend_assignments (
        assignment_id, emergency_id, origin_message_id, origin_device_id, category, severity,
        affected_people, location_note, details, emergency_status, assignment_status,
        notes, rejection_reason, assigned_at_iso, updated_at_iso, synced_at_epoch_ms
      ) VALUES (
        'asgn-v7', 'emg-v6', '019404a0-0000-7000-8000-000000000004', 'citizen-dev', 'RESCUE',
        'CRITICAL', 2, 'Harbor Gate', 'Need boat', 'ACKNOWLEDGED', 'ASSIGNED',
        'Dispatching unit', NULL, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', 7000
      )
      """.trimIndent(),
    )
    migratedDb.execSQL(
      """
      INSERT INTO pending_volunteer_responses (
        client_event_id, assignment_id, target_status, note, occurred_at_iso, sync_state,
        retry_count, next_retry_at_epoch_ms, last_error, created_at_epoch_ms
      ) VALUES (
        'evt-v7', 'asgn-v7', 'ACCEPTED', 'On my way', '2026-01-01T00:01:00Z', 'PENDING',
        0, 0, NULL, 7000
      )
      """.trimIndent(),
    )

    migratedDb.query(
      "SELECT assignment_status FROM backend_assignments WHERE assignment_id = 'asgn-v7'",
    ).use { cursor ->
      assertEquals(1, cursor.count)
      cursor.moveToFirst()
      assertEquals("ASSIGNED", cursor.getString(0))
    }

    migratedDb.close()
  }

  companion object {
    private const val TEST_DB_NAME = "meshrescue-migration-test.db"
    private const val TEST_DB_NAME_V2_V3 = "meshrescue-migration-v2-v3-test.db"
    private const val TEST_DB_NAME_V3_V4 = "meshrescue-migration-v3-v4-test.db"
    private const val TEST_DB_NAME_V4_V5 = "meshrescue-migration-v4-v5-test.db"
    private const val TEST_DB_NAME_V5_V6 = "meshrescue-migration-v5-v6-test.db"
    private const val TEST_DB_NAME_V6_V7 = "meshrescue-migration-v6-v7-test.db"
  }
}
