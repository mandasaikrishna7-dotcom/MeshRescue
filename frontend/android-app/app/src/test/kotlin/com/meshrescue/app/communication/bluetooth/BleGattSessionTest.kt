package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.bluetooth.proto.BleInventoryFrame
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckFrame
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckStatus
import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.MeshEnvelope
import com.meshrescue.app.communication.messaging.MeshOutboxRecord
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessagePriority
import com.meshrescue.app.communication.messaging.MessageType
import com.meshrescue.app.communication.messaging.OutboxState
import com.meshrescue.app.communication.messaging.SeenMessageRecord
import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.core.common.UuidV7Generator
import com.meshrescue.app.domain.model.EmergencyCategory
import com.meshrescue.app.domain.model.EmergencyRequest
import com.meshrescue.app.domain.model.EmergencySeverity
import com.meshrescue.app.domain.model.EmergencyStatus
import com.meshrescue.app.domain.model.MeshDeliveryState
import com.meshrescue.app.domain.model.UserRole
import com.meshrescue.app.domain.repository.AckConfirmationScope
import com.meshrescue.app.domain.repository.MeshQueueRepository
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleGattSessionTest {

  private class InMemoryMeshQueueRepo : MeshQueueRepository {
    val outbox = Collections.synchronizedMap(LinkedHashMap<String, MeshOutboxRecord>())
    val seen = Collections.synchronizedMap(LinkedHashMap<String, SeenMessageRecord>())
    val requests = Collections.synchronizedMap(LinkedHashMap<String, EmergencyRequest>())
    val peerRelays = Collections.synchronizedSet(LinkedHashSet<Pair<String, String>>())
    val ackConfirmCalls = Collections.synchronizedList(mutableListOf<AckConfirmationScope>())
    private val outboxFlow = MutableStateFlow<List<MeshOutboxRecord>>(emptyList())

    override suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit> {
      outbox[record.messageId] = record
      outboxFlow.value = outbox.values.toList()
      return Result.success(Unit)
    }

    override suspend fun getMessagesByPriority(
      nowEpochMs: Long,
      limit: Int,
    ): List<MeshOutboxRecord> =
      outbox.values
        .filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }
        .sortedWith(compareBy<MeshOutboxRecord> { it.priority.rank }.thenBy { it.createdAtEpochMs })
        .take(limit)

    override suspend fun getAllActiveMessages(): List<MeshOutboxRecord> =
      outbox.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }

    override fun observeActiveMessages(): Flow<List<MeshOutboxRecord>> = outboxFlow

    override suspend fun isDuplicateMessage(messageId: String): Boolean = seen.containsKey(messageId)

    override suspend fun recordSeenMessage(record: SeenMessageRecord): Boolean =
      if (seen.containsKey(record.messageId)) {
        false
      } else {
        seen[record.messageId] = record
        true
      }

    override suspend fun recordReceivedEmergencyMessage(
      request: EmergencyRequest,
      seenRecord: SeenMessageRecord,
      forwardRecord: MeshOutboxRecord?,
    ): Result<Boolean> {
      if (seen.containsKey(seenRecord.messageId)) return Result.success(false)
      seen[seenRecord.messageId] = seenRecord
      requests[request.id] = request
      if (forwardRecord != null) {
        outbox[forwardRecord.messageId] = forwardRecord
        outboxFlow.value = outbox.values.toList()
      }
      return Result.success(true)
    }

    override suspend fun recordAcknowledgement(
      ackId: String,
      ack: DeliveryAckPayload,
      ackByDeviceId: String,
      localDeviceId: String,
      seenRecord: SeenMessageRecord,
      forwardAckRecord: MeshOutboxRecord?,
      updatedLocalDeliveryState: MeshDeliveryState?,
      confirmScope: AckConfirmationScope,
    ): Result<AckPersistenceOutcome> {
      ackConfirmCalls.add(confirmScope)
      seen[seenRecord.messageId] = seenRecord
      return Result.success(AckPersistenceOutcome(messageInserted = true, ackTupleInserted = true))
    }

    override suspend fun getAcknowledgementsForRequest(correlationRequestId: String): List<DeliveryAckRecord> =
      emptyList()

    override suspend fun markMessageExpired(
      messageId: String,
      correlationRequestId: String?,
      markEmergencyExpired: Boolean,
      nowEpochMs: Long,
    ): Result<Unit> {
      outbox[messageId]?.let { outbox[messageId] = it.copy(state = OutboxState.EXPIRED) }
      return Result.success(Unit)
    }

    override suspend fun markMessageRelayedToPeer(
      messageId: String,
      peerDeviceId: String,
      correlationRequestId: String,
      updateEmergencyToRelayed: Boolean,
      nowEpochMs: Long,
    ): Result<Unit> {
      peerRelays.add(messageId to peerDeviceId)
      outbox[messageId]?.let { rec ->
        outbox[messageId] = rec.copy(state = OutboxState.RELAYED)
      }
      if (updateEmergencyToRelayed) {
        requests[correlationRequestId]?.let { req ->
          if (req.meshDeliveryState == MeshDeliveryState.QUEUED_FOR_RELAY) {
            requests[correlationRequestId] = req.copy(meshDeliveryState = MeshDeliveryState.RELAYED_TO_PEER)
          }
        }
      }
      return Result.success(Unit)
    }

    override suspend fun hasRelayedToPeer(
      messageId: String,
      peerDeviceId: String,
    ): Boolean = peerRelays.contains(messageId to peerDeviceId)

    override suspend fun scheduleRetry(
      messageId: String,
      retryCount: Int,
      nextAttemptAtEpochMs: Long,
    ): Result<Unit> {
      outbox[messageId]?.let { rec ->
        outbox[messageId] = rec.copy(retryCount = retryCount, nextAttemptAtEpochMs = nextAttemptAtEpochMs)
      }
      return Result.success(Unit)
    }

    override suspend fun updateTtlCheckpoint(
      messageId: String,
      remainingTtlSeconds: Long,
      hopSignature: ByteArray,
      relayerDeviceId: String,
      relayerPublicKey: ByteArray,
      checkpointElapsedMs: Long,
      checkpointWallMs: Long,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun purgeExpired(
      nowEpochMs: Long,
      outboxRetentionCutoffEpochMs: Long,
    ): Result<Int> = Result.success(0)
  }

  private data class MeshNode(
    val signer: SoftwareEcdsaMessageSigner,
    val repo: InMemoryMeshQueueRepo,
    val router: MeshRouter,
    val syncAdapter: BleInventorySyncAdapter,
    val uuidGen: UuidV7Generator,
  )

  private fun createNode(
    wallMs: () -> Long = { 1_735_300_000_000L },
    elapsedMs: () -> Long = { 10_000L },
  ): MeshNode {
    val signer = SoftwareEcdsaMessageSigner()
    val repo = InMemoryMeshQueueRepo()
    val router =
      MeshRouter(
        queueRepository = repo,
        signer = signer,
        wallClockProvider = wallMs,
        elapsedRealtimeProvider = elapsedMs,
      )
    val syncAdapter =
      BleInventorySyncAdapter(
        meshRouter = router,
        localDeviceId = signer.deviceId,
        isMessageAlreadyKnown = { id -> repo.isDuplicateMessage(id) },
      )
    return MeshNode(signer, repo, router, syncAdapter, UuidV7Generator())
  }

  private suspend fun enqueueEmergencyMessage(
    node: MeshNode,
    priority: MessagePriority = MessagePriority.CRITICAL,
    details: String = "Trapped under debris",
    wallMs: Long = 1_735_300_000_000L,
    elapsedMs: Long = 10_000L,
  ): MeshEnvelope {
    val msgId = node.uuidGen.nextId()
    val reqId = node.uuidGen.nextId()
    val request =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 2,
        locationNote = "Sector 4",
        details = details,
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
        originDeviceId = node.signer.deviceId,
        meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
      )
    val payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(request)
    val envelope =
      EnvelopeSecurityProcessor().createSignedEnvelope(
        messageId = msgId,
        correlationRequestId = reqId,
        senderRole = UserRole.CITIZEN,
        messageType = if (priority == MessagePriority.CRITICAL) MessageType.SOS_ALERT else MessageType.EMERGENCY_REQUEST,
        priority = priority,
        originCreatedAtEpochMs = wallMs,
        initialTtlSeconds = 3_600L,
        maxHops = 5,
        sequenceNumber = 1L,
        payloadBytes = payloadBytes,
        signer = node.signer,
      )
    node.repo.requests[reqId] = request
    node.repo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(envelope, wallMs, elapsedMs, OutboxState.PENDING))
    return envelope
  }

  private class LoopbackTransportPair(
    val attMtu: Int,
    private val clientInterceptor: (role: BleCharacteristicRole, chunk: ByteArray, forward: (ByteArray) -> Unit) -> Unit =
      { _, c, f -> f(c) },
    private val serverInterceptor: (role: BleCharacteristicRole, chunk: ByteArray, forward: (ByteArray) -> Unit) -> Unit =
      { _, c, f -> f(c) },
  ) {
    val clientRef = AtomicReference<BleGattSession?>()
    val serverRef = AtomicReference<BleGattSession?>()
    var clientClosed = false
    var serverClosed = false

    val clientTransport =
      object : BleGattLinkTransport {
        override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
        override val attMtu: Int = this@LoopbackTransportPair.attMtu

        override suspend fun sendCharacteristicChunk(
          characteristicRole: BleCharacteristicRole,
          chunkBytes: ByteArray,
        ) {
          clientInterceptor(characteristicRole, chunkBytes) { delivered ->
            serverRef.get()?.onIncomingChunk(characteristicRole, delivered)
          }
        }

        override suspend fun closeLink(reason: String) {
          clientClosed = true
        }
      }

    val serverTransport =
      object : BleGattLinkTransport {
        override val role: BleHandshakeRole = BleHandshakeRole.SERVER
        override val attMtu: Int = this@LoopbackTransportPair.attMtu

        override suspend fun sendCharacteristicChunk(
          characteristicRole: BleCharacteristicRole,
          chunkBytes: ByteArray,
        ) {
          serverInterceptor(characteristicRole, chunkBytes) { delivered ->
            clientRef.get()?.onIncomingChunk(characteristicRole, delivered)
          }
        }

        override suspend fun closeLink(reason: String) {
          serverClosed = true
        }
      }
  }

  @Test
  fun completeHandshakeAndBidirectionalSync_worksAtMtu23AndMtu512PreservingRawOriginBytes() =
    runTest(StandardTestDispatcher()) {
      for (mtu in listOf(23, 512)) {
        val clientNode = createNode()
        val serverNode = createNode()
        val clientEnv = enqueueEmergencyMessage(clientNode, MessagePriority.CRITICAL, details = "SOS-${"A".repeat(400)}-MTU$mtu")
        val serverEnv = enqueueEmergencyMessage(serverNode, MessagePriority.NORMAL, details = "Need water at camp MTU$mtu")

        val pipe = LoopbackTransportPair(attMtu = mtu)
        val clock = AtomicLong(1_000L)
        val clientSession =
          BleGattSession(
            linkTransport = pipe.clientTransport,
            identitySigner = clientNode.signer,
            syncAdapter = clientNode.syncAdapter,
            coroutineScope = this,
            clockMs = { clock.get() },
          )
        val serverSession =
          BleGattSession(
            linkTransport = pipe.serverTransport,
            identitySigner = serverNode.signer,
            syncAdapter = serverNode.syncAdapter,
            coroutineScope = this,
            clockMs = { clock.get() },
          )
        pipe.clientRef.set(clientSession)
        pipe.serverRef.set(serverSession)

        assertTrue(serverSession.start())
        assertTrue(clientSession.start())
        runCurrent()

        assertEquals(serverNode.signer.deviceId, clientSession.awaitAuthenticated())
        assertEquals(clientNode.signer.deviceId, serverSession.awaitAuthenticated())
        assertEquals(BleSessionState.INVENTORY_SYNC, clientSession.snapshot.value.state)
        assertEquals(BleSessionState.INVENTORY_SYNC, serverSession.snapshot.value.state)

        val syncJobs =
          listOf(
            async { clientSession.synchronizeInventoryAndTransfer() },
            async { serverSession.synchronizeInventoryAndTransfer() },
          )
        runCurrent()
        advanceTimeBy(300L)
        runCurrent()
        val (clientSnap, serverSnap) = syncJobs.awaitAll()

        assertEquals(1, clientSnap.transferredMessagesCount)
        assertEquals(1, clientSnap.receivedMessagesCount)
        assertEquals(1, serverSnap.transferredMessagesCount)
        assertEquals(1, serverSnap.receivedMessagesCount)

        // Exact originPacketRawBytes preserved untouched across BLE transfer
        val storedOnServer = serverNode.repo.outbox[clientEnv.originPacket.messageId]
        val storedOnClient = clientNode.repo.outbox[serverEnv.originPacket.messageId]
        assertNotNull(storedOnServer)
        assertNotNull(storedOnClient)
        assertArrayEquals(clientEnv.originPacketRawBytes!!, storedOnServer!!.originPacketRawBytes)
        assertArrayEquals(serverEnv.originPacketRawBytes!!, storedOnClient!!.originPacketRawBytes)
        assertEquals(1, storedOnServer.hopCount)
        assertEquals(1, storedOnClient.hopCount)

        // Peer relay recorded, but link ACK NEVER advances responder/gateway confirmation
        assertTrue(clientNode.repo.peerRelays.contains(clientEnv.originPacket.messageId to serverNode.signer.deviceId))
        assertTrue(serverNode.repo.peerRelays.contains(serverEnv.originPacket.messageId to clientNode.signer.deviceId))
        assertEquals(
          MeshDeliveryState.RELAYED_TO_PEER,
          clientNode.repo.requests[clientEnv.originPacket.correlationRequestId]?.meshDeliveryState,
        )
        assertTrue(clientNode.repo.ackConfirmCalls.isEmpty())

        clientSession.close(BleSessionCloseCategory.COMPLETED, "Done")
        serverSession.close(BleSessionCloseCategory.COMPLETED, "Done")
        runCurrent()
        assertEquals(BleSessionState.CLOSED, clientSession.snapshot.value.state)
        assertEquals(BleSessionState.CLOSED, serverSession.snapshot.value.state)
      }
    }

  @Test
  fun prematureInventoryDataAndTransferAckBeforeHelloSessionReady_areRejectedAndCloseSession() =
    runTest(StandardTestDispatcher()) {
      for (prematureChar in listOf(BleCharacteristicRole.INVENTORY, BleCharacteristicRole.DATA_RX, BleCharacteristicRole.TRANSFER_ACK)) {
        val clientNode = createNode()
        val serverNode = createNode()
        val pipe = LoopbackTransportPair(attMtu = 128)
        val serverSession =
          BleGattSession(
            linkTransport = pipe.serverTransport,
            identitySigner = serverNode.signer,
            syncAdapter = serverNode.syncAdapter,
            coroutineScope = this,
          )
        pipe.serverRef.set(serverSession)

        assertTrue(serverSession.start())
        assertEquals(BleSessionState.AUTHENTICATING, serverSession.snapshot.value.state)

        // Inject chunk BEFORE handshake completes
        val bogusChunk =
          BlePacketFramer.chunkPayload(
            streamId = 0,
            payloadBytes = ByteArray(40) { 0x5A },
            attMtu = 128,
            channelSpec = BleLinkChannelSpec.ENCRYPTED_CONTROL,
          ).first()
        serverSession.onIncomingChunk(prematureChar, bogusChunk)
        runCurrent()

        assertEquals(BleSessionState.CLOSED, serverSession.snapshot.value.state)
        assertEquals(BleSessionCloseCategory.PROTOCOL_VIOLATION, serverSession.snapshot.value.closeReason?.category)
        assertTrue(pipe.serverClosed)
      }
    }

  @Test
  fun clientNeverEntersInventorySyncWhenHelloSessionReadyIsTampered() =
    runTest(StandardTestDispatcher()) {
      val clientNode = createNode()
      val serverNode = createNode()
      var tamperedSessionReady = false
      val pipe =
        LoopbackTransportPair(
          attMtu = 247,
          serverInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.PEER_AUTH) {
              // Server PEER_AUTH streams: 0=CHALLENGE, 1=CONFIRM, 2=CONFIRM_COMPLETE, 3=SESSION_READY
              if (BleProtocolCodec.parseChunkHeader(chunk).streamId == 3) {
                tamperedSessionReady = true
                val corrupted = chunk.copyOf()
                corrupted[corrupted.lastIndex] = (corrupted[corrupted.lastIndex].toInt() xor 0xFF).toByte()
                forward(corrupted)
                return@LoopbackTransportPair
              }
            }
            forward(chunk)
          },
        )
      val clientSession =
        BleGattSession(
          linkTransport = pipe.clientTransport,
          identitySigner = clientNode.signer,
          syncAdapter = clientNode.syncAdapter,
          coroutineScope = this,
        )
      val serverSession =
        BleGattSession(
          linkTransport = pipe.serverTransport,
          identitySigner = serverNode.signer,
          syncAdapter = serverNode.syncAdapter,
          coroutineScope = this,
        )
      pipe.clientRef.set(clientSession)
      pipe.serverRef.set(serverSession)

      serverSession.start()
      clientSession.start()
      runCurrent()

      // Tampered HELLO_SESSION_READY causes client to fail closed and NEVER enter INVENTORY_SYNC
      assertTrue(tamperedSessionReady)
      assertEquals(BleSessionState.CLOSED, clientSession.snapshot.value.state)
      assertNotNull(clientSession.snapshot.value.closeReason)
      assertTrue(pipe.clientClosed)

      serverSession.close()
      runCurrent()
    }

  @Test
  fun inventoryPaginationAndRoundAndIdLimitsAndUnauthorizedRequests_areEnforced() =
    runTest(StandardTestDispatcher()) {
      val sender = createNode()
      val receiver = createNode()
      val peerId = receiver.signer.deviceId

      // Enqueue 70 messages (mixture of CRITICAL and NORMAL) -> 2 pages (64 + 6), CRITICAL prioritized first
      val criticalEnv = enqueueEmergencyMessage(sender, MessagePriority.CRITICAL, details = "CRIT")
      repeat(69) { idx ->
        enqueueEmergencyMessage(sender, MessagePriority.NORMAL, details = "NORM-$idx")
      }

      val prepared = sender.syncAdapter.prepareOutboundInventory(verifiedPeerDeviceId = peerId, batchLimit = 70)
      assertEquals(2, prepared.summaryFrames.size)
      val p0 = prepared.summaryFrames[0].summary
      val p1 = prepared.summaryFrames[1].summary
      assertEquals(64, p0.criticalMessageIdsCount + p0.candidateMessageIdsCount)
      assertTrue(p0.hasMorePages)
      assertEquals(0, p0.pageIndex)
      assertEquals(BleBinaryUuid.toByteString(criticalEnv.originPacket.messageId), p0.getCriticalMessageIds(0))
      assertEquals(6, p1.criticalMessageIdsCount + p1.candidateMessageIdsCount)
      assertFalse(p1.hasMorePages)
      assertEquals(1, p1.pageIndex)

      // Receiver generates bounded WantIds for rounds 1 and 2
      val alreadyWanted = HashSet<String>()
      val sel1 = receiver.syncAdapter.buildWantIdsForSummary(p0, alreadyWanted, nextRoundIndex = 1) as WantIdsSelectionResult.Wanted
      val sel2 = receiver.syncAdapter.buildWantIdsForSummary(p1, alreadyWanted, nextRoundIndex = 2) as WantIdsSelectionResult.Wanted
      assertEquals(64, sel1.requestedIds.size)
      assertEquals(6, sel2.requestedIds.size)

      // Round 5 exceeds MAX_WANT_IDS_ROUNDS_PER_SESSION = 4
      val sel5 = receiver.syncAdapter.buildWantIdsForSummary(p0, HashSet(), nextRoundIndex = 5)
      assertEquals(WantIdsSelectionResult.RoundLimitExceeded, sel5)

      // Out-of-order roundIndex or unoffered arbitrary ID must be rejected
      val unauthorizedWant =
        BleInventoryFrame.WantIds.newBuilder()
          .setRoundIndex(1)
          .addWantedMessageIds(BleBinaryUuid.toByteString(UuidV7Generator().nextId()))
          .build()
      val resUnauth =
        sender.syncAdapter.resolveOutboundForWantIds(
          wantIds = unauthorizedWant,
          verifiedPeerDeviceId = peerId,
          eligibleEnvelopesById = prepared.eligibleEnvelopesById,
          expectedRoundIndex = 1,
        )
      assertTrue(resUnauth is WantIdsResolutionResult.RejectedProtocolViolation)

      // Valid round 1 & round 2 resolve properly; already-relayed items are excluded
      sender.repo.markMessageRelayedToPeer(
        messageId = criticalEnv.originPacket.messageId,
        peerDeviceId = peerId,
        correlationRequestId = criticalEnv.originPacket.correlationRequestId,
        updateEmergencyToRelayed = true,
        nowEpochMs = 1_000L,
      )
      val resValid =
        sender.syncAdapter.resolveOutboundForWantIds(
          wantIds = sel1.wantIdsFrame.wantIds,
          verifiedPeerDeviceId = peerId,
          eligibleEnvelopesById = prepared.eligibleEnvelopesById,
          expectedRoundIndex = 1,
        ) as WantIdsResolutionResult.Approved
      assertEquals(63, resValid.envelopesToSend.size)
      assertFalse(resValid.envelopesToSend.any { it.originPacket.messageId == criticalEnv.originPacket.messageId })
    }

  @Test
  fun tamperedPostHandshakeFrameReplayAndUnsolicitedAck_failClosedSession() =
    runTest(StandardTestDispatcher()) {
      // 1. Unsolicited BleTransferAckFrame for unknown messageId fails closed
      val nodeA = createNode()
      val nodeB = createNode()
      val resAck =
        nodeA.syncAdapter.handleTransferAck(
          ackFrame =
            BleTransferAckFrame.newBuilder()
              .setMessageId(BleBinaryUuid.toByteString(UuidV7Generator().nextId()))
              .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED)
              .build(),
          verifiedPeerDeviceId = nodeB.signer.deviceId,
          pendingTransfers = mutableMapOf(),
        )
      assertTrue(resAck is TransferAckHandlingResult.ProtocolViolation)

      // 2. Unauthenticated peer cannot confirm transfer ACK
      val unauthAck =
        nodeA.syncAdapter.handleTransferAck(
          ackFrame =
            BleTransferAckFrame.newBuilder()
              .setMessageId(BleBinaryUuid.toByteString(UuidV7Generator().nextId()))
              .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_ACCEPTED)
              .build(),
          verifiedPeerDeviceId = null,
          pendingTransfers = mutableMapOf(),
        )
      assertTrue(unauthAck is TransferAckHandlingResult.ProtocolViolation)

      // 3. Tampered post-handshake INVENTORY chunk aborts session with CRYPTO_ERROR
      enqueueEmergencyMessage(nodeA, MessagePriority.CRITICAL)
      var tamperFirstInventory = false
      val pipe =
        LoopbackTransportPair(
          attMtu = 247,
          clientInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.INVENTORY && tamperFirstInventory) {
              tamperFirstInventory = false
              val copy = chunk.copyOf()
              copy[copy.lastIndex] = (copy[copy.lastIndex].toInt() xor 0x42).toByte()
              forward(copy)
              return@LoopbackTransportPair
            }
            forward(chunk)
          },
        )
      val clientSession = BleGattSession(pipe.clientTransport, nodeA.signer, nodeA.syncAdapter, this)
      val serverSession = BleGattSession(pipe.serverTransport, nodeB.signer, nodeB.syncAdapter, this)
      pipe.clientRef.set(clientSession)
      pipe.serverRef.set(serverSession)

      serverSession.start()
      clientSession.start()
      runCurrent()
      clientSession.awaitAuthenticated()
      serverSession.awaitAuthenticated()

      tamperFirstInventory = true
      val syncJob = launch { clientSession.synchronizeInventoryAndTransfer() }
      runCurrent()
      assertEquals(BleSessionState.CLOSED, serverSession.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.CRYPTO_ERROR, serverSession.snapshot.value.closeReason?.category)
      assertEquals(0, nodeB.repo.seen.size)

      syncJob.cancel()
      clientSession.close()
      runCurrent()

      // 4. Replaying an already-accepted encrypted frame under next valid streamId fails counter check
      val nodeC = createNode()
      val nodeD = createNode()
      val capturedInventoryPayload = Collections.synchronizedList(mutableListOf<ByteArray>())
      val pipeReplay =
        LoopbackTransportPair(
          attMtu = 512,
          clientInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.INVENTORY) {
              // Capture ciphertext slice without the 6-byte chunk header
              capturedInventoryPayload.add(chunk.copyOfRange(BleProtocolConstants.CHUNK_HEADER_BYTES, chunk.size))
            }
            forward(chunk)
          },
        )
      val cliReplay = BleGattSession(pipeReplay.clientTransport, nodeC.signer, nodeC.syncAdapter, this)
      val srvReplay = BleGattSession(pipeReplay.serverTransport, nodeD.signer, nodeD.syncAdapter, this)
      pipeReplay.clientRef.set(cliReplay)
      pipeReplay.serverRef.set(srvReplay)

      srvReplay.start()
      cliReplay.start()
      runCurrent()
      cliReplay.awaitAuthenticated()
      srvReplay.awaitAuthenticated()

      val cliSyncReplay = launch { cliReplay.synchronizeInventoryAndTransfer() }
      val srvSyncReplay = launch { srvReplay.synchronizeInventoryAndTransfer() }
      runCurrent()
      advanceTimeBy(300L)
      runCurrent()
      listOf(cliSyncReplay, srvSyncReplay).forEach { it.join() }

      // Replay the previously accepted encrypted unit (C2S counter=2) as streamId=1 on CHAR_INVENTORY
      val replayedEncryptedUnit = capturedInventoryPayload.first()
      val replayedChunk =
        BlePacketFramer.chunkPayload(
          streamId = 1,
          payloadBytes = replayedEncryptedUnit,
          attMtu = 512,
          channelSpec = BleLinkChannelSpec.ENCRYPTED_CONTROL,
        ).single()
      srvReplay.onIncomingChunk(BleCharacteristicRole.INVENTORY, replayedChunk)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, srvReplay.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.PROTOCOL_VIOLATION, srvReplay.snapshot.value.closeReason?.category)

      cliReplay.close()
      runCurrent()
    }

  @Test
  fun handshakeChunkIdleSessionIdleAndMaxDurationTimeouts_cleanlyCloseSessions() =
    runTest(StandardTestDispatcher()) {
      // 1. Handshake 4s timeout
      val clock1 = AtomicLong(1_000L)
      val node1 = createNode()
      val pipe1 = LoopbackTransportPair(attMtu = 247)
      val serverOnly =
        BleGattSession(
          linkTransport = pipe1.serverTransport,
          identitySigner = node1.signer,
          syncAdapter = node1.syncAdapter,
          coroutineScope = this,
          clockMs = { clock1.get() },
          watchdogIntervalMs = 500L,
        )
      serverOnly.start()
      runCurrent()
      clock1.addAndGet(BleProtocolConstants.HANDSHAKE_TIMEOUT_MS)
      advanceTimeBy(500L)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, serverOnly.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.HANDSHAKE_TIMEOUT, serverOnly.snapshot.value.closeReason?.category)

      // 2. Chunk idle 3s timeout mid-stream
      val clockChunk = AtomicLong(2_000L)
      val nodeChunk = createNode()
      val pipeChunk = LoopbackTransportPair(attMtu = 23)
      val srvChunk =
        BleGattSession(
          linkTransport = pipeChunk.serverTransport,
          identitySigner = nodeChunk.signer,
          syncAdapter = nodeChunk.syncAdapter,
          coroutineScope = this,
          clockMs = { clockChunk.get() },
          watchdogIntervalMs = 500L,
        )
      srvChunk.start()
      runCurrent()
      val twoChunkAuth =
        BlePacketFramer.chunkPayload(
          streamId = 0,
          payloadBytes = ByteArray(25) { 0x11 },
          attMtu = 23,
          channelSpec = BleLinkChannelSpec.UNENCRYPTED_AUTH,
        )
      assertEquals(2, twoChunkAuth.size)
      srvChunk.onIncomingChunk(BleCharacteristicRole.PEER_AUTH, twoChunkAuth[0])
      runCurrent()
      clockChunk.addAndGet(BleProtocolConstants.CHUNK_IDLE_TIMEOUT_MS + 1L)
      advanceTimeBy(500L)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, srvChunk.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.CHUNK_TIMEOUT, srvChunk.snapshot.value.closeReason?.category)

      // 3. Session idle 15s timeout after handshake completes
      val clientNode = createNode()
      val serverNode = createNode()
      val clock2 = AtomicLong(5_000L)
      val pipe2 = LoopbackTransportPair(attMtu = 247)
      val cli2 = BleGattSession(pipe2.clientTransport, clientNode.signer, clientNode.syncAdapter, this, clockMs = { clock2.get() }, watchdogIntervalMs = 500L)
      val srv2 = BleGattSession(pipe2.serverTransport, serverNode.signer, serverNode.syncAdapter, this, clockMs = { clock2.get() }, watchdogIntervalMs = 500L)
      pipe2.clientRef.set(cli2)
      pipe2.serverRef.set(srv2)

      srv2.start()
      cli2.start()
      runCurrent()
      cli2.awaitAuthenticated()
      srv2.awaitAuthenticated()

      clock2.addAndGet(BleProtocolConstants.SESSION_IDLE_TIMEOUT_MS)
      advanceTimeBy(500L)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, cli2.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.SESSION_IDLE_TIMEOUT, cli2.snapshot.value.closeReason?.category)
      assertEquals(BleSessionState.CLOSED, srv2.snapshot.value.state)

      // 4. Maximum session duration (5 minutes) enforcement
      val clock3 = AtomicLong(10_000L)
      val pipe3 = LoopbackTransportPair(attMtu = 247)
      val cli3 = BleGattSession(pipe3.clientTransport, clientNode.signer, clientNode.syncAdapter, this, clockMs = { clock3.get() }, watchdogIntervalMs = 500L)
      val srv3 = BleGattSession(pipe3.serverTransport, serverNode.signer, serverNode.syncAdapter, this, clockMs = { clock3.get() }, watchdogIntervalMs = 500L)
      pipe3.clientRef.set(cli3)
      pipe3.serverRef.set(srv3)

      srv3.start()
      cli3.start()
      runCurrent()
      cli3.awaitAuthenticated()
      srv3.awaitAuthenticated()

      clock3.addAndGet(BleProtocolConstants.MAX_SESSION_DURATION_MS)
      advanceTimeBy(500L)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, cli3.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.SESSION_MAX_DURATION, cli3.snapshot.value.closeReason?.category)
      assertEquals(BleSessionState.CLOSED, srv3.snapshot.value.state)
    }

  @Test
  fun concurrentInboundDeliveries_processedSequentiallyAndPostCloseRejectsTraffic() =
    runTest(StandardTestDispatcher()) {
      val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val clientNode = createNode()
      val serverNode = createNode()
      // Enqueue 6 envelopes from client -> server while server ALSO sends 2 envelopes to client
      val sentEnvs = (1..6).map { enqueueEmergencyMessage(clientNode, MessagePriority.CRITICAL, details = "C-$it-${"X".repeat(60)}") }
      val srvEnvs = (1..2).map { enqueueEmergencyMessage(serverNode, MessagePriority.HIGH, details = "S-$it") }

      val pipe = LoopbackTransportPair(attMtu = 64)
      val clientSession = BleGattSession(pipe.clientTransport, clientNode.signer, clientNode.syncAdapter, realScope)
      val serverSession = BleGattSession(pipe.serverTransport, serverNode.signer, serverNode.syncAdapter, realScope)
      pipe.clientRef.set(clientSession)
      pipe.serverRef.set(serverSession)

      serverSession.start()
      clientSession.start()
      clientSession.awaitAuthenticated()
      serverSession.awaitAuthenticated()

      val cliSync = realScope.async { clientSession.synchronizeInventoryAndTransfer() }
      val srvSync = realScope.async { serverSession.synchronizeInventoryAndTransfer() }
      val (cSnap, sSnap) = listOf(cliSync, srvSync).awaitAll()

      assertEquals(6, cSnap.transferredMessagesCount)
      assertEquals(2, cSnap.receivedMessagesCount)
      assertEquals(2, sSnap.transferredMessagesCount)
      assertEquals(6, sSnap.receivedMessagesCount)
      sentEnvs.forEach { assertTrue(serverNode.repo.seen.containsKey(it.originPacket.messageId)) }
      srvEnvs.forEach { assertTrue(clientNode.repo.seen.containsKey(it.originPacket.messageId)) }

      // Close wipes cipher/buffers and rejects any subsequent inbound chunks or re-start
      clientSession.close(BleSessionCloseCategory.COMPLETED, "Done")
      serverSession.close(BleSessionCloseCategory.COMPLETED, "Done")

      assertEquals(BleSessionState.CLOSED, clientSession.snapshot.value.state)
      assertFalse(clientSession.onIncomingChunk(BleCharacteristicRole.INVENTORY, ByteArray(16)))
      assertFalse(clientSession.start())
      assertTrue(pipe.clientClosed)
      assertTrue(pipe.serverClosed)

      realScope.cancel()
    }

  @Test
  fun multiPageInventorySync_transfersAll70MessagesAcrossTwoRoundsWithoutPrematureExit() =
    runTest(StandardTestDispatcher()) {
      val clientNode = createNode()
      val serverNode = createNode()

      val clientEnvs =
        (1..70).map { i ->
          val prio = if (i <= 5) MessagePriority.CRITICAL else MessagePriority.NORMAL
          enqueueEmergencyMessage(clientNode, prio, details = "MultiPage-$i")
        }
      val serverEnvs =
        (1..5).map { i ->
          enqueueEmergencyMessage(serverNode, MessagePriority.HIGH, details = "ServerMsg-$i")
        }

      val pipe = LoopbackTransportPair(attMtu = 512)
      val clientSession = BleGattSession(pipe.clientTransport, clientNode.signer, clientNode.syncAdapter, this)
      val serverSession = BleGattSession(pipe.serverTransport, serverNode.signer, serverNode.syncAdapter, this)
      pipe.clientRef.set(clientSession)
      pipe.serverRef.set(serverSession)

      serverSession.start()
      clientSession.start()
      runCurrent()
      clientSession.awaitAuthenticated()
      serverSession.awaitAuthenticated()

      val cliSync = async { clientSession.synchronizeInventoryAndTransfer(outboundBatchLimit = 70) }
      val srvSync = async { serverSession.synchronizeInventoryAndTransfer(outboundBatchLimit = 70) }
      runCurrent()
      advanceTimeBy(500L)
      runCurrent()
      val (cSnap, sSnap) = listOf(cliSync, srvSync).awaitAll()

      assertEquals(70, cSnap.transferredMessagesCount)
      assertEquals(5, cSnap.receivedMessagesCount)
      assertEquals(5, sSnap.transferredMessagesCount)
      assertEquals(70, sSnap.receivedMessagesCount)

      for (env in clientEnvs) {
        val stored = serverNode.repo.outbox[env.originPacket.messageId]
        assertNotNull("Server missing message ${env.originPacket.messageId}", stored)
        assertArrayEquals(env.originPacketRawBytes!!, stored!!.originPacketRawBytes)
        assertTrue(clientNode.repo.peerRelays.contains(env.originPacket.messageId to serverNode.signer.deviceId))
      }
      for (env in serverEnvs) {
        assertNotNull(clientNode.repo.outbox[env.originPacket.messageId])
        assertTrue(serverNode.repo.peerRelays.contains(env.originPacket.messageId to clientNode.signer.deviceId))
      }

      clientSession.close(BleSessionCloseCategory.COMPLETED, "Done")
      serverSession.close(BleSessionCloseCategory.COMPLETED, "Done")
      runCurrent()
    }

  @Test
  fun duplicateWantIdsAcrossRounds_areRejectedBeforeRetransmission() =
    runTest(StandardTestDispatcher()) {
      // 1. Direct adapter cross-round duplicate rejection
      val sender = createNode()
      val receiver = createNode()
      val peerId = receiver.signer.deviceId
      val env1 = enqueueEmergencyMessage(sender, MessagePriority.CRITICAL, details = "Dup1")
      val env2 = enqueueEmergencyMessage(sender, MessagePriority.NORMAL, details = "Dup2")
      val prepared = sender.syncAdapter.prepareOutboundInventory(verifiedPeerDeviceId = peerId)
      val crossRoundSet = HashSet<String>()

      val round1 =
        BleInventoryFrame.WantIds.newBuilder()
          .setRoundIndex(1)
          .addWantedMessageIds(BleBinaryUuid.toByteString(env1.originPacket.messageId))
          .build()
      val res1 =
        sender.syncAdapter.resolveOutboundForWantIds(
          wantIds = round1,
          verifiedPeerDeviceId = peerId,
          eligibleEnvelopesById = prepared.eligibleEnvelopesById,
          expectedRoundIndex = 1,
          alreadyRequestedByPeer = crossRoundSet,
        )
      assertTrue(res1 is WantIdsResolutionResult.Approved)

      // Repeat env1 alongside env2 in Round 2 (even before ACK for env1) -> MUST reject!
      val round2Duplicate =
        BleInventoryFrame.WantIds.newBuilder()
          .setRoundIndex(2)
          .addWantedMessageIds(BleBinaryUuid.toByteString(env1.originPacket.messageId))
          .addWantedMessageIds(BleBinaryUuid.toByteString(env2.originPacket.messageId))
          .build()
      val res2 =
        sender.syncAdapter.resolveOutboundForWantIds(
          wantIds = round2Duplicate,
          verifiedPeerDeviceId = peerId,
          eligibleEnvelopesById = prepared.eligibleEnvelopesById,
          expectedRoundIndex = 2,
          alreadyRequestedByPeer = crossRoundSet,
        )
      assertTrue(res2 is WantIdsResolutionResult.RejectedProtocolViolation)
    }

  @Test
  fun withheldHelloSessionReady_keepsClientInAuthenticatingUntilHandshakeTimeout() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_000L)
      val clientNode = createNode()
      val serverNode = createNode()
      var droppedSessionReady = false
      var finalAckSent = false

      val pipe =
        LoopbackTransportPair(
          attMtu = 247,
          clientInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.PEER_AUTH) {
              // Client PEER_AUTH streams: 0=HELLO_INIT, 1=HELLO_PROVE, 2=CONFIRM_ACK, 3=CONFIRM_FINAL_ACK
              if (BleProtocolCodec.parseChunkHeader(chunk).streamId == 3) {
                finalAckSent = true
              }
            }
            forward(chunk)
          },
          serverInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.PEER_AUTH) {
              // Server PEER_AUTH streams: 0=CHALLENGE, 1=CONFIRM, 2=CONFIRM_COMPLETE, 3=SESSION_READY
              if (BleProtocolCodec.parseChunkHeader(chunk).streamId == 3) {
                droppedSessionReady = true
                return@LoopbackTransportPair
              }
            }
            forward(chunk)
          },
        )
      val clientSession =
        BleGattSession(
          pipe.clientTransport,
          clientNode.signer,
          clientNode.syncAdapter,
          this,
          clockMs = { clock.get() },
          watchdogIntervalMs = 500L,
        )
      val serverSession =
        BleGattSession(
          pipe.serverTransport,
          serverNode.signer,
          serverNode.syncAdapter,
          this,
          clockMs = { clock.get() },
          watchdogIntervalMs = 500L,
        )
      pipe.clientRef.set(clientSession)
      pipe.serverRef.set(serverSession)

      serverSession.start()
      clientSession.start()
      runCurrent()

      // Even after FINAL_ACK transport write completed, Client MUST stay AUTHENTICATING while HELLO_SESSION_READY is withheld
      assertTrue(finalAckSent)
      assertTrue(droppedSessionReady)
      assertEquals(BleSessionState.AUTHENTICATING, clientSession.snapshot.value.state)

      // Advance to HANDSHAKE_TIMEOUT_MS (4s) -> Client times out cleanly and never enters INVENTORY_SYNC
      clock.addAndGet(BleProtocolConstants.HANDSHAKE_TIMEOUT_MS)
      advanceTimeBy(500L)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, clientSession.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.HANDSHAKE_TIMEOUT, clientSession.snapshot.value.closeReason?.category)
      assertTrue(pipe.clientClosed)

      serverSession.close()
      runCurrent()
    }

  @Test
  fun rejectedExpiredAndRejectedInvalidAcks_scheduleTransferRetryAndNeverConfirmRelay() =
    runTest(StandardTestDispatcher()) {
      var wallMs = 1_735_300_000_000L
      val sender = createNode(wallMs = { wallMs })
      val receiver = createNode(wallMs = { wallMs })
      val envExpired = enqueueEmergencyMessage(sender, MessagePriority.CRITICAL, details = "WillExpireAck", wallMs = wallMs)
      val envInvalid = enqueueEmergencyMessage(sender, MessagePriority.HIGH, details = "WillInvalidAck", wallMs = wallMs)

      val pendingMap =
        mutableMapOf(
          envExpired.originPacket.messageId to
            PendingOutboundTransfer(
              messageId = envExpired.originPacket.messageId,
              correlationRequestId = envExpired.originPacket.correlationRequestId,
              originDeviceId = envExpired.originPacket.originDeviceId,
              currentRetryCount = 0,
            ),
          envInvalid.originPacket.messageId to
            PendingOutboundTransfer(
              messageId = envInvalid.originPacket.messageId,
              correlationRequestId = envInvalid.originPacket.correlationRequestId,
              originDeviceId = envInvalid.originPacket.originDeviceId,
              currentRetryCount = 1,
            ),
        )

      val expiredRes =
        sender.syncAdapter.handleTransferAck(
          ackFrame =
            BleTransferAckFrame.newBuilder()
              .setMessageId(BleBinaryUuid.toByteString(envExpired.originPacket.messageId))
              .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_EXPIRED)
              .build(),
          verifiedPeerDeviceId = receiver.signer.deviceId,
          pendingTransfers = pendingMap,
        )
      assertTrue(expiredRes is TransferAckHandlingResult.ScheduledRetry)
      val outboxExp = sender.repo.outbox[envExpired.originPacket.messageId]!!
      assertEquals(1, outboxExp.retryCount)
      assertEquals(wallMs + MeshRouter.BASE_RETRY_BACKOFF_MS, outboxExp.nextAttemptAtEpochMs)
      assertFalse(sender.repo.peerRelays.contains(envExpired.originPacket.messageId to receiver.signer.deviceId))

      val invalidRes =
        sender.syncAdapter.handleTransferAck(
          ackFrame =
            BleTransferAckFrame.newBuilder()
              .setMessageId(BleBinaryUuid.toByteString(envInvalid.originPacket.messageId))
              .setStatus(BleTransferAckStatus.BLE_TRANSFER_ACK_STATUS_REJECTED_INVALID)
              .build(),
          verifiedPeerDeviceId = receiver.signer.deviceId,
          pendingTransfers = pendingMap,
        )
      assertTrue(invalidRes is TransferAckHandlingResult.ScheduledRetry)
      val outboxInv = sender.repo.outbox[envInvalid.originPacket.messageId]!!
      assertEquals(2, outboxInv.retryCount)
      assertEquals(wallMs + (MeshRouter.BASE_RETRY_BACKOFF_MS shl 1), outboxInv.nextAttemptAtEpochMs)
      assertFalse(sender.repo.peerRelays.contains(envInvalid.originPacket.messageId to receiver.signer.deviceId))
      assertTrue(sender.repo.ackConfirmCalls.isEmpty())
    }

  @Test
  fun invalidSessionContextMtuMismatchInvalidSignaturesSelfReflectionAndOversizedAuthChunks_failClosed() =
    runTest(StandardTestDispatcher()) {
      val clientNode = createNode()
      val serverNode = createNode()

      // 1. Constructor rejects ATT MTU < 23
      val invalidMtuTransport =
        object : BleGattLinkTransport {
          override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
          override val attMtu: Int = 22

          override suspend fun sendCharacteristicChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray) = Unit

          override suspend fun closeLink(reason: String) = Unit
        }
      org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
        BleGattSession(invalidMtuTransport, clientNode.signer, clientNode.syncAdapter, this)
      }

      // 2. Client MTU 247 vs Server MTU 128 -> sessionContext mismatch closes server cleanly
      val cliMtu247 = LoopbackTransportPair(attMtu = 247)
      val srvMtu128 = LoopbackTransportPair(attMtu = 128)
      val mismatchedPipe =
        object : BleGattLinkTransport {
          override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
          override val attMtu: Int = 247

          override suspend fun sendCharacteristicChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray) {
            srvMtu128.clientRef.get()?.onIncomingChunk(characteristicRole, chunkBytes)
          }

          override suspend fun closeLink(reason: String) = Unit
        }
      val cliMismatch = BleGattSession(mismatchedPipe, clientNode.signer, clientNode.syncAdapter, this)
      val srvMismatch = BleGattSession(srvMtu128.serverTransport, serverNode.signer, serverNode.syncAdapter, this)
      srvMtu128.clientRef.set(srvMismatch)
      cliMtu247.serverRef.set(cliMismatch)

      srvMismatch.start()
      cliMismatch.start()
      runCurrent()
      assertEquals(BleSessionState.CLOSED, srvMismatch.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.PROTOCOL_VIOLATION, srvMismatch.snapshot.value.closeReason?.category)
      cliMismatch.close()
      runCurrent()

      // 3. Invalid server ECDSA signature in HELLO_CHALLENGE
      val pipeBadSigS =
        LoopbackTransportPair(
          attMtu = 512,
          serverInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.PEER_AUTH && BleProtocolCodec.parseChunkHeader(chunk).streamId == 0) {
              val frame = BleProtocolCodec.decodeOuterFrame(chunk.copyOfRange(BleProtocolConstants.CHUNK_HEADER_BYTES, chunk.size))
              val auth = BleProtocolCodec.decodeAuthFrame(frame.payloadBytes)
              val sig = auth.helloChallenge.serverTranscriptSignature.toByteArray()
              sig[sig.lastIndex] = (sig[sig.lastIndex].toInt() xor 0xFF).toByte()
              val tamperedAuth =
                auth.toBuilder()
                  .setHelloChallenge(auth.helloChallenge.toBuilder().setServerTranscriptSignature(com.google.protobuf.ByteString.copyFrom(sig)))
                  .build()
              val tamperedOuter = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, BleProtocolCodec.encodeAuthFrame(tamperedAuth))
              val rebuilt = BlePacketFramer.chunkPayload(0, tamperedOuter, 512, BleLinkChannelSpec.UNENCRYPTED_AUTH).single()
              forward(rebuilt)
              return@LoopbackTransportPair
            }
            forward(chunk)
          },
        )
      val cliBadS = BleGattSession(pipeBadSigS.clientTransport, clientNode.signer, clientNode.syncAdapter, this)
      val srvBadS = BleGattSession(pipeBadSigS.serverTransport, serverNode.signer, serverNode.syncAdapter, this)
      pipeBadSigS.clientRef.set(cliBadS)
      pipeBadSigS.serverRef.set(srvBadS)
      srvBadS.start()
      cliBadS.start()
      runCurrent()
      assertEquals(BleSessionState.CLOSED, cliBadS.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.AUTH_FAILED, cliBadS.snapshot.value.closeReason?.category)
      srvBadS.close()
      runCurrent()

      // 4. Invalid client ECDSA signature in HELLO_PROVE
      val pipeBadSigC =
        LoopbackTransportPair(
          attMtu = 512,
          clientInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.PEER_AUTH && BleProtocolCodec.parseChunkHeader(chunk).streamId == 1) {
              val frame = BleProtocolCodec.decodeOuterFrame(chunk.copyOfRange(BleProtocolConstants.CHUNK_HEADER_BYTES, chunk.size))
              val auth = BleProtocolCodec.decodeAuthFrame(frame.payloadBytes)
              val sig = auth.helloProve.clientTranscriptSignature.toByteArray()
              sig[sig.lastIndex] = (sig[sig.lastIndex].toInt() xor 0xFF).toByte()
              val tamperedAuth =
                auth.toBuilder()
                  .setHelloProve(auth.helloProve.toBuilder().setClientTranscriptSignature(com.google.protobuf.ByteString.copyFrom(sig)))
                  .build()
              val tamperedOuter = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, BleProtocolCodec.encodeAuthFrame(tamperedAuth))
              val rebuilt = BlePacketFramer.chunkPayload(1, tamperedOuter, 512, BleLinkChannelSpec.UNENCRYPTED_AUTH).single()
              forward(rebuilt)
              return@LoopbackTransportPair
            }
            forward(chunk)
          },
        )
      val cliBadC = BleGattSession(pipeBadSigC.clientTransport, clientNode.signer, clientNode.syncAdapter, this)
      val srvBadC = BleGattSession(pipeBadSigC.serverTransport, serverNode.signer, serverNode.syncAdapter, this)
      pipeBadSigC.clientRef.set(cliBadC)
      pipeBadSigC.serverRef.set(srvBadC)
      srvBadC.start()
      cliBadC.start()
      runCurrent()
      assertEquals(BleSessionState.CLOSED, srvBadC.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.AUTH_FAILED, srvBadC.snapshot.value.closeReason?.category)
      cliBadC.close()
      runCurrent()

      // 5. Self-device identity reflection rejected cleanly
      val pipeReflect = LoopbackTransportPair(attMtu = 247)
      val cliReflect = BleGattSession(pipeReflect.clientTransport, clientNode.signer, clientNode.syncAdapter, this)
      val srvReflect = BleGattSession(pipeReflect.serverTransport, clientNode.signer, clientNode.syncAdapter, this)
      pipeReflect.clientRef.set(cliReflect)
      pipeReflect.serverRef.set(srvReflect)
      srvReflect.start()
      cliReflect.start()
      runCurrent()
      assertEquals(BleSessionState.CLOSED, srvReflect.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.PROTOCOL_VIOLATION, srvReflect.snapshot.value.closeReason?.category)
      cliReflect.close()
      runCurrent()

      // 6. Unencrypted authentication payload exceeding 148 chunks is rejected prior to allocation
      val pipeChunkLimit = LoopbackTransportPair(attMtu = 23)
      val srvChunkLimit = BleGattSession(pipeChunkLimit.serverTransport, serverNode.signer, serverNode.syncAdapter, this)
      pipeChunkLimit.serverRef.set(srvChunkLimit)
      srvChunkLimit.start()
      runCurrent()
      val header149 =
        byteArrayOf(
          0x00, 0x00, // streamId = 0
          0x00, 0x00, // chunkIndex = 0
          0x00, 149.toByte(), // totalChunks = 149 (> 148)
        ) + ByteArray(14) { 0x33 }
      srvChunkLimit.onIncomingChunk(BleCharacteristicRole.PEER_AUTH, header149)
      runCurrent()
      assertEquals(BleSessionState.CLOSED, srvChunkLimit.snapshot.value.state)
      assertEquals(BleSessionCloseCategory.PROTOCOL_VIOLATION, srvChunkLimit.snapshot.value.closeReason?.category)
    }

  @Test
  fun concurrentCloseDuringActiveTransfer_cleansUpCleanlyWithoutLeaksOrExceptions() =
    runTest(StandardTestDispatcher()) {
      val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val clientNode = createNode()
      val serverNode = createNode()
      repeat(8) { idx ->
        enqueueEmergencyMessage(clientNode, MessagePriority.CRITICAL, details = "Concurrent-$idx-${"Z".repeat(250)}")
      }

      val chunksSent = AtomicInteger(0)
      val midTransferReached = CountDownLatch(1)
      val pipe =
        LoopbackTransportPair(
          attMtu = 23,
          clientInterceptor = { role, chunk, forward ->
            if (role == BleCharacteristicRole.DATA_RX && chunksSent.incrementAndGet() == 10) {
              midTransferReached.countDown()
            }
            forward(chunk)
          },
        )
      val clientSession = BleGattSession(pipe.clientTransport, clientNode.signer, clientNode.syncAdapter, realScope)
      val serverSession = BleGattSession(pipe.serverTransport, serverNode.signer, serverNode.syncAdapter, realScope)
      pipe.clientRef.set(clientSession)
      pipe.serverRef.set(serverSession)

      serverSession.start()
      clientSession.start()
      clientSession.awaitAuthenticated()
      serverSession.awaitAuthenticated()

      val cliSync = realScope.async { clientSession.synchronizeInventoryAndTransfer() }
      val srvSync = realScope.async { serverSession.synchronizeInventoryAndTransfer() }

      assertTrue("Transfer did not reach chunk 10", midTransferReached.await(10, TimeUnit.SECONDS))
      clientSession.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Mid-transfer close")
      serverSession.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Mid-transfer peer close")

      listOf(cliSync, srvSync).forEach { job ->
        try {
          job.await()
        } catch (_: Exception) {
          // Expected cancellation/closure during mid-transfer close.
        }
      }

      assertEquals(BleSessionState.CLOSED, clientSession.snapshot.value.state)
      assertEquals(BleSessionState.CLOSED, serverSession.snapshot.value.state)
      assertFalse(clientSession.onIncomingChunk(BleCharacteristicRole.DATA_TX, ByteArray(10)))
      assertFalse(serverSession.onIncomingChunk(BleCharacteristicRole.DATA_RX, ByteArray(10)))
      assertTrue(pipe.clientClosed)
      assertTrue(pipe.serverClosed)
      realScope.cancel()
    }
}
