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

// Triggers one-shot wrapping of ApplicationConfig.mTrustManager on a clean native thread.
// Exposed so instrumentation tests can invoke and verify it synchronously.
bool ensure_app_config_trust_manager_wrapped_sync();

}  // namespace axiom
