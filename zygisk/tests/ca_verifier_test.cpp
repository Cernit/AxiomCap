#include "ca_verifier.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

#include "test_certs.h"

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                         \
  do {                                                                            \
    if (!(cond)) {                                                                \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);        \
      ++g_failures;                                                               \
    }                                                                             \
  } while (0)

#define EXPECT_EQ(a, b)                                                           \
  do {                                                                            \
    if ((a) != (b)) {                                                             \
      std::fprintf(stderr, "FAIL %s:%d: %s != %s\n", __FILE__, __LINE__, #a, #b); \
      ++g_failures;                                                               \
    }                                                                             \
  } while (0)

void test_valid_leaf() {
  axiom::CaVerifier v;
  EXPECT_TRUE(v.load_ca(kValidCaDer, sizeof(kValidCaDer)));
  EXPECT_TRUE(v.loaded());

  // Exact match
  EXPECT_EQ(v.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer), "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kVerifiedAxiomCa);
  // Case-insensitive + trailing dot
  EXPECT_EQ(v.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer), "API.Example.TEST.", kFixtureNowSec),
            axiom::VerifyResult::kVerifiedAxiomCa);
  // Empty expected_sni (e.g. X509_verify_cert without SNI context)
  EXPECT_EQ(v.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer), "", kFixtureNowSec),
            axiom::VerifyResult::kVerifiedAxiomCa);
}

void test_forged_same_issuer_rejected() {
  axiom::CaVerifier v;
  EXPECT_TRUE(v.load_ca(kValidCaDer, sizeof(kValidCaDer)));

  // Attacker signed a cert with identical Issuer "AxiomCap Debug CA" using another P-256 key.
  EXPECT_EQ(v.verify_axiom_leaf(kForgedSameIssuerLeafDer, sizeof(kForgedSameIssuerLeafDer),
                                "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kBadSignature);
}

void test_unrelated_issuer_fast_rejected() {
  axiom::CaVerifier v;
  EXPECT_TRUE(v.load_ca(kValidCaDer, sizeof(kValidCaDer)));

  EXPECT_EQ(v.verify_axiom_leaf(kOtherIssuerLeafDer, sizeof(kOtherIssuerLeafDer),
                                "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kIssuerMismatch);
}

void test_expired_and_future_rejected() {
  axiom::CaVerifier v;
  EXPECT_TRUE(v.load_ca(kValidCaDer, sizeof(kValidCaDer)));

  EXPECT_EQ(v.verify_axiom_leaf(kExpiredLeafDer, sizeof(kExpiredLeafDer),
                                "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kExpired);
  EXPECT_EQ(v.verify_axiom_leaf(kFutureLeafDer, sizeof(kFutureLeafDer),
                                "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kExpired);
  // Clock skew tolerance (±5 min): 4 minutes past expiry is tolerated; 6 minutes past is rejected.
  EXPECT_EQ(v.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer),
                                "api.example.test", kFixtureNowSec + 86400 + 240),
            axiom::VerifyResult::kVerifiedAxiomCa);
  EXPECT_EQ(v.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer),
                                "api.example.test", kFixtureNowSec + 86400 + 360),
            axiom::VerifyResult::kExpired);
}

void test_san_mismatch_rejected() {
  axiom::CaVerifier v;
  EXPECT_TRUE(v.load_ca(kValidCaDer, sizeof(kValidCaDer)));

  EXPECT_EQ(v.verify_axiom_leaf(kWrongSanLeafDer, sizeof(kWrongSanLeafDer),
                                "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kSanMismatch);
  EXPECT_EQ(v.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer),
                                "sub.api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kSanMismatch);
}

void test_tampered_and_malformed_inputs_safe() {
  axiom::CaVerifier v;
  EXPECT_TRUE(v.load_ca(kValidCaDer, sizeof(kValidCaDer)));

  // Flip a byte in the leaf signature
  std::vector<uint8_t> tampered(kValidLeafDer, kValidLeafDer + sizeof(kValidLeafDer));
  tampered.back() ^= 0x01;
  EXPECT_TRUE(v.verify_axiom_leaf(tampered.data(), tampered.size(), "api.example.test", kFixtureNowSec) !=
              axiom::VerifyResult::kVerifiedAxiomCa);

  // Every truncation prefix of valid CA and valid leaf must fail safely with zero crashes.
  for (size_t n = 0; n < sizeof(kValidCaDer); ++n) {
    axiom::CaVerifier tv;
    EXPECT_TRUE(!tv.load_ca(kValidCaDer, n));
  }
  for (size_t n = 0; n < sizeof(kValidLeafDer); ++n) {
    EXPECT_TRUE(v.verify_axiom_leaf(kValidLeafDer, n, "api.example.test", kFixtureNowSec) !=
                axiom::VerifyResult::kVerifiedAxiomCa);
  }

  // Trailing garbage bytes after valid DER
  std::vector<uint8_t> trailing(kValidLeafDer, kValidLeafDer + sizeof(kValidLeafDer));
  trailing.push_back(0x00);
  EXPECT_EQ(v.verify_axiom_leaf(trailing.data(), trailing.size(), "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kInvalidInput);

  // Oversized buffer (> 64 KiB)
  std::vector<uint8_t> huge(70000, 0x30);
  EXPECT_EQ(v.verify_axiom_leaf(huge.data(), huge.size(), "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kInvalidInput);

  // Indefinite-length BER encoding must be rejected
  const uint8_t indef[] = {0x30, 0x80, 0x00, 0x00};
  EXPECT_EQ(v.verify_axiom_leaf(indef, sizeof(indef), "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kInvalidInput);

  // Non-CA leaf passed to load_ca must be rejected
  axiom::CaVerifier leaf_as_ca;
  EXPECT_TRUE(!leaf_as_ca.load_ca(kValidLeafDer, sizeof(kValidLeafDer)));

  // Unloaded verifier must reject
  axiom::CaVerifier unloaded;
  EXPECT_EQ(unloaded.verify_axiom_leaf(kValidLeafDer, sizeof(kValidLeafDer), "api.example.test", kFixtureNowSec),
            axiom::VerifyResult::kCaNotLoaded);
}

}  // namespace

int main() {
  test_valid_leaf();
  test_forged_same_issuer_rejected();
  test_unrelated_issuer_fast_rejected();
  test_expired_and_future_rejected();
  test_san_mismatch_rejected();
  test_tampered_and_malformed_inputs_safe();

  if (g_failures != 0) {
    std::fprintf(stderr, "ca_verifier_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("ca_verifier_test PASSED\n");
  return 0;
}
