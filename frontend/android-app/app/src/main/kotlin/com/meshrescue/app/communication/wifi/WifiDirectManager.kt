package com.meshrescue.app.communication.wifi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessageSigner
import java.io.Closeable
import java.net.InetAddress
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class WifiDirectLifecycleState {
  STOPPED,
  PAUSED_UNAVAILABLE,
  READY,
  DISCOVERING,
  CONNECTING,
  GROUP_FORMED,
  TRANSFERRING,
  SHUT_DOWN,
}

enum class WifiDirectGroupRole {
  NONE,
  GROUP_OWNER,
  GROUP_CLIENT,
}

enum class WifiDirectStopReason {
  USER_STOP,
  WIFI_DISABLED,
  PERMISSION_REVOKED,
  CAPABILITY_UNAVAILABLE,
  DEFERRED_FOR_BACKHAUL,
  CONNECT_TIMEOUT,
  GROUP_FORMATION_TIMEOUT,
  TRANSFER_ERROR,
  SHUTDOWN,
}

data class WifiDirectPeer(
  val deviceAddress: String,
  val deviceName: String = "",
  val isGroupOwner: Boolean = false,
  val primaryDeviceType: String? = null,
  val p2pDeviceStatus: Int = WifiP2pDevice.AVAILABLE,
  val lastSeenAtMs: Long = 0L,
  val retryCount: Int = 0,
  val cooldownUntilMs: Long = 0L,
  val verifiedPeerDeviceId: String? = null,
  val lastSyncCompletedAtMs: Long? = null,
) {
  fun isInCooldown(nowMs: Long): Boolean = nowMs < cooldownUntilMs
}

data class WifiDirectGroupInfo(
  val groupFormed: Boolean,
  val isGroupOwner: Boolean,
  val groupOwnerAddress: InetAddress?,
)

data class WifiDirectManagerState(
  val lifecycleState: WifiDirectLifecycleState = WifiDirectLifecycleState.STOPPED,
  val channelGeneration: Long = 0L,
  val activePeerAddress: String? = null,
  val groupRole: WifiDirectGroupRole = WifiDirectGroupRole.NONE,
  val discoveredPeers: List<WifiDirectPeer> = emptyList(),
  val activeSocketCount: Int = 0,
  val localServerPort: Int? = null,
  val verifiedConnectedPeerIds: Set<String> = emptySet(),
  val systemState: WifiDirectSystemState? = null,
  val totalCompletedTransfers: Int = 0,
  val totalSentMessages: Int = 0,
  val totalReceivedMessages: Int = 0,
  val totalFailedAttempts: Int = 0,
  val lastStopReason: WifiDirectStopReason? = null,
  val lastErrorMessage: String? = null,
)

sealed interface WifiDirectConnectResult {
  data class Completed(
    val peerAddress: String,
    val verifiedPeerDeviceIds: Set<String>,
    val sentMessagesCount: Int,
    val receivedMessagesCount: Int,
  ) : WifiDirectConnectResult

  data class RejectedDuplicate(val peerAddress: String) : WifiDirectConnectResult

  data class Busy(val activePeerAddress: String) : WifiDirectConnectResult

  data class Ineligible(val reason: String) : WifiDirectConnectResult

  data class Failed(
    val reason: WifiDirectStopReason,
    val message: String,
  ) : WifiDirectConnectResult
}

interface WifiDirectBackendCallbacks {
  fun onP2pStateChanged(generation: Long, enabled: Boolean)
  fun onPeersChanged(generation: Long)
  fun onPeersAvailable(generation: Long, peers: List<WifiDirectPeer>)
  fun onConnectionChanged(generation: Long, groupInfo: WifiDirectGroupInfo?)
  fun onDiscoverPeersResult(generation: Long, success: Boolean, failureReason: Int?)
  fun onConnectInitiated(generation: Long, peerAddress: String, success: Boolean, failureReason: Int?)
  fun onChannelDisconnected(generation: Long)
}

interface WifiDirectHandle : Closeable {
  fun discoverPeers(generation: Long): Boolean
  fun stopPeerDiscovery(generation: Long)
  fun requestPeers(generation: Long)
  fun connect(generation: Long, peerAddress: String, groupOwnerIntent: Int): Boolean
  fun cancelConnect(generation: Long)
  fun requestConnectionInfo(generation: Long)
  fun removeGroup(generation: Long)
}

interface WifiDirectBackend {
  fun openChannel(generation: Long, callbacks: WifiDirectBackendCallbacks): WifiDirectHandle?
}

/**
 * Production Android `WifiP2pManager` backend compatible across API 24–36.
 */
class AndroidWifiDirectBackend(
  context: Context,
  private val permissionChecker: WifiDirectPermissionChecker,
) : WifiDirectBackend {
  private val appContext = context.applicationContext

  @SuppressLint("MissingPermission")
  override fun openChannel(
    generation: Long,
    callbacks: WifiDirectBackendCallbacks,
  ): WifiDirectHandle? {
    val boundGeneration = generation
    val manager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return null
    val channelHolder = arrayOfNulls<WifiP2pManager.Channel>(1)
    val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    val channel =
      try {
        manager.initialize(appContext, Looper.getMainLooper()) {
          if (!closed.get()) {
            callbacks.onChannelDisconnected(boundGeneration)
          }
        }
      } catch (_: SecurityException) {
        null
      } ?: return null

    channelHolder[0] = channel

    val filter =
      IntentFilter().apply {
        addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
      }

    val receiver =
      object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(ctx: Context?, intent: Intent?) {
          if (closed.get()) return
          when (intent?.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
              val state = intent.getIntExtra(
                WifiP2pManager.EXTRA_WIFI_STATE,
                WifiP2pManager.WIFI_P2P_STATE_DISABLED,
              )
              callbacks.onP2pStateChanged(boundGeneration, state == WifiP2pManager.WIFI_P2P_STATE_ENABLED)
            }

            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
              callbacks.onPeersChanged(boundGeneration)
              val peerList: WifiP2pDeviceList? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                  intent.getParcelableExtra(WifiP2pManager.EXTRA_P2P_DEVICE_LIST, WifiP2pDeviceList::class.java)
                } else {
                  intent.getParcelableExtra(WifiP2pManager.EXTRA_P2P_DEVICE_LIST)
                }
              if (peerList != null) {
                callbacks.onPeersAvailable(boundGeneration, mapPeers(peerList))
              } else {
                val activeCh = channelHolder[0]
                if (activeCh != null && permissionChecker.evaluate().canDiscoverPeers) {
                  try {
                    manager.requestPeers(activeCh) { peers ->
                      if (!closed.get() && peers != null) {
                        callbacks.onPeersAvailable(boundGeneration, mapPeers(peers))
                      }
                    }
                  } catch (_: SecurityException) {
                    // Permission revoked concurrently.
                  }
                }
              }
            }

            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
              val info: WifiP2pInfo? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                  intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                } else {
                  intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                }
              if (info != null && (!info.groupFormed || info.isGroupOwner || info.groupOwnerAddress != null)) {
                callbacks.onConnectionChanged(
                  boundGeneration,
                  WifiDirectGroupInfo(
                    groupFormed = info.groupFormed,
                    isGroupOwner = info.isGroupOwner,
                    groupOwnerAddress = info.groupOwnerAddress,
                  ),
                )
              } else {
                val activeCh = channelHolder[0]
                if (activeCh != null) {
                  try {
                    manager.requestConnectionInfo(activeCh) { requestedInfo ->
                      if (!closed.get()) {
                        callbacks.onConnectionChanged(
                          boundGeneration,
                          requestedInfo?.let {
                            WifiDirectGroupInfo(
                              groupFormed = it.groupFormed,
                              isGroupOwner = it.isGroupOwner,
                              groupOwnerAddress = it.groupOwnerAddress,
                            )
                          },
                        )
                      }
                    }
                  } catch (_: SecurityException) {
                    // Permission revoked concurrently.
                  }
                }
              }
            }
          }
        }
      }

    ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

    return object : WifiDirectHandle {
      override fun discoverPeers(generation: Long): Boolean {
        if (closed.get() || !permissionChecker.evaluate().canDiscoverPeers) return false
        val ch = channelHolder[0] ?: return false
        return try {
          manager.discoverPeers(
            ch,
            object : WifiP2pManager.ActionListener {
              override fun onSuccess() {
                if (!closed.get()) callbacks.onDiscoverPeersResult(generation, true, null)
              }

              override fun onFailure(reason: Int) {
                if (!closed.get()) callbacks.onDiscoverPeersResult(generation, false, reason)
              }
            },
          )
          true
        } catch (_: SecurityException) {
          false
        }
      }

      override fun stopPeerDiscovery(generation: Long) {
        if (closed.get()) return
        val ch = channelHolder[0] ?: return
        try {
          manager.stopPeerDiscovery(ch, null)
        } catch (_: SecurityException) {
          // Safe cleanup when permission was revoked.
        }
      }

      override fun requestPeers(generation: Long) {
        if (closed.get() || !permissionChecker.evaluate().canDiscoverPeers) return
        val ch = channelHolder[0] ?: return
        try {
          manager.requestPeers(ch) { peers ->
            if (!closed.get() && peers != null) {
              callbacks.onPeersAvailable(generation, mapPeers(peers))
            }
          }
        } catch (_: SecurityException) {
          // Permission revoked.
        }
      }

      override fun connect(
        generation: Long,
        peerAddress: String,
        groupOwnerIntent: Int,
      ): Boolean {
        if (closed.get() || !permissionChecker.evaluate().canConnectAndHostGroup) return false
        val ch = channelHolder[0] ?: return false
        val config =
          WifiP2pConfig().apply {
            deviceAddress = peerAddress
            wps.setup = WpsInfo.PBC
            this.groupOwnerIntent = groupOwnerIntent.coerceIn(0, 15)
          }
        return try {
          manager.connect(
            ch,
            config,
            object : WifiP2pManager.ActionListener {
              override fun onSuccess() {
                if (!closed.get()) callbacks.onConnectInitiated(generation, peerAddress, true, null)
              }

              override fun onFailure(reason: Int) {
                if (!closed.get()) callbacks.onConnectInitiated(generation, peerAddress, false, reason)
              }
            },
          )
          true
        } catch (_: SecurityException) {
          false
        }
      }

      override fun cancelConnect(generation: Long) {
        if (closed.get()) return
        val ch = channelHolder[0] ?: return
        try {
          manager.cancelConnect(ch, null)
        } catch (_: SecurityException) {
          // Best-effort cleanup.
        }
      }

      override fun requestConnectionInfo(generation: Long) {
        if (closed.get()) return
        val ch = channelHolder[0] ?: return
        try {
          manager.requestConnectionInfo(ch) { info ->
            if (!closed.get()) {
              callbacks.onConnectionChanged(
                generation,
                info?.let {
                  WifiDirectGroupInfo(
                    groupFormed = it.groupFormed,
                    isGroupOwner = it.isGroupOwner,
                    groupOwnerAddress = it.groupOwnerAddress,
                  )
                },
              )
            }
          }
        } catch (_: SecurityException) {
          // Best-effort cleanup.
        }
      }

      override fun removeGroup(generation: Long) {
        if (closed.get()) return
        val ch = channelHolder[0] ?: return
        try {
          manager.removeGroup(ch, null)
        } catch (_: SecurityException) {
          // Best-effort cleanup.
        }
      }

      override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
          appContext.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
          // Already unregistered.
        }
        val ch = channelHolder[0]
        channelHolder[0] = null
        if (ch != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
          try {
            ch.close()
          } catch (_: Exception) {
            // Best-effort channel close.
          }
        }
      }
    }
  }

  private fun mapPeers(list: WifiP2pDeviceList): List<WifiDirectPeer> =
    list.deviceList.mapNotNull { device ->
      val addr = device.deviceAddress?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
      WifiDirectPeer(
        deviceAddress = addr,
        deviceName = device.deviceName.orEmpty(),
        isGroupOwner = device.isGroupOwner,
        primaryDeviceType = device.primaryDeviceType,
        p2pDeviceStatus = device.status,
      )
    }
}

/**
 * Coordinates Wi-Fi Direct runtime lifecycle, discovery, Group Owner negotiation, bounded TCP
 * socket transport (`WifiDirectSyncExchange`), backoff/cooldowns, and isolation from BLE.
 */
class WifiDirectManager(
  private val identitySigner: MessageSigner,
  private val meshRouter: MeshRouter,
  private val isMessageAlreadyKnown: suspend (String) -> Boolean,
  private val systemStateObserver: WifiDirectSystemStateObserver,
  private val backend: WifiDirectBackend,
  private val socketFactory: WifiDirectSocketFactory = JavaNetWifiDirectSocketFactory(),
  private val coroutineScope: CoroutineScope,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val shouldDeferForInternetBackhaul: () -> Boolean = { false },
  private val autoConnectDiscoveredPeers: Boolean = false,
  private val retryCountsProvider: suspend () -> Map<String, Int> = { emptyMap() },
  private val maxMessageRetryCount: Int = WifiDirectConstants.MAX_TRANSFER_RETRIES_PER_MESSAGE,
  private val hasPendingMessagesToSync: suspend () -> Boolean = {
    val counts = runCatching { retryCountsProvider() }.getOrDefault(emptyMap())
    meshRouter.getNextOutboundBatch(WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE).any { env ->
      (counts[env.originPacket.messageId] ?: 0) < maxMessageRetryCount
    }
  },
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val serverPort: Int = WifiDirectConstants.DEFAULT_SERVER_PORT,
  private val maxConcurrentGoClients: Int = WifiDirectConstants.MAX_CONCURRENT_GO_CLIENTS,
  private val discoveryTimeoutMs: Long = WifiDirectConstants.DISCOVERY_TIMEOUT_MS,
  private val connectTimeoutMs: Long = WifiDirectConstants.CONNECT_TIMEOUT_MS,
  private val groupFormationTimeoutMs: Long = WifiDirectConstants.GROUP_FORMATION_TIMEOUT_MS,
  private val socketConnectTimeoutMs: Long = WifiDirectConstants.SOCKET_CONNECT_TIMEOUT_MS,
  private val socketReadTimeoutMs: Long = WifiDirectConstants.SOCKET_READ_TIMEOUT_MS,
  private val autoConnectPollIntervalMs: Long = 2_000L,
  private val clientConnectRetryDelayMs: Long = 100L,
  private val clientConnectRetryMaxAttempts: Int = 5,
) : AutoCloseable {

  init {
    require(serverPort in 0..65_535) { "Invalid Wi-Fi Direct port: $serverPort" }
    require(maxConcurrentGoClients >= 1) { "maxConcurrentGoClients must be >= 1" }
    require(discoveryTimeoutMs > 0L) { "discoveryTimeoutMs must be > 0" }
    require(connectTimeoutMs > 0L) { "connectTimeoutMs must be > 0" }
    require(groupFormationTimeoutMs > 0L) { "groupFormationTimeoutMs must be > 0" }
  }

  private val syncExchange =
    WifiDirectSyncExchange(
      identitySigner = identitySigner,
      meshRouter = meshRouter,
      isMessageAlreadyKnown = isMessageAlreadyKnown,
      retryCountsProvider = retryCountsProvider,
    )

  private val stateLock = Any()
  private var isShutDown: Boolean = false
  private var isStarted: Boolean = false
  private var channelGeneration: Long = 0L
  private var currentLifecycle: WifiDirectLifecycleState = WifiDirectLifecycleState.STOPPED
  private var activeHandle: WifiDirectHandle? = null

  private var observerJob: Job? = null
  private var discoveryTimeoutJob: Job? = null
  private var transportJob: Job? = null
  private var autoConnectJob: Job? = null
  private var pendingSyncRequest: Boolean = false
  private val autoConnectSyncSignal = MutableStateFlow(0L)
  private var connectInitiationDeferred: CompletableDeferred<Pair<Boolean, Int?>>? = null
  private var groupFormedDeferred: CompletableDeferred<WifiDirectGroupInfo>? = null

  private var activePeerAddress: String? = null
  private var activeGroupRole: WifiDirectGroupRole = WifiDirectGroupRole.NONE
  private var activeServerSocket: WifiDirectServerSocketHandle? = null
  private val activeSockets = ConcurrentHashMap.newKeySet<WifiDirectSocketHandle>()
  private val peerRegistry = LinkedHashMap<String, WifiDirectPeer>()

  private var lastStopReason: WifiDirectStopReason? = null
  private var lastErrorMessage: String? = null
  private var localBoundPort: Int? = null
  private val verifiedConnectedPeerIds = LinkedHashSet<String>()
  private var totalCompletedTransfers: Int = 0
  private var totalSentMessages: Int = 0
  private var totalReceivedMessages: Int = 0
  private var totalFailedAttempts: Int = 0

  private val _state = MutableStateFlow(WifiDirectManagerState())
  val state: StateFlow<WifiDirectManagerState> = _state.asStateFlow()

  private val backendCallbacks =
    object : WifiDirectBackendCallbacks {
      override fun onP2pStateChanged(generation: Long, enabled: Boolean) {
        val matches = synchronized(stateLock) { !isShutDown && isStarted && generation == channelGeneration }
        if (!matches) return
        val sys = systemStateObserver.reportP2pState(enabled)
        handleSystemStateUpdate(sys)
      }

      override fun onPeersChanged(generation: Long) {
        val handle =
          synchronized(stateLock) {
            if (isShutDown || !isStarted || generation != channelGeneration) return
            activeHandle
          }
        handle?.requestPeers(generation)
      }

      override fun onPeersAvailable(generation: Long, peers: List<WifiDirectPeer>) {
        val now = clockMs()
        synchronized(stateLock) {
          if (isShutDown || !isStarted || generation != channelGeneration) return
          for (rawPeer in peers) {
            if (rawPeer.deviceAddress.isBlank()) continue
            val existing = peerRegistry[rawPeer.deviceAddress]
            peerRegistry[rawPeer.deviceAddress] =
              if (existing == null) {
                rawPeer.copy(lastSeenAtMs = now)
              } else {
                rawPeer.copy(
                  lastSeenAtMs = now,
                  retryCount = existing.retryCount,
                  cooldownUntilMs = existing.cooldownUntilMs,
                  verifiedPeerDeviceId = existing.verifiedPeerDeviceId,
                  lastSyncCompletedAtMs = existing.lastSyncCompletedAtMs,
                )
              }
          }
          publishStateLocked()
        }
      }

      override fun onConnectionChanged(generation: Long, groupInfo: WifiDirectGroupInfo?) {
        val groupDeferred: CompletableDeferred<WifiDirectGroupInfo>?
        var launchAutonomousGroup = false
        synchronized(stateLock) {
          if (isShutDown || !isStarted || generation != channelGeneration) return
          groupDeferred = groupFormedDeferred
          if (groupInfo != null && groupInfo.groupFormed && groupDeferred == null &&
            activeGroupRole == WifiDirectGroupRole.NONE && transportJob == null
          ) {
            launchAutonomousGroup = true
          }
          if (groupInfo != null && !groupInfo.groupFormed && activeGroupRole != WifiDirectGroupRole.NONE &&
            activePeerAddress == null
          ) {
            // Group dissolved externally.
            activeGroupRole = WifiDirectGroupRole.NONE
            publishStateLocked()
          }
        }
        if (groupInfo != null && groupInfo.groupFormed) {
          groupDeferred?.complete(groupInfo)
          if (launchAutonomousGroup) {
            launchGroupDataTransport(generation, groupInfo)
          }
        } else if (groupInfo == null || !groupInfo.groupFormed) {
          if (groupDeferred != null && !groupDeferred.isCompleted) {
            // Keep awaiting until timeout or groupFormed=true.
          } else if (launchAutonomousGroup.not()) {
            closeActiveSocketsOnly()
          }
        }
      }

      override fun onDiscoverPeersResult(
        generation: Long,
        success: Boolean,
        failureReason: Int?,
      ) {
        synchronized(stateLock) {
          if (isShutDown || !isStarted || generation != channelGeneration) return
          if (!success) {
            if (currentLifecycle == WifiDirectLifecycleState.DISCOVERING) {
              currentLifecycle = WifiDirectLifecycleState.READY
              lastErrorMessage = "Wi-Fi Direct discoverPeers failed (code=$failureReason)"
              publishStateLocked()
            }
          }
        }
      }

      override fun onConnectInitiated(
        generation: Long,
        peerAddress: String,
        success: Boolean,
        failureReason: Int?,
      ) {
        val deferred =
          synchronized(stateLock) {
            if (isShutDown || !isStarted || generation != channelGeneration || activePeerAddress != peerAddress) {
              return
            }
            connectInitiationDeferred
          }
        deferred?.complete(success to failureReason)
      }

      override fun onChannelDisconnected(generation: Long) {
        val currentSys = systemStateObserver.refresh()
        synchronized(stateLock) {
          if (isShutDown || !isStarted || generation != channelGeneration) return
          activeHandle = null
          currentLifecycle = WifiDirectLifecycleState.PAUSED_UNAVAILABLE
          lastStopReason = WifiDirectStopReason.CAPABILITY_UNAVAILABLE
          publishStateLocked()
        }
        handleSystemStateUpdate(currentSys)
      }
    }

  /**
   * Starts the Wi-Fi Direct runtime (system observer + `WifiP2pManager` channel), recovering cleanly
   * if Wi-Fi or permissions become available later. Never throws on missing hardware.
   */
  fun start(startDiscoveryIfReady: Boolean = true): Boolean {
    val gen: Long
    var needObserverLaunch = false
    synchronized(stateLock) {
      if (isShutDown) return false
      if (!isStarted) {
        isStarted = true
        gen = ++channelGeneration
        lastStopReason = null
        lastErrorMessage = null
        needObserverLaunch = true
      } else {
        gen = channelGeneration
      }
    }

    systemStateObserver.start()
    val sys = systemStateObserver.refresh()
    if (needObserverLaunch) {
      launchSystemObserver(gen)
    }

    val wasOpenBefore = synchronized(stateLock) { activeHandle != null }
    val openedNow = ensureChannelAndReadiness(gen, sys)
    val shouldReplayPending =
      synchronized(stateLock) {
        if (openedNow && pendingSyncRequest && isGenerationActiveLocked(gen) && currentLifecycle == WifiDirectLifecycleState.READY) {
          pendingSyncRequest = false
          true
        } else {
          false
        }
      }
    if (autoConnectDiscoveredPeers) {
      launchAutoConnectLoop(gen)
    }
    if (shouldReplayPending) {
      replaySyncNow(gen)
    } else if (!wasOpenBefore && openedNow && startDiscoveryIfReady && sys.isReadyForDiscovery) {
      discoverPeers()
    }
    return isGenerationActive(gen)
  }

  /**
   * Explicitly refreshes Wi-Fi Direct permissions, Wi-Fi state, and Location Mode (e.g. on
   * Activity `onResume`). Never auto-starts Wi-Fi Direct if currently stopped.
   */
  fun refreshSystemState(): WifiDirectSystemState {
    val sys = systemStateObserver.refresh()
    val shouldReconcile = synchronized(stateLock) { !isShutDown && isStarted }
    if (shouldReconcile) {
      handleSystemStateUpdate(sys)
    } else {
      synchronized(stateLock) { publishStateLocked() }
    }
    return sys
  }

  /**
   * Wakes the auto-connect coordinator or starts peer discovery when Wi-Fi Direct is active and
   * ready (for example after a new urgent SOS is queued in Room). If called while stopped (cold
   * start) or temporarily unavailable, queues a pending sync request and replays it automatically
   * as soon as the manager becomes ready.
   */
  fun requestSyncNow() {
    var shouldDiscover = false
    var shouldSignal = false
    synchronized(stateLock) {
      if (isShutDown) return
      if (!isStarted || currentLifecycle == WifiDirectLifecycleState.PAUSED_UNAVAILABLE || activeHandle == null) {
        pendingSyncRequest = true
      } else {
        pendingSyncRequest = false
        shouldSignal = true
        shouldDiscover =
          peerRegistry.isEmpty() &&
            currentLifecycle == WifiDirectLifecycleState.READY &&
            activePeerAddress == null &&
            activeGroupRole == WifiDirectGroupRole.NONE
      }
    }
    if (shouldSignal) {
      autoConnectSyncSignal.value = autoConnectSyncSignal.value + 1L
    }
    if (shouldDiscover) {
      discoverPeers()
    }
  }

  private fun replaySyncNow(expectedGen: Long) {
    val shouldDiscover =
      synchronized(stateLock) {
        if (!isGenerationActiveLocked(expectedGen) || currentLifecycle != WifiDirectLifecycleState.READY || activeHandle == null) {
          false
        } else {
          peerRegistry.isEmpty() && activePeerAddress == null && activeGroupRole == WifiDirectGroupRole.NONE
        }
      }
    autoConnectSyncSignal.value = autoConnectSyncSignal.value + 1L
    if (shouldDiscover) {
      discoverPeers()
    }
  }

  /**
   * Initiates bounded `WifiP2pManager.discoverPeers()` if hardware, permissions, and Location Mode
   * allow and backhaul deferral is not requested.
   */
  fun discoverPeers(): Boolean {
    val sys = systemStateObserver.refresh()
    val gen: Long
    val handle: WifiDirectHandle
    synchronized(stateLock) {
      if (isShutDown || !isStarted) return false
      if (!sys.isReadyForDiscovery) {
        currentLifecycle = WifiDirectLifecycleState.PAUSED_UNAVAILABLE
        lastStopReason = classifyUnavailableReason(sys)
        publishStateLocked()
        return false
      }
      if (shouldDeferForInternetBackhaul()) {
        lastStopReason = WifiDirectStopReason.DEFERRED_FOR_BACKHAUL
        publishStateLocked()
        return false
      }
      if (activePeerAddress != null || activeGroupRole != WifiDirectGroupRole.NONE) {
        return false
      }
      handle = activeHandle ?: return false
      gen = channelGeneration
      currentLifecycle = WifiDirectLifecycleState.DISCOVERING
      lastErrorMessage = null
      publishStateLocked()
    }

    val initiated = handle.discoverPeers(gen)
    if (!initiated) {
      synchronized(stateLock) {
        if (isGenerationActiveLocked(gen) && currentLifecycle == WifiDirectLifecycleState.DISCOVERING) {
          currentLifecycle = WifiDirectLifecycleState.READY
          publishStateLocked()
        }
      }
      return false
    }

    armDiscoveryTimeout(gen, handle)
    return true
  }

  /**
   * Connects to a discovered [peerAddress], negotiates Group Owner / Client roles via `WifiP2pConfig`,
   * opens bounded TCP sockets off the main thread, executes mutual ECDSA + ECDH authentication and
   * `MeshRouter` inventory/envelope sync, and cleans up sockets/group on completion or failure.
   */
  suspend fun connectAndSync(peerAddress: String): WifiDirectConnectResult {
    if (peerAddress.isBlank()) {
      return WifiDirectConnectResult.Ineligible("Peer address must not be blank")
    }
    val sys = systemStateObserver.refresh()
    val now = clockMs()

    val gen: Long
    val handle: WifiDirectHandle
    val initDeferred = CompletableDeferred<Pair<Boolean, Int?>>()
    val groupDeferred = CompletableDeferred<WifiDirectGroupInfo>()

    synchronized(stateLock) {
      if (isShutDown) {
        return WifiDirectConnectResult.Failed(
          WifiDirectStopReason.SHUTDOWN,
          "WifiDirectManager is shut down",
        )
      }
      if (!isStarted) {
        return WifiDirectConnectResult.Ineligible("WifiDirectManager is not started")
      }
      if (!sys.isReadyForConnections) {
        return WifiDirectConnectResult.Ineligible(
          sys.capabilityStatus.unavailableReason ?: "Missing Wi-Fi Direct permissions or Location Mode",
        )
      }
      if (shouldDeferForInternetBackhaul()) {
        return WifiDirectConnectResult.Ineligible("Wi-Fi Direct deferred for active internet backhaul")
      }
      val existingActive = activePeerAddress
      if (existingActive == peerAddress) {
        return WifiDirectConnectResult.RejectedDuplicate(peerAddress)
      }
      if (existingActive != null || activeGroupRole != WifiDirectGroupRole.NONE) {
        return WifiDirectConnectResult.Busy(existingActive ?: "active-group")
      }
      val peer = peerRegistry[peerAddress]
        ?: return WifiDirectConnectResult.Ineligible("Peer $peerAddress is not discovered")
      if (peer.isInCooldown(now)) {
        return WifiDirectConnectResult.Ineligible("Peer $peerAddress is in cooldown")
      }

      handle = activeHandle
        ?: return WifiDirectConnectResult.Failed(
          WifiDirectStopReason.CAPABILITY_UNAVAILABLE,
          "WifiP2pManager channel unavailable",
        )
      gen = channelGeneration
      discoveryTimeoutJob?.cancel()
      discoveryTimeoutJob = null
      activePeerAddress = peerAddress
      currentLifecycle = WifiDirectLifecycleState.CONNECTING
      connectInitiationDeferred = initDeferred
      groupFormedDeferred = groupDeferred
      lastErrorMessage = null
      verifiedConnectedPeerIds.clear()
      publishStateLocked()
    }

    val intent = computeDeterministicGroupOwnerIntent(identitySigner.deviceId, peerAddress)
    val queued =
      try {
        handle.connect(gen, peerAddress, intent)
      } catch (_: SecurityException) {
        false
      }
    if (!queued) {
      val reason = classifyUnavailableReason(systemStateObserver.refresh()) ?: WifiDirectStopReason.CAPABILITY_UNAVAILABLE
      cleanupActiveSessionState(
        expectedGen = gen,
        peerAddress = peerAddress,
        reason = reason,
        errorMessage = "WifiP2pManager.connect returned false",
        penalizeFailure = reason != WifiDirectStopReason.PERMISSION_REVOKED && reason != WifiDirectStopReason.WIFI_DISABLED,
      )
      return WifiDirectConnectResult.Failed(reason, "WifiP2pManager.connect failed")
    }

    try {
      val initOutcome =
        withTimeoutOrNull(connectTimeoutMs) {
          initDeferred.await()
        }
      if (initOutcome == null) {
        handle.cancelConnect(gen)
        cleanupActiveSessionState(
          expectedGen = gen,
          peerAddress = peerAddress,
          reason = WifiDirectStopReason.CONNECT_TIMEOUT,
          errorMessage = "Wi-Fi Direct connect timed out after ${connectTimeoutMs}ms",
          penalizeFailure = true,
        )
        return WifiDirectConnectResult.Failed(
          WifiDirectStopReason.CONNECT_TIMEOUT,
          "Wi-Fi Direct connect timed out",
        )
      }
      if (!initOutcome.first) {
        handle.cancelConnect(gen)
        val msg = "WifiP2pManager connect rejected (reason=${initOutcome.second})"
        cleanupActiveSessionState(
          expectedGen = gen,
          peerAddress = peerAddress,
          reason = WifiDirectStopReason.TRANSFER_ERROR,
          errorMessage = msg,
          penalizeFailure = true,
        )
        return WifiDirectConnectResult.Failed(WifiDirectStopReason.TRANSFER_ERROR, msg)
      }

      val groupInfo =
        withTimeoutOrNull(groupFormationTimeoutMs) {
          groupDeferred.await()
        }
      if (groupInfo == null || !groupInfo.groupFormed) {
        handle.cancelConnect(gen)
        handle.removeGroup(gen)
        cleanupActiveSessionState(
          expectedGen = gen,
          peerAddress = peerAddress,
          reason = WifiDirectStopReason.GROUP_FORMATION_TIMEOUT,
          errorMessage = "Wi-Fi Direct group formation timed out after ${groupFormationTimeoutMs}ms",
          penalizeFailure = true,
        )
        return WifiDirectConnectResult.Failed(
          WifiDirectStopReason.GROUP_FORMATION_TIMEOUT,
          "Wi-Fi Direct group formation timed out",
        )
      }

      if (!isGenerationActive(gen)) {
        return WifiDirectConnectResult.Failed(
          WifiDirectStopReason.USER_STOP,
          "WifiDirectManager stopped during group formation",
        )
      }

      synchronized(stateLock) {
        if (!isGenerationActiveLocked(gen)) {
          return WifiDirectConnectResult.Failed(WifiDirectStopReason.USER_STOP, "Stopped")
        }
        currentLifecycle = WifiDirectLifecycleState.GROUP_FORMED
        activeGroupRole =
          if (groupInfo.isGroupOwner) WifiDirectGroupRole.GROUP_OWNER else WifiDirectGroupRole.GROUP_CLIENT
        publishStateLocked()
      }

      val syncResult = executeSocketSessionForGroup(gen, peerAddress, groupInfo, handle)
      return syncResult
    } catch (cancel: CancellationException) {
      withContext(NonCancellable) {
        closeActiveSocketsOnly()
        handle.cancelConnect(gen)
        handle.removeGroup(gen)
        cleanupActiveSessionState(
          expectedGen = gen,
          peerAddress = peerAddress,
          reason = WifiDirectStopReason.USER_STOP,
          errorMessage = "Wi-Fi Direct connection cancelled",
          penalizeFailure = false,
        )
      }
      throw cancel
    }
  }

  /**
   * Stops active Wi-Fi Direct discovery, group connections, and sockets cleanly while keeping
   * this manager reusable for subsequent [start] calls.
   */
  fun stop(reason: WifiDirectStopReason = WifiDirectStopReason.USER_STOP) {
    stopOrShutdownInternal(reason = reason, permanent = false)
  }

  /**
   * Permanently shuts down Wi-Fi Direct coordination, sockets, and `WifiP2pManager` channel.
   */
  fun shutdown() {
    stopOrShutdownInternal(reason = WifiDirectStopReason.SHUTDOWN, permanent = true)
  }

  override fun close() {
    shutdown()
  }

  fun getPeer(deviceAddress: String): WifiDirectPeer? =
    synchronized(stateLock) { peerRegistry[deviceAddress] }

  fun clearDiscoveredPeers() {
    synchronized(stateLock) {
      peerRegistry.clear()
      publishStateLocked()
    }
  }

  private fun stopOrShutdownInternal(
    reason: WifiDirectStopReason,
    permanent: Boolean,
  ) {
    val jobsToCancel = mutableListOf<Job>()
    val handleToClose: WifiDirectHandle?
    val serverToClose: WifiDirectServerSocketHandle?
    val socketsToClose: List<WifiDirectSocketHandle>
    val gen: Long

    synchronized(stateLock) {
      if (permanent && isShutDown) return
      if (permanent) {
        isShutDown = true
      }
      isStarted = false
      gen = ++channelGeneration
      currentLifecycle = if (permanent) WifiDirectLifecycleState.SHUT_DOWN else WifiDirectLifecycleState.STOPPED
      lastStopReason = reason
      activePeerAddress = null
      activeGroupRole = WifiDirectGroupRole.NONE
      localBoundPort = null
      pendingSyncRequest = false
      verifiedConnectedPeerIds.clear()

      observerJob?.let(jobsToCancel::add)
      discoveryTimeoutJob?.let(jobsToCancel::add)
      transportJob?.let(jobsToCancel::add)
      autoConnectJob?.let(jobsToCancel::add)
      observerJob = null
      discoveryTimeoutJob = null
      transportJob = null
      autoConnectJob = null

      connectInitiationDeferred?.takeIf { !it.isCompleted }?.complete(false to null)
      groupFormedDeferred?.takeIf { !it.isCompleted }?.complete(WifiDirectGroupInfo(false, false, null))
      connectInitiationDeferred = null
      groupFormedDeferred = null

      handleToClose = activeHandle
      activeHandle = null
      serverToClose = activeServerSocket
      activeServerSocket = null
      socketsToClose = activeSockets.toList()
      activeSockets.clear()
      publishStateLocked()
    }

    jobsToCancel.forEach { runCatching { it.cancel() } }
    systemStateObserver.stop()
    closeSocketsSafely(serverToClose, socketsToClose)
    if (handleToClose != null) {
      runCatching { handleToClose.stopPeerDiscovery(gen) }
      runCatching { handleToClose.cancelConnect(gen) }
      runCatching { handleToClose.removeGroup(gen) }
      runCatching { handleToClose.close() }
    }
  }

  private fun ensureChannelAndReadiness(
    expectedGen: Long,
    sys: WifiDirectSystemState,
  ): Boolean {
    if (!sys.capabilityStatus.hasWifiDirectFeature || !sys.capabilityStatus.hasWifiP2pManager) {
      synchronized(stateLock) {
        if (isGenerationActiveLocked(expectedGen)) {
          currentLifecycle = WifiDirectLifecycleState.PAUSED_UNAVAILABLE
          lastStopReason = WifiDirectStopReason.CAPABILITY_UNAVAILABLE
          lastErrorMessage = sys.capabilityStatus.unavailableReason
          publishStateLocked()
        }
      }
      return false
    }
    if (!sys.isReadyForConnections) {
      synchronized(stateLock) {
        if (isGenerationActiveLocked(expectedGen)) {
          currentLifecycle = WifiDirectLifecycleState.PAUSED_UNAVAILABLE
          lastStopReason = classifyUnavailableReason(sys)
          publishStateLocked()
        }
      }
      return false
    }

    val alreadyOpen = synchronized(stateLock) { activeHandle != null }
    if (alreadyOpen) {
      synchronized(stateLock) {
        if (isGenerationActiveLocked(expectedGen) && currentLifecycle == WifiDirectLifecycleState.PAUSED_UNAVAILABLE) {
          currentLifecycle = WifiDirectLifecycleState.READY
          lastStopReason = null
          publishStateLocked()
        }
      }
      return true
    }

    val opened = backend.openChannel(expectedGen, backendCallbacks)
    val accepted =
      synchronized(stateLock) {
        if (!isGenerationActiveLocked(expectedGen) || opened == null) {
          if (opened == null && isGenerationActiveLocked(expectedGen)) {
            currentLifecycle = WifiDirectLifecycleState.PAUSED_UNAVAILABLE
            lastStopReason = WifiDirectStopReason.CAPABILITY_UNAVAILABLE
            publishStateLocked()
          }
          false
        } else {
          activeHandle = opened
          if (currentLifecycle == WifiDirectLifecycleState.STOPPED ||
            currentLifecycle == WifiDirectLifecycleState.PAUSED_UNAVAILABLE
          ) {
            currentLifecycle = WifiDirectLifecycleState.READY
          }
          lastStopReason = null
          publishStateLocked()
          true
        }
      }
    if (!accepted) {
      runCatching { opened?.close() }
      return false
    }
    return true
  }

  private fun launchSystemObserver(expectedGen: Long) {
    val obsJob =
      coroutineScope.launch {
        systemStateObserver.state.collect { updatedSys ->
          if (!isGenerationActive(expectedGen)) return@collect
          handleSystemStateUpdate(updatedSys)
        }
      }
    var cancel = false
    synchronized(stateLock) {
      if (isGenerationActiveLocked(expectedGen) && observerJob == null) {
        observerJob = obsJob
      } else {
        cancel = true
      }
    }
    if (cancel) obsJob.cancel()
  }

  private fun handleSystemStateUpdate(sys: WifiDirectSystemState) {
    val gen: Long
    val needPause: Boolean
    val jobsToCancel = mutableListOf<Job>()
    val handle: WifiDirectHandle?
    val serverToClose: WifiDirectServerSocketHandle?
    val socketsToClose: List<WifiDirectSocketHandle>

    synchronized(stateLock) {
      if (isShutDown || !isStarted) return
      gen = channelGeneration
      needPause = !sys.isReadyForConnections
      if (needPause) {
        val reason = classifyUnavailableReason(sys) ?: WifiDirectStopReason.CAPABILITY_UNAVAILABLE
        currentLifecycle = WifiDirectLifecycleState.PAUSED_UNAVAILABLE
        lastStopReason = reason
        activePeerAddress = null
        activeGroupRole = WifiDirectGroupRole.NONE
        localBoundPort = null
        verifiedConnectedPeerIds.clear()
        discoveryTimeoutJob?.let(jobsToCancel::add)
        transportJob?.let(jobsToCancel::add)
        discoveryTimeoutJob = null
        transportJob = null
        connectInitiationDeferred?.takeIf { !it.isCompleted }?.complete(false to null)
        groupFormedDeferred?.takeIf { !it.isCompleted }?.complete(WifiDirectGroupInfo(false, false, null))
        handle = activeHandle
        serverToClose = activeServerSocket
        activeServerSocket = null
        socketsToClose = activeSockets.toList()
        activeSockets.clear()
      } else {
        handle = null
        serverToClose = null
        socketsToClose = emptyList()
      }
      publishStateLocked()
    }

    if (needPause) {
      jobsToCancel.forEach { runCatching { it.cancel() } }
      closeSocketsSafely(serverToClose, socketsToClose)
      if (handle != null) {
        runCatching { handle.stopPeerDiscovery(gen) }
        runCatching { handle.cancelConnect(gen) }
        runCatching { handle.removeGroup(gen) }
      }
    } else {
      val readyNow = ensureChannelAndReadiness(gen, sys)
      val shouldReplay =
        synchronized(stateLock) {
          if (readyNow && pendingSyncRequest && isGenerationActiveLocked(gen) && currentLifecycle == WifiDirectLifecycleState.READY) {
            pendingSyncRequest = false
            true
          } else {
            false
          }
        }
      if (shouldReplay) {
        replaySyncNow(gen)
      }
    }
  }

  private fun armDiscoveryTimeout(
    expectedGen: Long,
    handle: WifiDirectHandle,
  ) {
    val job =
      coroutineScope.launch {
        delay(discoveryTimeoutMs)
        val shouldStop =
          synchronized(stateLock) {
            isGenerationActiveLocked(expectedGen) &&
              currentLifecycle == WifiDirectLifecycleState.DISCOVERING &&
              activePeerAddress == null
          }
        if (shouldStop) {
          runCatching { handle.stopPeerDiscovery(expectedGen) }
          synchronized(stateLock) {
            if (isGenerationActiveLocked(expectedGen) && currentLifecycle == WifiDirectLifecycleState.DISCOVERING) {
              currentLifecycle = WifiDirectLifecycleState.READY
              publishStateLocked()
            }
          }
        }
      }
    val old =
      synchronized(stateLock) {
        val prev = discoveryTimeoutJob
        discoveryTimeoutJob = job
        prev
      }
    old?.cancel()
  }

  private fun launchAutoConnectLoop(expectedGen: Long) {
    val job =
      coroutineScope.launch {
        var lastObservedSignal = autoConnectSyncSignal.value
        while (isActive && isGenerationActive(expectedGen)) {
          val candidateAddress = findEligibleAutoConnectPeerAddress()
          if (candidateAddress != null) {
            val pending = runCatching { hasPendingMessagesToSync() }.getOrDefault(false)
            if (pending && isGenerationActive(expectedGen)) {
              connectAndSync(candidateAddress)
            }
          }
          withTimeoutOrNull(autoConnectPollIntervalMs) {
            autoConnectSyncSignal.first { it != lastObservedSignal || !isGenerationActive(expectedGen) }
          }
          lastObservedSignal = autoConnectSyncSignal.value
        }
      }
    var cancel = false
    synchronized(stateLock) {
      if (isGenerationActiveLocked(expectedGen) && autoConnectJob == null) {
        autoConnectJob = job
      } else {
        cancel = true
      }
    }
    if (cancel) job.cancel()
  }

  private fun findEligibleAutoConnectPeerAddress(): String? {
    val now = clockMs()
    val sys = systemStateObserver.state.value
    if (!sys.isReadyForConnections || shouldDeferForInternetBackhaul()) return null
    return synchronized(stateLock) {
      if (isShutDown || !isStarted) return@synchronized null
      if (activePeerAddress != null || activeGroupRole != WifiDirectGroupRole.NONE || transportJob != null) {
        return@synchronized null
      }
      peerRegistry.values
        .filter { it.deviceAddress.isNotBlank() && !it.isInCooldown(now) }
        .minWithOrNull(compareBy<WifiDirectPeer> { it.lastSyncCompletedAtMs ?: 0L }.thenBy { it.retryCount })
        ?.deviceAddress
    }
  }

  private fun launchGroupDataTransport(
    expectedGen: Long,
    groupInfo: WifiDirectGroupInfo,
  ) {
    lateinit var job: Job
    job =
      coroutineScope.launch {
        try {
          synchronized(stateLock) {
            if (!isGenerationActiveLocked(expectedGen) || activePeerAddress != null) return@launch
            currentLifecycle = WifiDirectLifecycleState.GROUP_FORMED
            activeGroupRole =
              if (groupInfo.isGroupOwner) WifiDirectGroupRole.GROUP_OWNER else WifiDirectGroupRole.GROUP_CLIENT
            publishStateLocked()
          }
          val handle = synchronized(stateLock) { activeHandle } ?: return@launch
          executeSocketSessionForGroup(expectedGen, peerAddress = null, groupInfo = groupInfo, handle = handle)
        } finally {
          synchronized(stateLock) {
            if (transportJob === job) {
              transportJob = null
            }
            publishStateLocked()
          }
        }
      }
    val cancel =
      synchronized(stateLock) {
        if (!isGenerationActiveLocked(expectedGen) || transportJob != null) {
          true
        } else {
          transportJob = job
          false
        }
      }
    if (cancel) job.cancel()
  }

  private suspend fun executeSocketSessionForGroup(
    expectedGen: Long,
    peerAddress: String?,
    groupInfo: WifiDirectGroupInfo,
    handle: WifiDirectHandle,
  ): WifiDirectConnectResult {
    return try {
      if (groupInfo.isGroupOwner) {
        runGroupOwnerServer(expectedGen, peerAddress, handle)
      } else {
        val goAddr = groupInfo.groupOwnerAddress
          ?: return WifiDirectConnectResult.Failed(
            WifiDirectStopReason.TRANSFER_ERROR,
            "Missing Group Owner IP address",
          ).also {
            cleanupActiveSessionState(
              expectedGen = expectedGen,
              peerAddress = peerAddress,
              reason = WifiDirectStopReason.TRANSFER_ERROR,
              errorMessage = "Missing Group Owner IP address",
              penalizeFailure = peerAddress != null,
            )
          }
        runGroupClientSession(expectedGen, peerAddress, goAddr, handle)
      }
    } finally {
      closeActiveSocketsOnly()
      runCatching { handle.removeGroup(expectedGen) }
      synchronized(stateLock) {
        connectInitiationDeferred = null
        groupFormedDeferred = null
        activeGroupRole = WifiDirectGroupRole.NONE
        localBoundPort = null
        activePeerAddress = null
        if (isGenerationActiveLocked(expectedGen) && currentLifecycle != WifiDirectLifecycleState.PAUSED_UNAVAILABLE) {
          currentLifecycle = WifiDirectLifecycleState.READY
        }
        publishStateLocked()
      }
    }
  }

  private suspend fun runGroupOwnerServer(
    expectedGen: Long,
    peerAddress: String?,
    @Suppress("UNUSED_PARAMETER") handle: WifiDirectHandle,
  ): WifiDirectConnectResult =
    withContext(ioDispatcher) {
      var serverSocket: WifiDirectServerSocketHandle? = null
      val verifiedIds = LinkedHashSet<String>()
      var sentTotal = 0
      var receivedTotal = 0

      try {
        serverSocket = socketFactory.openServerSocket(port = serverPort, backlog = maxConcurrentGoClients)
        val boundPort = serverSocket.localPort
        synchronized(stateLock) {
          activeServerSocket = serverSocket
          localBoundPort = boundPort
          currentLifecycle = WifiDirectLifecycleState.TRANSFERRING
          publishStateLocked()
        }

        val workerLock = Any()
        val activeWorkers = mutableListOf<Job>()
        val activeWorkerCount = java.util.concurrent.atomic.AtomicInteger(0)
        var lastWorkerError: Throwable? = null

        fun spawnWorkerForClient(clientSock: WifiDirectSocketHandle) {
          val worker =
            launch {
              try {
                val outcome =
                  syncExchange.runSession(
                    socket = clientSock,
                    isClientRole = false,
                    sessionPort = boundPort,
                  )
                synchronized(stateLock) {
                  verifiedIds.add(outcome.verifiedPeerDeviceId)
                  verifiedConnectedPeerIds.add(outcome.verifiedPeerDeviceId)
                  sentTotal += outcome.sentMessagesCount
                  receivedTotal += outcome.receivedMessagesCount
                  totalSentMessages += outcome.sentMessagesCount
                  totalReceivedMessages += outcome.receivedMessagesCount
                  totalCompletedTransfers++
                  publishStateLocked()
                }
                if (peerAddress != null) {
                  recordSyncSuccessForPeer(peerAddress, outcome.verifiedPeerDeviceId)
                }
              } catch (cancel: CancellationException) {
                throw cancel
              } catch (t: Throwable) {
                synchronized(workerLock) { lastWorkerError = t }
              } finally {
                activeSockets.remove(clientSock)
                activeWorkerCount.decrementAndGet()
                runCatching { clientSock.close() }
                synchronized(stateLock) { publishStateLocked() }
              }
            }
          synchronized(workerLock) { activeWorkers.add(worker) }
        }

        // Wait for initial peer client connection (bounded by groupFormationTimeoutMs).
        val firstClient = serverSocket.accept(groupFormationTimeoutMs.toInt())
        activeWorkerCount.incrementAndGet()
        activeSockets.add(firstClient)
        synchronized(stateLock) { publishStateLocked() }
        spawnWorkerForClient(firstClient)

        // Accept additional concurrent connections up to maxConcurrentGoClients while active;
        // close any excess connections beyond the cap without blocking teardown once workers finish.
        val acceptExtraJob =
          launch {
            while (isActive && isGenerationActive(expectedGen)) {
              val nextClient =
                try {
                  serverSocket.accept(socketReadTimeoutMs.toInt())
                } catch (_: Exception) {
                  break
                }
              if (!isActive || !isGenerationActive(expectedGen)) {
                runCatching { nextClient.close() }
                break
              }
              val reservedSlot =
                synchronized(workerLock) {
                  if (activeWorkerCount.get() >= maxConcurrentGoClients) {
                    false
                  } else {
                    activeWorkerCount.incrementAndGet()
                    true
                  }
                }
              if (!reservedSlot) {
                runCatching { nextClient.close() }
              } else {
                activeSockets.add(nextClient)
                synchronized(stateLock) { publishStateLocked() }
                spawnWorkerForClient(nextClient)
              }
            }
          }

        while (true) {
          val snapshot = synchronized(workerLock) { activeWorkers.toList() }
          snapshot.forEach { it.join() }
          if (synchronized(workerLock) { activeWorkerCount.get() == 0 }) break
        }
        acceptExtraJob.cancel()
        runCatching { serverSocket.close() }
        acceptExtraJob.join()

        if (verifiedIds.isEmpty()) {
          val err = synchronized(workerLock) { lastWorkerError }
          if (err != null) {
            throw err
          }
          val msg = "No authenticated peer completed Wi-Fi Direct GO session"
          cleanupActiveSessionState(
            expectedGen = expectedGen,
            peerAddress = peerAddress,
            reason = WifiDirectStopReason.TRANSFER_ERROR,
            errorMessage = msg,
            penalizeFailure = peerAddress != null,
          )
          WifiDirectConnectResult.Failed(WifiDirectStopReason.TRANSFER_ERROR, msg)
        } else {
          WifiDirectConnectResult.Completed(
            peerAddress = peerAddress ?: "group-owner",
            verifiedPeerDeviceIds = verifiedIds.toSet(),
            sentMessagesCount = sentTotal,
            receivedMessagesCount = receivedTotal,
          )
        }
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (t: Throwable) {
        if (!isGenerationActive(expectedGen)) {
          val stopReason = synchronized(stateLock) { lastStopReason ?: WifiDirectStopReason.USER_STOP }
          return@withContext WifiDirectConnectResult.Failed(stopReason, "Wi-Fi Direct GO session stopped")
        }
        val isAuthErr = t is SecurityException || t is GeneralSecurityException
        if (peerAddress != null && isAuthErr) {
          recordAuthFailureForPeer(peerAddress)
        } else if (peerAddress != null) {
          recordConnectionFailureForPeer(peerAddress)
        }
        synchronized(stateLock) {
          totalFailedAttempts++
          lastStopReason = WifiDirectStopReason.TRANSFER_ERROR
          lastErrorMessage = t.message ?: "Wi-Fi Direct GO socket transfer failed"
          publishStateLocked()
        }
        WifiDirectConnectResult.Failed(
          WifiDirectStopReason.TRANSFER_ERROR,
          t.message ?: "Wi-Fi Direct GO socket transfer failed",
        )
      } finally {
        synchronized(stateLock) {
          if (activeServerSocket === serverSocket) {
            activeServerSocket = null
          }
          localBoundPort = null
        }
        runCatching { serverSocket?.close() }
      }
    }

  private suspend fun runGroupClientSession(
    expectedGen: Long,
    peerAddress: String?,
    groupOwnerAddress: InetAddress,
    @Suppress("UNUSED_PARAMETER") handle: WifiDirectHandle,
  ): WifiDirectConnectResult =
    withContext(ioDispatcher) {
      var socket: WifiDirectSocketHandle? = null
      try {
        val connected = connectClientSocketWithRetry(expectedGen, groupOwnerAddress)
        socket = connected
        activeSockets.add(connected)
        synchronized(stateLock) {
          if (!isGenerationActiveLocked(expectedGen)) {
            runCatching { connected.close() }
            return@withContext WifiDirectConnectResult.Failed(WifiDirectStopReason.USER_STOP, "Stopped")
          }
          currentLifecycle = WifiDirectLifecycleState.TRANSFERRING
          publishStateLocked()
        }

        val outcome =
          syncExchange.runSession(
            socket = connected,
            isClientRole = true,
            sessionPort = serverPort,
          )

        synchronized(stateLock) {
          verifiedConnectedPeerIds.add(outcome.verifiedPeerDeviceId)
          totalSentMessages += outcome.sentMessagesCount
          totalReceivedMessages += outcome.receivedMessagesCount
          totalCompletedTransfers++
          publishStateLocked()
        }
        if (peerAddress != null) {
          recordSyncSuccessForPeer(peerAddress, outcome.verifiedPeerDeviceId)
        }

        WifiDirectConnectResult.Completed(
          peerAddress = peerAddress ?: groupOwnerAddress.hostAddress.orEmpty(),
          verifiedPeerDeviceIds = setOf(outcome.verifiedPeerDeviceId),
          sentMessagesCount = outcome.sentMessagesCount,
          receivedMessagesCount = outcome.receivedMessagesCount,
        )
      } catch (cancel: CancellationException) {
        throw cancel
      } catch (t: Throwable) {
        if (!isGenerationActive(expectedGen)) {
          val stopReason = synchronized(stateLock) { lastStopReason ?: WifiDirectStopReason.USER_STOP }
          return@withContext WifiDirectConnectResult.Failed(stopReason, "Wi-Fi Direct client session stopped")
        }
        val isAuthErr = t is SecurityException || t is GeneralSecurityException
        if (peerAddress != null && isAuthErr) {
          recordAuthFailureForPeer(peerAddress)
        } else if (peerAddress != null) {
          recordConnectionFailureForPeer(peerAddress)
        }
        synchronized(stateLock) {
          totalFailedAttempts++
          lastStopReason = WifiDirectStopReason.TRANSFER_ERROR
          lastErrorMessage = t.message ?: "Wi-Fi Direct client socket transfer failed"
          publishStateLocked()
        }
        WifiDirectConnectResult.Failed(
          WifiDirectStopReason.TRANSFER_ERROR,
          t.message ?: "Wi-Fi Direct client socket transfer failed",
        )
      } finally {
        if (socket != null) {
          activeSockets.remove(socket)
          runCatching { socket.close() }
        }
        synchronized(stateLock) { publishStateLocked() }
      }
    }

  private suspend fun connectClientSocketWithRetry(
    expectedGen: Long,
    groupOwnerAddress: InetAddress,
  ): WifiDirectSocketHandle {
    var lastError: Throwable? = null
    val attempts = clientConnectRetryMaxAttempts.coerceAtLeast(1)
    for (attempt in 0 until attempts) {
      if (!isGenerationActive(expectedGen)) {
        throw CancellationException("WifiDirectManager stopped before client TCP connect")
      }
      try {
        return socketFactory.connectClientSocket(
          host = groupOwnerAddress,
          port = serverPort,
          connectTimeoutMs = socketConnectTimeoutMs.toInt(),
          readTimeoutMs = socketReadTimeoutMs.toInt(),
        )
      } catch (io: java.io.IOException) {
        lastError = io
        if (attempt + 1 >= attempts || !isGenerationActive(expectedGen)) break
        delay(clientConnectRetryDelayMs)
      }
    }
    throw lastError ?: java.io.IOException("Failed to connect to Group Owner $groupOwnerAddress:$serverPort")
  }

  private fun recordSyncSuccessForPeer(
    peerAddress: String,
    verifiedPeerDeviceId: String,
  ) {
    val now = clockMs()
    synchronized(stateLock) {
      val existing = peerRegistry[peerAddress] ?: return
      peerRegistry[peerAddress] =
        existing.copy(
          verifiedPeerDeviceId = verifiedPeerDeviceId,
          retryCount = 0,
          cooldownUntilMs = now + WifiDirectConstants.POST_SYNC_COOLDOWN_MS,
          lastSyncCompletedAtMs = now,
        )
      publishStateLocked()
    }
  }

  private fun recordConnectionFailureForPeer(peerAddress: String) {
    val now = clockMs()
    synchronized(stateLock) {
      val existing = peerRegistry[peerAddress] ?: return
      val stepIdx = minOf(existing.retryCount.coerceAtLeast(0), BACKOFF_STEPS_MS.lastIndex)
      peerRegistry[peerAddress] =
        existing.copy(
          retryCount = minOf(existing.retryCount.coerceAtLeast(0) + 1, 10),
          cooldownUntilMs = maxOf(existing.cooldownUntilMs, now + BACKOFF_STEPS_MS[stepIdx]),
        )
      publishStateLocked()
    }
  }

  private fun recordAuthFailureForPeer(peerAddress: String) {
    val now = clockMs()
    synchronized(stateLock) {
      val existing = peerRegistry[peerAddress] ?: return
      peerRegistry[peerAddress] =
        existing.copy(
          retryCount = minOf(existing.retryCount.coerceAtLeast(0) + 1, 10),
          cooldownUntilMs = maxOf(existing.cooldownUntilMs, now + WifiDirectConstants.PEER_FAILURE_COOLDOWN_MS),
        )
      publishStateLocked()
    }
  }

  private fun cleanupActiveSessionState(
    expectedGen: Long,
    peerAddress: String?,
    reason: WifiDirectStopReason,
    errorMessage: String,
    penalizeFailure: Boolean,
  ) {
    if (penalizeFailure && peerAddress != null) {
      recordConnectionFailureForPeer(peerAddress)
    }
    synchronized(stateLock) {
      if (activePeerAddress == peerAddress) {
        activePeerAddress = null
      }
      connectInitiationDeferred = null
      groupFormedDeferred = null
      activeGroupRole = WifiDirectGroupRole.NONE
      localBoundPort = null
      if (penalizeFailure) {
        totalFailedAttempts++
      }
      lastStopReason = reason
      lastErrorMessage = errorMessage
      if (isGenerationActiveLocked(expectedGen) && currentLifecycle != WifiDirectLifecycleState.PAUSED_UNAVAILABLE) {
        currentLifecycle = WifiDirectLifecycleState.READY
      }
      publishStateLocked()
    }
  }

  private fun closeActiveSocketsOnly() {
    val server: WifiDirectServerSocketHandle?
    val clients: List<WifiDirectSocketHandle>
    synchronized(stateLock) {
      server = activeServerSocket
      activeServerSocket = null
      clients = activeSockets.toList()
      activeSockets.clear()
      publishStateLocked()
    }
    closeSocketsSafely(server, clients)
  }

  private fun closeSocketsSafely(
    server: WifiDirectServerSocketHandle?,
    clients: List<WifiDirectSocketHandle>,
  ) {
    runCatching { server?.close() }
    clients.forEach { sock -> runCatching { sock.close() } }
  }

  private fun computeDeterministicGroupOwnerIntent(
    localDeviceId: String,
    remoteAddress: String,
  ): Int =
    if (localDeviceId.hashCode() xor remoteAddress.hashCode() and 1 == 0) 11 else 4

  private fun classifyUnavailableReason(sys: WifiDirectSystemState): WifiDirectStopReason? =
    when {
      !sys.capabilityStatus.hasWifiDirectFeature || !sys.capabilityStatus.hasWifiP2pManager ->
        WifiDirectStopReason.CAPABILITY_UNAVAILABLE
      !sys.permissionStatus.isWifiEnabled || !sys.capabilityStatus.isP2pEnabled ->
        WifiDirectStopReason.WIFI_DISABLED
      !sys.permissionStatus.canDiscoverPeers ->
        WifiDirectStopReason.PERMISSION_REVOKED
      else -> null
    }

  private fun isGenerationActive(generation: Long): Boolean =
    synchronized(stateLock) { isGenerationActiveLocked(generation) }

  private fun isGenerationActiveLocked(generation: Long): Boolean =
    !isShutDown && isStarted && channelGeneration == generation

  private fun publishStateLocked() {
    _state.value =
      WifiDirectManagerState(
        lifecycleState = currentLifecycle,
        channelGeneration = channelGeneration,
        activePeerAddress = activePeerAddress,
        groupRole = activeGroupRole,
        discoveredPeers = peerRegistry.values.sortedByDescending { it.lastSeenAtMs },
        activeSocketCount = activeSockets.size,
        localServerPort = localBoundPort,
        verifiedConnectedPeerIds = verifiedConnectedPeerIds.toSet(),
        systemState = systemStateObserver.state.value,
        totalCompletedTransfers = totalCompletedTransfers,
        totalSentMessages = totalSentMessages,
        totalReceivedMessages = totalReceivedMessages,
        totalFailedAttempts = totalFailedAttempts,
        lastStopReason = lastStopReason,
        lastErrorMessage = lastErrorMessage,
      )
  }

  companion object {
    private val BACKOFF_STEPS_MS = longArrayOf(5_000L, 15_000L, 45_000L, 120_000L)
  }
}
