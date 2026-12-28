package com.meshrescue.app.communication.bluetooth

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import com.meshrescue.app.communication.discovery.MeshPeer
import com.meshrescue.app.communication.discovery.PeerDiscoveryManager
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
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
class BleConnectionManagerTest {

  private fun readySystemState(
    bluetoothEnabled: Boolean = true,
    canConnect: Boolean = true,
    canScan: Boolean = true,
    canAdvertise: Boolean = true,
    gattServerState: GattServerSupportState = GattServerSupportState.SUPPORTED,
  ): BleSystemState =
    BleSystemState(
      adapterState = if (bluetoothEnabled) BleAdapterState.ON else BleAdapterState.OFF,
      permissionStatus =
        BlePermissionPolicy.evaluate(
          sdkInt = 34,
          isBluetoothEnabled = bluetoothEnabled,
          isLocationEnabled = true,
          isPermissionGranted = { perm ->
            when (perm) {
              Manifest.permission.BLUETOOTH_CONNECT -> canConnect
              Manifest.permission.BLUETOOTH_SCAN -> canScan
              Manifest.permission.BLUETOOTH_ADVERTISE -> canAdvertise
              else -> true
            }
          },
        ),
      capabilityStatus =
        BleCapabilityPolicy.evaluate(
          BleHardwareSnapshot(
            hasBleFeature = true,
            hasBluetoothAdapter = true,
            isBluetoothEnabled = bluetoothEnabled,
            hasLeScanner = bluetoothEnabled,
            hasLeAdvertiser = bluetoothEnabled,
            isMultipleAdvertisementSupported = true,
            gattServerSupportState = gattServerState,
          ),
        ),
    )

  private fun makeHints(
    tag: Int = 100,
    hasCritical: Boolean = false,
    isVerifiedResponder: Boolean = false,
  ): BleAdvertisementPayload =
    BleAdvertisementPayload(
      protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
      hasCritical = hasCritical,
      hasPendingRelay = true,
      isVerifiedResponder = isVerifiedResponder,
      hasInternetGateway = false,
      inventoryDigest32 = 0x11223344,
      ephemeralNodeTag = tag,
      wifiDirectReady = false,
      powerTier = BleAdPowerTier.ACTIVE_RELAY,
      queueCountBucket = 1,
    )

  private suspend fun enqueueEmergency(
    repo: InMemoryRepo,
    signer: SoftwareEcdsaMessageSigner,
    wallMs: Long,
    details: String = "Emergency test payload",
  ): Pair<String, String> {
    val gen = UuidV7Generator()
    val msgId = gen.nextId()
    val reqId = gen.nextId()
    val req =
      EmergencyRequest(
        id = reqId,
        category = EmergencyCategory.MEDICAL,
        severity = EmergencySeverity.CRITICAL,
        affectedPeople = 1,
        locationNote = "Sector 7",
        details = details,
        status = EmergencyStatus.SAVED_LOCALLY,
        createdAtEpochMs = wallMs,
        updatedAtEpochMs = wallMs,
        originDeviceId = signer.deviceId,
        meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
      )
    val env =
      EnvelopeSecurityProcessor().createSignedEnvelope(
        messageId = msgId,
        correlationRequestId = reqId,
        senderRole = UserRole.CITIZEN,
        messageType = MessageType.SOS_ALERT,
        priority = MessagePriority.CRITICAL,
        originCreatedAtEpochMs = wallMs,
        initialTtlSeconds = 3_600L,
        maxHops = 5,
        sequenceNumber = 1L,
        payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
        signer = signer,
      )
    repo.requests[reqId] = req
    repo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, wallMs, wallMs, OutboxState.PENDING))
    return msgId to reqId
  }

  private class InMemoryRepo : MeshQueueRepository {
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
      outbox.values
        .filter { it.state == OutboxState.PENDING || it.state == OutboxState.RELAYED }
        .sortedWith(compareBy<MeshOutboxRecord> { it.priority.rank }.thenBy { it.createdAtEpochMs })
        .take(limit)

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
    ): Result<Unit> = Result.success(Unit)

    override suspend fun markMessageRelayedToPeer(
      messageId: String,
      peerDeviceId: String,
      correlationRequestId: String,
      updateEmergencyToRelayed: Boolean,
      nowEpochMs: Long,
    ): Result<Unit> {
      peerRelays.add(messageId to peerDeviceId)
      outbox[messageId]?.let { rec -> outbox[messageId] = rec.copy(state = OutboxState.RELAYED) }
      return Result.success(Unit)
    }

    override suspend fun hasRelayedToPeer(messageId: String, peerDeviceId: String): Boolean =
      peerRelays.contains(messageId to peerDeviceId)

    override suspend fun scheduleRetry(
      messageId: String,
      retryCount: Int,
      nextAttemptAtEpochMs: Long,
    ): Result<Unit> = Result.success(Unit)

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

  /**
   * Simulates a physical BLE Server endpoint hosting `BleGattServer` (or a remote peer's GATT
   * server) bridged to a local `BleGattClient` handle so real `BleGattSession` handshakes and
   * emergency message transfers run end-to-end.
   */
  private class BridgedServerHandle(
    private val scope: CoroutineScope,
    val id: Int = 1,
    val onOpenNotify: ((BridgedServerHandle, Any, BleCharacteristicRole, Boolean, ByteArray, BleGattServerBackendCallbacks) -> Boolean)? = null,
  ) : BleGattServerHandle {
    lateinit var callbacks: BleGattServerBackendCallbacks
    val connectedTokens = Collections.synchronizedMap(LinkedHashMap<Any, String>())
    val cancelledTokens = CopyOnWriteArrayList<Any>()
    val clientSinks = Collections.synchronizedMap(LinkedHashMap<Any, (BleCharacteristicRole, ByteArray) -> Unit>())
    val closeCount = AtomicInteger(0)
    val sentResponses = CopyOnWriteArrayList<Pair<Int, Int>>()

    override fun addPrimaryMeshRescueService(): Boolean {
      scope.launch {
        callbacks.onServiceAdded(
          this@BridgedServerHandle,
          BluetoothGatt.GATT_SUCCESS,
          BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
        )
      }
      return true
    }

    override fun sendResponse(
      deviceToken: Any,
      requestId: Int,
      status: Int,
      offset: Int,
      value: ByteArray?,
    ): Boolean {
      sentResponses.add(requestId to status)
      return true
    }

    override fun notifyCharacteristicChanged(
      deviceToken: Any,
      role: BleCharacteristicRole,
      confirm: Boolean,
      value: ByteArray,
    ): Boolean {
      val overrideResult = onOpenNotify?.invoke(this, deviceToken, role, confirm, value.copyOf(), callbacks)
      if (overrideResult != null) return overrideResult
      val addr = connectedTokens[deviceToken] ?: return false
      val delivered = value.copyOf()
      scope.launch {
        clientSinks[deviceToken]?.invoke(role, delivered)
        callbacks.onNotificationSent(this@BridgedServerHandle, deviceToken, addr, BluetoothGatt.GATT_SUCCESS)
      }
      return true
    }

    override fun cancelConnection(deviceToken: Any) {
      cancelledTokens.add(deviceToken)
      val addr = connectedTokens.remove(deviceToken)
      clientSinks.remove(deviceToken)
      if (addr != null) {
        scope.launch {
          callbacks.onConnectionStateChange(
            this@BridgedServerHandle,
            deviceToken,
            addr,
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_DISCONNECTED,
          )
        }
      }
    }

    override fun clearServicesAndClose() {
      closeCount.incrementAndGet()
      connectedTokens.clear()
      clientSinks.clear()
    }
  }

  private class BridgedClientBackend(
    private val scope: CoroutineScope,
    private val serverHandleForPeer: (peerAddress: String) -> BridgedServerHandle?,
    private val clientAddressForPeer: (peerAddress: String) -> String = { "LC:00:00:00:00:01" },
    private val failPeers: Set<String> = emptySet(),
    private val failDiscoverPeers: Set<String> = emptySet(),
    private val negotiatedMtu: Int = 247,
    private val onConnectOpened: ((peerAddress: String, handle: BridgedClientHandle) -> Unit)? = null,
    private val allowAutoConnect: Boolean = true,
  ) : BleGattClientBackend {
    val connectAttempts = CopyOnWriteArrayList<String>()
    val openedHandles = CopyOnWriteArrayList<BridgedClientHandle>()

    override fun connect(
      peerAddress: String,
      callbacks: BleGattClientBackendCallbacks,
    ): BleGattClientHandle? {
      connectAttempts.add(peerAddress)
      if (peerAddress in failPeers) {
        return null
      }
      val remoteServer = serverHandleForPeer(peerAddress)
      val clientToken = "cli-token-$peerAddress-${connectAttempts.size}"
      val clientAddr = clientAddressForPeer(peerAddress)
      val handle =
        BridgedClientHandle(
          scope = scope,
          peerAddress = peerAddress,
          clientToken = clientToken,
          clientAddress = clientAddr,
          callbacks = callbacks,
          remoteServer = remoteServer,
          failDiscovery = peerAddress in failDiscoverPeers,
          negotiatedMtu = negotiatedMtu,
        )
      openedHandles.add(handle)
      if (remoteServer != null) {
        remoteServer.connectedTokens[clientToken] = clientAddr
        remoteServer.clientSinks[clientToken] = { role, bytes ->
          callbacks.onCharacteristicChanged(handle, BleGattProfile.uuidForCharacteristicRole(role), bytes)
        }
      }
      onConnectOpened?.invoke(peerAddress, handle)
      if (allowAutoConnect) {
        scope.launch {
          if (remoteServer != null) {
            remoteServer.callbacks.onConnectionStateChange(
              remoteServer,
              clientToken,
              clientAddr,
              BluetoothGatt.GATT_SUCCESS,
              BluetoothProfile.STATE_CONNECTED,
            )
          }
          callbacks.onConnectionStateChange(handle, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        }
      }
      return handle
    }
  }

  private class BridgedClientHandle(
    private val scope: CoroutineScope,
    val peerAddress: String,
    val clientToken: String,
    val clientAddress: String,
    val callbacks: BleGattClientBackendCallbacks,
    val remoteServer: BridgedServerHandle?,
    private val failDiscovery: Boolean = false,
    private val negotiatedMtu: Int = 247,
  ) : BleGattClientHandle {
    val closedCount = AtomicInteger(0)
    private var writeReqSeq = 1

    override fun discoverServices(): Boolean {
      scope.launch {
        callbacks.onServicesDiscovered(
          this@BridgedClientHandle,
          if (failDiscovery) BluetoothGatt.GATT_FAILURE else BluetoothGatt.GATT_SUCCESS,
        )
      }
      return true
    }

    override fun requestMtu(mtu: Int): Boolean {
      scope.launch {
        remoteServer?.callbacks?.onMtuChanged(remoteServer, clientToken, clientAddress, negotiatedMtu)
        callbacks.onMtuChanged(this@BridgedClientHandle, negotiatedMtu, BluetoothGatt.GATT_SUCCESS)
      }
      return true
    }

    override fun validateMeshRescueServiceContract(): BleGattServiceValidationResult =
      BleGattServiceValidationResult(isValid = true)

    override fun cccdValueForSubscription(role: BleCharacteristicRole): ByteArray =
      when (role) {
        BleCharacteristicRole.DATA_TX -> byteArrayOf(0x01, 0x00)
        else -> byteArrayOf(0x02, 0x00)
      }

    override fun enableNotificationAndWriteCccd(
      role: BleCharacteristicRole,
      cccdValue: ByteArray,
    ): Boolean {
      val charUuid = BleGattProfile.uuidForCharacteristicRole(role)
      scope.launch {
        remoteServer?.callbacks?.onDescriptorWriteRequest(
          handle = remoteServer,
          deviceToken = clientToken,
          deviceAddress = clientAddress,
          requestId = writeReqSeq++,
          serviceUuid = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
          characteristicUuid = charUuid,
          descriptorUuid = BleGattProfile.CCCD_UUID,
          preparedWrite = false,
          responseNeeded = true,
          offset = 0,
          value = cccdValue.copyOf(),
        )
        callbacks.onDescriptorWrite(
          this@BridgedClientHandle,
          charUuid,
          BleGattProfile.CCCD_UUID,
          BluetoothGatt.GATT_SUCCESS,
        )
      }
      return true
    }

    override fun readCharacteristic(role: BleCharacteristicRole): Boolean = true

    override fun writeCharacteristic(
      role: BleCharacteristicRole,
      value: ByteArray,
    ): Boolean {
      val charUuid = BleGattProfile.uuidForCharacteristicRole(role)
      val payload = value.copyOf()
      scope.launch {
        remoteServer?.callbacks?.onCharacteristicWriteRequest(
          handle = remoteServer,
          deviceToken = clientToken,
          deviceAddress = clientAddress,
          requestId = writeReqSeq++,
          serviceUuid = BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
          characteristicUuid = charUuid,
          preparedWrite = false,
          responseNeeded = true,
          offset = 0,
          value = payload,
        )
        callbacks.onCharacteristicWrite(this@BridgedClientHandle, charUuid, BluetoothGatt.GATT_SUCCESS)
      }
      return true
    }

    override fun disconnectAndClose() {
      if (closedCount.incrementAndGet() == 1 && remoteServer != null) {
        val addr = remoteServer.connectedTokens.remove(clientToken)
        remoteServer.clientSinks.remove(clientToken)
        if (addr != null) {
          scope.launch {
            remoteServer.callbacks.onConnectionStateChange(
              remoteServer,
              clientToken,
              addr,
              BluetoothGatt.GATT_SUCCESS,
              BluetoothProfile.STATE_DISCONNECTED,
            )
          }
        }
      }
    }
  }

  private data class PeerNode(
    val signer: SoftwareEcdsaMessageSigner,
    val repo: InMemoryRepo,
    val router: MeshRouter,
    val syncAdapter: BleInventorySyncAdapter,
    val discovery: PeerDiscoveryManager,
    val serverHandle: BridgedServerHandle,
    val gattServer: BleGattServer,
    val gattClients: List<BleGattClient>,
    val connectionManager: BleConnectionManager,
  )

  private fun createPeerNode(
    scope: CoroutineScope,
    clock: AtomicLong,
    systemStateProvider: () -> BleSystemState = { readySystemState() },
    clientBackendFactory: (PeerDiscoveryManager) -> BleGattClientBackend = {
      BridgedClientBackend(scope, serverHandleForPeer = { null })
    },
    numClientSlots: Int = 1,
    localTagProvider: () -> Int? = { null },
    onEqualTagCollision: () -> Unit = {},
    incomingSetupTimeoutMs: Long = 5_000L,
    serverHandleFactory: () -> BridgedServerHandle = { BridgedServerHandle(scope) },
    signer: SoftwareEcdsaMessageSigner = SoftwareEcdsaMessageSigner(),
  ): PeerNode {
    val repo = InMemoryRepo()
    val router =
      MeshRouter(
        queueRepository = repo,
        signer = signer,
        wallClockProvider = { clock.get() },
        elapsedRealtimeProvider = { clock.get() },
      )
    val syncAdapter =
      BleInventorySyncAdapter(
        meshRouter = router,
        localDeviceId = signer.deviceId,
        isMessageAlreadyKnown = { id -> repo.isDuplicateMessage(id) },
      )
    val discovery = PeerDiscoveryManager(clockMs = { clock.get() })
    val listenerBridge = MutableBleGattServerListener()
    val serverHandle = serverHandleFactory()
    val gattServer =
      BleGattServer(
        systemStateProvider = systemStateProvider,
        backend =
          object : BleGattServerBackend {
            override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle {
              serverHandle.callbacks = callbacks
              return serverHandle
            }
          },
        listener = listenerBridge,
        maxConnectedClients = BleProtocolConstants.MAX_CONCURRENT_INCOMING_GATT,
      )
    val clientBackend = clientBackendFactory(discovery)
    val gattClients =
      List(numClientSlots) {
        BleGattClient(
          systemStateProvider = systemStateProvider,
          peerDiscoveryManager = discovery,
          backend = clientBackend,
          clockMs = { clock.get() },
        )
      }
    val manager =
      BleConnectionManager(
        identitySigner = signer,
        syncAdapter = syncAdapter,
        systemStateProvider = systemStateProvider,
        peerDiscoveryManager = discovery,
        gattClients = gattClients,
        gattServer = gattServer,
        coroutineScope = scope,
        localEphemeralTagProvider = localTagProvider,
        onLocalEqualTagCollision = onEqualTagCollision,
        clockMs = { clock.get() },
        incomingSetupTimeoutMs = incomingSetupTimeoutMs,
        postSyncClientCloseGraceMs = 50L,
      )
    listenerBridge.setDelegate(manager.serverListener)
    return PeerNode(
      signer = signer,
      repo = repo,
      router = router,
      syncAdapter = syncAdapter,
      discovery = discovery,
      serverHandle = serverHandle,
      gattServer = gattServer,
      gattClients = gattClients,
      connectionManager = manager,
    )
  }

  @Test
  fun outgoingAndIncomingCoordination_authenticatesAfterSetupAndTransfersEmergencyMessage() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      lateinit var nodeB: PeerNode

      val nodeA =
        createPeerNode(
          scope = this,
          clock = clock,
          clientBackendFactory = {
            BridgedClientBackend(
              scope = this,
              serverHandleForPeer = { addr -> if (addr == "BB:00:00:00:00:02") nodeB.serverHandle else null },
              clientAddressForPeer = { "AA:00:00:00:00:01" },
            )
          },
        )
      nodeB = createPeerNode(scope = this, clock = clock)

      val (msgId, reqId) = enqueueEmergency(nodeA.repo, nodeA.signer, clock.get(), "SOS from Node A")

      assertTrue(nodeB.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      assertTrue(nodeA.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertTrue(nodeB.connectionManager.state.value.isServerRunning)

      // Node A discovers Node B (unauthenticated hints carry NO verifiedPeerDeviceId).
      val peerB =
        nodeA.discovery.onAdvertisementSeen(
          peerAddress = "BB:00:00:00:00:02",
          rssi = -55,
          hints = makeHints(tag = 200, isVerifiedResponder = true),
        )
      assertNull(peerB.verifiedPeerDeviceId)

      runCurrent()
      advanceTimeBy(400L)
      runCurrent()

      // Message transferred & verified identity bound cleanly on BOTH nodes.
      assertTrue(nodeB.repo.seen.containsKey(msgId))
      assertTrue(nodeB.repo.requests.containsKey(reqId))
      assertEquals(nodeB.signer.deviceId, nodeA.discovery.getPeer("BB:00:00:00:00:02")?.verifiedPeerDeviceId)
      assertTrue(nodeA.connectionManager.state.value.totalCompletedSyncs >= 1)
      assertTrue(nodeB.connectionManager.state.value.totalCompletedSyncs >= 1)

      nodeA.connectionManager.stop()
      nodeB.connectionManager.stop()
      runCurrent()
    }

  @Test
  fun incomingSetupGating_rejectsPrematureWritesAndCleansStalledSetupWithoutAttachingSession() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val node = createPeerNode(scope = this, clock = clock, incomingSetupTimeoutMs = 500L)
      assertTrue(node.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()

      val dev = "raw-peer"
      val addr = "CC:00:00:00:00:10"
      node.serverHandle.callbacks.onConnectionStateChange(
        node.serverHandle, dev, addr, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      assertEquals(1, node.connectionManager.state.value.activeIncomingCount)
      assertEquals(
        BleManagedConnectionPhase.AWAITING_SETUP,
        node.connectionManager.state.value.activeConnections.single().phase,
      )

      // Subscribe only 3 of 4 required CCCDs: session MUST NOT attach yet.
      for ((idx, uuid) in listOf(
        BleProtocolConstants.CHAR_PEER_AUTH_UUID to byteArrayOf(0x02, 0x00),
        BleProtocolConstants.CHAR_INVENTORY_UUID to byteArrayOf(0x02, 0x00),
        BleProtocolConstants.CHAR_DATA_TX_UUID to byteArrayOf(0x01, 0x00),
      ).withIndex()) {
        node.serverHandle.callbacks.onDescriptorWriteRequest(
          node.serverHandle, dev, addr, idx + 1,
          BleProtocolConstants.MESHRESCUE_SERVICE_UUID, uuid.first,
          BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0, value = uuid.second,
        )
      }
      assertEquals(
        BleManagedConnectionPhase.AWAITING_SETUP,
        node.connectionManager.state.value.activeConnections.single().phase,
      )

      // Premature write to PEER_AUTH before TRANSFER_ACK CCCD completes must fail at GATT server (no sink attached).
      node.serverHandle.callbacks.onCharacteristicWriteRequest(
        node.serverHandle, dev, addr, 50,
        BleProtocolConstants.MESHRESCUE_SERVICE_UUID, BleProtocolConstants.CHAR_PEER_AUTH_UUID,
        preparedWrite = false, responseNeeded = true, offset = 0, value = byteArrayOf(0x01, 0x02),
      )
      assertEquals(BluetoothGatt.GATT_FAILURE, node.serverHandle.sentResponses.last().second)

      // Stalled setup expires at 500ms and frees server slot cleanly.
      advanceTimeBy(501L)
      runCurrent()
      assertTrue(node.serverHandle.cancelledTokens.contains(dev))
      assertEquals(0, node.connectionManager.state.value.activeIncomingCount)

      node.connectionManager.stop()
      runCurrent()
    }

  @Test
  fun duplicatePrevention_skipsSameAddressOutgoing_andAppliesPostAuthDeterministicTieBreak() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)

      // 1. Active incoming link for addrX suppresses outgoing connect to addrX.
      val clientBackend1 = BridgedClientBackend(scope = this, serverHandleForPeer = { null })
      val node1 =
        createPeerNode(
          scope = this,
          clock = clock,
          clientBackendFactory = { clientBackend1 },
        )
      assertTrue(node1.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()

      val addrX = "D1:00:00:00:00:01"
      node1.serverHandle.callbacks.onConnectionStateChange(
        node1.serverHandle, "inc-X", addrX, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      node1.discovery.onAdvertisementSeen(addrX, rssi = -50, hints = makeHints(tag = 10))
      runCurrent()
      assertTrue(clientBackend1.connectAttempts.isEmpty())
      node1.connectionManager.stop()
      runCurrent()

      // 2. Post-auth collision on same verifiedPeerDeviceId over different RPAs keeps min(localId, peerId) as CLIENT.
      val signerSmall = SoftwareEcdsaMessageSigner()
      val signerLarge = SoftwareEcdsaMessageSigner()
      val (smallSigner, largeSigner) =
        if (signerSmall.deviceId < signerLarge.deviceId) signerSmall to signerLarge else signerLarge to signerSmall

      lateinit var peerLargeNode: PeerNode
      val smallClientOpened = CompletableDeferred<BridgedClientHandle>()

      val peerSmallNode =
        createPeerNode(
          scope = this,
          clock = clock,
          signer = smallSigner,
          clientBackendFactory = {
            BridgedClientBackend(
              scope = this,
              serverHandleForPeer = { addr -> if (addr == "LARGE:PEER:RPA1") peerLargeNode.serverHandle else null },
              clientAddressForPeer = { "SMALL:CLIENT:RPA1" },
              onConnectOpened = { _, h -> smallClientOpened.complete(h) },
              allowAutoConnect = false,
            )
          },
        )
      peerLargeNode = createPeerNode(scope = this, clock = clock, signer = largeSigner)

      // Establish an incoming SERVER link from largeSigner to peerSmallNode on a DIFFERENT RPA first,
      // and pause its sync right after auth? Or even simpler: start BOTH incoming and outgoing on smallNode!
      assertTrue(peerSmallNode.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      assertTrue(peerLargeNode.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()

      // Step A: Connect incoming SERVER session on peerSmallNode (from largeSigner on RPA "LARGE:CLIENT:RPA2")
      // that blocks in sync long enough for outgoing link to also authenticate with largeSigner!
      val largeClientRepo = InMemoryRepo()
      val largeClientRouter =
        MeshRouter(largeClientRepo, largeSigner, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      var smallIncToken = "large-inc-token"
      val smallIncAddr = "LARGE:CLIENT:RPA2"
      peerSmallNode.serverHandle.connectedTokens[smallIncToken] = smallIncAddr
      lateinit var largeFakeClientSession: BleGattSession
      peerSmallNode.serverHandle.clientSinks[smallIncToken] = { role, bytes ->
        largeFakeClientSession.onIncomingChunk(role, bytes)
      }
      peerSmallNode.serverHandle.callbacks.onConnectionStateChange(
        peerSmallNode.serverHandle, smallIncToken, smallIncAddr, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      peerSmallNode.serverHandle.callbacks.onMtuChanged(peerSmallNode.serverHandle, smallIncToken, smallIncAddr, 247)
      for ((idx, spec) in listOf(
        BleProtocolConstants.CHAR_PEER_AUTH_UUID to byteArrayOf(0x02, 0x00),
        BleProtocolConstants.CHAR_INVENTORY_UUID to byteArrayOf(0x02, 0x00),
        BleProtocolConstants.CHAR_DATA_TX_UUID to byteArrayOf(0x01, 0x00),
        BleProtocolConstants.CHAR_TRANSFER_ACK_UUID to byteArrayOf(0x02, 0x00),
      ).withIndex()) {
        peerSmallNode.serverHandle.callbacks.onDescriptorWriteRequest(
          peerSmallNode.serverHandle, smallIncToken, smallIncAddr, idx + 1,
          BleProtocolConstants.MESHRESCUE_SERVICE_UUID, spec.first,
          BleGattProfile.CCCD_UUID, preparedWrite = false, responseNeeded = true, offset = 0, value = spec.second,
        )
      }
      runCurrent()

      var wSeq = 0
      largeFakeClientSession =
        BleGattSession(
          linkTransport =
            object : BleGattLinkTransport {
              override val role: BleHandshakeRole = BleHandshakeRole.CLIENT
              override val attMtu: Int = 247
              override suspend fun sendCharacteristicChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray) {
                peerSmallNode.serverHandle.callbacks.onCharacteristicWriteRequest(
                  peerSmallNode.serverHandle, smallIncToken, smallIncAddr, ++wSeq,
                  BleProtocolConstants.MESHRESCUE_SERVICE_UUID,
                  BleGattProfile.uuidForCharacteristicRole(characteristicRole),
                  preparedWrite = false, responseNeeded = true, offset = 0, value = chunkBytes.copyOf(),
                )
              }
              override suspend fun closeLink(reason: String) = Unit
            },
          identitySigner = largeSigner,
          syncAdapter = BleInventorySyncAdapter(largeClientRouter, largeSigner.deviceId),
          coroutineScope = this,
          clockMs = { clock.get() },
        )
      assertTrue(largeFakeClientSession.start())
      runCurrent()
      // Incoming link is now authenticated with largeSigner!
      assertEquals(smallSigner.deviceId, largeFakeClientSession.awaitAuthenticated())
      assertEquals(1, peerSmallNode.connectionManager.state.value.activeIncomingCount)

      // Step B: While that incoming link is still active (before synchronizeInventoryAndTransfer finishes),
      // trigger an outgoing connection on peerSmallNode to "LARGE:PEER:RPA1" (which ALSO resolves to largeSigner).
      peerSmallNode.discovery.onAdvertisementSeen("LARGE:PEER:RPA1", -50, makeHints(tag = 5))
      runCurrent()
      val outHandle = smallClientOpened.await()
      peerLargeNode.serverHandle.callbacks.onConnectionStateChange(
        peerLargeNode.serverHandle, outHandle.clientToken, outHandle.clientAddress,
        BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      outHandle.callbacks.onConnectionStateChange(outHandle, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
      runCurrent()
      advanceTimeBy(350L)
      runCurrent()

      // Because smallSigner < largeSigner, post-auth tie-break MUST close the redundant INCOMING server link!
      assertTrue(peerSmallNode.serverHandle.cancelledTokens.contains(smallIncToken))
      assertEquals(0, peerSmallNode.connectionManager.state.value.activeIncomingCount)
      // Auth failure was NOT penalized because both authenticated cleanly.
      assertEquals(0, peerSmallNode.connectionManager.state.value.totalAuthFailures)

      largeFakeClientSession.close(BleSessionCloseCategory.COMPLETED, "Cleanup")
      peerSmallNode.connectionManager.stop()
      peerLargeNode.connectionManager.stop()
      runCurrent()
    }

  @Test
  fun preAuthRoleTieBreak_waitsWhenLocalTagLargerAndRotatesOnEqualTagCollision() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val rotations = AtomicInteger(0)
      val localTag = AtomicInteger(500)
      val backend = BridgedClientBackend(scope = this, serverHandleForPeer = { null }, failPeers = setOf("WAIT:PEER", "EQUAL:PEER"))

      val node =
        createPeerNode(
          scope = this,
          clock = clock,
          clientBackendFactory = { backend },
          localTagProvider = { localTag.get() },
          onEqualTagCollision = {
            rotations.incrementAndGet()
            localTag.set(100)
          },
        )
      assertTrue(node.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()

      // 1. Larger local tag (500 > 200) -> waits 1,200ms before attempting outgoing.
      node.discovery.onAdvertisementSeen("WAIT:PEER", -55, makeHints(tag = 200))
      runCurrent()
      assertTrue(backend.connectAttempts.isEmpty())
      assertEquals(1, node.connectionManager.state.value.pendingTieBreakPeerCount)

      clock.addAndGet(1_199L)
      advanceTimeBy(1_199L)
      runCurrent()
      assertTrue(backend.connectAttempts.isEmpty())

      clock.addAndGet(2L)
      advanceTimeBy(2L)
      runCurrent()
      assertEquals(listOf("WAIT:PEER"), backend.connectAttempts)

      // 2. Equal tag (100 == 100) -> triggers tag rotation and jitter delay before connecting.
      backend.connectAttempts.clear()
      localTag.set(100)
      node.discovery.onAdvertisementSeen("EQUAL:PEER", -55, makeHints(tag = 100))
      runCurrent()
      assertEquals(1, rotations.get())
      assertTrue(backend.connectAttempts.isEmpty())

      clock.addAndGet(PeerDiscoveryManager.EQUAL_TAG_MAX_JITTER_MS + 1L)
      advanceTimeBy(PeerDiscoveryManager.EQUAL_TAG_MAX_JITTER_MS + 1L)
      runCurrent()
      assertEquals(listOf("EQUAL:PEER"), backend.connectAttempts)

      node.connectionManager.stop()
      runCurrent()
    }

  @Test
  fun outgoingAndIncomingCapacity_enforcedAcrossNormalCriticalAndServerModes() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val openedFor = CopyOnWriteArrayList<String>()
      val openedHandles = mutableMapOf<String, BridgedClientHandle>()

      val backend =
        BridgedClientBackend(
          scope = this,
          serverHandleForPeer = { null },
          allowAutoConnect = false, // Hold in CONNECTING to inspect concurrency cap deterministically!
          onConnectOpened = { addr, h ->
            openedFor.add(addr)
            openedHandles[addr] = h
          },
        )
      val node =
        createPeerNode(
          scope = this,
          clock = clock,
          clientBackendFactory = { backend },
          numClientSlots = 2,
        )

      // Single-client configuration MUST strictly report and cap maxOutgoingCapacity = 1 even in SOS burst.
      val singleSlotBackend = BridgedClientBackend(scope = this, serverHandleForPeer = { null }, allowAutoConnect = false)
      val singleSlotNode =
        createPeerNode(
          scope = this,
          clock = clock,
          clientBackendFactory = { singleSlotBackend },
          numClientSlots = 1,
        )
      assertTrue(singleSlotNode.connectionManager.start(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      assertEquals(1, singleSlotNode.connectionManager.state.value.maxOutgoingCapacity)
      singleSlotNode.discovery.onAdvertisementSeen("CAP:SINGLE:1", -50, makeHints(tag = 10, hasCritical = true))
      singleSlotNode.discovery.onAdvertisementSeen("CAP:SINGLE:2", -51, makeHints(tag = 11, hasCritical = true))
      runCurrent()
      assertEquals(1, singleSlotNode.connectionManager.state.value.activeOutgoingCount)
      assertEquals(listOf("CAP:SINGLE:1"), singleSlotBackend.connectAttempts)
      singleSlotNode.connectionManager.stop()
      runCurrent()

      // Multi-slot ACTIVE_RELAY caps outgoing at MAX_CONCURRENT_OUTGOING_GATT = 1.
      assertTrue(node.connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(1, node.connectionManager.state.value.maxOutgoingCapacity)
      node.discovery.onAdvertisementSeen("CAP:01", -50, makeHints(tag = 1, hasCritical = false))
      node.discovery.onAdvertisementSeen("CAP:02", -52, makeHints(tag = 2, hasCritical = false))
      runCurrent()
      assertEquals(1, node.connectionManager.state.value.activeOutgoingCount)
      assertEquals(listOf("CAP:01"), openedFor)

      // Switching to SOS_URGENT_BURST allows MAX_CONCURRENT_OUTGOING_GATT_CRITICAL = 2 concurrently!
      assertTrue(node.connectionManager.start(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()
      assertEquals(2, node.connectionManager.state.value.maxOutgoingCapacity)
      assertEquals(2, node.connectionManager.state.value.activeOutgoingCount)
      assertEquals(setOf("CAP:01", "CAP:02"), openedFor.toSet())

      // Incoming server enforces MAX_CONCURRENT_INCOMING_GATT = 2 cleanly.
      node.serverHandle.callbacks.onConnectionStateChange(
        node.serverHandle, "s1", "INC:01", BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      node.serverHandle.callbacks.onConnectionStateChange(
        node.serverHandle, "s2", "INC:02", BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      node.serverHandle.callbacks.onConnectionStateChange(
        node.serverHandle, "s3", "INC:03", BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED,
      )
      assertEquals(2, node.connectionManager.state.value.activeIncomingCount)
      assertTrue(node.serverHandle.cancelledTokens.contains("s3"))

      node.connectionManager.stop()
      runCurrent()
      assertEquals(0, node.connectionManager.state.value.activeOutgoingCount)
      assertEquals(0, node.connectionManager.state.value.activeIncomingCount)
    }

  @Test
  fun retryBackoffAuthFailureCooldownAndPeerFailureIsolation_protectHealthyPeers() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      lateinit var healthyPeerB: PeerNode
      val healthyMsgReceived = AtomicBoolean(false)

      // Peer A ("BAD:A") stalls handshake on PEER_AUTH -> auth failure & 60s cooldown,
      // while Peer B ("GOOD:B") connects concurrently in SOS burst and completes sync cleanly!
      val badServerHandle =
        BridgedServerHandle(
          scope = this,
          id = 777,
          onOpenNotify = { _, _, _, _, _, _ -> true }, // Never responds after HELLO_INIT
        )
      val node =
        createPeerNode(
          scope = this,
          clock = clock,
          numClientSlots = 2,
          clientBackendFactory = {
            BridgedClientBackend(
              scope = this,
              serverHandleForPeer = { addr ->
                when (addr) {
                  "FAIL:CONN" -> null
                  "BAD:AUTH" -> badServerHandle
                  "GOOD:B" -> healthyPeerB.serverHandle
                  else -> null
                }
              },
              failPeers = setOf("FAIL:CONN"),
            )
          },
        )
      healthyPeerB = createPeerNode(scope = this, clock = clock)
      val (msgId, _) = enqueueEmergency(node.repo, node.signer, clock.get(), "Isolate bad peers")

      // Configure badServerHandle callbacks to accept setup (discovery+MTU+CCCD), subscribe, then ignore HELLO_INIT.
      badServerHandle.callbacks =
        object : BleGattServerBackendCallbacks {
          override fun onServiceAdded(handle: BleGattServerHandle, status: Int, serviceUuid: UUID) = Unit
          override fun onConnectionStateChange(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, status: Int, newState: Int) = Unit
          override fun onMtuChanged(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, mtu: Int) = Unit
          override fun onCharacteristicReadRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, offset: Int, serviceUuid: UUID?, characteristicUuid: UUID) = Unit
          override fun onCharacteristicWriteRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, serviceUuid: UUID?, characteristicUuid: UUID, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) = Unit
          override fun onDescriptorReadRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, offset: Int, serviceUuid: UUID?, characteristicUuid: UUID?, descriptorUuid: UUID) = Unit
          override fun onDescriptorWriteRequest(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, serviceUuid: UUID?, characteristicUuid: UUID?, descriptorUuid: UUID, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) = Unit
          override fun onExecuteWrite(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, requestId: Int, execute: Boolean) = Unit
          override fun onNotificationSent(handle: BleGattServerHandle, deviceToken: Any, deviceAddress: String, status: Int) = Unit
        }

      assertTrue(healthyPeerB.connectionManager.start(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      assertTrue(node.connectionManager.start(BleRuntimeDesiredMode.SOS_URGENT_BURST))
      runCurrent()

      // 1. FAIL:CONN gets connection failure backoff and retries only after backoff elapses.
      node.discovery.onAdvertisementSeen("FAIL:CONN", -40, makeHints(tag = 1))
      runCurrent()
      val failedConnPeer = node.discovery.getPeer("FAIL:CONN")!!
      assertEquals(1, failedConnPeer.retryCount)
      assertTrue(failedConnPeer.isInCooldown(clock.get()))
      assertEquals(1, node.connectionManager.state.value.totalConnectionFailures)

      // 2. BAD:AUTH times out handshake (4s -> 60s auth cooldown), while GOOD:B succeeds in parallel!
      node.discovery.onAdvertisementSeen("BAD:AUTH", -45, makeHints(tag = 2, hasCritical = true, isVerifiedResponder = true))
      node.discovery.onAdvertisementSeen("GOOD:B", -50, makeHints(tag = 3, hasCritical = true))
      runCurrent()
      clock.addAndGet(4_500L)
      advanceTimeBy(4_500L)
      runCurrent()

      healthyMsgReceived.set(healthyPeerB.repo.seen.containsKey(msgId))
      assertTrue(healthyMsgReceived.get())
      val badAuthPeer = node.discovery.getPeer("BAD:AUTH")!!
      assertNull(badAuthPeer.verifiedPeerDeviceId)
      assertEquals(1, badAuthPeer.retryCount)
      assertTrue(badAuthPeer.effectiveCooldownUntilMs >= clock.get() + 50_000L)
      assertTrue(node.connectionManager.state.value.totalAuthFailures >= 1)
      assertTrue(node.connectionManager.state.value.totalCompletedSyncs >= 1)

      node.connectionManager.stop()
      healthyPeerB.connectionManager.stop()
      runCurrent()
    }

  @Test
  fun staleServerCallbacksRuntimeCoordinationAndShutdown_cleanUpAndPreventRestartAfterShutdown() =
    runTest(StandardTestDispatcher()) {
      val clock = AtomicLong(1_735_300_000_000L)
      val btEnabled = AtomicBoolean(true)
      val canConnectPerm = AtomicBoolean(true)
      val sysSource =
        object : BleSystemStateSource {
          override fun readSystemState(advertiseStartFailureCode: Int?): BleSystemState =
            readySystemState(bluetoothEnabled = btEnabled.get(), canConnect = canConnectPerm.get())
        }
      val sysObserver = BleSystemStateObserver(sysSource)
      val discovery = PeerDiscoveryManager(clockMs = { clock.get() })
      val repo = InMemoryRepo()
      val signer = SoftwareEcdsaMessageSigner()
      val router = MeshRouter(repo, signer, wallClockProvider = { clock.get() }, elapsedRealtimeProvider = { clock.get() })
      val syncAdapter = BleInventorySyncAdapter(router, signer.deviceId)
      val listenerBridge = MutableBleGattServerListener()
      val serverHandle1 = BridgedServerHandle(this, id = 1)
      val serverHandle2 = BridgedServerHandle(this, id = 2)
      val openCount = AtomicInteger(0)
      val gattServer =
        BleGattServer(
          systemStateProvider = { sysObserver.state.value },
          backend =
            object : BleGattServerBackend {
              override fun openServer(callbacks: BleGattServerBackendCallbacks): BleGattServerHandle {
                val handle = if (openCount.incrementAndGet() == 1) serverHandle1 else serverHandle2
                handle.callbacks = callbacks
                return handle
              }
            },
          listener = listenerBridge,
        )
      val gattClient =
        BleGattClient(
          systemStateProvider = { sysObserver.state.value },
          peerDiscoveryManager = discovery,
          backend = BridgedClientBackend(this, serverHandleForPeer = { null }, allowAutoConnect = false),
          clockMs = { clock.get() },
        )
      val connectionManager =
        BleConnectionManager(
          identitySigner = signer,
          syncAdapter = syncAdapter,
          systemStateProvider = { sysObserver.state.value },
          peerDiscoveryManager = discovery,
          gattClient = gattClient,
          gattServer = gattServer,
          coroutineScope = this,
          clockMs = { clock.get() },
        )
      listenerBridge.setDelegate(connectionManager.serverListener)

      val advertiser =
        BleAdvertiserManager(
          systemStateProvider = { sysObserver.state.value },
          backend =
            object : BleAdvertiserBackend {
              override fun startAdvertising(
                generation: Long,
                powerTier: BleAdPowerTier,
                serviceData: ByteArray,
                callbacks: BleAdvertiserCallbacks,
              ): BleAdvertiserHandle {
                callbacks.onStartSuccess(generation)
                return object : BleAdvertiserHandle {
                  override fun stop() = Unit
                }
              }
            },
          rotationScheduler = object : BleRotationScheduler {
            override fun schedule(delayMs: Long, task: Runnable): BleTimerHandle = BleTimerHandle {}
          },
        )
      val scanner =
        BleScannerManager(
          systemStateProvider = { sysObserver.state.value },
          backend =
            object : BleScannerBackend {
              override fun startScan(
                generation: Long,
                scanMode: BleScanMode,
                callbacks: BleScannerCallbacks,
              ): BleScannerHandle = object : BleScannerHandle {
                override fun stop() = Unit
              }
            },
          rateLimiter = BleScanRateLimiter(clockMs = { clock.get() }),
          peerDiscoveryManager = discovery,
        )
      val runtime =
        BleRuntimeController(
          systemStateObserver = sysObserver,
          advertiserManager = advertiser,
          scannerManager = scanner,
          peerDiscoveryManager = discovery,
          powerPolicy = BlePowerPolicy(),
          batteryStateProvider = BleBatteryStateProvider {
            BleBatteryState(batteryPercent = 80, isCharging = true, isPowerSaveMode = false)
          },
          coroutineScope = this,
          connectionManager = connectionManager,
        )

      // 1. Runtime start launches BleConnectionManager & BleGattServer.
      assertTrue(runtime.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(BleConnectionManagerLifecycleState.ACTIVE, connectionManager.state.value.lifecycleState)
      assertTrue(connectionManager.state.value.isServerRunning)

      // 2. Bluetooth OFF pauses connection manager and tears down active client cleanly without peer penalty.
      discovery.onAdvertisementSeen("PAUSED:PEER", -55, makeHints(tag = 42))
      runCurrent()
      assertEquals(1, connectionManager.state.value.activeOutgoingCount)

      btEnabled.set(false)
      runtime.refreshSystemState()
      runCurrent()
      assertEquals(BleConnectionManagerLifecycleState.PAUSED_BLUETOOTH_OFF, connectionManager.state.value.lifecycleState)
      assertEquals(0, connectionManager.state.value.activeOutgoingCount)
      assertFalse(connectionManager.state.value.isServerRunning)
      assertEquals(0, discovery.getPeer("PAUSED:PEER")?.retryCount)

      // 3. Bluetooth ON resumes server cleanly & stale callbacks on old gen1 serverHandle1 are ignored.
      btEnabled.set(true)
      runtime.refreshSystemState()
      runCurrent()
      assertEquals(BleConnectionManagerLifecycleState.ACTIVE, connectionManager.state.value.lifecycleState)
      assertTrue(connectionManager.state.value.isServerRunning)
      val gen2 = connectionManager.state.value.serverGeneration
      assertTrue(gen2 >= 2L)

      val fakeOldClient =
        object : BleGattServerClientConnection {
          override val clientConnectionId: Long = 999L
          override val serverGeneration: Long = 1L
          override val deviceAddress: String = "STALE:MAC"
          override val attMtu: Int = 23
          override val transport: BleGattLinkTransport =
            object : BleGattLinkTransport {
              override val role: BleHandshakeRole = BleHandshakeRole.SERVER
              override val attMtu: Int = 23
              override suspend fun sendCharacteristicChunk(characteristicRole: BleCharacteristicRole, chunkBytes: ByteArray) = Unit
              override suspend fun closeLink(reason: String) = Unit
            }
          val disconnects = AtomicInteger(0)
          override fun subscriptionMode(role: BleCharacteristicRole): BleGattSubscriptionMode? = null
          override fun isSubscribed(role: BleCharacteristicRole): Boolean = false
          override fun attachInboundSink(sink: BleGattInboundSink): Boolean = false
          override fun attachSession(session: BleGattSession, sessionScope: CoroutineScope): Boolean = false
          override fun disconnectClient(reason: String) {
            disconnects.incrementAndGet()
          }
        }
      connectionManager.serverListener.onClientConnected(fakeOldClient)
      assertTrue(fakeOldClient.disconnects.get() == 1)
      assertEquals(0, connectionManager.state.value.activeIncomingCount)

      // 4. Permission revocation stops server & outgoing connections cleanly; re-grant recovers cleanly.
      canConnectPerm.set(false)
      runtime.refreshSystemState()
      runCurrent()
      assertFalse(connectionManager.state.value.isServerRunning)
      assertEquals(0, connectionManager.state.value.activeOutgoingCount)

      // Stale client matching stopped serverGeneration (isRunning=false) MUST be rejected.
      val staleStoppedGenClient =
        object : BleGattServerClientConnection {
          override val clientConnectionId: Long = 1000L
          override val serverGeneration: Long = gen2
          override val deviceAddress: String = "STOPPED:GEN"
          override val attMtu: Int = 23
          override val transport: BleGattLinkTransport = fakeOldClient.transport
          val disconnects = AtomicInteger(0)
          override fun subscriptionMode(role: BleCharacteristicRole): BleGattSubscriptionMode? = null
          override fun isSubscribed(role: BleCharacteristicRole): Boolean = false
          override fun attachInboundSink(sink: BleGattInboundSink): Boolean = false
          override fun attachSession(session: BleGattSession, sessionScope: CoroutineScope): Boolean = false
          override fun disconnectClient(reason: String) {
            disconnects.incrementAndGet()
          }
        }
      connectionManager.serverListener.onClientConnected(staleStoppedGenClient)
      assertEquals(1, staleStoppedGenClient.disconnects.get())
      assertEquals(0, connectionManager.state.value.activeIncomingCount)

      canConnectPerm.set(true)
      runtime.refreshSystemState()
      runCurrent()
      assertTrue(connectionManager.state.value.isServerRunning)

      // 5. Runtime stop is reversible; runtime shutdown is terminal and rejects late server callbacks.
      runtime.stop()
      runCurrent()
      assertEquals(BleConnectionManagerLifecycleState.STOPPED, connectionManager.state.value.lifecycleState)
      assertFalse(connectionManager.state.value.isServerRunning)

      assertTrue(runtime.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      runCurrent()
      assertEquals(BleConnectionManagerLifecycleState.ACTIVE, connectionManager.state.value.lifecycleState)

      runtime.shutdown()
      runCurrent()
      assertEquals(BleConnectionManagerLifecycleState.SHUT_DOWN, connectionManager.state.value.lifecycleState)
      assertFalse(connectionManager.start(BleRuntimeDesiredMode.ACTIVE_RELAY))
      assertTrue(gattClient.connect(discovery.getPeer("PAUSED:PEER")!!) is BleGattConnectResult.Failed)
      connectionManager.serverListener.onClientConnected(fakeOldClient)
      assertEquals(2, fakeOldClient.disconnects.get())
      assertEquals(0, connectionManager.state.value.activeIncomingCount)
    }
}
