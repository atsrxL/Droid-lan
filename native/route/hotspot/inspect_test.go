package hotspot

import (
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

// Synthetic dumps with the AOSP field names. Only the explicitly recorded
// toggle values and inactive HAL in TestX70 are from the phone observation.
const emptyMaps = `
 BPF stats:
   <empty>
 Forwarding rules:
   IPv6 Forwarding rules by downstream interface:
     No downstream IPv6 rules
   IPv6 Upstream: iif(iface) [inDstMac] [sourcePrefix] -> oif(iface)
     No IPv6 upstream rules
   IPv6 Downstream: iif(iface) [inDstMac] neigh6 -> oif(iface)
     No IPv6 downstream rules
   IPv4 Upstream: proto [inDstMac] iif(iface) src -> nat -> dst
     No rules
   IPv4 Downstream: proto [inDstMac] iif(iface) src -> nat -> dst
     No rules
 Device map:
   <empty>
`
const cleanDump = `Configuration:
 enableBpfOffload: false
Tether state:
 wlan5 - TetheredState - lastError = 0
 Current upstream interface(s): [rmnet_data0]
Hardware offload:
 Offload disabled
BPF offload:
 mIsBpfEnabled: false
 Polling not started
` + emptyMaps

func TestX70(t *testing.T) {
	off := "enableBpfOffload: true\nHardware offload:\n Offload HALs not started\nBPF offload:\n mIsBpfEnabled: true\n"
	d := inspect(off, evidence(off, "", ""), radio{}, noAP, nil)
	if d.Status != "blocked" || d.Config != enabled || d.Coordinator != enabled || d.Hardware != unknown || d.HAL != "当前未启动" || d.Rules != unknown || d.Radio != "当前没有 SoftAP" {
		t.Fatal(d)
	}
	// Even a full report of empty maps plus a disabled HAL does not
	// neutralize an enabled coordinator or a configured future re-attach.
	for _, key := range []string{"enableBpfOffload", "mIsBpfEnabled"} {
		on := strings.Replace(cleanDump, key+": false", key+": true", 1)
		d = evidence(on, "1", "false")
		if d.blocker() == "" || tetherOK(on, "wlan5", "rmnet_data0", d) == nil {
			t.Fatal(key, d)
		}
	}
}

func TestHotspotDiagnostic(t *testing.T) {
	ap := radio{index: 19, name: "wlan5"}
	check := func(s string) diagnosis { return inspect(s, evidence(s, "1", "null"), ap, nil, nil) }
	if d := check(cleanDump); d.Status != "candidate" || d.Rules != noRules || d.Override != "未设置" {
		t.Fatal(d)
	}
	idle := strings.Replace(cleanDump, "wlan5 - TetheredState - lastError = 0", "", 1)
	idle = strings.Replace(idle, "[rmnet_data0]", "null", 1)
	if d := inspect(idle, evidence(idle, "1", ""), radio{}, noAP, nil); d.Status != "waiting" || d.Uplink != "当前无共享上行" {
		t.Fatal(d)
	}
	idleEmpty := strings.Replace(idle, "Current upstream interface(s): null", "Upstream wanted: false\n Current upstream interface(s): []", 1)
	if d := inspect(idleEmpty, evidence(idleEmpty, "1", ""), radio{}, noAP, nil); d.Status != "waiting" || d.Uplink != "当前无共享上行" {
		t.Fatal(d)
	}
	for _, bad := range []string{
		strings.Replace(cleanDump, "TetheredState", "LocalHotspotState", 1),
		strings.Replace(cleanDump, "[rmnet_data0]", "[]", 1),
		cleanDump + " Current upstream interface(s): null\n",
		strings.Replace(cleanDump, "Offload disabled", "Offload HALs not started", 1),
		strings.Replace(cleanDump, "Offload disabled", "Offload HALs started", 1),
		strings.Replace(cleanDump, "Offload disabled", "Offload disabled\n Offload HALs started", 1),
		strings.Replace(cleanDump, "No rules", "Error dumping IPv4 map", 1),
		strings.Replace(cleanDump, "mIsBpfEnabled: false", "", 1),
		strings.Replace(cleanDump, "enableBpfOffload: false", "", 1),
		strings.Replace(cleanDump, "No rules", "TCP [redacted] 8(wlan5) 192.168.43.10:6553 -> 9(cell)", 1),
		strings.Replace(cleanDump, "No IPv6 upstream rules", "8(wlan5) [...] -> 9(cell)", 1),
		strings.Replace(cleanDump, "rmnet_data0", "wlan5", 1),
		cleanDump + cleanDump, "", "Permission denied", "Log:\n" + cleanDump,
	} {
		d := check(bad)
		if d.Status != "blocked" || tetherOK(bad, "wlan5", "rmnet_data0", evidence(bad, "1", "")) == nil {
			t.Fatal("unexpected acceptance", d)
		}
		raw, _ := json.Marshal(d)
		if strings.Contains(string(raw), "192.168.43") || strings.Contains(string(raw), "wlan5") {
			t.Fatal("sensitive dump exposed")
		}
	}
	if d := check(cleanDump + "Log:\n mIsBpfEnabled: true\n"); d.Status != "candidate" {
		t.Fatal("historical log entry", d)
	}
	d := evidence(cleanDump, "1", "")
	if inspect(cleanDump, d, ap, nil, errors.New("TCX unavailable")).Status != "blocked" {
		t.Fatal("hook check bypassed")
	}
	if inspect(cleanDump, d, ap, errors.New("no station flags"), nil).Status != "blocked" {
		t.Fatal("station check bypassed")
	}
	if evidence(cleanDump, "1", "true").blocker() == "" {
		t.Fatal("conflicting override")
	}
}

func TestCounterEvidence(t *testing.T) {
	row := "ifindex: 25: rxPackets: 2, rxBytes: 320, rxErrors: 0, txPackets: 1, txBytes: 60, txErrors: 0"
	dump := strings.Replace(emptyMaps, "<empty>", row, 1)
	if changes(dump, strings.Replace(dump, "320", "490", 1)) != growing {
		t.Fatal("missing RX evidence")
	}
	if changes(dump, strings.Replace(dump, "60,", "61,", 1)) != growing {
		t.Fatal("missing TX evidence")
	}
	for _, bad := range []string{"", emptyMaps, strings.Replace(dump, "320", "0", 1), strings.Replace(dump, "25:", "70:", 1), strings.Replace(dump, "rxBytes", "bad", 1)} {
		if changes(dump, bad) != unknown {
			t.Fatal("indeterminate sample")
		}
	}
	if changes(dump, dump) == growing || changes(emptyMaps, emptyMaps) == growing {
		t.Fatal("invented traffic")
	}
	d := evidence(cleanDump, "1", "")
	d.Bytes = growing
	if d.blocker() == "" {
		t.Fatal("counter evidence ignored")
	}
}
