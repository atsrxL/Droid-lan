#!/usr/bin/env bash
# Real WG, VXLAN, DHCP and production session in two private Linux network namespaces.
# Run as root after ./build.sh. Both router and client vanish on exit.
set -euo pipefail
cd "$(dirname "$0")/.."
export BASE=$PWD
if [ "${1:-}" = --android ];then
    SDK_PLATFORM=${ANDROID_TEST_PLATFORM:-"$ANDROID_HOME/platforms/android-36/android.jar"}
    work=${ANDROID_TEST_WORK:-"$PWD/build/android-tests"}
    export LIVE_CLASSES="$work/testclasses:$PWD/build/classes:$PWD/build/tools/zxing-core.jar:$work/jars/*:$SDK_PLATFORM"
else
    unset LIVE_CLASSES
fi
export launch=start
export suite=${1:-basic}
if [ "${1:-}" = --hotspot ];then export launch=start-bridge;fi
export BIN=$BASE/build/native-linux
mkdir -p "$BIN"
cc -std=c11 -O2 -Wall -Wextra -Werror native/vxlan.c -o "$BIN/libvxlan.so"
(cd native/route && CGO_ENABLED=0 go build -o "$BIN/libdroute.so" .)
(cd "$BIN" && tar xf ../tools/wireguard-tools-1.0.20210914.tar.xz &&
 make -s -C wireguard-tools-1.0.20210914/src -j4 wg && cp wireguard-tools-1.0.20210914/src/wg libwg.so)
unshare -mn --propagation private bash -eu <<'ISOLATED'
test "$(readlink /proc/$$/ns/mnt)" != "$(readlink /proc/1/ns/mnt)"
test "$(readlink /proc/$$/ns/net)" != "$(readlink /proc/1/ns/net)"
# Supply the real test interfaces' counters to the Android service.
mount -t sysfs -o ro,nosuid,nodev,noexec sysfs /sys
umask 077
D=$(mktemp -d "$BASE/build/end2end.XXXXXXXX")
cd "$D"
trap 'if [ -n "${client:-}" ];then kill "$client" 2>/dev/null || :; fi; if [ -n "${dns:-}" ];then kill "$dns" 2>/dev/null || :;fi; if [ -n "${dhcp:-}" ];then kill "$dhcp" 2>/dev/null || :;fi; if [ -n "${gw:-}" ];then kill "$gw" 2>/dev/null || :;fi; cd "$BASE";rm -rf "$D"' EXIT
wg=$BIN/libwg.so
unshare -n sleep 200 &
gw=$!
for i in $(seq 1 80);do
  if [ "$(readlink /proc/$$/ns/net)" != "$(readlink /proc/$gw/ns/net)" ];then break;fi
  sleep .02
done
test "$(readlink /proc/$$/ns/net)" != "$(readlink /proc/$gw/ns/net)"
router(){ nsenter -t "$gw" -n "$@"; }
ip link set lo up
router ip link set lo up
ip link add wan0 type veth peer name wan1
ip link set wan1 netns "$gw"
ip addr add 198.51.100.2/24 dev wan0
ip link set wan0 up
router ip addr add 198.51.100.1/24 dev wan1
router ip link set wan1 up
ip route add default via 198.51.100.1
"$wg" genkey > home.key
"$wg" genkey > client.key
router ip link add rwg type wireguard
router "$wg" set rwg listen-port 12121 private-key home.key peer "$("$wg" pubkey < client.key)" allowed-ips 10.20.20.210/32
router ip addr add 10.20.20.1/24 dev rwg
router ip link set rwg mtu 1420 up
router ip link add rvx type vxlan id 210 local 10.20.20.1 remote 10.20.20.210 dstport 4789
router ip link set rvx mtu 1500 up
router ip addr add 192.168.125.1/24 dev rvx
router ip addr add 93.184.216.34/32 dev lo
router ip addr add 172.19.5.6/32 dev lo
router ip addr add 198.18.0.2/32 dev lo
router ip addr add 198.18.0.3/32 dev lo
router ip addr add 192.168.125.2/24 dev rvx
router ip addr add 10.55.0.10/32 dev lo
router ip addr add 192.0.2.53/32 dev lo
router ip -6 addr add 2001:db8:1::53/64 dev wan1 nodad
router ip -6 addr add fe80::53/64 dev wan1 nodad
ip -6 addr add 2001:db8:1::2/64 dev wan0 nodad
ip -6 addr add fe80::2/64 dev wan0 nodad
ip -6 addr add fd28:ac::2/64 dev wan0 nodad
ip -6 route add default via fe80::53 dev wan0
nsenter -t "$gw" -n python3 "$BASE/tests/dns_fixture.py" tunnel &
dns=$!
for i in $(seq 1 50);do if [ -s dns.ready ];then break;fi;sleep .05;done
test -s dns.ready
client_dns(){ setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - "$@" < "$BASE/tests/dns_fixture.py"; }
root_dns(){ python3 - "$@" < "$BASE/tests/dns_fixture.py"; }
both_dns(){
    root_dns "$@"
    client_dns "$@"
}
probe(){ both_dns probe "$@"; }
leaseSeconds=120
if [ "$suite" = --short-lease ] || [ "$suite" = --local-lease ];then leaseSeconds=45;fi
cat > dhcp.conf <<EOF
start 192.168.125.50
end 192.168.125.60
max_leases 11
interface rvx
lease_file $D/leases
pidfile $D/dhcp.pid
opt subnet 255.255.255.0
opt router 192.168.125.1
opt dns 198.18.0.2
opt lease $leaseSeconds
EOF
touch leases
nsenter -t "$gw" -n busybox udhcpd -f -a 20 dhcp.conf > dhcp.log 2>&1 &
dhcp=$!
# Substitute Linux paths only. Keep the supervisor, the pipe protocol and the hook unchanged.
python3 - "$BASE" "$D" <<'PY'
from pathlib import Path
import sys
assets=Path(sys.argv[1])/"app/src/main/assets"
session=(assets/"session.sh").read_text().replace("__HOOK__",(assets/"lease.sh").read_text().strip())
session=session.replace("/system/bin/sh","/bin/sh").replace("/system/bin:/system/xbin",sys.argv[2]+"/bin:/usr/sbin:/usr/bin:/sbin:/bin")
session=session.replace("/data/adb/ksu/bin/busybox","/usr/bin/busybox").replace("/data/adb/droidlan.",sys.argv[2]+"/session.")
Path("session").write_text(session)
PY
mkdir bin
REAL_IPTABLES=$(command -v iptables)
export REAL_IP=$(command -v ip)
cat >bin/ip <<'SH'
#!/bin/sh
set -eu
if [ -f "$TEST_DIR/deny_rule" ] && [ "${1:-} ${2:-} ${3:-} ${4:-} ${5:-}" = "-4 rule add pref 8844" ];then exit 1;fi
"$REAL_IP" "$@"
if [ -f "$TEST_DIR/pause_guard" ] && [ "${1:-} ${2:-} ${3:-} ${4:-} ${5:-}" = "-6 rule add pref 8845" ];then
    mv "$TEST_DIR/pause_guard" "$TEST_DIR/in_guard"
    sleep 1
fi
SH
chmod 700 bin/ip
export REAL_IPTABLES TEST_DIR=$D
cat > bin/iptables <<'SH'
#!/bin/sh
set -eu
case " $* " in
    *" -t nat "*)
        case " $* " in
            *" -D "*)
                if [ -f "$TEST_DIR/deny_dns_cleanup" ]; then exit 1; fi
                if [ ! -f "$TEST_DIR/contended" ]; then
                    touch "$TEST_DIR/contended"
                    exit 4
                fi ;;
        esac ;;
esac
"$REAL_IPTABLES" "$@"
case " $* " in
    *" -I "*" -j REDIRECT "*|*" -A "*" -j REDIRECT "*)
        if [ -f "$TEST_DIR/pause_nat" ]; then
            touch "$TEST_DIR/installed"
            sleep 1
        fi ;;
esac
SH
chmod 700 bin/iptables
mkfifo pipe

mac=02:16:44:56:67:88
vxargs="210 4789 1360 $mac"
payload(){
    echo "$BIN"
    echo "$1"
    if [ "$1" = start-bridge-local ];then echo 2:1;fi
    base="10.20.20.210 10.20.20.1 198.51.100.1 12121 $("$wg" pubkey <home.key)"
    if [ "$1" = start-wg ]; then
        echo "$base 10.20.20.0/24${ranges:+ $ranges}"
    else
        echo "$base $vxargs 10.20.20.0/24"
    fi
    cat client.key
}
begin(){
    : >output
    sh session <pipe >output 2>&1 &
    client=$!
    exec 8>pipe
    payload "$1" >&8
}
await_line(){
    local pattern=$1 count=${2:-1}
    for i in $(seq 1 300); do
        if [ "$(grep -cE "$pattern" output)" -ge "$count" ]; then return; fi
        kill -0 "$client" 2>/dev/null || break
        sleep .05
    done
    tail -24 output; tail -6 dhcp.log
    echo "Missing: $pattern ($count)" >&2
    exit 1
}
await_file(){
    for i in $(seq 1 240);do [ -f "$1" ] && return 0; sleep .05;done
    tail -24 output; exit 1
}
pause_helper(){
    helper=
    for child in $(cat "/proc/$client/task/$client/children");do
        if [ "$(readlink "/proc/$child/cwd")" = "$PWD/$dir" ] && grep -aq -- '--hotspot' "/proc/$child/cmdline";then helper=$child;fi
    done
    test -n "$helper"
    kill -STOP "$helper"
}
no_tap(){
    for name in dlvx0 dltap0 dlap0;do test ! -e "/sys/class/net/$name";done
    if ip -4 rule show | grep -Eq '^884[0234]:|lookup 4198[1235]';then exit 1;fi
    if ip -6 rule show | grep -Eq '^8838:|^884[015]:|lookup 4198[56]';then exit 1;fi
    test -z "$(ip -6 route show table 41986 2>/dev/null || :)"
    test -z "$(ip -4 route show table 41981 2>/dev/null || :)"
    if iptables -t nat -S | grep -q REDIRECT;then exit 1;fi
    if iptables -S | grep -q DLAN4_ || ip6tables -S | grep -q DLAN6_;then exit 1;fi
    if ip -4 rule show |grep -q fwmark || ip -6 rule show |grep -q fwmark;then exit 1;fi
    ip route get 172.21.5.6 |grep -q 'dev wan0'
    ip -6 route get 2001:db8:1::53 |grep -q 'dev wan0'
}
wg_only(){
    test "$idx" = "$(cat /sys/class/net/dlwg0/ifindex)"
    ip route get 10.20.20.1 |grep -q 'dev dlwg0'
    ip route get 10.20.20.99 |grep -q 'dev wan0'
    ip route get 198.51.100.1 |grep -q 'dev wan0'
    if [ -n "${ranges:-}" ]; then
        for dst in 172.19.5.6 10.55.0.10;do
            ip -4 route get "$dst" uid 10080 |grep -q 'dev dlwg0'
            busybox ping -q -c 1 -W 2 "$dst" >/dev/null
        done
        ip route get 10.55.0.11 |grep -q 'dev wan0'
        "$wg" show dlwg0 allowed-ips |grep -q '172.19.0.0/16'
    else
        ip route get 172.19.5.6 |grep -q 'dev wan0'
    fi
    busybox ping -q -c 1 -W 2 10.20.20.1 >/dev/null
    no_tap
}
finish(){
    exec 8>&-
    await_line '^CLOSED$'
    wait "$client" || :
    unset client
    if grep -q '^CLEANUP_ERROR' output;then tail -24 output;exit 1;fi
    test ! -e /sys/class/net/dlwg0
    if ip -4 rule show |grep -Eq '^8846:|lookup 41980';then exit 1;fi
    test -z "$(ip -4 route show table 41980 2>/dev/null || :)"
    ip route get 172.19.5.6 |grep -q 'dev wan0'
    no_tap
}
check_online(){
    await_line '^LEASE 192\.168\.125\.[0-9]+/24 192\.168\.125\.0/24 192\.168\.125\.1 198\.18\.0\.2 255\.255\.255\.0$' "${1:-1}"
    test "$(grep -cx WG_READY output)" = 1
    test "$(grep -n -m1 '^WG_READY' output |cut -d: -f1)" -lt "$(grep -n -m1 '^LEASE' output|cut -d: -f1)"
    test "$idx" = "$(cat /sys/class/net/dlwg0/ifindex)"
    grep -qx 'IPV6 limited' output
    test "$("$wg" show dlwg0 allowed-ips |cut -f2)" = 10.20.20.1/32
    if ip -4 rule show |grep -q '^8846:'; then exit 1;fi
    ip route get 198.51.100.1 |grep -q 'dev wan0'
    ip route get 127.0.0.1 |grep -q 'dev lo'
    ip route get 10.20.20.1 |grep -q 'dev dlwg0'
    for dst in 192.168.125.1 172.19.5.6 10.55.0.10 93.184.216.34 198.18.0.2; do
        ip -4 route get "$dst" | grep -q 'dev dltap0'
        busybox ping -q -c 1 -W 2 "$dst" >/dev/null
    done
    for dst in 192.168.22.10 10.20.20.99 198.18.1.58; do
        ip -4 route get "$dst" uid 10080 |grep -q 'via 192.168.125.1 dev dltap0'
    done
    for dst in 2001:db8:1::53 64:ff9b::101:101 64:ff9b:1::1; do
        if ip -6 route get "$dst" uid 10080 2>/dev/null;then exit 1;fi
        if ip -6 route get "$dst" oif wan0 uid 10080 2>/dev/null;then exit 1;fi
    done
    ip -6 route get fd28:ac::1 uid 10080 |grep -q 'dev wan0'
}
if [ "$suite" = --routes ];then
    source "$BASE/tests/routes.sh"
    exit 0
fi
if [ "$suite" = --short-lease ] || [ "$suite" = --local-lease ];then
    if [ "$suite" = --local-lease ];then
        # Simulate only the radio backend here. tests/hotspot.sh --local
        # exercises the actual owner, station and filter checks with veth.
        sed -i 's/--hotspot-local /--hotspot /' session
        begin start-bridge-local
    else
        begin start
    fi
    await_line '^WG_READY$'
    idx=$(cat /sys/class/net/dlwg0/ifindex)
    check_online
    tap=$(cat /sys/class/net/dltap0/ifindex)
    dir=$(dirname "$(echo session.*/hook)")
    grep -q 'lease time 45' "$dir/dhcp-log" || { tail "$dir/dhcp-log"; exit 1; }
    # Lose the unicast renew and subsequent broadcasts, leaving WG alive.
    router iptables -I INPUT -i rwg -p udp --dport 4789 -j DROP
    for i in $(seq 1 50); do
        if grep -qx DHCP_RETRY output || ! kill -0 "$client" 2>/dev/null; then break;fi
        sleep 1
    done
    await_line '^DHCP_RETRY$'
    if [ "$suite" = --local-lease ];then
        test -e "$dir/hotspot-quiet" && test -e "$dir/hotspot-hold" || exit 1
        test ! -e "$dir/hotspot-on"
        test -e /sys/class/net/dlvx0
    fi
    test ! -f "$dir/lease"
    test -z "$(ip -4 -o addr show dev dltap0)"
    if ip route get 93.184.216.34 uid 10080 2>/dev/null;then exit 1;fi
    ip route get 198.51.100.1 |grep -q 'dev wan0'
    probe pending.test SERVFAIL
    if [ "$suite" = --local-lease ];then
        # Restore upstream during the second DISCOVER batch. The default
        # BusyBox delay used to leave us waiting until about second 45.
        sleep 29
        restored_at=$(date +%s)
    fi
    router iptables -D INPUT -i rwg -p udp --dport 4789 -j DROP
    await_line '^RENEW '
    if [ "$suite" = --local-lease ];then
        elapsed=$(($(date +%s)-restored_at))
        echo "Dedicated upstream restored after 29s, renewed in ${elapsed}s"
        test "$elapsed" -lt 10
    fi
    check_online
    test "$tap" = "$(cat /sys/class/net/dltap0/ifindex)"
    probe restored.test 93.184.216.34
    if grep -Eq '^(LINK_LOST|ERROR|CLOSED)' output;then exit 1;fi
    echo '45s DHCP lease loss and recovery on the same WG and TAP OK'
    if [ "$suite" = --local-lease ];then
        for cycle in 2 3;do
            test -e "$dir/hotspot-on"
            test ! -e "$dir/hotspot-quiet"
            if [ "$cycle" = 2 ];then
                # Delay the pause acknowledgment past the previous 1s limit.
                pause_helper
            fi
            sh "$dir/hook" nak
            sh "$dir/hook" deconfig
            if [ "$cycle" = 2 ];then
                await_file "$dir/hotspot-hold"
                sleep 1.3
                test "$(grep -cx DHCP_RETRY output)" = 1
                kill -CONT "$helper"
            fi
            await_line '^DHCP_RETRY$' "$cycle"
            test -e "$dir/hotspot-quiet"
            test ! -e "$dir/hotspot-on"
            ip=192.168.125.75 router=192.168.125.1 subnet=255.255.255.0 dns=198.18.0.2 sh "$dir/hook" bound
            await_line '^RENEW ' "$cycle"
            test -e "$dir/hotspot-on"
            test ! -e "$dir/hotspot-hold"
            test "$tap" = "$(cat /sys/class/net/dltap0/ifindex)"
        done
        if grep -Eq '^(HOTSPOT_LOST|LINK_LOST|ERROR|CLOSED)' output;then exit 1;fi
        echo 'Dedicated bridge repeated DHCP recovery OK'
        # Simulate a populated guard journal, as in the shared bridge test.
        echo '{}' > "$dir/hotspot-guard"
        router iptables -I INPUT -i rwg -p udp --dport 4789 -j DROP
        sh "$dir/hook" nak
        await_line '^DHCP_RETRY$' 4
        for i in $(seq 1 64);do grep -qx HOTSPOT_LOST output && break; sleep 1;done
        await_line '^ERROR DHCP .*超时'
        await_line '^HOTSPOT_LOST$'
        test -e "$dir/hotspot-quiet"
        test ! -e "$dir/hotspot-on"
        echo STOP >&8
        finish
        echo 'Dedicated bridge timeout stays isolated until STOP and cleans up OK'
        exit 0
    fi
    router iptables -I INPUT -i rwg -p udp --dport 4789 -j DROP
    sh "$dir/hook" nak
    await_line '^DHCP_RETRY$' 2
    for i in $(seq 1 27);do grep -qx LINK_LOST output && break; sleep 1;done
    await_line '^LINK_LOST$'
    await_line '^ERROR DHCP .*超时'
    finish
    echo 'DHCP timeout falls back to full retry and leaves no stale route OK'
    exit 0
fi
if [ "$suite" != --android ];then
if [ "$launch" = start-bridge ];then
    # Real session protocol and helper. The fixture has no matching Android owner.

    sh session <pipe > output 2>&1 &
    client=$!
    exec 8>pipe
    {
        echo "$BIN"
        echo start-bridge-local
        echo 2:1
        echo "10.20.20.210 10.20.20.1 198.51.100.1 12121 $("$wg" pubkey <home.key) 210 4789 1360 02:16:44:56:67:88 10.20.20.0/24"
        cat client.key
    } >&8
    for i in $(seq 1 100);do grep -q '^CLOSED' output && break;sleep .1;done
    exec 8>&-
    wait "$client" || :
    unset client
    grep -q '^ERROR .*Root 专用热点预约' output || { tail -10 output;exit 1; }
    grep -q '^CLOSED' output
    ! grep -qE '^(LEASE|CLEANUP_ERROR|HOTSPOT )' output || exit 1
    for dev in dlwg0 dlvx0 dltap0 dlap0;do test ! -e "/sys/class/net/$dev";done
    echo 'Dedicated session rejects unmatched owner and cleans up without shared fallback OK'
fi
# The session supervisor may disappear during package replacement. Never
# reclaim another owner's link, a live supervisor, or an unmarked bridge.

start_fixture(){ payload "$launch"; }
ip link add dlwg0 type dummy
foreign=$(cat /sys/class/net/dlwg0/ifindex)
start_fixture | sh session > rejected 2>&1 && exit 1
grep -q '^ERROR .*dlwg0' rejected
grep -qx NO_SESSION rejected
test "$(cat /sys/class/net/dlwg0/ifindex)" = "$foreign"
ip link del dlwg0
ip link add dltap0 address 02:16:44:56:67:88 type bridge
start_fixture | sh session > rejected 2>&1 && exit 1
grep -q '^ERROR .*dltap0' rejected
test -d /sys/class/net/dltap0/bridge
ip link set dltap0 alias droidlan-0123456789abcdef01234567
ip link add external type dummy
ip link set external master dltap0
start_fixture | sh session > rejected 2>&1 && exit 1
grep -q '^ERROR .*dltap0' rejected
test -d /sys/class/net/dltap0/brif/external
ip link del external
sh session <pipe > crashed 2>&1 &
client=$!
exec 8>pipe
start_fixture >&8
for i in $(seq 1 120);do grep -q '^LEASE ' crashed && break;sleep .1;done
grep -q '^LOG .*旧版' crashed && grep -q '^LEASE ' crashed || { tail -10 crashed;exit 1; }
old=$(cat /sys/class/net/dlwg0/ifindex)
start_fixture | sh session > rejected 2>&1 && exit 1
grep -q '^ERROR .*仍在运行' rejected || { tail -5 rejected; exit 1; }
test "$old" = "$(cat /sys/class/net/dlwg0/ifindex)"
kill -KILL "$client"
wait "$client" 2>/dev/null || :
exec 8>&-
unset client
test -d /sys/class/net/dlwg0
sh session <pipe > recovered 2>&1 &
client=$!
exec 8>pipe
start_fixture >&8
for i in $(seq 1 140);do grep -q '^LEASE ' recovered && break; kill -0 "$client" 2>/dev/null || break;sleep .1;done
grep -q '^LOG .*中断会话' recovered && grep -q '^LEASE ' recovered || { tail -18 recovered;exit 1; }
test "$old" != "$(cat /sys/class/net/dlwg0/ifindex)"
exec 8>&-
wait "$client" || :
unset client
grep -q '^CLOSED' recovered
! grep -q '^CLEANUP_ERROR' recovered || exit 1
test ! -d /sys/class/net/dlwg0 && test ! -d /sys/class/net/dltap0
if ip -4 rule show |grep -qE 'lookup 4198[01235]';then exit 1;fi
echo 'Foreign links and live tunnel preserved, legacy bridge and killed session recovered OK'

# Full launch and post-DHCP monitoring (both phone and bridge variants).
begin "$launch"
await_line '^WG_READY$'
idx=$(cat /sys/class/net/dlwg0/ifindex)
check_online
grep -qx 'DNS6 1' output
probe nas.home.arpa 192.168.125.42
probe www.youtube.com 198.18.1.58
address=$(sed -n 's,^LEASE \([^/]*\)/.*$,\1,p' output | head -1)
for size in 1332 1340 1341 1472; do
    router busybox ping -q -W 2 -s "$size" -c 1 "$address" >/dev/null
done
echo 'Inbound IPv4 1360/1368/1369/1500 through router MTU 1500 OK'
if [ "$launch" = start-bridge ]; then
    if ip -4 rule show |grep -q '^8843:' || iptables -S |grep -E 'DLAN4_.*--uid-owner (1073|1052)';then exit 1;fi
    test "$(cat /sys/class/net/dltap0/address)" = "$mac"
    test "$(cat /sys/class/net/dltap0/mtu)" = 1360
    test "$(cat /sys/class/net/dlvx0/mtu)" = 1500
    test ! -e /sys/class/net/dlap0
    await_line '^HOTSPOT .*"State":"(blocked|waiting)"'
    await_line '^STATS [0-9]+ [0-9]+ [0-9]+ [1-9][0-9]* [1-9][0-9]*$'
    echo WG >&8
    await_line '^LOG 热点桥接需要完整隧道'
    await_line '^LAYER_REJECTED$'
    test -e /sys/class/net/dltap0
    # The simulated radio has no TC guard. Only simulate its presence to
    # assert that losing DHCP holds the quarantine until the app sends STOP.
    dir=$(dirname "$(echo session.*/hotspot-ready)")
    test -f "$dir/hotspot-ready"
    echo '{}' > "$dir/hotspot-guard"
    sh "$dir/hook" deconfig
    await_line '^HOTSPOT_LOST'
    if grep -qx DHCP_RETRY output;then exit 1;fi
    test -f "$dir/hotspot-quiet"
    test ! -e "$dir/hotspot-on"
    test ! -e /sys/class/net/dlwg0
    ! grep -q '^CLOSED' output || exit 1
    echo STOP >&8
    finish
    echo 'Bridge lease, counters and radio quarantine until STOP OK'
    # A permanently stalled helper never acknowledges isolation. The longer
    # grace period must not let the supervisor resume or expose clients.
    sed -i 's/--hotspot-local /--hotspot /' session
    begin start-bridge-local
    await_line '^LEASE '
    dir=$(dirname "$(echo session.*/hotspot-ready)")
    echo '{}' > "$dir/hotspot-guard"
    pause_helper
    sh "$dir/hook" deconfig
    await_line '^LOG 热点隔离确认超时'
    await_line '^HOTSPOT_LOST$'
    if grep -Eq '^(DHCP_RETRY|RENEW |CLOSED)' output;then exit 1;fi
    echo STOP >&8
    finish
    echo 'Unresponsive dedicated helper cannot resume an unconfirmed bridge OK'
else
    await_line '^STATS [1-9][0-9]* [1-9][0-9]* [0-9]+$'
    # A new ACK may arrive before the supervisor reads the loss marker.
    hook=$(echo session.*/hook)
    sh "$hook" deconfig
    ip=192.168.125.75 router=192.168.125.2 subnet=255.255.255.0 dns=198.18.0.3 sh "$hook" bound
    await_line '^RENEW 192\.168\.125\.75/24 .* 192\.168\.125\.2 198\.18\.0\.3 '
    ip route get 93.184.216.34 |grep -q 'via 192.168.125.2 dev dltap0.*src 192.168.125.75'
    sh "$hook" deconfig
    await_line '^DHCP_RETRY$' 2
    echo WG >&8
    await_line '^WG_ONLY$'
    wg_only
    finish
    # WG has no DHCP dependency. Missing udhcpc must only reject the upgrade.
    mv session session.real
    sed 's/"$B" --list |/echo "no-dhcp" |/' session.real >session
    begin start-wg
    await_line '^WG_READY$'
    idx=$(cat /sys/class/net/dlwg0/ifindex)
    echo "VXLAN $vxargs" >&8
    await_line '^VX_ERROR .*udhcpc'
    wg_only
    finish
    mv session.real session
    echo 'WG remains usable without udhcpc OK'
    # A real WG-only session. Upgrades reuse its peer and ifindex.
    # Include the outer endpoint in a wider network to check loop prevention.
    ranges=172.19.0.0/16,10.55.0.10/32,198.51.100.0/24
    begin start-wg
    await_line '^WG_READY$'
    idx=$(cat /sys/class/net/dlwg0/ifindex)
    wg_only
    probe physical.test 93.184.216.35
    test ! -f "$(echo session.*/lease)"
    if grep -Eq '^(LEASE |STATS )' output;then exit 1;fi
    ip -4 route add unreachable 192.0.2.55/32 table 41981 proto 198
    echo "VXLAN $vxargs" >&8
    await_line '^VX_ERROR .*41981'
    ip -4 route show table 41981 |grep -q 'unreachable 192.0.2.55'
    ip -4 route del unreachable 192.0.2.55/32 table 41981 proto 198
    wg_only
    touch deny_rule
    echo "VXLAN $vxargs" >&8
    await_line '^VX_ERROR ' 2
    rm deny_rule
    wg_only
    # Cancel a live DHCP wait on a VNI with no VTEP.
    echo "VXLAN 999 4789 1360 $mac" >&8
    await_line '^LOG VXLAN .*999'
    echo WG >&8
    await_line '^WG_ONLY$'
    wg_only
    for round in 1 2;do
        echo "VXLAN $vxargs" >&8
        check_online "$round"
        probe household.test 93.184.216.34
        if [ "$round" = 1 ];then
            ranges=172.19.0.0/16,10.55.0.10/32,192.168.22.0/24
            echo "WG $ranges" >&8
        else
            ranges=
            echo 'WG -' >&8
        fi
        await_line '^WG_ONLY$' "$((round+1))"
        if [ -n "$ranges" ];then ip route get 192.168.22.10 |grep -q 'dev dlwg0'
        else ip route get 192.168.22.10 |grep -q 'dev wan0';fi
        wg_only
        probe physical.test 93.184.216.35
    done
    echo STOP >&8
    await_line '^CLOSED$'
    finish
    echo 'WG-only, failed upgrade rollback, cancel DHCP, upgrade, downgrade, repeat and STOP OK'
    ranges=172.19.0.0/16
    begin start-wg
    await_line '^WG_READY$'
    ip link del dlwg0
    await_line ^LINK_LOST$
    await_line '^ERROR WireGuard 接口'
    finish
    echo 'WG-only monitors interface loss OK'

    # Refuse a foreign priority without changing the other owner's rule.
    ip -4 rule add pref 8846 to 203.0.113.77/32 lookup main
    begin start-wg
    await_line '^ERROR .*优先级'
    await_line '^CLOSED$'
    ip -4 rule show |grep '^8846:' |grep -q '203.0.113.77'
    ip -4 rule del pref 8846 to 203.0.113.77/32 lookup main
    finish

    # A dead root supervisor must not strand a rule or endpoint exception.
    begin start-wg
    await_line '^WG_READY$'
    ip -4 route get 172.19.5.6 |grep -q 'dev dlwg0'
    kill -KILL "$client"
    wait "$client" 2>/dev/null || :
    exec 8>&-
    unset client
    ranges=
    begin start-wg
    await_line '^RECOVERED$'
    await_line '^WG_READY$'
    ip -4 route get 172.19.5.6 |grep -q 'dev wan0'
    finish
    echo 'WG-only priority conflict and orphan route cleanup OK'
fi
fi
if [ -n "${LIVE_CLASSES:-}" ];then
    "$wg" pubkey < home.key > home.pub
    export DROIDLAN_TEST_NS="$(readlink /proc/$$/ns/net)"
    # Stand in for the Android privilege prompt. Never run arbitrary shell arguments.
    cat > bin/su <<'STUB'
#!/bin/sh
set -eu
test "$(readlink /proc/self/ns/net)" = "$DROIDLAN_TEST_NS"
test "$DROIDLAN_TEST_NS" != "$(readlink /proc/1/ns/net)"
cd "$TEST_DIR"
case "${2:-}" in
    *'droidlan.XXXXXXXX'*) exec sh session;;
    *) echo "ERROR 测试入口未识别";exit 1;;
esac
STUB
    chmod 700 bin/su
    export PATH="$D/bin:$PATH"
    test "$(command -v su)" = "$D/bin/su"
    cd "$BASE"
    timeout 75 java -Xmx700m -cp "$LIVE_CLASSES" org.junit.runner.JUnitCore net.droidlan.TunnelLiveTest
    if ip -4 rule show |grep -qE 'lookup 4198[012]';then exit 1;fi
    if ip link show |grep -qE 'dlwg0|dltap0';then exit 1;fi
    no_tap
    echo 'Android UI to real WG + VXLAN + DHCP, WG/VXLAN transitions OK'
fi
ISOLATED
