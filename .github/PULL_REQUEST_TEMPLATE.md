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

## Security Review

> **Required when touching `commonMain` trust, crypto, or identity paths** (engine handlers, SecurityEngine, TrustStore, InboundValidator, MeshEngine dispatch).
> Skip this section for documentation, CI, or sample-only changes.

- [ ] Attacker-controlled key material is never the sole input to signature acceptance
- [ ] No unsigned data (route-propagated keys, peer-supplied IDs) is used as trusted identity
- [ ] New mutable maps/collections have documented sweep or eviction paths
- [ ] Wire-format changes are backward-compatible with existing peers
- [ ] `docs/threat-model.md` and `docs/design.md` updated if trust model changed

<details>
<summary>What qualifies as a trust-path change?</summary>

Any change that:
- Modifies signature verification in `InboundValidator`, `MeshEngine`, or `SecurityEngine`
- Changes how peer identity is pinned, rotated, or verified
- Alters broadcast, ACK, or rotation acceptance logic
- Adds new long-lived mutable state to `DeliveryPipeline`, `RoutingEngine`, `TransferEngine`, or `L2capManager`

See `docs/threat-model.md` for the full threat model.
</details>

## Platform Verification

> For `commonMain` changes, verify on all affected platforms:

- [ ] JVM: `./gradlew :meshlink:jvmTest --parallel`
- [ ] macOS: `./gradlew :meshlink:macosArm64Test` (if on macOS)
- [ ] Linux: `./gradlew :meshlink:linuxX64Test` (if on Linux)
- [ ] Android: `./gradlew :meshlink:compileAndroidMain` (compile check)
- [ ] iOS: `./gradlew :meshlink:compileKotlinIosArm64` (compile check, macOS only)
