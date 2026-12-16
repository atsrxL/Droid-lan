package hotspot

import (
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"regexp"
	"strings"

	"github.com/vishvananda/netlink"
	"github.com/vishvananda/netlink/nl"
	"golang.org/x/sys/unix"
)

type radio struct {
	index    int
	name     string
	stations []string
}
type discover func() (radio, error)

var noAP = errors.New("等待开启单频 Wi-Fi 热点")
var tetherLine = regexp.MustCompile("(?m)^\\s*([a-zA-Z0-9_.-]+) - TetheredState - lastError = 0\\s*$")
var cell = regexp.MustCompile("^(rmnet|ccmni|pdp|wwan|v4-rmnet)[0-9a-zA-Z_.-]*$")
var current = regexp.MustCompile("(?m)^\\s*Current upstream interface\\(s\\): \\[([^\\]]+)\\]\\s*$")

func tetherOK(dump, ap, route string, d diagnosis) error {
	if reason := d.blocker(); reason != "" {
		return errors.New(reason)
	}
	lines := tetherLine.FindAllStringSubmatch(dump, -1)
	if len(lines) != 1 || lines[0][1] != ap {
		return errors.New("未确认唯一的系统热点接口")
	}
	if d.Uplink != "蜂窝接口" {
		return errors.New("未确认独立的蜂窝共享上行")
	}
	match := current.FindStringSubmatch(dump)
	if !cell.MatchString(route) || route == ap || len(match) != 2 {
		return errors.New("仅支持蜂窝上行，请关闭 Wi-Fi 上行")
	}
	found := false
	for _, v := range strings.Split(match[1], ",") {
		v = strings.TrimSpace(v)
		if !cell.MatchString(v) || v == ap {
			return errors.New("热点上行不是独立蜂窝接口")
		}
		found = found || v == route
	}
	if !found {
		return errors.New("隧道与热点的蜂窝出口不一致")
	}
	return nil
}

// Enumerate live interfaces using nl80211, not a guessed wlan0 or a historical
// hostapd log. Station authorization is checked again on every inventory.
func wireless(family uint16, cmd uint8, index int) ([]map[uint16][]byte, error) {
	req := nl.NewNetlinkRequest(int(family), unix.NLM_F_DUMP)
	req.AddData(&nl.Genlmsg{Command: cmd, Version: 1})
	if index != 0 {
		req.AddData(nl.NewRtAttr(unix.NL80211_ATTR_IFINDEX, nl.Uint32Attr(uint32(index))))
	}
	msgs, err := req.Execute(unix.NETLINK_GENERIC, 0)
	if err != nil {
		return nil, err
	}
	var rows []map[uint16][]byte
	for _, msg := range msgs {
		if len(msg) < 4 {
			return nil, errors.New("nl80211 短应答")
		}
		attrs, err := nl.ParseRouteAttr(msg[4:])
		if err != nil {
			return nil, err
		}
		row := make(map[uint16][]byte)
		for _, a := range attrs {
			row[a.Attr.Type&0x3fff] = a.Value
		}
		rows = append(rows, row)
	}
	return rows, nil
}
func u32(b []byte) uint32 {
	if len(b) < 4 {
		return 0
	}
	return binary.NativeEndian.Uint32(b)
}

// GET_STATION replies carry a nested STA_INFO, not the input-only
// SET_STATION flag attribute. Lack of a valid mask is not authorization.
func authorized(info []byte) (bool, error) {
	attrs, err := nl.ParseRouteAttr(info)
	if err == nil {
		for _, a := range attrs {
			if a.Attr.Type&0x3fff != unix.NL80211_STA_INFO_STA_FLAGS {
				continue
			}
			const auth = 1 << unix.NL80211_STA_FLAG_AUTHORIZED
			if len(a.Value) != 8 || u32(a.Value)&auth == 0 {
				break
			}
			return u32(a.Value[4:])&auth != 0, nil
		}
	}
	return false, errors.New("驱动未确认终端授权状态")
}
func wirelessRole() (radio, error) {
	var r radio
	f, err := netlink.GenlFamilyGet("nl80211")
	if err != nil {
		return r, errors.New("内核未提供 nl80211，无法核实热点角色")
	}
	interfaces, err := wireless(f.ID, unix.NL80211_CMD_GET_INTERFACE, 0)
	if err != nil {
		return r, errors.New("无法读取无线接口角色")
	}
	var conflict error
	for _, row := range interfaces {
		k := u32(row[unix.NL80211_ATTR_IFTYPE])
		index := int(u32(row[unix.NL80211_ATTR_IFINDEX]))
		if k == unix.NL80211_IFTYPE_STATION || k == unix.NL80211_IFTYPE_P2P_CLIENT {
			iface, err := net.InterfaceByIndex(index)
			if err != nil || iface.Flags&net.FlagUp != 0 {
				conflict = errors.New("检测到 Wi-Fi 客户端接口，请仅用蜂窝网络")
			}
		}
		if k == unix.NL80211_IFTYPE_AP_VLAN || k == unix.NL80211_IFTYPE_P2P_GO || k == unix.NL80211_IFTYPE_WDS || k == unix.NL80211_IFTYPE_MESH_POINT {
			conflict = errors.New("不支持组合无线角色，请使用单频热点")
		}
		if k != unix.NL80211_IFTYPE_AP {
			continue
		}
		if index <= 0 || r.index != 0 {
			return r, errors.New("多 AP 或角色不明确，请使用单频热点")
		}
		r.index = index
		r.name = strings.TrimRight(string(row[unix.NL80211_ATTR_IFNAME]), "\x00")
	}
	if r.index == 0 {
		return r, noAP
	}
	if conflict != nil {
		return r, conflict
	}
	return r, nil
}
func androidRadio(endpoint string) (radio, error) {
	r, err := wirelessRole()
	if err != nil {
		return r, err
	}
	dump, d := tetherSnapshot(false)
	via, err := endpointRoute(endpoint)
	if err != nil {
		return r, err
	}
	if err = tetherOK(dump, r.name, via, d); err != nil {
		return r, err
	}
	err = stations(&r)
	return r, err
}
func endpointRoute(endpoint string) (string, error) {
	routes, err := netlink.RouteGet(net.ParseIP(endpoint))
	if err != nil || len(routes) != 1 {
		return "", errors.New("无法核实 WireGuard 实际出口")
	}
	via, err := net.InterfaceByIndex(routes[0].LinkIndex)
	if err != nil {
		return "", errors.New("无法识别蜂窝上行")
	}
	return via.Name, nil
}
func stations(r *radio) error {
	f, err := netlink.GenlFamilyGet("nl80211")
	if err != nil {
		return errors.New("无法核实热点终端")
	}
	stations, err := wireless(f.ID, unix.NL80211_CMD_GET_STATION, r.index)
	if err != nil {
		return errors.New("驱动未提供热点关联终端列表")
	}
	for _, row := range stations {
		mac := row[unix.NL80211_ATTR_MAC]
		ok, err := authorized(row[unix.NL80211_ATTR_STA_INFO])
		if err != nil {
			return err
		}
		if len(mac) != 6 || mac[0]&1 != 0 || int(u32(row[unix.NL80211_ATTR_IFINDEX])) != r.index {
			return fmt.Errorf("驱动未确认终端授权状态")
		}
		if ok {
			r.stations = append(r.stations, net.HardwareAddr(mac).String())
		}
	}
	return nil
}
