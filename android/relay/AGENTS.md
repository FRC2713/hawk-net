# HawkNet Relay (`FRC2713/hawk-net-relay`)

Dedicated Android **Relay Peer** app for the HawkNet v1 offline BLE Mesh (`minSdk 31`, `targetSdk 36`), built by Red Hawk Robotics (FRC Team 2713) for community installation via Google Play and GitHub Releases.

## Repo rules

- **Strictly offline and zero-knowledge.** Never add `INTERNET`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `CAMERA`, or `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` permissions. Never add `:hawk-net-bridge` or Channel joining/decryption UI.
- **Use canonical vocabulary from `GLOSSARY.md`** (`Mesh`, `Peer`, `Relay Peer`, `Peer ID`, `Relay Buffer`, `Envelope`, `Record`, `Sync Session`).
- **Preserve Play Store compliance.** Keep `foregroundServiceType="connectedDevice"` on `HawkNetService`, avoid wake locks in Pocket Mode, and keep `PRIVACY.md` accurate.
- **Keep secrets untouched.** Never commit keystores, `keystore.properties`, or `local.properties`.
- **Test pure-JVM logic first** (`./gradlew testDebugUnitTest`) before device testing.

## Branding

Before changing UI, themes, brand assets, charts, or user-facing copy, read the
Hawk brand instructions at https://github.com/FRC2713/hawk-brand/blob/main/agents/hawk-apps.md.
Use the pinned hawk-brand revision recorded in `docs/BRANDING.md`
for implementation. Keep app workflow rules in this repository.
