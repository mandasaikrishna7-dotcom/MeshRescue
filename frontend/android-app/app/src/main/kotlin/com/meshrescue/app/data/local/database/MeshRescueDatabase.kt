package com.meshrescue.app.data.local.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.entity.EmergencyEntity

@Database(
  entities = [EmergencyEntity::class],
  version = 1,
  exportSchema = true,
)
abstract class MeshRescueDatabase : RoomDatabase() {
  abstract fun emergencyDao(): EmergencyDao

  companion object {
    const val DATABASE_NAME = "meshrescue.db"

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
              ).build()
              .also { created -> instance = created }
        }
  }
}
