## Description

<!-- Brief summary of the change and why it's needed. -->

## Type of Change

- [ ] Bug fix (non-breaking change that fixes an issue)
- [ ] New feature (non-breaking change that adds functionality)
- [ ] Breaking change (fix or feature that would cause existing functionality to not work as expected)
- [ ] Refactoring (no functional changes, no API changes)
- [ ] Documentation update
- [ ] CI / build / tooling

## Testing Done

- [ ] All existing tests pass: `./gradlew :meshlink:jvmTest --parallel`
- [ ] New tests added for changed functionality
- [ ] Sample app tests pass: `./gradlew meshlink-sample:shared:jvmTest`

## Performance Checklist

> **Required when touching `commonMain` hot paths** (engine, delivery, routing, transfer, transport, crypto).
> Skip this section for documentation, CI, or sample-only changes.

- [ ] Performance regression tests pass: `./gradlew :meshlink:jvmTest --tests "io.meshlink.PerformanceBudgetTest" --parallel`
- [ ] No new unbounded collections (`MutableMap`, `MutableList`) without sweep/eviction
- [ ] No new `Sequence.chunked().map { it.toByteArray() }` patterns (use `copyOfRange` instead)
- [ ] Profiling notes or benchmark output attached (if applicable)

<details>
<summary>When to attach profiling notes</summary>

Attach profiling output when your change:
- Modifies a loop or collection in `MeshEngine`, `DeliveryPipeline`, `TransferEngine`, `RoutingTable`, or `L2capManager`
- Changes flow emission semantics (e.g., `emit()` → `tryEmit()`)
- Adds new per-peer or per-message state

Use the tools documented in [docs/performance-testing.md](../docs/performance-testing.md).
</details>

## Platform Verification

> For `commonMain` changes, verify on all affected platforms:

- [ ] JVM: `./gradlew :meshlink:jvmTest --parallel`
- [ ] macOS: `./gradlew :meshlink:macosArm64Test` (if on macOS)
- [ ] Linux: `./gradlew :meshlink:linuxX64Test` (if on Linux)
- [ ] Android: `./gradlew :meshlink:compileAndroidMain` (compile check)
- [ ] iOS: `./gradlew :meshlink:compileKotlinIosArm64` (compile check, macOS only)
