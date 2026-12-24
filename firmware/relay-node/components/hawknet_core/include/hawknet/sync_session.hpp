#pragma once

#include "hawknet/framing.hpp"
#include "hawknet/relay_store.hpp"
#include "hawknet/types.hpp"

#include <cstdint>
#include <functional>
#include <map>
#include <optional>
#include <set>
#include <string>
#include <vector>

namespace hawknet {

class SyncSession {
public:
    using SendFrameFn = std::function<void(const std::vector<uint8_t>& frame)>;

    SyncSession(
        bool is_initiator,
        uint16_t mtu,
        RelayStore& store,
        SendFrameFn send_frame);

    void set_mtu(uint16_t mtu) { mtu_ = mtu; }

    // Called once GATT is ready (service discovered + TX CCCD enabled for initiator).
    void start(int64_t now_ms);

    // Feeds one raw BLE GATT frame received on RX (server) or TX Notify (initiator).
    // Returns false on fatal protocol error.
    bool on_frame(const uint8_t* data, size_t len, int64_t now_ms);

    bool is_complete() const { return local_done_ && remote_done_; }
    bool stored_new_records() const { return stored_new_records_ > 0; }
    size_t records_received() const { return stored_new_records_; }
    size_t records_sent() const { return sent_records_; }

private:
    void send_message(FrameType type, const std::vector<uint8_t>& raw, bool use_stored_blocks);
    void send_sync_done();
    void handle_manifest(const std::vector<uint8_t>& raw, int64_t now_ms);
    void handle_bucket_req(const std::vector<uint8_t>& raw, int64_t now_ms);
    void handle_bucket_uuids(const std::vector<uint8_t>& raw, int64_t now_ms);
    void handle_want(const std::vector<uint8_t>& raw, int64_t now_ms);
    void handle_record(const std::vector<uint8_t>& raw, int64_t now_ms);
    void send_want_from_remote_manifest(int64_t now_ms);

    bool is_initiator_;
    uint16_t mtu_;
    RelayStore& store_;
    SendFrameFn send_frame_;

    FrameReassembler reassembler_;
    uint16_t next_transfer_id_ = 1;

    bool sent_manifest_ = false;
    bool awaiting_bucket_uuids_ = false;
    bool local_done_ = false;
    bool remote_done_ = false;

    Manifest remote_manifest_;
    std::set<ChannelId> remote_gradient_channels_;

    size_t stored_new_records_ = 0;
    size_t sent_records_ = 0;
};

struct DiscoveredPeer {
    PeerId peer_id{};
    std::array<uint8_t, 6> ble_addr{};
    uint8_t ble_addr_type = 0;
    int8_t rssi = -100;
    RelayWillingness willingness = RelayWillingness::NORMAL;
    StateDigest digest{};
    int64_t last_seen_ms = 0;

    // Anti-loop and backoff state
    std::optional<StateDigest> last_synced_remote_digest;
    int64_t last_sync_attempt_ms = 0;
    int64_t next_retry_after_ms = 0;
    uint32_t consecutive_failures = 0;
};

class PeerScheduler {
public:
    explicit PeerScheduler(PeerId local_peer_id);

    void on_peer_seen(
        const ScanResponseData& scan,
        const std::array<uint8_t, 6>& addr,
        uint8_t addr_type,
        int8_t rssi,
        int64_t now_ms,
        const StateDigest& local_digest);

    // Call whenever local RelayStore changes (clears anti-loop suppression on mismatched Peers).
    void on_local_state_changed(int64_t now_ms);

    void expire_stale_peers(int64_t now_ms);

    // Picks the highest-priority eligible Peer that we should initiate a Sync Session with.
    std::optional<DiscoveredPeer> select_next_sync_target(
        const StateDigest& local_digest,
        int64_t now_ms) const;

    void on_sync_finished(
        const PeerId& peer_id,
        const StateDigest& target_digest_at_start,
        bool success,
        int64_t now_ms);

    RadioMode radio_mode(int64_t now_ms) const;
    size_t peer_count() const { return peers_.size(); }

private:
    static constexpr int64_t STALE_ACTIVE_MS = 25000;
    static constexpr int64_t STALE_IDLE_MS = 30000;
    static constexpr int64_t BASE_COOLDOWN_MS = 4000;
    static constexpr int64_t MAX_BACKOFF_MS = 30000;
    static constexpr int64_t QUIET_AFTER_MS = 15000;
    static constexpr int64_t IDLE_AFTER_MS = 60000;

    PeerId local_peer_id_;
    std::map<PeerId, DiscoveredPeer> peers_;
    int64_t last_activity_ms_ = 0;
};

}  // namespace hawknet
