package main

import (
	"encoding/json"
	"net"
	"net/netip"
	"path/filepath"
	"testing"
	"time"
)

func TestInheritKeepsDeadlineAndSkipsExpiredAndFixed(t *testing.T) {
	socket := filepath.Join(t.TempDir(), "dns")
	listener, err := net.Listen("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	active := netip.MustParseAddr("93.184.216.34")
	expired := netip.MustParseAddr("93.184.216.35")
	static := netip.MustParseAddr("93.184.216.36")
	expiry := time.Now().Add(42 * time.Second)
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		json.NewEncoder(conn).Encode(map[netip.Addr]time.Time{
			active: expiry, expired: time.Now().Add(-time.Second), static: expiry,
		})
	}()
	var changes []netip.Addr
	r := resolver{
		fixed:   plan{host(static): direct},
		expires: map[netip.Addr]time.Time{},
		change: func(ip netip.Addr, add bool) error {
			if add != (len(changes) == 0) {
				t.Fatal("expected one add, then one expiry")
			}
			changes = append(changes, ip)
			return nil
		},
	}
	if err := r.inherit(socket); err != nil {
		t.Fatal(err)
	}
	if len(r.expires) != 1 || !r.expires[active].Equal(expiry) {
		t.Fatal("learned route TTL changed")
	}
	r.prune(expiry.Add(time.Second))
	if len(r.expires) != 0 || len(changes) != 2 || changes[0] != active || changes[1] != active {
		t.Fatal("expired or fixed route incorrectly handed over")
	}
}
