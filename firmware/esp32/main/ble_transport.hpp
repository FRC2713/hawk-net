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

// Point-in-time copy of the transport's state for the debug screen and logs, read under the BLE lock.
struct DebugSnapshot {
    bool ble_ready = false;
    hawknet::RadioMode radio_mode = hawknet::RadioMode::ACTIVE;
    size_t peer_count = 0;
    hawknet::RelayStoreStats store{};
    size_t buffer_capacity_bytes = 0;

    bool syncing = false;
    bool sync_is_initiator = false;
    uint32_t syncs_ok = 0;
    uint32_t syncs_failed = 0;

    // Most recent finished Sync Session; last_sync_ms is 0 until one finishes.
    int64_t last_sync_ms = 0;
    bool last_sync_ok = false;
    size_t last_sync_rx = 0;
    size_t last_sync_tx = 0;
};

DebugSnapshot debug_snapshot();

}  // namespace hawknet_ble
