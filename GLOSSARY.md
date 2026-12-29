# HawkNet

An open, offline peer-to-peer BLE gossip Mesh library for FRC teams to sync scouting and event data across nearby Peers without Wi-Fi or cellular infrastructure.

## Canonical vocabulary

Use these terms consistently across code, specs, docs, and UI. The **Avoid** list names synonyms to stay away from in prose so engineers and AI agents do not confuse concepts. (API/BLE role identifiers such as `HawkNetClient` or GATT Client are exempt when naming those specific interfaces.)

### Network & Peers

**Mesh**:
The shared peer-to-peer BLE gossip network (not Bluetooth SIG Mesh) through which all HawkNet Peers discover one another, reconcile missing Records, and relay them across multiple hops.
_Avoid_: Bluetooth SIG Mesh, swarm, cluster

**Peer**:
Any Android tablet, phone, or other BLE-capable host running a HawkNet app that participates in the Mesh.
_Avoid_: Node, device, neighbor, client

**Relay Peer**:
A Peer subscribed to no Channels that participates in the Mesh solely to hold and forward opaque Envelopes in its Relay Buffer.
_Avoid_: Repeater, relay node, dumb node, bridge

**Peer ID**:
A persistent random 4-byte identifier generated on first launch to distinguish Peers without relying on randomized Bluetooth MAC addresses.
_Avoid_: Device ID, MAC address

**Relay Willingness**:
A 2-bit level (`MINIMAL`, `NORMAL`, `PREFERRED`, `BACKBONE`) advertised in the Scan Response so dense venues can steer foreign Relay Buffer traffic toward plugged-in or dedicated Peers.
_Avoid_: Priority level, relay tier

### Channels & Storage

**Channel**:
An encrypted logical set of Records within the shared Mesh whose payloads can only be read by Peers holding its 256-bit key, while non-member Peers relay the opaque Envelopes.
_Avoid_: Topic, room, namespace, group, team

**Subscribed Channel / Foreign Channel**:
A **Subscribed Channel** (also called *joined* or *member* in API/prose) is a Channel whose 256-bit key this Peer holds; its Records are decrypted and stored durably. A **Foreign Channel** is any other Channel whose opaque Envelopes this Peer relays without the key.

**Channel ID (`channelId`)**:
An opaque 8-byte hash (`SHA-256("hawknet-v1-channel-id:" || keyBytes)[0..8]`) used inside Sync Sessions for per-Channel deduplication and quotas without revealing team numbers or Channel names.

**Channel Invite**:
A shareable URI or QR payload (`hawknet://v1/channel?...`) containing a Channel's key and optional label so another Peer can join the Channel.
_Avoid_: Join code, invite link, pairing token

**Relay Buffer**:
A bounded, short-lived cache on a Peer that temporarily holds and forwards Envelopes belonging to Foreign Channels.
_Avoid_: Foreign cache, transit queue, spillover store

### Records & Sync

**Record**:
An immutable, UUID-keyed logical unit of data published to a Channel, with a Record Type and UTF-8 JSON payload. On the wire, a Record travels compressed and encrypted inside an Envelope. Corrections publish a new Record with a new UUID rather than modifying an existing one. (Plain-language docs may refer to a `match_report` Record as a "scouting report".)
_Avoid_: Document, report, message, item, packet

**Record Type**:
A short UTF-8 string tag (1..64 bytes, such as `match_report`, `schedule`, `assignment`, `heartbeat`, `super_scout_note`, or `pit_report`) that tells consumers how to interpret a Record's payload while keeping the Mesh transport generic.
_Avoid_: Schema, kind, category

**Envelope**:
The binary wire unit for one Record: cleartext routing fields (authenticated as Additional Authenticated Data, except `hopCount`) plus the sealed AES-256-GCM payload, letting non-member Peers deduplicate, enforce quotas, and relay the Record without reading it.
_Avoid_: Header, frame, wrapper, metadata

**Beacon**:
The 12 bytes carrying version, flags, Peer ID and State Digest in Scan Response Service Data or the read-only `BEACON` characteristic.

**GATT-only Peer**:
A Peer that advertises only the Primary Service UUID and serves its Beacon over GATT. It initiates toward a Peer that advertises Service Data.

**State Digest**:
A compact 7-byte fingerprint of all distinct Record UUIDs a Peer currently holds (across both Subscribed Channels and non-expired Relay Buffer entries), shared in the Beacon so Peers only open a Sync Session when their Record sets differ.
_Avoid_: Checksum, version, hash

**Manifest**:
The per-Channel summaries (subscription status, 8-byte `channelDigest`, routing gradient, and either inline Record UUIDs or 16 bucket hashes) exchanged at the start of a Sync Session so each Peer can prioritize Subscribed Channels and pull within-quota foreign Records.
_Avoid_: Index, inventory, catalog

**Pairwise-Hash tie-breaking**:
The deterministic `SHA-256(minId || maxId)` bit-0 rule over two 4-byte Peer IDs that picks a single GATT initiator when both Peers use the same discovery mode.

**Sync Session**:
A single BLE GATT connection between two Peers, initiated according to the two Beacons, that exchanges Manifests and streams missing Records before disconnecting.
_Avoid_: Handshake, sync job, transfer

### Routing

**Member Sync**:
Reconciliation of a Channel's Records between Peers that are both subscribed to it. Every Member Sync hop delivers to a destination, so it is never limited by hop count or foreign TTL.
_Avoid_: Subscriber relay, peer sync

**Foreign Carriage**:
The holding and forwarding of opaque Envelopes by Peers not subscribed to their Channel, using the Relay Buffer to bridge the gaps between a Channel's subscribers. All relay overhead guardrails apply here and only here.
_Avoid_: Transit, foreign relay, forwarding

**Foreign Hop Count**:
The number of Foreign Carriage hops a Record has taken since it last left a subscriber of its Channel. Subscribers reset it, so only hops through non-members count against the hop limit.
_Avoid_: Hop count (alone), TTL, path length

**Anchor**:
A subscriber, or a group of subscribers within one hop of each other, that non-members track as a separate destination for a Foreign Channel, so Foreign Carriage can reach every group of subscribers instead of only the nearest one.
_Avoid_: Sink, destination node, subscriber cluster

**Routing Gradient**:
A Peer's per-Anchor estimate, for a Foreign Channel, of how many hops away that Anchor is and how likely the Peer is to reach it. A neighbour makes progress when it is closer to any Anchor than the current holder.
_Avoid_: Route table, distance vector, gradient score

**Spray**:
The Foreign Carriage mode used when a holder knows no Routing Gradient for a Record's Channel: the Record is copied to nearby Peers, bounded by its Copy Tickets.
_Avoid_: Flood, broadcast

**Focus**:
The Foreign Carriage mode used when a holder knows a Routing Gradient for a Record's Channel: the Record is copied to Peers ranked by progress toward an Anchor.
_Avoid_: Directed forwarding, unicast

**Copy Ticket**:
A share of a Record's Spray allowance. Each hand-off during Spray splits the holder's Copy Tickets with the receiver, which bounds how many copies blind spreading can create.
_Avoid_: Token, credit, copy count
