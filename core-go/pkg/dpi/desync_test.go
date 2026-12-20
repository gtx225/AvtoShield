package dpi

import (
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"testing"

	"avtoshield-core/pkg/sniff"
)

func makeClientHello(sni string) []byte {
	sb := []byte(sni)
	extBody := make([]byte, 5+len(sb))
	binary.BigEndian.PutUint16(extBody[0:2], uint16(3+len(sb)))
	extBody[2] = 0
	binary.BigEndian.PutUint16(extBody[3:5], uint16(len(sb)))
	copy(extBody[5:], sb)
	ext := make([]byte, 4+len(extBody))
	binary.BigEndian.PutUint16(ext[0:2], 0)
	binary.BigEndian.PutUint16(ext[2:4], uint16(len(extBody)))
	copy(ext[4:], extBody)

	body := make([]byte, 0, 64+len(ext))
	body = append(body, 0x03, 0x03)
	body = append(body, make([]byte, 32)...)
	body = append(body, 0, 0, 2, 0x13, 0x01, 1, 0)
	var el [2]byte
	binary.BigEndian.PutUint16(el[:], uint16(len(ext)))
	body = append(body, el[:]...)
	body = append(body, ext...)

	hs := make([]byte, 4+len(body))
	hs[0] = 1
	hs[1] = byte(len(body) >> 16)
	hs[2] = byte(len(body) >> 8)
	hs[3] = byte(len(body))
	copy(hs[4:], body)

	rec := make([]byte, 5+len(hs))
	rec[0], rec[1], rec[2] = 0x16, 0x03, 0x01
	binary.BigEndian.PutUint16(rec[3:5], uint16(len(hs)))
	copy(rec[5:], hs)
	return rec
}

func TestSplitTLSRecordPreservesPayload(t *testing.T) {
	raw := makeClientHello("www.youtube.com")
	info, ok := sniff.ParseTLSClientHello(raw)
	if !ok {
		t.Fatal("ClientHello parse failed")
	}
	frag, ok := SplitTLSRecord(raw, info.SNIStart-5+1)
	if !ok {
		t.Fatal("SplitTLSRecord failed")
	}
	if len(frag) != len(raw)+5 {
		t.Fatalf("got len %d, want %d", len(frag), len(raw)+5)
	}
	// Reassemble both TLS records and confirm exact byte equality with original handshake payload.
	l1 := int(binary.BigEndian.Uint16(frag[3:5]))
	r1 := frag[5 : 5+l1]
	r2Hdr := 5 + l1
	if frag[r2Hdr] != 0x16 || frag[r2Hdr+1] != 0x03 || frag[r2Hdr+2] != 0x01 {
		t.Fatalf("second record header invalid: %v", frag[r2Hdr:r2Hdr+5])
	}
	l2 := int(binary.BigEndian.Uint16(frag[r2Hdr+3 : r2Hdr+5]))
	r2 := frag[r2Hdr+5 : r2Hdr+5+l2]
	reassembled := append(append([]byte(nil), r1...), r2...)
	if !bytes.Equal(reassembled, raw[5:]) {
		t.Fatalf("reassembled payload mismatch")
	}
}

func TestStrategyStoreParentFallback(t *testing.T) {
	st := NewStrategyStore()
	st.Set("wifi:home", "googlevideo.com", "tlsrec-sni")
	got, ok := st.Get("wifi:home", "rr1---sn-xgux.googlevideo.com")
	if !ok || got != "tlsrec-sni" {
		t.Fatalf("got (%q, %v), want (tlsrec-sni, true)", got, ok)
	}
	if _, ok := st.Get("lte:mts", "rr1---sn-xgux.googlevideo.com"); ok {
		t.Fatalf("should not leak strategy across networks")
	}
}

func TestDesyncConnSplitOverPipe(t *testing.T) {
	raw := makeClientHello("www.youtube.com")
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	dc := WrapConn(c1, FindStrategy("split-sni"))
	go func() {
		_, _ = dc.Write(raw)
		_ = c1.Close()
	}()
	got, err := io.ReadAll(c2)
	if err != nil {
		t.Fatalf("read failed: %v", err)
	}
	if !bytes.Equal(got, raw) {
		t.Fatalf("split-sni corrupted bytes: got %d want %d", len(got), len(raw))
	}
}

func TestDesyncConnReassemblesFiveByteHeaderWrite(t *testing.T) {
	raw := makeClientHello("www.youtube.com")
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	dc := WrapConn(c1, FindStrategy("tlsrec-sni"))
	go func() {
		// Simulate BoringSSL/curl writing the 5-byte TLS record header separately.
		if _, err := dc.Write(raw[:5]); err != nil {
			t.Errorf("write header: %v", err)
		}
		if _, err := dc.Write(raw[5:]); err != nil {
			t.Errorf("write body: %v", err)
		}
		_ = c1.Close()
	}()
	got, err := io.ReadAll(c2)
	if err != nil {
		t.Fatalf("read failed: %v", err)
	}
	// tlsrec-sni splits the single TLS record into two records (+5 bytes overhead).
	if len(got) != len(raw)+5 {
		t.Fatalf("expected tlsrec fragmentation (+5 bytes): got %d want %d", len(got), len(raw)+5)
	}
	l1 := int(binary.BigEndian.Uint16(got[3:5]))
	r1 := got[5 : 5+l1]
	r2Hdr := 5 + l1
	l2 := int(binary.BigEndian.Uint16(got[r2Hdr+3 : r2Hdr+5]))
	r2 := got[r2Hdr+5 : r2Hdr+5+l2]
	if !bytes.Equal(append(append([]byte(nil), r1...), r2...), raw[5:]) {
		t.Fatalf("reassembled fragmented ClientHello mismatch")
	}
}
