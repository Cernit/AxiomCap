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

// Ensures the current ApplicationConfig.getDefaultInstance().mTrustManager is wrapped.
// Fast-paths on JVM-attached threads (~1 us, zero thread creation) when the current
// ApplicationConfig instance is already wrapped or not yet installed; spawns a clean
// native thread (for Android Hidden API exemption) only when a new unwrapped instance
// needs wrapping. When `allow_unattached_spawn` is false, non-JVM native threads skip
// spawning a thread if they cannot inspect the current instance via GetEnv().
bool ensure_app_config_trust_manager_wrapped_sync(bool allow_unattached_spawn = true);

// Re-promotes fallback provider back to Security priority 1 when full mode is active.
void ensure_axiom_provider_top_priority(JNIEnv* env);

// Schedules delayed background re-promotion checks after dynamic Conscrypt dlopen (full mode only).
void schedule_axiom_provider_repromote();

// When java_provider_mode=auto initially fell back to full mode because libjavacrypto.so was not
// yet loaded, removes the fallback Priority-1 provider once libjavacrypto PLT hooks become ready.
void maybe_downgrade_auto_provider_to_minimal();

}  // namespace axiom
