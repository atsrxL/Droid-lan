package hotspot

import (
	"strings"
	"testing"
)

func TestRootOwnerInput(t *testing.T) {
	for _, tc := range []struct {
		line      string
		preflight bool
		guard     int
	}{
		{"217:8806608\n", false, 0},
		{"0 217:8806608", true, 0},
		{"4096 217:8806608\n", true, 4096},
	} {
		owner, guard, err := readOwner(strings.NewReader(tc.line), tc.preflight)
		if err != nil || owner != (rootOwner{217, 8806608}) || guard != tc.guard {
			t.Fatal("valid reservation rejected", err)
		}
	}
	for _, line := range []string{
		"", "217", "0:1", "1:1", "217:0", "-1:20", "217:3:2", "217:4\n217:4",
		"217:4\n\n", "217:4 extra", "217:18446744073709551616", strings.Repeat("0", 65) + "217:1",
	} {
		if _, _, err := readOwner(strings.NewReader(line), false); err == nil {
			t.Error("accepted invalid owner", line)
		}
	}
	for _, line := range []string{"217:4", "-1 217:4", "0", "0 217:4\n2", "0\n217:4", "0  217:4"} {
		if _, _, err := readOwner(strings.NewReader(line), true); err == nil {
			t.Error("accepted invalid preflight", line)
		}
	}
}

func TestRootOwnerIdentity(t *testing.T) {
	o := rootOwner{217, 8806608}
	cmd := "droidlan-ap   \x00ignored"
	status := "Name:\tmain\nUid:\t0\t0\t0\t0\nGid:\t0\t0\t0\t0\n"
	stat := "217 (main) S " + strings.Repeat("0 ", 18) + "8806608 0 0"
	match := func(c, u, s string) bool { return o.matches([]byte(c), []byte(u), []byte(s)) }
	if !match(cmd, status, stat) || !match("droidlan-ap\x00", status, strings.Replace(stat, "main", "a ) b", 1)) {
		t.Fatal("valid RootAp identity rejected")
	}
	for _, wrong := range []string{"", "droidlan-ap2\x00", "other\x00droidlan-ap", "droidlan-ap extra\x00"} {
		if match(wrong, status, stat) {
			t.Error("wrong argv[0] accepted")
		}
	}
	for _, wrong := range []string{"", "Uid:\t0\t1000\t0\t0", "Uid:\t1000\t0\t0\t0", "Uid:\t0", status + status} {
		if match(cmd, wrong, stat) {
			t.Error("wrong UID accepted")
		}
	}
	for _, wrong := range []string{"", "217 (main) S", strings.Replace(stat, "217 ", "218 ", 1),
		strings.Replace(stat, "8806608", "8806609", 1), strings.Replace(stat, ") S", ") Z", 1)} {
		if match(cmd, status, wrong) {
			t.Error("wrong or exited process accepted")
		}
	}
}
