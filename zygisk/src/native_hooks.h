#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "protocol.h"

namespace axiom {

struct RuntimePolicy {
  std::string package_name;
  int32_t pid = 0;
  uint32_t uid = 0;
  uint64_t generation = 0;
  uint32_t flags = 0;
  std::vector<uint8_t> ca_der;
  int companion_fd = -1;
  void* lsplant_handle = nullptr;

  bool is_permissive() const { return (flags & kFlagPermissive) != 0; }
  bool enable_native() const { return (flags & kFlagEnableNative) != 0; }
  bool enable_java() const { return (flags & kFlagEnableJava) != 0; }
  bool enable_flutter() const { return (flags & kFlagEnableFlutter) != 0; }
  bool initial_capture_active() const { return (flags & kFlagCaptureActive) != 0; }
};

struct InitOutcome {
  LayerStatus native_status = LayerStatus::kDisabled;
  LayerStatus java_status = LayerStatus::kDisabled;
  LayerStatus flutter_status = LayerStatus::kDisabled;
  uint32_t error_code = 0;
  std::string stage;
};

// Queries companion for live capture state (cached 3s inside process).
bool query_live_capture_active();

// Throttled event reporting to companion (batched, at most once every 2s per process).
void report_runtime_event(EventType type, uint32_t detail_code = 0);

// Evaluates a leaf X.509 DER certificate against the loaded DebugCa and live permissive policy.
// Returns 1 = allow, 0 = deny, -1 = CA mismatch/expired/SAN mismatch (and records telemetry).
int evaluate_leaf_der_for_java(const uint8_t* leaf_der,
                               size_t leaf_len,
                               std::string_view expected_sni);

// Idempotent ShadowHook initialization (shared between Flutter inline hook and LSPlant on ARM).
bool ensure_shadowhook_initialized();

// Companion DEX cache IPC helpers used by Phase 2 obfuscated OkHttp scanner.
bool query_dex_cache_from_companion(const std::string& pkg,
                                    int64_t version_code,
                                    int64_t apk_mtime,
                                    bool* found_out,
                                    std::string* wire_out);
void store_dex_cache_to_companion(const std::string& pkg,
                                  int64_t version_code,
                                  int64_t apk_mtime,
                                  const std::string& wire);
void update_java_status_to_companion(LayerStatus status, uint32_t error_code);

// Installs Phase 1 Native Hooks (BoringSSL/Conscrypt, OpenSSL/X509, Cronet, Flutter)
// and initializes shared CaVerifier + telemetry state on the exempted companion socket.
InitOutcome install_native_hooks(RuntimePolicy policy);

// Sends OP_REPORT_INIT to companion on the exempted socket.
void send_init_report(const InitOutcome& outcome);

}  // namespace axiom
