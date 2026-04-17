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

The most commonly tuned fields:

- **`maxMessageSize`** — largest expected payload in bytes (default: 10,000; use `largePayloadHighThroughput` preset for 100 KB)
- **`maxHops`** — limit to 3–5 for latency-sensitive apps (default: 10)
- **`broadcastTtl`** — hop limit for broadcast propagation (default: 2, range: 1–`maxHops`)
- **`routeCacheTtlMillis`** — increase for stable meshes, decrease for mobile (default: 300,000)
- **`rateLimitMaxSends`** — outbound rate limit per window (default: 60; `0` = disabled)
- **`l2capEnabled`** — high-throughput L2CAP mode with GATT fallback (default: true)
- **`trustMode`** — key pinning policy: `SOFT_REPIN` (auto-accept key changes, default) or `STRICT` (reject key changes)
- **`deliveryAckEnabled`** — send signed delivery ACKs for received messages (default: true)
- **`diagnosticsEnabled`** — enable the diagnostic event stream (default: true; zero overhead when disabled)
- **`customPowerMode`** — override automatic battery-based power mode (default: null = automatic)
- **`pendingMessageTtlMillis`** — TTL for queued outbound messages (default: 0 = never expire)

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

## Platform-Specific BLE Notes

### Android

- **BLE advertisement payload:** The 16-byte advertisement payload is encoded
  as a second 128-bit service UUID alongside the 32-bit advertisement UUID
  (`0x4d455348` = `"MESH"`) via `GattConstants.payloadToUuid()`. Both fit in a
  single 27-byte ad packet (flags 3B + 32-bit UUID 6B + 128-bit data UUID 18B).
  No scan response is used. The 32-bit UUID is used for scan filtering;
  the 128-bit UUID carries version, power mode, mesh hash, and key hash.
- **Permissions:** Android 12+ requires `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`,
  `BLUETOOTH_ADVERTISE`, and `ACCESS_FINE_LOCATION` runtime permissions.
  Android 8–11 (API 26–30) requires `BLUETOOTH`, `BLUETOOTH_ADMIN`, and
  `ACCESS_FINE_LOCATION`. Declare all in `AndroidManifest.xml` with
  `maxSdkVersion="30"` on legacy permissions. Pre-grant in CI via
  `adb shell pm grant`.
- **Scan filter fallback:** BLE scanning starts with hardware UUID filters for
  power efficiency. If inbound GATT connections arrive from peers the scanner
  hasn't found (broken firmware UUID matching on OnePlus 6, some Samsung
  models), the scanner restarts without hardware filters and applies software
  UUID filtering. This is transparent to the consuming app.
- **GATT write retry:** Write failures are retried up to 3 times with
  exponential backoff (100ms, 200ms, 400ms) before emitting `SEND_FAILED`.
- **GATT peer ID framing:** Every GATT write is prefixed with the sender's
  12-byte peer ID. This is required because Android uses different Resolvable
  Private Addresses (RPAs) for advertising vs. GATT connections — the BLE
  address seen by the scanner differs from the address in
  `onCharacteristicWriteRequest`. The peer ID prefix allows the receiver to
  identify the sender without relying on BLE addresses. The framing is applied
  and stripped transparently by the transport layer.
- **GATT server permissions:** `openGattServer()` and `getConnectedDevices()`
  can throw `SecurityException` if `BLUETOOTH_CONNECT` is not granted. The
  transport catches these and logs a warning — the mesh starts in a degraded
  state (no GATT server) and recovers when permissions are granted and the
  mesh is restarted.
- **GATT write type:** The transport uses write-without-response (ATT Write
  Command) for all GATT writes. This avoids ATT response timeouts when
  communicating with BlueZ-based GATT servers (Linux/JVM) where dbus-java's
  method return can be delayed. MeshLink's protocol layer (SACK, delivery ACK)
  provides its own reliability. Write characteristics declare both `write` and
  `write-without-response` flags on all platforms.

### iOS

- **Bluetooth permission:** The system Bluetooth permission dialog appears when
  the app first accesses CoreBluetooth (on `start()`). This is a one-time
  dialog per app install.
- **GATT peer ID framing:** Same as Android — every GATT write carries a
  12-byte sender peer ID prefix. On iOS, CoreBluetooth assigns different
  identifiers for peripheral (scan) and central (GATT connection) roles, so
  BLE-address-based sender lookup is unreliable. The peer ID framing solves
  this identically to Android.
- **BLE advertisement service data:** The `kCBAdvDataServiceData` dictionary
  must use `CBUUID.UUIDString` (NSString) keys, not `CBUUID` objects.
  CoreBluetooth's internal XPC serialization calls `UTF8String` on dictionary
  keys; `CBUUID` does not implement this selector.
- **GATT write characteristics:** Data write characteristics must include
  `CBCharacteristicPropertyWrite` (not just `WriteWithoutResponse`) for the
  `didReceiveWriteRequests` delegate to fire on incoming writes.

### L2CAP Wiring (All Platforms)

L2CAP Connection-Oriented Channels provide higher throughput than GATT
(1024–8192 byte chunks vs 244–512 byte GATT MTU). MeshLink negotiates L2CAP
during the Noise XX handshake — both peers exchange capability flags and a PSM
(Protocol/Service Multiplexer). After the handshake, the data plane upgrades
to L2CAP automatically if both peers support it.

To enable L2CAP, pass an `l2capChannelFactory` when constructing `MeshLink`:

**Android:**
```kotlin
val transport = AndroidBleTransport(context)
val mesh = MeshLink(
    transport = transport,
    config = config,
    crypto = CryptoProvider(),
    l2capChannelFactory = { peerId, psm ->
        val device = transport.resolveBluetoothDevice(peerId) ?: return@MeshLink null
        AndroidL2capChannel.connect(device, psm, scope)
    }
)
```

**iOS (via MeshLinkFactory — wired automatically):**
```swift
// MeshLinkFactory.shared.create() wires L2CAP automatically.
// It calls IosBleTransport.openL2capChannel(peerId, psm) which
// bridges CBPeripheral.openL2CAPChannel to a Kotlin coroutine.
let meshLink = MeshLinkFactory.shared.create(config: config)
```

**Linux (native):**
```kotlin
val transport = LinuxBleTransport()
val mesh = MeshLink(
    transport = transport,
    config = config,
    crypto = CryptoProvider(),
    l2capChannelFactory = { peerId, psm ->
        val addr = transport.resolveBleAddress(peerId) ?: return@MeshLink null
        LinuxL2capChannel.connect(bdaddr = addr, psm = psm, scope = scope)
    }
)
```

When `l2capChannelFactory` is `null` (the default), all data is sent over GATT
characteristics. GATT always works as a fallback even when L2CAP is enabled.

**JVM (Linux, via Panama FFI):**
```kotlin
val transport = JvmBleTransport()
val mesh = MeshLink(
    transport = transport,
    config = config,
    crypto = CryptoProvider(),
    l2capChannelFactory = { peerId, psm ->
        val addr = transport.resolveBleAddress(peerId) ?: return@MeshLink null
        JvmL2capChannel.connect(bdaddr = addr, psm = psm, scope = scope)
    }
)
```

The JVM L2CAP channel uses Java 21's Foreign Function & Memory API (Panama FFI)
to call Linux kernel `socket()`/`connect()`/`read()`/`write()` with
`AF_BLUETOOTH`/`BTPROTO_L2CAP`. Requires `--enable-native-access=ALL-UNNAMED`
JVM flag. **Linux-only** — on macOS/Windows, `JvmL2capChannel.connect()` returns
`null` and MeshLink uses GATT automatically.

> **Why not BlueZ D-Bus?** BlueZ's D-Bus API does not expose BLE L2CAP CoC
> channels. The D-Bus API covers GATT, advertising, and device management,
> but L2CAP CoC requires direct kernel sockets (`BTPROTO_L2CAP` +
> `SOCK_SEQPACKET`). This applies to both the native Linux transport and
> the JVM transport.
