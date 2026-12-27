package com.meshrescue.app.communication.messaging

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

interface MessageSigner {
  val deviceId: String
  val publicKeyBytes: ByteArray

  fun sign(data: ByteArray): ByteArray
}

object EcdsaCryptoUtils {
  const val EC_CURVE_NAME = "secp256r1"
  const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
  const val MAX_DER_SIGNATURE_BYTES = 80
  const val MAX_PUBLIC_KEY_DER_BYTES = 160
  private const val DEVICE_ID_HASH_BYTES = 16

  fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

  fun deriveDeviceId(subjectPublicKeyInfoDer: ByteArray): String {
    val digest = sha256(subjectPublicKeyInfoDer)
    return buildString(DEVICE_ID_HASH_BYTES * 2) {
      for (i in 0 until DEVICE_ID_HASH_BYTES) {
        append(((digest[i].toInt() ushr 4) and 0xF).toString(16))
        append((digest[i].toInt() and 0xF).toString(16))
      }
    }
  }

  fun verifySignature(
    data: ByteArray,
    derSignature: ByteArray,
    publicKeyDer: ByteArray,
  ): Boolean {
    if (derSignature.isEmpty() || derSignature.size > MAX_DER_SIGNATURE_BYTES) return false
    if (publicKeyDer.isEmpty() || publicKeyDer.size > MAX_PUBLIC_KEY_DER_BYTES) return false
    return try {
      val publicKey =
        KeyFactory
          .getInstance("EC")
          .generatePublic(X509EncodedKeySpec(publicKeyDer))
      Signature.getInstance(SIGNATURE_ALGORITHM).run {
        initVerify(publicKey)
        update(data)
        verify(derSignature)
      }
    } catch (_: Exception) {
      false
    }
  }
}

class AndroidKeystoreDeviceIdentity(
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : MessageSigner {
  private val keyPair: KeyPair by lazy { loadOrCreateKeyPair() }

  override val publicKeyBytes: ByteArray by lazy {
    keyPair.public.encoded
  }

  override val deviceId: String by lazy {
    EcdsaCryptoUtils.deriveDeviceId(publicKeyBytes)
  }

  override fun sign(data: ByteArray): ByteArray =
    Signature.getInstance(EcdsaCryptoUtils.SIGNATURE_ALGORITHM).run {
      initSign(keyPair.private)
      update(data)
      sign()
    }

  private fun loadOrCreateKeyPair(): KeyPair {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existingEntry = keyStore.getEntry(keyAlias, null) as? KeyStore.PrivateKeyEntry
    if (existingEntry != null) {
      return KeyPair(existingEntry.certificate.publicKey, existingEntry.privateKey)
    }

    val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
    val spec =
      KeyGenParameterSpec
        .Builder(
          keyAlias,
          KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        ).setAlgorithmParameterSpec(ECGenParameterSpec(EcdsaCryptoUtils.EC_CURVE_NAME))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .build()
    generator.initialize(spec)
    return generator.generateKeyPair()
  }

  companion object {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val DEFAULT_KEY_ALIAS = "meshrescue_device_ec_p256_v1"
  }
}

/**
 * Pure JCA ECDSA P-256 signer for JVM unit tests and multi-device simulations.
 */
class SoftwareEcdsaMessageSigner(
  private val keyPair: KeyPair = generateSoftwareKeyPair(),
) : MessageSigner {
  override val publicKeyBytes: ByteArray = keyPair.public.encoded
  override val deviceId: String = EcdsaCryptoUtils.deriveDeviceId(publicKeyBytes)

  override fun sign(data: ByteArray): ByteArray = signWithPrivateKey(data, keyPair.private)

  companion object {
    fun generateSoftwareKeyPair(): KeyPair {
      val generator = KeyPairGenerator.getInstance("EC")
      generator.initialize(ECGenParameterSpec(EcdsaCryptoUtils.EC_CURVE_NAME))
      return generator.generateKeyPair()
    }

    fun signWithPrivateKey(
      data: ByteArray,
      privateKey: PrivateKey,
    ): ByteArray =
      Signature.getInstance(EcdsaCryptoUtils.SIGNATURE_ALGORITHM).run {
        initSign(privateKey)
        update(data)
        sign()
      }
  }
}
