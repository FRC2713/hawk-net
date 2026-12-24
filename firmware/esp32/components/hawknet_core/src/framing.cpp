#include "hawknet/framing.hpp"

#include <algorithm>

namespace hawknet {

size_t att_payload_for_mtu(uint16_t mtu) {
    int raw = static_cast<int>(mtu) - 3;
    if (raw < 20) raw = 20;
    if (raw > 512) raw = 512;
    return static_cast<size_t>(raw);
}

size_t max_chunk_for_mtu(uint16_t mtu) {
    size_t att = att_payload_for_mtu(mtu);
    return (att > FRAME_HEADER_BYTES + 12) ? (att - FRAME_HEADER_BYTES) : 12;
}

std::vector<std::vector<uint8_t>> chunk_message(
    FrameType frame_type,
    uint16_t transfer_id,
    const std::vector<uint8_t>& body,
    uint16_t mtu) {
    size_t max_chunk = max_chunk_for_mtu(mtu);
    uint16_t total_chunks = body.empty()
        ? 1
        : static_cast<uint16_t>((body.size() + max_chunk - 1) / max_chunk);

    std::vector<std::vector<uint8_t>> frames;
    frames.reserve(total_chunks);

    for (uint16_t idx = 0; idx < total_chunks; ++idx) {
        size_t offset = static_cast<size_t>(idx) * max_chunk;
        size_t chunk_len = body.empty() ? 0 : std::min(max_chunk, body.size() - offset);

        std::vector<uint8_t> frame;
        frame.reserve(FRAME_HEADER_BYTES + chunk_len);
        frame.push_back(PROTOCOL_VERSION);
        frame.push_back(static_cast<uint8_t>(frame_type));
        frame.push_back(static_cast<uint8_t>((transfer_id >> 8) & 0xFF));
        frame.push_back(static_cast<uint8_t>(transfer_id & 0xFF));
        frame.push_back(static_cast<uint8_t>((idx >> 8) & 0xFF));
        frame.push_back(static_cast<uint8_t>(idx & 0xFF));
        frame.push_back(static_cast<uint8_t>((total_chunks >> 8) & 0xFF));
        frame.push_back(static_cast<uint8_t>(total_chunks & 0xFF));
        if (chunk_len > 0) {
            frame.insert(frame.end(), body.begin() + static_cast<ptrdiff_t>(offset),
                         body.begin() + static_cast<ptrdiff_t>(offset + chunk_len));
        }
        frames.push_back(std::move(frame));
    }

    return frames;
}

std::optional<CompleteMessage> FrameReassembler::feed(const uint8_t* data, size_t len) {
    if (len < FRAME_HEADER_BYTES) {
        return std::nullopt;
    }

    uint8_t version = data[0];
    if (version != PROTOCOL_VERSION) {
        return std::nullopt;
    }

    uint8_t ft_raw = data[1];
    if (ft_raw < static_cast<uint8_t>(FrameType::MANIFEST) ||
        ft_raw > static_cast<uint8_t>(FrameType::BUCKET_UUIDS)) {
        return std::nullopt;
    }
    FrameType ft = static_cast<FrameType>(ft_raw);

    uint16_t transfer_id = (static_cast<uint16_t>(data[2]) << 8) | data[3];
    uint16_t chunk_idx = (static_cast<uint16_t>(data[4]) << 8) | data[5];
    uint16_t total_chunks = (static_cast<uint16_t>(data[6]) << 8) | data[7];

    if (total_chunks == 0 || total_chunks > MAX_CHUNKS_PER_TRANSFER || chunk_idx >= total_chunks) {
        return std::nullopt;
    }

    size_t payload_len = len - FRAME_HEADER_BYTES;
    if (total_chunks == 1) {
        CompleteMessage msg;
        msg.frame_type = ft;
        msg.transfer_id = transfer_id;
        msg.body.assign(data + FRAME_HEADER_BYTES, data + len);
        return msg;
    }

    auto it = pending_.find(transfer_id);
    if (it == pending_.end()) {
        // Cap concurrent in-flight transfers to avoid unbounded memory growth.
        if (pending_.size() >= 8) {
            pending_.erase(pending_.begin());
        }
        PendingTransfer pt;
        pt.frame_type = ft;
        pt.total_chunks = total_chunks;
        pt.seen.assign(total_chunks, false);
        pt.chunks.resize(total_chunks);
        it = pending_.emplace(transfer_id, std::move(pt)).first;
    }

    PendingTransfer& pt = it->second;
    if (pt.total_chunks != total_chunks || pt.frame_type != ft) {
        pending_.erase(it);
        return std::nullopt;
    }

    if (!pt.seen[chunk_idx]) {
        if (pt.total_bytes + payload_len > MAX_DECOMPRESSED_BYTES + 1024) {
            pending_.erase(it);
            return std::nullopt;
        }
        pt.seen[chunk_idx] = true;
        pt.chunks[chunk_idx].assign(data + FRAME_HEADER_BYTES, data + len);
        pt.total_bytes += payload_len;
        pt.received_chunks++;
    }

    if (pt.received_chunks < pt.total_chunks) {
        return std::nullopt;
    }

    CompleteMessage msg;
    msg.frame_type = pt.frame_type;
    msg.transfer_id = transfer_id;
    msg.body.reserve(pt.total_bytes);
    for (const auto& c : pt.chunks) {
        msg.body.insert(msg.body.end(), c.begin(), c.end());
    }
    pending_.erase(it);
    return msg;
}

void FrameReassembler::reset() {
    pending_.clear();
}

}  // namespace hawknet
