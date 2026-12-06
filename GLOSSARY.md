# HawkNet

An open, offline peer-to-peer BLE gossip mesh library for FRC teams to sync scouting and event data across nearby devices without Wi-Fi or cellular infrastructure.

## Language

### Network & Peers

**Mesh**:
The shared peer-to-peer BLE gossip network through which all HawkNet Peers discover one another, reconcile missing Records, and relay them across multiple hops.
_Avoid_: Bluetooth SIG Mesh, swarm, cluster

**Peer**:
Any device running an app built on HawkNet that participates in the Mesh over BLE.
_Avoid_: Node, device, neighbor, client

**Peer ID**:
A persistent random 4-byte identifier generated on first launch to distinguish Peers without relying on randomized Bluetooth MAC addresses.
_Avoid_: Device ID, MAC address

**Beacon**:
The 12-byte payload a Peer publishes so nearby Peers can see its protocol version, flags, Peer ID, and State Digest without connecting. It travels in the Scan Response's Service Data or, for GATT-only Peers, in the `BEACON` GATT characteristic.
_Avoid_: Scan Response (that's one carrier), advertisement payload, iBeacon

**GATT-only Peer**:
A Peer that can't put Service Data in its Scan Response (such as an iPhone, iPad, or Mac using CoreBluetooth), so it serves its Beacon over GATT, sets the `GATT_ONLY` Beacon flag, and initiates every Sync Session with Peers that advertise Service Data.
_Avoid_: Apple Peer, iOS node, passive Peer

### Channels & Storage

**Channel**:
An encrypted logical data stream within the shared Mesh whose Record payloads can only be read by Peers holding its shared key, while non-member Peers can still relay the opaque Records.
_Avoid_: Topic, room, namespace, group, team

**Channel Invite**:
A shareable link or QR payload containing a Channel's key and optional label so another Peer can join the Channel.
_Avoid_: Join code, invite link, pairing token

**Relay Buffer**:
A bounded, short-lived cache on a Peer that temporarily holds and forwards Records belonging to Channels the Peer is not subscribed to.
_Avoid_: Foreign cache, transit queue, spillover store

### Records & Sync

**Envelope**:
The unencrypted metadata wrapper around a Record's payload (such as identity, Channel reference, expiration, and hop count) that lets non-member Peers deduplicate, enforce quotas, and relay the Record without reading its contents.
_Avoid_: Header, frame, wrapper, metadata

**Record**:
An immutable, UUID-keyed unit of data published to a Channel, carrying an encrypted payload and Record Type. Corrections publish a new Record with a new UUID rather than modifying an existing one.
_Avoid_: Document, report, message, item, packet

**Record Type**:
A short string tag on a Record (such as `match_report`, `schedule`, `assignment`, `heartbeat`, or `super_scout_note`) that tells consumers how to interpret its payload while keeping the Mesh transport generic.
_Avoid_: Schema, kind, category

**State Digest**:
A compact fingerprint of a Peer's current Record set, advertised over BLE so Peers only open a Sync Session when their Record sets differ.
_Avoid_: Checksum, version, hash

**Manifest**:
The per-Channel lists of known Record UUIDs and subscription status exchanged at the start of a Sync Session so each Peer can prioritize subscribed Channels and pull within-quota foreign Records.
_Avoid_: Index, inventory, catalog

**Sync Session**:
A single BLE GATT connection between two Peers, initiated by the Peer selected via deterministic Pairwise-Hash tie-breaking, that exchanges Manifests and streams missing Records before disconnecting.
_Avoid_: Handshake, sync job, transfer
