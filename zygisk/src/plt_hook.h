#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_set>
#include <vector>

#if defined(__ANDROID__)
#include <sys/types.h>
#endif

namespace axiom {

struct PltHookTarget {
  const char* symbol_name = nullptr;
  // Called with the existing GOT entry value `orig_fn`.
  // Returns the proxy function pointer to install, or nullptr to skip.
  void* (*resolve_proxy)(void* orig_fn, void* user_data) = nullptr;
  void* user_data = nullptr;
};

using PltPatchObserver = void (*)(const char* caller_path, const char* symbol_name, void* user_data);
using PltSlotFilter = bool (*)(const char* caller_path,
                               const char* symbol_name,
                               bool is_self_dso,
                               void* user_data);

#if defined(__ANDROID__)
// Applies PLT/GOT hooks across all currently loaded ELF shared objects whose base
// address is not in `already_patched` (and skips our own module).
// Newly processed base addresses are added to `already_patched`.
// When `filter` is provided, a slot is skipped whenever `filter(...)` returns false.
// Returns the number of GOT slots patched.
size_t apply_plt_hooks_incremental(const std::vector<PltHookTarget>& targets,
                                   std::unordered_set<uintptr_t>* already_patched,
                                   bool include_system_linker_callers,
                                   PltPatchObserver observer = nullptr,
                                   void* observer_user_data = nullptr,
                                   PltSlotFilter filter = nullptr,
                                   void* filter_user_data = nullptr);

// Atomically patches a single pointer-sized slot (e.g., GOT or RELRO JNINativeMethod.fnPtr),
// temporarily adding PROT_WRITE if needed and restoring original page protections.
bool patch_pointer_slot(uintptr_t slot_addr, void* new_value);

// Collects the ELF base addresses (first PT_LOAD vaddr + load_bias) of all currently mapped DSOs.
std::unordered_set<uintptr_t> collect_loaded_elf_bases();
#endif

}  // namespace axiom
