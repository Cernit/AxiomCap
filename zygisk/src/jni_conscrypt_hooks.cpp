#include "jni_conscrypt_hooks.h"

#include <android/log.h>
#include <array>
#include <atomic>
#include <cstdint>
#include <elf.h>
#include <link.h>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_set>
#include <vector>

#include "ca_verifier.h"
#include "java_provider_init.h"
#include "native_hooks.h"
#include "plt_hook.h"
#include "protocol.h"
#include "static_tls_scanner.h"
#include "xdl.h"

#ifdef AXIOM_DEBUG_LOGS
#define JC_TAG "tls_jni"
#define JC_LOGI(...) __android_log_print(ANDROID_LOG_INFO, JC_TAG, __VA_ARGS__)
#define JC_LOGW(...) __android_log_print(ANDROID_LOG_WARN, JC_TAG, __VA_ARGS__)
#else
#define JC_LOGI(...) ((void)0)
#define JC_LOGW(...) ((void)0)
#endif

namespace axiom {

namespace {

using FnGet0PeerCerts = jobjectArray (*)(JNIEnv*, jclass, jlong, jobject);
using FnGetSctList = jbyteArray (*)(JNIEnv*, jclass, jlong, jobject);
using FnGetOcspResp = jbyteArray (*)(JNIEnv*, jclass, jlong, jobject);
using FnSslCtxNew = jlong (*)(JNIEnv*, jclass);

std::atomic<FnGet0PeerCerts> g_orig_get0_peer_certs{nullptr};
std::atomic<FnGetSctList> g_orig_get_sct_list{nullptr};
std::atomic<FnGetOcspResp> g_orig_get_ocsp_resp{nullptr};

constexpr size_t kMaxDynConscryptSlots = 8;
constexpr size_t kMaxConscryptLibSize = 64u * 1024u * 1024u;

struct DynConscryptSlot {
  std::atomic<FnGet0PeerCerts> orig_get0_peer_certs{nullptr};
  std::atomic<FnGetSctList> orig_get_sct_list{nullptr};
  std::atomic<FnGetOcspResp> orig_get_ocsp_resp{nullptr};
  std::atomic<FnSslCtxNew> orig_ssl_ctx_new{nullptr};
};

std::array<DynConscryptSlot, kMaxDynConscryptSlots> g_dyn_slots{};
struct DynConscryptState {
  std::mutex mu;
  std::unordered_set<uintptr_t> scanned_fbases;
  size_t slot_count = 0;
};

DynConscryptState& dyn_state() {
  static DynConscryptState* instance = new DynConscryptState();
  return *instance;
}

template <size_t Slot>
jobjectArray JNICALL dyn_hook_SSL_get0_peer_certificates(JNIEnv* env,
                                                         jclass clazz,
                                                         jlong ssl_addr,
                                                         jobject native_ssl) {
  FnGet0PeerCerts orig = g_dyn_slots[Slot].orig_get0_peer_certs.load(std::memory_order_acquire);
  if (orig == nullptr) return nullptr;
  jobjectArray orig_chain = orig(env, clazz, ssl_addr, native_ssl);
  if (orig_chain == nullptr || env->ExceptionCheck()) return orig_chain;
  return conscrypt_replay_peer_certificates(env, ssl_addr, orig_chain);
}

bool ensure_conscrypt_bundle_for_ssl(JNIEnv* env,
                                     jclass clazz,
                                     jlong ssl_addr,
                                     jobject native_ssl,
                                     FnGet0PeerCerts orig_get0,
                                     ShadowCertBundle* bundle_out) {
  if (env == nullptr || ssl_addr == 0 || bundle_out == nullptr) return false;
  const void* ssl_ptr = reinterpret_cast<const void*>(static_cast<uintptr_t>(ssl_addr));
  if (lookup_shadow_bundle_for_ssl(ssl_ptr, bundle_out)) {
    return true;
  }
  if (orig_get0 == nullptr || native_ssl == nullptr) {
    return false;
  }
  jobjectArray orig_chain = orig_get0(env, clazz, ssl_addr, native_ssl);
  if (orig_chain == nullptr || env->ExceptionCheck()) {
    if (env->ExceptionCheck()) env->ExceptionClear();
    return false;
  }
  bool ok = false;
  jsize len = env->GetArrayLength(orig_chain);
  if (len > 0) {
    auto leaf_arr = static_cast<jbyteArray>(env->GetObjectArrayElement(orig_chain, 0));
    if (leaf_arr != nullptr && !env->ExceptionCheck()) {
      jsize leaf_len = env->GetArrayLength(leaf_arr);
      if (leaf_len > 0 && static_cast<size_t>(leaf_len) <= kMaxLeafDerSize) {
        std::vector<uint8_t> leaf_der(static_cast<size_t>(leaf_len));
        env->GetByteArrayRegion(leaf_arr, 0, leaf_len, reinterpret_cast<jbyte*>(leaf_der.data()));
        if (!env->ExceptionCheck() &&
            verify_and_extract_shadow_bundle(leaf_der.data(), leaf_der.size(), "", bundle_out)) {
          cache_shadow_bundle_for_ssl(ssl_ptr, *bundle_out);
          ok = true;
        }
      }
      env->DeleteLocalRef(leaf_arr);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
  }
  env->DeleteLocalRef(orig_chain);
  return ok;
}

template <size_t Slot>
jbyteArray JNICALL dyn_hook_SSL_get_signed_cert_timestamp_list(JNIEnv* env,
                                                               jclass clazz,
                                                               jlong ssl_addr,
                                                               jobject native_ssl) {
  FnGetSctList orig = g_dyn_slots[Slot].orig_get_sct_list.load(std::memory_order_acquire);
  jbyteArray orig_scts = (orig != nullptr) ? orig(env, clazz, ssl_addr, native_ssl) : nullptr;
  if (env->ExceptionCheck()) return orig_scts;
  ShadowCertBundle bundle;
  FnGet0PeerCerts orig_get0 =
      g_dyn_slots[Slot].orig_get0_peer_certs.load(std::memory_order_acquire);
  if (ensure_conscrypt_bundle_for_ssl(env, clazz, ssl_addr, native_ssl, orig_get0, &bundle) &&
      !bundle.sct_list.empty()) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(bundle.sct_list.size()));
    if (out != nullptr && !env->ExceptionCheck()) {
      env->SetByteArrayRegion(out, 0, static_cast<jsize>(bundle.sct_list.size()),
                              reinterpret_cast<const jbyte*>(bundle.sct_list.data()));
      return out;
    }
    env->ExceptionClear();
  }
  return conscrypt_replay_sct_list(env, ssl_addr, orig_scts);
}

template <size_t Slot>
jbyteArray JNICALL dyn_hook_SSL_get_ocsp_response(JNIEnv* env,
                                                  jclass clazz,
                                                  jlong ssl_addr,
                                                  jobject native_ssl) {
  FnGetOcspResp orig = g_dyn_slots[Slot].orig_get_ocsp_resp.load(std::memory_order_acquire);
  jbyteArray orig_ocsp = (orig != nullptr) ? orig(env, clazz, ssl_addr, native_ssl) : nullptr;
  if (env->ExceptionCheck()) return orig_ocsp;
  ShadowCertBundle bundle;
  FnGet0PeerCerts orig_get0 =
      g_dyn_slots[Slot].orig_get0_peer_certs.load(std::memory_order_acquire);
  if (ensure_conscrypt_bundle_for_ssl(env, clazz, ssl_addr, native_ssl, orig_get0, &bundle) &&
      !bundle.ocsp_resp.empty()) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(bundle.ocsp_resp.size()));
    if (out != nullptr && !env->ExceptionCheck()) {
      env->SetByteArrayRegion(out, 0, static_cast<jsize>(bundle.ocsp_resp.size()),
                              reinterpret_cast<const jbyte*>(bundle.ocsp_resp.data()));
      return out;
    }
    env->ExceptionClear();
  }
  return conscrypt_replay_ocsp_response(env, ssl_addr, orig_ocsp);
}

template <size_t Slot>
jlong JNICALL dyn_hook_SSL_CTX_new(JNIEnv* env, jclass clazz) {
  // ProviderInstaller / Conscrypt.newProvider() inserts its provider at priority 1 right before
  // creating its first SSL_CTX. Re-promoting AxiomProvider here restores priority 1 synchronously.
  ensure_axiom_provider_top_priority(env);
  FnSslCtxNew orig = g_dyn_slots[Slot].orig_ssl_ctx_new.load(std::memory_order_acquire);
  return (orig != nullptr) ? orig(env, clazz) : 0;
}

void* get_dyn_hook_for(size_t slot, ConscryptJniMethodKind kind) {
  static constexpr std::array<FnGet0PeerCerts, kMaxDynConscryptSlots> kPeerCerts = {
      &dyn_hook_SSL_get0_peer_certificates<0>, &dyn_hook_SSL_get0_peer_certificates<1>,
      &dyn_hook_SSL_get0_peer_certificates<2>, &dyn_hook_SSL_get0_peer_certificates<3>,
      &dyn_hook_SSL_get0_peer_certificates<4>, &dyn_hook_SSL_get0_peer_certificates<5>,
      &dyn_hook_SSL_get0_peer_certificates<6>, &dyn_hook_SSL_get0_peer_certificates<7>,
  };
  static constexpr std::array<FnGetSctList, kMaxDynConscryptSlots> kSctList = {
      &dyn_hook_SSL_get_signed_cert_timestamp_list<0>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<1>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<2>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<3>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<4>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<5>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<6>,
      &dyn_hook_SSL_get_signed_cert_timestamp_list<7>,
  };
  static constexpr std::array<FnGetOcspResp, kMaxDynConscryptSlots> kOcspResp = {
      &dyn_hook_SSL_get_ocsp_response<0>, &dyn_hook_SSL_get_ocsp_response<1>,
      &dyn_hook_SSL_get_ocsp_response<2>, &dyn_hook_SSL_get_ocsp_response<3>,
      &dyn_hook_SSL_get_ocsp_response<4>, &dyn_hook_SSL_get_ocsp_response<5>,
      &dyn_hook_SSL_get_ocsp_response<6>, &dyn_hook_SSL_get_ocsp_response<7>,
  };
  static constexpr std::array<FnSslCtxNew, kMaxDynConscryptSlots> kSslCtxNew = {
      &dyn_hook_SSL_CTX_new<0>, &dyn_hook_SSL_CTX_new<1>,
      &dyn_hook_SSL_CTX_new<2>, &dyn_hook_SSL_CTX_new<3>,
      &dyn_hook_SSL_CTX_new<4>, &dyn_hook_SSL_CTX_new<5>,
      &dyn_hook_SSL_CTX_new<6>, &dyn_hook_SSL_CTX_new<7>,
  };
  if (slot >= kMaxDynConscryptSlots) return nullptr;
  switch (kind) {
    case ConscryptJniMethodKind::kGet0PeerCertificates:
      return reinterpret_cast<void*>(kPeerCerts[slot]);
    case ConscryptJniMethodKind::kGetSignedCertTimestampList:
      return reinterpret_cast<void*>(kSctList[slot]);
    case ConscryptJniMethodKind::kGetOcspResponse:
      return reinterpret_cast<void*>(kOcspResp[slot]);
    case ConscryptJniMethodKind::kSslCtxNew:
      return reinterpret_cast<void*>(kSslCtxNew[slot]);
  }
  return nullptr;
}

bool contains_ascii_ci(std::string_view haystack, std::string_view needle) {
  if (needle.size() > haystack.size()) return false;
  for (size_t i = 0; i + needle.size() <= haystack.size(); ++i) {
    bool ok = true;
    for (size_t j = 0; j < needle.size(); ++j) {
      char a = haystack[i + j];
      if (a >= 'A' && a <= 'Z') a = static_cast<char>(a - 'A' + 'a');
      if (a != needle[j]) {
        ok = false;
        break;
      }
    }
    if (ok) return true;
  }
  return false;
}

bool should_scan_conscrypt_jni_path(std::string_view path) {
  if (path.empty()) return false;
  if (path.find("libjavacrypto.so") != std::string_view::npos) {
    return false;
  }
  if (path.rfind("/system/", 0) == 0 || path.rfind("/apex/", 0) == 0 ||
      path.rfind("/vendor/", 0) == 0) {
    return false;
  }
  if (path.rfind("/product/", 0) == 0 || path.rfind("/system_ext/", 0) == 0) {
    return contains_ascii_ci(path, "conscrypt") || contains_ascii_ci(path, "gmscore");
  }
  if (path.rfind("/data/app/", 0) == 0 || path.rfind("/data/user/", 0) == 0 ||
      path.rfind("/data/user_de/", 0) == 0 || path.rfind("/mnt/expand/", 0) == 0) {
    return true;
  }
  return contains_ascii_ci(path, "conscrypt");
}

struct ConscryptPhdrCandidate {
  uintptr_t fbase = 0;
  std::string path;
  std::vector<ScanRegion> data_regions;
  std::vector<ScanRegion> ro_regions;
  std::vector<ScanRegion> exec_regions;
};

int collect_conscrypt_candidates_cb(struct dl_phdr_info* info, size_t /*size*/, void* data) {
  if (info == nullptr || info->dlpi_name == nullptr || info->dlpi_phdr == nullptr) return 0;
  std::string_view path(info->dlpi_name);
  if (!should_scan_conscrypt_jni_path(path)) return 0;

  uintptr_t fbase = static_cast<uintptr_t>(info->dlpi_addr);
  if (fbase == 0) return 0;

  const uintptr_t self_addr = reinterpret_cast<uintptr_t>(&collect_conscrypt_candidates_cb);
  for (size_t i = 0; i < info->dlpi_phnum; ++i) {
    const ElfW(Phdr)& ph = info->dlpi_phdr[i];
    if (ph.p_type != PT_LOAD || ph.p_memsz == 0) continue;
    uintptr_t seg_start = fbase + static_cast<uintptr_t>(ph.p_vaddr);
    uintptr_t seg_end = seg_start + static_cast<uintptr_t>(ph.p_memsz);
    if (seg_end > seg_start && self_addr >= seg_start && self_addr < seg_end) return 0;
  }

  auto* out = static_cast<std::vector<ConscryptPhdrCandidate>*>(data);
  ConscryptPhdrCandidate cand;
  cand.fbase = fbase;
  cand.path.assign(path.data(), path.size());

  size_t total_mapped = 0;
  for (size_t i = 0; i < info->dlpi_phnum; ++i) {
    const ElfW(Phdr)& ph = info->dlpi_phdr[i];
    if (ph.p_type != PT_LOAD || ph.p_filesz == 0) continue;
    size_t sz = static_cast<size_t>(ph.p_filesz);
    total_mapped += sz;
    if (total_mapped > kMaxConscryptLibSize) return 0;
    uintptr_t start = fbase + static_cast<uintptr_t>(ph.p_vaddr);
    ScanRegion reg{reinterpret_cast<const uint8_t*>(start), sz, static_cast<uint64_t>(start)};
    if ((ph.p_flags & PF_X) != 0) {
      cand.exec_regions.push_back(reg);
    }
    if ((ph.p_flags & PF_R) != 0) {
      cand.ro_regions.push_back(reg);
      if ((ph.p_flags & PF_X) == 0) {
        cand.data_regions.push_back(reg);
      }
    }
  }
  if (!cand.exec_regions.empty() && !cand.data_regions.empty()) {
    out->push_back(std::move(cand));
  }
  return 0;
}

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
  ShadowCertBundle bundle;
  FnGet0PeerCerts orig_get0 = g_orig_get0_peer_certs.load(std::memory_order_acquire);
  if (ensure_conscrypt_bundle_for_ssl(env, clazz, ssl_addr, native_ssl, orig_get0, &bundle) &&
      !bundle.sct_list.empty()) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(bundle.sct_list.size()));
    if (out != nullptr && !env->ExceptionCheck()) {
      env->SetByteArrayRegion(out, 0, static_cast<jsize>(bundle.sct_list.size()),
                              reinterpret_cast<const jbyte*>(bundle.sct_list.data()));
      return out;
    }
    env->ExceptionClear();
  }
  return conscrypt_replay_sct_list(env, ssl_addr, orig_scts);
}

jbyteArray JNICALL hook_SSL_get_ocsp_response(JNIEnv* env,
                                              jclass clazz,
                                              jlong ssl_addr,
                                              jobject native_ssl) {
  FnGetOcspResp orig = g_orig_get_ocsp_resp.load(std::memory_order_acquire);
  jbyteArray orig_ocsp = (orig != nullptr) ? orig(env, clazz, ssl_addr, native_ssl) : nullptr;
  if (env->ExceptionCheck()) return orig_ocsp;
  ShadowCertBundle bundle;
  FnGet0PeerCerts orig_get0 = g_orig_get0_peer_certs.load(std::memory_order_acquire);
  if (ensure_conscrypt_bundle_for_ssl(env, clazz, ssl_addr, native_ssl, orig_get0, &bundle) &&
      !bundle.ocsp_resp.empty()) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(bundle.ocsp_resp.size()));
    if (out != nullptr && !env->ExceptionCheck()) {
      env->SetByteArrayRegion(out, 0, static_cast<jsize>(bundle.ocsp_resp.size()),
                              reinterpret_cast<const jbyte*>(bundle.ocsp_resp.data()));
      return out;
    }
    env->ExceptionClear();
  }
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

  (void)hooked;
  JC_LOGI("Installed %d/3 Conscrypt NativeCrypto JNI replay hooks", hooked);
  return g_orig_get0_peer_certs.load(std::memory_order_acquire) != nullptr;
}

int scan_and_hook_dynamic_conscrypt_jni() {
  std::vector<ConscryptPhdrCandidate> candidates;
  xdl_iterate_phdr(&collect_conscrypt_candidates_cb, &candidates, XDL_DEFAULT);

  auto& st = dyn_state();
  int newly_hooked = 0;
  for (const auto& cand : candidates) {
    {
      std::lock_guard<std::mutex> lock(st.mu);
      if (st.scanned_fbases.find(cand.fbase) != st.scanned_fbases.end()) {
        continue;
      }
      st.scanned_fbases.insert(cand.fbase);
    }

    auto hits = scan_conscrypt_jni_method_table(
        cand.data_regions, cand.ro_regions, cand.exec_regions, sizeof(void*));
    if (hits.empty()) continue;

    size_t slot = kMaxDynConscryptSlots;
    {
      std::lock_guard<std::mutex> lock(st.mu);
      if (st.slot_count >= kMaxDynConscryptSlots) {
        JC_LOGW("Dynamic Conscrypt JNI slot table full; skipping %s", cand.path.c_str());
        continue;
      }
      slot = st.slot_count++;
    }

    int patched_methods = 0;
    for (const auto& hit : hits) {
      void* hook_fn = get_dyn_hook_for(slot, hit.kind);
      void* orig_fn = reinterpret_cast<void*>(static_cast<uintptr_t>(hit.orig_fn_vaddr));
      if (hook_fn == nullptr || orig_fn == nullptr || hook_fn == orig_fn) continue;

      switch (hit.kind) {
        case ConscryptJniMethodKind::kGet0PeerCertificates:
          g_dyn_slots[slot].orig_get0_peer_certs.store(
              reinterpret_cast<FnGet0PeerCerts>(orig_fn), std::memory_order_release);
          break;
        case ConscryptJniMethodKind::kGetSignedCertTimestampList:
          g_dyn_slots[slot].orig_get_sct_list.store(
              reinterpret_cast<FnGetSctList>(orig_fn), std::memory_order_release);
          break;
        case ConscryptJniMethodKind::kGetOcspResponse:
          g_dyn_slots[slot].orig_get_ocsp_resp.store(
              reinterpret_cast<FnGetOcspResp>(orig_fn), std::memory_order_release);
          break;
        case ConscryptJniMethodKind::kSslCtxNew:
          g_dyn_slots[slot].orig_ssl_ctx_new.store(
              reinterpret_cast<FnSslCtxNew>(orig_fn), std::memory_order_release);
          break;
      }

      if (patch_pointer_slot(static_cast<uintptr_t>(hit.fn_ptr_slot_vaddr), hook_fn)) {
        ++patched_methods;
      }
    }

    if (patched_methods > 0) {
      ++newly_hooked;
      JC_LOGI("Patched %d dynamic Conscrypt JNI entries in %s (slot=%zu)",
              patched_methods, cand.path.c_str(), slot);
      schedule_axiom_provider_repromote();
    }
  }
  return newly_hooked;
}

void prune_unloaded_conscrypt_fbases(const std::unordered_set<uintptr_t>& live_bases) {
  auto& st = dyn_state();
  std::lock_guard<std::mutex> lock(st.mu);
  for (auto it = st.scanned_fbases.begin(); it != st.scanned_fbases.end();) {
    if (live_bases.find(*it) == live_bases.end()) {
      it = st.scanned_fbases.erase(it);
    } else {
      ++it;
    }
  }
}

}  // namespace axiom
