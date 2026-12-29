package com.meshrescue.app.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Migration4To5UnitTest {
  @Test
  fun migration4To5_executesEmergencyResponseTrackingTableAndIndexStatements() {
    assertEquals(4, MeshRescueDatabase.MIGRATION_4_5.startVersion)
    assertEquals(5, MeshRescueDatabase.MIGRATION_4_5.endVersion)

    val executedSql = mutableListOf<String>()
    val recordingDb =
      Proxy.newProxyInstance(
        SupportSQLiteDatabase::class.java.classLoader,
        arrayOf(SupportSQLiteDatabase::class.java),
      ) { _, method, args ->
        when (method.name) {
          "execSQL" -> {
            executedSql.add(args!![0] as String)
            Unit
          }
          "query" -> emptyCursor()
          "isOpen" -> true
          "getVersion" -> 4
          else -> defaultReturn(method.returnType)
        }
      } as SupportSQLiteDatabase

    MeshRescueDatabase.MIGRATION_4_5.migrate(recordingDb)

    val joined = executedSql.joinToString("\n")
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `emergency_response_tracking`"))
    assertTrue(joined.contains("`emergency_request_id` TEXT NOT NULL"))
    assertTrue(joined.contains("`responder_device_id` TEXT NOT NULL"))
    assertTrue(joined.contains("`verified_authority_state` TEXT NOT NULL"))
    assertTrue(joined.contains("`response_status` TEXT NOT NULL"))
    assertTrue(joined.contains("`received_at_epoch_ms` INTEGER NOT NULL"))
    assertTrue(joined.contains("`status_update_message_id` TEXT NOT NULL"))
    assertTrue(joined.contains("`sequence_number` INTEGER NOT NULL"))
    assertTrue(joined.contains("`status_updated_at_epoch_ms` INTEGER NOT NULL"))
    assertTrue(joined.contains("index_emergency_response_tracking_responder_device_id"))
    assertTrue(joined.contains("index_emergency_response_tracking_status_update_message_id"))
    assertTrue(joined.contains("index_emergency_response_tracking_response_status"))
  }

  private fun emptyCursor(): Cursor =
    Proxy.newProxyInstance(
      Cursor::class.java.classLoader,
      arrayOf(Cursor::class.java),
    ) { _, method, _ -> defaultReturn(method.returnType) } as Cursor

  private fun defaultReturn(returnType: Class<*>): Any? =
    when (returnType) {
      Boolean::class.javaPrimitiveType -> false
      Int::class.javaPrimitiveType -> 0
      Long::class.javaPrimitiveType -> 0L
      Void.TYPE -> Unit
      else -> null
    }
}
