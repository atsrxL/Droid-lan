// Package hotspot connects a verified SoftAP to a private, IPv4-only Ethernet port.
package hotspot

import (
	"bytes"
	"encoding/binary"
	"net"
	"time"
)

type client struct {
	MAC       string
	IP        string
	Up, Down  uint64
	expiry    time.Time
	xid       uint32
	requested bool
}

type switchPort struct {
	clients        map[string]*client
	phone, phoneIP string
	mtu            int
}

var be = binary.BigEndian

func (p *switchPort) arpRequest(c *client) []byte {
	src, _ := net.ParseMAC(p.phone)
	dst, _ := net.ParseMAC(c.MAC)
	from, to := net.ParseIP(p.phoneIP).To4(), net.ParseIP(c.IP).To4()
	if len(src) != 6 || len(dst) != 6 || dst[0]&1 != 0 || !from.IsPrivate() || !to.IsPrivate() ||
		from.Equal(to) || !c.expiry.After(time.Now()) || p.clients[c.MAC] != c {
		return nil
	}
	frame := make([]byte, 60)
	copy(frame, dst)
	copy(frame[6:], src)
	copy(frame[12:], []byte{0x08, 0x06, 0, 1, 0x08, 0, 6, 4, 0, 1})
	copy(frame[22:], src)
	copy(frame[28:], from)
	copy(frame[38:], to)
	return frame
}

// Only attribute an address after seeing a matching client request and upstream
// ACK. Counters are Ethernet bytes accepted by the opposite port, not radio stats.
func (p *switchPort) stations(macs []string) {
	next := make(map[string]*client, len(macs))
	for _, mac := range macs {
		if mac == p.phone {
			continue
		}
		c := p.clients[mac]
		if c == nil {
			c = &client{MAC: mac}
		}
		if !c.expiry.After(time.Now()) || c.IP == p.phoneIP {
			c.IP = ""
		}
		next[mac] = c
	}
	p.clients = next
}

func dhcp(frame []byte, c *client, up bool) bool {
	if len(frame) < 240 || frame[1] != 1 || frame[2] != 6 || be.Uint32(frame[236:]) != 0x63825363 ||
		net.HardwareAddr(frame[28:34]).String() != c.MAC || !bytes.Equal(frame[24:28], []byte{0, 0, 0, 0}) {
		return false
	}
	xid := be.Uint32(frame[4:])
	var kind byte
	var ttl uint32
	for opt := frame[240:]; len(opt) > 0; {
		key := opt[0]
		opt = opt[1:]
		if key == 255 {
			break
		}
		if key == 0 {
			continue
		}
		if len(opt) == 0 || int(opt[0]) >= len(opt) {
			return false
		}
		size := int(opt[0])
		val := opt[1 : 1+size]
		opt = opt[1+size:]
		if key == 53 && size == 1 {
			kind = val[0]
		}
		if key == 51 && size == 4 {
			ttl = be.Uint32(val)
		}
	}
	if up {
		if frame[0] != 1 {
			return false
		}
		switch kind {
		case 1, 3, 8:
			c.xid = xid
			c.requested = true
		case 4, 7:
			c.IP = ""
			c.requested = false
		default:
			return false
		}
		return true
	}
	if frame[0] != 2 || !c.requested || xid != c.xid {
		return false
	}
	switch kind {
	case 2:
	case 5:
		ip := net.IP(frame[16:20])
		if ip.IsPrivate() && ttl != 0 {
			c.IP = ip.String()
			c.expiry = time.Now().Add(time.Duration(ttl) * time.Second)
		}
		c.requested = false
	case 6:
		c.IP = ""
		c.requested = false
	default:
		return false
	}
	return true
}

// Clamp the MSS announced in both directions, including SYN-ACK. Update the
// checksum incrementally (an MSS option may start on an odd byte).
func clamp(tcp []byte, max int) {
	if len(tcp) < 20 || tcp[13]&2 == 0 {
		return
	}
	h := int(tcp[12]>>4) * 4
	if h > len(tcp) {
		return
	}
	for i := 20; i < h; {
		if tcp[i] == 0 {
			return
		}
		if tcp[i] == 1 {
			i++
			continue
		}
		if i+1 >= h || tcp[i+1] < 2 || i+int(tcp[i+1]) > h {
			return
		}
		if tcp[i] == 2 && tcp[i+1] == 4 {
			old := be.Uint16(tcp[i+2:])
			if int(old) <= max {
				return
			}
			next := uint16(max)
			be.PutUint16(tcp[i+2:], next)
			if i%2 != 0 {
				old = old<<8 | old>>8
				next = next<<8 | next>>8
			}
			s := uint32(^be.Uint16(tcp[16:])) + uint32(^old) + uint32(next)
			for s>>16 != 0 {
				s = (s & 65535) + (s >> 16)
			}
			be.PutUint16(tcp[16:], ^uint16(s))
			return
		}
		i += int(tcp[i+1])
	}
}

// No tagged frames, control protocols, IPv6 or downstream DHCP servers.
// Ethernet headers, including broadcast/multicast destinations, remain intact.
func (p *switchPort) admit(b []byte, up bool) (*client, bool) {
	if len(b) < 14 || len(b) > 1514 || b[6]&1 != 0 {
		return nil, false
	}
	src, dst := net.HardwareAddr(b[6:12]).String(), net.HardwareAddr(b[:6]).String()
	c := p.clients[dst]
	if up {
		c = p.clients[src]
		if c == nil {
			return nil, false
		}
	} else if (c == nil && b[0]&1 == 0) || p.clients[src] != nil {
		return nil, false
	}
	pay := b[14:]
	switch be.Uint16(b[12:]) {
	case 0x806:
		if len(pay) < 28 || be.Uint32(pay) != 0x00010800 || be.Uint16(pay[4:]) != 0x0604 || !bytes.Equal(pay[8:14], b[6:12]) {
			return nil, false
		}
		if up && (!c.expiry.After(time.Now()) || c.IP == "" || (!net.IP(pay[14:18]).IsUnspecified() && net.IP(pay[14:18]).String() != c.IP)) {
			return nil, false
		}
		return c, true
	case 0x800:
	default:
		return nil, false
	}
	if len(pay) < 20 || pay[0]>>4 != 4 {
		return nil, false
	}
	h := int(pay[0]&15) * 4
	end := int(be.Uint16(pay[2:]))
	if h < 20 || end < h || end > len(pay) {
		return nil, false
	}
	l4 := pay[h:end]
	frag := be.Uint16(pay[6:]) & 0x3fff
	if pay[9] == 17 {
		if frag != 0 || len(l4) < 8 {
			return nil, false
		}
		s, d := be.Uint16(l4), be.Uint16(l4[2:])
		if s == 67 || s == 68 || d == 67 || d == 68 {
			if len(l4) < 248 || int(be.Uint16(l4[4:])) != len(l4) {
				return nil, false
			}
			if up {
				if s != 68 || d != 67 {
					return nil, false
				}
			} else {
				if s != 67 || d != 68 {
					return nil, false
				}
				mac := net.HardwareAddr(l4[36:42]).String()
				if c != nil && c.MAC != mac {
					return nil, false
				}
				c = p.clients[mac]
				if c == nil {
					return nil, false
				}
			}
			return c, dhcp(l4[8:], c, up)
		}
	}
	if up {
		if c.IP == "" || !c.expiry.After(time.Now()) || net.IP(pay[12:16]).String() != c.IP {
			return nil, false
		}
		// No using the handset as an alternative gateway, including during outages.
		if dst == p.phone && net.IP(pay[16:20]).String() != p.phoneIP {
			return nil, false
		}
	}
	if pay[9] == 6 && frag == 0 {
		clamp(l4, p.mtu-40)
	}
	return c, true
}
