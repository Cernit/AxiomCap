#include "java_provider_init.h"

#include <android/log.h>
#include <atomic>
#include <chrono>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "java_hooks_dex.h"
#include "native_hooks.h"
#include "protocol.h"

#ifdef AXIOM_DEBUG_LOGS
#define JP_TAG "tls_prov"
#define JP_LOGI(...) __android_log_print(ANDROID_LOG_INFO, JP_TAG, __VA_ARGS__)
#define JP_LOGW(...) __android_log_print(ANDROID_LOG_WARN, JP_TAG, __VA_ARGS__)
#else
#define JP_LOGI(...) ((void)0)
#define JP_LOGW(...) ((void)0)
#endif

namespace axiom {

namespace {

JavaVM* g_jvm = nullptr;
jobject g_helper_loader = nullptr;
jclass g_provider_cls = nullptr;
jmethodID g_ensure_top_mid = nullptr;
jmethodID g_downgrade_minimal_mid = nullptr;
jclass g_trust_manager_cls = nullptr;
jmethodID g_tm_wrap_mid = nullptr;
std::mutex g_wrap_mu;
std::atomic<bool> g_app_config_wrapped{false};
std::atomic<bool> g_app_config_monitor_started{false};
std::atomic<bool> g_full_provider_active{false};
std::atomic<bool> g_auto_fallback_full{false};
std::atomic<bool> g_repromote_scheduled{false};
thread_local bool g_in_app_config_wrap_worker = false;

bool clear_exc(JNIEnv* env) {
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    return true;
  }
  return false;
}

std::string jstring_to_utf8(JNIEnv* env, jstring jstr) {
  if (env == nullptr || jstr == nullptr) return "";
  const char* chars = env->GetStringUTFChars(jstr, nullptr);
  if (chars == nullptr) {
    clear_exc(env);
    return "";
  }
  std::string out(chars);
  env->ReleaseStringUTFChars(jstr, chars);
  return out;
}

jint JNICALL jni_evaluate_leaf(JNIEnv* env, jclass, jbyteArray leaf_der_arr, jstring host_jstr) {
  if (env == nullptr || leaf_der_arr == nullptr) return 0;
  jsize len = env->GetArrayLength(leaf_der_arr);
  if (len <= 0 || static_cast<size_t>(len) > kMaxLeafDerSize) return 0;

  std::vector<uint8_t> der(static_cast<size_t>(len));
  env->GetByteArrayRegion(leaf_der_arr, 0, len, reinterpret_cast<jbyte*>(der.data()));
  if (clear_exc(env)) return 0;

  std::string host = jstring_to_utf8(env, host_jstr);
  return static_cast<jint>(evaluate_leaf_der_for_java(der.data(), der.size(), host));
}

jobjectArray JNICALL jni_replay_chain(JNIEnv* env,
                                      jclass,
                                      jbyteArray leaf_der_arr,
                                      jstring host_jstr) {
  if (env == nullptr || leaf_der_arr == nullptr) return nullptr;
  jsize len = env->GetArrayLength(leaf_der_arr);
  if (len <= 0 || static_cast<size_t>(len) > kMaxLeafDerSize) return nullptr;

  std::vector<uint8_t> der(static_cast<size_t>(len));
  env->GetByteArrayRegion(leaf_der_arr, 0, len, reinterpret_cast<jbyte*>(der.data()));
  if (clear_exc(env)) return nullptr;

  std::string host = jstring_to_utf8(env, host_jstr);
  ShadowCertBundle bundle;
  VerifyResult vr = VerifyResult::kInvalidInput;
  if (!verify_and_extract_shadow_bundle(der.data(), der.size(), host, &bundle, &vr) ||
      bundle.upstream_certs.empty()) {
    return nullptr;
  }

  jclass byte_arr_cls = env->FindClass("[B");
  if (byte_arr_cls == nullptr) {
    clear_exc(env);
    return nullptr;
  }

  jsize count = static_cast<jsize>(bundle.upstream_certs.size());
  jobjectArray out = env->NewObjectArray(count, byte_arr_cls, nullptr);
  env->DeleteLocalRef(byte_arr_cls);
  if (out == nullptr || clear_exc(env)) {
    return nullptr;
  }

  for (jsize i = 0; i < count; ++i) {
    const auto& cert_der = bundle.upstream_certs[static_cast<size_t>(i)];
    jbyteArray item = env->NewByteArray(static_cast<jsize>(cert_der.size()));
    if (item == nullptr || clear_exc(env)) {
      env->DeleteLocalRef(out);
      return nullptr;
    }
    env->SetByteArrayRegion(item, 0, static_cast<jsize>(cert_der.size()),
                            reinterpret_cast<const jbyte*>(cert_der.data()));
    env->SetObjectArrayElement(out, i, item);
    env->DeleteLocalRef(item);
    if (clear_exc(env)) {
      env->DeleteLocalRef(out);
      return nullptr;
    }
  }
  return out;
}

jboolean JNICALL jni_should_fallback_on_delegate_reject(JNIEnv*, jclass) {
  return query_live_replay_delegate_fallback() ? JNI_TRUE : JNI_FALSE;
}

void JNICALL jni_report_event(JNIEnv*, jclass, jint event_type, jint detail_code) {
  if (event_type >= 1 && static_cast<size_t>(event_type) <= kMaxEventTypeIndex) {
    report_runtime_event(static_cast<EventType>(event_type), static_cast<uint32_t>(detail_code));
  }
}

jboolean JNICALL jni_ensure_app_config_wrapped(JNIEnv*, jclass) {
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return JNI_TRUE;
  return ensure_app_config_trust_manager_wrapped_sync() ? JNI_TRUE : JNI_FALSE;
}

jstring JNICALL jni_get_ca_sha256(JNIEnv* env, jclass) {
  if (env == nullptr) return nullptr;
  std::string sha = get_runtime_ca_sha256();
  return env->NewStringUTF(sha.c_str());
}

jstring JNICALL jni_get_ca_subject_hash(JNIEnv* env, jclass) {
  if (env == nullptr) return nullptr;
  std::string sub = get_runtime_ca_subject_hash();
  return env->NewStringUTF(sub.c_str());
}

jclass load_class_from_loader(JNIEnv* env, jobject loader, const char* dot_name) {
  jclass cl_cls = env->FindClass("java/lang/ClassLoader");
  if (cl_cls == nullptr) {
    clear_exc(env);
    return nullptr;
  }
  jmethodID load_mid = env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
  env->DeleteLocalRef(cl_cls);
  if (load_mid == nullptr) {
    clear_exc(env);
    return nullptr;
  }
  jstring name_str = env->NewStringUTF(dot_name);
  if (name_str == nullptr) {
    clear_exc(env);
    return nullptr;
  }
  auto cls = static_cast<jclass>(env->CallObjectMethod(loader, load_mid, name_str));
  env->DeleteLocalRef(name_str);
  if (clear_exc(env)) {
    if (cls != nullptr) env->DeleteLocalRef(cls);
    return nullptr;
  }
  return cls;
}

bool set_trust_manager_field_via_reflection(JNIEnv* env,
                                            jclass app_cfg_cls,
                                            jobject app_cfg,
                                            jobject current_tm,
                                            jobject wrapped) {
  jclass cls_cls = env->FindClass("java/lang/Class");
  jclass field_cls = env->FindClass("java/lang/reflect/Field");
  if (cls_cls == nullptr || field_cls == nullptr) {
    clear_exc(env);
    if (cls_cls) env->DeleteLocalRef(cls_cls);
    if (field_cls) env->DeleteLocalRef(field_cls);
    return false;
  }
  jmethodID get_fields_mid =
      env->GetMethodID(cls_cls, "getDeclaredFields", "()[Ljava/lang/reflect/Field;");
  jmethodID is_instance_mid = env->GetMethodID(cls_cls, "isInstance", "(Ljava/lang/Object;)Z");
  jmethodID set_acc_mid = env->GetMethodID(field_cls, "setAccessible", "(Z)V");
  jmethodID get_val_mid = env->GetMethodID(field_cls, "get", "(Ljava/lang/Object;)Ljava/lang/Object;");
  jmethodID set_val_mid =
      env->GetMethodID(field_cls, "set", "(Ljava/lang/Object;Ljava/lang/Object;)V");
  jmethodID get_type_mid = env->GetMethodID(field_cls, "getType", "()Ljava/lang/Class;");
  jmethodID get_mods_mid = env->GetMethodID(field_cls, "getModifiers", "()I");

  bool ok = false;
  if (get_fields_mid && is_instance_mid && set_acc_mid && get_val_mid && set_val_mid &&
      get_type_mid && get_mods_mid && !clear_exc(env)) {
    auto fields = static_cast<jobjectArray>(env->CallObjectMethod(app_cfg_cls, get_fields_mid));
    if (!clear_exc(env) && fields != nullptr) {
      jsize len = env->GetArrayLength(fields);
      constexpr jint kModifierStatic = 0x0008;
      for (jsize i = 0; i < len && !ok; ++i) {
        jobject field = env->GetObjectArrayElement(fields, i);
        if (clear_exc(env) || field == nullptr) continue;
        jint mods = env->CallIntMethod(field, get_mods_mid);
        if (clear_exc(env) || (mods & kModifierStatic) != 0) {
          env->DeleteLocalRef(field);
          continue;
        }
        jobject ftype = env->CallObjectMethod(field, get_type_mid);
        bool assignable = !clear_exc(env) && ftype != nullptr &&
                          env->CallBooleanMethod(ftype, is_instance_mid, wrapped) == JNI_TRUE &&
                          !clear_exc(env);
        if (ftype != nullptr) env->DeleteLocalRef(ftype);
        if (!assignable) {
          env->DeleteLocalRef(field);
          continue;
        }
        env->CallVoidMethod(field, set_acc_mid, JNI_TRUE);
        if (clear_exc(env)) {
          env->DeleteLocalRef(field);
          continue;
        }
        jobject cur_val = env->CallObjectMethod(field, get_val_mid, app_cfg);
        if (!clear_exc(env) && cur_val != nullptr && env->IsSameObject(cur_val, current_tm)) {
          env->CallVoidMethod(field, set_val_mid, app_cfg, wrapped);
          if (!clear_exc(env)) {
            ok = true;
          }
        }
        if (cur_val != nullptr) env->DeleteLocalRef(cur_val);
        env->DeleteLocalRef(field);
      }
      env->DeleteLocalRef(fields);
    }
  }
  clear_exc(env);
  env->DeleteLocalRef(cls_cls);
  env->DeleteLocalRef(field_cls);
  return ok;
}

bool wrap_app_config_impl(JNIEnv* env) {
  if (env == nullptr || g_trust_manager_cls == nullptr || g_tm_wrap_mid == nullptr) return false;

  jclass app_cfg_cls = env->FindClass("android/security/net/config/ApplicationConfig");
  if (app_cfg_cls == nullptr) {
    clear_exc(env);
    return false;
  }
  jmethodID get_def_mid = env->GetStaticMethodID(
      app_cfg_cls, "getDefaultInstance", "()Landroid/security/net/config/ApplicationConfig;");
  if (get_def_mid == nullptr) {
    clear_exc(env);
    env->DeleteLocalRef(app_cfg_cls);
    return false;
  }
  jobject app_cfg = env->CallStaticObjectMethod(app_cfg_cls, get_def_mid);
  if (clear_exc(env) || app_cfg == nullptr) {
    env->DeleteLocalRef(app_cfg_cls);
    return false;
  }

  jmethodID get_tm_mid = env->GetMethodID(
      app_cfg_cls, "getTrustManager", "()Ljavax/net/ssl/X509TrustManager;");
  jobject current_tm = nullptr;
  if (get_tm_mid != nullptr) {
    current_tm = env->CallObjectMethod(app_cfg, get_tm_mid);
    clear_exc(env);
  }

  jfieldID tm_fid = env->GetFieldID(app_cfg_cls, "mTrustManager", "Ljavax/net/ssl/X509TrustManager;");
  if (tm_fid == nullptr) {
    clear_exc(env);
    tm_fid = env->GetFieldID(app_cfg_cls, "mTrustManager",
                             "Landroid/security/net/config/RootTrustManager;");
    if (tm_fid == nullptr) {
      clear_exc(env);
    }
  }

  if (current_tm == nullptr && tm_fid != nullptr) {
    current_tm = env->GetObjectField(app_cfg, tm_fid);
    clear_exc(env);
  }
  if (current_tm == nullptr) {
    env->DeleteLocalRef(app_cfg);
    env->DeleteLocalRef(app_cfg_cls);
    return false;
  }

  jobject wrapped = env->CallStaticObjectMethod(g_trust_manager_cls, g_tm_wrap_mid, current_tm);
  bool ok = false;
  if (!clear_exc(env) && wrapped != nullptr) {
    if (env->IsSameObject(wrapped, current_tm)) {
      ok = true;
    } else if (tm_fid != nullptr) {
      env->SetObjectField(app_cfg, tm_fid, wrapped);
      if (!clear_exc(env)) {
        JP_LOGI("Wrapped ApplicationConfig.mTrustManager");
        report_runtime_event(EventType::kJavaBypass, kDetailAppConfigWrap);
        ok = true;
      }
    }
    if (!ok && set_trust_manager_field_via_reflection(env, app_cfg_cls, app_cfg, current_tm, wrapped)) {
      JP_LOGI("Wrapped ApplicationConfig trust manager via reflection");
      report_runtime_event(EventType::kJavaBypass, kDetailAppConfigWrap);
      ok = true;
    }
  }
  if (wrapped != nullptr) env->DeleteLocalRef(wrapped);
  env->DeleteLocalRef(current_tm);
  env->DeleteLocalRef(app_cfg);
  env->DeleteLocalRef(app_cfg_cls);
  return ok;
}

bool try_wrap_app_config_with_env(JNIEnv* env) {
  if (env == nullptr) return false;
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return true;
  std::lock_guard<std::mutex> lock(g_wrap_mu);
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return true;
  if (wrap_app_config_impl(env)) {
    g_app_config_wrapped.store(true, std::memory_order_release);
    return true;
  }
  return false;
}

void start_app_config_wrap_monitor() {
  if (g_jvm == nullptr || g_trust_manager_cls == nullptr) return;
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return;
  if (g_app_config_monitor_started.exchange(true, std::memory_order_acq_rel)) return;

  // At postAppSpecialize, NetworkSecurityConfigProvider.install(context) has not yet
  // run so ApplicationConfig.getDefaultInstance() is still null. Keep a single clean
  // native worker thread briefly polling until ApplicationConfig is installed (typically
  // within ~20-150ms during handleBindApplication), so minimal mode wraps mTrustManager
  // before Cronet/WebView's X509Util permanently caches sDefaultTrustManager.
  std::thread([]() {
    g_in_app_config_wrap_worker = true;
    JNIEnv* env = nullptr;
    if (g_jvm != nullptr && g_jvm->AttachCurrentThread(&env, nullptr) == JNI_OK && env != nullptr) {
      constexpr int kMaxAttempts = 120;
      for (int attempt = 0; attempt < kMaxAttempts; ++attempt) {
        if (try_wrap_app_config_with_env(env)) {
          break;
        }
        int delay_ms = 50;
        if (attempt < 25) {
          delay_ms = 2;
        } else if (attempt < 70) {
          delay_ms = 10;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(delay_ms));
      }
      g_jvm->DetachCurrentThread();
    }
    if (!g_app_config_wrapped.load(std::memory_order_acquire)) {
      g_app_config_monitor_started.store(false, std::memory_order_release);
    }
    g_in_app_config_wrap_worker = false;
  }).detach();
}

}  // namespace

bool is_app_config_trust_manager_wrapped() {
  return g_app_config_wrapped.load(std::memory_order_acquire);
}

bool ensure_app_config_trust_manager_wrapped_sync() {
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return true;
  if (g_jvm == nullptr || g_trust_manager_cls == nullptr || g_in_app_config_wrap_worker) {
    return false;
  }

  bool wrapped = false;
  std::thread worker([&wrapped]() {
    g_in_app_config_wrap_worker = true;
    JNIEnv* env = nullptr;
    if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
      g_in_app_config_wrap_worker = false;
      return;
    }
    wrapped = try_wrap_app_config_with_env(env);
    g_jvm->DetachCurrentThread();
    g_in_app_config_wrap_worker = false;
  });
  worker.join();
  return wrapped;
}

void ensure_axiom_provider_top_priority(JNIEnv* env) {
  if (!g_full_provider_active.load(std::memory_order_acquire)) return;
  if (env == nullptr || g_provider_cls == nullptr || g_ensure_top_mid == nullptr) return;
  env->CallStaticVoidMethod(g_provider_cls, g_ensure_top_mid);
  clear_exc(env);
}

void schedule_axiom_provider_repromote() {
  if (!g_full_provider_active.load(std::memory_order_acquire)) return;
  if (g_jvm == nullptr || g_provider_cls == nullptr || g_ensure_top_mid == nullptr) return;
  if (g_repromote_scheduled.exchange(true, std::memory_order_acq_rel)) return;
  std::thread([]() {
    for (int delay_ms : {50, 250}) {
      std::this_thread::sleep_for(std::chrono::milliseconds(delay_ms));
      if (g_jvm == nullptr || !g_full_provider_active.load(std::memory_order_acquire)) break;
      JNIEnv* env = nullptr;
      if (g_jvm->AttachCurrentThread(&env, nullptr) == JNI_OK && env != nullptr) {
        ensure_axiom_provider_top_priority(env);
        g_jvm->DetachCurrentThread();
      }
    }
    g_repromote_scheduled.store(false, std::memory_order_release);
  }).detach();
}

void maybe_downgrade_auto_provider_to_minimal() {
  if (!g_auto_fallback_full.exchange(false, std::memory_order_acq_rel)) return;
  g_full_provider_active.store(false, std::memory_order_release);
  if (g_jvm == nullptr || g_provider_cls == nullptr || g_downgrade_minimal_mid == nullptr) return;
  std::thread([]() {
    if (g_jvm == nullptr || g_provider_cls == nullptr || g_downgrade_minimal_mid == nullptr) return;
    JNIEnv* env = nullptr;
    if (g_jvm->AttachCurrentThread(&env, nullptr) == JNI_OK && env != nullptr) {
      env->CallStaticVoidMethod(g_provider_cls, g_downgrade_minimal_mid);
      clear_exc(env);
      g_jvm->DetachCurrentThread();
      JP_LOGI("Downgraded auto provider from full fallback to minimal after libjavacrypto load");
    }
  }).detach();
}

bool install_java_provider(JNIEnv* env,
                           const std::string& ca_sha256,
                           const std::string& ca_subject_hash,
                           JavaProviderMode provider_mode,
                           bool javacrypto_plt_ready,
                           InitOutcome* outcome) {
  if (env == nullptr) return false;
  if (env->GetJavaVM(&g_jvm) != JNI_OK || g_jvm == nullptr) {
    JP_LOGW("GetJavaVM failed");
    return false;
  }

  // Decide minimal vs full mode.
  bool use_minimal = false;
  bool auto_fell_back_to_full = false;
  switch (provider_mode) {
    case JavaProviderMode::kMinimal:
      use_minimal = true;
      break;
    case JavaProviderMode::kFull:
      use_minimal = false;
      break;
    case JavaProviderMode::kAuto:
      if (javacrypto_plt_ready) {
        use_minimal = true;
      } else {
        use_minimal = false;
        auto_fell_back_to_full = true;
        report_runtime_event(EventType::kJavaProviderFallback, kDetailJavaProviderFallback);
      }
      break;
  }

  // Load embedded sanitized DEX purely in memory via InMemoryDexClassLoader (API 26+).
  jobject dex_buf = env->NewDirectByteBuffer(
      const_cast<uint8_t*>(kJavaHooksDex), static_cast<jlong>(kJavaHooksDexSize));
  if (dex_buf == nullptr || clear_exc(env)) {
    JP_LOGW("NewDirectByteBuffer failed");
    return false;
  }

  jclass cl_cls = env->FindClass("java/lang/ClassLoader");
  jmethodID get_sys_cl = cl_cls
                             ? env->GetStaticMethodID(cl_cls, "getSystemClassLoader",
                                                      "()Ljava/lang/ClassLoader;")
                             : nullptr;
  jobject parent_cl = (cl_cls && get_sys_cl)
                          ? env->CallStaticObjectMethod(cl_cls, get_sys_cl)
                          : nullptr;
  if (cl_cls != nullptr) env->DeleteLocalRef(cl_cls);
  clear_exc(env);

  jclass imdcl_cls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
  jmethodID imdcl_ctor =
      imdcl_cls ? env->GetMethodID(imdcl_cls, "<init>",
                                   "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V")
                : nullptr;
  jobject loader = (imdcl_cls && imdcl_ctor)
                       ? env->NewObject(imdcl_cls, imdcl_ctor, dex_buf, parent_cl)
                       : nullptr;
  env->DeleteLocalRef(dex_buf);
  if (parent_cl != nullptr) env->DeleteLocalRef(parent_cl);
  if (imdcl_cls != nullptr) env->DeleteLocalRef(imdcl_cls);
  if (loader == nullptr || clear_exc(env)) {
    JP_LOGW("InMemoryDexClassLoader creation failed");
    return false;
  }

  if (g_helper_loader == nullptr) {
    g_helper_loader = env->NewGlobalRef(loader);
  }

  jclass bridge_cls = load_class_from_loader(env, loader, kHelperBridgeClassName);
  jclass provider_cls = load_class_from_loader(env, loader, kHelperProviderClassName);
  jclass tm_cls = load_class_from_loader(env, loader, kHelperTrustManagerClassName);
  env->DeleteLocalRef(loader);

  if (bridge_cls == nullptr || provider_cls == nullptr || tm_cls == nullptr) {
    JP_LOGW("Failed to load helper classes");
    if (bridge_cls) env->DeleteLocalRef(bridge_cls);
    if (provider_cls) env->DeleteLocalRef(provider_cls);
    if (tm_cls) env->DeleteLocalRef(tm_cls);
    return false;
  }

  JNINativeMethod bridge_methods[] = {
      {"nativeEvaluateLeaf", "([BLjava/lang/String;)I", reinterpret_cast<void*>(&jni_evaluate_leaf)},
      {"nativeReplayChain", "([BLjava/lang/String;)[[B", reinterpret_cast<void*>(&jni_replay_chain)},
      {"nativeShouldFallbackOnDelegateReject", "()Z",
       reinterpret_cast<void*>(&jni_should_fallback_on_delegate_reject)},
      {"nativeReportEvent", "(II)V", reinterpret_cast<void*>(&jni_report_event)},
      {"nativeEnsureAppConfigWrapped", "()Z",
       reinterpret_cast<void*>(&jni_ensure_app_config_wrapped)},
      {"nativeGetCaSha256", "()Ljava/lang/String;", reinterpret_cast<void*>(&jni_get_ca_sha256)},
      {"nativeGetCaSubjectHash", "()Ljava/lang/String;",
       reinterpret_cast<void*>(&jni_get_ca_subject_hash)},
  };
  if (env->RegisterNatives(bridge_cls, bridge_methods, 7) != JNI_OK || clear_exc(env)) {
    JP_LOGW("RegisterNatives failed");
    env->DeleteLocalRef(bridge_cls);
    env->DeleteLocalRef(provider_cls);
    env->DeleteLocalRef(tm_cls);
    return false;
  }
  env->DeleteLocalRef(bridge_cls);

  if (g_provider_cls == nullptr) {
    g_provider_cls = static_cast<jclass>(env->NewGlobalRef(provider_cls));
    g_ensure_top_mid = env->GetStaticMethodID(g_provider_cls, "ensureTopPriority", "()V");
    clear_exc(env);
    g_downgrade_minimal_mid = env->GetStaticMethodID(g_provider_cls, "downgradeToMinimal", "()V");
    clear_exc(env);
  }

  if (g_trust_manager_cls == nullptr) {
    g_trust_manager_cls = static_cast<jclass>(env->NewGlobalRef(tm_cls));
    g_tm_wrap_mid = env->GetStaticMethodID(
        g_trust_manager_cls, "wrap", "(Ljavax/net/ssl/TrustManager;)Ljavax/net/ssl/TrustManager;");
    clear_exc(env);
  }
  env->DeleteLocalRef(tm_cls);

  jmethodID install_mid = env->GetStaticMethodID(
      provider_cls, "installMode", "(Ljava/lang/String;Ljava/lang/String;ZZ)V");
  if (install_mid == nullptr || clear_exc(env)) {
    JP_LOGW("Provider installMode method not found");
    env->DeleteLocalRef(provider_cls);
    return false;
  }

  const bool install_ca_store_proxy = !ca_sha256.empty() && !ca_subject_hash.empty();
  jstring j_sha = env->NewStringUTF(ca_sha256.c_str());
  jstring j_sub = env->NewStringUTF(ca_subject_hash.c_str());
  env->CallStaticVoidMethod(provider_cls, install_mid, j_sha, j_sub,
                            use_minimal ? JNI_TRUE : JNI_FALSE,
                            install_ca_store_proxy ? JNI_TRUE : JNI_FALSE);
  bool ok = !clear_exc(env);
  if (j_sha) env->DeleteLocalRef(j_sha);
  if (j_sub) env->DeleteLocalRef(j_sub);
  env->DeleteLocalRef(provider_cls);

  if (ok) {
    g_full_provider_active.store(!use_minimal, std::memory_order_release);
    g_auto_fallback_full.store(auto_fell_back_to_full, std::memory_order_release);
    JP_LOGI("Installed Layer 3 provider (minimal=%d)", use_minimal ? 1 : 0);
    start_app_config_wrap_monitor();
    if (outcome != nullptr && outcome->java_status != LayerStatus::kOk) {
      outcome->java_status = LayerStatus::kOk;
    }
  }
  return ok;
}

}  // namespace axiom
