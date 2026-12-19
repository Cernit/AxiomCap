#pragma once

#include <cstdint>
#include <map>
#include <string>
#include <string_view>

namespace axiom {

struct BreakerEntry {
  std::string package;
  uint32_t pending_launches = 0;
  int64_t last_attempt_ts = 0;
  bool tripped = false;
  std::string reason;
};

class CrashBreaker {
 public:
  static constexpr int64_t kWindowSec = 60;
  static constexpr uint32_t kMaxPendingBeforeTrip = 2;

  // Called when Companion is about to return should_hook=1 for `pkg`.
  // Returns true if hooking is allowed (and increments pending_launches).
  // Returns false if `pkg` is already tripped or trips right now.
  bool on_launch_attempt(std::string_view pkg, int64_t now_sec, std::string_view stage = "init_crash");

  // Called when target process completes hook initialization (OP_REPORT_INIT).
  void on_init_complete(std::string_view pkg, int64_t now_sec);

  // Resets one package or all packages ("ALL").
  bool reset(std::string_view pkg_or_all);

  bool is_tripped(std::string_view pkg) const;
  const BreakerEntry* find(std::string_view pkg) const;
  const std::map<std::string, BreakerEntry>& entries() const { return entries_; }

  std::string serialize() const;
  bool deserialize(std::string_view text);

 private:
  std::map<std::string, BreakerEntry> entries_;
};

}  // namespace axiom
