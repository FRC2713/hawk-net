# HawkNet Relay

A dedicated Android Relay Peer app that expands a venue's offline HawkNet BLE Mesh by holding and forwarding opaque encrypted Records without joining any Channel.

## Language

### Network & Peers

**Mesh**:
The shared peer-to-peer BLE gossip network through which all HawkNet Peers discover one another, reconcile missing Records, and relay them across multiple hops.
_Avoid_: Bluetooth SIG Mesh, swarm, cluster

**Peer**:
Any device running an app built on HawkNet that participates in the Mesh over BLE.
_Avoid_: Node, device, neighbor, client

**Relay Peer**:
A Peer subscribed to no Channels that participates in the Mesh solely to hold and forward opaque Records in its Relay Buffer.
_Avoid_: Repeater, relay node, dumb node, bridge

**Peer ID**:
A persistent random 4-byte identifier generated on first launch to distinguish Peers without relying on randomized Bluetooth MAC addresses.
_Avoid_: Device ID, MAC address

### Storage & Sync

**Relay Buffer**:
A bounded cache on a Peer that temporarily holds and forwards Records belonging to Channels the Peer is not subscribed to.
_Avoid_: Foreign cache, transit queue, spillover store

**Envelope**:
The unencrypted metadata wrapper around a Record's payload (such as identity, Channel reference, expiration, and hop count) that lets Relay Peers deduplicate, enforce quotas, and relay the Record without reading its contents.
_Avoid_: Header, frame, wrapper, metadata

**Record**:
An immutable, UUID-keyed unit of data published to a Channel, carrying an encrypted payload.
_Avoid_: Document, report, message, item, packet

**Sync Session**:
A single BLE GATT connection between two Peers that exchanges Manifests and streams missing Records before disconnecting.
_Avoid_: Handshake, sync job, transfer

### App Modes

**Pocket Mode**:
Default operating mode for a volunteer's personal phone, running screen-off via a connected-device foreground service with automatic battery protection.
_Avoid_: Background mode, normal mode

**Dedicated Station Mode**:
Optional operating mode for a spare plugged-in phone or tablet that pins `BACKBONE` Relay Willingness and displays a dim, burn-in-safe ambient status screen.
_Avoid_: Kiosk mode, always-on mode, server mode
