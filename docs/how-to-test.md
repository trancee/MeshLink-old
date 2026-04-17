# How to Test with VirtualMeshTransport

Write automated tests for your MeshLink integration using the in-memory BLE
simulator — no hardware required.

---

## Setup

`VirtualMeshTransport` lives in `commonTest` and is available to any test in
the MeshLink module. Import it alongside the standard test toolkit:

```kotlin
import io.meshlink.MeshLink
import io.meshlink.config.meshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.transport.VirtualMeshTransport
import io.meshlink.transport.LinkProperties
import io.meshlink.util.toHex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
```

---

## Create a Two-Peer Test

```kotlin
import io.meshlink.MeshLink
import io.meshlink.config.meshLinkConfig
import io.meshlink.transport.VirtualMeshTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
@Test
fun twoDevicesExchangeMessages() = runTest {
    val aliceId = ByteArray(12) { (0xA0 + it).toByte() }
    val bobId   = ByteArray(12) { (0xB0 + it).toByte() }

    val tAlice = VirtualMeshTransport(aliceId)
    val tBob   = VirtualMeshTransport(bobId)
    tAlice.linkTo(tBob)

    val config = meshLinkConfig {
        requireEncryption = false
        keepaliveIntervalMillis = 0L      // Prevents advanceUntilIdle() from hanging
        deliveryTimeoutMillis = 0L        // Prevents unexpected timer fires
    }

    val alice = MeshLink(tAlice, config, coroutineContext)
    val bob   = MeshLink(tBob, config, coroutineContext)
    alice.start(); bob.start()
    advanceUntilIdle()

    // Trigger discovery
    tAlice.simulateDiscovery(bobId)
    tBob.simulateDiscovery(aliceId)
    advanceUntilIdle()

    // Send and receive
    val receiveJob = launch {
        val msg = bob.messages.first()
        assertEquals("hello", msg.payload.decodeToString())
    }

    alice.send(bobId, "hello".encodeToByteArray())
    advanceUntilIdle()
    receiveJob.join()

    alice.stop(); bob.stop()
}
```

**Key patterns:**

- Use `runTest` for deterministic virtual time
- Pass `coroutineContext` to `MeshLink` so it shares the test dispatcher
- Set `keepaliveIntervalMillis = 0L` and `deliveryTimeoutMillis = 0L` to
  prevent infinite timer loops in `advanceUntilIdle()`
- Call `advanceUntilIdle()` after each action to process all coroutines

---

## Simulate Network Conditions

### Packet Loss

```kotlin
tAlice.linkTo(tBob, properties = LinkProperties(packetLossRate = 0.2))
// 20% of packets from Alice → Bob are silently dropped
```

### Latency

```kotlin
tAlice.linkTo(tBob, properties = LinkProperties(latencyMillis = 50))
// 50ms one-way latency (works with virtual time)
```

### Asymmetric Links

```kotlin
tAlice.linkTo(
    tBob,
    properties = LinkProperties(rssi = -60, packetLossRate = 0.0),
    reverseProperties = LinkProperties(rssi = -85, packetLossRate = 0.1),
)
// Alice → Bob: strong link. Bob → Alice: weak, lossy link.
```

### RSSI

```kotlin
tAlice.linkTo(tBob, properties = LinkProperties(rssi = -80))
// Simulated weak signal (affects route cost calculation)
```

---

## Simulate Topology Changes

### Peer Goes Out of Range

```kotlin
tAlice.unlinkFrom(tBob)
// Both sides receive PeerLostEvent; GATT connections torn down
```

### Dynamic Topology

```kotlin
// Start: A ↔ B ↔ C (A can't reach C directly)
tAlice.linkTo(tBob)
tBob.linkTo(tCharlie)

// Later: A moves into range of C
tAlice.linkTo(tCharlie)
```

---

## Test Multi-Hop Routing

```kotlin
@Test
fun threeHopMessage() = runTest {
    val idA = ByteArray(12) { (0xA0 + it).toByte() }
    val idB = ByteArray(12) { (0xB0 + it).toByte() }
    val idC = ByteArray(12) { (0xC0 + it).toByte() }

    val tA = VirtualMeshTransport(idA)
    val tB = VirtualMeshTransport(idB)
    val tC = VirtualMeshTransport(idC)

    // A ↔ B ↔ C (A cannot reach C directly)
    tA.linkTo(tB)
    tB.linkTo(tC)

    val config = meshLinkConfig {
        requireEncryption = false
        keepaliveIntervalMillis = 0L
        deliveryTimeoutMillis = 0L
    }

    val a = MeshLink(tA, config, coroutineContext)
    val b = MeshLink(tB, config, coroutineContext)
    val c = MeshLink(tC, config, coroutineContext)
    a.start(); b.start(); c.start()
    advanceUntilIdle()

    // Full mesh discovery
    tA.simulateDiscovery(idB); tB.simulateDiscovery(idA)
    tB.simulateDiscovery(idC); tC.simulateDiscovery(idB)
    advanceUntilIdle()

    // A sends to C — routed through B
    val receiveJob = launch {
        val msg = c.messages.first()
        assertEquals("routed hello", msg.payload.decodeToString())
    }

    a.send(idC, "routed hello".encodeToByteArray())
    advanceUntilIdle()
    receiveJob.join()

    a.stop(); b.stop(); c.stop()
}
```

---

## Test Transport Failures

### Simulate Send Failures

```kotlin
tAlice.sendFailure = true
// All sendToPeer() calls now throw RuntimeException

val result = alice.send(bobId, "will fail".encodeToByteArray())
// result.isFailure or the message enters retry/NACK path
```

### Drop Specific Packets

```kotlin
tAlice.dropFilter = { data ->
    data.isNotEmpty() && data[0] == 0x05.toByte()  // Drop all chunk messages
}
```

### Inspect Sent Data

```kotlin
tAlice.sentData  // List<Pair<String, ByteArray>> — all data sent via sendToPeer()
tAlice.droppedCount  // Number of packets dropped by filter or packet loss
```

---

## Test Connection Limits

```kotlin
val transport = VirtualMeshTransport(
    localPeerId = aliceId,
    maxConnections = 2,  // Only 2 concurrent GATT connections
)
// Third connection attempt throws RuntimeException
```

---

## Tips

- **Always set `keepaliveIntervalMillis = 0L`** in tests. Non-zero values
  create infinite periodic timers that cause `advanceUntilIdle()` to hang.
- **Use deterministic random seeds** for reproducible packet loss:
  `VirtualMeshTransport(id, random = Random(seed = 42))`
- **Collect flows before triggering events** — flows are hot streams; late
  collectors miss events.
- **Use `advanceUntilIdle()`** after every action (start, discovery, send) to
  process all pending coroutines.
- **Check `activeConnections`** to inspect negotiated MTU and connection state:
  `tAlice.activeConnections`

---

## Further Reading

- [Tutorial](tutorial.md) — step-by-step introduction with a complete
  runnable test
- [API Reference § BleTransport](api-reference.md#bletransport) —
  `BleTransport` interface that `VirtualMeshTransport` implements
- MeshLink's own integration tests:
  `meshlink/src/commonTest/kotlin/io/meshlink/MeshIntegrationTest.kt`
  (50+ end-to-end scenarios)
