package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.bluetooth.proto.BleInventoryFrame
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckFrame
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckStatus
import com.meshrescue.app.communication.messaging.IncomingMessageOutcome
import com.meshrescue.app.communication.messaging.MeshEnvelope
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageType
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class PendingOutboundTransfer(
  val messageId: String,
  val correlationRequestId: String,
  val originDeviceId: String,
  val currentRetryCount: Int = 0,
)

data class PreparedOutboundInventory(
  val summaryFrames: List<BleInventoryFrame>,
  val eligibleEnvelopesById: Map<String, MeshEnvelope>,
  val inventoryDigest32: Int,
)

sealed interface WantIdsSelectionResult {
  data class Wanted(
    val requestedIds: List<String>,
    val wantIdsFrame: BleInventoryFrame,
  ) : WantIdsSelectionResult

  data object NoneNeeded : WantIdsSelectionResult

  data object RoundLimitExceeded : WantIdsSelectionResult
}

sealed interface WantIdsResolutionResult {
  data class Approved(
    val envelopesToSend: List<MeshEnvelope>,
  ) : WantIdsResolutionResult

  data class RejectedProtocolViolation(
    val reason: String,
  ) : WantIdsResolutionResult
}

sealed interface TransferAckHandlingResult {
  data class ConfirmedRelay(
    val messageId: String,
    val status: BleTransferAckStatus,
  ) : TransferAckHandlingResult

  data class ScheduledRetry(
    val messageId: String,
    val status: BleTransferAckStatus,
  ) : TransferAckHandlingResult

  data class ProtocolViolation(
    val reason: String,
  ) : TransferAckHandlingResult
}

data class IncomingEnvelopeResult(
  val messageId: String,
  val outcome: IncomingMessageOutcome,
  val ackFrame: BleTransferAckFrame,
)

/**
 * Integrates [MeshRouter] with bounded Stage 2C BLE inventory negotiation, envelope wire
 * framing, and link-level transfer acknowledgement accounting.
 *
 * Guarantees:
 * - Reuses [MeshRouter.getNextOutboundBatch], [MeshRouter.shouldSendToPeer],
 *   [MeshRouter.processIncomingEnvelope], [MeshRouter.recordPeerRelaySuccess], and
 *   [MeshRouter.scheduleTransferRetry] without duplicating routing or TTL logic.
 * - Never exposes ineligible or already-relayed records in `INVENTORY_SUMMARY` or `WANT_IDS`.
 * - Preserves `origin_packet_raw_bytes` verbatim across wire encoding/decoding.
 * - Treats `BleTransferAckFrame` strictly as link-level relay confirmation, never marking
 *   responder or gateway end-to-end delivery.
 */
class BleInventorySyncAdapter(
  private val meshRouter: MeshRouter,
  private val localDeviceId: String,
  private val isMessageAlreadyKnown: suspend (String) -> Boolean = { false },
) {
  init {
    require(localDeviceId.isNotBlank()) { "localDeviceId must not be blank" }
  }

  suspend fun prepareOutboundInventory(
    verifiedPeerDeviceId: String,
    pageSize: Int = BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME,
    batchLimit: Int = DEFAULT_OUTBOUND_BATCH_LIMIT,
  ): PreparedOutboundInventory {
    require(verifiedPeerDeviceId.isNotBlank()) { "verifiedPeerDeviceId must not be blank" }
    require(pageSize in 1..BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
      "pageSize must be in 1..${BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME}, was $pageSize"
    }
    require(batchLimit in 1..BleProtocolConstants.MAX_WANT_IDS_PER_SESSION) {
      "batchLimit must be in 1..${BleProtocolConstants.MAX_WANT_IDS_PER_SESSION}, was $batchLimit"
    }

    val batch = meshRouter.getNextOutboundBatch(limit = batchLimit)
    val eligibleEnvelopes = LinkedHashMap<String, MeshEnvelope>()
    val criticalOrAckIds = mutableListOf<String>()
    val candidateIds = mutableListOf<String>()

    for (envelope in batch) {
      val messageId = envelope.originPacket.messageId
      if (!meshRouter.shouldSendToPeer(messageId, verifiedPeerDeviceId)) continue
      if (eligibleEnvelopes.containsKey(messageId)) continue
      eligibleEnvelopes[messageId] = envelope

      val isCriticalOrAck =
        envelope.originPacket.priority == MessagePriority.CRITICAL ||
          envelope.originPacket.messageType == MessageType.DELIVERY_ACK
      if (isCriticalOrAck) {
        criticalOrAckIds.add(messageId)
      } else {
        candidateIds.add(messageId)
      }
    }

    val digest32 = computeInventoryDigest32(eligibleEnvelopes.keys)
    val taggedIds =
      criticalOrAckIds.map { id -> id to true } +
        candidateIds.map { id -> id to false }

    if (taggedIds.isEmpty()) {
      val emptySummary =
        BleInventoryFrame.newBuilder()
          .setSummary(
            BleInventoryFrame.InventorySummary.newBuilder()
              .setInventoryDigest32(digest32)
              .setPageIndex(0)
              .setHasMorePages(false),
          )
          .build()
      return PreparedOutboundInventory(
        summaryFrames = listOf(emptySummary),
        eligibleEnvelopesById = emptyMap(),
        inventoryDigest32 = digest32,
      )
    }

    val chunkedPages = taggedIds.chunked(pageSize)
    val summaryFrames =
      chunkedPages.mapIndexed { pageIndex, entries ->
        val summaryBuilder =
          BleInventoryFrame.InventorySummary.newBuilder()
            .setInventoryDigest32(digest32)
            .setPageIndex(pageIndex)
            .setHasMorePages(pageIndex < chunkedPages.lastIndex)

        for ((id, isCritical) in entries) {
          val binaryId = BleBinaryUuid.toByteString(id)
          if (isCritical) {
            summaryBuilder.addCriticalMessageIds(binaryId)
          } else {
            summaryBuilder.addCandidateMessageIds(binaryId)
          }
        }
        BleInventoryFrame.newBuilder().setSummary(summaryBuilder).build()
      }

    return PreparedOutboundInventory(
      summaryFrames = summaryFrames,
      eligibleEnvelopesById = eligibleEnvelopes,
      inventoryDigest32 = digest32,
    )
  }

  suspend fun buildWantIdsForSummary(
    summary: BleInventoryFrame.InventorySummary,
    alreadyRequestedIds: MutableSet<String>,
    nextRoundIndex: Int,
  ): WantIdsSelectionResult {
    val totalCount = summary.criticalMessageIdsCount + summary.candidateMessageIdsCount
    if (totalCount > BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
      return WantIdsSelectionResult.RoundLimitExceeded
    }

    val missingIds = mutableListOf<String>()
    val orderedBinaryIds = summary.criticalMessageIdsList + summary.candidateMessageIdsList
    for (binaryId in orderedBinaryIds) {
      val messageId = BleBinaryUuid.fromByteString(binaryId)
      if (!alreadyRequestedIds.add(messageId)) continue
      if (!isMessageAlreadyKnown(messageId)) {
        missingIds.add(messageId)
      }
      if (missingIds.size == BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
        break
      }
    }

    if (missingIds.isEmpty()) {
      return WantIdsSelectionResult.NoneNeeded
    }
    if (nextRoundIndex > BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION) {
      return WantIdsSelectionResult.RoundLimitExceeded
    }

    val wantBuilder =
      BleInventoryFrame.WantIds.newBuilder()
        .setRoundIndex(nextRoundIndex)
    for (id in missingIds) {
      wantBuilder.addWantedMessageIds(BleBinaryUuid.toByteString(id))
    }

    val frame = BleInventoryFrame.newBuilder().setWantIds(wantBuilder).build()
    return WantIdsSelectionResult.Wanted(requestedIds = missingIds, wantIdsFrame = frame)
  }

  suspend fun resolveOutboundForWantIds(
    wantIds: BleInventoryFrame.WantIds,
    verifiedPeerDeviceId: String,
    eligibleEnvelopesById: Map<String, MeshEnvelope>,
    expectedRoundIndex: Int,
    alreadyRequestedByPeer: MutableSet<String> = HashSet(),
  ): WantIdsResolutionResult {
    if (wantIds.roundIndex !in 1..BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION) {
      return WantIdsResolutionResult.RejectedProtocolViolation(
        "WANT_IDS roundIndex ${wantIds.roundIndex} out of bounds",
      )
    }
    if (wantIds.roundIndex != expectedRoundIndex) {
      return WantIdsResolutionResult.RejectedProtocolViolation(
        "Expected WANT_IDS round $expectedRoundIndex, received ${wantIds.roundIndex}",
      )
    }
    if (wantIds.wantedMessageIdsCount !in 1..BleProtocolConstants.MAX_INVENTORY_IDS_PER_FRAME) {
      return WantIdsResolutionResult.RejectedProtocolViolation(
        "WANT_IDS count ${wantIds.wantedMessageIdsCount} out of bounds",
      )
    }

    val seenInFrame = HashSet<String>(wantIds.wantedMessageIdsCount)
    val selected = mutableListOf<MeshEnvelope>()
    for (binaryId in wantIds.wantedMessageIdsList) {
      val messageId = BleBinaryUuid.fromByteString(binaryId)
      if (!seenInFrame.add(messageId) || alreadyRequestedByPeer.contains(messageId)) {
        return WantIdsResolutionResult.RejectedProtocolViolation(
          "Duplicate messageId $messageId in WANT_IDS (round ${wantIds.roundIndex})",
        )
      }
      val envelope =
        eligibleEnvelopesById[messageId]
          ?: return WantIdsResolutionResult.RejectedProtocolViolation(
            "Peer requested unauthorized or non-offered messageId: $messageId",
          )
      if (meshRouter.shouldSendToPeer(messageId, verifiedPeerDeviceId)) {
        selected.add(envelope)
      }
    }
    alreadyRequestedByPeer.addAll(seenInFrame)

    return WantIdsResolutionResult.Approved(selected)
  }

  suspend fun receiveWireEnvelope(payloadBytes: ByteArray): IncomingEnvelopeResult {
    val envelope = BleProtocolCodec.decodeWireEnvelope(payloadBytes)
    val outcome = meshRouter.processIncomingEnvelope(envelope)
    val ackStatus =
      when (outcome) {
        is IncomingMessageOutcome.Accepted -> BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED
        is IncomingMessageOutcome.RejectedDuplicate ->
          BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_DUPLICATE_ALREADY_SEEN
        is IncomingMessageOutcome.RejectedExpired ->
          BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_EXPIRED
        is IncomingMessageOutcome.RejectedMaxHops,
        is IncomingMessageOutcome.RejectedInvalid,
        -> BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_INVALID
      }

    val ackFrame =
      BleTransferAckFrame.newBuilder()
        .setMessageId(BleBinaryUuid.toByteString(envelope.originPacket.messageId))
        .setStatus(ackStatus)
        .build()

    return IncomingEnvelopeResult(
      messageId = envelope.originPacket.messageId,
      outcome = outcome,
      ackFrame = ackFrame,
    )
  }

  suspend fun handleTransferAck(
    ackFrame: BleTransferAckFrame,
    verifiedPeerDeviceId: String?,
    pendingTransfers: MutableMap<String, PendingOutboundTransfer>,
  ): TransferAckHandlingResult {
    if (verifiedPeerDeviceId.isNullOrBlank()) {
      return TransferAckHandlingResult.ProtocolViolation(
        "Unauthenticated peer cannot confirm BLE transfer ACK",
      )
    }

    val messageId = BleBinaryUuid.fromByteString(ackFrame.messageId)
    val pending =
      pendingTransfers.remove(messageId)
        ?: return TransferAckHandlingResult.ProtocolViolation(
          "Unsolicited or unknown BleTransferAckFrame for messageId $messageId",
        )

    return when (ackFrame.status) {
      BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED,
      BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_DUPLICATE_ALREADY_SEEN,
      -> {
        val relayResult =
          meshRouter.recordPeerRelaySuccess(
            messageId = messageId,
            peerDeviceId = verifiedPeerDeviceId,
            correlationRequestId = pending.correlationRequestId,
            isLocalOrigin = pending.originDeviceId == localDeviceId,
          )
        if (relayResult.isFailure) {
          TransferAckHandlingResult.ProtocolViolation(
            relayResult.exceptionOrNull()?.message ?: "Failed to record peer relay success",
          )
        } else {
          TransferAckHandlingResult.ConfirmedRelay(messageId, ackFrame.status)
        }
      }

      BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_EXPIRED,
      BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_INVALID,
      -> {
        meshRouter.scheduleTransferRetry(messageId, pending.currentRetryCount)
        TransferAckHandlingResult.ScheduledRetry(messageId, ackFrame.status)
      }

      BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_UNSPECIFIED,
      BleTransferAckStatus.UNRECOGNIZED,
      null,
      -> TransferAckHandlingResult.ProtocolViolation("Invalid BleTransferAckStatus: ${ackFrame.status}")
    }
  }

  companion object {
    const val DEFAULT_OUTBOUND_BATCH_LIMIT = 64

    fun computeInventoryDigest32(messageIds: Collection<String>): Int {
      if (messageIds.isEmpty()) return 0
      val sorted = messageIds.sorted()
      var hash = 0x811c9dc5.toInt()
      for (id in sorted) {
        val bytes = BleBinaryUuid.toBytes(id)
        for (b in bytes) {
          hash = hash xor (b.toInt() and 0xFF)
          hash *= 0x01000193
        }
      }
      return hash
    }

    fun buildByteBufferDigestHint(digest32: Int): ByteArray =
      ByteBuffer.allocate(Int.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN).putInt(digest32).array()
  }
}
