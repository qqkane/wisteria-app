package org.wisteria.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rules that broke real sessions before and are pure enough to pin down on
 * the JVM: the route-list classifier (a hex-letter regex used to turn
 * cafe.de into an ip_cidr sing-box refuses), the DNS resolver pair (one
 * resolver made the proxy's own name resolve through the tunnel) and the
 * hysteria2 password decode (a second URLDecoder turned '+' into space).
 */
class SingboxLinksTest {

    // ---- route list classification ----

    @Test
    fun hexOnlyDomainsStayDomainSuffix() {
        for (domain in listOf("cafe.de", "bbc.de", "feed.ac", "dead.beef.example", "abc.def")) {
            assertEquals(domain, SingboxLinks.parseRouteList(domain).single().value)
            assertEquals(
                "must not be emitted as ip_cidr: $domain",
                SingboxLinks.RouteKind.DOMAIN,
                SingboxLinks.parseRouteList(domain).single().kind,
            )
        }
    }

    @Test
    fun realAddressesAreCidr() {
        val entries = SingboxLinks.parseRouteList(
            "1.2.3.4\n10.0.0.0/8\n2a14:e700::/124\n2001:db8::1\n::ffff:1.2.3.4"
        )
        assertTrue(entries.all { it.kind == SingboxLinks.RouteKind.CIDR })
        assertEquals(listOf("1.2.3.4", "10.0.0.0/8", "2a14:e700::/124", "2001:db8::1", "::ffff:1.2.3.4"), entries.map { it.value })
    }

    @Test
    fun badPrefixLengthIsRejectedEvenForValidAddress() {
        assertFalse(SingboxLinks.isCidr("10.0.0.0/33"))
        assertFalse(SingboxLinks.isCidr("2a14:e700::/129"))
        assertFalse(SingboxLinks.isCidr("10.0.0.0/"))
        assertFalse(SingboxLinks.isCidr("10.0.0.0/8/9"))
        assertTrue(SingboxLinks.isCidr("0.0.0.0/0"))
    }

    @Test
    fun leadingZeroOctetsAreNotIPv4() {
        // Go's net.ParseIP rejects them; emitting 010.1.1.1 as ip_cidr makes
        // sing-box refuse the whole config.
        assertFalse(SingboxLinks.isCidr("010.1.1.1"))
        assertFalse(SingboxLinks.isIPv4("1.2.3.04"))
        assertTrue(SingboxLinks.isIPv4("1.2.3.4"))
    }

    @Test
    fun geoAndWildcardSpellingsAreNormalized() {
        val entries = SingboxLinks.parseRouteList(
            """
            # comment
            geoip:ru
            geosite:category-ads-all
            *.example.com   // xray suffix form
            Ads.Example.COM ; 5.6.7.8
            """.trimIndent()
        )
        assertEquals(SingboxLinks.RouteEntry("geoip-ru", SingboxLinks.RouteKind.GEOIP), entries[0])
        assertEquals(SingboxLinks.RouteEntry("geosite-category-ads-all", SingboxLinks.RouteKind.GEOSITE), entries[1])
        assertEquals(SingboxLinks.RouteEntry("example.com", SingboxLinks.RouteKind.DOMAIN), entries[2])
        assertEquals(SingboxLinks.RouteEntry("ads.example.com", SingboxLinks.RouteKind.DOMAIN), entries[3])
        assertEquals(SingboxLinks.RouteEntry("5.6.7.8", SingboxLinks.RouteKind.CIDR), entries[4])
    }

    // ---- percent decoding ----

    @Test
    fun plusIsNotSpace() {
        // URI encoding, not form encoding: '+' is a legal password character.
        assertEquals("a+b", SingboxLinks.percentDecode("a+b"))
        assertEquals("a+b", SingboxLinks.percentDecode("a%2Bb"))
        assertEquals("a b", SingboxLinks.percentDecode("a%20b"))
        assertEquals("100%", SingboxLinks.percentDecode("100%25"))
        assertEquals("плюс+", SingboxLinks.percentDecode("%D0%BF%D0%BB%D1%8E%D1%81+"))
        // An incomplete escape is left as-is, not dropped.
        assertEquals("50%", SingboxLinks.percentDecode("50%"))
        assertEquals("50%zz", SingboxLinks.percentDecode("50%zz"))
    }

    // ---- DNS ----

    @Test
    fun dnsServersAlwaysHaveDirectResolver() {
        val servers = SingboxLinks.dnsServers(JSONObject())
        assertEquals(2, servers.length())
        val remote = servers.getJSONObject(0)
        val direct = servers.getJSONObject(1)
        assertEquals(SingboxLinks.DNS_REMOTE_TAG, remote.getString("tag"))
        assertEquals("proxy", remote.getString("detour"))
        assertEquals("tcp", remote.getString("type"))
        assertEquals("1.1.1.1", remote.getString("server"))
        assertEquals(SingboxLinks.DNS_DIRECT_TAG, direct.getString("tag"))
        assertFalse("dns-direct must omit detour for sing-box 1.14+", direct.has("detour"))
        assertEquals("1.1.1.1", direct.getString("server"))
    }

    @Test
    fun dohKeepsHostPortAndPathSeparate() {
        val o = SingboxLinks.parseDnsServer("https://dns.google:8443/dns-query", "remote", "proxy")
        assertEquals("https", o.getString("type"))
        assertEquals("dns.google", o.getString("server"))
        assertEquals(8443, o.getInt("server_port"))
        assertEquals("/dns-query", o.getString("path"))
        assertEquals("proxy", o.getString("detour"))
    }

    @Test
    fun dohWithoutPathGetsDefaultPath() {
        val o = SingboxLinks.parseDnsServer("https://cloudflare-dns.com")
        assertEquals("cloudflare-dns.com", o.getString("server"))
        assertEquals("/dns-query", o.getString("path"))
        assertFalse(o.has("server_port"))
    }

    @Test
    fun dotAndTcpAndUdpAndIpv6AreParsed() {
        val dot = SingboxLinks.parseDnsServer("tls://dns.example:853")
        assertEquals("tls", dot.getString("type"))
        assertEquals("dns.example", dot.getString("server"))
        assertEquals(853, dot.getInt("server_port"))

        val bare = SingboxLinks.parseDnsServer("8.8.4.4")
        assertEquals("udp", bare.getString("type"))
        assertEquals("8.8.4.4", bare.getString("server"))

        val v6 = SingboxLinks.parseDnsServer("[2606:4700:4700::1111]:53")
        assertEquals("2606:4700:4700::1111", v6.getString("server"))
        assertEquals(53, v6.getInt("server_port"))
    }

    @Test
    fun localResolverFallsBackToProxiedTcp() {
        // "local" would mean the system resolver, which inside the TUN is the
        // resolver we are replacing (and a classic loop). It falls back to the
        // same proxied TCP default as an empty value.
        val o = SingboxLinks.parseDnsServer("local", "d", null)
        assertEquals("tcp", o.getString("type"))
        assertEquals("1.1.1.1", o.getString("server"))
    }

    // ---- generated sing-box config ----

    private fun cfg(link: String, settings: JSONObject = JSONObject()): JSONObject =
        JSONObject(SingboxLinks.buildConfig(link, "test", settings))

    @Test
    fun proxyOutboundResolvesThroughDirectDns() {
        val c = cfg("vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&sni=example.com")
        assertEquals(SingboxLinks.DNS_DIRECT_TAG, c.getJSONArray("outbounds").getJSONObject(0).getString("domain_resolver"))
        assertEquals(SingboxLinks.DNS_REMOTE_TAG, c.getJSONObject("dns").getString("final"))
        assertEquals(2, c.getJSONObject("dns").getJSONArray("servers").length())
    }

    @Test
    fun hysteria2PasswordIsDecodedExactlyOnce() {
        val c = cfg("hysteria2://pass+word%2Bx@hy.example.com:443?sni=hy.example.com#HY")
        val out = c.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("hysteria2", out.getString("type"))
        // '+' stays '+', %2B becomes '+': both meant one literal plus.
        assertEquals("pass+word+x", out.getString("password"))
    }

    @Test
    fun routeListsLandInSeparateRulesWithRightKinds() {
        val s = JSONObject()
            .put("route_direct", "cafe.de\n1.2.3.0/24")
            .put("route_block", "ads.example.com\ngeosite:category-ads-all")
        val c = cfg("vless://11111111-2222-3333-4444-555555555555@example.com:443", s)
        val rules = c.getJSONObject("route").getJSONArray("rules")
        var direct: JSONObject? = null
        var block: JSONObject? = null
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            if (r.optString("outbound") == "direct") direct = r
            if (r.optString("outbound") == "block") block = r
        }
        assertEquals("[\"cafe.de\"]", direct!!.getJSONArray("domain_suffix").toString())
        assertEquals("[\"1.2.3.0/24\"]", direct.getJSONArray("ip_cidr").toString())
        assertEquals("[\"ads.example.com\"]", block!!.getJSONArray("domain_suffix").toString())
        // The geosite entry became a rule-set reference, not a domain.
        assertEquals(1, block.getJSONArray("rule_set").length())
    }

    @Test
    fun tunStackAndStrictRouteComeFromSettings() {
        val s = JSONObject().put("tun_stack", "gvisor").put("tun_strict_route", true).put("log_level", "debug")
        val c = cfg("vless://11111111-2222-3333-4444-555555555555@example.com:443", s)
        val tun = c.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("gvisor", tun.getString("stack"))
        assertTrue(tun.getBoolean("strict_route"))
        assertEquals("debug", c.getJSONObject("log").getString("level"))
    }

    @Test
    fun unknownTunStackFallsBackToMixed() {
        val c = cfg("vless://11111111-2222-3333-4444-555555555555@example.com:443",
            JSONObject().put("tun_stack", "bogus"))
        assertEquals("mixed", c.getJSONArray("inbounds").getJSONObject(0).getString("stack"))
    }

    @Test
    fun cacheFileOnlyAddedWhenPathGiven() {
        val base = cfg("vless://11111111-2222-3333-4444-555555555555@example.com:443")
        assertFalse(base.has("experimental"))
        val withCache = JSONObject(
            SingboxLinks.buildConfig(
                "vless://11111111-2222-3333-4444-555555555555@example.com:443",
                "test", null, "/data/cache.db",
            )
        )
        assertEquals("/data/cache.db", withCache.getJSONObject("experimental").getJSONObject("cache_file").getString("path"))
    }

    @Test
    fun plainLinkParsesToExpectedProfile() {
        val p = SingboxLinks.parseProfile("trojan://p%2Bss@t.example.com:8443?sni=t.example.com#My%20Node")
        assertEquals("My Node", p!!.getString("name"))
        assertEquals("trojan", p.getString("type"))
        assertEquals("t.example.com", p.getString("host"))
        assertEquals(8443, p.getInt("port"))
        assertEquals("trojan://p%2Bss@t.example.com:8443?sni=t.example.com#My%20Node", p.getString("raw"))
    }

    @Test
    fun malformedLinksReturnNullInsteadOfThrowing() {
        assertNull(SingboxLinks.parseProfile("vless://"))
        assertNull(SingboxLinks.parseProfile("vmess://not-base64!!!"))
        assertNull(SingboxLinks.parseProfile("https://example.com/sub"))
        assertFalse(SingboxLinks.handles("wisteria://abc"))
        assertTrue(SingboxLinks.handles("hy2://x"))
    }

    @Test
    fun buildConfigEnforcesIpv4OnlyDnsQuicAndIpv6FailFast() {
        val c = cfg("vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&sni=example.com")
        assertEquals("ipv4_only", c.getJSONObject("dns").getString("strategy"))
        val rules = c.getJSONObject("route").getJSONArray("rules")
        var hasPort53Hijack = false
        var hasQuicReject = false
        var hasV6Reject = false
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            if (r.optInt("port", -1) == 53 && r.optString("action") == "hijack-dns") {
                hasPort53Hijack = true
            }
            val net = r.optJSONArray("network")
            val ports = r.optJSONArray("port")
            if (r.optString("action") == "reject" &&
                net != null && net.length() == 1 && net.optString(0) == "udp" &&
                ports != null && ports.length() == 1 && ports.optInt(0) == 443
            ) {
                hasQuicReject = true
            }
            if (r.optInt("ip_version", 0) == 6 && r.optString("action") == "reject") {
                hasV6Reject = true
            }
        }
        assertTrue("missing port 53 hijack-dns fallback", hasPort53Hijack)
        assertTrue("missing udp:443 reject rule", hasQuicReject)
        assertTrue("missing ip_version=6 reject rule", hasV6Reject)
    }

    @Test
    fun parseTunDnsStripsPortAndRejectsNonIpv4() {
        assertEquals("1.1.1.1", SingboxLinks.parseTunDns(""))
        assertEquals("1.1.1.1", SingboxLinks.parseTunDns("1.1.1.1:53"))
        assertEquals("1.1.1.1", SingboxLinks.parseTunDns("udp://1.1.1.1:53"))
        assertEquals("9.9.9.9", SingboxLinks.parseTunDns("tcp://9.9.9.9/dns-query"))
        assertEquals("1.1.1.1", SingboxLinks.parseTunDns("https://dns.google/dns-query"))
        assertEquals("1.1.1.1", SingboxLinks.parseTunDns("[2606:4700:4700::1111]:53"))
    }

    @Test
    fun buildWisteriaL4ConfigWiresSocksPlaceholderTcpDnsAndFailFastRules() {
        val settings = JSONObject()
            .put("bypass_lan", true)
            .put("tun_stack", "mixed")
            .put("route_block", "ads.example.com")
            .put("route_direct", "local.example.org")
        val raw = SingboxLinks.buildWisteriaL4Config("Finland", settings, "/data/cache.db")
        assertTrue(
            "template must contain exact quoted placeholder for Go substitution",
            raw.contains("\"server_port\":\"__WISTERIA_SOCKS_PORT__\""),
        )

        val c = JSONObject(raw)

        // Proxy outbound: local SOCKS5 without domain_resolver
        val proxy = c.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("socks", proxy.getString("type"))
        assertEquals("proxy", proxy.getString("tag"))
        assertEquals("127.0.0.1", proxy.getString("server"))
        assertEquals("__WISTERIA_SOCKS_PORT__", proxy.getString("server_port"))
        assertEquals("5", proxy.getString("version"))
        assertFalse(proxy.getBoolean("udp_over_tcp"))
        assertFalse("literal 127.0.0.1 must not set domain_resolver", proxy.has("domain_resolver"))

        // DNS: tcp://1.1.1.1 default, ipv4_only, independent_cache
        val dns = c.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertTrue(dns.getBoolean("independent_cache"))
        assertEquals(SingboxLinks.DNS_REMOTE_TAG, dns.getString("final"))
        val remoteDns = dns.getJSONArray("servers").getJSONObject(0)
        assertEquals("tcp", remoteDns.getString("type"))
        assertEquals("1.1.1.1", remoteDns.getString("server"))
        assertEquals("proxy", remoteDns.getString("detour"))

        // TUN inbound
        val tun = c.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", tun.getString("type"))
        assertEquals(1400, tun.getInt("mtu"))
        assertTrue(tun.getBoolean("auto_route"))
        assertEquals("gvisor", tun.getString("stack"))
        assertEquals("[\"172.19.0.1/30\",\"fdfe:dcba:9876::1/126\"]", tun.getJSONArray("address").toString())

        // Route rules: hijack-dns, 172.19.0.2:853 reject BEFORE bypass_lan, udp:443 reject, ip_version 6 reject
        val route = c.getJSONObject("route")
        assertEquals("proxy", route.getString("final"))
        val rules = route.getJSONArray("rules")
        var dotRejectIdx = -1
        var bypassLanIdx = -1
        var hasPort53Hijack = false
        var hasQuicReject = false
        var hasV6Reject = false
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            if (r.optInt("port", -1) == 53 && r.optString("action") == "hijack-dns") {
                hasPort53Hijack = true
            }
            val cidrs = r.optJSONArray("ip_cidr")
            val ports = r.optJSONArray("port")
            val net = r.optJSONArray("network")
            if (r.optString("action") == "reject" &&
                cidrs != null && cidrs.length() == 1 && cidrs.optString(0) == "172.19.0.2/32" &&
                ports != null && ports.length() == 1 && ports.optInt(0) == 853
            ) {
                dotRejectIdx = i
            }
            if (r.optString("outbound") == "direct" && cidrs != null && cidrs.length() > 1) {
                bypassLanIdx = i
            }
            if (r.optString("action") == "reject" &&
                net != null && net.length() == 1 && net.optString(0) == "udp" &&
                ports != null && ports.length() == 1 && ports.optInt(0) == 443
            ) {
                hasQuicReject = true
            }
            if (r.optInt("ip_version", 0) == 6 && r.optString("action") == "reject") {
                hasV6Reject = true
            }
        }
        assertTrue("missing port 53 hijack-dns", hasPort53Hijack)
        assertTrue("missing 172.19.0.2/32:853 reject rule", dotRejectIdx >= 0)
        assertTrue("172.19.0.2:853 reject must precede bypass_lan", bypassLanIdx > dotRejectIdx)
        assertTrue("missing udp:443 reject rule", hasQuicReject)
        assertTrue("missing ip_version=6 reject rule", hasV6Reject)

        // Cache file
        assertEquals("/data/cache.db", c.getJSONObject("experimental").getJSONObject("cache_file").getString("path"))
    }

    @Test
    fun buildWisteriaL4ConfigCarriesRuBypassAsDirectRuleNotExcludeRoute() {
        // RU bypass must live in sing-box, not in Android excludeRoute: the
        // full list (~8664 prefixes) overflows the LinkProperties Binder
        // parcel and the VPN network never gets VALIDATED.
        val raw = SingboxLinks.buildWisteriaL4Config(
            "Finland",
            JSONObject(),
            "/data/cache.db",
            ruDirectIps = listOf("77.88.8.0/24", "193.0.0.0/8", "not-a-cidr"),
        )
        val rules = JSONObject(raw).getJSONObject("route").getJSONArray("rules")
        var found = false
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            val cidrs = r.optJSONArray("ip_cidr") ?: continue
            if (r.optString("outbound") == "direct" && cidrs.length() == 2 &&
                cidrs.optString(0) == "77.88.8.0/24" && cidrs.optString(1) == "193.0.0.0/8"
            ) {
                found = true
            }
        }
        assertTrue("missing ip_cidr -> direct rule with RU prefixes", found)
    }
}
