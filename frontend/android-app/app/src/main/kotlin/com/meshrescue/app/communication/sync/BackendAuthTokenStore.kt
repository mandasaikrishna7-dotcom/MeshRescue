package com.meshrescue.app.communication.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

sealed interface BackendAuthState {
  data class Authenticated(
    val bearerToken: String,
    val expiresAtEpochMs: Long? = null,
  ) : BackendAuthState

  data class Missing(
    val reason: String = "No backend authentication credential provisioned",
  ) : BackendAuthState

  data class Expired(
    val expiredAtEpochMs: Long,
  ) : BackendAuthState
}

interface BackendAuthProvider {
  suspend fun getValidBearerToken(): BackendAuthState
}

interface BackendAuthCredentialStore : BackendAuthProvider {
  fun saveToken(
    bearerToken: String,
    expiresAtEpochMs: Long? = null,
    accountEmail: String? = null,
    accountRole: String? = null,
  )

  fun clearToken()

  fun getAccountEmail(): String? = null

  fun getAccountRole(): String? = null
}

interface BackendBaseUrlStore {
  fun getBaseUrl(): String?

  fun setBaseUrl(baseUrl: String?)
}

class SharedPrefsBackendBaseUrlStore(
  context: Context,
  prefsName: String = DEFAULT_PREFS_NAME,
) : BackendBaseUrlStore {
  private val prefs =
    context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

  override fun getBaseUrl(): String? = prefs.getString(KEY_BASE_URL, null)?.trim()?.ifBlank { null }

  override fun setBaseUrl(baseUrl: String?) {
    if (baseUrl.isNullOrBlank()) {
      prefs.edit().remove(KEY_BASE_URL).apply()
    } else {
      prefs.edit().putString(KEY_BASE_URL, baseUrl.trim()).apply()
    }
  }

  companion object {
    const val DEFAULT_PREFS_NAME = "meshrescue_backend_config"
    private const val KEY_BASE_URL = "backend_base_url"
  }
}

/**
 * Stores runtime backend JWT credentials encrypted with an `AndroidKeyStore` AES-256-GCM key.
 * Never embeds passwords, private keys, or default JWTs; fails closed when unprovisioned.
 */
class AndroidKeystoreAuthTokenStore(
  context: Context,
  prefsName: String = DEFAULT_PREFS_NAME,
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
  private val clock: () -> Long = System::currentTimeMillis,
) : BackendAuthCredentialStore {
  private val prefs =
    context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

  override suspend fun getValidBearerToken(): BackendAuthState = readValidBearerTokenSync()

  @Synchronized
  private fun readValidBearerTokenSync(): BackendAuthState {
    val encryptedB64 = prefs.getString(KEY_TOKEN_CIPHERTEXT, null)
    val ivB64 = prefs.getString(KEY_TOKEN_IV, null)
    if (encryptedB64.isNullOrBlank() || ivB64.isNullOrBlank()) {
      return BackendAuthState.Missing()
    }
    val expiresAt =
      if (prefs.contains(KEY_EXPIRES_AT)) {
        prefs.getLong(KEY_EXPIRES_AT, 0L)
      } else {
        null
      }
    if (expiresAt != null && clock() >= expiresAt) {
      return BackendAuthState.Expired(expiresAt)
    }

    return try {
      val iv = Base64.decode(ivB64, Base64.NO_WRAP)
      val ciphertext = Base64.decode(encryptedB64, Base64.NO_WRAP)
      val secretKey = loadOrCreateKey()
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
      val plainBytes = cipher.doFinal(ciphertext)
      val token = plainBytes.toString(Charsets.UTF_8).trim()
      plainBytes.fill(0)
      if (token.isBlank()) {
        clearToken()
        BackendAuthState.Missing("Stored credential was empty")
      } else {
        BackendAuthState.Authenticated(bearerToken = token, expiresAtEpochMs = expiresAt)
      }
    } catch (_: Exception) {
      clearToken()
      BackendAuthState.Missing("Stored credential could not be decrypted")
    }
  }

  @Synchronized
  override fun saveToken(
    bearerToken: String,
    expiresAtEpochMs: Long?,
    accountEmail: String?,
    accountRole: String?,
  ) {
    require(bearerToken.isNotBlank()) { "bearerToken must not be blank" }
    val secretKey = loadOrCreateKey()
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, secretKey)
    val plainBytes = bearerToken.trim().toByteArray(Charsets.UTF_8)
    val ciphertext = cipher.doFinal(plainBytes)
    plainBytes.fill(0)
    val iv = cipher.iv
    prefs
      .edit()
      .putString(KEY_TOKEN_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
      .putString(KEY_TOKEN_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
      .apply {
        if (expiresAtEpochMs != null) {
          putLong(KEY_EXPIRES_AT, expiresAtEpochMs)
        } else {
          remove(KEY_EXPIRES_AT)
        }
        if (!accountEmail.isNullOrBlank()) {
          putString(KEY_ACCOUNT_EMAIL, accountEmail.trim())
        } else {
          remove(KEY_ACCOUNT_EMAIL)
        }
        if (!accountRole.isNullOrBlank()) {
          putString(KEY_ACCOUNT_ROLE, accountRole.trim())
        } else {
          remove(KEY_ACCOUNT_ROLE)
        }
      }.apply()
  }

  @Synchronized
  override fun clearToken() {
    prefs
      .edit()
      .remove(KEY_TOKEN_CIPHERTEXT)
      .remove(KEY_TOKEN_IV)
      .remove(KEY_EXPIRES_AT)
      .remove(KEY_ACCOUNT_EMAIL)
      .remove(KEY_ACCOUNT_ROLE)
      .apply()
  }

  @Synchronized
  override fun getAccountEmail(): String? = prefs.getString(KEY_ACCOUNT_EMAIL, null)

  @Synchronized
  override fun getAccountRole(): String? = prefs.getString(KEY_ACCOUNT_ROLE, null)

  private fun loadOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existing = keyStore.getKey(keyAlias, null) as? SecretKey
    if (existing != null) return existing

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec =
      KeyGenParameterSpec
        .Builder(
          keyAlias,
          KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    generator.init(spec)
    return generator.generateKey()
  }

  companion object {
    const val DEFAULT_PREFS_NAME = "meshrescue_backend_auth"
    private const val KEY_TOKEN_CIPHERTEXT = "token_ct"
    private const val KEY_TOKEN_IV = "token_iv"
    private const val KEY_EXPIRES_AT = "token_exp_ms"
    private const val KEY_ACCOUNT_EMAIL = "account_email"
    private const val KEY_ACCOUNT_ROLE = "account_role"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val DEFAULT_KEY_ALIAS = "meshrescue_backend_auth_aes_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
  }
}

class InMemoryBackendAuthProvider(
  initialToken: String? = null,
  initialExpiresAtEpochMs: Long? = null,
  private val clock: () -> Long = System::currentTimeMillis,
) : BackendAuthCredentialStore {
  @Volatile private var token: String? = initialToken
  @Volatile private var expiresAtEpochMs: Long? = initialExpiresAtEpochMs
  @Volatile private var accountEmail: String? = null
  @Volatile private var accountRole: String? = null

  fun setToken(
    newToken: String?,
    expiresAt: Long? = null,
  ) {
    token = newToken?.takeIf { it.isNotBlank() }
    expiresAtEpochMs = expiresAt
  }

  override fun saveToken(
    bearerToken: String,
    expiresAtEpochMs: Long?,
    accountEmail: String?,
    accountRole: String?,
  ) {
    require(bearerToken.isNotBlank()) { "bearerToken must not be blank" }
    token = bearerToken.trim()
    this.expiresAtEpochMs = expiresAtEpochMs
    this.accountEmail = accountEmail?.trim()?.ifBlank { null }
    this.accountRole = accountRole?.trim()?.ifBlank { null }
  }

  override fun clearToken() {
    token = null
    expiresAtEpochMs = null
    accountEmail = null
    accountRole = null
  }

  override fun getAccountEmail(): String? = accountEmail

  override fun getAccountRole(): String? = accountRole

  override suspend fun getValidBearerToken(): BackendAuthState {
    val current = token ?: return BackendAuthState.Missing()
    val expiry = expiresAtEpochMs
    if (expiry != null && clock() >= expiry) {
      return BackendAuthState.Expired(expiry)
    }
    return BackendAuthState.Authenticated(current, expiry)
  }
}
