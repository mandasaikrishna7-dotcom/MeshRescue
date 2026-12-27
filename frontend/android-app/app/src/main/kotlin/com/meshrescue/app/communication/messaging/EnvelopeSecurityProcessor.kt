package com.meshrescue.app.communication.messaging

import com.meshrescue.app.domain.model.UserRole

sealed interface EnvelopeVerificationResult {
  data object Valid : EnvelopeVerificationResult

  data class Invalid(val reason: String) : EnvelopeVerificationResult
}

/**
 * Signs outbound origin packets, verifies incoming origin + hop signatures,
 * and constructs hash-chained forwarding headers while preserving the original signed packet byte-for-byte.
 */
class EnvelopeSecurityProcessor {

  fun createSignedEnvelope(
    messageId: String,
    correlationRequestId: String,
    senderRole: UserRole,
    authorityCert: ByteArray? = null,
    messageType: MessageType,
    priority: MessagePriority,
    originCreatedAtEpochMs: Long,
    initialTtlSeconds: Long,
    maxHops: Int,
    sequenceNumber: Long,
    payloadBytes: ByteArray,
    signer: MessageSigner,
  ): MeshEnvelope {
    require(initialTtlSeconds > 0) { "initialTtlSeconds must be positive" }
    require(maxHops >= 1) { "maxHops must be >= 1" }

    val originPreImage =
      CanonicalMessageCodec.encodeOriginPreImage(
        protocolVersion = OriginSignedPacket.PROTOCOL_VERSION_1,
        messageId = messageId,
        correlationRequestId = correlationRequestId,
        originDeviceId = signer.deviceId,
        originPublicKey = signer.publicKeyBytes,
        senderRole = senderRole,
        authorityCert = authorityCert,
        messageType = messageType,
        priority = priority,
        originCreatedAtEpochMs = originCreatedAtEpochMs,
        initialTtlSeconds = initialTtlSeconds,
        maxHops = maxHops,
        sequenceNumber = sequenceNumber,
        payloadBytes = payloadBytes,
      )
    val originSignature = signer.sign(originPreImage)
    val originPacket =
      OriginSignedPacket(
        protocolVersion = OriginSignedPacket.PROTOCOL_VERSION_1,
        messageId = messageId,
        correlationRequestId = correlationRequestId,
        originDeviceId = signer.deviceId,
        originPublicKey = signer.publicKeyBytes.copyOf(),
        senderRole = senderRole,
        authorityCert = authorityCert?.copyOf(),
        messageType = messageType,
        priority = priority,
        originCreatedAtEpochMs = originCreatedAtEpochMs,
        initialTtlSeconds = initialTtlSeconds,
        maxHops = maxHops,
        sequenceNumber = sequenceNumber,
        payloadBytes = payloadBytes.copyOf(),
        originSignature = originSignature,
      )
    val originRawBytes = CanonicalMessageCodec.encodeOriginPacket(originPacket)

    val prevHash = EcdsaCryptoUtils.sha256(originSignature)
    val hopPreImage =
      CanonicalMessageCodec.encodeHopPreImage(
        messageId = messageId,
        hopCount = 0,
        remainingTtlSeconds = initialTtlSeconds,
        relayerDeviceId = signer.deviceId,
        relayerPublicKey = signer.publicKeyBytes,
        previousHopHeaderHash = prevHash,
      )
    val hopSignature = signer.sign(hopPreImage)
    val hopHeader =
      MutableHopHeader(
        hopCount = 0,
        remainingTtlSeconds = initialTtlSeconds,
        relayerDeviceId = signer.deviceId,
        relayerPublicKey = signer.publicKeyBytes.copyOf(),
        previousHopHeaderHash = prevHash,
        hopSignature = hopSignature,
      )

    return MeshEnvelope(
      originPacket = originPacket,
      hopHeader = hopHeader,
      originPacketRawBytes = originRawBytes,
    )
  }

  fun forwardEnvelope(
    envelope: MeshEnvelope,
    newRemainingTtlSeconds: Long,
    relayerSigner: MessageSigner,
  ): MeshEnvelope {
    val origin = envelope.originPacket
    val currentHop = envelope.hopHeader
    val nextHopCount = currentHop.hopCount + 1
    require(nextHopCount <= origin.maxHops) {
      "Cannot forward beyond maxHops (${origin.maxHops})"
    }
    require(newRemainingTtlSeconds in 1..origin.initialTtlSeconds) {
      "Invalid forwarded TTL: $newRemainingTtlSeconds"
    }

    val preservedRawBytes =
      envelope.originPacketRawBytes ?: CanonicalMessageCodec.encodeOriginPacket(origin)
    val priorHopBytes =
      CanonicalMessageCodec.encodeMutableHopHeader(origin.messageId, currentHop)
    val chainedHash = EcdsaCryptoUtils.sha256(priorHopBytes)

    val nextHopPreImage =
      CanonicalMessageCodec.encodeHopPreImage(
        messageId = origin.messageId,
        hopCount = nextHopCount,
        remainingTtlSeconds = newRemainingTtlSeconds,
        relayerDeviceId = relayerSigner.deviceId,
        relayerPublicKey = relayerSigner.publicKeyBytes,
        previousHopHeaderHash = chainedHash,
      )
    val nextHopSignature = relayerSigner.sign(nextHopPreImage)

    return MeshEnvelope(
      originPacket = origin,
      hopHeader =
        MutableHopHeader(
          hopCount = nextHopCount,
          remainingTtlSeconds = newRemainingTtlSeconds,
          relayerDeviceId = relayerSigner.deviceId,
          relayerPublicKey = relayerSigner.publicKeyBytes.copyOf(),
          previousHopHeaderHash = chainedHash,
          hopSignature = nextHopSignature,
        ),
      originPacketRawBytes = preservedRawBytes,
    )
  }

  fun verifyEnvelope(envelope: MeshEnvelope): EnvelopeVerificationResult {
    val origin = envelope.originPacket
    val hop = envelope.hopHeader

    if (origin.initialTtlSeconds <= 0L) {
      return EnvelopeVerificationResult.Invalid("Invalid initial TTL: ${origin.initialTtlSeconds}")
    }
    if (origin.maxHops < 1) {
      return EnvelopeVerificationResult.Invalid("Invalid maxHops: ${origin.maxHops}")
    }
    if (hop.hopCount < 0 || hop.hopCount > origin.maxHops) {
      return EnvelopeVerificationResult.Invalid(
        "Hop count ${hop.hopCount} exceeds maxHops ${origin.maxHops}",
      )
    }
    if (hop.remainingTtlSeconds <= 0L || hop.remainingTtlSeconds > origin.initialTtlSeconds) {
      return EnvelopeVerificationResult.Invalid(
        "Remaining TTL ${hop.remainingTtlSeconds} out of bounds (1..${origin.initialTtlSeconds})",
      )
    }
    if (hop.previousHopHeaderHash.size != 32) {
      return EnvelopeVerificationResult.Invalid("Invalid previousHopHeaderHash length")
    }

    val expectedOriginId = EcdsaCryptoUtils.deriveDeviceId(origin.originPublicKey)
    if (origin.originDeviceId != expectedOriginId) {
      return EnvelopeVerificationResult.Invalid("Origin device ID does not match public key")
    }

    val expectedRelayerId = EcdsaCryptoUtils.deriveDeviceId(hop.relayerPublicKey)
    if (hop.relayerDeviceId != expectedRelayerId) {
      return EnvelopeVerificationResult.Invalid("Relayer device ID does not match public key")
    }

    if (hop.hopCount == 0) {
      if (hop.relayerDeviceId != origin.originDeviceId) {
        return EnvelopeVerificationResult.Invalid("Hop 0 relayer must match origin")
      }
      val expectedHop0Hash = EcdsaCryptoUtils.sha256(origin.originSignature)
      if (!hop.previousHopHeaderHash.contentEquals(expectedHop0Hash)) {
        return EnvelopeVerificationResult.Invalid("Hop 0 previousHopHeaderHash mismatch")
      }
    }

    val rawBytes = envelope.originPacketRawBytes
    if (rawBytes != null) {
      val decodedFromRaw =
        try {
          CanonicalMessageCodec.decodeOriginPacket(rawBytes)
        } catch (e: Exception) {
          return EnvelopeVerificationResult.Invalid("Corrupt originPacketRawBytes: ${e.message}")
        }
      if (decodedFromRaw != origin) {
        return EnvelopeVerificationResult.Invalid("originPacketRawBytes does not match originPacket")
      }
    }

    val originPreImage = CanonicalMessageCodec.encodeOriginPreImage(origin)
    if (!EcdsaCryptoUtils.verifySignature(originPreImage, origin.originSignature, origin.originPublicKey)) {
      return EnvelopeVerificationResult.Invalid("Invalid origin ECDSA signature")
    }

    val hopPreImage =
      CanonicalMessageCodec.encodeHopPreImage(
        messageId = origin.messageId,
        hopCount = hop.hopCount,
        remainingTtlSeconds = hop.remainingTtlSeconds,
        relayerDeviceId = hop.relayerDeviceId,
        relayerPublicKey = hop.relayerPublicKey,
        previousHopHeaderHash = hop.previousHopHeaderHash,
      )
    if (!EcdsaCryptoUtils.verifySignature(hopPreImage, hop.hopSignature, hop.relayerPublicKey)) {
      return EnvelopeVerificationResult.Invalid("Invalid hop ECDSA signature")
    }

    return EnvelopeVerificationResult.Valid
  }
}
