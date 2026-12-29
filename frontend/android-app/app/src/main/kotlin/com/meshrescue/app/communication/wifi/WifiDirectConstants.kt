package com.meshrescue.app.communication.wifi

import com.meshrescue.app.communication.messaging.CanonicalMessageCodec

enum class WifiDirectFrameType(val code: Byte) {
  AUTH(0x01),
  INVENTORY(0x02),
  MESH_ENVELOPE(0x03),
  TRANSFER_ACK(0x04),
  ;

  companion object {
    fun fromCodeOrNull(code: Byte): WifiDirectFrameType? =
      entries.firstOrNull { it.code == code }
  }
}

/**
 * Constants and bounds for MeshRescue Stage 2D-1 Wi-Fi Direct runtime and TCP transport,
 * aligned with `docs/architecture/offline-communication.md`.
 */
object WifiDirectConstants {
  const val PROTOCOL_VERSION_1 = 1
  const val FRAME_MAGIC_0: Byte = 'M'.code.toByte()
  const val FRAME_MAGIC_1: Byte = 'R'.code.toByte()
  const val FRAME_HEADER_BYTES = 8 // 2B magic + 1B type + 1B version + 4B payloadLen
  const val FRAME_TRAILER_BYTES = 4 // 4B CRC32
  const val FRAME_OVERHEAD_BYTES = FRAME_HEADER_BYTES + FRAME_TRAILER_BYTES // 12B

  // Pre-parse transport payload & batch caps per offline-communication architecture.
  const val MAX_CONTROL_PAYLOAD_BYTES = 16_384
  const val MAX_ENVELOPE_BYTES = CanonicalMessageCodec.MAX_ENVELOPE_BYTES // 65,536
  const val MAX_ENCRYPTED_ENVELOPE_BYTES = MAX_ENVELOPE_BYTES + 28 // + 12B nonce + 16B GCM tag
  const val MAX_SESSION_BATCH_BYTES = 2_097_152 // 2 MB per connection

  // Session & crypto bounds (reusing MeshRescue P-256 ECDSA + ECDH + HKDF + AES-GCM domains).
  const val SESSION_CONTEXT_TAG = "MR_WIFI_DIRECT_CTX_V1"
  const val HANDSHAKE_NONCE_BYTES = 16
  const val SHA256_HASH_BYTES = 32
  const val AES_KEY_BYTES = 32
  const val AES_GCM_NONCE_BYTES = 12
  const val AES_GCM_TAG_BYTES = 16
  const val AES_GCM_TAG_BITS = AES_GCM_TAG_BYTES * 8
  const val DIRECTION_PREFIX_C2S = "WC2S"
  const val DIRECTION_PREFIX_S2C = "WS2C"
  const val AUTH_TRANSCRIPT_TAG = "MR_WFD_TRANSCRIPT_V1"
  const val AUTH_SERVER_SIG_TAG = "MR_WFD_SERVER_V1"
  const val AUTH_CLIENT_SIG_TAG = "MR_WFD_CLIENT_V1"
  const val HKDF_C2S_KEY_INFO = "MR_WFD_C2S_KEY_V1"
  const val HKDF_S2C_KEY_INFO = "MR_WFD_S2C_KEY_V1"
  const val HKDF_SESSION_ID_INFO = "MR_WFD_SESSION_ID_V1"
  const val POST_HANDSHAKE_AAD_TAG = "MR_WFD_AAD_V1"

  // Socket & P2P timeouts and limits.
  const val DEFAULT_SERVER_PORT = 8988
  const val MAX_CONCURRENT_GO_CLIENTS = 2
  const val MAX_FRAMES_PER_SESSION = 2_048
  const val MAX_SESSION_DURATION_MS = 300_000L
  const val MAX_INVENTORY_IDS_PER_MESSAGE = 512
  const val MAX_SESSION_INVENTORY_IDS = 2_048
  const val DEFAULT_INVENTORY_PAGE_SIZE = 128
  const val MAX_INVENTORY_PAGES_PER_SESSION = 16
  const val DEFAULT_TRANSFER_BATCH_SIZE = 32
  const val DEFAULT_MAX_BATCH_BYTES = 524_288
  const val MAX_BATCHES_PER_SESSION = 128
  const val MAX_TRANSFER_RETRIES_PER_MESSAGE = 5

  const val DISCOVERY_TIMEOUT_MS = 30_000L
  const val CONNECT_TIMEOUT_MS = 10_000L
  const val GROUP_FORMATION_TIMEOUT_MS = 15_000L
  const val SOCKET_CONNECT_TIMEOUT_MS = 8_000L
  const val SOCKET_READ_TIMEOUT_MS = 10_000L
  const val HANDSHAKE_TIMEOUT_MS = 5_000L
  const val PEER_FAILURE_COOLDOWN_MS = 60_000L
  const val POST_SYNC_COOLDOWN_MS = 45_000L
}
