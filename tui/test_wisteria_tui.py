#!/usr/bin/env python3
"""Regression & headless UI smoke tests for tui/wisteria."""

import base64
import curses
import importlib.machinery
import importlib.util
import json
import os
import pty
import select
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TUI_PATH = Path(__file__).resolve().parent / "wisteria"
SINGBOX_BIN = Path.home() / ".config" / "wisteria-desktop" / "bin" / "sing-box"


def load_tui_module():
    loader = importlib.machinery.SourceFileLoader("wisteria_tui_mod", str(TUI_PATH))
    spec = importlib.util.spec_from_loader("wisteria_tui_mod", loader)
    mod = importlib.util.module_from_spec(spec)
    sys.modules["wisteria_tui_mod"] = mod
    loader.exec_module(mod)
    return mod


wmod = load_tui_module()


class TestWisteriaTUICoreFixes(unittest.TestCase):
    def test_wisteria_toml_jitter_pow_and_client_knobs(self):
        priv = base64.b64encode(b"A" * 32).decode()
        pub = base64.b64encode(b"B" * 32).decode()
        prof = {
            "id": "p1",
            "type": "wisteria",
            "host": "s.example",
            "port": 443,
            "transport": "tls",
            "tls_sni": "cdn.example",
            "client_priv": priv,
            "fields": {
                "pub": pub,
                "jitter_us": "300",
                "pow": "18",
            },
        }
        toml = wmod.wisteria_toml(
            prof, "127.0.0.1:2080", True, "stealth",
            client_opts={
                "quiet_health": True,
                "tls_fingerprint": "edge_106",
                "intls_shaping": True,
            },
        )
        self.assertIn("quiet_health = true", toml)
        self.assertIn('tls_fingerprint = "edge_106"', toml)
        self.assertIn("intls_shaping = true", toml)
        self.assertIn("pow_difficulty       = 18", toml)
        self.assertIn("jitter_micro_ms = 1", toml)
        self.assertNotIn("jitter_micro_ms = 300", toml)

        prof["fields"]["jitter_us"] = "2500"
        toml2 = wmod.wisteria_toml(prof, "127.0.0.1:2080", False, "stealth")
        self.assertIn("jitter_micro_ms = 3", toml2)

        with self.assertRaises(ValueError):
            wmod.wisteria_toml(prof, "127.0.0.1:2080", True, "stealth",
                               client_opts={"tls_fingerprint": "chrome_bogus"})

        self.assertIn("firefox_148_nopq", wmod.KNOWN_TLS_FINGERPRINTS)
        toml_npq = wmod.wisteria_toml(prof, "127.0.0.1:2080", True, "stealth",
                                      client_opts={"tls_fingerprint": "firefox_148_nopq"})
        self.assertIn('tls_fingerprint = "firefox_148_nopq"', toml_npq)

    def test_parse_bundle_preserves_lvl_obf_pow(self):
        pub = base64.b64encode(b"C" * 32).decode()
        payload = {
            "v": 1,
            "name": "bnd",
            "lvl": "stealth",
            "pow": 17,
            "obf": {"jitter_us": "450", "min_pad": "64"},
            "servers": [{"ep": "edge.example:443", "pub": pub, "transport": "tls"}],
        }
        uri = "wisteria://" + base64.urlsafe_b64encode(json.dumps(payload).encode()).decode().rstrip("=")
        out = wmod.parse_wisteria_bundle(uri)
        self.assertEqual(len(out), 1)
        f = out[0]["fields"]
        self.assertEqual(f.get("preset"), "stealth")
        self.assertEqual(f.get("pow"), "17")
        self.assertEqual(f.get("jitter_us"), "450")
        self.assertEqual(f.get("min_pad"), "64")

    def test_parse_dns_url_preserves_path(self):
        typ, host, port, path = wmod.parse_dns_url("https://dns.example:8443/custom-dns")
        self.assertEqual((typ, host, port, path), ("https", "dns.example", 8443, "/custom-dns"))
        srv = wmod._build_dns_server("remote", "https://dns.example/dns-query", detour="proxy", new_format=True, tcp_only=True)
        self.assertEqual(srv["type"], "https")
        self.assertEqual(srv["path"], "/dns-query")
        self.assertEqual(srv["detour"], "proxy")
        self.assertEqual(srv["domain_resolver"], "local")

        # Bare IPv6 DNS literals must not raise ValueError in urlparse.
        self.assertEqual(wmod.parse_dns_url("2001:4860:4860::8888"), ("udp", "2001:4860:4860::8888", None, ""))
        self.assertEqual(wmod.parse_dns_url("[2001:4860:4860::8888]:53"), ("udp", "2001:4860:4860::8888", 53, ""))
        v6_srv = wmod._build_dns_server("remote", "2001:4860:4860::8888", detour="proxy", new_format=True)
        self.assertEqual(v6_srv["server"], "2001:4860:4860::8888")
        self.assertNotIn("domain_resolver", v6_srv)

    def test_getcap_effective_requires_e_bit(self):
        self.assertTrue(wmod._getcap_has_effective_net_admin("/bin/sing-box cap_net_admin=ep\n"))
        self.assertTrue(wmod._getcap_has_effective_net_admin("/bin/sing-box cap_net_admin+ep\n"))
        self.assertFalse(wmod._getcap_has_effective_net_admin("/bin/sing-box cap_net_admin=p\n"))
        self.assertFalse(wmod._getcap_has_effective_net_admin("/bin/sing-box cap_net_admin=ip\n"))

    def test_tun_config_symlink_rule_order_ipv6_multi_endpoints_and_routes(self):
        if not SINGBOX_BIN.is_file():
            self.skipTest("sing-box binary not present")
        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            real_core = td_p / "wisteria-real"
            real_core.write_text("#!/bin/sh\n", encoding="utf-8")
            sym_core = td_p / "wisteria-link"
            sym_core.symlink_to(real_core)
            prof = {
                "id": "t1",
                "type": "wisteria",
                "host": "203.0.113.10",
                "port": 443,
                "fields": {"servers": "203.0.113.10:443, 198.51.100.20:443"},
            }
            settings = {
                "local_port": 2080,
                "tun_stack": "mixed",
                "tun_strict_route": True,
                "bypass_lan": True,
                "route_direct": "corp.local\n10.30.0.0/16",
                "route_block": "ads.example\n198.51.100.0/24",
                "remote_dns": "https://dns.google/dns-query",
            }
            cfg = wmod.tun_config(prof, settings, SINGBOX_BIN, sym_core, enable_ipv6=True)
            inb = cfg["inbounds"][0]
            self.assertEqual(inb["address"], ["172.19.0.1/30", "fdfe:dcba:9876::1/126"])
            self.assertIn("203.0.113.10/32", inb["route_exclude_address"])
            self.assertIn("198.51.100.20/32", inb["route_exclude_address"])
            self.assertIn("10.30.0.0/16", inb["route_exclude_address"])

            rules = cfg["route"]["rules"]
            proc_idx = next(i for i, r in enumerate(rules) if "process_path" in r)
            hijack_idx = next(i for i, r in enumerate(rules) if r.get("action") == "hijack-dns")
            self.assertLess(proc_idx, hijack_idx)
            self.assertEqual(rules[proc_idx]["process_path"], [str(real_core.resolve())])
            self.assertEqual(cfg["dns"]["strategy"], "ipv4_only")
            self.assertEqual(rules[-1], {"ip_version": 6, "action": "reject"})

            # Default remote_dns (when omitted) must be tcp://1.1.1.1 to work with pre-v3.0 servers.
            settings_def = {k: v for k, v in settings.items() if k != "remote_dns"}
            cfg_def = wmod.tun_config(prof, settings_def, SINGBOX_BIN, sym_core, enable_ipv6=True)
            remote_srv = cfg_def["dns"]["servers"][0]
            self.assertEqual(remote_srv["type"], "tcp")
            self.assertEqual(remote_srv["server"], "1.1.1.1")
            self.assertEqual(cfg_def["dns"]["strategy"], "ipv4_only")

            cfg_file = td_p / "tun.json"
            cfg_file.write_text(json.dumps(cfg), encoding="utf-8")
            chk = subprocess.run([str(SINGBOX_BIN), "check", "-c", str(cfg_file)],
                                 capture_output=True, text=True, timeout=5)
            self.assertEqual(chk.returncode, 0, chk.stderr + chk.stdout)

    def test_singbox_unified_tun_config_passes_singbox_check(self):
        if not SINGBOX_BIN.is_file():
            self.skipTest("sing-box binary not present")
        prof = {
            "id": "v1",
            "type": "vless",
            "host": "203.0.113.55",
            "port": 443,
            "fields": {
                "uuid": "11111111-1111-1111-1111-111111111111",
                "security": "tls",
                "sni": "v.example",
                "transport": "ws",
                "path": "/ws",
            },
        }
        settings = {
            "local_port": 2080,
            "singbox_core": str(SINGBOX_BIN),
            "tun_enabled": True,
            "tun_stack": "mixed",
            "tun_strict_route": True,
            "bypass_lan": True,
            "route_direct": "intranet.local\n10.50.0.0/16",
            "route_block": "bad.example",
        }
        cfg = wmod.singbox_config(prof, settings, unified_tun=True)
        self.assertEqual([i["type"] for i in cfg["inbounds"]], ["mixed", "tun"])
        self.assertEqual(cfg["dns"]["final"], "remote")
        self.assertEqual(cfg["dns"]["strategy"], "ipv4_only")
        self.assertEqual(cfg["dns"]["servers"][0]["type"], "tcp")
        self.assertEqual(cfg["dns"]["servers"][0]["server"], "1.1.1.1")
        rules = cfg["route"]["rules"]
        block_idx = next(i for i, r in enumerate(rules) if r.get("domain_suffix") == ["bad.example"])
        roblox_idx = next(
            i for i, r in enumerate(rules)
            if r.get("ip_cidr") == ["128.116.0.0/16"] and r.get("port_range") == ["49152:65535"]
        )
        quic_idx = next(
            i for i, r in enumerate(rules)
            if r.get("network") == ["udp"] and r.get("port") == [443] and r.get("action") == "reject"
        )
        v6_idx = next(i for i, r in enumerate(rules) if r == {"ip_version": 6, "action": "reject"})
        self.assertLess(block_idx, roblox_idx)
        self.assertLess(roblox_idx, quic_idx)
        self.assertLess(quic_idx, v6_idx)
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as tf:
            json.dump(cfg, tf)
            tmp_path = tf.name
        try:
            chk = subprocess.run([str(SINGBOX_BIN), "check", "-c", tmp_path],
                                 capture_output=True, text=True, timeout=5)
            self.assertEqual(chk.returncode, 0, chk.stderr + chk.stdout)
        finally:
            os.unlink(tmp_path)

    def test_dns_auto_failover(self):
        import socket, struct, threading

        def start_mock_tcp_dns(mode: str):
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("127.0.0.1", 0))
            srv.listen(4)
            port = srv.getsockname()[1]

            def serve():
                try:
                    conn, _ = srv.accept()
                    with conn:
                        rlen = struct.unpack("!H", wmod._recv_exact(conn, 2))[0]
                        q = wmod._recv_exact(conn, rlen)
                        resp = bytearray(q)
                        if mode == "nx":
                            struct.pack_into("!H", resp, 2, 0x8183)
                            struct.pack_into("!H", resp, 6, 0)
                        elif mode == "cname_only":
                            struct.pack_into("!H", resp, 2, 0x8180)
                            struct.pack_into("!H", resp, 6, 1)
                            resp.extend(b"\xc0\x0c\x00\x05\x00\x01\x00\x00\x00\x3c\x00\x03\x01a\x00")
                        else:
                            struct.pack_into("!H", resp, 2, 0x8180)
                            struct.pack_into("!H", resp, 6, 1)
                            resp.extend(b"\xc0\x0c\x00\x01\x00\x01\x00\x00\x00\x3c\x00\x04\x01\x01\x01\x01")
                        conn.sendall(struct.pack("!H", len(resp)) + bytes(resp))
                except OSError:
                    pass
                finally:
                    srv.close()

            th = threading.Thread(target=serve, daemon=True)
            th.start()
            return f"tcp://127.0.0.1:{port}", srv, th

        nx_addr, s1, t1 = start_mock_tcp_dns("nx")
        cn_addr, s2, t2 = start_mock_tcp_dns("cname_only")
        ok_addr, s3, t3 = start_mock_tcp_dns("ok")
        try:
            picked, switched = wmod.select_best_remote_dns(
                candidates=[nx_addr, cn_addr, ok_addr],
                timeout=0.5,
            )
            self.assertEqual(picked, ok_addr)
            self.assertTrue(switched)
        finally:
            for s, t in ((s1, t1), (s2, t2), (s3, t3)):
                try:
                    s.close()
                except OSError:
                    pass
                t.join(timeout=1.0)

        cands = wmod.build_dns_candidates("", tcp_only=False)
        self.assertEqual(cands[0], "tcp://1.1.1.1")
        self.assertEqual(cands[-1], "tcp://8.8.8.8")

    def test_cli_version_and_help(self):
        res = subprocess.run([sys.executable, str(TUI_PATH), "--version"],
                             capture_output=True, text=True, timeout=5)
        self.assertEqual(res.returncode, 0)
        self.assertIn(wmod.TUI_VERSION, res.stdout)

    def test_headless_curses_draw_and_navigation(self):
        class FakeScr:
            def __init__(self, h, w):
                self.h, self.w = h, w
                self.lines = []
            def getmaxyx(self):
                return self.h, self.w
            def erase(self):
                self.lines.clear()
            def addnstr(self, y, x, text, n, attr=0):
                self.lines.append((y, x, str(text)[:n]))
            def move(self, y, x):
                pass
            def refresh(self):
                pass
            def timeout(self, _t):
                pass
            def keypad(self, _v):
                pass

        with tempfile.TemporaryDirectory() as td:
            old_home = wmod.CFG, wmod.PROFILES, wmod.SETTINGS, wmod.RUNTIME, wmod.STATUS, wmod.DISABLED, wmod.TUI_SETTINGS
            try:
                base = Path(td)
                wmod.CFG = base
                wmod.PROFILES = base / "profiles.json"
                wmod.SETTINGS = base / "settings.json"
                wmod.RUNTIME = base / "runtime"
                wmod.STATUS = wmod.RUNTIME / "wisteria-status.json"
                wmod.DISABLED = base / ".vpn-disabled"
                wmod.TUI_SETTINGS = base / "tui.json"
                wmod.RUNTIME.mkdir(parents=True, exist_ok=True)
                wmod.save_store({
                    "profiles": [
                        {"id": "a1", "type": "wisteria", "name": "Alpha", "host": "127.0.0.1", "port": 443, "latency_ms": 42, "fields": {"preset": "stealth", "pow": "12"}},
                        {"id": "b2", "type": "vless", "name": "Beta", "host": "198.51.100.5", "port": 443, "latency_ms": 180, "fields": {"sni": "cdn.example"}},
                    ],
                    "active": "a1",
                })
                wmod.save_settings({"tun_enabled": False, "tun_stack": "mixed", "wisteria_preset": "stealth", "local_port": 2080})

                for size in ((36, 130), (20, 76), (10, 50)):
                    scr = FakeScr(*size)
                    ui = wmod.UI(scr, wmod.load_settings())
                    ui._draw()
                    if size == (36, 130):
                        rendered = "\n".join(t for _, _, t in scr.lines)
                        self.assertIn("PROFILES (2/2)", rendered)
                        self.assertIn("PROFILE DETAILS", rendered)
                        for key in ("w", "o", "s", "?", "\x1b"):
                            ui._handle_key(key) if not ui.modal else ui._handle_modal_key(key)
                            ui._draw()
                        ui._handle_key("/")
                        ui._handle_key("A")
                        ui._handle_key("l")
                        ui._handle_key("\n")
                        self.assertEqual(len(ui._filtered_profiles()), 1)
                        ui._handle_key("\x1b")
                        self.assertEqual(len(ui._filtered_profiles()), 2)
            finally:
                wmod.CFG, wmod.PROFILES, wmod.SETTINGS, wmod.RUNTIME, wmod.STATUS, wmod.DISABLED, wmod.TUI_SETTINGS = old_home

    def test_real_pty_curses_lifecycle(self):
        import fcntl
        import struct
        import termios

        with tempfile.TemporaryDirectory() as td:
            cfg = Path(td) / ".config" / "wisteria-desktop"
            cfg.mkdir(parents=True, exist_ok=True)
            (cfg / "profiles.json").write_text(json.dumps({
                "profiles": [{
                    "id": "p1",
                    "type": "wisteria",
                    "name": "TestNode",
                    "host": "127.0.0.1",
                    "port": 443,
                    "fields": {"preset": "stealth", "pow": "14"},
                }],
                "active": "p1",
            }), encoding="utf-8")
            master, slave = pty.openpty()
            fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 36, 130, 0, 0))
            env = dict(os.environ, HOME=td, TERM="xterm-256color", ESCDELAY="25")
            proc = subprocess.Popen(
                [sys.executable, str(TUI_PATH)],
                stdin=slave, stdout=slave, stderr=slave, env=env, close_fds=True,
            )
            os.close(slave)
            out = bytearray()
            try:
                import time as _time
                deadline = _time.monotonic() + 3.0
                while _time.monotonic() < deadline:
                    if select.select([master], [], [], 0.1)[0]:
                        out.extend(os.read(master, 4096))
                    if b"PROFILES" in out:
                        break
                for ch in (b"w", b"o", b"s", b"?", b"\x1b", b"q"):
                    os.write(master, ch)
                    _time.sleep(0.08)
                    while select.select([master], [], [], 0.03)[0]:
                        try:
                            out.extend(os.read(master, 4096))
                        except OSError:
                            break
                rc = proc.wait(timeout=4)
            except OSError:
                rc = proc.wait(timeout=4)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=2)
                os.close(master)
            self.assertEqual(rc, 0, out.decode("utf-8", "replace"))
            self.assertIn(b"PROFILES", bytes(out))

    def test_load_store_missing_and_resolved_helpers(self):
        with tempfile.TemporaryDirectory() as td:
            old_profiles = wmod.PROFILES
            try:
                wmod.PROFILES = Path(td) / "missing-profiles.json"
                store = wmod.load_store()
                self.assertEqual(store, {"profiles": [], "subs": [], "active": ""})
            finally:
                wmod.PROFILES = old_profiles
        self.assertTrue(wmod._resolvectl_has_default_route("  Default Route: yes\n"))
        self.assertFalse(wmod._resolvectl_has_default_route("  Default Route: no\n"))
        self.assertFalse(wmod._resolv_conf_uses_resolved_stub("# nameserver 127.0.0.53\nnameserver 1.1.1.1\n"))
        self.assertTrue(wmod._resolv_conf_uses_resolved_stub("# comment\nnameserver 127.0.0.53\n"))

    def test_sync_newer_appimage_core(self):
        with tempfile.TemporaryDirectory() as td:
            base = Path(td)
            local = base / "bin" / "wisteria-client"
            local.parent.mkdir(parents=True)
            bundled = base / "mount" / "wisteria-client"
            bundled.parent.mkdir(parents=True)
            local.write_text("#!/bin/sh\necho old\n", encoding="utf-8")
            bundled.write_text("#!/bin/sh\necho new\n", encoding="utf-8")
            local.chmod(0o755)
            bundled.chmod(0o755)

            # Newer AppImage binary syncs into BIN_DIR and survives mount removal.
            chosen = wmod._sync_newer_appimage_core(
                local, bundled,
                version_fn=lambda p: "3.0.1" if p == local else "3.0.6",
            )
            self.assertEqual(chosen, local)
            self.assertIn("echo new", local.read_text(encoding="utf-8"))
            bundled.unlink()
            self.assertTrue(local.is_file() and os.access(local, os.X_OK))

            # Older AppImage binary must not overwrite a newer local binary.
            bundled.write_text("#!/bin/sh\necho stale\n", encoding="utf-8")
            bundled.chmod(0o755)
            chosen2 = wmod._sync_newer_appimage_core(
                local, bundled,
                version_fn=lambda p: "3.0.8" if p == local else "3.0.6",
            )
            self.assertEqual(chosen2, local)
            self.assertIn("echo new", local.read_text(encoding="utf-8"))


class _FakeScr:
    def __init__(self, h: int = 36, w: int = 130):
        self.h = h
        self.w = w
        self.calls: list[tuple[int, int, str]] = []

    def getmaxyx(self):
        return (self.h, self.w)

    def erase(self):
        self.calls.clear()

    def addnstr(self, y: int, x: int, text: str, n: int, attr: int = 0):
        self.calls.append((y, x, text[:n]))

    def addstr(self, y: int, x: int, text: str, attr: int = 0):
        self.calls.append((y, x, text))


class TestWisteriaTUINavigation(unittest.TestCase):
    def _make_app(self, h: int = 36, w: int = 130):
        scr = _FakeScr(h, w)
        app = wmod.UI.__new__(wmod.UI)
        app.scr = scr
        app.profiles = [
            {"id": "p1", "type": "wisteria", "name": "Alpha", "host": "1.1.1.1", "port": 443},
            {"id": "p2", "type": "wisteria", "name": "Beta", "host": "2.2.2.2", "port": 443},
        ]
        app.subs = []
        app.active = "p1"
        app.settings = {"language": "en", "wisteria_preset": "stealth", "intls_shaping": True}
        app.lang = "en"
        app.cursor = 0
        app.top = 0
        app.busy = False
        app.msg = ""
        app.msg_kind = "info"
        app.msg_at = 0.0
        app.modal = None
        app.buttons = []
        app.tab_buttons = []
        app.ip = None
        app.ip_at = 0.0
        app.state = {"connected": False, "profile_id": "", "profile_name": "", "tun": False}
        app.app = False
        app.last_state = 0.0
        app.last_appcheck = 0.0
        app.last_reload = 0.0
        app.last_diag = 0.0
        app.last_click_at = 0.0
        app.last_click_idx = -1
        app.focus = "list"
        app.right_tab = "overview"
        app.action_cursor = 0
        app.narrow_show_right = False
        app.search_mode = False
        app.search_query = ""
        app.log_source = "core"
        app.log_follow = True
        app.log_scroll = 0
        app.set_cursor = 0
        app.diag_cache = {}
        app.log_lines_cache = []
        app.health_cache = None
        app.pool_servers = []
        app.has_colors = False
        app._cp = lambda _idx: 0
        return app, scr

    def test_version_is_3_0_0(self):
        self.assertEqual(wmod.TUI_VERSION, "3.1.0")

    def test_tab_and_shift_tab_3_zone_cycling(self):
        app, scr = self._make_app(36, 130)
        self.assertEqual(app.focus, "list")
        app._handle_key("\t")
        self.assertEqual(app.focus, "right")
        app._handle_key("\t")
        self.assertEqual(app.focus, "actions")
        app._handle_key("\t")
        self.assertEqual(app.focus, "list")

        app._handle_key(curses.KEY_BTAB)
        self.assertEqual(app.focus, "actions")
        app._handle_key(curses.KEY_BTAB)
        self.assertEqual(app.focus, "right")
        app._handle_key(curses.KEY_BTAB)
        self.assertEqual(app.focus, "list")

        # Narrow mode toggles narrow_show_right only when focus == "right"
        scr.w = 80
        app._handle_key("\t")
        self.assertEqual(app.focus, "right")
        self.assertTrue(app.narrow_show_right)
        app._handle_key("\t")
        self.assertEqual(app.focus, "actions")
        self.assertFalse(app.narrow_show_right)

    def test_right_pane_arrows_switch_tabs(self):
        app, _ = self._make_app()
        app.focus = "right"
        self.assertEqual(app.right_tab, "overview")
        app._handle_key(curses.KEY_RIGHT)
        self.assertEqual(app.right_tab, "diag")
        app._handle_key(curses.KEY_RIGHT)
        self.assertEqual(app.right_tab, "logs")
        app._handle_key(curses.KEY_RIGHT)
        self.assertEqual(app.right_tab, "settings")
        # Even from settings, Right/Left switch tabs
        app._handle_key(curses.KEY_RIGHT)
        self.assertEqual(app.right_tab, "overview")
        app._handle_key(curses.KEY_LEFT)
        self.assertEqual(app.right_tab, "settings")

    def test_profile_down_enters_actions_and_executes_button(self):
        app, _ = self._make_app(36, 130)
        called = []
        app._button_action = lambda act: called.append(act)

        self.assertEqual(app.cursor, 0)
        app._handle_key(curses.KEY_DOWN)
        self.assertEqual(app.cursor, 1)
        self.assertEqual(app.focus, "list")

        # Down from last profile enters bottom action bar
        app._handle_key(curses.KEY_DOWN)
        self.assertEqual(app.focus, "actions")

        # Move right twice -> "tun", press Enter -> triggers "tun"
        app._handle_key(curses.KEY_RIGHT)
        app._handle_key(curses.KEY_RIGHT)
        app._handle_key("\n")
        self.assertEqual(called, ["tun"])

        # Up returns to last profile in list
        app._handle_key(curses.KEY_UP)
        self.assertEqual(app.focus, "list")
        self.assertEqual(app.cursor, 1)

    def test_footer_buttons_wide_and_narrow(self):
        app, scr = self._make_app(36, 130)
        app._draw_footer(36, 130)
        rendered_wide = " ".join(t for _, _, t in scr.calls)
        self.assertIn("[↵ Connect]", rendered_wide)
        self.assertIn("[d Off]", rendered_wide)
        self.assertIn("[t TUN]", rendered_wide)
        self.assertIn("Tab zone", rendered_wide)

        scr.erase()
        app._draw_footer(20, 68)
        rendered_narrow = " ".join(t for _, _, t in scr.calls)
        self.assertIn("[↵ On]", rendered_narrow)
        for _y, x, t in scr.calls:
            self.assertLessEqual(x + len(t), 68)

    def test_intls_shaping_v3_migration_and_label(self):
        app, _ = self._make_app()
        labels = {k: lbl for k, lbl, _ in app._settings_items()}
        self.assertNotIn("[exp]", labels["intls_shaping"].lower())
        app.lang = "ru"
        labels_ru = {k: lbl for k, lbl, _ in app._settings_items()}
        self.assertNotIn("эксп", labels_ru["intls_shaping"].lower())

        with tempfile.TemporaryDirectory() as td:
            old_cfg, old_settings = wmod.CFG, wmod.SETTINGS
            try:
                wmod.CFG = Path(td)
                wmod.SETTINGS = Path(td) / "settings.json"
                # Upgrading v2.x settings with persisted intls_shaping=False
                wmod.SETTINGS.write_text(json.dumps({"intls_shaping": False}), encoding="utf-8")
                s1 = wmod.load_settings()
                self.assertTrue(s1["intls_shaping"])
                self.assertTrue(s1["intls_shaping_v3_migration"])

                # User explicitly disables intls_shaping after migration: must stay False
                s1["intls_shaping"] = False
                wmod.save_settings(s1)
                s2 = wmod.load_settings()
                self.assertFalse(s2["intls_shaping"])
                self.assertTrue(s2["intls_shaping_v3_migration"])
            finally:
                wmod.CFG, wmod.SETTINGS = old_cfg, old_settings


if __name__ == "__main__":
    unittest.main()
