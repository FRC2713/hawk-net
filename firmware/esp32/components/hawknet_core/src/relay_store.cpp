#include "hawknet/relay_store.hpp"

#include "hawknet/protocol.hpp"

#include <algorithm>
#include <cmath>
#include <set>

namespace hawknet {

namespace {

double compute_decayed_score(const EncounterEntry& e, int64_t now_ms) {
    if (now_ms <= e.updated_at_ms) return e.score;
    double elapsed = static_cast<double>(now_ms - e.updated_at_ms);
    return e.score * std::pow(0.5, elapsed / 900000.0);
}

}  // namespace

RelayStore::RelayStore(RelayBufferConfig config) : config_(config) {}

bool RelayStore::is_record_expired(const StoredRecord& rec, int64_t now_ms) const {
    int64_t foreign_ttl_ms = static_cast<int64_t>(config_.foreign_ttl_sec) * 1000LL;
    int64_t rec_ttl_ms = static_cast<int64_t>(rec.envelope.ttl_sec) * 1000LL;
    int64_t effective_ttl_ms = std::min(foreign_ttl_ms, rec_ttl_ms);

    // Relay Peers without an RTC use uptime-based now_ms, so received_at_ms is always valid.
    if (now_ms - rec.received_at_ms >= effective_ttl_ms) {
        return true;
    }
    return false;
}

bool RelayStore::is_record_forwardable(const StoredRecord& rec, int64_t now_ms) const {
    if (is_record_expired(rec, now_ms)) return false;
    uint8_t effective_max_hops = std::min(rec.envelope.max_hops, config_.max_hops);
    if (rec.envelope.hop_count >= effective_max_hops) return false;
    return true;
}

void RelayStore::decay_and_prune_encounters(int64_t now_ms) {
    for (auto it = encounters_.begin(); it != encounters_.end();) {
        double decayed = compute_decayed_score(it->second, now_ms);
        if (decayed < PRUNE_SCORE_THRESHOLD) {
            it = encounters_.erase(it);
        } else {
            it->second.score = decayed;
            it->second.updated_at_ms = now_ms;
            ++it;
        }
    }
}

uint8_t RelayStore::decayed_encounter_score(const ChannelId& channel_id, int64_t now_ms) const {
    auto it = encounters_.find(channel_id);
    if (it == encounters_.end()) return 0;
    double d = compute_decayed_score(it->second, now_ms);
    if (d < PRUNE_SCORE_THRESHOLD) return 0;
    if (d > 255.0) return 255;
    return static_cast<uint8_t>(std::lround(d));
}

bool RelayStore::prune_expired(int64_t now_ms) {
    decay_and_prune_encounters(now_ms);
    std::vector<std::string> to_remove;
    for (const auto& [uuid, rec] : records_) {
        if (is_record_expired(rec, now_ms)) {
            to_remove.push_back(uuid);
        }
    }
    for (const auto& uuid : to_remove) {
        erase_record(uuid);
    }
    return !to_remove.empty();
}

void RelayStore::erase_record(const std::string& uuid) {
    auto it = records_.find(uuid);
    if (it == records_.end()) return;
    size_t sz = it->second.wire_size;
    ChannelId ch = it->second.envelope.channel_id;
    records_.erase(it);
    total_bytes_ = (total_bytes_ >= sz) ? (total_bytes_ - sz) : 0;
    auto cit = channel_bytes_.find(ch);
    if (cit != channel_bytes_.end()) {
        if (cit->second <= sz) {
            channel_bytes_.erase(cit);
        } else {
            cit->second -= sz;
        }
    }
    digest_dirty_ = true;
}

bool RelayStore::evict_for_channel(const ChannelId& channel_id, size_t needed_bytes) {
    if (needed_bytes > config_.max_per_channel_bytes) return false;

    auto current_ch_bytes = [&]() -> size_t {
        auto it = channel_bytes_.find(channel_id);
        return (it == channel_bytes_.end()) ? 0 : it->second;
    };

    while (current_ch_bytes() + needed_bytes > config_.max_per_channel_bytes) {
        const StoredRecord* victim = nullptr;
        for (const auto& [uuid, rec] : records_) {
            if (rec.envelope.channel_id != channel_id) continue;
            if (!victim ||
                std::tie(rec.received_at_ms, rec.envelope.created_at_ms, rec.envelope.uuid) <
                    std::tie(victim->received_at_ms, victim->envelope.created_at_ms, victim->envelope.uuid)) {
                victim = &rec;
            }
        }
        if (!victim) return false;
        erase_record(victim->envelope.uuid);
    }
    return true;
}

bool RelayStore::evict_global(size_t needed_bytes, uint8_t incoming_score, int64_t now_ms) {
    if (needed_bytes > config_.max_total_bytes) return false;

    while (total_bytes_ + needed_bytes > config_.max_total_bytes) {
        const StoredRecord* victim = nullptr;
        uint8_t victim_score = 255;

        for (const auto& [uuid, rec] : records_) {
            uint8_t sc = decayed_encounter_score(rec.envelope.channel_id, now_ms);
            // Never evict higher-score Records for a lower-score arrival.
            if (sc > incoming_score) continue;

            if (!victim ||
                std::tie(sc, rec.received_at_ms, rec.envelope.created_at_ms, rec.envelope.uuid) <
                    std::tie(victim_score, victim->received_at_ms, victim->envelope.created_at_ms, victim->envelope.uuid)) {
                victim = &rec;
                victim_score = sc;
            }
        }
        if (!victim) return false;
        erase_record(victim->envelope.uuid);
    }
    return true;
}

bool RelayStore::accept_record(const Envelope& incoming, int64_t now_ms) {
    if (incoming.protocol_version != PROTOCOL_VERSION) return false;
    if (incoming.payload_bytes.size() < MIN_ENVELOPE_PAYLOAD_BYTES ||
        incoming.payload_bytes.size() > MAX_ENVELOPE_PAYLOAD_BYTES) {
        return false;
    }
    if (incoming.uuid.empty() || incoming.uuid.size() > MAX_UUID_LEN) return false;
    if (records_.find(incoming.uuid) != records_.end()) return false;

    uint8_t effective_max_hops = std::min(incoming.max_hops, config_.max_hops);
    if (incoming.hop_count >= effective_max_hops) return false;

    // Hybrid Spray-and-Focus (PROTOCOL.md Section 6):
    // Focus (hopCount >= 3) requires a positive gradient toward a subscriber.
    uint8_t score = decayed_encounter_score(incoming.channel_id, now_ms);
    if (incoming.hop_count >= 3 && score == 0) {
        return false;
    }

    Envelope stored = incoming;
    stored.hop_count = (incoming.hop_count < 255) ? static_cast<uint8_t>(incoming.hop_count + 1) : 255;
    size_t sz = stored.wire_size();

    if (!evict_for_channel(stored.channel_id, sz)) return false;
    if (!evict_global(sz, score, now_ms)) return false;

    StoredRecord rec;
    rec.envelope = std::move(stored);
    rec.received_at_ms = now_ms;
    rec.wire_size = sz;

    ChannelId ch = rec.envelope.channel_id;
    std::string uuid = rec.envelope.uuid;
    records_.emplace(std::move(uuid), std::move(rec));
    channel_bytes_[ch] += sz;
    total_bytes_ += sz;
    records_received_total_++;
    digest_dirty_ = true;
    return true;
}

std::optional<Envelope> RelayStore::get_forwardable(
    const std::string& uuid,
    int64_t now_ms,
    bool remote_has_gradient) const {
    auto it = records_.find(uuid);
    if (it == records_.end()) return std::nullopt;
    const StoredRecord& rec = it->second;
    if (!is_record_forwardable(rec, now_ms)) return std::nullopt;
    if (rec.envelope.hop_count >= 3 && !remote_has_gradient) return std::nullopt;
    return rec.envelope;
}

bool RelayStore::has_uuid(const std::string& uuid) const {
    return records_.find(uuid) != records_.end();
}

void RelayStore::update_encounters_from_manifest(const Manifest& remote_manifest, int64_t now_ms) {
    decay_and_prune_encounters(now_ms);

    for (const auto& ch : remote_manifest.channels) {
        bool direct = ch.is_subscribed;
        bool transitive = !ch.is_subscribed &&
                          ch.min_hops_to_subscriber >= 1 &&
                          ch.min_hops_to_subscriber <= 6 &&
                          ch.encounter_score > 0;
        if (!direct && !transitive) continue;

        auto it = encounters_.find(ch.channel_id);
        double p_old = (it != encounters_.end()) ? (it->second.score / 255.0) : 0.0;
        uint8_t local_min_hops = (it != encounters_.end()) ? it->second.min_hops_to_subscriber : 255;

        double p_new = p_old;
        uint8_t new_hops = local_min_hops;
        if (direct) {
            new_hops = 1;
            p_new = p_old + (1.0 - p_old) * 0.75;
        } else {
            uint8_t cand_hops = static_cast<uint8_t>(ch.min_hops_to_subscriber + 1);
            new_hops = std::min(local_min_hops, cand_hops);
            double p_remote = static_cast<double>(ch.encounter_score) / 255.0;
            p_new = p_old + (1.0 - p_old) * p_remote * 0.5;
        }

        double new_score = std::clamp(p_new * 255.0, 0.0, 255.0);
        if (it == encounters_.end() && encounters_.size() >= MAX_ENCOUNTER_ENTRIES) {
            // Evict lowest-score entry, tie-breaking by oldest updated_at_ms then channel_id.
            auto victim = encounters_.begin();
            for (auto cur = encounters_.begin(); cur != encounters_.end(); ++cur) {
                if (std::tie(cur->second.score, cur->second.updated_at_ms, cur->first) <
                    std::tie(victim->second.score, victim->second.updated_at_ms, victim->first)) {
                    victim = cur;
                }
            }
            encounters_.erase(victim);
        }

        encounters_[ch.channel_id] = EncounterEntry{new_hops, new_score, now_ms};
    }
}

std::vector<std::string> RelayStore::forwardable_uuids_for_channel_newest_first(
    const ChannelId& channel_id,
    int64_t now_ms) const {
    std::vector<const StoredRecord*> recs;
    for (const auto& [uuid, rec] : records_) {
        if (rec.envelope.channel_id == channel_id && is_record_forwardable(rec, now_ms)) {
            recs.push_back(&rec);
        }
    }
    std::sort(recs.begin(), recs.end(), [](const StoredRecord* a, const StoredRecord* b) {
        if (a->envelope.created_at_ms != b->envelope.created_at_ms) {
            return a->envelope.created_at_ms > b->envelope.created_at_ms;
        }
        if (a->received_at_ms != b->received_at_ms) {
            return a->received_at_ms > b->received_at_ms;
        }
        return a->envelope.uuid < b->envelope.uuid;
    });
    std::vector<std::string> uuids;
    uuids.reserve(recs.size());
    for (const auto* r : recs) {
        uuids.push_back(r->envelope.uuid);
    }
    return uuids;
}

Manifest RelayStore::build_manifest(int64_t now_ms) {
    prune_expired(now_ms);

    std::set<ChannelId> channel_ids;
    for (const auto& [uuid, rec] : records_) {
        if (is_record_forwardable(rec, now_ms)) {
            channel_ids.insert(rec.envelope.channel_id);
        }
    }
    for (const auto& [cid, enc] : encounters_) {
        if (static_cast<uint8_t>(std::lround(enc.score)) >= MANIFEST_SCORE_THRESHOLD) {
            channel_ids.insert(cid);
        }
    }

    Manifest m;
    for (const auto& cid : channel_ids) {
        auto uuids = forwardable_uuids_for_channel_newest_first(cid, now_ms);
        uint8_t score = decayed_encounter_score(cid, now_ms);
        uint8_t min_hops = 255;
        auto eit = encounters_.find(cid);
        if (eit != encounters_.end()) {
            min_hops = eit->second.min_hops_to_subscriber;
        }

        if (uuids.empty() && score < MANIFEST_SCORE_THRESHOLD) {
            continue;
        }

        ManifestChannel ch;
        ch.channel_id = cid;
        ch.is_subscribed = false;
        ch.min_hops_to_subscriber = min_hops;
        ch.encounter_score = score;
        ch.channel_digest = compute_channel_digest(uuids);

        if (uuids.size() <= MANIFEST_INLINE_THRESHOLD) {
            ch.is_bucketed = false;
            ch.uuids = std::move(uuids);
        } else {
            ch.is_bucketed = true;
            ch.bucket_hashes = compute_bucket_hashes(uuids);
        }
        m.channels.push_back(std::move(ch));
    }
    return m;
}

std::vector<BucketReqEntry> RelayStore::compute_bucket_requests(
    const Manifest& remote_manifest,
    int64_t now_ms) {
    std::vector<BucketReqEntry> reqs;
    for (const auto& rch : remote_manifest.channels) {
        if (!rch.is_bucketed) continue;

        auto local_uuids = forwardable_uuids_for_channel_newest_first(rch.channel_id, now_ms);
        auto local_digest = compute_channel_digest(local_uuids);
        if (local_digest == rch.channel_digest) continue;

        uint16_t mask = 0;
        if (local_uuids.empty()) {
            mask = 0xFFFF;
        } else {
            auto local_buckets = compute_bucket_hashes(local_uuids);
            for (size_t b = 0; b < BUCKET_COUNT; ++b) {
                if (local_buckets[b] != rch.bucket_hashes[b]) {
                    mask |= static_cast<uint16_t>(1u << b);
                }
            }
        }
        if (mask != 0) {
            reqs.push_back(BucketReqEntry{rch.channel_id, mask});
        }
    }
    return reqs;
}

std::vector<BucketUuidsEntry> RelayStore::answer_bucket_requests(
    const std::vector<BucketReqEntry>& reqs,
    int64_t now_ms) {
    std::vector<BucketUuidsEntry> out;
    out.reserve(reqs.size());
    for (const auto& req : reqs) {
        auto all_uuids = forwardable_uuids_for_channel_newest_first(req.channel_id, now_ms);
        BucketUuidsEntry entry;
        entry.channel_id = req.channel_id;
        for (const auto& u : all_uuids) {
            uint8_t b = bucket_index_for_uuid(u);
            if ((req.bucket_bitmask & static_cast<uint16_t>(1u << b)) != 0) {
                entry.uuids.push_back(u);
            }
        }
        out.push_back(std::move(entry));
    }
    return out;
}

std::vector<std::string> RelayStore::compute_want(const Manifest& remote_manifest, int64_t now_ms) {
    // Pure Relay Peer: all Channels are Tier 3 (foreign), ranked by descending local encounterScore,
    // round-robin newest-first within the same score tier, capped at max_foreign_pull_per_session.
    struct Queue {
        uint8_t score = 0;
        std::vector<std::string> missing;
        size_t cursor = 0;
    };

    std::vector<Queue> queues;
    for (const auto& rch : remote_manifest.channels) {
        Queue q;
        q.score = decayed_encounter_score(rch.channel_id, now_ms);
        for (const auto& u : rch.uuids) {
            if (!has_uuid(u)) {
                q.missing.push_back(u);
            }
        }
        if (!q.missing.empty()) {
            queues.push_back(std::move(q));
        }
    }

    // Group by descending encounterScore.
    std::stable_sort(queues.begin(), queues.end(), [](const Queue& a, const Queue& b) {
        return a.score > b.score;
    });

    std::vector<std::string> want;
    want.reserve(config_.max_foreign_pull_per_session);

    size_t i = 0;
    while (i < queues.size() && want.size() < config_.max_foreign_pull_per_session) {
        uint8_t tier_score = queues[i].score;
        size_t j = i;
        while (j < queues.size() && queues[j].score == tier_score) {
            ++j;
        }
        // Round-robin within [i, j)
        bool progressed = true;
        while (progressed && want.size() < config_.max_foreign_pull_per_session) {
            progressed = false;
            for (size_t k = i; k < j && want.size() < config_.max_foreign_pull_per_session; ++k) {
                if (queues[k].cursor < queues[k].missing.size()) {
                    want.push_back(queues[k].missing[queues[k].cursor++]);
                    progressed = true;
                }
            }
        }
        i = j;
    }

    return want;
}

StateDigest RelayStore::state_digest(int64_t now_ms) {
    prune_expired(now_ms);
    if (!digest_dirty_) {
        return cached_digest_;
    }
    std::vector<std::string> uuids;
    uuids.reserve(records_.size());
    for (const auto& [uuid, rec] : records_) {
        uuids.push_back(uuid);
    }
    cached_digest_ = compute_state_digest(std::move(uuids));
    digest_dirty_ = false;
    return cached_digest_;
}

RelayStoreStats RelayStore::stats() const {
    RelayStoreStats s;
    s.record_count = records_.size();
    s.total_bytes = total_bytes_;
    s.channel_count = channel_bytes_.size();
    s.records_received_total = records_received_total_;
    s.records_forwarded_total = records_forwarded_total_;
    return s;
}

}  // namespace hawknet
