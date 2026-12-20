package sniff

import (
	"bytes"
	"encoding/binary"
	"strings"
)

// ClientHelloInfo holds the parsed SNI and exact byte offsets inside a TLS ClientHello packet.
type ClientHelloInfo struct {
	ServerName string
	SNIStart   int // byte offset of first character of SNI inside the raw TLS record
	SNILen     int
	MidSLD     int // byte offset right inside the middle of the second-level domain
}

// ParseTLSClientHello inspects a raw TLS record buffer and extracts SNI and split offsets.
// Returns (info, true) if buf contains a valid TLS ClientHello with an SNI extension.
func ParseTLSClientHello(buf []byte) (ClientHelloInfo, bool) {
	// TLS record header: 5 bytes (type=0x16 Handshake, version=0x03xx, length uint16)
	if len(buf) < 43 || buf[0] != 0x16 || buf[1] != 0x03 {
		return ClientHelloInfo{}, false
	}
	recLen := int(binary.BigEndian.Uint16(buf[3:5]))
	end := 5 + recLen
	if end > len(buf) {
		end = len(buf)
	}
	if buf[5] != 0x01 { // HandshakeType ClientHello
		return ClientHelloInfo{}, false
	}
	pos := 9 // 5 record + 1 type + 3 len
	if pos+34 > end {
		return ClientHelloInfo{}, false
	}
	pos += 2 + 32 // legacy_version + random

	// Session ID
	if pos+1 > end {
		return ClientHelloInfo{}, false
	}
	sidLen := int(buf[pos])
	pos += 1 + sidLen
	if pos+2 > end {
		return ClientHelloInfo{}, false
	}

	// Cipher Suites
	csLen := int(binary.BigEndian.Uint16(buf[pos : pos+2]))
	pos += 2 + csLen
	if pos+1 > end {
		return ClientHelloInfo{}, false
	}

	// Compression Methods
	cmLen := int(buf[pos])
	pos += 1 + cmLen
	if pos+2 > end {
		return ClientHelloInfo{}, false
	}

	// Extensions
	extTotalLen := int(binary.BigEndian.Uint16(buf[pos : pos+2]))
	pos += 2
	extEnd := pos + extTotalLen
	if extEnd > end {
		extEnd = end
	}

	for pos+4 <= extEnd {
		extType := binary.BigEndian.Uint16(buf[pos : pos+2])
		extLen := int(binary.BigEndian.Uint16(buf[pos+2 : pos+4]))
		pos += 4
		if pos+extLen > extEnd {
			return ClientHelloInfo{}, false
		}
		if extType == 0x0000 { // server_name
			if extLen < 5 {
				return ClientHelloInfo{}, false
			}
			listLen := int(binary.BigEndian.Uint16(buf[pos : pos+2]))
			lp := pos + 2
			listEnd := lp + listLen
			if listEnd > pos+extLen {
				listEnd = pos + extLen
			}
			for lp+3 <= listEnd {
				nameType := buf[lp]
				nameLen := int(binary.BigEndian.Uint16(buf[lp+1 : lp+3]))
				lp += 3
				if lp+nameLen > listEnd {
					return ClientHelloInfo{}, false
				}
				if nameType == 0x00 && nameLen > 0 {
					host := strings.ToLower(string(buf[lp : lp+nameLen]))
					return ClientHelloInfo{
						ServerName: host,
						SNIStart:   lp,
						SNILen:     nameLen,
						MidSLD:     lp + midSLDOffset(host),
					}, true
				}
				lp += nameLen
			}
		}
		pos += extLen
	}
	return ClientHelloInfo{}, false
}

// midSLDOffset returns the byte offset into host positioned inside the middle of the second-level domain.
func midSLDOffset(host string) int {
	parts := strings.Split(host, ".")
	if len(parts) < 2 {
		return len(host) / 2
	}
	sldIdx := len(parts) - 2
	offset := 0
	for i := 0; i < sldIdx; i++ {
		offset += len(parts[i]) + 1
	}
	sldLen := len(parts[sldIdx])
	if sldLen <= 1 {
		return offset
	}
	return offset + sldLen/2
}

// ParseHTTPHost extracts the Host header (without port) from a plaintext HTTP request.
func ParseHTTPHost(buf []byte) (string, bool) {
	if len(buf) < 16 {
		return "", false
	}
	// Quick HTTP method prefix check
	prefixes := [][]byte{[]byte("GET "), []byte("POST "), []byte("HEAD "), []byte("PUT "), []byte("DELETE "), []byte("PATCH "), []byte("OPTIONS "), []byte("CONNECT ")}
	matched := false
	for _, p := range prefixes {
		if bytes.HasPrefix(buf, p) {
			matched = true
			break
		}
	}
	if !matched {
		return "", false
	}
	lines := bytes.Split(buf, []byte("\r\n"))
	for _, line := range lines[1:] {
		if len(line) == 0 {
			break
		}
		if len(line) > 5 && bytes.EqualFold(line[:5], []byte("host:")) {
			h := strings.TrimSpace(string(line[5:]))
			if i := strings.IndexByte(h, ':'); i >= 0 && !strings.HasPrefix(h, "[") {
				h = h[:i]
			}
			h = strings.ToLower(strings.TrimSuffix(h, "."))
			return h, h != ""
		}
	}
	return "", false
}

// ParseDNSQueryName parses the first question domain name and query type from a DNS wire message.
func ParseDNSQueryName(msg []byte) (name string, qtype uint16, ok bool) {
	if len(msg) < 12 {
		return "", 0, false
	}
	qdcount := binary.BigEndian.Uint16(msg[4:6])
	if qdcount == 0 {
		return "", 0, false
	}
	pos := 12
	var labels []string
	for {
		if pos >= len(msg) {
			return "", 0, false
		}
		l := int(msg[pos])
		pos++
		if l == 0 {
			break
		}
		if l&0xC0 != 0 || pos+l > len(msg) {
			return "", 0, false
		}
		labels = append(labels, strings.ToLower(string(msg[pos:pos+l])))
		pos += l
	}
	if pos+4 > len(msg) {
		return "", 0, false
	}
	qtype = binary.BigEndian.Uint16(msg[pos : pos+2])
	return strings.Join(labels, "."), qtype, len(labels) > 0
}

// ExtractDNSAnswerIPs extracts IPv4/IPv6 answers from a DNS response wire message (for IP -> domain cache).
func ExtractDNSAnswerIPs(msg []byte) (queryDomain string, ips []string) {
	if len(msg) < 12 {
		return "", nil
	}
	qdcount := int(binary.BigEndian.Uint16(msg[4:6]))
	ancount := int(binary.BigEndian.Uint16(msg[6:8]))
	pos := 12
	for i := 0; i < qdcount; i++ {
		name, end := readDNSName(msg, pos)
		if end < 0 || end+4 > len(msg) {
			return "", nil
		}
		if i == 0 {
			queryDomain = name
		}
		pos = end + 4
	}
	for i := 0; i < ancount; i++ {
		_, end := readDNSName(msg, pos)
		if end < 0 || end+10 > len(msg) {
			return queryDomain, ips
		}
		rtype := binary.BigEndian.Uint16(msg[end : end+2])
		rdlen := int(binary.BigEndian.Uint16(msg[end+8 : end+10]))
		rdataStart := end + 10
		if rdataStart+rdlen > len(msg) {
			return queryDomain, ips
		}
		if rtype == 1 && rdlen == 4 { // A
			b := msg[rdataStart : rdataStart+4]
			ips = append(ips, ipv4String(b))
		}
		pos = rdataStart + rdlen
	}
	return queryDomain, ips
}

func readDNSName(msg []byte, pos int) (string, int) {
	var labels []string
	jumped := false
	endPos := -1
	for steps := 0; steps < 64 && pos < len(msg); steps++ {
		l := int(msg[pos])
		if l == 0 {
			if !jumped {
				endPos = pos + 1
			}
			return strings.Join(labels, "."), endPos
		}
		if l&0xC0 == 0xC0 {
			if pos+1 >= len(msg) {
				return "", -1
			}
			ptr := int(binary.BigEndian.Uint16(msg[pos:pos+2]) & 0x3FFF)
			if !jumped {
				endPos = pos + 2
				jumped = true
			}
			pos = ptr
			continue
		}
		pos++
		if pos+l > len(msg) {
			return "", -1
		}
		labels = append(labels, strings.ToLower(string(msg[pos:pos+l])))
		pos += l
	}
	return "", -1
}

func ipv4String(b []byte) string {
	return itoa(int(b[0])) + "." + itoa(int(b[1])) + "." + itoa(int(b[2])) + "." + itoa(int(b[3]))
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var buf [4]byte
	i := len(buf)
	for n > 0 {
		i--
		buf[i] = byte('0' + n%10)
		n /= 10
	}
	return string(buf[i:])
}

// IsRussianDomain identifies RU/whitelist-likely domains for smart Split-DNS.
func IsRussianDomain(domain string) bool {
	d := strings.ToLower(strings.TrimSuffix(domain, "."))
	if d == "" {
		return false
	}
	suffixes := []string{
		".ru", ".su", ".rf", ".xn--p1ai", ".moscow", ".tatar", ".spb.ru",
		"vk.com", "vk.me", "vkvideo.ru", "userapi.com", "vk-portal.net",
		"yandex.net", "yandex.com", "ya.ru", "yastatic.net", "kinopoisk.ru",
		"mail.ru", "max.ru", "gosuslugi.ru", "sberbank.ru", "tbank.ru", "ozon.ru", "wildberries.ru",
	}
	for _, s := range suffixes {
		if strings.HasPrefix(s, ".") {
			if strings.HasSuffix(d, s) {
				return true
			}
		} else if d == s || strings.HasSuffix(d, "."+s) {
			return true
		}
	}
	return false
}
