package com.meshrescue.app.communication.sync

import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

sealed interface BackendSyncApiResult {
  data class Accepted(
    val response: BackendEmergencySyncResponseDto,
    val httpStatus: Int,
  ) : BackendSyncApiResult

  data class Duplicate(
    val response: BackendEmergencySyncResponseDto,
    val httpStatus: Int,
  ) : BackendSyncApiResult

  data class Conflict(
    val httpStatus: Int,
    val summary: String,
    val parsedResponse: BackendEmergencySyncResponseDto? = null,
  ) : BackendSyncApiResult

  data class AuthRequired(
    val httpStatus: Int,
    val summary: String,
  ) : BackendSyncApiResult

  data class RateLimited(
    val httpStatus: Int = 429,
    val retryAfterSeconds: Long? = null,
    val summary: String,
  ) : BackendSyncApiResult

  data class TransientFailure(
    val httpStatus: Int?,
    val summary: String,
  ) : BackendSyncApiResult

  data class PermanentRejected(
    val httpStatus: Int,
    val summary: String,
  ) : BackendSyncApiResult
}

sealed interface BackendSyncStatusResult {
  data class Found(
    val response: BackendSyncStatusResponseDto,
    val httpStatus: Int,
  ) : BackendSyncStatusResult

  data object NotFound : BackendSyncStatusResult

  data class AuthRequired(
    val httpStatus: Int,
    val summary: String,
  ) : BackendSyncStatusResult

  data class Error(
    val httpStatus: Int?,
    val summary: String,
  ) : BackendSyncStatusResult
}

interface BackendSyncApiClient {
  suspend fun synchronizeEmergency(
    request: BackendEmergencySyncRequestDto,
    bearerToken: String,
  ): BackendSyncApiResult

  suspend fun getSyncStatus(
    originMessageId: String,
    bearerToken: String,
  ): BackendSyncStatusResult
}

/**
 * HTTP client targeting `backend/rescue-api` (`/api/v1/sync/emergencies` and
 * `/api/v1/sync/status/{messageId}`). Never logs emergency details, locations, or bearer tokens.
 */
class HttpBackendSyncApiClient(
  private val baseUrlProvider: () -> String?,
  private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
  private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BackendSyncApiClient {

  private val json =
    Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

  override suspend fun synchronizeEmergency(
    request: BackendEmergencySyncRequestDto,
    bearerToken: String,
  ): BackendSyncApiResult =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider())
        ?: return@withContext BackendSyncApiResult.TransientFailure(
          httpStatus = null,
          summary = "BACKEND_URL_UNCONFIGURED",
        )
      if (bearerToken.isBlank()) {
        return@withContext BackendSyncApiResult.AuthRequired(
          httpStatus = 401,
          summary = "AUTH_TOKEN_MISSING",
        )
      }

      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl/api/v1/sync/emergencies").toURL()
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

        val payloadJson = json.encodeToString(BackendEmergencySyncRequestDto.serializer(), request)
        connection.outputStream.use { out ->
          out.write(payloadJson.toByteArray(Charsets.UTF_8))
        }

        val statusCode = connection.responseCode
        val bodyText = readBodySafely(connection, statusCode)
        mapPostResponse(statusCode, bodyText, connection.getHeaderField("Retry-After"))
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: SocketTimeoutException) {
        BackendSyncApiResult.TransientFailure(httpStatus = null, summary = "NETWORK_TIMEOUT")
      } catch (_: IOException) {
        BackendSyncApiResult.TransientFailure(httpStatus = null, summary = "NETWORK_IO_ERROR")
      } catch (_: Exception) {
        BackendSyncApiResult.TransientFailure(httpStatus = null, summary = "CLIENT_REQUEST_ERROR")
      } finally {
        connection?.disconnect()
      }
    }

  override suspend fun getSyncStatus(
    originMessageId: String,
    bearerToken: String,
  ): BackendSyncStatusResult =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider())
        ?: return@withContext BackendSyncStatusResult.Error(null, "BACKEND_URL_UNCONFIGURED")
      if (bearerToken.isBlank()) {
        return@withContext BackendSyncStatusResult.AuthRequired(401, "AUTH_TOKEN_MISSING")
      }

      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl/api/v1/sync/status/$originMessageId").toURL()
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

        val statusCode = connection.responseCode
        val bodyText = readBodySafely(connection, statusCode)
        when (statusCode) {
          in 200..299 -> {
            val dto = json.decodeFromString(BackendSyncStatusResponseDto.serializer(), bodyText)
            BackendSyncStatusResult.Found(dto, statusCode)
          }
          401, 403 -> BackendSyncStatusResult.AuthRequired(statusCode, "AUTH_REQUIRED")
          404 -> BackendSyncStatusResult.NotFound
          429 -> BackendSyncStatusResult.Error(429, "RATE_LIMITED")
          in 500..599 -> BackendSyncStatusResult.Error(statusCode, "SERVER_ERROR_$statusCode")
          else -> BackendSyncStatusResult.Error(statusCode, "HTTP_$statusCode")
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: SocketTimeoutException) {
        BackendSyncStatusResult.Error(null, "NETWORK_TIMEOUT")
      } catch (_: IOException) {
        BackendSyncStatusResult.Error(null, "NETWORK_IO_ERROR")
      } catch (_: Exception) {
        BackendSyncStatusResult.Error(null, "CLIENT_REQUEST_ERROR")
      } finally {
        connection?.disconnect()
      }
    }

  private fun mapPostResponse(
    statusCode: Int,
    bodyText: String,
    retryAfterHeader: String?,
  ): BackendSyncApiResult =
    when (statusCode) {
      in 200..299 -> {
        val parsed =
          try {
            json.decodeFromString(BackendEmergencySyncResponseDto.serializer(), bodyText)
          } catch (_: Exception) {
            null
          }
        when {
          parsed == null ->
            BackendSyncApiResult.TransientFailure(statusCode, "MALFORMED_SUCCESS_RESPONSE")
          parsed.outcome.equals("DUPLICATE", ignoreCase = true) ->
            BackendSyncApiResult.Duplicate(parsed, statusCode)
          parsed.outcome.equals("REJECTED", ignoreCase = true) ->
            BackendSyncApiResult.PermanentRejected(statusCode, "SYNC_REJECTED")
          else ->
            BackendSyncApiResult.Accepted(parsed, statusCode)
        }
      }
      401, 403 ->
        BackendSyncApiResult.AuthRequired(
          httpStatus = statusCode,
          summary = if (statusCode == 401) "HTTP_401_UNAUTHORIZED" else "HTTP_403_FORBIDDEN",
        )
      409 -> {
        val parsed =
          try {
            json.decodeFromString(BackendEmergencySyncResponseDto.serializer(), bodyText)
          } catch (_: Exception) {
            null
          }
        if (parsed != null && parsed.outcome.equals("DUPLICATE", ignoreCase = true)) {
          BackendSyncApiResult.Duplicate(parsed, statusCode)
        } else {
          BackendSyncApiResult.Conflict(
            httpStatus = 409,
            summary = "HTTP_409_CONFLICT",
            parsedResponse = parsed,
          )
        }
      }
      429 ->
        BackendSyncApiResult.RateLimited(
          httpStatus = 429,
          retryAfterSeconds = retryAfterHeader?.trim()?.toLongOrNull()?.coerceAtLeast(1L),
          summary = "HTTP_429_RATE_LIMITED",
        )
      400, 404, 422 ->
        BackendSyncApiResult.PermanentRejected(
          httpStatus = statusCode,
          summary = "HTTP_${statusCode}_PERMANENT_REJECTION",
        )
      in 500..599 ->
        BackendSyncApiResult.TransientFailure(
          httpStatus = statusCode,
          summary = "HTTP_${statusCode}_SERVER_ERROR",
        )
      in 400..499 ->
        BackendSyncApiResult.PermanentRejected(
          httpStatus = statusCode,
          summary = "HTTP_${statusCode}_CLIENT_ERROR",
        )
      else ->
        BackendSyncApiResult.TransientFailure(
          httpStatus = statusCode,
          summary = "HTTP_${statusCode}_UNEXPECTED",
        )
    }

  private fun readBodySafely(
    connection: HttpURLConnection,
    statusCode: Int,
  ): String {
    val stream =
      if (statusCode in 200..299) {
        connection.inputStream
      } else {
        connection.errorStream
      } ?: return ""
    return stream.bufferedReader(Charsets.UTF_8).use { reader ->
      val chars = CharArray(MAX_ERROR_BODY_CHARS)
      val read = reader.read(chars)
      if (read > 0) String(chars, 0, read) else ""
    }
  }

  private fun normalizeBaseUrl(raw: String?): String? {
    val trimmed = raw?.trim()?.trimEnd('/')
    if (trimmed.isNullOrBlank()) return null
    val parsed =
      try {
        URI.create(trimmed)
      } catch (_: Exception) {
        return null
      }
    val scheme = parsed.scheme?.lowercase() ?: return null
    if (scheme != "https" && scheme != "http") return null
    if (parsed.host.isNullOrBlank()) return null
    return trimmed
  }

  companion object {
    const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
    const val DEFAULT_READ_TIMEOUT_MS = 15_000
    private const val MAX_ERROR_BODY_CHARS = 8_192
  }
}
