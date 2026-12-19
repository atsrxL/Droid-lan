"""Local fake resolvers for the isolated Linux network namespace only."""
import socket
import socketserver
import struct
import sys
import threading
import time


def answer(data, addr):
    # Both the physical network and DHCP servers answer. A leaked query
    # therefore produces a distinguishable response, not a timeout.
    result = "93.184.216.35"
    if addr == "198.18.0.2":
        result = "93.184.216.34"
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


def query(name, tcp, expect, dst="192.0.2.53", kind=1):
    body = b"".join(bytes([len(part)]) + part.encode() for part in name.split("."))
    packet = struct.pack("!HHHHHH", 1234, 256, 1, 0, 0, 0) + body + struct.pack("!BHH", 0, kind, 1)
    with socket.socket(socket.AF_INET6 if ":" in dst else socket.AF_INET, socket.SOCK_STREAM if tcp else socket.SOCK_DGRAM) as sock:
        sock.settimeout(7)
        if not tcp:
            sock.bind(("::" if ":" in dst else "0.0.0.0", 39102))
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


if sys.argv[1] == "tunnel":
    for address in ("198.18.0.2", "198.18.0.3", "192.0.2.53", "2001:db8:1::53"):
        for backend, handler in [(socketserver.UDPServer, UDP), (socketserver.TCPServer, TCP)]:
            if ":" in address:
                backend = type("V6", (backend,), {"address_family": socket.AF_INET6})
            server = backend((address, 53), handler)
            dev = b"rvx" if address.startswith("198.18.") else b"wan1"
            server.socket.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, dev + b"\0")
            threading.Thread(target=server.serve_forever, daemon=True).start()
    with open("dns.ready", "w") as ready:
        ready.write("ready")
    while True:
        time.sleep(5)
elif sys.argv[1] == "bound":
    for dst in ("192.0.2.53", "2001:db8:1::53"):
        for tcp in (False, True):
            with socket.socket(socket.AF_INET6 if ":" in dst else socket.AF_INET,
                               socket.SOCK_STREAM if tcp else socket.SOCK_DGRAM) as s:
                s.settimeout(1)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"wan0\0")
                try:
                    s.connect((dst, 53))
                    if not tcp:
                        s.send(b"\x00" * 12)
                        s.recv(1024)
                except OSError:
                    continue
                raise AssertionError(("bound DNS escaped", dst, tcp))
elif sys.argv[1] in ("probe", "records", "v4"):
    for tcp in (False, True):
        for dst in ("192.0.2.53", "2001:db8:1::53"):
            if sys.argv[1] == "records":
                for kind in (28, 64, 65):
                    query("dual.test", tcp, False, dst, kind)
            elif sys.argv[1] != "v4" or ":" not in dst:
                query(sys.argv[2], tcp, None if sys.argv[3] == "SERVFAIL" else sys.argv[3], dst)
else:
    raise SystemExit("unknown probe")
