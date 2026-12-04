# 2026 Scouting Android

Team 2713 Android scouting app and its offline peer-to-peer BLE sync layer for sharing scouting data across tablets in the stands.

## Language

**Record**:
An immutable, typed JSON payload identified by a UUID and a Record Type, such as a match scouting report, schedule update, station assignment, heartbeat, or super-scouting note. Corrections create a new Record with a new UUID rather than modifying an existing one.
_Avoid_: Document, report, message, item

**Record Type**:
A short string tag on a Record (such as `match_report`, `schedule`, `assignment`, `heartbeat`, or `super_scout_note`) that tells consumers how to interpret its JSON payload while keeping the Mesh transport generic.
_Avoid_: Schema, kind, category

**Peer**:
Another tablet running the scouting app in the foreground and reachable over BLE.
_Avoid_: Node, device, neighbor, client

**Peer ID**:
A persistent random 4-byte identifier generated on first launch to distinguish Peers without relying on randomized Bluetooth MAC addresses.
_Avoid_: Device ID, MAC address

**Mesh**:
The peer-to-peer BLE gossip network through which Peers discover one another, reconcile missing Records, and relay them across multiple hops.
_Avoid_: Bluetooth SIG Mesh, network, swarm

**State Digest**:
An 8-byte truncated SHA-256 hash of a Peer's sorted Record UUIDs, advertised in BLE service data so Peers only connect when their Record sets differ.
_Avoid_: Checksum, version, hash

**Manifest**:
The list of known Record UUIDs exchanged at the start of a Sync Session so each Peer can compute which Records the other is missing.
_Avoid_: Index, inventory, catalog

**Sync Session**:
A single BLE GATT connection between two Peers, initiated by the higher Peer ID, that exchanges Manifests and streams missing Records before disconnecting.
_Avoid_: Handshake, sync job, transfer
