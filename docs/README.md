# MeshLink Documentation

Welcome to the MeshLink documentation. Each document serves a specific purpose
— use this guide to find what you need.

---

## Quick Reference

| I want to… | Start here |
|------------|------------|
| **Get started with MeshLink** | [Tutorial](tutorial.md) |
| **Solve a specific integration problem** | [Integration Guide](integration-guide.md) |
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
| [How to Debug Mesh Issues](how-to-debug.md) | Diagnose common problems: messages not arriving, delivery ACKs missing, buffer pressure, encryption failures. |
| [How to Test with VirtualMeshTransport](how-to-test.md) | Write automated tests using the in-memory BLE simulator — packet loss, latency, topology changes, multi-hop routing. |
| [How to Implement a Custom Transport](how-to-custom-transport.md) | Replace BLE with WiFi Direct, TCP, or any other communication layer by implementing the `BleTransport` interface. |

### 📖 Look Up (Reference)

Technical descriptions of the machinery. Use as a dictionary.

| Document | Description |
|----------|-------------|
| [API Reference](api-reference.md) | Complete public API surface: `MeshLinkApi`, `MeshLinkConfig` (50+ fields), model classes, diagnostics, extension points. |
| [Wire Format Spec](wire-format-spec.md) | Byte-level binary protocol specification for all 12 message types, BLE advertisement payload, and Noise XX handshake payload. |
| [Diagrams](diagrams.md) | 14 Mermaid diagrams: state machines, sequence diagrams, architecture overviews, message pipelines, wire format layouts. |
| [Platform Notes](platform-notes.md) | Platform-specific BLE behavior: Android permissions, GATT quirks, iOS background limits, L2CAP wiring per platform. |

### 💡 Understand (Explanation)

Background knowledge and design rationale. Read when you want to know *why*.

| Document | Description |
|----------|-------------|
| [Design](design.md) | Authoritative architecture document (12 sections). Covers transport, routing, security, power management, and every major design decision with rationale. |
| [Threat Model](threat-model.md) | STRIDE-A security analysis: 10 threats, 8 FIND findings, attacker model, trust boundaries, remediation status. |
| [Compression Analysis](compression-analysis.md) | Why raw DEFLATE (RFC 1951) — evaluation of 5 compression RFCs against MeshLink's constraints. |
| [Routing Protocol Analysis](routing-protocol-analysis.md) | Why Babel (RFC 8966) — evaluation of 7 routing RFCs for BLE mesh networking. |

---

## Terminology

MeshLink uses precise domain language. See
[UBIQUITOUS_LANGUAGE.md](../UBIQUITOUS_LANGUAGE.md) for the full glossary.
Key terms: **Peer** (not "node"), **Neighbor** (1-hop BLE range),
**Broadcast** (mesh message) vs. **Advertisement** (BLE packet).
