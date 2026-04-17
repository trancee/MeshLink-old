# Quality Constitution: MeshLink

## Purpose

MeshLink is a security-critical BLE mesh messaging library handling encrypted
multi-hop peer-to-peer communication with no servers. Quality here means more
than "tests pass" — it means:

- **Deming** ("quality is built in, not inspected in") — Every AI session
  working on MeshLink inherits this quality playbook, the AGENTS.md bootstrap,
  and the existing 1,240+ test suite. Quality is embedded in the development
  process, not bolted on after the fact.

- **Juran** ("fitness for use") — For MeshLink, fitness means: (1) messages
  arrive at the correct recipient and only the correct recipient can read
  them, (2) relay peers never see plaintext, (3) the mesh converges to
  correct routes after topology changes, (4) the system degrades gracefully
  under battery pressure, BLE interference, and adversarial conditions. A
  system with 95% test coverage that silently delivers ciphertext as
  plaintext on decryption failure is unfit.

- **Crosby** ("quality is free") — The cost of a security vulnerability in a
  mesh encryption library dwarfs the cost of maintaining thorough tests. A
  subtle bug in replay protection, route cost validation, or key zeroization
  could compromise every deployment simultaneously with no server-side fix
  possible.

## Coverage Targets

| Subsystem | Target | Why |
|-----------|--------|-----|
| `crypto/` (SecurityEngine, NoiseK, NoiseXX, ReplayGuard) | 95% | Crypto bugs produce silently wrong output: delivering ciphertext as plaintext (H1), accepting replayed messages, leaking key material. The STRIDE-A audit found 8 findings in this area. |
| `wire/` (WireCodec, TlvCodec, ChunkCodec) | 95% | Wire format parsing errors cause cross-platform incompatibility. Endianness mistakes, off-by-one in TLV, or wrong type codes silently corrupt messages between Android and iOS. Golden vector tests are the safety net. |
| `routing/` (RoutingEngine, RoutingTable, PresenceTracker) | 90% | Babel feasibility condition violations cause routing loops. Route cost sanity bypass enables blackhole attacks (FIND-05). Convergence failures leave peers unreachable. |
| `transfer/` (TransferEngine, SackTracker, AimdController) | 90% | SACK/AIMD bugs cause silent data loss during chunked transfers. Resume-from-offset errors corrupt reassembled payloads. |
| `dispatch/` (MessageDispatcher, InboundValidator, SendCoordinator) | 85% | Dispatch is the gatekeeper: pre-handshake message gate (H2), rate limiting, replay rejection, unseal-or-drop (H1). A bypass here defeats the entire security model. |
| `power/` (PowerManager, PowerCoordinator, TieredShedder) | 85% | Power mode transitions affect scan duty cycle, concurrent transfer limits, and connection eviction. Wrong thresholds drain battery or starve connectivity. |
| `config/` and `util/` | 80% | Config validation prevents invalid combinations (mtu > maxMessageSize). Utilities like CircuitBreaker and RateLimiter are correctness-critical but lower blast radius. |

## Coverage Theater Prevention

The following test patterns inflate coverage without catching real bugs in MeshLink:

- **Asserting a `Result` is `success` without checking the inner value.** `assertTrue(result.isSuccess)` passes even if the result contains garbage data.
- **Testing that `WireCodec.encode()`/`decode()` round-trips without verifying specific byte offsets.** Round-trip confirms symmetry but not correctness — both encode and decode could agree on the wrong format.
- **Creating a `MeshLink` instance and calling `start()` without simulating any BLE events.** This tests constructor wiring, not mesh behavior.
- **Asserting `flow.first()` emits *something* without checking the emitted value's fields.** Verifies emission machinery, not message correctness.
- **Testing `SecurityEngine.seal()`/`unseal()` with known keys but never testing with tampered ciphertext, truncated payloads, or wrong sender keys.** Happy-path crypto tests miss the security boundaries.
- **Testing routing with a single peer.** Routing bugs manifest with 3+ peers, multi-hop paths, and concurrent topology changes.

## Fitness-to-Purpose Scenarios

### Scenario 1: Ciphertext Delivered as Plaintext on Decryption Failure

**Requirement tag:** [Req: formal — Design §5 H1]

**What happened:** Before H1 was implemented, `unsealOrPassthrough()` in the
inbound path returned raw ciphertext as plaintext when E2E decryption failed.
An attacker who injects a routed message (type 0x0A) with crafted bytes could
deliver arbitrary content to the consuming app's `messages` flow, bypassing
all E2E authentication. The app would display attacker-controlled text as if
it came from a trusted peer. With ~12 bytes of peer ID and ~16 bytes of
message ID, a single BLE frame could inject a convincing spoofed message.

**The requirement:** `InboundValidator.unsealOrDrop()` MUST return `null` on
any decryption failure for routed messages. `MessageDispatcher` MUST perform
an early return (drop the message) when `unsealOrDrop()` returns `null`.

**How to verify:** Send a routed message with a tampered E2E payload to a
destination peer. Assert the message is NOT emitted on the `messages` flow.
Assert `DECRYPTION_FAILED` diagnostic is emitted.

### Scenario 2: Pre-Handshake Chunk Injection

**Requirement tag:** [Req: formal — Design §5 H2]

**What happened:** Direct transfer types (CHUNK 0x05, CHUNK_ACK 0x06, NACK
0x07, RESUME_REQUEST 0x08, DELIVERY_ACK 0x0B) bypass E2E encryption — they
rely on the hop-by-hop Noise XX transport cipher for confidentiality. If
these types are accepted before the Noise XX handshake completes, an
unauthenticated attacker within BLE range (~30m) can inject raw chunks that
are treated as legitimate transfer data, potentially corrupting an in-flight
reassembly buffer.

**The requirement:** `MessageDispatcher` MUST reject types 0x05–0x08 and
0x0B from peers that have not completed Noise XX handshake. Only types 0x00
(handshake), 0x01 (keepalive), 0x02 (rotation), 0x03 (hello), 0x04
(update), 0x09 (broadcast), and 0x0A (routed) are allowed pre-handshake.

**How to verify:** Send a CHUNK frame from a peer that has NOT completed
handshake. Assert it is rejected and a diagnostic is emitted. Repeat for
all blocked types.

### Scenario 3: Replay Counter Zero Bypass

**Requirement tag:** [Req: formal — Design §5 R4]

**What happened:** If replay counter validation accepts counter value `0` when
encryption is active, an attacker who captures any routed message can strip
the replay counter (set it to 0) and the recipient's replay guard would
accept it as a new message. This effectively disables replay protection for
all encrypted traffic.

**The requirement:** `InboundValidator.checkReplay()` MUST reject replay
counter `0` when `requireEncryption = true` AND crypto is configured.

**How to verify:** Create a config with `requireEncryption = true`. Send a
routed message with replay counter = 0. Assert `checkReplay()` returns
`false`.

### Scenario 4: Route Cost Sanity Bypass (Blackhole Attack)

**Requirement tag:** [Req: formal — Design §5 H4 / Threat Model FIND-05]

**What happened:** A malicious authenticated peer broadcasts Babel Updates
with `metric=0.1` for all destinations, becoming the preferred next-hop for
the entire mesh. It then drops all forwarded messages (blackhole). Without
cost sanity validation, the routing table accepts these artificially low
costs because they pass the Babel feasibility condition (low metric < any FD).
In a 10-peer mesh, this routes 100% of multi-hop traffic through the attacker.

**The requirement:** `RoutingEngine.addRoute()` MUST validate that the
advertised cost is at least the measured link cost to the next-hop neighbor.
Routes with costs below the link cost floor MUST be clamped.

**How to verify:** Register a peer with a known link cost (e.g., 3.0). Add a
route via that peer with cost 0.1. Assert the stored route cost is clamped
to at least 3.0. Then add a route with cost 5.0 and assert it is accepted
as-is.

### Scenario 5: Key Material Lingers After Clear

**Requirement tag:** [Req: formal — Design §5 H5 / R3]

**What happened:** `SecurityEngine.clear()` removed map references but did
not zeroize the underlying `ByteArray` contents. After `stop()` or identity
rotation, old private keys, session secrets, and peer public keys remained in
heap memory. A memory dump (cold-boot attack, debug attach, core dump) could
extract old key material, enabling retroactive decryption of captured traffic.
On JVM this is best-effort (GC may retain copies), but the explicit zeroize
reduces the exposure window from "until GC" to "immediately."

**The requirement:** `SecurityEngine.clear()` MUST call `zeroize()` on all
private keys, session secrets, peer public keys, and transport cipher keys
BEFORE removing map references.

**How to verify:** Create a SecurityEngine with known keys. Call `clear()`.
Verify that the original key byte arrays have been zeroed (all bytes == 0).

### Scenario 6: Babel Feasibility Condition Violation Causes Routing Loop

**Requirement tag:** [Req: formal — Design §4 / RFC 8966 §2.4]

**What happened:** The Babel feasibility condition (D(B) < FD(A)) guarantees
loop-freedom. If `handleUpdate()` accepts a route with the same sequence
number but metric >= feasibility distance, a count-to-infinity routing loop
can form. In a 5-peer linear topology (A→B→C→D→E), if C loses its link to D,
incorrect feasibility checks cause A and B to keep routing to each other via
C, each advertising incrementally higher metrics until the hop limit is
exhausted. Messages bounce between A, B, and C consuming BLE bandwidth and
battery for up to 10 hops × 5 seconds = 50 seconds before TTL expiry.

**The requirement:** `RoutingEngine.handleUpdate()` MUST reject Updates where
`seqNo == existingSeqNo AND totalMetric >= feasibilityDistance[destination]`.

**How to verify:** Install a route to destination D via next-hop B with
metric 5.0. Record feasibility distance as 5.0. Send an Update with same
seqNo and metric 6.0. Assert the route is NOT updated. Send an Update with
same seqNo and metric 4.0. Assert the route IS updated.

### Scenario 7: Lifecycle State Machine Violation

**Requirement tag:** [Req: formal — Design §10]

**What happened:** `MeshLink` has 6 lifecycle states: UNINITIALIZED, RUNNING,
PAUSED, STOPPED, RECOVERABLE, TERMINAL. Calling `send()` in UNINITIALIZED
or STOPPED state should throw `IllegalStateException`. Calling `send()` in
TERMINAL state should also throw. But calling `start()` in TERMINAL should
throw while `start()` in STOPPED should succeed. If the state machine
transitions are wrong, `start()` after `stop()` silently fails (no BLE
activity) or `send()` in PAUSED state loses messages instead of queuing them.

**Note:** Key rotation (`rotateIdentity()`) has a 75-second grace period for
old-key sessions, but this has NEVER been tested in a real multi-peer mesh.
The interaction between rotation state, lifecycle state, and connection
eviction grace periods is the most fragile untested area.

**The requirement:** State transitions must follow: UNINITIALIZED→RUNNING,
RUNNING→{PAUSED,STOPPED}, PAUSED→{RUNNING,STOPPED}, STOPPED→RUNNING,
RECOVERABLE→RUNNING, TERMINAL→(throw on start). `send()` must work in
RUNNING and PAUSED. `stop()` must be idempotent from any state.

**How to verify:** Exercise each state transition. Assert `send()` works in
RUNNING and PAUSED. Assert `start()` from TERMINAL throws. Assert `stop()`
is safe from all states. Assert `send()` from STOPPED throws.

### Scenario 8: Transport Cipher Nonce Desync on L2CAP Fallback

**Requirement tag:** [Req: formal — Design §3 L2CAP encryption]

**What happened:** Each Noise XX transport cipher maintains a monotonic nonce
counter for ChaCha20-Poly1305. If the L2CAP channel drops mid-transfer and
GATT fallback occurs, but the nonce counter is not properly synchronized,
subsequent GATT frames will be encrypted with nonces the receiver doesn't
expect. Every frame after the desync fails decryption, effectively
disconnecting the peer until a fresh handshake. If 3 desyncs occur in 5
minutes, the peer is demoted to GATT-only for 30 minutes.

**The requirement:** `TransportCipher` nonce counters must be monotonically
increasing and survive transport mode changes. On L2CAP teardown, partial
frames must be discarded. The circuit breaker (3 desyncs in 5 min) must
trigger GATT-only demotion.

**Note:** This scenario has NOT been tested on real BLE hardware — L2CAP
fallback logic has only been exercised via VirtualMeshTransport. No real OEM
BLE stack bugs have been encountered yet.

**How to verify:** Create a TransportCipher pair. Encrypt N frames. Simulate
nonce desync by advancing sender's nonce without receiver. Assert decryption
fails. Verify the cipher rejects out-of-order nonces.

### Scenario 9: Buffer Eviction Loses High-Priority Own Message

**Requirement tag:** [Req: formal — Design §4 Message Buffering]

**What happened:** When the message buffer is full, eviction follows a tiered
policy: Tier 1 (no-route messages), Tier 2 (relay messages), Tier 3 (own
outbound). Within each tier, lowest priority first, then lowest TTL. If the
eviction policy doesn't properly protect Tier 3, a flood of relay traffic
(75% relay cap) combined with buffer pressure can evict the user's own
high-priority messages. The user calls `send()` with priority=1 (high),
gets `SendResult.Sent`, but the message is silently evicted before
transmission.

**The requirement:** `BufferEvictionPolicy` MUST evict Tier 1 and Tier 2
messages before any Tier 3 message. Within Tier 3, high-priority messages
(priority > 0) must be evicted last.

**How to verify:** Fill the buffer with relay messages. Add a high-priority
own-outbound message. Trigger eviction. Assert the high-priority own message
survives while relay messages are evicted.

### Scenario 10: Wire Format Endianness Mismatch Between Platforms

**Requirement tag:** [Req: formal — Wire Format Spec / Design §3]

**What happened:** MeshLink uses mixed endianness: most fields are
little-endian (chunk offsets, replay counters, SACK bitmasks) but some are
big-endian (protocol version, timestamps, L2CAP PSM in handshake payload).
If a developer adds a new field and uses the wrong endianness, Android
(little-endian ARM) and iOS (little-endian ARM but big-endian in protocol)
will disagree on field values. A 2-byte PSM value of 0x0180 read as
little-endian gives 384, read as big-endian gives 32769. The L2CAP
connection attempt fails silently, falling back to GATT with no error.

**The requirement:** Every multi-byte field in `WireCodec`, `RoutingCodec`,
`MessagingCodec`, `ControlCodec`, and `ChunkCodec` MUST use the endianness
specified in `wire-format-spec.md`. Golden vector tests MUST exist for every
message type with inline hex comments per field.

**How to verify:** Run `WireFormatGoldenVectorsTest`. Each test encodes a
message, compares the raw bytes against a known-good hex string, then
decodes and verifies field values match. Any endianness error causes a byte
mismatch.

### Scenario 11: Unauthenticated Route Injection via Pre-Handshake Hello/Update

**Requirement tag:** [Req: formal — Delta Analysis FIND-NEW-02]

**What happened:** Hello (0x03) and Update (0x04) messages were originally in
the `preAuthAllowed` set in `MessageDispatcher`, allowing processing BEFORE
Noise XX handshake completion. This was discovered and fixed during a delta
threat model analysis. A rogue BLE device within ~30m could inject fabricated
Babel Updates to become the preferred next-hop and blackhole traffic. This is
now a **regression-prevention scenario** — the fix is in place but the pattern
could recur if new message types are carelessly added to the pre-auth list.

**The requirement:** `MessageDispatcher` MUST NOT process Hello or Update
messages from peers that have not completed Noise XX handshake.

**How to verify:** Send a Hello frame from an unauthenticated peer. Assert
the routing engine does NOT add the peer. Verify `TYPE_HELLO` and
`TYPE_UPDATE` are NOT in the `preAuthAllowed` check at
`MessageDispatcher.kt:87`.

### Scenario 12: Broadcast Relay Bypasses Per-Sender Rate Limiting

**Requirement tag:** [Req: formal — Delta Analysis FIND-NEW-03]

**What happened:** When a broadcast was received and reflooded to neighbors,
`handleBroadcast()` iterated over all known peers and called `sendFrame()`
directly WITHOUT passing through `checkRelayRate()`. In contrast, routed
message forwarding explicitly called `checkRelayRate()` before forwarding.
A single attacker could force every peer in the mesh to reflood a burst of
distinct signed broadcasts (each with unique message IDs) without per-sender
throttling at the relay layer. With 10 hops and 5 neighbors, 10 unique
broadcasts × 10 hops × 5 neighbors = ~500 relay messages per burst,
draining battery and consuming BLE bandwidth.

**The requirement:** Broadcast reflooding MUST apply the same per-sender
rate limit (`checkRelayRate()`) as routed message forwarding.

**How to verify:** Flood a peer with broadcasts exceeding the rate limit
from the same origin. Assert that broadcast relay is throttled and
`RATE_LIMIT_HIT` diagnostic is emitted.

### Scenario 13: Constant-Time Comparison Requirement for Key Operations

**Requirement tag:** [Req: formal — Design §5 R2 / Delta Analysis FIND-NEW-04]

**What happened:** `SecurityEngine` originally used `contentEquals` (which
short-circuits on first differing byte) for three security-sensitive key
comparisons. This was fixed during delta analysis — all three sites now use
`constantTimeEquals`. This is a **regression-prevention scenario** to ensure
future key comparisons also use constant-time operations.

**The requirement:** ALL key comparisons in `SecurityEngine` MUST use
`constantTimeEquals()`, never `contentEquals`.

**How to verify:** `grep -n "contentEquals" SecurityEngine.kt` must return
zero results. Verify `constantTimeEquals` at lines 179, 227, 282.

### Scenario 14: JVM/Linux Master Key File Permissions

**Requirement tag:** [Req: formal — Delta Analysis FIND-NEW-01]

**What happened:** `JvmFileSecureStorage` and `LinuxFileSecureStorage` both
generated a 256-bit master encryption key and stored it as a file at
`~/.meshlink/master.key`. The key file inherited default umask permissions —
potentially `0644` (world-readable). Any process or user with read access
could recover the master key and decrypt all persisted identity keys, TOFU
pins, and replay counters. This enables full identity impersonation.

**The requirement:** Master key files MUST be created with owner-only
permissions (`rw-------` / `0600`). JVM must use
`PosixFilePermissions.asFileAttribute("rw-------")`. Linux must `chmod`
after write.

**How to verify:** Start MeshLink on JVM. Check that
`~/.meshlink/master.key` has permissions `-rw-------`. On Linux, verify
`chmod(keyPath, 0x180u)` is called after file write.

### Scenario 15: Concurrent Transfer Limit Silently Drops Outbound Messages

**Requirement tag:** [Req: inferred — from TransferEngine.beginSend() guard]

**What happened:** `TransferEngine.beginSend()` checks
`outbound.size >= maxConcurrentOutbound()` and returns `null` when the
concurrent outbound transfer limit is reached. In `MeshEngine.doDirectSend()`
and `doRoutedSend()`, a `null` return from `beginSend()` propagates as
`Result.failure()` with "Concurrent transfer limit exceeded". However, the
power mode can reduce `maxConcurrentOutbound` from 8 (PERFORMANCE) to 1
(POWER_SAVER) dynamically. If 2 outbound transfers are in-flight when a
mode transition drops the limit to 1, subsequent `send()` calls fail
immediately even though the existing transfers are almost complete. Under
POWER_SAVER with 1 concurrent slot, a burst of 5 messages loses 4 — the
app gets `IllegalStateException` for each, with no retry or queue-on-limit
mechanism.

**The requirement:** When `beginSend()` returns `null`, `MeshEngine` MUST
either queue the message for deferred send (similar to `SendDecision.Paused`)
or propagate a `SendResult.Queued` with a reason indicating the transfer
limit, NOT an opaque exception. Existing in-flight transfers from a
higher power mode MUST be allowed to complete (not aborted on mode change).

**How to verify:** Set power mode to POWER_SAVER (maxConcurrentOutbound=1).
Start one chunked transfer. Attempt a second `send()`. Assert the result
is `SendResult.Queued` (not an exception). Complete the first transfer.
Assert the queued message is sent.

### Scenario 16: Inbound Reassembly Exhaustion Attack

**Requirement tag:** [Req: inferred — from TransferEngine.onChunkReceived() guard]

**What happened:** `TransferEngine.onChunkReceived()` rejects new inbound
transfers when `inbound.size >= maxConcurrentInboundSessions` (default 100).
An attacker who sends chunk 0 of 100 different fake message IDs (each
requiring only a single small BLE frame) can exhaust the inbound session
table. All subsequent legitimate multi-chunk transfers from any peer are
rejected with `ChunkAcceptResult.Rejected`. The attacker needs ~100 BLE
frames (~1.2 KB total) to block all inbound chunked messaging. The
sessions persist until swept by `sweepStaleInbound()`, which runs on the
keepalive interval (default 15 seconds).

**The requirement:** Inbound session capacity MUST be partitioned or
prioritized by peer — a single peer should not be able to consume all
100 slots. At minimum, `sweepStaleInbound()` MUST run frequently enough
that stale attack sessions are cleaned before legitimate sessions are
blocked.

**How to verify:** Fill the inbound session table with 100 sessions from
peer A. Attempt to receive a chunk from peer B. Assert it is either
accepted (if per-peer partitioning exists) or that sweeping the stale
sessions from peer A allows peer B's transfer to proceed.

### Scenario 17: Pending Message Silent Expiry

**Requirement tag:** [Req: inferred — from DeliveryPipeline.sweepExpiredPending() behavior]

**What happened:** When a route to a destination is unknown, `MeshEngine.send()`
queues the message in `pendingMessages` and returns `SendResult.Queued` with
`QueueReason.ROUTE_PENDING`. These pending messages are swept by
`sweepExpiredPending()` based on `storePendingTtlMillis`. If no route is
discovered within the TTL window, the message is silently removed — no
`TransferFailure` is emitted, no diagnostic event fires, and the app
received `SendResult.Queued` (implying eventual delivery). The app has no
way to know the message was dropped. With a 60-second TTL and a mesh that
takes 90 seconds to converge after a partition, all messages queued during
the partition are silently lost.

**The requirement:** When `sweepExpiredPending()` removes expired messages,
a `TransferFailure` with `DeliveryOutcome.FAILED_DELIVERY_TIMEOUT` MUST be
emitted for each, and a `DELIVERY_TIMEOUT` diagnostic MUST be logged.

**How to verify:** Queue a message with `ROUTE_PENDING`. Advance the clock
past `storePendingTtlMillis`. Call `sweepExpiredPending()`. Assert a
`TransferFailure` is emitted on the `transferFailures` flow.

### Scenario 18: Rotation Announcement Rejected Due to Clock Skew

**Requirement tag:** [Req: inferred — from SecurityEngine.handleRotationAnnouncement() behavior]

**What happened:** `handleRotationAnnouncement()` validates timestamp
freshness with a ±`rotationFreshnessWindowMillis` window (default 30s).
On mobile devices, the monotonic clock (`currentTimeMillis()`) can drift
relative to peers' clocks by seconds or more. In a field deployment where
peer A's clock is 35 seconds ahead of peer B, every rotation announcement
from A is rejected by B as `Stale`. B continues using A's old public key.
Subsequent E2E encryption to A fails (wrong key), silently dropping all
messages. Neither peer receives a diagnostic indicating the real cause.

**The requirement:** Rotation freshness window MUST be configurable and
default to a value that tolerates typical mobile clock skew (60+ seconds).
When a rotation is rejected as `Stale`, a diagnostic MUST be emitted with
the timestamp delta so the operator can detect clock skew issues.

**How to verify:** Create two SecurityEngines with clocks skewed by 40
seconds. Have engine A rotate identity. Send the announcement to engine B.
With default 30s window, assert rejection. With 60s window, assert
acceptance.

## AI Session Quality Discipline

1. Read `QUALITY.md` and `AGENTS.md` before starting work.
2. Run `./gradlew detekt` (zero-issue policy) before committing.
3. Run `./gradlew :meshlink:jvmTest --parallel` before marking any task complete.
4. Add tests for new functionality — not just happy path but edge cases and boundary conditions.
5. Update this file if new failure modes are discovered.
6. Output a Quality Compliance Checklist before ending a session.
7. Never remove a fitness-to-purpose scenario. Only add new ones.
8. For crypto changes: also run golden vector tests and fuzz tests.

## The Human Gate

These require human judgment — AI cannot decide alone:

- **Trust mode defaults** — Whether `SOFT_REPIN` vs `STRICT` is appropriate for a deployment
- **Power mode thresholds** — Battery percentage breakpoints depend on device hardware
- **Rate limit tuning** — 20 msg/min per sender works for chat; IoT sensors need different values
- **Key rotation UX** — How the consuming app presents `KeyChangeEvent` to users
- **Security audit findings** — STRIDE-A findings that change the threat model need human review
- **Wire format changes** — Any change to byte layouts affects all platforms and requires cross-platform testing on real hardware
- **BLE transport quirks** — OEM-specific BLE stack bugs (Samsung L2CAP, OnePlus GATT) require device-specific testing
