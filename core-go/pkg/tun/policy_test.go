package tun

import (
	"avtoshield-core/pkg/protocol"
	"testing"
)

func TestDNSPolicy(t *testing.T) {
	for _, c := range []struct {
		split, wl     bool
		key, domain   string
		remote, local bool
	}{
		{true, false, "a", "ya.ru", false, true},
		{false, false, "a", "ya.ru", true, false},
		{false, false, "", "example.org", false, true},
		{true, true, "", "example.org", false, false},
		{true, true, "a", "example.org", true, false},
	} {
		cfg := Config{SplitDNS: c.split, NetworkMode: protocol.ModeNormal}
		if c.wl {
			cfg.NetworkMode = protocol.ModeWhitelist
		}
		r, l := dnsPolicy(cfg, c.key, c.domain)
		if r != c.remote || l != c.local {
			t.Errorf("%+v => %v %v", c, r, l)
		}
	}
}

func TestGuestFailoverDoesNotChangeOtherPeer(t *testing.T) {
	a := &Stack{cfg: Config{GuestKeys: []string{"A", "B"}}, defaultVpn: "A"}
	b := &Stack{cfg: Config{GuestKeys: []string{"A", "B"}}, defaultVpn: "A"}
	for range 3 {
		a.emit(protocol.TelemetryEvent{Route: "VPN:A", Outcome: "timeout"})
	}
	if a.defaultVpn != "B" || b.defaultVpn != "A" {
		t.Fatal("cross-peer state")
	}
	if remote, local := dnsPolicy(a.cfg, "", "example.org"); remote || local {
		t.Fatal("unexpected DNS fallback")
	}
}
