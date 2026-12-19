#!/system/bin/sh
# Magisk / KernelSU / APatch boot script (used as post-fs-data.sh and service.sh).
# Installs AxiomCap DebugCa into the active system/APEX CA store and initializes
# /data/adb/axiomcap/ for the integrated Zygisk SSL unpinning companion.
set -eu
umask 077

MODDIR=${0%/*}
DATA_DIR=/data/adb/axiomcap
MODULE_VERSION_CODE=210

init_data_dir() {
    mkdir -p "$DATA_DIR" "$DATA_DIR/dexcache"
    chown 0:0 "$DATA_DIR" "$DATA_DIR/dexcache"
    chmod 0700 "$DATA_DIR" "$DATA_DIR/dexcache"
    if [ -s "$MODDIR/ca/ca_bundled.der" ]; then
        cp "$MODDIR/ca/ca_bundled.der" "$DATA_DIR/.ca_bundled.der.tmp"
        chown 0:0 "$DATA_DIR/.ca_bundled.der.tmp"
        chmod 0600 "$DATA_DIR/.ca_bundled.der.tmp"
        mv "$DATA_DIR/.ca_bundled.der.tmp" "$DATA_DIR/ca_bundled.der"
    fi
    # Ensure separate LGPL-3.0 liblsplant.so carries system_file SELinux label so zygote
    # can mmap(PROT_EXEC) the FD passed by Companion over SCM_RIGHTS.
    for lib in "$MODDIR"/lib/*/*.so; do
        [ -f "$lib" ] || continue
        chown 0:0 "$lib" 2>/dev/null || true
        chmod 0644 "$lib" 2>/dev/null || true
        /system/bin/chcon u:object_r:system_file:s0 "$lib" 2>/dev/null || true
    done
}

CA_MOUNTED=0
CA_STORE_PATH=

mount_ca() {
    set -- "$MODDIR"/ca/*.0
    [ "$#" -eq 1 ] && [ -s "$1" ] || return 1
    cert=$1
    hash=${cert##*/}
    hash=${hash%.0}

    store=/system/etc/security/cacerts
    apex=/apex/com.android.conscrypt/cacerts
    if [ "$(/system/bin/getprop ro.build.version.sdk)" -ge 34 ] && [ -d "$apex" ]; then
        set -- "$apex"/*.0
        if [ -s "$1" ]; then store=$apex; fi
    fi
    CA_STORE_PATH=$store
    set -- "$store"/*.0
    [ -s "$1" ] || return 1

    # A late-start retry is harmless if the early mount is already visible.
    index=0
    while [ -e "$store/$hash.$index" ]; do
        if cmp -s "$cert" "$store/$hash.$index"; then
            CA_MOUNTED=1
            return 0
        fi
        index=$((index + 1))
    done

    # Build the complete view before publishing it. Match the ROM's file labels.
    dir_label=$(/system/bin/ls -Zd "$store")
    file_label=$(/system/bin/ls -Z "$1")
    stage=$(mktemp -d "$MODDIR/.cacerts.XXXXXX")
    trap '/system/bin/umount "$stage" 2>/dev/null || true; rmdir "$stage" 2>/dev/null || true' EXIT
    /system/bin/mount -t tmpfs -o mode=0755,nosuid,nodev,noexec tmpfs "$stage"
    cp "$store"/* "$stage/"
    cp "$cert" "$stage/$hash.$index"
    chown -R 0:0 "$stage"
    chmod 0755 "$stage"
    chmod 0644 "$stage"/*
    /system/bin/chcon "${dir_label%% *}" "$stage"
    /system/bin/chcon "${file_label%% *}" "$stage"/*
    /system/bin/mount -o remount,ro,nosuid,nodev,noexec "$stage"
    /system/bin/mount --bind "$stage" "$store"
    /system/bin/umount "$stage" 2>/dev/null || true
    rmdir "$stage" 2>/dev/null || true
    trap - EXIT
    CA_MOUNTED=1
    return 0
}

write_module_state() {
    boot_id=""
    if [ -r /proc/sys/kernel/random/boot_id ]; then
        boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || true)
    fi
    tmp="$DATA_DIR/.module.state.tmp.$$"
    {
        printf 'module_version_code=%s\n' "$MODULE_VERSION_CODE"
        printf 'ca_mounted=%s\n' "$CA_MOUNTED"
        printf 'ca_store_path=%s\n' "$CA_STORE_PATH"
        printf 'boot_id=%s\n' "$boot_id"
    } > "$tmp"
    chown 0:0 "$tmp"
    chmod 0600 "$tmp"
    mv "$tmp" "$DATA_DIR/module.state"
}

init_data_dir || true
mount_ca || true
write_module_state || true
exit 0
