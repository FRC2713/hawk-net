#pragma once

#include "hawknet/types.hpp"

#include <array>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

namespace hawknet {

// Scan Response (12 bytes)
std::array<uint8_t, SCAN_RESP_PAYLOAD_BYTES> encode_scan_response(const ScanResponseData& data);
std::optional<ScanResponseData> decode_scan_response(const uint8_t* data, size_t len);

// Deterministic Pairwise-Hash tie-breaking (PROTOCOL.md Section 2)
bool should_initiate(const PeerId& local_peer_id, const PeerId& remote_peer_id,
                     bool local_gatt_only = false, bool remote_gatt_only = false);

// Digests and bucket hashing (PROTOCOL.md Sections 2 & 6)
StateDigest compute_state_digest(std::vector<std::string> uuids);
ChannelDigest compute_channel_digest(std::vector<std::string> uuids);
uint8_t bucket_index_for_uuid(const std::string& uuid);
std::array<uint32_t, BUCKET_COUNT> compute_bucket_hashes(const std::vector<std::string>& uuids);

// Binary codecs (uncompressed inner payloads)
std::vector<uint8_t> encode_envelope(const Envelope& env);
std::optional<Envelope> decode_envelope(const std::vector<uint8_t>& raw);

std::vector<uint8_t> encode_manifest(const Manifest& manifest);
std::optional<Manifest> decode_manifest(const std::vector<uint8_t>& raw);

std::vector<uint8_t> encode_bucket_req(const std::vector<BucketReqEntry>& reqs);
std::optional<std::vector<BucketReqEntry>> decode_bucket_req(const std::vector<uint8_t>& raw);

std::vector<uint8_t> encode_bucket_uuids(const std::vector<BucketUuidsEntry>& entries);
std::optional<std::vector<BucketUuidsEntry>> decode_bucket_uuids(const std::vector<uint8_t>& raw);

std::vector<uint8_t> encode_want(const std::vector<std::string>& uuids);
std::vector<std::string> decode_want(const std::vector<uint8_t>& raw);

}  // namespace hawknet
