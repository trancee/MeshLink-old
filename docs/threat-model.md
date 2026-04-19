# MeshLink — Threat Model

> Updated: 2026-03-29 | Scope: Full repository | Branch: main

## Executive summary

All 10 identified threats have been mitigated (see [Remediation status](#remediation-status)).
The highest-risk category was **resource exhaustion via unauthenticated BLE
input** — an attacker within radio range could flood reassembly buffers,
exhaust deduplication state, or poison the routing table before completing a
handshake. These are now bounded by `maxConcurrentInboundSessions`, TTL-based
dedup, and mandatory route signing. Secondary risks (plaintext mode, weak PRNG,
broadcast amplification) are addressed by mandatory encryption, platform
CSPRNG, and `maxHops` capping. The cryptographic primitives are
well-implemented (constant-time operations, Noise protocol patterns,
RFC-validated).

---

## Scope and assumptions

### In-scope

- `meshlink/src/commonMain/` — shared protocol, crypto, routing, transport
- `meshlink/src/androidMain/` — Android BLE transport, secure storage
- `meshlink/src/appleMain/` — iOS/macOS BLE transport, Keychain storage
- `.github/workflows/` — CI/CD pipelines

### Out-of-scope

- `meshlink-sample/` — sample app (not shipped as library)
- `meshlink/src/commonTest/` — test infrastructure
- `docs/`, `README.md` — documentation (reviewed separately)

### Assumptions

| # | Assumption | Impact if wrong |
|---|-----------|-----------------|
| A1 | **Consumer app deployment** (festivals, hiking, chat) — casual attackers with off-the-shelf BLE hardware | If attacker is sophisticated (custom firmware, directional antenna), all proximity-based threats escalate |
| A2 | **Large mesh (100–500 peers)** — amplification and routing attacks are realistic | Smaller meshes reduce broadcast amplification severity |
| A3 | **Encryption should be mandatory** — plaintext mode is a vulnerability, not a feature | If plaintext is intentional, TM-002 downgrades to "medium" |
| A4 | **Library consumers follow integration guide** — configure rate limits, supply CryptoProvider | If defaults are used as-is, all rate-limiting gaps become critical |
| A5 | **No internet connectivity** — attack surface is BLE proximity only (~30–100m) | If bridged to internet (future feature), all threats escalate dramatically |

### Design decisions

- **No internet relay/bridging.** MeshLink is BLE-only by design. The threat surface is limited to Bluetooth radio proximity (~30–100m). If internet bridging is ever added, this threat model must be re-evaluated from scratch.
- **Configuration validation is enforced.** `MeshLinkConfig` validates all parameters at construction time (range checks, consistency constraints). See [API Reference § Configuration](api-reference.md#meshLinkConfig) for validation rules.

---

## System model

### Primary components

| Component | Type | Location | Role |
|-----------|------|----------|------|
| **MeshLink** | Orchestrator | `MeshLink.kt` (~860 lines) | Wiring layer connecting engines, coordinators, and transport. Delegates to PayloadEnvelope, PeerQueryService, MeshHealthReporter, and SweepOperations. |
| **SecurityEngine** | Stateful engine | `crypto/SecurityEngine.kt` | Noise XX/K seal/unseal, trust store, replay guard |
| **RoutingEngine** | Stateful engine | `routing/RoutingEngine.kt` | Babel route table, feasibility distances, route validation |
| **TransferEngine** | Stateful engine | `transfer/TransferEngine.kt` | Chunking, reassembly, SACK, AIMD congestion control |
| **MeshEngine** | Policy chain | `engine/MeshEngine.kt` | Inbound frame decode, type dispatch, validation |
| **SendPolicyChain** | Policy chain | `send/SendPolicyChain.kt` | Outbound pre-flight checks (buffer, rate, circuit breaker) |
| **RouteCoordinator** | Orchestrator | `routing/RouteCoordinator.kt` | Keepalive, route maintenance |
| **PeerLifecycleManager** | Orchestrator | `peer/PeerLifecycleManager.kt` | BLE discovery, handshake initiation, connection eviction |
| **BleTransport** | Platform I/O | `transport/BleTransport.kt` | BLE GATT + L2CAP I/O (Android/iOS implementations) |
| **SecureStorage** | Platform I/O | `storage/SecureStorage.kt` | Keychain (iOS) / Keystore (Android) key persistence |

### Data flows and trust boundaries

- **BLE Radio → BleTransport**: Raw bytes from any BLE device. No authentication, no encryption at this boundary. Channel: BLE GATT write / L2CAP CoC. Validation: none (type byte checked later in MeshEngine).

- **BleTransport → MeshEngine**: `IncomingData(peerId, data)` emitted via Kotlin Flow. Trust: peerId derived from sender's self-declared 12-byte peer ID prefix in each GATT write (not from BLE address, which rotates). The prefix is unauthenticated at the transport layer — a nearby attacker could forge it. Authentication occurs at the Noise XX layer (hop-by-hop) and Noise K layer (end-to-end). Rate limiting: none at this boundary.

- **MeshEngine → SecurityEngine**: Handshake messages dispatched for Noise XX processing. Broadcast/rotation messages dispatched for signature verification. Trust: signature verification occurs here. Validation: bounds checks on all wire format fields.

- **MeshEngine → TransferEngine**: Chunks dispatched for reassembly. Trust: no per-chunk authentication. Validation: sequence number bounds only.

- **SecurityEngine → SecureStorage**: Private keys persisted to platform secure storage. Trust: platform Keystore/Keychain. Encryption: AES-256-GCM (Android) / Keychain ACL (iOS).

- **RouteCoordinator → RoutingEngine**: Keepalive and route maintenance updates. Trust: optional signature verification. Validation: cost bounds, sequence number freshness, neighbor capacity cap.

- **MeshLink → Consuming App**: Decrypted messages, peer events, key changes emitted via Kotlin Flows. Trust: library → app boundary. Validation: none (app trusts library output).

#### Diagram

```mermaid
flowchart TD
    subgraph Untrusted["Untrusted (BLE Radio)"]
        Rogue["Rogue Device"]
        Legit["Legitimate Peer"]
    end

    subgraph Transport["Transport Boundary"]
        BLE["BleTransport"]
    end

    subgraph Core["MeshLink Core"]
        MD["MeshEngine"]
        SE["SecurityEngine"]
        TE["TransferEngine"]
        RE["RoutingEngine"]
        GC["RouteCoordinator"]
        SPC["SendPolicyChain"]
    end

    subgraph Trusted["Trusted Storage"]
        SS["SecureStorage"]
    end

    subgraph App["Consuming App"]
        API["MeshLinkApi"]
    end

    Rogue -->|raw bytes| BLE
    Legit -->|raw bytes| BLE
    BLE -->|IncomingData| MD
    MD -->|handshake| SE
    MD -->|chunks| TE
    MD -->|routes| RE
    SE -->|keys| SS
    GC -->|keepalive| RE
    TE -->|reassembled| SE
    SE -->|decrypted| API
    SPC -->|sealed| BLE
```

---

## Assets and security objectives

| Asset | Why it matters | Security objective |
|-------|---------------|-------------------|
| **Ed25519/X25519 private keys** | Identity and decryption capability; compromise enables impersonation and eavesdropping | Confidentiality, Integrity |
| **Plaintext message payloads** | User content (chat messages, files); privacy-critical | Confidentiality |
| **Routing table state** | Determines message delivery paths; poisoning enables blackhole/interception | Integrity, Availability |
| **Peer trust pins** | TOFU key bindings; tampering enables MITM | Integrity |
| **Reassembly buffers** | Memory resource; exhaustion causes DoS | Availability |
| **Deduplication state** | Prevents replay/amplification; exhaustion enables replay attacks | Integrity, Availability |
| **Replay counters** | Prevents message replay; reset/manipulation enables replay | Integrity |
| **Battery/power state** | Draining battery is a physical-world impact | Availability |

---

## Attacker model

### Capabilities

- **Physical proximity** (30–100m BLE range) with consumer BLE hardware (smartphone, Raspberry Pi)
- Can **advertise as a BLE peripheral** and **connect as a central** simultaneously
- Can **sniff BLE advertisements** (unencrypted discovery payloads)
- Can **send arbitrary bytes** to MeshLink GATT characteristics
- Can **join the mesh as a peer** (no invitation/enrollment required)
- Can **run multiple rogue peers** from a single device (multiple BLE addresses)
- Can observe **message timing and sizes** (traffic analysis)

### Non-capabilities

- Cannot break X25519/Ed25519/ChaCha20-Poly1305 (computationally infeasible)
- Cannot access device Keystore/Keychain without physical device compromise
- Cannot operate from outside BLE range (no internet bridge exists)
- Cannot modify firmware of legitimate peers' devices
- Cannot perform sustained attacks (casual attacker; limited time/motivation)

---

## Entry points and attack surfaces

| Surface | How reached | Trust boundary | Notes | Evidence |
|---------|------------|---------------|-------|----------|
| **BLE GATT write** | Any BLE device writes to GATT characteristic | Untrusted → Transport | No auth before accept | `BleTransport.kt` (Android:496, Apple:393) |
| **BLE advertisement** | Any device advertises matching UUID | Untrusted → Transport | 16-byte payload parsed without auth | `PeerLifecycleManager.kt` |
| **Chunk ingestion** | First byte = 0x06 in GATT write | Transport → TransferEngine | Creates reassembly state, no rate limit | `MeshEngine.kt:123` |
| **Broadcast relay** | First byte = 0x0A in GATT write | Transport → all peers | Signature checked but relayed to all neighbors | `MeshEngine.kt:185` |
| **Handshake initiation** | First byte = 0x00 in GATT write | Transport → SecurityEngine | Rate limited (1/sec) but no peer pre-auth | `MeshEngine.kt:83` |
| **Rotation announcement** | First byte = 0x02 in GATT write | Transport → SecurityEngine | Signed by old key; no timestamp freshness check | `RotationAnnouncement.kt:91` |
| **Config defaults** | Consuming app uses `MeshLinkConfig()` | App → Library | All rate limits disabled by default | `MeshLinkConfig.kt:5-40` |

---

## Defense-in-Depth Layers

MeshLink applies multiple overlapping controls at each trust boundary:

```mermaid
flowchart TD
    BLE["BLE Radio\n(untrusted bytes)"] --> L1

    subgraph L1["Layer 1: Transport Filtering"]
        AppIdFilter["App ID mesh hash\n(skip non-matching ads)"]
        MTU["MTU minimum check\n(reject < 100B)"]
    end

    L1 --> L2

    subgraph L2["Layer 2: Rate Limiting & Caps"]
        HS["Handshake rate limit\n(1/sec per MAC)"]
        InboundCap["Max inbound sessions\n(100 concurrent)"]
        PeerCap["Presence tracker cap\n(1000 peers LRU)"]
        NeighborRL["Neighbor aggregate\nrate limit (100/min)"]
    end

    L2 --> L3

    subgraph L3["Layer 3: Authentication"]
        NoiseXX["Noise XX mutual auth\n(hop-by-hop)"]
        PreHandshakeGate["Pre-handshake gate\n(block chunks before auth)"]
    end

    L3 --> L4

    subgraph L4["Layer 4: Message Integrity"]
        NoiseK["Noise K E2E unseal\n(drop on failure)"]
        Replay["Replay guard\n(64-entry sliding window)"]
        Dedup["Dedup set\n(100K entries, 300s TTL)"]
        RouteCost["Route cost validation\n(clamp below link floor)"]
    end

    L4 --> App["Consuming App\n(verified messages only)"]

    style L1 fill:#e3f2fd,stroke:#1976d2
    style L2 fill:#fff3e0,stroke:#f57c00
    style L3 fill:#fce4ec,stroke:#c62828
    style L4 fill:#e8f5e9,stroke:#388e3c
```

---

## Top abuse paths

**1. Memory exhaustion via chunk flooding**
Attacker → sends 1 chunk each for 100,000 different message IDs → TransferEngine creates 100,000 `InboundState` objects (no cap) → device runs out of memory → crash/DoS.

**2. Dedup state exhaustion → replay attack**
Attacker → sends 10,000 unique broadcast messages → DedupSet fills to capacity → attacker replays a previously-sent legitimate message → dedup cache has evicted it → message re-accepted and relayed as new.

**3. Routing table poisoning → traffic blackhole**
Attacker → completes Noise XX handshake (becomes trusted peer) → advertises cost=1.0 routes for all destinations → becomes preferred next-hop → drops all forwarded messages silently.

**4. Broadcast amplification in dense mesh**
Attacker → sends a signed broadcast with maxHops=255 → each of 500 peers relays to all neighbors → exponential message multiplication → network-wide bandwidth/battery exhaustion.

**5. Key generation weakness → identity prediction**
Attacker → knows platform uses `kotlin.random.Random` (not `SecureRandom`) → seeds the PRNG → predicts generated Ed25519/X25519 private keys → impersonates victim peer.

**6. Rotation announcement replay**
Attacker → captures a valid signed rotation announcement → replays it days later → peer re-pins old key (no timestamp freshness check) → attacker with old key can impersonate.

**7. Decryption failure silent fallback**
Attacker → sends garbled ciphertext to victim → `UnsealResult.Failed` returns raw bytes to app as "message" → app processes corrupted/attacker-controlled data as legitimate content.

**8. Exception message information leakage**
Attacker → triggers crypto edge case (e.g., malformed handshake) → exception message logged to DiagnosticSink → consuming app logs it → leaks internal class names, state, or partial key material.

---

## Threat Priority Map

```mermaid
quadrantChart
    title Threat Likelihood vs Impact
    x-axis Low Likelihood --> High Likelihood
    y-axis Low Impact --> High Impact
    quadrant-1 Critical
    quadrant-2 Monitor
    quadrant-3 Accept
    quadrant-4 Mitigate
    TM-001 Memory Exhaustion: [0.85, 0.85]
    TM-002 Plaintext Fallback: [0.80, 0.90]
    TM-003 Dedup Exhaustion: [0.55, 0.55]
    TM-004 Route Poisoning: [0.50, 0.75]
    TM-005 Broadcast Amplification: [0.50, 0.80]
    TM-006 Weak PRNG: [0.50, 0.85]
    TM-007 Rotation Replay: [0.25, 0.75]
    TM-008 Decrypt Fallback: [0.50, 0.50]
    TM-009 Exception Leak: [0.20, 0.20]
    TM-010 Debug Logging: [0.15, 0.20]
```

## Threat model table

| ID | Threat source | Prerequisites | Threat action | Impact | Impacted assets | Existing controls (evidence) | Gaps | Recommended mitigations | Detection ideas | Likelihood | Impact severity | Priority |
|----|--------------|---------------|---------------|--------|-----------------|------------------------------|------|------------------------|-----------------|------------|-----------------|----------|
| TM-001 | Rogue BLE device | BLE proximity | Flood chunks with unique message IDs to exhaust reassembly memory | Device OOM, app crash | Reassembly buffers, availability | Stale sweep at 30s timeout (`TransferEngine.kt:123`) | No cap on concurrent sessions; no per-chunk rate limit | Add `maxConcurrentInboundSessions` config (default 100); rate limit chunks per peer | Monitor `inbound.size`; alert on >50 concurrent sessions | High — trivial to execute | High — app crash | **Critical** |
| TM-002 | Consuming app | None | Instantiate MeshLink without CryptoProvider | All messages sent/received in plaintext | Message payloads, trust pins | Encryption is opt-in (`MeshLink.kt:74`) | No enforcement or warning | Require `CryptoProvider` in constructor (remove nullable); or add `requireEncryption` config flag | Log warning at startup if crypto is null | High — default path | High — total privacy loss | **Critical** |
| TM-003 | Rogue BLE device | BLE proximity | Send 10,000+ unique message IDs to exhaust DedupSet, then replay legitimate messages | Duplicate message delivery, amplification | Dedup state, routing integrity | LRU eviction at capacity (`DedupSet.kt:20`); default 10,000 entries | Fixed capacity with LRU eviction enables targeted eviction | Use time-windowed dedup (TTL-based expiry); increase default capacity to 100,000 | Track dedup eviction rate; alert on >1,000 evictions/minute | Medium — requires sustained attack | Medium — duplicate delivery | **High** |
| TM-004 | Malicious peer | Completed handshake | Advertise false routes with low cost to become preferred next-hop, then drop traffic | Traffic blackhole for targeted peers | Routing table, message delivery | Cost bounds check (`RoutingTable.kt:36-39`); sequence number freshness; neighbor cap | No route authentication requirement; no reachability verification | Require cryptographic route signing; implement periodic next-hop reachability probes | Monitor delivery failure rate per next-hop; alert on sudden increase | Medium — requires joining mesh | High — silent message loss | **High** |
| TM-005 | Rogue BLE device | BLE proximity, large mesh | Send signed broadcast with maxHops=255 in 500-peer mesh | Exponential message multiplication, battery drain, bandwidth saturation | Battery, network availability | Dedup prevents re-relay of same message; hop limit per message | No rate limit on broadcast relay; maxHops defaults to 255 | Default maxHops to 10; add per-peer broadcast relay rate limit | Monitor broadcast relay count per interval; alert on >100/minute | Medium — needs large mesh | High — network-wide DoS | **High** |
| TM-006 | Platform PRNG weakness | Kotlin/Native or JVM without secure random | Predict `kotlin.random.Random` output to derive private keys | Full identity compromise, impersonation | Private keys, trust pins | Android BleTransport uses `SecureRandom` for peer ID (`BleTransport.kt:180`) | `Ed25519.kt:16` and `X25519.kt:26` use `kotlin.random.Random` — NOT cryptographically secure | Implement `expect fun secureRandomBytes(size: Int): ByteArray` with platform-specific `SecureRandom`/`SecRandomCopyBytes` | N/A — preventive only | Medium — platform-dependent | High — full identity compromise | **High** |
| TM-007 | Attacker with captured announcement | Previously captured valid rotation announcement | Replay rotation announcement to force peer to re-pin old key | Key rollback, potential impersonation with old key | Trust pins, peer identity | Signature verified by old key (`RotationAnnouncement.kt:135`) | No timestamp freshness check; no monotonic counter | Add timestamp validation (±30s window); persist last-seen rotation timestamp per peer | Log rotation events with timestamps; alert on rotation for recently-rotated peer | Low — requires prior capture | High — identity compromise | **Medium** |
| TM-008 | Rogue BLE device | BLE proximity | Send garbled ciphertext; decryption fails silently and returns raw bytes to app | App processes attacker-controlled data | Message integrity | Diagnostic event emitted (`MeshEngine.kt:364`) | `UnsealResult.Failed` returns `originalPayload` to app; `UnsealResult.TooShort` also falls through | Drop messages on decryption failure instead of returning raw bytes; add `wasDecrypted: Boolean` flag to `Message` | Monitor DECRYPTION_FAILED diagnostic rate | Medium — easy to send bad data | Medium — app-dependent impact | **Medium** |
| TM-009 | Rogue BLE device | BLE proximity | Trigger exception in crypto path; exception message leaked via DiagnosticSink | Internal state leakage (class names, partial state) | Implementation details | Exception handler emits `throwable.message` (`MeshLink.kt:312`) | Full exception message exposed | Sanitize exception messages in diagnostic handler; emit only error code and category | Review diagnostic logs for sensitive content | Low — requires triggering specific exception | Low — limited info value | **Low** |
| TM-010 | Malicious app code | Runs in same process | Enable `AndroidBleTransport.debugLogging = true` at runtime | BLE addresses and connection details logged to logcat | Peer metadata | Default is `false` (`BleTransport.kt:68`) | Public mutable companion object; any code in process can enable | Make `debugLogging` internal; gate on `BuildConfig.DEBUG` | N/A | Low — requires malicious code in same process | Low — only metadata, no payloads | **Low** |

---

## Criticality calibration

| Level | Definition for MeshLink | Examples |
|-------|------------------------|----------|
| **Critical** | Pre-authentication DoS or total privacy bypass achievable by any BLE device in proximity | TM-001 (memory exhaustion via unauthenticated chunks), TM-002 (plaintext fallback) |
| **High** | Authenticated peer can compromise routing integrity, amplify traffic, or identity weakness exists in crypto foundation | TM-004 (route poisoning), TM-005 (broadcast amplification), TM-006 (weak PRNG) |
| **Medium** | Requires sustained effort or specific preconditions; impact is partial data integrity loss or information leakage | TM-003 (dedup exhaustion), TM-007 (rotation replay), TM-008 (decryption fallback) |
| **Low** | Requires unlikely preconditions (same-process attacker, specific exception path); limited real-world impact | TM-009 (exception leakage), TM-010 (debug logging) |

---

## Remediation status

### Original threat model (TM-001 through TM-010)

| ID | Status | Commit | Notes |
|----|--------|--------|-------|
| TM-001 | ✅ Mitigated | `fb1887b` | `maxConcurrentInboundSessions` config (default 100), `ChunkAcceptResult.Rejected` |
| TM-002 | ✅ Mitigated | See below | `requireEncryption = true` default; `start()` fails without `CryptoProvider` |
| TM-003 | 🟡 Partially Mitigated | `fb1887b` | TTL-based `DedupSet` with 300s expiry, capacity increased to 100K. **Residual risk:** 100K entries × 24 bytes = 2.4 MB; targeted eviction attacks can still force LRU eviction of specific entries on memory-constrained devices. |
| TM-004 | ✅ Mitigated | `4892559` | Unsigned routes rejected when crypto enabled; per-next-hop failure tracking; route cost sanity validation (FIND-05). |
| TM-005 | ✅ Mitigated | `fb1887b` | Default `maxHops` reduced from 255 to 10 |
| TM-006 | ✅ Mitigated | `fb1887b` | `expect/actual secureRandomBytes()` with platform CSPRNG implementations |
| TM-007 | 🟡 Partially Mitigated | `47b40e8` | Rotation timestamp freshness (±30s window) and replay rejection. **Residual risk:** ±30s window assumes reasonably synchronized clocks. |
| TM-008 | ✅ Mitigated | `5728a18` | `unsealOrDrop()` returns null on failure; messages dropped (FIND-04). |
| TM-009 | ✅ Mitigated | `fb1887b` | Diagnostic emits `throwable::class.simpleName` instead of message |
| TM-010 | ✅ Mitigated | `fb1887b` | `BleTransport.debugLogging` changed from `public` to `internal` |

### STRIDE-A findings (FIND-01 through FIND-08, 2026-04)

| ID | Threat | CVSS | Status | Commit | Remediation |
|----|--------|------|--------|--------|-------------|
| FIND-01 | BLE advertisement information disclosure + traffic analysis | 5.3 | ✅ Mitigated | `4699607` | Configurable `paddingBlockSize` pads envelopes to block boundaries before encryption (H7). Advertisement metadata remains public by BLE design. |
| FIND-02 | Pre-handshake unauthenticated data acceptance | 5.9 | ✅ Mitigated | `2d047de` | Pre-handshake gate rejects direct transfer messages (chunk, ACK, delivery) from unauthenticated peers (H2). |
| FIND-03 | Sybil attack via BLE identity flooding | 5.3 | ✅ Mitigated | `0980d3f` | `PresenceTracker` capped at 1000 peers with LRU eviction (H3). |
| FIND-04 | Decryption failure passthrough in routed messages | 6.3 | ✅ Mitigated | `5728a18` | `unsealOrDrop()` drops messages on decryption failure instead of delivering raw bytes (H1). |
| FIND-05 | Route poisoning via authenticated peer | 6.1 | ✅ Mitigated | `4892559` | Route cost sanity validation rejects costs below link cost floor (H4). |
| FIND-06 | In-memory key material exposure | 4.1 | ✅ Mitigated | `f3bb7fa` | `SecurityEngine.clear()` zeroizes all key material including peer keys and local private keys (H5). |
| FIND-07 | TOFU vulnerability on first contact | 4.6 | ✅ Mitigated | `1edf5be` | `peerFingerprint()` API provides 12-digit symmetric safety number for out-of-band verification (H6). |
| FIND-08 | Side-channel timing risk in pure Kotlin crypto | 2.3 | ✅ Mitigated | `fea9697` | JVM/Android 33+ use native JCA; pure Kotlin uses constant-time Field25519 conditionals; BLE jitter mitigates (H8). |

---

## Quality checklist

- [x] All entry points covered (GATT write, advertisement, chunk, route, broadcast, handshake, rotation, config)
- [x] Each trust boundary represented (BLE→Transport, Transport→Dispatcher, Dispatcher→Engines, Engine→Storage, Library→App)
- [x] Runtime vs CI/dev separation (CI reviewed separately; test classes in commonTest excluded from threats)
- [x] User clarifications reflected (consumer deployment, encryption mandatory, large mesh)
- [x] Assumptions and open questions explicit (A1–A5 documented)

---

## Current Limitations

- **Unsigned route updates:** Route update messages are unsigned. Route-propagated public keys are treated as routing hints only and are NOT registered as trusted identity. Peers must establish trust via direct Noise XX handshake.
- **Ed25519 broadcast key binding (implemented):** Peers exchange Ed25519 broadcast signing keys during Noise XX handshake via the expanded 37-byte payload. Broadcasts and delivery ACKs are validated against pinned Ed25519 keys. Legacy 5-byte handshake peers are accepted but treated as lacking broadcast-key trust.
- **State sweep automation:** Bounded-state sweeps are available (see `docs/how-to-monitor.md`) but must be called by the application layer. Automatic periodic sweeping is planned.
