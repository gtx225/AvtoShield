package sharing

import (
	"crypto/ecdh"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"
	"syscall"

	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/tun"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	wgtun "golang.zx2c4.com/wireguard/tun"
)

// One peer per device. No shared DNS cache, traffic counters or app telemetry.
type Guest struct {
	wg      *device.Device
	stack   *tun.Stack
	Profile string
}

func (g *Guest) Close() {
	if g == nil {
		return
	}
	g.wg.Close()
	_ = g.stack.Close()
}
func (g *Guest) Stats() map[string]uint64 { return g.stack.Traffic() }

// The device listens exclusively on the selected IPv4 hotspot address.
type localBind struct {
	conn.Bind
	ip     netip.Addr
	socket atomic.Pointer[net.UDPConn]
}

func (b *localBind) BatchSize() int { return 1 }
func (b *localBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	c, err := net.ListenUDP("udp4", net.UDPAddrFromAddrPort(netip.AddrPortFrom(b.ip, port)))
	if err != nil {
		return nil, 0, err
	}
	if !b.socket.CompareAndSwap(nil, c) {
		c.Close()
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	subnet := netip.PrefixFrom(b.ip, 24)
	receive := func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		for {
			n, from, err := c.ReadFromUDPAddrPort(packets[0])
			if err != nil {
				return 0, err
			}
			if !subnet.Contains(from.Addr()) {
				continue
			}
			sizes[0] = n
			eps[0] = &conn.StdNetEndpoint{AddrPort: from}
			return 1, nil
		}
	}
	return []conn.ReceiveFunc{receive}, c.LocalAddr().(*net.UDPAddr).AddrPort().Port(), nil
}
func (b *localBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	c := b.socket.Load()
	if c == nil {
		return net.ErrClosed
	}
	dst, ok := ep.(*conn.StdNetEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	for _, buf := range bufs {
		if _, err := c.WriteToUDPAddrPort(buf, dst.AddrPort); err != nil {
			return err
		}
	}
	return nil
}
func (b *localBind) Close() error {
	if c := b.socket.Swap(nil); c != nil {
		return c.Close()
	}
	return nil
}

type packets struct {
	f      *os.File
	events chan wgtun.Event
	once   sync.Once
}

func (p *packets) File() *os.File             { return p.f }
func (p *packets) MTU() (int, error)          { return 1280, nil }
func (p *packets) Name() (string, error)      { return "guest", nil }
func (p *packets) BatchSize() int             { return 1 }
func (p *packets) Events() <-chan wgtun.Event { return p.events }
func (p *packets) Close() error               { p.once.Do(func() { p.f.Close(); close(p.events) }); return nil }
func (p *packets) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	n, err := p.f.Read(bufs[0][offset:])
	if err != nil {
		return 0, err
	}
	sizes[0] = n
	return 1, nil
}
func (p *packets) Write(bufs [][]byte, offset int) (int, error) {
	for i, buf := range bufs {
		if _, err := p.f.Write(buf[offset:]); err != nil {
			return i, err
		}
	}
	return len(bufs), nil
}

func OpenGuest(addr string, index int, server, client []byte, keys []string, eng engine.ProxyEngine) (*Guest, error) {
	ip, err := netip.ParseAddr(addr)
	if err != nil || !(ip.IsPrivate() || ip.IsLoopback()) || !ip.Is4() || index < 0 || index > 1 || len(keys) == 0 || eng == nil || !eng.HasServer(keys[0]) {
		return nil, errors.New("guest unavailable")
	}
	host, err := ecdh.X25519().NewPrivateKey(server)
	if err != nil {
		return nil, err
	}
	peer, err := ecdh.X25519().NewPrivateKey(client)
	if err != nil {
		return nil, err
	}
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_DGRAM|syscall.SOCK_CLOEXEC|syscall.SOCK_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer syscall.Close(fds[0])
	p := &packets{f: os.NewFile(uintptr(fds[1]), "wg-guest"), events: make(chan wgtun.Event)}
	st, err := tun.NewStack(tun.Config{TunFD: fds[0], MTU: 1280, HasIPv6: true, DefaultKey: keys[0], GuestKeys: keys}, eng, nil)
	if err != nil {
		p.Close()
		return nil, err
	}
	wg := device.NewDevice(p, &localBind{Bind: conn.NewStdNetBind(), ip: ip}, device.NewLogger(device.LogLevelSilent, ""))
	guest := &Guest{wg: wg, stack: st}
	port := 51820 + index
	v4 := fmt.Sprintf("10.231.%d.2/32", index+1)
	v6 := fmt.Sprintf("fd72:ab:%d::2/128", index+1)
	cfg := fmt.Sprintf("private_key=%s\nlisten_port=%d\npublic_key=%s\nallowed_ip=%s\nallowed_ip=%s\n", hex.EncodeToString(server), port, hex.EncodeToString(peer.PublicKey().Bytes()), v4, v6)
	if err = wg.IpcSet(cfg); err == nil {
		err = wg.Up()
	}
	if err != nil {
		guest.Close()
		return nil, err
	}
	b64 := base64.StdEncoding.EncodeToString
	guest.Profile = fmt.Sprintf("[Interface]\nPrivateKey = %s\nAddress = %s, %s\nDNS = 1.1.1.1\nMTU = 1280\n\n[Peer]\nPublicKey = %s\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = %s:%d\nPersistentKeepalive = 25\n", b64(client), v4, v6, b64(host.PublicKey().Bytes()), addr, port)
	return guest, nil
}
