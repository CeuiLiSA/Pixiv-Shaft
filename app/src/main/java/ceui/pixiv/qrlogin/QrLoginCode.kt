package ceui.pixiv.qrlogin

import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/**
 * 跨端扫码 / PIN 登录二维码载荷：`shaft-qr-login:1/<sessionId>/<targetPubKeySha256Base64Url>`。
 *
 * - `sessionId`：服务端签发的 24 字节随机标识（32 位无填充 Base64URL）。
 * - `targetKeyHash`：目标设备（如未登录 iOS）临时 P-256 公钥（65 字节 X9.63 非压缩点）的 SHA-256 摘要
 *   （32 字节 / 43 位无填充 Base64URL）。扫描端通过比对摘要防止中间人替换公钥。
 */
class QrLoginCode(
    val sessionId: String,
    val targetKeyHash: ByteString,
) {
    init {
        require(SESSION_ID_REGEX.matches(sessionId)) { "Invalid QR login sessionId" }
        require(targetKeyHash.size == HASH_BYTES) { "QR login key hash must be $HASH_BYTES bytes" }
    }

    val targetKeyHashBase64Url: String
        get() = targetKeyHash.base64Url().trimEnd('=')

    fun encode(): String = "$PROTOCOL/$sessionId/$targetKeyHashBase64Url"

    override fun equals(other: Any?): Boolean =
        other is QrLoginCode && sessionId == other.sessionId && targetKeyHash == other.targetKeyHash

    override fun hashCode(): Int = 31 * sessionId.hashCode() + targetKeyHash.hashCode()

    override fun toString(): String = "QrLoginCode(sessionId=$sessionId)"

    companion object {
        const val PROTOCOL = "shaft-qr-login:1"
        const val HASH_BYTES = 32
        const val PIN_LENGTH = 8
        private const val MAX_LENGTH = 128
        private val SESSION_ID_REGEX = Regex("^[A-Za-z0-9_-]{32}$")
        private val HASH_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
        private val PIN_REGEX = Regex("^[0-9]{8}$")
        private val BASE64URL_REGEX = Regex("^[A-Za-z0-9_-]+$")

        fun decode(raw: String): QrLoginCode? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH) return null
            val parts = trimmed.split('/')
            if (parts.size != 3 || parts[0] != PROTOCOL) return null
            val sessionId = parts[1]
            val hashEncoded = parts[2]
            if (!SESSION_ID_REGEX.matches(sessionId) || !HASH_REGEX.matches(hashEncoded)) return null
            val hash = decodeBase64UrlExact(hashEncoded, HASH_BYTES) ?: return null
            return QrLoginCode(sessionId = sessionId, targetKeyHash = hash)
        }

        /** 校验并清洗 8 位数字 PIN 码（自动忽略空格与连字符）。 */
        fun normalizePinCode(raw: String): String? {
            val digits = raw.replace(" ", "").replace("-", "").trim()
            return digits.takeIf { PIN_REGEX.matches(it) }
        }

        fun formatPin(pin: String): String {
            val digits = pin.filter { it in '0'..'9' }
            return if (digits.length == PIN_LENGTH) {
                "${digits.substring(0, 4)} ${digits.substring(4)}"
            } else {
                digits
            }
        }

        internal fun isValidSessionId(value: String): Boolean = SESSION_ID_REGEX.matches(value)

        internal fun encodeBase64Url(bytes: ByteArray): String =
            bytes.toByteString().base64Url().trimEnd('=')

        internal fun decodeBase64UrlExact(value: String, expectedBytes: Int): ByteString? {
            if (!BASE64URL_REGEX.matches(value)) return null
            val standard = value.replace('-', '+').replace('_', '/')
            val padded = standard + "=".repeat((4 - standard.length % 4) % 4)
            val decoded = padded.decodeBase64() ?: return null
            if (decoded.size != expectedBytes) return null
            if (decoded.base64Url().trimEnd('=') != value) return null
            return decoded
        }

        internal fun decodeBase64Url(value: String): ByteString? {
            if (value.isEmpty() || !BASE64URL_REGEX.matches(value)) return null
            val standard = value.replace('-', '+').replace('_', '/')
            val padded = standard + "=".repeat((4 - standard.length % 4) % 4)
            val decoded = padded.decodeBase64() ?: return null
            if (decoded.base64Url().trimEnd('=') != value) return null
            return decoded
        }
    }
}
