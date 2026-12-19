#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string_view>
#include <vector>

namespace axiom {

enum class VerifyResult {
  kVerifiedAxiomCa = 0,
  kCaNotLoaded,
  kInvalidInput,
  kIssuerMismatch,
  kExpired,
  kUnsupportedAlgorithm,
  kBadSignature,
  kSanMismatch,
};

class CaVerifier {
 public:
  static constexpr int64_t kClockSkewToleranceSec = 300;  // ±5 minutes

  CaVerifier() = default;

  // Parses and self-verifies an ECDSA P-256 AxiomCap DebugCa X.509 DER certificate.
  bool load_ca(const uint8_t* ca_der, size_t ca_len);

  bool loaded() const { return loaded_; }
  int64_t ca_not_before() const { return ca_not_before_; }
  int64_t ca_not_after() const { return ca_not_after_; }
  const std::vector<uint8_t>& ca_subject_raw() const { return ca_subject_raw_; }
  const std::array<uint8_t, 64>& ca_pubkey_xy() const { return ca_pubkey_xy_; }

  // Verifies that `leaf_der` is cryptographically signed by the loaded DebugCa,
  // within validity window at `now_sec`, and (if `expected_sni` is non-empty)
  // has an exact case-insensitive dNSName SAN match.
  VerifyResult verify_axiom_leaf(const uint8_t* leaf_der,
                                 size_t leaf_len,
                                 std::string_view expected_sni,
                                 int64_t now_sec) const;

 private:
  bool loaded_ = false;
  std::vector<uint8_t> ca_subject_raw_;
  std::array<uint8_t, 64> ca_pubkey_xy_{};
  int64_t ca_not_before_ = 0;
  int64_t ca_not_after_ = 0;
};

}  // namespace axiom
