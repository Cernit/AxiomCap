#include <android/log.h>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <unistd.h>
#include <vector>

#include "config_parser.h"
#include "ipc_io.h"
#include "java_hooks.h"
#include "native_hooks.h"
#include "protocol.h"
#include "zygisk.hpp"

#define LOG_TAG "AxiomUnpinModule"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace axiom {

namespace {

uint32_t current_abi_id() {
#if defined(__aarch64__)
  return 1;
#elif defined(__x86_64__)
  return 2;
#elif defined(__arm__)
  return 3;
#else
  return 0;
#endif
}

std::string read_jstring(JNIEnv* env, jstring jstr) {
  if (env == nullptr || jstr == nullptr) return "";
  const char* chars = env->GetStringUTFChars(jstr, nullptr);
  if (chars == nullptr) return "";
  std::string out(chars);
  env->ReleaseStringUTFChars(jstr, chars);
  return out;
}

std::string derive_package_name(const std::string& nice_name, const std::string& data_dir) {
  if (!nice_name.empty()) {
    std::string base(extract_base_package(nice_name));
    if (is_valid_package_name(base)) return base;
  }
  if (!data_dir.empty()) {
    size_t slash = data_dir.find_last_of('/');
    std::string tail = (slash == std::string::npos) ? data_dir : data_dir.substr(slash + 1);
    if (is_valid_package_name(tail)) return tail;
  }
  return "";
}

std::string read_local_boot_id() {
  int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
  if (fd < 0) return "";
  char buf[64] = {0};
  ssize_t n = read(fd, buf, sizeof(buf) - 1);
  close(fd);
  if (n <= 0) return "";
  std::string out(buf, static_cast<size_t>(n));
  while (!out.empty() && (out.back() == '\n' || out.back() == '\r' || out.back() == ' ')) {
    out.pop_back();
  }
  return out;
}

// Requests an open FD for the separate LGPL-3.0 liblsplant.so from Companion during
// preAppSpecialize and maps it via android_dlopen_ext(ANDROID_DLEXT_USE_LIBRARY_FD).
void* fetch_and_load_lsplant(int companion_fd) {
  if (companion_fd < 0) return nullptr;
  GetLsplantFdReq req{};
  req.abi_id = current_abi_id();

  AxiomIpcHeader hdr{};
  std::vector<uint8_t> resp_bytes;
  bool ok = send_ipc_frame(companion_fd, IpcOp::kGetLsplantFd, &req, sizeof(req)) &&
            recv_ipc_frame(companion_fd, &hdr, &resp_bytes) &&
            static_cast<IpcOp>(hdr.op) == IpcOp::kGetLsplantFd &&
            resp_bytes.size() == sizeof(GetLsplantFdResp);
  if (!ok) {
    LOGW("OP_GET_LSPLANT_FD failed");
    return nullptr;
  }
  GetLsplantFdResp resp{};
  std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
  if (resp.has_fd == 0) {
    LOGW("Companion did not supply liblsplant.so FD (err=%u)", resp.error_code);
    return nullptr;
  }
  uint8_t tag = 0;
  int lsplant_fd = -1;
  if (!recv_fd_msg(companion_fd, &tag, &lsplant_fd) || lsplant_fd < 0) {
    LOGW("Failed to receive liblsplant.so FD over SCM_RIGHTS");
    return nullptr;
  }
  void* handle = load_lsplant_from_fd(lsplant_fd);
  close(lsplant_fd);
  return handle;
}

class AxiomUnpinModule : public zygisk::ModuleBase {
 public:
  void onLoad(zygisk::Api* api, JNIEnv* env) override {
    api_ = api;
    env_ = env;
  }

  void preServerSpecialize(zygisk::ServerSpecializeArgs* /*args*/) override {
    // Never stay loaded inside system_server.
    if (api_ != nullptr) {
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }
  }

  void preAppSpecialize(zygisk::AppSpecializeArgs* args) override {
    if (api_ == nullptr || args == nullptr) return;

    // Never hook child zygote (e.g. WebView zygote / app zygote).
    if (args->is_child_zygote != nullptr && *(args->is_child_zygote)) {
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    uint32_t uid = static_cast<uint32_t>(args->uid);
    std::string nice_name = read_jstring(env_, args->nice_name);
    std::string data_dir = read_jstring(env_, args->app_data_dir);
    std::string pkg = derive_package_name(nice_name, data_dir);

    // Fast local blocklist & UID check before touching companion socket.
    if (pkg.empty() || is_blocklisted_process(uid, pkg)) {
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    int fd = api_->connectCompanion();
    if (fd < 0) {
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }
    fcntl(fd, F_SETFD, FD_CLOEXEC);

    QueryPolicyReq req{};
    req.uid = uid;
    req.pid = getpid();
    req.abi_id = current_abi_id();
    std::string boot_id = read_local_boot_id();
    copy_cstr(req.boot_id, sizeof(req.boot_id), boot_id.c_str());
    copy_cstr(req.package_name, sizeof(req.package_name), pkg.c_str());
    copy_cstr(req.process_name, sizeof(req.process_name), nice_name.c_str());
    copy_cstr(req.app_data_dir, sizeof(req.app_data_dir), data_dir.c_str());

    AxiomIpcHeader hdr{};
    std::vector<uint8_t> resp_bytes;
    bool ok = send_ipc_frame(fd, IpcOp::kQueryPolicy, &req, sizeof(req)) &&
              recv_ipc_frame(fd, &hdr, &resp_bytes) &&
              static_cast<IpcOp>(hdr.op) == IpcOp::kQueryPolicy &&
              resp_bytes.size() >= sizeof(QueryPolicyRespHeader);

    if (!ok) {
      close(fd);
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    QueryPolicyRespHeader resp{};
    std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
    if (resp.should_hook == 0 ||
        resp.ca_der_len > kMaxCaDerSize ||
        resp_bytes.size() != sizeof(QueryPolicyRespHeader) + resp.ca_der_len) {
      close(fd);
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    // Load separate LGPL-3.0 liblsplant.so while still in zygote context if Phase 2 Java hooks
    // are enabled. Any failure yields nullptr and gracefully degrades to Phase 1 Native Hooks.
    void* lsplant_handle = nullptr;
    if ((resp.flags & kFlagEnableJava) != 0) {
      lsplant_handle = fetch_and_load_lsplant(fd);
    }

    // Exempt the connected companion socket so postAppSpecialize and runtime hooks
    // can send OP_REPORT_INIT, OP_REPORT_EVENT, OP_QUERY_LIVE, and DEX cache RPCs.
    if (!api_->exemptFd(fd)) {
      LOGW("exemptFd failed for %s; closing companion socket", pkg.c_str());
      close(fd);
      fd = -1;
    }

    should_hook_ = true;
    policy_.package_name = std::move(pkg);
    policy_.pid = getpid();
    policy_.uid = uid;
    policy_.generation = resp.generation;
    policy_.flags = resp.flags;
    policy_.companion_fd = fd;
    policy_.lsplant_handle = lsplant_handle;
    if (resp.ca_der_len > 0) {
      const uint8_t* ca_ptr = resp_bytes.data() + sizeof(QueryPolicyRespHeader);
      policy_.ca_der.assign(ca_ptr, ca_ptr + resp.ca_der_len);
    }
  }

  void postAppSpecialize(const zygisk::AppSpecializeArgs* /*args*/) override {
    if (!should_hook_) return;
    policy_.pid = getpid();
    bool want_java = policy_.enable_java();
    void* lsplant_handle = policy_.lsplant_handle;
    std::string pkg = policy_.package_name;

    LOGI("Installing hooks for %s (pid=%d, gen=%llu, native=%d, flutter=%d, java=%d)",
         pkg.c_str(), policy_.pid, static_cast<unsigned long long>(policy_.generation),
         policy_.enable_native() ? 1 : 0, policy_.enable_flutter() ? 1 : 0, want_java ? 1 : 0);

    InitOutcome outcome = install_native_hooks(std::move(policy_));
    if (want_java) {
      install_java_hooks(env_, lsplant_handle, pkg, &outcome);
    }
    send_init_report(outcome);
  }

 private:
  zygisk::Api* api_ = nullptr;
  JNIEnv* env_ = nullptr;
  bool should_hook_ = false;
  RuntimePolicy policy_;
};

}  // namespace
}  // namespace axiom

REGISTER_ZYGISK_MODULE(axiom::AxiomUnpinModule)
