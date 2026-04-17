# MeshLink Integration Guide

A practical guide for integrating MeshLink into your Android, iOS, or macOS
application.

---

## Quick Start

For a step-by-step introduction, see the [Tutorial](tutorial.md). For the
basic create → start → send → stop flow, see the
[README Quick Start](../README.md#quick-start). This guide covers dependency
setup, advanced configuration, and integration patterns.

## Dependencies

**Gradle (Android / KMP)**

```kotlin
// settings.gradle.kts
include(":meshlink")

// app/build.gradle.kts
dependencies {
    implementation(project(":meshlink"))
}
```

**Swift Package Manager (iOS / macOS)** — build the XCFramework, then add the
repository root as a local SPM dependency (`Package.swift` declares a binary
target pointing to the built XCFramework):

```bash
./gradlew :meshlink:assembleMeshLinkXCFramework
```

See the [API Reference § Constructor](api-reference.md#constructor) for the
full `MeshLink` constructor parameter table.

---

## Configuration

MeshLink ships sensible defaults, but every parameter is tunable via
`MeshLinkConfig`. Use the DSL builder or a preset.

### Using the DSL Builder

```kotlin
import io.meshlink.config.meshLinkConfig

val config = meshLinkConfig {
    maxMessageSize = 50_000
    maxHops = 5u
    advanced {
        routeCacheTtlMillis = 120_000L
        keepaliveIntervalMillis = 30_000L
    }
}
```

Public parameters (e.g., `maxMessageSize`, `maxHops`) are set directly on the
builder. Internal protocol parameters live in the `advanced { }` block. For
backward compatibility, internal parameters can also be set directly on the
builder without the `advanced` wrapper.

See [API Reference § Configuration](api-reference.md#fields) for the complete
field list with defaults and descriptions.

### Using a Preset

Four presets cover common scenarios. Each accepts an optional override block.
See the [API Reference § Presets](api-reference.md#presets) for the full
comparison table.

```kotlin
val chatConfig = MeshLinkConfig.smallPayloadLowLatency {
    routeCacheTtlMillis = 30_000L
}
val fileConfig = MeshLinkConfig.largePayloadHighThroughput()
val powerConfig = MeshLinkConfig.minimalResourceUsage()
val sensorConfig = MeshLinkConfig.minimalOverhead()
```

### Key Configuration Fields

The most commonly tuned fields (see
[API Reference § Fields](api-reference.md#fields) for the complete list with
defaults and descriptions):

- **`maxMessageSize`** — largest expected payload in bytes (default: 10,000)
- **`maxHops`** — limit to 3–5 for latency-sensitive apps (default: 10)
- **`broadcastTtl`** — hop limit for broadcast propagation (default: 2)
- **`trustMode`** — `SOFT_REPIN` (default) or `STRICT`
- **`compressionEnabled`** — raw DEFLATE payload compression (default: true)

#### Compression

MeshLink compresses payloads with raw DEFLATE (RFC 1951) before encryption
(compress-then-encrypt). Each payload gets a 1-byte envelope prefix: `0x00`
(uncompressed, below threshold) or `0x01` + compressed data.

Disable (`compressionEnabled = false`) if payloads are already compressed
(e.g., JPEG, protobuf). Tune `compressionMinBytes` (default: 128) for your
payload profile.

### Validating Configuration

```kotlin
val violations = meshLinkConfig { mtu = 10 }.validate()
violations.forEach { println("⚠️ $it") }  // "mtu must be > 21 (chunk header size)"
```

---

## Sending & Receiving Messages

### Message Lifecycle

```mermaid
flowchart LR
    Send["App calls\nsend()"] --> Policy{"Rate limit?\nBuffer full?"}
    Policy -->|Fail| Err["Result.failure"]
    Policy -->|Pass| Encrypt["Noise K\nE2E encrypt"]
    Encrypt --> Chunk["Chunk into\nMTU segments"]
    Chunk --> HopEnc["Noise XX\nhop-by-hop"]
    HopEnc --> BLE["BLE\ntransmit"]
    BLE --> Relay{"Recipient\nin range?"}
    Relay -->|Yes| Dest["Recipient\ndecrypts"]
    Relay -->|No| Fwd["Relay peers\nforward hop-by-hop"]
    Fwd --> Dest
    Dest --> App["messages\nFlow emits"]
    Dest --> ACK["Delivery\nACK"]
    ACK --> Confirm["deliveryConfirmations\nFlow emits"]
```

### Unicast Messages

```kotlin
val result = mesh.send(
    recipient = peerIdBytes,
    payload = data,
)

result.onSuccess { sendResult ->
    when (sendResult) {
        is SendResult.Sent -> println("Sending message ${sendResult.messageId}")
        is SendResult.Queued -> println("Queued: ${sendResult.reason} (${sendResult.messageId})")
    }
}.onFailure { error ->
    println("Send failed: ${error.message}")
}
```

### Tracking Delivery

```kotlin
launch { mesh.deliveryConfirmations.collect { println("✅ Delivered: $it") } }

launch {
    mesh.transferProgress.collect { p ->
        println("📤 ${p.messageId}: ${(p.fraction * 100).toInt()}% (${p.chunksAcked}/${p.totalChunks})")
    }
}

launch { mesh.transferFailures.collect { println("❌ ${it.messageId}: ${it.reason}") } }
```

See [API Reference § DeliveryOutcome](api-reference.md#deliveryoutcome) for
specific failure reasons.

---

## Broadcast Messaging

Broadcast messages are sent to all reachable peers within a hop radius.
They are **not encrypted** (by design — any peer can read them).

```kotlin
val result = mesh.broadcast(
    payload = "Emergency alert!".encodeToByteArray(),
    maxHops = 3u,
)
// Broadcasts arrive on the same `messages` flow as unicast messages
```

> **Tip:** Use `broadcastRateLimitPerMin` to prevent broadcast storms.

---

## Multi-Hop Routing

MeshLink uses Babel (RFC 8966, adapted for BLE) for loop-free routing.
Routes are propagated automatically via Hello/Update messages — no
configuration is needed.

### How Route Propagation Works

When a peer discovers a new neighbor (via BLE advertisement):
1. The peer sends a **Hello** message to the neighbor.
2. The neighbor responds with **Update** messages for all known routes.
3. Each Update carries the destination's public key for E2E encryption.
4. Routes are accepted only if they pass the **feasibility condition**
   (metric < feasibility distance), guaranteeing loop-freedom.

If no proactive route exists when `send()` is called, a fallback route
discovery floods a Hello to all neighbors, triggering Update responses
that install the needed route (typically 1–3 seconds for ≤ 5 hops).

```mermaid
sequenceDiagram
    participant A as Peer A
    participant B as Peer B (relay)
    participant C as Peer C

    Note over A,B: A discovers B via BLE
    A->>B: Hello (seqNo=1)
    Note over B: New neighbor → send routes
    B->>A: Update(dest=C, metric=1, key=C_pub)
    Note over A: Route installed: C via B

    A->>B: RoutedMessage(dest=C, encrypted)
    B->>C: Forward (re-encrypted)
    C-->>B: DeliveryACK
    B-->>A: DeliveryACK
```

### Route Cache Tuning

```kotlin
val config = meshLinkConfig {
    routeCacheTtlMillis = 120_000L            // Cache routes for 2 minutes (stable mesh)
    routeDiscoveryTimeoutMillis = 10_000L     // Allow 10s for discovery in large meshes
    maxHops = 5u                              // Limit message forwarding to 5 hops
}
```

### Manual Route Injection

```kotlin
mesh.addRoute(
    destination = "peer-hex-id",
    nextHop = "neighbor-hex-id",
    cost = 1.5,
    sequenceNumber = 1u,
)
```

### Route Cost

Routes are ranked by composite cost
(`rssiBase × lossMultiplier × freshnessPenalty + stabilityPenalty`),
considering RSSI, packet loss rate, freshness, and stability.

---

## Power Mode Management

MeshLink automatically adjusts BLE behavior based on battery level.

```kotlin
mesh.updateBattery(batteryPercent = 72, isCharging = false)
```

### Three Power Tiers

| Mode          | Battery     | Adv Interval | Scan Duty | Max Concurrent Transfers |
|---------------|-------------|--------------|-----------|--------------------------|
| PERFORMANCE   | > 80%       | 250 ms       | 80%       | 8                        |
| BALANCED      | 30% – 80%   | 500 ms       | 50%       | 4                        |
| POWER_SAVER   | < 30%       | 1000 ms      | 17%       | 1                        |

Thresholds are configurable via `powerModeThresholds` (default: `[80, 30]`).
Downward transitions are delayed by 30 seconds (hysteresis) to prevent rapid
mode flapping. Upward transitions and charging are immediate.

### Chunk Size Adaptation

| Mode        | Max Chunk Payload |
|-------------|-------------------|
| PERFORMANCE | 8,192 bytes       |
| BALANCED    | 4,096 bytes       |
| POWER_SAVER | 1,024 bytes       |

The effective chunk size is `min(modeMax, mtu - 17)`.

---

## BLE Connection Establishment

When MeshLink discovers a new peer, the following steps occur before
the link is usable:

```mermaid
sequenceDiagram
    participant C as Central (initiator)
    participant P as Peripheral (responder)

    C->>P: BLE Connect (10s timeout)
    P-->>C: Connection established

    C->>P: MTU Negotiation
    P-->>C: Negotiated MTU (reject if < 100B)

    C->>P: GATT Service Discovery (10s timeout)
    P-->>C: MeshLink service + characteristics

    rect rgb(230, 240, 255)
        Note over C,P: Noise XX Handshake (8s timeout)
        C->>P: Message 1 (ephemeral key)
        P->>C: Message 2 (version + capability + PSM)
        C->>P: Message 3 (version + capability + PSM)
        Note over C,P: Mutual authentication complete
    end

    opt Both support L2CAP
        P->>C: PSM via GATT Control
        C->>P: Open L2CAP channel
        Note over C,P: Data plane upgraded to L2CAP
    end

    Note over C,P: Encrypted session ready
```

**Total budget:** 23 seconds maximum from scan to encrypted session.
Failure at any step disconnects the peer. See
[Design §5](design.md) for full details.

---

## Encryption & Trust

MeshLink provides two layers of encryption when a `CryptoProvider` is supplied.

```mermaid
flowchart LR
    subgraph E2E["End-to-End (Noise K)"]
        direction LR
        S["Sender"] -.->|"sealed payload\n(only recipient reads)"| R["Recipient"]
    end
    subgraph H2H1["Hop-by-Hop"]
        direction LR
        S2["Sender"] -->|"Noise XX"| Relay["Relay"]
    end
    subgraph H2H2["Hop-by-Hop"]
        direction LR
        Relay2["Relay"] -->|"Noise XX"| R2["Recipient"]
    end
```

### Enabling Encryption

```kotlin
val mesh = MeshLink(
    transport = transport,
    config = config,
    crypto = CryptoProvider(),
    trustStore = TrustStore(mode = TrustMode.STRICT),
)
```

### Encryption Layers

| Layer               | Protocol    | Scope            | Purpose                            |
|---------------------|-------------|------------------|------------------------------------|
| Hop-by-hop          | Noise XX    | Per BLE link     | Session keys, mutual authentication, forward secrecy |
| End-to-end          | Noise K     | Per message      | Sender-authenticated encryption with ephemeral keys  |

**Noise XX** — automatic handshake on peer discovery producing ChaCha20-Poly1305
session keys. **Noise K** — each unicast is sealed with an ephemeral X25519 key
pair; ephemeral keys are discarded after use (per-message forward secrecy).

### Trust Modes

| Mode          | Behavior on Key Change                          |
|---------------|------------------------------------------------|
| `SOFT_REPIN` (default) | Accept new key and re-pin; emit `KeyChangeEvent`|
| `STRICT`      | Reject the peer; emit `KeyChangeEvent`          |

### Monitoring Key Changes

```kotlin
launch {
    mesh.keyChanges.collect { event ->
        println("⚠️ ${event.peerId.toHex()} rotated: ${event.previousKey.toHex()} → ${event.newKey.toHex()}")
    }
}
```

### Identity & Key Management

```kotlin
mesh.rotateIdentity().onSuccess {
    println("New key: ${mesh.localPublicKey?.toHex()}")
}

val myKey = mesh.localPublicKey            // Local Ed25519 public key
val peerKey = mesh.peerPublicKey("abcd...") // Peer's public key from handshake
val broadcastKey = mesh.broadcastPublicKey  // Key for broadcast verification
```

### Peer Verification (Safety Numbers)

MeshLink provides a safety number API for out-of-band peer verification,
mitigating TOFU’s first-contact vulnerability:

```kotlin
val safetyNumber = mesh.peerFingerprint(peerIdHex)
if (safetyNumber != null) {
    // Display to user: "Verify this number matches the other device: 483920175638"
    showVerificationDialog(safetyNumber)
}
```

The 12-digit numeric string is symmetric (both sides compute the same
number) and derived from SHA-256 of both peers’ public keys.

### Traffic Analysis Resistance

Enable message padding to defeat size-based traffic analysis:

```kotlin
val config = meshLinkConfig {
    advanced {
        paddingBlockSize = 64  // pad payloads to 64-byte blocks before encryption
    }
}
```

When enabled, all payload envelopes are padded to the next block boundary
before E2E encryption. An observer cannot distinguish a 10-byte sensor
reading from a 50-byte chat message — both appear as 64-byte ciphertext.

See [Threat Model](threat-model.md) for the full security analysis.

---

## Diagnostics & Monitoring

### Real-Time Diagnostic Events

```kotlin
launch {
    mesh.diagnosticEvents.collect { event ->
        println("[${event.severity}] ${event.code}: ${event.payload}")
    }
}
```

See [API Reference § Diagnostics](api-reference.md#diagnostics) for
`DiagnosticEvent` fields and the complete list of 22 diagnostic codes.

### Mesh Health Snapshots

```kotlin
val health = mesh.meshHealth()
println("Peers: ${health.connectedPeers}/${health.reachablePeers}, Buffer: ${health.bufferUtilizationPercent}%")

launch {
    mesh.meshHealthFlow.collect { health -> updateDashboard(health) }
}
```

See [API Reference § MeshHealthSnapshot](api-reference.md#meshhealthsnapshot)
for the full field list.

### Memory Management

```kotlin
mesh.sweep(currentlySeenPeerIds)                     // Remove unseen peers
mesh.sweepStaleTransfers(maxAgeMillis = 60_000L)     // Clean up stale transfers
mesh.sweepStaleReassemblies(maxAgeMillis = 60_000L)  // Clean up stale reassembly buffers
mesh.sweepExpiredPendingMessages()                   // Remove expired pending messages
mesh.shedMemoryPressure()                            // Emergency memory pressure relief
```

### Monitoring & Alerting Guidance

MeshLink emits 22 diagnostic codes via `diagnosticEvents`. The table below
classifies them by recommended alert action for production deployments.

#### Alert Immediately (CRITICAL)

| Code | Meaning | Recommended Action |
|------|---------|--------------------|
| `DUPLICATE_IDENTITY` | Two peers share the same key hash — possible Sybil attack or key collision | Log peer IDs, alert operator, consider blacklisting if persistent |
| `BLE_STACK_UNRESPONSIVE` | Platform BLE stack is not responding | Restart BLE subsystem; if recurring, restart the app |
| `DECRYPTION_FAILED` | E2E or hop-by-hop decryption failed — possible tampering or key mismatch | Log sender ID; if sustained from one peer, investigate key compromise |

#### Alert on Threshold (WARNING)

| Code | Threshold | Meaning |
|------|-----------|--------|
| `REPLAY_REJECTED` | > 10/min from one sender | Possible replay attack or severely reordered transport |
| `RATE_LIMIT_HIT` | > 5/min | A peer or the local node is being rate-limited — may indicate flood |
| `BUFFER_PRESSURE` | Any occurrence | Outbound buffer is near capacity — messages may be dropped |
| `MEMORY_PRESSURE` | Any occurrence | Memory shedding was triggered — mesh is under resource stress |
| `NEXTHOP_UNRELIABLE` | > 3 in 5 min | A route's next hop is failing frequently — route may be stale |
| `LOOP_DETECTED` | Any occurrence | A routing loop was detected and the message was dropped |
| `HOP_LIMIT_EXCEEDED` | > 5/min | Messages are being dropped at the hop limit — mesh may be too deep |

#### Log Only (INFO)

| Code | Purpose |
|------|--------|
| `ROUTE_CHANGED` | Routing table updated — normal during topology changes |
| `PEER_PRESENCE_EVICTED` | Stale peer removed from presence table |
| `TRANSPORT_MODE_CHANGED` | Switched between GATT and L2CAP |
| `L2CAP_FALLBACK` | L2CAP channel failed, fell back to GATT |
| `GOSSIP_TRAFFIC_REPORT` | Periodic routing traffic statistics |
| `HANDSHAKE_EVENT` | Noise XX handshake started/completed/failed |
| `LATE_DELIVERY_ACK` | Delivery ACK arrived after transfer was already completed |
| `SEND_FAILED` | A send operation failed (already reported via `Result`) |
| `DELIVERY_TIMEOUT` | Delivery confirmation not received within timeout |
| `APP_ID_REJECTED` | Message rejected due to app ID mismatch |
| `UNKNOWN_MESSAGE_TYPE` | Received an unrecognized wire message type |
| `MALFORMED_DATA` | Received a message that failed wire format parsing |

#### Example: Threshold-Based Alerting

```kotlin
val recentCounts = mutableMapOf<DiagnosticCode, Int>()

launch {
    mesh.diagnosticEvents.collect { event ->
        when (event.severity) {
            Severity.ERROR, Severity.FATAL -> sendAlert(event)
            Severity.WARN -> {
                val count = recentCounts.merge(event.code, 1) { a, _ -> a + 1 } ?: 1
                if (count > thresholdFor(event.code)) sendAlert(event)
            }
            else -> log(event)
        }
    }
}
```

### Incident Response

When diagnostic alerts fire in production, use the following triage guide:

| Scenario | Symptoms | Response |
|----------|----------|----------|
| **Sybil attack** | `DUPLICATE_IDENTITY` sustained from multiple addresses | Rotate your identity (`rotateIdentity()`), alert users to verify peer fingerprints via `peerFingerprint()` |
| **Replay flood** | `REPLAY_REJECTED` burst from one peer ID | The replay guard is working — no data is compromised. If the peer is legitimate, they may have a stale counter (app restart). Monitor for resolution. |
| **BLE stack hang** | `BLE_STACK_UNRESPONSIVE` followed by no peer events | Call `stop()` then `start()` to reset the BLE stack. On Android, the platform may require a Bluetooth toggle. |
| **Route blackhole** | `NEXTHOP_UNRELIABLE` + messages not arriving | Check `meshHealth()` for `reachablePeers`. Routes self-heal via Babel; if persistent, the next-hop peer may have left the mesh. |
| **Memory exhaustion** | `MEMORY_PRESSURE` + `BUFFER_PRESSURE` | Call `shedMemoryPressure()`, increase `bufferCapacity` in config, or reduce `maxMessageSize`. Consider lowering `relayQueueCapacity` if relaying is heavy. |
| **Key compromise suspected** | Unexpected `KeyChangeEvent` for a known peer | Verify the peer's identity out-of-band using `peerFingerprint()`. In `STRICT` trust mode, call `repinKey()` only after verification. |

---

## Error Handling

MeshLink uses Kotlin `Result` for operations that can fail:

```kotlin
mesh.start().onFailure { error ->
    // Handle startup failure (e.g., BLE unavailable)
}

mesh.send(recipient, payload).onFailure { error ->
    // Rate-limited, circuit breaker tripped, buffer full, etc.
}

mesh.rotateIdentity().onFailure { error ->
    // Crypto not enabled, etc.
}
```

See [API Reference § Lifecycle States](api-reference.md#lifecycle-states)
for the full 6-state lifecycle and transition rules.

---

## Best Practices

### General

- **Validate config** — call `config.validate()` during development.
- **Collect all flows** — launch collectors for `messages`, `peers`,
  `transferFailures`, and `diagnosticEvents` before calling `start()`.
- **Use presets** — start with a preset and override only what you need.

### Performance

- **Set `maxHops` realistically** — limit to 3–5 for chat apps.
- **Tune route cache TTL** — increase for stable meshes, decrease for mobile.
- **Report battery state** — call `updateBattery()` on battery change
  broadcasts so MeshLink can adapt automatically.
- **Sweep periodically** — call `sweepStaleTransfers()` and
  `sweepStaleReassemblies()` on a timer (e.g., every 30–60 s).

### Security

- **Always provide a `CryptoProvider`** in production. Without it, `start()`
  fails by default (`requireEncryption = true`).
- **Use `TrustMode.STRICT`** for high-security deployments. Default
  `SOFT_REPIN` prioritizes usability for casual apps.
- **Verify peers on first contact** — call `peerFingerprint()` and display
  the 12-digit safety number for out-of-band comparison.
- **Monitor `keyChanges`** — alert users when a peer's key changes unexpectedly.
- **Enable padding** — set `paddingBlockSize = 64` in privacy-sensitive
  deployments to defeat size-based traffic analysis.
- **Tune rate limiting** — adjust for your use case; set to `0` to disable.
- **Use `cryptoDispatcher = Dispatchers.Default`** in production to offload
  Noise K seal/unseal to a background thread pool.

### Resource Management

- **Set `pendingMessageTtlMillis`** — prevents unbounded growth of the pending
  message queue.
- **Monitor `bufferUtilizationPercent`** — react before hitting capacity.
- **Handle `BUFFER_PRESSURE` diagnostics** — shed load or pause sending when
  buffer is above 80%.
- **Configure `circuitBreakerMaxFailures`** — automatically stop sending to
  persistently failing peers.

## Platform-Specific Notes

For detailed platform-specific BLE behavior (Android permissions, GATT quirks,
iOS background limits, advertisement encoding), see
[Platform Notes](platform-notes.md).

For L2CAP wiring instructions per platform (Android, iOS, Linux, JVM), see
[Platform Notes § L2CAP Wiring](platform-notes.md#l2cap-wiring-all-platforms).
