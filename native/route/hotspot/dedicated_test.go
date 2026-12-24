package hotspot

import (
	"strings"
	"testing"
)

func dedicatedSample() string {
	return strings.NewReplacer(
		"wlan5 - TetheredState", "wlan0 - LocalHotspotState",
		"[rmnet_data0]", "null",
		"Offload disabled", "Offload HALs not started",
		": false", ": true",
	).Replace(cleanDump)
}

func TestDedicatedAdmission(t *testing.T) {
	dump := dedicatedSample()
	state := func(raw string) diagnosis {
		d := evidence(raw, "null", "null")
		d.Bytes = changes(raw, raw)
		return d
	}
	d := state(dump)
	if err := localTetherOK(dump, "wlan0", "rmnet_data2", d); err != nil {
		t.Fatal(err)
	}
	if d.blocker() == "" || tetherOK(dump, "wlan0", "rmnet_data2", d) == nil {
		t.Fatal("unowned hotspot admitted by shared path")
	}
	if err := localStateOK(dump, "wlan0", d); err != nil {
		t.Fatal("preflight must work before WireGuard", err)
	}
	emptySet := strings.Replace(dump, "Current upstream interface(s): null", "Upstream wanted: false\n Current upstream interface(s): []", 1)
	if err := localTetherOK(emptySet, "wlan0", "rmnet_data2", state(emptySet)); err != nil {
		t.Fatal("empty upstream InterfaceSet rejected", err)
	}
	if err := localStateOK(emptySet, "wlan0", state(emptySet)); err != nil {
		t.Fatal("preflight rejected empty upstream InterfaceSet", err)
	}
	if tetherOK(emptySet, "wlan0", "rmnet_data2", state(emptySet)) == nil {
		t.Fatal("shared path admitted empty upstream InterfaceSet")
	}
	for _, route := range []string{"", "wlan0", "wlan1", "dlwg0", "eth0"} {
		if localTetherOK(dump, "wlan0", route, d) == nil {
			t.Error("runtime accepted non-cellular endpoint route", route)
		}
	}
	if localTetherOK(dump, "wlan1", "rmnet_data2", d) == nil {
		t.Fatal("accepted wrong AP")
	}
	for _, raw := range []string{
		"", cleanDump, dump + dump, "Log:\n" + dump,
		dump + " wlan1 - LocalHotspotState - lastError = 1\n",
		dump + " usb0 - TetheredState - lastError = 0\n",
		dump + " usb0 - TetheredState - lastError = 2\n",
		dump + " Current upstream interface(s): null\n",
		dump + " Current upstream interface(s): []\n",
		dump + " Current upstream interface(s): [rmnet_data2]\n",
		strings.Replace(emptySet, "Upstream wanted: false", "Upstream wanted: true", 1),
		strings.Replace(emptySet, "Upstream wanted: false", "Upstream wanted: false\n Upstream wanted: true", 1),
		strings.Replace(dump, "Current upstream interface(s): null", "Upstream wanted: true\n Current upstream interface(s): null", 1),
		strings.Replace(dump, "lastError = 0", "lastError = 5", 1),
		strings.Replace(dump, "null", "null (stale)", 1),
		strings.Replace(dump, "null", "[] (stale)", 1),
		strings.Replace(dump, "null", "[ ]", 1),
		strings.Replace(dump, "null", "[rmnet_data2]", 1),
		strings.Replace(dump, "HALs not started", "HALs started", 1),
		strings.Replace(dump, "HALs not started", "disabled", 1),
		strings.Replace(dump, "mIsBpfEnabled: true", "mIsBpfEnabled: false", 1),
		strings.Replace(dump, "No IPv6 upstream rules", "8(wlan0) [...] -> 9(cell)", 1),
		strings.Replace(dump, "No rules", "Error dumping map", 1),
		strings.Replace(dump, "No rules", "", 1),
		strings.Replace(dump, "<empty>", "unknown", 1),
	} {
		if localTetherOK(raw, "wlan0", "rmnet_data2", state(raw)) == nil {
			t.Error("invalid local offload or role evidence accepted", raw)
		}
	}
	d.Hardware = unknown
	if localStateOK(dump, "wlan0", d) == nil {
		t.Fatal("unreadable hardware setting accepted")
	}
}

func TestDedicatedCounterGate(t *testing.T) {
	dump := dedicatedSample()
	row := "ifindex: 25: rxPackets: 2, rxBytes: 320, rxErrors: 0, txPackets: 1, txBytes: 60, txErrors: 0"
	first := strings.Replace(dump, "<empty>", row, 1)
	d := evidence(first, "0", "")
	if localStateOK(first, "wlan0", d) == nil {
		t.Fatal("missing second measurement accepted")
	}
	d.Bytes = changes(first, first)
	if err := localStateOK(first, "wlan0", d); err != nil {
		t.Fatal(err)
	}
	for _, raw := range []string{dump, strings.Replace(first, "320", "321", 1),
		strings.Replace(first, "rxPackets: 2", "rxPackets: 3", 1),
		strings.Replace(first, "txErrors: 0", "txErrors: 1", 1),
		strings.Replace(first, "320", "1", 1), strings.Replace(first, "25:", "27:", 1)} {
		d = evidence(raw, "0", "")
		d.Bytes = localChanges(first, raw)
		if localStateOK(raw, "wlan0", d) == nil {
			t.Error("changed or non-comparable counters accepted")
		}
	}
}

func TestGuardDropDelta(t *testing.T) {
	old := dropCounts{81, 107}
	tx := dropCounts{82, 107}
	rx := dropCounts{82, 108}
	if old.advanced(0, old) || old.advanced(1, old) || tx.advanced(1, old) || rx.advanced(0, tx) {
		t.Fatal("stale or opposite-direction counters accepted")
	}
	if !tx.advanced(0, old) || !rx.advanced(1, tx) {
		t.Fatal("fresh drop evidence rejected")
	}
	for _, reset := range []dropCounts{{1, 109}, {83, 0}} {
		if reset.advanced(0, rx) || reset.advanced(1, rx) {
			t.Fatal("counter reset accepted")
		}
	}
}

func TestDedicatedBindingRejectsReplacement(t *testing.T) {
	bound := localBinding{index: 17, name: "wlan0", mac: "02:77:00:11:22:33"}
	for _, other := range []radio{{}, {index: 18, name: "wlan0"}, {index: 17, name: "wlan1"}} {
		if err := bound.check(other); err != errRadio {
			t.Fatal("replacement interface accepted")
		}
	}
}
