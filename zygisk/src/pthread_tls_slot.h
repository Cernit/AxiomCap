#pragma once

#include <atomic>
#include <cstdint>
#include <pthread.h>

namespace axiom {

// Header-only lazy POSIX TLS slot storing scalar/pointer values inline inside
// pthread_getspecific()'s void* slot:
// - Zero ELF PT_TLS / R_AARCH64_TLSDESC / __tls_get_addr relocations
// - Zero heap allocations and zero thread-exit destructors
// - Zero .init_array constructors or __cxa_atexit registrations
// - Lazy pthread_key_create() on first non-null write so processes that request
//   DLCLOSE_MODULE_LIBRARY never touch POSIX TLS keys at all.
struct LazyPthreadTlsSlot {
  pthread_mutex_t init_mu = PTHREAD_MUTEX_INITIALIZER;
  std::atomic<bool> ready{false};
  pthread_key_t key{};

  void* get_raw() {
    if (!ready.load(std::memory_order_acquire)) return nullptr;
    return pthread_getspecific(key);
  }

  void set_raw(void* v) {
    if (!ready.load(std::memory_order_acquire)) {
      if (v == nullptr) return;
      pthread_mutex_lock(&init_mu);
      if (!ready.load(std::memory_order_relaxed)) {
        if (pthread_key_create(&key, nullptr) == 0) {
          ready.store(true, std::memory_order_release);
        }
      }
      pthread_mutex_unlock(&init_mu);
      if (!ready.load(std::memory_order_acquire)) return;
    }
    (void)pthread_setspecific(key, v);
  }

  const void* get_ptr() { return get_raw(); }
  void set_ptr(const void* p) { set_raw(const_cast<void*>(p)); }

  bool get_bool() { return get_raw() != nullptr; }
  void set_bool(bool b) {
    set_raw(b ? reinterpret_cast<void*>(static_cast<uintptr_t>(1)) : nullptr);
  }

  int get_int() { return static_cast<int>(reinterpret_cast<intptr_t>(get_raw())); }
  void set_int(int v) { set_raw(reinterpret_cast<void*>(static_cast<intptr_t>(v))); }
};

}  // namespace axiom
