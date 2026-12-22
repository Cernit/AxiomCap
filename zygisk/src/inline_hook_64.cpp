#include "inline_hook_64.h"

#if defined(__ANDROID__) && (defined(__aarch64__) || defined(__x86_64__))

#include <android/log.h>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <sys/mman.h>
#include <unistd.h>

#if defined(__aarch64__) && !defined(PROT_BTI)
#define PROT_BTI 0x10
#endif

#define IH_TAG "AxiomInline64"
#define IH_LOGI(...) __android_log_print(ANDROID_LOG_INFO, IH_TAG, __VA_ARGS__)
#define IH_LOGW(...) __android_log_print(ANDROID_LOG_WARN, IH_TAG, __VA_ARGS__)

namespace axiom {

namespace {

std::mutex g_inline_mu;

size_t get_page_size() {
  long ps = sysconf(_SC_PAGESIZE);
  return (ps > 0) ? static_cast<size_t>(ps) : 4096u;
}

#if defined(__aarch64__)
// Checks /proc/self/smaps for the VMA containing `addr` to see if hardware BTI (VmFlags: ... bt)
// is active on the target code page.
bool is_arm64_bti_page(uintptr_t addr) {
  FILE* fp = std::fopen("/proc/self/smaps", "r");
  if (fp == nullptr) return false;

  bool in_target_vma = false;
  bool has_bti = false;
  char line[512];
  while (std::fgets(line, sizeof(line), fp) != nullptr) {
    unsigned long long start = 0, end = 0;
    char perms[8] = {0};
    if (std::sscanf(line, "%llx-%llx %4s", &start, &end, perms) == 3 &&
        std::strchr(line, '-') != nullptr && line[0] != 'V') {
      if (in_target_vma) break;
      in_target_vma = (addr >= static_cast<uintptr_t>(start) && addr < static_cast<uintptr_t>(end));
      continue;
    }
    if (in_target_vma && std::strncmp(line, "VmFlags:", 8) == 0) {
      const char* p = line + 8;
      while (*p != '\0') {
        while (*p == ' ' || *p == '\t') ++p;
        if (p[0] == 'b' && p[1] == 't' &&
            (p[2] == ' ' || p[2] == '\t' || p[2] == '\n' || p[2] == '\r' || p[2] == '\0')) {
          has_bti = true;
          break;
        }
        while (*p != '\0' && *p != ' ' && *p != '\t' && *p != '\n' && *p != '\r') ++p;
      }
      break;
    }
  }
  std::fclose(fp);
  return has_bti;
}
#endif

}  // namespace

bool install_inline_hook_64(void* target_addr, void* proxy_addr, void** orig_out) {
  if (target_addr == nullptr || proxy_addr == nullptr || orig_out == nullptr) {
    return false;
  }
  *orig_out = nullptr;

  std::lock_guard<std::mutex> lock(g_inline_mu);

  const uint64_t target_u64 = reinterpret_cast<uint64_t>(target_addr);
  const uint64_t proxy_u64 = reinterpret_cast<uint64_t>(proxy_addr);
  const uint8_t* code_ptr = reinterpret_cast<const uint8_t*>(target_addr);

  // Read up to 32 bytes safely (target_addr is in a loaded PT_LOAD PF_X segment).
#if defined(__aarch64__)
  const bool bti_page = is_arm64_bti_page(reinterpret_cast<uintptr_t>(target_addr));
  InlinePatchPlan plan = build_arm64_inline_plan(target_u64, code_ptr, 32, proxy_u64, bti_page);
#elif defined(__x86_64__)
  InlinePatchPlan plan = build_x86_64_inline_plan(target_u64, code_ptr, 32, proxy_u64);
#endif

  if (!plan.ok || plan.patch.size() != plan.patch_len || plan.trampoline.empty()) {
    IH_LOGW("Refusing to patch %p: prologue instruction unsupported (fail-closed)", target_addr);
    return false;
  }

  const size_t page_size = get_page_size();
  // Allocate an isolated page for the trampoline (W^X: RW -> copy -> RX).
  void* tramp_mem = mmap(nullptr, page_size, PROT_READ | PROT_WRITE,
                         MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (tramp_mem == MAP_FAILED) {
    IH_LOGW("mmap trampoline page failed");
    return false;
  }
  if (plan.trampoline.size() > page_size) {
    munmap(tramp_mem, page_size);
    return false;
  }
  std::memcpy(tramp_mem, plan.trampoline.data(), plan.trampoline.size());
  if (mprotect(tramp_mem, page_size, PROT_READ | PROT_EXEC) != 0) {
    IH_LOGW("mprotect(RX) on trampoline page failed");
    munmap(tramp_mem, page_size);
    return false;
  }
  __builtin___clear_cache(static_cast<char*>(tramp_mem),
                          static_cast<char*>(tramp_mem) + plan.trampoline.size());

  // Make target code pages writable temporarily, patch, flush icache, restore original RX (+BTI).
  uintptr_t page_start = reinterpret_cast<uintptr_t>(target_addr) & ~(page_size - 1);
  uintptr_t patch_end = reinterpret_cast<uintptr_t>(target_addr) + plan.patch_len;
  size_t protect_len = ((patch_end - page_start + page_size - 1) / page_size) * page_size;

  int restore_prot = PROT_READ | PROT_EXEC;
#if defined(__aarch64__)
  if (bti_page) restore_prot |= PROT_BTI;
#endif

  if (mprotect(reinterpret_cast<void*>(page_start), protect_len,
               restore_prot | PROT_WRITE) != 0) {
    IH_LOGW("mprotect(RWX) on target %p failed", target_addr);
    munmap(tramp_mem, page_size);
    return false;
  }

  std::memcpy(target_addr, plan.patch.data(), plan.patch_len);
  __builtin___clear_cache(static_cast<char*>(target_addr),
                          static_cast<char*>(target_addr) + plan.patch_len);

  (void)mprotect(reinterpret_cast<void*>(page_start), protect_len, restore_prot);

  *orig_out = tramp_mem;
  IH_LOGI("Installed 64-bit inline trampoline at %p (len=%zu, tramp=%p)",
          target_addr, plan.patch_len, tramp_mem);
  return true;
}

}  // namespace axiom

#endif  // __ANDROID__ && (__aarch64__ || __x86_64__)
