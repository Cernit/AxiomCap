#!/usr/bin/env bash
set -euo pipefail

sdk="$1"
out_assets="$2"
abis_csv="${3:-arm64-v8a,x86_64}"
include_32="${4:-true}"

ndk="${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}"
if [[ ! -d "$ndk" ]]; then
  echo "Android NDK not found at $ndk" >&2
  exit 1
fi

case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "Use macOS or Linux to build the Zygisk module" >&2; exit 1 ;;
esac

# Locate CMake + Ninja from Android SDK or PATH.
cmake_bin=""
ninja_bin=""
if [[ -d "$sdk/cmake" ]]; then
  latest_cmake_dir="$(ls -1d "$sdk/cmake"/*/bin 2>/dev/null | sort -V | tail -n 1 || true)"
  if [[ -n "$latest_cmake_dir" && -x "$latest_cmake_dir/cmake" ]]; then
    cmake_bin="$latest_cmake_dir/cmake"
    if [[ -x "$latest_cmake_dir/ninja" ]]; then
      ninja_bin="$latest_cmake_dir/ninja"
    fi
  fi
fi
if [[ -z "$cmake_bin" ]]; then
  cmake_bin="$(command -v cmake || true)"
fi
if [[ -z "$ninja_bin" ]]; then
  ninja_bin="$(command -v ninja || true)"
fi
if [[ -z "$cmake_bin" ]]; then
  echo "CMake not found in $sdk/cmake or PATH" >&2
  exit 1
fi

toolchain="$ndk/build/cmake/android.toolchain.cmake"
llvm_strip="$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip"
llvm_readelf="$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-readelf"

# Build list of target ABIs (validating strictly against allowed ABIs).
declare -a target_abis=()
IFS=',' read -r -a requested <<< "$abis_csv"
for abi in "${requested[@]}"; do
  case "$abi" in
    arm64-v8a|x86_64|armeabi-v7a) target_abis+=("$abi") ;;
    *) echo "Unsupported Zygisk ABI: $abi" >&2; exit 1 ;;
  esac
done

if [[ "$include_32" == "true" ]]; then
  has_arm32=0
  for abi in "${target_abis[@]}"; do
    [[ "$abi" == "armeabi-v7a" ]] && has_arm32=1
  done
  if [[ "$has_arm32" -eq 0 ]]; then
    target_abis+=("armeabi-v7a")
  fi
fi

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
build_root="$script_dir/build/android"
lsplant_build_root="$script_dir/build/lsplant"
gen_dir="$script_dir/build/generated"
dest_dir="$out_assets/zygisk-unpin"
mkdir -p "$dest_dir" "$gen_dir"

# Step 1: Compile embedded Phase 2 Java helper DEX -> C++ header.
bash "$script_dir/java-helper/build_dex_header.sh" "$sdk" "$gen_dir/java_hooks_dex.h"

# Clean stale ABIs not in target_abis.
for existing in arm64-v8a x86_64 armeabi-v7a; do
  keep=0
  for abi in "${target_abis[@]}"; do
    [[ "$abi" == "$existing" ]] && keep=1
  done
  if [[ "$keep" -eq 0 ]]; then
    rm -f "$dest_dir/$existing.so"
    rm -rf "$dest_dir/lib/$existing"
  fi
done

verify_elf_16k_and_exports() {
  local so_path="$1"
  local abi="$2"
  local expected_exports="$3"

  # Verify 16 KiB LOAD segment alignment for 64-bit ABIs.
  if [[ "$abi" == "arm64-v8a" || "$abi" == "x86_64" ]]; then
    local aligns
    aligns=$("$llvm_readelf" -lW "$so_path" | awk '$1 == "LOAD" { print $NF }')
    if [[ -z "$aligns" ]]; then
      echo "No PT_LOAD segments found in $so_path" >&2
      exit 1
    fi
    for align in $aligns; do
      local align_dec=$((align))
      if (( align_dec < 16384 )); then
        echo "ELF $so_path ($abi) PT_LOAD alignment $align ($align_dec) < 16384" >&2
        exit 1
      fi
    done
  fi

  local exports
  exports=$("$llvm_readelf" --dyn-syms -W "$so_path" | awk '
    NR > 3 && ($5 == "GLOBAL" || $5 == "WEAK") && $7 != "UND" && $8 != "" { print $8 }
  ' | sort -u)
  if [[ "$exports" != "$expected_exports" ]]; then
    echo "Unexpected exported symbols in $so_path:" >&2
    echo "$exports" >&2
    exit 1
  fi
}

expected_zygisk_exports=$'zygisk_companion_entry\nzygisk_module_entry'
expected_lsplant_exports=$'lsplant_c_abi_version\nlsplant_c_deoptimize\nlsplant_c_hook\nlsplant_c_init\nlsplant_c_is_hooked\nlsplant_c_make_dex_file_trusted\nlsplant_c_unhook'

for abi in "${target_abis[@]}"; do
  gen_args=()
  if [[ -n "$ninja_bin" ]]; then
    gen_args=(-G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja_bin")
  fi

  # Step 2a: Build MIT-licensed AxiomCap Zygisk module.
  abi_build="$build_root/$abi"
  "$cmake_bin" -S "$script_dir" -B "$abi_build" "${gen_args[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" \
    "-DANDROID_ABI=$abi" \
    "-DANDROID_PLATFORM=android-29" \
    "-DANDROID_STL=c++_static" \
    "-DAXIOM_GENERATED_DIR=$gen_dir" \
    "-DCMAKE_BUILD_TYPE=Release"
  "$cmake_bin" --build "$abi_build" --target axiom_unpin

  raw_so="$abi_build/libaxiom_unpin.so"
  out_so="$dest_dir/$abi.so"
  cp "$raw_so" "$out_so"
  "$llvm_strip" --strip-all "$out_so"
  chmod 0644 "$out_so"
  verify_elf_16k_and_exports "$out_so" "$abi" "$expected_zygisk_exports"

  # Step 2b: Build separate LGPL-3.0 liblsplant.so shared library (dynamically loaded at runtime).
  lsp_build="$lsplant_build_root/$abi"
  "$cmake_bin" -S "$script_dir/third_party/lsplant" -B "$lsp_build" "${gen_args[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" \
    "-DANDROID_ABI=$abi" \
    "-DANDROID_PLATFORM=android-29" \
    "-DANDROID_STL=c++_static" \
    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" \
    "-DCMAKE_BUILD_TYPE=Release"
  "$cmake_bin" --build "$lsp_build" --target lsplant

  mkdir -p "$dest_dir/lib/$abi"
  out_lsp="$dest_dir/lib/$abi/liblsplant.so"
  cp "$lsp_build/liblsplant.so" "$out_lsp"
  "$llvm_strip" --strip-all "$out_lsp"
  chmod 0644 "$out_lsp"
  verify_elf_16k_and_exports "$out_lsp" "$abi" "$expected_lsplant_exports"
done
