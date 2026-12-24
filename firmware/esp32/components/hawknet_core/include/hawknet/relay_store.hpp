#pragma once

#include "hawknet/types.hpp"

#include <cstdint>
#include <map>
#include <optional>
#include <string>
#include <unordered_map>
#include <vector>

namespace hawknet {

struct EncounterEntry {
    uint8_t min_hops_to_subscriber = 255;
    double score = 0.0;  // 0.0 .. 255.0
    int64_t updated_at_ms = 0;
};

struct StoredRecord {
    Envelope envelope;
    int64_t received_at_ms = 0;
    size_t wire_size = 0;
};

struct RelayStoreStats {
    size_t record_count = 0;
    size_t total_bytes = 0;
    size_t channel_count = 0;
    uint64_t records_received_total = 0;
    uint64_t records_forwarded_total = 0;
};

class RelayStore {
public:
    explicit RelayStore(RelayBufferConfig config = {});

    // Prunes expired Records and decayed encounter-table entries.
    // Returns true if any Record was removed (State Digest changed).
    bool prune_expired(int64_t now_ms);

    // Validates, increments hopCount (+1), enforces Relay Buffer caps/eviction, and stores.
    // Returns true if newly inserted.
    bool accept_record(const Envelope& incoming, int64_t now_ms);

    // Looks up a forwardable Record by UUID (respects TTL, hop limit, and Spray-and-Focus).
    std::optional<Envelope> get_forwardable(
        const std::string& uuid,
        int64_t now_ms,
        bool remote_has_gradient) const;

    bool has_uuid(const std::string& uuid) const;

    // Updates PRoPHET encounter table from a remote Peer's Manifest.
    void update_encounters_from_manifest(const Manifest& remote_manifest, int64_t now_ms);

    // Builds this Relay Peer's Manifest (zero subscribed Channels).
    Manifest build_manifest(int64_t now_ms);

    // Computes BUCKET_REQ for differing bucketed Channels in a remote Manifest.
    std::vector<BucketReqEntry> compute_bucket_requests(const Manifest& remote_manifest, int64_t now_ms);

    // Answers a remote Peer's BUCKET_REQ with forwardable UUIDs in requested buckets.
    std::vector<BucketUuidsEntry> answer_bucket_requests(
        const std::vector<BucketReqEntry>& reqs,
        int64_t now_ms);

    // Computes Tier-3 foreign WANT list from a remote Manifest (after optional BUCKET_UUIDS merge).
    std::vector<std::string> compute_want(const Manifest& remote_manifest, int64_t now_ms);

    StateDigest state_digest(int64_t now_ms);
    RelayStoreStats stats() const;
    const RelayBufferConfig& config() const { return config_; }

    uint8_t decayed_encounter_score(const ChannelId& channel_id, int64_t now_ms) const;

private:
    static constexpr size_t MAX_ENCOUNTER_ENTRIES = 128;
    static constexpr double HALF_LIFE_MS = 900000.0;  // 15 minutes
    static constexpr double PRUNE_SCORE_THRESHOLD = 5.0;
    static constexpr uint8_t MANIFEST_SCORE_THRESHOLD = 16;

    bool is_record_expired(const StoredRecord& rec, int64_t now_ms) const;
    bool is_record_forwardable(const StoredRecord& rec, int64_t now_ms) const;
    void decay_and_prune_encounters(int64_t now_ms);
    bool evict_for_channel(const ChannelId& channel_id, size_t needed_bytes);
    bool evict_global(size_t needed_bytes, uint8_t incoming_score, int64_t now_ms);
    void erase_record(const std::string& uuid);
    std::vector<std::string> forwardable_uuids_for_channel_newest_first(
        const ChannelId& channel_id,
        int64_t now_ms) const;

    RelayBufferConfig config_;
    std::unordered_map<std::string, StoredRecord> records_;
    std::map<ChannelId, size_t> channel_bytes_;
    std::map<ChannelId, EncounterEntry> encounters_;
    size_t total_bytes_ = 0;
    uint64_t records_received_total_ = 0;
    uint64_t records_forwarded_total_ = 0;

    bool digest_dirty_ = true;
    StateDigest cached_digest_{};
};

}  // namespace hawknet
