#include "config_parser.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <charconv>
#include <cstring>
#include <unordered_set>

#include "protocol.h"
#include "uECC.h"

namespace axiom {

namespace {

constexpr std::array<std::string_view, 8> kHardcodedBlocklist = {
    "dev.axiomcap",
    "com.android.systemui",
    "com.android.keychain",
    "com.android.settings",
    "com.topjohnwu.magisk",
    "me.weishu.kernelsu",
    "me.bmax.apatch",
    "org.lsposed.manager",
};

bool is_ascii_alpha(char c) {
  return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}

bool is_ascii_alnum_or_underscore(char c) {
  return is_ascii_alpha(c) || (c >= '0' && c <= '9') || c == '_';
}

bool is_lower_hex_64(std::string_view s) {
  if (s.size() != 64) return false;
  for (char c : s) {
    if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
  }
  return true;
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

int base64_val(unsigned char c) {
  if (c >= 'A' && c <= 'Z') return c - 'A';
  if (c >= 'a' && c <= 'z') return c - 'a' + 26;
  if (c >= '0' && c <= '9') return c - '0' + 52;
  if (c == '+') return 62;
  if (c == '/') return 63;
  return -1;
}

}  // namespace

std::string sha256_hex(const uint8_t* data, size_t len) {
  uint8_t digest[32] = {0};
  uECC_SHA256_HashContext ctx;
  uECC_SHA256_HashContext_init(&ctx);
  ctx.uECC.init_hash(&ctx.uECC);
  if (len > 0 && data != nullptr) {
    ctx.uECC.update_hash(&ctx.uECC, data, static_cast<unsigned>(len));
  }
  ctx.uECC.finish_hash(&ctx.uECC, digest);
  static constexpr char kHex[] = "0123456789abcdef";
  std::string out(64, '0');
  for (size_t i = 0; i < 32; ++i) {
    out[i * 2] = kHex[(digest[i] >> 4) & 0x0F];
    out[i * 2 + 1] = kHex[digest[i] & 0x0F];
  }
  return out;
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
      // Must be '.' followed by another segment.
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

bool matches_target_scope(const UnpinConfig& cfg, uint32_t uid, std::string_view package_name) {
  if (!cfg.enabled) return false;
  if (is_blocklisted_process(uid, package_name)) return false;
  std::string_view base = extract_base_package(package_name);
  bool listed = false;
  for (const std::string& p : cfg.packages) {
    if (p == base) {
      listed = true;
      break;
    }
  }
  switch (cfg.scope) {
    case ScopeMode::kInclude:
      return !cfg.packages.empty() && listed;
    case ScopeMode::kExclude:
      return !listed;
    case ScopeMode::kAll:
      return true;
  }
  return false;
}

bool decode_base64(std::string_view input, size_t max_decoded_bytes, std::vector<uint8_t>* out) {
  out->clear();
  if (input.empty()) return false;
  if (input.size() % 4 != 0) return false;
  size_t pad = 0;
  if (input[input.size() - 1] == '=') ++pad;
  if (input[input.size() - 2] == '=') ++pad;
  size_t expected = (input.size() / 4) * 3 - pad;
  if (expected == 0 || expected > max_decoded_bytes) return false;

  out->reserve(expected);
  for (size_t i = 0; i < input.size(); i += 4) {
    bool is_last = (i + 4 == input.size());
    unsigned char c0 = static_cast<unsigned char>(input[i]);
    unsigned char c1 = static_cast<unsigned char>(input[i + 1]);
    unsigned char c2 = static_cast<unsigned char>(input[i + 2]);
    unsigned char c3 = static_cast<unsigned char>(input[i + 3]);

    int v0 = base64_val(c0);
    int v1 = base64_val(c1);
    if (v0 < 0 || v1 < 0) return false;

    if (c2 == '=' && c3 == '=') {
      if (!is_last) return false;
      if ((v1 & 0x0F) != 0) return false;  // non-canonical padding bits
      out->push_back(static_cast<uint8_t>((v0 << 2) | (v1 >> 4)));
    } else if (c3 == '=') {
      if (!is_last) return false;
      int v2 = base64_val(c2);
      if (v2 < 0 || (v2 & 0x03) != 0) return false;
      out->push_back(static_cast<uint8_t>((v0 << 2) | (v1 >> 4)));
      out->push_back(static_cast<uint8_t>(((v1 & 0x0F) << 4) | (v2 >> 2)));
    } else {
      int v2 = base64_val(c2);
      int v3 = base64_val(c3);
      if (v2 < 0 || v3 < 0) return false;
      out->push_back(static_cast<uint8_t>((v0 << 2) | (v1 >> 4)));
      out->push_back(static_cast<uint8_t>(((v1 & 0x0F) << 4) | (v2 >> 2)));
      out->push_back(static_cast<uint8_t>(((v2 & 0x03) << 6) | v3));
    }
  }
  return out->size() == expected;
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
  bool seen_mode = false;
  bool seen_enable_native = false;
  bool seen_enable_java = false;
  bool seen_enable_flutter = false;
  bool seen_ca_sha256 = false;
  bool seen_ca_der_b64 = false;
  bool seen_scope = false;
  std::string ca_der_b64_raw;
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
    } else if (key == "enable_flutter") {
      if (!mark_once(seen_enable_flutter)) return res;
      if (!parse_bool_01(val, &res.config.enable_flutter)) {
        res.error = "invalid enable_flutter";
        return res;
      }
    } else if (key == "ca_sha256") {
      if (!mark_once(seen_ca_sha256)) return res;
      if (!val.empty() && !is_lower_hex_64(val)) {
        res.error = "invalid ca_sha256";
        return res;
      }
      res.config.ca_sha256.assign(val.data(), val.size());
    } else if (key == "ca_der_b64") {
      if (!mark_once(seen_ca_der_b64)) return res;
      ca_der_b64_raw.assign(val.data(), val.size());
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
      // Hardcoded blocklist entries must never be accepted in include lists,
      // and ignoring/rejecting them prevents misconfiguration.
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

  if (!ca_der_b64_raw.empty()) {
    if (!decode_base64(ca_der_b64_raw, kMaxCaDerSize, &res.config.ca_der)) {
      res.error = "invalid ca_der_b64";
      return res;
    }
    if (!res.config.ca_sha256.empty()) {
      std::string actual = sha256_hex(res.config.ca_der.data(), res.config.ca_der.size());
      if (actual != res.config.ca_sha256) {
        res.error = "ca_sha256 mismatch";
        return res;
      }
    }
  } else if (!res.config.ca_sha256.empty()) {
    res.error = "ca_sha256 set without ca_der_b64";
    return res;
  }

  if (res.config.enabled && res.config.mode == PolicyMode::kCaBound && res.config.ca_der.empty()) {
    res.error = "ca_bound mode requires valid DebugCa DER";
    return res;
  }

  res.ok = true;
  return res;
}

}  // namespace axiom
