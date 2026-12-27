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

  companion object {
    private const val TEST_DB_NAME = "meshrescue-migration-test.db"
  }
}
