// LGPL-3.0 C ABI header for dynamically loading liblsplant.so.
// Part of the LGPL-3.0 LSPlant shared library wrapper for AxiomCap Phase 2.
#pragma once

#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define LSPLANT_C_ABI_VERSION 1U

typedef void* (*lsplant_c_inline_hook_fn)(void* target, void* hooker, void* user_data);
typedef bool (*lsplant_c_inline_unhook_fn)(void* func, void* user_data);
typedef void* (*lsplant_c_sym_resolver_fn)(const char* symbol_name, size_t len, void* user_data);

typedef struct LsplantCInitInfo {
  uint32_t abi_version;  // Must be LSPLANT_C_ABI_VERSION
  lsplant_c_inline_hook_fn inline_hooker;
  lsplant_c_inline_unhook_fn inline_unhooker;
  lsplant_c_sym_resolver_fn art_symbol_resolver;
  lsplant_c_sym_resolver_fn art_symbol_prefix_resolver;
  void* user_data;
  const char* generated_class_name;   // Optional (default "LSPHooker_")
  const char* generated_source_name;  // Optional (default "LSP")
  const char* generated_field_name;   // Optional (default "hooker")
  const char* generated_method_name;  // Optional (default "{target}")
} LsplantCInitInfo;

uint32_t lsplant_c_abi_version(void);
bool lsplant_c_init(JNIEnv* env, const LsplantCInitInfo* info);
jobject lsplant_c_hook(JNIEnv* env, jobject target_method, jobject hooker_object, jobject callback_method);
bool lsplant_c_unhook(JNIEnv* env, jobject target_method);
bool lsplant_c_is_hooked(JNIEnv* env, jobject method);
bool lsplant_c_deoptimize(JNIEnv* env, jobject method);
bool lsplant_c_make_dex_file_trusted(JNIEnv* env, jobject cookie);

#ifdef __cplusplus
}
#endif
