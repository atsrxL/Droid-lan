#!/system/bin/sh
# Only publish a complete offer. The supervisor owns every kernel change.
set -efu
PATH=/system/bin:/system/xbin
cd "${0%/*}"
B=$(cat busybox-path)
fail() { echo "$1" > error; exit 1; }
case "$1" in
    nak|deconfig)
        # udhcpc also calls deconfig on startup. After a loss it goes back
        # to DISCOVER itself, possibly publishing a new offer immediately.
        if [ -f lease ] || [ -f offer ] || [ -f renewal ]; then
            rm -f offer
            # A NAK may be followed immediately by deconfig. Keep the reason.
            if [ "$1" = nak ] || [ ! -e lease-lost ]; then
                echo "$1" > lease-lost.tmp && mv lease-lost.tmp lease-lost
            fi
        fi
        exit 0 ;;
    bound|renew) ;;
    *) exit 0 ;;
esac
case "${ip:-}:${subnet:-}" in *[!0-9.:]*|:*|*:) fail "DHCP 缺少有效地址或掩码";; esac
case "${router:-}${dns:-}" in *[!0-9.\ ]*) fail "DHCP 网关或 DNS 格式错误";; esac
calc=$("$B" ipcalc -np "$ip" "$subnet") || fail "DHCP 缺少有效子网掩码"
prefix=$(echo "$calc" | "$B" sed -n 's/^PREFIX=//p')
net=$(echo "$calc" | "$B" sed -n 's/^NETWORK=//p')
[ -n "$prefix" ] && [ "$prefix" -ge 8 ] && [ "$prefix" -le 30 ] || fail "DHCP 子网掩码超出支持范围"
ip -4 -o addr show > addresses || fail "无法检查地址冲突"
# The first five fields form LEASE/RENEW. Keep the advertised DNS list
# separate from the usable upstreams so the UI can report a broken lease.
"$B" awk -v addrIP="$ip" -v mask="$subnet" -v net="$net" -v bits="$prefix" \
    -v routers="${router:-}" -v servers="${dns:-}" -v endpoint="$(cat endpoint)" -v wgnet="$(cat wgnet)" '
function span(prefix,n) {n=1; while(prefix++ < 32) n*=2; return n}
function addr(s,a,i,n) {
 if (split(s,a,"[.]")!=4) return -1
 n=0
 for (i=1;i<=4;i++) {
    if (a[i]!~/^[0-9]+$/ || a[i]~/^0[0-9]/ || a[i]+0>255) return -1
    n=n*256+a[i]
 }
 return n
}
function overlap(s,a,n,len,start) {
 split(s,a,"/"); n=addr(a[1]); len=span(a[2]); start=int(n/len)*len
 return lo<start+len && start<hi
}
BEGIN {
 lo=addr(net); hi=lo+span(bits); me=addr(addrIP)
 if (addr(mask)!=4294967296-span(bits) || me<=lo || me>=hi-1) exit 4
 if (!((lo>=addr("10.0.0.0") && hi<=addr("11.0.0.0")) ||
       (lo>=addr("172.16.0.0") && hi<=addr("172.32.0.0")) ||
       (lo>=addr("192.168.0.0") && hi<=addr("192.169.0.0")))) exit 2
 if (overlap(endpoint "/32") || overlap(wgnet)) exit 3
 k=split(routers,r," ")
 for (i=1;i<=k;i++) {
    g=addr(r[i])
    if (g>lo && g<hi-1 && g!=me) {gw=r[i];break}
 }
 if (!gw) exit 5
 split(wgnet,w,"/"); size=span(w[2]); base=int(addr(w[1])/size)*size
 k=split(servers,s," ")
 for (i=1;i<=k;i++) {
    d=addr(s[i])
    if (d<0) continue
    raw=raw (raw?",":"") s[i]
    if (d<16777216 || d>=addr("224.0.0.0") || s[i]~/^127[.]/ || s[i]~/^169[.]254[.]/ ||
        d==me || d==lo || d==hi-1 || d==addr(endpoint) || (d>=base && d<base+size)) continue
    if (!seen[s[i]]++) usable=usable (usable?",":"") s[i]
 }
 print addrIP "/" bits,net "/" bits,gw,(raw?raw:"-"),mask,(usable?usable:"-")
}
$3=="inet" && $2!="dltap0" && overlap($4) {exit 3}
' addresses > offer.tmp || {
    case "$?" in
        2) fail "仅支持家庭私有 IPv4 网段";;
        3) fail "家庭网段与当前网络或隧道地址重叠，请切换网络";;
        5) fail "DHCP 未提供有效的家庭网关";;
        *) fail "DHCP 地址或掩码无效";;
    esac
}
case "${lease:-}" in
    ''|*[!0-9]*) rm -f lease-seconds ;;
    *) echo "$lease" > lease-seconds.tmp && mv lease-seconds.tmp lease-seconds ;;
esac
mv offer.tmp offer || fail "无法提交 DHCP 租约"
