#include "config_parser.h"

#include <cstdio>
#include <string>

#include "test_certs.h"

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

std::string valid_ca_sha256() {
  return axiom::sha256_hex(kValidCaDer, sizeof(kValidCaDer));
}

std::string make_valid_config(const std::string& extra = "") {
  return "version=1\n"
         "generation=42\n"
         "enabled=1\n"
         "capture_active=1\n"
         "capture_expires_at=1797676920\n"
         "session_id=550e8400-e29b-41d4-a716-446655440000\n"
         "mode=ca_bound\n"
         "enable_native=1\n"
         "enable_java=0\n"
         "enable_flutter=1\n"
         "ca_sha256=" + valid_ca_sha256() + "\n"
         "ca_der_b64=" + std::string(kValidCaDerB64) + "\n"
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
  EXPECT_TRUE(res.config.mode == axiom::PolicyMode::kCaBound);
  EXPECT_TRUE(res.config.packages.size() == 2);

  // Include scope matches listed user apps only
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "dev.netlab"));
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "dev.netlab:remote"));
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 110234, "dev.netlab"));  // work profile user 1
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.other.app"));
  // System / isolated UIDs always rejected
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 1000, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 99001, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 199001, "dev.netlab"));

  // Empty include list must NEVER match any app
  res.config.packages.clear();
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.netlab"));

  // Exclude scope matches non-listed user apps, still enforces hardcoded blocklist
  res.config.scope = axiom::ScopeMode::kExclude;
  res.config.packages = {"com.skip.app"};
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.skip.app"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.axiomcap"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.topjohnwu.magisk"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "me.weishu.kernelsu"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "me.bmax.apatch"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "org.lsposed.manager"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "com.android.systemui"));

  // All scope still enforces hardcoded blocklist
  res.config.scope = axiom::ScopeMode::kAll;
  res.config.packages.clear();
  EXPECT_TRUE(axiom::matches_target_scope(res.config, 10234, "dev.netlab"));
  EXPECT_TRUE(!axiom::matches_target_scope(res.config, 10234, "dev.axiomcap"));
}

void test_rejects_invalid_configs() {
  // Missing required fields
  EXPECT_TRUE(!axiom::parse_config_v1("version=1\ngeneration=1\n").ok);

  // Unsupported version
  EXPECT_TRUE(!axiom::parse_config_v1("version=2\ngeneration=1\nenabled=0\nscope=all\n").ok);

  // Invalid package names (injection attempts, single segment, leading digit)
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=dev.netlab;rm -rf /\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=single\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=1abc.def\n")).ok);

  // Blocklisted package forced into config must be rejected
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=dev.axiomcap\n")).ok);
  EXPECT_TRUE(!axiom::parse_config_v1(make_valid_config("package=com.android.keychain\n")).ok);

  // > 64 package lines must be rejected
  std::string too_many = make_valid_config();
  for (int i = 0; i < 63; ++i) {
    too_many += "package=com.example.pkg" + std::to_string(i) + "\n";
  }
  EXPECT_TRUE(!axiom::parse_config_v1(too_many).ok);

  // Bad Base64
  std::string bad_b64 =
      "version=1\ngeneration=1\nenabled=1\nmode=ca_bound\nscope=all\n"
      "ca_sha256=" + valid_ca_sha256() + "\nca_der_b64=!!!not-base64!!!\n";
  EXPECT_TRUE(!axiom::parse_config_v1(bad_b64).ok);

  // SHA-256 mismatch
  std::string bad_sha =
      "version=1\ngeneration=1\nenabled=1\nmode=ca_bound\nscope=all\n"
      "ca_sha256=0000000000000000000000000000000000000000000000000000000000000000\n"
      "ca_der_b64=" + std::string(kValidCaDerB64) + "\n";
  EXPECT_TRUE(!axiom::parse_config_v1(bad_sha).ok);

  // Enabled ca_bound without CA DER
  EXPECT_TRUE(!axiom::parse_config_v1("version=1\ngeneration=1\nenabled=1\nmode=ca_bound\nscope=all\n").ok);

  // Disabled without CA DER is valid
  EXPECT_TRUE(axiom::parse_config_v1("version=1\ngeneration=1\nenabled=0\nmode=ca_bound\nscope=include\n").ok);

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
