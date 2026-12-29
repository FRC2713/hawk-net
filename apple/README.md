# HawkNet for Apple platforms

Experimental Swift package for iOS 16+ and macOS 13+. The Relay app targets iOS/iPadOS 16.2+ and macOS 13+. Physical Bluetooth compatibility, background reliability and battery use still need measurement. The package uses CoreBluetooth, CryptoKit, SQLite and system zlib. It has no third-party runtime dependencies.

## Try it on a Mac

Open [HawkNetRelay.xcodeproj](HawkNetRelay.xcodeproj) in Xcode. Choose **RelayMac** and **My Mac**, or **Relay** and an iPhone simulator. Run with Command-R. The project is checked in. Regenerate it only after changing [project.yml](project.yml) with XcodeGen 2.49.1 in this directory.

Choose **Run local test** on Mac or Simulator. An in-memory scout publishes 35 encrypted reports. A Relay Peer without the Channel key stores the Envelopes and a pit Peer downloads, decrypts and verifies every report. This exercises two independent Sync Sessions, including bucket reconciliation and a 20-byte characteristic value limit. It does not touch the real Relay Buffer or Bluetooth.

On a Mac or physical iOS device choose **Start relay** and allow Bluetooth. The app carries opaque Envelopes without any subscriptions. Use a separate Android device or Apple device as a partner. The iOS app remembers whether you enabled relaying across launches. **Stop relay** disables it. **Start competition mode** starts an optional Live Activity showing counts. A system relaunch restarts discovery from persisted Records and discards partial transfers. iOS controls wakeups and can coalesce scan results. Never depend on locked phones as the only route.

For a physical iOS build, select your development team for both Relay and Competition, with matching app and extension bundle ID prefixes. No signing identity is checked in.

## Integrate the package

Add the repository root as a Swift package and link the HawkNet product. Include NSBluetoothAlwaysUsageDescription in the host app. For iOS background participation, declare bluetooth-central and bluetooth-peripheral and recreate the Peer with the same unique restoration ID at launch when enabled. Keep a strong reference to the Peer. Stop it before opening another Peer on the same database.

```swift
import Foundation
import HawkNet

func startScouting(invite: URL, database: URL) throws -> Peer {
    let team = try Channel(invite: invite)
    let peer = try Peer(database: database, channels: [team])
    peer.start()
    peer.publish(channel: team, type: "match_report", json: #"{"match":1}"#) { result in
        if case .failure(let error) = result { print(error) }
    }
    return peer
}
```

Pass a writable file URL in an existing directory. The host supplies Channel keys on every open. Store invites securely and keep them out of logs. The database persists a random Peer ID and encrypted Envelopes. Subscriptions can also use a 32-byte key or a v1 passphrase. Read decrypted Records with `peer.records(channel:completion:)`. Status and completion callbacks run on the main queue.

The Swift Peer advertises the Primary Service UUID alone. It reads standard Beacons from advertisements and probes UUID-only Peers for the read-only BEACON characteristic. See [discovery rules](../PROTOCOL.md#2-advertising-and-the-12-byte-beacon). It implements the minimal routing profile with no learned foreign gradients. It supports Member Sync, short Spray paths and delivery to subscribers. The reference Android engine has more advanced routing and link ranking.

## Verification

From the repository root, run `make apple` for native Swift tests. With JDK 21 and the Android SDK installed, run the following on macOS.

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
make test apple-interop
```

The interoperability test launches XCTest from the JVM and pipes raw GATT frames between a Swift client and the Android MeshEngine server. It uses synthetic test data, verifies 35 Records in each direction and does not require radios. The pipe test skips during standalone Swift or JVM runs.

The Android AppleMixTest runs a 20-Peer dense room with 0, 2, 5, 10, 15 and 20 GATT-only Peers, two publishers and a five-minute deadline. It budgets six successful probes per minute per GATT-only Peer. Connection setup cost and probe failures are omitted for discovery reads. Timing is illustrative only.

Before venue use, test a physical iPhone against Android, an ESP32 and another iPhone. Verify both directions, equal-digest suppression, Bluetooth off/on, disconnect mid-transfer, restart, locked-screen delivery with and without a Live Activity, and a full-day battery run. Compare delivery and connection attempts against the same group of Android devices alone.

## Branding

The relay uses hawk-brand revision `5e7e99ed61cb263f0626428bae1e26e73598a6c0`. The bundled Barlow Bold Italic, Open Sans Regular and Roboto Mono Regular fonts are losslessly unpacked from the supplied WOFF2 files for native loading with licenses included. The app uses the True Red action color (#BA0C2F) on a light surface. System Bluetooth symbols and Live Activity surfaces follow platform conventions.
