package ceui.lisa.http

import java.io.ByteArrayOutputStream

/**
 * RFC 8484 / RFC 1035 二进制 DNS 报文编解码（仅覆盖 A 记录查询与响应解析）。
 * 用于在 DoH 端点不支持 `application/dns-json` 时，回退到标准 `application/dns-message`。
 */
object DnsWireCodec {

    private const val BASE64_URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private const val TYPE_A = 1
    private const val TYPE_HTTPS = 65
    private const val CLASS_IN = 1
    private const val SVC_PARAM_ECH = 5
    private const val ECH_DRAFT_13_OR_RFC9849_VERSION = 0xFE0D

    data class EchCipherSuite(
        val kdfId: Int,
        val aeadId: Int,
    )

    data class EchConfigEntryInfo(
        val version: Int,
        val configId: Int?,
        val kemId: Int?,
        val publicKeyLength: Int?,
        val cipherSuites: List<EchCipherSuite>,
        val maxNameLength: Int?,
        val publicName: String?,
        val extensionsLength: Int?,
        val rawLength: Int,
    )

    data class EchConfigListInfo(
        val totalLength: Int,
        val valid: Boolean,
        val entries: List<EchConfigEntryInfo>,
    )

    @JvmStatic
    fun encodeAQuery(hostname: String): ByteArray = encodeQuery(hostname, TYPE_A, 0)

    @JvmStatic
    @JvmOverloads
    fun encodeHttpsQuery(hostname: String, txId: Int = 0): ByteArray = encodeQuery(hostname, TYPE_HTTPS, txId)

    @JvmStatic
    fun encodeQuery(hostname: String, qType: Int, txId: Int = 0): ByteArray {
        val cleanHost = hostname.trim().trimEnd('.')
        val out = ByteArrayOutputStream(32 + cleanHost.length)
        // Header (12 bytes): ID=txId, Flags=0x0100 (RD=1), QDCOUNT=1, AN/NS/AR=0
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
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
        // QTYPE, QCLASS = IN (1)
        out.write((qType ushr 8) and 0xFF)
        out.write(qType and 0xFF)
        out.write(0x00)
        out.write(CLASS_IN)
        return out.toByteArray()
    }

    @JvmStatic
    fun encodeAQueryBase64Url(hostname: String): String = base64UrlNoPad(encodeAQuery(hostname))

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

    @JvmStatic
    @JvmOverloads
    fun decodeHttpsEchConfigs(packet: ByteArray, expectedTxId: Int? = null): List<ByteArray> {
        if (packet.size < 12) return emptyList()
        if (expectedTxId != null && readUInt16(packet, 0) != (expectedTxId and 0xFFFF)) {
            return emptyList()
        }
        val rcode = packet[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()

        val qdCount = readUInt16(packet, 4)
        val anCount = readUInt16(packet, 6)
        if (anCount <= 0) return emptyList()

        var offset = 12
        for (i in 0 until qdCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 4 > packet.size) return emptyList()
            offset += 4
        }

        val candidates = ArrayList<Pair<Int, ByteArray>>(anCount)
        for (i in 0 until anCount) {
            offset = skipName(packet, offset)
            if (offset < 0 || offset + 10 > packet.size) break
            val type = readUInt16(packet, offset)
            val clazz = readUInt16(packet, offset + 2)
            val rdLength = readUInt16(packet, offset + 8)
            offset += 10
            val rdataEnd = offset + rdLength
            if (rdataEnd > packet.size) break

            if (type == TYPE_HTTPS && clazz == CLASS_IN && rdLength >= 3) {
                val priority = readUInt16(packet, offset)
                var pos = skipNameUncompressed(packet, offset + 2, rdataEnd)
                if (pos >= 0 && priority > 0) {
                    while (pos + 4 <= rdataEnd) {
                        val key = readUInt16(packet, pos)
                        val len = readUInt16(packet, pos + 2)
                        pos += 4
                        if (pos + len > rdataEnd) break
                        if (key == SVC_PARAM_ECH && len > 0) {
                            val echBytes = packet.copyOfRange(pos, pos + len)
                            if (isValidEchConfigList(echBytes)) {
                                candidates.add(priority to echBytes)
                            }
                        }
                        pos += len
                    }
                }
            }
            offset = rdataEnd
        }
        return candidates.sortedBy { it.first }.map { it.second }
    }

    /**
     * 校验 RFC 9849 `ECHConfigList` 二进制结构：
     * 2 字节总长 + 若干个 `(version: u16, length: u16, contents[length])`。
     */
    @JvmStatic
    fun isValidEchConfigList(bytes: ByteArray?): Boolean {
        return inspectEchConfigList(bytes)?.let { it.valid && it.entries.any { entry -> entry.version == ECH_DRAFT_13_OR_RFC9849_VERSION } } == true
    }

    /**
     * 解析 RFC 9849 `ECHConfigList` 结构并提取人类可读字段（`config_id`、`KEM`、`HPKE cipher_suites`、`public_name` 等）。
     * 若结构长度越界或字段不自洽返回 `valid = false`（仅当总长前缀都不匹配时返回 `null`）。
     */
    @JvmStatic
    fun inspectEchConfigList(bytes: ByteArray?): EchConfigListInfo? {
        if (bytes == null || bytes.size < 6 || bytes.size > 16384) return null
        val totalLen = readUInt16(bytes, 0)
        if (totalLen <= 0 || totalLen != bytes.size - 2) return null
        var pos = 2
        val entries = ArrayList<EchConfigEntryInfo>(2)
        var allEntriesValid = true
        while (pos + 4 <= bytes.size) {
            val version = readUInt16(bytes, pos)
            val entryLen = readUInt16(bytes, pos + 2)
            pos += 4
            if (entryLen <= 0 || pos + entryLen > bytes.size) return null
            if (version == ECH_DRAFT_13_OR_RFC9849_VERSION) {
                val parsed = parseEch0xFe0dEntry(bytes, pos, entryLen)
                if (parsed == null) {
                    allEntriesValid = false
                    entries.add(
                        EchConfigEntryInfo(
                            version = version,
                            configId = null,
                            kemId = null,
                            publicKeyLength = null,
                            cipherSuites = emptyList(),
                            maxNameLength = null,
                            publicName = null,
                            extensionsLength = null,
                            rawLength = entryLen,
                        ),
                    )
                } else {
                    entries.add(parsed)
                }
            } else {
                entries.add(
                    EchConfigEntryInfo(
                        version = version,
                        configId = null,
                        kemId = null,
                        publicKeyLength = null,
                        cipherSuites = emptyList(),
                        maxNameLength = null,
                        publicName = null,
                        extensionsLength = null,
                        rawLength = entryLen,
                    ),
                )
            }
            pos += entryLen
        }
        if (pos != bytes.size || entries.isEmpty()) return null
        return EchConfigListInfo(
            totalLength = bytes.size,
            valid = allEntriesValid,
            entries = entries,
        )
    }

    private fun parseEch0xFe0dEntry(data: ByteArray, start: Int, len: Int): EchConfigEntryInfo? {
        val end = start + len
        // 最小负载: config_id(1) + kem_id(2) + pk_len(2) + suites_len(2) + max_name_len(1) + pn_len(1) + ext_len(2)
        if (len < 11) return null
        var p = start
        val configId = data[p].toInt() and 0xFF
        p += 1
        val kemId = readUInt16(data, p)
        p += 2
        val pkLen = readUInt16(data, p)
        p += 2
        if (pkLen <= 0 || p + pkLen + 2 > end) return null
        p += pkLen

        val suitesByteLen = readUInt16(data, p)
        p += 2
        if (suitesByteLen < 4 || suitesByteLen % 4 != 0 || p + suitesByteLen + 2 > end) return null
        val suites = ArrayList<EchCipherSuite>(suitesByteLen / 4)
        for (i in 0 until suitesByteLen step 4) {
            val kdf = readUInt16(data, p + i)
            val aead = readUInt16(data, p + i + 2)
            suites.add(EchCipherSuite(kdfId = kdf, aeadId = aead))
        }
        p += suitesByteLen

        val maxNameLength = data[p].toInt() and 0xFF
        p += 1
        if (p + 1 > end) return null
        val pnLen = data[p].toInt() and 0xFF
        p += 1
        if (pnLen <= 0 || p + pnLen + 2 > end) return null
        val publicNameBytes = data.copyOfRange(p, p + pnLen)
        val isAsciiHost = publicNameBytes.all { b ->
            val c = b.toInt() and 0xFF
            c in 0x21..0x7E
        }
        if (!isAsciiHost) return null
        val publicName = String(publicNameBytes, Charsets.US_ASCII)
        p += pnLen

        val extLen = readUInt16(data, p)
        p += 2
        if (p + extLen != end) return null

        return EchConfigEntryInfo(
            version = ECH_DRAFT_13_OR_RFC9849_VERSION,
            configId = configId,
            kemId = kemId,
            publicKeyLength = pkLen,
            cipherSuites = suites,
            maxNameLength = maxNameLength,
            publicName = publicName,
            extensionsLength = extLen,
            rawLength = len,
        )
    }

    @JvmStatic
    fun formatKemName(kemId: Int): String = when (kemId) {
        0x0010 -> "DHKEM(P-256, HKDF-SHA256)"
        0x0011 -> "DHKEM(P-384, HKDF-SHA384)"
        0x0012 -> "DHKEM(P-521, HKDF-SHA512)"
        0x0020 -> "DHKEM(X25519, HKDF-SHA256)"
        0x0021 -> "DHKEM(X448, HKDF-SHA512)"
        else -> "0x%04X".format(kemId and 0xFFFF)
    }

    @JvmStatic
    fun formatKdfName(kdfId: Int): String = when (kdfId) {
        0x0001 -> "HKDF-SHA256"
        0x0002 -> "HKDF-SHA384"
        0x0003 -> "HKDF-SHA512"
        else -> "0x%04X".format(kdfId and 0xFFFF)
    }

    @JvmStatic
    fun formatAeadName(aeadId: Int): String = when (aeadId) {
        0x0001 -> "AES-128-GCM"
        0x0002 -> "AES-256-GCM"
        0x0003 -> "ChaCha20Poly1305"
        0xFFFF -> "Export-Only"
        else -> "0x%04X".format(aeadId and 0xFFFF)
    }

    private fun skipNameUncompressed(data: ByteArray, startOffset: Int, limit: Int): Int {
        var offset = startOffset
        var steps = 0
        while (offset < limit && steps++ < 128) {
            val len = data[offset].toInt() and 0xFF
            if (len == 0) return offset + 1
            if ((len and 0xC0) != 0) return -1
            offset += 1 + len
        }
        return -1
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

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
