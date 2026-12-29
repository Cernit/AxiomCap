#pragma once

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>

#include "protocol.h"

namespace axiom {

inline constexpr uint32_t kLiveShmMagic = 0x41584C56U;    // 'AXLV'
inline constexpr uint32_t kTelemShmMagic = 0x4158544CU;   // 'AXTL'
inline constexpr uint32_t kBundleShmMagic = 0x41584244U;  // 'AXBD'
inline constexpr uint32_t kShmVersion = 2;
inline constexpr size_t kShmPageSize = 4096;
inline constexpr size_t kBundleShmSlotCount = 32;
inline constexpr size_t kBundleShmMaxPayload = 16000;
inline constexpr size_t kBundleShmSize = 512u * 1024u;  // 512 KiB (multiple of 16 KiB)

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
  uint32_t extra_flags;  // LivePolicyExtraFlags bitmask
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
  uint32_t extra_flags = 0;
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

  bool replay_delegate_fallback() const {
    return (extra_flags & kLiveFlagReplayDelegateFallback) != 0;
  }

  bool bundle_transport_shm() const {
    return (extra_flags & kLiveFlagBundleTransportShm) != 0;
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
  shm->extra_flags = snap.extra_flags;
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
    tmp.extra_flags = shm->extra_flags;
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
  std::atomic<uint64_t> replay_delegate_ok;
  std::atomic<uint64_t> replay_delegate_rejected;
  std::atomic<uint64_t> bundle_lookup_miss;
  std::atomic<uint64_t> java_provider_fallback;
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
  shm->replay_delegate_ok.store(0, std::memory_order_relaxed);
  shm->replay_delegate_rejected.store(0, std::memory_order_relaxed);
  shm->bundle_lookup_miss.store(0, std::memory_order_relaxed);
  shm->java_provider_fallback.store(0, std::memory_order_relaxed);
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
    case EventType::kReplayDelegateOk:
      shm->replay_delegate_ok.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kReplayDelegateRejected:
      shm->replay_delegate_rejected.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kBundleLookupMiss:
      shm->bundle_lookup_miss.fetch_add(1, std::memory_order_relaxed);
      break;
    case EventType::kJavaProviderFallback:
      shm->java_provider_fallback.fetch_add(1, std::memory_order_relaxed);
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
  uint64_t replay_delegate_ok = 0;
  uint64_t replay_delegate_rejected = 0;
  uint64_t bundle_lookup_miss = 0;
  uint64_t java_provider_fallback = 0;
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
  uint64_t replay_delegate_ok = 0;
  uint64_t replay_delegate_rejected = 0;
  uint64_t bundle_lookup_miss = 0;
  uint64_t java_provider_fallback = 0;
  bool java_degraded_newly_set = false;
  bool static_tls_degraded_newly_set = false;

  bool any_change() const {
    return init_just_completed || native_hits > 0 || java_hits > 0 || static_tls_hits > 0 ||
           ca_mismatch > 0 || static_tls_miss > 0 || replay_delegate_ok > 0 ||
           replay_delegate_rejected > 0 || bundle_lookup_miss > 0 ||
           java_provider_fallback > 0 || java_degraded_newly_set ||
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
  out->replay_delegate_ok = bounded_monotonic_delta(
      shm->replay_delegate_ok.load(std::memory_order_relaxed), &cursor->replay_delegate_ok);
  out->replay_delegate_rejected = bounded_monotonic_delta(
      shm->replay_delegate_rejected.load(std::memory_order_relaxed),
      &cursor->replay_delegate_rejected);
  out->bundle_lookup_miss = bounded_monotonic_delta(
      shm->bundle_lookup_miss.load(std::memory_order_relaxed), &cursor->bundle_lookup_miss);
  out->java_provider_fallback = bounded_monotonic_delta(
      shm->java_provider_fallback.load(std::memory_order_relaxed),
      &cursor->java_provider_fallback);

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

// Companion (RW) -> Target App (RO) per-process ring buffer for OID-free shadow bundles (Phase 4).
struct BundleShmSlot {
  std::atomic<uint64_t> seq;  // Even = stable, odd = writer update in progress (seqlock)
  uint64_t session_mac_gen;
  uint8_t leaf_serial[16];    // Canonical 16-byte positive serial ((b[0] & 0xC0) == 0x40)
  uint8_t flags;              // kShadowFlag* bitmask
  uint8_t reserved[3];
  uint32_t payload_len;       // <= kBundleShmMaxPayload
  uint8_t hmac_tag[32];
  uint8_t payload[kBundleShmMaxPayload];
};

struct BundleShm {
  std::atomic<uint32_t> magic;
  std::atomic<uint32_t> version;
  std::atomic<uint64_t> active_mac_gen;
  std::atomic<uint32_t> write_cursor;
  std::atomic<uint32_t> reserved;
  BundleShmSlot slots[kBundleShmSlotCount];
};

static_assert(sizeof(BundleShm) <= kBundleShmSize,
              "BundleShm must fit inside 512 KiB shared memory region");

struct BundleShmEntry {
  uint64_t session_mac_gen = 0;
  uint8_t leaf_serial[16] = {};
  uint8_t flags = 0;
  uint8_t hmac_tag[32] = {};
  uint32_t payload_len = 0;
  uint8_t payload[kBundleShmMaxPayload] = {};
};

inline void init_bundle_shm(BundleShm* shm) {
  if (shm == nullptr) return;
  shm->active_mac_gen.store(0, std::memory_order_relaxed);
  shm->write_cursor.store(0, std::memory_order_relaxed);
  shm->reserved.store(0, std::memory_order_relaxed);
  for (size_t i = 0; i < kBundleShmSlotCount; ++i) {
    shm->slots[i].seq.store(0, std::memory_order_relaxed);
    shm->slots[i].session_mac_gen = 0;
    shm->slots[i].payload_len = 0;
    shm->slots[i].flags = 0;
    std::memset(shm->slots[i].leaf_serial, 0, sizeof(shm->slots[i].leaf_serial));
    std::memset(shm->slots[i].hmac_tag, 0, sizeof(shm->slots[i].hmac_tag));
  }
  shm->version.store(kShmVersion, std::memory_order_relaxed);
  shm->magic.store(kBundleShmMagic, std::memory_order_release);
}

inline void clear_bundle_shm(BundleShm* shm) {
  if (shm == nullptr) return;
  shm->active_mac_gen.store(0, std::memory_order_release);
  for (size_t i = 0; i < kBundleShmSlotCount; ++i) {
    auto& slot = shm->slots[i];
    uint64_t cur = slot.seq.load(std::memory_order_relaxed);
    uint64_t odd = (cur & 1ULL) ? cur : (cur + 1ULL);
    slot.seq.store(odd, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_release);

    slot.session_mac_gen = 0;
    slot.flags = 0;
    slot.payload_len = 0;
    std::memset(slot.leaf_serial, 0, sizeof(slot.leaf_serial));
    std::memset(slot.hmac_tag, 0, sizeof(slot.hmac_tag));

    std::atomic_thread_fence(std::memory_order_release);
    slot.seq.store(odd + 1ULL, std::memory_order_release);
  }
  shm->write_cursor.store(0, std::memory_order_relaxed);
}

inline bool write_bundle_shm_slot(BundleShm* shm,
                                  uint64_t session_mac_gen,
                                  const uint8_t leaf_serial[16],
                                  uint8_t flags,
                                  const uint8_t hmac_tag[32],
                                  const uint8_t* payload,
                                  uint32_t payload_len) {
  if (shm == nullptr || leaf_serial == nullptr || hmac_tag == nullptr) return false;
  if (payload_len > kBundleShmMaxPayload || (payload_len > 0 && payload == nullptr)) return false;

  if (shm->magic.load(std::memory_order_relaxed) != kBundleShmMagic ||
      shm->version.load(std::memory_order_relaxed) != kShmVersion) {
    init_bundle_shm(shm);
  }

  // Reuse an existing slot if the same (session_mac_gen, leaf_serial) is already present.
  size_t idx = kBundleShmSlotCount;
  for (size_t i = 0; i < kBundleShmSlotCount; ++i) {
    const auto& s = shm->slots[i];
    if (s.session_mac_gen == session_mac_gen &&
        std::memcmp(s.leaf_serial, leaf_serial, 16) == 0 && s.payload_len > 0) {
      idx = i;
      break;
    }
  }
  if (idx == kBundleShmSlotCount) {
    uint32_t cur_idx = shm->write_cursor.fetch_add(1, std::memory_order_relaxed);
    idx = static_cast<size_t>(cur_idx % kBundleShmSlotCount);
  }

  auto& slot = shm->slots[idx];
  uint64_t cur_seq = slot.seq.load(std::memory_order_relaxed);
  uint64_t odd = (cur_seq & 1ULL) ? cur_seq : (cur_seq + 1ULL);
  slot.seq.store(odd, std::memory_order_relaxed);
  std::atomic_thread_fence(std::memory_order_release);

  slot.session_mac_gen = session_mac_gen;
  std::memcpy(slot.leaf_serial, leaf_serial, 16);
  slot.flags = flags;
  slot.reserved[0] = slot.reserved[1] = slot.reserved[2] = 0;
  slot.payload_len = payload_len;
  std::memcpy(slot.hmac_tag, hmac_tag, 32);
  if (payload_len > 0) {
    std::memcpy(slot.payload, payload, payload_len);
  }

  std::atomic_thread_fence(std::memory_order_release);
  slot.seq.store(odd + 1ULL, std::memory_order_release);
  shm->active_mac_gen.store(session_mac_gen, std::memory_order_release);
  return true;
}

inline bool find_bundle_shm_slot(const BundleShm* shm,
                                 uint64_t session_mac_gen,
                                 const uint8_t leaf_serial[16],
                                 BundleShmEntry* out) {
  if (shm == nullptr || leaf_serial == nullptr || out == nullptr || session_mac_gen == 0) {
    return false;
  }
  if (shm->magic.load(std::memory_order_acquire) != kBundleShmMagic ||
      shm->version.load(std::memory_order_relaxed) != kShmVersion) {
    return false;
  }

  for (size_t i = 0; i < kBundleShmSlotCount; ++i) {
    const auto& slot = shm->slots[i];
    for (int attempt = 0; attempt < 4; ++attempt) {
      uint64_t s1 = slot.seq.load(std::memory_order_acquire);
      if (s1 == 0 || (s1 & 1ULL) != 0ULL) continue;

      if (slot.session_mac_gen != session_mac_gen ||
          std::memcmp(slot.leaf_serial, leaf_serial, 16) != 0) {
        std::atomic_thread_fence(std::memory_order_acquire);
        if (slot.seq.load(std::memory_order_relaxed) == s1) {
          break;  // Stable non-match on this slot.
        }
        continue;
      }

      uint32_t plen = slot.payload_len;
      if (plen == 0 || plen > kBundleShmMaxPayload) {
        std::atomic_thread_fence(std::memory_order_acquire);
        if (slot.seq.load(std::memory_order_relaxed) == s1) break;
        continue;
      }

      out->session_mac_gen = slot.session_mac_gen;
      std::memcpy(out->leaf_serial, slot.leaf_serial, 16);
      out->flags = slot.flags;
      std::memcpy(out->hmac_tag, slot.hmac_tag, 32);
      out->payload_len = plen;
      std::memcpy(out->payload, slot.payload, plen);

      std::atomic_thread_fence(std::memory_order_acquire);
      uint64_t s2 = slot.seq.load(std::memory_order_relaxed);
      if (s1 == s2) {
        return true;
      }
    }
  }
  return false;
}

}  // namespace axiom
