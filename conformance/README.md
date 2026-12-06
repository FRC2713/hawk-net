# HawkNet conformance vectors

These files are the shared test data every HawkNet implementation must pass, whatever its platform or language. [PROTOCOL.md](../PROTOCOL.md) says what the wire format is; these vectors pin down the exact bytes, so two implementations that both pass them agree on the wire.

## Layout

| File | Covers | `PROTOCOL.md` section |
| --- | --- | --- |
| `vectors/tiebreak.json` | Pairwise-Hash tie-breaking: which Peer opens the GATT connection | §2 Peer discovery |
| `vectors/state-digest.json` | 7-byte State Digest over a set of Record UUIDs | §2 State Digest computation |
| `vectors/initiator.json` | Who opens the GATT connection once Beacon flags are known (`GATT_ONLY` Peers initiate toward Service-Data Peers) | §2 Peer discovery |
| `vectors/service-data.json` | 12-byte Beacon encoding: the Scan Response Service Data and the `BEACON` characteristic value | §2 Advertising |
| `vectors/channel-digest.json` | 8-byte `channelDigest` and the 16 Manifest bucket hashes | §6 Manifests |
| `vectors/bucket-index.json` | Which Manifest bucket (0..15) a Record UUID falls in | §6 Bucket partitioning |

Each file is JSON with `spec`, `description`, and a `cases` array. All bytes are lowercase hex strings. UUID lists are given in no particular order; sorting them is part of what's being tested.

## Using them

- **Android:** `ConformanceVectorsTest` in `android/hawk-net` runs every file as part of `./gradlew testDebugUnitTest`.
- **Other platforms:** load the JSON files in your own test suite and assert on each case. Don't copy the files into your repo; point at this folder, or pin a tagged release of it, so you pick up new cases.

## Changing them

`tools/generate_vectors.py` writes every file in `vectors/`. It's a second implementation of these rules, written from `PROTOCOL.md` using only the Python standard library, so it checks the Android code instead of copying it.

```bash
python3 conformance/tools/generate_vectors.py
```

When the wire format changes, update `PROTOCOL.md`, the generator, and the vectors in the same PR, then make every implementation pass.

## Not covered yet

Channel key and Channel ID derivation, AES-256-GCM Envelope encryption with AAD, binary `RECORD`/`MANIFEST`/`WANT`/`BUCKET_REQ`/`BUCKET_UUIDS` encoding, MTU framing with CRC32, and Channel Invite URIs.
