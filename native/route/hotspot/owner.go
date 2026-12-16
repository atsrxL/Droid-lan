package hotspot

import (
	"bytes"
	"errors"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
)

// Supplied on the private pipe only after RootAp verifies its reservation.
// Never persist this identity or discover a replacement by process name.
type rootOwner struct {
	pid   int
	ticks uint64
}

var (
	errOwner = errors.New("无法确认本次 Root 专用热点预约，请重新连接")
	errRadio = errors.New("专用热点接口已变化或无法核实，请重新连接")
)

func readOwner(in io.Reader, preflight bool) (rootOwner, int, error) {
	raw, err := io.ReadAll(io.LimitReader(in, 65))
	if err != nil || len(raw) > 64 {
		return rootOwner{}, 0, errOwner
	}
	line := strings.TrimSuffix(string(raw), "\n")
	var token uint64
	if preflight {
		field, rest, ok := strings.Cut(line, " ")
		token, err = strconv.ParseUint(field, 10, 31)
		if !ok || err != nil {
			return rootOwner{}, 0, errOwner
		}
		line = rest
	}
	id, start, ok := strings.Cut(line, ":")
	pid, e1 := strconv.ParseUint(id, 10, 31)
	ticks, e2 := strconv.ParseUint(start, 10, 64)
	if !ok || e1 != nil || e2 != nil || pid <= 1 || ticks == 0 {
		return rootOwner{}, 0, errOwner
	}
	return rootOwner{int(pid), ticks}, int(token), nil
}

func (o rootOwner) matches(cmd, status, stat []byte) bool {
	first, _, _ := bytes.Cut(cmd, []byte{0})
	if string(bytes.TrimRight(first, " \t\r\n")) != "droidlan-ap" {
		return false
	}
	uid := false
	for _, line := range strings.Split(string(status), "\n") {
		if rest, ok := strings.CutPrefix(line, "Uid:"); ok {
			if uid || strings.Join(strings.Fields(rest), " ") != "0 0 0 0" {
				return false
			}
			uid = true
		}
	}
	// comm (field 2) may contain spaces or ')'. The suffix starts at state
	// (field 3), so process starttime (field 22) is at offset 19.
	end := bytes.LastIndexByte(stat, ')')
	if !uid || end < 0 || !bytes.HasPrefix(stat, []byte(strconv.Itoa(o.pid)+" (")) {
		return false
	}
	fields := strings.Fields(string(stat[end+1:]))
	if len(fields) < 20 || fields[0] == "Z" || fields[0] == "X" || fields[0] == "x" {
		return false
	}
	ticks, err := strconv.ParseUint(fields[19], 10, 64)
	return err == nil && ticks == o.ticks
}

func (o rootOwner) live() error {
	base := "/proc/" + strconv.Itoa(o.pid) + "/"
	cmd, e1 := os.ReadFile(base + "cmdline")
	status, e2 := os.ReadFile(base + "status")
	stat, e3 := os.ReadFile(base + "stat")
	if e1 != nil || e2 != nil || e3 != nil || !o.matches(cmd, status, stat) {
		return errOwner
	}
	return nil
}

// A session has exactly one immutable AP binding. A new AP, even one with
// the same interface name, needs a new explicit connection.
type localBinding struct {
	owner rootOwner
	index int
	name  string
	mac   string
}

func (o rootOwner) bind() (*localBinding, error) {
	if err := o.live(); err != nil {
		return nil, err
	}
	r, err := wirelessRole()
	if err != nil {
		return nil, err
	}
	dev, err := net.InterfaceByIndex(r.index)
	if err != nil || dev.Name != r.name || dev.Flags&net.FlagUp == 0 || len(dev.HardwareAddr) != 6 {
		return nil, errRadio
	}
	return &localBinding{o, r.index, r.name, dev.HardwareAddr.String()}, nil
}

func (b *localBinding) check(r radio) error {
	if r.index != b.index || r.name != b.name {
		return errRadio
	}
	dev, err := net.InterfaceByIndex(b.index)
	if err != nil || dev.Name != b.name || dev.Flags&net.FlagUp == 0 || dev.HardwareAddr.String() != b.mac {
		return errRadio
	}
	return b.owner.live()
}
