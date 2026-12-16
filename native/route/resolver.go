package main

import (
	"fmt"
	"github.com/miekg/dns"
	"golang.org/x/sys/unix"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"syscall"
	"time"
)

// Only DNS replies for listed names can create temporary IPv4 routes.
// Install routes before delivering a reply, and keep no browsing log.
type resolver struct {
	p                     policy
	rules                 domainRules
	domestic              suffixes
	fixed                 plan
	change                func(netip.Addr, bool) error
	mu                    sync.Mutex
	expires               map[netip.Addr]time.Time
	mirror                *leaseMirror
	slots                 chan struct{}
	healthMu              sync.Mutex
	homeIssue, localIssue string
}

func (r *resolver) remember(answer *dns.Msg, now time.Time) error {
	if answer.Rcode != dns.RcodeSuccess || len(answer.Question) != 1 {
		return nil
	}
	allowed := map[string]bool{strings.ToLower(answer.Question[0].Name): true}
	for i := 0; i < 16; i++ {
		more := false
		for _, rr := range answer.Answer {
			c, ok := rr.(*dns.CNAME)
			if ok && allowed[strings.ToLower(c.Hdr.Name)] && !allowed[strings.ToLower(c.Target)] {
				allowed[strings.ToLower(c.Target)] = true
				more = true
			}
		}
		if !more {
			break
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, rr := range answer.Answer {
		a, ok := rr.(*dns.A)
		if !ok || !allowed[strings.ToLower(a.Hdr.Name)] {
			continue
		}
		ip, ok := netip.AddrFromSlice(a.A.To4())
		if !ok || !public(ip) || ip == r.p.endpoint || synthetic.Contains(ip) || r.p.wg.Contains(ip) || r.p.lease.Contains(ip) {
			continue
		}
		if _, found := r.fixed[host(ip)]; found {
			continue
		}
		ttl := a.Hdr.Ttl
		if ttl < 10 {
			ttl = 10
		}
		if ttl > 3600 {
			ttl = 3600
			a.Hdr.Ttl = ttl
		}
		expiry := now.Add(time.Duration(ttl) * time.Second)
		if err := r.installLease(ip, expiry); err != nil {
			return err
		}
		if r.mirror != nil {
			if err := r.mirror.send(ip, r.expires[ip]); err != nil {
				return err
			}
		}
	}
	return nil
}

// Called under mu. Merging must never shorten a TTL learned by either table.
func (r *resolver) installLease(ip netip.Addr, expiry time.Time) error {
	if _, fixed := r.fixed[host(ip)]; fixed || !expiry.After(time.Now()) {
		return nil
	}
	previous, exists := r.expires[ip]
	if !exists {
		if len(r.expires) >= 8192 {
			return fmt.Errorf("DNS route limit")
		}
		if err := r.change(ip, true); err != nil {
			return err
		}
	}
	if previous.Before(expiry) {
		r.expires[ip] = expiry
	}
	return nil
}
func (r *resolver) prune(now time.Time) {
	r.mu.Lock()
	defer r.mu.Unlock()
	for ip, expiry := range r.expires {
		if !expiry.After(now) && r.change(ip, false) == nil {
			delete(r.expires, ip)
		}
	}
}

func bindInterface(device string) func(string, string, syscall.RawConn) error {
	return func(_, _ string, raw syscall.RawConn) error {
		var option error
		err := raw.Control(func(fd uintptr) {
			option = unix.SetsockoptString(int(fd), unix.SOL_SOCKET, unix.SO_BINDTODEVICE, device)
		})
		if err != nil {
			return err
		}
		return option
	}
}

// Decide before resolving. A DNS strategy never changes which public
// destinations are routed via the tunnel.
func (r *resolver) upstream(name string, hit bool) (netip.Addr, string) {
	p := r.p
	switch p.dnsMode {
	case "custom-home":
		return p.customDNS, "dltap0"
	case "custom":
		return p.customDNS, p.uplink
	case "local":
		return p.directDNS, p.uplink
	case "home":
		return p.homeDNS, "dltap0"
	}
	home := homeName(name) || p.homeZones.contains(name)
	if p.smart() {
		home = home || !r.domestic.contains(name)
	} else {
		home = home || p.mode == "global" || hit
	}
	if home {
		return p.homeDNS, "dltap0"
	}
	return p.directDNS, p.uplink
}

// Only a generic status is exposed to the supervisor. No hostnames are
// recorded here, regardless of whether request monitoring is enabled.
func (r *resolver) health(home bool, message string) {
	r.healthMu.Lock()
	defer r.healthMu.Unlock()
	field := &r.localIssue
	if home {
		field = &r.homeIssue
	}
	if *field == message {
		return
	}
	*field = message
	status := strings.TrimSpace(r.homeIssue + " " + r.localIssue)
	if os.WriteFile("health.tmp", []byte(status+"\n"), 0600) == nil {
		os.Rename("health.tmp", "health")
	}
}
func (r *resolver) initialHealth() {
	p := r.p
	if (p.dnsMode == "follow" || p.dnsMode == "home" || p.dnsMode == "smart") && !p.homeDNS.IsValid() {
		r.health(true, "家庭 DHCP 未提供可用 DNS，家庭查询将失败")
	}
	if p.dnsMode == "local" || p.dnsMode == "smart" || p.dnsMode == "follow" && p.mode != "global" || p.dnsMode == "custom" {
		if p.uplink == "" || p.dnsMode != "custom" && !p.directDNS.IsValid() {
			r.health(false, "当前网络没有可用 DNS 或接口，本地查询将失败")
		}
	}
}
func hasSynthetic(records []dns.RR) bool {
	contains := func(ip net.IP) bool {
		a, ok := netip.AddrFromSlice(ip.To4())
		return ok && synthetic.Contains(a)
	}
	for _, rr := range records {
		var params []dns.SVCBKeyValue
		switch v := rr.(type) {
		case *dns.A:
			if contains(v.A) {
				return true
			}
		case *dns.SVCB:
			params = v.Value
		case *dns.HTTPS:
			params = v.Value
		}
		for _, param := range params {
			if hints, ok := param.(*dns.SVCBIPv4Hint); ok {
				for _, ip := range hints.Hint {
					if contains(ip) {
						return true
					}
				}
			}
		}
	}
	return false
}
func (r *resolver) ServeDNS(w dns.ResponseWriter, q *dns.Msg) {
	fail := func() { w.WriteMsg(new(dns.Msg).SetRcode(q, dns.RcodeServerFailure)) }
	if len(q.Question) != 1 || q.Opcode != dns.OpcodeQuery || q.Question[0].Qclass != dns.ClassINET {
		fail()
		return
	}
	select {
	case r.slots <- struct{}{}:
		defer func() { <-r.slots }()
	default:
		fail()
		return
	}
	target := q.Question[0]
	hit := r.p.mode == "black" && r.rules.match(target.Name)
	server, device := r.upstream(target.Name, hit)
	home := device == "dltap0"
	if !server.IsValid() || device == "" {
		fail()
		return
	}
	broken := func() {
		if home {
			r.health(true, "家庭 DNS 查询失败，未回落到本地 DNS")
		} else {
			r.health(false, "本地 DNS 查询失败，未切换出口")
		}
		fail()
	}
	proto := "udp"
	if w.RemoteAddr().Network() == "tcp" {
		proto = "tcp"
	}
	family := "4"
	if server.Is6() {
		family = "6"
	}
	client := dns.Client{Net: proto + family, Timeout: 4 * time.Second, UDPSize: 4096}
	client.Dialer = &net.Dialer{Timeout: client.Timeout, Control: bindInterface(device)}
	addr := net.JoinHostPort(server.String(), "53")
	reply, _, err := client.Exchange(q, addr)
	if err != nil || reply == nil || !reply.Response || len(reply.Question) != 1 || reply.Question[0].Qtype != target.Qtype ||
		reply.Question[0].Qclass != target.Qclass || !strings.EqualFold(reply.Question[0].Name, target.Name) || reply.Rcode == dns.RcodeServerFailure || reply.Rcode == dns.RcodeRefused {
		broken()
		return
	}
	// Reject the whole response instead of rewriting signed records.
	if (!home || !r.p.gateway.IsValid()) && (hasSynthetic(reply.Answer) || hasSynthetic(reply.Extra)) {
		if home {
			r.health(true, "缺少家庭网关，虚拟地址不可达")
		} else {
			r.health(false, "本地 DNS 返回了家庭虚拟地址，已拒绝")
		}
		fail()
		return
	}
	// Ask the selected upstream even for AAAA and service bindings. Do not
	// deliver hints that would take IPv4-only destinations around the tunnel.
	ipv4Only := hit || r.p.mode == "global" || home && (r.p.mode == "white" || synthetic.Contains(server) || homeName(target.Name) || r.p.homeZones.contains(target.Name))
	if ipv4Only && reply.Rcode == dns.RcodeSuccess && !reply.Truncated && (target.Qtype == dns.TypeAAAA || target.Qtype == dns.TypeHTTPS || target.Qtype == dns.TypeSVCB) {
		empty := new(dns.Msg).SetReply(q)
		empty.RecursionAvailable = true
		reply = empty
	}
	r.health(home, "")
	if hit && !reply.Truncated && r.remember(reply, time.Now()) != nil {
		fail()
		return
	}
	w.WriteMsg(reply)
}
func (r *resolver) start(failures chan<- error) (int, error) {
	tcp, udp, e := listenDNS(net.ListenConfig{}, "4", "127.0.0.1:0", true)
	if e != nil {
		return 0, e
	}
	for _, s := range []*dns.Server{
		{Net: "udp4", PacketConn: udp, Handler: r, UDPSize: 4096},
		{Net: "tcp4", Listener: tcp, Handler: r, IdleTimeout: func() time.Duration { return 5 * time.Second }},
	} {
		go func() { failures <- s.ActivateAndServe() }()
	}
	return tcp.Addr().(*net.TCPAddr).Port, nil
}
