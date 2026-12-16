"""Local fake resolvers for the isolated Linux network namespace only."""
import socket
import socketserver
import struct
import sys
import threading
import time


def answer(data, addr):
    result = "93.184.216.34" if addr == "172.25.1.53" else "93.184.216.35"
    if addr == "198.18.0.2":
        result = "93.184.216.34"
        if b"\x07youtube\x03com" in data:
            result = "198.18.1.58"
        elif b"\x04home\x04arpa" in data or b"\x03nas\0" in data or b"\x05house\x07example\x02cn" in data:
            result = "192.168.125.42"
    if addr == "198.18.0.2" and b"\x06broken\x04test" in data:
        return data[:2] + struct.pack("!HHHHH", 0x8182, 1, 0, 0, 0) + data[12:]
    kind = struct.unpack("!H", data[-4:-2])[0]
    bad = b"\x06bad-ip" in data
    if bad:
        result = "198.18.1.58"
    payload = socket.inet_aton(result)
    if kind == 28:
        payload = socket.inet_pton(socket.AF_INET6, "2001:db8::1")
    if kind in (64, 65):
        payload = struct.pack("!HBHH", 1, 0, 4, 4) + payload
    extra = b""
    if kind == 15:
        extra = struct.pack("!HHHIH4s", 0xC00C, 1, 1, 10, 4, payload)
        payload = struct.pack("!HH", 5, 0xC00C)
    record = struct.pack("!HHHIH", 0xC00C, kind, 1, 10, len(payload)) + payload
    return data[:2] + struct.pack("!HHHHH", 0x8180, 1, 1, 0, int(bool(extra))) + data[12:] + record + extra


def frame(data):
    return struct.pack("!H", len(data)) + data


class UDP(socketserver.BaseRequestHandler):
    def handle(self):
        data, sock = self.request
        sock.sendto(answer(data, self.server.server_address[0]), self.client_address)


class TCP(socketserver.StreamRequestHandler):
    def handle(self):
        length, = struct.unpack("!H", self.rfile.read(2))
        self.wfile.write(frame(answer(self.rfile.read(length), self.server.server_address[0])))


def query(name, tcp, expect, dst="192.168.1.53", kind=1):
    body = b"".join(bytes([len(part)]) + part.encode() for part in name.split("."))
    packet = struct.pack("!HHHHHH", 1234, 256, 1, 0, 0, 0) + body + struct.pack("!BHH", 0, kind, 1)
    with socket.socket(socket.AF_INET6 if ":" in dst else socket.AF_INET, socket.SOCK_STREAM if tcp else socket.SOCK_DGRAM) as sock:
        sock.settimeout(7)
        if not tcp:
            # Preserve the UDP 5-tuple across live updates.
            sock.bind(("::" if ":" in dst else "0.0.0.0", 39103 if sys.argv[1].startswith("legacy") or sys.argv[1]=="restored" else 39102))
        sock.connect((dst, 53))
        if tcp:
            sock.sendall(frame(packet))
            stream = sock.makefile("rb")
            length, = struct.unpack("!H", stream.read(2))
            result = stream.read(length)
        else:
            sock.send(packet)
            result = sock.recv(4096)
    if expect is None:
        assert result[3] & 15 == 2, (name, "expected SERVFAIL", result)
    elif isinstance(expect, bool):
        assert result[3] & 15 == 0 and int.from_bytes(result[6:8], "big") == int(expect), (kind, result)
    else:
        assert result[-4:] == socket.inet_aton(expect), (name, expect, repr(result[-4:]))


if sys.argv[1] in ("serve","tunnel"):
    tunnel=sys.argv[1]=="tunnel"
    addresses=["198.18.0.2","192.0.2.53"] if tunnel else ["172.25.1.53", "192.168.1.53", "198.18.0.2", "203.0.113.53", "2001:db8:1::53"]
    for address in addresses:
        for backend, handler in [(socketserver.UDPServer, UDP), (socketserver.TCPServer, TCP)]:
            if ":" in address:
                backend = type("V6", (backend,), {"address_family": socket.AF_INET6})
            server = backend((address, 53), handler)
            # Force queries to arrive on the correct link. Each IP is reachable
            # through either namespace interface, which alone would mask a routing bug.
            dev = b"home" if address in ["172.25.1.53", "198.18.0.2"] else b"wifi"
            if tunnel:
                dev = b"rvx" if address=="198.18.0.2" else b"wan1"
            server.socket.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, dev+b"\0")
            threading.Thread(target=server.serve_forever, daemon=True).start()
    with open("dns.ready", "w") as ready:
        ready.write("ready")
    while True:
        time.sleep(5)
elif sys.argv[1] == "bound":
    for dst in ("192.168.1.53","2001:db8:1::53"):
        for tcp in (False,True):
            with socket.socket(socket.AF_INET6 if ":" in dst else socket.AF_INET, socket.SOCK_STREAM if tcp else socket.SOCK_DGRAM) as s:
                s.settimeout(1)
                s.setsockopt(socket.SOL_SOCKET,socket.SO_BINDTODEVICE,b"physical\0")
                try:
                    s.connect((dst,53))
                    if not tcp:
                        s.send(b"\x00"*12)
                        s.recv(1024)
                except OSError:
                    continue
                raise AssertionError(("bound DNS escaped",dst,tcp))
    with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as s:
        s.setsockopt(socket.SOL_SOCKET,socket.SO_BINDTODEVICE,b"physical\0")
        try:
            s.sendto(b"bound",("198.18.1.58",443))
        except OSError:
            pass
    print("App sockets pinned to the physical interface cannot bypass DNS policy OK")
elif sys.argv[1] == "records":
    for tcp in (False, True):
        for kind in (1, 15, 64, 65):
            query("bad-ip.test", tcp, None, kind=kind)
        for kind in (28, 64, 65):
            query("nas.home.arpa", tcp, False, kind=kind)
            query("nas.house.example.cn", tcp, False, kind=kind)
            query("public.test", tcp, True, kind=kind)
    print("A, MX glue, AAAA, HTTPS and SVCB policy OK")
elif sys.argv[1] == "probe":
    # Non-root app traffic, including TCP and a client configured for IPv6 DNS.
    for tcp in (False,True):
        for dst in ("192.0.2.53", "2001:db8:1::53"):
            query(sys.argv[2], tcp, sys.argv[3], dst)
elif sys.argv[1] == "policy":
    mode, strategy = sys.argv[2:]
    for dst in ["192.168.1.53", "2001:db8:1::53"]:
        for tcp in (False, True):
            for name, kind in [
                ("www.baidu.com", "cn"), ("sub.domain.cn", "cn"),
                ("www.youtube.com", "hit"), ("nas.home.arpa", "lan"),
                ("nas", "lan"), ("nas.house.example.cn", "lan"), ("unrecognized.test", "unknown"),
                ("notbaidu.com.invalid", "unknown"), ("x.tunnel.test", "hit")
            ]:
                home = kind == "lan" or mode == "global" or mode == "white" and kind != "cn" or mode == "black" and kind == "hit"
                if strategy != "follow":
                    home = strategy in ("home", "custom-home") or strategy == "smart" and kind != "cn"
                expected = "93.184.216.35"
                if home:
                    expected = "93.184.216.34"
                    if strategy != "custom-home":
                        if kind == "lan":
                            expected = "192.168.125.42"
                        if name == "www.youtube.com":
                            expected = "198.18.1.58"
                try:
                    query(name, tcp, expected, dst)
                except Exception as ex:
                    raise AssertionError((mode, strategy, name, dst, "TCP" if tcp else "UDP", expected)) from ex
    print(mode, strategy, "IPv4/IPv6 UDP + TCP domain selection and egress OK")
elif sys.argv[1].startswith("legacy"):
    for tcp in (False,True):
        query("www.youtube.com",tcp,"198.18.1.58" if sys.argv[1]=="legacy" else "93.184.216.35")
        try:
            query("www.youtube.com",tcp,"93.184.216.35","2001:db8:1::53")
        except OSError:
            pass
        else:
            raise AssertionError("unintercepted IPv6 DNS traffic")
elif sys.argv[1] == "failure":
    for dst in ["192.168.1.53", "2001:db8:1::53"]:
        for tcp in (False, True):
            query("broken.test", tcp, None, dst)
    print("No local fallback for failed/missing home DNS OK")
elif sys.argv[1] in ("direct", "restored"):
    for tcp in (False, True):
        query("x.tunnel.test", tcp, "93.184.216.35")
    print("DNS restored after disconnect OK")
else:
    for tcp in (False, True):
        query("x.tunnel.test", tcp, "93.184.216.34")
        query("x.direct.tunnel.test", tcp, "93.184.216.35")
        query("untouched.test", tcp, "93.184.216.35")
    print("DNS over UDP/TCP, suffix, exception, ordinary direct OK")
