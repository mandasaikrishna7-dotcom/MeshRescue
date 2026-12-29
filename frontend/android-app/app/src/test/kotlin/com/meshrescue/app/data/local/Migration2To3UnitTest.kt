package com.meshrescue.app.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Migration2To3UnitTest {
  @Test
  fun migration2To3_executesAlterIndexAndVolunteerProfileCreateStatements() {
    assertEquals(2, MeshRescueDatabase.MIGRATION_2_3.startVersion)
    assertEquals(3, MeshRescueDatabase.MIGRATION_2_3.endVersion)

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
          "getVersion" -> 2
          else -> defaultReturn(method.returnType)
        }
      } as SupportSQLiteDatabase

    MeshRescueDatabase.MIGRATION_2_3.migrate(recordingDb)

    val joined = executedSql.joinToString("\n")
    assertTrue(joined.contains("ALTER TABLE emergency_requests ADD COLUMN origin_message_id TEXT NOT NULL DEFAULT ''"))
    assertTrue(joined.contains("index_emergency_requests_origin_message_id"))
    assertTrue(joined.contains("index_emergency_requests_origin_device_id"))
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `volunteer_profile`"))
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
