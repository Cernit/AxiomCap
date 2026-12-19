cmake_minimum_required(VERSION 3.22.1)
project(axiomcap_zygisk LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

option(AXIOM_BUILD_HOST_TESTS "Build host C++ unit tests" OFF)
option(AXIOM_ENABLE_ASAN "Enable AddressSanitizer and UBSan for host tests" OFF)
option(AXIOM_BUILD_ANDROID_TEST_LIB "Build standalone Android JNI harness for Phase 2 ART hook tests" OFF)
set(AXIOM_GENERATED_DIR "${CMAKE_CURRENT_SOURCE_DIR}/build/generated" CACHE PATH "Generated headers directory")

# Self-contained micro-ecc (secp256r1 + SHA-256 only, portable C across host and Android ABIs).
add_library(axiom_uecc STATIC
    third_party/micro-ecc/uECC.c
)
target_include_directories(axiom_uecc PUBLIC
    third_party/micro-ecc
)
target_compile_definitions(axiom_uecc PUBLIC
    uECC_PLATFORM=uECC_arch_other
    uECC_OPTIMIZATION_LEVEL=2
    uECC_SUPPORTS_secp160r1=0
    uECC_SUPPORTS_secp192r1=0
    uECC_SUPPORTS_secp224r1=0
    uECC_SUPPORTS_secp256r1=1
    uECC_SUPPORTS_secp256k1=0
    uECC_SUPPORTS_ECDSA=1
    uECC_SUPPORTS_SHA256=1
    uECC_SUPPORT_COMPRESSED_POINT=0
)
target_compile_options(axiom_uecc PRIVATE -Os -fvisibility=hidden -ffunction-sections -fdata-sections)

# Pure C++ core shared between host tests and the Android Zygisk module/companion.
add_library(axiom_core STATIC
    src/config_parser.cpp
    src/breaker.cpp
    src/ca_verifier.cpp
    src/flutter_scanner.cpp
    src/dex_scanner.cpp
)
target_include_directories(axiom_core PUBLIC src)
target_link_libraries(axiom_core PUBLIC axiom_uecc z)
target_compile_options(axiom_core PRIVATE
    -Wall -Wextra -Werror
    -fvisibility=hidden
    -ffunction-sections -fdata-sections
)

if(AXIOM_BUILD_HOST_TESTS)
    enable_testing()
    if(AXIOM_ENABLE_ASAN)
        set(SANITIZER_FLAGS -fsanitize=address,undefined -fno-omit-frame-pointer -g)
        target_compile_options(axiom_uecc PRIVATE ${SANITIZER_FLAGS})
        target_compile_options(axiom_core PRIVATE ${SANITIZER_FLAGS})
    endif()

    foreach(test_name ca_verifier_test config_parser_test breaker_test flutter_scanner_test dex_scanner_test)
        add_executable(${test_name} tests/${test_name}.cpp)
        target_include_directories(${test_name} PRIVATE src tests)
        target_link_libraries(${test_name} PRIVATE axiom_core)
        target_compile_options(${test_name} PRIVATE -Wall -Wextra -Werror)
        if(AXIOM_ENABLE_ASAN)
            target_compile_options(${test_name} PRIVATE ${SANITIZER_FLAGS})
            target_link_options(${test_name} PRIVATE ${SANITIZER_FLAGS})
        endif()
        add_test(NAME ${test_name} COMMAND ${test_name})
    endforeach()
endif()

if(ANDROID)
    # 1. xDL static library (ELF symbol and section traversal + prefix lookup)
    file(GLOB XDL_SOURCES third_party/xdl/*.c)
    add_library(axiom_xdl STATIC ${XDL_SOURCES})
    target_include_directories(axiom_xdl PUBLIC third_party/xdl/include third_party/xdl)
    target_compile_options(axiom_xdl PRIVATE
        -Os -fvisibility=hidden -ffunction-sections -fdata-sections
    )

    # 2. ByteHook static library (PLT/GOT hooking + standalone libdl dlopen monitor)
    file(GLOB BHOOK_SOURCES third_party/bhook/*.c)
    add_library(axiom_bhook STATIC ${BHOOK_SOURCES})
    target_include_directories(axiom_bhook PUBLIC
        third_party/bhook/include
        third_party/bhook
        third_party/bhook/third_party/bsd
        third_party/bhook/third_party/lss
    )
    target_compile_definitions(axiom_bhook PRIVATE BH_DISABLE_SHADOWHOOK_DL_MONITOR=1)
    target_compile_options(axiom_bhook PRIVATE
        -Os -fvisibility=hidden -ffunction-sections -fdata-sections
    )

    # 3. Inline hooking backend: ShadowHook on ARM64/ARM32 (MIT), LSPosed/Dobby on x86_64 (Apache-2.0)
    set(USE_SHADOWHOOK OFF)
    set(USE_DOBBY OFF)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(SH_ARCH "arm64")
        set(USE_SHADOWHOOK ON)
    elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
        set(SH_ARCH "arm")
        set(USE_SHADOWHOOK ON)
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(USE_DOBBY ON)
    endif()

    if(USE_SHADOWHOOK)
        file(GLOB SH_SOURCES
            third_party/shadowhook/*.c
            third_party/shadowhook/arch/${SH_ARCH}/*.c
            third_party/shadowhook/arch/${SH_ARCH}/*.S
            third_party/shadowhook/common/*.c
        )
        add_library(axiom_shadowhook STATIC ${SH_SOURCES})
        target_include_directories(axiom_shadowhook PUBLIC
            third_party/shadowhook/include
            third_party/shadowhook
            third_party/shadowhook/arch/${SH_ARCH}
            third_party/shadowhook/common
            third_party/shadowhook/third_party/bsd
            third_party/shadowhook/third_party/lss
            third_party/xdl/include
            third_party/xdl
        )
        target_compile_definitions(axiom_shadowhook PRIVATE AXIOM_SHADOWHOOK_NO_LINKER_MONITOR=1)
        target_compile_options(axiom_shadowhook PRIVATE
            -Os -fvisibility=hidden -ffunction-sections -fdata-sections
        )
        target_link_libraries(axiom_shadowhook PUBLIC axiom_xdl axiom_bhook)
        target_link_libraries(axiom_core PUBLIC axiom_shadowhook)
    endif()

    if(USE_DOBBY)
        set(DOBBY_DEBUG OFF CACHE BOOL "" FORCE)
        set(DOBBY_GENERATE_SHARED OFF CACHE BOOL "" FORCE)
        set(Plugin.SymbolResolver OFF CACHE BOOL "" FORCE)
        set(Plugin.Android.BionicLinkerUtil OFF CACHE BOOL "" FORCE)
        set(Plugin.ImportTableReplace OFF CACHE BOOL "" FORCE)
        add_subdirectory(third_party/dobby EXCLUDE_FROM_ALL)
        target_compile_options(dobby PRIVATE -Os -fvisibility=hidden -ffunction-sections -fdata-sections)
    endif()

    target_link_libraries(axiom_core PUBLIC axiom_xdl axiom_bhook)

    # 4. Final Zygisk v4 module shared library (MIT-licensed; loads LGPL-3.0 liblsplant.so dynamically via dlopen)
    add_library(axiom_unpin SHARED
        src/module.cpp
        src/companion.cpp
        src/native_hooks.cpp
        src/java_hooks.cpp
    )
    target_include_directories(axiom_unpin PRIVATE
        include
        src
        third_party/lsplant/include
        ${AXIOM_GENERATED_DIR}
    )
    target_link_libraries(axiom_unpin PRIVATE
        axiom_core
        axiom_bhook
        axiom_xdl
        log
        dl
        z
    )
    if(USE_SHADOWHOOK)
        target_link_libraries(axiom_unpin PRIVATE axiom_shadowhook)
    endif()
    if(USE_DOBBY)
        target_link_libraries(axiom_unpin PRIVATE dobby)
        target_include_directories(axiom_unpin PRIVATE third_party/dobby/include)
    endif()

    target_compile_options(axiom_unpin PRIVATE
        -Os
        -Wall -Wextra -Werror
        -fvisibility=hidden
        -ffunction-sections -fdata-sections
        -fno-exceptions -fno-rtti
    )
    target_link_options(axiom_unpin PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/zygisk.map.txt
        -static-libstdc++
    )

    if(AXIOM_BUILD_ANDROID_TEST_LIB)
        # Standalone JNI test harness for verifying Phase 2 LSPlant ART hooks on Android 12 & 17 emulators.
        # Built only for netlab androidTest, never bundled into the main AxiomCap APK.
        add_library(axiom_java_test SHARED
            src/native_hooks.cpp
            src/java_hooks.cpp
            tests/android_java_hooks_jni.cpp
        )
        target_include_directories(axiom_java_test PRIVATE
            include
            src
            third_party/lsplant/include
            ${AXIOM_GENERATED_DIR}
        )
        target_link_libraries(axiom_java_test PRIVATE
            axiom_core
            axiom_bhook
            axiom_xdl
            log
            dl
            z
        )
        if(USE_SHADOWHOOK)
            target_link_libraries(axiom_java_test PRIVATE axiom_shadowhook)
        endif()
        if(USE_DOBBY)
            target_link_libraries(axiom_java_test PRIVATE dobby)
            target_include_directories(axiom_java_test PRIVATE third_party/dobby/include)
        endif()
        target_compile_options(axiom_java_test PRIVATE
            -Os
            -Wall -Wextra -Werror
            -fvisibility=hidden
            -ffunction-sections -fdata-sections
            -fno-exceptions -fno-rtti
        )
        target_link_options(axiom_java_test PRIVATE
            -Wl,-z,max-page-size=16384
            -Wl,--gc-sections
            -Wl,--exclude-libs,ALL
            -static-libstdc++
        )
    endif()
endif()
