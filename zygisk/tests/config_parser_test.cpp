#include "config_parser.h"

#include <cstdio>
#include <string>

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

const std::string kSampleSha256 =
    "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const std::string kSampleMacKey =
    "2122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f40";

std::string make_valid_config(const std::string& extra = "") {
  return "version=1\n"
         "generation=42\n"
         "enabled=1\n"
         "capture_active=1\n"
         "capture_expires_at=1797676920\n"
         "session_id=550e8400-e29b-41d4-a716-446655440000\n"
         "session_mac_gen=12\n"
         "session_mac_key=" + kSampleMacKey + "\n"
         "mode=ca_bound\n"
         "enable_native=1\n"
         "enable_java=1\n"
         "enable_static_tls=1\n"
         "ca_sha256=" + kSampleSha256 + "\n"
         "ca_subject_hash=9a5ba575\n"
         "scope=include\n"
         "package=dev.netlab\n"
         "package=com.example.demo\n" + extra;
}

void test_valid_config_and_scopes() {
  auto res = axiom::parse_config_v1(make_valid_config());
  EXPECT_TRUE(res.ok);
  EXPECT_TRUE(res.config.version == 1);
  EXPECT_TRUE(res.config.generation == 42);
  EXPECT_TRUE(res.config.enabled);
  EXPECT_TRUE(res.config.is_capture_live(1797676800));
  EXPECT_TRUE(!res.config.is_capture_live(1797676920));
  EXPECT_TRUE(res.config.session_mac_gen == 12);
  EXPECT_TRUE(res.config.has_session_mac_key);
  EXPECT_TRUE(res.config.session_mac_key[0] == 0x21);
  EXPECT_TRUE(res.config.session_mac_key[31] == 0x40);
  EXPECT_TRUE(res.config.ca_sha256 == kSampleSha256);
  EXPECT_TRUE(res.config.ca_subject_hash == "9a5ba575");
  EXPECT_TRUE(res.config.mode == axiom::PolicyMode::kCaBound);
  EXPECT_TRUE(res.config.enable_static_tls);
  EXPECT_TRUE(res.config.packages.size() == 2);

  // Backward compatibility: enable_flutter alias + legacy ca_der_b64 ignored.
  std::string legacy =
      "version=1\ngeneration=1\nenabled=1\nmode=ca_bound\nenable_flutter=0\n"
      "ca_der_b64=ignored_legacy_value\nscope=include\npackage=dev.netlab\n";
  auto legacy_res = axiom::parse_config_v1(legacy);
  EXPECT_TRUE(legacy_res.ok);
  EXPECT_TRUE(!legacy_res.config.enable_static_tls);

  // Empty session_mac_key when capture_active=0 is valid.
  std::string idle =
      "version=1\ngeneration=2\nenabled=1\ncapture_active=0\nsession_mac_gen=12\n"
      "session_mac_key=\nmode=ca_bound\nscope=include\npackage=dev.netlab\n";
  auto idle_res = axiom::parse_config_v1(idle);
  EXPECT_TRUE(idle_res.ok);
  EXPECT_TRUE(!idle_res.config.has_session_mac_key);

  // New v304 hardening config keys.
  std::string v304 = make_valid_config(
      "replay_delegate_fallback=1\n"
      "java_provider_mode=minimal\n"
      "bundle_transport=shm\n"
      "bundle_dir=/data/user/0/dev.axiomcap/no_backup/unpin/bundles\n");
  auto v304_res = axiom::parse_config_v1(v304);
  EXPECT_TRUE(v304_res.ok);
  EXPECT_TRUE(v304_res.config.replay_delegate_fallback);
  EXPECT_TRUE(v304_res.config.java_provider_mode == axiom::JavaProviderMode::kMinimal);
  EXPECT_TRUE(v304_res.config.bundle_transport == axiom::BundleTransport::kShm);
  EXPECT_TRUE(v304_res.config.bundle_dir == "/data/user/0/dev.axiomcap/no_backup/unpin/bundles");

  // Defaults when v304 keys are omitted.
  EXPECT_TRUE(!res.config.replay_delegate_fallback);
  EXPECT_TRUE(res.config.java_provider_mode == axiom::JavaProviderMode::kAuto);
  EXPECT_TRUE(res.config.bundle_transport == axiom::BundleTransport::kExt);
  EXPECT_TRUE(res.config.bundle_dir.empty());

  // Legacy /data/data/dev.axiomcap/ prefix accepted.
  auto legacy_dir = axiom::parse_config_v1(
      make_valid_config("bundle_dir=/data/data/dev.axiomcap/no_backup/unpin/bundles/\n"));
  EXPECT_TRUE(legacy_dir.ok);
  EXPECT_TRUE(legacy_dir.config.bundle_dir == "/data/data/dev.axiomcap/no_backup/unpin/bundles");

  // Include scope matches listed user apps only (1..kMaxUnpinTargetApps)
  EXPECT_TRUE(axiom::is_scope_within_limit(res.config));
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "dev.netlab"));
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "dev.netlab:remote"));
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 110234, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.other.app"));
  // System / isolated UIDs always rejected
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 1000, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 99001, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 199001, "dev.netlab"));

  // Exactly 3 apps is the maximum allowed and takes effect for all 3.
  res.config.packages = {"dev.netlab", "com.example.demo", "com.example.third"};
  EXPECT_TRUE(axiom::is_scope_within_limit(res.config));
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "com.example.third"));

  // More than 3 apps exceeds the unpinning app limit and MUST NOT take effect for any app.
  res.config.packages = {
      "dev.netlab", "com.example.demo", "com.example.third", "com.example.fourth"};
  EXPECT_TRUE(!axiom::is_scope_within_limit(res.config));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.example.fourth"));

  // Empty include list must NEVER match any app
  res.config.packages.clear();
  EXPECT_TRUE(!axiom::is_scope_within_limit(res.config));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.netlab"));

  // Exclude scope exceeds the 3-app limit and must NEVER match any app
  res.config.scope = axiom::ScopeMode::kExclude;
  res.config.packages = {"com.skip.app"};
  EXPECT_TRUE(!axiom::is_scope_within_limit(res.config));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.skip.app"));

  // All scope is also subject to the 3-app limit and must NEVER match any app
  res.config.scope = axiom::ScopeMode::kAll;
  res.config.packages.clear();
  EXPECT_TRUE(!axiom::is_scope_within_limit(res.config));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.netlab"));

  // Hardcoded blocklist covers launchers, permission/package installers, webviews, and root managers.
  EXPECT_TRUE(axiom::is_blocklisted_package("dev.axiomcap"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.topjohnwu.magisk"));
  EXPECT_TRUE(axiom::is_blocklisted_package("me.weishu.kernelsu"));
  EXPECT_TRUE(axiom::is_blocklisted_package("me.bmax.apatch"));
  EXPECT_TRUE(axiom::is_blocklisted_package("org.lsposed.manager"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.android.systemui"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.miui.home"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.google.android.apps.nexuslauncher"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.android.launcher3"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.google.android.permissioncontroller"));
  EXPECT_TRUE(axiom::is_blocklisted_package("com.google.android.webview"));
  EXPECT_TRUE(!axiom::is_blocklisted_package("dev.netlab"));
}

void test_rejects_invalid_configs() {
  EXPECT_TRUE(!axiom::parse_config_v1("version=1\ngeneration=1\n").ok);
  EXPECT_TRUE(!axiom::parse_config_v1("version=2\ngeneration=1\nenabled=0\nscope=all\n").ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=dev.netlab;rm -rf /\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=single\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=1abc.def\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=dev.axiomcap\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=com.android.keychain\n")).ok);

  // > 64 package lines must be rejected
  std::string too_many = make_valid_config();
  for (int i = 0; i < 63; ++i) {
    too_many += "package=com.example.pkg" + std::to_string(i) + "\n";
  }
  EXPECT_TRUE(!axiom::parse_config_v1(too_many).ok);

  // Bad session_mac_key (short, uppercase, or all-zero)
  EXPECT_TRUE(!axiom::parse_config_v1(
      "version=1\ngeneration=1\nenabled=1\nscope=all\nsession_mac_key=abcd\n").ok);
  EXPECT_TRUE(!axiom::parse_config_v1(
      "version=1\ngeneration=1\nenabled=1\nscope=all\nsession_mac_key="
      "0000000000000000000000000000000000000000000000000000000000000000\n").ok);

  // Bad ca_subject_hash
  EXPECT_TRUE(!axiom::parse_config_v1(
      "version=1\ngeneration=1\nenabled=1\nscope=all\nca_subject_hash=ZZZZZZZZ\n").ok);

  // Invalid v304 keys and unknown keys must fail-closed.
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("replay_delegate_fallback=2\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("java_provider_mode=legacy\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("bundle_transport=socket\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("bundle_dir=/data/local/tmp/bundles\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(
      make_valid_config("bundle_dir=/data/user/0/dev.axiomcap/../other/bundles\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(
      make_valid_config("bundle_dir=/data/user/0/dev.axiomcap//bundles\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("unknown_future_key=1\n")).ok);

  // Oversized config (> 32 KiB)
  std::string huge(40000, 'a');
  EXPECT_TRUE(!axiom::parse_config_v1(huge).ok);

  // NUL byte inside config
  std::string nul = make_valid_config();
  nul.push_back('\0');
  EXPECT_TRUE(!axiom::parse_config_v1(nul).ok);
}

}  // namespace

int main() {
  test_valid_config_and_scopes();
  test_rejects_invalid_configs();

  if (g_failures != 0) {
    std::fprintf(stderr, "config_parser_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("config_parser_test PASSED\n");
  return 0;
}
