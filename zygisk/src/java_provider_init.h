#pragma once

#include <jni.h>
#include <string>

#include "native_hooks.h"

namespace axiom {

// Layer 3: Loads the embedded minimal Java helper DEX via InMemoryDexClassLoader,
// registers NativeBridge JNI methods, installs AxiomProvider at priority 1,
// and wraps android.security.net.config.ApplicationConfig.mTrustManager on a native thread.
bool install_java_provider(JNIEnv* env,
                           const std::string& ca_sha256,
                           const std::string& ca_subject_hash,
                           InitOutcome* outcome);

// Triggers synchronous wrapping of ApplicationConfig.mTrustManager on a clean native thread.
// Exposed so instrumentation tests and AxiomProvider can invoke and verify it synchronously.
bool ensure_app_config_trust_manager_wrapped_sync();

// Re-promotes AxiomProvider back to Security priority 1 if displaced by GMS ProviderInstaller
// or embedded org.conscrypt.
void ensure_axiom_provider_top_priority(JNIEnv* env);

// Schedules delayed background re-promotion checks after dynamic Conscrypt dlopen.
void schedule_axiom_provider_repromote();

}  // namespace axiom
