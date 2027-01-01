#include "static_tls_scanner.h"

#include <algorithm>
#include <array>
#include <cstring>
#include <set>
#include <string>
#include <string_view>

#if defined(__ANDROID__)
#include <android/log.h>
#include <elf.h>
#include <link.h>
#include <mutex>
#include <unordered_set>

#include "inline_hook_64.h"
#include "native_hooks.h"
#include "xdl.h"

#ifdef AXIOM_DEBUG_LOGS
#define ST_TAG "tls_st"
#define ST_LOGI(...) __android_log_print(ANDROID_LOG_INFO, ST_TAG, __VA_ARGS__)
#define ST_LOGW(...) __android_log_print(ANDROID_LOG_WARN, ST_TAG, __VA_ARGS__)
#else
#define ST_LOGI(...) ((void)0)
#define ST_LOGW(...) ((void)0)
#endif
#endif

namespace axiom {

namespace {

uint32_t read_le32(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) |
         (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) |
         (static_cast<uint32_t>(p[3]) << 24);
}

int32_t read_le32_signed(const uint8_t* p) {
  uint32_t u = read_le32(p);
  int32_t s = 0;
  std::memcpy(&s, &u, sizeof(s));
  return s;
}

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
      if (i > 0 && reg.data[i - 1] != 0) continue;
      if (std::memcmp(reg.data + i, needle.data(), nlen) == 0) {
        addrs.push_back(reg.vaddr + i);
      }
    }
  }
  return addrs;
}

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

struct XrefHit {
  size_t region_idx;
  size_t offset;
  uint64_t pc;
};

// --- ARM64 scanner helpers ---

bool decode_arm64_adrp(uint32_t insn, uint64_t pc, uint32_t* rd_out, uint64_t* page_out) {
  if ((insn & 0x9F000000U) != 0x90000000U) return false;
  uint32_t rd = insn & 0x1FU;
  if (rd == 31) return false;
  uint32_t immlo = (insn >> 29) & 0x3U;
  uint32_t immhi = (insn >> 5) & 0x7FFFFU;
  int64_t imm21 = static_cast<int64_t>((immhi << 2) | immlo);
  if (imm21 & (1LL << 20)) imm21 |= (~0ULL << 21);
  *rd_out = rd;
  *page_out = (pc & ~0xFFFULL) + static_cast<uint64_t>(imm21 << 12);
  return true;
}

bool decode_arm64_add_imm12(uint32_t insn, uint32_t* rd_out, uint32_t* rn_out, uint32_t* imm_out) {
  if ((insn & 0xFFC00000U) != 0x91000000U) return false;
  *rd_out = insn & 0x1FU;
  *rn_out = (insn >> 5) & 0x1FU;
  *imm_out = (insn >> 10) & 0xFFFU;
  return true;
}

bool is_arm64_func_terminator(uint32_t insn) {
  if (insn == 0xD65F03C0U || insn == 0xD65F0BFFU || insn == 0xD65F0FFFU ||
      insn == 0xD503201FU || insn == 0x00000000U) {
    return true;
  }
  return (insn & 0xFFE0001FU) == 0xD4200000U;
}

bool is_arm64_func_prologue(uint32_t insn) {
  if (insn == 0xD503233FU || insn == 0xD503245FU || insn == 0xD50324DFU) return true;
  if ((insn & 0xFF8003FFU) == 0xD10003FFU) return true;
  if ((insn & 0xFFC003E0U) == 0xA98003E0U && (insn & (1U << 21)) != 0) return true;
  if ((insn & 0xFFE00FFEU) == 0xF8000FFEU) return true;
  return false;
}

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

      for (size_t step = 4; step <= 48 && off + step + 4 <= reg.size; step += 4) {
        uint32_t next = read_le32(reg.data + off + step);
        uint32_t add_rd = 0, add_rn = 0, imm12 = 0;
        if (decode_arm64_add_imm12(next, &add_rd, &add_rn, &imm12) && add_rn == adrp_rd) {
          uint64_t addr = page + imm12;
          if (target_set.find(addr) != target_set.end()) {
            hits.push_back({r, off, reg.vaddr + off});
            break;
          }
        }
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
  size_t min_off = (hit_offset > 2048) ? (hit_offset - 2048) : 0;
  for (size_t off = hit_offset; off > min_off; off -= 4) {
    uint32_t prev = read_le32(reg.data + off - 4);
    if (is_arm64_func_terminator(prev)) {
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
  if (min_off == 0 && is_arm64_func_prologue(read_le32(reg.data))) {
    *func_vaddr_out = reg.vaddr;
    return true;
  }
  return false;
}

// --- x86_64 scanner helpers ---

bool is_x86_64_func_prologue(const uint8_t* p, size_t avail) {
  if (avail < 3) return false;
  // ENDBR64: F3 0F 1E FA
  if (avail >= 4 && p[0] == 0xF3 && p[1] == 0x0F && p[2] == 0x1E && p[3] == 0xFA) return true;
  // push rbp; mov rbp, rsp (55 48 89 E5)
  if (avail >= 4 && p[0] == 0x55 && p[1] == 0x48 && p[2] == 0x89 && p[3] == 0xE5) return true;
  // push rbp; push r15/r14/r13/r12/rbx
  if (p[0] == 0x55 && ((p[1] == 0x41 && p[2] >= 0x54 && p[2] <= 0x57) || p[1] == 0x53)) {
    return true;
  }
  // push r15/r14/r13/r12 followed by another callee-saved push or sub rsp
  if (p[0] == 0x41 && p[1] >= 0x54 && p[1] <= 0x57) {
    if ((avail >= 4 && p[2] == 0x41 && p[3] >= 0x54 && p[3] <= 0x57) ||
        p[2] == 0x53 || p[2] == 0x55 ||
        (avail >= 5 && p[2] == 0x48 && (p[3] == 0x83 || p[3] == 0x81) && p[4] == 0xEC)) {
      return true;
    }
  }
  // sub rsp, imm8/imm32 (48 83 EC .. / 48 81 EC ..)
  if (avail >= 4 && p[0] == 0x48 && (p[1] == 0x83 || p[1] == 0x81) && p[2] == 0xEC) return true;
  return false;
}

std::vector<XrefHit> find_x86_64_rip_lea_xrefs(const std::vector<ScanRegion>& exec_regions,
                                               const std::vector<uint64_t>& targets) {
  std::vector<XrefHit> hits;
  if (targets.empty()) return hits;

  std::set<uint64_t> target_set(targets.begin(), targets.end());
  for (size_t r = 0; r < exec_regions.size(); ++r) {
    const auto& reg = exec_regions[r];
    if (reg.data == nullptr || reg.size < 7) continue;
    for (size_t off = 0; off + 7 <= reg.size; ++off) {
      uint8_t rex = reg.data[off];
      if ((rex != 0x48 && rex != 0x4C && rex != 0x49 && rex != 0x4D) ||
          reg.data[off + 1] != 0x8D) {
        continue;
      }
      uint8_t modrm = reg.data[off + 2];
      if ((modrm & 0xC7u) != 0x05u) continue;  // mod=00, rm=101 -> [RIP + disp32]

      int32_t disp = read_le32_signed(reg.data + off + 3);
      uint64_t target = (reg.vaddr + off + 7) + static_cast<uint64_t>(static_cast<int64_t>(disp));
      if (target_set.find(target) != target_set.end()) {
        hits.push_back({r, off, reg.vaddr + off});
      }
    }
  }
  return hits;
}

bool find_enclosing_x86_64_prologue(const ScanRegion& reg,
                                    size_t hit_offset,
                                    uint64_t* func_vaddr_out) {
  size_t min_off = (hit_offset > 2048) ? (hit_offset - 2048) : 0;
  // Walk backward from hit_offset looking for boundary padding (INT3 / RET / NOP run)
  // immediately preceding a standard x86_64 function prologue.
  for (size_t off = hit_offset; off > min_off; --off) {
    uint8_t prev = reg.data[off - 1];
    bool is_boundary = (prev == 0xCC || prev == 0xC3 || prev == 0x90);
    // Also detect end of multi-byte NOP (0F 1F ...) if followed by prologue at aligned boundary
    if (!is_boundary && off >= 4 && ((reg.vaddr + off) & 0x0Fu) == 0) {
      for (size_t k = 2; k <= 8 && off >= k; ++k) {
        if (reg.data[off - k] == 0x0F && reg.data[off - k + 1] == 0x1F) {
          is_boundary = true;
          break;
        }
      }
    }
    if (!is_boundary) continue;

    if (is_x86_64_func_prologue(reg.data + off, hit_offset - off)) {
      *func_vaddr_out = reg.vaddr + off;
      return true;
    }
  }
  if (min_off == 0 && is_x86_64_func_prologue(reg.data, hit_offset)) {
    *func_vaddr_out = reg.vaddr;
    return true;
  }
  return false;
}

}  // namespace

StaticTlsScanResult scan_arm64_static_boringssl(const std::vector<ScanRegion>& exec_regions,
                                                const std::vector<ScanRegion>& ro_regions) {
  StaticTlsScanResult result;
  auto client_strs = find_exact_cstrings(ro_regions, "ssl_client");
  auto server_strs = find_exact_cstrings(ro_regions, "ssl_server");
  if (client_strs.empty() || server_strs.empty()) return result;

  auto client_xrefs = find_arm64_adrp_add_xrefs(exec_regions, client_strs);
  auto server_xrefs = find_arm64_adrp_add_xrefs(exec_regions, server_strs);
  if (client_xrefs.empty() || server_xrefs.empty()) return result;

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
      if (diff > 256) continue;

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

StaticTlsScanResult scan_x86_64_static_boringssl(const std::vector<ScanRegion>& exec_regions,
                                                 const std::vector<ScanRegion>& ro_regions) {
  StaticTlsScanResult result;
  auto client_strs = find_exact_cstrings(ro_regions, "ssl_client");
  auto server_strs = find_exact_cstrings(ro_regions, "ssl_server");
  if (client_strs.empty() || server_strs.empty()) return result;

  auto client_xrefs = find_x86_64_rip_lea_xrefs(exec_regions, client_strs);
  auto server_xrefs = find_x86_64_rip_lea_xrefs(exec_regions, server_strs);
  if (client_xrefs.empty() || server_xrefs.empty()) return result;

  auto file_strs = find_suffix_cstrings(ro_regions, "ssl_x509.cc");
  auto file_xrefs = find_x86_64_rip_lea_xrefs(exec_regions, file_strs);
  std::set<uint64_t> file_funcs;
  for (const auto& f : file_xrefs) {
    uint64_t f_addr = 0;
    if (find_enclosing_x86_64_prologue(exec_regions[f.region_idx], f.offset, &f_addr)) {
      file_funcs.insert(f_addr);
    }
  }

  std::set<uint64_t> candidates;
  std::set<uint64_t> confirmed_with_file;
  for (const auto& c : client_xrefs) {
    for (const auto& s : server_xrefs) {
      if (c.region_idx != s.region_idx) continue;
      size_t diff = (c.offset > s.offset) ? (c.offset - s.offset) : (s.offset - c.offset);
      if (diff > 256) continue;

      size_t anchor = std::min(c.offset, s.offset);
      uint64_t fn_addr = 0;
      if (!find_enclosing_x86_64_prologue(exec_regions[c.region_idx], anchor, &fn_addr)) continue;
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

namespace {

uint64_t read_le_ptr(const uint8_t* p, size_t ptr_size) {
  uint64_t v = 0;
  for (size_t i = 0; i < ptr_size; ++i) {
    v |= static_cast<uint64_t>(p[i]) << (i * 8);
  }
  return v;
}

bool addr_in_regions(const std::vector<ScanRegion>& regions, uint64_t addr) {
  for (const auto& reg : regions) {
    if (reg.data != nullptr && addr >= reg.vaddr && (addr - reg.vaddr) < reg.size) {
      return true;
    }
  }
  return false;
}

std::string_view resolve_cstring_in_regions(const std::vector<ScanRegion>& regions,
                                            uint64_t addr,
                                            size_t max_len) {
  for (const auto& reg : regions) {
    if (reg.data == nullptr || addr < reg.vaddr) continue;
    uint64_t off = addr - reg.vaddr;
    if (off >= reg.size) continue;
    const uint8_t* start = reg.data + off;
    size_t avail = static_cast<size_t>(reg.size - off);
    size_t limit = std::min(avail, max_len);
    for (size_t i = 0; i < limit; ++i) {
      if (start[i] == 0) {
        return std::string_view(reinterpret_cast<const char*>(start), i);
      }
      if (start[i] < 0x20 || start[i] > 0x7E) {
        return {};
      }
    }
    return {};
  }
  return {};
}

bool is_conscrypt_native_ssl_sig(std::string_view sig, std::string_view ret_suffix) {
  if (sig.size() <= 3 + ret_suffix.size()) return false;
  if (sig.rfind("(JL", 0) != 0) return false;
  if (sig.substr(sig.size() - ret_suffix.size()) != ret_suffix) return false;
  std::string_view cls = sig.substr(3, sig.size() - 3 - ret_suffix.size());
  if (cls.empty()) return false;
  for (char c : cls) {
    if (c == '(' || c == ')' || c == ';' || c == ' ') return false;
  }
  constexpr std::string_view kNativeSslSuffix = "/NativeSsl";
  return cls.size() > kNativeSslSuffix.size() &&
         cls.substr(cls.size() - kNativeSslSuffix.size()) == kNativeSslSuffix;
}

}  // namespace

std::vector<ConscryptJniMethodHit> scan_conscrypt_jni_method_table(
    const std::vector<ScanRegion>& data_regions,
    const std::vector<ScanRegion>& ro_regions,
    const std::vector<ScanRegion>& exec_regions,
    size_t ptr_size) {
  std::vector<ConscryptJniMethodHit> hits;
  if ((ptr_size != 4 && ptr_size != 8) || data_regions.empty() || ro_regions.empty() ||
      exec_regions.empty()) {
    return hits;
  }

  // Sub-millisecond pre-filter: skip libraries without Conscrypt NativeCrypto marker string.
  if (find_exact_cstrings(ro_regions, "SSL_get0_peer_certificates").empty()) {
    return hits;
  }

  const size_t entry_size = ptr_size * 3;
  bool found_peer_certs = false;
  for (const auto& reg : data_regions) {
    if (reg.data == nullptr || reg.size < entry_size) continue;
    for (size_t off = 0; off + entry_size <= reg.size; off += ptr_size) {
      uint64_t name_ptr = read_le_ptr(reg.data + off, ptr_size);
      if (!addr_in_regions(ro_regions, name_ptr)) continue;
      std::string_view name = resolve_cstring_in_regions(ro_regions, name_ptr, 64);
      if (name.empty()) continue;

      ConscryptJniMethodKind kind = ConscryptJniMethodKind::kGet0PeerCertificates;
      bool matched_name = false;
      if (name == "SSL_get0_peer_certificates") {
        kind = ConscryptJniMethodKind::kGet0PeerCertificates;
        matched_name = true;
      } else if (name == "SSL_get_signed_cert_timestamp_list") {
        kind = ConscryptJniMethodKind::kGetSignedCertTimestampList;
        matched_name = true;
      } else if (name == "SSL_get_ocsp_response") {
        kind = ConscryptJniMethodKind::kGetOcspResponse;
        matched_name = true;
      } else if (name == "SSL_CTX_new") {
        kind = ConscryptJniMethodKind::kSslCtxNew;
        matched_name = true;
      }
      if (!matched_name) continue;

      uint64_t sig_ptr = read_le_ptr(reg.data + off + ptr_size, ptr_size);
      std::string_view sig = resolve_cstring_in_regions(ro_regions, sig_ptr, 192);
      bool sig_ok = false;
      switch (kind) {
        case ConscryptJniMethodKind::kGet0PeerCertificates:
          sig_ok = is_conscrypt_native_ssl_sig(sig, ";)[[B");
          break;
        case ConscryptJniMethodKind::kGetSignedCertTimestampList:
        case ConscryptJniMethodKind::kGetOcspResponse:
          sig_ok = is_conscrypt_native_ssl_sig(sig, ";)[B");
          break;
        case ConscryptJniMethodKind::kSslCtxNew:
          sig_ok = (sig == "()J");
          break;
      }
      if (!sig_ok) continue;

      uint64_t fn_ptr = read_le_ptr(reg.data + off + 2 * ptr_size, ptr_size);
      if (!addr_in_regions(exec_regions, fn_ptr)) continue;

      if (kind == ConscryptJniMethodKind::kGet0PeerCertificates) {
        found_peer_certs = true;
      }
      hits.push_back(ConscryptJniMethodHit{
          kind,
          reg.vaddr + off + 2 * ptr_size,
          fn_ptr,
      });
    }
  }

  if (!found_peer_certs) {
    hits.clear();
  }
  return hits;
}

#if defined(__ANDROID__)

namespace {

struct StaticTlsState {
  std::mutex mu;
  std::unordered_set<uintptr_t> scanned_fbases;
};

StaticTlsState& static_tls_state() {
  static StaticTlsState* instance = new StaticTlsState();
  return *instance;
}

#if defined(__aarch64__) || defined(__x86_64__)
constexpr size_t kMaxStaticTlsSlots = 16;
constexpr size_t kMaxScanLibSize = 128u * 1024u * 1024u;  // 128 MiB
size_t g_hooked_slot_count = 0;

using FnStaticBoringSslVerify = bool (*)(void* session, void* hs, uint8_t* out_alert);
std::array<FnStaticBoringSslVerify, kMaxStaticTlsSlots> g_orig_static_verify{};

template <size_t Slot>
bool proxy_static_boringssl_verify(void* session, void* hs, uint8_t* out_alert) {
  if (query_live_capture_active()) {
    report_runtime_event(EventType::kStaticTlsBypass, kDetailStaticBoringSslHook);
    return true;
  }
  FnStaticBoringSslVerify orig = g_orig_static_verify[Slot];
  return (orig != nullptr) ? orig(session, hs, out_alert) : false;
}

FnStaticBoringSslVerify get_static_proxy(size_t slot) {
  static constexpr std::array<FnStaticBoringSslVerify, kMaxStaticTlsSlots> kTable = {
      &proxy_static_boringssl_verify<0>,  &proxy_static_boringssl_verify<1>,
      &proxy_static_boringssl_verify<2>,  &proxy_static_boringssl_verify<3>,
      &proxy_static_boringssl_verify<4>,  &proxy_static_boringssl_verify<5>,
      &proxy_static_boringssl_verify<6>,  &proxy_static_boringssl_verify<7>,
      &proxy_static_boringssl_verify<8>,  &proxy_static_boringssl_verify<9>,
      &proxy_static_boringssl_verify<10>, &proxy_static_boringssl_verify<11>,
      &proxy_static_boringssl_verify<12>, &proxy_static_boringssl_verify<13>,
      &proxy_static_boringssl_verify<14>, &proxy_static_boringssl_verify<15>,
  };
  return (slot < kMaxStaticTlsSlots) ? kTable[slot] : nullptr;
}

bool path_has_conscrypt_marker(std::string_view path) {
  auto contains_ci = [&](std::string_view needle) {
    if (needle.size() > path.size()) return false;
    for (size_t i = 0; i + needle.size() <= path.size(); ++i) {
      bool match = true;
      for (size_t j = 0; j < needle.size(); ++j) {
        char a = path[i + j];
        char b = needle[j];
        if (a >= 'A' && a <= 'Z') a = static_cast<char>(a - 'A' + 'a');
        if (a != b) {
          match = false;
          break;
        }
      }
      if (match) return true;
    }
    return false;
  };
  return contains_ci("conscrypt") || contains_ci("gmscore");
}

bool should_scan_library_path(std::string_view path) {
  if (path.empty()) return false;
  // Never scan core OS / apex / vendor libraries.
  if (path.rfind("/system/", 0) == 0 || path.rfind("/apex/", 0) == 0 ||
      path.rfind("/vendor/", 0) == 0) {
    return false;
  }
  // Allow preinstalled GMS Conscrypt under /product/ or /system_ext/, skip other system libs.
  if (path.rfind("/product/", 0) == 0 || path.rfind("/system_ext/", 0) == 0) {
    return path_has_conscrypt_marker(path);
  }
  if (path.rfind("/data/app/", 0) == 0 || path.rfind("/data/user/", 0) == 0 ||
      path.rfind("/data/user_de/", 0) == 0 || path.rfind("/mnt/expand/", 0) == 0) {
    return true;
  }
  size_t slash = path.find_last_of('/');
  std::string_view base = (slash == std::string_view::npos) ? path : path.substr(slash + 1);
  return base.find("flutter") != std::string_view::npos ||
         base.find("conscrypt") != std::string_view::npos ||
         base.find("boringssl") != std::string_view::npos ||
         base.find("cronet") != std::string_view::npos;
}

struct PhdrCandidate {
  uintptr_t fbase = 0;
  std::string path;
  std::vector<ScanRegion> exec_regions;
  std::vector<ScanRegion> ro_regions;
};

int collect_candidates_cb(struct dl_phdr_info* info, size_t /*size*/, void* data) {
  if (info == nullptr || info->dlpi_name == nullptr || info->dlpi_phdr == nullptr) return 0;
  std::string_view path(info->dlpi_name);
  if (!should_scan_library_path(path)) return 0;

  uintptr_t fbase = static_cast<uintptr_t>(info->dlpi_addr);
  if (fbase == 0) return 0;

  const uintptr_t self_addr = reinterpret_cast<uintptr_t>(&collect_candidates_cb);
  for (size_t i = 0; i < info->dlpi_phnum; ++i) {
    const ElfW(Phdr)& ph = info->dlpi_phdr[i];
    if (ph.p_type != PT_LOAD || ph.p_memsz == 0) continue;
    uintptr_t seg_start = fbase + static_cast<uintptr_t>(ph.p_vaddr);
    uintptr_t seg_end = seg_start + static_cast<uintptr_t>(ph.p_memsz);
    if (seg_end > seg_start && self_addr >= seg_start && self_addr < seg_end) return 0;
  }

  auto* out = static_cast<std::vector<PhdrCandidate>*>(data);
  PhdrCandidate cand;
  cand.fbase = fbase;
  cand.path.assign(path.data(), path.size());

  size_t total_mapped = 0;
  for (size_t i = 0; i < info->dlpi_phnum; ++i) {
    const ElfW(Phdr)& ph = info->dlpi_phdr[i];
    if (ph.p_type != PT_LOAD || ph.p_filesz == 0) continue;
    size_t sz = static_cast<size_t>(ph.p_filesz);
    total_mapped += sz;
    if (total_mapped > kMaxScanLibSize) return 0;
    uintptr_t start = fbase + static_cast<uintptr_t>(ph.p_vaddr);
    ScanRegion reg{reinterpret_cast<const uint8_t*>(start), sz, static_cast<uint64_t>(start)};
    if ((ph.p_flags & (PF_R | PF_X)) == (PF_R | PF_X)) {
      cand.exec_regions.push_back(reg);
    } else if ((ph.p_flags & PF_R) != 0 && (ph.p_flags & PF_W) == 0 && (ph.p_flags & PF_X) == 0) {
      cand.ro_regions.push_back(reg);
    }
  }
  if (!cand.exec_regions.empty()) {
    out->push_back(std::move(cand));
  }
  return 0;
}

bool fast_has_boringssl_markers(const std::vector<ScanRegion>& ro_regions) {
  return !find_exact_cstrings(ro_regions, "ssl_client").empty() &&
         !find_exact_cstrings(ro_regions, "ssl_server").empty();
}
#endif

}  // namespace

int scan_and_hook_static_boringssl() {
#if !defined(__aarch64__) && !defined(__x86_64__)
  return -1;
#else
  std::vector<PhdrCandidate> candidates;
  xdl_iterate_phdr(&collect_candidates_cb, &candidates, XDL_DEFAULT);

  auto& st = static_tls_state();
  int newly_hooked = 0;
  for (const auto& cand : candidates) {
    {
      std::lock_guard<std::mutex> lock(st.mu);
      if (st.scanned_fbases.find(cand.fbase) != st.scanned_fbases.end()) continue;
      st.scanned_fbases.insert(cand.fbase);
    }

    // Fast pre-filter: check dynamic symbol first, then string markers in rodata.
    void* target_addr = nullptr;
    void* handle = xdl_open(cand.path.c_str(), XDL_DEFAULT);
    if (handle != nullptr) {
      target_addr = xdl_sym(handle, "ssl_crypto_x509_session_verify_cert_chain", nullptr);
      xdl_close(handle);
    }

    if (target_addr == nullptr) {
      if (!fast_has_boringssl_markers(cand.ro_regions)) {
        continue;  // Sub-millisecond skip for unrelated app libraries.
      }
#if defined(__aarch64__)
      StaticTlsScanResult scan = scan_arm64_static_boringssl(cand.exec_regions, cand.ro_regions);
#elif defined(__x86_64__)
      StaticTlsScanResult scan = scan_x86_64_static_boringssl(cand.exec_regions, cand.ro_regions);
#endif
      if (scan.unique_match && scan.func_vaddr != 0) {
        target_addr = reinterpret_cast<void*>(static_cast<uintptr_t>(scan.func_vaddr));
        ST_LOGI("Uniquely located static BoringSSL verify in %s at %p", cand.path.c_str(), target_addr);
      } else {
        ST_LOGW("Static BoringSSL markers found in %s but pattern ambiguous/missed (candidates=%zu)",
                cand.path.c_str(), scan.candidate_count);
        report_runtime_event(EventType::kStaticTlsPatternMiss, static_cast<uint32_t>(scan.candidate_count));
        continue;
      }
    }

    std::lock_guard<std::mutex> lock(st.mu);
    if (g_hooked_slot_count >= kMaxStaticTlsSlots) {
      ST_LOGW("Static TLS hook slot table full; skipping %s", cand.path.c_str());
      continue;
    }
    size_t slot = g_hooked_slot_count;
    FnStaticBoringSslVerify proxy = get_static_proxy(slot);
    void* orig = nullptr;
    if (!install_inline_hook_64(target_addr, reinterpret_cast<void*>(proxy), &orig) || orig == nullptr) {
      ST_LOGW("Fail-closed inline hook declined for %s at %p", cand.path.c_str(), target_addr);
      report_runtime_event(EventType::kStaticTlsPatternMiss, 99);
      continue;
    }
    g_orig_static_verify[slot] = reinterpret_cast<FnStaticBoringSslVerify>(orig);
    ++g_hooked_slot_count;
    ++newly_hooked;
    ST_LOGI("Hooked static BoringSSL in %s (slot=%zu)", cand.path.c_str(), slot);
  }
  return newly_hooked;
#endif
}

void prune_unloaded_static_tls_fbases(const std::unordered_set<uintptr_t>& live_bases) {
  auto& st = static_tls_state();
  std::lock_guard<std::mutex> lock(st.mu);
  for (auto it = st.scanned_fbases.begin(); it != st.scanned_fbases.end();) {
    if (live_bases.find(*it) == live_bases.end()) {
      it = st.scanned_fbases.erase(it);
    } else {
      ++it;
    }
  }
}

#endif  // __ANDROID__

}  // namespace axiom
