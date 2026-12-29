#ifndef AXIOM_NATIVE_HOOKS_LOGIC_H
#define AXIOM_NATIVE_HOOKS_LOGIC_H

#include <array>
#include <cstddef>
#include <iterator>
#include <list>
#include <string_view>
#include <unordered_map>
#include <utility>

namespace axiom {

// Bounded least-recently-used map. get() and put() both refresh the accessed key;
// the least recently used key is evicted only when a new key would exceed Capacity.
template <typename Key, typename Val, size_t Capacity = 2048>
struct TrackedMap {
  static_assert(Capacity > 0, "TrackedMap requires a non-zero capacity");

  using Entry = std::pair<Key, Val>;
  std::list<Entry> entries;  // front is least recently used, back is most recently used.
  std::unordered_map<Key, typename std::list<Entry>::iterator> index;

  void put(const Key& k, Val v) {
    auto it = index.find(k);
    if (it != index.end()) {
      it->second->second = std::move(v);
      entries.splice(entries.end(), entries, it->second);
      return;
    }
    while (entries.size() >= Capacity) {
      index.erase(entries.front().first);
      entries.pop_front();
    }
    entries.emplace_back(k, std::move(v));
    index.emplace(k, std::prev(entries.end()));
  }

  bool get(const Key& k, Val* out) {
    auto it = index.find(k);
    if (it == index.end()) return false;
    if (out != nullptr) *out = it->second->second;
    entries.splice(entries.end(), entries, it->second);
    return true;
  }

  void erase(const Key& k) {
    auto it = index.find(k);
    if (it == index.end()) return;
    entries.erase(it->second);
    index.erase(it);
  }

  size_t size() const { return entries.size(); }
};

namespace verify_logic {

constexpr int kVerifyOk = 0;
constexpr int kVerifyRetry = 2;

struct CustomVerifyOutcome {
  int return_value = 1;
  bool accepted = false;           // Wrapper accepts; publish verified state + bypass event.
  bool clear_verified = false;     // Final rejection; revoke any earlier tentative success.
  bool delegate_ok = false;        // Original callback accepted the replayed chain.
  bool fallback_override = false;  // Permissive / delegate_fallback overrode a rejection.
};

// Pure decision table for the BoringSSL custom-verify trampoline.
// - Retry is propagated without publishing success.
// - CA-bound mode (default delegate_fallback=false) accepts only when the original callback
//   is present and returned OK (defeating Canary Pin probes).
// - Permissive mode or explicit delegate_fallback may override an invalid result,
//   while still propagating Retry so async verification can resume.
// - A missing original callback must never be treated as OK in CA-bound mode.
inline CustomVerifyOutcome resolve_custom_verify(bool bypassed,
                                                 bool has_orig_cb,
                                                 int orig_ret,
                                                 bool permissive,
                                                 bool delegate_fallback = false) {
  CustomVerifyOutcome out;
  if (!bypassed) {
    out.return_value = has_orig_cb ? orig_ret : 1;
    return out;
  }
  if (has_orig_cb && orig_ret == kVerifyRetry) {
    out.return_value = kVerifyRetry;
    return out;
  }
  if (has_orig_cb && orig_ret == kVerifyOk) {
    out.return_value = kVerifyOk;
    out.accepted = true;
    out.delegate_ok = true;
    return out;
  }
  if (permissive || delegate_fallback) {
    out.return_value = kVerifyOk;
    out.accepted = true;
    out.fallback_override = has_orig_cb;
    return out;
  }
  out.return_value = has_orig_cb ? orig_ret : 1;
  out.clear_verified = true;
  return out;
}

struct OpenSslShadowOutcome {
  int return_value = 0;            // 1 = verified, 0 = rejected
  bool accepted = false;
  bool delegate_ok = false;
  bool fallback_override = false;
};

// Pure decision table for OpenSSL shadow X509_STORE_CTX verification
// (SSL_CTX_set_verify / SSL_set_verify / SSL_CTX_set_cert_verify_callback).
// - When shadow verification ran on the real upstream chain:
//   - orig accepted (shadow_ok == 1) -> accept and record delegate_ok.
//   - orig rejected (shadow_ok != 1) -> reject in strict ca_bound mode (anti-Canary Pin);
//     override only when permissive or explicit delegate_fallback is enabled.
// - When no upstream chain exists or shadow verification could not initialize (missing symbols):
//   fall back cleanly to legacy accept so offline mocks / stripped OpenSSL builds do not break.
inline OpenSslShadowOutcome resolve_openssl_shadow_verify(bool has_upstream_chain,
                                                          bool shadow_ran,
                                                          int shadow_ok,
                                                          bool permissive,
                                                          bool delegate_fallback) {
  OpenSslShadowOutcome out;
  if (!has_upstream_chain || !shadow_ran) {
    out.return_value = 1;
    out.accepted = true;
    return out;
  }
  if (shadow_ok == 1) {
    out.return_value = 1;
    out.accepted = true;
    out.delegate_ok = true;
    return out;
  }
  if (permissive || delegate_fallback) {
    out.return_value = 1;
    out.accepted = true;
    out.fallback_override = true;
    return out;
  }
  out.return_value = 0;
  out.accepted = false;
  return out;
}

// Per-thread bounded deduplication cache preventing N^2 callback storms when OpenSSL invokes
// openssl_verify_cb_trampoline once per depth on the same X509_STORE_CTX.
// Keyed on (store_ctx, ssl, leaf_x509) so heap address reuse of store_ctx across handshakes
// never collides with an earlier handshake's result.
template <size_t Capacity = 16>
struct StoreCtxDedupCache {
  struct Slot {
    bool valid = false;
    const void* store_ctx = nullptr;
    const void* ssl = nullptr;
    const void* leaf_x509 = nullptr;
    int result = 0;
    int x509_err = 0;
  };

  std::array<Slot, Capacity> slots{};
  size_t next_evict = 0;

  bool lookup(const void* store_ctx,
              const void* ssl,
              const void* leaf_x509,
              int* result_out,
              int* err_out) const {
    if (store_ctx == nullptr) return false;
    for (const auto& s : slots) {
      if (s.valid && s.store_ctx == store_ctx && s.ssl == ssl && s.leaf_x509 == leaf_x509) {
        if (result_out != nullptr) *result_out = s.result;
        if (err_out != nullptr) *err_out = s.x509_err;
        return true;
      }
    }
    return false;
  }

  void put(const void* store_ctx,
           const void* ssl,
           const void* leaf_x509,
           int result,
           int x509_err) {
    if (store_ctx == nullptr) return;
    for (auto& s : slots) {
      if (s.valid && s.store_ctx == store_ctx) {
        s.ssl = ssl;
        s.leaf_x509 = leaf_x509;
        s.result = result;
        s.x509_err = x509_err;
        return;
      }
    }
    for (auto& s : slots) {
      if (!s.valid) {
        s = Slot{true, store_ctx, ssl, leaf_x509, result, x509_err};
        return;
      }
    }
    slots[next_evict] = Slot{true, store_ctx, ssl, leaf_x509, result, x509_err};
    next_evict = (next_evict + 1) % Capacity;
  }

  void erase(const void* store_ctx) {
    if (store_ctx == nullptr) return;
    for (auto& s : slots) {
      if (s.valid && s.store_ctx == store_ctx) {
        s.valid = false;
      }
    }
  }

  void erase_by_ssl(const void* ssl) {
    if (ssl == nullptr) return;
    for (auto& s : slots) {
      if (s.valid && s.ssl == ssl) {
        s.valid = false;
      }
    }
  }

  size_t active_count() const {
    size_t n = 0;
    for (const auto& s : slots) {
      if (s.valid) ++n;
    }
    return n;
  }
};

}  // namespace verify_logic

namespace plt_logic {

inline std::string_view extract_library_basename(std::string_view path) {
  const size_t sep = path.find_last_of("/!");
  return (sep == std::string_view::npos) ? path : path.substr(sep + 1);
}

inline bool matches_standalone_so_stem(std::string_view basename, std::string_view stem) {
  if (basename.size() < stem.size() + 3) return false;
  if (basename.compare(0, stem.size(), stem) != 0) return false;
  const std::string_view rest = basename.substr(stem.size());
  if (rest == ".so" || (rest.size() > 4 && rest.compare(0, 4, ".so.") == 0)) {
    return true;
  }
  // Versioned stem before ".so", e.g. libssl_1_1.so or libssl-3.so.
  // Require version-like characters only so app wrappers (e.g. libssl_wrapper.so)
  // are never mistaken for standalone TLS libraries.
  if (rest.size() >= 5 && (rest[0] == '-' || rest[0] == '_') &&
      rest[1] >= '0' && rest[1] <= '9') {
    const size_t so_pos = rest.find(".so");
    if (so_pos != std::string_view::npos &&
        (so_pos + 3 == rest.size() || rest[so_pos + 3] == '.')) {
      bool version_only = true;
      for (size_t i = 1; i < so_pos; ++i) {
        const char c = rest[i];
        if (!((c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')) {
          version_only = false;
          break;
        }
      }
      if (version_only) return true;
    }
  }
  return false;
}

inline bool is_standalone_tls_library_path(std::string_view caller_path) {
  if (caller_path.empty()) return false;
  const std::string_view base = extract_library_basename(caller_path);
  constexpr std::string_view kStems[] = {
      "libssl",
      "libcrypto",
      "libboringssl",
      "libopenssl",
      "libwolfssl",
      "libmbedtls",
      "libmbedx509",
      "libmbedcrypto",
  };
  for (std::string_view stem : kStems) {
    if (matches_standalone_so_stem(base, stem)) return true;
  }
  return false;
}

inline bool is_intra_library_verify_seam(std::string_view symbol_name) {
  return symbol_name == "X509_verify_cert" ||
         symbol_name == "mbedtls_x509_crt_verify" ||
         symbol_name == "mbedtls_x509_crt_verify_with_profile" ||
         symbol_name == "mbedtls_x509_crt_verify_restartable";
}

// Decides whether a PLT/GOT slot in `caller_path` targeting `symbol_name` should be patched.
// Cross-DSO calls (is_self_dso == false) are always patched, including libssl.so -> libcrypto.so.
// Self-PLT calls inside standalone TLS/crypto libraries are skipped except for intra-library
// verification seams (single-SO OpenSSL X509_verify_cert and MbedTLS mbedtls_x509_crt_verify*),
// avoiding libssl.so internal cross-function recursion, session refcount double-decrements, and
// unnecessary GOT dirty pages.
inline bool should_patch_tls_plt_slot(std::string_view caller_path,
                                      std::string_view symbol_name,
                                      bool is_self_dso) {
  if (!is_self_dso) return true;
  if (is_intra_library_verify_seam(symbol_name)) return true;
  return !is_standalone_tls_library_path(caller_path);
}

}  // namespace plt_logic
}  // namespace axiom

#endif  // AXIOM_NATIVE_HOOKS_LOGIC_H
