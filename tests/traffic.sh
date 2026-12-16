#!/usr/bin/env bash
# Only isolated veth links. No packets leave the two test namespaces.
set -euo pipefail
cd "$(dirname "$0")/.."
export BASE="$PWD"
if [ "${1:-}" = --android ]; then
    SDK_PLATFORM=${ANDROID_TEST_PLATFORM:-"$ANDROID_HOME/platforms/android-36/android.jar"}
    work=${ANDROID_TEST_WORK:-"$PWD/build/android-tests"}
    export LIVE_CLASSES="$work/testclasses:$PWD/build/classes:$PWD/build/tools/zxing-core.jar:$work/jars/*:$SDK_PLATFORM"
    export PATH="$work/bin:$PATH"
    test "$(command -v su)" = "$work/bin/su"
    cmp tests/android/fake-su "$work/bin/su"
else
    unset LIVE_CLASSES
fi
mkdir -p build
(cd native/route && CGO_ENABLED=0 go build -mod=readonly -o "$BASE/build/policy-observe" .)
unshare -n bash -eu <<'LAB'
unshare -n sleep 90 &
peer=$!
trap 'kill "$peer" 2>/dev/null || :' EXIT
for i in $(seq 1 50); do
    [ "$(readlink /proc/$$/ns/net)" = "$(readlink /proc/$peer/ns/net)" ] || break
    sleep .02
done
test "$(readlink /proc/$$/ns/net)" != "$(readlink /proc/$peer/ns/net)"
remote(){ nsenter -t "$peer" -n "$@"; }
ip link set lo up
remote ip link set lo up
for pair in wlan0:192.0.2 dltap0:192.168.123 dlwg0:10.20.20; do
    iface=${pair%:*}
    prefix=${pair#*:}
    ip link add "$iface" type veth peer name "r$iface" netns "$peer"
    ip addr add "$prefix.210/24" dev "$iface"
    ip link set "$iface" up
    remote ip addr add "$prefix.1/24" dev "r$iface"
    remote ip link set "r$iface" up
done
ip -6 addr add 2001:db8::210/64 dev wlan0 nodad
remote ip -6 addr add 2001:db8::1/64 dev rwlan0 nodad
ip -4 route add 192.168.123.0/24 dev dltap0 table 41980
ip -4 route add 10.20.20.0/24 dev dlwg0 table 41980
ip -4 rule add priority 8841 to 10.20.20.0/24 lookup 41980
ip -4 rule add priority 8842 to 192.168.123.0/24 lookup 41980
ip -4 route add default via 192.168.123.1 dev dltap0 onlink table 41981
ip -4 rule add priority 8844 to 198.51.100.0/24 lookup 41981
export peer
timeout 65 python3 - <<'PY'
import json, os, socket, struct, subprocess

peer = os.environ['peer']
server = subprocess.Popen(['nsenter', '-t', peer, '-n', 'python3', '-u', '-c', """
import socket, struct
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.bind(('192.0.2.1', 53))
print('READY')
data, addr = s.recvfrom(512)
answer = data[:2] + struct.pack('!5H', 0x8180, 1, 1, 0, 0) + data[12:]
answer += struct.pack('!HHHIH4s', 0xc00c, 1, 1, 45, 4, socket.inet_aton('192.168.123.1'))
s.sendto(answer, addr)
"""], stdout=subprocess.PIPE)
assert server.stdout.readline() == b'READY\n'
p = subprocess.Popen(['build/policy-observe', '--observe'], stdin=subprocess.PIPE, stdout=subprocess.PIPE)

def read(ip, iface, port, kind):
    raw = p.stdout.readline()
    assert b'not-for-the-monitor' not in raw and raw, raw
    row = json.loads(raw)
    assert (row['IP'],row['Device'],row['Port'],row['Protocol']) == (ip,iface,port,kind), row
    return row

try:
    assert p.stdout.readline()==b'READY\n'
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.settimeout(2)
        query = struct.pack('!6H', 101, 0x0100, 1, 0, 0, 0) + b'\x03nas\x04home\x04arpa\0\0\1\0\1'
        s.sendto(query, ('192.0.2.1', 53))
        assert s.recv(512)[-4:] == socket.inet_aton('192.168.123.1')
        q=read('192.0.2.1','wlan0',53,'UDP')
        assert q['Domain']=='nas.home.arpa' and q['Source']=='query', q
        result=read('192.0.2.1','wlan0',53,'UDP')
        assert result['Source']=='dns-result' and result['Status']=='NOERROR' and result['Token']==q['Token'], result
        with socket.socket() as tcp:
            tcp.settimeout(1)
            tcp.connect_ex(('192.168.123.1',443))
        service=read('192.168.123.1','dltap0',443,'TCP')
        assert service['Source']=='answer' and service['Domain']=='nas.home.arpa', service
        assert (service['Table'],service['Prefix'])==(41980,'192.168.123.0/24'), service
        s.sendto(b'not-for-the-monitor', ('198.51.100.92', 4242))
        routed=read('198.51.100.92','dltap0',4242,'UDP')
        assert (routed['Table'],routed['Prefix'],routed['Gateway'])==(41981,'0.0.0.0/0','192.168.123.1'), routed
        for i in range(12):
            s.sendto(b'not-for-the-monitor', ('10.20.20.1', 2800))
        assert read('10.20.20.1','dlwg0',2800,'UDP')['Domain']==''
        p.stdin.write(b'd')
        p.stdin.flush()
        import time
        time.sleep(0.1)
        s.sendto(b'not-for-the-monitor', ('10.20.20.1', 2800))
        s.sendto(b'not-for-the-monitor', ('127.0.0.1', 1234))
        with socket.socket(socket.AF_INET6,socket.SOCK_DGRAM) as v6:
            v6.sendto(b'not-for-the-monitor',('2001:db8::1',8443))
        read('2001:db8::1','wlan0',8443,'UDP')
        import signal
        os.kill(p.pid,signal.SIGSTOP)
        os.waitpid(p.pid,os.WUNTRACED)
        # Commands and previously captured frames are both waiting when the observer resumes.
        s.sendto(query, ('192.0.2.1', 53))
        p.stdin.write(b'c')
        p.stdin.flush()
        os.kill(p.pid,signal.SIGCONT)
        assert p.stdout.readline()==b'CLEARED\n'
        s.sendto(b'not-for-the-monitor', ('192.168.123.1', 443))
        assert read('192.168.123.1','dltap0',443,'UDP')['Domain']==''
    # A source address assigned while recording should work from the first packet.
    subprocess.run(['ip','addr','add','192.0.2.211/24','dev','wlan0'], check=True)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as moved:
        moved.bind(('192.0.2.211',0))
        moved.sendto(b'address-change', ('192.0.2.1', 9876))
        assert read('192.0.2.1','wlan0',9876,'UDP')['Local']=='192.0.2.211'
    p.stdin.close()
    assert p.wait(timeout=3)==0 and not p.stdout.read()
    assert server.wait(timeout=2)==0
    print('Observed real TCP, UDP, IPv6, DNS, interface choice, UDP coalescing, clear and EOF shutdown OK')
    if os.getenv('LIVE_CLASSES'):
        server = subprocess.Popen(server.args, stdout=subprocess.PIPE)
        assert server.stdout.readline()==b'READY\n'
        env = dict(os.environ, DROIDLAN_TEST_NS=os.readlink('/proc/self/ns/net'))
        subprocess.run(['java', '-Xmx700m', '-cp', env['LIVE_CLASSES'], 'org.junit.runner.JUnitCore',
                        'net.droidlan.TrafficLiveTest'], env=env, check=True, timeout=45)
        assert server.wait(timeout=2)==0
finally:
    for child in (p,server):
        if child.poll() is None:
            child.kill()
            child.wait()
PY
LAB
