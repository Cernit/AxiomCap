#include "native_hooks_logic.h"

#include <cstdio>

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

using axiom::TrackedMap;
using axiom::verify_logic::CustomVerifyOutcome;
using axiom::verify_logic::resolve_custom_verify;

void expect_outcome(CustomVerifyOutcome actual, int return_value, bool accepted, bool clear_verified) {
  EXPECT_TRUE(actual.return_value == return_value);
  EXPECT_TRUE(actual.accepted == accepted);
  EXPECT_TRUE(actual.clear_verified == clear_verified);
}

void test_async_retry_does_not_publish_success() {
  // First entry: original callback asks for async retry.
  expect_outcome(resolve_custom_verify(true, true, 2, false), 2, false, false);
  // Second entry: original callback rejects.
  expect_outcome(resolve_custom_verify(true, true, 1, false), 1, false, true);
  // Even in permissive mode Retry must still be propagated.
  expect_outcome(resolve_custom_verify(true, true, 2, true), 2, false, false);

  // An immediate, final success is the only CA-bound path that publishes state.
  expect_outcome(resolve_custom_verify(true, true, 0, false), 0, true, false);
}

void test_permissive_mode_overrides_invalid_but_marks_accepted() {
  expect_outcome(resolve_custom_verify(true, true, 1, true), 0, true, false);
  expect_outcome(resolve_custom_verify(true, false, 0, true), 0, true, false);
}

void test_missing_original_callback_fails_closed() {
  // Policy matched but the original callback mapping is missing: reject in CA-bound mode.
  expect_outcome(resolve_custom_verify(true, false, 0, false), 1, false, true);
  // No policy match and no callback: unchanged fallback is rejection.
  expect_outcome(resolve_custom_verify(false, false, 0, false), 1, false, false);
  // Pass-through preserves the original callback result when it exists.
  expect_outcome(resolve_custom_verify(false, true, 1, false), 1, false, false);
  expect_outcome(resolve_custom_verify(false, true, 0, false), 0, false, false);
}

void test_tracked_map_is_lru_not_fifo() {
  TrackedMap<int, int, 3> m;
  m.put(1, 10);
  m.put(2, 20);
  m.put(3, 30);

  int value = 0;
  // Touch the oldest key; this must promote it above 2 and 3.
  EXPECT_TRUE(m.get(1, &value));
  EXPECT_TRUE(value == 10);

  // Inserting a fourth distinct key must now evict 2, not the hot key 1.
  m.put(4, 40);
  EXPECT_TRUE(m.size() == 3);
  EXPECT_TRUE(m.get(1, &value) && value == 10);
  EXPECT_TRUE(!m.get(2, &value));
  EXPECT_TRUE(m.get(3, &value) && value == 30);
  EXPECT_TRUE(m.get(4, &value) && value == 40);
}

void test_tracked_map_put_refreshes_and_erase_frees_capacity() {
  TrackedMap<int, int, 2> m;
  m.put(1, 10);
  m.put(2, 20);

  // Updating an existing key refreshes it and must not evict anything.
  m.put(1, 11);
  EXPECT_TRUE(m.size() == 2);
  m.put(3, 30);
  // Key 2 is now least recently used and should have been evicted.
  EXPECT_TRUE(!m.get(2, nullptr));
  int value = 0;
  EXPECT_TRUE(m.get(1, &value) && value == 11);
  EXPECT_TRUE(m.get(3, &value) && value == 30);

  m.erase(1);
  EXPECT_TRUE(m.size() == 1);
  EXPECT_TRUE(!m.get(1, nullptr));
  m.put(4, 40);
  EXPECT_TRUE(m.get(4, &value) && value == 40);
}

}  // namespace

int main() {
  test_async_retry_does_not_publish_success();
  test_permissive_mode_overrides_invalid_but_marks_accepted();
  test_missing_original_callback_fails_closed();
  test_tracked_map_is_lru_not_fifo();
  test_tracked_map_put_refreshes_and_erase_frees_capacity();

  if (g_failures != 0) {
    std::fprintf(stderr, "%d check(s) failed\n", g_failures);
    return 1;
  }
  std::printf("native_hooks_logic_test: all checks passed\n");
  return 0;
}
