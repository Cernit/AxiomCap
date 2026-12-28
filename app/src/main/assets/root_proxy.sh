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
CHAIN=AXIOMCAP_OUT
PROXY_CHAIN=AXIOMCAP_PROXY
TCP_CHAIN=AXIOMCAP_TCP
UDP_CHAIN=AXIOMCAP_UDP
NATIVE_CHAIN=AXIOMCAP_TPROXY
UDP_NATIVE_CHAIN=AXIOMCAP_TPROXY_UDP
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
native4=
native6=
udp_native4=
udp_native6=
pending_proto=
pending_chain=
pending_family=
pending_pid=
pending_steps=0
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
        rm -f "$stage/helper" "$stage/status" "$stage/check"
        rmdir "$stage"
        stage=
    fi
}
wait_flag() {
    if "$1" -w 5 -t mangle -L OUTPUT -n >/dev/null 2>&1; then echo 5
    elif "$1" -w -t mangle -L OUTPUT -n >/dev/null 2>&1; then echo w
    fi
}
W4=$(wait_flag iptables)
W6=$(wait_flag ip6tables)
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
# Keep an ownership list. In particular a failed probe must never detach a
# running session or remove a rule belonging to another routing program.
new_chain() {
    # Check for a conflicting live name without reserving it during a probe.
    if [ "$cmd" = PROBE ] && ipt "$1" -t "$2" -S "${3%_PROBE}" >/dev/null 2>&1; then return 1; fi
    ipt "$1" -t "$2" -N "$3" || return 1
    chains="$1:$2:$3 $chains"
}
hook() {
    ipt "$1" -t "$2" -I OUTPUT 1 -p "$3" -j "$4" || return 1
    hooks="$1:$2:$3:$4 $hooks"
}
policy() {
    ip "-$1" rule "$2" pref "$PREF" iif "$ingress" fwmark "$MARK" lookup "$TABLE"
}
cleanup() {
    for entry in $hooks; do
        family=${entry%%:*}
        rest=${entry#*:}
        table=${rest%%:*}
        rest=${rest#*:}
        ipt "$family" -t "$table" -D OUTPUT -p "${rest%%:*}" -j "${rest#*:}"
    done
    rollback_native
    # TCP owns the shared local route when both listeners are active.
    if [ -n "$udp_native4" ]; then release_native 4 "$udp_native4" 3 udp "$UDP_NATIVE_CHAIN"; udp_native4=; fi
    if [ -n "$udp_native6" ]; then release_native 6 "$udp_native6" 3 udp "$UDP_NATIVE_CHAIN"; udp_native6=; fi
    if [ -n "$native4" ]; then release_native 4 "$native4" 3 tcp "$NATIVE_CHAIN"; native4=; fi
    if [ -n "$native6" ]; then release_native 6 "$native6" 3 tcp "$NATIVE_CHAIN"; native6=; fi
    for family in $policies; do policy "$family" del; done
    for family in $routes; do ip "-$family" route del default dev "$tun" table "$TABLE"; done
    for entry in $chains; do
        family=${entry%%:*}
        rest=${entry#*:}
        ipt "$family" -t "${rest%%:*}" -F "${rest#*:}"
        ipt "$family" -t "${rest%%:*}" -X "${rest#*:}"
    done
    hooks=
    policies=
    routes=
    chains=
    remove_helper
}
trap 'cleanup >/dev/null 2>&1' EXIT
trap 'exit 1' INT TERM HUP PIPE

# Keep the app's upstream sockets, VPN-protected sockets and non-unicast
# destinations off the proxy. Install all exclusions before linking OUTPUT.
exclusions() {
    ipt "$1" -t "$2" -A "$3" -m owner --uid-owner "$my_uid" -j RETURN || return 1
    if [ "$selection" = exclude ]; then
        for uid in $target_uids; do
            ipt "$1" -t "$2" -A "$3" -m owner --uid-owner "$uid" -j RETURN || return 1
        done
    fi
    if [ "$2" = mangle ]; then
        # Do not steal protected sockets or marks in our own field. Marks
        # outside it survive --set-xmark, even if they vary between packets.
        ipt "$1" -t mangle -A "$3" -m mark ! --mark 0/0x13020000 -j RETURN || return 1
    else
        ipt "$1" -t nat -A "$3" -m mark --mark 0x20000/0x20000 -j RETURN || true
        if [ "$4" = 1 ]; then
            ipt "$1" -t nat -A "$3" -o lo -p tcp -j "$PROXY_CHAIN" || return 1
        fi
    fi
    ipt "$1" -t "$2" -A "$3" -o lo -j RETURN || return 1
    if [ "$1" = 4 ]; then
        skip="0.0.0.0/8 127.0.0.0/8 224.0.0.0/4 240.0.0.0/4"
    else
        skip="::/128 ::1/128 fe80::/10 ff00::/8"
    fi
    for addr in $skip; do
        ipt "$1" -t "$2" -A "$3" -d "$addr" -j RETURN || return 1
    done
}
target_rule() {
    case "$selection" in
        all|exclude) ipt "$@" ;;
        include)
            for uid in $target_uids; do
                ipt "$@" -m owner --uid-owner "$uid" || return 1
            done
            ;;
        *) return 1 ;;
    esac
}
# Compare the whole chain on PING, including every owner match and its order.
# This costs one invocation per chain even with a long list of UIDs.
remember_chain() {
    chain=$(ipt "$1" -t "$2" -S "$3") && [ -n "$chain" ] || return 1
    case "$1:$3" in
        4:$CHAIN|4:$TCP_CHAIN) tcp4_rules=$chain ;;
        6:$CHAIN|6:$TCP_CHAIN) tcp6_rules=$chain ;;
        4:$PROXY_CHAIN) proxy4_rules=$chain ;;
        6:$PROXY_CHAIN) proxy6_rules=$chain ;;
        4:$NATIVE_CHAIN) native4_rules=$chain ;;
        6:$NATIVE_CHAIN) native6_rules=$chain ;;
        4:$UDP_NATIVE_CHAIN) udp_native4_rules=$chain ;;
        6:$UDP_NATIVE_CHAIN) udp_native6_rules=$chain ;;
        4:$UDP_CHAIN) udp4_rules=$chain ;;
        6:$UDP_CHAIN) udp6_rules=$chain ;;
    esac
}
check_chain() {
    ipt "$1" -t "$2" -C OUTPUT -p "$3" -j "$4" &&
        chain=$(ipt "$1" -t "$2" -S "$4") && [ "$chain" = "$5" ]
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
populate_proxy_chain() {
    ipt "$1" -t nat -F "$PROXY_CHAIN" || return 1
    for entry in $proxy_entries; do
        fam=${entry%%@*}
        [ "$fam" = "$1" ] || continue
        rest=${entry#*@}
        ip=${rest%%@*}
        port=${rest#*@}
        [ "$port" != "$2" ] || continue
        if [ "$1" = 4 ]; then dst="$ip/32"; else dst="$ip/128"; fi
        target_rule "$1" -t nat -A "$PROXY_CHAIN" -d "$dst" -p tcp --dport "$port" -j REDIRECT --to-ports "$2" || return 1
    done
    remember_chain "$1" nat "$PROXY_CHAIN"
}
prepare_redirect() {
    [ "$2" -gt 0 ] || return 1
    proxy_ready=0
    if new_chain "$1" nat "$PROXY_CHAIN"; then
        proxy_ready=1
    fi
    if ! new_chain "$1" nat "$CHAIN"; then
        if [ "$proxy_ready" = 1 ]; then
            ipt "$1" -t nat -F "$PROXY_CHAIN"
            ipt "$1" -t nat -X "$PROXY_CHAIN"
            chains=${chains#"$1:nat:$PROXY_CHAIN "}
        fi
        return 1
    fi
    if ! { exclusions "$1" nat "$CHAIN" "$proxy_ready" &&
           target_rule "$1" -t nat -A "$CHAIN" -p tcp -j REDIRECT --to-ports "$2" &&
           remember_chain "$1" nat "$CHAIN" &&
           { [ "$proxy_ready" = 0 ] || populate_proxy_chain "$1" "$2"; }; }; then
        ipt "$1" -t nat -F "$CHAIN"
        ipt "$1" -t nat -X "$CHAIN"
        chains=${chains#"$1:nat:$CHAIN "}
        if [ "$proxy_ready" = 1 ]; then
            ipt "$1" -t nat -F "$PROXY_CHAIN"
            ipt "$1" -t nat -X "$PROXY_CHAIN"
            chains=${chains#"$1:nat:$PROXY_CHAIN "}
        fi
        return 1
    fi
    if [ "$proxy_ready" = 1 ]; then
        if [ "$1" = 4 ]; then proxy4_ready=1; else proxy6_ready=1; fi
    fi
    return 0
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
    ip "-$1" rule show | grep "^$PREF:" | grep -F "iif $ingress " | grep -F "fwmark $MARK" | grep -Eq "lookup $TABLE( |$)" &&
        ip "-$1" route show table "$TABLE" | grep -v linkdown | grep -Eq "^default dev $tun( |$)" &&
        check_marked_route "$1" "$MARK" "$tun"
}
# Native TCP and UDP share a local route, separate from the TUN table.
# The protocol-specific hooks and helper processes are independent.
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
shared_native() {
    case "$1:$2" in
        4:udp) [ -n "$native4" ] ;;
        6:udp) [ -n "$native6" ] ;;
        *) return 1 ;;
    esac
}
relay_alive() {
    # Never signal a recycled PID after a helper exits on its own.
    [ -n "$1" ] && [ "$1" != probe ] && kill -0 "$1" 2>/dev/null &&
        grep -Eq "^PPid:[[:space:]]+$$\$" "/proc/$1/status"
}
stop_relay() {
    if relay_alive "$1"; then
        kill "$1" 2>/dev/null
        wait "$1" 2>/dev/null
    fi
}
release_native() {
    if [ "$3" -ge 3 ] && [ "$2" != probe ]; then native_hook "$1" -D "$4" "$5"; fi
    if ! shared_native "$1" "$4"; then
        if [ "$3" -ge 2 ]; then native_policy "$1" del; fi
        if [ "$3" -ge 1 ]; then ip "-$1" route del local default dev lo table "$NTABLE"; fi
    fi
    stop_relay "$2"
}
rollback_native() {
    if [ -n "$pending_family" ]; then
        release_native "$pending_family" "$pending_pid" "$pending_steps" "$pending_proto" "$pending_chain"
        # The native chain is detached again. Keep it on the ownership
        # list only if a failed delete needs another attempt during STOP.
        if ipt "$pending_family" -t mangle -F "$pending_chain" &&
           ipt "$pending_family" -t mangle -X "$pending_chain"; then
            chains=${chains#* }
        fi
        pending_family=
        pending_pid=
        pending_steps=0
    fi
}
wait_relay() {
    tries=$1
    while [ "$tries" -gt 0 ] && kill -0 "$pending_pid" 2>/dev/null; do
        if [ -s "$stage/status" ] && grep -q "$2" "$stage/status"; then return 0; fi
        sleep 0.04
        tries=$((tries - 1))
    done
    return 1
}
check_native_route() {
    ip "-$1" rule show | grep "^$NPREF:" | grep -F "iif $ingress " | grep -F "fwmark $NMARK" | grep -Eq "lookup $NTABLE( |$)" &&
        ip "-$1" route show table "$NTABLE" | grep -Eq '^local (default|0.0.0.0/0|::/0) dev lo( |$)' &&
        check_marked_route "$1" "$NMARK" lo
}
prepare_native() {
    [ -n "$relay_socket" ] || return 1
    if ! shared_native "$1" "$2"; then
        rules=$(ip "-$1" rule show) || return 1
        route_available "$1" "$LIVE_NPREF" "$LIVE_NTABLE" "$LIVE_NATIVE" || return 1
        if [ "$cmd" = PROBE ]; then
            route_available "$1" "$NPREF" "$NTABLE" "$NMARK" || return 1
        fi
    fi
    new_chain "$1" mangle "$3" || return 1
    pending_family=$1
    pending_proto=$2
    pending_chain=$3
    extract_helper relay "$relay_apk" "$relay_abi" "$relay_digest" || return 1
    if [ "$cmd" = PROBE ]; then
        pending_pid=probe
        port=$("$stage/helper" "$1" "$my_uid" "$relay_socket" 0 "$2") || return 1
    else
        (cd "$stage" && exec ./helper "$1" "$my_uid" "$relay_socket" "${NMARK%/*}" "$2") < /dev/null > "$stage/status" 2>/dev/null &
        pending_pid=$!
        wait_relay 50 '^[0-9][0-9]*$' || return 1
        read -r port < "$stage/status" || return 1
    fi
    case "$port" in ''|*[!0-9]*) return 1 ;; esac
    if [ "$1" = 6 ]; then local_ip=::1; else local_ip=127.0.0.1; fi
    ipt "$1" -t mangle -A "$3" -p "$2" -j TPROXY --on-ip "$local_ip" --on-port "$port" --tproxy-mark "$NMARK" &&
        remember_chain "$1" mangle "$3" || return 1
    if ! shared_native "$1" "$2"; then
        ip "-$1" route add local default dev lo table "$NTABLE" || return 1
        pending_steps=1
        native_policy "$1" add || return 1
        pending_steps=2
    fi
    check_native_route "$1" || return 1
    if [ "$cmd" != PROBE ]; then
        native_hook "$1" -I "$2" "$3" || return 1
        pending_steps=3
        # No application OUTPUT hook is live yet. Exercise a marked local
        # exchange, original destination and a round trip through the app.
        : > "$stage/check" && wait_relay 70 '^READY$' && relay_alive "$pending_pid" || return 1
    fi
}
prepare_marked() {
    new_chain "$1" mangle "$3" && exclusions "$1" mangle "$3" || return 1
    if prepare_native "$1" "$2" "$4"; then
        path_mark=$NMARK
    else
        rollback_native
        path_mark=$MARK
    fi
    remove_helper
    if [ -z "$pending_family" ] && [ "$tun_ready" != 1 ]; then return 1; fi
    if ! target_rule "$1" -t mangle -A "$3" -p "$2" -j MARK --set-xmark "$path_mark"; then
        rollback_native
        return 1
    fi
    if [ "$2" = tcp ]; then
        # A missing TCP flag matcher must never disable a working data path.
        ipt "$1" -t mangle -A "$3" -p tcp --syn -m mark --mark "$path_mark" -j RETURN || true
    fi
    if ! remember_chain "$1" mangle "$3"; then
        rollback_native
        return 1
    fi
    path=tun
    if [ -n "$pending_family" ]; then
        case "$1:$2" in
            4:tcp) native4=$pending_pid ;;
            6:tcp) native6=$pending_pid ;;
            4:udp) udp_native4=$pending_pid ;;
            6:udp) udp_native6=$pending_pid ;;
        esac
        pending_family=
        pending_pid=
        pending_steps=0
        path=tproxy
    fi
    if [ "$2" = tcp ]; then tcp=$path; else udp=$path; fi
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
prepare_family() {
    tcp=direct
    udp=direct
    if prepare_redirect "$1" "$2"; then
        tcp=redirect
    elif [ "$tun_ready" = 1 ] || [ -n "$relay_socket" ]; then
        prepare_marked "$1" tcp "$TCP_CHAIN" "$NATIVE_CHAIN"
    fi
    if [ "$tun_ready" = 1 ] || [ -n "$relay_socket" ]; then
        prepare_marked "$1" udp "$UDP_CHAIN" "$UDP_NATIVE_CHAIN"
    fi
    if [ "$tcp" = tun ] || [ "$udp" = tun ]; then
        if ! prepare_route "$1"; then
            if [ "$tcp" = tun ]; then tcp=direct; fi
            if [ "$udp" = tun ]; then udp=direct; fi
        fi
    fi
    if [ "$1" = 4 ]; then tcp4=$tcp; udp4=$udp; else tcp6=$tcp; udp6=$udp; fi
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
    if [ "$5" = 1 ] && [ -n "$tun" ] && ip link set dev "$tun" mtu 1500 up; then tun_ready=1; fi
    # SETUP may start before PROBE finishes. Keep every temporary resource
    # separate, never link OUTPUT or PREROUTING during a probe.
    if [ "$cmd" = PROBE ]; then
        ingress=${tun:-lo}
        CHAIN=${CHAIN}_PROBE
        PROXY_CHAIN=${PROXY_CHAIN}_PROBE
        TCP_CHAIN=${TCP_CHAIN}_PROBE
        UDP_CHAIN=${UDP_CHAIN}_PROBE
        NATIVE_CHAIN=${NATIVE_CHAIN}_PROBE
        UDP_NATIVE_CHAIN=${UDP_NATIVE_CHAIN}_PROBE
        MARK=0x3000000/$MASK
        NMARK=0x10000000/$MASK
        NPREF=9972
        NTABLE=45945
        PREF=9970
        TABLE=45941
    else
        ingress=lo
        NMARK=$LIVE_NATIVE
        NPREF=$LIVE_NPREF
        NTABLE=$LIVE_NTABLE
        MARK=$LIVE_MARK
        PREF=$LIVE_PREF
        TABLE=$LIVE_TABLE
    fi
    prepare_family 4 "$3"
    prepare_family 6 "$4"
    if [ "$cmd" = PROBE ]; then
        cleanup
        phase=done
    else
        phase=prepared
    fi
    echo "OK $tcp4 $tcp6 $udp4 $udp6"
}
enable_family() {
    case "$2" in
        redirect) hook "$1" nat tcp "$CHAIN" || return 1 ;;
        tun|tproxy) hook "$1" mangle tcp "$TCP_CHAIN" || return 1 ;;
    esac
    if [ "$3" != direct ]; then hook "$1" mangle udp "$UDP_CHAIN" || return 1; fi
    return 0
}
check_family() {
    case "$2" in
        redirect)
            check_chain "$1" nat tcp "$CHAIN" "$4" || return 1
            if [ "$1" = 4 ] && [ "$proxy4_ready" = 1 ]; then
                chain=$(ipt 4 -t nat -S "$PROXY_CHAIN") && [ "$chain" = "$proxy4_rules" ] || return 1
            elif [ "$1" = 6 ] && [ "$proxy6_ready" = 1 ]; then
                chain=$(ipt 6 -t nat -S "$PROXY_CHAIN") && [ "$chain" = "$proxy6_rules" ] || return 1
            fi
            ;;
        tun|tproxy) check_chain "$1" mangle tcp "$TCP_CHAIN" "$4" || return 1 ;;
    esac
    if [ "$3" != direct ]; then check_chain "$1" mangle udp "$UDP_CHAIN" "$5" || return 1; fi
    if [ "$2" = tproxy ]; then
        if [ "$1" = 4 ]; then pid=$native4; expected=$native4_rules; else pid=$native6; expected=$native6_rules; fi
        relay_alive "$pid" && native_hook "$1" -C tcp "$NATIVE_CHAIN" &&
            chain=$(ipt "$1" -t mangle -S "$NATIVE_CHAIN") && [ "$chain" = "$expected" ] || return 1
    fi
    if [ "$3" = tproxy ]; then
        if [ "$1" = 4 ]; then pid=$udp_native4; expected=$udp_native4_rules; else pid=$udp_native6; expected=$udp_native6_rules; fi
        relay_alive "$pid" && native_hook "$1" -C udp "$UDP_NATIVE_CHAIN" &&
            chain=$(ipt "$1" -t mangle -S "$UDP_NATIVE_CHAIN") && [ "$chain" = "$expected" ] || return 1
    fi
    if [ "$2" = tproxy ] || [ "$3" = tproxy ]; then check_native_route "$1" || return 1; fi
    if [ "$2" = tun ] || [ "$3" = tun ]; then check_route "$1" || return 1; fi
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
    [ "$phase" = active ] &&
        check_family 4 "$tcp4" "$udp4" "$tcp4_rules" "$udp4_rules" &&
        check_family 6 "$tcp6" "$udp6" "$tcp6_rules" "$udp6_rules"
}
commit_rules() {
    if [ "$phase" != prepared ] || [ "$tcp4:$tcp6:$udp4:$udp6" = direct:direct:direct:direct ]; then
        echo "ERR 无可用的 Root 转发路径"
        return 1
    fi
    phase=active
    if enable_family 4 "$tcp4" "$udp4" && enable_family 6 "$tcp6" "$udp6" && healthy; then
        echo OK
    else
        cleanup
        phase=done
        echo "ERR 转发规则未生效，请重新检测"
    fi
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
