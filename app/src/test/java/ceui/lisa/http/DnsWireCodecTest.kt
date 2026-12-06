package ceui.lisa.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsWireCodecTest {

    @Test
    fun `encodeAQuery produces valid DNS header and question`() {
        val packet = DnsWireCodec.encodeAQuery("app-api.pixiv.net")
        // Header 12 bytes + (1+7) + (1+5) + (1+3) + 1(root) + 4(QTYPE+QCLASS) = 35 bytes
        assertEquals(35, packet.size)
        assertEquals(0x01, packet[2].toInt() and 0xFF) // RD=1
        assertEquals(0x01, packet[5].toInt() and 0xFF) // QDCOUNT=1
        val b64 = DnsWireCodec.encodeAQueryBase64Url("app-api.pixiv.net")
        assertTrue(b64.isNotEmpty())
        assertTrue(!b64.contains("="))
    }

    @Test
    fun `decodeARecords parses compressed answer A record`() {
        val query = DnsWireCodec.encodeAQuery("app-api.pixiv.net")
        // Build response: header with ANCOUNT=1 + question + compressed name pointer (0xC0 0x0C) + A record 104.18.42.42
        val resp = ByteArray(query.size + 16)
        System.arraycopy(query, 0, resp, 0, query.size)
        resp[2] = 0x81.toByte() // QR=1, RD=1
        resp[3] = 0x80.toByte() // RA=1, RCODE=0
        resp[7] = 0x01 // ANCOUNT=1
        var p = query.size
        resp[p++] = 0xC0.toByte()
        resp[p++] = 0x0C // pointer to QNAME at offset 12
        resp[p++] = 0x00
        resp[p++] = 0x01 // TYPE=A
        resp[p++] = 0x00
        resp[p++] = 0x01 // CLASS=IN
        resp[p++] = 0x00
        resp[p++] = 0x00
        resp[p++] = 0x00
        resp[p++] = 0x3C // TTL=60
        resp[p++] = 0x00
        resp[p++] = 0x04 // RDLENGTH=4
        resp[p++] = 104.toByte()
        resp[p++] = 18.toByte()
        resp[p++] = 42.toByte()
        resp[p++] = 42.toByte()

        assertEquals(listOf("104.18.42.42"), DnsWireCodec.decodeARecords(resp))
    }
}
