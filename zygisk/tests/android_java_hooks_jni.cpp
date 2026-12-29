// Standalone JNI harness for verifying V3 Plan A (Layer 1/2/3) on Android 10–17 emulators/devices.
// Built only when -DAXIOM_BUILD_ANDROID_TEST_LIB=ON (never shipped in the production AxiomCap APK).

#include <jni.h>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#include "java_provider_init.h"
#include "jni_conscrypt_hooks.h"
#include "native_hooks.h"
#include "protocol.h"

namespace {

std::string jstr_to_std(JNIEnv* env, jstring s) {
  if (env == nullptr || s == nullptr) return "";
  const char* p = env->GetStringUTFChars(s, nullptr);
  if (p == nullptr) return "";
  std::string out(p);
  env->ReleaseStringUTFChars(s, p);
  return out;
}

std::vector<uint8_t> jbytes_to_vec(JNIEnv* env, jbyteArray arr) {
  if (env == nullptr || arr == nullptr) return {};
  jsize len = env->GetArrayLength(arr);
  if (len <= 0) return {};
  std::vector<uint8_t> out(static_cast<size_t>(len));
  env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
  return out;
}

}  // namespace

extern "C" {

[[gnu::visibility("default")]] JNIEXPORT jint JNICALL
Java_dev_netlab_PlanANativeHarness_initPlanAWithMode(JNIEnv* env,
                                                     jclass /*cls*/,
                                                     jlong mac_gen,
                                                     jbyteArray mac_key_arr,
                                                     jstring ca_sha256_j,
                                                     jstring ca_subject_hash_j,
                                                     jint provider_mode_int) {
  std::vector<uint8_t> key = jbytes_to_vec(env, mac_key_arr);
  std::string ca_sha = jstr_to_std(env, ca_sha256_j);
  std::string ca_sub = jstr_to_std(env, ca_subject_hash_j);

  axiom::JavaProviderMode mode = axiom::JavaProviderMode::kFull;
  if (provider_mode_int == 1) mode = axiom::JavaProviderMode::kMinimal;
  if (provider_mode_int == 0) mode = axiom::JavaProviderMode::kAuto;

  axiom::RuntimePolicy pol;
  pol.package_name = "dev.netlab";
  pol.pid = 1;
  pol.uid = 10100;
  pol.generation = 1;
  pol.flags = axiom::kFlagEnableJava;
  if (mode == axiom::JavaProviderMode::kAuto) {
    pol.flags |= axiom::kFlagEnableNative;
  }
  pol.session_mac_gen = static_cast<uint64_t>(mac_gen);
  if (key.size() == 32) {
    pol.has_mac_key = true;
    std::memcpy(pol.session_mac_key.data(), key.data(), 32);
  }
  pol.ca_sha256 = ca_sha;
  pol.ca_subject_hash = ca_sub;
  pol.companion_fd = -1;

  axiom::InitOutcome outcome = axiom::install_native_hooks(std::move(pol));
  if (mode == axiom::JavaProviderMode::kAuto) {
    axiom::refresh_native_tls_plt_hooks();
  }
  bool ok = axiom::install_java_provider(
      env, ca_sha, ca_sub, mode, axiom::is_javacrypto_plt_ready(), &outcome);
  return ok ? static_cast<jint>(axiom::LayerStatus::kOk)
            : static_cast<jint>(axiom::LayerStatus::kFailed);
}

[[gnu::visibility("default")]] JNIEXPORT jboolean JNICALL
Java_dev_netlab_PlanANativeHarness_isJavacryptoPltReady(JNIEnv*, jclass) {
  return axiom::is_javacrypto_plt_ready() ? JNI_TRUE : JNI_FALSE;
}

[[gnu::visibility("default")]] JNIEXPORT jint JNICALL
Java_dev_netlab_PlanANativeHarness_initPlanA(JNIEnv* env,
                                             jclass cls,
                                             jlong mac_gen,
                                             jbyteArray mac_key_arr,
                                             jstring ca_sha256_j,
                                             jstring ca_subject_hash_j) {
  return Java_dev_netlab_PlanANativeHarness_initPlanAWithMode(
      env, cls, mac_gen, mac_key_arr, ca_sha256_j, ca_subject_hash_j, 2);
}

[[gnu::visibility("default")]] JNIEXPORT void JNICALL
Java_dev_netlab_PlanANativeHarness_setReplayDelegateFallback(JNIEnv*, jclass, jboolean enabled) {
  axiom::set_runtime_replay_delegate_fallback(enabled == JNI_TRUE);
}

[[gnu::visibility("default")]] JNIEXPORT void JNICALL
Java_dev_netlab_PlanANativeHarness_setSessionKey(JNIEnv* env,
                                                 jclass /*cls*/,
                                                 jlong mac_gen,
                                                 jbyteArray mac_key_arr) {
  std::vector<uint8_t> key = jbytes_to_vec(env, mac_key_arr);
  if (key.size() == 32) {
    axiom::set_runtime_session_key(static_cast<uint64_t>(mac_gen), key.data());
  } else {
    axiom::clear_runtime_session_key();
  }
}

[[gnu::visibility("default")]] JNIEXPORT void JNICALL
Java_dev_netlab_PlanANativeHarness_clearSessionKey(JNIEnv*, jclass) {
  axiom::clear_runtime_session_key();
}

[[gnu::visibility("default")]] JNIEXPORT jobjectArray JNICALL
Java_dev_netlab_PlanANativeHarness_replayConscryptPeerCertificates(JNIEnv* env,
                                                                   jclass /*cls*/,
                                                                   jlong ssl_addr,
                                                                   jobjectArray orig_chain) {
  return axiom::conscrypt_replay_peer_certificates(env, ssl_addr, orig_chain);
}

[[gnu::visibility("default")]] JNIEXPORT jbyteArray JNICALL
Java_dev_netlab_PlanANativeHarness_replayConscryptSctList(JNIEnv* env,
                                                          jclass /*cls*/,
                                                          jlong ssl_addr,
                                                          jbyteArray orig_scts) {
  return axiom::conscrypt_replay_sct_list(env, ssl_addr, orig_scts);
}

[[gnu::visibility("default")]] JNIEXPORT jbyteArray JNICALL
Java_dev_netlab_PlanANativeHarness_replayConscryptOcspResponse(JNIEnv* env,
                                                               jclass /*cls*/,
                                                               jlong ssl_addr,
                                                               jbyteArray orig_ocsp) {
  return axiom::conscrypt_replay_ocsp_response(env, ssl_addr, orig_ocsp);
}

[[gnu::visibility("default")]] JNIEXPORT jboolean JNICALL
Java_dev_netlab_PlanANativeHarness_ensureAppConfigWrapped(JNIEnv*, jclass) {
  return axiom::ensure_app_config_trust_manager_wrapped_sync() ? JNI_TRUE : JNI_FALSE;
}

[[gnu::visibility("default")]] JNIEXPORT jobject JNICALL
Java_dev_netlab_PlanANativeHarness_getAppConfigTrustManager(JNIEnv* env, jclass) {
  // Read ApplicationConfig.getDefaultInstance().getTrustManager() on a clean native thread
  // (zero App Java stack frames, matching java_provider_init.cpp hidden-API exemption).
  JavaVM* jvm = nullptr;
  if (env->GetJavaVM(&jvm) != JNI_OK || jvm == nullptr) return nullptr;

  jobject global_tm = nullptr;
  std::thread worker([jvm, &global_tm]() {
    JNIEnv* wenv = nullptr;
    if (jvm->AttachCurrentThread(&wenv, nullptr) != JNI_OK || wenv == nullptr) return;
    jclass cls = wenv->FindClass("android/security/net/config/ApplicationConfig");
    if (cls != nullptr) {
      jmethodID get_def = wenv->GetStaticMethodID(
          cls, "getDefaultInstance", "()Landroid/security/net/config/ApplicationConfig;");
      if (wenv->ExceptionCheck()) wenv->ExceptionClear();
      jmethodID get_tm =
          wenv->GetMethodID(cls, "getTrustManager", "()Ljavax/net/ssl/X509TrustManager;");
      if (wenv->ExceptionCheck()) wenv->ExceptionClear();
      if (get_def != nullptr && get_tm != nullptr) {
        jobject inst = wenv->CallStaticObjectMethod(cls, get_def);
        if (!wenv->ExceptionCheck() && inst != nullptr) {
          jobject tm = wenv->CallObjectMethod(inst, get_tm);
          if (!wenv->ExceptionCheck() && tm != nullptr) {
            global_tm = wenv->NewGlobalRef(tm);
            wenv->DeleteLocalRef(tm);
          } else {
            wenv->ExceptionClear();
          }
          wenv->DeleteLocalRef(inst);
        } else {
          wenv->ExceptionClear();
        }
      }
      wenv->DeleteLocalRef(cls);
    } else {
      wenv->ExceptionClear();
    }
    jvm->DetachCurrentThread();
  });
  worker.join();

  if (global_tm == nullptr) return nullptr;
  jobject local_tm = env->NewLocalRef(global_tm);
  env->DeleteGlobalRef(global_tm);
  return local_tm;
}

}  // extern "C"
