#include "jni_conscrypt_hooks.h"

#include <android/log.h>
#include <atomic>
#include <cstdint>
#include <vector>

#include "ca_verifier.h"
#include "native_hooks.h"
#include "protocol.h"

#define JC_TAG "AxiomConscryptJni"
#define JC_LOGI(...) __android_log_print(ANDROID_LOG_INFO, JC_TAG, __VA_ARGS__)
#define JC_LOGW(...) __android_log_print(ANDROID_LOG_WARN, JC_TAG, __VA_ARGS__)

namespace axiom {

namespace {

using FnGet0PeerCerts = jobjectArray (*)(JNIEnv*, jclass, jlong, jobject);
using FnGetSctList = jbyteArray (*)(JNIEnv*, jclass, jlong, jobject);
using FnGetOcspResp = jbyteArray (*)(JNIEnv*, jclass, jlong, jobject);

std::atomic<FnGet0PeerCerts> g_orig_get0_peer_certs{nullptr};
std::atomic<FnGetSctList> g_orig_get_sct_list{nullptr};
std::atomic<FnGetOcspResp> g_orig_get_ocsp_resp{nullptr};

jobjectArray JNICALL hook_SSL_get0_peer_certificates(JNIEnv* env,
                                                     jclass clazz,
                                                     jlong ssl_addr,
                                                     jobject native_ssl) {
  FnGet0PeerCerts orig = g_orig_get0_peer_certs.load(std::memory_order_acquire);
  if (orig == nullptr) return nullptr;
  jobjectArray orig_chain = orig(env, clazz, ssl_addr, native_ssl);
  if (orig_chain == nullptr || env->ExceptionCheck()) return orig_chain;
  return conscrypt_replay_peer_certificates(env, ssl_addr, orig_chain);
}

jbyteArray JNICALL hook_SSL_get_signed_cert_timestamp_list(JNIEnv* env,
                                                           jclass clazz,
                                                           jlong ssl_addr,
                                                           jobject native_ssl) {
  FnGetSctList orig = g_orig_get_sct_list.load(std::memory_order_acquire);
  jbyteArray orig_scts = (orig != nullptr) ? orig(env, clazz, ssl_addr, native_ssl) : nullptr;
  if (env->ExceptionCheck()) return orig_scts;
  return conscrypt_replay_sct_list(env, ssl_addr, orig_scts);
}

jbyteArray JNICALL hook_SSL_get_ocsp_response(JNIEnv* env,
                                              jclass clazz,
                                              jlong ssl_addr,
                                              jobject native_ssl) {
  FnGetOcspResp orig = g_orig_get_ocsp_resp.load(std::memory_order_acquire);
  jbyteArray orig_ocsp = (orig != nullptr) ? orig(env, clazz, ssl_addr, native_ssl) : nullptr;
  if (env->ExceptionCheck()) return orig_ocsp;
  return conscrypt_replay_ocsp_response(env, ssl_addr, orig_ocsp);
}

bool ensure_native_crypto_initialized(JNIEnv* env) {
  jclass cls_class = env->FindClass("java/lang/Class");
  if (cls_class == nullptr) {
    env->ExceptionClear();
    return false;
  }
  jmethodID for_name = env->GetStaticMethodID(
      cls_class, "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
  if (for_name == nullptr) {
    env->ExceptionClear();
    env->DeleteLocalRef(cls_class);
    return false;
  }
  jstring name = env->NewStringUTF("com.android.org.conscrypt.NativeCrypto");
  if (name == nullptr) {
    env->ExceptionClear();
    env->DeleteLocalRef(cls_class);
    return false;
  }
  jobject loaded = env->CallStaticObjectMethod(cls_class, for_name, name, JNI_TRUE, nullptr);
  bool ok = (loaded != nullptr && !env->ExceptionCheck());
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    ok = false;
  }
  if (loaded != nullptr) env->DeleteLocalRef(loaded);
  env->DeleteLocalRef(name);
  env->DeleteLocalRef(cls_class);
  return ok;
}

}  // namespace

jobjectArray conscrypt_replay_peer_certificates(JNIEnv* env, jlong ssl_addr, jobjectArray orig_chain) {
  if (env == nullptr || orig_chain == nullptr) return orig_chain;

  const void* ssl_ptr = reinterpret_cast<const void*>(static_cast<uintptr_t>(ssl_addr));
  ShadowCertBundle bundle;
  bool have_bundle = (ssl_ptr != nullptr) && lookup_shadow_bundle_for_ssl(ssl_ptr, &bundle);

  if (!have_bundle) {
    jsize len = env->GetArrayLength(orig_chain);
    if (len <= 0) return orig_chain;
    auto leaf_arr = static_cast<jbyteArray>(env->GetObjectArrayElement(orig_chain, 0));
    if (leaf_arr == nullptr) {
      env->ExceptionClear();
      return orig_chain;
    }
    jsize leaf_len = env->GetArrayLength(leaf_arr);
    if (leaf_len > 0 && static_cast<size_t>(leaf_len) <= kMaxLeafDerSize) {
      std::vector<uint8_t> leaf_der(static_cast<size_t>(leaf_len));
      env->GetByteArrayRegion(leaf_arr, 0, leaf_len, reinterpret_cast<jbyte*>(leaf_der.data()));
      if (!env->ExceptionCheck() &&
          verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", &bundle)) {
        have_bundle = true;
        if (ssl_ptr != nullptr) {
          cache_shadow_bundle_for_ssl(ssl_ptr, bundle);
        }
      } else {
        env->ExceptionClear();
      }
    }
    env->DeleteLocalRef(leaf_arr);
  }

  if (!have_bundle || bundle.upstream_certs.empty()) {
    return orig_chain;
  }

  jclass byte_arr_cls = env->FindClass("[B");
  if (byte_arr_cls == nullptr) {
    env->ExceptionClear();
    return orig_chain;
  }

  jsize count = static_cast<jsize>(bundle.upstream_certs.size());
  jobjectArray replay = env->NewObjectArray(count, byte_arr_cls, nullptr);
  env->DeleteLocalRef(byte_arr_cls);
  if (replay == nullptr || env->ExceptionCheck()) {
    env->ExceptionClear();
    return orig_chain;
  }

  for (jsize i = 0; i < count; ++i) {
    const auto& der = bundle.upstream_certs[static_cast<size_t>(i)];
    jbyteArray item = env->NewByteArray(static_cast<jsize>(der.size()));
    if (item == nullptr || env->ExceptionCheck()) {
      env->ExceptionClear();
      env->DeleteLocalRef(replay);
      return orig_chain;
    }
    env->SetByteArrayRegion(item, 0, static_cast<jsize>(der.size()),
                            reinterpret_cast<const jbyte*>(der.data()));
    env->SetObjectArrayElement(replay, i, item);
    env->DeleteLocalRef(item);
    if (env->ExceptionCheck()) {
      env->ExceptionClear();
      env->DeleteLocalRef(replay);
      return orig_chain;
    }
  }

  report_runtime_event(EventType::kJavaBypass, kDetailConscryptShadowReplay);
  return replay;
}

jbyteArray conscrypt_replay_sct_list(JNIEnv* env, jlong ssl_addr, jbyteArray orig_scts) {
  if (env == nullptr || ssl_addr == 0) return orig_scts;
  const void* ssl_ptr = reinterpret_cast<const void*>(static_cast<uintptr_t>(ssl_addr));
  ShadowCertBundle bundle;
  if (!lookup_shadow_bundle_for_ssl(ssl_ptr, &bundle) || bundle.sct_list.empty()) {
    return orig_scts;
  }
  jbyteArray out = env->NewByteArray(static_cast<jsize>(bundle.sct_list.size()));
  if (out == nullptr || env->ExceptionCheck()) {
    env->ExceptionClear();
    return orig_scts;
  }
  env->SetByteArrayRegion(out, 0, static_cast<jsize>(bundle.sct_list.size()),
                          reinterpret_cast<const jbyte*>(bundle.sct_list.data()));
  return out;
}

jbyteArray conscrypt_replay_ocsp_response(JNIEnv* env, jlong ssl_addr, jbyteArray orig_ocsp) {
  if (env == nullptr || ssl_addr == 0) return orig_ocsp;
  const void* ssl_ptr = reinterpret_cast<const void*>(static_cast<uintptr_t>(ssl_addr));
  ShadowCertBundle bundle;
  if (!lookup_shadow_bundle_for_ssl(ssl_ptr, &bundle) || bundle.ocsp_resp.empty()) {
    return orig_ocsp;
  }
  jbyteArray out = env->NewByteArray(static_cast<jsize>(bundle.ocsp_resp.size()));
  if (out == nullptr || env->ExceptionCheck()) {
    env->ExceptionClear();
    return orig_ocsp;
  }
  env->SetByteArrayRegion(out, 0, static_cast<jsize>(bundle.ocsp_resp.size()),
                          reinterpret_cast<const jbyte*>(bundle.ocsp_resp.data()));
  return out;
}

bool install_conscrypt_jni_hooks(zygisk::Api* api, JNIEnv* env) {
  if (api == nullptr || env == nullptr) return false;
  if (!ensure_native_crypto_initialized(env)) {
    JC_LOGW("Failed to initialize com.android.org.conscrypt.NativeCrypto");
    return false;
  }

  JNINativeMethod methods[3] = {
      {"SSL_get0_peer_certificates",
       "(JLcom/android/org/conscrypt/NativeSsl;)[[B",
       reinterpret_cast<void*>(&hook_SSL_get0_peer_certificates)},
      {"SSL_get_signed_cert_timestamp_list",
       "(JLcom/android/org/conscrypt/NativeSsl;)[B",
       reinterpret_cast<void*>(&hook_SSL_get_signed_cert_timestamp_list)},
      {"SSL_get_ocsp_response",
       "(JLcom/android/org/conscrypt/NativeSsl;)[B",
       reinterpret_cast<void*>(&hook_SSL_get_ocsp_response)},
  };

  api->hookJniNativeMethods(env, "com/android/org/conscrypt/NativeCrypto", methods, 3);
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
  }

  // Zygisk replaces each fnPtr with the original JNI function pointer (or nullptr if missing).
  int hooked = 0;
  if (methods[0].fnPtr != nullptr &&
      methods[0].fnPtr != reinterpret_cast<void*>(&hook_SSL_get0_peer_certificates)) {
    g_orig_get0_peer_certs.store(reinterpret_cast<FnGet0PeerCerts>(methods[0].fnPtr),
                                 std::memory_order_release);
    ++hooked;
  } else {
    JC_LOGW("NativeCrypto.SSL_get0_peer_certificates JNI hook not matched");
  }
  if (methods[1].fnPtr != nullptr &&
      methods[1].fnPtr != reinterpret_cast<void*>(&hook_SSL_get_signed_cert_timestamp_list)) {
    g_orig_get_sct_list.store(reinterpret_cast<FnGetSctList>(methods[1].fnPtr),
                              std::memory_order_release);
    ++hooked;
  } else {
    JC_LOGW("NativeCrypto.SSL_get_signed_cert_timestamp_list JNI hook not matched");
  }
  if (methods[2].fnPtr != nullptr &&
      methods[2].fnPtr != reinterpret_cast<void*>(&hook_SSL_get_ocsp_response)) {
    g_orig_get_ocsp_resp.store(reinterpret_cast<FnGetOcspResp>(methods[2].fnPtr),
                               std::memory_order_release);
    ++hooked;
  } else {
    JC_LOGW("NativeCrypto.SSL_get_ocsp_response JNI hook not matched");
  }

  JC_LOGI("Installed %d/3 Conscrypt NativeCrypto JNI replay hooks", hooked);
  return g_orig_get0_peer_certs.load(std::memory_order_acquire) != nullptr;
}

}  // namespace axiom
