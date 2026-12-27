package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.bluetooth.proto.BleAuthFrame
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.EcdsaCryptoUtils
import com.meshrescue.app.communication.messaging.MessageSigner
import com.google.protobuf.ByteString
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.X509EncodedKeySpec
import java.security.interfaces.ECPublicKey
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.Destroyable

enum class BleHandshakeRole {
  CLIENT,
  SERVER,
}

enum class BleDirection(val prefixBytes: ByteArray) {
  CLIENT_TO_SERVER(BleProtocolConstants.DIRECTION_PREFIX_C2S.toByteArray(Charsets.US_ASCII)),
  SERVER_TO_CLIENT(BleProtocolConstants.DIRECTION_PREFIX_S2C.toByteArray(Charsets.US_ASCII)),
}

enum class BleHandshakeConfirmStep(
  val confirmMagic: String,
  val aadPrefix: String,
  val direction: BleDirection,
  val reservedCounter: Long,
  val variantCase: BleAuthFrame.VariantCase,
) {
  HELLO_CONFIRM(
    confirmMagic = BleProtocolConstants.CONFIRM_MAGIC_OK,
    aadPrefix = BleProtocolConstants.HANDSHAKE_AAD_CONFIRM,
    direction = BleDirection.SERVER_TO_CLIENT,
    reservedCounter = 0L,
    variantCase = BleAuthFrame.VariantCase.HELLO_CONFIRM,
  ),
  HELLO_CONFIRM_ACK(
    confirmMagic = BleProtocolConstants.CONFIRM_MAGIC_ACK,
    aadPrefix = BleProtocolConstants.HANDSHAKE_AAD_CONFIRM_ACK,
    direction = BleDirection.CLIENT_TO_SERVER,
    reservedCounter = 0L,
    variantCase = BleAuthFrame.VariantCase.HELLO_CONFIRM_ACK,
  ),
  HELLO_CONFIRM_COMPLETE(
    confirmMagic = BleProtocolConstants.CONFIRM_MAGIC_COMPLETE,
    aadPrefix = BleProtocolConstants.HANDSHAKE_AAD_CONFIRM_COMPLETE,
    direction = BleDirection.SERVER_TO_CLIENT,
    reservedCounter = 1L,
    variantCase = BleAuthFrame.VariantCase.HELLO_CONFIRM_COMPLETE,
  ),
  HELLO_CONFIRM_FINAL_ACK(
    confirmMagic = BleProtocolConstants.CONFIRM_MAGIC_FINAL_ACK,
    aadPrefix = BleProtocolConstants.HANDSHAKE_AAD_CONFIRM_FINAL_ACK,
    direction = BleDirection.CLIENT_TO_SERVER,
    reservedCounter = 1L,
    variantCase = BleAuthFrame.VariantCase.HELLO_CONFIRM_FINAL_ACK,
  ),
  HELLO_SESSION_READY(
    confirmMagic = BleProtocolConstants.CONFIRM_MAGIC_SESSION_READY,
    aadPrefix = BleProtocolConstants.HANDSHAKE_AAD_SESSION_READY,
    direction = BleDirection.SERVER_TO_CLIENT,
    reservedCounter = 2L,
    variantCase = BleAuthFrame.VariantCase.HELLO_SESSION_READY,
  ),
}

object BleSessionContext {
  fun build(
    negotiatedMtu: Int,
    serviceUuid: UUID = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
  ): ByteArray {
    require(negotiatedMtu in BleProtocolConstants.ATT_MIN_MTU..BleProtocolConstants.ATT_PREFERRED_MTU) {
      "Negotiated ATT MTU $negotiatedMtu out of valid range (${BleProtocolConstants.ATT_MIN_MTU}..${BleProtocolConstants.ATT_PREFERRED_MTU})"
    }
    val out = ByteArray(BleProtocolConstants.SESSION_CONTEXT_BYTES)
    ByteBuffer
      .wrap(out)
      .order(ByteOrder.BIG_ENDIAN)
      .putLong(serviceUuid.mostSignificantBits)
      .putLong(serviceUuid.leastSignificantBits)
      .putShort((negotiatedMtu and 0xFFFF).toShort())
    return out
  }

  fun matches(
    sessionContextBytes: ByteArray,
    expectedMtu: Int,
    expectedServiceUuid: UUID = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
  ): Boolean {
    if (sessionContextBytes.size != BleProtocolConstants.SESSION_CONTEXT_BYTES) return false
    val expected = build(expectedMtu, expectedServiceUuid)
    return MessageDigest.isEqual(sessionContextBytes, expected)
  }
}

/**
 * Software ephemeral P-256 ECDH keypair with explicit peer-point curve validation
 * and best-effort cleanup.
 */
class EphemeralEcdhKeyPair private constructor(
  private val keyPair: KeyPair,
) : Closeable {
  private val lock = Any()
  private var closed: Boolean = false

  val publicKeyBytes: ByteArray = keyPair.public.encoded

  fun agreeSharedSecret(peerPublicKeyDer: ByteArray): ByteArray =
    synchronized(lock) {
      check(!closed) { "EphemeralEcdhKeyPair is closed" }
      val peerKey = decodeAndValidateP256PublicKey(peerPublicKeyDer)
      val agreement = KeyAgreement.getInstance("ECDH")
      agreement.init(keyPair.private)
      agreement.doPhase(peerKey, true)
      val secret = agreement.generateSecret()
      if (secret.size != BleProtocolConstants.SHA256_HASH_BYTES || secret.all { it == 0.toByte() }) {
        secret.fill(0)
        throw GeneralSecurityException("Invalid all-zero or malformed ECDH shared secret")
      }
      secret
    }

  override fun close() =
    synchronized(lock) {
      closed = true
      runCatching {
        (keyPair.private as? Destroyable)?.destroy()
      }
      Unit
    }

  companion object {
    private val P256_PARAMS: ECParameterSpec by lazy {
      val gen = KeyPairGenerator.getInstance("EC")
      gen.initialize(ECGenParameterSpec(EcdsaCryptoUtils.EC_CURVE_NAME))
      (gen.generateKeyPair().public as ECPublicKey).params
    }

    fun generate(): EphemeralEcdhKeyPair {
      val generator = KeyPairGenerator.getInstance("EC")
      generator.initialize(ECGenParameterSpec(EcdsaCryptoUtils.EC_CURVE_NAME))
      return EphemeralEcdhKeyPair(generator.generateKeyPair())
    }

    fun fromKeyPair(keyPair: KeyPair): EphemeralEcdhKeyPair = EphemeralEcdhKeyPair(keyPair)

    fun decodeAndValidateP256PublicKey(spkiDer: ByteArray): ECPublicKey {
      if (spkiDer.isEmpty() || spkiDer.size > EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES) {
        throw InvalidKeyException("EC public key length out of bounds: ${spkiDer.size}")
      }
      val parsed =
        try {
          KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiDer))
        } catch (e: Exception) {
          throw InvalidKeyException("Malformed X.509 EC public key", e)
        }
      val ecKey = parsed as? ECPublicKey ?: throw InvalidKeyException("Key is not an ECPublicKey")
      val point = ecKey.w
      if (point == ECPoint.POINT_INFINITY) {
        throw InvalidKeyException("EC public key point is at infinity")
      }
      val params = ecKey.params ?: throw InvalidKeyException("Missing EC parameters")
      val field = params.curve.field as? ECFieldFp ?: throw InvalidKeyException("Expected prime field P-256 curve")
      val expectedField = P256_PARAMS.curve.field as ECFieldFp
      val p = expectedField.p
      if (field.p != p ||
        params.curve.a != P256_PARAMS.curve.a ||
        params.curve.b != P256_PARAMS.curve.b ||
        params.generator != P256_PARAMS.generator ||
        params.order != P256_PARAMS.order ||
        params.cofactor != P256_PARAMS.cofactor
      ) {
        throw InvalidKeyException("EC public key does not use secp256r1 / P-256")
      }

      val x = point.affineX
      val y = point.affineY
      if (x < BigInteger.ZERO || x >= p || y < BigInteger.ZERO || y >= p) {
        throw InvalidKeyException("EC point coordinates out of prime field bounds")
      }
      val lhs = y.multiply(y).mod(p)
      val rhs =
        x
          .modPow(BigInteger.valueOf(3L), p)
          .add(params.curve.a.multiply(x))
          .add(params.curve.b)
          .mod(p)
      if (lhs != rhs) {
        throw InvalidKeyException("EC public key point does not lie on secp256r1 curve")
      }
      return ecKey
    }
  }
}

data class BleTranscriptInput(
  val protocolVersion: Int = BleProtocolConstants.PROTOCOL_VERSION_1,
  val sessionContext: ByteArray,
  val clientDeviceId: String,
  val clientIdentityPublicKey: ByteArray,
  val clientEphemeralPublicKey: ByteArray,
  val clientNonce: ByteArray,
  val clientCapabilitiesMask: Int,
  val serverDeviceId: String,
  val serverIdentityPublicKey: ByteArray,
  val serverEphemeralPublicKey: ByteArray,
  val serverNonce: ByteArray,
  val serverCapabilitiesMask: Int,
)

/**
 * Canonical `MR_AUTH_TRANSCRIPT_V1` encoding and mutual ECDSA transcript signature helpers.
 * `capabilitiesMask` values are encoded verbatim as opaque big-endian unsigned 32-bit integers.
 */
object BleHandshakeTranscript {
  private val TRANSCRIPT_TAG_BYTES = BleProtocolConstants.AUTH_TRANSCRIPT_TAG.toByteArray(Charsets.US_ASCII)
  private val SERVER_SIG_TAG_BYTES = BleProtocolConstants.AUTH_SERVER_SIG_TAG.toByteArray(Charsets.US_ASCII)
  private val CLIENT_SIG_TAG_BYTES = BleProtocolConstants.AUTH_CLIENT_SIG_TAG.toByteArray(Charsets.US_ASCII)

  fun encodeCanonicalTranscript(input: BleTranscriptInput): ByteArray {
    require(input.protocolVersion == BleProtocolConstants.PROTOCOL_VERSION_1) {
      "Unsupported handshake protocolVersion: ${input.protocolVersion}"
    }
    require(input.sessionContext.size == BleProtocolConstants.SESSION_CONTEXT_BYTES) {
      "sessionContext must be ${BleProtocolConstants.SESSION_CONTEXT_BYTES} bytes"
    }
    require(input.clientNonce.size == BleProtocolConstants.HANDSHAKE_NONCE_BYTES) {
      "clientNonce must be ${BleProtocolConstants.HANDSHAKE_NONCE_BYTES} bytes"
    }
    require(input.serverNonce.size == BleProtocolConstants.HANDSHAKE_NONCE_BYTES) {
      "serverNonce must be ${BleProtocolConstants.HANDSHAKE_NONCE_BYTES} bytes"
    }

    val clientIdBytes = validateDeviceId(input.clientDeviceId)
    val serverIdBytes = validateDeviceId(input.serverDeviceId)
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(input.clientIdentityPublicKey)
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(input.clientEphemeralPublicKey)
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(input.serverIdentityPublicKey)
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(input.serverEphemeralPublicKey)
    require(EcdsaCryptoUtils.deriveDeviceId(input.clientIdentityPublicKey) == input.clientDeviceId) {
      "clientDeviceId does not match clientIdentityPublicKey SHA-256 digest"
    }
    require(EcdsaCryptoUtils.deriveDeviceId(input.serverIdentityPublicKey) == input.serverDeviceId) {
      "serverDeviceId does not match serverIdentityPublicKey SHA-256 digest"
    }

    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(TRANSCRIPT_TAG_BYTES)
      out.writeInt(input.protocolVersion)
      out.writeShort(input.sessionContext.size)
      out.write(input.sessionContext)
      out.writeByte(1) // ROLE_CLIENT
      writeUint16Bytes(out, clientIdBytes)
      writeUint16Bytes(out, input.clientIdentityPublicKey)
      writeUint16Bytes(out, input.clientEphemeralPublicKey)
      out.write(input.clientNonce)
      out.writeInt(input.clientCapabilitiesMask)
      out.writeByte(2) // ROLE_SERVER
      writeUint16Bytes(out, serverIdBytes)
      writeUint16Bytes(out, input.serverIdentityPublicKey)
      writeUint16Bytes(out, input.serverEphemeralPublicKey)
      out.write(input.serverNonce)
      out.writeInt(input.serverCapabilitiesMask)
    }
    return baos.toByteArray()
  }

  fun computeTranscriptHash(input: BleTranscriptInput): ByteArray =
    EcdsaCryptoUtils.sha256(encodeCanonicalTranscript(input))

  fun serverSignaturePreImage(transcriptHash: ByteArray): ByteArray {
    require(transcriptHash.size == BleProtocolConstants.SHA256_HASH_BYTES) {
      "transcriptHash must be ${BleProtocolConstants.SHA256_HASH_BYTES} bytes"
    }
    return SERVER_SIG_TAG_BYTES + transcriptHash
  }

  fun clientSignaturePreImage(transcriptHash: ByteArray): ByteArray {
    require(transcriptHash.size == BleProtocolConstants.SHA256_HASH_BYTES) {
      "transcriptHash must be ${BleProtocolConstants.SHA256_HASH_BYTES} bytes"
    }
    return CLIENT_SIG_TAG_BYTES + transcriptHash
  }

  fun signServerAuth(
    transcriptHash: ByteArray,
    signer: MessageSigner,
  ): ByteArray = signer.sign(serverSignaturePreImage(transcriptHash))

  fun verifyServerAuth(
    transcriptHash: ByteArray,
    signatureDer: ByteArray,
    serverIdentityPublicKey: ByteArray,
  ): Boolean {
    if (transcriptHash.size != BleProtocolConstants.SHA256_HASH_BYTES) return false
    return EcdsaCryptoUtils.verifySignature(
      data = serverSignaturePreImage(transcriptHash),
      derSignature = signatureDer,
      publicKeyDer = serverIdentityPublicKey,
    )
  }

  fun signClientAuth(
    transcriptHash: ByteArray,
    signer: MessageSigner,
  ): ByteArray = signer.sign(clientSignaturePreImage(transcriptHash))

  fun verifyClientAuth(
    transcriptHash: ByteArray,
    signatureDer: ByteArray,
    clientIdentityPublicKey: ByteArray,
  ): Boolean {
    if (transcriptHash.size != BleProtocolConstants.SHA256_HASH_BYTES) return false
    return EcdsaCryptoUtils.verifySignature(
      data = clientSignaturePreImage(transcriptHash),
      derSignature = signatureDer,
      publicKeyDer = clientIdentityPublicKey,
    )
  }

  private fun validateDeviceId(deviceId: String): ByteArray {
    val utf8 = deviceId.toByteArray(Charsets.UTF_8)
    require(utf8.isNotEmpty() && utf8.size <= CanonicalMessageCodec.MAX_DEVICE_ID_BYTES) {
      "Device ID UTF-8 length out of bounds: ${utf8.size}"
    }
    return utf8
  }

  private fun writeUint16Bytes(
    out: DataOutputStream,
    bytes: ByteArray,
  ) {
    require(bytes.size <= 0xFFFF) { "Field length ${bytes.size} exceeds uint16" }
    out.writeShort(bytes.size)
    out.write(bytes)
  }
}

/**
 * RFC 5869 HKDF using HMAC-SHA-256.
 */
object HkdfSha256 {
  private const val HMAC_SHA256 = "HmacSHA256"
  private const val HASH_LEN = BleProtocolConstants.SHA256_HASH_BYTES

  fun extract(
    salt: ByteArray,
    ikm: ByteArray,
  ): ByteArray {
    require(ikm.isNotEmpty()) { "HKDF IKM must not be empty" }
    val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_LEN) else salt
    val mac = Mac.getInstance(HMAC_SHA256)
    mac.init(SecretKeySpec(effectiveSalt, HMAC_SHA256))
    return mac.doFinal(ikm)
  }

  fun expand(
    prk: ByteArray,
    info: ByteArray,
    length: Int,
  ): ByteArray {
    require(prk.size >= HASH_LEN) { "HKDF PRK must be at least $HASH_LEN bytes" }
    require(length in 1..(255 * HASH_LEN)) { "HKDF output length $length out of bounds" }

    val mac = Mac.getInstance(HMAC_SHA256)
    mac.init(SecretKeySpec(prk, HMAC_SHA256))

    val output = ByteArray(length)
    var previousBlock = ByteArray(0)
    var offset = 0
    var counter = 1

    try {
      while (offset < length) {
        mac.reset()
        mac.update(previousBlock)
        mac.update(info)
        mac.update(counter.toByte())
        val currentBlock = mac.doFinal()
        previousBlock.fill(0)
        previousBlock = currentBlock

        val copyLen = minOf(currentBlock.size, length - offset)
        System.arraycopy(currentBlock, 0, output, offset, copyLen)
        offset += copyLen
        counter++
      }
    } finally {
      previousBlock.fill(0)
    }
    return output
  }

  fun deriveSessionKeys(
    ecdhSharedSecret: ByteArray,
    transcriptHash: ByteArray,
    sessionContext: ByteArray,
  ): BleDerivedSessionKeys {
    require(ecdhSharedSecret.size == HASH_LEN) { "ECDH shared secret must be $HASH_LEN bytes" }
    require(transcriptHash.size == HASH_LEN) { "transcriptHash must be $HASH_LEN bytes" }
    require(sessionContext.size == BleProtocolConstants.SESSION_CONTEXT_BYTES) {
      "sessionContext must be ${BleProtocolConstants.SESSION_CONTEXT_BYTES} bytes"
    }

    val prk = extract(salt = transcriptHash, ikm = ecdhSharedSecret)
    return try {
      val c2sInfo = BleProtocolConstants.HKDF_C2S_KEY_INFO.toByteArray(Charsets.US_ASCII) + sessionContext
      val s2cInfo = BleProtocolConstants.HKDF_S2C_KEY_INFO.toByteArray(Charsets.US_ASCII) + sessionContext
      val idInfo = BleProtocolConstants.HKDF_SESSION_ID_INFO.toByteArray(Charsets.US_ASCII) + sessionContext
      BleDerivedSessionKeys(
        kClientToServer = expand(prk, c2sInfo, BleProtocolConstants.AES_KEY_BYTES),
        kServerToClient = expand(prk, s2cInfo, BleProtocolConstants.AES_KEY_BYTES),
        sessionKeyId = expand(prk, idInfo, BleProtocolConstants.SESSION_KEY_ID_BYTES),
      )
    } finally {
      prk.fill(0)
    }
  }
}

class BleDerivedSessionKeys(
  val kClientToServer: ByteArray,
  val kServerToClient: ByteArray,
  val sessionKeyId: ByteArray,
) : Closeable {
  override fun close() {
    kClientToServer.fill(0)
    kServerToClient.fill(0)
    sessionKeyId.fill(0)
  }
}

/**
 * Stateful authenticated BLE link cipher implementing:
 * - Strict 5-step confirmation handshake state gates (`HELLO_CONFIRM..HELLO_SESSION_READY`)
 * - Directional AES-256-GCM keys and monotonic 96-bit nonces (`C2S1`/`S2C1` + `uint64_be(counter)`)
 * - Replay/out-of-order counter rejection across characteristics
 * - Session limits (`MAX_FRAMES_PER_SESSION = 2_048` per direction, `MAX_SESSION_DURATION_MS = 5m`)
 * - Best-effort secret buffer zeroing on close
 */
class BleSessionCipher private constructor(
  private val role: BleHandshakeRole,
  transcriptHash: ByteArray,
  kClientToServer: ByteArray,
  kServerToClient: ByteArray,
  sessionKeyId: ByteArray,
  private val clockMs: () -> Long,
) : Closeable {

  private enum class HandshakeProgress {
    AWAITING_CONFIRM,
    AWAITING_CONFIRM_ACK,
    AWAITING_CONFIRM_COMPLETE,
    AWAITING_CONFIRM_FINAL_ACK,
    AWAITING_SESSION_READY,
    SESSION_READY,
  }

  private val stateLock = Any()
  private val transcriptHashCopy = transcriptHash.copyOf()
  private val c2sKey = kClientToServer.copyOf()
  private val s2cKey = kServerToClient.copyOf()
  private val sessionIdCopy = sessionKeyId.copyOf()

  private val createdAtMs: Long = clockMs()
  private var sessionReadyAtMs: Long? = null
  private var closed: Boolean = false

  private var handshakeProgress: HandshakeProgress = HandshakeProgress.AWAITING_CONFIRM
  private var nextOutboundCounter: Long = 0L
  private var lastAcceptedInboundCounter: Long = -1L

  val sessionKeyIdBytes: ByteArray
    get() =
      synchronized(stateLock) {
        ensureOpen()
        sessionIdCopy.copyOf()
      }

  val isSessionReady: Boolean
    get() = synchronized(stateLock) { !closed && handshakeProgress == HandshakeProgress.SESSION_READY }

  fun isHandshakeTimedOut(): Boolean =
    synchronized(stateLock) {
      !closed &&
        handshakeProgress != HandshakeProgress.SESSION_READY &&
        (clockMs() - createdAtMs) >= BleProtocolConstants.HANDSHAKE_TIMEOUT_MS
    }

  fun isSessionExpired(): Boolean =
    synchronized(stateLock) {
      if (closed) return true
      val readyAt = sessionReadyAtMs
      val durationExpired =
        readyAt != null && (clockMs() - readyAt) >= BleProtocolConstants.MAX_SESSION_DURATION_MS
      val framesExhausted = nextOutboundCounter >= BleProtocolConstants.MAX_FRAMES_PER_SESSION.toLong()
      durationExpired || framesExhausted
    }

  fun encryptHandshakeConfirmation(step: BleHandshakeConfirmStep): ByteArray =
    synchronized(stateLock) {
      ensureOpen()
      requireHandshakeNotTimedOut()
      validateExpectedOutboundHandshakeStep(step)
      require(nextOutboundCounter == step.reservedCounter) {
        "Unexpected outbound handshake counter $nextOutboundCounter for $step"
      }

      val confirmFrame = buildConfirmAuthFrame(step)
      val plaintextOuterFrame =
        BleProtocolCodec.encodeOuterFrame(
          frameType = BleFrameType.AUTH,
          payloadBytes = BleProtocolCodec.encodeAuthFrame(confirmFrame),
        )
      val aad = step.aadPrefix.toByteArray(Charsets.US_ASCII) + transcriptHashCopy
      val encrypted =
        encryptAesGcmWithDirection(
          direction = step.direction,
          counter = step.reservedCounter,
          aad = aad,
          plaintext = plaintextOuterFrame,
        )

      nextOutboundCounter = step.reservedCounter + 1L
      advanceAfterOutboundHandshake(step)
      encrypted
    }

  fun decryptHandshakeConfirmation(
    step: BleHandshakeConfirmStep,
    encryptedUnit: ByteArray,
  ): BleAuthFrame =
    synchronized(stateLock) {
      ensureOpen()
      requireHandshakeNotTimedOut()
      validateExpectedInboundHandshakeStep(step)

      try {
        require(
          encryptedUnit.size in
            (BleProtocolConstants.AES_GCM_OVERHEAD_BYTES + BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES + 1)..
            BleProtocolConstants.MAX_ENCRYPTED_CONTROL_BYTES,
        ) {
          "Encrypted handshake control size ${encryptedUnit.size} out of bounds"
        }

        val counter = parseAndCheckInboundCounter(encryptedUnit, step.direction)
        require(counter == step.reservedCounter) {
          "Expected handshake counter ${step.reservedCounter} for $step, got $counter"
        }

        val aad = step.aadPrefix.toByteArray(Charsets.US_ASCII) + transcriptHashCopy
        val plaintextOuter =
          decryptAesGcm(
            direction = step.direction,
            encryptedUnit = encryptedUnit,
            aad = aad,
          )
        val decodedOuter =
          BleProtocolCodec.decodeOuterFrame(
            frameBytes = plaintextOuter,
            expectedMaxOuterBytes = BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES,
          )
        require(decodedOuter.frameType == BleFrameType.AUTH) {
          "Expected AUTH outer frame for $step, got ${decodedOuter.frameType}"
        }
        val authFrame = BleProtocolCodec.decodeAuthFrame(decodedOuter.payloadBytes)
        require(authFrame.variantCase == step.variantCase) {
          "Expected auth variant ${step.variantCase}, got ${authFrame.variantCase}"
        }

        val (magic, hash) = extractConfirmationFields(authFrame)
        require(magic.toByteArray().contentEquals(step.confirmMagic.toByteArray(Charsets.US_ASCII))) {
          "Invalid confirmation magic for $step"
        }
        require(MessageDigest.isEqual(hash.toByteArray(), transcriptHashCopy)) {
          "Confirmation transcript hash mismatch for $step"
        }

        lastAcceptedInboundCounter = counter
        advanceAfterInboundHandshake(step)
        authFrame
      } catch (t: Throwable) {
        // Fail closed on any tampered, replayed, or malformed peer confirmation frame.
        closeInternal()
        throw t
      }
    }

  fun encryptPostHandshakeFrame(
    characteristicRole: BleCharacteristicRole,
    streamId: Int,
    plaintextOuterFrame: ByteArray,
  ): ByteArray =
    synchronized(stateLock) {
      ensureReadyForTraffic()
      requireValidOutboundCharacteristic(characteristicRole)
      require(streamId in 0..BleProtocolConstants.MAX_STREAM_ID) {
        "streamId $streamId out of uint16 bounds"
      }

      val maxOuter = maxOuterBytesForCharacteristic(characteristicRole)
      require(plaintextOuterFrame.size in (BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES + 1)..maxOuter) {
        "Plaintext outer frame size ${plaintextOuterFrame.size} out of bounds for $characteristicRole (max=$maxOuter)"
      }

      val counter = nextOutboundCounter
      if (counter >= BleProtocolConstants.MAX_FRAMES_PER_SESSION.toLong()) {
        closeInternal()
        throw IllegalStateException(
          "MAX_FRAMES_PER_SESSION (${BleProtocolConstants.MAX_FRAMES_PER_SESSION}) reached for $role outbound traffic",
        )
      }

      val direction = outboundDirection()
      val aad = buildPostHandshakeAad(direction, counter, characteristicRole, streamId)
      val encrypted =
        encryptAesGcmWithDirection(
          direction = direction,
          counter = counter,
          aad = aad,
          plaintext = plaintextOuterFrame,
        )
      nextOutboundCounter = counter + 1L
      encrypted
    }

  fun decryptPostHandshakeFrame(
    characteristicRole: BleCharacteristicRole,
    streamId: Int,
    encryptedUnit: ByteArray,
  ): ByteArray =
    synchronized(stateLock) {
      ensureReadyForTraffic()
      requireValidInboundCharacteristic(characteristicRole)
      require(streamId in 0..BleProtocolConstants.MAX_STREAM_ID) {
        "streamId $streamId out of uint16 bounds"
      }

      try {
        val maxEncrypted = maxEncryptedBytesForCharacteristic(characteristicRole)
        val minEncrypted = BleProtocolConstants.AES_GCM_OVERHEAD_BYTES + BleProtocolConstants.OUTER_FRAME_OVERHEAD_BYTES + 1
        require(encryptedUnit.size in minEncrypted..maxEncrypted) {
          "Encrypted unit size ${encryptedUnit.size} out of bounds for $characteristicRole ($minEncrypted..$maxEncrypted)"
        }

        val direction = inboundDirection()
        val minPostHandshakeCounter =
          when (direction) {
            BleDirection.CLIENT_TO_SERVER -> BleProtocolConstants.HANDSHAKE_C2S_RESERVED_COUNTERS.toLong()
            BleDirection.SERVER_TO_CLIENT -> BleProtocolConstants.HANDSHAKE_S2C_RESERVED_COUNTERS.toLong()
          }
        val counter = parseAndCheckInboundCounter(encryptedUnit, direction)
        require(counter >= minPostHandshakeCounter) {
          "Counter $counter overlaps reserved handshake counters (< $minPostHandshakeCounter)"
        }

        val aad = buildPostHandshakeAad(direction, counter, characteristicRole, streamId)
        val plaintextOuter = decryptAesGcm(direction, encryptedUnit, aad)
        val maxOuter = maxOuterBytesForCharacteristic(characteristicRole)
        require(plaintextOuter.size <= maxOuter) {
          "Decrypted outer frame ${plaintextOuter.size} exceeds $maxOuter for $characteristicRole"
        }

        lastAcceptedInboundCounter = counter
        plaintextOuter
      } catch (t: Throwable) {
        // Fail closed on any GCM tamper, AAD mismatch, replay, or bounds failure.
        closeInternal()
        throw t
      }
    }

  override fun close() =
    synchronized(stateLock) {
      closeInternal()
    }

  private fun closeInternal() {
    closed = true
    c2sKey.fill(0)
    s2cKey.fill(0)
    sessionIdCopy.fill(0)
    transcriptHashCopy.fill(0)
    nextOutboundCounter = BleProtocolConstants.MAX_FRAMES_PER_SESSION.toLong()
    lastAcceptedInboundCounter = BleProtocolConstants.MAX_FRAMES_PER_SESSION.toLong()
  }

  private fun ensureOpen() {
    check(!closed) { "BleSessionCipher is closed" }
  }

  private fun requireHandshakeNotTimedOut() {
    val timedOut =
      !closed &&
        handshakeProgress != HandshakeProgress.SESSION_READY &&
        (clockMs() - createdAtMs) >= BleProtocolConstants.HANDSHAKE_TIMEOUT_MS
    if (timedOut) {
      closeInternal()
      throw IllegalStateException("BLE handshake timed out after ${BleProtocolConstants.HANDSHAKE_TIMEOUT_MS} ms")
    }
  }

  private fun ensureReadyForTraffic() {
    ensureOpen()
    check(handshakeProgress == HandshakeProgress.SESSION_READY) {
      "Session is not in SESSION_READY state (current=$handshakeProgress)"
    }
    val readyAt = sessionReadyAtMs
    if (readyAt == null || (clockMs() - readyAt) >= BleProtocolConstants.MAX_SESSION_DURATION_MS) {
      closeInternal()
      throw IllegalStateException(
        "BLE session duration limit (${BleProtocolConstants.MAX_SESSION_DURATION_MS} ms) exceeded; re-key required",
      )
    }
  }

  private fun outboundDirection(): BleDirection =
    when (role) {
      BleHandshakeRole.CLIENT -> BleDirection.CLIENT_TO_SERVER
      BleHandshakeRole.SERVER -> BleDirection.SERVER_TO_CLIENT
    }

  private fun inboundDirection(): BleDirection =
    when (role) {
      BleHandshakeRole.CLIENT -> BleDirection.SERVER_TO_CLIENT
      BleHandshakeRole.SERVER -> BleDirection.CLIENT_TO_SERVER
    }

  private fun validateExpectedOutboundHandshakeStep(step: BleHandshakeConfirmStep) {
    val valid =
      when (role) {
        BleHandshakeRole.SERVER ->
          (step == BleHandshakeConfirmStep.HELLO_CONFIRM && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM) ||
            (step == BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM_COMPLETE) ||
            (step == BleHandshakeConfirmStep.HELLO_SESSION_READY && handshakeProgress == HandshakeProgress.AWAITING_SESSION_READY)
        BleHandshakeRole.CLIENT ->
          (step == BleHandshakeConfirmStep.HELLO_CONFIRM_ACK && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM_ACK) ||
            (step == BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM_FINAL_ACK)
      }
    check(valid) {
      "Role $role cannot send $step in handshake state $handshakeProgress"
    }
  }

  private fun validateExpectedInboundHandshakeStep(step: BleHandshakeConfirmStep) {
    val valid =
      when (role) {
        BleHandshakeRole.CLIENT ->
          (step == BleHandshakeConfirmStep.HELLO_CONFIRM && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM) ||
            (step == BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM_COMPLETE) ||
            (step == BleHandshakeConfirmStep.HELLO_SESSION_READY && handshakeProgress == HandshakeProgress.AWAITING_SESSION_READY)
        BleHandshakeRole.SERVER ->
          (step == BleHandshakeConfirmStep.HELLO_CONFIRM_ACK && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM_ACK) ||
            (step == BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK && handshakeProgress == HandshakeProgress.AWAITING_CONFIRM_FINAL_ACK)
      }
    check(valid) {
      "Role $role cannot receive $step in handshake state $handshakeProgress"
    }
  }

  private fun advanceAfterOutboundHandshake(step: BleHandshakeConfirmStep) {
    handshakeProgress =
      when (step) {
        BleHandshakeConfirmStep.HELLO_CONFIRM -> HandshakeProgress.AWAITING_CONFIRM_ACK
        BleHandshakeConfirmStep.HELLO_CONFIRM_ACK -> HandshakeProgress.AWAITING_CONFIRM_COMPLETE
        BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE -> HandshakeProgress.AWAITING_CONFIRM_FINAL_ACK
        BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK -> HandshakeProgress.AWAITING_SESSION_READY
        BleHandshakeConfirmStep.HELLO_SESSION_READY -> {
          sessionReadyAtMs = clockMs()
          HandshakeProgress.SESSION_READY
        }
      }
  }

  private fun advanceAfterInboundHandshake(step: BleHandshakeConfirmStep) {
    handshakeProgress =
      when (step) {
        BleHandshakeConfirmStep.HELLO_CONFIRM -> HandshakeProgress.AWAITING_CONFIRM_ACK
        BleHandshakeConfirmStep.HELLO_CONFIRM_ACK -> HandshakeProgress.AWAITING_CONFIRM_COMPLETE
        BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE -> HandshakeProgress.AWAITING_CONFIRM_FINAL_ACK
        BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK -> HandshakeProgress.AWAITING_SESSION_READY
        BleHandshakeConfirmStep.HELLO_SESSION_READY -> {
          sessionReadyAtMs = clockMs()
          HandshakeProgress.SESSION_READY
        }
      }
  }

  private fun requireValidOutboundCharacteristic(characteristicRole: BleCharacteristicRole) {
    val allowed =
      when (role) {
        BleHandshakeRole.CLIENT ->
          characteristicRole == BleCharacteristicRole.INVENTORY ||
            characteristicRole == BleCharacteristicRole.DATA_RX ||
            characteristicRole == BleCharacteristicRole.TRANSFER_ACK
        BleHandshakeRole.SERVER ->
          characteristicRole == BleCharacteristicRole.INVENTORY ||
            characteristicRole == BleCharacteristicRole.DATA_TX ||
            characteristicRole == BleCharacteristicRole.TRANSFER_ACK
      }
    require(allowed) { "Role $role cannot encrypt outbound frame for $characteristicRole" }
  }

  private fun requireValidInboundCharacteristic(characteristicRole: BleCharacteristicRole) {
    val allowed =
      when (role) {
        BleHandshakeRole.CLIENT ->
          characteristicRole == BleCharacteristicRole.INVENTORY ||
            characteristicRole == BleCharacteristicRole.DATA_TX ||
            characteristicRole == BleCharacteristicRole.TRANSFER_ACK
        BleHandshakeRole.SERVER ->
          characteristicRole == BleCharacteristicRole.INVENTORY ||
            characteristicRole == BleCharacteristicRole.DATA_RX ||
            characteristicRole == BleCharacteristicRole.TRANSFER_ACK
      }
    require(allowed) { "Role $role cannot decrypt inbound frame for $characteristicRole" }
  }

  private fun maxOuterBytesForCharacteristic(characteristicRole: BleCharacteristicRole): Int =
    when (characteristicRole) {
      BleCharacteristicRole.DATA_TX,
      BleCharacteristicRole.DATA_RX,
      -> BleProtocolConstants.MAX_OUTER_WIRE_FRAME_BYTES
      BleCharacteristicRole.INVENTORY,
      BleCharacteristicRole.TRANSFER_ACK,
      BleCharacteristicRole.PEER_AUTH,
      -> BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES
    }

  private fun maxEncryptedBytesForCharacteristic(characteristicRole: BleCharacteristicRole): Int =
    when (characteristicRole) {
      BleCharacteristicRole.DATA_TX,
      BleCharacteristicRole.DATA_RX,
      -> BleProtocolConstants.MAX_ENCRYPTED_LINK_UNIT_BYTES
      BleCharacteristicRole.INVENTORY,
      BleCharacteristicRole.TRANSFER_ACK,
      BleCharacteristicRole.PEER_AUTH,
      -> BleProtocolConstants.MAX_ENCRYPTED_CONTROL_BYTES
    }

  private fun keyForDirection(direction: BleDirection): ByteArray =
    when (direction) {
      BleDirection.CLIENT_TO_SERVER -> c2sKey
      BleDirection.SERVER_TO_CLIENT -> s2cKey
    }

  private fun buildNonce(
    direction: BleDirection,
    counter: Long,
  ): ByteArray {
    val nonce = ByteArray(BleProtocolConstants.AES_GCM_NONCE_BYTES)
    System.arraycopy(direction.prefixBytes, 0, nonce, 0, BleProtocolConstants.DIRECTION_PREFIX_BYTES)
    ByteBuffer
      .wrap(nonce, BleProtocolConstants.DIRECTION_PREFIX_BYTES, Long.SIZE_BYTES)
      .order(ByteOrder.BIG_ENDIAN)
      .putLong(counter)
    return nonce
  }

  private fun parseAndCheckInboundCounter(
    encryptedUnit: ByteArray,
    expectedDirection: BleDirection,
  ): Long {
    val prefix = encryptedUnit.copyOfRange(0, BleProtocolConstants.DIRECTION_PREFIX_BYTES)
    require(MessageDigest.isEqual(prefix, expectedDirection.prefixBytes)) {
      "Nonce direction prefix mismatch (expected ${expectedDirection.name})"
    }
    val counter =
      ByteBuffer
        .wrap(encryptedUnit, BleProtocolConstants.DIRECTION_PREFIX_BYTES, Long.SIZE_BYTES)
        .order(ByteOrder.BIG_ENDIAN)
        .long
    require(counter in 0L until BleProtocolConstants.MAX_FRAMES_PER_SESSION.toLong()) {
      "Frame counter $counter out of session bounds (0..${BleProtocolConstants.MAX_FRAMES_PER_SESSION - 1})"
    }
    require(counter > lastAcceptedInboundCounter) {
      "Non-monotonic or replayed frame counter: $counter (lastAccepted=$lastAcceptedInboundCounter)"
    }
    return counter
  }

  private fun buildPostHandshakeAad(
    direction: BleDirection,
    counter: Long,
    characteristicRole: BleCharacteristicRole,
    streamId: Int,
  ): ByteArray {
    val tag = BleProtocolConstants.POST_HANDSHAKE_AAD_TAG.toByteArray(Charsets.US_ASCII)
    val aad =
      ByteArray(
        tag.size +
          BleProtocolConstants.SESSION_KEY_ID_BYTES +
          BleProtocolConstants.SHA256_HASH_BYTES +
          BleProtocolConstants.DIRECTION_PREFIX_BYTES +
          Long.SIZE_BYTES +
          1 +
          Short.SIZE_BYTES,
      )
    val buf = ByteBuffer.wrap(aad).order(ByteOrder.BIG_ENDIAN)
    buf.put(tag)
    buf.put(sessionIdCopy)
    buf.put(transcriptHashCopy)
    buf.put(direction.prefixBytes)
    buf.putLong(counter)
    buf.put(characteristicRole.roleByte)
    buf.putShort((streamId and 0xFFFF).toShort())
    return aad
  }

  private fun encryptAesGcmWithDirection(
    direction: BleDirection,
    counter: Long,
    aad: ByteArray,
    plaintext: ByteArray,
  ): ByteArray {
    val nonce = buildNonce(direction, counter)
    val cipherTextWithTag =
      aesGcmEncrypt(
        key = keyForDirection(direction),
        nonce = nonce,
        aad = aad,
        plaintext = plaintext,
      )
    return nonce + cipherTextWithTag
  }

  private fun decryptAesGcm(
    direction: BleDirection,
    encryptedUnit: ByteArray,
    aad: ByteArray,
  ): ByteArray {
    val nonce = encryptedUnit.copyOfRange(0, BleProtocolConstants.AES_GCM_NONCE_BYTES)
    val cipherTextWithTag =
      encryptedUnit.copyOfRange(BleProtocolConstants.AES_GCM_NONCE_BYTES, encryptedUnit.size)
    return aesGcmDecrypt(
      key = keyForDirection(direction),
      nonce = nonce,
      aad = aad,
      cipherTextWithTag = cipherTextWithTag,
    )
  }

  private fun buildConfirmAuthFrame(step: BleHandshakeConfirmStep): BleAuthFrame {
    val magicBytes = ByteString.copyFrom(step.confirmMagic.toByteArray(Charsets.US_ASCII))
    val hashBytes = ByteString.copyFrom(transcriptHashCopy)
    val builder = BleAuthFrame.newBuilder()
    when (step) {
      BleHandshakeConfirmStep.HELLO_CONFIRM ->
        builder.setHelloConfirm(
          BleAuthFrame.HelloConfirm.newBuilder().setConfirmMagic(magicBytes).setTranscriptHash(hashBytes),
        )
      BleHandshakeConfirmStep.HELLO_CONFIRM_ACK ->
        builder.setHelloConfirmAck(
          BleAuthFrame.HelloConfirmAck.newBuilder().setConfirmMagic(magicBytes).setTranscriptHash(hashBytes),
        )
      BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE ->
        builder.setHelloConfirmComplete(
          BleAuthFrame.HelloConfirmComplete.newBuilder().setConfirmMagic(magicBytes).setTranscriptHash(hashBytes),
        )
      BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK ->
        builder.setHelloConfirmFinalAck(
          BleAuthFrame.HelloConfirmFinalAck.newBuilder().setConfirmMagic(magicBytes).setTranscriptHash(hashBytes),
        )
      BleHandshakeConfirmStep.HELLO_SESSION_READY ->
        builder.setHelloSessionReady(
          BleAuthFrame.HelloSessionReady.newBuilder().setConfirmMagic(magicBytes).setTranscriptHash(hashBytes),
        )
    }
    return builder.build()
  }

  private fun extractConfirmationFields(frame: BleAuthFrame): Pair<ByteString, ByteString> =
    when (frame.variantCase) {
      BleAuthFrame.VariantCase.HELLO_CONFIRM ->
        frame.helloConfirm.confirmMagic to frame.helloConfirm.transcriptHash
      BleAuthFrame.VariantCase.HELLO_CONFIRM_ACK ->
        frame.helloConfirmAck.confirmMagic to frame.helloConfirmAck.transcriptHash
      BleAuthFrame.VariantCase.HELLO_CONFIRM_COMPLETE ->
        frame.helloConfirmComplete.confirmMagic to frame.helloConfirmComplete.transcriptHash
      BleAuthFrame.VariantCase.HELLO_CONFIRM_FINAL_ACK ->
        frame.helloConfirmFinalAck.confirmMagic to frame.helloConfirmFinalAck.transcriptHash
      BleAuthFrame.VariantCase.HELLO_SESSION_READY ->
        frame.helloSessionReady.confirmMagic to frame.helloSessionReady.transcriptHash
      else -> throw IllegalArgumentException("Unexpected BleAuthFrame variant for confirmation: ${frame.variantCase}")
    }

  companion object {
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

    fun fromEcdhHandshake(
      role: BleHandshakeRole,
      localEphemeralKeyPair: EphemeralEcdhKeyPair,
      peerEphemeralPublicKeyDer: ByteArray,
      transcriptHash: ByteArray,
      sessionContext: ByteArray,
      clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ): BleSessionCipher {
      val sharedSecret = localEphemeralKeyPair.agreeSharedSecret(peerEphemeralPublicKeyDer)
      val keys =
        try {
          HkdfSha256.deriveSessionKeys(sharedSecret, transcriptHash, sessionContext)
        } finally {
          sharedSecret.fill(0)
        }
      return try {
        fromDerivedKeys(
          role = role,
          transcriptHash = transcriptHash,
          keys = keys,
          clockMs = clockMs,
        )
      } finally {
        keys.close()
      }
    }

    fun fromDerivedKeys(
      role: BleHandshakeRole,
      transcriptHash: ByteArray,
      keys: BleDerivedSessionKeys,
      clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ): BleSessionCipher {
      require(transcriptHash.size == BleProtocolConstants.SHA256_HASH_BYTES) {
        "transcriptHash must be ${BleProtocolConstants.SHA256_HASH_BYTES} bytes"
      }
      require(keys.kClientToServer.size == BleProtocolConstants.AES_KEY_BYTES) {
        "kClientToServer must be ${BleProtocolConstants.AES_KEY_BYTES} bytes"
      }
      require(keys.kServerToClient.size == BleProtocolConstants.AES_KEY_BYTES) {
        "kServerToClient must be ${BleProtocolConstants.AES_KEY_BYTES} bytes"
      }
      require(keys.sessionKeyId.size == BleProtocolConstants.SESSION_KEY_ID_BYTES) {
        "sessionKeyId must be ${BleProtocolConstants.SESSION_KEY_ID_BYTES} bytes"
      }
      return BleSessionCipher(
        role = role,
        transcriptHash = transcriptHash,
        kClientToServer = keys.kClientToServer,
        kServerToClient = keys.kServerToClient,
        sessionKeyId = keys.sessionKeyId,
        clockMs = clockMs,
      )
    }

    internal fun aesGcmEncrypt(
      key: ByteArray,
      nonce: ByteArray,
      aad: ByteArray,
      plaintext: ByteArray,
    ): ByteArray {
      require(key.size == BleProtocolConstants.AES_KEY_BYTES) { "AES key must be 32 bytes" }
      require(nonce.size == BleProtocolConstants.AES_GCM_NONCE_BYTES) { "GCM nonce must be 12 bytes" }
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(
        Cipher.ENCRYPT_MODE,
        SecretKeySpec(key, "AES"),
        GCMParameterSpec(BleProtocolConstants.AES_GCM_TAG_BITS, nonce),
      )
      if (aad.isNotEmpty()) {
        cipher.updateAAD(aad)
      }
      return cipher.doFinal(plaintext)
    }

    internal fun aesGcmDecrypt(
      key: ByteArray,
      nonce: ByteArray,
      aad: ByteArray,
      cipherTextWithTag: ByteArray,
    ): ByteArray {
      require(key.size == BleProtocolConstants.AES_KEY_BYTES) { "AES key must be 32 bytes" }
      require(nonce.size == BleProtocolConstants.AES_GCM_NONCE_BYTES) { "GCM nonce must be 12 bytes" }
      require(cipherTextWithTag.size >= BleProtocolConstants.AES_GCM_TAG_BYTES) {
        "Ciphertext too short to hold 16-byte GCM tag"
      }
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(
        Cipher.DECRYPT_MODE,
        SecretKeySpec(key, "AES"),
        GCMParameterSpec(BleProtocolConstants.AES_GCM_TAG_BITS, nonce),
      )
      if (aad.isNotEmpty()) {
        cipher.updateAAD(aad)
      }
      return cipher.doFinal(cipherTextWithTag)
    }
  }
}
