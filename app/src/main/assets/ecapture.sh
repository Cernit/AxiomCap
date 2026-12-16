# Invoked once by ManagedObserver. stdin belongs to the foreground session.
PATH=/system/bin:/system/xbin
export PATH
umask 077
[ "$(id -u)" = 0 ] || exit 1
fail() { echo STAGE; exit 1; }
# Keep the temporary executable under a root-owned parent, outside the
# shell-writable adb staging directory.
[ "$(stat -c %u /data/local)" = 0 ] || fail
src="$1"
digest="$2"
uid="$3"
port="$4"
token="$5"
ssl_version="${6:-}"
ifname="${7:-}"
case "$uid" in
    ''|*[!0-9]*) fail ;;
esac
case "$ssl_version" in
    ''|-|boringssl_a_1[3-7]) ;;
    *) fail ;;
esac
case "$ifname" in
    */*) fail ;;
esac
dir=$(mktemp -d /data/local/axiomcap.XXXXXXXX) || fail
cd "$dir" || { rmdir "$dir"; fail; }
child=
owned() {
    [ -n "$child" ] && read -r pid comm state parent rest 2>/dev/null < "/proc/$child/stat" &&
        [ "$parent" = "$$" ] && [ "$state" != Z ]
}
cleanup() {
    trap - EXIT HUP INT TERM
    if owned; then
        kill -TERM "$child"
        for n in 1 2 3 4 5 6 7 8 9 10; do
            owned || break
            sleep 0.2
        done
        if owned; then kill -KILL "$child"; fi
    fi
    if [ -n "$child" ]; then wait "$child"; fi
    rm -f console ecapture
    rmdir "$dir"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
cat "$src" > ecapture || fail
sum=$(sha256sum ecapture) || fail
if [ "${sum%% *}" != "$digest" ]; then echo DIGEST; exit 1; fi
chmod 700 ecapture && mkfifo console || fail

# The WebSocket starts listening before the probe has attached. Forward only
# a readiness marker. Discard terminal output, including any event bodies.
(
    if grep -qm 1 '^\[log_type=log .*probe started successfully\.'; then echo READY; fi
    cat > /dev/null
    echo EXIT
) < console &
set -- tls --model text --text-source pcapng --stream-listen "ws://127.0.0.1:$port/$token"
if [ "$uid" -gt 0 ]; then
    set -- "$@" --uid "$uid"
fi
if [ -n "$ssl_version" ] && [ "$ssl_version" != "-" ]; then
    set -- "$@" --ssl_version "$ssl_version"
fi
if [ -n "$ifname" ] && [ "$ifname" != "-" ] && [ -e "/sys/class/net/$ifname" ]; then
    set -- "$@" --ifname "$ifname"
fi
./ecapture "$@" < /dev/null > console 2>&1 &
child=$!
read -r stop
exit 0
