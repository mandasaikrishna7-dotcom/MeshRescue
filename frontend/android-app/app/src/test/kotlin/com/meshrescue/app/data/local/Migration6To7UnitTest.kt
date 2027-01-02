package com.meshrescue.app.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Migration6To7UnitTest {
  @Test
  fun migration6To7_executesAssignmentColumnsAndTablesStatements() {
    assertEquals(6, MeshRescueDatabase.MIGRATION_6_7.startVersion)
    assertEquals(7, MeshRescueDatabase.MIGRATION_6_7.endVersion)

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
          "getVersion" -> 6
          else -> defaultReturn(method.returnType)
        }
      } as SupportSQLiteDatabase

    MeshRescueDatabase.MIGRATION_6_7.migrate(recordingDb)

    val joined = executedSql.joinToString("\n")
    assertTrue(joined.contains("ALTER TABLE `backend_sync_records` ADD COLUMN `assignment_status` TEXT"))
    assertTrue(joined.contains("ALTER TABLE `backend_sync_records` ADD COLUMN `assigned_volunteer_label` TEXT"))
    assertTrue(
      joined.contains("ALTER TABLE `backend_sync_records` ADD COLUMN `assignment_updated_at_epoch_ms` INTEGER"),
    )
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `backend_assignments`"))
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `pending_volunteer_responses`"))
    assertTrue(joined.contains("index_backend_assignments_emergency_id"))
    assertTrue(joined.contains("index_pending_vol_resp_state_retry"))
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
