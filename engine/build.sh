#!/usr/bin/env bash
set -euo pipefail
sdk="$1"
out="$2"
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}"
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "Use macOS or Linux to build the engine" >&2; exit 1 ;;
esac
if [[ ! "$3" =~ ^(arm64-v8a|x86_64)(,(arm64-v8a|x86_64))*$ ]]; then
  echo "axiom.abis must list arm64-v8a or x86_64" >&2
  exit 1
fi
export GOOS=android CGO_ENABLED=1
export CGO_LDFLAGS="-Wl,-z,max-page-size=16384"
assets="${4:-$out/../tunAssets}/root-tun"
relay="${4:-$out/../tunAssets}/root-relay"
mkdir -p "$out" "$assets" "$relay"
for abi in arm64-v8a x86_64; do
  if [[ ",$3," != *",$abi,"* ]]; then rm -f "$out/$abi/libaxiom.so" "$assets/$abi" "$relay/$abi"; continue; fi
  case "$abi" in
    arm64-v8a) export GOARCH=arm64; cpu=aarch64 ;;
    x86_64) export GOARCH=amd64; cpu=x86_64 ;;
  esac
  export CC="$ndk/toolchains/llvm/prebuilt/$host/bin/$cpu-linux-android29-clang"
  mkdir -p "$out/$abi"
  "$CC" -Os -Wall -Wextra -Werror -fPIE -pie -Wl,-z,max-page-size=16384 -s root/tun.c -o "$assets/$abi"
  go build -buildmode=pie -tags=netgo -trimpath -ldflags="-s -w" -o "$relay/$abi" ./cmd/rootrelay
  go build -buildmode=c-shared -trimpath -ldflags="-s -w" -o "$out/$abi/libaxiom.so" .
  rm -f "$out/$abi/libaxiom.h"
done
