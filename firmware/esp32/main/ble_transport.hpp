#pragma once

#include "hawknet/relay_store.hpp"
#include "hawknet/sync_session.hpp"
#include "hawknet/types.hpp"

#include <cstdint>

namespace hawknet_ble {

// Initializes NimBLE (dual Central + Peripheral), GATT service, advertising, and scanning.
bool init(
    hawknet::PeerId local_peer_id,
    hawknet::RelayStore* store,
    hawknet::PeerScheduler* scheduler);

// Periodic 500 ms tick: expires stale peers, updates Trickle radio mode, starts outbound Sync Sessions.
void tick(int64_t now_ms, hawknet::RelayWillingness willingness);

// Refreshes the 12-byte Scan Response payload (e.g. after State Digest or willingness changes).
void refresh_advertisement(int64_t now_ms, hawknet::RelayWillingness willingness);

bool is_syncing();

}  // namespace hawknet_ble
