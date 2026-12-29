#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string_view>
#include <vector>

namespace axiom {

inline constexpr uint8_t kShadowFlagHasChain = 1u << 0;
inline constexpr uint8_t kShadowFlagHasScts = 1u << 1;
inline constexpr uint8_t kShadowFlagHasOcsp = 1u << 2;
inline constexpr uint8_t kShadowFlagIpTarget = 1u << 3;

enum class VerifyResult {
  kVerified = 0,
  kKeyNotLoaded,
  kInvalidInput,
  kMissingShadowExt,
  kCriticalShadowExt,
  kGenMismatch,
  kExpired,
  kBadMac,
  kSanMismatch,
};

struct ShadowCertBundle {
  uint64_t session_mac_gen = 0;
  uint8_t flags = 0;
  std::vector<std::vector<uint8_t>> upstream_certs;
  std::vector<uint8_t> sct_list;
  std::vector<uint8_t> ocsp_resp;
};

// Self-contained FIPS 180-4 SHA-256 and RFC 2104 HMAC-SHA256 primitives.
void sha256(const uint8_t* data, size_t len, uint8_t out[32]);
void hmac_sha256(const uint8_t* key,
                 size_t key_len,
                 const uint8_t* data,
                 size_t data_len,
                 uint8_t out[32]);
bool constant_time_eq(const uint8_t* a, const uint8_t* b, size_t len);

class ShadowVerifier {
 public:
  static constexpr int64_t kClockSkewToleranceSec = 300;  // ±5 minutes
  static constexpr size_t kMaxShadowExtSize = 16384;
  static constexpr size_t kMaxUpstreamCertCount = 6;
  static constexpr size_t kMaxUpstreamCertSize = 12288;
  static constexpr size_t kMaxSctListSize = 4096;
  static constexpr size_t kMaxOcspSize = 8192;

  ShadowVerifier() = default;

  void set_session_key(uint64_t session_mac_gen, const uint8_t key[32]);
  void clear_session_key();

  bool has_key() const { return has_key_; }
  uint64_t session_mac_gen() const { return session_mac_gen_; }

  // Verifies that `leaf_der` carries a non-critical AxiomShadowExt (OID 1.3.6.1.3.4158.1)
  // authenticated with HMAC-SHA256 under the active session_mac_key, within validity
  // window at `now_sec`, and matching `expected_sni` (when non-empty).
  //
  // If `ext_gen_out` is non-null and the extension header parsed validly, writes the
  // extension's session_mac_gen (even on kGenMismatch or kKeyNotLoaded).
  // If `bundle_out` is non-null and verification returns kVerified, populates the
  // authenticated upstream certificate chain, SCT list, and OCSP response.
  VerifyResult verify_leaf(const uint8_t* leaf_der,
                           size_t leaf_len,
                           std::string_view expected_sni,
                           int64_t now_sec,
                           ShadowCertBundle* bundle_out = nullptr,
                           uint64_t* ext_gen_out = nullptr) const;

  // Verifies a MITM leaf certificate without AxiomShadowExt against an out-of-band
  // BundleShm slot using the v2 HMAC transcript ("axiomcap-shadow-v2\0") bound to
  // the leaf's 16-byte canonical serial number, SPKI, canonical SAN, and validity.
  VerifyResult verify_leaf_from_shm(const uint8_t* leaf_der,
                                    size_t leaf_len,
                                    std::string_view expected_sni,
                                    int64_t now_sec,
                                    uint64_t shm_mac_gen,
                                    uint8_t shm_flags,
                                    const uint8_t shm_serial[16],
                                    const uint8_t shm_hmac_tag[32],
                                    const uint8_t* shm_tail,
                                    size_t shm_tail_len,
                                    ShadowCertBundle* bundle_out = nullptr) const;

  // Extracts the 16-byte canonical serial number ((b[0] & 0xC0) == 0x40) from `leaf_der`.
  static bool extract_canonical_serial(const uint8_t* leaf_der,
                                       size_t leaf_len,
                                       uint8_t serial_out[16]);

  // Returns true when `leaf_der`'s X.509 Issuer Name matches `expected_ca_subject_hash`
  // using Android's X509_NAME_hash_old (8 hex chars: LE uint32 of MD5(issuer DER TLV)).
  static bool leaf_issuer_matches_subject_hash(const uint8_t* leaf_der,
                                               size_t leaf_len,
                                               std::string_view expected_ca_subject_hash);

  // Lightweight inspection: extracts session_mac_gen from AxiomShadowExt without
  // checking MAC (useful to detect whether hot key refresh is warranted).
  static bool peek_shadow_gen(const uint8_t* leaf_der, size_t leaf_len, uint64_t* gen_out);

 private:
  bool has_key_ = false;
  uint64_t session_mac_gen_ = 0;
  std::array<uint8_t, 32> session_mac_key_{};
};

}  // namespace axiom
