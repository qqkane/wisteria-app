package core

import (
	"encoding/base64"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestWisteriaTOMLJitterPowAndClientKnobs(t *testing.T) {
	p := Profile{
		ID: "t-jp", Type: TWisteria, Host: "s.example", Port: 47823,
		Transport: "tls", TLSSNI: "cdn.example",
		ClientPriv: "PRIVKEYBASE64==",
		Fields: map[string]string{
			"pub":       "PUBKEYBASE64==",
			"jitter_us": "300",
			"pow":       "18",
		},
	}
	out, err := WisteriaTOMLWithClient(p, "127.0.0.1:2080", "", true, WisteriaClientOptions{
		DefaultPreset:  "stealth",
		QuietHealth:    true,
		TLSFingerprint: "edge_106",
		IntlsShaping:   true,
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		"quiet_health = true",
		`tls_fingerprint = "edge_106"`,
		"intls_shaping = true",
		"pow_difficulty       = 18",
		"jitter_micro_ms = 1",
	} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in:\n%s", want, out)
		}
	}
	if strings.Contains(out, "jitter_micro_ms = 300") {
		t.Fatalf("jitter_us leaked directly as milliseconds:\n%s", out)
	}

	p.Fields["jitter_us"] = "2500"
	out2, err := WisteriaTOML(p, "127.0.0.1:2080", "", false)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out2, "jitter_micro_ms = 3") {
		t.Errorf("2500us must ceiling-round to 3ms:\n%s", out2)
	}

	p.Fields["jitter_us"] = "0"
	out0, err := WisteriaTOML(p, "127.0.0.1:2080", "", false)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(out0, "jitter_micro_ms") {
		t.Errorf("zero jitter_us must be omitted:\n%s", out0)
	}

	if _, err := WisteriaTOMLWithClient(p, "127.0.0.1:2080", "", true, WisteriaClientOptions{
		TLSFingerprint: "invalid_browser",
	}); err == nil {
		t.Fatal("unknown tls_fingerprint must fail validation")
	}

	parsed, err := ParseWisteriaTOML(out2)
	if err != nil {
		t.Fatalf("round-trip ParseWisteriaTOML: %v", err)
	}
	if parsed.Fields["pow"] != "18" {
		t.Errorf("parsed pow = %q, want 18", parsed.Fields["pow"])
	}
	if parsed.Fields["jitter_us"] != "3000" {
		t.Errorf("parsed jitter_us = %q, want 3000", parsed.Fields["jitter_us"])
	}
}

func TestBundlePreservesObfAndPow(t *testing.T) {
	pub := base64.StdEncoding.EncodeToString(make([]byte, 32))
	rawJSON, err := json.Marshal(map[string]any{
		"v":       1,
		"name":    "bundle-obf",
		"lvl":     "stealth",
		"pow":     16,
		"obf":     map[string]string{"jitter_us": "450", "min_pad": "32"},
		"servers": []map[string]any{{"ep": "edge.example:443", "pub": pub, "transport": "tls", "tls_sni": "edge.example"}},
	})
	if err != nil {
		t.Fatal(err)
	}
	uri := "wisteria://" + base64.RawURLEncoding.EncodeToString(rawJSON)
	profiles, err := ParseWisteriaBundle(uri)
	if err != nil {
		t.Fatal(err)
	}
	if len(profiles) != 1 {
		t.Fatalf("got %d profiles, want 1", len(profiles))
	}
	if profiles[0].Fields["pow"] != "16" || profiles[0].Fields["jitter_us"] != "450" || profiles[0].Fields["min_pad"] != "32" {
		t.Fatalf("lost bundle fields: %+v", profiles[0].Fields)
	}
}

func TestTunConfigProcessPathBeforeHijackDNSAndRoutes(t *testing.T) {
	yes := true
	no := false
	conf, err := TunConfig(TunOptions{
		SocksAddr:       "127.0.0.1:2080",
		ServerIPs:       []string{"203.0.113.7"},
		CoreProcessPath: "/usr/bin/wisteria-client",
		UpstreamTCPOnly: true,
		DirectDomains:   []string{"corp.local"},
		DirectCIDRs:     []string{"10.20.0.0/16"},
		BlockDomains:    []string{"ads.example"},
		BlockCIDRs:      []string{"198.51.100.0/24"},
		ModernDNS:       true,
		NewDNSFormat:    &yes,
		EnableIPv6:      &yes,
	})
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(conf, &m); err != nil {
		t.Fatal(err)
	}
	in := m["inbounds"].([]any)[0].(map[string]any)
	addrs := in["address"].([]any)
	if len(addrs) != 2 || addrs[0] != "172.19.0.1/30" || addrs[1] != "fdfe:dcba:9876::1/126" {
		t.Fatalf("tun addresses = %v", addrs)
	}
	excl := in["route_exclude_address"].([]any)
	if len(excl) != 2 || excl[0] != "203.0.113.7/32" || excl[1] != "10.20.0.0/16" {
		t.Fatalf("route_exclude_address = %v", excl)
	}
	rules := m["route"].(map[string]any)["rules"].([]any)
	procIdx, hijackIdx := -1, -1
	for i, r := range rules {
		rm := r.(map[string]any)
		if _, ok := rm["process_path"]; ok && procIdx < 0 {
			procIdx = i
		}
		if rm["action"] == "hijack-dns" && hijackIdx < 0 {
			hijackIdx = i
		}
	}
	if procIdx < 0 || hijackIdx < 0 || procIdx >= hijackIdx {
		t.Fatalf("process_path (%d) must precede hijack-dns (%d)", procIdx, hijackIdx)
	}

	confNoV6, err := TunConfig(TunOptions{
		SocksAddr: "127.0.0.1:2080", ModernDNS: true, NewDNSFormat: &yes, EnableIPv6: &no,
	})
	if err != nil {
		t.Fatal(err)
	}
	var mNoV6 map[string]any
	_ = json.Unmarshal(confNoV6, &mNoV6)
	addrsNoV6 := mNoV6["inbounds"].([]any)[0].(map[string]any)["address"].([]any)
	if len(addrsNoV6) != 1 || addrsNoV6[0] != "172.19.0.1/30" {
		t.Fatalf("EnableIPv6=false addresses = %v", addrsNoV6)
	}
}

// TestTunConfigRobloxUDPBypass: high UDP ports (Roblox game servers,
// 49152-65535) must route direct, after the TCP-only reject block so
// TCP-only profiles keep their semantics.
func TestTunConfigRobloxUDPBypass(t *testing.T) {
	yes := true
	conf, err := TunConfig(TunOptions{
		SocksAddr:    "127.0.0.1:2080",
		ModernDNS:    true,
		NewDNSFormat: &yes,
		EnableIPv6:   &yes,
	})
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(conf, &m); err != nil {
		t.Fatal(err)
	}
	rules := m["route"].(map[string]any)["rules"].([]any)
	found := false
	for _, r := range rules {
		rm := r.(map[string]any)
		port, _ := rm["port_range"].([]any)
		netw, _ := rm["network"].([]any)
		if len(port) == 1 && port[0] == "49152:65535" && len(netw) == 1 && netw[0] == "udp" && rm["outbound"] == "direct" {
			found = true
		}
	}
	if !found {
		t.Fatalf("49152:65535/udp direct bypass rule missing from %v", rules)
	}

	// TCP-only profiles: the blanket UDP reject must still come first.
	confTCP, err := TunConfig(TunOptions{
		SocksAddr:       "127.0.0.1:2080",
		ModernDNS:       true,
		NewDNSFormat:    &yes,
		EnableIPv6:      &yes,
		UpstreamTCPOnly: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	var mTCP map[string]any
	if err := json.Unmarshal(confTCP, &mTCP); err != nil {
		t.Fatal(err)
	}
	rulesTCP := mTCP["route"].(map[string]any)["rules"].([]any)
	rejectIdx, bypassIdx := -1, -1
	for i, r := range rulesTCP {
		rm := r.(map[string]any)
		if rm["action"] == "reject" && rejectIdx < 0 {
			rejectIdx = i
		}
		if p, _ := rm["port_range"].([]any); len(p) == 1 && p[0] == "49152:65535" && bypassIdx < 0 {
			bypassIdx = i
		}
	}
	if rejectIdx < 0 || bypassIdx < 0 || rejectIdx > bypassIdx {
		t.Fatalf("TCP-only: reject (%d) must precede bypass (%d)", rejectIdx, bypassIdx)
	}
}

func TestSingBoxUnifiedTunConfig(t *testing.T) {
	yes := true
	p := Profile{
		ID: "u1", Type: TVLESS, Host: "v.example", Port: 443,
		Fields: map[string]string{
			"uuid":     "11111111-1111-1111-1111-111111111111",
			"security": "tls", "sni": "v.example", "transport": "ws", "path": "/ws",
		},
	}
	conf, err := SingBoxConfig(p, SingBoxOptions{
		MixedPort:      2080,
		Listen:         "127.0.0.1",
		BypassLAN:      true,
		DirectDomains:  []string{"direct.example"},
		DirectCIDRs:    []string{"10.88.0.0/16"},
		BlockDomains:   []string{"bad.example"},
		ModernActions:  true,
		NewDNSFormat:   true,
		TunEnabled:     true,
		TunStack:       "mixed",
		TunStrictRoute: true,
		ServerIPs:      []string{"203.0.113.55"},
		EnableIPv6:     &yes,
	})
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(conf, &m); err != nil {
		t.Fatal(err)
	}
	ins := m["inbounds"].([]any)
	if len(ins) != 2 || ins[0].(map[string]any)["type"] != "mixed" || ins[1].(map[string]any)["type"] != "tun" {
		t.Fatalf("inbounds = %v", ins)
	}
	if m["dns"].(map[string]any)["final"] != "remote" {
		t.Fatalf("dns.final = %v", m["dns"])
	}
	if sb := FindCore("sing-box"); sb != "" {
		cfgPath := filepath.Join(t.TempDir(), "unified.json")
		if err := os.WriteFile(cfgPath, conf, 0o600); err != nil {
			t.Fatal(err)
		}
		if out, err := exec.Command(sb, "check", "-c", cfgPath).CombinedOutput(); err != nil {
			t.Fatalf("sing-box check failed: %v\n%s", err, out)
		}
	}
}
