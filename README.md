# hawk-net

Open-source, offline BLE peer-to-peer encrypted gossip Mesh library for Android (`minSdk 31`, Android 12+), built by Red Hawk Robotics (FRC Team 2713). (HawkNet runs over standard BLE advertising and GATT — not Bluetooth SIG Mesh.)

FRC competition venues prohibit rogue Wi-Fi and Wi-Fi Direct hotspots in the stands, cellular reception drops during busy matches, and per-match QR data transfer slows down scouters. FRC's venue rules restrict Wi-Fi networks. They don't ban Bluetooth, which is the only radio HawkNet uses. `hawk-net` syncs immutable JSON Records across nearby Android tablets over Bluetooth Low Energy alone — no central server, no internet connection, and only a one-time QR invite to join a team's AES-256-GCM Channel. Every team shares one venue-wide Mesh so nearby tablets relay opaque Envelopes across the stands without reading or tampering with them.

**Documentation:** [frc2713.github.io/hawk-net](https://frc2713.github.io/hawk-net/) (tutorials, explainers, integration recipes, API reference, and wire spec). New to Bluetooth or mesh networks? Start with [How HawkNet works](https://frc2713.github.io/hawk-net/explainers/how-hawknet-works/) (or [docs/explainer.md](docs/explainer.md)).

![A scouting report hopping tablet to tablet in the stands, then carried to the pits by a scout who walks over](docs/images/explainer/3-reports-hop-across-venue.gif)

## Quickstart

### With an AI coding agent (Claude Code, Cursor, Codex, Antigravity, Copilot)

Paste this prompt (or the expanded version in [Quickstart](https://frc2713.github.io/hawk-net/getting-started/quickstart/#option-a-integrate-with-an-ai-coding-agent)) into your scouting app's coding session:

```text
Add offline BLE scouting sync to this Android app using FRC2713/hawk-net v1.0.0-alpha.3.
Read https://raw.githubusercontent.com/FRC2713/hawk-net/main/llms.txt first and follow it exactly.
```

### Manual setup

1. Add `maven("https://jitpack.io")` to `settings.gradle.kts`, then add `:hawk-net` (and optional `:hawk-net-ui` / `:hawk-net-bridge`) from [Modules](#modules) to `app/build.gradle.kts`. For local co-development, add `includeBuild("../hawk-net/android")` to `settings.gradle.kts`.
2. Create one process-scoped `HawkNetClient` in your `Application`, request `HawkNetClient.REQUIRED_PERMISSIONS`, and manage `start()` / `stop()` in `onStart()` / `onStop()` (guarding `onStop()` with `if (!HawkNetService.isRunning.value) mesh.stop()`).
3. Restore any persisted Channel via `mesh.awaitReady()` and `mesh.joinedChannels` on launch; only create a new Channel (`createChannel()`) from an explicit lead-scout action, and let other tablets join via QR (`joinFromUri(qrUri)`) or passphrase (`joinChannel(passphrase)`):

```kotlin
class ScoutingApplication : Application() {
    val mesh: HawkNetClient by lazy { HawkNetClient.create(this) }
}

// Inside your Activity: restore persisted Channel on startup (never call createChannel() unconditionally)
lifecycleScope.launch(Dispatchers.IO) {
    mesh.awaitReady()
    val channel = mesh.joinedChannels.value.firstOrNull() ?: return@launch

    // Publish an immutable JSON Record (at most 32,768 UTF-8 bytes)
    channel.publish(
        recordType = RecordTypes.MATCH_REPORT,
        jsonPayload = reportJson,
    )
}
```

See [Quickstart](https://frc2713.github.io/hawk-net/getting-started/quickstart/) and [Tutorials](https://frc2713.github.io/hawk-net/tutorials/scouting-app/) for complete Activity lifecycle, Compose observation, UI, background `HawkNetService`, and Internet Bridge guides.

## HawkNet Relay app: testers wanted

[HawkNet Relay](android/relay/README.md) turns a spare Android phone or tablet into a relay that helps every team's reports cross the venue. It can't read any of them, and it has no internet permission. We're looking for testers before its public Google Play release: see [how to help test](android/relay/README.md#help-test-the-app).

## Modules

`hawk-net` ships as three Gradle modules on [JitPack](https://jitpack.io/#FRC2713/hawk-net) (only `:hawk-net` is required):

- **`:hawk-net`** (`com.github.FRC2713.hawk-net:hawk-net:v1.0.0-alpha.3`) — Core encrypted BLE Mesh engine, Room storage, and opt-in `HawkNetService` (merges Android 12+ BLE permissions with `neverForLocation`).
- **`:hawk-net-ui`** (`com.github.FRC2713.hawk-net:hawk-net-ui:v1.0.0-alpha.3`) — Optional Material 3 status badge, live inspector sheet, and CameraX QR Channel Invite dialogs (merges optional `CAMERA`).
- **`:hawk-net-bridge`** (`com.github.FRC2713.hawk-net:hawk-net-bridge:v1.0.0-alpha.3`) — Optional opportunistic HTTPS uplink and HTTP / The Blue Alliance (TBA) downlink bridge (merges `INTERNET`).

See [Modules overview](https://frc2713.github.io/hawk-net/getting-started/modules/) for permission opt-outs and [Android API reference](https://frc2713.github.io/hawk-net/reference/android-api/) for the full public API.

## How it works

Every Peer acts as both a BLE Peripheral and a BLE Central. There is no hub: Peers sync with whichever Peers are in range and pass Records along, so losing one tablet only removes one path.

![A hub-and-spoke network failing when its router goes down, next to a mesh that routes around a missing tablet](docs/images/explainer/2-star-vs-mesh.gif)

- **Digest-gated discovery.** Each Peer advertises a compact State Digest of its stored Record UUIDs. When nearby Peers match, zero GATT connections open.
- **Collision-free scheduling.** When digests differ, deterministic Pairwise-Hash tie-breaking picks one initiator. Multi-Peer scheduling prioritizes healthy same-Channel Peers first, then a link score combining RSSI, reliability, throughput, and Relay Willingness.
- **End-to-end encrypted Channels.** Records are compressed with raw DEFLATE and encrypted with AES-256-GCM using a 256-bit Channel key, with immutable Envelope fields bound as Additional Authenticated Data (AAD). Non-member Peers see only an opaque 8-byte `channelId`.
- **Two-tier storage.** Subscribed Channel Records are durable and transfer first (uncapped). Foreign Channel Records live in a bounded, role-scaled Relay Buffer (see [PROTOCOL.md §7](PROTOCOL.md#7-relay-buffer-guardrails-and-anti-loop-termination)) with encounter-score-ranked eviction (LRU within the same `encounterScore`).
- **Anti-loop convergence.** After storing new Records, a Peer recomputes its State Digest so nearby Peers pull them onward, while anti-loop tracking avoids reconnecting when Relay Buffer caps leave digests unequal.

![Encrypted Record Envelope — cleartext routing fields bound as AAD around AES-256-GCM ciphertext](docs/images/encrypted-envelope.jpg)

![Two-tier storage — durable Subscribed Channels vs. bounded Relay Buffer](docs/images/two-tier-storage.jpg)

For the complete byte-exact v1 wire specification, see [PROTOCOL.md](PROTOCOL.md) and the [conformance test vectors](conformance/README.md).

## Hardware benchmarks

Measured on 7 Samsung Galaxy Tab A11+ 5G (`SM-X238U`, Android 16) tablets using realistic ~2 KB JSON scouting reports with randomized action arrays (~2.7x raw DEFLATE compression before encryption):

- **Point-to-point throughput:** up to **110.1 KB/s** compressed wire rate (187 reports / ~375 KB raw JSON in 1.31 s; ~600-report full regional pull in 6.03 s).
- **7-tablet Mesh convergence (`-62` to `-102 dBm` across rooms):** **4 s** single-record fan-out from the farthest tablet, **6 s** simultaneous match submits across all 7 tablets, **7 s** 50-report burst fan-out, and **28 s** for 140 simultaneous reports (20 per tablet).

Full charts and details: [Hardware benchmarks](https://frc2713.github.io/hawk-net/explainers/benchmarks/).

## Codebase overview

```text
hawk-net/
├── PROTOCOL.md             # Platform-neutral v1 wire-protocol specification
├── GLOSSARY.md             # Canonical domain vocabulary
├── conformance/            # Language-neutral JSON test vectors
├── android/                # Android Gradle project (:hawk-net, :hawk-net-ui, :hawk-net-bridge, :app)
│   └── relay/              # HawkNet Relay, the Relay Peer app (:relay)
├── firmware/esp32/         # ESP32-S3 battery-powered Relay Peer firmware (in progress)
├── docs/                   # Plain-language explainer, diagrams, and venue-scale simulation research
├── site/                   # Astro Starlight documentation site (GitHub Pages)
├── llms.txt                # Self-contained integration guide and guardrails for AI coding agents
├── Makefile                # Shortcuts: make test, make android, make firmware, make site
├── AGENTS.md               # Repository rules for coding agents
└── LICENSE                 # MIT License
```

Android is the reference implementation. The [ESP32 firmware](firmware/esp32/README.md) is a relay-only C++ implementation checked against the same conformance vectors. It is **in progress**: it builds and passes its host tests, but it has not been tested on a board with real tablets yet. Apple support is tracked in [#23](https://github.com/FRC2713/hawk-net/issues/23).

## Building and testing locally

`make test` from the repo root runs the Android, firmware and conformance tests.

The Android build requires JDK 21 and Android SDK platforms 35 and 36. Run Gradle from `android/` (put `local.properties` there too):

```bash
cd android

# Run all pure-JVM unit tests (including conformance vectors)
./gradlew testDebugUnitTest

# Build release AARs for all library modules and the demo harness debug APK
./gradlew :hawk-net:assembleRelease :hawk-net-ui:assembleRelease :hawk-net-bridge:assembleRelease :app:assembleDebug

# Publish all three library modules to local ~/.m2
./gradlew publishToMavenLocal

# Install the demo harness on a connected tablet
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

## Further reading

- [Documentation site](https://frc2713.github.io/hawk-net/): tutorials, explainers, interactive Pairwise-Hash demo, recipes, and Android API reference.
- [PROTOCOL.md](PROTOCOL.md): platform-neutral v1 wire specification for non-Android implementers.
- [conformance/](conformance/README.md): byte-exact JSON test vectors for covered wire primitives.
- [llms.txt](llms.txt): self-contained integration recipes and guardrails for AI coding assistants.
- [GLOSSARY.md](GLOSSARY.md): canonical domain vocabulary.
- [docs/research/venue-scale-simulation.md](docs/research/venue-scale-simulation.md): venue-scale Mesh simulation research report.
- [LICENSE](LICENSE): MIT License.
