#include <stdint.h>
#include <stddef.h>
int hn_codec(const uint8_t *input, size_t count, uint8_t *out, size_t capacity, int gzip, int encode);
uint32_t hn_crc(const uint8_t *input, size_t count);
int hn_derive(const uint8_t *input, size_t count, uint8_t *out);
