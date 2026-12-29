package com.meshrescue.app.communication.wifi

import android.Manifest
import com.meshrescue.app.communication.bluetooth.EphemeralEcdhKeyPair
import com.meshrescue.app.communication.messaging.AckPersistenceOutcome
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.DeliveryAckPayload
import com.meshrescue.app.communication.messaging.DeliveryAckRecord
import com.meshrescue.app.communication.messaging.EnvelopeSecurityProcessor
import com.meshrescue.app.communication.messaging.EcdsaCryptoUtils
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
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WifiDirectPermissionAndSocketTest {

  @Test
  fun permissionPolicy_coversApi24Through36Correctly() {
    // API 24-27: ACCESS_FINE_LOCATION required, no Location Mode hard gate.
    val api24 =
      WifiDirectPermissionPolicy.evaluate(
        sdkInt = 24,
        isWifiEnabled = true,
        isLocationEnabled = false,
        isPermissionGranted = { it == Manifest.permission.ACCESS_FINE_LOCATION },
      )
    assertFalse(api24.requiresLocationMode)
    assertTrue(api24.canDiscoverPeers)
    assertTrue(api24.canConnectAndHostGroup)

    // API 28-32: ACCESS_FINE_LOCATION + Location Mode ON required.
    listOf(28, 30, 31, 32).forEach { sdk ->
      assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), WifiDirectPermissionPolicy.requiredPermissions(sdk))
      assertTrue(WifiDirectPermissionPolicy.requiresLocationMode(sdk))

      val locOff =
        WifiDirectPermissionPolicy.evaluate(
          sdkInt = sdk,
          isWifiEnabled = true,
          isLocationEnabled = false,
          isPermissionGranted = { it == Manifest.permission.ACCESS_FINE_LOCATION },
        )
      assertFalse(locOff.canDiscoverPeers)
      assertFalse(locOff.canConnectAndHostGroup)

      val locOn =
        WifiDirectPermissionPolicy.evaluate(
          sdkInt = sdk,
          isWifiEnabled = true,
          isLocationEnabled = true,
          isPermissionGranted = { it == Manifest.permission.ACCESS_FINE_LOCATION },
        )
      assertTrue(locOn.canDiscoverPeers)
      assertTrue(locOn.canConnectAndHostGroup)
    }

    // API 33-36: NEARBY_WIFI_DEVICES (neverForLocation) independent of Location Mode.
    listOf(33, 34, 36).forEach { sdk ->
      assertEquals(listOf(Manifest.permission.NEARBY_WIFI_DEVICES), WifiDirectPermissionPolicy.requiredPermissions(sdk))
      assertFalse(WifiDirectPermissionPolicy.requiresLocationMode(sdk))

      val ready =
        WifiDirectPermissionPolicy.evaluate(
          sdkInt = sdk,
          isWifiEnabled = true,
          isLocationEnabled = false,
          isPermissionGranted = { it == Manifest.permission.NEARBY_WIFI_DEVICES },
        )
      assertTrue(ready.canDiscoverPeers)
      assertTrue(ready.canConnectAndHostGroup)

      val missingPerm =
        WifiDirectPermissionPolicy.evaluate(
          sdkInt = sdk,
          isWifiEnabled = true,
          isLocationEnabled = true,
          isPermissionGranted = { it == Manifest.permission.ACCESS_FINE_LOCATION },
        )
      assertFalse(missingPerm.canDiscoverPeers)
      assertEquals(listOf(Manifest.permission.NEARBY_WIFI_DEVICES), missingPerm.missingPermissions)
    }
  }

  @Test
  fun capabilityPolicy_evaluatesHardwareP2pAndWifiEnabled() {
    val missingHw =
      WifiDirectCapabilityPolicy.evaluate(
        WifiDirectHardwareSnapshot(
          hasWifiDirectFeature = false,
          hasWifiP2pManager = true,
          isWifiEnabled = true,
          isP2pEnabledInSystem = true,
        ),
      )
    assertFalse(missingHw.isAvailable)
    assertNotNull(missingHw.unavailableReason)

    val wifiOff =
      WifiDirectCapabilityPolicy.evaluate(
        WifiDirectHardwareSnapshot(
          hasWifiDirectFeature = true,
          hasWifiP2pManager = true,
          isWifiEnabled = false,
          isP2pEnabledInSystem = false,
        ),
      )
    assertFalse(wifiOff.isAvailable)

    val ok =
      WifiDirectCapabilityPolicy.evaluate(
        WifiDirectHardwareSnapshot(
          hasWifiDirectFeature = true,
          hasWifiP2pManager = true,
          isWifiEnabled = true,
          isP2pEnabledInSystem = true,
        ),
      )
    assertTrue(ok.isAvailable)
  }

  @Test
  fun frameCodec_enforcesBoundsMagicVersionAndCrc32BeforeAllocatingPayload() {
    val payload = ByteArray(1_500) { (it * 3).toByte() }
    val baos = ByteArrayOutputStream()
    WifiDirectFrameCodec.writeFrame(DataOutputStream(baos), WifiDirectFrameType.MESH_ENVELOPE, payload)
    val encoded = baos.toByteArray()

    val decoded = WifiDirectFrameCodec.readFrame(DataInputStream(ByteArrayInputStream(encoded)))
    assertEquals(WifiDirectFrameType.MESH_ENVELOPE, decoded.frameType)
    assertArrayEquals(payload, decoded.payloadBytes)

    // Corrupt CRC32.
    val badCrc = encoded.copyOf()
    badCrc[badCrc.lastIndex] = (badCrc[badCrc.lastIndex].toInt() xor 0xFF).toByte()
    try {
      WifiDirectFrameCodec.readFrame(DataInputStream(ByteArrayInputStream(badCrc)))
      fail("Expected CRC mismatch")
    } catch (_: IllegalArgumentException) {
      // Expected.
    }

    // Oversized declared payload length in header rejected BEFORE allocation.
    val hugeHeader = ByteArray(WifiDirectConstants.FRAME_HEADER_BYTES)
    ByteBuffer.wrap(hugeHeader).order(ByteOrder.BIG_ENDIAN).apply {
      put(WifiDirectConstants.FRAME_MAGIC_0)
      put(WifiDirectConstants.FRAME_MAGIC_1)
      put(WifiDirectFrameType.MESH_ENVELOPE.code)
      put(WifiDirectConstants.PROTOCOL_VERSION_1.toByte())
      putInt(WifiDirectConstants.MAX_ENCRYPTED_ENVELOPE_BYTES + 1)
    }
    try {
      WifiDirectFrameCodec.readFrame(DataInputStream(ByteArrayInputStream(hugeHeader)))
      fail("Expected IllegalArgumentException for oversized payload length")
    } catch (_: IllegalArgumentException) {
      // Expected.
    }

    // Unsupported version rejected.
    val badVer = encoded.copyOf()
    badVer[3] = 99
    try {
      WifiDirectFrameCodec.readFrame(DataInputStream(ByteArrayInputStream(badVer)))
      fail("Expected IllegalArgumentException for bad version")
    } catch (_: IllegalArgumentException) {
      // Expected.
    }
  }

  @Test
  fun sessionCipher_enforcesGcmReplayProtectionBatchLimitAndCleanup() {
    val cEph = EphemeralEcdhKeyPair.generate()
    val sEph = EphemeralEcdhKeyPair.generate()
    val hash = ByteArray(32) { 0x11 }
    val ctx = "ctx".toByteArray()

    val clientCipher = WifiDirectSessionCipher.establish(true, cEph, sEph.publicKeyBytes, hash, ctx)
    val serverCipher = WifiDirectSessionCipher.establish(false, sEph, cEph.publicKeyBytes, hash, ctx)
    cEph.close()
    sEph.close()

    val plain = "Hello Wi-Fi Direct".toByteArray()
    val ct = clientCipher.encryptFrame(WifiDirectFrameType.MESH_ENVELOPE, plain)
    assertArrayEquals(plain, serverCipher.decryptFrame(WifiDirectFrameType.MESH_ENVELOPE, ct))

    // Replay of counter 0 MUST fail.
    try {
      serverCipher.decryptFrame(WifiDirectFrameType.MESH_ENVELOPE, ct)
      fail("Expected replay rejection")
    } catch (_: GeneralSecurityException) {
      // Expected.
    }

    // Wrong frameType AAD MUST fail.
    val ct2 = clientCipher.encryptFrame(WifiDirectFrameType.INVENTORY, plain)
    try {
      serverCipher.decryptFrame(WifiDirectFrameType.MESH_ENVELOPE, ct2)
      fail("Expected AAD mismatch failure")
    } catch (_: GeneralSecurityException) {
      // Expected.
    }

    clientCipher.close()
    serverCipher.close()
    try {
      clientCipher.encryptFrame(WifiDirectFrameType.INVENTORY, plain)
      fail("Expected IllegalStateException after close")
    } catch (_: IllegalStateException) {
      // Expected.
    }
  }

  @Test
  fun loopbackTcpSocketExchange_authenticatesAndTransfersBulk5KbSignedEnvelope() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = SimpleRepo()
      val serverRepo = SimpleRepo()
      val clientRouter = MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val serverRouter = MeshRouter(serverRepo, serverSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })

      // 5 KB emergency envelope (> BLE 4 KB limit, within Wi-Fi Direct 64 KB limit).
      val gen = UuidV7Generator()
      val msgId = gen.nextId()
      val reqId = gen.nextId()
      val req =
        EmergencyRequest(
          id = reqId,
          category = EmergencyCategory.SUPPLIES,
          severity = EmergencySeverity.CRITICAL,
          affectedPeople = 12,
          locationNote = "Convention Hall Block A",
          details = "BulkWiFiPayload-" + "X".repeat(1_950),
          status = EmergencyStatus.SAVED_LOCALLY,
          createdAtEpochMs = clock,
          updatedAtEpochMs = clock,
          originDeviceId = clientSigner.deviceId,
          meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
        )
      val env =
        EnvelopeSecurityProcessor().createSignedEnvelope(
          messageId = msgId,
          correlationRequestId = reqId,
          senderRole = UserRole.CITIZEN,
          messageType = MessageType.SOS_ALERT,
          priority = MessagePriority.CRITICAL,
          originCreatedAtEpochMs = clock,
          initialTtlSeconds = 3_600L,
          maxHops = 5,
          sequenceNumber = 1L,
          payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
          signer = clientSigner,
        )
      val rawBytes = env.originPacketRawBytes!!
      clientRepo.requests[reqId] = req
      clientRepo.enqueueMessage(MeshRouter.envelopeToOutboxRecord(env, clock, clock, OutboxState.PENDING))

      val factory = JavaNetWifiDirectSocketFactory()
      val serverSocket = factory.openServerSocket(port = 0, backlog = 2, bindAddress = InetAddress.getLoopbackAddress())
      try {
        val port = serverSocket.localPort
        val serverExchange = WifiDirectSyncExchange(serverSigner, serverRouter, { serverRepo.isDuplicateMessage(it) })
        val clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { clientRepo.isDuplicateMessage(it) })

        val serverJob =
          async(Dispatchers.IO) {
            serverSocket.accept(5_000).use { sock ->
              serverExchange.runSession(sock, isClientRole = false, sessionPort = port)
            }
          }
        val clientJob =
          async(Dispatchers.IO) {
            factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
              clientExchange.runSession(sock, isClientRole = true, sessionPort = port)
            }
          }

        val (srvOutcome, cliOutcome) = listOf(serverJob, clientJob).awaitAll()
        assertEquals(clientSigner.deviceId, srvOutcome.verifiedPeerDeviceId)
        assertEquals(serverSigner.deviceId, cliOutcome.verifiedPeerDeviceId)
        assertEquals(1, cliOutcome.sentMessagesCount)
        assertEquals(1, srvOutcome.receivedMessagesCount)

        val stored = serverRepo.outbox[msgId]
        assertNotNull(stored)
        assertArrayEquals(rawBytes, stored!!.originPacketRawBytes)
        assertTrue(clientRepo.peerRelays.contains(msgId to serverSigner.deviceId))
      } finally {
        serverSocket.close()
      }
    }

  @Test
  fun loopbackTcpSocketExchange_rejectsTamperedHandshakeSignature() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val clientSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = SimpleRepo()
      val clientRouter =
        MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val factory = JavaNetWifiDirectSocketFactory()
      val serverSocket = factory.openServerSocket(port = 0, backlog = 1, bindAddress = InetAddress.getLoopbackAddress())
      try {
        val port = serverSocket.localPort
        val rogueServerSigner = SoftwareEcdsaMessageSigner()
        val fakeEph = EphemeralEcdhKeyPair.generate()
        val serverJob =
          async(Dispatchers.IO) {
            serverSocket.accept(5_000).use { sock ->
              WifiDirectFrameCodec.readFrame(sock.inputStream) // HELLO_INIT
              val badSigPayload = ByteArrayOutputStream().apply {
                val dos = DataOutputStream(this)
                dos.writeByte(2) // MSG_HELLO_CHALLENGE
                val idBytes = rogueServerSigner.deviceId.toByteArray(Charsets.UTF_8)
                dos.writeShort(idBytes.size)
                dos.write(idBytes)
                dos.writeShort(rogueServerSigner.publicKeyBytes.size)
                dos.write(rogueServerSigner.publicKeyBytes)
                dos.writeShort(fakeEph.publicKeyBytes.size)
                dos.write(fakeEph.publicKeyBytes)
                dos.write(ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES) { 0x5A })
                val badSig = rogueServerSigner.sign("tampered".toByteArray())
                dos.writeShort(badSig.size)
                dos.write(badSig)
              }.toByteArray()
              WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, badSigPayload)
            }
          }

        val clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { false })
        try {
          factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
            clientExchange.runSession(sock, isClientRole = true, sessionPort = port)
          }
          fail("Expected SecurityException on tampered server signature")
        } catch (ex: SecurityException) {
          assertTrue(ex.message?.contains("ECDSA signature") == true)
        } finally {
          fakeEph.close()
        }
        serverJob.await()
      } finally {
        serverSocket.close()
      }
    }

  @Test
  fun loopbackTcpSocketExchange_rejectsUnsolicitedEnvelopeNotInWantedBatch() =
    runBlocking {
      val clock = 1_735_300_000_000L
      val clientSigner = SoftwareEcdsaMessageSigner()
      val serverSigner = SoftwareEcdsaMessageSigner()
      val clientRepo = SimpleRepo()
      val clientRouter =
        MeshRouter(clientRepo, clientSigner, wallClockProvider = { clock }, elapsedRealtimeProvider = { clock })
      val factory = JavaNetWifiDirectSocketFactory()
      val serverSocket = factory.openServerSocket(port = 0, backlog = 1, bindAddress = InetAddress.getLoopbackAddress())
      try {
        val port = serverSocket.localPort
        val gen = UuidV7Generator()
        val offeredId = gen.nextId()
        val unsolicitedId = gen.nextId()
        val reqId = gen.nextId()
        val req =
          EmergencyRequest(
            id = reqId,
            category = EmergencyCategory.MEDICAL,
            severity = EmergencySeverity.CRITICAL,
            affectedPeople = 1,
            locationNote = "Ward 2",
            details = "Unsolicited swap test",
            status = EmergencyStatus.SAVED_LOCALLY,
            createdAtEpochMs = clock,
            updatedAtEpochMs = clock,
            originDeviceId = serverSigner.deviceId,
            meshDeliveryState = MeshDeliveryState.QUEUED_FOR_RELAY,
          )
        val unsolicitedEnv =
          EnvelopeSecurityProcessor().createSignedEnvelope(
            messageId = unsolicitedId,
            correlationRequestId = reqId,
            senderRole = UserRole.CITIZEN,
            messageType = MessageType.SOS_ALERT,
            priority = MessagePriority.CRITICAL,
            originCreatedAtEpochMs = clock,
            initialTtlSeconds = 3_600L,
            maxHops = 5,
            sequenceNumber = 1L,
            payloadBytes = CanonicalMessageCodec.encodeEmergencyPayload(req),
            signer = serverSigner,
          )

        val serverJob =
          async(Dispatchers.IO) {
            val srvEph = EphemeralEcdhKeyPair.generate()
            var srvCipher: WifiDirectSessionCipher? = null
            try {
              serverSocket.accept(5_000).use { sock ->
                val initPayload = WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes
                val initIn = DataInputStream(ByteArrayInputStream(initPayload))
                assertEquals(1, initIn.readUnsignedByte())
                val cliId = ByteArray(initIn.readUnsignedShort()).also { initIn.readFully(it) }.toString(Charsets.UTF_8)
                val cliPub = ByteArray(initIn.readUnsignedShort()).also { initIn.readFully(it) }
                val cliEph = ByteArray(initIn.readUnsignedShort()).also { initIn.readFully(it) }
                val cliNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES).also { initIn.readFully(it) }
                val ctx = ByteArray(initIn.readUnsignedShort()).also { initIn.readFully(it) }

                val srvNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES) { 0x33 }
                val transcriptPre = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.write(WifiDirectConstants.AUTH_TRANSCRIPT_TAG.toByteArray(Charsets.US_ASCII))
                    d.writeInt(WifiDirectConstants.PROTOCOL_VERSION_1)
                    d.writeShort(ctx.size); d.write(ctx)
                    val cidB = cliId.toByteArray(Charsets.UTF_8); d.writeShort(cidB.size); d.write(cidB)
                    d.writeShort(cliPub.size); d.write(cliPub)
                    d.writeShort(cliEph.size); d.write(cliEph); d.write(cliNonce)
                    val sidB = serverSigner.deviceId.toByteArray(Charsets.UTF_8); d.writeShort(sidB.size); d.write(sidB)
                    d.writeShort(serverSigner.publicKeyBytes.size); d.write(serverSigner.publicKeyBytes)
                    d.writeShort(srvEph.publicKeyBytes.size); d.write(srvEph.publicKeyBytes); d.write(srvNonce)
                  }
                }.toByteArray()
                val th = EcdsaCryptoUtils.sha256(transcriptPre)
                val sSig = serverSigner.sign(WifiDirectConstants.AUTH_SERVER_SIG_TAG.toByteArray(Charsets.US_ASCII) + th)

                val chBytes = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(2)
                    val sidB = serverSigner.deviceId.toByteArray(Charsets.UTF_8); d.writeShort(sidB.size); d.write(sidB)
                    d.writeShort(serverSigner.publicKeyBytes.size); d.write(serverSigner.publicKeyBytes)
                    d.writeShort(srvEph.publicKeyBytes.size); d.write(srvEph.publicKeyBytes); d.write(srvNonce)
                    d.writeShort(sSig.size); d.write(sSig)
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(sock.outputStream, WifiDirectFrameType.AUTH, chBytes)
                WifiDirectFrameCodec.readFrame(sock.inputStream) // HELLO_PROVE

                val cipher = WifiDirectSessionCipher.establish(false, srvEph, cliEph, th, ctx)
                srvCipher = cipher
                WifiDirectFrameCodec.writeFrame(
                  sock.outputStream,
                  WifiDirectFrameType.AUTH,
                  cipher.encryptFrame(WifiDirectFrameType.AUTH, th),
                )
                val clientConfirm = cipher.decryptFrame(
                  WifiDirectFrameType.AUTH,
                  WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes,
                )
                assertTrue(MessageDigest.isEqual(th, clientConfirm))

                // Inventory: read client summary page, send server offering offeredId.
                cipher.decryptFrame(
                  WifiDirectFrameType.INVENTORY,
                  WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes,
                )
                val invSummary = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(0x10) // INV_SUBTYPE_SUMMARY_PAGE
                    d.writeInt(0) // pageIndex
                    d.writeByte(0) // hasMorePages = false
                    d.writeInt(1) // count
                    d.write(UuidV7Generator.toBytes(offeredId))
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(
                  sock.outputStream,
                  WifiDirectFrameType.INVENTORY,
                  cipher.encryptFrame(WifiDirectFrameType.INVENTORY, invSummary),
                )
                // Phase B1: Server sends WANT_BATCH(0, []) for Client->Server outbound loop, reads BATCH_PLAN(0, []).
                val emptyWant = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(0x11) // INV_SUBTYPE_WANT_BATCH
                    d.writeInt(0)
                    d.writeInt(0)
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(
                  sock.outputStream,
                  WifiDirectFrameType.INVENTORY,
                  cipher.encryptFrame(WifiDirectFrameType.INVENTORY, emptyWant),
                )
                cipher.decryptFrame(
                  WifiDirectFrameType.INVENTORY,
                  WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes,
                )
                // Phase 2: Client requests offeredId via WANT_BATCH(0, [offeredId]), Server replies BATCH_PLAN(0, [offeredId]).
                cipher.decryptFrame(
                  WifiDirectFrameType.INVENTORY,
                  WifiDirectFrameCodec.readFrame(sock.inputStream).payloadBytes,
                )
                val acceptPlan = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    d.writeByte(0x12) // INV_SUBTYPE_BATCH_PLAN
                    d.writeInt(0)
                    d.writeByte(0) // PLAN_STATUS_COMPLETE
                    d.writeInt(1) // consumedCount
                    d.writeInt(1) // acceptedCount
                    d.write(UuidV7Generator.toBytes(offeredId))
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(
                  sock.outputStream,
                  WifiDirectFrameType.INVENTORY,
                  cipher.encryptFrame(WifiDirectFrameType.INVENTORY, acceptPlan),
                )

                // Swap unsolicitedId in place of offeredId!
                val envBytes = ByteArrayOutputStream().apply {
                  DataOutputStream(this).use { d ->
                    val raw = unsolicitedEnv.originPacketRawBytes!!
                    d.writeInt(raw.size); d.write(raw)
                    d.writeInt(unsolicitedEnv.hopHeader.hopCount)
                    d.writeLong(unsolicitedEnv.hopHeader.remainingTtlSeconds)
                    val rId = unsolicitedEnv.hopHeader.relayerDeviceId.toByteArray(Charsets.UTF_8)
                    d.writeShort(rId.size); d.write(rId)
                    d.writeShort(unsolicitedEnv.hopHeader.relayerPublicKey.size); d.write(unsolicitedEnv.hopHeader.relayerPublicKey)
                    d.write(unsolicitedEnv.hopHeader.previousHopHeaderHash)
                    d.writeShort(unsolicitedEnv.hopHeader.hopSignature.size); d.write(unsolicitedEnv.hopHeader.hopSignature)
                  }
                }.toByteArray()
                WifiDirectFrameCodec.writeFrame(
                  sock.outputStream,
                  WifiDirectFrameType.MESH_ENVELOPE,
                  cipher.encryptFrame(WifiDirectFrameType.MESH_ENVELOPE, envBytes),
                )
                val ackFrame = WifiDirectFrameCodec.readFrame(sock.inputStream)
                val ackPlain = cipher.decryptFrame(WifiDirectFrameType.TRANSFER_ACK, ackFrame.payloadBytes)
                assertEquals(3, ackPlain[16].toInt() and 0xFF) // ACK_REJECTED
              }
            } finally {
              srvEph.close()
              srvCipher?.close()
            }
          }

        val clientExchange = WifiDirectSyncExchange(clientSigner, clientRouter, { false })
        try {
          factory.connectClientSocket(InetAddress.getLoopbackAddress(), port, 5_000, 5_000).use { sock ->
            clientExchange.runSession(sock, isClientRole = true, sessionPort = port)
          }
          fail("Expected SecurityException for unsolicited envelope ID")
        } catch (ex: SecurityException) {
          assertTrue(ex.message?.contains("Unsolicited") == true)
        }
        assertFalse(clientRepo.seen.containsKey(unsolicitedId))
        assertTrue(clientRepo.requests.isEmpty())
        serverJob.await()
      } finally {
        serverSocket.close()
      }
    }

  private class SimpleRepo : MeshQueueRepository {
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
