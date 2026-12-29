package com.meshrescue.app.communication.wifi

import android.Manifest
import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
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
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiDirectManagerTest {

  private class FakeP2pHandle(val generation: Long) : WifiDirectHandle {
    var discoverCalls = 0
    var stopDiscoveryCalls = 0
    var connectCalls = 0
    var cancelConnectCalls = 0
    var removeGroupCalls = 0
    var closeCalls = 0
    var onConnectCalled: ((Long, String, Int) -> Boolean)? = null
    var lastConnectAddress: String? = null
    var lastGroupOwnerIntent: Int? = null

    override fun discoverPeers(generation: Long): Boolean {
      discoverCalls++
      return true
    }

    override fun stopPeerDiscovery(generation: Long) {
      stopDiscoveryCalls++
    }

    override fun requestPeers(generation: Long) = Unit

    override fun connect(generation: Long, peerAddress: String, groupOwnerIntent: Int): Boolean {
      connectCalls++
      lastConnectAddress = peerAddress
      lastGroupOwnerIntent = groupOwnerIntent
      return onConnectCalled?.invoke(generation, peerAddress, groupOwnerIntent) ?: true
    }

    override fun cancelConnect(generation: Long) {
      cancelConnectCalls++
    }

    override fun requestConnectionInfo(generation: Long) = Unit

    override fun removeGroup(generation: Long) {
      removeGroupCalls++
    }

    override fun close() {
      closeCalls++
    }
  }

  private class FakeP2pBackend(
    private val shouldFailOpen: Boolean = false,
  ) : WifiDirectBackend {
    val openedHandles = CopyOnWriteArrayList<FakeP2pHandle>()
    lateinit var latestCallbacks: WifiDirectBackendCallbacks

    override fun openChannel(
      generation: Long,
      callbacks: WifiDirectBackendCallbacks,
    ): WifiDirectHandle? {
      if (shouldFailOpen) return null
      latestCallbacks = callbacks
      return FakeP2pHandle(generation).also { openedHandles.add(it) }
    }
  }

  private fun buildSysObserver(
    wifiEnabled: AtomicBoolean = AtomicBoolean(true),
    p2pEnabled: AtomicBoolean = AtomicBoolean(true),
    hasPerm: AtomicBoolean = AtomicBoolean(true),
    hasFeature: AtomicBoolean = AtomicBoolean(true),
  ): WifiDirectSystemStateObserver =
    WifiDirectSystemStateObserver(
      stateSource =
        object : WifiDirectSystemStateSource {
          override fun readSystemState(p2pEnabledHint: Boolean?): WifiDirectSystemState {
            val effectiveP2p = p2pEnabledHint ?: p2pEnabled.get()
            val perm =
              WifiDirectPermissionPolicy.evaluate(
                sdkInt = 34,
                isWifiEnabled = wifiEnabled.get(),
                isLocationEnabled = true,
                isPermissionGranted = { hasPerm.get() && it == Manifest.permission.NEARBY_WIFI_DEVICES },
              )
            val cap =
              WifiDirectCapabilityPolicy.evaluate(
                WifiDirectHardwareSnapshot(
                  hasWifiDirectFeature = hasFeature.get(),
                  hasWifiP2pManager = hasFeature.get(),
                  isWifiEnabled = wifiEnabled.get(),
                  isP2pEnabledInSystem = effectiveP2p,
                ),
              )
            return WifiDirectSystemState(perm, cap)
          }
        },
    )

  private fun findFreePort(): Int =
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  @Test
  fun discoveryLifecycle_validatesPeersFiltersBlankAndHonorsTimeout() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val obs = buildSysObserver()
      val backend = FakeP2pBackend()
      val signer = SoftwareEcdsaMessageSigner()
      val repo = TestRepo()
      val router = MeshRouter(repo, signer, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val manager =
        WifiDirectManager(
          identitySigner = signer,
          meshRouter = router,
          isMessageAlreadyKnown = { repo.isDuplicateMessage(it) },
          systemStateObserver = obs,
          backend = backend,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          discoveryTimeoutMs = 500L,
        )

      assertTrue(manager.start(startDiscoveryIfReady = true))
      assertEquals(WifiDirectLifecycleState.DISCOVERING, manager.state.value.lifecycleState)
      val h1 = backend.openedHandles.single()
      assertEquals(1, h1.discoverCalls)

      // Valid + blank peer addresses: blank addresses rejected cleanly.
      backend.latestCallbacks.onPeersAvailable(
        h1.generation,
        listOf(
          WifiDirectPeer(deviceAddress = "", deviceName = "Invalid"),
          WifiDirectPeer(deviceAddress = "02:11:22:33:44:55", deviceName = "RescuePhone"),
        ),
      )
      assertEquals(1, manager.state.value.discoveredPeers.size)
      assertNotNull(manager.getPeer("02:11:22:33:44:55"))
      assertNull(manager.getPeer("02:11:22:33:44:55")!!.verifiedPeerDeviceId)

      // Discovery timeout stops discovery cleanly.
      advanceTimeBy(501L)
      runCurrent()
      assertEquals(1, h1.stopDiscoveryCalls)
      assertEquals(WifiDirectLifecycleState.READY, manager.state.value.lifecycleState)

      manager.stop()
      runCurrent()
    }

  @Test
  fun duplicatePreventionAndConnectionTimeouts_applyCooldownAndCleanup() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val obs = buildSysObserver()
      val backend = FakeP2pBackend()
      val signer = SoftwareEcdsaMessageSigner()
      val repo = TestRepo()
      val router = MeshRouter(repo, signer, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val manager =
        WifiDirectManager(
          identitySigner = signer,
          meshRouter = router,
          isMessageAlreadyKnown = { repo.isDuplicateMessage(it) },
          systemStateObserver = obs,
          backend = backend,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          connectTimeoutMs = 300L,
          groupFormationTimeoutMs = 400L,
        )
      assertTrue(manager.start(startDiscoveryIfReady = false))
      val h1 = backend.openedHandles.single()
      val peerAddr = "AA:BB:CC:DD:EE:11"
      backend.latestCallbacks.onPeersAvailable(
        h1.generation,
        listOf(
          WifiDirectPeer(deviceAddress = peerAddr, deviceName = "Peer1"),
          WifiDirectPeer(deviceAddress = "AA:BB:CC:DD:EE:22", deviceName = "Peer2"),
        ),
      )

      // Start connect attempt (never calls onConnectInitiated -> hits 300ms connect timeout).
      val connectJob = async { manager.connectAndSync(peerAddr) }
      runCurrent()
      assertEquals(WifiDirectLifecycleState.CONNECTING, manager.state.value.lifecycleState)

      // Duplicate & busy connect attempts rejected immediately.
      assertTrue(manager.connectAndSync(peerAddr) is WifiDirectConnectResult.RejectedDuplicate)
      assertTrue(manager.connectAndSync("AA:BB:CC:DD:EE:22") is WifiDirectConnectResult.Busy)

      clock.addAndGet(301L)
      advanceTimeBy(301L)
      runCurrent()
      val res1 = connectJob.await() as WifiDirectConnectResult.Failed
      assertEquals(WifiDirectStopReason.CONNECT_TIMEOUT, res1.reason)
      assertEquals(1, h1.cancelConnectCalls)
      assertEquals(1, manager.getPeer(peerAddr)!!.retryCount)
      assertTrue(manager.getPeer(peerAddr)!!.isInCooldown(clock.get()))

      // Cooldown blocks immediate retry.
      assertTrue(manager.connectAndSync(peerAddr) is WifiDirectConnectResult.Ineligible)

      // Group formation timeout when onConnectInitiated succeeds but groupFormed never arrives.
      clock.addAndGet(10_000L)
      h1.onConnectCalled = { g, addr, _ ->
        backend.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }
      val gfJob = async { manager.connectAndSync(peerAddr) }
      runCurrent()
      clock.addAndGet(401L)
      advanceTimeBy(401L)
      runCurrent()
      val res2 = gfJob.await() as WifiDirectConnectResult.Failed
      assertEquals(WifiDirectStopReason.GROUP_FORMATION_TIMEOUT, res2.reason)
      assertEquals(2, manager.getPeer(peerAddr)!!.retryCount)

      manager.stop()
      runCurrent()
    }

  @Test
  fun groupOwnerAndClientRoles_transferMessagesOverRealSocketsAndEnforceCapacity() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val port = findFreePort()
      val obsGo = buildSysObserver()
      val obsCli = buildSysObserver()
      val backendGo = FakeP2pBackend()
      val backendCli = FakeP2pBackend()

      val signerGo = SoftwareEcdsaMessageSigner()
      val signerCli = SoftwareEcdsaMessageSigner()
      val repoGo = TestRepo()
      val repoCli = TestRepo()
      val routerGo = MeshRouter(repoGo, signerGo, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      val routerCli = MeshRouter(repoCli, signerCli, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      // Enqueue message on GO to transfer to Group Client over TCP!
      val gen = UuidV7Generator()
      val msgId = gen.nextId()
      val reqId = gen.nextId()
      val req =
        EmergencyRequest(
          id = reqId,
          category = EmergencyCategory.SUPPLIES,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 5,
          locationNote = "Camp North",
          details = "Clean water emergency via Wi-Fi Direct GO",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = clock.get(),
          updatedAtEpochMs = clock.get(),
          originDeviceId = signerGo.deviceId,
          meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
        )
      val env =
        EnvelopeSecurityProcessor().createSignedEnvelope(
          messageId = msgId,
          correlationRequestId = reqId,
          senderRole = UserRole.CITIZEN,
          messageType = MessageType.SOS_ALERT,
          priority = MessagePriority.CRITICAL,
          originCreatedAtEpochMs = clock.get(),
          initialTtlSeconds = 3_600L,
          maxHops = 5,
          sequenceNumber = 1L,
          payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
          signer = signerGo,
        )
      repoGo.requests[reqId] = req
      repoGo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock.get(), clock.get(), OutboxState.PENDING))

      val goManager =
        WifiDirectManager(
          identitySigner = signerGo,
          meshRouter = routerGo,
          isMessageAlreadyKnown = { repoGo.isDuplicateMessage(it) },
          systemStateObserver = obsGo,
          backend = backendGo,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          serverPort = port,
          maxConcurrentGoClients = 1,
          groupFormationTimeoutMs = 5_000L,
        )
      val cliManager =
        WifiDirectManager(
          identitySigner = signerCli,
          meshRouter = routerCli,
          isMessageAlreadyKnown = { repoCli.isDuplicateMessage(it) },
          systemStateObserver = obsCli,
          backend = backendCli,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          serverPort = port,
          groupFormationTimeoutMs = 5_000L,
        )

      assertTrue(goManager.start(startDiscoveryIfReady = false))
      assertTrue(cliManager.start(startDiscoveryIfReady = false))
      val goHandle = backendGo.openedHandles.single()
      val cliHandle = backendCli.openedHandles.single()

      backendGo.latestCallbacks.onPeersAvailable(goHandle.generation, listOf(WifiDirectPeer("CL:00:00:00:00:01", "Client")))
      backendCli.latestCallbacks.onPeersAvailable(cliHandle.generation, listOf(WifiDirectPeer("GO:00:00:00:00:01", "GO")))

      goHandle.onConnectCalled = { g, addr, _ ->
        backendGo.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }
      cliHandle.onConnectCalled = { g, addr, _ ->
        backendCli.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }

      val goJob = async { goManager.connectAndSync("CL:00:00:00:00:01") }
      runCurrent()
      backendGo.latestCallbacks.onConnectionChanged(
        goHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = true, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      // Give GO IO thread a brief moment to bind ServerSocket before Client connects.
      val boundDeadline = System.currentTimeMillis() + 3_000L
      while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < boundDeadline) {
        runCurrent()
        Thread.sleep(10)
      }
      assertEquals(port, goManager.state.value.localServerPort)

      val cliJob = async { cliManager.connectAndSync("GO:00:00:00:00:01") }
      runCurrent()
      backendCli.latestCallbacks.onConnectionChanged(
        cliHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = false, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()

      val goResult = goJob.await() as WifiDirectConnectResult.Completed
      val cliResult = cliJob.await() as WifiDirectConnectResult.Completed

      assertTrue(signerCli.deviceId in goResult.verifiedPeerDeviceIds)
      assertTrue(signerGo.deviceId in cliResult.verifiedPeerDeviceIds)
      assertEquals(1, goResult.sentMessagesCount)
      assertEquals(1, cliResult.receivedMessagesCount)
      assertTrue(repoCli.seen.containsKey(msgId))
      assertTrue(repoGo.peerRelays.contains(msgId to signerCli.deviceId))

      // Group torn down cleanly after sync!
      assertEquals(1, goHandle.removeGroupCalls)
      assertEquals(1, cliHandle.removeGroupCalls)
      assertEquals(0, goManager.state.value.activeSocketCount)

      goManager.stop()
      cliManager.stop()
      runCurrent()
    }

  @Test
  fun staleCallbacksWifiDisableRecoveryAndShutdown_handleSafelyAndIsolateFromBle() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val wifiEnabled = AtomicBoolean(true)
      val hasFeature = AtomicBoolean(false) // Device lacks Wi-Fi Direct!
      val obs = buildSysObserver(wifiEnabled = wifiEnabled, hasFeature = hasFeature)
      val backend = FakeP2pBackend()
      val signer = SoftwareEcdsaMessageSigner()
      val repo = TestRepo()
      val router = MeshRouter(repo, signer, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val manager =
        WifiDirectManager(
          identitySigner = signer,
          meshRouter = router,
          isMessageAlreadyKnown = { false },
          systemStateObserver = obs,
          backend = backend,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
        )

      // 1. Missing hardware feature pauses Wi-Fi Direct cleanly without throwing.
      assertTrue(manager.start(startDiscoveryIfReady = true))
      assertEquals(WifiDirectLifecycleState.PAUSED_UNAVAILABLE, manager.state.value.lifecycleState)
      assertEquals(WifiDirectStopReason.CAPABILITY_UNAVAILABLE, manager.state.value.lastStopReason)

      // 2. Hardware/permissions enabled -> recovers to READY cleanly.
      hasFeature.set(true)
      obs.refresh()
      runCurrent()
      assertEquals(WifiDirectLifecycleState.READY, manager.state.value.lifecycleState)
      val h1 = backend.openedHandles.single()

      // 3. Wi-Fi OFF pauses manager cleanly; Wi-Fi ON recovers cleanly.
      wifiEnabled.set(false)
      obs.refresh()
      runCurrent()
      assertEquals(WifiDirectLifecycleState.PAUSED_UNAVAILABLE, manager.state.value.lifecycleState)
      assertEquals(WifiDirectStopReason.WIFI_DISABLED, manager.state.value.lastStopReason)

      wifiEnabled.set(true)
      obs.refresh()
      runCurrent()
      assertEquals(WifiDirectLifecycleState.READY, manager.state.value.lifecycleState)

      // 4. Stale callbacks from old generation rejected cleanly after stop/restart and shutdown.
      val oldGen = h1.generation
      manager.stop()
      assertTrue(manager.start(startDiscoveryIfReady = false))
      backend.latestCallbacks.onPeersAvailable(oldGen, listOf(WifiDirectPeer("STALE:AA", "Stale")))
      assertTrue(manager.state.value.discoveredPeers.isEmpty())

      manager.shutdown()
      assertEquals(WifiDirectLifecycleState.SHUT_DOWN, manager.state.value.lifecycleState)
      assertFalse(manager.start(startDiscoveryIfReady = true))
      assertTrue(manager.connectAndSync("02:11:22:33:44:55") is WifiDirectConnectResult.Failed)
      runCurrent()
    }

  @Test
  fun autonomousIncomingGroupAndClientRetry_succeedAfterPriorConnectAndSync() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val port = findFreePort()
      val obsGo = buildSysObserver()
      val obsCli = buildSysObserver()
      val backendGo = FakeP2pBackend()
      val backendCli = FakeP2pBackend()

      val signerGo = SoftwareEcdsaMessageSigner()
      val signerCli = SoftwareEcdsaMessageSigner()
      val repoGo = TestRepo()
      val repoCli = TestRepo()
      val routerGo = MeshRouter(repoGo, signerGo, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      val routerCli = MeshRouter(repoCli, signerCli, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      // Socket factory that fails the first 2 client connect attempts with ConnectException
      // to exercise transient GO bind-race retries cleanly.
      val realFactory = JavaNetWifiDirectSocketFactory()
      val remainingConnectRefusals = AtomicInteger(2)
      val flakyClientFactory =
        object : WifiDirectSocketFactory {
          override fun openServerSocket(
            port: Int,
            backlog: Int,
            bindAddress: InetAddress?,
          ): WifiDirectServerSocketHandle = realFactory.openServerSocket(port, backlog, bindAddress)

          override fun connectClientSocket(
            host: InetAddress,
            port: Int,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
          ): WifiDirectSocketHandle {
            if (remainingConnectRefusals.getAndDecrement() > 0) {
              throw ConnectException("Simulated transient GO bind delay")
            }
            return realFactory.connectClientSocket(host, port, connectTimeoutMs, readTimeoutMs)
          }
        }

      val goManager =
        WifiDirectManager(
          identitySigner = signerGo,
          meshRouter = routerGo,
          isMessageAlreadyKnown = { repoGo.isDuplicateMessage(it) },
          systemStateObserver = obsGo,
          backend = backendGo,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          serverPort = port,
          groupFormationTimeoutMs = 5_000L,
        )
      val cliManager =
        WifiDirectManager(
          identitySigner = signerCli,
          meshRouter = routerCli,
          isMessageAlreadyKnown = { repoCli.isDuplicateMessage(it) },
          systemStateObserver = obsCli,
          backend = backendCli,
          socketFactory = flakyClientFactory,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          serverPort = port,
          groupFormationTimeoutMs = 5_000L,
          clientConnectRetryDelayMs = 20L,
          clientConnectRetryMaxAttempts = 4,
        )

      assertTrue(goManager.start(startDiscoveryIfReady = false))
      assertTrue(cliManager.start(startDiscoveryIfReady = false))
      val goHandle = backendGo.openedHandles.single()
      val cliHandle = backendCli.openedHandles.single()
      backendGo.latestCallbacks.onPeersAvailable(goHandle.generation, listOf(WifiDirectPeer("CL:11", "Client")))
      backendCli.latestCallbacks.onPeersAvailable(cliHandle.generation, listOf(WifiDirectPeer("GO:11", "GO")))
      goHandle.onConnectCalled = { g, addr, _ ->
        backendGo.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }
      cliHandle.onConnectCalled = { g, addr, _ ->
        backendCli.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }

      // Cycle 1: explicit connectAndSync succeeds even with 2 transient ConnectExceptions on Client.
      val goJob1 = async { goManager.connectAndSync("CL:11") }
      runCurrent()
      backendGo.latestCallbacks.onConnectionChanged(
        goHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = true, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val deadline1 = System.currentTimeMillis() + 3_000L
      while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < deadline1) {
        runCurrent()
        Thread.sleep(10)
      }
      val cliJob1 = async { cliManager.connectAndSync("GO:11") }
      runCurrent()
      backendCli.latestCallbacks.onConnectionChanged(
        cliHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = false, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      assertTrue(goJob1.await() is WifiDirectConnectResult.Completed)
      assertTrue(cliJob1.await() is WifiDirectConnectResult.Completed)

      // Cycle 2: enqueue a new SOS on GO and trigger AUTONOMOUS incoming onConnectionChanged
      // without calling connectAndSync (verifying deferred & transportJob cleanup).
      val gen = UuidV7Generator()
      val msgId = gen.nextId()
      val reqId = gen.nextId()
      val req =
        EmergencyRequest(
          id = reqId,
          category = EmergencyCategory.MEDICAL,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 2,
          locationNote = "North Tent",
          details = "Autonomous incoming Wi-Fi Direct group sync",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = clock.get(),
          updatedAtEpochMs = clock.get(),
          originDeviceId = signerGo.deviceId,
          meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
        )
      val env =
        EnvelopeSecurityProcessor().createSignedEnvelope(
          messageId = msgId,
          correlationRequestId = reqId,
          senderRole = UserRole.CITIZEN,
          messageType = MessageType.SOS_ALERT,
          priority = MessagePriority.CRITICAL,
          originCreatedAtEpochMs = clock.get(),
          initialTtlSeconds = 3_600L,
          maxHops = 5,
          sequenceNumber = 1L,
          payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
          signer = signerGo,
        )
      repoGo.requests[reqId] = req
      repoGo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock.get(), clock.get(), OutboxState.PENDING))

      backendGo.latestCallbacks.onConnectionChanged(
        goHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = true, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val deadline2 = System.currentTimeMillis() + 3_000L
      while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < deadline2) {
        runCurrent()
        Thread.sleep(10)
      }
      assertEquals(port, goManager.state.value.localServerPort)

      backendCli.latestCallbacks.onConnectionChanged(
        cliHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = false, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val syncDeadline = System.currentTimeMillis() + 3_000L
      while (!repoCli.seen.containsKey(msgId) && System.currentTimeMillis() < syncDeadline) {
        runCurrent()
        Thread.sleep(10)
      }
      assertTrue(repoCli.seen.containsKey(msgId))

      goManager.stop()
      cliManager.stop()
      runCurrent()
    }

  @Test
  fun autoConnectDiscoveredPeers_triggersExchangeWithoutManualConnectAndStopDoesNotPenalize() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val port = findFreePort()
      val obsGo = buildSysObserver()
      val obsCli = buildSysObserver()
      val backendGo = FakeP2pBackend()
      val backendCli = FakeP2pBackend()

      val signerGo = SoftwareEcdsaMessageSigner()
      val signerCli = SoftwareEcdsaMessageSigner()
      val repoGo = TestRepo()
      val repoCli = TestRepo()
      val routerGo = MeshRouter(repoGo, signerGo, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      val routerCli = MeshRouter(repoCli, signerCli, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val gen = UuidV7Generator()
      val msgId = gen.nextId()
      val reqId = gen.nextId()
      val req =
        EmergencyRequest(
          id = reqId,
          category = EmergencyCategory.RESCUE,
          severity = EmergencySeverity.HIGH,
          affectedPeople = 3,
          locationNote = "Bridge",
          details = "Auto-connect sync payload",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = clock.get(),
          updatedAtEpochMs = clock.get(),
          originDeviceId = signerGo.deviceId,
          meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
        )
      val env =
        EnvelopeSecurityProcessor().createSignedEnvelope(
          messageId = msgId,
          correlationRequestId = reqId,
          senderRole = UserRole.CITIZEN,
          messageType = MessageType.EMERGENCY_REQUEST,
          priority = MessagePriority.HIGH,
          originCreatedAtEpochMs = clock.get(),
          initialTtlSeconds = 3_600L,
          maxHops = 5,
          sequenceNumber = 1L,
          payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
          signer = signerGo,
        )
      repoGo.requests[reqId] = req
      repoGo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock.get(), clock.get(), OutboxState.PENDING))

      val goManager =
        WifiDirectManager(
          identitySigner = signerGo,
          meshRouter = routerGo,
          isMessageAlreadyKnown = { repoGo.isDuplicateMessage(it) },
          systemStateObserver = obsGo,
          backend = backendGo,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          autoConnectDiscoveredPeers = true,
          autoConnectPollIntervalMs = 50L,
          clockMs = { clock.get() },
          serverPort = port,
          groupFormationTimeoutMs = 5_000L,
        )
      val cliManager =
        WifiDirectManager(
          identitySigner = signerCli,
          meshRouter = routerCli,
          isMessageAlreadyKnown = { repoCli.isDuplicateMessage(it) },
          systemStateObserver = obsCli,
          backend = backendCli,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          serverPort = port,
          groupFormationTimeoutMs = 5_000L,
        )

      assertTrue(goManager.start(startDiscoveryIfReady = false))
      assertTrue(cliManager.start(startDiscoveryIfReady = false))
      val goHandle = backendGo.openedHandles.single()
      val cliHandle = backendCli.openedHandles.single()

      val peerAddress = "CC:DD:EE:FF:00:01"
      goHandle.onConnectCalled = { g, addr, _ ->
        backendGo.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }
      // Feed discovered peer without calling connectAndSync() manually.
      backendGo.latestCallbacks.onPeersAvailable(goHandle.generation, listOf(WifiDirectPeer(peerAddress, "AutoPeer")))
      advanceTimeBy(60L)
      runCurrent()
      assertEquals(WifiDirectLifecycleState.CONNECTING, goManager.state.value.lifecycleState)
      assertEquals(peerAddress, goManager.state.value.activePeerAddress)

      // Complete GO/Client group formation -> autonomous client joins -> sync runs cleanly.
      backendGo.latestCallbacks.onConnectionChanged(
        goHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = true, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val waitBind = System.currentTimeMillis() + 3_000L
      while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < waitBind) {
        runCurrent()
        Thread.sleep(10)
      }
      backendCli.latestCallbacks.onConnectionChanged(
        cliHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = false, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val waitSync = System.currentTimeMillis() + 3_000L
      while (!repoCli.seen.containsKey(msgId) && System.currentTimeMillis() < waitSync) {
        runCurrent()
        Thread.sleep(10)
      }
      assertTrue(repoCli.seen.containsKey(msgId))
      assertEquals(0, goManager.state.value.totalFailedAttempts)

      goManager.stop()
      cliManager.stop()
      runCurrent()
    }

  @Test
  fun stopDuringActiveTransfer_closesSocketsCleanlyWithoutPenalizingPeer() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val port = findFreePort()
      val obsGo = buildSysObserver()
      val backendGo = FakeP2pBackend()
      val signerGo = SoftwareEcdsaMessageSigner()
      val repoGo = TestRepo()
      val routerGo = MeshRouter(repoGo, signerGo, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val goManager =
        WifiDirectManager(
          identitySigner = signerGo,
          meshRouter = routerGo,
          isMessageAlreadyKnown = { false },
          systemStateObserver = obsGo,
          backend = backendGo,
          coroutineScope = this,
          ioDispatcher = Dispatchers.IO,
          clockMs = { clock.get() },
          serverPort = port,
          groupFormationTimeoutMs = 5_000L,
        )
      assertTrue(goManager.start(startDiscoveryIfReady = false))
      val goHandle = backendGo.openedHandles.single()
      val peerAddr = "DD:EE:FF:00:11:22"
      backendGo.latestCallbacks.onPeersAvailable(goHandle.generation, listOf(WifiDirectPeer(peerAddr, "PeerStop")))
      goHandle.onConnectCalled = { g, addr, _ ->
        backendGo.latestCallbacks.onConnectInitiated(g, addr, true, null)
        true
      }

      val job = async { goManager.connectAndSync(peerAddr) }
      runCurrent()
      backendGo.latestCallbacks.onConnectionChanged(
        goHandle.generation,
        WifiDirectGroupInfo(groupFormed = true, isGroupOwner = true, groupOwnerAddress = InetAddress.getLoopbackAddress()),
      )
      runCurrent()
      val deadline = System.currentTimeMillis() + 3_000L
      while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < deadline) {
        runCurrent()
        Thread.sleep(10)
      }
      assertEquals(port, goManager.state.value.localServerPort)

      // Stop mid-accept/transfer: ServerSocket must close cleanly without incrementing failedAttempts or cooldown!
      goManager.stop()
      runCurrent()
      val res = job.await() as WifiDirectConnectResult.Failed
      assertEquals(WifiDirectStopReason.USER_STOP, res.reason)
      assertEquals(0, goManager.state.value.totalFailedAttempts)
      assertNull(goManager.state.value.localServerPort)
      assertEquals(0, goManager.getPeer(peerAddr)!!.retryCount)
      assertFalse(goManager.getPeer(peerAddr)!!.isInCooldown(clock.get()))
    }

  @Test
  fun requestSyncNow_duringColdStartReplaysWhenManagerStartsAndSkipsDuplicateDiscovery() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_000L)
      val backend = FakeP2pBackend()
      val observer = buildSysObserver()
      val repo = TestRepo()
      val manager =
        WifiDirectManager(
          identitySigner = SoftwareEcdsaMessageSigner(),
          meshRouter = MeshRouter(repo, SoftwareEcdsaMessageSigner()),
          isMessageAlreadyKnown = { false },
          systemStateObserver = observer,
          backend = backend,
          coroutineScope = this,
          autoConnectDiscoveredPeers = true,
          autoConnectPollIntervalMs = 60_000L,
          clockMs = { clock.get() },
          ioDispatcher = StandardTestDispatcher(testScheduler),
        )

      // Cold-start sync request BEFORE start() must be queued and replayed once READY.
      manager.requestSyncNow()
      assertTrue(manager.start(startDiscoveryIfReady = false))
      runCurrent()

      assertEquals(1, backend.openedHandles.size)
      assertEquals(1, backend.openedHandles.single().discoverCalls)

      // Idempotent second start() must NOT duplicate discovery calls or channels.
      assertTrue(manager.start(startDiscoveryIfReady = true))
      runCurrent()
      assertEquals(1, backend.openedHandles.size)
      assertEquals(1, backend.openedHandles.single().discoverCalls)

      manager.shutdown()
      runCurrent()
    }

  private class TestRepo : MeshQueueRepository {
    val outbox = Collections.synchronizedMap(LinkedHashMap<String, MeshOutboxRecord>())
    val seen = Collections.synchronizedMap(LinkedHashMap<String, SeenMessageRecord>())
    val requests = Collections.synchronizedMap(LinkedHashMap<String, EmergencyRequest>())
    val peerRelays = Collections.synchronizedSet(LinkedHashSet<Pair<String, String>>())
    private val outboxFlow = MutableStateFlow<List<MeshOutboxRecord>>(emptyList())

    override suspend fun enqueueMessage(record: MeshOutboxRecord): Result<Unit> {
      outbox[record.messageId] = record
      outboxFlow.value = outbox.values.toList()
      return Result.success(Unit)
    }

    override suspend fun getMessagesByPriority(nowEpochMs: Long, limit: Int): List<MeshOutboxRecord> =
      outbox.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }.take(limit)

    override suspend fun getAllActiveMessages(): List<MeshOutboxRecord> =
      outbox.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }

    override fun observeActiveMessages(): Flow<List<MeshOutboxRecord>> = outboxFlow
    override suspend fun isDuplicateMessage(messageId: String): Boolean = seen.containsKey(messageId)
    override suspend fun recordSeenMessage(record: SeenMessageRecord): Boolean =
      if (seen.containsKey(record.messageId)) false else {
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
      if (forwardRecord != null) outbox[forwardRecord.messageId] = forwardRecord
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
      return Result.success(Unit)
    }

    override suspend fun hasRelayedToPeer(messageId: String, peerDeviceId: String): Boolean =
      peerRelays.contains(messageId to peerDeviceId)

    override suspend fun scheduleRetry(messageId: String, retryCount: Int, nextAttemptAtEpochMs: Long): Result<Unit> =
      Result.success(Unit)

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
}
