#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace hawknet {

std::array<uint8_t, 32> sha256(const uint8_t* data, size_t len);
std::array<uint8_t, 32> sha256(const std::vector<uint8_t>& data);
std::array<uint8_t, 32> sha256_str(const std::string& s);

uint32_t crc32_ieee(const uint8_t* data, size_t len);

// Wraps raw bytes in a valid RFC 1952 gzip stream using uncompressed stored deflate blocks.
// Ideal for incompressible AES-256-GCM RECORD payloads (zero LZ77 RAM/CPU overhead).
std::vector<uint8_t> gzip_stored_wrap(const uint8_t* data, size_t len);

// Compresses raw bytes as RFC 1952 gzip using zlib deflate.
bool gzip_deflate(const uint8_t* data, size_t len, std::vector<uint8_t>& out);

// Encodes HawkNet message body: 4B big-endian CRC32(raw) || gzip(raw).
// When use_stored_blocks is true, uses uncompressed gzip stored blocks.
bool encode_compressed_body(
    const std::vector<uint8_t>& raw,
    std::vector<uint8_t>& out_body,
    bool use_stored_blocks = false);

// Decodes HawkNet message body: verifies 4B BE CRC32 and gunzips up to max_out_bytes.
bool decode_compressed_body(
    const std::vector<uint8_t>& body,
    std::vector<uint8_t>& out_raw,
    size_t max_out_bytes);

std::string to_hex(const uint8_t* data, size_t len);

}  // namespace hawknet
