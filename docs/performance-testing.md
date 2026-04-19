# How to Run Performance Tests

This guide covers how to run performance regression tests, verify budgets, and conduct profiling passes for the MeshLink library.

---

## Quick Reference

```bash
# Run all tests (JVM, parallel)
./gradlew :meshlink:jvmTest --parallel

# Run performance budget tests only
./gradlew :meshlink:jvmTest --tests "io.meshlink.PerformanceBudgetTest" --parallel

# Run stress / integration tests
./gradlew :meshlink:jvmTest --tests "io.meshlink.StressTest" --parallel
./gradlew :meshlink:jvmTest --tests "io.meshlink.MeshIntegrationTest" --parallel
./gradlew :meshlink:jvmTest --tests "io.meshlink.LargeScaleMeshTest" --parallel

# Run all platform tests after a commonMain change
./gradlew :meshlink:jvmTest --parallel                          # JVM
./gradlew :meshlink:macosArm64Test                               # macOS (Apple Silicon)
./gradlew :meshlink:linuxX64Test --parallel                      # Linux x64
./gradlew :meshlink:compileAndroidMain                           # Android (compile check)
./gradlew :meshlink:compileKotlinIosArm64                        # iOS (compile check, macOS only)
```

---

## Performance Budget Tests

The `PerformanceBudgetTest` class contains hard assertions that run in CI on every PR. These tests validate **structural properties** rather than wall-clock timing (which is too noisy on shared CI runners).

### What's covered

| Subsystem | Budget Test | What it asserts |
|-----------|------------|-----------------|
| `RoutingTable` | State plateau after churn | `size()` shrinks after `removeRoute()` calls |
| `RoutingTable` | Lookup correctness under load | `bestRoute()` returns correct result across 500 destinations × 3 hops |
| `RoutingTable` | Bounded by `maxDestinations` | Table size stays ≤ configured cap |
| `DeliveryPipeline` | No growth after ACKs | `pendingCount == 0` after register + ACK cycles |
| `DeliveryPipeline` | Tombstone prevents resurrection | Failed messages stay tombstoned, late ACKs don't re-create state |
| `DeliveryPipeline` | Replay guard eviction | Guards bounded by `replayGuardMaxEntries` |
| `TransferEngine` | Outbound sweep | All stale transfers removed after timeout |
| `TransferEngine` | Inbound sweep | All stale reassemblies removed after timeout |
| `TransferEngine` | Chunking correctness | Chunk data matches original payload slices |
| `L2capManager` | Channel caching | Factory called once per peer, cached on re-open |
| `L2capManager` | Per-peer isolation | Different peers get separate channels |
| `L2capManager` | Circuit breaker | Factory not called after breaker trips |
| Cross-subsystem | Full lifecycle | Zero pending/outbound/inbound after 100 send-confirm cycles |

### Adding new budget tests

1. Add a `@Test` method in `PerformanceBudgetTest.kt`
2. Assert a **structural invariant** (map size, count, bounded growth) — not timing
3. Use the existing `key(Int)` / `peerId(Int)` helpers for synthetic IDs
4. Ensure the test is deterministic — use injected clocks, no real delays

---

## When to Run Performance Tests

**Always run the full test suite** when changing any of these `commonMain` packages:

- `io.meshlink.engine` — MeshEngine, TransportSender
- `io.meshlink.delivery` — DeliveryPipeline
- `io.meshlink.transfer` — TransferEngine, CutThroughBuffer
- `io.meshlink.routing` — RoutingTable, RoutingEngine, RouteCoordinator
- `io.meshlink.transport` — L2capManager, BleAutoRecovery
- `io.meshlink.crypto` — SecurityEngine, NoiseKSealer

The PR template includes a **Performance Checklist** section that is required for hot-path changes.

---

## Weekly / Per-Release Profiling Checklist

Run this checklist once per week or before every release:

### JVM (required)

- [ ] Run `./gradlew :meshlink:jvmTest -Pmeshlink.test.iterations=100 --parallel`
- [ ] Run Java Flight Recorder on `StressTest` and `LargeScaleMeshTest`:
  ```bash
  # Enable JFR in test JVM
  ./gradlew :meshlink:jvmTest --tests "io.meshlink.StressTest" \
    -Dorg.gradle.jvmargs="-XX:StartFlightRecording=filename=stress.jfr,duration=60s"
  ```
- [ ] Open `stress.jfr` in JDK Mission Control — verify:
  - No growing heap trend after initial warmup
  - No hot allocation sites in `DeliveryPipeline`, `RoutingTable`, or `TransferEngine`
  - GC pause times < 50ms

### Android (one device)

- [ ] Build and install debug APK: `./gradlew :meshlink-sample:android:installDebug`
- [ ] Launch the sample app, start mesh, discover 2+ peers
- [ ] Open **Android Studio Profiler** → Memory tab:
  - Verify heap plateaus after initial mesh setup
  - No growing `HashMap` or `ArrayDeque` instances in mesh packages
- [ ] Open **CPU Profiler** → record 30s of mesh traffic:
  - No hot loops in `MeshEngine.processInbound`
  - `RoutingTable.bestRoute()` < 1ms per call

### iOS / macOS (one device or simulator)

- [ ] Build and run the sample app via Xcode
- [ ] Open **Xcode Instruments** → Allocations:
  - Filter to `MeshLink` framework allocations
  - Verify steady-state allocation rate after warmup
- [ ] Open **Time Profiler**:
  - No CPU spikes in `L2capManager.openChannel`
  - Pause/resume cycles complete within 100ms

---

## Recommended Profiling Tools

| Purpose | Tool | Platform |
|---------|------|----------|
| JVM heap & GC analysis | Java Flight Recorder + JDK Mission Control | JVM |
| JVM allocation profiling | `async-profiler` with alloc mode | JVM |
| Android memory | Android Studio Profiler (Memory tab) | Android |
| Android CPU | Android Studio Profiler (CPU tab) / Perfetto | Android |
| iOS/macOS memory | Xcode Instruments → Allocations | Apple |
| iOS/macOS CPU | Xcode Instruments → Time Profiler | Apple |
| iOS/macOS points of interest | Xcode Instruments → Points of Interest | Apple |
| CI benchmark trending | Upload JSON/CSV artifacts per commit | All |

---

## CI Integration

Performance budget tests run as a separate CI job (`perf-regression`) in `.github/workflows/ci.yml`. This job:

1. Runs after the `lint` job passes
2. Executes `PerformanceBudgetTest` with `--parallel`
3. Uploads JUnit XML results as artifacts
4. Reports results via the `mikepenz/action-junit-report` action

If a performance budget test fails, the PR is blocked from merging.

---

## Findings Report

The performance findings report lives at `.pi/performance-report.md`. Keep it updated:

- Mark mitigated items (e.g., PERF-002 already handled by `sweepStaleOutbound()`)
- Add new findings when profiling reveals issues
- Reference the PERF-xxx ID in commit messages and PR descriptions
