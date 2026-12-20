package main

import (
	"context"
	"encoding/json"
	"fmt"
	"sync"
	"time"

	"avtoshield-core/pkg/dpi"
	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/probe"
	"avtoshield-core/pkg/protocol"
	"avtoshield-core/pkg/tun"
	_ "avtoshield-core/pkg/xray"
)

const CoreVersion = "1.0.0"

// Runtime owns the live ProxyEngine, DPI StrategyStore, and TUN Stack.
type Runtime struct {
	mu       sync.Mutex
	eng      engine.ProxyEngine
	tunStack *tun.Stack
	dpiStore *dpi.StrategyStore
	netID    string
}

func NewRuntime() *Runtime {
	return &Runtime{
		dpiStore: dpi.NewStrategyStore(),
		netID:    "default",
	}
}

func (rt *Runtime) Handle(rawCmd []byte) []byte {
	var cmd protocol.Command
	if err := json.Unmarshal(rawCmd, &cmd); err != nil {
		return marshalErr(fmt.Errorf("invalid command json: %w", err))
	}

	switch cmd.Cmd {
	case "version":
		return marshalOK(map[string]any{
			"version": CoreVersion,
			"engines": engine.RegisteredNames(),
		})

	case "start_engine":
		var p struct {
			Engine string `json:"engine"`
		}
		_ = json.Unmarshal(cmd.Payload, &p)
		if p.Engine == "" {
			p.Engine = "xray"
		}
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.eng != nil {
			_ = rt.eng.Stop()
		}
		eng, err := engine.Create(p.Engine)
		if err != nil {
			return marshalErr(err)
		}
		if err := eng.Start(); err != nil {
			return marshalErr(err)
		}
		rt.eng = eng
		return marshalOK(map[string]any{"engine": eng.Name()})

	case "stop_engine":
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.tunStack != nil {
			_ = rt.tunStack.Close()
			rt.tunStack = nil
		}
		if rt.eng != nil {
			_ = rt.eng.Stop()
			rt.eng = nil
		}
		return marshalOK(map[string]any{"stopped": true})

	case "upsert_server":
		var p struct {
			Key      string          `json:"key"`
			Outbound json.RawMessage `json:"outbound"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		eng := rt.eng
		rt.mu.Unlock()
		if eng == nil {
			return marshalErr(fmt.Errorf("engine not started"))
		}
		if err := eng.UpsertServer(p.Key, p.Outbound); err != nil {
			return marshalErr(err)
		}
		return marshalOK(map[string]any{"key": p.Key})

	case "remove_server":
		var p struct {
			Key string `json:"key"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		eng := rt.eng
		rt.mu.Unlock()
		if eng == nil {
			return marshalErr(fmt.Errorf("engine not started"))
		}
		if err := eng.RemoveServer(p.Key); err != nil {
			return marshalErr(err)
		}
		return marshalOK(map[string]any{"removed": p.Key})

	case "loaded_servers":
		rt.mu.Lock()
		eng := rt.eng
		rt.mu.Unlock()
		if eng == nil {
			return marshalOK([]string{})
		}
		return marshalOK(eng.LoadedServers())

	case "start_tun":
		var p struct {
			TunFD         int                  `json:"tunFd"`
			MTU           uint32               `json:"mtu"`
			LocalDNS      string               `json:"localDns"`
			RemoteDNS     string               `json:"remoteDns"`
			NetworkID     string               `json:"networkId"`
			Mode          protocol.NetworkMode `json:"mode"`
			DefaultVpnKey string               `json:"defaultVpnKey"`
			HasIPv6       bool                 `json:"hasIpv6"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.tunStack != nil {
			_ = rt.tunStack.Close()
			rt.tunStack = nil
		}
		if p.NetworkID != "" {
			rt.netID = p.NetworkID
		}
		st, err := tun.NewStack(tun.Config{
			TunFD:       p.TunFD,
			MTU:         p.MTU,
			LocalDNS:    p.LocalDNS,
			RemoteDNS:   p.RemoteDNS,
			NetworkID:   rt.netID,
			NetworkMode: p.Mode,
			HasIPv6:     p.HasIPv6,
		}, rt.eng, rt.dpiStore)
		if err != nil {
			return marshalErr(err)
		}
		if p.DefaultVpnKey != "" {
			has6 := p.HasIPv6
			st.UpdateConfig(p.Mode, rt.netID, p.LocalDNS, p.RemoteDNS, p.DefaultVpnKey, &has6)
		}
		rt.tunStack = st
		return marshalOK(map[string]any{"started": true})

	case "update_tun":
		var p struct {
			Mode          protocol.NetworkMode `json:"mode"`
			NetworkID     string               `json:"networkId"`
			LocalDNS      string               `json:"localDns"`
			RemoteDNS     string               `json:"remoteDns"`
			DefaultVpnKey string               `json:"defaultVpnKey"`
			HasIPv6       *bool                `json:"hasIpv6"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		if p.NetworkID != "" {
			rt.netID = p.NetworkID
		}
		st := rt.tunStack
		rt.mu.Unlock()
		if st != nil {
			st.UpdateConfig(p.Mode, p.NetworkID, p.LocalDNS, p.RemoteDNS, p.DefaultVpnKey, p.HasIPv6)
		}
		return marshalOK(map[string]any{"updated": true})

	case "stop_tun":
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.tunStack != nil {
			_ = rt.tunStack.Close()
			rt.tunStack = nil
		}
		return marshalOK(map[string]any{"stopped": true})

	case "probe_url":
		var req protocol.ProbeRequest
		if err := json.Unmarshal(cmd.Payload, &req); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		eng := rt.eng
		netID := rt.netID
		rt.mu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), time.Duration(req.TimeoutMs+2000)*time.Millisecond)
		defer cancel()
		res := probe.ProbeURL(ctx, eng, rt.dpiStore, netID, req)
		return marshalOK(res)

	case "autotune_dpi":
		var req protocol.AutoTuneRequest
		if err := json.Unmarshal(cmd.Payload, &req); err != nil {
			return marshalErr(err)
		}
		if req.NetworkID == "" {
			rt.mu.Lock()
			req.NetworkID = rt.netID
			rt.mu.Unlock()
		}
		ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
		defer cancel()
		res := dpi.AutoTuneDomain(ctx, rt.dpiStore, req)
		return marshalOK(res)

	case "set_dpi_strategy":
		var p struct {
			NetworkID string `json:"networkId"`
			Domain    string `json:"domain"`
			Strategy  string `json:"strategy"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.dpiStore.Set(p.NetworkID, p.Domain, p.Strategy)
		return marshalOK(map[string]any{"saved": true})

	case "get_dpi_strategies":
		return marshalOK(rt.dpiStore.Snapshot())

	case "list_dpi_presets":
		names := make([]string, 0, len(dpi.DefaultStrategies))
		for _, s := range dpi.DefaultStrategies {
			names = append(names, s.Name)
		}
		return marshalOK(names)

	default:
		return marshalErr(fmt.Errorf("unknown cmd: %s", cmd.Cmd))
	}
}

func marshalOK(v any) []byte {
	data, _ := json.Marshal(v)
	resp, _ := json.Marshal(protocol.Response{OK: true, Data: data})
	return resp
}

func marshalErr(err error) []byte {
	resp, _ := json.Marshal(protocol.Response{OK: false, Error: err.Error()})
	return resp
}
