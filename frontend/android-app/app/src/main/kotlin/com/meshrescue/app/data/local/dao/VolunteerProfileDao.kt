package com.meshrescue.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.meshrescue.app.data.local.entity.VolunteerProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface VolunteerProfileDao {
  @Query("SELECT * FROM volunteer_profile WHERE profile_id = :profileId LIMIT 1")
  fun observeProfile(profileId: String = VolunteerProfileEntity.DEFAULT_PROFILE_ID): Flow<VolunteerProfileEntity?>

  @Query("SELECT * FROM volunteer_profile WHERE profile_id = :profileId LIMIT 1")
  suspend fun getProfile(profileId: String = VolunteerProfileEntity.DEFAULT_PROFILE_ID): VolunteerProfileEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(entity: VolunteerProfileEntity)
}
