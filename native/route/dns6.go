package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/miekg/dns"
	"golang.org/x/sys/unix"
)

// Both protocols use one endpoint. Only a loopback relay may move ports.
func listenDNS(config net.ListenConfig, family, host string, movable bool) (net.Listener, net.PacketConn, error) {
	for attempt := 0; ; attempt++ {
		tcp, err := config.Listen(context.Background(), "tcp"+family, host)
		if err == nil {
			var udp net.PacketConn
			udp, err = config.ListenPacket(context.Background(), "udp"+family, tcp.Addr().String())
			if err == nil {
				return tcp, udp, nil
			}
			tcp.Close()
		}
		if !movable || attempt >= 7 || !errors.Is(err, syscall.EADDRINUSE) {
			return nil, nil, err
		}
		host = "127.0.0.1:0"
	}
}

// A link-local resolver has an interface scope. A listener bound only to lo
// cannot accept that traffic, even when the kernel routes it locally.
func transparentDNS(family, device string) net.ListenConfig {
	level, optionName := unix.IPPROTO_IP, unix.IP_TRANSPARENT
	if family == "6" {
		level, optionName = unix.IPPROTO_IPV6, unix.IPV6_TRANSPARENT
	}
	return net.ListenConfig{Control: func(_, _ string, raw syscall.RawConn) error {
		var option error
		err := raw.Control(func(fd uintptr) {
			option = unix.SetsockoptString(int(fd), unix.SOL_SOCKET, unix.SO_BINDTODEVICE, device)
			if option == nil {
				option = unix.SetsockoptInt(int(fd), level, optionName, 1)
			}
		})
		if err != nil {
			return err
		}
		return option
	}}
}

// Only bind to the exact remote DNS addresses announced on the current
// network. Never open a wildcard resolver on the physical interface.
func scopedDNS(device string, servers []string) ([]string, error) {
	link, err := net.InterfaceByName(device)
	if err != nil {
		return nil, err
	}
	local, err := link.Addrs()
	if err != nil {
		return nil, err
	}
	var hosts []string
	for _, server := range servers {
		ip, err := netip.ParseAddr(server)
		if err != nil || !ip.Is6() || ip.Zone() != "" || !ip.IsLinkLocalUnicast() {
			return nil, errors.New("invalid link-local resolver")
		}
		for _, addr := range local {
			if a, ok := addr.(*net.IPNet); ok && a.IP.Equal(net.IP(ip.AsSlice())) {
				return nil, errors.New("refusing local interface address")
			}
		}
		hosts = append(hosts, net.JoinHostPort(ip.WithZone(device).String(), "53"))
	}
	return hosts, nil
}

func dnsRelay(mode string, scope ...string) error {
	family, device := "4", "lo"
	hosts := []string{"0.0.0.0:53"}
	var config net.ListenConfig
	switch mode {
	case "--redirect":
		hosts[0] = "127.0.0.1:41985"
	case "--dns6":
		family, hosts[0] = "6", "[::]:53"
	case "--scope":
		if len(scope) < 2 || len(scope) > 5 {
			return errors.New("invalid DNS scope")
		}
		family, device = "6", scope[0]
		var err error
		hosts, err = scopedDNS(device, scope[1:])
		if err != nil {
			return err
		}
	}
	if mode != "--redirect" {
		config = transparentDNS(family, device)
	}
	ready, warning := "dns"+family+"-ready", "dns"+family+"-failed"
	if mode == "--scope" {
		ready, warning = "scope-ready", "scope-failed"
	}
	failures := make(chan error, 2*len(hosts))
	relay := &dhcpDNS{slots: make(chan struct{}, 64), warning: warning}
	var port int
	for _, host := range hosts {
		tcp, udp, err := listenDNS(config, family, host, mode == "--redirect")
		if err != nil {
			return err
		}
		defer tcp.Close()
		defer udp.Close()
		port = tcp.Addr().(*net.TCPAddr).Port
		for _, server := range []*dns.Server{
			{Net: "udp" + family, PacketConn: udp, Handler: relay, UDPSize: 4096},
			{Net: "tcp" + family, Listener: tcp, Handler: relay, IdleTimeout: func() time.Duration { return 5 * time.Second }},
		} {
			go func() { failures <- server.ActivateAndServe() }()
		}
	}
	if err := os.WriteFile(ready+".tmp", []byte(fmt.Sprintf("%d\n", port)), 0600); err != nil {
		return err
	}
	if err := os.Rename(ready+".tmp", ready); err != nil {
		return err
	}
	return <-failures
}

// The supervisor atomically publishes the validated lease after changing
// the TAP address and gateway. No names, answers or cache survive a query.
type dhcpDNS struct {
	slots   chan struct{}
	warning string
	mu      sync.Mutex
	failed  bool
}

// Discard replies that raced a renewal. The supervisor also clears stale
// warnings when publishing a new lease.
func (r *dhcpDNS) health(lease string, failed bool) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	current, err := os.ReadFile("lease")
	if err != nil || string(current) != lease {
		return false
	}
	if failed {
		_ = os.WriteFile(r.warning, current, 0600)
	} else if r.failed {
		_ = os.Remove(r.warning)
	}
	r.failed = failed
	return true
}

// Only sockets dialing a DHCP server through dltap0 bypass the DNS
// intercept. Android's resolver can also run as uid 0.
const dnsUpstreamMark = 0x444c0000

func bindTAP(_, _ string, raw syscall.RawConn) error {
	var option error
	if err := raw.Control(func(fd uintptr) {
		option = unix.SetsockoptString(int(fd), unix.SOL_SOCKET, unix.SO_BINDTODEVICE, "dltap0")
		if option == nil {
			option = unix.SetsockoptInt(int(fd), unix.SOL_SOCKET, unix.SO_MARK, dnsUpstreamMark)
		}
	}); err != nil {
		return err
	}
	return option
}

func (r *dhcpDNS) ServeDNS(w dns.ResponseWriter, q *dns.Msg) {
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
	raw, err := os.ReadFile("lease")
	fields := strings.Fields(string(raw))
	if err != nil || len(fields) != 6 || fields[5] == "-" {
		fail()
		return
	}
	servers := strings.Split(fields[5], ",")
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	timeout := 4 * time.Second / time.Duration(len(servers))
	client := dns.Client{
		Net:     w.RemoteAddr().Network() + "4",
		UDPSize: 4096,
		Timeout: timeout,
		Dialer:  &net.Dialer{Timeout: timeout, Control: bindTAP},
	}
	for _, server := range servers {
		reply, _, err := client.ExchangeContext(ctx, q, net.JoinHostPort(server, "53"))
		if err != nil || !validAnswer(q, reply) {
			continue
		}
		if !r.health(string(raw), false) {
			fail()
			return
		}
		// The transport has no public IPv6 route. Avoid IPv6 address hints.
		switch q.Question[0].Qtype {
		case dns.TypeAAAA, dns.TypeHTTPS, dns.TypeSVCB:
			if reply.Rcode == dns.RcodeSuccess && !reply.Truncated {
				reply = new(dns.Msg).SetReply(q)
				reply.RecursionAvailable = true
			}
		}
		w.WriteMsg(reply)
		return
	}
	r.health(string(raw), true)
	fail()
}

func validAnswer(q, reply *dns.Msg) bool {
	if reply == nil || !reply.Response || len(reply.Question) != 1 ||
		reply.Rcode == dns.RcodeServerFailure || reply.Rcode == dns.RcodeRefused {
		return false
	}
	want, got := q.Question[0], reply.Question[0]
	return want.Qtype == got.Qtype && want.Qclass == got.Qclass && strings.EqualFold(want.Name, got.Name)
}
