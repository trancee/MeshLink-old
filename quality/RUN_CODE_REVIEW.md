# Code Review Protocol: MeshLink

## Bootstrap (Read First)

Before reviewing any MeshLink code, read these files for context:

1. `quality/QUALITY.md` — Quality constitution and fitness-to-purpose scenarios
2. `AGENTS.md` — Project conventions, architecture, testing requirements
3. `docs/design.md` — Authoritative design document (12 sections)
4. `docs/wire-format-spec.md` — Binary protocol specification
5. `docs/threat-model.md` — STRIDE-A threat analysis (FIND-01 through FIND-08)

## What to Check

### Focus Area 1: Security Engine & Crypto

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/crypto/SecurityEngine.kt`,
`NoiseKSealer.kt`, `NoiseXXHandshake.kt`, `TransportCipher.kt`, `PeerHandshakeManager.kt`

**What:**
- `unseal()` never returns raw ciphertext as plaintext on failure
- `clear()` and `clearPeer()` zeroize all key material before removing references
- `constantTimeEquals()` used for all security-sensitive comparisons (never `contentEquals`)
- X25519 shared secrets validated (reject all-zero per RFC 7748 §6.1)
- Session secrets mixed into Noise K HKDF derivation
- Duplicate identity detection fires on key collision

**Why:** Crypto bugs are silent — they produce output that looks correct but is insecure.

### Focus Area 2: Inbound Message Validation

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/dispatch/InboundValidator.kt`,
`MessageDispatcher.kt`

**What:**
- Pre-handshake message gate blocks types 0x05–0x08, 0x0B before Noise XX completes
- `unsealOrDrop()` returns `null` (not raw bytes) on decryption failure
- Replay counter 0 rejected when `requireEncryption = true`
- Rate limits enforced per-sender AND per-neighbor-aggregate
- App ID filter rejects non-matching mesh hashes

**Why:** The dispatch layer is the security gatekeeper. A bypass here defeats E2E encryption.

### Focus Area 3: Wire Format Encode/Decode

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/wire/WireCodec.kt`,
`RoutingCodec.kt`, `MessagingCodec.kt`, `ControlCodec.kt`, `ChunkCodec.kt`, `TlvCodec.kt`

**What:**
- Endianness matches `wire-format-spec.md` for every field
- Variable-length fields validated before reading (no buffer overread)
- Type byte at offset 0 matches the `TYPE_*` constant
- TLV extension area parsed with bounds checking
- Reserved type codes (0x0C–0xFF) dropped with diagnostic

**Why:** Wire format bugs cause cross-platform incompatibility that manifests only in production.

### Focus Area 4: Routing Engine & Babel Protocol

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/routing/RoutingEngine.kt`,
`RoutingTable.kt`, `RouteCostCalculator.kt`, `RouteCoordinator.kt`

**What:**
- Babel feasibility condition correctly implemented (reject if `seqNo == existing AND metric >= FD`)
- Route cost sanity validation (clamp if cost < link cost to next-hop)
- Route retractions use `metric = 0xFFFF`
- Self-routes skipped (`if (destination == localPeerId) return null`)
- Dedup set bounded by both time and count

**Why:** Routing bugs cause message loss (unreachable peers) or loops (battery drain + bandwidth waste).

### Focus Area 5: Lifecycle State Machine

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/MeshLink.kt` — `LifecycleState` enum,
`start()`, `stop()`, `pause()`, `resume()`, `checkRunningOrPaused()`

**What:**
- All state transitions match design §10
- `stop()` is idempotent from every state
- `start()` from TERMINAL throws, not silently fails
- Config validation failures transition to RECOVERABLE (not TERMINAL)
- Coroutine scope cancelled on `stop()` and transport shutdown has timeout

**Why:** State machine bugs cause silent failures (mesh appears running but isn't scanning).

### Focus Area 6: Transfer Engine & Chunking

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/transfer/TransferEngine.kt`,
`SackTracker.kt`, `AimdController.kt`, `ResumeCalculator.kt`, `TransferSession.kt`

**What:**
- SACK bitmask correctly tracks 64-chunk window
- AIMD congestion control: multiplicative decrease on timeout, additive increase on clean round
- Resume-from-offset calculates correct byte offset across chunk size changes
- Concurrent transfer limit enforced per power mode (8/4/1)
- Chunk inactivity timeout (30s) fires correctly

**Why:** Transfer bugs cause silent data corruption (wrong reassembly) or resource exhaustion.

### Focus Area 7: Power Management

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/power/PowerManager.kt`,
`PowerModeEngine.kt`, `PowerCoordinator.kt`, `TieredShedder.kt`, `ConnectionLimiter.kt`

**What:**
- Hysteresis prevents rapid mode flapping (thresholds are strictly descending)
- Power mode transitions update scan duty cycle, chunk sizes, and connection limits
- TieredShedder follows tier order (relay buffers → dedup → connections)
- Connection eviction respects active transfer protection

**Why:** Power bugs drain battery (wrong mode) or starve connectivity (over-aggressive shedding).

### Focus Area 8: Configuration Validation

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/config/MeshLinkConfig.kt`,
`MeshLinkInternalConfig.kt`

**What:**
- `validate()` catches all invalid combinations (mtu > maxMessageSize, etc.)
- Power mode thresholds validated as strictly descending
- All config accessors delegate correctly to `advanced`
- Preset configurations (smallPayloadLowLatency, etc.) produce valid configs

**Why:** Invalid configs cause subtle runtime failures (chunking breaks if mtu > maxMessageSize).

### Focus Area 9: Pre-Auth Message Gate (Delta Analysis)

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/dispatch/MessageDispatcher.kt` —
the `preAuthAllowed` check

**What:**
- Hello (0x03) and Update (0x04) are NOT in the `preAuthAllowed` set
- Only types 0x00, 0x01, 0x02, 0x09, 0x0A are allowed pre-handshake
- Any new message type added to pre-auth must have security review justification

**Why:** FIND-NEW-02 showed that pre-auth Hello/Update enabled unauthenticated route injection.

### Focus Area 10: Broadcast Relay Rate Limiting

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/dispatch/MessageDispatcher.kt` —
`handleBroadcast()` reflooding path

**What:**
- `checkRelayRate()` is called before `sendFrame()` in broadcast reflooding
- Rate limit matches the routed message forwarding pattern

**Why:** FIND-NEW-03 showed broadcast relay bypassed per-sender rate limiting.

### Focus Area 11: Transfer Concurrency and Session Exhaustion

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/transfer/TransferEngine.kt`,
`meshlink/src/commonMain/kotlin/io/meshlink/engine/MeshEngine.kt` — `doDirectSend()`,
`doRoutedSend()`

**What:**
- `beginSend()` returns `null` at concurrent limit — verify caller handles gracefully
- Inbound session table bounded at `maxConcurrentInboundSessions` — verify per-peer fairness
- Stale sessions swept before legitimate sessions are blocked
- Power mode transitions don't abort in-flight transfers

**Why:** QUALITY.md Scenarios 15-16 show silent message loss under transfer pressure.

### Focus Area 12: Pending Message Lifecycle

**Where:** `meshlink/src/commonMain/kotlin/io/meshlink/delivery/DeliveryPipeline.kt`,
`meshlink/src/commonMain/kotlin/io/meshlink/engine/MeshEngine.kt`

**What:**
- `sweepExpiredPending()` emits diagnostics/failures for dropped messages
- `flushPending()` TTL filter doesn't silently drop unexpired messages
- Pending count tracked for health snapshots

**Why:** QUALITY.md Scenario 17 shows silent message loss for route-pending queued messages.

## Guardrails

- **Line numbers are mandatory.** If you cannot cite a specific line, do not include the finding.
- **Read function bodies, not just signatures.** Don't assume a function works correctly based on its name.
- **If unsure whether something is a bug or intentional**, flag it as a QUESTION rather than a BUG.
- **Grep before claiming missing.** If you think a feature is absent, search the codebase first.
- **Do NOT suggest style changes, refactors, or improvements.** Only flag things that are incorrect or could cause failures.
- **Use domain terminology from UBIQUITOUS_LANGUAGE.md.** Peer (not node), Neighbor (not connection), Broadcast (not advertisement for mesh messages).

## Output Format

Save findings to `quality/code_reviews/YYYY-MM-DD-reviewer.md`

For each file reviewed:

### filename.ext
- **Line NNN:** [BUG / QUESTION / INCOMPLETE] Description. Expected vs. actual. Why it matters.

### Summary
- Total findings by severity
- Files with no findings
- Overall assessment: SHIP IT / FIX FIRST / NEEDS DISCUSSION

## Phase 2: Regression Tests

After the review produces BUG findings, write regression tests in the existing
test source tree (`meshlink/src/commonTest/kotlin/io/meshlink/`) that reproduce
each bug. Follow the existing test conventions:

- Use `kotlin.test` assertions
- Use `VirtualMeshTransport` for transport mocking
- Use `TestCoroutineScheduler` with `runTest` for time control
- Use `testMeshLinkConfig {}` for test configurations

Each regression test should fail on the current implementation, confirming the
bug. Report results as a confirmation table:

| Finding | Test | Result | Confirmed? |
|---------|------|--------|------------|
| ... | ... | FAILED (expected) / PASSED (unexpected) | YES / NO / NEEDS INVESTIGATION |
