package sharing

import (
	"avtoshield-core/pkg/engine"
	"context"
	"encoding/base64"
	"net/http/httptest"
	"net/netip"
	"testing"
)

type missing struct{ engine.ProxyEngine }

func (missing) HasServer(string) bool { return false }
func TestRejectsOutsideUnauthorizedAndUnavailable(t *testing.T) {
	h := handler(context.Background(), Config{Password: "sample", Key: "test"}, missing{}, netip.MustParsePrefix("192.168.10.0/24"))
	for _, tc := range []struct {
		peer   string
		auth   bool
		status int
	}{
		{"192.168.11.2:33", true, 403}, {"192.168.10.2:33", false, 407}, {"192.168.10.2:33", true, 503},
	} {
		req := httptest.NewRequest("CONNECT", "example.org:443", nil)
		req.RemoteAddr = tc.peer
		if tc.auth {
			req.Header.Set("Proxy-Authorization", "Basic "+base64.StdEncoding.EncodeToString([]byte("shield:sample")))
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != tc.status {
			t.Errorf("want %d got %d", tc.status, w.Code)
		}
	}
}
