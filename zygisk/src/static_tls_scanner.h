#pragma once

#include <cstddef>
#include <cstdint>
#include <unordered_set>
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

enum class ConscryptJniMethodKind {
  kGet0PeerCertificates = 0,
  kGetSignedCertTimestampList = 1,
  kGetOcspResponse = 2,
  kSslCtxNew = 3,
};

struct ConscryptJniMethodHit {
  ConscryptJniMethodKind kind = ConscryptJniMethodKind::kGet0PeerCertificates;
  uint64_t fn_ptr_slot_vaddr = 0;
  uint64_t orig_fn_vaddr = 0;
};

// Pure C++ host-testable 64-bit static BoringSSL verify function scanners.
// Locates `ssl_crypto_x509_session_verify_cert_chain` via unique adjacent
// xrefs to "ssl_client" and "ssl_server" (+ optional "ssl_x509.cc" disambiguator).
StaticTlsScanResult scan_arm64_static_boringssl(const std::vector<ScanRegion>& exec_regions,
                                                const std::vector<ScanRegion>& ro_regions);

StaticTlsScanResult scan_x86_64_static_boringssl(const std::vector<ScanRegion>& exec_regions,
                                                 const std::vector<ScanRegion>& ro_regions);

// Pure C++ host-testable scanner for static JNINativeMethod tables inside bundled
// org.conscrypt / GMS ProviderInstaller Conscrypt shared libraries.
std::vector<ConscryptJniMethodHit> scan_conscrypt_jni_method_table(
    const std::vector<ScanRegion>& data_regions,
    const std::vector<ScanRegion>& ro_regions,
    const std::vector<ScanRegion>& exec_regions,
    size_t ptr_size = sizeof(void*));

#if defined(__ANDROID__)
// Scans loaded non-system 64-bit libraries (or newly dlopen'd libraries) for static BoringSSL
// verify entrypoints and installs fail-closed 64-bit inline trampolines.
// Returns count of newly hooked libraries (>= 0), or -1 if unsupported ABI.
int scan_and_hook_static_boringssl();

// Removes unloaded base addresses from the scanned cache so dlclose+dlopen reloads are re-scanned.
void prune_unloaded_static_tls_fbases(const std::unordered_set<uintptr_t>& live_bases);
#endif

}  // namespace axiom
