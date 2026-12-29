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

work_dir="$(mktemp -d "${TMPDIR:-/tmp}/tls-helper.XXXXXX")"
trap 'rm -rf "$work_dir"' EXIT
mkdir -p "$work_dir/src/c/t/n" "$work_dir/classes" "$work_dir/dex"

# Sanitize package, class, and identifier names at build time so no product/brand strings
# survive in the embedded DEX string table.
python3 - "$script_dir/src/dev/axiomcap/unpin" "$work_dir/src/c/t/n" <<'PY'
import os, re, sys

src_dir, dst_dir = sys.argv[1], sys.argv[2]

file_map = {
    "NativeBridge.java": "B.java",
    "AxiomProvider.java": "P.java",
    "AxiomTrustManager.java": "T.java",
}

replacements = [
    ("package dev.axiomcap.unpin;", "package c.t.n;"),
    ("AxiomTrustManagerFactorySpi", "F"),
    ("AxiomAndroidCaStoreSpi", "K"),
    ("AxiomSslContextSpi", "S"),
    ("CaStoreProxyProvider", "C"),
    ("AxiomTrustManager", "T"),
    ("AxiomProvider", "P"),
    ("NativeBridge", "B"),
]

def strip_comments(text: str) -> str:
    # Remove block and line comments without breaking string literals.
    pattern = re.compile(
        r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|/\*.*?\*/|//[^\n]*',
        re.DOTALL,
    )
    def repl(m):
        s = m.group(0)
        if s.startswith('"') or s.startswith("'"):
            return s
        return ""
    return pattern.sub(repl, text)

for src_name, dst_name in file_map.items():
    src_path = os.path.join(src_dir, src_name)
    text = open(src_path, "r", encoding="utf-8").read()
    text = strip_comments(text)
    for old, new in replacements:
        text = text.replace(old, new)
    with open(os.path.join(dst_dir, dst_name), "w", encoding="utf-8") as f:
        f.write(text)
PY

javac -g:none -source 11 -target 11 -Xlint:all,-options -cp "$android_jar" -d "$work_dir/classes" \
  "$work_dir"/src/c/t/n/*.java

"$d8_bin" --release --min-api 29 --lib "$android_jar" --output "$work_dir/dex" \
  "$work_dir/classes"/c/t/n/*.class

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
lower = data.lower()
for forbidden in (b"axiom", b"unpin", b"hostnameverifier"):
    if forbidden in lower:
        sys.stderr.write(f"Sanitization check failed: found {forbidden!r} in generated DEX\n")
        sys.exit(1)

with open(out_path, "w", encoding="utf-8") as f:
    f.write("// Auto-generated helper DEX. Do not edit by hand.\n")
    f.write("#pragma once\n\n")
    f.write("#include <cstddef>\n")
    f.write("#include <cstdint>\n\n")
    f.write("namespace axiom {\n\n")
    f.write('inline constexpr const char* kHelperBridgeClassName = "c.t.n.B";\n')
    f.write('inline constexpr const char* kHelperProviderClassName = "c.t.n.P";\n')
    f.write('inline constexpr const char* kHelperTrustManagerClassName = "c.t.n.T";\n\n')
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
