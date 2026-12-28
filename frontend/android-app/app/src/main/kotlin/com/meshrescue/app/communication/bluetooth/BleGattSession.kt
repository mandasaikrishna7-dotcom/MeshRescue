package com.meshrescue.app.communication.bluetooth

import com.google.protobuf.ByteString
import com.meshrescue.app.communication.bluetooth.proto.BleAuthFrame
import com.meshrescue.app.communication.bluetooth.proto.BleInventoryFrame
import com.meshrescue.app.communication.bluetooth.proto.BlePeerRole
import com.meshrescue.app.communication.bluetooth.proto.BleTransferAckFrame
import com.meshrescue.app.communication.messaging.EcdsaCryptoUtils
import com.meshrescue.app.communication.messaging.MeshEnvelope
import com.meshrescue.app.communication.messaging.MessageSigner
import java.security.SecureRandom
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class BleSessionState {
  CREATED,
  AUTHENTICATING,
  INVENTORY_SYNC,
  TRANSFERRING,
  CLOSING,
  CLOSED,
}

enum class BleSessionCloseCategory {
  COMPLETED,
  HANDSHAKE_TIMEOUT,
  CHUNK_TIMEOUT,
  SESSION_IDLE_TIMEOUT,
  SESSION_MAX_DURATION,
  SESSION_MAX_FRAMES,
  CRYPTO_ERROR,
  PROTOCOL_VIOLATION,
  AUTH_FAILED,
  LINK_ERROR,
  EXTERNAL_CLOSE,
}

data class BleSessionCloseReason(
  val category: BleSessionCloseCategory,
  val message: String,
)

data class BleSessionSnapshot(
  val state: BleSessionState,
  val role: BleHandshakeRole,
  val attMtu: Int,
  val verifiedPeerDeviceId: String? = null,
  val closeReason: BleSessionCloseReason? = null,
  val transferredMessagesCount: Int = 0,
  val receivedMessagesCount: Int = 0,
)

/**
 * Pure-Kotlin bidirectional ATT chunk link transport implemented by Android `BleGattClient` /
 * `BleGattServer` adapters (Stage 2C-4B/C) and in-memory loopback harnesses in JVM tests.
 */
interface BleGattLinkTransport {
  val role: BleHandshakeRole
  val attMtu: Int

  suspend fun sendCharacteristicChunk(
    characteristicRole: BleCharacteristicRole,
    chunkBytes: ByteArray,
  )

  suspend fun closeLink(reason: String)
}

/**
 * Pure-Kotlin BLE GATT session engine executing:
 * - Mutual ECDSA + Ephemeral P-256 ECDH + 5-step confirmation handshake (`HELLO_INIT..HELLO_SESSION_READY`)
 * - Strict pre-auth guard rejecting `INVENTORY` / `DATA_*` / `TRANSFER_ACK` before `HELLO_SESSION_READY`
 * - Per-characteristic `BleStreamIdAllocator` + `ChunkReassembler`
 * - Single sequential cross-characteristic inbound actor protecting `BleSessionCipher` monotonic counters
 * - Outbound `Mutex` serialization ensuring encrypted frame counters match ATT wire arrival order
 * - Bounded `INVENTORY_SYNC` + `BleWireEnvelope` + `BleTransferAckFrame` coordination via [BleInventorySyncAdapter]
 * - Handshake (`4s`), chunk (`3s`/`10s`), session idle (`15s`), and max session duration (`5m`) / frame (`2,048`) limits
 */
class BleGattSession(
  private val linkTransport: BleGattLinkTransport,
  private val identitySigner: MessageSigner,
  private val syncAdapter: BleInventorySyncAdapter,
  private val coroutineScope: CoroutineScope,
  private val localCapabilitiesMask: Int = 0,
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val secureRandom: SecureRandom = SecureRandom(),
  private val watchdogIntervalMs: Long = DEFAULT_WATCHDOG_INTERVAL_MS,
  private val onSessionAuthenticated: (suspend (verifiedPeerDeviceId: String) -> Unit)? = null,
  private val onSessionClosed: ((BleSessionCloseReason) -> Unit)? = null,
) {
  val role: BleHandshakeRole = linkTransport.role
  val attMtu: Int = linkTransport.attMtu

  private val sessionContext: ByteArray = BleSessionContext.build(attMtu)

  private val stateLock = Any()
  private val outboundMutex = Mutex()
  private val syncMutex = Mutex()

  private var currentState: BleSessionState = BleSessionState.CREATED
  private var closeReason: BleSessionCloseReason? = null
  private var verifiedPeerDeviceId: String? = null
  private var handshakeStartedAtMs: Long = 0L
  private var sessionReadyAtMs: Long? = null
  private var lastActivityAtMs: Long = clockMs()
  private var transferredMessagesCount: Int = 0
  private var receivedMessagesCount: Int = 0

  private var localEphemeralKeyPair: EphemeralEcdhKeyPair? = null
  private var sessionCipher: BleSessionCipher? = null

  // Handshake context state owned strictly by the single inbound session actor.
  private enum class AuthSubState {
    NOT_STARTED,
    AWAITING_CHALLENGE,
    AWAITING_INIT,
    AWAITING_PROVE,
    AWAITING_CONFIRM,
    AWAITING_CONFIRM_ACK,
    AWAITING_CONFIRM_COMPLETE,
    AWAITING_CONFIRM_FINAL_ACK,
    AWAITING_SESSION_READY,
    COMPLETED,
  }

  private var authSubState: AuthSubState = AuthSubState.NOT_STARTED
  private var clientNonce: ByteArray? = null
  private var clientDeviceId: String? = null
  private var clientIdentityPub: ByteArray? = null
  private var clientEphemeralPub: ByteArray? = null
  private var clientCapsMask: Int = 0
  private var serverNonce: ByteArray? = null
  private var serverDeviceId: String? = null
  private var serverIdentityPub: ByteArray? = null
  private var serverEphemeralPub: ByteArray? = null
  private var serverCapsMask: Int = 0

  // Per-characteristic outbound stream allocators (each starts at 0).
  private val outboundAllocators: Map<BleCharacteristicRole, BleStreamIdAllocator> =
    outboundCharacteristicsForRole(role).associateWith { BleStreamIdAllocator() }

  // Per-characteristic inbound reassemblers owned strictly by the single inbound actor.
  private val inboundReassemblers: Map<BleCharacteristicRole, ChunkReassembler> =
    inboundCharacteristicsForRole(role).associateWith { chRole ->
      ChunkReassembler(channelSpecForInbound(chRole), clockMs = clockMs)
    }

  private data class InboundChunkEvent(
    val characteristicRole: BleCharacteristicRole,
    val chunkBytes: ByteArray,
  )

  private val inboundChannel = Channel<InboundChunkEvent>(INBOUND_QUEUE_CAPACITY)
  private var actorJob: Job? = null
  private var watchdogJob: Job? = null

  private val authReadyDeferred = CompletableDeferred<String>()
  private val peerInventoryDoneDeferred = CompletableDeferred<Unit>()

  // Inventory sync & transfer state.
  @Volatile
  private var offeredEnvelopesById: Map<String, MeshEnvelope> = emptyMap()
  private val pendingOutboundTransfers = Collections.synchronizedMap(LinkedHashMap<String, PendingOutboundTransfer>())
  private val pendingAckDeferreds = Collections.synchronizedMap(LinkedHashMap<String, CompletableDeferred<TransferAckHandlingResult>>())
  private val activeOutboundTransferJobs = Collections.synchronizedSet(LinkedHashSet<Job>())
  private val requestedIdsInSession = HashSet<String>()
  private val peerRequestedIdsInSession = HashSet<String>()
  private val outstandingRequestedFromPeer = Collections.synchronizedSet(LinkedHashSet<String>())
  private val peerWantRoundArrivedSignal = MutableStateFlow(0)
  private val allRequestedArrivedSignal = MutableStateFlow(0)
  private var nextWantRoundToSend: Int = 1
  private var expectedWantRoundFromPeer: Int = 1
  private var expectedSummaryPageFromPeer: Int = 0
  private var peerSummariesFinished: Boolean = false

  private val _snapshot =
    MutableStateFlow(
      BleSessionSnapshot(
        state = BleSessionState.CREATED,
        role = role,
        attMtu = attMtu,
      ),
    )
  val snapshot: StateFlow<BleSessionSnapshot> = _snapshot.asStateFlow()

  init {
    require(attMtu in BleProtocolConstants.ATT_MIN_MTU..BleProtocolConstants.ATT_PREFERRED_MTU) {
      "ATT MTU $attMtu out of valid range"
    }
    require(watchdogIntervalMs >= 10L) {
      "watchdogIntervalMs must be >= 10 ms, was $watchdogIntervalMs"
    }
  }

  /**
   * Starts the sequential inbound actor, watchdog, and transitions to [BleSessionState.AUTHENTICATING].
   * For [BleHandshakeRole.CLIENT], also transmits `HELLO_INIT`.
   */
  suspend fun start(): Boolean {
    val shouldSendHelloInit =
      synchronized(stateLock) {
        if (currentState != BleSessionState.CREATED) return false
        currentState = BleSessionState.AUTHENTICATING
        handshakeStartedAtMs = clockMs()
        lastActivityAtMs = handshakeStartedAtMs
        authSubState =
          if (role == BleHandshakeRole.CLIENT) {
            AuthSubState.AWAITING_CHALLENGE
          } else {
            AuthSubState.AWAITING_INIT
          }
        publishSnapshotLocked()
        role == BleHandshakeRole.CLIENT
      }

    launchActorAndWatchdog()

    if (shouldSendHelloInit) {
      try {
        sendHelloInit()
      } catch (t: Throwable) {
        closeWithFailure(
          category = classifyThrowable(t, BleSessionCloseCategory.LINK_ERROR),
          message = t.message ?: "Failed to send HELLO_INIT",
        )
        return false
      }
    }
    return true
  }

  suspend fun awaitAuthenticated(timeoutCleanupHandledInternally: Boolean = true): String =
    try {
      authReadyDeferred.await()
    } catch (t: Throwable) {
      if (!timeoutCleanupHandledInternally) {
        closeWithFailure(BleSessionCloseCategory.AUTH_FAILED, t.message ?: "Handshake failed")
      }
      throw t
    }

  /**
   * Runs bounded inventory advertisement, awaits the peer's summaries & requested incoming
   * deliveries, and awaits completion of any outbound transfers & link ACKs requested by the peer.
   */
  suspend fun synchronizeInventoryAndTransfer(
    outboundBatchLimit: Int = BleInventorySyncAdapter.DEFAULT_OUTBOUND_BATCH_LIMIT,
    peerWantGraceMs: Long = DEFAULT_PEER_WANT_GRACE_MS,
  ): BleSessionSnapshot {
    val peerId = authReadyDeferred.await()
    val prepared =
      syncMutex.withLock {
        val result =
          syncAdapter.prepareOutboundInventory(
            verifiedPeerDeviceId = peerId,
            batchLimit = outboundBatchLimit,
          )
        offeredEnvelopesById = result.eligibleEnvelopesById
        result
      }

    for (summaryFrame in prepared.summaryFrames) {
      if (!isTrafficAllowed()) {
        return _snapshot.value
      }
      sendEncryptedControlFrame(
        characteristicRole = BleCharacteristicRole.INVENTORY,
        frameType = BleFrameType.INVENTORY,
        payloadBytes = BleProtocolCodec.encodeInventoryFrame(summaryFrame),
      )
    }

    // 1. Wait until the peer finishes sending all of its inventory summary pages.
    peerInventoryDoneDeferred.await()

    // 2. Wait until every message we requested across all WANT_IDS rounds has been received/ACKed.
    awaitAllRequestedArrivedOrClosed()

    // 3. Support multi-page WANT_IDS rounds (up to the offered summary count / 4-round limit),
    //    awaiting all outbound transfer jobs and avoiding premature exit after Round 1.
    val maxExpectedWantRounds =
      if (prepared.eligibleEnvelopesById.isEmpty()) 0 else prepared.summaryFrames.size
    while (isTrafficAllowed()) {
      awaitActiveOutboundTransfers()
      val roundsCompleted = synchronized(stateLock) { expectedWantRoundFromPeer - 1 }
      if (roundsCompleted >= maxExpectedWantRounds || !isTrafficAllowed()) {
        break
      }
      val arrived =
        withTimeoutOrNull(peerWantGraceMs) {
          peerWantRoundArrivedSignal.first { newCount ->
            newCount > roundsCompleted || !isTrafficAllowed()
          }
        }
      if (arrived == null) {
        break
      }
    }
    awaitActiveOutboundTransfers()

    return _snapshot.value
  }

  /**
   * Enqueues an incoming ATT chunk from any characteristic for sequential processing on the
   * single session actor. Safe to invoke from Android Binder callbacks or concurrent test threads.
   */
  fun onIncomingChunk(
    characteristicRole: BleCharacteristicRole,
    chunkBytes: ByteArray,
  ): Boolean {
    if (characteristicRole !in inboundReassemblers) {
      val snapshotNow = _snapshot.value
      if (snapshotNow.state != BleSessionState.CLOSED && snapshotNow.state != BleSessionState.CLOSING) {
        coroutineScope.launch {
          closeWithFailure(
            BleSessionCloseCategory.PROTOCOL_VIOLATION,
            "Unexpected inbound chunk on $characteristicRole for role $role",
          )
        }
      }
      return false
    }

    val stateNow = synchronized(stateLock) { currentState }
    if (stateNow == BleSessionState.CREATED ||
      stateNow == BleSessionState.CLOSING ||
      stateNow == BleSessionState.CLOSED
    ) {
      return false
    }

    val sendResult = inboundChannel.trySend(InboundChunkEvent(characteristicRole, chunkBytes.copyOf()))
    if (sendResult.isFailure) {
      coroutineScope.launch {
        closeWithFailure(
          BleSessionCloseCategory.PROTOCOL_VIOLATION,
          "Inbound session queue closed or overflowed",
        )
      }
      return false
    }
    return true
  }

  /**
   * Forces reactive watchdog evaluation (primarily for deterministic virtual-clock unit tests).
   */
  suspend fun checkTimeoutsNow() {
    evaluateTimeouts()
  }

  suspend fun close(
    category: BleSessionCloseCategory = BleSessionCloseCategory.EXTERNAL_CLOSE,
    message: String = "Session closed",
  ) {
    closeWithFailure(category, message)
  }

  private fun launchActorAndWatchdog() {
    val actor =
      coroutineScope.launch {
        try {
          for (event in inboundChannel) {
            processInboundChunkSequential(event.characteristicRole, event.chunkBytes)
            event.chunkBytes.fill(0)
            val stateAfter = synchronized(stateLock) { currentState }
            if (stateAfter == BleSessionState.CLOSING || stateAfter == BleSessionState.CLOSED) {
              break
            }
          }
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (t: Throwable) {
          closeWithFailure(
            category = classifyThrowable(t, BleSessionCloseCategory.PROTOCOL_VIOLATION),
            message = t.message ?: "Inbound actor failure",
          )
        }
      }

    val watchdog =
      coroutineScope.launch {
        try {
          while (isActive) {
            delay(watchdogIntervalMs)
            val stillOpen =
              synchronized(stateLock) {
                currentState != BleSessionState.CLOSING && currentState != BleSessionState.CLOSED
              }
            if (!stillOpen) break
            evaluateTimeouts()
          }
        } catch (cancel: CancellationException) {
          throw cancel
        }
      }

    synchronized(stateLock) {
      if (currentState == BleSessionState.CLOSING || currentState == BleSessionState.CLOSED) {
        actor.cancel()
        watchdog.cancel()
      } else {
        actorJob = actor
        watchdogJob = watchdog
      }
    }
  }

  private suspend fun evaluateTimeouts() {
    val now = clockMs()
    val stateNow = synchronized(stateLock) { currentState }
    if (stateNow == BleSessionState.CLOSING || stateNow == BleSessionState.CLOSED) return

    if (stateNow == BleSessionState.AUTHENTICATING) {
      val startedAt = synchronized(stateLock) { handshakeStartedAtMs }
      if ((now - startedAt) >= BleProtocolConstants.HANDSHAKE_TIMEOUT_MS) {
        closeWithFailure(
          BleSessionCloseCategory.HANDSHAKE_TIMEOUT,
          "BLE handshake exceeded ${BleProtocolConstants.HANDSHAKE_TIMEOUT_MS} ms",
        )
        return
      }
    }

    val cipher = synchronized(stateLock) { sessionCipher }
    if (cipher != null && cipher.isSessionExpired()) {
      val readyAt = synchronized(stateLock) { sessionReadyAtMs }
      val durationExpired =
        readyAt != null && (now - readyAt) >= BleProtocolConstants.MAX_SESSION_DURATION_MS
      if (durationExpired) {
        closeWithFailure(
          BleSessionCloseCategory.SESSION_MAX_DURATION,
          "Session reached ${BleProtocolConstants.MAX_SESSION_DURATION_MS} ms maximum lifetime",
        )
      } else {
        closeWithFailure(
          BleSessionCloseCategory.SESSION_MAX_FRAMES,
          "Session reached ${BleProtocolConstants.MAX_FRAMES_PER_SESSION} frame limit",
        )
      }
      return
    }

    for (reassembler in inboundReassemblers.values) {
      val timeoutOutcome = reassembler.checkTimeout()
      if (timeoutOutcome != null) {
        closeWithFailure(BleSessionCloseCategory.CHUNK_TIMEOUT, timeoutOutcome.reason)
        return
      }
    }

    if (stateNow == BleSessionState.INVENTORY_SYNC || stateNow == BleSessionState.TRANSFERRING) {
      val lastActivity = synchronized(stateLock) { lastActivityAtMs }
      if ((now - lastActivity) >= BleProtocolConstants.SESSION_IDLE_TIMEOUT_MS) {
        closeWithFailure(
          BleSessionCloseCategory.SESSION_IDLE_TIMEOUT,
          "Session idle for ${now - lastActivity} ms",
        )
      }
    }
  }

  private suspend fun processInboundChunkSequential(
    characteristicRole: BleCharacteristicRole,
    chunkBytes: ByteArray,
  ) {
    val stateNow = synchronized(stateLock) { currentState }
    if (stateNow == BleSessionState.CLOSING || stateNow == BleSessionState.CLOSED) return

    // Pre-auth strict gate: reject any non-PEER_AUTH chunk before HELLO_SESSION_READY!
    val cipherReady = synchronized(stateLock) { sessionCipher?.isSessionReady == true }
    if (characteristicRole != BleCharacteristicRole.PEER_AUTH) {
      if ((stateNow != BleSessionState.INVENTORY_SYNC && stateNow != BleSessionState.TRANSFERRING) ||
        !cipherReady
      ) {
        closeWithFailure(
          BleSessionCloseCategory.PROTOCOL_VIOLATION,
          "Rejected premature frame on $characteristicRole in state $stateNow",
        )
        return
      }
    } else if (stateNow == BleSessionState.AUTHENTICATING && synchronized(stateLock) { sessionCipher == null }) {
      // Unencrypted handshake phases (HELLO_INIT / HELLO_CHALLENGE / HELLO_PROVE) enforce the tighter
      // 148-chunk cap prior to reassembly allocation.
      val header =
        try {
          BleProtocolCodec.parseChunkHeader(chunkBytes, maxChunksAllowed = BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH)
        } catch (t: Throwable) {
          closeWithFailure(BleSessionCloseCategory.PROTOCOL_VIOLATION, t.message ?: "Invalid unencrypted auth chunk")
          return
        }
      // Header verified within 148-chunk unencrypted cap before passing to ChunkReassembler.
      if (header.totalChunks > BleProtocolConstants.MAX_CHUNKS_UNENCRYPTED_AUTH) {
        closeWithFailure(BleSessionCloseCategory.PROTOCOL_VIOLATION, "Unencrypted auth chunk count exceeded")
        return
      }
    }

    val reassembler = inboundReassemblers[characteristicRole] ?: return
    when (val outcome = reassembler.onChunkReceived(chunkBytes)) {
      is ChunkReassemblyOutcome.Pending,
      ChunkReassemblyOutcome.DuplicateIgnored,
      -> {
        synchronized(stateLock) { lastActivityAtMs = clockMs() }
      }

      is ChunkReassemblyOutcome.Failed -> {
        closeWithFailure(
          category =
            if (outcome.reason.contains("timed out", ignoreCase = true)) {
              BleSessionCloseCategory.CHUNK_TIMEOUT
            } else {
              BleSessionCloseCategory.PROTOCOL_VIOLATION
            },
          message = outcome.reason,
        )
      }

      is ChunkReassemblyOutcome.Complete -> {
        synchronized(stateLock) { lastActivityAtMs = clockMs() }
        try {
          handleCompleteInboundStream(
            characteristicRole = characteristicRole,
            streamId = outcome.streamId,
            reassembledBytes = outcome.payloadBytes,
          )
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (t: Throwable) {
          closeWithFailure(
            category = classifyThrowable(t, BleSessionCloseCategory.PROTOCOL_VIOLATION),
            message = t.message ?: "Inbound stream processing failed",
          )
        } finally {
          outcome.payloadBytes.fill(0)
        }
      }
    }
  }

  private suspend fun handleCompleteInboundStream(
    characteristicRole: BleCharacteristicRole,
    streamId: Int,
    reassembledBytes: ByteArray,
  ) {
    if (characteristicRole == BleCharacteristicRole.PEER_AUTH) {
      handleInboundAuthStream(reassembledBytes)
      return
    }

    val cipher =
      synchronized(stateLock) { sessionCipher }
        ?: throw IllegalStateException("Missing BleSessionCipher for post-handshake traffic")
    if (!cipher.isSessionReady) {
      throw IllegalStateException("Session cipher is not in SESSION_READY state")
    }

    val plaintextOuter = cipher.decryptPostHandshakeFrame(characteristicRole, streamId, reassembledBytes)
    val maxOuterBytes =
      if (characteristicRole == BleCharacteristicRole.DATA_TX ||
        characteristicRole == BleCharacteristicRole.DATA_RX
      ) {
        BleProtocolConstants.MAX_OUTER_WIRE_FRAME_BYTES
      } else {
        BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES
      }
    val outer = BleProtocolCodec.decodeOuterFrame(plaintextOuter, expectedMaxOuterBytes = maxOuterBytes)

    when (characteristicRole) {
      BleCharacteristicRole.INVENTORY -> {
        require(outer.frameType == BleFrameType.INVENTORY) {
          "Expected INVENTORY outer frame, got ${outer.frameType}"
        }
        handleInboundInventoryFrame(BleProtocolCodec.decodeInventoryFrame(outer.payloadBytes))
      }

      BleCharacteristicRole.DATA_TX,
      BleCharacteristicRole.DATA_RX,
      -> {
        require(outer.frameType == BleFrameType.MESH_ENVELOPE) {
          "Expected MESH_ENVELOPE outer frame, got ${outer.frameType}"
        }
        handleInboundWireEnvelope(outer.payloadBytes)
      }

      BleCharacteristicRole.TRANSFER_ACK -> {
        require(outer.frameType == BleFrameType.TRANSFER_ACK) {
          "Expected TRANSFER_ACK outer frame, got ${outer.frameType}"
        }
        handleInboundTransferAckFrame(BleProtocolCodec.decodeTransferAckFrame(outer.payloadBytes))
      }

      BleCharacteristicRole.PEER_AUTH -> error("Handled above")
    }
  }

  private suspend fun handleInboundAuthStream(reassembledBytes: ByteArray) {
    when (authSubState) {
      AuthSubState.AWAITING_INIT,
      AuthSubState.AWAITING_CHALLENGE,
      AuthSubState.AWAITING_PROVE,
      -> {
        require(reassembledBytes.size <= BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES) {
          "Unencrypted auth outer frame ${reassembledBytes.size} exceeds ${BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES}"
        }
        val outer =
          BleProtocolCodec.decodeOuterFrame(
            reassembledBytes,
            expectedMaxOuterBytes = BleProtocolConstants.MAX_CONTROL_OUTER_FRAME_BYTES,
          )
        require(outer.frameType == BleFrameType.AUTH) {
          "Expected AUTH outer frame, got ${outer.frameType}"
        }
        val authFrame = BleProtocolCodec.decodeAuthFrame(outer.payloadBytes)
        when (authSubState) {
          AuthSubState.AWAITING_INIT -> onHelloInitReceived(authFrame)
          AuthSubState.AWAITING_CHALLENGE -> onHelloChallengeReceived(authFrame)
          AuthSubState.AWAITING_PROVE -> onHelloProveReceived(authFrame)
          else -> throw IllegalStateException("Unexpected auth state $authSubState")
        }
      }

      AuthSubState.AWAITING_CONFIRM -> onEncryptedConfirmReceived(BleHandshakeConfirmStep.HELLO_CONFIRM, reassembledBytes)
      AuthSubState.AWAITING_CONFIRM_ACK -> onEncryptedConfirmReceived(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK, reassembledBytes)
      AuthSubState.AWAITING_CONFIRM_COMPLETE -> onEncryptedConfirmReceived(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE, reassembledBytes)
      AuthSubState.AWAITING_CONFIRM_FINAL_ACK -> onEncryptedConfirmReceived(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK, reassembledBytes)
      AuthSubState.AWAITING_SESSION_READY -> onEncryptedConfirmReceived(BleHandshakeConfirmStep.HELLO_SESSION_READY, reassembledBytes)

      AuthSubState.NOT_STARTED,
      AuthSubState.COMPLETED,
      -> throw IllegalStateException("Unexpected CHAR_PEER_AUTH frame in state $authSubState")
    }
  }

  private suspend fun sendHelloInit() {
    val eph = EphemeralEcdhKeyPair.generate()
    localEphemeralKeyPair = eph
    val nonce = ByteArray(BleProtocolConstants.HANDSHAKE_NONCE_BYTES).also { secureRandom.nextBytes(it) }
    clientNonce = nonce
    clientDeviceId = identitySigner.deviceId
    clientIdentityPub = identitySigner.publicKeyBytes.copyOf()
    clientEphemeralPub = eph.publicKeyBytes.copyOf()
    clientCapsMask = localCapabilitiesMask

    val frame =
      BleAuthFrame.newBuilder()
        .setHelloInit(
          BleAuthFrame.HelloInit.newBuilder()
            .setProtocolVersion(BleProtocolConstants.PROTOCOL_VERSION_1)
            .setRole(BlePeerRole.BLE_PEER_ROLE_CLIENT)
            .setClientDeviceId(identitySigner.deviceId)
            .setClientIdentityPublicKey(ByteString.copyFrom(identitySigner.publicKeyBytes))
            .setClientEphemeralPublicKey(ByteString.copyFrom(eph.publicKeyBytes))
            .setClientNonce(ByteString.copyFrom(nonce))
            .setClientCapabilitiesMask(localCapabilitiesMask)
            .setSessionContext(ByteString.copyFrom(sessionContext)),
        )
        .build()

    val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, BleProtocolCodec.encodeAuthFrame(frame))
    sendPlaintextUnencryptedAuth(outer)
  }

  private suspend fun onHelloInitReceived(frame: BleAuthFrame) {
    require(role == BleHandshakeRole.SERVER && authSubState == AuthSubState.AWAITING_INIT)
    require(frame.variantCase == BleAuthFrame.VariantCase.HELLO_INIT) {
      "Expected HELLO_INIT, got ${frame.variantCase}"
    }
    val init = frame.helloInit
    require(BleSessionContext.matches(init.sessionContext.toByteArray(), attMtu)) {
      "HELLO_INIT sessionContext mismatch for attMtu=$attMtu"
    }
    val cliIdPub = init.clientIdentityPublicKey.toByteArray()
    val cliEphPub = init.clientEphemeralPublicKey.toByteArray()
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(cliIdPub)
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(cliEphPub)
    require(EcdsaCryptoUtils.deriveDeviceId(cliIdPub) == init.clientDeviceId) {
      "clientDeviceId mismatch in HELLO_INIT"
    }
    require(init.clientDeviceId != identitySigner.deviceId) {
      "Peer claimed identical local deviceId in HELLO_INIT"
    }

    clientDeviceId = init.clientDeviceId
    clientIdentityPub = cliIdPub
    clientEphemeralPub = cliEphPub
    clientNonce = init.clientNonce.toByteArray()
    clientCapsMask = init.clientCapabilitiesMask

    val eph = EphemeralEcdhKeyPair.generate()
    localEphemeralKeyPair = eph
    val srvNonce = ByteArray(BleProtocolConstants.HANDSHAKE_NONCE_BYTES).also { secureRandom.nextBytes(it) }
    serverNonce = srvNonce
    serverDeviceId = identitySigner.deviceId
    serverIdentityPub = identitySigner.publicKeyBytes.copyOf()
    serverEphemeralPub = eph.publicKeyBytes.copyOf()
    serverCapsMask = localCapabilitiesMask

    val transcriptHash = BleHandshakeTranscript.computeTranscriptHash(buildTranscriptInput())
    val serverSig = BleHandshakeTranscript.signServerAuth(transcriptHash, identitySigner)

    val challenge =
      BleAuthFrame.newBuilder()
        .setHelloChallenge(
          BleAuthFrame.HelloChallenge.newBuilder()
            .setRole(BlePeerRole.BLE_PEER_ROLE_SERVER)
            .setServerDeviceId(identitySigner.deviceId)
            .setServerIdentityPublicKey(ByteString.copyFrom(identitySigner.publicKeyBytes))
            .setServerEphemeralPublicKey(ByteString.copyFrom(eph.publicKeyBytes))
            .setServerNonce(ByteString.copyFrom(srvNonce))
            .setServerCapabilitiesMask(localCapabilitiesMask)
            .setServerTranscriptSignature(ByteString.copyFrom(serverSig)),
        )
        .build()

    authSubState = AuthSubState.AWAITING_PROVE
    val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, BleProtocolCodec.encodeAuthFrame(challenge))
    sendPlaintextUnencryptedAuth(outer)
  }

  private suspend fun onHelloChallengeReceived(frame: BleAuthFrame) {
    require(role == BleHandshakeRole.CLIENT && authSubState == AuthSubState.AWAITING_CHALLENGE)
    require(frame.variantCase == BleAuthFrame.VariantCase.HELLO_CHALLENGE) {
      "Expected HELLO_CHALLENGE, got ${frame.variantCase}"
    }
    val ch = frame.helloChallenge
    val srvIdPub = ch.serverIdentityPublicKey.toByteArray()
    val srvEphPub = ch.serverEphemeralPublicKey.toByteArray()
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(srvIdPub)
    EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(srvEphPub)
    require(EcdsaCryptoUtils.deriveDeviceId(srvIdPub) == ch.serverDeviceId) {
      "serverDeviceId mismatch in HELLO_CHALLENGE"
    }
    require(ch.serverDeviceId != identitySigner.deviceId) {
      "Server claimed identical local deviceId in HELLO_CHALLENGE"
    }

    serverDeviceId = ch.serverDeviceId
    serverIdentityPub = srvIdPub
    serverEphemeralPub = srvEphPub
    serverNonce = ch.serverNonce.toByteArray()
    serverCapsMask = ch.serverCapabilitiesMask

    val transcriptHash = BleHandshakeTranscript.computeTranscriptHash(buildTranscriptInput())
    val verified =
      BleHandshakeTranscript.verifyServerAuth(
        transcriptHash = transcriptHash,
        signatureDer = ch.serverTranscriptSignature.toByteArray(),
        serverIdentityPublicKey = srvIdPub,
      )
    if (!verified) {
      throw SecurityException("Invalid server transcript ECDSA signature in HELLO_CHALLENGE")
    }

    val clientSig = BleHandshakeTranscript.signClientAuth(transcriptHash, identitySigner)
    val eph = localEphemeralKeyPair ?: throw IllegalStateException("Missing client ephemeral ECDH keypair")
    val cipher =
      BleSessionCipher.fromEcdhHandshake(
        role = BleHandshakeRole.CLIENT,
        localEphemeralKeyPair = eph,
        peerEphemeralPublicKeyDer = srvEphPub,
        transcriptHash = transcriptHash,
        sessionContext = sessionContext,
        clockMs = clockMs,
      )
    eph.close()
    localEphemeralKeyPair = null
    synchronized(stateLock) { sessionCipher = cipher }

    val prove =
      BleAuthFrame.newBuilder()
        .setHelloProve(
          BleAuthFrame.HelloProve.newBuilder()
            .setClientTranscriptSignature(ByteString.copyFrom(clientSig)),
        )
        .build()

    authSubState = AuthSubState.AWAITING_CONFIRM
    val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.AUTH, BleProtocolCodec.encodeAuthFrame(prove))
    sendPlaintextUnencryptedAuth(outer)
  }

  private suspend fun onHelloProveReceived(frame: BleAuthFrame) {
    require(role == BleHandshakeRole.SERVER && authSubState == AuthSubState.AWAITING_PROVE)
    require(frame.variantCase == BleAuthFrame.VariantCase.HELLO_PROVE) {
      "Expected HELLO_PROVE, got ${frame.variantCase}"
    }
    val transcriptHash = BleHandshakeTranscript.computeTranscriptHash(buildTranscriptInput())
    val cliPub = clientIdentityPub ?: throw IllegalStateException("Missing client identity public key")
    val cliEph = clientEphemeralPub ?: throw IllegalStateException("Missing client ephemeral public key")
    val verified =
      BleHandshakeTranscript.verifyClientAuth(
        transcriptHash = transcriptHash,
        signatureDer = frame.helloProve.clientTranscriptSignature.toByteArray(),
        clientIdentityPublicKey = cliPub,
      )
    if (!verified) {
      throw SecurityException("Invalid client transcript ECDSA signature in HELLO_PROVE")
    }

    val eph = localEphemeralKeyPair ?: throw IllegalStateException("Missing server ephemeral ECDH keypair")
    val cipher =
      BleSessionCipher.fromEcdhHandshake(
        role = BleHandshakeRole.SERVER,
        localEphemeralKeyPair = eph,
        peerEphemeralPublicKeyDer = cliEph,
        transcriptHash = transcriptHash,
        sessionContext = sessionContext,
        clockMs = clockMs,
      )
    eph.close()
    localEphemeralKeyPair = null
    synchronized(stateLock) { sessionCipher = cipher }

    authSubState = AuthSubState.AWAITING_CONFIRM_ACK
    val encryptedConfirm = cipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM)
    sendRawChunked(BleCharacteristicRole.PEER_AUTH, encryptedConfirm, BleLinkChannelSpec.ENCRYPTED_CONTROL)
  }

  private suspend fun onEncryptedConfirmReceived(
    expectedStep: BleHandshakeConfirmStep,
    encryptedUnit: ByteArray,
  ) {
    val cipher =
      synchronized(stateLock) { sessionCipher }
        ?: throw IllegalStateException("Missing sessionCipher during $expectedStep")

    cipher.decryptHandshakeConfirmation(expectedStep, encryptedUnit)

    when (expectedStep) {
      BleHandshakeConfirmStep.HELLO_CONFIRM -> {
        require(role == BleHandshakeRole.CLIENT)
        authSubState = AuthSubState.AWAITING_CONFIRM_COMPLETE
        val ack = cipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK)
        sendRawChunked(BleCharacteristicRole.PEER_AUTH, ack, BleLinkChannelSpec.ENCRYPTED_CONTROL)
      }

      BleHandshakeConfirmStep.HELLO_CONFIRM_ACK -> {
        require(role == BleHandshakeRole.SERVER)
        authSubState = AuthSubState.AWAITING_CONFIRM_FINAL_ACK
        val complete = cipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE)
        sendRawChunked(BleCharacteristicRole.PEER_AUTH, complete, BleLinkChannelSpec.ENCRYPTED_CONTROL)
      }

      BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE -> {
        require(role == BleHandshakeRole.CLIENT)
        authSubState = AuthSubState.AWAITING_SESSION_READY
        val finalAck = cipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK)
        sendRawChunked(BleCharacteristicRole.PEER_AUTH, finalAck, BleLinkChannelSpec.ENCRYPTED_CONTROL)
        // Client stays in AUTHENTICATING awaiting HELLO_SESSION_READY!
      }

      BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK -> {
        require(role == BleHandshakeRole.SERVER)
        val ready = cipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY)
        sendRawChunked(BleCharacteristicRole.PEER_AUTH, ready, BleLinkChannelSpec.ENCRYPTED_CONTROL)
        completeSessionAuthentication(peerDeviceId = clientDeviceId!!)
      }

      BleHandshakeConfirmStep.HELLO_SESSION_READY -> {
        require(role == BleHandshakeRole.CLIENT)
        completeSessionAuthentication(peerDeviceId = serverDeviceId!!)
      }
    }
  }

  private suspend fun completeSessionAuthentication(peerDeviceId: String) {
    synchronized(stateLock) {
      if (currentState == BleSessionState.CLOSING || currentState == BleSessionState.CLOSED) return
      authSubState = AuthSubState.COMPLETED
      verifiedPeerDeviceId = peerDeviceId
      sessionReadyAtMs = clockMs()
      lastActivityAtMs = sessionReadyAtMs!!
      currentState = BleSessionState.INVENTORY_SYNC
      publishSnapshotLocked()
    }
    onSessionAuthenticated?.invoke(peerDeviceId)
    authReadyDeferred.complete(peerDeviceId)
  }

  private suspend fun handleInboundInventoryFrame(frame: BleInventoryFrame) {
    val peerId =
      synchronized(stateLock) { verifiedPeerDeviceId }
        ?: throw IllegalStateException("Peer not authenticated")

    when (frame.variantCase) {
      BleInventoryFrame.VariantCase.SUMMARY -> {
        val summary = frame.summary
        require(!peerSummariesFinished) {
          "Received unsolicited INVENTORY_SUMMARY after hasMorePages=false"
        }
        require(summary.pageIndex == expectedSummaryPageFromPeer) {
          "Unexpected INVENTORY_SUMMARY pageIndex ${summary.pageIndex} (expected $expectedSummaryPageFromPeer)"
        }
        require(summary.pageIndex < BleProtocolConstants.MAX_WANT_IDS_ROUNDS_PER_SESSION) {
          "INVENTORY_SUMMARY pageIndex ${summary.pageIndex} exceeds session limit"
        }
        expectedSummaryPageFromPeer++

        val selection =
          syncMutex.withLock {
            syncAdapter.buildWantIdsForSummary(
              summary = summary,
              alreadyRequestedIds = requestedIdsInSession,
              nextRoundIndex = nextWantRoundToSend,
            )
          }
        when (selection) {
          is WantIdsSelectionResult.Wanted -> {
            nextWantRoundToSend++
            outstandingRequestedFromPeer.addAll(selection.requestedIds)
            sendEncryptedControlFrame(
              characteristicRole = BleCharacteristicRole.INVENTORY,
              frameType = BleFrameType.INVENTORY,
              payloadBytes = BleProtocolCodec.encodeInventoryFrame(selection.wantIdsFrame),
            )
          }
          WantIdsSelectionResult.NoneNeeded -> Unit
          WantIdsSelectionResult.RoundLimitExceeded -> {
            throw IllegalArgumentException("Exceeded WANT_IDS round or ID limits")
          }
        }
        if (!summary.hasMorePages) {
          peerSummariesFinished = true
          peerInventoryDoneDeferred.complete(Unit)
        }
      }

      BleInventoryFrame.VariantCase.WANT_IDS -> {
        val wantIds = frame.wantIds
        val (resolution, completedRoundSignal) =
          syncMutex.withLock {
            val expectedRound = synchronized(stateLock) { expectedWantRoundFromPeer }
            val res =
              syncAdapter.resolveOutboundForWantIds(
                wantIds = wantIds,
                verifiedPeerDeviceId = peerId,
                eligibleEnvelopesById = offeredEnvelopesById,
                expectedRoundIndex = expectedRound,
                alreadyRequestedByPeer = peerRequestedIdsInSession,
              )
            if (res is WantIdsResolutionResult.Approved) {
              val roundSignal =
                synchronized(stateLock) {
                  expectedWantRoundFromPeer++
                  expectedWantRoundFromPeer - 1
                }
              res to roundSignal
            } else {
              res to -1
            }
          }
        when (resolution) {
          is WantIdsResolutionResult.RejectedProtocolViolation -> {
            throw IllegalArgumentException(resolution.reason)
          }

          is WantIdsResolutionResult.Approved -> {
            transitionToTransferringIfSyncing()
            val dataCharacteristic =
              if (role == BleHandshakeRole.CLIENT) BleCharacteristicRole.DATA_RX else BleCharacteristicRole.DATA_TX

            // Launch outbound transfer + ACK await asynchronously so inboundActor never blocks
            // waiting for incoming TRANSFER_ACK frames on inboundChannel.
            val transferJob =
              coroutineScope.launch(start = CoroutineStart.LAZY) {
                try {
                  for (envelope in resolution.envelopesToSend) {
                    if (!isTrafficAllowed()) break
                    sendOutboundEnvelopeAndTrackAck(
                      dataCharacteristic = dataCharacteristic,
                      envelope = envelope,
                    )
                  }
                } catch (cancel: CancellationException) {
                  throw cancel
                } catch (t: Throwable) {
                  closeWithFailure(
                    category = classifyThrowable(t, BleSessionCloseCategory.LINK_ERROR),
                    message = t.message ?: "Outbound envelope transfer failed",
                  )
                }
              }
            activeOutboundTransferJobs.add(transferJob)
            transferJob.invokeOnCompletion {
              activeOutboundTransferJobs.remove(transferJob)
            }
            transferJob.start()
            peerWantRoundArrivedSignal.value = completedRoundSignal
          }
        }
      }

      BleInventoryFrame.VariantCase.VARIANT_NOT_SET,
      null,
      -> throw IllegalArgumentException("Unrecognized BleInventoryFrame variant")
    }
  }

  private suspend fun handleInboundWireEnvelope(envelopePayloadBytes: ByteArray) {
    transitionToTransferringIfSyncing()
    val result =
      syncMutex.withLock {
        syncAdapter.receiveWireEnvelope(envelopePayloadBytes)
      }
    outstandingRequestedFromPeer.remove(result.messageId)
    allRequestedArrivedSignal.value = allRequestedArrivedSignal.value + 1
    if (result.outcome is com.meshrescue.app.communication.messaging.IncomingMessageOutcome.Accepted) {
      synchronized(stateLock) {
        receivedMessagesCount++
        publishSnapshotLocked()
      }
    }
    sendEncryptedControlFrame(
      characteristicRole = BleCharacteristicRole.TRANSFER_ACK,
      frameType = BleFrameType.TRANSFER_ACK,
      payloadBytes = BleProtocolCodec.encodeTransferAckFrame(result.ackFrame),
    )
  }

  private suspend fun handleInboundTransferAckFrame(ackFrame: BleTransferAckFrame) {
    val peerId = synchronized(stateLock) { verifiedPeerDeviceId }
    val messageId = BleBinaryUuid.fromByteString(ackFrame.messageId)
    val result =
      syncMutex.withLock {
        syncAdapter.handleTransferAck(
          ackFrame = ackFrame,
          verifiedPeerDeviceId = peerId,
          pendingTransfers = pendingOutboundTransfers,
        )
      }
    when (result) {
      is TransferAckHandlingResult.ConfirmedRelay -> {
        synchronized(stateLock) {
          transferredMessagesCount++
          publishSnapshotLocked()
        }
        pendingAckDeferreds.remove(messageId)?.complete(result)
      }
      is TransferAckHandlingResult.ScheduledRetry -> {
        pendingAckDeferreds.remove(messageId)?.complete(result)
      }
      is TransferAckHandlingResult.ProtocolViolation -> {
        pendingAckDeferreds.remove(messageId)?.complete(result)
        throw IllegalArgumentException(result.reason)
      }
    }
  }

  private suspend fun sendOutboundEnvelopeAndTrackAck(
    dataCharacteristic: BleCharacteristicRole,
    envelope: MeshEnvelope,
  ): TransferAckHandlingResult {
    val messageId = envelope.originPacket.messageId
    val pending =
      PendingOutboundTransfer(
        messageId = messageId,
        correlationRequestId = envelope.originPacket.correlationRequestId,
        originDeviceId = envelope.originPacket.originDeviceId,
      )
    val ackDeferred = CompletableDeferred<TransferAckHandlingResult>()
    pendingOutboundTransfers[messageId] = pending
    pendingAckDeferreds[messageId] = ackDeferred

    val encodedWire = BleProtocolCodec.encodeWireEnvelope(envelope)
    val outer = BleProtocolCodec.encodeOuterFrame(BleFrameType.MESH_ENVELOPE, encodedWire)

    outboundMutex.withLock {
      val cipher = requireTrafficCipherLocked()
      val allocator =
        outboundAllocators[dataCharacteristic]
          ?: error("No outbound allocator for $dataCharacteristic")
      val streamId = allocator.allocateNext()
      val encrypted = cipher.encryptPostHandshakeFrame(dataCharacteristic, streamId, outer)
      val chunks =
        BlePacketFramer.chunkPayload(
          streamId = streamId,
          payloadBytes = encrypted,
          attMtu = attMtu,
          channelSpec = BleLinkChannelSpec.ENCRYPTED_DATA,
        )
      for (chunk in chunks) {
        linkTransport.sendCharacteristicChunk(dataCharacteristic, chunk)
        synchronized(stateLock) { lastActivityAtMs = clockMs() }
      }
    }

    return ackDeferred.await()
  }

  private suspend fun sendPlaintextUnencryptedAuth(outerBytes: ByteArray) {
    outboundMutex.withLock {
      val stateNow = synchronized(stateLock) { currentState }
      check(stateNow == BleSessionState.AUTHENTICATING) {
        "Cannot send unencrypted AUTH frame in state $stateNow"
      }
      val allocator = outboundAllocators.getValue(BleCharacteristicRole.PEER_AUTH)
      val streamId = allocator.allocateNext()
      val chunks =
        BlePacketFramer.chunkPayload(
          streamId = streamId,
          payloadBytes = outerBytes,
          attMtu = attMtu,
          channelSpec = BleLinkChannelSpec.UNENCRYPTED_AUTH,
        )
      for (chunk in chunks) {
        linkTransport.sendCharacteristicChunk(BleCharacteristicRole.PEER_AUTH, chunk)
        synchronized(stateLock) { lastActivityAtMs = clockMs() }
      }
    }
  }

  private suspend fun sendRawChunked(
    characteristicRole: BleCharacteristicRole,
    payloadBytes: ByteArray,
    channelSpec: BleLinkChannelSpec,
  ) {
    outboundMutex.withLock {
      val stateNow = synchronized(stateLock) { currentState }
      check(stateNow != BleSessionState.CLOSING && stateNow != BleSessionState.CLOSED) {
        "Cannot send chunked frame on closed session"
      }
      val allocator =
        outboundAllocators[characteristicRole]
          ?: error("No outbound allocator for $characteristicRole")
      val streamId = allocator.allocateNext()
      val chunks =
        BlePacketFramer.chunkPayload(
          streamId = streamId,
          payloadBytes = payloadBytes,
          attMtu = attMtu,
          channelSpec = channelSpec,
        )
      for (chunk in chunks) {
        linkTransport.sendCharacteristicChunk(characteristicRole, chunk)
        synchronized(stateLock) { lastActivityAtMs = clockMs() }
      }
    }
  }

  private suspend fun sendEncryptedControlFrame(
    characteristicRole: BleCharacteristicRole,
    frameType: BleFrameType,
    payloadBytes: ByteArray,
  ) {
    val outer = BleProtocolCodec.encodeOuterFrame(frameType, payloadBytes)
    outboundMutex.withLock {
      val cipher = requireTrafficCipherLocked()
      val allocator =
        outboundAllocators[characteristicRole]
          ?: error("No outbound allocator for $characteristicRole")
      val streamId = allocator.allocateNext()
      val encrypted = cipher.encryptPostHandshakeFrame(characteristicRole, streamId, outer)
      val chunks =
        BlePacketFramer.chunkPayload(
          streamId = streamId,
          payloadBytes = encrypted,
          attMtu = attMtu,
          channelSpec = BleLinkChannelSpec.ENCRYPTED_CONTROL,
        )
      for (chunk in chunks) {
        linkTransport.sendCharacteristicChunk(characteristicRole, chunk)
        synchronized(stateLock) { lastActivityAtMs = clockMs() }
      }
    }
  }

  private fun requireTrafficCipherLocked(): BleSessionCipher {
    val stateNow = synchronized(stateLock) { currentState }
    check(stateNow == BleSessionState.INVENTORY_SYNC || stateNow == BleSessionState.TRANSFERRING) {
      "Cannot send encrypted traffic in state $stateNow"
    }
    val cipher =
      synchronized(stateLock) { sessionCipher }
        ?: throw IllegalStateException("Session cipher unavailable")
    check(cipher.isSessionReady && !cipher.isSessionExpired()) {
      "Session cipher is expired or not ready"
    }
    return cipher
  }

  private fun isTrafficAllowed(): Boolean =
    synchronized(stateLock) {
      (currentState == BleSessionState.INVENTORY_SYNC || currentState == BleSessionState.TRANSFERRING) &&
        sessionCipher?.let { it.isSessionReady && !it.isSessionExpired() } == true
    }

  private suspend fun awaitAllRequestedArrivedOrClosed() {
    combine(allRequestedArrivedSignal, _snapshot) { _, snap ->
      outstandingRequestedFromPeer.isEmpty() ||
        snap.state == BleSessionState.CLOSING ||
        snap.state == BleSessionState.CLOSED
    }.first { it }
  }

  private suspend fun awaitActiveOutboundTransfers() {
    while (true) {
      val jobs = synchronized(activeOutboundTransferJobs) { activeOutboundTransferJobs.toList() }
      if (jobs.isEmpty()) break
      jobs.joinAll()
    }
  }

  private fun transitionToTransferringIfSyncing() {
    synchronized(stateLock) {
      if (currentState == BleSessionState.INVENTORY_SYNC) {
        currentState = BleSessionState.TRANSFERRING
        publishSnapshotLocked()
      }
    }
  }

  private fun buildTranscriptInput(): BleTranscriptInput =
    BleTranscriptInput(
      protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
      sessionContext = sessionContext,
      clientDeviceId = clientDeviceId ?: throw IllegalStateException("Missing clientDeviceId"),
      clientIdentityPublicKey = clientIdentityPub ?: throw IllegalStateException("Missing clientIdentityPub"),
      clientEphemeralPublicKey = clientEphemeralPub ?: throw IllegalStateException("Missing clientEphemeralPub"),
      clientNonce = clientNonce ?: throw IllegalStateException("Missing clientNonce"),
      clientCapabilitiesMask = clientCapsMask,
      serverDeviceId = serverDeviceId ?: throw IllegalStateException("Missing serverDeviceId"),
      serverIdentityPublicKey = serverIdentityPub ?: throw IllegalStateException("Missing serverIdentityPub"),
      serverEphemeralPublicKey = serverEphemeralPub ?: throw IllegalStateException("Missing serverEphemeralPub"),
      serverNonce = serverNonce ?: throw IllegalStateException("Missing serverNonce"),
      serverCapabilitiesMask = serverCapsMask,
    )

  private suspend fun closeWithFailure(
    category: BleSessionCloseCategory,
    message: String,
  ) {
    val reason = BleSessionCloseReason(category, message)
    val shouldCleanup: Boolean
    val jobsToCancel: List<Job>
    val ephToClose: EphemeralEcdhKeyPair?
    val cipherToClose: BleSessionCipher?

    synchronized(stateLock) {
      if (currentState == BleSessionState.CLOSING || currentState == BleSessionState.CLOSED) {
        return
      }
      shouldCleanup = true
      currentState = BleSessionState.CLOSING
      closeReason = reason
      ephToClose = localEphemeralKeyPair
      localEphemeralKeyPair = null
      cipherToClose = sessionCipher
      sessionCipher = null
      val outboundJobs = synchronized(activeOutboundTransferJobs) { activeOutboundTransferJobs.toList().also { activeOutboundTransferJobs.clear() } }
      jobsToCancel = listOfNotNull(watchdogJob, actorJob) + outboundJobs
      watchdogJob = null
      actorJob = null

      clientNonce?.fill(0)
      clientNonce = null
      serverNonce?.fill(0)
      serverNonce = null
      clientEphemeralPub?.fill(0)
      clientEphemeralPub = null
      serverEphemeralPub?.fill(0)
      serverEphemeralPub = null
      clientIdentityPub?.fill(0)
      clientIdentityPub = null
      serverIdentityPub?.fill(0)
      serverIdentityPub = null
      publishSnapshotLocked()
    }

    if (!shouldCleanup) return

    inboundChannel.close()
    for (reassembler in inboundReassemblers.values) {
      reassembler.resetAndZero()
    }
    ephToClose?.close()
    cipherToClose?.close()
    jobsToCancel.forEach { job ->
      try {
        job.cancel()
      } catch (_: Exception) {
        // Ignore cancellation exceptions.
      }
    }

    val closeExc = IllegalStateException(message)
    if (!authReadyDeferred.isCompleted) {
      authReadyDeferred.completeExceptionally(closeExc)
    }
    if (!peerInventoryDoneDeferred.isCompleted) {
      if (category == BleSessionCloseCategory.COMPLETED) {
        peerInventoryDoneDeferred.complete(Unit)
      } else {
        peerInventoryDoneDeferred.completeExceptionally(closeExc)
      }
    }
    val ackCopy = synchronized(pendingAckDeferreds) { pendingAckDeferreds.values.toList().also { pendingAckDeferreds.clear() } }
    ackCopy.forEach { deferred ->
      if (!deferred.isCompleted) {
        deferred.completeExceptionally(closeExc)
      }
    }
    pendingOutboundTransfers.clear()
    offeredEnvelopesById = emptyMap()
    requestedIdsInSession.clear()
    peerRequestedIdsInSession.clear()
    outstandingRequestedFromPeer.clear()
    peerWantRoundArrivedSignal.value = peerWantRoundArrivedSignal.value + 1
    allRequestedArrivedSignal.value = allRequestedArrivedSignal.value + 1

    try {
      linkTransport.closeLink(message)
    } catch (_: Exception) {
      // Best-effort link close.
    }

    synchronized(stateLock) {
      currentState = BleSessionState.CLOSED
      publishSnapshotLocked()
    }
    onSessionClosed?.invoke(reason)
  }

  private fun publishSnapshotLocked() {
    _snapshot.value =
      BleSessionSnapshot(
        state = currentState,
        role = role,
        attMtu = attMtu,
        verifiedPeerDeviceId = verifiedPeerDeviceId,
        closeReason = closeReason,
        transferredMessagesCount = transferredMessagesCount,
        receivedMessagesCount = receivedMessagesCount,
      )
  }

  private fun classifyThrowable(
    t: Throwable,
    defaultCategory: BleSessionCloseCategory,
  ): BleSessionCloseCategory =
    when {
      t is SecurityException -> BleSessionCloseCategory.AUTH_FAILED
      t is java.security.GeneralSecurityException -> BleSessionCloseCategory.CRYPTO_ERROR
      t.message?.contains("MAX_FRAMES_PER_SESSION", ignoreCase = true) == true ->
        BleSessionCloseCategory.SESSION_MAX_FRAMES
      t.message?.contains("duration limit", ignoreCase = true) == true ->
        BleSessionCloseCategory.SESSION_MAX_DURATION
      t.message?.contains("handshake timed out", ignoreCase = true) == true ->
        BleSessionCloseCategory.HANDSHAKE_TIMEOUT
      else -> defaultCategory
    }

  companion object {
    const val DEFAULT_WATCHDOG_INTERVAL_MS = 100L
    const val DEFAULT_PEER_WANT_GRACE_MS = 250L
    const val INBOUND_QUEUE_CAPACITY = 1_024

    private fun outboundCharacteristicsForRole(role: BleHandshakeRole): List<BleCharacteristicRole> =
      when (role) {
        BleHandshakeRole.CLIENT ->
          listOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_RX,
            BleCharacteristicRole.TRANSFER_ACK,
          )
        BleHandshakeRole.SERVER ->
          listOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_TX,
            BleCharacteristicRole.TRANSFER_ACK,
          )
      }

    private fun inboundCharacteristicsForRole(role: BleHandshakeRole): List<BleCharacteristicRole> =
      when (role) {
        BleHandshakeRole.CLIENT ->
          listOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_TX,
            BleCharacteristicRole.TRANSFER_ACK,
          )
        BleHandshakeRole.SERVER ->
          listOf(
            BleCharacteristicRole.PEER_AUTH,
            BleCharacteristicRole.INVENTORY,
            BleCharacteristicRole.DATA_RX,
            BleCharacteristicRole.TRANSFER_ACK,
          )
      }

    private fun channelSpecForInbound(characteristicRole: BleCharacteristicRole): BleLinkChannelSpec =
      when (characteristicRole) {
        BleCharacteristicRole.PEER_AUTH,
        BleCharacteristicRole.INVENTORY,
        BleCharacteristicRole.TRANSFER_ACK,
        -> BleLinkChannelSpec.ENCRYPTED_CONTROL
        BleCharacteristicRole.DATA_TX,
        BleCharacteristicRole.DATA_RX,
        -> BleLinkChannelSpec.ENCRYPTED_DATA
      }
  }
}
