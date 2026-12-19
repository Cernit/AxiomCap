#include "flutter_scanner.h"

#include <algorithm>
#include <cstring>
#include <set>
#include <string_view>

#if defined(__ANDROID__)
#include <android/log.h>
#include <elf.h>
#include <link.h>
#include <mutex>
#include "native_hooks.h"
#include "xdl.h"
#if defined(__aarch64__) || defined(__arm__)
#include "shadowhook.h"
#endif
#define FL_TAG "AxiomFlutter"
#define FL_LOGI(...) __android_log_print(ANDROID_LOG_INFO, FL_TAG, __VA_ARGS__)
#define FL_LOGW(...) __android_log_print(ANDROID_LOG_WARN, FL_TAG, __VA_ARGS__)
#endif

namespace axiom {

namespace {

uint32_t read_le32(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) |
         (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) |
         (static_cast<uint32_t>(p[3]) << 24);
}

// Finds exact NUL-terminated C-string occurrences inside ro_regions.
std::vector<uint64_t> find_exact_cstrings(const std::vector<ScanRegion>& ro_regions,
                                          std::string_view needle) {
  std::vector<uint64_t> addrs;
  if (needle.empty()) return addrs;
  const size_t nlen = needle.size();
  for (const auto& reg : ro_regions) {
    if (reg.data == nullptr || reg.size <= nlen) continue;
    for (size_t i = 0; i + nlen < reg.size; ++i) {
      if (reg.data[i] != static_cast<uint8_t>(needle[0])) continue;
      if (reg.data[i + nlen] != 0) continue;
      if (i > 0 && reg.data[i - 1] != 0) continue;  // Must start at string boundary.
      if (std::memcmp(reg.data + i, needle.data(), nlen) == 0) {
        addrs.push_back(reg.vaddr + i);
      }
    }
  }
  return addrs;
}

// Finds NUL-terminated strings ending with `suffix` (e.g. "ssl_x509.cc").
std::vector<uint64_t> find_suffix_cstrings(const std::vector<ScanRegion>& ro_regions,
                                           std::string_view suffix) {
  std::vector<uint64_t> addrs;
  if (suffix.empty()) return addrs;
  const size_t slen = suffix.size();
  for (const auto& reg : ro_regions) {
    if (reg.data == nullptr || reg.size <= slen) continue;
    for (size_t i = 0; i + slen < reg.size; ++i) {
      if (reg.data[i] != static_cast<uint8_t>(suffix[0])) continue;
      if (reg.data[i + slen] != 0) continue;
      if (std::memcmp(reg.data + i, suffix.data(), slen) != 0) continue;
      // Walk backward to the start of the C-string (max 192 bytes).
      size_t start = i;
      size_t steps = 0;
      while (start > 0 && reg.data[start - 1] != 0 && steps < 192) {
        uint8_t c = reg.data[start - 1];
        if (c < 0x20 || c > 0x7E) break;
        --start;
        ++steps;
      }
      if (start == 0 || reg.data[start - 1] == 0) {
        addrs.push_back(reg.vaddr + start);
      }
    }
  }
  return addrs;
}

// Decodes ARM64 ADRP Xd, #imm -> returns target page address and Rd (0..30).
bool decode_arm64_adrp(uint32_t insn, uint64_t pc, uint32_t* rd_out, uint64_t* page_out) {
  // ADRP: op=1 (bit31), bits[28:24]=10000 -> (insn & 0x9F000000) == 0x90000000
  if ((insn & 0x9F000000U) != 0x90000000U) return false;
  uint32_t rd = insn & 0x1FU;
  if (rd == 31) return false;
  uint32_t immlo = (insn >> 29) & 0x3U;
  uint32_t immhi = (insn >> 5) & 0x7FFFFU;
  int64_t imm21 = static_cast<int64_t>((immhi << 2) | immlo);
  // Sign-extend 21-bit signed integer.
  if (imm21 & (1LL << 20)) imm21 |= (~0ULL << 21);
  uint64_t page = (pc & ~0xFFFULL) + static_cast<uint64_t>(imm21 << 12);
  *rd_out = rd;
  *page_out = page;
  return true;
}

// Decodes ARM64 ADD Xd, Xn, #imm12 (unshifted) -> returns imm12, Rd, Rn.
bool decode_arm64_add_imm12(uint32_t insn, uint32_t* rd_out, uint32_t* rn_out, uint32_t* imm_out) {
  // 64-bit ADD (immediate), shift=0: (insn & 0xFFC00000) == 0x91000000
  if ((insn & 0xFFC00000U) != 0x91000000U) return false;
  *rd_out = insn & 0x1FU;
  *rn_out = (insn >> 5) & 0x1FU;
  *imm_out = (insn >> 10) & 0xFFFU;
  return true;
}

bool is_arm64_func_terminator(uint32_t insn) {
  // RET (0xD65F03C0), RETAA (0xD65F0BFF), RETAB (0xD65F0FFF),
  // NOP (0xD503201F), BRK #imm (0xD4200000 mask 0xFFE0001F), UDF (0x00000000)
  if (insn == 0xD65F03C0U || insn == 0xD65F0BFFU || insn == 0xD65F0FFFU ||
      insn == 0xD503201FU || insn == 0x00000000U) {
    return true;
  }
  if ((insn & 0xFFE0001FU) == 0xD4200000U) return true;  // BRK
  return false;
}

bool is_arm64_func_prologue(uint32_t insn) {
  // PACIASP (0xD503233F), BTI c (0xD503245F), BTI jc (0xD50324DF)
  if (insn == 0xD503233FU || insn == 0xD503245FU || insn == 0xD50324DFU) return true;
  // SUB SP, SP, #imm: (insn & 0xFF8003FF) == 0xD10003FF
  if ((insn & 0xFF8003FFU) == 0xD10003FFU) return true;
  // STP Rt, Rt2, [SP, #-imm]! (pre-index, negative imm7):
  // bits[31:22] == 1010100110 (0x2A6 -> 0xA9800000 with L=0), Rn=SP(31), imm7 sign bit=1 (bit21)
  if ((insn & 0xFFC003E0U) == 0xA98003E0U && (insn & (1U << 21)) != 0) return true;
  // STR X30, [SP, #-imm]! (pre-index)
  if ((insn & 0xFFE00FFEU) == 0xF8000FFE) return true;
  return false;
}

// Finds all PCs in `exec_regions` that materialize any target in `targets` via ADRP + ADD.
struct XrefHit {
  size_t region_idx;
  size_t offset;
  uint64_t pc;
};

std::vector<XrefHit> find_arm64_adrp_add_xrefs(const std::vector<ScanRegion>& exec_regions,
                                               const std::vector<uint64_t>& targets) {
  std::vector<XrefHit> hits;
  if (targets.empty()) return hits;

  std::set<uint64_t> target_pages;
  std::set<uint64_t> target_set(targets.begin(), targets.end());
  for (uint64_t t : targets) target_pages.insert(t & ~0xFFFULL);

  for (size_t r = 0; r < exec_regions.size(); ++r) {
    const auto& reg = exec_regions[r];
    if (reg.data == nullptr || reg.size < 8) continue;
    for (size_t off = 0; off + 8 <= reg.size; off += 4) {
      uint32_t insn = read_le32(reg.data + off);
      uint32_t adrp_rd = 0;
      uint64_t page = 0;
      if (!decode_arm64_adrp(insn, reg.vaddr + off, &adrp_rd, &page)) continue;
      if (target_pages.find(page) == target_pages.end()) continue;

      // Look ahead up to 6 instructions for ADD Xd, X<adrp_rd>, #imm12.
      for (size_t step = 4; step <= 24 && off + step + 4 <= reg.size; step += 4) {
        uint32_t next = read_le32(reg.data + off + step);
        uint32_t add_rd = 0, add_rn = 0, imm12 = 0;
        if (decode_arm64_add_imm12(next, &add_rd, &add_rn, &imm12) && add_rn == adrp_rd) {
          uint64_t addr = page + imm12;
          if (target_set.find(addr) != target_set.end()) {
            hits.push_back({r, off, reg.vaddr + off});
            break;
          }
        }
        // Stop looking if adrp_rd is overwritten by another ADRP.
        uint32_t other_rd = 0;
        uint64_t other_page = 0;
        if (decode_arm64_adrp(next, reg.vaddr + off + step, &other_rd, &other_page) &&
            other_rd == adrp_rd) {
          break;
        }
      }
    }
  }
  return hits;
}

bool find_enclosing_arm64_prologue(const ScanRegion& reg, size_t hit_offset, uint64_t* func_vaddr_out) {
  // Walk backward at most 1024 bytes (256 instructions) looking for the start of the function.
  size_t min_off = (hit_offset > 1024) ? (hit_offset - 1024) : 0;
  for (size_t off = hit_offset; off > min_off; off -= 4) {
    uint32_t prev = read_le32(reg.data + off - 4);
    if (is_arm64_func_terminator(prev)) {
      // Skip any NOP padding after the terminator.
      size_t start = off;
      while (start < hit_offset && read_le32(reg.data + start) == 0xD503201FU) {
        start += 4;
      }
      if (start < hit_offset && is_arm64_func_prologue(read_le32(reg.data + start))) {
        *func_vaddr_out = reg.vaddr + start;
        return true;
      }
      return false;
    }
  }
  // Handle case where function sits at exact start of the region (e.g. offset 0 in synthetic/aligned block).
  if (min_off == 0 && is_arm64_func_prologue(read_le32(reg.data))) {
    *func_vaddr_out = reg.vaddr;
    return true;
  }
  return false;
}

}  // namespace

FlutterScanResult scan_arm64_flutter_verify(const std::vector<ScanRegion>& exec_regions,
                                            const std::vector<ScanRegion>& ro_regions) {
  FlutterScanResult result;
  auto client_strs = find_exact_cstrings(ro_regions, "ssl_client");
  auto server_strs = find_exact_cstrings(ro_regions, "ssl_server");
  if (client_strs.empty() || server_strs.empty()) {
    return result;
  }

  auto client_xrefs = find_arm64_adrp_add_xrefs(exec_regions, client_strs);
  auto server_xrefs = find_arm64_adrp_add_xrefs(exec_regions, server_strs);
  if (client_xrefs.empty() || server_xrefs.empty()) {
    return result;
  }

  // Optional ssl_x509.cc string xrefs as a secondary disambiguator if multiple pairs ever exist.
  auto file_strs = find_suffix_cstrings(ro_regions, "ssl_x509.cc");
  auto file_xrefs = find_arm64_adrp_add_xrefs(exec_regions, file_strs);
  std::set<uint64_t> file_funcs;
  for (const auto& f : file_xrefs) {
    uint64_t f_addr = 0;
    if (find_enclosing_arm64_prologue(exec_regions[f.region_idx], f.offset, &f_addr)) {
      file_funcs.insert(f_addr);
    }
  }

  std::set<uint64_t> candidates;
  std::set<uint64_t> confirmed_with_file;

  for (const auto& c : client_xrefs) {
    for (const auto& s : server_xrefs) {
      if (c.region_idx != s.region_idx) continue;
      size_t diff = (c.offset > s.offset) ? (c.offset - s.offset) : (s.offset - c.offset);
      // In `ssl->server ? "ssl_client" : "ssl_server"`, both ADRP+ADD pairs are adjacent
      // (typically 8 to 48 bytes apart; allow up to 128 bytes for compiler reordering).
      if (diff > 128) continue;

      size_t anchor = std::min(c.offset, s.offset);
      uint64_t fn_addr = 0;
      if (!find_enclosing_arm64_prologue(exec_regions[c.region_idx], anchor, &fn_addr)) continue;
      candidates.insert(fn_addr);

      if (file_funcs.find(fn_addr) != file_funcs.end()) {
        confirmed_with_file.insert(fn_addr);
      }
    }
  }

  const auto& chosen = (candidates.size() > 1 && confirmed_with_file.size() == 1)
                           ? confirmed_with_file
                           : candidates;
  result.candidate_count = chosen.size();
  if (chosen.size() == 1) {
    result.unique_match = true;
    result.func_vaddr = *chosen.begin();
  }
  return result;
}

#if defined(__ANDROID__)

namespace {

std::mutex g_flutter_mu;
bool g_flutter_attempted = false;
bool g_flutter_hooked = false;

#if defined(__aarch64__) || defined(__arm__)
using FnFlutterVerify = bool (*)(void* session, void* hs, uint8_t* out_alert);
FnFlutterVerify g_orig_flutter_verify = nullptr;
void* g_flutter_hook_stub = nullptr;

bool proxy_flutter_verify(void* session, void* hs, uint8_t* out_alert) {
  // Stripped libflutter.so cannot safely dereference internal SSL_HANDSHAKE offsets for leaf DER;
  // per Section 6.1.2(3), only bypass when Companion confirms capture_active=1 (cached 3s).
  if (query_live_capture_active()) {
    report_runtime_event(EventType::kFlutterBypass);
    return true;
  }
  if (g_orig_flutter_verify != nullptr) {
    return g_orig_flutter_verify(session, hs, out_alert);
  }
  return false;
}
#endif

}  // namespace

int try_hook_flutter_if_loaded() {
  std::lock_guard<std::mutex> lock(g_flutter_mu);
  if (g_flutter_hooked) return 1;

  void* handle = xdl_open("libflutter.so", XDL_DEFAULT);
  if (handle == nullptr) return 0;  // Not loaded yet

  if (g_flutter_attempted) {
    xdl_close(handle);
    return -1;
  }
  g_flutter_attempted = true;

#if !defined(__aarch64__) && !defined(__arm__)
  FL_LOGW("libflutter.so loaded on unsupported inline-hook ABI; skipping safely");
  xdl_close(handle);
  report_runtime_event(EventType::kFlutterPatternMiss, 1);
  return -1;
#else
  void* target_addr = xdl_sym(handle, "ssl_crypto_x509_session_verify_cert_chain", nullptr);
  if (target_addr == nullptr) {
    target_addr = xdl_dsym(handle, "ssl_crypto_x509_session_verify_cert_chain", nullptr);
  }

#if defined(__aarch64__)
  if (target_addr == nullptr) {
    xdl_info_t info{};
    if (xdl_info(handle, XDL_DI_DLINFO, &info) == 0 &&
        info.dlpi_phdr != nullptr && info.dlpi_phnum > 0) {
      std::vector<ScanRegion> exec_regions;
      std::vector<ScanRegion> ro_regions;
      const uintptr_t load_bias = reinterpret_cast<uintptr_t>(info.dli_fbase);
      for (size_t i = 0; i < info.dlpi_phnum; ++i) {
        const ElfW(Phdr)& ph = info.dlpi_phdr[i];
        if (ph.p_type != PT_LOAD || ph.p_memsz == 0) continue;
        // Use p_filesz for mapped initialized bytes (.text / .rodata).
        size_t sz = static_cast<size_t>(ph.p_filesz);
        if (sz == 0) continue;
        uintptr_t start = load_bias + static_cast<uintptr_t>(ph.p_vaddr);
        ScanRegion reg{reinterpret_cast<const uint8_t*>(start), sz, static_cast<uint64_t>(start)};
        if ((ph.p_flags & PF_X) != 0) {
          exec_regions.push_back(reg);
        } else if ((ph.p_flags & PF_R) != 0 && (ph.p_flags & PF_W) == 0) {
          ro_regions.push_back(reg);
        }
      }
      FlutterScanResult scan = scan_arm64_flutter_verify(exec_regions, ro_regions);
      if (scan.unique_match && scan.func_vaddr != 0) {
        target_addr = reinterpret_cast<void*>(static_cast<uintptr_t>(scan.func_vaddr));
        FL_LOGI("Uniquely located libflutter verify function at %p", target_addr);
      } else {
        FL_LOGW("libflutter.so pattern scan ambiguous/missed (candidates=%zu); skipping patch",
                scan.candidate_count);
      }
    }
  }
#endif

  xdl_close(handle);

  if (target_addr == nullptr) {
    report_runtime_event(EventType::kFlutterPatternMiss, 2);
    return -1;
  }

  void* orig = nullptr;
  void* stub = shadowhook_hook_func_addr(
      target_addr, reinterpret_cast<void*>(&proxy_flutter_verify), &orig);
  if (stub == nullptr || orig == nullptr) {
    int err = shadowhook_get_errno();
    FL_LOGW("ShadowHook failed on libflutter.so (%d: %s)", err, shadowhook_to_errmsg(err));
    report_runtime_event(EventType::kFlutterPatternMiss, static_cast<uint32_t>(err));
    return -1;
  }

  g_orig_flutter_verify = reinterpret_cast<FnFlutterVerify>(orig);
  g_flutter_hook_stub = stub;
  g_flutter_hooked = true;
  FL_LOGI("Installed ShadowHook inline hook on libflutter.so at %p", target_addr);
  return 1;
#endif
}

#endif  // __ANDROID__

}  // namespace axiom
