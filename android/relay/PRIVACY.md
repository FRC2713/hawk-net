# Privacy Policy — HawkNet Relay

**Effective date:** 2026-12-06

HawkNet Relay is an open-source offline Bluetooth Low Energy (BLE) Relay Peer app built by Red Hawk Robotics (FRC Team 2713).

## Zero Data Collection

HawkNet Relay does **not** collect, store, sell, or transmit any personal data, analytics, crash reports, advertising identifiers, or location data.

## No Internet Permission

HawkNet Relay does **not** declare the Android `INTERNET` permission. The app is technically incapable of connecting to the internet or sending data to any remote server.

## Zero-Knowledge Relaying

- HawkNet Relay only caches and forwards end-to-end encrypted (`AES-256-GCM`) HawkNet Records over local Bluetooth Low Energy.
- The app holds no Channel decryption keys and cannot read any Record payload.
- All cached Records expire automatically according to their TTL (up to 24 hours) and can be cleared immediately from Settings.
- Local usage counters (such as total Records relayed and active relay time) are stored strictly on your device and can be reset at any time.

## Permissions Used

- **Bluetooth (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`)**: Required to discover nearby HawkNet Peers and relay encrypted Records over BLE. Location permission is never requested.
- **Notifications (`POST_NOTIFICATIONS`)**: Required on Android 13+ to display the ongoing status notification while relaying with the screen off.
- **Foreground Service (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`)**: Keeps BLE relaying active while the phone is locked in your pocket.

## Contact

Source code and issue tracker: [https://github.com/FRC2713/hawk-net](https://github.com/FRC2713/hawk-net) (the app lives in `android/relay`)
