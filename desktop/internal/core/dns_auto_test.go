package core

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

func buildMockDNSReply(query []byte, rcode uint16, answers [][]byte) []byte {
	resp := make([]byte, len(query))
	copy(resp, query)
	binary.BigEndian.PutUint16(resp[2:4], 0x8180|rcode) // QR=1, RD=1, RA=1
	binary.BigEndian.PutUint16(resp[6:8], uint16(len(answers)))
	for _, a := range answers {
		resp = append(resp, a...)
	}
	return resp
}

func makeMockARecord(ip [4]byte) []byte {
	rec := []byte{
		0xC0, 0x0C, // pointer to question name
		0x00, 0x01, // TYPE A
		0x00, 0x01, // CLASS IN
		0x00, 0x00, 0x00, 0x3C, // TTL 60
		0x00, 0x04, // RDLENGTH 4
		ip[0], ip[1], ip[2], ip[3],
	}
	return rec
}

func makeMockCNAMERecord() []byte {
	// CNAME pointing to "a" (label len 1, 'a', root 0) — not an A record.
	return []byte{
		0xC0, 0x0C,
		0x00, 0x05, // TYPE CNAME
		0x00, 0x01, // CLASS IN
		0x00, 0x00, 0x00, 0x3C,
		0x00, 0x03, // RDLENGTH 3
		0x01, 'a', 0x00,
	}
}

func startMockTCPDNS(t *testing.T, handler func(q []byte) []byte) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				var lenBuf [2]byte
				if _, err := io.ReadFull(conn, lenBuf[:]); err != nil {
					return
				}
				n := int(binary.BigEndian.Uint16(lenBuf[:]))
				q := make([]byte, n)
				if _, err := io.ReadFull(conn, q); err != nil {
					return
				}
				r := handler(q)
				if r == nil {
					return
				}
				frame := make([]byte, 2+len(r))
				binary.BigEndian.PutUint16(frame[0:2], uint16(len(r)))
				copy(frame[2:], r)
				_, _ = conn.Write(frame)
			}(c)
		}
	}()
	return "tcp://" + ln.Addr().String()
}

func TestBuildDNSCandidates(t *testing.T) {
	got := BuildDNSCandidates("", false)
	if len(got) == 0 || got[0] != "tcp://1.1.1.1" {
		t.Fatalf("empty userDNS -> %v, want tcp://1.1.1.1 first", got)
	}
	if got[len(got)-1] != "tcp://8.8.8.8" {
		t.Fatalf("expected 8.8.8.8 as last resort, got %v", got)
	}

	gotCustom := BuildDNSCandidates("tcp://9.9.9.9", false)
	if gotCustom[0] != "tcp://9.9.9.9" {
		t.Fatalf("custom DNS should be first: %v", gotCustom)
	}
	// Ensure deduplication preserves order.
	seen := map[string]bool{}
	for _, c := range gotCustom {
		if seen[c] {
			t.Fatalf("duplicate candidate %q in %v", c, gotCustom)
		}
		seen[c] = true
	}

	gotTCP := BuildDNSCandidates("udp://1.1.1.1", true)
	if gotTCP[0] != "tcp://1.1.1.1" {
		t.Fatalf("tcpOnly should rewrite udp://1.1.1.1 -> tcp://1.1.1.1, got %v", gotTCP)
	}
}

func TestSelectBestDNSFailover(t *testing.T) {
	nxSrv := startMockTCPDNS(t, func(q []byte) []byte {
		return buildMockDNSReply(q, 3, nil) // NXDOMAIN
	})
	cnameOnlySrv := startMockTCPDNS(t, func(q []byte) []byte {
		return buildMockDNSReply(q, 0, [][]byte{makeMockCNAMERecord()}) // NOERROR, no A record
	})
	goodSrv := startMockTCPDNS(t, func(q []byte) []byte {
		return buildMockDNSReply(q, 0, [][]byte{makeMockARecord([4]byte{1, 1, 1, 1})})
	})

	var logs []string
	picked := selectBestDNS(
		context.Background(),
		[]string{nxSrv, cnameOnlySrv, goodSrv},
		"",
		"cloudflare.com",
		500*time.Millisecond,
		func(f string, args ...any) { logs = append(logs, f) },
	)
	if picked != goodSrv {
		t.Fatalf("picked %q, want %q", picked, goodSrv)
	}
	if len(logs) == 0 || !strings.Contains(logs[len(logs)-1], "автопереключение") {
		t.Fatalf("expected failover log, got %v", logs)
	}
}

func TestSelectBestDNSAllFailKeepsFirst(t *testing.T) {
	bad1 := startMockTCPDNS(t, func(q []byte) []byte {
		return buildMockDNSReply(q, 2, nil) // SERVFAIL
	})
	bad2 := startMockTCPDNS(t, func(q []byte) []byte {
		return buildMockDNSReply(q, 0, nil) // empty NODATA
	})
	picked := selectBestDNS(
		context.Background(),
		[]string{bad1, bad2},
		"",
		"cloudflare.com",
		300*time.Millisecond,
		nil,
	)
	if picked != bad1 {
		t.Fatalf("all-fail should keep first candidate %q, got %q", bad1, picked)
	}
}

func TestValidateDNSAResponse(t *testing.T) {
	q, err := buildDNSQuery("cloudflare.com", 0x1234)
	if err != nil {
		t.Fatal(err)
	}
	okResp := buildMockDNSReply(q, 0, [][]byte{makeMockARecord([4]byte{104, 16, 132, 229})})
	if err := validateDNSAResponse(okResp, 0x1234); err != nil {
		t.Fatalf("valid A response rejected: %v", err)
	}
	if err := validateDNSAResponse(okResp, 0x9999); err == nil {
		t.Fatal("mismatched txID must fail")
	}
	cnameOnly := buildMockDNSReply(q, 0, [][]byte{makeMockCNAMERecord()})
	if err := validateDNSAResponse(cnameOnly, 0x1234); err == nil {
		t.Fatal("CNAME-only response without A record must fail")
	}
	nx := buildMockDNSReply(q, 3, nil)
	if err := validateDNSAResponse(nx, 0x1234); err == nil {
		t.Fatal("NXDOMAIN must fail")
	}
}
