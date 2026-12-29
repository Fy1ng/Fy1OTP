//go:build !windows

package desktop

import (
	"errors"
	"net"
)

type FirewallStatus string

const (
	FirewallNotNeeded       FirewallStatus = "not_needed"
	FirewallOK              FirewallStatus = "ok"
	FirewallMissing         FirewallStatus = "missing"
	FirewallBlockedByPolicy FirewallStatus = "blocked_by_policy"
	FirewallDeclined        FirewallStatus = "declined"
)

func InspectFirewallStatus(_ int) FirewallStatus {
	return FirewallNotNeeded
}

func ApplyManagedFirewallRulesInElevatedProcess(_ int) error {
	return nil
}

func RequestFirewallRulesElevation(_ int) (FirewallStatus, error) {
	return FirewallNotNeeded, errors.New("automatic firewall rule registration is only applicable on Windows")
}

func probeExclusiveTCP(network, addr string) error {
	ln, err := net.Listen(network, addr)
	if err != nil {
		return err
	}
	return ln.Close()
}
