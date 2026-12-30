# One shell per Root session. The app keeps stdin open until STOP or process exit.
PATH=/system/bin:/system/xbin:/product/bin:/vendor/bin:/sbin
export PATH
umask 077
set +e
case "$(id -u 2>/dev/null)" in
    0) ;;
    ''|*[!0-9]*) echo "ERR 无法确认当前用户"; exit 1 ;;
    *) echo "ERR ROOT_REQUIRED"; exit 1 ;;
esac
BASE_CHAIN=AXIOMCAP_OUT
BASE_PROXY_CHAIN=AXIOMCAP_PROXY
BASE_TCP_CHAIN=AXIOMCAP_TCP
BASE_UDP_CHAIN=AXIOMCAP_UDP
BASE_NATIVE_CHAIN=AXIOMCAP_TPROXY
BASE_UDP_NATIVE_CHAIN=AXIOMCAP_TPROXY_UDP
CHAIN=$BASE_CHAIN
PROXY_CHAIN=$BASE_PROXY_CHAIN
TCP_CHAIN=$BASE_TCP_CHAIN
UDP_CHAIN=$BASE_UDP_CHAIN
NATIVE_CHAIN=$BASE_NATIVE_CHAIN
UDP_NATIVE_CHAIN=$BASE_UDP_NATIVE_CHAIN
# Bits 24, 25 and 28 avoid netd, vendor/wakeup bits 29..31 and the
# 0x0ce00000 OEM routing mask. Match and write only our three bits.
MASK=0x13000000
LIVE_MARK=0x11000000/$MASK
LIVE_NATIVE=0x12000000/$MASK
LIVE_PREF=9971
LIVE_TABLE=45942
LIVE_NPREF=9973
LIVE_NTABLE=45946
relay_socket=
relay_apk=
relay_abi=
relay_digest=
relay_pid=
native4=
native6=
udp_native4=
udp_native6=
native_route4=0
native_route6=0
native_hook4_tcp=0
native_hook4_udp=0
native_hook6_tcp=0
native_hook6_udp=0
tun=
stage=
phase=idle
chains=
hooks=
routes=
policies=
tcp4=direct
tcp6=direct
udp4=direct
udp6=direct
redirect_port4=0
redirect_port6=0
proxy4_ready=0
proxy6_ready=0
proxy4_rules=
proxy6_rules=
proxy_entries=
NL='
'

# Extract only an APK-bundled helper verified by the application. The
# temporary executable and handshake files are accessible only to Root.
extract_helper() {
    [ "$(stat -c %u /data/local)" = 0 ] || return 1
    case "$3" in arm64-v8a|x86_64) ;; *) return 1 ;; esac
    stage=$(mktemp -d /data/local/axiomcap.XXXXXXXX) || return 1
    unzip -p "$2" "assets/root-$1/$3" > "$stage/helper" || return 1
    sum=$(sha256sum "$stage/helper") || return 1
    [ "${sum%% *}" = "$4" ] && chmod 700 "$stage/helper"
}
make_tun() {
    extract_helper tun "$2" "$3" "$6" && "$stage/helper" "$1" "$4" "$5"
}
remove_helper() {
    if [ -n "$stage" ]; then
        rm -f "$stage/helper" "$stage/status" "$stage/check" "$stage/in" "$stage/out"
        rmdir "$stage"
        stage=
    fi
}
wait_flag() {
    if "$1" -w 5 -t mangle -L OUTPUT -n >/dev/null 2>&1; then echo 5
    elif "$1" -w -t mangle -L OUTPUT -n >/dev/null 2>&1; then echo w
    fi
}
restore_flag() {
    command -v "$1" >/dev/null 2>&1 || return 0
    if printf '' | "$1" --noflush -w >/dev/null 2>&1; then echo w
    elif printf '' | "$1" --noflush >/dev/null 2>&1; then echo n
    fi
}
W4=$(wait_flag iptables)
W6=$(wait_flag ip6tables)
R4=$(restore_flag iptables-restore)
R6=$(restore_flag ip6tables-restore)
S4=0
S6=0
command -v iptables-save >/dev/null 2>&1 && S4=1
command -v ip6tables-save >/dev/null 2>&1 && S6=1
IP_BATCH=0
if ip -4 -batch /dev/null >/dev/null 2>&1; then IP_BATCH=1; fi

ipt() {
    case "$1" in
        4) bin=iptables; wait_opt=$W4 ;;
        6) bin=ip6tables; wait_opt=$W6 ;;
    esac
    shift
    case "$wait_opt" in
        5) "$bin" -w 5 "$@" ;;
        w) "$bin" -w "$@" ;;
        *) "$bin" "$@" ;;
    esac
}
restore_apply() {
    fam=$1
    body=$2
    [ -n "$body" ] || return 0
    if [ "$fam" = 4 ]; then rbin=iptables-restore; ropt=$R4; else rbin=ip6tables-restore; ropt=$R6; fi
    case "$ropt" in
        w) printf '%s\n' "$body" | "$rbin" --noflush -w >/dev/null 2>&1 && return 0 ;;
        n) printf '%s\n' "$body" | "$rbin" --noflush >/dev/null 2>&1 && return 0 ;;
    esac
    # Fallback when *-restore is unavailable (never on an actual rule error if restore exists).
    [ -z "$ropt" ] || return 1
    cur_table=
    rb_chains=
    rb_hooks=
    rb_fail=0
    old_ifs=$IFS
    IFS=$NL
    set -f
    for rline in $body; do
        case "$rline" in
            '*'*) cur_table=${rline#\*} ;;
            COMMIT|'') ;;
            ':'*)
                cname=${rline#:}
                cname=${cname%% *}
                if ipt "$fam" -t "$cur_table" -N "$cname"; then
                    rb_chains="${cur_table}:${cname} ${rb_chains}"
                else
                    rb_fail=1
                    break
                fi
                ;;
            *)
                IFS=' '
                # shellcheck disable=SC2086
                if ipt "$fam" -t "$cur_table" $rline; then
                    case "$rline" in
                        '-I PREROUTING 1 '*) rb_hooks="${rb_hooks}${cur_table}|-D PREROUTING ${rline#-I PREROUTING 1 }${NL}" ;;
                        '-I OUTPUT 1 '*) rb_hooks="${rb_hooks}${cur_table}|-D OUTPUT ${rline#-I OUTPUT 1 }${NL}" ;;
                    esac
                else
                    rb_fail=1
                    IFS=$NL
                    break
                fi
                IFS=$NL
                ;;
        esac
    done
    if [ "$rb_fail" = 1 ]; then
        for hline in $rb_hooks; do
            [ -n "$hline" ] || continue
            htab=${hline%%|*}
            hrule=${hline#*|}
            IFS=' '
            # shellcheck disable=SC2086
            ipt "$fam" -t "$htab" $hrule >/dev/null 2>&1
            IFS=$NL
        done
        IFS=' '
        for centry in $rb_chains; do
            ipt "$fam" -t "${centry%%:*}" -F "${centry#*:}" >/dev/null 2>&1
        done
        for centry in $rb_chains; do
            ipt "$fam" -t "${centry%%:*}" -X "${centry#*:}" >/dev/null 2>&1
        done
        set +f
        IFS=$old_ifs
        return 1
    fi
    set +f
    IFS=$old_ifs
    return 0
}
dump_family() {
    if [ "$1" = 4 ]; then sbin=iptables-save; has_save=$S4; else sbin=ip6tables-save; has_save=$S6; fi
    if [ "$has_save" = 1 ]; then
        out=$("$sbin" 2>/dev/null | grep -E '^(\*|COMMIT|:AXIOMCAP_|-A AXIOMCAP_|-A OUTPUT .*-j AXIOMCAP_|-A PREROUTING .*-j AXIOMCAP_)')
        if [ -n "$out" ]; then
            printf '%s\n' "$out"
            return 0
        fi
    fi
    nat_s=$(ipt "$1" -t nat -S 2>/dev/null | grep -E '^(-N AXIOMCAP_|-A AXIOMCAP_|-A OUTPUT .*-j AXIOMCAP_|-A PREROUTING .*-j AXIOMCAP_)')
    mangle_s=$(ipt "$1" -t mangle -S 2>/dev/null | grep -E '^(-N AXIOMCAP_|-A AXIOMCAP_|-A OUTPUT .*-j AXIOMCAP_|-A PREROUTING .*-j AXIOMCAP_)')
    if ipt "$1" -t nat -L OUTPUT -n >/dev/null 2>&1; then
        printf '*nat\n%s\nCOMMIT\n' "$nat_s"
    fi
    if ipt "$1" -t mangle -L OUTPUT -n >/dev/null 2>&1; then
        printf '*mangle\n%s\nCOMMIT\n' "$mangle_s"
    fi
}
dump_has_table() {
    case "${NL}$1${NL}" in *"${NL}*$2${NL}"*) return 0 ;; *) return 1 ;; esac
}
dump_has_chain() {
    in_t=0
    old_ifs=$IFS
    IFS=$NL
    set -f
    for dline in $1; do
        case "$dline" in
            "*$2") in_t=1 ;;
            '*'*|COMMIT) in_t=0 ;;
            ":$3 "*|"-N $3")
                if [ "$in_t" = 1 ]; then
                    set +f
                    IFS=$old_ifs
                    return 0
                fi
                ;;
        esac
    done
    set +f
    IFS=$old_ifs
    return 1
}
extract_chain_rules() {
    # Sets C_OUT directly (no subshell fork).
    in_t=0
    found=0
    C_OUT=
    old_ifs=$IFS
    IFS=$NL
    set -f
    for dline in $1; do
        case "$dline" in
            "*$2") in_t=1 ;;
            '*'*|COMMIT) in_t=0 ;;
            ":$3 "*|"-N $3")
                if [ "$in_t" = 1 ]; then
                    found=1
                    C_OUT="-N $3"
                fi
                ;;
            "-A $3 "*)
                if [ "$in_t" = 1 ]; then
                    C_OUT="${C_OUT}${NL}${dline}"
                fi
                ;;
        esac
    done
    set +f
    IFS=$old_ifs
    [ "$found" = 1 ]
}
dump_has_output_hook() {
    in_t=0
    old_ifs=$IFS
    IFS=$NL
    set -f
    for dline in $1; do
        case "$dline" in
            "*$2") in_t=1 ;;
            '*'*|COMMIT) in_t=0 ;;
            "-A OUTPUT "*)
                if [ "$in_t" = 1 ]; then
                    case " $dline " in
                        *" -p $3 "*)
                            case " $dline " in
                                *" -j $4 "*)
                                    set +f
                                    IFS=$old_ifs
                                    return 0
                                    ;;
                            esac
                            ;;
                    esac
                fi
                ;;
        esac
    done
    set +f
    IFS=$old_ifs
    return 1
}
dump_has_native_hook() {
    in_t=0
    old_ifs=$IFS
    IFS=$NL
    set -f
    for dline in $1; do
        case "$dline" in
            "*mangle") in_t=1 ;;
            '*'*|COMMIT) in_t=0 ;;
            "-A PREROUTING "*)
                if [ "$in_t" = 1 ]; then
                    case " $dline " in
                        *" -i lo "*)
                            case " $dline " in
                                *" -p $2 "*)
                                    case " $dline " in
                                        *" --mark "*)
                                            case " $dline " in
                                                *" -j $3 "*)
                                                    set +f
                                                    IFS=$old_ifs
                                                    return 0
                                                    ;;
                                            esac
                                            ;;
                                    esac
                                    ;;
                            esac
                            ;;
                    esac
                fi
                ;;
        esac
    done
    set +f
    IFS=$old_ifs
    return 1
}
can_own_chain() {
    # $1=dump $2=table $3=chain
    dump_has_chain "$1" "$2" "$3" && return 1
    if [ "$cmd" = PROBE ]; then
        dump_has_chain "$1" "$2" "${3%_PROBE}" && return 1
    fi
    return 0
}
track_chain() {
    case " $chains " in *" $1:$2:$3 "*) ;; *) chains="$1:$2:$3 $chains" ;; esac
}
untrack_chain() {
    next_chains=
    for entry in $chains; do
        [ "$entry" = "$1:$2:$3" ] || next_chains="$next_chains $entry"
    done
    chains=${next_chains# }
}
policy() {
    ip "-$1" rule "$2" pref "$PREF" iif "$ingress" fwmark "$MARK" lookup "$TABLE"
}
native_policy() {
    # If TUN creation failed, keep the detached preview local even in
    # the presence of pre-marked packets from another program.
    if [ "$ingress" = lo ] && [ "$NMARK" != "$LIVE_NATIVE" ]; then
        if [ "$1" = 6 ]; then dest=::1; else dest=127.0.0.1; fi
        ip "-$1" rule "$2" pref "$NPREF" to "$dest" iif lo fwmark "$NMARK" lookup "$NTABLE"
    else
        ip "-$1" rule "$2" pref "$NPREF" iif "$ingress" fwmark "$NMARK" lookup "$NTABLE"
    fi
}
native_hook() {
    ipt "$1" -t mangle "$2" PREROUTING -i lo -p "$3" -m mark --mark "$NMARK" -j "$4"
}
relay_alive() {
    # Never signal a recycled PID after a helper exits on its own.
    [ -n "$1" ] && [ "$1" != probe ] && kill -0 "$1" 2>/dev/null || return 1
    [ -r "/proc/$1/status" ] || return 1
    while IFS= read -r sline; do
        case "$sline" in
            PPid:*)
                pp=${sline#PPid:}
                # Trim leading tabs/spaces without forking.
                pp=${pp#"${pp%%[!	 ]*}"}
                [ "$pp" = "$$" ] && return 0
                return 1
                ;;
        esac
    done < "/proc/$1/status"
    return 1
}
stop_relay() {
    if relay_alive "$1"; then
        kill "$1" 2>/dev/null
        wait "$1" 2>/dev/null
    fi
}
install_native_route() {
    if [ "$IP_BATCH" = 1 ]; then
        if [ "$ingress" = lo ] && [ "$NMARK" != "$LIVE_NATIVE" ]; then
            if [ "$1" = 6 ]; then dest=::1; else dest=127.0.0.1; fi
            spec="route add local default dev lo table $NTABLE${NL}rule add pref $NPREF to $dest iif lo fwmark $NMARK lookup $NTABLE"
        else
            spec="route add local default dev lo table $NTABLE${NL}rule add pref $NPREF iif $ingress fwmark $NMARK lookup $NTABLE"
        fi
        if printf '%s\n' "$spec" | ip "-$1" -batch - >/dev/null 2>&1; then
            return 0
        fi
        native_policy "$1" del >/dev/null 2>&1
        ip "-$1" route del local default dev lo table "$NTABLE" >/dev/null 2>&1
        return 1
    fi
    ip "-$1" route add local default dev lo table "$NTABLE" || return 1
    if ! native_policy "$1" add; then
        ip "-$1" route del local default dev lo table "$NTABLE"
        return 1
    fi
    return 0
}
remove_native_route() {
    if [ "$IP_BATCH" = 1 ]; then
        if [ "$ingress" = lo ] && [ "$NMARK" != "$LIVE_NATIVE" ]; then
            if [ "$1" = 6 ]; then dest=::1; else dest=127.0.0.1; fi
            spec="rule del pref $NPREF to $dest iif lo fwmark $NMARK lookup $NTABLE${NL}route del local default dev lo table $NTABLE"
        else
            spec="rule del pref $NPREF iif $ingress fwmark $NMARK lookup $NTABLE${NL}route del local default dev lo table $NTABLE"
        fi
        printf '%s\n' "$spec" | ip "-$1" -batch - >/dev/null 2>&1 && return 0
    fi
    native_policy "$1" del >/dev/null 2>&1
    ip "-$1" route del local default dev lo table "$NTABLE" >/dev/null 2>&1
}
cleanup_family_iptables() {
    fam=$1
    nat_del=
    mangle_del=
    nat_x=
    mangle_x=
    for entry in $hooks; do
        efam=${entry%%:*}
        [ "$efam" = "$fam" ] || continue
        rest=${entry#*:}
        etab=${rest%%:*}
        rest=${rest#*:}
        eproto=${rest%%:*}
        echain=${rest#*:}
        line="-D OUTPUT -p $eproto -j $echain"
        if [ "$etab" = nat ]; then nat_del="${nat_del}${line}${NL}"; else mangle_del="${mangle_del}${line}${NL}"; fi
    done
    if [ "$fam" = 4 ]; then
        [ "$native_hook4_tcp" = 1 ] && mangle_del="${mangle_del}-D PREROUTING -i lo -p tcp -m mark --mark $NMARK -j $NATIVE_CHAIN${NL}"
        [ "$native_hook4_udp" = 1 ] && mangle_del="${mangle_del}-D PREROUTING -i lo -p udp -m mark --mark $NMARK -j $UDP_NATIVE_CHAIN${NL}"
    else
        [ "$native_hook6_tcp" = 1 ] && mangle_del="${mangle_del}-D PREROUTING -i lo -p tcp -m mark --mark $NMARK -j $NATIVE_CHAIN${NL}"
        [ "$native_hook6_udp" = 1 ] && mangle_del="${mangle_del}-D PREROUTING -i lo -p udp -m mark --mark $NMARK -j $UDP_NATIVE_CHAIN${NL}"
    fi
    # Flush all chains before deleting any chain so inter-chain jumps (e.g. OUT -> PROXY) have refcount 0.
    for entry in $chains; do
        efam=${entry%%:*}
        [ "$efam" = "$fam" ] || continue
        rest=${entry#*:}
        etab=${rest%%:*}
        echain=${rest#*:}
        if [ "$etab" = nat ]; then
            nat_del="${nat_del}-F $echain${NL}"
            nat_x="${nat_x}-X $echain${NL}"
        else
            mangle_del="${mangle_del}-F $echain${NL}"
            mangle_x="${mangle_x}-X $echain${NL}"
        fi
    done
    nat_del="${nat_del}${nat_x}"
    mangle_del="${mangle_del}${mangle_x}"
    batch=
    [ -n "$nat_del" ] && batch="*nat${NL}${nat_del}COMMIT${NL}"
    [ -n "$mangle_del" ] && batch="${batch}*mangle${NL}${mangle_del}COMMIT${NL}"
    [ -n "$batch" ] || return 0
    if restore_apply "$fam" "$batch"; then
        return 0
    fi
    # Fallback line-by-line if any rule was externally altered before STOP.
    for entry in $hooks; do
        efam=${entry%%:*}
        [ "$efam" = "$fam" ] || continue
        rest=${entry#*:}
        etab=${rest%%:*}
        rest=${rest#*:}
        ipt "$fam" -t "$etab" -D OUTPUT -p "${rest%%:*}" -j "${rest#*:}"
    done
    if [ "$fam" = 4 ]; then
        [ "$native_hook4_tcp" = 1 ] && native_hook 4 -D tcp "$NATIVE_CHAIN"
        [ "$native_hook4_udp" = 1 ] && native_hook 4 -D udp "$UDP_NATIVE_CHAIN"
    else
        [ "$native_hook6_tcp" = 1 ] && native_hook 6 -D tcp "$NATIVE_CHAIN"
        [ "$native_hook6_udp" = 1 ] && native_hook 6 -D udp "$UDP_NATIVE_CHAIN"
    fi
    for entry in $chains; do
        efam=${entry%%:*}
        [ "$efam" = "$fam" ] || continue
        rest=${entry#*:}
        ipt "$fam" -t "${rest%%:*}" -F "${rest#*:}"
    done
    for entry in $chains; do
        efam=${entry%%:*}
        [ "$efam" = "$fam" ] || continue
        rest=${entry#*:}
        ipt "$fam" -t "${rest%%:*}" -X "${rest#*:}"
    done
}
cleanup() {
    if [ "${relay_pipe_open:-0}" = 1 ]; then
        exec 3>&- 4>&- 2>/dev/null
        relay_pipe_open=0
    fi
    cleanup_family_iptables 4
    cleanup_family_iptables 6
    if [ "$native_route4" = 1 ]; then remove_native_route 4; native_route4=0; fi
    if [ "$native_route6" = 1 ]; then remove_native_route 6; native_route6=0; fi
    for pid in $relay_pid $native4 $native6 $udp_native4 $udp_native6; do
        stop_relay "$pid"
    done
    relay_pid=
    native4=
    native6=
    udp_native4=
    udp_native6=
    native_hook4_tcp=0
    native_hook4_udp=0
    native_hook6_tcp=0
    native_hook6_udp=0
    for family in $policies; do policy "$family" del; done
    for family in $routes; do ip "-$family" route del default dev "$tun" table "$TABLE"; done
    hooks=
    policies=
    routes=
    chains=
    remove_helper
}
trap 'cleanup >/dev/null 2>&1' EXIT
trap 'exit 1' INT TERM HUP PIPE

# Append exclusion rules directly into B_OUT (zero subshell forks).
append_exclusions() {
    ex_fam=$1; ex_tab=$2; ex_ch=$3; ex_proxy=${4:-0}; ex_mark=${5:-1}
    B_OUT="${B_OUT}-A ${ex_ch} -m owner --uid-owner ${my_uid} -j RETURN${NL}"
    if [ "$selection" = exclude ]; then
        for uid in $target_uids; do
            B_OUT="${B_OUT}-A ${ex_ch} -m owner --uid-owner ${uid} -j RETURN${NL}"
        done
    fi
    if [ "$ex_tab" = mangle ]; then
        # Do not steal protected sockets or marks in our own field. Marks
        # outside it survive --set-xmark, even if they vary between packets.
        B_OUT="${B_OUT}-A ${ex_ch} -m mark ! --mark 0/0x13020000 -j RETURN${NL}"
    else
        if [ "$ex_mark" = 1 ]; then
            B_OUT="${B_OUT}-A ${ex_ch} -m mark --mark 0x20000/0x20000 -j RETURN${NL}"
        fi
        if [ "$ex_proxy" = 1 ]; then
            B_OUT="${B_OUT}-A ${ex_ch} -o lo -p tcp -j ${PROXY_CHAIN}${NL}"
        fi
    fi
    B_OUT="${B_OUT}-A ${ex_ch} -o lo -j RETURN${NL}"
    if [ "$ex_fam" = 4 ]; then
        skip="0.0.0.0/8 127.0.0.0/8 224.0.0.0/4 240.0.0.0/4"
    else
        skip="::/128 ::1/128 fe80::/10 ff00::/8"
    fi
    for addr in $skip; do
        B_OUT="${B_OUT}-A ${ex_ch} -d ${addr} -j RETURN${NL}"
    done
}
append_target_rules() {
    # $1=prefix rule text (without -m owner); appends into B_OUT.
    case "$selection" in
        all|exclude) B_OUT="${B_OUT}$1${NL}" ;;
        include)
            for uid in $target_uids; do
                B_OUT="${B_OUT}$1 -m owner --uid-owner ${uid}${NL}"
            done
            ;;
        *) return 1 ;;
    esac
}
valid_ipv4_loopback() {
    case "$1" in *[!0-9.]*|.*|*.|*..*) return 1 ;; esac
    case "$1" in 127.*.*.*) ;; *) return 1 ;; esac
    old_ifs=$IFS
    IFS=.
    set -- $1
    IFS=$old_ifs
    [ $# -eq 4 ] || return 1
    for oct in "$@"; do
        case "$oct" in ''|*[!0-9]*) return 1 ;; esac
        [ "$oct" -ge 0 ] && [ "$oct" -le 255 ] || return 1
    done
    [ "$1" -eq 127 ]
}
parse_local_proxies() {
    if [ -z "$1" ] || [ "$1" = none ]; then
        proxy_entries=
        return 0
    fi
    case "$1" in ,*|*,|*,,*) return 1 ;; esac
    entries=$(echo "$1" | tr ',' ' ') || return 1
    count=0
    for entry in $entries; do
        count=$((count + 1))
        [ "$count" -le 16 ] || return 1
        fam=${entry%%@*}
        rest=${entry#*@}
        [ "$rest" != "$entry" ] || return 1
        ip=${rest%%@*}
        port=${rest#*@}
        [ "$port" != "$rest" ] || return 1
        case "$port" in *@*|''|*[!0-9]*) return 1 ;; esac
        [ "$port" -ge 1 ] && [ "$port" -le 65535 ] || return 1
        case "$fam" in
            4) valid_ipv4_loopback "$ip" || return 1 ;;
            6) [ "$ip" = "::1" ] || return 1 ;;
            *) return 1 ;;
        esac
    done
    proxy_entries=$entries
    return 0
}
append_proxy_rules() {
    pr_fam=$1; pr_port=$2
    for entry in $proxy_entries; do
        efam=${entry%%@*}
        [ "$efam" = "$pr_fam" ] || continue
        rest=${entry#*@}
        eip=${rest%%@*}
        eport=${rest#*@}
        [ "$eport" != "$pr_port" ] || continue
        if [ "$pr_fam" = 4 ]; then dst="$eip/32"; else dst="$eip/128"; fi
        append_target_rules "-A $PROXY_CHAIN -d $dst -p tcp --dport $eport -j REDIRECT --to-ports $pr_port" || return 1
    done
}
populate_proxy_chain() {
    fam=$1; rport=$2
    B_OUT=
    append_proxy_rules "$fam" "$rport" || return 1
    plines=$B_OUT
    batch="*nat${NL}-F ${PROXY_CHAIN}${NL}${plines}COMMIT"
    if ! restore_apply "$fam" "$batch"; then
        ipt "$fam" -t nat -F "$PROXY_CHAIN" || return 1
        old_ifs=$IFS
        IFS=$NL
        set -f
        for rline in $plines; do
            [ -n "$rline" ] || continue
            IFS=' '
            # shellcheck disable=SC2086
            ipt "$fam" -t nat $rline || { set +f; IFS=$old_ifs; return 1; }
            IFS=$NL
        done
        set +f
        IFS=$old_ifs
    fi
    d=$(dump_family "$fam")
    extract_chain_rules "$d" nat "$PROXY_CHAIN" && [ -n "$C_OUT" ] || return 1
    if [ "$fam" = 4 ]; then proxy4_rules=$C_OUT; else proxy6_rules=$C_OUT; fi
}
# Reject a matching selector even if the other program used a different
# mask or an unmasked mark. Disjoint fields (e.g. netd) are independent.
route_available() {
    if echo "$rules" | grep -Eq "^$2:|lookup $3( |$)"; then return 1; fi
    wanted=${4%/*}
    for selector in $(echo "$rules" | sed -n 's/.*fwmark \([^ ]*\).*/\1/p'); do
        value=${selector%/*}
        case "$selector" in */*) mask=${selector#*/} ;; *) mask=0xffffffff ;; esac
        case "$value$mask" in *[!0-9a-fA-Fx]*) return 1 ;; esac
        shared=$((mask & MASK))
        if [ "$shared" != 0 ] && [ "$(((value ^ wanted) & shared))" = 0 ]; then return 1; fi
    done
    [ -z "$(ip "-$1" route show table "$3")" ]
}
prepare_route() {
    # A TUN policy is shared by UDP and any TCP that fell back to TUN.
    rules=$(ip "-$1" rule show) || return 1
    route_available "$1" "$LIVE_PREF" "$LIVE_TABLE" "$LIVE_MARK" || return 1
    if [ "$cmd" = PROBE ]; then
        route_available "$1" "$PREF" "$TABLE" "$MARK" || return 1
    fi
    ip "-$1" route add default dev "$tun" table "$TABLE" || return 1
    routes="$1 $routes"
    if policy "$1" add; then
        policies="$1 $policies"
        if check_route "$1"; then return 0; fi
        policy "$1" del
        policies=${policies#* }
    fi
    ip "-$1" route del default dev "$tun" table "$TABLE"
    routes=${routes#* }
    return 1
}
# A higher-priority policy can shadow an intact rule and table. Ask the
# kernel to resolve a documentation address without sending any packets.
# Some Android ip builds lack 'route get ... mark'. Only a positive lookup
# on a different device is evidence of diversion.
check_marked_route() {
    [ "$cmd" = PROBE ] && return 0
    if [ "$1" = 4 ]; then query=192.0.2.7; else query=2001:db8::7; fi
    resolved=$(ip "-$1" route get "$query" mark "${2%/*}") || return 0
    case " $resolved " in *" dev $3 "*) return 0 ;; *" dev "*) return 1 ;; esac
    return 0
}
check_route() {
    r_out=$(ip "-$1" rule show) || return 1
    ok_rule=0
    old_ifs=$IFS; IFS=$NL; set -f
    for rline in $r_out; do
        case "$rline" in
            "$PREF:"*)
                case " $rline " in
                    *" iif $ingress "*)
                        case " $rline " in
                            *" fwmark $MARK "*)
                                case " $rline " in *" lookup $TABLE "*) ok_rule=1; break ;; esac
                                ;;
                        esac
                        ;;
                esac
                ;;
        esac
    done
    set +f; IFS=$old_ifs
    [ "$ok_rule" = 1 ] || return 1
    rt_out=$(ip "-$1" route show table "$TABLE") || return 1
    ok_rt=0
    old_ifs=$IFS; IFS=$NL; set -f
    for rline in $rt_out; do
        case " $rline " in *' linkdown '*) continue ;; esac
        case " $rline " in " default dev $tun "*) ok_rt=1; break ;; esac
    done
    set +f; IFS=$old_ifs
    [ "$ok_rt" = 1 ] && check_marked_route "$1" "$MARK" "$tun"
}
check_native_route() {
    r_out=$(ip "-$1" rule show) || return 1
    ok_rule=0
    old_ifs=$IFS; IFS=$NL; set -f
    for rline in $r_out; do
        case "$rline" in
            "$NPREF:"*)
                case " $rline " in
                    *" iif $ingress "*)
                        case " $rline " in
                            *" fwmark $NMARK "*)
                                case " $rline " in *" lookup $NTABLE "*) ok_rule=1; break ;; esac
                                ;;
                        esac
                        ;;
                esac
                ;;
        esac
    done
    set +f; IFS=$old_ifs
    [ "$ok_rule" = 1 ] || return 1
    rt_out=$(ip "-$1" route show table "$NTABLE") || return 1
    ok_rt=0
    old_ifs=$IFS; IFS=$NL; set -f
    for rline in $rt_out; do
        case " $rline " in
            " local default dev lo "*|" local 0.0.0.0/0 dev lo "*|" local ::/0 dev lo "*) ok_rt=1; break ;;
        esac
    done
    set +f; IFS=$old_ifs
    [ "$ok_rt" = 1 ] && check_marked_route "$1" "$NMARK" lo
}
parse_selection() {
    case "$1" in
        all) selection=all; target_uids=; return 0 ;;
        include:*|exclude:*) selection=${1%%:*}; ids=${1#*:} ;;
        *) return 1 ;;
    esac
    case "$ids" in ''|,*|*,|*,,*|*[!0-9,]*) return 1 ;; esac
    target_uids=$(echo "$ids" | tr ',' ' ') && [ -n "$target_uids" ] || return 1
    for uid in $target_uids; do
        [ "$uid" != "$my_uid" ] || return 1
    done
}
build_nat_section() {
    # Appends *nat section into B_OUT (zero subshell forks).
    bn_fam=$1; bn_port=$2; bn_pready=$3; bn_mark=$4
    B_OUT="${B_OUT}*nat${NL}"
    [ "$bn_pready" = 1 ] && B_OUT="${B_OUT}:${PROXY_CHAIN} - [0:0]${NL}"
    B_OUT="${B_OUT}:${CHAIN} - [0:0]${NL}"
    if [ "$bn_pready" = 1 ]; then
        append_proxy_rules "$bn_fam" "$bn_port" || return 1
    fi
    append_exclusions "$bn_fam" nat "$CHAIN" "$bn_pready" "$bn_mark"
    append_target_rules "-A $CHAIN -p tcp -j REDIRECT --to-ports $bn_port" || return 1
    B_OUT="${B_OUT}COMMIT${NL}"
}
build_mangle_section() {
    # $1=fam $2=tcp_mode(none|tproxy|tun) $3=tcp_port $4=udp_mode(none|tproxy|tun) $5=udp_port $6=inc_syn
    # Appends *mangle section into B_OUT (zero subshell forks).
    bm_fam=$1; bm_tm=$2; bm_tp=$3; bm_um=$4; bm_up=$5; bm_syn=$6
    [ "$bm_tm" != none ] || [ "$bm_um" != none ] || return 0
    if [ "$bm_fam" = 6 ]; then local_ip=::1; else local_ip=127.0.0.1; fi
    B_OUT="${B_OUT}*mangle${NL}"
    [ "$bm_tm" = tproxy ] && B_OUT="${B_OUT}:${NATIVE_CHAIN} - [0:0]${NL}"
    [ "$bm_um" = tproxy ] && B_OUT="${B_OUT}:${UDP_NATIVE_CHAIN} - [0:0]${NL}"
    [ "$bm_tm" != none ] && B_OUT="${B_OUT}:${TCP_CHAIN} - [0:0]${NL}"
    [ "$bm_um" != none ] && B_OUT="${B_OUT}:${UDP_CHAIN} - [0:0]${NL}"
    if [ "$bm_tm" = tproxy ]; then
        B_OUT="${B_OUT}-A ${NATIVE_CHAIN} -p tcp -j TPROXY --on-ip ${local_ip} --on-port ${bm_tp} --tproxy-mark ${NMARK}${NL}"
        if [ "$cmd" != PROBE ]; then
            B_OUT="${B_OUT}-I PREROUTING 1 -i lo -p tcp -m mark --mark ${NMARK} -j ${NATIVE_CHAIN}${NL}"
        fi
    fi
    if [ "$bm_um" = tproxy ]; then
        B_OUT="${B_OUT}-A ${UDP_NATIVE_CHAIN} -p udp -j TPROXY --on-ip ${local_ip} --on-port ${bm_up} --tproxy-mark ${NMARK}${NL}"
        if [ "$cmd" != PROBE ]; then
            B_OUT="${B_OUT}-I PREROUTING 1 -i lo -p udp -m mark --mark ${NMARK} -j ${UDP_NATIVE_CHAIN}${NL}"
        fi
    fi
    if [ "$bm_tm" != none ]; then
        if [ "$bm_tm" = tproxy ]; then tmark=$NMARK; else tmark=$MARK; fi
        append_exclusions "$bm_fam" mangle "$TCP_CHAIN" 0 1
        append_target_rules "-A $TCP_CHAIN -p tcp -j MARK --set-xmark $tmark" || return 1
        if [ "$bm_syn" = 1 ]; then
            # A missing TCP flag matcher must never disable a working data path.
            B_OUT="${B_OUT}-A ${TCP_CHAIN} -p tcp --syn -m mark --mark ${tmark} -j RETURN${NL}"
        fi
    fi
    if [ "$bm_um" != none ]; then
        if [ "$bm_um" = tproxy ]; then umark=$NMARK; else umark=$MARK; fi
        append_exclusions "$bm_fam" mangle "$UDP_CHAIN" 0 1
        append_target_rules "-A $UDP_CHAIN -p udp -j MARK --set-xmark $umark" || return 1
    fi
    B_OUT="${B_OUT}COMMIT${NL}"
}
apply_mangle_for_family() {
    # $1=fam $2=tm $3=tp $4=um $5=up
    fam=$1; tm=$2; tp=$3; um=$4; up=$5
    [ "$tm" != none ] || [ "$um" != none ] || return 0
    B_OUT=
    build_mangle_section "$fam" "$tm" "$tp" "$um" "$up" 1 || return 1
    if ! restore_apply "$fam" "$B_OUT"; then
        B_OUT=
        build_mangle_section "$fam" "$tm" "$tp" "$um" "$up" 0 || return 1
        restore_apply "$fam" "$B_OUT" || return 1
    fi
    if [ "$tm" = tproxy ]; then
        track_chain "$fam" mangle "$NATIVE_CHAIN"
        if [ "$cmd" != PROBE ]; then
            if [ "$fam" = 4 ]; then native_hook4_tcp=1; else native_hook6_tcp=1; fi
        fi
    fi
    if [ "$um" = tproxy ]; then
        track_chain "$fam" mangle "$UDP_NATIVE_CHAIN"
        if [ "$cmd" != PROBE ]; then
            if [ "$fam" = 4 ]; then native_hook4_udp=1; else native_hook6_udp=1; fi
        fi
    fi
    [ "$tm" != none ] && track_chain "$fam" mangle "$TCP_CHAIN"
    [ "$um" != none ] && track_chain "$fam" mangle "$UDP_CHAIN"
    return 0
}
apply_family_rules() {
    # $1=fam $2=want_nat $3=rport $4=pready $5=tm $6=tp $7=um $8=up
    fam=$1; want_nat=$2; rport=$3; pready=$4; tm=$5; tp=$6; um=$7; up=$8
    if [ "$fam" = 4 ]; then has_r=$R4; else has_r=$R6; fi
    nat_ok=0
    mangle_ok=0
    if [ -n "$has_r" ] && [ "$want_nat" = 1 ] && { [ "$tm" != none ] || [ "$um" != none ]; }; then
        B_OUT=
        if build_nat_section "$fam" "$rport" "$pready" 1 &&
           build_mangle_section "$fam" "$tm" "$tp" "$um" "$up" 1 &&
           restore_apply "$fam" "$B_OUT"; then
            nat_ok=1
            mangle_ok=1
        fi
    fi
    if [ "$want_nat" = 1 ] && [ "$nat_ok" = 0 ]; then
        B_OUT=
        if build_nat_section "$fam" "$rport" "$pready" 1 && restore_apply "$fam" "$B_OUT"; then
            nat_ok=1
        else
            B_OUT=
            if build_nat_section "$fam" "$rport" "$pready" 0 && restore_apply "$fam" "$B_OUT"; then
                nat_ok=1
            fi
        fi
    fi
    if [ "$nat_ok" = 1 ]; then
        track_chain "$fam" nat "$CHAIN"
        if [ "$pready" = 1 ]; then
            track_chain "$fam" nat "$PROXY_CHAIN"
            if [ "$fam" = 4 ]; then proxy4_ready=1; else proxy6_ready=1; fi
        fi
    fi
    if [ "$mangle_ok" = 1 ]; then
        if [ "$tm" = tproxy ]; then
            track_chain "$fam" mangle "$NATIVE_CHAIN"
            if [ "$cmd" != PROBE ]; then
                if [ "$fam" = 4 ]; then native_hook4_tcp=1; else native_hook6_tcp=1; fi
            fi
        fi
        if [ "$um" = tproxy ]; then
            track_chain "$fam" mangle "$UDP_NATIVE_CHAIN"
            if [ "$cmd" != PROBE ]; then
                if [ "$fam" = 4 ]; then native_hook4_udp=1; else native_hook6_udp=1; fi
            fi
        fi
        [ "$tm" != none ] && track_chain "$fam" mangle "$TCP_CHAIN"
        [ "$um" != none ] && track_chain "$fam" mangle "$UDP_CHAIN"
    elif [ "$tm" != none ] || [ "$um" != none ]; then
        if apply_mangle_for_family "$fam" "$tm" "$tp" "$um" "$up"; then
            mangle_ok=1
        fi
    else
        mangle_ok=1
    fi
}
rollback_failed_native_slot() {
    # $1=fam $2=proto(tcp|udp)
    fam=$1; proto=$2
    if [ "$proto" = tcp ]; then
        nchain=$NATIVE_CHAIN; ochain=$TCP_CHAIN
        if [ "$fam" = 4 ]; then native_hook4_tcp=0; else native_hook6_tcp=0; fi
    else
        nchain=$UDP_NATIVE_CHAIN; ochain=$UDP_CHAIN
        if [ "$fam" = 4 ]; then native_hook4_udp=0; else native_hook6_udp=0; fi
    fi
    if [ "$tun_ready" = 1 ]; then
        B_OUT="*mangle${NL}-F ${ochain}${NL}"
        append_exclusions "$fam" mangle "$ochain" 0 1
        append_target_rules "-A $ochain -p $proto -j MARK --set-xmark $MARK"
        rb_tail="-D PREROUTING -i lo -p ${proto} -m mark --mark ${NMARK} -j ${nchain}${NL}-F ${nchain}${NL}-X ${nchain}${NL}COMMIT${NL}"
        if [ "$proto" = tcp ]; then
            rb_syn="${B_OUT}-A ${ochain} -p tcp --syn -m mark --mark ${MARK} -j RETURN${NL}${rb_tail}"
            if ! restore_apply "$fam" "$rb_syn"; then
                restore_apply "$fam" "${B_OUT}${rb_tail}"
            fi
        else
            restore_apply "$fam" "${B_OUT}${rb_tail}"
        fi
        untrack_chain "$fam" mangle "$nchain"
        return 0
    fi
    rb="*mangle${NL}-D PREROUTING -i lo -p ${proto} -m mark --mark ${NMARK} -j ${nchain}${NL}-F ${nchain}${NL}-X ${nchain}${NL}-F ${ochain}${NL}-X ${ochain}${NL}COMMIT${NL}"
    if ! restore_apply "$fam" "$rb"; then
        native_hook "$fam" -D "$proto" "$nchain"
        ipt "$fam" -t mangle -F "$nchain"
        ipt "$fam" -t mangle -X "$nchain"
        ipt "$fam" -t mangle -F "$ochain"
        ipt "$fam" -t mangle -X "$ochain"
    fi
    untrack_chain "$fam" mangle "$nchain"
    untrack_chain "$fam" mangle "$ochain"
}
snapshot_chains_from_dumps() {
    d4=$1; d6=$2
    tcp4_rules=; tcp6_rules=; udp4_rules=; udp6_rules=
    proxy4_rules=; proxy6_rules=
    native4_rules=; native6_rules=; udp_native4_rules=; udp_native6_rules=
    case "$tcp4" in
        redirect)
            extract_chain_rules "$d4" nat "$CHAIN" || return 1; tcp4_rules=$C_OUT
            if [ "$proxy4_ready" = 1 ]; then
                extract_chain_rules "$d4" nat "$PROXY_CHAIN" || return 1; proxy4_rules=$C_OUT
            fi
            ;;
        tun|tproxy) extract_chain_rules "$d4" mangle "$TCP_CHAIN" || return 1; tcp4_rules=$C_OUT ;;
    esac
    case "$tcp6" in
        redirect)
            extract_chain_rules "$d6" nat "$CHAIN" || return 1; tcp6_rules=$C_OUT
            if [ "$proxy6_ready" = 1 ]; then
                extract_chain_rules "$d6" nat "$PROXY_CHAIN" || return 1; proxy6_rules=$C_OUT
            fi
            ;;
        tun|tproxy) extract_chain_rules "$d6" mangle "$TCP_CHAIN" || return 1; tcp6_rules=$C_OUT ;;
    esac
    if [ "$udp4" != direct ]; then extract_chain_rules "$d4" mangle "$UDP_CHAIN" || return 1; udp4_rules=$C_OUT; fi
    if [ "$udp6" != direct ]; then extract_chain_rules "$d6" mangle "$UDP_CHAIN" || return 1; udp6_rules=$C_OUT; fi
    if [ "$tcp4" = tproxy ]; then extract_chain_rules "$d4" mangle "$NATIVE_CHAIN" || return 1; native4_rules=$C_OUT; fi
    if [ "$tcp6" = tproxy ]; then extract_chain_rules "$d6" mangle "$NATIVE_CHAIN" || return 1; native6_rules=$C_OUT; fi
    if [ "$udp4" = tproxy ]; then extract_chain_rules "$d4" mangle "$UDP_NATIVE_CHAIN" || return 1; udp_native4_rules=$C_OUT; fi
    if [ "$udp6" = tproxy ]; then extract_chain_rules "$d6" mangle "$UDP_NATIVE_CHAIN" || return 1; udp_native6_rules=$C_OUT; fi
    return 0
}
prepare_rules() {
    if [ "$phase" != idle ]; then echo "ERR 重复配置转发规则"; return 1; fi
    my_uid=$1
    if [ "$6" = packets ]; then relay_socket=; fi
    if ! parse_selection "$2"; then echo "ERR 无效的应用范围"; return 1; fi
    if ! parse_local_proxies "${7:-none}"; then echo "ERR 无效的本地代理地址"; return 1; fi
    redirect_port4=$3
    redirect_port6=$4
    proxy4_ready=0
    proxy6_ready=0
    tun_ready=0
    if [ "$5" = 1 ] && [ -n "$tun" ]; then tun_ready=1; fi
    # SETUP may start before PROBE finishes. Keep every temporary resource
    # separate, never link OUTPUT or PREROUTING during a probe.
    if [ "$cmd" = PROBE ]; then
        ingress=${tun:-lo}
        CHAIN=${BASE_CHAIN}_PROBE
        PROXY_CHAIN=${BASE_PROXY_CHAIN}_PROBE
        TCP_CHAIN=${BASE_TCP_CHAIN}_PROBE
        UDP_CHAIN=${BASE_UDP_CHAIN}_PROBE
        NATIVE_CHAIN=${BASE_NATIVE_CHAIN}_PROBE
        UDP_NATIVE_CHAIN=${BASE_UDP_NATIVE_CHAIN}_PROBE
        MARK=0x3000000/$MASK
        NMARK=0x10000000/$MASK
        NPREF=9972
        NTABLE=45945
        PREF=9970
        TABLE=45941
    else
        ingress=lo
        CHAIN=$BASE_CHAIN
        PROXY_CHAIN=$BASE_PROXY_CHAIN
        TCP_CHAIN=$BASE_TCP_CHAIN
        UDP_CHAIN=$BASE_UDP_CHAIN
        NATIVE_CHAIN=$BASE_NATIVE_CHAIN
        UDP_NATIVE_CHAIN=$BASE_UDP_NATIVE_CHAIN
        NMARK=$LIVE_NATIVE
        NPREF=$LIVE_NPREF
        NTABLE=$LIVE_NTABLE
        MARK=$LIVE_MARK
        PREF=$LIVE_PREF
        TABLE=$LIVE_TABLE
    fi

    # Phase A: Single snapshot per family to check conflicts and table support.
    dump4=$(dump_family 4)
    dump6=$(dump_family 6)
    has_nat4=0
    has_nat6=0
    if dump_has_table "$dump4" nat; then has_nat4=1; fi
    if dump_has_table "$dump6" nat; then has_nat6=1; fi

    want_nat4=0; want_proxy4=0; want_tcp4_m=0; want_udp4_m=0
    want_nat6=0; want_proxy6=0; want_tcp6_m=0; want_udp6_m=0

    if [ "$3" -gt 0 ] && [ "$has_nat4" = 1 ] && can_own_chain "$dump4" nat "$CHAIN"; then
        want_nat4=1
        can_own_chain "$dump4" nat "$PROXY_CHAIN" && want_proxy4=1
    elif { [ "$tun_ready" = 1 ] || [ -n "$relay_socket" ]; } && can_own_chain "$dump4" mangle "$TCP_CHAIN"; then
        want_tcp4_m=1
    fi
    if { [ "$tun_ready" = 1 ] || [ -n "$relay_socket" ]; } && can_own_chain "$dump4" mangle "$UDP_CHAIN"; then
        want_udp4_m=1
    fi

    if [ "$4" -gt 0 ] && [ "$has_nat6" = 1 ] && can_own_chain "$dump6" nat "$CHAIN"; then
        want_nat6=1
        can_own_chain "$dump6" nat "$PROXY_CHAIN" && want_proxy6=1
    elif { [ "$tun_ready" = 1 ] || [ -n "$relay_socket" ]; } && can_own_chain "$dump6" mangle "$TCP_CHAIN"; then
        want_tcp6_m=1
    fi
    if { [ "$tun_ready" = 1 ] || [ -n "$relay_socket" ]; } && can_own_chain "$dump6" mangle "$UDP_CHAIN"; then
        want_udp6_m=1
    fi

    # Check native route eligibility once per family before extracting helper.
    nroute_ok4=0; nroute_ok6=0
    want_specs=
    if [ -n "$relay_socket" ] && { [ "$want_tcp4_m" = 1 ] || [ "$want_udp4_m" = 1 ]; }; then
        rules=$(ip -4 rule show) &&
            route_available 4 "$LIVE_NPREF" "$LIVE_NTABLE" "$LIVE_NATIVE" &&
            { [ "$cmd" != PROBE ] || route_available 4 "$NPREF" "$NTABLE" "$NMARK"; } &&
            nroute_ok4=1
        if [ "$nroute_ok4" = 1 ]; then
            if [ "$want_tcp4_m" = 1 ] && can_own_chain "$dump4" mangle "$NATIVE_CHAIN"; then want_specs="$want_specs tcp4"; fi
            if [ "$want_udp4_m" = 1 ] && can_own_chain "$dump4" mangle "$UDP_NATIVE_CHAIN"; then want_specs="$want_specs udp4"; fi
        fi
    fi
    if [ -n "$relay_socket" ] && { [ "$want_tcp6_m" = 1 ] || [ "$want_udp6_m" = 1 ]; }; then
        rules=$(ip -6 rule show) &&
            route_available 6 "$LIVE_NPREF" "$LIVE_NTABLE" "$LIVE_NATIVE" &&
            { [ "$cmd" != PROBE ] || route_available 6 "$NPREF" "$NTABLE" "$NMARK"; } &&
            nroute_ok6=1
        if [ "$nroute_ok6" = 1 ]; then
            if [ "$want_tcp6_m" = 1 ] && can_own_chain "$dump6" mangle "$NATIVE_CHAIN"; then want_specs="$want_specs tcp6"; fi
            if [ "$want_udp6_m" = 1 ] && can_own_chain "$dump6" mangle "$UDP_NATIVE_CHAIN"; then want_specs="$want_specs udp6"; fi
        fi
    fi
    want_specs=${want_specs# }

    # Phase B: Extract root-relay ONCE and bind all wanted TPROXY listeners in one process.
    port_tcp4=0; port_udp4=0; port_tcp6=0; port_udp6=0
    relay_pipe_open=0
    if [ -n "$want_specs" ]; then
        if extract_helper relay "$relay_apk" "$relay_abi" "$relay_digest"; then
            ports_line=
            if [ "$cmd" = PROBE ]; then
                # shellcheck disable=SC2086
                ports_line=$("$stage/helper" multi "$my_uid" "$relay_socket" 0 $want_specs 2>/dev/null)
                remove_helper
            else
                if mkfifo -m 600 "$stage/in" "$stage/out" 2>/dev/null; then
                    exec 3<>"$stage/in"
                    # shellcheck disable=SC2086
                    (cd "$stage" && exec 3>&- && exec ./helper multi "$my_uid" "$relay_socket" "${NMARK%/*}" $want_specs) <"$stage/in" >"$stage/out" 2>/dev/null &
                    relay_pid=$!
                    exec 4<"$stage/out"
                    relay_pipe_open=1
                    IFS= read -r ports_line <&4 || ports_line=
                else
                    remove_helper
                fi
            fi
            case "$ports_line" in
                PORTS\ *)
                    for tok in ${ports_line#PORTS }; do
                        k=${tok%%=*}; v=${tok#*=}
                        case "$v" in ''|*[!0-9]*) v=0 ;; esac
                        case "$k" in
                            tcp4) port_tcp4=$v ;;
                            udp4) port_udp4=$v ;;
                            tcp6) port_tcp6=$v ;;
                            udp6) port_udp6=$v ;;
                        esac
                    done
                    ;;
            esac
            if [ "$cmd" != PROBE ] && [ "$port_tcp4" = 0 ] && [ "$port_udp4" = 0 ] && [ "$port_tcp6" = 0 ] && [ "$port_udp6" = 0 ]; then
                if [ "$relay_pipe_open" = 1 ]; then
                    exec 3>&- 4>&-
                    relay_pipe_open=0
                fi
                stop_relay "$relay_pid"
                relay_pid=
                remove_helper
            fi
        else
            remove_helper
        fi
    fi

    # Phase C: Install native routes (once per family) and batch-apply iptables rules.
    if [ "$port_tcp4" -gt 0 ] || [ "$port_udp4" -gt 0 ]; then
        if install_native_route 4 && check_native_route 4; then
            native_route4=1
        else
            remove_native_route 4
            port_tcp4=0; port_udp4=0
        fi
    fi
    if [ "$port_tcp6" -gt 0 ] || [ "$port_udp6" -gt 0 ]; then
        if install_native_route 6 && check_native_route 6; then
            native_route6=1
        else
            remove_native_route 6
            port_tcp6=0; port_udp6=0
        fi
    fi

    tm4=none; um4=none; tm6=none; um6=none
    if [ "$want_tcp4_m" = 1 ]; then
        if [ "$port_tcp4" -gt 0 ]; then tm4=tproxy; elif [ "$tun_ready" = 1 ]; then tm4=tun; fi
    fi
    if [ "$want_udp4_m" = 1 ]; then
        if [ "$port_udp4" -gt 0 ]; then um4=tproxy; elif [ "$tun_ready" = 1 ]; then um4=tun; fi
    fi
    if [ "$want_tcp6_m" = 1 ]; then
        if [ "$port_tcp6" -gt 0 ]; then tm6=tproxy; elif [ "$tun_ready" = 1 ]; then tm6=tun; fi
    fi
    if [ "$want_udp6_m" = 1 ]; then
        if [ "$port_udp6" -gt 0 ]; then um6=tproxy; elif [ "$tun_ready" = 1 ]; then um6=tun; fi
    fi

    apply_family_rules 4 "$want_nat4" "$3" "$want_proxy4" "$tm4" "$port_tcp4" "$um4" "$port_udp4"
    nat4_ok=$nat_ok; mangle4_ok=$mangle_ok
    if [ "$mangle4_ok" = 0 ]; then
        tm4=none; um4=none; port_tcp4=0; port_udp4=0
        if [ "$native_route4" = 1 ]; then remove_native_route 4; native_route4=0; fi
    fi
    if [ "$want_nat4" = 1 ] && [ "$nat4_ok" = 0 ] && [ "$tun_ready" = 1 ] && can_own_chain "$dump4" mangle "$TCP_CHAIN"; then
        if apply_mangle_for_family 4 tun 0 none 0; then tm4=tun; fi
    fi

    apply_family_rules 6 "$want_nat6" "$4" "$want_proxy6" "$tm6" "$port_tcp6" "$um6" "$port_udp6"
    nat6_ok=$nat_ok; mangle6_ok=$mangle_ok
    if [ "$mangle6_ok" = 0 ]; then
        tm6=none; um6=none; port_tcp6=0; port_udp6=0
        if [ "$native_route6" = 1 ]; then remove_native_route 6; native_route6=0; fi
    fi
    if [ "$want_nat6" = 1 ] && [ "$nat6_ok" = 0 ] && [ "$tun_ready" = 1 ] && can_own_chain "$dump6" mangle "$TCP_CHAIN"; then
        if apply_mangle_for_family 6 tun 0 none 0; then tm6=tun; fi
    fi

    tcp4=direct; udp4=direct; tcp6=direct; udp6=direct
    if [ "$nat4_ok" = 1 ]; then tcp4=redirect; elif [ "$tm4" != none ]; then tcp4=$tm4; fi
    if [ "$um4" != none ]; then udp4=$um4; fi
    if [ "$nat6_ok" = 1 ]; then tcp6=redirect; elif [ "$tm6" != none ]; then tcp6=$tm6; fi
    if [ "$um6" != none ]; then udp6=$um6; fi

    # Phase D: Concurrent self-check over the helper pipe (SETUP only).
    if [ "$cmd" != PROBE ] && [ "$relay_pipe_open" = 1 ]; then
        check_specs=
        [ "$tcp4" = tproxy ] && check_specs="$check_specs tcp4"
        [ "$udp4" = tproxy ] && check_specs="$check_specs udp4"
        [ "$tcp6" = tproxy ] && check_specs="$check_specs tcp6"
        [ "$udp6" = tproxy ] && check_specs="$check_specs udp6"
        check_specs=${check_specs# }
        checked_line=
        if [ -n "$check_specs" ]; then
            printf 'CHECK %s\n' "$check_specs" >&3
            IFS= read -r checked_line <&4 || checked_line=
        else
            printf 'QUIT\n' >&3
        fi
        exec 3>&- 4>&-
        relay_pipe_open=0
        remove_helper

        chk_tcp4=fail; chk_udp4=fail; chk_tcp6=fail; chk_udp6=fail
        if relay_alive "$relay_pid"; then
            case "$checked_line" in
                CHECKED\ *)
                    for tok in ${checked_line#CHECKED }; do
                        k=${tok%%=*}; v=${tok#*=}
                        # RELAY_CHECK_HOOK
                        case "$k" in
                            tcp4) chk_tcp4=$v ;;
                            udp4) chk_udp4=$v ;;
                            tcp6) chk_tcp6=$v ;;
                            udp6) chk_udp6=$v ;;
                        esac
                    done
                    ;;
            esac
        fi

        if [ "$tcp4" = tproxy ]; then
            if [ "$chk_tcp4" = ok ]; then native4=$relay_pid
            else rollback_failed_native_slot 4 tcp; if [ "$tun_ready" = 1 ]; then tcp4=tun; else tcp4=direct; fi; fi
        fi
        if [ "$udp4" = tproxy ]; then
            if [ "$chk_udp4" = ok ]; then udp_native4=$relay_pid
            else rollback_failed_native_slot 4 udp; if [ "$tun_ready" = 1 ]; then udp4=tun; else udp4=direct; fi; fi
        fi
        if [ "$tcp6" = tproxy ]; then
            if [ "$chk_tcp6" = ok ]; then native6=$relay_pid
            else rollback_failed_native_slot 6 tcp; if [ "$tun_ready" = 1 ]; then tcp6=tun; else tcp6=direct; fi; fi
        fi
        if [ "$udp6" = tproxy ]; then
            if [ "$chk_udp6" = ok ]; then udp_native6=$relay_pid
            else rollback_failed_native_slot 6 udp; if [ "$tun_ready" = 1 ]; then udp6=tun; else udp6=direct; fi; fi
        fi

        if [ "$native_route4" = 1 ] && [ "$tcp4" != tproxy ] && [ "$udp4" != tproxy ]; then
            remove_native_route 4; native_route4=0
        fi
        if [ "$native_route6" = 1 ] && [ "$tcp6" != tproxy ] && [ "$udp6" != tproxy ]; then
            remove_native_route 6; native_route6=0
        fi
        if [ -z "$native4$udp_native4$native6$udp_native6" ]; then
            stop_relay "$relay_pid"
            relay_pid=
        fi
    fi

    # Phase E: Bring up TUN and policy routes only if at least one path needs TUN.
    if [ "$tcp4" = tun ] || [ "$udp4" = tun ] || [ "$tcp6" = tun ] || [ "$udp6" = tun ]; then
        if ip link set dev "$tun" mtu 1500 up; then
            if [ "$tcp4" = tun ] || [ "$udp4" = tun ]; then
                if ! prepare_route 4; then
                    [ "$tcp4" = tun ] && tcp4=direct
                    [ "$udp4" = tun ] && udp4=direct
                fi
            fi
            if [ "$tcp6" = tun ] || [ "$udp6" = tun ]; then
                if ! prepare_route 6; then
                    [ "$tcp6" = tun ] && tcp6=direct
                    [ "$udp6" = tun ] && udp6=direct
                fi
            fi
        else
            [ "$tcp4" = tun ] && tcp4=direct
            [ "$udp4" = tun ] && udp4=direct
            [ "$tcp6" = tun ] && tcp6=direct
            [ "$udp6" = tun ] && udp6=direct
        fi
    fi

    if [ "$cmd" = PROBE ]; then
        cleanup
        phase=done
    else
        phase=prepared
    fi
    echo "OK $tcp4 $tcp6 $udp4 $udp6"
}
enable_family() {
    fam=$1; tmode=$2; umode=$3
    nat_h=
    mangle_h=
    new_hooks=
    case "$tmode" in
        redirect)
            nat_h="-I OUTPUT 1 -p tcp -j $CHAIN${NL}"
            new_hooks="$fam:nat:tcp:$CHAIN $new_hooks"
            ;;
        tun|tproxy)
            mangle_h="-I OUTPUT 1 -p tcp -j $TCP_CHAIN${NL}"
            new_hooks="$fam:mangle:tcp:$TCP_CHAIN $new_hooks"
            ;;
    esac
    if [ "$umode" != direct ]; then
        mangle_h="${mangle_h}-I OUTPUT 1 -p udp -j $UDP_CHAIN${NL}"
        new_hooks="$fam:mangle:udp:$UDP_CHAIN $new_hooks"
    fi
    batch=
    [ -n "$nat_h" ] && batch="*nat${NL}${nat_h}COMMIT${NL}"
    [ -n "$mangle_h" ] && batch="${batch}*mangle${NL}${mangle_h}COMMIT${NL}"
    [ -n "$batch" ] || return 0
    restore_apply "$fam" "$batch" || return 1
    hooks="${new_hooks}${hooks}"
    return 0
}
check_family_dump() {
    # $1=fam $2=dump $3=tmode $4=umode $5=trules $6=urules $7=check_rules(1|0)
    fam=$1; dump=$2; tmode=$3; umode=$4; trules=$5; urules=$6; chk_rules=${7:-1}
    case "$tmode" in
        redirect)
            dump_has_output_hook "$dump" nat tcp "$CHAIN" || return 1
            if [ "$chk_rules" = 1 ]; then
                extract_chain_rules "$dump" nat "$CHAIN" && [ "$C_OUT" = "$trules" ] || return 1
                if [ "$fam" = 4 ] && [ "$proxy4_ready" = 1 ]; then
                    extract_chain_rules "$dump" nat "$PROXY_CHAIN" && [ "$C_OUT" = "$proxy4_rules" ] || return 1
                elif [ "$fam" = 6 ] && [ "$proxy6_ready" = 1 ]; then
                    extract_chain_rules "$dump" nat "$PROXY_CHAIN" && [ "$C_OUT" = "$proxy6_rules" ] || return 1
                fi
            fi
            ;;
        tun|tproxy)
            dump_has_output_hook "$dump" mangle tcp "$TCP_CHAIN" || return 1
            if [ "$chk_rules" = 1 ]; then
                extract_chain_rules "$dump" mangle "$TCP_CHAIN" && [ "$C_OUT" = "$trules" ] || return 1
            fi
            ;;
    esac
    if [ "$umode" != direct ]; then
        dump_has_output_hook "$dump" mangle udp "$UDP_CHAIN" || return 1
        if [ "$chk_rules" = 1 ]; then
            extract_chain_rules "$dump" mangle "$UDP_CHAIN" && [ "$C_OUT" = "$urules" ] || return 1
        fi
    fi
    if [ "$tmode" = tproxy ]; then
        if [ "$fam" = 4 ]; then pid=$native4; expected=$native4_rules; else pid=$native6; expected=$native6_rules; fi
        relay_alive "$pid" && dump_has_native_hook "$dump" tcp "$NATIVE_CHAIN" || return 1
        if [ "$chk_rules" = 1 ]; then
            extract_chain_rules "$dump" mangle "$NATIVE_CHAIN" && [ "$C_OUT" = "$expected" ] || return 1
        fi
    fi
    if [ "$umode" = tproxy ]; then
        if [ "$fam" = 4 ]; then pid=$udp_native4; expected=$udp_native4_rules; else pid=$udp_native6; expected=$udp_native6_rules; fi
        relay_alive "$pid" && dump_has_native_hook "$dump" udp "$UDP_NATIVE_CHAIN" || return 1
        if [ "$chk_rules" = 1 ]; then
            extract_chain_rules "$dump" mangle "$UDP_NATIVE_CHAIN" && [ "$C_OUT" = "$expected" ] || return 1
        fi
    fi
    if [ "$tmode" = tproxy ] || [ "$umode" = tproxy ]; then check_native_route "$fam" || return 1; fi
    if [ "$tmode" = tun ] || [ "$umode" = tun ]; then check_route "$fam" || return 1; fi
    return 0
}
syn_count() {
    case "$2" in
        tun|tproxy)
            last=$(ipt "$1" -t mangle -n -v -x -L "$TCP_CHAIN" | tail -n 1)
            # No counter extension means the last rule is MARK, not RETURN.
            # Never mistake the number of marked packets for handshake attempts.
            set -f
            set -- $last
            [ "$3" = RETURN ] || { echo -; return; }
            case "$1" in ''|*[!0-9]*) echo - ;; *) echo "$1" ;; esac ;;
        *) echo - ;;
    esac
}
update_proxies() {
    if [ "$phase" != active ]; then echo "ERR 透明代理未激活"; return 1; fi
    if ! parse_local_proxies "${1:-none}"; then echo "ERR 无效的本地代理地址"; return 1; fi
    if [ "$tcp4" = redirect ] && [ "$proxy4_ready" = 1 ]; then
        populate_proxy_chain 4 "$redirect_port4" || { echo "ERR 更新本地代理规则失败"; return 1; }
    fi
    if [ "$tcp6" = redirect ] && [ "$proxy6_ready" = 1 ]; then
        populate_proxy_chain 6 "$redirect_port6" || { echo "ERR 更新本地代理规则失败"; return 1; }
    fi
    echo OK
}
healthy() {
    [ "$phase" = active ] || return 1
    d4=$(dump_family 4)
    d6=$(dump_family 6)
    check_family_dump 4 "$d4" "$tcp4" "$udp4" "$tcp4_rules" "$udp4_rules" &&
        check_family_dump 6 "$d6" "$tcp6" "$udp6" "$tcp6_rules" "$udp6_rules"
}
commit_rules() {
    if [ "$phase" != prepared ] || [ "$tcp4:$tcp6:$udp4:$udp6" = direct:direct:direct:direct ]; then
        echo "ERR 无可用的 Root 转发路径"
        return 1
    fi
    phase=active
    if enable_family 4 "$tcp4" "$udp4" && enable_family 6 "$tcp6" "$udp6"; then
        d4=$(dump_family 4)
        d6=$(dump_family 6)
        if snapshot_chains_from_dumps "$d4" "$d6" &&
           check_family_dump 4 "$d4" "$tcp4" "$udp4" "$tcp4_rules" "$udp4_rules" 0 &&
           check_family_dump 6 "$d6" "$tcp6" "$udp6" "$tcp6_rules" "$udp6_rules" 0; then
            echo OK
            return 0
        fi
    fi
    cleanup
    phase=done
    echo "ERR 转发规则未生效，请重新检测"
}
reset_prepared() {
    if [ "$phase" != prepared ]; then echo "ERR 无法重置转发状态"; return 1; fi
    cleanup
    phase=idle
    tcp4=direct; tcp6=direct; udp4=direct; udp6=direct
    proxy4_ready=0; proxy6_ready=0
    echo OK
}
# Connected sockets have a matching peer. Unconnected UDP sockets can send
# to several peers and may be bound to a wildcard address. Never guess a UID
# when multiple owners match, including IPv4-mapped IPv6 sockets.
lookup_file() {
    [ -r "$1" ] || return
    while read -r sl loc rem st q tr rt owner rest; do
        case "$loc" in *:"$4") ;; *) continue ;; esac
        [ "$owner" != "$my_uid" ] || continue
        if [ "$transport" = udp ]; then
            case "$loc" in "$2"|"00000000:$4"|"00000000000000000000000000000000:$4") ;; *) continue ;; esac
            case "$rem" in "$3"|00000000:0000|00000000000000000000000000000000:0000) ;; *) continue ;; esac
        else
            [ "$rem" = "$3" ] || continue
            if [ "$loc" = "$2" ]; then exact=$owner; return; fi
        fi
        if [ -n "$found" ] && [ "$found" != "$owner" ]; then found=-1; else found=$owner; fi
    done < "$1"
}
echo READY
while read -r cmd a1 a2 a3 a4 a5 a6 a7; do
    case "$cmd" in
        TUN)
            if make_tun "$a1" "$a2" "$a3" "$a4" "$a5" "$a6" 2>/dev/null; then
                tun=$a5
                echo TUN
            else
                echo UNAVAILABLE
            fi
            remove_helper
            ;;
        RELAY)
            if [ "$phase" = idle ]; then
                relay_apk=$a1
                relay_abi=$a2
                relay_digest=$a3
                relay_socket=$a4
                echo OK
            else
                echo "ERR 重复配置转发规则"
            fi
            ;;
        PROBE|SETUP)
            prepare_rules "$a1" "$a2" "$a3" "$a4" "$a5" "$a6" "$a7" 2>/dev/null
            ;;
        RESET)
            reset_prepared 2>/dev/null
            ;;
        PROXIES)
            update_proxies "$a1" 2>/dev/null
            ;;
        COMMIT)
            commit_rules 2>/dev/null
            ;;
        UID)
            found=
            exact=
            case "$a6" in 17) transport=udp ;; *) transport=tcp ;; esac
            if [ "$a1" != - ]; then
                lookup_file "/proc/net/$transport" "$a1" "$a2" "$a5" 2>/dev/null
            fi
            if [ -z "$exact" ]; then
                lookup_file "/proc/net/${transport}6" "$a3" "$a4" "$a5" 2>/dev/null
            fi
            echo "UID ${exact:-${found:--1}}"
            ;;
        PING)
            if healthy >/dev/null 2>&1; then
                echo "PONG $(syn_count 4 "$tcp4" 2>/dev/null) $(syn_count 6 "$tcp6" 2>/dev/null)"
            else
                echo "ERR 透明代理规则已失效"
            fi
            ;;
        STOP)
            cleanup >/dev/null 2>&1
            trap - EXIT INT TERM HUP PIPE
            echo OK
            exit 0
            ;;
    esac
done
