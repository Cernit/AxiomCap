#include <android/log.h>
#include <cerrno>
#include <csignal>
#include <cstdio>
#include <ctime>
#include <fcntl.h>
#include <map>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include "breaker.h"
#include "ca_verifier.h"
#include "config_parser.h"
#include "dex_scanner.h"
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
  uint32_t flutter_status = static_cast<uint32_t>(LayerStatus::kDisabled);
  uint32_t error_code = 0;
  uint64_t native_hits = 0;
  uint64_t flutter_hits = 0;
  uint64_t java_hits = 0;
  uint64_t ca_mismatch = 0;
  uint64_t flutter_miss = 0;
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
  uint64_t total_flutter_bypass = 0;
  uint64_t total_ca_mismatch = 0;
  uint64_t total_flutter_miss = 0;
  // Keyed by "pkg:pid"
  std::map<std::string, ProcRecord> procs;
};

CompanionState& state() {
  static CompanionState* instance = new CompanionState();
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

bool write_file_atomic(const char* path, std::string_view content) {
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
    fsync(fd);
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
  out += "total_flutter_bypass=" + std::to_string(st.total_flutter_bypass) + "\n";
  out += "total_ca_mismatch=" + std::to_string(st.total_ca_mismatch) + "\n";
  out += "total_flutter_miss=" + std::to_string(st.total_flutter_miss) + "\n";
  for (const auto& [key, rec] : st.procs) {
    out += "proc=" + rec.package_name + "|" + std::to_string(rec.pid) + "|" +
           std::to_string(rec.generation) + "|" + std::to_string(rec.native_status) + "|" +
           std::to_string(rec.java_status) + "|" + std::to_string(rec.flutter_status) + "|" +
           std::to_string(rec.error_code) + "|" + std::to_string(rec.native_hits) + "|" +
           std::to_string(rec.flutter_hits) + "|" + std::to_string(rec.java_hits) + "|" +
           std::to_string(rec.ca_mismatch) + "|" + std::to_string(rec.flutter_miss) + "|" +
           std::to_string(rec.last_seen) + "\n";
  }
  write_file_atomic(kStatusPath, out);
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

// Returns true if client should keep the socket open (hook granted).
bool handle_query_policy(int client, const std::vector<uint8_t>& payload) {
  QueryPolicyRespHeader resp{};
  std::vector<uint8_t> ca_der;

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

  bool capture_live = cfg.is_capture_live(now);
  bool effective_permissive = (cfg.mode == PolicyMode::kPermissive && capture_live);

  // Validate DebugCa whenever present, and strictly require it unless effective permissive is live.
  bool ca_valid = false;
  if (!cfg.ca_der.empty()) {
    CaVerifier verifier;
    ca_valid = verifier.load_ca(cfg.ca_der.data(), cfg.ca_der.size());
  }
  if (!effective_permissive && !ca_valid) {
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kBadCa);
    flush_status_locked(st, false);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  // Crash circuit breaker check & registration
  reload_breaker_locked(st);
  bool allowed = st.breaker.on_launch_attempt(base_pkg, now, "init_crash");
  persist_breaker_locked(st);
  if (!allowed) {
    LOGW("Circuit breaker tripped for %s; skipping hook", base_pkg.c_str());
    resp.skip_reason = static_cast<uint32_t>(SkipReason::kTripped);
    flush_status_locked(st, true);
    send_ipc_frame(client, IpcOp::kQueryPolicy, &resp, sizeof(resp));
    return false;
  }

  uint32_t flags = 0;
  if (effective_permissive) flags |= kFlagPermissive;
  if (cfg.enable_native) flags |= kFlagEnableNative;
  if (cfg.enable_java) flags |= kFlagEnableJava;
  if (cfg.enable_flutter) flags |= kFlagEnableFlutter;
  if (capture_live) flags |= kFlagCaptureActive;

  resp.should_hook = 1;
  resp.skip_reason = static_cast<uint32_t>(SkipReason::kNone);
  resp.flags = flags;
  if (ca_valid) {
    ca_der = cfg.ca_der;
    resp.ca_der_len = static_cast<uint32_t>(ca_der.size());
  }

  ProcRecord rec;
  rec.package_name = base_pkg;
  rec.pid = req.pid;
  rec.generation = cfg.generation;
  rec.native_status = static_cast<uint32_t>(
      cfg.enable_native ? LayerStatus::kPending : LayerStatus::kDisabled);
  rec.java_status = static_cast<uint32_t>(
      cfg.enable_java ? LayerStatus::kPending : LayerStatus::kDisabled);
  rec.flutter_status = static_cast<uint32_t>(
      cfg.enable_flutter ? LayerStatus::kPending : LayerStatus::kDisabled);
  rec.last_seen = now;
  st.procs[proc_key(base_pkg, req.pid)] = std::move(rec);
  prune_procs_locked(st);
  flush_status_locked(st, true);

  std::vector<uint8_t> out(sizeof(resp) + ca_der.size());
  std::memcpy(out.data(), &resp, sizeof(resp));
  if (!ca_der.empty()) {
    std::memcpy(out.data() + sizeof(resp), ca_der.data(), ca_der.size());
  }
  LOGI("Granted hook for %s (pid=%d, gen=%llu, flags=0x%x)",
       base_pkg.c_str(), req.pid, static_cast<unsigned long long>(cfg.generation), flags);
  return send_ipc_frame(client, IpcOp::kQueryPolicy, out.data(), static_cast<uint32_t>(out.size()));
}

void handle_report_init(const std::vector<uint8_t>& payload) {
  if (payload.size() != sizeof(ReportInitReq)) return;
  ReportInitReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string base_pkg(extract_base_package(safe_fixed_string(req.package_name, sizeof(req.package_name))));
  if (!is_valid_package_name(base_pkg)) return;

  int64_t now = now_epoch_sec();
  auto& st = state();
  std::lock_guard<std::mutex> lock(st.mu);
  st.last_heartbeat_ts = now;

  reload_breaker_locked(st);
  st.breaker.on_init_complete(base_pkg, now);
  persist_breaker_locked(st);

  auto& rec = st.procs[proc_key(base_pkg, req.pid)];
  rec.package_name = base_pkg;
  rec.pid = req.pid;
  rec.generation = req.generation;
  rec.native_status = req.native_status;
  rec.java_status = req.java_status;
  rec.flutter_status = req.flutter_status;
  rec.error_code = req.error_code;
  rec.last_seen = now;
  prune_procs_locked(st);
  flush_status_locked(st, true);
}

void handle_report_event(const std::vector<uint8_t>& payload) {
  if (payload.size() != sizeof(ReportEventReq)) return;
  ReportEventReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string base_pkg(extract_base_package(safe_fixed_string(req.package_name, sizeof(req.package_name))));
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
    case EventType::kFlutterBypass:
      rec.flutter_hits += delta;
      st.total_flutter_bypass += delta;
      break;
    case EventType::kCaMismatchReject:
      rec.ca_mismatch += delta;
      st.total_ca_mismatch += delta;
      break;
    case EventType::kFlutterPatternMiss:
      rec.flutter_miss += delta;
      st.total_flutter_miss += delta;
      rec.flutter_status = static_cast<uint32_t>(LayerStatus::kDegraded);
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
  }
  return send_ipc_frame(client, IpcOp::kQueryLive, &resp, sizeof(resp));
}

const char* abi_name_from_id(uint32_t abi_id) {
  switch (abi_id) {
    case 1: return "arm64-v8a";
    case 2: return "x86_64";
    case 3: return "armeabi-v7a";
    default: return nullptr;
  }
}

bool ensure_dex_cache_dir() {
  if (!ensure_data_dir()) return false;
  struct stat st{};
  if (stat(kDexCacheDir, &st) != 0) {
    if (mkdir(kDexCacheDir, 0700) != 0 && errno != EEXIST) return false;
  }
  chown(kDexCacheDir, 0, 0);
  chmod(kDexCacheDir, 0700);
  return true;
}

bool handle_get_lsplant_fd(int client, const std::vector<uint8_t>& payload) {
  GetLsplantFdResp resp{};
  if (payload.size() != sizeof(GetLsplantFdReq)) {
    resp.error_code = 1;
    return send_ipc_frame(client, IpcOp::kGetLsplantFd, &resp, sizeof(resp));
  }
  GetLsplantFdReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  const char* abi = abi_name_from_id(req.abi_id);
  if (abi == nullptr) {
    resp.error_code = 2;
    return send_ipc_frame(client, IpcOp::kGetLsplantFd, &resp, sizeof(resp));
  }

  std::string path = std::string(kModuleDir) + "/lib/" + abi + "/liblsplant.so";
  int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    LOGW("Could not open %s (errno=%d)", path.c_str(), errno);
    resp.error_code = static_cast<uint32_t>(errno);
    return send_ipc_frame(client, IpcOp::kGetLsplantFd, &resp, sizeof(resp));
  }

  resp.has_fd = 1;
  bool ok = send_ipc_frame(client, IpcOp::kGetLsplantFd, &resp, sizeof(resp)) &&
            send_fd_msg(client, 1, fd);
  close(fd);
  return ok;
}

bool handle_query_dex_cache(int client, const std::vector<uint8_t>& payload) {
  QueryDexCacheRespHeader resp{};
  if (payload.size() != sizeof(QueryDexCacheReq)) {
    return send_ipc_frame(client, IpcOp::kQueryDexCache, &resp, sizeof(resp));
  }
  QueryDexCacheReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string base_pkg(extract_base_package(
      safe_fixed_string(req.package_name, sizeof(req.package_name))));
  if (!is_valid_package_name(base_pkg)) {
    return send_ipc_frame(client, IpcOp::kQueryDexCache, &resp, sizeof(resp));
  }

  std::string path = std::string(kDexCacheDir) + "/" + base_pkg + ".cache";
  std::string raw;
  std::vector<DexPinCandidate> parsed;
  if (read_file_bounded(path.c_str(), kMaxDexCacheWireSize, &raw) &&
      parse_dex_cache_file(raw, base_pkg, req.version_code, req.apk_mtime, &parsed)) {
    std::string wire = serialize_dex_candidates_wire(parsed);
    if (wire.size() <= kMaxDexCacheWireSize) {
      resp.found = 1;
      resp.wire_len = static_cast<uint32_t>(wire.size());
      std::vector<uint8_t> out(sizeof(resp) + wire.size());
      std::memcpy(out.data(), &resp, sizeof(resp));
      if (!wire.empty()) {
        std::memcpy(out.data() + sizeof(resp), wire.data(), wire.size());
      }
      return send_ipc_frame(client, IpcOp::kQueryDexCache, out.data(),
                            static_cast<uint32_t>(out.size()));
    }
  }
  return send_ipc_frame(client, IpcOp::kQueryDexCache, &resp, sizeof(resp));
}

void handle_store_dex_cache(const std::vector<uint8_t>& payload) {
  if (payload.size() < sizeof(StoreDexCacheReqHeader)) return;
  StoreDexCacheReqHeader req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  if (req.wire_len > kMaxDexCacheWireSize ||
      payload.size() != sizeof(StoreDexCacheReqHeader) + req.wire_len) {
    return;
  }
  std::string base_pkg(extract_base_package(
      safe_fixed_string(req.package_name, sizeof(req.package_name))));
  if (!is_valid_package_name(base_pkg) || is_blocklisted_package(base_pkg)) return;

  std::string_view wire(
      reinterpret_cast<const char*>(payload.data() + sizeof(StoreDexCacheReqHeader)),
      req.wire_len);
  std::vector<DexPinCandidate> validated;
  if (!parse_dex_candidates_wire(wire, &validated)) return;

  if (!ensure_dex_cache_dir()) return;
  std::string content =
      serialize_dex_cache_file(base_pkg, req.version_code, req.apk_mtime, validated);
  std::string path = std::string(kDexCacheDir) + "/" + base_pkg + ".cache";
  write_file_atomic(path.c_str(), content);
}

void handle_update_java_status(const std::vector<uint8_t>& payload) {
  if (payload.size() != sizeof(UpdateJavaStatusReq)) return;
  UpdateJavaStatusReq req{};
  std::memcpy(&req, payload.data(), sizeof(req));
  std::string base_pkg(extract_base_package(
      safe_fixed_string(req.package_name, sizeof(req.package_name))));
  if (!is_valid_package_name(base_pkg)) return;

  int64_t now = now_epoch_sec();
  auto& st = state();
  std::lock_guard<std::mutex> lock(st.mu);
  auto& rec = st.procs[proc_key(base_pkg, req.pid)];
  if (rec.package_name.empty()) {
    rec.package_name = base_pkg;
    rec.pid = req.pid;
  }
  rec.java_status = req.java_status;
  if (req.error_code != 0) rec.error_code = req.error_code;
  rec.last_seen = now;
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

  bool keep_open = handle_query_policy(client, payload);
  if (!keep_open) {
    close(client);
    return;
  }

  // Keep this connection open for the hooked target process (via Zygisk exemptFd)
  // so it can receive liblsplant.so FD, report init/events, query live capture state,
  // and read/write per-package DEX scanner caches without violating SELinux sandboxes.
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
          return;
        }
        break;
      case IpcOp::kGetLsplantFd:
        if (!handle_get_lsplant_fd(client, payload)) {
          close(client);
          return;
        }
        break;
      case IpcOp::kQueryDexCache:
        if (!handle_query_dex_cache(client, payload)) {
          close(client);
          return;
        }
        break;
      case IpcOp::kStoreDexCache:
        handle_store_dex_cache(payload);
        break;
      case IpcOp::kUpdateJavaStatus:
        handle_update_java_status(payload);
        break;
      default:
        close(client);
        return;
    }
  }
  close(client);
}

}  // namespace
}  // namespace axiom

REGISTER_ZYGISK_COMPANION(axiom::companion_handler)
