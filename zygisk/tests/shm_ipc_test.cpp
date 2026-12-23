#include "shm_ipc.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>

#define EXPECT_TRUE(cond)                                                              \
  do {                                                                                 \
    if (!(cond)) {                                                                     \
      std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);             \
      std::exit(1);                                                                    \
    }                                                                                  \
  } while (0)

namespace {

void test_live_policy_roundtrip_and_expiry() {
  axiom::LivePolicyShm shm{};
  axiom::LivePolicySnapshot out{};

  // Uninitialized page must fail-closed.
  EXPECT_TRUE(!axiom::read_live_policy_shm(&shm, &out));

  // Publish active ca_bound snapshot.
  axiom::LivePolicySnapshot snap{};
  snap.enabled = 1;
  snap.capture_active = 1;
  snap.permissive = 0;
  snap.has_mac_key = 1;
  snap.capture_expires_at = 1700000120;
  snap.generation = 4;
  snap.session_mac_gen = 9;
  std::memset(snap.session_mac_key, 0xAB, sizeof(snap.session_mac_key));
  std::snprintf(snap.ca_sha256, sizeof(snap.ca_sha256), "%064x", 0x1234);
  std::snprintf(snap.ca_subject_hash, sizeof(snap.ca_subject_hash), "1821605e");

  axiom::write_live_policy_shm(&shm, snap);
  EXPECT_TRUE(axiom::read_live_policy_shm(&shm, &out));
  EXPECT_TRUE(out.seq == 2);
  EXPECT_TRUE(out.enabled == 1);
  EXPECT_TRUE(out.capture_active == 1);
  EXPECT_TRUE(out.permissive == 0);
  EXPECT_TRUE(out.has_mac_key == 1);
  EXPECT_TRUE(out.generation == 4);
  EXPECT_TRUE(out.session_mac_gen == 9);
  EXPECT_TRUE(out.session_mac_key[0] == 0xAB && out.session_mac_key[31] == 0xAB);
  EXPECT_TRUE(std::strcmp(out.ca_subject_hash, "1821605e") == 0);

  EXPECT_TRUE(out.is_capture_live(1700000000));
  EXPECT_TRUE(!out.is_permissive_live(1700000000));
  // Lease expiry must fail-closed without any writer update.
  EXPECT_TRUE(!out.is_capture_live(1700000120));
  EXPECT_TRUE(!out.is_capture_live(1700000200));

  // Switch live to permissive mode without app restart.
  snap.permissive = 1;
  axiom::write_live_policy_shm(&shm, snap);
  EXPECT_TRUE(axiom::read_live_policy_shm(&shm, &out));
  EXPECT_TRUE(out.seq == 4);
  EXPECT_TRUE(out.is_capture_live(1700000000));
  EXPECT_TRUE(out.is_permissive_live(1700000000));

  // Stop capture / remove from scope: key bytes must be wiped to zero.
  axiom::LivePolicySnapshot stopped{};
  stopped.generation = 4;
  axiom::write_live_policy_shm(&shm, stopped);
  EXPECT_TRUE(axiom::read_live_policy_shm(&shm, &out));
  EXPECT_TRUE(out.seq == 6);
  EXPECT_TRUE(!out.is_capture_live(1700000000));
  EXPECT_TRUE(!out.is_permissive_live(1700000000));
  EXPECT_TRUE(out.has_mac_key == 0);
  for (uint8_t b : out.session_mac_key) {
    EXPECT_TRUE(b == 0);
  }
}

void test_live_policy_seqlock_concurrency() {
  axiom::LivePolicyShm shm{};
  axiom::LivePolicySnapshot init{};
  init.enabled = 1;
  init.capture_active = 1;
  init.has_mac_key = 1;
  init.capture_expires_at = 2000000000;
  init.session_mac_gen = 1;
  std::memset(init.session_mac_key, 1, sizeof(init.session_mac_key));
  axiom::write_live_policy_shm(&shm, init);

  std::atomic<bool> done{false};
  std::thread writer([&]() {
    for (uint64_t g = 2; g <= 5000; ++g) {
      axiom::LivePolicySnapshot s{};
      s.enabled = 1;
      s.capture_active = 1;
      s.has_mac_key = 1;
      s.capture_expires_at = 2000000000;
      s.session_mac_gen = g;
      uint8_t fill = static_cast<uint8_t>(g & 0xFFU);
      std::memset(s.session_mac_key, fill, sizeof(s.session_mac_key));
      axiom::write_live_policy_shm(&shm, s);
    }
    done.store(true, std::memory_order_release);
  });

  size_t consistent_reads = 0;
  while (!done.load(std::memory_order_acquire) || consistent_reads < 100) {
    axiom::LivePolicySnapshot snap{};
    if (axiom::read_live_policy_shm(&shm, &snap)) {
      uint8_t expected = static_cast<uint8_t>(snap.session_mac_gen & 0xFFU);
      for (uint8_t b : snap.session_mac_key) {
        EXPECT_TRUE(b == expected);
      }
      ++consistent_reads;
    }
  }
  writer.join();
  EXPECT_TRUE(consistent_reads >= 100);
}

void test_telemetry_shm_harvest_and_sanitization() {
  axiom::TelemetryShm telem{};
  axiom::TelemetryCursor cursor{};
  axiom::TelemetryDelta delta{};

  // Uninitialized telemetry page must be ignored.
  EXPECT_TRUE(!axiom::harvest_telemetry_shm(&telem, &cursor, &delta));

  axiom::init_telemetry_shm(&telem, 7);
  EXPECT_TRUE(!axiom::harvest_telemetry_shm(&telem, &cursor, &delta));

  // Complete init + emit events.
  axiom::record_telemetry_init(&telem, 7, axiom::LayerStatus::kOk, axiom::LayerStatus::kOk,
                               axiom::LayerStatus::kPending, 0);
  axiom::record_telemetry_event(&telem, axiom::EventType::kNativeBypass);
  axiom::record_telemetry_event(&telem, axiom::EventType::kNativeBypass);
  axiom::record_telemetry_event(&telem, axiom::EventType::kJavaBypass);
  axiom::record_telemetry_event(&telem, axiom::EventType::kStaticTlsBypass);
  axiom::record_telemetry_event(&telem, axiom::EventType::kCaMismatchReject);

  EXPECT_TRUE(axiom::harvest_telemetry_shm(&telem, &cursor, &delta));
  EXPECT_TRUE(delta.init_just_completed);
  EXPECT_TRUE(delta.native_status == static_cast<uint32_t>(axiom::LayerStatus::kOk));
  EXPECT_TRUE(delta.java_status == static_cast<uint32_t>(axiom::LayerStatus::kOk));
  EXPECT_TRUE(delta.static_tls_status == static_cast<uint32_t>(axiom::LayerStatus::kPending));
  EXPECT_TRUE(delta.native_hits == 2);
  EXPECT_TRUE(delta.java_hits == 1);
  EXPECT_TRUE(delta.static_tls_hits == 1);
  EXPECT_TRUE(delta.ca_mismatch == 1);
  EXPECT_TRUE(!delta.java_degraded_newly_set);

  // Second harvest with no new events yields no changes and does NOT re-trigger init_just_completed.
  EXPECT_TRUE(!axiom::harvest_telemetry_shm(&telem, &cursor, &delta));
  EXPECT_TRUE(!delta.init_just_completed);

  // Degraded events trigger once.
  axiom::record_telemetry_event(&telem, axiom::EventType::kJavaDegraded);
  axiom::record_telemetry_event(&telem, axiom::EventType::kStaticTlsPatternMiss);
  EXPECT_TRUE(axiom::harvest_telemetry_shm(&telem, &cursor, &delta));
  EXPECT_TRUE(delta.java_degraded_newly_set);
  EXPECT_TRUE(delta.static_tls_degraded_newly_set);
  EXPECT_TRUE(delta.static_tls_miss == 1);
  EXPECT_TRUE(!axiom::harvest_telemetry_shm(&telem, &cursor, &delta));

  // Bogus LayerStatus values from a tampered page are clamped safely.
  axiom::TelemetryShm tampered{};
  axiom::TelemetryCursor tcursor{};
  axiom::init_telemetry_shm(&tampered, 1);
  tampered.native_status.store(999, std::memory_order_relaxed);
  tampered.native_hits.store(999999999ULL, std::memory_order_relaxed);
  tampered.init_done.store(1, std::memory_order_release);
  EXPECT_TRUE(axiom::harvest_telemetry_shm(&tampered, &tcursor, &delta));
  EXPECT_TRUE(delta.native_status == static_cast<uint32_t>(axiom::LayerStatus::kPending));
  EXPECT_TRUE(delta.native_hits == 100000ULL);
}

}  // namespace

int main() {
  test_live_policy_roundtrip_and_expiry();
  test_live_policy_seqlock_concurrency();
  test_telemetry_shm_harvest_and_sanitization();
  std::printf("shm_ipc_test: ALL PASSED\n");
  return 0;
}
