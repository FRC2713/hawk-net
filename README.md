# hawk-mesh

Offline, BLE-only peer-to-peer JSON gossip sync library for Android (`minSdk 31`, Android 12+), built by Red Hawk Robotics (FRC Team 2713).

Zero Wi-Fi, zero cellular, zero QR scanning. Every tablet running an app with `hawk-mesh` advertises a compact 8-byte State Digest of its records over BLE, negotiates `MTU 517` over GATT when a neighbor's digest differs, prioritizes the strongest RSSI peer first, and relays gzip-compressed, CRC32-verified immutable JSON records (up to 32 KB each) across multiple hops.

## Installing via JitPack

Add JitPack to your `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

Add the dependency in `app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.FRC2713:hawk-mesh:v0.1.0")
}
```

Required Android 12+ Bluetooth permissions (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`) are declared in the library manifest and merged automatically.

## Quickstart

```kotlin
val mesh = BleMeshClient.create(context)

// Call in Activity onStart() / onStop() for foreground-only syncing
if (BleMeshClient.hasRequiredPermissions(this)) {
    mesh.start()
} else {
    permissionLauncher.launch(BleMeshClient.REQUIRED_PERMISSIONS)
}

// Publish any immutable JSON record (up to 32 KB)
lifecycleScope.launch(Dispatchers.IO) {
    mesh.publish(
        recordType = RecordTypes.MATCH_REPORT,
        jsonPayload = reportJson,
        uuid = reportUuid, // optional; defaults to random UUID
    )
}

// Observe all synced records, or filter by recordType
val matchReports by mesh.observeRecordsByType(RecordTypes.MATCH_REPORT)
    .collectAsState(initial = emptyList())
val peers by mesh.peers.collectAsState()
```

### Public API

- `BleMeshClient`: `create`, `start`, `stop`, `publish`, `observeRecords`, `observeRecordsByType`, `getLatestByType`, `clearLocalRecords`, `peerIdHex`, `displayLabel`, `isRunning`, `localDigestHex`, `peers`, `logs`, `REQUIRED_PERMISSIONS`, `hasRequiredPermissions`.
- `MeshRecord`: immutable record with `uuid`, `recordType`, `jsonPayload`, `originPeerId`, `hopCount`, `createdAtMs`, `receivedAtMs`.
- `MeshPeer`: discovered peer snapshot with `peerIdHex`, `rssi`, `digestHex`, `isInSync`, `isSyncing`, `weInitiate`.
- `MeshConfig`: optional custom `serviceUuid` and `databaseName`.
- `RecordTypes`: standard type constants (`match_report`, `schedule`, `assignment`, `heartbeat`, `super_scout_note`, `pit_report`). Any non-blank string up to 64 characters is supported.

## Hardware benchmarks

Measured across 7 Samsung Galaxy Tab A11+ 5G (`SM-X238U`) tablets using realistic ~2 KB JSON scouting reports:

- **Point-to-point throughput**: 71 to 110 KB/s gzipped on the wire (~190 to 300 KB/s uncompressed JSON). A full 600-report regional event (~1.2 MB raw JSON) syncs in ~6 to 8 seconds.
- **Distributed multi-hop fan-out** (`-62` to `-102 dBm` across rooms): 1-to-N fan-out converged in 4 seconds, simultaneous match submits converged in 6 seconds, and a 50-report (~100 KB raw) burst converged in 7 seconds.

## Repo layout

- `:ble-mesh-sync`: the Android library module published to JitPack.
- `:app`: thin Compose test harness consuming `project(":ble-mesh-sync")` for multi-tablet hardware testing.
- [GLOSSARY.md](GLOSSARY.md) and [docs/adr/](docs/adr/): domain vocabulary and architecture decision records.
