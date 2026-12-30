package ceui.pixiv.ui.bulk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.Keep
import com.getkeepsafe.relinker.ReLinker
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import timber.log.Timber

/**
 * Rust GIF89a 动图编码内核的 JNI 桥接（`libshaft_ugoira.so`）。
 * 编码器源码和 AAR 构建见 [shaft-ugoira](https://github.com/wangwang-code/shaft-ugoira)。
 *
 * 相比旧的纯 Java `AnimatedGifEncoder`：
 * - 直接在 native 侧用 `zune-jpeg` / `png` 从磁盘解码，跳过 JVM `Bitmap` 分配与 GC 抖动；
 * - 使用全局 Xiaolin Wu 255 色最优调色板 + 无锁 6-bit 感知色彩 LUT + 自适应 4x4 Bayer 抖动，
 *   静止区域零闪烁且支持帧间透明差异裁剪（dirty-rect delta）；
 * - 内存按 32MB 预算分批，`rayon` 多核并行完成解码、量化映射、帧间差异与 LZW 压缩；
 * - 遇到非 JPEG/PNG 或罕见编码格式时通过 [CallbackBridge.decodeFallbackRgba] 退回 `BitmapFactory`，
 *   保证格式兼容面不低于旧实现；
 * - `onProgress` 回调中抛出的异常（如协程取消 `CancellationException`）与 `OutputStream` 异常会
 *   立即中断 native 编码并原样传播回调用方。
 */
internal object NativeUgoiraGifEncoder {

    private const val TAG = "UgoiraGifNative"
    private const val LIB_NAME = "shaft_ugoira"

    @Volatile
    private var libraryLoaded = false

    private fun ensureLoaded(context: Context?) {
        if (libraryLoaded) return
        synchronized(this) {
            if (libraryLoaded) return
            if (context != null) {
                ReLinker.loadLibrary(context, LIB_NAME)
            } else {
                System.loadLibrary(LIB_NAME)
            }
            libraryLoaded = true
        }
    }

    /**
     * 将 [files] 与对应的量化延迟 [delaysCs]（单位 10ms，即 GIF centiseconds，每项 >= 1）编码为
     * 无限循环 GIF89a 写入 [out]。**不关闭 [out]**，由调用方管理流生命周期。
     */
    fun encode(
        files: List<File>,
        delaysCs: IntArray,
        out: OutputStream,
        repeat: Int = 0,
        context: Context? = null,
        onProgress: (Int) -> Unit = {},
    ) {
        require(files.isNotEmpty()) { "no frames to encode" }
        require(files.size == delaysCs.size) {
            "frame count (${files.size}) != delay count (${delaysCs.size})"
        }
        ensureLoaded(context)
        val paths = Array(files.size) { files[it].absolutePath }
        val bridge = CallbackBridge(out, onProgress)
        nativeEncodeGif(paths, delaysCs, repeat, bridge)
    }

    private external fun nativeEncodeGif(
        paths: Array<String>,
        delaysCs: IntArray,
        repeat: Int,
        bridge: CallbackBridge,
    )

    /**
     * 供 `libshaft_ugoira.so` 在调用线程上同步回调的轻量桥接对象。
     * 所有方法签名同时由 `@Keep` 和 `proguard-rules.pro` 保护，防止 R8 裁剪或改名。
     */
    @Keep
    internal class CallbackBridge(
        private val out: OutputStream,
        private val onProgress: (Int) -> Unit,
    ) {
        fun writeChunk(buf: ByteArray, len: Int) {
            out.write(buf, 0, len)
        }

        fun reportProgress(percent: Int) {
            onProgress(percent)
        }

        /**
         * 平台兜底解码：仅当 Rust 快速解码器遇到非 JPEG/PNG（如 WebP/BMP/CMYK JPEG）时才调用。
         * 返回 `width(4B LE) + height(4B LE) + straight RGBA` 字节数组；解码失败返回 `null`（跳过该坏帧）。
         */
        fun decodeFallbackRgba(path: String): ByteArray? {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts)
            if (decoded == null) {
                Timber.tag(TAG).w("[UGOIRA] decode frame failed: %s", path)
                return null
            }
            val argb = if (decoded.config == Bitmap.Config.ARGB_8888) {
                decoded
            } else {
                decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
            }
            if (argb == null) {
                Timber.tag(TAG).w("[UGOIRA] convert frame to ARGB_8888 failed: %s", path)
                return null
            }
            return try {
                packBitmapRgba(argb)
            } finally {
                argb.recycle()
            }
        }
    }

    /** 将 ARGB_8888 位图打包为 `width(u32 LE) + height(u32 LE) + straight RGBA`。 */
    internal fun packBitmapRgba(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixelCount = w * h
        val pixels = IntArray(pixelCount)
        // getPixels 返回的是 unpremultiplied (straight) ARGB，与 Rust PNG 解码器语义完全一致。
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(8 + pixelCount * 4)
        ByteBuffer.wrap(out, 0, 8).order(ByteOrder.LITTLE_ENDIAN).putInt(w).putInt(h)
        var off = 8
        for (p in pixels) {
            out[off++] = ((p ushr 16) and 0xFF).toByte() // R
            out[off++] = ((p ushr 8) and 0xFF).toByte() // G
            out[off++] = (p and 0xFF).toByte() // B
            out[off++] = ((p ushr 24) and 0xFF).toByte() // A
        }
        return out
    }
}
