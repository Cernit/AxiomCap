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

struct StaticTlsScanResult {
  bool unique_match = false;
  uint64_t func_vaddr = 0;
  size_t candidate_count = 0;
};

// Pure C++ host-testable 64-bit static BoringSSL verify function scanners.
// Locates `ssl_crypto_x509_session_verify_cert_chain` via unique adjacent
// xrefs to "ssl_client" and "ssl_server" (+ optional "ssl_x509.cc" disambiguator).
StaticTlsScanResult scan_arm64_static_boringssl(const std::vector<ScanRegion>& exec_regions,
                                                const std::vector<ScanRegion>& ro_regions);

StaticTlsScanResult scan_x86_64_static_boringssl(const std::vector<ScanRegion>& exec_regions,
                                                 const std::vector<ScanRegion>& ro_regions);

#if defined(__ANDROID__)
// Scans loaded non-system 64-bit libraries (or newly dlopen'd libraries) for static BoringSSL
// verify entrypoints and installs fail-closed 64-bit inline trampolines.
// Returns count of newly hooked libraries (>= 0), or -1 if unsupported ABI.
int scan_and_hook_static_boringssl();
#endif

}  // namespace axiom
