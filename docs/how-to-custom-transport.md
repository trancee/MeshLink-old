# How to Implement a Custom Transport

Replace BLE with a different communication layer (WiFi Direct, USB, TCP
loopback) by implementing the `BleTransport` interface.

---

## When to Use This

- You want to run MeshLink over a non-BLE transport
- You're building a test harness with custom network simulation
- You're bridging MeshLink to an existing communication stack

---

## The BleTransport Interface

Every MeshLink instance requires a `BleTransport`. The interface models a
generic radio with advertising, scanning, and peer-to-peer data exchange:

```kotlin
interface BleTransport {
    val localPeerId: ByteArray
    var advertisementServiceData: ByteArray
    suspend fun startAdvertisingAndScanning()
    suspend fun stopAll()
    val advertisementEvents: Flow<AdvertisementEvent>
    val peerLostEvents: Flow<PeerLostEvent>
    suspend fun sendToPeer(peerId: ByteArray, data: ByteArray)
    suspend fun requestConnectionPriority(peerId: ByteArray, highPriority: Boolean) {}
    val incomingData: Flow<IncomingData>
}
```

See [API Reference § BleTransport](api-reference.md#bletransport) for the
complete member descriptions.

---

## Step 1: Define Your Transport Class

```kotlin
class TcpMeshTransport(
    override val localPeerId: ByteArray,
) : BleTransport {

    override var advertisementServiceData: ByteArray = ByteArray(0)

    private val _advertisementEvents = MutableSharedFlow<AdvertisementEvent>(extraBufferCapacity = 64)
    private val _incomingData = MutableSharedFlow<IncomingData>(extraBufferCapacity = 64)
    private val _peerLostEvents = MutableSharedFlow<PeerLostEvent>(extraBufferCapacity = 64)

    override val advertisementEvents: Flow<AdvertisementEvent> = _advertisementEvents
    override val incomingData: Flow<IncomingData> = _incomingData
    override val peerLostEvents: Flow<PeerLostEvent> = _peerLostEvents

    // ... implementation below
}
```

Use `MutableSharedFlow` with `extraBufferCapacity` to avoid suspending the
emitter when collectors are slow.

---

## Step 2: Implement Discovery

MeshLink calls `startAdvertisingAndScanning()` on `start()`. Your transport
must emit `AdvertisementEvent` when it discovers a peer:

```kotlin
override suspend fun startAdvertisingAndScanning() {
    // Start your discovery mechanism (mDNS, UDP broadcast, etc.)
    // When a peer is found:
    _advertisementEvents.emit(
        AdvertisementEvent(
            peerId = remotePeerId,
            advertisementPayload = remoteAdvertisementData,
        )
    )
}
```

When a peer disappears, emit a `PeerLostEvent`:

```kotlin
_peerLostEvents.emit(PeerLostEvent(peerId = remotePeerId))
```

---

## Step 3: Implement Data Exchange

MeshLink calls `sendToPeer()` to transmit bytes to a specific peer. Your
transport must deliver these bytes and emit received data on `incomingData`:

```kotlin
override suspend fun sendToPeer(peerId: ByteArray, data: ByteArray) {
    // Send data to the peer via your transport (TCP socket, etc.)
    tcpSend(peerId, data)
}

// When data arrives from a peer:
fun onDataReceived(fromPeerId: ByteArray, data: ByteArray) {
    scope.launch {
        _incomingData.emit(IncomingData(peerId = fromPeerId, data = data))
    }
}
```

---

## Step 4: Implement Shutdown

```kotlin
override suspend fun stopAll() {
    // Close all connections, stop discovery
    // Emit PeerLostEvent for each connected peer
    connectedPeers.forEach { peerId ->
        _peerLostEvents.emit(PeerLostEvent(peerId))
    }
}
```

---

## Step 5: Wire It Up

```kotlin
val transport = TcpMeshTransport(localPeerId = myPeerId)
val mesh = MeshLink(
    transport = transport,
    config = meshLinkConfig { /* ... */ },
    crypto = CryptoProvider(),
)
mesh.start()
```

---

## Important Contracts

Your transport implementation **must** follow these rules:

| Rule | Why |
|------|-----|
| `localPeerId` must be exactly 12 bytes | Wire protocol assumes 12-byte peer IDs |
| `sendToPeer()` must throw on unrecoverable failure | MeshLink handles retries and NACK at the protocol level |
| `advertisementEvents` must emit for every discovered peer | MeshLink relies on these for peer lifecycle |
| `peerLostEvents` must emit when a peer disconnects | Triggers route invalidation and presence eviction |
| `incomingData` must emit the raw bytes as received | MeshLink handles framing, decryption, and type dispatch |
| `requestConnectionPriority()` is optional | Default no-op; implement if your transport supports QoS |

---

## GATT Peer ID Framing

On real BLE transports, every GATT write is prefixed with a 12-byte sender
peer ID (see [Wire Format Spec § GATT Transport Framing](wire-format-spec.md#gatt-transport-framing)).
This handles BLE address rotation.

For non-BLE transports where peer identity is stable (e.g., TCP with known
endpoints), you have two options:

1. **Include the framing** — easiest, matches what MeshLink expects
2. **Skip the framing** — if your transport guarantees stable peer identity,
   you may need to adjust how `sendToPeer()` prepends the peer ID

The simplest approach is to match the BLE framing convention: prepend
`localPeerId` to every outbound write and strip it on inbound.

---

## Example: VirtualMeshTransport

MeshLink's own test transport is the best reference implementation. It
demonstrates all the contracts above with in-memory simulation:

`meshlink/src/commonTest/kotlin/io/meshlink/transport/VirtualMeshTransport.kt`

---

## Further Reading

- [API Reference § BleTransport](api-reference.md#bletransport) — full
  interface specification with all associated data classes
- [API Reference § Extension Points](api-reference.md#extension-points) —
  `CryptoProvider` and `SecureStorage` extension points
- [Design § Transport Layer](design.md) — rationale for the transport
  abstraction
