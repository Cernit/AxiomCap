#include <android/log.h>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <vector>

#include "config_parser.h"
#include "ipc_io.h"
#include "java_provider_init.h"
#include "jni_conscrypt_hooks.h"
#include "native_hooks.h"
#include "protocol.h"
#include "shm_ipc.h"
#include "zygisk.hpp"

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

#ifdef AXIOM_DEBUG_LOGS
#define LOG_TAG "tls_mod"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#else
#define LOGI(...) ((void)0)
#define LOGW(...) ((void)0)
#endif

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
  if (chars == nullptr) {
    if (env->ExceptionCheck()) env->ExceptionClear();
    return "";
  }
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

int create_memfd_sized(const char* name, size_t size) {
#ifdef __NR_memfd_create
  int fd = static_cast<int>(syscall(__NR_memfd_create, name, static_cast<unsigned int>(MFD_CLOEXEC)));
  if (fd < 0) return -1;
  if (ftruncate(fd, static_cast<off_t>(size)) != 0) {
    close(fd);
    return -1;
  }
  return fd;
#else
  (void)name;
  (void)size;
  return -1;
#endif
}

void* mmap_ro_memfd(int fd, size_t size) {
  void* ptr = MAP_FAILED;
  char proc_fd_path[64];
  std::snprintf(proc_fd_path, sizeof(proc_fd_path), "/proc/self/fd/%d", fd);
  int ro_fd = open(proc_fd_path, O_RDONLY | O_CLOEXEC);
  if (ro_fd >= 0) {
    ptr = mmap(nullptr, size, PROT_READ, MAP_SHARED, ro_fd, 0);
    close(ro_fd);
  }
  if (ptr == MAP_FAILED) {
    ptr = mmap(nullptr, size, PROT_READ, MAP_SHARED, fd, 0);
  }
  return ptr;
}

// Establishes zero-FD shared-memory channels (live policy RO + telemetry RW + optional
// BundleShm RO) during preAppSpecialize so no file descriptors need exemptFd().
bool try_attach_shm(int comp_fd,
                    int32_t pid,
                    uint64_t generation,
                    bool want_bundle_shm,
                    const LivePolicyShm** live_out,
                    TelemetryShm** telem_out,
                    const BundleShm** bundle_out) {
  *live_out = nullptr;
  *telem_out = nullptr;
  *bundle_out = nullptr;

  int live_fd = create_memfd_sized("m0", kShmPageSize);
  int telem_fd = create_memfd_sized("m1", kShmPageSize);
  int bundle_fd = want_bundle_shm ? create_memfd_sized("m2", kBundleShmSize) : -1;
  if (live_fd < 0 || telem_fd < 0 || (want_bundle_shm && bundle_fd < 0)) {
    if (live_fd >= 0) close(live_fd);
    if (telem_fd >= 0) close(telem_fd);
    if (bundle_fd >= 0) close(bundle_fd);
    return false;
  }

  void* live_map = mmap_ro_memfd(live_fd, kShmPageSize);
  void* telem_map = mmap(nullptr, kShmPageSize, PROT_READ | PROT_WRITE, MAP_SHARED, telem_fd, 0);
  void* bundle_map = want_bundle_shm ? mmap_ro_memfd(bundle_fd, kBundleShmSize) : nullptr;
  if (live_map == MAP_FAILED || telem_map == MAP_FAILED ||
      (want_bundle_shm && bundle_map == MAP_FAILED)) {
    if (live_map != MAP_FAILED) munmap(live_map, kShmPageSize);
    if (telem_map != MAP_FAILED) munmap(telem_map, kShmPageSize);
    if (want_bundle_shm && bundle_map != MAP_FAILED) munmap(bundle_map, kBundleShmSize);
    close(live_fd);
    close(telem_fd);
    if (bundle_fd >= 0) close(bundle_fd);
    return false;
  }

  auto* telem_shm = static_cast<TelemetryShm*>(telem_map);
  init_telemetry_shm(telem_shm, generation);

  AttachShmReq req{};
  req.pid = pid;
  req.flags = want_bundle_shm ? kAttachShmHasBundle : 0;
  bool sent = send_ipc_frame(comp_fd, IpcOp::kAttachShm, &req, sizeof(req)) &&
              send_fd_msg(comp_fd, 1, live_fd) &&
              send_fd_msg(comp_fd, 2, telem_fd) &&
              (!want_bundle_shm || send_fd_msg(comp_fd, 3, bundle_fd));
  close(live_fd);
  close(telem_fd);
  if (bundle_fd >= 0) close(bundle_fd);

  AxiomIpcHeader hdr{};
  std::vector<uint8_t> resp_bytes;
  bool ok = sent &&
            recv_ipc_frame(comp_fd, &hdr, &resp_bytes) &&
            static_cast<IpcOp>(hdr.op) == IpcOp::kAttachShm &&
            resp_bytes.size() == sizeof(AttachShmResp);
  if (ok) {
    AttachShmResp resp{};
    std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
    ok = (resp.ok != 0);
  }

  if (!ok) {
    munmap(live_map, kShmPageSize);
    munmap(telem_map, kShmPageSize);
    if (want_bundle_shm && bundle_map != nullptr) munmap(bundle_map, kBundleShmSize);
    return false;
  }

  *live_out = static_cast<const LivePolicyShm*>(live_map);
  *telem_out = telem_shm;
  if (want_bundle_shm) {
    *bundle_out = static_cast<const BundleShm*>(bundle_map);
  }
  return true;
}

class AxiomUnpinModule : public zygisk::ModuleBase {
 public:
  void onLoad(zygisk::Api* api, JNIEnv* env) override {
    api_ = api;
    env_ = env;
  }

  void preServerSpecialize(zygisk::ServerSpecializeArgs* /*args*/) override {
    if (api_ != nullptr) {
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }
  }

  void preAppSpecialize(zygisk::AppSpecializeArgs* args) override {
    if (api_ == nullptr || args == nullptr) return;

    if (args->is_child_zygote != nullptr && *(args->is_child_zygote)) {
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    uint32_t uid = static_cast<uint32_t>(args->uid);
    std::string nice_name = read_jstring(env_, args->nice_name);
    std::string data_dir = read_jstring(env_, args->app_data_dir);
    std::string pkg = derive_package_name(nice_name, data_dir);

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
              resp_bytes.size() == sizeof(QueryPolicyRespHeader);

    if (!ok) {
      close(fd);
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    QueryPolicyRespHeader resp{};
    std::memcpy(&resp, resp_bytes.data(), sizeof(resp));
    if (resp.should_hook == 0) {
      close(fd);
      api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
      return;
    }

    const LivePolicyShm* live_shm = nullptr;
    TelemetryShm* telem_shm = nullptr;
    const BundleShm* bundle_shm = nullptr;
    const bool want_bundle_shm = (resp.flags & kFlagBundleTransportShm) != 0;
    if (try_attach_shm(fd, req.pid, resp.generation, want_bundle_shm,
                       &live_shm, &telem_shm, &bundle_shm)) {
      close(fd);
      fd = -1;
    } else if (!api_->exemptFd(fd)) {
      LOGW("exemptFd failed for %s; closing companion socket", pkg.c_str());
      close(fd);
      fd = -1;
    }

    should_hook_ = true;
    auto* p = (policy_ != nullptr) ? policy_ : (policy_ = new RuntimePolicy());
    p->package_name = std::move(pkg);
    p->pid = getpid();
    p->uid = uid;
    p->generation = resp.generation;
    p->flags = resp.flags;
    p->session_mac_gen = resp.session_mac_gen;
    p->has_mac_key = (resp.has_mac_key != 0);
    if (p->has_mac_key) {
      std::memcpy(p->session_mac_key.data(), resp.session_mac_key, 32);
    }
    p->ca_sha256 = safe_fixed_string(resp.ca_sha256, sizeof(resp.ca_sha256));
    p->ca_subject_hash =
        safe_fixed_string(resp.ca_subject_hash, sizeof(resp.ca_subject_hash));
    p->companion_fd = fd;
    p->live_shm = live_shm;
    p->telem_shm = telem_shm;
    p->bundle_shm = bundle_shm;
  }

  void postAppSpecialize(const zygisk::AppSpecializeArgs* /*args*/) override {
    if (!should_hook_ || policy_ == nullptr) return;
    RuntimePolicy policy = std::move(*policy_);
    delete policy_;
    policy_ = nullptr;

    policy.pid = getpid();
    bool want_java = policy.enable_java();
    JavaProviderMode provider_mode = policy.java_provider_mode();
    std::string ca_sha256 = policy.ca_sha256;
    std::string ca_subject_hash = policy.ca_subject_hash;
    std::string pkg = policy.package_name;

    LOGI("Installing hooks for %s (pid=%d, gen=%llu)",
         pkg.c_str(), policy.pid, static_cast<unsigned long long>(policy.generation));

    InitOutcome outcome = install_native_hooks(std::move(policy));
    if (want_java) {
      bool jni_ok = install_conscrypt_jni_hooks(api_, env_);
      // Re-scan native PLT hooks after NativeCrypto class init so libjavacrypto.so
      // is discovered even if Zygote did not preload it or dl_monitor missed its load.
      refresh_native_tls_plt_hooks();
      bool prov_ok = install_java_provider(
          env_, ca_sha256, ca_subject_hash, provider_mode, is_javacrypto_plt_ready(), &outcome);
      if (jni_ok && prov_ok) {
        outcome.java_status = LayerStatus::kOk;
      } else if (jni_ok || prov_ok) {
        outcome.java_status = LayerStatus::kDegraded;
        report_runtime_event(EventType::kJavaDegraded, jni_ok ? 2 : 1);
      } else {
        outcome.java_status = LayerStatus::kFailed;
        report_runtime_event(EventType::kJavaDegraded, 3);
      }
    }
    send_init_report(outcome);
  }

 private:
  zygisk::Api* api_ = nullptr;
  JNIEnv* env_ = nullptr;
  bool should_hook_ = false;
  // Kept as a raw pointer so AxiomUnpinModule remains trivially destructible and
  // REGISTER_ZYGISK_MODULE's static instance never registers a __cxa_atexit callback.
  RuntimePolicy* policy_ = nullptr;
};

}  // namespace
}  // namespace axiom

REGISTER_ZYGISK_MODULE(axiom::AxiomUnpinModule)
