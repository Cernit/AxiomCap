#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace axiom {

struct InlinePatchPlan {
  bool ok = false;
  size_t patch_len = 0;            // Number of bytes overwritten at target (16 on arm64, >=14 on x86_64)
  std::vector<uint8_t> patch;      // Bytes written at target function entry
  std::vector<uint8_t> trampoline; // Executable trampoline returning to target + patch_len
};

// Parses the token list after "VmFlags:" in /proc/self/smaps. Every whitespace character,
// including the trailing newline emitted by procfs, must advance the parser.
bool vm_flags_have_bti(const char* flags);

// Pure C++ instruction decoders & trampoline builders (host unit-testable on any architecture).
// When `preserve_bti_landing_pad` is true on ARM64, emits a 20-byte BTI-safe patch starting with
// `BTI c` (for PROT_BTI code pages invoked via indirect BLR); otherwise emits a 16-byte patch.
// Trampoline return jumps always use `RET X16` (BTYPE=00) so landing at target+patch_len is BTI-safe.
InlinePatchPlan build_arm64_inline_plan(uint64_t target_addr,
                                        const uint8_t* target_code,
                                        size_t code_len,
                                        uint64_t proxy_addr,
                                        bool preserve_bti_landing_pad = false);

InlinePatchPlan build_x86_64_inline_plan(uint64_t target_addr,
                                         const uint8_t* target_code,
                                         size_t code_len,
                                         uint64_t proxy_addr);

#if defined(__ANDROID__) && (defined(__aarch64__) || defined(__x86_64__))
// Installs a one-shot fail-closed inline trampoline at `target_addr` during dlopen.
// On success returns true and writes the callable original trampoline address to `*orig_out`.
bool install_inline_hook_64(void* target_addr, void* proxy_addr, void** orig_out);
#endif

}  // namespace axiom
