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

bool CrashBreaker::on_launch_attempt(std::string_view pkg, int64_t now_sec, std::string_view stage) {
  std::string key(pkg);
  auto& entry = entries_[key];
  if (entry.package.empty()) {
    entry.package = key;
  }

  if (entry.tripped) {
    return false;
  }

  bool within_window =
      entry.last_attempt_ts > 0 && now_sec >= entry.last_attempt_ts &&
      (now_sec - entry.last_attempt_ts) <= kWindowSec;

  if (within_window && entry.pending_launches >= kMaxPendingBeforeTrip) {
    entry.tripped = true;
    entry.last_attempt_ts = now_sec;
    if (entry.reason.empty()) {
      entry.reason = is_safe_reason(stage) ? std::string(stage) : "init_crash";
    }
    return false;
  }

  if (!within_window) {
    entry.pending_launches = 1;
  } else {
    entry.pending_launches += 1;
  }
  entry.last_attempt_ts = now_sec;
  entry.reason = is_safe_reason(stage) ? std::string(stage) : "init_crash";
  return true;
}

void CrashBreaker::on_init_complete(std::string_view pkg, int64_t now_sec) {
  auto it = entries_.find(std::string(pkg));
  if (it == entries_.end()) return;
  it->second.pending_launches = 0;
  it->second.last_attempt_ts = now_sec;
  if (!it->second.tripped) {
    it->second.reason.clear();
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
    if (!e.tripped && e.pending_launches == 0) continue;
    out += pkg;
    out.push_back('|');
    out += std::to_string(e.pending_launches);
    out.push_back('|');
    out += std::to_string(e.last_attempt_ts);
    out.push_back('|');
    out.push_back(e.tripped ? '1' : '0');
    out.push_back('|');
    out += e.reason.empty() ? "init_crash" : e.reason;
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

    // pkg|pending|last_ts|tripped|reason
    std::string_view parts[5];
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
    parts[4] = line.substr(start);

    if (!is_valid_package_name(parts[0])) continue;
    BreakerEntry e;
    e.package = std::string(parts[0]);
    uint32_t tripped_u = 0;
    if (!parse_decimal(parts[1], &e.pending_launches)) continue;
    if (!parse_decimal(parts[2], &e.last_attempt_ts)) continue;
    if (!parse_decimal(parts[3], &tripped_u) || tripped_u > 1) continue;
    e.tripped = (tripped_u == 1);
    e.reason = is_safe_reason(parts[4]) ? std::string(parts[4]) : "init_crash";
    entries_[e.package] = std::move(e);
  }
  return true;
}

}  // namespace axiom
