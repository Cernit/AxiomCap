#pragma once

#include <cstdint>
#include <string>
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

// Installs Phase 1 Native Hooks (BoringSSL/Conscrypt, OpenSSL/X509, Cronet, Flutter)
// and starts the throttled telemetry reporter on the exempted companion socket.
InitOutcome install_native_hooks(RuntimePolicy policy);

// Sends OP_REPORT_INIT to companion on the exempted socket.
void send_init_report(const InitOutcome& outcome);

}  // namespace axiom
