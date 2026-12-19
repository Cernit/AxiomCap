#pragma once

#include <jni.h>
#include <sys/types.h>

#include "zygisk.hpp"

namespace axiom {

// Layer 2: Installs Conscrypt NativeCrypto JNI hooks via Zygisk built-in
// `api->hookJniNativeMethods` inside `postAppSpecialize`.
// Returns true if at least SSL_get0_peer_certificates was hooked.
bool install_conscrypt_jni_hooks(zygisk::Api* api, JNIEnv* env);

// Shared JNI replay helpers (also usable directly by instrumentation tests).
jobjectArray conscrypt_replay_peer_certificates(JNIEnv* env, jlong ssl_addr, jobjectArray orig_chain);
jbyteArray conscrypt_replay_sct_list(JNIEnv* env, jlong ssl_addr, jbyteArray orig_scts);
jbyteArray conscrypt_replay_ocsp_response(JNIEnv* env, jlong ssl_addr, jbyteArray orig_ocsp);

}  // namespace axiom
