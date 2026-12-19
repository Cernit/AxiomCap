#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace axiom {

struct ScanRegion {
  const uint8_t* data = nullptr;
  size_t size = 0;
  uint64_t vaddr = 0;
};

struct FlutterScanResult {
  bool unique_match = false;
  size_t candidate_count = 0;
  uint64_t func_vaddr = 0;
};

// Pure-C++ ARM64 scanner for BoringSSL's ssl_crypto_x509_session_verify_cert_chain.
// Locates exact NUL-terminated "ssl_client" and "ssl_server" strings in read-only segments,
// finds ARM64 ADRP+ADD cross-references within a single function window, walks back to the
// function prologue, and succeeds ONLY when there is strictly 1 unambiguous candidate.
FlutterScanResult scan_arm64_flutter_verify(const std::vector<ScanRegion>& exec_regions,
                                            const std::vector<ScanRegion>& ro_regions);

#if defined(__ANDROID__)
// Attempts to locate and inline-hook ssl_crypto_x509_session_verify_cert_chain inside libflutter.so.
// Returns:
//   1 = hooked (or already hooked)
//   0 = libflutter.so not loaded in process yet
//  -1 = libflutter.so loaded, but pattern not uniquely matched or inline hook failed (degraded)
int try_hook_flutter_if_loaded();
#endif

}  // namespace axiom
