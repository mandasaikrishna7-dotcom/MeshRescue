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

sealed interface BackendAuthApiResult {
  data class Success(
    val response: BackendAuthTokenResponseDto,
  ) : BackendAuthApiResult

  data class InvalidCredentials(
    val httpStatus: Int = 401,
    val message: String,
  ) : BackendAuthApiResult

  data class Conflict(
    val httpStatus: Int = 409,
    val message: String,
  ) : BackendAuthApiResult

  data class ValidationError(
    val httpStatus: Int = 400,
    val message: String,
  ) : BackendAuthApiResult

  data class NetworkError(
    val message: String,
  ) : BackendAuthApiResult

  data class ServerError(
    val httpStatus: Int?,
    val message: String,
  ) : BackendAuthApiResult
}

sealed interface BackendHealthCheckResult {
  data class Healthy(
    val response: BackendHealthResponseDto,
  ) : BackendHealthCheckResult

  data class Unavailable(
    val message: String,
    val httpStatus: Int? = null,
  ) : BackendHealthCheckResult
}

interface BackendAuthApiClient {
  suspend fun login(
    email: String,
    password: String,
  ): BackendAuthApiResult

  suspend fun registerCitizen(
    email: String,
    password: String,
  ): BackendAuthApiResult

  suspend fun checkHealth(): BackendHealthCheckResult
}

/**
 * HTTP client for `/api/v1/auth/login`, `/api/v1/auth/register`, and `/api/v1/health`.
 * Never logs passwords, credentials, or issued JWTs.
 */
class HttpBackendAuthApiClient(
  private val baseUrlProvider: () -> String?,
  private val connectTimeoutMs: Int = HttpBackendSyncApiClient.DEFAULT_CONNECT_TIMEOUT_MS,
  private val readTimeoutMs: Int = HttpBackendSyncApiClient.DEFAULT_READ_TIMEOUT_MS,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BackendAuthApiClient {

  private val json =
    Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

  override suspend fun login(
    email: String,
    password: String,
  ): BackendAuthApiResult =
    executeAuthPost(
      path = "/api/v1/auth/login",
      request = BackendAuthCredentialsRequestDto(email = email.trim(), password = password),
    )

  override suspend fun registerCitizen(
    email: String,
    password: String,
  ): BackendAuthApiResult =
    executeAuthPost(
      path = "/api/v1/auth/register",
      request = BackendAuthCredentialsRequestDto(email = email.trim(), password = password),
    )

  override suspend fun checkHealth(): BackendHealthCheckResult =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider())
        ?: return@withContext BackendHealthCheckResult.Unavailable(
          message = "Backend URL is not configured",
        )

      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl/api/v1/health").toURL()
        connection =
          (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doInput = true
            useCaches = false
            setRequestProperty("Accept", "application/json")
          }
        val statusCode = connection.responseCode
        val body = readBodySafely(connection, statusCode)
        if (statusCode in 200..299) {
          val dto = json.decodeFromString(BackendHealthResponseDto.serializer(), body)
          BackendHealthCheckResult.Healthy(dto)
        } else {
          BackendHealthCheckResult.Unavailable(
            message = parseErrorMessage(body) ?: "Health check returned HTTP $statusCode",
            httpStatus = statusCode,
          )
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: SocketTimeoutException) {
        BackendHealthCheckResult.Unavailable("Backend health check timed out")
      } catch (_: IOException) {
        BackendHealthCheckResult.Unavailable("Unable to reach backend gateway")
      } catch (_: Exception) {
        BackendHealthCheckResult.Unavailable("Unexpected error checking backend health")
      } finally {
        connection?.disconnect()
      }
    }

  private suspend fun executeAuthPost(
    path: String,
    request: BackendAuthCredentialsRequestDto,
  ): BackendAuthApiResult =
    withContext(ioDispatcher) {
      val baseUrl = normalizeBaseUrl(baseUrlProvider())
        ?: return@withContext BackendAuthApiResult.NetworkError(
          message = "Backend URL is not configured",
        )

      var connection: HttpURLConnection? = null
      try {
        val url = URI.create("$baseUrl$path").toURL()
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
          }

        val payload = json.encodeToString(BackendAuthCredentialsRequestDto.serializer(), request)
        connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

        val statusCode = connection.responseCode
        val body = readBodySafely(connection, statusCode)
        when (statusCode) {
          in 200..299 -> {
            val dto = json.decodeFromString(BackendAuthTokenResponseDto.serializer(), body)
            BackendAuthApiResult.Success(dto)
          }
          401 ->
            BackendAuthApiResult.InvalidCredentials(
              httpStatus = 401,
              message = parseErrorMessage(body) ?: "Invalid email or password",
            )
          409 ->
            BackendAuthApiResult.Conflict(
              httpStatus = 409,
              message = parseErrorMessage(body) ?: "An account with this email already exists",
            )
          400, 422 ->
            BackendAuthApiResult.ValidationError(
              httpStatus = statusCode,
              message = parseErrorMessage(body) ?: "Invalid email or password requirements",
            )
          else ->
            BackendAuthApiResult.ServerError(
              httpStatus = statusCode,
              message = parseErrorMessage(body) ?: "Authentication service error (HTTP $statusCode)",
            )
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (_: SocketTimeoutException) {
        BackendAuthApiResult.NetworkError("Connection timed out reaching backend gateway")
      } catch (_: IOException) {
        BackendAuthApiResult.NetworkError("Network error reaching backend gateway")
      } catch (_: Exception) {
        BackendAuthApiResult.ServerError(null, "Unexpected authentication client failure")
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
      val chars = CharArray(MAX_BODY_CHARS)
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
    private const val MAX_BODY_CHARS = 8_192
  }
}
