package main

import (
	"encoding/binary"
	"net/netip"
	"strconv"
	"strings"
	"time"

	"github.com/miekg/dns"
)

// The observer describes a new outbound flow, not an HTTP transaction.
// Only these fields cross the root pipe. No packet data is retained.
type flowEvent struct {
	Time     int64
	Device   string
	Local    string
	IP       string
	Port     uint16
	Protocol string
	Domain   string
	Source   string
	Token    string `json:",omitempty"`
	Qtype    string `json:",omitempty"`
	Status   string `json:",omitempty"`
	Answers  string `json:",omitempty"`
	// These are matching managed table entries, secondary to the observed Device.
	Table   int
	Prefix  string
	Gateway string
}

type flowKey struct {
	iface    int
	src, dst netip.AddrPort
	udp      bool
}

// packetFlow receives network-layer headers (AF_PACKET/SOCK_DGRAM).
// Non-initial fragments and unsupported extension headers never become flows.
func packetFlow(raw []byte, iface int) (flowKey, []byte, bool) {
	var k flowKey
	if len(raw) < 20 {
		return k, nil, false
	}
	var src, dst netip.Addr
	var proto byte
	var header int
	switch raw[0] >> 4 {
	case 4:
		header = int(raw[0]&15) * 4
		if header < 20 || binary.BigEndian.Uint16(raw[6:8])&0x1fff != 0 {
			return k, nil, false
		}
		proto = raw[9]
		src = netip.AddrFrom4([4]byte(raw[12:16]))
		dst = netip.AddrFrom4([4]byte(raw[16:20]))
	case 6:
		if len(raw) < 40 {
			return k, nil, false
		}
		header = 40
		proto = raw[6]
		src = netip.AddrFrom16([16]byte(raw[8:24]))
		dst = netip.AddrFrom16([16]byte(raw[24:40]))
	default:
		return k, nil, false
	}
	if header+8 > len(raw) || src.IsLoopback() || dst.IsLoopback() || src.IsUnspecified() {
		return k, nil, false
	}
	t := raw[header:]
	if proto != 17 && (proto != 6 || len(t) < 14) {
		return k, nil, false
	}
	k = flowKey{iface, netip.AddrPortFrom(src, binary.BigEndian.Uint16(t)), netip.AddrPortFrom(dst, binary.BigEndian.Uint16(t[2:])), proto == 17}
	isDNS := k.src.Port() == 53 || k.dst.Port() == 53
	if !k.udp {
		if isDNS {
			// Only complete length-prefixed DNS records. No TCP reassembly
			// or collection of unrelated application payloads.
			offset := int(t[12]>>4) * 4
			if offset >= 20 && len(t) >= offset+2 {
				size := int(binary.BigEndian.Uint16(t[offset:]))
				if size >= 12 && size <= 4096 && len(t) >= offset+2+size {
					return k, t[offset+2 : offset+2+size], true
				}
			}
		}
		return k, nil, !isDNS && t[13]&0x12 == 2
	}
	if isDNS {
		n := int(binary.BigEndian.Uint16(t[4:6]))
		if n >= 20 && n <= len(t) {
			return k, t[8:n], true
		}
	}
	return k, nil, true
}

type dnsTransaction struct {
	client, server netip.AddrPort
	id             uint16
	iface          int
	udp            bool
}
type question struct {
	name  string
	token string
	qtype uint16
	until time.Time
}
type dnsName struct {
	name  string
	until time.Time
}
type flowTracker struct {
	recent  map[flowKey]time.Time
	pending map[dnsTransaction]question
	names   map[netip.Addr]dnsName
}

func newFlowTracker() *flowTracker {
	return &flowTracker{make(map[flowKey]time.Time), make(map[dnsTransaction]question), make(map[netip.Addr]dnsName)}
}
func (t *flowTracker) prune(now time.Time) {
	for k, until := range t.recent {
		if !now.Before(until) {
			delete(t.recent, k)
		}
	}
	for k, q := range t.pending {
		if !now.Before(q.until) {
			delete(t.pending, k)
		}
	}
	for ip, n := range t.names {
		if !now.Before(n.until) {
			delete(t.names, ip)
		}
	}
}

// Only associate A/AAAA records from an answer to this device's own query.
// A shared IP stays unnamed while competing associations are alive.
func (t *flowTracker) dns(k flowKey, outgoing bool, data []byte, now time.Time) (e flowEvent) {
	var m dns.Msg
	if m.Unpack(data) != nil || m.Opcode != dns.OpcodeQuery || m.Response == outgoing || len(m.Question) != 1 {
		return
	}
	q := m.Question[0]
	name := strings.TrimSuffix(strings.ToLower(q.Name), ".")
	if q.Qclass != dns.ClassINET || len(name) == 0 || len(name) > 253 || strings.ContainsAny(name, "\\ \t\r\n") {
		return
	}
	qtype := dns.TypeToString[q.Qtype]
	if qtype == "" {
		qtype = "TYPE" + strconv.Itoa(int(q.Qtype))
	}
	if outgoing {
		if k.dst.Port() != 53 {
			return
		}
		e.Domain, e.Source, e.Qtype = name, "query", qtype
		if len(t.pending) < 512 {
			e.Token = strconv.FormatInt(now.UnixNano(), 36)
			tx := dnsTransaction{k.src, k.dst, m.Id, k.iface, k.udp}
			t.pending[tx] = question{name, e.Token, q.Qtype, now.Add(15 * time.Second)}
		}
		return
	}
	tx := dnsTransaction{k.dst, k.src, m.Id, k.iface, k.udp}
	p, ok := t.pending[tx]
	if !ok || q.Qtype != p.qtype || name != p.name || !now.Before(p.until) {
		return
	}
	delete(t.pending, tx)
	e.Domain, e.Source, e.Qtype, e.Token = name, "dns-result", qtype, p.token
	e.Status = dns.RcodeToString[m.Rcode]
	if e.Status == "" {
		e.Status = "RCODE " + strconv.Itoa(m.Rcode)
	}
	if m.Truncated {
		e.Status = "TRUNCATED"
		return
	}
	if m.Rcode != dns.RcodeSuccess {
		return
	}
	var addresses []string
	// Follow the queried owner's CNAME chain only, respecting its shortest TTL.
	owner := strings.ToLower(q.Name)
	ttl := uint32(300)
	for depth := 0; depth < 16; depth++ {
		next := ""
		for _, rr := range m.Answer {
			c, ok := rr.(*dns.CNAME)
			if ok && c.Hdr.Class == dns.ClassINET && strings.EqualFold(c.Hdr.Name, owner) {
				next = strings.ToLower(c.Target)
				ttl = min(ttl, c.Hdr.Ttl)
				break
			}
		}
		if next == "" {
			break
		}
		owner = next
	}
	for _, rr := range m.Answer {
		h := rr.Header()
		if h.Class != dns.ClassINET || h.Rrtype != q.Qtype || !strings.EqualFold(h.Name, owner) {
			continue
		}
		var ip netip.Addr
		switch a := rr.(type) {
		case *dns.A:
			ip, _ = netip.AddrFromSlice(a.A.To4())
		case *dns.AAAA:
			ip, _ = netip.AddrFromSlice(a.AAAA)
		}
		lifetime := min(ttl, h.Ttl)
		if !ip.IsValid() {
			continue
		}
		addresses = append(addresses, ip.String())
		if lifetime == 0 {
			continue
		}
		old, known := t.names[ip]
		if !known && len(t.names) >= 2048 {
			continue
		}
		n := dnsName{name, now.Add(time.Duration(lifetime) * time.Second)}
		if now.Before(old.until) && old.name != name {
			n.name = ""
			if old.until.After(n.until) {
				n.until = old.until
			}
		}
		t.names[ip] = n
	}
	e.Answers = strings.Join(addresses, ",")
	return
}

func (t *flowTracker) accept(k flowKey, device string, outgoing bool, dnsBody []byte, now time.Time) (flowEvent, bool) {
	var e flowEvent
	if len(dnsBody) > 0 {
		e = t.dns(k, outgoing, dnsBody, now)
	}
	if !outgoing {
		if e.Source != "dns-result" {
			return e, false
		}
		k.src, k.dst = k.dst, k.src
	}
	if e.Source == "" {
		// One event per TCP open or UDP burst. Include the interface in the key
		// so a network switch is immediately visible even with the same tuple.
		until, seen := t.recent[k]
		period := 15 * time.Second
		if k.udp {
			period = 5 * time.Second
		}
		if seen || len(t.recent) < 4096 {
			t.recent[k] = now.Add(period)
		}
		if now.Before(until) {
			return e, false
		}
		if n, ok := t.names[k.dst.Addr()]; ok && n.name != "" && now.Before(n.until) {
			e.Domain = n.name
			e.Source = "answer"
		}
	}
	e.Time = now.UnixMilli()
	e.Device = device
	e.Local = k.src.Addr().String()
	e.IP = k.dst.Addr().String()
	e.Port = k.dst.Port()
	e.Protocol = "TCP"
	if k.udp {
		e.Protocol = "UDP"
	}
	return e, true
}
