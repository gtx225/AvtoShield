package sniff

import (
	"encoding/binary"
	"testing"
)

func buildFakeClientHello(sni string) []byte {
	sniBytes := []byte(sni)
	// server_name extension body: list_len(2) + type(1) + name_len(2) + name
	extBody := make([]byte, 5+len(sniBytes))
	binary.BigEndian.PutUint16(extBody[0:2], uint16(3+len(sniBytes)))
	extBody[2] = 0x00
	binary.BigEndian.PutUint16(extBody[3:5], uint16(len(sniBytes)))
	copy(extBody[5:], sniBytes)

	// extension header: type(2) + len(2) + body
	ext := make([]byte, 4+len(extBody))
	binary.BigEndian.PutUint16(ext[0:2], 0x0000)
	binary.BigEndian.PutUint16(ext[2:4], uint16(len(extBody)))
	copy(ext[4:], extBody)

	// handshake body: legacy_version(2) + random(32) + sid_len(1) + cs_len(2) + cs(2) + cm_len(1) + cm(1) + ext_len(2) + ext
	body := make([]byte, 0, 64+len(ext))
	body = append(body, 0x03, 0x03)
	body = append(body, make([]byte, 32)...)
	body = append(body, 0x00)
	body = append(body, 0x00, 0x02, 0x13, 0x01)
	body = append(body, 0x01, 0x00)
	var extLen [2]byte
	binary.BigEndian.PutUint16(extLen[:], uint16(len(ext)))
	body = append(body, extLen[:]...)
	body = append(body, ext...)

	// handshake header: type=0x01 + uint24 len
	hs := make([]byte, 4+len(body))
	hs[0] = 0x01
	hs[1] = byte(len(body) >> 16)
	hs[2] = byte(len(body) >> 8)
	hs[3] = byte(len(body))
	copy(hs[4:], body)

	// record header: type=0x16, version=0x0301, len
	rec := make([]byte, 5+len(hs))
	rec[0], rec[1], rec[2] = 0x16, 0x03, 0x01
	binary.BigEndian.PutUint16(rec[3:5], uint16(len(hs)))
	copy(rec[5:], hs)
	return rec
}

func TestParseTLSClientHello(t *testing.T) {
	raw := buildFakeClientHello("www.YouTube.com")
	info, ok := ParseTLSClientHello(raw)
	if !ok {
		t.Fatalf("expected valid ClientHello")
	}
	if info.ServerName != "www.youtube.com" {
		t.Fatalf("got SNI %q, want www.youtube.com", info.ServerName)
	}
	if string(raw[info.SNIStart:info.SNIStart+info.SNILen]) != "www.YouTube.com" {
		t.Fatalf("SNI offset mismatch: %q", string(raw[info.SNIStart:info.SNIStart+info.SNILen]))
	}
	// midSLD should fall inside "YouTube"
	midChar := string(raw[info.MidSLD : info.MidSLD+1])
	if info.MidSLD <= info.SNIStart+4 || info.MidSLD >= info.SNIStart+11 {
		t.Fatalf("MidSLD out of expected range: pos=%d start=%d char=%q", info.MidSLD, info.SNIStart, midChar)
	}
}

func TestParseHTTPHost(t *testing.T) {
	req := []byte("GET /index.html HTTP/1.1\r\nHost: Gemini.Google.com:443\r\nUser-Agent: test\r\n\r\n")
	host, ok := ParseHTTPHost(req)
	if !ok || host != "gemini.google.com" {
		t.Fatalf("got (%q, %v), want (gemini.google.com, true)", host, ok)
	}
}

func TestParseDNSQueryAndAnswer(t *testing.T) {
	// DNS query for "vk.com" A record
	q := []byte{
		0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
		2, 'v', 'k', 3, 'c', 'o', 'm', 0,
		0x00, 0x01, 0x00, 0x01,
	}
	name, qtype, ok := ParseDNSQueryName(q)
	if !ok || name != "vk.com" || qtype != 1 {
		t.Fatalf("got (%q, %d, %v), want (vk.com, 1, true)", name, qtype, ok)
	}

	// Build DNS response with compression pointer to offset 12 and A record 87.240.132.72
	resp := append([]byte(nil), q...)
	binary.BigEndian.PutUint16(resp[2:4], 0x8180)
	binary.BigEndian.PutUint16(resp[6:8], 1)
	resp = append(resp,
		0xC0, 0x0C, // ptr -> offset 12 ("vk.com")
		0x00, 0x01, // A
		0x00, 0x01, // IN
		0x00, 0x00, 0x00, 0x3C, // TTL 60
		0x00, 0x04, // rdlen 4
		87, 240, 132, 72,
	)
	dom, ips := ExtractDNSAnswerIPs(resp)
	if dom != "vk.com" || len(ips) != 1 || ips[0] != "87.240.132.72" {
		t.Fatalf("got dom=%q ips=%v", dom, ips)
	}
}

func TestIsRussianDomain(t *testing.T) {
	yes := []string{"vk.com", "m.vk.com", "gosuslugi.ru", "ya.ru", "max.ru", "cdn.userapi.com", "test.xn--p1ai"}
	no := []string{"www.youtube.com", "gemini.google.com", "discord.com", "api.openai.com"}
	for _, d := range yes {
		if !IsRussianDomain(d) {
			t.Errorf("expected Russian domain: %s", d)
		}
	}
	for _, d := range no {
		if IsRussianDomain(d) {
			t.Errorf("expected non-Russian domain: %s", d)
		}
	}
}
