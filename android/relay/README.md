# HawkNet Relay

Turn an Android 12+ phone or spare tablet into an offline Bluetooth relay for the [HawkNet](../../README.md) venue Mesh at *FIRST*® Robotics Competition (FRC) events. Built by Red Hawk Robotics (FRC Team 2713) (`minSdk 31`).

HawkNet is an open BLE mesh protocol that any BLE-capable device can join. HawkNet Relay is the dedicated Android Relay Peer app: install it on mentor phones, parent phones, or spare pit tablets to help nearby scouting devices pass encrypted reports across the stands — with no Wi-Fi, no cell service, and zero ability to read any team's data.

## Why install HawkNet Relay?

- **No internet access.** The app does not request Android's `INTERNET` permission, so it cannot contact any server.
- **Zero-knowledge privacy.** It acts as a pure **Relay Peer** — it joins zero Channels, holds zero decryption keys, and only carries locked `AES-256-GCM` Envelopes in a temporary **Relay Buffer**.
- **Built for full competition days.** Uses HawkNet's generous `32 MB` total / `4 MB` per-Channel / `24 h` TTL / `256` foreign-pull limits so reports can travel across the venue all day (each Record still expires when its publisher's TTL runs out).
- **Battery-smart Pocket Mode and Dedicated Station Mode.** Runs quietly with your screen off in **Pocket Mode**, automatically promotes to `BACKBONE` when plugged in (and `PREFERRED` on battery), pauses automatically below your battery floor (default 20%) or when Bluetooth turns off, and resumes when power or Bluetooth returns. Plug in a spare phone or tablet and turn on **Dedicated Station Mode** for a dim, burn-in-safe status screen.

## Help test the app

HawkNet Relay isn't publicly listed on Google Play yet. Before Google lets us publish it, we need a closed test with at least 12 people opted in for 14 days in a row — so every volunteer who installs it and stays opted in helps bring HawkNet to all of FRC. You need a phone or tablet running Android 12 or newer.

- **Google Play closed test:** We add testers by the email address on their Google Play account. Once we've added you, [opt in on Google Play](https://play.google.com/apps/testing/org.frc2713.hawknet.relay), install the app, and stay opted in for at least 14 days. **Do not post your email address in a GitHub issue.**
- **Install without Google Play:** Download `relay-release.apk` from the newest [HawkNet Relay release](https://github.com/FRC2713/hawk-net/releases?q=relay-v). Sideloading helps us catch bugs, though it doesn't count toward Google's 12-tester requirement. If you switch to the Play Store version later, you may need to uninstall the sideloaded build first.

To test, tap **Enable and start relay** and keep the phone near other HawkNet devices (or leave it running in your pocket to check battery behavior). If you spot a bug or want to share feedback, [open an issue](https://github.com/FRC2713/hawk-net/issues/new) with your phone model, Android version, how long it ran, how much battery it used, and anything that went wrong.

## Building locally

Requires JDK 21 and Android SDK platform 36. This app is the `:relay` module of the `android/` Gradle project and always builds against the `:hawk-net` source in the same commit.

```bash
cd android

# Run pure-JVM unit tests
./gradlew :relay:testDebugUnitTest

# Build debug APK
./gradlew :relay:assembleDebug

# Build Play Store App Bundle (AAB) and sideloadable release APK
./gradlew :relay:bundleRelease :relay:assembleRelease
```

Outputs are written under `android/relay/build/outputs/`. Tag Relay app releases `relay-v<versionName>`; plain `v*` tags are for the library.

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

Pushing a `relay-v<x.y.z>` tag triggers `.github/workflows/relay-release.yml`. The workflow runs tests, builds a signed AAB and APK, uploads the AAB to Google Play's **internal** track, and attaches both files to a GitHub Release. The tag sets `versionName`, and `versionCode` is calculated as `major*10000 + minor*100 + patch` (so `relay-v1.0.4` becomes code `10004`). To promote a build, use the Play Console, or run `.github/workflows/relay-promote.yml` by hand with the version and the target track. It moves the uploaded build without rebuilding it, and it only does a dry run unless you turn that off. Play's default closed track is called `alpha` there.

The workflow reads these secrets from the `play-store` GitHub environment:

| Secret | Contents |
| --- | --- |
| `HAWKNET_KEYSTORE_BASE64` | The upload keystore, base64-encoded |
| `HAWKNET_KEYSTORE_PASSWORD`, `HAWKNET_KEY_ALIAS`, `HAWKNET_KEY_PASSWORD` | The same values as `keystore.properties` |

To authenticate with Google Play without storing a Google key, the workflow uses Workload Identity Federation (the `redhawkrobotics.org` organization blocks service account keys anyway). Two environment variables configure sign-in:

| Variable | Contents |
| --- | --- |
| `GCP_WORKLOAD_IDENTITY_PROVIDER` | `projects/<number>/locations/global/workloadIdentityPools/github/providers/hawk-net`, in the `hawknet-relay` Google Cloud project. The provider trusts only `FRC2713/hawk-net`. |
| `GCP_SERVICE_ACCOUNT` | `github-actions-play-publisher@hawknet-relay.iam.gserviceaccount.com`. In Play Console it has release permissions for this app. |

This repo uses GitHub's immutable OIDC subjects, so a job's token carries `repo:FRC2713@7528511/hawk-net@1482825778:environment:play-store` rather than the repo name. Both the provider's attribute condition and the service account's impersonation grant match that exact subject. If the subject format ever changes, update both, or the upload step will fail with "rejected by the attribute condition".

## License

MIT — built by Red Hawk Robotics (FRC Team 2713).
