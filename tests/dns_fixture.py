"""Local fake resolvers for the isolated Linux network namespace only."""
import errno
from pathlib import Path
import socket
import socketserver
import struct
import sys
import threading
import time

V4 = "192.0.2.53"
V6 = "2001:db8:1::53"
LINK = "fe80::53"


def endpoint(address, dev):
    if address == LINK:
        # Equivalent to fe80::53%wan0 on the client. Interface indices
        # belong to the caller's namespace, not to the test host.
        return address, 53, 0, socket.if_nametoindex(dev)
    return address, 53


def answer(data, addr):
    # Both the physical network and DHCP servers answer. A leaked query
    # therefore produces a distinguishable response, not a timeout.
    result = "93.184.216.35"
    if addr == "198.18.0.2":
        result = "93.184.216.34"
        if b"\x04mark\x04test\0" in data:
            # Hold the real upstream socket open for ss in the client ns.
            held = Path("dns.held")
            held.touch()
            deadline = time.monotonic() + 3
            while held.exists() and time.monotonic() < deadline:
                time.sleep(.01)
        if b"\x07youtube\x03com" in data:
            result = "198.18.1.58"
        elif b"\x04home\x04arpa" in data:
            result = "192.168.125.42"
        elif b"\x06broken\x04test" in data:
            return data[:2] + struct.pack("!HHHHH", 0x8182, 1, 0, 0, 0) + data[12:]
    elif addr == "198.18.0.3":
        result = "93.184.216.36"
    kind = struct.unpack("!H", data[-4:-2])[0]
    payload = socket.inet_aton(result)
    if kind == 28:
        payload = socket.inet_pton(socket.AF_INET6, "2001:db8::1")
    if kind in (64, 65):
        payload = struct.pack("!HBHH", 1, 0, 4, 4) + payload
    record = struct.pack("!HHHIH", 0xC00C, kind, 1, 10, len(payload)) + payload
    return data[:2] + struct.pack("!HHHHH", 0x8180, 1, 1, 0, 0) + data[12:] + record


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


def query(name, tcp, expect, dst=V4, kind=1, *, bind=False, reject_ok=False):
    body = b"".join(bytes([len(part)]) + part.encode() for part in name.split("."))
    packet = struct.pack("!HHHHHH", 1234, 256, 1, 0, 0, 0) + body + struct.pack("!BHH", 0, kind, 1)
    target = endpoint(dst, "wan0")
    with socket.socket(socket.AF_INET6 if ":" in dst else socket.AF_INET, socket.SOCK_STREAM if tcp else socket.SOCK_DGRAM) as sock:
        # Setup failures must not count as successful leak prevention.
        if bind:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"wan0\0")
        assert sock.getsockopt(socket.SOL_SOCKET, socket.SO_MARK) == 0
        sock.settimeout(1 if reject_ok else 7)
        # Fresh tuples across disconnects avoid reusing a previous session's
        # conntrack NAT mapping when checking the rule set of the next one.
        try:
            sock.connect(target)
            if tcp:
                sock.sendall(frame(packet))
                with sock.makefile("rb") as stream:
                    length, = struct.unpack("!H", stream.read(2))
                    result = stream.read(length)
            else:
                sock.send(packet)
                result = sock.recv(4096)
        except OSError as exc:
            if reject_ok and (isinstance(exc, socket.timeout) or exc.errno in (
                errno.EACCES, errno.EPERM, errno.ECONNREFUSED, errno.ECONNRESET,
                errno.ENETUNREACH, errno.EHOSTUNREACH, errno.ETIMEDOUT,
            )):
                return
            raise
    assert result[:2] == packet[:2] and result[2] & 128, (name, target, tcp, result)
    assert expect != "blocked", ("unexpected IPv6 DNS response", target, tcp, result)
    if expect is None:
        assert result[3] & 15 == 2, (name, "expected SERVFAIL", result)
    elif isinstance(expect, bool):
        assert result[3] & 15 == 0 and int.from_bytes(result[6:8], "big") == int(expect), (kind, result)
    else:
        assert result[3] & 15 == 0 and result[-4:] == socket.inet_aton(expect), (name, target, tcp, expect, result)


if sys.argv[1] == "tunnel":
    for address in ("198.18.0.2", "198.18.0.3", V4, V6, LINK):
        for backend, handler in [(socketserver.UDPServer, UDP), (socketserver.TCPServer, TCP)]:
            if ":" in address:
                backend = type("V6", (backend,), {"address_family": socket.AF_INET6})
            server = backend(endpoint(address, "wan1"), handler)
            dev = b"rvx" if address.startswith("198.18.") else b"wan1"
            server.socket.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, dev + b"\0")
            threading.Thread(target=server.serve_forever, daemon=True).start()
    with open("dns.ready", "w") as ready:
        ready.write("ready")
    while True:
        time.sleep(5)
elif sys.argv[1] == "mark":
    dst = {"4": V4, "6": V6, "scope": LINK}[sys.argv[3]]
    query("mark.test", sys.argv[2] == "tcp", "93.184.216.34", dst)
elif sys.argv[1] == "scope":
    # A sin6_scope_id alone models the link-local nameserver used by netd.
    # After SCOPE is acknowledged, a rejection or timeout is a test failure.
    name, expected = sys.argv[2:]
    for tcp in (False, True):
        query(name, tcp, None if expected == "SERVFAIL" else expected, LINK)
elif sys.argv[1] == "bound":
    mode = sys.argv[2]
    for tcp in (False, True):
        for dst, bind in ((V4, True), (V6, True), (LINK, False), (LINK, True)):
            expected = "93.184.216.35" if mode == "physical" else "93.184.216.34"
            if mode == "blocked" and dst != V4:
                expected = "blocked"
            query("scoped.test", tcp, expected, dst, bind=bind, reject_ok=mode != "physical")
elif sys.argv[1] == "blocked":
    for tcp in (False, True):
        query("blocked.test", tcp, "blocked", V6, reject_ok=True)
elif sys.argv[1] in ("probe", "records", "v4"):
    for tcp in (False, True):
        for dst in (V4, V6):
            if sys.argv[1] == "records":
                for kind in (28, 64, 65):
                    query("dual.test", tcp, False, dst, kind)
            elif sys.argv[1] != "v4" or ":" not in dst:
                query(sys.argv[2], tcp, None if sys.argv[3] == "SERVFAIL" else sys.argv[3], dst)
else:
    raise SystemExit("unknown probe")
