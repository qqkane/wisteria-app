package org.wisteria.app

import android.content.Context
import android.net.IpPrefix
import androidx.annotation.RequiresApi
import java.net.InetAddress

/**
 * RU networks for "do not proxy Russian sites" (the Android counterpart of
 * the desktop routing.mode=bypass_ru).
 *
 * The list is a copy of wisteria-go/internal/geo/lists/ru_networks.txt — the
 * exact CIDRs the desktop core routes direct. It ships as an asset because
 * the Android build consumes the engine as a prebuilt AAR and cannot read the
 * Go module's embedded table; refreshing means copying that file again.
 *
 * VpnService has no notion of domains, so this mode is IP-only: a .ru site
 * hosted behind a foreign CDN stays inside the tunnel. The desktop, which
 * also matches domain suffixes, is more precise.
 *
 * IPv6 is skipped on purpose: the wisteria engine relays IPv4 only and
 * blackholes v6 inside the TUN (see startWisteria's ::/0 route). Excluding v6
 * prefixes would let RU v6 traffic out directly, which is a separate
 * decision — not a silent side effect of this one.
 */
object RuRoutes {
    private const val ASSET = "ru_networks.txt"

    @Volatile
    private var cache: Array<IpPrefix>? = null

    /**
     * Pre-warms the parsed and collapsed IPv4 prefix table on a low-priority
     * background thread so tapping Connect does not pay the asset I/O and
     * CIDR aggregation cost on the critical path. Safe on all API levels.
     */
    fun warmUp(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        if (cache != null) return
        val appCtx = context.applicationContext ?: context
        Thread({
            try {
                ipv4(appCtx)
            } catch (_: Throwable) {
            }
        }, "wisteria-ru-routes").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    /**
     * Parsed and CIDR-collapsed IPv4 prefixes, cached for the process
     * lifetime. Collapsing adjacent/overlapping prefixes shrinks the Binder
     * transaction payload passed to VpnService.Builder.establish() without
     * changing which addresses are excluded. Requires API 33.
     */
    @RequiresApi(33)
    fun ipv4(context: Context): Array<IpPrefix> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val rawRanges = ArrayList<Pair<Long, Int>>(9000)
            context.assets.open(ASSET).bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) continue
                    val slash = line.indexOf('/')
                    if (slash <= 0) continue
                    val ipUint = parseIPv4Uint32(line.substring(0, slash)) ?: continue
                    val bits = line.substring(slash + 1).toIntOrNull() ?: continue
                    if (bits !in 0..32) continue
                    val mask = prefixMask(bits)
                    rawRanges.add((ipUint and mask) to bits)
                }
            }
            val collapsed = collapseIPv4Ranges(rawRanges)
            val out = Array(collapsed.size) { idx ->
                val (net, bits) = collapsed[idx]
                IpPrefix(InetAddress.getByAddress(uint32ToBytes(net)), bits)
            }
            return out.also { cache = it }
        }
    }

    /**
     * Collapsed IPv4 prefixes as plain "a.b.c.d/n" strings (for sing-box
     * `ip_cidr` rules). Unlike [ipv4], usable on every API level: the L4
     * engine carries the RU bypass inside sing-box instead of handing
     * thousands of prefixes to `VpnService.Builder.excludeRoute`, whose
     * LinkProperties parcel exceeds the Binder limit and prevents the VPN
     * network from ever being validated.
     */
    @RequiresApi(33)
    fun ipv4Cidrs(context: Context): List<String> =
        cidrStrings(ipv4(context).asList())

    /** "a.b.c.d/n" rendering of [IpPrefix]es (IPv4 only). */
    fun cidrStrings(prefixes: Collection<IpPrefix>): List<String> =
        prefixes.map { "${it.address.hostAddress}/${it.prefixLength}" }

    /**
     * User-supplied IPv4 routes ("203.0.113.0/24" or a bare address), one per
     * line, comma or semicolon; '#' starts a comment. Only IPv4: the engine
     * relays IPv4, and an excluded v6 prefix would silently un-tunnel it.
     * Requires API 33 (IpPrefix).
     */
    @RequiresApi(33)
    fun parseList(text: String): List<IpPrefix> {
        val out = ArrayList<IpPrefix>()
        for (raw in text.split('\n', ',', ';')) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val slash = line.indexOf('/')
            val addr = if (slash > 0) line.substring(0, slash) else line
            val bytes = parseIPv4(addr.trim()) ?: continue
            val bits = if (slash > 0) line.substring(slash + 1).trim().toIntOrNull() ?: continue else 32
            if (bits !in 0..32) continue
            out.add(IpPrefix(InetAddress.getByAddress(bytes), bits))
        }
        return out
    }

    internal fun prefixMask(bits: Int): Long =
        if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL

    internal fun uint32ToBytes(v: Long): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFFL).toByte(),
        ((v ushr 16) and 0xFFL).toByte(),
        ((v ushr 8) and 0xFFL).toByte(),
        (v and 0xFFL).toByte(),
    )

    internal fun parseIPv4Uint32(s: String): Long? {
        val b = parseIPv4(s) ?: return null
        return ((b[0].toLong() and 0xFFL) shl 24) or
            ((b[1].toLong() and 0xFFL) shl 16) or
            ((b[2].toLong() and 0xFFL) shl 8) or
            (b[3].toLong() and 0xFFL)
    }

    /**
     * Collapses overlapping/contained IPv4 CIDR blocks and merges adjacent
     * buddy pairs (e.g. 1.0.0.0/24 + 1.0.1.0/24 -> 1.0.0.0/23) to minimize
     * the route count handed to VpnService.Builder.
     */
    internal fun collapseIPv4Ranges(ranges: List<Pair<Long, Int>>): List<Pair<Long, Int>> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.map { (ip, bits) ->
            val mask = prefixMask(bits)
            (ip and mask) to bits
        }.sortedWith(compareBy({ it.first }, { it.second }))

        // Step 1: drop duplicate or already-covered sub-prefixes.
        val dedup = ArrayList<Pair<Long, Int>>(sorted.size)
        for (cur in sorted) {
            if (dedup.isEmpty()) {
                dedup.add(cur)
                continue
            }
            val prev = dedup.last()
            val prevSize = 1L shl (32 - prev.second)
            val prevEnd = prev.first + prevSize
            val curSize = 1L shl (32 - cur.second)
            val curEnd = cur.first + curSize
            if (cur.first >= prev.first && curEnd <= prevEnd) {
                continue
            }
            dedup.add(cur)
        }

        // Step 2: stack-based buddy merge (two aligned siblings of prefix length L -> L-1).
        val stack = ArrayList<Pair<Long, Int>>(dedup.size)
        for (item in dedup) {
            var curNet = item.first
            var curBits = item.second
            while (stack.isNotEmpty() && curBits > 0) {
                val top = stack.last()
                if (top.second != curBits) break
                val blockSize = 1L shl (32 - curBits)
                if (top.first + blockSize != curNet) break
                val parentMask = prefixMask(curBits - 1)
                if ((top.first and parentMask) != top.first) break
                stack.removeAt(stack.size - 1)
                curNet = top.first
                curBits -= 1
            }
            stack.add(curNet to curBits)
        }
        return stack
    }

    /** Dotted-quad to 4 bytes, or null when the string is not a plain IPv4.
     *  Internal so the asset refresh can be regression-tested on the JVM. */
    internal fun parseIPv4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            // "010" is not a dotted-quad: Go's net.ParseIP rejects it, and a
            // refreshed asset entry with a leading zero must be skipped here
            // rather than become a route IpPrefix with a different meaning.
            if (p.length > 1 && p[0] == '0') return null
            var v = 0
            for (c in p) {
                if (c < '0' || c > '9') return null
                v = v * 10 + (c - '0')
            }
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }
}
