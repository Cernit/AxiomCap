#include "ca_verifier.h"

#include <arpa/inet.h>
#include <cstdio>
#include <cstring>
#include <string>

#include "protocol.h"

namespace axiom {

namespace {

// --- Self-contained FIPS 180-4 SHA-256 ---

struct Sha256State {
  uint32_t h[8];
  uint64_t total_bits;
  uint8_t buf[64];
  size_t buf_len;
};

inline uint32_t rotr32(uint32_t x, unsigned n) {
  return (x >> n) | (x << (32u - n));
}

constexpr uint32_t kSha256K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
};

void sha256_init(Sha256State* s) {
  s->h[0] = 0x6a09e667u;
  s->h[1] = 0xbb67ae85u;
  s->h[2] = 0x3c6ef372u;
  s->h[3] = 0xa54ff53au;
  s->h[4] = 0x510e527fu;
  s->h[5] = 0x9b05688cu;
  s->h[6] = 0x1f83d9abu;
  s->h[7] = 0x5be0cd19u;
  s->total_bits = 0;
  s->buf_len = 0;
}

void sha256_compress(Sha256State* s, const uint8_t block[64]) {
  uint32_t w[64];
  for (int i = 0; i < 16; ++i) {
    w[i] = (static_cast<uint32_t>(block[i * 4]) << 24) |
           (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
           (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
           static_cast<uint32_t>(block[i * 4 + 3]);
  }
  for (int i = 16; i < 64; ++i) {
    uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
    uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
    w[i] = w[i - 16] + s0 + w[i - 7] + s1;
  }

  uint32_t a = s->h[0], b = s->h[1], c = s->h[2], d = s->h[3];
  uint32_t e = s->h[4], f = s->h[5], g = s->h[6], h = s->h[7];
  for (int i = 0; i < 64; ++i) {
    uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
    uint32_t ch = (e & f) ^ ((~e) & g);
    uint32_t t1 = h + S1 + ch + kSha256K[i] + w[i];
    uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
    uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
    uint32_t t2 = S0 + maj;
    h = g;
    g = f;
    f = e;
    e = d + t1;
    d = c;
    c = b;
    b = a;
    a = t1 + t2;
  }
  s->h[0] += a;
  s->h[1] += b;
  s->h[2] += c;
  s->h[3] += d;
  s->h[4] += e;
  s->h[5] += f;
  s->h[6] += g;
  s->h[7] += h;
}

void sha256_update(Sha256State* s, const uint8_t* data, size_t len) {
  if (len == 0 || data == nullptr) return;
  s->total_bits += static_cast<uint64_t>(len) * 8u;
  if (s->buf_len > 0) {
    size_t take = 64 - s->buf_len;
    if (take > len) take = len;
    std::memcpy(s->buf + s->buf_len, data, take);
    s->buf_len += take;
    data += take;
    len -= take;
    if (s->buf_len == 64) {
      sha256_compress(s, s->buf);
      s->buf_len = 0;
    }
  }
  while (len >= 64) {
    sha256_compress(s, data);
    data += 64;
    len -= 64;
  }
  if (len > 0) {
    std::memcpy(s->buf, data, len);
    s->buf_len = len;
  }
}

void sha256_final(Sha256State* s, uint8_t out[32]) {
  s->buf[s->buf_len++] = 0x80u;
  if (s->buf_len > 56) {
    std::memset(s->buf + s->buf_len, 0, 64 - s->buf_len);
    sha256_compress(s, s->buf);
    s->buf_len = 0;
  }
  std::memset(s->buf + s->buf_len, 0, 56 - s->buf_len);
  for (int i = 0; i < 8; ++i) {
    s->buf[56 + i] = static_cast<uint8_t>((s->total_bits >> ((7 - i) * 8)) & 0xFFu);
  }
  sha256_compress(s, s->buf);
  for (int i = 0; i < 8; ++i) {
    out[i * 4] = static_cast<uint8_t>((s->h[i] >> 24) & 0xFFu);
    out[i * 4 + 1] = static_cast<uint8_t>((s->h[i] >> 16) & 0xFFu);
    out[i * 4 + 2] = static_cast<uint8_t>((s->h[i] >> 8) & 0xFFu);
    out[i * 4 + 3] = static_cast<uint8_t>(s->h[i] & 0xFFu);
  }
}

struct HmacSha256State {
  Sha256State inner;
  uint8_t opad[64];
};

void hmac_sha256_init(HmacSha256State* ctx, const uint8_t* key, size_t key_len) {
  uint8_t kblock[64];
  std::memset(kblock, 0, sizeof(kblock));
  if (key_len > 64) {
    sha256(key, key_len, kblock);
  } else if (key_len > 0 && key != nullptr) {
    std::memcpy(kblock, key, key_len);
  }
  uint8_t ipad[64];
  for (size_t i = 0; i < 64; ++i) {
    ipad[i] = static_cast<uint8_t>(kblock[i] ^ 0x36u);
    ctx->opad[i] = static_cast<uint8_t>(kblock[i] ^ 0x5cu);
  }
  sha256_init(&ctx->inner);
  sha256_update(&ctx->inner, ipad, 64);
}

void hmac_sha256_update(HmacSha256State* ctx, const uint8_t* data, size_t len) {
  sha256_update(&ctx->inner, data, len);
}

void hmac_sha256_update_u8(HmacSha256State* ctx, uint8_t v) {
  hmac_sha256_update(ctx, &v, 1);
}

void hmac_sha256_update_u32_le(HmacSha256State* ctx, uint32_t v) {
  uint8_t b[4] = {
      static_cast<uint8_t>(v & 0xFFu),
      static_cast<uint8_t>((v >> 8) & 0xFFu),
      static_cast<uint8_t>((v >> 16) & 0xFFu),
      static_cast<uint8_t>((v >> 24) & 0xFFu),
  };
  hmac_sha256_update(ctx, b, 4);
}

void hmac_sha256_update_u64_le(HmacSha256State* ctx, uint64_t v) {
  uint8_t b[8] = {
      static_cast<uint8_t>(v & 0xFFu),
      static_cast<uint8_t>((v >> 8) & 0xFFu),
      static_cast<uint8_t>((v >> 16) & 0xFFu),
      static_cast<uint8_t>((v >> 24) & 0xFFu),
      static_cast<uint8_t>((v >> 32) & 0xFFu),
      static_cast<uint8_t>((v >> 40) & 0xFFu),
      static_cast<uint8_t>((v >> 48) & 0xFFu),
      static_cast<uint8_t>((v >> 56) & 0xFFu),
  };
  hmac_sha256_update(ctx, b, 8);
}

void hmac_sha256_final(HmacSha256State* ctx, uint8_t out[32]) {
  uint8_t inner_digest[32];
  sha256_final(&ctx->inner, inner_digest);
  Sha256State outer;
  sha256_init(&outer);
  sha256_update(&outer, ctx->opad, 64);
  sha256_update(&outer, inner_digest, 32);
  sha256_final(&outer, out);
}

// --- Lightweight ASN.1 DER X.509 parser ---

constexpr uint8_t kTagBoolean = 0x01;
constexpr uint8_t kTagInteger = 0x02;
constexpr uint8_t kTagBitString = 0x03;
constexpr uint8_t kTagOctetString = 0x04;
constexpr uint8_t kTagOid = 0x06;
constexpr uint8_t kTagUtcTime = 0x17;
constexpr uint8_t kTagGeneralizedTime = 0x18;
constexpr uint8_t kTagSequence = 0x30;
constexpr uint8_t kTagContext0Constructed = 0xA0;
constexpr uint8_t kTagContext1Primitive = 0x81;
constexpr uint8_t kTagContext2Primitive = 0x82;
constexpr uint8_t kTagContext7Primitive = 0x87;
constexpr uint8_t kTagContext3Constructed = 0xA3;

// OID 2.5.29.17 (subjectAltName)
constexpr uint8_t kOidSan[] = {0x55, 0x1D, 0x11};
// OID 1.3.6.1.3.4158.1 (AxiomShadowExt)
constexpr uint8_t kOidAxiomShadowExt[] = {0x2B, 0x06, 0x01, 0x03, 0xA0, 0x3E, 0x01};
// Domain-separation prefixes for HMAC-SHA256 transcripts (19 bytes including NUL).
constexpr char kTranscriptPrefix[19] = "axiomcap-shadow-v1";
constexpr char kTranscriptPrefixV2[19] = "axiomcap-shadow-v2";
constexpr size_t kShadowHeaderSize = 48;

struct DerSlice {
  const uint8_t* data = nullptr;
  size_t len = 0;

  bool empty() const { return len == 0; }
};

bool slice_equals(DerSlice a, const uint8_t* b, size_t b_len) {
  return a.len == b_len && (b_len == 0 || std::memcmp(a.data, b, b_len) == 0);
}

template <size_t N>
bool oid_equals(DerSlice oid, const uint8_t (&expected)[N]) {
  return slice_equals(oid, expected, N);
}

bool read_tlv(DerSlice* cursor, uint8_t* tag_out, DerSlice* value_out, DerSlice* raw_out = nullptr) {
  if (cursor->len < 2) return false;
  const uint8_t* start = cursor->data;
  uint8_t tag = start[0];
  if ((tag & 0x1F) == 0x1F) return false;

  uint8_t len_byte = start[1];
  size_t header_len = 2;
  size_t content_len = 0;

  if ((len_byte & 0x80) == 0) {
    content_len = len_byte;
  } else {
    size_t num_octets = len_byte & 0x7F;
    if (num_octets == 0 || num_octets > 4) return false;
    if (cursor->len < 2 + num_octets) return false;
    if (start[2] == 0x00) return false;
    for (size_t i = 0; i < num_octets; ++i) {
      content_len = (content_len << 8) | start[2 + i];
    }
    if (content_len < 128) return false;
    header_len = 2 + num_octets;
  }

  if (content_len > cursor->len - header_len) return false;

  *tag_out = tag;
  value_out->data = start + header_len;
  value_out->len = content_len;
  if (raw_out != nullptr) {
    raw_out->data = start;
    raw_out->len = header_len + content_len;
  }
  cursor->data += header_len + content_len;
  cursor->len -= header_len + content_len;
  return true;
}

bool read_expect(DerSlice* cursor, uint8_t expected_tag, DerSlice* value_out, DerSlice* raw_out = nullptr) {
  uint8_t tag = 0;
  if (!read_tlv(cursor, &tag, value_out, raw_out)) return false;
  return tag == expected_tag;
}

bool parse_digits(const uint8_t* p, size_t count, int* out) {
  int v = 0;
  for (size_t i = 0; i < count; ++i) {
    if (p[i] < '0' || p[i] > '9') return false;
    v = v * 10 + (p[i] - '0');
  }
  *out = v;
  return true;
}

bool is_leap_year(int y) {
  return (y % 4 == 0) && ((y % 100 != 0) || (y % 400 == 0));
}

int days_in_month(int y, int m) {
  static constexpr int kDays[12] = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
  if (m < 1 || m > 12) return 0;
  if (m == 2 && is_leap_year(y)) return 29;
  return kDays[m - 1];
}

int64_t days_from_civil(int64_t y, unsigned m, unsigned d) {
  y -= (m <= 2) ? 1 : 0;
  const int64_t era = (y >= 0 ? y : y - 399) / 400;
  const unsigned yoe = static_cast<unsigned>(y - era * 400);
  const unsigned doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
  const unsigned doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
  return era * 146097 + static_cast<int64_t>(doe) - 719468;
}

bool parse_asn1_time(uint8_t tag, DerSlice val, int64_t* epoch_out) {
  int year = 0, month = 0, day = 0, hour = 0, min = 0, sec = 0;
  const uint8_t* p = val.data;
  if (tag == kTagUtcTime) {
    if (val.len != 13 || p[12] != 'Z') return false;
    int yy = 0;
    if (!parse_digits(p, 2, &yy)) return false;
    year = (yy >= 50) ? (1900 + yy) : (2000 + yy);
    p += 2;
  } else if (tag == kTagGeneralizedTime) {
    if (val.len != 15 || p[14] != 'Z') return false;
    if (!parse_digits(p, 4, &year)) return false;
    p += 4;
  } else {
    return false;
  }

  if (!parse_digits(p, 2, &month) || !parse_digits(p + 2, 2, &day) ||
      !parse_digits(p + 4, 2, &hour) || !parse_digits(p + 6, 2, &min) ||
      !parse_digits(p + 8, 2, &sec)) {
    return false;
  }
  if (month < 1 || month > 12) return false;
  if (day < 1 || day > days_in_month(year, month)) return false;
  if (hour < 0 || hour > 23 || min < 0 || min > 59 || sec < 0 || sec > 59) return false;

  int64_t days = days_from_civil(year, static_cast<unsigned>(month), static_cast<unsigned>(day));
  *epoch_out = days * 86400LL + static_cast<int64_t>(hour) * 3600LL +
               static_cast<int64_t>(min) * 60LL + static_cast<int64_t>(sec);
  return true;
}

bool ascii_iequals(std::string_view a, std::string_view b) {
  if (a.size() != b.size()) return false;
  for (size_t i = 0; i < a.size(); ++i) {
    unsigned char ca = static_cast<unsigned char>(a[i]);
    unsigned char cb = static_cast<unsigned char>(b[i]);
    if (ca >= 'A' && ca <= 'Z') ca = static_cast<unsigned char>(ca - 'A' + 'a');
    if (cb >= 'A' && cb <= 'Z') cb = static_cast<unsigned char>(cb - 'A' + 'a');
    if (ca != cb) return false;
  }
  return true;
}

std::string ascii_lower(std::string_view s) {
  std::string out(s.size(), '\0');
  for (size_t i = 0; i < s.size(); ++i) {
    unsigned char c = static_cast<unsigned char>(s[i]);
    if (c >= 'A' && c <= 'Z') c = static_cast<unsigned char>(c - 'A' + 'a');
    out[i] = static_cast<char>(c);
  }
  return out;
}

uint16_t read_u16_le(const uint8_t* p) {
  return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint64_t read_u64_le(const uint8_t* p) {
  uint64_t v = 0;
  for (int i = 0; i < 8; ++i) {
    v |= static_cast<uint64_t>(p[i]) << (i * 8);
  }
  return v;
}

inline uint32_t rotl32(uint32_t x, unsigned n) {
  return (x << n) | (x >> (32u - n));
}

// --- Self-contained RFC 1321 MD5 (for Android X509_NAME_hash_old issuer matching only) ---

void md5_digest(const uint8_t* data, size_t len, uint8_t out[16]) {
  static constexpr uint32_t kMd5K[64] = {
      0xd76aa478u, 0xe8c7b756u, 0x242070dbu, 0xc1bdceeeu, 0xf57c0fafu, 0x4787c62au, 0xa8304613u, 0xfd469501u,
      0x698098d8u, 0x8b44f7afu, 0xffff5bb1u, 0x895cd7beu, 0x6b901122u, 0xfd987193u, 0xa679438eu, 0x49b40821u,
      0xf61e2562u, 0xc040b340u, 0x265e5a51u, 0xe9b6c7aau, 0xd62f105du, 0x02441453u, 0xd8a1e681u, 0xe7d3fbc8u,
      0x21e1cde6u, 0xc33707d6u, 0xf4d50d87u, 0x455a14edu, 0xa9e3e905u, 0xfcefa3f8u, 0x676f02d9u, 0x8d2a4c8au,
      0xfffa3942u, 0x8771f681u, 0x6d9d6122u, 0xfde5380cu, 0xa4beea44u, 0x4bdecfa9u, 0xf6bb4b60u, 0xbebfbc70u,
      0x289b7ec6u, 0xeaa127fau, 0xd4ef3085u, 0x04881d05u, 0xd9d4d039u, 0xe6db99e5u, 0x1fa27cf8u, 0xc4ac5665u,
      0xf4292244u, 0x432aff97u, 0xab9423a7u, 0xfc93a039u, 0x655b59c3u, 0x8f0ccc92u, 0xffeff47du, 0x85845dd1u,
      0x6fa87e4fu, 0xfe2ce6e0u, 0xa3014314u, 0x4e0811a1u, 0xf7537e82u, 0xbd3af235u, 0x2ad7d2bbu, 0xeb86d391u,
  };
  static constexpr unsigned kMd5S[64] = {
      7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
      5,  9, 14, 20, 5,  9, 14, 20, 5,  9, 14, 20, 5,  9, 14, 20,
      4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
      6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
  };

  uint32_t a0 = 0x67452301u;
  uint32_t b0 = 0xefcdab89u;
  uint32_t c0 = 0x98badcfeu;
  uint32_t d0 = 0x10325476u;

  auto compress = [&](const uint8_t block[64]) {
    uint32_t m[16];
    for (int i = 0; i < 16; ++i) {
      m[i] = static_cast<uint32_t>(block[i * 4]) |
             (static_cast<uint32_t>(block[i * 4 + 1]) << 8) |
             (static_cast<uint32_t>(block[i * 4 + 2]) << 16) |
             (static_cast<uint32_t>(block[i * 4 + 3]) << 24);
    }
    uint32_t a = a0, b = b0, c = c0, d = d0;
    for (unsigned i = 0; i < 64; ++i) {
      uint32_t f = 0;
      unsigned g = 0;
      if (i < 16) {
        f = (b & c) | ((~b) & d);
        g = i;
      } else if (i < 32) {
        f = (d & b) | ((~d) & c);
        g = (5 * i + 1) % 16;
      } else if (i < 48) {
        f = b ^ c ^ d;
        g = (3 * i + 5) % 16;
      } else {
        f = c ^ (b | (~d));
        g = (7 * i) % 16;
      }
      uint32_t tmp = d;
      d = c;
      c = b;
      b = b + rotl32(a + f + kMd5K[i] + m[g], kMd5S[i]);
      a = tmp;
    }
    a0 += a;
    b0 += b;
    c0 += c;
    d0 += d;
  };

  size_t off = 0;
  while (off + 64 <= len) {
    compress(data + off);
    off += 64;
  }

  uint8_t tail[128];
  std::memset(tail, 0, sizeof(tail));
  size_t rem = len - off;
  if (rem > 0 && data != nullptr) {
    std::memcpy(tail, data + off, rem);
  }
  tail[rem] = 0x80u;
  size_t pad_blocks = (rem >= 56) ? 2 : 1;
  uint64_t total_bits = static_cast<uint64_t>(len) * 8u;
  size_t len_off = pad_blocks * 64 - 8;
  for (int i = 0; i < 8; ++i) {
    tail[len_off + i] = static_cast<uint8_t>((total_bits >> (i * 8)) & 0xFFu);
  }
  compress(tail);
  if (pad_blocks == 2) {
    compress(tail + 64);
  }

  uint32_t words[4] = {a0, b0, c0, d0};
  for (int i = 0; i < 4; ++i) {
    out[i * 4] = static_cast<uint8_t>(words[i] & 0xFFu);
    out[i * 4 + 1] = static_cast<uint8_t>((words[i] >> 8) & 0xFFu);
    out[i * 4 + 2] = static_cast<uint8_t>((words[i] >> 16) & 0xFFu);
    out[i * 4 + 3] = static_cast<uint8_t>((words[i] >> 24) & 0xFFu);
  }
}

struct ParsedLeaf {
  DerSlice serial_raw;
  DerSlice issuer_raw;
  DerSlice spki_raw;
  int64_t not_before = 0;
  int64_t not_after = 0;
  std::vector<std::string_view> dns_sans;
  std::vector<DerSlice> ip_sans;
  bool has_shadow_ext = false;
  bool shadow_ext_critical = false;
  DerSlice shadow_ext_val;
};

bool is_ipv4_mapped_ipv6(const uint8_t* p, size_t len) {
  if (p == nullptr || len != 16) return false;
  for (size_t i = 0; i < 10; ++i) {
    if (p[i] != 0) return false;
  }
  return p[10] == 0xFF && p[11] == 0xFF;
}

std::string format_canonical_ip(DerSlice ip) {
  if (ip.data == nullptr) return {};
  if (ip.len == 4) {
    char buf[16];
    std::snprintf(buf, sizeof(buf), "%u.%u.%u.%u", ip.data[0], ip.data[1], ip.data[2], ip.data[3]);
    return std::string(buf);
  }
  if (ip.len != 16) return {};
  if (is_ipv4_mapped_ipv6(ip.data, ip.len)) {
    char buf[16];
    std::snprintf(buf, sizeof(buf), "%u.%u.%u.%u", ip.data[12], ip.data[13], ip.data[14],
                  ip.data[15]);
    return std::string(buf);
  }
  uint16_t w[8];
  for (int i = 0; i < 8; ++i) {
    w[i] = static_cast<uint16_t>((static_cast<uint16_t>(ip.data[i * 2]) << 8) |
                                 static_cast<uint16_t>(ip.data[i * 2 + 1]));
  }
  int best_start = -1;
  int best_len = 0;
  for (int i = 0; i < 8;) {
    if (w[i] != 0) {
      ++i;
      continue;
    }
    int j = i;
    while (j < 8 && w[j] == 0) ++j;
    int run = j - i;
    if (run >= 2 && run > best_len) {
      best_start = i;
      best_len = run;
    }
    i = j;
  }
  std::string out;
  out.reserve(39);
  for (int i = 0; i < 8;) {
    if (i == best_start) {
      out += "::";
      i += best_len;
      continue;
    }
    if (i > 0 && !(best_start >= 0 && i == best_start + best_len)) {
      out.push_back(':');
    }
    char hex[8];
    std::snprintf(hex, sizeof(hex), "%x", static_cast<unsigned>(w[i]));
    out += hex;
    ++i;
  }
  return out;
}

bool parse_ip_string(std::string_view s, uint8_t out[16], size_t* out_len) {
  if (s.size() >= 2 && s.front() == '[' && s.back() == ']') {
    s.remove_prefix(1);
    s.remove_suffix(1);
  }
  if (size_t pct = s.find('%'); pct != std::string_view::npos) {
    s = s.substr(0, pct);
  }
  if (s.empty() || s.size() >= 64) return false;
  char buf[64];
  for (size_t i = 0; i < s.size(); ++i) {
    if (s[i] == '\0') return false;
    buf[i] = s[i];
  }
  buf[s.size()] = '\0';
  if (inet_pton(AF_INET, buf, out) == 1) {
    *out_len = 4;
    return true;
  }
  if (inet_pton(AF_INET6, buf, out) == 1) {
    if (is_ipv4_mapped_ipv6(out, 16)) {
      std::memmove(out, out + 12, 4);
      *out_len = 4;
    } else {
      *out_len = 16;
    }
    return true;
  }
  return false;
}

bool ip_slice_equals(DerSlice san, const uint8_t* bytes, size_t len) {
  const uint8_t* san_data = san.data;
  size_t san_len = san.len;
  if (is_ipv4_mapped_ipv6(san_data, san_len)) {
    san_data += 12;
    san_len = 4;
  }
  return san_len == len && std::memcmp(san_data, bytes, len) == 0;
}

bool wildcard_dns_match(std::string_view pattern, std::string_view host) {
  if (ascii_iequals(pattern, host)) return true;
  if (pattern.size() > 2 && pattern[0] == '*' && pattern[1] == '.') {
    std::string_view suffix = pattern.substr(1);
    if (host.size() > suffix.size()) {
      size_t prefix_len = host.size() - suffix.size();
      std::string_view prefix = host.substr(0, prefix_len);
      if (prefix.find('.') == std::string_view::npos &&
          ascii_iequals(host.substr(prefix_len), suffix)) {
        return true;
      }
    }
  }
  return false;
}

bool expected_sni_matches_ip_leaf(std::string_view expected_sni, const ParsedLeaf& leaf) {
  uint8_t ip_bytes[16];
  size_t ip_len = 0;
  if (parse_ip_string(expected_sni, ip_bytes, &ip_len)) {
    for (const DerSlice& san : leaf.ip_sans) {
      if (ip_slice_equals(san, ip_bytes, ip_len)) return true;
    }
    return false;
  }
  std::string_view sni = expected_sni;
  if (!sni.empty() && sni.back() == '.') sni.remove_suffix(1);
  if (sni.empty()) return false;
  if (leaf.dns_sans.empty()) {
    // Pure IP / probe-degraded leaf with no copied DNS SANs: allow HTTPDNS
    // domain checks after session HMAC authentication succeeds.
    return true;
  }
  for (std::string_view dns : leaf.dns_sans) {
    if (wildcard_dns_match(dns, sni)) return true;
  }
  return false;
}

bool parse_extensions(DerSlice exts_explicit, ParsedLeaf* out) {
  DerSlice exts_seq;
  if (!read_expect(&exts_explicit, kTagSequence, &exts_seq) || !exts_explicit.empty()) {
    return false;
  }
  size_t ext_count = 0;
  while (!exts_seq.empty()) {
    if (++ext_count > 64) return false;
    DerSlice ext_seq;
    if (!read_expect(&exts_seq, kTagSequence, &ext_seq)) return false;
    DerSlice ext_oid;
    if (!read_expect(&ext_seq, kTagOid, &ext_oid)) return false;

    bool is_critical = false;
    uint8_t next_tag = 0;
    DerSlice next_val;
    if (!read_tlv(&ext_seq, &next_tag, &next_val)) return false;
    if (next_tag == kTagBoolean) {
      if (next_val.len != 1) return false;
      is_critical = (next_val.data[0] != 0x00);
      if (!read_expect(&ext_seq, kTagOctetString, &next_val)) return false;
    } else if (next_tag != kTagOctetString) {
      return false;
    }
    if (!ext_seq.empty()) return false;

    if (oid_equals(ext_oid, kOidSan)) {
      DerSlice san_in = next_val;
      DerSlice san_seq;
      if (!read_expect(&san_in, kTagSequence, &san_seq) || !san_in.empty()) return false;
      size_t san_count = 0;
      while (!san_seq.empty()) {
        if (++san_count > 64) return false;
        uint8_t gn_tag = 0;
        DerSlice gn_val;
        if (!read_tlv(&san_seq, &gn_tag, &gn_val)) return false;
        if (gn_tag == kTagContext2Primitive) {
          if (gn_val.empty() || gn_val.len > 253) continue;
          bool valid_chars = true;
          for (size_t i = 0; i < gn_val.len; ++i) {
            uint8_t c = gn_val.data[i];
            if (c < 0x21 || c > 0x7E) {
              valid_chars = false;
              break;
            }
          }
          if (valid_chars) {
            out->dns_sans.emplace_back(reinterpret_cast<const char*>(gn_val.data), gn_val.len);
          }
        } else if (gn_tag == kTagContext7Primitive) {
          if (gn_val.len == 4 || gn_val.len == 16) {
            out->ip_sans.push_back(gn_val);
          }
        }
      }
    } else if (oid_equals(ext_oid, kOidAxiomShadowExt)) {
      if (out->has_shadow_ext) return false;  // Duplicate AxiomShadowExt rejected
      out->has_shadow_ext = true;
      out->shadow_ext_critical = is_critical;
      out->shadow_ext_val = next_val;
    }
  }
  return true;
}

bool parse_x509_leaf(const uint8_t* der, size_t len, ParsedLeaf* out) {
  if (der == nullptr || len == 0 || len > kMaxLeafDerSize) return false;
  DerSlice root{der, len};
  DerSlice cert_seq;
  if (!read_expect(&root, kTagSequence, &cert_seq) || !root.empty()) return false;

  DerSlice tbs_val, outer_alg, sig_bitstr;
  if (!read_expect(&cert_seq, kTagSequence, &tbs_val)) return false;
  if (!read_expect(&cert_seq, kTagSequence, &outer_alg)) return false;
  if (!read_expect(&cert_seq, kTagBitString, &sig_bitstr)) return false;
  if (!cert_seq.empty()) return false;

  DerSlice tbs = tbs_val;
  uint8_t tag = 0;
  DerSlice val;
  if (!read_tlv(&tbs, &tag, &val)) return false;
  if (tag == kTagContext0Constructed) {
    DerSlice ver_int;
    if (!read_expect(&val, kTagInteger, &ver_int) || !val.empty()) return false;
    if (!read_expect(&tbs, kTagInteger, &val)) return false;
  } else if (tag != kTagInteger) {
    return false;
  }
  out->serial_raw = val;

  // signature AlgorithmIdentifier
  if (!read_expect(&tbs, kTagSequence, &val)) return false;
  // issuer Name (retain full SEQUENCE TLV bytes for X509_NAME_hash_old comparison)
  if (!read_expect(&tbs, kTagSequence, &val, &out->issuer_raw)) return false;

  // validity SEQUENCE { notBefore, notAfter }
  DerSlice validity;
  if (!read_expect(&tbs, kTagSequence, &validity)) return false;
  uint8_t t1 = 0, t2 = 0;
  DerSlice v1, v2;
  if (!read_tlv(&validity, &t1, &v1) || !read_tlv(&validity, &t2, &v2) || !validity.empty()) {
    return false;
  }
  if (!parse_asn1_time(t1, v1, &out->not_before) || !parse_asn1_time(t2, v2, &out->not_after)) {
    return false;
  }
  if (out->not_after <= out->not_before) return false;

  // subject Name
  if (!read_expect(&tbs, kTagSequence, &val)) return false;
  // subjectPublicKeyInfo (retain full SEQUENCE TLV bytes for HMAC transcript)
  if (!read_expect(&tbs, kTagSequence, &val, &out->spki_raw)) return false;

  // Optional fields: issuerUniqueID [1], subjectUniqueID [2], extensions [3]
  while (!tbs.empty()) {
    uint8_t opt_tag = 0;
    DerSlice opt_val;
    if (!read_tlv(&tbs, &opt_tag, &opt_val)) return false;
    if (opt_tag == kTagContext1Primitive || opt_tag == kTagContext2Primitive) {
      continue;
    } else if (opt_tag == kTagContext3Constructed) {
      if (!parse_extensions(opt_val, out)) return false;
      if (!tbs.empty()) return false;
    } else {
      return false;
    }
  }
  return true;
}

struct ParsedShadowExt {
  uint8_t flags = 0;
  uint64_t session_mac_gen = 0;
  const uint8_t* hmac_tag = nullptr;
  DerSlice tail;
  uint8_t chain_count = 0;
  DerSlice certs[ShadowVerifier::kMaxUpstreamCertCount];
  DerSlice sct_list;
  DerSlice ocsp_resp;
};

bool parse_shadow_tail(DerSlice tail, uint8_t flags, ParsedShadowExt* out) {
  if ((flags & ~0x0Fu) != 0) return false;
  if (tail.len < 6 || tail.len > ShadowVerifier::kMaxShadowExtSize) return false;
  const uint8_t* p = tail.data;
  size_t off = 0;
  uint8_t chain_count = p[off];
  uint8_t reserved2 = p[off + 1];
  off += 2;
  if (chain_count > ShadowVerifier::kMaxUpstreamCertCount || reserved2 != 0) return false;
  out->flags = flags;
  out->tail = tail;
  out->chain_count = chain_count;

  for (uint8_t i = 0; i < chain_count; ++i) {
    if (off + 2 > tail.len) return false;
    uint16_t clen = read_u16_le(p + off);
    off += 2;
    if (clen == 0 || clen > ShadowVerifier::kMaxUpstreamCertSize || off + clen > tail.len) {
      return false;
    }
    out->certs[i] = DerSlice{p + off, clen};
    off += clen;
  }

  if (off + 2 > tail.len) return false;
  uint16_t sct_len = read_u16_le(p + off);
  off += 2;
  if (sct_len > ShadowVerifier::kMaxSctListSize || off + sct_len > tail.len) return false;
  out->sct_list = DerSlice{p + off, sct_len};
  off += sct_len;

  if (off + 2 > tail.len) return false;
  uint16_t ocsp_len = read_u16_le(p + off);
  off += 2;
  if (ocsp_len > ShadowVerifier::kMaxOcspSize || off + ocsp_len > tail.len) return false;
  out->ocsp_resp = DerSlice{p + off, ocsp_len};
  off += ocsp_len;

  if (off != tail.len) return false;

  // Enforce flag/content consistency.
  if (((flags & kShadowFlagHasChain) != 0) != (chain_count > 0)) return false;
  if (((flags & kShadowFlagHasScts) != 0) != (sct_len > 0)) return false;
  if (((flags & kShadowFlagHasOcsp) != 0) != (ocsp_len > 0)) return false;
  return true;
}

bool parse_shadow_ext(DerSlice ext, ParsedShadowExt* out) {
  if (ext.len < kShadowHeaderSize + 6 || ext.len > ShadowVerifier::kMaxShadowExtSize) {
    return false;
  }
  const uint8_t* p = ext.data;
  if (p[0] != 'A' || p[1] != 'X' || p[2] != 'S' || p[3] != 'H') return false;
  if (p[4] != 1) return false;
  uint8_t flags = p[5];
  if (p[6] != 0 || p[7] != 0) return false;

  out->session_mac_gen = read_u64_le(p + 8);
  out->hmac_tag = p + 16;
  return parse_shadow_tail(DerSlice{p + kShadowHeaderSize, ext.len - kShadowHeaderSize}, flags,
                           out);
}

bool is_canonical_serial_16(DerSlice serial) {
  return serial.data != nullptr && serial.len == 16 && (serial.data[0] & 0xC0u) == 0x40u;
}

VerifyResult check_leaf_validity_and_san(const ParsedLeaf& leaf,
                                         uint8_t flags,
                                         std::string_view expected_sni,
                                         int64_t now_sec,
                                         std::string* canonical_target_out) {
  if (now_sec < leaf.not_before - ShadowVerifier::kClockSkewToleranceSec ||
      now_sec >= leaf.not_after + ShadowVerifier::kClockSkewToleranceSec) {
    return VerifyResult::kExpired;
  }
  if ((flags & kShadowFlagIpTarget) != 0) {
    if (leaf.ip_sans.empty()) return VerifyResult::kSanMismatch;
    *canonical_target_out = format_canonical_ip(leaf.ip_sans[0]);
    if (canonical_target_out->empty()) return VerifyResult::kSanMismatch;
    if (!expected_sni.empty() && !expected_sni_matches_ip_leaf(expected_sni, leaf)) {
      return VerifyResult::kSanMismatch;
    }
  } else {
    if (leaf.dns_sans.size() != 1 || !leaf.ip_sans.empty()) return VerifyResult::kSanMismatch;
    *canonical_target_out = ascii_lower(leaf.dns_sans[0]);
    if (!expected_sni.empty()) {
      std::string_view sni = expected_sni;
      if (sni.back() == '.') sni.remove_suffix(1);
      if (sni.empty() || !ascii_iequals(*canonical_target_out, sni)) {
        return VerifyResult::kSanMismatch;
      }
    }
  }
  return VerifyResult::kVerified;
}

void populate_shadow_bundle(const ParsedShadowExt& ext,
                            uint64_t mac_gen,
                            ShadowCertBundle* bundle_out) {
  if (bundle_out == nullptr) return;
  bundle_out->session_mac_gen = mac_gen;
  bundle_out->flags = ext.flags;
  bundle_out->upstream_certs.clear();
  bundle_out->upstream_certs.reserve(ext.chain_count);
  for (uint8_t i = 0; i < ext.chain_count; ++i) {
    bundle_out->upstream_certs.emplace_back(ext.certs[i].data,
                                            ext.certs[i].data + ext.certs[i].len);
  }
  bundle_out->sct_list.assign(ext.sct_list.data, ext.sct_list.data + ext.sct_list.len);
  bundle_out->ocsp_resp.assign(ext.ocsp_resp.data, ext.ocsp_resp.data + ext.ocsp_resp.len);
}

}  // namespace

void sha256(const uint8_t* data, size_t len, uint8_t out[32]) {
  Sha256State st;
  sha256_init(&st);
  sha256_update(&st, data, len);
  sha256_final(&st, out);
}

void hmac_sha256(const uint8_t* key,
                 size_t key_len,
                 const uint8_t* data,
                 size_t data_len,
                 uint8_t out[32]) {
  HmacSha256State ctx;
  hmac_sha256_init(&ctx, key, key_len);
  hmac_sha256_update(&ctx, data, data_len);
  hmac_sha256_final(&ctx, out);
}

bool constant_time_eq(const uint8_t* a, const uint8_t* b, size_t len) {
  volatile uint8_t diff = 0;
  for (size_t i = 0; i < len; ++i) {
    diff = static_cast<uint8_t>(diff | static_cast<uint8_t>(a[i] ^ b[i]));
  }
  return diff == 0;
}

void ShadowVerifier::set_session_key(uint64_t session_mac_gen, const uint8_t key[32]) {
  if (key == nullptr) {
    clear_session_key();
    return;
  }
  bool all_zero = true;
  for (size_t i = 0; i < 32; ++i) {
    if (key[i] != 0) {
      all_zero = false;
      break;
    }
  }
  if (all_zero) {
    clear_session_key();
    return;
  }
  session_mac_gen_ = session_mac_gen;
  std::memcpy(session_mac_key_.data(), key, 32);
  has_key_ = true;
}

void ShadowVerifier::clear_session_key() {
  has_key_ = false;
  session_mac_gen_ = 0;
  volatile uint8_t* p = session_mac_key_.data();
  for (size_t i = 0; i < session_mac_key_.size(); ++i) {
    p[i] = 0;
  }
}

bool ShadowVerifier::extract_canonical_serial(const uint8_t* leaf_der,
                                              size_t leaf_len,
                                              uint8_t serial_out[16]) {
  if (serial_out == nullptr) return false;
  ParsedLeaf leaf;
  if (!parse_x509_leaf(leaf_der, leaf_len, &leaf)) return false;
  if (!is_canonical_serial_16(leaf.serial_raw)) return false;
  std::memcpy(serial_out, leaf.serial_raw.data, 16);
  return true;
}

bool ShadowVerifier::leaf_issuer_matches_subject_hash(const uint8_t* leaf_der,
                                                      size_t leaf_len,
                                                      std::string_view expected_ca_subject_hash) {
  if (expected_ca_subject_hash.size() != 8) return false;
  ParsedLeaf leaf;
  if (!parse_x509_leaf(leaf_der, leaf_len, &leaf) || leaf.issuer_raw.empty()) return false;
  uint8_t digest[16] = {};
  md5_digest(leaf.issuer_raw.data, leaf.issuer_raw.len, digest);
  uint32_t hash_le = static_cast<uint32_t>(digest[0]) |
                     (static_cast<uint32_t>(digest[1]) << 8) |
                     (static_cast<uint32_t>(digest[2]) << 16) |
                     (static_cast<uint32_t>(digest[3]) << 24);
  char hex_buf[9] = {};
  std::snprintf(hex_buf, sizeof(hex_buf), "%08x", hash_le);
  return ascii_iequals(std::string_view(hex_buf, 8), expected_ca_subject_hash);
}

bool ShadowVerifier::peek_shadow_gen(const uint8_t* leaf_der, size_t leaf_len, uint64_t* gen_out) {
  ParsedLeaf leaf;
  if (!parse_x509_leaf(leaf_der, leaf_len, &leaf)) return false;
  if (!leaf.has_shadow_ext || leaf.shadow_ext_critical) return false;
  ParsedShadowExt ext;
  if (!parse_shadow_ext(leaf.shadow_ext_val, &ext)) return false;
  if (gen_out != nullptr) *gen_out = ext.session_mac_gen;
  return true;
}

VerifyResult ShadowVerifier::verify_leaf(const uint8_t* leaf_der,
                                         size_t leaf_len,
                                         std::string_view expected_sni,
                                         int64_t now_sec,
                                         ShadowCertBundle* bundle_out,
                                         uint64_t* ext_gen_out) const {
  ParsedLeaf leaf;
  if (!parse_x509_leaf(leaf_der, leaf_len, &leaf)) {
    return VerifyResult::kInvalidInput;
  }
  if (!leaf.has_shadow_ext) {
    return VerifyResult::kMissingShadowExt;
  }
  if (leaf.shadow_ext_critical) {
    return VerifyResult::kCriticalShadowExt;
  }

  ParsedShadowExt ext;
  if (!parse_shadow_ext(leaf.shadow_ext_val, &ext)) {
    return VerifyResult::kInvalidInput;
  }
  if (ext_gen_out != nullptr) {
    *ext_gen_out = ext.session_mac_gen;
  }

  if (!has_key_) {
    return VerifyResult::kKeyNotLoaded;
  }
  if (ext.session_mac_gen != session_mac_gen_) {
    return VerifyResult::kGenMismatch;
  }

  std::string canonical_target;
  VerifyResult san_vr =
      check_leaf_validity_and_san(leaf, ext.flags, expected_sni, now_sec, &canonical_target);
  if (san_vr != VerifyResult::kVerified) {
    return san_vr;
  }

  // Recompute HMAC-SHA256 transcript and verify in constant time.
  HmacSha256State mac;
  hmac_sha256_init(&mac, session_mac_key_.data(), session_mac_key_.size());
  hmac_sha256_update(&mac, reinterpret_cast<const uint8_t*>(kTranscriptPrefix), sizeof(kTranscriptPrefix));
  hmac_sha256_update_u32_le(&mac, static_cast<uint32_t>(leaf.spki_raw.len));
  hmac_sha256_update(&mac, leaf.spki_raw.data, leaf.spki_raw.len);
  hmac_sha256_update_u32_le(&mac, static_cast<uint32_t>(canonical_target.size()));
  hmac_sha256_update(&mac, reinterpret_cast<const uint8_t*>(canonical_target.data()), canonical_target.size());
  hmac_sha256_update_u64_le(&mac, static_cast<uint64_t>(leaf.not_before));
  hmac_sha256_update_u64_le(&mac, static_cast<uint64_t>(leaf.not_after));
  hmac_sha256_update_u64_le(&mac, ext.session_mac_gen);
  hmac_sha256_update_u8(&mac, ext.flags);
  hmac_sha256_update_u32_le(&mac, static_cast<uint32_t>(ext.tail.len));
  hmac_sha256_update(&mac, ext.tail.data, ext.tail.len);

  uint8_t expected_tag[32];
  hmac_sha256_final(&mac, expected_tag);
  if (!constant_time_eq(expected_tag, ext.hmac_tag, 32)) {
    return VerifyResult::kBadMac;
  }

  populate_shadow_bundle(ext, ext.session_mac_gen, bundle_out);
  return VerifyResult::kVerified;
}

VerifyResult ShadowVerifier::verify_leaf_from_shm(const uint8_t* leaf_der,
                                                  size_t leaf_len,
                                                  std::string_view expected_sni,
                                                  int64_t now_sec,
                                                  uint64_t shm_mac_gen,
                                                  uint8_t shm_flags,
                                                  const uint8_t shm_serial[16],
                                                  const uint8_t shm_hmac_tag[32],
                                                  const uint8_t* shm_tail,
                                                  size_t shm_tail_len,
                                                  ShadowCertBundle* bundle_out) const {
  if (shm_serial == nullptr || shm_hmac_tag == nullptr || shm_tail == nullptr) {
    return VerifyResult::kInvalidInput;
  }
  ParsedLeaf leaf;
  if (!parse_x509_leaf(leaf_der, leaf_len, &leaf)) {
    return VerifyResult::kInvalidInput;
  }
  if (!is_canonical_serial_16(leaf.serial_raw) ||
      !constant_time_eq(leaf.serial_raw.data, shm_serial, 16)) {
    return VerifyResult::kBadMac;
  }
  ParsedShadowExt parsed;
  if (!parse_shadow_tail(DerSlice{shm_tail, shm_tail_len}, shm_flags, &parsed)) {
    return VerifyResult::kInvalidInput;
  }
  if (!has_key_) {
    return VerifyResult::kKeyNotLoaded;
  }
  if (shm_mac_gen != session_mac_gen_) {
    return VerifyResult::kGenMismatch;
  }
  std::string canonical_target;
  VerifyResult san_vr =
      check_leaf_validity_and_san(leaf, shm_flags, expected_sni, now_sec, &canonical_target);
  if (san_vr != VerifyResult::kVerified) {
    return san_vr;
  }

  HmacSha256State mac;
  hmac_sha256_init(&mac, session_mac_key_.data(), session_mac_key_.size());
  hmac_sha256_update(&mac, reinterpret_cast<const uint8_t*>(kTranscriptPrefixV2),
                     sizeof(kTranscriptPrefixV2));
  hmac_sha256_update_u32_le(&mac, static_cast<uint32_t>(leaf.spki_raw.len));
  hmac_sha256_update(&mac, leaf.spki_raw.data, leaf.spki_raw.len);
  hmac_sha256_update_u32_le(&mac, static_cast<uint32_t>(canonical_target.size()));
  hmac_sha256_update(&mac, reinterpret_cast<const uint8_t*>(canonical_target.data()),
                     canonical_target.size());
  hmac_sha256_update_u64_le(&mac, static_cast<uint64_t>(leaf.not_before));
  hmac_sha256_update_u64_le(&mac, static_cast<uint64_t>(leaf.not_after));
  hmac_sha256_update_u64_le(&mac, shm_mac_gen);
  hmac_sha256_update(&mac, leaf.serial_raw.data, 16);
  hmac_sha256_update_u8(&mac, shm_flags);
  hmac_sha256_update_u32_le(&mac, static_cast<uint32_t>(parsed.tail.len));
  hmac_sha256_update(&mac, parsed.tail.data, parsed.tail.len);

  uint8_t expected_tag[32];
  hmac_sha256_final(&mac, expected_tag);
  if (!constant_time_eq(expected_tag, shm_hmac_tag, 32)) {
    return VerifyResult::kBadMac;
  }

  populate_shadow_bundle(parsed, shm_mac_gen, bundle_out);
  return VerifyResult::kVerified;
}

}  // namespace axiom
