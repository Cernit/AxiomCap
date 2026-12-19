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
dest_dir="$out_assets/zygisk-unpin"
mkdir -p "$dest_dir"

# Clean stale ABIs not in target_abis.
for existing in arm64-v8a x86_64 armeabi-v7a; do
  keep=0
  for abi in "${target_abis[@]}"; do
    [[ "$abi" == "$existing" ]] && keep=1
  done
  if [[ "$keep" -eq 0 ]]; then
    rm -f "$dest_dir/$existing.so"
  fi
done

verify_elf_16k() {
  local so_path="$1"
  local abi="$2"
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
  # Verify only the two required Zygisk entrypoints are exported (GLOBAL/WEAK DEFINED).
  local exports
  exports=$("$llvm_readelf" --dyn-syms -W "$so_path" | awk '
    NR > 3 && ($5 == "GLOBAL" || $5 == "WEAK") && $7 != "UND" && $8 != "" { print $8 }
  ' | sort -u)
  local expected=$'zygisk_companion_entry\nzygisk_module_entry'
  if [[ "$exports" != "$expected" ]]; then
    echo "Unexpected exported symbols in $so_path:" >&2
    echo "$exports" >&2
    exit 1
  fi
}

for abi in "${target_abis[@]}"; do
  abi_build="$build_root/$abi"
  gen_args=()
  if [[ -n "$ninja_bin" ]]; then
    gen_args=(-G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja_bin")
  fi
  "$cmake_bin" -S "$script_dir" -B "$abi_build" "${gen_args[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" \
    "-DANDROID_ABI=$abi" \
    "-DANDROID_PLATFORM=android-29" \
    "-DANDROID_STL=c++_static" \
    "-DCMAKE_BUILD_TYPE=Release"
  "$cmake_bin" --build "$abi_build" --target axiom_unpin

  raw_so="$abi_build/libaxiom_unpin.so"
  out_so="$dest_dir/$abi.so"
  cp "$raw_so" "$out_so"
  "$llvm_strip" --strip-all "$out_so"
  chmod 0644 "$out_so"
  verify_elf_16k "$out_so" "$abi"
done
