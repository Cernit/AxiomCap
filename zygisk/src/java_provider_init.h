#pragma once

#include <jni.h>
#include <string>

#include "config_parser.h"
#include "native_hooks.h"

namespace axiom {

// Layer 3: Loads the embedded sanitized Java helper DEX via InMemoryDexClassLoader,
// registers JNI bridge methods, installs either minimal mode (no Priority-1 SSLContext/TMF
// provider; in-place AndroidCAStore proxy only) or full fallback mode depending on
// `provider_mode` and `javacrypto_plt_ready`, and wraps ApplicationConfig.mTrustManager.
bool install_java_provider(JNIEnv* env,
                           const std::string& ca_sha256,
                           const std::string& ca_subject_hash,
                           JavaProviderMode provider_mode,
                           bool javacrypto_plt_ready,
                           InitOutcome* outcome);

// Returns true once ApplicationConfig.mTrustManager has been wrapped in this process.
bool is_app_config_trust_manager_wrapped();

// Triggers synchronous wrapping of ApplicationConfig.mTrustManager on a clean native thread.
bool ensure_app_config_trust_manager_wrapped_sync();

// Re-promotes fallback provider back to Security priority 1 when full mode is active.
void ensure_axiom_provider_top_priority(JNIEnv* env);

// Schedules delayed background re-promotion checks after dynamic Conscrypt dlopen (full mode only).
void schedule_axiom_provider_repromote();

// When java_provider_mode=auto initially fell back to full mode because libjavacrypto.so was not
// yet loaded, removes the fallback Priority-1 provider once libjavacrypto PLT hooks become ready.
void maybe_downgrade_auto_provider_to_minimal();

}  // namespace axiom
