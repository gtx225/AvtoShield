package dpi

import (
	"context"
	"crypto/tls"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"syscall"
	"time"

	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
	"avtoshield-core/pkg/sniff"
)

// Strategy defines one userspace TCP DPI-bypass technique (non-root compatible).
type Strategy struct {
	Name      string
	Kind      string // "plain" | "split" | "tlsrec" | "oob" | "fake_split" | "combo_tlsrec_split" | "disorder"
	SplitMode string // "1" | "2" | "5" | "sni" | "midsld"
	FakeTTL   int
	DropQuic  bool
	DelayMs   int
}

// DefaultStrategies is ordered by real-world non-root effectiveness on strict TSPU/DPI networks.
// Note: raw fake-TTL tricks belong in root nfqws mode because non-root Linux TCP retransmits
// un-ACKed low-TTL segments at TTL=64.
var DefaultStrategies = []Strategy{
	{Name: "oob-midsld", Kind: "oob", SplitMode: "midsld", DropQuic: true},
	{Name: "oob-sni", Kind: "oob", SplitMode: "sni", DropQuic: true},
	{Name: "oob-1", Kind: "oob", SplitMode: "1", DropQuic: true},
	{Name: "combo-tlsrec-split-sni", Kind: "combo_tlsrec_split", SplitMode: "midsld", DropQuic: true, DelayMs: 3},
	{Name: "tlsrec-sni", Kind: "tlsrec", SplitMode: "sni", DropQuic: true},
	{Name: "tlsrec-1", Kind: "tlsrec", SplitMode: "1", DropQuic: true},
	{Name: "tlsrec-5", Kind: "tlsrec", SplitMode: "5", DropQuic: true},
	{Name: "split-midsld", Kind: "split", SplitMode: "midsld", DropQuic: true, DelayMs: 3},
	{Name: "split-sni", Kind: "split", SplitMode: "sni", DropQuic: true, DelayMs: 3},
	{Name: "split-1", Kind: "split", SplitMode: "1", DropQuic: true, DelayMs: 3},
	{Name: "split-2", Kind: "split", SplitMode: "2", DropQuic: true, DelayMs: 3},
	{Name: "direct-plain", Kind: "plain", DropQuic: false},
}

// FindStrategy resolves a strategy by name, falling back to oob-midsld.
func FindStrategy(name string) Strategy {
	for _, s := range DefaultStrategies {
		if s.Name == name {
			return s
		}
	}
	return DefaultStrategies[0]
}

// StrategyStore persists learned best strategies keyed by networkID + "|" + domain.
type StrategyStore struct {
	mu      sync.RWMutex
	entries map[string]string
}

func NewStrategyStore() *StrategyStore {
	return &StrategyStore{entries: make(map[string]string)}
}

func storeKey(networkID, domain string) string {
	return strings.ToLower(strings.TrimSpace(networkID)) + "|" + strings.ToLower(strings.TrimSuffix(strings.TrimSpace(domain), "."))
}

func (s *StrategyStore) Set(networkID, domain, strategyName string) {
	s.mu.Lock()
	s.entries[storeKey(networkID, domain)] = strategyName
	s.mu.Unlock()
}

func (s *StrategyStore) Get(networkID, domain string) (string, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	d := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(domain), "."))
	if v, ok := s.entries[storeKey(networkID, d)]; ok {
		return v, true
	}
	// Parent wildcard match (e.g., rr1---sn-xxx.googlevideo.com -> googlevideo.com)
	parts := strings.Split(d, ".")
	for i := 1; i < len(parts)-1; i++ {
		parent := strings.Join(parts[i:], ".")
		if v, ok := s.entries[storeKey(networkID, parent)]; ok {
			return v, true
		}
	}
	return "", false
}

func (s *StrategyStore) Snapshot() map[string]string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	cp := make(map[string]string, len(s.entries))
	for k, v := range s.entries {
		cp[k] = v
	}
	return cp
}

// SplitTLSRecord fragments a single TLS handshake record into two valid TLS records
// at payloadPos (byte index inside the handshake payload, starting after the 5-byte header).
func SplitTLSRecord(raw []byte, payloadPos int) ([]byte, bool) {
	if len(raw) < 7 || raw[0] != 0x16 || raw[1] != 0x03 {
		return nil, false
	}
	recLen := int(binary.BigEndian.Uint16(raw[3:5]))
	if 5+recLen > len(raw) || recLen < 2 {
		return nil, false
	}
	if payloadPos <= 0 {
		payloadPos = 1
	}
	if payloadPos >= recLen {
		payloadPos = recLen / 2
	}
	if payloadPos <= 0 || payloadPos >= recLen {
		return nil, false
	}

	verHi, verLo := raw[1], raw[2]
	p1 := raw[5 : 5+payloadPos]
	p2 := raw[5+payloadPos : 5+recLen]
	rest := raw[5+recLen:]

	out := make([]byte, 0, len(raw)+5)
	// Record 1
	out = append(out, 0x16, verHi, verLo, byte(len(p1)>>8), byte(len(p1)))
	out = append(out, p1...)
	// Record 2
	out = append(out, 0x16, verHi, verLo, byte(len(p2)>>8), byte(len(p2)))
	out = append(out, p2...)
	// Any trailing bytes (if caller coalesced more records)
	out = append(out, rest...)
	return out, true
}

// ResolveSplitOffset returns the byte index inside the raw packet where splitting should happen.
func ResolveSplitOffset(raw []byte, mode string) int {
	if len(raw) < 6 {
		return 1
	}
	if info, ok := sniff.ParseTLSClientHello(raw); ok {
		switch mode {
		case "sni":
			if info.SNIStart > 5 && info.SNIStart < len(raw) {
				return info.SNIStart + 1
			}
		case "midsld":
			if info.MidSLD > 5 && info.MidSLD < len(raw) {
				return info.MidSLD
			}
		case "1":
			return 6 // 1 byte into handshake payload (after 5-byte TLS record header)
		case "2":
			return 7
		case "5":
			return 10
		}
	}
	switch mode {
	case "1":
		return min(1, len(raw)-1)
	case "2":
		return min(2, len(raw)-1)
	case "5":
		return min(5, len(raw)-1)
	default:
		return len(raw) / 2
	}
}

func min(a, b int) int {
	if a < b {
		return a
	}
	return b
}

// SendDesyncedClientHello writes the first outbound packet (TLS ClientHello or HTTP)
// through conn using the specified DPI-bypass strategy.
func SendDesyncedClientHello(conn net.Conn, raw []byte, strat Strategy) error {
	tcpConn, isTCP := conn.(*net.TCPConn)
	if isTCP {
		_ = tcpConn.SetNoDelay(true)
	}
	if len(raw) < 6 || strat.Kind == "plain" {
		_, err := conn.Write(raw)
		return err
	}

	rawSplit := ResolveSplitOffset(raw, strat.SplitMode)
	payloadSplit := rawSplit - 5
	if payloadSplit < 1 {
		payloadSplit = 1
	}

	switch strat.Kind {
	case "tlsrec":
		if frag, ok := SplitTLSRecord(raw, payloadSplit); ok {
			// Send the two TLS records in separate TCP segments (TCP_NODELAY) so both
			// record-parsing and raw-payload DPI boxes fail to see the intact SNI.
			r1End := 5 + payloadSplit
			return writeSplit(conn, frag, r1End, 2)
		}
		return writeSplit(conn, raw, rawSplit, strat.DelayMs)

	case "split":
		return writeSplit(conn, raw, rawSplit, strat.DelayMs)

	case "combo_tlsrec_split":
		if frag, ok := SplitTLSRecord(raw, payloadSplit); ok {
			r1End := 5 + payloadSplit
			return writeSplit(conn, frag, r1End, 3)
		}
		return writeSplit(conn, raw, rawSplit, strat.DelayMs)

	case "oob":
		if isTCP {
			return writeOOB(tcpConn, raw, rawSplit)
		}
		return writeSplit(conn, raw, rawSplit, strat.DelayMs)

	case "fake_split":
		if isTCP && strat.FakeTTL > 0 {
			sendFakeWithTTL(tcpConn, raw, strat.FakeTTL)
		}
		return writeSplit(conn, raw, rawSplit, strat.DelayMs)

	case "disorder":
		// Send a low-TTL decoy covering the first segment, wait briefly, then split real payload.
		if isTCP && strat.FakeTTL > 0 {
			sendFakeWithTTL(tcpConn, raw[:min(len(raw), rawSplit+8)], strat.FakeTTL)
			if strat.DelayMs > 0 {
				time.Sleep(time.Duration(strat.DelayMs) * time.Millisecond)
			}
		}
		return writeSplit(conn, raw, rawSplit, strat.DelayMs)

	default:
		_, err := conn.Write(raw)
		return err
	}
}

func writeSplit(conn net.Conn, raw []byte, pos int, delayMs int) error {
	if pos <= 0 || pos >= len(raw) {
		_, err := conn.Write(raw)
		return err
	}
	if _, err := conn.Write(raw[:pos]); err != nil {
		return err
	}
	if delayMs > 0 {
		time.Sleep(time.Duration(delayMs) * time.Millisecond)
	}
	_, err := conn.Write(raw[pos:])
	return err
}

func writeOOB(conn *net.TCPConn, raw []byte, pos int) error {
	if pos <= 0 || pos >= len(raw) {
		_, err := conn.Write(raw)
		return err
	}
	if _, err := conn.Write(raw[:pos]); err != nil {
		return err
	}
	sc, err := conn.SyscallConn()
	if err == nil {
		var sendErr error
		_ = sc.Control(func(fd uintptr) {
			// Single urgent decoy byte; standard TLS stacks discard urgent data outside stream.
			sendErr = syscall.Sendto(int(fd), []byte{0x00}, syscall.MSG_OOB, nil)
		})
		_ = sendErr
	}
	time.Sleep(2 * time.Millisecond)
	_, err = conn.Write(raw[pos:])
	return err
}

// sendFakeWithTTL temporarily lowers IP_TTL on the socket, writes a decoy TLS-like byte chunk,
// then restores normal TTL=64. Non-root best effort: ignores errors if kernel disallows it.
func sendFakeWithTTL(conn *net.TCPConn, template []byte, ttl int) {
	sc, err := conn.SyscallConn()
	if err != nil {
		return
	}
	fakeLen := min(len(template), 48)
	if fakeLen < 6 {
		return
	}
	fake := make([]byte, fakeLen)
	copy(fake, template[:fakeLen])
	// Flip byte inside decoy payload so even if it somehow reaches the server it isn't valid.
	if fakeLen > 12 {
		fake[12] ^= 0xFF
	}
	var oldTTL = 64
	_ = sc.Control(func(fd uintptr) {
		if v, err := syscall.GetsockoptInt(int(fd), syscall.IPPROTO_IP, syscall.IP_TTL); err == nil && v > 0 {
			oldTTL = v
		}
		_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IP, syscall.IP_TTL, ttl)
		_, _ = syscall.Write(int(fd), fake)
		_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IP, syscall.IP_TTL, oldTTL)
	})
}

// DesyncConn wraps a protected TCP connection so its first TLS ClientHello
// (even if split across multiple Write calls such as BoringSSL/curl's 5-byte header + body)
// is buffered and transmitted using the chosen DPI-bypass strategy.
type DesyncConn struct {
	net.Conn
	strategy  Strategy
	firstDone bool
	pending   []byte
	mu        sync.Mutex
}

// WrapConn returns a DesyncConn that applies strat to the first payload (TLS ClientHello / HTTP).
func WrapConn(conn net.Conn, strat Strategy) *DesyncConn {
	return &DesyncConn{Conn: conn, strategy: strat}
}

func (d *DesyncConn) Write(p []byte) (int, error) {
	d.mu.Lock()
	if d.firstDone {
		d.mu.Unlock()
		return d.Conn.Write(p)
	}
	if len(p) == 0 {
		d.mu.Unlock()
		return 0, nil
	}

	d.pending = append(d.pending, p...)
	// If this looks like a TLS Handshake record, wait until the full record arrives (capped at 4096).
	if d.pending[0] == 0x16 {
		if len(d.pending) < 5 {
			d.mu.Unlock()
			return len(p), nil
		}
		if d.pending[1] == 0x03 {
			recLen := int(binary.BigEndian.Uint16(d.pending[3:5]))
			needed := 5 + recLen
			if needed > 4096 {
				needed = 4096
			}
			if len(d.pending) < needed {
				d.mu.Unlock()
				return len(p), nil
			}
		}
	}

	buf := d.pending
	d.pending = nil
	d.firstDone = true
	strat := d.strategy
	d.mu.Unlock()

	if err := SendDesyncedClientHello(d.Conn, buf, strat); err != nil {
		return 0, err
	}
	return len(p), nil
}

// CloseWrite forwards TCP half-close to the underlying connection when supported.
func (d *DesyncConn) CloseWrite() error {
	if cw, ok := d.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

// DialWithStrategy opens a protected TCP connection and wraps its first write with strat.
func DialWithStrategy(ctx context.Context, addr, strategyName string, timeout time.Duration) (net.Conn, error) {
	conn, err := protect.DialProtected(ctx, "tcp", addr, timeout)
	if err != nil {
		return nil, err
	}
	return WrapConn(conn, FindStrategy(strategyName)), nil
}

// AutoTuneDomain tests all DefaultStrategies against domain:port via real TLS handshake + HTTP HEAD,
// stores the fastest working strategy in store, and returns full results.
func AutoTuneDomain(ctx context.Context, store *StrategyStore, req protocol.AutoTuneRequest) protocol.AutoTuneResult {
	port := req.Port
	if port <= 0 {
		port = 443
	}
	timeout := time.Duration(req.TimeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = 3500 * time.Millisecond
	}

	res := protocol.AutoTuneResult{
		Domain:     req.Domain,
		Candidates: make([]protocol.StrategyTestInfo, 0, len(DefaultStrategies)),
	}
	var bestLat int64 = 1<<62 - 1

	for _, strat := range DefaultStrategies {
		if ctx.Err() != nil {
			break
		}
		info := testStrategy(ctx, req.Domain, port, strat, timeout)
		res.Candidates = append(res.Candidates, info)
		if info.OK && info.LatencyMs < bestLat {
			bestLat = info.LatencyMs
			res.BestStrategy = strat.Name
			res.BestLatency = info.LatencyMs
			res.OK = true
			// Stop early once we have a fast, clean winner (< 600ms) after trying at least 3 clean ones.
			if info.LatencyMs < 600 && strat.Kind != "plain" {
				break
			}
		}
	}

	if res.OK && store != nil {
		store.Set(req.NetworkID, req.Domain, res.BestStrategy)
	}
	return res
}

func testStrategy(parent context.Context, domain string, port int, strat Strategy, timeout time.Duration) protocol.StrategyTestInfo {
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	start := time.Now()
	addr := fmt.Sprintf("%s:%d", domain, port)
	conn, err := protect.DialProtected(ctx, "tcp", addr, timeout)
	if err != nil {
		return protocol.StrategyTestInfo{Strategy: strat.Name, OK: false, LatencyMs: time.Since(start).Milliseconds(), Error: err.Error()}
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(timeout))

	dconn := WrapConn(conn, strat)
	// Use classic X25519/P256 curves (no X25519MLKEM768) so AutoTune validates against a compact
	// single-packet ClientHello matching curl/Android clients instead of a 1.8KB post-quantum handshake.
	tlsConn := tls.Client(dconn, &tls.Config{
		ServerName:         domain,
		InsecureSkipVerify: false,
		MinVersion:         tls.VersionTLS12,
		CurvePreferences:   []tls.CurveID{tls.X25519, tls.CurveP256},
	})
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		return protocol.StrategyTestInfo{Strategy: strat.Name, OK: false, LatencyMs: time.Since(start).Milliseconds(), Error: err.Error()}
	}
	defer tlsConn.Close()

	// Send test HTTP/1.1 request and validate status.
	httpReq := fmt.Sprintf("HEAD / HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", domain)
	if _, err := tlsConn.Write([]byte(httpReq)); err != nil {
		return protocol.StrategyTestInfo{Strategy: strat.Name, OK: false, LatencyMs: time.Since(start).Milliseconds(), Error: err.Error()}
	}
	var buf [64]byte
	n, err := tlsConn.Read(buf[:])
	lat := time.Since(start).Milliseconds()
	if err != nil && err != io.EOF {
		return protocol.StrategyTestInfo{Strategy: strat.Name, OK: false, LatencyMs: lat, Error: err.Error()}
	}
	if n > 0 && strings.HasPrefix(string(buf[:n]), "HTTP/") {
		return protocol.StrategyTestInfo{Strategy: strat.Name, OK: true, LatencyMs: lat}
	}
	return protocol.StrategyTestInfo{Strategy: strat.Name, OK: false, LatencyMs: lat, Error: "empty or non-HTTP response"}
}
