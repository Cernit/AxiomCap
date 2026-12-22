#include "dl_monitor.h"

#if defined(__ANDROID__)

#include <android/dlext.h>
#include <android/log.h>
#include <atomic>
#include <dlfcn.h>
#include <mutex>
#include <unordered_set>
#include <vector>

#include "plt_hook.h"

#define DL_TAG "AxiomDlMon"
#define DL_LOGI(...) __android_log_print(ANDROID_LOG_INFO, DL_TAG, __VA_ARGS__)

namespace axiom {

namespace {

using FnDlopen = void* (*)(const char* filename, int flags);
using FnAndroidDlopenExt = void* (*)(const char* filename, int flags, const android_dlextinfo* extinfo);
using FnLoaderDlopen = void* (*)(const char* filename, int flags, const void* caller_addr);
using FnLoaderAndroidDlopenExt = void* (*)(const char* filename,
                                           int flags,
                                           const android_dlextinfo* extinfo,
                                           const void* caller_addr);
using FnDlclose = int (*)(void* handle);

std::atomic<FnDlopen> g_orig_dlopen{nullptr};
std::atomic<FnAndroidDlopenExt> g_orig_android_dlopen_ext{nullptr};
std::atomic<FnLoaderDlopen> g_orig_loader_dlopen{nullptr};
std::atomic<FnLoaderAndroidDlopenExt> g_orig_loader_android_dlopen_ext{nullptr};
std::atomic<FnDlclose> g_orig_dlclose{nullptr};
std::atomic<DlopenNotifyCb> g_notify_cb{nullptr};
std::atomic<DlcloseNotifyCb> g_close_cb{nullptr};

thread_local int g_reentry_depth = 0;

std::mutex g_dl_mu;
std::unordered_set<uintptr_t> g_dl_patched;

void hook_dlopen_callers();

void notify_if_top_level(void* handle) {
  if (handle == nullptr || g_reentry_depth > 1) return;
  hook_dlopen_callers();
  DlopenNotifyCb cb = g_notify_cb.load(std::memory_order_acquire);
  if (cb != nullptr) {
    cb();
  }
}

void notify_close_if_top_level(int rc) {
  if (rc != 0 || g_reentry_depth > 1) return;
  std::unordered_set<uintptr_t> live = collect_loaded_elf_bases();
  {
    std::lock_guard<std::mutex> lock(g_dl_mu);
    for (auto it = g_dl_patched.begin(); it != g_dl_patched.end();) {
      if (live.find(*it) == live.end()) {
        it = g_dl_patched.erase(it);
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

void* proxy_dlopen(const char* filename, int flags) {
  FnDlopen orig = g_orig_dlopen.load(std::memory_order_acquire);
  if (orig == nullptr) orig = &dlopen;
  ++g_reentry_depth;
  void* h = orig(filename, flags);
  notify_if_top_level(h);
  --g_reentry_depth;
  return h;
}

void* proxy_android_dlopen_ext(const char* filename, int flags, const android_dlextinfo* extinfo) {
  FnAndroidDlopenExt orig = g_orig_android_dlopen_ext.load(std::memory_order_acquire);
  if (orig == nullptr) orig = &android_dlopen_ext;
  ++g_reentry_depth;
  void* h = orig(filename, flags, extinfo);
  notify_if_top_level(h);
  --g_reentry_depth;
  return h;
}

void* proxy_loader_dlopen(const char* filename, int flags, const void* caller_addr) {
  FnLoaderDlopen orig = g_orig_loader_dlopen.load(std::memory_order_acquire);
  if (orig == nullptr) return dlopen(filename, flags);
  ++g_reentry_depth;
  void* h = orig(filename, flags, caller_addr);
  notify_if_top_level(h);
  --g_reentry_depth;
  return h;
}

void* proxy_loader_android_dlopen_ext(const char* filename,
                                      int flags,
                                      const android_dlextinfo* extinfo,
                                      const void* caller_addr) {
  FnLoaderAndroidDlopenExt orig = g_orig_loader_android_dlopen_ext.load(std::memory_order_acquire);
  if (orig == nullptr) return android_dlopen_ext(filename, flags, extinfo);
  ++g_reentry_depth;
  void* h = orig(filename, flags, extinfo, caller_addr);
  notify_if_top_level(h);
  --g_reentry_depth;
  return h;
}

int proxy_dlclose(void* handle) {
  FnDlclose orig = g_orig_dlclose.load(std::memory_order_acquire);
  if (orig == nullptr) orig = &dlclose;
  ++g_reentry_depth;
  int rc = orig(handle);
  notify_close_if_top_level(rc);
  --g_reentry_depth;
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

void hook_dlopen_callers() {
  std::lock_guard<std::mutex> lock(g_dl_mu);
  std::vector<PltHookTarget> targets = {
      {"dlopen", &resolve_single_orig<FnDlopen, &proxy_dlopen>, &g_orig_dlopen},
      {"android_dlopen_ext",
       &resolve_single_orig<FnAndroidDlopenExt, &proxy_android_dlopen_ext>,
       &g_orig_android_dlopen_ext},
      {"__loader_dlopen",
       &resolve_single_orig<FnLoaderDlopen, &proxy_loader_dlopen>,
       &g_orig_loader_dlopen},
      {"__loader_android_dlopen_ext",
       &resolve_single_orig<FnLoaderAndroidDlopenExt, &proxy_loader_android_dlopen_ext>,
       &g_orig_loader_android_dlopen_ext},
      {"dlclose", &resolve_single_orig<FnDlclose, &proxy_dlclose>, &g_orig_dlclose},
  };
  size_t n = apply_plt_hooks_incremental(targets, &g_dl_patched, true);
  if (n > 0) {
    DL_LOGI("Installed %zu dlopen/dlclose PLT monitor hooks", n);
  }
}

}  // namespace

void install_dl_monitor(DlopenNotifyCb on_new_library, DlcloseNotifyCb on_close_library) {
  g_notify_cb.store(on_new_library, std::memory_order_release);
  g_close_cb.store(on_close_library, std::memory_order_release);
  hook_dlopen_callers();
}

}  // namespace axiom

#endif  // __ANDROID__
