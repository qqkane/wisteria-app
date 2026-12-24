package org.wisteria.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsAutoTest {

    private fun mockReply(query: ByteArray, rcode: Int, answers: List<ByteArray>): ByteArray {
        val out = query.copyOf().toMutableList()
        val flags = 0x8180 or (rcode and 0x0F)
        out[2] = ((flags ushr 8) and 0xFF).toByte()
        out[3] = (flags and 0xFF).toByte()
        out[6] = ((answers.size ushr 8) and 0xFF).toByte()
        out[7] = (answers.size and 0xFF).toByte()
        for (a in answers) {
            for (b in a) out.add(b)
        }
        return out.toByteArray()
    }

    private fun aRecord(a: Int, b: Int, c: Int, d: Int): ByteArray = byteArrayOf(
        0xC0.toByte(), 0x0C,
        0x00, 0x01,
        0x00, 0x01,
        0x00, 0x00, 0x00, 0x3C,
        0x00, 0x04,
        a.toByte(), b.toByte(), c.toByte(), d.toByte(),
    )

    private fun cnameOnlyRecord(): ByteArray = byteArrayOf(
        0xC0.toByte(), 0x0C,
        0x00, 0x05,
        0x00, 0x01,
        0x00, 0x00, 0x00, 0x3C,
        0x00, 0x03,
        0x01, 'a'.code.toByte(), 0x00,
    )

    @Test
    fun validateRejectsNxDomainAndCnameOnly() {
        val q = DnsAuto.buildDnsQuery("cloudflare.com", 0x1234)
        val ok = mockReply(q, 0, listOf(aRecord(104, 16, 132, 229)))
        assertTrue(DnsAuto.validateDnsAResponse(ok, 0x1234))
        assertFalse(DnsAuto.validateDnsAResponse(ok, 0x9999))
        assertFalse(DnsAuto.validateDnsAResponse(mockReply(q, 3, emptyList()), 0x1234))
        assertFalse(DnsAuto.validateDnsAResponse(mockReply(q, 0, listOf(cnameOnlyRecord())), 0x1234))
    }

    @Test
    fun selectDirectDnsFallsBackToHealthyCandidate() {
        val logs = mutableListOf<String>()
        val picked = DnsAuto.selectDirectDns(
            candidates = listOf("1.1.1.1", "9.9.9.9", "8.8.8.8"),
            probe = { host, _, _ -> host == "9.9.9.9" },
            onLog = { logs.add(it) },
        )
        assertEquals("9.9.9.9", picked)
        assertTrue(logs.any { it.contains("автопереключение") && it.contains("9.9.9.9") })
    }

    @Test
    fun selectDirectDnsKeepsFirstWhenAllFail() {
        val picked = DnsAuto.selectDirectDns(
            candidates = listOf("1.1.1.1", "9.9.9.9"),
            probe = { _, _, _ -> false },
        )
        assertEquals("1.1.1.1", picked)
    }
}
