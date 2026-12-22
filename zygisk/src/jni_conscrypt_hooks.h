#pragma once

#include <cstdint>
#include <jni.h>
#include <sys/types.h>
#include <unordered_set>

#include "zygisk.hpp"

namespace axiom {

// Layer 2: Installs Conscrypt NativeCrypto JNI hooks via Zygisk built-in
// `api->hookJniNativeMethods` inside `postAppSpecialize`.
// Returns true if at least SSL_get0_peer_certificates was hooked.
bool install_conscrypt_jni_hooks(zygisk::Api* api, JNIEnv* env);

// Scans newly dlopen'd shared libraries (e.g. bundled org.conscrypt or GMS ProviderInstaller)
// for static Conscrypt JNINativeMethod tables and patches fnPtr before JNI_OnLoad runs.
// Returns the number of newly hooked Conscrypt libraries.
int scan_and_hook_dynamic_conscrypt_jni();

// Removes unloaded base addresses from the dynamic Conscrypt scan cache on dlclose.
void prune_unloaded_conscrypt_fbases(const std::unordered_set<uintptr_t>& live_bases);

// Shared JNI replay helpers (also usable directly by instrumentation tests).
jobjectArray conscrypt_replay_peer_certificates(JNIEnv* env, jlong ssl_addr, jobjectArray orig_chain);
jbyteArray conscrypt_replay_sct_list(JNIEnv* env, jlong ssl_addr, jbyteArray orig_scts);
jbyteArray conscrypt_replay_ocsp_response(JNIEnv* env, jlong ssl_addr, jbyteArray orig_ocsp);

}  // namespace axiom
