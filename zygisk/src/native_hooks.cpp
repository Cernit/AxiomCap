#include "native_hooks.h"

#include <android/log.h>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <deque>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "dl_monitor.h"
#include "ipc_io.h"
#include "java_provider_init.h"
#include "jni_conscrypt_hooks.h"
#include "native_hooks_logic.h"
#include "plt_hook.h"
#include "protocol.h"
#include "pthread_tls_slot.h"
#include "static_tls_scanner.h"
#include "xdl.h"

#ifdef AXIOM_DEBUG_LOGS
#define LOG_TAG "tls_rt"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#else
#define LOGI(...) ((void)0)
#define LOGW(...) ((void)0)
#endif

namespace axiom {

namespace {

constexpr int kSslVerifyOk = 0;
constexpr long kX509VOk = 0;
constexpr int kTlsExtHostName = 0;
constexpr size_t kMaxTlsLibSlots = 16;
constexpr size_t kMaxTrackedPointers = 2048;
constexpr size_t kMbedtlsCrtAllocSize = 4096;
constexpr long kCtxExDataOpenSsl = 0x5A01;
constexpr long kCtxExDataWolfSsl = 0x5A02;

using BoringCustomVerifyCb = int (*)(void* ssl, uint8_t* out_alert);
using OpenSslVerifyCb = int (*)(int preverify_ok, void* x509_store_ctx);
using OpenSslCertVerifyCb = int (*)(void* x509_store_ctx, void* arg);

using FnSslCtxSetCustomVerify = void (*)(void* ctx, int mode, BoringCustomVerifyCb cb);
using FnSslSetCustomVerify = void (*)(void* ssl, int mode, BoringCustomVerifyCb cb);
using FnSslCtxSetVerify = void (*)(void* ctx, int mode, OpenSslVerifyCb cb);
using FnSslSetVerify = void (*)(void* ssl, int mode, OpenSslVerifyCb cb);
using FnSslCtxSetCertVerifyCb = void (*)(void* ctx, OpenSslCertVerifyCb cb, void* arg);
using FnX509VerifyCert = int (*)(void* store_ctx);
using FnSslGetVerifyResult = long (*)(const void* ssl);
using FnSslFree = void (*)(void* ssl);
using FnSslCtxFree = void (*)(void* ctx);
using FnSslNew = void* (*)(void* ctx);
using FnSslCtxGetExNewIndex = int (*)(long argl, void* argp, void* new_func, void* dup_func,
                                      void* free_func);
using FnCryptoGetExNewIndex = int (*)(int class_index, long argl, void* argp, void* new_func,
                                      void* dup_func, void* free_func);
using FnSslCtxSetExData = int (*)(void* ctx, int idx, void* data);
using FnSslCtxGetExData = void* (*)(const void* ctx, int idx);

using FnSslGetSslCtx = void* (*)(const void* ssl);
using FnSslGet0PeerCerts = const void* (*)(const void* ssl);
using FnSkNum = size_t (*)(const void* sk);
using FnSkValue = void* (*)(const void* sk, size_t idx);
using FnSkNewNull = void* (*)();
using FnSkPush = size_t (*)(void* sk, void* elem);
using FnSkPopFree = void (*)(void* sk, void (*free_fn)(void*));
using FnCryptoBufferNew = void* (*)(const uint8_t* data, size_t len, void* pool);
using FnCryptoBufferFree = void (*)(void* buf);
using FnCryptoBufferData = const uint8_t* (*)(const void* buf);
using FnCryptoBufferLen = size_t (*)(const void* buf);
using FnSslGetPeerCertChain = void* (*)(const void* ssl);
using FnSslGetPeerCert = void* (*)(const void* ssl);
using FnD2iX509 = void* (*)(void** px, const uint8_t** in, long len);
using FnI2dX509 = int (*)(void* x509, uint8_t** out);
using FnX509Free = void (*)(void* x509);
using FnSslGetServerName = const char* (*)(const void* ssl, int type);
using FnX509StoreCtxGet0Cert = void* (*)(void* ctx);
using FnX509StoreCtxGet0Chain = void* (*)(const void* ctx);
using FnX509StoreCtxSetError = void (*)(void* ctx, int err);
using FnX509StoreCtxGetError = int (*)(const void* ctx);
using FnX509StoreCtxGetErrorDepth = int (*)(const void* ctx);
using FnX509StoreCtxGetExData = void* (*)(void* ctx, int idx);
using FnX509StoreCtxSetExData = int (*)(void* ctx, int idx, void* data);
using FnX509StoreCtxNew = void* (*)(void);
using FnX509StoreCtxFree = void (*)(void* ctx);
using FnX509StoreCtxInit = int (*)(void* ctx, void* store, void* x509, void* chain);
using FnX509StoreCtxSetVerifyCb = void (*)(void* ctx, OpenSslVerifyCb cb);
using FnX509StoreCtxGet0Store = void* (*)(const void* ctx);
using FnX509StoreCtxGet0Param = void* (*)(const void* ctx);
using FnX509VerifyParamInherit = int (*)(void* to, const void* from);
using FnSslGetExDataIdx = int (*)(void);

using FnSslGetSession = void* (*)(const void* ssl);
using FnSslSessionFree = void (*)(void* session);
using FnSslSessionGet0Peer = void* (*)(const void* session);
using FnSslSessionGet0PeerCerts = const void* (*)(const void* session);
using FnSslGet0DataLen = void (*)(const void* ssl, const uint8_t** out_data, size_t* out_len);

using FnWolfSslX509GetDer = const uint8_t* (*)(const void* x509, int* out_sz);
using FnWolfSslD2iX509 = void* (*)(void** px, const uint8_t** in, int len);

using FnMbedtlsVerify = int (*)(void* crt,
                                void* trust_ca,
                                void* ca_crl,
                                const char* cn,
                                uint32_t* flags,
                                int (*f_vrfy)(void*, void*, int, uint32_t*),
                                void* p_vrfy);
using FnMbedtlsVerifyWithProfile = int (*)(void* crt,
                                           void* trust_ca,
                                           void* ca_crl,
                                           const void* profile,
                                           const char* cn,
                                           uint32_t* flags,
                                           int (*f_vrfy)(void*, void*, int, uint32_t*),
                                           void* p_vrfy);
using FnMbedtlsVerifyRestartable = int (*)(void* crt,
                                           void* trust_ca,
                                           void* ca_crl,
                                           const void* profile,
                                           const char* cn,
                                           uint32_t* flags,
                                           int (*f_vrfy)(void*, void*, int, uint32_t*),
                                           void* p_vrfy,
                                           void* rs_ctx);
using FnMbedtlsSslGetPeerCert = const void* (*)(const void* ssl);
using FnMbedtlsSslFree = void (*)(void* ssl);
using FnMbedtlsCrtInit = void (*)(void* crt);
using FnMbedtlsCrtParseDer = int (*)(void* crt, const uint8_t* buf, size_t buflen);
using FnMbedtlsCrtFree = void (*)(void* crt);

struct CertVerifyCbEntry {
  OpenSslCertVerifyCb cb = nullptr;
  void* arg = nullptr;
};

struct TlsLibSyms {
  uintptr_t fbase = 0;

  // Original hooked functions (per library slot)
  FnSslCtxSetCustomVerify orig_ssl_ctx_set_custom_verify = nullptr;
  FnSslSetCustomVerify orig_ssl_set_custom_verify = nullptr;
  FnSslCtxSetVerify orig_ssl_ctx_set_verify = nullptr;
  FnSslSetVerify orig_ssl_set_verify = nullptr;
  FnSslCtxSetCertVerifyCb orig_ssl_ctx_set_cert_verify_cb = nullptr;
  FnX509VerifyCert orig_x509_verify_cert = nullptr;
  FnSslGetVerifyResult orig_ssl_get_verify_result = nullptr;
  FnSslFree orig_ssl_free = nullptr;
  FnSslCtxFree orig_ssl_ctx_free = nullptr;
  FnSslNew orig_ssl_new = nullptr;
  FnSslGet0PeerCerts orig_ssl_get0_peer_certs = nullptr;
  FnSslGetPeerCert orig_ssl_get_peer_cert = nullptr;
  FnSslGetPeerCert orig_ssl_get1_peer_cert = nullptr;
  FnSslGetPeerCert orig_ssl_get0_peer_cert = nullptr;
  FnSslGetPeerCertChain orig_ssl_get_peer_cert_chain = nullptr;
  FnSslGetPeerCertChain orig_ssl_get0_verified_chain = nullptr;
  FnX509StoreCtxGet0Chain orig_x509_store_ctx_get0_chain = nullptr;
  FnSslGetSession orig_ssl_get_session = nullptr;
  FnSslGetSession orig_ssl_get1_session = nullptr;
  FnSslSessionFree orig_ssl_session_free = nullptr;
  FnSslSessionGet0Peer orig_ssl_session_get0_peer = nullptr;
  FnSslSessionGet0PeerCerts orig_ssl_session_get0_peer_certs = nullptr;
  FnSslGet0DataLen orig_ssl_get0_sct_list = nullptr;
  FnSslGet0DataLen orig_ssl_get0_ocsp_resp = nullptr;
  FnMbedtlsVerify orig_mbedtls_verify = nullptr;
  FnMbedtlsVerifyWithProfile orig_mbedtls_verify_with_profile = nullptr;
  FnMbedtlsVerifyRestartable orig_mbedtls_verify_restartable = nullptr;
  FnMbedtlsSslGetPeerCert orig_mbedtls_ssl_get_peer_cert = nullptr;
  FnMbedtlsSslFree orig_mbedtls_ssl_free = nullptr;
  FnSslCtxSetVerify orig_wolfssl_ctx_set_verify = nullptr;
  FnSslSetVerify orig_wolfssl_set_verify = nullptr;
  FnSslGetVerifyResult orig_wolfssl_get_verify_result = nullptr;
  FnSslGetPeerCert orig_wolfssl_get_peer_cert = nullptr;
  FnSslFree orig_wolfssl_free = nullptr;
  FnSslCtxFree orig_wolfssl_ctx_free = nullptr;
  FnSslNew orig_wolfssl_new = nullptr;

  // Helper symbols resolved from same TLS/crypto library
  FnSslGetSslCtx ssl_get_ssl_ctx = nullptr;
  FnSslGet0PeerCerts ssl_get0_peer_certs = nullptr;
  FnSkNum sk_num = nullptr;
  FnSkValue sk_value = nullptr;
  FnSkNewNull sk_new_null = nullptr;
  FnSkPush sk_push = nullptr;
  FnSkPopFree sk_pop_free = nullptr;
  FnCryptoBufferNew crypto_buffer_new = nullptr;
  FnCryptoBufferFree crypto_buffer_free = nullptr;
  FnCryptoBufferData crypto_buffer_data = nullptr;
  FnCryptoBufferLen crypto_buffer_len = nullptr;
  FnSslGetPeerCertChain ssl_get_peer_cert_chain = nullptr;
  FnSslGetPeerCert ssl_get_peer_cert = nullptr;
  FnD2iX509 d2i_x509 = nullptr;
  FnI2dX509 i2d_x509 = nullptr;
  FnX509Free x509_free = nullptr;
  FnSslGetServerName ssl_get_servername = nullptr;
  FnX509VerifyCert x509_verify_cert = nullptr;
  FnX509StoreCtxGet0Cert x509_store_ctx_get0_cert = nullptr;
  FnX509StoreCtxSetError x509_store_ctx_set_error = nullptr;
  FnX509StoreCtxGetError x509_store_ctx_get_error = nullptr;
  FnX509StoreCtxGetErrorDepth x509_store_ctx_get_error_depth = nullptr;
  FnX509StoreCtxGetExData x509_store_ctx_get_ex_data = nullptr;
  FnX509StoreCtxSetExData x509_store_ctx_set_ex_data = nullptr;
  FnX509StoreCtxNew x509_store_ctx_new = nullptr;
  FnX509StoreCtxFree x509_store_ctx_free = nullptr;
  FnX509StoreCtxInit x509_store_ctx_init = nullptr;
  FnX509StoreCtxSetVerifyCb x509_store_ctx_set_verify_cb = nullptr;
  FnX509StoreCtxGet0Store x509_store_ctx_get0_store = nullptr;
  FnX509StoreCtxGet0Param x509_store_ctx_get0_param = nullptr;
  FnX509VerifyParamInherit x509_verify_param_inherit = nullptr;
  FnSslGetExDataIdx ssl_get_ex_data_idx = nullptr;
  FnSslSessionGet0Peer ssl_session_get0_peer = nullptr;
  FnSslSessionGet0PeerCerts ssl_session_get0_peer_certs = nullptr;

  // Native WolfSSL helpers (work even without --enable-opensslextra)
  FnSslGetSslCtx wolfssl_get_ssl_ctx = nullptr;
  FnSslGetServerName wolfssl_get_servername = nullptr;
  FnX509StoreCtxGet0Cert wolfssl_store_ctx_get0_cert = nullptr;
  FnX509StoreCtxSetError wolfssl_store_ctx_set_error = nullptr;
  FnX509StoreCtxGetExData wolfssl_store_ctx_get_ex_data = nullptr;
  FnSslGetExDataIdx wolfssl_get_ex_data_idx = nullptr;
  FnWolfSslX509GetDer wolfssl_x509_get_der = nullptr;
  FnI2dX509 wolfssl_i2d_x509 = nullptr;
  FnWolfSslD2iX509 wolfssl_d2i_x509 = nullptr;
  FnX509Free wolfssl_x509_free = nullptr;
  FnSslGetPeerCert wolfssl_get_peer_cert = nullptr;

  // Native MbedTLS helpers for peer certificate chain replay
  FnMbedtlsCrtInit mbedtls_crt_init = nullptr;
  FnMbedtlsCrtParseDer mbedtls_crt_parse_der = nullptr;
  FnMbedtlsCrtFree mbedtls_crt_free = nullptr;

  // CTX ex_data guard: the free callback runs only when the TLS library drops the
  // final reference, so callback maps never need to be kept after true destruction.
  FnSslCtxGetExNewIndex ssl_ctx_get_ex_new_index = nullptr;
  FnCryptoGetExNewIndex ssl_crypto_get_ex_new_index = nullptr;
  FnSslCtxSetExData ssl_ctx_set_ex_data = nullptr;
  FnSslCtxGetExData ssl_ctx_get_ex_data = nullptr;
  int ctx_ex_data_idx = -1;
  FnSslCtxGetExNewIndex wolfssl_ctx_get_ex_new_index = nullptr;
  FnSslCtxSetExData wolfssl_ctx_set_ex_data = nullptr;
  FnSslCtxGetExData wolfssl_ctx_get_ex_data = nullptr;
  int wolf_ctx_ex_data_idx = -1;
};

enum class NativeCacheKind {
  kBoringChainStack,
  kOpenSslChainStack,
  kOpenSslLeafX509,
  kMbedtlsPeerCrt,
};

struct RetiredNativeHandle {
  NativeCacheKind kind;
  void* ptr = nullptr;
  size_t slot = kMaxTlsLibSlots;
};

struct CachedSslShadow {
  ShadowCertBundle bundle;
  void* boring_chain_stack = nullptr;   // STACK_OF(CRYPTO_BUFFER)* owned until SSL_free
  size_t boring_slot = kMaxTlsLibSlots;
  void* openssl_chain_stack = nullptr;  // STACK_OF(X509)* owned until SSL_free
  size_t openssl_slot = kMaxTlsLibSlots;
  void* openssl_leaf_x509 = nullptr;    // X509* owned until SSL_free (SSL_get0_peer_certificate)
  size_t openssl_leaf_slot = kMaxTlsLibSlots;
  void* mbedtls_peer_crt = nullptr;     // mbedtls_x509_crt* owned until mbedtls_ssl_free
  size_t mbedtls_slot = kMaxTlsLibSlots;
  // Native views previously handed out to callers. They must stay alive until the
  // TLS object is freed because the public getters return borrowed pointers.
  std::vector<RetiredNativeHandle> retired;
};

struct CachedSessionShadow {
  ShadowCertBundle bundle;
  void* openssl_leaf_x509 = nullptr;
  size_t openssl_leaf_slot = kMaxTlsLibSlots;
  void* boring_chain_stack = nullptr;
  size_t boring_slot = kMaxTlsLibSlots;
  int ref_hint = 1;
  std::vector<RetiredNativeHandle> retired;
};

struct VerifiedSslRing {
  std::mutex mu;
  std::array<const void*, kMaxTrackedPointers> slots{};
  size_t cursor = 0;

  void mark(const void* ssl) {
    if (ssl == nullptr) return;
    std::lock_guard<std::mutex> lock(mu);
    for (const void* p : slots) {
      if (p == ssl) return;
    }
    slots[cursor] = ssl;
    cursor = (cursor + 1) % slots.size();
  }

  bool contains(const void* ssl) {
    if (ssl == nullptr) return false;
    std::lock_guard<std::mutex> lock(mu);
    for (const void* p : slots) {
      if (p == ssl) return true;
    }
    return false;
  }

  void erase(const void* ssl) {
    if (ssl == nullptr) return;
    std::lock_guard<std::mutex> lock(mu);
    for (const void*& p : slots) {
      if (p == ssl) p = nullptr;
    }
  }
};

struct RuntimeState {
  RuntimePolicy policy;

  std::mutex verifier_mu;
  ShadowVerifier verifier;
  std::string ca_sha256;
  std::string ca_subject_hash;

  // Companion IPC mutex & live query / key hot-refresh cache
  std::mutex ipc_mu;
  std::atomic<bool> live_cached_value{false};
  std::atomic<bool> live_permissive_value{false};
  std::atomic<bool> live_delegate_fallback{false};
  std::atomic<bool> live_bundle_shm{false};
  std::atomic<int64_t> live_cached_at_ms{0};
  std::atomic<int64_t> last_key_refresh_ms{0};
  std::atomic<uint64_t> last_shm_seq{0};
  std::atomic<bool> verifier_has_key{false};
  std::atomic<bool> companion_disconnected{false};
  std::atomic<bool> javacrypto_verify_plt_hooked{false};
  std::atomic<bool> javacrypto_peer_certs_plt_hooked{false};

  // Throttled event batching (flushed at most every 2s per process)
  std::mutex event_mu;
  std::array<uint32_t, kMaxEventTypeIndex + 1> pending_events{};
  uint32_t last_detail_code = 0;
  std::atomic<bool> event_flush_scheduled{false};
  int64_t last_event_flush_ms = 0;

  // PLT hook tracking
  std::mutex plt_mu;
  std::unordered_set<uintptr_t> plt_patched_bases;

  // Per-library resolved TLS symbols & callback registries (LRU-bounded)
  std::mutex tls_mu;
  std::array<TlsLibSyms, kMaxTlsLibSlots> lib_slots{};
  size_t lib_slot_count = 0;
  TrackedMap<const void*, BoringCustomVerifyCb> ctx_custom_cbs;
  TrackedMap<const void*, BoringCustomVerifyCb> ssl_custom_cbs;
  TrackedMap<const void*, OpenSslVerifyCb> ctx_verify_cbs;
  TrackedMap<const void*, OpenSslVerifyCb> ssl_verify_cbs;
  TrackedMap<const void*, CertVerifyCbEntry> ctx_cert_verify_cbs;
  TrackedMap<const void*, OpenSslVerifyCb> wolf_ctx_verify_cbs;
  TrackedMap<const void*, OpenSslVerifyCb> wolf_ssl_verify_cbs;
  VerifiedSslRing verified_ssls;

  // Process-wide bounded deduplication cache for OpenSSL verify callbacks so single-SO
  // X509_verify_cert multi-depth / multi-pass invocations run shadow verification once
  // per handshake and cross-thread SSL_free cleanly invalidates entries.
  std::mutex dedup_mu;
  verify_logic::StoreCtxDedupCache<64> store_ctx_dedup;

  // Per-SSL* ShadowCertBundle + native chain cache (FIFO-bounded at kMaxTrackedPointers)
  std::mutex bundle_mu;
  std::unordered_map<const void*, CachedSslShadow> ssl_bundles;
  std::deque<const void*> ssl_bundle_lru;

  // Per-SSL_SESSION* ShadowCertBundle + borrowed native views (never mutates SSL_SESSION internals)
  std::unordered_map<const void*, CachedSessionShadow> session_bundles;
  std::deque<const void*> session_bundle_lru;
  std::unordered_map<const void*, const void*> ssl_to_session;
};

RuntimeState& rt() {
  static RuntimeState* instance = new RuntimeState();
  return *instance;
}

void on_ssl_ctx_ex_data_free(void* parent,
                             void* ptr,
                             void* ad,
                             int idx,
                             long argl,
                             void* argp) {
  (void)ptr;
  (void)ad;
  (void)idx;
  (void)argp;
  if (parent == nullptr) return;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.tls_mu);
  if (argl == kCtxExDataWolfSsl) {
    st.wolf_ctx_verify_cbs.erase(parent);
  } else if (argl == kCtxExDataOpenSsl) {
    st.ctx_custom_cbs.erase(parent);
    st.ctx_verify_cbs.erase(parent);
    st.ctx_cert_verify_cbs.erase(parent);
  }
}

int64_t steady_now_ms() {
  using namespace std::chrono;
  return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

int64_t wall_now_sec() {
  return static_cast<int64_t>(std::time(nullptr));
}

void close_companion_locked(RuntimeState& st) {
  if (st.policy.companion_fd >= 0) {
    close(st.policy.companion_fd);
    st.policy.companion_fd = -1;
    if (!st.companion_disconnected.exchange(true, std::memory_order_acq_rel)) {
      LOGW("Companion IPC disconnected for %s (pid=%d); static TLS, permissive mode, and key hot-refresh degraded until app restart",
           st.policy.package_name.c_str(), st.policy.pid);
    }
  }
}

void free_native_handle(NativeCacheKind kind, void* ptr, size_t slot) {
  if (ptr == nullptr || slot >= kMaxTlsLibSlots) return;
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[slot];
  }
  switch (kind) {
    case NativeCacheKind::kBoringChainStack:
      if (syms.sk_pop_free != nullptr && syms.crypto_buffer_free != nullptr) {
        syms.sk_pop_free(ptr, syms.crypto_buffer_free);
      }
      break;
    case NativeCacheKind::kOpenSslChainStack:
      if (syms.sk_pop_free != nullptr && syms.x509_free != nullptr) {
        syms.sk_pop_free(ptr, syms.x509_free);
      }
      break;
    case NativeCacheKind::kOpenSslLeafX509:
      if (syms.x509_free != nullptr) syms.x509_free(ptr);
      break;
    case NativeCacheKind::kMbedtlsPeerCrt:
      if (syms.mbedtls_crt_free != nullptr) syms.mbedtls_crt_free(ptr);
      std::free(ptr);
      break;
  }
}

void free_cached_native_stacks(CachedSslShadow& entry) {
  free_native_handle(NativeCacheKind::kBoringChainStack, entry.boring_chain_stack,
                     entry.boring_slot);
  entry.boring_chain_stack = nullptr;
  entry.boring_slot = kMaxTlsLibSlots;
  free_native_handle(NativeCacheKind::kOpenSslChainStack, entry.openssl_chain_stack,
                     entry.openssl_slot);
  entry.openssl_chain_stack = nullptr;
  entry.openssl_slot = kMaxTlsLibSlots;
  free_native_handle(NativeCacheKind::kOpenSslLeafX509, entry.openssl_leaf_x509,
                     entry.openssl_leaf_slot);
  entry.openssl_leaf_x509 = nullptr;
  entry.openssl_leaf_slot = kMaxTlsLibSlots;
  free_native_handle(NativeCacheKind::kMbedtlsPeerCrt, entry.mbedtls_peer_crt,
                     entry.mbedtls_slot);
  entry.mbedtls_peer_crt = nullptr;
  entry.mbedtls_slot = kMaxTlsLibSlots;
  for (const auto& handle : entry.retired) {
    free_native_handle(handle.kind, handle.ptr, handle.slot);
  }
  entry.retired.clear();
}

// Drop the current native views from CachedSslShadow without freeing them. Used when
// the replayed chain changes for an SSL object that callers may still hold pointers
// into; the handles are released together with the SSL cache entry.
void retire_cached_native_stacks(CachedSslShadow& entry) {
  if (entry.boring_chain_stack != nullptr) {
    entry.retired.push_back(
        {NativeCacheKind::kBoringChainStack, entry.boring_chain_stack, entry.boring_slot});
    entry.boring_chain_stack = nullptr;
    entry.boring_slot = kMaxTlsLibSlots;
  }
  if (entry.openssl_chain_stack != nullptr) {
    entry.retired.push_back(
        {NativeCacheKind::kOpenSslChainStack, entry.openssl_chain_stack, entry.openssl_slot});
    entry.openssl_chain_stack = nullptr;
    entry.openssl_slot = kMaxTlsLibSlots;
  }
  if (entry.openssl_leaf_x509 != nullptr) {
    entry.retired.push_back(
        {NativeCacheKind::kOpenSslLeafX509, entry.openssl_leaf_x509, entry.openssl_leaf_slot});
    entry.openssl_leaf_x509 = nullptr;
    entry.openssl_leaf_slot = kMaxTlsLibSlots;
  }
  if (entry.mbedtls_peer_crt != nullptr) {
    entry.retired.push_back(
        {NativeCacheKind::kMbedtlsPeerCrt, entry.mbedtls_peer_crt, entry.mbedtls_slot});
    entry.mbedtls_peer_crt = nullptr;
    entry.mbedtls_slot = kMaxTlsLibSlots;
  }
}

void free_cached_session_handles(CachedSessionShadow& entry) {
  free_native_handle(NativeCacheKind::kOpenSslLeafX509, entry.openssl_leaf_x509,
                     entry.openssl_leaf_slot);
  entry.openssl_leaf_x509 = nullptr;
  entry.openssl_leaf_slot = kMaxTlsLibSlots;
  free_native_handle(NativeCacheKind::kBoringChainStack, entry.boring_chain_stack,
                     entry.boring_slot);
  entry.boring_chain_stack = nullptr;
  entry.boring_slot = kMaxTlsLibSlots;
  for (const auto& handle : entry.retired) {
    free_native_handle(handle.kind, handle.ptr, handle.slot);
  }
  entry.retired.clear();
}

void release_session_bundle_ref_locked(RuntimeState& st, const void* session) {
  if (session == nullptr) return;
  auto it = st.session_bundles.find(session);
  if (it == st.session_bundles.end()) return;
  it->second.ref_hint -= 1;
  if (it->second.ref_hint <= 0) {
    free_cached_session_handles(it->second);
    st.session_bundles.erase(it);
    if (st.session_bundle_lru.size() > kMaxTrackedPointers * 2) {
      std::deque<const void*> compacted;
      for (const void* p : st.session_bundle_lru) {
        if (st.session_bundles.find(p) != st.session_bundles.end()) compacted.push_back(p);
      }
      st.session_bundle_lru = std::move(compacted);
    }
  }
}

bool lookup_shadow_bundle_for_session(const void* session, ShadowCertBundle* out) {
  if (session == nullptr || out == nullptr) return false;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.bundle_mu);
  auto it = st.session_bundles.find(session);
  if (it == st.session_bundles.end()) return false;
  *out = it->second.bundle;
  return true;
}

void cache_shadow_bundle_for_session(const void* session,
                                     const void* ssl,
                                     const ShadowCertBundle& bundle,
                                     bool add_ref) {
  if (session == nullptr || bundle.upstream_certs.empty()) return;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.bundle_mu);
  bool linked_new_ssl = false;
  if (ssl != nullptr) {
    auto sit = st.ssl_to_session.find(ssl);
    if (sit == st.ssl_to_session.end()) {
      st.ssl_to_session.emplace(ssl, session);
      linked_new_ssl = true;
    } else if (sit->second != session) {
      const void* prev_session = sit->second;
      sit->second = session;
      linked_new_ssl = true;
      release_session_bundle_ref_locked(st, prev_session);
    }
  }
  auto it = st.session_bundles.find(session);
  if (it != st.session_bundles.end()) {
    if (linked_new_ssl) it->second.ref_hint += 1;
    if (add_ref) it->second.ref_hint += 1;
    if (it->second.bundle.upstream_certs != bundle.upstream_certs) {
      if (it->second.openssl_leaf_x509 != nullptr) {
        it->second.retired.push_back({NativeCacheKind::kOpenSslLeafX509,
                                      it->second.openssl_leaf_x509,
                                      it->second.openssl_leaf_slot});
        it->second.openssl_leaf_x509 = nullptr;
        it->second.openssl_leaf_slot = kMaxTlsLibSlots;
      }
      if (it->second.boring_chain_stack != nullptr) {
        it->second.retired.push_back({NativeCacheKind::kBoringChainStack,
                                      it->second.boring_chain_stack,
                                      it->second.boring_slot});
        it->second.boring_chain_stack = nullptr;
        it->second.boring_slot = kMaxTlsLibSlots;
      }
      it->second.bundle = bundle;
    }
    return;
  }
  while (st.session_bundles.size() >= kMaxTrackedPointers && !st.session_bundle_lru.empty()) {
    const void* victim = st.session_bundle_lru.front();
    st.session_bundle_lru.pop_front();
    auto vit = st.session_bundles.find(victim);
    if (vit != st.session_bundles.end()) {
      free_cached_session_handles(vit->second);
      st.session_bundles.erase(vit);
    }
  }
  CachedSessionShadow entry;
  entry.bundle = bundle;
  entry.ref_hint = (linked_new_ssl ? 1 : 0) + (add_ref ? 1 : 0);
  if (entry.ref_hint == 0) entry.ref_hint = 1;
  st.session_bundles.emplace(session, std::move(entry));
  st.session_bundle_lru.push_back(session);
}

void release_session_bundle_ref(const void* session) {
  if (session == nullptr) return;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.bundle_mu);
  release_session_bundle_ref_locked(st, session);
}

void flush_events_now() {
  auto& st = rt();
  std::array<uint32_t, kMaxEventTypeIndex + 1> batch{};
  uint32_t detail = 0;
  {
    std::lock_guard<std::mutex> lock(st.event_mu);
    batch = st.pending_events;
    st.pending_events.fill(0);
    detail = st.last_detail_code;
    st.last_event_flush_ms = steady_now_ms();
    st.event_flush_scheduled.store(false, std::memory_order_release);
  }

  std::lock_guard<std::mutex> ipc_lock(st.ipc_mu);
  if (st.policy.companion_fd < 0) return;

  for (size_t i = 1; i < batch.size(); ++i) {
    if (batch[i] == 0) continue;
    ReportEventReq req{};
    req.pid = st.policy.pid;
    req.event_type = static_cast<uint32_t>(i);
    req.delta_count = batch[i];
    req.detail_code = detail;
    copy_cstr(req.package_name, sizeof(req.package_name), st.policy.package_name.c_str());
    if (!send_ipc_frame(st.policy.companion_fd, IpcOp::kReportEvent, &req, sizeof(req))) {
      close_companion_locked(st);
      return;
    }
  }
}

// Reads LivePolicyShm lock-free and syncs verifier key + CA identity when seq changes or lease expires.
bool sync_from_live_shm(RuntimeState& st) {
  if (st.policy.live_shm == nullptr) return false;
  LivePolicySnapshot snap{};
  if (!read_live_policy_shm(st.policy.live_shm, &snap)) {
    st.live_cached_value.store(false, std::memory_order_relaxed);
    st.live_permissive_value.store(false, std::memory_order_relaxed);
    return false;
  }

  int64_t now_sec = wall_now_sec();
  bool live = snap.is_capture_live(now_sec);
  bool live_perm = snap.is_permissive_live(now_sec);
  st.live_cached_value.store(live, std::memory_order_relaxed);
  st.live_permissive_value.store(live_perm, std::memory_order_relaxed);
  st.live_delegate_fallback.store(live && snap.replay_delegate_fallback(),
                                  std::memory_order_relaxed);
  st.live_bundle_shm.store(live && snap.bundle_transport_shm(), std::memory_order_relaxed);

  bool seq_changed = (snap.seq != st.last_shm_seq.load(std::memory_order_acquire));
  bool need_clear_key =
      (!live || snap.has_mac_key == 0) && st.verifier_has_key.load(std::memory_order_acquire);
  if (seq_changed || need_clear_key) {
    std::lock_guard<std::mutex> vlock(st.verifier_mu);
    if (live && snap.has_mac_key != 0) {
      st.verifier.set_session_key(snap.session_mac_gen, snap.session_mac_key);
      st.verifier_has_key.store(true, std::memory_order_release);
    } else {
      st.verifier.clear_session_key();
      st.verifier_has_key.store(false, std::memory_order_release);
    }
    if (snap.ca_sha256[0] != '\0') {
      st.ca_sha256 = safe_fixed_string(snap.ca_sha256, sizeof(snap.ca_sha256));
    }
    if (snap.ca_subject_hash[0] != '\0') {
      st.ca_subject_hash = safe_fixed_string(snap.ca_subject_hash, sizeof(snap.ca_subject_hash));
    }
    st.last_shm_seq.store(snap.seq, std::memory_order_release);
  }
  return live;
}

// Performs OP_QUERY_LIVE over companion socket and updates both live_cached_value and session_mac_key.
bool query_companion_live_locked(RuntimeState& st, int64_t now_ms) {
  if (st.policy.companion_fd < 0) {
    st.live_cached_value.store(false, std::memory_order_relaxed);
    st.live_permissive_value.store(false, std::memory_order_relaxed);
    st.live_cached_at_ms.store(now_ms, std::memory_order_release);
    return false;
  }

  AxiomIpcHeader hdr{};
  std::vector<uint8_t> resp_bytes;
  bool ok = send_ipc_frame(st.policy.companion_fd, IpcOp::kQueryLive, nullptr, 0) &&
            recv_ipc_frame(st.policy.companion_fd, &hdr, &resp_bytes) &&
            static_cast<IpcOp>(hdr.op) == IpcOp::kQueryLive &&
            resp_bytes.size() == sizeof(QueryLiveResp);
  if (!ok) {
    close_companion_locked(st);
    st.live_cached_value.store(false, std::memory_order_relaxed);
    st.live_permissive_value.store(false, std::memory_order_relaxed);
    st.live_cached_at_ms.store(now_ms, std::memory_order_release);
    return false;
  }

  QueryLiveResp resp{};
  std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
  bool active = (resp.enabled != 0 && resp.capture_active != 0);
  st.live_cached_value.store(active, std::memory_order_relaxed);
  st.live_permissive_value.store(active && resp.permissive != 0, std::memory_order_relaxed);
  st.live_delegate_fallback.store(
      active && ((resp.extra_flags & kLiveFlagReplayDelegateFallback) != 0),
      std::memory_order_relaxed);
  st.live_bundle_shm.store(active && ((resp.extra_flags & kLiveFlagBundleTransportShm) != 0),
                           std::memory_order_relaxed);
  st.live_cached_at_ms.store(now_ms, std::memory_order_release);
  st.last_key_refresh_ms.store(now_ms, std::memory_order_release);

  {
    std::lock_guard<std::mutex> vlock(st.verifier_mu);
    if (active && resp.has_mac_key != 0) {
      st.verifier.set_session_key(resp.session_mac_gen, resp.session_mac_key);
      st.verifier_has_key.store(true, std::memory_order_release);
    } else {
      st.verifier.clear_session_key();
      st.verifier_has_key.store(false, std::memory_order_release);
    }
    std::string live_sha = safe_fixed_string(resp.ca_sha256, sizeof(resp.ca_sha256));
    std::string live_sub = safe_fixed_string(resp.ca_subject_hash, sizeof(resp.ca_subject_hash));
    if (!live_sha.empty()) st.ca_sha256 = std::move(live_sha);
    if (!live_sub.empty()) st.ca_subject_hash = std::move(live_sub);
  }
  return active;
}

void maybe_hot_refresh_session_key() {
  auto& st = rt();
  int64_t now = steady_now_ms();
  int64_t last = st.last_key_refresh_ms.load(std::memory_order_acquire);
  if (last != 0 && (now - last) < 2000) return;  // Rate-limited to at most once every 2s.

  std::lock_guard<std::mutex> lock(st.ipc_mu);
  now = steady_now_ms();
  last = st.last_key_refresh_ms.load(std::memory_order_acquire);
  if (last != 0 && (now - last) < 2000) return;
  if (st.policy.companion_fd < 0) return;
  (void)query_companion_live_locked(st, now);
}

void* resolve_sym(void* handle, const char* name) {
  if (handle == nullptr) return nullptr;
  void* sym = xdl_sym(handle, name, nullptr);
  if (sym == nullptr) sym = xdl_dsym(handle, name, nullptr);
  return sym;
}

void* resolve_sym_with_fallback(void* primary, void* crypto_fallback, const char* name) {
  void* p = resolve_sym(primary, name);
  if (p == nullptr && crypto_fallback != nullptr) p = resolve_sym(crypto_fallback, name);
  return p;
}

size_t get_or_register_tls_slot(void* callee_addr) {
  if (callee_addr == nullptr) return kMaxTlsLibSlots;
  xdl_info_t info{};
  void* cache = nullptr;
  if (xdl_addr(callee_addr, &info, &cache) == 0 || info.dli_fbase == nullptr) {
    xdl_addr_clean(&cache);
    return kMaxTlsLibSlots;
  }
  uintptr_t fbase = reinterpret_cast<uintptr_t>(info.dli_fbase);
  std::string fname = info.dli_fname ? info.dli_fname : "";
  xdl_addr_clean(&cache);

  auto& st = rt();
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    for (size_t i = 0; i < st.lib_slot_count; ++i) {
      if (st.lib_slots[i].fbase == fbase) return i;
    }
  }

  void* h_primary = fname.empty() ? nullptr : xdl_open(fname.c_str(), XDL_DEFAULT);
  void* h_crypto = nullptr;
  if (!fname.empty()) {
    size_t pos = fname.rfind("libssl");
    if (pos != std::string::npos) {
      std::string crypto_path = fname.substr(0, pos) + "libcrypto" + fname.substr(pos + 6);
      h_crypto = xdl_open(crypto_path.c_str(), XDL_DEFAULT);
    }
  }
  if (h_crypto == nullptr) {
    h_crypto = xdl_open("libcrypto.so", XDL_DEFAULT);
  }

  TlsLibSyms syms{};
  syms.fbase = fbase;
  syms.ssl_get_ssl_ctx = reinterpret_cast<FnSslGetSslCtx>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_SSL_CTX"));
  syms.ssl_get0_peer_certs = reinterpret_cast<FnSslGet0PeerCerts>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get0_peer_certificates"));
  syms.sk_num = reinterpret_cast<FnSkNum>(
      resolve_sym_with_fallback(h_primary, h_crypto, "sk_num"));
  if (syms.sk_num == nullptr) {
    syms.sk_num = reinterpret_cast<FnSkNum>(
        resolve_sym_with_fallback(h_primary, h_crypto, "OPENSSL_sk_num"));
  }
  syms.sk_value = reinterpret_cast<FnSkValue>(
      resolve_sym_with_fallback(h_primary, h_crypto, "sk_value"));
  if (syms.sk_value == nullptr) {
    syms.sk_value = reinterpret_cast<FnSkValue>(
        resolve_sym_with_fallback(h_primary, h_crypto, "OPENSSL_sk_value"));
  }
  syms.sk_new_null = reinterpret_cast<FnSkNewNull>(
      resolve_sym_with_fallback(h_primary, h_crypto, "sk_new_null"));
  if (syms.sk_new_null == nullptr) {
    syms.sk_new_null = reinterpret_cast<FnSkNewNull>(
        resolve_sym_with_fallback(h_primary, h_crypto, "OPENSSL_sk_new_null"));
  }
  syms.sk_push = reinterpret_cast<FnSkPush>(
      resolve_sym_with_fallback(h_primary, h_crypto, "sk_push"));
  if (syms.sk_push == nullptr) {
    syms.sk_push = reinterpret_cast<FnSkPush>(
        resolve_sym_with_fallback(h_primary, h_crypto, "OPENSSL_sk_push"));
  }
  syms.sk_pop_free = reinterpret_cast<FnSkPopFree>(
      resolve_sym_with_fallback(h_primary, h_crypto, "sk_pop_free"));
  if (syms.sk_pop_free == nullptr) {
    syms.sk_pop_free = reinterpret_cast<FnSkPopFree>(
        resolve_sym_with_fallback(h_primary, h_crypto, "OPENSSL_sk_pop_free"));
  }
  syms.crypto_buffer_new = reinterpret_cast<FnCryptoBufferNew>(
      resolve_sym_with_fallback(h_primary, h_crypto, "CRYPTO_BUFFER_new"));
  syms.crypto_buffer_free = reinterpret_cast<FnCryptoBufferFree>(
      resolve_sym_with_fallback(h_primary, h_crypto, "CRYPTO_BUFFER_free"));
  syms.crypto_buffer_data = reinterpret_cast<FnCryptoBufferData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "CRYPTO_BUFFER_data"));
  syms.crypto_buffer_len = reinterpret_cast<FnCryptoBufferLen>(
      resolve_sym_with_fallback(h_primary, h_crypto, "CRYPTO_BUFFER_len"));
  syms.ssl_get_peer_cert_chain = reinterpret_cast<FnSslGetPeerCertChain>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_peer_cert_chain"));
  syms.ssl_get_peer_cert = reinterpret_cast<FnSslGetPeerCert>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_peer_certificate"));
  if (syms.ssl_get_peer_cert == nullptr) {
    syms.ssl_get_peer_cert = reinterpret_cast<FnSslGetPeerCert>(
        resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get1_peer_certificate"));
  }
  syms.d2i_x509 = reinterpret_cast<FnD2iX509>(
      resolve_sym_with_fallback(h_primary, h_crypto, "d2i_X509"));
  syms.i2d_x509 = reinterpret_cast<FnI2dX509>(
      resolve_sym_with_fallback(h_primary, h_crypto, "i2d_X509"));
  syms.x509_free = reinterpret_cast<FnX509Free>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_free"));
  syms.ssl_get_servername = reinterpret_cast<FnSslGetServerName>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_servername"));
  syms.x509_verify_cert = reinterpret_cast<FnX509VerifyCert>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_verify_cert"));
  syms.x509_store_ctx_get0_cert = reinterpret_cast<FnX509StoreCtxGet0Cert>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get0_cert"));
  if (syms.x509_store_ctx_get0_cert == nullptr) {
    syms.x509_store_ctx_get0_cert = reinterpret_cast<FnX509StoreCtxGet0Cert>(
        resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get_current_cert"));
  }
  syms.x509_store_ctx_set_error = reinterpret_cast<FnX509StoreCtxSetError>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_set_error"));
  syms.x509_store_ctx_get_error = reinterpret_cast<FnX509StoreCtxGetError>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get_error"));
  syms.x509_store_ctx_get_error_depth = reinterpret_cast<FnX509StoreCtxGetErrorDepth>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get_error_depth"));
  syms.x509_store_ctx_get_ex_data = reinterpret_cast<FnX509StoreCtxGetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get_ex_data"));
  syms.x509_store_ctx_set_ex_data = reinterpret_cast<FnX509StoreCtxSetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_set_ex_data"));
  syms.x509_store_ctx_new = reinterpret_cast<FnX509StoreCtxNew>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_new"));
  syms.x509_store_ctx_free = reinterpret_cast<FnX509StoreCtxFree>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_free"));
  syms.x509_store_ctx_init = reinterpret_cast<FnX509StoreCtxInit>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_init"));
  syms.x509_store_ctx_set_verify_cb = reinterpret_cast<FnX509StoreCtxSetVerifyCb>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_set_verify_cb"));
  syms.x509_store_ctx_get0_store = reinterpret_cast<FnX509StoreCtxGet0Store>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get0_store"));
  syms.x509_store_ctx_get0_param = reinterpret_cast<FnX509StoreCtxGet0Param>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get0_param"));
  syms.x509_verify_param_inherit = reinterpret_cast<FnX509VerifyParamInherit>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_VERIFY_PARAM_inherit"));
  syms.ssl_get_ex_data_idx = reinterpret_cast<FnSslGetExDataIdx>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_ex_data_X509_STORE_CTX_idx"));
  syms.ssl_session_get0_peer = reinterpret_cast<FnSslSessionGet0Peer>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_SESSION_get0_peer"));
  syms.ssl_session_get0_peer_certs = reinterpret_cast<FnSslSessionGet0PeerCerts>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_SESSION_get0_peer_certificates"));

  // Native WolfSSL helpers (work without --enable-opensslextra)
  syms.wolfssl_get_ssl_ctx = reinterpret_cast<FnSslGetSslCtx>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_get_SSL_CTX"));
  if (syms.wolfssl_get_ssl_ctx == nullptr) syms.wolfssl_get_ssl_ctx = syms.ssl_get_ssl_ctx;
  syms.wolfssl_get_servername = reinterpret_cast<FnSslGetServerName>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_get_servername"));
  if (syms.wolfssl_get_servername == nullptr) syms.wolfssl_get_servername = syms.ssl_get_servername;
  syms.wolfssl_store_ctx_get0_cert = reinterpret_cast<FnX509StoreCtxGet0Cert>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_X509_STORE_CTX_get0_cert"));
  if (syms.wolfssl_store_ctx_get0_cert == nullptr) {
    syms.wolfssl_store_ctx_get0_cert = reinterpret_cast<FnX509StoreCtxGet0Cert>(
        resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_X509_STORE_CTX_get_current_cert"));
  }
  if (syms.wolfssl_store_ctx_get0_cert == nullptr) {
    syms.wolfssl_store_ctx_get0_cert = syms.x509_store_ctx_get0_cert;
  }
  syms.wolfssl_store_ctx_set_error = reinterpret_cast<FnX509StoreCtxSetError>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_X509_STORE_CTX_set_error"));
  if (syms.wolfssl_store_ctx_set_error == nullptr) {
    syms.wolfssl_store_ctx_set_error = syms.x509_store_ctx_set_error;
  }
  syms.wolfssl_store_ctx_get_ex_data = reinterpret_cast<FnX509StoreCtxGetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_X509_STORE_CTX_get_ex_data"));
  if (syms.wolfssl_store_ctx_get_ex_data == nullptr) {
    syms.wolfssl_store_ctx_get_ex_data = syms.x509_store_ctx_get_ex_data;
  }
  syms.wolfssl_get_ex_data_idx = reinterpret_cast<FnSslGetExDataIdx>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_get_ex_data_X509_STORE_CTX_idx"));
  if (syms.wolfssl_get_ex_data_idx == nullptr) {
    syms.wolfssl_get_ex_data_idx = syms.ssl_get_ex_data_idx;
  }
  syms.wolfssl_x509_get_der = reinterpret_cast<FnWolfSslX509GetDer>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_X509_get_der"));
  syms.wolfssl_i2d_x509 = reinterpret_cast<FnI2dX509>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_i2d_X509"));
  if (syms.wolfssl_i2d_x509 == nullptr) syms.wolfssl_i2d_x509 = syms.i2d_x509;
  syms.wolfssl_d2i_x509 = reinterpret_cast<FnWolfSslD2iX509>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_d2i_X509"));
  syms.wolfssl_x509_free = reinterpret_cast<FnX509Free>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_X509_free"));
  if (syms.wolfssl_x509_free == nullptr) syms.wolfssl_x509_free = syms.x509_free;
  syms.wolfssl_get_peer_cert = reinterpret_cast<FnSslGetPeerCert>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_get_peer_certificate"));

  // Native MbedTLS helpers
  syms.mbedtls_crt_init = reinterpret_cast<FnMbedtlsCrtInit>(
      resolve_sym_with_fallback(h_primary, h_crypto, "mbedtls_x509_crt_init"));
  syms.mbedtls_crt_parse_der = reinterpret_cast<FnMbedtlsCrtParseDer>(
      resolve_sym_with_fallback(h_primary, h_crypto, "mbedtls_x509_crt_parse_der"));
  syms.mbedtls_crt_free = reinterpret_cast<FnMbedtlsCrtFree>(
      resolve_sym_with_fallback(h_primary, h_crypto, "mbedtls_x509_crt_free"));

  // CTX life-cycle guard hooks (optional; used when the TLS library exposes ex_data).
  syms.ssl_ctx_get_ex_new_index = reinterpret_cast<FnSslCtxGetExNewIndex>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_CTX_get_ex_new_index"));
  if (syms.ssl_ctx_get_ex_new_index == nullptr) {
    // OpenSSL implements SSL_CTX_get_ex_new_index as a macro over the generic
    // libcrypto entry point; CRYPTO_EX_INDEX_SSL_CTX == 1 in OpenSSL.
    syms.ssl_crypto_get_ex_new_index = reinterpret_cast<FnCryptoGetExNewIndex>(
        resolve_sym_with_fallback(h_primary, h_crypto, "CRYPTO_get_ex_new_index"));
  }
  syms.ssl_ctx_set_ex_data = reinterpret_cast<FnSslCtxSetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_CTX_set_ex_data"));
  syms.ssl_ctx_get_ex_data = reinterpret_cast<FnSslCtxGetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_CTX_get_ex_data"));
  syms.wolfssl_ctx_get_ex_new_index = reinterpret_cast<FnSslCtxGetExNewIndex>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_CTX_get_ex_new_index"));
  syms.wolfssl_ctx_set_ex_data = reinterpret_cast<FnSslCtxSetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_CTX_set_ex_data"));
  syms.wolfssl_ctx_get_ex_data = reinterpret_cast<FnSslCtxGetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "wolfSSL_CTX_get_ex_data"));

  if (h_primary != nullptr) xdl_close(h_primary);
  if (h_crypto != nullptr) xdl_close(h_crypto);

  std::lock_guard<std::mutex> lock(st.tls_mu);
  for (size_t i = 0; i < st.lib_slot_count; ++i) {
    if (st.lib_slots[i].fbase == fbase) return i;
  }
  if (st.lib_slot_count >= kMaxTlsLibSlots) return kMaxTlsLibSlots;
  if (syms.ssl_ctx_set_ex_data != nullptr &&
      (syms.ssl_ctx_get_ex_new_index != nullptr || syms.ssl_crypto_get_ex_new_index != nullptr)) {
    int ex_idx = -1;
    if (syms.ssl_ctx_get_ex_new_index != nullptr) {
      ex_idx = syms.ssl_ctx_get_ex_new_index(
          kCtxExDataOpenSsl, nullptr, nullptr, nullptr,
          reinterpret_cast<void*>(&on_ssl_ctx_ex_data_free));
    } else {
      ex_idx = syms.ssl_crypto_get_ex_new_index(
          1 /* CRYPTO_EX_INDEX_SSL_CTX */, kCtxExDataOpenSsl, nullptr, nullptr, nullptr,
          reinterpret_cast<void*>(&on_ssl_ctx_ex_data_free));
    }
    if (ex_idx >= 0) syms.ctx_ex_data_idx = ex_idx;
  }
  if (syms.wolfssl_ctx_get_ex_new_index != nullptr && syms.wolfssl_ctx_set_ex_data != nullptr) {
    int ex_idx = syms.wolfssl_ctx_get_ex_new_index(
        kCtxExDataWolfSsl, nullptr, nullptr, nullptr,
        reinterpret_cast<void*>(&on_ssl_ctx_ex_data_free));
    if (ex_idx >= 0) syms.wolf_ctx_ex_data_idx = ex_idx;
  }
  size_t idx = st.lib_slot_count++;
  st.lib_slots[idx] = syms;
  LOGI("Registered TLS lib slot %zu for %s", idx, fname.c_str());
  return idx;
}

bool extract_leaf_der_from_x509(const TlsLibSyms& syms, void* x509, std::vector<uint8_t>* out) {
  if (x509 == nullptr || syms.i2d_x509 == nullptr) return false;
  int len = syms.i2d_x509(x509, nullptr);
  if (len <= 0 || static_cast<size_t>(len) > kMaxLeafDerSize) return false;
  out->resize(static_cast<size_t>(len));
  uint8_t* ptr = out->data();
  return syms.i2d_x509(x509, &ptr) == len;
}

LazyPthreadTlsSlot g_tls_extract_ssl;
LazyPthreadTlsSlot g_freeing_ssl_session;

struct ScopedTlsPtr {
  LazyPthreadTlsSlot& slot;
  const void* previous;
  ScopedTlsPtr(LazyPthreadTlsSlot& s, const void* value)
      : slot(s), previous(s.get_ptr()) {
    slot.set_ptr(value);
  }
  ~ScopedTlsPtr() { slot.set_ptr(previous); }
};

bool extract_leaf_der_from_session(const TlsLibSyms& syms,
                                   const void* session,
                                   std::vector<uint8_t>* out) {
  out->clear();
  if (session == nullptr) return false;

  FnSslSessionGet0PeerCerts get0_certs = syms.orig_ssl_session_get0_peer_certs
                                             ? syms.orig_ssl_session_get0_peer_certs
                                             : syms.ssl_session_get0_peer_certs;
  if (get0_certs != nullptr && syms.sk_num != nullptr && syms.sk_value != nullptr &&
      syms.crypto_buffer_data != nullptr && syms.crypto_buffer_len != nullptr) {
    const void* stack = get0_certs(session);
    if (stack != nullptr && syms.sk_num(stack) > 0) {
      void* leaf_buf = syms.sk_value(stack, 0);
      if (leaf_buf != nullptr) {
        const uint8_t* data = syms.crypto_buffer_data(leaf_buf);
        size_t len = syms.crypto_buffer_len(leaf_buf);
        if (data != nullptr && len > 0 && len <= kMaxLeafDerSize) {
          out->assign(data, data + len);
          return true;
        }
      }
    }
  }

  FnSslSessionGet0Peer get0_peer = syms.orig_ssl_session_get0_peer
                                       ? syms.orig_ssl_session_get0_peer
                                       : syms.ssl_session_get0_peer;
  if (get0_peer != nullptr) {
    void* leaf_x509 = get0_peer(session);
    if (leaf_x509 != nullptr && extract_leaf_der_from_x509(syms, leaf_x509, out)) {
      return true;
    }
  }
  return false;
}

bool extract_leaf_der_from_ssl(const TlsLibSyms& syms, const void* ssl, std::vector<uint8_t>* out) {
  out->clear();
  if (ssl == nullptr) return false;

  // Defense-in-depth re-entrancy guard: even though standalone TLS libraries skip self-PLT
  // hooks and proxy_SSL_get_session_impl reads SSL_SESSION* unidirectionally, monolithic
  // single-SO libraries can still re-enter hooked getters on the same thread/SSL pair.
  if (g_tls_extract_ssl.get_ptr() == ssl) return false;
  ScopedTlsPtr extract_scope(g_tls_extract_ssl, ssl);

  FnSslGet0PeerCerts get0 = syms.orig_ssl_get0_peer_certs ? syms.orig_ssl_get0_peer_certs
                                                          : syms.ssl_get0_peer_certs;
  if (get0 != nullptr && syms.sk_num != nullptr && syms.sk_value != nullptr &&
      syms.crypto_buffer_data != nullptr && syms.crypto_buffer_len != nullptr) {
    const void* stack = get0(ssl);
    if (stack != nullptr && syms.sk_num(stack) > 0) {
      void* leaf_buf = syms.sk_value(stack, 0);
      if (leaf_buf != nullptr) {
        const uint8_t* data = syms.crypto_buffer_data(leaf_buf);
        size_t len = syms.crypto_buffer_len(leaf_buf);
        if (data != nullptr && len > 0 && len <= kMaxLeafDerSize) {
          out->assign(data, data + len);
          return true;
        }
      }
    }
  }

  FnSslGetPeerCertChain get_chain = syms.orig_ssl_get_peer_cert_chain
                                        ? syms.orig_ssl_get_peer_cert_chain
                                        : syms.ssl_get_peer_cert_chain;
  if (get_chain != nullptr && syms.sk_num != nullptr && syms.sk_value != nullptr &&
      syms.i2d_x509 != nullptr) {
    void* chain = get_chain(ssl);
    if (chain != nullptr && syms.sk_num(chain) > 0) {
      if (extract_leaf_der_from_x509(syms, syms.sk_value(chain, 0), out)) return true;
    }
  }

  FnSslGetPeerCert get_peer = syms.orig_ssl_get_peer_cert
                                  ? syms.orig_ssl_get_peer_cert
                                  : (syms.orig_ssl_get1_peer_cert ? syms.orig_ssl_get1_peer_cert
                                                                  : syms.ssl_get_peer_cert);
  if (get_peer != nullptr && syms.x509_free != nullptr) {
    void* leaf_x509 = get_peer(ssl);
    if (leaf_x509 != nullptr) {
      bool ok = extract_leaf_der_from_x509(syms, leaf_x509, out);
      syms.x509_free(leaf_x509);
      if (ok) return true;
    }
  }
  return false;
}

bool evaluate_leaf_policy(const uint8_t* leaf_der,
                          size_t leaf_len,
                          std::string_view expected_sni,
                          ShadowCertBundle* bundle_out,
                          VerifyResult* result_out) {
  VerifyResult vr = VerifyResult::kInvalidInput;
  if (leaf_der != nullptr && leaf_len > 0) {
    if (verify_and_extract_shadow_bundle(leaf_der, leaf_len, expected_sni, bundle_out, &vr)) {
      if (result_out != nullptr) *result_out = vr;
      return true;
    }
  }
  if (result_out != nullptr) *result_out = vr;
  if (query_live_permissive_active()) {
    return true;
  }
  return false;
}

bool is_reject_telemetry_reason(VerifyResult vr) {
  return vr == VerifyResult::kBadMac || vr == VerifyResult::kSanMismatch ||
         vr == VerifyResult::kExpired || vr == VerifyResult::kCriticalShadowExt ||
         vr == VerifyResult::kMissingShadowExt;
}

bool extract_leaf_der_from_wolfssl_x509(const TlsLibSyms& syms,
                                        void* x509,
                                        std::vector<uint8_t>* out) {
  if (x509 == nullptr) return false;
  if (syms.wolfssl_x509_get_der != nullptr) {
    int der_sz = 0;
    const uint8_t* der = syms.wolfssl_x509_get_der(x509, &der_sz);
    if (der != nullptr && der_sz > 0 && static_cast<size_t>(der_sz) <= kMaxLeafDerSize) {
      out->assign(der, der + der_sz);
      return true;
    }
  }
  if (syms.wolfssl_i2d_x509 != nullptr) {
    int len = syms.wolfssl_i2d_x509(x509, nullptr);
    if (len > 0 && static_cast<size_t>(len) <= kMaxLeafDerSize) {
      out->resize(static_cast<size_t>(len));
      uint8_t* ptr = out->data();
      return syms.wolfssl_i2d_x509(x509, &ptr) == len;
    }
  }
  return false;
}

// Attach a tiny ex_data guard to a CTX that owns callback mappings. The TLS library
// invokes on_ssl_ctx_ex_data_free() only when the last reference to the CTX is dropped,
// so mappings survive caller-side SSL_CTX_free() while live SSL objects remain and are
// removed before the address can be reused by a new CTX.
void attach_ctx_ex_data_guard(void* ctx, FnSslCtxSetExData set_ex_data, int idx) {
  if (ctx != nullptr && set_ex_data != nullptr && idx >= 0) {
    (void)set_ex_data(ctx, idx, ctx);
  }
}

// --- OpenSSL shadow X509_STORE_CTX verification helper (Phase 3) ---

struct ShadowVerifyResult {
  bool ran = false;
  int ok = 0;       // 1 = verified, 0 = rejected
  int x509_err = 0;
};

LazyPthreadTlsSlot g_in_shadow_verify;

struct ScopedShadowVerifyGuard {
  bool prev;
  ScopedShadowVerifyGuard() : prev(g_in_shadow_verify.get_bool()) {
    g_in_shadow_verify.set_bool(true);
  }
  ~ScopedShadowVerifyGuard() { g_in_shadow_verify.set_bool(prev); }
};

ShadowVerifyResult run_openssl_shadow_verify(const TlsLibSyms& syms,
                                             void* orig_ctx,
                                             void* ssl,
                                             const ShadowCertBundle& bundle,
                                             OpenSslVerifyCb orig_verify_cb,
                                             const CertVerifyCbEntry* orig_cert_verify) {
  ShadowVerifyResult res;
  if (orig_ctx == nullptr || bundle.upstream_certs.empty()) return res;
  if (syms.x509_store_ctx_new == nullptr || syms.x509_store_ctx_free == nullptr ||
      syms.x509_store_ctx_init == nullptr || syms.x509_store_ctx_get0_store == nullptr ||
      syms.d2i_x509 == nullptr || syms.x509_free == nullptr || syms.sk_new_null == nullptr ||
      syms.sk_push == nullptr || syms.sk_pop_free == nullptr) {
    return res;
  }

  FnX509VerifyCert orig_verify_fn =
      syms.orig_x509_verify_cert ? syms.orig_x509_verify_cert : syms.x509_verify_cert;
  const bool use_cert_verify_cb = (orig_cert_verify != nullptr && orig_cert_verify->cb != nullptr);
  if (!use_cert_verify_cb) {
    if (orig_verify_fn == nullptr) return res;
    if (orig_verify_cb != nullptr && syms.x509_store_ctx_set_verify_cb == nullptr) return res;
  }

  void* store = syms.x509_store_ctx_get0_store(orig_ctx);
  if (!use_cert_verify_cb && store == nullptr) return res;

  const uint8_t* leaf_p = bundle.upstream_certs[0].data();
  void* up_leaf =
      syms.d2i_x509(nullptr, &leaf_p, static_cast<long>(bundle.upstream_certs[0].size()));
  if (up_leaf == nullptr) return res;

  void* up_untrusted = syms.sk_new_null();
  if (up_untrusted == nullptr) {
    syms.x509_free(up_leaf);
    return res;
  }
  for (size_t i = 1; i < bundle.upstream_certs.size(); ++i) {
    const uint8_t* p = bundle.upstream_certs[i].data();
    void* ic = syms.d2i_x509(nullptr, &p, static_cast<long>(bundle.upstream_certs[i].size()));
    if (ic != nullptr) {
      syms.sk_push(up_untrusted, ic);
    }
  }

  void* shadow = syms.x509_store_ctx_new();
  if (shadow == nullptr) {
    syms.sk_pop_free(up_untrusted, syms.x509_free);
    syms.x509_free(up_leaf);
    return res;
  }

  if (syms.x509_store_ctx_init(shadow, store, up_leaf, up_untrusted) != 1) {
    syms.x509_store_ctx_free(shadow);
    syms.sk_pop_free(up_untrusted, syms.x509_free);
    syms.x509_free(up_leaf);
    return res;
  }

  if (syms.x509_store_ctx_get0_param != nullptr && syms.x509_verify_param_inherit != nullptr) {
    void* orig_param = syms.x509_store_ctx_get0_param(orig_ctx);
    void* shadow_param = syms.x509_store_ctx_get0_param(shadow);
    if (orig_param != nullptr && shadow_param != nullptr) {
      (void)syms.x509_verify_param_inherit(shadow_param, orig_param);
    }
  }

  if (ssl != nullptr && syms.x509_store_ctx_set_ex_data != nullptr &&
      syms.ssl_get_ex_data_idx != nullptr) {
    int idx = syms.ssl_get_ex_data_idx();
    if (idx >= 0) {
      (void)syms.x509_store_ctx_set_ex_data(shadow, idx, ssl);
    }
  }

  {
    ScopedShadowVerifyGuard guard;
    if (use_cert_verify_cb) {
      res.ok = (orig_cert_verify->cb(shadow, orig_cert_verify->arg) == 1) ? 1 : 0;
    } else {
      if (orig_verify_cb != nullptr) {
        syms.x509_store_ctx_set_verify_cb(shadow, orig_verify_cb);
      }
      res.ok = (orig_verify_fn(shadow) == 1) ? 1 : 0;
    }
    if (syms.x509_store_ctx_get_error != nullptr) {
      res.x509_err = syms.x509_store_ctx_get_error(shadow);
    } else {
      res.x509_err = (res.ok == 1) ? 0 : 1;
    }
    res.ran = true;
  }

  syms.x509_store_ctx_free(shadow);
  syms.sk_pop_free(up_untrusted, syms.x509_free);
  syms.x509_free(up_leaf);
  return res;
}

// --- Verify callback trampolines ---

template <size_t Slot>
int custom_verify_trampoline(void* ssl, uint8_t* out_alert) {
  auto& st = rt();
  TlsLibSyms syms{};
  BoringCustomVerifyCb orig_cb = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
    st.ssl_custom_cbs.get(ssl, &orig_cb);
  }
  if (orig_cb == nullptr && syms.ssl_get_ssl_ctx != nullptr) {
    void* ctx = syms.ssl_get_ssl_ctx(ssl);
    if (ctx != nullptr) {
      std::lock_guard<std::mutex> lock(st.tls_mu);
      st.ctx_custom_cbs.get(ctx, &orig_cb);
    }
  }

  std::vector<uint8_t> leaf_der;
  bool has_leaf = extract_leaf_der_from_ssl(syms, ssl, &leaf_der);
  const char* sni_cstr =
      (syms.ssl_get_servername != nullptr) ? syms.ssl_get_servername(ssl, kTlsExtHostName) : nullptr;
  std::string_view expected_sni = sni_cstr ? std::string_view(sni_cstr) : std::string_view{};

  ShadowCertBundle bundle;
  VerifyResult vr = VerifyResult::kInvalidInput;
  const bool bypassed = evaluate_leaf_policy(
      has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni, &bundle, &vr);
  if (bypassed && vr == VerifyResult::kVerified && !bundle.upstream_certs.empty()) {
    // Cache before invoking app code so the original callback can observe the replayed
    // upstream chain on its first invocation (including async verification retries).
    cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
  }

  // The original callback is app code (Cronet, for example). It may populate connection state,
  // extract the peer chain, or request an asynchronous retry. Always run it after caching the
  // replayed chain. In CA-bound mode its final result stays authoritative; permissive mode may
  // override an invalid result, but must propagate retry so async verification can resume.
  const bool has_orig_cb = orig_cb != nullptr;
  int orig_ret = kSslVerifyOk;
  if (has_orig_cb) {
    uint8_t local_alert = 0;
    orig_ret = orig_cb(ssl, out_alert != nullptr ? out_alert : &local_alert);
  }
  const bool permissive = bypassed && query_live_permissive_active();
  const bool delegate_fallback = bypassed && query_live_replay_delegate_fallback();
  const verify_logic::CustomVerifyOutcome outcome = verify_logic::resolve_custom_verify(
      bypassed, has_orig_cb, orig_ret, permissive, delegate_fallback);
  if (bypassed) {
    if (outcome.accepted) {
      st.verified_ssls.mark(ssl);
      report_runtime_event(EventType::kNativeBypass);
      if (outcome.delegate_ok) {
        report_runtime_event(EventType::kReplayDelegateOk, kDetailReplayDelegateOk);
      } else if (outcome.fallback_override) {
        report_runtime_event(EventType::kReplayDelegateRejected, kDetailReplayDelegateRejected);
      }
    } else if (outcome.clear_verified) {
      // CA-bound verification rejected, or no original callback was available to honor.
      // Fail closed and revoke any success state from an earlier tentative attempt.
      st.verified_ssls.erase(ssl);
      if (is_reject_telemetry_reason(vr)) {
        report_runtime_event(EventType::kCaMismatchReject, static_cast<uint32_t>(vr));
      }
    }
    return outcome.return_value;
  }
  if (outcome.return_value != kSslVerifyOk && is_reject_telemetry_reason(vr)) {
    report_runtime_event(EventType::kCaMismatchReject, static_cast<uint32_t>(vr));
  }
  return outcome.return_value;
}

template <size_t Slot>
int openssl_verify_cb_trampoline(int preverify_ok, void* store_ctx) {
  auto& st = rt();
  TlsLibSyms syms{};
  OpenSslVerifyCb orig_cb = nullptr;
  void* ssl = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  if (store_ctx != nullptr && syms.x509_store_ctx_get_ex_data != nullptr &&
      syms.ssl_get_ex_data_idx != nullptr) {
    int idx = syms.ssl_get_ex_data_idx();
    if (idx >= 0) ssl = syms.x509_store_ctx_get_ex_data(store_ctx, idx);
  }
  if (ssl != nullptr) {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    st.ssl_verify_cbs.get(ssl, &orig_cb);
    if (orig_cb == nullptr && syms.ssl_get_ssl_ctx != nullptr) {
      void* ctx = syms.ssl_get_ssl_ctx(ssl);
      if (ctx != nullptr) st.ctx_verify_cbs.get(ctx, &orig_cb);
    }
  }

  // Re-entry from shadow X509_verify_cert: invoke original callback directly.
  if (g_in_shadow_verify.get_bool()) {
    return (orig_cb != nullptr) ? orig_cb(preverify_ok, store_ctx) : preverify_ok;
  }

  if (store_ctx != nullptr && syms.x509_store_ctx_get0_cert != nullptr) {
    void* leaf_x509 = syms.x509_store_ctx_get0_cert(store_ctx);

    // Deduplicate per-depth and multi-pass callbacks on the same X509_STORE_CTX to
    // prevent N^2 shadow verifications; entries stay cached across all depth callbacks
    // (including depth == 0) until SSL_free / SSL_new / proxy_X509_verify_cert.
    int cached_res = 0;
    int cached_err = 0;
    bool dedup_hit = false;
    {
      std::lock_guard<std::mutex> lock(st.dedup_mu);
      dedup_hit = st.store_ctx_dedup.lookup(store_ctx, ssl, leaf_x509, &cached_res, &cached_err);
    }
    if (dedup_hit) {
      if (syms.x509_store_ctx_set_error != nullptr) {
        syms.x509_store_ctx_set_error(store_ctx, cached_err);
      }
      return cached_res;
    }

    std::vector<uint8_t> leaf_der;
    bool has_leaf = extract_leaf_der_from_x509(syms, leaf_x509, &leaf_der);
    if (!has_leaf && ssl != nullptr) {
      has_leaf = extract_leaf_der_from_ssl(syms, ssl, &leaf_der);
    }
    const char* sni_cstr = (ssl != nullptr && syms.ssl_get_servername != nullptr)
                               ? syms.ssl_get_servername(ssl, kTlsExtHostName)
                               : nullptr;
    std::string_view expected_sni = sni_cstr ? std::string_view(sni_cstr) : std::string_view{};
    ShadowCertBundle bundle;
    VerifyResult vr = VerifyResult::kInvalidInput;
    if (evaluate_leaf_policy(has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni,
                             &bundle, &vr)) {
      const bool has_upstream = (vr == VerifyResult::kVerified && !bundle.upstream_certs.empty());
      if (ssl != nullptr && has_upstream) {
        cache_shadow_bundle_for_ssl(ssl, bundle);
      }

      ShadowVerifyResult sv;
      if (has_upstream && orig_cb != nullptr) {
        sv = run_openssl_shadow_verify(syms, store_ctx, ssl, bundle, orig_cb, nullptr);
      }
      const auto outcome = verify_logic::resolve_openssl_shadow_verify(
          has_upstream, sv.ran, sv.ok, query_live_permissive_active(),
          query_live_replay_delegate_fallback());
      const int final_err =
          outcome.accepted ? static_cast<int>(kX509VOk) : (sv.x509_err != 0 ? sv.x509_err : 1);
      if (syms.x509_store_ctx_set_error != nullptr) {
        syms.x509_store_ctx_set_error(store_ctx, final_err);
      }
      if (outcome.accepted) {
        if (ssl != nullptr) st.verified_ssls.mark(ssl);
        report_runtime_event(EventType::kNativeBypass,
                             sv.ran ? kDetailOpenSslShadowVerify : kDetailNone);
        if (outcome.delegate_ok) {
          report_runtime_event(EventType::kReplayDelegateOk, kDetailReplayDelegateOk);
        } else if (outcome.fallback_override) {
          report_runtime_event(EventType::kReplayDelegateRejected, kDetailReplayDelegateRejected);
        }
      } else {
        if (ssl != nullptr) st.verified_ssls.erase(ssl);
      }
      {
        std::lock_guard<std::mutex> lock(st.dedup_mu);
        st.store_ctx_dedup.put(store_ctx, ssl, leaf_x509, outcome.return_value, final_err);
      }
      return outcome.return_value;
    }
  }
  return (orig_cb != nullptr) ? orig_cb(preverify_ok, store_ctx) : preverify_ok;
}

template <size_t Slot>
int cert_verify_cb_trampoline(void* store_ctx, void* trampoline_arg) {
  auto& st = rt();
  TlsLibSyms syms{};
  CertVerifyCbEntry orig_entry{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
    if (trampoline_arg != nullptr) {
      st.ctx_cert_verify_cbs.get(trampoline_arg, &orig_entry);
    }
  }

  if (store_ctx != nullptr && syms.x509_store_ctx_get0_cert != nullptr) {
    void* leaf_x509 = syms.x509_store_ctx_get0_cert(store_ctx);
    std::vector<uint8_t> leaf_der;
    bool has_leaf = extract_leaf_der_from_x509(syms, leaf_x509, &leaf_der);
    void* ssl = nullptr;
    if (syms.x509_store_ctx_get_ex_data != nullptr && syms.ssl_get_ex_data_idx != nullptr) {
      int idx = syms.ssl_get_ex_data_idx();
      if (idx >= 0) ssl = syms.x509_store_ctx_get_ex_data(store_ctx, idx);
    }
    if (!has_leaf && ssl != nullptr) {
      has_leaf = extract_leaf_der_from_ssl(syms, ssl, &leaf_der);
    }
    const char* sni_cstr = (ssl != nullptr && syms.ssl_get_servername != nullptr)
                               ? syms.ssl_get_servername(ssl, kTlsExtHostName)
                               : nullptr;
    std::string_view expected_sni = sni_cstr ? std::string_view(sni_cstr) : std::string_view{};
    ShadowCertBundle bundle;
    VerifyResult vr = VerifyResult::kInvalidInput;
    if (evaluate_leaf_policy(has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni,
                             &bundle, &vr)) {
      const bool has_upstream = (vr == VerifyResult::kVerified && !bundle.upstream_certs.empty());
      if (ssl != nullptr && has_upstream) {
        cache_shadow_bundle_for_ssl(ssl, bundle);
      }

      ShadowVerifyResult sv;
      if (has_upstream && orig_entry.cb != nullptr) {
        sv = run_openssl_shadow_verify(syms, store_ctx, ssl, bundle, nullptr, &orig_entry);
      }
      const auto outcome = verify_logic::resolve_openssl_shadow_verify(
          has_upstream, sv.ran, sv.ok, query_live_permissive_active(),
          query_live_replay_delegate_fallback());
      const int final_err =
          outcome.accepted ? static_cast<int>(kX509VOk) : (sv.x509_err != 0 ? sv.x509_err : 1);
      if (syms.x509_store_ctx_set_error != nullptr) {
        syms.x509_store_ctx_set_error(store_ctx, final_err);
      }
      if (outcome.accepted) {
        if (ssl != nullptr) st.verified_ssls.mark(ssl);
        report_runtime_event(EventType::kNativeBypass,
                             sv.ran ? kDetailOpenSslShadowVerify : kDetailNone);
        if (outcome.delegate_ok) {
          report_runtime_event(EventType::kReplayDelegateOk, kDetailReplayDelegateOk);
        } else if (outcome.fallback_override) {
          report_runtime_event(EventType::kReplayDelegateRejected, kDetailReplayDelegateRejected);
        }
      } else {
        if (ssl != nullptr) st.verified_ssls.erase(ssl);
      }
      return outcome.return_value;
    }
  }

  if (orig_entry.cb != nullptr) {
    return orig_entry.cb(store_ctx, orig_entry.arg);
  }
  FnX509VerifyCert fallback =
      syms.orig_x509_verify_cert ? syms.orig_x509_verify_cert : syms.x509_verify_cert;
  return (fallback != nullptr) ? fallback(store_ctx) : 0;
}

template <size_t Slot>
int wolfssl_verify_cb_trampoline(int preverify_ok, void* store_ctx) {
  auto& st = rt();
  TlsLibSyms syms{};
  OpenSslVerifyCb orig_cb = nullptr;
  void* ssl = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  if (store_ctx != nullptr && syms.wolfssl_store_ctx_get_ex_data != nullptr &&
      syms.wolfssl_get_ex_data_idx != nullptr) {
    int idx = syms.wolfssl_get_ex_data_idx();
    if (idx >= 0) ssl = syms.wolfssl_store_ctx_get_ex_data(store_ctx, idx);
  }
  if (ssl != nullptr) {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    st.wolf_ssl_verify_cbs.get(ssl, &orig_cb);
    if (orig_cb == nullptr && syms.wolfssl_get_ssl_ctx != nullptr) {
      void* ctx = syms.wolfssl_get_ssl_ctx(ssl);
      if (ctx != nullptr) st.wolf_ctx_verify_cbs.get(ctx, &orig_cb);
    }
  }

  const char* sni_cstr = (ssl != nullptr && syms.wolfssl_get_servername != nullptr)
                             ? syms.wolfssl_get_servername(ssl, kTlsExtHostName)
                             : nullptr;
  std::string_view expected_sni = sni_cstr ? std::string_view(sni_cstr) : std::string_view{};

  auto try_allow_der = [&](const std::vector<uint8_t>& leaf_der) -> bool {
    if (leaf_der.empty()) return false;
    ShadowCertBundle bundle;
    VerifyResult vr = VerifyResult::kInvalidInput;
    if (evaluate_leaf_policy(leaf_der.data(), leaf_der.size(), expected_sni, &bundle, &vr)) {
      if (store_ctx != nullptr && syms.wolfssl_store_ctx_set_error != nullptr) {
        syms.wolfssl_store_ctx_set_error(store_ctx, static_cast<int>(kX509VOk));
      }
      if (ssl != nullptr) {
        st.verified_ssls.mark(ssl);
        if (vr == VerifyResult::kVerified && !bundle.upstream_certs.empty()) {
          cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
        }
      }
      report_runtime_event(EventType::kNativeBypass, kDetailWolfSslBypass);
      return true;
    }
    return false;
  };

  if (store_ctx != nullptr && syms.wolfssl_store_ctx_get0_cert != nullptr) {
    void* cur_x509 = syms.wolfssl_store_ctx_get0_cert(store_ctx);
    std::vector<uint8_t> cur_der;
    if (extract_leaf_der_from_wolfssl_x509(syms, cur_x509, &cur_der) && try_allow_der(cur_der)) {
      return 1;
    }
  }

  // Fallback for depth > 0 (CA cert in current_cert): inspect the peer leaf certificate directly.
  if (ssl != nullptr) {
    FnSslGetPeerCert get_peer =
        syms.orig_wolfssl_get_peer_cert ? syms.orig_wolfssl_get_peer_cert : syms.wolfssl_get_peer_cert;
    if (get_peer != nullptr && syms.wolfssl_x509_free != nullptr) {
      void* peer_x509 = get_peer(ssl);
      if (peer_x509 != nullptr) {
        std::vector<uint8_t> peer_der;
        bool extracted = extract_leaf_der_from_wolfssl_x509(syms, peer_x509, &peer_der);
        syms.wolfssl_x509_free(peer_x509);
        if (extracted && try_allow_der(peer_der)) {
          return 1;
        }
      }
    }
  }

  // Live permissive fallback when WolfSSL symbols are stripped/unavailable.
  if (query_live_permissive_active()) {
    if (store_ctx != nullptr && syms.wolfssl_store_ctx_set_error != nullptr) {
      syms.wolfssl_store_ctx_set_error(store_ctx, static_cast<int>(kX509VOk));
    }
    if (ssl != nullptr) st.verified_ssls.mark(ssl);
    report_runtime_event(EventType::kNativeBypass, kDetailWolfSslBypass);
    return 1;
  }

  return (orig_cb != nullptr) ? orig_cb(preverify_ok, store_ctx) : preverify_ok;
}

// --- Group A: Handshake verification PLT proxies (templated per TLS lib slot) ---

template <size_t Slot>
void proxy_SSL_CTX_set_custom_verify(void* ctx, int mode, BoringCustomVerifyCb cb) {
  auto& st = rt();
  FnSslCtxSetCustomVerify orig = nullptr;
  FnSslCtxSetExData set_ex_data = nullptr;
  int ex_data_idx = -1;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_ctx_set_custom_verify;
    set_ex_data = st.lib_slots[Slot].ssl_ctx_set_ex_data;
    ex_data_idx = st.lib_slots[Slot].ctx_ex_data_idx;
    if (ctx != nullptr) {
      if (cb == &custom_verify_trampoline<Slot>) {
        // Already wrapped; do not overwrite the original callback with our trampoline.
      } else if (cb != nullptr) {
        st.ctx_custom_cbs.put(ctx, cb);
        cb = &custom_verify_trampoline<Slot>;
        attach_ctx_ex_data_guard(ctx, set_ex_data, ex_data_idx);
      } else {
        st.ctx_custom_cbs.erase(ctx);
      }
    }
  }
  if (orig != nullptr) orig(ctx, mode, cb);
}

template <size_t Slot>
void proxy_SSL_set_custom_verify(void* ssl, int mode, BoringCustomVerifyCb cb) {
  auto& st = rt();
  FnSslSetCustomVerify orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_set_custom_verify;
    if (ssl != nullptr) {
      if (cb == &custom_verify_trampoline<Slot>) {
        // Already wrapped; preserve original callback mapping.
      } else if (cb != nullptr) {
        st.ssl_custom_cbs.put(ssl, cb);
        cb = &custom_verify_trampoline<Slot>;
      } else {
        st.ssl_custom_cbs.erase(ssl);
      }
    }
  }
  if (orig != nullptr) orig(ssl, mode, cb);
}

template <size_t Slot>
void proxy_SSL_CTX_set_verify(void* ctx, int mode, OpenSslVerifyCb cb) {
  auto& st = rt();
  FnSslCtxSetVerify orig = nullptr;
  FnSslCtxSetExData set_ex_data = nullptr;
  int ex_data_idx = -1;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_ctx_set_verify;
    set_ex_data = st.lib_slots[Slot].ssl_ctx_set_ex_data;
    ex_data_idx = st.lib_slots[Slot].ctx_ex_data_idx;
    if (ctx != nullptr) {
      if (cb == &openssl_verify_cb_trampoline<Slot>) {
        // Already wrapped; preserve original callback mapping.
      } else if (cb != nullptr) {
        st.ctx_verify_cbs.put(ctx, cb);
        cb = &openssl_verify_cb_trampoline<Slot>;
        attach_ctx_ex_data_guard(ctx, set_ex_data, ex_data_idx);
      } else if (mode != 0) {
        // Wrap default peer verification (cb == NULL) so single-SO OpenSSL builds are covered.
        st.ctx_verify_cbs.erase(ctx);
        cb = &openssl_verify_cb_trampoline<Slot>;
      } else {
        st.ctx_verify_cbs.erase(ctx);
      }
    }
  }
  if (orig != nullptr) orig(ctx, mode, cb);
}

template <size_t Slot>
void proxy_SSL_set_verify(void* ssl, int mode, OpenSslVerifyCb cb) {
  auto& st = rt();
  FnSslSetVerify orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_set_verify;
    if (ssl != nullptr) {
      if (cb == &openssl_verify_cb_trampoline<Slot>) {
        // Already wrapped; preserve original callback mapping.
      } else if (cb != nullptr) {
        st.ssl_verify_cbs.put(ssl, cb);
        cb = &openssl_verify_cb_trampoline<Slot>;
      } else if (mode != 0) {
        // OpenSSL SSL_set_verify(..., NULL) preserves any existing callback; install trampoline
        // without erasing previously stored per-SSL callback.
        cb = &openssl_verify_cb_trampoline<Slot>;
      }
    }
  }
  if (orig != nullptr) orig(ssl, mode, cb);
}

template <size_t Slot>
void proxy_SSL_CTX_set_cert_verify_callback(void* ctx, OpenSslCertVerifyCb cb, void* arg) {
  auto& st = rt();
  FnSslCtxSetCertVerifyCb orig = nullptr;
  FnSslCtxSetExData set_ex_data = nullptr;
  int ex_data_idx = -1;
  void* pass_arg = arg;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_ctx_set_cert_verify_cb;
    set_ex_data = st.lib_slots[Slot].ssl_ctx_set_ex_data;
    ex_data_idx = st.lib_slots[Slot].ctx_ex_data_idx;
    if (ctx != nullptr) {
      if (cb == &cert_verify_cb_trampoline<Slot>) {
        // Already wrapped; preserve original callback mapping.
      } else if (cb != nullptr) {
        st.ctx_cert_verify_cbs.put(ctx, CertVerifyCbEntry{cb, arg});
        cb = &cert_verify_cb_trampoline<Slot>;
        pass_arg = ctx;
        attach_ctx_ex_data_guard(ctx, set_ex_data, ex_data_idx);
      } else {
        st.ctx_cert_verify_cbs.erase(ctx);
      }
    }
  }
  if (orig != nullptr) orig(ctx, cb, pass_arg);
}

template <size_t Slot>
int proxy_X509_verify_cert(void* store_ctx) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  if (g_in_shadow_verify.get_bool()) {
    return syms.orig_x509_verify_cert ? syms.orig_x509_verify_cert(store_ctx) : 0;
  }
  {
    std::lock_guard<std::mutex> lock(st.dedup_mu);
    st.store_ctx_dedup.erase(store_ctx);
  }
  if (store_ctx != nullptr && syms.x509_store_ctx_get0_cert != nullptr) {
    void* leaf_x509 = syms.x509_store_ctx_get0_cert(store_ctx);
    std::vector<uint8_t> leaf_der;
    bool has_leaf = extract_leaf_der_from_x509(syms, leaf_x509, &leaf_der);
    void* ssl = nullptr;
    if (syms.x509_store_ctx_get_ex_data != nullptr && syms.ssl_get_ex_data_idx != nullptr) {
      int idx = syms.ssl_get_ex_data_idx();
      if (idx >= 0) ssl = syms.x509_store_ctx_get_ex_data(store_ctx, idx);
    }
    const char* sni_cstr = (ssl != nullptr && syms.ssl_get_servername != nullptr)
                               ? syms.ssl_get_servername(ssl, kTlsExtHostName)
                               : nullptr;
    std::string_view expected_sni = sni_cstr ? std::string_view(sni_cstr) : std::string_view{};
    ShadowCertBundle bundle;
    VerifyResult vr = VerifyResult::kInvalidInput;
    if (evaluate_leaf_policy(has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni,
                             &bundle, &vr)) {
      const bool has_upstream = (vr == VerifyResult::kVerified && !bundle.upstream_certs.empty());
      if (ssl != nullptr && has_upstream) {
        cache_shadow_bundle_for_ssl(ssl, bundle);
      }
      OpenSslVerifyCb orig_cb = nullptr;
      if (ssl != nullptr) {
        std::lock_guard<std::mutex> lock(st.tls_mu);
        st.ssl_verify_cbs.get(ssl, &orig_cb);
        if (orig_cb == nullptr && syms.ssl_get_ssl_ctx != nullptr) {
          void* ctx = syms.ssl_get_ssl_ctx(ssl);
          if (ctx != nullptr) st.ctx_verify_cbs.get(ctx, &orig_cb);
        }
      }
      ShadowVerifyResult sv;
      if (has_upstream) {
        sv = run_openssl_shadow_verify(syms, store_ctx, ssl, bundle, orig_cb, nullptr);
      }
      const auto outcome = verify_logic::resolve_openssl_shadow_verify(
          has_upstream, sv.ran, sv.ok, query_live_permissive_active(),
          query_live_replay_delegate_fallback());
      const int final_err =
          outcome.accepted ? static_cast<int>(kX509VOk) : (sv.x509_err != 0 ? sv.x509_err : 1);
      if (syms.x509_store_ctx_set_error != nullptr) {
        syms.x509_store_ctx_set_error(store_ctx, final_err);
      }
      if (outcome.accepted) {
        if (ssl != nullptr) st.verified_ssls.mark(ssl);
        report_runtime_event(EventType::kNativeBypass,
                             sv.ran ? kDetailOpenSslShadowVerify : kDetailNone);
        if (outcome.delegate_ok) {
          report_runtime_event(EventType::kReplayDelegateOk, kDetailReplayDelegateOk);
        } else if (outcome.fallback_override) {
          report_runtime_event(EventType::kReplayDelegateRejected, kDetailReplayDelegateRejected);
        }
      } else {
        if (ssl != nullptr) st.verified_ssls.erase(ssl);
      }
      return outcome.return_value;
    }
  }
  int ret = syms.orig_x509_verify_cert ? syms.orig_x509_verify_cert(store_ctx) : 0;
  {
    std::lock_guard<std::mutex> lock(st.dedup_mu);
    st.store_ctx_dedup.erase(store_ctx);
  }
  return ret;
}

template <size_t Slot>
long proxy_SSL_get_verify_result(const void* ssl) {
  auto& st = rt();
  if (ssl != nullptr && st.verified_ssls.contains(ssl)) {
    return kX509VOk;
  }
  FnSslGetVerifyResult orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_get_verify_result;
  }
  return orig ? orig(ssl) : kX509VOk;
}

template <size_t Slot>
void proxy_SSL_free(void* ssl) {
  auto& st = rt();
  FnSslFree orig = nullptr;
  const void* linked_session = nullptr;
  if (ssl != nullptr) {
    {
      std::lock_guard<std::mutex> lock(st.dedup_mu);
      st.store_ctx_dedup.erase_by_ssl(ssl);
    }
    st.verified_ssls.erase(ssl);
    {
      std::lock_guard<std::mutex> lock(st.bundle_mu);
      auto sit = st.ssl_to_session.find(ssl);
      if (sit != st.ssl_to_session.end()) {
        linked_session = sit->second;
        st.ssl_to_session.erase(sit);
      }
    }
    if (linked_session != nullptr) {
      release_session_bundle_ref(linked_session);
    }
    erase_shadow_bundle_for_ssl(ssl);
    std::lock_guard<std::mutex> lock(st.tls_mu);
    st.ssl_custom_cbs.erase(ssl);
    st.ssl_verify_cbs.erase(ssl);
    orig = st.lib_slots[Slot].orig_ssl_free;
  } else {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_free;
  }
  if (orig != nullptr) {
    ScopedTlsPtr free_session_guard(g_freeing_ssl_session, linked_session);
    orig(ssl);
  }
}

template <size_t Slot>
void proxy_SSL_CTX_free(void* ctx) {
  auto& st = rt();
  FnSslCtxFree orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    auto& syms = st.lib_slots[Slot];
    orig = syms.orig_ssl_ctx_free;
    if (ctx != nullptr) {
      // With the ex_data guard, the free callback erases mappings only when the TLS
      // library releases the final reference. Without it, erase at caller-side free
      // instead of leaving stale raw-pointer keys that an address reuse could hit.
      const bool guarded = syms.ctx_ex_data_idx >= 0 &&
                           syms.ssl_ctx_get_ex_data != nullptr &&
                           syms.ssl_ctx_get_ex_data(ctx, syms.ctx_ex_data_idx) == ctx;
      if (!guarded) {
        st.ctx_custom_cbs.erase(ctx);
        st.ctx_verify_cbs.erase(ctx);
        st.ctx_cert_verify_cbs.erase(ctx);
      }
    }
  }
  if (orig != nullptr) orig(ctx);
}

template <size_t Slot>
void* proxy_SSL_new(void* ctx) {
  auto& st = rt();
  FnSslNew orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_new;
  }
  if (orig == nullptr) return nullptr;
  void* ssl = orig(ctx);
  if (ssl != nullptr) {
    std::lock_guard<std::mutex> lock(st.dedup_mu);
    st.store_ctx_dedup.erase_by_ssl(ssl);
  }
  if (ssl != nullptr && ctx != nullptr) {
    // Snapshot CTX-level callbacks onto the SSL object. This keeps the original
    // callback available even on TLS builds without the ex_data life-cycle guard.
    std::lock_guard<std::mutex> lock(st.tls_mu);
    BoringCustomVerifyCb custom_cb = nullptr;
    if (st.ctx_custom_cbs.get(ctx, &custom_cb)) st.ssl_custom_cbs.put(ssl, custom_cb);
    OpenSslVerifyCb verify_cb = nullptr;
    if (st.ctx_verify_cbs.get(ctx, &verify_cb)) st.ssl_verify_cbs.put(ssl, verify_cb);
  }
  return ssl;
}

// --- Group B: Post-handshake native certificate replay ---

template <size_t Slot>
const void* build_or_get_boring_chain_stack(const TlsLibSyms& syms,
                                            const void* ssl,
                                            const void* orig_stack) {
  auto& st = rt();
  auto try_from_cache = [&]() -> const void* {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.ssl_bundles.find(ssl);
    if (it == st.ssl_bundles.end()) return nullptr;
    if (it->second.boring_chain_stack != nullptr && it->second.boring_slot == Slot) {
      return it->second.boring_chain_stack;
    }
    if (!it->second.bundle.upstream_certs.empty()) {
      void* sk = syms.sk_new_null();
      if (sk != nullptr) {
        size_t pushed = 0;
        for (const auto& der : it->second.bundle.upstream_certs) {
          void* cb = syms.crypto_buffer_new(der.data(), der.size(), nullptr);
          if (cb != nullptr) {
            syms.sk_push(sk, cb);
            ++pushed;
          }
        }
        if (pushed > 0) {
          if (it->second.boring_chain_stack != nullptr) {
            it->second.retired.push_back({NativeCacheKind::kBoringChainStack,
                                          it->second.boring_chain_stack,
                                          it->second.boring_slot});
            it->second.boring_chain_stack = nullptr;
            it->second.boring_slot = kMaxTlsLibSlots;
          }
          it->second.boring_chain_stack = sk;
          it->second.boring_slot = Slot;
          report_runtime_event(EventType::kNativeBypass, kDetailNativeShadowReplay);
          return sk;
        }
        if (syms.sk_pop_free != nullptr && syms.crypto_buffer_free != nullptr) {
          syms.sk_pop_free(sk, syms.crypto_buffer_free);
        }
      }
    }
    return nullptr;
  };

  if (const void* cached = try_from_cache(); cached != nullptr) {
    return cached;
  }

  // Fallback: inspect orig_stack[0] directly (e.g., TLS session resumption or bypassed verify hook).
  if (orig_stack != nullptr && syms.sk_num != nullptr && syms.sk_value != nullptr &&
      syms.crypto_buffer_data != nullptr && syms.crypto_buffer_len != nullptr &&
      syms.sk_num(orig_stack) > 0) {
    void* leaf_buf = syms.sk_value(orig_stack, 0);
    if (leaf_buf != nullptr) {
      const uint8_t* data = syms.crypto_buffer_data(leaf_buf);
      size_t len = syms.crypto_buffer_len(leaf_buf);
      ShadowCertBundle bundle;
      if (data != nullptr && len > 0 &&
          verify_and_extract_shadow_bundle(data, len, "", &bundle) &&
          !bundle.upstream_certs.empty()) {
        cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
        if (const void* built = try_from_cache(); built != nullptr) {
          return built;
        }
      }
    }
  }
  return orig_stack;
}

template <size_t Slot>
void* build_or_get_openssl_chain_stack(const TlsLibSyms& syms,
                                       const void* ssl,
                                       void* orig_chain) {
  auto& st = rt();
  auto try_from_cache = [&]() -> void* {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.ssl_bundles.find(ssl);
    if (it == st.ssl_bundles.end()) return nullptr;
    if (it->second.openssl_chain_stack != nullptr && it->second.openssl_slot == Slot) {
      return it->second.openssl_chain_stack;
    }
    if (!it->second.bundle.upstream_certs.empty()) {
      void* sk = syms.sk_new_null();
      if (sk != nullptr) {
        size_t pushed = 0;
        for (const auto& der : it->second.bundle.upstream_certs) {
          const uint8_t* p = der.data();
          void* x = syms.d2i_x509(nullptr, &p, static_cast<long>(der.size()));
          if (x != nullptr) {
            syms.sk_push(sk, x);
            ++pushed;
          }
        }
        if (pushed > 0) {
          if (it->second.openssl_chain_stack != nullptr) {
            it->second.retired.push_back({NativeCacheKind::kOpenSslChainStack,
                                          it->second.openssl_chain_stack,
                                          it->second.openssl_slot});
            it->second.openssl_chain_stack = nullptr;
            it->second.openssl_slot = kMaxTlsLibSlots;
          }
          it->second.openssl_chain_stack = sk;
          it->second.openssl_slot = Slot;
          report_runtime_event(EventType::kNativeBypass, kDetailNativeShadowReplay);
          return sk;
        }
        if (syms.sk_pop_free != nullptr && syms.x509_free != nullptr) {
          syms.sk_pop_free(sk, syms.x509_free);
        }
      }
    }
    return nullptr;
  };

  if (void* cached = try_from_cache(); cached != nullptr) {
    return cached;
  }

  // Fallback: inspect orig_chain[0] on cache miss (e.g., session resumption or verify bypass).
  if (orig_chain != nullptr && syms.sk_num != nullptr && syms.sk_value != nullptr &&
      syms.sk_num(orig_chain) > 0) {
    std::vector<uint8_t> leaf_der;
    ShadowCertBundle bundle;
    if (extract_leaf_der_from_x509(syms, syms.sk_value(orig_chain, 0), &leaf_der) &&
        verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle) &&
        !bundle.upstream_certs.empty()) {
      cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
      if (void* built = try_from_cache(); built != nullptr) {
        return built;
      }
    }
  }
  return orig_chain;
}

template <size_t Slot>
const void* proxy_SSL_get0_peer_certificates(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  const void* orig_stack = syms.orig_ssl_get0_peer_certs ? syms.orig_ssl_get0_peer_certs(ssl) : nullptr;
  if (ssl == nullptr || orig_stack == nullptr) return orig_stack;
  if (syms.sk_new_null == nullptr || syms.sk_push == nullptr || syms.crypto_buffer_new == nullptr) {
    return orig_stack;
  }
  return build_or_get_boring_chain_stack<Slot>(syms, ssl, orig_stack);
}

template <size_t Slot, bool IsGet1>
void* proxy_SSL_get_peer_certificate_impl(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  FnSslGetPeerCert orig = IsGet1 ? syms.orig_ssl_get1_peer_cert : syms.orig_ssl_get_peer_cert;
  void* orig_x509 = orig ? orig(ssl) : nullptr;
  if (ssl == nullptr || orig_x509 == nullptr || syms.d2i_x509 == nullptr) return orig_x509;

  ShadowCertBundle bundle;
  bool have_bundle = lookup_shadow_bundle_for_ssl(ssl, &bundle);
  if (!have_bundle) {
    std::vector<uint8_t> leaf_der;
    if (extract_leaf_der_from_x509(syms, orig_x509, &leaf_der) &&
        verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle) &&
        !bundle.upstream_certs.empty()) {
      cache_shadow_bundle_for_ssl(ssl, bundle);
      have_bundle = true;
    }
  }
  if (have_bundle && !bundle.upstream_certs.empty()) {
    const uint8_t* p = bundle.upstream_certs[0].data();
    void* up_x509 = syms.d2i_x509(nullptr, &p, static_cast<long>(bundle.upstream_certs[0].size()));
    if (up_x509 != nullptr) {
      if (syms.x509_free != nullptr) syms.x509_free(orig_x509);
      report_runtime_event(EventType::kNativeBypass, kDetailNativeShadowReplay);
      return up_x509;
    }
  }
  return orig_x509;
}

template <size_t Slot>
void* proxy_SSL_get_peer_certificate(const void* ssl) {
  return proxy_SSL_get_peer_certificate_impl<Slot, false>(ssl);
}

template <size_t Slot>
void* proxy_SSL_get1_peer_certificate(const void* ssl) {
  return proxy_SSL_get_peer_certificate_impl<Slot, true>(ssl);
}

template <size_t Slot>
void* proxy_SSL_get0_peer_certificate(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  void* orig_x509 = syms.orig_ssl_get0_peer_cert ? syms.orig_ssl_get0_peer_cert(ssl) : nullptr;
  if (ssl == nullptr || orig_x509 == nullptr || syms.d2i_x509 == nullptr) return orig_x509;

  auto try_from_cache = [&]() -> void* {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.ssl_bundles.find(ssl);
    if (it == st.ssl_bundles.end()) return nullptr;
    if (it->second.openssl_leaf_x509 != nullptr && it->second.openssl_leaf_slot == Slot) {
      return it->second.openssl_leaf_x509;
    }
    if (!it->second.bundle.upstream_certs.empty()) {
      const uint8_t* p = it->second.bundle.upstream_certs[0].data();
      void* up_x509 = syms.d2i_x509(
          nullptr, &p, static_cast<long>(it->second.bundle.upstream_certs[0].size()));
      if (up_x509 != nullptr) {
        if (it->second.openssl_leaf_x509 != nullptr) {
          it->second.retired.push_back({NativeCacheKind::kOpenSslLeafX509,
                                        it->second.openssl_leaf_x509,
                                        it->second.openssl_leaf_slot});
          it->second.openssl_leaf_x509 = nullptr;
          it->second.openssl_leaf_slot = kMaxTlsLibSlots;
        }
        it->second.openssl_leaf_x509 = up_x509;
        it->second.openssl_leaf_slot = Slot;
        report_runtime_event(EventType::kNativeBypass, kDetailNativeShadowReplay);
        return up_x509;
      }
    }
    return nullptr;
  };

  if (void* cached = try_from_cache(); cached != nullptr) {
    return cached;
  }

  std::vector<uint8_t> leaf_der;
  ShadowCertBundle bundle;
  if (extract_leaf_der_from_x509(syms, orig_x509, &leaf_der) &&
      verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle) &&
      !bundle.upstream_certs.empty()) {
    cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
    if (void* built = try_from_cache(); built != nullptr) {
      return built;
    }
  }
  return orig_x509;
}

template <size_t Slot>
void* proxy_SSL_get_peer_cert_chain(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  void* orig_chain = syms.orig_ssl_get_peer_cert_chain ? syms.orig_ssl_get_peer_cert_chain(ssl) : nullptr;
  if (ssl == nullptr || orig_chain == nullptr) return orig_chain;
  if (syms.sk_new_null == nullptr || syms.sk_push == nullptr || syms.d2i_x509 == nullptr) {
    return orig_chain;
  }
  return build_or_get_openssl_chain_stack<Slot>(syms, ssl, orig_chain);
}

template <size_t Slot>
void* proxy_SSL_get0_verified_chain(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  void* orig_chain = syms.orig_ssl_get0_verified_chain ? syms.orig_ssl_get0_verified_chain(ssl) : nullptr;
  if (ssl == nullptr) return orig_chain;
  if (orig_chain == nullptr && !st.verified_ssls.contains(ssl)) return nullptr;
  if (syms.sk_new_null == nullptr || syms.sk_push == nullptr || syms.d2i_x509 == nullptr) {
    return orig_chain;
  }
  return build_or_get_openssl_chain_stack<Slot>(syms, ssl, orig_chain);
}

template <size_t Slot>
void* proxy_X509_STORE_CTX_get0_chain(const void* store_ctx) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  void* orig_chain =
      syms.orig_x509_store_ctx_get0_chain ? syms.orig_x509_store_ctx_get0_chain(store_ctx) : nullptr;
  if (store_ctx == nullptr || orig_chain == nullptr) return orig_chain;
  if (syms.sk_new_null == nullptr || syms.sk_push == nullptr || syms.d2i_x509 == nullptr) {
    return orig_chain;
  }
  void* ssl = nullptr;
  if (syms.x509_store_ctx_get_ex_data != nullptr && syms.ssl_get_ex_data_idx != nullptr) {
    int idx = syms.ssl_get_ex_data_idx();
    if (idx >= 0) ssl = syms.x509_store_ctx_get_ex_data(const_cast<void*>(store_ctx), idx);
  }
  if (ssl == nullptr) return orig_chain;
  return build_or_get_openssl_chain_stack<Slot>(syms, ssl, orig_chain);
}

// --- Group B2: SSL_SESSION peer certificate replay & BoringSSL SCT/OCSP getters (Phase 3) ---

template <size_t Slot, bool IsGet1>
void* proxy_SSL_get_session_impl(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  FnSslGetSession orig = IsGet1 ? syms.orig_ssl_get1_session : syms.orig_ssl_get_session;
  void* sess = orig ? orig(ssl) : nullptr;
  if (ssl != nullptr && sess != nullptr && g_tls_extract_ssl.get_ptr() != ssl) {
    ShadowCertBundle bundle;
    bool have_bundle = lookup_shadow_bundle_for_ssl(ssl, &bundle);
    if (!have_bundle && lookup_shadow_bundle_for_session(sess, &bundle) &&
        !bundle.upstream_certs.empty()) {
      // Session resumption: backfill the resumed SSL* from the already-verified SSL_SESSION*.
      cache_shadow_bundle_for_ssl(ssl, bundle);
      have_bundle = true;
    }
    if (!have_bundle) {
      // Unidirectional leaf extraction directly from SSL_SESSION* (never calls SSL_* getters,
      // eliminating any SSL_get0_peer_certificates <-> SSL_get_session recursion cycle).
      std::vector<uint8_t> leaf_der;
      if (extract_leaf_der_from_session(syms, sess, &leaf_der) &&
          verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle) &&
          !bundle.upstream_certs.empty()) {
        cache_shadow_bundle_for_ssl(ssl, bundle);
        have_bundle = true;
      }
    }
    if (have_bundle && !bundle.upstream_certs.empty()) {
      cache_shadow_bundle_for_session(sess, ssl, bundle, IsGet1);
    }
  }
  return sess;
}

template <size_t Slot>
void* proxy_SSL_get_session(const void* ssl) {
  return proxy_SSL_get_session_impl<Slot, false>(ssl);
}

template <size_t Slot>
void* proxy_SSL_get1_session(const void* ssl) {
  return proxy_SSL_get_session_impl<Slot, true>(ssl);
}

template <size_t Slot>
void proxy_SSL_SESSION_free(void* session) {
  auto& st = rt();
  if (session != nullptr) {
    if (g_freeing_ssl_session.get_ptr() == session) {
      // Already decremented by proxy_SSL_free for ssl_to_session[ssl]; consume once so
      // an internal SSL_free -> SSL_SESSION_free@plt call does not double-decrement ref_hint.
      g_freeing_ssl_session.set_ptr(nullptr);
    } else {
      release_session_bundle_ref(session);
    }
  }
  FnSslSessionFree orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_ssl_session_free;
  }
  if (orig != nullptr) orig(session);
}

template <size_t Slot>
void* proxy_SSL_SESSION_get0_peer(const void* session) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  void* orig_x509 = syms.orig_ssl_session_get0_peer ? syms.orig_ssl_session_get0_peer(session) : nullptr;
  if (session == nullptr || orig_x509 == nullptr || syms.d2i_x509 == nullptr) return orig_x509;

  auto try_from_session_cache = [&]() -> void* {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.session_bundles.find(session);
    if (it == st.session_bundles.end()) return nullptr;
    if (it->second.openssl_leaf_x509 != nullptr && it->second.openssl_leaf_slot == Slot) {
      return it->second.openssl_leaf_x509;
    }
    if (!it->second.bundle.upstream_certs.empty()) {
      const uint8_t* p = it->second.bundle.upstream_certs[0].data();
      void* up_x509 = syms.d2i_x509(
          nullptr, &p, static_cast<long>(it->second.bundle.upstream_certs[0].size()));
      if (up_x509 != nullptr) {
        if (it->second.openssl_leaf_x509 != nullptr) {
          it->second.retired.push_back({NativeCacheKind::kOpenSslLeafX509,
                                        it->second.openssl_leaf_x509,
                                        it->second.openssl_leaf_slot});
          it->second.openssl_leaf_x509 = nullptr;
          it->second.openssl_leaf_slot = kMaxTlsLibSlots;
        }
        it->second.openssl_leaf_x509 = up_x509;
        it->second.openssl_leaf_slot = Slot;
        report_runtime_event(EventType::kNativeBypass, kDetailSessionPeerReplay);
        return up_x509;
      }
    }
    return nullptr;
  };

  if (void* cached = try_from_session_cache(); cached != nullptr) {
    return cached;
  }

  std::vector<uint8_t> leaf_der;
  ShadowCertBundle bundle;
  if (extract_leaf_der_from_x509(syms, orig_x509, &leaf_der) &&
      verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle) &&
      !bundle.upstream_certs.empty()) {
    cache_shadow_bundle_for_session(session, nullptr, bundle, false);
    if (void* built = try_from_session_cache(); built != nullptr) {
      return built;
    }
  }
  return orig_x509;
}

template <size_t Slot>
const void* proxy_SSL_SESSION_get0_peer_certificates(const void* session) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  const void* orig_stack =
      syms.orig_ssl_session_get0_peer_certs ? syms.orig_ssl_session_get0_peer_certs(session) : nullptr;
  if (session == nullptr || orig_stack == nullptr) return orig_stack;
  if (syms.sk_new_null == nullptr || syms.sk_push == nullptr || syms.crypto_buffer_new == nullptr) {
    return orig_stack;
  }

  auto try_from_session_cache = [&]() -> const void* {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.session_bundles.find(session);
    if (it == st.session_bundles.end()) return nullptr;
    if (it->second.boring_chain_stack != nullptr && it->second.boring_slot == Slot) {
      return it->second.boring_chain_stack;
    }
    if (!it->second.bundle.upstream_certs.empty()) {
      void* sk = syms.sk_new_null();
      if (sk != nullptr) {
        size_t pushed = 0;
        for (const auto& der : it->second.bundle.upstream_certs) {
          void* cb = syms.crypto_buffer_new(der.data(), der.size(), nullptr);
          if (cb != nullptr) {
            syms.sk_push(sk, cb);
            ++pushed;
          }
        }
        if (pushed > 0) {
          if (it->second.boring_chain_stack != nullptr) {
            it->second.retired.push_back({NativeCacheKind::kBoringChainStack,
                                          it->second.boring_chain_stack,
                                          it->second.boring_slot});
            it->second.boring_chain_stack = nullptr;
            it->second.boring_slot = kMaxTlsLibSlots;
          }
          it->second.boring_chain_stack = sk;
          it->second.boring_slot = Slot;
          report_runtime_event(EventType::kNativeBypass, kDetailSessionPeerReplay);
          return sk;
        }
        if (syms.sk_pop_free != nullptr && syms.crypto_buffer_free != nullptr) {
          syms.sk_pop_free(sk, syms.crypto_buffer_free);
        }
      }
    }
    return nullptr;
  };

  if (const void* cached = try_from_session_cache(); cached != nullptr) {
    return cached;
  }

  if (syms.sk_num != nullptr && syms.sk_value != nullptr && syms.crypto_buffer_data != nullptr &&
      syms.crypto_buffer_len != nullptr && syms.sk_num(orig_stack) > 0) {
    void* leaf_buf = syms.sk_value(orig_stack, 0);
    if (leaf_buf != nullptr) {
      const uint8_t* data = syms.crypto_buffer_data(leaf_buf);
      size_t len = syms.crypto_buffer_len(leaf_buf);
      ShadowCertBundle bundle;
      if (data != nullptr && len > 0 &&
          verify_and_extract_shadow_bundle(data, len, "", &bundle) &&
          !bundle.upstream_certs.empty()) {
        cache_shadow_bundle_for_session(session, nullptr, bundle, false);
        if (const void* built = try_from_session_cache(); built != nullptr) {
          return built;
        }
      }
    }
  }
  return orig_stack;
}

template <size_t Slot, bool IsOcsp>
void proxy_SSL_get0_sct_or_ocsp_impl(const void* ssl, const uint8_t** out_data, size_t* out_len) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  FnSslGet0DataLen orig = IsOcsp ? syms.orig_ssl_get0_ocsp_resp : syms.orig_ssl_get0_sct_list;
  if (orig != nullptr) {
    orig(ssl, out_data, out_len);
  } else {
    if (out_data != nullptr) *out_data = nullptr;
    if (out_len != nullptr) *out_len = 0;
  }
  if (ssl == nullptr || out_data == nullptr || out_len == nullptr) return;

  // Look up stable buffer owned by CachedSslShadow (valid until SSL_free).
  auto try_fill_locked = [&]() -> bool {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.ssl_bundles.find(ssl);
    if (it == st.ssl_bundles.end()) return false;
    const auto& vec = IsOcsp ? it->second.bundle.ocsp_resp : it->second.bundle.sct_list;
    if (vec.empty()) return false;
    *out_data = vec.data();
    *out_len = vec.size();
    return true;
  };
  if (try_fill_locked()) return;

  std::vector<uint8_t> leaf_der;
  ShadowCertBundle bundle;
  if (extract_leaf_der_from_ssl(syms, ssl, &leaf_der) &&
      verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle)) {
    cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
    (void)try_fill_locked();
  }
}

template <size_t Slot>
void proxy_SSL_get0_signed_cert_timestamp_list(const void* ssl,
                                               const uint8_t** out_data,
                                               size_t* out_len) {
  proxy_SSL_get0_sct_or_ocsp_impl<Slot, false>(ssl, out_data, out_len);
}

template <size_t Slot>
void proxy_SSL_get0_ocsp_response(const void* ssl, const uint8_t** out_data, size_t* out_len) {
  proxy_SSL_get0_sct_or_ocsp_impl<Slot, true>(ssl, out_data, out_len);
}

// --- Group C: MbedTLS & WolfSSL PLT proxies ---

struct MbedTlsAsn1Buf {
  int tag;
  size_t len;
  unsigned char* p;
};

struct MbedTlsCrtV3Prefix {
  int own_buffer;
  MbedTlsAsn1Buf raw;
};

bool try_extract_mbedtls_raw(const void* crt, const uint8_t** data_out, size_t* len_out) {
  if (crt == nullptr) return false;
  // MbedTLS 2.x layout: raw is at offset 0.
  const auto* v2 = reinterpret_cast<const MbedTlsAsn1Buf*>(crt);
  if (v2->tag == 0x30 && v2->len >= 64 && v2->len <= kMaxLeafDerSize &&
      v2->p != nullptr && v2->p[0] == 0x30) {
    *data_out = v2->p;
    *len_out = v2->len;
    return true;
  }
  // MbedTLS 3.x layout: int own_buffer (0 or 1) precedes raw.
  const auto* v3 = reinterpret_cast<const MbedTlsCrtV3Prefix*>(crt);
  if ((v3->own_buffer == 0 || v3->own_buffer == 1) &&
      v3->raw.tag == 0x30 && v3->raw.len >= 64 && v3->raw.len <= kMaxLeafDerSize &&
      v3->raw.p != nullptr && v3->raw.p[0] == 0x30) {
    *data_out = v3->raw.p;
    *len_out = v3->raw.len;
    return true;
  }
  return false;
}

template <size_t Slot>
int proxy_mbedtls_x509_crt_verify(void* crt,
                                  void* trust_ca,
                                  void* ca_crl,
                                  const char* cn,
                                  uint32_t* flags,
                                  int (*f_vrfy)(void*, void*, int, uint32_t*),
                                  void* p_vrfy) {
  const uint8_t* raw_der = nullptr;
  size_t raw_len = 0;
  if (try_extract_mbedtls_raw(crt, &raw_der, &raw_len)) {
    std::string_view sni = cn ? std::string_view(cn) : std::string_view{};
    if (evaluate_leaf_policy(raw_der, raw_len, sni, nullptr, nullptr)) {
      if (flags != nullptr) *flags = 0;
      report_runtime_event(EventType::kNativeBypass, kDetailMbedTlsBypass);
      return 0;
    }
  }
  FnMbedtlsVerify orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(rt().tls_mu);
    orig = rt().lib_slots[Slot].orig_mbedtls_verify;
  }
  return orig ? orig(crt, trust_ca, ca_crl, cn, flags, f_vrfy, p_vrfy) : -1;
}

template <size_t Slot>
int proxy_mbedtls_x509_crt_verify_with_profile(void* crt,
                                               void* trust_ca,
                                               void* ca_crl,
                                               const void* profile,
                                               const char* cn,
                                               uint32_t* flags,
                                               int (*f_vrfy)(void*, void*, int, uint32_t*),
                                               void* p_vrfy) {
  const uint8_t* raw_der = nullptr;
  size_t raw_len = 0;
  if (try_extract_mbedtls_raw(crt, &raw_der, &raw_len)) {
    std::string_view sni = cn ? std::string_view(cn) : std::string_view{};
    if (evaluate_leaf_policy(raw_der, raw_len, sni, nullptr, nullptr)) {
      if (flags != nullptr) *flags = 0;
      report_runtime_event(EventType::kNativeBypass, kDetailMbedTlsBypass);
      return 0;
    }
  }
  FnMbedtlsVerifyWithProfile orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(rt().tls_mu);
    orig = rt().lib_slots[Slot].orig_mbedtls_verify_with_profile;
  }
  return orig ? orig(crt, trust_ca, ca_crl, profile, cn, flags, f_vrfy, p_vrfy) : -1;
}

template <size_t Slot>
int proxy_mbedtls_x509_crt_verify_restartable(void* crt,
                                              void* trust_ca,
                                              void* ca_crl,
                                              const void* profile,
                                              const char* cn,
                                              uint32_t* flags,
                                              int (*f_vrfy)(void*, void*, int, uint32_t*),
                                              void* p_vrfy,
                                              void* rs_ctx) {
  const uint8_t* raw_der = nullptr;
  size_t raw_len = 0;
  if (try_extract_mbedtls_raw(crt, &raw_der, &raw_len)) {
    std::string_view sni = cn ? std::string_view(cn) : std::string_view{};
    if (evaluate_leaf_policy(raw_der, raw_len, sni, nullptr, nullptr)) {
      if (flags != nullptr) *flags = 0;
      report_runtime_event(EventType::kNativeBypass, kDetailMbedTlsBypass);
      return 0;
    }
  }
  FnMbedtlsVerifyRestartable orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(rt().tls_mu);
    orig = rt().lib_slots[Slot].orig_mbedtls_verify_restartable;
  }
  return orig ? orig(crt, trust_ca, ca_crl, profile, cn, flags, f_vrfy, p_vrfy, rs_ctx) : -1;
}

template <size_t Slot>
const void* proxy_mbedtls_ssl_get_peer_cert(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  const void* orig_crt =
      syms.orig_mbedtls_ssl_get_peer_cert ? syms.orig_mbedtls_ssl_get_peer_cert(ssl) : nullptr;
  if (ssl == nullptr || orig_crt == nullptr || syms.mbedtls_crt_init == nullptr ||
      syms.mbedtls_crt_parse_der == nullptr || syms.mbedtls_crt_free == nullptr) {
    return orig_crt;
  }

  auto try_from_cache = [&]() -> const void* {
    std::lock_guard<std::mutex> lock(st.bundle_mu);
    auto it = st.ssl_bundles.find(ssl);
    if (it == st.ssl_bundles.end()) return nullptr;
    if (it->second.mbedtls_peer_crt != nullptr && it->second.mbedtls_slot == Slot) {
      return it->second.mbedtls_peer_crt;
    }
    if (!it->second.bundle.upstream_certs.empty()) {
      void* buf = std::calloc(1, kMbedtlsCrtAllocSize);
      if (buf != nullptr) {
        syms.mbedtls_crt_init(buf);
        bool any_ok = false;
        for (const auto& der : it->second.bundle.upstream_certs) {
          if (syms.mbedtls_crt_parse_der(buf, der.data(), der.size()) == 0) {
            any_ok = true;
          }
        }
        if (any_ok) {
          if (it->second.mbedtls_peer_crt != nullptr) {
            it->second.retired.push_back({NativeCacheKind::kMbedtlsPeerCrt,
                                          it->second.mbedtls_peer_crt,
                                          it->second.mbedtls_slot});
            it->second.mbedtls_peer_crt = nullptr;
            it->second.mbedtls_slot = kMaxTlsLibSlots;
          }
          it->second.mbedtls_peer_crt = buf;
          it->second.mbedtls_slot = Slot;
          report_runtime_event(EventType::kNativeBypass, kDetailMbedTlsBypass);
          return buf;
        }
        syms.mbedtls_crt_free(buf);
        std::free(buf);
      }
    }
    return nullptr;
  };

  if (const void* cached = try_from_cache(); cached != nullptr) {
    return cached;
  }

  const uint8_t* raw_der = nullptr;
  size_t raw_len = 0;
  ShadowCertBundle bundle;
  if (try_extract_mbedtls_raw(orig_crt, &raw_der, &raw_len) &&
      verify_and_extract_shadow_bundle(raw_der, raw_len, "", &bundle) &&
      !bundle.upstream_certs.empty()) {
    cache_shadow_bundle_for_ssl(ssl, std::move(bundle));
    if (const void* built = try_from_cache(); built != nullptr) {
      return built;
    }
  }
  return orig_crt;
}

template <size_t Slot>
void proxy_mbedtls_ssl_free(void* ssl) {
  auto& st = rt();
  FnMbedtlsSslFree orig = nullptr;
  if (ssl != nullptr) {
    erase_shadow_bundle_for_ssl(ssl);
  }
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_mbedtls_ssl_free;
  }
  if (orig != nullptr) orig(ssl);
}

template <size_t Slot>
void proxy_wolfSSL_CTX_set_verify(void* ctx, int mode, OpenSslVerifyCb cb) {
  auto& st = rt();
  FnSslCtxSetVerify orig = nullptr;
  FnSslCtxSetExData set_ex_data = nullptr;
  int ex_data_idx = -1;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_wolfssl_ctx_set_verify;
    set_ex_data = st.lib_slots[Slot].wolfssl_ctx_set_ex_data;
    ex_data_idx = st.lib_slots[Slot].wolf_ctx_ex_data_idx;
    if (ctx != nullptr) {
      if (cb == &wolfssl_verify_cb_trampoline<Slot>) {
        // Already wrapped; preserve original callback mapping.
      } else if (cb != nullptr) {
        st.wolf_ctx_verify_cbs.put(ctx, cb);
        cb = &wolfssl_verify_cb_trampoline<Slot>;
        attach_ctx_ex_data_guard(ctx, set_ex_data, ex_data_idx);
      } else if (mode != 0) {
        st.wolf_ctx_verify_cbs.erase(ctx);
        cb = &wolfssl_verify_cb_trampoline<Slot>;
      } else {
        st.wolf_ctx_verify_cbs.erase(ctx);
      }
    }
  }
  if (orig != nullptr) orig(ctx, mode, cb);
}

template <size_t Slot>
void proxy_wolfSSL_set_verify(void* ssl, int mode, OpenSslVerifyCb cb) {
  auto& st = rt();
  FnSslSetVerify orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_wolfssl_set_verify;
    if (ssl != nullptr) {
      if (cb == &wolfssl_verify_cb_trampoline<Slot>) {
        // Already wrapped; preserve original callback mapping.
      } else if (cb != nullptr) {
        st.wolf_ssl_verify_cbs.put(ssl, cb);
        cb = &wolfssl_verify_cb_trampoline<Slot>;
      } else if (mode != 0) {
        cb = &wolfssl_verify_cb_trampoline<Slot>;
      }
    }
  }
  if (orig != nullptr) orig(ssl, mode, cb);
}

template <size_t Slot>
long proxy_wolfSSL_get_verify_result(const void* ssl) {
  auto& st = rt();
  if (ssl != nullptr && st.verified_ssls.contains(ssl)) {
    return kX509VOk;
  }
  FnSslGetVerifyResult orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_wolfssl_get_verify_result;
  }
  return orig ? orig(ssl) : kX509VOk;
}

template <size_t Slot>
void* proxy_wolfSSL_get_peer_certificate(const void* ssl) {
  auto& st = rt();
  TlsLibSyms syms{};
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
  }
  void* orig_x509 = syms.orig_wolfssl_get_peer_cert ? syms.orig_wolfssl_get_peer_cert(ssl) : nullptr;
  if (ssl == nullptr || orig_x509 == nullptr ||
      (syms.wolfssl_d2i_x509 == nullptr && syms.d2i_x509 == nullptr)) {
    return orig_x509;
  }

  ShadowCertBundle bundle;
  bool have_bundle = lookup_shadow_bundle_for_ssl(ssl, &bundle);
  if (!have_bundle) {
    std::vector<uint8_t> leaf_der;
    if (extract_leaf_der_from_wolfssl_x509(syms, orig_x509, &leaf_der) &&
        verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle) &&
        !bundle.upstream_certs.empty()) {
      cache_shadow_bundle_for_ssl(ssl, bundle);
      have_bundle = true;
    }
  }
  if (have_bundle && !bundle.upstream_certs.empty()) {
    const uint8_t* p = bundle.upstream_certs[0].data();
    void* up_x509 = syms.wolfssl_d2i_x509
                        ? syms.wolfssl_d2i_x509(
                              nullptr, &p, static_cast<int>(bundle.upstream_certs[0].size()))
                        : syms.d2i_x509(
                              nullptr, &p, static_cast<long>(bundle.upstream_certs[0].size()));
    if (up_x509 != nullptr) {
      if (syms.wolfssl_x509_free != nullptr) syms.wolfssl_x509_free(orig_x509);
      report_runtime_event(EventType::kNativeBypass, kDetailWolfSslBypass);
      return up_x509;
    }
  }
  return orig_x509;
}

template <size_t Slot>
void proxy_wolfSSL_free(void* ssl) {
  auto& st = rt();
  FnSslFree orig = nullptr;
  if (ssl != nullptr) {
    st.verified_ssls.erase(ssl);
    erase_shadow_bundle_for_ssl(ssl);
    std::lock_guard<std::mutex> lock(st.tls_mu);
    st.wolf_ssl_verify_cbs.erase(ssl);
    orig = st.lib_slots[Slot].orig_wolfssl_free;
  } else {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_wolfssl_free;
  }
  if (orig != nullptr) orig(ssl);
}

template <size_t Slot>
void proxy_wolfSSL_CTX_free(void* ctx) {
  auto& st = rt();
  FnSslCtxFree orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    auto& syms = st.lib_slots[Slot];
    orig = syms.orig_wolfssl_ctx_free;
    if (ctx != nullptr) {
      const bool guarded = syms.wolf_ctx_ex_data_idx >= 0 &&
                           syms.wolfssl_ctx_get_ex_data != nullptr &&
                           syms.wolfssl_ctx_get_ex_data(ctx, syms.wolf_ctx_ex_data_idx) == ctx;
      if (!guarded) st.wolf_ctx_verify_cbs.erase(ctx);
    }
  }
  if (orig != nullptr) orig(ctx);
}

template <size_t Slot>
void* proxy_wolfSSL_new(void* ctx) {
  auto& st = rt();
  FnSslNew orig = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    orig = st.lib_slots[Slot].orig_wolfssl_new;
  }
  if (orig == nullptr) return nullptr;
  void* ssl = orig(ctx);
  if (ssl != nullptr) {
    std::lock_guard<std::mutex> lock(st.dedup_mu);
    st.store_ctx_dedup.erase_by_ssl(ssl);
  }
  if (ssl != nullptr && ctx != nullptr) {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    OpenSslVerifyCb verify_cb = nullptr;
    if (st.wolf_ctx_verify_cbs.get(ctx, &verify_cb)) {
      st.wolf_ssl_verify_cbs.put(ssl, verify_cb);
    }
  }
  return ssl;
}

// --- Slot dispatch helper for PLT registration ---

template <typename Fn, Fn... Proxies, typename MemberPtr>
void* resolve_slotted_proxy(void* orig_fn, MemberPtr member) {
  static constexpr std::array<Fn, kMaxTlsLibSlots> kProxies = {Proxies...};
  for (Fn p : kProxies) {
    if (orig_fn == reinterpret_cast<void*>(p)) return nullptr;  // Already hooked
  }
  size_t slot = get_or_register_tls_slot(orig_fn);
  if (slot >= kMaxTlsLibSlots) return nullptr;
  {
    std::lock_guard<std::mutex> lock(rt().tls_mu);
    auto& field = rt().lib_slots[slot].*member;
    if (field == nullptr) {
      field = reinterpret_cast<Fn>(orig_fn);
    }
  }
  return reinterpret_cast<void*>(kProxies[slot]);
}

#define MAKE_RESOLVER(Name, FnType, ProxyTpl, Field)                                               \
  void* resolve_##Name(void* orig_fn, void*) {                                                     \
    return resolve_slotted_proxy<FnType,                                                           \
        &ProxyTpl<0>, &ProxyTpl<1>, &ProxyTpl<2>, &ProxyTpl<3>,                                    \
        &ProxyTpl<4>, &ProxyTpl<5>, &ProxyTpl<6>, &ProxyTpl<7>,                                    \
        &ProxyTpl<8>, &ProxyTpl<9>, &ProxyTpl<10>, &ProxyTpl<11>,                                  \
        &ProxyTpl<12>, &ProxyTpl<13>, &ProxyTpl<14>, &ProxyTpl<15>>(orig_fn, &TlsLibSyms::Field);  \
  }

MAKE_RESOLVER(SSL_CTX_set_custom_verify, FnSslCtxSetCustomVerify, proxy_SSL_CTX_set_custom_verify, orig_ssl_ctx_set_custom_verify)
MAKE_RESOLVER(SSL_set_custom_verify, FnSslSetCustomVerify, proxy_SSL_set_custom_verify, orig_ssl_set_custom_verify)
MAKE_RESOLVER(SSL_CTX_set_verify, FnSslCtxSetVerify, proxy_SSL_CTX_set_verify, orig_ssl_ctx_set_verify)
MAKE_RESOLVER(SSL_set_verify, FnSslSetVerify, proxy_SSL_set_verify, orig_ssl_set_verify)
MAKE_RESOLVER(SSL_CTX_set_cert_verify_callback, FnSslCtxSetCertVerifyCb, proxy_SSL_CTX_set_cert_verify_callback, orig_ssl_ctx_set_cert_verify_cb)
MAKE_RESOLVER(X509_verify_cert, FnX509VerifyCert, proxy_X509_verify_cert, orig_x509_verify_cert)
MAKE_RESOLVER(SSL_get_verify_result, FnSslGetVerifyResult, proxy_SSL_get_verify_result, orig_ssl_get_verify_result)
MAKE_RESOLVER(SSL_free, FnSslFree, proxy_SSL_free, orig_ssl_free)
MAKE_RESOLVER(SSL_CTX_free, FnSslCtxFree, proxy_SSL_CTX_free, orig_ssl_ctx_free)
MAKE_RESOLVER(SSL_new, FnSslNew, proxy_SSL_new, orig_ssl_new)
MAKE_RESOLVER(SSL_get0_peer_certificates, FnSslGet0PeerCerts, proxy_SSL_get0_peer_certificates, orig_ssl_get0_peer_certs)
MAKE_RESOLVER(SSL_get_peer_certificate, FnSslGetPeerCert, proxy_SSL_get_peer_certificate, orig_ssl_get_peer_cert)
MAKE_RESOLVER(SSL_get1_peer_certificate, FnSslGetPeerCert, proxy_SSL_get1_peer_certificate, orig_ssl_get1_peer_cert)
MAKE_RESOLVER(SSL_get0_peer_certificate, FnSslGetPeerCert, proxy_SSL_get0_peer_certificate, orig_ssl_get0_peer_cert)
MAKE_RESOLVER(SSL_get_peer_cert_chain, FnSslGetPeerCertChain, proxy_SSL_get_peer_cert_chain, orig_ssl_get_peer_cert_chain)
MAKE_RESOLVER(SSL_get0_verified_chain, FnSslGetPeerCertChain, proxy_SSL_get0_verified_chain, orig_ssl_get0_verified_chain)
MAKE_RESOLVER(X509_STORE_CTX_get0_chain, FnX509StoreCtxGet0Chain, proxy_X509_STORE_CTX_get0_chain, orig_x509_store_ctx_get0_chain)
MAKE_RESOLVER(SSL_get_session, FnSslGetSession, proxy_SSL_get_session, orig_ssl_get_session)
MAKE_RESOLVER(SSL_get1_session, FnSslGetSession, proxy_SSL_get1_session, orig_ssl_get1_session)
MAKE_RESOLVER(SSL_SESSION_free, FnSslSessionFree, proxy_SSL_SESSION_free, orig_ssl_session_free)
MAKE_RESOLVER(SSL_SESSION_get0_peer, FnSslSessionGet0Peer, proxy_SSL_SESSION_get0_peer, orig_ssl_session_get0_peer)
MAKE_RESOLVER(SSL_SESSION_get0_peer_certificates, FnSslSessionGet0PeerCerts, proxy_SSL_SESSION_get0_peer_certificates, orig_ssl_session_get0_peer_certs)
MAKE_RESOLVER(SSL_get0_signed_cert_timestamp_list, FnSslGet0DataLen, proxy_SSL_get0_signed_cert_timestamp_list, orig_ssl_get0_sct_list)
MAKE_RESOLVER(SSL_get0_ocsp_response, FnSslGet0DataLen, proxy_SSL_get0_ocsp_response, orig_ssl_get0_ocsp_resp)
MAKE_RESOLVER(mbedtls_x509_crt_verify, FnMbedtlsVerify, proxy_mbedtls_x509_crt_verify, orig_mbedtls_verify)
MAKE_RESOLVER(mbedtls_x509_crt_verify_with_profile, FnMbedtlsVerifyWithProfile, proxy_mbedtls_x509_crt_verify_with_profile, orig_mbedtls_verify_with_profile)
MAKE_RESOLVER(mbedtls_x509_crt_verify_restartable, FnMbedtlsVerifyRestartable, proxy_mbedtls_x509_crt_verify_restartable, orig_mbedtls_verify_restartable)
MAKE_RESOLVER(mbedtls_ssl_get_peer_cert, FnMbedtlsSslGetPeerCert, proxy_mbedtls_ssl_get_peer_cert, orig_mbedtls_ssl_get_peer_cert)
MAKE_RESOLVER(mbedtls_ssl_free, FnMbedtlsSslFree, proxy_mbedtls_ssl_free, orig_mbedtls_ssl_free)
MAKE_RESOLVER(wolfSSL_CTX_set_verify, FnSslCtxSetVerify, proxy_wolfSSL_CTX_set_verify, orig_wolfssl_ctx_set_verify)
MAKE_RESOLVER(wolfSSL_set_verify, FnSslSetVerify, proxy_wolfSSL_set_verify, orig_wolfssl_set_verify)
MAKE_RESOLVER(wolfSSL_get_verify_result, FnSslGetVerifyResult, proxy_wolfSSL_get_verify_result, orig_wolfssl_get_verify_result)
MAKE_RESOLVER(wolfSSL_get_peer_certificate, FnSslGetPeerCert, proxy_wolfSSL_get_peer_certificate, orig_wolfssl_get_peer_cert)
MAKE_RESOLVER(wolfSSL_free, FnSslFree, proxy_wolfSSL_free, orig_wolfssl_free)
MAKE_RESOLVER(wolfSSL_CTX_free, FnSslCtxFree, proxy_wolfSSL_CTX_free, orig_wolfssl_ctx_free)
MAKE_RESOLVER(wolfSSL_new, FnSslNew, proxy_wolfSSL_new, orig_wolfssl_new)

#undef MAKE_RESOLVER

void on_plt_slot_patched(const char* caller_path, const char* symbol_name, void* /*user_data*/) {
  if (caller_path == nullptr || symbol_name == nullptr) return;
  if (std::strstr(caller_path, "libjavacrypto.so") == nullptr) return;
  auto& st = rt();
  if (std::strcmp(symbol_name, "SSL_CTX_set_custom_verify") == 0 ||
      std::strcmp(symbol_name, "SSL_set_custom_verify") == 0 ||
      std::strcmp(symbol_name, "SSL_CTX_set_cert_verify_callback") == 0) {
    st.javacrypto_verify_plt_hooked.store(true, std::memory_order_release);
  } else if (std::strcmp(symbol_name, "SSL_get0_peer_certificates") == 0) {
    st.javacrypto_peer_certs_plt_hooked.store(true, std::memory_order_release);
  }
}

bool should_patch_native_tls_plt_slot(const char* caller_path,
                                      const char* symbol_name,
                                      bool is_self_dso,
                                      void* /*user_data*/) {
  return plt_logic::should_patch_tls_plt_slot(
      caller_path ? std::string_view(caller_path) : std::string_view{},
      symbol_name ? std::string_view(symbol_name) : std::string_view{},
      is_self_dso);
}

bool apply_native_tls_plt_hooks() {
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.plt_mu);
  const size_t before_bases = st.plt_patched_bases.size();
  static const auto* kTargets = new std::vector<PltHookTarget>{
      // Group A: Handshake verification
      {"SSL_CTX_set_custom_verify", &resolve_SSL_CTX_set_custom_verify, nullptr},
      {"SSL_set_custom_verify", &resolve_SSL_set_custom_verify, nullptr},
      {"SSL_CTX_set_verify", &resolve_SSL_CTX_set_verify, nullptr},
      {"SSL_set_verify", &resolve_SSL_set_verify, nullptr},
      {"SSL_CTX_set_cert_verify_callback", &resolve_SSL_CTX_set_cert_verify_callback, nullptr},
      {"X509_verify_cert", &resolve_X509_verify_cert, nullptr},
      {"SSL_get_verify_result", &resolve_SSL_get_verify_result, nullptr},
      {"SSL_free", &resolve_SSL_free, nullptr},
      {"SSL_CTX_free", &resolve_SSL_CTX_free, nullptr},
      {"SSL_new", &resolve_SSL_new, nullptr},
      // Group B: Native post-handshake certificate / session / SCT / OCSP replay
      {"SSL_get0_peer_certificates", &resolve_SSL_get0_peer_certificates, nullptr},
      {"SSL_get_peer_certificate", &resolve_SSL_get_peer_certificate, nullptr},
      {"SSL_get1_peer_certificate", &resolve_SSL_get1_peer_certificate, nullptr},
      {"SSL_get0_peer_certificate", &resolve_SSL_get0_peer_certificate, nullptr},
      {"SSL_get_peer_cert_chain", &resolve_SSL_get_peer_cert_chain, nullptr},
      {"SSL_get0_verified_chain", &resolve_SSL_get0_verified_chain, nullptr},
      {"X509_STORE_CTX_get0_chain", &resolve_X509_STORE_CTX_get0_chain, nullptr},
      {"SSL_get_session", &resolve_SSL_get_session, nullptr},
      {"SSL_get1_session", &resolve_SSL_get1_session, nullptr},
      {"SSL_SESSION_free", &resolve_SSL_SESSION_free, nullptr},
      {"SSL_SESSION_get0_peer", &resolve_SSL_SESSION_get0_peer, nullptr},
      {"SSL_SESSION_get0_peer_certificates", &resolve_SSL_SESSION_get0_peer_certificates, nullptr},
      {"SSL_get0_signed_cert_timestamp_list", &resolve_SSL_get0_signed_cert_timestamp_list, nullptr},
      {"SSL_get0_ocsp_response", &resolve_SSL_get0_ocsp_response, nullptr},
      // Group C: MbedTLS / WolfSSL
      {"mbedtls_x509_crt_verify", &resolve_mbedtls_x509_crt_verify, nullptr},
      {"mbedtls_x509_crt_verify_with_profile", &resolve_mbedtls_x509_crt_verify_with_profile, nullptr},
      {"mbedtls_x509_crt_verify_restartable", &resolve_mbedtls_x509_crt_verify_restartable, nullptr},
      {"mbedtls_ssl_get_peer_cert", &resolve_mbedtls_ssl_get_peer_cert, nullptr},
      {"mbedtls_ssl_free", &resolve_mbedtls_ssl_free, nullptr},
      {"wolfSSL_CTX_set_verify", &resolve_wolfSSL_CTX_set_verify, nullptr},
      {"wolfSSL_set_verify", &resolve_wolfSSL_set_verify, nullptr},
      {"wolfSSL_get_verify_result", &resolve_wolfSSL_get_verify_result, nullptr},
      {"wolfSSL_get_peer_certificate", &resolve_wolfSSL_get_peer_certificate, nullptr},
      {"wolfSSL_free", &resolve_wolfSSL_free, nullptr},
      {"wolfSSL_CTX_free", &resolve_wolfSSL_CTX_free, nullptr},
      {"wolfSSL_new", &resolve_wolfSSL_new, nullptr},
  };
  apply_plt_hooks_incremental(*kTargets, &st.plt_patched_bases, false, &on_plt_slot_patched,
                              nullptr, &should_patch_native_tls_plt_slot, nullptr);
  return st.plt_patched_bases.size() > before_bases;
}

void on_dlopen_new_library() {
  auto& st = rt();
  bool new_elf_loaded = false;
  if (st.policy.enable_native()) {
    new_elf_loaded = apply_native_tls_plt_hooks();
    if (st.policy.enable_java() && is_javacrypto_plt_ready()) {
      maybe_downgrade_auto_provider_to_minimal();
    }
  } else if (st.policy.enable_java()) {
    std::unordered_set<uintptr_t> live = collect_loaded_elf_bases();
    std::lock_guard<std::mutex> lock(st.plt_mu);
    for (uintptr_t base : live) {
      if (st.plt_patched_bases.insert(base).second) {
        new_elf_loaded = true;
      }
    }
  }
  if (st.policy.enable_java()) {
    scan_and_hook_dynamic_conscrypt_jni();
    // Always verify the current ApplicationConfig.getDefaultInstance() before dlopen()
    // returns: NetworkSecurityConfigProvider.handleNewApplication() replaces sInstance
    // during LoadedApk.makeApplicationInner() (and secondary APK loads), discarding any
    // wrap applied to the earlier install() instance. JVM-attached callers hit a ~1us
    // zero-thread fast path when unchanged; unattached native threads only spawn when a
    // genuinely new ELF was mapped.
    (void)ensure_app_config_trust_manager_wrapped_sync(new_elf_loaded);
  }
  if (st.policy.enable_static_tls()) {
    scan_and_hook_static_boringssl();
  }
}

void on_dlclose_library() {
  auto& st = rt();
  std::unordered_set<uintptr_t> live = collect_loaded_elf_bases();
  {
    std::lock_guard<std::mutex> lock(st.plt_mu);
    for (auto it = st.plt_patched_bases.begin(); it != st.plt_patched_bases.end();) {
      if (live.find(*it) == live.end()) {
        it = st.plt_patched_bases.erase(it);
      } else {
        ++it;
      }
    }
  }
  prune_unloaded_conscrypt_fbases(live);
  prune_unloaded_static_tls_fbases(live);
}

}  // namespace

void set_runtime_session_key(uint64_t session_mac_gen, const uint8_t key[32]) {
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.verifier_mu);
  st.verifier.set_session_key(session_mac_gen, key);
  st.verifier_has_key.store(true, std::memory_order_release);
}

void clear_runtime_session_key() {
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.verifier_mu);
  st.verifier.clear_session_key();
  st.verifier_has_key.store(false, std::memory_order_release);
}

void set_runtime_ca_identity(std::string ca_sha256, std::string ca_subject_hash) {
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.verifier_mu);
  st.ca_sha256 = std::move(ca_sha256);
  st.ca_subject_hash = std::move(ca_subject_hash);
}

void set_runtime_replay_delegate_fallback(bool enabled) {
  rt().live_delegate_fallback.store(enabled, std::memory_order_release);
}

void set_runtime_bundle_shm(const BundleShm* bundle_shm, bool enabled) {
  auto& st = rt();
  st.policy.bundle_shm = bundle_shm;
  st.live_bundle_shm.store(enabled && bundle_shm != nullptr, std::memory_order_release);
}

bool query_live_replay_delegate_fallback() {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) {
    (void)sync_from_live_shm(st);
    return st.live_permissive_value.load(std::memory_order_relaxed) ||
           st.live_delegate_fallback.load(std::memory_order_relaxed);
  }
  if (st.policy.companion_fd >= 0) {
    (void)query_live_capture_active();
  }
  return st.live_permissive_value.load(std::memory_order_relaxed) ||
         st.live_delegate_fallback.load(std::memory_order_relaxed);
}

bool query_live_bundle_transport_shm() {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) {
    (void)sync_from_live_shm(st);
  }
  return st.policy.bundle_shm != nullptr && st.live_bundle_shm.load(std::memory_order_relaxed);
}

bool is_javacrypto_plt_ready() {
  auto& st = rt();
  return st.javacrypto_verify_plt_hooked.load(std::memory_order_acquire) &&
         st.javacrypto_peer_certs_plt_hooked.load(std::memory_order_acquire);
}

void refresh_native_tls_plt_hooks() {
  auto& st = rt();
  if (st.policy.enable_native()) {
    apply_native_tls_plt_hooks();
  }
}

std::string get_runtime_ca_sha256() {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) (void)sync_from_live_shm(st);
  std::lock_guard<std::mutex> lock(st.verifier_mu);
  return st.ca_sha256;
}

std::string get_runtime_ca_subject_hash() {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) (void)sync_from_live_shm(st);
  std::lock_guard<std::mutex> lock(st.verifier_mu);
  return st.ca_subject_hash;
}

bool query_live_capture_active() {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) {
    return sync_from_live_shm(st);
  }
  int64_t now = steady_now_ms();
  int64_t last = st.live_cached_at_ms.load(std::memory_order_acquire);
  if (last != 0 && (now - last) < 3000) {
    return st.live_cached_value.load(std::memory_order_relaxed);
  }
  std::lock_guard<std::mutex> lock(st.ipc_mu);
  now = steady_now_ms();
  last = st.live_cached_at_ms.load(std::memory_order_acquire);
  if (last != 0 && (now - last) < 3000) {
    return st.live_cached_value.load(std::memory_order_relaxed);
  }
  return query_companion_live_locked(st, now);
}

bool query_live_permissive_active() {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) {
    (void)sync_from_live_shm(st);
    return st.live_permissive_value.load(std::memory_order_relaxed);
  }
  if (st.policy.companion_fd >= 0) {
    (void)query_live_capture_active();
    return st.live_permissive_value.load(std::memory_order_relaxed);
  }
  return st.policy.is_permissive() && query_live_capture_active();
}

bool verify_and_extract_shadow_bundle(const uint8_t* leaf_der,
                                      size_t leaf_len,
                                      std::string_view expected_sni,
                                      ShadowCertBundle* bundle_out,
                                      VerifyResult* result_out) {
  auto& st = rt();
  if (st.policy.live_shm != nullptr) {
    (void)sync_from_live_shm(st);
  }
  int64_t now = wall_now_sec();
  uint64_t ext_gen = 0;
  VerifyResult vr = VerifyResult::kInvalidInput;
  {
    std::lock_guard<std::mutex> lock(st.verifier_mu);
    vr = st.verifier.verify_leaf(leaf_der, leaf_len, expected_sni, now, bundle_out, &ext_gen);
  }

  // Hot-refresh session key over legacy socket when shared memory is unavailable.
  if (st.policy.live_shm == nullptr &&
      (vr == VerifyResult::kGenMismatch || (vr == VerifyResult::kKeyNotLoaded && ext_gen != 0))) {
    maybe_hot_refresh_session_key();
    std::lock_guard<std::mutex> lock(st.verifier_mu);
    vr = st.verifier.verify_leaf(leaf_der, leaf_len, expected_sni, now, bundle_out, &ext_gen);
  }

  // Phase 4: OID-free out-of-band BundleShm verification when leaf has no AxiomShadowExt.
  if (vr == VerifyResult::kMissingShadowExt && st.policy.bundle_shm != nullptr &&
      st.live_bundle_shm.load(std::memory_order_relaxed)) {
    uint8_t serial16[16] = {};
    uint64_t active_gen = 0;
    bool has_key = false;
    std::string ca_sub_hash;
    {
      std::lock_guard<std::mutex> lock(st.verifier_mu);
      has_key = st.verifier.has_key();
      active_gen = st.verifier.session_mac_gen();
      ca_sub_hash = st.ca_subject_hash;
    }
    if (has_key && active_gen > 0 &&
        ShadowVerifier::extract_canonical_serial(leaf_der, leaf_len, serial16)) {
      BundleShmEntry entry{};
      // Always perform a single zero-sleep memory scan (~1 us) first.
      bool found = find_bundle_shm_slot(st.policy.bundle_shm, active_gen, serial16, &entry);
      const bool is_local_ca_leaf =
          !ca_sub_hash.empty() &&
          ShadowVerifier::leaf_issuer_matches_subject_hash(leaf_der, leaf_len, ca_sub_hash);
      if (!found && is_local_ca_leaf) {
        // Only sleep/retry and report kBundleLookupMiss when the leaf's Issuer matches
        // our configured MITM CA, avoiding 15-30ms stalls and noisy misses on real
        // public CA certificates (passthrough or Layer-1-replayed chains).
        for (int attempt = 0; attempt < 3; ++attempt) {
          std::this_thread::sleep_for(std::chrono::milliseconds(5));
          if (find_bundle_shm_slot(st.policy.bundle_shm, active_gen, serial16, &entry)) {
            found = true;
            break;
          }
        }
      }
      if (found) {
        std::lock_guard<std::mutex> lock(st.verifier_mu);
        vr = st.verifier.verify_leaf_from_shm(
            leaf_der, leaf_len, expected_sni, now, entry.session_mac_gen, entry.flags,
            entry.leaf_serial, entry.hmac_tag, entry.payload, entry.payload_len, bundle_out);
      } else if (is_local_ca_leaf) {
        report_runtime_event(EventType::kBundleLookupMiss, kDetailBundleLookupMiss);
      }
    }
  }

  if (result_out != nullptr) *result_out = vr;
  return vr == VerifyResult::kVerified;
}

void cache_shadow_bundle_for_ssl(const void* ssl, ShadowCertBundle bundle) {
  if (ssl == nullptr) return;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.bundle_mu);
  auto it = st.ssl_bundles.find(ssl);
  if (it != st.ssl_bundles.end()) {
    // Async verification re-enters the verify callback with the same leaf. Keep the
    // existing native views (and any pointers already handed to callers) intact in that
    // common case; only retire them when the replayed chain actually changes.
    if (it->second.bundle.upstream_certs != bundle.upstream_certs) {
      retire_cached_native_stacks(it->second);
    }
    it->second.bundle = std::move(bundle);
    return;
  }
  while (st.ssl_bundles.size() >= kMaxTrackedPointers && !st.ssl_bundle_lru.empty()) {
    const void* victim = st.ssl_bundle_lru.front();
    st.ssl_bundle_lru.pop_front();
    auto vit = st.ssl_bundles.find(victim);
    if (vit != st.ssl_bundles.end()) {
      free_cached_native_stacks(vit->second);
      st.ssl_bundles.erase(vit);
    }
  }
  CachedSslShadow entry;
  entry.bundle = std::move(bundle);
  st.ssl_bundles.emplace(ssl, std::move(entry));
  st.ssl_bundle_lru.push_back(ssl);
}

bool lookup_shadow_bundle_for_ssl(const void* ssl, ShadowCertBundle* out) {
  if (ssl == nullptr || out == nullptr) return false;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.bundle_mu);
  auto it = st.ssl_bundles.find(ssl);
  if (it == st.ssl_bundles.end()) return false;
  *out = it->second.bundle;
  return true;
}

void erase_shadow_bundle_for_ssl(const void* ssl) {
  if (ssl == nullptr) return;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.bundle_mu);
  auto it = st.ssl_bundles.find(ssl);
  if (it != st.ssl_bundles.end()) {
    free_cached_native_stacks(it->second);
    st.ssl_bundles.erase(it);
    if (st.ssl_bundle_lru.size() > kMaxTrackedPointers * 2) {
      std::deque<const void*> compacted;
      for (const void* p : st.ssl_bundle_lru) {
        if (st.ssl_bundles.find(p) != st.ssl_bundles.end()) compacted.push_back(p);
      }
      st.ssl_bundle_lru = std::move(compacted);
    }
  }
}

void report_runtime_event(EventType type, uint32_t detail_code) {
  auto& st = rt();
  if (st.policy.telem_shm != nullptr) {
    record_telemetry_event(st.policy.telem_shm, type);
    return;
  }
  size_t idx = static_cast<size_t>(type);
  if (idx == 0 || idx >= st.pending_events.size()) return;

  bool need_spawn = false;
  {
    std::lock_guard<std::mutex> lock(st.event_mu);
    st.pending_events[idx] += 1;
    st.last_detail_code = detail_code;
    if (!st.event_flush_scheduled.exchange(true, std::memory_order_acq_rel)) {
      need_spawn = true;
    }
  }

  if (need_spawn) {
    std::thread([]() {
      int64_t now = steady_now_ms();
      int64_t last = 0;
      {
        std::lock_guard<std::mutex> lock(rt().event_mu);
        last = rt().last_event_flush_ms;
      }
      int64_t wait_ms = (last == 0) ? 150 : std::max<int64_t>(0, 2000 - (now - last));
      if (wait_ms > 0) {
        std::this_thread::sleep_for(std::chrono::milliseconds(wait_ms));
      }
      flush_events_now();
    }).detach();
  }
}

int evaluate_leaf_der_for_java(const uint8_t* leaf_der,
                               size_t leaf_len,
                               std::string_view expected_sni) {
  VerifyResult vr = VerifyResult::kInvalidInput;
  if (evaluate_leaf_policy(leaf_der, leaf_len, expected_sni, nullptr, &vr)) {
    return 1;
  }
  if (is_reject_telemetry_reason(vr)) {
    if (vr == VerifyResult::kMissingShadowExt) {
      std::string ca_sub_hash = get_runtime_ca_subject_hash();
      if (!ca_sub_hash.empty() &&
          !ShadowVerifier::leaf_issuer_matches_subject_hash(leaf_der, leaf_len, ca_sub_hash)) {
        return 0;
      }
    }
    report_runtime_event(EventType::kCaMismatchReject, static_cast<uint32_t>(vr));
    return -1;
  }
  return 0;
}

InitOutcome install_native_hooks(RuntimePolicy policy) {
  InitOutcome out;
  out.java_status = LayerStatus::kDisabled;
  auto& st = rt();
  st.policy = std::move(policy);
  st.live_cached_value.store(st.policy.initial_capture_active(), std::memory_order_relaxed);
  st.live_permissive_value.store(
      st.policy.is_permissive() && st.policy.initial_capture_active(), std::memory_order_relaxed);
  st.live_delegate_fallback.store(st.policy.initial_replay_delegate_fallback(),
                                  std::memory_order_relaxed);
  st.live_bundle_shm.store(
      st.policy.bundle_shm != nullptr && st.policy.initial_bundle_transport_shm(),
      std::memory_order_relaxed);
  st.live_cached_at_ms.store(steady_now_ms(), std::memory_order_release);
  st.last_shm_seq.store(0, std::memory_order_release);

  {
    std::lock_guard<std::mutex> vlock(st.verifier_mu);
    if (st.policy.has_mac_key) {
      st.verifier.set_session_key(st.policy.session_mac_gen, st.policy.session_mac_key.data());
      st.verifier_has_key.store(true, std::memory_order_release);
    } else {
      st.verifier.clear_session_key();
      st.verifier_has_key.store(false, std::memory_order_release);
    }
    st.ca_sha256 = st.policy.ca_sha256;
    st.ca_subject_hash = st.policy.ca_subject_hash;
  }

  if (st.policy.live_shm != nullptr) {
    (void)sync_from_live_shm(st);
    LOGI("Started %s (pid=%d) with shared-memory live sync",
         st.policy.package_name.c_str(), st.policy.pid);
  } else if (st.policy.companion_fd < 0) {
    st.companion_disconnected.store(true, std::memory_order_release);
    LOGW("Started %s (pid=%d) without companion IPC socket; live sync and static TLS degraded",
         st.policy.package_name.c_str(), st.policy.pid);
  }

  if (st.policy.enable_native()) {
    apply_native_tls_plt_hooks();
    out.native_status = LayerStatus::kOk;
    LOGI("Installed Layer 1 Native PLT hooks (Groups A/B/C)");
  } else {
    out.native_status = LayerStatus::kDisabled;
  }

  if (st.policy.enable_java()) {
    scan_and_hook_dynamic_conscrypt_jni();
  }

  if (st.policy.enable_static_tls()) {
#if defined(__aarch64__) || defined(__x86_64__)
    int hooked = scan_and_hook_static_boringssl();
    out.static_tls_status = (hooked > 0) ? LayerStatus::kOk : LayerStatus::kPending;
#else
    out.static_tls_status = LayerStatus::kDegraded;
#endif
  } else {
    out.static_tls_status = LayerStatus::kDisabled;
  }

  if (st.policy.enable_native() || st.policy.enable_static_tls() || st.policy.enable_java()) {
    install_dl_monitor(&on_dlopen_new_library, &on_dlclose_library);
  }

  out.stage = "ok";
  return out;
}

void send_init_report(const InitOutcome& outcome) {
  auto& st = rt();
  if (st.policy.telem_shm != nullptr) {
    record_telemetry_init(st.policy.telem_shm, st.policy.generation, outcome.native_status,
                          outcome.java_status, outcome.static_tls_status, outcome.error_code);
    return;
  }
  ReportInitReq req{};
  req.pid = st.policy.pid;
  req.generation = st.policy.generation;
  req.native_status = static_cast<uint32_t>(outcome.native_status);
  req.java_status = static_cast<uint32_t>(outcome.java_status);
  req.static_tls_status = static_cast<uint32_t>(outcome.static_tls_status);
  req.error_code = outcome.error_code;
  copy_cstr(req.package_name, sizeof(req.package_name), st.policy.package_name.c_str());
  copy_cstr(req.stage, sizeof(req.stage), outcome.stage.c_str());

  std::lock_guard<std::mutex> lock(st.ipc_mu);
  if (st.policy.companion_fd < 0) return;
  if (!send_ipc_frame(st.policy.companion_fd, IpcOp::kReportInit, &req, sizeof(req))) {
    close_companion_locked(st);
  }
}

}  // namespace axiom
