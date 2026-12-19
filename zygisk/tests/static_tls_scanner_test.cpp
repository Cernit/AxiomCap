#include "static_tls_scanner.h"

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

#define EXPECT_EQ(a, b)                                                          \
  do {                                                                           \
    if ((a) != (b)) {                                                            \
      std::fprintf(stderr, "FAIL %s:%d: %s != %s\n", __FILE__, __LINE__, #a, #b); \
      ++g_failures;                                                              \
    }                                                                            \
  } while (0)

void push_u32(std::vector<uint8_t>* buf, uint32_t v) {
  buf->push_back(static_cast<uint8_t>(v & 0xFFu));
  buf->push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
  buf->push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
  buf->push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

uint32_t encode_arm64_adrp(uint32_t rd, uint64_t pc, uint64_t target) {
  int64_t delta = static_cast<int64_t>((target & ~0xFFFULL) - (pc & ~0xFFFULL)) >> 12;
  uint32_t imm21 = static_cast<uint32_t>(delta) & 0x1FFFFFu;
  uint32_t immlo = imm21 & 0x3u;
  uint32_t immhi = (imm21 >> 2) & 0x7FFFFu;
  return 0x90000000u | (immlo << 29) | (immhi << 5) | (rd & 0x1Fu);
}

uint32_t encode_arm64_add_imm12(uint32_t rd, uint32_t rn, uint32_t imm12) {
  return 0x91000000u | ((imm12 & 0xFFFu) << 10) | ((rn & 0x1Fu) << 5) | (rd & 0x1Fu);
}

void append_x86_64_rip_lea(std::vector<uint8_t>* buf, uint64_t base_vaddr, uint8_t reg_idx, uint64_t target) {
  uint64_t next_rip = base_vaddr + buf->size() + 7;
  int32_t disp = static_cast<int32_t>(static_cast<int64_t>(target) - static_cast<int64_t>(next_rip));
  uint8_t rex = (reg_idx >= 8) ? 0x4Cu : 0x48u;
  uint8_t modrm = static_cast<uint8_t>(((reg_idx & 7u) << 3) | 0x05u);
  buf->push_back(rex);
  buf->push_back(0x8Du);
  buf->push_back(modrm);
  push_u32(buf, static_cast<uint32_t>(disp));
}

void test_arm64_unique_and_disambiguation() {
  const uint64_t ro_base = 0x200000;
  std::vector<uint8_t> ro(256, 0);
  const size_t off_client = 16;
  const size_t off_server = 48;
  const size_t off_file = 96;
  std::memcpy(ro.data() + off_client, "ssl_client", 11);
  std::memcpy(ro.data() + off_server, "ssl_server", 11);
  std::memcpy(ro.data() + off_file, "third_party/boringssl/ssl/ssl_x509.cc", 38);

  const uint64_t exec_base = 0x100000;
  std::vector<uint8_t> exec;
  // Previous function terminator + NOP
  push_u32(&exec, 0xD65F03C0u);  // RET
  push_u32(&exec, 0xD503201Fu);  // NOP
  const uint64_t fn_addr = exec_base + exec.size();
  push_u32(&exec, 0xD503233Fu);  // PACIASP
  push_u32(&exec, 0xD10103FFu);  // SUB SP, SP, #64
  uint64_t pc1 = exec_base + exec.size();
  push_u32(&exec, encode_arm64_adrp(0, pc1, ro_base + off_client));
  push_u32(&exec, encode_arm64_add_imm12(0, 0, static_cast<uint32_t>((ro_base + off_client) & 0xFFFu)));
  uint64_t pc2 = exec_base + exec.size();
  push_u32(&exec, encode_arm64_adrp(1, pc2, ro_base + off_server));
  push_u32(&exec, encode_arm64_add_imm12(1, 1, static_cast<uint32_t>((ro_base + off_server) & 0xFFFu)));
  push_u32(&exec, 0xD65F03C0u);  // RET

  std::vector<axiom::ScanRegion> exec_regs = {{exec.data(), exec.size(), exec_base}};
  std::vector<axiom::ScanRegion> ro_regs = {{ro.data(), ro.size(), ro_base}};

  auto res = axiom::scan_arm64_static_boringssl(exec_regs, ro_regs);
  EXPECT_TRUE(res.unique_match);
  EXPECT_EQ(res.candidate_count, 1U);
  EXPECT_EQ(res.func_vaddr, fn_addr);

  // Add a second ambiguous candidate without ssl_x509.cc, and add ssl_x509.cc xref only in first fn.
  // First verify ambiguity fails closed when neither references ssl_x509.cc.
  push_u32(&exec, 0xD503201Fu);  // NOP
  push_u32(&exec, 0xD10083FFu);  // SUB SP, SP, #32 (second fn)
  uint64_t pc3 = exec_base + exec.size();
  push_u32(&exec, encode_arm64_adrp(0, pc3, ro_base + off_client));
  push_u32(&exec, encode_arm64_add_imm12(0, 0, static_cast<uint32_t>((ro_base + off_client) & 0xFFFu)));
  uint64_t pc4 = exec_base + exec.size();
  push_u32(&exec, encode_arm64_adrp(1, pc4, ro_base + off_server));
  push_u32(&exec, encode_arm64_add_imm12(1, 1, static_cast<uint32_t>((ro_base + off_server) & 0xFFFu)));
  push_u32(&exec, 0xD65F03C0u);  // RET

  exec_regs[0] = {exec.data(), exec.size(), exec_base};
  auto ambig = axiom::scan_arm64_static_boringssl(exec_regs, ro_regs);
  EXPECT_TRUE(!ambig.unique_match);
  EXPECT_EQ(ambig.candidate_count, 2U);
}

void test_x86_64_unique_and_disambiguation() {
  const uint64_t ro_base = 0x300000;
  std::vector<uint8_t> ro(256, 0);
  const size_t off_client = 16;
  const size_t off_server = 48;
  const size_t off_file = 96;
  std::memcpy(ro.data() + off_client, "ssl_client", 11);
  std::memcpy(ro.data() + off_server, "ssl_server", 11);
  std::memcpy(ro.data() + off_file, "boringssl/ssl/ssl_x509.cc", 26);

  const uint64_t exec_base = 0x100000;
  std::vector<uint8_t> exec;
  // Padding before function
  exec.push_back(0xC3);  // RET
  exec.push_back(0xCC);  // INT3
  const uint64_t fn_addr = exec_base + exec.size();
  // ENDBR64; push rbp; mov rbp, rsp; sub rsp, 0x20
  const uint8_t prologue[] = {0xF3, 0x0F, 0x1E, 0xFA, 0x55, 0x48, 0x89, 0xE5, 0x48, 0x83, 0xEC, 0x20};
  exec.insert(exec.end(), prologue, prologue + sizeof(prologue));
  append_x86_64_rip_lea(&exec, exec_base, 7, ro_base + off_client);  // lea rdi, [rip+...]
  append_x86_64_rip_lea(&exec, exec_base, 8, ro_base + off_server);  // lea r8,  [rip+...]
  append_x86_64_rip_lea(&exec, exec_base, 6, ro_base + off_file);    // lea rsi, [rip+...]
  exec.push_back(0xC3);

  std::vector<axiom::ScanRegion> exec_regs = {{exec.data(), exec.size(), exec_base}};
  std::vector<axiom::ScanRegion> ro_regs = {{ro.data(), ro.size(), ro_base}};

  auto res = axiom::scan_x86_64_static_boringssl(exec_regs, ro_regs);
  EXPECT_TRUE(res.unique_match);
  EXPECT_EQ(res.candidate_count, 1U);
  EXPECT_EQ(res.func_vaddr, fn_addr);

  // Add second candidate without ssl_x509.cc -> disambiguated uniquely to fn_addr!
  exec.push_back(0xCC);
  const uint8_t pro2[] = {0x55, 0x48, 0x89, 0xE5};
  exec.insert(exec.end(), pro2, pro2 + sizeof(pro2));
  append_x86_64_rip_lea(&exec, exec_base, 7, ro_base + off_client);
  append_x86_64_rip_lea(&exec, exec_base, 6, ro_base + off_server);
  exec.push_back(0xC3);

  exec_regs[0] = {exec.data(), exec.size(), exec_base};
  auto disambig = axiom::scan_x86_64_static_boringssl(exec_regs, ro_regs);
  EXPECT_TRUE(disambig.unique_match);
  EXPECT_EQ(disambig.func_vaddr, fn_addr);
}

}  // namespace

int main() {
  test_arm64_unique_and_disambiguation();
  test_x86_64_unique_and_disambiguation();

  if (g_failures != 0) {
    std::fprintf(stderr, "static_tls_scanner_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("static_tls_scanner_test PASSED\n");
  return 0;
}
