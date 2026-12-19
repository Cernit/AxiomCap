#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace axiom {

enum class OkHttpPinMethodKind : uint8_t {
  kList = 1,       // (Ljava/lang/String;Ljava/util/List;)V
  kFunction0 = 2,  // (Ljava/lang/String;Lkotlin/jvm/functions/Function0;)V or obfuscated callable
  kCertArray = 3,  // (Ljava/lang/String;[Ljava/security/cert/Certificate;)V
};

struct DexPinCandidate {
  std::string class_name;   // Java dot form, e.g. "a.b.c"
  std::string method_name;  // Method name, e.g. "check$okhttp" or "a"
  std::string param1_desc;  // DEX descriptor of 2nd param, e.g. "Ljava/util/List;"
  OkHttpPinMethodKind kind = OkHttpPinMethodKind::kList;

  bool operator==(const DexPinCandidate& o) const {
    return class_name == o.class_name && method_name == o.method_name &&
           param1_desc == o.param1_desc && kind == o.kind;
  }
};

struct DexScanResult {
  std::vector<DexPinCandidate> candidates;
  bool timed_out = false;
  size_t dex_files_scanned = 0;
};

inline constexpr int kDefaultDexScanTimeoutMs = 300;
inline constexpr size_t kMaxDexScanCandidates = 8;
inline constexpr size_t kMaxDexBytesPerEntry = 32U * 1024U * 1024U;  // 32 MiB

// Scans an in-memory DEX buffer for obfuscated OkHttp CertificatePinner methods
// referencing "Certificate pinning failure!" within `deadline_steady_ms` (0 = no deadline).
DexScanResult scan_dex_bytes_for_okhttp_pinner(const uint8_t* data,
                                               size_t len,
                                               int64_t deadline_steady_ms = 0,
                                               size_t max_candidates = kMaxDexScanCandidates);

// Scans all root classes*.dex entries inside an APK (ZIP) file with a wall-clock timeout.
DexScanResult scan_apk_file_for_okhttp_pinner(const std::string& apk_path,
                                              int timeout_ms = kDefaultDexScanTimeoutMs,
                                              size_t max_candidates = kMaxDexScanCandidates);

// Scans a list of APK paths (base + split APKs) sharing a single total timeout budget.
DexScanResult scan_apk_paths_for_okhttp_pinner(const std::vector<std::string>& apk_paths,
                                               int timeout_ms = kDefaultDexScanTimeoutMs,
                                               size_t max_candidates = kMaxDexScanCandidates);

// Wire/cache helpers for DexPinCandidate lists (newline-separated "class|method|kind|param1_desc").
bool is_valid_dex_identifier(std::string_view s, bool allow_dots);
bool is_valid_dex_descriptor(std::string_view s);
std::string serialize_dex_candidates_wire(const std::vector<DexPinCandidate>& candidates);
bool parse_dex_candidates_wire(std::string_view text, std::vector<DexPinCandidate>* out);

// Companion /data/adb/axiomcap/dexcache/<package>.cache file serializer/parser.
std::string serialize_dex_cache_file(std::string_view package_name,
                                     int64_t version_code,
                                     int64_t apk_mtime,
                                     const std::vector<DexPinCandidate>& candidates);

bool parse_dex_cache_file(std::string_view text,
                          std::string_view expected_package,
                          int64_t expected_version_code,
                          int64_t expected_apk_mtime,
                          std::vector<DexPinCandidate>* candidates_out);

}  // namespace axiom
