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

// Compresses raw bytes as RFC 1952 gzip using zlib deflate.
bool gzip_deflate(const uint8_t* data, size_t len, std::vector<uint8_t>& out);

// Message bodies (PROTOCOL.md Section 3). RECORD is raw because AES-256-GCM ciphertext is
// incompressible; every other message with a body is gzipped.

// Encodes 4B big-endian CRC32(raw) || gzip(raw).
bool encode_compressed_body(const std::vector<uint8_t>& raw, std::vector<uint8_t>& out_body);

// Encodes 4B big-endian CRC32(raw) || raw, for RECORD.
std::vector<uint8_t> encode_raw_body(const std::vector<uint8_t>& raw);

// Decodes a RECORD body. Returns false on truncation or CRC32 mismatch.
bool decode_raw_body(const std::vector<uint8_t>& body, std::vector<uint8_t>& out_raw);

// Decodes a gzipped body: verifies 4B BE CRC32 and gunzips up to max_out_bytes.
bool decode_compressed_body(
    const std::vector<uint8_t>& body,
    std::vector<uint8_t>& out_raw,
    size_t max_out_bytes);

std::string to_hex(const uint8_t* data, size_t len);

}  // namespace hawknet
