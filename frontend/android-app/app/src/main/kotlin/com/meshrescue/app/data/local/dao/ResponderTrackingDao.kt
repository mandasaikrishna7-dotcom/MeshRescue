package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.meshrescue.app.data.local.entity.ResponderTrackingEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ResponderTrackingDao {
  @Query("SELECT * FROM emergency_response_tracking ORDER BY received_at_epoch_ms DESC")
  fun observeAll(): Flow<List<ResponderTrackingEntity>>

  @Query("SELECT * FROM emergency_response_tracking WHERE emergency_request_id = :emergencyRequestId LIMIT 1")
  fun observeByEmergencyId(emergencyRequestId: String): Flow<ResponderTrackingEntity?>

  @Query("SELECT * FROM emergency_response_tracking WHERE emergency_request_id = :emergencyRequestId LIMIT 1")
  suspend fun getByEmergencyId(emergencyRequestId: String): ResponderTrackingEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(entity: ResponderTrackingEntity)
}
