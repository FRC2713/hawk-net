# hawk-mesh

Offline, BLE-only peer-to-peer JSON gossip sync library for Android (`minSdk 31`, Android 12+), built by Red Hawk Robotics (FRC Team 2713).

FRC competition venues prohibit rogue Wi-Fi and Wi-Fi Direct hotspots in the stands, cellular reception often drops during playoffs, and scanning QR codes after every match slows down scouters. `hawk-mesh` syncs immutable JSON records across nearby Android tablets using Bluetooth Low Energy alone, with no central server, no internet connection, and no QR scanning.

## How it works

Every tablet running an app with `hawk-mesh` acts as both a BLE Peripheral and a BLE Central while the app is open in the foreground.

1. **Idle discovery via State Digest.** Each tablet generates a persistent random 4-byte `peerId` on first launch and computes an 8-byte **State Digest** (truncated SHA-256 of its sorted record UUIDs). It broadcasts the 128-bit Service UUID in its BLE advertisement and the 12-byte `peerId + digest` payload in its Scan Response. When nearby tablets have matching digests, zero GATT connections are opened.
2. **Deterministic tie-breaking and RSSI priority.** When a tablet spots a peer whose digest differs from its own, only the tablet with the lexicographically higher `peerId` initiates a GATT connection. If multiple peers need sync, the scheduler picks the neighbor with the strongest RSSI first so edge-of-range tablets relay through closer intermediate tablets instead of stalling on weak links.
3. **Bidirectional GATT Sync Session.** The initiator connects with `CONNECTION_PRIORITY_HIGH`, requests `MTU 517`, and runs a single bidirectional reconciliation over two characteristics (`RX` with `WRITE_TYPE_NO_RESPONSE`, `TX` with `NOTIFY`). Both sides exchange UUID manifests, stream missing gzip-compressed records in 512-byte-capped frames with CRC32 verification, persist them to local SQLite/Room, and disconnect.
4. **Automatic multi-hop relay.** As soon as a tablet persists newly received records, it recomputes its State Digest and updates its BLE advertisement. Neighbors see the new digest, clear their retry cooldown for that peer, and pull the records onward across the stands.

```mermaid
sequenceDiagram
    participant A as Tablet A (higher peerId)
    participant B as Tablet B (lower peerId)

    A->>B: BLE Adv (Service UUID) + ScanResp (peerIdA, digestA)
    B->>A: BLE Adv (Service UUID) + ScanResp (peerIdB, digestB)
    Note over A,B: digestA != digestB and peerIdA > peerIdB

    A->>B: GATT connect (4s timeout, HIGH priority, MTU 517)
    A->>B: MANIFEST (gzipped sorted UUIDs)
    B->>A: WANT (UUIDs B is missing)
    B->>A: RECORD frames (missing on A, gzip + CRC32)
    B->>A: SYNC_DONE
    A->>B: RECORD frames (missing on B, gzip + CRC32)
    A->>B: SYNC_DONE
    A->>B: Disconnect cleanly
    Note over A,B: Both recompute State Digest and re-advertise
```

### Wire framing and limits

- **Single record cap:** 32 KB of uncompressed UTF-8 JSON.
- **Frame header:** 7 bytes (`frameType: 1B`, `transferId: 2B`, `chunkIndex: 2B`, `totalChunks: 2B`), clamped to Bluetooth's 512-byte maximum GATT attribute length so it works cleanly on Android 14 through 16.
- **Immutability:** Records are append-only and keyed by UUID. Corrections publish a new record with a new UUID. `clearLocalRecords()` wipes only the local tablet without propagating delete tombstones, so a wiped tablet automatically catches back up from nearby peers.

## Installation

`hawk-mesh` is published via [JitPack](https://jitpack.io/#FRC2713/hawk-mesh).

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

Add the library to your app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.FRC2713:hawk-mesh:v0.1.0")
}
```

Required Android 12+ Bluetooth permissions (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_ADVERTISE`, and `BLUETOOTH_CONNECT`) are declared in the library manifest and merged automatically into your app.

For local co-development when editing `hawk-mesh` and your scouting app side by side, add `includeBuild("../hawk-mesh")` to your app's `settings.gradle.kts`.

## Examples

### 1. Start and stop the mesh in an Activity

```kotlin
class MainActivity : ComponentActivity() {
    private lateinit var mesh: BleMeshClient

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            mesh.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mesh = BleMeshClient.create(this)
    }

    override fun onStart() {
        super.onStart()
        if (BleMeshClient.hasRequiredPermissions(this)) {
            mesh.start()
        } else {
            permissionLauncher.launch(BleMeshClient.REQUIRED_PERMISSIONS)
        }
    }

    override fun onStop() {
        super.onStop()
        mesh.stop()
    }
}
```

### 2. Publish a match scouting report

```kotlin
lifecycleScope.launch(Dispatchers.IO) {
    mesh.publish(
        recordType = RecordTypes.MATCH_REPORT,
        jsonPayload = reportJson,
        uuid = reportUuid, // optional; defaults to a random UUID
    )
}
```

### 3. Lead scout tablet: observe reports and push a schedule or note

Because every record carries a `recordType`, a lead scout tablet can collect match reports while pushing schedules, station assignments, or qualitative notes back down the same mesh:

```kotlin
// Collect all match reports as they arrive over BLE
val matchReports by mesh
    .observeRecordsByType(RecordTypes.MATCH_REPORT)
    .collectAsState(initial = emptyList())

// Read the most recent match schedule pushed by the lead tablet
val latestSchedule: MeshRecord? = mesh.getLatestByType(RecordTypes.SCHEDULE)

// Push a super-scouting note to all nearby tablets
mesh.publish(
    recordType = RecordTypes.SUPER_SCOUT_NOTE,
    jsonPayload = """{"match_key":"2026mawor_qm14","team":125,"note":"Intake jammed in teleop"}""",
)
```

### 4. Show live peer sync status in Jetpack Compose

```kotlin
val isRunning by mesh.isRunning.collectAsState()
val peers by mesh.peers.collectAsState()

Text(if (isRunning) "Mesh active (${peers.size} peers)" else "Mesh stopped")
peers.forEach { peer ->
    val status = when {
        peer.isSyncing -> "Syncing"
        peer.isInSync -> "In sync"
        else -> "Pending"
    }
    Text("${peer.peerIdHex} (${peer.rssi} dBm) - $status")
}
```

### 5. Isolate a separate test mesh

Pass a custom `MeshConfig` if you want a separate BLE Service UUID or SQLite database name (for example, to avoid colliding with competition tablets during lab testing):

```kotlin
val testMesh = BleMeshClient.create(
    context = this,
    config = MeshConfig(
        serviceUuid = UUID.fromString("27139999-7268-7220-7363-6f7574696e67"),
        databaseName = "scouting_test.db",
    ),
)
```

## Public API

Everything under `org.frc2713.blemesh.ble`, `data`, and `protocol` is `internal`. Consuming apps only interact with five types in `org.frc2713.blemesh`:

| Type | Purpose |
| --- | --- |
| `BleMeshClient` | Entry point: `create`, `start`, `stop`, `publish`, `observeRecords`, `observeRecordsByType`, `getLatestByType`, `clearLocalRecords`, `peerIdHex`, `displayLabel`, `isRunning`, `localDigestHex`, `peers`, `logs`, `REQUIRED_PERMISSIONS`, `hasRequiredPermissions`. |
| `MeshRecord` | Immutable synced record: `uuid`, `recordType`, `jsonPayload`, `originPeerId`, `hopCount`, `createdAtMs`, `receivedAtMs`. |
| `MeshPeer` | Live neighbor snapshot: `peerIdHex`, `address`, `rssi`, `digestHex`, `isInSync`, `isSyncing`, `weInitiate`, `lastSeenMs`. |
| `MeshConfig` | Optional `serviceUuid` and `databaseName` overrides. |
| `RecordTypes` | Standard type constants (`match_report`, `schedule`, `assignment`, `heartbeat`, `super_scout_note`, `pit_report`). Any non-blank string up to 64 characters is accepted. |

## Codebase overview

```text
hawk-mesh/
├── ble-mesh-sync/                                   # Published Android library module
│   └── src/main/java/org/frc2713/blemesh/
│       ├── BleMeshClient.kt                         # Public facade and permission helpers
│       ├── MeshTypes.kt                             # Public data classes and RecordTypes
│       ├── data/
│       │   ├── MeshDatabase.kt                      # Room SQLite database
│       │   ├── RecordEntity.kt                      # Records table indexed by (recordType, createdAtMs)
│       │   ├── RecordDao.kt                         # Queries and idempotent insertIgnore
│       │   └── PeerIdentityStore.kt                 # Persistent 4-byte peerId and display label
│       ├── protocol/
│       │   └── MeshProtocol.kt                      # Pure-JVM State Digest, gzip+CRC32 codec, chunking/reassembly
│       └── ble/
│           ├── BleMeshManager.kt                    # Advertising, scanning, RSSI-prioritized scheduler
│           ├── BleGattServerController.kt           # GATT Peripheral with sequential inbound Channel
│           └── BleGattClientSession.kt              # GATT Central session with 4s connect timeout & MTU 517
├── app/                                             # Thin Compose demo and hardware test harness
├── GLOSSARY.md                                      # Canonical domain terms
└── docs/adr/                                        # Architecture decision records
```

## Hardware benchmarks

Measured on 7 Samsung Galaxy Tab A11+ 5G (`SM-X238U`, Android 16) tablets using realistic ~2 KB JSON scouting reports with randomized action arrays (~2.7x gzip ratio):

### Point-to-point throughput

| Workload | Raw JSON | Wire bytes, gzipped | Transfer time | Wire rate |
| --- | --- | --- | --- | --- |
| 50x 2 KB push, Write No-Response | ~100 KB | 39.5 KB | 0.40 s | 95.5 KB/s |
| 187x 2 KB push, Write No-Response | ~375 KB | 147.3 KB | 1.31 s | 110.1 KB/s |
| ~600x 2 KB pull, Notify (full regional event) | ~1.2 MB | 437.8 KB | 6.03 s | 71.0 KB/s |

### Multi-tablet distributed mesh (`-62` to `-102 dBm` across rooms)

| Test | Convergence time |
| --- | --- |
| 1-to-N fan-out from farthest tablet (`-88` to `-102 dBm`) | 4 s |
| Simultaneous match submits across all tablets | 6 s |
| 50-report (~100 KB raw) fan-out from farthest tablet | 7 s |

## Building and testing locally

Requires JDK 21 and Android SDK platform 35:

```bash
# Run pure-JVM protocol unit tests
./gradlew :ble-mesh-sync:testDebugUnitTest

# Build the release AAR (ble-mesh-sync/build/outputs/aar/ble-mesh-sync-release.aar)
./gradlew :ble-mesh-sync:assembleRelease

# Publish to local ~/.m2 for testing in another local repo
./gradlew :ble-mesh-sync:publishToMavenLocal

# Build and install the demo harness APK
./gradlew :app:assembleDebug
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

## Further reading

- [GLOSSARY.md](GLOSSARY.md): canonical definitions for Record, Record Type, Peer, Peer ID, Mesh, State Digest, Manifest, and Sync Session.
- [0001-ble-only-gatt-gossip-sync.md](docs/adr/0001-ble-only-gatt-gossip-sync.md): why BLE-only GATT gossip over immutable UUID-keyed records was chosen instead of Google Nearby Connections or Bluetooth SIG Mesh.
- [0002-state-digest-and-tie-breaking.md](docs/adr/0002-state-digest-and-tie-breaking.md): why advertised State Digests and higher-`peerId` tie-breaking are used.
