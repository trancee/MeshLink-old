# MeshLink Documentation

Welcome to the MeshLink documentation. Each document serves a specific purpose
— use this guide to find what you need.

> **New to MeshLink?** Start with the
> [Tutorial: Build Your First Mesh Chat](tutorial.md) — no hardware required.

---

## Documentation Map

MeshLink documentation follows the
[Diátaxis](https://diataxis.fr/) framework — four quadrants organized by
purpose:

|                 | Learning / Studying      | Working / Coding         |
|-----------------|--------------------------|---------------------------|
| **Practical**   | 📘 [Tutorials](#-learn-tutorials) | 🔧 [How-to Guides](#-solve-how-to-guides) |
| **Theoretical** | 💡 [Explanation](#-understand-explanation) | 📖 [Reference](#-look-up-reference) |

### Reading Paths

- **"I'm integrating MeshLink into my app"** → [Tutorial](tutorial.md) → [Integration Guide](integration-guide.md) → [API Reference](api-reference.md)
- **"I'm debugging a mesh issue"** → [How to Debug](how-to-debug.md) → [How to Monitor](how-to-monitor.md) → [API Reference § Diagnostics](api-reference.md#diagnostics)
- **"I want to understand how MeshLink works"** → [Design](design.md) → [Diagrams](diagrams.md) → [Wire Format Spec](wire-format-spec.md)
- **"I'm evaluating MeshLink for my project"** → [README](../README.md) → [Design](design.md) → [Threat Model](threat-model.md) → [Best Practices](best-practices.md)
- **"I'm contributing to MeshLink"** → [Design](design.md) → [Wire Format Spec](wire-format-spec.md) → [AGENTS.md](../AGENTS.md)

---

## Quick Reference

| I want to… | Start here |
|------------|------------|
| **Get started with MeshLink** | [Tutorial](tutorial.md) |
| **Solve a specific integration problem** | [Integration Guide](integration-guide.md) |
| **Set up monitoring and alerting** | [How to Monitor](how-to-monitor.md) |
| **Look up an API, type, or config field** | [API Reference](api-reference.md) |
| **Understand why MeshLink works the way it does** | [Design](design.md) |

---

## Documents by Purpose

### 📘 Learn (Tutorials)

Step-by-step lessons for newcomers. Follow them start to finish.

| Document | Description |
|----------|-------------|
| [Tutorial: Build Your First Mesh Chat](tutorial.md) | Create two virtual peers, discover each other, exchange encrypted messages, and track delivery — no BLE hardware required. |

### 🔧 Solve (How-to Guides)

Problem-oriented recipes. Jump to the section you need.

| Document | Description |
|----------|-------------|
| [Integration Guide](integration-guide.md) | Set up dependencies, configure MeshLink, send/receive messages, wire encryption, and handle errors. |
| [How to Monitor & Alert](how-to-monitor.md) | Set up diagnostic event monitoring, health snapshots, threshold-based alerting, memory management, and incident response. |
| [How to Manage Power Modes](how-to-power-management.md) | Report battery state, tune power tiers, override automatic modes, and understand chunk size adaptation. |
| [How to Debug Mesh Issues](how-to-debug.md) | Diagnose common problems: messages not arriving, delivery ACKs missing, buffer pressure, encryption failures. |
| [How to Test with VirtualMeshTransport](how-to-test.md) | Write automated tests using the in-memory BLE simulator — packet loss, latency, topology changes, multi-hop routing. |
| [How to Implement a Custom Transport](how-to-custom-transport.md) | Replace BLE with WiFi Direct, TCP, or any other communication layer by implementing the `BleTransport` interface. |
| [How to Run Performance Tests](performance-testing.md) | Run performance budget tests, profiling checklists, and CI integration for regression prevention. |

### 📖 Look Up (Reference)

Technical descriptions of the machinery. Use as a dictionary.

| Document | Description |
|----------|-------------|
| [API Reference](api-reference.md) | Complete public API surface: `MeshLinkApi`, `MeshLinkConfig` (50+ fields), model classes, diagnostics, extension points. |
| [Wire Format Spec](wire-format-spec.md) | Byte-level binary protocol specification for all 12 message types, BLE advertisement payload, and Noise XX handshake payload. |
| [Diagrams](diagrams.md) | 14 Mermaid diagrams: state machines, sequence diagrams, architecture overviews, message pipelines, wire format layouts. |
| [Protocol Sequence Diagrams](protocol-diagrams.md) | Mermaid sequence diagrams for Noise XX handshake, Noise K encryption, and multi-hop message lifecycle. |
| [Platform Notes](platform-notes.md) | Platform-specific BLE behavior: Android permissions, GATT quirks, iOS background limits, L2CAP wiring per platform. |
| [Integration Test Scenarios](integration-tests.feature) | Gherkin specification of all 50+ integration tests — living documentation mapped 1:1 to test methods. |

### 💡 Understand (Explanation)

Background knowledge and design rationale. Read when you want to know *why*.

| Document | Description |
|----------|-------------|
| [Design](design.md) | Authoritative architecture document (12 sections). Covers transport, routing, security, power management, and every major design decision with rationale. |
| [Threat Model](threat-model.md) | STRIDE-A security analysis: 10 threats, 8 FIND findings, attacker model, trust boundaries, remediation status. |
| [Best Practices](best-practices.md) | Production deployment guidance — why specific configuration choices matter for performance, security, and resource management. |
| [Compression Analysis](compression-analysis.md) | Why raw DEFLATE (RFC 1951) — evaluation of 5 compression RFCs against MeshLink's constraints. |
| [Routing Protocol Analysis](routing-protocol-analysis.md) | Why Babel (RFC 8966) — evaluation of 7 routing RFCs for BLE mesh networking. |

---

## Terminology

MeshLink uses precise domain language. See
[UBIQUITOUS_LANGUAGE.md](../UBIQUITOUS_LANGUAGE.md) for the full glossary.
Key terms: **Peer** (not "node"), **Neighbor** (1-hop BLE range),
**Broadcast** (mesh message) vs. **Advertisement** (BLE packet).
