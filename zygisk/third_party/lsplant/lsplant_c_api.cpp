// LGPL-3.0 C ABI wrapper for LSPlant shared library distribution.
// Compiled exclusively inside liblsplant.so so callers can load it dynamically via dlopen/dlsym
// without static linking or C++ STL ABI coupling.

#include "lsplant_c_api.h"

#include <string_view>

#include "lsplant.hpp"

extern "C" {

[[gnu::visibility("default")]] uint32_t lsplant_c_abi_version(void) {
    return LSPLANT_C_ABI_VERSION;
}

[[gnu::visibility("default")]] bool lsplant_c_init(JNIEnv* env, const LsplantCInitInfo* info) {
    if (env == nullptr || info == nullptr) return false;
    if (info->abi_version != LSPLANT_C_ABI_VERSION) return false;
    if (info->inline_hooker == nullptr || info->inline_unhooker == nullptr ||
        info->art_symbol_resolver == nullptr || info->art_symbol_prefix_resolver == nullptr) {
        return false;
    }

    auto hooker = info->inline_hooker;
    auto unhooker = info->inline_unhooker;
    auto resolver = info->art_symbol_resolver;
    auto prefix_resolver = info->art_symbol_prefix_resolver;
    void* ud = info->user_data;

    lsplant::InitInfo cpp_info{
        .inline_hooker =
            [hooker, ud](void* target, void* replace) -> void* {
                return hooker(target, replace, ud);
            },
        .inline_unhooker =
            [unhooker, ud](void* func) -> bool {
                return unhooker(func, ud);
            },
        .art_symbol_resolver =
            [resolver, ud](std::string_view symbol) -> void* {
                return resolver(symbol.data(), symbol.size(), ud);
            },
        .art_symbol_prefix_resolver =
            [prefix_resolver, ud](std::string_view prefix) -> void* {
                return prefix_resolver(prefix.data(), prefix.size(), ud);
            },
    };
    if (info->generated_class_name != nullptr && info->generated_class_name[0] != '\0') {
        cpp_info.generated_class_name = info->generated_class_name;
    }
    if (info->generated_source_name != nullptr) {
        cpp_info.generated_source_name = info->generated_source_name;
    }
    if (info->generated_field_name != nullptr && info->generated_field_name[0] != '\0') {
        cpp_info.generated_field_name = info->generated_field_name;
    }
    if (info->generated_method_name != nullptr && info->generated_method_name[0] != '\0') {
        cpp_info.generated_method_name = info->generated_method_name;
    }
    return lsplant::Init(env, cpp_info);
}

[[gnu::visibility("default")]] jobject lsplant_c_hook(JNIEnv* env,
                                                      jobject target_method,
                                                      jobject hooker_object,
                                                      jobject callback_method) {
    if (env == nullptr || target_method == nullptr || hooker_object == nullptr ||
        callback_method == nullptr) {
        return nullptr;
    }
    return lsplant::Hook(env, target_method, hooker_object, callback_method);
}

[[gnu::visibility("default")]] bool lsplant_c_unhook(JNIEnv* env, jobject target_method) {
    if (env == nullptr || target_method == nullptr) return false;
    return lsplant::UnHook(env, target_method);
}

[[gnu::visibility("default")]] bool lsplant_c_is_hooked(JNIEnv* env, jobject method) {
    if (env == nullptr || method == nullptr) return false;
    return lsplant::IsHooked(env, method);
}

[[gnu::visibility("default")]] bool lsplant_c_deoptimize(JNIEnv* env, jobject method) {
    if (env == nullptr || method == nullptr) return false;
    return lsplant::Deoptimize(env, method);
}

[[gnu::visibility("default")]] bool lsplant_c_make_dex_file_trusted(JNIEnv* env, jobject cookie) {
    if (env == nullptr || cookie == nullptr) return false;
    return lsplant::MakeDexFileTrusted(env, cookie);
}

}  // extern "C"
