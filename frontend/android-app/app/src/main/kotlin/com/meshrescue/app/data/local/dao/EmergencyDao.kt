package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.meshrescue.app.data.local.entity.EmergencyEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface EmergencyDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(entity: EmergencyEntity)

  @Update
  suspend fun update(entity: EmergencyEntity): Int

  @Query("DELETE FROM emergency_requests WHERE id = :id")
  suspend fun deleteById(id: String): Int

  @Query("SELECT * FROM emergency_requests WHERE id = :id LIMIT 1")
  suspend fun getById(id: String): EmergencyEntity?

  @Query("SELECT * FROM emergency_requests ORDER BY created_at_epoch_ms DESC")
  fun observeAll(): Flow<List<EmergencyEntity>>
}
