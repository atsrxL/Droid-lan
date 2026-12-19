#!/usr/bin/env bash
# Share the actual two-namespace WG/VXLAN fixture, including its DHCP server.
set -eu
if [[ "${BASH_SOURCE[0]}" = "$0" ]]; then
    exec bash "$(dirname "$0")/tunnel.sh" --routes
fi
[[ "$suite" = --routes && "$(readlink /proc/self/ns/net)" != "$(readlink /proc/1/ns/net)" ]]
begin start
await_line '^WG_READY$'
idx=$(cat /sys/class/net/dlwg0/ifindex)
check_online
grep -qx 'DNS6 1' output
probe www.baidu.com 93.184.216.34
probe www.youtube.com 198.18.1.58
probe nas.home.arpa 192.168.125.42
client_dns records
client_dns bound
probe broken.test SERVFAIL
await_line '^DNSWARN 家庭 DNS 查询失败'
probe healthy.test 93.184.216.34
await_line '^DNSWARN -$' 2
echo 'IPv4/IPv6 UDP+TCP DNS forced to DHCP resolver, transport failure has no local fallback OK'

# Drive the actual hook while both interfaces and the relay are live.
hook=$(echo "$D"/session.*/hook)
renew(){
    ip=$1 router=$2 dns=$3 subnet=$4 sh "$hook" renew
}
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
probe restored.test 93.184.216.35
echo 'Address, subnet, gateway, DNS renewal, missing DNS and invalid gateway teardown OK'

# Fall back to IPv4 REDIRECT + IPv6 DNS denial when the DNS tables belong
# to another application. Do not flush those foreign routes.
ip -4 route add unreachable 192.0.2.1/32 table 41985 proto 198
ip -6 route add unreachable fd00::1/128 table 41985 proto 198
begin start
await_line '^WG_READY$'
idx=$(cat /sys/class/net/dlwg0/ifindex)
check_online
grep -qx 'DNS6 blocked' output
grep -q 'IPv4 DNS 使用兼容重定向' output
client_dns v4 fallback.test 93.184.216.34
finish
test -f contended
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
printf '%s\nrepair\n%s\n' "$BIN" "$mac" |sh session > recovery 2>&1
grep -qx REPAIRED recovery
grep -qx CLOSED recovery
if grep -q '^CLEANUP_ERROR' recovery;then exit 1;fi
test ! -d "$legacy"
ip -4 route show table 41982 |grep -q 'unreachable 192.0.2.9'
test -z "$(ip -4 route show table 41982 proto 198)"
no_tap
echo 'Old version repair only removed owned routing resources OK'
