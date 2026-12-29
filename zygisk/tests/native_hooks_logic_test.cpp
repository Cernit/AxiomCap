#include "native_hooks_logic.h"

#include <cstdio>

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

using axiom::TrackedMap;
using axiom::verify_logic::CustomVerifyOutcome;
using axiom::verify_logic::resolve_custom_verify;

void expect_outcome(CustomVerifyOutcome actual, int return_value, bool accepted, bool clear_verified) {
  EXPECT_TRUE(actual.return_value == return_value);
  EXPECT_TRUE(actual.accepted == accepted);
  EXPECT_TRUE(actual.clear_verified == clear_verified);
}

void test_async_retry_does_not_publish_success() {
  // First entry: original callback asks for async retry.
  expect_outcome(resolve_custom_verify(true, true, 2, false), 2, false, false);
  // Second entry: original callback rejects.
  expect_outcome(resolve_custom_verify(true, true, 1, false), 1, false, true);
  // Even in permissive mode Retry must still be propagated.
  expect_outcome(resolve_custom_verify(true, true, 2, true), 2, false, false);

  // An immediate, final success is the only CA-bound path that publishes state.
  expect_outcome(resolve_custom_verify(true, true, 0, false), 0, true, false);
}

void test_permissive_mode_overrides_invalid_but_marks_accepted() {
  expect_outcome(resolve_custom_verify(true, true, 1, true), 0, true, false);
  expect_outcome(resolve_custom_verify(true, false, 0, true), 0, true, false);
  // Explicit replay_delegate_fallback=1 also overrides rejection and flags fallback_override.
  auto fb = resolve_custom_verify(true, true, 1, false, true);
  EXPECT_TRUE(fb.return_value == 0 && fb.accepted && fb.fallback_override && !fb.delegate_ok);
  // Default ca_bound (delegate_fallback=false) rejects Canary Pin!
  auto canary = resolve_custom_verify(true, true, 1, false, false);
  EXPECT_TRUE(canary.return_value == 1 && !canary.accepted && canary.clear_verified);
}

void test_openssl_shadow_verify_policy() {
  using axiom::verify_logic::resolve_openssl_shadow_verify;
  // Shadow ran on upstream chain and delegate accepted -> accept + delegate_ok.
  auto ok = resolve_openssl_shadow_verify(true, true, 1, false, false);
  EXPECT_TRUE(ok.return_value == 1 && ok.accepted && ok.delegate_ok && !ok.fallback_override);

  // Canary Pin: shadow ran on upstream chain and delegate rejected -> strict ca_bound rejects!
  auto rej = resolve_openssl_shadow_verify(true, true, 0, false, false);
  EXPECT_TRUE(rej.return_value == 0 && !rej.accepted && !rej.delegate_ok && !rej.fallback_override);

  // Explicit delegate_fallback=1 or permissive overrides rejection and flags fallback_override.
  auto fb = resolve_openssl_shadow_verify(true, true, 0, false, true);
  EXPECT_TRUE(fb.return_value == 1 && fb.accepted && fb.fallback_override);
  auto perm = resolve_openssl_shadow_verify(true, true, 0, true, false);
  EXPECT_TRUE(perm.return_value == 1 && perm.accepted && perm.fallback_override);

  // Missing upstream chain or unavailable shadow symbols -> graceful legacy accept.
  auto no_chain = resolve_openssl_shadow_verify(false, false, 0, false, false);
  EXPECT_TRUE(no_chain.return_value == 1 && no_chain.accepted && !no_chain.delegate_ok);
  auto no_syms = resolve_openssl_shadow_verify(true, false, 0, false, false);
  EXPECT_TRUE(no_syms.return_value == 1 && no_syms.accepted && !no_syms.delegate_ok);
}

void test_store_ctx_dedup_cache() {
  axiom::verify_logic::StoreCtxDedupCache<4> cache;
  int ctx1 = 1, ctx2 = 2, ssl1 = 10, ssl2 = 20, leaf1 = 100, leaf2 = 200;
  int res = -1, err = -1;

  EXPECT_TRUE(!cache.lookup(&ctx1, &ssl1, &leaf1, &res, &err));
  cache.put(&ctx1, &ssl1, &leaf1, 1, 0);
  // Multi-pass OpenSSL callbacks (e.g. check_id at depth=0 -> internal_verify depth=1 -> depth=0)
  // must keep hitting the cached result without premature erasure.
  for (int pass = 0; pass < 4; ++pass) {
    res = -1;
    err = -1;
    EXPECT_TRUE(cache.lookup(&ctx1, &ssl1, &leaf1, &res, &err));
    EXPECT_TRUE(res == 1 && err == 0);
  }

  // Heap address reuse of ctx1 with a different ssl or leaf MUST NOT collide!
  EXPECT_TRUE(!cache.lookup(&ctx1, &ssl2, &leaf1, &res, &err));
  EXPECT_TRUE(!cache.lookup(&ctx1, &ssl1, &leaf2, &res, &err));

  // Explicit erase clears entry (e.g. proxy_X509_verify_cert exit).
  cache.erase(&ctx1);
  EXPECT_TRUE(!cache.lookup(&ctx1, &ssl1, &leaf1, &res, &err));

  // Rejection outcomes (result == 0) are also cached until SSL_free / erase_by_ssl.
  cache.put(&ctx1, &ssl1, &leaf1, 1, 0);
  cache.put(&ctx2, &ssl1, &leaf2, 0, 19);
  EXPECT_TRUE(cache.lookup(&ctx2, &ssl1, &leaf2, &res, &err));
  EXPECT_TRUE(res == 0 && err == 19);
  EXPECT_TRUE(cache.active_count() == 2);
  cache.erase_by_ssl(&ssl1);
  EXPECT_TRUE(cache.active_count() == 0);
  EXPECT_TRUE(!cache.lookup(&ctx2, &ssl1, &leaf2, &res, &err));
}

void test_missing_original_callback_fails_closed() {
  // Policy matched but the original callback mapping is missing: reject in CA-bound mode.
  expect_outcome(resolve_custom_verify(true, false, 0, false), 1, false, true);
  // No policy match and no callback: unchanged fallback is rejection.
  expect_outcome(resolve_custom_verify(false, false, 0, false), 1, false, false);
  // Pass-through preserves the original callback result when it exists.
  expect_outcome(resolve_custom_verify(false, true, 1, false), 1, false, false);
  expect_outcome(resolve_custom_verify(false, true, 0, false), 0, false, false);
}

void test_tracked_map_is_lru_not_fifo() {
  TrackedMap<int, int, 3> m;
  m.put(1, 10);
  m.put(2, 20);
  m.put(3, 30);

  int value = 0;
  // Touch the oldest key; this must promote it above 2 and 3.
  EXPECT_TRUE(m.get(1, &value));
  EXPECT_TRUE(value == 10);

  // Inserting a fourth distinct key must now evict 2, not the hot key 1.
  m.put(4, 40);
  EXPECT_TRUE(m.size() == 3);
  EXPECT_TRUE(m.get(1, &value) && value == 10);
  EXPECT_TRUE(!m.get(2, &value));
  EXPECT_TRUE(m.get(3, &value) && value == 30);
  EXPECT_TRUE(m.get(4, &value) && value == 40);
}

void test_tracked_map_put_refreshes_and_erase_frees_capacity() {
  TrackedMap<int, int, 2> m;
  m.put(1, 10);
  m.put(2, 20);

  // Updating an existing key refreshes it and must not evict anything.
  m.put(1, 11);
  EXPECT_TRUE(m.size() == 2);
  m.put(3, 30);
  // Key 2 is now least recently used and should have been evicted.
  EXPECT_TRUE(!m.get(2, nullptr));
  int value = 0;
  EXPECT_TRUE(m.get(1, &value) && value == 11);
  EXPECT_TRUE(m.get(3, &value) && value == 30);

  m.erase(1);
  EXPECT_TRUE(m.size() == 1);
  EXPECT_TRUE(!m.get(1, nullptr));
  m.put(4, 40);
  EXPECT_TRUE(m.get(4, &value) && value == 40);
}

void test_standalone_tls_library_path_matching() {
  using axiom::plt_logic::is_standalone_tls_library_path;

  // Standalone system / APEX / bundled / APK-mapped TLS & crypto libraries.
  EXPECT_TRUE(is_standalone_tls_library_path("/apex/com.android.conscrypt/lib64/libssl.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/system/lib64/libssl.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/apex/com.android.conscrypt/lib64/libcrypto.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/base.apk!/lib/arm64-v8a/libssl.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl.so.1.1"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl.so.3"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl_1_1.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl-3.0.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libcrypto_3.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libboringssl.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libopenssl.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libwolfssl.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libmbedtls.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libmbedx509.so"));
  EXPECT_TRUE(is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libmbedcrypto.so"));

  // Caller / wrapper / app libraries MUST NOT be classified as standalone TLS libraries.
  EXPECT_TRUE(!is_standalone_tls_library_path(""));
  EXPECT_TRUE(!is_standalone_tls_library_path("/apex/com.android.conscrypt/lib64/libjavacrypto.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libconscrypt_jni.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl_wrapper.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl_jni.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libsslclient.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl_1_1_wrapper.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libssl.so."));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libcronet.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libcurl.so"));
  EXPECT_TRUE(!is_standalone_tls_library_path("/data/app/pkg/lib/arm64/libapp.so"));
}

void test_should_patch_tls_plt_slot_policy() {
  using axiom::plt_logic::should_patch_tls_plt_slot;

  // Cross-DSO calls are ALWAYS patched, including libjavacrypto -> libssl and libssl -> libcrypto.
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libjavacrypto.so", "SSL_get0_peer_certificates", false));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libjavacrypto.so", "SSL_get_session", false));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "X509_verify_cert", false));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libcurl.so", "SSL_SESSION_free", false));

  // Self-PLT inside standalone libssl.so / libwolfssl.so / libmbedtls.so is skipped for
  // internal session/lifecycle/getter calls.
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "SSL_get_session", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "SSL_get1_session", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "SSL_SESSION_free", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "SSL_CTX_free", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "SSL_free", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/apex/com.android.conscrypt/lib64/libssl.so", "SSL_get0_peer_certificates", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libwolfssl.so", "wolfSSL_free", true));
  EXPECT_TRUE(!should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libmbedtls.so", "mbedtls_ssl_free", true));

  // Intra-library verification seams stay enabled even on single-SO standalone TLS libraries.
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libopenssl.so", "X509_verify_cert", true));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libmbedtls.so", "mbedtls_x509_crt_verify", true));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libmbedtls.so", "mbedtls_x509_crt_verify_with_profile", true));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libmbedtls.so", "mbedtls_x509_crt_verify_restartable", true));

  // Monolithic business libraries statically embedding TLS symbols still allow self-PLT.
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libapp_net.so", "SSL_CTX_set_verify", true));
  EXPECT_TRUE(should_patch_tls_plt_slot(
      "/data/app/pkg/lib/arm64/libapp_net.so", "SSL_get_session", true));
}

}  // namespace

int main() {
  test_async_retry_does_not_publish_success();
  test_permissive_mode_overrides_invalid_but_marks_accepted();
  test_missing_original_callback_fails_closed();
  test_tracked_map_is_lru_not_fifo();
  test_tracked_map_put_refreshes_and_erase_frees_capacity();
  test_openssl_shadow_verify_policy();
  test_store_ctx_dedup_cache();
  test_standalone_tls_library_path_matching();
  test_should_patch_tls_plt_slot_policy();

  if (g_failures != 0) {
    std::fprintf(stderr, "%d check(s) failed\n", g_failures);
    return 1;
  }
  std::printf("native_hooks_logic_test: all checks passed\n");
  return 0;
}
