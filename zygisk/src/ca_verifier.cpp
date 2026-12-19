#include "ca_verifier.h"

#include <cstring>

#include "protocol.h"
#include "uECC.h"

namespace axiom {

namespace {

// DER tag constants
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
constexpr uint8_t kTagContext3Constructed = 0xA3;

// OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
constexpr uint8_t kOidEcdsaWithSha256[] = {0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02};
// OID 1.2.840.10045.2.1 (id-ecPublicKey)
constexpr uint8_t kOidEcPublicKey[] = {0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01};
// OID 1.2.840.10045.3.1.7 (prime256v1 / secp256r1)
constexpr uint8_t kOidPrime256v1[] = {0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07};
// OID 2.5.29.17 (subjectAltName)
constexpr uint8_t kOidSan[] = {0x55, 0x1D, 0x11};
// OID 2.5.29.19 (basicConstraints)
constexpr uint8_t kOidBasicConstraints[] = {0x55, 0x1D, 0x13};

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
  // Reject multi-byte tag numbers (not used in X.509 fields we inspect).
  if ((tag & 0x1F) == 0x1F) return false;

  uint8_t len_byte = start[1];
  size_t header_len = 2;
  size_t content_len = 0;

  if ((len_byte & 0x80) == 0) {
    content_len = len_byte;
  } else {
    size_t num_octets = len_byte & 0x7F;
    // Reject indefinite length (0) or > 4 length octets.
    if (num_octets == 0 || num_octets > 4) return false;
    if (cursor->len < 2 + num_octets) return false;
    // DER minimal length: first octet of long form must not be 0x00.
    if (start[2] == 0x00) return false;
    for (size_t i = 0; i < num_octets; ++i) {
      content_len = (content_len << 8) | start[2 + i];
    }
    // DER minimal length: long form must only be used for lengths >= 128.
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

// Howard Hinnant's exact civil-to-days algorithm (returns days since 1970-01-01).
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

bool parse_ecdsa_sha256_alg(DerSlice alg_seq) {
  DerSlice oid;
  if (!read_expect(&alg_seq, kTagOid, &oid)) return false;
  if (!oid_equals(oid, kOidEcdsaWithSha256)) return false;
  // RFC 5758: parameters MUST be omitted for ecdsa-with-SHA256.
  return alg_seq.empty();
}

bool parse_der_positive_uint32bytes(DerSlice int_val, uint8_t out[32]) {
  if (int_val.empty()) return false;
  // Reject negative DER integers.
  if ((int_val.data[0] & 0x80) != 0) return false;
  // Reject non-minimal leading zero.
  if (int_val.len > 1 && int_val.data[0] == 0x00 && (int_val.data[1] & 0x80) == 0) return false;

  const uint8_t* p = int_val.data;
  size_t n = int_val.len;
  if (p[0] == 0x00) {
    ++p;
    --n;
  }
  if (n == 0 || n > 32) return false;
  bool all_zero = true;
  for (size_t i = 0; i < n; ++i) {
    if (p[i] != 0) all_zero = false;
  }
  if (all_zero) return false;

  std::memset(out, 0, 32);
  std::memcpy(out + (32 - n), p, n);
  return true;
}

bool parse_ecdsa_signature_bitstring(DerSlice bitstr, uint8_t sig_rs[64]) {
  // First byte of BIT STRING is unused-bits count, must be 0.
  if (bitstr.len < 2 || bitstr.data[0] != 0x00) return false;
  DerSlice inner{bitstr.data + 1, bitstr.len - 1};
  DerSlice seq;
  if (!read_expect(&inner, kTagSequence, &seq) || !inner.empty()) return false;

  DerSlice r_val, s_val;
  if (!read_expect(&seq, kTagInteger, &r_val)) return false;
  if (!read_expect(&seq, kTagInteger, &s_val)) return false;
  if (!seq.empty()) return false;

  return parse_der_positive_uint32bytes(r_val, sig_rs) &&
         parse_der_positive_uint32bytes(s_val, sig_rs + 32);
}

bool parse_p256_spki(DerSlice spki_seq, std::array<uint8_t, 64>* pubkey_xy) {
  DerSlice alg_seq, pub_bitstr;
  if (!read_expect(&spki_seq, kTagSequence, &alg_seq)) return false;
  if (!read_expect(&spki_seq, kTagBitString, &pub_bitstr)) return false;
  if (!spki_seq.empty()) return false;

  DerSlice alg_oid, curve_oid;
  if (!read_expect(&alg_seq, kTagOid, &alg_oid)) return false;
  if (!read_expect(&alg_seq, kTagOid, &curve_oid)) return false;
  if (!alg_seq.empty()) return false;

  if (!oid_equals(alg_oid, kOidEcPublicKey) || !oid_equals(curve_oid, kOidPrime256v1)) {
    return false;
  }

  // BIT STRING: 0 unused bits + 0x04 (uncompressed point) + 64 bytes (X || Y) = 66 bytes.
  if (pub_bitstr.len != 66 || pub_bitstr.data[0] != 0x00 || pub_bitstr.data[1] != 0x04) {
    return false;
  }
  std::memcpy(pubkey_xy->data(), pub_bitstr.data + 2, 64);
  return uECC_valid_public_key(pubkey_xy->data(), uECC_secp256r1()) == 1;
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

struct ParsedCert {
  DerSlice tbs_raw;
  DerSlice issuer_raw;
  DerSlice subject_raw;
  DerSlice spki_val;
  int64_t not_before = 0;
  int64_t not_after = 0;
  bool is_ca = false;
  bool sig_alg_ecdsa_sha256 = false;
  uint8_t sig_rs[64] = {0};
  std::vector<std::string_view> dns_sans;
};

bool parse_extensions(DerSlice exts_explicit, ParsedCert* out) {
  DerSlice exts_seq;
  if (!read_expect(&exts_explicit, kTagSequence, &exts_seq) || !exts_explicit.empty()) {
    return false;
  }
  size_t ext_count = 0;
  while (!exts_seq.empty()) {
    if (++ext_count > 64) return false;  // guard against abusive cert extensions
    DerSlice ext_seq;
    if (!read_expect(&exts_seq, kTagSequence, &ext_seq)) return false;
    DerSlice ext_oid;
    if (!read_expect(&ext_seq, kTagOid, &ext_oid)) return false;

    uint8_t next_tag = 0;
    DerSlice next_val;
    if (!read_tlv(&ext_seq, &next_tag, &next_val)) return false;
    if (next_tag == kTagBoolean) {
      // Optional `critical` boolean; DER boolean is 1 byte (0x00 or 0xFF).
      if (next_val.len != 1) return false;
      if (!read_expect(&ext_seq, kTagOctetString, &next_val)) return false;
    } else if (next_tag != kTagOctetString) {
      return false;
    }
    if (!ext_seq.empty()) return false;

    if (oid_equals(ext_oid, kOidBasicConstraints)) {
      DerSlice bc_in = next_val;
      DerSlice bc_seq;
      if (!read_expect(&bc_in, kTagSequence, &bc_seq) || !bc_in.empty()) return false;
      if (!bc_seq.empty()) {
        uint8_t ftag = 0;
        DerSlice fval;
        if (!read_tlv(&bc_seq, &ftag, &fval)) return false;
        if (ftag == kTagBoolean) {
          if (fval.len != 1) return false;
          out->is_ca = (fval.data[0] != 0x00);
        }
      }
    } else if (oid_equals(ext_oid, kOidSan)) {
      DerSlice san_in = next_val;
      DerSlice san_seq;
      if (!read_expect(&san_in, kTagSequence, &san_seq) || !san_in.empty()) return false;
      size_t san_count = 0;
      while (!san_seq.empty()) {
        if (++san_count > 64) return false;
        uint8_t gn_tag = 0;
        DerSlice gn_val;
        if (!read_tlv(&san_seq, &gn_tag, &gn_val)) return false;
        if (gn_tag == kTagContext2Primitive) {  // dNSName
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
        }
      }
    }
  }
  return true;
}

bool parse_x509_cert(const uint8_t* der, size_t len, size_t max_len, ParsedCert* out) {
  if (der == nullptr || len == 0 || len > max_len) return false;
  DerSlice root{der, len};
  DerSlice cert_seq;
  if (!read_expect(&root, kTagSequence, &cert_seq) || !root.empty()) return false;

  DerSlice tbs_val, outer_alg, sig_bitstr;
  if (!read_expect(&cert_seq, kTagSequence, &tbs_val, &out->tbs_raw)) return false;
  if (!read_expect(&cert_seq, kTagSequence, &outer_alg)) return false;
  if (!read_expect(&cert_seq, kTagBitString, &sig_bitstr)) return false;
  if (!cert_seq.empty()) return false;

  // Parse TBSCertificate
  DerSlice tbs = tbs_val;
  uint8_t tag = 0;
  DerSlice val;
  if (!read_tlv(&tbs, &tag, &val)) return false;
  if (tag == kTagContext0Constructed) {
    // Explicit version [0] INTEGER (v1=0, v2=1, v3=2)
    DerSlice ver_int;
    if (!read_expect(&val, kTagInteger, &ver_int) || !val.empty()) return false;
    // Next element is serialNumber
    if (!read_expect(&tbs, kTagInteger, &val)) return false;
  } else if (tag != kTagInteger) {
    return false;
  }

  // signature AlgorithmIdentifier inside TBS
  DerSlice tbs_alg;
  if (!read_expect(&tbs, kTagSequence, &tbs_alg)) return false;

  // issuer Name (SEQUENCE)
  DerSlice issuer_val;
  if (!read_expect(&tbs, kTagSequence, &issuer_val, &out->issuer_raw)) return false;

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

  // subject Name (SEQUENCE)
  DerSlice subject_val;
  if (!read_expect(&tbs, kTagSequence, &subject_val, &out->subject_raw)) return false;

  // subjectPublicKeyInfo (SEQUENCE)
  if (!read_expect(&tbs, kTagSequence, &out->spki_val)) return false;

  // Optional issuerUniqueID [1], subjectUniqueID [2], extensions [3]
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

  out->sig_alg_ecdsa_sha256 = parse_ecdsa_sha256_alg(tbs_alg) && parse_ecdsa_sha256_alg(outer_alg);
  if (out->sig_alg_ecdsa_sha256) {
    if (!parse_ecdsa_signature_bitstring(sig_bitstr, out->sig_rs)) {
      return false;
    }
  }
  return true;
}

}  // namespace

bool CaVerifier::load_ca(const uint8_t* ca_der, size_t ca_len) {
  loaded_ = false;
  ca_subject_raw_.clear();

  ParsedCert ca;
  if (!parse_x509_cert(ca_der, ca_len, kMaxCaDerSize, &ca)) return false;
  if (!ca.is_ca || !ca.sig_alg_ecdsa_sha256) return false;

  std::array<uint8_t, 64> pub{};
  if (!parse_p256_spki(ca.spki_val, &pub)) return false;

  // Verify CA is legitimately self-signed with its own P-256 public key.
  if (ca.issuer_raw.len != ca.subject_raw.len ||
      std::memcmp(ca.issuer_raw.data, ca.subject_raw.data, ca.subject_raw.len) != 0) {
    return false;
  }
  if (uECC_verify_sha256(pub.data(), ca.tbs_raw.data, ca.tbs_raw.len, ca.sig_rs, uECC_secp256r1()) != 1) {
    return false;
  }

  ca_subject_raw_.assign(ca.subject_raw.data, ca.subject_raw.data + ca.subject_raw.len);
  ca_pubkey_xy_ = pub;
  ca_not_before_ = ca.not_before;
  ca_not_after_ = ca.not_after;
  loaded_ = true;
  return true;
}

VerifyResult CaVerifier::verify_axiom_leaf(const uint8_t* leaf_der,
                                           size_t leaf_len,
                                           std::string_view expected_sni,
                                           int64_t now_sec) const {
  if (!loaded_) return VerifyResult::kCaNotLoaded;

  ParsedCert leaf;
  if (!parse_x509_cert(leaf_der, leaf_len, kMaxLeafDerSize, &leaf)) {
    return VerifyResult::kInvalidInput;
  }

  // Step 1: O(1) fast reject on raw DER Issuer != DebugCa Subject.
  if (leaf.issuer_raw.len != ca_subject_raw_.size() ||
      std::memcmp(leaf.issuer_raw.data, ca_subject_raw_.data(), ca_subject_raw_.size()) != 0) {
    return VerifyResult::kIssuerMismatch;
  }

  // Step 2: Validity window check (±5 minutes clock skew tolerance).
  if (now_sec < leaf.not_before - kClockSkewToleranceSec ||
      now_sec >= leaf.not_after + kClockSkewToleranceSec ||
      now_sec < ca_not_before_ - kClockSkewToleranceSec ||
      now_sec >= ca_not_after_ + kClockSkewToleranceSec) {
    return VerifyResult::kExpired;
  }

  // Step 3: Algorithm & cryptographic ECDSA P-256 + SHA-256 verification.
  if (!leaf.sig_alg_ecdsa_sha256) {
    return VerifyResult::kUnsupportedAlgorithm;
  }
  if (uECC_verify_sha256(ca_pubkey_xy_.data(),
                         leaf.tbs_raw.data,
                         leaf.tbs_raw.len,
                         leaf.sig_rs,
                         uECC_secp256r1()) != 1) {
    return VerifyResult::kBadSignature;
  }

  // Step 4: Exact dNSName SAN match when expected_sni is known.
  if (!expected_sni.empty()) {
    std::string_view sni = expected_sni;
    if (sni.back() == '.') sni.remove_suffix(1);
    if (sni.empty()) return VerifyResult::kSanMismatch;

    bool matched = false;
    for (std::string_view dns : leaf.dns_sans) {
      if (ascii_iequals(dns, sni)) {
        matched = true;
        break;
      }
    }
    if (!matched) return VerifyResult::kSanMismatch;
  }

  return VerifyResult::kVerifiedAxiomCa;
}

}  // namespace axiom
