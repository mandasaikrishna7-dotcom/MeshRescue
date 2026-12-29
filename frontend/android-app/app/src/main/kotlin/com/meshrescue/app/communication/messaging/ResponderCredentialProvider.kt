package com.meshrescue.app.communication.messaging

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.InboundTrustState
import com.meshrescue.app.domain.model.UserRole

data class ResponderCredential(
  val assignedRole: UserRole,
  val authorityCertBytes: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ResponderCredential) return false
    return assignedRole == other.assignedRole && authorityCertBytes.contentEquals(other.authorityCertBytes)
  }

  override fun hashCode(): Int {
    var result = assignedRole.hashCode()
    result = 31 * result + authorityCertBytes.contentHashCode()
    return result
  }
}

interface ResponderCredentialProvider {
  suspend fun getResponderCredential(): ResponderCredential?
}

/**
 * Default safe provider used when no agency-issued responder certificate is provisioned on device.
 * Never fabricates or assumes a responder credential.
 */
object UnprovisionedResponderCredentialProvider : ResponderCredentialProvider {
  override suspend fun getResponderCredential(): ResponderCredential? = null
}

sealed interface ResponderAuthorityEvaluation {
  data class Verified(
    val assignedRole: UserRole,
    val authorityCertBytes: ByteArray,
  ) : ResponderAuthorityEvaluation

  data class Unavailable(val reason: String) : ResponderAuthorityEvaluation
}

/**
 * Explicitly validates a local device's [ResponderCredential] through [AuthorityTrustVerifier]
 * without trusting Settings role preview or unverified local UI state.
 */
class ResponderAuthorityValidator(
  private val credentialProvider: ResponderCredentialProvider,
  private val authorityVerifier: AuthorityTrustVerifier,
) {
  suspend fun evaluate(localSigner: MessageSigner): ResponderAuthorityEvaluation {
    val credential = credentialProvider.getResponderCredential()
      ?: return ResponderAuthorityEvaluation.Unavailable("No responder authority certificate provisioned")
    if (credential.authorityCertBytes.isEmpty()) {
      return ResponderAuthorityEvaluation.Unavailable("Responder authority certificate is empty")
    }
    if (credential.assignedRole != UserRole.VOLUNTEER && credential.assignedRole != UserRole.ADMIN) {
      return ResponderAuthorityEvaluation.Unavailable("Role ${credential.assignedRole} cannot hold responder authority")
    }

    val probeId = PROBE_UUID
    val probePacket =
      OriginSignedPacket(
        protocolVersion = OriginSignedPacket.PROTOCOL_VERSION_1,
        messageId = probeId,
        correlationRequestId = probeId,
        originDeviceId = localSigner.deviceId,
        originPublicKey = localSigner.publicKeyBytes,
        senderRole = credential.assignedRole,
        authorityCert = credential.authorityCertBytes,
        messageType = MessageType.DELIVERY_ACK,
        priority = MessagePriority.HIGH,
        originCreatedAtEpochMs = 1L,
        initialTtlSeconds = 60L,
        maxHops = 1,
        sequenceNumber = 1L,
        payloadBytes = ByteArray(0),
        originSignature = ByteArray(0),
      )

    val verification = authorityVerifier.evaluateAuthority(probePacket)
    if (verification.trustState != InboundTrustState.MESH_RECEIVED_VERIFIED_RESPONDER) {
      return ResponderAuthorityEvaluation.Unavailable(
        "Responder certificate failed agency trust verification",
      )
    }
    if (AuthorityCapability.RESPONDER_RECEIPT !in verification.capabilities) {
      return ResponderAuthorityEvaluation.Unavailable(
        "Responder certificate lacks RESPONDER_RECEIPT capability",
      )
    }

    return ResponderAuthorityEvaluation.Verified(
      assignedRole = credential.assignedRole,
      authorityCertBytes = credential.authorityCertBytes.copyOf(),
    )
  }

  companion object {
    private const val PROBE_UUID = "00000000-0000-7000-8000-000000000000"

    fun isValidTargetOriginMetadata(
      originMessageId: String,
      originDeviceId: String,
    ): Boolean {
      if (originMessageId.isBlank() || originDeviceId.isBlank()) return false
      if (originDeviceId.toByteArray(Charsets.UTF_8).size > CanonicalMessageCodec.MAX_DEVICE_ID_BYTES) {
        return false
      }
      return try {
        UuidV7Generator.toBytes(originMessageId)
        true
      } catch (_: Exception) {
        false
      }
    }
  }
}
