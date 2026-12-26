#include "inline_hook_64.h"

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

uint32_t read_u32(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

void test_arm64_safe_and_fail_closed() {
  // Standard BoringSSL ARM64 prologue: PACIASP; SUB SP, SP, #0x40; STP X29, X30, [SP, #0x30]; MOV X19, X0
  std::vector<uint8_t> code;
  push_u32(&code, 0xD503233Fu);  // PACIASP
  push_u32(&code, 0xD10103FFu);  // SUB SP, SP, #64
  push_u32(&code, 0xA9037BFDu);  // STP X29, X30, [SP, #48]
  push_u32(&code, 0xAA0003F3u);  // MOV X19, X0

  auto plan = axiom::build_arm64_inline_plan(0x70001000ULL, code.data(), code.size(), 0x71002000ULL);
  EXPECT_TRUE(plan.ok);
  EXPECT_EQ(plan.patch_len, 16U);
  EXPECT_EQ(plan.patch.size(), 16U);
  EXPECT_EQ(plan.trampoline.size(), 32U);  // 4 copied insns (16B) + abs RET X16 jump back (16B)
  // Trampoline tail jump MUST use RET X16 (0xD65F0200) for ARMv8.5 hardware BTI safety.
  EXPECT_EQ(read_u32(plan.trampoline.data() + 16), 0x58000050u);  // LDR X16, #8
  EXPECT_EQ(read_u32(plan.trampoline.data() + 20), 0xD65F0200u);  // RET X16

  // PROT_BTI landing-pad mode: steals 5 insns (20B) and keeps BTI c (0xD503245F) at entry.
  std::vector<uint8_t> bti_code = code;
  push_u32(&bti_code, 0xAA0103F4u);  // MOV X20, X1
  auto bti_plan =
      axiom::build_arm64_inline_plan(0x70001000ULL, bti_code.data(), bti_code.size(), 0x71002000ULL, true);
  EXPECT_TRUE(bti_plan.ok);
  EXPECT_EQ(bti_plan.patch_len, 20U);
  EXPECT_EQ(bti_plan.patch.size(), 20U);
  EXPECT_EQ(read_u32(bti_plan.patch.data()), 0xD503245Fu);      // BTI c
  EXPECT_EQ(read_u32(bti_plan.patch.data() + 4), 0x58000050u);  // LDR X16, #8
  EXPECT_EQ(read_u32(bti_plan.patch.data() + 8), 0xD61F0200u);  // BR X16
  EXPECT_EQ(bti_plan.trampoline.size(), 36U);  // 5 copied insns (20B) + abs RET X16 jump back (16B)
  EXPECT_EQ(read_u32(bti_plan.trampoline.data() + 24), 0xD65F0200u);  // RET X16

  // ADRP relocation should succeed and expand to 4 insns (MOVZ + 3*MOVK).
  std::vector<uint8_t> adrp_code;
  push_u32(&adrp_code, 0x90000080u);  // ADRP X0, +0x10000
  push_u32(&adrp_code, 0xD10103FFu);
  push_u32(&adrp_code, 0xA9037BFDu);
  push_u32(&adrp_code, 0xAA0003F3u);
  auto adrp_plan = axiom::build_arm64_inline_plan(0x70001000ULL, adrp_code.data(), adrp_code.size(), 0x71002000ULL);
  EXPECT_TRUE(adrp_plan.ok);
  EXPECT_EQ(adrp_plan.trampoline.size(), 44U);  // 16B MOVZ/MOVK + 12B copied + 16B jump

  // CBZ X0, #imm (0xB4000040) must fail-closed!
  std::vector<uint8_t> cbz_code;
  push_u32(&cbz_code, 0xD10103FFu);
  push_u32(&cbz_code, 0xB4000040u);  // CBZ X0, +8
  push_u32(&cbz_code, 0xA9037BFDu);
  push_u32(&cbz_code, 0xAA0003F3u);
  auto cbz_plan = axiom::build_arm64_inline_plan(0x70001000ULL, cbz_code.data(), cbz_code.size(), 0x71002000ULL);
  EXPECT_TRUE(!cbz_plan.ok);

  // LDR X0, literal (0x58000040) must fail-closed!
  std::vector<uint8_t> ldr_lit;
  push_u32(&ldr_lit, 0x58000040u);
  push_u32(&ldr_lit, 0xD10103FFu);
  push_u32(&ldr_lit, 0xA9037BFDu);
  push_u32(&ldr_lit, 0xAA0003F3u);
  auto lit_plan = axiom::build_arm64_inline_plan(0x70001000ULL, ldr_lit.data(), ldr_lit.size(), 0x71002000ULL);
  EXPECT_TRUE(!lit_plan.ok);
}

void test_vm_flags_parser_terminates_on_newline() {
  EXPECT_TRUE(axiom::vm_flags_have_bti(" rd wr mr mw me ac bt\n"));
  EXPECT_TRUE(axiom::vm_flags_have_bti("bt\n"));
  EXPECT_TRUE(axiom::vm_flags_have_bti("rd bt sd\n"));
  EXPECT_TRUE(!axiom::vm_flags_have_bti(" rd wr mr mw me ac sd\n"));
  EXPECT_TRUE(!axiom::vm_flags_have_bti(" rd abt sd\n"));
  EXPECT_TRUE(!axiom::vm_flags_have_bti("\n"));
  EXPECT_TRUE(!axiom::vm_flags_have_bti(nullptr));
}

void test_x86_64_safe_and_fail_closed() {
  // Standard x86_64 prologue:
  // ENDBR64 (4B); push rbp (1B); mov rbp, rsp (3B); push r15 (2B); push r14 (2B); sub rsp, 0x20 (4B) => 16B >= 14B
  const uint8_t ok_code[] = {
      0xF3, 0x0F, 0x1E, 0xFA,  // endbr64
      0x55,                    // push rbp
      0x48, 0x89, 0xE5,        // mov rbp, rsp
      0x41, 0x57,              // push r15
      0x41, 0x56,              // push r14
      0x48, 0x83, 0xEC, 0x20,  // sub rsp, 0x20
  };
  auto plan = axiom::build_x86_64_inline_plan(0x70001000ULL, ok_code, sizeof(ok_code), 0x71002000ULL);
  EXPECT_TRUE(plan.ok);
  EXPECT_EQ(plan.patch_len, 16U);
  EXPECT_EQ(plan.patch.size(), 16U);
  EXPECT_EQ(plan.patch[14], 0x90);  // NOP padding
  EXPECT_EQ(plan.patch[15], 0x90);
  EXPECT_EQ(plan.trampoline.size(), 30U);  // 16B stolen + 14B jump back

  // RIP-relative LEA inside first 14 bytes must fail-closed!
  const uint8_t rip_code[] = {
      0x55,                                // push rbp
      0x48, 0x89, 0xE5,                    // mov rbp, rsp
      0x48, 0x8D, 0x3D, 0x10, 0x00, 0x00, 0x00,  // lea rdi, [rip+0x10]
      0x48, 0x83, 0xEC, 0x20,
  };
  auto rip_plan = axiom::build_x86_64_inline_plan(0x70001000ULL, rip_code, sizeof(rip_code), 0x71002000ULL);
  EXPECT_TRUE(!rip_plan.ok);

  // Relative CALL (E8) inside first 14 bytes must fail-closed!
  const uint8_t call_code[] = {
      0x55,
      0x48, 0x89, 0xE5,
      0xE8, 0x01, 0x02, 0x03, 0x04,
      0x48, 0x83, 0xEC, 0x20, 0x90, 0x90,
  };
  auto call_plan = axiom::build_x86_64_inline_plan(0x70001000ULL, call_code, sizeof(call_code), 0x71002000ULL);
  EXPECT_TRUE(!call_plan.ok);

  // Android NDK -fstack-protector-strong prologue reading stack canary via FS:[0x28] MUST succeed!
  // push rbp (1B); mov rbp, rsp (3B); sub rsp, 0x30 (4B); mov rax, qword ptr fs:[0x28] (9B) => 17B >= 14B
  const uint8_t canary_code[] = {
      0x55,                                            // push rbp
      0x48, 0x89, 0xE5,                                // mov rbp, rsp
      0x48, 0x83, 0xEC, 0x30,                          // sub rsp, 0x30
      0x64, 0x48, 0x8B, 0x04, 0x25, 0x28, 0x00, 0x00, 0x00,  // mov rax, fs:[0x28]
      0x48, 0x89, 0x45, 0xF8,                          // mov [rbp-8], rax
  };
  auto canary_plan =
      axiom::build_x86_64_inline_plan(0x70001000ULL, canary_code, sizeof(canary_code), 0x71002000ULL);
  EXPECT_TRUE(canary_plan.ok);
  EXPECT_EQ(canary_plan.patch_len, 17U);
  EXPECT_EQ(canary_plan.trampoline.size(), 31U);  // 17B stolen + 14B jump back

  // Duplicate FS: prefix or FS: + RIP-relative must still fail-closed.
  const uint8_t bad_fs_code[] = {
      0x55, 0x48, 0x89, 0xE5,
      0x64, 0x64, 0x48, 0x8B, 0x04, 0x25, 0x28, 0x00, 0x00, 0x00, 0x90,
  };
  EXPECT_TRUE(!axiom::build_x86_64_inline_plan(0x70001000ULL, bad_fs_code, sizeof(bad_fs_code), 0x71002000ULL).ok);
}

}  // namespace

int main() {
  test_arm64_safe_and_fail_closed();
  test_vm_flags_parser_terminates_on_newline();
  test_x86_64_safe_and_fail_closed();

  if (g_failures != 0) {
    std::fprintf(stderr, "inline_hook_64_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("inline_hook_64_test PASSED\n");
  return 0;
}
