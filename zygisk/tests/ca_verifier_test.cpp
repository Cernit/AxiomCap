#include "ca_verifier.h"

#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "test_certs.h"

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

#define EXPECT_EQ(a, b)                                                          \
  do {                                                                           \
    if ((a) != (b)) {                                                            \
      std::fprintf(stderr, "FAIL %s:%d: %s != %s\n", __FILE__, __LINE__, #a, #b); \
      ++g_failures;                                                              \
    }                                                                            \
  } while (0)

std::string to_hex(const uint8_t* data, size_t len) {
  static constexpr char kHex[] = "0123456789abcdef";
  std::string out(len * 2, '0');
  for (size_t i = 0; i < len; ++i) {
    out[i * 2] = kHex[(data[i] >> 4) & 0x0F];
    out[i * 2 + 1] = kHex[data[i] & 0x0F];
  }
  return out;
}

void test_sha256_and_hmac_vectors() {
  // FIPS 180-4 SHA-256("abc")
  uint8_t digest[32];
  axiom::sha256(reinterpret_cast<const uint8_t*>("abc"), 3, digest);
  EXPECT_EQ(to_hex(digest, 32),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");

  // RFC 4231 Test Case 2: Key = "Jefe", Data = "what do ya want for nothing?"
  const uint8_t key[] = {'J', 'e', 'f', 'e'};
  const char* msg = "what do ya want for nothing?";
  uint8_t mac[32];
  axiom::hmac_sha256(key, sizeof(key), reinterpret_cast<const uint8_t*>(msg), std::strlen(msg), mac);
  EXPECT_EQ(to_hex(mac, 32),
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
}

void test_valid_go_issued_shadow_leaf() {
  axiom::ShadowVerifier verifier;
  // Without key loaded -> kKeyNotLoaded, while ext_gen_out is still extracted.
  uint64_t ext_gen = 0;
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700001000, nullptr, &ext_gen),
            axiom::VerifyResult::kKeyNotLoaded);
  EXPECT_EQ(ext_gen, 42ULL);

  // Set session key (gen=42).
  verifier.set_session_key(42, kTestMacKey);
  EXPECT_TRUE(verifier.has_key());

  axiom::ShadowCertBundle bundle;
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "API.EXAMPLE.TEST.", 1700001000, &bundle),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(bundle.session_mac_gen, 42ULL);
  EXPECT_EQ(bundle.flags, static_cast<uint8_t>(axiom::kShadowFlagHasChain |
                                               axiom::kShadowFlagHasScts |
                                               axiom::kShadowFlagHasOcsp));
  EXPECT_EQ(bundle.upstream_certs.size(), 1U);
  EXPECT_EQ(bundle.upstream_certs[0].size(), sizeof(kTestUpstreamCert));
  EXPECT_TRUE(std::memcmp(bundle.upstream_certs[0].data(), kTestUpstreamCert,
                          sizeof(kTestUpstreamCert)) == 0);

  const uint8_t want_sct[] = {0x00, 0x06, 0x00, 0x04, 0xDE, 0xAD, 0xBE, 0xEF};
  EXPECT_EQ(bundle.sct_list.size(), sizeof(want_sct));
  EXPECT_TRUE(std::memcmp(bundle.sct_list.data(), want_sct, sizeof(want_sct)) == 0);

  const uint8_t want_ocsp[] = {0x30, 0x03, 0x0A, 0x01, 0x00};
  EXPECT_EQ(bundle.ocsp_resp.size(), sizeof(want_ocsp));
  EXPECT_TRUE(std::memcmp(bundle.ocsp_resp.data(), want_ocsp, sizeof(want_ocsp)) == 0);

  // Empty expected_sni (e.g. post-handshake JNI replay) also verifies via canonical SAN.
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "", 1700001000),
            axiom::VerifyResult::kVerified);

  // Clear key (capture stopped) -> immediate cryptographic revocation.
  verifier.clear_session_key();
  EXPECT_TRUE(!verifier.has_key());
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700001000),
            axiom::VerifyResult::kKeyNotLoaded);
}

void test_negative_security_cases() {
  axiom::ShadowVerifier verifier;
  verifier.set_session_key(42, kTestMacKey);

  // Wrong SNI -> kSanMismatch.
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "evil.example.test", 1700001000),
            axiom::VerifyResult::kSanMismatch);

  // Expired / not yet valid (outside ±300s clock skew tolerance).
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700000000 - 301),
            axiom::VerifyResult::kExpired);
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700086400 + 300),
            axiom::VerifyResult::kExpired);
  // Within ±300s clock skew tolerance is allowed.
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700000000 - 299),
            axiom::VerifyResult::kVerified);

  // Critical AxiomShadowExt must be rejected.
  EXPECT_EQ(verifier.verify_leaf(kTestCriticalShadowLeaf, sizeof(kTestCriticalShadowLeaf),
                                 "api.example.test", 1700001000),
            axiom::VerifyResult::kCriticalShadowExt);

  // Plain cert without AxiomShadowExt (e.g. rogue CA MITM) must be rejected.
  EXPECT_EQ(verifier.verify_leaf(kTestPlainLeaf, sizeof(kTestPlainLeaf),
                                 "api.example.test", 1700001000),
            axiom::VerifyResult::kMissingShadowExt);

  // Generation mismatch triggers kGenMismatch with ext_gen populated.
  verifier.set_session_key(43, kTestMacKey);
  uint64_t seen_gen = 0;
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700001000, nullptr, &seen_gen),
            axiom::VerifyResult::kGenMismatch);
  EXPECT_EQ(seen_gen, 42ULL);

  // Wrong MAC key with matching gen -> kBadMac.
  uint8_t wrong_key[32];
  std::memcpy(wrong_key, kTestMacKey, 32);
  wrong_key[0] ^= 0x01;
  verifier.set_session_key(42, wrong_key);
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, sizeof(kTestValidShadowLeaf),
                                 "api.example.test", 1700001000),
            axiom::VerifyResult::kBadMac);

  // Restore valid key and tamper with 1 byte inside the embedded upstream cert -> kBadMac.
  verifier.set_session_key(42, kTestMacKey);
  std::vector<uint8_t> tampered(kTestValidShadowLeaf,
                                kTestValidShadowLeaf + sizeof(kTestValidShadowLeaf));
  // Locate magic "AXSH" and flip a byte in the upstream cert body (offset + 60).
  size_t axsh_pos = 0;
  for (size_t i = 0; i + 4 <= tampered.size(); ++i) {
    if (tampered[i] == 'A' && tampered[i + 1] == 'X' && tampered[i + 2] == 'S' &&
        tampered[i + 3] == 'H') {
      axsh_pos = i;
      break;
    }
  }
  EXPECT_TRUE(axsh_pos > 0);
  tampered[axsh_pos + 60] ^= 0xFF;
  EXPECT_EQ(verifier.verify_leaf(tampered.data(), tampered.size(),
                                 "api.example.test", 1700001000),
            axiom::VerifyResult::kBadMac);

  // Truncated / malformed DER -> kInvalidInput.
  EXPECT_EQ(verifier.verify_leaf(kTestValidShadowLeaf, 16, "api.example.test", 1700001000),
            axiom::VerifyResult::kInvalidInput);
  EXPECT_EQ(verifier.verify_leaf(nullptr, 0, "api.example.test", 1700001000),
            axiom::VerifyResult::kInvalidInput);
}

void test_valid_go_issued_ip_shadow_leaves() {
  axiom::ShadowVerifier verifier;
  verifier.set_session_key(42, kTestMacKey);

  // 1. IPv4 leaf with copied upstream DNS SANs (*.httpdns.test, edge.example.test),
  //    real upstream cert, SCT, and OCSP.
  axiom::ShadowCertBundle bundle;
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "", 1700001000, &bundle),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(bundle.session_mac_gen, 42ULL);
  EXPECT_EQ(bundle.flags, static_cast<uint8_t>(axiom::kShadowFlagHasChain |
                                               axiom::kShadowFlagHasScts |
                                               axiom::kShadowFlagHasOcsp |
                                               axiom::kShadowFlagIpTarget));
  EXPECT_EQ(bundle.upstream_certs.size(), 1U);
  EXPECT_EQ(bundle.upstream_certs[0].size(), sizeof(kTestIpUpstreamCert));
  EXPECT_TRUE(std::memcmp(bundle.upstream_certs[0].data(), kTestIpUpstreamCert,
                          sizeof(kTestIpUpstreamCert)) == 0);

  // Matching IPv4 and IPv4-mapped IPv6 strings.
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "192.0.2.10", 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "::ffff:192.0.2.10", 1700001000),
            axiom::VerifyResult::kVerified);
  // Matching copied wildcard & exact DNS SANs (HTTPDNS).
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "API.HTTPDNS.TEST.", 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "edge.example.test", 1700001000),
            axiom::VerifyResult::kVerified);
  // Reject wrong IP, multi-label wildcard bypass, and unrelated domain.
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "192.0.2.11", 1700001000),
            axiom::VerifyResult::kSanMismatch);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "a.b.httpdns.test", 1700001000),
            axiom::VerifyResult::kSanMismatch);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv4ShadowLeaf, sizeof(kTestValidIPv4ShadowLeaf),
                                 "evil.example.test", 1700001000),
            axiom::VerifyResult::kSanMismatch);

  // Tampering the kShadowFlagIpTarget bit breaks either SAN check or HMAC.
  std::vector<uint8_t> tampered(kTestValidIPv4ShadowLeaf,
                                kTestValidIPv4ShadowLeaf + sizeof(kTestValidIPv4ShadowLeaf));
  size_t axsh_pos = 0;
  for (size_t i = 0; i + 6 <= tampered.size(); ++i) {
    if (tampered[i] == 'A' && tampered[i + 1] == 'X' && tampered[i + 2] == 'S' &&
        tampered[i + 3] == 'H') {
      axsh_pos = i;
      break;
    }
  }
  EXPECT_TRUE(axsh_pos > 0);
  tampered[axsh_pos + 5] &= static_cast<uint8_t>(~axiom::kShadowFlagIpTarget);
  EXPECT_EQ(verifier.verify_leaf(tampered.data(), tampered.size(), "", 1700001000),
            axiom::VerifyResult::kSanMismatch);

  // 2. IPv6 2001:db8::1:0:0:1 (RFC 5952 leftmost tie-break), pure IP (no DNS SANs).
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6ShadowLeaf, sizeof(kTestValidIPv6ShadowLeaf),
                                 "", 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6ShadowLeaf, sizeof(kTestValidIPv6ShadowLeaf),
                                 "2001:db8::1:0:0:1", 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6ShadowLeaf, sizeof(kTestValidIPv6ShadowLeaf),
                                 "[2001:0DB8:0000:0000:0001:0000:0000:0001]", 1700001000),
            axiom::VerifyResult::kVerified);
  // Pure IP leaf with no copied DNS SANs permits HTTPDNS domain verification once MAC passes.
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6ShadowLeaf, sizeof(kTestValidIPv6ShadowLeaf),
                                 "api.custom.test", 1700001000),
            axiom::VerifyResult::kVerified);
  // Wrong IPv6 is still rejected.
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6ShadowLeaf, sizeof(kTestValidIPv6ShadowLeaf),
                                 "2001:db8::1:0:0:2", 1700001000),
            axiom::VerifyResult::kSanMismatch);

  // 3. IPv6 ::1 (leading :: compression).
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6LoopbackShadowLeaf,
                                 sizeof(kTestValidIPv6LoopbackShadowLeaf), "", 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6LoopbackShadowLeaf,
                                 sizeof(kTestValidIPv6LoopbackShadowLeaf), "[::1]", 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6LoopbackShadowLeaf,
                                 sizeof(kTestValidIPv6LoopbackShadowLeaf), "0:0:0:0:0:0:0:1",
                                 1700001000),
            axiom::VerifyResult::kVerified);
  EXPECT_EQ(verifier.verify_leaf(kTestValidIPv6LoopbackShadowLeaf,
                                 sizeof(kTestValidIPv6LoopbackShadowLeaf), "::2", 1700001000),
            axiom::VerifyResult::kSanMismatch);
}

}  // namespace

int main() {
  test_sha256_and_hmac_vectors();
  test_valid_go_issued_shadow_leaf();
  test_valid_go_issued_ip_shadow_leaves();
  test_negative_security_cases();

  if (g_failures != 0) {
    std::fprintf(stderr, "ca_verifier_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("ca_verifier_test PASSED\n");
  return 0;
}
