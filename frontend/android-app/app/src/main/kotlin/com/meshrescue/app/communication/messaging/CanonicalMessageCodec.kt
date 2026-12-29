package com.meshrescue.app.communication.messaging

import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.UserRole
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Deterministic, length-prefixed big-endian binary codec for canonical cryptographic signing,
 * byte-for-byte origin packet preservation, and pre-parse bounded payload encoding.
 */
object CanonicalMessageCodec {
  private val ORIGIN_TAG = "MESHRESCUE_V1_ORIGIN".toByteArray(Charsets.US_ASCII)
  private val HOP_TAG = "MESHRESCUE_V1_HOP".toByteArray(Charsets.US_ASCII)
  private val PAYLOAD_EMERGENCY_TAG = "MR_PAY_EMG_V1".toByteArray(Charsets.US_ASCII)
  private val PAYLOAD_ACK_TAG = "MR_PAY_ACK_V1".toByteArray(Charsets.US_ASCII)
  private val PAYLOAD_STATUS_UPDATE_TAG = "MR_PAY_STS_V1".toByteArray(Charsets.US_ASCII)

  const val MAX_ENVELOPE_BYTES = 65_536
  const val MAX_BLE_ENVELOPE_BYTES = 4_096
  const val MAX_PAYLOAD_BYTES = 32_768
  const val MAX_CERT_BYTES = 2_048
  const val MAX_DEVICE_ID_BYTES = 64
  const val MAX_LOCATION_CHARS = 256
  const val MAX_DETAILS_CHARS = 2_000
  const val MAX_AFFECTED_PEOPLE = 10_000

  fun encodeOriginPreImage(
    protocolVersion: Int,
    messageId: String,
    correlationRequestId: String,
    originDeviceId: String,
    originPublicKey: ByteArray,
    senderRole: UserRole,
    authorityCert: ByteArray?,
    messageType: MessageType,
    priority: MessagePriority,
    originCreatedAtEpochMs: Long,
    initialTtlSeconds: Long,
    maxHops: Int,
    sequenceNumber: Long,
    payloadBytes: ByteArray,
  ): ByteArray {
    val certBytes = authorityCert ?: ByteArray(0)
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(ORIGIN_TAG)
      out.writeInt(protocolVersion)
      out.write(UuidV7Generator.toBytes(messageId))
      out.write(UuidV7Generator.toBytes(correlationRequestId))
      writeSizedString(out, originDeviceId, MAX_DEVICE_ID_BYTES)
      writeSizedBytes(out, originPublicKey, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      out.writeByte(senderRole.ordinal)
      writeSizedBytes(out, certBytes, MAX_CERT_BYTES)
      out.writeByte(messageType.ordinal)
      out.writeByte(priority.rank)
      out.writeLong(originCreatedAtEpochMs)
      out.writeLong(initialTtlSeconds)
      out.writeInt(maxHops)
      out.writeLong(sequenceNumber)
      writeIntSizedBytes(out, payloadBytes, MAX_PAYLOAD_BYTES)
    }
    return baos.toByteArray()
  }

  fun encodeOriginPreImage(packet: OriginSignedPacket): ByteArray =
    encodeOriginPreImage(
      protocolVersion = packet.protocolVersion,
      messageId = packet.messageId,
      correlationRequestId = packet.correlationRequestId,
      originDeviceId = packet.originDeviceId,
      originPublicKey = packet.originPublicKey,
      senderRole = packet.senderRole,
      authorityCert = packet.authorityCert,
      messageType = packet.messageType,
      priority = packet.priority,
      originCreatedAtEpochMs = packet.originCreatedAtEpochMs,
      initialTtlSeconds = packet.initialTtlSeconds,
      maxHops = packet.maxHops,
      sequenceNumber = packet.sequenceNumber,
      payloadBytes = packet.payloadBytes,
    )

  fun encodeHopPreImage(
    messageId: String,
    hopCount: Int,
    remainingTtlSeconds: Long,
    relayerDeviceId: String,
    relayerPublicKey: ByteArray,
    previousHopHeaderHash: ByteArray,
  ): ByteArray {
    require(previousHopHeaderHash.size == 32) {
      "previousHopHeaderHash must be 32 bytes, was ${previousHopHeaderHash.size}"
    }
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(HOP_TAG)
      out.write(UuidV7Generator.toBytes(messageId))
      out.writeInt(hopCount)
      out.writeLong(remainingTtlSeconds)
      writeSizedString(out, relayerDeviceId, MAX_DEVICE_ID_BYTES)
      writeSizedBytes(out, relayerPublicKey, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      out.write(previousHopHeaderHash)
    }
    return baos.toByteArray()
  }

  fun encodeOriginPacket(packet: OriginSignedPacket): ByteArray {
    val preImage = encodeOriginPreImage(packet)
    val baos = ByteArrayOutputStream(preImage.size + packet.originSignature.size + 4)
    DataOutputStream(baos).use { out ->
      out.write(preImage)
      writeSizedBytes(out, packet.originSignature, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
    }
    val encoded = baos.toByteArray()
    require(encoded.size <= MAX_ENVELOPE_BYTES) {
      "Encoded origin packet exceeds max size: ${encoded.size}"
    }
    return encoded
  }

  fun decodeOriginPacket(bytes: ByteArray): OriginSignedPacket {
    require(bytes.isNotEmpty() && bytes.size <= MAX_ENVELOPE_BYTES) {
      "Origin packet size out of bounds: ${bytes.size}"
    }
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      val tag = ByteArray(ORIGIN_TAG.size)
      input.readFully(tag)
      require(tag.contentEquals(ORIGIN_TAG)) { "Invalid origin packet tag" }

      val protocolVersion = input.readInt()
      require(protocolVersion == OriginSignedPacket.PROTOCOL_VERSION_1) {
        "Unsupported protocol version: $protocolVersion"
      }
      val messageId = readUuid(input)
      val correlationRequestId = readUuid(input)
      val originDeviceId = readSizedString(input, MAX_DEVICE_ID_BYTES)
      val originPublicKey = readSizedBytes(input, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      val senderRole = readEnum(input.readUnsignedByte(), UserRole.entries, "UserRole")
      val rawCert = readSizedBytes(input, MAX_CERT_BYTES)
      val authorityCert = if (rawCert.isEmpty()) null else rawCert
      val messageType = readEnum(input.readUnsignedByte(), MessageType.entries, "MessageType")
      val priorityRank = input.readUnsignedByte()
      val priority =
        MessagePriority.entries.firstOrNull { it.rank == priorityRank }
          ?: throw IllegalArgumentException("Invalid MessagePriority rank: $priorityRank")
      val originCreatedAtEpochMs = input.readLong()
      val initialTtlSeconds = input.readLong()
      val maxHops = input.readInt()
      val sequenceNumber = input.readLong()
      val payloadBytes = readIntSizedBytes(input, MAX_PAYLOAD_BYTES)
      val originSignature = readSizedBytes(input, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
      require(input.available() == 0) { "Trailing bytes in origin packet" }

      return OriginSignedPacket(
        protocolVersion = protocolVersion,
        messageId = messageId,
        correlationRequestId = correlationRequestId,
        originDeviceId = originDeviceId,
        originPublicKey = originPublicKey,
        senderRole = senderRole,
        authorityCert = authorityCert,
        messageType = messageType,
        priority = priority,
        originCreatedAtEpochMs = originCreatedAtEpochMs,
        initialTtlSeconds = initialTtlSeconds,
        maxHops = maxHops,
        sequenceNumber = sequenceNumber,
        payloadBytes = payloadBytes,
        originSignature = originSignature,
      )
    }
  }

  fun encodeMutableHopHeader(
    messageId: String,
    header: MutableHopHeader,
  ): ByteArray {
    val preImage =
      encodeHopPreImage(
        messageId = messageId,
        hopCount = header.hopCount,
        remainingTtlSeconds = header.remainingTtlSeconds,
        relayerDeviceId = header.relayerDeviceId,
        relayerPublicKey = header.relayerPublicKey,
        previousHopHeaderHash = header.previousHopHeaderHash,
      )
    val baos = ByteArrayOutputStream(preImage.size + header.hopSignature.size + 4)
    DataOutputStream(baos).use { out ->
      out.write(preImage)
      writeSizedBytes(out, header.hopSignature, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
    }
    return baos.toByteArray()
  }

  fun encodeEmergencyPayload(request: EmergencyRequest): ByteArray {
    val location = request.locationNote.trim()
    val details = request.details.trim()
    require(location.length in 1..MAX_LOCATION_CHARS) { "Location note length out of bounds" }
    require(details.length in 1..MAX_DETAILS_CHARS) { "Details length out of bounds" }
    require(request.affectedPeople in 1..MAX_AFFECTED_PEOPLE) { "Affected count out of bounds" }

    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(PAYLOAD_EMERGENCY_TAG)
      out.write(UuidV7Generator.toBytes(request.id))
      out.writeByte(request.category.ordinal)
      out.writeByte(request.severity.ordinal)
      out.writeInt(request.affectedPeople)
      writeSizedString(out, location, MAX_LOCATION_CHARS * 4)
      writeSizedString(out, details, MAX_DETAILS_CHARS * 4)
      out.writeByte(request.status.ordinal)
      out.writeLong(request.updatedAtEpochMs)
    }
    return baos.toByteArray()
  }

  fun decodeEmergencyPayload(bytes: ByteArray): EmergencyPayload {
    require(bytes.isNotEmpty() && bytes.size <= MAX_PAYLOAD_BYTES) {
      "Emergency payload out of bounds: ${bytes.size}"
    }
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      val tag = ByteArray(PAYLOAD_EMERGENCY_TAG.size)
      input.readFully(tag)
      require(tag.contentEquals(PAYLOAD_EMERGENCY_TAG)) { "Invalid emergency payload tag" }

      val requestId = readUuid(input)
      val category = readEnum(input.readUnsignedByte(), EmergencyCategory.entries, "Category")
      val severity = readEnum(input.readUnsignedByte(), EmergencySeverity.entries, "Severity")
      val affectedPeople = input.readInt()
      require(affectedPeople in 1..MAX_AFFECTED_PEOPLE) { "Affected count out of bounds" }
      val locationNote = readSizedString(input, MAX_LOCATION_CHARS * 4)
      require(locationNote.length <= MAX_LOCATION_CHARS) { "Location length exceeded" }
      val details = readSizedString(input, MAX_DETAILS_CHARS * 4)
      require(details.length <= MAX_DETAILS_CHARS) { "Details length exceeded" }
      val status = readEnum(input.readUnsignedByte(), EmergencyStatus.entries, "Status")
      val updatedAtEpochMs = input.readLong()
      require(input.available() == 0) { "Trailing bytes in emergency payload" }

      return EmergencyPayload(
        requestId = requestId,
        category = category,
        severity = severity,
        affectedPeople = affectedPeople,
        locationNote = locationNote,
        details = details,
        status = status,
        updatedAtEpochMs = updatedAtEpochMs,
      )
    }
  }

  fun encodeAckPayload(ack: DeliveryAckPayload): ByteArray {
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(PAYLOAD_ACK_TAG)
      out.write(UuidV7Generator.toBytes(ack.targetMessageId))
      out.write(UuidV7Generator.toBytes(ack.correlationRequestId))
      writeSizedString(out, ack.targetOriginDeviceId, MAX_DEVICE_ID_BYTES)
      out.writeByte(ack.ackType.ordinal)
      out.writeLong(ack.ackCreatedAtEpochMs)
    }
    return baos.toByteArray()
  }

  fun decodeAckPayload(bytes: ByteArray): DeliveryAckPayload {
    require(bytes.isNotEmpty() && bytes.size <= MAX_PAYLOAD_BYTES) {
      "ACK payload out of bounds: ${bytes.size}"
    }
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      val tag = ByteArray(PAYLOAD_ACK_TAG.size)
      input.readFully(tag)
      require(tag.contentEquals(PAYLOAD_ACK_TAG)) { "Invalid ACK payload tag" }

      val targetMessageId = readUuid(input)
      val correlationRequestId = readUuid(input)
      val targetOriginDeviceId = readSizedString(input, MAX_DEVICE_ID_BYTES)
      val ackType = readEnum(input.readUnsignedByte(), AckType.entries, "AckType")
      val ackCreatedAtEpochMs = input.readLong()
      require(input.available() == 0) { "Trailing bytes in ACK payload" }

      return DeliveryAckPayload(
        targetMessageId = targetMessageId,
        correlationRequestId = correlationRequestId,
        targetOriginDeviceId = targetOriginDeviceId,
        ackType = ackType,
        ackCreatedAtEpochMs = ackCreatedAtEpochMs,
      )
    }
  }

  fun encodeStatusUpdatePayload(update: StatusUpdatePayload): ByteArray {
    require(update.targetOriginDeviceId.isNotBlank()) {
      "targetOriginDeviceId must not be blank"
    }
    require(
      update.status == EmergencyStatus.ACKNOWLEDGED ||
        update.status == EmergencyStatus.IN_PROGRESS ||
        update.status == EmergencyStatus.RESOLVED,
    ) {
      "Unsupported responder status update state: ${update.status}"
    }
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(PAYLOAD_STATUS_UPDATE_TAG)
      out.write(UuidV7Generator.toBytes(update.correlationRequestId))
      out.write(UuidV7Generator.toBytes(update.targetOriginMessageId))
      writeSizedString(out, update.targetOriginDeviceId, MAX_DEVICE_ID_BYTES)
      out.writeByte(update.status.ordinal)
      out.writeLong(update.updatedAtEpochMs)
    }
    return baos.toByteArray()
  }

  fun decodeStatusUpdatePayload(bytes: ByteArray): StatusUpdatePayload {
    require(bytes.isNotEmpty() && bytes.size <= MAX_PAYLOAD_BYTES) {
      "Status update payload out of bounds: ${bytes.size}"
    }
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      val tag = ByteArray(PAYLOAD_STATUS_UPDATE_TAG.size)
      input.readFully(tag)
      require(tag.contentEquals(PAYLOAD_STATUS_UPDATE_TAG)) { "Invalid status update payload tag" }

      val correlationRequestId = readUuid(input)
      val targetOriginMessageId = readUuid(input)
      val targetOriginDeviceId = readSizedString(input, MAX_DEVICE_ID_BYTES)
      require(targetOriginDeviceId.isNotBlank()) { "targetOriginDeviceId must not be blank" }
      val status = readEnum(input.readUnsignedByte(), EmergencyStatus.entries, "Status")
      val updatedAtEpochMs = input.readLong()
      require(input.available() == 0) { "Trailing bytes in status update payload" }

      return StatusUpdatePayload(
        correlationRequestId = correlationRequestId,
        targetOriginMessageId = targetOriginMessageId,
        targetOriginDeviceId = targetOriginDeviceId,
        status = status,
        updatedAtEpochMs = updatedAtEpochMs,
      )
    }
  }

  private fun writeSizedString(
    out: DataOutputStream,
    value: String,
    maxBytes: Int,
  ) {
    val utf8 = value.toByteArray(Charsets.UTF_8)
    writeSizedBytes(out, utf8, maxBytes)
  }

  private fun writeSizedBytes(
    out: DataOutputStream,
    bytes: ByteArray,
    maxBytes: Int,
  ) {
    require(bytes.size <= maxBytes) { "Field exceeds max $maxBytes bytes: ${bytes.size}" }
    out.writeShort(bytes.size)
    out.write(bytes)
  }

  private fun writeIntSizedBytes(
    out: DataOutputStream,
    bytes: ByteArray,
    maxBytes: Int,
  ) {
    require(bytes.size <= maxBytes) { "Payload exceeds max $maxBytes bytes: ${bytes.size}" }
    out.writeInt(bytes.size)
    out.write(bytes)
  }

  private fun readUuid(input: DataInputStream): String {
    val bytes = ByteArray(16)
    input.readFully(bytes)
    return UuidV7Generator.fromBytes(bytes)
  }

  private fun readSizedString(
    input: DataInputStream,
    maxBytes: Int,
  ): String = readSizedBytes(input, maxBytes).toString(Charsets.UTF_8)

  private fun readSizedBytes(
    input: DataInputStream,
    maxBytes: Int,
  ): ByteArray {
    val len = input.readUnsignedShort()
    require(len <= maxBytes) { "Field length $len exceeds max $maxBytes" }
    val bytes = ByteArray(len)
    input.readFully(bytes)
    return bytes
  }

  private fun readIntSizedBytes(
    input: DataInputStream,
    maxBytes: Int,
  ): ByteArray {
    val len = input.readInt()
    require(len in 0..maxBytes) { "Payload length $len out of bounds 0..$maxBytes" }
    val bytes = ByteArray(len)
    input.readFully(bytes)
    return bytes
  }

  private fun <T : Enum<T>> readEnum(
    ordinal: Int,
    values: List<T>,
    name: String,
  ): T {
    require(ordinal in values.indices) { "Invalid $name ordinal: $ordinal" }
    return values[ordinal]
  }
}
