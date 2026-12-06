# HawkNet v1 wire protocol specification

This document defines the HawkNet wire protocol version 1 (`v1.0.0-alpha.1`, pre-release). Any BLE implementation on Android, iOS, Flutter, desktop, or Raspberry Pi that follows this specification can join the shared FRC venue Mesh, relay opaque encrypted Records for other teams, and decrypt Records for Channels whose 256-bit key it holds.

All multi-byte integers are big-endian (network byte order). Canonical terms (`Mesh`, `Peer`, `Peer ID`, `Beacon`, `GATT-only Peer`, `Channel`, `Channel Invite`, `Relay Buffer`, `Envelope`, `Record`, `Record Type`, `State Digest`, `Manifest`, `Sync Session`) follow [GLOSSARY.md](GLOSSARY.md).

Byte-exact test vectors for this specification live in [conformance/](conformance/README.md). An implementation should pass all of them before it joins a real venue Mesh.

## 1. BLE GATT profile and UUIDs

Every production HawkNet Peer MUST use the canonical 128-bit Service UUID so all teams at a venue share one Mesh. Custom Service UUIDs are for isolated lab or unit testing only.

| Role | UUID | Properties / Permissions | Direction |
| --- | --- | --- | --- |
| Primary Service | `27130001-7268-7220-7363-6f7574696e67` | Primary GATT Service | Both |
| `RX` Characteristic | `27130002-7268-7220-7363-6f7574696e67` | `WRITE`, `WRITE_NO_RESPONSE` / `PERMISSION_WRITE` | Client -> Server |
| `TX` Characteristic | `27130003-7268-7220-7363-6f7574696e67` | `NOTIFY` / `PERMISSION_READ` | Server -> Client |
| `CCCD` Descriptor (on `TX`) | `00002902-0000-1000-8000-00805f9b34fb` | `PERMISSION_READ`, `PERMISSION_WRITE` | Client enables notifications (`0x01 0x00`) |
| `BEACON` Characteristic | `27130004-7268-7220-7363-6f7574696e67` | `READ` / `PERMISSION_READ` | Server -> Client. Value is the Peer's current 12-byte Beacon (§2), byte-for-byte what it puts (or would put) in its Scan Response. |

Every Peer SHOULD serve `BEACON` and MUST serve it if it is a GATT-only Peer (§2). Readers MUST tolerate its absence: Peers built before `BEACON` was added don't have it. Servers answer a read at `offset` with bytes `offset..11` (`GATT_INVALID_OFFSET` past the end) and keep the value current whenever the Beacon changes.

## 2. Advertising and the 12-byte Beacon

Every active Peer acts as both a BLE Peripheral (advertising and serving GATT) and a BLE Central (scanning and opening GATT Sync Sessions).

- **Advertisement packet:** Connectable, device name omitted (`includeDeviceName = false`), containing the 128-bit Primary Service UUID.
- **Scan Response packet:** Device name omitted, containing Service Data keyed by the 128-bit Primary Service UUID whose value is the Peer's 12-byte **Beacon**. GATT-only Peers (below) can't send this and advertise the Primary Service UUID alone.

The Beacon is the same 12 bytes wherever it's carried (Scan Response Service Data or the `BEACON` characteristic):

| Byte offset | Length | Field | Encoding |
| --- | --- | --- | --- |
| `0` | 1 B | `versionAndFlags` | High nibble: `protocolVersion` (`1`). Low nibble: `flags` (`bits 0..1` = 2-bit `RelayWillingness`, `bit 2` = `GATT_ONLY`, `bit 3` = reserved `0`). Default `NORMAL` byte is `0x11`; a `NORMAL` GATT-only Peer sends `0x15`. |
| `1..4` | 4 B | `peerId` | Persistent random 4-byte `Peer ID` generated on first launch (8 lowercase hex chars). |
| `5..11` | 7 B | `stateDigest` | First 7 bytes of the Peer's `State Digest` (14 lowercase hex chars). |

No team numbers, Channel names, or Channel IDs appear in BLE advertisements, Scan Responses, or the Beacon.

### Beacon `flags`

| Bit | Mask | Meaning |
| --- | --- | --- |
| `0..1` | `0x03` | 2-bit Relay Willingness (below). |
| `2` | `0x04` | `GATT_ONLY`: this Peer's advertisements carry no Service Data, so its Beacon is only available from its `BEACON` characteristic. Changes who initiates Sync Sessions (see tie-breaking). |
| `3` | `0x08` | Reserved. Senders MUST send `0`; receivers MUST ignore it. |

Receivers MUST NOT reject a Beacon because of bits `2..3`.

### Relay Willingness

Bits `0..1` of the 4-bit Beacon `flags` nibble (`byte[0] & 0x03`) advertise the Peer's 2-bit **Relay Willingness** level so dense venues can steer foreign Relay Buffer traffic through plugged-in or dedicated Backbone Peers with zero extra advertisement bytes.

| Bits `0..1` | Level | Typical meaning |
| --- | --- | --- |
| `0` (`0b00`) | `MINIMAL` | Low battery (`< 20%` unplugged) or `BATTERY_SAVER` power mode. |
| `1` (`0b01`) | `NORMAL` | Standard battery-powered Peer (default). |
| `2` (`0b10`) | `PREFERRED` | Plugged-in / charging Peer or opt-in background `HawkNetService` relay. |
| `3` (`0b11`) | `BACKBONE` | Explicitly configured Lead Scout, dedicated relay tablet, or pit bridge. |

### State Digest computation

1. Collect all locally stored Record UUIDs across both Subscribed Channels and non-expired Relay Buffer entries.
2. Sort the UUID strings in ascending lexicographical UTF-8 order.
3. Join them with ASCII line feed `0x0A` (`\n`) and encode as UTF-8. An empty set hashes the 0-byte sequence.
4. Compute `SHA-256` and truncate to the first 7 bytes (`DIGEST_BYTES = 7`).

### Peer discovery and deterministic tie-breaking

- Scanners filter on the Primary Service UUID and parse Service Data for that UUID as the remote Beacon.
- Discard Beacons shorter than 12 bytes, where `(byte[0] >>> 4) != 1`, or where `peerId` equals the local `Peer ID`.
- An advertisement with the Primary Service UUID but no Service Data is either a GATT-only Peer or a Peer whose Scan Response this scan missed. Only GATT-only Peers act on it (see "GATT-only Peers" below); other Peers ignore it until Service Data arrives.
- When two Peers have different `State Digest` values, the GATT initiator is decided from both Beacons:
  - If exactly one Beacon has `GATT_ONLY` set, **that Peer initiates**. It can read the other Peer's Scan Response, so it knows both Beacons; the other Peer may never see its advertisement at all. A Peer without `GATT_ONLY` MUST NOT initiate toward a Peer whose Beacon has it.
  - Otherwise (neither or both set), use **Pairwise-Hash tie-breaking** below. Relay Willingness bits never affect the choice.
- **Pairwise-Hash tie-breaking** over the two 4-byte `Peer ID` values:
  1. If `localPeerId == remotePeerId`, do not initiate (`false`).
  2. Order the two 4-byte `Peer ID` values in ascending unsigned lexicographical (lowercase hex) order as `minId` and `maxId`.
  3. Compute `h = SHA-256(minId || maxId)` over the 8 concatenated bytes.
  4. If `(h[0] & 0x01) == 1`, the higher `Peer ID` initiates; if `0`, the lower `Peer ID` initiates.
  - Because `minId || maxId` is identical on both Peers, exactly one Peer initiates on every edge while distributing initiation ~50/50 across the Mesh for $O(\log N)$ parallel fan-out.
  - Test vectors:
    - `(00000001, 00000002)`: `SHA-256(0000000100000002)[0] = 0x0f` (bit 0 = `1`) -> `00000002` initiates.
    - `(0fffffff, f0000001)`: `SHA-256(0ffffffff0000001)[0] = 0xa4` (bit 0 = `0`) -> `0fffffff` initiates.
    - With `GATT_ONLY`: `(00000001 flags 0x05, 00000002 flags 0x01)` -> `00000001` initiates, though Pairwise-Hash alone picks `00000002`. More cases in `conformance/vectors/initiator.json`.
- A Peer MUST accept an incoming Sync Session from a Peer it has never seen advertise. Its Peer ID may be unknown for the whole session; Manifests are exchanged as usual.
- When multiple eligible Peers need sync, the initiator ranks candidates locally (100% v1-wire-compatible) by healthy same-Channel priority first (Peers known from prior Manifests to share a Subscribed Channel with zero consecutive failures), then by effective link score combining RSSI, ETX reliability penalty (`successRateEwma`), observed transfer throughput (`throughputEwmaKBps`), and (for foreign Peers) a `RelayWillingness` bonus (`BACKBONE` > `PREFERRED` > `NORMAL` > `MINIMAL`), breaking ties by oldest `lastSyncAttemptMs`.
- **Soft Backbone suppression (zero single point of failure):** Known same-Channel Peers always sync directly without deferral. When a `MINIMAL` or `NORMAL` Peer sees at least one healthy (`consecutiveFailures == 0`) `BACKBONE` or `PREFERRED` Peer nearby, it defers initiating foreign-only Sync Sessions with other `NORMAL`/`MINIMAL` Peers for an `8 s` grace window after first seeing a mismatched digest. If the digest still differs after `8 s` or no healthy `BACKBONE`/`PREFERRED` Peer is present, it falls back automatically to direct foreign syncing.
- Reference scheduler timings in `:hawk-net`: `500 ms` scheduler tick, `25 s` stale Peer expiry (`30 s` while in `IDLE` radio mode), `4 s` base per-Peer retry cooldown with exponential failure backoff (`4 s -> 8 s -> 16 s -> 30 s` cap, resetting on Sync Session success or changed remote `State Digest`), `150 ms` digest refresh debounce, `4 s` GATT connect timeout, `90 s` Sync Session timeout.
- Adaptive Trickle timing (local, 100% v1-wire-compatible): under the default `ADAPTIVE` power mode, Peers start in `ACTIVE` (`~100 ms` advertising, low-latency scanning), step down to `QUIET` (`~250 ms` advertising, low-latency scanning) after `15 s` idle, and `IDLE` (`~1000 ms` advertising, balanced scanning) after `60 s` idle, snapping back to `ACTIVE` on local publish, Channel join/leave, incoming new Record, or newly seen mismatched Peer. Scan-mode restarts enforce a minimum `15 s` cooldown to stay below Android's 5-scans-per-30s limit.

### GATT-only Peers (CoreBluetooth)

CoreBluetooth's `CBPeripheralManager.startAdvertising` accepts only a local name and service UUIDs, so iOS, iPadOS, and macOS Peers can't put Service Data in a Scan Response. They can still read Service Data from other Peers while scanning. Such a Peer is a **GATT-only Peer**: it sets `GATT_ONLY` in its Beacon, advertises the Primary Service UUID alone, and serves its Beacon from the `BEACON` characteristic.

This is a v1 addition, not a version bump. `protocolVersion` stays `1`, and every existing v1 Peer already behaves correctly toward GATT-only Peers: it ignores advertisements without Service Data (so it never initiates toward them), ignores flag bits `2..3`, and accepts incoming Sync Sessions from any Peer.

**Toward Peers that advertise Service Data** (Android, Windows, Linux): the GATT-only Peer reads their Beacon from the Scan Response, compares their `State Digest` with its own, and initiates every Sync Session. No extra connections are needed. Because the GATT-only Peer can see both digests, it notices changes on either side; the anti-loop rules in §7 apply unchanged.

**Toward other GATT-only Peers**, neither side has the other's Beacon from a scan, so a GATT-only Peer reads it:

1. On seeing the Primary Service UUID without Service Data, connect, discover the Primary Service, read `BEACON`, and run the discard checks above on the value.
2. If the read Beacon doesn't have `GATT_ONLY` set, the remote Peer advertises Service Data and this scan missed it; the reader initiates by the rule above.
3. Otherwise apply Pairwise-Hash. If the reader initiates and the digests differ, it MAY continue on the same connection (enable `TX` notifications, send `MANIFEST`) instead of reconnecting. Otherwise it disconnects without enabling notifications.
4. Servers MUST treat a connection that reads `BEACON` and disconnects without sending a frame as a normal, empty connection, not a failed Sync Session.

Probe limits, so a crowd of Apple devices doesn't flood the venue with connections:
- At most one `BEACON` read in flight per Peer.
- Re-read the same remote Peer no sooner than `15 s` after the last successful read in `ACTIVE` radio mode, `30 s` in `QUIET`, and `60 s` in `IDLE`. A Sync Session with that Peer counts as a read (its Manifest shows whether the sets still differ).
- On a failed read, back off with the same schedule as failed Sync Sessions (`4 s -> 8 s -> 16 s -> 30 s`).
- Key the cache by the platform's peripheral handle (CoreBluetooth `CBPeripheral.identifier`) and re-read when it changes, since BLE addresses rotate.

Peers that advertise Service Data MUST NOT initiate toward a GATT-only Peer and need not read `BEACON` from anyone.

**Cost at a busy venue.** Mixed edges (GATT-only <-> Service Data) add no connections; the GATT-only Peer opens all of them instead of about half. Only GATT-only <-> GATT-only edges pay for `BEACON` reads, at most one per pair per direction per re-read interval, and the initiator's read usually becomes its Sync Session. Each Service-Data Peer may see more incoming connections from nearby Apple devices, since they can't share initiation with it.

**Local name.** Peers MUST NOT put the Beacon or any other protocol data in the advertised local name. In the foreground CoreBluetooth has room for only about 8-10 bytes of name next to a 128-bit service UUID, too little for 12 bytes, and iOS drops the name entirely in the background.

**iOS in the background.** iOS moves a background app's service UUIDs into Apple's "overflow area", which only foreground iOS scanners can see, and stops sending the local name. Android Peers can't see a backgrounded iPhone, but they don't need to: under the rule above the iPhone initiates. A backgrounded iPhone stays useful as long as it can scan for the Primary Service UUID (`bluetooth-central` background mode) and connect. Two backgrounded iPhones can't discover each other. macOS has none of these limits.

## 3. Framing and MTU chunking

All protocol messages sent over `RX` (via `WRITE_TYPE_NO_RESPONSE`) and `TX` (via `NOTIFY`) are split into frames that begin with an 8-byte big-endian header:

| Byte offset | Length | Field | Notes |
| --- | --- | --- | --- |
| `0` | 1 B | `protocolVersion` | Must be `0x01`. Frames with other versions are ignored. |
| `1` | 1 B | `frameType` | `0x01` = `MANIFEST`, `0x02` = `WANT`, `0x03` = `RECORD`, `0x04` = `SYNC_DONE`, `0x05` = `BUCKET_REQ`, `0x06` = `BUCKET_UUIDS`. |
| `2..3` | 2 B | `transferId` | Unsigned 16-bit counter incremented per message per direction. |
| `4..5` | 2 B | `chunkIndex` | Unsigned 16-bit 0-based chunk index (`0 .. totalChunks - 1`). |
| `6..7` | 2 B | `totalChunks` | Unsigned 16-bit total chunk count (`>= 1`). |
| `8..` | 0..N B | `chunkPayload` | Slice of the message body. |

### MTU chunk sizing

Clients request `MTU 517` (`REQUESTED_MTU = 517`) and `CONNECTION_PRIORITY_HIGH` after connecting, falling back to `DEFAULT_MTU = 23` if negotiation fails. Per-frame payload capacity is clamped to Bluetooth's 512-byte maximum GATT attribute value:

```text
attPayload = clamp(mtu - 3, 20, 512)
maxChunk   = max(attPayload - 8, 12)
```

Examples:
- `MTU = 23`: `attPayload = 20`, `maxChunk = 12` bytes
- `MTU = 185`: `attPayload = 182`, `maxChunk = 174` bytes
- `MTU = 517`: `attPayload = 512`, `maxChunk = 504` bytes

### Compression and CRC32 integrity

- For `MANIFEST` (`0x01`), `WANT` (`0x02`), `BUCKET_REQ` (`0x05`), and `BUCKET_UUIDS` (`0x06`), the reassembled message body is:
  `4B CRC32 (big-endian, IEEE 802.3 over uncompressed raw bytes) || gzip(raw)`
- Receivers MUST enforce a decompression cap (`135,168` bytes, equal to `MAX_ENVELOPE_PAYLOAD_BYTES * 4`) and verify that `CRC32(gunzip(compressed)) == expectedCrc` before decoding the message.
- For `RECORD` (`0x03`), the reassembled message body is **not** gzipped, because AES-256-GCM ciphertext is incompressible and gzip would only add ~20 bytes of header per Record. Record plaintext is compressed *before* encryption instead (Section 4):
  `4B CRC32 (big-endian, IEEE 802.3 over raw bytes) || raw Envelope`
- Receivers MUST verify `CRC32(raw) == expectedCrc` before decoding a `RECORD`.
- For `SYNC_DONE` (`0x04`), the message body is empty (`0` bytes), encoded as a single 8-byte frame with `chunkIndex = 0` and `totalChunks = 1`.

### Reassembly limits

Receivers bound per-connection reassembly state so a stalled or hostile Peer cannot exhaust memory:
- At most `8` concurrently reassembling transfers (`MAX_IN_FLIGHT_TRANSFERS`), keyed by `(frameType, transferId)`. Starting a ninth evicts the oldest incomplete transfer.
- At most `136,192` bytes (`MAX_REASSEMBLED_BODY_BYTES = MAX_ENVELOPE_PAYLOAD_BYTES * 4 + 1024`) of chunk payload per transfer. A transfer that exceeds this is discarded.
- A frame whose `totalChunks` disagrees with an in-flight transfer of the same key discards that transfer.

## 4. Cryptography and opaque Channel IDs

### Channel keys and passphrase derivation

Every `Channel` is identified by a 32-byte (256-bit) symmetric key (`CHANNEL_KEY_BYTES = 32`).

- **Random Channel:** Generate 32 bytes from a cryptographically secure RNG.
- **Passphrase Channel:** Derive 32 bytes from a non-blank UTF-8 passphrase using `PBKDF2WithHmacSHA256`:
  - Salt: ASCII `"hawknet-v1-channel-key-derivation"` (33 bytes)
  - Iterations: `100,000`
  - Output length: `256` bits (`32` bytes)

### Opaque `channelId` derivation

To hide Channel names and keys from non-member Peers while allowing per-Channel deduplication and quotas, the 8-byte `channelId` (`CHANNEL_ID_BYTES = 8`, 16 lowercase hex chars) is derived by domain-separated hashing:

```text
channelId = SHA-256("hawknet-v1-channel-id:" || keyBytes)[0..8]
```

where `"hawknet-v1-channel-id:"` is the 22-byte ASCII prefix and `keyBytes` is the 32-byte Channel key.

### Record plaintext layout

Before encryption, the Record's private fields are packed into a big-endian binary buffer:

| Field | Length | Constraints |
| --- | --- | --- |
| `recordTypeLen` | 1 B | Unsigned `1..64` |
| `recordType` | `recordTypeLen` B | Non-blank UTF-8 string (e.g., `match_report`, `schedule`, `assignment`, `heartbeat`, `super_scout_note`, `pit_report`) |
| `originPeerIdLen` | 1 B | Unsigned `1..32` |
| `originPeerId` | `originPeerIdLen` B | UTF-8 `Peer ID` hex string of the authoring Peer |
| `jsonPayload` | remaining bytes | UTF-8 JSON string, maximum `32,768` bytes (`32 KB`) |

### Plaintext compression (Envelope `flags` bit 0)

Before encryption, the sender compresses the packed plaintext with raw DEFLATE (RFC 1951, no zlib or gzip header). It keeps the compressed form only if it is strictly smaller than the packed plaintext.
- If compressed: set Envelope `flags` bit 0 (`ENVELOPE_FLAG_DEFLATE = 0x01`) and encrypt the DEFLATE stream.
- Otherwise: clear bit 0 and encrypt the packed plaintext as-is.

Because `flags` is bound in the AAD, a relay cannot toggle the compression bit without failing GCM verification. After decrypting, a receiver whose Envelope has bit 0 set MUST inflate the plaintext with an output cap of `32,866` bytes (`1 + 64 + 1 + 32 + 32,768`). It MUST reject the Record if the stream is truncated, has trailing bytes, or exceeds the cap. Senders MUST NOT set bit 0 on an uncompressed plaintext.

Typical ~2 KB JSON scouting reports compress about 2.5-3x, so this reduces BLE airtime for every Record. Gzipping ciphertext does not help, because ciphertext is incompressible.

### AES-256-GCM encryption and AAD binding

Records are encrypted with `AES-256-GCM` (`AES/GCM/NoPadding`):
- **Key:** 32-byte Channel key.
- **IV (nonce):** Fresh random 12-byte (`GCM_IV_BYTES = 12`) value per Record.
- **Authentication tag:** 128 bits (`GCM_TAG_BYTES = 16`).
- **AAD:** The exact immutable cleartext `Envelope` prefix (`aadBytes` defined in Section 5).
- **Plaintext:** the packed plaintext above, raw-DEFLATE compressed when `flags` bit 0 is set.
- **Sealed payload (`payloadBytes`):** `12B IV || ciphertext || 16B GCM tag`. Minimum length is `28` bytes; maximum is `33,792` bytes (`32 KB + 1024 B`).

Because `protocolVersion`, `flags`, `channelId`, `uuid`, `createdAtMs`, `ttlSec`, and `maxHops` are bound as AAD, any modification to those metadata fields or transplantation of a ciphertext into another Channel fails GCM tag verification on member Peers. `hopCount` is intentionally excluded from AAD so relay Peers can increment it on each hop without holding the Channel key.

## 5. Binary Envelope format (`RECORD`, `0x03`)

The raw (uncompressed) body of a `RECORD` message is a single big-endian binary `Envelope`:

| Section | Field | Length | Type / Constraints |
| --- | --- | --- | --- |
| **AAD** | `protocolVersion` | 1 B | uint8, must be `1` |
| **AAD** | `flags` | 1 B | uint8. Bit 0 (`0x01`) = plaintext is raw-DEFLATE compressed (Section 4). Bits 1..7 reserved `0`. |
| **AAD** | `channelId` | 8 B | Opaque derived Channel ID |
| **AAD** | `uuidLen` | 1 B | uint8, `1..64` |
| **AAD** | `uuid` | `uuidLen` B | UTF-8 Record UUID |
| **AAD** | `createdAtMs` | 8 B | int64 BE, Unix epoch milliseconds |
| **AAD** | `ttlSec` | 4 B | int32 BE, non-negative, default `7200` (2 hours) |
| **AAD** | `maxHops` | 1 B | uint8, default `8` |
| *Tail* | `hopCount` | 1 B | uint8, `0` at origin; incremented by `+1` (capped at `255`) by each receiver before storage |
| *Tail* | `payloadLen` | 4 B | int32 BE, `0..33792`, must match remaining bytes |
| *Tail* | `payloadBytes` | `payloadLen` B | `12B IV \|\| ciphertext \|\| 16B GCM tag` (minimum 28 bytes for valid Records) |

### Validation on receipt

When a Peer receives an `Envelope`:
1. Reject if `protocolVersion != 1` or `payloadBytes.size < 28`.
2. Compute `effectiveMaxHops = min(envelope.maxHops, localConfig.maxHops)`. Reject if `envelope.hopCount >= effectiveMaxHops`.
3. Set stored `hopCount = min(envelope.hopCount + 1, 255)`.
4. If the Peer is subscribed to `channelId`: decrypt and verify the AES-256-GCM tag with `aadBytes`, then inflate the plaintext if `flags` bit 0 is set. Reject tampered or transplanted Envelopes and plaintext that does not inflate. Store durably (`isRelayBuffer = false`).
5. If the Peer is not subscribed to `channelId`: store in the bounded `Relay Buffer` (`isRelayBuffer = true`) subject to the guardrails in Section 7.
6. If a Peer later joins a Channel for which it already holds buffered Envelopes, it verifies each buffered Envelope against the Channel key, deletes any invalid entries, and promotes valid entries to durable Subscribed storage.

## 6. Bucketed Merkle Manifests and Sync Session flow

### Binary `MANIFEST` format (`0x01`)

The raw (uncompressed) body of a `MANIFEST` message is big-endian:

```text
2B channelCount (uint16)
repeat channelCount times:
    8B channelId
    1B flags                (bit 0 = 0x01 if Peer is subscribed, 0x00 if relaying;
                             bit 1 = 0x02 if bucketed mode, 0x00 if inline mode)
    1B minHopsToSubscriber  (uint8: 0 if subscribed, 1..7 shortest known hops to a subscriber, 255 if unknown)
    1B encounterScore       (uint8: 0..255 PRoPHET delivery predictability; 255 if subscribed)
    8B channelDigest        (first 8 bytes of SHA-256 over Channel's sorted UTF-8 UUIDs joined by '\n')
    if (isBucketed == 0):           // Inline mode (uuidCount <= 32)
        4B uuidCount        (int32)
        repeat uuidCount times:
            1B uuidLen      (uint8, 1..64)
            uuidLen B uuid  (UTF-8)
    if (isBucketed == 1):           // Bucketed mode (uuidCount > 32)
        64B bucketHashes            // 16 x 4B big-endian bucket hashes (buckets 0..15)
```

Manifest construction and bucketing rules:
- List Subscribed Channels first (sorted ascending by `channelIdHex`, with `minHopsToSubscriber = 0` and `encounterScore = 255`), followed by foreign Channels (sorted ascending by `channelIdHex`).
- Include a foreign Channel in `MANIFEST` if this Peer holds at least one forwardable Relay Buffer Record for it OR if this Peer holds an encounter-table entry with `encounterScore >= 16` (encounter-only entries use inline mode with `uuidCount = 0`).
- Omit foreign Records that are expired or have `hopCount >= effectiveMaxHops`.
- **`channelDigest` (8 bytes):** Sort the Channel's forwardable Record UUIDs in ascending lexicographical UTF-8 order, join with ASCII `\n` (`0x0A`), compute `SHA-256`, and truncate to the first 8 bytes (empty Channel = `e3b0c44298fc1c14`). Channels whose `channelDigest` matches the local Peer's `channelDigest` are skipped with zero UUID or bucket traffic.
- **Inline vs. bucketed mode:** Channels with `<= 32` Records (`MANIFEST_INLINE_THRESHOLD = 32`) send their UUIDs inline (`isBucketed = 0`), ordered newest-first (`createdAtMs DESC`, then `receivedAtMs DESC`, then `uuid ASC`). Channels with `> 32` Records send 16 fixed 4-byte bucket hashes (`isBucketed = 1`, `64` bytes total).
- **Bucket partitioning (clock-independent):** Each Record UUID is assigned to bucket `b = (SHA-256(uuidUtf8)[0] & 0xFF) >>> 4` (`0..15`).
- **Bucket hash (4 bytes):** For each bucket `b in 0..15`, sort the UTF-8 UUIDs assigned to bucket `b` in ascending lexicographical order, join with `\n` (`0x0A`), compute `SHA-256`, and take the first 4 bytes as a big-endian `uint32` (empty bucket = first 4 bytes of `SHA-256("")` = `0xe3b0c442`).

### Channel-aware gradient routing (PRoPHET Spray-and-Focus)

Channel gradients operate strictly on opaque 8-byte `channelId` hashes inside Sync Session `MANIFEST` frames and never appear in BLE advertisements or Scan Responses.

- **Bounded encounter table:** Each Peer maintains an in-memory table of up to `128` foreign `channelId`s mapping to `(minHopsToSubscriber, encounterScore, updatedAtMs)`. Locally subscribed Channels are excluded from the foreign encounter table.
- **Exponential time decay (15-minute half-life):** Before reading or exchanging scores, decay each entry by:
  ```text
  score_decayed = score * 0.5 ^ (elapsedMs / 900_000)
  ```
  Prune entries whose decayed score drops below `5`. When inserting beyond `128` entries, evict the lowest-score entry (tie-breaking by oldest `updatedAtMs`, then `channelIdHex`).
- **Direct and transitive updates on remote `MANIFEST`:** Let `P_old = score_decayed / 255` and `P_remote = remote.encounterScore / 255`:
  - **Direct subscriber encounter** (`remote.isSubscribed == true`): set `minHopsToSubscriber = 1` and `P_new = P_old + (1 - P_old) * 0.75` (scaled to `0..255`).
  - **Transitive gradient update** (`remote.isSubscribed == false`, `remote.minHopsToSubscriber in 1..6`, `remote.encounterScore > 0`): set `minHopsToSubscriber = min(localMinHops, remote.minHopsToSubscriber + 1)` and `P_new = P_old + (1 - P_old) * P_remote * 0.5` (scaled to `0..255`).
- **Manifest inclusion threshold:** Include encounter-only foreign Channels (0 local Records) in `MANIFEST` only when `encounterScore >= 16`.
- **Hybrid Spray-and-Focus forwarding:**
  - **Spray (`hopCount <= 2`):** Foreign Records with `hopCount` in `0..2` may be forwarded and accepted into spare Relay Buffer capacity even when `encounterScore == 0`, preserving cold-start 1–2 hop bridges.
  - **Focus (`hopCount >= 3`):** Foreign Records with `hopCount` in `3..maxHops - 1` are only forwarded to (and accepted by) a non-member Peer that has a positive gradient (`encounterScore > 0` / `minHopsToSubscriber < 255`) toward a subscriber of that Channel.

### Binary `BUCKET_REQ` (`0x05`) and `BUCKET_UUIDS` (`0x06`) formats

When a Peer receives a remote `MANIFEST`, it checks every remote bucketed Channel (`isBucketed == 1`):
- If the local Peer's `channelDigest` matches `remote.channelDigest`, skip the Channel completely.
- If the local Peer has `0` Records for that Channel, request bitmask `0xFFFF` (all 16 buckets).
- Otherwise, compare the local Peer's 16 bucket hashes (computed from local UUIDs if the local Channel is inline) against `remote.bucketHashes`, setting bit `(1 << b)` for each differing bucket `b in 0..15`.

If no remote bucketed Channel needs a bucket request, Round 2 is skipped completely and the Peer proceeds directly to `WANT`. Otherwise, the Peer sends `BUCKET_REQ` (`0x05`):

```text
2B channelCount (uint16)
repeat channelCount times:
    8B channelId
    2B bucketBitmask (uint16, bit b = bucket b; 0xFFFF = all 16 buckets)
```

The remote Peer replies with `BUCKET_UUIDS` (`0x06`), listing all forwardable UUIDs in the requested buckets for each requested Channel, ordered newest-first (`createdAtMs DESC`, then `receivedAtMs DESC`, then `uuid ASC`):

```text
2B channelCount (uint16)
repeat channelCount times:
    8B channelId
    4B uuidCount (int32)
    repeat uuidCount times:
        1B uuidLen (uint8, 1..64)
        uuidLen B uuid (UTF-8)
```

Once `BUCKET_UUIDS` arrives, the requester merges the returned UUIDs into the remote Manifest and runs the standard 3-tier `WANT` computation below.

### `WANT` format (`0x02`)

The raw (uncompressed) body of a `WANT` message is the list of requested Record UUIDs joined by ASCII `\n` (`0x0A`) in UTF-8, or 0 bytes if no Records are needed.

Receivers build their `WANT` list in three priority tiers, deduplicating UUIDs already stored locally:
1. **Mutually subscribed Channels** (`remote.isSubscribed == true` and locally subscribed): uncapped, newest-first.
2. **Locally subscribed Channels relayed by the remote Peer** (`remote.isSubscribed == false` and locally subscribed): uncapped, newest-first.
3. **Foreign Channels** (not locally subscribed): ranked by descending local `encounterScore` (round-robin newest-first within the same score tier), capped at `maxForeignPullPerSession` (default `64`).

### Sync Session handshake

```text
Initiator (Pairwise-Hash)                        Server (non-initiator)
  |-- GATT connect, HIGH priority, MTU 517 -------->|
  |-- Discover service, enable TX CCCD ------------>|
  |-- MANIFEST (Round 1: inline/bucketed) --------->|
  |<-- MANIFEST (Round 1: inline/bucketed) ---------|
  |                                                 |
  |  [Round 2: only for differing bucketed Channels; skipped with zero frames otherwise]
  |<-- BUCKET_REQ (optional, if server needs) ------|
  |-- BUCKET_REQ (optional, if initiator needs) --->|
  |-- BUCKET_UUIDS (if server sent BUCKET_REQ) ---->|
  |<-- BUCKET_UUIDS (if initiator sent BUCKET_REQ) -|
  |                                                 |
  |<-- WANT (UUIDs server wants from initiator) ----|
  |-- WANT (UUIDs initiator wants from server) ---->|
  |<-- RECORD frames (in WANT order) ---------------|
  |<-- SYNC_DONE -----------------------------------|
  |-- RECORD frames (in WANT order) --------------->|
  |-- SYNC_DONE ----------------------------------->|
  |-- GATT disconnect ----------------------------->|
```

Both Peers stream `RECORD` frames in the exact order requested by `WANT`, skipping any Record that is no longer forwardable. The initiator disconnects once it has both sent its own `SYNC_DONE` and received the server's `SYNC_DONE`.

## 7. Relay Buffer guardrails and anti-loop termination

Non-member Peers forward foreign Records through a bounded `Relay Buffer` so a single team or buggy app cannot exhaust venue airtime or tablet storage. Subscribed Channel Records are stored durably and are never evicted by Relay Buffer limits.

| Guardrail | Default (`NORMAL` / `PREFERRED`) | Role-scaled defaults (`BACKBONE` / `MINIMAL`) | Rule |
| --- | --- | --- | --- |
| Total Relay Buffer cap | `4 MB` (`4,194,304` B) | `BACKBONE`: `16 MB` (`16,777,216` B) | Measured by exact Envelope wire size. Evicts lowest-`encounterScore` foreign Records first (LRU within the same score tier: `receivedAtMs ASC`, `createdAtMs ASC`, `uuid ASC`), never evicting higher-score Records for a lower-score arrival. |
| Per-foreign-channel cap | `512 KB` (`524,288` B) | `BACKBONE`: `1 MB` (`1,048,576` B) | Enforced before total cap. Evicts oldest foreign Records from the same `channelId` only, isolating noisy Channels from other teams. |
| Foreign TTL | `7,200 s` (2 hours) | Same | `effectiveTtlSec = min(envelope.ttlSec, config.foreignTtlSec)`. Expired when `(nowMs - createdAtMs) >= effectiveTtlMs` OR `(nowMs - receivedAtMs) >= foreignTtlSec * 1000`. |
| Max hops | `8` | Same | `effectiveMaxHops = min(envelope.maxHops, config.maxHops)`. Records with `hopCount >= effectiveMaxHops` are neither stored in the Relay Buffer nor forwarded. |
| Per-session foreign pull cap | `64` Records | `MINIMAL`: `16` Records | Bounds how many foreign Records a Peer requests in Tier 3 of a single `WANT` message. |

Role-scaled defaults apply automatically when `RelayBufferConfig` is left at its default values; explicit `RelayBufferConfig` overrides are always respected.

### Anti-loop termination

Because Relay Buffers are bounded and per-Peer subscriptions differ, two Peers can finish a Sync Session and still have different `State Digest` values. To prevent reconnect loops:
- When a Sync Session initiated with remote Peer `P` completes cleanly, record `P.lastSyncedRemoteDigestHex = targetDigestAtStart` (the digest `P` advertised when the session began).
- The scheduler skips initiating a new Sync Session with `P` while `P.digestHex == P.lastSyncedRemoteDigestHex`.
- As soon as `P` advertises a new digest (`P.digestHex != P.lastSyncedRemoteDigestHex`), or local Records change (which clears `lastSyncedRemoteDigestHex` for mismatched Peers), the initiator reconnects promptly.

## 8. Channel Invite URI format

Channels are shared via QR codes or links using the `hawknet` URI scheme:

```text
hawknet://v1/channel?k=<base64url-32B-key>&name=<optional-label>
```

- **Scheme:** `hawknet`
- **Host:** `v1`
- **Path:** `/channel`
- **`k` (required):** The 32-byte symmetric key encoded with RFC 4648 Base64URL without `=` padding (43 characters). Decoded length MUST be exactly 32 bytes.
- **`name` (optional):** Human-readable Channel label, UTF-8 percent-encoded (spaces encoded as `%20`). Trimmed of leading/trailing whitespace on parse; omitted when blank or null.
