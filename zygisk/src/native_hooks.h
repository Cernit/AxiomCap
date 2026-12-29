#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "ca_verifier.h"
#include "config_parser.h"
#include "protocol.h"
#include "shm_ipc.h"

namespace axiom {

struct RuntimePolicy {
  std::string package_name;
  int32_t pid = 0;
  uint32_t uid = 0;
  uint64_t generation = 0;
  uint32_t flags = 0;
  uint64_t session_mac_gen = 0;
  bool has_mac_key = false;
  std::array<uint8_t, 32> session_mac_key{};
  std::string ca_sha256;
  std::string ca_subject_hash;
  int companion_fd = -1;
  const LivePolicyShm* live_shm = nullptr;
  TelemetryShm* telem_shm = nullptr;
  const BundleShm* bundle_shm = nullptr;

  bool is_permissive() const { return (flags & kFlagPermissive) != 0; }
  bool enable_native() const { return (flags & kFlagEnableNative) != 0; }
  bool enable_java() const { return (flags & kFlagEnableJava) != 0; }
  bool enable_static_tls() const { return (flags & kFlagEnableStaticTls) != 0; }
  bool initial_capture_active() const { return (flags & kFlagCaptureActive) != 0; }
  bool initial_replay_delegate_fallback() const {
    return (flags & kFlagReplayDelegateFallback) != 0;
  }
  bool initial_bundle_transport_shm() const {
    return (flags & kFlagBundleTransportShm) != 0;
  }
  JavaProviderMode java_provider_mode() const {
    uint32_t m = flags & kFlagJavaProviderModeMask;
    if (m == kFlagJavaProviderMinimal) return JavaProviderMode::kMinimal;
    if (m == kFlagJavaProviderFull) return JavaProviderMode::kFull;
    return JavaProviderMode::kAuto;
  }
};

struct InitOutcome {
  LayerStatus native_status = LayerStatus::kDisabled;
  LayerStatus java_status = LayerStatus::kDisabled;
  LayerStatus static_tls_status = LayerStatus::kDisabled;
  uint32_t error_code = 0;
  std::string stage;
};

// Queries companion / shared memory for live capture state and refreshes session_mac_key.
bool query_live_capture_active();
// Queries companion / shared memory for live permissive mode state.
bool query_live_permissive_active();
// Returns true only when live permissive mode or explicit replay_delegate_fallback=1 is active.
bool query_live_replay_delegate_fallback();
// Returns true when Phase 4 BundleShm out-of-band transport is attached and enabled.
bool query_live_bundle_transport_shm();
// Returns true when system libjavacrypto.so was dynamically PLT-hooked for both verify & peer certs.
bool is_javacrypto_plt_ready();
// Incrementally re-scans loaded ELFs for native TLS PLT hooks (e.g. after NativeCrypto init).
void refresh_native_tls_plt_hooks();

// Updates runtime controls directly (used in instrumentation tests or after OP_QUERY_LIVE).
void set_runtime_session_key(uint64_t session_mac_gen, const uint8_t key[32]);
void clear_runtime_session_key();
void set_runtime_ca_identity(std::string ca_sha256, std::string ca_subject_hash);
void set_runtime_replay_delegate_fallback(bool enabled);
void set_runtime_bundle_shm(const BundleShm* bundle_shm, bool enabled);
std::string get_runtime_ca_sha256();
std::string get_runtime_ca_subject_hash();

// Throttled event reporting to companion (batched, at most once every 2s per process).
void report_runtime_event(EventType type, uint32_t detail_code = 0);

// Verifies a leaf DER certificate against the active session HMAC-SHA256 key (performing
// a rate-limited OP_QUERY_LIVE hot-refresh if session_mac_gen changed, or BundleShm lookup
// in Phase 4 shm mode). Populates `bundle_out` on kVerified.
bool verify_and_extract_shadow_bundle(const uint8_t* leaf_der,
                                      size_t leaf_len,
                                      std::string_view expected_sni,
                                      ShadowCertBundle* bundle_out,
                                      VerifyResult* result_out = nullptr);

// Evaluates a leaf X.509 DER certificate for Layer 3 Java TrustManager fallback.
// Returns 1 = allow, 0 = deny (passthrough), -1 = rejected mismatch/expired/bad MAC.
int evaluate_leaf_der_for_java(const uint8_t* leaf_der,
                               size_t leaf_len,
                               std::string_view expected_sni);

// Per-SSL* authenticated ShadowCertBundle cache shared between Layer 1 (PLT) and Layer 2 (Conscrypt JNI).
void cache_shadow_bundle_for_ssl(const void* ssl, ShadowCertBundle bundle);
bool lookup_shadow_bundle_for_ssl(const void* ssl, ShadowCertBundle* out);
void erase_shadow_bundle_for_ssl(const void* ssl);

// Installs Layer 1 (Native PLT + dlopen monitor) and Layer 4 (64-bit static BoringSSL).
InitOutcome install_native_hooks(RuntimePolicy policy);

// Sends OP_REPORT_INIT to companion on the exempted socket / TelemetryShm.
void send_init_report(const InitOutcome& outcome);

}  // namespace axiom
