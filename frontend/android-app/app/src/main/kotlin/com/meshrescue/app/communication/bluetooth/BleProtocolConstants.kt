package com.meshrescue.app.communication.bluetooth

import com.meshrescue.app.communication.messaging.CanonicalMessageCodec
import java.util.UUID

enum class BleFrameType(val code: Byte) {
  AUTH(0x01),
  INVENTORY(0x02),
  MESH_ENVELOPE(0x03),
  TRANSFER_ACK(0x04),
  ;

  companion object {
    fun fromCodeOrNull(code: Byte): BleFrameType? =
      entries.firstOrNull { it.code == code }
  }
}

/**
 * Locked post-handshake GATT characteristic role bytes for authenticated `MR_BLE_AAD_V1` context.
 */
enum class BleCharacteristicRole(val roleByte: Byte) {
  PEER_AUTH(0x01),
  INVENTORY(0x02),
  DATA_TX(0x03),
  DATA_RX(0x04),
  TRANSFER_ACK(0x05),
  ;

  companion object {
    fun fromRoleByteOrNull(roleByte: Byte): BleCharacteristicRole? =
      entries.firstOrNull { it.roleByte == roleByte }
  }
}

/**
 * Centralized MeshRescue BLE protocol constants aligned with
 * `docs/architecture/ble-communication.md` and `CanonicalMessageCodec`.
 */
object BleProtocolConstants {
  // Reserved MeshRescue RFC 4122/9562 Type-4 128-bit UUIDs (non-SIG Base UUID).
  const val MESHRESCUE_SERVICE_UUID_STRING = "6868e600-b21b-48dc-9c40-d771ed0f2266"
  const val CHAR_PEER_AUTH_UUID_STRING = "5fdc10de-a603-445d-9450-50e0c3ba04f2"
  const val CHAR_INVENTORY_UUID_STRING = "36dd740c-fc9e-430f-ac14-d12d1aae081e"
  const val CHAR_DATA_TX_UUID_STRING = "7eb35e52-80e8-4380-80c0-3eae2d957fb8"
  const val CHAR_DATA_RX_UUID_STRING = "544e291d-4d43-4361-abb8-6d8a0352583f"
  const val CHAR_TRANSFER_ACK_UUID_STRING = "45c338b0-1bdc-4a7b-9a5b-1d22c85c53dc"

  val MESHRESCUE_SERVICE_UUID: UUID = UUID.fromString(MESHRESCUE_SERVICE_UUID_STRING)
  val CHAR_PEER_AUTH_UUID: UUID = UUID.fromString(CHAR_PEER_AUTH_UUID_STRING)
  val CHAR_INVENTORY_UUID: UUID = UUID.fromString(CHAR_INVENTORY_UUID_STRING)
  val CHAR_DATA_TX_UUID: UUID = UUID.fromString(CHAR_DATA_TX_UUID_STRING)
  val CHAR_DATA_RX_UUID: UUID = UUID.fromString(CHAR_DATA_RX_UUID_STRING)
  val CHAR_TRANSFER_ACK_UUID: UUID = UUID.fromString(CHAR_TRANSFER_ACK_UUID_STRING)

  // Protocol & legacy 31-byte AD Type 0x21 advertisement constants.
  const val PROTOCOL_VERSION_1 = 1
  const val LEGACY_ADV_MAX_BYTES = 31
  const val ADV_SERVICE_DATA_BYTES = 10
  const val ADV_VERSION_NIBBLE_MASK = 0xF0
  const val ADV_VERSION_1_PREFIX = 0x10

  // Outer MR binary framing constants (2B magic + 1B type + 1B version + 4B payloadLen + 4B CRC32).
  const val OUTER_FRAME_MAGIC_0: Byte = 'M'.code.toByte()
  const val OUTER_FRAME_MAGIC_1: Byte = 'R'.code.toByte()
  const val OUTER_FRAME_HEADER_BYTES = 8
  const val OUTER_FRAME_TRAILER_BYTES = 4
  const val OUTER_FRAME_OVERHEAD_BYTES = OUTER_FRAME_HEADER_BYTES + OUTER_FRAME_TRAILER_BYTES // 12

  // Control & data size limits + AES-256-GCM cipher overhead.
  const val AES_GCM_NONCE_BYTES = 12
  const val AES_GCM_TAG_BYTES = 16
  const val AES_GCM_OVERHEAD_BYTES = AES_GCM_NONCE_BYTES + AES_GCM_TAG_BYTES // 28

  const val MAX_CONTROL_PAYLOAD_BYTES = 2_048
  const val MAX_CONTROL_OUTER_FRAME_BYTES =
    MAX_CONTROL_PAYLOAD_BYTES + OUTER_FRAME_OVERHEAD_BYTES // 2,060
  const val MAX_ENCRYPTED_CONTROL_BYTES =
    MAX_CONTROL_OUTER_FRAME_BYTES + AES_GCM_OVERHEAD_BYTES // 2,088

  const val MAX_BLE_ENVELOPE_BYTES = CanonicalMessageCodec.MAX_BLE_ENVELOPE_BYTES // 4,096
  const val MAX_OUTER_WIRE_FRAME_BYTES =
    MAX_BLE_ENVELOPE_BYTES + OUTER_FRAME_OVERHEAD_BYTES // 4,108
  const val MAX_ENCRYPTED_LINK_UNIT_BYTES =
    MAX_OUTER_WIRE_FRAME_BYTES + AES_GCM_OVERHEAD_BYTES // 4,136

  // ATT MTU & chunk header limits.
  const val ATT_MIN_MTU = 23
  const val ATT_PREFERRED_MTU = 512
  const val ATT_HEADER_OVERHEAD_BYTES = 3
  const val ATT_MIN_PAYLOAD_BYTES = ATT_MIN_MTU - ATT_HEADER_OVERHEAD_BYTES // 20
  const val CHUNK_HEADER_BYTES = 6 // 2B streamId + 2B chunkIndex + 2B totalChunks
  const val ATT_MIN_CHUNK_DATA_BYTES = ATT_MIN_PAYLOAD_BYTES - CHUNK_HEADER_BYTES // 14

  const val MAX_CHUNKS_UNENCRYPTED_AUTH =
    (MAX_CONTROL_OUTER_FRAME_BYTES + ATT_MIN_CHUNK_DATA_BYTES - 1) / ATT_MIN_CHUNK_DATA_BYTES // 148
  const val MAX_CHUNKS_ENCRYPTED_CONTROL =
    (MAX_ENCRYPTED_CONTROL_BYTES + ATT_MIN_CHUNK_DATA_BYTES - 1) / ATT_MIN_CHUNK_DATA_BYTES // 150
  const val MAX_CHUNKS_UNENCRYPTED_DATA =
    (MAX_OUTER_WIRE_FRAME_BYTES + ATT_MIN_CHUNK_DATA_BYTES - 1) / ATT_MIN_CHUNK_DATA_BYTES // 294
  const val MAX_CHUNKS_ENCRYPTED_DATA =
    (MAX_ENCRYPTED_LINK_UNIT_BYTES + ATT_MIN_CHUNK_DATA_BYTES - 1) / ATT_MIN_CHUNK_DATA_BYTES // 296

  // Inventory negotiation limits.
  const val UUID_BINARY_BYTES = 16
  const val MAX_INVENTORY_IDS_PER_FRAME = 64
  const val MAX_WANT_IDS_ROUNDS_PER_SESSION = 4
  const val MAX_WANT_IDS_PER_SESSION =
    MAX_INVENTORY_IDS_PER_FRAME * MAX_WANT_IDS_ROUNDS_PER_SESSION // 256
  const val PERIODIC_FULL_SYNC_INTERVAL_MS = 300_000L

  // Session, handshake & connection timeout/cooldown limits.
  const val HANDSHAKE_NONCE_BYTES = 16
  const val SHA256_HASH_BYTES = 32
  const val SESSION_CONTEXT_BYTES = 18 // 16B UUID + 2B uint16 negotiatedMtu
  const val HANDSHAKE_C2S_RESERVED_COUNTERS = 2 // 0 = HELLO_CONFIRM_ACK, 1 = HELLO_CONFIRM_FINAL_ACK
  const val HANDSHAKE_S2C_RESERVED_COUNTERS = 3 // 0 = HELLO_CONFIRM, 1 = COMPLETE, 2 = SESSION_READY
  const val MAX_FRAMES_PER_SESSION = 2_048
  const val MAX_SESSION_DURATION_MS = 300_000L
  const val HANDSHAKE_TIMEOUT_MS = 4_000L
  const val PEER_FAILURE_COOLDOWN_MS = 60_000L
  const val CONNECT_TIMEOUT_MS = 8_000L
  const val DISCOVER_SERVICES_TIMEOUT_MS = 5_000L
  const val MTU_REQUEST_TIMEOUT_MS = 3_000L
  const val CHUNK_IDLE_TIMEOUT_MS = 3_000L
  const val FRAME_REASSEMBLY_TIMEOUT_MS = 10_000L
  const val SESSION_IDLE_TIMEOUT_MS = 15_000L
  const val POST_SYNC_COOLDOWN_MS = 45_000L
  const val EPHEMERAL_TAG_ROTATION_MS = 900_000L
  const val MAX_CONCURRENT_OUTGOING_GATT = 1
  const val MAX_CONCURRENT_OUTGOING_GATT_CRITICAL = 2
  const val MAX_CONCURRENT_INCOMING_GATT = 2

  // Stage 2B ATT stream, HKDF, AES-256-GCM, and canonical transcript domain constants.
  const val MAX_STREAM_ID = 0xFFFF
  const val AES_KEY_BYTES = 32
  const val AES_GCM_TAG_BITS = AES_GCM_TAG_BYTES * 8 // 128
  const val SESSION_KEY_ID_BYTES = 8
  const val DIRECTION_PREFIX_BYTES = 4
  const val AUTH_TRANSCRIPT_TAG = "MR_AUTH_TRANSCRIPT_V1"
  const val AUTH_SERVER_SIG_TAG = "MR_AUTH_SERVER_V1"
  const val AUTH_CLIENT_SIG_TAG = "MR_AUTH_CLIENT_V1"
  const val HKDF_C2S_KEY_INFO = "MR_BLE_C2S_KEY_V1"
  const val HKDF_S2C_KEY_INFO = "MR_BLE_S2C_KEY_V1"
  const val HKDF_SESSION_ID_INFO = "MR_BLE_SESSION_ID_V1"
  const val CONFIRM_MAGIC_OK = "MR_OK_V1"
  const val CONFIRM_MAGIC_ACK = "MR_ACK_V1"
  const val CONFIRM_MAGIC_COMPLETE = "MR_COMPLETE_V1"
  const val CONFIRM_MAGIC_FINAL_ACK = "MR_FINAL_ACK_V1"
  const val CONFIRM_MAGIC_SESSION_READY = "MR_SESSION_READY_V1"
  const val HANDSHAKE_AAD_CONFIRM = "MR_HANDSHAKE_CONFIRM_V1"
  const val HANDSHAKE_AAD_CONFIRM_ACK = "MR_HANDSHAKE_CONFIRM_ACK_V1"
  const val HANDSHAKE_AAD_CONFIRM_COMPLETE = "MR_HANDSHAKE_CONFIRM_COMPLETE_V1"
  const val HANDSHAKE_AAD_CONFIRM_FINAL_ACK = "MR_HANDSHAKE_CONFIRM_FINAL_ACK_V1"
  const val HANDSHAKE_AAD_SESSION_READY = "MR_HANDSHAKE_SESSION_READY_V1"
  const val POST_HANDSHAKE_AAD_TAG = "MR_BLE_AAD_V1"
  const val DIRECTION_PREFIX_C2S = "C2S1"
  const val DIRECTION_PREFIX_S2C = "S2C1"
}
