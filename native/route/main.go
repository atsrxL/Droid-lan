// The supervisor owns the lookup rule. Populate the private table before publishing it.
package main

import (
	"fmt"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"net.droidlan/route/hotspot"

	"github.com/vishvananda/netlink"
	"golang.org/x/sys/unix"
)

const table, alternateTable = 41981, 41982
const protocol = 198

type policy struct {
	mode                                     string
	allLAN, mdns, ssdp, broadcast, multicast bool
	endpoint, gateway, directDNS, homeDNS    netip.Addr
	lease, wg                                netip.Prefix
	uplink, dnsMode                          string
	customDNS                                netip.Addr
	fresh                                    bool
	homeZones                                suffixes
}

func readPolicy(s string) (policy, error) {
	var p policy
	bad := fmt.Errorf("分流参数无效")
	f := strings.Fields(s)
	if len(f) != 17 {
		return p, bad
	}
	p.uplink, p.dnsMode = f[12], f[13]
	if p.uplink == "dlwg0" || p.uplink == "dltap0" || p.uplink == "lo" || len(p.uplink) > 15 {
		return p, fmt.Errorf("当前网络接口不可用于 DNS")
	}
	switch p.dnsMode {
	case "follow", "smart", "home", "local":
	case "custom", "custom-home":
		p.customDNS, _ = netip.ParseAddr(f[14])
		if !validResolver(p.customDNS) || p.customDNS.Is4In6() || p.dnsMode == "custom-home" && !p.customDNS.Is4() {
			return p, fmt.Errorf("自定义 DNS 地址无效")
		}
	default:
		return p, bad
	}
	p.fresh = f[15] == "fresh"
	p.mode = f[0]
	switch p.mode {
	case "home", "global", "white", "black":
	default:
		return p, bad
	}
	for i, b := range []*bool{&p.allLAN, &p.mdns, &p.ssdp, &p.broadcast, &p.multicast} {
		if f[i+1] != "0" && f[i+1] != "1" {
			return p, bad
		}
		*b = f[i+1] == "1"
	}
	p.endpoint, _ = netip.ParseAddr(f[6])
	p.lease, _ = netip.ParsePrefix(f[7])
	p.gateway, _ = netip.ParseAddr(f[8])
	p.directDNS, _ = netip.ParseAddr(f[9])
	if f[16] != "-" {
		p.homeZones = make(suffixes)
		for _, zone := range strings.Split(f[16], ",") {
			p.homeZones[strings.ToLower(zone)] = true
		}
	}
	p.wg, _ = netip.ParsePrefix(f[11])
	if !p.endpoint.Is4() || !p.lease.Addr().Is4() || !p.wg.Addr().Is4() || p.wg.Overlaps(p.lease) || p.wg.Contains(p.endpoint) || p.lease.Contains(p.endpoint) {
		return p, bad
	}
	if !p.lease.Contains(p.gateway) || p.gateway == p.lease.Masked().Addr() || p.gateway == p.lease.Addr() || p.gateway == lastAddr(p.lease) {
		if p.mode != "home" || p.allLAN {
			return p, fmt.Errorf("分流需要 DHCP 下发有效的家庭网关")
		}
		p.gateway = netip.Addr{}
	}
	if p.dnsMode == "custom-home" && !p.homeServer(p.customDNS) {
		return p, fmt.Errorf("自定义 DNS 无法从家庭网络访问")
	}
	// Honor DHCP order, skipping unusable addresses. Never substitute the
	// gateway or the phone's resolver for a missing or failed home server.
	for _, raw := range strings.Split(f[10], ",") {
		if addr, err := netip.ParseAddr(raw); err == nil && p.homeServer(addr) {
			p.homeDNS = addr
			break
		}
	}
	if !validResolver(p.directDNS) {
		p.directDNS = netip.Addr{}
	}
	if p.uplink == "-" {
		p.uplink = ""
	}
	return p, nil
}
func validResolver(ip netip.Addr) bool {
	return ip.IsGlobalUnicast() || ip.IsLinkLocalUnicast()
}
func (p policy) homeServer(addr netip.Addr) bool {
	return addr.Is4() && addr.IsGlobalUnicast() && addr != p.endpoint && addr != p.lease.Addr() && !p.wg.Contains(addr) && addr != lastAddr(p.lease) && addr != p.lease.Masked().Addr() && (p.lease.Contains(addr) || p.gateway.IsValid())
}
func (p policy) smart() bool {
	return p.dnsMode == "smart" || p.dnsMode == "follow" && p.mode == "white"
}
func lastAddr(p netip.Prefix) netip.Addr {
	b := p.Addr().As4()
	for i := p.Bits(); i < 32; i++ {
		b[i/8] |= 1 << (7 - i%8)
	}
	return netip.AddrFrom4(b)
}

var synthetic = netip.MustParsePrefix("198.18.0.0/15")

type path byte

const (
	direct path = iota
	via
	link
	broadcast
	unreachable
)

type plan map[netip.Prefix]path

func host(a netip.Addr) netip.Prefix { return netip.PrefixFrom(a, 32) }
func (p policy) routes(cn []netip.Prefix, ips []netip.Addr) plan {
	r := plan{}
	full := p.mode == "white" || p.mode == "global"
	if full {
		r[netip.MustParsePrefix("0.0.0.0/0")] = via
		for _, n := range special {
			r[n] = direct
		}
		for _, n := range private {
			r[n] = direct
		}
	}
	if p.allLAN {
		for _, n := range private {
			r[n] = via
		}
	}
	if p.mode == "white" {
		for _, n := range cn {
			r[n] = direct
		}
	}
	if p.mode == "black" {
		for _, ip := range ips {
			if public(ip) {
				r[host(ip)] = via
			}
		}
	}
	// Only the tunnel can give the household's synthetic addresses meaning.
	// Bind upstream sockets to their own interface without exempting DNS
	// addresses from application routing (both sides may use the same IP).
	r[synthetic] = via
	if !p.gateway.IsValid() {
		r[synthetic] = unreachable
	}
	if p.multicast {
		r[netip.MustParsePrefix("224.0.0.0/4")] = link
	}
	for addr, on := range map[string]bool{"224.0.0.251": p.mdns, "239.255.255.250": p.ssdp} {
		n := host(netip.MustParseAddr(addr))
		if on {
			r[n] = link
		} else if p.multicast {
			r[n] = direct
		}
	}
	if p.broadcast {
		r[netip.MustParsePrefix("255.255.255.255/32")] = broadcast
	}
	// Never route the WireGuard transport back into the tunnel, even if it changes class.
	r[host(p.endpoint)] = direct
	return r
}

type kernel struct {
	policy
	dev, tableID int
	nl           *netlink.Handle
}

func (k *kernel) route(n netip.Prefix, how path) netlink.Route {
	dest := &net.IPNet{IP: net.IP(n.Addr().AsSlice()), Mask: net.CIDRMask(n.Bits(), 32)}
	r := netlink.Route{Table: k.tableID, Protocol: protocol, Dst: dest}
	if how == unreachable {
		r.Type = unix.RTN_UNREACHABLE
		return r
	}
	if how == direct {
		r.Type = unix.RTN_THROW
		return r
	}
	r.LinkIndex = k.dev
	r.Src = net.IP(k.lease.Addr().AsSlice())
	if how == via {
		r.Gw = net.IP(k.gateway.AsSlice())
		r.Flags = unix.RTNH_F_ONLINK
	} else {
		r.Scope = netlink.SCOPE_LINK
		if how == broadcast {
			r.Type = unix.RTN_BROADCAST
		}
	}
	return r
}
func (k *kernel) dynamic(ip netip.Addr, add bool) error {
	r := k.route(host(ip), via)
	if add {
		return k.nl.RouteAdd(&r)
	}
	return k.nl.RouteDel(&r)
}
func run() error {
	if len(os.Args) == 3 && os.Args[1] == "--claim-session" {
		return claimSession(os.Args[2])
	}
	if len(os.Args) == 2 && os.Args[1] == "--drain-session" {
		return drainHelpers()
	}
	if len(os.Args) == 2 && os.Args[1] == "--local-clients" {
		return hotspot.LocalClients()
	}
	if len(os.Args) == 2 && os.Args[1] == "--hotspot-check" {
		return hotspot.Diagnose()
	}
	if len(os.Args) == 2 && os.Args[1] == "--hotspot-check-local" {
		return hotspot.DiagnoseLocal()
	}
	if len(os.Args) == 4 && os.Args[1] == "--hotspot" {
		return hotspot.Run(os.Args[2], os.Args[3])
	}
	if len(os.Args) == 4 && os.Args[1] == "--hotspot-local" {
		return hotspot.RunLocal(os.Args[2], os.Args[3])
	}
	if len(os.Args) == 2 && os.Args[1] == "--hotspot-clean" {
		return hotspot.Cleanup()
	}
	if len(os.Args) == 2 && (os.Args[1] == "--dns6" || os.Args[1] == "--dns4" || os.Args[1] == "--redirect") {
		return dnsRelay(os.Args[1])
	}
	if len(os.Args) == 2 && os.Args[1] == "--observe" {
		return observe()
	}
	if len(os.Args) == 3 && os.Args[1] == "--check" {
		_, _, err := readRules(os.Args[2], os.Stdin)
		return err
	}
	tableID := table
	if len(os.Args) == 2 && os.Args[1] == "--alternate" {
		tableID = alternateTable
	}
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM, syscall.SIGHUP)
	raw, err := os.ReadFile("policy")
	if err != nil {
		return err
	}
	p, err := readPolicy(string(raw))
	if err != nil {
		return err
	}
	var cn []netip.Prefix
	var domains domainRules
	if p.mode == "white" || p.mode == "black" {
		src, err := os.Open("rules")
		if err != nil {
			return err
		}
		cn, domains, err = readRules(p.mode, src)
		src.Close()
		if err != nil {
			return err
		}
	}
	routes := p.routes(cn, domains.ips)
	dev, err := net.InterfaceByName("dltap0")
	if err != nil {
		return err
	}
	nl, err := netlink.NewHandle(unix.NETLINK_ROUTE)
	if err != nil {
		return err
	}
	defer nl.Close()
	k := kernel{p, dev.Index, tableID, nl}
	for n, how := range routes {
		select {
		case <-sig:
			return nil
		default:
		}
		r := k.route(n, how)
		if err := nl.RouteAdd(&r); err != nil {
			return fmt.Errorf("无法写入分流表 %s (%w)", n, err)
		}
	}
	failures := make(chan error, 2)
	handler := &resolver{p: p, rules: domains, fixed: routes, change: k.dynamic, expires: make(map[netip.Addr]time.Time), slots: make(chan struct{}, 64)}
	if p.smart() {
		handler.domestic, err = domesticNames()
		if err != nil {
			return err
		}
	}
	if err = handler.shareLeases(tableID); err != nil {
		return fmt.Errorf("无法交接 DNS 临时路由 (%w)", err)
	}
	handler.initialHealth()
	port, err := handler.start(failures)
	if err != nil {
		return err
	}
	gateway := "-"
	if p.gateway.IsValid() {
		gateway = p.gateway.String()
	}
	ready := fmt.Sprintf("%d %d %d %d %s\n", port, len(cn), len(domains.blocked), domains.ignored, gateway)
	if err = os.WriteFile("ready.tmp", []byte(ready), 0600); err != nil {
		return err
	}
	if err = os.Rename("ready.tmp", "ready"); err != nil {
		return err
	}
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-sig:
			return nil
		case err := <-failures:
			return fmt.Errorf("本机 DNS 分流退出 (%v)", err)
		case now := <-tick.C:
			handler.prune(now)
		}
	}
}
func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
