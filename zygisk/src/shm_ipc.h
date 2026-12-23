#pragma once

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>

#include "protocol.h"

namespace axiom {

inline constexpr uint32_t kLiveShmMagic = 0x41584C56U;   // 'AXLV'
inline constexpr uint32_t kTelemShmMagic = 0x4158544CU;  // 'AXTL'
inline constexpr uint32_t kShmVersion = 1;
inline constexpr size_t kShmPageSize = 4096;

// Companion (RW) -> Target App (RO) lock-free seqlock shared page.
struct LivePolicyShm {
  std::atomic<uint32_t> magic;
  std::atomic<uint32_t> version;
  // Even = stable snapshot; odd = writer update in progress.
  std::atomic<uint64_t> seq;
  uint8_t enabled;
  uint8_t capture_active;
  uint8_t permissive;
  uint8_t has_mac_key;
  uint32_t reserved;
  int64_t capture_expires_at;
  uint64_t generation;
  uint64_t session_mac_gen;
  uint8_t session_mac_key[32];
  char ca_sha256[65];
  char ca_subject_hash[9];
  uint8_t pad[2];
};

static_assert(sizeof(LivePolicyShm) <= kShmPageSize, "LivePolicyShm must fit in one 4 KiB page");

struct LivePolicySnapshot {
  uint64_t seq = 0;
  uint8_t enabled = 0;
  uint8_t capture_active = 0;
  uint8_t permissive = 0;
  uint8_t has_mac_key = 0;
  int64_t capture_expires_at = 0;
  uint64_t generation = 0;
  uint64_t session_mac_gen = 0;
  uint8_t session_mac_key[32] = {};
  char ca_sha256[65] = {};
  char ca_subject_hash[9] = {};

  bool is_capture_live(int64_t now_wall_sec) const {
    return enabled != 0 && capture_active != 0 && capture_expires_at > 0 &&
           now_wall_sec < capture_expires_at;
  }

  bool is_permissive_live(int64_t now_wall_sec) const {
    return is_capture_live(now_wall_sec) && permissive != 0;
  }
};

// Single-writer (Companion) seqlock publish into LivePolicyShm.
inline void write_live_policy_shm(LivePolicyShm* shm, const LivePolicySnapshot& snap) {
  if (shm == nullptr) return;
  shm->magic.store(kLiveShmMagic, std::memory_order_relaxed);
  shm->version.store(kShmVersion, std::memory_order_relaxed);
  uint64_t cur = shm->seq.load(std::memory_order_relaxed);
  uint64_t odd = (cur & 1ULL) ? cur : (cur + 1ULL);
  shm->seq.store(odd, std::memory_order_relaxed);
  std::atomic_thread_fence(std::memory_order_release);

  shm->enabled = snap.enabled ? 1 : 0;
  shm->capture_active = snap.capture_active ? 1 : 0;
  shm->permissive = snap.permissive ? 1 : 0;
  shm->has_mac_key = snap.has_mac_key ? 1 : 0;
  shm->reserved = 0;
  shm->capture_expires_at = snap.capture_expires_at;
  shm->generation = snap.generation;
  shm->session_mac_gen = snap.session_mac_gen;
  if (snap.has_mac_key) {
    std::memcpy(shm->session_mac_key, snap.session_mac_key, sizeof(shm->session_mac_key));
  } else {
    std::memset(shm->session_mac_key, 0, sizeof(shm->session_mac_key));
  }
  std::memcpy(shm->ca_sha256, snap.ca_sha256, sizeof(shm->ca_sha256));
  shm->ca_sha256[sizeof(shm->ca_sha256) - 1] = '\0';
  std::memcpy(shm->ca_subject_hash, snap.ca_subject_hash, sizeof(shm->ca_subject_hash));
  shm->ca_subject_hash[sizeof(shm->ca_subject_hash) - 1] = '\0';
  shm->pad[0] = 0;
  shm->pad[1] = 0;

  std::atomic_thread_fence(std::memory_order_release);
  shm->seq.store(odd + 1ULL, std::memory_order_release);
}

// Lock-free reader (Target App) seqlock read from RO LivePolicyShm.
inline bool read_live_policy_shm(const LivePolicyShm* shm, LivePolicySnapshot* out) {
  if (shm == nullptr || out == nullptr) return false;
  if (shm->magic.load(std::memory_order_relaxed) != kLiveShmMagic ||
      shm->version.load(std::memory_order_relaxed) != kShmVersion) {
    return false;
  }

  for (int attempt = 0; attempt < 8; ++attempt) {
    uint64_t s1 = shm->seq.load(std::memory_order_acquire);
    if ((s1 & 1ULL) != 0ULL) {
      continue;
    }

    LivePolicySnapshot tmp{};
    tmp.seq = s1;
    tmp.enabled = shm->enabled;
    tmp.capture_active = shm->capture_active;
    tmp.permissive = shm->permissive;
    tmp.has_mac_key = shm->has_mac_key;
    tmp.capture_expires_at = shm->capture_expires_at;
    tmp.generation = shm->generation;
    tmp.session_mac_gen = shm->session_mac_gen;
    std::memcpy(tmp.session_mac_key, shm->session_mac_key, sizeof(tmp.session_mac_key));
    std::memcpy(tmp.ca_sha256, shm->ca_sha256, sizeof(tmp.ca_sha256));
    tmp.ca_sha256[sizeof(tmp.ca_sha256) - 1] = '\0';
    std::memcpy(tmp.ca_subject_hash, shm->ca_subject_hash, sizeof(tmp.ca_subject_hash));
    tmp.ca_subject_hash[sizeof(tmp.ca_subject_hash) - 1] = '\0';

    std::atomic_thread_fence(std::memory_order_acquire);
    uint64_t s2 = shm->seq.load(std::memory_order_relaxed);
    if (s1 == s2) {
      *out = tmp;
      return true;
    }
  }
  return false;
}

// Target App (RW) -> Companion (RO) atomic telemetry & init-report page.
struct TelemetryShm {
  std::atomic<uint32_t> magic;
  std::atomic<uint32_t> version;
  std::atomic<uint32_t> init_done;
  std::atomic<uint32_t> native_status;
  std::atomic<uint32_t> java_status;
  std::atomic<uint32_t> static_tls_status;
  std::atomic<uint32_t> error_code;
  std::atomic<uint32_t> java_degraded;
  std::atomic<uint32_t> static_tls_degraded;
  std::atomic<uint32_t> reserved;
  std::atomic<uint64_t> generation;
  std::atomic<uint64_t> native_hits;
  std::atomic<uint64_t> java_hits;
  std::atomic<uint64_t> static_tls_hits;
  std::atomic<uint64_t> ca_mismatch;
  std::atomic<uint64_t> static_tls_miss;
};

static_assert(sizeof(TelemetryShm) <= kShmPageSize, "TelemetryShm must fit in one 4 KiB page");

inline void init_telemetry_shm(TelemetryShm* shm, uint64_t generation) {
  if (shm == nullptr) return;
  shm->init_done.store(0, std::memory_order_relaxed);
  shm->native_status.store(static_cast<uint32_t>(LayerStatus::kPending), std::memory_order_relaxed);
  shm->java_status.store(static_cast<uint32_t>(LayerStatus::kDisabled), std::memory_order_relaxed);
  shm->static_tls_status.store(static_cast<uint32_t>(LayerStatus::kDisabled),
                               std::memory_order_relaxed);
  shm->error_code.store(0, std::memory_order_relaxed);
  shm->java_degraded.store(0, std::memory_order_relaxed);
  shm->static_tls_degraded.store(0, std::memory_order_relaxed);
  shm->reserved.store(0, std::memory_order_relaxed);
  shm->generation.store(generation, std::memory_order_relaxed);
  shm->native_hits.store(0, std::memory_order_relaxed);
  shm->java_hits.store(0, std::memory_order_relaxed);
  shm->static_tls_hits.store(0, std::memory_order_relaxed);
  shm->ca_mismatch.store(0, std::memory_order_relaxed);
  shm->static_tls_miss.store(0, std::memory_order_relaxed);
  shm->version.store(kShmVersion, std::memory_order_relaxed);
  shm->magic.store(kTelemShmMagic, std::memory_order_release);
}

inline void record_telemetry_init(TelemetryShm* shm,
                                  uint64_t generation,
                                  LayerStatus native_status,
                                  LayerStatus java_status,
                                  LayerStatus static_tls_status,
                                  uint32_t error_code) {
  if (shm == nullptr) return;
  shm->generation.store(generation, std::memory_order_relaxed);
  shm->native_status.store(static_cast<uint32_t>(native_status), std::memory_order_relaxed);
  shm->java_status.store(static_cast<uint32_t>(java_status), std::memory_order_relaxed);
  shm->static_tls_status.store(static_cast<uint32_t>(static_tls_status),
                               std::memory_order_relaxed);
  shm->error_code.store(error_code, std::memory_order_relaxed);
  shm->init_done.store(1, std::memory_order_release);
}

inline void record_telemetry_event(TelemetryShm* shm, EventType type) {
  if (shm == nullptr) return;
  switch (type) {
    case EventType::kNativeBypass:
      shm->native_hits.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kJavaBypass:
      shm->java_hits.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kStaticTlsBypass:
      shm->static_tls_hits.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kCaMismatchReject:
      shm->ca_mismatch.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kStaticTlsPatternMiss:
      shm->static_tls_miss.fetch_add(1, std::memory_order_relaxed);
      shm->static_tls_degraded.store(1, std::memory_order_relaxed);
      break;
    case EventType::kJavaDegraded:
      shm->java_degraded.store(1, std::memory_order_relaxed);
      break;
  }
}

struct TelemetryCursor {
  bool init_reported = false;
  uint64_t native_hits = 0;
  uint64_t java_hits = 0;
  uint64_t static_tls_hits = 0;
  uint64_t ca_mismatch = 0;
  uint64_t static_tls_miss = 0;
  bool java_degraded = false;
  bool static_tls_degraded = false;
};

struct TelemetryDelta {
  bool init_just_completed = false;
  uint32_t native_status = 0;
  uint32_t java_status = 0;
  uint32_t static_tls_status = 0;
  uint32_t error_code = 0;
  uint64_t native_hits = 0;
  uint64_t java_hits = 0;
  uint64_t static_tls_hits = 0;
  uint64_t ca_mismatch = 0;
  uint64_t static_tls_miss = 0;
  bool java_degraded_newly_set = false;
  bool static_tls_degraded_newly_set = false;

  bool any_change() const {
    return init_just_completed || native_hits > 0 || java_hits > 0 || static_tls_hits > 0 ||
           ca_mismatch > 0 || static_tls_miss > 0 || java_degraded_newly_set ||
           static_tls_degraded_newly_set;
  }
};

inline uint32_t sanitize_layer_status(uint32_t raw) {
  return (raw <= static_cast<uint32_t>(LayerStatus::kPending))
             ? raw
             : static_cast<uint32_t>(LayerStatus::kPending);
}

inline uint64_t bounded_monotonic_delta(uint64_t current, uint64_t* prev) {
  constexpr uint64_t kMaxHarvestDelta = 100000ULL;
  if (current <= *prev) return 0;
  uint64_t delta = std::min<uint64_t>(current - *prev, kMaxHarvestDelta);
  *prev = current;
  return delta;
}

inline bool harvest_telemetry_shm(const TelemetryShm* shm,
                                  TelemetryCursor* cursor,
                                  TelemetryDelta* out) {
  if (shm == nullptr || cursor == nullptr || out == nullptr) return false;
  *out = TelemetryDelta{};
  if (shm->magic.load(std::memory_order_acquire) != kTelemShmMagic ||
      shm->version.load(std::memory_order_relaxed) != kShmVersion) {
    return false;
  }

  if (!cursor->init_reported && shm->init_done.load(std::memory_order_acquire) != 0) {
    cursor->init_reported = true;
    out->init_just_completed = true;
    out->native_status = sanitize_layer_status(shm->native_status.load(std::memory_order_relaxed));
    out->java_status = sanitize_layer_status(shm->java_status.load(std::memory_order_relaxed));
    out->static_tls_status =
        sanitize_layer_status(shm->static_tls_status.load(std::memory_order_relaxed));
    out->error_code = shm->error_code.load(std::memory_order_relaxed);
  }

  out->native_hits =
      bounded_monotonic_delta(shm->native_hits.load(std::memory_order_relaxed), &cursor->native_hits);
  out->java_hits =
      bounded_monotonic_delta(shm->java_hits.load(std::memory_order_relaxed), &cursor->java_hits);
  out->static_tls_hits = bounded_monotonic_delta(
      shm->static_tls_hits.load(std::memory_order_relaxed), &cursor->static_tls_hits);
  out->ca_mismatch =
      bounded_monotonic_delta(shm->ca_mismatch.load(std::memory_order_relaxed), &cursor->ca_mismatch);
  out->static_tls_miss = bounded_monotonic_delta(
      shm->static_tls_miss.load(std::memory_order_relaxed), &cursor->static_tls_miss);

  if (!cursor->java_degraded && shm->java_degraded.load(std::memory_order_relaxed) != 0) {
    cursor->java_degraded = true;
    out->java_degraded_newly_set = true;
  }
  if (!cursor->static_tls_degraded &&
      shm->static_tls_degraded.load(std::memory_order_relaxed) != 0) {
    cursor->static_tls_degraded = true;
    out->static_tls_degraded_newly_set = true;
  }

  return out->any_change();
}

}  // namespace axiom
