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

// MARK: - Chat View

private struct ChatView: View {
    @ObservedObject var viewModel: MeshLinkViewModel
    @State private var selectedPeerIndex = 0
    @State private var messageText = ""
    @State private var priorityIndex = 1 // 0=Low, 1=Normal, 2=High
    @State private var showFilePicker = false

    var body: some View {
        NavigationView {
            VStack(spacing: 0) {
                VStack(spacing: 12) {
                    healthCard
                    controlButtons
                    transferProgressSection
                    messagingSection
                    Divider()
                }
                .padding(.horizontal)

                logSection.padding(.horizontal)
            }
            .navigationTitle("MeshLink Sample")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("Clear") { viewModel.clearLog() }.font(.caption)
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

    // MARK: - Health Card (compact)

    private var healthCard: some View {
        HStack {
            Label("Peers: \(viewModel.connectedPeers)/\(viewModel.reachablePeers)", systemImage: "person.2")
            Spacer()
            Text("Mode: \(viewModel.powerMode)")
            Spacer()
            Text("Buffer: \(viewModel.bufferUsagePercent)%")
        }
        .font(.caption)
        .padding(10)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 8))
    }

    // MARK: - Start / Stop / Pause / Resume

    private var controlButtons: some View {
        HStack(spacing: 8) {
            Button {
                if viewModel.isRunning { viewModel.stopMesh() }
                else { viewModel.startMesh() }
            } label: {
                Label(viewModel.isRunning ? "Stop" : "Start",
                      systemImage: viewModel.isRunning ? "stop.circle.fill" : "play.circle.fill")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(viewModel.isRunning ? .red : .blue)

            if viewModel.isRunning {
                Button {
                    if viewModel.isPaused { viewModel.resumeMesh() }
                    else { viewModel.pauseMesh() }
                } label: {
                    Text(viewModel.isPaused ? "Resume" : "Pause")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .tint(viewModel.isPaused ? .green : .orange)
            }
        }
    }

    // MARK: - Transfer Progress

    private var transferProgressSection: some View {
        let active = viewModel.transfers.filter { !$0.isComplete && !$0.isFailed }
        return Group {
            if !active.isEmpty {
                VStack(spacing: 4) {
                    ForEach(active) { transfer in
                        HStack {
                            Text(transfer.label).font(.caption).lineLimit(1).frame(width: 80, alignment: .leading)
                            ProgressView(value: transfer.fraction)
                            Text("\(Int(transfer.fraction * 100))%").font(.caption).frame(width: 35)
                        }
                    }
                }
            }
        }
    }

    // MARK: - Messaging

    private var messagingSection: some View {
        VStack(spacing: 8) {
            // Recipient picker
            Picker("Recipient", selection: $selectedPeerIndex) {
                Text("📡 Broadcast").tag(0)
                ForEach(Array(viewModel.discoveredPeers.enumerated()), id: \.element.id) { index, peer in
                    Text(String(peer.id.prefix(12)) + "…").tag(index + 1)
                }
            }
            .pickerStyle(.menu)
            .frame(maxWidth: .infinity, alignment: .leading)

            // Attachment chip
            if let name = viewModel.pendingFileName, let data = viewModel.pendingFileData {
                HStack {
                    Text("📎 \(name) (\(formatBytes(data.count)))")
                        .font(.caption)
                    Spacer()
                    Button { viewModel.clearAttachment() } label: {
                        Image(systemName: "xmark.circle.fill").foregroundColor(.secondary)
                    }
                }
                .padding(8)
                .background(Color.secondary.opacity(0.1), in: RoundedRectangle(cornerRadius: 8))
            }

            // Message input + attach + send
            HStack(spacing: 8) {
                Button { showFilePicker = true } label: {
                    Image(systemName: "paperclip")
                }
                .disabled(!viewModel.isRunning)

                TextField("Message", text: $messageText)
                    .textFieldStyle(.roundedBorder)
                    .onSubmit(sendAction)

                Button(action: sendAction) {
                    Image(systemName: sendIcon)
                }
                .buttonStyle(.borderedProminent)
                .disabled(!canSend)
            }

            // Priority selector
            Picker("Priority", selection: $priorityIndex) {
                Text("Low").tag(0)
                Text("Normal").tag(1)
                Text("High").tag(2)
            }
            .pickerStyle(.segmented)
        }
    }

    // MARK: - Event Log

    private var logSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Label("Event Log", systemImage: "list.bullet.rectangle").font(.headline)

            if viewModel.logEntries.isEmpty {
                Text("No events yet. Start the mesh.")
                    .foregroundColor(.secondary).font(.subheadline)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .center)
            } else {
                Text(viewModel.logEntries.last ?? "")
                    .font(.system(.caption, design: .monospaced))
                    .lineLimit(1).truncationMode(.tail)

                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 4) {
                            ForEach(Array(viewModel.logEntries.enumerated()), id: \.offset) { index, entry in
                                Text(entry)
                                    .font(.system(.caption, design: .monospaced))
                                    .textSelection(.enabled)
                                    .id(index)
                            }
                        }
                    }
                    .onChange(of: viewModel.logEntries.count) { _ in
                        if let last = viewModel.logEntries.indices.last {
                            withAnimation { proxy.scrollTo(last, anchor: .bottom) }
                        }
                    }
                }
            }
        }
        .frame(maxHeight: .infinity)
    }

    // MARK: - Helpers

    private var canSend: Bool {
        viewModel.isRunning && (!messageText.isEmpty || viewModel.pendingFileName != nil)
    }

    private var sendIcon: String {
        if viewModel.pendingFileName != nil {
            return selectedPeerIndex == 0 ? "antenna.radiowaves.left.and.right" : "doc.fill"
        }
        return selectedPeerIndex == 0 ? "antenna.radiowaves.left.and.right" : "paperplane.fill"
    }

    private var priority: Int8 { Int8(priorityIndex - 1) }

    private func sendAction() {
        guard canSend else { return }
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)

        if viewModel.pendingFileName != nil {
            if selectedPeerIndex == 0 { viewModel.broadcastFile(priority: priority) }
            else {
                let peer = viewModel.discoveredPeers[selectedPeerIndex - 1]
                viewModel.sendFile(to: peer.id, priority: priority)
            }
        } else {
            if selectedPeerIndex == 0 { viewModel.broadcastMessage(messageText, priority: priority) }
            else {
                let peer = viewModel.discoveredPeers[selectedPeerIndex - 1]
                viewModel.sendMessage(to: peer.id, message: messageText, priority: priority)
            }
        }
        messageText = ""
    }
}

#Preview { ContentView() }
