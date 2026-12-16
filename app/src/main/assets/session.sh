#!/system/bin/sh
# Read validated fields from the private stdin pipe. Never pass the private key in argv.
set -eu
umask 077
fail() { echo "ERROR $*"; exit 1; }
[ "$(id -u)" = 0 ] || fail "未取得 Root，请在 KernelSU 授权 Droid LAN"
B=
for path in /data/adb/ksu/bin/busybox /data/adb/magisk/busybox /data/adb/ap/bin/busybox; do
    if [ -x "$path" ]; then B=$path; break; fi
done
[ -n "$B" ] || fail "未找到带 udhcpc 的 BusyBox"
PATH=/system/bin:/system/xbin
export PATH
read -r dir
read -r mode
wg=$dir/libwg.so
vx=$dir/libvxlan.so
routebin=$dir/libdroute.so
[ -x "$wg" ] && [ -x "$vx" ] && [ -x "$routebin" ] || fail "无法访问安装包的 arm64 工具"
[ -c /dev/tun ] || [ -c /dev/net/tun ] || fail "设备缺少 TUN/TAP"
"$B" --list | grep -qx udhcpc || fail "缺少 udhcpc"
"$wg" --version >/dev/null && "$vx" --selftest >/dev/null || fail "原生组件自检失败"
echo "LOG Root · TAP · udhcpc · ARM64 自检通过"
if [ "$mode" = check ]; then
    [ -d /sys/module/wireguard ] || fail "未检测到 WireGuard 模块"
    echo "CHECKED"
    exit 0
fi
bridge=0
owner=
case "$mode" in
    repair) read -r mac ;;
    start) ;;
    start-bridge) bridge=1 ;;
    start-bridge-local)
        read -r owner
        case "$owner" in ''|*[!0-9:]*|:*|*:|*:*:*) fail "专用热点身份无效";; *:*) bridge=1;; *) fail "未取得专用热点预约";; esac ;;
    *) fail "未知连接模式" ;;
esac
if [ "$mode" != repair ]; then
    read -r local peer host port pub vni udp mtu mac policyMode lan mdns ssdp broadcast multicast wgnet resolver uplink dnsMode customDns
    read -r secret
fi
W=dlwg0
T=dltap0
D=$("$B" mktemp -d /data/adb/droidlan.XXXXXXXX) || fail "无法创建会话目录"
cd "$D"
owned=0
wrule=0
dns_rule() {
    # The DNS relay runs as root. Its upstream sockets must not be redirected again.
    iptables -w "${3:-2}" -t nat "$1" OUTPUT -p "$2" --dport 53 ! -d 127.0.0.0/8 -m owner ! --uid-owner 0 -j REDIRECT --to-ports "$dnsPort"
}
remove_dns() {
    dns_rule -D "$1" && return 0
    # xtables returns 4 on lock contention. Retry once, never flush unrelated rules.
    if [ "$?" = 4 ] && dns_rule -D "$1" 1; then return 0; fi
    echo "CLEANUP_ERROR 未能移除 $1 DNS 重定向（端口 $dnsPort）"
    return 1
}
# Keep the same UDP redirect port across policy updates. Conntrack may
# otherwise continue sending a reused client port to the previous resolver.
redirect_start() {
    "$routebin" --redirect </dev/null >dns4-log 2>&1 &
    dns4pid=$!
    j=0
    while [ ! -s dns4-ready ]; do
        kill -0 "$dns4pid" 2>/dev/null || return 1
        j=$((j+1)); [ "$j" -lt 40 ] || return 1
        "$B" usleep 50000
    done
    read -r dnsPort < dns4-ready
    for proto in udp tcp; do
        : > "dns4-$proto"
        if ! dns_rule -I "$proto"; then
            rm -f "dns4-$proto"
            issue="系统不支持 $proto DNS 分流"
            return 1
        fi
    done
}
dns4_stop() {
    for proto in tcp udp; do
        if [ -f "dns4-$proto" ]; then
            remove_dns "$proto" && rm -f "dns4-$proto"
        fi
    done
    transparent_stop 4
    rm -f dns-port
}
# This route is visible to the home DNS socket bound to the TAP. It does
# not change the Android default network, even with a public DHCP resolver.
smart4_start() {
    if [ "$1" = "-" ]; then smart4_stop; return; fi
    if [ ! -f smart4 ]; then
        [ -z "$(ip -4 route show table 41983 2>/dev/null)" ] || return 1
        if ip -4 rule show | grep -Eq 'lookup 41983([[:space:]]|$)'; then return 1; fi
    fi
    : > smart4
    ip -4 route replace default via "$1" dev dltap0 onlink proto 198 table 41983 || return 1
    if [ ! -f smart4-rule ]; then
        : > smart4-rule
        if ! ip -4 rule add pref 8843 iif lo oif dltap0 uidrange 0-0 lookup 41983; then
            rm -f smart4-rule
            smart4_stop || fail "无法还原家庭 DNS 出口"
            return 1
        fi
    fi
}
# A gateway may disappear on renewal. Keep only failed operations for EXIT.
smart4_stop() {
    if [ -f smart4-rule ]; then
        if ip -4 rule del pref 8843 iif lo oif dltap0 uidrange 0-0 lookup 41983 2>/dev/null ||
           { rules4=$(ip -4 rule show) && ! printf '%s\n' "$rules4" | grep '^8843:' | grep -q 'lookup 41983'; }; then
            rm -f smart4-rule
        else
            echo "CLEANUP_ERROR 未能移除家庭 DNS 出口规则"
        fi
    fi
    if [ -f smart4 ]; then
        if ip -4 route del default dev dltap0 table 41983 proto 198 2>/dev/null ||
           { remaining=$(ip -4 route show table all proto 198) && ! printf '%s\n' "$remaining" | grep '^default .* table 41983 ' | grep -Fq 'dev dltap0 '; }; then
            rm -f smart4
        else
            echo "CLEANUP_ERROR 未能移除家庭 DNS 路由 41983"
        fi
    fi
    [ ! -f smart4 ] && [ ! -f smart4-rule ]
}
# Route queries and local transparent replies through lo. No NAT state
# survives a disconnect. Source port 53 alone never selects another link.
transparent_stop() {
    for proto in tcp udp; do
        if [ "$1" = 6 ] && [ -f "dns6-deny-$proto" ]; then
            ip -6 rule del pref 8841 iif lo uidrange 1-4294967294 ipproto "$proto" dport 53 unreachable 2>/dev/null ||
                echo "CLEANUP_ERROR 未能移除 $proto IPv6 DNS 出口限制"
            rm -f "dns6-deny-$proto"
        fi
        if [ -f "dns$1-$proto-rule" ]; then
            ip "-$1" rule del pref 8840 iif lo uidrange 1-4294967294 ipproto "$proto" dport 53 lookup 41985 2>/dev/null ||
                echo "CLEANUP_ERROR 未能移除 $proto IPv$1 DNS 规则"
            rm -f "dns$1-$proto-rule"
        fi
        if [ -f "dns$1-return-$proto" ]; then
            ip "-$1" rule del pref 8840 iif lo oif lo ipproto "$proto" sport 53 lookup 41985 2>/dev/null ||
                echo "CLEANUP_ERROR 未能移除 $proto IPv$1 DNS 回包规则"
            rm -f "dns$1-return-$proto"
        fi
    done
    if [ -f "dns$1-table" ]; then
        ip "-$1" route del local default dev lo table 41985 proto 198 2>/dev/null || echo "CLEANUP_ERROR 未能移除 IPv$1 DNS 路由"
        rm -f "dns$1-table"
    fi
    if [ "$1" = 4 ]; then relayPid=${dns4pid:-}; dns4pid=; else relayPid=${dns6pid:-}; dns6pid=; fi
    if [ -n "$relayPid" ]; then
        kill "$relayPid" 2>/dev/null || :
        wait "$relayPid" 2>/dev/null || :
    fi
    rm -f "dns$1-ready"
}
transparent_start() {
    [ -z "$(ip "-$1" route show table 41985 2>/dev/null)" ] || return 1
    if [ "$1" = 6 ] && ip -6 rule show | grep -q '^8841:'; then return 1; fi
    if ip "-$1" rule show | grep -Eq '^8840:|lookup 41985([[:space:]]|$)'; then return 1; fi
    "$routebin" "--dns$1" </dev/null > "dns$1-log" 2>&1 &
    relayPid=$!
    if [ "$1" = 4 ]; then dns4pid=$relayPid; else dns6pid=$relayPid; fi
    j=0
    while [ ! -s "dns$1-ready" ]; do
        kill -0 "$relayPid" 2>/dev/null || return 1
        j=$((j+1)); [ "$j" -lt 40 ] || return 1
        "$B" usleep 50000
    done
    : > "dns$1-table"
    # IPv4 would otherwise select the remote DNS server as the client's
    # source on a local wildcard route. Keep it independent of DHCP renewals.
    preferred=
    if [ "$1" = 4 ]; then preferred="src 127.0.0.1"; fi
    if ! ip "-$1" route add local default dev lo $preferred table 41985 proto 198 2>/dev/null; then rm -f "dns$1-table"; return 1; fi
    for proto in udp tcp; do
        : > "dns$1-return-$proto"
        if ! ip "-$1" rule add pref 8840 iif lo oif lo ipproto "$proto" sport 53 lookup 41985 2>/dev/null; then
            rm -f "dns$1-return-$proto"
            return 1
        fi
        : > "dns$1-$proto-rule"
        if ! ip "-$1" rule add pref 8840 iif lo uidrange 1-4294967294 ipproto "$proto" dport 53 lookup 41985 2>/dev/null; then
            rm -f "dns$1-$proto-rule"
            return 1
        fi
        if [ "$1" = 6 ]; then
            # A socket bound to a physical device can reject the loopback route.
            : > "dns6-deny-$proto"
            if ! ip -6 rule add pref 8841 iif lo uidrange 1-4294967294 ipproto "$proto" dport 53 unreachable 2>/dev/null; then
                rm -f "dns6-deny-$proto"
                return 1
            fi
        fi
    done
}
# On IPv4 a device-bound socket may synthesize a direct route even after
# an unreachable rule. Protect non-loopback output with a session-owned
# filter chain. This also works for the IPv6 fallback without xt_comment or NAT.
dns_filter() {
    if [ "$1" = 4 ]; then shift; iptables -w 2 -t filter "$@"
    else shift; ip6tables -w 2 -t filter "$@"; fi
}
dns_protect() {
    chain="DLAN$1_$$"
    : > "$chain"
    if ! dns_filter "$1" -N "$chain"; then rm -f "$chain"; return 1; fi
    for proto in udp tcp; do
        dns_filter "$1" -A "$chain" -p "$proto" --dport 53 -j REJECT || return 1
    done
    if [ "$1" = 4 ]; then
        # Never send a cached home proxy address out a pinned physical network.
        dns_filter 4 -A "$chain" -o dlwg0 -j RETURN || return 1
        dns_filter 4 -A "$chain" -d 198.18.0.0/15 ! -o dltap0 -j REJECT || return 1
    fi
    : > "$chain-jump"
    if ! dns_filter "$1" -I OUTPUT ! -o lo -m owner ! --uid-owner 0 -j "$chain"; then
        rm -f "$chain-jump"
        return 1
    fi
}
dns_unprotect() {
    chain="DLAN$1_${sessionPid:-$$}"
    [ -f "$chain" ] || return 0
    if [ -f "$chain-jump" ]; then
        dns_filter "$1" -D OUTPUT ! -o lo -m owner ! --uid-owner 0 -j "$chain" 2>/dev/null ||
        dns_filter "$1" -D OUTPUT ! -o lo -m owner ! --uid-owner 0 -j "$chain" 2>/dev/null ||
            echo "CLEANUP_ERROR 未能移除 IPv$1 DNS 出口规则"
        rm -f "$chain-jump"
    fi
    dns_filter "$1" -F "$chain" && dns_filter "$1" -X "$chain" ||
        echo "CLEANUP_ERROR 未能清理 IPv$1 DNS 过滤链"
    rm -f "$chain"
}
dns6_block() {
    transparent_stop 6
    dns_protect 6 || return 1
    echo "DNS6 blocked"
    echo "LOG 此系统无法转发 IPv6 DNS，已阻止普通 IPv6 DNS 绕行"
}
# Apply only to locally originated app traffic. The IPv4 WireGuard
# underlay, system processes, local/ULA and multicast traffic stay intact.
guard6_stop() {
    [ -f guard6-rules ] || return 0
    : > guard6-left
    while read -r prefix; do
        if ! ip -6 rule del pref 8845 iif lo uidrange 10000-4294967294 to "$prefix" unreachable 2>/dev/null; then
            if rules6=$(ip -6 rule show) && ! printf '%s\n' "$rules6" | grep '^8845:' | grep -Fq "to $prefix "; then continue; fi
            echo "CLEANUP_ERROR 未能移除公网 IPv6 限制 $prefix"
            echo "$prefix" >> guard6-left
        fi
    done < guard6-rules
    if [ -s guard6-left ]; then mv guard6-left guard6-rules; return 1; fi
    rm -f guard6-rules guard6-left
}
guard6_start() {
    [ ! -f guard6-rules ] || return 0
    if ip -6 rule show | grep -q '^8845:'; then return 1; fi
    # An unreachable route in a separate table can be ignored when a socket
    # pins its output interface. Use a terminal rule on the destination instead.
    for prefix in 2000::/3 64:ff9b::/96 64:ff9b:1::/48; do
        echo "$prefix" >> guard6-rules
        if ! ip -6 rule add pref 8845 iif lo uidrange 10000-4294967294 to "$prefix" unreachable; then
            "$B" sed -i '$d' guard6-rules
            guard6_stop || fail "无法还原 IPv6 限制"
            return 1
        fi
    done
}
# Only a directory we created can own a process and a policy rule.
# Record each operation before issuing it so TERM cannot skip a successful install.
retire() {
    [ -d "$1" ] || return 0
    failed=0
    if [ -f "$1/lookup" ]; then
        if ip -4 rule del pref 8844 iif lo lookup "$1" 2>/dev/null ||
           { rules4=$(ip -4 rule show) && ! printf '%s\n' "$rules4" | grep '^8844:' | grep -Eq "lookup $1([[:space:]]|$)"; }; then
            rm -f "$1/lookup"
        else
            echo "CLEANUP_ERROR 未能移除分流规则 8844（表 $1）"
            failed=1
        fi
    fi
    if [ -f "$1/pid" ] && [ -z "${recovering:-}" ]; then
        read -r oldPid < "$1/pid"
        kill "$oldPid" 2>/dev/null || :
        wait "$oldPid" 2>/dev/null || :
        rm -f "$1/pid"
    fi
    if ! ip -4 route flush table "$1" proto 198 2>/dev/null; then
        # An empty policy can have no kernel table at all.
        if ! remaining=$(ip -4 route show table all proto 198) ||
           printf '%s\n' "$remaining" | grep -Eq " table $1([[:space:]]|$)"; then
            echo "CLEANUP_ERROR 未能清空分流表 $1"
            failed=1
        fi
    fi
    [ "$failed" = 0 ] || return 1
    rm -rf "$1"
}
isolate_hotspot() {
    [ -n "${hp:-}" ] || return 0
    : > hotspot-hold
    rm -f hotspot-on
    j=0
    while [ ! -e hotspot-quiet ] && kill -0 "$hp" 2>/dev/null; do
        j=$((j+1))
        if [ "$j" -gt 25 ]; then
            kill -KILL "$hp" 2>/dev/null || :
            break
        fi
        "$B" usleep 40000
    done
}
release_network() {
    isolate_hotspot
    transparent_stop 6
    dns_unprotect 6
    dns4_stop
    dns_unprotect 4
    guard6_stop
    smart4_stop
    retire 41981
    retire 41982
    if [ -n "${dh:-}" ]; then kill "$dh" 2>/dev/null; wait "$dh" 2>/dev/null; fi
    for ownedRule in requested next-requested; do
        if [ -f "$ownedRule" ]; then
            if ip -4 rule del pref 8842 iif lo to "$(cat "$ownedRule")" lookup 41980 2>/dev/null ||
               { rules4=$(ip -4 rule show) && ! printf '%s\n' "$rules4" | grep '^8842:' | grep -q 'lookup 41980'; }; then
                rm -f "$ownedRule"
            else
                echo "CLEANUP_ERROR 未能移除 DHCP 网段路由规则"
            fi
        fi
    done
    if [ -n "${vp:-}" ]; then kill "$vp" 2>/dev/null; wait "$vp" 2>/dev/null; fi
    if [ "$wrule" = 1 ] && ! ip -4 rule del pref 8841 to "$wgnet" lookup 41980 2>/dev/null; then
        if ! rules4=$(ip -4 rule show) || printf '%s\n' "$rules4" | grep '^8841:' | grep -q 'lookup 41980'; then
            echo "CLEANUP_ERROR 未能移除 WireGuard 路由规则"
        fi
    fi
    if [ "$owned" = 1 ] && ! ip link del "$W" 2>/dev/null && [ -e "/sys/class/net/$W" ]; then
        echo "CLEANUP_ERROR 未能删除 WireGuard 接口"
    fi
    if [ -n "${hp:-}" ]; then
        # On an unexpected loss, don't silently expose existing guests to
        # Android tethering. Keep the radio quarantine until STOP / app EOF.
        if [ -s hotspot-guard ] && [ ! -e stopping ]; then
            echo "HOTSPOT_LOST"
            while [ ! -e stopping ] && kill -0 "$watcher" 2>/dev/null; do
                "$B" usleep 150000
            done
        fi
        kill "$hp" 2>/dev/null
        wait "$hp" 2>/dev/null
    fi
    if [ -f hotspot-guard ] || [ -f hotspot-owner ]; then
        "$routebin" --hotspot-clean </dev/null 2>/dev/null || echo "CLEANUP_ERROR 未能完整撤销热点隔离，请关闭热点并检查接口"
    fi
    if [ -n "${watcher:-}" ]; then kill "$watcher" 2>/dev/null || :; fi
}
cleanup() {
    trap - EXIT
    trap '' HUP INT TERM PIPE
    set +e
    release_network
    cd /
    if [ ! -f "$D/hotspot-guard" ] && [ ! -f "$D/hotspot-owner" ] &&
       [ ! -d "$D/41981" ] && [ ! -d "$D/41982" ] &&
       [ ! -f "$D/guard6-rules" ] && [ ! -f "$D/smart4-rule" ] && [ ! -f "$D/smart4" ] &&
       [ ! -f "$D/requested" ] && [ ! -f "$D/next-requested" ] &&
       { [ ! -f "$D/wg-index" ] || [ ! -e "/sys/class/net/$W" ]; }; then
        rm -rf "$D"
    fi
    echo CLOSED
}
recover_session() (
    cd "$1" || exit 1
    read -r sessionPid boot < supervisor || exit 1
    recovering=1
    # Reap only our pinned helpers. Never signal PIDs read from stale files.
    "$routebin" --drain-session </dev/null || exit 1
    if [ -s wg-index ] && [ -e "/sys/class/net/$W" ]; then
        [ "$(cat wg-index)" = "$(cat "/sys/class/net/$W/ifindex")" ] && "$wg" show "$W" public-key >/dev/null || exit 1
        owned=1
    fi
    if [ -f wg-rule ]; then read -r wgnet < wgnet || exit 1; wrule=1; fi
    if [ -f dns4-udp ] || [ -f dns4-tcp ]; then read -r dnsPort < dns4-ready || exit 1; fi
    set +e
    release_network > recovery-log
    if grep -q '^CLEANUP_ERROR' recovery-log; then cat recovery-log; exit 1; fi
    cd /
    rm -rf "$1"
)

trap cleanup EXIT
trap 'exit 0' HUP INT TERM PIPE
# Wait briefly for a normal disconnect. A live supervisor is never evicted.
attempt=0
until "$routebin" --claim-session "$$" > stale 2> claim-error; do
    attempt=$((attempt+1))
    [ "$attempt" -lt 9 ] || fail "无法接管接口 · $(head -n 1 claim-error)"
    "$B" usleep 250000
done
while read -r previous; do
    echo "STEP 正在清理上次中断的连接"
    recover_session "$previous" || fail "旧连接未能清理，请关闭热点并查看日志"
    echo "LOG 已清理 Droid LAN 中断会话"
done < stale
# 0.9.11 and earlier could lose the APK path before --hotspot-clean.
# Require our random alias, the selected handset MAC and an empty bridge.
if [ -d "/sys/class/net/$T/bridge" ] && aliasTag=$(cat "/sys/class/net/$T/ifalias") && [ ! -e "/sys/class/net/$W" ] &&
   [ ! -e /sys/class/net/dlvx0 ] && [ ! -e /sys/class/net/dlap0 ] &&
   [ "$(cat "/sys/class/net/$T/address")" = "$mac" ] &&
   echo "$aliasTag" | grep -Eq '^droidlan-[0-9a-f]{24}$' &&
   members=$(ls -A "/sys/class/net/$T/brif") && [ -z "$members" ]; then
    printf '%s' "$aliasTag" > hotspot-owner
    "$routebin" --hotspot-clean </dev/null || fail "无法清理旧版热点网桥"
    echo "LOG 已清理旧版 Droid LAN 空网桥"
fi
for dev in "$W" "$T"; do
    [ ! -e "/sys/class/net/$dev" ] || fail "接口 $dev 已占用，无法确认归属。请先断开旧连接，仍未恢复可重启设备"
done
[ -z "$(ip -4 route show table 41980 2>/dev/null)" ] || fail "路由表 41980 已被占用"
[ -z "$(ip -4 route show table 41981 2>/dev/null)" ] || fail "路由表 41981 已被占用"
if ip -4 rule show | grep -Eq '^884[1234]:|lookup 4198[01]([[:space:]]|$)'; then fail "路由规则冲突"; fi
if [ "$mode" = repair ]; then echo REPAIRED; exit 0; fi
echo "$host" > endpoint
echo "$wgnet" > wgnet
echo "$B" > busybox-path
receive_rules() {
    case "$1" in
        white|black)
            row=
            while read -r row; do
                [ "$row" = "." ] && break
                printf '%s\n' "$row"
            done > "$2"
            [ "$row" = "." ]
            ;;
        *) return 0;;
    esac
}
case "$policyMode" in
    white|black)
        echo RULES
        receive_rules "$policyMode" rules.b64 && "$B" base64 -d rules.b64 > rules || fail "无法载入规则集"
        ;;
    global|home) ;;
    *) fail "未知分流模式";;
esac
cat > hook <<'DROID_LEASE'
__HOOK__
DROID_LEASE
chmod 700 hook
echo SESSION
echo "STEP 正在建立 WireGuard"
[ "$host" != "$peer" ] && [ "$host" != "$local" ] || fail "端点与隧道地址冲突"
ip link add "$W" type wireguard || fail "无法创建 WireGuard"
owned=1
cat "/sys/class/net/$W/ifindex" > wg-index || fail "无法记录隧道接口身份"
# Only numeric IPv4 endpoints reach the statically linked wg binary.
printf '%s\n' "$secret" | "$wg" set "$W" private-key /dev/stdin peer "$pub" endpoint "$host:$port" allowed-ips "$wgnet" persistent-keepalive 25 2>/dev/null || fail "WireGuard 配置失败，请检查密钥"
unset secret
ip addr add "$local/32" dev "$W" || fail "无法配置隧道地址"
ip link set "$W" mtu 1420 up || fail "无法启用隧道"
ip -4 route add "$wgnet" dev "$W" src "$local" table 41980 || fail "隧道路由失败"
: > wg-rule
ip -4 rule add pref 8841 to "$wgnet" lookup 41980 || { rm -f wg-rule; fail "无法配置对端路由"; }
wrule=1
portName=$T
portMtu=$mtu
portMac=$mac
if [ "$bridge" = 1 ]; then
    [ ! -e /sys/class/net/dlvx0 ] && [ ! -e /sys/class/net/dlap0 ] || fail "热点桥接端口已被占用"
    portName=dlvx0
    portMtu=1500
    # A bridge member must not take the handset's DHCP identity.
    case "$mac" in 06:*) portMac="0a:${mac#*:}";; *) portMac="06:${mac#*:}";; esac
fi
"$vx" "$portName" "$W" "$local" "$peer" "$vni" "$udp" "$portMtu" "$portMac" > status 2> vx-error </dev/null &
vp=$!
# If the app dies or requests disconnect, its stdin pipe closes.
exec 3<&0
# The app sends one complete, acknowledged update at a time. EOF still requests STOP.
watch_pipe() {
    while read -r verb mode flags; do
        [ "$verb" = APPLY ] || break
        receive_rules "$mode" incoming.b64 || break
        printf '%s %s\n' "$mode" "$flags" > request.tmp || break
        mv request.tmp request || break
    done <&3
    : > stopping
    kill -TERM "$1" 2>/dev/null || :
}
watch_pipe "$$" </dev/null &
watcher=$!
i=0
until grep -qs '^READY' status; do
    kill -0 "$vp" 2>/dev/null || fail "TAP 创建失败 $(cat vx-error)"
    i=$((i+1)); [ "$i" -lt 40 ] || fail "TAP 启动超时"
    "$B" usleep 100000
done
if [ "$bridge" = 1 ]; then
    echo "STEP 正在准备热点桥接"
    if [ -n "$owner" ]; then
        "$routebin" --hotspot-local "$mac" "$mtu" 3<&- 2>hotspot-error <<OWNER &
$owner
OWNER
    else
        "$routebin" --hotspot "$mac" "$mtu" </dev/null 3<&- 2>hotspot-error &
    fi
    hp=$!
    i=0
    until [ -s hotspot-ready ]; do
        kill -0 "$hp" 2>/dev/null || fail "热点网桥初始化失败 $(head -n 1 hotspot-error)"
        i=$((i+1)); [ "$i" -lt 40 ] || fail "热点网桥启动超时"
        "$B" usleep 100000
    done
fi
# IPv4 only. Do not accept router advertisements on either private interface.
for dev in "$T" "$W"; do
    f=/proc/sys/net/ipv6/conf/$dev/disable_ipv6
    if [ -f "$f" ]; then echo 1 > "$f"; fi
done
echo "STEP 等待 WireGuard 握手"
echo "LOG VXLAN 已启动 · VNI $vni · UDP $udp"
"$B" udhcpc -f -n -B -R -O 15 -O 119 -t 8 -T 3 -i "$T" -s "$D/hook" </dev/null > dhcp-log 2>&1 &
dh=$!
start=$(date +%s)
connected=0
handshake=0
active=
# Build the complete replacement out of sight. Fixed addresses and WG/VXLAN
# processes live outside the policy slots and survive every successful switch.
start_routes() {
    next=41981
    if [ "$active" = 41981 ]; then next=41982; fi
    issue="备用路由表 $next 已被占用"
    if [ -n "$(ip -4 route show table "$next" 2>/dev/null)" ] ||
       ip -4 rule show | grep -Eq "lookup $next([[:space:]]|$)"; then return 1; fi
    issue="无法准备分流配置"
    mkdir "$next" || return 1
    read -r leased home < lease
    read -r gateway dnsList mask homeZones < dhcp-options
    echo "$policyMode $lan $mdns $ssdp $broadcast $multicast $host $leased $gateway ${resolver} $dnsList $wgnet ${uplink:--} ${dnsMode:-follow} ${customDns:--} ${refresh:-keep} $homeZones" > "$next/policy" || return 1
    case "$policyMode" in
        black|white) mv rules "$next/rules" || return 1;;
    esac
    (
        cd "$next" || exit 1
        if [ "$next" = 41982 ]; then exec "$routebin" --alternate; fi
        exec "$routebin"
    ) </dev/null >"$next/route-log" 2>&1 &
    pid=$!
    echo "$pid" > "$next/pid"
    i=0
    while [ ! -s "$next/ready" ]; do
        if ! kill -0 "$pid" 2>/dev/null; then
            issue="分流启动失败 $("$B" head -c 200 "$next/route-log")"
            return 1
        fi
        i=$((i+1))
        if [ "$i" -ge 150 ]; then issue="分流准备超时"; return 1; fi
        "$B" usleep 100000
    done
    read -r relayPort cnCount domainCount skipped safeGateway < "$next/ready"
    echo "$relayPort" > dns-port.tmp || return 1
    if [ -z "$active" ]; then
        issue="无法建立本机 DNS 转发"
        cp dns-port.tmp dns-port || return 1
        if ! transparent_start 4; then
            transparent_stop 4
            redirect_start || return 1
            echo "LOG IPv4 DNS 使用兼容重定向"
        fi
        issue="无法阻止应用绑定其他接口绕过 DNS"
        dns_protect 4 || return 1
        if transparent_start 6; then
            echo "DNS6 1"
        else
            issue="无法接管或阻止普通 IPv6 DNS，已停止连接"
            dns6_block || return 1
        fi
    fi
    issue="无法建立家庭 DNS 出口"
    smart4_start "$safeGateway" || return 1
    kill -0 "$pid" 2>/dev/null || return 1
    addedGuard=0
    if [ "$policyMode" = global ] && [ ! -f guard6-rules ]; then
        issue="无法启用全局模式的公网 IPv6 限制"
        guard6_start || return 1
        addedGuard=1
    fi
    issue="添加分流规则失败"
    if ! printf '%s\n' "$next" > "$next/lookup" || ! ip -4 rule add pref 8844 iif lo lookup "$next"; then
        rm -f "$next/lookup"
        if [ "$addedGuard" = 1 ]; then guard6_stop || fail "无法还原 IPv6 限制"; fi
        return 1
    fi
    mv dns-port.tmp dns-port || fail "无法切换 DNS 转发"
    # Do not leave a gap with no policy during the hand-off.
    if [ -n "$active" ]; then retire "$active" || fail "旧分流清理失败"; fi
    active=$next
    rp=$pid
    if [ "$policyMode" = global ]; then
        echo "IPV6 limited"
    else
        guard6_stop || fail "无法还原公网 IPv6"
        echo "IPV6 open"
    fi
    previousHealth=-
    report_dns
    if [ "$policyMode" = black ]; then
        echo "LOG GFWList · $domainCount 个域名，跳过 $skipped 条非域名规则"
    elif [ "$policyMode" = white ]; then
        echo "LOG chnroutes2 · $cnCount 个直连网段"
    fi
    echo "LOG WireGuard $wgnet · DHCP $home · 家庭网关 $gateway"
}
report_dns() {
    health=
    if [ -s "$active/health" ]; then read -r health < "$active/health" || :; fi
    if [ "$health" != "$previousHealth" ]; then
        echo "DNSWARN ${health:--}"
        previousHealth=$health
    fi
}
apply_routes() {
    read -r policyMode lan mdns ssdp broadcast multicast resolver uplink dnsMode customDns refresh < request
    rm -f request
    case "$policyMode" in
        white|black)
            if ! "$B" base64 -d incoming.b64 > rules; then
                echo "REJECT 无法载入规则集"; return
            fi;;
        global|home) ;;
        *) echo "REJECT 未知分流模式"; return;;
    esac
    if start_routes; then
        echo APPLIED
    else
        retire "$next" || fail "备用分流清理失败"
        echo "REJECT $issue"
    fi
}
renew_routes() {
    mv renewed renewal
    read -r oldAddress oldHome < lease
    read -r newAddress newHome options < renewal
    if [ "$oldAddress" != "$newAddress" ]; then
        # The TAP belongs to this session only. When both IPs share a
        # subnet, keep the new address after retiring the old primary.
        if [ "$newHome" = "$oldHome" ]; then
            echo 1 > "/proc/sys/net/ipv4/conf/$T/promote_secondaries" || fail "无法更新家庭 IP"
        fi
        ip -4 addr add "$newAddress" dev "$T" noprefixroute || fail "无法添加续租地址"
        ip -4 route replace "$newHome" dev "$T" src "${newAddress%/*}" table 41980 || fail "无法更新家庭路由"
        if [ "$oldHome" != "$newHome" ]; then
            echo "$newHome" > next-requested
            ip -4 rule add pref 8842 iif lo to "$newHome" lookup 41980 || fail "无法应用续租网段"
        fi
    fi
    echo "$newAddress $newHome" > lease.new
    mv lease.new lease
    echo "$options" > dhcp-options
    read -r policyMode lan mdns ssdp broadcast multicast _ _ _ resolver _ _ uplink dnsMode customDns _ < "$active/policy"
    refresh=fresh
    if [ -f "$active/rules" ]; then cp "$active/rules" rules; fi
    start_routes || fail "DHCP 续租后无法应用分流 · $issue"
    if [ "$oldHome" != "$newHome" ]; then
        ip -4 rule del pref 8842 iif lo to "$oldHome" lookup 41980 || fail "无法清理旧租约规则"
        mv next-requested requested
        ip -4 route del "$oldHome" dev "$T" table 41980 || fail "无法清理旧家庭网段"
    fi
    if [ "$oldAddress" != "$newAddress" ]; then
        ip -4 addr del "$oldAddress" dev "$T" || fail "无法移除旧租约地址"
    fi
    echo "RENEW $leased $home $gateway $dnsList $mask"
}
while :; do
    if [ -n "${hp:-}" ] && ! kill -0 "$hp" 2>/dev/null; then fail "热点桥接进程意外结束"; fi
    [ ! -s error ] || fail "$(cat error)"
    kill -0 "$vp" 2>/dev/null || fail "VXLAN 转发已停止 $(cat vx-error)"
    now=$(date +%s)
    last=$("$wg" show "$W" latest-handshakes | "$B" awk 'NR==1 {print $2}')
    if [ "${last:-0}" -gt 0 ]; then
        if [ "$handshake" = 0 ]; then
            echo "STEP 正在获取 DHCP 地址"
            handshake=1
        fi
        [ $((now-last)) -lt 200 ] || fail "WireGuard 握手已过期"
    fi
    if [ -s lease ]; then
        if [ "$connected" = 0 ]; then
            echo "STEP 正在应用分流规则"
            start_routes || fail "$issue"
            echo "LEASE $leased $home $gateway $dnsList $mask"
            connected=1
            if [ "$bridge" = 1 ]; then : > hotspot-on; fi
        fi
        if [ -f renewed ]; then renew_routes; fi
        if [ -s request ]; then apply_routes; fi
        if [ -n "${dns6pid:-}" ] && ! kill -0 "$dns6pid" 2>/dev/null; then
            dns6_block || fail "IPv6 DNS 转发已停止，无法阻止绕行"
        fi
        kill -0 "$dns4pid" 2>/dev/null || fail "本机 DNS 转发已停止，请重新连接"
        report_dns
        kill -0 "$rp" 2>/dev/null || fail "分流服务已停止，请重新连接"
        # The bridge's own counters omit forwarded hotspot traffic. Measure
        # tunnel speed on the VXLAN TAP, preserving the handset totals.
        transport=
        if [ "$bridge" = 1 ]; then
            transport="$(cat /sys/class/net/$portName/statistics/rx_bytes) $(cat /sys/class/net/$portName/statistics/tx_bytes)"
        fi
        echo "STATS $(cat /sys/class/net/$T/statistics/rx_bytes) $(cat /sys/class/net/$T/statistics/tx_bytes) $last${transport:+ $transport}"
    elif [ $((now-start)) -ge 24 ] || ! kill -0 "$dh" 2>/dev/null; then
        [ "$handshake" = 1 ] || fail "握手超时，请核对端点、公钥和路由器 Peer"
        fail "未获得 DHCP 地址，请检查 VTEP、VNI 和网桥"
    fi
    kill -0 "$dh" 2>/dev/null || fail "DHCP 客户端已退出"
    # Wake quickly for changes without repeating the heavier health checks.
    n=0
    while [ ! -s request ] && [ "$n" -lt 5 ]; do
        "$B" usleep 200000
        n=$((n+1))
    done
done
