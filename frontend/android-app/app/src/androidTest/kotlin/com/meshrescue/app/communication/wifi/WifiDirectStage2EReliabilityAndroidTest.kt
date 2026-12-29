package com.meshrescue.app.communication.wifi

import android.Manifest
import android.content.Context
import android.content.pm.FeatureInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WifiDirectStage2EReliabilityAndroidTest {

  private class InMemoryTestRepo : MeshQueueRepository {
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
      if (seen.containsKey(record.messageId)) false else { seen[record.messageId] = record; true }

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

  @Test
  fun manifestAndPermissionPolicy_declareOptionalWifiDirectFeatureAndApi24To36Rules() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val pm = context.packageManager

    @Suppress("DEPRECATION")
    val pkgInfo =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(
          context.packageName,
          PackageManager.PackageInfoFlags.of(
            (PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS).toLong(),
          ),
        )
      } else {
        pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS)
      }

    val p2pFeature = pkgInfo.reqFeatures?.firstOrNull { it.name == PackageManager.FEATURE_WIFI_DIRECT }
    assertNotNull("FEATURE_WIFI_DIRECT must be declared in AndroidManifest", p2pFeature)
    assertFalse("FEATURE_WIFI_DIRECT must have required=false", (p2pFeature!!.flags and FeatureInfo.FLAG_REQUIRED) != 0)

    val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
    assertTrue(Manifest.permission.ACCESS_WIFI_STATE in perms)
    assertTrue(Manifest.permission.CHANGE_WIFI_STATE in perms)
    assertTrue(Manifest.permission.INTERNET in perms)
    assertTrue(Manifest.permission.NEARBY_WIFI_DEVICES in perms)

    assertTrue(WifiDirectPermissionPolicy.requiresLocationMode(30))
    assertFalse(WifiDirectPermissionPolicy.requiresLocationMode(33))
  }

  @Test
  fun systemStateObserver_startRefreshStopIsSafeOnAndroidRuntime() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val permChecker = WifiDirectPermissionChecker(context)
    val capChecker = WifiDirectCapabilityChecker(context, permChecker)
    val observer = AndroidWifiDirectSystemStateObserver(context, permChecker, capChecker)

    observer.start()
    try {
      val state = observer.refresh()
      assertEquals(Build.VERSION.SDK_INT, state.permissionStatus.sdkInt)
    } finally {
      observer.stop()
      observer.stop()
    }
  }

  @Test
  fun wifiDirectManager_handlesGroupFormationSocketTransferAndFailureRecovery() =
    runBlocking {
      val clock = AtomicLong(1_735_400_000_000L)
      val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
      val wifiEnabled = AtomicBoolean(true)
      fun makeObs(): WifiDirectSystemStateObserver =
        WifiDirectSystemStateObserver(
          object : WifiDirectSystemStateSource {
            override fun readSystemState(p2pEnabledHint: Boolean?) =
              WifiDirectSystemState(
                permissionStatus = WifiDirectPermissionPolicy.evaluate(34, wifiEnabled.get(), true) { true },
                capabilityStatus =
                  WifiDirectCapabilityPolicy.evaluate(
                    WifiDirectHardwareSnapshot(
                      hasWifiDirectFeature = true,
                      hasWifiP2pManager = true,
                      isWifiEnabled = wifiEnabled.get(),
                      isP2pEnabledInSystem = wifiEnabled.get(),
                    ),
                  ),
              )
          },
        )

      val goObs = makeObs()
      val cliObs = makeObs()
      val goCallbacks = AtomicReferenceCompat<WifiDirectBackendCallbacks>()
      val cliCallbacks = AtomicReferenceCompat<WifiDirectBackendCallbacks>()
      val failConnectOnce = AtomicBoolean(true)

      fun makeBackend(ref: AtomicReferenceCompat<WifiDirectBackendCallbacks>, failFirst: Boolean): WifiDirectBackend =
        object : WifiDirectBackend {
          override fun openChannel(generation: Long, callbacks: WifiDirectBackendCallbacks): WifiDirectHandle {
            ref.set(callbacks)
            return object : WifiDirectHandle {
              override fun discoverPeers(generation: Long) = true
              override fun stopPeerDiscovery(generation: Long) {}
              override fun requestPeers(generation: Long) {}
              override fun connect(generation: Long, peerAddress: String, groupOwnerIntent: Int): Boolean {
                if (failFirst && failConnectOnce.getAndSet(false)) {
                  callbacks.onConnectInitiated(generation, peerAddress, false, 2)
                } else {
                  callbacks.onConnectInitiated(generation, peerAddress, true, null)
                }
                return true
              }

              override fun cancelConnect(generation: Long) {}
              override fun requestConnectionInfo(generation: Long) {}
              override fun removeGroup(generation: Long) {}
              override fun close() {}
            }
          }
        }

      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val goSigner = SoftwareEcdsaMessageSigner()
      val cliSigner = SoftwareEcdsaMessageSigner()
      val goRepo = InMemoryTestRepo()
      val cliRepo = InMemoryTestRepo()
      val goRouter = MeshRouter(goRepo, goSigner, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      val cliRouter = MeshRouter(cliRepo, cliSigner, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })

      val gen = UuidV7Generator()
      val msgId = gen.nextId()
      val reqId = gen.nextId()
      val req =
        EmergencyRequest(
          id = reqId,
          category = EmergencyCategory.MEDICAL,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 1,
          locationNote = "Gate 3",
          details = "Wi-Fi Direct instrumentation delivery",
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = clock.get(),
          updatedAtEpochMs = clock.get(),
          originDeviceId = goSigner.deviceId,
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
          signer = goSigner,
        )
      goRepo.requests[reqId] = req
      goRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock.get(), clock.get(), OutboxState.PENDING))

      val goManager =
        WifiDirectManager(
          identitySigner = goSigner,
          meshRouter = goRouter,
          isMessageAlreadyKnown = { goRepo.isDuplicateMessage(it) },
          systemStateObserver = goObs,
          backend = makeBackend(goCallbacks, failFirst = false),
          coroutineScope = scope,
          clockMs = { clock.get() },
          serverPort = port,
        )
      val cliManager =
        WifiDirectManager(
          identitySigner = cliSigner,
          meshRouter = cliRouter,
          isMessageAlreadyKnown = { cliRepo.isDuplicateMessage(it) },
          systemStateObserver = cliObs,
          backend = makeBackend(cliCallbacks, failFirst = true),
          coroutineScope = scope,
          clockMs = { clock.get() },
          serverPort = port,
        )

      try {
        assertTrue(goManager.start(startDiscoveryIfReady = true))
        assertTrue(cliManager.start(startDiscoveryIfReady = true))
        goCallbacks.get()!!.onPeersAvailable(goManager.state.value.channelGeneration, listOf(WifiDirectPeer("CL:01", "Cli")))
        cliCallbacks.get()!!.onPeersAvailable(cliManager.state.value.channelGeneration, listOf(WifiDirectPeer("GO:01", "Go")))

        // Failure & cooldown on initial connect rejection.
        val firstAttempt = cliManager.connectAndSync("GO:01")
        assertTrue(firstAttempt is WifiDirectConnectResult.Failed)
        assertEquals(1, cliManager.getPeer("GO:01")!!.retryCount)

        // Advance past cooldown and complete group formation + TCP transfer.
        clock.addAndGet(10_000L)
        val goJob = async(Dispatchers.Default) { goManager.connectAndSync("CL:01") }
        delay(50)
        goCallbacks.get()!!.onConnectionChanged(
          goManager.state.value.channelGeneration,
          WifiDirectGroupInfo(true, true, InetAddress.getLoopbackAddress()),
        )
        val bindDeadline = System.currentTimeMillis() + 3_000L
        while (goManager.state.value.localServerPort == null && System.currentTimeMillis() < bindDeadline) {
          delay(20)
        }

        val cliJob = async(Dispatchers.Default) { cliManager.connectAndSync("GO:01") }
        delay(50)
        cliCallbacks.get()!!.onConnectionChanged(
          cliManager.state.value.channelGeneration,
          WifiDirectGroupInfo(true, false, InetAddress.getLoopbackAddress()),
        )

        val goRes = goJob.await() as WifiDirectConnectResult.Completed
        val cliRes = cliJob.await() as WifiDirectConnectResult.Completed
        assertEquals(1, goRes.sentMessagesCount)
        assertEquals(1, cliRes.receivedMessagesCount)
        assertTrue(cliRepo.seen.containsKey(msgId))

        // Wi-Fi disable pauses and re-enable recovers cleanly.
        wifiEnabled.set(false)
        goObs.refresh()
        delay(50)
        assertEquals(WifiDirectLifecycleState.PAUSED_UNAVAILABLE, goManager.state.value.lifecycleState)
        wifiEnabled.set(true)
        goObs.refresh()
        delay(50)
        assertEquals(WifiDirectLifecycleState.READY, goManager.state.value.lifecycleState)
      } finally {
        goManager.shutdown()
        cliManager.shutdown()
        scope.cancel()
      }
    }

  private class AtomicReferenceCompat<T> {
    @Volatile
    private var value: T? = null
    fun set(v: T) { value = v }
    fun get(): T? = value
  }
}
