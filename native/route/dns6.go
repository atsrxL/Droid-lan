package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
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

// The policy rules only deliver local port 53 queries to these loopback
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
	slots := make(chan struct{}, 64)
	relay := dns.HandlerFunc(func(w dns.ResponseWriter, q *dns.Msg) {
		fail := func() { w.WriteMsg(new(dns.Msg).SetRcode(q, dns.RcodeServerFailure)) }
		select {
		case slots <- struct{}{}:
			defer func() { <-slots }()
		default:
			fail()
			return
		}
		// A single atomic rename switches both protocols to the prepared policy.
		data, err := os.ReadFile("dns-port")
		port, parse := strconv.ParseUint(strings.TrimSpace(string(data)), 10, 16)
		if err != nil || parse != nil || port == 0 {
			fail()
			return
		}
		client := dns.Client{Net: w.RemoteAddr().Network() + "4", Timeout: 5 * time.Second, UDPSize: 4096}
		reply, _, err := client.Exchange(q, fmt.Sprintf("127.0.0.1:%d", port))
		if err != nil {
			fail()
			return
		}
		w.WriteMsg(reply)
	})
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
