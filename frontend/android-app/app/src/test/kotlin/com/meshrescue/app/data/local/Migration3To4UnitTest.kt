package com.meshrescue.app.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Migration3To4UnitTest {
  @Test
  fun migration3To4_executesVolunteerMissionsTableAndIndexStatements() {
    assertEquals(3, MeshRescueDatabase.MIGRATION_3_4.startVersion)
    assertEquals(4, MeshRescueDatabase.MIGRATION_3_4.endVersion)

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
          "getVersion" -> 3
          else -> defaultReturn(method.returnType)
        }
      } as SupportSQLiteDatabase

    MeshRescueDatabase.MIGRATION_3_4.migrate(recordingDb)

    val joined = executedSql.joinToString("\n")
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `volunteer_missions`"))
    assertTrue(joined.contains("index_volunteer_missions_mission_status"))
    assertTrue(joined.contains("index_volunteer_missions_responder_device_id"))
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
