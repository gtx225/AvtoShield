package sharing

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"testing"
	"time"

	"avtoshield-core/pkg/engine"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

type echoEngine struct{ engine.ProxyEngine }

func (echoEngine) HasServer(key string) bool { return key == "test" }
func (echoEngine) Dial(_ context.Context, key, _, _ string) (net.Conn, error) {
	if key != "test" {
		return nil, fmt.Errorf("unexpected route")
	}
	a, b := net.Pipe()
	go func() { defer b.Close(); _, _ = io.Copy(b, b) }()
	return a, nil
}

func guestNetwork(t *testing.T, index int, proxy engine.ProxyEngine) (*Guest, *netstack.Net) {
	t.Helper()
	host, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	peer, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	gateway, err := OpenGuest("127.0.0.1", index, host.Bytes(), peer.Bytes(), []string{"test"}, proxy)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(gateway.Close)
	line, network, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr(fmt.Sprintf("10.231.%d.2", index+1))}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	wg := device.NewDevice(line, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	t.Cleanup(wg.Close)
	err = wg.IpcSet(fmt.Sprintf("private_key=%x\npublic_key=%x\nendpoint=127.0.0.1:%d\nallowed_ip=0.0.0.0/0\n", peer.Bytes(), host.PublicKey().Bytes(), 51820+index))
	if err != nil {
		t.Fatal(err)
	}
	if err = wg.Up(); err != nil {
		t.Fatal(err)
	}
	return gateway, network
}

func TestGuestRoundTrip(t *testing.T) {
	gateway, network := guestNetwork(t, 0, echoEngine{})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	stream, err := network.DialContextTCPAddrPort(ctx, netip.MustParseAddrPort("192.0.2.1:443"))
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	stream.SetDeadline(time.Now().Add(4 * time.Second))
	if _, err = stream.Write([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 5)
	if _, err = io.ReadFull(stream, buf); err != nil || string(buf) != "hello" {
		t.Fatalf("tcp echo: %v", err)
	}
	datagram, err := network.DialUDPAddrPort(netip.AddrPort{}, netip.MustParseAddrPort("192.0.2.2:2345"))
	if err != nil {
		t.Fatal(err)
	}
	defer datagram.Close()
	datagram.SetDeadline(time.Now().Add(4 * time.Second))
	if _, err = datagram.Write([]byte("world")); err != nil {
		t.Fatal(err)
	}
	if _, err = datagram.Read(buf); err != nil || string(buf) != "world" {
		t.Fatalf("udp echo: %v", err)
	}
	if gateway.Stats()["rx"] == 0 {
		t.Fatal("missing counters")
	}
}

// Real TLS endpoints, WireGuard peers and user-space TCP stacks. Only the upstream proxy is local.
type localHTTPS struct {
	echoEngine
	target string
}

func (e localHTTPS) Dial(ctx context.Context, key, network, addr string) (net.Conn, error) {
	if key != "test" || network != "tcp" || addr != "192.0.2.1:443" {
		return nil, fmt.Errorf("unexpected route")
	}
	return (&net.Dialer{}).DialContext(ctx, "tcp", e.target)
}

func TestGuestHTTPS(t *testing.T) {
	payload := bytes.Repeat([]byte("avtoshield"), 32768)
	origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(payload) }))
	defer origin.Close()
	for i := range 2 {
		t.Run(fmt.Sprintf("profile-%d", i), func(t *testing.T) {
			_, network := guestNetwork(t, i, localHTTPS{target: origin.Listener.Addr().String()})
			tr := origin.Client().Transport.(*http.Transport).Clone()
			tr.Proxy = nil
			tr.DialContext = func(ctx context.Context, _, _ string) (net.Conn, error) {
				return network.DialContextTCPAddrPort(ctx, netip.MustParseAddrPort("192.0.2.1:443"))
			}
			defer tr.CloseIdleConnections()
			c := http.Client{Transport: tr, Timeout: 10 * time.Second}
			for range 2 {
				resp, err := c.Get(origin.URL)
				if err != nil {
					t.Fatal(err)
				}
				body, err := io.ReadAll(resp.Body)
				resp.Body.Close()
				if err != nil || !bytes.Equal(body, payload) {
					t.Fatalf("HTTPS payload size %d err %v", len(body), err)
				}
			}
		})
	}
}
