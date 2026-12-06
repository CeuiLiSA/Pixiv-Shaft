package ceui.lisa.http

import java.io.ByteArrayOutputStream

/**
 * RFC 8484 / RFC 1035 二进制 DNS 报文编解码（仅覆盖 A 记录查询与响应解析）。
 * 用于在 DoH 端点不支持 `application/dns-json` 时，回退到标准 `application/dns-message`。
 */
object DnsWireCodec {

    private const val BASE64_URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    @JvmStatic
    fun encodeAQuery(hostname: String): ByteArray {
        val cleanHost = hostname.trim().trimEnd('.')
        val out = ByteArrayOutputStream(32 + cleanHost.length)
        // Header (12 bytes): ID=0, Flags=0x0100 (RD=1), QDCOUNT=1, AN/NS/AR=0
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)

        if (cleanHost.isNotEmpty()) {
            for (label in cleanHost.split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                val len = bytes.size.coerceAtMost(63)
                out.write(len)
                out.write(bytes, 0, len)
            }
        }
        out.write(0x00) // QNAME terminator
        // QTYPE = A (1), QCLASS = IN (1)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x01)
        return out.toByteArray()
    }

    @JvmStatic
    fun encodeAQueryBase64Url(hostname: String): String {
        return base64UrlNoPad(encodeAQuery(hostname))
    }

    @JvmStatic
    fun decodeARecords(packet: ByteArray): List<String> {
        if (packet.size < 12) return emptyList()
        val rcode = packet[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()

        val qdCount = readUInt16(packet, 4)
        val anCount = readUInt16(packet, 6)
        if (anCount <= 0) return emptyList()

        var offset = 12
        for (i in 0 until qdCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 4 > packet.size) return emptyList()
            offset += 4 // QTYPE + QCLASS
        }

        val ips = ArrayList<String>(anCount)
        for (i in 0 until anCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 10 > packet.size) break
            val type = readUInt16(packet, offset)
            val clazz = readUInt16(packet, offset + 2)
            val rdLength = readUInt16(packet, offset + 8)
            offset += 10
            if (offset + rdLength > packet.size) break
            if (type == 1 && clazz == 1 && rdLength == 4) {
                val ip = "${packet[offset].toInt() and 0xFF}." +
                    "${packet[offset + 1].toInt() and 0xFF}." +
                    "${packet[offset + 2].toInt() and 0xFF}." +
                    "${packet[offset + 3].toInt() and 0xFF}"
                if (ip !in ips) ips.add(ip)
            }
            offset += rdLength
        }
        return ips
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun skipName(data: ByteArray, startOffset: Int): Int {
        var offset = startOffset
        var steps = 0
        while (offset < data.size && steps++ < 128) {
            val len = data[offset].toInt() and 0xFF
            if (len == 0) {
                return offset + 1
            }
            if ((len and 0xC0) == 0xC0) {
                return if (offset + 2 <= data.size) offset + 2 else -1
            }
            offset += 1 + len
        }
        return -1
    }

    private fun base64UrlNoPad(input: ByteArray): String {
        val sb = StringBuilder((input.size * 4 + 2) / 3)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val hasB1 = i + 1 < input.size
            val hasB2 = i + 2 < input.size
            val b1 = if (hasB1) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) input[i + 2].toInt() and 0xFF else 0

            sb.append(BASE64_URL_ALPHABET[b0 ushr 2])
            sb.append(BASE64_URL_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) {
                sb.append(BASE64_URL_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            }
            if (hasB2) {
                sb.append(BASE64_URL_ALPHABET[b2 and 0x3F])
            }
            i += 3
        }
        return sb.toString()
    }
}