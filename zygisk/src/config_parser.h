#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace axiom {

enum class ScopeMode {
  kInclude,
  kExclude,
  kAll,
};

enum class PolicyMode {
  kCaBound,
  kPermissive,
};

struct UnpinConfig {
  uint32_t version = 0;
  uint64_t generation = 0;
  bool enabled = false;
  bool capture_active = false;
  int64_t capture_expires_at = 0;
  std::string session_id;
  PolicyMode mode = PolicyMode::kCaBound;
  bool enable_native = true;
  bool enable_java = false;
  bool enable_flutter = true;
  std::string ca_sha256;
  std::vector<uint8_t> ca_der;
  ScopeMode scope = ScopeMode::kInclude;
  std::vector<std::string> packages;

  bool is_capture_live(int64_t now_sec) const {
    return capture_active && capture_expires_at > 0 && now_sec < capture_expires_at;
  }
};

struct ConfigParseResult {
  bool ok = false;
  std::string error;
  UnpinConfig config;
};

// Strict regex-equivalent validation:
// ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$ and len <= 128
bool is_valid_package_name(std::string_view pkg);

// Extracts the base package name before any ':' subprocess suffix (e.g. "com.foo:remote" -> "com.foo").
std::string_view extract_base_package(std::string_view process_or_pkg);

// Hardcoded blocklist (cannot be overridden by config).
bool is_blocklisted_package(std::string_view pkg);
bool is_blocklisted_uid(uint32_t uid);
bool is_blocklisted_process(uint32_t uid, std::string_view process_or_pkg);

// Evaluates scope + hardcoded blocklist.
bool matches_target_scope(const UnpinConfig& cfg, uint32_t uid, std::string_view package_name);

// Strict Base64 decode (RFC 4648 standard alphabet, no whitespace allowed inside value).
bool decode_base64(std::string_view input, size_t max_decoded_bytes, std::vector<uint8_t>* out);

// Strict config.v1 parser. Rejects malformed/oversized/invalid configs.
ConfigParseResult parse_config_v1(std::string_view text);

// Computes lowercase hex SHA-256 of raw bytes.
std::string sha256_hex(const uint8_t* data, size_t len);

}  // namespace axiom
