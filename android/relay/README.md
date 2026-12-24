# HawkNet Relay

An open-source, offline Bluetooth Low Energy **Relay Peer** app for Android 12+ (`minSdk 31`) that expands the [HawkNet](../../README.md) venue Mesh at FRC competitions.

Install it on mentor phones, parent phones, or spare pit tablets to help nearby teams pass encrypted scouting Records across the stands—without Wi-Fi, cellular data, or reading a single byte of any team's data.

## Why install HawkNet Relay?

- **Zero internet permission.** The app cannot talk to any server.
- **Zero-knowledge privacy.** Subscribes to zero Channels, holds zero decryption keys, and only holds opaque `AES-256-GCM` Envelopes in a bounded Relay Buffer.
- **Generous Relay Buffer.** Configured to HawkNet's `32 MB` total / `4 MB` per-Channel / `24 h` TTL / `256` foreign pull limits so Records survive across a full competition day (up to each Record's publisher-set TTL).
- **Battery-smart Pocket Mode & Dedicated Station Mode.** Auto-promotes to `BACKBONE` when plugged in, runs `PREFERRED` on battery, auto-pauses below your battery threshold (default 20%) or when Bluetooth turns off, and auto-resumes when power or Bluetooth returns.

## Building locally

Requires JDK 21 and Android SDK platform 36. The app is the `:relay` module of the `android/` Gradle build and always compiles against the `:hawk-net` source in the same commit.

```bash
cd android

# Run pure-JVM unit tests
./gradlew :relay:testDebugUnitTest

# Build debug APK
./gradlew :relay:assembleDebug

# Build Play Store App Bundle (AAB) and sideloadable release APK
./gradlew :relay:bundleRelease :relay:assembleRelease
```

Outputs land in `android/relay/build/outputs/`. Tag app releases `relay-v<versionName>`; plain `v*` tags are library releases.

### Release signing

To sign release builds for Google Play or GitHub Releases, provide either `android/relay/keystore.properties` (gitignored) or environment variables:

```properties
# keystore.properties (do not commit)
storeFile=/absolute/path/to/upload-keystore.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Environment variable equivalents: `HAWKNET_KEYSTORE_FILE`, `HAWKNET_KEYSTORE_PASSWORD`, `HAWKNET_KEY_ALIAS`, `HAWKNET_KEY_PASSWORD`.

## License

MIT — built by Red Hawk Robotics (FRC Team 2713).
