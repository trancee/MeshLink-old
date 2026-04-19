# MeshLink Platform Notes

Platform-specific BLE behavior, permissions, and transport details for each
supported target. This is a **reference** document — for step-by-step
integration instructions, see the [Integration Guide](integration-guide.md).

---

## Android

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

---

## iOS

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
- **Background BLE:** iOS throttles background scanning to ~10–15s intervals,
  moves service UUIDs to the advertisement "overflow area", and may
  suspend/terminate apps under memory pressure. Two backgrounded iOS apps can
  take 10–15 minutes for mutual discovery. See [Design §9](design.md) for
  constraints and mitigation strategies.

---

## L2CAP Wiring (All Platforms)

L2CAP Connection-Oriented Channels provide higher throughput than GATT
(1024–8192 byte chunks vs 244–512 byte GATT MTU). MeshLink negotiates L2CAP
during the Noise XX handshake — both peers exchange capability flags and a PSM
(Protocol/Service Multiplexer). After the handshake, the data plane upgrades
to L2CAP automatically if both peers support it.

To enable L2CAP, pass an `l2capChannelFactory` when constructing `MeshLink`:

### Android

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

### iOS (via MeshLinkFactory — wired automatically)

```swift
// MeshLinkFactory.shared.create() wires L2CAP automatically.
// It calls AppleBleTransport.openL2capChannel(peerId, psm) which
// bridges CBPeripheral.openL2CAPChannel to a Kotlin coroutine.
let meshLink = MeshLinkFactory.shared.create(config: config)
```

### Linux (native)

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

### JVM (Linux, via Panama FFI)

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

### GATT Fallback

When `l2capChannelFactory` is `null` (the default), all data is sent over GATT
characteristics. GATT always works as a fallback even when L2CAP is enabled.

> **Why not BlueZ D-Bus?** BlueZ's D-Bus API does not expose BLE L2CAP CoC
> channels. The D-Bus API covers GATT, advertising, and device management,
> but L2CAP CoC requires direct kernel sockets (`BTPROTO_L2CAP` +
> `SOCK_SEQPACKET`). This applies to both the native Linux transport and
> the JVM transport.
