package core

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// DefaultRemoteDNS is the primary remote resolver used when the user leaves
// remote_dns empty. Cloudflare over TCP avoids both UDP/53 spoofing on direct
// paths and Google DNS's empty CNAME replies seen for some CDNs (e.g. Roblox)
// from RU IP ranges, while staying a raw IPv4 literal (no bootstrap deadlock).
const (
	DefaultRemoteDNS     = "tcp://1.1.1.1"
	DefaultRemoteDNSHost = "1.1.1.1"

	dnsProbeDomain  = "cloudflare.com"
	dnsProbeTimeout = 2 * time.Second
)

// DefaultRemoteDNSPool is the ordered failover list probed when auto DNS is
// enabled (no_auto_dns == false). Google (8.8.8.8) stays as the last resort.
var DefaultRemoteDNSPool = []string{
	"tcp://1.1.1.1",
	"tcp://9.9.9.9",
	"tcp://1.0.0.1",
	"tcp://149.112.112.112",
	"tcp://8.8.8.8",
}

// BuildDNSCandidates returns a deduplicated ordered list starting with the
// user's configured resolver (if non-empty and not "local"), followed by the
// built-in failover pool.
func BuildDNSCandidates(userDNS string, tcpOnly bool) []string {
	out := make([]string, 0, len(DefaultRemoteDNSPool)+1)
	seen := map[string]struct{}{}
	add := func(raw string) {
		addr := strings.TrimSpace(raw)
		if addr == "" || strings.EqualFold(addr, "local") {
			return
		}
		if tcpOnly {
			addr = ensureTCPDNS(addr)
		}
		key := strings.ToLower(addr)
		if _, ok := seen[key]; ok {
			return
		}
		seen[key] = struct{}{}
		out = append(out, addr)
	}
	add(userDNS)
	for _, c := range DefaultRemoteDNSPool {
		add(c)
	}
	return out
}

// SelectBestRemoteDNS probes the candidate resolvers in order and returns the
// first one that answers a real IPv4 A record for cloudflare.com (rejecting
// NXDOMAIN, SERVFAIL, timeouts, and empty/SOA-only responses). When socksAddr
// is non-empty, probes are sent through that SOCKS5 endpoint so they verify
// the actual tunnel exit path. If every probe fails, returns the first
// candidate so startup is never blocked.
func SelectBestRemoteDNS(ctx context.Context, userDNS, socksAddr string, tcpOnly bool, logf func(string, ...any)) string {
	return selectBestDNS(ctx, BuildDNSCandidates(userDNS, tcpOnly), socksAddr, dnsProbeDomain, dnsProbeTimeout, logf)
}

func selectBestDNS(ctx context.Context, candidates []string, socksAddr, domain string, timeout time.Duration, logf func(string, ...any)) string {
	if len(candidates) == 0 {
		return DefaultRemoteDNS
	}
	for i, cand := range candidates {
		if ctx.Err() != nil {
			return candidates[0]
		}
		err := probeDNSResolver(ctx, cand, socksAddr, domain, timeout)
		if err == nil {
			if i > 0 && logf != nil {
				logf("DNS: %s недоступен или вернул пустой ответ — автопереключение на %s", candidates[0], cand)
			}
			return cand
		}
		if logf != nil {
			logf("DNS: проверка %s не прошла: %v", cand, err)
		}
	}
	if logf != nil {
		logf("DNS: ни один кандидат не ответил — оставляю %s", candidates[0])
	}
	return candidates[0]
}

// buildDNSQuery encodes a minimal RFC 1035 recursion-desired A query.
func buildDNSQuery(domain string, txID uint16) ([]byte, error) {
	domain = strings.TrimSuffix(strings.TrimSpace(domain), ".")
	if domain == "" {
		return nil, errors.New("empty domain")
	}
	buf := make([]byte, 12, 64)
	binary.BigEndian.PutUint16(buf[0:2], txID)
	binary.BigEndian.PutUint16(buf[2:4], 0x0100) // RD=1
	binary.BigEndian.PutUint16(buf[4:6], 1)      // QDCOUNT=1
	for _, label := range strings.Split(domain, ".") {
		if label == "" || len(label) > 63 {
			return nil, fmt.Errorf("invalid label %q", label)
		}
		buf = append(buf, byte(len(label)))
		buf = append(buf, label...)
	}
	buf = append(buf, 0)                      // root label
	buf = append(buf, 0, 1, 0, 1)             // QTYPE=A, QCLASS=IN
	return buf, nil
}

// skipDNSName advances past an RFC 1035 wire name (handling compression pointers).
func skipDNSName(msg []byte, off int) (int, error) {
	for steps := 0; steps < 128; steps++ {
		if off >= len(msg) {
			return 0, errors.New("truncated DNS name")
		}
		l := int(msg[off])
		if l == 0 {
			return off + 1, nil
		}
		if l&0xC0 == 0xC0 {
			if off+1 >= len(msg) {
				return 0, errors.New("truncated DNS pointer")
			}
			return off + 2, nil
		}
		if l&0xC0 != 0 {
			return 0, errors.New("invalid DNS label length")
		}
		off += 1 + l
	}
	return 0, errors.New("DNS name too deep")
}

// validateDNSAResponse returns nil only when msg is a NOERROR response with
// matching txID (if expectID != 0) containing at least one IPv4 A record
// (type=1, class=1, rdlength=4). Empty SOA-only answers are rejected.
func validateDNSAResponse(msg []byte, expectID uint16) error {
	if len(msg) < 12 {
		return errors.New("short DNS response")
	}
	if expectID != 0 && binary.BigEndian.Uint16(msg[0:2]) != expectID {
		return errors.New("DNS transaction id mismatch")
	}
	flags := binary.BigEndian.Uint16(msg[2:4])
	if flags&0x8000 == 0 {
		return errors.New("not a DNS response")
	}
	if rcode := flags & 0x000F; rcode != 0 {
		return fmt.Errorf("DNS rcode=%d", rcode)
	}
	qd := int(binary.BigEndian.Uint16(msg[4:6]))
	an := int(binary.BigEndian.Uint16(msg[6:8]))
	if an == 0 {
		return errors.New("no DNS answers")
	}
	off := 12
	for i := 0; i < qd; i++ {
		var err error
		off, err = skipDNSName(msg, off)
		if err != nil {
			return err
		}
		off += 4 // QTYPE + QCLASS
		if off > len(msg) {
			return errors.New("truncated DNS question")
		}
	}
	for i := 0; i < an; i++ {
		var err error
		off, err = skipDNSName(msg, off)
		if err != nil {
			return err
		}
		if off+10 > len(msg) {
			return errors.New("truncated DNS answer header")
		}
		rtype := binary.BigEndian.Uint16(msg[off : off+2])
		rclass := binary.BigEndian.Uint16(msg[off+2 : off+4])
		rdlen := int(binary.BigEndian.Uint16(msg[off+8 : off+10]))
		off += 10
		if off+rdlen > len(msg) {
			return errors.New("truncated DNS rdata")
		}
		if rtype == 1 && rclass == 1 && rdlen == 4 {
			return nil
		}
		off += rdlen
	}
	return errors.New("no IPv4 A record in DNS response")
}

func randomTxID() uint16 {
	var b [2]byte
	if _, err := rand.Read(b[:]); err == nil {
		id := binary.BigEndian.Uint16(b[:])
		if id != 0 {
			return id
		}
	}
	return 0x4242
}

// dialSOCKS5TCP performs a minimal RFC 1928 no-auth CONNECT handshake.
func dialSOCKS5TCP(ctx context.Context, socksAddr, targetAddr string, timeout time.Duration) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(targetAddr)
	if err != nil {
		return nil, err
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return nil, fmt.Errorf("invalid port %q", portStr)
	}
	d := net.Dialer{Timeout: timeout}
	conn, err := d.DialContext(ctx, "tcp", socksAddr)
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(timeout)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = conn.SetDeadline(deadline)

	// Greeting: VER=5, NMETHODS=1, NOAUTH=0
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		conn.Close()
		return nil, err
	}
	var greet [2]byte
	if _, err := io.ReadFull(conn, greet[:]); err != nil {
		conn.Close()
		return nil, err
	}
	if greet[0] != 5 || greet[1] != 0 {
		conn.Close()
		return nil, fmt.Errorf("socks5 auth rejected: %v", greet)
	}

	req := make([]byte, 0, 22)
	req = append(req, 5, 1, 0) // VER=5, CMD=CONNECT, RSV=0
	if ip := net.ParseIP(host); ip != nil {
		if ip4 := ip.To4(); ip4 != nil {
			req = append(req, 1) // ATYP=IPv4
			req = append(req, ip4...)
		} else {
			req = append(req, 4) // ATYP=IPv6
			req = append(req, ip.To16()...)
		}
	} else {
		if len(host) > 255 {
			conn.Close()
			return nil, errors.New("hostname too long")
		}
		req = append(req, 3, byte(len(host))) // ATYP=DOMAIN
		req = append(req, host...)
	}
	req = append(req, byte(port>>8), byte(port&0xFF))
	if _, err := conn.Write(req); err != nil {
		conn.Close()
		return nil, err
	}
	var hdr [4]byte
	if _, err := io.ReadFull(conn, hdr[:]); err != nil {
		conn.Close()
		return nil, err
	}
	if hdr[0] != 5 || hdr[1] != 0 {
		conn.Close()
		return nil, fmt.Errorf("socks5 connect failed: rep=%d", hdr[1])
	}
	var discard int
	switch hdr[3] {
	case 1:
		discard = 4 + 2
	case 4:
		discard = 16 + 2
	case 3:
		var l [1]byte
		if _, err := io.ReadFull(conn, l[:]); err != nil {
			conn.Close()
			return nil, err
		}
		discard = int(l[0]) + 2
	default:
		conn.Close()
		return nil, fmt.Errorf("socks5 bad atyp=%d", hdr[3])
	}
	if _, err := io.CopyN(io.Discard, conn, int64(discard)); err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

func probeDialTCP(ctx context.Context, socksAddr, targetAddr string, timeout time.Duration) (net.Conn, error) {
	if socksAddr != "" {
		return dialSOCKS5TCP(ctx, socksAddr, targetAddr, timeout)
	}
	d := net.Dialer{Timeout: timeout}
	return d.DialContext(ctx, "tcp", targetAddr)
}

func probeDNSStream(conn net.Conn, query []byte, txID uint16, deadline time.Time) error {
	_ = conn.SetDeadline(deadline)
	frame := make([]byte, 2+len(query))
	binary.BigEndian.PutUint16(frame[0:2], uint16(len(query)))
	copy(frame[2:], query)
	if _, err := conn.Write(frame); err != nil {
		return err
	}
	var lenBuf [2]byte
	if _, err := io.ReadFull(conn, lenBuf[:]); err != nil {
		return err
	}
	n := int(binary.BigEndian.Uint16(lenBuf[:]))
	if n < 12 || n > 65535 {
		return fmt.Errorf("invalid DNS TCP frame length %d", n)
	}
	resp := make([]byte, n)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return err
	}
	return validateDNSAResponse(resp, txID)
}

func probeDNSResolver(ctx context.Context, rawAddr, socksAddr, domain string, timeout time.Duration) error {
	u, err := parseDNSURL(rawAddr)
	if err != nil || u.Hostname() == "" {
		return fmt.Errorf("invalid DNS URL %q", rawAddr)
	}
	typ := strings.ToLower(u.Scheme)
	host := u.Hostname()
	port := u.Port()
	if port == "" {
		switch typ {
		case "tls":
			port = "853"
		case "https", "h3":
			port = "443"
		case "quic":
			port = "853"
		default:
			port = "53"
		}
	}
	addr := net.JoinHostPort(host, port)
	txID := randomTxID()
	query, err := buildDNSQuery(domain, txID)
	if err != nil {
		return err
	}
	pctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	deadline := time.Now().Add(timeout)
	if dl, ok := pctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}

	switch typ {
	case "tcp":
		conn, err := probeDialTCP(pctx, socksAddr, addr, timeout)
		if err != nil {
			return err
		}
		defer conn.Close()
		return probeDNSStream(conn, query, txID, deadline)
	case "tls":
		raw, err := probeDialTCP(pctx, socksAddr, addr, timeout)
		if err != nil {
			return err
		}
		_ = raw.SetDeadline(deadline)
		tconn := tls.Client(raw, &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12})
		defer tconn.Close()
		if err := tconn.HandshakeContext(pctx); err != nil {
			return err
		}
		return probeDNSStream(tconn, query, txID, deadline)
	case "https":
		path := u.Path
		if path == "" {
			path = "/dns-query"
		}
		dohURL := fmt.Sprintf("https://%s%s?dns=%s", addr, path, base64.RawURLEncoding.EncodeToString(query))
		tr := &http.Transport{
			DisableKeepAlives: true,
			DialContext: func(dctx context.Context, _, dialAddr string) (net.Conn, error) {
				return probeDialTCP(dctx, socksAddr, dialAddr, timeout)
			},
			TLSClientConfig: &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12},
		}
		defer tr.CloseIdleConnections()
		cli := &http.Client{Transport: tr, Timeout: timeout}
		req, err := http.NewRequestWithContext(pctx, http.MethodGet, dohURL, nil)
		if err != nil {
			return err
		}
		req.Header.Set("Accept", "application/dns-message")
		resp, err := cli.Do(req)
		if err != nil {
			return err
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return fmt.Errorf("DoH HTTP %d", resp.StatusCode)
		}
		body, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
		if err != nil {
			return err
		}
		return validateDNSAResponse(body, txID)
	case "udp", "":
		if socksAddr != "" {
			// Fall back to TCP check when probing through SOCKS5 proxy.
			conn, err := probeDialTCP(pctx, socksAddr, addr, timeout)
			if err != nil {
				return err
			}
			defer conn.Close()
			return probeDNSStream(conn, query, txID, deadline)
		}
		d := net.Dialer{Timeout: timeout}
		conn, err := d.DialContext(pctx, "udp", addr)
		if err != nil {
			return err
		}
		defer conn.Close()
		_ = conn.SetDeadline(deadline)
		if _, err := conn.Write(query); err != nil {
			return err
		}
		buf := make([]byte, 1500)
		n, err := conn.Read(buf)
		if err != nil {
			return err
		}
		return validateDNSAResponse(buf[:n], txID)
	default:
		// quic:// / h3:// — verify TCP reachability as a lightweight fallback check.
		conn, err := probeDialTCP(pctx, socksAddr, addr, timeout)
		if err != nil {
			return err
		}
		conn.Close()
		return nil
	}
}
