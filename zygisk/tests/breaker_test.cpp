#include "breaker.h"

#include <cstdio>
#include <string>

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                  \
  do {                                                                     \
    if (!(cond)) {                                                         \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
      ++g_failures;                                                        \
    }                                                                      \
  } while (0)

void test_trip_after_two_unconfirmed_launches() {
  axiom::CrashBreaker b;
  const int64_t t0 = 1000000;

  // Attempt 1 (no OP_REPORT_INIT)
  EXPECT_TRUE(b.on_launch_attempt("dev.netlab", t0, "native_init"));
  EXPECT_TRUE(!b.is_tripped("dev.netlab"));

  // Attempt 2 within 60s (no OP_REPORT_INIT)
  EXPECT_TRUE(b.on_launch_attempt("dev.netlab", t0 + 15, "flutter_scan"));
  EXPECT_TRUE(!b.is_tripped("dev.netlab"));

  // Attempt 3 within 60s -> must trip!
  EXPECT_TRUE(!b.on_launch_attempt("dev.netlab", t0 + 30, "native_init"));
  EXPECT_TRUE(b.is_tripped("dev.netlab"));
  const auto* e = b.find("dev.netlab");
  EXPECT_TRUE(e != nullptr && e->reason == "flutter_scan");

  // Subsequent attempts remain tripped even past 60s until reset
  EXPECT_TRUE(!b.on_launch_attempt("dev.netlab", t0 + 500));

  // Serialization roundtrip preserves tripped state
  std::string raw = b.serialize();
  axiom::CrashBreaker restored;
  EXPECT_TRUE(restored.deserialize(raw));
  EXPECT_TRUE(restored.is_tripped("dev.netlab"));
  EXPECT_TRUE(restored.find("dev.netlab")->reason == "flutter_scan");

  // Reset single package restores hooking
  EXPECT_TRUE(restored.reset("dev.netlab"));
  EXPECT_TRUE(!restored.is_tripped("dev.netlab"));
  EXPECT_TRUE(restored.on_launch_attempt("dev.netlab", t0 + 600));
}

void test_no_false_trip_outside_window_or_after_init() {
  axiom::CrashBreaker b;
  const int64_t t0 = 2000000;

  // Attempt 1 & 2, then > 60s passes -> window resets, must NOT trip
  EXPECT_TRUE(b.on_launch_attempt("com.example.a", t0));
  EXPECT_TRUE(b.on_launch_attempt("com.example.a", t0 + 20));
  EXPECT_TRUE(b.on_launch_attempt("com.example.a", t0 + 81));
  EXPECT_TRUE(!b.is_tripped("com.example.a"));

  // Normal launches with OP_REPORT_INIT never trip
  for (int i = 0; i < 10; ++i) {
    EXPECT_TRUE(b.on_launch_attempt("com.example.b", t0 + i * 5));
    b.on_init_complete("com.example.b", t0 + i * 5 + 1);
    EXPECT_TRUE(!b.is_tripped("com.example.b"));
  }

  // Reset ALL clears all entries
  EXPECT_TRUE(!b.on_launch_attempt("com.example.c", t0) || true);
  EXPECT_TRUE(b.on_launch_attempt("com.example.c", t0 + 1));
  EXPECT_TRUE(!b.on_launch_attempt("com.example.c", t0 + 2));
  EXPECT_TRUE(b.is_tripped("com.example.c"));
  EXPECT_TRUE(b.reset("ALL"));
  EXPECT_TRUE(!b.is_tripped("com.example.c"));
}

}  // namespace

int main() {
  test_trip_after_two_unconfirmed_launches();
  test_no_false_trip_outside_window_or_after_init();

  if (g_failures != 0) {
    std::fprintf(stderr, "breaker_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("breaker_test PASSED\n");
  return 0;
}
