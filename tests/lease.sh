#!/usr/bin/env bash
# Run from the project root, on Linux. ip is stubbed, no privileges are needed.
set -eu
mkdir -p build
d=$(mktemp -d "$PWD/build/lease.XXXXXXXX")
trap 'rm -rf "$d"' EXIT
command -v busybox > "$d/busybox-path"
sed 's|^PATH=.*|PATH="$PWD:/bin:/usr/bin"|' app/src/main/assets/lease.sh > "$d/hook"
cd "$d"
cat > ip <<'EOF'
#!/bin/sh
if [ "$*" = "-4 -o addr show" ]; then
    echo "1: wlan0    inet 192.168.123.60/24"
    echo "2: dlwg0    inet 10.10.0.2/32"
else
    echo "$*" >> changed
fi
EOF
chmod +x ip
echo 172.16.78.5 > endpoint
echo 10.10.0.0/24 > wgnet
export subnet=255.255.255.0
export router="192.168.125.1 192.168.125.2" dns="192.168.125.3 8.8.8.8"
export ip=192.168.125.34
reject(){
    if ip=$1 subnet=${2:-255.255.255.0} sh "$d/hook" bound; then exit 1; fi
    [ -s error ] && [ ! -e changed ] && [ ! -e offer ] || exit 2
    rm error
}
router=192.168.123.1 reject 192.168.123.5
reject 192.168.99.5 255.255.0.0
reject 10.10.0.50
reject 172.16.78.11
reject 1.2.3.4
reject 10.11.12.13 0.0.0.0
reject '10.1.2.3;id'
reject 10.10.0.130 255.255.255.128
reject 192.168.125.0
reject 192.168.125.255
reject 192.168.125.34 255.0.255.0
for bad in '' 192.168.125.34 192.168.125.0 192.168.125.255 192.168.123.1 192.168.125.999 '192.168.125.1;id'; do
    router="$bad" reject "$ip"
done
sh "$d/hook" deconfig
test ! -e lease-lost
sh "$d/hook" bound
grep -Fxq '192.168.125.34/24 192.168.125.0/24 192.168.125.1 192.168.125.3,8.8.8.8 255.255.255.0 192.168.125.3,8.8.8.8' offer
mv offer lease
router="192.168.125.255 192.168.125.4" dns="198.18.0.2 198.18.0.2" sh "$d/hook" renew
grep -Fxq '192.168.125.34/24 192.168.125.0/24 192.168.125.4 198.18.0.2,198.18.0.2 255.255.255.0 198.18.0.2' offer
dns= sh "$d/hook" renew
grep -q ' - 255.255.255.0 -$' offer
dns="0.0.0.0 127.0.0.1 10.10.0.1 192.168.125.34 172.16.78.5 224.0.0.1" sh "$d/hook" renew
grep -q ' 255.255.255.0 -$' offer
ip=192.168.125.35 sh "$d/hook" renew
grep -q '^192.168.125.35/24 ' offer
if ip=192.168.123.35 router=192.168.123.1 sh "$d/hook" renew; then exit 3; fi
grep -q '重叠' error
grep -q '^192.168.125.34/24 ' lease
test ! -e changed
rm error
sh "$d/hook" deconfig
test -e lease-lost && test ! -e offer && test ! -e error || exit 4
sh "$d/hook" bound
test -e lease-lost && test -s offer || exit 5
rm lease-lost
sh "$d/hook" nak
test -e lease-lost && test ! -e offer || exit 6
sh "$d/hook" deconfig
grep -qx nak lease-lost
echo 'DHCP validation, gateway, resolver order and atomic renewals OK'
