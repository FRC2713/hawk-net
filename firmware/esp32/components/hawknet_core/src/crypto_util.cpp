#include "hawknet/crypto_util.hpp"

#include <zlib.h>

#include <algorithm>
#include <cstring>

namespace hawknet {

namespace {

constexpr uint32_t SHA256_K[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
};

inline uint32_t rotr(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32 - n));
}

void sha256_transform(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = (static_cast<uint32_t>(block[i * 4]) << 24) |
               (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
               (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
               (static_cast<uint32_t>(block[i * 4 + 3]));
    }
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint32_t e = state[4], f = state[5], g = state[6], h = state[7];

    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t temp1 = h + S1 + ch + SHA256_K[i] + w[i];
        uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t temp2 = S0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
    state[5] += f;
    state[6] += g;
    state[7] += h;
}

}  // namespace

std::array<uint8_t, 32> sha256(const uint8_t* data, size_t len) {
    uint32_t state[8] = {
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    };

    uint8_t block[64];
    size_t offset = 0;
    while (len - offset >= 64) {
        sha256_transform(state, data + offset);
        offset += 64;
    }

    size_t rem = len - offset;
    if (rem > 0) {
        std::memcpy(block, data + offset, rem);
    }
    block[rem++] = 0x80;

    if (rem > 56) {
        std::memset(block + rem, 0, 64 - rem);
        sha256_transform(state, block);
        rem = 0;
    }
    std::memset(block + rem, 0, 56 - rem);

    uint64_t bit_len = static_cast<uint64_t>(len) * 8ULL;
    for (int i = 0; i < 8; ++i) {
        block[56 + i] = static_cast<uint8_t>((bit_len >> (56 - i * 8)) & 0xFF);
    }
    sha256_transform(state, block);

    std::array<uint8_t, 32> out{};
    for (int i = 0; i < 8; ++i) {
        out[i * 4] = static_cast<uint8_t>((state[i] >> 24) & 0xFF);
        out[i * 4 + 1] = static_cast<uint8_t>((state[i] >> 16) & 0xFF);
        out[i * 4 + 2] = static_cast<uint8_t>((state[i] >> 8) & 0xFF);
        out[i * 4 + 3] = static_cast<uint8_t>(state[i] & 0xFF);
    }
    return out;
}

std::array<uint8_t, 32> sha256(const std::vector<uint8_t>& data) {
    return sha256(data.data(), data.size());
}

std::array<uint8_t, 32> sha256_str(const std::string& s) {
    return sha256(reinterpret_cast<const uint8_t*>(s.data()), s.size());
}

uint32_t crc32_ieee(const uint8_t* data, size_t len) {
    return static_cast<uint32_t>(::crc32(0L, data, static_cast<uInt>(len)));
}

std::vector<uint8_t> gzip_stored_wrap(const uint8_t* data, size_t len) {
    constexpr size_t MAX_BLOCK = 65535;
    size_t num_blocks = (len == 0) ? 1 : ((len + MAX_BLOCK - 1) / MAX_BLOCK);
    std::vector<uint8_t> out;
    out.reserve(10 + len + num_blocks * 5 + 8);

    // RFC 1952 10-byte gzip header
    const uint8_t hdr[10] = {0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff};
    out.insert(out.end(), hdr, hdr + 10);

    size_t pos = 0;
    for (size_t b = 0; b < num_blocks; ++b) {
        bool is_final = (b + 1 == num_blocks);
        uint16_t chunk = static_cast<uint16_t>(std::min(MAX_BLOCK, len - pos));
        uint16_t nchunk = static_cast<uint16_t>(~chunk);

        out.push_back(is_final ? 0x01 : 0x00);  // BFINAL | BTYPE=00 (stored)
        out.push_back(static_cast<uint8_t>(chunk & 0xFF));
        out.push_back(static_cast<uint8_t>((chunk >> 8) & 0xFF));
        out.push_back(static_cast<uint8_t>(nchunk & 0xFF));
        out.push_back(static_cast<uint8_t>((nchunk >> 8) & 0xFF));
        if (chunk > 0) {
            out.insert(out.end(), data + pos, data + pos + chunk);
            pos += chunk;
        }
    }

    // RFC 1952 8-byte trailer: CRC32 (LE) + ISIZE (LE)
    uint32_t crc = crc32_ieee(data, len);
    uint32_t isize = static_cast<uint32_t>(len & 0xFFFFFFFFULL);
    for (int i = 0; i < 4; ++i) {
        out.push_back(static_cast<uint8_t>((crc >> (i * 8)) & 0xFF));
    }
    for (int i = 0; i < 4; ++i) {
        out.push_back(static_cast<uint8_t>((isize >> (i * 8)) & 0xFF));
    }
    return out;
}

bool gzip_deflate(const uint8_t* data, size_t len, std::vector<uint8_t>& out) {
    z_stream zs{};
    if (deflateInit2(&zs, Z_DEFAULT_COMPRESSION, Z_DEFLATED, 16 + MAX_WBITS, 8, Z_DEFAULT_STRATEGY) != Z_OK) {
        return false;
    }

    uLong bound = deflateBound(&zs, static_cast<uLong>(len)) + 32;
    out.resize(bound);

    zs.next_in = const_cast<Bytef*>(reinterpret_cast<const Bytef*>(data));
    zs.avail_in = static_cast<uInt>(len);
    zs.next_out = reinterpret_cast<Bytef*>(out.data());
    zs.avail_out = static_cast<uInt>(out.size());

    int rc = deflate(&zs, Z_FINISH);
    size_t produced = zs.total_out;
    deflateEnd(&zs);

    if (rc != Z_STREAM_END) {
        out.clear();
        return false;
    }
    out.resize(produced);
    return true;
}

bool encode_compressed_body(
    const std::vector<uint8_t>& raw,
    std::vector<uint8_t>& out_body,
    bool use_stored_blocks) {
    std::vector<uint8_t> gz;
    if (use_stored_blocks) {
        gz = gzip_stored_wrap(raw.data(), raw.size());
    } else {
        if (!gzip_deflate(raw.data(), raw.size(), gz)) {
            return false;
        }
    }

    uint32_t crc = crc32_ieee(raw.data(), raw.size());
    out_body.clear();
    out_body.reserve(4 + gz.size());
    out_body.push_back(static_cast<uint8_t>((crc >> 24) & 0xFF));
    out_body.push_back(static_cast<uint8_t>((crc >> 16) & 0xFF));
    out_body.push_back(static_cast<uint8_t>((crc >> 8) & 0xFF));
    out_body.push_back(static_cast<uint8_t>(crc & 0xFF));
    out_body.insert(out_body.end(), gz.begin(), gz.end());
    return true;
}

bool decode_compressed_body(
    const std::vector<uint8_t>& body,
    std::vector<uint8_t>& out_raw,
    size_t max_out_bytes) {
    if (body.size() < 4) {
        return false;
    }

    uint32_t expected_crc =
        (static_cast<uint32_t>(body[0]) << 24) |
        (static_cast<uint32_t>(body[1]) << 16) |
        (static_cast<uint32_t>(body[2]) << 8) |
        static_cast<uint32_t>(body[3]);

    z_stream zs{};
    if (inflateInit2(&zs, 16 + MAX_WBITS) != Z_OK) {
        return false;
    }

    zs.next_in = const_cast<Bytef*>(reinterpret_cast<const Bytef*>(body.data() + 4));
    zs.avail_in = static_cast<uInt>(body.size() - 4);

    out_raw.clear();
    uint8_t buf[2048];
    int rc = Z_OK;
    while (rc == Z_OK) {
        zs.next_out = buf;
        zs.avail_out = sizeof(buf);
        rc = inflate(&zs, Z_NO_FLUSH);
        if (rc != Z_OK && rc != Z_STREAM_END) {
            inflateEnd(&zs);
            out_raw.clear();
            return false;
        }
        size_t got = sizeof(buf) - zs.avail_out;
        if (out_raw.size() + got > max_out_bytes) {
            inflateEnd(&zs);
            out_raw.clear();
            return false;
        }
        out_raw.insert(out_raw.end(), buf, buf + got);
    }

    inflateEnd(&zs);
    if (rc != Z_STREAM_END) {
        out_raw.clear();
        return false;
    }

    uint32_t actual_crc = crc32_ieee(out_raw.data(), out_raw.size());
    if (actual_crc != expected_crc) {
        out_raw.clear();
        return false;
    }
    return true;
}

std::string to_hex(const uint8_t* data, size_t len) {
    static constexpr char HEX[] = "0123456789abcdef";
    std::string s;
    s.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        s.push_back(HEX[(data[i] >> 4) & 0x0F]);
        s.push_back(HEX[data[i] & 0x0F]);
    }
    return s;
}

}  // namespace hawknet
