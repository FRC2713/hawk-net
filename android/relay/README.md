# HawkNet Relay

An open-source, offline Bluetooth Low Energy **Relay Peer** app for Android 12+ (`minSdk 31`) that expands the [HawkNet](../../README.md) venue Mesh at FRC competitions.

Install it on mentor phones, parent phones, or spare pit tablets to help nearby teams pass encrypted scouting Records across the stands—without Wi-Fi, cellular data, or reading a single byte of any team's data.

## Why install HawkNet Relay?

- **Zero internet permission.** The app cannot talk to any server.
- **Zero-knowledge privacy.** Subscribes to zero Channels, holds zero decryption keys, and only holds opaque `AES-256-GCM` Envelopes in a bounded Relay Buffer.
- **Generous Relay Buffer.** Configured to HawkNet's `32 MB` total / `4 MB` per-Channel / `24 h` TTL / `256` foreign pull limits so Records survive across a full competition day (up to each Record's publisher-set TTL).
- **Battery-smart Pocket Mode & Dedicated Station Mode.** Auto-promotes to `BACKBONE` when plugged in, runs `PREFERRED` on battery, auto-pauses below your battery threshold (default 20%) or when Bluetooth turns off, and auto-resumes when power or Bluetooth returns.

## Help test the app

The app isn't publicly listed on Google Play yet. Google requires a closed test with at least 12 people opted in for 14 days in a row first, so every tester who stays opted in helps. You need a phone or tablet with Android 12 or newer.

- **Google Play test:** we add testers by the email on their Google Play account. Once you've been added, [opt in here](https://play.google.com/apps/testing/org.frc2713.hawknet.relay), install the app, and stay opted in for at least 14 days. Don't post your email address in a GitHub issue.
- **Without Google Play:** install `relay-release.apk` from the newest [HawkNet Relay release](https://github.com/FRC2713/hawk-net/releases?q=relay-v). This helps us find bugs but doesn't count toward Google's 12 testers. If you later switch to the Play version, you may need to uninstall this one first.

Tap **Enable and start relay** and keep the phone near other HawkNet devices. Please [open an issue](https://github.com/FRC2713/hawk-net/issues/new) with your phone model, Android version, how long it ran, how much battery it used, and anything that went wrong.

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

### Automatic Play Store releases

Pushing a `relay-v<x.y.z>` tag runs `.github/workflows/relay-release.yml`. The workflow tests the app, builds a signed AAB and APK, uploads the AAB to the Play **internal** track, and attaches both files to a GitHub Release. The tag sets `versionName`, and `versionCode` is `major*10000 + minor*100 + patch`, so `relay-v1.0.4` becomes code 10004. To promote a build, use the Play Console, or run `.github/workflows/relay-promote.yml` by hand with the version and the target track. It moves the uploaded build without rebuilding it, and it only does a dry run unless you turn that off. Play's default closed track is called `alpha` there.

The workflow reads these secrets from the `play-store` GitHub environment:

| Secret | Contents |
| --- | --- |
| `HAWKNET_KEYSTORE_BASE64` | The upload keystore, base64-encoded |
| `HAWKNET_KEYSTORE_PASSWORD`, `HAWKNET_KEY_ALIAS`, `HAWKNET_KEY_PASSWORD` | The same values as `keystore.properties` |

To reach Google Play, the workflow signs in with Workload Identity Federation, so it stores no Google key. The redhawkrobotics.org organization blocks service account keys anyway. Two environment variables tell it where to sign in:

| Variable | Contents |
| --- | --- |
| `GCP_WORKLOAD_IDENTITY_PROVIDER` | `projects/<number>/locations/global/workloadIdentityPools/github/providers/hawk-net`, in the `hawknet-relay` Google Cloud project. The provider trusts only `FRC2713/hawk-net`. |
| `GCP_SERVICE_ACCOUNT` | `github-actions-play-publisher@hawknet-relay.iam.gserviceaccount.com`. In Play Console it has release permissions for this app. |

This repo uses GitHub's immutable OIDC subjects, so a job's token carries `repo:FRC2713@7528511/hawk-net@1482825778:environment:play-store` rather than the repo's name. The provider's attribute condition and the service account's impersonation grant both match that exact subject. If the subject format ever changes, update both, or the upload step fails with "rejected by the attribute condition".

## License

MIT — built by Red Hawk Robotics (FRC Team 2713).
