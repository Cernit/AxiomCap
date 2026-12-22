#include <android/log.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <map>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include "breaker.h"
#include "config_parser.h"
#include "ipc_io.h"
#include "protocol.h"
#include "zygisk.hpp"

#define LOG_TAG "AxiomUnpinCompanion"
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
  std::map<std::string, ProcRecord> procs;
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
  write_file_atomic(kBreakerPath, st.breaker.serialize());
}

void prune_procs_locked(CompanionState& st) {
  constexpr size_t kMaxProcs = 32;
  while (st.procs.size() > kMaxProcs) {
    auto oldest = st.procs.begin();
    for (auto it = st.procs.begin(); it != st.procs.end(); ++it) {
      if (it->second.last_seen < oldest->second.last_seen) oldest = it;
    }
    st.procs.erase(oldest);
  }
}

void flush_status_locked(CompanionState& st, bool force) {
  int64_t now = now_epoch_sec();
  if (!force && (now - st.last_status_flush_ts) < 10) return;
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

  if (!matches_target_scope(cfg, req.uid, base_pkg)) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kOutOfScope);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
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
  }
  flush_status_locked(st, true);
}

bool handle_query_live(int client) {
  QueryLiveResp resp{};
  int64_t now = now_epoch_sec();
  ConfigParseResult parsed = load_live_config();
  if (parsed.ok) {
    const UnpinConfig& cfg = parsed.config;
    bool live = cfg.is_capture_live(now);
    resp.enabled = cfg.enabled ? 1 : 0;
    resp.capture_active = (cfg.enabled && live) ? 1 : 0;
    resp.permissive = (cfg.enabled && live && cfg.mode == PolicyMode::kPermissive) ? 1 : 0;
    resp.generation = cfg.generation;
    resp.session_mac_gen = cfg.session_mac_gen;
    if (resp.capture_active != 0 && cfg.has_session_mac_key) {
      resp.has_mac_key = 1;
      std::memcpy(resp.session_mac_key, cfg.session_mac_key.data(), 32);
    }
    copy_cstr(resp.ca_sha256, sizeof(resp.ca_sha256), cfg.ca_sha256.c_str());
    copy_cstr(resp.ca_subject_hash, sizeof(resp.ca_subject_hash), cfg.ca_subject_hash.c_str());
  }
  return send_ipc_frame(client, IpcOp::kQueryLive, &resp, sizeof(resp));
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
  int32_t connected_pid = 0;
  bool keep_open = handle_query_policy(client, payload, &connected_pkg, &connected_pid);
  if (!keep_open) {
    close(client);
    return;
  }

  while (recv_ipc_frame(client, &hdr, &payload, /*first_byte_timeout_ms=*/-1, kIpcTimeoutMs)) {
    switch (static_cast<IpcOp>(hdr.op)) {
      case IpcOp::kReportInit:
        handle_report_init(payload);
        break;
      case IpcOp::kReportEvent:
        handle_report_event(payload);
        break;
      case IpcOp::kQueryLive:
        if (!handle_query_live(client)) {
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
