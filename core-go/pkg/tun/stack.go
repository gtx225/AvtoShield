package tun

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"avtoshield-core/pkg/dpi"
	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
	"avtoshield-core/pkg/sniff"

	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/channel"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/gvisor/pkg/waiter"
)

// Config configures the TUN netstack router.
type Config struct {
	TunFD       int
	MTU         uint32
	LocalDNS    string // e.g. carrier/Wi-Fi DNS "192.168.1.1" or "77.88.8.8"
	RemoteDNS   string // e.g. "1.1.1.1:53" sent via active VPN/WL tunnel
	NetworkID   string
	NetworkMode protocol.NetworkMode
	HasIPv6     bool
	SplitDNS    bool
	DefaultKey  string
	GuestKeys   []string
}

// Stack wraps a gVisor netstack connected to the Android VpnService TUN fd.
type Stack struct {
	mu             sync.RWMutex
	cfg            Config
	tunFile        *os.File
	ipStack        *stack.Stack
	linkEP         *channel.Endpoint
	eng            engine.ProxyEngine
	dpiStore       *dpi.StrategyStore
	ctx            context.Context
	cancel         context.CancelFunc
	ipDomains      sync.Map // string(ip) -> string(domain)
	defaultVpn     string   // fallback VPN server key for foreign DNS during whitelist mode
	telemetryCh    chan protocol.TelemetryEvent
	wg             sync.WaitGroup
	sent, received atomic.Uint64
	guestFailures  int
}

// NewStack builds and starts a TUN gVisor netstack router bound to cfg.TunFD.
func NewStack(cfg Config, eng engine.ProxyEngine, dpiStore *dpi.StrategyStore) (*Stack, error) {
	if cfg.TunFD < 0 {
		return nil, fmt.Errorf("invalid tun fd: %d", cfg.TunFD)
	}
	if cfg.MTU == 0 {
		cfg.MTU = 1500
	}
	if cfg.LocalDNS == "" {
		cfg.LocalDNS = "77.88.8.8"
	}
	if cfg.RemoteDNS == "" {
		cfg.RemoteDNS = "1.1.1.1"
	}
	if cfg.NetworkMode == "" {
		cfg.NetworkMode = protocol.ModeNormal
	}

	dupFD, err := syscall.Dup(cfg.TunFD)
	if err != nil {
		return nil, fmt.Errorf("dup tun fd: %w", err)
	}
	if err := syscall.SetNonblock(dupFD, true); err != nil {
		_ = syscall.Close(dupFD)
		return nil, fmt.Errorf("set nonblock: %w", err)
	}
	tunFile := os.NewFile(uintptr(dupFD), "avtoshield-tun")

	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})

	linkEP := channel.New(512, cfg.MTU, "")
	if err := s.CreateNIC(1, linkEP); err != nil {
		_ = tunFile.Close()
		s.Close()
		return nil, fmt.Errorf("create NIC: %v", err)
	}
	_ = s.SetPromiscuousMode(1, true)
	_ = s.SetSpoofing(1, true)

	// Catch-all routes so gVisor accepts packets destined for any IP.
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: 1},
		{Destination: header.IPv6EmptySubnet, NIC: 1},
	})

	ctx, cancel := context.WithCancel(context.Background())
	st := &Stack{
		cfg: cfg, defaultVpn: cfg.DefaultKey,
		tunFile:     tunFile,
		ipStack:     s,
		linkEP:      linkEP,
		eng:         eng,
		dpiStore:    dpiStore,
		ctx:         ctx,
		cancel:      cancel,
		telemetryCh: make(chan protocol.TelemetryEvent, 512),
	}

	tcpFwd := tcp.NewForwarder(s, 0, 1024, st.handleTCP)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

	udpFwd := udp.NewForwarder(s, st.handleUDP)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

	st.wg.Add(3)
	go st.readLoop()
	go st.writeLoop()
	go st.telemetryLoop()
	return st, nil
}

// UpdateConfig dynamically updates mode, DNS servers, network ID, IPv6 capability, or default WL/remote-DNS VPN key.
func (st *Stack) UpdateConfig(mode protocol.NetworkMode, networkID, localDNS, remoteDNS, defaultVpnKey string, hasIPv6 *bool, split bool) {
	st.mu.Lock()
	if mode != "" {
		st.cfg.NetworkMode = mode
	}
	if networkID != "" {
		if st.cfg.NetworkID != networkID {
			st.ipDomains.Clear()
		}
		st.cfg.NetworkID = networkID
	}
	if localDNS != "" {
		st.cfg.LocalDNS = localDNS
	}
	if remoteDNS != "" {
		st.cfg.RemoteDNS = remoteDNS
	}
	if hasIPv6 != nil {
		st.cfg.HasIPv6 = *hasIPv6
	}
	st.cfg.SplitDNS = split
	st.defaultVpn = defaultVpnKey
	st.mu.Unlock()
}

func (st *Stack) snapshotConfig() (Config, string) {
	st.mu.RLock()
	defer st.mu.RUnlock()
	return st.cfg, st.defaultVpn
}

// Close shuts down the TUN stack and goroutines cleanly.
func (st *Stack) Close() error {
	st.cancel()
	st.linkEP.Close()
	st.ipStack.Close()
	err := st.tunFile.Close()
	st.wg.Wait()
	return err
}

func (st *Stack) Traffic() map[string]uint64 {
	return map[string]uint64{"tx": st.sent.Load(), "rx": st.received.Load()}
}

func (st *Stack) readLoop() {
	defer st.wg.Done()
	buf := make([]byte, st.cfg.MTU+64)
	for {
		n, err := st.tunFile.Read(buf)
		if err != nil {
			if st.ctx.Err() != nil {
				return
			}
			// EAGAIN/EINTR on non-blocking fd are transient.
			if err == io.EOF {
				return
			}
			time.Sleep(5 * time.Millisecond)
			continue
		}
		if n < 20 {
			continue
		}
		st.sent.Add(uint64(n))
		var proto tcpip.NetworkProtocolNumber
		switch buf[0] >> 4 {
		case 4:
			proto = header.IPv4ProtocolNumber
		case 6:
			proto = header.IPv6ProtocolNumber
		default:
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(append([]byte(nil), buf[:n]...)),
		})
		st.linkEP.InjectInbound(proto, pkt)
		pkt.DecRef()
	}
}

func (st *Stack) writeLoop() {
	defer st.wg.Done()
	for {
		pkt := st.linkEP.ReadContext(st.ctx)
		if pkt == nil {
			return
		}
		view := pkt.ToView()
		data := view.AsSlice()
		n, _ := st.tunFile.Write(data)
		st.received.Add(uint64(n))
		view.Release()
		pkt.DecRef()
	}
}

func (st *Stack) telemetryLoop() {
	defer st.wg.Done()
	ticker := time.NewTicker(500 * time.Millisecond)
	defer ticker.Stop()
	batch := make([]protocol.TelemetryEvent, 0, 32)
	flush := func() {
		if len(batch) == 0 {
			return
		}
		if b, err := json.Marshal(batch); err == nil {
			protect.EmitTelemetry(string(b))
		}
		batch = batch[:0]
	}
	for {
		select {
		case <-st.ctx.Done():
			flush()
			return
		case ev := <-st.telemetryCh:
			batch = append(batch, ev)
			if len(batch) >= 32 || ev.Outcome != "ok" {
				flush()
			}
		case <-ticker.C:
			flush()
		}
	}
}

func (st *Stack) emit(ev protocol.TelemetryEvent) {
	if len(st.cfg.GuestKeys) > 0 {
		st.mu.Lock()
		defer st.mu.Unlock()
		if ev.Route != "VPN:"+st.defaultVpn {
			return
		}
		if ev.Outcome == "ok" && ev.RxBytes > 0 {
			st.guestFailures = 0
			return
		}
		if ev.Outcome == "connect_fail" || ev.Outcome == "timeout" || (ev.Outcome == "blackhole" && ev.Proto == "tcp") {
			st.guestFailures++
			if st.guestFailures >= 3 {
				keys := st.cfg.GuestKeys
				for i, key := range keys {
					if key == st.defaultVpn {
						st.defaultVpn = keys[(i+1)%len(keys)]
						break
					}
				}
				st.guestFailures = 0
			}
		}
		return
	}
	if ev.Timestamp == 0 {
		ev.Timestamp = time.Now().UnixMilli()
	}
	select {
	case st.telemetryCh <- ev:
	default:
	}
}

func (st *Stack) lookupIPDomain(ip string) string {
	if v, ok := st.ipDomains.Load(ip); ok {
		return v.(string)
	}
	return ""
}

func (st *Stack) recordDNSAnswer(msg []byte) {
	dom, ips := sniff.ExtractDNSAnswerIPs(msg)
	if dom == "" {
		return
	}
	for _, ip := range ips {
		st.ipDomains.Store(ip, dom)
	}
}

func (st *Stack) handleTCP(r *tcp.ForwarderRequest) {
	id := r.ID()
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		r.Complete(true)
		return
	}
	r.Complete(false)
	clientConn := gonet.NewTCPConn(&wq, ep)
	go st.serveTCP(clientConn, id)
}

// dialVPN invokes xray-core Dial with a session-scoped context (no 10s/45s hard kill)
// because xray-core ties the entire proxied stream lifetime to the context passed into core.Dial.
func (st *Stack) dialVPN(serverKey, network, target string, dialTimeout time.Duration) (net.Conn, context.CancelFunc, error) {
	sessCtx, sessCancel := context.WithCancel(st.ctx)
	type dialRes struct {
		conn net.Conn
		err  error
	}
	ch := make(chan dialRes, 1)
	go func() {
		c, e := st.eng.Dial(sessCtx, serverKey, network, target)
		ch <- dialRes{c, e}
	}()
	timer := time.NewTimer(dialTimeout)
	defer timer.Stop()
	select {
	case res := <-ch:
		if res.err != nil {
			sessCancel()
			return nil, nil, res.err
		}
		return res.conn, sessCancel, nil
	case <-timer.C:
		sessCancel()
		go func() {
			if res := <-ch; res.conn != nil {
				_ = res.conn.Close()
			}
		}()
		return nil, nil, fmt.Errorf("vpn dial timeout after %s", dialTimeout)
	case <-st.ctx.Done():
		sessCancel()
		go func() {
			if res := <-ch; res.conn != nil {
				_ = res.conn.Close()
			}
		}()
		return nil, nil, st.ctx.Err()
	}
}

func (st *Stack) owner(proto int, src string, sp int, dst string, dp int) string {
	if len(st.cfg.GuestKeys) > 0 {
		return "guest"
	}
	return protect.ResolveApp(proto, src, sp, dst, dp)
}
func (st *Stack) selectRoute(pkg, domain, dst string, port int, proto string) (string, string, string, bool) {
	if len(st.cfg.GuestKeys) == 0 {
		return protect.SelectRoute(pkg, domain, dst, port, proto)
	}
	_, key := st.snapshotConfig()
	if key == "" || key == "direct" || key == "block" {
		return "BLOCK", "", "", false
	}
	return "VPN", key, "", false
}

func (st *Stack) serveTCP(clientConn net.Conn, id stack.TransportEndpointID) {
	defer clientConn.Close()
	srcIP := id.RemoteAddress.String()
	srcPort := int(id.RemotePort)
	dstIP := id.LocalAddress.String()
	dstPort := int(id.LocalPort)
	dstAddr := net.JoinHostPort(dstIP, fmt.Sprintf("%d", dstPort))

	// Resolve owning Android package via ConnectivityManager.getConnectionOwnerUid.
	pkg := st.owner(6, srcIP, srcPort, dstIP, dstPort)

	// Peek initial payload. BoringSSL/curl/Chrome often write the 5-byte TLS record header
	// separately before the handshake body, so reassemble the full TLS record before SNI parsing & desync.
	var initial []byte
	_ = clientConn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
	peekBuf := make([]byte, 2048)
	n, _ := clientConn.Read(peekBuf)
	if n > 0 {
		initial = append(initial, peekBuf[:n]...)
		if initial[0] == 0x16 {
			_ = clientConn.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
			for len(initial) < 5 {
				m, err := clientConn.Read(peekBuf)
				if m > 0 {
					initial = append(initial, peekBuf[:m]...)
				}
				if err != nil {
					break
				}
			}
			if len(initial) >= 5 && initial[1] == 0x03 {
				needed := 5 + int(binary.BigEndian.Uint16(initial[3:5]))
				if needed > 4096 {
					needed = 4096
				}
				for len(initial) < needed {
					m, err := clientConn.Read(peekBuf)
					if m > 0 {
						initial = append(initial, peekBuf[:m]...)
					}
					if err != nil {
						break
					}
				}
			}
		}
	}
	_ = clientConn.SetReadDeadline(time.Time{})

	domain := ""
	if info, ok := sniff.ParseTLSClientHello(initial); ok {
		domain = info.ServerName
		st.ipDomains.Store(dstIP, domain)
	} else if host, ok := sniff.ParseHTTPHost(initial); ok {
		domain = host
		st.ipDomains.Store(dstIP, domain)
	} else {
		domain = st.lookupIPDomain(dstIP)
	}

	kindStr, serverKey, dpiStrategy, _ := st.selectRoute(pkg, domain, dstIP, dstPort, "tcp")
	kind := protocol.RouteKind(kindStr)
	cfg, _ := st.snapshotConfig()

	// Safety invariant: during WHITELIST mode, never use DPI_BYPASS.
	if cfg.NetworkMode == protocol.ModeWhitelist && kind == protocol.RouteDpiBypass {
		if serverKey != "" {
			kind = protocol.RouteVpn
		} else {
			kind = protocol.RouteDirect
		}
	}

	routeLabel := string(kind)
	if kind == protocol.RouteVpn && serverKey != "" {
		routeLabel = "VPN:" + serverKey
	}

	if kind == protocol.RouteBlock {
		return
	}

	start := time.Now()
	var remote net.Conn
	var vpnCancel context.CancelFunc
	var dialErr error
	target := dstAddr
	if domain != "" && len(cfg.GuestKeys) == 0 {
		// Pass domain name to Xray/VPN so remote server resolves cleanly without local DNS leak.
		target = net.JoinHostPort(domain, fmt.Sprintf("%d", dstPort))
	}

	switch kind {
	case protocol.RouteVpn:
		if st.eng == nil || serverKey == "" {
			dialErr = fmt.Errorf("no vpn server selected")
		} else {
			remote, vpnCancel, dialErr = st.dialVPN(serverKey, "tcp", target, 10*time.Second)
		}
	case protocol.RouteDpiBypass:
		stratName := dpiStrategy
		if stratName == "" && st.dpiStore != nil && domain != "" {
			if s, ok := st.dpiStore.Get(cfg.NetworkID, domain); ok {
				stratName = s
			}
		}
		if stratName == "" {
			stratName = "oob-midsld"
		}
		dpiStrategy = stratName
		dialCtx, cancel := context.WithTimeout(st.ctx, 8*time.Second)
		remote, dialErr = dpi.DialWithStrategy(dialCtx, dstAddr, stratName, 8*time.Second)
		cancel()
	default:
		if kind != protocol.RouteDirect {
			return
		}
		dialCtx, cancel := context.WithTimeout(st.ctx, 8*time.Second)
		remote, dialErr = protect.DialProtected(dialCtx, "tcp", dstAddr, 8*time.Second)
		cancel()
	}

	lat := time.Since(start).Milliseconds()
	if dialErr != nil {
		if vpnCancel != nil {
			vpnCancel()
		}
		outcome := "connect_fail"
		if strings.Contains(strings.ToLower(dialErr.Error()), "timeout") {
			outcome = "timeout"
		} else if strings.Contains(strings.ToLower(dialErr.Error()), "reset") {
			outcome = "rst"
		}
		st.emit(protocol.TelemetryEvent{
			Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
			Proto: "tcp", Route: routeLabel, Strategy: dpiStrategy,
			Outcome: outcome, LatencyMs: lat, Error: dialErr.Error(),
		})
		return
	}
	if vpnCancel != nil {
		defer vpnCancel()
	}
	defer remote.Close()
	stopClose := context.AfterFunc(st.ctx, func() { remote.Close(); clientConn.Close() })
	defer stopClose()

	// Forward peeked initial ClientHello/HTTP bytes first.
	var txBytes, rxBytes atomic.Int64
	if len(initial) > 0 {
		w, err := remote.Write(initial)
		txBytes.Add(int64(w))
		if err != nil {
			st.emit(protocol.TelemetryEvent{
				Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
				Proto: "tcp", Route: routeLabel, Strategy: dpiStrategy,
				Outcome: "rst", TxBytes: txBytes.Load(), LatencyMs: lat, Error: err.Error(),
			})
			return
		}
	}

	// Bidirectional pump with byte counting for blackhole detection (tx > 0 && rx == 0).
	// When clientConn finishes (e.g. curl timeout/RST), bound remote read so we don't leak goroutines
	// on silently dropped flows and report blackhole telemetry promptly.
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		n, _ := io.Copy(remote, clientConn)
		txBytes.Add(n)
		if cw, ok := remote.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		if rxBytes.Load() == 0 {
			_ = remote.SetReadDeadline(time.Now().Add(3 * time.Second))
			if vpnCancel != nil {
				time.AfterFunc(3*time.Second, func() {
					if rxBytes.Load() == 0 {
						vpnCancel()
					}
				})
			}
		} else {
			_ = remote.SetReadDeadline(time.Now().Add(5 * time.Second))
		}
	}()
	go func() {
		defer wg.Done()
		n, _ := io.Copy(clientConn, remote)
		rxBytes.Add(n)
		if cw, ok := clientConn.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}()
	wg.Wait()

	finalTx := txBytes.Load()
	finalRx := rxBytes.Load()
	outcome := "ok"
	if finalTx > 0 && finalRx == 0 {
		outcome = "blackhole"
	}
	st.emit(protocol.TelemetryEvent{
		Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
		Proto: "tcp", Route: routeLabel, Strategy: dpiStrategy,
		Outcome: outcome, TxBytes: finalTx, RxBytes: finalRx, LatencyMs: lat,
		Error: fmt.Sprintf("init=%d", len(initial)),
	})
}

func (st *Stack) handleUDP(r *udp.ForwarderRequest) bool {
	id := r.ID()
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		return false
	}
	clientConn := gonet.NewUDPConn(&wq, ep)
	go st.serveUDP(clientConn, id)
	return true
}

func (st *Stack) serveUDP(clientConn *gonet.UDPConn, id stack.TransportEndpointID) {
	defer clientConn.Close()
	srcIP := id.RemoteAddress.String()
	srcPort := int(id.RemotePort)
	dstIP := id.LocalAddress.String()
	dstPort := int(id.LocalPort)
	dstAddr := net.JoinHostPort(dstIP, fmt.Sprintf("%d", dstPort))

	// Intercept DNS queries (port 53) for smart Split-DNS + IP->domain caching.
	if dstPort == 53 {
		st.serveDNS(clientConn)
		return
	}

	pkg := st.owner(17, srcIP, srcPort, dstIP, dstPort)
	domain := st.lookupIPDomain(dstIP)
	kindStr, serverKey, _, dropQuic := st.selectRoute(pkg, domain, dstIP, dstPort, "udp")
	kind := protocol.RouteKind(kindStr)
	cfg, _ := st.snapshotConfig()

	// Suppress QUIC (UDP 443) when requested (e.g. YouTube/ReVanced on DPI or VLESS TCP VPN)
	// so players use reliable TCP HTTP/2 without stalling on seek/resume.
	if dstPort == 443 && (dropQuic || (cfg.NetworkMode == protocol.ModeNormal && kind == protocol.RouteDpiBypass)) {
		return
	}
	if kind == protocol.RouteBlock {
		return
	}
	if kind == protocol.RouteDpiBypass {
		// Userspace TCP desync doesn't apply to non-443 UDP: forward DIRECT in normal mode or VPN in WL.
		if cfg.NetworkMode == protocol.ModeWhitelist && serverKey != "" {
			kind = protocol.RouteVpn
		} else {
			kind = protocol.RouteDirect
		}
	}

	routeLabel := string(kind)
	if kind == protocol.RouteVpn && serverKey != "" {
		routeLabel = "VPN:" + serverKey
	}

	var remote net.Conn
	var vpnCancel context.CancelFunc
	var err error
	if kind != protocol.RouteDirect && kind != protocol.RouteVpn {
		return
	}
	if kind == protocol.RouteVpn {
		if st.eng == nil || serverKey == "" {
			return
		}
		remote, vpnCancel, err = st.dialVPN(serverKey, "udp", dstAddr, 8*time.Second)
	} else {
		dialCtx, cancel := context.WithTimeout(st.ctx, 6*time.Second)
		remote, err = protect.DialProtected(dialCtx, "udp", dstAddr, 6*time.Second)
		cancel()
	}
	if err != nil {
		if vpnCancel != nil {
			vpnCancel()
		}
		st.emit(protocol.TelemetryEvent{
			Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
			Proto: "udp", Route: routeLabel, Outcome: "connect_fail", Error: err.Error(),
		})
		return
	}
	if vpnCancel != nil {
		defer vpnCancel()
	}
	defer remote.Close()
	stopClose := context.AfterFunc(st.ctx, func() { remote.Close(); clientConn.Close() })
	defer stopClose()

	var txBytes, rxBytes atomic.Int64
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		buf := make([]byte, 2048)
		for {
			_ = clientConn.SetReadDeadline(time.Now().Add(30 * time.Second))
			n, err := clientConn.Read(buf)
			if err != nil {
				return
			}
			w, err := remote.Write(buf[:n])
			txBytes.Add(int64(w))
			if err != nil {
				return
			}
		}
	}()
	go func() {
		defer wg.Done()
		buf := make([]byte, 2048)
		for {
			_ = remote.SetReadDeadline(time.Now().Add(30 * time.Second))
			n, err := remote.Read(buf)
			if err != nil {
				return
			}
			w, err := clientConn.Write(buf[:n])
			rxBytes.Add(int64(w))
			if err != nil {
				return
			}
		}
	}()
	wg.Wait()

	finalTx := txBytes.Load()
	finalRx := rxBytes.Load()
	outcome := "ok"
	if finalTx > 0 && finalRx == 0 {
		outcome = "blackhole"
	}
	st.emit(protocol.TelemetryEvent{
		Package: pkg, Domain: domain, DstIP: dstIP, DstPort: dstPort,
		Proto: "udp", Route: routeLabel, Outcome: outcome, TxBytes: finalTx, RxBytes: finalRx,
	})
}

func (st *Stack) serveDNS(clientConn *gonet.UDPConn) {
	buf := make([]byte, 4096)
	_ = clientConn.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, err := clientConn.Read(buf)
	if err != nil || n < 12 {
		return
	}
	query := buf[:n]
	domain, qtype, _ := sniff.ParseDNSQueryName(query)
	cfg, defaultVpn := st.snapshotConfig()

	useRemoteVpn, allowLocal := dnsPolicy(cfg, defaultVpn, domain)
	if qtype == 28 && !cfg.HasIPv6 && !useRemoteVpn {
		if empty := buildEmptyDNSResponse(query); empty != nil {
			_, _ = clientConn.Write(empty)
		}
		return
	}

	var resp []byte
	ctx, cancel := context.WithTimeout(st.ctx, 4*time.Second)
	defer cancel()

	if useRemoteVpn && st.eng != nil {
		remoteAddr := net.JoinHostPort(cfg.RemoteDNS, "53")
		if conn, err := st.eng.Dial(ctx, defaultVpn, "udp", remoteAddr); err == nil {
			_ = conn.SetDeadline(time.Now().Add(3500 * time.Millisecond))
			if _, err := conn.Write(query); err == nil {
				rb := make([]byte, 4096)
				if rn, err := conn.Read(rb); err == nil && rn >= 12 {
					resp = rb[:rn]
				}
			}
			_ = conn.Close()
		}
	}

	// Local DNS path (always used for RU domains, and as safe fallback in NORMAL mode).
	if resp == nil && allowLocal {
		localAddr := net.JoinHostPort(cfg.LocalDNS, "53")
		if conn, err := protect.DialProtected(ctx, "udp", localAddr, 3*time.Second); err == nil {
			_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
			if _, err := conn.Write(query); err == nil {
				rb := make([]byte, 4096)
				if rn, err := conn.Read(rb); err == nil && rn >= 12 {
					resp = rb[:rn]
				}
			}
			_ = conn.Close()
		}
	}

	if resp == nil {
		fail := bytes.Clone(query)
		fail[2] |= 128
		fail[3] = 2
		_, _ = clientConn.Write(fail)
		return
	}
	if resp != nil {
		st.recordDNSAnswer(resp)
		_, _ = clientConn.Write(bytes.Clone(resp))
	}
}

// With split DNS disabled all queries use the tunnel when configured.
func dnsPolicy(cfg Config, key, domain string) (remote, local bool) {
	if len(cfg.GuestKeys) > 0 {
		return key != "", false
	}
	localDomain := cfg.SplitDNS && sniff.IsRussianDomain(domain)
	return key != "" && !localDomain, localDomain || (cfg.NetworkMode == protocol.ModeNormal && (cfg.SplitDNS || key == ""))
}

func buildEmptyDNSResponse(query []byte) []byte {
	if len(query) < 12 {
		return nil
	}
	// Walk past the question section (QDCOUNT=1)
	pos := 12
	for pos < len(query) && query[pos] != 0 {
		l := int(query[pos])
		if l&0xC0 != 0 {
			pos += 2
			goto doneName
		}
		pos += 1 + l
	}
	pos++ // terminating zero label
doneName:
	if pos+4 > len(query) {
		return nil
	}
	qEnd := pos + 4
	resp := make([]byte, qEnd)
	copy(resp, query[:qEnd])
	resp[2] = 0x81 // QR=1, RD=1
	resp[3] = 0x80 // RA=1, RCODE=0 (NOERROR)
	resp[6], resp[7] = 0, 0
	resp[8], resp[9] = 0, 0
	resp[10], resp[11] = 0, 0
	return resp
}
