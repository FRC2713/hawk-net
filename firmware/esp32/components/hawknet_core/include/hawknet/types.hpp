#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace hawknet {

constexpr uint8_t PROTOCOL_VERSION = 1;

// Canonical 128-bit UUIDs (standard string form, big-endian)
constexpr const char* SERVICE_UUID_STR = "27130001-7268-7220-7363-6f7574696e67";
constexpr const char* RX_CHAR_UUID_STR = "27130002-7268-7220-7363-6f7574696e67";
constexpr const char* TX_CHAR_UUID_STR = "27130003-7268-7220-7363-6f7574696e67";

// Little-endian 16-byte UUID arrays for NimBLE / BLE advertising
constexpr std::array<uint8_t, 16> SERVICE_UUID_LE = {
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x01, 0x00, 0x13, 0x27,
};
constexpr std::array<uint8_t, 16> RX_CHAR_UUID_LE = {
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x02, 0x00, 0x13, 0x27,
};
constexpr std::array<uint8_t, 16> TX_CHAR_UUID_LE = {
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x03, 0x00, 0x13, 0x27,
};

constexpr size_t PEER_ID_BYTES = 4;
constexpr size_t STATE_DIGEST_BYTES = 7;
constexpr size_t CHANNEL_ID_BYTES = 8;
constexpr size_t CHANNEL_DIGEST_BYTES = 8;
constexpr size_t SCAN_RESP_PAYLOAD_BYTES = 12;
constexpr size_t FRAME_HEADER_BYTES = 8;
constexpr size_t MANIFEST_INLINE_THRESHOLD = 32;
constexpr size_t BUCKET_COUNT = 16;

constexpr uint16_t REQUESTED_MTU = 517;
constexpr uint16_t DEFAULT_MTU = 23;

constexpr size_t MIN_ENVELOPE_PAYLOAD_BYTES = 28;
constexpr size_t MAX_ENVELOPE_PAYLOAD_BYTES = 33792;
constexpr size_t MAX_DECOMPRESSED_BYTES = MAX_ENVELOPE_PAYLOAD_BYTES * 4;  // 135,168 B
constexpr size_t MAX_UUID_LEN = 64;
constexpr uint16_t MAX_CHUNKS_PER_TRANSFER = 11350;

using PeerId = std::array<uint8_t, PEER_ID_BYTES>;
using StateDigest = std::array<uint8_t, STATE_DIGEST_BYTES>;
using ChannelId = std::array<uint8_t, CHANNEL_ID_BYTES>;
using ChannelDigest = std::array<uint8_t, CHANNEL_DIGEST_BYTES>;

enum class RelayWillingness : uint8_t {
    MINIMAL = 0,
    NORMAL = 1,
    PREFERRED = 2,
    BACKBONE = 3,
};

enum class FrameType : uint8_t {
    MANIFEST = 0x01,
    WANT = 0x02,
    RECORD = 0x03,
    SYNC_DONE = 0x04,
    BUCKET_REQ = 0x05,
    BUCKET_UUIDS = 0x06,
};

enum class RadioMode : uint8_t {
    ACTIVE = 0,
    QUIET = 1,
    IDLE = 2,
};

struct RelayBufferConfig {
    // Tuned for ESP32-S3 with 8 MB PSRAM acting as a BACKBONE Relay Peer.
    size_t max_total_bytes = 6 * 1024 * 1024;
    size_t max_per_channel_bytes = 1024 * 1024;
    uint32_t foreign_ttl_sec = 7200;
    uint8_t max_hops = 8;
    size_t max_foreign_pull_per_session = 64;
};

struct ScanResponseData {
    uint8_t protocol_version = PROTOCOL_VERSION;
    RelayWillingness willingness = RelayWillingness::BACKBONE;
    PeerId peer_id{};
    StateDigest state_digest{};
    bool gatt_only = false;
};

struct Envelope {
    uint8_t protocol_version = PROTOCOL_VERSION;
    uint8_t flags = 0;
    ChannelId channel_id{};
    std::string uuid;
    int64_t created_at_ms = 0;
    int32_t ttl_sec = 7200;
    uint8_t max_hops = 8;
    uint8_t hop_count = 0;
    std::vector<uint8_t> payload_bytes;

    size_t wire_size() const {
        return 1 + 1 + CHANNEL_ID_BYTES + 1 + uuid.size() + 8 + 4 + 1 + 1 + 4 + payload_bytes.size();
    }
};

struct ManifestChannel {
    ChannelId channel_id{};
    bool is_subscribed = false;
    bool is_bucketed = false;
    uint8_t min_hops_to_subscriber = 255;
    uint8_t encounter_score = 0;
    ChannelDigest channel_digest{};
    std::vector<std::string> uuids;                 // populated when !is_bucketed
    std::array<uint32_t, BUCKET_COUNT> bucket_hashes{};  // populated when is_bucketed
};

struct Manifest {
    std::vector<ManifestChannel> channels;
};

struct BucketReqEntry {
    ChannelId channel_id{};
    uint16_t bucket_bitmask = 0;
};

struct BucketUuidsEntry {
    ChannelId channel_id{};
    std::vector<std::string> uuids;
};

}  // namespace hawknet
