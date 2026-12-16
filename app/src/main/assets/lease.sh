#!/system/bin/sh
# udhcpc hook, kept in a private directory created by the supervisor.
set -efu
PATH=/system/bin:/system/xbin
cd "${0%/*}"
B=$(cat busybox-path)
fail() { echo "$1" > error; exit 1; }
case "$1" in
    deconfig)
        if [ -f lease ]; then echo "DHCP 租约已失效" > error; fi
        exit 0 ;;
    bound|renew) ;;
    *) exit 0 ;;
esac
case "${ip:-}:${subnet:-}" in *[!0-9.:]*) fail "DHCP 回包格式错误";; esac
calc=$("$B" ipcalc -np "$ip" "$subnet") || fail "DHCP 缺少有效子网掩码"
prefix=$(echo "$calc" | "$B" sed -n 's/^PREFIX=//p')
net=$(echo "$calc" | "$B" sed -n 's/^NETWORK=//p')
[ -n "$prefix" ] && [ "$prefix" -ge 8 ] && [ "$prefix" -le 30 ] || fail "DHCP 子网掩码超出支持范围"
cidr=$net/$prefix
now="$ip/$prefix $cidr"
router=${router:-}
dns=${dns:-}
gateway=${router%% *}
case "$gateway" in ''|*[!0-9.]*) gateway=-;; esac
servers=
for server in $dns; do
    case "$server" in *[!0-9.]*) continue;; esac
    servers=${servers:+$servers,}$server
done
# Use DHCP domain/search suffixes for home lookups, never as shell input
# or Android search domains. A renewal may change only the suffix list.
zones=
for zone in ${domain:-} ${search:-}; do
    case "$zone" in *[!a-zA-Z0-9.-]*|.*|-*|*..*) continue;; esac
    zones=${zones:+$zones,}${zone%.}
done
options="$gateway ${servers:--} $subnet ${zones:--}"
if [ -f lease ] && [ "$(cat lease)" = "$now" ] && [ "$(cat dhcp-options)" = "$options" ]; then
    exit 0
fi
# Compare intervals, including the transport endpoint, without applying DHCP routes or DNS.
ip -4 -o addr show > addresses
"$B" awk -v target="$cidr" -v endpoint="$(cat endpoint)" -v wgnet="$(cat wgnet)" '
function span(prefix,n) {n=1; while(prefix++ < 32) n*=2; return n;}
function addr(s,a) {split(s,a,".");return ((a[1]*256+a[2])*256+a[3])*256+a[4]}
function overlap(s,a,n,len,start) {
 split(s,a,"/"); n=addr(a[1]); len=span(a[2]); start=int(n/len)*len
 return lo<start+len && start<hi
}
BEGIN {
 split(target,t,"/"); lo=addr(t[1]); hi=lo+span(t[2])
 if (!((lo>=addr("10.0.0.0") && hi<=addr("11.0.0.0")) ||
       (lo>=addr("172.16.0.0") && hi<=addr("172.32.0.0")) ||
       (lo>=addr("192.168.0.0") && hi<=addr("192.169.0.0")))) exit 2
 if (overlap(endpoint "/32") || overlap(wgnet)) exit 3
}
$3=="inet" && $2!="dltap0" && overlap($4) {exit 3}
' addresses || {
    rc=$?
    if [ "$rc" = 2 ]; then fail "仅支持家庭私有 IPv4 网段"; fi
    fail "家庭网段与当前网络或隧道地址重叠，请切换网络"
}
if [ -f lease ]; then
    # Stage the entire renewal. Only the supervisor changes a live policy,
    # so an APPLY can never see a new address with the previous gateway.
    echo "$now $options" > renewed.tmp
    mv renewed.tmp renewed
    exit 0
fi
ip -4 addr add "$ip/$prefix" dev dltap0 noprefixroute || fail "无法设置 TAP 地址"
ip -4 route add "$cidr" dev dltap0 src "$ip" table 41980 || fail "无法加入家庭路由"
echo "$cidr" > requested
ip -4 rule add pref 8842 iif lo to "$cidr" lookup 41980 || fail "无法配置家庭分流"
echo "$options" > dhcp-options
echo "$now" > lease.new
mv lease.new lease
