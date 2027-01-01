#include <android/log.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <deque>
#include <dirent.h>
#include <fcntl.h>
#include <map>
#include <mutex>
#include <poll.h>
#include <string>
#include <sys/eventfd.h>
#include <sys/inotify.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "breaker.h"
#include "config_parser.h"
#include "ipc_io.h"
#include "protocol.h"
#include "shm_ipc.h"
#include "zygisk.hpp"

#define LOG_TAG "tls_comp"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace axiom {

namespace {

struct ProcRecord {
  std::string package_name;
  int32_t pid = 0;
  uint64_t generation = 0;
  uint32_t native_status = static_cast<uint32_t>(LayerStatus::kPending);
  uint32_t java_status = static_cast<uint32_t>(LayerStatus::kDisabled);
  uint32_t static_tls_status = static_cast<uint32_t>(LayerStatus::kDisabled);
  uint32_t error_code = 0;
  uint64_t native_hits = 0;
  uint64_t static_tls_hits = 0;
  uint64_t java_hits = 0;
  uint64_t ca_mismatch = 0;
  uint64_t static_tls_miss = 0;
  int64_t last_seen = 0;
};

struct ShmSlot {
  std::string package_name;
  uint32_t uid = 0;
  int32_t pid = 0;
  LivePolicyShm* live_ptr = nullptr;
  const TelemetryShm* telem_ptr = nullptr;
  BundleShm* bundle_ptr = nullptr;
  TelemetryCursor cursor;
};

struct ConfigStatStamp {
  bool exists = false;
  dev_t dev = 0;
  ino_t ino = 0;
  off_t size = 0;
  time_t mtime_sec = 0;
  long mtime_nsec = 0;

  bool operator==(const ConfigStatStamp& o) const {
    return exists == o.exists && dev == o.dev && ino == o.ino && size == o.size &&
           mtime_sec == o.mtime_sec && mtime_nsec == o.mtime_nsec;
  }
  bool operator!=(const ConfigStatStamp& o) const { return !(*this == o); }
};

struct CachedBundleRecord {
  uint64_t mac_gen = 0;
  uint8_t serial[16] = {};
  uint8_t flags = 0;
  uint8_t hmac_tag[32] = {};
  std::vector<uint8_t> payload;
};

struct CompanionState {
  std::mutex mu;
  CrashBreaker breaker;
  std::string boot_id;
  uint64_t last_config_gen = 0;
  int64_t last_heartbeat_ts = 0;
  int64_t last_status_flush_ts = 0;
  uint64_t total_native_bypass = 0;
  uint64_t total_java_bypass = 0;
  uint64_t total_static_tls_bypass = 0;
  uint64_t total_ca_mismatch = 0;
  uint64_t total_static_tls_miss = 0;
  uint64_t total_replay_delegate_ok = 0;
  uint64_t total_replay_delegate_rejected = 0;
  uint64_t total_bundle_lookup_miss = 0;
  uint64_t total_java_provider_fallback = 0;
  std::map<std::string, ProcRecord> procs;
  std::map<std::string, ShmSlot> shm_slots;
  // In-memory per-package recent bundle cache for the active session_mac_gen so
  // restarted processes and late-attached multi-process workers receive active
  // bundles immediately upon handle_attach_shm().
  uint64_t bundle_cache_gen = 0;
  std::unordered_map<std::string, std::deque<CachedBundleRecord>> bundle_cache;
  int wake_efd = -1;
  std::once_flag watcher_once;
};

bool is_pid_alive_linux(int32_t pid) {
  if (pid <= 0) return false;
  char path[64];
  std::snprintf(path, sizeof(path), "/proc/%d/stat", pid);
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  char buf[512];
  ssize_t n = 0;
  do {
    n = read(fd, buf, sizeof(buf) - 1);
  } while (n < 0 && errno == EINTR);
  close(fd);
  if (n <= 0) return false;
  buf[n] = '\0';
  const char* rparen = std::strrchr(buf, ')');
  if (rparen == nullptr || rparen[1] != ' ' || rparen[2] == '\0') {
    return false;
  }
  char proc_state = rparen[2];
  return proc_state != 'Z' && proc_state != 'X' && proc_state != 'x';
}

CompanionState& state() {
  static CompanionState* instance = []() {
    auto* st = new CompanionState();
    st->breaker.set_pid_alive_checker(&is_pid_alive_linux);
    return st;
  }();
  return *instance;
}

int64_t now_epoch_sec() {
  return static_cast<int64_t>(std::time(nullptr));
}

bool read_file_bounded(const char* path, size_t max_bytes, std::string* out) {
  out->clear();
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  struct stat st{};
  if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 0 ||
      static_cast<size_t>(st.st_size) > max_bytes) {
    close(fd);
    return false;
  }
  out->resize(static_cast<size_t>(st.st_size));
  size_t off = 0;
  while (off < out->size()) {
    ssize_t n = read(fd, out->data() + off, out->size() - off);
    if (n > 0) {
      off += static_cast<size_t>(n);
    } else if (n < 0 && errno == EINTR) {
      continue;
    } else {
      break;
    }
  }
  close(fd);
  out->resize(off);
  return true;
}

bool ensure_data_dir() {
  struct stat st{};
  if (stat(kDataDir, &st) != 0) {
    if (mkdir(kDataDir, 0700) != 0 && errno != EEXIST) return false;
  }
  chown(kDataDir, 0, 0);
  chmod(kDataDir, 0700);
  return true;
}

bool write_file_atomic(const char* path, std::string_view content, bool do_fsync = true) {
  if (!ensure_data_dir()) return false;
  static uint64_t seq = 0;
  std::string tmp = std::string(path) + ".tmp." + std::to_string(getpid()) + "." +
                    std::to_string(++seq);
  int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) return false;

  const char* p = content.data();
  size_t rem = content.size();
  bool ok = true;
  while (rem > 0) {
    ssize_t n = write(fd, p, rem);
    if (n > 0) {
      p += n;
      rem -= static_cast<size_t>(n);
    } else if (n < 0 && errno == EINTR) {
      continue;
    } else {
      ok = false;
      break;
    }
  }
  if (ok) {
    fchmod(fd, 0600);
    fchown(fd, 0, 0);
    if (do_fsync) {
      fsync(fd);
    }
  }
  close(fd);
  if (!ok) {
    unlink(tmp.c_str());
    return false;
  }
  if (rename(tmp.c_str(), path) != 0) {
    unlink(tmp.c_str());
    return false;
  }
  return true;
}

std::string read_boot_id() {
  std::string raw;
  if (!read_file_bounded("/proc/sys/kernel/random/boot_id", 128, &raw)) return "";
  while (!raw.empty() && (raw.back() == '\n' || raw.back() == '\r' || raw.back() == ' ')) {
    raw.pop_back();
  }
  return raw;
}

void reload_breaker_locked(CompanionState& st) {
  std::string raw;
  if (read_file_bounded(kBreakerPath, kMaxConfigSize, &raw)) {
    st.breaker.deserialize(raw);
  } else {
    st.breaker.reset("ALL");
  }
}

void persist_breaker_locked(const CompanionState& st) {
  // Atomic temp+rename without synchronous fsync under st.mu so concurrent app
  // cold starts never stall preAppSpecialize past kIpcTimeoutMs.
  write_file_atomic(kBreakerPath, st.breaker.serialize(), /*do_fsync=*/false);
}

void prune_procs_locked(CompanionState& st) {
  constexpr size_t kMaxProcs = 64;
  while (st.procs.size() > kMaxProcs) {
    auto victim = st.procs.end();
    for (auto it = st.procs.begin(); it != st.procs.end(); ++it) {
      if (!is_pid_alive_linux(it->second.pid)) {
        if (victim == st.procs.end() || it->second.last_seen < victim->second.last_seen) {
          victim = it;
        }
      }
    }
    if (victim == st.procs.end()) {
      victim = st.procs.begin();
      for (auto it = st.procs.begin(); it != st.procs.end(); ++it) {
        if (it->second.last_seen < victim->second.last_seen) victim = it;
      }
    }
    st.procs.erase(victim);
  }
}

void flush_status_locked(CompanionState& st, bool force, int64_t min_interval_sec = 10) {
  int64_t now = now_epoch_sec();
  if (!force && (now - st.last_status_flush_ts) < min_interval_sec) return;
  st.last_status_flush_ts = now;
  if (st.boot_id.empty()) st.boot_id = read_boot_id();

  std::string out;
  out.reserve(512 + st.procs.size() * 96);
  out += "version=1\n";
  out += "module_version_code=" + std::to_string(kModuleVersionCode) + "\n";
  out += "zygisk_alive=1\n";
  out += "last_heartbeat=" + std::to_string(st.last_heartbeat_ts) + "\n";
  out += "boot_id=" + st.boot_id + "\n";
  out += "config_generation=" + std::to_string(st.last_config_gen) + "\n";
  out += "total_native_bypass=" + std::to_string(st.total_native_bypass) + "\n";
  out += "total_java_bypass=" + std::to_string(st.total_java_bypass) + "\n";
  out += "total_flutter_bypass=" + std::to_string(st.total_static_tls_bypass) + "\n";
  out += "total_ca_mismatch=" + std::to_string(st.total_ca_mismatch) + "\n";
  out += "total_flutter_miss=" + std::to_string(st.total_static_tls_miss) + "\n";
  out += "total_replay_delegate_ok=" + std::to_string(st.total_replay_delegate_ok) + "\n";
  out += "total_replay_delegate_rejected=" + std::to_string(st.total_replay_delegate_rejected) + "\n";
  out += "total_bundle_lookup_miss=" + std::to_string(st.total_bundle_lookup_miss) + "\n";
  out += "total_java_provider_fallback=" + std::to_string(st.total_java_provider_fallback) + "\n";
  for (const auto& [key, rec] : st.procs) {
    out += "proc=" + rec.package_name + "|" + std::to_string(rec.pid) + "|" +
           std::to_string(rec.generation) + "|" + std::to_string(rec.native_status) + "|" +
           std::to_string(rec.java_status) + "|" + std::to_string(rec.static_tls_status) + "|" +
           std::to_string(rec.error_code) + "|" + std::to_string(rec.native_hits) + "|" +
           std::to_string(rec.static_tls_hits) + "|" + std::to_string(rec.java_hits) + "|" +
           std::to_string(rec.ca_mismatch) + "|" + std::to_string(rec.static_tls_miss) + "|" +
           std::to_string(rec.last_seen) + "\n";
  }
  write_file_atomic(kStatusPath, out, /*do_fsync=*/false);
}

std::string proc_key(const std::string& pkg, int32_t pid) {
  return pkg + ":" + std::to_string(pid);
}

ConfigParseResult load_live_config() {
  std::string raw;
  if (!read_file_bounded(kConfigPath, kMaxConfigSize, &raw)) {
    ConfigParseResult res;
    res.error = "missing config";
    return res;
  }
  return parse_config_v1(raw);
}

bool handle_query_policy(int client,
                         const std::vector<uint8_t>& payload,
                         std::string* out_pkg,
                         uint32_t* out_uid,
                         int32_t* out_pid) {
  QueryPolicyRespHeader resp{};

  if (payload.size() != sizeof(QueryPolicyReq)) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kBadConfig);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  QueryPolicyReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string raw_pkg = safe_fixed_string(req.package_name, sizeof(req.package_name));
  std::string base_pkg(extract_base_package(raw_pkg));
  std::string req_boot_id = safe_fixed_string(req.boot_id, sizeof(req.boot_id));
  int64_t now = now_epoch_sec();

  auto& st = state();
  std::lock_guard<std::mutex> lock(st.mu);
  st.last_heartbeat_ts = now;
  if (!req_boot_id.empty()) {
    st.boot_id = req_boot_id;
  }

  if (is_blocklisted_process(req.uid, base_pkg)) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kBlocklisted);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  ConfigParseResult parsed = load_live_config();
  if (!parsed.ok) {
    resp.skip_reason = static_cast<uint32_t>(
        parsed.error == "missing config" ? SkipReason::kDisabled : SkipReason::kBadConfig);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  const UnpinConfig& cfg = parsed.config;
  st.last_config_gen = cfg.generation;
  resp.generation = cfg.generation;

  if (!cfg.enabled) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kDisabled);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  if (!is_scope_within_limit(cfg)) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kScopeLimitExceeded);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  if (!matches_target_scope(cfg, req.uid, base_pkg)) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kOutOfScope);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  // Defense-in-depth runtime cap: never allow more than kMaxUnpinTargetApps distinct live
  // packages to remain hooked concurrently even across rapid config switches.
  {
    std::unordered_set<std::string> live_pkgs;
    for (const auto& [k, slot] : st.shm_slots) {
      if (is_pid_alive_linux(slot.pid)) {
        live_pkgs.insert(slot.package_name);
      }
    }
    if (live_pkgs.find(base_pkg) == live_pkgs.end() &&
        live_pkgs.size() >= kMaxUnpinTargetApps) {
      LOGW("Active unpin app limit (%zu) reached; skipping %s (pid=%d)",
           kMaxUnpinTargetApps, base_pkg.c_str(), req.pid);
      resp.skip_reason = static_cast<uint32_t>(SkipReason::kScopeLimitExceeded);
      flush_status_locked(st, false);
      send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
      return false;
    }
  }

  // Crash circuit breaker check & registration (PID-aware for multi-process cold starts)
  reload_breaker_locked(st);
  bool allowed = st.breaker.on_launch_attempt(base_pkg, now, "init_crash", req.pid);
  persist_breaker_locked(st);
  if (!allowed) {
    LOGW("Circuit breaker tripped for %s (pid=%d); skipping hook", base_pkg.c_str(), req.pid);
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kTripped);
    flush_status_locked(st, true);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  bool capture_live = cfg.is_capture_live(now);
  bool effective_permissive = (cfg.mode == PolicyMode::kPermissive && capture_live);

  uint32_t flags = 0;
  if (effective_permissive) flags |= kFlagPermissive;
  if (cfg.enable_native) flags |= kFlagEnableNative;
  if (cfg.enable_java) flags |= kFlagEnableJava;
  if (cfg.enable_static_tls) flags |= kFlagEnableStaticTls;
  if (capture_live) flags |= kFlagCaptureActive;
  if (cfg.replay_delegate_fallback) flags |= kFlagReplayDelegateFallback;
  switch (cfg.java_provider_mode) {
    case JavaProviderMode::kAuto:
      flags |= kFlagJavaProviderAuto;
      break;
    case JavaProviderMode::kMinimal:
      flags |= kFlagJavaProviderMinimal;
      break;
    case JavaProviderMode::kFull:
      flags |= kFlagJavaProviderFull;
      break;
  }
  if (cfg.bundle_transport == BundleTransport::kShm && !cfg.bundle_dir.empty()) {
    flags |= kFlagBundleTransportShm;
  }

  resp.should_hook = 1;
  resp.skip_reason = static_cast<uint32_t>(SkipReason::kNone);
  resp.flags = flags;
  resp.session_mac_gen = cfg.session_mac_gen;
  if (capture_live && cfg.has_session_mac_key) {
    resp.has_mac_key = 1;
    std::memcpy(resp.session_mac_key, cfg.session_mac_key.data(), 32);
  }
  copy_cstr(resp.ca_sha256, sizeof(resp.ca_sha256), cfg.ca_sha256.c_str());
  copy_cstr(resp.ca_subject_hash, sizeof(resp.ca_subject_hash), cfg.ca_subject_hash.c_str());

  ProcRecord rec;
  rec.package_name = base_pkg;
  rec.pid = req.pid;
  rec.generation = cfg.generation;
  rec.native_status = static_cast<uint32_t>(
      cfg.enable_native ? LayerStatus::kPending : LayerStatus::kDisabled);
  rec.java_status = static_cast<uint32_t>(
      cfg.enable_java ? LayerStatus::kPending : LayerStatus::kDisabled);
  rec.static_tls_status = static_cast<uint32_t>(
      cfg.enable_static_tls ? LayerStatus::kPending : LayerStatus::kDisabled);
  rec.last_seen = now;
  st.procs[proc_key(base_pkg, req.pid)] = std::move(rec);
  prune_procs_locked(st);
  flush_status_locked(st, true);

  if (out_pkg != nullptr) *out_pkg = base_pkg;
  if (out_uid != nullptr) *out_uid = req.uid;
  if (out_pid != nullptr) *out_pid = req.pid;

  LOGI("Granted V3 hook for %s (pid=%d, gen=%llu, flags=0x%x, mac_gen=%llu, has_key=%u)",
       base_pkg.c_str(), req.pid, static_cast<unsigned long long>(cfg.generation), flags,
       static_cast<unsigned long long>(resp.session_mac_gen), resp.has_mac_key);
  return send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
}

void handle_report_init(const std::vector<uint8_t>& payload) {
  if (payload.size() != sizeof(ReportInitReq)) return;
  ReportInitReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string base_pkg(
      extract_base_package(safe_fixed_string(req.package_name, sizeof(req.package_name))));
  if (!is_valid_package_name(base_pkg)) return;

  int64_t now = now_epoch_sec();
  auto& st = state();
  std::lock_guard<std::mutex> lock(st.mu);
  st.last_heartbeat_ts = now;

  reload_breaker_locked(st);
  st.breaker.on_init_complete(base_pkg, now, req.pid);
  persist_breaker_locked(st);

  auto& rec = st.procs[proc_key(base_pkg, req.pid)];
  rec.package_name = base_pkg;
  rec.pid = req.pid;
  rec.generation = req.generation;
  rec.native_status = req.native_status;
  rec.java_status = req.java_status;
  rec.static_tls_status = req.static_tls_status;
  rec.error_code = req.error_code;
  rec.last_seen = now;
  prune_procs_locked(st);
  flush_status_locked(st, true);
}

void handle_report_event(const std::vector<uint8_t>& payload) {
  if (payload.size() != sizeof(ReportEventReq)) return;
  ReportEventReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string base_pkg(
      extract_base_package(safe_fixed_string(req.package_name, sizeof(req.package_name))));
  if (!is_valid_package_name(base_pkg)) return;
  uint32_t delta = req.delta_count == 0 ? 1 : req.delta_count;
  if (delta > 100000) delta = 100000;

  int64_t now = now_epoch_sec();
  auto& st = state();
  std::lock_guard<std::mutex> lock(st.mu);
  st.last_heartbeat_ts = now;

  auto& rec = st.procs[proc_key(base_pkg, req.pid)];
  if (rec.package_name.empty()) {
    rec.package_name = base_pkg;
    rec.pid = req.pid;
  }
  rec.last_seen = now;

  switch (static_cast<EventType>(req.event_type)) {
    case EventType::kNativeBypass:
      rec.native_hits += delta;
      st.total_native_bypass += delta;
      break;
    case EventType::kJavaBypass:
      rec.java_hits += delta;
      st.total_java_bypass += delta;
      break;
    case EventType::kStaticTlsBypass:
      rec.static_tls_hits += delta;
      st.total_static_tls_bypass += delta;
      break;
    case EventType::kCaMismatchReject:
      rec.ca_mismatch += delta;
      st.total_ca_mismatch += delta;
      break;
    case EventType::kStaticTlsPatternMiss:
      rec.static_tls_miss += delta;
      st.total_static_tls_miss += delta;
      rec.static_tls_status = static_cast<uint32_t>(LayerStatus::kDegraded);
      break;
    case EventType::kJavaDegraded:
      rec.java_status = static_cast<uint32_t>(LayerStatus::kDegraded);
      break;
    case EventType::kReplayDelegateOk:
      st.total_replay_delegate_ok += delta;
      break;
    case EventType::kReplayDelegateRejected:
      st.total_replay_delegate_rejected += delta;
      break;
    case EventType::kBundleLookupMiss:
      st.total_bundle_lookup_miss += delta;
      break;
    case EventType::kJavaProviderFallback:
      st.total_java_provider_fallback += delta;
      break;
  }
  flush_status_locked(st, true);
}

bool handle_query_live(int client, uint32_t uid, const std::string& pkg) {
  QueryLiveResp resp{};
  int64_t now = now_epoch_sec();
  ConfigParseResult parsed = load_live_config();
  if (parsed.ok) {
    const UnpinConfig& cfg = parsed.config;
    const bool in_scope = matches_target_scope(cfg, uid, pkg);
    const bool live = in_scope && cfg.is_capture_live(now);
    resp.enabled = in_scope ? 1 : 0;
    resp.capture_active = live ? 1 : 0;
    resp.permissive = (live && cfg.mode == PolicyMode::kPermissive) ? 1 : 0;
    resp.generation = cfg.generation;
    resp.session_mac_gen = cfg.session_mac_gen;
    if (resp.capture_active != 0 && cfg.has_session_mac_key) {
      resp.has_mac_key = 1;
      std::memcpy(resp.session_mac_key, cfg.session_mac_key.data(), 32);
    }
    copy_cstr(resp.ca_sha256, sizeof(resp.ca_sha256), cfg.ca_sha256.c_str());
    copy_cstr(resp.ca_subject_hash, sizeof(resp.ca_subject_hash), cfg.ca_subject_hash.c_str());
    uint8_t extra = 0;
    if (in_scope) {
      if (cfg.replay_delegate_fallback) {
        extra |= static_cast<uint8_t>(kLiveFlagReplayDelegateFallback);
      }
      if (cfg.bundle_transport == BundleTransport::kShm && !cfg.bundle_dir.empty()) {
        extra |= static_cast<uint8_t>(kLiveFlagBundleTransportShm);
      }
    }
    resp.extra_flags = extra;
  }
  return send_ipc_frame(client, IpcOp::kQueryLive, &resp, sizeof(resp));
}

ConfigStatStamp stat_config_file() {
  ConfigStatStamp stamp{};
  struct stat st{};
  if (stat(kConfigPath, &st) == 0 && S_ISREG(st.st_mode)) {
    stamp.exists = true;
    stamp.dev = st.st_dev;
    stamp.ino = st.st_ino;
    stamp.size = st.st_size;
    stamp.mtime_sec = st.st_mtim.tv_sec;
    stamp.mtime_nsec = st.st_mtim.tv_nsec;
  }
  return stamp;
}

LivePolicySnapshot build_live_policy_snapshot(const ConfigParseResult& parsed,
                                              uint32_t uid,
                                              const std::string& pkg,
                                              int64_t now) {
  LivePolicySnapshot snap{};
  if (!parsed.ok) return snap;
  const UnpinConfig& cfg = parsed.config;
  snap.generation = cfg.generation;
  if (!cfg.enabled || !matches_target_scope(cfg, uid, pkg)) {
    return snap;
  }
  bool live = cfg.is_capture_live(now);
  snap.enabled = 1;
  snap.capture_active = live ? 1 : 0;
  snap.permissive = (live && cfg.mode == PolicyMode::kPermissive) ? 1 : 0;
  snap.capture_expires_at = live ? cfg.capture_expires_at : 0;
  snap.session_mac_gen = cfg.session_mac_gen;
  uint32_t extra = 0;
  if (cfg.replay_delegate_fallback) extra |= kLiveFlagReplayDelegateFallback;
  if (cfg.bundle_transport == BundleTransport::kShm && !cfg.bundle_dir.empty()) {
    extra |= kLiveFlagBundleTransportShm;
  }
  snap.extra_flags = extra;
  if (live && cfg.has_session_mac_key) {
    snap.has_mac_key = 1;
    std::memcpy(snap.session_mac_key, cfg.session_mac_key.data(), sizeof(snap.session_mac_key));
  }
  copy_cstr(snap.ca_sha256, sizeof(snap.ca_sha256), cfg.ca_sha256.c_str());
  copy_cstr(snap.ca_subject_hash, sizeof(snap.ca_subject_hash), cfg.ca_subject_hash.c_str());
  return snap;
}

void unmap_shm_slot(ShmSlot& slot) {
  if (slot.live_ptr != nullptr) {
    munmap(slot.live_ptr, kShmPageSize);
    slot.live_ptr = nullptr;
  }
  if (slot.telem_ptr != nullptr) {
    munmap(const_cast<TelemetryShm*>(slot.telem_ptr), kShmPageSize);
    slot.telem_ptr = nullptr;
  }
  if (slot.bundle_ptr != nullptr) {
    munmap(slot.bundle_ptr, kBundleShmSize);
    slot.bundle_ptr = nullptr;
  }
}

void apply_telemetry_delta_locked(CompanionState& st,
                                  const ShmSlot& slot,
                                  const TelemetryDelta& delta,
                                  int64_t now) {
  if (delta.init_just_completed) {
    reload_breaker_locked(st);
    st.breaker.on_init_complete(slot.package_name, now, slot.pid);
    persist_breaker_locked(st);
  }

  auto& rec = st.procs[proc_key(slot.package_name, slot.pid)];
  if (rec.package_name.empty()) {
    rec.package_name = slot.package_name;
    rec.pid = slot.pid;
  }
  if (delta.init_just_completed) {
    rec.native_status = delta.native_status;
    rec.java_status = delta.java_status;
    rec.static_tls_status = delta.static_tls_status;
    rec.error_code = delta.error_code;
  }
  rec.native_hits += delta.native_hits;
  rec.java_hits += delta.java_hits;
  rec.static_tls_hits += delta.static_tls_hits;
  rec.ca_mismatch += delta.ca_mismatch;
  rec.static_tls_miss += delta.static_tls_miss;
  st.total_native_bypass += delta.native_hits;
  st.total_java_bypass += delta.java_hits;
  st.total_static_tls_bypass += delta.static_tls_hits;
  st.total_ca_mismatch += delta.ca_mismatch;
  st.total_static_tls_miss += delta.static_tls_miss;
  st.total_replay_delegate_ok += delta.replay_delegate_ok;
  st.total_replay_delegate_rejected += delta.replay_delegate_rejected;
  st.total_bundle_lookup_miss += delta.bundle_lookup_miss;
  st.total_java_provider_fallback += delta.java_provider_fallback;
  if (delta.java_degraded_newly_set) {
    rec.java_status = static_cast<uint32_t>(LayerStatus::kDegraded);
  }
  if (delta.static_tls_degraded_newly_set) {
    rec.static_tls_status = static_cast<uint32_t>(LayerStatus::kDegraded);
  }
  rec.last_seen = now;
  st.last_heartbeat_ts = now;
}

struct HarvestSummary {
  bool any_change = false;
  bool urgent = false;
};

HarvestSummary harvest_all_shm_telemetry_locked(CompanionState& st, int64_t now) {
  HarvestSummary summary{};
  for (auto it = st.shm_slots.begin(); it != st.shm_slots.end();) {
    ShmSlot& slot = it->second;
    TelemetryDelta delta{};
    if (harvest_telemetry_shm(slot.telem_ptr, &slot.cursor, &delta)) {
      apply_telemetry_delta_locked(st, slot, delta, now);
      summary.any_change = true;
      if (delta.init_just_completed || delta.java_degraded_newly_set ||
          delta.static_tls_degraded_newly_set) {
        summary.urgent = true;
      }
    }
    if (!is_pid_alive_linux(slot.pid)) {
      TelemetryDelta final_delta{};
      if (harvest_telemetry_shm(slot.telem_ptr, &slot.cursor, &final_delta)) {
        apply_telemetry_delta_locked(st, slot, final_delta, now);
        summary.any_change = true;
        if (final_delta.init_just_completed || final_delta.java_degraded_newly_set ||
            final_delta.static_tls_degraded_newly_set) {
          summary.urgent = true;
        }
      }
      unmap_shm_slot(slot);
      it = st.shm_slots.erase(it);
    } else {
      ++it;
    }
  }
  if (summary.any_change) {
    prune_procs_locked(st);
  }
  return summary;
}

void wake_shm_watcher(CompanionState& st) {
  if (st.wake_efd >= 0) {
    uint64_t one = 1;
    ssize_t ignored = write(st.wake_efd, &one, sizeof(one));
    (void)ignored;
  }
}

constexpr size_t kBundleFileHeaderSize = 68;

uint32_t read_u32_le_buf(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

uint64_t read_u64_le_buf(const uint8_t* p) {
  uint64_t v = 0;
  for (int i = 0; i < 8; ++i) v |= static_cast<uint64_t>(p[i]) << (i * 8);
  return v;
}

void record_cached_bundle_locked(CompanionState& st,
                                 const std::string& pkg,
                                 uint64_t mac_gen,
                                 const uint8_t serial16[16],
                                 uint8_t flags,
                                 const uint8_t hmac_tag[32],
                                 const uint8_t* payload,
                                 uint32_t payload_len) {
  if (mac_gen == 0 || payload == nullptr || payload_len == 0 || payload_len > kBundleShmMaxPayload) {
    return;
  }
  if (st.bundle_cache_gen != mac_gen) {
    st.bundle_cache.clear();
    st.bundle_cache_gen = mac_gen;
  }
  auto& ring = st.bundle_cache[pkg];
  for (auto it = ring.begin(); it != ring.end(); ++it) {
    if (std::memcmp(it->serial, serial16, 16) == 0) {
      ring.erase(it);
      break;
    }
  }
  while (ring.size() >= kBundleShmSlotCount) {
    ring.pop_front();
  }
  CachedBundleRecord rec;
  rec.mac_gen = mac_gen;
  std::memcpy(rec.serial, serial16, 16);
  rec.flags = flags;
  std::memcpy(rec.hmac_tag, hmac_tag, 32);
  rec.payload.assign(payload, payload + payload_len);
  ring.push_back(std::move(rec));
}

void replay_cached_bundles_to_slot_locked(const CompanionState& st,
                                          const std::string& pkg,
                                          BundleShm* bundle_ptr,
                                          uint64_t active_gen) {
  if (bundle_ptr == nullptr || active_gen == 0 || st.bundle_cache_gen != active_gen) return;
  auto it = st.bundle_cache.find(pkg);
  if (it == st.bundle_cache.end()) return;
  for (const auto& rec : it->second) {
    write_bundle_shm_slot(bundle_ptr, rec.mac_gen, rec.serial, rec.flags, rec.hmac_tag,
                          rec.payload.data(), static_cast<uint32_t>(rec.payload.size()));
  }
}

void unlink_if_same_inode(const std::string& file_path, const struct stat& opened_sb) {
  struct stat cur_sb{};
  if (lstat(file_path.c_str(), &cur_sb) == 0 &&
      cur_sb.st_dev == opened_sb.st_dev && cur_sb.st_ino == opened_sb.st_ino) {
    unlink(file_path.c_str());
  }
}

bool ingest_bundle_file_into_slots_locked(CompanionState& st,
                                          const std::string& pkg,
                                          const std::string& file_path,
                                          uint64_t expected_gen) {
  int fd = open(file_path.c_str(), O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
  if (fd < 0) return false;
  struct stat sb{};
  if (fstat(fd, &sb) != 0 || !S_ISREG(sb.st_mode) ||
      sb.st_size < static_cast<off_t>(kBundleFileHeaderSize) ||
      static_cast<size_t>(sb.st_size) > kBundleFileHeaderSize + kBundleShmMaxPayload) {
    close(fd);
    return false;
  }
  std::vector<uint8_t> raw(static_cast<size_t>(sb.st_size));
  size_t off = 0;
  while (off < raw.size()) {
    ssize_t n = read(fd, raw.data() + off, raw.size() - off);
    if (n > 0) {
      off += static_cast<size_t>(n);
    } else if (n < 0 && errno == EINTR) {
      continue;
    } else {
      break;
    }
  }
  close(fd);
  if (off != raw.size()) return false;

  const uint8_t* p = raw.data();
  if (p[0] != 'A' || p[1] != 'X' || p[2] != 'B' || p[3] != '2' || p[4] != 2) {
    return false;
  }
  uint8_t flags = p[5];
  uint64_t mac_gen = read_u64_le_buf(p + 8);
  if (mac_gen == 0 || mac_gen != expected_gen) {
    unlink_if_same_inode(file_path, sb);
    return false;
  }
  const uint8_t* serial16 = p + 16;
  const uint8_t* hmac_tag = p + 32;
  uint32_t tail_len = read_u32_le_buf(p + 64);
  if (tail_len == 0 || tail_len > kBundleShmMaxPayload ||
      kBundleFileHeaderSize + tail_len != raw.size()) {
    return false;
  }

  record_cached_bundle_locked(st, pkg, mac_gen, serial16, flags, hmac_tag,
                              p + kBundleFileHeaderSize, tail_len);

  bool delivered = false;
  for (auto& [k, slot] : st.shm_slots) {
    if (slot.bundle_ptr != nullptr && slot.package_name == pkg) {
      if (write_bundle_shm_slot(slot.bundle_ptr, mac_gen, serial16, flags, hmac_tag,
                                p + kBundleFileHeaderSize, tail_len)) {
        delivered = true;
      }
    }
  }
  if (delivered) {
    unlink_if_same_inode(file_path, sb);
  }
  return delivered;
}

void sweep_bundle_dir_for_pkg_locked(CompanionState& st,
                                     const std::string& bundle_dir,
                                     uint64_t mac_gen,
                                     const std::string& pkg) {
  if (bundle_dir.empty() || mac_gen == 0 || !is_valid_package_name(pkg)) return;
  std::string pkg_dir = bundle_dir + "/" + std::to_string(mac_gen) + "/" + pkg;
  DIR* d = opendir(pkg_dir.c_str());
  if (d == nullptr) return;
  struct dirent* ent = nullptr;
  while ((ent = readdir(d)) != nullptr) {
    if (ent->d_name[0] == '.') continue;
    std::string name(ent->d_name);
    if (name.size() < 5 || name.compare(name.size() - 4, 4, ".bin") != 0) continue;
    ingest_bundle_file_into_slots_locked(st, pkg, pkg_dir + "/" + name, mac_gen);
  }
  closedir(d);
}

void shm_watcher_loop() {
  ensure_data_dir();
  int inotify_fd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
  int data_wd = -1;
  if (inotify_fd >= 0) {
    data_wd = inotify_add_watch(
        inotify_fd, kDataDir,
        IN_MOVED_TO | IN_CLOSE_WRITE | IN_CREATE | IN_DELETE | IN_MOVED_FROM);
    if (data_wd < 0) {
      close(inotify_fd);
      inotify_fd = -1;
    }
  }

  auto& st = state();
  ConfigStatStamp last_stamp{};
  bool have_stamp = false;
  ConfigParseResult cached_parsed{};
  uint64_t last_bundle_gen = 0;
  std::unordered_map<std::string, int> bundle_wds;

  auto reset_bundle_watches = [&]() {
    if (inotify_fd >= 0) {
      for (const auto& [path, wd] : bundle_wds) {
        if (wd >= 0) inotify_rm_watch(inotify_fd, wd);
      }
    }
    bundle_wds.clear();
  };

  auto ensure_bundle_watch = [&](const std::string& dir) {
    if (inotify_fd < 0 || dir.empty()) return;
    if (bundle_wds.find(dir) != bundle_wds.end()) return;
    int wd = inotify_add_watch(inotify_fd, dir.c_str(), IN_MOVED_TO | IN_CLOSE_WRITE | IN_CREATE);
    if (wd >= 0) {
      bundle_wds.emplace(dir, wd);
    }
  };

  while (true) {
    int timeout_ms = 1000;
    {
      std::lock_guard<std::mutex> lock(st.mu);
      if (st.shm_slots.empty()) {
        timeout_ms = -1;
      } else {
        bool any_pending_init = false;
        bool any_bundle_shm = false;
        for (const auto& [k, slot] : st.shm_slots) {
          if (!slot.cursor.init_reported) any_pending_init = true;
          if (slot.bundle_ptr != nullptr) any_bundle_shm = true;
        }
        timeout_ms = any_pending_init ? 150 : (any_bundle_shm ? 250 : 1000);
      }
    }

    struct pollfd pfds[2]{};
    nfds_t nfds = 0;
    int wake_idx = -1;
    int inotify_idx = -1;
    if (st.wake_efd >= 0) {
      wake_idx = static_cast<int>(nfds);
      pfds[nfds].fd = st.wake_efd;
      pfds[nfds].events = POLLIN;
      ++nfds;
    }
    if (inotify_fd >= 0) {
      inotify_idx = static_cast<int>(nfds);
      pfds[nfds].fd = inotify_fd;
      pfds[nfds].events = POLLIN;
      ++nfds;
    }

    if (nfds > 0) {
      int pr = poll(pfds, nfds, timeout_ms);
      if (pr < 0 && errno == EINTR) continue;
    } else {
      usleep(static_cast<useconds_t>((timeout_ms > 0 ? timeout_ms : 1000) * 1000));
    }

    bool woke_by_config_event = false;
    if (wake_idx >= 0 && (pfds[wake_idx].revents & POLLIN)) {
      uint64_t val = 0;
      while (read(st.wake_efd, &val, sizeof(val)) > 0) {
      }
    }
    if (inotify_idx >= 0 && (pfds[inotify_idx].revents & POLLIN)) {
      alignas(struct inotify_event) char buf[2048];
      while (true) {
        ssize_t n = read(inotify_fd, buf, sizeof(buf));
        if (n <= 0) break;
        ssize_t off = 0;
        while (off + static_cast<ssize_t>(sizeof(struct inotify_event)) <= n) {
          const auto* ev = reinterpret_cast<const struct inotify_event*>(buf + off);
          if ((ev->mask & IN_Q_OVERFLOW) != 0) {
            woke_by_config_event = true;
          } else if (ev->wd == data_wd) {
            if (ev->len > 0) {
              size_t max_name = static_cast<size_t>(
                  std::min<ssize_t>(static_cast<ssize_t>(ev->len),
                                    n - off - static_cast<ssize_t>(sizeof(struct inotify_event))));
              std::string name = safe_fixed_string(ev->name, max_name);
              if (name == "config.v1") {
                woke_by_config_event = true;
              }
            }
          }
          ssize_t step = static_cast<ssize_t>(sizeof(struct inotify_event) + ev->len);
          if (step <= 0) break;
          off += step;
        }
      }
    }

    ConfigStatStamp cur_stamp = stat_config_file();
    bool cfg_changed = !have_stamp || (cur_stamp != last_stamp) || woke_by_config_event;
    if (cfg_changed) {
      cached_parsed = load_live_config();
      last_stamp = cur_stamp;
      have_stamp = true;
    }

    int64_t now = now_epoch_sec();
    std::lock_guard<std::mutex> lock(st.mu);
    if (cfg_changed) {
      if (cached_parsed.ok) {
        st.last_config_gen = cached_parsed.config.generation;
      }
      for (auto& [k, slot] : st.shm_slots) {
        write_live_policy_shm(
            slot.live_ptr,
            build_live_policy_snapshot(cached_parsed, slot.uid, slot.package_name, now));
      }
    }

    // Phase 4: Synchronize out-of-band BundleShm directories into per-package RO SHM slots.
    bool bundle_active = cached_parsed.ok &&
                         cached_parsed.config.enabled &&
                         is_scope_within_limit(cached_parsed.config) &&
                         cached_parsed.config.is_capture_live(now) &&
                         cached_parsed.config.bundle_transport == BundleTransport::kShm &&
                         !cached_parsed.config.bundle_dir.empty() &&
                         cached_parsed.config.session_mac_gen > 0;
    uint64_t active_gen = bundle_active ? cached_parsed.config.session_mac_gen : 0;
    if (active_gen != last_bundle_gen) {
      for (auto& [k, slot] : st.shm_slots) {
        if (slot.bundle_ptr != nullptr) clear_bundle_shm(slot.bundle_ptr);
      }
      st.bundle_cache.clear();
      st.bundle_cache_gen = active_gen;
      reset_bundle_watches();
      last_bundle_gen = active_gen;
    }
    if (bundle_active) {
      const std::string& bdir = cached_parsed.config.bundle_dir;
      std::string gen_dir = bdir + "/" + std::to_string(active_gen);
      ensure_bundle_watch(bdir);
      ensure_bundle_watch(gen_dir);
      std::unordered_set<std::string> swept_pkgs;
      for (const auto& [k, slot] : st.shm_slots) {
        if (slot.bundle_ptr == nullptr) continue;
        if (!swept_pkgs.insert(slot.package_name).second) continue;
        ensure_bundle_watch(gen_dir + "/" + slot.package_name);
        sweep_bundle_dir_for_pkg_locked(st, bdir, active_gen, slot.package_name);
      }
    }

    HarvestSummary harvested = harvest_all_shm_telemetry_locked(st, now);
    if (cfg_changed || harvested.urgent) {
      flush_status_locked(st, true);
    } else if (harvested.any_change) {
      flush_status_locked(st, false, /*min_interval_sec=*/2);
    }
  }
}

void ensure_shm_watcher_started(CompanionState& st) {
  std::call_once(st.watcher_once, [&st]() {
    st.wake_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    std::thread(shm_watcher_loop).detach();
  });
}

bool handle_attach_shm(int client,
                       const std::string& pkg,
                       uint32_t uid,
                       int32_t pid,
                       const std::vector<uint8_t>& payload) {
  AttachShmResp resp{};
  if (payload.size() != sizeof(AttachShmReq) || pkg.empty() || pid <= 0) {
    resp.error_code = 1;
    send_ipc_frame(client, IpcOp::kAttachShm, &resp, sizeof(resp));
    return false;
  }

  AttachShmReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  if (req.pid != pid) {
    resp.error_code = 2;
    send_ipc_frame(client, IpcOp::kAttachShm, &resp, sizeof(resp));
    return false;
  }

  const bool has_bundle = (req.flags & kAttachShmHasBundle) != 0;
  uint8_t tag1 = 0;
  uint8_t tag2 = 0;
  uint8_t tag3 = 0;
  int live_fd = -1;
  int telem_fd = -1;
  int bundle_fd = -1;
  bool got_fds = recv_fd_msg(client, &tag1, &live_fd) &&
                 recv_fd_msg(client, &tag2, &telem_fd) &&
                 tag1 == 1 && tag2 == 2 && live_fd >= 0 && telem_fd >= 0 &&
                 (!has_bundle ||
                  (recv_fd_msg(client, &tag3, &bundle_fd) && tag3 == 3 && bundle_fd >= 0));
  if (!got_fds) {
    if (live_fd >= 0) close(live_fd);
    if (telem_fd >= 0) close(telem_fd);
    if (bundle_fd >= 0) close(bundle_fd);
    resp.error_code = 3;
    send_ipc_frame(client, IpcOp::kAttachShm, &resp, sizeof(resp));
    return false;
  }

  struct stat st_live{};
  struct stat st_telem{};
  struct stat st_bundle{};
  bool valid_stats = fstat(live_fd, &st_live) == 0 && fstat(telem_fd, &st_telem) == 0 &&
                     st_live.st_size >= static_cast<off_t>(kShmPageSize) &&
                     st_telem.st_size >= static_cast<off_t>(kShmPageSize) &&
                     (!has_bundle || (fstat(bundle_fd, &st_bundle) == 0 &&
                                      st_bundle.st_size >= static_cast<off_t>(kBundleShmSize)));
  void* live_map = MAP_FAILED;
  void* telem_map = MAP_FAILED;
  void* bundle_map = nullptr;
  if (valid_stats) {
    live_map = mmap(nullptr, kShmPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, live_fd, 0);
    telem_map = mmap(nullptr, kShmPageSize, PROT_READ, MAP_SHARED, telem_fd, 0);
    if (has_bundle) {
      bundle_map = mmap(nullptr, kBundleShmSize, PROT_READ | PROT_WRITE, MAP_SHARED, bundle_fd, 0);
    }
  }
  close(live_fd);
  close(telem_fd);
  if (bundle_fd >= 0) close(bundle_fd);

  if (live_map == MAP_FAILED || telem_map == MAP_FAILED ||
      (has_bundle && bundle_map == MAP_FAILED)) {
    if (live_map != MAP_FAILED) munmap(live_map, kShmPageSize);
    if (telem_map != MAP_FAILED) munmap(telem_map, kShmPageSize);
    if (has_bundle && bundle_map != MAP_FAILED) munmap(bundle_map, kBundleShmSize);
    resp.error_code = 4;
    send_ipc_frame(client, IpcOp::kAttachShm, &resp, sizeof(resp));
    return false;
  }

  int64_t now = now_epoch_sec();
  ConfigParseResult parsed = load_live_config();
  auto* live_ptr = static_cast<LivePolicyShm*>(live_map);
  auto* telem_ptr = static_cast<const TelemetryShm*>(telem_map);
  auto* bundle_ptr = has_bundle ? static_cast<BundleShm*>(bundle_map) : nullptr;
  write_live_policy_shm(live_ptr, build_live_policy_snapshot(parsed, uid, pkg, now));
  if (bundle_ptr != nullptr) {
    init_bundle_shm(bundle_ptr);
  }

  auto& st = state();
  {
    std::lock_guard<std::mutex> lock(st.mu);
    std::string key = proc_key(pkg, pid);
    auto old = st.shm_slots.find(key);
    if (old != st.shm_slots.end()) {
      unmap_shm_slot(old->second);
      st.shm_slots.erase(old);
    }
    ShmSlot slot;
    slot.package_name = pkg;
    slot.uid = uid;
    slot.pid = pid;
    slot.live_ptr = live_ptr;
    slot.telem_ptr = telem_ptr;
    slot.bundle_ptr = bundle_ptr;
    if (bundle_ptr != nullptr && parsed.ok && parsed.config.enabled &&
        is_scope_within_limit(parsed.config) &&
        parsed.config.is_capture_live(now) &&
        parsed.config.bundle_transport == BundleTransport::kShm &&
        parsed.config.session_mac_gen > 0) {
      replay_cached_bundles_to_slot_locked(st, pkg, bundle_ptr, parsed.config.session_mac_gen);
    }
    st.shm_slots.emplace(std::move(key), std::move(slot));
  }
  ensure_shm_watcher_started(st);
  wake_shm_watcher(st);

  resp.ok = 1;
  LOGI("Attached shared-memory live sync for %s (pid=%d)", pkg.c_str(), pid);
  return send_ipc_frame(client, IpcOp::kAttachShm, &resp, sizeof(resp));
}

void mark_ipc_disconnected_if_alive(const std::string& pkg, int32_t pid) {
  if (pkg.empty() || pid <= 0) return;
  // Brief grace period so a normal process exit finishes transitioning /proc/<pid>/stat.
  usleep(50000);
  if (!is_pid_alive_linux(pid)) return;

  int64_t now = now_epoch_sec();
  auto& st = state();
  std::lock_guard<std::mutex> lock(st.mu);
  auto it = st.procs.find(proc_key(pkg, pid));
  if (it == st.procs.end()) return;
  it->second.error_code = kErrorIpcDisconnected;
  if (it->second.static_tls_status == static_cast<uint32_t>(LayerStatus::kOk) ||
      it->second.static_tls_status == static_cast<uint32_t>(LayerStatus::kPending)) {
    it->second.static_tls_status = static_cast<uint32_t>(LayerStatus::kDegraded);
  }
  it->second.last_seen = now;
  LOGW("Companion IPC disconnected for live process %s (pid=%d); static TLS/permissive/key-refresh degraded",
       pkg.c_str(), pid);
  flush_status_locked(st, true);
}

void companion_handler(int client) {
  AxiomIpcHeader hdr{};
  std::vector<uint8_t> payload;
  if (!recv_ipc_frame(client, &hdr, &payload, kIpcTimeoutMs, kIpcTimeoutMs)) {
    close(client);
    return;
  }
  if (static_cast<IpcOp>(hdr.op) != IpcOp::kQueryPolicy) {
    close(client);
    return;
  }

  std::string connected_pkg;
  uint32_t connected_uid = 0;
  int32_t connected_pid = 0;
  bool keep_open =
      handle_query_policy(client, payload, &connected_pkg, &connected_uid, &connected_pid);
  if (!keep_open) {
    close(client);
    return;
  }

  while (recv_ipc_frame(client, &hdr, &payload, /*first_byte_timeout_ms=*/-1, kIpcTimeoutMs)) {
    switch (static_cast<IpcOp>(hdr.op)) {
      case IpcOp::kAttachShm:
        if (handle_attach_shm(client, connected_pkg, connected_uid, connected_pid, payload)) {
          // Shared memory owns live sync and telemetry; close the handshake socket cleanly.
          close(client);
          return;
        }
        break;
      case IpcOp::kReportInit:
        handle_report_init(payload);
        break;
      case IpcOp::kReportEvent:
        handle_report_event(payload);
        break;
      case IpcOp::kQueryLive:
        if (!handle_query_live(client, connected_uid, connected_pkg)) {
          close(client);
          mark_ipc_disconnected_if_alive(connected_pkg, connected_pid);
          return;
        }
        break;
      default:
        close(client);
        mark_ipc_disconnected_if_alive(connected_pkg, connected_pid);
        return;
    }
  }
  close(client);
  mark_ipc_disconnected_if_alive(connected_pkg, connected_pid);
}

}  // namespace
}  // namespace axiom

REGISTER_ZYGISK_COMPANION(axiom::companion_handler)
