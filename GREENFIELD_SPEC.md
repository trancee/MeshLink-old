# MeshLink — Greenfield Project Specification

> **Purpose:** This document specifies every concept, protocol, and design
> decision required to build MeshLink from scratch. It is intentionally
> general — implementations may improve on any detail provided the specified
> behavior and interoperability contracts are preserved. All referenced RFCs
> are available in the `docs/` folder of the original project.
>
> **Audience:** An engineering team with no prior exposure to this codebase.
>
> **Reading guide:** Sections are numbered and cross-referenced. Concepts
> defined in §2 (Domain Model) are **bolded** on first use in later sections.
> RFC citations use the format `[RFC NNNN §X.Y]` and are collected in
> §15 (RFC Reference Map).

---

## Table of Contents

1. [Vision & Scope](#1-vision--scope)
2. [Domain Model & Ubiquitous Language](#2-domain-model--ubiquitous-language)
3. [Architecture & Cross-Platform Strategy](#3-architecture--cross-platform-strategy)
4. [Transport Layer — BLE GATT + L2CAP](#4-transport-layer--ble-gatt--l2cap)
5. [Wire Format & Binary Protocol](#5-wire-format--binary-protocol)
6. [Security — Encryption, Identity, Trust](#6-security--encryption-identity-trust)
7. [Routing — Babel Adaptation for BLE](#7-routing--babel-adaptation-for-ble)
8. [Transfer — Chunking, SACK, Congestion Control](#8-transfer--chunking-sack-congestion-control)
9. [Messaging — Unicast, Broadcast, Delivery Semantics](#9-messaging--unicast-broadcast-delivery-semantics)
10. [Power Management & Presence Detection](#10-power-management--presence-detection)
11. [Diagnostics & Observability](#11-diagnostics--observability)
12. [Platform Considerations](#12-platform-considerations)
13. [Testing Strategy](#13-testing-strategy)
14. [Reference Applications & Distribution](#14-reference-applications--distribution)
15. [RFC Reference Map & Appendices](#15-rfc-reference-map--appendices)

---

<!-- END TOC -->

## 1. Vision & Scope

### 1.1 What MeshLink Is

MeshLink is a **library-first SDK** that enables developers to embed encrypted,
serverless, offline-capable messaging into mobile, desktop, and embedded
applications. All communication occurs over **Bluetooth Low Energy (BLE) mesh
networks** — no internet, no servers, no user accounts.

The library provides:

- **Multi-hop mesh routing** with proactive route propagation and composite
  quality metrics
- **Two-layer encryption** — Noise XX hop-by-hop transport security and
  Noise K end-to-end payload confidentiality
- **Large message transfer** with chunking, selective acknowledgements, and
  congestion control
- **Power-aware operation** that automatically adjusts radio behavior based on
  battery state
- **Cross-platform support** — Android, iOS, macOS, Linux, and JVM from a
  single shared codebase (~85% code sharing)
- **Zero external crypto dependencies** — pure-Kotlin fallback implementations
  of all cryptographic primitives, with platform-native acceleration where
  available

### 1.2 What MeshLink Is Not

- Not a standalone application — it is a library integrated by a **Consuming
  App** (see §2)
- Not an internet relay or bridge — communication is BLE-proximity only
  (~30–100m range)
- Not a group messaging system (v1 scope) — 1:1 encrypted and flood-broadcast
  are the two messaging modes
- Not a persistence layer — messages are ephemeral; the Consuming App is
  responsible for storage

### 1.3 Target Platforms

| Platform | Minimum Version | Notes |
|----------|----------------|-------|
| Android  | API 26 (8.0)   | BLE advertising APIs; pure-Kotlin crypto on API 26–32, JCA on 33+ |
| iOS      | 14+            | Stable L2CAP CoC + modern CoreBluetooth APIs |
| macOS    | arm64          | CoreBluetooth, Keychain |
| Linux    | arm64, x64     | Raw HCI/L2CAP sockets via BlueZ kernel API |
| JVM      | Java 21        | JCA crypto; BLE via BlueZ D-Bus (Linux only) |

### 1.4 Design Principles

1. **Library-first** — the SDK ships as a dependency; a reference app
   demonstrates integration patterns but is not the product.
2. **Zero external dependencies** — the core library must not pull in
   third-party libraries at runtime. Cryptographic primitives are
   implemented in shared code with platform-native acceleration.
3. **Single shared implementation** — protocol logic lives in shared
   (cross-platform) code to prevent protocol drift between platforms.
4. **Encryption mandatory by default** — plaintext mode exists for testing
   but `start()` fails without a crypto provider unless explicitly opted out.
5. **Observable, not opaque** — a single diagnostic event stream is the sole
   observability surface. No console output in release builds.
6. **Deterministic testability** — all timers use injectable clocks; an
   in-process virtual transport replaces real BLE hardware in tests.

### 1.5 License & Distribution

- **License:** Unlicense (public domain dedication).
- **Android:** Maven Central (`io.meshlink:meshlink:<version>`). Gradle KMP
  plugin resolves the correct platform artifact.
- **iOS / macOS:** Swift Package Manager via XCFramework (GitHub release tags).
- **Versioning:** Semantic versioning. Library version is decoupled from
  protocol version (see §5.9).

---

<!-- END §1 -->

## 2. Domain Model & Ubiquitous Language

This section defines every term used throughout the specification. These are
canonical — avoid the listed aliases to prevent ambiguity.

### 2.1 Actors & Roles

| Term | Definition | Avoid |
|------|-----------|-------|
| **Peer** | A device running MeshLink that participates in the mesh network. | "node" (graph-theory only), "device" (hardware only) |
| **Neighbor** | A Peer within direct BLE range (1 hop) with an active or possible GATT connection. | "adjacent node" |
| **Relay** | A Peer that forwards a **Routed Message** without being the sender or recipient. | "forwarder" |
| **Central** | The BLE role that initiates a GATT connection, determined by the **Tie-Breaking Rule** (§4.4). | "initiator" |
| **Peripheral** | The BLE role that accepts an inbound GATT connection. | "server" |
| **Consuming App** | The third-party application that integrates the MeshLink library. | "host app" |

### 2.2 Identity & Trust

| Term | Definition |
|------|-----------|
| **Identity** | A pair of static keypairs — one Ed25519 (signing) and one X25519 (key agreement) — generated on first launch. The X25519 public key is the root of the Peer's identity. |
| **Key Hash** | First 8 bytes of SHA-256 of the Peer's X25519 public key. Used as the wire-level peer identifier everywhere. 64-bit collision resistance (~5×10⁻¹² at 10K peers). |
| **Public Key** | The Ed25519 public key uniquely identifying a Peer. Used for broadcast signing and delivery ACK authentication. |
| **TOFU** | Trust-On-First-Use — the Public Key is pinned on first successful Noise XX handshake. Analogous to SSH `known_hosts`. See [RFC 7435] for the concept. |
| **Key Pinning** | Associating a Public Key with a Peer on first contact. Two modes: **Strict** (reject changes) and **Soft Re-pin** (accept changes silently). Both emit a key-change event. |
| **Replay Counter** | Monotonic uint64 per sender inside the **Sealed Message**, used with a 64-entry sliding window (DTLS-style, per [RFC 6347 §4.1.2.6]) to reject replayed messages. |
| **Replay Window** | 64-counter sliding window per sender for replay protection. Tolerates multi-path reordering. |

### 2.3 Transport

| Term | Definition |
|------|-----------|
| **BLE Transport** | Abstraction interface between mesh logic and platform BLE hardware. The sole FFI/platform boundary. |
| **Advertisement** | 16-byte BLE advertisement payload carrying protocol version, power mode, mesh hash, L2CAP PSM, and Key Hash. |
| **L2CAP CoC** | BLE L2CAP Connection-Oriented Channel — stream-oriented data channel with credit-based flow control. Preferred data plane when both peers support it. |
| **GATT Fallback** | Automatic degradation to GATT Data Characteristics when L2CAP is unavailable or fails. |
| **MTU** | Maximum Transmission Unit — negotiated maximum bytes per BLE GATT write. |
| **PSM** | Protocol/Service Multiplexer — 2-byte identifier assigned by the OS for L2CAP channels (dynamic range 128–255). |
| **Type Prefix** | 1-byte header on every GATT write identifying the message type (`0x00`–`0x0B`). |

### 2.4 Connections

| Term | Definition |
|------|-----------|
| **Connection Slot** | One unit of the per-power-mode connection budget, shared across inbound and outbound. |
| **Persistent Connection** | GATT connection maintained to a top-priority Neighbor, filling available slots. |
| **On-demand Connection** | Temporary connection initiated to deliver a message, evicting the lowest-priority Persistent Connection if needed. |
| **Tie-Breaking Rule** | Deterministic role assignment: higher Power Mode → Central; same mode → higher Key Hash (lexicographic unsigned byte comparison) → Central. |

### 2.5 Messaging

| Term | Definition |
|------|-----------|
| **Direct Message** | 1:1 end-to-end encrypted message sealed with Noise K (two-DH: `DH(e,rs)` + `DH(s,rs)`), with optional Delivery ACK. |
| **Broadcast** | Signed (Ed25519) but unencrypted message delivered to all reachable Peers within `broadcastTtl` hops. |
| **Sealed Message** | Output of E2E encryption — ephemeral public key + ciphertext only the recipient can decrypt. |
| **Routed Message** | Multi-hop envelope containing a Sealed Message + routing metadata (origin, destination, hop count, Visited Filter). |
| **Message ID** | 128-bit random identifier (16 bytes, CSPRNG) for deduplication. Collision probability ~2⁻⁶⁴. Also serves as relay-level dedup key (replacing cleartext replay counter). |
| **Payload** | Raw bytes the Consuming App provides to `send()`. |
| **Delivery ACK** | Signed (Ed25519) confirmation that the recipient received and decrypted a Direct Message. |
| **NACK** | Negative acknowledgment with a reason code (`bufferFull`, `unknownDestination`, `decryptFailed`, `rateLimited`). |

### 2.6 Transfers (Chunking)

| Term | Definition |
|------|-----------|
| **Chunk** | A BLE-sized byte range of E2E ciphertext carrying a Message ID and sequence number. |
| **Transfer** | A single chunked transmission of one message's ciphertext between two adjacent Peers. |
| **Chunk ACK (SACK)** | 64-bit selective ACK bitmask covering chunks `[base_seq, base_seq+63]`. |
| **Byte-Offset Resume** | On disconnect, receiver reports total bytes received; sender resumes at that offset with the new connection's chunk size. |
| **Chunk Inactivity Timeout** | Timer (default 30s) that drops an incomplete Transfer if no new Chunk arrives. Resets on each received chunk. |

### 2.7 Encryption

| Term | Definition |
|------|-----------|
| **E2E Encryption** | Noise K (`Noise_K_25519_ChaChaPoly_SHA256`) — two-DH one-shot encryption from sender to final recipient: `DH(e,rs)` for forward secrecy + `DH(s,rs)` for sender authentication. See §6.2. |
| **Hop-by-Hop Encryption** | Noise XX (`Noise_XX_25519_ChaChaPoly_SHA256`) session encryption between adjacent Neighbors. See §6.3. |
| **Noise XX Session** | Authenticated encrypted channel established via a 3-message Noise XX handshake. |
| **Key Rotation** | Generating new keypairs via `rotateIdentity()`, signing the announcement with the old key, broadcasting to all Peers. |

### 2.8 Routing

| Term | Definition |
|------|-----------|
| **Routing Table** | Local structure mapping each known Peer to the best Neighbor (next-hop), built from Babel Hello/Update propagation. |
| **Primary Route** | Lowest-cost path to a destination. |
| **Backup Route** | Second-lowest-cost path via a *different* Next-Hop than the Primary. |
| **Route Cost** | Cumulative per-link quality score: `RSSI_base × loss_multiplier × freshness_penalty + stability_penalty`. Lower is better. |
| **Route Retraction** | An Update with `metric = 0xFFFF` (infinity) signaling unreachability. |
| **Visited Filter** | Fixed 16-byte (128-bit) Bloom filter of peer IDs that have forwarded a Routed Message, for loop prevention. Replaces a variable-length visited list. |
| **Dedup Set** | Time-and-count-bounded in-memory set of recently-seen Message IDs (default 100K entries, 300s TTL). |
| **Cut-Through Forwarding** | Relay model where Chunks are forwarded as they arrive without waiting for full reassembly. |

### 2.9 Power Management

| Term | Definition |
|------|-----------|
| **Power Mode** | One of three tiers — Performance, Balanced, Power Saver — selected by: `customPowerMode` > charging > battery level. |
| **Hysteresis** | Two-layer anti-flap: ±2% dead zone on battery thresholds + 30s time delay for downward transitions. Upward transitions are immediate. |
| **Connection Eviction** | Removing lowest-priority connections when a mode downgrade reduces the connection budget. |
| **Eviction Grace Period** | 30s window during downgrade where connections with active transfers are not evicted. |

### 2.10 Presence Detection

| Term | Definition |
|------|-----------|
| **Adaptive Timeout** | Per-peer presence timeout: `max(own_mode.timeout, peer_mode.timeout)`. |
| **Eviction Hardening** | Peer must miss 2 consecutive sweep intervals before being marked Gone. |
| **Peer Lifecycle** | Three-state machine: Connected → Disconnected (GATT drop) → Gone (sweep eviction). |

### 2.11 Buffering

| Term | Definition |
|------|-----------|
| **Buffer** | Memory region (default 1 MB) for store-and-forward of Routed Messages. |
| **Buffer TTL** | Per-peer independent countdown (default 15 min) after which a buffered message is evicted. |
| **Relay Cap** | Soft limit (75%) on relay traffic's share of the Buffer, reserving 25% for own outbound. |
| **Buffer Eviction** | 3-tier eviction: (1) no-route messages, (2) relay messages, (3) own outbound. Within each tier: priority ascending → TTL ascending → FIFO. |

### 2.12 Concurrency Model

| Term | Definition |
|------|-----------|
| **Engine** | Stateful facade consolidating a domain concern behind sealed result types (SecurityEngine, RoutingEngine, TransferEngine, DeliveryPipeline). |
| **Coordinator** | Stateful component orchestrating multi-step workflows (PowerManager, RouteCoordinator, PeerLifecycleManager). |
| **Policy Chain** | Pure pre-flight evaluator returning a sealed decision type (SendPolicyChain, BroadcastPolicyChain). |

---

## 3. Architecture & Cross-Platform Strategy

### 3.1 Why Kotlin Multiplatform (KMP)

The project uses Kotlin Multiplatform to maximize code sharing across all
target platforms. The core protocol logic — routing, encryption state
machines, wire format codecs, transfer management, power mode logic — lives
in shared Kotlin code (`commonMain`), comprising ~85% of the codebase. Only
BLE hardware interaction and platform secure storage (~15%) require
platform-specific implementations.

**Key benefits:**

- **Single protocol implementation** prevents drift between Android, iOS,
  macOS, Linux, and JVM builds. A bug fixed in shared code is fixed
  everywhere.
- **Platform layers are thin** — they post lightweight value-type events
  through the `BleTransport` interface (the only FFI surface). No
  cross-FFI exception propagation, no retain cycles, no lifecycle coupling.
- **Constructor injection** replaces DI frameworks. A single factory
  function (`createComponents()`) wires all modules explicitly. Production
  code passes real transports; tests pass `VirtualMeshTransport`.

### 3.2 Module Architecture

The shared codebase is organized into the following packages. Each package
owns a single domain concern.

```
commonMain/
├── config/        Configuration data class + builder + presets + validation
├── crypto/        Noise XX/K state machines, CryptoProvider interface,
│                  pure-Kotlin Ed25519/X25519/ChaCha20/SHA-256/HKDF fallbacks,
│                  TrustStore, ReplayGuard, SecurityEngine
├── delivery/      DeliveryPipeline — dedup, buffering, store-and-forward
├── diagnostics/   DiagnosticSink, MeshHealthSnapshot, MeshStateManager
├── dispatch/      InboundValidator (type dispatch + pre-handshake gate),
│                  OutboundTracker (delivery timeout tracking)
├── engine/        MeshEngine (message pipeline orchestrator),
│                  IdentityManager, TransportSender, MeshLinkComponents
├── model/         Public API types: Message, PeerEvent, SendResult,
│                  TransferProgress, TransferFailure, KeyChangeEvent, etc.
├── peer/          PeerLifecycleManager, PeerQueryService
├── power/         PowerManager, PowerModeEngine, PowerProfile,
│                  BatteryMonitor, ConnectionLimiter, GracefulDrainManager,
│                  TieredShedder
├── protocol/      ProtocolVersion
├── routing/       RoutingEngine, RoutingTable, RouteCoordinator,
│                  RouteCostCalculator, DedupSet, PresenceTracker
├── send/          SendPolicyChain, BroadcastPolicyChain
├── storage/       SecureStorage interface, InMemorySecureStorage
├── transfer/      TransferEngine, TransferSession, TransferScheduler,
│                  AimdController, ChunkSizePolicy, CutThroughBuffer,
│                  SackTracker, ResumeCalculator
├── transport/     BleTransport interface, L2capChannel interface,
│                  L2capManager, L2capFrameCodec, L2capBackpressureDetector,
│                  GattConstants, GattPeerIdFraming, BleAutoRecovery,
│                  ScanDutyCycleController, PermissionChecker
├── util/          AppIdFilter, BufferEvictionPolicy, CircuitBreaker,
│                  Compressor, RateLimiter, PauseManager, PayloadEnvelope,
│                  DrainController, Zeroize, HexUtil, ConstantTimeEquals, etc.
└── wire/          TlvCodec, WireConstants, WireHelpers,
                   MessagingCodec, RoutingCodec, ChunkCodec,
                   ControlCodec, AdvertisementCodec, RotationAnnouncement
```

Platform-specific source sets:

```
androidMain/       AndroidBleTransport, AndroidL2capChannel,
                   AndroidSecureStorage, platform CryptoProvider,
                   MeshLinkService (foreground service base class),
                   BatteryMonitor, Compressor (java.util.zip)
appleMain/         AppleBleTransport, AppleL2capChannel,
                   AppleSecureStorage (Keychain), AppleCryptoKitProvider,
                   MeshLinkFactory, StatePreservation
iosMain/           iOS-specific BatteryMonitor (UIDevice)
macosMain/         macOS-specific BatteryMonitor (stub)
linuxMain/         LinuxBleTransport (BlueZ D-Bus + raw HCI/L2CAP sockets),
                   LinuxL2capChannel, LinuxFileSecureStorage,
                   LinuxOpenSslCryptoProvider, BluezAdvertiser,
                   BluezGattServer, BluezDBus
jvmMain/           JvmCryptoProvider (Java 21 JCA),
                   JvmFileSecureStorage, platform utils
```

### 3.3 Module Interaction Model

The system uses a strict **engine/coordinator** pattern with unidirectional
data flow:

| Category | Modules | Responsibility |
|----------|---------|----------------|
| **Engines** | SecurityEngine, RoutingEngine, TransferEngine, DeliveryPipeline | Own domain state. Methods return **sealed result types** forcing callers to exhaustively handle all outcomes. |
| **Coordinators** | PowerManager, RouteCoordinator, PeerLifecycleManager | Orchestrate multi-step workflows across engines. |
| **Message Pipeline** | MeshEngine (with SendPolicyChain, BroadcastPolicyChain, InboundValidator) | Apply pre-flight rules, dispatch inbound frames to engines, produce outbound decisions. |
| **Lifecycle Shell** | MeshLink | Thin wiring layer (~420 lines). Connects engines, coordinators, transport. No business logic. |

**Rules:**

- No module sends messages directly to another — MeshLink is the sole
  wiring layer.
- All mutable state is confined to a single coroutine scope per engine —
  no locks, no shared mutable state between modules.
- CPU-intensive crypto operations can be offloaded to a dedicated
  `cryptoDispatcher`.

### 3.4 Extension Points

Three interfaces serve as platform abstraction boundaries:

1. **`BleTransport`** — BLE hardware abstraction. Platform implementations
   handle advertising, scanning, GATT server/client, and raw byte I/O.
   Tests use `VirtualMeshTransport` (in-memory simulation). See §4.1.

2. **`CryptoProvider`** — Cross-platform cryptography. Provides Ed25519
   signing/verification, X25519 key agreement, ChaCha20-Poly1305 AEAD,
   SHA-256, and HKDF-SHA256. A platform-specific factory returns the
   optimal implementation. See §6.1.

3. **`SecureStorage`** — Platform key-value storage for persisting identity
   keys, trust pins, and replay counters. Implementations use Android
   Keystore, iOS Keychain, or file-based encrypted storage. See §6.5.

### 3.5 Crypto Library Strategy

Crypto primitives use **platform-native acceleration where available** with
a **pure-Kotlin fallback**:

| Platform | Provider | Acceleration |
|----------|----------|-------------|
| JVM / Desktop | JCA (Java 21 built-in) | Hardware-accelerated via JVM |
| Android API 33+ | JCA native | Hardware-accelerated; falls back to pure-Kotlin if JCA init fails |
| Android API 26–32 | Pure-Kotlin | No native Ed25519/X25519 before API 33 |
| Apple (iOS/macOS) | CryptoKit via Swift static library bridge | Hardware-accelerated ARM Crypto Extensions |
| Linux | OpenSSL libcrypto | Hardware-accelerated Ed25519, X25519, ChaCha20, SHA-256 |

The Noise Protocol state machines (XX + K patterns) are implemented in shared
Kotlin code on top of these primitives.

The pure-Kotlin fallback implements:
- **Ed25519** — signing and verification per [RFC 8032]
- **X25519** — Diffie-Hellman key agreement per [RFC 7748]
- **ChaCha20-Poly1305** — AEAD encryption per [RFC 8439] (also [RFC 7539])
- **SHA-256** — hashing per [RFC 6234]
- **HMAC-SHA-256** — message authentication per [RFC 2104]
- **HKDF-SHA-256** — key derivation per [RFC 5869]

All pure-Kotlin implementations must use **constant-time field arithmetic**
to mitigate timing side-channel attacks.


---

## 4. Transport Layer — BLE GATT + L2CAP

### 4.1 BLE Transport Interface

Every platform implements the `BleTransport` interface — the sole boundary
between shared mesh logic and platform BLE hardware.

**Core contract:**

| Member | Description |
|--------|-------------|
| `localPeerId: ByteArray` | 8-byte Key Hash identifying this device. |
| `advertisementServiceData: ByteArray` | 16-byte payload set before `startAdvertisingAndScanning()`. |
| `startAdvertisingAndScanning()` | Begin BLE advertising and scanning. |
| `stopAll()` | Stop all BLE activity and release resources. |
| `advertisementEvents: Flow<AdvertisementEvent>` | Discovered peer advertisements. |
| `peerLostEvents: Flow<PeerLostEvent>` | Peer disconnection/timeout events. |
| `sendToPeer(peerId, data)` | Send raw bytes to a connected peer. |
| `requestConnectionPriority(peerId, highPriority)` | Request BLE connection parameter adjustment. |
| `incomingData: Flow<IncomingData>` | Raw bytes received from peers. |

Platform implementations post lightweight value-type events through these
flows. No cross-FFI exception propagation occurs.

### 4.2 Dual-Role BLE

Every MeshLink device simultaneously operates as both **BLE Peripheral**
(advertising, GATT server) and **BLE Central** (scanning, GATT client).
Connection slot budgets (§10.3) cover both roles in a single shared pool.

### 4.3 GATT Service Design

Each MeshLink device exposes a single GATT service with **two characteristic
pairs** (write + notify):

| Characteristic | Direction | Traffic |
|----------------|-----------|---------|
| **Control Write / Notify** | Bidirectional | Noise XX handshake, routing control (Hello/Update), keepalive |
| **Data Write / Notify** | Bidirectional | Data chunks, chunk ACKs, delivery ACKs |

**GATT UUIDs** share the `4d455348` prefix (`"MESH"` in ASCII hex):

| Resource | UUID |
|----------|------|
| Advertisement | `4d455348-0000-1000-8000-00805f9b34fb` (32-bit Bluetooth Base UUID) |
| Service | `4d455348-0001-1000-8000-000000000000` |
| Control Write | `4d455348-0002-1000-8000-000000000000` |
| Control Notify | `4d455348-0003-1000-8000-000000000000` |
| Data Write | `4d455348-0004-1000-8000-000000000000` |
| Data Notify | `4d455348-0005-1000-8000-000000000000` |

The advertisement UUID uses the Bluetooth Base UUID suffix so BLE stacks
recognize it as a 32-bit UUID (6 bytes in ads vs 18 for 128-bit).

**Write type:** All GATT writes use **write-without-response** (ATT Write
Command, opcode `0x52`). MeshLink's protocol layer provides its own
reliability via SACK-based retransmission and delivery ACKs. This avoids
ATT Write Response timing issues observed in cross-platform scenarios
(notably Android ↔ Linux/BlueZ).

**MTU minimum:** Connections with effective payload < 100 bytes are rejected.
Effective payload = `negotiated_MTU − 4` (3B ATT header + 1B type prefix).

**GATT write errors:** Retried with exponential backoff (3 attempts at 100ms,
200ms, 400ms). All retries exhausted → connection torn down + `SEND_FAILED`
diagnostic.

### 4.4 Connection Strategy

Connections use a **hybrid persistent + on-demand** approach:

- **Persistent connections** fill all available slots with top-N neighbors
  ranked by connection priority score.
- **On-demand connections** are initiated when a message needs to reach a
  non-connected neighbor. If no slot is free, the lowest-priority persistent
  connection is evicted immediately.

**Connection eviction priority** (highest = kept longest):

1. **Active transfer** — NEVER evict during in-flight transfer
2. **Recent activity** — keep the most recently used (LRU)
3. **Route cost tiebreak** — lower route cost wins among ties

**Tie-Breaking Rule** for connection role assignment prevents duplicate
connections when two devices discover each other simultaneously:

| Condition | Central (initiator) | Peripheral (waits) |
|-----------|---------------------|-------------------|
| Peer in lower Power Mode | Us | Peer |
| Peer in higher Power Mode | Peer | Us |
| Same Power Mode | Higher Key Hash (lexicographic) | Lower Key Hash |

Both sides compute the same result from advertisement data — no coordination
needed.

**Simultaneous handshake race:** If both peers initiate Noise XX
simultaneously, the peer with the higher ephemeral public key stays as
initiator. The losing peer drops its initiator state and creates a fresh
responder handshake.

### 4.5 GATT Peer Identity Resolution

Android and iOS rotate their Resolvable Private Addresses (RPAs)
independently for advertising vs. GATT connections, so the BLE address seen
by the scanner differs from the address in the GATT server callback.

Peer identity is resolved **once per GATT connection** during the initial
handshake exchange, then cached as a
`(connection handle / peripheral reference) → peer ID` mapping:

- **Android:** `BluetoothGattServerCallback.onCharacteristicWriteRequest`
  provides a stable `BluetoothDevice` per connection. Map
  `BluetoothDevice → peerId` during handshake.
- **iOS:** `CBATTRequest.central` provides a stable `CBCentral` identifier
  per connection. Map `CBCentral → peerId` during handshake.
- **Linux:** L2CAP socket address is stable per connection.

Subsequent GATT writes carry **only the type byte + payload** — no per-write
peer ID prefix. This recovers ~5% of payload capacity per GATT write
(12 bytes saved at a 244-byte MTU) and eliminates ~5KB of overhead per
100KB transfer.

> **Design note:** An earlier design prepended a 12-byte Key Hash to every
> GATT write for sender identification. This was wasteful because the
> `BluetoothDevice` / `CBCentral` identity is stable within a single GATT
> connection. The per-write prefix is unnecessary once the mapping is
> established during the handshake.

L2CAP channels also do **not** use per-write framing — the peer identity is
already known from the Noise XX handshake that preceded L2CAP establishment.

### 4.6 L2CAP CoC — Preferred Data Plane

When both peers support it, the data plane upgrades to **L2CAP
Connection-Oriented Channels** for 3–10× throughput over GATT.

**Platform support:**

| Platform | API | Minimum Version |
|----------|-----|-----------------|
| iOS | `CBL2CAPChannel` | iOS 11 (2017) |
| Android | `createInsecureL2capChannel(psm)` | API 29 / Android 10 (2019) |
| Linux | `BTPROTO_L2CAP` kernel socket | BlueZ 5.x |
| JVM | Panama FFI to `BTPROTO_L2CAP` | Java 21, Linux only |

**Capability negotiation:** During Noise XX handshake (§6.3), peers exchange
a **capability byte** (bit 0 = L2CAP supported). If both advertise support:

1. Peripheral publishes an insecure L2CAP channel (no BLE-level encryption —
   MeshLink encrypts at the app layer)
2. Peripheral sends the assigned PSM inside the handshake payload
3. Central opens an L2CAP channel to that PSM
4. Data plane upgraded — all chunk transfers use L2CAP

**L2CAP stream framing:** L2CAP is stream-oriented, so each message is
length-prefixed:

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 byte | Frame type: `0x00` DATA, `0x01` ACK, `0x02` CLOSE |
| 1 | 2 bytes | Payload length (little-endian, max 65,535 bytes) |
| 3 | N bytes | Payload (includes MeshLink type prefix byte) |

A 2-byte length field (max 65KB) is sufficient — the maximum chunk size is
8,192 bytes (Performance mode) and the maximum message size is 100KB with
chunking. Total header: 3 bytes per frame.

**L2CAP chunk sizing** (negotiated per connection, determined by lower Power
Mode of the pair):

| Lower Power Mode | L2CAP Chunk Size |
|------------------|-----------------|
| Performance | 8192 bytes |
| Balanced | 4096 bytes |
| Power Saver | 1024 bytes |

Set once at connection establishment. **Renegotiation:** When either peer's
power mode changes (detected via advertisement update), either side may
propose a new chunk size via a TLV extension on the next Keepalive message.
The new size takes effect on the next chunk boundary. This allows a pair
that upgrades from Balanced → Performance to double throughput (4096 → 8192)
without requiring a reconnection.

**SACK on L2CAP:** Not needed — L2CAP credit-based flow control provides
automatic backpressure. Chunk sequence numbers and message IDs are still
required for relay cut-through, resume-on-disconnect, and concurrent
transfer demuxing.

**Backpressure → GATT fallback:** 3 L2CAP writes each exceeding 100ms
within a configurable sliding window (default 7s, range 3–15s) triggers
L2CAP teardown and GATT fallback. A `resume_request` is sent for in-flight
transfers. L2CAP is NOT retried until the next fresh connection.

**L2CAP retry policy:** Up to 4 total attempts (1 initial + 3 retries) with
exponential backoff (200ms → 400ms → 800ms). All attempts failed → peer
marked GATT-only for the session. GATT-only designation is permanent for
the current session.

**OEM capability probe:** On first connection to a new
`manufacturer|model|SDK_INT` combination, the library probes L2CAP.
Success → cached as "L2CAP-capable". Failure → cached as "GATT-only" with
a 30-day expiry.

**No pairing required:** Insecure L2CAP channels do not require BLE pairing.
Noise XX hop-by-hop encryption secures the channel at the application layer.

### 4.7 BLE Advertisement Layout

The 16-byte advertisement payload is carried as a second 128-bit service UUID
alongside the 32-bit advertisement UUID (`0x4d455348`). Both fit in a single
27-byte ad packet (flags 3B + 32-bit UUID 6B + 128-bit data UUID 18B = 27B).
No scan response is used.

| Offset | Size | Field | Description |
|--------|------|-------|-------------|
| 0 [7:4] | 4 bits | `versionMajor` | Protocol major version (0–15) |
| 0 [3:0] | 4 bits | `powerMode` | Power mode indicator |
| 1 | 1 byte | `versionMinor` | Protocol minor version (0–255) |
| 2 | 1 byte | `meshHash` | 8-bit FNV-1a of `appId` (XOR-folded from 32-bit). `0x00` = no filtering. |
| 3 | 1 byte | `l2capPsm` | L2CAP PSM (128–255). `0x00` = not supported. |
| 4–11 | 8 bytes | `keyHash` | First 8 bytes of SHA-256(X25519 public key) |
| 12–15 | 4 bytes | `reserved` | Reserved for future use (zero-filled). |

**Mesh network isolation:** Scanning peers skip connections to devices with
non-matching `meshHash`, isolating apps at the BLE scan level. As a second
layer, inbound messages with non-matching `appId` hash (8-byte truncated
SHA-256) are silently dropped.

**Scan filter strategy (Android):** Start with hardware UUID filters
(offloaded to BLE chip). If hardware filters fail to produce results while
inbound GATT connections arrive from peers (evidence of broken firmware UUID
matching on some devices), restart with empty filter list and apply software
UUID filtering in the scan callback.

### 4.8 Connection Establishment Sequence

Each BLE connection follows a strict sequence before the link is usable:

1. **BLE connect** — OS-level GATT connection (default 10s timeout)
2. **MTU negotiation** — request maximum MTU; reject if effective < 100 bytes
3. **GATT service discovery** — discover services + characteristics (10s
   timeout). MeshLink service UUID must be found.
4. **Noise XX handshake** — mutual authentication + key exchange (default 8s
   timeout)

Total budget: 28 seconds maximum. Each step must complete before the next.
Failure at any step → disconnect + diagnostic event. No partial-step retry.

### 4.9 BLE Error Mapping

Platform-specific BLE errors are mapped to 6 abstract categories:

| Category | Meaning |
|----------|---------|
| `CONNECTION_FAILED` | Could not establish GATT connection |
| `HANDSHAKE_FAILED` | Noise XX handshake did not complete |
| `WRITE_FAILED` | GATT/L2CAP write operation failed |
| `MTU_TOO_SMALL` | Negotiated MTU below 100-byte minimum |
| `DISCOVERY_TIMEOUT` | Service/characteristic discovery timed out |
| `SERVICE_NOT_FOUND` | MeshLink GATT service UUID not present |

Platform error codes are preserved in diagnostic event payloads for debugging.

### 4.10 BLE Auto-Recovery

The transport layer implements automatic recovery for common BLE stack
failures:

- **GATT connection drops** — trigger peer lifecycle transition to
  Disconnected; reconnection occurs via normal BLE discovery
- **BLE stack unresponsiveness** — detected when `stopAll()` exceeds a
  timeout; emits `BLE_STACK_UNRESPONSIVE` diagnostic
- **Scan filter failures** — automatic fallback from hardware to software
  filtering (see §4.7)

---

## 5. Wire Format & Binary Protocol

### 5.1 Design Philosophy

All message types use a **hand-specified binary format** — no protobuf, no
schema language. This maximizes payload efficiency on bandwidth-constrained
BLE links.

**Conventions:**
- **Uniform little-endian:** All multi-byte integer fields are unsigned
  little-endian (matching ARM-native byte order). No exceptions — this
  eliminates the per-field endianness lookup table that mixed-endian
  protocols require and removes an entire category of encoding bugs.
- **1-byte type discriminator** at offset 0 of every framed message.
- **8-byte peer IDs** — truncated SHA-256 of the X25519 public key, 64-bit
  collision resistance. At 10,000 peers the birthday-bound collision
  probability is ~5.4×10⁻¹² — negligible. The hop counter + dedup set
  provide additional safety. Compared to 12-byte IDs, this saves 4 bytes
  everywhere peer IDs appear (origin, destination, visited list entries,
  Hellos, Updates) — one of the most frequent fields in the protocol.
- **16-byte message IDs** — 128-bit CSPRNG random.
- **64-byte Ed25519 signatures**, **32-byte Ed25519/X25519 public keys**.

**Safe parsing:** All variable-length fields must be validated before reading.
Validation failure → drop message + emit `MALFORMED_DATA` diagnostic.

### 5.2 Message Type Table

| Code | Name | Fixed Size | Description |
|------|------|-----------|-------------|
| `0x00` | Handshake | Variable (min 2) | Noise XX handshake step |
| `0x01` | Keepalive | 12+ | Link liveness probe. TLV extensions. |
| `0x02` | Rotation Announcement | 201 | Key rotation broadcast, signed by old key |
| `0x03` | Hello (Babel) | 15 | Periodic neighbor liveness with sender ID + sequence number |
| `0x04` | Update (Babel) | 49 | Route advertisement: destination, metric, seqNo, Ed25519 public key |
| `0x05` | Chunk | Variable (min 19) | Fragment of a chunked transfer |
| `0x06` | Chunk ACK (SACK) | 27+ | Selective acknowledgment with 64-bit bitmask. TLV extensions. |
| `0x07` | NACK | 20+ | Negative acknowledgment with reason code. TLV extensions. |
| `0x08` | Resume Request | 23+ | Resume interrupted transfer from byte offset. TLV extensions. |
| `0x09` | Broadcast | Variable (min 40) | Flood-fill broadcast, optionally Ed25519-signed |
| `0x0A` | Routed Message | Variable (min 52) | Unicast message forwarded along a route with visited list |
| `0x0B` | Delivery ACK | Variable (min 32) | End-to-end delivery confirmation, optionally signed. TLV extensions. |

Codes `0x0C`–`0xFF` are reserved for future use. Receiving a reserved code →
drop + `UNKNOWN_MESSAGE_TYPE` diagnostic.

### 5.3 TLV Extension Area

Five fixed-length message types (Keepalive, Chunk ACK, NACK, Resume Request,
Delivery ACK) include a trailing **TLV (Type-Length-Value) extension area**
for backward-compatible schema evolution.

**Wire layout** (appended after fixed message body):

| Field | Size | Endianness | Description |
|-------|------|------------|-------------|
| `extensionLength` | 2 bytes | LE | Total bytes of TLV entries. `0` = no extensions. |
| Per entry: `tag` | 1 byte | — | Extension tag identifier |
| Per entry: `length` | 2 bytes | LE | Byte length of `value` |
| Per entry: `value` | `length` bytes | — | Extension data |

**Tag ranges:** `0x00`–`0x7F` protocol-reserved; `0x80`–`0xFF` application use.

**Forward compatibility:** Unknown tags are preserved (not dropped) so that
relay nodes can forward extensions they don't understand. Encoders always
append the TLV area (minimum 2 bytes `0x00 0x00` when empty). Decoders
accept both legacy frames (exact fixed size, no TLV) and extended frames.

### 5.4 Key Message Formats

#### Handshake (0x00)

```
[0x00][step: 1B][noiseMessage: variable]
```
- `step`: 0, 1, or 2 (Noise XX 3-message flow)
- `noiseMessage`: opaque Noise protocol bytes containing the embedded
  Handshake Payload (§5.5)

#### Hello — Babel (0x03)

```
[0x03][sender: 8B][seqNo: 2B LE]
```
Fixed 11 bytes. Periodic neighbor liveness. When received from a new
neighbor, triggers a full routing table dump as Update messages.

#### Update — Babel (0x04)

```
[0x04][destination: 8B][metric: 2B LE][seqNo: 2B LE][publicKey: 32B]
```
Fixed 45 bytes. Route advertisement. `metric = 0xFFFF` is a **Route
Retraction** (unreachable). The 32-byte Ed25519 public key enables key
propagation through the mesh.

#### Chunk (0x05)

```
First chunk (seq=0):  [0x05][messageId: 16B][seqNum: 2B LE][totalChunks: 2B LE][payload...]
Subsequent (seq>0):   [0x05][messageId: 16B][seqNum: 2B LE][payload...]
```
The first chunk carries `totalChunks`; subsequent chunks omit it (saving
2 bytes per chunk). Protocol cap: uint16 sequence numbers support up to
~16MB per transfer.

#### Chunk ACK / SACK (0x06)

```
[0x06][messageId: 16B][ackSeq: 2B LE][sackBitmask: 8B LE][TLV extensions...]
```
64-bit SACK bitmask covers chunks at offsets 0–63 beyond `ackSequence`.
Sender retransmits only missing chunks.

#### NACK (0x07)

```
[0x07][messageId: 16B][reason: 1B][TLV extensions...]
```
Reason codes: `0` unknown, `1` buffer full, `2` unknown destination,
`3` decryption failed, `4` rate limited.

#### Broadcast (0x09)

```
[0x09][messageId: 16B][origin: 8B][remainingHops: 1B][appIdHash: 2B]
[flags: 1B][priority: 1B][signature: 64B if signed][signerKey: 32B if signed]
[payload...]
```
`flags` bit 0 = `HAS_SIGNATURE`. The remaining hop count is **not** signed
(mutable for relay decrement). Priority: `-1` low, `0` normal, `1` high.
The `appIdHash` is a 2-byte truncated SHA-256 of the `appId` (~1/65K false
positive rate) — reduced from 8 bytes because the 1-byte advertisement
mesh hash already provides pre-connection filtering and the hash is a
filter, not an authentication mechanism.

#### Routed Message (0x0A)

```
[0x0A][messageId: 16B][origin: 8B][destination: 8B][hopLimit: 1B]
[visitedFilter: 16B (Bloom)][priority: 1B][payload...]
```
The **Visited Filter** is a fixed 16-byte (128-bit) Bloom filter with 3
hash functions replacing the variable-length Visited List. Each relay sets
its bits instead of appending its peer ID. At 10 hops, this saves 64 bytes
compared to a 10×8-byte ID list, and the saving grows with hop count.
False-positive rate is ~3% at 10 entries — acceptable because the dedup
set + hop counter provide backup loop prevention. The `hopLimit` is
decremented by each relay. Priority: `-1` low, `0` normal, `1` high.

> **Design note:** The replay counter has been moved **inside** the E2E
> encrypted payload (see §6.8), removing 8 bytes from the cleartext
> envelope and eliminating the relay replay-counter manipulation attack.
> The `messageId` (already present) provides relay-level dedup.

#### Delivery ACK (0x0B)

```
[0x0B][messageId: 16B][recipientId: 8B][flags: 1B]
[signature: 64B if signed][TLV extensions...]
```
Optionally signed for non-repudiation. The `signerPublicKey` is **not**
included in the wire format — the sender verifies the signature against the
recipient's Ed25519 public key already pinned in the local peer table via
Noise XX handshake. This saves 32 bytes per signed Delivery ACK.

#### Rotation Announcement (0x02)

```
[0x02][oldX25519Key: 32B][newX25519Key: 32B][oldEd25519Key: 32B]
[newEd25519Key: 32B][timestampMillis: 8B LE][signature: 64B]
```
Fixed 201 bytes. The signable payload is bytes 1–136 (4 keys + timestamp),
signed with the **old** Ed25519 key. Note: `timestampMillis` is LE
(consistent with all other fields in the protocol).

#### Keepalive (0x01)

```
[0x01][flags: 1B][timestampMillis: 8B LE][TLV extensions...]
```

#### Resume Request (0x08)

```
[0x08][messageId: 16B][bytesReceived: 4B LE][TLV extensions...]
```

### 5.5 Noise XX Handshake Payload

Embedded inside Noise XX handshake messages (not a standalone wire type).
Two formats for backward compatibility:

**Legacy (5 bytes):**

| Offset | Size | Field | Endianness |
|--------|------|-------|------------|
| 0–1 | 2 | `protocolVersion` | LE |
| 2 | 1 | `capabilityFlags` | — |
| 3–4 | 2 | `l2capPsm` | LE |

**Extended (37 bytes):**

| Offset | Size | Field | Endianness |
|--------|------|-------|------------|
| 0–1 | 2 | `protocolVersion` | LE |
| 2 | 1 | `capabilityFlags` | — |
| 3–4 | 2 | `l2capPsm` | LE |
| 5–36 | 32 | `ed25519PublicKey` | — |

`capabilityFlags` bit 0 = L2CAP supported. Bits 1–7 reserved.

Receivers MUST accept payloads ≥ 5 bytes and silently ignore trailing bytes
(forward-compatible extension). Legacy 5-byte peers are treated as lacking
broadcast-key trust.

### 5.6 Compression Envelope

Compression sits **inside** the encrypted payload — applied before encryption,
transparent to relays. Uses raw DEFLATE per [RFC 1951].

| Envelope Type | Byte | Description |
|---------------|------|-------------|
| Uncompressed | `0x00` | Payload below `compressionMinBytes` or compression didn't reduce size |
| Compressed | `0x01` | `[0x01][originalSize: 4B LE][DEFLATE data...]` |
| Padded | `0x02` | `[0x02][innerSize: 2B LE][inner envelope][zero padding...]` — for traffic analysis resistance |

When `compressionEnabled = false`, no envelope is added (backward compatible).
See §15 for the compression algorithm analysis referencing [RFC 1950],
[RFC 1951], [RFC 1952], [RFC 7932], and [RFC 8878].

### 5.7 Endianness Summary

**All multi-byte integer fields use little-endian (LE) encoding.** There are
no big-endian exceptions. This matches ARM-native byte order, GATT
conventions, and eliminates the per-field endianness lookup table that
mixed-endian protocols require.

| Message | Field | Width | Endianness |
|---------|-------|-------|------------|
| Advertisement | `versionMajor` / `powerMode` | 4+4 bits | N/A (bit fields) |
| Handshake Payload | `protocolVersion`, `l2capPsm` | 2 each | **LE** |
| Chunk | `sequenceNumber`, `totalChunks` | 2 each | **LE** |
| Chunk ACK | `ackSequence` | 2 | **LE** |
| Chunk ACK | `sackBitmask` | 8 | **LE** |
| Hello / Update | `seqNo`, `metric` | 2 each | **LE** |
| Resume Request | `bytesReceived` | 4 | **LE** |
| Keepalive | `timestampMillis` | 8 | **LE** |
| Rotation Announcement | `timestampMillis` | 8 | **LE** |
| TLV Extension Area | `extensionLength`, entry `length` | 2 each | **LE** |

### 5.8 Relay Forward Compatibility

Relays never inspect the inner message type of routed messages — they forward
opaquely based on routing headers. Unknown type inspection/drop happens only
at the final destination. This enables incremental mesh upgrades: v2 nodes
can introduce new message types through v1 relays.

For non-relayed hop-by-hop types (handshake, chunk_ack), unknown type codes
are dropped + `UNKNOWN_MESSAGE_TYPE` diagnostic. V2 senders should gate new
hop-by-hop features behind the capability byte.

### 5.9 Protocol Versioning

- **Protocol version:** Integer major.minor, exchanged during Noise XX
  handshake.
- **Major** = breaking wire format change.
- **Minor** = backward-compatible feature addition.
- **Negotiation:** Both peers compute `min(local, remote)`. Gap > 1 major
  version → disconnect.
- **N-1 backward compatibility:** Each major version MUST accept connections
  from the previous major.
- **Library version** is decoupled from protocol version (semver
  MAJOR.MINOR.PATCH).
- **Change proposals:** Wire format changes require RFC-style review +
  mandatory migration guide.

---

## 6. Security — Encryption, Identity, Trust

### 6.1 CryptoProvider Interface

All cryptographic operations go through a platform-agnostic interface:

| Operation | Algorithm | RFC |
|-----------|-----------|-----|
| `generateEd25519KeyPair()` / `sign()` / `verify()` | Ed25519 | [RFC 8032] |
| `ed25519ToCurve25519(key)` | Birational map (Ed25519 → X25519) | [RFC 8032 §5.1.5], [RFC 7748] |
| `x25519SharedSecret()` | X25519 Diffie-Hellman | [RFC 7748] |
| `aeadEncrypt()` / `aeadDecrypt()` | ChaCha20-Poly1305 | [RFC 8439], [RFC 7539] |
| `sha256()` | SHA-256 | [RFC 6234] |
| `hkdfSha256()` | HKDF-SHA-256 | [RFC 5869] |

A platform `expect/actual` factory returns the optimal provider per platform
(see §3.5). Internal to the pure-Kotlin fallback, HMAC-SHA-256 per [RFC 2104]
is used as a building block for HKDF.

### 6.2 Two-Layer Encryption Architecture

MeshLink uses two distinct encryption layers:

| Layer | Scheme | Scope | Purpose |
|-------|--------|-------|---------|
| **End-to-End (E2E)** | Noise K (`Noise_K_25519_ChaChaPoly_SHA256`) | Sender → Final Recipient | Only the recipient can read the payload; sender authenticated via `DH(s,rs)` + optional session secret |
| **Hop-by-Hop** | Noise XX | Peer → Adjacent Peer | Transport encryption between neighbors |

The encryption pipeline order is:

```
compress → E2E encrypt (Noise K) → chunk → hop-by-hop encrypt (Noise XX) → BLE transmit
```

Relays decrypt/re-encrypt the hop-by-hop layer only. The E2E ciphertext is
opaque to relays — they never see plaintext.

### 6.3 Hop-by-Hop: Noise XX

Uses `Noise_XX_25519_ChaChaPoly_SHA256` for mutual authentication with
session-level forward secrecy between adjacent Peers.

**3-message handshake:**

| Message | Direction | Encrypted? | Contains |
|---------|-----------|------------|----------|
| Msg 1 (`→ e`) | Initiator → Responder | No | Ephemeral key only |
| Msg 2 (`← e, ee, s, es`) | Responder → Initiator | Yes | Handshake Payload (version, capability, PSM, optional Ed25519 key) |
| Msg 3 (`→ s, se`) | Initiator → Responder | Yes | Handshake Payload |

After Message 3, both peers have mutually authenticated and share session
transport keys. All subsequent data is encrypted with ChaCha20-Poly1305.

**Failure recovery:** Handshake failure (partial bytes, invalid message, or
8s timeout) → discard all Noise state, disconnect GATT, let BLE discovery
re-establish. No immediate retry; no blocklisting.

**Why Noise XX:** No server required, forward secrecy, simple spec,
battle-tested (WireGuard, Lightning Network). SHA-256 is chosen as the hash
function because it is hardware-accelerated on all modern ARM64 devices via
ARM Crypto Extensions and natively available on all target platforms.

### 6.4 End-to-End: Noise K with Session Ratchet (One-Shot + Fast Path)

The sender knows the recipient's static X25519 public key (exchanged during
Noise XX handshake). Using the standard Noise K one-pass pattern:

1. Generate an ephemeral X25519 keypair (`e`)
2. Compute `DH(e, rs)` — ephemeral sender × static recipient (forward secrecy)
3. Compute `DH(s, rs)` — static sender × static recipient (sender authentication)
4. Concatenate both shared secrets + optional **session secret** (from
   Noise XX handshake, for additional forward secrecy)
5. Derive symmetric key + nonce (44 bytes) via HKDF-SHA-256 [RFC 5869]
   with info string `"NoiseK-seal"`
6. Encrypt with ChaCha20-Poly1305 [RFC 8439] (AAD = ephemeral public key)
7. Output: `ephemeral_pubkey(32B) + ciphertext(N + 16B AEAD tag)`

The recipient decrypts by: computing `DH(recipientPriv, ephemeralPub)` and
`DH(recipientPriv, senderStaticPub)`, concatenating the session secret (if
available), deriving the same key, and decrypting.

**Session Ratchet (fast path for repeated sends to the same recipient):**

The full Noise K seal (ephemeral keygen + 2× `scalarMult`) costs 4–10ms on
the pure-Kotlin fallback. For high-throughput scenarios (IoT telemetry,
rapid chat), a **session ratchet** avoids repeated DH operations:

1. **First message** to a recipient: full Noise K seal (steps 1–7 above).
   Store the derived key as `ratchet_key_0`.
2. **Subsequent messages** to the same recipient within a session: derive
   the next key via HKDF: `ratchet_key_N = HKDF(ratchet_key_{N-1}, "", "NoiseK-ratchet", 44)`.
   One HKDF call (~µs) replaces two `scalarMult` calls (~ms).
3. **Periodic re-key** (every N messages or T seconds, configurable) with a
   fresh ephemeral to maintain forward secrecy. The re-key message uses the
   full Noise K seal; subsequent messages resume ratcheting.
4. **Session break** (reconnect, key rotation) requires a full Noise K seal.

**Wire format:** Ratcheted messages use the same sealed layout but replace
the 32-byte ephemeral public key with a **1-byte ratchet index** (mod 256)
and a **1-bit flag** in the envelope indicating ratchet mode. The recipient
maintains a small window of derived keys for reorder tolerance.

**Properties:**
- **Confidentiality:** recipient-only decryption
- **Sender authentication:** built-in via `DH(s, rs)` — the recipient
  verifies the sender holds the expected static private key. The optional
  session secret provides an additional authentication layer binding to
  the Noise XX session.
- **Sender forward secrecy:** ephemeral key per re-key cycle (not per message
  in ratchet mode, but periodic re-key bounds the exposure window)
- **Recipient forward secrecy:** session-key mixing — session secrets are
  memory-only, deleted on restart
- **Performance:** 100–1000× faster per-message encryption in ratchet mode
- **No server/prekey distribution needed**

**Broadcasts do NOT use Noise K** — they are Ed25519-signed but unencrypted
(see §9.2).

### 6.5 Identity Management

**Single Ed25519 static keypair** generated on first launch. The X25519 key
for Noise protocol encryption is **derived** from the Ed25519 key using the
standard birational map ([RFC 8032] §5.1.5 → [RFC 7748]):

- Ed25519 keypair → broadcast signing, delivery ACK authentication
- Derived X25519 keypair → Noise XX key agreement, Noise K E2E encryption

This approach (used by libsodium's `crypto_sign_ed25519_pk_to_curve25519`)
cryptographically binds signing and encryption identity, halves key storage,
and simplifies key rotation (one keygen, not two). The `CryptoProvider`
interface includes an `ed25519ToCurve25519(key)` method for the conversion.

The **peer ID** (Key Hash) is the first 8 bytes of SHA-256 of the derived
X25519 public key.

**Storage:** Both private keys MUST be stored in platform secure storage:
- Android: `EncryptedSharedPreferences` (backed by Android Keystore)
- iOS/macOS: Keychain Services
- JVM/Linux: File-based encrypted storage (AES-256-GCM or ChaCha20-Poly1305)

**Key storage failure recovery:**
1. Retry 3 times with exponential backoff (100ms, 500ms, 2s)
2. `IOException` → retry; `SecurityException` → immediate failure
3. All retries exhausted → `Result.failure(IllegalStateException)`
4. **Never silently regenerate identity** — identity loss must be explicit

**Crypto initialization:** `start()` validates a `CryptoProvider` is available
when `requireEncryption = true` (the default). Missing provider → `start()`
returns failure, state transitions to `TERMINAL`.

### 6.6 Key Rotation

```
rotateIdentity(): Result<Unit>
```

Rotation sequence:
1. Generate new X25519 + Ed25519 keypairs
2. Sign a **Rotation Announcement** (§5.4) with the OLD Ed25519 key
3. Broadcast the announcement to all connected neighbors
4. Accept messages encrypted with old key until old-key sessions are torn
   down
5. Tear down old-key Noise XX sessions (hard timeout: 75 seconds)
6. Securely erase old private key from memory
7. Re-establish sessions with new key

Peers in `SOFT_REPIN` mode auto-accept. Peers in `STRICT` mode must call
`repinKey(peerIdHex)`. Both modes emit `KeyChangeEvent`.

**Grace period interaction:** If a power mode downgrade occurs during
rotation, connections with old-key sessions receive the **longer** of
eviction grace and remaining rotation grace.

### 6.7 Trust Model: TOFU

Key pinning occurs **only after a successful Noise XX handshake** — NOT on
route discovery. Keys learned via Babel Updates are routing candidates only,
not trusted for TOFU, preventing a malicious relay from injecting forged
keys.

| Mode | Key Change Behavior |
|------|---------------------|
| `STRICT` (default) | Reject messages; emit `KeyChangeEvent`; app must call `repinKey()` |
| `SOFT_REPIN` | Accept new key silently; emit `KeyChangeEvent` for awareness |

**Safety number verification:** `peerFingerprint(peerIdHex)` returns a
12-digit symmetric safety number derived from
`SHA-256(sorted(localKey, peerKey))`. Both sides compute the same value.
Consuming Apps SHOULD display this for out-of-band verification.

### 6.8 Replay Protection

The replay counter is placed **inside** the E2E-encrypted payload (Noise K
sealed), not in the cleartext `routed_message` envelope. This eliminates the
relay replay-counter manipulation attack where a relay could artificially
advance the recipient's sliding window by modifying a cleartext counter field.

**E2E payload layout:**
```
[replayCounter: 8B LE][application payload...]
```

The counter is only visible after decryption at the final destination. The
cleartext `routed_message` envelope uses the `messageId` (already present)
for relay-level deduplication via the Dedup Set.

The recipient maintains a **64-counter sliding window** per sender
(DTLS-style, per [RFC 6347 §4.1.2.6]):

- Track highest-seen counter N and a 64-bit bitmap for [N-63, N]
- Counter > N → accept, advance window
- Counter in [N-63, N] with unset bit → accept, set bit
- Counter in [N-63, N] with set bit → reject (replay)
- Counter < N-63 → reject (too old)

**Persistence:**
- **Outbound counter:** Pre-increment persist — written to secure storage
  before the message is sent. Crash-safe.
- **Inbound per-sender highest-seen:** Persisted immediately on
  high-water-mark advance. After restart, bitmask set to all-ones
  (conservative).

Counter store: 1,000 entries (LRU) with 30-day inactivity threshold.

### 6.9 Cryptographic Implementation Requirements

| ID | Requirement | Rationale |
|----|-------------|-----------|
| R1 | Validate X25519 shared secrets — reject all-zero output after `scalarMult` using constant-time check | Prevents low-order public key attack [RFC 7748 §6.1] |
| R2 | Constant-time comparison for all security-sensitive bytes | Prevents timing side-channel leakage |
| R3 | Zeroize key material after use (`zeroize()`) | Reduces cold-boot / core-dump exposure |
| R4 | Reject replay counter zero when encryption is active | Prevents trivial replay by zeroing counter field |
| R5 | Emit `DECRYPTION_FAILED` diagnostic on all failure paths | Silent passthrough masks injection attacks |
| R6 | HMAC-protect persisted trust store index | Detects tampering of storage |
| R7 | Redact peer IDs in diagnostics when configured | Prevents traffic analysis from log output |
| R8 | Guard transport cipher nonce overflow (`< ULong.MAX_VALUE`) | Nonce reuse breaks ChaCha20-Poly1305 |

### 6.10 Pre-Handshake Message Gate

Messages from peers that have not completed Noise XX are restricted:

| Allowed pre-handshake | Blocked pre-handshake |
|-----------------------|----------------------|
| Handshake (0x00), Keepalive (0x01), Rotation (0x02), Broadcast (0x09), Routed Message (0x0A) | Hello (0x03), Update (0x04), Chunk (0x05), Chunk ACK (0x06), NACK (0x07), Resume (0x08), Delivery ACK (0x0B) |

This prevents unauthenticated route injection and pre-auth resource
exhaustion.

### 6.11 Metadata Protection

**Implemented:**
- Configurable `paddingBlockSize` pads envelopes to fixed block boundaries
  before encryption (defeats size-based traffic analysis)
- `peerFingerprint()` for out-of-band identity verification

**Accepted v1 exposures:**
- Sender/recipient public keys visible to relays
- Communication frequency and timing patterns observable
- BLE advertisement key hash linkable to Noise XX identity

**Post-v1 candidates:** Rotating pseudonyms, onion-style routing.

---

## 7. Routing — Babel Adaptation for BLE

### 7.1 Why Babel (RFC 8966)

Seven routing RFCs were evaluated (see §15.2 and `docs/routing-protocol-analysis.md`):

| RFC | Protocol | Verdict |
|-----|----------|---------|
| [RFC 1058] | RIP v1 | ❌ Count-to-infinity, no feasibility condition, hop-count only |
| [RFC 1075] | DVMRP | ❌ Multicast-specific; MeshLink's flood-and-dedup is simpler |
| [RFC 2328] | OSPF v2 | ❌ Link-state DB floods saturate BLE; Dijkstra too expensive on mobile |
| [RFC 2453] | RIP v2 | ❌ Same count-to-infinity problems as RIP v1 |
| [RFC 3561] | AODV | ❌ No loop-free guarantee during convergence; RREQ flooding expensive |
| [RFC 4271] | BGP-4 | ❌ Inter-AS design; requires TCP, explicit peering, AS_PATH |
| **[RFC 8966]** | **Babel** | **✅ Loop-free at all times; native composite metrics; heterogeneous timers** |

**Key Babel advantages over the runner-up (AODV):**
- Loop-free at all times via feasibility condition (not just during steady state)
- Native composite metrics (vs. hop-count-only in AODV)
- Heterogeneous timer support maps directly to MeshLink's Power Modes
- Key propagation natural in Update messages
- Fast failure detection (1.5–3.5× Hello interval vs AODV's 30s timeout)
- Route retraction (explicit infinity-metric Updates) replaces missing RERR

### 7.2 Route Propagation Protocol

Routes propagate via two wire message types:

**Hello (0x03):** Periodic neighbor liveness. When received from a **new**
neighbor, triggers a full routing table dump as Update messages. Hellos from
known neighbors are treated as keepalives only.

**Update (0x04):** Route advertisement carrying destination, metric, sequence
number, and the destination's 32-byte Ed25519 public key. An Update with
`metric = 0xFFFF` is a **Route Retraction**.

**Periodic full Update:** Every **10× Hello interval** (not 4×), the peer
bumps its local sequence number and sends a full routing table dump. This is
a rare safety net only. The primary mechanism is **differential
(incremental) Updates:**

- Track `lastSentSeqNo` per neighbor per destination.
- On the periodic timer, send only routes where `currentSeqNo > lastSentSeqNo`
  for that neighbor (changed since last dump to that neighbor).
- Full dumps are reserved for rare cases: new neighbor join, or the 10×
  timer as a safety net.

This reduces periodic routing traffic by 80–95% in stable meshes. In a
500-peer mesh where most routes don't change between intervals, the savings
are hundreds of KB/min of BLE airtime.

**On-demand fallback:** If no proactive route exists when `send()` is called,
a Hello is broadcast to all neighbors, triggering Update responses. The
message is queued until the route is installed.

### 7.3 Feasibility Condition (Loop Prevention)

Per [RFC 8966 §2.4], derived from EIGRP DUAL:

Each peer tracks a **feasibility distance** (FD) per destination — the
minimum metric it has ever advertised. An incoming Update is accepted only if:

- The Update's sequence number is **strictly newer**, OR
- Same sequence number AND `metric < FD`

This guarantees **loop-freedom at all times**.

### 7.4 Route Metric: Composite Link Quality

Pure hop count is insufficient for BLE. MeshLink uses a composite metric
inspired by BATMAN's Transmit Quality and Babel's ETX:

**Per-link cost formula:**

```
link_cost = RSSI_base_cost × loss_rate_multiplier × freshness_penalty + stability_penalty
```

**Components:**

1. **RSSI base cost** (linear):
   `base_cost = max(1, round((-RSSI - 50) / 5))`

   | RSSI | Cost | Quality |
   |------|------|---------|
   | -50 dBm | 1 | Excellent |
   | -70 dBm | 4 | Fair |
   | -90 dBm | 8 | Marginal |

2. **Loss rate multiplier** (from SACK retransmission ratio):
   `1 + (loss_rate × 10)` — 0% = ×1.0, 5% = ×1.5, 20% = ×3.0

3. **Freshness penalty** (continuous decay, not binary step):
   `freshness_penalty = 1.0 + 0.5 × min(1.0, age / (4 × keepaliveInterval))`
   Smoothly increases from 1.0 (fresh) to 1.5 (4× keepalive old).
   A continuous function avoids the route flapping that a binary
   1.0/1.5 step causes at the threshold boundary.
   Precedent: [RFC 8966 §3.5.2] decays idle links toward unknown quality.

4. **Stability penalty:** `max(0, 3 - consecutive_stable_intervals)` — new
   links start at +3, decays to 0 after 3 stable keepalive intervals.

**Cost range:** ~1 (excellent/reliable/stable) to ~30 (marginal+lossy+new).

**Route cost** = sum of per-link costs along the path. The route cache selects
the **lowest total cost** (not just lowest hop count).

**Fallback:** If link quality data is unavailable, cost defaults to 1.0 per
hop.

### 7.5 Multipath Routing (Backup Routes)

The Routing Table maintains **up to 2 routes** per destination:

| Route | Criteria |
|-------|---------|
| Primary | Lowest cost, highest sequence number |
| Backup | Second-lowest cost, via a **different** Next-Hop |

Failover: Primary fails → instantly promote Backup. Wait for next discovery
to find a new backup. No proactive backup probing.

### 7.6 Route Expiry & Failure Recovery

- Routes expire after `routeCacheTtlMillis` (default 300s). Lazily removed
  on lookup.
- Broken routes (delivery timeout, GATT disconnect) removed immediately.
- Route retractions (`metric = 0xFFFF`) propagate failure to neighbors.
- **Discovery rate limiting:** Max 1 Hello broadcast per destination per
  `routeDiscoveryTimeoutMillis` window.

### 7.7 Loop Prevention: Visited Filter (Bloom Filter)

Each Routed Message carries a **Visited Filter** — a fixed 16-byte (128-bit)
Bloom filter with 3 hash functions. A relay seeing its own bits set in the
filter drops the message.

**Relay processing sequence:**
1. Receive message
2. Check Bloom filter for own peer ID bits → if all set, DROP (probable loop)
3. Set own peer ID bits in the Bloom filter
4. Look up next-hop in routing table
5. Decrement hop limit
6. Forward with updated filter

**Advantages over a variable-length visited list:**
- Fixed 16 bytes regardless of hop count (vs. 8–80 bytes for an 8-byte-ID
  list at 1–10 hops)
- At 10 hops on GATT, saves ~64 bytes per chunk — recovering significant
  payload capacity
- False-positive rate is ~3% at 10 entries — acceptable because:
  - The dedup set (keyed on messageId) provides backup duplicate detection
  - The hop counter provides a secondary loop backstop
  - False positives only cause an occasional unnecessary drop; the sender
    retries

`LOOP_DETECTED` diagnostic emitted on drop. The dedup set handles concurrent
multipath copies arriving simultaneously.

### 7.8 Message Deduplication

Every peer maintains a **Dedup Set** bounded by time and count:

- **Time bound:** entries older than `maxHops × bufferTtlMillis` evicted
  (default 150 min)
- **Count bound:** 100,000 entries (configurable via `dedupCapacity`).
- **LRU eviction** when at capacity
- **In-memory only** — on crash, recent messages may be redelivered
- **Monotonic clock** — immune to NTP jumps

**Implementation:** A flat-array structure for memory efficiency:
- Allocate a `ByteArray(capacity × 16)` for message IDs = 1.6MB
- Parallel `LongArray(capacity)` for timestamps = 0.8MB
- Total: ~2.4MB flat (vs. 8–12MB with `LinkedHashMap` due to JVM object
  overhead per entry: wrapper objects, hash bucket pointers, linked-list
  pointers)
- Hash-based indexing from message ID for O(1) lookup
- Time-based expiry via periodic sweep of the timestamp array
- Better cache locality and zero GC pressure from object churn
- On Kotlin/Native (iOS, macOS, Linux) the savings are even greater since
  Kotlin/Native lacks a generational GC

### 7.9 Message Buffering (Store-and-Forward)

When the recipient is temporarily unreachable:

- **Who buffers:** Any peer (messages are E2E encrypted — buffers cannot
  read content)
- **Default TTL:** 15 minutes (configurable)
- **Buffer size:** 1 MB (configurable via `bufferCapacity`)
- **Relay cap:** 75% for relay traffic; 25% reserved for own outbound

**Buffer eviction** (applied in tier order):

| Tier | Messages | Sort Order |
|------|----------|------------|
| 1 | No known route | Priority ↑, TTL remaining ↑, FIFO |
| 2 | Relay with routes | Priority ↑, TTL remaining ↑, FIFO |
| 3 | Own outbound | Priority ↑, TTL remaining ↑, FIFO |

**OOM handling:** Buffer allocation failure → `MEMORY_PRESSURE` diagnostic,
retry with half size (floor 256KB).

**Low-memory tiered shedding:**
1. Flush relay buffers (exempt active cut-through transfers)
2. Shrink dedup set (evict oldest 50%)
3. Drop lowest-priority connections to 50% of current limit

### 7.10 Cut-Through Forwarding

Relay nodes forward chunks **as they arrive** — no full reassembly. This
minimizes latency (pipeline effect).

**Local buffer for reliability:** The relay keeps a copy of forwarded chunks.
If the next-hop drops mid-transfer, the relay retransmits from its local
buffer — no cascading restart to the original sender.

**Hop-by-hop re-encryption:** Each chunk at a relay is decrypted from the
inbound Noise XX session (revealing E2E ciphertext, NOT plaintext) and
re-encrypted under the outbound session. Per-chunk symmetric crypto only
(ChaCha20-Poly1305).

### 7.11 Topology Change Handling

| Event | Action |
|-------|--------|
| New Neighbor (GATT + Noise XX complete) | Add to connection table. Routes discovered on demand. |
| Neighbor Gone (Presence Eviction) | Invalidate all routes using that next-hop. Send retractions. |
| Route failure (delivery timeout) | Remove cached route. Hello triggers rediscovery on next send. |

**Low overhead:** Babel generates ~60 bytes per neighbor per Hello interval +
periodic full Updates. This is ~0.06% of BLE bandwidth.

### 7.12 Route Cost Sanity Validation

To mitigate route poisoning, `addRoute()` validates that the advertised
cost is at least the measured link cost to the next-hop neighbor. Costs below
the link cost floor are clamped. Additionally, routes learned through any
single neighbor are capped at 30% of the routing table to mitigate Sybil
attacks.

### 7.13 Relay Reputation

Each peer maintains **local-only** per-relay failure/success counters.
`resolveNextHop()` skips relays with >50% failure rate and 10+ samples,
preferring alternatives. Reputation scores are **never shared** — prevents
reputation poisoning.

---

## 8. Transfer — Chunking, SACK, Congestion Control

### 8.1 Chunking Overview

The library handles fragmentation transparently. The Consuming App sends a
message; the library chunks, transmits, and reassembles at the other end.

**Encryption pipeline order:**
1. E2E encrypt the payload (Noise K one-shot — §6.4)
2. Chunk the ciphertext into BLE-sized pieces
3. Transmit chunks within the hop-by-hop Noise XX session

Chunks are raw byte ranges of E2E ciphertext — no per-chunk AEAD overhead.
Integrity is verified once on full reassembly + decryption.

**Maximum message size:** ~100KB (configurable via `maxMessageSize`).

**Chunk header sizes:**
- First chunk (seq=0): 21 bytes (includes `totalChunks` field)
- Subsequent chunks: 19 bytes (omits `totalChunks`, saving 2B per chunk)

At a typical 244-byte MTU, a 100KB payload requires ~410 chunks for a
direct (1-hop) transfer.

### 8.2 Selective Acknowledgements (SACK)

GATT-mode receivers send **Chunk ACK (0x06)** messages containing a 64-bit
SACK bitmask covering up to 64 chunks beyond the base `ackSequence`. This
enables precise retransmission of only missing chunks.

The SACK window is 4× the maximum AIMD window (16), ensuring full coverage
of in-flight chunks.

Single-chunk messages still use the standard SACK format — no special
fast-path. Uniform code path minimizes branching for negligible overhead.

### 8.3 AIMD Congestion Control (GATT Mode Only)

The SACK window adapts to connection quality via an **Additive Increase /
Multiplicative Decrease (AIMD)** congestion window (Chiu & Jain, 1989):

```
Multiplicative decrease:  On 2 consecutive ACK timeouts → halve window (min 1)
Additive increase:  On 4 consecutive clean ACK rounds → window += 2
On reconnect:  Reset to initial window
```

**Link-quality-informed initial window:** Instead of always starting at 1
chunk (which wastes 100–300ms in slow-start on good links), the initial
window is derived from the link's RSSI base cost (already computed by
`RouteCostCalculator`):

```
initial_window = clamp(ceil(8 / RSSI_base_cost), 1, 8)
```

| RSSI Base Cost | Initial Window | Link Quality |
|----------------|---------------|--------------|
| 1 (Excellent)  | 8             | Fast start   |
| 2 (Good)       | 4             |              |
| 4 (Fair)       | 2             |              |
| 6+ (Weak)      | 1             | Conservative |

This eliminates the slow-start penalty on good links while preserving
conservative behavior on poor links. The RSSI data is already available
from the advertisement / connection event. Config reserves `ackWindowMin`
(default 2) and `ackWindowMax` (default 16) for clamping.

**L2CAP mode:** AIMD is not needed — L2CAP credit-based flow control provides
automatic backpressure. The OS Bluetooth stack manages credits.

### 8.4 Concurrent Transfers & Interleaving

Multiple chunked transfers can be in-flight simultaneously on a single BLE
connection.

**Interleaving strategy:** **Weighted round-robin** based on message
priority. High-priority messages get more chunks per round, preventing
starvation by large low-priority transfers:

| Priority | Chunks per round |
|----------|------------------|
| High (+1) | 3 |
| Normal (0) | 1 |
| Low (-1) | 1, skip every other round |

This ensures high-priority messages (e.g., emergency alerts) get ~3× the
bandwidth of normal messages while low-priority background transfers yield
gracefully. Still fair within the same priority class.

**Per-power-mode concurrent transfer limits:**

| Power Mode | Max Concurrent Transfers |
|------------|------------------------|
| Performance | 8 |
| Balanced | 4 |
| Power Saver | 1 |

A peer NACKs with `bufferFull` when either the concurrent transfer cap or
buffer memory is full.

### 8.5 Resumable Transfers

On connection drop, the receiver reports **total bytes received** (byte
offset) via a `resume_request` (0x08) rather than a chunk sequence number.
The sender resumes from that offset, chunked at whatever size the new
connection negotiates.

This enables seamless resume across transport mode changes — a transfer
started on GATT (244-byte chunks) can resume on L2CAP (4096-byte chunks).

After N failed resume attempts, the full transfer restarts. Resume vs restart
behavior is configurable.

### 8.6 Chunk Inactivity Timeout

If no new chunk is received for an in-progress transfer within **30 seconds**
(configurable via `chunkInactivityTimeoutMillis`), the incomplete transfer is
dropped and reassembly buffer freed.

Timer resets on each received chunk — slow but progressing transfers stay
alive. Each relay runs its own independent timeout.

### 8.7 Transfer Scheduling

The `TransferScheduler` manages the queue of outbound transfers, enforcing:

- Per-power-mode concurrent transfer limits
- Round-robin interleaving across active transfers
- Message priority ordering for queued transfers
- Chunk size selection based on transport mode and power mode

### 8.8 Transport Mode Comparison

| Aspect | GATT Mode | L2CAP Mode |
|--------|-----------|------------|
| Chunk size | MTU-dependent (244–512 bytes) | 1024–8192 bytes (per power mode) |
| Flow control | App-level SACK (64-bit bitmask) | L2CAP credit-based (automatic) |
| Backpressure | NACK with `bufferFull` | L2CAP credits + app-level NACK |
| Concurrent transfer limit | Per-power-mode (8/4/1) | Same |
| 100KB throughput | ~5–10 seconds | ~1–2 seconds |

### 8.9 Expected Latency (Estimates)

| Scenario | Estimated Latency |
|----------|------------------|
| 1KB direct (1 hop) | 50–200ms |
| 1KB routed (2 hops) | 200–500ms |
| 1KB routed (4 hops) | 500ms–2s |
| 100KB direct (GATT) | 4–8s |
| 100KB direct (L2CAP) | 1–3s |
| 100KB routed (2 hops, GATT) | 8–20s |

These vary with RF conditions, hardware, and mesh topology.

---

## 9. Messaging — Unicast, Broadcast, Delivery Semantics

### 9.1 Unicast (Direct Message)

```
send(recipient: ByteArray, payload: ByteArray, priority: Byte = 0): Result<SendResult>
```

1. **SendPolicyChain** evaluates pre-flight checks: rate limit, buffer
   capacity, circuit breaker state
2. If route exists → E2E seal (Noise K) → chunk → route via Noise XX
3. If no route → queue message, broadcast Hello to trigger route discovery
4. Returns `SendResult.Sent` (transmission started) or `SendResult.Queued`
   (deferred with reason: `PAUSED`, `ROUTE_PENDING`, or `TRANSFER_LIMIT`)

**Priority:** `-1` low, `0` normal (default), `1` high. Controls buffer
eviction order — high-priority messages are evicted last.

### 9.2 Broadcast

```
broadcast(payload: ByteArray, maxHops: UByte, priority: Byte = 0): Result<MessageId>
```

Broadcasts are **Ed25519-signed but unencrypted**. They flood hop-by-hop,
with each receiver re-sending to all neighbors (except the source),
decrementing the hop counter. Dropped when counter reaches 0 or dedup
detects a duplicate.

**Broadcast properties:**
- `broadcastTtl` (default 2, configurable 1–`maxHops`) controls reach vs
  overhead
- At TTL=2 with 5 neighbors → ~10–15 relay messages per broadcast
- **Chunked broadcasts:** Broadcasts larger than a single GATT write are
  chunked using the same chunking infrastructure as direct messages. The
  broadcast header goes in the first chunk; subsequent chunks carry the
  payload. Dedup by messageId prevents duplicate reassembly. A separate
  `maxBroadcastSize` config (default 10,000 bytes) limits broadcast
  payload to prevent excessive relay amplification. On GATT, small
  broadcasts (≤ single write) are sent as a single frame for efficiency.
- **No self-delivery:** Sender's `messages` flow does not emit broadcasts
  the sender originated

**Broadcast signing:** Ed25519 signature covers `messageId + origin +
appIdHash + payload`. The remaining hop count is **not** signed (mutable
for relay decrement).

### 9.3 Rate Limiting

| Limiter | Default | Scope |
|---------|---------|-------|
| Outbound unicast rate limit | 60/min | Per-sender |
| Broadcast rate limit | 10/min | Per-sender (also enforced locally on sending device) |
| Per-sender-per-neighbor relay limit | 20/min | Per (neighbor, sender) pair |
| Per-neighbor aggregate limit | 100/min | All senders via a single neighbor |
| Per-sender inbound limit (destination) | 30/min | Per-sender at final recipient |
| Handshake rate limit | 1/sec | Per BLE MAC (unknown peers only) |
| NACK rate limit | 10/sec | Per neighbor (prevents amplification) |

All rate limits use **monotonic-clock sliding windows**. Control-plane
messages (Hello, Update, keepalive, chunk_ack, delivery_ack, handshake)
are exempt from user-level limits.

### 9.4 Circuit Breaker

Configurable circuit breaker on outbound sends:

- `circuitBreakerMaxFailures` consecutive failures within
  `circuitBreakerWindowMillis` → circuit opens
- `circuitBreakerCooldownMillis` before retry
- Default: disabled (`maxFailures = 0`)

### 9.5 Delivery Confirmation

**Two-tier semantics:**

1. **`transferProgress`** — tracks chunk ACKs (SACK). Relay-level,
   unsigned optimization hint. SACK forgery by a relay could report false
   progress.

2. **`deliveryConfirmations`** — fires ONLY on receipt of a **signed
   Delivery ACK** (Ed25519). Cryptographic proof of delivery.

3. **`transferFailures`** — fires if delivery ACK not received within
   `bufferTtlMillis`. Includes `DeliveryOutcome` reason.

**Strict single-signal rule:** Each messageId receives **exactly one
terminal callback** — either `deliveryConfirmations` or `transferFailures`,
never both. Late ACKs after timeout are silently dropped +
`LATE_DELIVERY_ACK` diagnostic.

**ACK routing:** Reverse-path unicast, or re-routed via the current best
path to the sender if the reverse path has changed. On failure:
3 attempts with exponential backoff (2s, 4s, 8s = 14s total), then buffered
and retried on next available route. The longer retry window (14s vs. the
original 4s) accommodates route discovery latency in PowerSaver mode
(5–15s).

**ACK authentication:** Ed25519 signature over message ID + recipient peer
ID. Verified against recipient's public key from local peer table. Prevents
relay ACK forgery.

### 9.6 Message Ordering

MeshLink provides **no ordering guarantee**. Messages from the same sender
may arrive out of order due to multi-path routing, relay delays, or
retransmission. Apps requiring order must implement their own sequencing.

The replay window protects against replays but does not enforce ordering.

### 9.7 Persistence

Messages are **ephemeral** — they exist only in transit. Short-lived mesh
buffering (15-min default TTL) bridges temporary disconnections. The
Consuming App may implement its own persistence.

### 9.8 Self-Send

Unicast `send(ownPubKey)` delivers asynchronously to `messages` as a
convenience for echo/testing. No BLE activity occurs.

---

## 10. Power Management & Presence Detection

### 10.1 Automatic Power Scaling

Power parameters are scaled **continuously** based on battery level, avoiding
the cliff effects of fixed tiers. Precedence chain:

1. **`customPowerMode`** (highest) — if set, overrides everything
2. **Charging state** — if plugged in, use Performance parameters
3. **Battery-based interpolation** (default) — parameters scale linearly
   between PowerSaver (0%) and Performance (100%) values

The three logical Power Mode **labels** (Performance, Balanced, PowerSaver)
are retained for API, diagnostics, and configuration presets, but the
underlying parameters interpolate smoothly:

```
scan_duty     = lerp(17%, 80%, battery_pct / 100)
ad_interval   = lerp(1000ms, 250ms, battery_pct / 100)
max_connections = floor(lerp(2, 8, battery_pct / 100))
keepalive     = lerp(30s, 5s, battery_pct / 100)
```

**Logical mode labels** for diagnostics and config presets:

| Label | Battery Range | Approximate Parameters |
|-------|--------------|------------------------|
| **Performance** | >80% or charging | ~80% scan, ~250ms ad, 8 connections, 5s keepalive |
| **Balanced** | 30–80% | ~50% scan, ~500ms ad, 4–6 connections, 15s keepalive |
| **PowerSaver** | <30% | ~17% scan, ~1000ms ad, 2–3 connections, 30s keepalive |

Continuous scaling eliminates the behavioral cliff where a 2% battery change
(e.g., 81% → 79%) previously halved scan duty and connection count. A device
at 79% now behaves almost identically to one at 81%.

The connection limit (which must be integer) rounds down from the
interpolated value. Scan duty and advertising interval benefit most from
interpolation.

**Derived ratios:** Presence Timeout = ad_interval × timeout_multiplier.
Sweep Interval = ad_interval × 5.

### 10.2 Scanning Duty Cycle

**Fixed-window duty cycling** (e.g., 10s cycle: 8s scan + 2s idle in
Performance):

- **Android:** Hardware-level via `ScanSettings.setScanWindow()` /
  `setScanInterval()`
- **iOS foreground:** Software-level start/stop on timer (CoreBluetooth
  offers no hardware scan timing control)
- **iOS background:** Platform-controlled — power mode does NOT apply

### 10.3 Connection Limits

| Power Mode | Max Connections |
|------------|----------------|
| Performance | 8 |
| Balanced | 4 |
| Power Saver | 2 |

Shared across both BLE roles (central + peripheral). The connection manager
enforces the combined count.

### 10.4 BLE Connection Parameters

**Request-and-respect** strategy:
- **Active transfer:** Request 15ms connection interval, 0 slave latency
- **Idle connection:** Request 100ms connection interval, 4 slave latency

The OS has final authority over actual negotiated values.

### 10.5 Power Mode Transitions

When battery crosses a threshold:

1. Scan/advertising parameters update immediately
2. BLE connection parameters re-requested based on activity state
3. Lowest-priority connections evicted to new mode's limit
   - **Grace period:** Connections with active transfers deferred up to
     30s (`evictionGracePeriodMillis`). Transfer completion releases the
     slot early.
   - **Slot accounting:** New budget enforced immediately. Grace-period
     connections are evictable by any new connection request.
   - **Memory pressure override:** OS memory warning cancels all grace
     periods.

**Hysteresis (two layers):**

1. **Level-based dead zone (±2%):** Downward crossing requires battery to
   drop 2% below threshold; upward requires 2% above.
2. **Time-based delay (30s):** Downward transitions require 30s sustained
   below threshold. Upward transitions are immediate.

**Cascading transitions:** If battery drops to a deeper threshold during
grace, the target updates and timer restarts. Charger plugged in → grace
cancelled immediately.

### 10.6 Presence Detection

Peer presence is determined by **advertisement timestamps**, not GATT
connection state.

**Mechanism:**
1. Scanner tracks last-seen advertisement timestamp per peer
2. Sweep timer runs at `peerPresenceSweepInterval`
3. Peers exceeding `peerPresenceTimeout` → eviction candidate

### 10.7 Adaptive Timeout

```
timeout(peer) = max(own_timeout, peer_timeout)
```

Read from the peer's power mode in their advertisement payload. Prevents
a Performance-mode device from falsely evicting a PowerSaver-mode peer.

**Timeout multiplier** varies by power mode to match the expected
advertisement cadence:

| Mode | Ad Interval | Multiplier | Timeout |
|------|-------------|------------|--------|
| Performance | ~250ms | 6× | ~1.5s |
| Balanced | ~500ms | 8× | ~4s |
| PowerSaver | ~1000ms | 10× | ~10s |

Performance mode uses a tighter multiplier (6×) because rapid topology
changes are most likely when many connections exist and scanning is fast.
Tighter timeouts reduce ghost peers and improve routing table accuracy.
PowerSaver retains a generous 10× to tolerate its longer advertising
interval.

**Unknown power mode fallback:** Use Balanced timeout (8×) as default.

### 10.8 Eviction Hardening

A peer is marked **Gone** only after **2 consecutive sweep intervals** with
no advertisements. Any advertisement during a sweep interval resets the
consecutive-miss counter to zero.

**Sweep atomicity:** The presence module takes an atomic snapshot of all
peer timestamps before evaluating eviction. Advertisements during evaluation
update the live timestamp but don't affect the current sweep.

### 10.9 Three-State Peer Lifecycle

| State | Trigger | Meaning |
|-------|---------|---------|
| **Connected** | Ad seen + GATT active | Reachable with active channel |
| **Disconnected** | GATT drops | May still be in range (still advertising) |
| **Gone** | 2 consecutive sweep misses | Removed from peer table + routing table |

GATT disconnect → Disconnected (strong signal). Not evicted until sweep
confirms no advertisements.

### 10.10 Bounded-State Sweep Architecture

All long-lived mutable maps have documented sweep paths. Sweeps are
**automatic and internal** — driven by the existing sweep timer. The
Consuming App never needs to call sweep methods.

| Module | Sweep Action |
|--------|-------------|
| DeliveryPipeline | Evict tombstones (5min TTL), stale reverse-path caches, per-sender rate counts |
| RoutingEngine | Remove routes for evicted peers, expire stale routes (15min TTL) |
| CutThroughBuffer | Evict TTL-expired sessions, clean dangling chunk state |
| RateLimiter | Evict dormant sender keys (no activity in 30min) |

`MeshStateManager` orchestrates these via the sweep timer. Manual sweep
methods (`sweepStaleTransfers()`, etc.) are `internal` for testing only —
not part of the public API. This eliminates an entire class of memory leak
bugs in consuming apps.

---

## 11. Diagnostics & Observability

### 11.1 Design Philosophy

The `.diagnosticEvents` Flow is the **sole observability surface**. No
built-in crash reporting adapter. No console output in release builds. The
Consuming App pipes diagnostics to its own observability stack.

### 11.2 DiagnosticSink

Central event emitter using a replay-buffered `SharedFlow`:

- **Ring buffer capacity** (configurable, default 256)
- **`DROP_OLDEST` overflow** — late subscribers receive up to
  `bufferCapacity` recent events from replay cache
- **Lazy payload evaluation** — `payloadProvider` lambda only called when
  diagnostics are enabled, avoiding allocation on hot paths
- **Disable entirely** via `diagnosticsEnabled = false` for zero overhead

### 11.3 Diagnostic Event Codes

23 event codes organized by alert severity:

**🔴 Critical (immediate attention):**

| Code | Severity | Description |
|------|----------|-------------|
| `DUPLICATE_IDENTITY` | WARN | Same Ed25519 key observed from two peer IDs |
| `BLE_STACK_UNRESPONSIVE` | ERROR | BLE hardware not responding |
| `DECRYPTION_FAILED` | WARN | AEAD authentication failed; message discarded |

**🟡 Threshold-based alerts:**

| Code | Severity | Description |
|------|----------|-------------|
| `REPLAY_REJECTED` | WARN | Replay guard rejected duplicate/out-of-window counter |
| `RATE_LIMIT_HIT` | WARN | Rate limit triggered; message dropped |
| `BUFFER_PRESSURE` | WARN | Buffer utilization exceeded 80% |
| `MEMORY_PRESSURE` | ERROR | Memory threshold exceeded; tiered shedding initiated |
| `NEXTHOP_UNRELIABLE` | WARN | Next-hop delivery failure rate > 50% |
| `LOOP_DETECTED` | WARN | Message loop detected via visited list |
| `HOP_LIMIT_EXCEEDED` | INFO | Routed message reached max hops |

**ℹ️ Log only:**

| Code | Severity | Description |
|------|----------|-------------|
| `ROUTE_CHANGED` | INFO | Route added, updated, or removed |
| `PEER_PRESENCE_EVICTED` | WARN | Peer removed after 2 sweep misses |
| `TRANSPORT_MODE_CHANGED` | INFO | L2CAP ↔ GATT mode change |
| `L2CAP_FALLBACK` | WARN | Fell back from L2CAP to GATT |
| `GOSSIP_TRAFFIC_REPORT` | INFO | Route exchange completed |
| `HANDSHAKE_EVENT` | INFO | Noise XX lifecycle event |
| `LATE_DELIVERY_ACK` | WARN | Delivery ACK arrived after deadline |
| `SEND_FAILED` | WARN | Transport-layer send failure |
| `DELIVERY_TIMEOUT` | WARN | E2E delivery ACK not received |
| `APP_ID_REJECTED` | INFO | Message app ID mismatch; dropped |
| `UNKNOWN_MESSAGE_TYPE` | WARN | Unrecognized wire type byte |
| `MALFORMED_DATA` | WARN | Wire format parsing failed |
| `PEER_DISCOVERED` | INFO | New peer found via BLE advertisement |

### 11.4 DiagnosticEvent Structure

Each event carries:

| Field | Type | Description |
|-------|------|-------------|
| `code` | DiagnosticCode | What happened |
| `severity` | INFO / WARN / ERROR / FATAL | Impact level |
| `monotonicMillis` | Long | Monotonic clock timestamp |
| `wallClockMillis` | Long | Wall-clock (epoch) timestamp |
| `droppedCount` | Int | Events dropped since last emit (buffer overflow) |
| `payload` | DiagnosticPayload (sealed) | Type-safe, per-code payload |

**Type-safe payloads** replace the untyped `Map<String, Any>` of the original
design. Each `DiagnosticCode` has a corresponding sealed interface subtype:

```kotlin
sealed interface DiagnosticPayload {
    data class DecryptionFailed(val peerId: ByteArray, val reason: String) : DiagnosticPayload
    data class RateLimitHit(val peerId: ByteArray, val limit: Int, val window: Long) : DiagnosticPayload
    data class RouteChanged(val destination: String, val cost: Double) : DiagnosticPayload
    data class BufferPressure(val utilization: Int) : DiagnosticPayload
    data class TextMessage(val message: String) : DiagnosticPayload
    // ... one per DiagnosticCode
}
```

This provides compile-time type safety, exhaustive `when` matching, no string
key lookups, no primitive boxing, and better IDE support (autocomplete fields
instead of guessing string keys).

### 11.5 MeshHealthSnapshot

Point-in-time mesh state available via `meshHealth()`:

| Field | Description |
|-------|-------------|
| `connectedPeers` | Direct BLE neighbor count |
| `reachablePeers` | Total peers reachable via routing |
| `bufferUtilizationPercent` | Buffer capacity used (0–100) |
| `activeTransfers` | In-flight transfers |
| `powerMode` | Current power mode |
| `avgRouteCost` | Average cost across routing table |
| `relayBufferUtilization` | Relay buffer fraction (0.0–1.0) |
| `ownBufferUtilization` | Own-outbound buffer fraction |
| `relayQueueSize` | Relay forwarding queue depth |

### 11.6 Peer ID Redaction

When `diagnosticRedactPeerIds = true`, peer IDs in diagnostic payloads are
replaced with short SHA-256 hashes — useful for correlation in logs but not
linkable to actual peers.

---

## 12. Platform Considerations

### 12.1 Android

**Foreground service:** Required for reliable background BLE. The library
ships an abstract `MeshLinkService` base class. The Consuming App subclasses
it and declares the service in `AndroidManifest.xml`.

**Permissions:**
- `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` (Android 12+)
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` (Android 14+)
- `ACCESS_FINE_LOCATION` (Android 11 and below, for BLE scanning)

**OEM considerations:**
- Some OEMs (Samsung, OnePlus, Xiaomi) have aggressive battery optimizers.
  Consuming Apps should guide users to exempt from battery optimization.
  See [dontkillmyapp.com](https://dontkillmyapp.com).
- **Reactive connection limit discovery:** When BLE connections fail, the
  effective slot budget is reduced and persisted per device model
  (`manufacturer|model → maxConnections`).
- **Scan filter fallback:** Hardware UUID filters are unreliable on some
  devices. Automatic fallback to software filtering when evidence suggests
  firmware filter failure (§4.7).

**Crypto:** JCA native on API 33+; `PureKotlinCryptoProvider` on API 26–32.

**Storage:** `AndroidSecureStorage` backed by `EncryptedSharedPreferences`
(Android Keystore master key). Raw X25519/Ed25519 key bytes stored encrypted
(Keystore does not natively support X25519 key agreement).

**ProGuard:** AAR ships with consumer ProGuard rules keeping public API
surface and Kotlin serialization metadata.

### 12.2 iOS

**Background BLE restrictions:**

| Constraint | Impact |
|------------|--------|
| Background scanning throttled | Discovery intervals ~10–15s+ |
| Advertising data limited | Service UUIDs move to overflow area |
| App suspension | iOS can suspend/terminate under memory pressure |
| Two backgrounded apps | Mutual discovery can take 10–15 minutes |

**Approach:** Best-effort via BLE State Preservation and Restoration. On
relaunch, state is rebuilt from SecureStorage (keys, TOFU pins) and Babel
route propagation (~5–15s).

**Recommendation:** For time-sensitive messaging, implement a push
notification channel. MeshLink handles reconnection automatically on wake.

**Crypto:** `AppleCryptoKitProvider` via Swift static library bridge
(`@_cdecl` functions compiled per Apple target). CryptoKit provides
hardware-accelerated Curve25519, ChaChaPoly, SHA256, HKDF.

**Storage:** `AppleSecureStorage` backed by Keychain Services.

**L2CAP:** `CBL2CAPChannel` via `CBPeripheralManager.publishL2CAPChannel`.
Bridged to Kotlin coroutines via `CompletableDeferred`.

### 12.3 macOS

Largely identical to iOS. Uses CoreBluetooth for BLE, Keychain for storage,
CryptoKit for crypto. Battery monitor is a stub (desktops are typically
plugged in).

### 12.4 Linux

**BLE:** `LinuxBleTransport` uses BlueZ kernel APIs:
- **Advertising & GATT server:** BlueZ D-Bus API
- **L2CAP:** Kernel `BTPROTO_L2CAP` sockets (`SOCK_SEQPACKET`)
- **Scanning:** HCI raw sockets
- Requires `CAP_NET_RAW` or root for raw HCI access

**Native interop:** Uses Kotlin/Native cinterop definitions for:
- `bluetooth.def` — BlueZ kernel headers
- `sdbus.def` — D-Bus library for BlueZ communication
- `openssl.def` — OpenSSL libcrypto for `LinuxOpenSslCryptoProvider`
- `zlib.def` — zlib for DEFLATE compression

**Crypto:** `LinuxOpenSslCryptoProvider` — hardware-accelerated via OpenSSL.
HKDF uses pure-Kotlin HMAC-SHA256 atop OpenSSL's SHA-256.

**Storage:** `LinuxFileSecureStorage` — file-based, ChaCha20-Poly1305
encrypted.

### 12.5 JVM (Desktop)

**BLE:** `JvmBleTransport` (in sample app, not library) uses BlueZ D-Bus
via dbus-java. Linux-only for actual BLE hardware; returns null on macOS.

**L2CAP:** `JvmL2capChannel` uses Java 21 Panama FFI to kernel
`BTPROTO_L2CAP` sockets. Linux-only.

**Crypto:** `JvmCryptoProvider` using Java 21 JCA built-in (Ed25519, X25519,
ChaCha20-Poly1305, SHA-256).

**Storage:** `JvmFileSecureStorage` — file-based, AES-256-GCM encrypted.

### 12.6 Swift Package Manager (iOS + macOS)

The library is distributed to Apple platforms via an XCFramework built by
Gradle:

```bash
./gradlew :meshlink:assembleMeshLinkXCFramework
```

A `Package.swift` manifest at the repository root enables SPM integration.
The XCFramework bundles both iOS and macOS slices.

---

## 13. Testing Strategy

### 13.1 VirtualMeshTransport

All tests run without BLE hardware. `VirtualMeshTransport` is an in-memory
BLE simulator that implements the `BleTransport` interface:

- **Configurable topology:** Link peers via `linkTo()`. Simulate
  multi-hop meshes of any size.
- **Event injection:** `simulateDiscovery()` and `simulatePeerLost()`
  inject BLE events.
- **Frame capture:** `sentData` captures outbound frames for byte-exact
  assertions.
- **Configurable link parameters:** Simulate RSSI, packet loss, latency.

### 13.2 Deterministic Time

All timers use an **injectable clock** via `TestCoroutineScheduler`.
Route cache TTL, sweep intervals, chunk inactivity timeouts, hysteresis
delays — all advance programmatically. Tests complete in milliseconds, not
real time.

**Clock source rule:** All operational timers use monotonic clock. The only
exception: replay counter 30-day per-sender expiry uses wall-clock (calendar
scale, monotonic resets on reboot).

### 13.3 Test Layers

| Layer | Tool | Count | Description |
|-------|------|-------|-------------|
| Unit + Protocol | VirtualMeshTransport | ~1,240+ | Chunking, encryption, routing, dedup, wire codecs |
| Integration | VirtualMeshTransport + TestCoroutineScheduler | ~50+ | End-to-end: discovery → handshake → messaging → delivery ACK → stop |
| Conformance | Golden vector tests | ~40+ | Byte-exact wire format verification for all 12 message types |
| Crypto Validation | Wycheproof test vectors | Multiple | Standard test vectors for ChaCha20-Poly1305, Ed25519, X25519, HMAC-SHA256, HKDF-SHA256 |
| Fuzz | Reproducible seed | Multiple | Wire format fuzz tests with `Random(seed = 42)` |
| Stress / Scale | VirtualMeshTransport | Multiple | Large-scale mesh simulation (e.g., festival scenario) |

### 13.4 Test Conventions

- `kotlin.test` assertions — no external test framework
- Power-assert plugin for enhanced assertion messages
- Golden vectors use hex strings with inline field comments
- Fuzz tests use fixed seeds for reproducibility

### 13.5 UI Tests (Maestro)

Both Android and iOS sample apps include Maestro UI automation flows
covering:
- App launch + navigation
- Start/stop mesh lifecycle
- Broadcast messaging
- Settings + configuration presets
- MTU configuration
- Mesh status display
- Diagnostics viewer
- Mesh visualizer
- Health card
- Pause/resume
- Power mode
- Memory management

### 13.6 Multi-Device E2E Tests

The `meshlink-e2e` module provides multi-device end-to-end tests using
Maestro flows on real hardware:
- Device discovery
- Direct messaging (sender/receiver)
- Broadcast (sender/receiver)
- Bidirectional communication
- Handshake diagnostics
- Restart resilience
- Encrypted broadcast

---

## 14. Reference Applications & Distribution

### 14.1 Purpose

A reference app ships alongside the library to demonstrate integration
patterns and serve as a development/testing tool. It is NOT the product —
the library is.

### 14.2 Reference App Architecture

**Shared module** (`meshlink-sample/shared/`): Common logic in Kotlin
Multiplatform:
- `MeshController` — state machine driving mesh lifecycle
- `MeshCommand` / `MeshEvent` / `MeshState` — unidirectional data flow
- `CommandResult` — sealed result types

**Platform UIs:**

| Platform | Framework | UI |
|----------|-----------|-----|
| Android | Jetpack Compose | 4 screens |
| iOS | SwiftUI | 4 screens |
| macOS | SwiftUI | 4 screens |
| JVM | Console (CLI) | Interactive REPL |
| Linux | Console (CLI, native) | Interactive REPL |

### 14.3 Four-Screen Design

1. **Chat** — start/stop mesh, send/receive text messages. Demonstrates
   `send()`, `.messages`, `.peers`.
2. **Mesh Visualizer** — live graph of peer nodes (sized by connection
   count) with edges between connected peers (color-coded by signal
   quality). Route paths highlighted when sending.
3. **Diagnostics** — scrollable, filterable view of all diagnostic events
   with severity color-coding and auto-scroll.
4. **Settings** — config presets, MTU slider, health dashboard.

### 14.4 Build System

| Component | Technology | Version |
|-----------|-----------|---------|
| Language | Kotlin (Multiplatform) | 2.x |
| Build System | Gradle (Kotlin DSL) | 9.x |
| JVM | Java (Zulu recommended) | 21 |
| Android | Android Gradle Plugin | 9.x |
| Android SDK | compileSdk / minSdk | 36 / 26 |
| Apple | Xcode / Swift (CryptoKit bridge) | 15+ |
| Concurrency | kotlinx-coroutines | 1.10.x |
| Linting | detekt | 1.x |
| Testing | kotlin.test + Power Assert plugin | — |
| UI Tests | Maestro | — |

### 14.5 Distribution Channels

| Platform | Channel | Artifact |
|----------|---------|----------|
| Android | Maven Central | `io.meshlink:meshlink:<version>` (AAR) |
| iOS / macOS | Swift Package Manager | XCFramework via GitHub release tags |
| JVM | Maven Central | JAR (via Gradle KMP) |
| Linux | Binary executable | Kotlin/Native `.kexe` |

### 14.6 CI Pipeline

GitHub Actions on every push/PR:
- JVM tests (Ubuntu)
- Android compilation (Ubuntu)
- iOS simulator tests (macOS, Apple Silicon)
- macOS native tests (macOS, Apple Silicon)
- Linux native compilation (Ubuntu)

### 14.7 Code Quality

- **detekt** for static analysis
- **Pre-commit hooks** for formatting
- **gitlint** for commit message standards
- **Dependabot** for dependency security monitoring

---

## 15. RFC Reference Map & Appendices

### 15.1 RFC Inventory

All referenced RFCs are available in the `docs/` folder of the repository,
organized by domain.

#### Cryptography (`docs/crypto/`)

| RFC | Title | Used For | Spec Section |
|-----|-------|----------|--------------|
| [RFC 2104](docs/crypto/rfc2104.txt) | HMAC: Keyed-Hashing for Message Authentication | HMAC-SHA-256, building block for HKDF | §6.1 |
| [RFC 5869](docs/crypto/rfc5869.txt) | HMAC-based Extract-and-Expand Key Derivation Function (HKDF) | Key derivation in Noise K E2E seal and Noise XX session keys | §6.1, §6.4 |
| [RFC 6234](docs/crypto/rfc6234.txt) | US Secure Hash Algorithms (SHA and SHA-based HMAC and HKDF) | SHA-256 hashing for peer IDs, trust store, dedup | §6.1 |
| [RFC 7539](docs/crypto/rfc7539.txt) | ChaCha20 and Poly1305 for IETF Protocols | AEAD encryption (superseded by RFC 8439 but both referenced) | §6.1 |
| [RFC 7748](docs/crypto/rfc7748.txt) | Elliptic Curves for Security (X25519, X448) | X25519 Diffie-Hellman key agreement in Noise XX and Noise K | §6.1, §6.3, §6.4, §6.9 (R1: reject all-zero, per §6.1) |
| [RFC 8032](docs/crypto/rfc8032.txt) | Edwards-Curve Digital Signature Algorithm (Ed25519, Ed448) | Ed25519 signing for broadcasts, delivery ACKs, rotation announcements | §6.1, §6.5 |
| [RFC 8439](docs/crypto/rfc8439.txt) | ChaCha20 and Poly1305 for IETF Protocols | ChaCha20-Poly1305 AEAD — the symmetric cipher for both Noise XX and Noise K | §6.1, §6.3, §6.4 |

#### Compression (`docs/compression/`)

| RFC | Title | Used For | Spec Section |
|-----|-------|----------|--------------|
| [RFC 1950](docs/compression/rfc1950.txt) | ZLIB Compressed Data Format Specification | Evaluated and rejected (6-byte wrapper overhead redundant with AEAD) | §5.6, §15.2 |
| [RFC 1951](docs/compression/rfc1951.txt) | DEFLATE Compressed Data Format Specification | **Selected algorithm** — raw DEFLATE for payload compression | §5.6 |
| [RFC 1952](docs/compression/rfc1952.txt) | GZIP file format specification | Evaluated and rejected (18-byte overhead) | §15.2 |
| [RFC 7932](docs/compression/rfc7932.txt) | Brotli Compressed Data Format | Evaluated and rejected (requires external library; 8–15MB encoder memory) | §15.2 |
| [RFC 8878](docs/compression/rfc8878.txt) | Zstandard Compression and the 'application/zstd' Media Type | Evaluated and rejected (requires external library; 9+ byte frame overhead) | §15.2 |

#### Routing (`docs/routing/`)

| RFC | Title | Used For | Spec Section |
|-----|-------|----------|--------------|
| [RFC 1058](docs/routing/rfc1058.txt) | Routing Information Protocol (RIP v1) | Evaluated and rejected (count-to-infinity, no feasibility condition) | §7.1 |
| [RFC 1075](docs/routing/rfc1075.txt) | Distance Vector Multicast Routing Protocol (DVMRP) | Evaluated and rejected (multicast-specific) | §7.1 |
| [RFC 2328](docs/routing/rfc2328.txt) | OSPF Version 2 | Evaluated and rejected (link-state DB floods, Dijkstra too expensive) | §7.1 |
| [RFC 2453](docs/routing/rfc2453.txt) | RIP Version 2 | Evaluated and rejected (same issues as RIP v1) | §7.1 |
| [RFC 3561](docs/routing/rfc3561.txt) | Ad hoc On-Demand Distance Vector (AODV) Routing | Evaluated as finalist; rejected (no loop-free guarantee, RREQ flooding) | §7.1 |
| [RFC 4271](docs/routing/rfc4271.txt) | A Border Gateway Protocol 4 (BGP-4) | Evaluated and rejected (inter-AS design, requires TCP) | §7.1 |
| [RFC 8966](docs/routing/rfc8966.txt) | **The Babel Routing Protocol** | **Selected protocol** — adapted for BLE with feasibility condition, composite metrics, heterogeneous timers | §7.1–§7.13 |

#### Other Referenced Standards

| Standard | Title | Used For | Spec Section |
|----------|-------|----------|--------------|
| [RFC 6347](https://www.rfc-editor.org/rfc/rfc6347) §4.1.2.6 | Datagram Transport Layer Security (DTLS) | 64-counter sliding window design for replay protection | §6.8 |
| [RFC 7435](https://www.rfc-editor.org/rfc/rfc7435) | Opportunistic Security | TOFU concept reference | §2.2 |
| Noise Protocol Framework | noiseprotocol.org | Noise XX (hop-by-hop) and Noise K (E2E) patterns | §6.3, §6.4 |
| AIMD (Chiu & Jain, 1989) | Analysis of the Increase and Decrease Algorithms for Congestion Avoidance | Congestion window control | §8.3 |

### 15.2 Compression Algorithm Analysis Summary

Five compression RFCs were evaluated for MeshLink's BLE use case. The
selection criteria were: zero external dependencies, encoder memory < 64KB,
good ratio on sub-1KB payloads, minimal per-message overhead.

**Decision: Raw DEFLATE [RFC 1951]**

| Algorithm | Rejected Because |
|-----------|-----------------|
| zlib [RFC 1950] | 6-byte Adler-32 wrapper redundant with AEAD integrity check |
| gzip [RFC 1952] | 18-byte mandatory overhead; strictly worse than raw DEFLATE for BLE |
| Brotli [RFC 7932] | Requires external native library on all platforms; 8–15MB encoder memory |
| Zstandard [RFC 8878] | Requires external native library; 9+ byte frame overhead |

**Optimizations applied:**
- Raw DEFLATE (drop zlib wrapper) → −6 bytes per compressed message
- `compressionMinBytes` = 128 → avoid negative compression on small payloads
- BEST_SPEED (level 1) → 2–3× faster, ~5% worse ratio
- Reuse Deflater/Inflater instances → ~10% throughput improvement

### 15.3 Routing Protocol Analysis Summary

Seven routing RFCs were evaluated. AODV [RFC 3561] was the runner-up.
Babel [RFC 8966] won on every criterion except implementation complexity
(~200 lines more than AODV).

**BLE-specific Babel simplifications:**
1. Skip IHU — Noise XX handshake proves bidirectional reachability
2. Unicast-only — BLE has no multicast (per [RFC 8966 §3.4.1])
3. Triggered updates dominate periodic full dumps
4. Each Update carries a 32-byte Ed25519 public key (key propagation)

**Timer mapping to Power Modes:**

| Babel Timer | Performance | Balanced | Power Saver |
|-------------|-------------|----------|------------|
| Hello interval | 5s | 15s | 30s |
| Full Update interval (safety net) | 50s (10×) | 150s (10×) | 300s (10×) |
| Differential Update check | 20s (4×) | 60s (4×) | 120s (4×) |
| Route expiry | 70s | 210s | 420s |

### 15.4 Public API Summary

The public API surface (`MeshLinkApi` interface):

**Lifecycle:** `start()`, `stop()`, `pause()`, `resume()`

**Messaging:** `send(recipient, payload, priority)`, `broadcast(payload, maxHops, priority)`

**Event Streams (Kotlin Flow):**
- `peers` — PeerEvent.Found / PeerEvent.Lost
- `messages` — received Message
- `deliveryConfirmations` — MessageId of delivered messages
- `transferProgress` — TransferProgress (chunksAcked, totalChunks, fraction)
- `transferFailures` — TransferFailure (messageId, DeliveryOutcome reason)
- `meshHealthFlow` — periodic MeshHealthSnapshot
- `keyChanges` — KeyChangeEvent (previousKey, newKey)
- `diagnosticEvents` — DiagnosticEvent stream

**Power:** `updateBattery(percent, isCharging)`, `setCustomPowerMode(mode?)`

**Identity & Trust:** `localPublicKey`, `peerPublicKey(id)`, `peerDetail(id)`,
`allPeerDetails()`, `peerFingerprint(id)`, `rotateIdentity()`, `repinKey(id)`

**Health:** `meshHealth()`, `shedMemoryPressure()`
(All sweep operations are automatic and internal — see §10.10.)

**Routing:** `addRoute(destination, nextHop, cost, sequenceNumber)`

**Lifecycle States:** `UNINITIALIZED` → `RUNNING` ↔ `PAUSED` → `STOPPED`.
Also `RECOVERABLE` (retryable failure) and `TERMINAL` (permanent failure).

### 15.5 Configuration Presets

| Preset | maxMessageSize | bufferCapacity | Use Case |
|--------|----------------|----------------|----------|
| `smallPayloadLowLatency` | 10,000 | 512 KB | Text chat |
| `largePayloadHighThroughput` | 100,000 | 2 MB | Images, files |
| `minimalResourceUsage` | 10,000 | 256 KB | IoT, wearables |
| `minimalOverhead` | 1,000 | 64 KB | Sensor telemetry |

All presets accept an override block for fine-tuning.

**Configuration structure:** Fields are grouped into **nested config objects**
for discoverability, rather than a flat 40+ field data class:

```kotlin
data class MeshLinkConfig(
    val messaging: MessagingConfig = MessagingConfig(),   // maxMessageSize, bufferCapacity, broadcastTtl, ...
    val transport: TransportConfig = TransportConfig(),   // mtu, l2capEnabled, l2capRetryAttempts, ...
    val security: SecurityConfig = SecurityConfig(),      // requireEncryption, trustMode, paddingBlockSize, ...
    val power: PowerConfig = PowerConfig(),               // powerModeThresholds, customPowerMode, ...
    val routing: RoutingConfig = RoutingConfig(),          // routeCacheTtlMillis, maxHops, dedupCapacity, ...
    val diagnostics: DiagnosticsConfig = DiagnosticsConfig(), // enabled, bufferCapacity, redactPeerIds, ...
    val rateLimiting: RateLimitConfig = RateLimitConfig(), // maxSends, broadcastLimit, handshakeLimit, ...
    val transfer: TransferConfig = TransferConfig(),       // ackWindowMin/Max, chunkInactivityTimeout, ...
)
```

Each nested config has 5–8 fields. The DSL builder supports nested scoping:
```kotlin
meshLinkConfig {
    security { trustMode = TrustMode.SOFT_REPIN }
    transport { l2capEnabled = false }
}
```

### 15.6 Threat Model Summary

10 threats identified and mitigated:

| ID | Threat | Severity | Mitigation |
|----|--------|----------|------------|
| TM-001 | Memory exhaustion via chunk flooding | Critical | `maxConcurrentInboundSessions` (default 100) |
| TM-002 | Plaintext fallback | Critical | `requireEncryption = true` default |
| TM-003 | Dedup exhaustion → replay | High | TTL-based DedupSet, 100K capacity, 300s expiry |
| TM-004 | Route poisoning → blackhole | High | Route cost sanity validation, per-next-hop failure tracking |
| TM-005 | Broadcast amplification | High | Default `maxHops = 10`, per-sender relay rate limit |
| TM-006 | Weak PRNG → key prediction | High | `secureRandomBytes()` with platform CSPRNG |
| TM-007 | Rotation announcement replay | Medium | Timestamp freshness (±30s window) |
| TM-008 | Decryption failure passthrough | Medium | `unsealOrDrop()` returns null on failure |
| TM-009 | Exception message info leak | Low | Emit `throwable::class.simpleName` only |
| TM-010 | Debug logging exposure | Low | `debugLogging` changed to `internal` |

Plus 8 STRIDE-A findings (H1–H8) all mitigated — see §6.9, §6.10.

### 15.7 Post-v1 Roadmap

| Candidate | Description |
|-----------|-------------|
| Group messaging | Key agreement + membership management |
| Per-message forward secrecy | Double Ratchet layered on Noise sessions |
| Multi-device key sync | Same identity across devices |
| Onion-style routing | Each hop knows only next hop |
| Rotating pseudonyms | Unlinkable sender/recipient headers |
| MPR broadcast optimization | Multi-Point Relay adapted from OLSR |
| Sliding window auto-tuning | Bandwidth estimation, RTT-based AIMD |

---

*End of specification.*
