# Docs vs. Implementation Audit — Findings

> **Audit date:** 2026-04-07
> **Tracking issue:** [#71](https://github.com/trancee/MeshLink/issues/71)
> **Scope:** All docs (`design.md`, `api-reference.md`, `wire-format-spec.md`, `integration-guide.md`, `AGENTS.md`) compared against the full codebase.

---

## Summary

| Category | Aligned | Gaps Found | Issues |
|----------|---------|------------|--------|
| Wire Format (12 message types) | ✅ All sizes, layouts, endianness match | 0 | — |
| MeshLinkApi interface | ✅ All methods/flows match api-reference.md | 0 | — |
| Config fields & validation (40+ fields, 18 rules) | ✅ All match | 0 | — |
| Security requirements (R1–R7, H1–H2) | ✅ R1–R5 and H1–H2 implemented | R6 unwired | #57 |
| E2E encryption (Noise K) | ✅ Seal/unseal pipeline works | 0 | — |
| Hop-by-hop encryption (Noise XX) | ❌ Handshake runs, no transport encryption | **Critical** | #56 |
| Routing (Babel) | ✅ Feasibility condition, retraction, Hello/Update | 0 | — |
| Power management (3-tier, hysteresis) | ✅ Core engine works | Duty cycle + limits unwired | #61, #63, #64 |
| L2CAP data plane | ❌ Abstractions exist, not integrated | **Major** | #60 |
| Persistence (replay, trust) | ❌ Classes exist, not wired | **Major** | #57 |
| Platform parity | Partial | SecureStorage missing JVM/Linux; clock not monotonic | #69, #70 |
| Compression envelope | ✅ wrap/unwrap with padding | 0 | — |
| AIMD congestion control | ✅ Window management works | 0 | — |
| Route cost calculator | ✅ RSSI + loss + freshness + stability | 0 | — |

---

## Phase 1 — Security Critical (P0/P1)

| # | Issue | Priority | Effort |
|---|-------|----------|--------|
| #56 | Hop-by-hop Noise XX transport encryption | P0 | Large |
| #57 | Wire PersistedReplayGuard + PersistedTrustStore | P0 | Medium |
| #58 | Broadcast rotation announcement in rotateIdentity() | P1 | Medium |
| #59 | Expose repinKey() on MeshLinkApi | P1 | Small |

## Phase 2 — Transport Optimization (P1/P2)

| # | Issue | Priority | Effort |
|---|-------|----------|--------|
| #60 | Integrate L2CAP into Android + iOS transports | P1 | Large |
| #61 | Integrate ScanDutyCycleController | P1 | Medium |
| #62 | BLE connection parameter negotiation | P2 | Small |
| #63 | Connection eviction priority + limits | P2 | Medium |

## Phase 3 — Completeness (P2/P3)

| # | Issue | Priority | Effort |
|---|-------|----------|--------|
| #64 | Per-power-mode concurrent transfer limits | P2 | Small |
| #65 | Tiered buffer eviction policy | P2 | Medium |
| #66 | Duplicate identity detection | P3 | Small |
| #67 | BLE error taxonomy | P3 | Small |
| #68 | Replay counter LRU eviction | P3 | Small |
| #69 | Monotonic clock on all platforms | P3 | Small |

## Phase 4 — Platform Parity (P2)

| # | Issue | Priority | Effort |
|---|-------|----------|--------|
| #70 | SecureStorage for JVM and Linux | P2 | Small-Medium |

---

## Platform Parity Matrix

| Feature | Android | Apple (iOS/macOS) | JVM | Linux |
|---------|---------|-------------------|-----|-------|
| **CryptoProvider** | JCA (33+) / PureKotlin | CryptoKit ✅ | JCA ✅ | PureKotlin |
| **SecureRandom** | java.security ✅ | SecRandomCopyBytes ✅ | java.security ✅ | /dev/urandom ✅ |
| **BleTransport** | GATT ✅ | GATT ✅ | N/A (test only) | HCI raw ✅ |
| **SecureStorage** | EncryptedSharedPrefs ✅ | Keychain ✅ | ❌ Missing | ❌ Missing |
| **BatteryMonitor** | Intent ✅ | UIDevice / IOKit ✅ | Stub (100%) | sysfs ✅ |
| **Compressor** | java.util.zip ✅ | libcompression ✅ | java.util.zip ✅ | zlib cinterop ✅ |
| **PlatformLock** | ReentrantLock ✅ | NSRecursiveLock ✅ | ReentrantLock ✅ | pthread_mutex ✅ |
| **Time (monotonic)** | ❌ Wall-clock | ❌ Wall-clock | ❌ Wall-clock | ✅ CLOCK_MONOTONIC |
| **L2CAP** | ❌ Not integrated | ❌ Not integrated | N/A | N/A |
| **Scan Duty Cycle** | ❌ Not integrated | ❌ Not integrated | N/A | ❌ Not integrated |

### Platform Differences — By Design

| Difference | Reason |
|------------|--------|
| CryptoProvider varies per platform | JVM/Android: JCA hardware acceleration. Apple: CryptoKit (Secure Enclave). Linux: no native crypto APIs → pure Kotlin. |
| JVM has no BleTransport | JVM is testing/server only; no BLE hardware access. Uses `VirtualMeshTransport`. |
| JVM BatteryMonitor stubs 100% | No standard desktop battery API; permanently locks Performance mode. |
| iOS vs macOS BatteryMonitor split | `UIDevice.batteryLevel` (iOS) vs `IOPSCopyPowerSourcesInfo` (macOS) — different Apple APIs. |
| Linux BLE uses raw HCI sockets | No BlueZ D-Bus bindings in Kotlin/Native; requires `CAP_NET_RAW` or root. |
