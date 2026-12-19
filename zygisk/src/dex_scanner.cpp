#include "dex_scanner.h"

#include <algorithm>
#include <charconv>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_set>
#include <zlib.h>

#include "config_parser.h"

namespace axiom {

namespace {

constexpr std::string_view kOkHttpPinNeedle = "Certificate pinning failure!";
constexpr size_t kMaxDexCacheFileBytes = 4096;
constexpr size_t kMaxApkFileBytes = 512U * 1024U * 1024U;  // 512 MiB sanity cap

int64_t steady_now_ms() {
  using namespace std::chrono;
  return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

bool past_deadline(int64_t deadline_ms) {
  return deadline_ms > 0 && steady_now_ms() >= deadline_ms;
}

uint16_t read_le16(const uint8_t* p) {
  return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint32_t read_le32(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

// Strict bounds-checked ULEB128 decoder (max 5 bytes for uint32_t).
bool read_uleb128(const uint8_t* data, size_t len, size_t* off, uint32_t* out) {
  uint32_t result = 0;
  for (int i = 0; i < 5; ++i) {
    if (*off >= len) return false;
    uint8_t b = data[(*off)++];
    if (i == 4 && (b & 0xF0U) != 0) return false;  // overflow > 32 bits
    result |= static_cast<uint32_t>(b & 0x7FU) << (i * 7);
    if ((b & 0x80U) == 0) {
      *out = result;
      return true;
    }
  }
  return false;
}

struct DexView {
  const uint8_t* data = nullptr;
  size_t len = 0;
  uint32_t string_ids_size = 0;
  uint32_t string_ids_off = 0;
  uint32_t type_ids_size = 0;
  uint32_t type_ids_off = 0;
  uint32_t proto_ids_size = 0;
  uint32_t proto_ids_off = 0;
  uint32_t method_ids_size = 0;
  uint32_t method_ids_off = 0;
  uint32_t class_defs_size = 0;
  uint32_t class_defs_off = 0;

  bool parse_header(const uint8_t* buf, size_t size) {
    if (buf == nullptr || size < 0x70) return false;
    // Validate magic: "dex\n0XX\0"
    if (buf[0] != 'd' || buf[1] != 'e' || buf[2] != 'x' || buf[3] != '\n' || buf[7] != '\0') {
      return false;
    }
    if (buf[4] != '0' || buf[5] < '3' || buf[5] > '4' || buf[6] < '0' || buf[6] > '9') {
      return false;
    }
    uint32_t file_size = read_le32(buf + 0x20);
    uint32_t header_size = read_le32(buf + 0x24);
    uint32_t endian_tag = read_le32(buf + 0x28);
    if (endian_tag != 0x12345678U || header_size < 0x70 || file_size < 0x70 || file_size > size) {
      return false;
    }

    data = buf;
    len = file_size;
    string_ids_size = read_le32(buf + 0x38);
    string_ids_off = read_le32(buf + 0x3C);
    type_ids_size = read_le32(buf + 0x40);
    type_ids_off = read_le32(buf + 0x44);
    proto_ids_size = read_le32(buf + 0x48);
    proto_ids_off = read_le32(buf + 0x4C);
    method_ids_size = read_le32(buf + 0x58);
    method_ids_off = read_le32(buf + 0x5C);
    class_defs_size = read_le32(buf + 0x60);
    class_defs_off = read_le32(buf + 0x64);

    auto valid_table = [this](uint32_t count, uint32_t off, size_t elem_sz) -> bool {
      if (count == 0) return true;
      uint64_t bytes = static_cast<uint64_t>(count) * elem_sz;
      return off <= len && bytes <= len - off;
    };
    return valid_table(string_ids_size, string_ids_off, 4) &&
           valid_table(type_ids_size, type_ids_off, 4) &&
           valid_table(proto_ids_size, proto_ids_off, 12) &&
           valid_table(method_ids_size, method_ids_off, 8) &&
           valid_table(class_defs_size, class_defs_off, 32);
  }

  bool get_string(uint32_t idx, std::string_view* out) const {
    if (idx >= string_ids_size) return false;
    uint32_t data_off = read_le32(data + string_ids_off + static_cast<size_t>(idx) * 4);
    if (data_off >= len) return false;
    size_t pos = data_off;
    uint32_t utf16_len = 0;
    if (!read_uleb128(data, len, &pos, &utf16_len)) return false;
    (void)utf16_len;
    // Scan until NUL terminator (bounded by remaining DEX bytes, capped at 4096 for identifiers/messages).
    size_t max_scan = std::min(len - pos, static_cast<size_t>(4096));
    const void* nul = std::memchr(data + pos, 0, max_scan);
    if (nul == nullptr) return false;
    size_t byte_len = static_cast<size_t>(static_cast<const uint8_t*>(nul) - (data + pos));
    *out = std::string_view(reinterpret_cast<const char*>(data + pos), byte_len);
    return true;
  }

  bool get_type_descriptor(uint32_t type_idx, std::string_view* out) const {
    if (type_idx >= type_ids_size) return false;
    uint32_t str_idx = read_le32(data + type_ids_off + static_cast<size_t>(type_idx) * 4);
    return get_string(str_idx, out);
  }
};

// Returns Dalvik instruction width in 16-bit code units (or 0 on invalid/unknown).
// Reference: https://source.android.com/docs/core/runtime/dalvik-bytecode
size_t dalvik_insn_width(const uint8_t* insns, size_t insn_units, size_t pos) {
  if (pos >= insn_units) return 0;
  uint16_t unit0 = read_le16(insns + pos * 2);
  uint8_t op = static_cast<uint8_t>(unit0 & 0xFFU);

  // Handle nop (0x00) and switch / array pseudo-instruction payloads.
  if (op == 0x00) {
    uint8_t hi = static_cast<uint8_t>(unit0 >> 8);
    if (hi == 0x00) return 1;
    if (hi == 0x01) {  // packed-switch-payload
      if (pos + 2 > insn_units) return 0;
      uint16_t size = read_le16(insns + (pos + 1) * 2);
      return static_cast<size_t>(size) * 2 + 4;
    }
    if (hi == 0x02) {  // sparse-switch-payload
      if (pos + 2 > insn_units) return 0;
      uint16_t size = read_le16(insns + (pos + 1) * 2);
      return static_cast<size_t>(size) * 4 + 2;
    }
    if (hi == 0x03) {  // fill-array-data-payload
      if (pos + 4 > insn_units) return 0;
      uint16_t elem_width = read_le16(insns + (pos + 1) * 2);
      uint32_t count = read_le32(insns + (pos + 2) * 2);
      uint64_t bytes = static_cast<uint64_t>(elem_width) * count;
      if (bytes > 16U * 1024U * 1024U) return 0;
      return static_cast<size_t>((bytes + 1) / 2) + 4;
    }
    return 1;
  }

  // Standard fixed instruction widths (1, 2, 3, or 5 code units) for Dalvik opcodes 0x00..0xFF.
  static constexpr uint8_t kWidths[256] = {
      // 0x00..0x0F
      1, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 1, 1, 1, 1, 1,
      // 0x10..0x1F
      1, 1, 1, 2, 3, 2, 2, 3, 5, 2, 2, 3, 2, 1, 1, 2,
      // 0x20..0x2F
      2, 1, 2, 2, 3, 3, 3, 1, 1, 2, 3, 3, 3, 2, 2, 2,
      // 0x30..0x3F
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1,
      // 0x40..0x4F
      1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
      // 0x50..0x5F
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
      // 0x60..0x6F
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3,
      // 0x70..0x7F
      3, 3, 3, 1, 3, 3, 3, 3, 3, 1, 1, 1, 1, 1, 1, 1,
      // 0x80..0x8F
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      // 0x90..0x9F
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
      // 0xA0..0xAF
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
      // 0xB0..0xBF
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      // 0xC0..0xCF
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      // 0xD0..0xDF
      2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
      // 0xE0..0xEF
      2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
      // 0xF0..0xFF
      1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 4, 3, 3, 2, 2,
  };
  return kWidths[op];
}

bool code_item_references_string(const DexView& dex,
                                 uint32_t code_off,
                                 const std::unordered_set<uint32_t>& target_strings) {
  if (code_off == 0 || code_off + 16 > dex.len) return false;
  uint32_t insns_size = read_le32(dex.data + code_off + 12);
  if (insns_size == 0 || insns_size > (dex.len - code_off - 16) / 2) return false;
  const uint8_t* insns = dex.data + code_off + 16;

  size_t pos = 0;
  while (pos < insns_size) {
    uint16_t unit0 = read_le16(insns + pos * 2);
    uint8_t op = static_cast<uint8_t>(unit0 & 0xFFU);
    if (op == 0x1A && pos + 2 <= insns_size) {  // const-string vAA, string@BBBB
      uint32_t sidx = read_le16(insns + (pos + 1) * 2);
      if (target_strings.find(sidx) != target_strings.end()) return true;
    } else if (op == 0x1B && pos + 3 <= insns_size) {  // const-string/jumbo vAA, string@BBBBBBBB
      uint32_t sidx = read_le32(insns + (pos + 1) * 2);
      if (target_strings.find(sidx) != target_strings.end()) return true;
    }
    size_t w = dalvik_insn_width(insns, insns_size, pos);
    if (w == 0 || w > insns_size - pos) break;
    pos += w;
  }
  return false;
}

bool descriptor_to_java_class(std::string_view desc, std::string* out) {
  if (desc.size() < 3 || desc.front() != 'L' || desc.back() != ';') return false;
  out->clear();
  out->reserve(desc.size() - 2);
  for (size_t i = 1; i + 1 < desc.size(); ++i) {
    char c = desc[i];
    if (c == '/') {
      out->push_back('.');
    } else {
      out->push_back(c);
    }
  }
  return is_valid_dex_identifier(*out, true);
}

bool classify_pin_param1(std::string_view param1, OkHttpPinMethodKind* kind_out) {
  if (param1 == "Ljava/util/List;") {
    *kind_out = OkHttpPinMethodKind::kList;
    return true;
  }
  if (param1 == "[Ljava/security/cert/Certificate;") {
    *kind_out = OkHttpPinMethodKind::kCertArray;
    return true;
  }
  if (param1 == "Lkotlin/jvm/functions/Function0;") {
    *kind_out = OkHttpPinMethodKind::kFunction0;
    return true;
  }
  // R8/ProGuard may obfuscate kotlin.jvm.functions.Function0 to an app class (e.g. La/b/f;).
  // Reject well-known non-callable JDK / Android value types to prevent false matches.
  if (param1.size() >= 3 && param1.front() == 'L' && param1.back() == ';') {
    if (param1.rfind("Ljava/", 0) == 0 || param1.rfind("Ljavax/", 0) == 0 ||
        param1.rfind("Landroid/", 0) == 0) {
      return false;
    }
    *kind_out = OkHttpPinMethodKind::kFunction0;
    return true;
  }
  return false;
}

bool match_method_signature(const DexView& dex,
                            uint32_t method_idx,
                            std::string* method_name_out,
                            std::string* param1_desc_out,
                            OkHttpPinMethodKind* kind_out) {
  if (method_idx >= dex.method_ids_size) return false;
  const uint8_t* mitem = dex.data + dex.method_ids_off + static_cast<size_t>(method_idx) * 8;
  uint16_t proto_idx = read_le16(mitem + 2);
  uint32_t name_idx = read_le32(mitem + 4);
  if (proto_idx >= dex.proto_ids_size) return false;

  const uint8_t* pitem = dex.data + dex.proto_ids_off + static_cast<size_t>(proto_idx) * 12;
  uint32_t return_type_idx = read_le32(pitem + 4);
  uint32_t params_off = read_le32(pitem + 8);
  if (params_off == 0 || params_off + 4 > dex.len) return false;

  std::string_view ret_desc;
  if (!dex.get_type_descriptor(return_type_idx, &ret_desc) || ret_desc != "V") return false;

  uint32_t param_count = read_le32(dex.data + params_off);
  if (param_count != 2) return false;
  if (params_off + 4 + 4 > dex.len) return false;

  uint16_t p0_idx = read_le16(dex.data + params_off + 4);
  uint16_t p1_idx = read_le16(dex.data + params_off + 6);
  std::string_view p0_desc;
  std::string_view p1_desc;
  if (!dex.get_type_descriptor(p0_idx, &p0_desc) || p0_desc != "Ljava/lang/String;") return false;
  if (!dex.get_type_descriptor(p1_idx, &p1_desc)) return false;
  if (!classify_pin_param1(p1_desc, kind_out)) return false;

  std::string_view mname;
  if (!dex.get_string(name_idx, &mname) || !is_valid_dex_identifier(mname, false)) return false;
  if (mname == "<init>" || mname == "<clinit>") return false;

  method_name_out->assign(mname.data(), mname.size());
  param1_desc_out->assign(p1_desc.data(), p1_desc.size());
  return true;
}

bool is_root_classes_dex_name(std::string_view name) {
  if (name == "classes.dex") return true;
  if (name.size() < 12 || name.size() > 20) return false;
  if (name.rfind("classes", 0) != 0) return false;
  if (name.substr(name.size() - 4) != ".dex") return false;
  std::string_view digits = name.substr(7, name.size() - 11);
  if (digits.empty() || digits[0] == '0') return false;
  for (char c : digits) {
    if (c < '0' || c > '9') return false;
  }
  return true;
}

bool inflate_raw_deflate(const uint8_t* src,
                         size_t src_len,
                         size_t expected_uncompressed,
                         std::vector<uint8_t>* out) {
  if (expected_uncompressed == 0 || expected_uncompressed > kMaxDexBytesPerEntry) return false;
  out->assign(expected_uncompressed, 0);

  z_stream zs{};
  zs.next_in = const_cast<Bytef*>(src);
  zs.avail_in = static_cast<uInt>(src_len);
  zs.next_out = out->data();
  zs.avail_out = static_cast<uInt>(expected_uncompressed);

  if (inflateInit2(&zs, -MAX_WBITS) != Z_OK) return false;
  int rc = inflate(&zs, Z_FINISH);
  size_t total = zs.total_out;
  inflateEnd(&zs);
  if (rc != Z_STREAM_END || total != expected_uncompressed) {
    out->clear();
    return false;
  }
  return true;
}

bool read_exact_at(int fd, uint64_t offset, void* dst, size_t len) {
  uint8_t* p = static_cast<uint8_t*>(dst);
  size_t rem = len;
  uint64_t off = offset;
  while (rem > 0) {
    ssize_t n = pread(fd, p, rem, static_cast<off_t>(off));
    if (n <= 0) return false;
    p += n;
    off += static_cast<uint64_t>(n);
    rem -= static_cast<size_t>(n);
  }
  return true;
}

template <typename T>
bool parse_int_strict(std::string_view s, T* out) {
  if (s.empty()) return false;
  T val = 0;
  auto [ptr, ec] = std::from_chars(s.data(), s.data() + s.size(), val);
  if (ec != std::errc{} || ptr != s.data() + s.size()) return false;
  *out = val;
  return true;
}

}  // namespace

bool is_valid_dex_identifier(std::string_view s, bool allow_dots) {
  if (s.empty() || s.size() > 192) return false;
  for (char c : s) {
    bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
              c == '_' || c == '$' || (allow_dots && c == '.');
    if (!ok) return false;
  }
  if (allow_dots && (s.front() == '.' || s.back() == '.')) return false;
  return true;
}

bool is_valid_dex_descriptor(std::string_view s) {
  if (s.empty() || s.size() > 192) return false;
  for (char c : s) {
    bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
              c == '_' || c == '$' || c == '/' || c == ';' || c == '[';
    if (!ok) return false;
  }
  return true;
}

DexScanResult scan_dex_bytes_for_okhttp_pinner(const uint8_t* data,
                                               size_t len,
                                               int64_t deadline_steady_ms,
                                               size_t max_candidates) {
  DexScanResult res;
  DexView dex;
  if (!dex.parse_header(data, len)) return res;
  res.dex_files_scanned = 1;

  // Step 1: Fast string table scan for "Certificate pinning failure!".
  std::unordered_set<uint32_t> target_strings;
  for (uint32_t i = 0; i < dex.string_ids_size; ++i) {
    if ((i & 0x3FFU) == 0 && past_deadline(deadline_steady_ms)) {
      res.timed_out = true;
      return res;
    }
    std::string_view s;
    if (!dex.get_string(i, &s)) continue;
    if (s.find(kOkHttpPinNeedle) != std::string_view::npos) {
      target_strings.insert(i);
    }
  }
  if (target_strings.empty()) return res;

  // Step 2: Walk class definitions looking for classes/methods referencing the target string.
  for (uint32_t c = 0; c < dex.class_defs_size; ++c) {
    if ((c & 0x1FU) == 0 && past_deadline(deadline_steady_ms)) {
      res.timed_out = true;
      return res;
    }
    if (res.candidates.size() >= max_candidates) break;

    const uint8_t* cdef = dex.data + dex.class_defs_off + static_cast<size_t>(c) * 32;
    uint32_t class_idx = read_le32(cdef + 0);
    uint32_t class_data_off = read_le32(cdef + 24);
    if (class_data_off == 0 || class_data_off >= dex.len) continue;

    size_t pos = class_data_off;
    uint32_t static_fields = 0;
    uint32_t instance_fields = 0;
    uint32_t direct_methods = 0;
    uint32_t virtual_methods = 0;
    if (!read_uleb128(dex.data, dex.len, &pos, &static_fields) ||
        !read_uleb128(dex.data, dex.len, &pos, &instance_fields) ||
        !read_uleb128(dex.data, dex.len, &pos, &direct_methods) ||
        !read_uleb128(dex.data, dex.len, &pos, &virtual_methods)) {
      continue;
    }
    if (direct_methods + virtual_methods == 0 || direct_methods > 65536 || virtual_methods > 65536) {
      continue;
    }

    // Skip static & instance fields (2 ULEB128 values per field).
    uint32_t skip_fields = static_fields + instance_fields;
    bool fields_ok = true;
    for (uint32_t f = 0; f < skip_fields; ++f) {
      uint32_t dummy = 0;
      if (!read_uleb128(dex.data, dex.len, &pos, &dummy) ||
          !read_uleb128(dex.data, dex.len, &pos, &dummy)) {
        fields_ok = false;
        break;
      }
    }
    if (!fields_ok) continue;

    struct MethodEntry {
      uint32_t method_idx;
      uint32_t code_off;
    };
    std::vector<MethodEntry> methods;
    methods.reserve(direct_methods + virtual_methods);

    bool methods_ok = true;
    for (int pass = 0; pass < 2 && methods_ok; ++pass) {
      uint32_t count = (pass == 0) ? direct_methods : virtual_methods;
      uint32_t cur_idx = 0;
      for (uint32_t m = 0; m < count; ++m) {
        uint32_t diff = 0;
        uint32_t flags = 0;
        uint32_t code_off = 0;
        if (!read_uleb128(dex.data, dex.len, &pos, &diff) ||
            !read_uleb128(dex.data, dex.len, &pos, &flags) ||
            !read_uleb128(dex.data, dex.len, &pos, &code_off)) {
          methods_ok = false;
          break;
        }
        cur_idx += diff;
        if (code_off != 0) {
          methods.push_back({cur_idx, code_off});
        }
      }
    }
    if (!methods_ok || methods.empty()) continue;

    bool class_has_needle = false;
    std::vector<DexPinCandidate> direct_hits;
    std::vector<DexPinCandidate> same_class_sig_hits;
    std::string class_name;
    bool class_name_loaded = false;

    auto ensure_class_name = [&]() -> bool {
      if (class_name_loaded) return !class_name.empty();
      class_name_loaded = true;
      std::string_view cdesc;
      if (!dex.get_type_descriptor(class_idx, &cdesc)) return false;
      return descriptor_to_java_class(cdesc, &class_name);
    };

    for (const auto& m : methods) {
      bool refs_needle = code_item_references_string(dex, m.code_off, target_strings);
      if (refs_needle) class_has_needle = true;

      std::string mname;
      std::string p1_desc;
      OkHttpPinMethodKind kind = OkHttpPinMethodKind::kList;
      if (match_method_signature(dex, m.method_idx, &mname, &p1_desc, &kind)) {
        if (!ensure_class_name()) break;
        DexPinCandidate cand{class_name, std::move(mname), std::move(p1_desc), kind};
        if (refs_needle) {
          direct_hits.push_back(std::move(cand));
        } else {
          same_class_sig_hits.push_back(std::move(cand));
        }
      }
    }

    if (!class_has_needle) continue;

    auto push_unique = [&](DexPinCandidate&& cand) {
      if (res.candidates.size() >= max_candidates) return;
      if (std::find(res.candidates.begin(), res.candidates.end(), cand) == res.candidates.end()) {
        res.candidates.push_back(std::move(cand));
      }
    };
    for (auto& hit : direct_hits) push_unique(std::move(hit));
    for (auto& hit : same_class_sig_hits) push_unique(std::move(hit));
  }

  return res;
}

DexScanResult scan_apk_paths_for_okhttp_pinner(const std::vector<std::string>& apk_paths,
                                               int timeout_ms,
                                               size_t max_candidates) {
  DexScanResult total;
  int64_t deadline = (timeout_ms > 0) ? (steady_now_ms() + timeout_ms) : 0;

  for (const std::string& apk_path : apk_paths) {
    if (past_deadline(deadline)) {
      total.timed_out = true;
      break;
    }
    if (total.candidates.size() >= max_candidates) break;

    int fd = open(apk_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) continue;
    struct stat st{};
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 22 ||
        static_cast<uint64_t>(st.st_size) > kMaxApkFileBytes) {
      close(fd);
      continue;
    }
    uint64_t file_size = static_cast<uint64_t>(st.st_size);

    // Search tail (up to 65557 bytes) for ZIP End of Central Directory signature 0x06054b50.
    size_t tail_len = static_cast<size_t>(std::min<uint64_t>(file_size, 65557));
    std::vector<uint8_t> tail(tail_len);
    if (!read_exact_at(fd, file_size - tail_len, tail.data(), tail_len)) {
      close(fd);
      continue;
    }

    size_t eocd_pos = std::string::npos;
    for (size_t i = tail_len - 22;; --i) {
      if (read_le32(tail.data() + i) == 0x06054B50U) {
        uint16_t comment_len = read_le16(tail.data() + i + 20);
        if (i + 22 + comment_len == tail_len) {
          eocd_pos = i;
          break;
        }
      }
      if (i == 0) break;
    }
    if (eocd_pos == std::string::npos) {
      close(fd);
      continue;
    }

    uint16_t cd_entries = read_le16(tail.data() + eocd_pos + 10);
    uint32_t cd_size = read_le32(tail.data() + eocd_pos + 12);
    uint32_t cd_off = read_le32(tail.data() + eocd_pos + 16);
    if (cd_size == 0 || cd_size > 16U * 1024U * 1024U ||
        static_cast<uint64_t>(cd_off) + cd_size > file_size) {
      close(fd);
      continue;
    }

    std::vector<uint8_t> cd(cd_size);
    if (!read_exact_at(fd, cd_off, cd.data(), cd_size)) {
      close(fd);
      continue;
    }

    size_t pos = 0;
    for (uint16_t e = 0; e < cd_entries && pos + 46 <= cd.size(); ++e) {
      if (past_deadline(deadline)) {
        total.timed_out = true;
        break;
      }
      if (total.candidates.size() >= max_candidates) break;

      if (read_le32(cd.data() + pos) != 0x02014B50U) break;
      uint16_t method = read_le16(cd.data() + pos + 10);
      uint32_t comp_size = read_le32(cd.data() + pos + 20);
      uint32_t uncomp_size = read_le32(cd.data() + pos + 24);
      uint16_t name_len = read_le16(cd.data() + pos + 28);
      uint16_t extra_len = read_le16(cd.data() + pos + 30);
      uint16_t comment_len = read_le16(cd.data() + pos + 32);
      uint32_t lfh_off = read_le32(cd.data() + pos + 42);

      size_t next_pos = pos + 46 + name_len + extra_len + comment_len;
      if (next_pos > cd.size()) break;
      std::string_view name(reinterpret_cast<const char*>(cd.data() + pos + 46), name_len);
      pos = next_pos;

      if (!is_root_classes_dex_name(name)) continue;
      if (method != 0 && method != 8) continue;
      if (uncomp_size < 0x70 || uncomp_size > kMaxDexBytesPerEntry) continue;
      if (comp_size > kMaxDexBytesPerEntry) continue;
      if (static_cast<uint64_t>(lfh_off) + 30 > file_size) continue;

      uint8_t lfh[30];
      if (!read_exact_at(fd, lfh_off, lfh, sizeof(lfh))) continue;
      if (read_le32(lfh) != 0x04034B50U) continue;
      uint16_t lfh_name_len = read_le16(lfh + 26);
      uint16_t lfh_extra_len = read_le16(lfh + 28);
      uint64_t data_off = static_cast<uint64_t>(lfh_off) + 30 + lfh_name_len + lfh_extra_len;
      uint32_t read_sz = (method == 0) ? uncomp_size : comp_size;
      if (data_off + read_sz > file_size) continue;

      std::vector<uint8_t> raw(read_sz);
      if (!read_exact_at(fd, data_off, raw.data(), read_sz)) continue;

      std::vector<uint8_t> dex_buf;
      const uint8_t* dex_ptr = nullptr;
      size_t dex_len = 0;
      if (method == 0) {
        dex_ptr = raw.data();
        dex_len = raw.size();
      } else {
        if (!inflate_raw_deflate(raw.data(), raw.size(), uncomp_size, &dex_buf)) continue;
        dex_ptr = dex_buf.data();
        dex_len = dex_buf.size();
      }

      DexScanResult one = scan_dex_bytes_for_okhttp_pinner(
          dex_ptr, dex_len, deadline, max_candidates - total.candidates.size());
      total.dex_files_scanned += one.dex_files_scanned;
      for (auto& cand : one.candidates) {
        if (std::find(total.candidates.begin(), total.candidates.end(), cand) == total.candidates.end()) {
          total.candidates.push_back(std::move(cand));
        }
      }
      if (one.timed_out) {
        total.timed_out = true;
        break;
      }
    }
    close(fd);
  }
  return total;
}

DexScanResult scan_apk_file_for_okhttp_pinner(const std::string& apk_path,
                                              int timeout_ms,
                                              size_t max_candidates) {
  return scan_apk_paths_for_okhttp_pinner({apk_path}, timeout_ms, max_candidates);
}

std::string serialize_dex_candidates_wire(const std::vector<DexPinCandidate>& candidates) {
  std::string out;
  size_t count = 0;
  for (const auto& c : candidates) {
    if (count >= kMaxDexScanCandidates) break;
    if (!is_valid_dex_identifier(c.class_name, true) ||
        !is_valid_dex_identifier(c.method_name, false) ||
        !is_valid_dex_descriptor(c.param1_desc)) {
      continue;
    }
    out += c.class_name;
    out.push_back('|');
    out += c.method_name;
    out.push_back('|');
    out += std::to_string(static_cast<unsigned>(c.kind));
    out.push_back('|');
    out += c.param1_desc;
    out.push_back('\n');
    ++count;
  }
  return out;
}

bool parse_dex_candidates_wire(std::string_view text, std::vector<DexPinCandidate>* out) {
  out->clear();
  if (text.size() > kMaxDexCacheFileBytes) return false;
  if (text.find('\0') != std::string_view::npos) return false;
  size_t pos = 0;
  while (pos < text.size()) {
    size_t nl = text.find('\n', pos);
    std::string_view line =
        (nl == std::string_view::npos) ? text.substr(pos) : text.substr(pos, nl - pos);
    pos = (nl == std::string_view::npos) ? text.size() : nl + 1;
    if (!line.empty() && line.back() == '\r') line.remove_suffix(1);
    if (line.empty()) continue;

    size_t b1 = line.find('|');
    if (b1 == std::string_view::npos) return false;
    size_t b2 = line.find('|', b1 + 1);
    if (b2 == std::string_view::npos) return false;
    size_t b3 = line.find('|', b2 + 1);
    if (b3 == std::string_view::npos) return false;
    if (line.find('|', b3 + 1) != std::string_view::npos) return false;

    std::string_view cls = line.substr(0, b1);
    std::string_view meth = line.substr(b1 + 1, b2 - b1 - 1);
    std::string_view kind_s = line.substr(b2 + 1, b3 - b2 - 1);
    std::string_view p1 = line.substr(b3 + 1);
    uint32_t kind_u = 0;
    if (!is_valid_dex_identifier(cls, true) || !is_valid_dex_identifier(meth, false) ||
        !is_valid_dex_descriptor(p1) || !parse_int_strict(kind_s, &kind_u) ||
        kind_u < 1 || kind_u > 3) {
      return false;
    }
    if (out->size() >= kMaxDexScanCandidates) break;
    out->push_back({std::string(cls), std::string(meth), std::string(p1),
                    static_cast<OkHttpPinMethodKind>(kind_u)});
  }
  return true;
}

std::string serialize_dex_cache_file(std::string_view package_name,
                                     int64_t version_code,
                                     int64_t apk_mtime,
                                     const std::vector<DexPinCandidate>& candidates) {
  std::string out;
  out += "version=1\n";
  out += "package=" + std::string(package_name) + "\n";
  out += "version_code=" + std::to_string(version_code) + "\n";
  out += "apk_mtime=" + std::to_string(apk_mtime) + "\n";
  std::string wire = serialize_dex_candidates_wire(candidates);
  std::string_view wire_sv(wire);
  size_t pos = 0;
  while (pos < wire_sv.size()) {
    size_t nl = wire_sv.find('\n', pos);
    std::string_view line =
        (nl == std::string_view::npos) ? wire_sv.substr(pos) : wire_sv.substr(pos, nl - pos);
    pos = (nl == std::string_view::npos) ? wire_sv.size() : nl + 1;
    if (!line.empty()) {
      out += "entry=" + std::string(line) + "\n";
    }
  }
  return out;
}

bool parse_dex_cache_file(std::string_view text,
                          std::string_view expected_package,
                          int64_t expected_version_code,
                          int64_t expected_apk_mtime,
                          std::vector<DexPinCandidate>* candidates_out) {
  candidates_out->clear();
  if (text.empty() || text.size() > kMaxDexCacheFileBytes) return false;
  if (text.find('\0') != std::string_view::npos) return false;
  if (!is_valid_package_name(expected_package)) return false;

  bool seen_ver = false;
  bool seen_pkg = false;
  bool seen_vc = false;
  bool seen_mtime = false;
  std::string wire_accum;

  size_t pos = 0;
  while (pos < text.size()) {
    size_t nl = text.find('\n', pos);
    std::string_view line =
        (nl == std::string_view::npos) ? text.substr(pos) : text.substr(pos, nl - pos);
    pos = (nl == std::string_view::npos) ? text.size() : nl + 1;
    if (!line.empty() && line.back() == '\r') line.remove_suffix(1);
    if (line.empty()) continue;

    size_t eq = line.find('=');
    if (eq == std::string_view::npos || eq == 0) return false;
    std::string_view k = line.substr(0, eq);
    std::string_view v = line.substr(eq + 1);

    if (k == "version") {
      if (v != "1") return false;
      seen_ver = true;
    } else if (k == "package") {
      if (v != expected_package) return false;
      seen_pkg = true;
    } else if (k == "version_code") {
      int64_t vc = 0;
      if (!parse_int_strict(v, &vc) || vc != expected_version_code) return false;
      seen_vc = true;
    } else if (k == "apk_mtime") {
      int64_t mt = 0;
      if (!parse_int_strict(v, &mt) || mt != expected_apk_mtime) return false;
      seen_mtime = true;
    } else if (k == "entry") {
      wire_accum.append(v.data(), v.size());
      wire_accum.push_back('\n');
    } else {
      return false;
    }
  }

  if (!seen_ver || !seen_pkg || !seen_vc || !seen_mtime) return false;
  return parse_dex_candidates_wire(wire_accum, candidates_out);
}

}  // namespace axiom
