#include "java_hooks.h"

#include <android/dlext.h>
#include <android/log.h>
#include <dlfcn.h>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#include "dex_scanner.h"
#include "java_hooks_dex.h"
#include "lsplant_c_api.h"
#include "native_hooks.h"
#include "protocol.h"
#include "xdl.h"

#if defined(__aarch64__) || defined(__arm__)
#include "shadowhook.h"
#elif defined(__x86_64__)
#include "dobby.h"
#endif

#define JLOG_TAG "AxiomJavaHooks"
#define JLOGI(...) __android_log_print(ANDROID_LOG_INFO, JLOG_TAG, __VA_ARGS__)
#define JLOGW(...) __android_log_print(ANDROID_LOG_WARN, JLOG_TAG, __VA_ARGS__)

namespace axiom {

namespace {

// Diagnostic detail codes for EventType::kJavaDegraded.
constexpr uint32_t kDegradeNoHandle = 1;
constexpr uint32_t kDegradeBadSymbols = 2;
[[maybe_unused]] constexpr uint32_t kDegradeInlineHookInit = 3;
constexpr uint32_t kDegradeArtOpen = 4;
constexpr uint32_t kDegradeLsplantInit = 5;
constexpr uint32_t kDegradeDexLoad = 6;
constexpr uint32_t kDegradeRegisterNatives = 7;
constexpr uint32_t kDegradeStageA = 8;

struct LsplantApi {
  void* dl_handle = nullptr;
  decltype(&lsplant_c_abi_version) abi_version = nullptr;
  decltype(&lsplant_c_init) init = nullptr;
  decltype(&lsplant_c_hook) hook = nullptr;
  decltype(&lsplant_c_unhook) unhook = nullptr;
  decltype(&lsplant_c_is_hooked) is_hooked = nullptr;
  decltype(&lsplant_c_deoptimize) deoptimize = nullptr;
  decltype(&lsplant_c_make_dex_file_trusted) make_dex_file_trusted = nullptr;

  bool ready() const {
    return dl_handle != nullptr && abi_version != nullptr && init != nullptr &&
           hook != nullptr && unhook != nullptr && is_hooked != nullptr &&
           deoptimize != nullptr && make_dex_file_trusted != nullptr;
  }
};

struct JavaHookState {
  std::mutex mu;
  LsplantApi api;
  bool lsplant_initialized = false;
  jobject helper_class_loader = nullptr;
  jclass unpin_class = nullptr;
#if defined(__aarch64__) || defined(__arm__)
  std::mutex stub_mu;
  std::unordered_map<void*, void*> target_to_stub;
#endif
};

JavaHookState& jst() {
  static JavaHookState* instance = new JavaHookState();
  return *instance;
}

bool resolve_lsplant_api(void* handle, LsplantApi* out) {
  if (handle == nullptr) return false;
  LsplantApi api;
  api.dl_handle = handle;
  api.abi_version = reinterpret_cast<decltype(&lsplant_c_abi_version)>(dlsym(handle, "lsplant_c_abi_version"));
  api.init = reinterpret_cast<decltype(&lsplant_c_init)>(dlsym(handle, "lsplant_c_init"));
  api.hook = reinterpret_cast<decltype(&lsplant_c_hook)>(dlsym(handle, "lsplant_c_hook"));
  api.unhook = reinterpret_cast<decltype(&lsplant_c_unhook)>(dlsym(handle, "lsplant_c_unhook"));
  api.is_hooked = reinterpret_cast<decltype(&lsplant_c_is_hooked)>(dlsym(handle, "lsplant_c_is_hooked"));
  api.deoptimize = reinterpret_cast<decltype(&lsplant_c_deoptimize)>(dlsym(handle, "lsplant_c_deoptimize"));
  api.make_dex_file_trusted = reinterpret_cast<decltype(&lsplant_c_make_dex_file_trusted)>(
      dlsym(handle, "lsplant_c_make_dex_file_trusted"));
  if (!api.ready()) return false;
  if (api.abi_version() != LSPLANT_C_ABI_VERSION) {
    JLOGW("liblsplant.so ABI version mismatch: got %u, expected %u",
          api.abi_version(), LSPLANT_C_ABI_VERSION);
    return false;
  }
  *out = api;
  return true;
}

void clear_jni_exception(JNIEnv* env) {
  if (env != nullptr && env->ExceptionCheck()) {
    env->ExceptionClear();
  }
}

std::string jstring_to_utf8(JNIEnv* env, jstring jstr) {
  if (env == nullptr || jstr == nullptr) return "";
  const char* chars = env->GetStringUTFChars(jstr, nullptr);
  if (chars == nullptr) {
    clear_jni_exception(env);
    return "";
  }
  std::string out(chars);
  env->ReleaseStringUTFChars(jstr, chars);
  return out;
}

// --- Inline hooker bridge for LSPlant ---

#if defined(__aarch64__) || defined(__arm__)
void* lsplant_inline_hook(void* target, void* replace, void* /*ud*/) {
  if (target == nullptr || replace == nullptr) return nullptr;
  void* orig = nullptr;
  void* stub = shadowhook_hook_func_addr(target, replace, &orig);
  if (stub == nullptr || orig == nullptr) {
    return nullptr;
  }
  auto& st = jst();
  std::lock_guard<std::mutex> lock(st.stub_mu);
  st.target_to_stub[target] = stub;
  return orig;
}

bool lsplant_inline_unhook(void* func, void* /*ud*/) {
  if (func == nullptr) return false;
  void* stub = nullptr;
  {
    auto& st = jst();
    std::lock_guard<std::mutex> lock(st.stub_mu);
    auto it = st.target_to_stub.find(func);
    if (it == st.target_to_stub.end()) return false;
    stub = it->second;
    st.target_to_stub.erase(it);
  }
  return shadowhook_unhook(stub) == 0;
}
#elif defined(__x86_64__)
void make_page_rwx(void* target) {
  static const uintptr_t kPage = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
  uintptr_t addr = reinterpret_cast<uintptr_t>(target);
  uintptr_t start = addr & ~(kPage - 1);
  mprotect(reinterpret_cast<void*>(start), kPage * 2, PROT_READ | PROT_WRITE | PROT_EXEC);
}

void* lsplant_inline_hook(void* target, void* replace, void* /*ud*/) {
  if (target == nullptr || replace == nullptr) return nullptr;
  make_page_rwx(target);
  dobby_dummy_func_t orig = nullptr;
  if (DobbyHook(target, reinterpret_cast<dobby_dummy_func_t>(replace), &orig) == RS_SUCCESS &&
      orig != nullptr) {
    return reinterpret_cast<void*>(orig);
  }
  return nullptr;
}

bool lsplant_inline_unhook(void* func, void* /*ud*/) {
  if (func == nullptr) return false;
  return DobbyDestroy(func) == RT_SUCCESS;
}
#else
void* lsplant_inline_hook(void*, void*, void*) { return nullptr; }
bool lsplant_inline_unhook(void*, void*) { return false; }
#endif

// --- ART symbol resolver bridge for LSPlant ---

void* lsplant_art_sym_resolver(const char* name, size_t len, void* ud) {
  if (ud == nullptr || name == nullptr || len == 0) return nullptr;
  std::string sym(name, len);
  void* addr = xdl_sym(ud, sym.c_str(), nullptr);
  if (addr == nullptr) {
    addr = xdl_dsym(ud, sym.c_str(), nullptr);
  }
  return addr;
}

void* lsplant_art_prefix_resolver(const char* prefix, size_t len, void* ud) {
  if (ud == nullptr || prefix == nullptr || len == 0) return nullptr;
  std::string sym(prefix, len);
  void* addr = xdl_sym(ud, sym.c_str(), nullptr);
  if (addr == nullptr) {
    addr = xdl_dsym_prefix(ud, sym.c_str(), nullptr);
  }
  return addr;
}

// --- JNI NativeBridge implementations ---

jobject JNICALL jni_native_hook(JNIEnv* env,
                                jclass /*cls*/,
                                jobject target_method,
                                jobject hooker_object,
                                jobject callback_method) {
  auto& st = jst();
  if (!st.lsplant_initialized || !st.api.ready()) return nullptr;
  // lsplant::Hook returns a GlobalRef owned by LSPlant; return a LocalRef to Java.
  jobject global_backup = st.api.hook(env, target_method, hooker_object, callback_method);
  if (global_backup == nullptr) {
    clear_jni_exception(env);
    return nullptr;
  }
  return env->NewLocalRef(global_backup);
}

jboolean JNICALL jni_native_deoptimize(JNIEnv* env, jclass /*cls*/, jobject target_method) {
  auto& st = jst();
  if (!st.lsplant_initialized || !st.api.ready() || target_method == nullptr) return JNI_FALSE;
  return st.api.deoptimize(env, target_method) ? JNI_TRUE : JNI_FALSE;
}

jint JNICALL jni_native_evaluate_leaf(JNIEnv* env,
                                      jclass /*cls*/,
                                      jbyteArray leaf_der,
                                      jstring expected_sni) {
  if (env == nullptr || leaf_der == nullptr) return 0;
  jsize len = env->GetArrayLength(leaf_der);
  if (len <= 0 || static_cast<size_t>(len) > kMaxLeafDerSize) return 0;

  std::vector<uint8_t> buf(static_cast<size_t>(len));
  env->GetByteArrayRegion(leaf_der, 0, len, reinterpret_cast<jbyte*>(buf.data()));
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    return 0;
  }

  std::string sni = jstring_to_utf8(env, expected_sni);
  return evaluate_leaf_der_for_java(buf.data(), buf.size(), sni);
}

void JNICALL jni_native_report_event(JNIEnv* /*env*/,
                                     jclass /*cls*/,
                                     jint event_type,
                                     jint detail_code) {
  if (event_type < 1 || event_type > 6) return;
  report_runtime_event(static_cast<EventType>(event_type), static_cast<uint32_t>(detail_code));
}

jstring JNICALL jni_native_query_dex_cache(JNIEnv* env,
                                           jclass /*cls*/,
                                           jstring pkg_j,
                                           jlong version_code,
                                           jlong apk_mtime) {
  std::string pkg = jstring_to_utf8(env, pkg_j);
  if (pkg.empty()) return nullptr;
  bool found = false;
  std::string wire;
  if (!query_dex_cache_from_companion(pkg, static_cast<int64_t>(version_code),
                                      static_cast<int64_t>(apk_mtime), &found, &wire)) {
    return nullptr;
  }
  if (!found) return nullptr;
  return env->NewStringUTF(wire.c_str());
}

jstring JNICALL jni_native_scan_apks(JNIEnv* env,
                                     jclass /*cls*/,
                                     jobjectArray apk_paths_j,
                                     jint timeout_ms) {
  if (env == nullptr || apk_paths_j == nullptr) return env->NewStringUTF("");
  jsize n = env->GetArrayLength(apk_paths_j);
  std::vector<std::string> paths;
  paths.reserve(static_cast<size_t>(n > 0 ? n : 0));
  for (jsize i = 0; i < n && i < 16; ++i) {
    jstring elem = static_cast<jstring>(env->GetObjectArrayElement(apk_paths_j, i));
    if (elem != nullptr) {
      std::string p = jstring_to_utf8(env, elem);
      env->DeleteLocalRef(elem);
      if (!p.empty()) paths.push_back(std::move(p));
    }
  }
  int clamped_timeout = (timeout_ms > 0 && timeout_ms <= 2000) ? timeout_ms : kDefaultDexScanTimeoutMs;
  DexScanResult res = scan_apk_paths_for_okhttp_pinner(paths, clamped_timeout);
  std::string wire = serialize_dex_candidates_wire(res.candidates);
  if (res.timed_out) {
    wire = "TIMEOUT\n" + wire;
  }
  return env->NewStringUTF(wire.c_str());
}

void JNICALL jni_native_store_dex_cache(JNIEnv* env,
                                        jclass /*cls*/,
                                        jstring pkg_j,
                                        jlong version_code,
                                        jlong apk_mtime,
                                        jstring wire_j) {
  std::string pkg = jstring_to_utf8(env, pkg_j);
  if (pkg.empty()) return;
  std::string wire = jstring_to_utf8(env, wire_j);
  store_dex_cache_to_companion(pkg, static_cast<int64_t>(version_code),
                               static_cast<int64_t>(apk_mtime), wire);
}

void JNICALL jni_native_update_java_status(JNIEnv* /*env*/,
                                           jclass /*cls*/,
                                           jint java_status,
                                           jint error_code) {
  update_java_status_to_companion(static_cast<LayerStatus>(java_status),
                                  static_cast<uint32_t>(error_code));
}

void try_make_helper_dex_trusted(JNIEnv* env, jobject loader, const LsplantApi& api) {
  if (env == nullptr || loader == nullptr || !api.ready()) return;
  jclass base_dex_cl = env->FindClass("dalvik/system/BaseDexClassLoader");
  if (base_dex_cl == nullptr) {
    clear_jni_exception(env);
    return;
  }
  jfieldID f_path_list = env->GetFieldID(base_dex_cl, "pathList", "Ldalvik/system/DexPathList;");
  env->DeleteLocalRef(base_dex_cl);
  if (f_path_list == nullptr) {
    clear_jni_exception(env);
    return;
  }
  jobject path_list = env->GetObjectField(loader, f_path_list);
  if (path_list == nullptr) {
    clear_jni_exception(env);
    return;
  }

  jclass path_list_cls = env->GetObjectClass(path_list);
  jfieldID f_elements =
      env->GetFieldID(path_list_cls, "dexElements", "[Ldalvik/system/DexPathList$Element;");
  env->DeleteLocalRef(path_list_cls);
  if (f_elements == nullptr) {
    env->DeleteLocalRef(path_list);
    clear_jni_exception(env);
    return;
  }
  jobjectArray elements = static_cast<jobjectArray>(env->GetObjectField(path_list, f_elements));
  env->DeleteLocalRef(path_list);
  if (elements == nullptr || env->GetArrayLength(elements) <= 0) {
    if (elements != nullptr) env->DeleteLocalRef(elements);
    clear_jni_exception(env);
    return;
  }

  jobject elem0 = env->GetObjectArrayElement(elements, 0);
  env->DeleteLocalRef(elements);
  if (elem0 == nullptr) {
    clear_jni_exception(env);
    return;
  }

  jclass elem_cls = env->GetObjectClass(elem0);
  jfieldID f_dex_file = env->GetFieldID(elem_cls, "dexFile", "Ldalvik/system/DexFile;");
  env->DeleteLocalRef(elem_cls);
  if (f_dex_file == nullptr) {
    env->DeleteLocalRef(elem0);
    clear_jni_exception(env);
    return;
  }
  jobject dex_file = env->GetObjectField(elem0, f_dex_file);
  env->DeleteLocalRef(elem0);
  if (dex_file == nullptr) {
    clear_jni_exception(env);
    return;
  }

  jclass dex_file_cls = env->GetObjectClass(dex_file);
  jfieldID f_cookie = env->GetFieldID(dex_file_cls, "mCookie", "Ljava/lang/Object;");
  env->DeleteLocalRef(dex_file_cls);
  if (f_cookie != nullptr) {
    jobject cookie = env->GetObjectField(dex_file, f_cookie);
    if (cookie != nullptr) {
      bool ok = api.make_dex_file_trusted(env, cookie);
      JLOGI("MakeDexFileTrusted(helper DEX): %s", ok ? "ok" : "skipped");
      env->DeleteLocalRef(cookie);
    }
  }
  env->DeleteLocalRef(dex_file);
  clear_jni_exception(env);
}

void degrade_java(InitOutcome* outcome, uint32_t detail_code, const char* reason) {
  JLOGW("Phase 2 Java/ART hooks degraded (%u: %s); keeping Phase 1 Native active",
        detail_code, reason);
  if (outcome != nullptr) {
    outcome->java_status = LayerStatus::kDegraded;
    if (outcome->error_code == 0) outcome->error_code = 2000U + detail_code;
  }
  report_runtime_event(EventType::kJavaDegraded, detail_code);
}

}  // namespace

void* load_lsplant_from_fd(int fd) {
  if (fd < 0) return nullptr;
  android_dlextinfo extinfo{};
  extinfo.flags = ANDROID_DLEXT_USE_LIBRARY_FD;
  extinfo.library_fd = fd;
  void* handle = android_dlopen_ext("liblsplant.so", RTLD_NOW | RTLD_LOCAL, &extinfo);
  if (handle == nullptr) {
    const char* err = dlerror();
    JLOGW("android_dlopen_ext(liblsplant.so via fd) failed: %s", err ? err : "unknown");
    return nullptr;
  }
  LsplantApi api;
  if (!resolve_lsplant_api(handle, &api)) {
    dlclose(handle);
    return nullptr;
  }
  return handle;
}

void* load_lsplant_from_path(const char* path) {
  if (path == nullptr || path[0] == '\0') return nullptr;
  void* handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (handle == nullptr) {
    const char* err = dlerror();
    JLOGW("dlopen(%s) failed: %s", path, err ? err : "unknown");
    return nullptr;
  }
  LsplantApi api;
  if (!resolve_lsplant_api(handle, &api)) {
    dlclose(handle);
    return nullptr;
  }
  return handle;
}

void install_java_hooks(JNIEnv* env,
                        void* lsplant_handle,
                        std::string_view package_name,
                        InitOutcome* outcome) {
  if (env == nullptr || lsplant_handle == nullptr) {
    degrade_java(outcome, kDegradeNoHandle, "liblsplant.so unavailable");
    return;
  }

  auto& st = jst();
  std::lock_guard<std::mutex> lock(st.mu);

  LsplantApi api;
  if (!resolve_lsplant_api(lsplant_handle, &api)) {
    degrade_java(outcome, kDegradeBadSymbols, "liblsplant.so C ABI symbols invalid");
    return;
  }
  st.api = api;

  if (!st.lsplant_initialized) {
#if defined(__aarch64__) || defined(__arm__)
    if (!ensure_shadowhook_initialized()) {
      degrade_java(outcome, kDegradeInlineHookInit, "shadowhook_init failed");
      return;
    }
#elif !defined(__x86_64__)
    degrade_java(outcome, kDegradeInlineHookInit, "unsupported ABI for inline hooking");
    return;
#endif

    void* art = xdl_open("libart.so", XDL_DEFAULT);
    if (art == nullptr) {
      degrade_java(outcome, kDegradeArtOpen, "xdl_open(libart.so) failed");
      return;
    }
    // Pre-warm .dynsym and .symtab BEFORE lsplant::Init enters ART ScopedSuspendAll.
    (void)xdl_sym(art, "JNI_CreateJavaVM", nullptr);
    (void)xdl_dsym(art, "JNI_CreateJavaVM", nullptr);

    LsplantCInitInfo info{};
    info.abi_version = LSPLANT_C_ABI_VERSION;
    info.inline_hooker = &lsplant_inline_hook;
    info.inline_unhooker = &lsplant_inline_unhook;
    info.art_symbol_resolver = &lsplant_art_sym_resolver;
    info.art_symbol_prefix_resolver = &lsplant_art_prefix_resolver;
    info.user_data = art;
    info.generated_class_name = "AxiomHooker_";
    info.generated_source_name = "AxiomUnpin";
    info.generated_field_name = "hooker";
    info.generated_method_name = "{target}";

    // Run lsplant::Init on a freshly attached native thread (zero app Java stack frames) so ART's
    // hidden API enforcement never blocks internal DexFile.<init> resolution regardless of caller.
    JavaVM* vm = nullptr;
    bool init_ok = false;
    if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
      std::thread init_thread([vm, &st, &info, &init_ok]() {
        JNIEnv* t_env = nullptr;
        if (vm->AttachCurrentThread(&t_env, nullptr) != JNI_OK || t_env == nullptr) {
          init_ok = false;
          return;
        }
        init_ok = st.api.init(t_env, &info);
        clear_jni_exception(t_env);
        vm->DetachCurrentThread();
      });
      init_thread.join();
    } else {
      init_ok = st.api.init(env, &info);
      clear_jni_exception(env);
    }

    xdl_close(art);
    if (!init_ok) {
      degrade_java(outcome, kDegradeLsplantInit, "lsplant::Init returned false");
      return;
    }
    st.lsplant_initialized = true;
    JLOGI("LSPlant initialized successfully");
  }

  // Load embedded Java helper DEX via InMemoryDexClassLoader (no files written to app storage).
  if (st.helper_class_loader == nullptr) {
    uint32_t load_fail_code = 0;
    const char* load_fail_reason = nullptr;

    auto load_helper_dex = [&](JNIEnv* jenv) {
      jobject dex_buf = jenv->NewDirectByteBuffer(
          const_cast<uint8_t*>(kJavaHooksDex), static_cast<jlong>(kJavaHooksDexSize));
      jclass imdcl_cls = jenv->FindClass("dalvik/system/InMemoryDexClassLoader");
      if (dex_buf == nullptr || imdcl_cls == nullptr) {
        if (dex_buf) jenv->DeleteLocalRef(dex_buf);
        if (imdcl_cls) jenv->DeleteLocalRef(imdcl_cls);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeDexLoad;
        load_fail_reason = "InMemoryDexClassLoader lookup failed";
        return;
      }
      jmethodID ctor = jenv->GetMethodID(imdcl_cls, "<init>",
                                         "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
      if (ctor == nullptr) {
        jenv->DeleteLocalRef(dex_buf);
        jenv->DeleteLocalRef(imdcl_cls);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeDexLoad;
        load_fail_reason = "InMemoryDexClassLoader ctor missing";
        return;
      }
      jobject loader = jenv->NewObject(imdcl_cls, ctor, dex_buf, nullptr);
      jenv->DeleteLocalRef(dex_buf);
      jenv->DeleteLocalRef(imdcl_cls);
      if (loader == nullptr || jenv->ExceptionCheck()) {
        if (loader) jenv->DeleteLocalRef(loader);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeDexLoad;
        load_fail_reason = "InMemoryDexClassLoader instantiation failed";
        return;
      }

      // Mark our in-memory helper DEX as trusted (on unrestricted native thread) so Stage A can
      // access hidden ART/Conscrypt/NetworkSecurityConfig APIs without hidden-API denials.
      try_make_helper_dex_trusted(jenv, loader, st.api);

      jclass cl_cls = jenv->FindClass("java/lang/ClassLoader");
      jmethodID load_class = jenv->GetMethodID(cl_cls, "loadClass",
                                               "(Ljava/lang/String;)Ljava/lang/Class;");
      jenv->DeleteLocalRef(cl_cls);
      if (load_class == nullptr) {
        jenv->DeleteLocalRef(loader);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeDexLoad;
        load_fail_reason = "ClassLoader.loadClass missing";
        return;
      }

      jstring bridge_name = jenv->NewStringUTF("dev.axiomcap.unpin.NativeBridge");
      jclass bridge_cls = static_cast<jclass>(jenv->CallObjectMethod(loader, load_class, bridge_name));
      jenv->DeleteLocalRef(bridge_name);
      if (bridge_cls == nullptr || jenv->ExceptionCheck()) {
        if (bridge_cls) jenv->DeleteLocalRef(bridge_cls);
        jenv->DeleteLocalRef(loader);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeRegisterNatives;
        load_fail_reason = "Failed to load NativeBridge";
        return;
      }

      static const JNINativeMethod kBridgeMethods[] = {
          {"nativeHook",
           "(Ljava/lang/reflect/Method;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/Object;",
           reinterpret_cast<void*>(&jni_native_hook)},
          {"nativeDeoptimize", "(Ljava/lang/reflect/Method;)Z",
           reinterpret_cast<void*>(&jni_native_deoptimize)},
          {"nativeEvaluateLeaf", "([BLjava/lang/String;)I",
           reinterpret_cast<void*>(&jni_native_evaluate_leaf)},
          {"nativeReportEvent", "(II)V", reinterpret_cast<void*>(&jni_native_report_event)},
          {"nativeQueryDexCache", "(Ljava/lang/String;JJ)Ljava/lang/String;",
           reinterpret_cast<void*>(&jni_native_query_dex_cache)},
          {"nativeScanApks", "([Ljava/lang/String;I)Ljava/lang/String;",
           reinterpret_cast<void*>(&jni_native_scan_apks)},
          {"nativeStoreDexCache", "(Ljava/lang/String;JJLjava/lang/String;)V",
           reinterpret_cast<void*>(&jni_native_store_dex_cache)},
          {"nativeUpdateJavaStatus", "(II)V", reinterpret_cast<void*>(&jni_native_update_java_status)},
      };
      jint rc = jenv->RegisterNatives(
          bridge_cls, kBridgeMethods,
          static_cast<jint>(sizeof(kBridgeMethods) / sizeof(kBridgeMethods[0])));
      jenv->DeleteLocalRef(bridge_cls);
      if (rc != JNI_OK || jenv->ExceptionCheck()) {
        jenv->DeleteLocalRef(loader);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeRegisterNatives;
        load_fail_reason = "RegisterNatives(NativeBridge) failed";
        return;
      }

      jstring unpin_name = jenv->NewStringUTF("dev.axiomcap.unpin.AxiomJavaUnpin");
      jclass unpin_cls = static_cast<jclass>(jenv->CallObjectMethod(loader, load_class, unpin_name));
      jenv->DeleteLocalRef(unpin_name);
      if (unpin_cls == nullptr || jenv->ExceptionCheck()) {
        if (unpin_cls) jenv->DeleteLocalRef(unpin_cls);
        jenv->DeleteLocalRef(loader);
        clear_jni_exception(jenv);
        load_fail_code = kDegradeStageA;
        load_fail_reason = "Failed to load AxiomJavaUnpin";
        return;
      }

      st.helper_class_loader = jenv->NewGlobalRef(loader);
      st.unpin_class = static_cast<jclass>(jenv->NewGlobalRef(unpin_cls));
      jenv->DeleteLocalRef(unpin_cls);
      jenv->DeleteLocalRef(loader);
    };

    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
      std::thread dex_thread([vm, &load_helper_dex]() {
        JNIEnv* t_env = nullptr;
        if (vm->AttachCurrentThread(&t_env, nullptr) != JNI_OK || t_env == nullptr) return;
        load_helper_dex(t_env);
        vm->DetachCurrentThread();
      });
      dex_thread.join();
    } else {
      load_helper_dex(env);
    }

    if (st.unpin_class == nullptr) {
      degrade_java(outcome, load_fail_code ? load_fail_code : kDegradeDexLoad,
                   load_fail_reason ? load_fail_reason : "helper DEX load failed");
      return;
    }
  }

  jmethodID m_stage_a =
      env->GetStaticMethodID(st.unpin_class, "installStageA", "(Ljava/lang/String;)I");
  if (m_stage_a == nullptr || env->ExceptionCheck()) {
    clear_jni_exception(env);
    degrade_java(outcome, kDegradeStageA, "AxiomJavaUnpin.installStageA not found");
    return;
  }

  std::string pkg_str(package_name);
  jstring jpkg = env->NewStringUTF(pkg_str.c_str());
  jint installed = env->CallStaticIntMethod(st.unpin_class, m_stage_a, jpkg);
  env->DeleteLocalRef(jpkg);
  if (env->ExceptionCheck() || installed <= 0) {
    clear_jni_exception(env);
    degrade_java(outcome, kDegradeStageA, "Stage A installed 0 hooks");
    return;
  }

  if (outcome != nullptr) {
    outcome->java_status = LayerStatus::kOk;
  }
  JLOGI("Phase 2 Java/ART hooks active (Stage A groups=%d)", installed);
}

jclass get_java_unpin_class() {
  auto& st = jst();
  std::lock_guard<std::mutex> lock(st.mu);
  return st.unpin_class;
}

}  // namespace axiom
