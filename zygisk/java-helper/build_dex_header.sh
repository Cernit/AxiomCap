#!/usr/bin/env bash
set -euo pipefail

sdk="$1"
out_header="$2"

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
android_jar="$(ls -1 "$sdk"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
d8_bin="$(ls -1 "$sdk"/build-tools/*/d8 2>/dev/null | sort -V | tail -n 1 || true)"

if [[ -z "$android_jar" || ! -f "$android_jar" ]]; then
  echo "Android SDK platform android.jar not found under $sdk/platforms" >&2
  exit 1
fi
if [[ -z "$d8_bin" || ! -x "$d8_bin" ]]; then
  echo "Android SDK d8 not found under $sdk/build-tools" >&2
  exit 1
fi

work_dir="$(mktemp -d "${TMPDIR:-/tmp}/axiom-java-helper.XXXXXX")"
trap 'rm -rf "$work_dir"' EXIT
mkdir -p "$work_dir/classes" "$work_dir/dex"

javac -source 11 -target 11 -Xlint:all,-options -cp "$android_jar" -d "$work_dir/classes" \
  "$script_dir"/src/dev/axiomcap/unpin/*.java

"$d8_bin" --release --min-api 29 --lib "$android_jar" --output "$work_dir/dex" \
  "$work_dir/classes"/dev/axiomcap/unpin/*.class

dex_file="$work_dir/dex/classes.dex"
if [[ ! -s "$dex_file" ]]; then
  echo "d8 did not produce classes.dex" >&2
  exit 1
fi

mkdir -p "$(dirname "$out_header")"
tmp_header="$out_header.tmp.$$"

python3 - "$dex_file" "$tmp_header" <<'PY'
import sys
dex_path, out_path = sys.argv[1], sys.argv[2]
data = open(dex_path, "rb").read()
with open(out_path, "w", encoding="utf-8") as f:
    f.write("// Auto-generated from zygisk/java-helper. Do not edit by hand.\n")
    f.write("#pragma once\n\n")
    f.write("#include <cstddef>\n")
    f.write("#include <cstdint>\n\n")
    f.write("namespace axiom {\n\n")
    f.write(f"inline constexpr size_t kJavaHooksDexSize = {len(data)};\n")
    f.write("alignas(8) inline constexpr uint8_t kJavaHooksDex[] = {\n")
    for i in range(0, len(data), 16):
        chunk = ", ".join(f"0x{b:02x}" for b in data[i:i+16])
        f.write(f"    {chunk},\n")
    f.write("};\n\n")
    f.write("}  // namespace axiom\n")
PY

if [[ -f "$out_header" ]] && cmp -s "$tmp_header" "$out_header"; then
  rm -f "$tmp_header"
else
  mv "$tmp_header" "$out_header"
fi
