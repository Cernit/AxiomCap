#pragma once

#include <cstddef>
#include <cstdint>

namespace axiom {

inline constexpr uint32_t kModuleVersionCode = 305;
inline constexpr uint32_t kIpcMagic = 0x41585550U;  // 'AXUP'
inline constexpr uint16_t kIpcVersion = 2;
inline constexpr uint32_t kIpcMaxPayload = 16384;
inline constexpr int kIpcTimeoutMs = 3000;
inline constexpr uint32_t kErrorIpcDisconnected = 1001;

inline constexpr size_t kMaxConfigSize = 32768;
inline constexpr size_t kMaxLeafDerSize = 65536;
inline constexpr size_t kMaxPackages = 64;
inline constexpr size_t kMaxUnpinTargetApps = 3;
inline constexpr size_t kMaxPackageLen = 128;

inline constexpr const char* kModuleDir = "/data/adb/modules/axiomcap_unpin";
inline constexpr const char* kDataDir = "/data/adb/axiomcap";
inline constexpr const char* kConfigPath = "/data/adb/axiomcap/config.v1";
inline constexpr const char* kStatusPath = "/data/adb/axiomcap/status.v1";
inline constexpr const char* kBreakerPath = "/data/adb/axiomcap/breaker.state";
inline constexpr const char* kModuleStatePath = "/data/adb/axiomcap/module.state";

enum class IpcOp : uint16_t {
  kQueryPolicy = 1,
  kReportInit = 2,
  kReportEvent = 3,
  kQueryLive = 4,
  kAttachShm = 5,
};

enum class SkipReason : uint32_t {
  kNone = 0,
  kDisabled = 1,
  kOutOfScope = 2,
  kBlocklisted = 3,
  kTripped = 4,
  kBadConfig = 5,
  kBadCa = 6,
  kScopeLimitExceeded = 7,
};

enum PolicyFlags : uint32_t {
  kFlagPermissive = 1u << 0,
  kFlagEnableNative = 1u << 1,
  kFlagEnableJava = 1u << 2,
  kFlagEnableStaticTls = 1u << 3,
  kFlagCaptureActive = 1u << 4,
  kFlagReplayDelegateFallback = 1u << 5,
  kFlagJavaProviderModeShift = 6u,
  kFlagJavaProviderModeMask = 3u << 6,
  kFlagJavaProviderAuto = 0u << 6,
  kFlagJavaProviderMinimal = 1u << 6,
  kFlagJavaProviderFull = 2u << 6,
  kFlagBundleTransportShm = 1u << 8,
};

enum AttachShmFlags : uint32_t {
  kAttachShmHasBundle = 1u << 0,
};

enum LivePolicyExtraFlags : uint32_t {
  kLiveFlagReplayDelegateFallback = 1u << 0,
  kLiveFlagBundleTransportShm = 1u << 1,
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
  kStaticTlsBypass = 3,
  kCaMismatchReject = 4,
  kStaticTlsPatternMiss = 5,
  kJavaDegraded = 6,
  kReplayDelegateOk = 7,
  kReplayDelegateRejected = 8,
  kBundleLookupMiss = 9,
  kJavaProviderFallback = 10,
};

inline constexpr size_t kMaxEventTypeIndex = 10;

enum EventDetailCode : uint32_t {
  kDetailNone = 0,
  kDetailConscryptShadowReplay = 1,
  kDetailNativeShadowReplay = 2,
  kDetailMbedTlsBypass = 3,
  kDetailWolfSslBypass = 4,
  kDetailAndroidCaStoreHide = 5,
  kDetailAppConfigWrap = 6,
  kDetailProviderSslContext = 7,
  kDetailStaticBoringSslHook = 8,
  kDetailReplayDelegateOk = 9,
  kDetailReplayDelegateRejected = 10,
  kDetailBundleLookupMiss = 11,
  kDetailJavaProviderFallback = 12,
  kDetailOpenSslShadowVerify = 13,
  kDetailSessionPeerReplay = 14,
};

#pragma pack(push, 1)

struct AxiomIpcHeader {
  uint32_t magic;    // kIpcMagic ('AXUP')
  uint16_t version;  // kIpcVersion (2)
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

// Fixed-size response header (no variable-length payload on wire).
struct QueryPolicyRespHeader {
  uint8_t should_hook;
  uint8_t has_mac_key;
  uint8_t reserved[2];
  uint32_t skip_reason;  // SkipReason
  uint64_t generation;
  uint32_t flags;        // PolicyFlags bitmask
  uint32_t reserved2;
  uint64_t session_mac_gen;
  uint8_t session_mac_key[32];
  char ca_sha256[65];        // NUL-terminated 64 lower hex or empty
  char ca_subject_hash[9];   // NUL-terminated 8 lower hex or empty
  uint8_t pad[2];
};

struct ReportInitReq {
  int32_t pid;
  uint32_t reserved;
  uint64_t generation;
  uint32_t native_status;      // LayerStatus
  uint32_t java_status;        // LayerStatus
  uint32_t static_tls_status;  // LayerStatus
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
  uint8_t has_mac_key;
  uint64_t generation;
  uint64_t session_mac_gen;
  uint8_t session_mac_key[32];
  char ca_sha256[65];       // NUL-terminated 64 lower hex or empty
  char ca_subject_hash[9];  // NUL-terminated 8 lower hex or empty
  uint8_t extra_flags;      // LivePolicyExtraFlags bitmask (low 8 bits)
  uint8_t pad;
};

struct AttachShmReq {
  int32_t pid;
  uint32_t flags;  // AttachShmFlags bitmask
};

struct AttachShmResp {
  uint8_t ok;
  uint8_t reserved[3];
  uint32_t error_code;
};

#pragma pack(pop)

static_assert(sizeof(AxiomIpcHeader) == 12, "AxiomIpcHeader must be 12 bytes");
static_assert(sizeof(QueryPolicyRespHeader) == 140, "QueryPolicyRespHeader must be 140 bytes");
static_assert(sizeof(QueryLiveResp) == 128, "QueryLiveResp must be 128 bytes");
static_assert(sizeof(AttachShmReq) == 8, "AttachShmReq must be 8 bytes");
static_assert(sizeof(AttachShmResp) == 8, "AttachShmResp must be 8 bytes");

}  // namespace axiom
