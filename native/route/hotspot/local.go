package hotspot

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"net"
	"os"
	"regexp"

	"github.com/vishvananda/netlink"
	"github.com/vishvananda/netlink/nl"
	"golang.org/x/sys/unix"
)

// Read-only station snapshot for an app-owned local-only AP. Never enter the
// bridge supervisor, create a packet socket or infer a lease from old ARP data.
type localClient struct {
	MAC      string
	IP       string
	Up, Down int64
}

var localAP = regexp.MustCompile("(?m)^[ \\t]*([a-zA-Z0-9_.-]+) - LocalHotspotState - lastError = 0[ \\t]*$")

func localRole(dump string, r radio) bool {
	return r.index > 0 && r.name != "" && single(localAP, dump) == r.name &&
		len(localLine.FindAllStringIndex(dump, -1)) == 1 && !tetherLine.MatchString(dump)
}

func localStation(r radio, row map[uint16][]byte, neighbors []netlink.Neigh) (*localClient, error) {
	raw := row[unix.NL80211_ATTR_STA_INFO]
	yes, err := authorized(raw)
	if err != nil || !yes {
		return nil, err
	}
	mac := net.HardwareAddr(row[unix.NL80211_ATTR_MAC])
	if len(mac) != 6 || mac[0]&1 != 0 || int(u32(row[unix.NL80211_ATTR_IFINDEX])) != r.index {
		return nil, errors.New("无法核实热点终端归属")
	}
	c := &localClient{MAC: mac.String(), Up: -1, Down: -1}
	attrs, err := nl.ParseRouteAttr(raw)
	if err != nil {
		return nil, errors.New("无线统计格式未知")
	}
	for _, x := range attrs {
		if len(x.Value) != 8 {
			continue
		}
		switch x.Attr.Type & 0x3fff {
		case unix.NL80211_STA_INFO_RX_BYTES64:
			c.Up = int64(binary.NativeEndian.Uint64(x.Value))
		case unix.NL80211_STA_INFO_TX_BYTES64:
			c.Down = int64(binary.NativeEndian.Uint64(x.Value))
		}
	}
	for _, n := range neighbors {
		if n.LinkIndex == r.index && n.State == netlink.NUD_REACHABLE && n.IP.To4() != nil && n.HardwareAddr.String() == c.MAC {
			if c.IP != "" && c.IP != n.IP.String() {
				c.IP = ""
				break
			}
			c.IP = n.IP.String()
		}
	}
	return c, nil
}

func localInventory() ([]localClient, error) {
	r, err := wirelessRole()
	if err != nil {
		return nil, err
	}
	dump, _ := tetherSnapshot(false)
	if !localRole(dump, r) {
		return nil, errors.New("未能确认唯一的仅本地热点接口")
	}
	f, err := netlink.GenlFamilyGet("nl80211")
	if err != nil {
		return nil, errors.New("无法读取无线接口")
	}
	rows, err := wireless(f.ID, unix.NL80211_CMD_GET_STATION, r.index)
	if err != nil {
		return nil, errors.New("驱动未提供终端列表")
	}
	neighbors, err := netlink.NeighList(r.index, netlink.FAMILY_V4)
	if err != nil {
		neighbors = nil
	}
	clients := make([]localClient, 0, len(rows))
	for _, row := range rows {
		c, err := localStation(r, row, neighbors)
		if err != nil {
			return nil, err
		}
		if c != nil {
			clients = append(clients, *c)
		}
	}
	after, _ := tetherSnapshot(false)
	again, err := wirelessRole()
	if err != nil || again.index != r.index || again.name != r.name || !localRole(after, r) {
		return nil, errors.New("热点正在切换，请稍后刷新")
	}
	return clients, nil
}

func LocalClients() error {
	if os.Geteuid() != 0 {
		return errors.New("需要 Root 读取终端")
	}
	clients, err := localInventory()
	out := json.NewEncoder(os.Stdout)
	if err != nil {
		return out.Encode(map[string]string{"Error": err.Error()})
	}
	return out.Encode(map[string][]localClient{"Clients": clients})
}
