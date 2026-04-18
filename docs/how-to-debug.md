# How to Debug Mesh Issues

Practical steps for diagnosing common MeshLink problems. Each section starts
with a symptom and walks through the investigation.

---

## Messages Not Arriving

### Step 1: Check Lifecycle State

```kotlin
println("State: ${mesh.state}")  // Must be RUNNING
```

If the state is `UNINITIALIZED`, `STOPPED`, or `TERMINAL`, messages cannot
flow. Call `start()` and check the `Result`:

```kotlin
mesh.start().onFailure { error ->
    println("Start failed: ${error.message}")
}
```

### Step 2: Verify Peer Discovery

```kotlin
launch {
    mesh.peers.collect { event ->
        when (event) {
            is PeerEvent.Found -> println("Found: ${event.peerId.toHex()}")
            is PeerEvent.Lost -> println("Lost: ${event.peerId.toHex()}")
        }
    }
}
```

If no `PeerEvent.Found` events arrive, the devices are not discovering each
other. Check:

- **Both devices are in BLE range** (typically < 30m)
- **Both devices have started** their mesh (`state == RUNNING`)
- **App ID matches** — if `appId` is set, both devices must use the same value
- **Bluetooth permissions** are granted (see
  [Platform Notes § Android](platform-notes.md#android))

### Step 3: Check for Route

```kotlin
val detail = mesh.peerDetail(recipientHex)
println("Route next-hop: ${detail?.routeNextHop}")
println("Route cost: ${detail?.routeCost}")
```

If `routeNextHop` is `null`, no route exists to the destination. For
multi-hop scenarios, ensure intermediate peers are running and discoverable.

### Step 4: Inspect Diagnostic Events

```kotlin
launch {
    mesh.diagnosticEvents.collect { event ->
        println("[${event.severity}] ${event.code}: ${event.payload}")
    }
}
```

Look for these codes:

| Code | Meaning | Action |
|------|---------|--------|
| `RATE_LIMIT_HIT` | Outbound rate limit triggered | Reduce send frequency or increase `rateLimitMaxSends` |
| `SEND_FAILED` | Transport-level write failure | Check BLE connection, permissions |
| `DECRYPTION_FAILED` | AEAD authentication failed | Key mismatch — check handshake completion |
| `MALFORMED_DATA` | Wire format parsing failed | Protocol version mismatch or corrupted data |
| `APP_ID_REJECTED` | App ID filter mismatch | Ensure both devices use the same `appId` |
| `HOP_LIMIT_EXCEEDED` | Message exceeded `maxHops` | Increase `maxHops` or reduce mesh depth |
| `LOOP_DETECTED` | Message loop detected | Routing issue — check for duplicate peer IDs |

### Step 5: Check Send Result

```kotlin
val result = mesh.send(recipientId, payload)
result.onFailure { error ->
    println("Send rejected: ${error.message}")
    // Common reasons: rate-limited, buffer full, circuit breaker open, no route
}
result.onSuccess { sendResult ->
    when (sendResult) {
        is SendResult.Sent -> println("Sending: ${sendResult.messageId}")
        is SendResult.Queued -> println("Queued: ${sendResult.reason}")
        // ROUTE_PENDING = waiting for route discovery
        // PAUSED = mesh is paused
    }
}
```

---

## Delivery ACKs Not Arriving

### Step 1: Verify the Recipient Is Consuming Messages

The recipient must collect the `messages` flow for delivery ACKs to fire:

```kotlin
// On the recipient
launch { mesh.messages.collect { /* process message */ } }
```

If no one collects `messages`, the delivery ACK is never sent.

### Step 2: Check `deliveryAckEnabled`

```kotlin
val config = meshLinkConfig {
    deliveryAckEnabled = true  // default — but verify
}
```

### Step 3: Monitor Transfer Failures

```kotlin
launch {
    mesh.transferFailures.collect { failure ->
        println("Failed: ${failure.messageId} — ${failure.reason}")
    }
}
```

See [API Reference § DeliveryOutcome](api-reference.md#deliveryoutcome) for
the full list of failure reasons.

---

## High Buffer Utilization

### Step 1: Check Health Snapshot

```kotlin
val health = mesh.meshHealth()
println("Buffer: ${health.bufferUtilizationPercent}%")
println("Active transfers: ${health.activeTransfers}")
println("Relay queue: ${health.relayQueueSize}")
```

### Step 2: Sweep Stale State

Call these periodically (e.g., every 30–60 seconds):

```kotlin
mesh.sweepStaleTransfers(maxAgeMillis = 60_000L)
mesh.sweepStaleReassemblies(maxAgeMillis = 60_000L)
mesh.sweepExpiredPendingMessages()
```

### Step 3: React to Buffer Pressure Diagnostics

```kotlin
launch {
    mesh.diagnosticEvents
        .filter { it.code == DiagnosticCode.BUFFER_PRESSURE }
        .collect {
            println("⚠️ Buffer pressure — shedding load")
            mesh.shedMemoryPressure()
        }
}
```

---

## Encryption Failures

### Step 1: Verify CryptoProvider Is Supplied

```kotlin
val mesh = MeshLink(
    transport = transport,
    config = config,
    crypto = CryptoProvider(),  // Required when requireEncryption = true (default)
)
```

Without a `CryptoProvider`, `start()` fails.

### Step 2: Verify Handshake Completed

```kotlin
val peerKey = mesh.peerPublicKey(peerIdHex)
if (peerKey == null) {
    println("Handshake not completed with $peerIdHex")
}
```

If the handshake hasn't completed, wait for the `HANDSHAKE_EVENT` diagnostic
or check for `DECRYPTION_FAILED` events.

### Step 3: Check Trust Mode

In `STRICT` mode, a peer whose key has changed is rejected until you
explicitly re-pin:

```kotlin
launch {
    mesh.keyChanges.collect { event ->
        println("Key changed for ${event.peerId.toHex()}")
        // In STRICT mode, call repinKey() to accept the new key:
        mesh.repinKey(event.peerId.toHex())
    }
}
```

---

## Power Mode Issues

### Check Current Power Mode

```kotlin
val health = mesh.meshHealth()
println("Power mode: ${health.powerMode}")
```

### Override Automatic Mode

```kotlin
// Lock to PERFORMANCE mode (ignores battery level)
mesh.setCustomPowerMode(PowerMode.PERFORMANCE)

// Resume automatic battery-based mode
mesh.setCustomPowerMode(null)
```

### Report Battery State

MeshLink cannot read battery level automatically on all platforms. Call
`updateBattery()` on battery change broadcasts:

```kotlin
mesh.updateBattery(batteryPercent = 45, isCharging = false)
```

---

## Further Reading

- [API Reference § Diagnostics](api-reference.md#diagnostics) — all 22
  diagnostic codes with alert classifications
- [API Reference § MeshHealthSnapshot](api-reference.md#meshhealthsnapshot) —
  health snapshot fields
- [API Reference § DeliveryOutcome](api-reference.md#deliveryoutcome) —
  failure reasons
- [How to Monitor & Alert](how-to-monitor.md) — threshold-based alerting and
  incident response
- [Threat Model](threat-model.md) — security-related diagnostic events
