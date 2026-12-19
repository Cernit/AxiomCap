#!/usr/bin/env bash
set -euo pipefail

sdk="$1"
out_jni="$2"

ndk="${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}"
if [[ ! -d "$ndk" ]]; then
  echo "Android NDK not found at $ndk" >&2
  exit 1
fi

cmake_bin="$(ls -1d "$sdk/cmake"/*/bin/cmake 2>/dev/null | sort -V | tail -n 1 || command -v cmake || true)"
ninja_bin="$(ls -1d "$sdk/cmake"/*/bin/ninja 2>/dev/null | sort -V | tail -n 1 || command -v ninja || true)"
toolchain="$ndk/build/cmake/android.toolchain.cmake"

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
gen_dir="$script_dir/build/generated"
mkdir -p "$gen_dir"

bash "$script_dir/java-helper/build_dex_header.sh" "$sdk" "$gen_dir/java_hooks_dex.h"

for abi in arm64-v8a x86_64; do
  gen_args=()
  if [[ -n "$ninja_bin" ]]; then
    gen_args=(-G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja_bin")
  fi

  abi_build="$script_dir/build/android-test/$abi"
  "$cmake_bin" -S "$script_dir" -B "$abi_build" "${gen_args[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" \
    "-DANDROID_ABI=$abi" \
    "-DANDROID_PLATFORM=android-29" \
    "-DANDROID_STL=c++_static" \
    "-DAXIOM_GENERATED_DIR=$gen_dir" \
    "-DAXIOM_BUILD_ANDROID_TEST_LIB=ON" \
    "-DCMAKE_BUILD_TYPE=Release" >/dev/null
  "$cmake_bin" --build "$abi_build" --target axiom_java_test

  lsp_build="$script_dir/build/lsplant/$abi"
  "$cmake_bin" -S "$script_dir/third_party/lsplant" -B "$lsp_build" "${gen_args[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" \
    "-DANDROID_ABI=$abi" \
    "-DANDROID_PLATFORM=android-29" \
    "-DANDROID_STL=c++_static" \
    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" \
    "-DCMAKE_BUILD_TYPE=Release" >/dev/null
  "$cmake_bin" --build "$lsp_build" --target lsplant

  mkdir -p "$out_jni/$abi"
  cp "$abi_build/libaxiom_java_test.so" "$out_jni/$abi/libaxiom_java_test.so"
  cp "$lsp_build/liblsplant.so" "$out_jni/$abi/liblsplant.so"
done
