# MeshLink Comprehensive Code Audit — 2026-04-17

**Scope:** Full codebase audit covering all 12 focus areas from RUN_CODE_REVIEW.md
**Baseline:** Detekt clean (zero issues), all JVM tests passing
**Codebase:** ~50K LOC across 120+ Kotlin source files (KMP: common/jvm/android/apple/linux)

---

## Critical / Blocking Issues

### FIND-01: `rotateIdentity()` zeroizes newly generated private keys [CRITICAL]

**File:** `SecurityEngine.kt` lines 290–310
**Scenario:** 5, 7 (Key Material Lifecycle / Lifecycle State Machine)

`rotateIdentity()` calls `clear()` after assigning new key pairs to `localKeyPair` and `broadcastKeyPair`. The `clear()` method (line 337) calls `zeroize(localKeyPair.privateKey)` and `zeroize(broadcastKeyPair.privateKey)` — but by this point these references point to the **newly generated** keys, not the old ones.

**Sequence:**
1. Line 296: `zeroize(localKeyPair.privateKey)` — zeroizes old X25519 private ✓
2. Line 297: `zeroize(broadcastKeyPair.privateKey)` — zeroizes old Ed25519 private ✓
3. Line 298: `localKeyPair = crypto.generateX25519KeyPair()` — **new** key pair assigned
4. Line 300: `broadcastKeyPair = crypto.generateEd25519KeyPair()` — **new** key pair assigned
5. Line 302: `clear()` → `zeroize(localKeyPair.privateKey)` — **ZEROIZES NEW KEY!**

**Impact:** After identity rotation, all future `seal()` operations use a zeroed X25519 private key for DH computation, producing a predictable shared secret. All future `sign()` operations use a zeroed Ed25519 private key. E2E encryption and broadcast authentication are silently broken. The rotation announcement itself is built correctly (uses `copyOf()` before zeroize), but all subsequent communication is compromised.

**Note:** QUALITY.md Scenario 7 explicitly states: "Key rotation has NEVER been tested in a real multi-peer mesh." This bug confirms why that gap is dangerous.

**Fix:** `clear()` should only clear session/peer state, not zeroize `localKeyPair`/`broadcastKeyPair`. Either:
- Remove `zeroize(localKeyPair.privateKey)` and `zeroize(broadcastKeyPair.privateKey)` from `clear()`, OR
- Add a `clearSessionState()` method that clears peer maps/ciphers without touching identity keys, and call that from `rotateIdentity()` instead of `clear()`.

### FIND-15: `resume()` does not re-launch the keepalive loop [CRITICAL]

**File:** `MeshLink.kt` lines 302-323
**Scenario:** 7 (Lifecycle State Machine)

When `pause()` sets `lifecycleState = PAUSED`, the keepalive loop's `isActive()` lambda (`{ lifecycleState == LifecycleState.RUNNING }`) returns false and the coroutine exits. When `resume()` is called, it re-starts scanning and drains pending messages but does NOT re-launch the keepalive loop.

**Impact:** After `pause()` then `resume()`, no Babel Hello, Update, or Keepalive messages are sent. Routing state gradually decays as existing routes expire (default 300s TTL). Peer presence is not refreshed. The mesh silently degrades — peers become "unreachable" even though BLE connections are active. Only `stop()` + `start()` recovers.

**Fix:** Add keepalive loop re-launch in `resume()`:
```kotlin
if (config.keepaliveIntervalMillis > 0) {
    s.launch {
        c.routeCoordinator.runKeepaliveLoop { lifecycleState == LifecycleState.RUNNING }
    }
}
```

---

## High Priority Issues

### FIND-02: JVM/Android JCA X25519 missing all-zero shared secret check [HIGH]

**Files:**
- `jvmMain/kotlin/.../crypto/CryptoProvider.kt` line 77–84
- `androidMain/kotlin/.../crypto/CryptoProvider.kt` line 114–121

**Scenario:** RFC 7748 §6.1 / Design §5 R1

The pure Kotlin `X25519.sharedSecret()` (commonMain) explicitly rejects all-zero shared secrets per RFC 7748 §6.1. The Apple CryptoKit provider also checks (result code -2). However, `JvmCryptoProvider.x25519SharedSecret()` and `AndroidJcaCryptoProvider.x25519SharedSecret()` call `KeyAgreement.generateSecret()` with **no all-zero validation**.

While OpenJDK's implementation typically rejects low-order points via `InvalidKeyException`, this behavior is:
1. Not guaranteed by the JCA API contract
2. JCE-provider-dependent (Conscrypt, BouncyCastle, etc. may differ)
3. Inconsistent with the explicit checks on other platforms

**Impact:** A malicious peer sending a low-order public key could produce a predictable all-zero shared secret on JVM/Android, making derived encryption keys predictable.

**Fix:** Add post-computation all-zero check in both JVM and Android JCA providers:
```kotlin
val secret = ka.generateSecret()
var acc = 0
for (b in secret) acc = acc or b.toInt()
require(acc != 0) { "X25519 shared secret is the all-zero value" }
return secret
```

### FIND-03: JVM master key file TOCTOU race condition [HIGH]

**File:** `jvmMain/kotlin/.../storage/JvmFileSecureStorage.kt` lines 83–93

**Scenario:** 14 (JVM/Linux Master Key File Permissions)

The master key is written with `keyFile.writeBytes(keyBytes)` (inheriting default umask, potentially `0644`), and then `Files.setPosixFilePermissions` is called separately. There is a brief window where the key file is world-readable.

**Fix:** Use `Files.createFile` with POSIX file attributes to create the file with correct permissions atomically:
```kotlin
Files.write(
    keyFile.toPath(),
    keyBytes,
    java.nio.file.StandardOpenOption.CREATE_NEW,
)
Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------"))
```
Or better: use `Files.createFile(path, PosixFilePermissions.asFileAttribute("rw-------"))` before writing.

### FIND-04: `start()` with missing CryptoProvider transitions to TERMINAL instead of RECOVERABLE [HIGH]

**File:** `MeshLink.kt` lines 168–176

**Scenario:** 7 (Lifecycle State Machine)

When `config.requireEncryption && crypto == null`, `start()` sets `lifecycleState = TERMINAL`. This is inconsistent with config validation failures which correctly transition to `RECOVERABLE` (line 179). The `TERMINAL` state is permanent — the instance cannot be recovered, and `start()` will throw on retry.

While `crypto` is a constructor parameter (so "fixing" requires a new instance anyway), the inconsistency violates the Design §10 principle that only unrecoverable errors (hardware failures) should trigger TERMINAL. A missing CryptoProvider is a configuration error — RECOVERABLE would be correct.

### FIND-16: Babel sequence number comparison lacks modular arithmetic [HIGH]

**File:** `RoutingEngine.kt` line 219
**Scenario:** 6 (Babel Feasibility Condition)

The seqno comparison `seqNo < existingSeqNo` uses straight unsigned comparison without modular arithmetic. Per RFC 8966, sequence numbers are 16-bit and wrap around (65535 -> 0). When seqNo wraps from 65535 to 0, `0 < 65534` is true, so the update is incorrectly rejected as "older." This causes the routing table to become stale for that destination until the sequence number catches up (potentially 65534 increments, or ~273 hours at the default 15s interval).

**Impact:** After ~18 hours of continuous operation (65536 x keepalive intervals), routes break for affected destinations.

**Fix:** Use modular distance: `((existingSeqNo - seqNo) and 0x8000u) != 0u` to determine "newer."

---

## Medium Priority Issues

### FIND-05: No per-peer fairness in inbound transfer session table [MEDIUM]

**File:** `TransferEngine.kt` line 93

**Scenario:** 16 (Inbound Reassembly Exhaustion Attack)

When `inbound.size >= maxConcurrentInboundSessions` (default 100), ALL new inbound transfers are rejected regardless of sender. A single attacker sending chunk 0 of 100 different fake message IDs (~1.2KB total BLE traffic) can exhaust the inbound session table, blocking all legitimate chunked transfers from every peer.

The `sweepStaleInbound()` mechanism mitigates this on the keepalive interval (default 15s), but during that 15s window, legitimate multi-chunk transfers are blocked.

**Impact:** Denial of service for chunked message delivery.

**Mitigation:** Per-peer session cap (e.g., `maxInboundPerPeer = maxConcurrentInboundSessions / 4`).

### FIND-06: `beginSend()` returns exception instead of `SendResult.Queued` on concurrent limit [MEDIUM]

**File:** `MeshEngine.kt` line 542

**Scenario:** 15 (Concurrent Transfer Limit)

When `TransferEngine.beginSend()` returns null (concurrent limit exceeded), `doDirectSend()` propagates `Result.failure(IllegalStateException("Concurrent transfer limit exceeded"))`. QUALITY.md Scenario 15 recommends returning `SendResult.Queued` with a reason so the app can distinguish from a real error.

Under `POWER_SAVER` (maxConcurrentOutbound=1), a burst of 5 messages loses 4 with opaque exceptions. The app received no indication to retry.

### FIND-07: `MeshLink.start()` is not thread-safe [MEDIUM]

**File:** `MeshLink.kt` lines 155–190

`lifecycleState` is marked `@Volatile` but the `start()` method performs a check-then-act (read state → validate → write state) without synchronization. Two concurrent `start()` calls could both pass the state check and create duplicate coroutine scopes.

### FIND-08: `RoutingEngine.handleUpdate()` doesn't update FD when seqNo is newer [MEDIUM]

**File:** `RoutingEngine.kt` lines 192–211

When a new sequence number arrives (seqNo > existingSeqNo), the feasibility distance should be reset for the new sequence number epoch per RFC 8966. Currently, the FD is only updated when `totalMetric < currentFd` (line 209), meaning a stale FD from an old sequence number could persist and incorrectly reject routes in the new epoch.

### FIND-17: Route cost sanity check bypassed with cost=0.0 [MEDIUM]

**File:** `RoutingEngine.kt` line 99

The clamp guard `cost < linkCost && cost > 0.0` means `cost == 0.0` bypasses the sanity check entirely. While the wire path adds `linkCost` (making `totalMetric >= linkCost`), the public `MeshLink.addRoute()` API passes cost directly, so a caller could inject `cost=0.0` and bypass the blackhole mitigation.

**Fix:** Change to `cost < linkCost && cost >= 0.0` or `cost in 0.0..<linkCost`.

### FIND-18: `stop()` emits TransferFailure with random MessageId for paused-queued messages [MEDIUM]

**File:** `MeshLink.kt` lines 262–265

`stop()` drains the pause queue with `for ((_, _) in c.pauseManager.drainSendQueue())` — destructuring discards both recipient and payload. The emitted `TransferFailure` uses `MessageId.random()` instead of the original message ID returned to the caller via `SendResult.Queued`. Callers matching `transferFailures` against their queued IDs will never see the failure.

**Fix:** Store the `MessageId` in the pause queue alongside the recipient/payload.

---

## Low Priority / Questions

### FIND-09: `Ed25519.feEqual()` uses `contentEquals` instead of `constantTimeEquals` [QUESTION]

**File:** `Ed25519.kt` line 255

The `feEqual` function compares packed field elements using `contentEquals` (short-circuit). While this is used in point decompression (comparing public mathematical values, not secret data), constant-time comparison is preferred in all crypto code paths to prevent potential side-channel leaks in edge cases.

### FIND-10: Rotation freshness window default may be too tight [QUESTION]

**File:** `SecurityEngine.kt` constructor parameter `rotationFreshnessWindowMillis = 30_000L`

**Scenario:** 18 (Rotation Announcement Clock Skew)

QUALITY.md Scenario 18 recommends a default of 60+ seconds to tolerate typical mobile clock skew. The current default is 30 seconds, which may cause legitimate rotation announcements to be rejected as `Stale` when peer clocks differ by >30s.

### FIND-11: `InboundValidator.checkLoop()` uses `contentEquals` for peer ID comparison [QUESTION]

**File:** `InboundValidator.kt` line 69

`visitedList.none { it.contentEquals(localPeerId) }` — peer IDs are public routing information so this is not a security-sensitive comparison. Flagged for consistency only.

### FIND-12: No inbound neighbor-aggregate rate limiting [QUESTION]

**File:** `InboundValidator.kt` / `RateLimitPolicy.kt`

`checkNeighborAggregate` is only called from `TransportSender.kt` (outbound). There is no equivalent inbound check. The review protocol says "Rate limits enforced per-sender AND per-neighbor-aggregate" but it's ambiguous whether this applies to inbound. Inbound has per-sender rate limiting via `checkInboundRate()`.

### FIND-13: Pending message sweep is manual-only, not auto-scheduled [QUESTION]

**File:** `RouteCoordinator.kt` / `MeshStateManager.kt`

`sweepExpiredPendingMessages()` is a public API method that the consuming app must call manually. It is NOT invoked automatically from `runKeepaliveLoop()` or any internal timer. With default `pendingMessageTtlMillis = 0L`, this is moot (sweep returns empty), but if a non-zero TTL is configured, pending messages accumulate until the app calls sweep. Consider adding sweep calls to the keepalive loop when `pendingMessageTtlMillis > 0`.

### FIND-14: `DeliveryPipeline.checkReplay()` unconditionally allows counter=0 [QUESTION]

**File:** `DeliveryPipeline.kt` line 166

The internal `checkReplay()` returns `true` (allow) for counter 0 without considering `requireEncryption`. The outer `InboundValidator.checkReplay()` correctly handles this by rejecting counter 0 when crypto is required (line 58). However, any future code that calls `DeliveryPipeline.checkReplay()` directly (bypassing InboundValidator) would inherit the vulnerability. This is a defense-in-depth concern.

---

## Verified Scenarios (No Issues Found)

| Scenario | Check | Status |
|----------|-------|--------|
| 1: Ciphertext as plaintext | `unsealOrDrop()` returns null on failure | ✅ PASS |
| 2: Pre-handshake chunk injection | Types 0x05-0x08, 0x0B blocked pre-handshake | ✅ PASS |
| 3: Replay counter zero bypass | `checkReplay()` rejects 0 when crypto required | ✅ PASS |
| 4: Route cost sanity bypass | `addRoute()` clamps suspiciously low costs | ✅ PASS |
| 5: Key material lingering | `clear()` zeroizes before removing refs (BUT see FIND-01) | ⚠️ PARTIAL |
| 6: Babel feasibility violation | `handleUpdate()` rejects same seqNo + metric >= FD (BUT see FIND-16 seqno wrap) | ⚠️ PARTIAL |
| 7: Lifecycle state machine | All transitions correct (BUT see FIND-04, FIND-15) | ⚠️ PARTIAL |
| 9: Buffer eviction tiers | `BufferEvictionPolicy` orders Tier 1→2→3 correctly | ✅ PASS |
| 10: Wire format endianness | Golden vector tests cover all message types | ✅ PASS |
| 11: Pre-auth Hello/Update | 0x03/0x04 NOT in `preAuthAllowed` | ✅ PASS |
| 12: Broadcast relay rate limiting | `checkRelayRate()` called per-peer before `sendFrame()` | ✅ PASS |
| 13: Constant-time comparisons | Zero `contentEquals` in SecurityEngine.kt | ✅ PASS |
| 14: Master key file permissions | Both JVM and Linux set owner-only (BUT see FIND-03) | ⚠️ PARTIAL |
| 17: Pending message silent expiry | `sweepExpiredPending()` emits TransferFailure + diagnostic | ✅ PASS |

---

## Files With No Issues

- `NoiseKSealer.kt` — Session secrets mixed into HKDF derivation ✓, ephemeral keys zeroized ✓
- `TransportCipher.kt` — Nonce construction correct ✓, `destroy()` zeroizes keys ✓
- `ReplayGuard.kt` — Counter 0 rejected ✓, 64-entry sliding window correct ✓
- `X25519.kt` — RFC 7748 §6.1 all-zero check ✓, constant-time ladder ✓
- `BufferEvictionPolicy.kt` — Tier ordering correct ✓
- `PowerModeEngine.kt` — Hysteresis ✓, dead zone ✓, immediate upgrade / delayed downgrade ✓
- `DedupSet.kt` — Bounded by both time and count ✓
- `PresenceTracker.kt` — Sweep logic correct ✓
- `TrustStore.kt` — TOFU pin validation correct ✓

---

## Summary

| Severity | Count |
|----------|-------|
| CRITICAL | 1 (FIND-01: rotateIdentity zeroizes new keys) |
| HIGH | 3 (FIND-02: JVM X25519 check, FIND-03: TOCTOU, FIND-04: TERMINAL state) |
| MEDIUM | 4 (FIND-05 through FIND-08) |
| QUESTION | 6 (FIND-09 through FIND-14) |

## Overall Assessment

### FIX FIRST

The codebase is well-engineered with thorough defensive coding practices across 18 documented fitness-to-purpose scenarios. The crypto layer, wire format, and power management are solid. However, **two critical bugs must be fixed before release:**

1. **FIND-01:** `rotateIdentity()` silently destroys new private keys, breaking all post-rotation E2E encryption.
2. **FIND-15:** `resume()` after `pause()` never re-launches the keepalive loop, causing the mesh to silently degrade as routes expire.

The high-priority items (JVM X25519 check, TOCTOU, TERMINAL state, seqno wrapping) should be addressed in the same fix cycle. The medium items are correctness improvements for edge cases.
