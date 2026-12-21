// Package sharing exposes a deliberately local, authenticated web proxy.
// No transparent interception or direct network fallback.
package sharing

import (
	"context"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"time"

	"avtoshield-core/pkg/engine"
)

type Config struct {
	Address  string
	Password string
	Key      string
}

type Proxy struct {
	server *http.Server
	cancel context.CancelFunc
}

func (p *Proxy) Close() {
	if p != nil {
		p.cancel()
		_ = p.server.Close()
	}
}

func Start(c Config, eng engine.ProxyEngine) (*Proxy, error) {
	addr, err := netip.ParseAddr(c.Address)
	if err != nil || !addr.Is4() || !addr.IsPrivate() || len(c.Password) < 12 || c.Key == "" || c.Key == "direct" || eng == nil || !eng.HasServer(c.Key) {
		return nil, errors.New("invalid sharing configuration")
	}
	listener, err := net.Listen("tcp4", net.JoinHostPort(c.Address, "8181"))
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	s := &http.Server{Handler: handler(ctx, c, eng, netip.PrefixFrom(addr, 24)), ReadHeaderTimeout: 8 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 32768}
	go func() { _ = s.Serve(listener) }()
	return &Proxy{s, cancel}, nil
}

func handler(ctx context.Context, c Config, eng engine.ProxyEngine, network netip.Prefix) http.Handler {
	token := "Basic " + base64.StdEncoding.EncodeToString([]byte("shield:"+c.Password))
	slots := make(chan struct{}, 64)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		peer, err := netip.ParseAddrPort(r.RemoteAddr)
		if err != nil || !network.Contains(peer.Addr()) {
			w.WriteHeader(403)
			return
		}
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Proxy-Authorization")), []byte(token)) != 1 {
			w.Header().Set("Proxy-Authenticate", `Basic realm="AvtoShield"`)
			w.WriteHeader(407)
			return
		}
		select {
		case slots <- struct{}{}:
			defer func() { <-slots }()
		default:
			w.WriteHeader(503)
			return
		}
		connect := r.Method == http.MethodConnect
		if !connect && r.URL.Scheme != "http" {
			w.WriteHeader(400)
			return
		}
		host := r.URL.Hostname()
		port := r.URL.Port()
		if port == "" && !connect {
			port = "80"
		}
		ip, _ := netip.ParseAddr(host)
		if host == "" || strings.EqualFold(host, "localhost") || (ip.IsValid() && (!ip.IsGlobalUnicast() || ip.IsPrivate())) || (port != "80" && port != "443") {
			w.WriteHeader(403)
			return
		}
		if !eng.HasServer(c.Key) || ctx.Err() != nil {
			w.WriteHeader(503)
			return
		}
		target := net.JoinHostPort(host, port)
		if !connect {
			r.Header.Del("Proxy-Authorization")
			r.Header.Del("Proxy-Connection")
			out := r.Clone(r.Context())
			out.RequestURI = ""
			tr := &http.Transport{DisableKeepAlives: true, ResponseHeaderTimeout: 20 * time.Second, DialContext: func(_ context.Context, _, _ string) (net.Conn, error) {
				return eng.Dial(ctx, c.Key, "tcp", target)
			}}
			resp, err := tr.RoundTrip(out)
			if err != nil {
				w.WriteHeader(502)
				return
			}
			defer resp.Body.Close()
			for k, v := range resp.Header {
				w.Header()[k] = v
			}
			w.WriteHeader(resp.StatusCode)
			_, _ = io.Copy(w, resp.Body)
			return
		}
		flow, stop := context.WithCancel(ctx)
		defer stop()
		remote, err := eng.Dial(flow, c.Key, "tcp", target)
		if err != nil {
			w.WriteHeader(502)
			return
		}
		defer remote.Close()
		local, buf, err := http.NewResponseController(w).Hijack()
		if err != nil {
			return
		}
		defer local.Close()
		closeBoth := func() { local.Close(); remote.Close() }
		detach := context.AfterFunc(flow, closeBoth)
		defer detach()
		if _, err = buf.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil || buf.Flush() != nil {
			return
		}
		go func() { _, _ = io.Copy(remote, buf.Reader); closeBoth() }()
		_, _ = io.Copy(local, remote)
	})
}
