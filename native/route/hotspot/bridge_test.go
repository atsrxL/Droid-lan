package hotspot

import (
	"encoding/binary"
	"encoding/json"
	"net"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/vishvananda/netlink/nl"
	"golang.org/x/sys/unix"
)

// Only linked into test binaries. Never simulate an authorized AP in the APK.
func labOnly(t *testing.T) {
	if os.Getenv("DROIDLAN_LAB") != "isolated" {
		t.Skip("tests/hotspot.sh only")
	}
	a, _ := os.Readlink("/proc/self/ns/net")
	if a == "" || os.Getenv("HOST_NS") == "" || a == os.Getenv("HOST_NS") || os.Geteuid() != 0 {
		t.Fatal("not isolated")
	}
}
func labDump() string {
	d := strings.Replace(cleanDump, "wlan5", "softap", 1)
	if os.Getenv("DROIDLAN_OWNED") == "1" {
		d = strings.NewReplacer("false", "true", "[rmnet_data0]", "null", "Offload disabled", "Offload HALs not started").Replace(d)
		if !exists("local-only") {
			d = strings.Replace(d, "TetheredState", "LocalHotspotState", 1)
		}
		if exists("offload") {
			d = strings.Replace(d, "HALs not started", "HALs started", 1)
		}
		return d
	}
	if exists("offload") {
		d = strings.ReplaceAll(d, "false", "true")
	}
	if exists("local-only") {
		d = strings.Replace(d, "TetheredState", "LocalHotspotState", 1)
	}
	return d
}
func TestPreflightLab(t *testing.T) {
	labOnly(t)
	iface, err := net.InterfaceByName("softap")
	if err != nil {
		t.Fatal(err)
	}
	r := radio{index: iface.Index, name: iface.Name}
	var current int
	if os.Getenv("LIVE_CHECK") != "" {
		raw, err := os.ReadFile("hotspot-guard")
		if err != nil {
			t.Fatal(err)
		}
		var g guard
		if err = json.Unmarshal(raw, &g); err != nil {
			t.Fatal(err)
		}
		current = g.Token
		if _, err = checkPort(r, current+1); err == nil {
			t.Fatal("accepted wrong token")
		}
		if _, err = checkPort(r, 0); err == nil {
			t.Fatal("new admission accepted in-use hooks")
		}
	}
	_, hooks := checkPort(r, current)
	d := labDump()
	info := inspect(d, evidence(d, "1", "null"), r, nil, hooks)
	if os.Getenv("DROIDLAN_OWNED") == "1" {
		info = evidence(d, "null", "null")
		info.Bytes = localChanges(d, d)
		info.Status = "blocked"
		if hooks == nil && localStateOK(d, r.name, info) == nil {
			info.Status = "candidate"
		}
	}
	if info.Status != os.Getenv("EXPECTED") {
		t.Fatal(info)
	}
}
func TestRadioLab(t *testing.T) {
	labOnly(t)
	phone, _ := net.ParseMAC("02:77:01:00:00:01")
	var binding *localBinding
	if os.Getenv("DROIDLAN_OWNED") == "1" {
		id := os.Getenv("LAB_OWNER")
		owner, _, err := readOwner(strings.NewReader(id), false)
		if err != nil || owner.live() != nil {
			t.Fatal("invalid fixture owner", err)
		}
		dev, err := net.InterfaceByName("softap")
		if err != nil {
			t.Fatal(err)
		}
		binding = &localBinding{owner, dev.Index, dev.Name, dev.HardwareAddr.String()}
	}
	err := superviseBound(phone, 1360, func() (radio, error) {
		iface, e := net.InterfaceByName("softap")
		if e != nil || !exists("ap-up") {
			return radio{}, noAP
		}
		r := radio{iface.Index, iface.Name, []string{"02:77:02:00:00:01", "02:77:02:00:00:02"}}
		d := labDump()
		if binding != nil {
			info := evidence(d, "null", "null")
			info.Bytes = localChanges(d, d)
			return r, localTetherOK(d, r.name, "rmnet_data0", info)
		}
		return r, tetherOK(d, r.name, "rmnet_data0", evidence(d, "1", ""))
	}, binding)
	if err != nil {
		t.Fatal(err)
	}
}
func TestStationFlags(t *testing.T) {
	const auth = 1 << unix.NL80211_STA_FLAG_AUTHORIZED
	for _, test := range []struct {
		mask, set   uint32
		ok, missing bool
	}{{0, auth, false, true}, {auth, 0, false, false}, {auth, auth, true, false}} {
		var v [8]byte
		binary.NativeEndian.PutUint32(v[:], test.mask)
		binary.NativeEndian.PutUint32(v[4:], test.set)
		info := nl.NewRtAttr(unix.NL80211_STA_INFO_STA_FLAGS, v[:]).Serialize()
		ok, err := authorized(info)
		if ok != test.ok || (err != nil) != test.missing {
			t.Fatalf("flags %v: %t %v", test, ok, err)
		}
	}
	if _, err := authorized(nil); err == nil {
		t.Fatal("missing flags")
	}
}
func TestRecheckOnlyAuthorizedLease(t *testing.T) {
	p := switchPort{phone: "02:77:01:00:00:01", phoneIP: "192.168.125.50"}
	const mac = "02:77:02:00:00:01"
	p.stations([]string{mac})
	c := p.clients[mac]
	c.IP, c.expiry = "192.168.125.51", time.Now().Add(time.Minute)
	f := p.arpRequest(c)
	if len(f) != 60 || net.HardwareAddr(f[:6]).String() != mac || net.HardwareAddr(f[22:28]).String() != p.phone ||
		be.Uint16(f[12:]) != 0x806 || be.Uint16(f[20:]) != 1 || net.IP(f[28:32]).String() != p.phoneIP || net.IP(f[38:42]).String() != c.IP {
		t.Fatal("bad ARP request")
	}
	c.expiry = time.Now().Add(-time.Second)
	if p.arpRequest(c) != nil {
		t.Fatal("probed expired lease")
	}
	c.expiry = time.Now().Add(time.Minute)
	p.stations(nil)
	if p.arpRequest(c) != nil {
		t.Fatal("probed departed station")
	}
}

func TestAdmission(t *testing.T) {
	checkTether := func(d, ap, route, setting string) error { return tetherOK(d, ap, route, evidence(d, setting, "")) }
	d := cleanDump
	if err := checkTether(d, "wlan5", "rmnet_data0", "1"); err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{strings.Replace(d, "false", "true", 1), strings.Replace(d, "Offload disabled", "started\nlog: Offload disabled", 1), strings.Replace(d, "wlan5", "ap0", 1), d + d, strings.Replace(d, "rmnet_data0", "wlan1", 1), ""} {
		if checkTether(bad, "wlan5", "rmnet_data0", "1") == nil {
			t.Fatal("unexpected offload or role acceptance")
		}
	}
	if checkTether(d, "wlan5", "rmnet_data0", "0") == nil || checkTether(d, "wlan5", "wlan5", "1") == nil {
		t.Fatal("unsafe uplink")
	}
	p := switchPort{phone: "02:00:00:00:00:03", mtu: 1360}
	mac := "02:77:02:00:00:01"
	p.stations([]string{mac})
	b := make([]byte, 400)
	copy(b, []byte{255, 255, 255, 255, 255, 255, 2, 119, 2, 0, 0, 1})
	for _, kind := range []uint16{0x86dd, 0x8100, 0x88a8, 0x888e} {
		be.PutUint16(b[12:], kind)
		if _, ok := p.admit(b, true); ok {
			t.Fatal("unexpected control protocol")
		}
	}
	c := p.clients[mac]
	c.IP = "192.168.125.52"
	c.expiry = time.Now().Add(time.Minute)
	be.PutUint16(b[12:], 0x800)
	b[14] = 0x45
	b[23] = 17
	be.PutUint16(b[16:], 386)
	copy(b[26:], []byte{192, 168, 125, 52})
	be.PutUint16(b[34:], 67)
	be.PutUint16(b[36:], 68)
	be.PutUint16(b[38:], 366)
	if _, ok := p.admit(b, true); ok {
		t.Fatal("rogue DHCP")
	}
	be.PutUint16(b[34:], 53)
	be.PutUint16(b[36:], 53)
	if _, ok := p.admit(b, true); !ok {
		t.Fatal("IPv4 from known lease")
	}
	b[26] = 10
	if _, ok := p.admit(b, true); ok {
		t.Fatal("spoofed source")
	}
}
