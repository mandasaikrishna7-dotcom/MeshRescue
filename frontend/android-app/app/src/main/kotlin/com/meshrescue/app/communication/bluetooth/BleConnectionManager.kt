package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.discovery.MeshPeer
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
import com.meshrescue.app.communication.discovery.PreAuthTieBreakDecision
import com.meshrescue.app.communication.messaging.MessageSigner
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class BleConnectionDirection {
  OUTGOING_CLIENT,
  INCOMING_SERVER,
}

enum class BleManagedConnectionPhase {
  CONNECTING,
  AWAITING_SETUP,
  AUTHENTICATING,
  AUTHENTICATED_SYNCING,
  CLOSING,
}

enum class BleConnectionManagerLifecycleState {
  STOPPED,
  ACTIVE,
  PAUSED_BLUETOOTH_OFF,
  SHUT_DOWN,
}

enum class BleConnectionManagerStopReason {
  USER_STOP,
  BLUETOOTH_DISABLED,
  PERMISSION_REVOKED,
  RUNTIME_STOPPED,
  SHUTDOWN,
}

data class BleManagedConnectionSnapshot(
  val connectionKey: String,
  val direction: BleConnectionDirection,
  val peerAddress: String,
  val phase: BleManagedConnectionPhase,
  val attMtu: Int,
  val verifiedPeerDeviceId: String? = null,
  val connectionGeneration: Long = 0L,
  val clientConnectionId: Long? = null,
  val transferredMessagesCount: Int = 0,
  val receivedMessagesCount: Int = 0,
)

data class BleConnectionManagerState(
  val lifecycleState: BleConnectionManagerLifecycleState = BleConnectionManagerLifecycleState.STOPPED,
  val desiredMode: BleRuntimeDesiredMode = BleRuntimeDesiredMode.STOPPED,
  val isServerRunning: Boolean = false,
  val serverGeneration: Long = 0L,
  val activeOutgoingCount: Int = 0,
  val activeIncomingCount: Int = 0,
  val maxOutgoingCapacity: Int = 0,
  val pendingTieBreakPeerCount: Int = 0,
  val activeConnections: List<BleManagedConnectionSnapshot> = emptyList(),
  val authenticatedPeerDeviceIds: Set<String> = emptySet(),
  val totalCompletedSyncs: Int = 0,
  val totalAuthFailures: Int = 0,
  val totalConnectionFailures: Int = 0,
  val lastStopReason: BleConnectionManagerStopReason? = null,
)

/**
 * Forwarder allowing [BleGattServer] (constructed with a constructor listener) and
 * [BleConnectionManager] to bind cleanly without circular lazy initialization.
 */
class MutableBleGattServerListener : BleGattServerListener {
  @Volatile
  private var delegate: BleGattServerListener? = null

  fun setDelegate(listener: BleGattServerListener?) {
    delegate = listener
  }

  override fun onClientConnected(client: BleGattServerClientConnection) {
    delegate?.onClientConnected(client)
  }

  override fun onClientMtuChanged(
    client: BleGattServerClientConnection,
    attMtu: Int,
  ) {
    delegate?.onClientMtuChanged(client, attMtu)
  }

  override fun onClientSubscriptionChanged(
    client: BleGattServerClientConnection,
    characteristicRole: BleCharacteristicRole,
    mode: BleGattSubscriptionMode?,
  ) {
    delegate?.onClientSubscriptionChanged(client, characteristicRole, mode)
  }

  override fun onClientDisconnected(
    client: BleGattServerClientConnection,
    reason: BleGattDisconnectReason,
  ) {
    delegate?.onClientDisconnected(client, reason)
  }
}

/**
 * Coordinates outgoing [BleGattClient] sync connections and incoming [BleGattServer] client
 * sessions with [PeerDiscoveryManager], deterministic pre-auth/post-auth tie-breaking,
 * [BleGattSession] mutual authentication, capacity limits, cooldown/backoff accounting, and clean
 * failure isolation across peers.
 */
class BleConnectionManager(
  private val identitySigner: MessageSigner,
  private val syncAdapter: BleInventorySyncAdapter,
  private val systemStateProvider: () -> BleSystemState,
  private val peerDiscoveryManager: PeerDiscoveryManager,
  private val gattClients: List<BleGattClient>,
  private val gattServer: BleGattServer,
  private val coroutineScope: CoroutineScope,
  private val localEphemeralTagProvider: () -> Int? = { null },
  private val onLocalEqualTagCollision: () -> Unit = {},
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val secureRandom: SecureRandom = SecureRandom(),
  private val localCapabilitiesMask: Int = 0,
  private val maxConcurrentOutgoing: Int = BleProtocolConstants.MAX_CONCURRENT_OUTGOING_GATT,
  private val maxConcurrentOutgoingCritical: Int = BleProtocolConstants.MAX_CONCURRENT_OUTGOING_GATT_CRITICAL,
  private val maxConcurrentIncoming: Int = BleProtocolConstants.MAX_CONCURRENT_INCOMING_GATT,
  private val incomingSetupTimeoutMs: Long = DEFAULT_INCOMING_SETUP_TIMEOUT_MS,
  private val postSyncClientCloseGraceMs: Long = DEFAULT_POST_SYNC_CLIENT_CLOSE_GRACE_MS,
  private val sessionWatchdogIntervalMs: Long = BleGattSession.DEFAULT_WATCHDOG_INTERVAL_MS,
  private val sessionPeerWantGraceMs: Long = BleGattSession.DEFAULT_PEER_WANT_GRACE_MS,
) : AutoCloseable {

  constructor(
    identitySigner: MessageSigner,
    syncAdapter: BleInventorySyncAdapter,
    systemStateProvider: () -> BleSystemState,
    peerDiscoveryManager: PeerDiscoveryManager,
    gattClient: BleGattClient,
    gattServer: BleGattServer,
    coroutineScope: CoroutineScope,
    localEphemeralTagProvider: () -> Int? = { null },
    onLocalEqualTagCollision: () -> Unit = {},
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    secureRandom: SecureRandom = SecureRandom(),
    localCapabilitiesMask: Int = 0,
    incomingSetupTimeoutMs: Long = DEFAULT_INCOMING_SETUP_TIMEOUT_MS,
    postSyncClientCloseGraceMs: Long = DEFAULT_POST_SYNC_CLIENT_CLOSE_GRACE_MS,
    sessionWatchdogIntervalMs: Long = BleGattSession.DEFAULT_WATCHDOG_INTERVAL_MS,
    sessionPeerWantGraceMs: Long = BleGattSession.DEFAULT_PEER_WANT_GRACE_MS,
  ) : this(
    identitySigner = identitySigner,
    syncAdapter = syncAdapter,
    systemStateProvider = systemStateProvider,
    peerDiscoveryManager = peerDiscoveryManager,
    gattClients = listOf(gattClient),
    gattServer = gattServer,
    coroutineScope = coroutineScope,
    localEphemeralTagProvider = localEphemeralTagProvider,
    onLocalEqualTagCollision = onLocalEqualTagCollision,
    clockMs = clockMs,
    secureRandom = secureRandom,
    localCapabilitiesMask = localCapabilitiesMask,
    incomingSetupTimeoutMs = incomingSetupTimeoutMs,
    postSyncClientCloseGraceMs = postSyncClientCloseGraceMs,
    sessionWatchdogIntervalMs = sessionWatchdogIntervalMs,
    sessionPeerWantGraceMs = sessionPeerWantGraceMs,
  )

  init {
    require(gattClients.isNotEmpty()) { "At least one BleGattClient is required" }
    require(maxConcurrentOutgoing >= 1) { "maxConcurrentOutgoing must be >= 1" }
    require(maxConcurrentOutgoingCritical >= maxConcurrentOutgoing) {
      "maxConcurrentOutgoingCritical must be >= maxConcurrentOutgoing"
    }
    require(maxConcurrentIncoming >= 1) { "maxConcurrentIncoming must be >= 1" }
    require(incomingSetupTimeoutMs > 0L) { "incomingSetupTimeoutMs must be > 0" }
    require(postSyncClientCloseGraceMs >= 0L) { "postSyncClientCloseGraceMs must be >= 0" }
  }

  private data class IncomingConnectionId(
    val serverGeneration: Long,
    val clientConnectionId: Long,
  )

  private class ManagedConnectionEntry(
    val connectionKey: String,
    val direction: BleConnectionDirection,
    val peerAddress: String,
    val slotIndex: Int? = null,
    val attemptId: Long? = null,
    val incomingId: IncomingConnectionId? = null,
    val serverClient: BleGattServerClientConnection? = null,
    var phase: BleManagedConnectionPhase,
    var attMtu: Int = BleProtocolConstants.ATT_MIN_MTU,
    var connectionGeneration: Long = 0L,
    var verifiedPeerDeviceId: String? = null,
    var session: BleGattSession? = null,
    var sessionScopeJob: Job? = null,
    var runnerJob: Job? = null,
    var setupTimeoutJob: Job? = null,
    var snapshotSyncJob: Job? = null,
    var transferredMessagesCount: Int = 0,
    var receivedMessagesCount: Int = 0,
    var supersededByTieBreak: Boolean = false,
    var closed: Boolean = false,
  ) {
    fun toSnapshot(): BleManagedConnectionSnapshot =
      BleManagedConnectionSnapshot(
        connectionKey = connectionKey,
        direction = direction,
        peerAddress = peerAddress,
        phase = phase,
        attMtu = attMtu,
        verifiedPeerDeviceId = verifiedPeerDeviceId,
        connectionGeneration = connectionGeneration,
        clientConnectionId = incomingId?.clientConnectionId,
        transferredMessagesCount = transferredMessagesCount,
        receivedMessagesCount = receivedMessagesCount,
      )
  }

  private val stateLock = Any()
  private var isShutDown: Boolean = false
  private var isStarted: Boolean = false
  private var managerGeneration: Long = 0L
  private var nextOutgoingAttemptId: Long = 1L
  private var desiredMode: BleRuntimeDesiredMode = BleRuntimeDesiredMode.STOPPED
  private var lastStopReason: BleConnectionManagerStopReason? = null
  private var isPausedBluetoothOff: Boolean = false

  private var peerFlowJob: Job? = null
  private var serverStateJob: Job? = null
  private var reconcileJob: Job? = null
  private var serverStartJob: Job? = null

  private val outgoingBySlot = LinkedHashMap<Int, ManagedConnectionEntry>()
  private val incomingById = LinkedHashMap<IncomingConnectionId, ManagedConnectionEntry>()
  private val pendingTieBreakUntilMs = LinkedHashMap<String, Long>()
  private val reconcileSignal = MutableStateFlow(0L)

  private var totalCompletedSyncs: Int = 0
  private var totalAuthFailures: Int = 0
  private var totalConnectionFailures: Int = 0

  private val _state = MutableStateFlow(BleConnectionManagerState())
  val state: StateFlow<BleConnectionManagerState> = _state.asStateFlow()

  /**
   * Listener to wire into [BleGattServer] so incoming client connects, MTU updates, CCCD
   * subscriptions, and disconnects flow into this manager.
   */
  val serverListener: BleGattServerListener =
    object : BleGattServerListener {
      override fun onClientConnected(client: BleGattServerClientConnection) {
        handleIncomingClientConnected(client)
      }

      override fun onClientMtuChanged(
        client: BleGattServerClientConnection,
        attMtu: Int,
      ) {
        handleIncomingClientMtuChanged(client, attMtu)
      }

      override fun onClientSubscriptionChanged(
        client: BleGattServerClientConnection,
        characteristicRole: BleCharacteristicRole,
        mode: BleGattSubscriptionMode?,
      ) {
        handleIncomingClientSubscriptionChanged(client)
      }

      override fun onClientDisconnected(
        client: BleGattServerClientConnection,
        reason: BleGattDisconnectReason,
      ) {
        handleIncomingClientDisconnected(client, reason)
      }
    }

  /**
   * Starts (or updates mode on) BLE GATT connection coordination cleanly without blocking.
   */
  fun start(mode: BleRuntimeDesiredMode): Boolean {
    require(mode != BleRuntimeDesiredMode.STOPPED) {
      "Use stop() rather than start(STOPPED)"
    }
    val sys = systemStateProvider()
    val gen: Long
    var needLoopLaunch = false
    synchronized(stateLock) {
      if (isShutDown) return false
      desiredMode = mode
      lastStopReason = null
      isPausedBluetoothOff = !sys.isBluetoothEnabled
      if (!isStarted) {
        isStarted = true
        gen = ++managerGeneration
        needLoopLaunch = true
      } else {
        gen = managerGeneration
      }
      publishStateLocked()
    }
    if (needLoopLaunch) {
      launchManagerLoops(gen)
    }
    ensureServerRunningIfEligible(gen, sys)
    triggerReconcile()
    return true
  }

  /**
   * Updates mode/system readiness (e.g. from [BleRuntimeController] on Bluetooth/permission
   * transitions) without resetting healthy links unless radio/permissions are lost.
   */
  fun onRuntimeModeAndStateChanged(
    mode: BleRuntimeDesiredMode,
    systemState: BleSystemState,
  ) {
    if (mode == BleRuntimeDesiredMode.STOPPED) {
      stop(BleConnectionManagerStopReason.RUNTIME_STOPPED)
      return
    }
    val activeGen =
      synchronized(stateLock) {
        if (isShutDown) return
        desiredMode = mode
        if (!isStarted) {
          isPausedBluetoothOff = false
          publishStateLocked()
          return
        }
        isPausedBluetoothOff = !systemState.isBluetoothEnabled
        publishStateLocked()
        managerGeneration
      }
    onSystemStateChanged(systemState)
    ensureServerRunningIfEligible(activeGen, systemState)
    triggerReconcile()
  }

  /**
   * Propagates refreshed OS Bluetooth/permission state to [gattClients], [gattServer], and active
   * outgoing coordination. Reversible when Bluetooth re-enables.
   */
  fun onSystemStateChanged(systemState: BleSystemState) {
    gattClients.forEach { it.onSystemStateChanged(systemState) }
    gattServer.onSystemStateChanged(systemState)

    val activeGen: Long?
    val jobsToCancel = mutableListOf<Job>()
    synchronized(stateLock) {
      if (isShutDown) return
      if (!systemState.isBluetoothEnabled) {
        isPausedBluetoothOff = isStarted
        pendingTieBreakUntilMs.clear()
        for (entry in outgoingBySlot.values) {
          entry.closed = true
          entry.phase = BleManagedConnectionPhase.CLOSING
          entry.runnerJob?.let(jobsToCancel::add)
          entry.sessionScopeJob?.let(jobsToCancel::add)
        }
        outgoingBySlot.clear()
      } else if (isStarted) {
        isPausedBluetoothOff = false
      }
      if (!systemState.permissionStatus.canConnectGatt) {
        pendingTieBreakUntilMs.clear()
        for (entry in outgoingBySlot.values) {
          entry.closed = true
          entry.phase = BleManagedConnectionPhase.CLOSING
          entry.runnerJob?.let(jobsToCancel::add)
          entry.sessionScopeJob?.let(jobsToCancel::add)
        }
        outgoingBySlot.clear()
      }
      publishStateLocked()
      activeGen = if (isStarted) managerGeneration else null
    }
    cancelJobsSafely(jobsToCancel)

    if (activeGen != null && systemState.isBluetoothEnabled) {
      ensureServerRunningIfEligible(activeGen, systemState)
      triggerReconcile()
    }
  }

  /**
   * Explicitly wakes the scheduler to re-evaluate newly discovered or cooled-down peers.
   */
  fun requestReconcile() {
    triggerReconcile()
  }

  /**
   * Stops connection coordination reversibly, closing all active sessions, outgoing clients, and
   * the GATT server while leaving this manager reusable for future [start] calls.
   */
  fun stop(reason: BleConnectionManagerStopReason = BleConnectionManagerStopReason.USER_STOP) {
    stopOrShutdownInternal(reason = reason, permanent = false)
  }

  /**
   * Permanently shuts down this manager, its [gattClients], and [gattServer].
   */
  fun shutdown() {
    stopOrShutdownInternal(reason = BleConnectionManagerStopReason.SHUTDOWN, permanent = true)
  }

  override fun close() {
    shutdown()
  }

  private fun stopOrShutdownInternal(
    reason: BleConnectionManagerStopReason,
    permanent: Boolean,
  ) {
    val jobsToCancel = mutableListOf<Job>()
    val sessionsToClose = mutableListOf<BleGattSession>()
    synchronized(stateLock) {
      if (permanent && isShutDown) return
      if (permanent) {
        isShutDown = true
      }
      isStarted = false
      isPausedBluetoothOff = false
      desiredMode = BleRuntimeDesiredMode.STOPPED
      lastStopReason = reason
      managerGeneration++
      pendingTieBreakUntilMs.clear()

      peerFlowJob?.let(jobsToCancel::add)
      serverStateJob?.let(jobsToCancel::add)
      reconcileJob?.let(jobsToCancel::add)
      serverStartJob?.let(jobsToCancel::add)
      peerFlowJob = null
      serverStateJob = null
      reconcileJob = null
      serverStartJob = null

      for (entry in outgoingBySlot.values) {
        entry.closed = true
        entry.phase = BleManagedConnectionPhase.CLOSING
        entry.session?.let(sessionsToClose::add)
        entry.setupTimeoutJob?.let(jobsToCancel::add)
        entry.snapshotSyncJob?.let(jobsToCancel::add)
        entry.runnerJob?.let(jobsToCancel::add)
        entry.sessionScopeJob?.let(jobsToCancel::add)
      }
      outgoingBySlot.clear()

      for (entry in incomingById.values) {
        entry.closed = true
        entry.phase = BleManagedConnectionPhase.CLOSING
        entry.session?.let(sessionsToClose::add)
        entry.setupTimeoutJob?.let(jobsToCancel::add)
        entry.snapshotSyncJob?.let(jobsToCancel::add)
        entry.runnerJob?.let(jobsToCancel::add)
        entry.sessionScopeJob?.let(jobsToCancel::add)
      }
      incomingById.clear()
      publishStateLocked()
    }

    cancelJobsSafely(jobsToCancel)
    if (permanent) {
      gattClients.forEach { it.shutdown("BleConnectionManager shut down") }
      gattServer.shutdown("BleConnectionManager shut down")
    } else {
      gattClients.forEach { it.disconnect("BleConnectionManager stopped ($reason)") }
      gattServer.stop(
        reason = toServerStopReason(reason),
        message = "BleConnectionManager stopped ($reason)",
      )
    }
    closeSessionsSafely(sessionsToClose, BleSessionCloseCategory.EXTERNAL_CLOSE, "Stopped ($reason)")
  }

  private fun launchManagerLoops(expectedGeneration: Long) {
    val pJob =
      coroutineScope.launch {
        peerDiscoveryManager.peers.collect {
          if (!isGenerationActive(expectedGeneration)) return@collect
          triggerReconcile()
        }
      }

    val sJob =
      coroutineScope.launch {
        gattServer.state.collect {
          synchronized(stateLock) {
            if (isGenerationActiveLocked(expectedGeneration)) {
              publishStateLocked()
            }
          }
        }
      }

    val rJob =
      coroutineScope.launch {
        var lastObservedSignal = reconcileSignal.value
        while (isActive && isGenerationActive(expectedGeneration)) {
          val nextWakeupDelayMs = reconcileOutgoingConnections(expectedGeneration)
          if (!isActive || !isGenerationActive(expectedGeneration)) break

          if (nextWakeupDelayMs == null) {
            val updated =
              reconcileSignal.first { value ->
                value != lastObservedSignal || !isGenerationActive(expectedGeneration)
              }
            lastObservedSignal = updated
          } else {
            withTimeoutOrNull(nextWakeupDelayMs) {
              reconcileSignal.first { value ->
                value != lastObservedSignal || !isGenerationActive(expectedGeneration)
              }
            }
            lastObservedSignal = reconcileSignal.value
          }
        }
      }

    var obsolete = false
    synchronized(stateLock) {
      if (!isShutDown && isStarted && managerGeneration == expectedGeneration) {
        peerFlowJob = pJob
        serverStateJob = sJob
        reconcileJob = rJob
      } else {
        obsolete = true
      }
    }
    if (obsolete) {
      cancelJobsSafely(listOf(pJob, sJob, rJob))
    }
  }

  private fun ensureServerRunningIfEligible(
    expectedGeneration: Long,
    sys: BleSystemState,
  ) {
    val canHost =
      sys.isBluetoothEnabled &&
        sys.capabilityStatus.hasBleFeature &&
        sys.capabilityStatus.hasBluetoothAdapter &&
        sys.capabilityStatus.gattServerSupported &&
        sys.permissionStatus.canHostGattServer
    if (!canHost) return

    val currentServerLifecycle = gattServer.state.value.lifecycleState
    if (currentServerLifecycle != BleGattServerLifecycleState.STOPPED) return

    synchronized(stateLock) {
      if (!isGenerationActiveLocked(expectedGeneration)) return
      if (serverStartJob?.isActive == true) return
    }

    val launched =
      coroutineScope.launch {
        try {
          if (!isGenerationActive(expectedGeneration)) return@launch
          gattServer.start()
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (_: Exception) {
          // Server state flow reflects failure cleanly.
        } finally {
          synchronized(stateLock) {
            if (serverStartJob === coroutineContext[Job]) {
              serverStartJob = null
            }
            publishStateLocked()
          }
        }
      }

    var cancelLaunched = false
    synchronized(stateLock) {
      if (isGenerationActiveLocked(expectedGeneration) && serverStartJob == null) {
        serverStartJob = launched
      } else {
        cancelLaunched = true
      }
    }
    if (cancelLaunched) {
      launched.cancel()
    }
  }

  private fun reconcileOutgoingConnections(expectedGeneration: Long): Long? {
    val sys = systemStateProvider()
    val nowMs = clockMs()
    val eligiblePeers = peerDiscoveryManager.getEligiblePeersForConnection()
    val allPeers = peerDiscoveryManager.peers.value
    val localTag = safeLocalEphemeralTag()

    var earliestWakeupMs: Long? = null
    val pendingLaunches = mutableListOf<Triple<ManagedConnectionEntry, BleGattClient, MeshPeer>>()

    synchronized(stateLock) {
      if (!isGenerationActiveLocked(expectedGeneration)) return null
      if (!sys.isBluetoothEnabled ||
        !sys.permissionStatus.canConnectGatt ||
        !sys.capabilityStatus.centralSupported
      ) {
        return null
      }

      // Drop stale tie-break entries for peers no longer present in discovery registry.
      val knownAddresses = allPeers.mapTo(HashSet(allPeers.size)) { it.peerAddress }
      pendingTieBreakUntilMs.keys.retainAll(knownAddresses)

      val hasCriticalPeer = eligiblePeers.any { it.unauthenticatedHints.hasCritical }
      val modeCap =
        if (desiredMode == BleRuntimeDesiredMode.SOS_URGENT_BURST || hasCriticalPeer) {
          maxConcurrentOutgoingCritical
        } else {
          maxConcurrentOutgoing
        }
      val effectiveOutgoingCap = minOf(modeCap, gattClients.size)

      for (peer in eligiblePeers) {
        if (outgoingBySlot.size >= effectiveOutgoingCap) break
        if (hasActivePeerLinkLocked(peer.peerAddress, peer.verifiedPeerDeviceId)) {
          pendingTieBreakUntilMs.remove(peer.peerAddress)
          continue
        }

        val tieBreakUntil = pendingTieBreakUntilMs[peer.peerAddress]
        if (tieBreakUntil != null) {
          if (nowMs < tieBreakUntil) {
            earliestWakeupMs = minDelay(earliestWakeupMs, (tieBreakUntil - nowMs).coerceAtLeast(10L))
            continue
          }
          // Existing tie-break wait elapsed without peer connecting to us.
          pendingTieBreakUntilMs.remove(peer.peerAddress)
        } else if (localTag != null) {
          val tieResult = peerDiscoveryManager.evaluatePreAuthTieBreak(localTag, peer.ephemeralTag)
          when (tieResult.decision) {
            PreAuthTieBreakDecision.INITIATE_IMMEDIATELY -> Unit
            PreAuthTieBreakDecision.WAIT_BEFORE_INITIATE -> {
              pendingTieBreakUntilMs[peer.peerAddress] = nowMs + tieResult.delayMs
              earliestWakeupMs = minDelay(earliestWakeupMs, tieResult.delayMs.coerceAtLeast(10L))
              continue
            }
            PreAuthTieBreakDecision.EQUAL_TAG_JITTER_AND_ROTATE -> {
              pendingTieBreakUntilMs[peer.peerAddress] = nowMs + tieResult.delayMs
              earliestWakeupMs = minDelay(earliestWakeupMs, tieResult.delayMs.coerceAtLeast(10L))
              coroutineScope.launch {
                try {
                  onLocalEqualTagCollision()
                } catch (_: Exception) {
                  // Best-effort local ad tag rotation.
                }
              }
              continue
            }
          }
        }

        val freeSlotIndex = gattClients.indices.firstOrNull { !outgoingBySlot.containsKey(it) } ?: break
        val attemptId = nextOutgoingAttemptId++
        val entry =
          ManagedConnectionEntry(
            connectionKey = "OUT:$attemptId:${peer.peerAddress}",
            direction = BleConnectionDirection.OUTGOING_CLIENT,
            peerAddress = peer.peerAddress,
            slotIndex = freeSlotIndex,
            attemptId = attemptId,
            phase = BleManagedConnectionPhase.CONNECTING,
            verifiedPeerDeviceId = peer.verifiedPeerDeviceId,
          )
        outgoingBySlot[freeSlotIndex] = entry
        pendingLaunches.add(Triple(entry, gattClients[freeSlotIndex], peer))
      }

      // Schedule earliest wakeup across pending tie-breaks and cooldown expiries when idle.
      if (outgoingBySlot.size < effectiveOutgoingCap) {
        for (untilMs in pendingTieBreakUntilMs.values) {
          if (untilMs > nowMs) {
            earliestWakeupMs = minDelay(earliestWakeupMs, (untilMs - nowMs).coerceAtLeast(10L))
          }
        }
        for (peer in allPeers) {
          if (peer.isInCooldown(nowMs)) {
            earliestWakeupMs = minDelay(
              earliestWakeupMs,
              (peer.effectiveCooldownUntilMs - nowMs).coerceAtLeast(10L),
            )
          }
        }
      }
      publishStateLocked()
    }

    for ((entry, client, peer) in pendingLaunches) {
      launchOutgoingEntry(expectedGeneration, entry, client, peer)
    }
    return earliestWakeupMs
  }

  private fun launchOutgoingEntry(
    expectedGeneration: Long,
    entry: ManagedConnectionEntry,
    gattClient: BleGattClient,
    peer: MeshPeer,
  ) {
    val runner =
      coroutineScope.launch {
        val parentJob = coroutineContext[Job]
        val sessionScopeJob = SupervisorJob(parentJob)
        val sessionScope = CoroutineScope(coroutineContext + sessionScopeJob)
        synchronized(stateLock) {
          entry.sessionScopeJob = sessionScopeJob
        }

        try {
          if (!isGenerationActive(expectedGeneration) || synchronized(stateLock) { entry.closed }) {
            return@launch
          }
          val connectResult = gattClient.connect(peer)
          when (connectResult) {
            is BleGattConnectResult.Connected -> {
              val session = createGattSession(connectResult.transport, sessionScope)
              val canAttach =
                synchronized(stateLock) {
                  if (!isGenerationActiveLocked(expectedGeneration) || entry.closed) {
                    false
                  } else {
                    entry.phase = BleManagedConnectionPhase.AUTHENTICATING
                    entry.attMtu = connectResult.negotiatedMtu
                    entry.connectionGeneration = connectResult.connectionGeneration
                    entry.session = session
                    publishStateLocked()
                    true
                  }
                }
              val attached =
                canAttach &&
                  gattClient.attachSession(connectResult.connectionGeneration, session, sessionScope)
              if (!attached) {
                session.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Connection superseded or stopped")
                gattClient.disconnect("Connection superseded or stopped")
                return@launch
              }

              observeSessionSnapshots(entry, session, sessionScope)
              if (!session.start()) {
                session.close(BleSessionCloseCategory.LINK_ERROR, "Failed to start BleGattSession")
                gattClient.disconnect("Failed to start BleGattSession")
                return@launch
              }

              runAuthenticatedSyncLifecycle(
                expectedGeneration = expectedGeneration,
                entry = entry,
                session = session,
                disconnectHandle = { reason -> gattClient.disconnect(reason) },
              )
            }

            is BleGattConnectResult.Failed -> {
              if (connectResult.reason.isPeerFailurePenalty()) {
                synchronized(stateLock) {
                  totalConnectionFailures++
                  publishStateLocked()
                }
              }
            }

            is BleGattConnectResult.RejectedDuplicate,
            is BleGattConnectResult.Busy,
            is BleGattConnectResult.Ineligible,
            -> Unit
          }
        } catch (cancel: CancellationException) {
          val activeSession = synchronized(stateLock) { entry.session }
          withContext(kotlinx.coroutines.NonCancellable) {
            activeSession?.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Outgoing connection cancelled")
            gattClient.disconnect("Outgoing connection cancelled")
          }
          throw cancel
        } finally {
          cleanupEntryResources(entry, closeSessionReason = null)
          triggerReconcile()
        }
      }

    var cancelRunner = false
    synchronized(stateLock) {
      if (!entry.closed && isGenerationActiveLocked(expectedGeneration)) {
        entry.runnerJob = runner
      } else {
        cancelRunner = true
      }
    }
    if (cancelRunner) {
      runner.cancel()
    }
  }

  private fun handleIncomingClientConnected(client: BleGattServerClientConnection) {
    val id = IncomingConnectionId(client.serverGeneration, client.clientConnectionId)
    val shouldRejectImmediately: Boolean
    val entry: ManagedConnectionEntry?

    synchronized(stateLock) {
      val serverSnapshot = gattServer.state.value
      val managerHealthy =
        isStarted &&
          !isShutDown &&
          serverSnapshot.isRunning &&
          client.serverGeneration == serverSnapshot.serverGeneration
      val atIncomingCapacity = incomingById.size >= maxConcurrentIncoming
      if (!managerHealthy || atIncomingCapacity) {
        shouldRejectImmediately = true
        entry = null
      } else {
        shouldRejectImmediately = false
        pendingTieBreakUntilMs.remove(client.deviceAddress)
        val created =
          ManagedConnectionEntry(
            connectionKey = "IN:${client.serverGeneration}:${client.clientConnectionId}:${client.deviceAddress}",
            direction = BleConnectionDirection.INCOMING_SERVER,
            peerAddress = client.deviceAddress,
            incomingId = id,
            serverClient = client,
            phase = BleManagedConnectionPhase.AWAITING_SETUP,
            attMtu = client.attMtu,
            connectionGeneration = client.serverGeneration,
          )
        incomingById[id] = created
        publishStateLocked()
        entry = created
      }
    }

    if (shouldRejectImmediately || entry == null) {
      client.disconnectClient("Incoming connection rejected by BleConnectionManager")
      return
    }

    val expectedGen = synchronized(stateLock) { managerGeneration }
    val setupTimeout =
      coroutineScope.launch {
        delay(incomingSetupTimeoutMs)
        val timedOut =
          synchronized(stateLock) {
            !entry.closed &&
              entry.phase == BleManagedConnectionPhase.AWAITING_SETUP &&
              entry.session == null &&
              isGenerationActiveLocked(expectedGen)
          }
        if (timedOut) {
          client.disconnectClient("Incoming GATT client did not complete setup within ${incomingSetupTimeoutMs}ms")
        }
      }
    synchronized(stateLock) {
      if (entry.closed || !isGenerationActiveLocked(expectedGen)) {
        setupTimeout.cancel()
      } else {
        entry.setupTimeoutJob = setupTimeout
      }
    }
    triggerReconcile()
  }

  private fun handleIncomingClientMtuChanged(
    client: BleGattServerClientConnection,
    attMtu: Int,
  ) {
    val id = IncomingConnectionId(client.serverGeneration, client.clientConnectionId)
    synchronized(stateLock) {
      val entry = incomingById[id] ?: return
      if (entry.closed || !isStarted || isShutDown) return
      entry.attMtu = attMtu
      publishStateLocked()
    }
  }

  private fun handleIncomingClientSubscriptionChanged(client: BleGattServerClientConnection) {
    val id = IncomingConnectionId(client.serverGeneration, client.clientConnectionId)
    val allRequiredSubscribed = REQUIRED_SERVER_SUBSCRIPTIONS.all { client.isSubscribed(it) }

    val entryToStart: ManagedConnectionEntry?
    val activeGen: Long
    var sessionLostSubscription: BleGattSession? = null

    synchronized(stateLock) {
      val entry = incomingById[id] ?: return
      if (entry.closed || !isStarted || isShutDown) return
      activeGen = managerGeneration
      val existingSession = entry.session
      if (existingSession != null) {
        if (!allRequiredSubscribed) {
          sessionLostSubscription = existingSession
          entry.phase = BleManagedConnectionPhase.CLOSING
        }
        entryToStart = null
      } else if (allRequiredSubscribed && entry.phase == BleManagedConnectionPhase.AWAITING_SETUP) {
        entry.setupTimeoutJob?.cancel()
        entry.setupTimeoutJob = null
        entry.attMtu = client.attMtu
        entry.phase = BleManagedConnectionPhase.AUTHENTICATING
        publishStateLocked()
        entryToStart = entry
      } else {
        entryToStart = null
      }
    }

    val lostSession = sessionLostSubscription
    if (lostSession != null) {
      coroutineScope.launch {
        lostSession.close(
          BleSessionCloseCategory.PROTOCOL_VIOLATION,
          "Client unsubscribed required GATT characteristic mid-session",
        )
        client.disconnectClient("Required CCCD subscription disabled mid-session")
      }
      return
    }

    if (entryToStart != null) {
      launchIncomingSession(activeGen, entryToStart, client)
    }
  }

  private fun launchIncomingSession(
    expectedGeneration: Long,
    entry: ManagedConnectionEntry,
    client: BleGattServerClientConnection,
  ) {
    val runner =
      coroutineScope.launch {
        val parentJob = coroutineContext[Job]
        val sessionScopeJob = SupervisorJob(parentJob)
        val sessionScope = CoroutineScope(coroutineContext + sessionScopeJob)
        val session = createGattSession(client.transport, sessionScope)

        val canAttach =
          synchronized(stateLock) {
            entry.sessionScopeJob = sessionScopeJob
            if (entry.closed || !isGenerationActiveLocked(expectedGeneration)) {
              false
            } else {
              entry.session = session
              publishStateLocked()
              true
            }
          }
        val attached = canAttach && client.attachSession(session, sessionScope)
        if (!attached) {
          session.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Incoming connection unavailable for session")
          client.disconnectClient("Incoming session attach failed")
          cleanupEntryResources(entry, closeSessionReason = null)
          return@launch
        }

        try {
          observeSessionSnapshots(entry, session, sessionScope)
          if (!session.start()) {
            session.close(BleSessionCloseCategory.LINK_ERROR, "Failed starting incoming BleGattSession")
            client.disconnectClient("Failed starting incoming BleGattSession")
            return@launch
          }
          runAuthenticatedSyncLifecycle(
            expectedGeneration = expectedGeneration,
            entry = entry,
            session = session,
            disconnectHandle = { reason -> client.disconnectClient(reason) },
          )
        } catch (cancel: CancellationException) {
          withContext(kotlinx.coroutines.NonCancellable) {
            session.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Incoming connection cancelled")
            client.disconnectClient("Incoming connection cancelled")
          }
          throw cancel
        } finally {
          cleanupEntryResources(entry, closeSessionReason = null)
          triggerReconcile()
        }
      }

    var cancelRunner = false
    synchronized(stateLock) {
      if (!entry.closed && isGenerationActiveLocked(expectedGeneration)) {
        entry.runnerJob = runner
      } else {
        cancelRunner = true
      }
    }
    if (cancelRunner) {
      runner.cancel()
    }
  }

  private fun handleIncomingClientDisconnected(
    client: BleGattServerClientConnection,
    reason: BleGattDisconnectReason,
  ) {
    val id = IncomingConnectionId(client.serverGeneration, client.clientConnectionId)
    val entry: ManagedConnectionEntry?
    val setupTimeoutToCancel: Job?
    synchronized(stateLock) {
      entry = incomingById.remove(id)
      if (entry == null || entry.closed) return
      entry.closed = true
      entry.phase = BleManagedConnectionPhase.CLOSING
      setupTimeoutToCancel = entry.setupTimeoutJob
      entry.setupTimeoutJob = null
      if (reason == BleGattDisconnectReason.PROTOCOL_VIOLATION) {
        totalAuthFailures++
      }
      publishStateLocked()
    }
    setupTimeoutToCancel?.cancel()
    if (reason == BleGattDisconnectReason.PROTOCOL_VIOLATION) {
      peerDiscoveryManager.recordAuthFailure(client.deviceAddress)
    }
    triggerReconcile()
  }

  private suspend fun runAuthenticatedSyncLifecycle(
    expectedGeneration: Long,
    entry: ManagedConnectionEntry,
    session: BleGattSession,
    disconnectHandle: (String) -> Unit,
  ) {
    val verifiedPeerId: String =
      try {
        session.awaitAuthenticated(timeoutCleanupHandledInternally = true)
      } catch (t: Throwable) {
        if (t is CancellationException) throw t
        val category = session.snapshot.value.closeReason?.category
        val isAuthPenalty =
          category == BleSessionCloseCategory.AUTH_FAILED ||
            category == BleSessionCloseCategory.HANDSHAKE_TIMEOUT ||
            category == BleSessionCloseCategory.PROTOCOL_VIOLATION ||
            category == BleSessionCloseCategory.CRYPTO_ERROR
        if (isAuthPenalty) {
          peerDiscoveryManager.recordAuthFailure(entry.peerAddress)
          synchronized(stateLock) {
            totalAuthFailures++
            publishStateLocked()
          }
        }
        disconnectHandle("Authentication failed ($category)")
        return
      }

    peerDiscoveryManager.bindVerifiedIdentity(entry.peerAddress, verifiedPeerId)

    val supersedeDecision = resolvePostAuthCollision(expectedGeneration, entry, verifiedPeerId)
    if (supersedeDecision.closeCurrentEntry) {
      synchronized(stateLock) {
        entry.supersededByTieBreak = true
        entry.phase = BleManagedConnectionPhase.CLOSING
        publishStateLocked()
      }
      session.close(BleSessionCloseCategory.EXTERNAL_CLOSE, "Superseded by deterministic peer tie-break")
      disconnectHandle("Superseded by deterministic peer tie-break")
      return
    }
    for (superseded in supersedeDecision.entriesToClose) {
      closeSupersededEntry(superseded)
    }

    val syncResult =
      try {
        session.synchronizeInventoryAndTransfer(peerWantGraceMs = sessionPeerWantGraceMs)
      } catch (t: Throwable) {
        if (t is CancellationException) throw t
        null
      }

    val closeReason = session.snapshot.value.closeReason
    val syncSucceeded =
      syncResult != null &&
        (closeReason == null || closeReason.category == BleSessionCloseCategory.COMPLETED)

    if (syncSucceeded) {
      peerDiscoveryManager.recordSyncSuccess(entry.peerAddress, verifiedPeerId)
      synchronized(stateLock) {
        totalCompletedSyncs++
        publishStateLocked()
      }
      if (entry.direction == BleConnectionDirection.OUTGOING_CLIENT && postSyncClientCloseGraceMs > 0L) {
        withTimeoutOrNull(postSyncClientCloseGraceMs) {
          session.snapshot.first { snap ->
            snap.state == BleSessionState.CLOSING || snap.state == BleSessionState.CLOSED
          }
        }
      }
      val alreadyClosedByPeer =
        session.snapshot.value.let {
          it.state == BleSessionState.CLOSING || it.state == BleSessionState.CLOSED
        }
      if (!alreadyClosedByPeer) {
        session.close(BleSessionCloseCategory.COMPLETED, "BLE sync completed")
      }
      disconnectHandle("BLE sync completed")
    } else {
      val category = closeReason?.category
      val isProtocolPenalty =
        category == BleSessionCloseCategory.AUTH_FAILED ||
          category == BleSessionCloseCategory.PROTOCOL_VIOLATION ||
          category == BleSessionCloseCategory.CRYPTO_ERROR ||
          category == BleSessionCloseCategory.HANDSHAKE_TIMEOUT
      if (isProtocolPenalty) {
        peerDiscoveryManager.recordAuthFailure(entry.peerAddress)
        synchronized(stateLock) {
          totalAuthFailures++
          publishStateLocked()
        }
      }
      disconnectHandle("BLE sync ended ($category)")
    }
  }

  private data class PostAuthCollisionResolution(
    val closeCurrentEntry: Boolean,
    val entriesToClose: List<ManagedConnectionEntry>,
  )

  private fun resolvePostAuthCollision(
    expectedGeneration: Long,
    current: ManagedConnectionEntry,
    verifiedPeerId: String,
  ): PostAuthCollisionResolution {
    val toClose = mutableListOf<ManagedConnectionEntry>()
    var closeCurrent = false

    synchronized(stateLock) {
      if (!isGenerationActiveLocked(expectedGeneration) || current.closed) {
        return PostAuthCollisionResolution(closeCurrentEntry = true, entriesToClose = emptyList())
      }
      current.verifiedPeerDeviceId = verifiedPeerId
      current.phase = BleManagedConnectionPhase.AUTHENTICATED_SYNCING

      val allActive = outgoingBySlot.values + incomingById.values
      for (other in allActive) {
        if (other === current || other.closed) continue
        if (other.verifiedPeerDeviceId != verifiedPeerId) continue

        if (other.direction != current.direction) {
          val keepClient =
            peerDiscoveryManager.shouldKeepClientLinkPostAuth(
              localDeviceId = identitySigner.deviceId,
              verifiedPeerDeviceId = verifiedPeerId,
            )
          val currentWins =
            when (current.direction) {
              BleConnectionDirection.OUTGOING_CLIENT -> keepClient
              BleConnectionDirection.INCOMING_SERVER -> !keepClient
            }
          if (currentWins) {
            other.supersededByTieBreak = true
            other.phase = BleManagedConnectionPhase.CLOSING
            toClose.add(other)
          } else {
            closeCurrent = true
          }
        } else {
          // Duplicate link in the same direction for the same verified peer: keep the newer link.
          other.supersededByTieBreak = true
          other.phase = BleManagedConnectionPhase.CLOSING
          toClose.add(other)
        }
      }
      publishStateLocked()
    }
    return PostAuthCollisionResolution(closeCurrentEntry = closeCurrent, entriesToClose = toClose)
  }

  private fun closeSupersededEntry(entry: ManagedConnectionEntry) {
    val sessionToClose = synchronized(stateLock) { entry.session }
    val slot = entry.slotIndex
    val serverClient = entry.serverClient
    coroutineScope.launch {
      sessionToClose?.close(
        BleSessionCloseCategory.EXTERNAL_CLOSE,
        "Superseded by deterministic peer tie-break",
      )
      if (entry.direction == BleConnectionDirection.OUTGOING_CLIENT && slot != null) {
        gattClients.getOrNull(slot)?.disconnect("Superseded by deterministic peer tie-break")
      } else {
        serverClient?.disconnectClient("Superseded by deterministic peer tie-break")
      }
    }
  }

  private fun observeSessionSnapshots(
    entry: ManagedConnectionEntry,
    session: BleGattSession,
    sessionScope: CoroutineScope,
  ) {
    val snapJob =
      sessionScope.launch {
        session.snapshot.collect { snap ->
          synchronized(stateLock) {
            if (entry.closed) return@collect
            entry.transferredMessagesCount = snap.transferredMessagesCount
            entry.receivedMessagesCount = snap.receivedMessagesCount
            if (snap.verifiedPeerDeviceId != null && entry.verifiedPeerDeviceId == null) {
              entry.verifiedPeerDeviceId = snap.verifiedPeerDeviceId
            }
            publishStateLocked()
          }
        }
      }
    synchronized(stateLock) {
      if (entry.closed) {
        snapJob.cancel()
      } else {
        entry.snapshotSyncJob = snapJob
      }
    }
  }

  private fun cleanupEntryResources(
    entry: ManagedConnectionEntry,
    closeSessionReason: String?,
  ) {
    val jobsToCancel = mutableListOf<Job>()
    val sessionToClose: BleGattSession?
    synchronized(stateLock) {
      entry.closed = true
      entry.phase = BleManagedConnectionPhase.CLOSING
      entry.slotIndex?.let { slot ->
        if (outgoingBySlot[slot] === entry) {
          outgoingBySlot.remove(slot)
        }
      }
      entry.incomingId?.let { id ->
        if (incomingById[id] === entry) {
          incomingById.remove(id)
        }
      }
      entry.setupTimeoutJob?.let(jobsToCancel::add)
      entry.snapshotSyncJob?.let(jobsToCancel::add)
      entry.sessionScopeJob?.let(jobsToCancel::add)
      entry.setupTimeoutJob = null
      entry.snapshotSyncJob = null
      entry.sessionScopeJob = null
      sessionToClose = if (closeSessionReason != null) entry.session else null
      publishStateLocked()
    }
    cancelJobsSafely(jobsToCancel)
    if (sessionToClose != null && closeSessionReason != null) {
      closeSessionsSafely(
        listOf(sessionToClose),
        BleSessionCloseCategory.EXTERNAL_CLOSE,
        closeSessionReason,
      )
    }
  }

  private fun createGattSession(
    transport: BleGattLinkTransport,
    sessionScope: CoroutineScope,
  ): BleGattSession =
    BleGattSession(
      linkTransport = transport,
      identitySigner = identitySigner,
      syncAdapter = syncAdapter,
      coroutineScope = sessionScope,
      localCapabilitiesMask = localCapabilitiesMask,
      clockMs = clockMs,
      secureRandom = secureRandom,
      watchdogIntervalMs = sessionWatchdogIntervalMs,
    )

  private fun hasActivePeerLinkLocked(
    peerAddress: String,
    verifiedPeerDeviceId: String?,
  ): Boolean {
    for (entry in outgoingBySlot.values) {
      if (entry.closed) continue
      if (entry.peerAddress == peerAddress) return true
      if (verifiedPeerDeviceId != null && entry.verifiedPeerDeviceId == verifiedPeerDeviceId) return true
    }
    for (entry in incomingById.values) {
      if (entry.closed) continue
      if (entry.peerAddress == peerAddress) return true
      if (verifiedPeerDeviceId != null && entry.verifiedPeerDeviceId == verifiedPeerDeviceId) return true
    }
    return false
  }

  private fun triggerReconcile() {
    reconcileSignal.value = reconcileSignal.value + 1L
  }

  private fun safeLocalEphemeralTag(): Int? =
    try {
      localEphemeralTagProvider()
    } catch (_: Exception) {
      null
    }

  private fun isGenerationActive(generation: Long): Boolean =
    synchronized(stateLock) { isGenerationActiveLocked(generation) }

  private fun isGenerationActiveLocked(generation: Long): Boolean =
    !isShutDown && isStarted && managerGeneration == generation

  private fun closeSessionsSafely(
    sessions: List<BleGattSession>,
    category: BleSessionCloseCategory,
    reason: String,
  ) {
    if (sessions.isEmpty()) return
    coroutineScope.launch {
      for (session in sessions) {
        try {
          session.close(category, reason)
        } catch (_: Exception) {
          // Best-effort session cleanup.
        }
      }
    }
  }

  private fun cancelJobsSafely(jobs: List<Job>) {
    for (job in jobs) {
      try {
        job.cancel()
      } catch (_: Exception) {
        // Ignore cancellation errors.
      }
    }
  }

  private fun publishStateLocked() {
    val activeOut = outgoingBySlot.values.filter { !it.closed }.map { it.toSnapshot() }
    val activeIn = incomingById.values.filter { !it.closed }.map { it.toSnapshot() }
    val combined = (activeOut + activeIn).sortedBy { it.connectionKey }
    val verifiedIds =
      combined.mapNotNullTo(LinkedHashSet()) { it.verifiedPeerDeviceId }
    val serverSnapshot = gattServer.state.value
    val lifecycle =
      when {
        isShutDown -> BleConnectionManagerLifecycleState.SHUT_DOWN
        !isStarted -> BleConnectionManagerLifecycleState.STOPPED
        isPausedBluetoothOff -> BleConnectionManagerLifecycleState.PAUSED_BLUETOOTH_OFF
        else -> BleConnectionManagerLifecycleState.ACTIVE
      }
    val effectiveMaxOut =
      if (!isStarted || isShutDown) {
        0
      } else {
        val desiredCap =
          if (desiredMode == BleRuntimeDesiredMode.SOS_URGENT_BURST) {
            maxConcurrentOutgoingCritical
          } else {
            maxConcurrentOutgoing
          }
        minOf(desiredCap, gattClients.size)
      }
    _state.value =
      BleConnectionManagerState(
        lifecycleState = lifecycle,
        desiredMode = desiredMode,
        isServerRunning = serverSnapshot.isRunning,
        serverGeneration = serverSnapshot.serverGeneration,
        activeOutgoingCount = activeOut.size,
        activeIncomingCount = activeIn.size,
        maxOutgoingCapacity = effectiveMaxOut,
        pendingTieBreakPeerCount = pendingTieBreakUntilMs.size,
        activeConnections = combined,
        authenticatedPeerDeviceIds = verifiedIds,
        totalCompletedSyncs = totalCompletedSyncs,
        totalAuthFailures = totalAuthFailures,
        totalConnectionFailures = totalConnectionFailures,
        lastStopReason = lastStopReason,
      )
  }

  private fun BleGattDisconnectReason.isPeerFailurePenalty(): Boolean =
    this != BleGattDisconnectReason.BLUETOOTH_DISABLED &&
      this != BleGattDisconnectReason.PERMISSION_REVOKED &&
      this != BleGattDisconnectReason.SHUTDOWN &&
      this != BleGattDisconnectReason.CLIENT_DISCONNECTED &&
      this != BleGattDisconnectReason.COMPLETED

  private fun toServerStopReason(reason: BleConnectionManagerStopReason): BleGattServerStopReason =
    when (reason) {
      BleConnectionManagerStopReason.USER_STOP,
      BleConnectionManagerStopReason.RUNTIME_STOPPED,
      -> BleGattServerStopReason.USER_STOPPED
      BleConnectionManagerStopReason.BLUETOOTH_DISABLED -> BleGattServerStopReason.BLUETOOTH_DISABLED
      BleConnectionManagerStopReason.PERMISSION_REVOKED -> BleGattServerStopReason.PERMISSION_REVOKED
      BleConnectionManagerStopReason.SHUTDOWN -> BleGattServerStopReason.SHUTDOWN
    }

  private fun minDelay(
    current: Long?,
    candidate: Long,
  ): Long = if (current == null) candidate else minOf(current, candidate)

  companion object {
    const val DEFAULT_INCOMING_SETUP_TIMEOUT_MS = 15_000L
    const val DEFAULT_POST_SYNC_CLIENT_CLOSE_GRACE_MS = 200L

    private val REQUIRED_SERVER_SUBSCRIPTIONS =
      listOf(
        BleCharacteristicRole.PEER_AUTH,
        BleCharacteristicRole.INVENTORY,
        BleCharacteristicRole.DATA_TX,
        BleCharacteristicRole.TRANSFER_ACK,
      )
  }
}
