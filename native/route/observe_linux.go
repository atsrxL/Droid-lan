//go:build linux

package main

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"maps"
	"net"
	"net/netip"
	"os"
	"time"

	"github.com/vishvananda/netlink"
	"golang.org/x/net/bpf"
	"golang.org/x/sys/unix"
)

// The socket is passive and never enters promiscuous mode. Keep only outbound
// transport headers, except for ordinary UDP/TCP DNS exchanges needed for names.
// AF_PACKET's cooked socket starts at the IP header on Ethernet, TAP and WG.
func attachFlowFilter(fd int) error {
	ops := []bpf.Instruction{
		/* 00 */ bpf.LoadExtension{Num: bpf.ExtProto},
		/* 01 */ bpf.JumpIf{Cond: bpf.JumpEqual, Val: unix.ETH_P_IP, SkipTrue: 4},
		/* 02 */ bpf.JumpIf{Cond: bpf.JumpNotEqual, Val: unix.ETH_P_IPV6, SkipTrue: 23},
		/* 03 */ bpf.LoadConstant{Dst: bpf.RegX, Val: 40},
		/* 04 */ bpf.LoadAbsolute{Off: 6, Size: 1},
		/* 05 */ bpf.Jump{Skip: 4},
		/* 06 */ bpf.LoadAbsolute{Off: 6, Size: 2},
		/* 07 */ bpf.JumpIf{Cond: bpf.JumpBitsSet, Val: 0x1fff, SkipTrue: 18},
		/* 08 */ bpf.LoadMemShift{Off: 0},
		/* 09 */ bpf.LoadAbsolute{Off: 9, Size: 1},
		/* 10 */ bpf.JumpIf{Cond: bpf.JumpEqual, Val: unix.IPPROTO_UDP, SkipTrue: 7},
		/* 11 */ bpf.JumpIf{Cond: bpf.JumpNotEqual, Val: unix.IPPROTO_TCP, SkipTrue: 14},
		/* 12 */ bpf.LoadExtension{Num: bpf.ExtType},
		/* 13 */ bpf.JumpIf{Cond: bpf.JumpNotEqual, Val: unix.PACKET_OUTGOING, SkipTrue: 6},
		/* 14 */ bpf.LoadIndirect{Off: 2, Size: 2},
		/* 15 */ bpf.JumpIf{Cond: bpf.JumpEqual, Val: 53, SkipTrue: 9},
		/* 16 */ bpf.LoadIndirect{Off: 13, Size: 1},
		/* 17 */ bpf.JumpIf{Cond: bpf.JumpBitsSet, Val: 2, SkipTrue: 9, SkipFalse: 8},
		/* 18 */ bpf.LoadExtension{Num: bpf.ExtType},
		/* 19 */ bpf.JumpIf{Cond: bpf.JumpEqual, Val: unix.PACKET_OUTGOING, SkipTrue: 3},
		/* 20 */ bpf.JumpIf{Cond: bpf.JumpNotEqual, Val: unix.PACKET_HOST, SkipTrue: 5},
		/* 21 */ bpf.LoadIndirect{Off: 0, Size: 2},
		/* 22 */ bpf.JumpIf{Cond: bpf.JumpEqual, Val: 53, SkipTrue: 2, SkipFalse: 3},
		/* 23 */ bpf.LoadIndirect{Off: 2, Size: 2},
		/* 24 */ bpf.JumpIf{Cond: bpf.JumpEqual, Val: 53, SkipFalse: 4},
		/* 25 */ bpf.RetConstant{Val: 4220}, // One DNS record + IP and TCP options.
		/* 26 */ bpf.RetConstant{Val: 0},
		/* 27 */ bpf.LoadConstant{Dst: bpf.RegA, Val: 14}, // Stop at the TCP flags.
		/* 28 */ bpf.Jump{Skip: 1},
		/* 29 */ bpf.LoadConstant{Dst: bpf.RegA, Val: 8}, // UDP header.
		/* 30 */ bpf.ALUOpX{Op: bpf.ALUOpAdd},
		/* 31 */ bpf.RetA{},
	}
	raw, err := bpf.Assemble(ops)
	if err != nil {
		return err
	}
	f := make([]unix.SockFilter, len(raw))
	for i, o := range raw {
		f[i] = unix.SockFilter{Code: o.Op, Jt: o.Jt, Jf: o.Jf, K: o.K}
	}
	return unix.SetsockoptSockFprog(fd, unix.SOL_SOCKET, unix.SO_ATTACH_FILTER, &unix.SockFprog{Len: uint16(len(f)), Filter: &f[0]})
}

type localLinks struct {
	names map[int]string
	ips   map[netip.Addr]bool
}

func readLinks() (localLinks, error) {
	l := localLinks{map[int]string{}, map[netip.Addr]bool{}}
	devices, err := net.Interfaces()
	if err != nil {
		return l, err
	}
	for _, d := range devices {
		if d.Flags&net.FlagLoopback == 0 {
			l.names[d.Index] = d.Name
		}
	}
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return l, err
	}
	for _, a := range addrs {
		if network, ok := a.(*net.IPNet); ok {
			if ip, ok := netip.AddrFromSlice(network.IP); ok {
				l.ips[ip.Unmap()] = true
			}
		}
	}
	return l, nil
}

// Only consult Droid LAN's own tables for traffic actually seen on its links.
// An Android route lookup from the root helper would use the wrong UID/mark.
type routeSnapshot struct {
	updated time.Time
	rows    [2][]netlink.Route
}

func (s *routeSnapshot) describe(e *flowEvent, k flowKey, now time.Time) {
	ip := k.dst.Addr()
	if !ip.Is4() || (e.Device != "dlwg0" && e.Device != "dltap0") {
		return
	}
	if now.Sub(s.updated) >= 2*time.Second {
		s.updated = now
		// The inactive table may be staging a new policy or owned by another app.
		active := 0
		rules, _ := netlink.RuleList(unix.AF_INET)
		for _, r := range rules {
			if r.Priority == 8844 && (r.Table == table || r.Table == alternateTable) {
				active = r.Table
				break
			}
		}
		for i, id := range []int{41980, active} {
			if id == 0 {
				s.rows[i] = nil
				continue
			}
			// Missing or inaccessible tables do not invalidate interface evidence.
			s.rows[i], _ = netlink.RouteListFiltered(unix.AF_INET, &netlink.Route{Table: id}, netlink.RT_FILTER_TABLE)
		}
	}
	for _, rows := range s.rows {
		best := -1
		for _, r := range rows {
			if r.LinkIndex != k.iface || r.Type == unix.RTN_THROW {
				continue
			}
			bits, prefix := 0, "0.0.0.0/0"
			if r.Dst != nil {
				if !r.Dst.Contains(ip.AsSlice()) {
					continue
				}
				bits, _ = r.Dst.Mask.Size()
				prefix = r.Dst.String()
			}
			if bits > best {
				best = bits
				e.Table, e.Prefix, e.Gateway = r.Table, prefix, ""
				if r.Gw != nil {
					e.Gateway = r.Gw.String()
				}
			}
		}
		if best >= 0 {
			return
		}
	}
}

func captureSocket() (int, error) {
	fd, err := unix.Socket(unix.AF_PACKET, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC|unix.SOCK_NONBLOCK, 0)
	if err != nil {
		return -1, fmt.Errorf("packet socket: %w", err)
	}
	if err = attachFlowFilter(fd); err != nil {
		unix.Close(fd)
		return -1, fmt.Errorf("packet filter: %w", err)
	}
	all := binary.NativeEndian.Uint16([]byte{0, unix.ETH_P_ALL})
	if err = unix.Bind(fd, &unix.SockaddrLinklayer{Protocol: all}); err != nil {
		unix.Close(fd)
		return -1, err
	}
	return fd, nil
}

// Independent of the tunnel supervisor. No routes, DNS settings or firewall
// state are changed. The app holds stdin open for the lifetime of the monitor.
func observe() error {
	fd, err := captureSocket()
	if err != nil {
		return err
	}
	defer func() { unix.Close(fd) }()
	links, err := readLinks()
	if err != nil {
		return err
	}
	tracker := newFlowTracker()
	var routes routeSnapshot
	last := time.Now()
	var lastMiss time.Time
	refresh := func(now time.Time) error {
		current, err := readLinks()
		if err != nil {
			return err
		}
		if !maps.Equal(links.names, current.names) || !maps.Equal(links.ips, current.ips) {
			tracker = newFlowTracker()
			routes = routeSnapshot{}
			links = current
		}
		tracker.prune(now)
		last = now
		return nil
	}
	out := json.NewEncoder(os.Stdout)
	fds := []unix.PollFd{{Fd: 0, Events: unix.POLLIN}, {Fd: int32(fd), Events: unix.POLLIN}}
	buf := make([]byte, 4220)
	fmt.Println("READY")
	for {
		_, err = unix.Poll(fds, 2000)
		if err == unix.EINTR {
			continue
		}
		if err != nil {
			return err
		}
		if fds[0].Revents != 0 {
			var cmd [1]byte
			if n, _ := os.Stdin.Read(cmd[:]); n == 0 {
				return nil
			}
			switch cmd[0] {
			case 'd':
				clear(tracker.pending)
				clear(tracker.names)
			case 'c':
				// Drop the old kernel receive queue too. Never consume this poll's old fd.
				next, err := captureSocket()
				if err != nil {
					return err
				}
				unix.Close(fd)
				fd = next
				fds[1].Fd = int32(fd)
				tracker = newFlowTracker()
				fmt.Println("CLEARED")
				continue
			}
		}
		if fds[1].Revents&(unix.POLLERR|unix.POLLHUP|unix.POLLNVAL) != 0 {
			return fmt.Errorf("packet socket closed")
		}
		now := time.Now()
		if now.Sub(last) >= 2*time.Second {
			if err = refresh(now); err != nil {
				return err
			}
		}
		if fds[1].Revents&unix.POLLIN == 0 {
			continue
		}
		n, addr, err := unix.Recvfrom(fd, buf, 0)
		if err == unix.EINTR || err == unix.EAGAIN {
			continue
		}
		if err != nil {
			return err
		}
		ll, ok := addr.(*unix.SockaddrLinklayer)
		if !ok {
			continue
		}
		outgoing := ll.Pkttype == unix.PACKET_OUTGOING
		key, payload, ok := packetFlow(buf[:n], ll.Ifindex)
		if !ok {
			continue
		}
		local := key.src.Addr()
		if !outgoing {
			local = key.dst.Addr()
		}
		// A new tunnel or Wi-Fi address may send its very first query before
		// the next periodic refresh. Rate-limit misses from forwarded traffic.
		if outgoing && (links.names[ll.Ifindex] == "" || !links.ips[local]) && now.Sub(lastMiss) >= 250*time.Millisecond {
			lastMiss = now
			if err = refresh(now); err != nil {
				return err
			}
		}
		// Ignore forwarded frames and traffic belonging to another LAN host.
		device := links.names[ll.Ifindex]
		if device == "" || !links.ips[local] {
			continue
		}
		e, report := tracker.accept(key, device, outgoing, payload, now)
		if report {
			if e.Source != "dns-result" && e.Source != "query" {
				routes.describe(&e, key, now)
			}
			if err = out.Encode(e); err != nil {
				return err
			}
		}
	}
}
