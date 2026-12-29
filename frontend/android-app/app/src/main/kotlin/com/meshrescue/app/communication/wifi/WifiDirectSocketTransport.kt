package com.meshrescue.app.communication.wifi

import com.meshrescue.app.communication.bluetooth.EphemeralEcdhKeyPair
import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import com.meshrescue.app.communication.messaging.EcdsaCryptoUtils
import com.meshrescue.app.communication.messaging.IncomingMessageOutcome
import com.meshrescue.app.communication.messaging.MeshEnvelope
import com.meshrescue.app.communication.messaging.MeshRouter
import com.meshrescue.app.communication.messaging.MessageSigner
import com.meshrescue.app.communication.messaging.MutableHopHeader
import com.meshrescue.app.core.common.UuidV7Generator
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class WifiDirectWireFrame(
  val frameType: WifiDirectFrameType,
  val protocolVersion: Int,
  val payloadBytes: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is WifiDirectWireFrame) return false
    return frameType == other.frameType &&
      protocolVersion == other.protocolVersion &&
      payloadBytes.contentEquals(other.payloadBytes)
  }

  override fun hashCode(): Int {
    var result = frameType.hashCode()
    result = 31 * result + protocolVersion
    result = 31 * result + payloadBytes.contentHashCode()
    return result
  }
}

/**
 * Strict bounded binary TCP frame codec for Wi-Fi Direct (`[2B MR | 1B type | 1B version | 4B len | payload | 4B CRC32]`).
 * Validates length bounds BEFORE allocating payload buffers and verifies CRC32 before decoding.
 */
object WifiDirectFrameCodec {
  fun maxPayloadBytesFor(frameType: WifiDirectFrameType): Int =
    when (frameType) {
      WifiDirectFrameType.AUTH,
      WifiDirectFrameType.INVENTORY,
      WifiDirectFrameType.TRANSFER_ACK,
      -> WifiDirectConstants.MAX_CONTROL_PAYLOAD_BYTES
      WifiDirectFrameType.MESH_ENVELOPE -> WifiDirectConstants.MAX_ENCRYPTED_ENVELOPE_BYTES
    }

  fun writeFrame(
    out: DataOutputStream,
    frameType: WifiDirectFrameType,
    payloadBytes: ByteArray,
    protocolVersion: Int = WifiDirectConstants.PROTOCOL_VERSION_1,
  ) {
    require(protocolVersion == WifiDirectConstants.PROTOCOL_VERSION_1) {
      "Unsupported Wi-Fi Direct protocol version: $protocolVersion"
    }
    val maxPayload = maxPayloadBytesFor(frameType)
    require(payloadBytes.isNotEmpty() && payloadBytes.size <= maxPayload) {
      "Wi-Fi Direct frame size ${payloadBytes.size} out of bounds for $frameType (1..$maxPayload)"
    }

    val header = ByteArray(WifiDirectConstants.FRAME_HEADER_BYTES)
    ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).apply {
      put(WifiDirectConstants.FRAME_MAGIC_0)
      put(WifiDirectConstants.FRAME_MAGIC_1)
      put(frameType.code)
      put((protocolVersion and 0xFF).toByte())
      putInt(payloadBytes.size)
    }

    val crc = CRC32()
    crc.update(header, 0, header.size)
    crc.update(payloadBytes, 0, payloadBytes.size)

    out.write(header)
    out.write(payloadBytes)
    out.writeInt(crc.value.toInt())
    out.flush()
  }

  fun readFrame(input: DataInputStream): WifiDirectWireFrame {
    val header = ByteArray(WifiDirectConstants.FRAME_HEADER_BYTES)
    input.readFully(header)

    require(
      header[0] == WifiDirectConstants.FRAME_MAGIC_0 &&
        header[1] == WifiDirectConstants.FRAME_MAGIC_1,
    ) {
      "Invalid Wi-Fi Direct frame magic"
    }

    val frameType =
      WifiDirectFrameType.fromCodeOrNull(header[2])
        ?: throw IllegalArgumentException("Unknown Wi-Fi Direct frame type: 0x${(header[2].toInt() and 0xFF).toString(16)}")

    val version = header[3].toInt() and 0xFF
    require(version == WifiDirectConstants.PROTOCOL_VERSION_1) {
      "Unsupported Wi-Fi Direct protocol version: $version"
    }

    val payloadLength = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).int
    val maxPayload = maxPayloadBytesFor(frameType)
    require(payloadLength in 1..maxPayload) {
      "Declared Wi-Fi Direct payload length $payloadLength out of bounds for $frameType (1..$maxPayload)"
    }

    // Only allocate payload buffer AFTER length, type, magic, and version pass strict bounds.
    val payload = ByteArray(payloadLength)
    input.readFully(payload)
    val expectedCrc = input.readInt()

    val crc = CRC32()
    crc.update(header, 0, header.size)
    crc.update(payload, 0, payload.size)
    require(crc.value.toInt() == expectedCrc) {
      "Wi-Fi Direct frame CRC32 mismatch"
    }

    return WifiDirectWireFrame(
      frameType = frameType,
      protocolVersion = version,
      payloadBytes = payload,
    )
  }
}

/**
 * Authenticated ECDH + HKDF-SHA-256 + AES-256-GCM session cipher bound to a single Wi-Fi Direct
 * TCP socket connection (`<= 65_536 B` plaintext envelopes, `<= 2 MB` session batch, `<= 2_048` frames).
 */
class WifiDirectSessionCipher private constructor(
  private val isClientRole: Boolean,
  private val outboundKeyBytes: ByteArray,
  private val inboundKeyBytes: ByteArray,
  private val outboundPrefix: ByteArray,
  private val inboundPrefix: ByteArray,
  private val transcriptHash: ByteArray,
  private val sessionKeyId: ByteArray,
) : Closeable {
  private val lock = Any()
  private var closed: Boolean = false
  private var outboundCounter: Long = 0L
  private var inboundExpectedCounter: Long = 0L
  private var totalBytesSent: Int = 0
  private var totalBytesReceived: Int = 0

  fun remainingOutboundBytes(maxSessionBytes: Int): Int =
    synchronized(lock) {
      maxOf(0, maxSessionBytes - totalBytesSent)
    }

  fun remainingInboundBytes(maxSessionBytes: Int): Int =
    synchronized(lock) {
      maxOf(0, maxSessionBytes - totalBytesReceived)
    }

  fun remainingOutboundFrames(): Int =
    synchronized(lock) {
      maxOf(0, (WifiDirectConstants.MAX_FRAMES_PER_SESSION - outboundCounter).toInt())
    }

  fun remainingInboundFrames(): Int =
    synchronized(lock) {
      maxOf(0, (WifiDirectConstants.MAX_FRAMES_PER_SESSION - inboundExpectedCounter).toInt())
    }

  fun encryptFrame(
    frameType: WifiDirectFrameType,
    plaintext: ByteArray,
    maxSessionBytes: Int = WifiDirectConstants.MAX_SESSION_BATCH_BYTES,
  ): ByteArray =
    synchronized(lock) {
      check(!closed) { "WifiDirectSessionCipher is closed" }
      check(outboundCounter < WifiDirectConstants.MAX_FRAMES_PER_SESSION) {
        "MAX_FRAMES_PER_SESSION exceeded on Wi-Fi Direct link"
      }
      val effectiveCap = minOf(maxSessionBytes, WifiDirectConstants.MAX_SESSION_BATCH_BYTES)
      val estimatedEncryptedSize = plaintext.size + WifiDirectConstants.AES_GCM_NONCE_BYTES + WifiDirectConstants.AES_GCM_TAG_BYTES
      val nextTotalSent = totalBytesSent.toLong() + estimatedEncryptedSize.toLong()
      require(nextTotalSent <= effectiveCap) {
        "Wi-Fi Direct outbound session batch limit exceeded ($nextTotalSent > $effectiveCap)"
      }
      val counter = outboundCounter++
      val nonce = buildNonce(outboundPrefix, counter)
      val aad = buildAad(sessionKeyId, transcriptHash, outboundPrefix, counter, frameType)

      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(
        Cipher.ENCRYPT_MODE,
        SecretKeySpec(outboundKeyBytes, "AES"),
        GCMParameterSpec(WifiDirectConstants.AES_GCM_TAG_BITS, nonce),
      )
      cipher.updateAAD(aad)
      val encrypted = cipher.doFinal(plaintext)

      totalBytesSent = nextTotalSent.toInt()
      ByteArray(WifiDirectConstants.AES_GCM_NONCE_BYTES + encrypted.size).also { out ->
        System.arraycopy(nonce, 0, out, 0, WifiDirectConstants.AES_GCM_NONCE_BYTES)
        System.arraycopy(encrypted, 0, out, WifiDirectConstants.AES_GCM_NONCE_BYTES, encrypted.size)
      }
    }

  fun decryptFrame(
    frameType: WifiDirectFrameType,
    encryptedPayload: ByteArray,
    maxSessionBytes: Int = WifiDirectConstants.MAX_SESSION_BATCH_BYTES,
  ): ByteArray =
    synchronized(lock) {
      check(!closed) { "WifiDirectSessionCipher is closed" }
      val minSize = WifiDirectConstants.AES_GCM_NONCE_BYTES + WifiDirectConstants.AES_GCM_TAG_BYTES + 1
      require(encryptedPayload.size >= minSize) {
        "Encrypted Wi-Fi Direct frame too small: ${encryptedPayload.size}"
      }
      val effectiveCap = minOf(maxSessionBytes, WifiDirectConstants.MAX_SESSION_BATCH_BYTES)
      val nextTotalBytes = totalBytesReceived.toLong() + encryptedPayload.size.toLong()
      require(nextTotalBytes <= effectiveCap) {
        "Wi-Fi Direct session batch limit exceeded ($nextTotalBytes > $effectiveCap)"
      }
      check(inboundExpectedCounter < WifiDirectConstants.MAX_FRAMES_PER_SESSION) {
        "MAX_FRAMES_PER_SESSION exceeded on inbound Wi-Fi Direct link"
      }

      val nonce = encryptedPayload.copyOfRange(0, WifiDirectConstants.AES_GCM_NONCE_BYTES)
      val expectedCounter = inboundExpectedCounter
      val expectedNonce = buildNonce(inboundPrefix, expectedCounter)
      if (!MessageDigest.isEqual(nonce, expectedNonce)) {
        throw GeneralSecurityException("Wi-Fi Direct nonce/counter mismatch or replay detected")
      }

      val aad = buildAad(sessionKeyId, transcriptHash, inboundPrefix, expectedCounter, frameType)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(
        Cipher.DECRYPT_MODE,
        SecretKeySpec(inboundKeyBytes, "AES"),
        GCMParameterSpec(WifiDirectConstants.AES_GCM_TAG_BITS, nonce),
      )
      cipher.updateAAD(aad)
      val plaintext = cipher.doFinal(
        encryptedPayload,
        WifiDirectConstants.AES_GCM_NONCE_BYTES,
        encryptedPayload.size - WifiDirectConstants.AES_GCM_NONCE_BYTES,
      )
      inboundExpectedCounter++
      totalBytesReceived = nextTotalBytes.toInt()
      plaintext
    }

  override fun close() {
    synchronized(lock) {
      if (closed) return
      closed = true
      outboundKeyBytes.fill(0)
      inboundKeyBytes.fill(0)
      transcriptHash.fill(0)
      sessionKeyId.fill(0)
    }
  }

  companion object {
    fun establish(
      isClientRole: Boolean,
      localEphemeral: EphemeralEcdhKeyPair,
      peerEphemeralPublicKey: ByteArray,
      transcriptHash: ByteArray,
      sessionContext: ByteArray,
    ): WifiDirectSessionCipher {
      val shared = localEphemeral.agreeSharedSecret(peerEphemeralPublicKey)
      val prk = hkdfExtract(salt = transcriptHash, ikm = shared)
      shared.fill(0)

      val c2sInfo = WifiDirectConstants.HKDF_C2S_KEY_INFO.toByteArray(Charsets.US_ASCII) + sessionContext
      val s2cInfo = WifiDirectConstants.HKDF_S2C_KEY_INFO.toByteArray(Charsets.US_ASCII) + sessionContext
      val idInfo = WifiDirectConstants.HKDF_SESSION_ID_INFO.toByteArray(Charsets.US_ASCII) + sessionContext

      val kC2S = hkdfExpand(prk, c2sInfo, WifiDirectConstants.AES_KEY_BYTES)
      val kS2C = hkdfExpand(prk, s2cInfo, WifiDirectConstants.AES_KEY_BYTES)
      val keyId = hkdfExpand(prk, idInfo, 8)
      prk.fill(0)

      val c2sPrefix = WifiDirectConstants.DIRECTION_PREFIX_C2S.toByteArray(Charsets.US_ASCII)
      val s2cPrefix = WifiDirectConstants.DIRECTION_PREFIX_S2C.toByteArray(Charsets.US_ASCII)

      return WifiDirectSessionCipher(
        isClientRole = isClientRole,
        outboundKeyBytes = if (isClientRole) kC2S else kS2C,
        inboundKeyBytes = if (isClientRole) kS2C else kC2S,
        outboundPrefix = if (isClientRole) c2sPrefix else s2cPrefix,
        inboundPrefix = if (isClientRole) s2cPrefix else c2sPrefix,
        transcriptHash = transcriptHash.copyOf(),
        sessionKeyId = keyId,
      )
    }

    private fun buildNonce(
      prefix4: ByteArray,
      counter: Long,
    ): ByteArray =
      ByteArray(WifiDirectConstants.AES_GCM_NONCE_BYTES).also { out ->
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply {
          put(prefix4)
          putLong(counter)
        }
      }

    private fun buildAad(
      sessionKeyId: ByteArray,
      transcriptHash: ByteArray,
      directionPrefix: ByteArray,
      counter: Long,
      frameType: WifiDirectFrameType,
    ): ByteArray {
      val tag = WifiDirectConstants.POST_HANDSHAKE_AAD_TAG.toByteArray(Charsets.US_ASCII)
      return ByteArray(tag.size + sessionKeyId.size + transcriptHash.size + directionPrefix.size + 8 + 1).also { out ->
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply {
          put(tag)
          put(sessionKeyId)
          put(transcriptHash)
          put(directionPrefix)
          putLong(counter)
          put(frameType.code)
        }
      }
    }

    private fun hkdfExtract(
      salt: ByteArray,
      ikm: ByteArray,
    ): ByteArray {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(salt, "HmacSHA256"))
      return mac.doFinal(ikm)
    }

    private fun hkdfExpand(
      prk: ByteArray,
      info: ByteArray,
      length: Int,
    ): ByteArray {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(prk, "HmacSHA256"))
      val out = ByteArray(length)
      var prev = ByteArray(0)
      var offset = 0
      var block = 1
      while (offset < length) {
        mac.reset()
        mac.update(prev)
        mac.update(info)
        mac.update(block.toByte())
        prev = mac.doFinal()
        val copyLen = minOf(prev.size, length - offset)
        System.arraycopy(prev, 0, out, offset, copyLen)
        offset += copyLen
        block++
      }
      prev.fill(0)
      return out
    }
  }
}

/**
 * Result of executing an authenticated, encrypted Wi-Fi Direct TCP sync session.
 */
data class WifiDirectSyncOutcome(
  val verifiedPeerDeviceId: String,
  val sentMessagesCount: Int,
  val receivedMessagesCount: Int,
  val rejectedMessagesCount: Int = 0,
  val deferredBySessionLimit: Boolean = false,
  val pagesExchanged: Int = 0,
  val batchesCompleted: Int = 0,
)

/**
 * Abstraction for opening client & server TCP sockets (using real `java.net.Socket` /
 * `java.net.ServerSocket` in production and deterministic loopback sockets in JVM tests).
 */
interface WifiDirectSocketFactory {
  fun openServerSocket(
    port: Int,
    backlog: Int,
    bindAddress: InetAddress? = null,
  ): WifiDirectServerSocketHandle

  fun connectClientSocket(
    host: InetAddress,
    port: Int,
    connectTimeoutMs: Int,
    readTimeoutMs: Int,
  ): WifiDirectSocketHandle
}

interface WifiDirectServerSocketHandle : Closeable {
  val localPort: Int
  fun accept(acceptTimeoutMs: Int): WifiDirectSocketHandle
}

interface WifiDirectSocketHandle : Closeable {
  val inputStream: DataInputStream
  val outputStream: DataOutputStream
  fun setReadTimeout(timeoutMs: Int)
}

class JavaNetWifiDirectSocketFactory : WifiDirectSocketFactory {
  override fun openServerSocket(
    port: Int,
    backlog: Int,
    bindAddress: InetAddress?,
  ): WifiDirectServerSocketHandle {
    val serverSocket = ServerSocket(port, backlog, bindAddress)
    return object : WifiDirectServerSocketHandle {
      override val localPort: Int
        get() = serverSocket.localPort

      override fun accept(acceptTimeoutMs: Int): WifiDirectSocketHandle {
        serverSocket.soTimeout = acceptTimeoutMs
        val accepted = serverSocket.accept()
        accepted.tcpNoDelay = true
        return wrapJavaSocket(accepted)
      }

      override fun close() {
        try {
          serverSocket.close()
        } catch (_: Exception) {
          // Best-effort close.
        }
      }
    }
  }

  override fun connectClientSocket(
    host: InetAddress,
    port: Int,
    connectTimeoutMs: Int,
    readTimeoutMs: Int,
  ): WifiDirectSocketHandle {
    val socket = Socket()
    try {
      socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
      socket.tcpNoDelay = true
      socket.soTimeout = readTimeoutMs
      return wrapJavaSocket(socket)
    } catch (t: Throwable) {
      try {
        socket.close()
      } catch (_: Exception) {
        // Ignore close failure after failed connect.
      }
      throw t
    }
  }

  private fun wrapJavaSocket(socket: Socket): WifiDirectSocketHandle {
    val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    return object : WifiDirectSocketHandle {
      override val inputStream: DataInputStream = input
      override val outputStream: DataOutputStream = output

      override fun setReadTimeout(timeoutMs: Int) {
        socket.soTimeout = timeoutMs
      }

      override fun close() {
        try {
          input.close()
        } catch (_: Exception) {
          // Ignore close errors.
        }
        try {
          output.close()
        } catch (_: Exception) {
          // Ignore close errors.
        }
        try {
          socket.close()
        } catch (_: Exception) {
          // Ignore close errors.
        }
      }
    }
  }
}

/**
 * Executes mutual ECDSA + ephemeral ECDH authentication and encrypted `MeshRouter` bulk batch
 * synchronization over a connected [WifiDirectSocketHandle].
 *
 * Security invariants:
 * - Connection to a Wi-Fi Direct group/IP address never establishes peer identity.
 * - Peer identity is accepted only after mutual ECDSA signature verification over the canonical
 *   transcript (`MR_WFD_TRANSCRIPT_V1`) binding both ephemeral ECDH keys, nonces, and roles.
 * - Envelopes preserve `originPacketRawBytes` verbatim (`<= 65_536 B`) and pass strictly through
 *   `MeshRouter.processIncomingEnvelope(...)`.
 */
class WifiDirectSyncExchange(
  private val identitySigner: MessageSigner,
  private val meshRouter: MeshRouter,
  private val isMessageAlreadyKnown: suspend (String) -> Boolean,
  private val secureRandom: SecureRandom = SecureRandom(),
  private val retryCountsProvider: suspend () -> Map<String, Int> = { emptyMap() },
  private val inventoryPageSize: Int = WifiDirectConstants.DEFAULT_INVENTORY_PAGE_SIZE,
  private val maxInventoryPages: Int = WifiDirectConstants.MAX_INVENTORY_PAGES_PER_SESSION,
  private val transferBatchSize: Int = WifiDirectConstants.DEFAULT_TRANSFER_BATCH_SIZE,
  private val maxBatchPayloadBytes: Int = WifiDirectConstants.DEFAULT_MAX_BATCH_BYTES,
  private val maxSessionBatchBytes: Int = WifiDirectConstants.MAX_SESSION_BATCH_BYTES,
  private val maxMessageRetryCount: Int = WifiDirectConstants.MAX_TRANSFER_RETRIES_PER_MESSAGE,
) {
  init {
    require(inventoryPageSize in 1..WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
      "inventoryPageSize out of bounds: $inventoryPageSize"
    }
    require(maxInventoryPages in 1..WifiDirectConstants.MAX_INVENTORY_PAGES_PER_SESSION) {
      "maxInventoryPages out of bounds: $maxInventoryPages"
    }
    require(transferBatchSize in 1..WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
      "transferBatchSize out of bounds: $transferBatchSize"
    }
    require(maxBatchPayloadBytes in 1..WifiDirectConstants.MAX_SESSION_BATCH_BYTES) {
      "maxBatchPayloadBytes out of bounds: $maxBatchPayloadBytes"
    }
    require(maxSessionBatchBytes in 1..WifiDirectConstants.MAX_SESSION_BATCH_BYTES) {
      "maxSessionBatchBytes out of bounds: $maxSessionBatchBytes"
    }
    require(maxMessageRetryCount >= 1) {
      "maxMessageRetryCount must be >= 1, was $maxMessageRetryCount"
    }
  }

  suspend fun runSession(
    socket: WifiDirectSocketHandle,
    isClientRole: Boolean,
    sessionPort: Int,
  ): WifiDirectSyncOutcome {
    socket.setReadTimeout(WifiDirectConstants.HANDSHAKE_TIMEOUT_MS.toInt())
    val sessionContext = buildSessionContext(sessionPort)
    val localEphemeral = EphemeralEcdhKeyPair.generate()
    var cipher: WifiDirectSessionCipher? = null

    try {
      val (verifiedPeerId, establishedCipher) =
        performMutualHandshake(
          socket = socket,
          isClientRole = isClientRole,
          localEphemeral = localEphemeral,
          sessionContext = sessionContext,
        )
      cipher = establishedCipher
      socket.setReadTimeout(WifiDirectConstants.SOCKET_READ_TIMEOUT_MS.toInt())

      // Prepare bounded active outbound inventory for this peer (respecting retry ceiling).
      val retryCounts = runCatching { retryCountsProvider() }.getOrDefault(emptyMap())
      val inventoryLimit = minOf(WifiDirectConstants.MAX_SESSION_INVENTORY_IDS, inventoryPageSize * maxInventoryPages)
      val batch = meshRouter.getNextOutboundBatch(limit = inventoryLimit)
      val eligibleById = LinkedHashMap<String, MeshEnvelope>()
      for (env in batch) {
        val msgId = env.originPacket.messageId
        val retryCount = retryCounts[msgId] ?: 0
        if (retryCount >= maxMessageRetryCount) continue
        if (meshRouter.shouldSendToPeer(msgId, verifiedPeerId) && !eligibleById.containsKey(msgId)) {
          eligibleById[msgId] = env
        }
      }

      // Exchange paginated inventories symmetrically (Client -> Server pages, then Server -> Client pages).
      val localIds = eligibleById.keys.toList()
      val (peerOfferedIds, pagesExchanged) =
        if (isClientRole) {
          val sentPages = sendInventoryPages(socket, establishedCipher, localIds)
          val (receivedIds, recPages) = receiveInventoryPages(socket, establishedCipher)
          receivedIds to (sentPages + recPages)
        } else {
          val (receivedIds, recPages) = receiveInventoryPages(socket, establishedCipher)
          val sentPages = sendInventoryPages(socket, establishedCipher, localIds)
          receivedIds to (recPages + sentPages)
        }

      // Reconcile strictly missing IDs (already deduplicated across pages).
      val wantedFromPeer = peerOfferedIds.filter { msgId -> !isMessageAlreadyKnown(msgId) }

      // Multi-batch bidirectional transfers honoring batch, session-byte, and frame limits.
      var sentCount = 0
      var receivedCount = 0
      var rejectedCount = 0
      var deferredByLimit = false
      var batchesCompleted = 0

      if (isClientRole) {
        val outStats =
          runOutboundSyncLoop(
            socket = socket,
            cipher = establishedCipher,
            eligibleById = eligibleById,
            verifiedPeerId = verifiedPeerId,
            retryCounts = retryCounts,
          )
        sentCount += outStats.transferred
        rejectedCount += outStats.rejected
        deferredByLimit = deferredByLimit || outStats.deferredByLimit
        batchesCompleted += outStats.batches

        val inStats =
          runInboundSyncLoop(
            socket = socket,
            cipher = establishedCipher,
            wantedFromPeer = wantedFromPeer,
          )
        receivedCount += inStats.transferred
        rejectedCount += inStats.rejected
        deferredByLimit = deferredByLimit || inStats.deferredByLimit
        batchesCompleted += inStats.batches
      } else {
        val inStats =
          runInboundSyncLoop(
            socket = socket,
            cipher = establishedCipher,
            wantedFromPeer = wantedFromPeer,
          )
        receivedCount += inStats.transferred
        rejectedCount += inStats.rejected
        deferredByLimit = deferredByLimit || inStats.deferredByLimit
        batchesCompleted += inStats.batches

        val outStats =
          runOutboundSyncLoop(
            socket = socket,
            cipher = establishedCipher,
            eligibleById = eligibleById,
            verifiedPeerId = verifiedPeerId,
            retryCounts = retryCounts,
          )
        sentCount += outStats.transferred
        rejectedCount += outStats.rejected
        deferredByLimit = deferredByLimit || outStats.deferredByLimit
        batchesCompleted += outStats.batches
      }

      return WifiDirectSyncOutcome(
        verifiedPeerDeviceId = verifiedPeerId,
        sentMessagesCount = sentCount,
        receivedMessagesCount = receivedCount,
        rejectedMessagesCount = rejectedCount,
        deferredBySessionLimit = deferredByLimit,
        pagesExchanged = pagesExchanged,
        batchesCompleted = batchesCompleted,
      )
    } finally {
      localEphemeral.close()
      cipher?.close()
    }
  }

  private fun performMutualHandshake(
    socket: WifiDirectSocketHandle,
    isClientRole: Boolean,
    localEphemeral: EphemeralEcdhKeyPair,
    sessionContext: ByteArray,
  ): Pair<String, WifiDirectSessionCipher> {
    val localNonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES).also { secureRandom.nextBytes(it) }

    return if (isClientRole) {
      // 1. Client -> Server: HELLO_INIT
      val initBytes = encodeHelloInit(
        deviceId = identitySigner.deviceId,
        identityPub = identitySigner.publicKeyBytes,
        ephemeralPub = localEphemeral.publicKeyBytes,
        nonce = localNonce,
        sessionContext = sessionContext,
      )
      WifiDirectFrameCodec.writeFrame(socket.outputStream, WifiDirectFrameType.AUTH, initBytes)

      // 2. Server -> Client: HELLO_CHALLENGE
      val challengeFrame = WifiDirectFrameCodec.readFrame(socket.inputStream)
      require(challengeFrame.frameType == WifiDirectFrameType.AUTH) { "Expected AUTH challenge" }
      val challenge = decodeHelloChallenge(challengeFrame.payloadBytes)
      require(challenge.deviceId != identitySigner.deviceId) { "Peer claimed local deviceId" }
      require(EcdsaCryptoUtils.deriveDeviceId(challenge.identityPub) == challenge.deviceId) {
        "Peer identity key hash mismatch"
      }

      val transcriptHash = computeTranscriptHash(
        sessionContext = sessionContext,
        clientDeviceId = identitySigner.deviceId,
        clientIdentityPub = identitySigner.publicKeyBytes,
        clientEphPub = localEphemeral.publicKeyBytes,
        clientNonce = localNonce,
        serverDeviceId = challenge.deviceId,
        serverIdentityPub = challenge.identityPub,
        serverEphPub = challenge.ephemeralPub,
        serverNonce = challenge.nonce,
      )

      val serverPreImage =
        WifiDirectConstants.AUTH_SERVER_SIG_TAG.toByteArray(Charsets.US_ASCII) + transcriptHash
      if (
        !EcdsaCryptoUtils.verifySignature(
          data = serverPreImage,
          derSignature = challenge.signature,
          publicKeyDer = challenge.identityPub,
        )
      ) {
        throw SecurityException("Invalid Wi-Fi Direct server ECDSA signature")
      }

      // 3. Client -> Server: HELLO_PROVE
      val clientPreImage =
        WifiDirectConstants.AUTH_CLIENT_SIG_TAG.toByteArray(Charsets.US_ASCII) + transcriptHash
      val clientSig = identitySigner.sign(clientPreImage)
      WifiDirectFrameCodec.writeFrame(
        socket.outputStream,
        WifiDirectFrameType.AUTH,
        encodeHelloProve(clientSig),
      )

      val sessionCipher =
        WifiDirectSessionCipher.establish(
          isClientRole = true,
          localEphemeral = localEphemeral,
          peerEphemeralPublicKey = challenge.ephemeralPub,
          transcriptHash = transcriptHash,
          sessionContext = sessionContext,
        )

      try {
        // 4. Encrypted key-confirmation exchange.
        val confirmPayload = receiveEncrypted(socket, sessionCipher, WifiDirectFrameType.AUTH)
        require(MessageDigest.isEqual(confirmPayload, transcriptHash)) {
          "Wi-Fi Direct server confirm mismatch"
        }
        sendEncrypted(socket, sessionCipher, WifiDirectFrameType.AUTH, transcriptHash)
      } catch (t: Throwable) {
        sessionCipher.close()
        throw t
      }

      challenge.deviceId to sessionCipher
    } else {
      // 1. Server reads Client HELLO_INIT
      val initFrame = WifiDirectFrameCodec.readFrame(socket.inputStream)
      require(initFrame.frameType == WifiDirectFrameType.AUTH) { "Expected AUTH init" }
      val init = decodeHelloInit(initFrame.payloadBytes)
      require(init.deviceId != identitySigner.deviceId) { "Peer claimed local deviceId" }
      require(EcdsaCryptoUtils.deriveDeviceId(init.identityPub) == init.deviceId) {
        "Client identity key hash mismatch"
      }
      require(MessageDigest.isEqual(init.sessionContext, sessionContext)) {
        "Wi-Fi Direct sessionContext mismatch"
      }

      val transcriptHash = computeTranscriptHash(
        sessionContext = sessionContext,
        clientDeviceId = init.deviceId,
        clientIdentityPub = init.identityPub,
        clientEphPub = init.ephemeralPub,
        clientNonce = init.nonce,
        serverDeviceId = identitySigner.deviceId,
        serverIdentityPub = identitySigner.publicKeyBytes,
        serverEphPub = localEphemeral.publicKeyBytes,
        serverNonce = localNonce,
      )

      // 2. Server -> Client: HELLO_CHALLENGE
      val serverPreImage =
        WifiDirectConstants.AUTH_SERVER_SIG_TAG.toByteArray(Charsets.US_ASCII) + transcriptHash
      val serverSig = identitySigner.sign(serverPreImage)
      WifiDirectFrameCodec.writeFrame(
        socket.outputStream,
        WifiDirectFrameType.AUTH,
        encodeHelloChallenge(
          deviceId = identitySigner.deviceId,
          identityPub = identitySigner.publicKeyBytes,
          ephemeralPub = localEphemeral.publicKeyBytes,
          nonce = localNonce,
          signature = serverSig,
        ),
      )

      // 3. Server reads Client HELLO_PROVE
      val proveFrame = WifiDirectFrameCodec.readFrame(socket.inputStream)
      require(proveFrame.frameType == WifiDirectFrameType.AUTH) { "Expected AUTH prove" }
      val clientSig = decodeHelloProve(proveFrame.payloadBytes)
      val clientPreImage =
        WifiDirectConstants.AUTH_CLIENT_SIG_TAG.toByteArray(Charsets.US_ASCII) + transcriptHash
      if (
        !EcdsaCryptoUtils.verifySignature(
          data = clientPreImage,
          derSignature = clientSig,
          publicKeyDer = init.identityPub,
        )
      ) {
        throw SecurityException("Invalid Wi-Fi Direct client ECDSA signature")
      }

      val sessionCipher =
        WifiDirectSessionCipher.establish(
          isClientRole = false,
          localEphemeral = localEphemeral,
          peerEphemeralPublicKey = init.ephemeralPub,
          transcriptHash = transcriptHash,
          sessionContext = sessionContext,
        )

      try {
        // 4. Encrypted key-confirmation exchange.
        sendEncrypted(socket, sessionCipher, WifiDirectFrameType.AUTH, transcriptHash)
        val ackPayload = receiveEncrypted(socket, sessionCipher, WifiDirectFrameType.AUTH)
        require(MessageDigest.isEqual(ackPayload, transcriptHash)) {
          "Wi-Fi Direct client confirm ACK mismatch"
        }
      } catch (t: Throwable) {
        sessionCipher.close()
        throw t
      }

      init.deviceId to sessionCipher
    }
  }

  private data class DirectionSyncStats(
    val transferred: Int,
    val rejected: Int,
    val deferredByLimit: Boolean,
    val batches: Int,
  )

  private data class BatchSendStats(
    val sent: Int,
    val rejected: Int,
  )

  private data class BatchReceiveStats(
    val accepted: Int,
    val rejected: Int,
  )

  private fun sendInventoryPages(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    ids: List<String>,
  ): Int {
    val pages = if (ids.isEmpty()) listOf(emptyList()) else ids.chunked(inventoryPageSize)
    require(pages.size <= maxInventoryPages) {
      "Outbound inventory page count ${pages.size} exceeds cap $maxInventoryPages"
    }
    pages.forEachIndexed { pageIndex, pageIds ->
      val hasMore = pageIndex < pages.lastIndex
      sendEncrypted(
        socket,
        cipher,
        WifiDirectFrameType.INVENTORY,
        encodeInventorySummaryPage(pageIndex, hasMore, pageIds),
      )
    }
    return pages.size
  }

  private fun receiveInventoryPages(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
  ): Pair<List<String>, Int> {
    val deduplicatedIds = LinkedHashSet<String>()
    val maxTotalIds = WifiDirectConstants.MAX_SESSION_INVENTORY_IDS
    var expectedPageIndex = 0
    while (true) {
      if (expectedPageIndex >= maxInventoryPages) {
        throw SecurityException("Peer inventory exceeded $maxInventoryPages pages")
      }
      val page = decodeInventorySummaryPage(receiveEncrypted(socket, cipher, WifiDirectFrameType.INVENTORY))
      require(page.pageIndex == expectedPageIndex) {
        "Unexpected inventory pageIndex ${page.pageIndex} (expected $expectedPageIndex)"
      }
      for (id in page.ids) {
        if (deduplicatedIds.size >= maxTotalIds) {
          throw SecurityException("Peer inventory exceeded session ID cap $maxTotalIds")
        }
        deduplicatedIds.add(id)
      }
      expectedPageIndex++
      if (!page.hasMorePages) break
    }
    return deduplicatedIds.toList() to expectedPageIndex
  }

  private suspend fun runInboundSyncLoop(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    wantedFromPeer: List<String>,
  ): DirectionSyncStats {
    var cursor = 0
    var batchIndex = 0
    var totalAccepted = 0
    var totalRejected = 0
    var deferred = false

    while (batchIndex < WifiDirectConstants.MAX_BATCHES_PER_SESSION) {
      val remainingInboundBytes = cipher.remainingInboundBytes(maxSessionBatchBytes)
      val remainingOutboundBytes = cipher.remainingOutboundBytes(maxSessionBatchBytes)
      val canFitNextBatchFrames = cipher.remainingInboundFrames() >= 4 && cipher.remainingOutboundFrames() >= 4
      val endIdx = minOf(cursor + transferBatchSize, wantedFromPeer.size)
      val toRequest =
        if (cursor < wantedFromPeer.size &&
          canFitNextBatchFrames &&
          remainingInboundBytes > 512 &&
          remainingOutboundBytes > 256
        ) {
          wantedFromPeer.subList(cursor, endIdx)
        } else {
          if (cursor < wantedFromPeer.size) deferred = true
          emptyList()
        }

      sendEncrypted(
        socket,
        cipher,
        WifiDirectFrameType.INVENTORY,
        encodeWantBatch(batchIndex, toRequest),
      )

      val plan = decodeBatchPlan(receiveEncrypted(socket, cipher, WifiDirectFrameType.INVENTORY))
      require(plan.batchIndex == batchIndex) {
        "Unexpected BATCH_PLAN index ${plan.batchIndex} (expected $batchIndex)"
      }
      val requestedSet = toRequest.toSet()
      val seenPlanIds = HashSet<String>(plan.acceptedIds.size)
      for (plannedId in plan.acceptedIds) {
        if (plannedId !in requestedSet || !seenPlanIds.add(plannedId)) {
          throw SecurityException("Peer BATCH_PLAN contained unauthorized or duplicate ID $plannedId")
        }
      }
      require(plan.consumedCount in plan.acceptedIds.size..toRequest.size) {
        "Invalid BATCH_PLAN consumedCount ${plan.consumedCount} for batch size ${toRequest.size}"
      }

      if (toRequest.isEmpty()) {
        break
      }

      if (plan.acceptedIds.isNotEmpty()) {
        val batchStats =
          receiveEnvelopesAndSendAcks(
            socket = socket,
            cipher = cipher,
            expectedIds = seenPlanIds,
            expectedCount = plan.acceptedIds.size,
          )
        totalAccepted += batchStats.accepted
        totalRejected += batchStats.rejected
        batchIndex++
      } else {
        batchIndex++
      }

      when (plan.planStatus) {
        PLAN_STATUS_SESSION_CAP -> {
          deferred = true
          break
        }
        PLAN_STATUS_BATCH_CAP -> {
          require(plan.consumedCount > 0) { "BATCH_CAP plan made zero progress" }
          cursor += plan.consumedCount
        }
        else -> {
          cursor = endIdx
        }
      }

      if (cursor >= wantedFromPeer.size) {
        // Send empty terminal WANT_BATCH so sender exits loop symmetrically.
        sendEncrypted(
          socket,
          cipher,
          WifiDirectFrameType.INVENTORY,
          encodeWantBatch(batchIndex, emptyList()),
        )
        val termPlan = decodeBatchPlan(receiveEncrypted(socket, cipher, WifiDirectFrameType.INVENTORY))
        require(termPlan.batchIndex == batchIndex && termPlan.acceptedIds.isEmpty()) {
          "Invalid terminal BATCH_PLAN"
        }
        break
      }
    }

    return DirectionSyncStats(
      transferred = totalAccepted,
      rejected = totalRejected,
      deferredByLimit = deferred,
      batches = batchIndex,
    )
  }

  private suspend fun runOutboundSyncLoop(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    eligibleById: Map<String, MeshEnvelope>,
    verifiedPeerId: String,
    retryCounts: Map<String, Int>,
  ): DirectionSyncStats {
    val requestedByPeerInSession = HashSet<String>()
    var expectedBatchIndex = 0
    var totalSent = 0
    var totalRejected = 0
    var deferred = false
    var batchesCompleted = 0

    while (expectedBatchIndex < WifiDirectConstants.MAX_BATCHES_PER_SESSION) {
      val wantBatch = decodeWantBatch(receiveEncrypted(socket, cipher, WifiDirectFrameType.INVENTORY))
      require(wantBatch.batchIndex == expectedBatchIndex) {
        "Unexpected WANT_BATCH index ${wantBatch.batchIndex} (expected $expectedBatchIndex)"
      }
      if (wantBatch.requestedIds.isEmpty()) {
        sendEncrypted(
          socket,
          cipher,
          WifiDirectFrameType.INVENTORY,
          encodeBatchPlan(expectedBatchIndex, emptyList(), PLAN_STATUS_COMPLETE, 0),
        )
        break
      }

      val packedEnvelopes = ArrayList<Pair<MeshEnvelope, ByteArray>>()
      val packedIds = ArrayList<String>()
      var batchPlainBytes = 0L
      var cumulativeEncryptedNeeded = 0L
      val overheadBytes = WifiDirectConstants.AES_GCM_NONCE_BYTES + WifiDirectConstants.AES_GCM_TAG_BYTES
      // Reserve ~512B + 4 frames headroom for control/inventory continuation.
      val availableOutboundBytes = (cipher.remainingOutboundBytes(maxSessionBatchBytes) - 512).coerceAtLeast(0)
      val availableOutboundFrames = cipher.remainingOutboundFrames() - 3
      val availableInboundFrames = cipher.remainingInboundFrames() - 3
      var planStatus = PLAN_STATUS_COMPLETE
      var consumedCount = 0

      for (msgId in wantBatch.requestedIds) {
        val env =
          eligibleById[msgId]
            ?: throw SecurityException("Peer requested unauthorized or non-offered messageId: $msgId")
        if (msgId in requestedByPeerInSession) {
          throw SecurityException("Duplicate messageId $msgId in WANT_BATCH (batch $expectedBatchIndex)")
        }
        if (!meshRouter.shouldSendToPeer(msgId, verifiedPeerId)) {
          requestedByPeerInSession.add(msgId)
          consumedCount++
          continue
        }

        val wireBytes = encodeWireEnvelope(env)
        val encryptedSize = wireBytes.size.toLong() + overheadBytes.toLong()
        val framesNeeded = packedEnvelopes.size + 1

        val exceedsBatchCap = packedEnvelopes.isNotEmpty() && (batchPlainBytes + wireBytes.size > maxBatchPayloadBytes)
        val exceedsSessionBytes = cumulativeEncryptedNeeded + encryptedSize > availableOutboundBytes
        val exceedsFrames = framesNeeded > availableOutboundFrames || framesNeeded > availableInboundFrames

        if (exceedsSessionBytes || exceedsFrames) {
          planStatus = PLAN_STATUS_SESSION_CAP
          break
        }
        if (exceedsBatchCap) {
          planStatus = PLAN_STATUS_BATCH_CAP
          break
        }

        requestedByPeerInSession.add(msgId)
        packedEnvelopes.add(env to wireBytes)
        packedIds.add(msgId)
        consumedCount++
        batchPlainBytes += wireBytes.size
        cumulativeEncryptedNeeded += encryptedSize
      }

      sendEncrypted(
        socket,
        cipher,
        WifiDirectFrameType.INVENTORY,
        encodeBatchPlan(expectedBatchIndex, packedIds, planStatus, consumedCount),
      )

      if (packedEnvelopes.isNotEmpty()) {
        val batchStats = sendEnvelopesAndAwaitAcks(socket, cipher, packedEnvelopes, verifiedPeerId, retryCounts)
        totalSent += batchStats.sent
        totalRejected += batchStats.rejected
        batchesCompleted++
      }

      if (planStatus == PLAN_STATUS_SESSION_CAP) {
        deferred = true
        break
      }
      expectedBatchIndex++
    }

    return DirectionSyncStats(
      transferred = totalSent,
      rejected = totalRejected,
      deferredByLimit = deferred,
      batches = batchesCompleted,
    )
  }

  private suspend fun sendEnvelopesAndAwaitAcks(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    envelopesAndWire: List<Pair<MeshEnvelope, ByteArray>>,
    verifiedPeerDeviceId: String,
    retryCounts: Map<String, Int>,
  ): BatchSendStats {
    var sent = 0
    var rejected = 0
    for ((envelope, wireBytes) in envelopesAndWire) {
      val msgId = envelope.originPacket.messageId
      sendEncrypted(socket, cipher, WifiDirectFrameType.MESH_ENVELOPE, wireBytes)
      val ackPlain = receiveEncrypted(socket, cipher, WifiDirectFrameType.TRANSFER_ACK)
      val (ackedMsgId, acceptedStatus) = decodeTransferAck(ackPlain)
      require(ackedMsgId == msgId) { "Mismatched TRANSFER_ACK ID" }
      when (acceptedStatus) {
        ACK_ACCEPTED, ACK_DUPLICATE -> {
          meshRouter.recordPeerRelaySuccess(
            messageId = ackedMsgId,
            correlationRequestId = envelope.originPacket.correlationRequestId,
            peerDeviceId = verifiedPeerDeviceId,
            isLocalOrigin = envelope.originPacket.originDeviceId == identitySigner.deviceId,
          )
          sent++
        }
        else -> {
          rejected++
          val currentRetry = retryCounts[msgId] ?: 0
          if (currentRetry < maxMessageRetryCount) {
            meshRouter.scheduleTransferRetry(msgId, currentRetry)
          }
        }
      }
    }
    return BatchSendStats(sent = sent, rejected = rejected)
  }

  private suspend fun receiveEnvelopesAndSendAcks(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    expectedIds: Set<String>,
    expectedCount: Int,
  ): BatchReceiveStats {
    var acceptedCount = 0
    var rejectedCount = 0
    val receivedInBatch = HashSet<String>(expectedCount)
    repeat(expectedCount) {
      val plain = receiveEncrypted(socket, cipher, WifiDirectFrameType.MESH_ENVELOPE)
      val envelope = decodeWireEnvelope(plain)
      val msgId = envelope.originPacket.messageId
      if (msgId !in expectedIds || !receivedInBatch.add(msgId)) {
        sendEncrypted(
          socket,
          cipher,
          WifiDirectFrameType.TRANSFER_ACK,
          encodeTransferAck(msgId, ACK_REJECTED),
        )
        throw SecurityException("Unsolicited or duplicate message ID $msgId in Wi-Fi Direct batch")
      }
      val outcome = meshRouter.processIncomingEnvelope(envelope)
      val ackCode =
        when (outcome) {
          is IncomingMessageOutcome.Accepted -> {
            acceptedCount++
            ACK_ACCEPTED
          }
          is IncomingMessageOutcome.RejectedDuplicate -> ACK_DUPLICATE
          is IncomingMessageOutcome.RejectedExpired,
          is IncomingMessageOutcome.RejectedMaxHops,
          is IncomingMessageOutcome.RejectedInvalid,
          -> {
            rejectedCount++
            ACK_REJECTED
          }
        }
      sendEncrypted(
        socket,
        cipher,
        WifiDirectFrameType.TRANSFER_ACK,
        encodeTransferAck(msgId, ackCode),
      )
    }
    return BatchReceiveStats(accepted = acceptedCount, rejected = rejectedCount)
  }

  private fun sendEncrypted(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    frameType: WifiDirectFrameType,
    plaintext: ByteArray,
  ) {
    val encrypted = cipher.encryptFrame(frameType, plaintext, maxSessionBatchBytes)
    WifiDirectFrameCodec.writeFrame(socket.outputStream, frameType, encrypted)
  }

  private fun receiveEncrypted(
    socket: WifiDirectSocketHandle,
    cipher: WifiDirectSessionCipher,
    expectedType: WifiDirectFrameType,
  ): ByteArray {
    val frame = WifiDirectFrameCodec.readFrame(socket.inputStream)
    require(frame.frameType == expectedType) {
      "Expected encrypted $expectedType frame, got ${frame.frameType}"
    }
    return cipher.decryptFrame(expectedType, frame.payloadBytes, maxSessionBatchBytes)
  }

  private fun buildSessionContext(port: Int): ByteArray {
    val tag = WifiDirectConstants.SESSION_CONTEXT_TAG.toByteArray(Charsets.US_ASCII)
    return ByteArray(tag.size + 4).also { out ->
      ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply {
        put(tag)
        putInt(port)
      }
    }
  }

  private fun computeTranscriptHash(
    sessionContext: ByteArray,
    clientDeviceId: String,
    clientIdentityPub: ByteArray,
    clientEphPub: ByteArray,
    clientNonce: ByteArray,
    serverDeviceId: String,
    serverIdentityPub: ByteArray,
    serverEphPub: ByteArray,
    serverNonce: ByteArray,
  ): ByteArray {
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write(WifiDirectConstants.AUTH_TRANSCRIPT_TAG.toByteArray(Charsets.US_ASCII))
      out.writeInt(WifiDirectConstants.PROTOCOL_VERSION_1)
      writeBytes16(out, sessionContext, 128)
      writeString16(out, clientDeviceId, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
      writeBytes16(out, clientIdentityPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      writeBytes16(out, clientEphPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      out.write(clientNonce)
      writeString16(out, serverDeviceId, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
      writeBytes16(out, serverIdentityPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      writeBytes16(out, serverEphPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      out.write(serverNonce)
    }
    return MessageDigest.getInstance("SHA-256").digest(baos.toByteArray())
  }

  private data class ParsedInit(
    val deviceId: String,
    val identityPub: ByteArray,
    val ephemeralPub: ByteArray,
    val nonce: ByteArray,
    val sessionContext: ByteArray,
  )

  private data class ParsedChallenge(
    val deviceId: String,
    val identityPub: ByteArray,
    val ephemeralPub: ByteArray,
    val nonce: ByteArray,
    val signature: ByteArray,
  )

  private fun encodeHelloInit(
    deviceId: String,
    identityPub: ByteArray,
    ephemeralPub: ByteArray,
    nonce: ByteArray,
    sessionContext: ByteArray,
  ): ByteArray =
    ByteArrayOutputStream().also { baos ->
      DataOutputStream(baos).use { out ->
        out.writeByte(MSG_HELLO_INIT)
        writeString16(out, deviceId, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
        writeBytes16(out, identityPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
        writeBytes16(out, ephemeralPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
        out.write(nonce)
        writeBytes16(out, sessionContext, 128)
      }
    }.toByteArray()

  private fun decodeHelloInit(bytes: ByteArray): ParsedInit {
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      require(input.readUnsignedByte() == MSG_HELLO_INIT) { "Invalid HELLO_INIT tag" }
      val deviceId = readString16(input, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
      val identityPub = readBytes16(input, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      val ephemeralPub = readBytes16(input, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      val nonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES).also { input.readFully(it) }
      val ctx = readBytes16(input, 128)
      require(input.available() == 0) { "Trailing bytes in HELLO_INIT" }
      return ParsedInit(deviceId, identityPub, ephemeralPub, nonce, ctx)
    }
  }

  private fun encodeHelloChallenge(
    deviceId: String,
    identityPub: ByteArray,
    ephemeralPub: ByteArray,
    nonce: ByteArray,
    signature: ByteArray,
  ): ByteArray =
    ByteArrayOutputStream().also { baos ->
      DataOutputStream(baos).use { out ->
        out.writeByte(MSG_HELLO_CHALLENGE)
        writeString16(out, deviceId, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
        writeBytes16(out, identityPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
        writeBytes16(out, ephemeralPub, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
        out.write(nonce)
        writeBytes16(out, signature, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
      }
    }.toByteArray()

  private fun decodeHelloChallenge(bytes: ByteArray): ParsedChallenge {
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      require(input.readUnsignedByte() == MSG_HELLO_CHALLENGE) { "Invalid HELLO_CHALLENGE tag" }
      val deviceId = readString16(input, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
      val identityPub = readBytes16(input, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      val ephemeralPub = readBytes16(input, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      val nonce = ByteArray(WifiDirectConstants.HANDSHAKE_NONCE_BYTES).also { input.readFully(it) }
      val signature = readBytes16(input, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
      require(input.available() == 0) { "Trailing bytes in HELLO_CHALLENGE" }
      return ParsedChallenge(deviceId, identityPub, ephemeralPub, nonce, signature)
    }
  }

  private fun encodeHelloProve(signature: ByteArray): ByteArray =
    ByteArrayOutputStream().also { baos ->
      DataOutputStream(baos).use { out ->
        out.writeByte(MSG_HELLO_PROVE)
        writeBytes16(out, signature, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
      }
    }.toByteArray()

  private fun decodeHelloProve(bytes: ByteArray): ByteArray {
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      require(input.readUnsignedByte() == MSG_HELLO_PROVE) { "Invalid HELLO_PROVE tag" }
      val sig = readBytes16(input, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
      require(input.available() == 0) { "Trailing bytes in HELLO_PROVE" }
      return sig
    }
  }

  private data class ParsedInventorySummaryPage(
    val pageIndex: Int,
    val hasMorePages: Boolean,
    val ids: List<String>,
  )

  private data class ParsedWantBatch(
    val batchIndex: Int,
    val requestedIds: List<String>,
  )

  private data class ParsedBatchPlan(
    val batchIndex: Int,
    val acceptedIds: List<String>,
    val planStatus: Int,
    val consumedCount: Int,
  )

  private fun encodeInventorySummaryPage(
    pageIndex: Int,
    hasMorePages: Boolean,
    ids: List<String>,
  ): ByteArray {
    require(ids.size <= WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
      "Too many inventory IDs on page: ${ids.size}"
    }
    return ByteArrayOutputStream().also { baos ->
      DataOutputStream(baos).use { out ->
        out.writeByte(INV_SUBTYPE_SUMMARY_PAGE)
        out.writeInt(pageIndex)
        out.writeByte(if (hasMorePages) 1 else 0)
        out.writeInt(ids.size)
        for (id in ids) {
          out.write(UuidV7Generator.toBytes(id))
        }
      }
    }.toByteArray()
  }

  private fun decodeInventorySummaryPage(bytes: ByteArray): ParsedInventorySummaryPage {
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      require(input.readUnsignedByte() == INV_SUBTYPE_SUMMARY_PAGE) {
        "Expected INVENTORY_SUMMARY page subtype"
      }
      val pageIndex = input.readInt()
      require(pageIndex in 0 until maxInventoryPages) { "Inventory pageIndex out of bounds: $pageIndex" }
      val hasMore = input.readUnsignedByte() != 0
      val count = input.readInt()
      require(count in 0..WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
        "Inventory page ID count out of bounds: $count"
      }
      val out = ArrayList<String>(count)
      repeat(count) {
        val raw = ByteArray(16).also { input.readFully(it) }
        out.add(UuidV7Generator.fromBytes(raw))
      }
      require(input.available() == 0) { "Trailing bytes in INVENTORY_SUMMARY page" }
      return ParsedInventorySummaryPage(pageIndex, hasMore, out)
    }
  }

  private fun encodeWantBatch(
    batchIndex: Int,
    ids: List<String>,
  ): ByteArray {
    require(ids.size <= WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
      "Too many WANT_BATCH IDs: ${ids.size}"
    }
    return ByteArrayOutputStream().also { baos ->
      DataOutputStream(baos).use { out ->
        out.writeByte(INV_SUBTYPE_WANT_BATCH)
        out.writeInt(batchIndex)
        out.writeInt(ids.size)
        for (id in ids) {
          out.write(UuidV7Generator.toBytes(id))
        }
      }
    }.toByteArray()
  }

  private fun decodeWantBatch(bytes: ByteArray): ParsedWantBatch {
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      require(input.readUnsignedByte() == INV_SUBTYPE_WANT_BATCH) { "Expected WANT_BATCH subtype" }
      val batchIndex = input.readInt()
      require(batchIndex >= 0) { "Negative WANT_BATCH index: $batchIndex" }
      val count = input.readInt()
      require(count in 0..WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
        "WANT_BATCH ID count out of bounds: $count"
      }
      val out = ArrayList<String>(count)
      repeat(count) {
        val raw = ByteArray(16).also { input.readFully(it) }
        out.add(UuidV7Generator.fromBytes(raw))
      }
      require(input.available() == 0) { "Trailing bytes in WANT_BATCH" }
      return ParsedWantBatch(batchIndex, out)
    }
  }

  private fun encodeBatchPlan(
    batchIndex: Int,
    acceptedIds: List<String>,
    planStatus: Int,
    consumedCount: Int,
  ): ByteArray {
    require(acceptedIds.size <= WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
      "Too many BATCH_PLAN IDs: ${acceptedIds.size}"
    }
    return ByteArrayOutputStream().also { baos ->
      DataOutputStream(baos).use { out ->
        out.writeByte(INV_SUBTYPE_BATCH_PLAN)
        out.writeInt(batchIndex)
        out.writeByte(planStatus)
        out.writeInt(consumedCount)
        out.writeInt(acceptedIds.size)
        for (id in acceptedIds) {
          out.write(UuidV7Generator.toBytes(id))
        }
      }
    }.toByteArray()
  }

  private fun decodeBatchPlan(bytes: ByteArray): ParsedBatchPlan {
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      require(input.readUnsignedByte() == INV_SUBTYPE_BATCH_PLAN) { "Expected BATCH_PLAN subtype" }
      val batchIndex = input.readInt()
      require(batchIndex >= 0) { "Negative BATCH_PLAN index: $batchIndex" }
      val planStatus = input.readUnsignedByte()
      require(planStatus in PLAN_STATUS_COMPLETE..PLAN_STATUS_SESSION_CAP) {
        "Invalid BATCH_PLAN status: $planStatus"
      }
      val consumedCount = input.readInt()
      require(consumedCount >= 0) { "Negative consumedCount: $consumedCount" }
      val count = input.readInt()
      require(count in 0..WifiDirectConstants.MAX_INVENTORY_IDS_PER_MESSAGE) {
        "BATCH_PLAN ID count out of bounds: $count"
      }
      val out = ArrayList<String>(count)
      repeat(count) {
        val raw = ByteArray(16).also { input.readFully(it) }
        out.add(UuidV7Generator.fromBytes(raw))
      }
      require(input.available() == 0) { "Trailing bytes in BATCH_PLAN" }
      return ParsedBatchPlan(batchIndex, out, planStatus, consumedCount)
    }
  }

  private fun encodeWireEnvelope(envelope: MeshEnvelope): ByteArray {
    val originRaw = envelope.originPacketRawBytes
      ?: CanonicalMessageCodec.encodeOriginPacket(envelope.originPacket)
    val hop = envelope.hopHeader
    val bytes =
      ByteArrayOutputStream().also { baos ->
        DataOutputStream(baos).use { out ->
          writeIntSizedBytes(out, originRaw, WifiDirectConstants.MAX_ENVELOPE_BYTES)
          out.writeInt(hop.hopCount)
          out.writeLong(hop.remainingTtlSeconds)
          writeString16(out, hop.relayerDeviceId, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
          writeBytes16(out, hop.relayerPublicKey, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
          out.write(hop.previousHopHeaderHash)
          writeBytes16(out, hop.hopSignature, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
        }
      }.toByteArray()
    require(bytes.size <= WifiDirectConstants.MAX_ENVELOPE_BYTES) {
      "Wi-Fi Direct envelope exceeds ${WifiDirectConstants.MAX_ENVELOPE_BYTES} B limit: ${bytes.size}"
    }
    return bytes
  }

  private fun decodeWireEnvelope(bytes: ByteArray): MeshEnvelope {
    require(bytes.isNotEmpty() && bytes.size <= WifiDirectConstants.MAX_ENVELOPE_BYTES) {
      "Wi-Fi Direct envelope size out of bounds: ${bytes.size}"
    }
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      val rawLen = input.readInt()
      require(rawLen in 1..WifiDirectConstants.MAX_ENVELOPE_BYTES) { "Invalid origin packet length: $rawLen" }
      val originRaw = ByteArray(rawLen).also { input.readFully(it) }
      val originPacket = CanonicalMessageCodec.decodeOriginPacket(originRaw)
      val hopCount = input.readInt()
      val remainingTtl = input.readLong()
      val relayerId = readString16(input, CanonicalMessageCodec.MAX_DEVICE_ID_BYTES)
      val relayerPub = readBytes16(input, EcdsaCryptoUtils.MAX_PUBLIC_KEY_DER_BYTES)
      val prevHash = ByteArray(32).also { input.readFully(it) }
      val hopSig = readBytes16(input, EcdsaCryptoUtils.MAX_DER_SIGNATURE_BYTES)
      require(input.available() == 0) { "Trailing bytes in Wi-Fi Direct envelope" }

      return MeshEnvelope(
        originPacket = originPacket,
        hopHeader = MutableHopHeader(
          hopCount = hopCount,
          remainingTtlSeconds = remainingTtl,
          relayerDeviceId = relayerId,
          relayerPublicKey = relayerPub,
          previousHopHeaderHash = prevHash,
          hopSignature = hopSig,
        ),
        originPacketRawBytes = originRaw,
      )
    }
  }

  private fun encodeTransferAck(
    messageId: String,
    status: Int,
  ): ByteArray =
    ByteArrayOutputStream(17).also { baos ->
      DataOutputStream(baos).use { out ->
        out.write(UuidV7Generator.toBytes(messageId))
        out.writeByte(status)
      }
    }.toByteArray()

  private fun decodeTransferAck(bytes: ByteArray): Pair<String, Int> {
    require(bytes.size == 17) { "Invalid TRANSFER_ACK length: ${bytes.size}" }
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
      val idBytes = ByteArray(16).also { input.readFully(it) }
      val status = input.readUnsignedByte()
      return UuidV7Generator.fromBytes(idBytes) to status
    }
  }

  private fun writeString16(
    out: DataOutputStream,
    value: String,
    maxBytes: Int,
  ) {
    val utf8 = value.toByteArray(Charsets.UTF_8)
    writeBytes16(out, utf8, maxBytes)
  }

  private fun readString16(
    input: DataInputStream,
    maxBytes: Int,
  ): String = readBytes16(input, maxBytes).toString(Charsets.UTF_8)

  private fun writeBytes16(
    out: DataOutputStream,
    bytes: ByteArray,
    maxBytes: Int,
  ) {
    require(bytes.size <= maxBytes) { "Field length ${bytes.size} exceeds $maxBytes" }
    out.writeShort(bytes.size)
    out.write(bytes)
  }

  private fun readBytes16(
    input: DataInputStream,
    maxBytes: Int,
  ): ByteArray {
    val len = input.readUnsignedShort()
    require(len <= maxBytes) { "Field length $len exceeds $maxBytes" }
    return ByteArray(len).also { input.readFully(it) }
  }

  private fun writeIntSizedBytes(
    out: DataOutputStream,
    bytes: ByteArray,
    maxBytes: Int,
  ) {
    require(bytes.size <= maxBytes) { "Payload length ${bytes.size} exceeds $maxBytes" }
    out.writeInt(bytes.size)
    out.write(bytes)
  }

  companion object {
    private const val MSG_HELLO_INIT = 1
    private const val MSG_HELLO_CHALLENGE = 2
    private const val MSG_HELLO_PROVE = 3

    private const val INV_SUBTYPE_SUMMARY_PAGE = 0x10
    private const val INV_SUBTYPE_WANT_BATCH = 0x11
    private const val INV_SUBTYPE_BATCH_PLAN = 0x12

    private const val PLAN_STATUS_COMPLETE = 0
    private const val PLAN_STATUS_BATCH_CAP = 1
    private const val PLAN_STATUS_SESSION_CAP = 2

    private const val ACK_ACCEPTED = 1
    private const val ACK_DUPLICATE = 2
    private const val ACK_REJECTED = 3
  }
}
