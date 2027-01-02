package com.meshrescue.app.communication.sync

import java.net.URI
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class BackendGatewayUiState(
  val baseUrl: String = "",
  val isAuthenticated: Boolean = false,
  val isTokenExpired: Boolean = false,
  val accountEmail: String? = null,
  val accountRole: String? = null,
  val healthSummary: String? = null,
  val isWorking: Boolean = false,
  val statusMessage: String? = null,
  val errorMessage: String? = null,
)

/**
 * Coordinates Android backend gateway URL configuration, user authentication via
 * `POST /api/v1/auth/login` or `/api/v1/auth/register`, Android Keystore JWT persistence,
 * and automatic resumption of queued offline SOS synchronization once authenticated.
 */
class BackendGatewayAuthManager(
  private val baseUrlStore: BackendBaseUrlStore,
  private val tokenStore: BackendAuthCredentialStore,
  private val authApiClient: BackendAuthApiClient,
  private val onAuthenticationReady: suspend () -> Unit,
  private val scheduleBackgroundSync: () -> Unit,
  private val synchronizePendingNow: (suspend () -> BackendSyncBatchResult)? = null,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val operationMutex = Mutex()

  private val _uiState =
    MutableStateFlow(
      BackendGatewayUiState(
        baseUrl = baseUrlStore.getBaseUrl().orEmpty(),
        accountEmail = tokenStore.getAccountEmail(),
        accountRole = tokenStore.getAccountRole(),
      ),
    )
  val uiState: StateFlow<BackendGatewayUiState> = _uiState.asStateFlow()

  suspend fun refreshState() {
    val baseUrl = baseUrlStore.getBaseUrl().orEmpty()
    val authState = tokenStore.getValidBearerToken()
    _uiState.update { cur ->
      cur.copy(
        baseUrl = baseUrl,
        isAuthenticated = authState is BackendAuthState.Authenticated,
        isTokenExpired = authState is BackendAuthState.Expired,
        accountEmail = tokenStore.getAccountEmail(),
        accountRole = tokenStore.getAccountRole(),
      )
    }
  }

  suspend fun saveBaseUrl(rawUrl: String): Boolean =
    operationMutex.withLock {
      val trimmed = rawUrl.trim().trimEnd('/')
      if (trimmed.isBlank()) {
        baseUrlStore.setBaseUrl(null)
        _uiState.update {
          it.copy(
            baseUrl = "",
            healthSummary = null,
            statusMessage = "Backend gateway disabled (offline mesh only).",
            errorMessage = null,
          )
        }
        return@withLock true
      }

      if (!isValidHttpUrl(trimmed)) {
        _uiState.update {
          it.copy(
            errorMessage = "Enter a valid http:// or https:// gateway URL (or clear to stay offline).",
            statusMessage = null,
          )
        }
        return@withLock false
      }

      baseUrlStore.setBaseUrl(trimmed)
      _uiState.update {
        it.copy(
          baseUrl = trimmed,
          statusMessage = "Saved backend URL: $trimmed",
          errorMessage = null,
        )
      }
      if (tokenStore.getValidBearerToken() is BackendAuthState.Authenticated) {
        onAuthenticationReady()
        scheduleBackgroundSync()
      }
      true
    }

  suspend fun checkHealth() {
    operationMutex.withLock {
      _uiState.update { it.copy(isWorking = true, errorMessage = null, statusMessage = null) }
      when (val result = authApiClient.checkHealth()) {
        is BackendHealthCheckResult.Healthy -> {
          val dbText = result.response.database?.let { " · DB $it" }.orEmpty()
          _uiState.update {
            it.copy(
              isWorking = false,
              healthSummary = "${result.response.status} (${result.response.service}$dbText)",
              statusMessage = "Backend gateway reachable.",
              errorMessage = null,
            )
          }
        }
        is BackendHealthCheckResult.Unavailable -> {
          _uiState.update {
            it.copy(
              isWorking = false,
              healthSummary = "Unavailable",
              errorMessage = result.message,
              statusMessage = null,
            )
          }
        }
      }
    }
  }

  suspend fun signIn(
    email: String,
    password: String,
  ): Boolean = executeAuthFlow(email = email, password = password, isRegistration = false)

  suspend fun registerCitizen(
    email: String,
    password: String,
  ): Boolean = executeAuthFlow(email = email, password = password, isRegistration = true)

  suspend fun signOut() {
    operationMutex.withLock {
      tokenStore.clearToken()
      _uiState.update {
        it.copy(
          isAuthenticated = false,
          isTokenExpired = false,
          accountEmail = null,
          accountRole = null,
          statusMessage = "Signed out of backend gateway. Offline SOS & mesh remain active.",
          errorMessage = null,
        )
      }
    }
  }

  suspend fun syncPendingNow() {
    operationMutex.withLock {
      val syncAction = synchronizePendingNow
      if (syncAction == null) {
        scheduleBackgroundSync()
        _uiState.update {
          it.copy(
            statusMessage = "Background sync scheduled.",
            errorMessage = null,
          )
        }
        return@withLock
      }
      _uiState.update { it.copy(isWorking = true, statusMessage = null, errorMessage = null) }
      val result = syncAction()
      val refreshedAuth = tokenStore.getValidBearerToken()
      val isAuthValid = refreshedAuth is BackendAuthState.Authenticated
      val isExpired = refreshedAuth is BackendAuthState.Expired
      when {
        result.deferredOffline ->
          _uiState.update {
            it.copy(
              isWorking = false,
              isAuthenticated = isAuthValid,
              isTokenExpired = isExpired,
              statusMessage = null,
              errorMessage = "Internet or backend URL unavailable. Local SOS remains queued.",
            )
          }
        result.authRequiredCount > 0 ->
          _uiState.update {
            it.copy(
              isWorking = false,
              isAuthenticated = isAuthValid,
              isTokenExpired = isExpired,
              statusMessage = null,
              errorMessage = "Authentication required or session expired. Sign in to sync pending SOS.",
            )
          }
        result.attemptedCount == 0 && result.retryScheduledCount == 0 ->
          _uiState.update {
            it.copy(
              isWorking = false,
              isAuthenticated = isAuthValid,
              isTokenExpired = isExpired,
              statusMessage = "No pending local emergencies waiting to upload.",
              errorMessage = null,
            )
          }
        result.syncedCount > 0 || result.duplicateCount > 0 ->
          _uiState.update {
            it.copy(
              isWorking = false,
              isAuthenticated = isAuthValid,
              isTokenExpired = isExpired,
              statusMessage =
                "Uploaded ${result.syncedCount} new, ${result.duplicateCount} duplicate emergency record(s).",
              errorMessage = null,
            )
          }
        else ->
          _uiState.update {
            it.copy(
              isWorking = false,
              isAuthenticated = isAuthValid,
              isTokenExpired = isExpired,
              statusMessage = null,
              errorMessage =
                "Sync deferred (${result.retryScheduledCount} retry, ${result.permanentFailureCount} permanent). Local SOS data preserved.",
            )
          }
      }
    }
  }

  private suspend fun executeAuthFlow(
    email: String,
    password: String,
    isRegistration: Boolean,
  ): Boolean =
    operationMutex.withLock {
      val trimmedEmail = email.trim()
      if (trimmedEmail.isBlank() || password.isBlank()) {
        _uiState.update {
          it.copy(
            errorMessage = "Email and password are required.",
            statusMessage = null,
          )
        }
        return@withLock false
      }

      if (baseUrlStore.getBaseUrl().isNullOrBlank()) {
        _uiState.update {
          it.copy(
            errorMessage = "Configure the backend gateway URL before signing in.",
            statusMessage = null,
          )
        }
        return@withLock false
      }

      _uiState.update { it.copy(isWorking = true, errorMessage = null, statusMessage = null) }
      val result =
        if (isRegistration) {
          authApiClient.registerCitizen(trimmedEmail, password)
        } else {
          authApiClient.login(trimmedEmail, password)
        }

      when (result) {
        is BackendAuthApiResult.Success -> {
          val expiresAtEpochMs = resolveExpiryEpochMs(result.response)
          tokenStore.saveToken(
            bearerToken = result.response.accessToken,
            expiresAtEpochMs = expiresAtEpochMs,
            accountEmail = result.response.email,
            accountRole = result.response.role,
          )
          onAuthenticationReady()
          scheduleBackgroundSync()
          _uiState.update {
            it.copy(
              isWorking = false,
              isAuthenticated = true,
              isTokenExpired = false,
              accountEmail = result.response.email,
              accountRole = result.response.role,
              statusMessage = "Authenticated as ${result.response.role}. Pending SOS sync scheduled.",
              errorMessage = null,
            )
          }
          true
        }
        is BackendAuthApiResult.InvalidCredentials -> {
          _uiState.update {
            it.copy(isWorking = false, errorMessage = result.message, statusMessage = null)
          }
          false
        }
        is BackendAuthApiResult.Conflict -> {
          _uiState.update {
            it.copy(isWorking = false, errorMessage = result.message, statusMessage = null)
          }
          false
        }
        is BackendAuthApiResult.ValidationError -> {
          _uiState.update {
            it.copy(isWorking = false, errorMessage = result.message, statusMessage = null)
          }
          false
        }
        is BackendAuthApiResult.NetworkError -> {
          _uiState.update {
            it.copy(isWorking = false, errorMessage = result.message, statusMessage = null)
          }
          false
        }
        is BackendAuthApiResult.ServerError -> {
          _uiState.update {
            it.copy(isWorking = false, errorMessage = result.message, statusMessage = null)
          }
          false
        }
      }
    }

  private fun resolveExpiryEpochMs(dto: BackendAuthTokenResponseDto): Long {
    val parsed =
      try {
        Instant.parse(dto.expiresAt).toEpochMilli()
      } catch (_: Exception) {
        null
      }
    return parsed ?: (clock() + dto.expiresInSeconds.coerceAtLeast(1L) * 1000L)
  }

  private fun isValidHttpUrl(raw: String): Boolean {
    val uri =
      try {
        URI.create(raw)
      } catch (_: Exception) {
        return false
      }
    val scheme = uri.scheme?.lowercase() ?: return false
    return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
  }
}
