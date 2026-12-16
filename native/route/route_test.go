package main

import (
	"fmt"
	"github.com/miekg/dns"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRuleAcceptance(t *testing.T) {
	var cn, gfw strings.Builder
	gfw.WriteString("[AutoProxy 0.2.9]\n")
	for i := 0; i < 1000; i++ {
		fmt.Fprintf(&cn, "1.1.%d.%d/32\n", i/256, i%256)
		fmt.Fprintf(&gfw, "||site%d.test\n", i)
	}
	for _, tc := range []struct {
		mode, data string
		valid      bool
	}{
		{"white", cn.String(), true},
		{"white", cn.String() + "10.0.0.0/8\n", false},
		{"white", strings.Repeat("1.1.1.1/32\n", 1000), false},
		{"black", gfw.String(), true},
		{"black", "[AutoProxy 0.2.9]\n" + strings.Repeat("||example.org\n", 1000), false},
		{"black", gfw.String() + "\x00", false},
	} {
		_, _, err := readRules(tc.mode, strings.NewReader(tc.data))
		if (err == nil) != tc.valid {
			t.Fatalf("%s valid=%v: %v", tc.mode, tc.valid, err)
		}
	}
}

func policyFor(t *testing.T, fields string) policy {
	p, e := readPolicy(fields + " 203.0.113.10 192.168.121.2/24 192.168.121.1 8.8.8.8 192.168.121.1 10.20.20.0/24 physical follow - keep -")
	if e != nil {
		t.Fatal(e)
	}
	return p
}
func TestModesAndPriority(t *testing.T) {
	cn, e := parseChina("# source\n114.114.0.0/16\n114.114.0.0/16\n")
	if e != nil || len(cn) != 1 {
		t.Fatal("country CIDR parse")
	}
	for _, s := range []string{"0.0.0.0/0", "10.0.0.0/8", "1.1.1.1/24", "1.1.1.0/24;id", "2001:db8::/32"} {
		if _, e = parseChina(s); e == nil {
			t.Fatalf("invalid prefix %s", s)
		}
	}
	lookup := func(routes plan, addr string) path {
		a := netip.MustParseAddr(addr)
		bits := -1
		best := direct
		for n, p := range routes {
			if n.Contains(a) && n.Bits() > bits {
				best = p
				bits = n.Bits()
			}
		}
		return best
	}
	for _, mode := range []string{"home", "white", "black", "global"} {
		for _, lan := range []string{"0", "1"} {
			r := policyFor(t, mode+" "+lan+" 0 1 1 1").routes(cn, nil)
			if (lookup(r, "1.1.1.1") == via) != (mode == "white" || mode == "global") ||
				(lookup(r, "114.114.114.114") == via) != (mode == "global") ||
				lookup(r, "203.0.113.10") != direct || lookup(r, "127.0.0.1") != direct ||
				(lookup(r, "172.16.20.11") == via) != (lan == "1") || lookup(r, "255.255.255.255") != broadcast ||
				lookup(r, "224.0.0.251") != direct || lookup(r, "239.255.255.250") != link || lookup(r, "224.0.0.252") != link {
				t.Fatalf("wrong priority %s lan=%s", mode, lan)
			}
		}
	}
	r := policyFor(t, "home 0 1 0 0 0").routes(nil, nil)
	if lookup(r, "224.0.0.251") != link || lookup(r, "239.255.255.250") != direct || lookup(r, "224.0.0.252") != direct {
		t.Fatal("isolated mDNS")
	}
}
func TestPolicyInput(t *testing.T) {
	for _, gw := range []string{"-", "192.168.121.2", "192.168.121.0", "192.168.121.255", "10.1.2.3"} {
		if _, err := readPolicy("global 0 0 0 0 0 1.1.1.1 192.168.121.2/24 " + gw + " - - 10.20.20.0/24 physical follow - keep -"); err == nil {
			t.Fatal("bad gw", gw)
		}
	}
	if _, err := readPolicy("home 0 0 0 0 0 1.1.1.1 192.168.121.2/24 - - - 10.20.20.0/24 physical follow - keep -"); err != nil {
		t.Fatal(err)
	}
	if _, err := readPolicy("white 0 0 0 0 0 10.20.20.4 192.168.121.2/24 192.168.121.1 - - 10.20.20.0/24 physical follow - keep -"); err == nil {
		t.Fatal("loop")
	}
}

func TestDNSEgress(t *testing.T) {
	list, err := domesticNames()
	if err != nil {
		t.Fatal(err)
	}
	for _, mode := range []string{"home", "white", "global", "black"} {
		p := policyFor(t, mode+" 1 0 0 0 0")
		if _, exempt := p.routes(nil, nil)[host(p.directDNS)]; exempt {
			t.Fatalf("unexpected public DNS exception in %s", mode)
		}
		if p.routes(nil, nil)[synthetic] != via {
			t.Fatal("synthetic IP must use the tunnel")
		}
		p.homeDNS = p.directDNS // same address on the two sides must not collapse the egress.
		p.customDNS = netip.MustParseAddr("1.1.1.1")
		for _, strategy := range []string{"follow", "home", "local", "smart", "custom", "custom-home"} {
			p.dnsMode = strategy
			r := resolver{p: p, domestic: list}
			for _, q := range []struct {
				name         string
				lan, cn, hit bool
			}{
				{"nAs.", true, false, false}, {"my.NAS.Home.Arpa.", true, false, false}, {"svc.lan.", true, false, false}, {"mail.local.", true, false, false},
				{"1.45.168.192.in-addr.arpa.", true, false, false}, {"2.1.21.172.in-addr.arpa.", true, false, false},
				{"www.bAiDu.com.", false, true, false}, {"host.cn.", false, true, false}, {"foreign.test.", false, false, true}, {"notbaidu.com.invalid.", false, false, false},
			} {
				server, dev := r.upstream(q.name, q.hit && mode == "black")
				home := q.lan || mode == "global" || mode == "white" && !q.cn || mode == "black" && q.hit
				if strategy != "follow" {
					home = strategy == "home" || strategy == "custom-home" || strategy == "smart" && !q.cn
				}
				want := p.directDNS
				if strings.HasPrefix(strategy, "custom") {
					want = p.customDNS
				}
				if server != want || home != (dev == "dltap0") || !home && dev != "physical" {
					t.Fatalf("%s %s %s: %v via %s", mode, strategy, q.name, server, dev)
				}
			}
		}
	}
	for _, s := range []string{"-", "0.0.0.0", "203.0.113.10", "192.168.121.2", "10.20.20.9"} {
		p, err := readPolicy("global 1 0 0 0 0 203.0.113.10 192.168.121.2/24 192.168.121.1 8.8.8.8 " + s + " 10.20.20.0/24 physical follow - keep -")
		if err != nil {
			t.Fatal(err)
		}
		r := resolver{p: p}
		ip, device := r.upstream("www.baidu.com.", false)
		if ip.IsValid() || device != "dltap0" {
			t.Fatal("unexpected fallback", s, ip, device)
		}
	}
}
func TestLeaseResolversAndZones(t *testing.T) {
	p, err := readPolicy("home 0 0 0 0 0 203.0.113.10 192.168.121.2/24 192.168.121.1 8.8.8.8 0.0.0.0,192.168.121.2,198.18.0.2,192.168.121.3 10.20.20.0/24 physical follow - fresh House.example.cn,lab.example")
	if err != nil || p.homeDNS.String() != "198.18.0.2" {
		t.Fatalf("DHCP DNS order: %v %v", p.homeDNS, err)
	}
	r := resolver{p: p, domestic: suffixes{"cn": true}}
	for _, mode := range []string{"follow", "smart"} {
		r.p.dnsMode = mode
		for _, name := range []string{"NAS.house.Example.cn.", "house.example.cn.", "desk.lab.example."} {
			if address, dev := r.upstream(name, false); dev != "dltap0" || address != p.homeDNS {
				t.Fatal(mode, name, address, dev)
			}
		}
		if _, dev := r.upstream("otherhouse.example.cn.", false); dev != "physical" {
			t.Fatal("partial label match")
		}
	}
}
func TestDNS(t *testing.T) {
	rules, e := parseDomains("[AutoProxy 0.2.9]\n||example.org\n@@||direct.example.org\n|http://host.test/\n|https://foo.test/path\n||1.2.3.4\n")
	if e != nil || !rules.match("A.Example.org.") || rules.match("x.direct.example.org") || rules.match("notexample.org") ||
		!rules.match("host.test") || rules.match("foo.test") || len(rules.ips) != 1 || rules.ignored != 1 {
		t.Fatal("domain matching", e)
	}
	now := time.Now()
	changed := map[string]bool{}
	r := resolver{p: policyFor(t, "black 0 0 0 0 0"), expires: map[netip.Addr]time.Time{}, change: func(ip netip.Addr, add bool) error { changed[ip.String()] = add; return nil }}
	msg := new(dns.Msg).SetQuestion("x.example.org.", dns.TypeA)
	msg.Answer = []dns.RR{&dns.CNAME{Hdr: dns.RR_Header{Name: "x.example.org."}, Target: "other.test."}}
	for _, ip := range []string{"93.184.216.34", "10.0.0.1", "192.168.121.12", "203.0.113.10", "224.0.0.251", "198.18.1.58"} {
		msg.Answer = append(msg.Answer, &dns.A{Hdr: dns.RR_Header{Name: "other.test.", Ttl: 60}, A: net.ParseIP(ip)})
	}
	msg.Answer = append(msg.Answer, &dns.A{Hdr: dns.RR_Header{Name: "unrelated.test.", Ttl: 300}, A: net.ParseIP("4.4.4.4")})
	if err := r.remember(msg, now); err != nil || len(changed) != 1 || !changed["93.184.216.34"] {
		t.Fatal(changed, err)
	}
	r.prune(now.Add(30 * time.Second))
	if !changed["93.184.216.34"] {
		t.Fatal("expired too soon")
	}
	r.prune(now.Add(61 * time.Second))
	if changed["93.184.216.34"] || len(r.expires) != 0 {
		t.Fatal("stale route")
	}
}
func TestPrivatePTR(t *testing.T) {
	for _, octet := range []string{"15", "16", "31", "32", "1a", "2-", "016"} {
		if homeName("2.3."+octet+".172.in-addr.arpa.") != (octet == "16" || octet == "31") {
			t.Fatal(octet)
		}
	}
}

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

func TestLeaseHandoff(t *testing.T) {
	socket := filepath.Join(t.TempDir(), "leases")
	server, err := net.Listen("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	old := &resolver{expires: make(map[netip.Addr]time.Time)}
	ip := netip.MustParseAddr("93.184.216.34")
	first := time.Now().Add(time.Minute).UTC()
	old.expires[ip] = first
	reject := netip.MustParseAddr("1.1.1.1")
	next := &resolver{expires: make(map[netip.Addr]time.Time), change: func(ip netip.Addr, add bool) error {
		if ip == reject {
			return os.ErrPermission
		}
		return nil
	}}
	done := make(chan struct{})
	go func() {
		defer close(done)
		c, err := server.Accept()
		if err == nil {
			old.serveLeases(c)
		}
	}()
	if err := next.inherit(socket); err != nil {
		t.Fatal(err)
	}
	old.mu.Lock()
	m := old.mirror
	old.mu.Unlock()
	defer func() { m.conn.Close(); <-done }()
	if next.expires[ip] != first {
		t.Fatal("snapshot changed TTL")
	}
	later := first.Add(time.Minute)
	if m.send(ip, later) != nil || m.send(ip, first) != nil {
		t.Fatal("renew")
	}
	next.mu.Lock()
	got := next.expires[ip]
	next.mu.Unlock()
	if got != later {
		t.Fatal("lease shortened")
	}
	if m.send(reject, first) == nil {
		t.Fatal("acknowledged route installation failure")
	}
}
