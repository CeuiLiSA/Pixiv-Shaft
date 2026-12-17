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

    @Test
    fun `encodeHttpsQuery and decodeHttpsEchConfigs extract ech param sorted by priority`() {
        val seed = CronetEchConfigStore.seedBytes()
        assertTrue(DnsWireCodec.isValidEchConfigList(seed))

        val query = DnsWireCodec.encodeHttpsQuery("cloudflare-ech.com", txId = 0x1234)
        // Build HTTPS RDATA: priority=1, target=".", SvcParam alpn(1)="h3" + ech(5)=seed
        val rdata = ArrayList<Byte>()
        rdata.add(0x00)
        rdata.add(0x01) // SvcPriority = 1
        rdata.add(0x00) // TargetName = root "."
        // Param 1: alpn = "h3"
        rdata.add(0x00)
        rdata.add(0x01)
        rdata.add(0x00)
        rdata.add(0x03)
        rdata.add(0x02)
        rdata.add('h'.code.toByte())
        rdata.add('3'.code.toByte())
        // Param 5: ech = seed
        rdata.add(0x00)
        rdata.add(0x05)
        rdata.add(((seed.size ushr 8) and 0xFF).toByte())
        rdata.add((seed.size and 0xFF).toByte())
        seed.forEach { rdata.add(it) }

        val resp = ByteArray(query.size + 12 + rdata.size)
        System.arraycopy(query, 0, resp, 0, query.size)
        resp[2] = 0x81.toByte()
        resp[3] = 0x80.toByte()
        resp[7] = 0x01 // ANCOUNT=1
        var p = query.size
        resp[p++] = 0xC0.toByte()
        resp[p++] = 0x0C
        resp[p++] = 0x00
        resp[p++] = 65 // TYPE_HTTPS
        resp[p++] = 0x00
        resp[p++] = 0x01 // CLASS_IN
        resp[p++] = 0x00
        resp[p++] = 0x00
        resp[p++] = 0x01
        resp[p++] = 0x2C // TTL
        resp[p++] = ((rdata.size ushr 8) and 0xFF).toByte()
        resp[p++] = (rdata.size and 0xFF).toByte()
        for (b in rdata) {
            resp[p++] = b
        }

        val decoded = DnsWireCodec.decodeHttpsEchConfigs(resp, expectedTxId = 0x1234)
        assertEquals(1, decoded.size)
        assertTrue(seed.contentEquals(decoded[0]))
        assertTrue(DnsWireCodec.decodeHttpsEchConfigs(resp, expectedTxId = 0x9999).isEmpty())
    }

    @Test
    fun `inspectEchConfigList and user input decoders handle Base64, Base64URL, and Hex`() {
        val seed = CronetEchConfigStore.seedBytes()
        val info = DnsWireCodec.inspectEchConfigList(seed)!!
        assertTrue(info.valid)
        assertEquals(71, info.totalLength)
        assertEquals(1, info.entries.size)
        val entry = info.entries[0]
        assertEquals(0xFE0D, entry.version)
        assertEquals(63, entry.configId)
        assertEquals(0x0020, entry.kemId)
        assertEquals(32, entry.publicKeyLength)
        assertEquals("cloudflare-ech.com", entry.publicName)
        assertEquals(1, entry.cipherSuites.size)
        assertEquals(0x0001, entry.cipherSuites[0].kdfId)
        assertEquals(0x0001, entry.cipherSuites[0].aeadId)

        val b64 = CronetEchConfigStore.SEED_ECH_CONFIG_BASE64
        val b64UrlNoPad = b64.replace('+', '-').replace('/', '_').trimEnd('=')
        val hex = CronetEchConfigStore.encodeHex(seed)
        val spacedHex = "ech=0x" + hex.chunked(2).joinToString(" ")

        assertTrue(seed.contentEquals(CronetEchConfigStore.decodeUserInput(b64)))
        assertTrue(seed.contentEquals(CronetEchConfigStore.decodeUserInput("  ech=\"$b64UrlNoPad\"  ")))
        assertTrue(seed.contentEquals(CronetEchConfigStore.decodeUserInput(hex)))
        assertTrue(seed.contentEquals(CronetEchConfigStore.decodeUserInput(spacedHex)))
        assertEquals(null, CronetEchConfigStore.decodeUserInput("not-a-valid-ech"))

        val mismatched = CronetEchConfigStore.buildProbeMismatchedConfig(seed)
        val mismatchedInfo = DnsWireCodec.inspectEchConfigList(mismatched)!!
        assertTrue(mismatchedInfo.valid)
        assertTrue(mismatchedInfo.entries[0].configId != entry.configId)
        assertEquals("cloudflare-ech.com", mismatchedInfo.entries[0].publicName)
    }
}
