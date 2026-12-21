#!/system/bin/sh
# Magisk / KernelSU / APatch boot script (used as post-fs-data.sh and service.sh)
# for the standalone AxiomCap SSL Unpinning Zygisk module.
# Initializes /data/adb/axiomcap/ and writes module.state without touching system CA stores.
set -eu
umask 077

DATA_DIR=/data/adb/axiomcap
MODULE_VERSION_CODE=300

init_data_dir() {
    mkdir -p "$DATA_DIR"
    chown 0:0 "$DATA_DIR"
    chmod 0700 "$DATA_DIR"
    # Clean obsolete artifacts left over from earlier unified v1/v2 installs.
    rm -rf "$DATA_DIR/dexcache" "$DATA_DIR/ca_bundled.der" 2>/dev/null || true
}

write_module_state() {
    boot_id=""
    if [ -r /proc/sys/kernel/random/boot_id ]; then
        boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || true)
    fi
    tmp="$DATA_DIR/.module.state.tmp.$$"
    {
        printf 'module_version_code=%s\n' "$MODULE_VERSION_CODE"
        printf 'boot_id=%s\n' "$boot_id"
    } > "$tmp"
    chown 0:0 "$tmp"
    chmod 0600 "$tmp"
    mv "$tmp" "$DATA_DIR/module.state"
}

init_data_dir || true
write_module_state || true
exit 0
