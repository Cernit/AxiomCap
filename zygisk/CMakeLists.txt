cmake_minimum_required(VERSION 3.22.1)
project(axiomcap_zygisk LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

option(AXIOM_BUILD_HOST_TESTS "Build host C++ unit tests" OFF)
option(AXIOM_ENABLE_ASAN "Enable AddressSanitizer and UBSan for host tests" OFF)
option(AXIOM_BUILD_ANDROID_TEST_LIB "Build standalone Android JNI harness for V3 Plan A tests" OFF)
set(AXIOM_GENERATED_DIR "${CMAKE_CURRENT_SOURCE_DIR}/build/generated" CACHE PATH "Generated headers directory")

# Pure C++ core shared between host tests and the Android Zygisk module/companion.
# Zero third-party crypto or inline-hook libraries.
add_library(axiom_core STATIC
    src/config_parser.cpp
    src/breaker.cpp
    src/ca_verifier.cpp
    src/static_tls_scanner.cpp
    src/inline_hook_64_decoder.cpp
)
target_include_directories(axiom_core PUBLIC src)
target_compile_options(axiom_core PRIVATE
    -Wall -Wextra -Werror
    -fvisibility=hidden
    -ffunction-sections -fdata-sections
)

if(AXIOM_BUILD_HOST_TESTS)
    enable_testing()
    if(AXIOM_ENABLE_ASAN)
        set(SANITIZER_FLAGS -fsanitize=address,undefined -fno-omit-frame-pointer -g)
        target_compile_options(axiom_core PRIVATE ${SANITIZER_FLAGS})
    endif()

    foreach(test_name
            ca_verifier_test
            config_parser_test
            breaker_test
            shm_ipc_test
            static_tls_scanner_test
            inline_hook_64_test
            native_hooks_logic_test)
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
    # Only third-party native library: xDL (~2,302 lines, MIT).
    file(GLOB XDL_SOURCES third_party/xdl/*.c)
    add_library(axiom_xdl STATIC ${XDL_SOURCES})
    target_include_directories(axiom_xdl PUBLIC third_party/xdl/include third_party/xdl)
    target_compile_options(axiom_xdl PRIVATE
        -Os -fvisibility=hidden -ffunction-sections -fdata-sections
    )
    target_link_libraries(axiom_core PUBLIC axiom_xdl)

    set(AXIOM_ANDROID_HOOK_SOURCES
        src/plt_hook.cpp
        src/dl_monitor.cpp
        src/native_hooks.cpp
        src/jni_conscrypt_hooks.cpp
        src/java_provider_init.cpp
        src/inline_hook_64.cpp
    )

    # Single MIT-licensed Zygisk v4 module shared library (zero LGPL dependencies).
    add_library(axiom_unpin SHARED
        src/module.cpp
        src/companion.cpp
        ${AXIOM_ANDROID_HOOK_SOURCES}
    )
    target_include_directories(axiom_unpin PRIVATE
        include
        src
        ${AXIOM_GENERATED_DIR}
    )
    target_link_libraries(axiom_unpin PRIVATE
        axiom_core
        axiom_xdl
        log
        dl
        z
    )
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
        add_library(axiom_plan_a_test SHARED
            ${AXIOM_ANDROID_HOOK_SOURCES}
            tests/android_java_hooks_jni.cpp
        )
        target_include_directories(axiom_plan_a_test PRIVATE
            include
            src
            ${AXIOM_GENERATED_DIR}
        )
        target_link_libraries(axiom_plan_a_test PRIVATE
            axiom_core
            axiom_xdl
            log
            dl
            z
        )
        target_compile_options(axiom_plan_a_test PRIVATE
            -Os
            -Wall -Wextra -Werror
            -fvisibility=hidden
            -ffunction-sections -fdata-sections
            -fno-exceptions -fno-rtti
        )
        target_link_options(axiom_plan_a_test PRIVATE
            -Wl,-z,max-page-size=16384
            -Wl,--gc-sections
            -Wl,--exclude-libs,ALL
            -static-libstdc++
        )
    endif()
endif()
