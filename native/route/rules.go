package main

import (
	"bytes"
	"fmt"
	"io"
	"net/netip"
	"strings"
	"unicode/utf8"
)

// All three entry points (bundle, download and tunnel startup) use this parser.
func readRules(mode string, src io.Reader) ([]netip.Prefix, domainRules, error) {
	const limit = 2 << 20
	data, err := io.ReadAll(io.LimitReader(src, limit+1))
	if err != nil || len(data) > limit || !utf8.Valid(data) || bytes.IndexByte(data, 0) >= 0 {
		return nil, domainRules{}, fmt.Errorf("读取分流规则失败")
	}
	switch mode {
	case "white":
		cn, err := parseChina(string(data))
		if err != nil || len(cn) < 1000 || len(cn) > 30000 {
			return nil, domainRules{}, fmt.Errorf("chnroutes2 无效或不完整")
		}
		return cn, domainRules{}, nil
	case "black":
		domains, err := parseDomains(string(data))
		if err != nil || len(domains.blocked) < 1000 || len(domains.blocked) > 50000 {
			return nil, domainRules{}, fmt.Errorf("GFWList 无效或不完整")
		}
		return nil, domains, nil
	default:
		return nil, domainRules{}, fmt.Errorf("未知规则类型")
	}
}

type domainRules struct {
	blocked, direct map[string]bool
	ips             []netip.Addr
	ignored         int
}

func (rules *domainRules) match(name string) bool {
	name = strings.ToLower(strings.TrimSuffix(name, "."))
	hit := false
	for name != "" {
		if rules.direct[name] {
			return false
		}
		if rules.blocked[name] {
			hit = true
		}
		i := strings.IndexByte(name, '.')
		if i < 0 {
			break
		}
		name = name[i+1:]
	}
	return hit
}

// GFWList is an AutoProxy list. DNS can classify a hostname but never a URL path.
// Keep anchored hostnames and domain suffixes, and prefer all domain exceptions.
func parseDomains(data string) (domainRules, error) {
	r := domainRules{blocked: map[string]bool{}, direct: map[string]bool{}}
	if !strings.HasPrefix(data, "[AutoProxy ") {
		return r, fmt.Errorf("GFWList 文件头无效")
	}
	for _, line := range strings.Split(data, "\n") {
		s := strings.ToLower(strings.TrimSpace(line))
		if s == "" || s[0] == '!' || s[0] == '[' {
			continue
		}
		allow := strings.HasPrefix(s, "@@")
		s = strings.TrimPrefix(s, "@@")
		s = strings.TrimLeft(s, "|")
		s = strings.TrimPrefix(strings.TrimPrefix(s, "http://"), "https://")
		s = strings.TrimPrefix(strings.TrimPrefix(s, "*."), ".")
		s = strings.TrimRight(s, "^|/")
		if a, e := netip.ParseAddr(s); e == nil {
			if !allow && a.Is4() {
				r.ips = append(r.ips, a)
			}
			continue
		}
		if !hostname(s) {
			r.ignored++
			continue
		}
		if allow {
			r.direct[s] = true
		} else {
			r.blocked[s] = true
		}
	}
	return r, nil
}
func hostname(s string) bool {
	if len(s) > 253 || !strings.Contains(s, ".") {
		return false
	}
	for _, label := range strings.Split(s, ".") {
		if len(label) < 1 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, ch := range label {
			if !(ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-') {
				return false
			}
		}
	}
	return true
}

func parseChina(data string) ([]netip.Prefix, error) {
	var out []netip.Prefix
	seen := map[netip.Prefix]bool{}
	for _, line := range strings.Split(data, "\n") {
		s := strings.TrimSpace(line)
		if s == "" || s[0] == '#' {
			continue
		}
		p, err := netip.ParsePrefix(s)
		if err != nil || !p.Addr().Is4() || p != p.Masked() || p.Bits() < 6 || !public(p.Addr()) {
			return nil, fmt.Errorf("chnroutes2 包含无效网段")
		}
		if !seen[p] {
			seen[p] = true
			out = append(out, p)
		}
	}
	return out, nil
}

var private = prefixes("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
var special = prefixes("0.0.0.0/8", "127.0.0.0/8", "100.64.0.0/10", "169.254.0.0/16", "224.0.0.0/4", "240.0.0.0/4")

func prefixes(values ...string) []netip.Prefix {
	var out []netip.Prefix
	for _, s := range values {
		out = append(out, netip.MustParsePrefix(s))
	}
	return out
}
func public(a netip.Addr) bool {
	if !a.Is4() || a.IsPrivate() {
		return false
	}
	for _, p := range special {
		if p.Contains(a) {
			return false
		}
	}
	return true
}
