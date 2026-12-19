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

#if defined(__ANDROID__)
// Applies PLT/GOT hooks across all currently loaded ELF shared objects whose base
// address is not in `already_patched` (and skips our own module).
// Newly processed base addresses are added to `already_patched`.
// Returns the number of GOT slots patched.
size_t apply_plt_hooks_incremental(const std::vector<PltHookTarget>& targets,
                                   std::unordered_set<uintptr_t>* already_patched,
                                   bool include_system_linker_callers);
#endif

}  // namespace axiom
