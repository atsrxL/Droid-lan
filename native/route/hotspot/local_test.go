package hotspot

import (
	"encoding/binary"
	"net"
	"testing"

	"github.com/vishvananda/netlink"
	"github.com/vishvananda/netlink/nl"
	"golang.org/x/sys/unix"
)

func TestLocalInventoryRole(t *testing.T) {
	ap := radio{index: 42, name: "ap2"}
	row := "    ap2 - LocalHotspotState - lastError = 0\n"
	if !localRole(row, ap) {
		t.Fatal("local AP not matched")
	}
	for _, bad := range []string{"", row + row, row + cleanDump, "wlan1 - LocalHotspotState - lastError = 0\n", cleanDump} {
		if localRole(bad, ap) {
			t.Fatal("ambiguous role disclosed station list")
		}
	}
	if evidence(row, "1", "false").blocker() == "" {
		t.Fatal("local hotspot must not enable bridging")
	}
}
func TestLocalInventoryAssociation(t *testing.T) {
	ap := radio{index: 42, name: "ap2"}
	mac, _ := net.ParseMAC("02:77:00:11:22:33")
	var flags [8]byte
	binary.NativeEndian.PutUint32(flags[:], 1<<unix.NL80211_STA_FLAG_AUTHORIZED)
	copy(flags[4:], flags[:4])
	info := nl.NewRtAttr(unix.NL80211_STA_INFO_STA_FLAGS, flags[:]).Serialize()
	info = append(info, nl.NewRtAttr(unix.NL80211_STA_INFO_RX_BYTES64, nl.Uint64Attr(123)).Serialize()...)
	row := map[uint16][]byte{unix.NL80211_ATTR_MAC: mac, unix.NL80211_ATTR_IFINDEX: nl.Uint32Attr(42), unix.NL80211_ATTR_STA_INFO: info}
	n := netlink.Neigh{LinkIndex: 42, IP: net.ParseIP("192.168.44.3"), HardwareAddr: mac, State: netlink.NUD_REACHABLE}
	c, e := localStation(ap, row, []netlink.Neigh{n})
	if e != nil || c.IP != "192.168.44.3" || c.MAC != mac.String() || c.Up != 123 || c.Down != -1 {
		t.Fatal(c, e)
	}
	other := n
	other.IP = net.ParseIP("192.168.44.5")
	c, e = localStation(ap, row, []netlink.Neigh{n, other})
	if e != nil || c.IP != "" {
		t.Fatal("ambiguous address")
	}
	n.State = netlink.NUD_STALE
	c, e = localStation(ap, row, []netlink.Neigh{n})
	if e != nil || c.IP != "" {
		t.Fatal("stale address")
	}
	row[unix.NL80211_ATTR_IFINDEX] = nl.Uint32Attr(2)
	if _, e := localStation(ap, row, nil); e == nil {
		t.Fatal("wrong interface")
	}
	binary.NativeEndian.PutUint32(flags[4:], 0)
	row[unix.NL80211_ATTR_STA_INFO] = nl.NewRtAttr(unix.NL80211_STA_INFO_STA_FLAGS, flags[:]).Serialize()
	if c, e := localStation(ap, row, nil); c != nil || e != nil {
		t.Fatal("unauthorized client")
	}
}
