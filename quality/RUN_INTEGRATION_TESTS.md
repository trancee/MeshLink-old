# Integration Test Protocol: MeshLink

## Working Directory

All commands use **relative paths from the project root** (`MeshLink/`). Do not
`cd` to an absolute path.

## Safety Constraints

- DO NOT modify source code during integration testing
- DO NOT delete test output — record everything
- ONLY create files in `quality/results/`
- If a test fails, record the failure and continue

## Pre-Flight Check

Before running integration tests, verify:

```bash
# Java 21 available
java -version 2>&1 | grep -q "21\."

# Gradle wrapper exists and runs
./gradlew --version

# Detekt passes (zero-issue policy)
./gradlew detekt

# Previous test artifacts won't interfere
./gradlew :meshlink:jvmClean 2>/dev/null || true
```

## Test Matrix

### Group 1: Unit Tests by Subsystem

| # | Test | What It Checks | Command | Pass Criteria |
|---|------|---------------|---------|---------------|
| 1 | Crypto suite | E2E seal/unseal, Noise XX handshake, replay guard, transport cipher, trust store | `./gradlew :meshlink:jvmTest --tests "io.meshlink.crypto.*" --parallel` | All tests pass, 0 failures |
| 2 | Wire format | Encode/decode all message types, golden vectors, fuzz tests, TLV extensions | `./gradlew :meshlink:jvmTest --tests "io.meshlink.wire.*" --parallel` | All tests pass, 0 failures |
| 3 | Routing | Babel Hello/Update, feasibility condition, route cost, presence, dedup | `./gradlew :meshlink:jvmTest --tests "io.meshlink.routing.*" --parallel` | All tests pass, 0 failures |
| 4 | Transfer | Chunking, SACK, AIMD, resume, scheduler, session lifecycle | `./gradlew :meshlink:jvmTest --tests "io.meshlink.transfer.*" --parallel` | All tests pass, 0 failures |
| 5 | Dispatch | Message dispatch, inbound validation, outbound tracking | `./gradlew :meshlink:jvmTest --tests "io.meshlink.dispatch.*" --parallel` | All tests pass, 0 failures |
| 6 | Power | Power modes, battery monitor, connection limiter, tiered shedder | `./gradlew :meshlink:jvmTest --tests "io.meshlink.power.*" --parallel` | All tests pass, 0 failures |
| 7 | Config | Validation, presets, builder | `./gradlew :meshlink:jvmTest --tests "io.meshlink.config.*" --parallel` | All tests pass, 0 failures |
| 8 | Utilities | Rate limiter, circuit breaker, pause manager, hex util, compressor | `./gradlew :meshlink:jvmTest --tests "io.meshlink.util.*" --parallel` | All tests pass, 0 failures |

### Group 2: Integration Tests (End-to-End via VirtualMeshTransport)

| # | Test | What It Checks | Command | Pass Criteria |
|---|------|---------------|---------|---------------|
| 9 | Full integration suite | 50+ E2E scenarios: discovery, handshake, direct/broadcast/routed messaging, delivery ACK, chunking, pause/resume, lifecycle, diagnostics | `./gradlew :meshlink:jvmTest --tests "io.meshlink.MeshIntegrationTest" --parallel` | All 50+ tests pass |
| 10 | Stress tests | Concurrent sends, large meshes, rapid connect/disconnect | `./gradlew :meshlink:jvmTest --tests "io.meshlink.StressTest" --parallel` | All tests pass within timeout |
| 11 | Large-scale mesh | Multi-hop routing with 10+ peers | `./gradlew :meshlink:jvmTest --tests "io.meshlink.LargeScaleMeshTest" --parallel` | All tests pass |
| 12 | Festival simulation | Real-world scenario with many peers, mixed power modes | `./gradlew :meshlink:jvmTest --tests "io.meshlink.FestivalMeshSimulationTest" --parallel` | All tests pass |
| 13 | Compression integration | Compress → encrypt → chunk → reassemble → decrypt → decompress | `./gradlew :meshlink:jvmTest --tests "io.meshlink.CompressionIntegrationTest" --parallel` | All tests pass |
| 14 | Rate limiting suite | Per-sender, per-neighbor, aggregate rate limits under load | `./gradlew :meshlink:jvmTest --tests "io.meshlink.RateLimitingSuiteTest" --parallel` | All tests pass |
| 15 | Transfer round-trip | Chunking, SACK, AIMD, resume, session lifecycle end-to-end | `./gradlew :meshlink:jvmTest --tests "io.meshlink.transfer.TransferRoundTripTest" --parallel` | All tests pass |
| 16 | Tutorial test | End-to-end tutorial flow (new user experience) | `./gradlew :meshlink:jvmTest --tests "io.meshlink.TutorialTest" --parallel` | All tests pass |

### Group 3: Cross-Platform Compilation

| # | Test | What It Checks | Command | Pass Criteria |
|---|------|---------------|---------|---------------|
| 17 | Android compile | Android AAR compiles | `./gradlew :meshlink:compileAndroidMain` | BUILD SUCCESSFUL |
| 18 | Sample Android | Sample app builds | `./gradlew :meshlink-sample:android:assembleDebug` | BUILD SUCCESSFUL |
| 19 | Sample JVM | JVM sample builds | `./gradlew :meshlink-sample:jvm:build` | BUILD SUCCESSFUL |

### Group 4: Platform-Specific Tests (macOS only)

| # | Test | What It Checks | Command | Pass Criteria |
|---|------|---------------|---------|---------------|
| 20 | iOS simulator | Full test suite on iOS simulator | `./gradlew :meshlink:iosSimulatorArm64Test` | All tests pass |
| 21 | macOS native | Full test suite on macOS | `./gradlew :meshlink:macosArm64Test` | All tests pass |

## Full Suite Quick Command

```bash
# Run everything on JVM (fastest, ~30s)
./gradlew :meshlink:jvmTest --parallel

# Run detekt + JVM tests + Android compile (CI-equivalent)
./gradlew detekt :meshlink:jvmTest --parallel :meshlink:compileAndroidMain
```

## Post-Run Verification Checklist

For each test group:

1. **Exit code:** `BUILD SUCCESSFUL` (not `BUILD FAILED`)
2. **Test count:** Check the report summary — no tests skipped unexpectedly
3. **HTML report:** Open `meshlink/build/reports/tests/jvmTest/index.html`
4. **Zero failures AND zero errors** in the summary line
5. **No `@Ignore` or `@Disabled` tests** that should be active

## Execution UX

### Phase 1: The Plan

Before running anything, show the test plan:

```
## Integration Test Plan

**Pre-flight:** Checking Java 21, Gradle, detekt
**Tests to run:**

| # | Test | What It Checks | Est. Time |
|---|------|---------------|-----------|
| 1-8 | Unit tests (8 subsystems) | Per-module correctness | ~15s |
| 9-14 | Integration tests (6 suites) | End-to-end flows | ~20s |
| 15-17 | Compilation checks | Cross-platform builds | ~30s |

**Total:** 21 checks, estimated ~2 minutes (JVM only)
```

### Phase 2: Progress

```
✓ Pre-flight: Java 21, Gradle 9.4, detekt — PASS
✓ Group 1: Crypto (42 tests) — PASS (3.1s)
✓ Group 1: Wire format (38 tests) — PASS (2.4s)
✓ Group 1: Routing (29 tests) — PASS (1.8s)
⧗ Group 2: Integration (50+ tests)... running
```

### Phase 3: Results

```
## Results

| # | Test | Result | Tests | Time |
|---|------|--------|-------|------|
| 1 | Crypto | ✓ PASS | 42/42 | 3.1s |
| 2 | Wire | ✓ PASS | 38/38 | 2.4s |
| ... | | | | |

**Passed:** 21/21 | **Failed:** 0/21

**Recommendation:** SHIP IT
```

Save detailed results to `quality/results/YYYY-MM-DD-integration.md`.

## Reporting

Save results to `quality/results/YYYY-MM-DD-integration.md`:

### Summary Table
| Check | Result | Test Count | Time | Notes |
|-------|--------|-----------|------|-------|
| Crypto suite | PASS/FAIL | N/N | Xs | |
| ... | | | | |

### Detailed Findings
Specific failures, unexpected test skips, performance anomalies.

### Recommendation
SHIP IT / FIX FIRST / NEEDS INVESTIGATION
