#include "native_hooks.h"

#include <android/log.h>
#include <array>
#include <atomic>
#include <chrono>
#include <cstring>
#include <ctime>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#include "bytehook.h"
#include "ca_verifier.h"
#include "flutter_scanner.h"
#include "ipc_io.h"
#include "protocol.h"
#include "xdl.h"

#if defined(__aarch64__) || defined(__arm__)
#include "shadowhook.h"
#endif

#define LOG_TAG "AxiomNativeHooks"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace axiom {

namespace {

constexpr int kSslVerifyOk = 0;         // BoringSSL enum ssl_verify_result_t::ssl_verify_ok
constexpr long kX509VOk = 0;            // X509_V_OK
constexpr int kTlsExtHostName = 0;      // TLSEXT_NAMETYPE_host_name
constexpr size_t kMaxTlsLibSlots = 16;
constexpr size_t kMaxTrackedPointers = 512;

using BoringCustomVerifyCb = int (*)(void* ssl, uint8_t* out_alert);
using OpenSslVerifyCb = int (*)(int preverify_ok, void* x509_store_ctx);

using FnSslGetSslCtx = void* (*)(const void* ssl);
using FnSslGet0PeerCerts = const void* (*)(const void* ssl);
using FnSkNum = size_t (*)(const void* sk);
using FnSkValue = void* (*)(const void* sk, size_t idx);
using FnCryptoBufferData = const uint8_t* (*)(const void* buf);
using FnCryptoBufferLen = size_t (*)(const void* buf);
using FnSslGetPeerCertChain = void* (*)(const void* ssl);
using FnSslGetPeerCert = void* (*)(const void* ssl);
using FnI2dX509 = int (*)(void* x509, uint8_t** out);
using FnX509Free = void (*)(void* x509);
using FnSslGetServerName = const char* (*)(const void* ssl, int type);
using FnX509StoreCtxGet0Cert = void* (*)(void* ctx);
using FnX509StoreCtxSetError = void (*)(void* ctx, int err);
using FnX509StoreCtxGetExData = void* (*)(void* ctx, int idx);
using FnSslGetExDataIdx = int (*)(void);

struct TlsLibSyms {
  uintptr_t fbase = 0;
  FnSslGetSslCtx ssl_get_ssl_ctx = nullptr;
  FnSslGet0PeerCerts ssl_get0_peer_certs = nullptr;
  FnSkNum sk_num = nullptr;
  FnSkValue sk_value = nullptr;
  FnCryptoBufferData crypto_buffer_data = nullptr;
  FnCryptoBufferLen crypto_buffer_len = nullptr;
  FnSslGetPeerCertChain ssl_get_peer_cert_chain = nullptr;
  FnSslGetPeerCert ssl_get_peer_cert = nullptr;
  FnI2dX509 i2d_x509 = nullptr;
  FnX509Free x509_free = nullptr;
  FnSslGetServerName ssl_get_servername = nullptr;
  FnX509StoreCtxGet0Cert x509_store_ctx_get0_cert = nullptr;
  FnX509StoreCtxSetError x509_store_ctx_set_error = nullptr;
  FnX509StoreCtxGetExData x509_store_ctx_get_ex_data = nullptr;
  FnSslGetExDataIdx ssl_get_ex_data_idx = nullptr;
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
  CaVerifier verifier;

  // Companion IPC mutex & live query cache (3s TTL)
  std::mutex ipc_mu;
  std::atomic<bool> live_cached_value{false};
  std::atomic<int64_t> live_cached_at_ms{0};

  // Throttled event batching (flushed at most every 2s per process)
  std::mutex event_mu;
  std::array<uint32_t, 7> pending_events{};  // indexed by EventType (1..6)
  uint32_t last_detail_code = 0;
  std::atomic<bool> event_flush_scheduled{false};
  int64_t last_event_flush_ms = 0;

  // ShadowHook shared one-time init guard (Flutter + Phase 2 LSPlant on ARM)
  std::mutex sh_init_mu;
  bool sh_init_attempted = false;
  bool sh_init_ok = false;

  // Per-library resolved TLS symbols & callback registries
  std::mutex tls_mu;
  std::array<TlsLibSyms, kMaxTlsLibSlots> lib_slots{};
  size_t lib_slot_count = 0;
  std::unordered_map<const void*, BoringCustomVerifyCb> ctx_custom_cbs;
  std::unordered_map<const void*, BoringCustomVerifyCb> ssl_custom_cbs;
  std::unordered_map<const void*, OpenSslVerifyCb> ctx_verify_cbs;
  std::unordered_map<const void*, OpenSslVerifyCb> ssl_verify_cbs;
  std::unordered_map<const void*, size_t> ssl_to_slot;
  std::unordered_map<const void*, size_t> ctx_to_slot;
  VerifiedSslRing verified_ssls;
};

RuntimeState& rt() {
  static RuntimeState* instance = new RuntimeState();
  return *instance;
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
  }
}

void flush_events_now() {
  auto& st = rt();
  std::array<uint32_t, 7> batch{};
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
  // Look for a companion libcrypto.so (in same dir or system) when libssl and libcrypto are split.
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
  syms.i2d_x509 = reinterpret_cast<FnI2dX509>(
      resolve_sym_with_fallback(h_primary, h_crypto, "i2d_X509"));
  syms.x509_free = reinterpret_cast<FnX509Free>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_free"));
  syms.ssl_get_servername = reinterpret_cast<FnSslGetServerName>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_servername"));
  syms.x509_store_ctx_get0_cert = reinterpret_cast<FnX509StoreCtxGet0Cert>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get0_cert"));
  syms.x509_store_ctx_set_error = reinterpret_cast<FnX509StoreCtxSetError>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_set_error"));
  syms.x509_store_ctx_get_ex_data = reinterpret_cast<FnX509StoreCtxGetExData>(
      resolve_sym_with_fallback(h_primary, h_crypto, "X509_STORE_CTX_get_ex_data"));
  syms.ssl_get_ex_data_idx = reinterpret_cast<FnSslGetExDataIdx>(
      resolve_sym_with_fallback(h_primary, h_crypto, "SSL_get_ex_data_X509_STORE_CTX_idx"));

  if (h_primary != nullptr) xdl_close(h_primary);
  if (h_crypto != nullptr) xdl_close(h_crypto);

  std::lock_guard<std::mutex> lock(st.tls_mu);
  for (size_t i = 0; i < st.lib_slot_count; ++i) {
    if (st.lib_slots[i].fbase == fbase) return i;
  }
  if (st.lib_slot_count >= kMaxTlsLibSlots) return kMaxTlsLibSlots;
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
  int written = syms.i2d_x509(x509, &ptr);
  return written == len;
}

bool extract_leaf_der_from_ssl(const TlsLibSyms& syms, void* ssl, std::vector<uint8_t>* out) {
  out->clear();
  if (ssl == nullptr) return false;

  // Path 1: BoringSSL CRYPTO_BUFFER stack (preferred on Android Conscrypt / BoringSSL / Cronet).
  if (syms.ssl_get0_peer_certs != nullptr && syms.sk_num != nullptr &&
      syms.sk_value != nullptr && syms.crypto_buffer_data != nullptr &&
      syms.crypto_buffer_len != nullptr) {
    const void* stack = syms.ssl_get0_peer_certs(ssl);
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

  // Path 2: OpenSSL peer cert chain (borrowed STACK_OF(X509)*).
  if (syms.ssl_get_peer_cert_chain != nullptr && syms.sk_num != nullptr &&
      syms.sk_value != nullptr && syms.i2d_x509 != nullptr) {
    void* chain = syms.ssl_get_peer_cert_chain(ssl);
    if (chain != nullptr && syms.sk_num(chain) > 0) {
      void* leaf_x509 = syms.sk_value(chain, 0);
      if (extract_leaf_der_from_x509(syms, leaf_x509, out)) return true;
    }
  }

  // Path 3: Single peer X509 (ref-counted; free via X509_free).
  if (syms.ssl_get_peer_cert != nullptr && syms.x509_free != nullptr) {
    void* leaf_x509 = syms.ssl_get_peer_cert(ssl);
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
                          VerifyResult* result_out) {
  auto& st = rt();
  VerifyResult vr = VerifyResult::kCaNotLoaded;
  if (st.verifier.loaded() && leaf_der != nullptr && leaf_len > 0) {
    vr = st.verifier.verify_axiom_leaf(leaf_der, leaf_len, expected_sni, wall_now_sec());
  }
  if (result_out != nullptr) *result_out = vr;
  if (vr == VerifyResult::kVerifiedAxiomCa) {
    return true;
  }
  if (st.policy.is_permissive() && query_live_capture_active()) {
    return true;
  }
  return false;
}

template <size_t Slot>
int custom_verify_trampoline(void* ssl, uint8_t* out_alert) {
  auto& st = rt();
  TlsLibSyms syms{};
  BoringCustomVerifyCb orig_cb = nullptr;
  {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    syms = st.lib_slots[Slot];
    auto it = st.ssl_custom_cbs.find(ssl);
    if (it != st.ssl_custom_cbs.end()) {
      orig_cb = it->second;
    }
  }
  if (orig_cb == nullptr && syms.ssl_get_ssl_ctx != nullptr) {
    void* ctx = syms.ssl_get_ssl_ctx(ssl);
    if (ctx != nullptr) {
      std::lock_guard<std::mutex> lock(st.tls_mu);
      auto it = st.ctx_custom_cbs.find(ctx);
      if (it != st.ctx_custom_cbs.end()) orig_cb = it->second;
    }
  }

  std::vector<uint8_t> leaf_der;
  bool has_leaf = extract_leaf_der_from_ssl(syms, ssl, &leaf_der);
  const char* sni_cstr =
      (syms.ssl_get_servername != nullptr) ? syms.ssl_get_servername(ssl, kTlsExtHostName) : nullptr;
  std::string_view expected_sni = (sni_cstr != nullptr) ? std::string_view(sni_cstr) : std::string_view{};

  VerifyResult vr = VerifyResult::kInvalidInput;
  if (evaluate_leaf_policy(has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni, &vr)) {
    st.verified_ssls.mark(ssl);
    report_runtime_event(EventType::kNativeBypass);
    return kSslVerifyOk;
  }

  int orig_ret = (orig_cb != nullptr) ? orig_cb(ssl, out_alert) : 1;
  if (orig_ret != kSslVerifyOk &&
      (vr == VerifyResult::kBadSignature || vr == VerifyResult::kSanMismatch ||
       vr == VerifyResult::kExpired || vr == VerifyResult::kIssuerMismatch)) {
    report_runtime_event(EventType::kCaMismatchReject, static_cast<uint32_t>(vr));
  }
  return orig_ret;
}

BoringCustomVerifyCb get_custom_verify_trampoline(size_t slot) {
  static constexpr std::array<BoringCustomVerifyCb, kMaxTlsLibSlots> kTable = {
      &custom_verify_trampoline<0>,  &custom_verify_trampoline<1>,
      &custom_verify_trampoline<2>,  &custom_verify_trampoline<3>,
      &custom_verify_trampoline<4>,  &custom_verify_trampoline<5>,
      &custom_verify_trampoline<6>,  &custom_verify_trampoline<7>,
      &custom_verify_trampoline<8>,  &custom_verify_trampoline<9>,
      &custom_verify_trampoline<10>, &custom_verify_trampoline<11>,
      &custom_verify_trampoline<12>, &custom_verify_trampoline<13>,
      &custom_verify_trampoline<14>, &custom_verify_trampoline<15>,
  };
  return (slot < kMaxTlsLibSlots) ? kTable[slot] : nullptr;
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
  if (syms.x509_store_ctx_get_ex_data != nullptr && syms.ssl_get_ex_data_idx != nullptr) {
    int idx = syms.ssl_get_ex_data_idx();
    if (idx >= 0) ssl = syms.x509_store_ctx_get_ex_data(store_ctx, idx);
  }
  if (ssl != nullptr) {
    std::lock_guard<std::mutex> lock(st.tls_mu);
    auto it = st.ssl_verify_cbs.find(ssl);
    if (it != st.ssl_verify_cbs.end()) orig_cb = it->second;
    if (orig_cb == nullptr && syms.ssl_get_ssl_ctx != nullptr) {
      void* ctx = syms.ssl_get_ssl_ctx(ssl);
      auto cit = st.ctx_verify_cbs.find(ctx);
      if (cit != st.ctx_verify_cbs.end()) orig_cb = cit->second;
    }
  }

  if (preverify_ok == 0 && store_ctx != nullptr && syms.x509_store_ctx_get0_cert != nullptr) {
    void* leaf_x509 = syms.x509_store_ctx_get0_cert(store_ctx);
    std::vector<uint8_t> leaf_der;
    bool has_leaf = extract_leaf_der_from_x509(syms, leaf_x509, &leaf_der);
    const char* sni_cstr =
        (ssl != nullptr && syms.ssl_get_servername != nullptr)
            ? syms.ssl_get_servername(ssl, kTlsExtHostName)
            : nullptr;
    std::string_view expected_sni = (sni_cstr != nullptr) ? std::string_view(sni_cstr) : std::string_view{};
    VerifyResult vr = VerifyResult::kInvalidInput;
    if (evaluate_leaf_policy(has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni, &vr)) {
      if (syms.x509_store_ctx_set_error != nullptr) {
        syms.x509_store_ctx_set_error(store_ctx, static_cast<int>(kX509VOk));
      }
      if (ssl != nullptr) st.verified_ssls.mark(ssl);
      report_runtime_event(EventType::kNativeBypass);
      return 1;
    }
  }
  return (orig_cb != nullptr) ? orig_cb(preverify_ok, store_ctx) : preverify_ok;
}

OpenSslVerifyCb get_openssl_verify_trampoline(size_t slot) {
  static constexpr std::array<OpenSslVerifyCb, kMaxTlsLibSlots> kTable = {
      &openssl_verify_cb_trampoline<0>,  &openssl_verify_cb_trampoline<1>,
      &openssl_verify_cb_trampoline<2>,  &openssl_verify_cb_trampoline<3>,
      &openssl_verify_cb_trampoline<4>,  &openssl_verify_cb_trampoline<5>,
      &openssl_verify_cb_trampoline<6>,  &openssl_verify_cb_trampoline<7>,
      &openssl_verify_cb_trampoline<8>,  &openssl_verify_cb_trampoline<9>,
      &openssl_verify_cb_trampoline<10>, &openssl_verify_cb_trampoline<11>,
      &openssl_verify_cb_trampoline<12>, &openssl_verify_cb_trampoline<13>,
      &openssl_verify_cb_trampoline<14>, &openssl_verify_cb_trampoline<15>,
  };
  return (slot < kMaxTlsLibSlots) ? kTable[slot] : nullptr;
}

template <typename Map>
void bound_map_size(Map& map) {
  if (map.size() >= kMaxTrackedPointers) {
    map.erase(map.begin());
  }
}

// --- ByteHook PLT proxy functions ---

void proxy_SSL_CTX_set_custom_verify(void* ctx, int mode, BoringCustomVerifyCb cb) {
  BYTEHOOK_STACK_SCOPE();
  void* prev = bytehook_get_prev_func(reinterpret_cast<void*>(&proxy_SSL_CTX_set_custom_verify));
  if (ctx != nullptr && cb != nullptr) {
    size_t slot = get_or_register_tls_slot(prev);
    BoringCustomVerifyCb wrap = get_custom_verify_trampoline(slot);
    if (wrap != nullptr) {
      auto& st = rt();
      std::lock_guard<std::mutex> lock(st.tls_mu);
      bound_map_size(st.ctx_custom_cbs);
      st.ctx_custom_cbs[ctx] = cb;
      st.ctx_to_slot[ctx] = slot;
      BYTEHOOK_CALL_PREV(proxy_SSL_CTX_set_custom_verify, ctx, mode, wrap);
      return;
    }
  }
  BYTEHOOK_CALL_PREV(proxy_SSL_CTX_set_custom_verify, ctx, mode, cb);
}

void proxy_SSL_set_custom_verify(void* ssl, int mode, BoringCustomVerifyCb cb) {
  BYTEHOOK_STACK_SCOPE();
  void* prev = bytehook_get_prev_func(reinterpret_cast<void*>(&proxy_SSL_set_custom_verify));
  if (ssl != nullptr && cb != nullptr) {
    size_t slot = get_or_register_tls_slot(prev);
    BoringCustomVerifyCb wrap = get_custom_verify_trampoline(slot);
    if (wrap != nullptr) {
      auto& st = rt();
      std::lock_guard<std::mutex> lock(st.tls_mu);
      bound_map_size(st.ssl_custom_cbs);
      st.ssl_custom_cbs[ssl] = cb;
      st.ssl_to_slot[ssl] = slot;
      BYTEHOOK_CALL_PREV(proxy_SSL_set_custom_verify, ssl, mode, wrap);
      return;
    }
  }
  BYTEHOOK_CALL_PREV(proxy_SSL_set_custom_verify, ssl, mode, cb);
}

void proxy_SSL_CTX_set_verify(void* ctx, int mode, OpenSslVerifyCb cb) {
  BYTEHOOK_STACK_SCOPE();
  void* prev = bytehook_get_prev_func(reinterpret_cast<void*>(&proxy_SSL_CTX_set_verify));
  if (ctx != nullptr && cb != nullptr) {
    size_t slot = get_or_register_tls_slot(prev);
    OpenSslVerifyCb wrap = get_openssl_verify_trampoline(slot);
    if (wrap != nullptr) {
      auto& st = rt();
      std::lock_guard<std::mutex> lock(st.tls_mu);
      bound_map_size(st.ctx_verify_cbs);
      st.ctx_verify_cbs[ctx] = cb;
      BYTEHOOK_CALL_PREV(proxy_SSL_CTX_set_verify, ctx, mode, wrap);
      return;
    }
  }
  BYTEHOOK_CALL_PREV(proxy_SSL_CTX_set_verify, ctx, mode, cb);
}

void proxy_SSL_set_verify(void* ssl, int mode, OpenSslVerifyCb cb) {
  BYTEHOOK_STACK_SCOPE();
  void* prev = bytehook_get_prev_func(reinterpret_cast<void*>(&proxy_SSL_set_verify));
  if (ssl != nullptr && cb != nullptr) {
    size_t slot = get_or_register_tls_slot(prev);
    OpenSslVerifyCb wrap = get_openssl_verify_trampoline(slot);
    if (wrap != nullptr) {
      auto& st = rt();
      std::lock_guard<std::mutex> lock(st.tls_mu);
      bound_map_size(st.ssl_verify_cbs);
      st.ssl_verify_cbs[ssl] = cb;
      BYTEHOOK_CALL_PREV(proxy_SSL_set_verify, ssl, mode, wrap);
      return;
    }
  }
  BYTEHOOK_CALL_PREV(proxy_SSL_set_verify, ssl, mode, cb);
}

int proxy_X509_verify_cert(void* store_ctx) {
  BYTEHOOK_STACK_SCOPE();
  void* prev = bytehook_get_prev_func(reinterpret_cast<void*>(&proxy_X509_verify_cert));
  size_t slot = get_or_register_tls_slot(prev);
  if (store_ctx != nullptr && slot < kMaxTlsLibSlots) {
    TlsLibSyms syms{};
    {
      std::lock_guard<std::mutex> lock(rt().tls_mu);
      syms = rt().lib_slots[slot];
    }
    if (syms.x509_store_ctx_get0_cert != nullptr) {
      void* leaf_x509 = syms.x509_store_ctx_get0_cert(store_ctx);
      std::vector<uint8_t> leaf_der;
      bool has_leaf = extract_leaf_der_from_x509(syms, leaf_x509, &leaf_der);
      void* ssl = nullptr;
      if (syms.x509_store_ctx_get_ex_data != nullptr && syms.ssl_get_ex_data_idx != nullptr) {
        int idx = syms.ssl_get_ex_data_idx();
        if (idx >= 0) ssl = syms.x509_store_ctx_get_ex_data(store_ctx, idx);
      }
      const char* sni_cstr =
          (ssl != nullptr && syms.ssl_get_servername != nullptr)
              ? syms.ssl_get_servername(ssl, kTlsExtHostName)
              : nullptr;
      std::string_view expected_sni =
          (sni_cstr != nullptr) ? std::string_view(sni_cstr) : std::string_view{};
      VerifyResult vr = VerifyResult::kInvalidInput;
      if (evaluate_leaf_policy(has_leaf ? leaf_der.data() : nullptr, leaf_der.size(), expected_sni, &vr)) {
        if (syms.x509_store_ctx_set_error != nullptr) {
          syms.x509_store_ctx_set_error(store_ctx, static_cast<int>(kX509VOk));
        }
        if (ssl != nullptr) rt().verified_ssls.mark(ssl);
        report_runtime_event(EventType::kNativeBypass);
        return 1;
      }
    }
  }
  return BYTEHOOK_CALL_PREV(proxy_X509_verify_cert, store_ctx);
}

long proxy_SSL_get_verify_result(const void* ssl) {
  BYTEHOOK_STACK_SCOPE();
  if (ssl != nullptr && rt().verified_ssls.contains(ssl)) {
    return kX509VOk;
  }
  return BYTEHOOK_CALL_PREV(proxy_SSL_get_verify_result, ssl);
}

void proxy_SSL_free(void* ssl) {
  BYTEHOOK_STACK_SCOPE();
  if (ssl != nullptr) {
    auto& st = rt();
    st.verified_ssls.erase(ssl);
    std::lock_guard<std::mutex> lock(st.tls_mu);
    st.ssl_custom_cbs.erase(ssl);
    st.ssl_verify_cbs.erase(ssl);
    st.ssl_to_slot.erase(ssl);
  }
  BYTEHOOK_CALL_PREV(proxy_SSL_free, ssl);
}

void proxy_SSL_CTX_free(void* ctx) {
  BYTEHOOK_STACK_SCOPE();
  if (ctx != nullptr) {
    auto& st = rt();
    std::lock_guard<std::mutex> lock(st.tls_mu);
    st.ctx_custom_cbs.erase(ctx);
    st.ctx_verify_cbs.erase(ctx);
    st.ctx_to_slot.erase(ctx);
  }
  BYTEHOOK_CALL_PREV(proxy_SSL_CTX_free, ctx);
}

#if defined(__aarch64__) || defined(__arm__)
void on_post_dlopen(const char* filename, int result, void* /*data*/) {
  if (result != 0 || filename == nullptr) return;
  if (!rt().policy.enable_flutter()) return;
  if (std::strstr(filename, "libflutter.so") != nullptr) {
    try_hook_flutter_if_loaded();
  }
}
#endif

}  // namespace

bool query_live_capture_active() {
  auto& st = rt();
  int64_t now = steady_now_ms();
  int64_t last = st.live_cached_at_ms.load(std::memory_order_acquire);
  if (last != 0 && (now - last) < 3000) {
    return st.live_cached_value.load(std::memory_order_relaxed);
  }

  std::lock_guard<std::mutex> lock(st.ipc_mu);
  // Re-check cache after acquiring lock.
  now = steady_now_ms();
  last = st.live_cached_at_ms.load(std::memory_order_acquire);
  if (last != 0 && (now - last) < 3000) {
    return st.live_cached_value.load(std::memory_order_relaxed);
  }

  if (st.policy.companion_fd < 0) {
    st.live_cached_value.store(false, std::memory_order_relaxed);
    st.live_cached_at_ms.store(now, std::memory_order_release);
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
    st.live_cached_at_ms.store(now, std::memory_order_release);
    return false;
  }

  QueryLiveResp resp{};
  std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
  bool active = (resp.enabled != 0 && resp.capture_active != 0);
  st.live_cached_value.store(active, std::memory_order_relaxed);
  st.live_cached_at_ms.store(now, std::memory_order_release);
  return active;
}

void report_runtime_event(EventType type, uint32_t detail_code) {
  auto& st = rt();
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

InitOutcome install_native_hooks(RuntimePolicy policy) {
  InitOutcome out;
  out.java_status = LayerStatus::kDisabled;
  auto& st = rt();
  st.policy = std::move(policy);
  st.live_cached_value.store(st.policy.initial_capture_active(), std::memory_order_relaxed);
  st.live_cached_at_ms.store(steady_now_ms(), std::memory_order_release);

  if (!st.policy.ca_der.empty()) {
    if (!st.verifier.load_ca(st.policy.ca_der.data(), st.policy.ca_der.size())) {
      LOGW("Failed to parse DebugCa DER in target process");
      if (!st.policy.is_permissive()) {
        out.native_status = LayerStatus::kFailed;
        out.error_code = 1001;
        out.stage = "ca_load";
        return out;
      }
    }
  }

  if (st.policy.enable_native() || st.policy.enable_flutter()) {
    int bh_rc = bytehook_init(BYTEHOOK_MODE_AUTOMATIC, false);
    if (bh_rc != BYTEHOOK_STATUS_CODE_OK) {
      LOGW("bytehook_init failed: %d", bh_rc);
      out.native_status = LayerStatus::kFailed;
      out.error_code = static_cast<uint32_t>(bh_rc);
      out.stage = "bytehook_init";
      return out;
    }
  }

  if (st.policy.enable_native()) {
    bytehook_hook_all(nullptr, "SSL_CTX_set_custom_verify",
                      reinterpret_cast<void*>(&proxy_SSL_CTX_set_custom_verify), nullptr, nullptr);
    bytehook_hook_all(nullptr, "SSL_set_custom_verify",
                      reinterpret_cast<void*>(&proxy_SSL_set_custom_verify), nullptr, nullptr);
    bytehook_hook_all(nullptr, "SSL_CTX_set_verify",
                      reinterpret_cast<void*>(&proxy_SSL_CTX_set_verify), nullptr, nullptr);
    bytehook_hook_all(nullptr, "SSL_set_verify",
                      reinterpret_cast<void*>(&proxy_SSL_set_verify), nullptr, nullptr);
    bytehook_hook_all(nullptr, "X509_verify_cert",
                      reinterpret_cast<void*>(&proxy_X509_verify_cert), nullptr, nullptr);
    bytehook_hook_all(nullptr, "SSL_get_verify_result",
                      reinterpret_cast<void*>(&proxy_SSL_get_verify_result), nullptr, nullptr);
    bytehook_hook_all(nullptr, "SSL_free",
                      reinterpret_cast<void*>(&proxy_SSL_free), nullptr, nullptr);
    bytehook_hook_all(nullptr, "SSL_CTX_free",
                      reinterpret_cast<void*>(&proxy_SSL_CTX_free), nullptr, nullptr);
    out.native_status = LayerStatus::kOk;
    LOGI("Installed Phase 1 BoringSSL/OpenSSL PLT hooks");
  } else {
    out.native_status = LayerStatus::kDisabled;
  }

  if (st.policy.enable_flutter()) {
#if defined(__aarch64__) || defined(__arm__)
    if (!ensure_shadowhook_initialized()) {
      out.flutter_status = LayerStatus::kDegraded;
    } else {
      int fl = try_hook_flutter_if_loaded();
      if (fl > 0) {
        out.flutter_status = LayerStatus::kOk;
      } else if (fl == 0) {
        bytehook_add_dlopen_callback(nullptr, &on_post_dlopen, nullptr);
        out.flutter_status = LayerStatus::kPending;
      } else {
        out.flutter_status = LayerStatus::kDegraded;
      }
    }
#else
    out.flutter_status = LayerStatus::kDegraded;
#endif
  } else {
    out.flutter_status = LayerStatus::kDisabled;
  }

  out.stage = "ok";
  return out;
}

bool ensure_shadowhook_initialized() {
#if defined(__aarch64__) || defined(__arm__)
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.sh_init_mu);
  if (st.sh_init_attempted) return st.sh_init_ok;
  st.sh_init_attempted = true;
  int sh_rc = shadowhook_init(SHADOWHOOK_MODE_UNIQUE, false);
  if (sh_rc != SHADOWHOOK_ERRNO_OK) {
    LOGW("shadowhook_init failed (%d: %s)", sh_rc, shadowhook_to_errmsg(sh_rc));
    st.sh_init_ok = false;
  } else {
    st.sh_init_ok = true;
  }
  return st.sh_init_ok;
#else
  return false;
#endif
}

int evaluate_leaf_der_for_java(const uint8_t* leaf_der,
                               size_t leaf_len,
                               std::string_view expected_sni) {
  VerifyResult vr = VerifyResult::kInvalidInput;
  if (evaluate_leaf_policy(leaf_der, leaf_len, expected_sni, &vr)) {
    return 1;
  }
  if (vr == VerifyResult::kBadSignature || vr == VerifyResult::kSanMismatch ||
      vr == VerifyResult::kExpired || vr == VerifyResult::kIssuerMismatch) {
    report_runtime_event(EventType::kCaMismatchReject, static_cast<uint32_t>(vr));
    return -1;
  }
  return 0;
}

bool query_dex_cache_from_companion(const std::string& pkg,
                                    int64_t version_code,
                                    int64_t apk_mtime,
                                    bool* found_out,
                                    std::string* wire_out) {
  *found_out = false;
  wire_out->clear();
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.ipc_mu);
  if (st.policy.companion_fd < 0) return false;

  QueryDexCacheReq req{};
  req.version_code = version_code;
  req.apk_mtime = apk_mtime;
  copy_cstr(req.package_name, sizeof(req.package_name), pkg.c_str());

  AxiomIpcHeader hdr{};
  std::vector<uint8_t> resp_bytes;
  bool ok = send_ipc_frame(st.policy.companion_fd, IpcOp::kQueryDexCache, &req, sizeof(req)) &&
            recv_ipc_frame(st.policy.companion_fd, &hdr, &resp_bytes) &&
            static_cast<IpcOp>(hdr.op) == IpcOp::kQueryDexCache &&
            resp_bytes.size() >= sizeof(QueryDexCacheRespHeader);
  if (!ok) {
    close_companion_locked(st);
    return false;
  }
  QueryDexCacheRespHeader resp{};
  std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
  if (resp.wire_len > kMaxDexCacheWireSize ||
      resp_bytes.size() != sizeof(QueryDexCacheRespHeader) + resp.wire_len) {
    return false;
  }
  *found_out = (resp.found != 0);
  if (resp.wire_len > 0) {
    const char* p = reinterpret_cast<const char*>(resp_bytes.data() + sizeof(QueryDexCacheRespHeader));
    wire_out->assign(p, resp.wire_len);
  }
  return true;
}

void store_dex_cache_to_companion(const std::string& pkg,
                                  int64_t version_code,
                                  int64_t apk_mtime,
                                  const std::string& wire) {
  if (wire.size() > kMaxDexCacheWireSize) return;
  auto& st = rt();
  std::lock_guard<std::mutex> lock(st.ipc_mu);
  if (st.policy.companion_fd < 0) return;

  StoreDexCacheReqHeader hdr{};
  hdr.version_code = version_code;
  hdr.apk_mtime = apk_mtime;
  hdr.wire_len = static_cast<uint32_t>(wire.size());
  copy_cstr(hdr.package_name, sizeof(hdr.package_name), pkg.c_str());

  std::vector<uint8_t> payload(sizeof(hdr) + wire.size());
  std::memcpy(payload.data(), &hdr, sizeof(hdr));
  if (!wire.empty()) {
    std::memcpy(payload.data() + sizeof(hdr), wire.data(), wire.size());
  }
  if (!send_ipc_frame(st.policy.companion_fd, IpcOp::kStoreDexCache,
                      payload.data(), static_cast<uint32_t>(payload.size()))) {
    close_companion_locked(st);
  }
}

void update_java_status_to_companion(LayerStatus status, uint32_t error_code) {
  auto& st = rt();
  UpdateJavaStatusReq req{};
  req.pid = st.policy.pid;
  req.java_status = static_cast<uint32_t>(status);
  req.error_code = error_code;
  copy_cstr(req.package_name, sizeof(req.package_name), st.policy.package_name.c_str());

  std::lock_guard<std::mutex> lock(st.ipc_mu);
  if (st.policy.companion_fd < 0) return;
  if (!send_ipc_frame(st.policy.companion_fd, IpcOp::kUpdateJavaStatus, &req, sizeof(req))) {
    close_companion_locked(st);
  }
}

void send_init_report(const InitOutcome& outcome) {
  auto& st = rt();
  ReportInitReq req{};
  req.pid = st.policy.pid;
  req.generation = st.policy.generation;
  req.native_status = static_cast<uint32_t>(outcome.native_status);
  req.java_status = static_cast<uint32_t>(outcome.java_status);
  req.flutter_status = static_cast<uint32_t>(outcome.flutter_status);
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
