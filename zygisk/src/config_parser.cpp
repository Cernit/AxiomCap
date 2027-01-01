#include "config_parser.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <charconv>
#include <cstring>
#include <unordered_set>

#include "ca_verifier.h"
#include "protocol.h"

namespace axiom {

namespace {

constexpr std::array<std::string_view, 24> kHardcodedBlocklist = {
    "dev.axiomcap",
    "com.android.systemui",
    "com.android.keychain",
    "com.android.settings",
    "com.topjohnwu.magisk",
    "me.weishu.kernelsu",
    "me.bmax.apatch",
    "org.lsposed.manager",
    "com.android.launcher",
    "com.android.launcher3",
    "com.google.android.apps.nexuslauncher",
    "com.miui.home",
    "com.sec.android.app.launcher",
    "com.oppo.launcher",
    "com.bbk.launcher2",
    "com.huawei.android.launcher",
    "com.hihonor.android.launcher",
    "com.oneplus.launcher",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.android.webview",
    "com.google.android.webview",
};

bool is_ascii_alpha(char c) {
  return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}

bool is_ascii_alnum_or_underscore(char c) {
  return is_ascii_alpha(c) || (c >= '0' && c <= '9') || c == '_';
}

bool is_lower_hex_len(std::string_view s, size_t expected_len) {
  if (s.size() != expected_len) return false;
  for (char c : s) {
    if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
  }
  return true;
}

int hex_nibble(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  return -1;
}

bool is_valid_session_id(std::string_view s) {
  if (s.size() > 64) return false;
  for (char c : s) {
    if (!(is_ascii_alnum_or_underscore(c) || c == '-')) return false;
  }
  return true;
}

bool parse_bool_01(std::string_view v, bool* out) {
  if (v == "0") {
    *out = false;
    return true;
  }
  if (v == "1") {
    *out = true;
    return true;
  }
  return false;
}

template <typename T>
bool parse_uint(std::string_view v, T* out) {
  if (v.empty()) return false;
  for (char c : v) {
    if (c < '0' || c > '9') return false;
  }
  T value = 0;
  auto [ptr, ec] = std::from_chars(v.data(), v.data() + v.size(), value);
  if (ec != std::errc{} || ptr != v.data() + v.size()) return false;
  *out = value;
  return true;
}

bool parse_int64_nonneg(std::string_view v, int64_t* out) {
  uint64_t u = 0;
  if (!parse_uint(v, &u)) return false;
  if (u > static_cast<uint64_t>(INT64_MAX)) return false;
  *out = static_cast<int64_t>(u);
  return true;
}

}  // namespace

std::string sha256_hex(const uint8_t* data, size_t len) {
  uint8_t digest[32] = {0};
  sha256(data, len, digest);
  static constexpr char kHex[] = "0123456789abcdef";
  std::string out(64, '0');
  for (size_t i = 0; i < 32; ++i) {
    out[i * 2] = kHex[(digest[i] >> 4) & 0x0F];
    out[i * 2 + 1] = kHex[digest[i] & 0x0F];
  }
  return out;
}

bool decode_hex_32(std::string_view hex, std::array<uint8_t, 32>* out) {
  if (hex.size() != 64 || out == nullptr) return false;
  bool any_nonzero = false;
  for (size_t i = 0; i < 32; ++i) {
    int hi = hex_nibble(hex[i * 2]);
    int lo = hex_nibble(hex[i * 2 + 1]);
    if (hi < 0 || lo < 0) return false;
    uint8_t b = static_cast<uint8_t>((hi << 4) | lo);
    (*out)[i] = b;
    if (b != 0) any_nonzero = true;
  }
  return any_nonzero;
}

bool is_valid_bundle_dir(std::string_view dir) {
  if (dir.empty()) return true;
  if (dir.size() > 256) return false;
  constexpr std::string_view kPrefixUser0 = "/data/user/0/dev.axiomcap/";
  constexpr std::string_view kPrefixLegacy = "/data/data/dev.axiomcap/";
  bool ok_prefix =
      (dir.size() > kPrefixUser0.size() && dir.substr(0, kPrefixUser0.size()) == kPrefixUser0) ||
      (dir.size() > kPrefixLegacy.size() && dir.substr(0, kPrefixLegacy.size()) == kPrefixLegacy);
  if (!ok_prefix) return false;
  for (char c : dir) {
    if (!(is_ascii_alnum_or_underscore(c) || c == '/' || c == '.' || c == '-')) {
      return false;
    }
  }
  // Disallow parent traversal segments ("..") or double slashes.
  size_t i = 0;
  while (i < dir.size()) {
    size_t slash = dir.find('/', i);
    std::string_view seg =
        (slash == std::string_view::npos) ? dir.substr(i) : dir.substr(i, slash - i);
    if (seg == "..") return false;
    if (i > 0 && seg.empty() && slash != std::string_view::npos) return false;
    if (slash == std::string_view::npos) break;
    i = slash + 1;
  }
  return true;
}

bool is_valid_package_name(std::string_view pkg) {
  if (pkg.empty() || pkg.size() > kMaxPackageLen) return false;
  size_t segments = 0;
  size_t i = 0;
  while (i < pkg.size()) {
    if (!is_ascii_alpha(pkg[i])) return false;
    ++i;
    while (i < pkg.size() && pkg[i] != '.') {
      if (!is_ascii_alnum_or_underscore(pkg[i])) return false;
      ++i;
    }
    ++segments;
    if (i < pkg.size()) {
      if (pkg[i] != '.' || i + 1 >= pkg.size()) return false;
      ++i;
    }
  }
  return segments >= 2;
}

std::string_view extract_base_package(std::string_view process_or_pkg) {
  size_t colon = process_or_pkg.find(':');
  if (colon == std::string_view::npos) return process_or_pkg;
  return process_or_pkg.substr(0, colon);
}

bool is_blocklisted_package(std::string_view pkg) {
  std::string_view base = extract_base_package(pkg);
  if (!is_valid_package_name(base)) return true;
  for (std::string_view blocked : kHardcodedBlocklist) {
    if (base == blocked) return true;
  }
  return false;
}

bool is_blocklisted_uid(uint32_t uid) {
  if (uid < 10000U) return true;
  uint32_t app_id = uid % 100000U;
  return app_id < 10000U || app_id >= 20000U;
}

bool is_blocklisted_process(uint32_t uid, std::string_view process_or_pkg) {
  return is_blocklisted_uid(uid) || is_blocklisted_package(process_or_pkg);
}

bool is_scope_within_limit(const UnpinConfig& cfg) {
  return cfg.scope == ScopeMode::kInclude && !cfg.packages.empty() &&
         cfg.packages.size() <= kMaxUnpinTargetApps;
}

bool matches_target_scope(const UnpinConfig& cfg, uint32_t uid, std::string_view package_name) {
  if (!cfg.enabled) return false;
  if (!is_scope_within_limit(cfg)) return false;
  if (is_blocklisted_process(uid, package_name)) return false;
  std::string_view base = extract_base_package(package_name);
  for (const std::string& p : cfg.packages) {
    if (p == base) return true;
  }
  return false;
}

ConfigParseResult parse_config_v1(std::string_view text) {
  ConfigParseResult res;
  if (text.size() > kMaxConfigSize) {
    res.error = "config exceeds 32 KiB limit";
    return res;
  }
  if (text.find('\0') != std::string_view::npos) {
    res.error = "config contains NUL byte";
    return res;
  }

  bool seen_version = false;
  bool seen_generation = false;
  bool seen_enabled = false;
  bool seen_capture_active = false;
  bool seen_capture_expires_at = false;
  bool seen_session_id = false;
  bool seen_session_mac_gen = false;
  bool seen_session_mac_key = false;
  bool seen_mode = false;
  bool seen_enable_native = false;
  bool seen_enable_java = false;
  bool seen_enable_static_tls = false;
  bool seen_replay_delegate_fallback = false;
  bool seen_java_provider_mode = false;
  bool seen_bundle_transport = false;
  bool seen_bundle_dir = false;
  bool seen_ca_sha256 = false;
  bool seen_ca_subject_hash = false;
  bool seen_ca_der_b64 = false;
  bool seen_scope = false;
  std::unordered_set<std::string> seen_pkgs;

  size_t pos = 0;
  while (pos < text.size()) {
    size_t nl = text.find('\n', pos);
    std::string_view line =
        (nl == std::string_view::npos) ? text.substr(pos) : text.substr(pos, nl - pos);
    pos = (nl == std::string_view::npos) ? text.size() : nl + 1;

    if (!line.empty() && line.back() == '\r') {
      line.remove_suffix(1);
    }
    if (line.empty()) continue;

    size_t eq = line.find('=');
    if (eq == std::string_view::npos || eq == 0) {
      res.error = "malformed line";
      return res;
    }
    std::string_view key = line.substr(0, eq);
    std::string_view val = line.substr(eq + 1);

    auto mark_once = [&](bool& flag) -> bool {
      if (flag) {
        res.error = "duplicate key: " + std::string(key);
        return false;
      }
      flag = true;
      return true;
    };

    if (key == "version") {
      if (!mark_once(seen_version)) return res;
      if (!parse_uint(val, &res.config.version) || res.config.version != 1) {
        res.error = "unsupported config version";
        return res;
      }
    } else if (key == "generation") {
      if (!mark_once(seen_generation)) return res;
      if (!parse_uint(val, &res.config.generation)) {
        res.error = "invalid generation";
        return res;
      }
    } else if (key == "enabled") {
      if (!mark_once(seen_enabled)) return res;
      if (!parse_bool_01(val, &res.config.enabled)) {
        res.error = "invalid enabled flag";
        return res;
      }
    } else if (key == "capture_active") {
      if (!mark_once(seen_capture_active)) return res;
      if (!parse_bool_01(val, &res.config.capture_active)) {
        res.error = "invalid capture_active flag";
        return res;
      }
    } else if (key == "capture_expires_at") {
      if (!mark_once(seen_capture_expires_at)) return res;
      if (!parse_int64_nonneg(val, &res.config.capture_expires_at)) {
        res.error = "invalid capture_expires_at";
        return res;
      }
    } else if (key == "session_id") {
      if (!mark_once(seen_session_id)) return res;
      if (!is_valid_session_id(val)) {
        res.error = "invalid session_id";
        return res;
      }
      res.config.session_id.assign(val.data(), val.size());
    } else if (key == "session_mac_gen") {
      if (!mark_once(seen_session_mac_gen)) return res;
      if (!parse_uint(val, &res.config.session_mac_gen)) {
        res.error = "invalid session_mac_gen";
        return res;
      }
    } else if (key == "session_mac_key") {
      if (!mark_once(seen_session_mac_key)) return res;
      if (!val.empty()) {
        if (!decode_hex_32(val, &res.config.session_mac_key)) {
          res.error = "invalid session_mac_key";
          return res;
        }
        res.config.has_session_mac_key = true;
      }
    } else if (key == "mode") {
      if (!mark_once(seen_mode)) return res;
      if (val == "ca_bound") {
        res.config.mode = PolicyMode::kCaBound;
      } else if (val == "permissive") {
        res.config.mode = PolicyMode::kPermissive;
      } else {
        res.error = "invalid mode";
        return res;
      }
    } else if (key == "enable_native") {
      if (!mark_once(seen_enable_native)) return res;
      if (!parse_bool_01(val, &res.config.enable_native)) {
        res.error = "invalid enable_native";
        return res;
      }
    } else if (key == "enable_java") {
      if (!mark_once(seen_enable_java)) return res;
      if (!parse_bool_01(val, &res.config.enable_java)) {
        res.error = "invalid enable_java";
        return res;
      }
    } else if (key == "enable_static_tls" || key == "enable_flutter") {
      if (!mark_once(seen_enable_static_tls)) return res;
      if (!parse_bool_01(val, &res.config.enable_static_tls)) {
        res.error = "invalid enable_static_tls";
        return res;
      }
    } else if (key == "replay_delegate_fallback") {
      if (!mark_once(seen_replay_delegate_fallback)) return res;
      if (!parse_bool_01(val, &res.config.replay_delegate_fallback)) {
        res.error = "invalid replay_delegate_fallback";
        return res;
      }
    } else if (key == "java_provider_mode") {
      if (!mark_once(seen_java_provider_mode)) return res;
      if (val == "auto") {
        res.config.java_provider_mode = JavaProviderMode::kAuto;
      } else if (val == "minimal") {
        res.config.java_provider_mode = JavaProviderMode::kMinimal;
      } else if (val == "full") {
        res.config.java_provider_mode = JavaProviderMode::kFull;
      } else {
        res.error = "invalid java_provider_mode";
        return res;
      }
    } else if (key == "bundle_transport") {
      if (!mark_once(seen_bundle_transport)) return res;
      if (val == "ext") {
        res.config.bundle_transport = BundleTransport::kExt;
      } else if (val == "shm") {
        res.config.bundle_transport = BundleTransport::kShm;
      } else {
        res.error = "invalid bundle_transport";
        return res;
      }
    } else if (key == "bundle_dir") {
      if (!mark_once(seen_bundle_dir)) return res;
      if (!is_valid_bundle_dir(val)) {
        res.error = "invalid bundle_dir";
        return res;
      }
      res.config.bundle_dir.assign(val.data(), val.size());
      while (res.config.bundle_dir.size() > 1 && res.config.bundle_dir.back() == '/') {
        res.config.bundle_dir.pop_back();
      }
    } else if (key == "ca_sha256") {
      if (!mark_once(seen_ca_sha256)) return res;
      if (!val.empty() && !is_lower_hex_len(val, 64)) {
        res.error = "invalid ca_sha256";
        return res;
      }
      res.config.ca_sha256.assign(val.data(), val.size());
    } else if (key == "ca_subject_hash") {
      if (!mark_once(seen_ca_subject_hash)) return res;
      if (!val.empty() && !is_lower_hex_len(val, 8)) {
        res.error = "invalid ca_subject_hash";
        return res;
      }
      res.config.ca_subject_hash.assign(val.data(), val.size());
    } else if (key == "ca_der_b64") {
      // Legacy v1/v2 field tolerated and ignored in v3.
      if (!mark_once(seen_ca_der_b64)) return res;
    } else if (key == "scope") {
      if (!mark_once(seen_scope)) return res;
      if (val == "include") {
        res.config.scope = ScopeMode::kInclude;
      } else if (val == "exclude") {
        res.config.scope = ScopeMode::kExclude;
      } else if (val == "all") {
        res.config.scope = ScopeMode::kAll;
      } else {
        res.error = "invalid scope";
        return res;
      }
    } else if (key == "package") {
      if (res.config.packages.size() >= kMaxPackages) {
        res.error = "too many package lines";
        return res;
      }
      if (!is_valid_package_name(val)) {
        res.error = "invalid package name";
        return res;
      }
      if (is_blocklisted_package(val)) {
        res.error = "blocklisted package cannot be configured";
        return res;
      }
      std::string pkg(val.data(), val.size());
      if (seen_pkgs.insert(pkg).second) {
        res.config.packages.push_back(std::move(pkg));
      }
    } else {
      res.error = "unknown key: " + std::string(key);
      return res;
    }
  }

  if (!seen_version || !seen_generation || !seen_enabled || !seen_scope) {
    res.error = "missing required config field";
    return res;
  }

  res.ok = true;
  return res;
}

}  // namespace axiom
