#include "flutter_scanner.h"

#include <cstdio>
#include <cstring>
#include <vector>

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

void push_le32(std::vector<uint8_t>* buf, uint32_t v) {
  buf->push_back(static_cast<uint8_t>(v & 0xFF));
  buf->push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
  buf->push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
  buf->push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

// Encodes ARM64 ADRP Xd, target_page
uint32_t encode_adrp(uint32_t rd, uint64_t pc, uint64_t target) {
  int64_t delta_pages = static_cast<int64_t>((target & ~0xFFFULL) - (pc & ~0xFFFULL)) >> 12;
  uint32_t imm21 = static_cast<uint32_t>(delta_pages) & 0x1FFFFFU;
  uint32_t immlo = imm21 & 0x3U;
  uint32_t immhi = (imm21 >> 2) & 0x7FFFFU;
  return 0x90000000U | (immlo << 29) | (immhi << 5) | (rd & 0x1FU);
}

// Encodes ARM64 ADD Xd, Xn, #imm12
uint32_t encode_add_imm12(uint32_t rd, uint32_t rn, uint32_t imm12) {
  return 0x91000000U | ((imm12 & 0xFFFU) << 10) | ((rn & 0x1FU) << 5) | (rd & 0x1FU);
}

void emit_synthetic_verify_func(std::vector<uint8_t>* text,
                                uint64_t text_base,
                                uint64_t client_addr,
                                uint64_t server_addr,
                                uint64_t file_addr) {
  // Previous function terminator
  push_le32(text, 0xD65F03C0U);  // RET
  // Function prologue: STP X29, X30, [SP, #-0x40]!
  push_le32(text, 0xA9BC7BFDU);
  // Some dummy body instructions
  push_le32(text, 0xAA0003F3U);  // MOV X19, X0

  uint64_t pc1 = text_base + text->size();
  push_le32(text, encode_adrp(1, pc1, client_addr));
  push_le32(text, encode_add_imm12(1, 1, static_cast<uint32_t>(client_addr & 0xFFFU)));

  uint64_t pc2 = text_base + text->size();
  push_le32(text, encode_adrp(8, pc2, server_addr));
  push_le32(text, encode_add_imm12(8, 8, static_cast<uint32_t>(server_addr & 0xFFFU)));

  if (file_addr != 0) {
    uint64_t pc3 = text_base + text->size();
    push_le32(text, encode_adrp(3, pc3, file_addr));
    push_le32(text, encode_add_imm12(3, 3, static_cast<uint32_t>(file_addr & 0xFFFU)));
  }

  push_le32(text, 0xD65F03C0U);  // RET
}

void test_unique_match_and_ambiguity_rejection() {
  const uint64_t text_base = 0x100000ULL;
  const uint64_t ro_base = 0x200000ULL;

  std::vector<uint8_t> ro;
  auto append_cstr = [&](const char* s) -> uint64_t {
    uint64_t addr = ro_base + ro.size();
    ro.insert(ro.end(), s, s + std::strlen(s) + 1);
    return addr;
  };
  ro.push_back(0);
  uint64_t client_addr = append_cstr("ssl_client");
  uint64_t server_addr = append_cstr("ssl_server");
  uint64_t file_addr = append_cstr("../../third_party/boringssl/src/ssl/ssl_x509.cc");

  // Case 1: Strictly unique match -> succeeds and points to exact function prologue!
  std::vector<uint8_t> text1;
  emit_synthetic_verify_func(&text1, text_base, client_addr, server_addr, file_addr);
  auto res1 = axiom::scan_arm64_flutter_verify(
      {{text1.data(), text1.size(), text_base}},
      {{ro.data(), ro.size(), ro_base}});
  EXPECT_TRUE(res1.unique_match);
  EXPECT_TRUE(res1.candidate_count == 1);
  EXPECT_TRUE(res1.func_vaddr == text_base + 4);  // right after initial RET

  // Case 2: Duplicate ambiguous candidates (both referencing ssl_x509.cc) -> MUST reject!
  std::vector<uint8_t> text2 = text1;
  emit_synthetic_verify_func(&text2, text_base, client_addr, server_addr, file_addr);
  auto res2 = axiom::scan_arm64_flutter_verify(
      {{text2.data(), text2.size(), text_base}},
      {{ro.data(), ro.size(), ro_base}});
  EXPECT_TRUE(!res2.unique_match);
  EXPECT_TRUE(res2.candidate_count == 2);

  // Case 3: Two ssl_client/ssl_server pairs, ONLY ONE references ssl_x509.cc -> disambiguates cleanly!
  std::vector<uint8_t> text3;
  emit_synthetic_verify_func(&text3, text_base, client_addr, server_addr, 0);
  uint64_t expected_second_fn = text_base + text3.size() + 4;
  emit_synthetic_verify_func(&text3, text_base, client_addr, server_addr, file_addr);
  auto res3 = axiom::scan_arm64_flutter_verify(
      {{text3.data(), text3.size(), text_base}},
      {{ro.data(), ro.size(), ro_base}});
  EXPECT_TRUE(res3.unique_match);
  EXPECT_TRUE(res3.func_vaddr == expected_second_fn);

  // Case 4: Empty/missing strings -> 0 matches, no crash
  std::vector<uint8_t> empty_ro = {0, 0, 0, 0};
  auto res4 = axiom::scan_arm64_flutter_verify(
      {{text1.data(), text1.size(), text_base}},
      {{empty_ro.data(), empty_ro.size(), ro_base}});
  EXPECT_TRUE(!res4.unique_match);
  EXPECT_TRUE(res4.candidate_count == 0);
}

}  // namespace

int main() {
  test_unique_match_and_ambiguity_rejection();
  if (g_failures != 0) {
    std::fprintf(stderr, "flutter_scanner_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("flutter_scanner_test PASSED\n");
  return 0;
}
