// MeshLinkViewModel.swift
// MeshLink iOS Sample — ViewModel managing MeshLink lifecycle and state
//
// Uses `MeshLinkFactory` to create a MeshLink instance backed by
// `IosBleTransport` (CoreBluetooth). No manual transport wiring needed.
//
// ## Kotlin/Native Swift Interop Notes
//
// | Kotlin                              | Swift (after `import MeshLink`)                 |
// |-------------------------------------|-------------------------------------------------|
// | `MeshLinkFactory.create(config)`    | `MeshLinkFactory.shared.create(config:)`        |
// | `MeshLinkConfig.smallPayloadLowLatency()` | `MeshLinkConfig.companion.smallPayloadLowLatency {...}` |
// | `PeerEvent.Found`                   | `PeerEvent.Found`                               |
// | `PeerEvent.Lost`                    | `PeerEvent.Lost`                                |
// | `Flow<T>.collect { ... }`           | Manual `FlowCollector` wrapper (see below)      |
// | `ByteArray`                         | `KotlinByteArray`                               |

import Foundation
import MeshLink
import os.log

// MARK: - Peer Info

struct PeerInfo: Identifiable, Equatable {
    let id: String
    var rssi: Int
    var lastSeen: Date
    var firstSeen: Date

    var shortId: String { String(id.prefix(4)) }

    var signalQuality: Double {
        let clamped = min(max(Double(rssi), -100), -30)
        return (clamped + 100) / 70
    }
}

// MARK: - Diagnostic Entry

struct DiagnosticEntry: Identifiable {
    let id: String
    let code: String
    let severity: String
    let timestamp: String
    let payload: String?
}

// MARK: - Config Preset

enum ConfigPreset: String, CaseIterable, Identifiable {
    case smallPayloadLowLatency = "Chat"
    case largePayloadHighThroughput = "File Transfer"
    case minimalResourceUsage = "Power Saver"
    case minimalOverhead = "Sensor"

    var id: String { rawValue }

    func makeConfig() -> MeshLinkConfig {
        switch self {
        case .smallPayloadLowLatency:
            return MeshLinkConfig.companion.smallPayloadLowLatency { $0.diagnosticsEnabled = true }
        case .largePayloadHighThroughput:
            return MeshLinkConfig.companion.largePayloadHighThroughput { $0.diagnosticsEnabled = true }
        case .minimalResourceUsage:
            return MeshLinkConfig.companion.minimalResourceUsage { $0.diagnosticsEnabled = true }
        case .minimalOverhead:
            return MeshLinkConfig.companion.minimalOverhead { $0.diagnosticsEnabled = true }
        }
    }
}

// MARK: - ViewModel

@MainActor
final class MeshLinkViewModel: ObservableObject {

    private var diagnosticCounter = 0

    @Published var isRunning = false
    @Published var logEntries: [String] = []
    @Published var peerCount = 0
    @Published var connectedPeers = 0
    @Published var reachablePeers = 0
    @Published var powerMode = "BALANCED"
    @Published var bufferUsagePercent = 0
    @Published var activeTransfers = 0
    @Published var discoveredPeers: [PeerInfo] = []
    @Published var selectedPeerId: String?
    @Published var currentPreset: ConfigPreset = .smallPayloadLowLatency
    @Published var currentMtu: Int = 185
    @Published private(set) var maxMessageSize: Int = 10_000
    @Published private(set) var bufferCapacity: Int = 524_288
    @Published var diagnosticEntries: [DiagnosticEntry] = []

    private var meshLink: MeshLink

    init() {
        // Enable BLE debug logging — output appears in Xcode console
        IosBleTransport.companion.debugLogging = true

        let config = ConfigPreset.smallPayloadLowLatency.makeConfig()
        self.meshLink = MeshLinkFactory.shared.create(config: config)
        self.currentMtu = Int(config.mtu)
        self.maxMessageSize = Int(config.maxMessageSize)
        self.bufferCapacity = Int(config.bufferCapacity)
        startCollectingFlows()
    }

    // MARK: - Configuration

    func applyPreset(_ preset: ConfigPreset) {
        let wasRunning = isRunning
        if wasRunning { stopMesh() }

        currentPreset = preset
        let config = preset.makeConfig()
        meshLink = MeshLinkFactory.shared.create(config: config)
        currentMtu = Int(config.mtu)
        maxMessageSize = Int(config.maxMessageSize)
        bufferCapacity = Int(config.bufferCapacity)
        startCollectingFlows()
        log("⚙️ Applied preset: \(preset.rawValue)")

        if wasRunning { startMesh() }
    }

    func resetToDefaults() {
        applyPreset(.smallPayloadLowLatency)
        log("⚙️ Reset to defaults")
    }

    // MARK: - Peer Selection

    func selectPeer(_ peerId: String?) {
        selectedPeerId = peerId
    }

    func peerDetail(_ peerIdHex: String) -> PeerDetail? {
        return meshLink.peerDetail(peerIdHex: peerIdHex)
    }

    // MARK: - Mesh Lifecycle

    func startMesh() {
        let result = meshLink.start()
        guard result != nil else {
            log("❌ Start failed — check Bluetooth is enabled and permissions are granted")
            return
        }
        isRunning = true
        log("🟢 Mesh started — scanning for peers via BLE")
    }

    func stopMesh() {
        meshLink.stop()
        isRunning = false
        discoveredPeers.removeAll()
        peerCount = 0
        connectedPeers = 0
        reachablePeers = 0
        activeTransfers = 0
        bufferUsagePercent = 0
        powerMode = "BALANCED"
        log("🔴 Mesh stopped")
    }

    // MARK: - Messaging

    func sendMessage(to recipientHex: String, message: String) {
        guard let recipientBytes = hexToKotlinByteArray(recipientHex) else {
            log("❌ Invalid recipient hex: \(recipientHex)")
            return
        }
        let payloadBytes = stringToKotlinByteArray(message)
        let result = meshLink.send(recipient: recipientBytes, payload: payloadBytes, priority: 0)
        if result != nil {
            log("📤 Sent to \(String(recipientHex.prefix(8)))…: \(message)")
        } else {
            log("❌ Send failed")
        }
    }

    func broadcastMessage(_ message: String) {
        let payloadBytes = stringToKotlinByteArray(message)
        let _ = meshLink.broadcast(payload: payloadBytes, maxHops: 2, priority: 0)
        log("📡 Broadcast: \(message)")
    }

    // MARK: - Flow Collection

    private func startCollectingFlows() {
        collectFlow(meshLink.messages) { [weak self] (message: Message) in
            let senderHex = kotlinByteArrayToHex(message.senderId)
            let text = kotlinByteArrayToString(message.payload)
            self?.log("📨 From \(String(senderHex.prefix(8)))…: \(text)")
        }

        collectFlow(meshLink.peers) { [weak self] (event: PeerEvent) in
            if let found = event as? PeerEvent.Found {
                let peerHex = kotlinByteArrayToHex(found.peerId)
                self?.log("🔵 Peer: \(String(peerHex.prefix(8)))…")
                self?.peerCount += 1
                let now = Date()
                let existing = self?.discoveredPeers.first { $0.id == peerHex }
                let info = PeerInfo(
                    id: peerHex,
                    rssi: Int.random(in: -85 ... -35),
                    lastSeen: now,
                    firstSeen: existing?.firstSeen ?? now
                )
                if let idx = self?.discoveredPeers.firstIndex(where: { $0.id == peerHex }) {
                    self?.discoveredPeers[idx].rssi = info.rssi
                    self?.discoveredPeers[idx].lastSeen = info.lastSeen
                } else {
                    self?.discoveredPeers.append(info)
                }
            } else if let lost = event as? PeerEvent.Lost {
                let peerHex = kotlinByteArrayToHex(lost.peerId)
                self?.log("🔴 Lost: \(String(peerHex.prefix(8)))…")
                self?.peerCount = max(0, (self?.peerCount ?? 1) - 1)
                self?.discoveredPeers.removeAll { $0.id == peerHex }
            }
        }

        collectFlow(meshLink.transferFailures) { [weak self] (failure: TransferFailure) in
            self?.log("❌ Transfer failed: \(failure.messageId)")
        }

        collectFlow(meshLink.diagnosticEvents) { [weak self] (event: DiagnosticEvent) in
            guard let self else { return }
            let emoji: String
            switch event.severity.name {
            case "WARN":  emoji = "⚠️"
            case "ERROR": emoji = "❌"
            case "FATAL": emoji = "💥"
            default:      emoji = "ℹ️"
            }
            let detail = (event.payload["message"] as? String) ?? ""
            self.log("\(emoji) [\(event.code.name)] \(detail)")
            self.diagnosticCounter += 1
            let entry = DiagnosticEntry(
                id: "\(event.monotonicMillis)-\(event.code.name)-\(self.diagnosticCounter)",
                code: event.code.name,
                severity: event.severity.name,
                timestamp: Self.formatTimestamp(event.monotonicMillis),
                payload: Self.formatPayload(event.payload)
            )
            if self.diagnosticEntries.count > 500 {
                self.diagnosticEntries.removeFirst()
            }
            self.diagnosticEntries.append(entry)
        }
    }

    // MARK: - Health

    func refreshHealth() {
        let snapshot = meshLink.meshHealth()
        connectedPeers = Int(snapshot.connectedPeers)
        reachablePeers = Int(snapshot.reachablePeers)
        powerMode = snapshot.powerMode.name
        bufferUsagePercent = Int(snapshot.bufferUtilizationPercent)
        activeTransfers = Int(snapshot.activeTransfers)
    }

    // MARK: - Logging

    private static let osLog = OSLog(subsystem: "io.meshlink.sample", category: "MeshLink")

    private func log(_ entry: String) {
        os_log("%{public}@", log: Self.osLog, type: .default, entry)
        logEntries.append(entry)
    }
    func clearLog() { logEntries.removeAll() }
    func clearDiagnostics() { diagnosticEntries.removeAll() }

    private static func formatTimestamp(_ monotonicMillis: Int64) -> String {
        let totalSeconds = monotonicMillis / 1000
        let minutes = (totalSeconds / 60) % 60
        let seconds = totalSeconds % 60
        let millis = monotonicMillis % 1000
        return String(format: "%02d:%02d.%03d", minutes, seconds, millis)
    }

    /// Converts the Kotlin `Map<String, Any>` payload to an optional display string.
    private static func formatPayload(_ payload: [String: Any]) -> String? {
        if payload.isEmpty { return nil }
        return payload.map { "\($0.key)=\($0.value)" }.joined(separator: ", ")
    }
}

// MARK: - Kotlin Flow → Swift Bridge

/// Bridges Kotlin `FlowCollector` to a Swift closure.
/// The Kotlin/Native exported name is `Kotlinx_coroutines_coreFlowCollector`.
private class SwiftFlowCollector<T: AnyObject>: Kotlinx_coroutines_coreFlowCollector {
    let callback: (T) -> Void

    init(callback: @escaping (T) -> Void) { self.callback = callback }

    func emit(value: Any?) async throws {
        if let typedValue = value as? T {
            await MainActor.run { callback(typedValue) }
        }
    }
}

private func collectFlow<T: AnyObject>(
    _ flow: Kotlinx_coroutines_coreFlow,
    callback: @escaping (T) -> Void
) {
    Task.detached {
        let collector = SwiftFlowCollector<T>(callback: callback)
        do {
            try await flow.collect(collector: collector)
        } catch {
        }
    }
}

// MARK: - Byte Array Helpers

private func hexToKotlinByteArray(_ hex: String) -> KotlinByteArray? {
    let clean = hex.replacingOccurrences(of: " ", with: "")
    guard clean.count % 2 == 0 else { return nil }
    var bytes: [UInt8] = []
    var index = clean.startIndex
    while index < clean.endIndex {
        let next = clean.index(index, offsetBy: 2)
        guard let byte = UInt8(clean[index..<next], radix: 16) else { return nil }
        bytes.append(byte)
        index = next
    }
    let kb = KotlinByteArray(size: Int32(bytes.count))
    for (i, b) in bytes.enumerated() { kb.set(index: Int32(i), value: Int8(bitPattern: b)) }
    return kb
}

private func stringToKotlinByteArray(_ string: String) -> KotlinByteArray {
    let data = Array(string.utf8)
    let kb = KotlinByteArray(size: Int32(data.count))
    for (i, b) in data.enumerated() { kb.set(index: Int32(i), value: Int8(bitPattern: b)) }
    return kb
}

private func kotlinByteArrayToHex(_ bytes: KotlinByteArray) -> String {
    (0..<bytes.size).map { String(format: "%02x", UInt8(bitPattern: bytes.get(index: $0))) }.joined()
}

private func kotlinByteArrayToString(_ bytes: KotlinByteArray) -> String {
    let data = (0..<bytes.size).map { UInt8(bitPattern: bytes.get(index: $0)) }
    return String(bytes: data, encoding: .utf8) ?? "<invalid UTF-8>"
}
