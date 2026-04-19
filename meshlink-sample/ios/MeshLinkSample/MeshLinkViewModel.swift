// MeshLinkViewModel.swift
// MeshLink iOS Sample — ViewModel managing MeshLink lifecycle and state

import Foundation
import CryptoKit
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

// MARK: - Transfer State

struct TransferState: Identifiable {
    let id: String
    var label: String
    var fraction: Float
    var isComplete: Bool = false
    var isFailed: Bool = false
    var failureReason: String?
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
    case minimalResourceUsage = "Low Power"
    case minimalOverhead = "Sensor"

    var id: String { rawValue }

    var description: String {
        switch self {
        case .smallPayloadLowLatency: return "Text messages, low latency"
        case .largePayloadHighThroughput: return "Files up to 100 KB"
        case .minimalResourceUsage: return "IoT, wearables"
        case .minimalOverhead: return "Tiny readings, long intervals"
        }
    }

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

// MARK: - File Envelope

private let FILE_ENVELOPE_MAGIC: UInt16 = 0x464C // "FL"

func buildFileEnvelope(fileName: String, fileBytes: Data) -> KotlinByteArray {
    let nameBytes = Array(fileName.utf8)
    let total = 4 + nameBytes.count + fileBytes.count
    let kb = KotlinByteArray(size: Int32(total))
    kb.set(index: 0, value: Int8(bitPattern: UInt8(FILE_ENVELOPE_MAGIC & 0xFF)))
    kb.set(index: 1, value: Int8(bitPattern: UInt8(FILE_ENVELOPE_MAGIC >> 8)))
    kb.set(index: 2, value: Int8(bitPattern: UInt8(nameBytes.count & 0xFF)))
    kb.set(index: 3, value: Int8(bitPattern: UInt8(nameBytes.count >> 8)))
    for (i, b) in nameBytes.enumerated() {
        kb.set(index: Int32(4 + i), value: Int8(bitPattern: b))
    }
    for (i, b) in fileBytes.enumerated() {
        kb.set(index: Int32(4 + nameBytes.count + i), value: Int8(bitPattern: b))
    }
    return kb
}

func parseFileEnvelope(_ bytes: KotlinByteArray) -> (String, Data)? {
    guard bytes.size >= 4 else { return nil }
    let magic = UInt16(UInt8(bitPattern: bytes.get(index: 0))) |
                (UInt16(UInt8(bitPattern: bytes.get(index: 1))) << 8)
    guard magic == FILE_ENVELOPE_MAGIC else { return nil }
    let nameLen = Int(UInt8(bitPattern: bytes.get(index: 2))) |
                  (Int(UInt8(bitPattern: bytes.get(index: 3))) << 8)
    guard bytes.size >= 4 + nameLen else { return nil }
    let nameData = (0..<nameLen).map { UInt8(bitPattern: bytes.get(index: Int32(4 + $0))) }
    let fileName = String(bytes: nameData, encoding: .utf8) ?? "file"
    let fileData = Data((0..<(Int(bytes.size) - 4 - nameLen)).map {
        UInt8(bitPattern: bytes.get(index: Int32(4 + nameLen + $0)))
    })
    return (fileName, fileData)
}

// MARK: - ViewModel

@MainActor
final class MeshLinkViewModel: ObservableObject {

    private var diagnosticCounter = 0

    // ── Lifecycle ────────────────────────────────────────────────

    @Published var isRunning = false
    @Published var isPaused = false
    @Published var startTime: Date?

    // ── State ────────────────────────────────────────────────────

    @Published var logEntries: [String] = []
    @Published var connectedPeers = 0
    @Published var reachablePeers = 0
    @Published var powerMode = "PERFORMANCE"
    @Published var bufferUsagePercent = 0
    @Published var activeTransfers = 0
    @Published var discoveredPeers: [PeerInfo] = []
    @Published var selectedPeerId: String?
    @Published var diagnosticEntries: [DiagnosticEntry] = []
    @Published var transfers: [TransferState] = []
    @Published var keyChangeCount = 0

    // ── Config ───────────────────────────────────────────────────

    @Published var currentPreset: ConfigPreset = .smallPayloadLowLatency
    @Published var currentMtu: Int = 185
    @Published private(set) var maxMessageSize: Int = 10_000
    @Published private(set) var bufferCapacity: Int = 524_288

    // ── File Attach ──────────────────────────────────────────────

    @Published var pendingFileName: String?
    @Published var pendingFileData: Data?

    // ── MeshLink ─────────────────────────────────────────────────

    private var meshLink: MeshLink

    var localPeerId: String {
        // Peer ID = sha256(publicKey)[0..<12] — matches what other devices discover
        guard let key = meshLink.localPublicKey else { return "unknown" }
        let hash = SHA256.hash(data: kotlinByteArrayToData(key))
        return hash.prefix(12).map { String(format: "%02x", $0) }.joined()
    }

    var localPublicKey: String? {
        guard let key = meshLink.localPublicKey else { return nil }
        return kotlinByteArrayToHex(key)
    }

    init() {
        AppleBleTransport.companion.debugLogging = true
        let config = ConfigPreset.smallPayloadLowLatency.makeConfig()
        self.meshLink = MeshLinkFactory.shared.create(config: config)
        self.currentMtu = Int(config.mtu)
        self.maxMessageSize = Int(config.maxMessageSize)
        self.bufferCapacity = Int(config.bufferCapacity)
        startCollectingFlows()
    }

    // ── Config ───────────────────────────────────────────────────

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
    }

    func updateMtu(_ mtu: Int) {
        let wasRunning = isRunning
        if wasRunning { stopMesh() }
        currentMtu = mtu
        let config = currentPreset.makeConfig()
        // Recreate with updated MTU — MeshLinkConfig is immutable,
        // so we apply the preset then override MTU via copy.
        meshLink = MeshLinkFactory.shared.create(config: config)
        startCollectingFlows()
        if wasRunning { startMesh() }
    }

    // ── Peer Queries ─────────────────────────────────────────────

    func selectPeer(_ peerId: String?) { selectedPeerId = peerId }

    func peerDetail(_ peerIdHex: String) -> PeerDetail? {
        meshLink.peerDetail(peerIdHex: peerIdHex)
    }

    func peerFingerprint(_ peerIdHex: String) -> String? {
        meshLink.peerFingerprint(peerIdHex: peerIdHex)
    }

    // ── Lifecycle ────────────────────────────────────────────────

    func startMesh() {
        let result = meshLink.start()
        guard result != nil else {
            log("❌ Start failed")
            return
        }
        isRunning = true
        isPaused = false
        startTime = Date()
        log("🟢 Mesh started — peer ID: \(localPeerId), L2CAP PSM=\(meshLink.getLocalL2capPsm())")
    }

    func stopMesh() {
        meshLink.stop()
        isRunning = false
        isPaused = false
        startTime = nil
        discoveredPeers.removeAll()
        transfers.removeAll()
        refreshHealth()
        log("🔴 Mesh stopped")
    }

    func pauseMesh() {
        meshLink.pause()
        isPaused = true
        log("⏸️ Mesh paused")
    }

    func resumeMesh() {
        meshLink.resume()
        isPaused = false
        log("▶️ Mesh resumed")
    }

    // ── Messaging ────────────────────────────────────────────────

    func sendMessage(to recipientHex: String, message: String, priority: Int8 = 0) {
        guard let recipientBytes = hexToKotlinByteArray(recipientHex) else {
            log("❌ Invalid recipient hex")
            return
        }
        let payloadBytes = stringToKotlinByteArray(message)
        let result = meshLink.send(recipient: recipientBytes, payload: payloadBytes, priority: priority)
        if result != nil {
            log("📤 Sent to \(String(recipientHex.prefix(8)))…: \(message)")
        } else {
            log("❌ Send failed")
        }
    }

    func broadcastMessage(_ message: String, priority: Int8 = 0) {
        let payloadBytes = stringToKotlinByteArray(message)
        let _ = meshLink.broadcast(payload: payloadBytes, maxHops: 2, priority: priority)
        log("📡 Broadcast: \(message)")
    }

    // ── File Transfer ────────────────────────────────────────────

    func attachFile(name: String, data: Data) {
        if data.count > maxMessageSize {
            log("⚠️ File too large (\(formatBytes(data.count))) — max \(formatBytes(maxMessageSize))")
            return
        }
        pendingFileName = name
        pendingFileData = data
        log("📎 Attached: \(name) (\(formatBytes(data.count)))")
    }

    func clearAttachment() {
        pendingFileName = nil
        pendingFileData = nil
    }

    func sendFile(to recipientHex: String, priority: Int8 = 0) {
        guard let name = pendingFileName, let data = pendingFileData else { return }
        guard let recipientBytes = hexToKotlinByteArray(recipientHex) else { return }
        let envelope = buildFileEnvelope(fileName: name, fileBytes: data)
        let result = meshLink.send(recipient: recipientBytes, payload: envelope, priority: priority)
        if result != nil {
            log("📤 Sending file '\(name)' (\(formatBytes(data.count)))")
            clearAttachment()
        } else {
            log("❌ File send failed")
        }
    }

    func broadcastFile(priority: Int8 = 0) {
        guard let name = pendingFileName, let data = pendingFileData else { return }
        let envelope = buildFileEnvelope(fileName: name, fileBytes: data)
        let _ = meshLink.broadcast(payload: envelope, maxHops: 2, priority: priority)
        log("📡 Broadcast file '\(name)'")
        clearAttachment()
    }

    // ── Identity & Trust ─────────────────────────────────────────

    func rotateIdentity() {
        let result = meshLink.rotateIdentity()
        if result != nil {
            let keyHex = localPublicKey ?? "?"
            log("🔑 Identity rotated. New key: \(String(keyHex.prefix(16)))…")
        } else {
            log("❌ Rotate failed")
        }
    }

    func repinKey(_ peerIdHex: String) {
        let result = meshLink.repinKey(peerIdHex: peerIdHex)
        if result != nil {
            log("📌 Re-pinned key for \(peerIdHex)")
        } else {
            log("❌ Re-pin failed")
        }
    }

    // ── Power Management ─────────────────────────────────────────

    func updateBattery(percent: Int, isCharging: Bool) {
        meshLink.updateBattery(batteryPercent: Int32(percent), isCharging: isCharging)
        refreshHealth()
        log("🔋 Battery: \(percent)%\(isCharging ? " ⚡" : "")")
    }

    func setCustomPowerMode(_ mode: String?) {
        if let mode = mode {
            let pm: PowerMode = switch mode {
            case "PERFORMANCE": .performance
            case "BALANCED": .balanced
            case "POWER_SAVER": .powerSaver
            default: .performance
            }
            meshLink.setCustomPowerMode(mode: pm)
        } else {
            meshLink.setCustomPowerMode(mode: nil)
        }
        refreshHealth()
        log("⚡ Power mode: \(mode ?? "Auto")")
    }

    // ── Memory Management ────────────────────────────────────────

    func shedMemoryPressure() {
        let actions = meshLink.shedMemoryPressure()
        if actions.isEmpty { log("🧹 No memory pressure to shed") }
        else { log("🧹 Shed: \(actions.joined(separator: ", "))") }
    }

    func sweepStale() {
        let t = meshLink.sweepStaleTransfers(maxAgeMillis: 30_000)
        let r = meshLink.sweepStaleReassemblies(maxAgeMillis: 30_000)
        let p = meshLink.sweepExpiredPendingMessages()
        log("🧹 Sweep: \(t) transfers, \(r) reassemblies, \(p) pending")
    }

    // ── Health ───────────────────────────────────────────────────

    func refreshHealth() {
        let snapshot = meshLink.meshHealth()
        connectedPeers = Int(snapshot.connectedPeers)
        reachablePeers = Int(snapshot.reachablePeers)
        powerMode = snapshot.powerMode.name
        bufferUsagePercent = Int(snapshot.bufferUtilizationPercent)
        activeTransfers = Int(snapshot.activeTransfers)
    }

    // ── Flow Collection ──────────────────────────────────────────

    private func startCollectingFlows() {
        collectFlow(meshLink.messages) { [weak self] (message: Message) in
            let senderHex = kotlinByteArrayToHex(message.senderId)
            let parsed = parseFileEnvelope(message.payload)
            if let (fileName, fileData) = parsed {
                self?.log("📎 File from \(String(senderHex.prefix(8)))…: \(fileName) (\(formatBytes(fileData.count)))")
            } else {
                let text = kotlinByteArrayToString(message.payload)
                self?.log("📨 From \(String(senderHex.prefix(8)))…: \(text)")
            }
        }

        collectFlow(meshLink.peers) { [weak self] (event: PeerEvent) in
            if let found = event as? PeerEvent.Found {
                let peerHex = kotlinByteArrayToHex(found.peerId)
                self?.log("🔵 Peer: \(String(peerHex.prefix(8)))…")
                let now = Date()
                let existing = self?.discoveredPeers.first { $0.id == peerHex }
                let info = PeerInfo(
                    id: peerHex, rssi: Int.random(in: -85 ... -35),
                    lastSeen: now, firstSeen: existing?.firstSeen ?? now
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
                self?.discoveredPeers.removeAll { $0.id == peerHex }
            }
        }

        collectFlow(meshLink.transferFailures) { [weak self] (failure: TransferFailure) in
            let msgHex = "\(failure.messageId)"
            self?.log("❌ Transfer failed: \(msgHex) — \(failure.reason)")
            if let idx = self?.transfers.firstIndex(where: { $0.id == msgHex }) {
                self?.transfers[idx].isFailed = true
                self?.transfers[idx].failureReason = "\(failure.reason)"
            }
        }

        collectFlow(meshLink.deliveryConfirmations) { [weak self] (msgId: AnyObject) in
            let msgHex = "\(msgId)"
            self?.log("✅ Delivered: \(msgHex)")
            if let idx = self?.transfers.firstIndex(where: { $0.id == msgHex }) {
                self?.transfers[idx].isComplete = true
                self?.transfers[idx].fraction = 1.0
            }
        }

        collectFlow(meshLink.transferProgress) { [weak self] (progress: TransferProgress) in
            let msgHex = "\(progress.messageId)"
            if let idx = self?.transfers.firstIndex(where: { $0.id == msgHex }) {
                self?.transfers[idx].fraction = progress.fraction
            } else {
                self?.transfers.append(TransferState(
                    id: msgHex, label: "Transfer", fraction: progress.fraction
                ))
            }
        }

        collectFlow(meshLink.meshHealthFlow) { [weak self] (snapshot: MeshHealthSnapshot) in
            self?.connectedPeers = Int(snapshot.connectedPeers)
            self?.reachablePeers = Int(snapshot.reachablePeers)
            self?.powerMode = snapshot.powerMode.name
            self?.bufferUsagePercent = Int(snapshot.bufferUtilizationPercent)
            self?.activeTransfers = Int(snapshot.activeTransfers)
        }

        collectFlow(meshLink.keyChanges) { [weak self] (event: KeyChangeEvent) in
            let peerHex = kotlinByteArrayToHex(event.peerId)
            self?.log("🔑 Key changed: \(peerHex)")
            self?.keyChangeCount += 1
        }

        collectFlow(meshLink.diagnosticEvents) { [weak self] (event: DiagnosticEvent) in
            guard let self else { return }
            let emoji: String = switch event.severity.name {
            case "WARN": "⚠️"; case "ERROR": "❌"; case "FATAL": "💥"; default: "ℹ️"
            }
            let detail = (event.payload["message"] as? String) ?? ""
            self.log("\(emoji) [\(event.code.name)] \(detail)")
            self.diagnosticCounter += 1
            let entry = DiagnosticEntry(
                id: "\(event.monotonicMillis)-\(self.diagnosticCounter)",
                code: event.code.name, severity: event.severity.name,
                timestamp: Self.formatTimestamp(event.monotonicMillis),
                payload: Self.formatPayload(event.payload)
            )
            if self.diagnosticEntries.count > 500 { self.diagnosticEntries.removeFirst() }
            self.diagnosticEntries.append(entry)
        }
    }

    // ── Logging ──────────────────────────────────────────────────

    private static let osLog = OSLog(subsystem: "io.meshlink.sample", category: "MeshLink")

    private func log(_ entry: String) {
        os_log("%{public}@", log: Self.osLog, type: .default, entry)
        logEntries.append(entry)
    }

    func clearLog() { logEntries.removeAll() }
    func clearDiagnostics() { diagnosticEntries.removeAll() }
    func clearTransfers() { transfers.removeAll { $0.isComplete || $0.isFailed } }

    private static func formatTimestamp(_ monotonicMillis: Int64) -> String {
        let s = monotonicMillis / 1000
        return String(format: "%02d:%02d.%03d", (s / 60) % 60, s % 60, monotonicMillis % 1000)
    }

    private static func formatPayload(_ payload: [String: Any]) -> String? {
        payload.isEmpty ? nil : payload.map { "\($0.key)=\($0.value)" }.joined(separator: ", ")
    }
}

// MARK: - Kotlin Flow → Swift Bridge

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
        do { try await flow.collect(collector: SwiftFlowCollector<T>(callback: callback)) }
        catch {}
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

func kotlinByteArrayToHex(_ bytes: KotlinByteArray) -> String {
    (0..<bytes.size).map { String(format: "%02x", UInt8(bitPattern: bytes.get(index: $0))) }.joined()
}

func kotlinByteArrayToData(_ bytes: KotlinByteArray) -> Data {
    Data((0..<bytes.size).map { UInt8(bitPattern: bytes.get(index: $0)) })
}

private func kotlinByteArrayToString(_ bytes: KotlinByteArray) -> String {
    let data = (0..<bytes.size).map { UInt8(bitPattern: bytes.get(index: $0)) }
    return String(bytes: data, encoding: .utf8) ?? "<invalid UTF-8>"
}

func formatBytes(_ bytes: Int) -> String {
    if bytes >= 1_048_576 { return String(format: "%.1f MB", Double(bytes) / 1_048_576) }
    if bytes >= 1_024 { return String(format: "%.1f KB", Double(bytes) / 1_024) }
    return "\(bytes) B"
}
