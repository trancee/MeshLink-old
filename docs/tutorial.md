# Tutorial: Build Your First Mesh Chat

Learn MeshLink by building two virtual peers that discover each other and
exchange encrypted messages — no BLE hardware required.

---

## What You'll Build

By the end of this tutorial, you'll have a working Kotlin program where two
simulated MeshLink peers:

1. Start their mesh radios
2. Discover each other
3. Exchange an encrypted unicast message
4. Confirm delivery
5. Shut down cleanly

Everything runs in-memory using `VirtualMeshTransport` — no phones, no
Bluetooth adapters. This is exactly how MeshLink's own 100+ integration tests
work.

## What You'll Learn

- Creating and configuring a `MeshLink` instance
- The start/stop lifecycle
- Peer discovery via the `peers` flow
- Sending and receiving encrypted unicast messages
- Tracking delivery with `deliveryConfirmations` and `transferProgress`
- Handling send failures gracefully

## Prerequisites

- **Java 21** (e.g., [Azul Zulu](https://www.azul.com/downloads/) or
  [Eclipse Temurin](https://adoptium.net/))
- The MeshLink repository cloned and building:

```bash
git clone <repo-url> && cd MeshLink
./gradlew :meshlink:jvmTest --tests "io.meshlink.MeshIntegrationTest.plaintextDiscoveryAndDirectMessage" --parallel
```

If that test passes, you're ready.

---

## 1. Create Two MeshLink Instances

Every MeshLink peer needs three things: a **transport** (the BLE radio), a
**config** (tuning knobs), and a **crypto provider** (encryption). In
production, the transport is a real BLE stack. For learning, we use
`VirtualMeshTransport` — an in-memory simulation.

```kotlin
import io.meshlink.MeshLink
import io.meshlink.config.meshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.transport.VirtualMeshTransport

// Each peer needs a unique 12-byte identity
val aliceId = ByteArray(12) { (0xA0 + it).toByte() }
val bobId   = ByteArray(12) { (0xB0 + it).toByte() }

// Create simulated BLE radios
val aliceTransport = VirtualMeshTransport(aliceId)
val bobTransport   = VirtualMeshTransport(bobId)

// Put them in BLE range of each other
aliceTransport.linkTo(bobTransport)

// Configure the mesh (sensible defaults, encryption not mandatory for now)
val config = meshLinkConfig {
    requireEncryption = false
}

// Create MeshLink instances
val alice = MeshLink(aliceTransport, config)
val bob   = MeshLink(bobTransport, config)
```

**What's happening:**

- `VirtualMeshTransport` simulates a BLE radio. Each one has a unique 12-byte
  peer ID — in production this would be derived from the device's public key.
- `linkTo()` puts two transports in simulated BLE range. Without this, they
  can't see each other — just like two phones too far apart.
- We set `requireEncryption = false` to start simple. We'll add encryption in
  a moment.

> **Terminology:** In MeshLink, a device on the mesh is called a **peer** (not
> a "node" or "device"). A peer within direct BLE range is a **neighbor**.

---

## 2. Start the Mesh

Call `start()` to begin advertising, scanning, and processing messages:

```kotlin
alice.start().getOrThrow()
bob.start().getOrThrow()

println("Alice state: ${alice.state}")  // RUNNING
println("Bob state: ${bob.state}")      // RUNNING
```

`start()` returns a `Result<Unit>`. It can fail if, for example, you required
encryption but didn't supply a `CryptoProvider`. Using `getOrThrow()` makes
startup failures loud and obvious.

After `start()`, the lifecycle state transitions from `UNINITIALIZED` to
`RUNNING`. You can check `state` at any time:

| State | Meaning |
|-------|---------|
| `UNINITIALIZED` | Created but not started |
| `RUNNING` | Active — advertising, scanning, processing |
| `PAUSED` | Scanning paused, connections retained |
| `STOPPED` | Clean shutdown — can restart |
| `RECOVERABLE` | Start failed with a retryable error |
| `TERMINAL` | Start failed permanently — create a new instance |

---

## 3. Discover Peers

MeshLink emits peer discovery events on the `peers` flow. Let's listen for
Bob discovering Alice:

```kotlin
import io.meshlink.model.PeerEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// Start collecting peer events on Bob BEFORE triggering discovery
val discoveryJob = launch {
    val event = bob.peers.first()
    when (event) {
        is PeerEvent.Found -> println("Bob found a peer: ${event.peerId.toHex()}")
        is PeerEvent.Lost  -> println("Bob lost a peer: ${event.peerId.toHex()}")
    }
}

// Simulate BLE advertisement discovery (in production, this happens
// automatically when devices come into range)
aliceTransport.simulateDiscovery(bobId)    // Alice sees Bob
bobTransport.simulateDiscovery(aliceId)    // Bob sees Alice

discoveryJob.join()
```

> **Key pattern:** Always start collecting flows **before** the event that
> triggers them. Flows are hot streams — if you start collecting after the
> event, you'll miss it.

In a real app, discovery happens automatically when BLE advertisements are
received. The `VirtualMeshTransport.simulateDiscovery()` call triggers the
same code path that a real BLE scan callback would.

---

## 4. Send Your First Message

Now that Alice and Bob have discovered each other, Alice can send a message:

```kotlin
import io.meshlink.model.SendResult

// Bob listens for incoming messages
val receiveJob = launch {
    val message = bob.messages.first()
    println("Bob received: '${message.payload.decodeToString()}'")
    println("  from: ${message.senderId.toHex()}")
}

// Alice sends a unicast message to Bob
val result = alice.send(
    recipient = bobId,
    payload = "Hello from the mesh!".encodeToByteArray(),
)

result.onSuccess { sendResult ->
    when (sendResult) {
        is SendResult.Sent -> println("Alice sent message: ${sendResult.messageId}")
        is SendResult.Queued -> println("Message queued (${sendResult.reason})")
    }
}.onFailure { error ->
    println("Send failed: ${error.message}")
}

receiveJob.join()
```

**What `send()` returns:**

- `Result.success(SendResult.Sent(...))` — the message is on its way.
- `Result.success(SendResult.Queued(...))` — the message was accepted but
  deferred (e.g., mesh is paused or waiting for a route).
- `Result.failure(...)` — rejected immediately (rate-limited, buffer full,
  or circuit breaker tripped).

The `messages` flow on Bob emits a `Message` with the decrypted `payload` and
the `senderId` (Alice's 12-byte peer ID).

---

## 5. Add Encryption

So far we've been running in plaintext mode. In production, MeshLink requires
encryption by default. Let's enable it:

```kotlin
val crypto = CryptoProvider()  // Platform-optimal crypto (JCA on JVM)

val config = meshLinkConfig {
    // requireEncryption = true is the default — no need to set it
}

val alice = MeshLink(
    transport = aliceTransport,
    config = config,
    crypto = crypto,
)
val bob = MeshLink(
    transport = bobTransport,
    config = config,
    crypto = crypto,
)
```

That's it. With a `CryptoProvider` supplied:

- **Noise XX** handshake runs automatically on peer discovery, establishing
  hop-by-hop session keys with mutual authentication.
- **Noise K** seals each unicast message end-to-end — only the recipient can
  read it.
- The `send()` and `messages` API is identical. Encryption is transparent.

After the handshake, you can inspect keys:

```kotlin
val bobKeyOnAlice = alice.peerPublicKey(bobId.toHex())
println("Alice knows Bob's key: ${bobKeyOnAlice != null}")  // true
```

---

## 6. Track Delivery

MeshLink provides three flows for tracking what happens after you send:

### Delivery Confirmations

The recipient sends a signed acknowledgment back to the sender:

```kotlin
import io.meshlink.model.MessageId

val confirmJob = launch {
    val confirmedId: MessageId = alice.deliveryConfirmations.first()
    println("✅ Delivered: ${confirmedId.hex}")
}

// Bob must be collecting messages for the ACK to fire
val bobJob = launch { bob.messages.first() }

val sendResult = alice.send(bobId, "confirm me".encodeToByteArray()).getOrThrow()
println("Sent: ${sendResult.messageId}")

bobJob.join()
confirmJob.join()
// confirmedId.hex == sendResult.messageId.hex
```

### Transfer Progress

For large messages that are chunked across multiple BLE writes:

```kotlin
val progressJob = launch {
    alice.transferProgress.collect { progress ->
        val percent = (progress.fraction * 100).toInt()
        println("📤 ${progress.messageId}: $percent% (${progress.chunksAcked}/${progress.totalChunks})")
    }
}
```

### Transfer Failures

When delivery fails, you get a reason:

```kotlin
import io.meshlink.model.TransferFailure

val failureJob = launch {
    alice.transferFailures.collect { failure: TransferFailure ->
        println("❌ ${failure.messageId}: ${failure.reason}")
        // failure.reason is a DeliveryOutcome enum:
        //   FAILED_NO_ROUTE, FAILED_ACK_TIMEOUT, FAILED_BUFFER_FULL, etc.
    }
}
```

See the [API Reference § DeliveryOutcome](api-reference.md#deliveryoutcome)
for the full list of failure reasons.

---

## 7. Handle Errors Gracefully

### Sending Before Start

```kotlin
val mesh = MeshLink(transport, config)
// mesh.state == UNINITIALIZED

val result = mesh.send(bobId, "too early".encodeToByteArray())
// result.isFailure == true — mesh is not running
```

### Sending to an Unreachable Peer

```kotlin
val unknownPeer = ByteArray(12) { 0xFF.toByte() }
val result = alice.send(unknownPeer, "hello?".encodeToByteArray())
// result.isFailure == true — no route to destination
```

### Checking the Result

MeshLink never throws exceptions for expected failures. The `Result` type
tells you what happened:

```kotlin
alice.send(bobId, payload).fold(
    onSuccess = { sendResult ->
        println("Message ${sendResult.messageId} accepted")
    },
    onFailure = { error ->
        println("Rejected: ${error.message}")
    },
)
```

---

## 8. Clean Up

Stop both mesh instances when you're done:

```kotlin
alice.stop()
bob.stop()

println("Alice state: ${alice.state}")  // STOPPED
println("Bob state: ${bob.state}")      // STOPPED
```

`stop()` is always safe to call — it's idempotent and never throws. After
stopping, you can call `start()` again to restart the mesh.

---

## Putting It All Together

Here's the complete program as a single `runTest` block — paste it into a
test file in `meshlink/src/commonTest/` to run it:

```kotlin
package io.meshlink

import io.meshlink.config.meshLinkConfig
import io.meshlink.crypto.CryptoProvider
import io.meshlink.model.MessageId
import io.meshlink.model.PeerEvent
import io.meshlink.model.SendResult
import io.meshlink.transport.VirtualMeshTransport
import io.meshlink.util.toHex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TutorialTest {

    @Test
    fun firstMeshChat() = runTest {
        // ── 1. Create peers ──
        val aliceId = ByteArray(12) { (0xA0 + it).toByte() }
        val bobId   = ByteArray(12) { (0xB0 + it).toByte() }

        val aliceTransport = VirtualMeshTransport(aliceId)
        val bobTransport   = VirtualMeshTransport(bobId)
        aliceTransport.linkTo(bobTransport)

        val crypto = CryptoProvider()
        val config = meshLinkConfig {
            requireEncryption = false
            keepaliveIntervalMillis = 0L
            deliveryTimeoutMillis = 0L
        }

        val alice = MeshLink(aliceTransport, config, coroutineContext, crypto = crypto)
        val bob   = MeshLink(bobTransport, config, coroutineContext, crypto = crypto)

        // ── 2. Start the mesh ──
        alice.start().getOrThrow()
        bob.start().getOrThrow()
        assertEquals(MeshLink.LifecycleState.RUNNING, alice.state)
        advanceUntilIdle()

        // ── 3. Discover peers ──
        aliceTransport.simulateDiscovery(bobId)
        bobTransport.simulateDiscovery(aliceId)
        advanceUntilIdle()

        // After the Noise XX handshake, keys are exchanged
        assertNotNull(alice.peerPublicKey(bobId.toHex()))
        assertNotNull(bob.peerPublicKey(aliceId.toHex()))

        // ── 4. Send a message ──
        val receiveJob = launch {
            val msg = bob.messages.first()
            assertContentEquals(aliceId, msg.senderId)
            assertEquals("Hello from the mesh!", msg.payload.decodeToString())
        }

        // ── 5. Track delivery ──
        var confirmedId: MessageId? = null
        val confirmJob = launch {
            confirmedId = alice.deliveryConfirmations.first()
        }
        advanceUntilIdle()

        val result = alice.send(bobId, "Hello from the mesh!".encodeToByteArray())
        assertTrue(result.isSuccess)
        val sendResult = result.getOrThrow()
        assertIs<SendResult.Sent>(sendResult)
        advanceUntilIdle()

        receiveJob.join()
        confirmJob.join()

        assertEquals(sendResult.messageId, confirmedId)

        // ── 6. Clean up ──
        alice.stop()
        bob.stop()
        assertEquals(MeshLink.LifecycleState.STOPPED, alice.state)
    }
}
```

Run it with:

```bash
./gradlew :meshlink:jvmTest --tests "io.meshlink.TutorialTest" --parallel
```

---

## Next Steps

You've built a working mesh chat with peer discovery, encrypted messaging, and
delivery confirmation — all without touching real hardware. Here's where to go
next:

### Real BLE Hardware

The [Integration Guide](integration-guide.md) covers wiring MeshLink to real
BLE transports:

- **Android** — `AndroidBleTransport` with GATT + L2CAP
- **iOS** — `AppleBleTransport` via `MeshLinkFactory`
- **Linux** — `LinuxBleTransport` with BlueZ kernel sockets
- **JVM** — `JvmBleTransport` with BlueZ D-Bus

### Configuration Tuning

MeshLink ships four presets for common scenarios. See
[API Reference § Presets](api-reference.md#presets):

```kotlin
val chatConfig  = MeshLinkConfig.smallPayloadLowLatency()     // Text chat
val fileConfig  = MeshLinkConfig.largePayloadHighThroughput()  // Images, files
val iotConfig   = MeshLinkConfig.minimalResourceUsage()        // Wearables, IoT
val sensorConfig = MeshLinkConfig.minimalOverhead()            // Telemetry
```

### Multi-Hop Routing

In this tutorial, Alice and Bob were direct neighbors. MeshLink handles
multi-hop routing automatically via Babel (RFC 8966 adapted for BLE). Add a
third peer as a relay and messages route through it transparently. See the
[Integration Guide § Multi-Hop Routing](integration-guide.md#multi-hop-routing).

### Security Deep-Dive

- [Integration Guide § Encryption & Trust](integration-guide.md#encryption--trust) — trust modes, key verification, identity rotation
- [Threat Model](threat-model.md) — full STRIDE-A security analysis
- [Design § Security](design.md#5-security) — two-layer encryption architecture

### Diagnostics

MeshLink emits 22 diagnostic event codes for observability. See
[How to Monitor & Alert](how-to-monitor.md) for setup, alerting thresholds,
and incident response, and the
[API Reference § DiagnosticCode](api-reference.md#diagnosticcode) table.

### Reference

- [API Reference](api-reference.md) — complete public API surface
- [Wire Format Spec](wire-format-spec.md) — binary protocol byte layouts
- [Diagrams](diagrams.md) — 14 architecture and protocol diagrams
