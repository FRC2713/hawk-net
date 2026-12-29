#include "hawknet/protocol.hpp"

#include "hawknet/crypto_util.hpp"

#include <algorithm>
#include <cstring>

namespace hawknet {

namespace {

void write_u16_be(std::vector<uint8_t>& out, uint16_t v) {
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(v & 0xFF));
}

void write_u32_be(std::vector<uint8_t>& out, uint32_t v) {
    out.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    out.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(v & 0xFF));
}

void write_i64_be(std::vector<uint8_t>& out, int64_t v) {
    uint64_t u = static_cast<uint64_t>(v);
    for (int i = 7; i >= 0; --i) {
        out.push_back(static_cast<uint8_t>((u >> (i * 8)) & 0xFF));
    }
}

bool read_u8(const std::vector<uint8_t>& raw, size_t& pos, uint8_t& out) {
    if (pos + 1 > raw.size()) return false;
    out = raw[pos++];
    return true;
}

bool read_u16_be(const std::vector<uint8_t>& raw, size_t& pos, uint16_t& out) {
    if (pos + 2 > raw.size()) return false;
    out = (static_cast<uint16_t>(raw[pos]) << 8) | raw[pos + 1];
    pos += 2;
    return true;
}

bool read_u32_be(const std::vector<uint8_t>& raw, size_t& pos, uint32_t& out) {
    if (pos + 4 > raw.size()) return false;
    out = (static_cast<uint32_t>(raw[pos]) << 24) |
          (static_cast<uint32_t>(raw[pos + 1]) << 16) |
          (static_cast<uint32_t>(raw[pos + 2]) << 8) |
          raw[pos + 3];
    pos += 4;
    return true;
}

bool read_i64_be(const std::vector<uint8_t>& raw, size_t& pos, int64_t& out) {
    if (pos + 8 > raw.size()) return false;
    uint64_t u = 0;
    for (int i = 0; i < 8; ++i) {
        u = (u << 8) | raw[pos++];
    }
    out = static_cast<int64_t>(u);
    return true;
}

std::array<uint8_t, 32> hash_sorted_uuids(std::vector<std::string> uuids) {
    std::sort(uuids.begin(), uuids.end());
    std::string joined;
    size_t total = 0;
    for (const auto& u : uuids) total += u.size() + 1;
    joined.reserve(total);
    for (size_t i = 0; i < uuids.size(); ++i) {
        if (i > 0) joined.push_back('\n');
        joined.append(uuids[i]);
    }
    return sha256_str(joined);
}

}  // namespace

std::array<uint8_t, SCAN_RESP_PAYLOAD_BYTES> encode_scan_response(const ScanResponseData& data) {
    std::array<uint8_t, SCAN_RESP_PAYLOAD_BYTES> out{};
    out[0] = static_cast<uint8_t>((data.protocol_version << 4) | (static_cast<uint8_t>(data.willingness) & 0x03));
    if (data.gatt_only) out[0] |= 0x04;
    std::memcpy(out.data() + 1, data.peer_id.data(), PEER_ID_BYTES);
    std::memcpy(out.data() + 5, data.state_digest.data(), STATE_DIGEST_BYTES);
    return out;
}

std::optional<ScanResponseData> decode_scan_response(const uint8_t* data, size_t len) {
    if (len < SCAN_RESP_PAYLOAD_BYTES) {
        return std::nullopt;
    }
    uint8_t ver = (data[0] >> 4) & 0x0F;
    if (ver != PROTOCOL_VERSION) {
        return std::nullopt;
    }
    ScanResponseData res;
    res.protocol_version = ver;
    res.gatt_only = (data[0] & 0x04) != 0;
    res.willingness = static_cast<RelayWillingness>(data[0] & 0x03);
    std::memcpy(res.peer_id.data(), data + 1, PEER_ID_BYTES);
    std::memcpy(res.state_digest.data(), data + 5, STATE_DIGEST_BYTES);
    return res;
}

bool should_initiate(const PeerId& local_peer_id, const PeerId& remote_peer_id,
                     bool local_gatt_only, bool remote_gatt_only) {
    if (local_peer_id == remote_peer_id) {
        return false;
    }
    if (local_gatt_only != remote_gatt_only) return local_gatt_only;
    bool local_is_higher = local_peer_id > remote_peer_id;
    const PeerId& min_id = local_is_higher ? remote_peer_id : local_peer_id;
    const PeerId& max_id = local_is_higher ? local_peer_id : remote_peer_id;

    uint8_t concat[PEER_ID_BYTES * 2];
    std::memcpy(concat, min_id.data(), PEER_ID_BYTES);
    std::memcpy(concat + PEER_ID_BYTES, max_id.data(), PEER_ID_BYTES);

    auto h = sha256(concat, sizeof(concat));
    bool higher_initiates = (h[0] & 0x01) == 1;
    return higher_initiates ? local_is_higher : !local_is_higher;
}

StateDigest compute_state_digest(std::vector<std::string> uuids) {
    auto h = hash_sorted_uuids(std::move(uuids));
    StateDigest d{};
    std::memcpy(d.data(), h.data(), STATE_DIGEST_BYTES);
    return d;
}

ChannelDigest compute_channel_digest(std::vector<std::string> uuids) {
    auto h = hash_sorted_uuids(std::move(uuids));
    ChannelDigest d{};
    std::memcpy(d.data(), h.data(), CHANNEL_DIGEST_BYTES);
    return d;
}

uint8_t bucket_index_for_uuid(const std::string& uuid) {
    auto h = sha256_str(uuid);
    return static_cast<uint8_t>((h[0] >> 4) & 0x0F);
}

std::array<uint32_t, BUCKET_COUNT> compute_bucket_hashes(const std::vector<std::string>& uuids) {
    std::array<std::vector<std::string>, BUCKET_COUNT> buckets;
    for (const auto& u : uuids) {
        buckets[bucket_index_for_uuid(u)].push_back(u);
    }

    std::array<uint32_t, BUCKET_COUNT> hashes{};
    for (size_t b = 0; b < BUCKET_COUNT; ++b) {
        auto h = hash_sorted_uuids(std::move(buckets[b]));
        hashes[b] = (static_cast<uint32_t>(h[0]) << 24) |
                    (static_cast<uint32_t>(h[1]) << 16) |
                    (static_cast<uint32_t>(h[2]) << 8) |
                    static_cast<uint32_t>(h[3]);
    }
    return hashes;
}

std::vector<uint8_t> encode_envelope(const Envelope& env) {
    std::vector<uint8_t> out;
    out.reserve(env.wire_size());
    out.push_back(env.protocol_version);
    out.push_back(env.flags);
    out.insert(out.end(), env.channel_id.begin(), env.channel_id.end());
    out.push_back(static_cast<uint8_t>(env.uuid.size()));
    out.insert(out.end(), env.uuid.begin(), env.uuid.end());
    write_i64_be(out, env.created_at_ms);
    write_u32_be(out, static_cast<uint32_t>(env.ttl_sec));
    out.push_back(env.max_hops);
    out.push_back(env.hop_count);
    write_u32_be(out, static_cast<uint32_t>(env.payload_bytes.size()));
    out.insert(out.end(), env.payload_bytes.begin(), env.payload_bytes.end());
    return out;
}

std::optional<Envelope> decode_envelope(const std::vector<uint8_t>& raw) {
    size_t pos = 0;
    Envelope env;
    if (!read_u8(raw, pos, env.protocol_version)) return std::nullopt;
    if (env.protocol_version != PROTOCOL_VERSION) return std::nullopt;
    if (!read_u8(raw, pos, env.flags)) return std::nullopt;
    if (pos + CHANNEL_ID_BYTES > raw.size()) return std::nullopt;
    std::memcpy(env.channel_id.data(), raw.data() + pos, CHANNEL_ID_BYTES);
    pos += CHANNEL_ID_BYTES;

    uint8_t uuid_len = 0;
    if (!read_u8(raw, pos, uuid_len)) return std::nullopt;
    if (uuid_len == 0 || uuid_len > MAX_UUID_LEN || pos + uuid_len > raw.size()) return std::nullopt;
    env.uuid.assign(reinterpret_cast<const char*>(raw.data() + pos), uuid_len);
    pos += uuid_len;

    if (!read_i64_be(raw, pos, env.created_at_ms)) return std::nullopt;
    uint32_t ttl_u = 0;
    if (!read_u32_be(raw, pos, ttl_u)) return std::nullopt;
    env.ttl_sec = static_cast<int32_t>(ttl_u);
    if (env.ttl_sec < 0) return std::nullopt;

    if (!read_u8(raw, pos, env.max_hops)) return std::nullopt;
    if (!read_u8(raw, pos, env.hop_count)) return std::nullopt;

    uint32_t payload_len = 0;
    if (!read_u32_be(raw, pos, payload_len)) return std::nullopt;
    if (payload_len > MAX_ENVELOPE_PAYLOAD_BYTES || pos + payload_len != raw.size()) {
        return std::nullopt;
    }

    env.payload_bytes.assign(raw.begin() + static_cast<ptrdiff_t>(pos), raw.end());
    return env;
}

std::vector<uint8_t> encode_manifest(const Manifest& manifest) {
    std::vector<uint8_t> out;
    write_u16_be(out, static_cast<uint16_t>(manifest.channels.size()));
    for (const auto& ch : manifest.channels) {
        out.insert(out.end(), ch.channel_id.begin(), ch.channel_id.end());
        uint8_t flags = (ch.is_subscribed ? 0x01 : 0x00) | (ch.is_bucketed ? 0x02 : 0x00);
        out.push_back(flags);
        out.push_back(ch.min_hops_to_subscriber);
        out.push_back(ch.encounter_score);
        out.insert(out.end(), ch.channel_digest.begin(), ch.channel_digest.end());
        if (!ch.is_bucketed) {
            write_u32_be(out, static_cast<uint32_t>(ch.uuids.size()));
            for (const auto& u : ch.uuids) {
                out.push_back(static_cast<uint8_t>(u.size()));
                out.insert(out.end(), u.begin(), u.end());
            }
        } else {
            for (uint32_t bh : ch.bucket_hashes) {
                write_u32_be(out, bh);
            }
        }
    }
    return out;
}

std::optional<Manifest> decode_manifest(const std::vector<uint8_t>& raw) {
    size_t pos = 0;
    uint16_t count = 0;
    if (!read_u16_be(raw, pos, count)) return std::nullopt;

    Manifest m;
    m.channels.reserve(count);
    for (uint16_t i = 0; i < count; ++i) {
        ManifestChannel ch;
        if (pos + CHANNEL_ID_BYTES > raw.size()) return std::nullopt;
        std::memcpy(ch.channel_id.data(), raw.data() + pos, CHANNEL_ID_BYTES);
        pos += CHANNEL_ID_BYTES;

        uint8_t flags = 0;
        if (!read_u8(raw, pos, flags)) return std::nullopt;
        ch.is_subscribed = (flags & 0x01) != 0;
        ch.is_bucketed = (flags & 0x02) != 0;

        if (!read_u8(raw, pos, ch.min_hops_to_subscriber)) return std::nullopt;
        if (!read_u8(raw, pos, ch.encounter_score)) return std::nullopt;

        if (pos + CHANNEL_DIGEST_BYTES > raw.size()) return std::nullopt;
        std::memcpy(ch.channel_digest.data(), raw.data() + pos, CHANNEL_DIGEST_BYTES);
        pos += CHANNEL_DIGEST_BYTES;

        if (!ch.is_bucketed) {
            uint32_t uuid_count = 0;
            if (!read_u32_be(raw, pos, uuid_count)) return std::nullopt;
            if (uuid_count > 10000) return std::nullopt;
            ch.uuids.reserve(uuid_count);
            for (uint32_t j = 0; j < uuid_count; ++j) {
                uint8_t ulen = 0;
                if (!read_u8(raw, pos, ulen)) return std::nullopt;
                if (ulen == 0 || ulen > MAX_UUID_LEN || pos + ulen > raw.size()) return std::nullopt;
                ch.uuids.emplace_back(reinterpret_cast<const char*>(raw.data() + pos), ulen);
                pos += ulen;
            }
        } else {
            for (size_t b = 0; b < BUCKET_COUNT; ++b) {
                if (!read_u32_be(raw, pos, ch.bucket_hashes[b])) return std::nullopt;
            }
        }
        m.channels.push_back(std::move(ch));
    }

    if (pos != raw.size()) return std::nullopt;
    return m;
}

std::vector<uint8_t> encode_bucket_req(const std::vector<BucketReqEntry>& reqs) {
    std::vector<uint8_t> out;
    out.reserve(2 + reqs.size() * (CHANNEL_ID_BYTES + 2));
    write_u16_be(out, static_cast<uint16_t>(reqs.size()));
    for (const auto& r : reqs) {
        out.insert(out.end(), r.channel_id.begin(), r.channel_id.end());
        write_u16_be(out, r.bucket_bitmask);
    }
    return out;
}

std::optional<std::vector<BucketReqEntry>> decode_bucket_req(const std::vector<uint8_t>& raw) {
    size_t pos = 0;
    uint16_t count = 0;
    if (!read_u16_be(raw, pos, count)) return std::nullopt;

    std::vector<BucketReqEntry> reqs;
    reqs.reserve(count);
    for (uint16_t i = 0; i < count; ++i) {
        BucketReqEntry e;
        if (pos + CHANNEL_ID_BYTES > raw.size()) return std::nullopt;
        std::memcpy(e.channel_id.data(), raw.data() + pos, CHANNEL_ID_BYTES);
        pos += CHANNEL_ID_BYTES;
        if (!read_u16_be(raw, pos, e.bucket_bitmask)) return std::nullopt;
        reqs.push_back(e);
    }
    if (pos != raw.size()) return std::nullopt;
    return reqs;
}

std::vector<uint8_t> encode_bucket_uuids(const std::vector<BucketUuidsEntry>& entries) {
    std::vector<uint8_t> out;
    write_u16_be(out, static_cast<uint16_t>(entries.size()));
    for (const auto& e : entries) {
        out.insert(out.end(), e.channel_id.begin(), e.channel_id.end());
        write_u32_be(out, static_cast<uint32_t>(e.uuids.size()));
        for (const auto& u : e.uuids) {
            out.push_back(static_cast<uint8_t>(u.size()));
            out.insert(out.end(), u.begin(), u.end());
        }
    }
    return out;
}

std::optional<std::vector<BucketUuidsEntry>> decode_bucket_uuids(const std::vector<uint8_t>& raw) {
    size_t pos = 0;
    uint16_t count = 0;
    if (!read_u16_be(raw, pos, count)) return std::nullopt;

    std::vector<BucketUuidsEntry> entries;
    entries.reserve(count);
    for (uint16_t i = 0; i < count; ++i) {
        BucketUuidsEntry e;
        if (pos + CHANNEL_ID_BYTES > raw.size()) return std::nullopt;
        std::memcpy(e.channel_id.data(), raw.data() + pos, CHANNEL_ID_BYTES);
        pos += CHANNEL_ID_BYTES;

        uint32_t uuid_count = 0;
        if (!read_u32_be(raw, pos, uuid_count)) return std::nullopt;
        if (uuid_count > 10000) return std::nullopt;
        e.uuids.reserve(uuid_count);
        for (uint32_t j = 0; j < uuid_count; ++j) {
            uint8_t ulen = 0;
            if (!read_u8(raw, pos, ulen)) return std::nullopt;
            if (ulen == 0 || ulen > MAX_UUID_LEN || pos + ulen > raw.size()) return std::nullopt;
            e.uuids.emplace_back(reinterpret_cast<const char*>(raw.data() + pos), ulen);
            pos += ulen;
        }
        entries.push_back(std::move(e));
    }
    if (pos != raw.size()) return std::nullopt;
    return entries;
}

std::vector<uint8_t> encode_want(const std::vector<std::string>& uuids) {
    std::vector<uint8_t> out;
    size_t total = 0;
    for (const auto& u : uuids) total += u.size() + 1;
    out.reserve(total);
    for (size_t i = 0; i < uuids.size(); ++i) {
        if (i > 0) out.push_back('\n');
        out.insert(out.end(), uuids[i].begin(), uuids[i].end());
    }
    return out;
}

std::vector<std::string> decode_want(const std::vector<uint8_t>& raw) {
    std::vector<std::string> uuids;
    if (raw.empty()) return uuids;
    size_t start = 0;
    for (size_t i = 0; i <= raw.size(); ++i) {
        if (i == raw.size() || raw[i] == '\n') {
            if (i > start) {
                uuids.emplace_back(reinterpret_cast<const char*>(raw.data() + start), i - start);
            }
            start = i + 1;
        }
    }
    return uuids;
}

}  // namespace hawknet
