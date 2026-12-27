#!/usr/bin/env bash
# Share the actual two-namespace WG/VXLAN fixture, including its DHCP server.
set -eu
if [[ "${BASH_SOURCE[0]}" = "$0" ]]; then
    exec bash "$(dirname "$0")/tunnel.sh" --routes
fi
[[ "$suite" = --routes && "$(readlink /proc/self/ns/net)" != "$(readlink /proc/1/ns/net)" ]]

# Count on the opposite end of the physical veth, before routing or local
# delivery. A blocked call must not merely time out after sending a packet.
# Count TCP opens only so late FINs from the positive control do not count.
for fw in iptables ip6tables; do
    router "$fw" -t raw -N WAN_DNS
    router "$fw" -t raw -A PREROUTING -i wan1 -p udp --dport 53 -j WAN_DNS
    router "$fw" -t raw -A PREROUTING -i wan1 -p tcp --syn --dport 53 -j WAN_DNS
done
wan_dns(){
    local fw
    for fw in iptables ip6tables; do
        router "$fw" -t raw -nvxL PREROUTING >wan.count
        awk -v expected="$1" '
            $3=="WAN_DNS" {
                n++
                if (($1>0) != (expected=="physical")) {print; bad=1}
            }
            END {exit (n!=2 || bad)}
        ' wan.count || { echo "Unexpected $fw physical DNS counters ($1)";cat wan.count;exit 1; }
        router "$fw" -t raw -Z PREROUTING
    done
}
physical_dns(){
    probe physical.test 93.184.216.35
    both_dns bound physical
    wan_dns physical
}
online(){
    begin start
    await_line '^WG_READY$'
    idx=$(cat /sys/class/net/dlwg0/ifindex)
    check_online
}
# Bring up an ordinary Android hotspot *after* the phone tunnel. Exercise
# the server sockets, including delivery on the other end of the radio.
system_hotspot(){
    ip link add wlan0 type veth peer name station
    ip link set station netns "$gw"
    ip addr add 172.20.100.1/24 dev wlan0
    ip link set wlan0 up
    router ip addr add 172.20.100.2/24 dev station
    router ip link set station up
    ip route get 172.20.100.2 mark 0xf0063 uid 10080 |grep -q 'dev dltap0'
    ip route get 172.20.100.2 uid 1052 |grep -q 'dev dltap0'
    ip route get 93.184.216.34 mark 0xf0063 uid 1052 |grep -q 'dev dltap0'
    ip route get 172.20.100.2 mark 0xf0063 uid 1052 |grep -q 'dev wlan0'
    rm -f station.ready
    nsenter -t "$gw" -n python3 - <<'PY' &
from pathlib import Path
import socket
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    sock.settimeout(4)
    sock.bind(("", 68))
    Path("station.ready").touch()
    for data, port in [(b"offer", 67), (b"ack", 67), (b"dns", 53)]:
        assert sock.recvfrom(128) == (data, ("172.20.100.1", port))
PY
    local station_pid=$!
    await_file station.ready
    python3 - "$1" <<'PY'
import errno, os, socket, sys

def send(uid, port, data, *, dst="172.20.100.2", bind=True, mark=0, reject=False):
    # Socket ownership is fixed at creation. Restore privileges for
    # SO_MARK, SO_BINDTODEVICE and privileged port binds.
    os.seteuid(uid)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    os.seteuid(0)
    with sock:
        if bind:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"wlan0\0")
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_MARK, mark)
        sock.bind(("172.20.100.1", port))
        try:
            sock.sendto(data, (dst, 68))
        except OSError as exc:
            if not reject or exc.errno != errno.EPERM:
                raise
        else:
            assert not reject, (uid, port, mark)

send(10080, 67, b"app", reject=True)
send(1073, 66, b"wrong port", reject=True)
send(1052, 53, b"unmarked", reject=True)
send(10080, 53, b"wrong uid", mark=0xf0063, reject=True)
send(1073, 67, b"offer", dst="255.255.255.255")
send(1073, 67, b"ack")
# Transparent mode reserves wildcard :53 on lo. In REDIRECT mode
# reproduce X70's dnsmasq socket without SO_BINDTODEVICE.
send(1052, 53, b"dns", bind=sys.argv[1] == "transparent", mark=0xf0063)
PY
    wait "$station_pid"
    ip link del wlan0
    echo 'System hotspot DHCP broadcast/unicast, DNS replies and app isolation OK'
}
# Observe the actual root relay sockets with the test answer held in flight.
# The mark is private to the implementation. Require a nonzero value and a
# bound interface on the same socket, not just a matching default route.
relay_sockets(){
    local family=$1 proto flag pid
    for proto in udp tcp; do
        flag=-u
        if [ "$proto" = tcp ]; then flag=-t; fi
        root_dns mark "$proto" "$family" &
        pid=$!
        await_file dns.held
        ss -H -4 -n -a -e "$flag" >sockets
        rm dns.held
        wait "$pid"
        awk '/%dltap0:[0-9]+/ && /198[.]18[.]0[.]2:53[[:space:]]/ &&
             /fwmark:(0x)?[0-9a-fA-F]*[1-9a-fA-F]/ {found=1} END {exit !found}' sockets ||
            { echo "Missing marked $proto relay on dltap0 (client $family)";cat sockets;exit 1; }
    done
}
# A link-local destination carries the physical interface's scope even on
# an otherwise unbound socket. Test it separately from SO_BINDTODEVICE.
scope_on(){
    local mark proto
    echo 'SCOPE wan0 fe80::53' >&8
    await_line '^LOG 已接管链路本地 DNS ' "${1:-1}"
    mark=$(ip -6 rule show |awk '$1=="8838:" && /lookup 41986/ {
        for(i=1;i<NF;i++) if($i=="fwmark") {split($(i+1),a,"/");print a[1];exit}
    }')
    [[ -n "$mark" && "$mark" != 0 && "$mark" != 0x0 ]]
    for proto in tcp udp;do
        ip6tables -t mangle -C OUTPUT -o wan0 -d fe80::/10 -p "$proto" --dport 53 -j MARK --set-mark "$mark"
    done
    ip -6 route show table 41986 |grep -q '^local fe80::/10 dev wan0 '
    both_dns scope scoped.test 93.184.216.34
    both_dns scope broken.test SERVFAIL
    wan_dns quiet
}
scope_gone(){
    if ip -6 rule show |grep -Eq '^8838:|lookup 41986';then exit 1;fi
    test -z "$(ip -6 route show table 41986 2>/dev/null || :)"
    ip6tables -t mangle -S >mangle.after
    cmp mangle.before mangle.after
    if ss -6 -H -l -n -t -u |grep -q 'fe80::53%wan0';then exit 1;fi
}
scope_off(){
    echo 'SCOPE -' >&8
    await_line '^LOG 已清除链路本地 DNS'
    scope_gone
}
ip6tables -t mangle -S >mangle.before
physical_dns
online
system_hotspot transparent
grep -qx 'DNS6 1' output
if iptables -t nat -S |grep -q REDIRECT;then exit 1;fi
probe www.baidu.com 93.184.216.34
probe www.youtube.com 198.18.1.58
probe nas.home.arpa 192.168.125.42
relay_sockets 4
relay_sockets 6
both_dns records
both_dns bound home
probe broken.test SERVFAIL
await_line '^DNSWARN 家庭 DNS 查询失败'
probe healthy.test 93.184.216.34
await_line '^DNSWARN -$' 2
wan_dns quiet
scope_on
scope_off
probe transparent.test 93.184.216.34
both_dns bound home
wan_dns quiet
echo 'Unmarked root + app UDP/TCP DNS, scoped gateway, marked DHCP-only upstream OK'

# Drive the actual hook while both interfaces and the relay are live.
hook=$(echo "$D"/session.*/hook)
renew(){
    ip=$1 router=$2 dns=$3 subnet=$4 sh "$hook" renew
}
ip -4 rule del pref 8844 iif lo lookup 41981
ip -4 route get 93.184.216.34 uid 10080 |grep -q 'dev dltap0'
await_line '^LOG 已恢复家庭路由规则 8844'
ip -4 rule del pref 8845 iif lo lookup 41981
addr=$(awk '/^LEASE /{split($2,a,"/");print a[1];exit}' output)
renew "$addr" 192.168.125.1 198.18.0.2 255.255.255.0
await_line '^LOG 已恢复家庭路由规则 8845'
test "$(ip -4 rule show |grep -cE '^884[45]:.*lookup 41981')" = 2
ip -4 route get 198.51.100.1 uid 10080 |grep -q 'dev wan0'
echo 'Periodic and unchanged-renewal lookup repair, endpoint preserved OK'
for bits in 24 25; do
    mask=255.255.255.0
    if [ "$bits" = 25 ];then mask=255.255.255.128;fi
    renew 192.168.125.75 192.168.125.2 "198.18.0.3 198.18.0.2" "$mask"
    await_line "^RENEW 192.168.125.75/$bits 192.168.125.0/$bits 192.168.125.2 198.18.0.3,198.18.0.2 $mask$"
    test "$(ip -4 -o addr show dev dltap0 |wc -l)" = 1
    ip -4 -o addr show dev dltap0 |grep -q "192.168.125.75/$bits"
    ip route get 93.184.216.34 |grep -q 'via 192.168.125.2 dev dltap0.*src 192.168.125.75'
    test "$(ip -4 rule show |grep -c '^8844:')" = 1
    probe renewed.test 93.184.216.36
done
renew 192.168.125.75 192.168.125.2 "" "$mask"
await_line '^RENEW .* - 255.255.255.128$'
await_line '^DNSWARN 家庭 DHCP 未提供'
probe absent.test SERVFAIL
sh "$hook" deconfig
await_line '^DHCP_RETRY$'
renew 192.168.125.75 192.168.125.2 "" "$mask"
await_line '^DNSWARN 家庭 DHCP 未提供' 2
probe absent.test SERVFAIL
renew 192.168.125.75 192.168.125.2 "127.0.0.1 198.51.100.1" "$mask"
await_line '^RENEW .* 127.0.0.1,198.51.100.1 '
probe disabled.test SERVFAIL
renew 192.168.125.75 192.168.125.1 "198.18.0.2 198.18.0.3" "$mask"
await_line '^RENEW .* 198.18.0.2,198.18.0.3 '
probe broken.test 93.184.216.36
probe valid.test 93.184.216.34
if renew 192.168.125.75 192.168.125.127 198.18.0.2 "$mask"; then exit 1;fi
await_line '^ERROR .*网关'
finish
wan_dns quiet
physical_dns
echo 'Address, subnet, gateway, DNS renewal, missing DNS and invalid gateway teardown OK'

online
ip -4 rule del pref 8844 iif lo lookup 41981
ip -4 rule add pref 8844 iif lo to 192.0.2.99/32 lookup 41989
await_line '^ERROR .*8844'
await_line '^CLOSED$'
ip -4 rule show |grep -q '^8844:.*lookup 41989'
ip -4 rule del pref 8844 iif lo to 192.0.2.99/32 lookup 41989
finish
online
ip -4 route del default via 192.168.125.1 dev dltap0 table 41981 proto 198
if ip -4 route get 93.184.216.34 uid 10080 2>/dev/null;then exit 1;fi
await_line '^LINK_LOST$'
await_line '^ERROR 家庭路由'
finish
echo 'Foreign rule retained and missing DHCP route blocked before cleanup OK'

# Force the IPv4 fallback, keeping transparent IPv6. Do not flush a foreign
# route in either family's DNS table. Inspect the live redirects and port
# listeners instead of depending on a particular mark or port number.
redirect_listener(){
    local proto port flag
    iptables -t nat -S >redirects
    for proto in tcp udp; do
        flag=-u
        if [ "$proto" = tcp ];then flag=-t;fi
        port=$(awk -v proto="$proto" '
            /-j REDIRECT/ && /--dport 53 / && index($0,"-p " proto " ") {
                for(i=1;i<NF;i++) if($i=="--to-ports") print $(i+1)
            }
        ' redirects)
        [[ "$port" =~ ^[0-9]+$ ]] || { cat redirects;exit 1; }
        ss -H -n -l -4 "$flag" |sed 's/%lo//g' |grep -Fq "127.0.0.1:$port "
    done
}
ip -4 route add unreachable 192.0.2.1/32 table 41985 proto 198
online
redirect_listener
system_hotspot redirect
grep -qx 'DNS6 1' output
probe fallback.test 93.184.216.34
relay_sockets 4
both_dns bound home
probe broken.test SERVFAIL
hook=$(echo "$D"/session.*/hook)
renew 192.168.125.75 192.168.125.1 198.18.0.3 255.255.255.0
await_line '^RENEW .* 198.18.0.3 '
probe renewed.test 93.184.216.36
finish
test -f contended
wan_dns quiet
physical_dns
echo 'IPv4 REDIRECT + transparent IPv6, root/app renewal and disconnect OK'

# Neither transparent DNS table is available. Simulate netd's link-local
# resolver, leaving all other ordinary IPv6 DNS blocked throughout.
ip -6 route add unreachable fd00::1/128 table 41985 proto 198
online
grep -qx 'DNS6 blocked' output
redirect_listener
both_dns v4 fallback.test 93.184.216.34
both_dns v4 broken.test SERVFAIL
both_dns blocked
both_dns bound blocked
wan_dns quiet
scope_on
both_dns blocked
relay_sockets scope
# Simulate a disappearing uplink's local route, keeping the physical
# resolver reachable. Even a marked DNS request must never escape.
ip -6 route del local fe80::/10 dev wan0 table 41986 proto 198
both_dns bound blocked
wan_dns quiet
scope_off
both_dns bound blocked
both_dns blocked
both_dns v4 cleared.test 93.184.216.34
wan_dns quiet
scope_on 2
hook=$(echo "$D"/session.*/hook)
renew 192.168.125.75 192.168.125.1 198.18.0.3 255.255.255.0
await_line '^RENEW .* 198.18.0.3 '
both_dns scope renewed.test 93.184.216.36
both_dns v4 renewed.test 93.184.216.36
# Disconnect with the scope still installed. No SCOPE - on this path.
finish
scope_gone
wan_dns quiet
physical_dns
echo 'Scoped IPv6 DNS takeover, clear, rebind, lease change and active disconnect OK'
touch pause_nat
begin start
await_file installed
finish
ip -4 route show table 41985 |grep -q 192.0.2.1
ip -6 route show table 41985 |grep -q fd00::1
ip -4 route del unreachable 192.0.2.1/32 table 41985 proto 198
ip -6 route del unreachable fd00::1/128 table 41985 proto 198
echo 'Fallback, interrupted REDIRECT, xtables contention, unrelated routes preserved OK'

touch pause_guard
begin start
await_file in_guard
finish
echo 'STOP during IPv6 guard install, no stale rules OK'

repair_session(){
    local recovered=no
    if [ -d "$1" ];then recovered=yes;fi
    printf '%s\nrepair\n%s\n' "$BIN" "$mac" |sh session > recovery 2>&1 || { cat recovery;exit 1; }
    if [ "$recovered" = yes ];then grep -qx RECOVERED recovery
    elif grep -qx RECOVERED recovery;then exit 1;fi
    grep -qx REPAIRED recovery
    grep -qx CLOSED recovery
    if grep -q '^CLEANUP_ERROR' recovery;then cat recovery;exit 1;fi
    test ! -d "$1"
}

# Simulate a supervisor killed on the old dual-table release. A claimed
# directory may own an old lookup, but must not flush other protocols.
legacy="$D/session.old12345"
mkdir -m 700 "$legacy" "$legacy/41982"
echo "999999 $(cat /proc/sys/kernel/random/boot_id)" > "$legacy/supervisor"
touch "$legacy/41982/lookup"
ip -4 route add throw 192.0.2.4/32 table 41982 proto 198
ip -4 route add unreachable 192.0.2.9/32 table 41982 proto 199
ip -4 rule add pref 8844 iif lo lookup 41982
echo '2000::/3' > "$legacy/guard6-rules"
ip -6 rule add pref 8845 iif lo uidrange 10000-4294967294 to 2000::/3 unreachable
repair_session "$legacy"
ip -4 route show table 41982 |grep -q 'unreachable 192.0.2.9'
test -z "$(ip -4 route show table 41982 proto 198)"
no_tap
echo 'Old version repair only removed owned routing resources OK'

# A 0.10.0 session has fixed-route but predates socket marks. Exercise its
# UID-excluding NAT jump, transparent v6 and old owner-based filter jump.
legacy="$D/session.dns01000"
mkdir -m 700 "$legacy"
echo "999998 $(cat /proc/sys/kernel/random/boot_id)" > "$legacy/supervisor"
touch "$legacy/fixed-route" "$legacy/dns6-table"
echo 41985 > "$legacy/dns4-ready"
ip -6 route add local default dev lo table 41985 proto 198
for proto in udp tcp;do
    touch "$legacy/dns4-$proto" "$legacy/dns6-$proto-rule" "$legacy/dns6-return-$proto" "$legacy/dns6-deny-$proto"
    iptables -w 2 -t nat -I OUTPUT -p "$proto" --dport 53 ! -d 127.0.0.0/8 -m owner ! --uid-owner 0 -j REDIRECT --to-ports 41985
    ip -6 rule add pref 8840 iif lo oif lo ipproto "$proto" sport 53 lookup 41985
    ip -6 rule add pref 8840 iif lo uidrange 1-4294967294 ipproto "$proto" dport 53 lookup 41985
    ip -6 rule add pref 8841 iif lo uidrange 1-4294967294 ipproto "$proto" dport 53 unreachable
done
touch "$legacy/DLAN4_999998" "$legacy/DLAN4_999998-jump"
iptables -N DLAN4_999998
iptables -I OUTPUT ! -o lo -m owner ! --uid-owner 0 -j DLAN4_999998
repair_session "$legacy"
test -z "$(ip -6 route show table 41985 2>/dev/null || :)"
no_tap
physical_dns
echo 'Pre-mark 0.10.0 DNS and filter cleanup, original DNS reachability restored OK'

# Y700 after a framework restart in the same boot. netd already removed
# policy rules, the scoped route and mangle OUTPUT rules. The redirect
# still points at a dead relay and both filter jumps still reject traffic.
orphan="$D/session.y700dead"
orphan_markers(){
    mkdir -m 700 "$orphan"
    echo "999997 $(cat /proc/sys/kernel/random/boot_id)" > "$orphan/supervisor"
    echo 41985 > "$orphan/dns4-ready"
    echo wan0 > "$orphan/scope-device"
    printf '%s\n' 2000::/3 64:ff9b::/96 64:ff9b:1::/48 > "$orphan/guard6-rules"
    touch "$orphan"/{marked-dns,fixed-route,tap-lookup,dns4-udp,dns4-tcp} \
          "$orphan"/scope-{tcp,udp,rule,route,allow,guard} "$orphan"/DLAN{4,6}_999997{,-jump}
}
orphan_markers
ip link add dlwg0 type wireguard
"$wg" set dlwg0 private-key client.key
ip link set dlwg0 up
cat /sys/class/net/dlwg0/ifindex > "$orphan/wg-index"
echo 10.20.20.1/32 > "$orphan/wg-route"
echo 198.51.100.1 > "$orphan/endpoint"
touch "$orphan/wg-rule" "$orphan/endpoint-route"
ip -4 route add 10.20.20.1/32 dev dlwg0 table 41980
ip -4 route add throw 198.51.100.1/32 table 41981 proto 198
for proto in udp tcp;do
    iptables -t nat -I OUTPUT -p "$proto" --dport 53 ! -d 127.0.0.0/8 -m mark ! --mark 0x444c0000 -j REDIRECT --to-ports 41985
done
iptables -N DLAN4_999997
iptables -A DLAN4_999997 -j REJECT
iptables -I OUTPUT ! -o lo -j DLAN4_999997
ip6tables -N DLAN6_999997
ip6tables -A DLAN6_999997 -d fe80::/10 -m mark --mark 0x444c0001 -j RETURN
ip6tables -A DLAN6_999997 -p udp --dport 53 -j REJECT
ip6tables -I OUTPUT ! -o lo -j DLAN6_999997
ip6tables -t mangle -I POSTROUTING ! -o lo -d fe80::/10 -m mark --mark 0x444c0001 -j DROP

# Similar rules under a different mark belong to another service.
foreign_nat=(OUTPUT -p udp --dport 53 ! -d 127.0.0.0/8 -m mark --mark 0x444c0002 -j REDIRECT --to-ports 41985)
foreign_mark=(OUTPUT -o wan0 -d fe80::/10 -p udp --dport 53 -j MARK --set-mark 0x444c0002)
repair_orphan(){
    iptables -t nat -A "${foreign_nat[@]}"
    ip6tables -t mangle -A "${foreign_mark[@]}"
    repair_session "$orphan"
    # The exact deletes must succeed. Then compare with the clean baseline.
    iptables -t nat -D "${foreign_nat[@]}"
    ip6tables -t mangle -D "${foreign_mark[@]}"
    test ! -e /sys/class/net/dlwg0
    test -z "$(ip -4 route show table 41980 2>/dev/null || :)"
    scope_gone
    no_tap
    physical_dns
}
repair_orphan

# A second restart can leave only the journal, including transparent DNS
# entries. Missing kernel resources must not poison subsequent repairs.
orphan_markers
touch "$orphan"/dns6-{table,tcp-rule,udp-rule,return-tcp,return-udp}
repair_orphan
repair_orphan
echo 'Framework restart, partial DNS/filter state, repeat repair and unrelated marks preserved OK'

# A failed deletion is not evidence of absence. A real, still installed
# redirect must keep its port and marker until the next successful repair.
orphan_markers
owned_nat=(OUTPUT -p udp --dport 53 ! -d 127.0.0.0/8 -m mark ! --mark 0x444c0000 -j REDIRECT --to-ports 41985)
iptables -t nat -I "${owned_nat[@]}"
touch deny_dns_cleanup
if printf '%s\nrepair\n%s\n' "$BIN" "$mac" |sh session > recovery 2>&1;then exit 1;fi
grep -q '^CLEANUP_ERROR .*udp' recovery
if grep -Eq '^(RECOVERED|REPAIRED)$' recovery;then exit 1;fi
iptables -t nat -C "${owned_nat[@]}"
test -f "$orphan/dns4-udp"
test "$(cat "$orphan/dns4-ready")" = 41985
rm deny_dns_cleanup
repair_orphan
echo 'Failed deletion preserves an installed DNS redirect for the next repair OK'
