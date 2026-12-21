package sharing

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"fmt"
	"io"
	"net"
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

func TestGuestRoundTrip(t *testing.T) {
	host, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	peer, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	gateway, err := OpenGuest("127.0.0.1", 0, host.Bytes(), peer.Bytes(), []string{"test"}, echoEngine{})
	if err != nil {
		t.Fatal(err)
	}
	defer gateway.Close()
	line, network, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.231.1.2")}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	wg := device.NewDevice(line, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	defer wg.Close()
	err = wg.IpcSet(fmt.Sprintf("private_key=%x\npublic_key=%x\nendpoint=127.0.0.1:51820\nallowed_ip=0.0.0.0/0\n", peer.Bytes(), host.PublicKey().Bytes()))
	if err != nil {
		t.Fatal(err)
	}
	if err = wg.Up(); err != nil {
		t.Fatal(err)
	}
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
