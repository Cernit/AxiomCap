#ifndef AXIOM_NATIVE_HOOKS_LOGIC_H
#define AXIOM_NATIVE_HOOKS_LOGIC_H

#include <cstddef>
#include <iterator>
#include <list>
#include <unordered_map>
#include <utility>

namespace axiom {

// Bounded least-recently-used map. get() and put() both refresh the accessed key;
// the least recently used key is evicted only when a new key would exceed Capacity.
template <typename Key, typename Val, size_t Capacity = 2048>
struct TrackedMap {
  static_assert(Capacity > 0, "TrackedMap requires a non-zero capacity");

  using Entry = std::pair<Key, Val>;
  std::list<Entry> entries;  // front is least recently used, back is most recently used.
  std::unordered_map<Key, typename std::list<Entry>::iterator> index;

  void put(const Key& k, Val v) {
    auto it = index.find(k);
    if (it != index.end()) {
      it->second->second = std::move(v);
      entries.splice(entries.end(), entries, it->second);
      return;
    }
    while (entries.size() >= Capacity) {
      index.erase(entries.front().first);
      entries.pop_front();
    }
    entries.emplace_back(k, std::move(v));
    index.emplace(k, std::prev(entries.end()));
  }

  bool get(const Key& k, Val* out) {
    auto it = index.find(k);
    if (it == index.end()) return false;
    if (out != nullptr) *out = it->second->second;
    entries.splice(entries.end(), entries, it->second);
    return true;
  }

  void erase(const Key& k) {
    auto it = index.find(k);
    if (it == index.end()) return;
    entries.erase(it->second);
    index.erase(it);
  }

  size_t size() const { return entries.size(); }
};

namespace verify_logic {

constexpr int kVerifyOk = 0;
constexpr int kVerifyRetry = 2;

struct CustomVerifyOutcome {
  int return_value = 1;
  bool accepted = false;        // Wrapper accepts; publish verified state + bypass event.
  bool clear_verified = false;  // Final rejection; revoke any earlier tentative success.
};

// Pure decision table for the BoringSSL custom-verify trampoline.
// - Retry is propagated without publishing success.
// - CA-bound mode accepts only when the original callback is present and returned OK.
// - Permissive mode may override an invalid result, but still propagates Retry.
// - A missing original callback must never be treated as OK in CA-bound mode.
inline CustomVerifyOutcome resolve_custom_verify(bool bypassed,
                                                 bool has_orig_cb,
                                                 int orig_ret,
                                                 bool permissive) {
  CustomVerifyOutcome out;
  if (!bypassed) {
    out.return_value = has_orig_cb ? orig_ret : 1;
    return out;
  }
  if (has_orig_cb && orig_ret == kVerifyRetry) {
    out.return_value = kVerifyRetry;
    return out;
  }
  if (permissive || (has_orig_cb && orig_ret == kVerifyOk)) {
    out.return_value = kVerifyOk;
    out.accepted = true;
    return out;
  }
  out.return_value = has_orig_cb ? orig_ret : 1;
  out.clear_verified = true;
  return out;
}

}  // namespace verify_logic
}  // namespace axiom

#endif  // AXIOM_NATIVE_HOOKS_LOGIC_H
