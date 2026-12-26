package com.meshrescue.app.data.repository

import com.meshrescue.app.data.local.dao.EmergencyDao
import com.meshrescue.app.data.local.entity.toDomain
import com.meshrescue.app.data.local.entity.toEntity
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.repository.EmergencyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class RoomEmergencyRepository(
  private val emergencyDao: EmergencyDao,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : EmergencyRepository {

  override fun observeAllRequests(): Flow<List<EmergencyRequest>> =
    emergencyDao
      .observeAll()
      .map { entities -> entities.map { it.toDomain() } }
      .flowOn(ioDispatcher)

  override suspend fun getRequestById(id: String): EmergencyRequest? =
    withContext(ioDispatcher) {
      emergencyDao.getById(id)?.toDomain()
    }

  override suspend fun saveRequest(request: EmergencyRequest): Result<Unit> =
    runDatabaseWrite {
      emergencyDao.insert(request.toEntity())
    }

  override suspend fun updateRequest(request: EmergencyRequest): Result<Unit> =
    runDatabaseWrite {
      val updatedRows = emergencyDao.update(request.toEntity())
      if (updatedRows == 0) {
        throw NoSuchElementException("Emergency request not found: ${request.id}")
      }
    }

  override suspend fun deleteRequest(id: String): Result<Unit> =
    runDatabaseWrite {
      val deletedRows = emergencyDao.deleteById(id)
      if (deletedRows == 0) {
        throw NoSuchElementException("Emergency request not found: $id")
      }
    }

  private suspend inline fun runDatabaseWrite(crossinline block: suspend () -> Unit): Result<Unit> =
    withContext(ioDispatcher) {
      try {
        block()
        Result.success(Unit)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Result.failure(e)
      }
    }
}
