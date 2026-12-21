package ceui.lisa.http

import ceui.lisa.utils.Params
import java.io.ByteArrayOutputStream
import java.io.InputStream
import okhttp3.Request

internal object ImageProbeSample {
    const val MAX_BYTES = 1024 * 1024
    const val ILLUST_URL =
        "https://i.pximg.net/c/540x540_70/img-master/img/2019/03/30/16/33/50/73949833_p0_master1200.jpg"

    fun request(url: String): Request {
        val headers = PixivHeaders()
        return Request.Builder()
            .url(url)
            .header("referer", Params.IMAGE_REFERER)
            .header("user-agent", Params.PHONE_MODEL)
            .header("x-client-time", headers.xClientTime)
            .header("x-client-hash", headers.xClientHash)
            .build()
    }

    /** 最多读 [max] 字节，返回 (数据, 是否被截断)。 */
    fun readCapped(input: InputStream, max: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream(minOf(max, 8192))
        val buf = ByteArray(8192)
        var truncated = false
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (total + n > max) {
                out.write(buf, 0, max - total)
                truncated = true
                break
            }
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray() to truncated
    }

    /** 根据 magic bytes 识别图片格式，不是图片返回 null。 */
    fun imageMagic(b: ByteArray): String? {
        if (b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return "JPEG"
        if (b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()) return "PNG"
        if (b.size >= 12 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() && b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        ) {
            return "WebP"
        }
        if (b.size >= 4 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == '8'.code.toByte()) return "GIF"
        return null
    }
}
