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

  // Switch live to permissive mode + delegate fallback + bundle_shm without app restart.
  snap.permissive = 1;
  snap.extra_flags = axiom::kLiveFlagReplayDelegateFallback | axiom::kLiveFlagBundleTransportShm;
  axiom::write_live_policy_shm(&shm, snap);
  EXPECT_TRUE(axiom::read_live_policy_shm(&shm, &out));
  EXPECT_TRUE(out.seq == 4);
  EXPECT_TRUE(out.is_capture_live(1700000000));
  EXPECT_TRUE(out.is_permissive_live(1700000000));
  EXPECT_TRUE(out.replay_delegate_fallback());
  EXPECT_TRUE(out.bundle_transport_shm());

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
  axiom::record_telemetry_event(&telem, axiom::EventType::kReplayDelegateOk);
  axiom::record_telemetry_event(&telem, axiom::EventType::kReplayDelegateRejected);
  axiom::record_telemetry_event(&telem, axiom::EventType::kBundleLookupMiss);
  axiom::record_telemetry_event(&telem, axiom::EventType::kJavaProviderFallback);

  EXPECT_TRUE(axiom::harvest_telemetry_shm(&telem, &cursor, &delta));
  EXPECT_TRUE(delta.init_just_completed);
  EXPECT_TRUE(delta.native_status == static_cast<uint32_t>(axiom::LayerStatus::kOk));
  EXPECT_TRUE(delta.java_status == static_cast<uint32_t>(axiom::LayerStatus::kOk));
  EXPECT_TRUE(delta.static_tls_status == static_cast<uint32_t>(axiom::LayerStatus::kPending));
  EXPECT_TRUE(delta.native_hits == 2);
  EXPECT_TRUE(delta.java_hits == 1);
  EXPECT_TRUE(delta.static_tls_hits == 1);
  EXPECT_TRUE(delta.ca_mismatch == 1);
  EXPECT_TRUE(delta.replay_delegate_ok == 1);
  EXPECT_TRUE(delta.replay_delegate_rejected == 1);
  EXPECT_TRUE(delta.bundle_lookup_miss == 1);
  EXPECT_TRUE(delta.java_provider_fallback == 1);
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

void test_bundle_shm_seqlock_and_clear() {
  auto* shm = new axiom::BundleShm();
  std::memset(shm, 0, sizeof(*shm));
  axiom::BundleShmEntry out{};

  uint8_t serial1[16];
  std::memset(serial1, 0x11, sizeof(serial1));
  serial1[0] = 0x51;
  uint8_t tag1[32];
  std::memset(tag1, 0xA1, sizeof(tag1));
  uint8_t payload1[128];
  std::memset(payload1, 0x3C, sizeof(payload1));

  // Uninitialized BundleShm must fail-closed.
  EXPECT_TRUE(!axiom::find_bundle_shm_slot(shm, 7, serial1, &out));

  axiom::init_bundle_shm(shm);
  EXPECT_TRUE(!axiom::find_bundle_shm_slot(shm, 7, serial1, &out));

  EXPECT_TRUE(axiom::write_bundle_shm_slot(shm, 7, serial1, 0x03, tag1, payload1, sizeof(payload1)));
  EXPECT_TRUE(axiom::find_bundle_shm_slot(shm, 7, serial1, &out));
  EXPECT_TRUE(out.session_mac_gen == 7);
  EXPECT_TRUE(out.flags == 0x03);
  EXPECT_TRUE(out.payload_len == sizeof(payload1));
  EXPECT_TRUE(std::memcmp(out.hmac_tag, tag1, 32) == 0);
  EXPECT_TRUE(std::memcmp(out.payload, payload1, sizeof(payload1)) == 0);

  // Wrong generation must miss.
  EXPECT_TRUE(!axiom::find_bundle_shm_slot(shm, 8, serial1, &out));

  // Concurrent writer + reader seqlock consistency test.
  std::atomic<bool> done{false};
  std::thread writer([&]() {
    for (uint32_t i = 1; i <= 400; ++i) {
      uint8_t ser[16];
      std::memset(ser, static_cast<int>(i & 0xFF), sizeof(ser));
      ser[0] = 0x40 | static_cast<uint8_t>(i & 0x3F);
      uint8_t tg[32];
      std::memset(tg, static_cast<int>(i & 0xFF), sizeof(tg));
      uint8_t pl[64];
      std::memset(pl, static_cast<int>(i & 0xFF), sizeof(pl));
      axiom::write_bundle_shm_slot(shm, 9, ser, 0x01, tg, pl, sizeof(pl));
    }
    done.store(true, std::memory_order_release);
  });

  size_t verified_reads = 0;
  while (!done.load(std::memory_order_acquire)) {
    uint8_t probe[16];
    std::memset(probe, 0x20, sizeof(probe));
    probe[0] = 0x60;
    axiom::BundleShmEntry tmp{};
    if (axiom::find_bundle_shm_slot(shm, 9, probe, &tmp)) {
      EXPECT_TRUE(tmp.payload_len == 64);
      for (uint32_t j = 0; j < tmp.payload_len; ++j) {
        EXPECT_TRUE(tmp.payload[j] == 0x20);
      }
      ++verified_reads;
    }
  }
  writer.join();
  (void)verified_reads;

  // Clear wipes all slots immediately (instant capture stop revocation).
  axiom::clear_bundle_shm(shm);
  EXPECT_TRUE(!axiom::find_bundle_shm_slot(shm, 7, serial1, &out));
  EXPECT_TRUE(shm->active_mac_gen.load() == 0);

  delete shm;
}

}  // namespace

int main() {
  test_live_policy_roundtrip_and_expiry();
  test_live_policy_seqlock_concurrency();
  test_telemetry_shm_harvest_and_sanitization();
  test_bundle_shm_seqlock_and_clear();
  std::printf("shm_ipc_test: ALL PASSED\n");
  return 0;
}
