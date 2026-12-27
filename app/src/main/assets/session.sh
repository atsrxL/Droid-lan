#!/system/bin/sh
# Read validated fields from the private stdin pipe. Never pass the private key in argv.
set -eu
umask 077
preflight=1
fail() {
    if [ "$preflight" = 1 ]; then echo NO_SESSION; fi
    echo "ERROR $*"
    exit 1
}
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
[ -x "$wg" ] && [ -x "$routebin" ] && "$wg" --version >/dev/null || fail "无法访问 WireGuard 或会话工具"
echo "LOG Root · WireGuard 自检通过"
check_vx_tools() {
    issue="设备缺少 TUN/TAP"
    [ -c /dev/tun ] || [ -c /dev/net/tun ] || return 1
    issue="缺少 udhcpc"
    "$B" --list | grep -qx udhcpc || return 1
    issue="VXLAN 原生组件自检失败"
    [ -x "$vx" ] && "$vx" --selftest >/dev/null || return 1
    echo "LOG VXLAN · udhcpc 自检通过"
}
if [ "$mode" = check ]; then
    check_vx_tools || fail "$issue"
    [ -d /sys/module/wireguard ] || fail "未检测到 WireGuard 模块"
    echo "CHECKED"
    exit 0
fi
bridge=0
rebindLimit=24
wgRanges=
owner=
mac=
case "$mode" in
    repair) read -r mac ;;
    start|start-wg) ;;
    start-bridge) bridge=1 ;;
    start-bridge-local)
        rebindLimit=60
        read -r owner
        case "$owner" in ''|*[!0-9:]*|:*|*:|*:*:*) fail "专用热点身份无效";; *:*) bridge=1;; *) fail "未取得专用热点预约";; esac ;;
    *) fail "未知连接模式" ;;
esac
if [ "$mode" != repair ]; then
    if [ "$mode" = start-wg ]; then
        read -r local peer host port pub wgnet wgRanges
    else
        read -r local peer host port pub vni udp mtu mac wgnet
    fi
    read -r secret
fi
W=dlwg0
T=dltap0
D=$("$B" mktemp -d /data/adb/droidlan.XXXXXXXX) || fail "无法创建会话目录"
cd "$D"
owned=0

# Keep in sync with dnsUpstreamMark in dns6.go. Android's resolver also
# creates uid 0 sockets, so exempt only the relay's marked TAP traffic.
dnsMark=0x444c0000
# Android dnsmasq (AID_DNS) explicitly selects LOCAL_NET_ID (99).
# Match the netId and explicit-selection bit, ignoring permission bits.
tetherMark=0x10063/0x1ffff
# A framework restart can reset only some netd chains and policy rules.
# Delete by exact specification. Accept a missing rule only after a fresh
# check of the same rule and a successful read of its containing chain.
xt_rule() {
    xt=$1 table=$2 op=$3
    shift 3
    if [ "$op" != -D ]; then "$xt" -w 2 -t "$table" "$op" "$@"; return; fi
    "$xt" -w 2 -t "$table" -D "$@" 2>/dev/null && return 0
    if [ "$?" = 4 ]; then
        "$xt" -w 1 -t "$table" -D "$@" 2>/dev/null && return 0
    fi
    "$xt" -w 2 -t "$table" -C "$@" 2>/dev/null && return 1
    [ "$?" = 1 ] && "$xt" -w 2 -t "$table" -S "$1" >/dev/null 2>&1
}
chain_gone() {
    chains=$(dns_filter "$1" -S) || return 1
    # Both the chain and any jumps to it must be absent. Some backends
    # report a missing jump target as a syntax error for -C and -D.
    ! printf '%s\n' "$chains" | grep -Fwq -- "$2"
}
policy_gone() {
    policies=$(ip "-$1" rule show) || return 1
    # Several TCP/UDP and request/reply entries can share a priority.
    ! printf '%s\n' "$policies" | grep "^$2:" | grep -Eq "${3:-.}"
}
dns_rule() {
    match="-m mark ! --mark $dnsMark"
    if [ ! -f marked-dns ]; then match="-m owner ! --uid-owner 0"; fi
    xt_rule iptables nat "$1" OUTPUT -p "$2" --dport 53 ! -d 127.0.0.0/8 $match -j REDIRECT --to-ports "$dnsPort"
}
remove_dns() {
    dns_rule -D "$1" && return 0
    echo "CLEANUP_ERROR 未能移除 $1 DNS 重定向（端口 $dnsPort）"
    return 1
}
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
            issue="系统不支持 $proto DNS 重定向"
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
}
# Route queries and local transparent replies through lo. No NAT state
# survives a disconnect. Source port 53 alone never selects another link.
transparent_stop() {
    oldUID=
    if [ ! -f marked-dns ]; then oldUID="uidrange 1-4294967294"; fi
    for proto in tcp udp; do
        if [ "$proto" = tcp ]; then number=6; else number=17; fi
        protocol="ipproto ($proto|$number) "
        if [ "$1" = 6 ] && [ -f "dns6-deny-$proto" ]; then
            if ip -6 rule del pref 8841 iif lo $oldUID ipproto "$proto" dport 53 unreachable 2>/dev/null ||
               policy_gone 6 8841 "$protocol.*dport 53 "; then
                rm -f "dns6-deny-$proto"
            else
                echo "CLEANUP_ERROR 未能移除 $proto IPv6 DNS 出口限制"
            fi
        fi
        if [ -f "dns$1-$proto-rule" ]; then
            if ip "-$1" rule del pref 8840 iif lo $oldUID ipproto "$proto" dport 53 lookup 41985 2>/dev/null ||
               policy_gone "$1" 8840 "$protocol.*dport 53 "; then
                rm -f "dns$1-$proto-rule"
            else
                echo "CLEANUP_ERROR 未能移除 $proto IPv$1 DNS 规则"
            fi
        fi
        if [ -f "dns$1-return-$proto" ]; then
            if ip "-$1" rule del pref 8840 iif lo oif lo ipproto "$proto" sport 53 lookup 41985 2>/dev/null ||
               policy_gone "$1" 8840 "$protocol.*sport 53 "; then
                rm -f "dns$1-return-$proto"
            else
                echo "CLEANUP_ERROR 未能移除 $proto IPv$1 DNS 回包规则"
            fi
        fi
    done
    if [ "$1" = 4 ] && [ -f dns4-upstream-rule ]; then
        if ip -4 rule del pref 8839 iif lo oif "$T" fwmark "$dnsMark" lookup 41981 2>/dev/null ||
           policy_gone 4 8839; then
            rm -f dns4-upstream-rule
        else
            echo "CLEANUP_ERROR 未能移除家庭 DNS 上游规则"
        fi
    fi
    if [ -f "dns$1-table" ]; then
        if ip "-$1" route del local default dev lo table 41985 proto 198 2>/dev/null ||
           { remaining=$(ip "-$1" route show table all proto 198) && ! printf '%s\n' "$remaining" | grep -q ' table 41985 '; }; then
            rm -f "dns$1-table"
        else
            echo "CLEANUP_ERROR 未能移除 IPv$1 DNS 路由"
        fi
    fi
    if [ "$1" = 4 ]; then relayPid=${dns4pid:-}; dns4pid=; else relayPid=${dns6pid:-}; dns6pid=; fi
    if [ -n "$relayPid" ]; then
        kill "$relayPid" 2>/dev/null || :
        wait "$relayPid" 2>/dev/null || :
    fi
    if [ "$1" = 6 ] || { [ ! -f dns4-udp ] && [ ! -f dns4-tcp ]; }; then rm -f "dns$1-ready"; fi
}
transparent_start() {
    [ -z "$(ip "-$1" route show table 41985 2>/dev/null)" ] || return 1
    if [ "$1" = 4 ] && ip -4 rule show | grep -q '^8839:'; then return 1; fi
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
    if [ "$1" = 4 ]; then
        : > dns4-upstream-rule
        if ! ip -4 rule add pref 8839 iif lo oif "$T" fwmark "$dnsMark" lookup 41981; then
            rm -f dns4-upstream-rule
            return 1
        fi
    fi
    for proto in udp tcp; do
        : > "dns$1-return-$proto"
        if ! ip "-$1" rule add pref 8840 iif lo oif lo ipproto "$proto" sport 53 lookup 41985 2>/dev/null; then
            rm -f "dns$1-return-$proto"
            return 1
        fi
        : > "dns$1-$proto-rule"
        if ! ip "-$1" rule add pref 8840 iif lo ipproto "$proto" dport 53 lookup 41985 2>/dev/null; then
            rm -f "dns$1-$proto-rule"
            return 1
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
tether_dns_rule() {
    # Android's ip tool may lack sport selectors. Limit lookup to the
    # tethering resolver's local sockets and never use a physical default.
    ip -4 rule "$1" pref 8843 iif lo uidrange 1052-1052 fwmark "$tetherMark" lookup main suppress_prefixlength 0
}
dns_protect() {
    chain="DLAN$1_$$"
    : > "$chain"
    if ! dns_filter "$1" -N "$chain"; then rm -f "$chain"; return 1; fi
    if [ "$1" = 4 ]; then
        dns_filter 4 -A "$chain" -o "$T" -m mark --mark "$dnsMark" -j RETURN || return 1
    fi
    for proto in udp tcp; do
        dns_filter "$1" -A "$chain" -p "$proto" --dport 53 -j REJECT || return 1
    done
    if [ "$1" = 4 ]; then
        # Preserve the existing treatment of non-DNS system traffic.
        dns_filter 4 -A "$chain" -m owner --uid-owner 0 -j RETURN || return 1
        # A socket pinned to the underlay can bypass a failed route lookup.
        # Keep transport, local DHCP and the endpoint usable, reject other leaks.
        dns_filter 4 -A "$chain" -o "$T" -j RETURN || return 1
        dns_filter 4 -A "$chain" -o "$W" -d "$peer" -j RETURN || return 1
        dns_filter 4 -A "$chain" -d "$host" -j RETURN || return 1
        dns_filter 4 -A "$chain" -p udp --sport 68 --dport 67 -j RETURN || return 1
        if [ "$bridge" = 0 ]; then
            # NetworkStack (UID 1073) binds its DHCP server to the AP.
            # Allow both broadcast and unicast replies, including renewals.
            dns_filter 4 -A "$chain" -o wlan+ -p udp --sport 67 --dport 68 -m owner --uid-owner 1073 -j RETURN || return 1
            for proto in udp tcp; do
                dns_filter 4 -A "$chain" -o wlan+ -p "$proto" --sport 53 -m owner --uid-owner 1052 -m mark --mark "$tetherMark" -j RETURN || return 1
            done
        fi
        dns_filter 4 -A "$chain" -j REJECT || return 1
    fi
    : > "$chain-jump"
    if ! dns_filter "$1" -I OUTPUT ! -o lo -j "$chain"; then
        rm -f "$chain-jump"
        return 1
    fi
}
dns_unprotect() {
    chain="DLAN$1_${sessionPid:-$$}"
    [ -f "$chain" ] || return 0
    oldOwner=
    if [ ! -f marked-dns ]; then oldOwner="-m owner ! --uid-owner 0"; fi
    if [ -f "$chain-jump" ]; then
        if [ "$1" = 4 ]; then tool=iptables; else tool=ip6tables; fi
        if xt_rule "$tool" filter -D OUTPUT ! -o lo $oldOwner -j "$chain" ||
           chain_gone "$1" "$chain"; then
            rm -f "$chain-jump"
        else
            echo "CLEANUP_ERROR 未能移除 IPv$1 DNS 出口规则"
            return 1
        fi
    fi
    if { dns_filter "$1" -F "$chain" 2>/dev/null && dns_filter "$1" -X "$chain" 2>/dev/null; } ||
       chain_gone "$1" "$chain"; then
        rm -f "$chain"
    else
        echo "CLEANUP_ERROR 未能清理 IPv$1 DNS 过滤链"
    fi
}
dns6_block() {
    transparent_stop 6
    echo "DNS6 blocked"
    echo "LOG 已阻止未接管的 IPv6 DNS 直接外发"
}
# Scoped DNS (e.g. fe80::1%wlan0) requires the original interface on
# the local route. Re-route only outgoing DNS packets, never LAN traffic.
# OUTPUT can still report the pre-MARK interface. Permit the marked
# lookup only with a final egress check on the actual output interface.
scope_guard() {
    xt_rule ip6tables mangle "$1" POSTROUTING ! -o lo -d fe80::/10 -m mark --mark 0x444c0001 -j DROP
}
scope_allow() {
    xt_rule ip6tables filter "$1" "DLAN6_${sessionPid:-$$}" -d fe80::/10 -m mark --mark 0x444c0001 -j RETURN
}
scope_mark() {
    xt_rule ip6tables mangle "$1" OUTPUT -o "$scopeDev" -d fe80::/10 -p "$2" --dport 53 -j MARK --set-mark 0x444c0001
}
scope_stop() {
    if [ -f scope-device ]; then
        read -r scopeDev < scope-device || return 1
        for proto in tcp udp; do
            [ -f "scope-$proto" ] || continue
            if scope_mark -D "$proto"; then
                rm -f "scope-$proto"
            else
                echo "CLEANUP_ERROR 未能移除链路本地 DNS 标记"
            fi
        done
        if [ -f scope-allow ]; then
            if scope_allow -D || chain_gone 6 "DLAN6_${sessionPid:-$$}"; then
                rm -f scope-allow
            else
                echo "CLEANUP_ERROR 未能移除链路本地 DNS 放行规则"
            fi
        fi
        if [ -f scope-guard ] && [ ! -f scope-allow ]; then
            if scope_guard -D; then
                rm -f scope-guard
            else
                echo "CLEANUP_ERROR 未能移除链路本地 DNS 出口限制"
            fi
        fi
        if [ -f scope-rule ]; then
            if ip -6 rule del pref 8838 iif lo fwmark 0x444c0001 lookup 41986 2>/dev/null ||
               policy_gone 6 8838 'lookup 41986'; then
                rm -f scope-rule
            else
                echo "CLEANUP_ERROR 未能移除链路本地 DNS 规则"
            fi
        fi
        if [ -f scope-route ]; then
            # A disappearing uplink also removes its local route.
            if ip -6 route del local fe80::/10 dev "$scopeDev" table 41986 proto 198 2>/dev/null ||
               { routes6=$(ip -6 route show table all proto 198) && ! printf '%s\n' "$routes6" | grep -q ' table 41986 '; }; then
                rm -f scope-route
            else
                echo "CLEANUP_ERROR 未能移除链路本地 DNS 路由"
            fi
        fi
    fi
    if [ -n "${scopePid:-}" ]; then
        kill "$scopePid" 2>/dev/null || :
        wait "$scopePid" 2>/dev/null || :
        scopePid=
    fi
    rm -f scope-ready scope-failed
    for f in scope-udp scope-tcp scope-rule scope-route scope-guard scope-allow; do [ ! -f "$f" ] || return 1; done
    rm -f scope-device
}
scope_start() {
    [ "$#" -ge 2 ] && [ "$#" -le 5 ] || return 1
    scopeDev=$1
    case "$scopeDev" in ''|lo|dlwg0|dltap0|*[!a-zA-Z0-9_.-]*) return 1;; esac
    [ -z "$(ip -6 route show table 41986 2>/dev/null)" ] || return 1
    if ip -6 rule show | grep -Eq '^8838:|lookup 41986([[:space:]]|$)'; then return 1; fi
    "$routebin" --scope "$@" </dev/null >scope-log 2>&1 &
    scopePid=$!
    j=0
    while [ ! -s scope-ready ]; do
        kill -0 "$scopePid" 2>/dev/null || return 1
        j=$((j+1)); [ "$j" -lt 40 ] || return 1
        "$B" usleep 50000
    done
    echo "$scopeDev" > scope-device
    : > scope-route
    if ! ip -6 route add local fe80::/10 dev "$scopeDev" table 41986 proto 198; then rm -f scope-route; return 1; fi
    : > scope-rule
    if ! ip -6 rule add pref 8838 iif lo fwmark 0x444c0001 lookup 41986; then rm -f scope-rule; return 1; fi
    : > scope-guard
    if ! scope_guard -I; then rm -f scope-guard; return 1; fi
    : > scope-allow
    if ! scope_allow -I; then rm -f scope-allow; return 1; fi
    for proto in udp tcp; do
        : > "scope-$proto"
        if ! scope_mark -I "$proto"; then rm -f "scope-$proto"; return 1; fi
    done
}
scope_update() {
    if [ -f scope-request ]; then
        mv scope-request scope-active-new || return 1
    elif [ "${1:-}" = resume ] && [ -s scope-active ]; then
        # A new network notification may arrive while VXLAN is starting.
        # Keep its request separate from the previous layer's saved scope.
        mv scope-active scope-active-new || return 1
    else
        return 0
    fi
    read -r requestedScope < scope-active-new || return 1
    scope_stop || return 1
    if [ "$requestedScope" = - ]; then
        echo "LOG 已清除链路本地 DNS"
    else
        case "$requestedScope" in *[!a-zA-Z0-9_:.\ -]*) return 1;; esac
        if scope_start $requestedScope; then
            echo "LOG 已接管链路本地 DNS · 使用家庭 DHCP 上游"
        else
            scope_stop || return 1
            echo "LOG 未能接管链路本地 DNS，已阻止直连"
        fi
    fi
    mv scope-active-new scope-active
}
# Only locally generated public IPv6 and NAT64, retaining link-local, ULA and multicast.
guard6_stop() {
    [ -f guard6-rules ] || return 0
    uidGuard=
    if [ ! -e fixed-route ]; then uidGuard="uidrange 10000-4294967294"; fi
    : > guard6-left
    while read -r prefix; do
        if ! ip -6 rule del pref 8845 iif lo $uidGuard to "$prefix" unreachable 2>/dev/null; then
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
        if ! ip -6 rule add pref 8845 iif lo to "$prefix" unreachable; then
            "$B" sed -i '$d' guard6-rules
            guard6_stop || return 1
            return 1
        fi
    done
}

# Only for recovery of a marked pre-upgrade session. Never recreate old
# routing tables or use a saved PID to signal a process.
recover_legacy() {
    for ownedRule in requested next-requested; do
        if [ -f "$ownedRule" ]; then
            if ip -4 rule del pref 8842 iif lo to "$(cat "$ownedRule")" lookup 41980 2>/dev/null ||
               { rules4=$(ip -4 rule show) && ! printf '%s\n' "$rules4" | grep '^8842:' | grep -q 'lookup 41980'; }; then
                rm -f "$ownedRule"
            else
                echo "CLEANUP_ERROR 未能移除旧 DHCP 网段规则"
            fi
        fi
    done
    if [ -f smart4-rule ]; then
        if ip -4 rule del pref 8843 iif lo oif dltap0 uidrange 0-0 lookup 41983 2>/dev/null ||
           { rules4=$(ip -4 rule show) && ! printf '%s\n' "$rules4" | grep '^8843:' | grep -q 'lookup 41983'; }; then
            rm -f smart4-rule
        else
            echo "CLEANUP_ERROR 未能移除旧家庭 DNS 出口"
        fi
    fi
    if [ -f smart4 ]; then
        if ip -4 route del default dev dltap0 table 41983 proto 198 2>/dev/null ||
           { remaining=$(ip -4 route show table all proto 198) && ! printf '%s\n' "$remaining" | grep '^default .* table 41983 ' | grep -Fq 'dev dltap0 '; }; then
            rm -f smart4
        else
            echo "CLEANUP_ERROR 未能移除旧家庭 DNS 路由"
        fi
    fi
    for slot in 41981 41982; do
        [ -f "$slot/lookup" ] || [ -f "$slot/policy" ] || continue
        remove_lookup "$slot" "$slot/lookup"
        if ! ip -4 route flush table "$slot" proto 198 2>/dev/null; then
            if ! remaining=$(ip -4 route show table all proto 198) ||
               printf '%s\n' "$remaining" | grep -Eq " table $slot([[:space:]]|$)"; then
                echo "CLEANUP_ERROR 未能清理旧会话表 $slot"
            fi
        fi
    done
}
lookup_at() {
    printf '%s\n' "$rules4" | "$B" awk -v p="$1:" '$1==p {$1=$1;print}'
}
remove_lookup() {
    [ -f "$2" ] || return 0
    pref=${3:-8844}
    if rules4=$(ip -4 rule show) && entry=$(lookup_at "$pref"); then
        # A partial netlink delete can match a more specific foreign rule.
        # Only delete when our exact selector is the sole match for this table.
        matched=$(printf '%s\n' "$entry" | grep -E "lookup $1([[:space:]]|$)" || :)
        if [ -z "$matched" ] || { [ "$matched" = "$pref: from all iif lo lookup $1" ] &&
                ip -4 rule del pref "$pref" iif lo lookup "$1" 2>/dev/null; }; then
            rm -f "$2"
            return 0
        fi
    fi
    echo "CLEANUP_ERROR 未能移除路由规则 $pref（表 $1）"
}
isolate_hotspot() {
    [ -n "${hp:-}" ] || return 0
    rm -f hotspot-quiet
    : > hotspot-hold
    rm -f hotspot-on
    j=0
    while [ ! -e hotspot-quiet ] && kill -0 "$hp" 2>/dev/null; do
        j=$((j+1))
        if [ "$j" -gt "${1:-25}" ]; then
            echo "LOG 热点隔离确认超时（约 $((j*40)) 毫秒），正在停止转发进程"
            kill -KILL "$hp" 2>/dev/null || :
            break
        fi
        "$B" usleep 40000
    done
}

# The address, connected route and default belong to the ephemeral TAP.
# Its close removes those routes. The throw and unreachable routes have no TAP.
release_vx() {
    isolate_hotspot
    if [ -n "${dh:-}" ]; then
        kill "$dh" 2>/dev/null
        wait "$dh" 2>/dev/null
        dh=
    fi
    remove_lookup 41981 tap-lookup
    remove_lookup 41981 tap-backup 8845
    if [ -f tap-guard ]; then
        if ip -4 route del unreachable default metric 32760 table 41981 proto 198 2>/dev/null ||
           { remaining=$(ip -4 route show table all proto 198) && ! printf '%s\n' "$remaining" | grep '^unreachable default ' | grep ' table 41981 ' | grep -q ' metric 32760'; }; then
            rm -f tap-guard
        else
            echo "CLEANUP_ERROR 未能移除家庭路由保护"
        fi
    fi
    if [ -f rebind-default ]; then
        if ip -4 route del unreachable default table 41981 proto 198 2>/dev/null ||
           { remaining=$(ip -4 route show table all proto 198) && ! printf '%s\n' "$remaining" | grep '^unreachable default ' | grep -q ' table 41981 '; }; then
            rm -f rebind-default
        else
            echo "CLEANUP_ERROR 未能移除 DHCP 恢复期间的临时路由"
        fi
    fi
    if [ -f tether-dns-rule ]; then
        if tether_dns_rule del 2>/dev/null || policy_gone 4 8843 'uidrange 1052-1052'; then
            rm -f tether-dns-rule
        else
            echo "CLEANUP_ERROR 未能移除系统热点 DNS 回包规则"
        fi
    fi
    if [ -f endpoint-route ]; then
        if ip -4 route del throw "$(cat endpoint)/32" proto 198 table 41981 2>/dev/null ||
           { remaining=$(ip -4 route show table all proto 198) && ! printf '%s\n' "$remaining" | grep '^throw ' | grep -F "throw $(cat endpoint) " | grep -q ' table 41981'; }; then
            rm -f endpoint-route
        else
            echo "CLEANUP_ERROR 未能移除 WireGuard 入口例外"
        fi
    fi
    scope_stop || echo "CLEANUP_ERROR 未能清理链路本地 DNS"
    transparent_stop 6
    dns_unprotect 6
    dns4_stop
    dns_unprotect 4
    guard6_stop
    if [ -n "${vp:-}" ]; then
        kill "$vp" 2>/dev/null
        wait "$vp" 2>/dev/null
        vp=
    fi
    if [ -f tap-index ] && [ ! -f hotspot-owner ] && [ -e "/sys/class/net/$T" ] &&
       [ "$(cat tap-index)" = "$(cat "/sys/class/net/$T/ifindex")" ]; then
        echo "CLEANUP_ERROR TAP 尚未释放"
    fi
    rm -f lease lease-lost lease-seconds offer offer.tmp renewal error status vx-error dns4-failed dns6-failed tap-index
}
# Only the peer /32 is permanent. Publish the additional destinations as a
# group after both cryptokey routing and the endpoint exception are ready.
wg_routes_off() {
    if [ -f wg-lookup ]; then
        ip -4 rule del pref 8846 iif lo lookup 41980 2>/dev/null ||
            policy_gone 4 8846 'lookup 41980' || return 1
        rm -f wg-lookup
    fi
    [ -f wg-ranges ] || return 0
    if [ -e "/sys/class/net/$W" ]; then
        [ "$(cat wg-index)" = "$(cat "/sys/class/net/$W/ifindex")" ] || return 1
        ip -4 route flush table 41980 dev "$W" proto 198 || return 1
    fi
    ip -4 route del throw "$(cat endpoint)/32" table 41980 proto 198 2>/dev/null ||
        { installed=$(ip -4 route show table all proto 198) &&
          ! printf '%s\n' "$installed" | grep '^throw ' | grep -q 'table 41980 '; } || return 1
    if [ -z "${1:-}" ]; then
        "$wg" set "$W" peer "$pub" allowed-ips "$peer/32" || return 1
    fi
    rm -f wg-ranges
}
wg_routes_on() {
    [ -n "$wgRanges" ] && [ ! -e wg-ranges ] || return 0
    case "$wgRanges" in *[!0-9.,/]*) fail "WireGuard 网段格式错误";; esac
    policy_gone 4 8846 || fail "WireGuard 网段路由优先级被占用"
    : > wg-ranges
    ip -4 route add throw "$host/32" table 41980 proto 198 || fail "无法保留 WireGuard 公网入口"
    for net in $(printf '%s' "$wgRanges" | tr ',' ' '); do
        case "$net" in "$peer/32"|"$host/32"|"$local/32") continue;; */0) fail "不支持默认网段";; esac
        ip -4 route add "$net" dev "$W" src "$local" table 41980 proto 198 || fail "无法添加 WireGuard 网段 $net"
    done
    "$wg" set "$W" peer "$pub" allowed-ips "$peer/32,$wgRanges" || fail "WireGuard 网段配置失败"
    : > wg-lookup
    ip -4 rule add pref 8846 iif lo lookup 41980 || { rm -f wg-lookup; fail "无法启用 WireGuard 网段"; }
    echo "LOG 已启用 WireGuard 指定网段"
}
release_network() {
    release_vx
    wg_routes_off exit || echo "CLEANUP_ERROR 未能移除 WireGuard 指定网段"
    if [ -n "${recovering:-}" ] && [ ! -e fixed-route ]; then recover_legacy; fi
    if [ -f wg-rule ]; then
        if ip -4 rule del pref 8841 to "$(cat wg-route 2>/dev/null || cat wgnet)" lookup 41980 2>/dev/null ||
           { rules4=$(ip -4 rule show) && ! printf '%s\n' "$rules4" | grep '^8841:' | grep -q 'lookup 41980'; }; then
            rm -f wg-rule
        else
            echo "CLEANUP_ERROR 未能移除 WireGuard 路由规则"
        fi
    fi
    if [ "$owned" = 1 ] && [ -e "/sys/class/net/$W" ]; then
        if [ ! -s wg-index ] || [ "$(cat wg-index)" != "$(cat "/sys/class/net/$W/ifindex")" ] || ! ip link del "$W" 2>/dev/null; then
            echo "CLEANUP_ERROR 未能安全删除 WireGuard 接口"
        fi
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
    # Keep a failed operation's marker for the next repair. A clean session
    # leaves only the static metadata, logs and hook in its private directory.
    for mark in wg-rule wg-lookup wg-ranges tap-lookup tap-backup tap-guard tether-dns-rule endpoint-route rebind-default hotspot-guard hotspot-owner guard6-rules \
                dns4-udp dns4-tcp dns?-*-rule dns?-return-* dns?-table dns6-deny-* scope-device DLAN*; do
        if [ -e "$D/$mark" ]; then echo CLOSED; return; fi
    done
    cd /
    if [ ! -s "$D/wg-index" ] || [ ! -e "/sys/class/net/$W" ]; then rm -rf "$D"; fi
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
    preflight=0
    echo "STEP 正在清理上次中断的连接"
    recover_session "$previous" || fail "旧连接未能清理，请关闭热点并查看日志"
    echo RECOVERED
    echo "LOG 已清理 Droid LAN 中断会话"
done < stale
# 0.9.11 and earlier could lose the APK path before --hotspot-clean.
# Require our random alias, the selected handset MAC and an empty bridge.
if [ -n "$mac" ] && [ -d "/sys/class/net/$T/bridge" ] && aliasTag=$(cat "/sys/class/net/$T/ifalias") && [ ! -e "/sys/class/net/$W" ] &&
   [ ! -e /sys/class/net/dlvx0 ] && [ ! -e /sys/class/net/dlap0 ] &&
   [ "$(cat "/sys/class/net/$T/address")" = "$mac" ] &&
   echo "$aliasTag" | grep -Eq '^droidlan-[0-9a-f]{24}$' &&
   members=$(ls -A "/sys/class/net/$T/brif") && [ -z "$members" ]; then
    preflight=0
    printf '%s' "$aliasTag" > hotspot-owner
    "$routebin" --hotspot-clean </dev/null || fail "无法清理旧版热点网桥"
    echo "LOG 已清理旧版 Droid LAN 空网桥"
fi

if [ -e "/sys/class/net/$W" ]; then fail "接口 $W 已占用，无法确认归属。请先断开旧连接"; fi
check_tap() {
    issue="接口 $T 已占用，无法确认归属"
    [ ! -e "/sys/class/net/$T" ] || return 1
    issue="家庭路由表 41981 已被占用"
    [ -z "$(ip -4 route show table 41981 2>/dev/null)" ] || return 1
    if ip -4 rule show | grep -Eq '^884[2345]:|lookup 41981([[:space:]]|$)'; then return 1; fi
    return 0
}
[ -z "$(ip -4 route show table 41980 2>/dev/null)" ] || fail "路由表 41980 已被占用"
if ip -4 rule show | grep -Eq '^8841:|lookup 41980([[:space:]]|$)'; then fail "WireGuard 路由冲突"; fi
if [ "$mode" != start-wg ]; then check_tap || fail "$issue"; fi
if [ "$mode" = repair ]; then echo REPAIRED; exit 0; fi
: > fixed-route
: > marked-dns
echo "$host" > endpoint
echo "$wgnet" > wgnet
echo "$peer/32" > wg-route
echo "$B" > busybox-path
cat > hook <<'DROID_LEASE'
__HOOK__
DROID_LEASE
chmod 700 hook
preflight=0
echo SESSION
echo "STEP 正在建立 WireGuard"
[ "$host" != "$peer" ] && [ "$host" != "$local" ] || fail "端点与隧道地址冲突"
ip link add "$W" type wireguard || fail "无法创建 WireGuard"
owned=1
cat "/sys/class/net/$W/ifindex" > wg-index || fail "无法记录隧道接口身份"
# Only numeric IPv4 endpoints reach the statically linked wg binary.
printf '%s\n' "$secret" | "$wg" set "$W" private-key /dev/stdin peer "$pub" endpoint "$host:$port" allowed-ips "$peer/32" persistent-keepalive 25 2>/dev/null || fail "WireGuard 配置失败，请检查密钥"
unset secret
ip addr add "$local/32" dev "$W" || fail "无法配置隧道地址"
if [ -f "/proc/sys/net/ipv6/conf/$W/disable_ipv6" ]; then echo 1 > "/proc/sys/net/ipv6/conf/$W/disable_ipv6"; fi
ip link set "$W" mtu 1420 up || fail "无法启用隧道"
ip -4 route add "$peer/32" dev "$W" src "$local" table 41980 || fail "隧道路由失败"
: > wg-rule
ip -4 rule add pref 8841 to "$peer/32" lookup 41980 || { rm -f wg-rule; fail "无法配置对端路由"; }
# Keep EOF/STOP independent of handshake, DHCP, and DNS startup waits.
# A numbered queue also preserves WG followed immediately by VXLAN.
exec 3<&0
watch_pipe() {
    seq=0
    while IFS= read -r line; do
        case "$line" in
            "SCOPE "*)
                printf '%s\n' "${line#SCOPE }" > scope-request.tmp || break
                mv scope-request.tmp scope-request || break ;;
            WG|"WG "*|"VXLAN "*)
                seq=$((seq+1))
                printf '%s\n' "$line" > command.tmp || break
                mv command.tmp "command.$seq" || break ;;
            *) break ;;
        esac
    done <&3
    : > stopping
    kill -TERM "$1" 2>/dev/null || :
}
watch_pipe "$$" </dev/null &
watcher=$!
exec 3<&-
commandID=1
link_lost() { echo LINK_LOST; fail "$@"; }
check_wg() {
    [ -e "/sys/class/net/$W" ] && [ "$(cat wg-index)" = "$(cat "/sys/class/net/$W/ifindex")" ] || link_lost "WireGuard 接口已失效"
    last=$("$wg" show "$W" latest-handshakes | "$B" awk 'NR==1 {print $2}')
    [ -n "$last" ] || link_lost "WireGuard 对端已失效"
    if [ "$last" -gt 0 ]; then
        [ $(($(date +%s)-last)) -lt 200 ] || { echo WG_TIMEOUT; fail "WireGuard 握手已过期"; }
    fi
}
echo "STEP 等待 WireGuard 握手"
start=$(date +%s)
while :; do
    check_wg
    [ "$last" -gt 0 ] && break
    [ $(($(date +%s)-start)) -lt 24 ] || { echo WG_TIMEOUT; fail "握手超时，请核对端点、公钥和路由器 Peer"; }
    "$B" usleep 250000
done
wg_routes_on
echo WG_READY
phase=wg
manual=0

start_vx() {
    check_vx_tools || return 1
    check_tap || return 1
    echo "STEP 正在建立 VXLAN"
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
    i=0
    until grep -qs '^READY' status; do
        if ! kill -0 "$vp" 2>/dev/null; then issue="TAP 创建失败 $(cat vx-error)"; return 1; fi
        i=$((i+1))
        if [ "$i" -ge 40 ]; then issue="TAP 启动超时"; return 1; fi
        "$B" usleep 100000
    done
    if [ "$bridge" = 1 ]; then
        echo "STEP 正在准备热点桥接"
        if [ -n "$owner" ]; then
            "$routebin" --hotspot-local "$mac" "$mtu" 2>hotspot-error <<OWNER &
${owner}
OWNER
        else
            "$routebin" --hotspot "$mac" "$mtu" </dev/null 2>hotspot-error &
        fi
        hp=$!
        i=0
        until [ -s hotspot-ready ]; do
            kill -0 "$hp" 2>/dev/null || fail "热点网桥初始化失败 $(head -n 1 hotspot-error)"
            i=$((i+1)); [ "$i" -lt 40 ] || fail "热点网桥启动超时"
            "$B" usleep 100000
        done
    fi
    issue="无法配置家庭网络接口"
    cat "/sys/class/net/$T/ifindex" > tap-index || return 1
    f=/proc/sys/net/ipv6/conf/$T/disable_ipv6
    if [ -f "$f" ]; then echo 1 > "$f" || return 1; fi
    echo "LOG VXLAN 已启动 · VNI $vni · UDP $udp"
    echo "STEP 正在获取 DHCP 地址"
    # The supervisor owns both deadlines. Keep DISCOVER batches close
    # together during rebind instead of waiting the default 20 seconds.
    "$B" udhcpc -f -B -R -t 8 -T 3 -A 3 -i "$T" -s "$D/hook" </dev/null > dhcp-log 2>&1 &
    dh=$!
    start=$(date +%s)
    phase=dhcp
}

report_dns() {
    warning=-
    if [ "$usable" = - ]; then
        warning="家庭 DHCP 未提供可用 DNS，普通查询将失败"
    elif [ -s dns4-failed ] || [ -s dns6-failed ] || [ -s scope-failed ]; then
        warning="家庭 DNS 查询失败，未回落到本地 DNS"
    fi
    if [ "$warning" != "$previousHealth" ]; then
        echo "DNSWARN $warning"
        previousHealth=$warning
    fi
}

# Keep a lower-priority unreachable default even while online. If Android
# drops the DHCP default, traffic cannot fall through to the physical WAN.
take_over() {
    issue="无法为 WireGuard 入口保留原网络"
    : > endpoint-route
    if ! ip -4 route add throw "$host/32" table 41981 proto 198; then
        rm -f endpoint-route
        return 1
    fi
    issue="无法阻止普通 DNS 绕行"
    dns_protect 4 || return 1
    dns_protect 6 || return 1
    if ! transparent_start 4; then
        transparent_stop 4
        issue="无法接管本机 DNS"
        redirect_start || return 1
        echo "LOG IPv4 DNS 使用兼容重定向"
    fi
    if transparent_start 6; then
        echo "DNS6 1"
    else
        issue="无法接管或阻止 IPv6 DNS"
        dns6_block || return 1
    fi
    issue="无法更新链路本地 DNS"
    scope_update resume || return 1
    issue="无法启用公网 IPv6 限制"
    guard6_start || return 1
    if [ "$bridge" = 0 ]; then
        : > tether-dns-rule
        if ! tether_dns_rule add 2>/dev/null; then
            rm -f tether-dns-rule
            echo "LOG 系统不支持热点 DNS 回包规则，热点终端可能无法解析域名"
        fi
    fi
    issue="无法接管 IPv4 默认路由"
    : > tap-guard
    if ! ip -4 route add unreachable default metric 32760 table 41981 proto 198; then
        rm -f tap-guard
        return 1
    fi
    : > tap-backup
    if ! ip -4 rule add pref 8845 iif lo lookup 41981; then
        rm -f tap-backup
        return 1
    fi
    : > tap-lookup
    if ! ip -4 rule add pref 8844 iif lo lookup 41981; then
        rm -f tap-lookup
        return 1
    fi
    # 8844 now wins over 8846. Never drop the old routes before the new lookup exists.
    wg_routes_off || fail "未能暂停 WireGuard 指定网段"
    # Route lookup only, no traffic is sent. Older Android ip builds may
    # lack support for selecting an application UID.
    probeIP=203.0.113.254
    if [ "$probeIP" = "$host" ]; then probeIP=198.51.100.254; fi
    probeUID=
    if ip -4 route get 127.0.0.1 uid 10080 >/dev/null 2>&1; then probeUID="uid 10080"; fi
    echo "IPV6 limited"
    previousHealth=
}

# Check the pinned TAP and table before restoring a missing lookup. Never
# replace a rule at an occupied priority or overwrite a foreign route.
verify_path() {
    [ -s tap-index ] && [ "$(cat tap-index)" = "$(cat "/sys/class/net/$T/ifindex")" ] ||
        link_lost "家庭网络接口已变化"
    expected= prefix= via=
    if [ "$phase" != rebind ]; then
        read -r expected prefix via rest < lease || link_lost "无法核实家庭租约"
        ip -4 -o addr show dev "$T" | "$B" awk -v ip="$expected" '$3=="inet" && $4==ip {ok=1} END{exit !ok}' ||
            link_lost "家庭 IPv4 地址已失效"
    fi
    snapshot=$(ip -4 route show table 41981) || link_lost "无法读取家庭路由"
    printf '%s\n' "$snapshot" | "$B" awk -v host="$host" -v dev="$T" -v ip="${expected%/*}" -v home="$prefix" -v gw="$via" '
        function field(key, i) {for(i=1;i<NF;i++) if($i==key) return $(i+1); return ""}
        field("proto")!="198" || /linkdown/ {bad=1; next}
        $1=="throw" && ($2==host || $2==host"/32") {ep++;next}
        $1=="unreachable" && $2=="default" && field("metric")==32760 {guard++;next}
        ip!="" && field("dev")==dev && field("src")==ip {
            if($1==home && field("via")==""){lan++;next}
            if($1=="default" && field("via")==gw){wan++;next}
        }
        {bad=1}
        END{need=(ip!=""); exit (bad || ep!=1 || guard!=1 || lan!=need || wan!=need)}' ||
        link_lost "家庭路由与当前租约不一致"
    rules4=$(ip -4 rule show) || link_lost "无法核实家庭路由规则"
    for priority in 8844 8845; do
        entry=$(lookup_at "$priority") || link_lost "无法读取家庭路由优先级"
        case "$entry" in
            "$priority: from all iif lo lookup 41981") ;;
            "")
                ip -4 rule add pref "$priority" iif lo lookup 41981 || link_lost "无法恢复家庭路由规则"
                echo "LOG 已恢复家庭路由规则 $priority" ;;
            *) fail "家庭路由优先级 $priority 被占用，已停止连接" ;;
        esac
    done
    if [ "$phase" != rebind ]; then
        ip -4 route get "$probeIP" $probeUID | grep -Fq "dev $T " || link_lost "本机 IPv4 出口已偏离家庭隧道"
    fi
    pathTicks=4
}

reacquire_lease() {
    # A second deconfig must neither tear down the session nor extend its deadline.
    if [ "$phase" = rebind ]; then rm -f lease-lost; return 0; fi
    [ "$phase" = online ] || link_lost "DHCP 租约已失效"
    if grep -qx nak lease-lost; then
        echo "LOG DHCP 服务器拒绝续租 (NAK)"
    else
        echo "LOG DHCP 客户端撤销租约 (deconfig)"
    fi
    echo "LOG 距上次 WireGuard 握手 $(($(date +%s)-last)) 秒"
    if [ "$bridge" = 1 ]; then
        # Only a dedicated AP has a pinned owner and radio. Close both
        # forwarding sockets and confirm isolation before withdrawing the IP.
        [ -n "$owner" ] || link_lost "DHCP 租约已失效"
        isolate_hotspot 75
        [ -f hotspot-quiet ] && kill -0 "$hp" 2>/dev/null || link_lost "无法确认专用热点已暂停转发"
        echo "LOG 专用热点已暂停转发，保留热点和隧道（等待约 $((j*40)) 毫秒）"
    fi
    read -r expiredAddress expiredHome expiredGateway other < lease || link_lost "无法读取原 DHCP 租约"
    # Do not fall through to the physical default, serve stale DNS, or
    # continue using an address the server may already have reassigned.
    ip -4 route del default via "$expiredGateway" dev "$T" table 41981 proto 198 &&
        ip -4 route del "$expiredHome" dev "$T" table 41981 proto 198 &&
        ip -4 addr del "$expiredAddress" dev "$T" &&
        rm -f lease lease-lost || link_lost "无法撤销原 DHCP 租约"
    phase=rebind
    verify_path
    previousHealth=
    start=$(date +%s)
    echo DHCP_RETRY
}

apply_lease() {
    issue="无法读取 DHCP 租约"
    mv offer renewal || return 1
    if [ -f lease ] && [ "$(cat lease)" = "$(cat renewal)" ]; then rm -f renewal; return 0; fi
    if [ -s lease-seconds ]; then echo "LOG DHCP 租期 $(cat lease-seconds) 秒"; fi
    read -r leased home gateway dnsList mask usable < renewal || return 1
    issue="无法设置 DHCP 地址和网关"
    oldAddress= oldHome=
    if [ -f lease ]; then read -r oldAddress oldHome other < lease || return 1; fi
    if [ "$oldAddress" != "$leased" ]; then
        if [ "$home" = "$oldHome" ]; then
            echo 1 > "/proc/sys/net/ipv4/conf/$T/promote_secondaries" || return 1
        fi
        ip -4 addr add "$leased" dev "$T" noprefixroute || return 1
        ip -4 route replace "$home" dev "$T" src "${leased%/*}" table 41981 proto 198 || return 1
    fi
    ip -4 route replace default via "$gateway" dev "$T" onlink src "${leased%/*}" table 41981 proto 198 || return 1
    if [ -n "$oldAddress" ] && [ "$oldAddress" != "$leased" ]; then
        if [ "$oldHome" != "$home" ]; then
            ip -4 route del "$oldHome" dev "$T" table 41981 proto 198 || return 1
        fi
        ip -4 addr del "$oldAddress" dev "$T" || return 1
    fi
    mv renewal lease || return 1
    rm -f dns4-failed dns6-failed scope-failed
    if [ "$phase" = dhcp ]; then
        echo "STEP 正在应用家庭网关和 DNS"
        take_over || return 1
        phase=online
        verify_path
        echo "LEASE $leased $home $gateway $dnsList $mask"
        if [ "$bridge" = 1 ]; then : > hotspot-on; fi
    else
        previousPhase=$phase
        phase=online
        verify_path
        if [ "$previousPhase" = rebind ] && [ "$bridge" = 1 ]; then
            issue="无法恢复专用热点检查"
            rm -f hotspot-hold hotspot-quiet && : > hotspot-on || return 1
            echo "LOG 已重新取得地址，正在复核专用热点和隔离规则"
        fi
        if [ "$previousPhase" = rebind ]; then echo "LOG DHCP 重新申请成功，耗时 $(($(date +%s)-start)) 秒"; fi
        echo "RENEW $leased $home $gateway $dnsList $mask"
    fi
    report_dns
}

back_to_wg() {
    check_wg
    wg_routes_on
    set +e
    release_vx > vx-cleanup
    set -e
    cat vx-cleanup
    if grep -q '^CLEANUP_ERROR' vx-cleanup; then fail "家庭网络未能完整清理，已停止连接"; fi
    check_wg
    phase=wg
    echo "DNSWARN -"
    echo "IPV6 open"
}

vx_failure() {
    if [ "$manual" = 1 ] && [ "$phase" != online ] && [ "$phase" != rebind ]; then
        back_to_wg
        echo "VX_ERROR $1"
    else
        if [ "${2:-}" = transient ]; then link_lost "$1"; fi
        fail "$1"
    fi
}

if [ "$mode" != start-wg ]; then start_vx || fail "$issue"; fi
while :; do
    check_wg
    [ "$last" -gt 0 ] || link_lost "WireGuard 握手已失效"
    if [ -f "command.$commandID" ]; then
        read -r verb vni udp mtu mac < "command.$commandID"
        rm -f "command.$commandID"
        commandID=$((commandID+1))
        if [ "$bridge" = 1 ]; then
            echo "LOG 热点桥接需要完整隧道"
            echo LAYER_REJECTED
        elif [ "$verb" = WG ]; then
            if [ "$phase" != wg ]; then
                # A downgrade may carry edits made while DHCP owned the route.
                if [ -n "$vni" ]; then
                    wg_ranges_next=$vni
                    if [ "$wg_ranges_next" = - ]; then wg_ranges_next=; fi
                    if [ "$wgRanges" != "$wg_ranges_next" ]; then
                        wg_routes_off || fail "无法更新 WireGuard 网段"
                        wgRanges=$wg_ranges_next
                    fi
                fi
                back_to_wg
            fi
            echo WG_ONLY
        elif [ "$phase" = wg ]; then
            manual=1
            start_vx || vx_failure "$issue"
        fi
    fi
    if [ -n "${hp:-}" ] && ! kill -0 "$hp" 2>/dev/null; then fail "热点桥接进程意外结束"; fi
    if [ "$phase" = online ] || [ "$phase" = rebind ]; then
        pathTicks=$((pathTicks-1))
        if [ "$pathTicks" -le 0 ] || [ -s offer ] || [ -e scope-request ] || [ -e lease-lost ]; then
            verify_path
        fi
    fi
    if [ "$phase" != wg ]; then
        if [ -s error ]; then
            vx_failure "$(cat error)"
        elif ! kill -0 "$vp" 2>/dev/null; then
            vx_failure "VXLAN 转发已停止 $(cat vx-error)" transient
        elif ! kill -0 "$dh" 2>/dev/null; then
            vx_failure "DHCP 客户端已退出，请检查 VTEP、VNI 和网桥" transient
        elif [ "$phase" = rebind ] && [ $(($(date +%s)-start)) -ge "$rebindLimit" ]; then
            link_lost "DHCP 续租失败，重新申请地址超时"
        elif [ -f lease-lost ]; then
            reacquire_lease
        elif [ -s offer ]; then
            apply_lease || vx_failure "$issue"
        elif [ "$phase" = dhcp ] && [ $(($(date +%s)-start)) -ge 24 ]; then
            vx_failure "未获得 DHCP 地址，请检查 VTEP、VNI 和网桥" transient
        fi
    fi
    if [ "$phase" = online ]; then
        scope_update || fail "无法更新链路本地 DNS"
        if [ -n "${scopePid:-}" ] && ! kill -0 "$scopePid" 2>/dev/null; then
            scope_stop || fail "无法清理链路本地 DNS"
            echo "LOG 链路本地 DNS 转发已停止，已阻止直连"
        fi
        if [ -n "${dns6pid:-}" ] && ! kill -0 "$dns6pid" 2>/dev/null; then
            dns6_block || fail "IPv6 DNS 转发已停止，无法阻止绕行"
        fi
        kill -0 "$dns4pid" 2>/dev/null || link_lost "本机 DNS 转发已停止，请重新连接"
        report_dns
        transport=
        if [ "$bridge" = 1 ]; then
            transport="$(cat /sys/class/net/$portName/statistics/rx_bytes) $(cat /sys/class/net/$portName/statistics/tx_bytes)"
        fi
        echo "STATS $(cat /sys/class/net/$T/statistics/rx_bytes) $(cat /sys/class/net/$T/statistics/tx_bytes) $last${transport:+ $transport}"
    fi
    n=0
    while [ ! -s "command.$commandID" ] && [ ! -s offer ] && [ ! -e lease-lost ] && [ ! -s error ] && [ "$n" -lt 5 ]; do
        "$B" usleep 200000
        n=$((n+1))
    done
done
