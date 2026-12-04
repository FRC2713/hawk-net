# BLE-only GATT gossip sync with immutable UUID-keyed records

Status: accepted

## Decision

We will build the Android scouting app in native Kotlin with Jetpack Compose (`minSdk 31`, targeting Android 16) and implement offline tablet-to-tablet sync as a custom BLE-only GATT gossip/relay layer over immutable, UUID-keyed JSON records.

## Context

FRC competition venues prohibit rogue Wi-Fi and Wi-Fi Direct hotspots in the stands, which rules out Google Nearby Connections when it upgrades to Wi-Fi Direct. Android also does not ship a built-in Bluetooth SIG Mesh stack for arbitrary multi-kilobyte JSON payloads, and cross-platform BLE wrappers struggle with simultaneous Peripheral and Central roles.

Because `hawk-eye` already models scouting reports as immutable UUID-keyed JSON objects (1 to 5 KB), treating synced items as an append-only set of immutable records eliminates merge conflicts and lets every tablet relay records onward safely.

## Consequences

- Zero Wi-Fi or cellular radio usage during sync, complying with FRC venue RF rules.
- Every tablet acts as both BLE Peripheral and Central while the app is in the foreground.
- All records must remain immutable once created; edits produce a new UUID.
