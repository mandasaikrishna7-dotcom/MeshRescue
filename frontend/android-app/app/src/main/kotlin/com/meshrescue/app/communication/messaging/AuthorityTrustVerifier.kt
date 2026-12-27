package com.meshrescue.app.communication.messaging

import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.UserRole
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

enum class AuthorityCapability(val bit: Int) {
  RESPONDER_RECEIPT(1 shl 0),
  GATEWAY_SYNC(1 shl 1),
  ;

  companion object {
    val ALL_BITS_MASK: Int = entries.fold(0) { acc, cap -> acc or cap.bit }

    fun toMask(capabilities: Set<AuthorityCapability>): Int =
      capabilities.fold(0) { acc, cap -> acc or cap.bit }

    fun fromMaskOrNull(mask: Int): Set<AuthorityCapability>? {
      if ((mask and ALL_BITS_MASK.inv()) != 0) return null
      return entries.filter { (mask and it.bit) != 0 }.toSet()
    }
  }
}

data class AuthorityVerificationResult(
  val trustState: InboundTrustState,
  val capabilities: Set<AuthorityCapability>,
)

interface AuthorityTrustVerifier {
  fun evaluateAuthority(packet: OriginSignedPacket): AuthorityVerificationResult

  fun evaluateTrust(packet: OriginSignedPacket): InboundTrustState =
    evaluateAuthority(packet).trustState
}

/**
 * Offline authority certificate verifier backed by bundled agency root public keys (X.509 DER).
 * Agency private keys are never embedded in the client application.
 */
class BundledAgencyTrustVerifier(
  private val bundledRootPublicKeys: List<ByteArray> = emptyList(),
  private val timeProvider: () -> Long = System::currentTimeMillis,
) : AuthorityTrustVerifier {

  override fun evaluateAuthority(packet: OriginSignedPacket): AuthorityVerificationResult {
    val certBytes = packet.authorityCert
    if (certBytes == null || certBytes.isEmpty()) {
      return UNVERIFIED
    }
    if (packet.senderRole != UserRole.VOLUNTEER && packet.senderRole != UserRole.ADMIN) {
      return UNVERIFIED
    }
    if (bundledRootPublicKeys.isEmpty()) {
      return UNVERIFIED
    }

    val cert = parseAuthorityCertOrNull(certBytes) ?: return UNVERIFIED
    if (cert.subjectDeviceId != packet.originDeviceId ||
      !cert.subjectPublicKey.contentEquals(packet.originPublicKey) ||
      cert.assignedRole != packet.senderRole
    ) {
      return UNVERIFIED
    }
    if (cert.assignedRole == UserRole.CITIZEN || cert.capabilities.isEmpty()) {
      return UNVERIFIED
    }

    val now = timeProvider()
    if (now < cert.issuedAtEpochMs || now > cert.expiresAtEpochMs) {
      return UNVERIFIED
    }

    val signedByTrustedRoot =
      bundledRootPublicKeys.any { rootPubKey ->
        EcdsaCryptoUtils.verifySignature(cert.canonicalBody, cert.rootSignature, rootPubKey)
      }

    if (!signedByTrustedRoot) {
      return UNVERIFIED
    }

    return AuthorityVerificationResult(
      trustState = InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER,
      capabilities = cert.capabilities,
    )
  }

  private fun parseAuthorityCertOrNull(bytes: ByteArray): ParsedAuthorityCert? =
    try {
      DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val magic = ByteArray(CERT_MAGIC_SIZE)
        input.readFully(magic)
        val isV2 = magic.contentEquals(CERT_MAGIC_V2)
        val isV1 = magic.contentEquals(CERT_MAGIC_V1)
        if (!isV2 && !isV1) return null

        val bodyLen = input.readInt()
        if (bodyLen <= 0 || bodyLen > CanonicalMessageCodec.MAX_CERT_BYTES) return null
        val body = ByteArray(bodyLen)
        input.readFully(body)

        val sigLen = input.readUnsignedShort()
        if (sigLen <= 0 || sigLen > EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES) return null
        val signature = ByteArray(sigLen)
        input.readFully(signature)
        if (input.available() != 0) return null

        DataInputStream(ByteArrayInputStream(body)).use { bodyIn ->
          val idLen = bodyIn.readUnsignedShort()
          if (idLen <= 0 || idLen > CanonicalMessageCodec.MAX_DEVICE_ID_BYTES) return null
          val subjectIdBytes = ByteArray(idLen)
          bodyIn.readFully(subjectIdBytes)

          val pubLen = bodyIn.readUnsignedShort()
          if (pubLen <= 0 || pubLen > EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES) return null
          val subjectPubKey = ByteArray(pubLen)
          bodyIn.readFully(subjectPubKey)

          val roleOrd = bodyIn.readUnsignedByte()
          if (roleOrd !in UserRole.entries.indices) return null
          val assignedRole = UserRole.entries[roleOrd]

          val capabilities =
            if (isV2) {
              val mask = bodyIn.readInt()
              AuthorityCapability.fromMaskOrNull(mask) ?: return null
            } else {
              // Legacy V1 certs never gain gateway synchronization authority.
              if (assignedRole == UserRole.VOLUNTEER || assignedRole == UserRole.ADMIN) {
                setOf(AuthorityCapability.RESPONDER_RECEIPT)
              } else {
                emptySet()
              }
            }

          val issuedAt = bodyIn.readLong()
          val expiresAt = bodyIn.readLong()
          if (bodyIn.available() != 0) return null

          ParsedAuthorityCert(
            subjectDeviceId = subjectIdBytes.toString(Charsets.UTF_8),
            subjectPublicKey = subjectPubKey,
            assignedRole = assignedRole,
            capabilities = capabilities,
            issuedAtEpochMs = issuedAt,
            expiresAtEpochMs = expiresAt,
            canonicalBody = body,
            rootSignature = signature,
          )
        }
      }
    } catch (_: Exception) {
      null
    }

  private class ParsedAuthorityCert(
    val subjectDeviceId: String,
    val subjectPublicKey: ByteArray,
    val assignedRole: UserRole,
    val capabilities: Set<AuthorityCapability>,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val canonicalBody: ByteArray,
    val rootSignature: ByteArray,
  )

  companion object {
    private const val CERT_MAGIC_SIZE = 10
    val CERT_MAGIC_V1 = "MR_CERT_V1".toByteArray(Charsets.US_ASCII)
    val CERT_MAGIC_V2 = "MR_CERT_V2".toByteArray(Charsets.US_ASCII)

    private val UNVERIFIED =
      AuthorityVerificationResult(
        trustState = InboundTrustState.MESH_RECEIVED_UNVERIFIED,
        capabilities = emptySet(),
      )

    fun buildSignedCertificate(
      subjectDeviceId: String,
      subjectPublicKey: ByteArray,
      assignedRole: UserRole,
      capabilities: Set<AuthorityCapability>,
      issuedAtEpochMs: Long,
      expiresAtEpochMs: Long,
      rootSigner: (ByteArray) -> ByteArray,
    ): ByteArray {
      require(assignedRole == UserRole.VOLUNTEER || assignedRole == UserRole.ADMIN) {
        "Authority certificates may only be issued to VOLUNTEER or ADMIN roles"
      }
      require(capabilities.isNotEmpty()) {
        "Authority certificate must specify at least one explicit capability"
      }
      val bodyOut = ByteArrayOutputStream()
      DataOutputStream(bodyOut).use { out ->
        val idUtf8 = subjectDeviceId.toByteArray(Charsets.UTF_8)
        out.writeShort(idUtf8.size)
        out.write(idUtf8)
        out.writeShort(subjectPublicKey.size)
        out.write(subjectPublicKey)
        out.writeByte(assignedRole.ordinal)
        out.writeInt(AuthorityCapability.toMask(capabilities))
        out.writeLong(issuedAtEpochMs)
        out.writeLong(expiresAtEpochMs)
      }
      return wrapCertificate(CERT_MAGIC_V2, bodyOut.toByteArray(), rootSigner)
    }

    fun buildLegacyV1Certificate(
      subjectDeviceId: String,
      subjectPublicKey: ByteArray,
      assignedRole: UserRole,
      issuedAtEpochMs: Long,
      expiresAtEpochMs: Long,
      rootSigner: (ByteArray) -> ByteArray,
    ): ByteArray {
      val bodyOut = ByteArrayOutputStream()
      DataOutputStream(bodyOut).use { out ->
        val idUtf8 = subjectDeviceId.toByteArray(Charsets.UTF_8)
        out.writeShort(idUtf8.size)
        out.write(idUtf8)
        out.writeShort(subjectPublicKey.size)
        out.write(subjectPublicKey)
        out.writeByte(assignedRole.ordinal)
        out.writeLong(issuedAtEpochMs)
        out.writeLong(expiresAtEpochMs)
      }
      return wrapCertificate(CERT_MAGIC_V1, bodyOut.toByteArray(), rootSigner)
    }

    private fun wrapCertificate(
      magic: ByteArray,
      body: ByteArray,
      rootSigner: (ByteArray) -> ByteArray,
    ): ByteArray {
      val signature = rootSigner(body)
      val fullOut = ByteArrayOutputStream()
      DataOutputStream(fullOut).use { out ->
        out.write(magic)
        out.writeInt(body.size)
        out.write(body)
        out.writeShort(signature.size)
        out.write(signature)
      }
      return fullOut.toByteArray()
    }
  }
}
