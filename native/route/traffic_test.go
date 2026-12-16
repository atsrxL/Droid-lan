package main

import (
	"encoding/binary"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/miekg/dns"
)

func TestFlowHeaders(t *testing.T) {
	// SYN with IPv4 options: deliberately end the slice directly after the flags.
	v4 := make([]byte, 38)
	v4[0], v4[9] = 0x46, 6
	copy(v4[12:], []byte{192, 0, 2, 1, 192, 0, 2, 2})
	binary.BigEndian.PutUint16(v4[24:], 12345)
	binary.BigEndian.PutUint16(v4[26:], 443)
	v4[37] = 2
	for i := 0; i < len(v4); i++ {
		if _, _, ok := packetFlow(v4[:i], 2); ok {
			t.Fatal("short IPv4", i)
		}
	}
	k, body, ok := packetFlow(v4, 2)
	if !ok || k.udp || k.src.String() != "192.0.2.1:12345" || k.dst.String() != "192.0.2.2:443" || body != nil {
		t.Fatal(k)
	}
	for _, flag := range []byte{0, 0x12, 0x10, 0x18} {
		v4[37] = flag
		if _, _, ok := packetFlow(v4, 2); ok {
			t.Fatal("non-opening TCP packet")
		}
	}
	v4[37] = 2
	v4[7] = 1
	if _, _, ok := packetFlow(v4, 2); ok {
		t.Fatal("fragment")
	}

	v6 := make([]byte, 48)
	v6[0], v6[6] = 0x60, 17
	copy(v6[8:], net.ParseIP("2001:db8::1").To16())
	copy(v6[24:], net.ParseIP("2001:db8::2").To16())
	binary.BigEndian.PutUint16(v6[42:], 8443)
	for i := 0; i < len(v6); i++ {
		if _, _, ok := packetFlow(v6[:i], 5); ok {
			t.Fatal("short IPv6", i)
		}
	}
	k, body, ok = packetFlow(append(v6, []byte("no application data")...), 5)
	if !ok || !k.udp || k.dst.String() != "[2001:db8::2]:8443" || body != nil {
		t.Fatal(k)
	}
}

func TestObservedFlows(t *testing.T) {
	now := time.Unix(1234, 0)
	tracker := newFlowTracker()
	k := flowKey{2, netip.MustParseAddrPort("192.0.2.2:55000"), netip.MustParseAddrPort("192.0.2.1:443"), true}
	if _, ok := tracker.accept(k, "wlan0", false, nil, now); ok {
		t.Fatal("incoming")
	}
	e, ok := tracker.accept(k, "wlan0", true, nil, now)
	if !ok || e.Protocol != "UDP" || e.Port != 443 || e.Device != "wlan0" || e.Domain != "" || e.Local != "192.0.2.2" {
		t.Fatal(e)
	}
	if _, ok := tracker.accept(k, "wlan0", true, nil, now.Add(time.Second)); ok {
		t.Fatal("same UDP burst")
	}
	k.iface = 3
	if _, ok := tracker.accept(k, "dltap0", true, nil, now.Add(time.Second)); !ok {
		t.Fatal("interface changed")
	}
	if _, ok := tracker.accept(k, "dltap0", true, nil, now.Add(8*time.Second)); !ok {
		t.Fatal("new burst")
	}
	k.udp = false
	if _, ok := tracker.accept(k, "dltap0", true, nil, now.Add(8*time.Second)); !ok {
		t.Fatal("TCP/UDP separation")
	}
	if _, ok := tracker.accept(k, "dltap0", true, nil, now.Add(9*time.Second)); ok {
		t.Fatal("SYN retransmission")
	}
	tracker.prune(now.Add(time.Minute))
	if len(tracker.recent) != 0 {
		t.Fatal("old flow not expired")
	}
}

func TestObservedDNS(t *testing.T) {
	tracker := newFlowTracker()
	now := time.Unix(1234, 0)
	client := netip.MustParseAddrPort("192.0.2.20:4321")
	server := netip.MustParseAddrPort("192.0.2.1:53")
	request := flowKey{2, client, server, true}
	reply := flowKey{2, server, client, true}
	target := netip.MustParseAddr("192.168.123.10")
	dest := flowKey{3, client, netip.AddrPortFrom(target, 443), false}
	msg := new(dns.Msg).SetQuestion("NAS.home.arpa.", dns.TypeA)
	answer := new(dns.Msg).SetReply(msg)
	for _, line := range []string{"nas.home.arpa. 12 IN CNAME box.home.arpa.", "box.home.arpa. 120 IN A 192.168.123.10", "unrelated.test. 60 IN A 192.168.123.99"} {
		rr, err := dns.NewRR(line)
		if err != nil {
			t.Fatal(err)
		}
		answer.Answer = append(answer.Answer, rr)
	}
	pack := func(m *dns.Msg) []byte {
		data, err := m.Pack()
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	tracker.accept(reply, "wlan0", false, pack(answer), now)
	if len(tracker.names) > 0 {
		t.Fatal("unsolicited DNS")
	}
	e, ok := tracker.accept(request, "wlan0", true, pack(msg), now)
	if !ok || e.Source != "query" || e.Domain != "nas.home.arpa" || e.IP != "192.0.2.1" {
		t.Fatal(e)
	}
	wrong := answer.Copy()
	wrong.Id++
	tracker.accept(reply, "wlan0", false, pack(wrong), now)
	wrong = answer.Copy()
	wrong.Question[0].Name = "other.test."
	tracker.accept(reply, "wlan0", false, pack(wrong), now)
	wrongPeer := reply
	wrongPeer.src = netip.MustParseAddrPort("192.0.2.42:53")
	tracker.accept(wrongPeer, "wlan0", false, pack(answer), now)
	if len(tracker.names) > 0 {
		t.Fatal("mismatched DNS response")
	}
	replyEvent, ok := tracker.accept(reply, "wlan0", false, pack(answer), now)
	if !ok || replyEvent.Status != "NOERROR" || replyEvent.Token != e.Token || replyEvent.Answers != "192.168.123.10" || replyEvent.Source != "dns-result" || replyEvent.IP != "192.0.2.1" || replyEvent.Qtype != "A" || len(tracker.names) != 1 || tracker.names[target].until != now.Add(12*time.Second) {
		t.Fatal(replyEvent, tracker.names)
	}
	e, ok = tracker.accept(dest, "dltap0", true, nil, now)
	if !ok || e.Source != "answer" || e.Domain != "nas.home.arpa" || e.Device != "dltap0" || e.IP != target.String() {
		t.Fatal(e)
	}
	// Two names sharing an address cannot establish which service owns a connection.
	msg.SetQuestion("photos.home.arpa.", dns.TypeA)
	answer.SetReply(msg)
	rr, _ := dns.NewRR("photos.home.arpa. 120 IN A 192.168.123.10")
	answer.Answer = []dns.RR{rr}
	tracker.accept(request, "wlan0", true, pack(msg), now)
	tracker.accept(reply, "wlan0", false, pack(answer), now)
	dest.src = netip.AddrPortFrom(client.Addr(), 54321)
	if e, ok = tracker.accept(dest, "dltap0", true, nil, now); !ok || e.Domain != "" {
		t.Fatal("ambiguous address", e)
	}
	// AAAA is valid until the TTL, with an upper bound of five minutes.
	msg.SetQuestion("v6.test.", dns.TypeAAAA)
	answer.SetReply(msg)
	rr, _ = dns.NewRR("v6.test. 86400 IN AAAA 2001:db8::1")
	answer.Answer = []dns.RR{rr}
	tracker.accept(request, "wlan0", true, pack(msg), now)
	tracker.accept(reply, "wlan0", false, pack(answer), now)
	dest.dst = netip.MustParseAddrPort("[2001:db8::1]:443")
	if e, ok = tracker.accept(dest, "wlan0", true, nil, now); !ok || e.Domain != "v6.test" {
		t.Fatal(e)
	}
	if e, ok = tracker.accept(dest, "wlan0", true, nil, now.Add(301*time.Second)); !ok || e.Domain != "" {
		t.Fatal("stale name", e)
	}
	tracker.prune(now.Add(320 * time.Second))
	if len(tracker.names)+len(tracker.pending)+len(tracker.recent) != 0 {
		t.Fatal("stale entries")
	}
}
