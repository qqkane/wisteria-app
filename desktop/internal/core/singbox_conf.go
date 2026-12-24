package core

// Renders a sing-box JSON config (one mixed inbound + one outbound) for the
// sing-box protocol family. Kept deliberately minimal and stable: plain
// tcp/ws/grpc/http transports, TLS and REALITY — the surface real share
// links actually use.

import (
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
)

// SingBoxOptions carries the settings that shape the generated config.
type SingBoxOptions struct {
	MixedPort     int
	Listen        string   // bind host for the mixed inbound, "" = 127.0.0.1
	LogLevel      string   // sing-box log level, "" = warn
	BypassLAN     bool     // private ranges go direct
	RemoteDNS     string   // resolver for the outbound server name, "" = system
	DirectDomains []string // user list: domains bypassing the tunnel
	DirectCIDRs   []string // user list: IPs/CIDRs bypassing the tunnel
	BlockDomains  []string // user list: blocked domains
	BlockCIDRs    []string // blocked IPs/CIDRs
	// ModernActions: sing-box >= 1.11 — block via {"action": "reject"}
	// because the "block" outbound was removed in 1.13.
	ModernActions bool
	// NewDNSFormat: sing-box >= 1.12 — typed DNS servers plus the
	// route.default_domain_resolver the newer engine requires.
	NewDNSFormat bool
	// Unified TUN mode: add tun-in directly to sing-box instead of a second
	// helper process (fixes Linux cap_net_admin /proc/<pid>/exe EACCES loops
	// and keeps native UDP for hy2/tuic/vless).
	TunEnabled     bool
	TunStack       string
	TunStrictRoute bool
	ServerIPs      []string
	EnableIPv6     *bool
}

func SingBoxConfig(p Profile, o SingBoxOptions) ([]byte, error) {
	if !SingBox(p.Type) {
		return nil, fmt.Errorf("профиль %q не относится к sing-box протоколам", p.ID)
	}
	out, err := singBoxOutbound(p)
	if err != nil {
		return nil, err
	}
	level := o.LogLevel
	if level == "" {
		level = "warn"
	}
	listen := o.Listen
	if listen == "" {
		listen = "127.0.0.1"
	}
	route := map[string]any{"final": "proxy"}
	var rules []any
	outbounds := []any{out, map[string]any{"type": "direct", "tag": "direct"}}
	inbounds := []any{map[string]any{
		"type":        "mixed",
		"tag":         "in",
		"listen":      listen,
		"listen_port": o.MixedPort,
	}}
	if o.TunEnabled {
		tunOpt := TunOptions{
			ServerIPs:   o.ServerIPs,
			DirectCIDRs: o.DirectCIDRs,
			ModernDNS:   o.ModernActions,
			Stack:       o.TunStack,
			StrictRoute: o.TunStrictRoute,
			EnableIPv6:  o.EnableIPv6,
		}
		inbounds = append(inbounds, buildTunInbound(tunOpt))
		route["auto_detect_interface"] = true
		if o.ModernActions {
			rules = append(rules,
				map[string]any{"action": "sniff"},
				map[string]any{"inbound": []string{"tun-in"}, "protocol": "dns", "action": "hijack-dns"},
				map[string]any{"inbound": []string{"tun-in"}, "port": 53, "action": "hijack-dns"},
			)
		} else {
			rules = append(rules, map[string]any{
				"inbound": []string{"tun-in"}, "protocol": "dns", "outbound": "dns-out",
			})
			outbounds = append(outbounds, map[string]any{"type": "dns", "tag": "dns-out"})
		}
		rules = append(rules, map[string]any{
			"ip_cidr": []string{"127.0.0.0/8", "::1/128"}, "outbound": "direct",
		})
		if serverCIDRs := normalizeIPCIDRs(o.ServerIPs); len(serverCIDRs) > 0 {
			rules = append(rules, map[string]any{"ip_cidr": serverCIDRs, "outbound": "direct"})
		}
	}
	if o.BypassLAN {
		rules = append(rules, map[string]any{"ip_is_private": true, "outbound": "direct"})
	}
	if len(o.DirectDomains) > 0 {
		rules = append(rules, map[string]any{"domain_suffix": o.DirectDomains, "outbound": "direct"})
	}
	if len(o.DirectCIDRs) > 0 {
		rules = append(rules, map[string]any{"ip_cidr": normalizeIPCIDRs(o.DirectCIDRs), "outbound": "direct"})
	}
	hasBlock := len(o.BlockDomains) > 0 || len(o.BlockCIDRs) > 0
	// blockRule carries the two spellings of "drop this": the removed
	// block outbound (<= 1.12) and the reject action (1.11+, mandatory
	// once the outbound itself is gone in 1.13).
	blockRule := func(match map[string]any) map[string]any {
		if o.ModernActions {
			match["action"] = "reject"
		} else {
			match["outbound"] = "block"
		}
		return match
	}
	if len(o.BlockDomains) > 0 {
		rules = append(rules, blockRule(map[string]any{"domain_suffix": o.BlockDomains}))
	}
	if len(o.BlockCIDRs) > 0 {
		rules = append(rules, blockRule(map[string]any{"ip_cidr": normalizeIPCIDRs(o.BlockCIDRs)}))
	}
	if o.TunEnabled {
		// Scope Roblox UDMUX bypass to 128.116.0.0/16 UDP 49152-65535 and
		// reject QUIC (UDP/443) + remaining IPv6 before final: proxy for full
		// parity with TunConfig and TUI.
		rules = append(rules, map[string]any{
			"network": []string{"udp"}, "ip_cidr": []string{"128.116.0.0/16"}, "port_range": []string{"49152:65535"}, "outbound": "direct",
		})
		rules = append(rules, blockRule(map[string]any{"network": []string{"udp"}, "port": []int{443}}))
		rules = append(rules, blockRule(map[string]any{"ip_version": 6}))
	}
	if len(rules) > 0 {
		route["rules"] = rules
	}
	if (hasBlock || o.TunEnabled) && !o.ModernActions {
		outbounds = append(outbounds, map[string]any{"type": "block", "tag": "block"})
	}
	cfg := map[string]any{
		"log":       map[string]any{"level": level, "timestamp": true},
		"inbounds":  inbounds,
		"outbounds": outbounds,
		"route":     route,
	}
	if o.NewDNSFormat {
		// 1.12+ typed servers. The "local" server is not optional: the
		// engine refuses to start without route.default_domain_resolver,
		// and a domain-based proxy server needs a resolver to dial at all.
		servers := []any{}
		if o.TunEnabled {
			remoteDNS := firstNonEmpty(o.RemoteDNS, DefaultRemoteDNS)
			remote, _ := buildSingBoxDNSServer("remote", remoteDNS, "proxy", true)
			servers = append(servers, remote, map[string]any{"type": "local", "tag": "local"})
			route["default_domain_resolver"] = "local"
			cfg["dns"] = map[string]any{"servers": servers, "final": "remote", "strategy": "ipv4_only"}
		} else {
			if o.RemoteDNS != "" {
				remote, _ := buildSingBoxDNSServer("remote", o.RemoteDNS, "", true)
				servers = append(servers, remote)
				route["default_domain_resolver"] = "remote"
			} else {
				route["default_domain_resolver"] = "local"
			}
			servers = append(servers, map[string]any{"type": "local", "tag": "local"})
			cfg["dns"] = map[string]any{"servers": servers}
		}
	} else if o.TunEnabled {
		remoteDNS := firstNonEmpty(o.RemoteDNS, DefaultRemoteDNS)
		cfg["dns"] = map[string]any{
			"servers":  []any{map[string]any{"tag": "remote", "address": remoteDNS, "detour": "proxy"}},
			"strategy": "ipv4_only",
		}
	} else if o.RemoteDNS != "" {
		// Resolve the outbound SERVER's own domain through the chosen DNS.
		// NO route.default_domain_resolver here: that key only exists from
		// sing-box 1.12, and 1.11 FATALs on the unknown field (reproduced
		// with 1.11.0: "unknown field default_domain_resolver"). Legacy
		// dns.servers[].address is still consulted for outbound names.
		cfg["dns"] = map[string]any{
			"servers": []any{map[string]any{"tag": "remote", "address": o.RemoteDNS}},
		}
	}
	return json.MarshalIndent(cfg, "", "  ")
}

type sob map[string]any

func singBoxOutbound(p Profile) (sob, error) {
	f := p.Fields
	o := sob{"tag": "proxy", "server": p.Host, "server_port": p.Port}
	switch p.Type {
	case TSS:
		o["type"] = "shadowsocks"
		o["method"] = f["method"]
		o["password"] = f["password"]
	case TVMess:
		o["type"] = "vmess"
		o["uuid"] = f["uuid"]
		o["security"] = firstNonEmpty(f["security"], "auto")
		aid, _ := strconv.Atoi(firstNonEmpty(f["alter_id"], "0"))
		o["alter_id"] = aid
		applyTLS(o, f, false)
		if f["tls"] == "1" {
			markTLS(o, f)
		}
		applyTransport(o, f)
	case TVLESS:
		o["type"] = "vless"
		o["uuid"] = f["uuid"]
		if flow := f["flow"]; flow != "" {
			o["flow"] = flow
		}
		applyTLS(o, f, false)
		applyTransport(o, f)
	case TTrojan:
		o["type"] = "trojan"
		o["password"] = f["password"]
		applyTLS(o, f, true) // trojan is always TLS
		applyTransport(o, f)
	case THysteria2:
		o["type"] = "hysteria2"
		o["password"] = f["password"]
		if f["obfs"] != "" {
			o["obfs"] = sob{"type": f["obfs"], "password": f["obfs_password"]}
		}
		applyTLS(o, f, true) // hysteria2 is always TLS
	case TTuic:
		o["type"] = "tuic"
		o["uuid"] = f["uuid"]
		o["password"] = f["password"]
		o["congestion_control"] = firstNonEmpty(f["congestion_control"], "bbr")
		o["udp_relay_mode"] = firstNonEmpty(f["udp_relay_mode"], "native")
		applyTLS(o, f, true) // tuic is always TLS
	default:
		return nil, fmt.Errorf("неподдерживаемый тип %q", p.Type)
	}
	if strings.TrimSpace(strconv.Quote(fmt.Sprint(o["server"]))) == `""` {
		return nil, fmt.Errorf("пустой адрес сервера")
	}
	return o, nil
}

// applyTLS adds the tls block when the link says TLS (security=tls/reality,
// REALITY params present). force marks protocols that are always TLS
// (trojan, hysteria2, tuic) even when the link carries no explicit marker.
func applyTLS(o sob, f map[string]string, force bool) {
	sec := f["security"]
	tlsOn := force || sec == "tls" || sec == "reality" || f["public_key"] != ""
	if !tlsOn {
		return
	}
	markTLS(o, f)
	if sec == "reality" || f["public_key"] != "" {
		t := o["tls"].(sob)
		t["reality"] = sob{
			"enabled":    true,
			"public_key": f["public_key"],
			"short_id":   f["short_id"],
		}
	}
}

// markTLS installs the base tls block (server_name/alpn/insecure/utls).
func markTLS(o sob, f map[string]string) {
	t, ok := o["tls"].(sob)
	if !ok {
		t = sob{"enabled": true}
	}
	if sni := f["sni"]; sni != "" && t["server_name"] == nil {
		t["server_name"] = sni
	}
	if alpn := f["alpn"]; alpn != "" && t["alpn"] == nil {
		t["alpn"] = strings.Split(alpn, ",")
	}
	if f["insecure"] == "1" || f["allowInsecure"] == "1" {
		t["insecure"] = true
	}
	if fp := f["fingerprint"]; fp != "" && t["utls"] == nil {
		t["utls"] = sob{"enabled": true, "fingerprint": fp}
	}
	o["tls"] = t
}

func applyTransport(o sob, f map[string]string) {
	switch f["transport"] {
	case "ws":
		tr := sob{"type": "ws"}
		if p := f["path"]; p != "" {
			tr["path"] = p
		}
		if h := f["ws_host"]; h != "" {
			tr["headers"] = sob{"Host": h}
		}
		o["transport"] = tr
	case "httpupgrade":
		tr := sob{"type": "httpupgrade"}
		if p := f["path"]; p != "" {
			tr["path"] = p
		}
		if h := f["ws_host"]; h != "" {
			tr["host"] = h
		}
		o["transport"] = tr
	case "grpc":
		tr := sob{"type": "grpc"}
		if sn := f["service_name"]; sn != "" {
			tr["service_name"] = sn
		}
		o["transport"] = tr
	case "http", "h2":
		tr := sob{"type": "http"}
		if p := f["path"]; p != "" {
			tr["path"] = p
		}
		if h := f["ws_host"]; h != "" {
			tr["host"] = []string{h}
		}
		o["transport"] = tr
	}
}
