package org.wisteria.app

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.random.Random

/**
 * Default DNS constants and automatic failover probing.
 *
 * Cloudflare (`1.1.1.1`) replaces Google (`8.8.8.8`) as primary default because
 * `8.8.8.8` has been observed returning empty CNAME/SOA replies for some CDNs
 * (e.g. Roblox `tr.rbxcdn.com`) from RU networks, while `1.1.1.1` stays a raw
 * IPv4 literal (no bootstrap domain lookup needed).
 *
 * When `no_auto_dns` is false (default), [selectDirectDns] probes candidates in
 * order with a minimal RFC 1035 A query and rejects NXDOMAIN, SERVFAIL,
 * timeouts, and empty/CNAME-only replies — e.g. falling back from UDP `1.1.1.1`
 * to `9.9.9.9` automatically on ISPs that drop UDP/53 to `1.1.1.1`.
 */
object DnsAuto {
    const val DEFAULT_DNS_HOST = "1.1.1.1"
    const val DEFAULT_REMOTE_DNS = "tcp://1.1.1.1"

    val DEFAULT_DIRECT_POOL: List<String> = listOf(
        "1.1.1.1",
        "9.9.9.9",
        "1.0.0.1",
        "149.112.112.112",
        "8.8.8.8",
    )

    private const val PROBE_DOMAIN = "cloudflare.com"
    private const val PROBE_TIMEOUT_MS = 1500

    fun selectDirectDns(
        candidates: List<String> = DEFAULT_DIRECT_POOL,
        domain: String = PROBE_DOMAIN,
        timeoutMs: Int = PROBE_TIMEOUT_MS,
        probe: (String, String, Int) -> Boolean = ::probeUdpDns,
        onLog: ((String) -> Unit)? = null,
    ): String {
        if (candidates.isEmpty()) return DEFAULT_DNS_HOST
        val first = candidates[0]
        for (i in candidates.indices) {
            val cand = candidates[i]
            val ok = try {
                probe(cand, domain, timeoutMs)
            } catch (_: Exception) {
                false
            }
            if (ok) {
                if (i > 0) {
                    onLog?.invoke("DNS: $first недоступен или вернул пустой ответ — автопереключение на $cand")
                }
                return cand
            }
        }
        onLog?.invoke("DNS: ни один прямой резолвер не ответил — оставляю $first")
        return first
    }

    internal fun probeUdpDns(host: String, domain: String, timeoutMs: Int): Boolean {
        val txId = Random.nextInt(1, 0x10000)
        val query = buildDnsQuery(domain, txId)
        val addr = InetAddress.getByName(host)
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            sock.send(DatagramPacket(query, query.size, addr, 53))
            val buf = ByteArray(1500)
            val reply = DatagramPacket(buf, buf.size)
            sock.receive(reply)
            return validateDnsAResponse(buf.copyOf(reply.length), txId)
        }
    }

    internal fun buildDnsQuery(domain: String, txId: Int): ByteArray {
        val trimmed = domain.trim().trimEnd('.')
        require(trimmed.isNotEmpty()) { "empty domain" }
        val out = ArrayList<Byte>(64)
        out.add(((txId ushr 8) and 0xFF).toByte())
        out.add((txId and 0xFF).toByte())
        // flags: RD=1 (0x0100), QDCOUNT=1, AN/NS/AR=0
        out.add(0x01); out.add(0x00)
        out.add(0x00); out.add(0x01)
        out.add(0x00); out.add(0x00)
        out.add(0x00); out.add(0x00)
        out.add(0x00); out.add(0x00)
        for (label in trimmed.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.isNotEmpty() && bytes.size <= 63) { "invalid DNS label: $label" }
            out.add(bytes.size.toByte())
            for (b in bytes) out.add(b)
        }
        out.add(0x00) // root label
        out.add(0x00); out.add(0x01) // QTYPE = A
        out.add(0x00); out.add(0x01) // QCLASS = IN
        return out.toByteArray()
    }

    private fun readU16(msg: ByteArray, off: Int): Int =
        ((msg[off].toInt() and 0xFF) shl 8) or (msg[off + 1].toInt() and 0xFF)

    private fun skipDnsName(msg: ByteArray, start: Int): Int {
        var off = start
        repeat(128) {
            if (off >= msg.size) return -1
            val len = msg[off].toInt() and 0xFF
            if (len == 0) return off + 1
            if ((len and 0xC0) == 0xC0) {
                return if (off + 1 < msg.size) off + 2 else -1
            }
            if ((len and 0xC0) != 0) return -1
            off += 1 + len
        }
        return -1
    }

    /** Returns true only for a NOERROR reply containing at least one IPv4 A record. */
    internal fun validateDnsAResponse(msg: ByteArray, expectId: Int = 0): Boolean {
        if (msg.size < 12) return false
        if (expectId != 0 && readU16(msg, 0) != (expectId and 0xFFFF)) return false
        val flags = readU16(msg, 2)
        if ((flags and 0x8000) == 0) return false // not a response
        if ((flags and 0x000F) != 0) return false // non-NOERROR (NXDOMAIN/SERVFAIL/...)
        val qd = readU16(msg, 4)
        val an = readU16(msg, 6)
        if (an == 0) return false
        var off = 12
        repeat(qd) {
            off = skipDnsName(msg, off)
            if (off < 0 || off + 4 > msg.size) return false
            off += 4
        }
        repeat(an) {
            off = skipDnsName(msg, off)
            if (off < 0 || off + 10 > msg.size) return false
            val rtype = readU16(msg, off)
            val rclass = readU16(msg, off + 2)
            val rdlen = readU16(msg, off + 8)
            off += 10
            if (off + rdlen > msg.size) return false
            if (rtype == 1 && rclass == 1 && rdlen == 4) return true
            off += rdlen
        }
        return false
    }
}
