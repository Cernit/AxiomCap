#pragma once

#include <array>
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

enum class JavaProviderMode {
  kAuto,
  kMinimal,
  kFull,
};

enum class BundleTransport {
  kExt,
  kShm,
};

struct UnpinConfig {
  uint32_t version = 0;
  uint64_t generation = 0;
  bool enabled = false;
  bool capture_active = false;
  int64_t capture_expires_at = 0;
  std::string session_id;
  uint64_t session_mac_gen = 0;
  bool has_session_mac_key = false;
  std::array<uint8_t, 32> session_mac_key{};
  PolicyMode mode = PolicyMode::kCaBound;
  bool enable_native = true;
  bool enable_java = true;
  bool enable_static_tls = true;
  bool replay_delegate_fallback = false;
  JavaProviderMode java_provider_mode = JavaProviderMode::kAuto;
  BundleTransport bundle_transport = BundleTransport::kExt;
  std::string bundle_dir;
  std::string ca_sha256;
  std::string ca_subject_hash;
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

// Returns true iff the configured scope explicitly targets 1..kMaxUnpinTargetApps apps.
// Broad scopes (all/exclude), empty lists, and include lists exceeding kMaxUnpinTargetApps
// are strictly disallowed and will not take effect.
bool is_scope_within_limit(const UnpinConfig& cfg);

// Evaluates scope limit + explicit target scope + hardcoded blocklist.
bool matches_target_scope(const UnpinConfig& cfg, uint32_t uid, std::string_view package_name);

// Strict lowercase hex decode for 32-byte keys.
bool decode_hex_32(std::string_view hex, std::array<uint8_t, 32>* out);

// Strict bundle_dir path validation: must reside under dev.axiomcap private app data.
bool is_valid_bundle_dir(std::string_view dir);

// Strict config.v1 parser. Rejects malformed/oversized/invalid configs.
ConfigParseResult parse_config_v1(std::string_view text);

// Computes lowercase hex SHA-256 of raw bytes.
std::string sha256_hex(const uint8_t* data, size_t len);

}  // namespace axiom
