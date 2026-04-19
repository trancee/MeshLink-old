# How to Monitor & Alert

Set up diagnostic monitoring, health snapshots, threshold-based alerting,
memory management, and incident response for production MeshLink deployments.

---

## Real-Time Diagnostic Events

MeshLink emits 23 diagnostic event codes via a Kotlin `Flow`. Start collecting
before calling `start()`:

```kotlin
launch {
    mesh.diagnosticEvents.collect { event ->
        println("[${event.severity}] ${event.code}: ${event.payload}")
    }
}
```

See [API Reference § Diagnostics](api-reference.md#diagnostics) for
`DiagnosticEvent` fields and the
[complete diagnostic code table](api-reference.md#diagnosticcode) with alert
severity classifications.

---

## Mesh Health Snapshots

Query mesh health on-demand or subscribe to periodic snapshots:

```kotlin
// Point-in-time snapshot
val health = mesh.meshHealth()
println("Peers: ${health.connectedPeers}/${health.reachablePeers}, Buffer: ${health.bufferUtilizationPercent}%")

// Continuous health stream
launch {
    mesh.meshHealthFlow.collect { health -> updateDashboard(health) }
}
```

See [API Reference § MeshHealthSnapshot](api-reference.md#meshhealthsnapshot)
for the full field list.

---

## Threshold-Based Alerting

Not all diagnostic events require the same response. Use severity and
per-code thresholds to avoid alert fatigue:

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

For recommended per-code alert levels and thresholds, see the
[API Reference § DiagnosticCode](api-reference.md#diagnosticcode) table (the
"Alert Level" column classifies each code as 🔴 Critical, 🟡 Threshold, or
ℹ️ Log-only).

---

## Memory Management

Call these sweep functions periodically (e.g., every 30–60 seconds) to prevent
unbounded state growth:

```kotlin
mesh.sweep(currentlySeenPeerIds)                     // Remove unseen peers
mesh.sweepStaleTransfers(maxAgeMillis = 60_000L)     // Clean up stale transfers
mesh.sweepStaleReassemblies(maxAgeMillis = 60_000L)  // Clean up stale reassembly buffers
mesh.sweepExpiredPendingMessages()                   // Remove expired pending messages
```

### Reacting to Buffer Pressure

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

`shedMemoryPressure()` aggressively frees memory when under pressure. Returns
a list of shedding action descriptions.

---

## Incident Response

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

## Further Reading

- [API Reference § Diagnostics](api-reference.md#diagnostics) — all 23
  diagnostic codes with alert classifications
- [API Reference § MeshHealthSnapshot](api-reference.md#meshhealthsnapshot) —
  health snapshot fields
- [How to Debug Mesh Issues](how-to-debug.md) — symptom-oriented debugging
  walkthroughs
- [Threat Model](threat-model.md) — security-related diagnostic events

## State Sweep Surfaces

The library exposes several sweep methods that reclaim stale state. Call these
periodically (e.g., every 30–60 seconds) or when memory pressure is detected:

| Component | Sweep Method | What It Reclaims |
|-----------|-------------|------------------|
| `MeshLink` | `sweepStaleTransfers(maxAgeMillis)` | Stale outbound transfers past timeout |
| `MeshLink` | `sweepStaleReassemblies(maxAgeMillis)` | Stale inbound reassembly sessions |
| `MeshLink` | `sweepExpiredPendingMessages()` | Pending messages past TTL |
| `MeshLink` | `sweep(seenPeers)` | Evicted peers + associated routing/delivery/rate state |
| `DeliveryPipeline` | `sweepTombstones()` | Expired tombstone entries |
| `DeliveryPipeline` | `sweepReversePaths(ttlMillis)` | Stale reverse-path relay entries |
| `DeliveryPipeline` | `sweepInboundRateCounts()` | Dormant per-origin rate-limit counters |
| `DeliveryPipeline` | `sweepResolvedDeliveryStates()` | Resolved delivery tracking entries |
| `CutThroughBuffer` | `sweepExpiredSessions(ttlMillis)` | Stale relay sessions past TTL |
| `RateLimiter` | `sweepDormant()` | Empty rate-limiter key entries |
| `RateLimitPolicy` | `sweepDormant()` | Delegates to all 6 rate limiters to evict dormant entries |
| `SecurityEngine` | `sweepStaleRotationTimestamps(activePeers)` | Rotation timestamps for peers no longer in the active set |
| `RoutingEngine` | `sweepPresence(seenPeers)` | Stale peer presence + associated route/dedup/cost caches |

### Shutdown Timeout Diagnostic

If `transport.stopAll()` takes longer than 5 seconds during `MeshLink.stop()`,
a `BLE_STACK_UNRESPONSIVE` diagnostic event is emitted. Monitor for this event
to detect BLE stack hangs on specific devices.

### Nonce Exhaustion

If a transport cipher nonce reaches its maximum value, a `NonceExhaustedException`
is thrown. This is a controlled failure indicating the session must be rekeyed.
In practice, nonce exhaustion requires sending 2^64 frames on a single session,
which is unreachable under normal operation.
