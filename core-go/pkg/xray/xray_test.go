package xray

import (
	"testing"

	"avtoshield-core/pkg/engine"
)

func TestXrayEngineLifecycleAndHotOutbounds(t *testing.T) {
	eng, err := engine.Create("xray")
	if err != nil {
		t.Fatalf("engine.Create(xray): %v", err)
	}
	if err := eng.Start(); err != nil {
		t.Fatalf("eng.Start: %v", err)
	}
	defer func() { _ = eng.Stop() }()

	// Valid VLESS Reality outbound config (synthetic test UUID/key).
	vlessCfg := []byte(`{
		"protocol": "vless",
		"settings": {
			"vnext": [{
				"address": "1.2.3.4",
				"port": 443,
				"users": [{
					"id": "11111111-1111-1111-1111-111111111111",
					"encryption": "none",
					"flow": "xtls-rprx-vision"
				}]
			}]
		},
		"streamSettings": {
			"network": "tcp",
			"security": "reality",
			"realitySettings": {
				"serverName": "www.microsoft.com",
				"fingerprint": "chrome",
				"publicKey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
				"shortId": "0123456789abcdef"
			}
		}
	}`)

	if err := eng.UpsertServer("srv1", vlessCfg); err != nil {
		t.Fatalf("UpsertServer valid vless failed: %v", err)
	}
	if !eng.HasServer("srv1") {
		t.Fatalf("expected HasServer(srv1) == true")
	}

	// Replace with updated outbound (hot reload).
	if err := eng.UpsertServer("srv1", vlessCfg); err != nil {
		t.Fatalf("UpsertServer replace failed: %v", err)
	}

	// Invalid outbound must be rejected cleanly without breaking existing servers.
	if err := eng.UpsertServer("bad", []byte(`{"protocol":"not-a-real-protocol"}`)); err == nil {
		t.Fatalf("expected error for invalid outbound")
	}
	if !eng.HasServer("srv1") {
		t.Fatalf("srv1 must remain loaded after rejected bad server")
	}

	if err := eng.RemoveServer("srv1"); err != nil {
		t.Fatalf("RemoveServer failed: %v", err)
	}
	if eng.HasServer("srv1") {
		t.Fatalf("expected HasServer(srv1) == false after removal")
	}
}
