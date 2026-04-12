# MeshLink Threat Model — Delta Analysis

> **Baseline:** `docs/threat-model.md` (TM-001–TM-010, FIND-01–FIND-08, all mitigated)
> **Scope:** Current `main` branch @ `f4773fc` (2026-04-12)
> **Method:** Code-level review of security-critical paths against documented mitigations

---

## Executive Summary

The existing threat model is thorough and well-maintained. All 10 original
threats and 8 STRIDE-A findings are correctly marked as mitigated with code
evidence. This delta analysis identified **6 new findings** not covered by
the existing threat model — 4 actionable, 2 informational.

| Severity | Count | Summary |
|----------|-------|---------|
| High | 1 | JVM/Linux master key stored as plaintext file on disk |
| Medium | 2 | Unauthenticated route injection via Hello/Update; broadcast relay bypasses rate limiting |
| Low | 1 | `contentEquals` used for key comparisons in SecurityEngine (non-constant-time) |
| Informational | 2 | GitHub Actions tag-pinned (not SHA-pinned); `feEqual` uses `contentEquals` in point decoding (non-exploitable) |

---

## FIND-NEW-01: JVM/Linux Master Key Stored as Plaintext File

**Severity:** High
**CVSS 4.0:** `CVSS:4.0/AV:L/AC:L/AT:N/PR:L/UI:N/VC:H/VI:H/VA:N/SC:N/SI:N/SA:N` (7.1)
**CWE:** [CWE-312](https://cwe.mitre.org/data/definitions/312.html): Cleartext Storage of Sensitive Information
**Exploitability:** Tier 3 (requires host/OS access)
**Remediation Effort:** Medium

### Description

`JvmFileSecureStorage` and `LinuxFileSecureStorage` both generate a 256-bit
master encryption key on first use and store it as a **plaintext file**
(`~/.meshlink/master.key`). All identity keys, TOFU pins, and replay counters
encrypted with this master key can be recovered by any process or user with
read access to the file.

The code explicitly acknowledges this:
> *"The master key file itself is NOT encrypted (the OS filesystem permissions
> are the trust boundary)."* — `JvmFileSecureStorage.kt:18-19`

On Linux, the directory is created with `0700` permissions, but the key file
itself inherits the default umask — potentially `0644` (world-readable).
On JVM/Desktop, `File.writeBytes()` uses the platform default permissions.

### Evidence

```
meshlink/src/jvmMain/kotlin/io/meshlink/storage/JvmFileSecureStorage.kt:81
    keyFile.writeBytes(keyBytes)
    // No explicit file permissions set — inherits OS default

meshlink/src/linuxMain/kotlin/io/meshlink/storage/LinuxFileSecureStorage.kt:49
    mkdir(storagePath, 448u) // 0700 on directory
    // But writeFile() on master.key uses fopen("wb") — no chmod on the file itself
```

### Impact

An attacker with local file read access (another app on the same device, a
malicious user on a shared workstation, or a backup exfiltration) can read
`master.key` and decrypt all persisted MeshLink identity keys. This enables
full identity impersonation and replay counter reset.

### Remediation

1. **JVM:** Use Java KeyStore (`PKCS12` or `JCEKS`) to protect the master key
   with an OS-level credential, or at minimum set file permissions to
   owner-only (`PosixFilePermissions.asFileAttribute("rw-------")`).
2. **Linux:** After `fwrite` of `master.key`, call `chmod(keyPath, 0x180u)`
   (`0600` = owner read/write only) to ensure the key file is not
   world-readable regardless of umask.
3. **Both:** Document in the integration guide that JVM/Linux secure storage
   is not hardware-backed and that consumers requiring tamper resistance
   should provide a custom `SecureStorage` implementation.

### Verification

```bash
# After MeshLink start on JVM/Linux:
ls -la ~/.meshlink/master.key
# Should be -rw------- (owner-only). If -rw-r--r--, finding confirmed.
```

---

## FIND-NEW-02: Unauthenticated Route Injection via Hello/Update

**Severity:** Medium
**CVSS 4.0:** `CVSS:4.0/AV:A/AC:L/AT:N/PR:N/UI:N/VC:N/VI:L/VA:L/SC:N/SI:N/SA:N` (5.3)
**CWE:** [CWE-345](https://cwe.mitre.org/data/definitions/345.html): Insufficient Verification of Data Authenticity
**Exploitability:** Tier 2 (requires BLE proximity)
**Remediation Effort:** Low

### Description

Hello (`0x03`) and Update (`0x04`) messages are in the `preAuthAllowed` set
and are processed **before Noise XX handshake completion**. A rogue BLE device
can inject fabricated routing updates without authentication:

```kotlin
// MessageDispatcher.kt:77-82
val preAuthAllowed = frame[0] == WireCodec.TYPE_HANDSHAKE ||
    frame[0] == WireCodec.TYPE_KEEPALIVE ||
    frame[0] == WireCodec.TYPE_ROUTED_MESSAGE ||
    frame[0] == WireCodec.TYPE_BROADCAST ||
    frame[0] == WireCodec.TYPE_HELLO ||    // ← route injection
    frame[0] == WireCodec.TYPE_UPDATE ||   // ← route injection
    frame[0] == WireCodec.TYPE_ROTATION
```

`RoutingEngine.handleUpdate()` applies the Babel feasibility condition but
does **not** verify that the `fromPeerId` has completed a Noise XX handshake.
A rogue device can advertise low-cost routes to any destination, becoming the
preferred next-hop, and then drop forwarded traffic (blackhole).

The existing threat model (TM-004) documents route poisoning by
**authenticated** peers and mitigates it with cost sanity validation (FIND-05).
However, the **unauthenticated** path via pre-handshake Hello/Update is not
covered.

### Evidence

```
meshlink/src/commonMain/kotlin/io/meshlink/dispatch/MessageDispatcher.kt:77-82
    — Hello/Update in preAuthAllowed list

meshlink/src/commonMain/kotlin/io/meshlink/routing/RoutingEngine.kt:165-200
    — handleUpdate() accepts routes from any fromPeerId with no auth check

meshlink/src/commonMain/kotlin/io/meshlink/dispatch/MessageDispatcher.kt:153-167
    — handleUpdate() passes fromPeerId directly to routingEngine
      and registers the propagated public key in securityEngine
```

### Impact

An unauthenticated BLE device within ~30m can inject routes and
register public keys for arbitrary peer IDs. Combined with Hello-triggered
full routing table dumps (line 141-151), the attacker also receives the
victim's entire routing table, enabling mesh topology mapping.

### Remediation

Move `TYPE_HELLO` and `TYPE_UPDATE` out of the `preAuthAllowed` set.
These are hop-by-hop routing messages that should only be accepted from
authenticated neighbors. The design doc §4 states: *"Routes are propagated
via Hello/Update messages on GATT connections"* — implying an established
connection context. The only reason to allow them pre-handshake would be
if they arrive as relayed messages, but Hello/Update are purely
neighbor-to-neighbor and never relayed.

```kotlin
// Proposed fix — remove Hello/Update from preAuthAllowed:
val preAuthAllowed = frame[0] == WireCodec.TYPE_HANDSHAKE ||
    frame[0] == WireCodec.TYPE_KEEPALIVE ||
    frame[0] == WireCodec.TYPE_ROUTED_MESSAGE ||
    frame[0] == WireCodec.TYPE_BROADCAST ||
    frame[0] == WireCodec.TYPE_ROTATION
```

---

## FIND-NEW-03: Broadcast Relay Bypasses Per-Sender Rate Limiting

**Severity:** Medium
**CVSS 4.0:** `CVSS:4.0/AV:A/AC:L/AT:N/PR:N/UI:N/VC:N/VI:N/VA:L/SC:N/SI:N/SA:L` (5.3)
**CWE:** [CWE-770](https://cwe.mitre.org/data/definitions/770.html): Allocation of Resources Without Limits
**Exploitability:** Tier 2 (requires BLE proximity)
**Remediation Effort:** Low

### Description

When a broadcast is received and reflooded, `handleBroadcast()` iterates over
all known peers and calls `sendFrame()` directly **without passing through
`checkRelayRate()` or any per-sender rate limit**:

```kotlin
// MessageDispatcher.kt:296-301
for (peerId in routingEngine.allPeerIds()) {
    if (peerId != senderId) {
        sendFrame(peerId.bytes, reflooded)  // No rate limit check
    }
}
```

In contrast, routed message forwarding (line 346) explicitly calls
`checkRelayRate()` before `sendFrame()`. The broadcast path skips this
entirely.

The existing threat model (TM-005) mitigated broadcast amplification by
reducing `maxHops` from 255 to 10 and adding dedup. However, the rate-limit
bypass means a single attacker can still force **every peer in the mesh** to
reflood a burst of distinct signed broadcasts (each with unique message IDs)
without per-sender throttling at the relay layer. With 10 hops and 5 neighbors,
10 unique broadcasts × 10 hops × 5 neighbors = ~500 relay messages per burst.

### Evidence

```
meshlink/src/commonMain/kotlin/io/meshlink/dispatch/MessageDispatcher.kt:257-302
    — handleBroadcast() reflooding path: no checkRelayRate() call

meshlink/src/commonMain/kotlin/io/meshlink/dispatch/MessageDispatcher.kt:346
    — handleRoutedMessage(): if (!checkRelayRate(originId, neighborId)) return
    — demonstrates the pattern exists for routed messages but was not applied to broadcasts
```

### Remediation

Add `checkRelayRate(originId, neighborId)` before `sendFrame()` in the
broadcast reflooding loop, matching the routed message pattern. This
limits broadcast relay to the same `senderNeighborLimitPerMin` (default 20/min).

---

## FIND-NEW-04: `contentEquals` Used for Key Comparisons in SecurityEngine

**Severity:** Low
**CVSS 4.0:** `CVSS:4.0/AV:A/AC:H/AT:P/PR:N/UI:N/VC:L/VI:N/VA:N/SC:N/SI:N/SA:N` (2.3)
**CWE:** [CWE-208](https://cwe.mitre.org/data/definitions/208.html): Observable Timing Discrepancy
**Exploitability:** Tier 3 (requires BLE proximity + timing measurement capability)
**Remediation Effort:** Low

### Description

`SecurityEngine` uses `contentEquals` (which short-circuits on the first
differing byte) for three security-sensitive key comparisons:

| Location | Purpose |
|----------|---------|
| `SecurityEngine.kt:177` | Check if a peer's registered key has changed |
| `SecurityEngine.kt:225` | Verify rotation announcement's old key matches pinned key |
| `SecurityEngine.kt:280` | Detect duplicate identity (same key from different peer IDs) |

The design doc §5 (R2) explicitly requires: *"Constant-time comparison for all
security-sensitive bytes — use `constantTimeEquals()`, never `contentEquals`"*.
The `TrustStore` correctly uses `constantTimeEquals` (line 25), but
`SecurityEngine` does not.

### Evidence

```
meshlink/src/commonMain/kotlin/io/meshlink/crypto/SecurityEngine.kt:177
    if (previousKey != null && previousKey.contentEquals(publicKey)) {

meshlink/src/commonMain/kotlin/io/meshlink/crypto/SecurityEngine.kt:225
    if (!knownKey.contentEquals(announcement.oldX25519Key)) {

meshlink/src/commonMain/kotlin/io/meshlink/crypto/SecurityEngine.kt:280
    if (existingPeer != peerId && existingKey.contentEquals(publicKey)) {
```

### Impact

In theory, a BLE-adjacent attacker could use timing side-channels to learn
how many leading bytes of a key match a stored value. In practice, BLE
transport jitter (~5ms) makes sub-microsecond timing measurements extremely
difficult. The design doc acknowledges this: *"BLE transport jitter (~5ms)
makes sub-microsecond timing attacks impractical."* This is a defense-in-depth
concern, not a practical exploit.

### Remediation

Replace `contentEquals` with `constantTimeEquals` at all three locations to
satisfy the design doc's R2 requirement. This is a one-line change per site.

---

## FIND-NEW-05: GitHub Actions Pinned by Tag, Not by SHA

**Severity:** Informational
**CWE:** [CWE-829](https://cwe.mitre.org/data/definitions/829.html): Inclusion of Functionality from Untrusted Control Sphere
**Remediation Effort:** Low

### Description

All GitHub Actions in CI workflows are pinned by version tag (e.g.,
`actions/checkout@v6`) rather than by commit SHA. Tag-based pins are
mutable — a compromised action maintainer can move a tag to point to
malicious code.

### Evidence

```yaml
# .github/workflows/ci.yml (all 20+ uses: lines)
- uses: actions/checkout@v6          # tag, not SHA
- uses: actions/setup-java@v5       # tag, not SHA
- uses: gradle/actions/setup-gradle@v6
```

### Remediation

Pin actions by full commit SHA:
```yaml
- uses: actions/checkout@11bd71901bbe5b1630ceea73d27597364c9af683  # v6.0.0
```

Use [Dependabot](https://docs.github.com/en/code-security/dependabot) or
[StepSecurity pin-github-action](https://github.com/step-security/secure-repo)
to automate SHA pinning.

---

## FIND-NEW-06: `feEqual` Uses `contentEquals` in Ed25519 Point Decoding

**Severity:** Informational (non-exploitable)

### Description

`Ed25519.feEqual()` (line 255) uses `contentEquals` for point decoding
validation (`geFromBytes` checking if a field element matches expectations).
This is **not** in the signature verification path — the actual verify
function correctly uses `constantTimeEquals` (line 87). The `feEqual`
calls (lines 230, 234) are input validation during point decoding, where
the comparison is against a fixed public constant (`u`), not a secret.
Timing leakage of how close an input is to a curve constant has no
cryptographic value.

**No remediation needed.** Documented for completeness.

---

## Existing Mitigations Verified ✅

The following existing threat model items were verified against current code:

| ID | Claim | Verified |
|----|-------|----------|
| TM-001 | `maxConcurrentInboundSessions` caps reassembly | ✅ `TransferEngine` enforces cap |
| TM-002 | `requireEncryption = true` default | ✅ `MeshLinkConfig.kt:46` |
| TM-003 | TTL-based DedupSet, 100K capacity | ✅ `DedupSet` with 300s expiry |
| TM-004 | Route cost sanity validation | ✅ `RoutingEngine.handleUpdate()` checks feasibility |
| TM-005 | `maxHops` default 10 | ✅ `MeshLinkConfig.kt:22` |
| TM-006 | `secureRandomBytes()` expect/actual | ✅ Platform CSPRNG on all 4 targets |
| TM-007 | Rotation timestamp freshness ±30s | ✅ `SecurityEngine.handleRotationAnnouncement()` |
| TM-008 | `unsealOrDrop()` returns null on failure | ✅ `MessageDispatcher.kt:540-558` |
| TM-009 | Diagnostic emits class simpleName only | ✅ Exception handling uses `::class.simpleName` |
| TM-010 | `debugLogging` is internal | ✅ Not accessible from consuming app |
| FIND-01 | `paddingBlockSize` config | ✅ `PayloadEnvelope` supports type `0x02` |
| FIND-02 | Pre-handshake gate blocks chunks/ACKs | ✅ `MessageDispatcher.kt:74-94` |
| FIND-03 | PresenceTracker capped at 1000 | ✅ `PresenceTracker.kt:8` |
| FIND-04 | `unsealOrDrop` drops on failure | ✅ Returns null, MessageDispatcher early-returns |
| FIND-05 | Route cost sanity validation | ✅ Babel feasibility condition enforced |
| FIND-06 | `SecurityEngine.clear()` zeroizes | ✅ `zeroize()` called on all key material |
| FIND-07 | `peerFingerprint()` safety number | ✅ 12-digit SHA-256 derived number |
| FIND-08 | Platform-native crypto preference | ✅ JCA on JVM/Android 33+, CryptoKit on Apple |

---

## Remediation Priority

| # | Finding | Effort | Impact | Status |
|---|---------|--------|--------|--------|
| 1 | FIND-NEW-02 | Low | Medium | ✅ **Fixed** — Hello/Update removed from `preAuthAllowed` |
| 2 | FIND-NEW-04 | Low | Low | ✅ **Fixed** — 3× `contentEquals` → `constantTimeEquals` |
| 3 | FIND-NEW-03 | Low | Medium | ✅ **Fixed** — `checkRelayRate()` added to broadcast reflooding |
| 4 | FIND-NEW-01 | Medium | High | ✅ **Fixed** — POSIX `rw-------` on JVM, `chmod 0600` on Linux |
| 5 | FIND-NEW-05 | Low | Info | ✅ **Fixed** — All 51 action refs SHA-pinned across 4 workflows |
