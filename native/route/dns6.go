package main

import (
	"context"
	"errors"
	"fmt"
	"net"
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

// The port 53 rules only deliver local queries to these loopback
// sockets. Transparent replies retain the DNS address selected by the app.
// A single redirect port remains a fallback for older IPv4 kernels.
func dnsRelay(mode string) error {
	family, host := "4", "127.0.0.1:41985"
	var config net.ListenConfig
	if mode != "--redirect" {
		host = "0.0.0.0:53"
		level, optionName := unix.IPPROTO_IP, unix.IP_TRANSPARENT
		if mode == "--dns6" {
			family, host = "6", "[::]:53"
			level, optionName = unix.IPPROTO_IPV6, unix.IPV6_TRANSPARENT
		}
		config.Control = func(_, _ string, raw syscall.RawConn) error {
			var option error
			err := raw.Control(func(fd uintptr) {
				option = unix.SetsockoptString(int(fd), unix.SOL_SOCKET, unix.SO_BINDTODEVICE, "lo")
				if option == nil {
					option = unix.SetsockoptInt(int(fd), level, optionName, 1)
				}
			})
			if err != nil {
				return err
			}
			return option
		}
	}
	tcp, udp, err := listenDNS(config, family, host, mode == "--redirect")
	if err != nil {
		return err
	}
	defer tcp.Close()
	defer udp.Close()
	failures := make(chan error, 2)
	relay := &dhcpDNS{slots: make(chan struct{}, 64), warning: "dns" + family + "-failed"}
	for _, server := range []*dns.Server{
		{Net: "udp" + family, PacketConn: udp, Handler: relay, UDPSize: 4096},
		{Net: "tcp" + family, Listener: tcp, Handler: relay, IdleTimeout: func() time.Duration { return 5 * time.Second }},
	} {
		go func() { failures <- server.ActivateAndServe() }()
	}
	ready := "dns" + family + "-ready"
	port := []byte(fmt.Sprintf("%d\n", tcp.Addr().(*net.TCPAddr).Port))
	if err := os.WriteFile(ready+".tmp", port, 0600); err != nil {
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

func bindTAP(_, _ string, raw syscall.RawConn) error {
	var option error
	if err := raw.Control(func(fd uintptr) {
		option = unix.SetsockoptString(int(fd), unix.SOL_SOCKET, unix.SO_BINDTODEVICE, "dltap0")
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
