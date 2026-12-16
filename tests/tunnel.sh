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
unshare -n sleep 155 &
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
router ip addr add 192.0.2.53/32 dev lo
router ip -6 addr add 2001:db8:1::53/64 dev wan1 nodad
ip -6 addr add 2001:db8:1::2/64 dev wan0 nodad
nsenter -t "$gw" -n python3 "$BASE/tests/dns_fixture.py" tunnel &
dns=$!
for i in $(seq 1 50);do if [ -s dns.ready ];then break;fi;sleep .05;done
test -s dns.ready
probe(){ setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - probe "$@" < "$BASE/tests/dns_fixture.py"; }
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
opt lease 120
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
if [ "$scenario" = global ] && [ "$*" = "-4 rule add pref 8844 iif lo lookup 41982" ];then
    touch "$TEST_DIR/installed"
    sleep 1
fi
SH
chmod 700 bin/ip
export REAL_IPTABLES TEST_DIR=$D
cat > bin/iptables <<'SH'
#!/bin/sh
set -eu
if [ "$5" = -D ] && [ ! -f "$TEST_DIR/contended" ];then
    touch "$TEST_DIR/contended"
    exit 4 # simulate xtables lock contention on the first deletion
fi
if [ "$5" = -I ] && [ "$8" = tcp ] && [ -f "$TEST_DIR/deny_tcp" ];then exit 1;fi
"$REAL_IPTABLES" "$@"
if [ "$5" = -I ] && [ "$8" = udp ] && [ "$scenario" = cancel ];then
    touch "$TEST_DIR/installed"
    sleep 1 # let the pipe watcher signal the shell before iptables returns
fi
SH
chmod 700 bin/iptables
mkfifo pipe
export scenario
if [ "$launch" = start-bridge ];then
    # Real session protocol and helper. The fixture has no matching Android owner.
    scenario=expired-owner
    sh session <pipe > output 2>&1 &
    client=$!
    exec 8>pipe
    {
        echo "$BIN"
        echo start-bridge-local
        echo 2:1
        echo "10.20.20.210 10.20.20.1 198.51.100.1 12121 $("$wg" pubkey <home.key) 210 4789 1360 02:16:44:56:67:88 home 1 1 1 1 1 10.20.20.0/24 192.0.2.53 wan0 follow -"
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
scenario=recovery
start_fixture(){
    echo "$BIN"
    echo "$launch"
    echo "10.20.20.210 10.20.20.1 198.51.100.1 12121 $("$wg" pubkey <home.key) 210 4789 1360 02:16:44:56:67:88 home 1 1 1 1 1 10.20.20.0/24 192.0.2.53 wan0 follow -"
    cat client.key
}
ip link add dlwg0 type dummy
foreign=$(cat /sys/class/net/dlwg0/ifindex)
start_fixture | sh session > rejected 2>&1 && exit 1
grep -q '^ERROR .*dlwg0' rejected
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
for scenario in cancel home white black global;do
    mode=$scenario
    if [ "$scenario" = cancel ];then
        mode=black
        # Force the legacy NAT path and verify another owner's route is left alone.
        ip -4 route add unreachable 192.0.2.1/32 table 41985 proto 198
    fi
    rm -f installed contended
    sh session <pipe > output 2>&1 &
    client=$!
    exec 8>pipe
    {
        echo "$BIN"
        echo "$launch"
        echo "10.20.20.210 10.20.20.1 198.51.100.1 12121 $("$wg" pubkey <home.key) 210 4789 1360 02:16:44:56:67:88 $mode 1 1 1 1 1 10.20.20.0/24 192.0.2.53 wan0 follow -"
        cat client.key
        if [ "$mode" = white ] || [ "$mode" = black ];then
            for i in $(seq 1 100);do
                if grep -q '^RULES$' output;then break;fi
                sleep .05
            done
            grep -q '^RULES$' output
        fi
        if [ "$mode" = white ];then base64 -w 768 "$BASE/build/tools/chnroutes.txt";echo .;fi
        if [ "$mode" = black ];then base64 -w 768 "$BASE/build/tools/gfwlist.txt";echo .;fi
    } >&8
    if [ "$scenario" = cancel ];then
        for i in $(seq 1 300);do
            if [ -f installed ] || ! kill -0 "$client" 2>/dev/null;then break;fi
            sleep .05
        done
        test -f installed
    else
        for i in $(seq 1 300);do
           if grep -q '^LEASE ' output || ! kill -0 "$client" 2>/dev/null;then break;fi
           sleep .1
        done
        if ! grep -q '^LEASE 192.168.125.' output;then
            grep -E '^(STEP|LOG|ERROR|CLOSED|session:)' output;tail -7 dhcp.log;exit 1
        fi
        grep -qE '^LEASE 192.168.125.[0-9]+/24 192.168.125.0/24 192.168.125.1 198.18.0.2 255.255.255.0$' output || { tail -16 output;exit 1; }
        if [ "$launch" = start-bridge ];then
            test "$(cat /sys/class/net/dltap0/address)" = 02:16:44:56:67:88
            test "$(cat /sys/class/net/dltap0/mtu)" = 1360
            test "$(cat /sys/class/net/dlvx0/mtu)" = 1500
            test ! -e /sys/class/net/dlap0
            for i in $(seq 1 30);do grep -q '^HOTSPOT ' output && break;sleep .1;done
            grep -qE '^HOTSPOT .*"State":"(blocked|waiting)"' output
        fi
        grep -qx 'DNS6 1' output
        if [ "$mode" = home ];then
            address=$(sed -n 's,^LEASE \([^/]*\)/.*$,\1,p' output | head -1)
            for size in 1332 1340 1341 1472;do
                router busybox ping -q -W 2 -s "$size" -c 1 "$address" >/dev/null
            done
            echo 'Inbound IPv4 1360/1368/1369/1500 through router MTU 1500 OK'
        fi
        if [ "$mode" = global ];then probe www.baidu.com 93.184.216.34;else probe www.baidu.com 93.184.216.35;fi
        probe nas.home.arpa 192.168.125.42
        if [ "$mode" = home ];then probe www.youtube.com 93.184.216.35;else probe www.youtube.com 198.18.1.58;fi
        busybox ping -q -c 1 -W 2 192.168.125.1 >/dev/null
        busybox ping -q -c 1 -W 2 172.19.5.6 >/dev/null
        if [ "$mode" = global ] || [ "$mode" = white ];then
           ip -4 route get 93.184.216.34 | grep -q 'dev dltap0'
           busybox ping -q -c 1 -W 2 93.184.216.34 >/dev/null
        fi
        ip -4 route get 198.51.100.1 | grep -q 'dev wan0'
        # Verify the observed egress, including both encapsulation layers, on
        # the actual TAP and WireGuard devices of this tunnel.
        timeout 12 python3 - "$BIN/libdroute.so" "$mode" <<'PY'
import json, socket, subprocess, sys
mode = sys.argv[2]
observer = subprocess.Popen([sys.argv[1], '--observe'], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
expected = {
    ('192.168.125.1', 49200): 'dltap0',
    ('172.19.5.6', 49200): 'dltap0',
    ('10.20.20.1', 49200): 'dlwg0',
    ('198.51.100.1', 49200): 'wan0',
    ('93.184.216.34', 49200): 'dltap0' if mode in ('white','global') else 'wan0',
    ('10.20.20.1', 4789): 'dlwg0',
    ('198.51.100.1', 12121): 'wan0',
}
try:
    assert observer.stdout.readline() == b'READY\n'
    for dest in expected:
        if dest[1] == 49200:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.sendto(b'test',dest)
    while expected:
        data = json.loads(observer.stdout.readline())
        key = data['IP'],data['Port']
        if key in expected:
            assert data['Device']==expected.pop(key),data
            if key==('192.168.125.1',49200):
                assert data['Table']==41980 and data['Prefix']=='192.168.125.0/24',data
            if key==('172.19.5.6',49200):
                assert data['Table']==41981 and data['Gateway']=='192.168.125.1',data
    observer.stdin.close()
    assert observer.wait(timeout=3)==0
    print(mode,'actual egress for VPN, TAP and direct flows OK')
finally:
    if observer.poll() is None:
        observer.kill()
        observer.wait()
PY
        if [ "$scenario" = home ];then
            # Keep a single user session, including the very same WG and TAP devices.
            indices="$(ip -o link show |grep -E '^[0-9]+: (dlwg0|dltap0):' |cut -d: -f1-2)"
            apply_count=0
            switch_policy(){
                target=$1;expect=$2
                echo "APPLY $target $3 1 0 0 0 192.0.2.53 wan0 follow - keep" >&8
                case "$target" in
                    white|black)
                        if [ -f short ]; then echo YWJj >&8
                        elif [ "$target" = white ];then base64 -w 768 "$BASE/build/tools/chnroutes.txt" >&8
                        else base64 -w 768 "$BASE/build/tools/gfwlist.txt" >&8;fi
                        echo . >&8;;
                esac
                apply_count=$((apply_count+1))
                for i in $(seq 1 400);do
                    if [ "$(grep -cE '^(APPLIED|REJECT)' output)" -ge "$apply_count" ];then break;fi
                    if ! kill -0 "$client" 2>/dev/null;then break;fi
                    sleep .05
                done
                if ! grep -E '^(APPLIED|REJECT)' output |sed -n "${apply_count}p"|grep -q "^$expect";then
                    tail -18 output;exit 1
                fi
                test "$(grep -c '^LEASE ' output)" -eq 1
                test "$(ip -o link show |grep -E '^[0-9]+: (dlwg0|dltap0):' |cut -d: -f1-2)" = "$indices"
                test "$(ip -4 rule show|grep -c '^8844:')" = 1
                ip -4 route get 198.51.100.1 | grep -q 'dev wan0'
                ip -4 route get 10.20.20.1 | grep -q 'dev dlwg0'
                ip -4 route get 192.168.125.1 | grep -q 'dev dltap0'
                busybox ping -q -c 1 -W 2 192.168.125.1 >/dev/null
            }
            ip route add unreachable 192.0.2.55/32 table 41982 proto 198
            switch_policy global REJECT 1
            ip -4 route show table 41982 |grep -q 'unreachable 192.0.2.55'
            ip route del unreachable 192.0.2.55/32 table 41982 proto 198
            switch_policy global APPLIED 0
            ip -4 rule show |grep -q 'lookup 41982'
            timeout 8 python3 - "$BIN/libdroute.so" <<'PY'
import json, socket, subprocess, sys
p = subprocess.Popen([sys.argv[1], '--observe'], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
try:
    assert p.stdout.readline() == b'READY\n'
    with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as s:
        s.sendto(b'check live table',('93.184.216.34',49301))
    while True:
        data=json.loads(p.stdout.readline())
        if data['IP']=='93.184.216.34' and data['Port']==49301:
            assert data['Table']==41982 and data['Device']=='dltap0',data
            break
    p.stdin.close()
    assert p.wait(timeout=3)==0
    print('Traffic observer reports active alternate table OK')
finally:
    if p.poll() is None:
        p.kill()
        p.wait()
PY
            ip -4 route get 93.184.216.34 |grep -q 'dev dltap0'
            ip -4 route get 172.19.5.6 |grep -q 'dev wan0'
            ip -4 route get 224.0.0.251 |grep -q 'dev dltap0'
            ip -4 route get 239.255.255.250 |grep -q 'dev wan0'
            busybox ping -q -c 1 -W 2 93.184.216.34 >/dev/null
            # Invalid list and failed policy installation must not change the active policy.
            touch short
            switch_policy white REJECT 1
            unlink short
            touch deny_rule
            switch_policy black REJECT 1
            unlink deny_rule
            if iptables -t nat -S OUTPUT |grep -q REDIRECT;then exit 1;fi
            ip -4 route get 93.184.216.34 |grep -q 'dev dltap0'
            ip -4 route get 172.19.5.6 |grep -q 'dev wan0'
            switch_policy black APPLIED 1
            test "$(ip -4 rule show|grep -c 'lookup 41985')" = 4
            ip -4 route get 93.184.216.34 |grep -q 'dev wan0'
            ip -4 route get 172.19.5.6 |grep -q 'dev dltap0'
            switch_policy black APPLIED 0
            test "$(ip -4 rule show|grep -c 'lookup 41985')" = 4
            switch_policy white APPLIED 1
            if iptables -t nat -S OUTPUT |grep -q REDIRECT;then exit 1;fi
            ip -4 route get 93.184.216.34 |grep -q 'dev dltap0'
            ip -4 route get 114.114.114.114 |grep -q 'dev wan0'
            switch_policy home APPLIED 0
            ip -4 route get 93.184.216.34 |grep -q 'dev wan0'
            ip -4 route get 172.19.5.6 |grep -q 'dev wan0'
            # Real live lease hooks on the same TAP. Change IP, DNS and mask.
            hook=$(echo "$D"/session.*/hook)
            for bits in 24 25;do
                mask=255.255.255.0; if [ "$bits" = 25 ];then mask=255.255.255.128;fi
                ip=192.168.125.75 subnet="$mask" router=192.168.125.1 dns="198.18.0.2 192.168.125.1" sh "$hook" renew
                expected="RENEW 192.168.125.75/$bits 192.168.125.0/$bits 192.168.125.1 198.18.0.2,192.168.125.1 $mask"
                for i in $(seq 1 140);do
                    if grep -Fxq "$expected" output || ! kill -0 "$client" 2>/dev/null;then break;fi
                    sleep .05
                done
                grep -Fxq "$expected" output || { tail -24 output;exit 1; }
                test "$(ip -4 -o addr show dev dltap0 |wc -l)" = 1
                ip -4 -o addr show dev dltap0|grep -q "192.168.125.75/$bits"
                ip route get 192.168.125.1 |grep -q 'src 192.168.125.75'
                test "$(ip -4 rule show|grep -c '^8842:')" = 1
                probe nas.home.arpa 192.168.125.42
            done
            echo 'Live DHCP renewals, mask replacement and DNS lists OK'
            # Close the control pipe in the first guard6 add, before a new 8844 exists.
            touch pause_guard
            echo 'APPLY global 0 0 0 0 0 192.0.2.53 wan0 follow - keep' >&8
            for i in $(seq 1 160);do if [ -f in_guard ];then break;fi;sleep .05;done
            test -f in_guard
            echo 'Live home/global/black/white, flags, rollback on occupied table, malformed list and policy failure, unchanged WG/TAP + lease OK'
        fi
        if [ "$scenario" = global ];then
            # Signal STOP during installation of the second slot, before APPLIED.
            echo 'APPLY black 0 1 1 1 1 192.0.2.53 wan0 follow - keep' >&8
            base64 -w 768 "$BASE/build/tools/gfwlist.txt" >&8
            echo . >&8
            for i in $(seq 1 160);do if [ -f installed ];then break;fi;sleep .05;done
            test -f installed
        fi
        if [ "$launch" = start-bridge ] && [ "$scenario" = white ];then
            # A radio-less netns cannot arm the guard itself. Simulate the
            # ownership marker only and fail the live DHCP session.
            dir=$(dirname "$(echo session.*/hotspot-ready)")
            test -f "$dir/hotspot-ready"
            echo '{}' > "$dir/hotspot-guard"
            echo 'injected lease failure' > "$dir/error"
            for i in $(seq 1 90);do grep -q '^HOTSPOT_LOST' output && break;sleep .1;done
            grep -q '^HOTSPOT_LOST' output
            test -f "$dir/hotspot-quiet"
            test ! -e "$dir/hotspot-on"
            test ! -e /sys/class/net/dlwg0
            ! grep -q '^CLOSED' output || exit 1
            echo "Lease failure holds isolation until STOP OK"
        fi
        if [ "$launch" = start-bridge ];then
            grep -Eq '^STATS [0-9]+ [0-9]+ [0-9]+ [1-9][0-9]* [1-9][0-9]*$' output
        else
            grep -Eq '^STATS [1-9][0-9]* [1-9][0-9]* [0-9]+$' output
        fi
        echo "$mode $(grep '^LEASE ' output) bidirectional ICMP + TAP counters OK"
    fi
    exec 8>&-
    for i in $(seq 1 75);do if ! kill -0 "$client" 2>/dev/null;then break;fi;sleep .1;done
    grep -q '^CLOSED' output
    if grep -q '^CLEANUP_ERROR ' output;then cat output;exit 1;fi
    wait "$client" || :
    unset client
    if ip -4 rule show|grep -qE 'lookup 4198[012]';then exit 1;fi
    if ip link show |grep -qE 'dlwg0|dltap0|dlvx0|dlap0';then exit 1;fi
    if iptables -t nat -S OUTPUT|grep -q REDIRECT;then echo "$scenario left stale DNS redirect";exit 1;fi
    if [ "$scenario" = cancel ];then
        test -f contended
        ip -4 route show table 41985 |grep -q 192.0.2.1
        ip -4 route del unreachable 192.0.2.1/32 table 41985 proto 198
    fi
    if ip -6 rule show|grep -qE '^884[015]:|lookup 4198[345]';then exit 1;fi
    if iptables -t filter -S|grep -q DLAN4_ || ip6tables -t filter -S|grep -q DLAN6_;then exit 1;fi
    if ip -4 rule show|grep -qE 'lookup 4198[35]';then exit 1;fi
    if [ "$scenario" = global ];then
        if grep -q '^APPLIED' output;then exit 1;fi
        echo 'STOP during live routing activation cleans both slots OK'
    fi
    if ip -4 route show table 41981 2>/dev/null|grep -q .;then exit 1;fi
    if ip -4 route show table 41982 2>/dev/null|grep -q .;then exit 1;fi
    if [ "$scenario" = home ];then
        test "$(grep -cE '^(APPLIED|REJECT)' output)" = "$apply_count"
        echo 'STOP during IPv6 preparation leaves no phantom lookup or cleanup failure OK'
    fi
    echo "$scenario disconnect OK"
done
if [ -n "${LIVE_CLASSES:-}" ];then
    scenario=android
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
    *' --observe') read -r dir; test "$dir" = "$BIN"; exec "$BIN/libdroute.so" --observe;;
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
    if "$REAL_IPTABLES" -t nat -S OUTPUT |grep -q REDIRECT;then exit 1;fi
    echo 'Android UI to real WG + VXLAN + DHCP, route swaps and fresh requests OK'
fi
ISOLATED
