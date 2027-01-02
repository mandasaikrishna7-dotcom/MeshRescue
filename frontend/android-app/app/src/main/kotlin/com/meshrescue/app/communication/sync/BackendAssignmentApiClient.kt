package com.meshrescue.app.communication.sync

import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

sealed interface BackendAssignmentFetchResult {
  data class Success(
    val assignments: List<BackendAssignmentResponseDto>,
  ) : BackendAssignmentFetchResult

  data class AuthRequired(val httpStatus: Int, val message: String) : BackendAssignmentFetchResult

  data class TransientError(val httpStatus: Int?, val message: String) : BackendAssignmentFetchResult
}

sealed interface BackendAssignmentRespondResult {
  data class Success(
    val assignment: BackendAssignmentResponseDto,
  ) : BackendAssignmentRespondResult

  data class AuthRequired(val httpStatus: Int, val message: String) : BackendAssignmentRespondResult

  data class ConflictOrInvalid(val httpStatus: Int, val message: String) : BackendAssignmentRespondResult

  data class TransientError(val httpStatus: Int?, val message: String) : BackendAssignmentRespondResult
}

interface BackendAssignmentApiClient {
  suspend fun fetchMyAssignments(bearerToken: String): BackendAssignmentFetchResult

  suspend fun respondToAssignment(
    assignmentId: String,
    request: BackendVolunteerRespondRequestDto,
    bearerToken: String,
  ): BackendAssignmentRespondResult

  suspend fun updateAvailability(
    request: BackendVolunteerAvailabilityRequestDto,
    bearerToken: String,
  ): Boolean
}

class HttpBackendAssignmentApiClient(
  private val baseUrlProvider: () -> String?,
  private val connectTimeoutMs: Int = HttpBackendSyncApiClient.DEFAULT_CONNECT_TIMEOUT_MS,
  private val readTimeoutMs: Int = HttpBackendSyncApiClient.DEFAULT_READ_TIMEOUT_MS,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BackendAssignmentApiClient {

  private val json =
    Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

  override suspend fun fetchMyAssignments(bearerToken: String): BackendAssignmentFetchResult =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider())
        ?: return@withContext BackendAssignmentFetchResult.TransientError(null, "BACKEND_URL_UNCONFIGURED")
      if (bearerToken.isBlank()) {
        return@withContext BackendAssignmentFetchResult.AuthRequired(401, "AUTH_TOKEN_MISSING")
      }
      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl/api/v1/assignments/me").toURL()
        connection =
          (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doInput = true
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $bearerToken")
          }
        val status = connection.responseCode
        val body = readBodySafely(connection, status)
        when (status) {
          in 200..299 -> {
            val list = json.decodeFromString(ListSerializer(BackendAssignmentResponseDto.serializer()), body)
            BackendAssignmentFetchResult.Success(list)
          }
          401, 403 -> BackendAssignmentFetchResult.AuthRequired(status, "HTTP_$status")
          else -> BackendAssignmentFetchResult.TransientError(status, "HTTP_$status")
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: SocketTimeoutException) {
        BackendAssignmentFetchResult.TransientError(null, "NETWORK_TIMEOUT")
      } catch (_: IOException) {
        BackendAssignmentFetchResult.TransientError(null, "NETWORK_IO_ERROR")
      } catch (_: Exception) {
        BackendAssignmentFetchResult.TransientError(null, "CLIENT_ERROR")
      } finally {
        connection?.disconnect()
      }
    }

  override suspend fun respondToAssignment(
    assignmentId: String,
    request: BackendVolunteerRespondRequestDto,
    bearerToken: String,
  ): BackendAssignmentRespondResult =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider())
        ?: return@withContext BackendAssignmentRespondResult.TransientError(null, "BACKEND_URL_UNCONFIGURED")
      if (bearerToken.isBlank()) {
        return@withContext BackendAssignmentRespondResult.AuthRequired(401, "AUTH_TOKEN_MISSING")
      }
      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl/api/v1/assignments/$assignmentId/respond").toURL()
        connection =
          (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doInput = true
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $bearerToken")
          }
        val payload = json.encodeToString(BackendVolunteerRespondRequestDto.serializer(), request)
        connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        val body = readBodySafely(connection, status)
        when (status) {
          in 200..299 -> {
            val dto = json.decodeFromString(BackendAssignmentResponseDto.serializer(), body)
            BackendAssignmentRespondResult.Success(dto)
          }
          401, 403 -> BackendAssignmentRespondResult.AuthRequired(status, "HTTP_$status")
          400, 404, 409, 422 ->
            BackendAssignmentRespondResult.ConflictOrInvalid(
              status,
              parseErrorMessage(body) ?: "HTTP_$status",
            )
          else -> BackendAssignmentRespondResult.TransientError(status, "HTTP_$status")
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: SocketTimeoutException) {
        BackendAssignmentRespondResult.TransientError(null, "NETWORK_TIMEOUT")
      } catch (_: IOException) {
        BackendAssignmentRespondResult.TransientError(null, "NETWORK_IO_ERROR")
      } catch (_: Exception) {
        BackendAssignmentRespondResult.TransientError(null, "CLIENT_ERROR")
      } finally {
        connection?.disconnect()
      }
    }

  override suspend fun updateAvailability(
    request: BackendVolunteerAvailabilityRequestDto,
    bearerToken: String,
  ): Boolean =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider()) ?: return@withContext false
      if (bearerToken.isBlank()) return@withContext false
      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl/api/v1/volunteers/me/availability").toURL()
        connection =
          (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doInput = true
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $bearerToken")
          }
        val payload = json.encodeToString(BackendVolunteerAvailabilityRequestDto.serializer(), request)
        connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        connection.responseCode in 200..299
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: Exception) {
        false
      } finally {
        connection?.disconnect()
      }
    }

  private fun parseErrorMessage(body: String): String? =
    try {
      json.decodeFromString(BackendApiErrorDto.serializer(), body).message?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
      null
    }

  private fun readBodySafely(connection: HttpURLConnection, statusCode: Int): String {
    val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
    if (stream == null) return ""
    return stream.bufferedReader(Charsets.UTF_8).use { reader ->
      val chars = CharArray(MAX_BODY_CHARS)
      val read = reader.read(chars)
      if (read > 0) String(chars, 0, read) else ""
    }
  }

  private fun normalizeBaseUrl(raw: String?): String? {
    val trimmed = raw?.trim()?.trimEnd('/')
    if (trimmed.isNullOrBlank()) return null
    val parsed = try { URI.create(trimmed) } catch (_: Exception) { return null }
    val scheme = parsed.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (parsed.host.isNullOrBlank()) return null
    return trimmed
  }

  companion object {
    private const val MAX_BODY_CHARS = 8_192
  }
}
