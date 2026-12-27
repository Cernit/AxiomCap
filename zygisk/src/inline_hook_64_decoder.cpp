#include "inline_hook_64.h"

#include <cstring>

namespace axiom {

namespace {

bool is_ascii_space(char c) {
  return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\v' || c == '\f';
}

uint32_t read_u32_le(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

void push_u32_le(std::vector<uint8_t>* out, uint32_t v) {
  out->push_back(static_cast<uint8_t>(v & 0xFFu));
  out->push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
  out->push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
  out->push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

void push_u64_le(std::vector<uint8_t>* out, uint64_t v) {
  for (int i = 0; i < 8; ++i) {
    out->push_back(static_cast<uint8_t>((v >> (i * 8)) & 0xFFu));
  }
}

// Emits MOVZ/MOVK sequence to load any 64-bit constant into Xd (rd in 0..30).
void emit_arm64_load_imm64(std::vector<uint8_t>* out, uint32_t rd, uint64_t imm) {
  uint32_t hw0 = static_cast<uint32_t>(imm & 0xFFFFu);
  uint32_t hw1 = static_cast<uint32_t>((imm >> 16) & 0xFFFFu);
  uint32_t hw2 = static_cast<uint32_t>((imm >> 32) & 0xFFFFu);
  uint32_t hw3 = static_cast<uint32_t>((imm >> 48) & 0xFFFFu);
  // MOVZ Xd, #hw0, LSL #0
  push_u32_le(out, 0xD2800000u | (hw0 << 5) | (rd & 0x1Fu));
  // MOVK Xd, #hw1, LSL #16
  push_u32_le(out, 0xF2A00000u | (hw1 << 5) | (rd & 0x1Fu));
  // MOVK Xd, #hw2, LSL #32
  push_u32_le(out, 0xF2C00000u | (hw2 << 5) | (rd & 0x1Fu));
  // MOVK Xd, #hw3, LSL #48
  push_u32_le(out, 0xF2E00000u | (hw3 << 5) | (rd & 0x1Fu));
}

// Emits: LDR X16, #8; BR X16; uint64_t addr (16 bytes).
// Sets PSTATE.BTYPE = 0b01 (valid for entering a function prologue with BTI c / PACIASP).
void emit_arm64_abs_jump(std::vector<uint8_t>* out, uint64_t addr) {
  push_u32_le(out, 0x58000050u);  // LDR X16, #8
  push_u32_le(out, 0xD61F0200u);  // BR X16
  push_u64_le(out, addr);
}

// Emits: LDR X16, #8; RET X16; uint64_t addr (16 bytes).
// Per ARMv8.5-A BTI rules, RET Xn sets PSTATE.BTYPE = 0b00 and never triggers a BTI fault
// when jumping back into the middle of a PROT_BTI function at target_addr + patch_len.
void emit_arm64_abs_ret_jump(std::vector<uint8_t>* out, uint64_t addr) {
  push_u32_le(out, 0x58000050u);  // LDR X16, #8
  push_u32_le(out, 0xD65F0200u);  // RET X16
  push_u64_le(out, addr);
}

// Strict whitelist of non-PC-relative ARM64 prologue instructions safe to copy verbatim.
bool is_arm64_safe_direct_copy(uint32_t insn) {
  // NOP, PACIASP, PACIBSP, AUTIASP, AUTIBSP, BTI variants
  if (insn == 0xD503201Fu || insn == 0xD503233Fu || insn == 0xD503237Fu ||
      insn == 0xD50323BFu || insn == 0xD50323FFu) {
    return true;
  }
  if ((insn & 0xFFFFFF3Fu) == 0xD503241Fu) return true;  // BTI
  // ADD/SUB (immediate), 32/64-bit: bits[28:24] == 10001
  if ((insn & 0x1F000000u) == 0x11000000u) return true;
  // STP/LDP (signed offset, pre-index, post-index, non-temporal): bits[29:27] == 101
  if ((insn & 0x3A000000u) == 0x28000000u) return true;
  // STR/LDR (unsigned immediate): bits[29:27]=111, bits[25:24]=01
  if ((insn & 0x3B000000u) == 0x39000000u) return true;
  // STR/LDR (unscaled / pre-index / post-index, NOT literal): bits[29:27]=111, bit25=0, bit24=0, bit21=0
  if ((insn & 0x3B200000u) == 0x38000000u) return true;
  // Logical (shifted register: MOV/ORR/AND/EOR/BIC): bits[28:24] == 01010
  if ((insn & 0x1F000000u) == 0x0A000000u) return true;
  // ADD/SUB (shifted/extended register): bits[28:24] == 01011
  if ((insn & 0x1F000000u) == 0x0B000000u) return true;
  // Logical (immediate): bits[28:23] == 100100
  if ((insn & 0x1F800000u) == 0x12000000u) return true;
  // Move wide (MOVN/MOVZ/MOVK): bits[28:23] == 100101
  if ((insn & 0x1F800000u) == 0x12800000u) return true;
  // Bitfield (BFM/SBFM/UBFM, e.g. UXTW/SXTW/LSL/LSR): bits[28:23] == 100110
  if ((insn & 0x1F800000u) == 0x13000000u) return true;
  // MRS (e.g. reading TPIDR_EL0 stack canary): bits[31:20] == 110101010011
  if ((insn & 0xFFF00000u) == 0xD5300000u) return true;
  return false;
}

// Strict fail-closed x86_64 prologue instruction length decoder.
// Returns instruction length in bytes, or 0 if unrecognized / PC-relative / unsafe.
size_t decode_x86_64_safe_prologue_insn(const uint8_t* p, size_t avail) {
  if (avail == 0) return 0;

  // ENDBR64: F3 0F 1E FA
  if (avail >= 4 && p[0] == 0xF3 && p[1] == 0x0F && p[2] == 0x1E && p[3] == 0xFA) {
    return 4;
  }
  // 1-byte NOP
  if (p[0] == 0x90) return 1;
  // PUSH r64 (50..57) / POP r64 (58..5F)
  if (p[0] >= 0x50 && p[0] <= 0x5F) return 1;

  size_t off = 0;
  bool has_66 = false;
  bool has_seg = false;
  // Parse safe legacy prefixes: operand-size (0x66) and FS:/GS: segment overrides (0x64/0x65),
  // commonly emitted in Android x86_64 -fstack-protector-strong prologues (mov reg, fs:[0x28]).
  while (off < avail && off < 4) {
    uint8_t b = p[off];
    if (b == 0x66) {
      if (has_66) return 0;
      has_66 = true;
      ++off;
    } else if (b == 0x64 || b == 0x65) {
      if (has_seg) return 0;
      has_seg = true;
      ++off;
    } else {
      break;
    }
  }
  if (off >= avail) return 0;

  bool has_rex = false;
  bool rex_w = false;
  if ((p[off] & 0xF0u) == 0x40u) {
    has_rex = true;
    rex_w = (p[off] & 0x08u) != 0;
    ++off;
    if (off >= avail) return 0;
  }

  uint8_t op = p[off++];
  // REX + PUSH/POP r8..r15
  if (has_rex && !has_66 && !has_seg && op >= 0x50 && op <= 0x5F) {
    return off;
  }

  // MOV r, imm (B8..BF)
  if (!has_seg && op >= 0xB8 && op <= 0xBF) {
    size_t imm_sz = rex_w ? 8 : (has_66 ? 2 : 4);
    return (off + imm_sz <= avail) ? (off + imm_sz) : 0;
  }

  // Helper to parse ModRM + optional SIB + displacement, rejecting RIP-relative (mod=0, rm=5).
  auto parse_modrm = [&](size_t cur, size_t* next_out) -> bool {
    if (cur >= avail) return false;
    uint8_t modrm = p[cur++];
    uint8_t mod = (modrm >> 6) & 0x03u;
    uint8_t rm = modrm & 0x07u;
    if (mod == 0 && rm == 5) {
      // RIP-relative addressing: fail-closed!
      return false;
    }
    if (mod != 3 && rm == 4) {
      // SIB byte follows
      if (cur >= avail) return false;
      uint8_t sib = p[cur++];
      uint8_t base = sib & 0x07u;
      if (mod == 0 && base == 5) {
        if (cur + 4 > avail) return false;
        cur += 4;
      }
    }
    if (mod == 1) {
      if (cur + 1 > avail) return false;
      cur += 1;
    } else if (mod == 2) {
      if (cur + 4 > avail) return false;
      cur += 4;
    }
    *next_out = cur;
    return true;
  };

  // Multi-byte NOP: 0F 1F /0
  if (op == 0x0F) {
    if (off >= avail) return 0;
    uint8_t op2 = p[off++];
    if (op2 == 0x1F) {
      size_t next = 0;
      if (!parse_modrm(off, &next)) return 0;
      return next;
    }
    // MOVZX/MOVSX (0F B6, 0F B7, 0F BE, 0F BF)
    if (op2 == 0xB6 || op2 == 0xB7 || op2 == 0xBE || op2 == 0xBF) {
      size_t next = 0;
      if (!parse_modrm(off, &next)) return 0;
      return next;
    }
    return 0;
  }

  // Common 2-operand ALU/MOV/LEA/TEST/CMP with ModRM (no immediate):
  // 01,03 (ADD), 09,0B (OR), 21,23 (AND), 29,2B (SUB), 31,33 (XOR),
  // 39,3B (CMP), 63 (MOVSXD), 85 (TEST), 88,89,8A,8B (MOV), 8D (LEA)
  switch (op) {
    case 0x01:
    case 0x03:
    case 0x09:
    case 0x0B:
    case 0x21:
    case 0x23:
    case 0x29:
    case 0x2B:
    case 0x31:
    case 0x33:
    case 0x39:
    case 0x3B:
    case 0x63:
    case 0x85:
    case 0x88:
    case 0x89:
    case 0x8A:
    case 0x8B:
    case 0x8D: {
      size_t next = 0;
      if (!parse_modrm(off, &next)) return 0;
      return next;
    }
    // ALU r/m, imm8: 83 /r ib
    case 0x83: {
      size_t next = 0;
      if (!parse_modrm(off, &next)) return 0;
      return (next + 1 <= avail) ? (next + 1) : 0;
    }
    // ALU r/m, imm32 (or imm16 if 0x66): 81 /r id; MOV r/m, imm32: C7 /0 id
    case 0x81:
    case 0xC7: {
      size_t next = 0;
      if (!parse_modrm(off, &next)) return 0;
      size_t imm_sz = has_66 ? 2 : 4;
      return (next + imm_sz <= avail) ? (next + imm_sz) : 0;
    }
    // MOV r/m8, imm8: C6 /0 ib
    case 0xC6: {
      size_t next = 0;
      if (!parse_modrm(off, &next)) return 0;
      return (next + 1 <= avail) ? (next + 1) : 0;
    }
    default:
      return 0;
  }
}

}  // namespace

bool vm_flags_have_bti(const char* flags) {
  if (flags == nullptr) return false;
  const char* p = flags;
  while (*p != '\0') {
    while (is_ascii_space(*p)) ++p;
    if (*p == '\0') break;
    const char* token = p;
    while (*p != '\0' && !is_ascii_space(*p)) ++p;
    if (p - token == 2 && token[0] == 'b' && token[1] == 't') return true;
  }
  return false;
}

InlinePatchPlan build_arm64_inline_plan(uint64_t target_addr,
                                        const uint8_t* target_code,
                                        size_t code_len,
                                        uint64_t proxy_addr,
                                        bool preserve_bti_landing_pad) {
  InlinePatchPlan plan;
  const size_t insn_count = preserve_bti_landing_pad ? 5 : 4;
  const size_t required_bytes = insn_count * 4;
  if (target_code == nullptr || code_len < required_bytes || (target_addr & 3u) != 0) {
    return plan;
  }

  std::vector<uint8_t> tramp;
  tramp.reserve(112);

  for (size_t i = 0; i < insn_count; ++i) {
    uint64_t pc = target_addr + i * 4;
    uint32_t insn = read_u32_le(target_code + i * 4);

    if (is_arm64_safe_direct_copy(insn)) {
      push_u32_le(&tramp, insn);
      continue;
    }

    // Relocate ADRP Xd, #imm
    if ((insn & 0x9F000000u) == 0x90000000u) {
      uint32_t rd = insn & 0x1Fu;
      if (rd == 31) return plan;
      uint32_t immlo = (insn >> 29) & 0x3u;
      uint32_t immhi = (insn >> 5) & 0x7FFFFu;
      int64_t imm21 = static_cast<int64_t>((immhi << 2) | immlo);
      if (imm21 & (1LL << 20)) imm21 |= (~0ULL << 21);
      uint64_t dest_page = (pc & ~0xFFFULL) + static_cast<uint64_t>(imm21 << 12);
      emit_arm64_load_imm64(&tramp, rd, dest_page);
      continue;
    }

    // Relocate ADR Xd, #imm
    if ((insn & 0x9F000000u) == 0x10000000u) {
      uint32_t rd = insn & 0x1Fu;
      if (rd == 31) return plan;
      uint32_t immlo = (insn >> 29) & 0x3u;
      uint32_t immhi = (insn >> 5) & 0x7FFFFu;
      int64_t imm21 = static_cast<int64_t>((immhi << 2) | immlo);
      if (imm21 & (1LL << 20)) imm21 |= (~0ULL << 21);
      uint64_t dest = pc + static_cast<uint64_t>(imm21);
      emit_arm64_load_imm64(&tramp, rd, dest);
      continue;
    }

    // Relocate unconditional B #imm26 (BTI-safe RET X16 jump)
    if ((insn & 0xFC000000u) == 0x14000000u) {
      int64_t imm26 = static_cast<int64_t>(insn & 0x03FFFFFFu);
      if (imm26 & (1LL << 25)) imm26 |= (~0ULL << 26);
      uint64_t dest = pc + static_cast<uint64_t>(imm26 << 2);
      emit_arm64_abs_ret_jump(&tramp, dest);
      continue;
    }

    // Relocate BL #imm26
    if ((insn & 0xFC000000u) == 0x94000000u) {
      int64_t imm26 = static_cast<int64_t>(insn & 0x03FFFFFFu);
      if (imm26 & (1LL << 25)) imm26 |= (~0ULL << 26);
      uint64_t dest = pc + static_cast<uint64_t>(imm26 << 2);
      // LDR X16, #12 (0x58000070); BLR X16 (0xD63F0200); B #12 (0x14000003); .quad dest
      push_u32_le(&tramp, 0x58000070u);
      push_u32_le(&tramp, 0xD63F0200u);
      push_u32_le(&tramp, 0x14000003u);
      push_u64_le(&tramp, dest);
      continue;
    }

    // Fail-closed: reject CBZ/CBNZ/TBZ/TBNZ/B.cond/LDR literal or unknown instructions.
    return plan;
  }

  emit_arm64_abs_ret_jump(&tramp, target_addr + required_bytes);

  plan.patch_len = required_bytes;
  if (preserve_bti_landing_pad) {
    push_u32_le(&plan.patch, 0xD503245Fu);  // BTI c (accepts BL, BLR, BR X16/X17; NOP pre-v8.5)
  }
  emit_arm64_abs_jump(&plan.patch, proxy_addr);
  plan.trampoline = std::move(tramp);
  plan.ok = true;
  return plan;
}

InlinePatchPlan build_x86_64_inline_plan(uint64_t target_addr,
                                         const uint8_t* target_code,
                                         size_t code_len,
                                         uint64_t proxy_addr) {
  InlinePatchPlan plan;
  if (target_code == nullptr || code_len < 14) {
    return plan;
  }

  size_t stolen = 0;
  while (stolen < 14) {
    size_t insn_len = decode_x86_64_safe_prologue_insn(target_code + stolen, code_len - stolen);
    if (insn_len == 0 || stolen + insn_len > 32) {
      return plan;  // Fail-closed
    }
    stolen += insn_len;
  }

  // Patch: JMP QWORD PTR [RIP+0] (FF 25 00 00 00 00) + uint64_t proxy_addr + NOPs
  plan.patch_len = stolen;
  plan.patch.reserve(stolen);
  const uint8_t jmp_rip0[6] = {0xFF, 0x25, 0x00, 0x00, 0x00, 0x00};
  plan.patch.insert(plan.patch.end(), jmp_rip0, jmp_rip0 + 6);
  push_u64_le(&plan.patch, proxy_addr);
  while (plan.patch.size() < stolen) {
    plan.patch.push_back(0x90);
  }

  // Trampoline: stolen bytes + JMP QWORD PTR [RIP+0] + (target_addr + stolen)
  plan.trampoline.reserve(stolen + 14);
  plan.trampoline.insert(plan.trampoline.end(), target_code, target_code + stolen);
  plan.trampoline.insert(plan.trampoline.end(), jmp_rip0, jmp_rip0 + 6);
  push_u64_le(&plan.trampoline, target_addr + stolen);
  plan.ok = true;
  return plan;
}

}  // namespace axiom
