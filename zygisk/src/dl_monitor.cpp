#include "dl_monitor.h"

#if defined(__ANDROID__)

#include <android/dlext.h>
#include <android/log.h>
#include <atomic>
#include <mutex>
#include <unordered_set>
#include <vector>

#include "plt_hook.h"
#include "pthread_tls_slot.h"
#include "xdl.h"

#ifdef AXIOM_DEBUG_LOGS
#define DL_TAG "tls_dl"
#define DL_LOGI(...) __android_log_print(ANDROID_LOG_INFO, DL_TAG, __VA_ARGS__)
#define DL_LOGW(...) __android_log_print(ANDROID_LOG_WARN, DL_TAG, __VA_ARGS__)
#else
#define DL_LOGI(...) ((void)0)
#define DL_LOGW(...) ((void)0)
#endif

namespace axiom {

namespace {

#if defined(__LP64__)
constexpr const char* kLinkerBasename = "linker64";
#else
constexpr const char* kLinkerBasename = "linker";
#endif

using FnLoaderDlopen = void* (*)(const char* filename, int flags, const void* caller_addr);
using FnLoaderAndroidDlopenExt = void* (*)(const char* filename,
                                           int flags,
                                           const android_dlextinfo* extinfo,
                                           const void* caller_addr);
using FnLoaderDlclose = int (*)(void* handle);

// Original GOT targets captured when patching libdl / __loader_* callers.
// Preserving the existing GOT target allows clean chaining with hooks installed before us.
std::atomic<FnLoaderDlopen> g_orig_loader_dlopen{nullptr};
std::atomic<FnLoaderAndroidDlopenExt> g_orig_loader_android_dlopen_ext{nullptr};
std::atomic<FnLoaderDlclose> g_orig_loader_dlclose{nullptr};

// Pre-resolved direct linker symbols via xDL (from AT_BASE), avoiding RTLD_DEFAULT
// namespace visibility issues and never clobbering thread-local dlerror().
std::atomic<FnLoaderDlopen> g_fallback_loader_dlopen{nullptr};
std::atomic<FnLoaderAndroidDlopenExt> g_fallback_loader_android_dlopen_ext{nullptr};
std::atomic<FnLoaderDlclose> g_fallback_loader_dlclose{nullptr};

std::atomic<DlopenNotifyCb> g_notify_cb{nullptr};
std::atomic<DlcloseNotifyCb> g_close_cb{nullptr};

LazyPthreadTlsSlot g_reentry_depth;

struct DlMonitorState {
  std::mutex mu;
  std::unordered_set<uintptr_t> patched;
};

DlMonitorState& dl_state() {
  static DlMonitorState* instance = new DlMonitorState();
  return *instance;
}

size_t hook_dlopen_callers();

void preresolve_linker_symbols() {
  void* handle = xdl_open(kLinkerBasename, XDL_DEFAULT);
  if (handle == nullptr) {
    DL_LOGW("Failed to open %s via xDL for __loader_* pre-resolution", kLinkerBasename);
    return;
  }
  auto resolve = [handle](const char* name) -> void* {
    void* sym = xdl_sym(handle, name, nullptr);
    if (sym == nullptr) sym = xdl_dsym(handle, name, nullptr);
    return sym;
  };
  if (void* p = resolve("__loader_dlopen")) {
    FnLoaderDlopen expected = nullptr;
    g_fallback_loader_dlopen.compare_exchange_strong(
        expected, reinterpret_cast<FnLoaderDlopen>(p), std::memory_order_acq_rel);
  }
  if (void* p = resolve("__loader_android_dlopen_ext")) {
    FnLoaderAndroidDlopenExt expected = nullptr;
    g_fallback_loader_android_dlopen_ext.compare_exchange_strong(
        expected, reinterpret_cast<FnLoaderAndroidDlopenExt>(p), std::memory_order_acq_rel);
  }
  if (void* p = resolve("__loader_dlclose")) {
    FnLoaderDlclose expected = nullptr;
    g_fallback_loader_dlclose.compare_exchange_strong(
        expected, reinterpret_cast<FnLoaderDlclose>(p), std::memory_order_acq_rel);
  }
  xdl_close(handle);
}

void notify_if_top_level(void* handle) {
  if (handle == nullptr || g_reentry_depth.get_int() > 1) return;
  (void)hook_dlopen_callers();
  DlopenNotifyCb cb = g_notify_cb.load(std::memory_order_acquire);
  if (cb != nullptr) {
    cb();
  }
}

void notify_close_if_top_level(int rc) {
  if (rc != 0 || g_reentry_depth.get_int() > 1) return;
  std::unordered_set<uintptr_t> live = collect_loaded_elf_bases();
  {
    auto& st = dl_state();
    std::lock_guard<std::mutex> lock(st.mu);
    for (auto it = st.patched.begin(); it != st.patched.end();) {
      if (live.find(*it) == live.end()) {
        it = st.patched.erase(it);
      } else {
        ++it;
      }
    }
  }
  DlcloseNotifyCb cb = g_close_cb.load(std::memory_order_acquire);
  if (cb != nullptr) {
    cb();
  }
}

void* proxy_loader_dlopen(const char* filename, int flags, const void* caller_addr) {
  FnLoaderDlopen orig = g_orig_loader_dlopen.load(std::memory_order_acquire);
  if (orig == nullptr) {
    orig = g_fallback_loader_dlopen.load(std::memory_order_acquire);
  }
  if (orig == nullptr) return nullptr;
  int depth = g_reentry_depth.get_int() + 1;
  g_reentry_depth.set_int(depth);
  void* h = orig(filename, flags, caller_addr);
  if (filename != nullptr) {
    notify_if_top_level(h);
  }
  g_reentry_depth.set_int(depth - 1);
  return h;
}

void* proxy_loader_android_dlopen_ext(const char* filename,
                                      int flags,
                                      const android_dlextinfo* extinfo,
                                      const void* caller_addr) {
  FnLoaderAndroidDlopenExt orig = g_orig_loader_android_dlopen_ext.load(std::memory_order_acquire);
  if (orig == nullptr) {
    orig = g_fallback_loader_android_dlopen_ext.load(std::memory_order_acquire);
  }
  if (orig == nullptr) return nullptr;
  int depth = g_reentry_depth.get_int() + 1;
  g_reentry_depth.set_int(depth);
  void* h = orig(filename, flags, extinfo, caller_addr);
  notify_if_top_level(h);
  g_reentry_depth.set_int(depth - 1);
  return h;
}

int proxy_loader_dlclose(void* handle) {
  FnLoaderDlclose orig = g_orig_loader_dlclose.load(std::memory_order_acquire);
  if (orig == nullptr) {
    orig = g_fallback_loader_dlclose.load(std::memory_order_acquire);
  }
  if (orig == nullptr) return -1;
  int depth = g_reentry_depth.get_int() + 1;
  g_reentry_depth.set_int(depth);
  int rc = orig(handle);
  notify_close_if_top_level(rc);
  g_reentry_depth.set_int(depth - 1);
  return rc;
}

template <typename Fn, Fn Proxy>
void* resolve_single_orig(void* orig_fn, void* user_data) {
  if (orig_fn == reinterpret_cast<void*>(Proxy)) return nullptr;
  auto* slot = static_cast<std::atomic<Fn>*>(user_data);
  Fn expected = nullptr;
  slot->compare_exchange_strong(expected, reinterpret_cast<Fn>(orig_fn), std::memory_order_acq_rel);
  return reinterpret_cast<void*>(Proxy);
}

size_t hook_dlopen_callers() {
  auto& st = dl_state();
  std::lock_guard<std::mutex> lock(st.mu);
  // On Android 10+ (minSdk 29), bionic's libdl.so implements dlopen(), android_dlopen_ext(),
  // and dlclose() as thin wrappers that capture __builtin_return_address(0) from the real
  // caller and invoke linker's __loader_dlopen / __loader_android_dlopen_ext / __loader_dlclose
  // via PLT/GOT. Hooking only the __loader_* layer preserves authentic caller_addr linker
  // namespace attribution for vendor/system/app libraries (e.g. Adreno GL driver loading
  // libllvm-qgl.so), avoids patching vendor GOTs, and keeps third-party hook chains intact.
  std::vector<PltHookTarget> targets = {
      {"__loader_dlopen",
       &resolve_single_orig<FnLoaderDlopen, &proxy_loader_dlopen>,
       &g_orig_loader_dlopen},
      {"__loader_android_dlopen_ext",
       &resolve_single_orig<FnLoaderAndroidDlopenExt, &proxy_loader_android_dlopen_ext>,
       &g_orig_loader_android_dlopen_ext},
      {"__loader_dlclose",
       &resolve_single_orig<FnLoaderDlclose, &proxy_loader_dlclose>,
       &g_orig_loader_dlclose},
  };
  size_t n = apply_plt_hooks_incremental(targets, &st.patched, true);
  if (n > 0) {
    DL_LOGI("Installed %zu __loader_dlopen/dlclose PLT monitor hooks", n);
  }
  return n;
}

}  // namespace

void install_dl_monitor(DlopenNotifyCb on_new_library, DlcloseNotifyCb on_close_library) {
  g_notify_cb.store(on_new_library, std::memory_order_release);
  g_close_cb.store(on_close_library, std::memory_order_release);
  preresolve_linker_symbols();
  size_t n = hook_dlopen_callers();
  if (n == 0) {
    DL_LOGW("No __loader_dlopen/dlclose PLT slots hooked; dynamic library monitoring inactive");
  }
}

}  // namespace axiom

#endif  // __ANDROID__
