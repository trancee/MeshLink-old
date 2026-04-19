# MeshLink Greenfield Spec — Critical Analysis & Improvement Proposals

> **Scope:** Every design decision in `GREENFIELD_SPEC.md` is examined for
> efficiency, performance, security, and simplicity. Each finding includes
> the current approach, what's wrong or suboptimal, a concrete suggestion,
> and why the suggestion is better.
>
> Findings are rated: 🔴 **High impact**, 🟡 **Medium impact**, 🟢 **Low impact / polish**.

---

## Table of Contents

1. [Wire Format & Transport](#1-wire-format--transport)
2. [Security & Cryptography](#2-security--cryptography)
3. [Routing & Forwarding](#3-routing--forwarding)
4. [Transfer & Congestion Control](#4-transfer--congestion-control)
5. [Messaging & Delivery](#5-messaging--delivery)
6. [Power Management & Presence](#6-power-management--presence)
7. [Architecture & API Design](#7-architecture--api-design)
8. [Summary Matrix](#8-summary-matrix)

---

## 1. Wire Format & Transport

### 🔴 F-01: 12-Byte GATT Peer ID Framing — Massive Per-Write Overhead

**Current:** Every GATT write is prefixed with 12 bytes of sender Key Hash
because Android/iOS rotate RPAs independently for advertising vs. GATT
connections.

**Problem:** At a 244-byte MTU, the effective payload per GATT write is
`244 - 3 (ATT) - 1 (type) - 12 (peer ID) = 228 bytes`. That 12-byte prefix
costs **5% of every single write** and compounds over a 100KB transfer
(~440 chunks × 12B = ~5.3KB of wasted airtime). Over L2CAP, this framing is
already skipped — proof it's not structurally necessary.

**Suggestion:** Resolve peer identity **once per GATT connection** during the
initial handshake exchange, then cache the mapping
`(GATT connection handle / peripheral reference) → peer ID`. The 12-byte
prefix becomes unnecessary for all subsequent writes on that connection.

On Android, `BluetoothGattServerCallback.onCharacteristicWriteRequest` provides
the `BluetoothDevice` object. Map `BluetoothDevice` → `peerId` once during
the handshake. On iOS, `CBATTRequest.central` provides a stable `CBCentral`
identifier per connection.

**Why better:** Eliminates ~5KB overhead per 100KB transfer. Reduces chunk
count by ~2% (more payload per write). Zero protocol change needed — it's a
transport-layer optimization.

**Counterargument to consider:** The spec says RPAs rotate "independently for
advertising vs. GATT connections." But within a single GATT *connection*, the
`BluetoothDevice` / `CBCentral` identity is stable. The prefix only helps
correlate the GATT connection to the *advertisement* identity, which could be
done once. If the concern is multiple MeshLink peers behind the same BLE
address (impossible — one radio per device), the prefix is still unnecessary.

---

### 🟡 F-02: Mixed Endianness — Unnecessary Cognitive and Bug Surface

**Current:** Most fields are little-endian, but the Handshake Payload
(`protocolVersion`, `l2capPsm`) and Rotation Announcement (`timestampMillis`)
use big-endian.

**Problem:** Mixed endianness is the #1 source of wire format bugs in binary
protocols. It requires developers to check a lookup table for every field.
There is no technical reason to use BE for the handshake payload — the claim
that "it matches network byte order" is a convention from TCP/IP that doesn't
apply to BLE (which is LE-native on ARM).

**Suggestion:** Standardize on **little-endian everywhere** in a greenfield
rewrite. ARM is LE-native, GATT is LE-native, and all target platforms are
LE. Using a single endianness eliminates an entire category of bugs and
simplifies codec implementations.

**Why better:** Removes the per-field endianness lookup table entirely. Codecs
become simpler (one `putUShortLE` helper, not two families). No performance
difference — both directions are single-instruction on ARM.

---

### 🟡 F-03: L2CAP Frame Header — 3-Byte Length Is Overkill

**Current:** L2CAP framing uses a 1-byte type + 3-byte LE length (max ~16MB).

**Problem:** The maximum message size is 100KB. A 3-byte length field supports
16MB — 160× more than will ever be used. This wastes 1 byte per L2CAP frame
compared to a 2-byte length (max 65KB, sufficient for 100KB with chunking).

**Suggestion:** Use a **2-byte LE length** (max 65,535 bytes). Chunks on
L2CAP are at most 8,192 bytes (Performance mode). Even if the max were raised
10×, 2 bytes suffices. Total header: 3 bytes instead of 4.

**Why better:** Saves 1 byte per L2CAP frame. Marginal individually, but
across thousands of frames in a busy mesh it adds up. More importantly, it
signals tight engineering — every byte matters on BLE.

**Alternative:** If future-proofing to >65KB is desired, use a **varint
encoding** (1 byte for lengths ≤127, 2 bytes for ≤16K, 3 for larger). This
saves even more for the common small-frame case.

---

### 🟡 F-04: Broadcast appIdHash — 8 Bytes Is Excessive

**Current:** Broadcast messages carry an 8-byte `appIdHash` field (64-bit
truncated SHA-256).

**Problem:** The advertisement already carries a 1-byte `meshHash` (8-bit
FNV-1a) for pre-connection filtering. If a peer has already passed the
advertisement filter and completed a Noise XX handshake, an 8-byte hash adds
little security — it's not a MAC, just a filter. The 1-byte ad mesh hash
already reduces cross-app traffic to ~1/256 false-positive rate.

**Suggestion:** Reduce to a **2-byte appIdHash** (16-bit truncated SHA-256,
~1/65K false positive rate) or drop it entirely and rely on the advertisement
mesh hash. Save 6 bytes per broadcast message.

**Why better:** 6 bytes saved per broadcast. In a dense mesh with high
broadcast traffic (festival scenario, 500 peers, 10 broadcasts/min), that's
30KB/min of airtime saved mesh-wide. The security guarantee is unchanged —
this is a filter, not authentication.

---

### 🟢 F-05: Delivery ACK Carries Signer Public Key — Redundant

**Current:** Signed Delivery ACKs include a 32-byte `signerPublicKey` in the
wire format, alongside the 64-byte signature.

**Problem:** The sender already knows the recipient's Ed25519 public key from
the peer table (pinned via Noise XX handshake). Including 32 bytes of
redundant key data in every signed ACK wastes bandwidth. The spec even says:
*"verified against the recipient's public key from the local peer table."*

**Suggestion:** Remove `signerPublicKey` from Delivery ACK. Verify the
signature against the already-pinned key. If the key is unknown (edge case),
request it via the existing key propagation mechanism.

**Why better:** Saves 32 bytes per Delivery ACK. Same approach should be
considered for signed Broadcasts (though broadcasts are relayed to potentially
unknown peers, so the key is arguably needed there).

---

## 2. Security & Cryptography

### 🔴 F-06: Noise K Per-Message — Expensive for High-Throughput Scenarios

**Current:** Every direct message performs a full Noise K seal: generate
ephemeral X25519 keypair, two `scalarMult` operations, HKDF, ChaCha20
encryption.

**Problem:** X25519 `scalarMult` on the pure-Kotlin fallback (Android API
26–32) takes ~2–5ms per operation. Two per seal = 4–10ms per message. At 60
messages/min (rate limit), this is fine. But for IoT sensor telemetry
(potentially hundreds of messages/min to the same recipient), the ephemeral
keygen + 2× DH per message becomes the bottleneck.

**Suggestion:** For a greenfield rewrite, consider a **session-based ratchet**
for repeated sends to the same recipient:

1. First message to a recipient: full Noise K seal (ephemeral keygen + 2× DH).
2. Subsequent messages to the same recipient within a session: derive the next
   symmetric key from the previous one using HKDF (key ratchet). One HKDF
   call (~µs) replaces two scalarMult calls (~ms).
3. Periodic re-key (every N messages or T seconds) with a fresh ephemeral to
   maintain forward secrecy.

This is essentially a lightweight Double Ratchet without the receiving
ratchet (since MeshLink is one-directional per `send()` call).

**Why better:** 100–1000× faster per-message encryption for repeated sends.
Maintains forward secrecy with periodic re-keys. Trade-off: slightly more
complex state management, and a session break (reconnect) requires a full
Noise K seal again. The spec already lists "per-message forward secrecy
(Double Ratchet)" as a post-v1 candidate — this is a lightweight precursor.

---

### 🟡 F-07: 12-Byte Key Hash Peer ID — Consider 8 Bytes

**Current:** Peer IDs are 12-byte truncated SHA-256 (96-bit collision
resistance).

**Problem:** 96 bits provides a birthday bound of ~2⁴⁸, which is vastly
over-engineered for the use case. A BLE mesh realistically has 1–10,000
peers. At 10,000 peers, the collision probability with an 8-byte (64-bit)
hash is ~10,000²/2⁶⁴ ≈ 5.4×10⁻¹², which is negligible. The 12-byte ID
costs 4 extra bytes in:

- Every GATT write framing (if kept): 12 → 8 = −4B per write
- Every Visited List entry: −4B per hop per routed message
- Every Routed Message header (origin + destination): −8B
- Every Hello, Update, Broadcast (origin field): −4B
- Every Chunk ACK, NACK, etc. with peer references

At 4 hops, a Routed Message's visited list saves 4×4 = 16 bytes. Over a
100KB multi-hop transfer (~100 chunks on L2CAP), the per-chunk savings on the
routed_message envelope are significant.

**Suggestion:** Use **8-byte peer IDs** (64-bit truncated SHA-256). Still
~5×10⁻¹² collision probability at 10K peers. The hop counter + dedup set
provide additional safety against the (astronomically unlikely) collision case.

**Why better:** Saves 4 bytes everywhere peer IDs appear — one of the most
frequent fields in the protocol. Conservative estimate: 4–20 bytes saved per
wire message, compounding across the entire mesh.

**Counterargument:** 96 bits is a safer margin. This is a classic
security-vs-efficiency trade-off. For a greenfield rewrite I'd question
whether the extra 4 bytes per occurrence is justified by the jump from 10⁻¹²
to 10⁻¹⁹ collision probability.

---

### 🟡 F-08: Replay Counter in Cleartext Envelope — Manipulable by Relays

**Current (acknowledged in spec):** The replay counter is in the cleartext
`routed_message` envelope. A relay can set it to an artificially high value,
shifting the recipient's sliding window and causing future legitimate messages
to be rejected.

**Problem:** This is accepted as a known risk, but a greenfield rewrite has
the opportunity to fix it properly.

**Suggestion:** Move the replay counter **inside** the E2E-encrypted payload
(Noise K sealed). The routed_message envelope carries a `messageId` (which is
already used for dedup), and the actual replay counter is only visible after
decryption at the final destination.

**Wire format change:**
- Remove `replayCounter` (8 bytes) from the routed_message header → saves 8
  bytes per routed message.
- Add a 8-byte replay counter prefix inside the Noise K plaintext (before the
  app payload). Only the recipient sees it.

**Why better:** Eliminates the relay replay-counter manipulation attack
entirely. Saves 8 bytes per routed message in the cleartext header. The dedup
set (keyed on messageId) still provides relay-level duplicate detection.

---

### 🟢 F-09: Two Independent Keypairs — Consider Deriving X25519 from Ed25519

**Current:** Two independent static keypairs (Ed25519 + X25519) are generated
and stored separately.

**Problem:** The spec notes this "simplifies the crypto provider interface" but
also that "the two keys are not cryptographically bound." Independent keypairs
mean double the storage, double the key rotation complexity, and a subtle
attack surface: an attacker could theoretically register a different X25519
key for the same Ed25519 identity.

**Suggestion:** Derive the X25519 key from the Ed25519 key using the standard
birational map (RFC 8032 §5.1.5 → RFC 7748). One keypair, two uses. This is
the approach used by libsodium (`crypto_sign_ed25519_pk_to_curve25519`) and
is well-established.

**Why better:** Halves key storage. Cryptographically binds signing and
encryption identity. Simplifies key rotation (one keygen, not two). The
`CryptoProvider` interface adds one method: `ed25519ToCurve25519(key)`.

**Trade-off:** The CryptoKit Swift bridge doesn't expose this conversion
natively, so the pure-Kotlin implementation would be needed for the
conversion step. But this is a ~20-line function.

---

## 3. Routing & Forwarding

### 🔴 F-10: Periodic Full Routing Table Dump — Scales Poorly

**Current:** Every 4× Hello interval, each peer sends a full routing table
dump to all neighbors. With Performance mode (5s Hello), that's every 20
seconds. In a 500-peer mesh where each peer knows ~100 routes, that's
100 Updates × 49 bytes × N neighbors ≈ 20–40KB per dump per peer every 20s.

**Problem:** This is O(routes × neighbors) every dump interval. In dense
meshes, it becomes the dominant source of BLE traffic. The spec says "~0.06%
of BLE bandwidth" but that estimate assumes a small mesh with few routes.

**Suggestion:** Replace periodic full dumps with **differential (incremental)
Updates:**

1. Track a `lastSentSeqNo` per neighbor per destination.
2. On the periodic timer, send only routes where `currentSeqNo > lastSentSeqNo`
   (changed since last dump to that neighbor).
3. Keep the full dump as a rare fallback (e.g., every 10× Hello interval
   instead of 4×), or only on demand when a neighbor explicitly requests it
   (Babel seqno-request).

**Why better:** Reduces periodic routing traffic by 80–95% in stable meshes
(most routes don't change between dumps). In a 500-peer festival scenario,
this could save hundreds of KB/min of BLE airtime mesh-wide.

**Babel precedent:** RFC 8966 §3.7.2 already supports triggered updates as the
primary mechanism, with periodic full dumps as a "safety net." A greenfield
implementation can lean much harder on triggered updates and make full dumps
very infrequent.

---

### 🟡 F-11: Route Cost Freshness Penalty — Binary Step Is Crude

**Current:** Freshness penalty is binary: `1.0` if within 2× keepalive
interval, `1.5` if older. This creates a cliff: a link at 2.01× keepalive is
instantly 50% more expensive than one at 1.99×.

**Problem:** Binary penalties cause route flapping at the boundary. A link
hovering around the 2× threshold oscillates between 1.0 and 1.5, causing
route cost to jump back and forth, which triggers route changes, which
generates Update traffic.

**Suggestion:** Use a **continuous decay function:**

```
freshness_penalty = 1.0 + 0.5 × min(1.0, age / (4 × keepaliveInterval))
```

This smoothly increases from 1.0 (fresh) to 1.5 (4× keepalive old) without
a cliff. The `routeCostChangeThreshold` (30%) dampening already exists but
fights against the binary step unnecessarily.

**Why better:** Eliminates route flapping at the freshness boundary. Smoother
cost transitions mean fewer Update messages and more stable routing.

---

### 🟡 F-12: Visited List — Grows Per-Hop, Consider Bloom Filter

**Current:** Each relay adds its 12-byte peer ID to the Visited List. At 10
hops (max), that's 120 bytes of visited list per routed message — per chunk.

**Problem:** On L2CAP with 4096-byte chunks, 120 bytes is ~3% overhead. On
GATT with 228-byte effective payload (after framing), 120 bytes is **53%
overhead** — more than half the chunk is routing metadata at max hops.

**Suggestion:** Replace the per-hop visited list with a **compact Bloom
filter**:

- A 16-byte (128-bit) Bloom filter with 3 hash functions can represent up to
  10 entries with a ~3% false-positive rate.
- Fixed 16 bytes regardless of hop count, vs. 12–120 bytes for the list.
- Each relay sets its bits instead of appending 12 bytes.

**Why better:** Fixed 16 bytes vs. variable 12–120 bytes. At 10 hops on GATT,
this saves 104 bytes per chunk — recovering ~46% of payload that was wasted on
the visited list. False positives (3%) mean occasionally dropping a valid
message, but the dedup set + hop counter provide backup loop prevention.

**Trade-off:** Bloom filters have false positives. A 3% FP rate at 10 hops
means ~3% of messages are unnecessarily dropped. For a mesh networking
library, this is likely acceptable — the sender retries. But it should be
configurable (Bloom filter vs. full list, toggled by a config flag).

---

### 🟢 F-13: DedupSet — LinkedHashMap Is Not Memory-Optimal

**Current:** `DedupSet` uses `LinkedHashMap<ByteArrayKey, Long>` with 100K
capacity. Each entry is a `ByteArrayKey` (16-byte messageId wrapped in an
object) + `Long` timestamp + LinkedHashMap overhead (pointers, hash bucket).

**Problem:** JVM object overhead makes this ~80–120 bytes per entry instead of
the theoretical 24 bytes (16B ID + 8B timestamp). At 100K entries, that's
~8–12MB on JVM, not the claimed ~2.4MB.

**Suggestion:** For a greenfield rewrite, use a **circular buffer of fixed-size
byte arrays** (or a time-bucketed hash set):

- Allocate a flat `ByteArray(100_000 × 16)` = 1.6MB.
- Use a hash of the message ID to index into the array.
- On collision, overwrite (LRU-like behavior with hash-based eviction).
- Time-based expiry via periodic sweep of a parallel `LongArray(100_000)` for
  timestamps.

**Why better:** 4–8× less memory (1.6MB + 0.8MB = 2.4MB flat vs. 8–12MB with
object overhead). Better cache locality. No GC pressure from object churn.

**On Kotlin/Native:** Even more important — Kotlin/Native doesn't have a
generational GC, so object-heavy data structures have higher overhead.

---

## 4. Transfer & Congestion Control

### 🔴 F-14: AIMD Starting Window of 1 — Unnecessarily Slow Cold Start

**Current:** AIMD congestion window starts at 1 chunk, requires 4 consecutive
clean rounds to increase by 2.

**Problem:** For a 100KB transfer on GATT (244-byte chunks, ~410 chunks), the
window growth is:
- Rounds 1–4: window=1 (4 chunks sent, 4 ACK rounds)
- Round 5: window=3 (3 chunks, 1 ACK round → need 3 more clean rounds)
- ...exponential growth to 16

It takes ~20+ ACK rounds to reach max window. At ~10–20ms per round trip,
that's 200–400ms of slow-start penalty. Not catastrophic, but unnecessary
since BLE link quality is already known from RSSI and loss rate data.

**Suggestion:** Use **link-quality-informed initial window:**

```
initial_window = clamp(performance_estimate / 2, 1, 8)
```

Where `performance_estimate` is derived from the RSSI base cost (already
computed by `RouteCostCalculator`). Good links (cost 1–2) start at window 4–8.
Poor links (cost 6+) start at window 1–2.

**Why better:** Eliminates 100–300ms slow-start penalty on good links.
Preserves conservative behavior on poor links. The information to make this
decision already exists in `RouteCostCalculator.LinkState`.

---

### 🟡 F-15: Round-Robin Interleaving — Priority Starvation

**Current:** Concurrent transfers use simple round-robin — each transfer gets
one chunk per round regardless of priority.

**Problem:** A high-priority 1KB message competes equally with a low-priority
100KB transfer. The high-priority message can't finish faster because it gets
exactly 1 chunk per round, just like the large transfer. In the worst case (8
concurrent transfers in Performance mode), the high-priority message waits 7
extra chunk round-trips for its turn.

**Suggestion:** Use **weighted round-robin** based on priority:

| Priority | Chunks per round |
|----------|-----------------|
| High (+1) | 3 |
| Normal (0) | 1 |
| Low (-1) | 1 (skip every other round) |

**Why better:** High-priority messages (e.g., emergency alerts) get 3× the
bandwidth of normal messages. Low-priority messages (e.g., background sync)
yield gracefully. Still fair within the same priority class.

---

### 🟡 F-16: L2CAP Chunk Size Fixed at Connection Time — No Adaptation

**Current:** L2CAP chunk size is set once based on the lower power mode of the
pair and never changes mid-connection.

**Problem:** If a Performance-mode peer connects to a Balanced-mode peer, the
chunk size is 4096 bytes (Balanced limit). If the Balanced peer later
transitions to Performance (charger plugged in), the chunk size stays at 4096
even though both peers could now handle 8192.

**Suggestion:** Allow **renegotiation via a lightweight control message** (a
new TLV extension on Keepalive, for example) when either peer's power mode
changes. The new chunk size takes effect on the next chunk boundary.

**Why better:** 2× throughput improvement when a peer upgrades from Balanced
to Performance mid-connection. Since power mode is already advertised, the
peer can detect the change and propose a new chunk size.

**Trade-off:** Added complexity. The current "set once" approach is simpler
and avoids mid-transfer confusion. A greenfield rewrite could make this a
v1.1 enhancement.

---

## 5. Messaging & Delivery

### 🟡 F-17: Broadcast Must Fit in Single GATT Write — Arbitrary Limitation

**Current:** On GATT, broadcasts must fit in a single write. Max signed
payload = MTU − 136 bytes. At typical 244-byte MTU: 108 bytes of payload.

**Problem:** 108 bytes is extremely limiting for real applications. It
prevents broadcasting structured data, JSON payloads, or even moderate-length
text messages. Yet broadcasts already have a message ID and are deduplicated —
there's nothing preventing chunked broadcast transfers.

**Suggestion:** Allow **chunked broadcasts** using the same chunking
infrastructure as direct messages. The broadcast header goes in the first
chunk; subsequent chunks carry the payload. Dedup by messageId prevents
duplicate reassembly.

**Why better:** Removes an arbitrary payload size limitation that forces
consuming apps to work around it (splitting messages, compressing aggressively,
or avoiding broadcasts for anything meaningful).

**Trade-off:** Chunked broadcasts are more expensive — each chunk is relayed
to all neighbors. For TTL=2, a 10-chunk broadcast generates ~100–150 relay
chunks. This could be acceptable with the existing rate limit (10/min).
Consider a separate, lower `maxBroadcastSize` config (e.g., 10KB).

---

### 🟢 F-18: Delivery ACK Routing — Only 2 Retries Is Fragile

**Current:** Delivery ACK routing uses reverse-path unicast with 2 attempts ×
2s timeout = 4s total, then falls back to buffering.

**Problem:** In a multi-hop mesh, the reverse path may have changed since the
original send (topology changes, peer went Gone). Two attempts with a 4s
window is aggressive — a route discovery for the sender's peer might take
5–15s in PowerSaver mode.

**Suggestion:** Increase to **3 attempts with exponential backoff** (2s, 4s,
8s = 14s total) before buffering. Alternatively, allow the ACK to be
re-routed via the current best path to the sender (not just the reverse path).

**Why better:** Higher delivery ACK success rate in dynamic topologies. The
sender's `deliveryConfirmations` fires more reliably, reducing spurious
`FAILED_DELIVERY_TIMEOUT` events.

---

## 6. Power Management & Presence

### 🟡 F-19: 3-Tier Power Modes — Consider Continuous Scaling

**Current:** Three fixed tiers with hardcoded parameters (Performance /
Balanced / PowerSaver). Thresholds at 80% and 30%.

**Problem:** The 3-tier model creates artificial cliffs. A device at 81%
battery runs in Performance (80% scan duty, 250ms ad interval, 8 connections),
but at 79% it drops to Balanced (50% scan duty, 500ms ad interval, 4
connections). That's a massive behavioral change for a 2% battery difference.
The hysteresis helps, but the underlying cliff remains.

**Suggestion:** For a greenfield rewrite, consider **continuous scaling**
of parameters based on battery level:

```
scan_duty = lerp(17%, 80%, battery_percent / 100)
ad_interval = lerp(1000ms, 250ms, battery_percent / 100)
max_connections = floor(lerp(2, 8, battery_percent / 100))
```

Keep the 3-tier names as logical labels for API/diagnostics, but let the
actual parameters scale smoothly.

**Why better:** Eliminates cliff effects. A device at 79% behaves almost
identically to one at 81%, instead of halving its scan duty and connections.
Smoother battery drainage curve. The connection limit (which must be integer)
can still use thresholds, but scan duty and ad interval benefit from
interpolation.

**Trade-off:** More complex implementation. Harder to reason about in tests
(non-discrete states). The 3-tier model is simpler to document and test. A
pragmatic middle ground: keep 3 tiers but add **4–5 tiers** instead of 3
(e.g., at 90%, 70%, 50%, 30%, 15%) to reduce the cliff magnitude.

---

### 🟢 F-20: Presence Timeout = 10× Ad Interval — Too Generous for Performance Mode

**Current:** Performance mode advertises every 250ms, with presence timeout =
2.5s (10× interval).

**Problem:** 2.5s timeout means a peer in Performance mode that stops
advertising is considered present for another 2.5 seconds. In a fast-moving
scenario (peers walking past each other), this creates ghost peers that
show as "connected" but are actually out of range. Combined with the
2-consecutive-sweep eviction hardening, actual eviction takes up to 5s.

**Suggestion:** Reduce the multiplier to **6× for Performance** and **8× for
Balanced**, keeping 10× for PowerSaver (where the long ad interval genuinely
needs more tolerance):

| Mode | Ad Interval | Timeout (proposed) | Current |
|------|-------------|-------------------|---------|
| Performance | 250ms | 1.5s (6×) | 2.5s (10×) |
| Balanced | 500ms | 4s (8×) | 5s (10×) |
| PowerSaver | 1000ms | 10s (10×) | 10s (10×) |

**Why better:** Faster eviction of gone peers in Performance mode, where rapid
topology changes are most likely (many connections, fast scanning). Reduces
ghost peers and improves routing table accuracy.

---

## 7. Architecture & API Design

### 🟡 F-21: `sweep()` Requires External Orchestration — Should Be Automatic

**Current (from spec §10.10):** `MeshStateManager` orchestrates periodic
sweeps via the sweep timer. But the public API exposes manual `sweep()`,
`sweepStaleTransfers()`, `sweepStaleReassemblies()`, etc. The threat model
notes: *"State sweep automation is available but must be called by the
application layer."*

**Problem:** Requiring the Consuming App to call sweep methods is an
antipattern for a library. If the app forgets (or doesn't know it should),
memory grows unboundedly. The library owns the state — it should own the
cleanup.

**Suggestion:** Make all sweeps **automatic and internal**, driven by the
existing sweep timer. Remove the manual `sweep*()` methods from the public
API (or keep them as `internal` for testing). The library should never require
the Consuming App to manage its own memory.

**Why better:** Eliminates an entire class of memory leak bugs in consuming
apps. Simplifies the public API surface. The library is already running
periodic timers — piggyback the sweeps on those.

---

### 🟡 F-22: `Map<String, Any>` Diagnostic Payload — Type-Unsafe

**Current:** `DiagnosticEvent.payload` is `Map<String, Any>`.

**Problem:** Untyped maps force consumers to cast values, guess key names, and
handle missing keys. This is the opposite of Kotlin's type-safe philosophy.
It's also a performance concern — boxing primitives into `Any` creates garbage
on every diagnostic event.

**Suggestion:** Use a **sealed class hierarchy** per diagnostic code (or a
common sealed interface with per-code data classes):

```kotlin
sealed interface DiagnosticPayload {
    data class DecryptionFailed(val peerId: ByteArray, val reason: String) : DiagnosticPayload
    data class RateLimitHit(val peerId: ByteArray, val limit: Int, val window: Long) : DiagnosticPayload
    data class RouteChanged(val destination: String, val cost: Double) : DiagnosticPayload
    // ... one per DiagnosticCode
}
```

**Why better:** Compile-time type safety. No string key lookups. No boxing.
Exhaustive `when` matching in Kotlin. Better IDE support (autocomplete fields
instead of guessing string keys).

**Trade-off:** More code to maintain (23 data classes). But each is trivial,
and the type safety pays for itself immediately. In a greenfield rewrite,
this is a clear improvement.

---

### 🟢 F-23: Configuration — 40+ Fields on One Data Class

**Current:** `MeshLinkConfig` has 40+ fields in a single flat data class.

**Problem:** A flat config with 40+ fields is overwhelming for new consumers.
It's hard to discover which fields matter for a given use case. The presets
help, but the underlying type is still a wall of parameters.

**Suggestion:** Group fields into **nested config objects:**

```kotlin
data class MeshLinkConfig(
    val messaging: MessagingConfig = MessagingConfig(),
    val transport: TransportConfig = TransportConfig(),
    val security: SecurityConfig = SecurityConfig(),
    val power: PowerConfig = PowerConfig(),
    val routing: RoutingConfig = RoutingConfig(),
    val diagnostics: DiagnosticsConfig = DiagnosticsConfig(),
)
```

Each nested config has 5–8 fields. The DSL builder still works via nested
scoping: `meshLinkConfig { security { trustMode = SOFT_REPIN } }`.

**Why better:** Discoverability — consumers browse groups instead of scrolling
40 fields. Related settings are co-located. Easier to document per-group.
Default values per concern are obvious.

---

## 8. Summary Matrix

| ID | Area | Impact | Effort | Description |
|----|------|--------|--------|-------------|
| F-01 | Transport | 🔴 High | Medium | Remove 12-byte GATT peer ID framing; resolve once per connection |
| F-02 | Wire Format | 🟡 Medium | Low | Standardize on little-endian everywhere |
| F-03 | Wire Format | 🟡 Medium | Low | L2CAP frame header: 2-byte length instead of 3 |
| F-04 | Wire Format | 🟡 Medium | Low | Reduce broadcast appIdHash from 8 to 2 bytes |
| F-05 | Wire Format | 🟢 Low | Low | Remove redundant signerPublicKey from Delivery ACK |
| F-06 | Crypto | 🔴 High | High | Session-ratchet for repeated Noise K sends (avoid per-msg DH) |
| F-07 | Identity | 🟡 Medium | Medium | 8-byte peer IDs instead of 12 (64-bit collision resistance) |
| F-08 | Security | 🟡 Medium | Medium | Move replay counter inside E2E payload (not cleartext envelope) |
| F-09 | Identity | 🟢 Low | Low | Derive X25519 from Ed25519 (one keypair, not two) |
| F-10 | Routing | 🔴 High | Medium | Differential (incremental) Updates instead of periodic full dump |
| F-11 | Routing | 🟡 Medium | Low | Continuous freshness decay instead of binary 1.0/1.5 step |
| F-12 | Routing | 🟡 Medium | High | Bloom filter visited list (fixed 16B vs. variable 12–120B) |
| F-13 | Memory | 🟢 Low | Medium | Flat byte-array DedupSet instead of LinkedHashMap |
| F-14 | Transfer | 🔴 High | Low | Link-quality-informed AIMD initial window |
| F-15 | Transfer | 🟡 Medium | Low | Weighted round-robin by priority instead of pure round-robin |
| F-16 | Transfer | 🟡 Medium | Medium | L2CAP chunk size renegotiation on power mode change |
| F-17 | Messaging | 🟡 Medium | Medium | Allow chunked broadcasts (remove single-write limitation) |
| F-18 | Delivery | 🟢 Low | Low | Increase Delivery ACK retries to 3 with exponential backoff |
| F-19 | Power | 🟡 Medium | Medium | Continuous power parameter scaling instead of 3 tiers |
| F-20 | Presence | 🟢 Low | Low | Reduce presence timeout multiplier for Performance mode |
| F-21 | API | 🟡 Medium | Low | Make sweeps automatic/internal, remove from public API |
| F-22 | API | 🟡 Medium | Medium | Type-safe sealed diagnostic payloads instead of `Map<String, Any>` |
| F-23 | API | 🟢 Low | Low | Nested config groups instead of flat 40-field class |

### Priority Recommendations for Greenfield

**Do first (high impact, foundational):**
- F-01 (GATT framing), F-08 (replay counter inside E2E), F-10 (differential routing updates), F-14 (AIMD cold start)

**Do next (medium impact, good ROI):**
- F-02 (endianness), F-06 (session ratchet), F-07 (8-byte peer IDs), F-11 (freshness decay), F-15 (weighted round-robin), F-21 (automatic sweeps), F-22 (typed diagnostics)

**Consider (lower urgency, polish):**
- F-03, F-04, F-05, F-09, F-12, F-13, F-16, F-17, F-18, F-19, F-20, F-23

---

*End of analysis.*
