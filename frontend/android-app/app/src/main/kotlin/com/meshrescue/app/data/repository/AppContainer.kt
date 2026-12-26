package com.meshrescue.app.data.repository

import android.content.Context
import com.meshrescue.app.data.local.database.MeshRescueDatabase
import com.meshrescue.app.domain.repository.EmergencyRepository

class AppContainer(context: Context) {
  private val database: MeshRescueDatabase by lazy {
    MeshRescueDatabase.getInstance(context)
  }

  val emergencyRepository: EmergencyRepository by lazy {
    RoomEmergencyRepository(database.emergencyDao())
  }

  val sessionStateRepository: SessionStateRepository by lazy {
    InMemorySessionStateRepository()
  }
}
