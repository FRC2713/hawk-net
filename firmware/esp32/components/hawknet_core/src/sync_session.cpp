#include "hawknet/sync_session.hpp"

#include "hawknet/crypto_util.hpp"
#include "hawknet/protocol.hpp"

#include <algorithm>

namespace hawknet {

SyncSession::SyncSession(
    bool is_initiator,
    uint16_t mtu,
    RelayStore& store,
    SendFrameFn send_frame)
    : is_initiator_(is_initiator),
      mtu_(mtu),
      store_(store),
      send_frame_(std::move(send_frame)) {}

void SyncSession::send_message(FrameType type, const std::vector<uint8_t>& raw) {
    std::vector<uint8_t> body;
    if (type == FrameType::RECORD) {
        body = encode_raw_body(raw);
    } else if (!encode_compressed_body(raw, body)) {
        return;
    }
    auto frames = chunk_message(type, next_transfer_id_++, body, mtu_);
    for (const auto& f : frames) {
        send_frame_(f);
    }
}

void SyncSession::send_sync_done() {
    if (local_done_) return;
    std::vector<uint8_t> empty;
    auto frames = chunk_message(FrameType::SYNC_DONE, next_transfer_id_++, empty, mtu_);
    for (const auto& f : frames) {
        send_frame_(f);
    }
    local_done_ = true;
}

void SyncSession::start(int64_t now_ms) {
    if (is_initiator_ && !sent_manifest_) {
        sent_manifest_ = true;
        auto m = store_.build_manifest(now_ms);
        send_message(FrameType::MANIFEST, encode_manifest(m));
    }
}

bool SyncSession::on_frame(const uint8_t* data, size_t len, int64_t now_ms) {
    auto msg_opt = reassembler_.feed(data, len);
    if (!msg_opt.has_value()) {
        return true;
    }
    const auto& msg = *msg_opt;

    if (msg.frame_type == FrameType::SYNC_DONE) {
        remote_done_ = true;
        return true;
    }

    std::vector<uint8_t> raw;
    if (msg.frame_type == FrameType::RECORD) {
        // A corrupt RECORD is dropped without ending the Sync Session (PROTOCOL.md Section 3).
        if (decode_raw_body(msg.body, raw)) {
            handle_record(raw, now_ms);
        }
        return true;
    }
    if (!decode_compressed_body(msg.body, raw, MAX_DECOMPRESSED_BYTES)) {
        return false;
    }

    switch (msg.frame_type) {
        case FrameType::MANIFEST:
            handle_manifest(raw, now_ms);
            break;
        case FrameType::BUCKET_REQ:
            handle_bucket_req(raw, now_ms);
            break;
        case FrameType::BUCKET_UUIDS:
            handle_bucket_uuids(raw, now_ms);
            break;
        case FrameType::WANT:
            handle_want(raw, now_ms);
            break;
        case FrameType::RECORD:
        case FrameType::SYNC_DONE:
            break;  // Handled above.
    }
    return true;
}

void SyncSession::handle_manifest(const std::vector<uint8_t>& raw, int64_t now_ms) {
    auto m_opt = decode_manifest(raw);
    if (!m_opt.has_value()) return;
    remote_manifest_ = std::move(*m_opt);

    // Record channels where remote has a subscriber or positive gradient (for Focus forwarding).
    remote_gradient_channels_.clear();
    for (const auto& ch : remote_manifest_.channels) {
        if (ch.is_subscribed || ch.encounter_score > 0) {
            remote_gradient_channels_.insert(ch.channel_id);
        }
    }

    store_.update_encounters_from_manifest(remote_manifest_, now_ms);

    // Server replies with its own Manifest once it receives the Initiator's Manifest.
    if (!sent_manifest_) {
        sent_manifest_ = true;
        auto local_m = store_.build_manifest(now_ms);
        send_message(FrameType::MANIFEST, encode_manifest(local_m));
    }

    auto bucket_reqs = store_.compute_bucket_requests(remote_manifest_, now_ms);
    if (!bucket_reqs.empty()) {
        awaiting_bucket_uuids_ = true;
        send_message(FrameType::BUCKET_REQ, encode_bucket_req(bucket_reqs));
    } else {
        send_want_from_remote_manifest(now_ms);
    }
}

void SyncSession::handle_bucket_req(const std::vector<uint8_t>& raw, int64_t now_ms) {
    auto reqs_opt = decode_bucket_req(raw);
    if (!reqs_opt.has_value()) return;
    auto entries = store_.answer_bucket_requests(*reqs_opt, now_ms);
    send_message(FrameType::BUCKET_UUIDS, encode_bucket_uuids(entries));
}

void SyncSession::handle_bucket_uuids(const std::vector<uint8_t>& raw, int64_t now_ms) {
    if (!awaiting_bucket_uuids_) return;
    awaiting_bucket_uuids_ = false;

    auto entries_opt = decode_bucket_uuids(raw);
    if (entries_opt.has_value()) {
        for (const auto& entry : *entries_opt) {
            for (auto& ch : remote_manifest_.channels) {
                if (ch.channel_id == entry.channel_id) {
                    ch.uuids = entry.uuids;
                    break;
                }
            }
        }
    }
    send_want_from_remote_manifest(now_ms);
}

void SyncSession::send_want_from_remote_manifest(int64_t now_ms) {
    auto want_uuids = store_.compute_want(remote_manifest_, now_ms);
    send_message(FrameType::WANT, encode_want(want_uuids));
}

void SyncSession::handle_want(const std::vector<uint8_t>& raw, int64_t now_ms) {
    auto wanted = decode_want(raw);
    for (const auto& uuid : wanted) {
        // Look up record; check if remote has gradient for its channel.
        auto rec_opt = store_.get_forwardable(uuid, now_ms, true);
        if (!rec_opt.has_value()) continue;
        bool remote_has_grad = remote_gradient_channels_.count(rec_opt->channel_id) > 0;
        if (rec_opt->hop_count >= 3 && !remote_has_grad) {
            continue;
        }
        send_message(FrameType::RECORD, encode_envelope(*rec_opt));
        sent_records_++;
    }
    send_sync_done();
}

void SyncSession::handle_record(const std::vector<uint8_t>& raw, int64_t now_ms) {
    auto env_opt = decode_envelope(raw);
    if (!env_opt.has_value()) return;
    if (store_.accept_record(*env_opt, now_ms)) {
        stored_new_records_++;
    }
}

// --- PeerScheduler ---

PeerScheduler::PeerScheduler(PeerId local_peer_id) : local_peer_id_(local_peer_id) {}

void PeerScheduler::on_peer_seen(
    const ScanResponseData& scan,
    const std::array<uint8_t, 6>& addr,
    uint8_t addr_type,
    int8_t rssi,
    int64_t now_ms,
    const StateDigest& local_digest) {
    if (scan.peer_id == local_peer_id_ || scan.gatt_only) return;

    auto it = peers_.find(scan.peer_id);
    bool is_new = (it == peers_.end());
    if (is_new) {
        DiscoveredPeer p;
        p.peer_id = scan.peer_id;
        p.ble_addr = addr;
        p.ble_addr_type = addr_type;
        p.rssi = rssi;
        p.willingness = scan.willingness;
        p.digest = scan.state_digest;
        p.last_seen_ms = now_ms;
        peers_.emplace(scan.peer_id, p);
        if (scan.state_digest != local_digest) {
            last_activity_ms_ = now_ms;
        }
        return;
    }

    DiscoveredPeer& p = it->second;
    bool digest_changed = (p.digest != scan.state_digest);
    p.ble_addr = addr;
    p.ble_addr_type = addr_type;
    p.rssi = rssi;
    p.willingness = scan.willingness;
    p.digest = scan.state_digest;
    p.last_seen_ms = now_ms;

    if (digest_changed) {
        // Remote digest changed: reset backoff and clear anti-loop suppression.
        p.consecutive_failures = 0;
        p.next_retry_after_ms = 0;
        if (p.last_synced_remote_digest.has_value() && *p.last_synced_remote_digest != p.digest) {
            p.last_synced_remote_digest.reset();
        }
        if (p.digest != local_digest) {
            last_activity_ms_ = now_ms;
        }
    }
}

void PeerScheduler::on_local_state_changed(int64_t now_ms) {
    last_activity_ms_ = now_ms;
    for (auto& [id, p] : peers_) {
        p.last_synced_remote_digest.reset();
    }
}

void PeerScheduler::expire_stale_peers(int64_t now_ms) {
    int64_t timeout = (radio_mode(now_ms) == RadioMode::IDLE) ? STALE_IDLE_MS : STALE_ACTIVE_MS;
    for (auto it = peers_.begin(); it != peers_.end();) {
        if (now_ms - it->second.last_seen_ms > timeout) {
            it = peers_.erase(it);
        } else {
            ++it;
        }
    }
}

std::optional<DiscoveredPeer> PeerScheduler::select_next_sync_target(
    const StateDigest& local_digest,
    int64_t now_ms) const {
    const DiscoveredPeer* best = nullptr;
    int best_score = -100000;

    for (const auto& [id, p] : peers_) {
        if (p.digest == local_digest) continue;
        if (!should_initiate(local_peer_id_, p.peer_id)) continue;
        if (p.last_synced_remote_digest.has_value() && *p.last_synced_remote_digest == p.digest) {
            continue;
        }
        if (now_ms < p.next_retry_after_ms) continue;

        int score = static_cast<int>(p.rssi) +
                    static_cast<int>(p.willingness) * 4 -
                    static_cast<int>(p.consecutive_failures) * 15;
        if (!best || score > best_score ||
            (score == best_score && p.last_sync_attempt_ms < best->last_sync_attempt_ms)) {
            best = &p;
            best_score = score;
        }
    }

    if (!best) return std::nullopt;
    return *best;
}

void PeerScheduler::on_sync_finished(
    const PeerId& peer_id,
    const StateDigest& target_digest_at_start,
    bool success,
    int64_t now_ms) {
    auto it = peers_.find(peer_id);
    if (it == peers_.end()) return;
    DiscoveredPeer& p = it->second;
    p.last_sync_attempt_ms = now_ms;

    if (success) {
        p.consecutive_failures = 0;
        p.last_synced_remote_digest = target_digest_at_start;
        p.next_retry_after_ms = now_ms + BASE_COOLDOWN_MS;
    } else {
        p.consecutive_failures++;
        int64_t backoff = BASE_COOLDOWN_MS << std::min<uint32_t>(p.consecutive_failures - 1, 3);
        p.next_retry_after_ms = now_ms + std::min(backoff, MAX_BACKOFF_MS);
    }
}

RadioMode PeerScheduler::radio_mode(int64_t now_ms) const {
    int64_t idle = now_ms - last_activity_ms_;
    if (idle >= IDLE_AFTER_MS) return RadioMode::IDLE;
    if (idle >= QUIET_AFTER_MS) return RadioMode::QUIET;
    return RadioMode::ACTIVE;
}

}  // namespace hawknet
