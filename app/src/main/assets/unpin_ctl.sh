#!/system/bin/sh
# Root control script for AxiomCap standalone Zygisk SSL unpinning module.
# Invoked with strict allowlisted subcommands only. Never interpolate untrusted shell strings.
PATH=/system/bin:/system/xbin:/product/bin:/vendor/bin:/sbin
export PATH
umask 077
set -eu

if [ "$(id -u 2>/dev/null || echo 1)" != 0 ]; then
    echo "ERR 需要 Root 权限"
    exit 1
fi

MOD_DIR=/data/adb/modules/axiomcap_unpin
DATA_DIR=/data/adb/axiomcap
CONFIG_FILE="$DATA_DIR/config.v1"
STATUS_FILE="$DATA_DIR/status.v1"
BREAKER_FILE="$DATA_DIR/breaker.state"
STATE_FILE="$DATA_DIR/module.state"

valid_pkg() {
    case "$1" in
        ''|*[!a-zA-Z0-9._]*|*..*|.*|*.) return 1 ;;
        *.*) ;;
        *) return 1 ;;
    esac
    [ "${#1}" -le 128 ] || return 1
    _old_ifs=$IFS
    IFS='.'
    set -f
    # shellcheck disable=SC2086
    set -- $1
    set +f
    IFS=$_old_ifs
    [ "$#" -ge 2 ] || return 1
    for _seg in "$@"; do
        case "$_seg" in
            [a-zA-Z]*) ;;
            *) return 1 ;;
        esac
    done
    return 0
}

is_blocklisted() {
    case "$1" in
        dev.axiomcap|com.android.systemui|com.android.keychain|com.android.settings|\
        com.topjohnwu.magisk|me.weishu.kernelsu|me.bmax.apatch|org.lsposed.manager|\
        com.android.launcher|com.android.launcher3|com.google.android.apps.nexuslauncher|\
        com.miui.home|com.sec.android.app.launcher|com.oppo.launcher|com.bbk.launcher2|\
        com.huawei.android.launcher|com.hihonor.android.launcher|com.oneplus.launcher|\
        com.android.permissioncontroller|com.google.android.permissioncontroller|\
        com.android.packageinstaller|com.google.android.packageinstaller|\
        com.android.webview|com.google.android.webview)
            return 0 ;;
        *)
            return 1 ;;
    esac
}

ensure_data_dir() {
    mkdir -p "$DATA_DIR"
    chown 0:0 "$DATA_DIR"
    chmod 0700 "$DATA_DIR"
}

filter_ps_pids() {
    _targets="$1"
    while read -r pid name _rest; do
        case "$pid" in
            ''|*[!0-9]*) continue ;;
        esac
        base=${name%%:*}
        case "$base" in
            ''|*[!a-zA-Z0-9._]*) continue ;;
            *.*) ;;
            *) continue ;;
        esac
        case "$_targets" in
            *" $base "*) printf '%s=%s\n' "$base" "$pid" ;;
        esac
    done
}

emit_pkg_pids() {
    targets=" "
    count=0
    for pkg in "$@"; do
        count=$((count + 1))
        [ "$count" -le 64 ] || break
        valid_pkg "$pkg" || continue
        case "$targets" in
            *" $pkg "*) continue ;;
        esac
        targets="${targets}${pkg} "
    done
    [ "$targets" != " " ] || return 0

    ps_out=$(ps -A -w -o PID=,NAME= 2>/dev/null || true)
    if [ -z "$ps_out" ]; then
        ps_out=$(ps -A -o PID=,NAME= 2>/dev/null || true)
    fi
    if [ -z "$ps_out" ]; then
        ps_out=$(ps -A -w -o pid=,args= 2>/dev/null || true)
    fi

    matched=""
    if [ -n "$ps_out" ]; then
        matched=$(printf '%s\n' "$ps_out" | filter_ps_pids "$targets")
    else
        # Fallback when ps is unavailable: single-pass /proc scan with no per-PID forks.
        for p in /proc/[0-9]*; do
            [ -r "$p/cmdline" ] || continue
            cmd=""
            IFS= read -r cmd < "$p/cmdline" 2>/dev/null || true
            base=${cmd%%:*}
            case "$base" in
                ''|*[!a-zA-Z0-9._]*) continue ;;
                *.*) ;;
                *) continue ;;
            esac
            case "$targets" in
                *" $base "*)
                    pid=${p#/proc/}
                    matched="${matched}${base}=${pid} "
                    ;;
            esac
        done
    fi

    [ -n "$matched" ] || return 0
    set -f
    for pkg in $targets; do
        pids=""
        for entry in $matched; do
            case "$entry" in
                "$pkg"=*)
                    pid=${entry#*=}
                    if [ -z "$pids" ]; then pids="$pid"; else pids="$pids,$pid"; fi
                    ;;
            esac
        done
        if [ -n "$pids" ]; then
            printf '%s=%s\n' "$pkg" "$pids"
        fi
    done
    set +f
}

cmd="${1:-}"
shift || true

case "$cmd" in
    status)
        echo "BEGIN_META"
        if [ -d "$MOD_DIR" ]; then
            echo "module_installed=1"
            [ -e "$MOD_DIR/disable" ] && echo "module_disabled=1" || echo "module_disabled=0"
            [ -e "$MOD_DIR/remove" ] && echo "module_removing=1" || echo "module_removing=0"
            if [ -r "$MOD_DIR/module.prop" ]; then
                while IFS= read -r line || [ -n "$line" ]; do
                    case "$line" in
                        version=*|versionCode=*) printf 'prop_%s\n' "$line" ;;
                    esac
                done < "$MOD_DIR/module.prop"
            fi
            [ -d "$MOD_DIR/zygisk" ] && echo "has_zygisk_dir=1" || echo "has_zygisk_dir=0"
        else
            echo "module_installed=0"
        fi
        boot_id=""
        if [ -r /proc/sys/kernel/random/boot_id ]; then
            boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || true)
        fi
        printf 'current_boot_id=%s\n' "$boot_id"
        zygisk_hint=0
        if [ -d /data/adb/modules/zygisksu ] && [ ! -e /data/adb/modules/zygisksu/disable ]; then
            zygisk_hint=1
        elif [ -d /data/adb/modules/rezygisk ] && [ ! -e /data/adb/modules/rezygisk/disable ]; then
            zygisk_hint=1
        elif [ -d /data/adb/modules/zygisk_lsposed ] && [ ! -e /data/adb/modules/zygisk_lsposed/disable ]; then
            zygisk_hint=1
        elif command -v magisk >/dev/null 2>&1; then
            zval=$(magisk --sqlite "SELECT value FROM settings WHERE key='zygisk'" 2>/dev/null || true)
            case "$zval" in *1*) zygisk_hint=1 ;; esac
        fi
        printf 'zygisk_hint=%s\n' "$zygisk_hint"
        echo "END_META"

        echo "BEGIN_MODULE_STATE"
        [ -r "$STATE_FILE" ] && cat "$STATE_FILE" 2>/dev/null || true
        echo "END_MODULE_STATE"

        echo "BEGIN_STATUS"
        [ -r "$STATUS_FILE" ] && cat "$STATUS_FILE" 2>/dev/null || true
        echo "END_STATUS"

        echo "BEGIN_BREAKER"
        [ -r "$BREAKER_FILE" ] && cat "$BREAKER_FILE" 2>/dev/null || true
        echo "END_BREAKER"

        echo "BEGIN_CONFIG_META"
        if [ -r "$CONFIG_FILE" ]; then
            while IFS= read -r line || [ -n "$line" ]; do
                case "$line" in
                    generation=*|enabled=*|mode=*|enable_native=*|enable_java=*|enable_static_tls=*|replay_delegate_fallback=*|java_provider_mode=*|bundle_transport=*|bundle_dir=*|capture_active=*|capture_expires_at=*|ca_sha256=*|scope=*|package=*)
                        printf '%s\n' "$line" ;;
                esac
            done < "$CONFIG_FILE"
        fi
        echo "END_CONFIG_META"

        echo "BEGIN_PIDS"
        if [ -r "$STATUS_FILE" ]; then
            status_pkgs=""
            while IFS= read -r line || [ -n "$line" ]; do
                case "$line" in
                    proc=*)
                        rest=${line#proc=}
                        pkg=${rest%%|*}
                        if valid_pkg "$pkg"; then
                            status_pkgs="$status_pkgs $pkg"
                        fi
                        ;;
                esac
            done < "$STATUS_FILE"
            set -f
            # shellcheck disable=SC2086
            emit_pkg_pids "$@" $status_pkgs
            set +f
        else
            emit_pkg_pids "$@"
        fi
        echo "END_PIDS"
        echo "OK"
        ;;

    write-config)
        ensure_data_dir
        tmp="$DATA_DIR/.config.tmp.$$"
        trap 'rm -f "$tmp" 2>/dev/null || true' EXIT
        head -c 32769 > "$tmp"
        size=$(wc -c < "$tmp" | tr -d ' ')
        if [ "$size" -eq 0 ] || [ "$size" -gt 32768 ]; then
            echo "ERR 配置大小超出限制"
            exit 1
        fi
        chown 0:0 "$tmp"
        chmod 0600 "$tmp"
        mv "$tmp" "$CONFIG_FILE"
        trap - EXIT
        echo "OK"
        ;;

    heartbeat)
        active="${1:-}"
        expires="${2:-}"
        case "$active" in 0|1) ;; *) echo "ERR 无效状态"; exit 1 ;; esac
        case "$expires" in ''|*[!0-9]*) echo "ERR 无效时间戳"; exit 1 ;; esac
        [ "${#expires}" -le 18 ] || { echo "ERR 无效时间戳"; exit 1; }
        if [ ! -r "$CONFIG_FILE" ]; then
            echo "OK"
            exit 0
        fi
        ensure_data_dir
        tmp="$DATA_DIR/.config.hb.$$"
        trap 'rm -f "$tmp" 2>/dev/null || true' EXIT
        seen_active=0
        seen_exp=0
        while IFS= read -r line || [ -n "$line" ]; do
            case "$line" in
                capture_active=*)
                    printf 'capture_active=%s\n' "$active"
                    seen_active=1
                    ;;
                capture_expires_at=*)
                    printf 'capture_expires_at=%s\n' "$expires"
                    seen_exp=1
                    ;;
                session_mac_key=*)
                    if [ "$active" = "0" ]; then
                        printf 'session_mac_key=\n'
                    else
                        printf '%s\n' "$line"
                    fi
                    ;;
                *)
                    printf '%s\n' "$line"
                    ;;
            esac
        done < "$CONFIG_FILE" > "$tmp"
        if [ "$seen_active" -eq 0 ]; then printf 'capture_active=%s\n' "$active" >> "$tmp"; fi
        if [ "$seen_exp" -eq 0 ]; then printf 'capture_expires_at=%s\n' "$expires" >> "$tmp"; fi
        chown 0:0 "$tmp"
        chmod 0600 "$tmp"
        mv "$tmp" "$CONFIG_FILE"
        trap - EXIT
        echo "OK"
        ;;

    reset-breaker)
        target="${1:-}"
        if [ "$target" = "ALL" ]; then
            ensure_data_dir
            rm -f "$BREAKER_FILE"
            echo "OK"
            exit 0
        fi
        if ! valid_pkg "$target"; then
            echo "ERR 无效包名"
            exit 1
        fi
        if [ ! -r "$BREAKER_FILE" ]; then
            echo "OK"
            exit 0
        fi
        ensure_data_dir
        tmp="$DATA_DIR/.breaker.tmp.$$"
        trap 'rm -f "$tmp" 2>/dev/null || true' EXIT
        while IFS= read -r line || [ -n "$line" ]; do
            case "$line" in
                "$target"|"$target"\|*) continue ;;
                *) printf '%s\n' "$line" ;;
            esac
        done < "$BREAKER_FILE" > "$tmp"
        chown 0:0 "$tmp"
        chmod 0600 "$tmp"
        mv "$tmp" "$BREAKER_FILE"
        trap - EXIT
        echo "OK"
        ;;

    restart-app)
        target="${1:-}"
        if ! valid_pkg "$target" || is_blocklisted "$target"; then
            echo "ERR 不允许重启该包名"
            exit 1
        fi
        am force-stop "$target" >/dev/null 2>&1
        echo "OK"
        ;;

    *)
        echo "ERR 未知子命令"
        exit 1
        ;;
esac
