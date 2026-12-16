package hotspot

import (
	"regexp"
	"strconv"
	"strings"
)

// Match only the byte counters of the BPF stats map. Opaque row keys are
// compared in memory and discarded. Never return them to the app.
var statsRow = regexp.MustCompile(`^([^,]+): rxPackets: [0-9]+, rxBytes: ([0-9]+), rxErrors: [0-9]+, txPackets: [0-9]+, txBytes: ([0-9]+), txErrors: [0-9]+$`)

const (
	growing     = "共享字节计数增长（全系统）"
	emptyStats  = "两次采样均为空"
	stableStats = "采样期间未见增长"
)

func statsBody(dump string) string {
	_, body, ok := strings.Cut(dump, "BPF stats:")
	if !ok {
		return ""
	}
	body, _, ok = strings.Cut(body, "Forwarding rules:")
	if !ok {
		return ""
	}
	return strings.TrimSpace(body)
}

func byteCounts(dump string) map[string][2]uint64 {
	body := statsBody(dump)
	if body == "<empty>" {
		return map[string][2]uint64{}
	}
	rows := map[string][2]uint64{}
	for _, line := range strings.Split(body, "\n") {
		m := statsRow.FindStringSubmatch(strings.TrimSpace(line))
		if m == nil {
			return nil
		}
		if _, dup := rows[m[1]]; dup {
			return nil
		}
		rx, e1 := strconv.ParseUint(m[2], 10, 64)
		tx, e2 := strconv.ParseUint(m[3], 10, 64)
		if e1 != nil || e2 != nil {
			return nil
		}
		rows[m[1]] = [2]uint64{rx, tx}
	}
	return rows
}

// A dedicated AP also needs stable packet and error counts. Keep the
// ordinary tethering diagnostic limited to its original byte comparison.
func localChanges(first, second string) string {
	result := changes(first, second)
	if result == stableStats && statsBody(first) != statsBody(second) {
		return unknown
	}
	return result
}

func changes(first, second string) string {
	a, b := byteCounts(first), byteCounts(second)
	if a == nil || b == nil {
		return unknown
	}
	if len(a) == 0 && len(b) == 0 {
		return emptyStats
	}
	for k, old := range a {
		if next, ok := b[k]; ok && (next[0] > old[0] || next[1] > old[1]) {
			return growing
		}
	}
	if len(a) != len(b) {
		return unknown
	}
	for k, old := range a {
		if next, ok := b[k]; !ok || next != old {
			return unknown
		}
	}
	return stableStats
}
