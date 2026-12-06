# Advertised state digests and deterministic GATT tie-breaking

Status: accepted

## Decision

Each Peer broadcasts its 4-byte Peer ID and a compact State Digest of its sorted Record UUIDs in BLE advertisement service data (8 bytes originally; updated in v1 to a 7-byte State Digest paired with a 1-byte protocol version/flags header inside the 12-byte Scan Response). Only the Peer with the lexicographically higher Peer ID initiates a GATT Sync Session, running one outgoing session at a time, and only when the Peer's State Digest differs from its own.

## Context

Opening simultaneous GATT connections in both directions between two Android tablets causes flaky disconnects and radio contention, and polling idle peers repeatedly wastes BLE airtime when 7 tablets sit together in the stands.

## Consequences

- Idle tablets with identical Record sets stay silent at the GATT layer until a new Record is created on any tablet.
- Any single Sync Session reconciles both directions (higher Peer ID pulls and pushes missing Records) before disconnecting so the next Peer can sync.
- Deleting Records is local-only with no distributed tombstones; wiping one tablet lets it immediately re-sync all Records from nearby Peers.
