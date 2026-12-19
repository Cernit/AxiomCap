#pragma once

#include <jni.h>
#include <cstdint>
#include <string_view>

#include "native_hooks.h"
#include "protocol.h"

namespace axiom {

// Dynamically loads the separate LGPL-3.0 liblsplant.so shared library from an open FD
// (received via Companion SCM_RIGHTS during preAppSpecialize). Returns an opaque handle
// on success, or nullptr on any failure (triggering graceful degradation to Phase 1 Native).
void* load_lsplant_from_fd(int fd);

// Dynamically loads liblsplant.so from a filesystem path (used by standalone test harness).
void* load_lsplant_from_path(const char* path);

// Installs Phase 2 Java/ART hooks (LSPlant + in-memory helper DEX + Stage A Boot ClassLoader
// hooks + Stage B trigger). Never crashes or throws: on any failure, clears JNI exceptions,
// updates outcome->java_status = LayerStatus::kDegraded, and reports EventType::kJavaDegraded.
void install_java_hooks(JNIEnv* env,
                        void* lsplant_handle,
                        std::string_view package_name,
                        InitOutcome* outcome);

// Returns the loaded dev.axiomcap.unpin.AxiomJavaUnpin global jclass (or nullptr if degraded).
jclass get_java_unpin_class();

}  // namespace axiom
