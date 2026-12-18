package ceui.lisa.http

import com.tencent.mmkv.MMKV

/**
 * 直连 ECH 配置（RFC 9849 `ECHConfigList`）的预置种子与 MMKV 持久化存储。
 *
 * Cloudflare 边缘节点（`104.18.x.x` / `172.64.x.x` / `162.159.x.x` / `188.114.x.x`）均共享
 * `public_name = cloudflare-ech.com` 的 ECH 密钥轮换；单份合法 `ECHConfigList` 可复用于
 * [CronetEdgeRouter.DIRECT_CONNECT_HOST_LIST] 下的全部 6 个 Cloudflare 域名。
 */
internal object CronetEchConfigStore {

    private const val PREF_KEY_ECH_CONFIG_B64 = "cronet_ech_config_b64_v1"
    private const val PREF_KEY_ECH_CONFIG_SOURCE = "cronet_ech_config_source_v1"
    private const val PREF_KEY_ECH_CONFIG_UPDATED_AT = "cronet_ech_config_updated_at_v1"

    /**
     * 预置的 Cloudflare ECHConfigList 种子（来自 `cloudflare-ech.com` HTTPS 记录）。
     * 即使种子随时间过期，专用 TCP 路径仍可携带该合法格式的 ECHConfig 向 Cloudflare 边缘
     * 触发 `retry_configs` 响应并换取最新 ECHConfigList。
     */
    internal const val SEED_ECH_CONFIG_BASE64 =
        "AEX+DQBBPwAgACA+K+cVs6tt4Gxtua8CPx7cG3MGeKPwcz1QNtBOCOcObgAEAAEAAQASY2xvdWRmbGFyZS1lY2guY29tAAA="

    internal const val SOURCE_SEED = "seed"
    internal const val SOURCE_QUIC_RETRY = "quic_retry"
    internal const val SOURCE_TCP_RETRY = "tcp_retry"
    internal const val SOURCE_TCP_CONFIRMED = "tcp_confirmed"
    internal const val SOURCE_SYSTEM_DNS = "system_dns"
    internal const val SOURCE_MANUAL_IMPORT = "manual_import"

    data class StoredEchConfig(
        val bytes: ByteArray,
        val source: String,
        val updatedAtMs: Long,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is StoredEchConfig) return false
            return bytes.contentEquals(other.bytes) &&
                source == other.source &&
                updatedAtMs == other.updatedAtMs
        }

        override fun hashCode(): Int {
            var result = bytes.contentHashCode()
            result = 31 * result + source.hashCode()
            result = 31 * result + updatedAtMs.hashCode()
            return result
        }
    }

    interface Persistence {
        fun load(): StoredEchConfig?
        fun save(bytes: ByteArray, source: String, updatedAtMs: Long)
        fun clear()
    }

    class MmkvPersistence : Persistence {
        override fun load(): StoredEchConfig? = runCatching {
            val mmkv = MMKV.defaultMMKV() ?: return@runCatching null
            val b64 = mmkv.decodeString(PREF_KEY_ECH_CONFIG_B64, null) ?: return@runCatching null
            val bytes = decodeBase64(b64) ?: return@runCatching null
            if (!DnsWireCodec.isValidEchConfigList(bytes)) return@runCatching null
            val source = mmkv.decodeString(PREF_KEY_ECH_CONFIG_SOURCE, null)
                ?.takeIf { it.isNotBlank() } ?: SOURCE_SEED
            val updatedAt = mmkv.decodeLong(PREF_KEY_ECH_CONFIG_UPDATED_AT, 0L)
            StoredEchConfig(bytes, source, updatedAt)
        }.getOrNull()

        override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
            if (!DnsWireCodec.isValidEchConfigList(bytes)) return
            runCatching {
                val mmkv = MMKV.defaultMMKV() ?: return@runCatching
                mmkv.encode(PREF_KEY_ECH_CONFIG_B64, encodeBase64(bytes))
                mmkv.encode(PREF_KEY_ECH_CONFIG_SOURCE, source)
                mmkv.encode(PREF_KEY_ECH_CONFIG_UPDATED_AT, updatedAtMs)
            }
        }

        override fun clear() {
            runCatching {
                val mmkv = MMKV.defaultMMKV() ?: return@runCatching
                mmkv.removeValueForKey(PREF_KEY_ECH_CONFIG_B64)
                mmkv.removeValueForKey(PREF_KEY_ECH_CONFIG_SOURCE)
                mmkv.removeValueForKey(PREF_KEY_ECH_CONFIG_UPDATED_AT)
            }
        }
    }

    @JvmStatic
    fun seedBytes(): ByteArray = decodeBase64(SEED_ECH_CONFIG_BASE64)
        ?.takeIf { DnsWireCodec.isValidEchConfigList(it) }
        ?: ByteArray(0)

    @JvmStatic
    fun loadOrSeed(persistence: Persistence = MmkvPersistence()): StoredEchConfig {
        val persisted = runCatching { persistence.load() }.getOrNull()
        if (persisted != null && DnsWireCodec.isValidEchConfigList(persisted.bytes)) {
            return persisted
        }
        return StoredEchConfig(
            bytes = seedBytes(),
            source = SOURCE_SEED,
            updatedAtMs = 0L,
        )
    }

    @JvmStatic
    fun decodeUserInput(raw: String?): ByteArray? {
        if (raw.isNullOrBlank()) return null
        var trimmed = raw.trim()
        val eqIdx = trimmed.indexOf('=')
        if (eqIdx in 1..15) {
            val prefix = trimmed.substring(0, eqIdx).trim().lowercase()
            if (prefix == "ech" || prefix == "echconfig" || prefix == "echconfiglist") {
                trimmed = trimmed.substring(eqIdx + 1).trim()
            }
        }
        trimmed = trimmed.trim().trim('"', '\'')
        if (trimmed.isEmpty()) return null

        decodeHexIfPossible(trimmed)?.takeIf { DnsWireCodec.isValidEchConfigList(it) }?.let { return it }
        decodeBase64Flexible(trimmed)?.takeIf { DnsWireCodec.isValidEchConfigList(it) }?.let { return it }
        return null
    }

    @JvmStatic
    fun encodeHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(hexChars[v ushr 4])
            out.append(hexChars[v and 0x0F])
        }
        return out.toString()
    }

    /**
     * 基于现有合法 `ECHConfigList` 构造一个 `config_id` 错配的探测配置，
     * 用于在不破坏本地存储配置的前提下，在专用 TCP 路径上强行触发边缘返回最新 `retry_configs`。
     */
    @JvmStatic
    fun buildProbeMismatchedConfig(baseBytes: ByteArray?): ByteArray {
        val src = baseBytes?.takeIf { DnsWireCodec.isValidEchConfigList(it) } ?: seedBytes()
        if (src.size < 7) return seedBytes()
        val mutated = src.copyOf()
        var pos = 2
        var flipped = false
        while (pos + 4 <= mutated.size) {
            val version = ((mutated[pos].toInt() and 0xFF) shl 8) or (mutated[pos + 1].toInt() and 0xFF)
            val entryLen = ((mutated[pos + 2].toInt() and 0xFF) shl 8) or (mutated[pos + 3].toInt() and 0xFF)
            pos += 4
            if (entryLen <= 0 || pos + entryLen > mutated.size) break
            if (version == 0xFE0D) {
                mutated[pos] = (mutated[pos].toInt() xor 0x5A).toByte()
                flipped = true
            }
            pos += entryLen
        }
        return if (flipped && DnsWireCodec.isValidEchConfigList(mutated)) mutated else seedBytes()
    }

    private fun decodeHexIfPossible(input: String): ByteArray? {
        var normalized = input.trim()
        if (normalized.startsWith("0x", ignoreCase = true)) {
            normalized = normalized.substring(2)
        }
        val compact = StringBuilder(normalized.length)
        for (ch in normalized) {
            when {
                ch.isWhitespace() || ch == ':' -> continue
                ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' -> compact.append(ch)
                else -> return null
            }
        }
        if (compact.length < 12 || compact.length % 2 != 0) return null
        val out = ByteArray(compact.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(compact[i * 2], 16)
            val lo = Character.digit(compact[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun decodeBase64Flexible(input: String): ByteArray? {
        val cleaned = input.filterNot { it.isWhitespace() }
            .replace('-', '+')
            .replace('_', '/')
        if (cleaned.isEmpty()) return null
        val mod = cleaned.length % 4
        if (mod == 1) return null
        val padded = when (mod) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return decodeBase64(padded)
    }

    private const val B64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    internal fun encodeBase64(input: ByteArray): String {
        val out = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val hasB1 = i + 1 < input.size
            val hasB2 = i + 2 < input.size
            val b1 = if (hasB1) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) input[i + 2].toInt() and 0xFF else 0

            out.append(B64_ALPHABET[b0 ushr 2])
            out.append(B64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(if (hasB1) B64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            out.append(if (hasB2) B64_ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    internal fun decodeBase64(input: String?): ByteArray? {
        if (input.isNullOrBlank()) return null
        val cleaned = input.trim().filterNot { it.isWhitespace() }
        if (cleaned.isEmpty() || cleaned.length % 4 != 0) return null
        val pad = when {
            cleaned.endsWith("==") -> 2
            cleaned.endsWith("=") -> 1
            else -> 0
        }
        val outLen = (cleaned.length / 4) * 3 - pad
        if (outLen <= 0) return null
        val out = ByteArray(outLen)
        var outIdx = 0
        var i = 0
        while (i < cleaned.length) {
            val c0 = decodeChar(cleaned[i])
            val c1 = decodeChar(cleaned[i + 1])
            val ch2 = cleaned[i + 2]
            val ch3 = cleaned[i + 3]
            val c2 = if (ch2 == '=') 0 else decodeChar(ch2)
            val c3 = if (ch3 == '=') 0 else decodeChar(ch3)
            if (c0 < 0 || c1 < 0 || c2 < 0 || c3 < 0) return null

            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (outIdx < outLen) out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            if (ch2 != '=' && outIdx < outLen) out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            if (ch3 != '=' && outIdx < outLen) out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun decodeChar(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}
