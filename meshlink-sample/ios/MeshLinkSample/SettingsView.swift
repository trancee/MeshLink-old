// SettingsView.swift
// MeshLink iOS Sample — Configuration, power, and memory management

import SwiftUI

struct SettingsView: View {
    @ObservedObject var viewModel: MeshLinkViewModel
    @State private var mtuSliderValue: Double = 185
    @State private var batteryPercent: Double = 85
    @State private var isCharging = false
    @State private var selectedPowerOverride = "Auto"

    private let powerOptions = ["Auto", "PERFORMANCE", "BALANCED", "POWER_SAVER"]

    var body: some View {
        NavigationView {
            Form {
                meshStatusSection
                configPresetSection
                mtuSection
                powerManagementSection
                memoryManagementSection
                configDetailsSection
                resetSection
            }
            .navigationTitle("Settings")
            .onAppear { mtuSliderValue = Double(viewModel.currentMtu) }
        }
        .navigationViewStyle(.stack)
    }

    // MARK: - Mesh Status

    private var meshStatusSection: some View {
        Section {
            HStack {
                Text("Status")
                Spacer()
                HStack(spacing: 6) {
                    Circle().fill(viewModel.isRunning ? .green : .red).frame(width: 8, height: 8)
                    Text(viewModel.isRunning ? "Running" : "Stopped")
                }
            }
            settingsRow("Connected Peers", value: "\(viewModel.connectedPeers)")
            if let start = viewModel.startTime {
                settingsRow("Uptime", value: formatUptime(since: start))
            }
            settingsRow("Local Peer ID", value: String(viewModel.localPeerId.prefix(16)) + "…")
            if let key = viewModel.localPublicKey {
                settingsRow("Public Key", value: String(key.prefix(16)) + "…")
            }
        } header: {
            Label("Mesh Status", systemImage: "network")
        }
    }

    // MARK: - Config Preset

    private var configPresetSection: some View {
        Section {
            ForEach(ConfigPreset.allCases) { preset in
                Button {
                    viewModel.applyPreset(preset)
                    mtuSliderValue = Double(viewModel.currentMtu)
                } label: {
                    HStack {
                        VStack(alignment: .leading) {
                            Text(preset.rawValue).foregroundColor(.primary)
                            Text(preset.description).font(.caption).foregroundColor(.secondary)
                        }
                        Spacer()
                        if viewModel.currentPreset == preset {
                            Image(systemName: "checkmark").foregroundColor(.accentColor)
                        }
                    }
                }
            }
        } header: {
            Label("Config Preset", systemImage: "slider.horizontal.3")
        }
    }

    // MARK: - MTU

    private var mtuSection: some View {
        Section {
            HStack {
                Text("MTU")
                Spacer()
                Text("\(Int(mtuSliderValue)) bytes").font(.system(.body, design: .monospaced)).foregroundColor(.secondary)
            }
            Slider(value: $mtuSliderValue, in: 23...512, step: 1) { Text("MTU") }
                minimumValueLabel: { Text("23").font(.caption2) }
                maximumValueLabel: { Text("512").font(.caption2) }
                .onChange(of: mtuSliderValue) { viewModel.currentMtu = Int($0) }
        } header: {
            Label("MTU", systemImage: "arrow.left.and.right")
        }
    }

    // MARK: - Power Management

    private var powerManagementSection: some View {
        Section {
            settingsRow("Current Mode", value: viewModel.powerMode)

            Picker("Override Mode", selection: $selectedPowerOverride) {
                ForEach(powerOptions, id: \.self) { Text($0) }
            }
            .onChange(of: selectedPowerOverride) { mode in
                viewModel.setCustomPowerMode(mode == "Auto" ? nil : mode)
            }

            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text("Simulate Battery")
                    Spacer()
                    Text("\(Int(batteryPercent))%").foregroundColor(.secondary)
                }
                Slider(value: $batteryPercent, in: 0...100, step: 1)
                    .onChange(of: batteryPercent) { pct in
                        viewModel.updateBattery(percent: Int(pct), isCharging: isCharging)
                    }
                Toggle("Charging", isOn: $isCharging)
                    .onChange(of: isCharging) { charging in
                        viewModel.updateBattery(percent: Int(batteryPercent), isCharging: charging)
                    }
            }
        } header: {
            Label("Power Management", systemImage: "bolt.fill")
        }
    }

    // MARK: - Memory Management

    private var memoryManagementSection: some View {
        Section {
            settingsRow("Buffer Usage", value: "\(viewModel.bufferUsagePercent)%")
            settingsRow("Active Transfers", value: "\(viewModel.activeTransfers)")

            HStack(spacing: 12) {
                Button("Sweep Stale") { viewModel.sweepStale() }
                    .buttonStyle(.bordered)
                Button("Shed Memory") { viewModel.shedMemoryPressure() }
                    .buttonStyle(.bordered)
            }
        } header: {
            Label("Memory Management", systemImage: "memorychip")
        }
    }

    // MARK: - Config Details

    private var configDetailsSection: some View {
        Section {
            settingsRow("Max Message Size", value: formatBytes(viewModel.maxMessageSize))
            settingsRow("Buffer Capacity", value: formatBytes(viewModel.bufferCapacity))
        } header: {
            Label("Configuration", systemImage: "info.circle")
        }
    }

    // MARK: - Reset

    private var resetSection: some View {
        Section {
            Button(role: .destructive) {
                viewModel.resetToDefaults()
                mtuSliderValue = Double(viewModel.currentMtu)
                selectedPowerOverride = "Auto"
                batteryPercent = 85
                isCharging = false
            } label: {
                Label("Reset to Defaults", systemImage: "arrow.counterclockwise")
                    .frame(maxWidth: .infinity, alignment: .center)
            }
        }
    }

    // MARK: - Helpers

    private func settingsRow(_ label: String, value: String) -> some View {
        HStack {
            Text(label)
            Spacer()
            Text(value).foregroundColor(.secondary).font(.system(.body, design: .monospaced))
        }
    }

    private func formatUptime(since start: Date) -> String {
        let elapsed = Int(Date().timeIntervalSince(start))
        let h = elapsed / 3600; let m = (elapsed % 3600) / 60; let s = elapsed % 60
        if h > 0 { return "\(h)h \(m)m \(s)s" }
        if m > 0 { return "\(m)m \(s)s" }
        return "\(s)s"
    }
}

#Preview { SettingsView(viewModel: MeshLinkViewModel()) }
