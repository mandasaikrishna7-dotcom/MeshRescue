package com.meshrescue.app.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Migration5To6UnitTest {
  @Test
  fun migration5To6_executesBackendSyncRecordsTableAndIndexStatements() {
    assertEquals(5, MeshRescueDatabase.MIGRATION_5_6.startVersion)
    assertEquals(6, MeshRescueDatabase.MIGRATION_5_6.endVersion)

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
          "getVersion" -> 5
          else -> defaultReturn(method.returnType)
        }
      } as SupportSQLiteDatabase

    MeshRescueDatabase.MIGRATION_5_6.migrate(recordingDb)

    val joined = executedSql.joinToString("\n")
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `backend_sync_records`"))
    assertTrue(joined.contains("`emergency_request_id` TEXT NOT NULL"))
    assertTrue(joined.contains("`origin_message_id` TEXT NOT NULL"))
    assertTrue(joined.contains("`origin_device_id` TEXT NOT NULL"))
    assertTrue(joined.contains("`sync_state` TEXT NOT NULL"))
    assertTrue(joined.contains("`retry_count` INTEGER NOT NULL"))
    assertTrue(joined.contains("`next_retry_at_epoch_ms` INTEGER NOT NULL"))
    assertTrue(joined.contains("index_backend_sync_origin_msg_device"))
    assertTrue(joined.contains("index_backend_sync_state_next_retry"))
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
