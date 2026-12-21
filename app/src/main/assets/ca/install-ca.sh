#!/system/bin/sh
# Magisk / KernelSU / APatch boot script (used as post-fs-data.sh and service.sh).
# Installs AxiomCapCa into the active system/APEX CA store so Conscrypt updates
# and other roots are retained. Never writes to the underlying store.
set -eu
umask 077

MODDIR=${0%/*}
set -- "$MODDIR"/ca/*.0
[ "$#" -eq 1 ] && [ -s "$1" ] || exit 1
cert=$1
hash=${cert##*/}
hash=${hash%.0}

store=/system/etc/security/cacerts
apex=/apex/com.android.conscrypt/cacerts
if [ "$(/system/bin/getprop ro.build.version.sdk)" -ge 34 ] && [ -d "$apex" ]; then
    set -- "$apex"/*.0
    if [ -s "$1" ]; then store=$apex; fi
fi
set -- "$store"/*.0
[ -s "$1" ] || exit 1

# A late-start retry is harmless if the early mount is already visible.
index=0
while [ -e "$store/$hash.$index" ]; do
    if cmp -s "$cert" "$store/$hash.$index"; then exit 0; fi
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
exit 0
