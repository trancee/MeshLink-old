# Spec Audit Protocol: MeshLink — Council of Three

## The Definitive Audit Prompt

Give this prompt identically to three independent AI tools (e.g., Claude, GPT-4, Gemini).

---

**Context files to read:**

1. `docs/design.md` — Authoritative design document (12 sections, ~1800 lines)
2. `docs/wire-format-spec.md` — Binary protocol specification
3. `docs/threat-model.md` — STRIDE-A threat analysis
4. `docs/api-reference.md` — Public API specification
5. `docs/integration-guide.md` — Consumer-facing integration guide
6. `quality/QUALITY.md` — Quality constitution with fitness-to-purpose scenarios
7. `AGENTS.md` — Project conventions and architecture overview
8. `UBIQUITOUS_LANGUAGE.md` — Domain glossary

**Task:** Act as the Tester. Read the actual Kotlin source code in
`meshlink/src/commonMain/kotlin/io/meshlink/` and compare it against the
specifications listed above.

**Requirement confidence tiers:**
Requirements are tagged with `[Req: tier — source]`. Weight findings by tier:
- **formal** — written in a spec document. Authoritative. Divergence is a real finding.
- **inferred** — deduced from code. Report divergence as NEEDS REVIEW.

**Rules:**
- ONLY list defects. Do not summarize what matches.
- For EVERY defect, cite specific file and line number(s).
  If you cannot cite a line number, do not include the finding.
- Before claiming missing, grep the codebase.
- Before claiming exists, read the actual function body.
- Classify each finding: MISSING / DIVERGENT / UNDOCUMENTED / PHANTOM

**Defect classifications:**
- **MISSING** — Spec requires it, code doesn't implement it
- **DIVERGENT** — Both spec and code address it, but they disagree
- **UNDOCUMENTED** — Code does it, spec doesn't mention it
- **PHANTOM** — Spec describes it, but implementation differs from description

**Project-specific scrutiny areas:**

1. **Noise XX handshake payload:** Read `HandshakePayload.kt` and
   `PeerHandshakeManager.kt`. The spec says the 5-byte payload is
   `version(2 BE) + capability(1) + l2cap_psm(2 BE)`. Does the code encode
   exactly this layout? Does it silently accept payloads ≥5 bytes and ignore
   trailing bytes (forward compatibility)?

2. **Wire format endianness:** Read every `encode*` and `decode*` function in
   `WireCodec.kt`, `RoutingCodec.kt`, `MessagingCodec.kt`, `ControlCodec.kt`,
   `ChunkCodec.kt`. Compare each field's endianness against
   `wire-format-spec.md § Endianness Summary`. Flag any field where the code
   uses the opposite byte order.

3. **Security hardening (H1–H8):** For each of the 8 security hardening
   requirements in design.md §5, verify the implementation exists and is
   correct:
   - H1: `InboundValidator.unsealOrDrop()` drops on failure
   - H2: Pre-handshake message gate in `MessageDispatcher`
   - H3: Peer table capacity bound in `PresenceTracker`
   - H4: Route cost sanity in `RoutingEngine.addRoute()`
   - H5: Key material zeroization in `SecurityEngine.clear()`
   - H6: Safety number in `MeshLink.peerFingerprint()`
   - H7: Payload padding in `PayloadEnvelope`
   - H8: Platform-native crypto preference

4. **Babel feasibility condition:** Read `RoutingEngine.handleUpdate()`. Does
   it correctly reject Updates where `seqNo == existingSeqNo AND metric >= FD`?
   Does it handle the edge case where no existing route exists (first route for
   a destination)? Does `METRIC_INFINITY` correctly trigger route retraction?

5. **Replay protection:** Read `InboundValidator.checkReplay()` and
   `PersistedReplayGuard`. Does counter 0 get rejected when encryption is
   active? Is the 64-counter sliding window correctly implemented? Is outbound
   counter persistence pre-increment (persist before send)?

6. **Transfer engine SACK:** Read `SackTracker.kt` and `AimdController.kt`.
   Does the 64-bit SACK bitmask correctly track received chunks? Does AIMD
   follow the spec (halve on 2 timeouts, +2 on 4 clean rounds, reset on
   reconnect)?

7. **Power mode transitions:** Read `PowerManager.kt` and
   `PowerModeEngine.kt`. Do thresholds match the config? Does hysteresis
   prevent flapping? Do mode changes propagate to scan duty cycle, chunk sizes,
   and concurrent transfer limits?

8. **Lifecycle state machine:** Read `MeshLink.kt` — the `LifecycleState`
   enum, `start()`, `stop()`, `pause()`, `resume()`. Do transitions match
   design §10? Is `stop()` idempotent? Does TERMINAL block `start()`? Does
   config validation failure transition to RECOVERABLE (not TERMINAL)?

9. **TLV extension area:** Read `TlvCodec.kt` and
   `TlvExtensionWireTest.kt`. Do the 5 fixed-length message types (Keepalive,
   ChunkAck, Nack, ResumeRequest, DeliveryAck) correctly encode/decode
   trailing TLV areas? Are tags 0x00–0x7F reserved for protocol and
   0x80–0xFF for applications?

10. **Config validation:** Read `MeshLinkConfig.validate()` and
    `MeshLinkInternalConfig.validate()`. Does validation catch all invalid
    combinations listed in the API reference? Are the 4 presets
    (smallPayloadLowLatency, largePayloadHighThroughput, minimalResourceUsage,
    minimalOverhead) internally consistent?

11. **Delta analysis findings (FIND-NEW-01–06):** Read
    `threat-model-20260412-124735/delta-analysis.md`. Verify all 6 findings
    are remediated:
    - FIND-NEW-01: Master key file permissions (`JvmFileSecureStorage`,
      `LinuxFileSecureStorage`) — owner-only permissions on key file
    - FIND-NEW-02: Hello/Update removed from `preAuthAllowed` in
      `MessageDispatcher`
    - FIND-NEW-03: `checkRelayRate()` added to broadcast reflooding path
    - FIND-NEW-04: All 3 `contentEquals` → `constantTimeEquals` in
      `SecurityEngine`
    - FIND-NEW-05: All GitHub Actions SHA-pinned
    - FIND-NEW-06: `feEqual` in Ed25519 — informational, no fix needed

12. **Transfer concurrency under power mode transitions:** Read
    `TransferEngine.beginSend()` and `MeshEngine.doDirectSend()` /
    `doRoutedSend()`. When `maxConcurrentOutbound()` returns a lower value
    (e.g., POWER_SAVER mode = 1) and existing outbound transfers exceed
    the new limit, does `beginSend()` return `null`? Does the caller
    propagate a meaningful error or silently drop the message? Verify
    in-flight transfers from a higher power mode are allowed to complete.

13. **Inbound session fairness:** Read `TransferEngine.onChunkReceived()`.
    When `inbound.size >= maxConcurrentInboundSessions`, can a single
    attacker consume all 100 slots? Is there per-peer partitioning or
    priority? How quickly does `sweepStaleInbound()` reclaim stale slots?

14. **Pending message expiry notification:** Read
    `DeliveryPipeline.sweepExpiredPending()`. When expired pending messages
    are removed, does the system emit `TransferFailure` events for the
    consuming app? Does a diagnostic fire? The app received
    `SendResult.Queued` — it expects either delivery or a failure
    notification.

15. **Rotation timestamp clock skew tolerance:** Read
    `SecurityEngine.handleRotationAnnouncement()`. The freshness window is
    ±`rotationFreshnessWindowMillis` (default 30s). Is this sufficient for
    mobile devices with monotonic clock drift? When a rotation is rejected
    as `Stale`, is the timestamp delta logged for debugging?

**Output format:**

### [filename.ext]
- **Line NNN:** [MISSING / DIVERGENT / UNDOCUMENTED / PHANTOM] [Req: tier — source] Description.
  Spec says: [quote or reference]. Code does: [what actually happens].

---

## Running the Audit

1. Give the identical prompt above to three AI tools
2. Each auditor works independently — no cross-contamination
3. Collect all three reports into `quality/spec_audits/YYYY-MM-DD-[model].md`

## Triage Process

After all three reports are collected, merge findings:

| Confidence | Found By | Action |
|------------|----------|--------|
| Highest | All three | Almost certainly real — fix or update spec |
| High | Two of three | Likely real — verify and fix |
| Needs verification | One only | Could be real or hallucinated — deploy verification probe |

### The Verification Probe

When models disagree on factual claims about the code, give one model the
disputed claim and ask it to `read` the specific file and report what the
code actually does. Never resolve factual disputes by majority vote.

### Categorize Each Confirmed Finding

- **Spec bug** — Spec is wrong, code is fine → update spec
- **Design decision** — Human judgment needed → discuss and decide
- **Real code bug** — Fix in small batches by subsystem
- **Documentation gap** — Feature exists but undocumented → update docs
- **Missing test** — Code correct but no test → add test

## Fix Execution Rules

- Group fixes by subsystem (crypto, wire, routing, etc.), not by defect number
- Never one mega-prompt for all fixes
- Each batch: implement, run `./gradlew detekt :meshlink:jvmTest --parallel`, verify
- At least two auditors must confirm fixes pass before marking complete

## Output

Save reports to:
- `quality/spec_audits/YYYY-MM-DD-claude.md`
- `quality/spec_audits/YYYY-MM-DD-gpt.md`
- `quality/spec_audits/YYYY-MM-DD-gemini.md`
- `quality/spec_audits/YYYY-MM-DD-triage.md`
