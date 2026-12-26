package com.meshrescue.app.domain.repository

import com.meshrescue.app.domain.model.EmergencyRequest
import kotlinx.coroutines.flow.Flow

interface EmergencyRepository {
  fun observeAllRequests(): Flow<List<EmergencyRequest>>

  suspend fun getRequestById(id: String): EmergencyRequest?

  suspend fun saveRequest(request: EmergencyRequest): Result<Unit>

  suspend fun updateRequest(request: EmergencyRequest): Result<Unit>

  suspend fun deleteRequest(id: String): Result<Unit>
}
