#pragma once

#include <cstddef>
#include <cstdint>

namespace axiom {

inline constexpr uint32_t kModuleVersionCode = 210;
inline constexpr uint32_t kIpcMagic = 0x41585550U;  // 'AXUP'
inline constexpr uint16_t kIpcVersion = 1;
inline constexpr uint32_t kIpcMaxPayload = 16384;
inline constexpr int kIpcTimeoutMs = 1000;

inline constexpr size_t kMaxConfigSize = 32768;
inline constexpr size_t kMaxCaDerSize = 8192;
inline constexpr size_t kMaxLeafDerSize = 65536;
inline constexpr size_t kMaxPackages = 64;
inline constexpr size_t kMaxPackageLen = 128;
inline constexpr size_t kMaxDexCacheWireSize = 4096;

inline constexpr const char* kModuleDir = "/data/adb/modules/axiomcap_ca";
inline constexpr const char* kDataDir = "/data/adb/axiomcap";
inline constexpr const char* kDexCacheDir = "/data/adb/axiomcap/dexcache";
inline constexpr const char* kConfigPath = "/data/adb/axiomcap/config.v1";
inline constexpr const char* kStatusPath = "/data/adb/axiomcap/status.v1";
inline constexpr const char* kBreakerPath = "/data/adb/axiomcap/breaker.state";
inline constexpr const char* kModuleStatePath = "/data/adb/axiomcap/module.state";
inline constexpr const char* kBundledCaPath = "/data/adb/axiomcap/ca_bundled.der";

enum class IpcOp : uint16_t {
  kQueryPolicy = 1,
  kReportInit = 2,
  kReportEvent = 3,
  kQueryLive = 4,
  kGetLsplantFd = 5,
  kQueryDexCache = 6,
  kStoreDexCache = 7,
  kUpdateJavaStatus = 8,
};

enum class SkipReason : uint32_t {
  kNone = 0,
  kDisabled = 1,
  kOutOfScope = 2,
  kBlocklisted = 3,
  kTripped = 4,
  kBadConfig = 5,
  kBadCa = 6,
};

enum PolicyFlags : uint32_t {
  kFlagPermissive = 1u << 0,
  kFlagEnableNative = 1u << 1,
  kFlagEnableJava = 1u << 2,
  kFlagEnableFlutter = 1u << 3,
  kFlagCaptureActive = 1u << 4,
};

enum class LayerStatus : uint32_t {
  kDisabled = 0,
  kOk = 1,
  kFailed = 2,
  kDegraded = 3,
  kPending = 4,
};

enum class EventType : uint32_t {
  kNativeBypass = 1,
  kJavaBypass = 2,
  kFlutterBypass = 3,
  kCaMismatchReject = 4,
  kFlutterPatternMiss = 5,
  kJavaDegraded = 6,
};

#pragma pack(push, 1)

struct AxiomIpcHeader {
  uint32_t magic;    // kIpcMagic ('AXUP')
  uint16_t version;  // kIpcVersion (1)
  uint16_t op;       // IpcOp
  uint32_t length;   // payload byte count, <= kIpcMaxPayload
};

struct QueryPolicyReq {
  uint32_t uid;
  int32_t pid;
  uint32_t abi_id;  // 1=arm64-v8a, 2=x86_64, 3=armeabi-v7a
  char boot_id[64];
  char package_name[128];
  char process_name[128];
  char app_data_dir[256];
};

// Followed on the wire by `ca_der_len` bytes of DER certificate.
struct QueryPolicyRespHeader {
  uint8_t should_hook;
  uint8_t reserved[3];
  uint32_t skip_reason;  // SkipReason
  uint64_t generation;
  uint32_t flags;        // PolicyFlags bitmask
  uint32_t ca_der_len;   // <= kMaxCaDerSize
};

struct ReportInitReq {
  int32_t pid;
  uint32_t reserved;
  uint64_t generation;
  uint32_t native_status;   // LayerStatus
  uint32_t java_status;     // LayerStatus
  uint32_t flutter_status;  // LayerStatus
  uint32_t error_code;
  char package_name[128];
  char stage[32];
};

struct ReportEventReq {
  int32_t pid;
  uint32_t event_type;  // EventType
  uint32_t delta_count;
  uint32_t detail_code;
  char package_name[128];
};

struct QueryLiveResp {
  uint8_t capture_active;
  uint8_t enabled;
  uint8_t permissive;
  uint8_t reserved;
  uint64_t generation;
};

struct GetLsplantFdReq {
  uint32_t abi_id;  // 1=arm64-v8a, 2=x86_64, 3=armeabi-v7a
};

// Optionally accompanied by a single SCM_RIGHTS file descriptor when has_fd == 1.
struct GetLsplantFdResp {
  uint8_t has_fd;
  uint8_t reserved[3];
  uint32_t error_code;
};

struct QueryDexCacheReq {
  int64_t version_code;
  int64_t apk_mtime;
  char package_name[128];
};

// Followed on the wire by `wire_len` UTF-8 bytes of serialized DexPinCandidate lines.
struct QueryDexCacheRespHeader {
  uint8_t found;
  uint8_t reserved[3];
  uint32_t wire_len;
};

// Followed on the wire by `wire_len` UTF-8 bytes of serialized DexPinCandidate lines.
struct StoreDexCacheReqHeader {
  int64_t version_code;
  int64_t apk_mtime;
  uint32_t wire_len;
  uint32_t reserved;
  char package_name[128];
};

struct UpdateJavaStatusReq {
  int32_t pid;
  uint32_t java_status;  // LayerStatus
  uint32_t error_code;
  uint32_t reserved;
  char package_name[128];
};

#pragma pack(pop)

static_assert(sizeof(AxiomIpcHeader) == 12, "AxiomIpcHeader must be 12 bytes");
static_assert(sizeof(QueryPolicyRespHeader) == 24, "QueryPolicyRespHeader must be 24 bytes");
static_assert(sizeof(QueryLiveResp) == 12, "QueryLiveResp must be 12 bytes");
static_assert(sizeof(GetLsplantFdResp) == 8, "GetLsplantFdResp must be 8 bytes");
static_assert(sizeof(QueryDexCacheRespHeader) == 8, "QueryDexCacheRespHeader must be 8 bytes");

}  // namespace axiom
