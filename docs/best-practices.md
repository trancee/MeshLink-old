# MeshLink Best Practices

Production deployment guidance — *why* specific configuration choices matter
for performance, security, and resource management.

> **How to read this document:** This is an **Explanation** document. It answers
> *why* certain practices are recommended. For *how* to implement them, see the
> linked How-to guides. For *what* the API looks like, see the
> [API Reference](api-reference.md).

---

## General

- **Validate config at development time** — call `config.validate()` during
  development. MeshLink validates at construction time, but explicit validation
  surfaces constraint violations early (e.g., MTU below chunk header size).

- **Collect all flows before `start()`** — launch collectors for `messages`,
  `peers`, `transferFailures`, and `diagnosticEvents` before calling `start()`.
  Flows are hot streams with `DROP_OLDEST` overflow — late collectors miss
  events.

- **Use presets as a starting point** — the four
  [configuration presets](api-reference.md#presets) encode tested combinations
  for common scenarios. Override individual fields rather than building from
  scratch.

---

## Performance

- **Set `maxHops` realistically** — the default is 10, which allows deep mesh
  chains but adds latency and radio overhead per hop. For chat apps on a local
  mesh (campus, festival), 3–5 hops covers practical BLE range (~150–500m)
  with much lower tail latency.

- **Tune route cache TTL** — `routeCacheTtlMillis` controls how long
  discovered routes are cached before requiring a fresh Update. Increase for
  stable meshes (office building, fixed sensors) to reduce routing overhead.
  Decrease for highly mobile meshes (runners, vehicles) where topology
  changes frequently.

- **Report battery state** — call `updateBattery()` on platform battery-change
  broadcasts. Without battery reports, MeshLink defaults to BALANCED mode and
  cannot optimize scan duty cycle or chunk sizes. See
  [How to Manage Power Modes](how-to-power-management.md).

- **Sweep periodically** — call `sweepStaleTransfers()` and
  `sweepStaleReassemblies()` on a timer (e.g., every 30–60 seconds). Without
  sweeping, stale transfers accumulate and consume buffer capacity. See
  [How to Monitor § Memory Management](how-to-monitor.md#memory-management).

---

## Security

- **Always provide a `CryptoProvider` in production** — without it, `start()`
  fails by default (`requireEncryption = true`). Plaintext mode exists for
  testing only; see [Threat Model § TM-002](threat-model.md) for the risk
  analysis.

- **Use `TrustMode.STRICT` for high-security deployments** — the default
  `STRICT` mode rejects peers whose public key changes until explicit
  `repinKey()`. `SOFT_REPIN` accepts key changes silently, which is convenient
  but vulnerable to key substitution attacks.

- **Verify peers on first contact** — TOFU (Trust-On-First-Use) trusts the
  first key it sees. Call `peerFingerprint()` and display the 12-digit safety
  number for out-of-band comparison (e.g., show on screen, read aloud). This
  is the only way to detect a MitM at first contact.

- **Monitor `keyChanges`** — alert users when a peer's key changes unexpectedly.
  Legitimate causes: app reinstall, identity rotation. Illegitimate: key
  compromise, Sybil attack.

- **Enable padding for privacy-sensitive deployments** — set
  `paddingBlockSize = 64` to pad payloads to block boundaries before E2E
  encryption. Without padding, ciphertext size reveals payload size, enabling
  traffic analysis (distinguishing short sensor readings from longer chat
  messages).

- **Tune rate limiting** — `rateLimitMaxSends` and `broadcastRateLimitPerMin`
  bound outbound traffic. Adjust for your use case; overly aggressive limits
  cause `RATE_LIMIT_HIT` diagnostics during burst traffic (e.g., initial
  sync). Set to `0` to disable (not recommended for production).

- **Use `cryptoDispatcher = Dispatchers.Default`** in production — offloads
  Noise K seal/unseal to a background thread pool, preventing crypto
  operations from blocking the main/UI thread.

---

## Resource Management

- **Set `pendingMessageTtlMillis`** — pending messages (queued while waiting
  for route discovery) consume buffer space. Without a TTL, they accumulate
  indefinitely if the destination is permanently unreachable.

- **Monitor `bufferUtilizationPercent`** — the
  [MeshHealthSnapshot](api-reference.md#meshhealthsnapshot) reports buffer
  usage. React before hitting 100% — at capacity, new messages are rejected
  with `Result.failure`. Set up threshold-based alerting via
  [How to Monitor](how-to-monitor.md#threshold-based-alerting).

- **Handle `BUFFER_PRESSURE` diagnostics** — shed load or pause sending when
  buffer is above 80%. `shedMemoryPressure()` aggressively frees memory by
  evicting stale transfers, expired pending messages, and low-priority
  buffered data.

- **Configure `circuitBreakerMaxFailures`** — the circuit breaker
  automatically stops sending to peers that fail repeatedly (default: 5
  consecutive failures → circuit open for 60 seconds). This prevents wasting
  radio time on broken links. Tune lower for latency-sensitive apps, higher
  for lossy environments.

---

## Further Reading

- [Integration Guide](integration-guide.md) — step-by-step setup and
  configuration recipes
- [How to Monitor & Alert](how-to-monitor.md) — diagnostic monitoring and
  incident response
- [API Reference § Configuration](api-reference.md#fields) — all 50+
  config fields with defaults
- [Design](design.md) — architecture rationale behind these recommendations
- [Threat Model](threat-model.md) — full security analysis motivating the
  security practices above
