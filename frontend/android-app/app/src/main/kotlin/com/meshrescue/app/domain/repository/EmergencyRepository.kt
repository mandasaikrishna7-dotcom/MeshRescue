package com.meshrescue.app.domain.repository

import com.meshrescue.app.domain.model.CitizenEmergencyTracking
import com.meshrescue.app.domain.model.EmergencyRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

interface EmergencyRepository {
  fun observeAllRequests(): Flow<List<EmergencyRequest>>

  fun observeResponseTracking(): Flow<Map<String, CitizenEmergencyTracking>> = flowOf(emptyMap())

  fun observeResponseTrackingForRequest(emergencyRequestId: String): Flow<CitizenEmergencyTracking?> = flowOf(null)

  suspend fun getResponseTrackingForRequest(emergencyRequestId: String): CitizenEmergencyTracking? = null

  suspend fun getRequestById(id: String): EmergencyRequest?

  suspend fun saveRequest(request: EmergencyRequest): Result<Unit>

  suspend fun updateRequest(request: EmergencyRequest): Result<Unit>

  suspend fun deleteRequest(id: String): Result<Unit>
}
