# MeshLink - Design Document

> A secure, decentralized, peer-to-peer messaging library for Android, iOS, macOS, Linux, and JVM over Bluetooth Low Energy mesh networks.

## How to Read This Document

This is the authoritative **Explanation** document for MeshLink's architecture.
It answers *why* design decisions were made — not *how* to use the library or
*what* the API looks like. If you're looking for something else:

| I want to… | Go to |
|------------|-------|
| **Learn MeshLink step by step** | [Tutorial](tutorial.md) |
| **Integrate MeshLink into my app** | [Integration Guide](integration-guide.md) |
| **Look up an API, config field, or type** | [API Reference](api-reference.md) |
| **Read the binary wire format** | [Wire Format Spec](wire-format-spec.md) |
| **Understand security threats** | [Threat Model](threat-model.md) |
| **See architecture diagrams** | [Diagrams](diagrams.md) |

### Section Map

| Section | Topic | Focus |
|---------|-------|-------|
| §1 | Product Vision | Why MeshLink exists, distribution, observability |
| §2 | Cross-Platform Strategy | Why KMP, module architecture, extension points |
| §3 | Transport Layer | Why GATT + L2CAP hybrid, connection strategy, chunking rationale |
| §4 | Mesh Routing | Why Babel, route metric design, loop prevention, buffering |
| §5 | Security | Why two-layer encryption, trust model rationale, hardening decisions |
| §6 | Messaging Features | Broadcast design, delivery semantics, ordering guarantees |
| §7 | Power Management | Why 3-tier automatic modes, hysteresis, connection eviction |
| §8 | Presence Detection | Why advertisement-based presence, sweep hardening |
| §9 | Platform Constraints | iOS background limits, Android OEM issues |
| §10 | Library API Design | Concurrency model, design principles |
| §11 | Testing Strategy | Test infrastructure rationale |
| §12 | Risks & Roadmap | Protocol governance, versioning, post-v1 candidates |
| Appendix A | Decision Records | Alternatives evaluated for each major decision |

## 1. Product Vision

MeshLink is a **library-first SDK** that enables developers to embed encrypted, serverless, offline-capable messaging into their Android, iOS, macOS, Linux, and JVM apps. Communication happens entirely over BLE mesh - no internet, no servers, no accounts.

A **reference app** ships alongside the library to demonstrate integration patterns and serve as a development/testing tool.

**License:** Unlicense (public domain dedication). See LICENSE file.

**Distribution:**
- **Android:** Maven Central - `io.meshlink:meshlink:<version>`. Gradle's KMP plugin resolves the correct platform artifact automatically.
- **iOS:** Swift Package Manager (SPM) via GitHub release tags. CocoaPods as secondary option.
- **Minimum platform versions:** Android API 26 (Android 8.0 - BLE advertising APIs), iOS 14 (stable L2CAP CoC + modern CoreBluetooth APIs).
- **Release cadence:** Semantic versioning. Releases on feature completion, not on schedule. Patch releases for security/critical bugs.
- **Android packaging:** AAR ships with **consumer ProGuard rules** (keeps public API surface and Kotlin serialization metadata). Apps using R8 do not need custom keep rules for MeshLink.
- **Observability:** The `.diagnostics` Flow is the **sole observability surface**. No built-in crash reporting adapter - apps pipe diagnostics to their own crash reporter. The library never installs global crash/exception handlers. **Zero console output in release builds.** Debug builds may enable verbose logging via compile-time `MESHLINK_DEBUG` flag.
- **Binary size and cold-start:** No premature targets. After Phase 1, **measure baseline** (AAR size, `start()` latency) and add a **CI regression gate** (size must not increase >10% per release without justification).

---

## 2. Cross-Platform Strategy

### Kotlin Multiplatform (KMP) Architecture

KMP abstracts shared protocol logic (~85% of codebase); platform-specific BLE transport (~15%) is implemented per platform via the `BleTransport` interface. See [Appendix A](#appendix-a-decision-records) for alternatives evaluated.

**KMP/Native FFI boundary:** Platform BLE layers (CoreBluetooth delegates, Android BluetoothGattCallback) communicate with the shared Kotlin code via **function-type dependency injection** through the `BleTransport` interface. Platform implementations post lightweight value-type events (e.g., `BleEvent.PeerDiscovered`, `BleEvent.GattWriteComplete`) through the `BleTransport` abstraction - the only FFI surface. No retain cycles, no cross-FFI exception propagation, no lifecycle coupling.

**Module instantiation:** The `createComponents()` factory function in `MeshLinkComponents.kt` creates all modules via **constructor injection**: engines (SecurityEngine, RoutingEngine, TransferEngine, DeliveryPipeline), coordinators (PowerManager, RouteCoordinator, PeerLifecycleManager), the message pipeline (MeshEngine), transport (TransportSender), and identity (IdentityManager). `MeshLink` is a thin lifecycle shell (~420 lines) that delegates to the pre-built `MeshLinkComponents`. No DI frameworks — the wiring is explicit code. `BleTransport` is a constructor parameter: production passes `AndroidBleTransport` / `AppleBleTransport`, tests pass `VirtualMeshTransport`.

**Architecture:**

```
shared/                    ← KMP module (Kotlin, ~85% of code)
  ├── protocol/            ← Wire format, serialization, message types
  ├── crypto/              ← Noise handshake state machine, encryption
  ├── mesh/                ← Routing (Babel), keepalive, presence, dedup, buffering
  ├── transport/           ← Chunking, ACKs, flow control
  └── power/               ← Power mode state machine
android/                   ← Platform-specific
  ├── ble/                 ← android.bluetooth BleTransport implementation
  └── storage/             ← EncryptedSharedPreferences key storage
apple/                     ← Platform-specific (iOS + macOS)
  ├── ble/                 ← CoreBluetooth BleTransport implementation
  └── storage/             ← Keychain key storage
linux/                     ← Platform-specific
  ├── ble/                 ← BlueZ D-Bus BleTransport + L2CAP sockets
  └── storage/             ← File-based encrypted storage
jvm/                       ← Platform-specific (Desktop)
  └── storage/             ← File-based encrypted storage
```

**Crypto library strategy:** Crypto primitives (Curve25519, Ed25519, ChaCha20-Poly1305, SHA-256) use **platform-native crypto where available**, with a pure-Kotlin fallback. JVM/Desktop: Java 21 JCA built-in (`JvmCryptoProvider` - Ed25519, X25519, ChaCha20-Poly1305, SHA-256). Android API 33+: JCA native (`AndroidJcaCryptoProvider`, with fallback to `PureKotlinCryptoProvider` if JCA init fails). Android API 26-32: `PureKotlinCryptoProvider` (JCA lacks Ed25519/X25519 before API 33). Apple (iOS/macOS): `AppleCryptoKitProvider` - hardware-accelerated CryptoKit via a Swift static library bridge (`@_cdecl` functions compiled per Apple target). Provides Curve25519.Signing (Ed25519), Curve25519.KeyAgreement (X25519), ChaChaPoly (ChaCha20-Poly1305), SHA256, and HKDF<SHA256>. Linux: `LinuxOpenSslCryptoProvider` (hardware-accelerated Ed25519, X25519, ChaCha20-Poly1305, SHA-256 via OpenSSL libcrypto; HKDF uses pure-Kotlin HMAC-SHA256). The Noise Protocol state machine (XX + K patterns) is implemented in shared Kotlin code on top of these primitives (~500-800 lines).

**Reference app:** Built with **Compose Multiplatform** - a single codebase for both Android and iOS. Compose Multiplatform UI for iOS is Beta as of 2026, which is acceptable for a development/testing tool. **Four screens:**
1. **Chat screen** (demo mode) - send/receive text messages to discovered peers. Demonstrates `send()`, `.messages`, `.peers` integration patterns.
2. **Mesh Visualizer** (debug mode) - live graph of peer nodes (sized by connection count) with edges between connected peers (color-coded by signal quality). Route paths highlighted when sending a message. The "wow" demo and the "aha" debug tool.
3. **Diagnostics** (debug mode) - scrollable, filterable view of all `DiagnosticEvent` emissions with severity color-coding and auto-scroll. Toggle between demo/debug mode via settings.
4. **Settings** - config presets, MTU slider, health dashboard.

**Safeguards:**
1. Single shared implementation prevents protocol drift
2. Platform layers pass identical conformance tests
3. Formal wire format RFC with test vectors ensures cross-platform correctness

### Extension Points

MeshLink is designed for testability and platform flexibility through three
key interfaces: `BleTransport` (BLE hardware abstraction), `CryptoProvider`
(cross-platform crypto primitives), and `SecureStorage` (platform-specific
key persistence). See [API Reference § Extension Points](api-reference.md#extension-points)
for interface signatures, implementations, and associated data classes.

### 2.1 Module Responsibilities

```mermaid
flowchart TD
    subgraph App["Application Layer"]
        direction LR
        API["MeshLinkApi Interface"]
        Flows["peers · messages · deliveryConfirmations · keyChanges"]
        Methods["send() · broadcast() · meshHealth() · updateBattery()"]
    end

    subgraph Core["Core Engines (commonMain ~85%)"]
        direction TB
        subgraph Row1[" "]
            direction LR
            Routing["🗺️ Routing<br/>Babel · Route Discovery<br/>Cost · Dedup"]
            Transfer["📦 Transfer<br/>Chunking · SACK<br/>AIMD · Schedule"]
            Crypto["🔒 Crypto<br/>Noise XX · Noise K<br/>Trust · Replay"]
            Diag["📊 Diagnostics<br/>DiagnosticSink<br/>Health · Snapshots"]
        end
        subgraph Row2[" "]
            direction LR
            Power["⚡ Power<br/>Modes · Policy<br/>Shedding · Chunks"]
            Wire["📡 Wire<br/>Codec · Encode<br/>Decode"]
            Util["🔧 Util<br/>RateLimit · Circuit<br/>Breaker · Pause"]
            Storage["💾 Storage<br/>SecureStorage<br/>Keychain / Keystore"]
        end
    end

    subgraph Transport["BLE Transport Layer"]
        direction LR
        BleAPI["BleTransport Interface"]
        Android["Android<br/>GATT + L2CAP"]
        iOS["iOS<br/>CoreBluetooth"]
    end

    App --> Core --> Transport
```

The core is organized into **stateful engines** (SecurityEngine, RoutingEngine,
TransferEngine, DeliveryPipeline) that own domain state and return sealed
result types, **coordinators** (PowerManager, RouteCoordinator,
PeerLifecycleManager) that orchestrate multi-step workflows, and
**message pipeline** (MeshEngine with internal SendPolicyChain, BroadcastPolicyChain, InboundValidator)
that apply rules and produce decisions. `MeshLink.kt` is the sole wiring
layer - no module sends messages directly to another. See the source tree
and [API Reference](api-reference.md) for the full module inventory.

---

## 3. Transport Layer

> **Note:** For the complete byte-level wire format specification, see [wire-format-spec.md](wire-format-spec.md).

### BLE Transport: GATT + L2CAP CoC

BLE is available on all modern iOS/Android devices, power-efficient, no pairing required. The hybrid GATT + L2CAP approach maximizes throughput without sacrificing compatibility - GATT is the guaranteed fallback. See [Appendix A](#appendix-a-decision-records) for alternatives evaluated.

### GATT Service Design

Each MeshLink device exposes a single GATT service with **two characteristic pairs** (write + notify each):

**GATT UUIDs:** All MeshLink UUIDs share the `4d455348` prefix (`"MESH"` in ASCII hex) with sequential offsets:

| Resource | UUID |
|----------|------|
| **Advertisement** | `4d455348-0000-1000-8000-00805f9b34fb` (32-bit Bluetooth Base UUID) |
| **Service** | `4d455348-0001-1000-8000-000000000000` |
| **Control Write** | `4d455348-0002-1000-8000-000000000000` |
| **Control Notify** | `4d455348-0003-1000-8000-000000000000` |
| **Data Write** | `4d455348-0004-1000-8000-000000000000` |
| **Data Notify** | `4d455348-0005-1000-8000-000000000000` |

The advertisement UUID uses the Bluetooth Base UUID suffix (`-00805f9b34fb`) so BLE stacks recognize it as a 32-bit UUID (6 bytes in ads vs 18 bytes for 128-bit). The GATT service and characteristics use a custom suffix to avoid Bluetooth SIG reserved ranges.

| Characteristic | Direction | Traffic |
|----------------|-----------|---------|
| **Control Write** | Central → Peripheral | Noise XX handshake, routing control messages (Babel Hello/Update) |
| **Control Notify** | Peripheral → Central | Noise XX handshake responses, routing control responses |
| **Data Write** | Central → Peripheral | Data chunks, chunk ACKs, delivery ACKs |
| **Data Notify** | Peripheral → Central | Data chunks, chunk ACKs, delivery ACKs |

**GATT write type semantics:** All write characteristics declare both `PROPERTY_WRITE` and `PROPERTY_WRITE_NO_RESPONSE`. The transport implementations use **write-without-response** (ATT Write Command, opcode `0x52`) for all GATT writes. This avoids dependency on the remote GATT server's ATT Write Response timing — particularly important for BlueZ D-Bus servers where dbus-java's method return can be delayed, causing write-with-response to time out. MeshLink's protocol layer provides its own reliability: SACK-based retransmission for chunks, Noise XX handshake message exchange, and delivery ACKs for end-to-end confirmation.

> **Design note:** An earlier design used write-with-response (ATT Write Request)
> for guaranteed delivery. This worked for Android↔Android and iOS↔iOS, but
> caused timeouts on Android↔Linux(BlueZ) connections where the D-Bus GATT
> server's method return was delayed. Write-without-response resolves this
> while iOS CoreBluetooth's `didReceiveWriteRequests` delegate correctly
> delivers write-without-response data when the characteristic declares
> `CBCharacteristicPropertyWrite` (which includes write-without-response
> support in CoreBluetooth's implementation).

Every write/notification carries a **1-byte type prefix** identifying the message type. See [wire-format-spec.md § Message Types](wire-format-spec.md#message-types) for the complete type table and byte layouts.

**GATT Peer ID Framing:** Every GATT write is prefixed with the sender's **12-byte peer ID** (the public key hash from the advertisement payload, NOT the transport's random `localPeerId`) before the message type byte. This allows the receiving transport to identify the sender regardless of BLE address rotation:

```
[12-byte sender key hash][1-byte type][message payload...]
```

Android and iOS rotate their Resolvable Private Addresses (RPAs) independently for advertising vs. GATT connections, so the BLE address seen by the scanner differs from the address seen by the GATT server callback. The key hash prefix provides a stable, cryptographically-derived identifier that both sides can match against `knownPeers` from the scan phase. The key hash is extracted from `advertisementServiceData[4..16]` (set by MeshLink after crypto initialization) via `GattPeerIdFraming.meshPeerId(transport)`. Overhead: 12 bytes per GATT write — negligible relative to typical message sizes.

**Reserved codes:** `0x0C-0xFF` are reserved for future use. Receiving a reserved message type code → drop the message + emit `UNKNOWN_MESSAGE_TYPE` diagnostic event.

**Relay forward compatibility:** Relays never inspect the inner message type of routed messages - they forward opaquely based on routing headers only. Unknown type inspection and drop happens only at the **final destination**. This enables incremental mesh upgrades: v2 nodes can use new message types through v1 relays.

**Unknown hop-by-hop types:** For non-relayed hop-by-hop message types (handshake, chunk_ack), unknown type codes are dropped + `UNKNOWN_MESSAGE_TYPE` diagnostic, connection stays alive. V2 senders should gate new hop-by-hop features behind the **capability byte** exchanged during Noise XX handshake.

**Message dispatch flow:** See [diagrams.md § Architecture Overview](diagrams.md#3-architecture-overview) for the engine/coordinator architecture diagram.

**Message type relationships:**
- **`routed_message` (0x0A)** is the **routing envelope** - it carries origin/destination peer IDs (12-byte truncated hashes), hop limit, replay counter, a visited list for loop detection, and the E2E-encrypted chunk payload. Every chunk in a multi-hop transfer is wrapped in a `routed_message` envelope. See [wire-format-spec.md § Routed Message](wire-format-spec.md#0x0a--routed-message) for the byte layout.
- **`resume_request` (0x08)** is sent on the **Control Characteristic** after an L2CAP→GATT transport fallback. It carries `{messageId, bytesReceived}` and triggers the sender to resume from the specified byte offset. See [wire-format-spec.md § Resume Request](wire-format-spec.md#0x08--resume-request) for the byte layout.

**Parser safety:** Visited count (V) is validated: `V ≤ maxHops`. Messages exceeding bounds are rejected. Malformed messages are dropped with a diagnostic event.

**Forwarding predicate:** A relay MUST NOT forward a `routed_message` if `hop_limit` has reached 0. The hop limit is decremented by each relay. The visited list provides independent **loop detection** - if the relay's own key hash appears, the message is dropped.

**Relay-is-also-destination:** DirectMessage → deliver locally and stop forwarding. Broadcast → deliver locally and continue forwarding if remaining hops > 0.

- **`chunk` (0x05)** is used for **direct (single-hop) transfers only**. The first chunk (seq=0) carries a `totalChunks` field; subsequent chunks omit it, saving 2 bytes per chunk. See [wire-format-spec.md § Chunk](wire-format-spec.md#0x05--chunk) for the byte layout. Protocol cap: uint16 sequence numbers support up to ~16MB per transfer.

- **`chunk_ack` / SACK (0x06)** - selective acknowledgement using a 64-bit SACK bitmask covering up to 64 chunks beyond the base sequence. Negative acknowledgements use a separate **NACK (0x07)** message type with a reason code (`bufferFull`, `unknownDestination`, `decryptFailed`, `rateLimited`). See [wire-format-spec.md § Chunk ACK](wire-format-spec.md#0x06--chunk-ack) for the byte layout.

- **Single-chunk fast path:** If the E2E ciphertext fits within a single chunk (payload ≤ MTU minus envelope overhead for GATT, or ≤ L2CAP chunk size minus framing), it is sent as a single `routed_message` or `chunk` - no multi-chunk transfer setup required.
- **`broadcast` (0x09)** is a standalone envelope for broadcast messages (signed, relay-forwarded up to `broadcastTtl` hops).

### Data Plane: L2CAP CoC (Preferred) with GATT Fallback

The data plane uses **L2CAP Connection-Oriented Channels** when both peers support it, falling back to GATT data characteristics on older devices.

**Platform support:**

| Platform | L2CAP CoC API | Minimum Version |
|----------|--------------|-----------------|
| iOS | `CBL2CAPChannel` / `CBPeripheralManager.publishL2CAPChannel(withEncryption:)` | iOS 11 (2017) |
| Android | `BluetoothDevice.createInsecureL2capChannel(psm)` | API 29 / Android 10 (2019) |
| Linux | `BTPROTO_L2CAP` kernel socket (`SOCK_SEQPACKET`) | BlueZ 5.x |

**Platform wiring:** L2CAP channel creation is platform-specific. The `MeshLink` constructor accepts an optional `l2capChannelFactory: (suspend (peerId: ByteArray, psm: Int) -> L2capChannel?)` parameter. Platform implementations:
- **Android:** `AndroidL2capChannel.connect(device, psm, scope)` — wraps `BluetoothSocket`.
- **iOS:** `AppleBleTransport.openL2capChannel(peerId, psm)` — bridges `CBPeripheral.openL2CAPChannel` to a Kotlin coroutine via `CompletableDeferred`; `MeshLinkFactory` wires this automatically.
- **Linux:** `LinuxL2capChannel.connect(bdaddr, psm, scope)` — kernel `BTPROTO_L2CAP` socket.
- **JVM:** `JvmL2capChannel.connect(bdaddr, psm, scope)` — kernel `BTPROTO_L2CAP` socket via Java 21 Panama FFI. **Linux-only** — returns `null` on macOS/Windows (GATT fallback). BlueZ's D-Bus API does not expose BLE L2CAP CoC; kernel sockets are required.

See [Platform Notes § L2CAP Wiring](platform-notes.md#l2cap-wiring-all-platforms) for setup code per platform.

**Capability negotiation:** During the Noise XX handshake (see §5 Hop-by-Hop Layer: Noise XX), peers exchange a **capability byte**:

| Bit | Meaning |
|-----|---------|
| 0 | L2CAP CoC supported (1 = yes) |
| 1-7 | Reserved |

If **both** peers advertise L2CAP support:
1. Peripheral publishes an insecure L2CAP channel (no BLE-level encryption - MeshLink encrypts at app layer)
2. Peripheral sends the assigned **PSM** (Protocol/Service Multiplexer) to central inside the Noise XX handshake payload (2-byte big-endian; see §5 Noise XX Handshake Payload Sequencing)
3. Central opens an L2CAP channel to that PSM
4. Data plane upgraded - all chunk transfers, routed messages, and broadcasts use L2CAP

The PSM is assigned dynamically by the OS Bluetooth stack and is guaranteed unique per device - no collision risk. The peripheral re-publishes a channel (getting a new PSM) after any L2CAP teardown.

If **either** peer lacks L2CAP support, the data plane remains on GATT data characteristics (unchanged from the fallback protocol described below).

**L2CAP stream framing:** L2CAP CoC is stream-oriented (unlike GATT's natural message boundaries). Each message on the L2CAP channel is length-prefixed:

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 byte | Frame type: `0x00` DATA, `0x01` ACK, `0x02` CLOSE (see `L2capFrameCodec`). The MeshLink message type byte (e.g., `0x09`, `0x05`, `0x0A`) is inside the payload, not in the frame header. |
| 1 | 3 bytes | Payload length (little-endian, max ~16MB) |
| 4 | N bytes | Payload (contains the MeshLink wire message including its type prefix byte) |

Overhead: 4 bytes per message (vs 1 byte on GATT). Negligible at data-plane message sizes.

**L2CAP chunk sizing:** With L2CAP, chunk sizes can be much larger than GATT MTU:

| Mode | Chunk size | Chunks for 100KB | Flow control |
|------|-----------|-----------------|-------------|
| GATT | MTU-dependent (244-512 bytes) | ~200-410 | App-level SACK (64-bit bitmask) |
| L2CAP | Negotiated per connection (1024-8192 bytes) | ~13-100 | L2CAP credit-based (automatic) |

On the L2CAP path, **SACK is not needed** - L2CAP's credit-based flow control provides automatic backpressure. Credit management is fully delegated to the OS Bluetooth stack; the library treats L2CAP as a stream socket. Chunk sequence numbers and message IDs are still required for relay cut-through forwarding, resume-on-disconnect, and concurrent transfer demuxing.

**Backpressure → GATT fallback:** 3 L2CAP writes each exceeding 100ms within the `l2capBackpressureWindowMillis` sliding window (default **7s**, configurable 3–15s) triggers teardown of the L2CAP channel and fallback to GATT (`resume_request` sent for in-flight transfers). The 3 slow writes need not be consecutive — any mix of slow and fast writes is counted, and fast writes do not reset the slow-write counter. The sliding window evicts entries older than the window duration. L2CAP is NOT retried until the next fresh connection — corrupted credit state may persist. `L2CAP_FALLBACK` diagnostic emitted on teardown.

**L2CAP chunk size negotiation:** The chunk size is determined by the **lower power mode** of the two connected peers, negotiated at connection time:

| Lower Power Mode of Pair | L2CAP Chunk Size |
|--------------------------|-----------------|
| Performance | 8192 bytes |
| Balanced | 4096 bytes |
| PowerSaver | 1024 bytes |

The chunk size is set once at connection establishment and **does not change** if a peer's power mode transitions mid-connection. On the next reconnection, the new power mode determines the new chunk size.

**Concurrent transfers on L2CAP:** A single L2CAP channel per peer connection, with app-level round-robin interleaving (same as GATT mode). Each framed message carries a message ID for demuxing. Per-power-mode concurrent transfer limits still apply.

**Demuxing strategy:** On both GATT and L2CAP, the message ID for concurrent transfer demuxing lives **inside the encrypted payload** - receivers decrypt first, then demux by message ID. This ensures zero metadata leakage to **passive eavesdroppers**; they cannot correlate which chunks belong to the same transfer without decrypting the Noise XX session. Note: relay nodes terminate the hop-by-hop Noise XX session and can observe message IDs within their relay scope (see §5 Metadata Protection).

**Fallback and degradation:**
- If L2CAP channel setup fails (known reliability issues on some Android OEMs - Samsung, OnePlus): fall back to GATT for that connection. Mark peer as GATT-only for the session.
- If L2CAP channel drops mid-transfer: the receiver sends a `resume_request` (0x08) to resume from the last byte offset (see §3 Chunking & Reassembly). The `transportModeChanged` diagnostic event is emitted.
- Attempt L2CAP open up to **4 total attempts** (1 initial + 3 retries) with exponential backoff (200ms → 400ms → 800ms, base 200ms × 2^n) before marking the peer GATT-only. GATT-only designation is **permanent for the current session** - the library does not retry L2CAP for that peer until the app is restarted (in case a firmware update or OS change fixes the issue). This avoids periodic retry overhead on devices with fundamentally broken L2CAP stacks.
- L2CAP failure is **never fatal** - GATT is always available.

**L2CAP OEM capability probe:** On first connection to a new `manufacturer|model|SDK_INT` combination, the library attempts a single L2CAP channel open. Success → cached as “L2CAP-capable”. Failure → cached as “GATT-only” with a **30-day expiry** (firmware updates may fix the issue). Cache is persisted alongside the existing Android connection limit data (same `manufacturer|model|SDK_INT` key). `L2CAP_FALLBACK` diagnostic emitted on probe failure.

```mermaid
flowchart TD
    A["Noise XX handshake complete"] --> B["Exchange capability byte"]
    B --> C{"Both peers support L2CAP?\n(bit 0 = 1)"}
    C -- No --> D["Remain on GATT\ndata characteristics"]
    C -- Yes --> E["Peripheral publishes\ninsecure L2CAP channel"]
    E --> F["PSM exchanged in
Noise XX handshake payload"]
    F --> G["Central opens\nL2CAP channel to PSM"]
    G --> H{"L2CAP open\nsuccessful?"}
    H -- No --> I["Retry\n(4 total attempts,\nexp. backoff 200ms→400ms→800ms)"]
    I --> J{"All 4 attempts\nfailed?"}
    J -- Yes --> K["Mark peer GATT-only\n(permanent for session)"]
    J -- No --> G
    H -- Yes --> L["Data plane upgraded\nto L2CAP"]
    L --> M{"3 slow writes (>100ms)\nin 7s sliding window?"}
    M -- Yes --> N["Tear down L2CAP"]
    N --> O["Send resume_request\non GATT"]
    O --> P["Resume transfer on GATT\nfrom byte offset"]
    P --> Q["Mark peer GATT-only\n(until next connection)"]
    M -- No --> R["Continue L2CAP transfers"]
    R --> S{"L2CAP channel\ndrops mid-transfer?"}
    S -- Yes --> T["Send resume_request"]
    T --> U["Resume from byte offset\non GATT"]
    S -- No --> V["Continue"]
```

**MTU minimum:** Connections with effective payload < 100 bytes are rejected. Effective payload = `negotiated_MTU − 4` (3B ATT header + 1B type prefix).

**No pairing required:** Insecure L2CAP channels do not require BLE-level pairing. MeshLink's Noise XX hop-by-hop encryption secures the channel at the application layer.

**GATT write errors:** Retried with exponential backoff (3 attempts at 100ms, 200ms, 400ms). All retries exhausted → connection torn down + `SEND_FAILED` diagnostic.

**L2CAP encryption:** Each L2CAP framed message is an independent Noise XX encryption unit (matching GATT's per-write model). On L2CAP connection drop, partial frames are discarded; reconnection establishes fresh session keys. Nonce desync triggers immediate L2CAP teardown and GATT fallback. A nonce desync circuit breaker (3 desyncs in 5 min) demotes the peer to GATT-only for 30 minutes.

**BLE error mapping:** Platform-specific errors are mapped to 6 abstract categories in the `BleError` enum: `CONNECTION_FAILED`, `HANDSHAKE_FAILED`, `WRITE_FAILED`, `MTU_TOO_SMALL`, `DISCOVERY_TIMEOUT`, `SERVICE_NOT_FOUND`. Platform error codes are preserved in `DiagnosticEvent` payloads via `SEND_FAILED` or `MALFORMED_DATA` diagnostic codes.

### Wire Format: Custom Binary Protocol

> 📋 **Canonical reference:** [wire-format-spec.md](wire-format-spec.md) has the complete byte-level specification for all message types.

All message types use a **hand-specified binary format** - no protobuf, no schema language. Design rationale:

- **Mixed endianness:** Most multi-byte integer fields are unsigned little-endian (matching ARM-native byte order), but some fields use big-endian - notably the Noise XX Handshake Payload (`protocolVersion`, `l2capPsm`) and the Rotation Announcement `timestampMillis`. See [wire-format-spec.md § Endianness Summary](wire-format-spec.md#appendix-endianness-summary) for the authoritative per-field reference.
- **TLV extension areas** - five fixed-length message types (Keepalive, ChunkAck, Nack, ResumeRequest, DeliveryAck) include trailing TLV extensions for backward-compatible schema evolution. See [wire-format-spec.md § TLV Extension Area](wire-format-spec.md#tlv-extension-area).
- **No self-describing format** - parsers must know the protocol version to decode. Maximizes payload efficiency on bandwidth-constrained BLE.

**Safe parsing rules (mandatory):** All variable-length fields are validated before reading. Any validation failure → drop message + emit `MALFORMED_MESSAGE` diagnostic. See wire-format-spec.md for per-message validation requirements.

### Message ID Format

Message IDs are **128-bit random** identifiers (16 bytes) generated from the platform CSPRNG. With 128 bits of entropy, the birthday-bound collision probability is ~2-64 - negligible for any practical message volume. No counter or peer ID prefix is needed.

### Protocol Versioning & Advertisement Layout

Protocol version, mesh network hash, L2CAP PSM, and key hash are bit-packed into the BLE advertisement payload (16 bytes total). When the L2CAP PSM is nonzero, discovering peers can connect via L2CAP immediately without waiting for the Noise XX handshake's PSM exchange. See [wire-format-spec.md § BLE Advertisement Payload](wire-format-spec.md#ble-advertisement-payload-16-bytes) for the byte layout.

**Advertisement encoding:** The 16-byte payload is carried as a **second 128-bit service UUID** alongside the 32-bit advertisement UUID (`0x4d455348` = `"MESH"`). Both fit in a single 27-byte ad packet (flags 3B + 32-bit UUID 6B + 128-bit data UUID 18B). No scan response is used. On the receiver, the data UUID is decoded back to 16 bytes via `GattConstants.uuidToPayload()`. The 32-bit UUID is used for scan filtering; the 128-bit UUID carries the payload.

**Scan filter strategy (Android):** BLE scanning starts with **hardware UUID filters** (offloaded to the BLE chip firmware) for power efficiency. If the hardware filters fail to produce results while inbound GATT connections arrive from peers (evidence that peers are nearby but the firmware isn't matching their UUIDs), the scanner restarts with an empty filter list and applies **software UUID filtering** in the scan callback. This handles devices with broken firmware UUID matching (OnePlus 6, some Samsung models on Android 11) where 32-bit Bluetooth Base UUID filters don't match 128-bit UUIDs advertised by iOS peers. The fallback triggers only on evidence (buffered GATT writes from unscanned devices), never on a timer — so it never activates when the mesh starts with no peers nearby.

> **Unified peer ID:** The 12-byte key hash in the BLE advertisement is identical to the 12-byte wire protocol peer ID (first 12 bytes of SHA-256 of the X25519 public key). No dual-ID mapping is needed.

**Mesh network isolation:** The advertisement includes an **8-bit FNV-1a hash of the `appId`** string (FNV-1a 32-bit XOR-folded to 8 bits; ~1/256 false positive rate). Scanning peers skip connections to devices with non-matching mesh hashes, isolating different apps at the BLE scan level - before any GATT connection or handshake occurs. When `appId` is null, the hash is `0x00`, which matches all peers (backward compatible). As a second layer, inbound messages with a non-matching `appId` hash (8-byte truncated SHA-256) are silently dropped at the recipient.

**Version pre-check:** The 4-bit version field in byte 0 allows scanning peers to determine the remote protocol version *before* connecting. If a peer scans an advertisement with an unsupported major version, it skips the connection entirely. Version negotiation occurs during the Noise XX handshake (see §12).

**iOS background discoverability:** The advertisement carries the 32-bit service UUID (`0x4d455348`) as the primary service UUID AD structure, ensuring MeshLink peers remain discoverable regardless of iOS background state.

> **Scaling note:** In multi-app deployments (10+ apps at a festival), per-message processing cost scales with total mesh-wide message volume. Monitor `bufferUtilizationPercent` and consider tuning rate limits.

### Connection Strategy

Connections are managed with a **hybrid persistent + on-demand approach**:

- **Persistent connections** to the top-N neighbors ranked by the **connection priority score**, filling all available connection slots. The connection pool is a **single shared pool** for both inbound (peripheral) and outbound (central) connections. When the pool is full, inbound connection requests from new peers are rejected at the BLE level.
- **On-demand connections** when a message needs to reach a non-connected neighbor
- **No reserved slots** - persistent connections fill all slots. When an on-demand connection is needed and no slot is free, the **lowest-priority persistent connection is evicted immediately** to make room. The message in hand is more valuable than a speculative persistent connection.

**Connection eviction priority (highest priority = kept longest):**
1. **Active transfer** - NEVER evict a connection with an in-flight transfer (wait for `chunkInactivityTimeoutMillis`)
2. **Recent activity** - among idle connections, keep the most recently used (last message sent/received)
3. **Route cost tiebreak** - among connections with identical last-activity time, keep the lower route cost

Simple, predictable, no weighted scoring. Active transfers are fully protected; idle connections evict LRU-style. Evicted connections are **abandoned immediately** - the sender retries via SACK timeout or alternate route.

**L2CAP channel lifecycle:** When a GATT connection is established and both peers support L2CAP, the L2CAP channel is opened during the handshake phase and persists for the lifetime of the GATT connection. When a persistent connection is evicted, both the GATT and L2CAP channels are torn down. On-demand connections open an L2CAP channel if both peers support it, and tear down both channels when the on-demand session completes.

```mermaid
flowchart TD
    A(["🔌 New connection needed<br/>& no free slots"]) --> B{"Any idle connections<br/>(no active transfer)?"}
    B -->|No| C["All connections have active transfers<br/>- wait for chunkInactivityTimeoutMillis"]
    B -->|Yes| D["Sort idle connections by<br/>last activity (oldest first)"]
    D --> E{"Ties in last-activity<br/>timestamp?"}
    E -->|Yes| F["Tiebreak: evict higher<br/>route cost connection"]
    E -->|No| G["🔻 Evict least-recently-used<br/>idle connection<br/>(GATT + L2CAP torn down)"]
    F --> G
    G --> H(["✅ New connection established"])

    style A fill:#ffd,stroke:#333
    style G fill:#fcc,stroke:#333
    style H fill:#cfc,stroke:#333
```

### Connection Role Tie-Breaking

Since every device operates as both BLE central and peripheral, two devices discovering each other could both try to connect simultaneously - creating duplicate connections. A **deterministic tie-breaking rule** prevents this:

| Condition | Central (initiator) | Peripheral (waits) |
|-----------|---------------------|-------------------|
| Peer in lower power mode | Us | Peer |
| Peer in higher power mode | Peer | Us |
| Same power mode | Higher key hash | Lower key hash |

**Power-mode-aware role assignment:** The higher-power device acts as central (initiator), letting the lower-power device use peripheral slave latency to save energy. Both sides compute the same result from advertisement data - no coordination needed.

**Comparison method:** Key hashes are compared as unsigned byte arrays using **lexicographic (left-to-right) byte comparison**. The peer with the lexicographically higher 12-byte key hash acts as central. Both platforms must use identical comparison logic - a cross-platform golden test vector is included in Phase 0 conformance tests.

**Edge cases:**
- **Identical truncated key hashes:** Extremely unlikely (96-bit collision resistance). If it occurs, detected during Noise XX handshake and the second connection is torn down.
- **One side doesn't see the other's advertisement:** The device that sees the ad connects regardless of the tie-breaking rule. Duplicate connections are rejected at the GATT level.
- **On-demand connections** bypass tie-breaking - the sender initiates regardless. Tie-breaking only governs mutual-discovery races.

**Simultaneous connection race:** If both peers initiate a Noise XX handshake simultaneously, a deterministic tie-break resolves the collision: ephemeral public keys are compared as unsigned byte arrays, and the peer with the higher key stays as initiator. The losing peer drops its initiator state and creates a fresh responder handshake. Stale messages from the old initiator path (still in flight on the GATT client connection) fail `readMessage` and are silently dropped. The winning peer drives the handshake to completion.

### Payload Constraints

- **Maximum message size:** ~100KB (text content + profile photos)
- **BLE MTU reality:** Negotiated MTU is typically 244-512 bytes per write
- At 244 bytes/chunk, a 100KB payload requires **~410 chunks** for a direct (single-hop) transfer. Multi-hop routed transfers use more chunks due to the `routed_message` envelope overhead (52-172 bytes per chunk depending on visited list size — 52-byte fixed header plus 12 bytes per visited entry, up to `maxHops` entries).

### Chunking & Reassembly

> 📋 **Byte layouts:** See [wire-format-spec.md](wire-format-spec.md) for chunk and SACK header formats.

The library handles fragmentation transparently. Consuming apps send a message; the library chunks, transmits, and reassembles on the other side.

**Design details:**
- Each chunk carries a **sequence number** and **message ID**
- The **first chunk** (sequence number 0) additionally carries the **total chunk count** (2 bytes, little-endian, uint16). This allows the receiver to: (a) pre-allocate a reassembly buffer, (b) detect transfer completion vs. connection drop, and (c) report accurate progress to the consuming app. Subsequent chunks omit this field, saving 2 bytes per chunk.
- Receiver sends **selective ACKs (SACK)** - SACK uses a 64-bit bitmask covering up to 64 chunks beyond the base sequence (4× the max AIMD window of 16).
- **Progress callbacks** exposed to the consuming app (`onTransferProgress`)
- **Resumable transfers:** On connection drop, the receiver reports the **total bytes received** (byte offset) rather than a chunk sequence number. The sender resumes from that byte offset, chunked at whatever size the new connection negotiates. This enables seamless resume across transport mode changes - a transfer started on GATT (244-byte chunks) can resume on L2CAP (4096-byte chunks) or vice versa, since chunks are simply byte ranges of the E2E ciphertext. After N failed resume attempts, restart the full transfer. Resume vs. restart behavior is **configurable** by the library consumer.

**Encryption pipeline (order of operations):**
1. E2E encrypt the payload (Noise K one-shot - see §5)
2. Chunk the ciphertext into BLE-sized pieces
3. Transmit chunks within the hop-by-hop Noise XX transport session

Chunks are raw byte ranges of the E2E ciphertext - there is no per-chunk AEAD overhead. Integrity is verified once on full reassembly + decryption.

```mermaid
sequenceDiagram
    participant S as Sender
    participant R as Relay
    participant D as Recipient

    Note over S,D: Normal flow - cut-through forwarding with local buffering

    S->>R: Chunk 1 (Noise XX encrypted)
    R->>D: Chunk 1 (re-encrypted, Noise XX)
    Note right of R: Buffer chunk 1 locally

    S->>R: Chunk 2 (Noise XX encrypted)
    R->>D: Chunk 2 (re-encrypted, Noise XX)
    Note right of R: Buffer chunk 2 locally

    S->>R: Chunk 3 (Noise XX encrypted)
    R->>D: Chunk 3 (re-encrypted, Noise XX)
    Note right of R: Buffer chunk 3 locally

    D-->>R: SACK (chunks 1-3 received)
    R-->>S: SACK (chunks 1-3 received)

    Note over S,D: Failure scenario - Relay→Recipient link drops

    S->>R: Chunk 4 (Noise XX encrypted)
    Note right of R: Buffer chunk 4 locally
    R-xD: Chunk 4 - LINK DROPS

    Note over R,D: Relay detects disconnect

    R->>D: New Noise XX handshake (reconnect)
    D->>R: Handshake response

    Note right of R: Retransmit chunk 4 from local buffer
    R->>D: Chunk 4 (re-encrypted, new Noise XX)
    Note over S: No cascade back to Sender

    D-->>R: Final ACK (all chunks received)
    R-->>S: Final ACK (all chunks received)

    Note right of R: Evict buffer copies
```

Per-chunk ACKs for 410 chunks add ~2 seconds of radio overhead. SACK reduces this while enabling precise retransmission of only missing chunks. The SACK window **adapts to connection quality** via an AIMD congestion window (GATT mode only). The window controls how many chunks the sender may have in-flight (unacknowledged) at once:
- **Initial window:** 1 chunk
- **On 2 consecutive ACK timeouts** (retransmissions needed): halve the window (multiplicative decrease, minimum 1)
- **On 4 consecutive clean ACK rounds** (no retransmissions): increase window by 2 (additive increase)
- **On reconnect:** reset to initial window (1)
- **AIMD** (Chiu & Jain, 1989): additive increase / multiplicative decrease avoids oscillation in the interference-prone 2.4 GHz band.

```
// Congestion window AIMD pseudocode (GATT mode only)
var window = 1                    // chunks in-flight (unacked)
var consecutiveTimeouts = 0
var consecutiveCleanRounds = 0

fun onAckTimeout():
    consecutiveCleanRounds = 0
    consecutiveTimeouts++
    if consecutiveTimeouts >= 2:
        window = max(window / 2, 1)            // multiplicative decrease
        consecutiveTimeouts = 0

fun onCleanAckRound():
    consecutiveTimeouts = 0
    consecutiveCleanRounds++
    if consecutiveCleanRounds >= 4:
        window = window + 2                    // additive increase
        consecutiveCleanRounds = 0

fun onReconnect():
    window = 1
    consecutiveTimeouts = 0
    consecutiveCleanRounds = 0
```

> **Note:** `MeshLinkConfig.ackWindowMin` (default 2) and `ackWindowMax` (default 16) are reserved for future clamping of the AIMD window. The current `AimdController` does not enforce these bounds.

**Single-chunk messages:** Messages that fit in a single chunk still use the standard SACK format (chunk_ack with bitmask). No special fast-path - the uniform code path minimizes branching complexity for negligible overhead (27-byte SACK vs. a custom single-chunk ACK).

**L2CAP mode differences:** On L2CAP, chunk sizes increase to per-power-mode negotiated sizes (1024-8192 bytes), and L2CAP's credit-based flow control replaces SACK. See the GATT vs. L2CAP comparison table below for a full summary. App-level NACK with `bufferFull` still applies for concurrent transfer cap and buffer limits (see §4).

### Concurrent Transfers & Backpressure

Multiple chunked transfers can be in-flight simultaneously on a single BLE connection. **Interleaving strategy:** Simple round-robin - each active transfer sends one chunk per round. Fair and predictable. The 100KB max message size limits worst-case starvation to ~8 seconds at GATT rates (100KB / ~12KB/s). Weighted scheduling deferred to post-v1 if needed. Each chunk carries a `messageId`, so the receiver demuxes by message ID. The SACK window applies **per transfer** (GATT mode only).

**Per-power-mode concurrent transfer limits:**

| Power Mode | Max Concurrent Transfers |
|------------|------------------------|
| Performance | 8 |
| Balanced | 4 |
| PowerSaver | 1 |

(tracks BLE radio time + relay buffer memory: 8×100KB=800KB at Performance, 1×100KB at PowerSaver)

A peer NACKs with a `bufferFull` reason code when **either** limit is hit: concurrent transfer cap reached OR buffer memory full. The sender receives an explicit rejection and can retry later or try an alternate route.

```mermaid
sequenceDiagram
    participant S as Sender
    participant R as Receiver

    Note over S,R: 3 concurrent transfers (round-robin)

    rect rgb(230, 240, 255)
        Note right of S: Transfer A (100KB)
        S->>R: A chunk 1
    end

    rect rgb(255, 240, 230)
        Note right of S: Transfer B (30KB)
        S->>R: B chunk 1
    end

    rect rgb(230, 255, 230)
        Note right of S: Transfer C (10KB)
        S->>R: C chunk 1
    end

    Note over S,R: Round repeats until all complete

    R-->>S: SACK (per-transfer bitmask)
```

**Chunk inactivity timeout:** 30 seconds (configurable) - see §5 DoS Protection for details.

**Transport-mode summary:**

| Aspect | GATT Mode | L2CAP Mode |
|--------|-----------|------------|
| Chunk size | MTU-dependent (244-512 bytes) | 1024-8192 bytes (per power mode) |
| Flow control | App-level SACK (64-bit bitmask) | L2CAP credit-based (automatic) |
| Backpressure | NACK with `bufferFull` | L2CAP credits + NACK for app-level limits |
| Concurrent transfer limit | Per-power-mode (8/4/1) | Same limits apply |
| Throughput (100KB) | ~5-10 seconds | ~1-2 seconds |

### Expected Latency (Estimates)

Based on BLE physical characteristics (3-5ms per GATT write, ~50-200ms connection overhead, ~10ms Noise XX decrypt per hop):

| Scenario | Estimated Latency | Notes |
|----------|------------------|-------|
| 1KB direct (1 hop) | 50-200ms | Single GATT write + decrypt |
| 1KB routed (2 hops) | 200-500ms | 2× hop latency + relay decrypt/re-encrypt |
| 1KB routed (4 hops) | 500ms-2s | Cumulative hop latency; BLE variability dominates |
| 100KB direct (1 hop, GATT) | 4-8s | ~410 chunks × ~10-20ms per chunk + SACK rounds |
| 100KB direct (1 hop, L2CAP) | 1-3s | ~25 chunks at 4096 bytes; credit-based flow |
| 100KB routed (2 hops, GATT) | 8-20s | Cut-through helps; bottleneck is slowest link |
| 1KB routed (2 hops, PowerSaver) | 5-15s | Route available via Babel Updates; Hello-triggered discovery ~3s + handshake (8s) |

These are estimates based on BLE physical characteristics. Actual latency varies with RF conditions, device hardware, and mesh topology. PowerSaver mode adds latency due to longer scan/advertising intervals.

**PowerSaver mode warning:** When all peers are in PowerSaver mode, latency increases due to low scan duty cycles. For time-sensitive messaging, consider `customPowerMode` override or an app-level push notification fallback.

### Message Ordering Guarantees

BLE provides different ordering guarantees depending on the transport channel.
MeshLink's protocol layer (replay guards, sequence numbers, SACK) is designed
to handle reordering at any layer.

| Transport | Ordering Guarantee | MeshLink Handling |
|-----------|-------------------|-------------------|
| **GATT writes** | Per-connection FIFO. Each `writeCharacteristic` completes before the next is sent. Within a single GATT connection, messages arrive in send order. | Replay guards use monotonic counters that assume in-order delivery within a connection. Out-of-order delivery (e.g., after reconnection) is handled by the 64-entry sliding window in `ReplayGuard`. |
| **L2CAP CoC** | Stream-ordered. L2CAP Connection-Oriented Channels provide reliable, in-order byte stream delivery (similar to TCP). | Chunk sequence numbers and SACK bitmasks handle any L2CAP-level fragmentation. The credit-based flow control prevents sender overrun. |
| **Cross-hop (routed)** | No ordering guarantee. Messages routed through different relay peers may arrive out of order at the destination. | The `DedupSet` (100,000 entries) prevents duplicate delivery. Replay counters are per-sender, not per-hop. The reassembly buffer (`TransferEngine`) uses sequence numbers and SACK to reconstruct chunked messages regardless of chunk arrival order. |
| **After reconnection** | Counter gap. If a peer disconnects and reconnects (BLE address rotation, connection drop), the replay counter may jump. | The sliding window (`ReplayGuard.kt:22-35`) accepts any counter higher than `highestSeen`, and accepts counters within the 64-entry window below `highestSeen`. Counters older than the window are rejected. Persisted counters (`PersistedReplayGuard`) survive app restart. |

**Design decision:** MeshLink does not rely on transport-layer ordering for
correctness. All ordering-sensitive operations (replay rejection, chunk
reassembly, route sequence freshness) use application-layer sequence numbers
that are independent of the BLE transport.

### 3.1 Message Flow

#### Outbound Unicast

See [diagrams.md § Outbound Unicast Pipeline](diagrams.md#12-outbound-unicast-pipeline)
for the full send path flowchart (policy checks → Noise K seal → chunking →
routing → delivery ACK).

#### Inbound Unicast

See [diagrams.md § Inbound Unicast Pipeline](diagrams.md#13-inbound-unicast-pipeline)
for the full receive path flowchart (type dispatch → chunk reassembly →
Noise K unseal → app delivery).

#### Routed Message Forwarding

See [diagrams.md § Routed Message Forwarding](diagrams.md#14-routed-message-forwarding)
for the relay decision logic flowchart.

---

## 4. Mesh Routing

### Hybrid Architecture: Babel Routing (RFC 8966 adapted for BLE)

Neighbor discovery uses periodic Hello messages. Multi-hop routes are
propagated via Update messages with a **feasibility condition** that
guarantees loop-freedom at all times (D(B) < FD(A), per EIGRP/DUAL).
See [routing-protocol-analysis.md](routing-protocol-analysis.md)
for the full evaluation of 7 routing RFCs.

### Route Propagation Protocol

Routes are propagated via two wire message types on GATT connections:
- **Hello (0x03)**: Periodic neighbor liveness announcement carrying the sender's
  peer ID and sequence number.
- **Update (0x04)**: Route advertisement carrying destination, metric, sequence
  number, and the destination's 32-byte Ed25519 public key (key propagation).

**Hello → triggered Update flow:**
When a peer receives a Hello from a **new** neighbor (not yet in the presence
table), it responds with its full routing table as a batch of Update messages.
Hellos from known neighbors are treated as keepalives only - no Update flood.

**Feasibility condition (loop prevention):**
Each peer tracks a **feasibility distance** (FD) per destination - the minimum
metric it has ever advertised. An incoming Update is accepted only if:
- The Update's sequence number is strictly newer than the existing route, OR
- The Update's sequence number is the same AND `metric < FD`

This guarantees loop-freedom at all times (RFC 8966 §2.4, derived from EIGRP DUAL).

**Route retraction:**
When a destination becomes unreachable (neighbor lost, route expired), an
Update with `metric = 0xFFFF` (infinity) is sent to all neighbors. This
provides faster, more reliable convergence than explicit route error messages.

**Periodic full Update:**
Every 4× Hello interval, the peer bumps its local sequence number and sends
a full routing table dump to all neighbors. This is a safety net - triggered
Updates handle most topology changes in real time.

**On-demand fallback:**
If no proactive route exists when `send()` is called, a Hello is broadcast
to all neighbors, triggering Update responses that install routes. This
covers the initial cold-start case before periodic Updates have propagated.

See [diagrams.md § Babel Route Propagation](diagrams.md#9-babel-route-propagation) for the Hello/Update sequence diagram.

**Route cache with TTL:** Routes expire after `routeCacheTtlMillis` (default
300 seconds). Expired routes are lazily removed on lookup. The next send to
an expired destination triggers a fresh route discovery.

### RouteCoordinator

`RouteCoordinator` sends periodic Babel Hello messages (which double as
keepalive heartbeats) and periodic full routing table Updates.

Keepalive/Hello intervals vary by power mode - see §7 Power Management table.

### Hop Limits

- **Default max hops:** **10** (configurable)
- **Rationale:** At ≤10 hops, the mesh covers a wide area while keeping per-message relay traffic bounded; higher values increase reach but reduce reliability and increase latency.

### Routing Algorithm: Implementation Details

**Core operations in `RoutingEngine`:**

- `handleHello(sender, seqNo)` - processes an incoming Hello. If the sender
  is a new neighbor, responds with full routing table as Update messages.
- `handleUpdate(destination, metric, seqNo, publicKey)` - processes an
  incoming Update. Checks the feasibility condition and installs/updates
  the route if accepted. Registers the destination's public key.
- `buildRetraction(destination)` - creates an Update with `metric=0xFFFF`
  (unreachable) for broadcasting when a neighbor is lost.

**Route cache:** Routes are stored in a time-bounded cache (`routeCacheTtlMillis`,
default 300s). Expired entries are lazily evicted on the next lookup.

**Pending message queue:** When `send()` is called for a destination with no
cached route, the message is queued and a Hello is broadcast to all neighbors.
When an Update installs the needed route, all queued messages for that
destination are drained and sent.

### Route Metric: Composite Link Quality (ETX-Weighted)

Pure hop count is insufficient for BLE - a 2-hop route through strong links outperforms a 1-hop route through a flaky connection. MeshLink uses a **composite route metric** inspired by BATMAN's Transmit Quality (TQ) and Babel's Expected Transmission Count (ETX):

**Per-link cost formula:** `link_cost = RSSI_base_cost × loss_rate_multiplier × freshness_penalty + stability_penalty`

The three input signals and their concrete values:

1. **RSSI base cost** (linear formula - eliminates tier-boundary flapping):

   `base_cost = max(1, round((-RSSI - 50) / 5))`

   | RSSI | Base Cost | Notes |
   |------|-----------|-------|
   | -50 dBm | 1 | Excellent |
   | -60 dBm | 2 | Good |
   | -70 dBm | 4 | Fair |
   | -80 dBm | 6 | Weak |
   | -90 dBm | 8 | Marginal |

   Linear formula prevents 2× cost jumps at arbitrary tier boundaries (e.g., -74 dBm vs -76 dBm was cost 2 vs cost 4). The `routeCostChangeThreshold` (30%) still dampens minor fluctuations.

2. **Loss rate multiplier** (from Chunk ACK retransmission ratio on active Transfers): `1 + (loss_rate × 10)` - so 0% loss = ×1.0, 5% loss = ×1.5, 20% loss = ×3.0

3. **Stability penalty:** `max(0, 3 - consecutive_stable_intervals)` - new links start at +3, decays to 0 after 3 consecutive stable keepalive intervals (no GATT disconnects). Penalizes recently-flapping connections.

4. **Freshness penalty** (derived from last measurement age):
   - Last loss measurement within 2× `keepaliveIntervalMillis`: `freshness_penalty = 1.0` (proven quality)
   - Last loss measurement older than 2× `keepaliveIntervalMillis`: `freshness_penalty = 1.5` (unknown quality)
   - This biases routing toward links with recent, proven quality data. Idle links that haven't been tested recently appear 50% more expensive, preventing the routing table from favoring untested paths. Precedent: BATMAN-adv V probes idle links to feed estimation logic; Babel (RFC 8966 §3.5.2) decays idle links toward "unknown quality."

**Cost range:** ~1 (excellent/reliable/stable) to ~30 (marginal+loss+new). Typical operational range assumes ≤20% loss - links with higher loss are functionally unusable.

```mermaid
flowchart LR
    subgraph Inputs
        RSSI["RSSI Linear\nbase_cost = max(1,\nround((-RSSI - 50) / 5))"]
        Loss["Loss Rate\nMultiplier\n1 + (loss × 10)"]
        Fresh["Freshness\nPenalty\n1.0 if recent,\n1.5 if stale"]
        Stab["Stability\nPenalty\nmax(0, 3 - stable_intervals)"]
    end

    subgraph Calculation
        Mul["RSSI × Loss × Freshness"]
        Add["+ Stability Penalty"]
    end

    subgraph Output
        Cost["Link Cost\nRange: 1-30\n(typical)"]
    end

    RSSI --> Mul
    Loss --> Mul
    Fresh --> Mul
    Mul --> Add
    Stab --> Add
    Add --> Cost
```

**Route cost** = sum of per-link costs along the path. Update messages carry the **cumulative metric** from the destination. The route cache selects the route with the **lowest total cost** (not just lowest hop count) when multiple routes are available.

**Fallback:** If link quality data is unavailable (new Neighbor, no Transfers yet), cost defaults to 1.0 per hop (equivalent to hop count). Link quality improves route selection over time as data accumulates.

### Route Expiry & Failure Recovery

Routes expire after `routeCacheTtlMillis` (default 300s). Expired entries are
lazily removed on lookup; the next send triggers fresh route discovery. Route
cache TTL is not affected by power mode transitions.

Broken routes (detected via delivery timeout) are removed immediately. Route
retractions (`metric=0xFFFF`) propagate failure information to neighbors for
fast convergence.

### Multipath Routing (Backup Routes)

MeshLink maintains **up to 2 routes** per destination in the Routing Table:

| Route | Selection Criteria |
|-------|-------------------|
| **Primary** | Lowest route cost with highest sequence number (best path) |
| **Backup** | Second-lowest route cost, via a **different Next-Hop** than primary |

The backup route must use a different Next-Hop - two routes through the same Neighbor provide no redundancy if that Neighbor fails.

**Failover behavior:**
1. Primary route fails (GATT disconnect, delivery timeout) → instantly switch to backup
2. Promote backup to primary. **Backup routes are used regardless of age** - a stale backup is better than no route. If the backup points to a peer that has moved, the forwarding attempt fails fast (BLE connection timeout ~5s), and the message is buffered. Route cache TTL expiry cleans up truly stale entries.
3. Wait for the next route discovery to find a new backup
4. If no backup exists → buffer the message and wait for route discovery (up to buffer TTL)

**Best-effort multi-path:** MeshLink does NOT maintain explicit backup path state - backups are a natural consequence of the route cache, which may store alternative routes from Babel Updates via different neighbors. If neither primary nor backup succeeds, the message is buffered for TTL duration and a fresh route discovery is initiated. No proactive backup path probing or maintenance is performed.

**Interaction with route failure:** When a route is detected as broken (delivery timeout, GATT disconnect), the backup (if it exists and doesn't use the same failed link) becomes primary immediately. A fresh route discovery restores full route knowledge within `routeDiscoveryTimeoutMillis`.

**Routing table authority:** The route cache is the sole authority for next-hop selection, even when a direct GATT connection exists to the destination. The composite route cost already accounts for direct link quality - a poor direct link (Marginal RSSI, high loss) will have a higher cost than a relay path through strong links. Bypassing the route cache for direct connections would undermine the quality-aware routing that the route cache provides.

### Topology Change Handling

With Babel, topology changes are handled via triggered Updates and route
retractions:

| Event | Action |
|-------|--------|
| New Neighbor discovered (GATT + Noise XX complete) | Neighbor added to connection table. No route exchange needed - routes are discovered on demand when messages are sent. |
| Neighbor transitions to Gone (Presence Eviction) | All cached routes using that neighbor as next-hop are invalidated. Route retraction Updates sent to remaining neighbors. |
| Route failure (delivery timeout) | Cached route removed. Hello broadcast triggers Update-based rediscovery on next send attempt. |

**Low background routing traffic:** Babel generates periodic Hello messages
(~60 bytes per neighbor per Hello interval) and full routing table Updates
every 4× Hello interval. This is ~0.06% of BLE bandwidth - negligible.
Triggered Updates on topology changes provide fast convergence without
waiting for periodic intervals.

### Route Settling Time & Discovery Rate Limiting

**Discovery rate limiting:** To prevent discovery storms, a peer sends at most **one
Hello broadcast per destination per `routeDiscoveryTimeoutMillis` window**. If a
second send to the same destination arrives while discovery is already in
progress, the message is queued in the pending buffer and drained when the
route is installed via Update.

**Exceptions (immediate rediscovery):**
- **Route failure** (delivery timeout, GATT disconnect) - immediately invalidates
  the cached route and allows a fresh discovery on the next send attempt.

### Loop Prevention: Visited List

Each routed message carries a **Visited List** - the public key (or truncated hash) of every peer that has forwarded this message. A peer that sees itself in the visited list drops the message. **Relay processing sequence:** (1) receive message, (2) check visited list for own hash → if present, DROP (loop detected), (3) **add own hash** to visited list, (4) look up next-hop in routing table, (5) forward message with updated visited list. The relay adds its hash **before forwarding** - this ensures the next relay sees the current relay in the visited list, preventing loops via asymmetric return paths. The dedup set handles concurrent multipath copies arriving at the same relay simultaneously.

The visited list uses **12-byte peer IDs** (truncated SHA-256 of X25519 public key) rather than full 32-byte public keys. At 4 hops, this costs **48 bytes** (4 × 12 bytes). Collision risk at 96 bits (~248 birthday bound) is negligible for any practical mesh size. The hop counter provides a secondary backstop.

**Hash collision risk:** Truncated SHA-256 (96-bit) collision probability is ~N²/2⁹⁶, negligible for meshes ≤10,000 peers. A `LOOP_DETECTED` diagnostic is emitted when a message is dropped due to visited-list match.

**Origin peer Visited List:** When `visitedListEnabled` is true (the default), the origin sender includes its own peer ID in the visited list (`visited_count=1`). The first relay receives V=1 (origin), adds its own hash (V=2), and forwards. When `visitedListEnabled` is false, the visited list is empty and loop prevention relies solely on the hop counter and dedup set.

### Message Deduplication

Every peer maintains a **recently-seen message ID set**, bounded by both time and count:

- **Time bound:** entries older than `maxHops × bufferTtlMillis` are evicted (default: 150 min).
- **Count bound:** 100,000 entries (configurable via `dedupCapacity`). Memory: ~2.4 MB.
- On receiving any message, check if `messageId` is in the seen set. If seen → drop silently. If new → add and process normally.

**Implementation details:**
- **In-memory only** - on crash, recent messages may be redelivered; apps should deduplicate by messageId.
- **LRU eviction** - oldest entries evicted first regardless of sender.
- **Monotonic clock** - immune to NTP jumps, timezone changes, and user clock manipulation.
- **Serial processing** - DeliveryPipeline owns the dedup set and processes operations within its coroutine scope (zero contention).

> **Clock source rule:** All operational timers in the library use **monotonic clock**. The only exception: replay counter 30-day per-sender expiry uses wall-clock (requires calendar-scale duration; monotonic resets on reboot).

### Message Buffering (Store-and-Forward)

When the recipient is temporarily unreachable, mesh nodes buffer encrypted messages:

- **Who buffers:** Any peer in the mesh (messages are E2E encrypted - buffering peers cannot read content)
- **Default TTL:** 15 minutes (configurable by library consumer)
- **Per-peer independent TTL:** Each peer starts its own 15-minute countdown from the moment it receives the message. No shared clock is needed - TTL is purely local. This means a message can theoretically survive up to `maxHops × bufferTtlMillis` (default 150 minutes) across the full relay chain. **No wire-format TTL.** Per-peer buffer TTL + visited-list loop prevention + dedup window provide sufficient message lifetime bounds.
- **Buffer size:** Fixed default **1,048,576 bytes (1 MB)**, configurable via `bufferCapacity`. Covers 10× 100KB messages. No auto-adaptive sizing in v1 - avoids platform-specific memory queries and non-deterministic behavior.

**OOM handling:** If buffer allocation fails, emit `MEMORY_PRESSURE` diagnostic and retry with half the configured size (floor: 256KB).

**Low-memory response:** On OS memory warning, the library performs **tiered memory shedding**:
1. **Flush relay buffers** - evict all relay message buffers (own-outbound preserved). **Active cut-through relay transfers are exempt** - only their idle buffer copies (completed relays) are evicted. Relay senders will retry via SACK.
2. **Shrink dedup set** - evict oldest 50% of dedup entries. Risk: some recently-seen messages may be redelivered as duplicates (acceptable under memory pressure).
3. **Drop lowest-priority connections** - reduce active connections to 50% of current power mode limit, evicting idle connections LRU-style (active transfers evicted last). Active cut-through transfers that were exempt from tier 1 ARE evicted at this tier - a **NACK (`chunk_ack` with bitmask=0)** is sent to the sender so they retry immediately instead of waiting for `chunkInactivityTimeoutMillis`.

Each tier is triggered only if the previous tier was insufficient. A `memoryPressure` diagnostic event is emitted at each tier.

**Engine state is NOT shed under memory pressure.** Routing cache and peer table are naturally bounded by TTL and BLE range. Buffer and dedup set provide far more relief.

- **Buffer eviction policy** (when buffer is full, applied in tier order):

  | Eviction Tier | Description | Order within tier |
  |---------------|-------------|-------------------|
  | Tier 1 | Messages with no known route | Lowest priority first, then lowest remaining TTL, then FIFO tiebreaker |
  | Tier 2 | Relay traffic with known routes | Lowest priority first, then lowest remaining TTL, then FIFO tiebreaker |
  | Tier 3 | Own outbound messages | Lowest priority first, then lowest remaining TTL, then FIFO tiebreaker |

  Within each tier, messages are sorted **priority ascending** (low before normal before high), then **TTL remaining ascending**. **Relay cap overflow:** When relay traffic hits 75%, new relay messages evict the lowest-value existing relay message.

```mermaid
flowchart TD
    A["Buffer full -\nnew message arrives"] --> B["Check buffer\npool allocation"]
    B --> C{"Is message\nrelay traffic?"}
    C -- Yes --> D{"Relay buffer\nat 75% cap?"}
    D -- Yes --> E["Evict lowest-value relay message\n(priority↑, then TTL↑)"]
    E --> F["Add to relay buffer"]
    D -- No --> F
    C -- No --> G["Add to own-outbound\n(25% reservation)"]
    F --> H["Eviction tier order\n(when buffer still full)"]
    G --> H
    H --> I["Tier 1: No-route messages\n(unknown peer)"]
    I --> I1["Sort: priority ascending,\nthen TTL ascending"]
    I1 --> J["Tier 2: Relay messages\nwith known routes"]
    J --> J1["Sort: priority ascending,\nthen TTL ascending"]
    J1 --> K["Tier 3: Own outbound\n(only if exceeds 25%)"]
    K --> K1["Sort: priority ascending,\nthen TTL ascending"]
    K1 --> L["Evict from lowest\ntier first"]
```

- The `bufferTtlMillis` is a maximum, not a guarantee - early eviction under pressure is expected.

**Relay buffer accounting:** The buffer pool is **shared** for own-outbound and relay traffic, with a **75% relay cap** (soft - relay can use full pool when no own-outbound messages are queued). The remaining **25% is reserved** for the device's own outbound messages.

**Buffer eviction policy:** Messages evicted by **priority ascending** (lowest first), then **remaining TTL ascending** (closest to expiry first), then **FIFO** (oldest arrival first). Sort key: `(priority ASC, remaining_ttl_ms ASC, arrival_time ASC)`. Eviction is applied in tier order: Tier 1 (no-route messages), Tier 2 (relay messages with routes), Tier 3 (own outbound). When relay traffic hits 75%, new relay messages evict the lowest-value existing relay message.

### Relay Forwarding Model: Cut-Through with Local Buffer

Relay nodes use **cut-through forwarding** - chunks are forwarded to the next hop as they arrive, without waiting for full message reassembly. This minimizes latency (pipeline effect) and is the primary forwarding mode.

**Local buffer for reliability:** While forwarding, the relay **keeps a copy** of all forwarded chunks in its buffer. If the next-hop BLE connection drops mid-transfer:
1. The relay reconnects to the next hop (with a fresh Noise XX handshake)
2. The relay retransmits chunks from its local buffer - **no cascading restart** back to the original sender
3. The buffer copy is evicted once the next hop ACKs the final chunk (transfer complete) or when the buffer TTL expires

**Why cut-through with buffer:** Memory: 100KB × max 16 connections = 1.6MB worst-case. Typical occupancy is much lower (most transfers complete without retry).

**Relay buffer copy eviction:** Evicted at the **chunk inactivity timeout (30s)** or on receiving the **final chunk ACK** from the next-hop - whichever comes first. Relay buffer copies count toward the 75% relay cap in the main buffer pool.

**Battery death mid-transfer:** If a receiving device dies during a multi-chunk transfer, the sender times out (30s chunk inactivity) and retries. No duplicate delivery occurs since the original transfer never completed.

**Hop-by-hop re-encryption:** Each chunk arriving at a relay is encrypted under the inbound Noise XX session. The relay decrypts it (revealing the E2E ciphertext bytes, NOT the plaintext) and re-encrypts under the outbound Noise XX session before forwarding. This is a per-chunk operation but involves only symmetric crypto (ChaCha20-Poly1305), which is fast.

---

## 5. Security

### Two-Layer Encryption Architecture

MeshLink uses two distinct encryption layers to secure messages over multi-hop routes:

| Layer | Scheme | Purpose | Scope |
|-------|--------|---------|-------|
| **End-to-end (E2E)** | Noise K–inspired (`DH(e,rs) + HKDF + ChaCha20-Poly1305`) | Encrypt payload so only the final recipient can read it; authenticates sender via session secret | Sender → Recipient |
| **Hop-by-hop** | Noise XX (`Noise_XX_25519_ChaChaPoly_SHA256`) | Encrypt transport between adjacent peers | Peer → Adjacent Peer |

### E2E Layer: Noise K–Inspired (One-Shot, 0-RTT, Session-Authenticated)

The sender knows the recipient's static Curve25519 public key (exchanged during discovery/handshake). Using a **Noise K–inspired one-pass scheme**, the sender:
1. Generates an ephemeral Curve25519 keypair (`e`)
2. Computes DH(e, rs) where `rs` = recipient's static Curve25519 key
3. If a **session secret** exists for this recipient (from the Noise XX handshake), it is concatenated with the DH output before key derivation — this binds the message to the mutually-authenticated session and provides sender authentication
4. Derives a symmetric key via HKDF-SHA-256 with info string `"NoiseK-seal"`
5. Encrypts the payload with ChaCha20-Poly1305 using the derived key (AAD = ephemeral public key)
6. Output: `ephemeral_pubkey(32 bytes) + ciphertext(N + 16 bytes AEAD tag)`

**Preconditions:** Sender has the recipient's X25519 public key (from the peer table, populated during Noise XX handshake). Recipient has established a Noise XX session with the sender (providing the shared session secret). Messages to unknown peers fail at send time with `recipientKeyUnknown`.

The recipient decrypts by: computing DH(own_static_priv, ephemeral_pub), concatenating the session secret (if available), deriving the same symmetric key, and decrypting. If no session secret is available, the recipient falls back to DH-only decryption (no sender authentication in this mode).

**Deviation from standard Noise K:** Standard Noise K includes `DH(s, rs)` (sender's static key × recipient's static key) for built-in sender authentication. This implementation omits the `DH(s, rs)` step and instead achieves sender authentication through session secret mixing from the Noise XX handshake. The practical effect is equivalent for MeshLink's use case: E2E messages are only sent after a mutually-authenticated Noise XX session exists, so the session secret reliably binds sender identity to the sealed payload. Without a session secret (edge case: session lost, key rotation in progress), confidentiality is preserved but sender authentication is not available — the recipient cannot verify who sealed the message.

**Properties:**
- **Confidentiality:** Recipient-only decryption
- **Sender authentication:** Via session secret mixing from Noise XX handshake (not available without an active session)
- **Sender forward secrecy:** Ephemeral key per message
- **Recipient forward secrecy:** Session-key mixing - after Noise XX handshake, a 32-byte session secret (derived from the shared chaining key) is mixed into the per-message HKDF key derivation. Session secrets are memory-only; deleted on restart. Compromising the static key without the session secret cannot decrypt past messages from that session.
- **No server/prekey distribution needed**
- **Prerequisite:** A Noise XX session with the recipient must exist for sender authentication; without it, only confidentiality is provided

**Edge case - message before route discovery:** Messages to recipients who lack the sender's public key are dropped (not buffered - buffering unverifiable messages is an attack vector). The sender's retry mechanism handles recovery; route discovery and handshake propagate keys before retry timeout.

**Ed25519 and X25519 keys:** The two keypairs are generated independently (not derived from each other). The X25519 key is used for Noise K and Noise XX; the Ed25519 key is used for broadcast signing and delivery ACK authentication. Invalid public keys from peers are rejected during TOFU verification.

**Sealed payload layout:** See [diagrams.md § Wire Format - Routed Message](diagrams.md#2-wire-format--routed-message-noise-k-sealed-payload) for the byte layout.

The sender's identity is authenticated through the session secret mixed into key derivation — not through an explicit public key or signature in the payload.

**Recipient verification:** Decryption with the correct session secret succeeds only if both parties share the same Noise XX session. Without session secret, decryption succeeds for any sender who knows the recipient's public key (confidentiality-only mode).

**Note on broadcasts:** Broadcast messages do NOT use Noise K. They are **Ed25519-signed but unencrypted** (see §6).

The encryption pipeline is: compress → E2E encrypt (Noise K) → chunk → hop-by-hop encrypt (Noise XX) → BLE transmit. Relays decrypt/re-encrypt the hop-by-hop layer only (E2E ciphertext is opaque). See [diagrams.md § Multi-Hop Routed Message Flow](diagrams.md#4-multi-hop-routed-message-flow) for the full sequence diagram.

**Payload compression:** When `compressionEnabled = true` (default), payloads are compressed with raw DEFLATE (RFC 1951) **before** E2E encryption (compress-then-encrypt). The 1-byte envelope prefix (`0x00` uncompressed, `0x01` + size + DEFLATE data) is transparent to relays - it sits inside the E2E ciphertext. See [compression-analysis.md](compression-analysis.md) for algorithm selection rationale and [wire-format-spec.md § Compression Envelope](wire-format-spec.md#compression-envelope-inside-encrypted-payload) for the binary layout.

### Hop-by-Hop Layer: Noise XX

Uses `Noise_XX_25519_ChaChaPoly_SHA256` for mutual authentication with session-level forward secrecy between adjacent nodes.

**Hash function choice:** SHA-256: hardware-accelerated on all modern ARM64 devices via ARM Crypto Extensions (2-5 GB/s), natively available on all target platforms (Java JCA, Android, iOS CryptoKit), and provides equivalent security at 128-bit truncation for identifier purposes. No third-party crypto library required.

Each BLE GATT connection between two mesh nodes follows a strict **connection establishment sequence** before the link is usable:

1. **BLE connect** - OS-level GATT connection (`connectionTimeout`, default 10s)
2. **MTU negotiation** — request maximum MTU; reject if effective MTU < 100 bytes
3. **GATT service discovery** — `discoverServices()` → `discoverCharacteristics()` (10s timeout; failure → disconnect). If the MeshLink service UUID is not found among discovered services → disconnect.
4. **Noise XX handshake** - mutual authentication + key exchange (`handshakeTimeout`, default 8s)

**Total budget:** 28 seconds maximum from scan to encrypted session. Each step must complete before the next begins. Failure at any step → disconnect + appropriate diagnostic event. No partial-step retry - reconnection occurs via normal BLE discovery.

After the Noise XX handshake completes, all data flowing over that connection (chunks, control messages, forwarded envelopes) is encrypted with the resulting session transport keys.

Noise XX provides mutual authentication, session-level forward secrecy, and simplicity with no server required. Battle-tested in WireGuard and Lightning Network. See [Appendix A](#appendix-a-decision-records) for alternatives evaluated.

**Noise XX handshake payload sequencing:** Each side exchanges version, capability, and L2CAP PSM within the encrypted handshake messages:

| Message | Direction | Encrypted? | Payload |
|---------|-----------|------------|---------|
| Message 1 (`→ e`) | Initiator → Responder | No | Ephemeral key only (no payload) |
| Message 2 (`← e, ee, s, es`) | Responder → Initiator | Yes (responder authenticated) | `version(2) + capability(1) + l2cap_psm(2)` = 5 bytes |
| Message 3 (`→ s, se`) | Initiator → Responder | Yes (both authenticated) | `version(2) + capability(1) + l2cap_psm(2)` = 5 bytes |

Both payloads are encrypted. Field encoding: `version` = uint16 **BE** (big-endian, major×256 + minor), `capability` = 1 byte (bit 0 = L2CAP, bits 1-7 reserved; unknown bits silently ignored per §12 Protocol Governance & Versioning), `l2cap_psm` = uint16 **BE** (`0x0000` = no L2CAP support). See [wire-format-spec.md § Noise XX Handshake Payload](wire-format-spec.md#noise-xx-handshake-payload-5-bytes) for the authoritative byte layout. **Forward-compatible payload extension:** Receivers MUST accept payloads ≥5 bytes and silently ignore any trailing bytes beyond the first 5. This allows minor versions to append new fields (e.g., max-chunk-size hint) without a major version bump. After Message 3, both peers know each other's protocol version, L2CAP capability, and PSM. Version negotiation rules (§12 Protocol Governance & Versioning) apply to the exchanged versions. If version negotiation fails (gap > 1 major version), the connection is torn down immediately.

**Extension model:** Capability bits (8 flags in the capability byte) are the sole mechanism for feature negotiation. Both peers AND their capability bytes; features requiring unsupported bits are disabled for that session. No TLV encoding - the 8-bit capability field provides sufficient feature flags for v1-v3. Capability byte exhaustion (all 8 bits used) is addressed at the next major version bump.

**Payload framing:** The Noise framework delivers handshake payloads as discrete `ByteArray` blobs - they are length-delimited by the Noise protocol itself. There is no risk of trailing bytes polluting the BLE read buffer. Receivers read the first 5 bytes `{version, capability, PSM}` and silently discard any trailing bytes in the same blob.

See [diagrams.md § Noise XX Handshake](diagrams.md#5-noise-xx-handshake) for the full 3-message sequence diagram.

**Noise XX failure recovery:** If the handshake fails mid-way (partial bytes exchanged, invalid message, or `handshakeTimeout` expires after 8 seconds): discard all Noise state for that session, disconnect the GATT connection, and let normal BLE discovery re-establish contact. No immediate retry — the next connection attempt occurs when BLE scanning re-discovers the peer's advertisement. This avoids handshake storms when a peer is temporarily misbehaving. 8s tolerates real-world BLE 2.4 GHz congestion where GATT write latency can spike to 500ms–2s under WiFi interference. **Per-message failure behavior:** Message 1 invalid/corrupt → responder silently disconnects (no Noise state created). Message 2 invalid → initiator discards Noise state + disconnects + emits `HANDSHAKE_EVENT` diagnostic. Message 3 invalid → responder discards Noise state + disconnects + emits `HANDSHAKE_EVENT`. In all cases, the peer is NOT blocklisted — the next BLE discovery triggers a fresh handshake attempt.

### Replay Protection

A malicious relay could record and replay a `RoutedMessage` envelope. To prevent this, the `routed_message` envelope includes a **replay counter** (uint64, little-endian) per sender in cleartext (see §3 wire format). The recipient maintains a **64-counter sliding window** per sender (DTLS-style, per RFC 6347 §4.1.2.6): track the highest-seen counter N and a 64-bit bitmap for counters [N-63, N]. Accept any counter in this range whose bit is unset. Reject counters < N-63 as too old, or any counter whose bit is already set as replayed. This tolerates message reordering from multi-path routing (gap typically 1-3 messages) while maintaining replay protection. The replay counter store is **global across all connections**, keyed by the sender's Ed25519 public key (not by connection). This prevents cross-connection replay attacks - if the same sender connects via two different relay paths, the same counter window applies. Cost: 16 bytes per sender in the peer table (8 bytes highest counter + 8 bytes bitmap).

```mermaid
flowchart LR
    subgraph Window["Sliding Window (64 bits)"]
        direction LR
        Old["Counters < N-63\n❌ Rejected (too old)"] ~~~ Bitmap["Counters N-63 .. N\nBitmap tracks seen\n✅ Accept if bit unset\n❌ Reject if bit set"] ~~~ New["Counter > N\n✅ Accept + advance N"]
    end

    Msg["Incoming\nmessage"] --> Check{"Counter\nvalue?"}
    Check -->|"< N-63"| Old
    Check -->|"N-63 .. N"| Bitmap
    Check -->|"> N"| New
```

**Persistence requirement:** Replay counter persistence uses an **asymmetric strategy** optimized for the different risk profiles of outbound vs. inbound counters:

- **Outbound (sender's) counter - pre-increment persist:** The counter is written to platform secure storage (EncryptedSharedPreferences / Keychain) **before** the message is sent. Sequence: `persist(counter+1) → increment in memory → send`. If the process crashes after persist but before send, the counter jumps by 1 (the receiver's sliding window tolerates gaps). If the process crashes before persist, the counter is unchanged and the message was never sent. This eliminates any replay vulnerability window. Cost: 1 synchronous write per outbound message (~1-5ms on mobile, negligible relative to BLE latency).

- **Inbound (per-sender highest-seen) counter - immediate persist on high-water-mark advance:** The per-sender highest-seen counter is persisted to secure storage **immediately** whenever the high-water mark advances (a new counter exceeds the previous `highestSeen`). This eliminates the replay vulnerability window that a periodic-persist strategy would have. After restart, the sliding-window bitmask is set to all-ones (conservative: only counters strictly above the persisted `highestSeen` are accepted). Defense-in-depth: the dedup set provides backup duplicate detection.

This creates **defense-in-depth**: replay counter (primary) + dedup set (backup). Both must fail simultaneously for a duplicate to reach the consuming app after a crash.

**Timing side-channel analysis:** All cryptographic operations use platform constant-time implementations (Java JCA, iOS CryptoKit). The pure Kotlin Ed25519/X25519 fallback uses constant-time field arithmetic. BLE transport jitter (~5ms) makes sub-microsecond timing attacks impractical.

**Physical tamper resistance:** Physical device compromise is outside the threat model. Apps requiring tamper resistance should use hardware-backed keystores (Android StrongBox, iOS Secure Enclave).

**Counter store eviction policy:** Per-sender replay counter store: **1,000 entries** (LRU) with **30-day** inactivity threshold. Memory: 16 bytes × 1,000 = 16 KB (negligible).

### Denial-of-Service Protection

A malicious peer in BLE range could flood the mesh with fake messages, exhausting dedup sets and buffers on honest peers. MeshLink mitigates this with two mechanisms:

**Per-sender-per-neighbor rate limiting:**

| Aspect | Detail |
|--------|--------|
| Limit | 20 messages/min per originating sender, per neighbor (`senderNeighborLimitPerMin`) |
| Window | Monotonic-clock 60-second sliding window |
| Enforcement | At the **relay** (earliest forwarding point), not final destination |
| Scope | **User-level messages** only (routed_message + broadcast) |
| Exempt | Route control (Hello, Update, keepalive), chunk_ack, delivery_ack, handshake (control-plane) |
| Counting | Per logical message (complete payload), not per chunk - keyed on first-seen `messageId` |
| Overflow | NACK + `rateLimitHit(peer, sender)` diagnostic (once per sender per 60s window) |

Rationale: 20/min = 4× typical app messaging rate (~5 msg/min). At 50 senders × 20 msg/min = ~17 msg/s - well within mesh capacity. An attacker must generate new device keys (expensive) to exceed the per-sender limit. The rate limit is keyed on `(neighbor, sender)` - a flood from one sender 2 hops away does not consume the relay neighbor's quota for other senders.

**High-frequency apps (IoT sensors):** Apps sending >20 messages/min should increase `senderNeighborLimitPerMin` accordingly.

**Chunk inactivity timeout:** If no new chunk is received for an in-progress transfer within **30 seconds** (configurable), the incomplete transfer is dropped and the reassembly buffer is freed. **Timer semantics:** The 30-second timer **resets on each received chunk** (last-chunk, not first-chunk). This means slow but progressing transfers stay alive - only truly stalled transfers time out. Each relay in a multi-hop path runs its **own independent** 30-second timer for the transfer segment it's processing. The timeout is measured on the **receiver side** for both GATT and L2CAP, even if the sender's L2CAP credits are temporarily exhausted. This prevents chunk flooding attacks where a sender starts transfers it never intends to complete.

**Per-neighbor aggregate rate limit:** In addition to per-sender limits, each peer caps **total incoming user-level messages from any single neighbor** at `neighborAggregateLimitPerMin` (default: **100 messages/min**, configurable). Applied after per-sender limits. Excess messages dropped with `RATE_LIMIT_HIT` diagnostic. Control-plane messages are exempt.

**Per-sender inbound rate limit (destination):** The **final destination** also enforces a per-sender rate limit of `inboundRateLimitPerSenderPerMin` (default: **30 messages/min**, configurable; `0` = disabled). This is separate from the per-sender-per-neighbor relay limit — it applies at the receiving endpoint regardless of which neighbor delivered the message. When the limit is exceeded, the message is dropped with a `RATE_LIMIT_HIT` diagnostic.

**NACK rate limiting:** To prevent amplification attacks (attacker floods with many fake sender IDs, causing the peer to emit a NACK for each), outgoing NACKs are rate-limited to **10 per second per neighbor**. NACKs beyond this threshold are silently dropped - the attacker receives no feedback, limiting the attack's effectiveness.

**Residual risk:** A coordinated attack from multiple BLE devices could still overwhelm a peer. BLE's proximity requirement (~30m range) limits the practical attack surface.

### Sybil Attack Mitigation

An attacker with physical access to multiple devices can generate many valid Ed25519 identities and flood the mesh with Sybil peers. MeshLink mitigates this with two mechanisms:

**Handshake rate limiting:** New Noise XX handshakes are rate-limited to **1 per second per BLE MAC address range**. This forces Sybil devices to spend real time establishing connections. TOFU-pinned peers (already trusted) are exempt from the rate limit - only initial handshakes with unknown peers are throttled. Configurable via `handshakeRateLimitPerSec`.

**Per-neighbor routing table cap:** Routes learned through any single neighbor are capped at 30% of the routing table (see §4 Routing Algorithm). This prevents a Sybil cluster from dominating path selection by flooding routes through a single relay.

### Routing Manipulation Mitigation

Babel route signing prevents key forgery in Update messages but does not prevent relay nodes from manipulating mutable routing fields (metric inflation, Update suppression). MeshLink mitigates routing manipulation via a **hybrid reputation system**:

**Relay reputation (implemented):** Each peer maintains **local-only** per-relay failure and success counters, tracked via `RoutingEngine.recordNextHopFailure()` / `recordNextHopSuccess()`. When `resolveNextHop()` selects a route, it skips relays whose failure rate exceeds 50% with 10+ delivery samples, preferring alternative routes via different next-hops. If all candidate relays are disreputable, the lowest-cost route is used as a fallback. Reputation scores are never shared — this prevents reputation poisoning attacks where a malicious peer broadcasts false scores to isolate a legitimate relay.

**Routing accountability:** Local-only reputation tracking per relay based on delivery success rates (SACK completion, delivery ACK receipt). No per-hop signed ACKs in v1 - the BLE proximity requirement limits attack surface. Post-v1: signed forwarding ACKs for adversarial environments.

### Identity

**Decision:** Two independent static keypairs generated on first launch: an **X25519 keypair** for Noise protocol encryption (key agreement) and an **Ed25519 keypair** for broadcast signing and delivery ACK authentication. The **peer ID** is the first 12 bytes of SHA-256 of the X25519 public key. Both keypairs are persisted to platform secure storage and rotated together via `rotateIdentity()`.

> **Architectural note:** The original design specified a single Ed25519 identity key with the X25519 key derived via the standard birational map (Ed25519 → X25519). The current implementation generates them independently. This simplifies the crypto provider interface (no conversion function needed) but means the two keys are not cryptographically bound. Both approaches are secure for MeshLink’s use case.

- No usernames, no registration, no central authority
- **No multi-device support** - one key lives on one device, period
- **Key loss = identity loss** - if the user loses their device, they become a new identity on the network. No recovery mechanism.
- Private key stored in platform secure storage:
  - **Android:** `EncryptedSharedPreferences` (backed by Android Keystore master key). Note: Android Keystore does not natively support X25519 key agreement - the raw Curve25519 key bytes are generated by the Noise library and stored encrypted.
  - **iOS:** Keychain Services

**Crypto initialization:** On `start()`, the library validates that a `CryptoProvider` is available (required when `requireEncryption = true`, the default). If no provider is supplied, `start()` returns `Result.failure(IllegalStateException)` and the state transitions to `TERMINAL`.

**Key storage failure recovery:** If platform secure storage fails (corrupted, permission denied, quota exceeded) during identity key store (first launch) or load (restart):
1. Retry the storage operation **3 times** with 100ms delay between attempts
2. If all retries fail: emit `fatalError(retryable: true)` - the consuming app can call `start()` again after the user frees storage or resolves permissions
3. **Never silently regenerate identity** - identity loss must be explicit and visible to the consuming app. Silent regeneration would break TOFU trust for all existing peers.

**Exception classification for retries:**
- **IOException** (disk full, filesystem corruption) → retry up to 3× with exponential backoff (100ms, 500ms, 2s)
- **SecurityException / KeyStoreException** (permission denied, hardware keystore locked) → immediate failure, no retry
- After all retries exhaust → `Result.failure(IllegalStateException)` propagated to caller via `start()` or `rotateIdentity()`. The old key remains valid if rotation fails (no data loss).

**Key Rotation:**
```kotlin
meshLink.rotateIdentity()  // generates new Ed25519 keypair, broadcasts rotation announcement
```
- Generates new X25519 and Ed25519 keypairs independently
- Signs a **rotation announcement** with the OLD private key: `{oldPubKey, newPubKey, timestamp, signature}`
- **Rotation sequence (strict ordering):**
  1. Broadcast the rotation announcement to all connected neighbors
  2. Wait for local neighbor delivery (write-without-response on Control Characteristic)
  3. **Accept messages encrypted with old key** until all old-key Noise XX sessions are torn down (event-driven, not time-based)
  4. Tear down all active Noise XX sessions using the old key
  5. Securely erase the old private key from memory (never persisted post-rotation)
  6. Re-establish Noise XX sessions with connected neighbors using the new key
- Peers in `softRepin` mode automatically accept the new key
- Peers in `strict` mode fire `onKeyChanged(peer, oldKey, newKey)` - the consuming app must call `repinKey(peerIdHex)` to accept the new key
- **Warning:** Peers not reachable during rotation will reject future messages until they receive the announcement (via broadcast or direct contact). Undecryptable messages are **dropped** - the sender retries after the announcement propagates the new key.
- **In-flight message impact:** Relays are unaffected (forward opaquely). Only the **destination** is affected if it hasn't received the rotation announcement → Noise K unseal fails → message dropped. The sender's retry mechanism (`bufferTtlMillis`=15min default) exceeds announcement propagation (~10-30s), so recovery is automatic.
- **No post-rotation send hold** - the ~30s drop window is acceptable for this rare, user-initiated operation.
- **Old-key session teardown:** After broadcasting the rotation announcement, old-key Noise XX sessions are kept alive for active transfers. Hard timeout: **75 seconds**. After the hard timeout, all remaining old-key sessions are forcibly closed regardless of transfer state - in-flight transfers are terminated (senders retry with new key via SACK resume). The rotating peer initiates teardown. Old key is erased only after all old-key sessions are closed. **Grace period interaction:** Key rotation old-key session grace (75s) is independent from connection eviction grace (30s). If a power mode downgrade occurs during key rotation, connections with old-key sessions receive the **longer** of the two grace periods to avoid cascade failures. Specifically: eviction grace = `max(evictionGracePeriodMillis, remaining_rotation_grace)`.

**`rotateIdentity()` API:**
```kotlin
fun rotateIdentity(): Result<Unit>
```
See the rotation sequence above for the full behavior. Returns `Result.success(Unit)` once the announcement is broadcast. Failure: `IllegalStateException` if crypto is not enabled or not in `running` state.

**Rotation announcement wire format:** See [wire-format-spec.md § Rotation Announcement](wire-format-spec.md#0x02--rotation-announcement) for the 201-byte byte layout. The 136-byte signable payload includes old/new keys (4 × 32 bytes) and a timestamp (8 bytes), signed with an Ed25519 signature by the old key.

**Concurrent sends during rotation:** `rotateIdentity()` takes effect immediately — it does NOT wait for in-flight transfers. Messages currently being sent use the old key; recipients accept both keys during the 75-second grace period.

**TOFU interaction with rotation:** When a peer receives a rotation announcement signed by a pinned key, the new key is auto-accepted in **both** `strict` and `softRepin` modes (signed rotations are trusted transitions, not compromise indicators). `onKeyChanged` callback fires in both modes.

**v1 scope:** Single-device identity. Each device has its own keypair. Multi-device identity sync is deferred to post-v1.

### Trust Model: Trust-on-First-Discover (TOFU)

When a device first discovers a peer's public key in the mesh, it **pins that key** - associating it with the peer identity. This is analogous to SSH's `known_hosts` model. Key pins are **persisted to platform secure storage** (Keychain on iOS, EncryptedSharedPreferences on Android) so they survive app restarts - without persistence, TOFU would reset on every relaunch, defeating its purpose.

**TOFU pinning trigger:** Key pinning occurs **only after a successful Noise XX handshake** - NOT on route discovery. Public keys learned via Babel Updates are treated as **routing candidates** (used for route selection and address resolution) but are NOT trusted for TOFU pinning until mutual authentication via Noise XX confirms the peer actually holds the corresponding private key. This prevents a malicious relay from racing to inject a forged key via route discovery before the legitimate peer's announcement arrives. Once a key is pinned via handshake, subsequent announcements for that peer are validated against the pinned key.

- **`softRepin` mode:** If a previously-pinned peer appears with a different public key (e.g., user reinstalled the app), the new key is silently accepted and re-pinned. The `onKeyChanged(peer, oldKey, newKey)` callback fires for app-level awareness - the app can alert the user or log the event. This prioritizes UX for typical use cases (festivals, hiking, casual chat) where app reinstalls are common.
- **`strict` mode (default):** Messages from that peer are **rejected**. The library emits a `KeyChangeEvent` on the `keyChanges` flow. The consuming app must call **`repinKey(peerIdHex)`** to explicitly accept the new key. This follows the SSH `known_hosts` model and is the default because MeshLink is a security library — explicit trust decisions should be opt-out, not opt-in. Apps targeting casual use cases (festivals, hiking) should set `trustMode = TrustMode.SOFT_REPIN`.
- **Security hook:** The **`onKeyChanged`** callback fires in both modes. In strict mode, the app must act on it. In softRepin mode, it's informational.
- **No verification ceremony in the library itself** - the library does not implement safety number comparison or QR code verification. These are the consuming app's responsibility if needed.

**Tradeoff:** `strict` mode (the default) prioritizes security — key changes require explicit app-level acceptance. `softRepin` prioritizes usability — a peer reinstalling their app doesn't break communication with the entire mesh.

**Duplicate identity detection:** When a peer's public key is registered (via handshake completion or key propagation), the library checks if the same key is already registered for a different peer ID. If a duplicate is found, a `DUPLICATE_IDENTITY` diagnostic event (severity WARN) is emitted with both peer IDs. The library does not auto-resolve the conflict - the consuming app decides (e.g., revoke and `rotateIdentity()`).

**Key storage requirement:** Both X25519 and Ed25519 private keys MUST be stored in platform secure storage (Android Keystore via EncryptedSharedPreferences, iOS Keychain). This is a security requirement, not a suggestion - storing keys in plaintext files or shared preferences would allow trivial key extraction and identity cloning. Post-v1: hardware key attestation could bind keys to specific devices, preventing cloning entirely.

### Cryptographic Implementation Requirements

The following requirements apply to **all** cryptographic code in the library.
Identified during a security review (2026-04) and codified here for any future
feature work.

| ID | Requirement | Rationale |
|----|-------------|----------|
| R1 | **Validate X25519 shared secrets** - reject all-zero output after every `scalarMult` using a constant-time check (RFC 7748 §6.1) | A malicious peer can supply a low-order public key producing a predictable zero shared secret. Affects Noise K and Noise XX. |
| R2 | **Constant-time comparison** for all security-sensitive bytes - use `constantTimeEquals()`, never `contentEquals` | `contentEquals` short-circuits on the first differing byte, leaking information via timing. Applies to AEAD tags, signatures, key pins, session secrets. |
| R3 | **Zeroize key material after use** - call `zeroize()` on ephemeral private keys, HKDF material, session secrets, and old keys during rotation | Reduces the window for cold-boot attacks, core dumps, and debug attach. Best-effort on JVM (GC may retain copies). |
| R4 | **Reject replay counter zero** when encryption is active (`requireEncryption = true`) | Counter zero with encryption active would let an attacker replay captured messages by zeroing the counter field. |
| R5 | **Log decryption failures** - emit `DECRYPTION_FAILED` diagnostic on all passthrough code paths | Silent passthrough masks injection attacks and makes debugging impossible. |
| R6 | **HMAC-protect persisted trust store index** - rebuild from individual pins if digest fails | Detects tampering of the CSV peer ID index in `SecureStorage`. |
| R7 | **Redact peer IDs in diagnostics** when `diagnosticRedactPeerIds = true` - use `diagnosticPeerId()` | Prevents traffic analysis from log output. Short SHA-256 hashes are useful for correlation but not linkable to actual peers. |
| R8 | **Guard transport cipher nonce overflow** - check `nonce < ULong.MAX_VALUE` before each encrypt/decrypt | Nonce reuse under ChaCha20-Poly1305 breaks confidentiality and authenticity. Not practically reachable at BLE throughput (~48 billion years), but the Noise spec recommends aborting on overflow. |
### Security Hardening (STRIDE-A Audit, 2026-04)

A STRIDE-A threat model analysis identified 40 threats across 18 components
(see `threat-model-20260403-173103/`). Eight security findings were
implemented. This section codifies them as design-level requirements.

#### H1: Drop Routed Messages on Decryption Failure

When a routed message (type 0x0A) arrives at the destination and E2E
decryption fails, the message **MUST** be dropped - never delivered to the
consuming app. Previously, `unsealOrPassthrough()` returned raw ciphertext
as plaintext, which could deliver attacker-controlled bytes as legitimate
content.

**Rule:** `InboundValidator.unsealOrDrop()` returns `null` on decryption
failure. `MeshEngine` performs an early return. The only exception:
when no `SecurityEngine` is configured (plaintext mode), raw payloads are
delivered.

**Design rationale:** A routed message whose payload cannot be decrypted
either has a corrupted key chain (transient - sender retries after key
propagation) or was injected by an attacker. In both cases, dropping is
correct. The sender's delivery timeout triggers a retry.

#### H2: Pre-Handshake Message Gate

`MeshEngine` **MUST** reject message types from peers that have not
completed the Noise XX handshake, except for a small allowlist.

**Allowed pre-handshake:** `TYPE_HANDSHAKE` (0x00), `TYPE_KEEPALIVE` (0x01),
`TYPE_ROTATION` (0x02),
`TYPE_BROADCAST` (0x09), `TYPE_ROUTED_MESSAGE` (0x0A).

**Blocked pre-handshake:** `TYPE_HELLO` (0x03), `TYPE_UPDATE` (0x04),
`TYPE_CHUNK` (0x05), `TYPE_CHUNK_ACK` (0x06),
`TYPE_NACK` (0x07), `TYPE_RESUME_REQUEST` (0x08), `TYPE_DELIVERY_ACK` (0x0B).

**Design rationale:** Hello and Update are hop-by-hop routing messages that
should only be accepted from authenticated neighbors (FIND-NEW-02 mitigation).
Allowing them pre-handshake enabled unauthenticated route injection.
Routed messages and broadcasts may arrive from relay
peers whose Noise XX session was established at a different hop. Direct
transfer types (chunks, ACKs) require a direct BLE connection where the
handshake has completed.

#### H3: Peer Table Capacity Bound

`PresenceTracker` **MUST** enforce a maximum peer count (`maxPeers`, default
1000). When at capacity, new peers evict the oldest non-connected peer
(LRU). This prevents Sybil attacks from consuming unbounded memory via
fake BLE advertisements.

**Design rationale:** An attacker can generate BLE identities trivially.
Without a cap, `PresenceTracker.peers` and `PeerHandshakeManager.handshakes`
grow unboundedly. The 1000-peer cap with LRU eviction ensures memory is
bounded while preserving the most active peers.

#### H4: Route Cost Sanity Validation

`RoutingEngine.addRoute()` **MUST** validate that the advertised route cost
is at least the measured link cost to the next-hop neighbor. Routes with
costs below the link cost floor are clamped.

**Design rationale:** A malicious authenticated peer can advertise
artificially low route costs (e.g., `metric=1` for all destinations) to
become the preferred next-hop and then drop forwarded messages (blackhole
attack). Cost sanity validation prevents the trivial case. Sophisticated
attacks with plausible costs require actual link quality data, which limits
the attacker's ability to game the metric.

#### H5: Key Material Zeroization

`SecurityEngine.clear()` **MUST** zeroize all sensitive key material before
removing references — not just session secrets but also peer public keys,
local private keys, and broadcast private keys. This extends R3 (Zeroize
Key Material After Use) from the Cryptographic Implementation Requirements.

`JvmFileSecureStorage` and `LinuxFileSecureStorage` **MUST** zeroize raw
master key bytes after wrapping them in the platform key object
(`SecretKeySpec` on JVM, byte array copy on Linux). The raw bytes must not
linger in heap memory after the master key is loaded.

#### H6: Safety Number Verification API

`MeshLinkApi.peerFingerprint()` provides a 12-digit numeric safety number
derived from `SHA-256(sorted(localKey, peerKey))`. The number is symmetric
(both sides compute the same value) and deterministic.

Consuming apps **SHOULD** display this number during first contact and prompt
users to verify it matches. This mitigates TOFU's first-contact MitM
vulnerability - the same approach used by Signal and WhatsApp.

#### H7: Payload Padding for Traffic Analysis Resistance

When `paddingBlockSize > 0`, payload envelopes are padded to the next block
boundary before encryption. Envelope type `0x02` wraps the inner envelope
(compressed or uncompressed) with a 2-byte LE size prefix and zero padding.

**Design rationale:** Without padding, an observer can distinguish message
types by encrypted frame size (e.g., a 10-byte sensor reading vs. a 500-byte
chat message). Padding to fixed blocks makes all messages within a block
indistinguishable.

**Default:** Disabled (`paddingBlockSize = 0`). Consuming apps in
privacy-sensitive deployments should set `paddingBlockSize = 64` or
`paddingBlockSize = 128`.

#### H8: Platform-Native Crypto Preference

The crypto provider **MUST** prefer platform-native implementations
(JCA on JVM/Android 33+, CryptoKit on Apple) over the pure Kotlin fallback.
See “Timing side-channel analysis” above for the rationale. The pure Kotlin
fallback (`PureKotlinCryptoProvider`) is used only on platforms without native
support (Android API 26–32, Linux).

### Metadata Protection - Partially Addressed

v1 partially addresses metadata exposure:
- **✅ Message padding** - configurable `paddingBlockSize` pads envelopes to fixed block boundaries before encryption, defeating size-based traffic analysis (see H7 above)
- **✅ Safety number verification** - `peerFingerprint()` enables out-of-band identity verification to detect first-contact MitM (see H6 above)

Remaining metadata exposures accepted for v1:
- Sender and recipient public keys visible to relays
- Communication frequency and timing patterns observable
- Correlation between BLE advertisements (truncated key hash) and Noise XX handshake identities

Post-v1 mitigations:
- Rotating sender/recipient pseudonyms (unlinkable headers)
- Onion-style routing (each hop only knows next hop, not origin/destination)

**L2CAP-specific accepted risks:**

1. **Passive BLE sniffing:** Traffic analysis possible (frame sizes, timing). Same exposure as GATT. BLE-level encryption would mitigate but conflicts with the no-pairing mesh model.
2. **L2CAP frame-dropping downgrade:** An attacker can force Noise XX nonce desync → L2CAP teardown → GATT fallback (throughput downgrade only). Diagnostic `suspiciousL2capDrops` emitted on repeated teardowns.

**Route poisoning (accepted risk):** A malicious peer could advertise low route costs to attract traffic as a blackhole. Route cost sanity validation (§4) catches trivial attacks. Sophisticated attacks with plausible costs are accepted: BLE proximity limits the attack surface, and E2E encryption prevents content access.

**Replay window shift (accepted risk):** A malicious relay could modify the replay counter in the cleartext `routed_message` envelope to an artificially high value, shifting the recipient’s sliding window and causing future legitimate messages from that sender to be rejected as "too old." This does not require possession of the sender’s private key — any authenticated relay along the path has access to the envelope during hop-by-hop re-encryption. Mitigations: relay reputation tracking (the manipulating relay accumulates failure marks from undelivered messages), the dedup set provides backup duplicate detection, and the sender can call `rotateIdentity()` to reset.

---

## 6. Messaging Features

### Modes

| Mode | Description |
|------|-------------|
| **1:1** | E2E encrypted message to a specific recipient (Noise K–inspired — session-authenticated via Noise XX) |
| **Broadcast** | **Signed** (Ed25519) but unencrypted message relayed hop-by-hop up to `broadcastTtl` hops (default 2) |

**Broadcast propagation model:** Broadcasts relay hop-by-hop. Each receiving peer re-sends the broadcast to all its neighbors (except the source), decrementing a hop counter. The broadcast is dropped when hop counter reaches 0 or dedup detects a duplicate. This bounds amplification: at `broadcastTtl=2` with 5 neighbors, a single broadcast generates ~10-15 relay messages. The `broadcastTtl` config parameter (default 2, range 1-`maxHops`) controls reach vs. overhead. `broadcastTtl` is configurable in the range **1-`maxHops`** (default 2). Setting `broadcastTtl > maxHops` is rejected by config validation.

**Broadcast rate limiting:** Broadcasts have a **separate rate limit** of **10 broadcasts per minute per sender** (configurable via `broadcastRateLimitPerMin`), independent of the 20 msg/min direct message quota. This prevents broadcast-heavy apps from starving direct messages and limits mesh-wide amplification. At 10 broadcasts/min × TTL=2 × 5 neighbors ≈ 100-150 relay messages/min - acceptable on BLE.

**Broadcast relay rate limiting:** When a peer refloods a received broadcast to its neighbors, each relay transmission is subject to the same `checkRelayRate()` per-sender-per-neighbor limit used for routed message forwarding (`senderNeighborLimitPerMin`, default 20/min). This prevents a single attacker from forcing every peer in the mesh to reflood a burst of distinct signed broadcasts without per-sender throttling at the relay layer (FIND-NEW-03 mitigation).

**Outbound broadcast rate limit:** The `broadcastRateLimitPerMin` is also enforced **locally on the sending device** - `broadcast()` returns an error (`broadcastRateLimitExceeded`) if the consuming app exceeds the configured rate. This prevents a buggy or misbehaving consuming app from flooding the mesh at the source, before airtime is wasted. Without this, each remote peer would independently drop excess broadcasts via its inbound rate limit, but BLE airtime would already be consumed.

**Broadcast signing:** Ed25519-signed (dedicated Ed25519 broadcast keypair) for authenticity and integrity without confidentiality:

**Broadcast wire format:** See [wire-format-spec.md § Broadcast](wire-format-spec.md#0x09--broadcast) for the byte layout. The signature covers `messageId + origin + appIdHash + payload`. The remaining hop count is **not** signed (mutable for relay decrement). Receivers clamp incoming `broadcastTtl` to their local config value.

**Broadcast size constraint (GATT):** Broadcasts must fit in a single GATT write. Max signed payload = MTU - 136 bytes (at typical 244-byte MTU: 108 bytes). On L2CAP, broadcasts can be up to `maxMessageSize`.

**No group messaging in v1.** Proper group conversations (key agreement, membership) deferred to post-v1.

**No broadcast self-delivery:** The sender's `onMessageReceived` callback does **not** fire for broadcasts the sender originated - the sender already has the content. The dedup set filters by message ID. **Self-send exception:** Unicast `send(ownPubKey)` delivers asynchronously to `onMessageReceived` as a convenience for echo/testing. No BLE activity occurs for self-send.

### Message Ordering

**Message ordering:** MeshLink provides **no ordering guarantee** - not per-connection, not per-sender, not per-path. Messages from the same sender may arrive out of order due to multi-path routing, relay delays, or retransmission timing. Apps requiring ordered delivery must implement their own sequencing (e.g., application-level sequence numbers). The replay window protects against replays but does not enforce ordering.

### Persistence

**Decision:** Ephemeral - messages exist only in transit.

- The library does not persist messages to disk
- Short-lived mesh buffering (15-min default TTL) bridges temporary disconnections
- **The consuming app may implement its own persistence layer** on top of the library's message delivery callbacks - this is explicitly out of scope for the library

### Delivery Confirmation

**Decision:** Configurable per message, with sensible defaults.

- **DirectMessage:** Delivery ACK **enabled by default** - sender receives confirmation when the recipient's device has received and decrypted the message. Can be disabled globally via `deliveryAckEnabled = false` in `MeshLinkConfig`.
- **Broadcast:** No delivery ACK (fire-and-forget by definition - cannot ACK to all recipients)

**Delivery ACK routing:** Reverse-path unicast. On failure (2 attempts × 2s timeout = 4s total), the ACK is buffered and retried on the next available route to the destination. No flood fallback - avoids metadata exposure to local neighborhood.

**ACK authentication:** Delivery ACKs carry a **recipient Ed25519 signature** over the message ID and recipient peer ID, preventing relay nodes from forging ACKs. See [wire-format-spec.md § Delivery ACK](wire-format-spec.md#0x0b--delivery-ack) for the byte layout. The signature prevents a critical attack: a malicious relay silently dropping messages while forging delivery ACKs.

**ACK signature verification:** The sender verifies using the **signer public key from the ACK envelope**, cross-checked against the **recipient's public key from the local peer table**. On failure, retry with the recipient's **previous key** (if a key rotation was observed within the last keepalive cycle). Both fail → drop + `INVALID_ACK_SIGNATURE` diagnostic.

**Why default-on:** Users expect delivery ACKs for 1:1 messages; overhead is justified for the UX.

**Two-tier delivery semantics:**
- **`onTransferProgress(messageId, progress)`** - tracks chunk ACKs (SACK). This is a **relay-level, unsigned optimization hint**. SACK forgery by a malicious relay could report false progress but cannot fake delivery.
- **`onMessageDelivered(messageId)` / `onDeliveryConfirmed(messageId)`** - fires ONLY on receipt of a **signed delivery ACK** from the recipient (Ed25519 signature). This is cryptographic proof of delivery.
- **`onTransferFailed(messageId, reason)`** - fires if the delivery ACK is not received within `bufferTtlMillis`.

**Strict single-signal rule:** Each messageId receives **exactly one terminal callback** - either `onDeliveryConfirmed` or `onTransferFailed`, never both. Once `onTransferFailed` fires for a messageId, that ID is **tombstoned**. If a late delivery ACK arrives after the tombstone (e.g., via a slow relay path), it is silently dropped + a `lateDeliveryAck(messageId)` diagnostic event is emitted for observability. This mirrors promise/future semantics: resolve exactly once.

Apps should rely on `onDeliveryConfirmed` for delivery ACK verification, not SACK completion.

```mermaid
stateDiagram-v2
    [*] --> InFlight : send() accepted

    InFlight --> Progress : chunk_ack (SACK)
    Progress --> Progress : more chunk_acks
    Progress --> InFlight : retransmit needed

    InFlight --> Confirmed : Signed delivery ACK
    Progress --> Confirmed : Signed delivery ACK

    InFlight --> Failed : Timeout / no route / buffer full
    Progress --> Failed : Timeout / peer offline

    Failed --> Tombstoned : ID tombstoned
    Confirmed --> [*] : Terminal (exactly once)
    Tombstoned --> [*] : Late ACKs silently dropped

    note right of Progress
        SACK = optimization hint
        (unsigned, relay-level)
    end note

    note right of Confirmed
        Ed25519-signed proof
        of delivery
    end note
```

---

## 7. Power Management

### Automatic 3-Tier Power Modes

Power modes are selected **automatically** - the library consumer does not choose a mode. Battery level and charging state determine the active mode, with the following precedence chain:

1. **`customPowerMode`** (highest priority): If set, overrides everything - battery and charging state are ignored
2. **Charging state**: If plugged in and no custom override, use Performance mode regardless of battery level
3. **Battery-based tier** (default): Select mode from battery percentage thresholds

| Power Mode | Battery Level | Scan Duty Cycle | Advertising Interval | Presence Timeout | Sweep Interval | Keepalive Interval |
|------------|--------------|-----------------|---------------------|-----------------|----------------|-----------------|
| **Performance** | >80% (or charging) | 80% | 250ms | 2.5s | 1.25s | 5s |
| **Balanced** | 30-80% | 50% | 500ms | 5s | 2.5s | 15s |
| **PowerSaver** | <30% | ~17% | 1000ms | 10s | 5s | 30s |

See [diagrams.md § Power Mode Transitions](diagrams.md#6-power-mode-transitions) for the state machine diagram.

**Ratios:** Presence Timeout = 10× advertising interval. Sweep Interval = 5× advertising interval.

### Scanning Duty Cycle Implementation

Scanning uses **fixed-window duty cycling** (e.g., 10-second cycle: 8s scan + 2s idle in performance mode).

- **Android:** Hardware-level control via `ScanSettings.setScanWindow()` / `setScanInterval()`
- **iOS foreground:** Software-level start/stop scanning on a timer (CoreBluetooth offers no hardware-level scan timing control)
- **iOS background:** Carved out entirely - CoreBluetooth controls scanning; the power mode system does NOT apply to iOS background scanning

The duty cycle targets apply to: foreground on both platforms, background on Android. iOS background is platform-controlled.

### Advertising Intervals

Advertising intervals adapt to the current power mode per the table above. Each device includes its **power mode** (2-bit field, bit-packed with protocol version - see §3 Protocol Versioning & Advertisement Layout) in the BLE advertisement payload so receivers can adjust their presence timeouts accordingly. Note: `peerPresenceTimeout` and `peerPresenceSweepInterval` are **derived values** (10× and 5× the advertising interval respectively, per the power mode table in §7), not independently configurable parameters.

### Connection Limits Per Power Mode

Connection limits scale with power mode. A single, platform-independent limit is used per mode.

| Power Mode | Max Connections |
|------------|----------------|
| Performance | 8 |
| Balanced | 4 |
| PowerSaver | 2 |

These limits are **shared across both BLE roles** (central + peripheral): e.g., 3 outbound + 1 inbound = 4 total slots consumed. The connection manager enforces the combined count, not per-role limits.

### BLE Connection Parameters

BLE connection parameters (connection interval, slave latency, supervision timeout) are managed via a **request-and-respect** strategy - the library requests optimal parameters based on activity state, but the OS makes the final decision:

- **Active transfer:** Request 15ms connection interval, 0 slave latency (maximum throughput)
- **Idle connection:** Request 100ms connection interval, 4 slave latency (power savings)

The OS may refuse or adjust these requests - actual negotiated values are **logged via diagnostic events** for debugging. Both iOS and Android have final authority over BLE connection parameters.

This avoids the fragility of per-power-mode parameter tables while still optimizing for the two dominant use cases (transferring data vs. maintaining presence).

### Power Mode Transitions

When battery level crosses a threshold and the power mode changes:

1. **Scan/advertising parameters** update immediately to the new mode
   - **Advertising restart gap:** Updating the advertisement payload (with the new power mode bits) requires briefly stopping and restarting the BLE advertiser (~100ms). During this window the device is invisible to scanners. At the advertising intervals used (250ms-2000ms), this gap is shorter than one advertising interval and will not trigger false presence evictions.
2. **BLE connection parameters** are re-requested based on activity state (active transfer: 15ms/0; idle: 100ms/4). The OS makes the final decision for existing connections.
3. **Connection eviction:** Lowest-priority connections are evicted to the new mode's limit.
   - **Grace period:** Connections with in-flight relay transfers are deferred up to **30 seconds** (`evictionGracePeriodMillis`). If the transfer completes early, the slot is released immediately. Eviction uses the standard connection eviction priority (active transfer > LRU > route cost). The `evictionGracePeriodMillis` (default 30 seconds) is intentionally set to match the `chunkInactivityTimeoutMillis` (default 30 seconds) so that connection drain aligns with transfer timeout semantics - a transfer that has been idle for the full grace period would have timed out anyway.
   - **Slot accounting:** New mode's budget is enforced immediately. Grace-period connections are second-class - evictable by any new connection request (lowest priority score first). They count toward `active_connections` but do not block new connections.
   - **Memory pressure override:** OS memory warning cancels all grace periods and evicts immediately (OOM kill > lost transfer).
   - **Failure handling:** If `BLE.disconnect()` fails → wait 500ms + retry once → if still fails, queue message in own-outbound buffer (25% cap). No force-close or hardware reset (unpredictable BLE stack behavior on Android).

**Inbound connections during downgrade:** Accepted (BLE stack cannot selectively reject at connection level). If accepting exceeds the new budget, the existing connection with the lowest priority score is evicted. If the newcomer has lower priority than all existing connections and the budget is full, the newcomer is disconnected after handshake.

**Hysteresis:** Two layers prevent mode flapping:
1. **Level-based dead zone (±2%):** Downward crossings require the battery to drop 2% below the threshold; upward crossings require rising 2% above. A device at 79% stays in Performance (threshold 80-2=78).
2. **Time-based delay (30s):** After leaving the dead zone, downward transitions require the battery to remain below for 30 seconds continuously. Upward transitions are immediate.

**Cascading transitions during grace:** If the battery drops below a deeper threshold during the 30-second grace period (e.g., pending BALANCED transition and battery hits POWER_SAVER zone), the pending target is updated to the deeper mode and the 30-second timer **restarts**. This delays the transition by another 30 seconds but ensures the final mode reflects the current battery state. An **upward** transition (e.g., charger plugged in) **cancels the grace period immediately** - the higher power mode provides sufficient connection slots, making the grace period unnecessary.

Connections are evicted by lowest priority (see §3 Connection Priority).

---

## 8. Presence Detection

### Advertising-Based Presence Detection

Peer presence is determined by **when we last saw their BLE advertisement**, not by whether a GATT connection is active.

**Mechanism:**
1. The scanner tracks the **last-seen advertisement timestamp** per peer
2. A **sweep timer** runs at `peerPresenceSweepInterval` (per power mode table)
3. Peers whose last-seen timestamp exceeds `peerPresenceTimeout` are marked as **gone** and evicted from the peer table

### Per-Peer Adaptive Timeout

Since peers may be in different power modes (advertising at different intervals), the presence timeout for each peer is:

```
timeout(peer) = max(own_mode.presenceTimeout, peer_mode.presenceTimeout)
```

The peer's power mode is read from the 2-bit field in their advertisement payload. This prevents a performance-mode device (2.5s timeout) from falsely evicting a PowerSaver-mode peer (advertising every 1-2s). **Unknown power mode fallback:** If a peer advertises an unrecognized power mode value (e.g., a future v2 mode), the adaptive timeout formula uses the **Balanced mode timeout (5s)** as the default for the unknown peer mode. This moderate default avoids premature eviction in most cases, with the 2-consecutive-sweep rule providing additional safety margin.

**Eviction hardening:** A peer is marked **gone** only after **2 consecutive sweep intervals** with no advertisements exceeding the adaptive timeout (not just 1). This prevents false evictions from transient RF interference in congested environments (30%+ packet loss).

**Sweep evaluation atomicity:** When the sweep timer fires, the presence module takes an **atomic snapshot** of all peer last-seen timestamps before evaluating eviction. Advertisements arriving during evaluation update the live timestamp but do not affect the current sweep's snapshot. Combined with 2-sweep eviction hardening, this prevents race-induced false evictions without blocking BLE callback processing.

**Sweep counter rule:** Any advertisement received from a peer during a sweep interval - regardless of timing within the interval - resets the consecutive-miss counter to zero. The counter increments only when an entire sweep interval passes with **zero** advertisements from the peer. This simple rule avoids false evictions from advertising intervals that don't align with sweep cadence.

### Three-State Peer Lifecycle

| State | Trigger | Meaning |
|-------|---------|---------|
| **Connected** | BLE advertisement seen + GATT connection active | Peer is reachable and we have an active channel |
| **Disconnected** | GATT connection drops | Peer may still be in range (still advertising) but the connection was lost |
| **Gone** | Sweep timer evicts (last-seen > timeout) | Peer is no longer in range; removed from peer table and routing table |

```mermaid
stateDiagram-v2
    [*] --> Connected : BLE advertisement seen +\nGATT connection established

    Connected --> Disconnected : GATT connection drops
    Connected --> Gone : 2 consecutive sweep misses\n(zero advertisements, no\nexplicit GATT disconnect needed)

    Disconnected --> Connected : GATT reconnection succeeds
    Disconnected --> Gone : 2 consecutive sweep misses\n(no ads within adaptive timeout)

    Gone --> Connected : Advertisement received →\nnew GATT connection

    note right of Disconnected
        Peer may still be in range
        (still advertising)
    end note

    note right of Gone
        Removed from peer table
        + routing table
    end note

    note left of Connected
        Adaptive timeout =
        max(own_mode.presenceTimeout,
            peer_mode.presenceTimeout)

        Any advertisement resets
        consecutive-miss counter to 0
    end note
```

A GATT disconnect immediately transitions a peer to **disconnected** (strong signal), but the peer is NOT evicted until the sweep timer confirms no advertisements have been received within the timeout window.

### Bounded-State Sweep Architecture

All long-lived mutable maps in the engine have documented sweep paths to prevent unbounded memory growth. **MeshStateManager** orchestrates periodic cleanup via the sweep timer:

1. **DeliveryPipeline** — Evicts delivery completion tombstones (→ 5min TTL), stale reverse-path caches, per-sender rate counts, and delivery states for gone peers
2. **RoutingEngine** — Triggers peer eviction cascade: removes routing table entries for evicted peers, expires stale routes (→ 15min TTL)
3. **CutThroughBuffer** — Evicts TTL-expired sessions and cleans dangling chunk state for absent recipients
4. **RateLimiter / RateLimitPolicy** — Evicts dormant sender keys (no activity in 30min) and decays replay counters

This design ensures the engine state remains bounded during the entire peer lifetime, constrained by BLE range rather than wall-clock time.

---

## 9. Platform Constraints

### Dual-Role BLE

Every MeshLink device simultaneously operates as both **BLE peripheral**
(advertising, GATT server) and **BLE central** (scanning, GATT client).
Connection limit budgets cover both inbound and outbound connections.

### Android

- **Foreground service** required for reliable background BLE. The library
  ships an abstract `MeshLinkService` base class; the consuming app
  subclasses it and declares the service in its `AndroidManifest.xml`.
- **Permissions:** `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`,
  `BLUETOOTH_CONNECT` (Android 12+), `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_CONNECTED_DEVICE` (Android 14+).
- **OEM considerations:** Some OEMs (Samsung, OnePlus, Xiaomi) have
  aggressive battery optimizers. Consuming apps should guide users to
  exempt MeshLink from battery optimization. See
  [dontkillmyapp.com](https://dontkillmyapp.com).
- **Reactive connection limit discovery:** When BLE connection attempts
  fail, the effective slot budget is reduced and persisted per device
  model (`manufacturer|model → maxConnections`).
- **Scan filter fallback:** Hardware BLE scan filters are unreliable on
  some devices (OnePlus 6, certain Samsung models). The transport starts
  with hardware UUID filters and falls back to software filtering when
  inbound GATT connections arrive from peers the scanner hasn't found.
  See §3 Protocol Versioning & Advertisement Layout.

### iOS

iOS imposes severe restrictions on background BLE:

| Constraint | Impact |
|------------|--------|
| Background scanning throttled | Discovery intervals increase to ~10-15s+ |
| Advertising data limited | Service UUIDs move to "overflow area" |
| App suspension | iOS can suspend/terminate under memory pressure |
| Two backgrounded iOS apps | Mutual discovery can take 10-15 minutes |

**Approach:** Best-effort background via BLE State Preservation and
Restoration. On relaunch, the library rebuilds state from `SecureStorage`
(identity keys, TOFU pins) and Babel route propagation (~5-15s).

**Recommendation:** For time-sensitive messaging, implement a push
notification channel. MeshLink handles reconnection automatically on wake.

## 10. Library API Design

> **Complete reference:** See [API Reference](api-reference.md) for the full
> `MeshLinkApi` interface, `MeshLinkConfig` fields, model classes, diagnostics,
> and extension points.

### Design Principles

1. **Kotlin Flow for all event streams.** On iOS, thin extensions wrap these as `AsyncStream`.
2. **`Result<T>` for expected failures.** `IllegalStateException` only for API misuse.
3. **`SendResult` distinguishes sent from queued.**
4. **6-state lifecycle.** See [diagrams.md § Library State Machine](diagrams.md#1-library-state-machine).
5. **Thread-safe.** All public methods dispatch to the MeshLink coroutine scope.
6. **Exception isolation.** Callback exceptions never crash the mesh engine.
7. **Immutable config.** Config changes require a new `MeshLink` instance.

### Concurrency Model

MeshLink uses an **engine/coordinator pattern** with sealed result types
and unidirectional data flow. See [diagrams.md § Engine & Coordinator Data Flow](diagrams.md#8-engine--coordinator-data-flow)
for the module interaction diagram.

| Category | Modules | Role |
|----------|---------|------|
| **Engines** | SecurityEngine, RoutingEngine, TransferEngine, DeliveryPipeline | Own domain state, return sealed result types |
| **Coordinators** | PowerManager, RouteCoordinator, PeerLifecycleManager | Orchestrate multi-step workflows |
| **Message Pipeline** | MeshEngine (internal: SendPolicyChain, BroadcastPolicyChain, InboundValidator) | Apply rules, produce decisions |

All mutable state is confined to a single coroutine scope per engine —
no locks, no shared mutable state between modules. The `lifecycleState`
field is `@kotlin.concurrent.Volatile` for cross-thread visibility.
CPU-intensive crypto operations can be offloaded via the `cryptoDispatcher`
constructor parameter.

## 11. Testing Strategy

### Current Testing Infrastructure

| Layer | Tool | Tests | Description |
|-------|------|-------|-------------|
| Unit + Protocol | `VirtualMeshTransport` | ~1,240+ | Protocol correctness: chunking, encryption, routing, dedup, wire format golden vectors, fuzz tests |
| Integration | `VirtualMeshTransport` + `TestCoroutineScheduler` | ~50+ | End-to-end flows: discovery → handshake → messaging → delivery confirmation → stop |
| Conformance | Golden vector tests | ~40+ | Byte-exact wire format verification for all 12 message types |

**1,200+ tests** across 20+ packages in `commonTest/`.

**Deterministic time:** All tests use an injectable clock via
`TestCoroutineScheduler`. Timers (route cache TTL, sweep intervals, chunk
inactivity timeouts, hysteresis) advance programmatically - no wall-clock
delays. Tests complete in milliseconds.

**No BLE hardware required:** `VirtualMeshTransport` simulates BLE
connections in-memory with configurable topology (link peers via
`linkTo()`). `simulateDiscovery()` and `simulatePeerLost()` inject
events. `sentData` captures outbound frames for assertions.

### Test Conventions

- `kotlin.test` assertions - no external test framework
- `VirtualMeshTransport` replaces real BLE in all tests
- Deterministic time via `TestCoroutineScheduler` - never `delay()`
- Golden vectors use hex strings with inline field comments
- Fuzz tests use `Random(seed = 42)` for reproducibility
- Power-assert plugin provides enhanced assertion messages

### Post-v1 Testing Goals

- Real-device BLE testing via Firebase Test Lab (Android) and physical
  device lab (iOS/Android)
- VirtualMesh simulation of packet loss, RSSI, and L2CAP behavior
- Cross-platform interop verification (Android ↔ iOS)

## 12. Risks & Post-v1 Roadmap

### Critical Risks

1. **iOS background BLE reliability** - must validate on real devices; simulator behavior differs significantly from physical hardware
2. **Protocol drift between implementations** - KMP shared module eliminates this risk for ~85% of the codebase. The `BleTransport` platform implementations must still pass conformance tests.
3. **100KB multi-hop reliability** - resumable chunked transfers over 3-4 BLE hops need extensive real-device testing
4. **Mesh scalability** - routing table overhead and deduplication set size in dense meshes (50+ devices) need profiling
5. **Dual-role BLE stack stability** - simultaneous peripheral + central operation stresses some Android BLE stacks; requires broad device testing matrix
6. **E2E sender authentication** — the Noise K–inspired E2E scheme authenticates the sender through the Noise XX session secret mixed into key derivation; without an active session, only confidentiality is provided. Ensure the consuming app has a way to pin/trust public keys to prevent impersonation

### Post-v1 Candidates

- Metadata protection (rotating pseudonyms)
- Group messaging with group key agreement
- Per-message forward secrecy (Double Ratchet layered on Noise sessions)
- Multi-device key synchronization
- Onion-style routing (each hop only knows next hop)
- Multi-Point Relay (MPR) broadcast optimization (adapted from OLSR)
- Sliding window ACK auto-tuning (bandwidth estimation, RTT-based adjustment)

### Protocol Governance & Versioning

- **Library versioning:** Semver (MAJOR.MINOR.PATCH). Library version is **decoupled from protocol version** - library v3.0 may still speak protocol v1 if no wire format changes occurred.
- **Protocol versioning:** Integer major.minor, exchanged during Noise XX handshake. Major = breaking wire format. Minor = backward-compatible feature addition.
  - **Version negotiation:** Both peers compute `min(local, remote)` deterministically after exchanging versions in the Noise XX handshake. Major mismatch → downgrade to the older version; gap exceeding one major version → disconnect. Minor mismatch → operate at `min(local, remote)` feature set. Unknown capability bits are silently ignored (`UNKNOWN_CAPABILITY_BITS` diagnostic emitted).

```mermaid
flowchart TD
    Exchange["Exchange versions in\nNoise XX handshake"] --> Compare{"Major version\ngap?"}
    Compare -->|"Δ = 0"| MinMinor["Use min(local.minor, remote.minor)"]
    Compare -->|"Δ = 1"| Downgrade["Downgrade to older major\n(N-1 backward compat)"]
    Compare -->|"Δ > 1"| Disconnect["Disconnect\n(incompatible)"]
    MinMinor --> Ready["Negotiate capabilities\n(AND capability bytes)"]
    Downgrade --> Ready

    style Disconnect fill:#f8d7da,stroke:#dc3545
    style Ready fill:#d4edda,stroke:#28a745
```
  - **N-1 backward compatibility:** Each major version MUST accept connections from the previous major version (e.g., v2 speaks v1 to v1 peers, v3 drops v1). After rollout reaches >95%, the next release may drop N-1. Major versions are rare (every 1-2 years).
- **Change proposals:** Protocol changes are proposed via **RFC-style documents in GitHub Discussions**, reviewed by maintainers, and merged only with maintainer approval. Wire format changes require a major protocol version bump.
- **Migration guides:** A formal migration guide is **mandatory** with every major protocol version bump. The guide covers: what changed, breaking API changes (if any), rollout timeline recommendation, wire format diff summary. Minor version bumps require only a changelog entry.
- **Version support policy:** MeshLink supports the current and previous major protocol version (N and N-1). When version N+1 ships, version N-1 is dropped. No calendar-based support commitment - the consuming app controls rollout pace. VirtualMesh interop tests verify N↔N-1 compatibility in CI.

---

## Appendix A: Decision Records

Key architectural decisions with alternatives evaluated.

### A1. Cross-Platform Strategy

**Chosen: Kotlin Multiplatform.** Single codebase for protocol logic (~85%), eliminates protocol drift. Proven in production (Cash App, Netflix). Tradeoff: Kotlin/Native debugging on iOS is harder; Swift interop has rough edges.

**Rejected:** Separate native implementations (2× maintenance, drift risk), Rust core + FFI (complexity, barrier to contribution), C/C++ core (memory safety risks).

### A2. Transport Layer

**Chosen: Hybrid GATT + L2CAP CoC** with GATT as guaranteed fallback.

| Transport | Throughput | Verdict | Key Reason |
|-----------|-----------|---------|------------|
| RFCOMM (BT Classic) | 100-200 KB/s | ❌ | iOS blocks for third-party apps (MFi-only) |
| Wi-Fi Direct | High | ❌ | Shorter battery life, less universal |
| BLE GATT | 10-50 KB/s | ✅ Control + fallback | Universal (iOS 11+/Android 5+), no pairing |
| BLE L2CAP CoC | 50-150 KB/s | ✅ Preferred data | 3-10× faster, credit-based flow control, no pairing |
| Extended Advertisements | N/A | ❌ | iOS gives no developer control |

L2CAP provides 3-10× throughput over GATT with built-in flow control. Insecure L2CAP (no BLE pairing) is safe because MeshLink encrypts at the app layer (Noise XX). GATT is always available as fallback for devices with broken L2CAP stacks (Samsung, OnePlus).

### A3. Routing Strategy

**Chosen: Babel (RFC 8966, adapted for BLE).** Loop-free at all times via feasibility condition. Native composite metrics. Heterogeneous timer support maps to PowerProfile. Key propagation via Update messages. See [routing-protocol-analysis.md](routing-protocol-analysis.md) for the full evaluation of 7 routing RFCs.

**Rejected:** AODV (no loop-free guarantee during convergence, RREQ flooding expensive), flooding (bandwidth waste), gossip (idle overhead), proactive DSDV (continuous gossip).

### A4. Hop-by-Hop Encryption

**Chosen: Noise Protocol XX.** No server needed, forward secrecy, simple spec, battle-tested (WireGuard, Lightning Network). Tradeoff: no per-message ratcheting.

**Rejected:** TOFU alone (no forward secrecy, MITM at first contact), Signal Protocol X3DH + Double Ratchet (requires prekey distribution server).


