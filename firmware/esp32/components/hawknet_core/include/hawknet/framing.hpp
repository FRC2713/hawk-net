#pragma once

#include "hawknet/types.hpp"

#include <cstdint>
#include <map>
#include <optional>
#include <vector>

namespace hawknet {

struct CompleteMessage {
    FrameType frame_type;
    uint16_t transfer_id;
    std::vector<uint8_t> body;
};

size_t att_payload_for_mtu(uint16_t mtu);
size_t max_chunk_for_mtu(uint16_t mtu);

// Splits a message body into 8-byte header + chunkPayload BLE frames.
std::vector<std::vector<uint8_t>> chunk_message(
    FrameType frame_type,
    uint16_t transfer_id,
    const std::vector<uint8_t>& body,
    uint16_t mtu);

class FrameReassembler {
public:
    // Feeds one raw BLE GATT frame. Returns a complete message when all chunks arrive.
    std::optional<CompleteMessage> feed(const uint8_t* data, size_t len);
    void reset();

private:
    struct PendingTransfer {
        FrameType frame_type;
        uint16_t total_chunks = 0;
        uint16_t received_chunks = 0;
        size_t total_bytes = 0;
        std::vector<bool> seen;
        std::vector<std::vector<uint8_t>> chunks;
    };

    std::map<uint16_t, PendingTransfer> pending_;
};

}  // namespace hawknet
