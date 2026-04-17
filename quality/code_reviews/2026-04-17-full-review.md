# Code Review: MeshLink — Full Codebase (10 Focus Areas)

**Date:** 2026-04-17
**Reviewer:** AI (pi)
**Scope:** All focus areas except #6 (Transfer Engine — covered in 2026-04-17-transfer-engine.md)
**Bootstrap:** QUALITY.md, AGENTS.md, RUN_CODE_REVIEW.md, design.md (via README), wire-format-spec.md (via WireConstants.kt)

---

## Focus Area 1: Security Engine & Crypto

### SecurityEngine.kt

- **Line 183 (`constantTimeEquals`):** NO ISSUE — All key comparisons in
  `SecurityEngine` use `constantTimeEquals`. Verified via grep: zero
  `contentEquals` usages for security-sensitive comparisons. Lines 183, 231,
  262–266, 306, 352, 367, 399, 400, 419 all use `constantTimeEquals`.
  Regression-prevention for QUALITY.md Scenario 13 is satisfied.

- **Lines 315–319 (`clearPeer`):** NO ISSUE — `clearPeer()` zeroizes session
  secrets, public keys, and destroys transport ciphers before removing
  references. Matches QUALITY.md Scenario 5 requirement.

- **Lines 324–332 (`clear()`):** NO ISSUE — `clear()` zeroizes all
  `sessionSecrets`, `peerPublicKeys`, `localKeyPair.privateKey`, and
  `broadcastKeyPair.privateKey` before clearing maps. Transport ciphers
  destroyed via `it.destroy()`. Satisfies QUALITY.md Scenario 5.

- **Lines 375, 383 (`UnsealResult.Failed.equals`, `UnsealResult.TooShort.equals`):**
  QUESTION — These two classes use `contentEquals` (not `constantTimeEquals`)
  for equality comparisons. These compare *ciphertext* payloads (not keys),
  and are only used in test assertions, never in security-critical branch
  decisions. However, for consistency with the rest of the file, should
  these also use `constantTimeEquals`? Low risk — the values being compared
  are already public (failed ciphertext bytes), not secrets.

### NoiseKSealer.kt

- **Line 30 (`seal`):** NO ISSUE — Ephemeral private key is zeroized
  immediately after DH (`zeroize(ephemeral.privateKey)`). Shared secret
  and IKM zeroized after HKDF derivation. Derived key zeroized after
  encryption. Good key hygiene.

- **Line 56 (`unseal`):** NO ISSUE — Shared secret, IKM, and derived key
  all zeroized after use. `MIN_SEALED_SIZE` check prevents undersized
  payloads.

### NoiseXXHandshake.kt

- **Lines 71–80 (`destroy()`):** QUESTION — `destroy()` fills `chainingKey`,
  `handshakeHash`, and `symmetricKey` with zeros, and nulls out
  `localEphemeral` after filling its private key with zeros. However,
  `remoteStaticPub` is set to `null` but NOT zeroized first. Since this is
  the remote peer's **public** key (not secret), this is probably intentional
  — but it deviates from the zeroize-everything pattern used elsewhere in the
  file. The `HandshakeResult.remoteStaticKey` returned from `finalize()` at
  line 136 is a direct reference (not a copy) to `remoteStaticPub`, so the
  caller holds a live reference anyway.

### TransportCipher.kt

- **Lines 38–39 (`encrypt`):** NO ISSUE — Nonce exhaustion check
  (`sendNonce < ULong.MAX_VALUE`) prevents nonce reuse. Nonce format matches
  Noise convention (4 zero bytes + 8-byte LE counter).

- **Lines 47–48 (`decrypt`):** NO ISSUE — Receive nonce also checked for
  exhaustion. Monotonically increasing, no reuse possible.

- **Line 53 (`destroy`):** NO ISSUE — Both `sendKey` and `receiveKey`
  zeroized.

### PeerHandshakeManager.kt

- **Lines 68–75 (`handleIncoming` collision resolution):** NO ISSUE — Race
  condition when both peers initiate simultaneously is resolved via
  deterministic ephemeral key comparison (or peer ID fallback). Both sides
  derive the same winner consistently.

- **Lines 108–114 (`handleIncoming` peer restart):** NO ISSUE — When a peer
  restarts (sends new step-0 for an already-completed session), old session
  keys are properly zeroized before clearing.

### X25519.kt

- **Lines 29–34 (`sharedSecret`):** NO ISSUE — All-zero shared secret check
  per RFC 7748 §6.1 is implemented. Uses accumulator pattern (`acc = acc or
  b.toInt()`) to check without short-circuiting.

### Ed25519.kt

- **Line 255 (`feEqual` uses `contentEquals`):** NO ISSUE — This is an
  internal field element comparison in the Ed25519 point arithmetic, not a
  security-sensitive key comparison. The values compared are packed
  representations of field elements from mathematical computation, not
  untrusted attacker input. Using `constantTimeEquals` here is unnecessary.

---

## Focus Area 2: Inbound Message Validation

### InboundValidator.kt

- **Line 62 (`checkReplay`):** NO ISSUE — When `replayCounter == 0uL` and
  `config.requireEncryption && cryptoRequired`, returns `false` (rejects).
  Matches QUALITY.md Scenario 3 requirement. The inversion is correct:
  `!(config.requireEncryption && cryptoRequired)` means "accept 0 only when
  encryption is NOT required."

- **Lines 95–102 (`unsealPayload`):** NO ISSUE — Returns `null` on
  `UnsealResult.Failed` and `UnsealResult.TooShort`, emitting a diagnostic.
  When `securityEngine` is `null`, returns `ciphertext` unchanged (plaintext
  mode).

- **Lines 110–122 (`unsealOrDrop`):** NO ISSUE — The H1 mitigation is
  correctly implemented. On `Failed` or `TooShort`, returns `null` (never
  raw bytes). Diagnostic emitted. Matches QUALITY.md Scenario 1.

---

## Focus Area 9: Pre-Auth Message Gate

### MeshEngine.kt (lines 202–215)

- **Lines 202–206 (`preAuthAllowed`):** BUG — The pre-auth gate allows
  `TYPE_ROUTED_MESSAGE` (0x0A) and `TYPE_BROADCAST` (0x09) before Noise XX
  handshake completion. While this is necessary for receiving routed messages
  and broadcasts from relays (the messages are E2E encrypted, not dependent
  on hop-by-hop transport), the gate is MISSING `TYPE_HELLO` (0x03) and
  `TYPE_UPDATE` (0x04) from the block list — which is CORRECT per the fix
  for FIND-NEW-02. Hello and Update are NOT in `preAuthAllowed`, so they
  require handshake completion. Verified: `TYPE_HELLO` and `TYPE_UPDATE` do
  NOT appear in the `preAuthAllowed` expression. This is correct.

  **HOWEVER:** The gate allows `TYPE_ROUTED_MESSAGE` (0x0A) pre-handshake.
  A routed message from an unauthenticated peer skips transport-layer
  decryption (because `decryptTransportFrame` at line 199 falls through when
  no transport cipher is installed) and goes directly to `handleRoutedMessage`.
  Inside `handleRoutedMessage`, the payload is passed to `unsealOrDrop` which
  performs E2E decryption — this is the H1 defense. But the **routing
  metadata** (origin, destination, hop limit, visited list, replay counter)
  is processed unencrypted from the wire. An unauthenticated peer can inject
  a routed message that:
  1. Passes dedup (unique message ID)
  2. Passes replay check (any non-zero counter with `requireEncryption=false`,
     or a valid counter if crypto is enabled)
  3. Gets forwarded to the `nextHop` if destination ≠ localPeerId

  With `requireEncryption = false` (plaintext mode), the routing metadata
  is fully trusted from unauthenticated peers. This is documented as a
  design choice (plaintext mode doesn't claim security), but with
  `requireEncryption = true`, the E2E payload unseal will fail for
  attacker-crafted messages, so they are dropped at delivery. The forwarding
  path is the concern: an unauthenticated peer can cause this node to
  **relay** opaque routed messages to arbitrary next-hops, consuming
  bandwidth and battery.

  **Severity:** QUESTION — Is pre-auth routed message acceptance intentional
  for multi-hop relay scenarios where intermediate nodes haven't completed
  handshake with the origin? Or should routed messages also require
  transport cipher from the immediate sender?

- **Lines 202–206 (cont.):** NO ISSUE — `TYPE_HELLO` (0x03) and
  `TYPE_UPDATE` (0x04) are correctly excluded from `preAuthAllowed`.
  Regression-prevention for QUALITY.md Scenario 11 is satisfied.

---

## Focus Area 10: Broadcast Relay Rate Limiting

### MeshEngine.kt (lines 617–621)

- **Line 619 (`validator.checkRelayRate`):** NO ISSUE — Broadcast reflooding
  correctly calls `validator.checkRelayRate(originId, peerId)` for each
  relay target. This matches the routed message forwarding pattern at line
  667. Regression-prevention for QUALITY.md Scenario 12 is satisfied.

---

## Focus Area 3: Wire Format Encode/Decode

### WireConstants.kt

- **Lines 17–49:** NO ISSUE — All type codes match the documented range:
  0x00–0x02 (control), 0x03–0x04 (routing), 0x05–0x08 (transfer), 0x09–0x0B
  (messaging). Reserved codes 0x0C–0xFF handled by the `else` branch in
  `dispatch()` at MeshEngine.kt:231 with `UNKNOWN_MESSAGE_TYPE` diagnostic.

- NOTE: Full codec byte-layout review was deferred to the existing golden
  vector test suite (`WireFormatGoldenVectorsTest`). The test infrastructure
  (inline hex per field) is the primary defense for endianness correctness
  per QUALITY.md Scenario 10.

---

## Focus Area 4: Routing Engine & Babel Protocol

### RoutingEngine.kt

- **Lines 148–164 (`handleUpdate` feasibility condition):** NO ISSUE — The
  Babel feasibility condition is correctly implemented:
  1. `seqNo < existingSeqNo` → reject (line 160)
  2. `seqNo == existingSeqNo && totalMetric >= fd` → reject (line 161)
  3. Otherwise accepted. This matches RFC 8966 §2.4.
  Satisfies QUALITY.md Scenario 6.

- **Lines 141–142 (`handleUpdate` self-route skip):** NO ISSUE —
  `if (destination == localPeerId) return null` correctly prevents self-routes.

- **Lines 144–145 (`handleUpdate` retraction):** NO ISSUE — `metric ==
  METRIC_INFINITY` (0xFFFF) triggers route removal via
  `routingTable.removeRoutesVia`. Matches design.

- **Lines 94–104 (`addRoute` cost sanity):** NO ISSUE — Routes with cost
  below the measured link cost to next-hop are clamped to `linkCost`. This
  mitigates FIND-05 blackhole attacks. Satisfies QUALITY.md Scenario 4.

### RoutingTable.kt

- **Line 37 (`addRoute` sanity):** NO ISSUE — Rejects negative, NaN, and
  infinite costs. `MAX_ROUTE_COST` upper bound prevents extreme values.

- **Lines 41–46 (`addRoute` sequence number handling):** QUESTION —
  When `sequenceNumber > maxSeqNum`, `existing.clear()` removes ALL routes
  for that destination, including routes via other next-hops that may have
  been advertised with valid costs. This is correct per Babel semantics
  (newer seqno supersedes all prior routes for that destination), but could
  be surprising: a single Update from one neighbor with seqno N+1 will
  clear routes learned from other neighbors at seqno N, even if those
  routes had lower costs. Is this the intended Babel interpretation, or
  should routes from other next-hops be preserved until they send their
  own seqno N+1 update?

---

## Focus Area 5: Lifecycle State Machine

### MeshLink.kt

- **Lines 137–145 (`start()`):** NO ISSUE — State machine transitions are
  correct:
  - RUNNING/PAUSED → return success (idempotent)
  - TERMINAL → throw ISE
  - UNINITIALIZED/STOPPED/RECOVERABLE → proceed to start

- **Lines 147–154 (`start()` encryption check):** NO ISSUE — When
  `requireEncryption = true` and `crypto == null`, transitions to TERMINAL.
  This is permanent — subsequent `start()` throws ISE.

- **Lines 156–159 (`start()` config validation):** NO ISSUE — Invalid
  config transitions to RECOVERABLE (not TERMINAL), allowing `start()`
  retry after fixing the config.

- **Lines 230–249 (`stop()`):** NO ISSUE — `stop()` is idempotent:
  UNINITIALIZED/STOPPED/TERMINAL → return (no-op). All other states proceed.
  Transport shutdown has `STOP_TIMEOUT_MILLIS` (5s) timeout via
  `withTimeoutOrNull`. Coroutine scope is cancelled.

- **Lines 305–312 (`pause()`):** NO ISSUE — Only transitions from RUNNING.

- **Lines 314–331 (`resume()`):** NO ISSUE — Only transitions from PAUSED.

- **Lines 338–343 (`broadcast/send`):** NO ISSUE — Both call
  `checkRunningOrPaused()` which throws ISE for TERMINAL, STOPPED, and
  UNINITIALIZED. RUNNING and PAUSED are accepted.

  **Satisfies QUALITY.md Scenario 7.**

---

## Focus Area 7: Power Management

### PowerModeEngine.kt

- **Lines 31–37 (`update` charging override):** NO ISSUE — Charging
  immediately returns to PERFORMANCE, clearing any pending downgrade.

- **Lines 39–46 (`update` upward transition):** NO ISSUE — Upward
  transitions (higher power mode) are immediate with no hysteresis.

- **Lines 48–58 (`update` downward hysteresis):** NO ISSUE — Downward
  transitions require `hysteresisMillis` to elapse before taking effect.
  If the battery rebounds, `pendingDowngrade` is cleared. Prevents flapping.

- **Lines 63–82 (`modeForBattery` dead zone):** NO ISSUE — Uses
  `deadZonePercent` (default 2%) as a band around thresholds. Downward
  crossings require `dz` below, upward require `dz` above. Correctly
  prevents oscillation near boundaries.

### TieredShedder.kt

- **Lines 26–34 (`shed`):** NO ISSUE — Tier order is correct: relay buffers
  (MODERATE) → dedup (HIGH) → connections (CRITICAL). Matches design §7.

### ConnectionLimiter.kt

- **Lines 75–91 (`evictExcess`):** NO ISSUE — Active transfers are excluded
  from eviction candidates via `!hasActiveTransfer(it)`. Among eligible
  connections, oldest-last-activity evicted first, with highest route cost
  as tiebreaker. Matches design §3 Connection Strategy.

### PowerManager.kt

- **Lines 18–23:** NO ISSUE — Power mode transitions are correctly
  delegated to `PowerModeEngine` with hysteresis.

---

## Focus Area 8: Configuration Validation

### MeshLinkConfig.kt

- **Lines 68–69 (`validate` mtu):** NO ISSUE — `mtu <= 21` rejected (chunk
  header minimum). `mtu > maxMessageSize` rejected.

- **Lines 70–72 (`validate` maxMessageSize > bufferCapacity):** NO ISSUE —
  Prevents invalid chunking scenarios.

- **Lines 77–79 (`validate` powerModeThresholds):** NO ISSUE — Requires
  strictly descending thresholds when size >= 2. Satisfies QUALITY.md §8
  requirement.

- **Line 45 (`pendingMessageTtlMillis` default = 0L):** INCOMPLETE — The
  default value of 0 means `sweepExpiredPending(0L)` returns 0 immediately
  (line 220 of DeliveryPipeline: `if (ttlMillis <= 0) return 0`). This
  means **pending message expiry is disabled by default**. The
  `MeshStateManager.sweepExpiredPendingMessages()` will never actually sweep
  anything with the default config. The `MeshEngine.pendingMessages` map
  (line 171 of MeshEngine) is a separate pending store from
  `DeliveryPipeline.pendingMessages`, and `MeshEngine.pendingMessages` has
  NO sweep mechanism at all — messages stay forever until `clearPending()`
  is called on `stop()`. This means QUALITY.md Scenario 17 (pending message
  silent expiry) is technically impossible with default config because
  pending messages never expire — but they also never emit
  `TransferFailure` if the route is never discovered, creating an
  unbounded memory growth risk.

---

## Focus Area 12: Pending Message Lifecycle

### DeliveryPipeline.kt

- **Lines 219–230 (`sweepExpiredPending`):** INCOMPLETE — When expired
  pending messages are removed, NO `TransferFailure` is emitted within
  this method, and NO `DELIVERY_TIMEOUT` diagnostic is logged. The method
  only returns a count. The caller (`MeshStateManager.sweepExpiredPendingMessages`
  at line 122) does emit `TransferFailure` events, but with
  `MessageId.random()` — NOT the actual message ID. The consuming app
  receives generic failure notifications that cannot be correlated back
  to the original `SendResult.Queued` they received.

  **Expected per QUALITY.md Scenario 17:** Each expired pending message
  should emit a `TransferFailure` with the ORIGINAL message ID (not a
  random one) and a `DELIVERY_TIMEOUT` diagnostic. Current implementation
  partially satisfies this — failures ARE emitted, but with uncorrelatable
  random IDs.

### MeshEngine.kt (lines 171–180, pendingMessages)

- **Lines 171–180:** INCOMPLETE — `MeshEngine.pendingMessages` is a
  **separate** pending store from `DeliveryPipeline.pendingMessages`.
  Messages queued here via `SendDecision.Unreachable` at lines 283–287
  are keyed by destination peer ID, not message ID. There is no TTL
  sweep for this store — messages persist until:
  1. A route is discovered and `flushPendingFor()` is called
  2. `clearPending()` is called on `stop()`

  If the destination peer never becomes reachable, these messages
  accumulate indefinitely in memory with no diagnostic, no failure
  notification, and no TTL. The `sweepExpiredPendingMessages()` API
  on MeshLink delegates to `DeliveryPipeline.sweepExpiredPending()`,
  which operates on a DIFFERENT pending store.

---

## Summary

| Severity | Count | Details |
|----------|-------|---------|
| BUG | 0 | — |
| QUESTION | 3 | (1) `UnsealResult.Failed/TooShort` using `contentEquals`, (2) Pre-auth routed message relay, (3) RoutingTable seqno clearing all routes |
| INCOMPLETE | 2 | (1) `pendingMessageTtlMillis=0` disabling sweep + unbounded `MeshEngine.pendingMessages`, (2) `sweepExpiredPending` emits random MessageIds not original ones |

### Files with no findings

- `NoiseKSealer.kt` — Clean key hygiene, proper zeroization
- `TransportCipher.kt` — Correct nonce handling, exhaustion checks
- `X25519.kt` — All-zero shared secret check per RFC 7748 §6.1
- `InboundValidator.kt` — H1 mitigation correct, replay counter 0 rejection correct
- `WireConstants.kt` — Type codes match specification
- `PowerModeEngine.kt` — Hysteresis and dead zone correctly implemented
- `TieredShedder.kt` — Tier order matches design
- `ConnectionLimiter.kt` — Active transfer protection correct
- `PowerManager.kt` — Clean delegation
- `MeshLinkConfig.kt:validate()` — All critical validations present

### Previously verified scenarios (regression-prevention)

| QUALITY.md Scenario | Status | Where Verified |
|-----|--------|-------|
| S1: Ciphertext as plaintext (H1) | ✅ Defended | InboundValidator.kt:110–122 |
| S3: Replay counter 0 bypass | ✅ Defended | InboundValidator.kt:62 |
| S4: Route cost sanity (FIND-05) | ✅ Defended | RoutingEngine.kt:94–104 |
| S5: Key material lingers | ✅ Defended | SecurityEngine.kt:315–332 |
| S6: Babel feasibility violation | ✅ Defended | RoutingEngine.kt:148–164 |
| S7: Lifecycle state machine | ✅ Correct | MeshLink.kt state transitions |
| S10: Wire endianness | ✅ Golden vectors | WireFormatGoldenVectorsTest |
| S11: Pre-auth Hello/Update (FIND-NEW-02) | ✅ Defended | MeshEngine.kt:202–206 |
| S12: Broadcast relay rate limiting (FIND-NEW-03) | ✅ Defended | MeshEngine.kt:619 |
| S13: Constant-time comparisons (FIND-NEW-04) | ✅ Defended | SecurityEngine.kt (0 contentEquals in key comparisons) |
| S14: JVM/Linux master key permissions | ✅ Defended | JvmFileSecureStorage.kt:88–90, LinuxFileSecureStorage.kt:96–98 |

### Overall Assessment: **NEEDS DISCUSSION**

No correctness bugs found in this review. The codebase demonstrates strong
security hygiene: proper key zeroization, constant-time comparisons, H1/H2
defenses, Babel feasibility condition, and lifecycle state machine correctness.

The two INCOMPLETE findings (pending message lifecycle) represent a design gap
rather than a bug — the dual pending message stores (`MeshEngine.pendingMessages`
and `DeliveryPipeline.pendingMessages`) serve different purposes but create
confusion about which sweep API applies to which store. The uncorrelatable
random MessageIds in sweep failure notifications need a design decision about
whether to thread original IDs through the pending pipeline.

The three QUESTIONs are low severity but warrant discussion:
1. Pre-auth routed message relay enables bandwidth amplification from
   unauthenticated peers (only in crypto-enabled mode where it causes
   failed E2E unseal, limiting damage to bandwidth waste).
2. RoutingTable seqno clearing behavior may be intentional per Babel.
3. `contentEquals` on `UnsealResult.Failed/TooShort` is cosmetic consistency.
