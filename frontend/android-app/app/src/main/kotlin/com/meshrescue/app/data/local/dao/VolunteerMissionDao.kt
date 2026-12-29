package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.meshrescue.app.data.local.entity.VolunteerMissionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface VolunteerMissionDao {
  @Query("SELECT * FROM volunteer_missions ORDER BY updated_at_epoch_ms DESC")
  fun observeAll(): Flow<List<VolunteerMissionEntity>>

  @Query("SELECT * FROM volunteer_missions WHERE correlation_request_id = :correlationRequestId LIMIT 1")
  suspend fun getByRequestId(correlationRequestId: String): VolunteerMissionEntity?

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertIfAbsent(entity: VolunteerMissionEntity): Long

  @Update
  suspend fun update(entity: VolunteerMissionEntity): Int
}
