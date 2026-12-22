#pragma once

#include <cstdint>
#include <map>
#include <string>
#include <string_view>
#include <vector>

namespace axiom {

struct ActiveLaunch {
  int32_t pid = 0;
  int64_t ts = 0;
  std::string stage;
};

struct BreakerEntry {
  std::string package;
  uint32_t pending_launches = 0;
  int64_t last_attempt_ts = 0;
  bool tripped = false;
  std::string reason;
  std::vector<ActiveLaunch> active_launches;
};

class CrashBreaker {
 public:
  static constexpr int64_t kWindowSec = 60;
  static constexpr int64_t kConcurrentGraceSec = 5;
  static constexpr uint32_t kMaxPendingBeforeTrip = 2;
  static constexpr size_t kMaxActiveLaunchesPerPkg = 32;

  using PidAliveFn = bool (*)(int32_t pid);

  void set_pid_alive_checker(PidAliveFn fn) { pid_alive_fn_ = fn; }

  // Called when Companion is about to return should_hook=1 for `pkg`.
  // When `pid > 0`, distinguishes concurrent multi-process startup from serial init crashes:
  // previously launched PIDs that are still alive do NOT count toward tripping; only PIDs
  // that exited before OP_REPORT_INIT increment `pending_launches`.
  // When `pid <= 0`, preserves legacy single-process counter semantics.
  bool on_launch_attempt(std::string_view pkg,
                         int64_t now_sec,
                         std::string_view stage = "init_crash",
                         int32_t pid = 0);

  // Called when target process completes hook initialization (OP_REPORT_INIT).
  void on_init_complete(std::string_view pkg, int64_t now_sec, int32_t pid = 0);

  // Resets one package or all packages ("ALL").
  bool reset(std::string_view pkg_or_all);

  bool is_tripped(std::string_view pkg) const;
  const BreakerEntry* find(std::string_view pkg) const;
  const std::map<std::string, BreakerEntry>& entries() const { return entries_; }

  std::string serialize() const;
  bool deserialize(std::string_view text);

 private:
  std::map<std::string, BreakerEntry> entries_;
  PidAliveFn pid_alive_fn_ = nullptr;
};

}  // namespace axiom
