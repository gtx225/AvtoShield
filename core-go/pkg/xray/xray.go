package xray

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"sync"

	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/protect"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/infra/conf/serial"
	_ "github.com/xtls/xray-core/main/distro/all"
	"github.com/xtls/xray-core/transport/internet"
)

func init() {
	engine.Register("xray", func() (engine.ProxyEngine, error) {
		return NewEngine(), nil
	})
}

var registerControllerOnce sync.Once

// Engine runs a single multi-outbound xray-core instance.
// Each app's connections are dispatched in-process using SetForcedOutboundTagToContext.
type Engine struct {
	mu       sync.RWMutex
	instance *core.Instance
	ohm      outbound.Manager
	servers  map[string]json.RawMessage
	running  bool
}

// NewEngine constructs an unstarted Xray multi-outbound engine.
func NewEngine() *Engine {
	return &Engine{
		servers: make(map[string]json.RawMessage),
	}
}

func (e *Engine) Name() string { return "xray" }

// Start boots the xray-core instance with freedom (direct) and blackhole (block) base outbounds.
func (e *Engine) Start() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.running {
		return nil
	}

	var regErr error
	registerControllerOnce.Do(func() {
		regErr = internet.RegisterDialerController(protect.DialerControl)
	})
	if regErr != nil {
		return fmt.Errorf("register dialer controller: %w", regErr)
	}

	baseCfg := []byte(`{
		"log": {"loglevel": "warning"},
		"outbounds": [
			{"tag": "direct", "protocol": "freedom", "settings": {"domainStrategy": "UseIPv4"}},
			{"tag": "block", "protocol": "blackhole"}
		]
	}`)

	pbCfg, err := serial.LoadJSONConfig(bytes.NewReader(baseCfg))
	if err != nil {
		return fmt.Errorf("load base xray config: %w", err)
	}
	inst, err := core.New(pbCfg)
	if err != nil {
		return fmt.Errorf("create xray instance: %w", err)
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return fmt.Errorf("start xray instance: %w", err)
	}

	feat := inst.GetFeature(outbound.ManagerType())
	if feat == nil {
		_ = inst.Close()
		return fmt.Errorf("xray outbound.Manager feature missing")
	}
	ohm, ok := feat.(outbound.Manager)
	if !ok {
		_ = inst.Close()
		return fmt.Errorf("unexpected outbound.Manager type")
	}

	e.instance = inst
	e.ohm = ohm
	e.running = true

	// Re-apply any pre-registered servers.
	for k, raw := range e.servers {
		if err := e.addOutboundLocked(k, raw); err != nil {
			// Skip broken server during bulk start; caller can inspect via HasServer.
			delete(e.servers, k)
		}
	}
	return nil
}

// Stop closes the xray-core instance and releases resources.
func (e *Engine) Stop() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.running || e.instance == nil {
		e.running = false
		return nil
	}
	err := e.instance.Close()
	e.instance = nil
	e.ohm = nil
	e.running = false
	return err
}

func tagFor(key string) string {
	return "srv_" + key
}

func (e *Engine) addOutboundLocked(key string, outboundJSON []byte) error {
	// Ensure outbound has our deterministic tag.
	var obj map[string]any
	if err := json.Unmarshal(outboundJSON, &obj); err != nil {
		return fmt.Errorf("invalid outbound json for %s: %w", key, err)
	}
	tag := tagFor(key)
	obj["tag"] = tag
	patched, err := json.Marshal(obj)
	if err != nil {
		return err
	}

	var detour conf.OutboundDetourConfig
	if err := json.Unmarshal(patched, &detour); err != nil {
		return fmt.Errorf("parse outbound %s: %w", key, err)
	}
	pb, err := detour.Build()
	if err != nil {
		return fmt.Errorf("build outbound %s: %w", key, err)
	}
	rawHandler, err := core.CreateObject(e.instance, pb)
	if err != nil {
		return fmt.Errorf("create handler %s: %w", key, err)
	}
	handler, ok := rawHandler.(outbound.Handler)
	if !ok {
		return fmt.Errorf("object %s is not outbound.Handler", key)
	}

	// Replace existing outbound cleanly if already loaded.
	if old := e.ohm.GetHandler(tag); old != nil {
		_ = e.ohm.RemoveHandler(context.Background(), tag)
	}
	if err := e.ohm.AddHandler(context.Background(), handler); err != nil {
		return fmt.Errorf("add handler %s: %w", key, err)
	}
	return nil
}

// UpsertServer validates and hot-loads a server outbound inside the running xray-core.
func (e *Engine) UpsertServer(key string, outboundJSON []byte) error {
	if key == "" {
		return fmt.Errorf("empty server key")
	}
	// Validate syntax before acquiring write lock.
	var detour conf.OutboundDetourConfig
	var obj map[string]any
	if err := json.Unmarshal(outboundJSON, &obj); err != nil {
		return fmt.Errorf("invalid outbound json: %w", err)
	}
	obj["tag"] = tagFor(key)
	patched, err := json.Marshal(obj)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(patched, &detour); err != nil {
		return fmt.Errorf("parse outbound: %w", err)
	}
	if _, err := detour.Build(); err != nil {
		return fmt.Errorf("build outbound: %w", err)
	}

	e.mu.Lock()
	defer e.mu.Unlock()
	if e.running && e.instance != nil && e.ohm != nil {
		if err := e.addOutboundLocked(key, outboundJSON); err != nil {
			return err
		}
	}
	cp := make([]byte, len(outboundJSON))
	copy(cp, outboundJSON)
	e.servers[key] = cp
	return nil
}

// RemoveServer unloads a server outbound from xray-core.
func (e *Engine) RemoveServer(key string) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	delete(e.servers, key)
	if e.running && e.ohm != nil {
		tag := tagFor(key)
		if e.ohm.GetHandler(tag) != nil {
			return e.ohm.RemoveHandler(context.Background(), tag)
		}
	}
	return nil
}

// HasServer checks if the outbound is loaded.
func (e *Engine) HasServer(key string) bool {
	e.mu.RLock()
	defer e.mu.RUnlock()
	_, ok := e.servers[key]
	if !ok {
		return false
	}
	if e.running && e.ohm != nil {
		return e.ohm.GetHandler(tagFor(key)) != nil
	}
	return true
}

// LoadedServers lists all currently registered server keys.
func (e *Engine) LoadedServers() []string {
	e.mu.RLock()
	defer e.mu.RUnlock()
	out := make([]string, 0, len(e.servers))
	for k := range e.servers {
		out = append(out, k)
	}
	return out
}

// Dial opens a TCP or UDP connection directly through the named server outbound.
// Passing serverKey == "direct" dispatches through xray's direct freedom outbound.
func (e *Engine) Dial(ctx context.Context, serverKey, network, addr string) (net.Conn, error) {
	e.mu.RLock()
	inst := e.instance
	running := e.running
	e.mu.RUnlock()
	if !running || inst == nil {
		return nil, fmt.Errorf("xray engine not running")
	}

	dest, err := xnet.ParseDestination(network + ":" + addr)
	if err != nil {
		return nil, fmt.Errorf("parse destination %s:%s: %w", network, addr, err)
	}
	if serverKey != "direct" && serverKey != "block" && !e.HasServer(serverKey) {
		return nil, fmt.Errorf("outbound unavailable")
	}
	tag := tagFor(serverKey)
	if serverKey == "direct" {
		tag = "direct"
	} else if serverKey == "block" {
		tag = "block"
	}
	dctx := session.SetForcedOutboundTagToContext(ctx, tag)
	return core.Dial(dctx, inst, dest)
}
