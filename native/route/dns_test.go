package main

import (
	"net"
	"testing"
)

func TestDNSPortPair(t *testing.T) {
	for _, proto := range []string{"udp4", "tcp4"} {
		var address string
		if proto == "udp4" {
			c, err := net.ListenPacket(proto, "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			address = c.LocalAddr().String()
		} else {
			c, err := net.Listen(proto, "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			address = c.Addr().String()
		}
		if _, _, err := listenDNS(net.ListenConfig{}, "4", address, false); err == nil {
			t.Fatal("moved transparent listener")
		}
		tcp, udp, err := listenDNS(net.ListenConfig{}, "4", address, true)
		if err != nil {
			t.Fatal(err)
		}
		if tcp.Addr().String() == address || tcp.Addr().String() != udp.LocalAddr().String() {
			t.Fatal(proto)
		}
		tcp.Close()
		udp.Close()
	}
}
