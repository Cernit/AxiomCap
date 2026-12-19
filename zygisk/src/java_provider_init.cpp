#include "java_provider_init.h"

#include <android/log.h>
#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "java_hooks_dex.h"
#include "native_hooks.h"
#include "protocol.h"

#define JP_TAG "AxiomJavaProvider"
#define JP_LOGI(...) __android_log_print(ANDROID_LOG_INFO, JP_TAG, __VA_ARGS__)
#define JP_LOGW(...) __android_log_print(ANDROID_LOG_WARN, JP_TAG, __VA_ARGS__)

namespace axiom {

namespace {

JavaVM* g_jvm = nullptr;
jobject g_helper_loader = nullptr;
jclass g_trust_manager_cls = nullptr;
jmethodID g_tm_wrap_mid = nullptr;
std::mutex g_wrap_mu;
std::atomic<bool> g_app_config_wrapped{false};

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

void JNICALL jni_report_event(JNIEnv*, jclass, jint event_type, jint detail_code) {
  if (event_type >= 1 && event_type <= 6) {
    report_runtime_event(static_cast<EventType>(event_type), static_cast<uint32_t>(detail_code));
  }
}

void JNICALL jni_ensure_app_config_wrapped(JNIEnv*, jclass) {
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return;
  std::thread([]() { (void)ensure_app_config_trust_manager_wrapped_sync(); }).detach();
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

  // Ensure mTrustManager is initialized by invoking getTrustManager() first if available.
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
    if (current_tm != nullptr) env->DeleteLocalRef(current_tm);
    env->DeleteLocalRef(app_cfg);
    env->DeleteLocalRef(app_cfg_cls);
    return false;
  }

  if (current_tm == nullptr) {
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
    if (!env->IsSameObject(wrapped, current_tm)) {
      env->SetObjectField(app_cfg, tm_fid, wrapped);
      if (!clear_exc(env)) {
        JP_LOGI("Wrapped ApplicationConfig.mTrustManager with AxiomTrustManager");
        report_runtime_event(EventType::kJavaBypass, kDetailAppConfigWrap);
      }
    }
    ok = true;
  }
  if (wrapped != nullptr) env->DeleteLocalRef(wrapped);
  env->DeleteLocalRef(current_tm);
  env->DeleteLocalRef(app_cfg);
  env->DeleteLocalRef(app_cfg_cls);
  return ok;
}

}  // namespace

bool ensure_app_config_trust_manager_wrapped_sync() {
  if (g_jvm == nullptr) return false;
  std::lock_guard<std::mutex> lock(g_wrap_mu);
  if (g_app_config_wrapped.load(std::memory_order_acquire)) return true;

  bool wrapped = false;
  std::thread worker([&wrapped]() {
    JNIEnv* env = nullptr;
    if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
      return;
    }
    wrapped = wrap_app_config_impl(env);
    g_jvm->DetachCurrentThread();
  });
  worker.join();
  if (wrapped) {
    g_app_config_wrapped.store(true, std::memory_order_release);
  }
  return wrapped;
}

bool install_java_provider(JNIEnv* env,
                           const std::string& ca_sha256,
                           const std::string& ca_subject_hash,
                           InitOutcome* outcome) {
  if (env == nullptr) return false;
  if (env->GetJavaVM(&g_jvm) != JNI_OK || g_jvm == nullptr) {
    JP_LOGW("GetJavaVM failed");
    return false;
  }

  // Load embedded DEX purely in memory via InMemoryDexClassLoader (API 26+).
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

  // Keep loader alive for the process lifetime so provider classes remain loaded.
  if (g_helper_loader == nullptr) {
    g_helper_loader = env->NewGlobalRef(loader);
  }

  jclass bridge_cls = load_class_from_loader(env, loader, "dev.axiomcap.unpin.NativeBridge");
  jclass provider_cls = load_class_from_loader(env, loader, "dev.axiomcap.unpin.AxiomProvider");
  jclass tm_cls = load_class_from_loader(env, loader, "dev.axiomcap.unpin.AxiomTrustManager");
  env->DeleteLocalRef(loader);

  if (bridge_cls == nullptr || provider_cls == nullptr || tm_cls == nullptr) {
    JP_LOGW("Failed to load helper classes from InMemoryDexClassLoader");
    if (bridge_cls) env->DeleteLocalRef(bridge_cls);
    if (provider_cls) env->DeleteLocalRef(provider_cls);
    if (tm_cls) env->DeleteLocalRef(tm_cls);
    return false;
  }

  JNINativeMethod bridge_methods[] = {
      {"nativeEvaluateLeaf", "([BLjava/lang/String;)I", reinterpret_cast<void*>(&jni_evaluate_leaf)},
      {"nativeReportEvent", "(II)V", reinterpret_cast<void*>(&jni_report_event)},
      {"nativeEnsureAppConfigWrapped", "()V",
       reinterpret_cast<void*>(&jni_ensure_app_config_wrapped)},
  };
  if (env->RegisterNatives(bridge_cls, bridge_methods, 3) != JNI_OK || clear_exc(env)) {
    JP_LOGW("RegisterNatives on NativeBridge failed");
    env->DeleteLocalRef(bridge_cls);
    env->DeleteLocalRef(provider_cls);
    env->DeleteLocalRef(tm_cls);
    return false;
  }
  env->DeleteLocalRef(bridge_cls);

  if (g_trust_manager_cls == nullptr) {
    g_trust_manager_cls = static_cast<jclass>(env->NewGlobalRef(tm_cls));
    g_tm_wrap_mid = env->GetStaticMethodID(
        g_trust_manager_cls, "wrap", "(Ljavax/net/ssl/TrustManager;)Ljavax/net/ssl/TrustManager;");
    clear_exc(env);
  }
  env->DeleteLocalRef(tm_cls);

  jmethodID install_mid = env->GetStaticMethodID(
      provider_cls, "install", "(Ljava/lang/String;Ljava/lang/String;)V");
  if (install_mid == nullptr || clear_exc(env)) {
    JP_LOGW("AxiomProvider.install method not found");
    env->DeleteLocalRef(provider_cls);
    return false;
  }

  jstring j_sha = env->NewStringUTF(ca_sha256.c_str());
  jstring j_sub = env->NewStringUTF(ca_subject_hash.c_str());
  env->CallStaticVoidMethod(provider_cls, install_mid, j_sha, j_sub);
  bool ok = !clear_exc(env);
  if (j_sha) env->DeleteLocalRef(j_sha);
  if (j_sub) env->DeleteLocalRef(j_sub);
  env->DeleteLocalRef(provider_cls);

  if (ok) {
    JP_LOGI("Installed Layer 3 AxiomProvider (priority 1)");
    // Attempt immediate wrap if ApplicationConfig is already initialized; otherwise
    // AxiomAndroidCaStoreSpi will also trigger it on first Cronet/WebView lookup.
    std::thread([]() { (void)ensure_app_config_trust_manager_wrapped_sync(); }).detach();
    if (outcome != nullptr && outcome->java_status != LayerStatus::kOk) {
      outcome->java_status = LayerStatus::kOk;
    }
  }
  return ok;
}

}  // namespace axiom
