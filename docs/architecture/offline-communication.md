# MeshRescue Offline Communication Architecture

- **Status**: Milestone 3A — Architectural Design Document (Finalized Decisions)
- **Scope**: `frontend/android-app/` (`com.meshrescue.app`)
- **Current Codebase Baseline**: UI navigation (Milestone 1B) and local Room SQLite persistence (`MeshRescueDatabase` v1, `EmergencyEntity`, `EmergencyRepository` in Milestone 2) are implemented. **Bluetooth LE, Wi-Fi Direct, and peer-to-peer message forwarding are not implemented yet.**

---

## 1. Architecture Overview

When cellular towers and internet backhaul fail during a disaster, Android devices **do not** automatically form a native system-level mesh network. Instead, MeshRescue must implement an **application-layer Delay-Tolerant Networking (DTN) / Store-Carry-Forward mesh** inside the existing `communication/` package, backed by durable Room storage in `data/local/`.

### Design Principles
1. **Local Database as Anchor (Atomic Persistence)**: Every outbound emergency request is written to `emergency_requests` and enqueued into `mesh_outbox` inside a single **atomic Room transaction**. Communication radios read from and write to local storage asynchronously—never blocking the Compose UI.
2. **Dual-Radio Hybrid Transport**:
   - **Bluetooth Low Energy (BLE) Advertising & Scanning**: Low-power peer discovery (including passive `PendingIntent` wakeup scans) and compact capability/urgency signaling within the legacy 31-byte limit.
   - **BLE GATT**: Fast small-payload exchange (inventory digests, exact critical SOS ID verification, critical SOS packets, and acknowledgements).
   - **Wi-Fi Direct (`WifiP2pManager`)**: On-demand high-bandwidth transport for larger batches or multi-record backlog synchronization, coordinated with active internet/gateway state so existing backhaul is not unnecessarily interrupted.
3. **Play-Services-Independent Core**: Built on standard Android platform APIs (`BluetoothLeAdvertiser`, `BluetoothLeScanner`, `BluetoothGatt`, `WifiP2pManager`) and `AndroidKeyStore` (`ECDSA P-256`) so emergency communication works on AOSP/de-Googled devices without Google Play Services updates.
4. **Controlled Epidemic Forwarding (A → B → C)**: Bounded by unique `messageId` deduplication, Protocol Buffers wire transport paired with deterministic canonical signing bytes, hash-chained mutable hop metadata, strict `maxHops` limits, monotonic/dwell-time TTL expiry that never resets on forward, and exact ID checks for critical SOS packets.

### Package Mapping (Existing Project Structure)
- `communication/bluetooth/` — BLE advertiser, BLE scanner (`PendingIntent` + active), GATT server/client, MTU chunking, payload size guardrails.
- `communication/wifi/` — Wi-Fi Direct (`WifiP2pManager`) discovery, Group Owner negotiation, length-prefixed TCP socket framing, internet/gateway conflict avoidance.
- `communication/discovery/` — Unified `MeshPeer` registry, RSSI/capability scoring, BLE-to-Wi-Fi escalation policy, peer cooldowns.
- `communication/messaging/` — `MeshForegroundService` (for active radio sessions), Protocol Buffers envelope serialization, deterministic canonical signer & `SHA256withECDSA` verifier, `MeshRouter` (TTL, deduplication, store-carry-forward queue, conflict resolution, ACK routing).
- `data/local/` — Room tables for persistent outbox, seen message IDs, per-peer relay tracking, and ACK state (planned `MeshRescueDatabase` v2 migration in Milestone 3B).
- `data/repository/` — Coordinates `EmergencyRepository` and future `MeshRepository` using atomic Room transactions so `domain/usecase/` and `presentation/` stay decoupled from radio APIs.

---

## 2. System & Data Flow Architecture

```mermaid
flowchart TD
    UI["Presentation Layer (Compose + ViewModels)"]
    Domain["Domain Layer (EmergencyRequest + EmergencyRepository)"]
    Repo["RoomEmergencyRepository (Atomic Room Transaction)"]
    DB["Room SQLite (emergency_requests, mesh_outbox, seen_messages, delivery_acks, peer_relays)"]
    Wakeup["PendingIntent BLE Scan Receiver (Passive Background Wakeup)"]
    Service["MeshForegroundService (Active Advertising, GATT & Wi-Fi Transfers)"]
    Router["MeshRouter (Dedup, Dwell TTL, Hop Verify, Priority Queue, ACK Routing)"]
    Discovery["PeerDiscoveryManager (Peer Registry, Transport & Internet Policy)"]
    BLE["BLE Transport (31-Byte Adv, Scanner, GATT Server/Client)"]
    WiFi["Wi-Fi Direct Transport (WifiP2pManager + Length-Prefixed TCP)"]
    Peer["Nearby MeshRescue Device (Peer B / C)"]

    UI -->|"Create or Update Request"| Domain
    Domain --> Repo
    Repo -->|"Single @Transaction: Save Request + Enqueue Outbox"| DB
    DB -->|"Reactive Flow Updates"| UI
    DB <-->|"Read Queued / Write Inbound & ACKs"| Router
    Wakeup -->|"Filtered Match Trigger"| Router
    Service --> Router
    Service --> Discovery
    Router <-->|"Select Best Link"| Discovery
    Discovery -->|"Discovery & Small Payloads <= 4 KB"| BLE
    Discovery -->|"Batch Sync <= 2 MB"| WiFi
    BLE <-->|"GATT Frames"| Peer
    WiFi <-->|"TCP Frames"| Peer
```

---

## 3. Message Lifecycle

1. **Creation (Device A — Offline)**:
   - User submits an emergency report on `EmergencyScreen`.
   - Inside a single **atomic Room transaction**, `RoomEmergencyRepository` saves `EmergencyEntity` into `emergency_requests` (`status = SAVED_LOCALLY`, `mesh_relay_state = QUEUED_FOR_RELAY`) and inserts a signed `MeshEnvelope` into `mesh_outbox` (`priority = CRITICAL` or `HIGH`, `hopCount = 0`, `remainingTtlSeconds = initialTtlSeconds`).
2. **Discovery**:
   - In passive mode, Android's `PendingIntent` BLE scanner listens with hardware `ScanFilter`s for MeshRescue advertisements.
   - When an SOS is queued or the user enables active relay in the foreground, `MeshForegroundService` runs BLE advertising (31-byte legacy frame) and active scanning.
   - When Device B enters range (~10–50 m), `PeerDiscoveryManager` registers Peer B with capability flags and RSSI.
3. **Handshake, Digest & Critical ID Verification**:
   - Device A connects via BLE GATT to Device B and exchanges a compact **inventory digest** (`messageId` hash summary).
   - Because hash/Bloom digests can have false positives, if either device holds `CRITICAL` SOS packets (or digest differences exist), they exchange an **exact list of `CRITICAL` `messageId`s** (16-byte binary UUIDs) so no critical SOS is ever skipped due to a digest collision.
4. **Transfer & Pre-Parse Validation (BLE GATT or Wi-Fi Direct)**:
   - Urgent/small packets (`<= 4 KB`) transfer immediately over BLE GATT (chunked to negotiated MTU).
   - Larger batches (`> 2 KB` or multiple queued items, up to `2 MB` per session) escalate to `WifiP2pManager` TCP streaming if both peers support Wi-Fi Direct and no active internet/gateway upload would be disrupted.
   - Receiving devices validate frame length against hard limits **before** Protocol Buffers deserialization.
5. **Signature Verification, Deduplication & Storage (Device B)**:
   - Device B reconstructs the deterministic canonical bytes of `OriginSignedPacket` and verifies `originSignature` (`SHA256withECDSA`), then authenticates `MutableHopHeader` (`hopCount`, `remainingTtlSeconds`, `previousHopHeaderHash`, `hopSignature`) separately.
   - Validates `0 <= hopCount <= maxHops`, `0 < effectiveRemainingTtlSeconds <= initialTtlSeconds`, and `seen_messages` **before** accepting the forwarded message.
   - If unseen and valid, Device B atomically records `messageId` in `seen_messages`, merges the incident into `emergency_requests` (marked with `inbound_trust_state`), sends a **Link ACK** back to A, and—if `hopCount + 1 < maxHops` and TTL remains—queues a forwarded envelope preserving `OriginSignedPacket` byte-for-byte with `hopCount + 1`, reduced `remainingTtlSeconds`, chained `previousHopHeaderHash`, and B's `hopSignature`.
6. **Store-Carry-Forward (Device B moves to Device C)**:
   - Device B carries the queued envelope in SQLite across app/device restarts until encountering Device C (a Volunteer or Gateway), then transfers it.
7. **End-to-End Acknowledgement & Cleanup**:
   - When a Volunteer/Admin or Internet Gateway processes the request, it emits a `DELIVERY_ACK` envelope that routes back across intermediate peers to Device A.
   - Periodic cleanup purges expired records from `mesh_outbox`, `seen_messages`, and `peer_relays`.

---

## 4. Message Envelope, Transport Serialization & Canonical Signing

### Transport Serialization vs. Deterministic Canonical Signing
- **Wire Transport Format (`Protocol Buffers`)**: All packets transferred over BLE GATT and Wi-Fi Direct TCP sockets are encoded using **Protocol Buffers** (`protobuf`) for compact binary framing, strong backward/forward field compatibility, and zero reflection overhead.
- **Why Ordinary Serialization Is Never Used Directly for Signing**: Ordinary JSON, CBOR, or Protocol Buffers serialization does **not** automatically guarantee deterministic, canonical signature bytes (due to default-value omission rules, map/unknown-field ordering, varint/non-canonical encodings, or serializer version differences across devices).
- **Deterministic Canonical Byte Representation (`CanonicalSigner`)**:
  - Cryptographic signatures (`originSignature` and `hopSignature`) are always computed and verified over an explicit, fixed-order, length-prefixed big-endian binary byte stream—never directly over serialized protobuf/JSON/CBOR output.
  - Every canonical pre-image starts with an ASCII domain-separation tag:
    - Origin packet pre-image: `"MESHRESCUE_V1_ORIGIN"` || `uint32_be(protocolVersion)` || `16B(uuidBytes)` || `16B(correlationUuidBytes)` || `uint16_be(originDeviceId.len)` || `utf8(originDeviceId)` || `uint16_be(originPublicKey.len)` || `originPublicKey` || `uint8(senderRoleOrdinal)` || `uint16_be(authorityCert.len)` || `authorityCert` || `uint8(messageTypeOrdinal)` || `uint8(priorityOrdinal)` || `int64_be(originCreatedAtEpochMs)` || `int64_be(initialTtlSeconds)` || `int32_be(maxHops)` || `int64_be(sequenceNumber)` || `uint32_be(payloadBytes.len)` || `payloadBytes`.
    - Hop header pre-image: `"MESHRESCUE_V1_HOP"` || `16B(uuidBytes)` || `int32_be(hopCount)` || `int64_be(remainingTtlSeconds)` || `uint16_be(relayerDeviceId.len)` || `utf8(relayerDeviceId)` || `uint16_be(relayerPublicKey.len)` || `relayerPublicKey` || `32B(previousHopHeaderHash)`.
  - Each forwarding device stores and forwards the received `OriginSignedPacket` **byte-for-byte** alongside `MutableHopHeader` so no re-encoding can alter origin-signed bytes.

### Separation of Immutable Origin Content vs. Mutable Hop Metadata
A forwarding node (`B`) must increment `hopCount`, decrement `remainingTtlSeconds`, and record itself as the relayer before forwarding to `C`. If those mutable fields were included in the origin's digital signature, every hop would invalidate `originSignature`.

To preserve end-to-end cryptographic integrity across hops, `MeshEnvelope` is split into two distinct structures:

1. **`immutableContent` (`OriginSignedPacket`)** — Created once by Origin A, stored and forwarded **byte-for-byte** without alteration by B or C, and signed by `originPrivateKey`.
2. **`hopMetadata` (`MutableHopHeader`)** — Updated by each forwarding peer, linked via `previousHopHeaderHash`, and signed **per hop** by the immediate relayer (`hopSignature`), bounded strictly by the origin's immutable `maxHops` and `initialTtlSeconds`.

### `MeshEnvelope` Specification

#### A. Immutable Origin-Signed Block (`OriginSignedPacket`)

| Field | Type | Description |
| :--- | :--- | :--- |
| `protocolVersion` | `Int` | Schema version (starts at `1`). |
| `messageId` | `String` | Globally unique time-ordered ID (**UUIDv7** / 16-byte binary UUID). |
| `correlationRequestId` | `String` | Maps to `EmergencyEntity.id` (`UUID`) for updates and ACKs. |
| `originDeviceId` | `String` | Base32/hex digest of `SHA-256(originPublicKey)` (non-MAC). |
| `originPublicKey` | `ByteArray` | Origin's ECDSA P-256 public key in X.509 `SubjectPublicKeyInfo` DER format (~91 bytes). |
| `senderRole` | `Enum` | `CITIZEN`, `VOLUNTEER`, or `ADMIN`. |
| `authorityCert` | `ByteArray?` | Optional agency-signed certificate verifying `VOLUNTEER`/`ADMIN` role offline. |
| `messageType` | `Enum` | `SOS_ALERT`, `EMERGENCY_REQUEST`, `REQUEST_STATUS_UPDATE`, `DELIVERY_ACK`. |
| `priority` | `Enum` | `CRITICAL` (0), `HIGH` (1), `NORMAL` (2), `LOW` (3). |
| `originCreatedAtEpochMs` | `Long` | Origin UTC timestamp (informational / tie-breaking; not sole expiry authority). |
| `initialTtlSeconds` | `Long` | Immutable maximum lifetime set at origin (e.g., `86400`s for SOS, `21600`s for ACK). |
| `maxHops` | `Int` | Immutable hop ceiling set at origin (e.g., `6` for `CRITICAL` SOS, `4` for `NORMAL`). |
| `sequenceNumber` | `Long` | Per-origin monotonic counter for deterministic conflict resolution. |
| `payloadBytes` | `ByteArray` | Canonical/protobuf payload bytes (`EmergencyRequest` fields, status update, or `DeliveryAckPayload`). |
| `originSignature` | `ByteArray` | ASN.1 DER `SHA256withECDSA` signature (~70–72 bytes) over the deterministic `MESHRESCUE_V1_ORIGIN` canonical pre-image. |

#### B. Mutable Per-Hop Forwarding Block (`MutableHopHeader`)

| Field | Type | Description |
| :--- | :--- | :--- |
| `hopCount` | `Int` | `0` at origin; incremented by `+1` by each forwarding device. |
| `remainingTtlSeconds` | `Long` | Remaining lifetime left (`<= initialTtlSeconds`), decremented by dwell + hop cost. |
| `relayerDeviceId` | `String` | `originDeviceId` at hop 0, or the immediate forwarding peer's device ID. |
| `relayerPublicKey` | `ByteArray` | Immediate relayer's ECDSA P-256 public key (`SubjectPublicKeyInfo` DER). |
| `previousHopHeaderHash` | `ByteArray` | 32-byte `SHA-256` hash linking this hop to the prior forwarding state (`SHA-256(originSignature)` at hop `0`; `SHA-256(canonicalBytes(previousHopHeader))` at hop `k >= 1`). |
| `hopSignature` | `ByteArray` | ASN.1 DER `SHA256withECDSA` signature by `relayerPrivateKey` over the deterministic `MESHRESCUE_V1_HOP` canonical pre-image. |

#### How Hop Authentication & Hash Chaining Work Without Breaking `originSignature`
1. Receiver `C` first validates `0 <= hopCount <= immutableContent.maxHops` and `0 < remainingTtlSeconds <= immutableContent.initialTtlSeconds` **before** accepting the forwarded message.
2. Receiver `C` reconstructs the deterministic `MESHRESCUE_V1_ORIGIN` canonical pre-image from the untouched `immutableContent` and verifies `originSignature` (`SHA256withECDSA`) using `originPublicKey` (and confirms `originDeviceId` matches `SHA-256(originPublicKey)`). If invalid, the packet is dropped immediately.
3. Receiver `C` reconstructs `MESHRESCUE_V1_HOP` and verifies `hopSignature` using `relayerPublicKey` (`B`'s key), confirming that `B` attested to `(hopCount, remainingTtlSeconds, previousHopHeaderHash)` and that `relayerDeviceId` matches `SHA-256(relayerPublicKey)`.
4. If `hopCount == 0`, Receiver `C` checks `previousHopHeaderHash == SHA-256(originSignature)` and `relayerDeviceId == originDeviceId`. If `hopCount >= 1` and `C` previously observed the prior hop header, `C` can also verify exact `SHA-256` chain continuity; at minimum, `previousHopHeaderHash` binds B's signature to the exact prior hop state B received.
5. When `C` forwards to `D`, `C` preserves `OriginSignedPacket` **byte-for-byte**, computes `newPrevHash = SHA-256(canonicalBytes(B.hopMetadata))`, increments `hopCount`, decrements `remainingTtlSeconds`, and signs the new `MutableHopHeader` with `C`'s Android Keystore private key.

### Explicit Payload Size Limits & Pre-Parse Validation
Before running Protocol Buffers deserialization on untrusted bytes received over BLE or Wi-Fi Direct, the transport receiver **must** enforce strict bounds:
1. **Envelope Byte Caps (Inner Protocol Payloads)**:
   - **BLE GATT single envelope limit**: `4,096 bytes (4 KB)` max (`2,048 bytes` max for BLE inventory/control payloads). On the BLE radio link, custom outer MR framing (`+12 B`) and session AES-256-GCM encryption (`+28 B`) yield `2,060 B` / `2,088 B` (control) and `4,108 B` / `4,136 B` (global encrypted link unit) as specified in [ble-communication.md](file:///c:/Users/manda/OneDrive/Desktop/meshrescue/docs/architecture/ble-communication.md).
   - **Wi-Fi Direct single envelope limit**: `65,536 bytes (64 KB)` max.
   - **Wi-Fi Direct session batch limit**: `2,097,152 bytes (2 MB)` max per connection.
2. **Pre-Parse Framing Checks**:
   - Read 4-byte unsigned length header; immediately close/reject and apply peer cooldown if `length <= 0` or `length > transportMaxBytes`.
   - Verify trailing CRC32 / frame checksum before allocating parser buffers.
3. **Post-Header / Domain Bounds**:
   - Check `protocolVersion` is supported before decoding payload.
   - Enforce string field bounds (`locationNote <= 256 chars`, `details <= 2,000 chars`, `affectedPeople in 1..10_000`) before writing to Room.

### Separation of Receipt, Relay, and Responder Confirmation States
MeshRescue separates three distinct state axes in local storage and UI so users are never misled:

1. **Incident / Responder Lifecycle (`EmergencyStatus` in `emergency_requests`)**:
   - `SAVED_LOCALLY`, `ACKNOWLEDGED`, `IN_PROGRESS`, `RESOLVED`, `CANCELLED` (what is happening with the emergency itself).
2. **Inbound Receipt & Trust State (`InboundTrustState`)**:
   - `LOCAL_ORIGIN` (created on this device).
   - `MESH_RECEIVED_UNVERIFIED` (received over mesh from an unverified Citizen/peer; valid origin signature, no agency cert).
   - `MESH_RECEIVED_VERIFIED_RESPONDER` (received over mesh with a valid agency-signed `VOLUNTEER`/`ADMIN` certificate).
3. **Outbound Mesh Relay & Confirmation State (`MeshDeliveryState`)**:
   - `NOT_QUEUED` — Local-only draft or relay disabled.
   - `QUEUED_FOR_RELAY` — Persisted in `mesh_outbox`, waiting for a peer.
   - `RELAYED_TO_PEER` — At least one peer returned a **Link ACK** (carrier accepted it; responder has **not** confirmed yet).
   - `CONFIRMED_BY_RESPONDER` — End-to-end `DELIVERY_ACK` (`RESPONDER_RECEIVED`) received from a verified `VOLUNTEER`/`ADMIN`.
   - `SYNCED_TO_GATEWAY` — End-to-end `DELIVERY_ACK` (`GATEWAY_SYNCED`) received from a gateway that uploaded it to Spring Boot.
   - `EXPIRED_UNDELIVERED` — TTL reached `0` before confirmation arrived.

### Planned Room Schema Extensions (`MeshRescueDatabase` v2 Migration)
In `MeshRescueDatabase` (currently `v1`, `emergency_requests`), future **Milestone 3B** will add an explicit `Migration(1, 2)` (no destructive fallback):
1. Columns on `emergency_requests`: `origin_device_id`, `inbound_trust_state`, `mesh_delivery_state`, `hop_count`, `sync_sequence`.
2. `mesh_outbox` (`message_id PRIMARY KEY`, `correlation_request_id`, `priority`, `origin_packet_raw_bytes`, `hop_count`, `remaining_ttl_seconds`, `initial_ttl_seconds`, `previous_hop_header_hash`, `received_elapsed_ms`, `last_checkpoint_elapsed_ms`, `last_checkpoint_wall_ms`, `next_attempt_at_epoch_ms`, `state`).
3. `seen_messages` (`message_id PRIMARY KEY`, `first_seen_at_epoch_ms`, `remaining_ttl_at_seen_seconds`, `last_checkpoint_wall_ms`).
4. `peer_relays` (`message_id`, `peer_device_id`, `relayed_at_epoch_ms`, `PRIMARY KEY(message_id, peer_device_id)`).
5. `delivery_acks` (`ack_id`, `target_message_id`, `correlation_request_id`, `ack_type`, `ack_by_device_id`, `created_at_epoch_ms`, unique index on `(target_message_id, ack_type, ack_by_device_id)`).

### Atomic Room Transaction Requirement
Saving a local emergency request (`EmergencyEntity`) and enqueueing its outbound packet (`MeshOutboxEntity`) **must** execute inside a single atomic Room transaction (`database.withTransaction { ... }` or a `@Transaction` DAO method). This guarantees that a sudden crash, battery death, or OOM kill cannot persist a request in `emergency_requests` that is silently missing from `mesh_outbox`.

---

## 5. Message Expiry Across Restarts, Clock Skew & Forwarding

Relying solely on `expiresAtEpochMs` compared against `System.currentTimeMillis()` breaks offline: un-synchronized phones can have wall clocks skewed by hours or years, causing valid packets to be dropped instantly on arrival or circulate forever.

### Reliable Relative-TTL Accounting Rules
1. **Never Grant a Fresh Lifetime on Forward**:
   - Origin sets an immutable `initialTtlSeconds` inside `OriginSignedPacket`.
   - When Device B receives the packet with `incomingRemaining = hopMetadata.remainingTtlSeconds`, Device B clamps `baseTtl = min(incomingRemaining, immutableContent.initialTtlSeconds)`. Device B can **never** increase `remainingTtlSeconds`.
2. **Same-Boot Dwell Tracking (Immune to Clock Skew)**:
   - On receipt, Device B records `receivedElapsedMs = SystemClock.elapsedRealtime()`.
   - While still in the same boot session (`currentElapsedMs >= lastCheckpointElapsedMs`), elapsed dwell time is purely monotonic:
     `dwellSeconds = (SystemClock.elapsedRealtime() - receivedElapsedMs) / 1000`.
3. **Device Restart / Reboot Recovery**:
   - `SystemClock.elapsedRealtime()` resets to `0` after a device reboot.
   - Room periodically checkpoints `(lastCheckpointElapsedMs, lastCheckpointWallMs, remainingTtlAtCheckpointSeconds)` in `mesh_outbox` (e.g., every 60 seconds while the service runs, and on graceful stop).
   - On startup, if `SystemClock.elapsedRealtime() < lastCheckpointElapsedMs` (a reboot occurred):
     - Compute offline reboot gap from persisted wall-clock delta: `rebootGapSeconds = max(0L, (System.currentTimeMillis() - lastCheckpointWallMs) / 1000)`.
     - Apply a **minimum reboot penalty** (`MIN_REBOOT_PENALTY_SECONDS = 60L`) even if the wall clock jumped backward, so repeated reboots can never freeze TTL indefinitely.
     - Update `remainingTtlAtCheckpointSeconds = max(0L, remainingTtlAtCheckpointSeconds - rebootGapSeconds - MIN_REBOOT_PENALTY_SECONDS)` and reset `receivedElapsedMs = SystemClock.elapsedRealtime()`.
4. **Per-Hop Forwarding Cost**:
   - When Device B transmits a packet to Device C, B computes `effectiveRemaining = currentRemainingTtlSeconds - MIN_HOP_COST_SECONDS` (`MIN_HOP_COST_SECONDS = 5L`), signs `MutableHopHeader` with `effectiveRemaining`, and drops the packet if `effectiveRemaining <= 0`.
5. **Explicit Clock-Reliability Caveat**:
   - Because Android's monotonic `SystemClock.elapsedRealtime()` resets on power-off, **exact expiration cannot be guaranteed when device wall clocks are unreliable across offline reboots** (for example, if a phone's clock jumps backward during a reboot while offline, TTL decays only by `MIN_REBOOT_PENALTY_SECONDS`; if a clock jumps far forward, packets expire conservatively early). MeshRescue treats this conservative bias as safer than allowing expired packets to loop indefinitely.

---

## 6. Device Identity & Cryptography Strategy

- **Why Bluetooth MAC Addresses Are Prohibited**:
  - Android randomizes BLE advertising MAC addresses periodically for privacy.
  - Android 6.0+ restricts programmatic access to the hardware Bluetooth MAC address (`02:00:00:00:00:00` placeholder).
  - A peer's apparent BLE address changes across scans/reboots, making MAC-based identity unusable for routing, deduplication, or incident ownership.
- **MeshRescue Device Identity & Keystore Cryptography**:
  1. **ECDSA P-256 via Android Keystore**: On first launch, the app generates an **ECDSA P-256** (`secp256r1`) keypair inside `AndroidKeyStore` (`KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY`, `KeyProperties.DIGEST_SHA256`), keeping the private key non-exportable.
  2. **Signing Algorithm & DER Encoding**: All `originSignature` and `hopSignature` values use **`SHA256withECDSA`**, producing ASN.1 **DER-encoded** `(r, s)` signatures (typically `70–72` bytes; parsers enforce a `<= 80`-byte maximum bound).
  3. **Public-Key Serialization**: Public keys are serialized in standard X.509 **`SubjectPublicKeyInfo` DER format** (`publicKey.encoded`, ~91 bytes for ECDSA P-256) so any Android API 24+ peer can reconstruct the key with `KeyFactory.getInstance("EC")` and `X509EncodedKeySpec` without external crypto libraries.
  4. **Device Identity Derivation**: `originDeviceId` (and `relayerDeviceId`) is derived deterministically as the lowercase hex or Base32 encoding of the first 16 bytes (128 bits) of **`SHA-256(subjectPublicKeyInfoBytes)`**.
  5. **Privacy vs. Traceability**:
     - Unencrypted BLE advertisements broadcast only an **ephemeral rotating 4-byte session tag** + capability flags so passive scanners cannot track a citizen's physical movements over time.
     - `originDeviceId` and `originPublicKey` are exchanged inside `MeshEnvelope` after connecting.

---

## 7. Discovery, BLE Advertising Payload & Transport Lifecycle

### Legacy 31-Byte BLE Advertising Byte-Budget Analysis
To support `minSdk 24` and maximum device compatibility, MeshRescue must fit within the **31-byte legacy BLE advertising packet limit** (Extended Advertising is optional in Bluetooth 5.0+ and unavailable on many mid/low-tier disaster phones).

When an Android `AdvertiseData` packet is built for connectable discovery:
- **Flags AD Structure (`0x01`)**: Android automatically prepends `3 bytes` (`1B Length [0x02] + 1B Type [0x01] + 1B Flags`).
- **Remaining budget**: `31 - 3 = 28 bytes`.
- **Why combining `0x07` (128-bit UUID) + `0x21` (Service Data 128-bit UUID) fails**:
  - Complete 128-bit Service UUID (`0x07`) = `1B Length + 1B Type + 16B UUID = 18 bytes`.
  - Service Data 128-bit UUID (`0x21`) = `1B Length + 1B Type + 16B UUID = 18 bytes` *before any payload bytes*.
  - `3 + 18 + 18 = 39 bytes > 31 bytes` → Android fails with `ADVERTISE_FAILED_DATA_TOO_LARGE`.

### Canonical 31-Byte MeshRescue BLE Encoding (AD Type `0x21`)
MeshRescue uses a **single `Service Data - 128-bit UUID` (`0x21`) AD structure** in the primary advertisement (without a redundant `0x07` UUID list and without requiring a Bluetooth SIG-assigned 16-bit Manufacturer Company ID):

| Offset | Size | Content |
| :--- | :--- | :--- |
| `0..2` | **3 bytes** | Flags AD (`0x02, 0x01, flags`) — added by Android when connectable |
| `3` | **1 byte** | Service Data AD Length (`0x1B` = 27 bytes following) |
| `4` | **1 byte** | AD Type (`0x21` = Service Data - 128-bit UUID) |
| `5..20` | **16 bytes** | MeshRescue 128-bit Service UUID (`6868e600-b21b-48dc-9c40-d771ed0f2266`, reserved Type-4 UUID) |
| `21` | **1 byte** | `versionAndFlags`: bits `7..4` `protocolVersion` (`1`), bits `3..0` flags (`bit 0 = hasCritical`, `bit 1 = hasPendingRelay`, `bit 2 = isVerifiedResponder`, `bit 3 = hasInternetGateway`) |
| `22..25` | **4 bytes** | `ephemeralNodeTag` (big-endian random 32-bit tag rotating every **15 minutes**; prevents passive MAC/tag tracking) |
| `26..29` | **4 bytes** | `inventoryDigest32` (big-endian 32-bit FNV/CRC summary hint of current outbox IDs to skip empty connects) |
| `30` | **1 byte** | `capabilityAndQueue` (**Locked Layout**): bit `7` (`0x80`) reserved and **must be zero** (rejected if non-zero); bits `6..5` (`0x60`) `powerTier` (`0..3`: `0 = PASSIVE_STANDBY`, `1 = BATTERY_SAVER`, `2 = ACTIVE_RELAY`, `3 = SOS_BURST`); bit `4` (`0x10`) `wifiDirectReady`; bits `3..0` (`0x0F`) `queueCountBucket` (`0..15`) |
| **Total** | **31 bytes** | **Exact 31-byte legacy BLE advertisement (`3 + 1 + 1 + 16 + 10 = 31 bytes`)** |

> **Scanning Compatibility**: Scanners filter using `ScanFilter.Builder().setServiceData(MESH_SERVICE_UUID, byteArrayOf(), byteArrayOf())` (or version-masked prefix), which matches AD Type `0x21` directly in the primary advertisement without requiring scan-response packets.

### Transport Evaluation

| Capability | BLE Advertising / Scanning | BLE GATT | Wi-Fi Direct (`WifiP2pManager`) |
| :--- | :--- | :--- | :--- |
| **Role in MeshRescue** | Discovery & 10-byte status signaling | Digest exchange, exact critical ID check, small packets (`<= 4 KB`), ACKs | Bulk backlog transfer (`> 2 KB` up to `2 MB`) |
| **Setup Latency** | Instant | Fast (~0.3–1.5 s) | Slow (~2–8 s Group Owner negotiation) |
| **Battery Impact** | Low (filtered `PendingIntent` or duty-cycled) | Low–Moderate | High during active group |
| **Play Services Required** | No | No | No |

### Connection, Reconnection & Interrupted Transfers
1. **BLE GATT Handshake**:
   - Connect only to peers not in cooldown (`peerCooldownUntilEpochMs`).
   - Request MTU `512` (fallback to `23` bytes with chunked framing `[chunkHeader, payloadBytes]`).
   - Exchange **Inventory Digest**; if `hasCritical` flag is set or digest differs, exchange **exact 16-byte `CRITICAL` `messageId` list** before deciding what to transfer.
2. **Escalation to Wi-Fi Direct & Internet/Gateway Coordination**:
   - Stay on BLE GATT for `<= 4 KB` critical SOS packets and ACKs.
   - Escalate to `WifiP2pManager` only when missing backlog exceeds `2 KB` or `> 3` queued messages, both peers signal Wi-Fi Direct capability, **and** Wi-Fi Direct will not disrupt an active internet backhaul or backend gateway sync:
     - Check `ConnectivityManager` (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`) and `WorkManager` Spring Boot sync state before starting `WifiP2pManager` group formation.
     - If an active Spring Boot gateway upload/download is running (or the device holds validated Wi-Fi STA internet and is acting as a gateway), **defer Wi-Fi Direct group negotiation** and keep using BLE GATT for peer SOS exchange so backend synchronization is not interrupted.
     - Initiate Wi-Fi Direct bulk transfer only when no internet backhaul/gateway transfer is active or when explicitly requested by the user.
3. **Interrupted Transfer Recovery**:
   - Partial chunks are buffered in memory/temp buffer up to the pre-parse size cap and discarded if CRC32 fails or the socket drops.
   - Successfully persisted packets are immediately recorded in `seen_messages` and `peer_relays`, so reconnection resumes only un-transferred `messageId`s with exponential backoff (`5s → 15s → 45s`, capped).
   - Always close `BluetoothGatt` cleanly on disconnect or `10s` transfer timeout.

---

## 8. Multi-Hop Forwarding, Duplicate Prevention & Conflict Resolution

### Multi-Hop Forwarding (`A → B → C`)
1. Device A creates packet `M1` (`hopCount = 0`, `maxHops = 6`, `remainingTtlSeconds = initialTtlSeconds`).
2. Device A transfers `M1` to Device B over BLE GATT or Wi-Fi Direct.
3. Device B validates size limits, `originSignature` (`OriginSignedPacket`), `hopSignature` + `previousHopHeaderHash` (`MutableHopHeader`), hop count (`<= maxHops`), TTL (`0 < remaining <= initialTtlSeconds`), and `seen_messages`, persists `M1`, and returns a **Link ACK** to A.
4. If `hopCount + 1 < maxHops` and `effectiveRemainingTtlSeconds > 0`, Device B queues a forwarded envelope in `mesh_outbox` preserving `OriginSignedPacket` **byte-for-byte**, with `hopCount = 1`, `remainingTtlSeconds = effectiveRemainingTtlSeconds`, `previousHopHeaderHash = SHA-256(canonicalBytes(A.hopMetadata))`, and B's own `hopSignature`.
5. When B encounters C, B compares digests (and exact critical IDs), then transfers `M1` (`hopCount = 1`) to C.

### Duplicate Prevention & Storm Control
- **Two-Layer Deduplication**: In-memory `LruCache` (5,000 IDs) + persistent Room `seen_messages` table.
- **Per-Peer Relay Suppression**: `peer_relays` records `(messageId, peerDeviceId)` after Link ACK so B never keeps re-sending `M1` to the same peer A or C.
- **Exact Verification for Critical SOS**: Bloom/digest summaries can produce false positives; `CRITICAL` SOS IDs are always verified with an exact ID list before suppressing transmission.
- **Priority Queue & Jitter**: `mesh_outbox` drains by `(priority ASC, originCreatedAtEpochMs ASC)` with a `150–600 ms` jitter before connecting to reduce RF collisions in dense crowds.

### Conflicting Updates Resolution
When concurrent offline updates target the same `correlationRequestId`:
1. **Same-Origin Edits**: Higher `sequenceNumber` wins (immune to wall-clock skew).
2. **Cross-Origin Status Updates**: Verified `VOLUNTEER`/`ADMIN` status transitions (`ACKNOWLEDGED` → `IN_PROGRESS` → `RESOLVED`) take precedence over `SAVED_LOCALLY` for status fields, while origin `CITIZEN` updates remain preserved when non-terminal.
3. **Deterministic Tie-Breaker**: `(originCreatedAtEpochMs DESC, originDeviceId ASC)`.
4. **Safety Rule**: Unverified peers cannot cancel or delete another device's `CRITICAL` SOS request.

---

## 9. Store-and-Forward Mechanism

- Outbound packets stay durably in `mesh_outbox` inside `meshrescue.db` when zero peers are nearby, surviving app kills and reboots.
- **Queue Quota & Eviction**:
  - Cap at `500` active relay packets or `25 MB` relay storage.
  - Evict in strict order: (1) expired packets (`effectiveRemainingTtlSeconds <= 0`), (2) confirmed `LOW`/`NORMAL` packets, (3) oldest relayed `LOW` → `NORMAL` packets from other origins.
  - Own unconfirmed `CRITICAL` SOS requests are evicted last.

---

## 10. Acknowledgement Routing Strategy

MeshRescue strictly distinguishes **Hop Link ACKs** (transport layer) from **End-to-End `DELIVERY_ACK` Envelopes** (multi-hop reverse routing):

### 1. Link ACK (Single Hop: A ↔ B)
- Returned synchronously on the active GATT characteristic or TCP socket once Device B validates and writes `M1` to Room.
- Device A records `(M1.messageId, B.deviceId)` in `peer_relays` and updates local `mesh_delivery_state` from `QUEUED_FOR_RELAY` to `RELAYED_TO_PEER`.

### 2. Multi-Hop Reverse `DELIVERY_ACK` Routing (`C → B → A`)
Because intermediate devices move unpredictably and do not maintain static reverse routing tables, end-to-end ACKs propagate using **bounded epidemic reverse flooding** with target short-circuiting:
1. **ACK Generation (Device C — Responder or Gateway)**:
   - When a verified `VOLUNTEER`/`ADMIN` receives `M1` (`RESPONDER_RECEIVED`) or a Gateway uploads `M1` to Spring Boot (`GATEWAY_SYNCED`), Device C generates a compact `MeshEnvelope` (`messageType = DELIVERY_ACK`, `priority = HIGH`, `maxHops = 6`, `initialTtlSeconds = 21600`):
     - `payload`: `DeliveryAckPayload(targetMessageId, correlationRequestId, targetOriginDeviceId, ackType, ackCreatedAtEpochMs)`.
     - Signed by `C` (`originSignature` + `authorityCert` if Responder).
2. **Reverse Propagation Across Intermediate Peers (`C → B → A`)**:
   - Device C places the `DELIVERY_ACK` in its `mesh_outbox` and advertises it in inventory digests.
   - Intermediate Peer B receives the `DELIVERY_ACK`, verifies `originSignature`, records `ack.messageId` in `seen_messages`, and stores the ACK in `delivery_acks`.
   - **Relay Optimization**: If B is still holding `targetMessageId` in `mesh_outbox` and the ACK is `GATEWAY_SYNCED`, B can stop aggressively retrying `targetMessageId` to other peers (or downgrade its priority) while forwarding the `DELIVERY_ACK` onward (`hopCount + 1`).
3. **Target Arrival & Short-Circuit (Device A)**:
   - When `targetOriginDeviceId == A.deviceId`, Device A updates `emergency_requests.mesh_delivery_state` (`CONFIRMED_BY_RESPONDER` or `SYNCED_TO_GATEWAY`), removes `targetMessageId` from active retry, and **does not re-queue** the `DELIVERY_ACK` further (`stopForwardingAtTarget = true`).

### 3. Duplicate ACK Handling & Retry Behavior
- **Duplicate ACK Suppression**:
  - `seen_messages` deduplicates by `ack.messageId` so loops (`C → B → D → B`) drop immediately.
  - `delivery_acks` enforces a unique composite constraint on `(target_message_id, ack_type, ack_by_device_id)`, ensuring multiple converging paths (`C → B → A` and `C → E → A`) update Device A cleanly once without duplicate notifications.
- **Retry Behavior When ACK Is Missing**:
  - Until a `CONFIRMED_BY_RESPONDER` or `SYNCED_TO_GATEWAY` ACK arrives (or TTL expires), Device A keeps its `CRITICAL` SOS in `mesh_outbox` and continues offering it to **newly discovered peers** not present in `peer_relays`.
  - Failed transfer attempts to an unresponsive peer use exponential backoff (`30s → 120s → 300s`).

---

## 11. Authority Trust & Security Considerations

### Offline Authority Trust Model (Bundled Root Keys)
- **Bundled Agency Root Public Keys**: Trusted emergency-agency root public keys (ECDSA P-256 `SubjectPublicKeyInfo` DER, tagged with `rootKeyId`) are bundled read-only inside the Android application.
- **No Embedded Private Keys**: Agency private signing keys are **never** embedded in the APK or client storage; only the backend/agency provisioning authority holds signing keys.
- **Offline Certificate Verification**:
  - When a `VOLUNTEER` or `ADMIN` authenticates with the agency backend prior to deployment, they receive a signed `authorityCert` binding `(subjectDeviceId, subjectPublicKey, assignedRole, issuedAtEpochMs, expiresAtEpochMs, rootKeyId)` signed with `SHA256withECDSA` by an agency root key.
  - Offline peers verify `authorityCert` against the bundled agency root public keys before trusting `VOLUNTEER` or `ADMIN` status updates or `RESPONDER_RECEIVED` ACKs.
  - If `authorityCert` is missing, malformed, or fails signature verification, the packet is not trusted as an official responder action (`InboundTrustState.MESH_RECEIVED_UNVERIFIED`).
- **Deferred Feature**: Ad-hoc peer-to-peer **QR-code trust exchange** for field-appointed responders without prior backend provisioning is explicitly deferred to a future milestone.

### Threat & Mitigation Matrix

| Threat | Mitigation |
| :--- | :--- |
| **Message Tampering in Transit** | `originSignature` (`SHA256withECDSA`) covers deterministic canonical bytes of `OriginSignedPacket` (preserved byte-for-byte); `hopSignature` + `previousHopHeaderHash` authenticate `(hopCount, remainingTtlSeconds, relayerDeviceId)` per hop. |
| **Fake Responder / Admin Spoofing** | `VOLUNTEER` and `ADMIN` claims require a valid `authorityCert` verified offline against bundled agency root public keys (agency private keys are never in the app). Unverified relays render as `MESH_RECEIVED_UNVERIFIED`. |
| **TTL Inflation / Infinite Loops** | Receivers validate `0 <= hopCount <= maxHops` and `0 < remainingTtlSeconds <= initialTtlSeconds` before acceptance, alongside `seen_messages` dedup and minimum dwell/hop/reboot penalties. |
| **Oversized / Malformed Payloads** | Pre-parse byte caps (`4 KB` BLE / `64 KB` Wi-Fi envelope / `2 MB` batch) and field bounds run before Protocol Buffers deserialization or Room insertion. |
| **Passive Tracking** | BLE advertisements rotate `ephemeralNodeTag`; hardware MAC addresses are never used for identity. |
| **Local Key Exposure** | Device P-256 private key resides in `AndroidKeyStore`; exclude sensitive key/identity stores from Android cloud backup (`android:allowBackup` / `dataExtractionRules`). |

---

## 12. Android Permission Matrix & Background Execution Model

### Runtime & Manifest Permission Matrix (`minSdk 24` – `targetSdk 36`)

#### A. Bluetooth LE (`communication/bluetooth/`)

| API Range | Manifest & Runtime Permissions | Notes |
| :--- | :--- | :--- |
| **API 24–30 (Android 7–11)** | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` (runtime) | `ACCESS_FINE_LOCATION` is required by Android OS for BLE scan results. |
| **API 31–32 (Android 12–12L)** | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` (runtime); `BLUETOOTH`, `BLUETOOTH_ADMIN` (`maxSdkVersion="30"`) | `neverForLocation` flag may be added on `BLUETOOTH_SCAN` only if BLE is never used to infer location; note Wi-Fi Direct still needs `ACCESS_FINE_LOCATION` on API 31–32. |
| **API 33+ (Android 13–16 / SDK 36)** | `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS` (runtime) | `POST_NOTIFICATIONS` required for visible Foreground Service notification. |
| **API 34+ (Android 14+)** | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Required when running active `MeshForegroundService` (`connectedDevice` type). |

#### B. Wi-Fi Direct (`communication/wifi/`)

| API Range | Manifest & Runtime Permissions | Location Mode Requirement |
| :--- | :--- | :--- |
| **API 24–32 (Android 7–12L)** | `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `ACCESS_NETWORK_STATE`, `INTERNET` (normal); `ACCESS_FINE_LOCATION` (runtime) | **System Location Mode (`LocationManager.isLocationEnabled()`) MUST be ON** on API 28–32 for `discoverPeers()` / `requestPeers()` to return results. `INTERNET` is required for offline local TCP sockets over the P2P interface. |
| **API 33+ (Android 13–16 / SDK 36)** | `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `ACCESS_NETWORK_STATE`, `INTERNET` (normal); `NEARBY_WIFI_DEVICES` (`usesPermissionFlags="neverForLocation"`, runtime) | Decoupled from `ACCESS_FINE_LOCATION` and System Location Mode when `neverForLocation` is declared. (`ACCESS_FINE_LOCATION` can be capped with `maxSdkVersion="32"` if no GPS feature requires it, or kept separately for future Milestone 5 GPS). |

### Background Execution Model (Passive `PendingIntent` vs. Foreground Service)
1. **Passive Background Discovery (No Foreground Service Needed)**:
   - Android 8.0+ (API 26+) supports `BluetoothLeScanner.startScan(filters, settings, pendingIntent)` to wake a `BroadcastReceiver` when a matching MeshRescue `0x21` advertisement is seen, even if the app process is terminated.
   - Constraints: Must use explicit `ScanFilter`s, runs at low power duty cycles, and does **not** perform BLE advertising or sustained socket transfers.
2. **Active Mesh Session (`MeshForegroundService` — `connectedDevice`)**:
   - Required when the app must **advertise over BLE**, host a **GATT server**, or run **multi-packet GATT / Wi-Fi Direct transfers**.
   - Must stay compliant with Android's BLE scan-start throttling (max 5 scan starts per 30 seconds) by keeping filtered scans long-lived rather than restarting frequently.
3. **Android 12+ (API 31+) & Android 14+ (API 34+) Foreground Service Launch Restrictions**:
   - Background apps cannot freely call `startForegroundService()` (`ForegroundServiceStartNotAllowedException`).
   - Furthermore, on Android 14+, starting a `connectedDevice` foreground service requires that the required runtime Bluetooth/Nearby permissions are already granted.
   - **Safe Lifecycle Strategy**:
     - Start `MeshForegroundService` **from the foreground** when the user initiates an SOS or enables *"Active Mesh Relay"* in `SettingsScreen`.
     - When woken in the background via a `PendingIntent` BLE scan on Android 12+: attempt short-lived `goAsync()` / `WorkManager` handoff if permitted, catch `ForegroundServiceStartNotAllowedException` defensively, and post a high-priority local notification (*"Nearby MeshRescue Peer Detected — Tap to Relay/Sync"*) so the user can bring the app to the foreground to complete active transfers.

---

## 13. Known Limitations & Implementation Milestones

### Technical Limitations
1. **Physical Range & Density**: BLE range is ~10–50 m (less through rubble); multi-hop delivery requires physical proximity or moving carriers.
2. **Android-Only Initially**: BLE GATT and `WifiP2pManager` are Android-first; iOS interoperability requires a shared BLE GATT profile in a later phase.
3. **Wi-Fi Direct OEM Variance & STA Conflict**: Some OEMs interrupt STA Wi-Fi or restrict concurrent P2P groups; Wi-Fi Direct is deferred when active internet/gateway transfers are running, while BLE GATT ensures baseline SOS delivery.
4. **Unreliable Offline Clocks**: Exact message expiration cannot be guaranteed if a device's wall clock shifts unpredictably across offline reboots (`elapsedRealtime()` resets on reboot); MeshRescue uses monotonic dwell time within a boot session and conservative reboot penalties.

### Implementation Milestones (Milestone 3A–3E)
- **Milestone 3A — Architecture Design *(Current Document)***:
  - Finalize Protocol Buffers transport design, deterministic canonical signing specification, `AndroidKeyStore` ECDSA P-256 identity, bundled authority root-key verification, relative-TTL rules, 31-byte BLE encoding, permission matrix, and ACK routing.
- **Milestone 3B — Protocol & Durable Message Queue**:
  - Implement split `OriginSignedPacket` + `MutableHopHeader`, deterministic canonical byte encoder, `SHA256withECDSA` (`AndroidKeyStore`) signer/verifier, bundled root-key cert validator, pre-parse size validators, relative-TTL accounting, `MeshRouter` (dedup, exact critical ID check, ACK routing), and `MeshRescueDatabase` v2 migration (`mesh_outbox`, `seen_messages`, `peer_relays`, `delivery_acks`).
  - Unit-test `A → B → C` forwarding, hash chaining, TTL across simulated reboots, signature separation, and ACK short-circuiting without hardware.
- **Milestone 3C — BLE Discovery & Communication**:
  - Implement the detailed design in [ble-communication.md](file:///c:/Users/manda/OneDrive/Desktop/meshrescue/docs/architecture/ble-communication.md): outer Protobuf transport framing (`protobuf-javalite 4.36.2` / Gradle plugin `0.10.1` preserving `CanonicalMessageCodec` signing bytes), locked Type-4 UUIDs (`6868e600-b21b-48dc-9c40-d771ed0f2266` service + 5 GATT characteristics), API 24–36 permission & Location Mode checker, `PendingIntent` scan receiver, `MeshForegroundService` (foreground-started with Android 12+/14+ guards), 31-byte `0x21` BLE advertiser/scanner, ECDH+AES-GCM session security, and chunked BLE GATT transfer with exact critical SOS ID verification.
- **Milestone 3D — Wi-Fi Direct & Bulk Synchronization**:
  - Implement `WifiP2pManager` escalation (`> 2 KB`), `ConnectivityManager`/gateway conflict coordination, interrupted chunk cleanup/resume, and `DELIVERY_ACK` reverse routing back to origin.
- **Milestone 3E — Multi-Device Reliability Testing**:
  - Test 3+ physical devices (`A → B → C`) in Airplane Mode, verify reboot TTL persistence and ACK convergence, expose `MeshDeliveryState` badges in `RequestsScreen` / `DashboardScreen`, and tune power profiles in `SettingsScreen`.
