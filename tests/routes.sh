#!/usr/bin/env bash
# Creates an isolated network namespace. Never touch the host's network.
set -euo pipefail
cd "$(dirname "$0")/.."
export BASE=$PWD
mkdir -p build
(cd native/route && CGO_ENABLED=0 go build -o "$BASE/build/policy-test" .)
unshare -n bash -eu <<'ISOLATED'
set -o pipefail
d=$(mktemp -d "$BASE/build/routing.XXXXXXXX")
cd "$d"
cleanup_test() {
  if [ -n "${rp:-}" ];then kill "$rp" 2>/dev/null || :;fi
  if [ -n "${dns4pid:-}" ];then kill "$dns4pid" 2>/dev/null || :;fi
  if [ -n "${dns6pid:-}" ];then kill "$dns6pid" 2>/dev/null || :;fi
  if [ -n "${dns_pid:-}" ];then kill "$dns_pid" 2>/dev/null || :;fi
  if [ -n "${upstream:-}" ];then kill "$upstream" 2>/dev/null || :;fi
  cd "$BASE"; rm -rf "$d"
}
trap cleanup_test EXIT
# Reuse production shell glue, with a disposable underlay and TAP.
src=$BASE/app/src/main/assets/session.sh
eval "$(sed -n '/^dns_rule() {/,/^trap cleanup EXIT/{ /^trap cleanup EXIT/!p; }; /^start_routes() {/,/^}/p; /^report_dns() {/,/^}/p' "$src" | sed 's@^    cd /$@    :@;s@^        rm -rf "$D"$@        :@;s@^    echo CLOSED$@    :@;/^    trap /d')"
fail(){ echo "$*" >&2; exit 1; }
B=$(command -v busybox)
routebin=$BASE/build/policy-test
ip link set lo up
unshare -n sleep 240 &
upstream=$!
for i in $(seq 1 80);do
  if [ "$(readlink /proc/$$/ns/net)" != "$(readlink /proc/$upstream/ns/net)" ];then break;fi
  sleep .02
done
test "$(readlink /proc/$$/ns/net)" != "$(readlink /proc/$upstream/ns/net)"
router(){ nsenter -t "$upstream" -n "$@"; }
router ip link set lo up
ip link add physical type veth peer name wifi netns "$upstream"
ip addr add 192.168.1.4/24 dev physical
ip link set physical up
router ip addr add 192.168.1.53/24 dev wifi
router ip link set wifi up
ip route add default via 192.168.1.53
# Home detection must work without gateway input or neighbour discovery.
mkdir wifi-tools
cat >wifi-tools/cmd <<'CMD'
#!/bin/sh
test "$*" = 'wifi status' || exit 1
echo 'Wifi is connected to "Home Lab"'
echo 'WifiInfo: SSID: "Home Lab", BSSID: a0:11:22:33:44:55, MAC: 00:00:00:00:00:00'
echo 'successfulTxPackets: 123'
CMD
chmod +x wifi-tools/cmd
printf '#!/bin/sh\ntouch gateway-probed\nexit 1\n' > wifi-tools/ping
chmod +x wifi-tools/ping
ln -s ping wifi-tools/ip
sed "s@^PATH=.*@PATH=$PWD/wifi-tools:/usr/sbin:/usr/bin:/sbin:/bin@" "$BASE/app/src/main/assets/home-wifi.sh" > probe
sh probe </dev/null > result
test "$(cat result)" = 'Wifi is connected to "Home Lab"'
test ! -e gateway-probed
echo 'Home SSID only, no gateway probe OK'
ip link add dltap0 type veth peer name home netns "$upstream"
router ip addr add 192.168.125.1/24 dev home
router ip link set home up
router ip addr add 172.25.1.53/32 dev lo
router ip addr add 198.18.0.2/32 dev lo
router ip addr add 203.0.113.53/32 dev lo
ip -6 addr add 2001:db8:1::4/64 dev physical nodad
ip -6 addr add fd28:ac::4/64 dev physical nodad
ip -6 route add default via 2001:db8:1::53 dev physical
router ip -6 addr add 2001:db8:1::53/64 dev wifi nodad
ip link set dltap0 up
ip addr add 192.168.125.88/24 dev dltap0 noprefixroute
ip -4 route add 192.168.125.0/24 dev dltap0 table 41980
ip link add dlwg0 type dummy
ip link set dlwg0 up
wgnet=10.20.20.0/24
ip -4 route add "$wgnet" dev dlwg0 table 41980
ip -4 rule add pref 8841 to "$wgnet" lookup 41980
ip -4 rule add pref 8842 iif lo to 192.168.125.0/24 lookup 41980
D=$d;W=dlwg0;wrule=0;owned=0;active=
echo '192.168.125.88/24 192.168.125.0/24' > lease
echo '192.168.125.1 172.25.1.53 255.255.255.0 house.example.cn' > dhcp-options
resolver=192.168.1.53;uplink=physical;dnsMode=follow
host=203.0.113.10
mdns=1;ssdp=0;broadcast=1;multicast=1
check(){
 out=$(ip -4 route get "$1")
 if [[ "$out" != *" dev $2 "* ]];then echo "expected $2, got $out";exit 1;fi
}
nsenter -t "$upstream" -n python3 "$BASE/tests/dns_fixture.py" serve &
dns_pid=$!
for i in $(seq 1 50);do if [ -s dns.ready ];then break;fi; sleep .05;done
test -s dns.ready
for policyMode in home home-all-lan global black black-direct-lan white;do
   lan=1
   if [ "$policyMode" = home ];then lan=0;fi
   if [ "$policyMode" = home-all-lan ];then policyMode=home;fi
   if [ "$policyMode" = black-direct-lan ];then lan=0;policyMode=black;fi
   if [ "$policyMode" = white ];then
      cp "$BASE/build/tools/chnroutes.txt" rules
      echo '114.114.114.0/24' >>rules
   else
      cp "$BASE/build/tools/gfwlist.txt" rules
      printf '\n||tunnel.test\n@@||direct.tunnel.test\n' >>rules
   fi
   start_routes || fail "$issue"
   check 192.168.125.151 dltap0
   check 10.20.20.6 dlwg0
   check "$host" physical
   if [ "$lan" = 0 ];then check "$resolver" physical;else check "$resolver" dltap0;fi
   check 224.0.0.251 dltap0
   check 239.255.255.250 physical
   check 224.0.0.252 dltap0
   check 255.255.255.255 dltap0
   if [ "$lan" = 1 ];then check 172.16.1.2 dltap0;else check 172.16.1.2 physical;fi
   if [ "$policyMode" = global ];then check 114.114.114.114 dltap0;else check 114.114.114.114 physical;fi
   case $policyMode in
     home)
       check 1.1.1.1 physical
       if [ "$lan" = 0 ];then
         setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - records < "$BASE/tests/dns_fixture.py"
         ip -6 rule add pref 8845 to 2001:db8:45::/64 unreachable
         ip(){
            if [ "$*" = "-6 rule show" ];then command ip -4 route get 1.1.1.1 > during;fi
            command ip "$@"
         }
         policyMode=global
         if start_routes;then exit 1;fi
         retire "$next"
         unset -f ip
         grep -q 'dev physical' during
         ip -6 rule del pref 8845 to 2001:db8:45::/64 unreachable
         ip(){
            if [[ "$*" = '-4 rule add pref 8844 '* ]];then return 1;fi
            command ip "$@"
         }
         if start_routes;then exit 1;fi
         retire "$next"
         unset -f ip
         if ip -6 rule show | grep -q '^8845:';then exit 1;fi
         policyMode=home
         # Fail each deletion separately on a renewal. Retry just the remaining operation.
         for part in rule route;do
           ip(){
             case "$part $*" in
               'rule -4 rule del pref 8843 '*|'route -4 route del default '*'table 41983 proto 198') return 2;;
             esac
             command ip "$@"
           }
           if smart4_start - > smart-failed;then exit 1;fi
           unset -f ip
           grep -q '^CLEANUP_ERROR ' smart-failed
           if [ "$part" = rule ];then test -f smart4-rule;test ! -f smart4;else test -f smart4;test ! -f smart4-rule;fi
           smart4_stop
           smart4_start 192.168.125.1
         done
         echo 'Home DNS renewal retains only failed cleanup markers OK'
         for invalid in - 10.0.0.1 192.168.125.88 192.168.125.0 192.168.125.255;do
           echo "$invalid 192.168.125.2 255.255.255.0 -" > dhcp-options
           start_routes || fail "$issue"
           test "$gateway" = "$invalid"
           if ip -4 rule show | grep -q 'lookup 41983';then exit 1;fi
         done
         echo '192.168.125.1 172.25.1.53 255.255.255.0 house.example.cn' > dhcp-options
         start_routes || fail "$issue"
         ip -4 route show table 41983 | grep -q 'via 192.168.125.1'
         echo 'Conflict, rollback, and DHCP gateway validation OK'
       fi;;
     global|white) check 1.1.1.1 dltap0;;
     black)
       if [ "$lan" = 0 ];then check 172.25.1.53 physical;else check 172.25.1.53 dltap0;fi
       check 93.184.216.34 physical
       if [ "$lan" = 0 ];then
          # Deliver the first answer after the snapshot, before the publication of the new table.
          ip(){
             if [ "$*" = "-4 rule add pref 8844 iif lo lookup 41982" ];then
                setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - query < "$BASE/tests/dns_fixture.py" || exit 1
                command ip -4 route get 93.184.216.34 | grep -q 'dev dltap0' || exit 1
             fi
             command ip "$@"
          }
          cp "$active/rules" rules; start_routes || fail "$issue"
          unset -f ip
          check 93.184.216.34 dltap0
          cp "$active/rules" rules; start_routes || fail "$issue"
          echo 'New DNS hit during same-list handoff retained OK'
       fi
       # Run the client without privileges so the real owner-based redirection applies.
       setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - query < "$BASE/tests/dns_fixture.py"
       check 93.184.216.34 dltap0
       check 93.184.216.35 physical
       # A discovery-only edit must not discard learned GFWList routes while the
       # app still has the corresponding DNS answers cached.
       cp "$active/rules" rules
       mdns=0;start_routes || fail "$issue"
       test "$active" = 41982
       check 93.184.216.34 dltap0
       check 224.0.0.251 physical
       setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - query < "$BASE/tests/dns_fixture.py"
       # Explicit refresh clears learned routes even with the same list.
       cp "$active/rules" rules;refresh=fresh;start_routes || fail "$issue";unset refresh
       check 93.184.216.34 physical
       setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - query < "$BASE/tests/dns_fixture.py"
       cp "$active/rules" rules;dnsMode=local;start_routes || fail "$issue";dnsMode=follow
       check 93.184.216.34 physical
       # A different list cannot inherit old decisions.
       cp "$BASE/build/tools/gfwlist.txt" rules
       mdns=1;start_routes || fail "$issue"
       check 93.184.216.34 physical
       setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - direct < "$BASE/tests/dns_fixture.py"
       echo 'Black to black preserves DNS TTLs for identical lists and drops invalidated hits OK'
       ;;
   esac
   cleanup
   set -e
   active=
   unset rp
   if ip rule show | grep -qE '4198[12]'; then exit 1;fi
   if ip -4 route show table 41982 2>/dev/null|grep -q .;then exit 1;fi
   if ip -4 route show table 41981 2>/dev/null|grep -q .;then exit 1;fi
   if iptables -t nat -S OUTPUT|grep -q REDIRECT;then exit 1;fi
   if [ "$policyMode" = black ];then
      setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - direct < "$BASE/tests/dns_fixture.py"
   fi
   echo "$policyMode routes + cleanup OK"
done
echo '192.168.125.1 0.0.0.0,198.18.0.2 255.255.255.0 house.example.cn' > dhcp-options
uplink=physical;resolver=203.0.113.53;lan=1
client(){ setpriv --reuid=nobody --regid=nogroup --clear-groups python3 - "$@" < "$BASE/tests/dns_fixture.py"; }
for dnsMode in follow smart home local custom custom-home;do
  customDns=-
  if [ "$dnsMode" = custom ];then customDns=192.168.1.53;fi
  if [ "$dnsMode" = custom-home ];then customDns=172.25.1.53;fi
  for policyMode in home global white black;do
   if [ "$policyMode" = white ];then cp "$BASE/build/tools/chnroutes.txt" rules;fi
   if [ "$policyMode" = black ];then
      cp "$BASE/build/tools/gfwlist.txt" rules
      printf '\n||tunnel.test\n||youtube.com\n' >>rules
      resolver=2001:db8:1::53
   else
      resolver=203.0.113.53
   fi
   start_routes || fail "$issue"
   test -f dns6-tcp-rule || { cat dns6-log; fail 'IPv6 DNS capture missing'; }
   test -f dns4-tcp-rule || { cat dns4-log;fail "IPv4 transparency unavailable"; }
   check 198.18.1.58 dltap0
   check 198.18.0.2 dltap0
   check "$host" physical
   check 10.20.20.6 dlwg0
   check 192.168.125.151 dltap0
   if [ "$policyMode" = global ] || [ "$policyMode" = white ];then
      check 93.184.216.22 dltap0
   else
      check 93.184.216.22 physical
   fi
   for ip6 in 2001:db8:2::1 64:ff9b::808:808 64:ff9b:1::20;do
        if [ "$policyMode" = global ];then
            if ip -6 route get "$ip6" uid 10000 2>/dev/null;then fail "IPv6 bypass";fi
            if ip -6 route get "$ip6" uid 10000 oif physical mark 0x1234 2>/dev/null;then fail "bound IPv6 bypass";fi
        else
            ip -6 route get "$ip6" uid 10000 |grep -q physical
        fi
        ip -6 route get "$ip6" uid 0 |grep -q physical
   done
   ip -6 route get fd28:ac::42 uid 10000 |grep -q physical
   if [ "$policyMode" = global ] && [ "$dnsMode" = follow ];then
        client bound
        iptables -t filter -L "DLAN4_$$" -n -v | grep -Eq '^ *[1-9][0-9]* +[0-9]+ +REJECT .*198[.]18[.]0[.]0/15'
   fi
   client policy "$policyMode" "$dnsMode"
   if [ "$policyMode" = black ];then
     if [ "$dnsMode" = local ] || [ "$dnsMode" = custom ];then check 93.184.216.35 dltap0;else check 93.184.216.34 dltap0;fi
   fi
  done
done
dnsMode=follow;customDns=-;policyMode=global
start_routes || fail "$issue"
client failure
grep -q '家庭 DNS 查询失败' "$active/health"
client policy global follow
test -z "$(cat "$active/health")"
echo '192.168.125.1 - 255.255.255.0 -' > dhcp-options
start_routes || fail "$issue"
grep -q '家庭 DHCP 未提供' "$active/health"
client failure
cleanup;set -e
if ip -6 rule show |grep -qE '4198[345]' || ip -4 rule show |grep -qE '4198[1235]';then exit 1;fi
if iptables -t nat -S OUTPUT|grep -q REDIRECT;then exit 1;fi
if ip -6 rule show|grep -Eq '^884[015]:' || iptables -t filter -S|grep -q DLAN4_;then exit 1;fi
ip -6 route get 2001:db8:2::1 uid 10000 |grep -q physical
client direct
echo 'DNS switch, IPv4 + IPv6 guard and cleanup OK'
# Reserved tables force both compatibility paths. No existing table can be flushed.
unset rp;active=
ip -4 route add unreachable 192.0.2.55/32 table 41985 proto 198
ip -6 route add unreachable fd33::1/128 table 41985 proto 198
echo '192.168.125.1 198.18.0.2 255.255.255.0 -' > dhcp-options
policyMode=global;lan=0;resolver=192.168.1.53
start_routes || fail "$issue"
test "$(iptables -t nat -S OUTPUT|grep -c REDIRECT)" = 2
test "$(ip6tables -t filter -S|grep -cE '^-A DLAN6_.*dport 53')" = 2
client legacy
policyMode=home;start_routes || fail "$issue"
client legacy-local
cleanup;set -e
client restored
if ip6tables -t filter -S|grep -q DLAN6_ || iptables -t nat -S OUTPUT|grep -q REDIRECT;then exit 1;fi
ip -6 route show table 41985|grep -q fd33
ip -4 route show table 41985|grep -q 192.0.2.55
echo 'Protected foreign tables, IPv4 compatibility and IPv6 fallback without NAT OK'
guard6_start
ip -6 rule del pref 8845 iif lo uidrange 10000-4294967294 to 2000::/3 unreachable
ip(){
    if [[ "$*" = *'del pref 8845'*'64:ff9b::/96'* ]];then return 2;fi
    command ip "$@"
}
if guard6_stop >guard-failure;then exit 1;fi
unset -f ip
grep -q '^CLEANUP_ERROR .*64:ff9b::/96' guard-failure
test "$(cat guard6-rules)" = 64:ff9b::/96
test "$(ip -6 rule show | grep -c '^8845:')" = 1
guard6_stop
if ip -6 rule show | grep -q '^8845:';then exit 1;fi
echo 'IPv6 cleanup handles external removal and intermediate failure OK'
# Verify owned resources individually, including a failed flush of a throw route.
mkdir 41981
ip -4 route add throw 198.51.100.0/24 table 41981 proto 198
ip(){
    case "$*" in
      '-4 rule del pref 8841 '*|'-4 route flush table 41981 proto 198') return 2;;
    esac
    command ip "$@"
}
wrule=1
cleanup > failed-cleanup
set -e
unset -f ip
grep -q '^CLEANUP_ERROR .*41981' failed-cleanup
grep -q '^CLEANUP_ERROR .*WireGuard' failed-cleanup
test -d 41981
retire 41981
ip -4 rule del pref 8841 to "$wgnet" lookup 41980
echo 'Failed route flush and WireGuard rule deletion reported OK'
# A permanent deletion failure must reach the app, including during an explicit STOP.
dnsPort=45219
dns_rule(){ echo "$*" >> attempts; return 4; }
if remove_dns udp > cleanup-log;then exit 1;fi
test "$(wc -l < attempts)" -eq 2
grep -q '^CLEANUP_ERROR .*udp.*45219' cleanup-log
echo 'Bounded DNS cleanup retry + error reporting OK'
ISOLATED
