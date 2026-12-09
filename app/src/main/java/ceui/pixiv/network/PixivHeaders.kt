package ceui.pixiv.network

import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * @author Aragaki
 *
 * thanks https://github.com/upbit/pixivpy/issues/83
 */

data class RequestNonce(
    val xClientTime: String,
    val xClientHash: String,
) {
    companion object {
        private const val HASH_SECRET =
            "28c1fdd170a5204386cb1313c7077b34f83e4aaf4aa829ce78c231e05b0bae2c"
        private val FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZZZZZ", Locale.US)

        fun build(): RequestNonce = build(ZonedDateTime.now())

        internal fun build(time: ZonedDateTime): RequestNonce {
            val formattedTime = FORMATTER.format(time)
            val hash = md5("$formattedTime$HASH_SECRET")
            return RequestNonce(formattedTime, hash)
        }
    }
}

fun md5(plainText: String): String {
    try {
        val md = MessageDigest.getInstance("MD5")
        md.update(plainText.toByteArray())
        val b = md.digest()

        var i: Int

        val buf = StringBuffer("")
        for (offset in b.indices) {
            i = b[offset].toInt()
            if (i < 0) {
                i += 256
            }
            if (i < 16) {
                buf.append("0")
            }
            buf.append(Integer.toHexString(i))
        }
        // 32位加密
        return buf.toString()
        // 16位的加密
        // return buf.toString().substring(8, 24);
    } catch (e: NoSuchAlgorithmException) {
        e.printStackTrace()
        return ""
    }
}
