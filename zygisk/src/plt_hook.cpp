#include "plt_hook.h"

#if defined(__ANDROID__)

#include <algorithm>
#include <android/log.h>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <mutex>
#include <sys/mman.h>
#include <unistd.h>

#include "xdl.h"

#ifdef AXIOM_DEBUG_LOGS
#define PLT_TAG "tls_plt"
#define PLT_LOGW(...) __android_log_print(ANDROID_LOG_WARN, PLT_TAG, __VA_ARGS__)
#else
#define PLT_LOGW(...) ((void)0)
#endif

#ifndef DT_ANDROID_REL
#define DT_ANDROID_REL 0x6000000F
#endif
#ifndef DT_ANDROID_RELSZ
#define DT_ANDROID_RELSZ 0x60000010
#endif
#ifndef DT_ANDROID_RELA
#define DT_ANDROID_RELA 0x60000011
#endif
#ifndef DT_ANDROID_RELASZ
#define DT_ANDROID_RELASZ 0x60000012
#endif

#if defined(__LP64__)
#define AXIOM_ELF_R_TYPE(i) ELF64_R_TYPE(i)
#define AXIOM_ELF_R_SYM(i) ELF64_R_SYM(i)
#else
#define AXIOM_ELF_R_TYPE(i) ELF32_R_TYPE(i)
#define AXIOM_ELF_R_SYM(i) ELF32_R_SYM(i)
#endif

namespace axiom {

namespace {

struct MapEntry {
  uintptr_t start = 0;
  uintptr_t end = 0;
  int prot = 0;
};

// Strict leaf mutex serializing /proc/self/maps snapshots with temporary RELRO
// mprotect(RW)->store->mprotect(orig) transitions across apply_plt_hooks_incremental
// and patch_pointer_slot so concurrent threads never race on page protections.
// Heap-allocated on first use to avoid .init_array / __cxa_atexit registrations.
std::mutex& patch_slot_mu() {
  static std::mutex* mu = new std::mutex();
  return *mu;
}

std::vector<MapEntry> scan_proc_maps_locked() {
  std::vector<MapEntry> entries;
  FILE* fp = std::fopen("/proc/self/maps", "r");
  if (fp == nullptr) return entries;

  char line[512];
  while (std::fgets(line, sizeof(line), fp) != nullptr) {
    unsigned long long start = 0, end = 0;
    char perms[8] = {0};
    if (std::sscanf(line, "%llx-%llx %4s", &start, &end, perms) == 3) {
      int prot = 0;
      if (perms[0] == 'r') prot |= PROT_READ;
      if (perms[1] == 'w') prot |= PROT_WRITE;
      if (perms[2] == 'x') prot |= PROT_EXEC;
      entries.push_back({static_cast<uintptr_t>(start), static_cast<uintptr_t>(end), prot});
    }
  }
  std::fclose(fp);
  std::sort(entries.begin(), entries.end(),
            [](const MapEntry& a, const MapEntry& b) { return a.start < b.start; });
  return entries;
}

std::vector<MapEntry> scan_proc_maps() {
  std::lock_guard<std::mutex> lock(patch_slot_mu());
  return scan_proc_maps_locked();
}

const MapEntry* find_map(const std::vector<MapEntry>& maps, uintptr_t addr) {
  auto it = std::upper_bound(
      maps.begin(), maps.end(), addr,
      [](uintptr_t a, const MapEntry& m) { return a < m.end; });
  if (it != maps.end() && addr >= it->start && addr < it->end) {
    return &(*it);
  }
  return nullptr;
}

bool is_readable_range(const std::vector<MapEntry>& maps, uintptr_t addr, size_t len) {
  if (addr == 0 || len == 0) return false;
  if (addr + len < addr) return false;
  const uintptr_t end = addr + len;
  uintptr_t cur = addr;
  while (cur < end) {
    const MapEntry* m = find_map(maps, cur);
    if (m == nullptr || (m->prot & PROT_READ) == 0) return false;
    if (m->end >= end) return true;
    cur = m->end;
  }
  return true;
}

uintptr_t self_module_base() {
  static uintptr_t base = []() -> uintptr_t {
    Dl_info info{};
    if (dladdr(reinterpret_cast<void*>(&self_module_base), &info) != 0 && info.dli_fbase != nullptr) {
      return reinterpret_cast<uintptr_t>(info.dli_fbase);
    }
    return 0;
  }();
  return base;
}

bool is_got_reloc_type(uint32_t type) {
#if defined(__aarch64__)
  return type == R_AARCH64_JUMP_SLOT || type == R_AARCH64_GLOB_DAT || type == R_AARCH64_ABS64;
#elif defined(__x86_64__)
  return type == R_X86_64_JUMP_SLOT || type == R_X86_64_GLOB_DAT || type == R_X86_64_64;
#elif defined(__arm__)
  return type == R_ARM_JUMP_SLOT || type == R_ARM_GLOB_DAT || type == R_ARM_ABS32;
#else
  (void)type;
  return false;
#endif
}

size_t get_page_size() {
  static size_t ps = []() -> size_t {
    long v = sysconf(_SC_PAGESIZE);
    return (v > 0) ? static_cast<size_t>(v) : 4096u;
  }();
  return ps;
}

bool patch_got_slot_locked(uintptr_t slot_addr,
                           void* proxy,
                           const std::vector<MapEntry>& maps) {
  const MapEntry* m = find_map(maps, slot_addr);
  if (m == nullptr || (m->prot & PROT_READ) == 0) return false;
  if (slot_addr + sizeof(void*) < slot_addr || slot_addr + sizeof(void*) > m->end) return false;

  const size_t ps = get_page_size();
  const uintptr_t page_start = slot_addr & ~(ps - 1);
  const uintptr_t page_end = (slot_addr + sizeof(void*) - 1) & ~(ps - 1);
  const size_t prot_len = (page_end - page_start) + ps;
  const bool need_mprotect = (m->prot & PROT_WRITE) == 0;
  if (need_mprotect) {
    if (mprotect(reinterpret_cast<void*>(page_start), prot_len, m->prot | PROT_WRITE) != 0) {
      return false;
    }
  }
  void** slot = reinterpret_cast<void**>(slot_addr);
  __atomic_store_n(slot, proxy, __ATOMIC_RELEASE);
  if (need_mprotect) {
    (void)mprotect(reinterpret_cast<void*>(page_start), prot_len, m->prot);
  }
  return true;
}

bool patch_got_slot(uintptr_t slot_addr,
                    void* proxy,
                    const std::vector<MapEntry>& maps) {
  std::lock_guard<std::mutex> lock(patch_slot_mu());
  return patch_got_slot_locked(slot_addr, proxy, maps);
}

struct SlebReader {
  const uint8_t* p = nullptr;
  const uint8_t* end = nullptr;

  bool read_sleb128(int64_t* out) {
    uint64_t result = 0;
    unsigned shift = 0;
    uint8_t byte = 0;
    do {
      if (p >= end || shift >= 64) return false;
      byte = *p++;
      result |= static_cast<uint64_t>(byte & 0x7Fu) << shift;
      shift += 7;
    } while ((byte & 0x80u) != 0);
    if (shift < 64 && (byte & 0x40u) != 0) {
      result |= (~0ULL << shift);
    }
    *out = static_cast<int64_t>(result);
    return true;
  }
};

struct LoadRange {
  uintptr_t start = 0;
  uintptr_t end = 0;
};

struct ElfContext {
  uintptr_t load_bias = 0;
  const char* caller_path = "";
  const ElfW(Sym)* symtab = nullptr;
  const char* strtab = nullptr;
  size_t strsz = 0;
  const std::vector<MapEntry>* maps = nullptr;
  const std::vector<LoadRange>* caller_load_ranges = nullptr;
  const std::vector<PltHookTarget>* targets = nullptr;
  PltPatchObserver observer = nullptr;
  void* observer_user_data = nullptr;
  PltSlotFilter filter = nullptr;
  void* filter_user_data = nullptr;
  size_t patched_count = 0;

  bool is_in_caller_dso(uintptr_t addr) const {
    if (caller_load_ranges == nullptr) return false;
    for (const auto& r : *caller_load_ranges) {
      if (addr >= r.start && addr < r.end) return true;
    }
    return false;
  }

  void handle_reloc(uintptr_t r_offset, uint32_t r_type, uint32_t sym_idx) {
    if (sym_idx == 0 || !is_got_reloc_type(r_type)) return;
    const uintptr_t sym_offset = static_cast<uintptr_t>(sym_idx) * sizeof(ElfW(Sym));
    const uintptr_t sym_base = reinterpret_cast<uintptr_t>(symtab);
    if (sym_offset / sizeof(ElfW(Sym)) != sym_idx || sym_base + sym_offset < sym_base) return;
    if (!is_readable_range(*maps, sym_base + sym_offset, sizeof(ElfW(Sym)))) return;
    uint32_t st_name = symtab[sym_idx].st_name;
    if (strsz > 0 && st_name >= strsz) return;
    const uintptr_t str_base = reinterpret_cast<uintptr_t>(strtab);
    const uintptr_t name_addr = str_base + st_name;
    if (name_addr < str_base) return;
    const MapEntry* name_map = find_map(*maps, name_addr);
    if (name_map == nullptr || (name_map->prot & PROT_READ) == 0) return;
    const size_t max_name_len =
        (strsz > 0) ? std::min<size_t>(strsz - st_name, name_map->end - name_addr)
                    : (name_map->end - name_addr);
    const char* name = strtab + st_name;
    if (std::memchr(name, '\0', max_name_len) == nullptr) return;

    for (const auto& t : *targets) {
      if (t.symbol_name == nullptr || t.resolve_proxy == nullptr) continue;
      if (std::strcmp(name, t.symbol_name) != 0) continue;

      uintptr_t slot_addr = load_bias + r_offset;
      const MapEntry* m = find_map(*maps, slot_addr);
      if (m == nullptr || (m->prot & PROT_READ) == 0 || slot_addr + sizeof(void*) > m->end) {
        return;
      }
      void* current = __atomic_load_n(reinterpret_cast<void**>(slot_addr), __ATOMIC_ACQUIRE);
      if (current == nullptr) return;
      if (filter != nullptr) {
        const bool is_self_dso = is_in_caller_dso(reinterpret_cast<uintptr_t>(current));
        if (!filter(caller_path, name, is_self_dso, filter_user_data)) {
          return;
        }
      }
      void* proxy = t.resolve_proxy(current, t.user_data);
      if (proxy == nullptr || proxy == current) return;
      if (patch_got_slot(slot_addr, proxy, *maps)) {
        ++patched_count;
        if (observer != nullptr) {
          observer(caller_path, name, observer_user_data);
        }
      }
      return;
    }
  }

  void process_android_packed(const uint8_t* data, size_t size, bool is_rela) {
    if (data == nullptr || size < 4) return;
    if (data[0] != 'A' || data[1] != 'P' || data[2] != 'S' || data[3] != '2') return;

    constexpr int64_t kGroupedByInfo = 1 << 0;
    constexpr int64_t kGroupedByOffsetDelta = 1 << 1;
    constexpr int64_t kGroupedByAddend = 1 << 2;
    constexpr int64_t kGroupHasAddend = 1 << 3;

    SlebReader r{data + 4, data + size};
    int64_t num_relocs = 0;
    int64_t reloc_offset = 0;
    if (!r.read_sleb128(&num_relocs) || !r.read_sleb128(&reloc_offset) || num_relocs < 0) return;

    int64_t processed = 0;
    while (processed < num_relocs) {
      int64_t group_size = 0;
      int64_t group_flags = 0;
      if (!r.read_sleb128(&group_size) || !r.read_sleb128(&group_flags) || group_size <= 0) return;

      int64_t group_offset_delta = 0;
      int64_t group_info = 0;
      if ((group_flags & kGroupedByOffsetDelta) != 0) {
        if (!r.read_sleb128(&group_offset_delta)) return;
      }
      if ((group_flags & kGroupedByInfo) != 0) {
        if (!r.read_sleb128(&group_info)) return;
      }
      if (is_rela && (group_flags & kGroupHasAddend) != 0 && (group_flags & kGroupedByAddend) != 0) {
        int64_t delta = 0;
        if (!r.read_sleb128(&delta)) return;
      }

      for (int64_t i = 0; i < group_size && processed < num_relocs; ++i, ++processed) {
        if ((group_flags & kGroupedByOffsetDelta) != 0) {
          reloc_offset += group_offset_delta;
        } else {
          int64_t delta = 0;
          if (!r.read_sleb128(&delta)) return;
          reloc_offset += delta;
        }

        int64_t r_info = group_info;
        if ((group_flags & kGroupedByInfo) == 0) {
          if (!r.read_sleb128(&r_info)) return;
        }

        if (is_rela && (group_flags & kGroupHasAddend) != 0 && (group_flags & kGroupedByAddend) == 0) {
          int64_t delta = 0;
          if (!r.read_sleb128(&delta)) return;
        }

        uint32_t r_type = static_cast<uint32_t>(AXIOM_ELF_R_TYPE(static_cast<ElfW(Xword)>(r_info)));
        uint32_t r_sym = static_cast<uint32_t>(AXIOM_ELF_R_SYM(static_cast<ElfW(Xword)>(r_info)));
        handle_reloc(static_cast<uintptr_t>(reloc_offset), r_type, r_sym);
      }
    }
  }
};

struct IterArg {
  const std::vector<PltHookTarget>* targets = nullptr;
  const std::vector<MapEntry>* maps = nullptr;
  std::unordered_set<uintptr_t>* already_patched = nullptr;
  uintptr_t self_base = 0;
  bool include_system_linker_callers = false;
  PltPatchObserver observer = nullptr;
  void* observer_user_data = nullptr;
  PltSlotFilter filter = nullptr;
  void* filter_user_data = nullptr;
  size_t total_patched = 0;
};

int iterate_elf_cb(struct dl_phdr_info* info, size_t /*size*/, void* data) {
  auto* arg = static_cast<IterArg*>(data);
  if (info == nullptr || info->dlpi_phdr == nullptr || info->dlpi_phnum == 0) return 0;

  uintptr_t load_bias = static_cast<uintptr_t>(info->dlpi_addr);
  const uintptr_t self_addr = reinterpret_cast<uintptr_t>(&self_module_base);
  // Find PT_DYNAMIC and actual ELF header base (smallest PT_LOAD vaddr + load_bias),
  // and skip our own module even if dladdr() is unavailable (e.g. unlinked by Zygisk).
  const ElfW(Dyn)* dynamic = nullptr;
  uintptr_t elf_base = 0;
  bool has_load = false;
  std::vector<LoadRange> caller_load_ranges;
  caller_load_ranges.reserve(4);
  for (size_t i = 0; i < info->dlpi_phnum; ++i) {
    const ElfW(Phdr)& ph = info->dlpi_phdr[i];
    if (ph.p_type == PT_LOAD) {
      uintptr_t seg_start = load_bias + static_cast<uintptr_t>(ph.p_vaddr);
      uintptr_t seg_end = seg_start + static_cast<uintptr_t>(ph.p_memsz);
      if (seg_end > seg_start) {
        if (self_addr >= seg_start && self_addr < seg_end) {
          return 0;
        }
        caller_load_ranges.push_back({seg_start, seg_end});
      }
      if (!has_load) {
        elf_base = seg_start;
        has_load = true;
      }
    } else if (ph.p_type == PT_DYNAMIC) {
      dynamic = reinterpret_cast<const ElfW(Dyn)*>(load_bias + static_cast<uintptr_t>(ph.p_vaddr));
    }
  }
  if (dynamic == nullptr || !has_load) return 0;
  if (arg->self_base != 0 && elf_base == arg->self_base) return 0;
  if (arg->already_patched != nullptr) {
    if (arg->already_patched->find(elf_base) != arg->already_patched->end()) return 0;
  }

  // Skip the dynamic linker itself and vdso.
  const char* name = info->dlpi_name ? info->dlpi_name : "";
  if (std::strstr(name, "linker64") != nullptr || std::strstr(name, "/linker") != nullptr ||
      std::strstr(name, "[vdso]") != nullptr) {
    return 0;
  }
  if (!arg->include_system_linker_callers &&
      (std::strstr(name, "libc.so") != nullptr || std::strstr(name, "libm.so") != nullptr)) {
    return 0;
  }

  // Ensure PT_DYNAMIC is inside a mapped readable range.
  const MapEntry* dyn_map = find_map(*arg->maps, reinterpret_cast<uintptr_t>(dynamic));
  if (dyn_map == nullptr || (dyn_map->prot & PROT_READ) == 0) return 0;

  ElfContext ctx{};
  ctx.load_bias = load_bias;
  ctx.caller_path = name;
  ctx.maps = arg->maps;
  ctx.caller_load_ranges = &caller_load_ranges;
  ctx.targets = arg->targets;
  ctx.observer = arg->observer;
  ctx.observer_user_data = arg->observer_user_data;
  ctx.filter = arg->filter;
  ctx.filter_user_data = arg->filter_user_data;

  uintptr_t jmprel = 0;
  size_t pltrelsz = 0;
  int64_t pltrel_type = 0;
  uintptr_t rela = 0;
  size_t relasz = 0;
  uintptr_t rel = 0;
  size_t relsz = 0;
  uintptr_t android_rela = 0;
  size_t android_relasz = 0;
  uintptr_t android_rel = 0;
  size_t android_relsz = 0;

  for (const ElfW(Dyn)* d = dynamic;
       reinterpret_cast<uintptr_t>(d) + sizeof(ElfW(Dyn)) <= dyn_map->end && d->d_tag != DT_NULL;
       ++d) {
    switch (d->d_tag) {
      case DT_SYMTAB:
        ctx.symtab = reinterpret_cast<const ElfW(Sym)*>(load_bias + d->d_un.d_ptr);
        break;
      case DT_STRTAB:
        ctx.strtab = reinterpret_cast<const char*>(load_bias + d->d_un.d_ptr);
        break;
      case DT_STRSZ:
        ctx.strsz = static_cast<size_t>(d->d_un.d_val);
        break;
      case DT_JMPREL:
        jmprel = load_bias + d->d_un.d_ptr;
        break;
      case DT_PLTRELSZ:
        pltrelsz = static_cast<size_t>(d->d_un.d_val);
        break;
      case DT_PLTREL:
        pltrel_type = static_cast<int64_t>(d->d_un.d_val);
        break;
      case DT_RELA:
        rela = load_bias + d->d_un.d_ptr;
        break;
      case DT_RELASZ:
        relasz = static_cast<size_t>(d->d_un.d_val);
        break;
      case DT_REL:
        rel = load_bias + d->d_un.d_ptr;
        break;
      case DT_RELSZ:
        relsz = static_cast<size_t>(d->d_un.d_val);
        break;
      case DT_ANDROID_RELA:
        android_rela = load_bias + d->d_un.d_ptr;
        break;
      case DT_ANDROID_RELASZ:
        android_relasz = static_cast<size_t>(d->d_un.d_val);
        break;
      case DT_ANDROID_REL:
        android_rel = load_bias + d->d_un.d_ptr;
        break;
      case DT_ANDROID_RELSZ:
        android_relsz = static_cast<size_t>(d->d_un.d_val);
        break;
      default:
        break;
    }
  }

  if (ctx.symtab == nullptr || ctx.strtab == nullptr) return 0;
  if (!is_readable_range(*arg->maps, reinterpret_cast<uintptr_t>(ctx.symtab), sizeof(ElfW(Sym))) ||
      !is_readable_range(*arg->maps, reinterpret_cast<uintptr_t>(ctx.strtab), 1)) {
    return 0;
  }

  auto walk_rela = [&](uintptr_t addr, size_t sz) {
    if (addr == 0 || sz < sizeof(ElfW(Rela)) || !is_readable_range(*arg->maps, addr, sz)) return;
    const auto* entries = reinterpret_cast<const ElfW(Rela)*>(addr);
    size_t count = sz / sizeof(ElfW(Rela));
    for (size_t i = 0; i < count; ++i) {
      ctx.handle_reloc(entries[i].r_offset,
                       static_cast<uint32_t>(AXIOM_ELF_R_TYPE(entries[i].r_info)),
                       static_cast<uint32_t>(AXIOM_ELF_R_SYM(entries[i].r_info)));
    }
  };
  auto walk_rel = [&](uintptr_t addr, size_t sz) {
    if (addr == 0 || sz < sizeof(ElfW(Rel)) || !is_readable_range(*arg->maps, addr, sz)) return;
    const auto* entries = reinterpret_cast<const ElfW(Rel)*>(addr);
    size_t count = sz / sizeof(ElfW(Rel));
    for (size_t i = 0; i < count; ++i) {
      ctx.handle_reloc(entries[i].r_offset,
                       static_cast<uint32_t>(AXIOM_ELF_R_TYPE(entries[i].r_info)),
                       static_cast<uint32_t>(AXIOM_ELF_R_SYM(entries[i].r_info)));
    }
  };

  if (jmprel != 0 && pltrelsz > 0) {
    if (pltrel_type == DT_RELA) {
      walk_rela(jmprel, pltrelsz);
    } else if (pltrel_type == DT_REL) {
      walk_rel(jmprel, pltrelsz);
    }
  }
  walk_rela(rela, relasz);
  walk_rel(rel, relsz);
  if (android_rela != 0 && android_relasz > 0 &&
      is_readable_range(*arg->maps, android_rela, android_relasz)) {
    ctx.process_android_packed(reinterpret_cast<const uint8_t*>(android_rela), android_relasz, true);
  }
  if (android_rel != 0 && android_relsz > 0 &&
      is_readable_range(*arg->maps, android_rel, android_relsz)) {
    ctx.process_android_packed(reinterpret_cast<const uint8_t*>(android_rel), android_relsz, false);
  }

  if (arg->already_patched != nullptr) {
    arg->already_patched->insert(elf_base);
  }
  arg->total_patched += ctx.patched_count;
  return 0;
}

}  // namespace

size_t apply_plt_hooks_incremental(const std::vector<PltHookTarget>& targets,
                                   std::unordered_set<uintptr_t>* already_patched,
                                   bool include_system_linker_callers,
                                   PltPatchObserver observer,
                                   void* observer_user_data,
                                   PltSlotFilter filter,
                                   void* filter_user_data) {
  std::vector<MapEntry> maps = scan_proc_maps();
  if (maps.empty()) {
    PLT_LOGW("Failed to scan /proc/self/maps");
    return 0;
  }
  IterArg arg{};
  arg.targets = &targets;
  arg.maps = &maps;
  arg.already_patched = already_patched;
  arg.self_base = self_module_base();
  arg.include_system_linker_callers = include_system_linker_callers;
  arg.observer = observer;
  arg.observer_user_data = observer_user_data;
  arg.filter = filter;
  arg.filter_user_data = filter_user_data;

  xdl_iterate_phdr(&iterate_elf_cb, &arg, XDL_DEFAULT);
  return arg.total_patched;
}

bool patch_pointer_slot(uintptr_t slot_addr, void* new_value) {
  std::lock_guard<std::mutex> lock(patch_slot_mu());
  std::vector<MapEntry> maps = scan_proc_maps_locked();
  if (maps.empty()) return false;
  return patch_got_slot_locked(slot_addr, new_value, maps);
}

std::unordered_set<uintptr_t> collect_loaded_elf_bases() {
  std::unordered_set<uintptr_t> bases;
  auto cb = [](struct dl_phdr_info* info, size_t /*size*/, void* data) -> int {
    if (info == nullptr || info->dlpi_phdr == nullptr || info->dlpi_phnum == 0) return 0;
    auto* out = static_cast<std::unordered_set<uintptr_t>*>(data);
    uintptr_t load_bias = static_cast<uintptr_t>(info->dlpi_addr);
    if (load_bias != 0) {
      out->insert(load_bias);
    }
    for (size_t i = 0; i < info->dlpi_phnum; ++i) {
      const ElfW(Phdr)& ph = info->dlpi_phdr[i];
      if (ph.p_type == PT_LOAD) {
        out->insert(load_bias + static_cast<uintptr_t>(ph.p_vaddr));
        break;
      }
    }
    return 0;
  };
  xdl_iterate_phdr(cb, &bases, XDL_DEFAULT);
  return bases;
}

}  // namespace axiom

#endif  // __ANDROID__
