package hotspot

import (
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"unsafe"

	"github.com/vishvananda/netlink"
	"github.com/vishvananda/netlink/nl"
	"golang.org/x/sys/unix"
)

// This journal lives only in the root supervisor's 0700 session directory.
// A replacement interface or a different filter never belongs to this session.
type guard struct {
	Index, Token int
	Name, MAC    string
	Created      bool
}

var parents = []uint32{netlink.HANDLE_MIN_EGRESS, netlink.HANDLE_MIN_INGRESS}

func atomic(name string, v any) error {
	raw, err := json.Marshal(v)
	if err != nil {
		return err
	}
	if err = os.WriteFile(name+".new", raw, 0600); err != nil {
		return err
	}
	return os.Rename(name+".new", name)
}
func (g guard) qdisc() *netlink.Clsact {
	return &netlink.Clsact{QdiscAttrs: netlink.QdiscAttrs{LinkIndex: g.Index, Parent: netlink.HANDLE_CLSACT, Handle: 0xffff0000}}
}
func (g guard) rule(dir, slot int) *netlink.U32 {
	// Leave WLAN association/key exchange to the radio. No IP traffic reaches
	// Android tethering, and Android's own DHCP/RA cannot leave on this port.
	// clsact shares U32 hash tables for identical priorities across the two hooks.
	// A distinct priority per direction keeps ownership checks unambiguous.
	proto, verdict := uint16(0x888e), netlink.TC_ACT_OK
	if slot == 1 {
		proto, verdict = unix.ETH_P_ALL, netlink.TC_ACT_SHOT
	}
	return &netlink.U32{FilterAttrs: netlink.FilterAttrs{LinkIndex: g.Index, Parent: parents[dir], Priority: uint16(dir*2 + slot + 1), Protocol: proto},
		Actions: []netlink.Action{&netlink.GenericAction{ActionAttrs: netlink.ActionAttrs{Index: g.Token + dir*2 + slot, Action: verdict}}}}
}
func (g guard) ours(f netlink.Filter, dir int) bool {
	u, ok := f.(*netlink.U32)
	if !ok || int(u.Priority) <= dir*2 || int(u.Priority) > dir*2+2 || len(u.Actions) != 1 || u.Sel == nil || len(u.Sel.Keys) != 1 || u.Sel.Keys[0].Mask != 0 {
		return false
	}
	want := g.rule(dir, int(u.Priority)-dir*2-1)
	a, ok := u.Actions[0].(*netlink.GenericAction)
	return ok && u.Protocol == want.Protocol && a.Index == want.Actions[0].Attrs().Index && a.Action == want.Actions[0].Attrs().Action
}
func (g guard) check() error {
	return g.checkCounts(nil)
}

// Packet totals belong to the two token-matched GACT drop actions, in
// parents order. Reading them together also verifies both hooks each time.
type dropCounts [2]uint64

func (c dropCounts) resetSince(before dropCounts) bool {
	return c[0] < before[0] || c[1] < before[1]
}

func (c dropCounts) advanced(dir int, before dropCounts) bool {
	return !c.resetSince(before) && c[dir] > before[dir]
}

func (g guard) checkCounts(counts *dropCounts) error {
	dev, err := netlink.LinkByIndex(g.Index)
	if err != nil {
		return err
	}
	a := dev.Attrs()
	if a.Name != g.Name || a.HardwareAddr.String() != g.MAC || a.MasterIndex != 0 || a.Flags&net.FlagUp == 0 || a.MTU != 1500 || a.Xdp != nil && a.Xdp.Attached {
		return errors.New("热点接口、MTU 或卸载路径发生变化")
	}
	for dir, parent := range parents {
		filters, err := netlink.FilterList(dev, parent)
		if err != nil {
			return err
		}
		var mask int
		for _, f := range filters {
			if !g.ours(f, dir) {
				return errors.New("热点存在其他 TC/BPF 规则")
			}
			if counts != nil && int(f.Attrs().Priority) == dir*2+2 {
				stats := f.(*netlink.U32).Actions[0].Attrs().Statistics
				if stats == nil || stats.Basic == nil {
					return errors.New("无法读取热点隔离规则计数")
				}
				counts[dir] = uint64(stats.Basic.Packets)
			}
			mask |= 1 << (int(f.Attrs().Priority) - dir*2)
		}
		if len(filters) != 2 || mask != 6 {
			return errors.New("热点隔离规则未完整生效")
		}
	}
	return checkTCX(g.Index)
}

// FilterList hides U32 hash tables. An empty table can belong to another
// process, so check the raw dump before claiming a hook or removing clsact.
func emptyHook(index int, parent uint32) (bool, error) {
	req := nl.NewNetlinkRequest(unix.RTM_GETTFILTER, unix.NLM_F_DUMP)
	req.AddData(&nl.TcMsg{Family: nl.FAMILY_ALL, Ifindex: int32(index), Parent: parent})
	rows, err := req.Execute(unix.NETLINK_ROUTE, unix.RTM_NEWTFILTER)
	return len(rows) == 0, err
}

// Linux 6.6 TCX programs are not listed in a classic RTM_GETTFILTER
// dump. BPF_PROG_QUERY with a null ID array reads just the attachment count.
// Never load, attach, detach, or replace a program.
func checkTCX(index int) error {
	for _, kind := range []uint32{unix.BPF_TCX_INGRESS, unix.BPF_TCX_EGRESS} {
		var q struct {
			IfIndex, AttachType, QueryFlags, AttachFlags uint32
			ProgIDs                                      uint64
			Count, Pad                                   uint32
		}
		q.IfIndex = uint32(index)
		q.AttachType = kind
		_, _, errno := unix.Syscall(unix.SYS_BPF, unix.BPF_PROG_QUERY, uintptr(unsafe.Pointer(&q)), unsafe.Sizeof(q))
		if errno != 0 {
			return fmt.Errorf("无法核实 TCX 挂载（%v）", errno)
		}
		if q.Count != 0 {
			return errors.New("检测到 TCX 程序挂载")
		}
	}
	return nil
}

func checkPort(r radio, current int) (bool, error) {
	dev, err := netlink.LinkByIndex(r.index)
	if err != nil {
		return false, err
	}
	a := dev.Attrs()
	if a.Name != r.name || a.MasterIndex != 0 || a.Flags&net.FlagUp == 0 || a.MTU != 1500 || len(a.HardwareAddr) != 6 || a.Xdp != nil && a.Xdp.Attached {
		return false, errors.New("热点已入桥、存在卸载或 MTU 非 1500")
	}
	q, err := netlink.QdiscList(dev)
	if err != nil {
		return false, err
	}
	exists := false
	for _, v := range q {
		if v.Type() == "ingress" {
			return false, errors.New("已有系统 ingress 规则")
		}
		if v.Type() == "clsact" {
			exists = true
			continue
		}
		if v.Attrs().Handle != 0 {
			clear, err := emptyHook(r.index, v.Attrs().Handle)
			if err != nil || !clear {
				return false, errors.New("存在其他队列过滤器或无法核验")
			}
		}
	}
	// Only a read-only check of a running session supplies an action token.
	// Actual admission always requires both hooks to be empty.
	if current > 0 {
		g := guard{Index: r.index, Name: r.name, MAC: a.HardwareAddr.String(), Token: current}
		return exists, g.check()
	}
	for _, parent := range parents {
		clear, e := emptyHook(r.index, parent)
		if e != nil {
			return false, errors.New("无法核实热点 TC 过滤器")
		}
		if !clear {
			filters, err := netlink.FilterList(dev, parent)
			if err == nil {
				for _, f := range filters {
					if f.Type() == "bpf" {
						return false, errors.New("检测到 TC BPF 程序挂载，转发用途未确认")
					}
				}
			}
			return false, errors.New("存在其他 TC 过滤器或过滤表")
		}
	}
	return exists, checkTCX(r.index)
}

func protect(r radio, binding *localBinding) (guard, error) {
	var g guard
	exists, err := checkPort(r, 0)
	if err != nil {
		return g, err
	}
	dev, err := netlink.LinkByIndex(r.index)
	if err != nil {
		return g, err
	}
	a := dev.Attrs()
	if a.Name != r.name {
		return g, errors.New("热点接口已重建")
	}
	if binding != nil {
		if a.HardwareAddr.String() != binding.mac {
			return g, errRadio
		}
		if err = binding.check(r); err != nil {
			return g, err
		}
	}
	var seed [4]byte
	if _, err = rand.Read(seed[:]); err != nil {
		return g, err
	}
	g = guard{Index: r.index, Token: int(be.Uint32(seed[:])&0x3ffffff0) + 1024, Name: r.name, MAC: a.HardwareAddr.String()}
	if !exists {
		if err = netlink.QdiscAdd(g.qdisc()); err != nil {
			return g, fmt.Errorf("内核不支持独立 clsact: %w", err)
		}
		g.Created = true
	}
	if err = atomic("hotspot-guard", g); err != nil {
		return g, err
	}
	for dir := range parents {
		for slot := 0; slot < 2; slot++ {
			if err = netlink.FilterAdd(g.rule(dir, slot)); err != nil {
				return g, fmt.Errorf("无法安装 TC U32/GACT 隔离规则: %w", err)
			}
		}
	}
	return g, g.check()
}

// Ordinary stack transmission must hit the drop action. Use an inert
// experimental Ethertype, addressed to the AP itself, before opening the TAP.
func (g guard) probe(after *dropCounts) error {
	fd, err := unix.Socket(unix.AF_PACKET, unix.SOCK_RAW|unix.SOCK_NONBLOCK|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return err
	}
	defer unix.Close(fd)
	payload := make([]byte, 60)
	mac, _ := net.ParseMAC(g.MAC)
	copy(payload, mac)
	copy(payload[6:], mac)
	be.PutUint16(payload[12:], 0x88b5)
	var before dropCounts
	if err = g.checkCounts(&before); err != nil {
		return err
	}
	err = unix.Sendto(fd, payload, 0, &unix.SockaddrLinklayer{Ifindex: g.Index, Protocol: nl.Swap16(0x88b5)})
	if !errors.Is(err, unix.ENOBUFS) || g.checkCounts(after) != nil || !after.advanced(0, before) {
		return errors.New("无法验证热点发送隔离，已暂停")
	}
	return nil
}
func (g guard) release() error {
	if g.Index == 0 {
		return nil
	}
	dev, err := netlink.LinkByIndex(g.Index)
	if err != nil {
		var absent netlink.LinkNotFoundError
		if !errors.As(err, &absent) {
			return err
		}
	} else {
		// A radio can be renamed or randomized in place. Match the session's
		// actions by token, and leave the qdisc if the device identity changed.
		empty := dev.Attrs().HardwareAddr.String() == g.MAC && dev.Attrs().Name == g.Name
		for dir, parent := range parents {
			fs, e := netlink.FilterList(dev, parent)
			if e != nil {
				return e
			}
			for _, f := range fs {
				if !g.ours(f, dir) {
					empty = false
					continue
				}
				// Remove the U32 table only if its sole rule is our own. A late
				// foreign filter at this priority must survive our detach.
				exclusive := true
				for _, other := range fs {
					if other != f && other.Attrs().Priority == f.Attrs().Priority {
						exclusive = false
						break
					}
				}
				if exclusive {
					f.Attrs().Handle = 0
				}
				if e = netlink.FilterDel(f); e != nil && !errors.Is(e, unix.ENOENT) {
					return e
				}
			}
			left, e := netlink.FilterList(dev, parent)
			if e != nil {
				return e
			}
			for _, f := range left {
				if g.ours(f, dir) {
					return errors.New("热点过滤器仍存在")
				}
				empty = false
			}
		}
		for _, parent := range parents {
			clear, e := emptyHook(g.Index, parent)
			if e != nil {
				return e
			}
			empty = empty && clear
		}
		if g.Created && empty && checkTCX(g.Index) == nil {
			if e := netlink.QdiscDel(g.qdisc()); e != nil && !errors.Is(e, unix.ENOENT) && !errors.Is(e, unix.EINVAL) {
				return e
			}
		}
	}
	os.Remove("hotspot-guard")
	return nil
}
