# MeshLink Code Review — Review Council Report

**Date:** 2026-04-18
**Scope:** Full codebase — 110 source files, 12 focus areas per RUN_CODE_REVIEW.md
**Reviewers:** 4-member council (Security Engineer, Protocol Engineer, Systems Engineer, QA/Domain Expert)
**Baseline:** 1,550 tests passing, 97.1% line coverage, detekt clean

---

## Review Decision: FIX FIRST

The codebase demonstrates strong security engineering and protocol correctness overall. However, the review council uncovered **2 critical bugs** (phantom delivery failures, chunk DoS), a **routing correctness bug** at sequence number wraparound, and several high-severity issues in the transfer pipeline and lifecycle management. The critical and high routing findings should be fixed before shipping.

---

## Critical Findings

### C1: Orphaned delivery deadline on `beginSend` null return
**File:** `MeshEngine.kt` L787-806
**Focus Area:** 11 (Transfer Concurrency)
**Reviewer:** Systems Engineer (SA24)

`deliveryPipeline.registerOutbound(...)` is called at L787 **before** `transferEngine.beginSend(...)` at L800. When `beginSend` returns null (concurrent limit reached), the deadline coroutine is left alive against a key with no outbound session. When the deadline fires, it emits a spurious `TransferFailure` to the caller for a message that was never actually sent — it was queued. Under `POWER_SAVER` with `maxConcurrentOutbound = 1`, burst sends will generate phantom delivery-timeout failures.

**Fix:** Register the delivery deadline only after `beginSend` returns a non-null handle, or cancel the deadline on the null path.

---

### C2: Inbound chunk sequence number not bounds-checked against totalChunks
**File:** `TransferEngine.kt` L88-115
**Focus Area:** 6 (Transfer Engine)
**Reviewer:** Systems Engineer (SA24)

`onChunkReceived` writes `state.chunks[seqNum] = chunkPayload` at L104 without checking `seqNum in 0 until totalChunks`. The `SackTracker` ignores out-of-range seq numbers, but the chunks map accepts any key. A malicious sender transmitting a chunk with `seqNum = totalChunks` creates a session that can never complete (because `isComplete()` checks the bounded `received` array, not the map). The session stays open until stale sweep — a bounded DoS under high inbound volume.

**Fix:** Add `if (seqNum !in 0 until totalChunks) return ChunkAcceptResult.Rejected` before the map write.

---

### C3: PayloadEnvelope.unwrap silently corrupts payload when compressionEnabled=false
**File:** `util/PayloadEnvelope.kt` L64-76
**Focus Area:** Cross-cutting (Utilities)
**Reviewer:** QA/Domain Expert (SA25)

`wrap()` always prepends a `0x00` type byte even when `compressionEnabled=false`. But `unwrap()` short-circuits at L64 with `return envelope` when compression is disabled, returning the raw `[0x00, ...payload...]` bytes **without stripping the envelope byte**. Every received message when compression is disabled has a **leading zero byte prepended** to the application payload.

**Impact:** Silent data corruption on every message when compression is off.
**Fix:** Strip the envelope byte unconditionally, or skip wrapping entirely when compression is disabled.

---

## High Findings

### H1: `start()` from STOPPED may inherit cancelled parent Job
**File:** `MeshLink.kt` L147-185
**Focus Area:** 5 (Lifecycle)
**Reviewer:** Systems Engineer (SA24)

`start()` allows re-entry from STOPPED. The `baseContext` from the constructor is reused. If that context contains an already-cancelled `Job`, the new `CoroutineScope(baseContext + SupervisorJob())` will have a cancelled parent, and all coroutines will immediately cancel. `SupervisorJob()` does not insulate against a cancelled parent. `start()` returns `Result.success` but nothing actually runs — silent failure.

**Fix:** Validate `baseContext[Job]?.isActive != false` before constructing the new scope, or always use `SupervisorJob()` without a parent.

---

### H2: `stop()` calls `clearState()` while shutdown coroutine may still be active
**File:** `MeshLink.kt` L215-231
**Focus Area:** 5 (Lifecycle)
**Reviewer:** Systems Engineer (SA24)

`stop()` launches a fire-and-forget `shutdownScope` for `transport.stopAll()`, then immediately calls `clearState()` synchronously. Transport callbacks during shutdown will call into cleared state — potential NPE or corrupt maps.

**Fix:** Either await the shutdown scope or mark engine state as "draining" to reject callbacks during shutdown.

---

### H3: `doDirectSend` encrypts before concurrency check — wasted CPU
**File:** `MeshEngine.kt` L798-807
**Focus Area:** 11 (Transfer Concurrency)
**Reviewer:** Systems Engineer (SA24)

`wrapAndSeal(...)` performs Noise K encryption + DEFLATE compression at L798 **before** `beginSend()` at L800. If `beginSend` returns null (limit reached), the ciphertext is discarded. Under `POWER_SAVER`, burst sends encrypt every payload then throw it away.

**Fix:** Move `beginSend()` before `wrapAndSeal()`, or at minimum check `transferEngine.canBeginSend()` first.

---

### H4: `GracefulDrainManager.expiredPeers()` is never polled
**File:** `GracefulDrainManager.kt`
**Focus Area:** 7 (Power Management)
**Reviewer:** Systems Engineer (SA24)

`expiredPeers()` returns peers whose grace period has lapsed, but no code ever calls it. Transfer protection prevents eviction during active transfers, but the follow-up disconnect after grace expiry never executes. Dead logic that creates the impression of graceful drain while never completing the disconnect step.

---

### H5: AIMD `onAck()` increments window once per ACK, not once per RTT
**File:** `AimdController.kt` L18-25
**Focus Area:** 6 (Transfer Engine)
**Reviewer:** Systems Engineer (SA24)

Classic AIMD increases the window by 1 per RTT (one full pass). The current implementation increments `window += 2` on every ACK. Under high throughput with many chunks ACKed per RTT, the window grows far faster than intended — O(n) per RTT instead of O(1). This overestimates available BLE bandwidth and causes congestion-related drops.

---

### H6: PowerModeEngine asymmetric dead zone
**File:** `PowerModeEngine.kt` L64-80
**Focus Area:** 7 (Power Management)
**Reviewer:** Systems Engineer (SA24)

Downward dead zone is only applied to the lower threshold but not the upper. `PERFORMANCE → BALANCED` transition has zero explicit hysteresis for downward movement — only time-based hysteresis guards it. Inconsistent with the comment "prevents flapping when battery oscillates near a boundary."

**QUESTION:** Is the asymmetric dead zone intentional (time-based hysteresis only for downward transitions)?

---

### H7: SackTracker `missingChunks()` reports all chunks past window as missing
**File:** `SackTracker.kt` L35-47
**Focus Area:** 6 (Transfer Engine)
**Reviewer:** Systems Engineer (SA24)

Chunks with offset ≥ 64 from the base are unconditionally reported as missing even if received. If used for retransmit selection, this causes unnecessary retransmission of all chunks beyond the 64-bit SACK window.

**QUESTION:** Is this function used for retransmit decisions, or only diagnostics?

---

### H8: Route selection sort breaks at seqno wraparound
**File:** `RoutingTable.kt` L82
**Focus Area:** 4 (Routing)
**Reviewer:** Protocol Engineer (SA23)

`bestRoute()` sorts by raw `UInt` comparison. At wraparound (65535→0), stale routes are preferred over fresh ones. Fires once per ~18 hours of continuous operation.
**Fix:** Sort using modular `isSeqNoNewer` comparison.

---

### H9: TlvCodec silent truncation on large extension bodies
**File:** `TlvCodec.kt` L37-38
**Focus Area:** 3 (Wire Format)
**Reviewer:** Protocol Engineer (SA23)

`bodySize.toUShort()` silently masks to 16 bits. Bodies >65535 bytes produce malformed frames.
**Fix:** Add `require(bodySize <= UShort.MAX_VALUE.toInt())`.

---

### H10: MeshHealthSnapshot connectedPeers and reachablePeers are SWAPPED
**File:** `MeshStateManager.kt` L81-82
**Focus Area:** Cross-cutting (Diagnostics)
**Reviewer:** QA/Domain Expert (SA25)

`connectedPeers` populated with all-ever-seen peers; `reachablePeers` with BLE-connected only. Names and data are inverted.

---

### H11: diagnosticBufferCapacity=0 crashes with NoSuchElementException
**File:** `MeshLinkConfig.kt` L90 / `DiagnosticSink.kt` L87-89
**Focus Area:** 8 (Configuration)
**Reviewer:** QA/Domain Expert (SA25)

`validate()` allows capacity=0. `emitEvent` calls `removeFirst()` on empty deque. Crash on first diagnostic.
**Fix:** Validate `diagnosticBufferCapacity >= 1`.

---

### H12: RateLimiter map grows without bound — memory leak
**File:** `RateLimiter.kt` L10-19
**Focus Area:** Cross-cutting (Utilities)
**Reviewer:** QA/Domain Expert (SA25)

Entries never evicted even when timestamp deque empties. Unbounded memory leak under peer churn.

---

### H13: `shouldInitiate` tiebreaker is dead production code
**File:** `PeerLifecycleManager.kt` L227-248
**Focus Area:** Cross-cutting (Engine Wiring)
**Reviewer:** QA/Domain Expert (SA25)

Handshake tiebreaker function exists and is tested, but never called in production. Both peers may initiate simultaneously.

---

## Pending Reviews (still running)

| Agent | Role | Focus Areas | Status |
|-------|------|-------------|--------|
| SA22 | Security Engineer | 1 (Crypto), 2 (Inbound), 9 (Pre-Auth), 10 (Broadcast) | ✅ Complete |
| SA23 | Protocol Engineer | 3 (Wire Format), 4 (Routing), 12 (Pending) | ✅ Complete |
| SA24 | Systems Engineer | 5 (Lifecycle), 6 (Transfer), 7 (Power), 11 (Concurrency) | ✅ Complete |
| SA25 | QA/Domain Expert | 8 (Config), Wiring, Models, Utilities | ✅ Complete |

---

## Security Engineer Findings (SA22)

### SecurityEngine.kt

- **Line 82:** [BUG] The first `try/catch` in `unseal()` catches `Exception` on the session-secret attempt and falls through. If `NoiseKSealer.unseal()` throws for a reason other than authentication failure (e.g. `IllegalArgumentException`, OOM), the fall-through to the no-session attempt silently proceeds rather than propagating. The catch is too broad for a two-attempt pattern — should catch only `IllegalArgumentException` or a specific AEAD failure type.

- **Line 83:** [QUESTION] `unseal()` falls back from session-secret-authenticated decryption to sender-key-only decryption. A rogue message that intentionally lacks session binding will still decrypt via `DH(s,rs)`. The `UnsealResult` type does not expose which path succeeded, so callers cannot enforce a policy requiring session-secret authentication.

- **Line 265:** [QUESTION] `IdentityRotation` data class exposes `oldEd25519PrivateKey` with no `AutoCloseable`/`destroy()` contract. A caller that forgets to zeroize it after signing the rotation announcement leaks the old signing key. (Previously flagged as H-2 in audit.)

### NoiseXXHandshake.kt

- **Line 116:** [QUESTION] `sessionSecret` is derived via a second HKDF call on the same `chainingKey` used for transport keys `k1/k2`. This is a non-standard extension of the Noise `Split()` construction. Structurally sound (distinct info labels prevent key relationship), but not formally analyzed.

- **Line 60:** [QUESTION] `destroy()` nulls `remoteStaticPub`/`remoteEphemeralPub` references but does not zero the array contents first. Low risk since these are public values, but inconsistent with the zeroize-everything-first pattern used elsewhere.

### TransportCipher.kt

- **Line 39:** [QUESTION] Nonce exhaustion guard throws `IllegalStateException` rather than returning a sealed type. An unhandled exception in the coroutine-serialized BLE send path may leave transport in an inconsistent state.

### Files with no findings (Security review)
- ChaCha20Poly1305.kt ✅
- Ed25519.kt ✅ (constant-time scalar mult confirmed)
- X25519.kt ✅ (all-zero rejection confirmed)
- Field25519.kt ✅
- HkdfSha256.kt ✅
- HmacSha256.kt ✅
- Sha256.kt ✅
- ReplayGuard.kt ✅
- PersistedReplayGuard.kt ✅
- TrustStore.kt ✅
- PersistedTrustStore.kt ✅
- ConstantTimeEquals.kt ✅
- Zeroize.kt ✅
- ByteArrayKey.kt ✅
- InboundValidator.kt ✅
- NoiseKSealer.kt ✅ (double-zeroize is redundant but harmless)

---

## My Direct Review (cross-verification)

### Pre-Auth Gate (Focus Area 9) — ✅ CORRECT
Types allowed pre-handshake: HANDSHAKE (0x00), KEEPALIVE (0x01), ROUTED_MESSAGE (0x0A), BROADCAST (0x09), ROTATION (0x02). Hello (0x03) and Update (0x04) are correctly **excluded**.

### Dispatch Table Completeness — ✅ COMPLETE
All 12 TYPE_ constants (0x00-0x0B) have handlers in the `when` block at L233-246. Unknown types emit `UNKNOWN_MESSAGE_TYPE` diagnostic via `else` branch.

### Broadcast Rate Limiting (Focus Area 10) — ✅ CORRECT
`checkRelayRate()` is called at L635 **before** `sendFrame()` at L636 in the broadcast reflooding path.

### `unseal()` Safety — ✅ CORRECT
Returns `UnsealResult.Failed(ciphertext)` on AEAD failure — never returns decrypted plaintext on error. `unsealOrDrop` returns null on all failure paths.

### `contentEquals` in Crypto — ✅ CLEAN
Zero instances of `contentEquals` on security-sensitive data in the crypto package. All comparisons use `constantTimeEquals`. `ByteArrayKey.equals` uses `contentEquals` on peer IDs (public values) — acceptable.

---

## Files With No Findings (confirmed clean in reviewed areas)
- All crypto primitives (ChaCha20Poly1305, Ed25519, X25519, Field25519, Sha256, HmacSha256, HkdfSha256)
- ConstantTimeEquals.kt, Zeroize.kt
- NoiseKSealer.kt, NoiseXXHandshake.kt, TransportCipher.kt
- ReplayGuard.kt, PersistedReplayGuard.kt
- InboundValidator.kt
- WireConstants.kt, WireHelpers.kt, AdvertisementCodec.kt ✅ (SA23 confirmed)
- RouteCostCalculator.kt, RouteCoordinator.kt ✅ (SA23 confirmed)

---

## Protocol Engineer Findings (SA23)

### RoutingTable.kt

- **Line 82:** [BUG — HIGH] **Route selection sort breaks at sequence number wraparound.** `bestRoute()` sorts by `compareByDescending<Route> { it.sequenceNumber }` using raw `UInt` natural ordering. When sequence numbers wrap from 65535 → 0, two routes can coexist: one with seqNo=65535 (old epoch, stale) and one with seqNo=0 (new epoch, fresh). Raw `UInt` comparison places 65535 before 0, so `bestRoute()` returns the stale next-hop. Fires once per ~18 hours of continuous operation per peer. **Fix:** Sort using `isSeqNoNewer` modular 16-bit comparison.

### TlvCodec.kt

- **Lines 37-38:** [BUG — HIGH] **Silent truncation of large TLV bodies.** `bodySize.toUShort()` and `entry.value.size.toUShort()` mask to low 16 bits without throwing. If `bodySize > 65535`, the wire frame length field is incorrect — producing a malformed frame that causes opaque decode failures at the remote. **Fix:** Add `require(bodySize <= UShort.MAX_VALUE.toInt())` before encoding.

### DedupSet.kt

- **Lines 32-35:** [BUG — MEDIUM] **Duplicate entries refresh their TTL, enabling indefinite slot retention.** Re-seeing a known message ID updates its timestamp to `now`, preventing expiry. Under sustained replay of N ≥ capacity distinct known IDs, the entire set fills with immortal entries, causing legitimate new IDs to evict legitimate entries and re-open replay windows. **Fix:** Do not refresh TTL on duplicate hits.

### RoutingEngine.kt / RoutingTable.kt

- **Line 36 / Line 14:** [BUG — MEDIUM] **Sybil cap is architecturally unenforced.** `RoutingTable` has `maxDestinations` and `neighborCapFraction = 0.3`, but `RoutingEngine` never passes a finite `maxDestinations` — it defaults to `Int.MAX_VALUE`. The computed cap is ~644M destinations, functionally unlimited. A Sybil node can advertise destinations without bound.

### MeshHealthSnapshot.kt / DeliveryPipeline.kt

- **Line 243:** [INCOMPLETE — MEDIUM] `pendingCount` is defined in `DeliveryPipeline` but not exposed in `MeshHealthSnapshot`. No operator visibility into pending-route messages. Combined with no automatic `sweepExpiredPendingMessages` in any background loop, pending messages can accumulate silently.

### MeshEngine.kt

- **Line 341:** [BUG — LOW] `flushPendingFor` drops original message priority. `PendingMessage` doesn't store `priority`, so flushed messages default to priority=0.

### ControlCodec.kt / ChunkCodec.kt / MessagingCodec.kt

- **Lines 55, 84, 97; L76; L197:** [QUESTION — LOW] Decoder minimum-size checks are 2 bytes less than encoder output (missing TLV area). Deliberately backward-compatible, but spec min-size table doesn't reflect decoder tolerance — documentation alignment issue.

---

## QA/Domain Expert Findings (SA25)

### MeshEngine.kt
- **Line 589:** [BUG — MEDIUM] `TransferUpdate.Unknown` emits spurious `deliveryConfirmation`. An ACK for an unknown message key unconditionally emits delivery confirmation. Authenticated peers can forge confirmations.
- **Line 617:** [BUG — MEDIUM] `handleBroadcast` delivers to `_messages` with no per-origin inbound rate limit. Unicast messages check `checkInboundRate`, broadcasts don't.

### MeshLinkConfig.kt
- **Lines 83-85:** [INCOMPLETE] `powerModeThresholds` values not bounded to 0..100.
- **validate():** [INCOMPLETE] 14 rate-limit/capacity parameters have no validation. Negative/zero values silently disable behavior or crash.

### Files with no findings (QA review)
All model types ✅, CircuitBreaker ✅, BufferEvictionPolicy ✅, AppIdFilter ✅, DrainController ✅, PauseManager ✅, HexUtil ✅, BleAutoRecovery ✅, L2capFrameCodec ✅, GattPeerIdFraming ✅, ScanDutyCycleController ✅, GattConstants ✅, PermissionChecker ✅, SendPolicyChain ✅, BroadcastPolicyChain ✅, OutboundTracker ✅, TransportSender ✅, TransportActions ✅, PeerEventSink ✅, TestModeController ✅

---

*Report complete. All 4 reviewers delivered results. All 12 focus areas covered.*
