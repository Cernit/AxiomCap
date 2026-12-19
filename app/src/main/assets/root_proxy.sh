# One shell per Root session. The app keeps stdin open until STOP or process exit.
PATH=/system/bin:/system/xbin:/product/bin:/vendor/bin:/sbin
export PATH
umask 077
set +e
if [ "$(id -u 2>/dev/null)" != 0 ]; then
    echo "ERR 需要 Root 权限"
    exit 1
fi
if ! command -v iptables >/dev/null 2>&1; then
    echo "ERR 系统缺少 iptables"
    exit 1
fi
CHAIN=AXIOMCAP_OUT
UDP_CHAIN=AXIOMCAP_UDP
MARK=0xaca00000/0xffe00000
PREF=9971
TABLE=45942
tun=
stage=
active=0
tcp6=0
udp4=0
udp6=0

# Keep the helper in a Root-only directory for the duration of the handoff.
# It creates a non-persistent interface, sends its fd to the app and exits.
make_tun() {
    [ "$(stat -c %u /data/local)" = 0 ] || return 1
    case "$3" in arm64-v8a|x86_64) ;; *) return 1 ;; esac
    stage=$(mktemp -d /data/local/axiomcap.XXXXXXXX) || return 1
    unzip -p "$2" "assets/root-tun/$3" > "$stage/tun" || return 1
    sum=$(sha256sum "$stage/tun") || return 1
    [ "${sum%% *}" = "$6" ] || return 1
    chmod 700 "$stage/tun" && "$stage/tun" "$1" "$4" "$5"
}
remove_helper() {
    if [ -n "$stage" ]; then
        rm -f "$stage/tun"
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
# Never flush a system chain or a routing table. Remove only our exact hooks.
remove_chain() {
    while ipt "$1" -t "$2" -D OUTPUT -p "$3" -j "$4"; do :; done
    ipt "$1" -t "$2" -F "$4"
    ipt "$1" -t "$2" -X "$4"
}
policy() {
    ip "-$1" rule "$2" pref "$PREF" iif lo fwmark "$MARK" lookup "$TABLE"
}
remove_udp() {
    # An identical policy without our chain can belong to another program.
    # Remember successful installs even if the chain is later removed.
    if [ "$1" = 4 ]; then installed=$udp4; else installed=$udp6; fi
    if [ "$installed" = 1 ] || ipt "$1" -t mangle -S "$UDP_CHAIN" >/dev/null; then
        remove_chain "$1" mangle udp "$UDP_CHAIN"
        policy "$1" del
        if [ -n "$tun" ]; then ip "-$1" route del default dev "$tun" table "$TABLE"; fi
    fi
}
cleanup() {
    if [ "$active" = 1 ]; then
        for family in 4 6; do
            remove_udp "$family"
            remove_chain "$family" nat tcp "$CHAIN"
        done
    fi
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
    ipt "$1" -t "$2" -A "$3" -o lo -j RETURN || return 1
    if [ "$1" = 4 ]; then
        skip="0.0.0.0/8 127.0.0.0/8 224.0.0.0/4 240.0.0.0/4"
    else
        skip="::/128 ::1/128 fe80::/10 ff00::/8"
    fi
    for addr in $skip; do
        ipt "$1" -t "$2" -A "$3" -d "$addr" -j RETURN || return 1
    done
    if [ "$2" = mangle ]; then
        # Leave Android's network ID and permission bits intact. Do not
        # replace high marks from other routing software.
        ipt "$1" -t mangle -A "$3" -m mark ! --mark 0/0xffe20000 -j RETURN || return 1
    else
        ipt "$1" -t nat -A "$3" -m mark --mark 0x20000/0x20000 -j RETURN || true
    fi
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
    case "$1:$2" in
        4:nat) tcp4_rules=$chain ;;
        6:nat) tcp6_rules=$chain ;;
        4:mangle) udp4_rules=$chain ;;
        6:mangle) udp6_rules=$chain ;;
    esac
}
check_chain() {
    ipt "$1" -t "$2" -C OUTPUT -p "$3" -j "$4" &&
        chain=$(ipt "$1" -t "$2" -S "$4") && [ "$chain" = "$5" ]
}
install_tcp() {
    ipt "$1" -t nat -N "$CHAIN" &&
        exclusions "$1" nat "$CHAIN" &&
        target_rule "$1" -t nat -A "$CHAIN" -p tcp -j REDIRECT --to-ports "$2" &&
        remember_chain "$1" nat "$CHAIN" &&
        ipt "$1" -t nat -I OUTPUT 1 -p tcp -j "$CHAIN"
}
install_udp() {
    # A pre-existing table or priority belongs to someone else.
    rules=$(ip "-$1" rule show) || return 1
    if echo "$rules" | grep -Eq "^$PREF:|lookup $TABLE( |$)|fwmark $MARK"; then return 1; fi
    [ -z "$(ip "-$1" route show table "$TABLE")" ] || return 1
    ipt "$1" -t mangle -N "$UDP_CHAIN" &&
        exclusions "$1" mangle "$UDP_CHAIN" &&
        target_rule "$1" -t mangle -A "$UDP_CHAIN" -p udp -j MARK --set-xmark "$MARK" &&
        remember_chain "$1" mangle "$UDP_CHAIN" &&
        ip "-$1" route add default dev "$tun" table "$TABLE" &&
        policy "$1" add &&
        ipt "$1" -t mangle -I OUTPUT 1 -p udp -j "$UDP_CHAIN"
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
setup_rules() {
    my_uid=$1
    if ! parse_selection "$2"; then echo "ERR 无效的应用范围"; return 1; fi
    active=1
    cleanup
    if ! install_tcp 4 "$3"; then
        echo "ERR 无法配置 IPv4 透明代理，请检查 iptables、owner 匹配和 REDIRECT 支持"
        return 1
    fi
    if [ "$4" -gt 0 ] && command -v ip6tables >/dev/null; then
        if install_tcp 6 "$4"; then tcp6=1; else remove_chain 6 nat tcp "$CHAIN"; fi
    fi
    if [ "$5" = 1 ] && [ -n "$tun" ] && ip link set dev "$tun" mtu 1500 up; then
        if install_udp 4 && check_udp 4; then udp4=1; else remove_udp 4; fi
        if install_udp 6 && check_udp 6; then udp6=1; else remove_udp 6; fi
        if [ "$udp4$udp6" = 00 ]; then ip link set dev "$tun" down; fi
    fi
    echo "OK $tcp6 $udp4 $udp6"
}
check_udp() {
    if [ "$1" = 4 ]; then expected=$udp4_rules; else expected=$udp6_rules; fi
    check_chain "$1" mangle udp "$UDP_CHAIN" "$expected" &&
        ip "-$1" rule show | grep "^$PREF:" | grep -F "fwmark $MARK" | grep -q "lookup $TABLE" &&
        ip "-$1" route show table "$TABLE" | grep -v linkdown | grep -Eq "^default dev $tun( |$)"
}
healthy() {
    check_chain 4 nat tcp "$CHAIN" "$tcp4_rules" || return 1
    if [ "$tcp6" = 1 ]; then check_chain 6 nat tcp "$CHAIN" "$tcp6_rules" || return 1; fi
    if [ "$udp4" = 1 ]; then check_udp 4 || return 1; fi
    if [ "$udp6" = 1 ]; then check_udp 6 || return 1; fi
    return 0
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
while read -r cmd a1 a2 a3 a4 a5 a6; do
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
        SETUP)
            setup_rules "$a1" "$a2" "$a3" "$a4" "$a5" 2>/dev/null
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
            if healthy >/dev/null 2>&1; then echo PONG; else echo "ERR 透明代理规则已失效"; fi
            ;;
        STOP)
            cleanup >/dev/null 2>&1
            trap - EXIT INT TERM HUP PIPE
            echo OK
            exit 0
            ;;
    esac
done
