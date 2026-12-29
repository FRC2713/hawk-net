# hawk-net

A free, open-source Bluetooth Low Energy (BLE) mesh protocol and sync library for the *FIRST*® Robotics Competition (FRC), built by Red Hawk Robotics (Team 2713). HawkNet is designed so **any device that speaks BLE**, including phones, tablets, laptops, microcontrollers, pit displays, and dedicated relay boxes, can join one shared venue mesh and sync data with no Wi-Fi, no cell service, and no scanning QR codes after every match.

FRC scouting is the first and primary use case. At FRC events, venue rules restrict Wi-Fi networks, cell reception drops in packed arenas, and scanning QR codes from every device after every match slows scouters down. Those rules restrict Wi-Fi, not Bluetooth, and BLE is the only radio HawkNet uses. (HawkNet runs on standard BLE advertising and GATT, not Bluetooth SIG Mesh.)

Every participating device (called a **Peer**) shares one venue-wide **Mesh** and helps carry immutable JSON **Records** across the stands, while each team's data stays end-to-end encrypted inside its own **Channel** (AES-256-GCM). Scouters scan one QR **Channel Invite** at the start of the event, and nobody outside your team can read or tamper with your reports.

> **Alpha release (`v1.0.0-alpha.3`): what runs today**
> - **Working today:** The `:hawk-net` library and the [HawkNet Relay](android/relay/README.md) app, both on Android 12+ (`minSdk 31`).
> - **In progress and open to build:** A roughly $38, no-soldering [ESP32-S3 relay box](firmware/esp32/README.md) designed to sit on a pit table or in the stands and keep a mesh path open without tying up anyone's phone, plus future ports to laptops, pit displays, and other BLE hardware.
> - **Not supported yet:** iPhone and iPad, because Apple's CoreBluetooth doesn't let apps broadcast the 12-byte Scan Response Service Data protocol v1 uses (see [#23](https://github.com/FRC2713/hawk-net/issues/23)).

**Launch page:** [frc2713.github.io/hawk-net](https://frc2713.github.io/hawk-net/) · **Documentation:** [frc2713.github.io/hawk-net/docs/](https://frc2713.github.io/hawk-net/docs/) (quickstart, tutorials, explainers, API reference, and wire spec). New to Bluetooth or mesh networks? Start with [How HawkNet works](https://frc2713.github.io/hawk-net/explainers/how-hawknet-works/) (or [docs/explainer.md](docs/explainer.md)).

![A scouting report hopping device to device in the stands, then carried to the pits by a scout who walks over](docs/images/explainer/3-reports-hop-across-venue.gif)

## Ways to try HawkNet or help out

- **Help test the HawkNet Relay app (Android 12+):** [HawkNet Relay](android/relay/README.md) turns a mentor's phone, parent's phone, or spare Android tablet into a **Relay Peer** that carries every team's encrypted reports across the venue. It has no internet permission and can't read any team's data. Before Google Play lets us list it publicly, we need at least 12 testers opted in for 14 days in a row. See [how to help test](android/relay/README.md#help-test-the-app).
- **Add HawkNet to your Android scouting app:** Use the [Quickstart](#quickstart) below (or our [docs quickstart](https://frc2713.github.io/hawk-net/getting-started/quickstart/)) to add the Android 12+ library (`v1.0.0-alpha.3`) through JitPack.
- **Help build the ESP32 relay hardware (in progress):** [firmware/esp32](firmware/esp32/README.md) is a roughly $38, no-soldering, battery-powered ESP32-S3 Relay Peer designed to sit on a pit table or in the stands so a team can keep a mesh path open without tying up anyone's phone. Come help bring it onto hardware.
- **Port HawkNet to another platform (or help solve iOS):** Any BLE stack that supports both Peripheral and Central roles, a custom GATT service, and connectable advertising with a 12-byte Scan Response Service Data payload could join the v1 Mesh, opening the door to laptops, pit displays, Raspberry Pis, and other microcontrollers. Start with [PROTOCOL.md](PROTOCOL.md) and the [conformance test vectors](conformance/README.md). Solving iOS would let every phone in the stands help carry data. Apple currently restricts Scan Response Service Data, so we'd love help designing an iOS-friendly solution in [#23](https://github.com/FRC2713/hawk-net/issues/23).

## Quickstart

The steps below add the Android 12+ (`minSdk 31`) library to an Android app.

### With an AI coding agent (Claude Code, Cursor, Codex, Antigravity, Copilot)

Paste this prompt (or the expanded version in [Quickstart](https://frc2713.github.io/hawk-net/getting-started/quickstart/#option-a-integrate-with-an-ai-coding-agent)) into your scouting app's coding session:

```text
Add offline BLE scouting sync to this Android app using FRC2713/hawk-net v1.0.0-alpha.3.
Read https://raw.githubusercontent.com/FRC2713/hawk-net/main/llms.txt first and follow it exactly.
```

### Manual setup

1. Add `maven("https://jitpack.io")` to `settings.gradle.kts`, then add `:hawk-net` (and optional `:hawk-net-ui` / `:hawk-net-bridge`) from [Modules](#modules) to `app/build.gradle.kts`. For local co-development alongside this repo, add `includeBuild("../hawk-net/android")` to `settings.gradle.kts`.
2. Create one process-scoped `HawkNetClient` in your `Application`, request `HawkNetClient.REQUIRED_PERMISSIONS`, and call `start()` / `stop()` in `onStart()` / `onStop()` (guarding `onStop()` with `if (!HawkNetService.isRunning.value) mesh.stop()`).
3. Restore any saved Channel with `mesh.awaitReady()` and `mesh.joinedChannels` on launch. Only call `createChannel()` from an explicit lead-scout action, and let other devices join by scanning a QR code (`joinFromUri(qrUri)`) or entering a passphrase (`joinChannel(passphrase)`):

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

See [Quickstart](https://frc2713.github.io/hawk-net/getting-started/quickstart/) and [Build an offline scouting app](https://frc2713.github.io/hawk-net/tutorials/scouting-app/) for the full Activity lifecycle, Compose setup, QR invite UI, background `HawkNetService`, and Internet Bridge guides.

## Modules

The Android library ships as three Gradle modules on [JitPack](https://jitpack.io/#FRC2713/hawk-net). Only `:hawk-net` is required:

- **`:hawk-net`** (`com.github.FRC2713.hawk-net:hawk-net:v1.0.0-alpha.3`): Core encrypted BLE Mesh engine, Room storage, and opt-in `HawkNetService` (merges Android 12+ BLE permissions with `neverForLocation`, zero internet or location permissions).
- **`:hawk-net-ui`** (`com.github.FRC2713.hawk-net:hawk-net-ui:v1.0.0-alpha.3`): Optional Material 3 status badge, live Mesh inspector sheet, and CameraX QR Channel Invite dialogs (merges optional `CAMERA`).
- **`:hawk-net-bridge`** (`com.github.FRC2713.hawk-net:hawk-net-bridge:v1.0.0-alpha.3`): Optional opportunistic HTTPS uplink and HTTP / The Blue Alliance (TBA) downlink bridge (merges `INTERNET`).

See [Modules overview](https://frc2713.github.io/hawk-net/getting-started/modules/) for permission opt-outs and [Android API reference](https://frc2713.github.io/hawk-net/reference/android-api/) for the full public API.

## How it works

Every **Peer** (any BLE-capable device running HawkNet) acts as both a BLE Peripheral and a BLE Central. There is no hub or server: Peers sync with whichever Peers are in range and pass Records along, so losing one Peer only removes one path.

![A hub-and-spoke network failing when its router goes down, next to a mesh that routes around a missing device](docs/images/explainer/2-star-vs-mesh.gif)

- **Digest-gated discovery.** Each Peer advertises a short 7-byte **State Digest** (a fingerprint of its stored Record UUIDs). When two nearby Peers have the same digest, they skip connecting altogether.
- **Collision-free scheduling.** When digests differ, deterministic **Pairwise-Hash tie-breaking** picks one Peer to connect so both Peers don't collide trying to call each other at once. When several Peers are nearby, the scheduler prioritizes healthy same-Channel Peers first, then ranks candidates by signal strength (RSSI), reliability, throughput, and **Relay Willingness**.
- **End-to-end encrypted Channels.** Records are compressed with raw DEFLATE and encrypted with AES-256-GCM using a 256-bit Channel key. Immutable **Envelope** fields are bound as Additional Authenticated Data (AAD), so non-member Peers can relay Envelopes using only an opaque 8-byte `channelId` without reading or tampering with them.
- **Two-tier storage.** Your own **Subscribed Channel** Records are stored durably and transfer first with no cap. Other teams' **Foreign Channel** Records live in a bounded, role-scaled **Relay Buffer** (see [PROTOCOL.md §7](PROTOCOL.md#7-relay-buffer-guardrails-and-anti-loop-termination)) that evicts lower-ranked entries first (LRU within the same `encounterScore`).
- **Anti-loop convergence.** As soon as a Peer stores new Records, its State Digest changes so nearby Peers pull them onward. Anti-loop tracking prevents reconnect loops when Relay Buffer limits leave two Peers with unequal digests.

![Encrypted Record Envelope: cleartext routing fields bound as AAD around AES-256-GCM ciphertext](docs/images/encrypted-envelope.jpg)

![Two-tier storage: durable Subscribed Channels vs. bounded Relay Buffer](docs/images/two-tier-storage.jpg)

For the byte-exact v1 wire specification, see [PROTOCOL.md](PROTOCOL.md) and the [conformance test vectors](conformance/README.md).

## Hardware benchmarks

Measured in our own tests on 7 Samsung Galaxy Tab A11+ 5G (`SM-X238U`, Android 16) tablets using realistic ~2 KB JSON scouting reports with randomized action arrays (~2.7x raw DEFLATE compression before encryption):

- **Point-to-point throughput:** up to **110.1 KB/s** compressed wire rate (187 reports / ~375 KB raw JSON in 1.31 s; ~600-report full regional pull in 6.03 s).
- **7-tablet Mesh convergence (`-62` to `-102 dBm` across rooms):** **4 s** single-record fan-out from the farthest tablet, **6 s** simultaneous match submits across all 7 tablets, **7 s** 50-report burst fan-out, and **28 s** for 140 simultaneous reports (20 per tablet).

Full charts and methodology: [Hardware benchmarks](https://frc2713.github.io/hawk-net/explainers/benchmarks/).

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
├── site/                   # Launch page and Astro Starlight documentation (GitHub Pages)
├── llms.txt                # Self-contained integration guide and guardrails for AI coding agents
├── Makefile                # Shortcuts: make test, make android, make firmware, make site
├── AGENTS.md               # Repository rules for coding agents
└── LICENSE                 # MIT License
```

The Android library and Relay app are the first working implementations. The [ESP32 firmware](firmware/esp32/README.md) is an in-progress C++ Relay Peer designed to give teams a cheap standalone box they can leave in the stands or pits. Help build it, or port the protocol to laptops, pit displays, or other BLE hardware. Apple / iOS support isn't available yet and is tracked in [#23](https://github.com/FRC2713/hawk-net/issues/23).

## Building and testing locally

Run `make test` from the repo root to run the Android, firmware, and conformance tests together.

The Android build needs JDK 21 and Android SDK platforms 35 and 36. Run Gradle from `android/` (put `local.properties` there too):

```bash
cd android

# Run all pure-JVM unit tests (including conformance vectors)
./gradlew testDebugUnitTest

# Build release AARs for all library modules and the demo harness debug APK
./gradlew :hawk-net:assembleRelease :hawk-net-ui:assembleRelease :hawk-net-bridge:assembleRelease :app:assembleDebug

# Publish all three library modules to local ~/.m2
./gradlew publishToMavenLocal

# Install the demo harness on a connected Android device
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

## Further reading

- [Documentation site](https://frc2713.github.io/hawk-net/docs/): tutorials, explainers, interactive Pairwise-Hash demo, recipes, and Android API reference.
- [PROTOCOL.md](PROTOCOL.md): platform-neutral v1 wire specification for non-Android implementers.
- [conformance/](conformance/README.md): byte-exact JSON test vectors for covered wire primitives.
- [llms.txt](llms.txt): self-contained integration recipes and guardrails for AI coding assistants.
- [GLOSSARY.md](GLOSSARY.md): canonical domain vocabulary.
- [docs/research/venue-scale-simulation.md](docs/research/venue-scale-simulation.md): venue-scale Mesh simulation research report.
- [LICENSE](LICENSE): MIT License.
