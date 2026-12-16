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
reject(){
    if ip=$1 subnet=${2:-255.255.255.0} sh "$d/hook" bound; then exit 1; fi
    [ -s error ] && [ ! -e changed ] || exit 2
    rm error
}
reject 192.168.123.5
reject 192.168.99.5 255.255.0.0
reject 10.10.0.50
reject 172.16.78.11
reject 1.2.3.4
reject 10.11.12.13 0.0.0.0
reject '10.1.2.3;id'
reject 10.10.0.130 255.255.255.128
export router="192.168.125.1 192.168.125.2" dns="192.168.125.3 8.8.8.8"
export ip=192.168.125.34
sh "$d/hook" bound
grep -qx '192.168.125.34/24 192.168.125.0/24' lease
grep -qx '192.168.125.1 192.168.125.3,8.8.8.8 255.255.255.0 -' dhcp-options
grep -q 'to 192.168.125.0/24 lookup 41980' changed
if grep -Eq 'default|flush' changed; then exit 4; fi
cp changed first
sh "$d/hook" renew
cmp changed first
test ! -f renewed
router=192.168.125.4 dns=198.18.0.2 sh "$d/hook" renew
test -f renewed
grep -qx '192.168.125.34/24 192.168.125.0/24 192.168.125.4 198.18.0.2 255.255.255.0 -' renewed
router= dns= sh "$d/hook" renew
grep -qx -- '192.168.125.34/24 192.168.125.0/24 - - 255.255.255.0 -' renewed
domain='home.example.cn.' search='lab.test *.invalid ../config ;quit' sh "$d/hook" renew
grep -q '255.255.255.0 home.example.cn,lab.test$' renewed
cmp changed first
ip=192.168.125.35 sh "$d/hook" renew
grep -q '^192.168.125.35/24 ' renewed
if ip=192.168.123.35 sh "$d/hook" renew; then exit 3; fi
[ -s error ]
echo "DHCP hook OK"
