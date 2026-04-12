// ContentView.swift
// MeshLink iOS Sample — Main SwiftUI interface

import SwiftUI
import UniformTypeIdentifiers

struct ContentView: View {
    @StateObject private var viewModel = MeshLinkViewModel()

    var body: some View {
        TabView {
            ChatView(viewModel: viewModel)
                .tabItem { Label("Chat", systemImage: "message") }
            MeshVisualizerView(viewModel: viewModel)
                .tabItem { Label("Mesh", systemImage: "circle.grid.hex") }
            DiagnosticsView(viewModel: viewModel)
                .tabItem { Label("Diagnostics", systemImage: "stethoscope") }
            SettingsView(viewModel: viewModel)
                .tabItem { Label("Settings", systemImage: "gear") }
        }
    }
}

// MARK: - Chat View (messaging-app layout matching Android)

private struct ChatView: View {
    @ObservedObject var viewModel: MeshLinkViewModel
    @State private var selectedPeerIndex = 0
    @State private var messageText = ""
    @State private var showFilePicker = false

    private var statusColor: Color {
        if !viewModel.isRunning { return Color(.systemGray5) }
        if viewModel.isPaused { return Color.orange.opacity(0.2) }
        return Color.green.opacity(0.15)
    }

    var body: some View {
        NavigationView {
            VStack(spacing: 0) {
                // ── Status bar ──
                HStack {
                    Text(statusText)
                        .font(.caption).fontWeight(.medium)
                    Spacer()
                    Text("Buffer: \(viewModel.bufferUsagePercent)%")
                        .font(.caption)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 6)
                .background(statusColor)

                // ── Transfer progress ──
                let active = viewModel.transfers.filter { !$0.isComplete && !$0.isFailed }
                ForEach(active) { transfer in
                    ProgressView(value: transfer.fraction)
                        .tint(.green)
                        .frame(height: 3)
                }

                // ── Event log (fills screen) ──
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 2) {
                            ForEach(Array(viewModel.logEntries.enumerated()), id: \.offset) { index, entry in
                                LogEntryView(entry: entry).id(index)
                            }
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                    }
                    .onChange(of: viewModel.logEntries.count) { _ in
                        if let last = viewModel.logEntries.indices.last {
                            withAnimation { proxy.scrollTo(last, anchor: .bottom) }
                        }
                    }
                }

                // ── Attachment chip ──
                if let name = viewModel.pendingFileName, let data = viewModel.pendingFileData {
                    HStack {
                        Text("📎 \(name) (\(formatBytes(data.count)))")
                            .font(.caption)
                        Spacer()
                        Button { viewModel.clearAttachment() } label: {
                            Image(systemName: "xmark.circle.fill").foregroundColor(.secondary)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 4)
                    .background(Color.secondary.opacity(0.1))
                }

                Divider()

                // ── Compose bar (bottom) ──
                HStack(spacing: 8) {
                    // Attach
                    Button { showFilePicker = true } label: {
                        Image(systemName: "paperclip").font(.title3)
                    }
                    .disabled(!viewModel.isRunning)

                    // Recipient
                    Picker("", selection: $selectedPeerIndex) {
                        Text("📡").tag(0)
                        ForEach(Array(viewModel.discoveredPeers.enumerated()), id: \.element.id) { i, peer in
                            Text(String(peer.id.prefix(8))).tag(i + 1)
                        }
                    }
                    .pickerStyle(.menu)
                    .frame(width: 70)

                    // Message input
                    TextField("Message", text: $messageText)
                        .textFieldStyle(.roundedBorder)
                        .onSubmit(sendAction)

                    // Send FAB
                    Button(action: sendAction) {
                        Image(systemName: "paperplane.fill")
                            .font(.body)
                            .foregroundColor(.white)
                            .frame(width: 40, height: 40)
                            .background(Color.accentColor)
                            .clipShape(Circle())
                    }
                    .disabled(!canSend)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 8)
            }
            .navigationTitle("MeshLink")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    // Start/Stop
                    Button {
                        if viewModel.isRunning { viewModel.stopMesh() }
                        else { viewModel.startMesh() }
                    } label: {
                        Image(systemName: viewModel.isRunning ? "stop.fill" : "play.fill")
                            .foregroundColor(viewModel.isRunning ? .red : .accentColor)
                    }
                    // Pause/Resume
                    if viewModel.isRunning {
                        Button {
                            if viewModel.isPaused { viewModel.resumeMesh() }
                            else { viewModel.pauseMesh() }
                        } label: {
                            Text(viewModel.isPaused ? "▶️" : "⏸️")
                        }
                    }
                }
            }
            .fileImporter(
                isPresented: $showFilePicker,
                allowedContentTypes: [.data],
                allowsMultipleSelection: false
            ) { result in
                if case .success(let urls) = result, let url = urls.first {
                    _ = url.startAccessingSecurityScopedResource()
                    defer { url.stopAccessingSecurityScopedResource() }
                    if let data = try? Data(contentsOf: url) {
                        viewModel.attachFile(name: url.lastPathComponent, data: data)
                    }
                }
            }
        }
        .navigationViewStyle(.stack)
    }

    private var statusText: String {
        if !viewModel.isRunning { return "Stopped" }
        if viewModel.isPaused { return "Paused" }
        return "Running · \(viewModel.connectedPeers)/\(viewModel.reachablePeers) peers"
    }

    private var canSend: Bool {
        viewModel.isRunning && (!messageText.isEmpty || viewModel.pendingFileName != nil)
    }

    private func sendAction() {
        guard canSend else { return }
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
        let priority: Int8 = 0
        let targetPeerId: String? = {
            if selectedPeerIndex > 0 && selectedPeerIndex - 1 < viewModel.discoveredPeers.count {
                return viewModel.discoveredPeers[selectedPeerIndex - 1].id
            }
            return nil
        }()
        if viewModel.pendingFileName != nil {
            if let peerId = targetPeerId { viewModel.sendFile(to: peerId, priority: priority) }
            else { viewModel.broadcastFile(priority: priority) }
        } else {
            if let peerId = targetPeerId { viewModel.sendMessage(to: peerId, message: messageText, priority: priority) }
            else { viewModel.broadcastMessage(messageText, priority: priority) }
        }
        messageText = ""
    }
}

// MARK: - Log Entry (color-coded like Android)

private struct LogEntryView: View {
    let entry: String

    var body: some View {
        Text(entry)
            .font(.system(.caption, design: .default))
            .fontWeight(fontWeight)
            .foregroundColor(entryColor)
    }

    private var entryColor: Color {
        if entry.hasPrefix("📨") || entry.hasPrefix("📎 File from") { return .accentColor }
        if entry.hasPrefix("✅") { return .green }
        if entry.hasPrefix("❌") || entry.hasPrefix("💥") { return .red }
        if entry.hasPrefix("🟢") || entry.hasPrefix("🔴") || entry.hasPrefix("⏸️") || entry.hasPrefix("▶️") { return .secondary }
        return .secondary
    }

    private var fontWeight: Font.Weight {
        if entry.hasPrefix("📨") || entry.hasPrefix("✅") || entry.hasPrefix("❌") { return .medium }
        if entry.hasPrefix("🟢") || entry.hasPrefix("🔴") { return .semibold }
        return .regular
    }
}

#Preview { ContentView() }
