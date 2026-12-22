#include "breaker.h"

#include <charconv>

#include "config_parser.h"

namespace axiom {

namespace {

bool is_safe_reason(std::string_view s) {
  if (s.empty() || s.size() > 48) return false;
  for (char c : s) {
    bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
    if (!ok) return false;
  }
  return true;
}

template <typename T>
bool parse_decimal(std::string_view s, T* out) {
  if (s.empty()) return false;
  for (char c : s) {
    if (c < '0' || c > '9') return false;
  }
  T val = 0;
  auto [ptr, ec] = std::from_chars(s.data(), s.data() + s.size(), val);
  if (ec != std::errc{} || ptr != s.data() + s.size()) return false;
  *out = val;
  return true;
}

}  // namespace

bool CrashBreaker::on_launch_attempt(std::string_view pkg,
                                     int64_t now_sec,
                                     std::string_view stage,
                                     int32_t pid) {
  std::string key(pkg);
  auto& entry = entries_[key];
  if (entry.package.empty()) {
    entry.package = key;
  }

  if (entry.tripped) {
    return false;
  }

  std::string safe_stage = is_safe_reason(stage) ? std::string(stage) : "init_crash";
  bool within_window =
      entry.last_attempt_ts > 0 && now_sec >= entry.last_attempt_ts &&
      (now_sec - entry.last_attempt_ts) <= kWindowSec;

  if (pid <= 0) {
    if (within_window && entry.pending_launches >= kMaxPendingBeforeTrip) {
      entry.tripped = true;
      entry.last_attempt_ts = now_sec;
      if (entry.reason.empty()) {
        entry.reason = safe_stage;
      }
      return false;
    }

    if (!within_window) {
      entry.pending_launches = 1;
    } else {
      entry.pending_launches += 1;
    }
    entry.last_attempt_ts = now_sec;
    entry.reason = safe_stage;
    return true;
  }

  // PID-aware path: separate concurrent multi-process launches from dead/crashed init attempts.
  if (!within_window) {
    entry.pending_launches = 0;
    entry.reason.clear();
  }

  std::vector<ActiveLaunch> remaining;
  remaining.reserve(entry.active_launches.size() + 1);
  for (auto& al : entry.active_launches) {
    if (al.pid == pid) {
      // Same PID retrying or already tracked; replace below.
      continue;
    }
    if (now_sec < al.ts || (now_sec - al.ts) > kWindowSec) {
      // Outside rolling failure window or clock jumped backward; drop without penalizing.
      continue;
    }
    bool alive = (pid_alive_fn_ != nullptr)
                     ? pid_alive_fn_(al.pid)
                     : ((now_sec - al.ts) <= kConcurrentGraceSec);
    if (alive) {
      remaining.push_back(std::move(al));
    } else {
      entry.pending_launches += 1;
      if (!al.stage.empty()) {
        entry.reason = al.stage;
      }
    }
  }
  entry.active_launches = std::move(remaining);

  if (entry.pending_launches >= kMaxPendingBeforeTrip) {
    entry.tripped = true;
    entry.last_attempt_ts = now_sec;
    if (entry.reason.empty()) {
      entry.reason = safe_stage;
    }
    entry.active_launches.clear();
    return false;
  }

  if (entry.active_launches.size() >= kMaxActiveLaunchesPerPkg) {
    entry.active_launches.erase(entry.active_launches.begin());
  }
  entry.active_launches.push_back(ActiveLaunch{pid, now_sec, safe_stage});
  entry.last_attempt_ts = now_sec;
  if (entry.pending_launches == 0) {
    entry.reason = safe_stage;
  }
  return true;
}

void CrashBreaker::on_init_complete(std::string_view pkg, int64_t now_sec, int32_t pid) {
  auto it = entries_.find(std::string(pkg));
  if (it == entries_.end()) return;
  auto& entry = it->second;
  if (pid > 0) {
    std::vector<ActiveLaunch> remaining;
    remaining.reserve(entry.active_launches.size());
    for (auto& al : entry.active_launches) {
      if (al.pid != pid) {
        remaining.push_back(std::move(al));
      }
    }
    entry.active_launches = std::move(remaining);
  } else {
    entry.active_launches.clear();
  }
  entry.pending_launches = 0;
  entry.last_attempt_ts = now_sec;
  if (!entry.tripped) {
    entry.reason.clear();
  }
}

bool CrashBreaker::reset(std::string_view pkg_or_all) {
  if (pkg_or_all == "ALL") {
    entries_.clear();
    return true;
  }
  return entries_.erase(std::string(pkg_or_all)) > 0;
}

bool CrashBreaker::is_tripped(std::string_view pkg) const {
  auto it = entries_.find(std::string(pkg));
  return it != entries_.end() && it->second.tripped;
}

const BreakerEntry* CrashBreaker::find(std::string_view pkg) const {
  auto it = entries_.find(std::string(pkg));
  return it == entries_.end() ? nullptr : &it->second;
}

std::string CrashBreaker::serialize() const {
  std::string out;
  for (const auto& [pkg, e] : entries_) {
    if (!e.tripped && e.pending_launches == 0 && e.active_launches.empty()) continue;
    out += pkg;
    out.push_back('|');
    out += std::to_string(e.pending_launches);
    out.push_back('|');
    out += std::to_string(e.last_attempt_ts);
    out.push_back('|');
    out.push_back(e.tripped ? '1' : '0');
    out.push_back('|');
    out += e.reason.empty() ? "init_crash" : e.reason;
    if (!e.active_launches.empty()) {
      out.push_back('|');
      for (size_t i = 0; i < e.active_launches.size(); ++i) {
        if (i > 0) out.push_back(',');
        out += std::to_string(e.active_launches[i].pid);
        out.push_back(':');
        out += std::to_string(e.active_launches[i].ts);
        out.push_back(':');
        out += e.active_launches[i].stage.empty() ? "init_crash" : e.active_launches[i].stage;
      }
    }
    out.push_back('\n');
  }
  return out;
}

bool CrashBreaker::deserialize(std::string_view text) {
  entries_.clear();
  if (text.size() > 32768) return false;
  size_t pos = 0;
  while (pos < text.size()) {
    size_t nl = text.find('\n', pos);
    std::string_view line =
        (nl == std::string_view::npos) ? text.substr(pos) : text.substr(pos, nl - pos);
    pos = (nl == std::string_view::npos) ? text.size() : nl + 1;
    if (!line.empty() && line.back() == '\r') line.remove_suffix(1);
    if (line.empty()) continue;

    // pkg|pending|last_ts|tripped|reason[|pid:ts:stage,...]
    std::string_view parts[6];
    size_t start = 0;
    bool split_ok = true;
    for (int i = 0; i < 4; ++i) {
      size_t bar = line.find('|', start);
      if (bar == std::string_view::npos) {
        split_ok = false;
        break;
      }
      parts[i] = line.substr(start, bar - start);
      start = bar + 1;
    }
    if (!split_ok) continue;
    size_t extra_bar = line.find('|', start);
    if (extra_bar == std::string_view::npos) {
      parts[4] = line.substr(start);
      parts[5] = {};
    } else {
      parts[4] = line.substr(start, extra_bar - start);
      parts[5] = line.substr(extra_bar + 1);
    }

    if (!is_valid_package_name(parts[0])) continue;
    BreakerEntry e;
    e.package = std::string(parts[0]);
    uint32_t tripped_u = 0;
    if (!parse_decimal(parts[1], &e.pending_launches)) continue;
    if (!parse_decimal(parts[2], &e.last_attempt_ts)) continue;
    if (!parse_decimal(parts[3], &tripped_u) || tripped_u > 1) continue;
    e.tripped = (tripped_u == 1);
    e.reason = is_safe_reason(parts[4]) ? std::string(parts[4]) : "init_crash";

    if (!parts[5].empty()) {
      size_t apos = 0;
      while (apos < parts[5].size() && e.active_launches.size() < kMaxActiveLaunchesPerPkg) {
        size_t comma = parts[5].find(',', apos);
        std::string_view item = (comma == std::string_view::npos)
                                    ? parts[5].substr(apos)
                                    : parts[5].substr(apos, comma - apos);
        apos = (comma == std::string_view::npos) ? parts[5].size() : comma + 1;
        size_t c1 = item.find(':');
        if (c1 == std::string_view::npos) continue;
        size_t c2 = item.find(':', c1 + 1);
        std::string_view pid_s = item.substr(0, c1);
        std::string_view ts_s =
            (c2 == std::string_view::npos) ? item.substr(c1 + 1) : item.substr(c1 + 1, c2 - c1 - 1);
        std::string_view stage_s = (c2 == std::string_view::npos) ? std::string_view{} : item.substr(c2 + 1);
        int32_t pid_val = 0;
        int64_t ts_val = 0;
        if (!parse_decimal(pid_s, &pid_val) || pid_val <= 0) continue;
        if (!parse_decimal(ts_s, &ts_val)) continue;
        std::string st = is_safe_reason(stage_s) ? std::string(stage_s) : e.reason;
        e.active_launches.push_back(ActiveLaunch{pid_val, ts_val, std::move(st)});
      }
    }

    entries_[e.package] = std::move(e);
  }
  return true;
}

}  // namespace axiom
