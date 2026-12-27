#!/usr/bin/env bash
# Only simulated radios. The production data path runs in isolated PID, network and mount namespaces.
set -euo pipefail
if [ "${1:-}" != inside ];then
 export DROIDLAN_OWNED=0
 if [ "${1:-}" = --local ];then export DROIDLAN_OWNED=1;fi
 cd "$(dirname "$0")/.."
 export BASE=$PWD HOST_NS=$(readlink /proc/self/ns/net)
 command -v ethtool >/dev/null
 mkdir -p build
 cc -std=c11 -O2 -Wall -Wextra -Werror native/vxlan.c -o build/hotspot-vx
 (cd native/route && go test -c -o ../../build/hotspot-lab ./hotspot && go build -o ../../build/hotspot-route .)
 umask 077
 D=$(mktemp -d "$BASE/build/hotspot.XXXXXXXX")
 trap 'rm -rf "$D"' EXIT
 cd "$D"
 # Use the verified source archive prepared by build.sh, including on a fresh VM.
 tar xf "$BASE/build/tools/wireguard-tools-1.0.20210914.tar.xz"
 make -s -C wireguard-tools-1.0.20210914/src -j4 wg
 export wg=$D/wireguard-tools-1.0.20210914/src/wg
 unshare -pmn --propagation private --mount-proc --fork --kill-child bash "$BASE/tests/hotspot.sh" inside
 exit
fi
rootnet=$HOST_NS
set -euo pipefail
[[ "$rootnet" != "$(readlink /proc/self/ns/net)" && $$ -eq 1 ]]
mount -t sysfs -o ro,nosuid,nodev,noexec sysfs /sys
trap 'echo "error on $LINENO";tail -8 dhcp.log 2>/dev/null || true;tail -8 bridge.log;tail -5 vx.log 2>/dev/null || true' ERR
ip link set lo up
for ns in gw client1 client2 lan; do
 unshare -n sleep 150 &
 pid=$!
 for _ in {1..50}; do [[ $(readlink /proc/self/ns/net) != "$(readlink /proc/$pid/ns/net)" ]] && break; sleep .02; done
 test "$(readlink /proc/self/ns/net)" != "$(readlink /proc/$pid/ns/net)"
 printf -v "$ns" '%s' "$pid"
 nsenter -t "$pid" -n ip link set lo up
done
router(){ nsenter -t "$gw" -n "$@"; }
server(){ nsenter -t "$lan" -n "$@"; }
client(){ nsenter -t "$1" -n "${@:2}"; }
ip link add wan0 type veth peer name wan1 netns "$gw"
ip addr add 198.51.100.2/24 dev wan0;ip link set wan0 up
router ip addr add 198.51.100.1/24 dev wan1;router ip link set wan1 up
"$wg" genkey >router.key; "$wg" genkey >phone.key
router ip link add wgr type wireguard
router "$wg" set wgr listen-port 12121 private-key router.key peer "$("$wg" pubkey <phone.key)" allowed-ips 10.20.20.210/32
router ip addr add 10.20.20.1/24 dev wgr;router ip link set wgr mtu 1420 up
ip link add dlwg0 type wireguard
"$wg" set dlwg0 private-key phone.key peer "$("$wg" pubkey <router.key)" endpoint 198.51.100.1:12121 allowed-ips 10.20.20.1/32
rm -f router.key phone.key
ip addr add 10.20.20.210/24 dev dlwg0;ip link set dlwg0 mtu 1420 up
router ip link add rvx type vxlan id 210 local 10.20.20.1 remote 10.20.20.210 dstport 4789 df inherit
router ip link add home type bridge stp_state 0
router ip link add port1 type veth peer name lanhost netns "$lan"
for n in rvx port1; do router ip link set "$n" master home;router ip link set "$n" mtu 1500 up; done
router ip link set home mtu 1408 up; router ip address add 192.168.125.1/24 dev home
server ip link set lanhost up;server ip addr add 192.168.125.254/24 dev lanhost
ip link add radiosim type bridge stp_state 0
ip link set radiosim up
ip link add softap type veth peer name radio
ip link set radio master radiosim;ip link set radio up;ip link set softap up
for n in 1 2; do
 name=client$n
 ip link add sta$n type veth peer name wifi$n netns "${!name}"
 ip link set sta$n master radiosim;ip link set sta$n up
 client "${!name}" ip link set wifi$n address 02:77:02:00:00:0$n up
done
for n in softap radio sta1 sta2;do ethtool -K "$n" tx off tso off gso off gro off >/dev/null;done
for n in 1 2;do name=client$n; client "${!name}" ethtool -K wifi$n tx off tso off gso off gro off >/dev/null;done
server ethtool -K lanhost tx off tso off gso off gro off >/dev/null
"$BASE/build/hotspot-vx" dlvx0 dlwg0 10.20.20.210 10.20.20.1 210 4789 1500 02:77:03:00:00:01 >vx.log 2>&1 &
vpid=$!
wait_for(){
 for _ in {1..145};do if "$@" >/dev/null 2>&1;then return;fi;sleep .05;done
 echo "timeout: $*";tail -8 bridge.log;ip -br link || :;exit 1
}
wait_for grep READY vx.log
radio_snapshot(){
 ip -o link show dev softap;ip -o addr show dev softap
 tc qdisc show dev softap
 tc filter show dev softap ingress
 tc filter show dev softap egress
}
check_readonly(){
 local before
 before=$(radio_snapshot)
 EXPECTED="$1" DROIDLAN_LAB=isolated "$BASE/build/hotspot-lab" -test.run '^TestPreflightLab$'
 test "$before" = "$(radio_snapshot)"
 test ! -e hotspot-guard
}
check_readonly candidate
touch offload
check_readonly blocked
rm offload
touch local-only
check_readonly blocked
rm local-only
# Linux has no Android service. The release command must return a refusal.
"$BASE/build/hotspot-route" --hotspot-check </dev/null | grep -q '"Status":"blocked"'
printf '0 2:1\n' | "$BASE/build/hotspot-route" --hotspot-check-local | grep -q '"Status":"blocked"'
test ! -e hotspot-guard
echo 'Preflight, configured BPF, LocalHotspotState and missing Android service: no changes OK'
new_owner(){
 bash -c 'exec -a droidlan-ap sleep 120' &
 reservation=$!
 wait_for grep -aq droidlan-ap "/proc/$reservation/cmdline"
 LAB_OWNER="$reservation:$(awk '{print $22}' "/proc/$reservation/stat")"
 export LAB_OWNER
}
if [ "$DROIDLAN_OWNED" = 1 ];then
 new_owner
 tc qdisc add dev softap clsact
 touch ap-up offload
fi
start_bridge(){
 DROIDLAN_LAB=isolated "$BASE/build/hotspot-lab" -test.run '^TestRadioLab$' -test.v >>bridge.log 2>&1 &
 helper=$!
 wait_for test -e hotspot-ready
}
start_bridge
ip -br link show dltap0
test "$(cat /sys/class/net/dltap0/mtu)" = 1360
test "$(cat /sys/class/net/dltap0/address)" = 02:77:01:00:00:01
cat > dhcp.conf <<EOF
start 192.168.125.50
end 192.168.125.64
max_leases 15
interface home
lease_file $PWD/leases
pidfile $PWD/dhcp.pid
opt subnet 255.255.255.0
opt router 192.168.125.254
opt dns 198.18.0.2
opt lease 120
EOF
touch leases
nsenter -t "$gw" -n busybox udhcpd -f -a 10 dhcp.conf >dhcp.log 2>&1 &
spid=$!
cat > hook <<'EOF'
#!/bin/sh
if [ "$1" = bound ] || [ "$1" = renew ];then
 echo "$ip $subnet $router $dns $serverid" > "$PWD/$interface.lease"
 ip addr replace "$ip/24" dev "$interface"
fi
EOF
chmod 700 hook
sleep .3
get_addr() {
 local n=$1;shift
 "$@" busybox udhcpc -fnq -t 4 -T 2 -i "$n" -s "$PWD/hook" 2>"$n.log" || { tail -5 "$n.log";return 1; }
 echo "DHCP $n: $(cat "$n.lease")"
 grep -q '255.255.255.0 192.168.125.254 198.18.0.2 192.168.125.1' "$n.lease"
}
get_addr dltap0
echo "$(cut -d' ' -f1 dltap0.lease)/24 192.168.125.0/24" >lease
touch hotspot-on
if [ "$DROIDLAN_OWNED" = 1 ];then
 wait_for grep '硬件卸载' bridge.log
else
 wait_for grep waiting bridge.log
 touch offload ap-up
 wait_for grep 'BPF 配置开启' bridge.log
fi
test ! -e /sys/class/net/dlap0
test ! -e hotspot-guard
rm offload
wait_for grep ready bridge.log
beforeLive=$(radio_snapshot)
EXPECTED=candidate LIVE_CHECK=1 DROIDLAN_LAB=isolated "$BASE/build/hotspot-lab" -test.run '^TestPreflightLab$'
test "$beforeLive" = "$(radio_snapshot)"
echo 'Live preflight confirms only the exact current guard without changing it OK'
ip addr add 192.168.77.1/24 dev softap
sed -e 's/192\.168\.125/192.168.77/g' -e 's/77\.254/77.1/g' -e 's/^interface home/interface softap/' -e 's@/leases@/phoneleases@' -e 's@/dhcp.pid@/phonedhcp.pid@' dhcp.conf >phone.conf
touch phoneleases
busybox udhcpd -f -a 20 phone.conf >phone.log 2>&1 &
localpid=$!
sleep .2;kill -0 "$localpid"
# Capture only on the two isolated endpoints. Identify any unauthorized DHCP,
# RA/DHCPv6, or client traffic reaching the simulated mobile uplink.
cat >watch.py <<'PY'
import socket,sys,struct,time
sock=socket.socket(socket.AF_PACKET,socket.SOCK_RAW,socket.htons(3))
sock.bind((sys.argv[1],0));sock.settimeout(.1)
end=time.monotonic()+float(sys.argv[2])
while time.monotonic()<end:
 try: d=sock.recv(1600)
 except TimeoutError:continue
 if len(d)<42: continue
 if b'dl-test-leak' in d: print('leaked',sys.argv[1],d[:42].hex(),flush=True)
 if d[12:14]==b'\x08\x00' and d[23]==17 and struct.unpack("!HH",d[34:38])==(67,68):
  print('offer',socket.inet_ntoa(d[26:30]),flush=True)
PY
client "$client1" python3 watch.py wifi1 3.6 >offers &
capture=$!
server python3 watch.py lanhost 3.6 >landump &
watchlan=$!
sleep .2
get_addr wifi1 nsenter -t "$client1" -n
get_addr wifi2 nsenter -t "$client2" -n
wait "$capture";wait "$watchlan"
wait_for grep active bridge.log
wait_for grep -E '"ApBytes":[1-9][0-9]*' bridge.log
grep -q '^offer 192.168.125.1$' offers
! grep -v '^offer 192.168.125.1$' offers || exit 1
! grep -v '^offer 192.168.125.1$' landump || exit 1
kill -0 "$localpid"
echo 'Both DHCP servers running, clients see only upstream OK'
test "$(cat *.lease| awk '{print $1}'|sort -u|wc -l)" = 3
a=$(cut -d' ' -f1 wifi1.lease); b=$(cut -d' ' -f1 wifi2.lease); c=$(cut -d' ' -f1 dltap0.lease)
for mac in 02:77:01:00:00:01 02:77:02:00:00:01 02:77:02:00:00:02; do
 router bridge fdb show dev rvx |grep "^$mac " >/dev/null
done
router bridge fdb show dev rvx |grep '^02:77' |sort -u
bridge fdb show dev dlap0 |grep '^02:77'|sort -u
for j in "$a" "$b" "$c";do server ping -q -c 2 -W 1 "$j" |grep 'packets transmitted';done
for j in "$client1" "$client2"; do client "$j" ping -q -c 2 -W 1 192.168.125.254|grep 'packets transmitted';done
if [ "$DROIDLAN_OWNED" = 1 ];then
 cp hotspot-guard original-guard
 for cycle in 1 2;do
  touch hotspot-hold
  rm hotspot-on
  wait_for test -e hotspot-quiet
  mv lease withdrawn
  test ! -e /sys/class/net/dlap0
  tc filter show dev softap ingress |grep 'gact action drop' >/dev/null
  tc filter show dev softap egress |grep 'gact action drop' >/dev/null
  if client "$client1" ping -q -c 1 -W .3 192.168.125.254 >/dev/null;then exit 1;fi
  mv withdrawn lease
  rm hotspot-hold hotspot-quiet
  touch hotspot-on
  wait_for test -e /sys/class/net/dlap0
  cmp original-guard hotspot-guard
  # No client-generated traffic after reopening. The phone must verify
  # ingress itself before the first LAN-initiated exchange.
  sleep .4
  for addr in "$a" "$b"; do server ping -q -c 1 -W 1 "$addr" >/dev/null;done
  for j in "$client1" "$client2";do client "$j" ping -q -c 2 -W 1 192.168.125.254 >/dev/null;done
  server ping -q -c 1 -W 1 "$b" >/dev/null
 done
 echo 'Dedicated pause keeps TC and recovers two authorized stations without new DHCP OK'
 touch offload
 wait_for test ! -e /sys/class/net/dlap0
 if server ping -q -c 1 -W .3 "$a" >/dev/null;then exit 1;fi
 rm offload
 wait_for test -e /sys/class/net/dlap0
 cmp original-guard hotspot-guard
 sleep .4
 for addr in "$a" "$b";do server ping -q -c 1 -W 1 "$addr" >/dev/null;done
 for j in "$client1" "$client2";do client "$j" ping -q -c 1 -W 1 192.168.125.254 >/dev/null;done
 echo 'Transient radio isolation recovers both silent clients without DHCP OK'
 grep -q '"Verifying":true' bridge.log
 # Change only the lease snapshot during quarantine. Old ACKs must not
 # authorize clients on another subnet even with the same radio and TC.
 touch offload
 wait_for test ! -e /sys/class/net/dlap0
 mv lease original-lease
 echo '192.168.126.50/24 192.168.126.0/24' >lease
 rm offload
 wait_for test -e /sys/class/net/dlap0
 if client "$client1" ping -q -c 1 -W .5 192.168.125.254 >/dev/null;then exit 1;fi
 touch offload
 wait_for test ! -e /sys/class/net/dlap0
 mv original-lease lease
 rm offload
 wait_for test -e /sys/class/net/dlap0
 if client "$client1" ping -q -c 1 -W .5 192.168.125.254 >/dev/null;then exit 1;fi
 get_addr wifi1 nsenter -t "$client1" -n
 get_addr wifi2 nsenter -t "$client2" -n
 echo 'No inherited leases across subnets OK'
fi
probe_udp(){
python3 - "$client1" "$lan" "$a" "$gw" <<'PYPROBE'
import socket,sys,os,ctypes,time
libc=ctypes.CDLL(None,use_errno=True)
def enter(pid):
 fd=os.open('/proc/'+str(pid)+'/ns/net',os.O_RDONLY)
 try: assert libc.setns(fd,0x40000000)==0
 finally: os.close(fd)
def bind(pid,ip):
 enter(pid)
 s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
 s.bind((ip,0));s.settimeout(.14);s.setsockopt(0,10,2)
 return s
def counters(pid):
 enter(pid)
 ip=[s.split() for s in open('/proc/self/net/snmp') if s.startswith('Ip:')]
 d=dict(zip(*ip))
 return [int(d[t]) for t in ['FragOKs','FragCreates','ReasmOKs']]
p=sys.argv
phone=os.getpid()
orig=os.open('/proc/self/ns/net',os.O_RDONLY)
cl=bind(p[1],p[3])
lan=bind(p[2],"192.168.125.254")
def tally():
 assert libc.setns(orig,0x40000000)==0
 return counters(phone),counters(p[4])
for name,tx,rx in [('STA-to-LAN',cl,lan),('LAN-to-STA',lan,cl)]:
 result={}
 before=tally()
 for n in (1360,1370,1408,1500):
  sent=received=0;errors=[];data=bytes(str(n),'ascii').ljust(n-28,b'.')
  for i in range(3):
   try:
    tx.sendto(data,rx.getsockname());sent+=1
    if rx.recv(1650)==data:received+=1
   except OSError as ex:errors.append(ex.errno)
  if n<=1370 or name=='STA-to-LAN': assert received==3,(name,n,received)
  result[n]=str(received)+'/3 '+str(errors)
 after=tally()
 print(name,'UDP IPv4 bytes DF receive/sent',result,'[frag_success,created,reassembled] deltas phone / router',[[y-x for x,y in zip(b,a)] for b,a in zip(before,after)],flush=True)
PYPROBE
}
echo "Default clients 1500 / WG 1420 / phone 1360 / VXLAN 1500"
probe_udp
python3 - "$client1" "$lan" "$a" "$client2" "$b" <<'TCPPROBE'
import socket,sys,os,ctypes,hashlib
libc=ctypes.CDLL(None,use_errno=True)
def bind(pid,ip):
 fd=os.open('/proc/'+str(pid)+'/ns/net',os.O_RDONLY)
 try: assert libc.setns(fd,0x40000000)==0
 finally: os.close(fd)
 s=socket.socket();s.bind((ip,0));s.settimeout(2)
 return s
p=sys.argv
for i in (1,2):
 for reverse in (False,True):
  c=bind(p[1] if i==1 else p[4],p[3] if i==1 else p[5])
  h=bind(p[2],"192.168.125.254")
  tx,ls=(h,c) if reverse else (c,h)
  ls.listen();tx.connect(ls.getsockname());rx,_=ls.accept()
  rx.settimeout(2)
  data=os.urandom(65536)
  for sender,recv in [(tx,rx),(rx,tx)]:
   for _ in range(8):
    sender.sendall(data)
    received=b''
    while len(received)<len(data):
     part=recv.recv(len(data)-len(received))
     assert part
     received+=part
    assert received==data
  print("client",i,"LAN initiated" if reverse else "STA initiated","bidirectional TCP byte check OK 2x512KiB")
  for s in [c,h,rx]:s.close()
TCPPROBE
# Exercise renewal through the production DHCP ACK tracking.
cat >renew <<'SH'
#!/bin/sh
case "$1" in bound|renew) echo "$1 $ip $router $dns" >>renewed;;esac
SH
chmod 700 renew
client "$client1" busybox udhcpc -f -n -t 3 -T 1 -i wifi1 -s "$PWD/renew" >renew.log 2>&1 &
renewpid=$!
wait_for grep '^bound ' renewed
child=$(pgrep -P "$renewpid" |head -1 || :)
kill -USR1 "${child:-$renewpid}"
wait_for grep "^renew $a 192.168.125.254 198.18.0.2" renewed
kill -TERM "${child:-$renewpid}";wait "$renewpid" || :
echo 'Live renewal and upstream options OK'
# Local server stays up when the home server is unavailable.
kill -STOP "$spid"
client "$client1" python3 watch.py wifi1 2.7 >outage &
cap=$!
sleep .15
if client "$client1" busybox udhcpc -fBqn -t 2 -T 1 -i wifi1 -s /bin/true >outage.log 2>&1;then echo 'unexpected DHCP fallback';exit 1;fi
wait "$cap"
test ! -s outage
kill -CONT "$spid";kill -0 "$localpid"
echo 'Upstream outage with local DHCP still running: no fallback OK'
get_addr wifi1 nsenter -t "$client1" -n
test "$a" = "$(cut -d' ' -f1 wifi1.lease)"
# Inject IPv6 frames from both edges, forged server replies, and a datagram
# to the hotspot gateway. A real L3 forwarding path is enabled in this namespace.
cat >inject.py <<'PY'
import sys,socket,struct
dev,ip=sys.argv[1:]
s=socket.socket(socket.AF_PACKET,socket.SOCK_RAW);s.bind((dev,0))
mac=s.getsockname()[4]
def send(pkt):
 try: s.send(pkt)
 except OSError as e:
  if dev!='softap' or e.errno!=105: raise
for dst in (b'\xff'*6,bytes.fromhex('027702000002')):
 for proto,payload in ((58,bytes([134,0])+bytes(14)),(17,struct.pack('!HHHH',547,546,20,1))):
  data=payload+b'dl-test-leak'
  send(dst+mac+b'\x86\xdd'+struct.pack('!IHBB',6<<28,len(data),proto,255)+socket.inet_pton(10,'fe80::42')+socket.inet_pton(10,'ff02::1')+data)
if dev=='lanhost': sys.exit(0)
if dev=='softap':
 send(b'\xff'*6+mac+b'\x08\x00'+b'\x45'+bytes(8)+b'\x11'+bytes(10)+struct.pack('!HH',67,68)+b'dl-test-leak'+bytes(260))
 sys.exit(0)
u=socket.socket(2,2);u.setsockopt(1,25,dev.encode()+b'\0');u.setsockopt(1,6,1);u.bind((ip,67))
for d in ['192.168.125.255','192.168.125.254']:
 u.sendto(b'dl-test-leak'+bytes(260),(d,68))
PY
server python3 watch.py lanhost 2 >home-side &
a1=$!
client "$client2" python3 watch.py wifi2 2 >ap-side &
a2=$!
python3 watch.py wan0 2 >mobile-side &
a3=$!
sleep .2
client "$client1" python3 inject.py wifi1 "$a"
python3 inject.py softap 192.168.77.1
echo 1 >/proc/sys/net/ipv4/ip_forward
ip route add 198.51.100.1/32 dev wan0
client "$client1" ip route replace 198.51.100.1/32 via 192.168.77.1 onlink dev wifi1
client "$client1" ip neigh replace 192.168.77.1 lladdr "$(cat /sys/class/net/softap/address)" nud permanent dev wifi1
client "$client1" python3 -c "import socket;socket.socket(2,2).sendto(b'dl-test-leak',('198.51.100.1',7777))"
wait "$a1";wait "$a2";wait "$a3"
echo 0 >/proc/sys/net/ipv4/ip_forward
ip route del 198.51.100.1/32 dev wan0
test ! -s home-side && test ! -s mobile-side || { cat home-side mobile-side;exit 1; }
# Intra-BSS traffic is not mediated by this bridge. Test AP egress in a separate capture.
client "$client2" python3 watch.py wifi2 1.2 >phone-side &
a2=$!;sleep .2
python3 inject.py softap 192.168.77.1
server python3 inject.py lanhost 192.168.125.254
wait "$a2";test ! -s phone-side
echo 'No downstream DHCP server, RA, DHCPv6 or raw mobile escape across bridge OK'
touch offload
wait_for test ! -e /sys/class/net/dlap0
tc filter show dev softap ingress |grep 'gact action drop' >/dev/null
server ping -q -c 1 -W 1 "$c" >/dev/null
if server ping -q -c 1 -W .3 "$b" >/dev/null;then exit 1;fi
touch local-only
rm offload
if [ "$DROIDLAN_OWNED" = 1 ];then
 wait_for grep '唯一且正常的专用热点' bridge.log
else
 wait_for grep '仅本地热点' bridge.log
fi
test ! -e /sys/class/net/dlap0
tc filter show dev softap ingress | grep 'gact action drop' >/dev/null
rm local-only
wait_for test -e /sys/class/net/dlap0
get_addr wifi2 nsenter -t "$client2" -n
server ping -q -c 1 -W 1 "$b" >/dev/null
if [ "$DROIDLAN_OWNED" = 1 ];then
 kill "$reservation";wait "$reservation" || :
 wait_for grep 'Root 专用热点预约' bridge.log
 wait_for test ! -e /sys/class/net/dlap0
 new_owner
 sleep 1.5
 test ! -e /sys/class/net/dlap0
 test ! -e hotspot-guard
 test -z "$(tc filter show dev softap ingress)"
 test -z "$(tc filter show dev softap egress)"
 tc qdisc show dev softap |grep clsact >/dev/null
 server ping -q -c 1 -W 1 "$c" >/dev/null
 echo 'Expired reservation isolated, radio filters released, replacement not inherited, handset still reachable OK'
else
ip link del softap
wait_for test ! -e /sys/class/net/dlap0
wait_for test ! -f hotspot-guard
ip link add softap type veth peer name radio
ip link set radio master radiosim;ip link set radio up;ip link set softap up
tc qdisc add dev softap clsact
tc filter add dev softap ingress pref 19 protocol ip u32 match u32 0 0 action pass
sleep 1.4
test ! -e /sys/class/net/dlap0
tc filter show dev softap ingress |grep 'pref 19' >/dev/null
check_readonly blocked
tc filter del dev softap ingress pref 19
wait_for test -e /sys/class/net/dlap0
get_addr wifi1 nsenter -t "$client1" -n
server ping -q -c 1 -W 1 "$a" >/dev/null
server ping -q -c 1 -W 1 "$c" >/dev/null
grep -q "\"IP\":\"$a\"" bridge.log
grep -Eq '"Up":[1-9].*"Down":[1-9]' bridge.log
echo 'Port rebuild, existing TC refusal, isolated offload change and phone lease OK'
fi
rm hotspot-on;touch hotspot-hold
wait_for test -e hotspot-quiet
test ! -e /sys/class/net/dlap0
if [ "$DROIDLAN_OWNED" = 0 ];then tc filter show dev softap ingress |grep 'gact action drop' >/dev/null;fi
kill -TERM "$helper";wait "$helper"
test ! -e /sys/class/net/dltap0
test -z "$(tc filter show dev softap ingress)"
tc qdisc show dev softap|grep clsact >/dev/null
rm hotspot-ready hotspot-hold hotspot-quiet
touch hotspot-on
start_bridge
wait_for test -e /sys/class/net/dlap0
if [ "$DROIDLAN_OWNED" = 1 ];then
 ip link del softap
 ip link add softap type veth peer name radio
 ip link set radio master radiosim;ip link set radio up;ip link set softap up
 tc qdisc add dev softap clsact
 wait_for grep '专用热点接口已变化' bridge.log
 sleep 1.5
 test ! -e /sys/class/net/dlap0
 test -z "$(tc filter show dev softap ingress)"
 echo 'Replacement interface with identical name stays unbound OK'
fi
tc filter add dev softap ingress pref 19 protocol ip u32 match u32 0 0 action pass
kill -KILL "$helper";wait "$helper" || :
wait_for test ! -e /sys/class/net/dlap0
"$BASE/build/hotspot-route" --hotspot-clean
tc filter show dev softap ingress |grep "pref 19" >/dev/null
tc filter del dev softap ingress pref 19
test ! -e /sys/class/net/dltap0
test -z "$(tc filter show dev softap ingress)"
test -z "$(tc filter show dev softap egress)"
tc qdisc show dev softap | grep clsact >/dev/null
echo 'Hotspot-first, quarantine before shutdown and recovery after SIGKILL OK'
