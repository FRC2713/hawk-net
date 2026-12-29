# HawkNet conformance vectors

These files are the shared byte-exact test data every HawkNet implementation must pass, regardless of platform or language. [PROTOCOL.md](../PROTOCOL.md) defines the v1 wire format; these vectors lock down exact inputs and outputs so any two implementations that pass them agree on the covered primitives.

To join the v1 Mesh over the air, a platform's BLE stack must support both **Peripheral** (connectable advertising + GATT server) and **Central** (scanning + GATT client) roles, a custom GATT Primary Service (`RX`/`TX`), and legacy connectable advertising with a **12-byte Service Data payload in the Scan Response** keyed by the 128-bit Service UUID. (Apple's CoreBluetooth blocks advertising custom Service Data today; iOS/iPadOS support is tracked in [#23](https://github.com/FRC2713/hawk-net/issues/23).)

## Layout

| File | Covers | `PROTOCOL.md` section |
| --- | --- | --- |
| `vectors/tiebreak.json` | Pairwise-Hash tie-breaking: which Peer opens the GATT connection | §2 Peer discovery and deterministic tie-breaking |
| `vectors/state-digest.json` | 7-byte State Digest over a set of Record UUIDs | §2 State Digest computation |
| `vectors/service-data.json` | 12-byte Scan Response Service Data encoding | §2 Advertising and 12-byte Scan Response |
| `vectors/passphrase-kdf.json` | Passphrase → 32-byte key (PBKDF2-HMAC-SHA256, 600,000 iterations) and 8-byte `channelId` | §4 Cryptography and opaque Channel IDs |
| `vectors/channel-digest.json` | 8-byte `channelDigest` and all 16 Manifest bucket hashes | §6 Bucketed Manifests and Sync Session flow |
| `vectors/bucket-index.json` | Which Manifest bucket (`0..15`) a Record UUID maps to | §6 Bucketed Manifests and Sync Session flow |
| `vectors/record-message.json` | Binary Envelope, uncompressed `CRC32 \|\| Envelope` body, and MTU framing of `RECORD` | §3 framing, §5 Binary Envelope format |

Each JSON file has `spec`, `description`, and a `cases` array. All byte strings are lowercase hex, and UUID test cases include unsorted lists so sorting behavior is checked too.

## Running them

- **Android:** `ConformanceVectorsTest` in `android/hawk-net` runs every file automatically as part of `cd android && ./gradlew testDebugUnitTest`.
- **ESP32 firmware:** `make -C firmware/esp32 test` runs every file on the host except `passphrase-kdf.json`, since a Relay Peer never holds Channel keys.
- **Other platforms:** Point your test suite directly at `conformance/vectors/` (or pin a tagged release) instead of copying JSON by hand, so new cases are picked up automatically.

## Regenerating and verifying

`tools/generate_vectors.py` generates every file in `vectors/`. It is an independent Python standard-library implementation written directly from `PROTOCOL.md`, so it cross-checks the Android reference code instead of copying it.

```bash
python3 conformance/tools/generate_vectors.py
git diff --exit-code conformance/vectors
```

Whenever the wire format changes, update `PROTOCOL.md`, the generator, and the vectors in the same PR, then verify every implementation passes.

## Not covered yet

Standalone random-key `channelId` derivation, AES-256-GCM Envelope encryption with AAD and raw DEFLATE, binary `MANIFEST`/`WANT`/`BUCKET_REQ`/`BUCKET_UUIDS` encoding and their gzipped bodies, and Channel Invite URI parsing.
