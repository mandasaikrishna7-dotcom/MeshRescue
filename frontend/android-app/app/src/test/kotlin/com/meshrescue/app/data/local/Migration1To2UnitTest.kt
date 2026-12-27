package com.meshrescue.app.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Migration1To2UnitTest {
  @Test
  fun migration1To2_executesAllExpectedAlterAndCreateStatements() {
    assertEquals(1, MeshRescueDatabase.MIGRATION_1_2.startVersion)
    assertEquals(2, MeshRescueDatabase.MIGRATION_1_2.endVersion)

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
          "getVersion" -> 1
          else -> defaultReturn(method.returnType)
        }
      } as SupportSQLiteDatabase

    MeshRescueDatabase.MIGRATION_1_2.migrate(recordingDb)

    val joined = executedSql.joinToString("\n")
    assertTrue(joined.contains("ALTER TABLE emergency_requests ADD COLUMN origin_device_id"))
    assertTrue(joined.contains("ALTER TABLE emergency_requests ADD COLUMN inbound_trust_state"))
    assertTrue(joined.contains("ALTER TABLE emergency_requests ADD COLUMN mesh_delivery_state"))
    assertTrue(joined.contains("ALTER TABLE emergency_requests ADD COLUMN hop_count"))
    assertTrue(joined.contains("ALTER TABLE emergency_requests ADD COLUMN sync_sequence"))
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `mesh_outbox`"))
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `seen_messages`"))
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `delivery_acks`"))
    assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS `peer_relays`"))
    assertTrue(joined.contains("index_mesh_outbox_state_priority_created"))
    assertTrue(joined.contains("index_delivery_acks_unique_tuple"))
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
