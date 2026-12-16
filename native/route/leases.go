package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"os"
	"time"
)

// A client may reuse a cached DNS answer after a LAN or discovery toggle.
// Copy only unexpired routes from the same blacklist, over a private Unix
// socket inside the session directory. No query names or IPs are saved to disk.
func (r *resolver) shareLeases(id int) error {
	peer := fmt.Sprintf("../%d/", table+alternateTable-id)
	if _, err := os.Stat(peer + "rules"); err == nil && r.p.mode == "black" && !r.p.fresh {
		previous, err := os.ReadFile(peer + "rules")
		if err != nil {
			return err
		}
		current, err := os.ReadFile("rules")
		if err != nil {
			return err
		}
		prior, err := os.ReadFile(peer + "policy")
		if err != nil {
			return err
		}
		old, err := readPolicy(string(prior))
		if err != nil {
			return err
		}
		if bytes.Equal(previous, current) && old.mode == "black" && old.dnsMode == r.p.dnsMode && old.customDNS == r.p.customDNS && old.homeDNS == r.p.homeDNS && old.directDNS == r.p.directDNS && old.uplink == r.p.uplink {
			if err := r.inherit(peer + "leases.sock"); err != nil {
				return err
			}
		}
	}
	if r.p.mode != "black" {
		return nil
	}
	listener, err := net.Listen("unix", "leases.sock")
	if err != nil {
		// Keep a first connection usable on ROMs which deny Unix sockets.
		// A later same-list edit will fail to inherit and keep the old policy.
		return nil
	}
	go func() {
		for {
			c, err := listener.Accept()
			if err != nil {
				return
			}
			go r.serveLeases(c)
		}
	}()
	return nil
}

// The old resolver keeps serving until the supervisor retires it. Take the
// snapshot and attach its successor under the same lock as remember().
type leaseMirror struct {
	conn    net.Conn
	ack     chan byte
	stalled bool
}

func (r *resolver) serveLeases(c net.Conn) {
	defer c.Close()
	m := &leaseMirror{conn: c, ack: make(chan byte, 1)}
	r.mu.Lock()
	c.SetWriteDeadline(time.Now().Add(2 * time.Second))
	err := json.NewEncoder(c).Encode(r.expires)
	if err == nil {
		r.mirror = m
	}
	r.mu.Unlock()
	if err != nil {
		return
	}
	// EOF also detaches a discarded staging table, without a control message.
	var status [1]byte
	for {
		if _, err := c.Read(status[:]); err != nil {
			break
		}
		m.ack <- status[0]
	}
	close(m.ack)
	r.mu.Lock()
	if r.mirror == m {
		r.mirror = nil
	}
	r.mu.Unlock()
}

func (m *leaseMirror) send(ip netip.Addr, expiry time.Time) error {
	// An ACK timeout isn't a rollback. Keep the handoff closed to new
	// answers until the supervisor retires us or the peer disconnects.
	if m.stalled {
		return fmt.Errorf("DNS handoff stalled")
	}
	m.conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	if err := json.NewEncoder(m.conn).Encode(map[netip.Addr]time.Time{ip: expiry}); err != nil {
		m.stalled = true
		return err
	}
	select {
	case ack := <-m.ack:
		if ack != '+' {
			return fmt.Errorf("DNS route not acknowledged")
		}
		return nil
	case <-time.After(2 * time.Second):
		m.stalled = true
		return fmt.Errorf("DNS handoff timed out")
	}
}

func (r *resolver) inherit(socket string) error {
	c, err := net.DialTimeout("unix", socket, time.Second)
	if err != nil {
		return err
	}
	c.SetReadDeadline(time.Now().Add(2 * time.Second))
	decoder := json.NewDecoder(c)
	var learned map[netip.Addr]time.Time
	if err = decoder.Decode(&learned); err != nil {
		c.Close()
		return err
	}
	c.SetReadDeadline(time.Time{})
	for ip, expires := range learned {
		if err := r.installLease(ip, expires); err != nil {
			c.Close()
			return err
		}
	}
	go func() {
		defer c.Close()
		for {
			var delta map[netip.Addr]time.Time
			if decoder.Decode(&delta) != nil {
				return
			}
			status := byte('+')
			r.mu.Lock()
			for ip, expires := range delta {
				if r.installLease(ip, expires) != nil {
					status = '-'
				}
			}
			r.mu.Unlock()
			if _, err := c.Write([]byte{status}); err != nil {
				return
			}
		}
	}()
	return nil
}
