#include "CWire.h"
#include <CommonCrypto/CommonKeyDerivation.h>
#include <zlib.h>

int hn_codec(const uint8_t *input, size_t count, uint8_t *out, size_t capacity, int gzip, int encode) {
    z_stream s = {0};
    int bits = gzip ? 31 : -15;
    int rc = encode ? deflateInit2(&s, Z_DEFAULT_COMPRESSION, Z_DEFLATED, bits, 8, Z_DEFAULT_STRATEGY)
                    : inflateInit2(&s, bits);
    if (rc != Z_OK) return -1;
    s.next_in = (Bytef *)input;
    s.avail_in = (uInt)count;
    s.next_out = out;
    s.avail_out = (uInt)capacity;
    rc = encode ? deflate(&s, Z_FINISH) : inflate(&s, Z_FINISH);
    int result = rc == Z_STREAM_END && !s.avail_in ? (int)s.total_out : -1;
    if (encode) deflateEnd(&s);
    else inflateEnd(&s);
    return result;
}

uint32_t hn_crc(const uint8_t *input, size_t count) { return (uint32_t)crc32(0, input, (uInt)count); }

int hn_derive(const uint8_t *input, size_t count, uint8_t *out) {
    static const uint8_t salt[] = "hawknet-v1-channel-key-derivation";
    return CCKeyDerivationPBKDF(kCCPBKDF2, (const char *)input, count, salt, sizeof(salt)-1,
                               kCCPRFHmacAlgSHA256, 600000, out, 32);
}
