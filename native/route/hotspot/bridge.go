package hotspot

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/vishvananda/netlink"
	"github.com/vishvananda/netlink/nl"
	"golang.org/x/sys/unix"
)

const (
	bridgeName = "dltap0"
	transport  = "dlvx0"
	edge       = "dlap0"
)

func disable6(name string) error {
	f := "/proc/sys/net/ipv6/conf/" + name + "/disable_ipv6"
	if err := os.WriteFile(f, []byte("1"), 0600); err != nil && !os.IsNotExist(err) {
		return err
	}
	return nil
}
func owned(alias string) bool {
	v, err := os.ReadFile("/sys/class/net/" + bridgeName + "/ifalias")
	return err == nil && len(alias) > 10 && strings.TrimSpace(string(v)) == alias
}
func setup(phone net.HardwareAddr, mtu int) error {
	vx, err := netlink.LinkByName(transport)
	if err != nil {
		return err
	}
	if vx.Attrs().MTU != 1500 || vx.Attrs().MasterIndex != 0 || bytes.Equal(vx.Attrs().HardwareAddr, phone) {
		return errors.New("传输 TAP 状态错误")
	}
	if err = disable6(transport); err != nil {
		return err
	}
	var tag [12]byte
	if _, err = rand.Read(tag[:]); err != nil {
		return err
	}
	alias := fmt.Sprintf("droidlan-%x", tag)
	if err = os.WriteFile("hotspot-owner", []byte(alias), 0600); err != nil {
		return err
	}
	snoop := false
	br := &netlink.Bridge{LinkAttrs: netlink.LinkAttrs{Name: bridgeName, HardwareAddr: phone}, MulticastSnooping: &snoop}
	if err = netlink.LinkAdd(br); err != nil {
		return fmt.Errorf("无法创建手机网桥: %w", err)
	}
	if err = netlink.LinkSetAlias(br, alias); err != nil || !owned(alias) {
		netlink.LinkDel(br)
		return errors.New("无法为临时网桥设置所有权标记")
	}
	if err = disable6(bridgeName); err != nil {
		return err
	}
	if err = os.WriteFile("/proc/sys/net/ipv4/conf/"+bridgeName+"/forwarding", []byte("0"), 0600); err != nil {
		return err
	}
	if err = netlink.LinkSetMaster(vx, br); err != nil {
		return err
	}
	if err = netlink.LinkSetMTU(br, mtu); err != nil {
		return err
	}
	if err = netlink.LinkSetUp(br); err != nil {
		return err
	}
	link, err := netlink.LinkByName(bridgeName)
	if err != nil {
		return err
	}
	if !owned(alias) || link.Attrs().MTU != mtu || !bytes.Equal(link.Attrs().HardwareAddr, phone) {
		return fmt.Errorf("网桥身份核对失败 · 标记 %t，MTU %d，MAC %t", owned(alias), link.Attrs().MTU, bytes.Equal(link.Attrs().HardwareAddr, phone))
	}
	return os.WriteFile("hotspot-ready", []byte("1"), 0600)
}

// Cleanup also runs from the supervisor after abnormal helper exit.
func Cleanup() error {
	var cleanup error
	if raw, e := os.ReadFile("hotspot-guard"); e == nil {
		var g guard
		if e = json.Unmarshal(raw, &g); e != nil {
			return e
		}
		cleanup = g.release()
	} else if !os.IsNotExist(e) {
		return e
	}
	if raw, e := os.ReadFile("hotspot-owner"); e == nil {
		br, err := netlink.LinkByName(bridgeName)
		var absent netlink.LinkNotFoundError
		if err != nil && !errors.As(err, &absent) {
			return errors.Join(cleanup, err)
		}
		if err == nil && br.Type() == "bridge" && owned(string(raw)) {
			if err = netlink.LinkDel(br); err != nil {
				return errors.Join(cleanup, err)
			}
		}
		os.Remove("hotspot-owner")
	} else if !os.IsNotExist(e) {
		return errors.Join(cleanup, e)
	}
	return cleanup
}

type linkPort struct {
	guard
	switchPort
	ap, tap         int
	binding         *localBinding
	counts          dropCounts
	ingressFloor    dropCounts
	verifiedIngress bool
	probesLeft      int
}

func (l *linkPort) isolate() {
	l.clients = nil
	l.closeSockets()
}

func (l *linkPort) closeSockets() {
	l.verifiedIngress = false
	l.probesLeft = 0
	if l.tap >= 0 {
		unix.Close(l.tap)
		l.tap = -1
	}
	if l.ap >= 0 {
		unix.Close(l.ap)
		l.ap = -1
	}
}

func (l *linkPort) checkActive() error {
	if l.binding != nil {
		if err := l.binding.owner.live(); err != nil {
			return err
		}
	}
	var next dropCounts
	if err := l.checkCounts(&next); err != nil {
		if l.binding != nil {
			if lost := l.binding.check(radio{index: l.Index, name: l.Name}); lost != nil {
				return lost
			}
		}
		return err
	}
	if next.resetSince(l.counts) {
		return errors.New("热点隔离规则计数已重置")
	}
	l.counts = next
	return nil
}

// The real AP never becomes a kernel bridge member. Only this non-persistent
// TAP can inject validated frames into the phone bridge. Closing it cuts both
// directions before restoring any tethering rules.
func (l *linkPort) attach() error {
	if l.binding != nil {
		if err := l.binding.check(radio{index: l.Index, name: l.Name}); err != nil {
			return err
		}
		// probe establishes a new counter baseline. Check continuity against
		// the old one first, before reusing any station lease.
		if len(l.clients) != 0 {
			if err := l.checkActive(); err != nil {
				return err
			}
		}
	}
	if err := l.probe(&l.counts); err != nil {
		return err
	}
	l.ingressFloor = l.counts
	l.verifiedIngress = false
	fd, err := unix.Socket(unix.AF_PACKET, unix.SOCK_RAW|unix.SOCK_NONBLOCK|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return err
	}
	l.ap = fd
	// AF_PACKET receives before TC ingress. Only this dedicated radio writer
	// transmits directly; ordinary stack egress remains quarantined by clsact.
	for _, option := range []int{unix.PACKET_IGNORE_OUTGOING, unix.PACKET_QDISC_BYPASS, unix.PACKET_AUXDATA} {
		if err = unix.SetsockoptInt(fd, unix.SOL_PACKET, option, 1); err != nil {
			return err
		}
	}
	if err = unix.Bind(fd, &unix.SockaddrLinklayer{Ifindex: l.Index, Protocol: nl.Swap16(unix.ETH_P_ALL)}); err != nil {
		return err
	}
	m := &unix.PacketMreq{Ifindex: int32(l.Index), Type: unix.PACKET_MR_PROMISC}
	if err = unix.SetsockoptPacketMreq(fd, unix.SOL_PACKET, unix.PACKET_ADD_MEMBERSHIP, m); err != nil {
		return err
	}
	l.tap, err = unix.Open("/dev/tun", unix.O_RDWR|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if errors.Is(err, unix.ENOENT) {
		l.tap, err = unix.Open("/dev/net/tun", unix.O_RDWR|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	}
	if err != nil {
		return err
	}
	req, err := unix.NewIfreq(edge)
	if err != nil {
		return err
	}
	req.SetUint16(unix.IFF_TAP | unix.IFF_NO_PI | unix.IFF_TUN_EXCL)
	if err = unix.IoctlIfreq(l.tap, unix.TUNSETIFF, req); err != nil {
		return err
	}
	tap, err := netlink.LinkByName(edge)
	if err != nil {
		return err
	}
	if err = disable6(edge); err != nil {
		return err
	}
	br, err := netlink.LinkByName(bridgeName)
	if err != nil {
		return err
	}
	if err = netlink.LinkSetMasterByIndex(tap, br.Attrs().Index); err != nil {
		return err
	}
	if err = netlink.LinkSetUp(tap); err != nil {
		return err
	}
	if err = netlink.LinkSetMTU(br, l.mtu); err != nil {
		return err
	}
	return l.checkActive()
}

// Solicit fresh ingress evidence from idle stations after a verified reopen.
// Send only our own ARP requests, never a buffered LAN frame. Replies still
// have to pass admit and advance the pinned TC ingress drop counter in relay.
func (l *linkPort) solicitIngress() {
	if l.binding == nil || l.verifiedIngress || l.probesLeft == 0 {
		return
	}
	l.probesLeft--
	for _, c := range l.clients {
		if frame := l.arpRequest(c); frame != nil {
			_ = unix.Sendto(l.ap, frame, 0, &unix.SockaddrLinklayer{Ifindex: l.Index, Protocol: nl.Swap16(unix.ETH_P_ARP)})
		}
	}
}

func (l *linkPort) relay(deadline time.Time, stop <-chan os.Signal) error {
	buf := make([]byte, 1518)
	aux := make([]byte, 128)
	fds := []unix.PollFd{{Fd: int32(l.ap), Events: unix.POLLIN}, {Fd: int32(l.tap), Events: unix.POLLIN}}
	verify := time.Now()
	// On a dedicated AP require fresh receive evidence in each active batch.
	// A quiet period must not block replies to clients already admitted.
	needIngress := !l.verifiedIngress || l.binding != nil
	for time.Now().Before(deadline) {
		select {
		case <-stop:
			return errStop
		default:
		}
		if time.Now().After(verify) {
			if !exists("hotspot-on") {
				return nil
			}
			if err := l.checkActive(); err != nil {
				return err
			}
			verify = time.Now().Add(250 * time.Millisecond)
		}
		_, err := unix.Poll(fds, 100)
		if errors.Is(err, unix.EINTR) {
			continue
		}
		if err != nil {
			return err
		}
		for i, entry := range fds {
			if entry.Revents&(unix.POLLERR|unix.POLLHUP|unix.POLLNVAL) != 0 {
				if l.binding != nil && i == 0 {
					return errRadio
				}
				return errors.New("热点端口已重建")
			}
			if entry.Revents&unix.POLLIN == 0 {
				continue
			}
			up := i == 0
			n := 0
			if up {
				var an, flags int
				var from unix.Sockaddr
				n, an, flags, from, err = unix.Recvmsg(l.ap, buf, aux, unix.MSG_TRUNC)
				if err == nil {
					src, ok := from.(*unix.SockaddrLinklayer)
					if !ok || src.Ifindex != l.Index || src.Pkttype == unix.PACKET_OUTGOING || flags&(unix.MSG_TRUNC|unix.MSG_CTRUNC) != 0 {
						continue
					}
					cmsg, e := unix.ParseSocketControlMessage(aux[:an])
					if e != nil || len(cmsg) != 1 || len(cmsg[0].Data) < 4 || u32(cmsg[0].Data)&unix.TP_STATUS_VLAN_VALID != 0 {
						continue
					}
				}
			} else {
				n, err = unix.Read(l.tap, buf)
			}
			if err == unix.EAGAIN || err == unix.EINTR {
				continue
			}
			if err != nil {
				return err
			}
			if n > 1514 {
				continue
			}
			b := buf[:n]
			// A stale Android hotspot gateway is not a home destination. Do not
			// flood its unknown unicast to the VXLAN as the client changes leases.
			if up && len(b) >= 6 && net.HardwareAddr(b[:6]).String() == l.MAC {
				continue
			}
			if !up && (!l.verifiedIngress || len(l.clients) == 0) {
				continue
			}
			c, ok := l.admit(b, up)
			if !ok {
				continue
			}
			if up {
				if needIngress {
					if err := l.checkActive(); err != nil {
						return err
					}
					if !l.counts.advanced(1, l.ingressFloor) {
						return errors.New("无法确认热点接收隔离")
					}
					needIngress = false
					l.verifiedIngress = true
				}
				// The TC total can already include frames still queued on the
				// packet socket. Account for only the frames consumed so far.
				l.ingressFloor[1]++
				_, err = unix.Write(l.tap, b)
			} else {
				err = unix.Sendto(l.ap, b, 0, &unix.SockaddrLinklayer{Ifindex: l.Index, Protocol: nl.Swap16(be.Uint16(b[12:]))})
			}
			if err == unix.EAGAIN || err == unix.ENOBUFS || err == unix.EINTR {
				continue
			}
			if err != nil {
				return err
			}
			if c != nil {
				if up {
					c.Up += uint64(n)
				} else {
					c.Down += uint64(n)
				}
			}
		}
	}
	return nil
}

var errStop = errors.New("stop")

func exists(file string) bool { _, e := os.Stat(file); return e == nil }

type report struct {
	State, Detail string
	Clients       []*client
	ApBytes       *uint64 `json:",omitempty"`
	Guard         int  `json:",omitempty"`
	Verifying     bool `json:",omitempty"`
}

func (l *linkPort) publish(state, detail string) {
	msg := report{State: state, Detail: detail}
	if state == "ready" || state == "active" {
		msg.Guard = l.Token
		// Station counters disappear on disconnect. Sample the bound AP itself
		// so PadMate's idle policy can compare totals across station changes.
		if link, err := netlink.LinkByIndex(l.Index); err == nil {
			a := link.Attrs()
			if a.Name == l.Name && a.HardwareAddr.String() == l.MAC && a.Statistics != nil {
				total := a.Statistics.RxBytes + a.Statistics.TxBytes
				msg.ApBytes = &total
			}
		}
		for _, c := range l.clients {
			msg.Clients = append(msg.Clients, c)
			if state == "ready" && c.IP != "" {
				msg.Verifying = true
			}
		}
	}
	sort.Slice(msg.Clients, func(i, j int) bool { return msg.Clients[i].MAC < msg.Clients[j].MAC })
	raw, _ := json.Marshal(msg)
	fmt.Printf("HOTSPOT %s\n", raw)
}

func Run(mac, mtu string) error {
	return runBridge(mac, mtu, nil)
}

func RunLocal(mac, mtu string) error {
	if os.Geteuid() != 0 {
		return errors.New("需要 Root 核实专用热点")
	}
	owner, _, err := readOwner(os.Stdin, false)
	if err != nil {
		return err
	}
	binding, err := owner.bind()
	if err != nil {
		return err
	}
	return runBridge(mac, mtu, binding)
}

func runBridge(mac, mtu string, binding *localBinding) error {
	phone, err := net.ParseMAC(mac)
	if err != nil || len(phone) != 6 {
		return errors.New("手机 MAC 无效")
	}
	size, err := strconv.Atoi(mtu)
	if err != nil || size < 576 || size > 1370 {
		return errors.New("手机 MTU 无效")
	}
	endpoint, err := os.ReadFile("endpoint")
	if err != nil {
		return err
	}
	host := strings.TrimSpace(string(endpoint))
	if binding != nil {
		if net.ParseIP(host).To4() == nil {
			return errors.New("无法核实 WireGuard 端点")
		}
		survey := localSurvey{binding: binding}
		return superviseBound(phone, size, func() (radio, error) {
			r, _, err := survey.scan(false, 0, host)
			return r, err
		}, binding)
	}
	return supervise(phone, size, func() (radio, error) { return androidRadio(host) })
}
func supervise(phone net.HardwareAddr, mtu int, scan discover) error {
	return superviseBound(phone, mtu, scan, nil)
}

func superviseBound(phone net.HardwareAddr, mtu int, scan discover, binding *localBinding) (result error) {
	parent := os.Getppid()
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, syscall.SIGHUP, syscall.SIGINT)
	defer signal.Stop(stop)
	port := &linkPort{ap: -1, tap: -1, binding: binding, switchPort: switchPort{phone: phone.String(), mtu: mtu}}
	defer func() {
		port.isolate()
		if result != nil && exists("hotspot-guard") && parent == os.Getppid() {
			return
		}
		result = errors.Join(result, Cleanup())
	}()
	if err := setup(phone, mtu); err != nil {
		return err
	}
	// A slow Android binder query must not block the packet path. Expire old
	// evidence on timeout. Only a fresh matching inventory can open the gate.
	type snapshot struct {
		radio
		err error
		at  time.Time
	}
	updates := make(chan snapshot, 1)
	done := make(chan struct{})
	defer close(done)
	go func() {
		for {
			// The phone may spend seconds acquiring its lease. Do not queue a
			// pre-lease snapshot as permission to attach the dedicated radio.
			if binding != nil && !exists("hotspot-on") {
				select {
				case <-done:
					return
				case <-time.After(60 * time.Millisecond):
					continue
				}
			}
			start := time.Now()
			r, err := scan()
			select {
			case updates <- snapshot{r, err, start}:
			case <-done:
				return
			}
			select {
			case <-time.After(time.Second):
			case <-done:
				return
			}
		}
	}()
	// Loss of the reservation or its radio is terminal for this session's
	// edge only. Keep the phone bridge and lease until the supervisor stops.
	locked := false
	lockLost := func(err error) bool {
		if binding == nil || (!errors.Is(err, errOwner) && !errors.Is(err, errRadio)) {
			return false
		}
		port.isolate()
		locked = true
		// Android can reuse the AP netdev for the handset's Wi-Fi STA.
		// The closed edge must never leave a drop filter on that new role.
		if e := port.release(); e != nil {
			port.publish("isolated", "无法完整撤销热点隔离，请断开隧道后检查接口")
			return true
		}
		port.guard = guard{}
		port.publish("expired", err.Error())
		return true
	}
	var until, resumeAt, nextCheck time.Time
	var home string
	paused, needPair := false, false
	// Only a short lapse in survey evidence can retain leases. A failed
	// guard check, replacement radio or shared AP always loses its records.
	var retainUntil time.Time
	suspend := func() {
		port.closeSockets()
		if binding == nil || port.Token == 0 || port.checkActive() != nil {
			port.clients = nil
			return
		}
		if retainUntil.IsZero() {
			retainUntil = time.Now().Add(time.Minute).Round(0)
		}
		resumeAt, needPair = time.Now(), true
	}
	for parent == os.Getppid() {
		if locked || !exists("hotspot-on") {
			if !locked && binding != nil && exists("hotspot-hold") {
				// Keep only this reservation's station leases in memory. Neither
				// socket can forward while the phone has no address.
				port.closeSockets()
				paused = true
				if time.Now().After(nextCheck) {
					lockLost(binding.check(radio{index: binding.index, name: binding.name}))
					nextCheck = time.Now().Add(500 * time.Millisecond)
				}
			} else if !paused || locked {
				port.isolate()
			}
			if exists("hotspot-hold") && !exists("hotspot-quiet") {
				if err := os.WriteFile("hotspot-quiet", []byte("1"), 0600); err != nil {
					return err
				}
			}
			select {
			case <-stop:
				return nil
			case <-time.After(60 * time.Millisecond):
				continue
			}
		}
		if paused {
			paused, needPair = false, true
			resumeAt = time.Now()
		}
		select {
		case <-stop:
			return nil
		case s := <-updates:
			if lockLost(s.err) {
				continue
			}
			if s.at.Before(resumeAt) {
				continue
			}
			if time.Since(s.at) > 3*time.Second {
				if binding == nil {
					continue
				}
				s.err = errors.New("专用热点状态确认超时，已停止转发")
			}
			until = s.at.Add(4 * time.Second)
			if binding != nil {
				if lockLost(binding.check(s.radio)) {
					continue
				}
				if s.err == nil && port.Index != 0 {
					_, s.err = checkPort(s.radio, port.Token)
					if s.err != nil {
						port.isolate()
					}
				}
			} else if port.Index != 0 {
				changed := s.index != port.Index || s.name != port.Name
				if s.err == nil && !changed {
					iface, err := net.InterfaceByIndex(port.Index)
					changed = err == nil && iface.HardwareAddr.String() != port.MAC
				}
				if errors.Is(s.err, noAP) || s.err == nil && changed {
					port.isolate()
					if err := port.release(); err != nil {
						return err
					}
					port.guard = guard{}
				}
			}
			if s.err != nil {
				suspend()
				state := "blocked"
				if errors.Is(s.err, noAP) {
					state = "waiting"
				} else if port.Index != 0 {
					state = "isolated"
				}
				port.publish(state, s.err.Error())
				continue
			}
			// The scanner may have cached its first sample before the pause.
			// Require a second post-resume inventory before reopening the port.
			if needPair {
				needPair = false
				port.stations(s.stations)
				continue
			}
			raw, err := os.ReadFile("lease")
			fields := strings.Fields(string(raw))
			if err != nil || len(fields) < 2 {
				port.isolate()
				continue
			}
			if home != fields[1] || !retainUntil.IsZero() && time.Now().After(retainUntil) {
				port.clients = nil
			}
			home = fields[1]
			port.phoneIP = strings.SplitN(fields[0], "/", 2)[0]
			if port.Index == 0 {
				g, e := protect(s.radio, binding)
				if e != nil {
					if err := g.release(); err != nil {
						return err
					}
					if lockLost(e) {
						continue
					}
					port.publish("blocked", e.Error())
					continue
				}
				port.guard = g
			}
			if port.tap < 0 {
				if err := port.attach(); err != nil {
					if lockLost(err) {
						continue
					}
					port.isolate()
					port.publish("isolated", "端口无法启用 · "+err.Error())
					continue
				}
			}
			if !resumeAt.IsZero() {
				_, network, err := net.ParseCIDR(home)
				for _, c := range port.clients {
					c.requested = false
					// Also count time spent asleep against the upstream TTL.
					if !c.expiry.Round(0).After(time.Now()) || err != nil || !network.Contains(net.ParseIP(c.IP)) {
						c.IP = ""
					}
				}
				port.probesLeft = 3
				retainUntil = time.Time{}
				resumeAt = time.Time{}
			}
			port.stations(s.stations)
			if exists("hotspot-on") {
				port.solicitIngress()
			}
			if !port.verifiedIngress || len(port.clients) == 0 {
				port.publish("ready", port.Name)
			} else {
				port.publish("active", port.Name)
			}
		default:
			if port.tap < 0 {
				time.Sleep(60 * time.Millisecond)
				continue
			}
			if time.Now().After(until) {
				suspend()
				port.publish("isolated", "热点状态确认超时，已隔离")
				continue
			}
			if err := port.relay(time.Now().Add(180*time.Millisecond), stop); err != nil {
				if errors.Is(err, errStop) {
					return nil
				}
				if lockLost(err) {
					continue
				}
				port.isolate()
				port.publish("isolated", "转发已停止 · "+err.Error())
			}
		}
	}
	return nil
}
