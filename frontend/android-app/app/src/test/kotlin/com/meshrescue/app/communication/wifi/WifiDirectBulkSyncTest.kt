package com.meshrescue.app.communication.wifi

import com.meshrescue.app.communication.bluetooth.EphemeralEcdhKeyPair
import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.EcdsaCryptoUtils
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiDirectBulkSyncTest {

  private class InMemoryQueueRepo : MeshQueueRepository {
    val outbox = Collections.synchronizedMap(LinkedHashMap<String, MeshOutboxRecord>())
    val seen = Collections.synchronizedMap(LinkedHashMap<String, SeenMessageRecord>())
    val requests = Collections.synchronizedMap(LinkedHashMap<String, EmergencyRequest>())
    val peerRelays = Collections.synchronizedSet(LinkedHashSet<Pair<String, String>>())
    val failPersistenceForMessageIds = Collections.synchronizedSet(HashSet<String>())
    var onRecordMessage: ((String) -> Unit)? = null
    private val outboxFlow = MutableStateFlow<List<MeshOutboxRecord>>(emptyList())

    override suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit> {
      outbox[record.messageId] = record
      outboxFlow.value = outbox.values.toList()
      return Result.success(Unit)
    }

    override suspend fun getMessagesByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxRecord> =
      outbox.values
        .filter {
          (it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED) &&
            it.nextAttemptAtEpochMs <= nowEpochMs
        }
        .sortedWith(compareBy<MeshOutboxRecord> { it.priority.rank }.thenBy { it.createdAtEpochMs })
        .take(limit)

    override suspend fun getAllActiveMessages(): List<MeshOutboxRecord> =
      outbox.values
        .filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }
        .sortedWith(compareBy<MeshOutboxRecord> { it.priority.rank }.thenBy { it.createdAtEpochMs })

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
      if (failPersistenceForMessageIds.contains(seenRecord.messageId)) {
        return Result.failure(IllegalStateException("Simulated Room persistence error"))
      }
      if (seen.containsKey(seenRecord.messageId)) return Result.success(false)
      seen[seenRecord.messageId] = seenRecord
      requests[request.id] = request
      if (forwardRecord != null) {
        outbox[forwardRecord.messageId] = forwardRecord
        outboxFlow.value = outbox.values.toList()
      }
      onRecordMessage?.invoke(seenRecord.messageId)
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
    ): Result<AckPersistenceOutcome> = Result.success(AckPersistenceOutcome(true, true))

    override suspend fun getAcknowledgementsForRequest(correlationRequestId: String): List<DeliveryAckRecord> =
      emptyList()

    override suspend fun markMessageExpired(
      messageId: String,
      correlationRequestId: String?,
      markEmergencyExpired: Boolean,
      nowEpochMs: Long,
    ): Result<Unit> = Result.success(Unit)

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

    override suspend fun hasRelayedToPeer(messageId: String, peerDeviceId: String): Boolean =
      peerRelays.contains(messageId to peerDeviceId)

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

    override suspend fun purgeExpired(nowEpochMs: Long, outboxRetentionCutoffEpochMs: Long): Result<Int> =
      Result.success(0)
  }

  private fun createSignedMessage(
    signer: SoftwareEcdsaMessageSigner,
    clockMs: Long,
    gen: UuidV7Generator,
    details: String,
    priority: MessagePriority = MessagePriority.CRITICAL,
  ): Pair<EmergencyRequest, MeshEnvelope> {
    val msgId = gen.nextId()
    val reqId = gen.nextId()
    val req =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.RESCUE,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 4,
        locationNote = "Sector 7",
        details = details,
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = clockMs,
        updatedAtEpochMs = clockMs,
        originDeviceId = signer.deviceId,
        meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
      )
    val env =
      EnvelopeSecurityProcessor().createSignedEnvelope(
        messageId = msgId,
        correlationRequestId = reqId,
        senderRole = UserRole.CITIZEN,
        messageType = if (priority == MessagePriority.CRITICAL) MessageType.SOS_ALERT else MessageType.EMERGENCY_REQUEST,
        priority = priority,
        originCreatedAtEpochMs = clockMs,
        initialTtlSeconds = 3_600L,
        maxHops = 5,
        sequenceNumber = clockMs,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
        signer = signer,
      )
    return req to env
  }

  private suspend fun runExchangePair(
    clientExchange: WifiDirectSyncExchange,
    serverExchange: WifiDirectSyncExchange,
  ): Pair<WifiDirectSyncOutcome, WifiDirectSyncOutcome> {
    val factory = JavaNetWifiDirectSocketFactory()
    val serverSocket = factory.openServerSocket(port = 0, backlog = 2, bindAddress = InetAddress.getLoopbackAddress())
    return try {
      val port = serverSocket.localPort
      val serverJob = kotlinx.coroutines.coroutineScope {
        val srv = async(Dispatchers.IO) {
          serverSocket.accept(5_000).use { sock ->
            serverExchange.runSession(sock, isClientRole = false, sessionPort = port)
          }
        }
        val cli = async(Dispatchers.IO) {
          factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
            clientExchange.runSession(sock, isClientRole = true, sessionPort = port)
          }
        }
        cli.await() to srv.await()
      }
      serverJob
    } finally {
      serverSocket.close()
    }
  }

  @Test
  fun bidirectionalSynchronization_transfersBothDirectionsAndPreservesSignedRawBytes() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      val (cReq1, cEnv1) = createSignedMessage(clientSigner, clock, gen, "Client SOS 1")
      val (cReq2, cEnv2) = createSignedMessage(clientSigner, clock + 1, gen, "Client Request 2", MessagePriority.HIGH)
      listOf(cReq1 to cEnv1, cReq2 to cEnv2).forEach { (req, env) ->
        clientRepo.requests[req.id] = req
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))
      }

      val (sReq1, sEnv1) = createSignedMessage(serverSigner, clock + 2, gen, "Server SOS 1")
      val (sReq2, sEnv2) = createSignedMessage(serverSigner, clock + 3, gen, "Server Request 2", MessagePriority.HIGH)
      listOf(sReq1 to sEnv1, sReq2 to sEnv2).forEach { (req, env) ->
        serverRepo.requests[req.id] = req
        serverRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))
      }

      val (cliOutcome, srvOutcome) =
        runExchangePair(
          clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) }),
          serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) }),
        )

      assertEquals(2, cliOutcome.sentMessagesCount)
      assertEquals(2, cliOutcome.receivedMessagesCount)
      assertEquals(2, srvOutcome.sentMessagesCount)
      assertEquals(2, srvOutcome.receivedMessagesCount)

      assertArrayEquals(cEnv1.originPacketRawBytes, serverRepo.outbox[cEnv1.originPacket.messageId]!!.originPacketRawBytes)
      assertArrayEquals(sEnv2.originPacketRawBytes, clientRepo.outbox[sEnv2.originPacket.messageId]!!.originPacketRawBytes)

      // Transport ACK advances local-origin delivery state to RELAYED_TO_PEER only, never CONFIRMED_BY_RESPONDER.
      assertEquals(MeshDeliveryState.RELAYED_TO_PEER, clientRepo.requests[cReq1.id]!!.meshDeliveryState)
      assertEquals(MeshDeliveryState.RELAYED_TO_PEER, serverRepo.requests[sReq1.id]!!.meshDeliveryState)
    }

  @Test
  fun missingMessageReconciliation_transfersOnlyAbsentIds() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val thirdSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      // Shared known messages on both peers.
      val (sharedReq1, sharedEnv1) = createSignedMessage(thirdSigner, clock, gen, "Shared 1")
      val (sharedReq2, sharedEnv2) = createSignedMessage(thirdSigner, clock + 1, gen, "Shared 2")
      listOf(sharedReq1 to sharedEnv1, sharedReq2 to sharedEnv2).forEach { (req, env) ->
        clientRepo.seen[env.originPacket.messageId] = SeenMessageRecord(env.originPacket.messageId, clock, 3_600L, clock)
        clientRepo.requests[req.id] = req
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))

        serverRepo.seen[env.originPacket.messageId] = SeenMessageRecord(env.originPacket.messageId, clock, 3_600L, clock)
        serverRepo.requests[req.id] = req
      }

      // Unique missing messages: C_only on Client, S_only on Server.
      val (cOnlyReq, cOnlyEnv) = createSignedMessage(clientSigner, clock + 2, gen, "Client Only")
      clientRepo.requests[cOnlyReq.id] = cOnlyReq
      clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(cOnlyEnv, clock, clock, OutboxState.PENDING))

      val (sOnlyReq, sOnlyEnv) = createSignedMessage(serverSigner, clock + 3, gen, "Server Only")
      serverRepo.requests[sOnlyReq.id] = sOnlyReq
      serverRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(sOnlyEnv, clock, clock, OutboxState.PENDING))

      val (cliOutcome, srvOutcome) =
        runExchangePair(
          clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) }),
          serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) }),
        )

      assertEquals(1, cliOutcome.sentMessagesCount)
      assertEquals(1, cliOutcome.receivedMessagesCount)
      assertEquals(1, srvOutcome.sentMessagesCount)
      assertEquals(1, srvOutcome.receivedMessagesCount)
      assertTrue(serverRepo.seen.containsKey(cOnlyEnv.originPacket.messageId))
      assertTrue(clientRepo.seen.containsKey(sOnlyEnv.originPacket.messageId))
    }

  @Test
  fun largeInventoryPagination_reconcilesOver75MessagesAcrossMultiplePagesAndDeduplicates() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      val totalMessages = 75
      val allIds = mutableListOf<String>()
      repeat(totalMessages) { idx ->
        val (req, env) = createSignedMessage(clientSigner, clock + idx, gen, "Paginated SOS #$idx")
        allIds.add(env.originPacket.messageId)
        clientRepo.requests[req.id] = req
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))
      }

      // Use small inventoryPageSize = 16 -> ceil(75 / 16) = 5 pages, transferBatchSize = 20 -> 4 batches.
      val (cliOutcome, srvOutcome) =
        runExchangePair(
          clientExchange =
            WifiDirectSyncExchange(
              identitySigner = clientSigner,
              meshRouter = clientRouter,
              isMessageAlreadyKnown = { clientRepo.isDuplicateMessage(it) },
              inventoryPageSize = 16,
              maxInventoryPages = 10,
              transferBatchSize = 20,
            ),
          serverExchange =
            WifiDirectSyncExchange(
              identitySigner = serverSigner,
              meshRouter = serverRouter,
              isMessageAlreadyKnown = { serverRepo.isDuplicateMessage(it) },
              inventoryPageSize = 16,
              maxInventoryPages = 10,
              transferBatchSize = 20,
            ),
        )

      assertEquals(totalMessages, cliOutcome.sentMessagesCount)
      assertEquals(totalMessages, srvOutcome.receivedMessagesCount)
      assertTrue("Expected multi-page inventory >= 6 total pages", cliOutcome.pagesExchanged >= 6)
      assertTrue("Expected multi-batch transfer >= 4 batches", cliOutcome.batchesCompleted >= 4)
      allIds.forEach { id ->
        assertTrue(serverRepo.seen.containsKey(id))
        assertTrue(clientRepo.peerRelays.contains(id to serverSigner.deviceId))
      }
    }

  @Test
  fun multiBatchAndSessionByteLimit_defersOverflowCleanlyForNextReconnection() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      // 6 messages of ~1.2 KB each; cap session outbound bytes at 5,000 B so session 1 sends partial subset cleanly.
      val ids = mutableListOf<String>()
      repeat(6) { idx ->
        val (req, env) = createSignedMessage(clientSigner, clock + idx, gen, "Payload-$idx-" + "A".repeat(900))
        ids.add(env.originPacket.messageId)
        clientRepo.requests[req.id] = req
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))
      }

      val (cli1, srv1) =
        runExchangePair(
          clientExchange =
            WifiDirectSyncExchange(
              identitySigner = clientSigner,
              meshRouter = clientRouter,
              isMessageAlreadyKnown = { clientRepo.isDuplicateMessage(it) },
              transferBatchSize = 2,
              maxBatchPayloadBytes = 3_000,
              maxSessionBatchBytes = 5_000,
            ),
          serverExchange =
            WifiDirectSyncExchange(
              identitySigner = serverSigner,
              meshRouter = serverRouter,
              isMessageAlreadyKnown = { serverRepo.isDuplicateMessage(it) },
              transferBatchSize = 2,
              maxBatchPayloadBytes = 3_000,
              maxSessionBatchBytes = 5_000,
            ),
        )

      assertTrue("Session 1 should defer remaining messages", cli1.deferredBySessionLimit)
      assertTrue(cli1.sentMessagesCount in 1..5)
      assertEquals(cli1.sentMessagesCount, srv1.receivedMessagesCount)

      // Reconnect with full budget: transfers only remaining deferred messages, zero duplicates!
      val (cli2, srv2) =
        runExchangePair(
          clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) }, transferBatchSize = 2),
          serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) }, transferBatchSize = 2),
        )

      assertEquals(6 - cli1.sentMessagesCount, cli2.sentMessagesCount)
      assertEquals(cli2.sentMessagesCount, srv2.receivedMessagesCount)
      ids.forEach { id -> assertTrue(serverRepo.seen.containsKey(id)) }
    }

  @Test
  fun duplicateMessageHandling_acksDuplicateOnReceiverAndRejectsDuplicateWantBatch() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      val (req, env) = createSignedMessage(clientSigner, clock, gen, "Duplicate Check")
      val msgId = env.originPacket.messageId
      clientRepo.requests[req.id] = req
      clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))

      // Pre-mark message as already seen on server AFTER inventory check reports unknown (race simulation).
      serverRepo.seen[msgId] = SeenMessageRecord(msgId, clock, 3_600L, clock)
      var checkCalls = 0
      val (cliOutcome, srvOutcome) =
        runExchangePair(
          clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) }),
          serverExchange =
            WifiDirectSyncExchange(
              identitySigner = serverSigner,
              meshRouter = serverRouter,
              isMessageAlreadyKnown = {
                checkCalls++
                false // Simulate race where peer requests an ID that became known concurrently
              },
            ),
        )
      assertEquals(1, cliOutcome.sentMessagesCount)
      assertEquals(0, srvOutcome.receivedMessagesCount)
      assertTrue(clientRepo.peerRelays.contains(msgId to serverSigner.deviceId))

      // Also verify rogue peer sending duplicate messageId inside WANT_BATCH is rejected immediately.
      val factory = JavaNetWifiDirectSocketFactory()
      val ss = factory.openServerSocket(0, 1, InetAddress.getLoopbackAddress())
      try {
        val port = ss.localPort
        val (req2, env2) = createSignedMessage(serverSigner, clock + 5, gen, "Duplicate Want Batch Test")
        val msgId2 = env2.originPacket.messageId
        serverRepo.requests[req2.id] = req2
        serverRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env2, clock, clock, OutboxState.PENDING))

        val rogueCli =
          async(Dispatchers.IO) {
            val cEph = EphemeralEcdhKeyPair.generate()
            var cCipher: WifiDirectSessionCipher? = null
            try {
              factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
                val tagCtx = WifiDirectConstants.SESSION_CONTEXT_TAG.toByteArray(Charsets.US_ASCII)
                val ctx = ByteArray(tagCtx.size + 4).also {
                  java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.BIG_ENDIAN).put(tagCtx).putInt(port)
                }
                val cNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES) { 0x1A }
                val initBytes = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(1)
                    val idB = clientSigner.deviceId.toByteArray(Charsets.UTF_8); d.writeShort(idB.size); d.write(idB)
                    d.writeShort(clientSigner.publicKeyBytes.size); d.write(clientSigner.publicKeyBytes)
                    d.writeShort(cEph.publicKeyBytes.size); d.write(cEph.publicKeyBytes); d.write(cNonce)
                    d.writeShort(ctx.size); d.write(ctx)
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, initBytes)
                val chFrame = DataInputStream(ByteArrayInputStream(WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes))
                assertEquals(2, chFrame.readUnsignedByte())
                val sId = ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }.toString(Charsets.UTF_8)
                val sPub = ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }
                val sEph = ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }
                val sNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES).also { chFrame.readFully(it) }
                ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }

                val thPre = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.write(WifiDirectConstants.AUTH_TRANSCRIPT_TAG.toByteArray(Charsets.US_ASCII))
                    d.writeInt(WifiDirectConstants.PROTOCOL_VERSION_1)
                    d.writeShort(ctx.size); d.write(ctx)
                    val cidB = clientSigner.deviceId.toByteArray(Charsets.UTF_8); d.writeShort(cidB.size); d.write(cidB)
                    d.writeShort(clientSigner.publicKeyBytes.size); d.write(clientSigner.publicKeyBytes)
                    d.writeShort(cEph.publicKeyBytes.size); d.write(cEph.publicKeyBytes); d.write(cNonce)
                    val sidB = sId.toByteArray(Charsets.UTF_8); d.writeShort(sidB.size); d.write(sidB)
                    d.writeShort(sPub.size); d.write(sPub); d.writeShort(sEph.size); d.write(sEph); d.write(sNonce)
                  }
                }.toByteArray()
                val th = EcdsaCryptoUtils.sha256(thPre)
                val cSig = clientSigner.sign(WifiDirectConstants.AUTH_CLIENT_SIG_TAG.toByteArray(Charsets.US_ASCII) + th)
                val proveBytes = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d -> d.writeByte(3); d.writeShort(cSig.size); d.write(cSig) }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, proveBytes)

                val cipher = WifiDirectSessionCipher.establish(true, cEph, sEph, th, ctx)
                cCipher = cipher
                assertTrue(MessageDigest.isEqual(th, cipher.decryptFrame(WifiDirectFrameType.AUTH, WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes)))
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, cipher.encryptFrame(WifiDirectFrameType.AUTH, th))

                // Send empty client summary page; read server summary page.
                val emptySummary = ByteArrayOutputStream().apply { DataOutputStream(this).use { d -> d.writeByte(0x10); d.writeInt(0); d.writeByte(0); d.writeInt(0) } }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.INVENTORY, cipher.encryptFrame(WifiDirectFrameType.INVENTORY, emptySummary))
                cipher.decryptFrame(WifiDirectFrameType.INVENTORY, WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes)

                // Phase B1: empty want from server.
                cipher.decryptFrame(WifiDirectFrameType.INVENTORY, WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes)
                val emptyPlan = ByteArrayOutputStream().apply { DataOutputStream(this).use { d -> d.writeByte(0x12); d.writeInt(0); d.writeByte(0); d.writeInt(0); d.writeInt(0) } }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.INVENTORY, cipher.encryptFrame(WifiDirectFrameType.INVENTORY, emptyPlan))

                // Phase B2: Client sends duplicate [msgId2, msgId2] in WANT_BATCH!
                val dupWant = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(0x11); d.writeInt(0); d.writeInt(2)
                    d.write(UuidV7Generator.toBytes(msgId2))
                    d.write(UuidV7Generator.toBytes(msgId2))
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.INVENTORY, cipher.encryptFrame(WifiDirectFrameType.INVENTORY, dupWant))
              }
            } finally {
              cEph.close()
              cCipher?.close()
            }
          }

        val serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) })
        try {
          ss.accept(5_000).use { sock ->
            serverExchange.runSession(sock, isClientRole = false, sessionPort = port)
          }
          fail("Expected SecurityException for duplicate ID in WANT_BATCH")
        } catch (ex: SecurityException) {
          assertTrue(ex.message?.contains("Duplicate") == true)
        }
        rogueCli.await()
      } finally {
        ss.close()
      }
    }

  @Test
  fun persistenceFailureAndAckSafety_neverAcksRejectedAndSchedulesBoundedRetries() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      val (reqOk, envOk) = createSignedMessage(clientSigner, clock, gen, "Valid Msg")
      val (reqFail, envFail) = createSignedMessage(clientSigner, clock + 1, gen, "Fail Persist Msg")
      val okId = envOk.originPacket.messageId
      val failId = envFail.originPacket.messageId

      clientRepo.requests[reqOk.id] = reqOk
      clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(envOk, clock, clock, OutboxState.PENDING))
      clientRepo.requests[reqFail.id] = reqFail
      clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(envFail, clock, clock, OutboxState.PENDING))

      // Simulate Room failure ONLY for failId on server.
      serverRepo.failPersistenceForMessageIds.add(failId)

      val retryProvider: suspend () -> Map<String, Int> = {
        clientRepo.getAllActiveMessages().associate { it.messageId to it.retryCount }
      }
      val (cliOutcome, srvOutcome) =
        runExchangePair(
          clientExchange =
            WifiDirectSyncExchange(
              identitySigner = clientSigner,
              meshRouter = clientRouter,
              isMessageAlreadyKnown = { clientRepo.isDuplicateMessage(it) },
              retryCountsProvider = retryProvider,
              maxMessageRetryCount = 2,
            ),
          serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) }),
        )

      assertEquals(1, cliOutcome.sentMessagesCount)
      assertEquals(1, cliOutcome.rejectedMessagesCount)
      assertEquals(1, srvOutcome.receivedMessagesCount)
      assertEquals(1, srvOutcome.rejectedMessagesCount)

      assertTrue(serverRepo.seen.containsKey(okId))
      assertFalse(serverRepo.seen.containsKey(failId))
      assertTrue(clientRepo.peerRelays.contains(okId to serverSigner.deviceId))
      assertFalse(clientRepo.peerRelays.contains(failId to serverSigner.deviceId))

      val failedOutbox = clientRepo.outbox[failId]!!
      assertEquals(1, failedOutbox.retryCount)
      assertEquals(OutboxState.PENDING, failedOutbox.state)

      // Hit maxMessageRetryCount = 2 and verify bounded ceiling excludes failId from further attempts.
      clientRepo.outbox[failId] = failedOutbox.copy(retryCount = 2, nextAttemptAtEpochMs = clock)
      val (cli2, _) =
        runExchangePair(
          clientExchange =
            WifiDirectSyncExchange(
              identitySigner = clientSigner,
              meshRouter = clientRouter,
              isMessageAlreadyKnown = { clientRepo.isDuplicateMessage(it) },
              retryCountsProvider = retryProvider,
              maxMessageRetryCount = 2,
            ),
          serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) }),
        )
      assertEquals(0, cli2.sentMessagesCount)
      assertEquals(0, cli2.rejectedMessagesCount)
      assertEquals(2, clientRepo.outbox[failId]!!.retryCount)
    }

  @Test
  fun unsolicitedMessageRejection_rejectsUnauthorizedWantBatchRequest() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      val (reqOffered, envOffered) = createSignedMessage(serverSigner, clock, gen, "Offered Only")
      val unauthorizedId = gen.nextId()
      serverRepo.requests[reqOffered.id] = reqOffered
      serverRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(envOffered, clock, clock, OutboxState.PENDING))

      val factory = JavaNetWifiDirectSocketFactory()
      val ss = factory.openServerSocket(0, 1, InetAddress.getLoopbackAddress())
      try {
        val port = ss.localPort
        val rogueCli =
          async(Dispatchers.IO) {
            val cEph = EphemeralEcdhKeyPair.generate()
            var cCipher: WifiDirectSessionCipher? = null
            try {
              factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
                val tagCtx = WifiDirectConstants.SESSION_CONTEXT_TAG.toByteArray(Charsets.US_ASCII)
                val ctx = ByteArray(tagCtx.size + 4).also {
                  java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.BIG_ENDIAN).put(tagCtx).putInt(port)
                }
                val cNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES) { 0x2B }
                val initBytes = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(1)
                    val idB = clientSigner.deviceId.toByteArray(Charsets.UTF_8); d.writeShort(idB.size); d.write(idB)
                    d.writeShort(clientSigner.publicKeyBytes.size); d.write(clientSigner.publicKeyBytes)
                    d.writeShort(cEph.publicKeyBytes.size); d.write(cEph.publicKeyBytes); d.write(cNonce)
                    d.writeShort(ctx.size); d.write(ctx)
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, initBytes)
                val chFrame = DataInputStream(ByteArrayInputStream(WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes))
                assertEquals(2, chFrame.readUnsignedByte())
                val sId = ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }.toString(Charsets.UTF_8)
                val sPub = ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }
                val sEph = ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }
                val sNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES).also { chFrame.readFully(it) }
                ByteArray(chFrame.readUnsignedShort()).also { chFrame.readFully(it) }

                val thPre = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.write(WifiDirectConstants.AUTH_TRANSCRIPT_TAG.toByteArray(Charsets.US_ASCII))
                    d.writeInt(WifiDirectConstants.PROTOCOL_VERSION_1)
                    d.writeShort(ctx.size); d.write(ctx)
                    val cidB = clientSigner.deviceId.toByteArray(Charsets.UTF_8); d.writeShort(cidB.size); d.write(cidB)
                    d.writeShort(clientSigner.publicKeyBytes.size); d.write(clientSigner.publicKeyBytes)
                    d.writeShort(cEph.publicKeyBytes.size); d.write(cEph.publicKeyBytes); d.write(cNonce)
                    val sidB = sId.toByteArray(Charsets.UTF_8); d.writeShort(sidB.size); d.write(sidB)
                    d.writeShort(sPub.size); d.write(sPub); d.writeShort(sEph.size); d.write(sEph); d.write(sNonce)
                  }
                }.toByteArray()
                val th = EcdsaCryptoUtils.sha256(thPre)
                val cSig = clientSigner.sign(WifiDirectConstants.AUTH_CLIENT_SIG_TAG.toByteArray(Charsets.US_ASCII) + th)
                val proveBytes = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d -> d.writeByte(3); d.writeShort(cSig.size); d.write(cSig) }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, proveBytes)

                val cipher = WifiDirectSessionCipher.establish(true, cEph, sEph, th, ctx)
                cCipher = cipher
                assertTrue(MessageDigest.isEqual(th, cipher.decryptFrame(WifiDirectFrameType.AUTH, WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes)))
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, cipher.encryptFrame(WifiDirectFrameType.AUTH, th))

                val emptySummary = ByteArrayOutputStream().apply { DataOutputStream(this).use { d -> d.writeByte(0x10); d.writeInt(0); d.writeByte(0); d.writeInt(0) } }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.INVENTORY, cipher.encryptFrame(WifiDirectFrameType.INVENTORY, emptySummary))
                cipher.decryptFrame(WifiDirectFrameType.INVENTORY, WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes)

                cipher.decryptFrame(WifiDirectFrameType.INVENTORY, WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes)
                val emptyPlan = ByteArrayOutputStream().apply { DataOutputStream(this).use { d -> d.writeByte(0x12); d.writeInt(0); d.writeByte(0); d.writeInt(0); d.writeInt(0) } }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.INVENTORY, cipher.encryptFrame(WifiDirectFrameType.INVENTORY, emptyPlan))

                // Request unauthorizedId (never offered by server!).
                val unauthWant = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(0x11); d.writeInt(0); d.writeInt(1)
                    d.write(UuidV7Generator.toBytes(unauthorizedId))
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.INVENTORY, cipher.encryptFrame(WifiDirectFrameType.INVENTORY, unauthWant))
              }
            } finally {
              cEph.close()
              cCipher?.close()
            }
          }

        val serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) })
        try {
          ss.accept(5_000).use { sock ->
            serverExchange.runSession(sock, isClientRole = false, sessionPort = port)
          }
          fail("Expected SecurityException for unauthorized WANT_BATCH ID")
        } catch (ex: SecurityException) {
          assertTrue(ex.message?.contains("unauthorized") == true)
        }
        rogueCli.await()
        assertTrue(clientRepo.seen.isEmpty())
      } finally {
        ss.close()
      }
    }

  @Test
  fun interruptedTransferRecovery_preservesAckedAndDeliversRemainderOnReconnectWithoutDuplicates() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      val msgIds = mutableListOf<String>()
      repeat(4) { idx ->
        val (req, env) = createSignedMessage(clientSigner, clock + idx, gen, "Recoverable Msg #$idx")
        msgIds.add(env.originPacket.messageId)
        clientRepo.requests[req.id] = req
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))
      }

      val factory = JavaNetWifiDirectSocketFactory()
      val ss = factory.openServerSocket(0, 1, InetAddress.getLoopbackAddress())
      val activeServerSock = java.util.concurrent.atomic.AtomicReference<WifiDirectSocketHandle?>(null)
      serverRepo.onRecordMessage = { persistedMsgId ->
        if (persistedMsgId == msgIds[1]) {
          // Drop connection cleanly after Msg 0 ACK was delivered and Msg 1 persisted (ACK lost in flight).
          activeServerSock.get()?.close()
        }
      }
      try {
        val port = ss.localPort
        val serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) })
        val clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) })

        val serverJob =
          async(Dispatchers.IO) {
            ss.accept(5_000).use { rawSock ->
              activeServerSock.set(rawSock)
              runCatching { serverExchange.runSession(rawSock, isClientRole = false, sessionPort = port) }
            }
          }

        val clientJob =
          async(Dispatchers.IO) {
            factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { rawSock ->
              try {
                clientExchange.runSession(rawSock, isClientRole = true, sessionPort = port)
                fail("Expected IOException on simulated mid-batch disconnect")
              } catch (_: IOException) {
                // Expected mid-batch interruption after Msg 0 confirmed ACK and Msg 1 lost ACK.
              }
            }
          }

        listOf(serverJob, clientJob).awaitAll()
      } finally {
        serverRepo.onRecordMessage = null
        ss.close()
      }

      // Msg 0 was fully ACKed before cut -> marked relayed cleanly.
      assertTrue(serverRepo.seen.containsKey(msgIds[0]))
      assertTrue(clientRepo.peerRelays.contains(msgIds[0] to serverSigner.deviceId))
      // Msg 1 (lost ACK), Msg 2 & 3 were NEVER falsely marked relayed!
      assertFalse(clientRepo.peerRelays.contains(msgIds[1] to serverSigner.deviceId))
      assertFalse(clientRepo.peerRelays.contains(msgIds[2] to serverSigner.deviceId))
      assertFalse(clientRepo.peerRelays.contains(msgIds[3] to serverSigner.deviceId))

      // Reconnect: skips msgIds[0] (relayed), reconciles msgIds[1] as already seen on server (zero duplicate
      // re-transmission of payload), and transfers remaining msgIds[2] and msgIds[3].
      val (cliReconnect, srvReconnect) =
        runExchangePair(
          clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) }),
          serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) }),
        )

      assertEquals(2, cliReconnect.sentMessagesCount)
      assertEquals(2, srvReconnect.receivedMessagesCount)
      msgIds.forEach { id -> assertTrue(serverRepo.seen.containsKey(id)) }
      assertTrue(clientRepo.peerRelays.contains(msgIds[2] to serverSigner.deviceId))
      assertTrue(clientRepo.peerRelays.contains(msgIds[3] to serverSigner.deviceId))
      assertEquals(4, serverRepo.requests.size)
    }

  @Test
  fun managerDisconnectAndRetry_recoversPendingQueueWithoutCorruptionThroughWifiDirectManager() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val gen = UuidV7Generator()
      val realFactory = JavaNetWifiDirectSocketFactory()
      val serverPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

      val obsGo = WifiDirectSystemStateObserver(
        object : WifiDirectSystemStateSource {
          override fun readSystemState(p2pEnabledHint: Boolean?) =
            WifiDirectSystemState(
              WifiDirectPermissionPolicy.evaluate(34, true, true) { true },
              WifiDirectCapabilityPolicy.evaluate(WifiDirectHardwareSnapshot(true, true, true, true)),
            )
        },
      )
      val obsCli = WifiDirectSystemStateObserver(
        object : WifiDirectSystemStateSource {
          override fun readSystemState(p2pEnabledHint: Boolean?) =
            WifiDirectSystemState(
              WifiDirectPermissionPolicy.evaluate(34, true, true) { true },
              WifiDirectCapabilityPolicy.evaluate(WifiDirectHardwareSnapshot(true, true, true, true)),
            )
        },
      )

      fun makeBackend(): Pair<WifiDirectBackend, MutableList<WifiDirectBackendCallbacks>> {
        val cbs = mutableListOf<WifiDirectBackendCallbacks>()
        val backend = object : WifiDirectBackend {
          override fun openChannel(generation: Long, callbacks: WifiDirectBackendCallbacks): WifiDirectHandle {
            cbs.add(callbacks)
            return object : WifiDirectHandle {
              override fun discoverPeers(generation: Long) = true
              override fun stopPeerDiscovery(generation: Long) {}
              override fun requestPeers(generation: Long) {}
              override fun connect(generation: Long, peerAddress: String, groupOwnerIntent: Int): Boolean {
                callbacks.onConnectInitiated(generation, peerAddress, true, null)
                return true
              }
              override fun cancelConnect(generation: Long) {}
              override fun requestConnectionInfo(generation: Long) {}
              override fun removeGroup(generation: Long) {}
              override fun close() {}
            }
          }
        }
        return backend to cbs
      }

      val (backendGo, cbsGo) = makeBackend()
      val (backendCli, cbsCli) = makeBackend()

      val signerGo = SoftwareEcdsaMessageSigner()
      val signerCli = SoftwareEcdsaMessageSigner()
      val repoGo = InMemoryQueueRepo()
      val repoCli = InMemoryQueueRepo()
      val routerGo = MeshRouter(repoGo, signerGo, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      val routerCli = MeshRouter(repoCli, signerCli, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val (req1, env1) = createSignedMessage(signerGo, clock.get(), gen, "Manager Bulk 1")
      val (req2, env2) = createSignedMessage(signerGo, clock.get() + 1, gen, "Manager Bulk 2")
      listOf(req1 to env1, req2 to env2).forEach { (r, e) ->
        repoGo.requests[r.id] = r
        repoGo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(e, clock.get(), clock.get(), OutboxState.PENDING))
      }

      val failFirstClientTransfer = AtomicBoolean(true)
      val flakyFactory = object : WifiDirectSocketFactory {
        override fun openServerSocket(port: Int, backlog: Int, bindAddress: InetAddress?): WifiDirectServerSocketHandle =
          realFactory.openServerSocket(port, backlog, bindAddress)

        override fun connectClientSocket(host: InetAddress, port: Int, connectTimeoutMs: Int, readTimeoutMs: Int): WifiDirectSocketHandle {
          if (failFirstClientTransfer.getAndSet(false)) {
            throw IOException("Simulated physical link drop on first connect")
          }
          return realFactory.connectClientSocket(host, port, connectTimeoutMs, readTimeoutMs)
        }
      }

      val goManager = WifiDirectManager(
        identitySigner = signerGo,
        meshRouter = routerGo,
        isMessageAlreadyKnown = { repoGo.isDuplicateMessage(it) },
        systemStateObserver = obsGo,
        backend = backendGo,
        coroutineScope = this,
        ioDispatcher = Dispatchers.IO,
        clockMs = { clock.get() },
        serverPort = serverPort,
        groupFormationTimeoutMs = 5_000L,
      )
      val cliManager = WifiDirectManager(
        identitySigner = signerCli,
        meshRouter = routerCli,
        isMessageAlreadyKnown = { repoCli.isDuplicateMessage(it) },
        systemStateObserver = obsCli,
        backend = backendCli,
        socketFactory = flakyFactory,
        coroutineScope = this,
        ioDispatcher = Dispatchers.IO,
        clockMs = { clock.get() },
        serverPort = serverPort,
        groupFormationTimeoutMs = 5_000L,
        clientConnectRetryDelayMs = 10L,
        clientConnectRetryMaxAttempts = 1,
      )

      assertTrue(goManager.start(startDiscoveryIfReady = false))
      assertTrue(cliManager.start(startDiscoveryIfReady = false))
      cbsGo.single().onPeersAvailable(goManager.state.value.channelGeneration, listOf(WifiDirectPeer("CL:99", "Cli")))
      cbsCli.single().onPeersAvailable(cliManager.state.value.channelGeneration, listOf(WifiDirectPeer("GO:99", "Go")))

      // Attempt 1: Client drops during connect -> no queue corruption.
      val cliFailJob = async { cliManager.connectAndSync("GO:99") }
      runCurrent()
      cbsCli.single().onConnectionChanged(
        cliManager.state.value.channelGeneration,
        WifiDirectGroupInfo(true, false, InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val failedRes = cliFailJob.await()
      assertTrue(failedRes is WifiDirectConnectResult.Failed)
      assertTrue(repoGo.outbox.size == 2)
      assertTrue(repoGo.peerRelays.isEmpty())

      // Advance past 5s peer cooldown and retry cleanly -> transfers both messages!
      clock.addAndGet(10_000L)
      val goJob2 = async { goManager.connectAndSync("CL:99") }
      runCurrent()
      cbsGo.single().onConnectionChanged(
        goManager.state.value.channelGeneration,
        WifiDirectGroupInfo(true, true, InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val deadline = System.currentTimeMillis() + 3_000L
      while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < deadline) {
        runCurrent()
        Thread.sleep(10)
      }
      val cliJob2 = async { cliManager.connectAndSync("GO:99") }
      runCurrent()
      cbsCli.single().onConnectionChanged(
        cliManager.state.value.channelGeneration,
        WifiDirectGroupInfo(true, false, InetAddress.getLoopbackAddress()),
      )
      runCurrent()

      val goRes = goJob2.await() as WifiDirectConnectResult.Completed
      val cliRes = cliJob2.await() as WifiDirectConnectResult.Completed
      assertEquals(2, goRes.sentMessagesCount)
      assertEquals(2, cliRes.receivedMessagesCount)
      assertTrue(repoCli.seen.containsKey(env1.originPacket.messageId))
      assertTrue(repoCli.seen.containsKey(env2.originPacket.messageId))

      goManager.stop()
      cliManager.stop()
      runCurrent()
    }

  @Test
  fun multiBatchWithSmallPerBatchByteCap_continuesRemainingBatchesWithinSameSession() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val gen = UuidV7Generator()
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = InMemoryQueueRepo()
      val serverRepo = InMemoryQueueRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      // 6 messages of ~1.2 KB each; small per-batch cap (2.6 KB = max 2 msgs/batch) MUST continue across
      // multiple batches within ONE session while maxSessionBatchBytes (200 KB) allows all 6.
      val ids = mutableListOf<String>()
      repeat(6) { idx ->
        val (req, env) = createSignedMessage(clientSigner, clock + idx, gen, "PerBatch-$idx-" + "B".repeat(900))
        ids.add(env.originPacket.messageId)
        clientRepo.requests[req.id] = req
        clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))
      }

      val (cliOutcome, srvOutcome) =
        runExchangePair(
          clientExchange =
            WifiDirectSyncExchange(
              identitySigner = clientSigner,
              meshRouter = clientRouter,
              isMessageAlreadyKnown = { clientRepo.isDuplicateMessage(it) },
              transferBatchSize = 6,
              maxBatchPayloadBytes = 2_600,
              maxSessionBatchBytes = 200_000,
            ),
          serverExchange =
            WifiDirectSyncExchange(
              identitySigner = serverSigner,
              meshRouter = serverRouter,
              isMessageAlreadyKnown = { serverRepo.isDuplicateMessage(it) },
              transferBatchSize = 6,
              maxBatchPayloadBytes = 2_600,
              maxSessionBatchBytes = 200_000,
            ),
        )

      assertFalse(cliOutcome.deferredBySessionLimit)
      assertEquals(6, cliOutcome.sentMessagesCount)
      assertEquals(6, srvOutcome.receivedMessagesCount)
      assertTrue("Expected at least 3 batches due to per-batch byte cap", cliOutcome.batchesCompleted >= 3)
      ids.forEach { assertTrue(serverRepo.seen.containsKey(it)) }
    }

  @Test
  fun inboundSessionCipher_strictlyRejectsExceedingConfiguredMaxSessionBytes() {
    val cEph = EphemeralEcdhKeyPair.generate()
    val sEph = EphemeralEcdhKeyPair.generate()
    val hash = ByteArray(32) { 0x42 }
    val ctx = "ctx".toByteArray()
    val cliCipher = WifiDirectSessionCipher.establish(true, cEph, sEph.publicKeyBytes, hash, ctx)
    val srvCipher = WifiDirectSessionCipher.establish(false, sEph, cEph.publicKeyBytes, hash, ctx)
    try {
      val chunk1 = cliCipher.encryptFrame(WifiDirectFrameType.MESH_ENVELOPE, ByteArray(100) { 1 }, maxSessionBytes = 400)
      srvCipher.decryptFrame(WifiDirectFrameType.MESH_ENVELOPE, chunk1, maxSessionBytes = 250)
      val chunk2 = cliCipher.encryptFrame(WifiDirectFrameType.MESH_ENVELOPE, ByteArray(150) { 2 }, maxSessionBytes = 400)
      try {
        srvCipher.decryptFrame(WifiDirectFrameType.MESH_ENVELOPE, chunk2, maxSessionBytes = 250)
        fail("Expected IllegalArgumentException when configured maxSessionBytes exceeded")
      } catch (ex: IllegalArgumentException) {
        assertTrue(ex.message?.contains("session batch limit exceeded") == true)
      }
    } finally {
      cEph.close()
      sEph.close()
      cliCipher.close()
      srvCipher.close()
    }
  }
}
