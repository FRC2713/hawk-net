# hawk-net

Open-source, offline BLE peer-to-peer encrypted gossip Mesh library for Android (`minSdk 31`, Android 12+), built by Red Hawk Robotics (FRC Team 2713).

FRC competition venues prohibit rogue Wi-Fi and Wi-Fi Direct hotspots in the stands, cellular reception drops during busy matches, and scanning QR codes after every match slows down scouters. `hawk-net` syncs immutable JSON Records across nearby Android tablets over Bluetooth Low Energy alone, with no central server, no internet connection, and no per-match QR scanning.

In `v1.0.0-alpha.2`, every team running a HawkNet-powered app shares one venue-wide BLE Mesh so neighboring teams' tablets relay traffic across the stands, while every team's Records stay end-to-end encrypted inside AES-256-GCM Channels.

**Documentation:** [frc2713.github.io/hawk-net](https://frc2713.github.io/hawk-net/) (tutorials, explainers, integration recipes, API reference, and wire spec). New to Bluetooth or mesh networks? Start with [How HawkNet works](https://frc2713.github.io/hawk-net/explainers/how-hawknet-works/) (or [docs/explainer.md](docs/explainer.md) in the repo).

![A scouting report hopping tablet to tablet in the stands, then carried to the pits by a scout who walks over](docs/images/explainer/3-reports-hop-across-venue.gif)

## Quickstart

### With an AI coding agent (Claude Code, Cursor, Codex, Antigravity, Copilot)

Paste this prompt into your scouting app's coding session:

```text
Add offline BLE scouting sync to this Android app using FRC2713/hawk-net v1.0.0-alpha.2.
Read https://raw.githubusercontent.com/FRC2713/hawk-net/main/llms.txt first and follow it exactly.

Specifically:
1. Add JitPack to settings.gradle.kts and add com.github.FRC2713.hawk-net:hawk-net:v1.0.0-alpha.2 (and com.github.FRC2713.hawk-net:hawk-net-ui:v1.0.0-alpha.2 if this app uses Jetpack Compose).
2. Create a single process-scoped HawkNetClient in Application (or a retained ViewModel) via HawkNetClient.create(this), with runtime HawkNetClient.REQUIRED_PERMISSIONS checks and start()/stop() in onStart()/onStop(). Keep the default Service UUID so we share the venue Mesh.
3. Let the lead scout create an encrypted Channel via createChannel() and share it with ChannelInviteQrDialog, and let other tablets join via ChannelInviteJoinDialog (which includes the built-in CameraX QR scanner). Do not hardcode Channel keys or passphrases in git.
4. Publish our scouting JSON reports through channel.publish(RecordTypes.MATCH_REPORT, json) and observe synced reports with channel.observeRecordsByType(RecordTypes.MATCH_REPORT).
5. If using Compose, add HawkNetStatusBadge in the top bar wired to HawkNetInspectorSheet so scouters can see nearby Peers and sync status.
```

### Manual setup

1. Add `maven("https://jitpack.io")` to `settings.gradle.kts` and `implementation("com.github.FRC2713.hawk-net:hawk-net:v1.0.0-alpha.2")` (plus optional `:hawk-net-ui:v1.0.0-alpha.2`) to `app/build.gradle.kts`.
2. Create a process-scoped `HawkNetClient.create(this)` in your `Application` (or retained `ViewModel`), request `HawkNetClient.REQUIRED_PERMISSIONS`, and call `start()` / `stop()` in `onStart()` / `onStop()`.
3. Join or create an encrypted Channel (`createChannel()`, `joinFromUri(qrUri)`, or `joinChannel(passphrase)`), then call `channel.publish(...)` and `channel.observeRecordsByType(...)`. See [Examples](#examples) below for complete Kotlin and Compose snippets.

## How it works

Building a non-Android Peer (iOS, Flutter, desktop, or Raspberry Pi)? See [PROTOCOL.md](PROTOCOL.md) for the complete, byte-exact v1 wire specification, and test your implementation against the vectors in [conformance/](conformance/README.md).

Every Peer running an app with `hawk-net` acts as both a BLE Peripheral and a BLE Central. There is no hub: Peers sync with whichever Peers are in range and pass Records along, so losing one tablet only removes one path.

![A hub-and-spoke network failing when its router goes down, next to a mesh that routes around a missing tablet](docs/images/explainer/2-star-vs-mesh.gif)

1. **Idle discovery via State Digest.** Each Peer generates a persistent random 4-byte `Peer ID` on first launch and computes a 7-byte `State Digest` (truncated SHA-256 of its sorted Record UUIDs). It broadcasts the canonical 128-bit Service UUID in its BLE advertisement and a 12-byte Scan Response (`1B version/flags + 4B peerId + 7B stateDigest`). No team numbers or Channel names are broadcast. When nearby Peers have matching digests, zero GATT connections open.

   ![Peers advertising their State Digest; matching Peers stay quiet and a mismatched Peer connects to sync](docs/images/explainer/1-ble-advertising.gif)

2. **Pairwise-Hash tie-breaking and RSSI priority.** When a Peer sees another Peer with a different `State Digest`, both Peers compute `SHA-256(min(peerIdA, peerIdB) || max(peerIdA, peerIdB))` and use bit 0 to pick the single GATT `Sync Session` initiator (`1` = higher `Peer ID`, `0` = lower `Peer ID`). Every Peer initiates roughly half of its edges for parallel $O(\log N)$ fan-out without simultaneous-connect collisions. When multiple Peers need sync, the scheduler picks the strongest RSSI first so edge-of-range tablets relay through closer Peers.
3. **End-to-end encrypted Channels.** Records are encrypted with `AES-256-GCM` using a 256-bit Channel key (random or PBKDF2-derived from a passphrase) with the immutable `Envelope` metadata bound as Associated Authenticated Data (AAD). Non-member Peers see only an opaque 8-byte `channelId` derived from the key and can relay the Envelope without reading or tampering with it.

   ![A locked Record passing through another team's Peer, which can't open it, and unlocked by the Channel member](docs/images/explainer/4-encrypted-relay.gif)

   ![Encrypted Record Envelope — cleartext routing Envelope bound as AAD around AES-256-GCM ciphertext](docs/images/encrypted-envelope.jpg)

4. **Per-Channel Manifests and bounded Relay Buffer.** During a bidirectional GATT Sync Session (`CONNECTION_PRIORITY_HIGH`, `MTU 517`, `RX` Write No-Response, `TX` Notify), Peers exchange per-Channel Manifests tagged as subscribed or relaying. Subscribed Channels always transfer first and uncapped. Foreign Records are held in a bounded `Relay Buffer` (defaults: 4 MB total, 512 KB per foreign Channel, 2-hour TTL, 8 max hops, 64 foreign Records per session) with LRU eviction that never touches subscribed Records.

   ![Two-tier storage — durable Subscribed Channels vs. bounded Relay Buffer](docs/images/two-tier-storage.jpg)

5. **Anti-loop termination and multi-hop propagation.** After storing new Records, a Peer recomputes its `State Digest` and updates its BLE advertisement so neighbors pull the Records onward. If two Peers still have mismatched digests after a clean Sync Session (for example, due to Relay Buffer caps), the initiator records the remote digest and waits until either side's digest changes before reconnecting.

```mermaid
sequenceDiagram
    participant A as Peer A (Pairwise-Hash initiator)
    participant B as Peer B (Server)

    A->>B: BLE Adv (Service UUID) + ScanResp (v1, flags, peerIdA, digestA)
    B->>A: BLE Adv (Service UUID) + ScanResp (v1, flags, peerIdB, digestB)
    Note over A,B: digestA != digestB and Pairwise-Hash selects A

    A->>B: GATT connect (4s timeout, HIGH priority, MTU 517)
    A->>B: MANIFEST (inline UUIDs or 16-bucket Merkle hashes per Channel)
    B->>A: MANIFEST (inline UUIDs or 16-bucket Merkle hashes per Channel)
    opt Any bucketed Channel digest differs
        B->>A: BUCKET_REQ (mismatched bucket bitmask per Channel)
        A->>B: BUCKET_REQ (mismatched bucket bitmask per Channel)
        A->>B: BUCKET_UUIDS (UUIDs in requested buckets)
        B->>A: BUCKET_UUIDS (UUIDs in requested buckets)
    end
    B->>A: WANT (subscribed first, then capped foreign)
    A->>B: WANT (subscribed first, then capped foreign)
    B->>A: RECORD frames (DEFLATE-then-encrypt Envelopes + CRC32)
    B->>A: SYNC_DONE
    A->>B: RECORD frames (DEFLATE-then-encrypt Envelopes + CRC32)
    A->>B: SYNC_DONE
    A->>B: Disconnect cleanly
    Note over A,B: Both recompute State Digest and re-advertise
```

## Modules

`hawk-net` ships as three Gradle modules published on JitPack. Only `:hawk-net` is required.

| Module | Artifact | Purpose |
| --- | --- | --- |
| Core Mesh | `com.github.FRC2713.hawk-net:hawk-net:v1.0.0-alpha.2` | Encrypted BLE Mesh engine, Room storage, `HawkNetClient`, `HawkNetChannel`, `HawkNetStats`, and opt-in `HawkNetService`. |
| Compose UI (optional) | `com.github.FRC2713.hawk-net:hawk-net-ui:v1.0.0-alpha.2` | Drop-in Material 3 `HawkNetStatusBadge`, `HawkNetInspectorSheet`, QR `ChannelInviteQrDialog`, `ChannelInviteJoinDialog` (with built-in CameraX QR scanner), and pure-JVM QR codec. |
| Internet Bridge (optional) | `com.github.FRC2713.hawk-net:hawk-net-bridge:v1.0.0-alpha.2` | Opportunistic HTTP uplink (decrypted or blind encrypted Envelope export) and HTTP/TBA downlink into the offline Mesh. |

## Installation

`hawk-net` is published via [JitPack](https://jitpack.io/#FRC2713/hawk-net).

Add JitPack to `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

Add the modules you need to your app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.FRC2713.hawk-net:hawk-net:v1.0.0-alpha.2")

    // Optional Compose UI components
    implementation("com.github.FRC2713.hawk-net:hawk-net-ui:v1.0.0-alpha.2")

    // Optional HTTP/TBA uplink & downlink bridge
    implementation("com.github.FRC2713.hawk-net:hawk-net-bridge:v1.0.0-alpha.2")
}
```

Required Android 12+ Bluetooth permissions (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_ADVERTISE`, and `BLUETOOTH_CONNECT`) are declared in `:hawk-net` and merged automatically. `:hawk-net-ui` merges `android.permission.CAMERA` for the built-in `ChannelInviteQrScannerDialog`; if your app only uses `HawkNetStatusBadge` / `HawkNetInspectorSheet` and does not need the camera scanner, opt out in your app's `AndroidManifest.xml` with `<uses-permission android:name="android.permission.CAMERA" tools:node="remove" />`. `:hawk-net-bridge` declares `INTERNET`.

For local co-development alongside your scouting app, add `includeBuild("../hawk-net/android")` to your app's `settings.gradle.kts`.

## Examples

### 1. Start the Mesh and join an encrypted Channel

Create one `HawkNetClient` per process (in your `Application` class or a retained `ViewModel`) so Activity rotations do not spawn competing BLE instances; call `close()` if you ever tear down a client permanently:

```kotlin
class ScoutingApplication : Application() {
    val mesh: HawkNetClient by lazy { HawkNetClient.create(this) }
}

class MainActivity : ComponentActivity() {
    private val mesh: HawkNetClient
        get() = (application as ScoutingApplication).mesh
    private var channel: HawkNetChannel? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            mesh.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        lifecycleScope.launch(Dispatchers.IO) {
            // Create a random 256-bit Channel (share via channel.toInviteUri() / QR),
            // or derive a shared key from a passphrase, or join from a scanned URI:
            channel = mesh.createChannel(name = "Team 2713 - Worcester")
            // channel = mesh.joinChannel(passphrase = "team-secret", name = "Team 2713")
            // channel = mesh.joinFromUri("hawknet://v1/channel?k=...&name=Team%202713")
        }
    }

    override fun onStart() {
        super.onStart()
        if (HawkNetClient.hasRequiredPermissions(this)) {
            when (val result = mesh.start()) {
                is HawkNetStartResult.Failure -> Log.w("HawkNet", "${result.reason}: ${result.message}")
                HawkNetStartResult.Started, HawkNetStartResult.AlreadyRunning -> Unit
            }
        } else {
            permissionLauncher.launch(HawkNetClient.REQUIRED_PERMISSIONS)
        }
    }

    override fun onStop() {
        super.onStop()
        mesh.stop()
    }
}
```

### 2. Publish and observe Records in a Channel

```kotlin
// Publish a match scouting report (max 32 KB UTF-8 JSON; throws DuplicateRecordException on duplicate UUID)
lifecycleScope.launch(Dispatchers.IO) {
    val activeChannel = channel ?: return@launch
    activeChannel.publish(
        recordType = RecordTypes.MATCH_REPORT,
        jsonPayload = reportJson,
        uuid = reportUuid, // optional; defaults to a random UUID
    )
}

// Observe all match reports in Compose with lifecycle awareness as they arrive over BLE
val joinedChannels by mesh.joinedChannels.collectAsStateWithLifecycle()
val activeChannel = joinedChannels.firstOrNull()
val matchReports by remember(activeChannel) {
    activeChannel?.observeRecordsByType(RecordTypes.MATCH_REPORT) ?: flowOf(emptyList())
}.collectAsStateWithLifecycle(initialValue = emptyList())

// Read the most recent match schedule pushed by a lead tablet
val latestSchedule: HawkNetRecord? = activeChannel?.getLatestByType(RecordTypes.SCHEDULE)
```

### 3. Drop-in Compose UI (`:hawk-net-ui`)

```kotlin
var showInspector by remember { mutableStateOf(false) }
var shareChannel by remember { mutableStateOf<HawkNetChannel?>(null) }
var showJoinDialog by remember { mutableStateOf(false) }

HawkNetStatusBadge(client = mesh, onClick = { showInspector = true })

if (showInspector) {
    HawkNetInspectorSheet(
        client = mesh,
        onDismissRequest = { showInspector = false },
        onShareChannel = { shareChannel = it },
        onJoinChannelClick = { showJoinDialog = true },
    )
}

shareChannel?.let { ch ->
    ChannelInviteQrDialog(channel = ch, onDismissRequest = { shareChannel = null })
}

if (showJoinDialog) {
    ChannelInviteJoinDialog(client = mesh, onDismissRequest = { showJoinDialog = false })
}
```

### 4. Opt-in screen-off relaying (`HawkNetService`)

Foreground-only scouting apps do not need a background service. For mentor pocket relays or dedicated relay tablets, declare `HawkNetService` in your app's `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

<application>
    <service
        android:name="org.frc2713.hawknet.HawkNetService"
        android:exported="false"
        android:foregroundServiceType="connectedDevice" />
</application>
```

Then start and stop it with your existing `HawkNetClient`:

```kotlin
HawkNetService.start(
    context = this,
    client = mesh,
    notification = HawkNetNotificationConfig(
        title = "HawkNet Mesh Active",
        contentText = "Relaying encrypted scouting Records over BLE",
    ),
)

// Later:
HawkNetService.stop(this)
```

### 5. Opportunistic Internet Bridge (`:hawk-net-bridge`)

On a lead tablet or mentor phone that occasionally regains cellular or Wi-Fi:

```kotlin
val uplink = HawkNetUplinkBridge(
    uploadedStore = SharedPreferencesUploadedRecordStore(context),
)

// Push decrypted team Records to your team backend with local UUID deduplication
uplink.startDecryptedUplink(
    scope = appScope,
    channel = teamChannel,
    config = UplinkConfig(
        endpointUrl = "https://scouting.example.org/api/records",
        headers = mapOf("Authorization" to "Bearer $token"),
    ),
)

// Or forward raw encrypted Envelopes without decrypting payloads
uplink.startBlindEnvelopeUplink(
    scope = appScope,
    client = mesh,
    config = UplinkConfig(endpointUrl = "https://relay.example.org/api/envelopes"),
)

// Pull TBA v3 schedules (with ETag caching and automatic 32 KB JSON array chunking) into the Mesh
val downlink = HawkNetDownlinkBridge()
downlink.startPolling(
    scope = appScope,
    channel = teamChannel,
    config = DownlinkConfig.forTba(eventKey = "2026mawor", apiKey = tbaApiKey),
    intervalMs = 60_000L,
    onError = { err -> Log.w("HawkNet", "Downlink poll failed: ${err.message}") },
)
```

## Public API

### `:hawk-net` (`org.frc2713.hawknet`)

Everything under `ble`, `data`, `engine`, and `protocol` is `internal`.

| Type | Purpose |
| --- | --- |
| `HawkNetClient` | Entry point (`AutoCloseable`): `create`, `start` (returns `HawkNetStartResult`), `stop`, `close`, `awaitReady`, `setRelayRole`, `clearRelayBuffer`, `createChannel`, `joinChannel`, `joinFromUri`, `getChannel`, `observeRawEnvelopes`, `peerIdHex`, `displayLabel`, `state` (`StateFlow<HawkNetState>`), `isRunning`, `localDigestHex`, `peers`, `stats`, `logs`, `joinedChannels`, `REQUIRED_PERMISSIONS`, `hasRequiredPermissions`. |
| `HawkNetChannel` | Encrypted Channel handle: `channelIdHex`, `name`, `publish` (optional `uuid` and `ttlSec`; throws `DuplicateRecordException` on duplicate UUID), `observeRecords`, `observeRecordsByType`, `observeRawEnvelopes`, `getLatestByType`, `clearLocalRecords`, `toInviteUri`, `leave`. |
| `HawkNetChannelInvite` | Public Channel Invite validator (`parseMetadata`, `isValid`, `HawkNetChannelInviteMetadata`) without exposing raw symmetric key bytes. |
| `HawkNetRecord` | Decrypted immutable Record: `uuid`, `channelIdHex`, `recordType`, `jsonPayload`, `originPeerId`, `hopCount`, `createdAtMs`, `receivedAtMs`. |
| `HawkNetEnvelope` | Raw encrypted wire Envelope exposed for blind export without decryption. |
| `HawkNetPeer` | Live neighbor snapshot: `peerIdHex`, `address`, `rssi`, `digestHex`, `isInSync`, `isSyncing`, `weInitiate`, `lastSeenMs`, `relayWillingness`. |
| `HawkNetStats` | Privacy-preserving live Mesh telemetry: `nearbyPeersTotal`, `nearbySameChannelPeers`, `subscribedRecordCount`, `relayBufferRecordCount`, `relayBufferBytes`, `relayBufferMaxBytes`, `recordsRelayedForOthers`, `radioMode`, `localRelayWillingness`. |
| `HawkNetConfig` | Optional `serviceUuid` (keep default in production), `databaseName`, `relayBuffer`, `powerMode` (`HawkNetPowerMode`), and `relayRole` (`HawkNetRelayRole`). |
| `RelayBufferConfig` | Guardrails for foreign Records: `maxTotalBytes` (4 MB default / 16 MB `BACKBONE`), `maxPerChannelBytes` (512 KB / 1 MB `BACKBONE`), `foreignTtlSec` (2 h), `maxHops` (8), `maxForeignPullPerSession` (64 / 16 `MINIMAL`). |
| `RecordTypes` | Standard tags (`match_report`, `schedule`, `assignment`, `heartbeat`, `super_scout_note`, `pit_report`). Any non-blank string up to 64 UTF-8 bytes is accepted. |
| `HawkNetService` | Opt-in connected-device Foreground Service for screen-off relaying (`start`, `stop`, `attachClient`, `detachClient`, `updateNotification`, `setClientProvider`, `isRunning`, `state`, `lastError`). |
| `HawkNetNotificationConfig` | Notification channel, title, text, icon, tap intent, and stop action label for `HawkNetService`. |

### `:hawk-net-ui` (`org.frc2713.hawknet.ui`)

| Type | Purpose |
| --- | --- |
| `HawkNetStatusBadge` | Compact status pill showing stopped, scanning, active, or syncing state and Peer count. |
| `HawkNetInspectorSheet` / `HawkNetInspectorContent` | Material 3 bottom sheet and embeddable body for live `HawkNetStats`, Relay Buffer usage, subscribed Channels, and nearby Peers. |
| `HawkNetPeerRow` / `HawkNetMetricTile` | Building blocks the inspector uses, for host screens that lay out their own Peer list or telemetry. |
| `ChannelInviteQrDialog` / `ChannelInviteQrCard` / `ChannelInviteQrCode` | Vector QR code generator and shareable URI card for `hawknet://v1/channel?...` Channel Invites. |
| `ChannelInviteJoinDialog` | Validated paste/scan dialog for joining a Channel Invite URI (opens the built-in CameraX QR scanner by default). |
| `ChannelInviteQrScannerDialog` | Standalone live CameraX QR scanner dialog that requests `CAMERA` permission and decodes `hawknet://v1/channel?...` invites. |
| `ChannelInviteQrCodec` / `ChannelInviteValidationResult` | Pure-JVM ZXing QR encoder/decoder (`encode`, `decodeLuminance`, `decodeArgb`); `ChannelInviteValidationResult.of(uri)` validates an invite URI. |

### `:hawk-net-bridge` (`org.frc2713.hawknet.bridge`)

| Type | Purpose |
| --- | --- |
| `HawkNetUplinkBridge` | Opportunistic HTTP POST uplink with per-endpoint UUID deduplication (`startDecryptedUplink`, `startBlindEnvelopeUplink`, `uploadRecords`, `uploadEnvelopes`). |
| `HawkNetDownlinkBridge` | Opportunistic HTTP GET poller with `ETag` / `If-None-Match` caching and content deduplication (`pullOnce`, `startPolling`, `DownlinkConfig.forTba`). |
| `BridgeHttpClient` / `UrlConnectionBridgeHttpClient` | Zero-dependency HTTP transport interface and JDK `HttpURLConnection` default. |
| `UploadedRecordStore` / `SharedPreferencesUploadedRecordStore` | Local deduplication store preventing duplicate uploads across restarts. |

## Codebase overview

```text
hawk-net/
├── PROTOCOL.md             # Platform-neutral v1 wire-protocol specification
├── GLOSSARY.md             # Canonical domain vocabulary
├── conformance/            # Language-neutral test vectors every implementation must pass
├── android/                # Android implementation (Gradle project)
│   ├── hawk-net/           # Core encrypted BLE Mesh library (Room, BLE GATT, pure-JVM MeshEngine)
│   ├── hawk-net-ui/        # Optional Jetpack Compose status badge, inspector sheet, QR invite UI
│   ├── hawk-net-bridge/    # Optional opportunistic HTTP/TBA uplink & downlink bridge
│   └── app/                # Thin Compose demo and physical-tablet test harness
├── docs/                   # Plain-language explainer and its diagrams
├── site/                   # Astro Starlight documentation site (GitHub Pages)
├── llms.txt                # AI coding assistant integration guide and guardrails
└── LICENSE                 # MIT License
```

The repo holds one implementation per platform, all built against the same spec and conformance vectors. Android is the only one so far; Apple support is tracked in [#23](https://github.com/FRC2713/hawk-net/issues/23).

## Hardware benchmarks

Measured on 7 Samsung Galaxy Tab A11+ 5G (`SM-X238U`, Android 16) tablets using realistic ~2 KB JSON scouting reports with randomized action arrays (~2.7x gzip ratio):

### Point-to-point throughput

| Workload | Raw JSON | Wire bytes, gzipped | Transfer time | Wire rate |
| --- | --- | --- | --- | --- |
| 50x 2 KB push, Write No-Response | ~100 KB | 39.5 KB | 0.40 s | 95.5 KB/s |
| 187x 2 KB push, Write No-Response | ~375 KB | 147.3 KB | 1.31 s | 110.1 KB/s |
| ~600x 2 KB pull, Notify (full regional event) | ~1.2 MB | 437.8 KB | 6.03 s | 71.0 KB/s |

### Multi-tablet distributed Mesh (`-62` to `-102 dBm` across rooms)

| Test | Convergence time |
| --- | --- |
| 1-to-N fan-out from farthest tablet (`-88` to `-102 dBm`) | 4 s |
| Simultaneous match submits across all tablets | 6 s |
| 50-report (~100 KB raw) fan-out from farthest tablet | 7 s |

## Building and testing locally

Requires JDK 21 and Android SDK platform 35. Run Gradle from the `android/` folder (put your `local.properties` there too):

```bash
cd android

# Run all pure-JVM unit tests across :hawk-net, :hawk-net-ui, and :hawk-net-bridge
./gradlew testDebugUnitTest

# Build release AARs for all library modules and the demo harness debug APK
./gradlew assembleRelease :app:assembleDebug

# Publish all three library modules to local ~/.m2
./gradlew publishToMavenLocal

# Install the demo harness on a connected tablet
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

## Further reading

- [Documentation site](https://frc2713.github.io/hawk-net/): tutorials, explainers, interactive Pairwise-Hash demo, integration recipes, and API reference.
- [PROTOCOL.md](PROTOCOL.md): platform-neutral v1 wire-protocol specification for iOS, Flutter, desktop, and Raspberry Pi implementers.
- [conformance/](conformance/README.md): byte-exact test vectors to check any implementation against the spec.
- [llms.txt](llms.txt): concise integration recipes and guardrails for AI coding assistants.
- [GLOSSARY.md](GLOSSARY.md): canonical definitions for Mesh, Peer, Peer ID, Channel, Channel Invite, Relay Buffer, Envelope, Record, Record Type, State Digest, Manifest, and Sync Session.
- [LICENSE](LICENSE): MIT License.
