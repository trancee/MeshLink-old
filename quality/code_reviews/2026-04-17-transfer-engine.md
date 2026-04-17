# Code Review: TransferEngine.kt

**Date:** 2026-04-17
**Reviewer:** AI (pi)
**File:** `meshlink/src/commonMain/kotlin/io/meshlink/transfer/TransferEngine.kt`
**Related files:** `TransferSession.kt`, `SackTracker.kt`, `AimdController.kt`,
`MeshEngine.kt` (caller), `MeshLinkComponents.kt` (wiring)
**Focus Areas:** 6 (Transfer Engine & Chunking), 11 (Transfer Concurrency)

---

### SackTracker.kt

- **Line 24 (`coerceAtLeast(0)`):** BUG — `SackTracker.status()` coerces
  `ackSeq` from -1 to 0 when no contiguous chunks from sequence 0 have been
  received. When an out-of-order chunk (e.g., seq=2) arrives before chunk 0,
  the returned `ackSeq=0` falsely tells the sender "all chunks up to and
  including 0 are received." The sender's `TransferSession.onAck()` (line 38:
  `for (i in 0..ackSeq) { acked[i] = true }`) then marks chunk 0 as acked
  even though it was never received. If chunk 0 was lost in transit, the
  sender will never retransmit it — the receiver permanently stalls waiting
  for chunk 0 while the sender believes it was delivered. The transfer
  eventually times out via stale sweep, but a recoverable lost chunk becomes
  a full transfer failure.

  **Expected:** `ackSeq` should remain -1 (or use a sentinel like UShort.MAX)
  when no contiguous chunks from 0 exist. The `ChunkCodec.encodeChunkAck`
  `ackSequence` field is a UShort, so the wire encoding needs a convention
  for "no contiguous ack" (e.g., `0xFFFF`), or the ack should only be sent
  once chunk 0 arrives.

  **Impact:** Silent transfer failure on any out-of-order delivery where chunk
  0 is lost. In GATT mode with the AIMD window, this is unlikely (chunks sent
  in order over a FIFO connection), but possible after reconnection or when
  using L2CAP with credit-based flow. In relay scenarios where chunks may
  arrive out of order, this is a real risk.

### TransferEngine.kt

- **Line 46 (`initialWindow = totalChunks`):** QUESTION — `beginSend()`
  creates `TransferSession(totalChunks, initialWindow = totalChunks)`, which
  sets the AIMD congestion window to the total number of chunks. The design
  (§3 Chunking & Reassembly, AIMD pseudocode) specifies `var window = 1`
  as the initial window. With `initialWindow = totalChunks`, all chunks are
  sent in the first burst — the AIMD slow-start mechanism is completely
  bypassed. For a 100KB transfer at 244-byte GATT MTU, this sends ~410
  chunks immediately.

  On BLE GATT connections (FIFO, point-to-point), this may be acceptable
  since the BLE stack handles link-layer flow control. But it contradicts the
  design's stated AIMD behavior and the `AimdController` default of
  `initialWindow = 1`. If the design intent changed to "blast all chunks,"
  the design document's AIMD pseudocode and the `ackWindowMin`/`ackWindowMax`
  config fields should be updated to reflect this.

- **Line 34 (`outbound.size >= maxConcurrentOutbound()`):** INCOMPLETE —
  The concurrent outbound limit is checked at `beginSend()` entry, but the
  limit lambda (`maxConcurrentOutbound`) is dynamically tied to
  `PowerManager.currentMode` (via `MeshLinkComponents.kt:90-96`). When the
  power mode transitions from PERFORMANCE (8) to POWER_SAVER (1) while
  transfers are in-flight, subsequent `send()` calls fail with
  `IllegalStateException("Concurrent transfer limit exceeded")` (at
  `MeshEngine.kt:785`) even though the in-flight transfers will complete
  shortly. This matches QUALITY.md Scenario 15.

  The check compares `outbound.size` (currently in-flight) against the NEW
  mode's limit. If 3 transfers are in-flight and the mode drops to 1, the
  next send fails immediately even though those 3 transfers are draining.
  No queuing or retry mechanism exists at this layer.

  **Expected per design §7:** "Power mode transitions don't abort in-flight
  transfers." The limit should either wait for existing transfers to drain
  below the new threshold or return a queued result rather than an exception.

- **Lines 93-95 (inbound session limit):** INCOMPLETE — The inbound session
  limit (`maxConcurrentInboundSessions`, default 100) has no per-peer
  partitioning. `onChunkReceived()` does not receive a `fromPeerId`
  parameter, so a single malicious peer sending chunk 0 of 100 distinct
  message IDs can exhaust all slots. This matches QUALITY.md Scenario 16.
  All subsequent legitimate inbound transfers from any peer are rejected
  until `sweepStaleInbound()` is called.

  The sweep is NOT called automatically — it is a public API method that the
  consuming app must invoke explicitly. There is no internal timer for
  `chunkInactivityTimeoutMillis` despite the design (§5 DoS Protection)
  describing a 30-second per-transfer timer. The design says "The 30-second
  timer resets on each received chunk" — but no such timer exists in
  `TransferEngine`.

### TransferSession.kt

- **Line 38 (`for (i in 0..ackSeq)`):** BUG — Related to the SackTracker
  bug above. `onAck()` unconditionally marks all chunks from 0 through
  `ackSeq` as acked. When the receiver sends a false `ackSeq=0` (due to
  the `coerceAtLeast(0)` bug), chunk 0 is marked as acked without having
  been received. This is the sender-side manifestation of the SackTracker
  bug.

  If `ackSeq` semantics were corrected to use -1 or a sentinel for "no
  contiguous ack," this line would need a guard: `if (ackSeq >= 0)`.

---

### Summary

| Severity | Count |
|----------|-------|
| BUG | 1 (SackTracker ackSeq coercion, manifests in both SackTracker.kt:24 and TransferSession.kt:38) |
| QUESTION | 1 (AIMD initial window = totalChunks vs. design's window = 1) |
| INCOMPLETE | 2 (outbound limit during power mode transition; inbound session per-peer fairness + missing auto-sweep timer) |

**Files with no findings:** `AimdController.kt` — AIMD logic (additive increase,
multiplicative decrease, reconnect reset) matches the design pseudocode exactly.

**Overall assessment:** FIX FIRST — The SackTracker `ackSeq` coercion bug
causes silent transfer failure when chunk 0 is lost during out-of-order
delivery. While rare on single-hop GATT (FIFO), it is reachable in relay
scenarios and after reconnection. The INCOMPLETE findings are known design
gaps (documented in QUALITY.md Scenarios 15-16) and do not require immediate
fixes, but the SackTracker bug is a correctness issue that should be fixed
before relying on multi-hop chunked transfers.

---

## Phase 2: Regression Tests & Fix

### Bug Fix Applied

Three files changed:

1. **`SackTracker.kt:32`** — Removed `coerceAtLeast(0)` so `ackSeq` remains
   `-1` when no contiguous chunks from seq 0 are received. SACK bitmask
   base naturally becomes `0` (covering chunks 0–63), correctly signaling
   which chunks were actually received.

2. **`TransferSession.kt:37-47`** — Added guard `if (ackSeq in 0 until
   totalChunks)` before the contiguous-ack marking loop. When the wire
   sentinel `0xFFFF` (65535) arrives (no contiguous ack), chunks are NOT
   falsely marked. SACK base computation also handles the sentinel:
   `if (ackSeq in 0 until totalChunks) ackSeq + 1 else 0`.

3. **`MeshEngine.kt:493,501`** — Wire encoding maps internal `ackSeq < 0`
   to `UShort.MAX_VALUE` (`0xFFFF`) sentinel. The sentinel is unused as a
   real sequence number (max chunks for 100KB payload at min chunk size is
   ~1000, well below 65535).

### Regression Test Results

| Finding | Test | Result | Confirmed? |
|---------|------|--------|------------|
| SackTracker ackSeq coercion (SackTracker.kt:24) | `SackTrackerTest.ackSeqDoesNotFalselyClaimChunk0WhenOnlyLaterChunksReceived` | FAILED before fix, PASSED after fix | YES |
| False ack propagation (TransferEngine + TransferSession) | `TransferEngineTest.outOfOrderDeliveryWithLostChunk0DoesNotFalselyAckChunk0` | FAILED before fix, PASSED after fix | YES |
| AIMD initial window (QUESTION) | N/A — design vs. implementation question, not a correctness bug | — | NEEDS DISCUSSION |
| Outbound limit during power transition (INCOMPLETE) | N/A — known gap per QUALITY.md Scenario 15 | — | KNOWN |
| Inbound session per-peer fairness (INCOMPLETE) | N/A — known gap per QUALITY.md Scenario 16 | — | KNOWN |
