package main

import (
	"bufio"
	"compress/gzip"
	"embed"
	"fmt"
	"strconv"
	"strings"
)

// build.sh extracts suffixes from a pinned snapshot. No upstream from the
// source list is used, and lookups never need a preliminary DNS query.
//
//go:embed data
var domesticData embed.FS

type suffixes map[string]bool

func domesticNames() (suffixes, error) {
	file, err := domesticData.Open("data/domestic.gz")
	if err != nil {
		return nil, err
	}
	defer file.Close()
	z, err := gzip.NewReader(file)
	if err != nil {
		return nil, err
	}
	defer z.Close()
	out := make(suffixes, 110000)
	s := bufio.NewScanner(z)
	for s.Scan() {
		out[s.Text()] = true
	}
	if s.Err() != nil || len(out) < 90000 || !out["cn"] || !out["baidu.com"] {
		return nil, fmt.Errorf("国内域名表不完整")
	}
	return out, nil
}

func homeName(qname string) bool {
	name := strings.ToLower(strings.TrimSuffix(qname, "."))
	if !strings.Contains(name, ".") {
		return true
	}
	for _, zone := range []string{"lan", "local", "internal", "home", "home.arpa", "localhost", "10.in-addr.arpa", "168.192.in-addr.arpa", "d.f.ip6.arpa", "c.f.ip6.arpa"} {
		if name == zone || strings.HasSuffix(name, "."+zone) {
			return true
		}
	}
	if strings.HasSuffix(name, ".172.in-addr.arpa") {
		before := strings.TrimSuffix(name, ".172.in-addr.arpa")
		octet := before[strings.LastIndexByte(before, '.')+1:]
		n, err := strconv.Atoi(octet)
		return len(octet) == 2 && err == nil && n >= 16 && n <= 31
	}
	return false
}
func (list suffixes) contains(qname string) bool {
	name := strings.ToLower(strings.TrimSuffix(qname, "."))
	for {
		if list[name] {
			return true
		}
		i := strings.IndexByte(name, '.')
		if i < 0 {
			return false
		}
		name = name[i+1:]
	}
}
