# MeshRescue Milestone 3C — BLE Discovery and Communication Design

- **Status**: Milestone 3C — Architecture & Detailed Design Specification (**Design Only — Not Implemented**)
- **Scope**: `frontend/android-app/` (`com.meshrescue.app`, `communication/bluetooth/`, `communication/discovery/`)
- **Platform Baseline**: `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36`, Kotlin `2.3.20`, Room `2.8.5`, Java `17` toolchain
- **Implemented Foundation (Milestone 3B)**:
  - `OriginSignedPacket`, `MutableHopHeader`, `MeshEnvelope`, `DeliveryAckPayload` (`MeshProtocolModels.kt`)
  - Deterministic canonical signing codec & domain bounds (`CanonicalMessageCodec.kt`, `MAX_BLE_ENVELOPE_BYTES = 4_096`)
  - `AndroidKeystoreDeviceIdentity` & `EcdsaCryptoUtils` (`ECDSA P-256` / `SHA256withECDSA`, 16-byte SHA-256 device ID prefix)
  - `EnvelopeSecurityProcessor` & `BundledAgencyTrustVerifier` (`MR_CERT_V2` capabilities `RESPONDER_RECEIPT`, `GATEWAY_SYNC`; legacy `MR_CERT_V1` read-only without gateway authority)
  - `MeshRouter` (priority batching, monotonic/reboot-penalized TTL persistence, max-hop enforcement, deduplication, exact-target ACK validation)
  - `MeshRescueDatabase` v2 (`emergency_requests`, `mesh_outbox`, `seen_messages`, `delivery_acks`, `peer_relays`)
- **Design Conventions**: **Confirmed Platform Behavior** denotes documented Android OS/BLE behavior; **Proposed Design** denotes MeshRescue's Milestone 3C architecture; **Resolved Decision** denotes finalized architectural choices from design review.

---

## 1. BLE Architecture and Responsibilities

BLE in MeshRescue is strictly a **short-range transport adapter** beneath `MeshRouter`. It discovers nearby peers, mutually authenticates peer identity, establishes an encrypted application-layer session, exchanges bounded queue inventories, transfers serialized envelopes, and reports verified outcomes back to `MeshRouter` and `PeerDiscoveryManager`.

```mermaid
flowchart TD
    UI["Presentation Layer (Compose + ViewModels)"]
    Router["MeshRouter (Milestone 3B - Queue, Security, Dedup, TTL, ACKs)"]
    Repo["RoomMeshQueueRepository + MeshRescueDatabase v2"]
    Discovery["PeerDiscoveryManager (communication/discovery/)"]
    Coordinator["BleMeshCoordinator (communication/bluetooth/)"]
    Service["MeshForegroundService (connectedDevice)"]
    ScanRx["PendingIntentScanReceiver (API 26+ Passive Wakeup)"]
    Adv["BleAdvertiser (31-byte 0x21 Service Data)"]
    Scan["BleScanner (Filtered Central Scanning)"]
    AuthCrypto["BleSessionCrypto (Ephemeral ECDH + HKDF-SHA-256 + AES-256-GCM)"]
    GattClient["BleGattClient + GattOperationQueue"]
    GattServer["BleGattServer + GattSessionManager"]
    Peer["Nearby MeshRescue Peer (BLE Radio)"]

    UI <-->|"Observe Emergency/Sync State"| Repo
    Router <-->|"Read Outbox / Persist Inbound & ACKs"| Repo
    Coordinator -->|"Request Outbound Batch / Submit Inbound Envelopes"| Router
    Coordinator <-->|"Score Peers, Cooldowns, Transport Selection"| Discovery
    Service --> Coordinator
    ScanRx -->|"Filtered Match Notification / Handoff"| Coordinator
    Coordinator --> Adv
    Coordinator --> Scan
    Coordinator <-->|"Auth & Encrypt/Decrypt Session Frames"| AuthCrypto
    Coordinator --> GattClient
    Coordinator --> GattServer
    Adv <-->|"31B Unauthenticated Adv Hint"| Peer
    Scan <-->|"Filtered Scan"| Peer
    GattClient <-->|"Encrypted GATT Frames"| Peer
    GattServer <-->|"Encrypted GATT Frames"| Peer
```

### Package & Component Boundaries (**Proposed Design**)
- `communication/discovery/`:
  - `MeshPeer`: Holds temporary OS `BluetoothDevice` handle, RSSI, unauthenticated 31-byte ad hints, verified cryptographic `peerDeviceId` (bound only after mutual auth), active session state, and cooldown timers.
  - `PeerDiscoveryManager`: Tracks sightings, applies backoff cooldowns, resolves simultaneous-connection tie-breaking, and schedules periodic full inventory syncs.
- `communication/bluetooth/`:
  - `BleCapabilityChecker` & `BlePermissionChecker`: Evaluates Central/Advertising/GATT-Server capability independently and checks API 24–36 runtime permissions + Location Mode.
  - `BleAdvertiser`: Broadcasts the 31-byte legacy `0x21` advertisement with rotating `ephemeralNodeTag` and `inventoryDigest32` hint.
  - `BleScanner`: Runs filtered active scanning and API 26+ `PendingIntent` passive wakeup scans.
  - `BleSessionCrypto`: Performs mutual ECDSA transcript signing, ephemeral ECDH (`secp256r1`) key agreement, HKDF-SHA-256 directional key derivation, and AES-256-GCM encryption/decryption.
  - `BlePacketFramer`: Handles protobuf transport framing (`4,096 B` max signed envelope, `4,108 B` max complete outer wire frame with `12 B` overhead), MTU chunking, duplicate/out-of-order checks, and reassembly timeouts.
  - `BleGattClient` & `BleGattServer`: Endpoint handlers serialized via `GattOperationQueue`.
  - `BleMeshCoordinator`: Ties discovery, session lifecycle, inventory sync, and `MeshRouter` together.
- **Strict Separation**: BLE classes never write `mesh_outbox` or `emergency_requests` directly, never trust Service UUIDs alone, and never mark an emergency delivered upon GATT connection.

---

## 2. Android BLE Support and Capability Detection

### Confirmed Platform Behavior
- Android API 24+ devices vary widely in BLE hardware support: some lack BLE completely, some support Central scanning only, and some have OEM restrictions on Peripheral advertising or GATT Server creation.
- `BluetoothAdapter.getDefaultAdapter()` is deprecated in API 31+ in favor of `(context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter`.
- `isMultipleAdvertisementSupported` checks multi-advertisement chipset support, which does **not** by itself guarantee that `BluetoothLeAdvertiser` is non-null or that `BluetoothManager.openGattServer()` succeeds on all OEM builds.

### Proposed Capability Model (Independent Checks)
`BleCapabilityChecker` evaluates **three separate capabilities** rather than treating `isMultipleAdvertisementSupported()` as a single peripheral gate:
1. **Central / Scanning Capability**:
   - `packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)`
   - `bluetoothManager?.adapter != null` and `adapter.isEnabled`
   - `adapter.bluetoothLeScanner != null`
2. **BLE Advertising Capability**:
   - `adapter.isEnabled`, `adapter.bluetoothLeAdvertiser != null`, and `adapter.isMultipleAdvertisementSupported` (checked as one input alongside actual `AdvertiseCallback.onStartFailure` runtime results such as `ADVERTISE_FAILED_FEATURE_UNSUPPORTED` or `ADVERTISE_FAILED_TOO_MANY_ADVERTISERS`).
3. **BLE GATT Server Capability**:
   - Tested independently by calling `bluetoothManager.openGattServer(context, callback)` and confirming both a non-null `BluetoothGattServer` and successful `addService(meshRescueService)` callback (`onServiceAdded(GATT_SUCCESS, ...)`).

### Preserving Central-Only Operation
- If **Advertising** or **GATT Server** initialization fails or is unsupported, MeshRescue does **not** abort BLE operation. It stays active in **Central-only mode** (`BleScanner` + `BleGattClient`), discovering advertising peers, connecting to their `BleGattServer`, and performing bidirectional encrypted message exchange over `CHAR_DATA_RX` and `CHAR_DATA_TX`.
- `AndroidManifest.xml` declares `<uses-feature android:name="android.hardware.bluetooth_le" android:required="false" />` so non-BLE devices can still run local Room persistence cleanly.

---

## 3. Runtime Permissions and Compatibility Across Android API 24–36

### Confirmed Platform Behavior (`minSdk 24` to `targetSdk 36`)

| Android API Level | Manifest Permissions | Runtime Permissions Required | System Preconditions & Notes |
| :--- | :--- | :--- | :--- |
| **API 24–28 (Android 7.0–9)** | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` | `ACCESS_FINE_LOCATION` | Bluetooth ON; check System Location Mode via `LocationManagerCompat.isLocationEnabled()` (AndroidX Core) where required by OEM builds (mandatory from API 28/29+). |
| **API 29–30 (Android 10–11)** | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` | `ACCESS_FINE_LOCATION` *(Background scan without FGS/visible UI also gated on `ACCESS_BACKGROUND_LOCATION` on API 29–30)* | Bluetooth ON; **System Location Mode (`LocationManagerCompat.isLocationEnabled()`) MUST be ON** or `startScan` delivers zero results. |
| **API 31–32 (Android 12–12L)** | `BLUETOOTH` (`maxSdkVersion="30"`), `BLUETOOTH_ADMIN` (`maxSdkVersion="30"`), `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE` | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` | `BLUETOOTH_SCAN` uses `android:usesPermissionFlags="neverForLocation"`. System Location Mode is not required when `neverForLocation` is declared. |
| **API 33 (Android 13)** | Same as API 31–32 + `POST_NOTIFICATIONS` | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`; `POST_NOTIFICATIONS` (for notification drawer visibility) | `POST_NOTIFICATIONS` is **not** a prerequisite for starting an FGS, though denying it hides standard notification drawer entries. |
| **API 34–36 (Android 14–16)** | Same as API 33 + `FOREGROUND_SERVICE_CONNECTED_DEVICE` | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`; `POST_NOTIFICATIONS` (for visible notifications) | Starting `MeshForegroundService` (`connectedDevice`) requires **at least one qualifying prerequisite runtime permission** (e.g., `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, or `BLUETOOTH_CONNECT`) granted at runtime. |

### `neverForLocation` & Physical Validation Requirement
- **Proposed Design**: Declare `android:usesPermissionFlags="neverForLocation"` on `BLUETOOTH_SCAN` (API 31+) and scope BLE location permission `ACCESS_FINE_LOCATION` with `android:maxSdkVersion="30"`. MeshRescue never infers user geolocation from BLE beacons.
- **Physical Validation Requirement**: Because `neverForLocation` instructs Android to suppress location-associated beacon results at the system filter layer—and vendor BLE stacks can vary in how `ScanFilter` matches `0x21` Service Data under `neverForLocation`—behavior of `neverForLocation` filtered scanning against MeshRescue `0x21` advertisements **must be validated on physical Android 12–16 devices** across multiple OEMs before release.

---

## 4. BLE Advertising and Scanning Strategy

### Legacy 31-Byte Advertising Packet (`AD Type 0x21`)
Per [offline-communication.md](file:///c:/Users/manda/OneDrive/Desktop/meshrescue/docs/architecture/offline-communication.md), MeshRescue fits inside the **31-byte legacy BLE advertising packet** using one connectable `Service Data - 128-bit UUID` (`0x21`) structure:

| Byte Offset | Length | Field | Security / Trust Property |
| :--- | :--- | :--- | :--- |
| `0..2` | `3 B` | Flags AD (`0x02, 0x01, flags`) | OS-prepended when `isConnectable = true` |
| `3` | `1 B` | AD Length (`0x1B` = 27) | Length of type + UUID + 10B service data |
| `4` | `1 B` | AD Type (`0x21`) | Service Data - 128-bit UUID |
| `5..20` | `16 B` | `MESHRESCUE_SERVICE_UUID` | Reserved Type-4 UUID `6868e600-b21b-48dc-9c40-d771ed0f2266` (unauthenticated discovery identifier in `0x21` Service Data) |
| `21` | `1 B` | `versionAndFlags` | **Unauthenticated hint**: bits `7..4` `protocolVersion` (`1`), bits `3..0` flags (`bit 0 = hasCritical`, `bit 1 = hasPendingRelay`, `bit 2 = isVerifiedResponder`, `bit 3 = hasInternetGateway`) |
| `22..25` | `4 B` | `ephemeralNodeTag` | Random 32-bit session tag (`uint32` big-endian) rotating every **15 minutes** (and on adapter restart) |
| `26..29` | `4 B` | `inventoryDigest32` | **Unauthenticated optimization hint only** (`int32` big-endian 32-bit summary of active IDs) |
| `30` | `1 B` | `capabilityAndQueue` | **Unauthenticated hint** (**Locked Layout**): bit `7` (`0x80`) reserved and **must be zero** (decoders reject non-zero); bits `6..5` (`0x60`) `powerTier` (`0..3`: `0 = PASSIVE_STANDBY`, `1 = BATTERY_SAVER`, `2 = ACTIVE_RELAY`, `3 = SOS_BURST`); bit `4` (`0x10`) `wifiDirectReady`; bits `3..0` (`0x0F`) `queueCountBucket` (`0..15`) |
| **Total** | **31 B** | **Exact 31-byte budget** | `3 + 1 + 1 + 16 + 10 = 31 bytes` (never exceeds legacy 31B limit) |

> **Locked `capabilityAndQueue` Byte Allocation**: Decoders MUST reject any 10-byte `0x21` service-data payload whose `protocolVersion` is not `1` or whose reserved bit `7` (`0x80`) in `capabilityAndQueue` is set. Bits `6..5` encode `powerTier` (`0..3`), bit `4` encodes `wifiDirectReady`, and bits `3..0` encode `queueCountBucket` (`0..15`).

> **Important Security Rule**: Advertisement `versionAndFlags`, `inventoryDigest32`, and `capabilityAndQueue` are **unauthenticated hints** that any nearby radio can spoof. They may guide connection scheduling heuristics only—never trust authorization, responder status, or queue completeness.

### Scanning & Throttling Policy
- **Scan Filter**: Fixed `ScanFilter.Builder().setServiceData(MESH_SERVICE_UUID, byteArrayOf(0x10), byteArrayOf(0xF0.toByte()))`.
- **Android 7.0+ Scan Throttle**: Never call `startScan()` more than 5 times per 30 seconds; keep filters long-lived during active sessions.
- **Operating Tiers**:
  - **SOS Burst** (user-started active foreground/FGS): `SCAN_MODE_LOW_LATENCY` / `ADVERTISE_MODE_BALANCED` for short bursts (`30s`), then back off.
  - **Active Mesh Relay** (user-started FGS): Duty-cycled `5s SCAN_MODE_BALANCED` / `25s` rest + `ADVERTISE_MODE_LOW_POWER`.
  - **Passive Standby (API 26+)**: `BluetoothLeScanner.startScan(filters, SCAN_MODE_LOW_POWER, pendingIntent)`.
  - **API 24–25 Scope (Resolved Decision)**: Because `PendingIntent`-based `startScan` requires API 26+, API 24–25 discovery runs only during active foreground or user-started `MeshForegroundService` sessions.

---

## 5. MeshRescue Service UUID and GATT Service/Characteristic Design

### Reserved UUID Allocation (**Locked — Stage 1 Decision**)
All MeshRescue BLE UUIDs are reserved randomly generated RFC 4122/9562 **Type-4 128-bit UUIDs** outside the Bluetooth SIG Base UUID (`0000xxxx-0000-1000-8000-00805F9B34FB`). `MESHRESCUE_SERVICE_UUID` is broadcast in legacy `0x21` BLE service-data advertisements and advertised as the primary GATT service:

| Constant | Locked 128-Bit UUID | Usage |
| :--- | :--- | :--- |
| **`MESHRESCUE_SERVICE_UUID`** | `6868e600-b21b-48dc-9c40-d771ed0f2266` | Primary GATT Service & `0x21` Service Data advertisement UUID |
| **`CHAR_PEER_AUTH`** | `5fdc10de-a603-445d-9450-50e0c3ba04f2` | Handshake (`HELLO_INIT..HELLO_SESSION_READY`) |
| **`CHAR_INVENTORY`** | `36dd740c-fc9e-430f-ac14-d12d1aae081e` | Encrypted `INVENTORY_SUMMARY` & bounded `WANT_IDS` |
| **`CHAR_DATA_TX`** | `7eb35e52-80e8-4380-80c0-3eae2d957fb8` | Server → Client encrypted envelope stream |
| **`CHAR_DATA_RX`** | `544e291d-4d43-4361-abb8-6d8a0352583f` | Client → Server encrypted envelope stream |
| **`CHAR_TRANSFER_ACK`** | `45c338b0-1bdc-4a7b-9a5b-1d22c85c53dc` | Link-level `TRANSFER_ACK` indications & writes |

### Proposed GATT Service Layout

| Characteristic | Properties | Permissions | Purpose |
| :--- | :--- | :--- | :--- |
| **`CHAR_PEER_AUTH`** | `WRITE`, `INDICATE` (CCCD `0x2902`) | `PERMISSION_WRITE` | Mutual ECDSA + ephemeral ECDH challenge-response (`HELLO_INIT`, `HELLO_CHALLENGE`, `HELLO_PROVE`) and encrypted `HELLO_CONFIRM`, `HELLO_CONFIRM_ACK`, `HELLO_CONFIRM_COMPLETE`, `HELLO_CONFIRM_FINAL_ACK`, `HELLO_SESSION_READY`. |
| **`CHAR_INVENTORY`** | `WRITE`, `INDICATE` (CCCD `0x2902`) | `PERMISSION_READ`, `PERMISSION_WRITE` | AES-GCM encrypted `INVENTORY_SUMMARY` and bounded `WANT_IDS` negotiation frames. |
| **`CHAR_DATA_TX`** (Server → Client) | `INDICATE` / `NOTIFY` (CCCD `0x2902`) | `PERMISSION_READ` | AES-GCM encrypted outbound protobuf envelope frames (`MeshEnvelope` `<= 4,096 B` inside `<= 4,108 B` outer wire frame). |
| **`CHAR_DATA_RX`** (Client → Server) | `WRITE` (With Response) | `PERMISSION_WRITE` | AES-GCM encrypted inbound protobuf envelope frames (`MeshEnvelope` `<= 4,096 B` inside `<= 4,108 B` outer wire frame). |
| **`CHAR_TRANSFER_ACK`** | `WRITE`, `INDICATE` (CCCD `0x2902`) | `PERMISSION_READ`, `PERMISSION_WRITE` | AES-GCM encrypted Link ACK / control frames (`ACCEPTED`, `DUPLICATE_ALREADY_SEEN`, `REJECTED_INVALID`). |

- **CCCD Requirement**: Servers never send indications/notifications on `CHAR_PEER_AUTH`, `CHAR_INVENTORY`, `CHAR_DATA_TX`, or `CHAR_TRANSFER_ACK` until the client writes `ENABLE_INDICATION_VALUE` / `ENABLE_NOTIFICATION_VALUE` to descriptor `0x2902` and `onDescriptorWrite()` completes.

---

## 6. Device Discovery, Peer Authentication & Application-Layer Encryption

### Cryptographic Layer Distinction
MeshRescue enforces three distinct cryptographic layers so compromise or limitations of one layer never collapse the others:

| Layer | Primitive | Scope & Lifetime | What It Proves / Protects |
| :--- | :--- | :--- | :--- |
| **1. Peer Session Authentication** (`CHAR_PEER_AUTH`) | `SHA256withECDSA` (`AndroidKeyStore` P-256 identity key) over full handshake transcript | Single BLE GATT session (per link) | Proves the connected peer owns the private key matching `peerDeviceId` on this live connection (prevents `peer_relays` poisoning & impersonation). |
| **2. Application-Layer Link Confidentiality & Integrity** | **Ephemeral ECDH (P-256)** + **HKDF-SHA-256** + **AES-256-GCM** | Single BLE GATT session (`CHAR_INVENTORY`, `DATA_TX/RX`, `TRANSFER_ACK`, `HELLO_CONFIRM*`) | Protects BLE radio traffic from passive eavesdroppers, active MitM modification, and cross-session replay, with forward secrecy independent of OS Bluetooth pairing. |
| **3. End-to-End Message & Hop Signatures** (`Milestone 3B`) | `SHA256withECDSA` over `CanonicalMessageCodec` (`MESHRESCUE_V1_ORIGIN`, `MESHRESCUE_V1_HOP`) + `MR_CERT_V2` | Multi-hop offline DTN lifetime (`A → B → C` + reverse ACKs) | Proves packet authorship, hop integrity, and responder/gateway authority across untrusted intermediate store-carry-forward devices long after BLE links close. |

> **Critical Rule**: Passing BLE peer authentication proves only key ownership of `peerDeviceId`. It **never** confers `VOLUNTEER`, `ADMIN`, or `GATEWAY_SYNC` trust (`AuthorityTrustVerifier` remains authoritative per packet) and **never** alters `CanonicalMessageCodec` signing bytes.

### Strengthened Challenge-Response + Ephemeral ECDH Handshake (`CHAR_PEER_AUTH`)

```mermaid
sequenceDiagram
    participant C as "Central (BleGattClient)"
    participant S as "Peripheral (BleGattServer)"
    Note over C,S: Precondition: MTU settled & CCCDs enabled
    C->>S: HELLO_INIT (client keys, nonceC, caps, sessionContext)
    Note over S: Compute canonical transcriptHash & sign MR_AUTH_SERVER_V1
    S-->>C: HELLO_CHALLENGE (server keys, nonceS, caps, serverTranscriptSig)
    Note over C: Verify server keys & sig, compute transcriptHash, sign MR_AUTH_CLIENT_V1
    C->>S: HELLO_PROVE (clientTranscriptSig)
    Note over C,S: ECDH + HKDF-SHA-256 -> kClientToServer, kServerToClient, sessionKeyId
    S-->>C: HELLO_CONFIRM (AES-GCM under kServerToClient, counter = 0)
    Note over C: Decrypt & verify HELLO_CONFIRM + transcriptHash (stay in AUTHENTICATING)
    C->>S: HELLO_CONFIRM_ACK (AES-GCM under kClientToServer, counter = 0)
    Note over S: Decrypt & verify HELLO_CONFIRM_ACK + transcriptHash (stay in AUTHENTICATING)
    S-->>C: HELLO_CONFIRM_COMPLETE (GATT INDICATE, AES-GCM under kServerToClient, counter = 1)
    C-->>S: ATT Handle Value Confirmation (transport check only; stay in AUTHENTICATING)
    Note over C: Decrypt & verify HELLO_CONFIRM_COMPLETE -> send FINAL_ACK
    C->>S: HELLO_CONFIRM_FINAL_ACK (AES-GCM under kClientToServer, counter = 1)
    Note over C: On WRITE GATT_SUCCESS stay in AUTHENTICATING (transport check only)
    Note over S: Decrypt & verify HELLO_CONFIRM_FINAL_ACK
    S-->>C: HELLO_SESSION_READY (GATT INDICATE, AES-GCM under kServerToClient, counter = 2)
    Note over S: After queuing INDICATE -> enter INVENTORY_SYNC
    C-->>S: ATT Handle Value Confirmation (transport check only)
    Note over C: Decrypt & verify HELLO_SESSION_READY -> enter INVENTORY_SYNC
    Note over C,S: Normal traffic starts at C2S counter = 2, S2C counter = 3
```

On connection establishment, both Client (`BleGattClient`) and Server (`BleGattServer`) generate fresh **ephemeral P-256 ECDH keypairs** (`clientEphPubDer`, `serverEphPubDer` encoded as X.509 `SubjectPublicKeyInfo` DER, ~91 bytes for `secp256r1`) and **16-byte cryptographically random nonces** (`clientNonce`, `serverNonce`). Negotiated ATT MTU values below `23` (`ATT_MIN_MTU = 23`) are **rejected** (valid settled range: `23..512`). Both peers construct `sessionContext` deterministically as the fixed 18-byte tuple `16B(MESHRESCUE_SERVICE_UUID_bigEndian) || uint16_be(negotiatedMtu)`.

#### Canonical Handshake Transcript (`MR_AUTH_TRANSCRIPT_V1`)
Both peers construct the identical length-prefixed, big-endian canonical byte sequence (`transcriptBytes`) and compute `transcriptHash = SHA-256(transcriptBytes)`:
- **`capabilitiesMask` Scope (Stage 2B Decision)**: `clientCapabilitiesMask` and `serverCapabilitiesMask` are **opaque unsigned 32-bit (`uint32_be`) transcript-bound values** in Stage 2B. Individual capability bit assignments remain deferred until session feature negotiation is finalized in later stages.

```text
transcriptBytes =
    "MR_AUTH_TRANSCRIPT_V1"               (21B ASCII tag)
 || uint32_be(protocolVersion)            (4B, current = 1)
 || uint16_be(sessionContext.len)         || sessionContext (18B fixed)
 || uint8(ROLE_CLIENT = 1)                (1B)
 || uint16_be(clientDeviceId.utf8.len)    || utf8(clientDeviceId)
 || uint16_be(clientIdentityPubDer.len)   || clientIdentityPubDer (X.509 SPKI DER)
 || uint16_be(clientEphPubDer.len)        || clientEphPubDer (X.509 SPKI DER)
 || 16B(clientNonce)
 || uint32_be(clientCapabilitiesMask)
 || uint8(ROLE_SERVER = 2)                (1B)
 || uint16_be(serverDeviceId.utf8.len)    || utf8(serverDeviceId)
 || uint16_be(serverIdentityPubDer.len)   || serverIdentityPubDer (X.509 SPKI DER)
 || uint16_be(serverEphPubDer.len)        || serverEphPubDer (X.509 SPKI DER)
 || 16B(serverNonce)
 || uint32_be(serverCapabilitiesMask)
```

#### Handshake Steps (`4s` Total Timeout)
1. **`HELLO_INIT` (Client → Server)**:
   - Sends `protocolVersion`, `ROLE_CLIENT (1)`, `clientDeviceId`, `clientIdentityPubDer`, `clientEphPubDer`, `clientNonce[16B]`, `clientCapabilitiesMask`, and `sessionContext`.
   - Server checks `EcdsaCryptoUtils.deriveDeviceId(clientIdentityPubDer) == clientDeviceId`, confirms `sessionContext` matches this link's service UUID and settled MTU, and validates `clientEphPubDer` is a valid non-identity point on `secp256r1`.
2. **`HELLO_CHALLENGE` (Server → Client)**:
   - Server computes `transcriptHash`, signs `("MR_AUTH_SERVER_V1" || transcriptHash)` with its `AndroidKeyStore` ECDSA key (`serverTranscriptSig`), and sends `(ROLE_SERVER=2, serverDeviceId, serverIdentityPubDer, serverEphPubDer, serverNonce[16B], serverCapabilitiesMask, serverTranscriptSig)`.
   - Client checks `deriveDeviceId(serverIdentityPubDer) == serverDeviceId`, validates `serverEphPubDer` on `secp256r1`, recomputes `transcriptHash` from its exact sent `HELLO_INIT` fields plus received server fields, and verifies `serverTranscriptSig`.
3. **`HELLO_PROVE` (Client → Server)**:
   - Client signs `("MR_AUTH_CLIENT_V1" || transcriptHash)` with its `AndroidKeyStore` ECDSA key (`clientTranscriptSig`).
   - Server verifies `clientTranscriptSig` over its own `transcriptHash`.
4. **HKDF-SHA-256 Session Key Derivation (Both Sides)**:
   - Compute `ecdhSharedSecret` via `KeyAgreement.getInstance("ECDH")` (`secp256r1`, rejecting all-zero secrets).
   - Derive independent directional keys via **HKDF-SHA-256** (`RFC 5869`):
     - `ikm = ecdhSharedSecret`
     - `salt = transcriptHash`
     - `prk = HKDF-Extract(salt, ikm)`
     - `kClientToServer` (32 bytes) = `HKDF-Expand(prk, "MR_BLE_C2S_KEY_V1" || sessionContext, 32)`
     - `kServerToClient` (32 bytes) = `HKDF-Expand(prk, "MR_BLE_S2C_KEY_V1" || sessionContext, 32)`
     - `sessionKeyId` (8 bytes) = `HKDF-Expand(prk, "MR_BLE_SESSION_ID_V1" || sessionContext, 8)`
5. **`HELLO_CONFIRM` (Server → Client, Mandatory)**:
   - Server encodes Protobuf `BleAuthFrame.HelloConfirm(confirm_magic = "MR_OK_V1", transcript_hash = transcriptHash[32B])`, wraps it in the 12-byte outer MR `AUTH` frame, and encrypts it using **`AES-256-GCM`** with `kServerToClient`, nonce `[4B "S2C1"] || [uint64_be(0)]` (S2C counter `0`), and `AAD = "MR_HANDSHAKE_CONFIRM_V1" || transcriptHash`.
   - Client decrypts, validates the outer MR `AUTH` frame, decodes `BleAuthFrame`, and verifies `confirm_magic == "MR_OK_V1"` and exact `transcript_hash`, remaining in `AUTHENTICATING`.
6. **`HELLO_CONFIRM_ACK` (Client → Server, Mandatory)**:
   - Client encodes Protobuf `BleAuthFrame.HelloConfirmAck(confirm_magic = "MR_ACK_V1", transcript_hash = transcriptHash[32B])`, wraps it in the 12-byte outer MR `AUTH` frame, and encrypts it using **`AES-256-GCM`** with `kClientToServer`, nonce `[4B "C2S1"] || [uint64_be(0)]` (C2S counter `0`), and `AAD = "MR_HANDSHAKE_CONFIRM_ACK_V1" || transcriptHash`.
   - Server decrypts, validates the outer MR `AUTH` frame, decodes `BleAuthFrame`, and verifies `confirm_magic == "MR_ACK_V1"` and exact `transcript_hash`, remaining in `AUTHENTICATING`.
   - **Important**: The Client does **not** transition to `INVENTORY_SYNC` upon sending `HELLO_CONFIRM_ACK`; it waits in `AUTHENTICATING` for `HELLO_CONFIRM_COMPLETE`.
7. **`HELLO_CONFIRM_COMPLETE` (Server → Client, Mandatory via GATT `INDICATE`)**:
   - Immediately after verifying `HELLO_CONFIRM_ACK`, Server encodes Protobuf `BleAuthFrame.HelloConfirmComplete(confirm_magic = "MR_COMPLETE_V1", transcript_hash = transcriptHash[32B])`, wraps it in the 12-byte outer MR `AUTH` frame, and encrypts it using **`AES-256-GCM`** with `kServerToClient`, nonce **`[4B "S2C1"] || [uint64_be(1)]`** (S2C counter `1`, distinct from `HELLO_CONFIRM` counter `0`), and `AAD = "MR_HANDSHAKE_CONFIRM_COMPLETE_V1" || transcriptHash`, sent via GATT **`INDICATE`** on `CHAR_PEER_AUTH`.
   - **Transport vs. Application Semantics**: `onNotificationSent(..., GATT_SUCCESS)` serves strictly as a **transport-level delivery check** (aborting early if ATT indication fails); ATT confirmation does **not** prove Client decryption or verification, so Server **stays in `AUTHENTICATING`** waiting for `HELLO_CONFIRM_FINAL_ACK`.
   - **Client Verification**: Client enforces `receivedCounter == 1 > lastAcceptedCounter (0)` on S2C, decrypts, validates the outer MR `AUTH` frame, decodes `BleAuthFrame`, verifies `confirm_magic == "MR_COMPLETE_V1"` and exact `transcript_hash`, and still holds in `AUTHENTICATING` until its final ACK is written.
8. **`HELLO_CONFIRM_FINAL_ACK` (Client → Server, Mandatory via GATT `WRITE`)**:
   - After verifying `HELLO_CONFIRM_COMPLETE`, Client encodes Protobuf `BleAuthFrame.HelloConfirmFinalAck(confirm_magic = "MR_FINAL_ACK_V1", transcript_hash = transcriptHash[32B])`, wraps it in the 12-byte outer MR `AUTH` frame, and encrypts it using **`AES-256-GCM`** with `kClientToServer`, nonce **`[4B "C2S1"] || [uint64_be(1)]`** (C2S counter `1`, distinct from `HELLO_CONFIRM_ACK` counter `0`), and `AAD = "MR_HANDSHAKE_CONFIRM_FINAL_ACK_V1" || transcriptHash`, written on `CHAR_PEER_AUTH` (`WRITE_TYPE_DEFAULT`).
   - **Client Holds in `AUTHENTICATING`**: `onCharacteristicWrite(..., GATT_SUCCESS)` on `HELLO_CONFIRM_FINAL_ACK` is a transport write confirmation only—not application-level proof that the Server verified the ACK—so Client remains in `AUTHENTICATING` waiting for `HELLO_SESSION_READY`.
   - **Server Verification**: Server enforces `receivedCounter == 1 > lastAcceptedCounter (0)` on C2S and decrypts, validates the outer MR `AUTH` frame, decodes `BleAuthFrame`, and verifies `confirm_magic == "MR_FINAL_ACK_V1"` and exact `transcript_hash` before proceeding to `HELLO_SESSION_READY`.
9. **`HELLO_SESSION_READY` (Server → Client, Mandatory via GATT `INDICATE`)**:
   - Immediately after verifying `HELLO_CONFIRM_FINAL_ACK`, Server encodes Protobuf `BleAuthFrame.HelloSessionReady(confirm_magic = "MR_SESSION_READY_V1", transcript_hash = transcriptHash[32B])`, wraps it in the 12-byte outer MR `AUTH` frame, and encrypts it using **`AES-256-GCM`** with `kServerToClient`, nonce **`[4B "S2C1"] || [uint64_be(2)]`** (S2C counter `2`, distinct from counters `0` and `1`), and `AAD = "MR_HANDSHAKE_SESSION_READY_V1" || transcriptHash`, queued for transmission via GATT **`INDICATE`** on `CHAR_PEER_AUTH`.
   - **Server Transition Gate**: Server transitions from `AUTHENTICATING` to `INVENTORY_SYNC` **only after** verifying `HELLO_CONFIRM_FINAL_ACK` and successfully queuing the `HELLO_SESSION_READY` indication (`GattOperationQueue`). Subsequent ATT indication confirmation (`onNotificationSent`) remains strictly a transport-level delivery check (aborting on transport failure rather than serving as application proof).
   - **Client Transition Gate**: Client enforces `receivedCounter == 2 > lastAcceptedCounter (1)` on S2C, decrypts, validates the outer MR `AUTH` frame, decodes `BleAuthFrame`, verifies `confirm_magic == "MR_SESSION_READY_V1"` and exact `transcript_hash`, and **only then** transitions from `AUTHENTICATING` to `INVENTORY_SYNC`, giving both applications synchronized cryptographic confirmation.
- **Handshake Confirmation Framing Note**: Every encrypted confirmation message (`HELLO_CONFIRM..HELLO_SESSION_READY`) carries a Protobuf `BleAuthFrame` (`confirm_magic` + `transcript_hash`) wrapped in a 12-byte outer MR `AUTH` frame (`<= 2,060 B` plaintext outer frame, `<= 2,088 B` encrypted control link unit).
- **Directional Counter Reservation, Replay Protection & Cleanup Gate**:
  - **Client → Server (`kClientToServer`, `"C2S1"`)**: Counter `0` = `HELLO_CONFIRM_ACK`, counter `1` = `HELLO_CONFIRM_FINAL_ACK`; normal traffic (`CHAR_INVENTORY`, `CHAR_DATA_RX`, `CHAR_TRANSFER_ACK`) starts at **`frameCounter = 2`** (`lastAcceptedCounter` on Server = `1`).
  - **Server → Client (`kServerToClient`, `"S2C1"`)**: Counter `0` = `HELLO_CONFIRM`, counter `1` = `HELLO_CONFIRM_COMPLETE`, counter `2` = `HELLO_SESSION_READY`; normal traffic (`CHAR_INVENTORY`, `CHAR_DATA_TX`, `CHAR_TRANSFER_ACK`) starts at **`frameCounter = 3`** (`lastAcceptedCounter` on Client = `2`).
  - **Replay Protection**: Replaying `HELLO_CONFIRM` (S2C `0`), `HELLO_CONFIRM_ACK` (C2S `0`), `HELLO_CONFIRM_COMPLETE` (S2C `1`), `HELLO_CONFIRM_FINAL_ACK` (C2S `1`), or `HELLO_SESSION_READY` (S2C `2`) fails strict monotonic counter progression (`receivedCounter > lastAcceptedCounter`) within the session and fails `transcriptHash`/ECDH key binding across sessions.
  - **Failure & Timeout Cleanup**: Any premature frame on `CHAR_INVENTORY`, `CHAR_DATA_RX`/`CHAR_DATA_TX`, or `CHAR_TRANSFER_ACK` before `HELLO_SESSION_READY` completes, any failed GATT indication queuing/transport status or write error (`!= GATT_SUCCESS`), any `4s` total handshake timeout (`HELLO_INIT..HELLO_SESSION_READY`), any GCM tag/counter/payload error, any transcript mismatch, or any invalid signature immediately performs best-effort key/memory cleanup (best-effort `PrivateKey.destroy()` on ephemeral ECDH keys, zeroing mutable secret `ByteArray` buffers such as `ecdhSharedSecret`, HKDF `prk`, `kClientToServer`, `kServerToClient`, `sessionKeyId`, and partial chunk buffers, and clearing object references), invokes `gatt.close()` / server session teardown, transitions to `CLOSING -> COOLDOWN` (`60s` peer penalty), and leaves `peer_relays` untouched.

### Per-Frame AES-256-GCM Encryption, Ordering & Session Lifetime Limits
- All post-handshake frames (`CHAR_INVENTORY`, `CHAR_DATA_RX`, `CHAR_DATA_TX`, `CHAR_TRANSFER_ACK`) are authenticated-encrypted with **`AES/GCM/NoPadding`** (256-bit directional key, 128-bit GCM tag).
- **Unique 96-bit (12-byte) Nonce**:
  `[4B directionPrefix ("C2S1" or "S2C1")] || [8B big-endian uint64 frameCounter]`
  - Separate directional keys (`kClientToServer`, `kServerToClient`) + distinct `directionPrefix` + strictly monotonic per-sender `frameCounter` (starting at **`2`** for C2S after handshake counters `0..1`, and **`3`** for S2C after handshake counters `0..2`) guarantee zero `(key, nonce)` reuse.
- **Sequential Cross-Characteristic Frame Processing**:
  - A single per-connection coroutine actor processes all incoming frames sequentially across **`CHAR_INVENTORY`**, **`CHAR_DATA_RX`/`CHAR_DATA_TX`**, and **`CHAR_TRANSFER_ACK`** in arrival order (matching `GattOperationQueue`'s serialized outbound queue). The receiver enforces `receivedCounter > lastAcceptedCounter` on this single actor so shared directional counters never suffer cross-characteristic race conditions.
- **Authenticated Session Context (`AAD`)**:
  `AAD = "MR_BLE_AAD_V1" || sessionKeyId[8B] || transcriptHash[32B] || directionPrefix[4B] || uint64_be(frameCounter) || characteristicRoleByte || uint16_be(streamId)`
  - **Exact `characteristicRoleByte` Mapping**:
    - `PEER_AUTH    = 0x01` (`CHAR_PEER_AUTH`)
    - `INVENTORY    = 0x02` (`CHAR_INVENTORY`)
    - `DATA_TX      = 0x03` (`CHAR_DATA_TX`)
    - `DATA_RX      = 0x04` (`CHAR_DATA_RX`)
    - `TRANSFER_ACK = 0x05` (`CHAR_TRANSFER_ACK`)
- Encrypted transport wrapper on wire:
  `[12B nonce] || [ciphertext (encrypted complete outer wire frame)] || [16B GCM auth tag]`
- **Explicit Session Lifetime Limits, Re-Key & Key-Cleanup Policy**:
  - **`MAX_FRAMES_PER_SESSION = 2_048`** encrypted frames per direction (`C2S`: counters `0..1` reserved for handshake, `2..2_047` [`2,046` frames] for normal traffic; `S2C`: counters `0..2` reserved for handshake, `3..2_047` [`2,045` frames] for normal traffic).
  - **`MAX_SESSION_DURATION_MS = 300_000L` (5 minutes)** from completion of `HELLO_SESSION_READY`.
  - When either limit is reached (or on any error/disconnect), both endpoints close the session safely (`CLOSING`), mark the cipher closed, perform best-effort cleanup (overwriting mutable secret `ByteArray` buffers with zeros, clearing references, and invoking best-effort `destroy()` on ephemeral JCA `PrivateKey` instances), and **never** reuse old session keys or counters. Because Java/Android `SecretKeySpec`, `Cipher`, `KeyAgreement`, JVM GC, and JCA crypto providers may keep internal or immutable copies in runtime memory until garbage collected, explicit zeroing is documented as **best-effort hygiene** rather than guaranteed provider-internal erasure.
  - Any reconnect or re-key requires a new BLE GATT session and a complete fresh ephemeral ECDH + ECDSA handshake (`HELLO_INIT..HELLO_SESSION_READY`) generating new keys and fresh counters (`C2S`: `0..1` handshake, `>= 2` normal; `S2C`: `0..2` handshake, `>= 3` normal).
  - **Coordination with 5-Minute Periodic Full Inventory Sync**: Typical emergency exchanges complete in seconds and close cleanly. If two peers remain continuously in range up to `MAX_SESSION_DURATION_MS` (5 minutes), closing at the 5-minute ceiling and reconnecting triggers a fresh ECDH handshake followed immediately by the scheduled periodic full `INVENTORY_SYNC` on a newly keyed session.

---

## 7. GATT Connection Lifecycle and Connection-State Management

### Conservative Serialization Policy (`GattOperationQueue`)
- **Confirmed Platform Behavior**: Android's `BluetoothGatt` / `BluetoothGattServer` documentation and field experience show that overlapping GATT writes, descriptor writes, or MTU requests before prior callbacks return frequently fail silently or trigger `status = 133` across OEM stacks.
- **Proposed Conservative Policy**: MeshRescue enforces a strict **one-in-flight GATT operation per connection** queue (`GattOperationQueue`, coroutine mutex/actor awaiting each Binder callback with a `3s–5s` timeout) across all Android API levels, regardless of whether an individual OEM stack queues internally.

### Lifecycle & Resource Discipline

```mermaid
stateDiagram-v2
    [*] --> DISCOVERED
    DISCOVERED --> CONNECTING : Cooldown elapsed & slot free
    CONNECTING --> MTU_AND_CCCD : Connected
    MTU_AND_CCCD --> AUTHENTICATING : MTU settled & CCCDs enabled
    AUTHENTICATING --> INVENTORY_SYNC : HELLO_CONFIRM_FINAL_ACK & HELLO_SESSION_READY verified
    INVENTORY_SYNC --> TRANSFERRING : Exact missing / critical IDs negotiated
    TRANSFERRING --> INVENTORY_SYNC : Next paginated round (<= 4)
    TRANSFERRING --> CLOSING : Complete, max frames (2,048), or 5m limit
    CONNECTING --> CLOSING : Connect timeout (8s) / GATT 133
    AUTHENTICATING --> CLOSING : 4s timeout, ind/write fail, or ready/confirm err
    TRANSFERRING --> CLOSING : Frame/chunk timeout / tamper / drop
    CLOSING --> COOLDOWN : gatt.close() & session keys zeroed
    COOLDOWN --> [*] : Backoff timer expired
```

- **States**: `DISCOVERED -> CONNECTING -> MTU_AND_CCCD -> AUTHENTICATING (HELLO_INIT..HELLO_SESSION_READY) -> INVENTORY_SYNC -> TRANSFERRING -> CLOSING -> COOLDOWN`.
- Always invoke database (`MeshRouter`) and ECDSA/AES-GCM work off the Android Binder thread (`Dispatchers.Default` / `Dispatchers.IO`).
- Always call `gatt.close()` and zero session keys in a `finally` cleanup path to prevent exhausting the OS's ~30–32 BLE client interface slots.

### Simultaneous-Connection Tie-Breaking (Pre-Auth & Post-Auth)
When Peer A and Peer B discover each other concurrently and attempt dual initiation:
1. **Pre-Auth Tie-Breaker (`ephemeralNodeTag`)**:
   - Compare unsigned 32-bit `localEphemeralTag` vs `remoteEphemeralTag` from the `0x21` ad:
     - Smaller tag initiates as Central immediately; larger tag waits **`1,200 ms`** before initiating Central so the remote Central can connect to its Server first.
2. **Equal `ephemeralNodeTag` Fallback**:
   - If `localEphemeralTag == remoteEphemeralTag` (1-in-$2^{32}$ or intentional ad-tag cloning/spoofing): wait a randomized jitter (**`300–1,500 ms`**) and immediately rotate the local `ephemeralNodeTag`.
3. **Stable Post-Auth Identity Tie-Breaker (`verifiedPeerDeviceId`)**:
   - Once `HELLO_CONFIRM..HELLO_SESSION_READY` succeed and both links know the verified cryptographic `peerDeviceId`, if both an incoming `BleGattServer` session and an outgoing `BleGattClient` session exist for the exact same `peerDeviceId`:
     - Keep **only** the session where `min(localDeviceId, peerDeviceId)` is Central (`BleGattClient`), and gracefully close the duplicate link (`CLOSING`). This resolves collisions deterministically regardless of MAC randomization or spoofed ad tags.

---

## 8. Secure Message Exchange & Outer Protobuf Framing

### Locked Dependencies & Wire Layer Separation
- **Approved Protobuf Dependencies** (preserving existing AGP `9.0.1`, Gradle `9.1.0`, Kotlin `2.3.20`, Java `17`, `compileSdk = 36`, `targetSdk = 36`, and `minSdk = 24`):
  - Protobuf Gradle plugin: **`0.10.1`**
  - `com.google.protobuf:protobuf-javalite`: **`4.36.2`**
  - `com.google.protobuf:protoc`: **`4.36.2`**
- **Custom Outer Binary Frame vs. Protobuf Payload**:
  - Protobuf encodes **only** the inner message payload inside the outer binary MR wire frame (`[2B magic "MR" | 1B frameType | 1B version | 4B uint32 payloadLen | <Protobuf payload> | 4B uint32 CRC32]`).
  - Protobuf **never** replaces the 12-byte outer MR frame header/CRC32 trailer, **never** replaces the 6-byte ATT chunk header (`[streamId | chunkIndex | totalChunks]`), and **never** replaces Milestone 3B `CanonicalMessageCodec` signing bytes.
- **Signature Preservation Rule**: `CanonicalMessageCodec` signing bytes (`MESHRESCUE_V1_ORIGIN`, `MESHRESCUE_V1_HOP`, `MR_CERT_V2`, `DeliveryAckPayload`) and Milestone 3B signing/verification behavior are unchanged. `BleWireEnvelope` carries `origin_packet_raw_bytes` unchanged verbatim without decoding and re-serializing `OriginSignedPacket`.

### Approved Conceptual Protobuf Schema (`BleAuthFrame`, `BleInventoryFrame`, `BleWireEnvelope`, `BleTransferAckFrame`)
- **Schema Governance**: All field numbers are assigned once in `.proto`, remain permanently stable across releases, and must **never** be reused (`reserved` must mark any retired tag/name). Use explicit enums (`*_UNSPECIFIED = 0` sentinel) and `oneof` variants where appropriate.
- **Forward Compatibility**:
  - *Unsupported Outer Versions*: The receiver checks the outer MR frame `version` byte (`version == PROTOCOL_VERSION_1`) **before** invoking Protobuf parsing; unsupported protocol versions are rejected immediately prior to allocation.
  - *Unknown Protobuf Fields & Unknown Enum Values*: `protobuf-javalite` safely ignores unknown fields within strict byte bounds (`<= 4,096 B` / `<= 2,048 B`), while missing required fields or `*_UNSPECIFIED` / unknown enum integers are rejected cleanly (`REJECTED_INVALID` + disconnect/cooldown).
- **Conceptual Message Roles**:
  1. **`BleAuthFrame`**: Uses explicit role/capability enums and a `oneof` body for `HELLO_INIT`, `HELLO_CHALLENGE`, `HELLO_PROVE`, `HELLO_CONFIRM`, `HELLO_CONFIRM_ACK`, `HELLO_CONFIRM_COMPLETE`, `HELLO_CONFIRM_FINAL_ACK`, and `HELLO_SESSION_READY` (bounded within `2,048 B` plaintext control payload).
  2. **`BleInventoryFrame`**: Uses explicit `oneof` (`Summary` vs. `WantIds`) preserving exact approved inventory rules: `INVENTORY_SUMMARY` carries `inventory_digest32` + exact 16-byte `CRITICAL` SOS / `DELIVERY_ACK` IDs and candidate IDs; `WANT_IDS` is strictly bounded to **`<= 64` IDs per frame** and **`<= 4` negotiation rounds per session**, with **no additional inventory disclosure** beyond active policy-eligible IDs (`shouldSendToPeer`).
  3. **`BleWireEnvelope`**: Carries exact untouched `origin_packet_raw_bytes` (`bytes`) plus all mutable hop metadata and signature fields (`hop_count`, `remaining_ttl_seconds`, `relayer_device_id`, `relayer_public_key`, `previous_hop_header_hash`, `hop_signature`), bounded to **`<= 4,096 B`**. Reconstructed into `MeshEnvelope` via `CanonicalMessageCodec.decodeOriginPacket(originPacketRawBytes)` without altering origin bytes.
  4. **`BleTransferAckFrame`**: Carries `message_id` and explicit `BleTransferAckStatus` enum (`UNSPECIFIED`, `ACCEPTED`, `DUPLICATE_ALREADY_SEEN`, `REJECTED_INVALID`, `REJECTED_EXPIRED`). Represents **BLE link-level transfer outcomes only**: it never confirms end-to-end responder/gateway delivery and never directly alters `emergency_requests` or `mesh_outbox` SQL state outside `MeshRouter` and existing repository transaction boundaries.

### End-to-End Exchange Steps
1. Obtain active priority batch from `MeshRouter.getNextOutboundBatch()` (which already runs reboot TTL checkpointing and hop re-signing).
2. Filter batch by verified `peerDeviceId` (`shouldSendToPeer`) and `WANT_IDS` returned by the peer during `INVENTORY_SYNC`.
3. Encode `BleWireEnvelope` (`protobuf-javalite`), verifying serialized protobuf envelope size `<= 4,096` bytes (`MAX_BLE_ENVELOPE_BYTES`).
4. Wrap in the 12-byte outer MR frame (`<= 4,108` bytes), encrypt with AES-256-GCM (`28 B` cipher overhead, `<= 4,136` bytes), fragment to negotiated ATT MTU, and send.
5. Receiver enforces pre-decryption cumulative size bounds (`<= 4,136 B` for data; `<= 2,088 B` for encrypted control), decrypts & verifies GCM tag + frame counter sequentially, validates the decrypted outer MR frame (`<= 4,108 B` / `<= 2,060 B`) + CRC32 + protobuf payload (`<= 4,096 B` / `<= 2,048 B`), parses Protobuf, calls `MeshRouter.processIncomingEnvelope()`, and sends `BleTransferAckFrame` over `CHAR_TRANSFER_ACK`.
6. Only upon receiving `ACCEPTED` or `DUPLICATE_ALREADY_SEEN` does Sender call `MeshRouter.recordPeerRelaySuccess(...)` via `MeshRouter` (updating `peer_relays` and local `RELAYED_TO_PEER` without marking responder/gateway delivery).

---

## 9. Message Fragmentation, Size Boundaries, and Reassembly Safety

### Authoritative Size Boundaries (Consistent Across All Sections)

| Layer / Unit | Maximum Size | Definition |
| :--- | :--- | :--- |
| **Plaintext Control Payload (`MAX_CONTROL_PAYLOAD_BYTES`)** | **`2,048` bytes** | Maximum plaintext Protobuf payload on `CHAR_PEER_AUTH`, `CHAR_INVENTORY`, and `CHAR_TRANSFER_ACK`. |
| **Unencrypted Control Outer Frame (`MAX_CONTROL_OUTER_FRAME_BYTES`)** | **`2,060` bytes** | `2,048 B` plaintext control payload + `12 B` outer MR framing overhead (used pre-session on `CHAR_PEER_AUTH` `HELLO_INIT..HELLO_PROVE`). |
| **Encrypted Control Link Unit (`MAX_ENCRYPTED_CONTROL_BYTES`)** | **`2,088` bytes** | `2,060 B` control outer frame + `28 B` AES-256-GCM nonce/tag (`HELLO_CONFIRM..HELLO_SESSION_READY`, `CHAR_INVENTORY`, `CHAR_TRANSFER_ACK`). |
| **Signed Data Envelope (`MAX_BLE_ENVELOPE_BYTES`)** | **`4,096` bytes** | Maximum serialized `BleWireEnvelope` Protobuf payload (`origin_packet_raw_bytes` + mutable hop fields). |
| **Outer Wire Frame Framing Overhead** | **`12` bytes** | `2B magic ("MR")` + `1B frameType` + `1B version` + `4B uint32 payloadLen` (header = `8 B`) + `4B uint32 CRC32` (trailer = `4 B`). |
| **Complete Data Outer Wire Frame (`MAX_OUTER_WIRE_FRAME_BYTES`)** | **`4,108` bytes** | Exact upper bound of complete logical data outer frame: **`4,096 + 12 = 4,108` bytes**. |
| **Global Maximum Encrypted Link Unit (`MAX_ENCRYPTED_LINK_UNIT_BYTES`)** | **`4,136` bytes** | `4,108 B` data outer frame + `28 B` AES-256-GCM (`12B nonce` + `16B tag`); preserves full `4,096 B` signed envelope capacity. |

### Fragmentation & Reassembly Rules (`BlePacketFramer`)
- **ATT Chunk Header (`6` bytes)**: `[2B uint16 streamId] [2B uint16 chunkIndex] [2B uint16 totalChunks] [chunkData]`.
- **MTU Adaptation**: Negotiate `requestMtu(512)` (fallback minimum `MTU = 23` -> `20 B` ATT payload -> `14 B` `chunkData` per chunk). Any ATT MTU below `23` (`attMtu < ATT_MIN_MTU`) is **rejected** rather than clamped or used to emit undersized chunks.
  - Global maximum chunk count for a `4,136 B` encrypted link unit at `MTU = 23` is `ceil(4136 / 14) = 296` chunks (or `150` chunks for a `2,088 B` encrypted control unit, `148` chunks for a `2,060 B` unencrypted auth frame). Reject `totalChunks == 0` or `totalChunks > 296` (and enforce per-characteristic limits).
- **Duplicate & Out-of-Order Chunk Handling**:
  - Because `GattOperationQueue` enforces serialized ordered writes/notifications on a single GATT link, expected arrival order is `chunkIndex == 0, 1, ..., totalChunks - 1`.
  - *Duplicate chunk*: If `chunkIndex == expectedChunkIndex - 1` (retransmission) and identical to the previously received slice, ignore idempotently without growing the buffer. Any duplicate with different bytes/length aborts the stream.
  - *Out-of-order / missing chunk*: If `chunkIndex > expectedChunkIndex` (skipped/missing chunk) or `chunkIndex < expectedChunkIndex - 1`, immediately abort and discard the incomplete stream (`REJECTED_INVALID` / disconnect), since ATT does not reorder packets within a serialized link without frame corruption/injection.
- **Stream ID Allocation & Collision Handling**:
  - First `streamId` in a direction/session is **`0`**.
  - Subsequent `streamId`s increase **strictly monotonically** (`0, 1, 2, ...`, up to `65_535`) with **no reuse** within a connection and **no wraparound** (if exhausted at `65_535`, reject further sends and close/re-key cleanly; under `MAX_FRAMES_PER_SESSION = 2_048`, wraparound is unreachable in normal sessions).
  - Each direction permits **at most 1 active in-flight `streamId`**. Reject any **reused**, **decreasing**, or **invalid** (`< 0` or `> 65_535`) `streamId`, as well as any chunk whose `streamId != activeStreamId` while `activeStreamId` is incomplete: wipe/zero the incomplete reassembly buffer and close/reset the session cleanly.
- **Strict Pre-Decryption Allocation & Post-Decryption Framing Checks**:
  - *Before decryption (during reassembly)*: On `chunkIndex == 0`, validate `totalChunks` (`<= 296` global; `<= 150` encrypted control; `<= 148` unencrypted pre-session auth) and cap cumulative incoming bytes against **`4,136` bytes** (`CHAR_DATA_TX`/`CHAR_DATA_RX`), **`2,088` bytes** (encrypted `CHAR_PEER_AUTH`, `CHAR_INVENTORY`, `CHAR_TRANSFER_ACK`), or **`2,060` bytes** (unencrypted pre-session `CHAR_PEER_AUTH` `HELLO_INIT..HELLO_PROVE`) **before** allocating or resizing the single per-direction reassembly buffer. Never allocate based on an untrusted length field.
  - *After authenticated decryption (`AES-256-GCM` tag succeeds)*: Validate that the decrypted complete outer MR frame does not exceed **`4,108` bytes** (data) or **`2,060` bytes** (control), check the 12-byte outer frame header/magic/`version`/`CRC32`, and enforce Protobuf `payloadLen <= 4,096` bytes (data) or **`<= 2,048` bytes** (control) **before** invoking `protobuf-javalite` decoding.
- **Maximum Reassembly Lifetime & Incomplete-Transfer Cleanup**:
  - Maximum lifetime for any single reassembled frame is **`10` seconds** from `chunkIndex == 0` (`3` seconds max idle gap between consecutive chunks).
  - On timeout, disconnect, `streamId` collision, AES-GCM verification failure, or CRC mismatch, immediately zero/clear and release the temporary reassembly buffer. Partial chunks are **never** written to Room or passed to Protobuf/decoders.
- **CRC32 Limitation (Mandatory Security Note)**:
  - **`CRC32` is NOT cryptographic protection.** It detects only accidental transmission corruption or truncation as a cheap sanity check inside the outer wire frame. All cryptographic integrity, authenticity, and tamper resistance come strictly from **AES-256-GCM** (per-session link) and **`SHA256withECDSA`** (`OriginSignedPacket` / `MutableHopHeader`).

---

## 10. Inventory Security & Bounded Synchronization

### Strict Rule on Advertisement & Digest Hints
- `inventoryDigest32`, `versionAndFlags`, and `capabilityAndQueue` in `0x21` advertisements—and `inventoryDigest32` inside `INVENTORY_SUMMARY`—are **unauthenticated optimization hints only**, never proof of queue equality or responder trust.
- A 32-bit digest can suffer hash collisions (intentionally crafted or accidental), causing a naive sender to falsely believe a peer already has `CRITICAL` packets.

### Periodic Full Inventory Sync & Bounded `WANT_IDS`
1. **Periodic Full Sync Override**:
   - Even when `inventoryDigest32` matches cached state, MeshRescue **must** ignore the digest skip shortcut and execute a full `INVENTORY_SYNC` with each reachable authenticated peer at least once every **`5` minutes** (and **always** whenever the local node holds unconfirmed `CRITICAL` SOS or `DELIVERY_ACK` envelopes).
2. **Exact Critical & Paginated Candidate IDs (`INVENTORY_SUMMARY`)**:
   - Transfers exact 16-byte binary UUIDs (`CRITICAL` and `DELIVERY_ACK` prioritized first, up to **64 IDs / page** within the `2,048 B` control frame cap).
3. **Bounded `WANT_IDS` Requests & Anti-Disclosure Policy**:
   - `WANT_IDS` is bounded to **at most `64` requested IDs per frame** and **at most `4` `WANT_IDS` rounds (`256` IDs max) per GATT session**. Frames exceeding this bound are rejected and trigger peer cooldown.
   - **No Arbitrary Backlog Disclosure / Relay Bypass**: The sender **must** check every requested ID in `WANT_IDS` against:
     1. Current local active `mesh_outbox` membership (never expose expired/deleted/untracked records).
     2. `MeshRouter.shouldSendToPeer(msgId, verifiedPeerDeviceId)` (`peer_relays` protection): already-relayed items are **refused** by default so a peer cannot force unlimited re-transmissions or battery/bandwidth drain.
     3. *(Optional 10-Minute Unconfirmed `CRITICAL` Resend Exception)*: **Disabled by default** in Milestone 3C until separately tested and explicitly enabled. With the default disabled setting, `peer_relays` strictly blocks resending any previously relayed ID to the same `verifiedPeerDeviceId`.

---

## 11. Duplicate Protection and Integration with `MeshRouter`

1. **Pre-Transfer Filtering**: Authenticated `verifiedPeerDeviceId` + `MeshRouter.shouldSendToPeer()` + `INVENTORY_SYNC` `WANT_IDS` eliminate known duplicates before chunking.
2. **Atomic Receiver Deduplication**: `MeshRouter.processIncomingEnvelope()` checks `seenLruCache` and performs atomic `seen_messages.insertIfAbsent(...) != -1L` inside `RoomTransactionRunner.runInTransaction`. Concurrent receptions across BLE Client and Server sessions cannot double-insert or double-forward.
3. **Link ACK Feedback**: `DUPLICATE_ALREADY_SEEN` returned on `CHAR_TRANSFER_ACK` lets the sender safely call `recordPeerRelaySuccess()` to stop offering that message to the same peer in future encounters.
4. **Milestone 3C Companion Router Queries (Design Only)**: Add lightweight Room queries returning active `(messageId, priority, messageType)` summaries for inventory framing and filtering `getNextOutboundBatch` against `peer_relays` for `verifiedPeerDeviceId` so un-relayed items are not starved by `limit = 25`.

---

## 12. Connection Timeout, Disconnection, and Reconnection Handling

| Stage | Timeout | Failure / Disconnect Action |
| :--- | :--- | :--- |
| `connectGatt()` | `8s` | `gatt.disconnect()` -> `gatt.close()`, exponential peer backoff |
| `discoverServices()` | `5s` | `gatt.close()`, backoff |
| `requestMtu()` | `3s` | Fall back seamlessly to safe `MTU = 23` (`14 B` chunk payload) |
| `CHAR_PEER_AUTH` (`HELLO_INIT..HELLO_SESSION_READY`) | `4s` | Abort immediately, wipe keys, `gatt.close()`, `60s` peer penalty |
| Per-chunk GATT op / inter-chunk idle | `3s` | Wipe partial reassembly buffer, abort stream, `gatt.close()` |
| Total frame reassembly | `10s` | Wipe incomplete buffer, `gatt.close()` |
| Session idle timeout | `15s` | Clean disconnect & `gatt.close()` |

- **GATT Error `133` / `8` / `257`**: Always `gatt.close()`, back off (`5s → 15s → 45s → 120s` + random `0–1,000ms` jitter), and never tight-loop reconnect.
- **Post-Sync Cooldown**: Suppress re-sync to the same `verifiedPeerDeviceId` for `45s` after full batch drain unless `hasCritical` changes (still obeying the 5-minute full-sync ceiling).

---

## 13. Battery Usage and Background Execution Restrictions

- **Doze & App Standby (Confirmed Platform Behavior)**: Background timers/services are heavily throttled when screen-off; filtered `PendingIntent` BLE scans rely on hardware batching where available without running continuous active radio loops.
- **Adaptive Power Tiers (Proposed Design)**:
  1. **SOS Urgent Burst** (user-started active UI/FGS with unconfirmed local `CRITICAL`): `30s` active `SCAN_MODE_BALANCED` / `ADVERTISE_MODE_BALANCED` bursts followed by `60s` rest intervals.
  2. **Active Volunteer Relay** (user-enabled FGS): Duty-cycled `5s` scan / `25s` rest + `ADVERTISE_MODE_LOW_POWER`.
  3. **Passive Standby** (default idle, API 26+): `PendingIntent` filtered `SCAN_MODE_LOW_POWER`, zero advertising.
  4. **Battery Saver Guard (`<= 15%`, unplugged)**: Auto-throttle to `LOW_POWER` duty cycle while keeping manual SOS submission functional.

---

## 14. Android Foreground-Service Requirements and Android 12–16 (API 31–36) Restrictions

### Confirmed Platform Behavior
1. **Android 14+ (`API 34–36`, `targetSdk 36`) `connectedDevice` Prerequisite**:
   - Declare `android:foregroundServiceType="connectedDevice"` on `MeshForegroundService`, plus `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_CONNECTED_DEVICE` in `AndroidManifest.xml`.
   - Calling `startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)` requires **at least one** qualifying `connectedDevice` runtime permission (e.g., `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, or `BLUETOOTH_CONNECT`) to be granted at runtime—not necessarily every Bluetooth permission simultaneously. (MeshRescue still checks each specific operation's required permission before invoking scanner, advertiser, or GATT APIs.)
2. **`POST_NOTIFICATIONS` (`API 33+`)**:
   - `POST_NOTIFICATIONS` is **NOT** a prerequisite for starting a Foreground Service (`startForeground()` does not throw if notification permission is denied). However, when `POST_NOTIFICATIONS` is denied, the app's FGS ongoing notification and any fallback wakeup alerts will not appear normally in the notification drawer/shade.
3. **Android 12+ (`API 31+`) Background Launch Limits**:
   - Calling `startForegroundService()` from background (such as directly inside a `PendingIntent` BLE scan `BroadcastReceiver`) throws `ForegroundServiceStartNotAllowedException` unless an OS exemption applies.
4. **Android 15–16 (`API 35–36`) `BOOT_COMPLETED` Restrictions**:
   - Apps targeting API 35+ cannot start `connectedDevice` FGS directly from `BOOT_COMPLETED`.

### Proposed Compliant Lifecycle
- Start `MeshForegroundService` from the **foreground Activity** on SOS submission or when the user enables *"Active Mesh Relay"*.
- Catch `ForegroundServiceStartNotAllowedException` and `SecurityException` defensively on any background wakeup (`PendingIntent` receiver on API 26–36); fall back to posting a high-priority notification (*"Nearby MeshRescue Peer Detected — Tap to Sync"*) if `POST_NOTIFICATIONS` is granted.
- On `BOOT_COMPLETED`, re-register the passive `PendingIntent` scan (API 26+) if permissions allow rather than starting `MeshForegroundService`.

---

## 15. Concurrent Peer Connections and Connection Limits

- **Confirmed Platform Limit**: Android BLE controllers share a modest global pool (~3–7 concurrent GATT connections across all apps/accessories).
- **Proposed MeshRescue Caps**:
  - Max concurrent outgoing Central (`BleGattClient`) sync connections: **`1`** (or **`2`** during `CRITICAL` SOS bursts).
  - Max concurrent incoming Peripheral (`BleGattServer`) authenticated sessions: **`2`** (additional clients are cleanly disconnected with busy status).
- **Sequential Transfer Efficiency**: Concentrating bandwidth on 1–2 links avoids GATT 133 thrashing, keeps memory bounded to `<= 4,136 B` reassembly buffer per direction, and maximizes probability of complete envelope delivery before peers move apart.

---

## 16. Failure Scenarios and Recovery Strategies

| Scenario | Detection | Recovery |
| :--- | :--- | :--- |
| **Bluetooth turned off mid-session** | `ACTION_STATE_CHANGED(STATE_OFF)` / disconnect | Stop scanner/advertiser, close active GATT handles, preserve un-ACKed `mesh_outbox` rows. |
| **Permissions revoked while active** | `SecurityException` / permission check | Catch cleanly, stop `MeshForegroundService`, surface permission prompt in UI. |
| **GATT `133` / `8` / connect fail** | Callback status `!= GATT_SUCCESS` / `8s` timer | Mandatory `gatt.close()`, exponential backoff + jitter, move to next peer. |
| **Auth / `HELLO_CONFIRM*` / `HELLO_SESSION_READY` / Ind fail** | Invalid ECDSA sig, bad EC point, GCM tag fail, or ind/write status `!= 0` | Close immediately, wipe ephemeral/session keys, `60s` peer cooldown, zero `peer_relays` mutation. |
| **AES-GCM tamper / non-monotonic counter** | `AEADBadTagException` or `counter <= lastCounter` | Wipe buffers, close session, apply peer cooldown; never decrypt-to-parse. |
| **Chunk timeout / missing / collision** | `3s` idle / `10s` total / bad `chunkIndex` / `streamId` mismatch | Zero and free reassembly buffer immediately; remaining `mesh_outbox` items retry on reconnect. |
| **MTU stuck at `23` bytes** | `onMtuChanged(23)` / `3s` timeout | Continue using `14 B` payload slices cleanly; never fail due to small MTU. |
| **Room persistence failure on receive** | `MeshRouter.processIncomingEnvelope` fails | Skip `seen_messages`, return failure / no `ACCEPTED` ACK so sender retains message. |

---

## 17. Privacy and Security Threats

- **Passive Tracking**: Mitigated by broadcasting zero `deviceId`/key/incident data in `0x21` advertisements and rotating `ephemeralNodeTag` every 15 minutes in sync with BLE MAC rotation.
- **Session Eavesdropping & MitM**: Mitigated by Ephemeral ECDH (forward secrecy) + HKDF-SHA-256 directional keys + AES-256-GCM with unique monotonic 96-bit nonces and transcript-bound `AAD`.
- **Impersonation & `peer_relays` Poisoning**: Mitigated by full-transcript mutual ECDSA signatures (`HELLO_CHALLENGE`/`HELLO_PROVE`) and synchronized `HELLO_CONFIRM` / `HELLO_CONFIRM_ACK` / `HELLO_CONFIRM_COMPLETE` / `HELLO_CONFIRM_FINAL_ACK` / `HELLO_SESSION_READY` verification before trusting `peerDeviceId` or entering `INVENTORY_SYNC`.
- **Replay & Infinite Looping**: Mitigated within sessions by monotonic GCM frame counters (`0..1` C2S & `0..2` S2C handshake; `>= 2` C2S & `>= 3` S2C post-handshake), `MAX_FRAMES_PER_SESSION` / `5m` rotation limits, and `HELLO` nonces, and across hops/sessions by `seen_messages`, `delivery_acks` unique tuples, `maxHops`, and monotonic/reboot-penalized TTL.
- **Memory Exhaustion / Malformed Packets**: Mitigated by pre-decryption allocation bounds (`totalChunks <= 296`, cumulative bytes `<= 4,136 B` global / `<= 2,088 B` encrypted control / `<= 2,060 B` pre-session auth), post-decryption outer frame checks (`<= 4,108 B` data / `<= 2,060 B` control, `version`, `CRC32`), Protobuf payload limits (`<= 4,096 B` / `<= 2,048 B`), per-frame `10s` cleanup, and bounded `WANT_IDS` (`<= 64` IDs).
- **Backup Exposure (Resolved Decision)**: Sensitive `meshrescue.db` tables (`emergency_requests`, `mesh_outbox`, `seen_messages`, `delivery_acks`, `peer_relays`) and identity metadata will be excluded from cloud backup and device-to-device transfer via explicit backup/extraction rules.

---

## 18. Testing Strategy (Automated Unit Tests & Two+ Physical Android Devices)

### Required Automated JVM / Protocol Tests (Pre-Hardware)
Before physical radio testing, Milestone 3C unit tests using loopback/fake GATT streams must verify:
1. **Complete Synchronized Handshake**: Client and Server independently derive identical `kClientToServer`, `kServerToClient`, and `sessionKeyId`, complete `HELLO_CONFIRM` (`S2C` counter `0`), `HELLO_CONFIRM_ACK` (`C2S` counter `0`), `HELLO_CONFIRM_COMPLETE` (`S2C` counter `1`), `HELLO_CONFIRM_FINAL_ACK` (`C2S` counter `1`), and `HELLO_SESSION_READY` (`S2C` counter `2`), then begin normal post-handshake traffic at `C2S` `frameCounter = 2` and `S2C` `frameCounter = 3`.
2. **Handshake Failures, Lost/Tampered `HELLO_SESSION_READY` & Premature Transition Guards**:
   - Lost `HELLO_CONFIRM_ACK`, lost `HELLO_CONFIRM_COMPLETE`, lost or rejected `HELLO_CONFIRM_FINAL_ACK`, lost `HELLO_SESSION_READY`, tampered `HELLO_SESSION_READY` (wrong `S2C` counter `!= 2`, bad GCM tag, wrong `"MR_SESSION_READY_V1"`/`transcriptHash`), ATT indication/write `GATT_SUCCESS` alone without server/client application-level confirmation (verifying Client does not enter `INVENTORY_SYNC` on `HELLO_CONFIRM_FINAL_ACK` `GATT_SUCCESS` alone when Server rejects the ACK or drops `HELLO_SESSION_READY`, and Server does not enter `INVENTORY_SYNC` before verifying `HELLO_CONFIRM_FINAL_ACK` and queuing `HELLO_SESSION_READY`), failed GATT indication/write status, `4s` timeout, invalid ECDSA signature, or replayed `HELLO` nonces prevent premature `INVENTORY_SYNC` entry, wipe keys/buffers, apply `60s` cooldown, and reject premature `CHAR_INVENTORY` writes.
3. **AES-GCM Tampering, Nonce Uniqueness & Session Limits**: Bit-flipping ciphertext, GCM auth tag, or `AAD`, replaying/reordering a frame counter across characteristics (`frameCounter <= lastAcceptedCounter`), or reaching `MAX_FRAMES_PER_SESSION = 2_048` / `MAX_SESSION_DURATION_MS = 5 minutes` forces clean closure and requires a fresh handshake; outbound directional nonces never repeat.
4. **Fragmentation at `MTU = 23`**: Envelopes up to `4,096` bytes fragment into `14 B` chunk slices (`MTU = 23`) and reassemble identically end-to-end.
5. **Maximum-Size Frame Boundaries**:
   - Data frames: `4,096 B` signed envelope / `4,108 B` outer MR frame / `4,136 B` encrypted link unit succeeds; `4,097 B` envelope, `4,109 B` outer frame, or `4,137 B` encrypted unit is rejected before allocation/parsing.
   - Control frames: `2,048 B` plaintext control payload / `2,060 B` unencrypted outer frame / `2,088 B` encrypted control unit succeeds; oversized control frames are rejected before allocation/parsing.
   - Unsupported outer MR `version` and unknown/unspecified Protobuf enums fail cleanly while maintaining forward compatibility for unknown optional Protobuf fields within caps.
6. **Duplicate, Missing, and Out-of-Order Chunks**: Identical duplicate `chunkIndex` retransmission is handled safely; modified duplicate bytes, skipped/missing `chunkIndex`, or out-of-order jumps abort cleanly.
7. **Reassembly Timeout & Memory Limits**: Exceeding `3s` chunk idle / `10s` frame lifetime, colliding `streamId`, or advertising `totalChunks > 296` cleans up temporary buffers and enforces strict memory caps.
8. **Inventory Digest Collision & Spoofing**: Spoofed/colliding `inventoryDigest32` or spoofed ad flags do not suppress `CRITICAL` SOS exchange or bypass the periodic 5-minute full inventory sync.
9. **Unauthorized or Excessive `WANT_IDS` Requests**: `WANT_IDS` exceeding `64` IDs/frame or `4` rounds/session, requesting non-existent IDs, or requesting already-`peer_relays` IDs is rejected/blocked by relay policy.
10. **Simultaneous Connection Tie-Breaking**: Pre-auth `ephemeralNodeTag` ordering, equal-tag jitter + rotation fallback, and post-auth `min(deviceId)` deduplication cleanly resolve A↔B dual connects.

### Multi-Device Physical Android Testing Plan (Mandatory Radio Verification)
Standard emulators cannot verify real BLE advertising, hardware `ScanFilter`s, MTU negotiation, or `neverForLocation` behavior. Test on **>= 2 physical devices** (covering **API 24–30** with Location Mode and **API 31–36** with Nearby Devices permissions) in **Airplane Mode (Cellular Off, Wi-Fi Off, Bluetooth On)**:
- **`neverForLocation` OEM Validation**: Verify `ScanFilter` matching `0x21` Service Data works reliably on real Android 12–16 phones with System Location Mode OFF.
- **Bidirectional Exchange (`A ↔ B`)**: Verify encrypted `HELLO`, `INVENTORY_SYNC`, chunked envelope transfer, `MeshRouter` signature/TTL persistence, and `RELAYED_TO_PEER` link ACK without advancing `CONFIRMED_BY_RESPONDER`.
- **Three-Device Multi-Hop + Reverse ACK (`A → B → C → B → A`)**: Verify `hopCount` increment, byte-for-byte `originPacketRawBytes` preservation, authorized `MR_CERT_V2` responder ACK return, and retry halt on `A`.
- **Walk-Away Disconnect, MTU=23 Fallback & Simultaneous Collision**: Verify clean `gatt.close()` on link drop, partial buffer wipe, resumption via `peer_relays`, and FGS/background `PendingIntent` behavior without crashes.

---

## 19. Resolved Architectural Decisions & Remaining Implementation Parameters

### Resolved Decisions
1. **Outer Wire Transport Serialization & Versions**: Use Protobuf Gradle plugin **`0.10.1`**, **`protobuf-javalite` `4.36.2`**, and **`protoc` `4.36.2`** in Milestone 3C for inner Protobuf payloads (`BleAuthFrame`, `BleInventoryFrame`, `BleWireEnvelope`, `BleTransferAckFrame`), wrapped inside the custom 12-byte outer MR frame and 6-byte ATT chunk headers, while **preserving `CanonicalMessageCodec` signing bytes and Milestone 3B signing verbatim** (matching [offline-communication.md](file:///c:/Users/manda/OneDrive/Desktop/meshrescue/docs/architecture/offline-communication.md)).
2. **Locked Service & Characteristic UUIDs**: Reserved MeshRescue Type-4 128-bit UUIDs are locked in §5 (`MESHRESCUE_SERVICE_UUID = 6868e600-b21b-48dc-9c40-d771ed0f2266` plus the five GATT characteristics).
3. **Stage 2B Wire, AAD & Stream Decisions**:
   - Post-handshake AAD `characteristicRoleByte` values: `PEER_AUTH = 0x01`, `INVENTORY = 0x02`, `DATA_TX = 0x03`, `DATA_RX = 0x04`, `TRANSFER_ACK = 0x05`.
   - `capabilitiesMask` in `HelloInit` / `HelloChallenge` is an opaque unsigned 32-bit transcript-bound value for Stage 2B; individual capability bit assignments remain deferred.
   - `streamId` starts at `0`, increments strictly monotonically without reuse or wraparound (`0..65_535`), and rejects reused, decreasing, or invalid IDs.
   - Encrypted confirmation messages (`HELLO_CONFIRM..HELLO_SESSION_READY`) use Protobuf `BleAuthFrame` (`confirm_magic` + `transcript_hash`) wrapped in the 12-byte outer MR `AUTH` frame.
   - ATT MTU values below `23` are rejected.
   - Key/buffer zeroing (`Arrays.fill(..., 0)`) and JCA `PrivateKey.destroy()` are best-effort memory hygiene rather than guaranteed provider-internal erasure.
4. **API 24–25 Discovery Scope**: API 24–25 discovery runs only during foreground or user-started active `MeshForegroundService` sessions (`PendingIntent` BLE scans require API 26+).
5. **Backup & Device-Transfer Rules**: Exclude sensitive MeshRescue SQLite files (`meshrescue.db`, WAL/SHM) and cryptographic identity stores from cloud backup and device-to-device transfer via explicit `allowBackup` / `dataExtractionRules` / `fullBackupContent` configuration, while optionally keeping non-sensitive UI settings where appropriate.
6. **Agency Root Key Provisioning**: Production agency ECDSA P-256 root public keys are a separate pre-release provisioning task; Milestone 3C development and test verification will use **test-only development root keys** (never embedded production private keys).

### Remaining Implementation Details to Finalize During Later Coding
- Individual bit assignments inside the opaque 32-bit `capabilitiesMask` once session feature negotiation is implemented.
- Empirical tuning of scan burst/rest intervals (`30s/60s` and `5s/25s`) and default MTU preference (`512` vs `247`) during physical multi-device battery/reliability tests.
