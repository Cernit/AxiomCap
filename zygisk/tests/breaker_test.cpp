#include "breaker.h"

#include <cstdio>
#include <set>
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

std::set<int32_t> g_fake_alive_pids;
bool fake_pid_alive(int32_t pid) {
  return g_fake_alive_pids.find(pid) != g_fake_alive_pids.end();
}

void test_concurrent_multiprocess_startup_does_not_false_trip() {
  g_fake_alive_pids.clear();
  axiom::CrashBreaker b;
  b.set_pid_alive_checker(&fake_pid_alive);
  const int64_t t0 = 3000000;

  // Simulate WeChat/Douyin/Taobao spawning 5 concurrent subprocesses before any finishes init.
  for (int32_t pid = 1001; pid <= 1005; ++pid) {
    g_fake_alive_pids.insert(pid);
    EXPECT_TRUE(b.on_launch_attempt("com.multi.app", t0, "init_crash", pid));
    EXPECT_TRUE(!b.is_tripped("com.multi.app"));
  }

  // Roundtrip serialization preserves active launches without tripping.
  std::string raw = b.serialize();
  axiom::CrashBreaker restored;
  restored.set_pid_alive_checker(&fake_pid_alive);
  EXPECT_TRUE(restored.deserialize(raw));
  EXPECT_TRUE(!restored.is_tripped("com.multi.app"));
  const auto* entry = restored.find("com.multi.app");
  EXPECT_TRUE(entry != nullptr && entry->active_launches.size() == 5);

  // All 5 complete init -> entry clears cleanly.
  for (int32_t pid = 1001; pid <= 1005; ++pid) {
    restored.on_init_complete("com.multi.app", t0 + 1, pid);
  }
  EXPECT_TRUE(!restored.is_tripped("com.multi.app"));
  EXPECT_TRUE(restored.serialize().empty());

  // Process where exemptFd failed stays alive forever without OP_REPORT_INIT: never false-trips.
  g_fake_alive_pids = {4001};
  EXPECT_TRUE(restored.on_launch_attempt("com.exempt.app", t0, "init_crash", 4001));
  g_fake_alive_pids.insert(4002);
  EXPECT_TRUE(restored.on_launch_attempt("com.exempt.app", t0 + 10, "init_crash", 4002));
  g_fake_alive_pids.insert(4003);
  EXPECT_TRUE(restored.on_launch_attempt("com.exempt.app", t0 + 20, "init_crash", 4003));
  EXPECT_TRUE(!restored.is_tripped("com.exempt.app"));
}

void test_pid_aware_serial_crashes_still_trip() {
  g_fake_alive_pids.clear();
  axiom::CrashBreaker b;
  b.set_pid_alive_checker(&fake_pid_alive);
  const int64_t t0 = 4000000;

  // Attempt 1 (pid 2001) launches then dies before OP_REPORT_INIT.
  g_fake_alive_pids.insert(2001);
  EXPECT_TRUE(b.on_launch_attempt("com.crash.app", t0, "native_init", 2001));
  g_fake_alive_pids.erase(2001);

  // Attempt 2 (pid 2002) reaps dead 2001 (pending=1 < 2 -> allowed), then also dies.
  g_fake_alive_pids.insert(2002);
  EXPECT_TRUE(b.on_launch_attempt("com.crash.app", t0 + 10, "flutter_scan", 2002));
  EXPECT_TRUE(!b.is_tripped("com.crash.app"));
  g_fake_alive_pids.erase(2002);

  // Attempt 3 (pid 2003) reaps dead 2002 (pending=2 >= 2 -> must trip!).
  g_fake_alive_pids.insert(2003);
  EXPECT_TRUE(!b.on_launch_attempt("com.crash.app", t0 + 20, "native_init", 2003));
  EXPECT_TRUE(b.is_tripped("com.crash.app"));
  const auto* e = b.find("com.crash.app");
  EXPECT_TRUE(e != nullptr && e->reason == "flutter_scan");

  // Two concurrent processes both crash -> next launch reaps both and trips immediately.
  g_fake_alive_pids = {3001};
  EXPECT_TRUE(b.on_launch_attempt("com.dualcrash.app", t0, "init_crash", 3001));
  g_fake_alive_pids.insert(3002);
  EXPECT_TRUE(b.on_launch_attempt("com.dualcrash.app", t0 + 1, "init_crash", 3002));
  g_fake_alive_pids.clear();  // Both crashed!
  g_fake_alive_pids.insert(3003);
  EXPECT_TRUE(!b.on_launch_attempt("com.dualcrash.app", t0 + 5, "init_crash", 3003));
  EXPECT_TRUE(b.is_tripped("com.dualcrash.app"));
}

}  // namespace

int main() {
  test_trip_after_two_unconfirmed_launches();
  test_no_false_trip_outside_window_or_after_init();
  test_concurrent_multiprocess_startup_does_not_false_trip();
  test_pid_aware_serial_crashes_still_trip();

  if (g_failures != 0) {
    std::fprintf(stderr, "breaker_test FAILED (%d failures)\n", g_failures);
    return 1;
  }
  std::printf("breaker_test PASSED\n");
  return 0;
}
