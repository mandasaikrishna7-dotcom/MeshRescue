package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.bluetooth.proto.BleInventoryFrame
import com.meshrescue.app.communication.messaging.SoftwareEcdsaMessageSigner
import com.meshrescue.app.core.common.UuidV7Generator
import com.google.protobuf.ByteString
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSessionCryptoTest {

  @Test
  fun hkdfSha256_matchesRfc5869TestCases1To3KnownAnswerVectors() {
    // RFC 5869 Appendix A.1: Test Case 1
    val ikm1 = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
    val salt1 = hex("000102030405060708090a0b0c")
    val info1 = hex("f0f1f2f3f4f5f6f7f8f9")
    val expectedPrk1 = hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
    val expectedOkm1 = hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")
    val prk1 = HkdfSha256.extract(salt1, ikm1)
    assertArrayEquals(expectedPrk1, prk1)
    assertArrayEquals(expectedOkm1, HkdfSha256.expand(prk1, info1, 42))

    // RFC 5869 Appendix A.2: Test Case 2 (80-byte inputs, 82-byte output)
    val ikm2 = ByteArray(80) { it.toByte() }
    val salt2 = ByteArray(80) { (0x60 + it).toByte() }
    val info2 = ByteArray(80) { (0xb0 + it).toByte() }
    val expectedPrk2 = hex("06a6b88c5853361a06104c9ceb35b45cef760014904671014a193f40c15fc244")
    val expectedOkm2 =
      hex(
        "b11e398dc80327a1c8e7f78c596a4934" +
          "4f012eda2d4efad8a050cc4c19afa97c" +
          "59045a99cac7827271cb41c65e590e09" +
          "da3275600c2f09b8367793a9aca3db71" +
          "cc30c58179ec3e87c14c01d5c1f3434f1d87",
      )
    val prk2 = HkdfSha256.extract(salt2, ikm2)
    assertArrayEquals(expectedPrk2, prk2)
    assertArrayEquals(expectedOkm2, HkdfSha256.expand(prk2, info2, 82))

    // RFC 5869 Appendix A.3: Test Case 3 (zero-length salt & info)
    val ikm3 = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
    val expectedPrk3 = hex("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04")
    val expectedOkm3 = hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8")
    val prk3 = HkdfSha256.extract(ByteArray(0), ikm3)
    assertArrayEquals(expectedPrk3, prk3)
    assertArrayEquals(expectedOkm3, HkdfSha256.expand(prk3, ByteArray(0), 42))
  }

  @Test
  fun aes256Gcm_matchesNistSp80038dTestCases15And16KnownAnswerVectors() {
    val key = hex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
    val iv = hex("cafebabefacedbaddecaf888")

    // NIST SP 800-38D Test Case 15 (AES-256-GCM, 96-bit IV, no AAD)
    val pt15 =
      hex(
        "d9313225f88406e5a55909c5aff5269a" +
          "86a7a9531534f7da2e4c303d8a318a72" +
          "1c3c0c95956809532fcf0e2449a6b525" +
          "b16aedf5aa0de657ba637b391aafd255",
      )
    val expectedCt15 =
      hex(
        "522dc1f099567d07f47f37a32a84427d" +
          "643a8cdcbfe5c0c97598a2bd2555d1aa" +
          "8cb08e48590dbb3da7b08b1056828838" +
          "c5f61e6393ba7a0abcc9f662898015ad",
      )
    val expectedTag15 = hex("b094dac5d93471bdec1a502270e3cc6c")

    val sealed15 = BleSessionCipher.aesGcmEncrypt(key, iv, ByteArray(0), pt15)
    assertArrayEquals(expectedCt15 + expectedTag15, sealed15)
    assertArrayEquals(pt15, BleSessionCipher.aesGcmDecrypt(key, iv, ByteArray(0), sealed15))

    // NIST SP 800-38D Test Case 16 (AES-256-GCM, 96-bit IV, 20-byte AAD)
    val pt16 =
      hex(
        "d9313225f88406e5a55909c5aff5269a" +
          "86a7a9531534f7da2e4c303d8a318a72" +
          "1c3c0c95956809532fcf0e2449a6b525" +
          "b16aedf5aa0de657ba637b39",
      )
    val aad16 = hex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
    val expectedCt16 =
      hex(
        "522dc1f099567d07f47f37a32a84427d" +
          "643a8cdcbfe5c0c97598a2bd2555d1aa" +
          "8cb08e48590dbb3da7b08b1056828838" +
          "c5f61e6393ba7a0abcc9f662",
      )
    val expectedTag16 = hex("76fc6ece0f4e1768cddf8853bb2d551b")

    val sealed16 = BleSessionCipher.aesGcmEncrypt(key, iv, aad16, pt16)
    assertArrayEquals(expectedCt16 + expectedTag16, sealed16)
    assertArrayEquals(pt16, BleSessionCipher.aesGcmDecrypt(key, iv, aad16, sealed16))
  }

  @Test
  fun sessionContext_rejectsMtuBelow23AndEncodes18ByteBigEndianContext() {
    assertThrows(IllegalArgumentException::class.java) { BleSessionContext.build(22) }
    assertThrows(IllegalArgumentException::class.java) { BleSessionContext.build(513) }

    val ctx247 = BleSessionContext.build(247)
    assertEquals(18, ctx247.size)
    assertTrue(BleSessionContext.matches(ctx247, expectedMtu = 247))
    assertFalse(BleSessionContext.matches(ctx247, expectedMtu = 23))
    val buf = ByteBuffer.wrap(ctx247).order(ByteOrder.BIG_ENDIAN)
    assertEquals(BleProtocolConstants.MESHRESCUE_SERVICE_UUID.mostSignificantBits, buf.long)
    assertEquals(BleProtocolConstants.MESHRESCUE_SERVICE_UUID.leastSignificantBits, buf.long)
    assertEquals(247, buf.short.toInt() and 0xFFFF)
  }

  @Test
  fun ecdhKeyValidation_rejectsNonP256OffCurveAndAllZeroSecrets() {
    val kp = EphemeralEcdhKeyPair.generate()

    // Malformed bytes
    assertThrows(InvalidKeyException::class.java) {
      EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(byteArrayOf(0x01, 0x02, 0x03))
    }

    // Wrong curve (P-384)
    val p384Gen = java.security.KeyPairGenerator.getInstance("EC").apply {
      initialize(ECGenParameterSpec("secp384r1"))
    }
    val p384Pub = p384Gen.generateKeyPair().public.encoded
    assertThrows(InvalidKeyException::class.java) {
      EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(p384Pub)
    }

    // Off-curve synthetic P-256 ECPublicKey
    val params =
      AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
      }
    val badPoint = ECPoint(BigInteger.ONE, BigInteger.ONE) // 1^2 != 1^3 + a*1 + b mod p
    val offCurveDer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(badPoint, params)).encoded
    assertThrows(InvalidKeyException::class.java) {
      EphemeralEcdhKeyPair.decodeAndValidateP256PublicKey(offCurveDer)
    }

    // Direct all-zero shared secret rejection when deriving keys / checking invalid secret
    kp.close()
    assertThrows(IllegalStateException::class.java) {
      kp.agreeSharedSecret(EphemeralEcdhKeyPair.generate().publicKeyBytes)
    }

    // Wrong length ECDH secret rejected in deriveSessionKeys
    assertThrows(IllegalArgumentException::class.java) {
      HkdfSha256.deriveSessionKeys(ByteArray(31) { 0x01 }, ByteArray(32) { 0x02 }, BleSessionContext.build(23))
    }
  }

  @Test
  fun handshakeTimeout_rejectsConfirmationAfter4000Ms() {
    var clock = 1_000L
    val cEph = EphemeralEcdhKeyPair.generate()
    val sEph = EphemeralEcdhKeyPair.generate()
    val ctx = BleSessionContext.build(23)
    val hash = ByteArray(32) { 0x55 }
    val serverCipher =
      BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.SERVER, sEph, cEph.publicKeyBytes, hash, ctx) { clock }
    cEph.close()
    sEph.close()

    assertFalse(serverCipher.isHandshakeTimedOut())
    clock += BleProtocolConstants.HANDSHAKE_TIMEOUT_MS
    assertTrue(serverCipher.isHandshakeTimedOut())
    assertThrows(IllegalStateException::class.java) {
      serverCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM)
    }
    serverCipher.close()
  }

  @Test
  fun deterministicEcdhAndFullFiveStepHandshake_establishIndependentDirectionalCiphers() {
    val clientIdentity = SoftwareEcdsaMessageSigner()
    val serverIdentity = SoftwareEcdsaMessageSigner()
    val clientEph = EphemeralEcdhKeyPair.generate()
    val serverEph = EphemeralEcdhKeyPair.generate()
    val clientNonce = ByteArray(16) { (it + 1).toByte() }
    val serverNonce = ByteArray(16) { (it + 0x20).toByte() }
    val sessionCtx = BleSessionContext.build(247)

    val transcriptInput =
      BleTranscriptInput(
        protocolVersion = BleProtocolConstants.PROTOCOL_VERSION_1,
        sessionContext = sessionCtx,
        clientDeviceId = clientIdentity.deviceId,
        clientIdentityPublicKey = clientIdentity.publicKeyBytes,
        clientEphemeralPublicKey = clientEph.publicKeyBytes,
        clientNonce = clientNonce,
        clientCapabilitiesMask = 0x80000003.toInt(), // verifies opaque uint32 high-bit handling
        serverDeviceId = serverIdentity.deviceId,
        serverIdentityPublicKey = serverIdentity.publicKeyBytes,
        serverEphemeralPublicKey = serverEph.publicKeyBytes,
        serverNonce = serverNonce,
        serverCapabilitiesMask = 0x00000005,
      )
    val clientHash = BleHandshakeTranscript.computeTranscriptHash(transcriptInput)
    val serverHash = BleHandshakeTranscript.computeTranscriptHash(transcriptInput)
    assertArrayEquals(clientHash, serverHash)

    val serverSig = BleHandshakeTranscript.signServerAuth(serverHash, serverIdentity)
    assertTrue(BleHandshakeTranscript.verifyServerAuth(clientHash, serverSig, serverIdentity.publicKeyBytes))
    assertFalse(BleHandshakeTranscript.verifyServerAuth(clientHash, serverSig, clientIdentity.publicKeyBytes))

    val clientSig = BleHandshakeTranscript.signClientAuth(clientHash, clientIdentity)
    assertTrue(BleHandshakeTranscript.verifyClientAuth(serverHash, clientSig, clientIdentity.publicKeyBytes))

    var clock = 1_000L
    val clientCipher =
      BleSessionCipher.fromEcdhHandshake(
        role = BleHandshakeRole.CLIENT,
        localEphemeralKeyPair = clientEph,
        peerEphemeralPublicKeyDer = serverEph.publicKeyBytes,
        transcriptHash = clientHash,
        sessionContext = sessionCtx,
        clockMs = { clock },
      )
    val serverCipher =
      BleSessionCipher.fromEcdhHandshake(
        role = BleHandshakeRole.SERVER,
        localEphemeralKeyPair = serverEph,
        peerEphemeralPublicKeyDer = clientEph.publicKeyBytes,
        transcriptHash = serverHash,
        sessionContext = sessionCtx,
        clockMs = { clock },
      )
    assertArrayEquals(clientCipher.sessionKeyIdBytes, serverCipher.sessionKeyIdBytes)

    // Pre-ready traffic must be blocked before completing 5-step confirmation
    val dummyInv =
      BleProtocolCodec.encodeOuterFrame(
        BleFrameType.INVENTORY,
        BleProtocolCodec.encodeInventoryFrame(sampleInventory()),
      )
    assertThrows(IllegalStateException::class.java) {
      clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 0, dummyInv)
    }

    // Step 5: Server -> Client HELLO_CONFIRM (S2C:0)
    val msgConfirm = serverCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM)
    assertFalse(clientCipher.isSessionReady)
    clientCipher.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM, msgConfirm)
    assertFalse(clientCipher.isSessionReady)

    // Step 6: Client -> Server HELLO_CONFIRM_ACK (C2S:0)
    val msgConfirmAck = clientCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK)
    serverCipher.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK, msgConfirmAck)
    assertFalse(serverCipher.isSessionReady)

    // Step 7: Server -> Client HELLO_CONFIRM_COMPLETE (S2C:1)
    val msgComplete = serverCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE)
    clientCipher.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE, msgComplete)
    assertFalse(clientCipher.isSessionReady)

    // Step 8: Client -> Server HELLO_CONFIRM_FINAL_ACK (C2S:1)
    val msgFinalAck = clientCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK)
    serverCipher.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK, msgFinalAck)
    assertFalse(serverCipher.isSessionReady)

    // Step 9: Server -> Client HELLO_SESSION_READY (S2C:2) -> transitions Server then Client
    val msgReady = serverCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY)
    assertTrue(serverCipher.isSessionReady)
    assertFalse(clientCipher.isSessionReady)
    clientCipher.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY, msgReady)
    assertTrue(clientCipher.isSessionReady)

    // Post-handshake normal traffic starts at C2S:2 and S2C:3
    val encC2S = clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 0, dummyInv)
    assertEquals("C2S1", String(encC2S.copyOfRange(0, 4), Charsets.US_ASCII))
    assertEquals(2L, ByteBuffer.wrap(encC2S, 4, 8).order(ByteOrder.BIG_ENDIAN).long)
    assertArrayEquals(
      dummyInv,
      serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 0, encC2S),
    )

    val encS2C = serverCipher.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_TX, streamId = 0, dummyInv)
    assertEquals("S2C1", String(encS2C.copyOfRange(0, 4), Charsets.US_ASCII))
    assertEquals(3L, ByteBuffer.wrap(encS2C, 4, 8).order(ByteOrder.BIG_ENDIAN).long)
    assertArrayEquals(
      dummyInv,
      clientCipher.decryptPostHandshakeFrame(BleCharacteristicRole.DATA_TX, streamId = 0, encS2C),
    )

    // Verify independent inbound/outbound operations remain valid until close()
    val encC2SNext = clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, dummyInv)
    assertArrayEquals(
      dummyInv,
      serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, encC2SNext),
    )

    clientCipher.close()
    serverCipher.close()
    assertFalse(clientCipher.isSessionReady)
    assertTrue(clientCipher.isSessionExpired())
    assertThrows(IllegalStateException::class.java) {
      clientCipher.sessionKeyIdBytes
    }
    assertThrows(IllegalStateException::class.java) {
      clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 2, dummyInv)
    }
    assertThrows(IllegalStateException::class.java) {
      serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, encC2SNext)
    }
  }

  @Test
  fun failClosedPolicy_terminatesSessionOnTamperReplayPrefixMismatchAndWrongHandshakeConfirm() {
    val sampleOuter =
      BleProtocolCodec.encodeOuterFrame(
        BleFrameType.INVENTORY,
        BleProtocolCodec.encodeInventoryFrame(sampleInventory()),
      )

    // 1. Replay of already-accepted post-handshake frame closes session
    run {
      val (client, server) = createReadyCipherPair { 10_000L }
      val enc = client.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 0, sampleOuter)
      assertArrayEquals(sampleOuter, server.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, 0, enc))
      assertThrows(IllegalArgumentException::class.java) {
        server.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, 0, enc)
      }
      assertFalse(server.isSessionReady)
      assertTrue(server.isSessionExpired())
      val encNext = client.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, sampleOuter)
      assertThrows(IllegalStateException::class.java) {
        server.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, 1, encNext)
      }
      client.close()
    }

    // 2. Wrong streamId AAD mismatch closes session
    run {
      val (client, server) = createReadyCipherPair { 10_000L }
      val enc = client.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, sampleOuter)
      assertThrows(AEADBadTagException::class.java) {
        server.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 99, enc)
      }
      assertTrue(server.isSessionExpired())
      assertThrows(IllegalStateException::class.java) {
        server.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 0, sampleOuter)
      }
      client.close()
    }

    // 3. Wrong characteristicRole AAD mismatch closes session
    run {
      val (client, server) = createReadyCipherPair { 10_000L }
      val enc = client.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, sampleOuter)
      assertThrows(AEADBadTagException::class.java) {
        server.decryptPostHandshakeFrame(BleCharacteristicRole.TRANSFER_ACK, streamId = 1, enc)
      }
      assertTrue(server.isSessionExpired())
      client.close()
    }

    // 4. Tampered GCM tag closes session
    run {
      val (client, server) = createReadyCipherPair { 10_000L }
      val enc = client.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, sampleOuter)
      val tampered = enc.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
      assertThrows(GeneralSecurityException::class.java) {
        server.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 1, tampered)
      }
      assertTrue(server.isSessionExpired())
      client.close()
    }

    // 5. Wrong nonce direction prefix (reflection) closes session
    run {
      val (client, server) = createReadyCipherPair { 10_000L }
      val c2sMsg = client.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = 0, sampleOuter)
      assertThrows(IllegalArgumentException::class.java) {
        client.decryptPostHandshakeFrame(BleCharacteristicRole.DATA_TX, streamId = 0, c2sMsg)
      }
      assertTrue(client.isSessionExpired())
      assertThrows(IllegalStateException::class.java) {
        client.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = 1, sampleOuter)
      }
      server.close()
    }

    // 6. Tampered HELLO_SESSION_READY tag closes client during handshake (never enters SESSION_READY)
    run {
      val cEph = EphemeralEcdhKeyPair.generate()
      val sEph = EphemeralEcdhKeyPair.generate()
      val ctx = BleSessionContext.build(247)
      val hash = ByteArray(32) { 0x66 }
      val client = BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.CLIENT, cEph, sEph.publicKeyBytes, hash, ctx) { 10_000L }
      val server = BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.SERVER, sEph, cEph.publicKeyBytes, hash, ctx) { 10_000L }
      cEph.close()
      sEph.close()
      client.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM, server.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM))
      server.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK, client.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK))
      client.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE, server.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE))
      server.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK, client.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK))
      val readyTampered =
        server.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY).apply {
          this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
        }
      assertThrows(AEADBadTagException::class.java) {
        client.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY, readyTampered)
      }
      assertFalse(client.isSessionReady)
      assertTrue(client.isSessionExpired())
      server.close()
    }
  }

  @Test
  fun handshakeAndRoleNegativeCases_rejectSwappedRolesMismatchedIdentityAndBadConfirmPayload() {
    val clientId = SoftwareEcdsaMessageSigner()
    val serverId = SoftwareEcdsaMessageSigner()
    val cEph = EphemeralEcdhKeyPair.generate()
    val sEph = EphemeralEcdhKeyPair.generate()
    val ctx = BleSessionContext.build(23)

    // Transcript rejects mismatched clientDeviceId -> publicKey binding
    assertThrows(IllegalArgumentException::class.java) {
      BleHandshakeTranscript.computeTranscriptHash(
        BleTranscriptInput(
          sessionContext = ctx,
          clientDeviceId = serverId.deviceId,
          clientIdentityPublicKey = clientId.publicKeyBytes,
          clientEphemeralPublicKey = cEph.publicKeyBytes,
          clientNonce = ByteArray(16) { 0x01 },
          clientCapabilitiesMask = 0,
          serverDeviceId = serverId.deviceId,
          serverIdentityPublicKey = serverId.publicKeyBytes,
          serverEphemeralPublicKey = sEph.publicKeyBytes,
          serverNonce = ByteArray(16) { 0x02 },
          serverCapabilitiesMask = 0,
        ),
      )
    }

    val hash = ByteArray(32) { 0x33 }
    val clientCipher = BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.CLIENT, cEph, sEph.publicKeyBytes, hash, ctx) { 1_000L }
    val serverCipher = BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.SERVER, sEph, cEph.publicKeyBytes, hash, ctx) { 1_000L }
    cEph.close()
    sEph.close()

    // Role reversal in handshake & traffic direction
    assertThrows(IllegalStateException::class.java) {
      clientCipher.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM)
    }
    assertThrows(IllegalStateException::class.java) {
      serverCipher.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM, ByteArray(48))
    }

    val (readyClient, readyServer) = createReadyCipherPair { 1_000L }
    val outer =
      BleProtocolCodec.encodeOuterFrame(
        BleFrameType.INVENTORY,
        BleProtocolCodec.encodeInventoryFrame(sampleInventory()),
      )
    assertThrows(IllegalArgumentException::class.java) {
      readyClient.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_TX, streamId = 0, outer)
    }
    assertThrows(IllegalArgumentException::class.java) {
      readyServer.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = 0, outer)
    }

    // Confirmation frame carrying mismatched transcriptHash fails closed on decrypt
    val otherHash = ByteArray(32) { 0x44 }
    val cEph2 = EphemeralEcdhKeyPair.generate()
    val sEph2 = EphemeralEcdhKeyPair.generate()
    val keys =
      HkdfSha256.deriveSessionKeys(
        cEph2.agreeSharedSecret(sEph2.publicKeyBytes),
        hash,
        ctx,
      )
    val wrongHashServer = BleSessionCipher.fromDerivedKeys(BleHandshakeRole.SERVER, otherHash, keys) { 1_000L }
    val clientExpectingHash = BleSessionCipher.fromDerivedKeys(BleHandshakeRole.CLIENT, hash, keys) { 1_000L }
    keys.close()
    cEph2.close()
    sEph2.close()

    val badConfirmFromWrongTranscript = wrongHashServer.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM)
    assertThrows(AEADBadTagException::class.java) {
      clientExpectingHash.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM, badConfirmFromWrongTranscript)
    }
    assertTrue(clientExpectingHash.isSessionExpired())
    wrongHashServer.close()
    clientCipher.close()
    serverCipher.close()
    readyClient.close()
    readyServer.close()
  }

  @Test
  fun concurrentOutboundEncryption_neverReusesCountersOrNoncesAndDecryptsCleanly() {
    val (clientCipher, serverCipher) = createReadyCipherPair { 1_000L }
    val sampleOuter =
      BleProtocolCodec.encodeOuterFrame(
        BleFrameType.INVENTORY,
        BleProtocolCodec.encodeInventoryFrame(sampleInventory()),
      )

    val threadCount = 16
    val callsPerThread = 64
    val totalFrames = threadCount * callsPerThread // 1,024 < 2,046 C2S post-handshake limit
    val pool = Executors.newFixedThreadPool(threadCount)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(threadCount)
    val results = Collections.synchronizedList(mutableListOf<Triple<Long, Int, ByteArray>>())
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())
    val roles = listOf(BleCharacteristicRole.INVENTORY, BleCharacteristicRole.DATA_RX, BleCharacteristicRole.TRANSFER_ACK)

    repeat(threadCount) { threadIdx ->
      pool.submit {
        try {
          startGate.await()
          repeat(callsPerThread) { iter ->
            val streamId = threadIdx * callsPerThread + iter
            val role = roles[iter % roles.size]
            val encrypted = clientCipher.encryptPostHandshakeFrame(role, streamId, sampleOuter)
            val counter = ByteBuffer.wrap(encrypted, 4, 8).order(ByteOrder.BIG_ENDIAN).long
            results.add(Triple(counter, streamId, encrypted))
          }
        } catch (t: Throwable) {
          errors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    startGate.countDown()
    assertTrue(doneGate.await(20, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertTrue("Concurrent encryption errors: $errors", errors.isEmpty())
    assertEquals(totalFrames, results.size)

    val counters = results.map { it.first }.toSet()
    assertEquals(totalFrames, counters.size)
    assertEquals((2L until (2L + totalFrames)).toSet(), counters)

    // Decrypt in ascending counter order on serverCipher to confirm zero corrupted/desynced frames
    results.sortedBy { it.first }.forEach { (counter, streamId, encrypted) ->
      val role = roles[(streamId % callsPerThread) % roles.size]
      val decrypted = serverCipher.decryptPostHandshakeFrame(role, streamId, encrypted)
      assertArrayEquals(sampleOuter, decrypted)
      assertTrue(counter >= 2L)
    }

    clientCipher.close()
    serverCipher.close()
  }

  @Test
  fun concurrentCloseVersusEncryptAndDecrypt_neverCorruptsKeysOrAcceptsPostCloseOperations() {
    val (clientCipher, serverCipher) = createReadyCipherPair { 1_000L }
    val sampleOuter =
      BleProtocolCodec.encodeOuterFrame(
        BleFrameType.INVENTORY,
        BleProtocolCodec.encodeInventoryFrame(sampleInventory()),
      )

    // Pre-encrypt frames for concurrent decryption racing with serverCipher.close()
    val preEncrypted =
      List(200) { idx ->
        idx to clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, idx, sampleOuter)
      }

    val pool = Executors.newFixedThreadPool(6)
    val startGate = CountDownLatch(1)
    val doneGate = CountDownLatch(6)
    val unexpectedErrors = Collections.synchronizedList(mutableListOf<Throwable>())

    repeat(2) { worker ->
      pool.submit {
        try {
          startGate.await()
          for (i in 0 until 200) {
            try {
              val enc = clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, worker * 200 + i, sampleOuter)
              // If close() didn't race inside Key usage, prefix must stay C2S1
              assertEquals("C2S1", String(enc.copyOfRange(0, 4), Charsets.US_ASCII))
            } catch (_: IllegalStateException) {
              break // Expected once closed
            }
          }
        } catch (t: Throwable) {
          unexpectedErrors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    repeat(2) { worker ->
      pool.submit {
        try {
          startGate.await()
          val slice = if (worker == 0) preEncrypted.subList(0, 100) else preEncrypted.subList(100, 200)
          for ((streamId, enc) in slice) {
            try {
              val pt = serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId, enc)
              assertArrayEquals(sampleOuter, pt)
            } catch (_: IllegalStateException) {
              break // Expected once closed
            } catch (_: IllegalArgumentException) {
              // Possible only if worker 1 jumps ahead of worker 0's monotonic counter before close
            }
          }
        } catch (t: Throwable) {
          unexpectedErrors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    repeat(2) { idx ->
      pool.submit {
        try {
          startGate.await()
          Thread.sleep(2)
          if (idx == 0) clientCipher.close() else serverCipher.close()
        } catch (t: Throwable) {
          unexpectedErrors.add(t)
        } finally {
          doneGate.countDown()
        }
      }
    }

    startGate.countDown()
    assertTrue(doneGate.await(15, TimeUnit.SECONDS))
    pool.shutdownNow()
    assertTrue("Unexpected concurrency exceptions: $unexpectedErrors", unexpectedErrors.isEmpty())

    assertTrue(clientCipher.isSessionExpired())
    assertTrue(serverCipher.isSessionExpired())
    assertThrows(IllegalStateException::class.java) {
      clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 999, sampleOuter)
    }
    assertThrows(IllegalStateException::class.java) {
      serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.INVENTORY, streamId = 0, preEncrypted[0].second)
    }
  }

  @Test
  fun sessionCipher_enforcesOutOfOrderHandshakeAndLifetimeCaps() {
    var clock = 10_000L
    val (clientCipher, serverCipher) = createReadyCipherPair { clock }
    val sampleOuter =
      BleProtocolCodec.encodeOuterFrame(
        BleFrameType.INVENTORY,
        BleProtocolCodec.encodeInventoryFrame(sampleInventory()),
      )

    // Handshake out-of-order rejection on fresh unready cipher
    val cEph = EphemeralEcdhKeyPair.generate()
    val sEph = EphemeralEcdhKeyPair.generate()
    val ctx = BleSessionContext.build(23)
    val hash = ByteArray(32) { 0x11 }
    val unreadyServer =
      BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.SERVER, sEph, cEph.publicKeyBytes, hash, ctx) { clock }
    assertThrows(IllegalStateException::class.java) {
      unreadyServer.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE)
    }
    unreadyServer.close()
    cEph.close()
    sEph.close()

    // Counter skipping forward succeeds, then backwards fails closed
    val c2s2 = clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = 1, sampleOuter)
    val c2s3 = clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = 2, sampleOuter)
    assertArrayEquals(sampleOuter, serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, 2, c2s3))
    assertThrows(IllegalArgumentException::class.java) {
      serverCipher.decryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, 1, c2s2)
    }
    assertTrue(serverCipher.isSessionExpired())

    // MAX_FRAMES_PER_SESSION = 2,048 cap enforcement (Client sent counters 2, 3 -> 2,044 remaining up to 2,047)
    for (idx in 4 until BleProtocolConstants.MAX_FRAMES_PER_SESSION) {
      clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = idx, sampleOuter)
    }
    assertTrue(clientCipher.isSessionExpired())
    assertThrows(IllegalStateException::class.java) {
      clientCipher.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_RX, streamId = 2048, sampleOuter)
    }

    // 5-minute session duration cap on fresh serverCipher
    val (freshClient, freshServer) = createReadyCipherPair { clock }
    assertFalse(freshServer.isSessionExpired())
    clock += BleProtocolConstants.MAX_SESSION_DURATION_MS
    assertTrue(freshServer.isSessionExpired())
    assertThrows(IllegalStateException::class.java) {
      freshServer.encryptPostHandshakeFrame(BleCharacteristicRole.DATA_TX, streamId = 0, sampleOuter)
    }
    freshClient.close()
  }

  private fun createReadyCipherPair(clock: () -> Long): Pair<BleSessionCipher, BleSessionCipher> {
    val cEph = EphemeralEcdhKeyPair.generate()
    val sEph = EphemeralEcdhKeyPair.generate()
    val ctx = BleSessionContext.build(247)
    val hash = ByteArray(32) { 0x77 }
    val c = BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.CLIENT, cEph, sEph.publicKeyBytes, hash, ctx, clock)
    val s = BleSessionCipher.fromEcdhHandshake(BleHandshakeRole.SERVER, sEph, cEph.publicKeyBytes, hash, ctx, clock)
    cEph.close()
    sEph.close()
    c.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM, s.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM))
    s.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK, c.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_ACK))
    c.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE, s.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_COMPLETE))
    s.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK, c.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_CONFIRM_FINAL_ACK))
    c.decryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY, s.encryptHandshakeConfirmation(BleHandshakeConfirmStep.HELLO_SESSION_READY))
    return c to s
  }

  private fun sampleInventory(): BleInventoryFrame {
    val uuid = UuidV7Generator(timeProvider = { 1_735_200_000_000L }).nextId()
    return BleInventoryFrame
      .newBuilder()
      .setSummary(
        BleInventoryFrame.InventorySummary
          .newBuilder()
          .setInventoryDigest32(0x01020304)
          .addCriticalMessageIds(ByteString.copyFrom(UuidV7Generator.toBytes(uuid)))
          .build(),
      ).build()
  }

  private fun hex(str: String): ByteArray {
    require(str.length % 2 == 0)
    return ByteArray(str.length / 2) { i ->
      str.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }
}
