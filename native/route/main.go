package main

import (
	"errors"
	"fmt"
	"os"

	"net.droidlan/route/hotspot"
)

func run() error {
	if len(os.Args) == 3 && os.Args[1] == "--claim-session" {
		return claimSession(os.Args[2])
	}
	if len(os.Args) == 2 && os.Args[1] == "--drain-session" {
		return drainHelpers()
	}
	if len(os.Args) == 2 && os.Args[1] == "--local-clients" {
		return hotspot.LocalClients()
	}
	if len(os.Args) == 2 && os.Args[1] == "--hotspot-check" {
		return hotspot.Diagnose()
	}
	if len(os.Args) == 2 && os.Args[1] == "--hotspot-check-local" {
		return hotspot.DiagnoseLocal()
	}
	if len(os.Args) == 4 && os.Args[1] == "--hotspot" {
		return hotspot.Run(os.Args[2], os.Args[3])
	}
	if len(os.Args) == 4 && os.Args[1] == "--hotspot-local" {
		return hotspot.RunLocal(os.Args[2], os.Args[3])
	}
	if len(os.Args) == 2 && os.Args[1] == "--hotspot-clean" {
		return hotspot.Cleanup()
	}
	if len(os.Args) == 2 && (os.Args[1] == "--dns6" || os.Args[1] == "--dns4" || os.Args[1] == "--redirect") {
		return dnsRelay(os.Args[1])
	}
	if len(os.Args) >= 4 && os.Args[1] == "--scope" {
		return dnsRelay("--scope", os.Args[2:]...)
	}
	return errors.New("未知操作")
}

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
