package com.meshrescue.app.data.local.database

import androidx.room.RoomDatabase
import androidx.room.withTransaction

interface DatabaseTransactionRunner {
  suspend fun <T> runInTransaction(block: suspend () -> T): T
}

class RoomTransactionRunner(
  private val database: RoomDatabase,
) : DatabaseTransactionRunner {
  override suspend fun <T> runInTransaction(block: suspend () -> T): T =
    database.withTransaction { block() }
}
