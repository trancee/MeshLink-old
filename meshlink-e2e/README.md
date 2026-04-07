# MeshLink Multi-Device E2E Tests

Multi-device E2E tests using **[maestro-runner](https://github.com/nicholasgasior/maestro-runner)** —
no Appium, no Selenium, no JVM test dependencies. Tests exercise the MeshLink
sample app on **physical Android and iOS devices** over real BLE.

Sample apps are **built automatically** and devices are **auto-discovered**.

## Architecture

```
./gradlew :meshlink-e2e:test
        │
        ├─ Build: assembleDebug → .apk, xcodebuild → .app
        │
        └─ JUnit 5 orchestrator
              │
              ├─ DeviceDiscovery
              │     ├─ adb devices -l           → Android physical devices
              │     └─ xcrun xctrace list devices → iOS physical devices
              │     └─ randomly selects 2 devices (prefers mixed Android+iOS)
              │
              ├─ Setup (once per test run)
              │     ├─ setupWda(iosDevice)     → build & install WDA (first iOS device)
              │     ├─ installApp(deviceA)     → deploy .apk/.app (--no-driver-install)
              │     └─ installApp(deviceB)     → deploy .apk/.app (--no-driver-install)
              │
              ├─ MultiDeviceMeshTest  (2 devices, concurrent)
              │     ├─ maestro-runner --device UDID_A sender.yaml   ──┐
              │     └─ maestro-runner --device UDID_B receiver.yaml  ─┘ concurrent
              │
              └─ SingleDeviceMeshTest  (1 device)
                    └─ maestro-runner --device UDID flow.yaml
```

## Prerequisites

- **Java 21**
- **[maestro-runner](https://open.devicelab.dev/install/maestro-runner)**
- **Two physical devices** (Android, iOS, or mixed) within Bluetooth range

```bash
curl -fsSL https://open.devicelab.dev/install/maestro-runner | bash
```

### iOS first-time setup

On the first run, WDA (WebDriverAgent) is automatically built and installed
on the iOS device before any tests. This takes 5–10 minutes the first time;
subsequent runs use a cached build.

You must trust the developer certificate **on the device itself**:

1. Run the tests once — WDA will be built and installed automatically
2. On the iPhone: **Settings → General → VPN & Device Management**
3. Tap your Apple Development certificate → **Trust** → Confirm
4. Re-run the tests — WDA will now start successfully

You also need a custom WDA bundle ID (the default `com.facebook.WebDriverAgentRunner`
is blocked by Apple). Add to `e2e-local.properties`:

```properties
ios.teamId=YOUR_TEAM_ID
ios.wdaBundleId=io.meshlink.WebDriverAgentRunner
```

The test lifecycle for iOS:
```
setupWda()     → builds WDA once (--no-app-install)
installApp()   → deploys .app (--no-driver-install, WDA already built)
run flows      → runs tests (--no-driver-install --no-app-install)
```

## Running

### Zero-config (auto-discover + auto-build)

Just plug in devices and run:

```bash
./gradlew :meshlink-e2e:test
```

This automatically:
1. Builds the Android APK and iOS .app
2. Scans for connected physical devices (`adb` + `xcrun`)
3. Randomly selects devices for each test
4. Deploys and runs all tests via maestro-runner

### Reproducible random selection

```bash
# Same seed → same device selection every time
./gradlew :meshlink-e2e:test -Ddevice.seed=42
```

### Disable mixed-platform preference

By default, when both Android and iOS devices are connected, a mixed pair is
preferred. To disable this:

```bash
./gradlew :meshlink-e2e:test -Ddevice.preferMixed=false
```

### Explicit device selection (override auto-discovery)

```bash
# Two specific Android devices
./gradlew :meshlink-e2e:test \
    -DdeviceA.udid=SERIAL_A \
    -DdeviceB.udid=SERIAL_B

# Mixed: specific Android + specific iOS
./gradlew :meshlink-e2e:test \
    -DdeviceA.platform=android -DdeviceA.udid=ANDROID_SERIAL \
    -DdeviceB.platform=ios -DdeviceB.udid=IOS_UDID \
    -Pios.teamId=XXXXXXXXXX
```

### iOS code signing

```bash
./gradlew :meshlink-e2e:test -Pios.teamId=XXXXXXXXXX
# or
export IOS_TEAM_ID=XXXXXXXXXX
./gradlew :meshlink-e2e:test
```

### Single-device tests only

```bash
./gradlew :meshlink-e2e:test \
    --tests "io.meshlink.e2e.SingleDeviceMeshTest"
```

### Skip auto-build

```bash
./gradlew :meshlink-e2e:test \
    -Dapp.android=path/to/app.apk \
    -Dapp.ios=path/to/MeshLinkSample.ipa
```

## Device Discovery

`DeviceDiscovery` scans connected devices at test startup:

| Source | Command | Filters |
|---|---|---|
| Android | `adb devices -l` | Excludes emulators (`emulator-*`) and offline devices |
| iOS | `xcrun xctrace list devices` | Excludes simulators and Macs |

Selection logic:
1. If `-DdeviceA.udid` and `-DdeviceB.udid` are set → use those
2. Otherwise → discover all connected devices, randomly pick:
   - **Multi-device tests**: 2 devices (prefers one Android + one iOS when available)
   - **Single-device tests**: 1 device
3. `-Ddevice.seed=N` makes the random selection reproducible

## Configuration

| Property | Type | Description | Default |
|---|---|---|---|
| `deviceA.udid` | `-D` | Force Device A UDID | (auto-discovered) |
| `deviceA.platform` | `-D` | `android` or `ios` | `android` |
| `deviceB.udid` | `-D` | Force Device B UDID | (auto-discovered) |
| `deviceB.platform` | `-D` | `android` or `ios` | `android` |
| `device.seed` | `-D` | Random seed for device selection | (truly random) |
| `device.preferMixed` | `-D` | Prefer mixed Android+iOS pair | `true` |
| `app.android` | `-D` | Pre-built `.apk` (skips build) | (auto-built) |
| `app.ios` | `-D` | Pre-built `.ipa`/`.app` (skips build) | (auto-built) |
| `ios.teamId` | `-P` / env | Apple Development Team ID | — |
| `ios.codeSignIdentity` | `-P` / env | Code sign identity | `Apple Development` |

## Test Structure

```
meshlink-e2e/
├── build.gradle.kts                              # Auto-build + orchestrator
├── flows/
│   ├── setup/
│   │   ├── setup-wda.yaml                        # Build & install WDA (iOS only)
│   │   └── install-app.yaml                      # Install app + handle permissions
│   └── multi-device/
│       ├── subflows/
│       │   ├── start-mesh-fresh.yaml             # Start mesh + permissions
│       │   ├── stop-mesh.yaml                    # Stop mesh + close app
│       │   └── wait-for-discovery.yaml           # 90s BLE peer discovery wait
│       ├── 01-discovery-{sender,receiver}.yaml   # Peer found/lost
│       ├── 02-direct-message-{sender,receiver}.yaml  # Direct message
│       ├── 03-broadcast-{sender,receiver}.yaml   # Broadcast
│       ├── 04-bidirectional-{a,b}.yaml           # Bidirectional messaging
│       ├── 05-handshake-diagnostics.yaml         # Handshake events (symmetric)
│       ├── 06-restart-{sender,receiver}.yaml     # Restart + rediscover
│       └── 07-encrypted-broadcast-{sender,receiver}.yaml
└── src/test/kotlin/io/meshlink/e2e/
    ├── DeviceDiscovery.kt                        # Auto-detect Android + iOS devices
    ├── DeviceLogger.kt                           # Filtered device log capture
    ├── MaestroRunner.kt                          # ProcessBuilder wrapper + WDA setup
    ├── MultiDeviceTestBase.kt                    # Base class (auto-discover or explicit)
    ├── MultiDeviceMeshTest.kt                    # 7 multi-device scenarios
    └── SingleDeviceMeshTest.kt                   # 9 single-device scenarios
```

## Dependencies

```kotlin
dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    // No Appium. No Selenium. Just JUnit + maestro-runner CLI.
}
```
