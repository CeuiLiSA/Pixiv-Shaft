package ceui.pixiv.utils

import android.os.Build
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.bumptech.glide.load.resource.bitmap.Downsampler
import kotlin.math.max
import kotlin.math.min

/**
 * 列表缩略图专用的有界 CenterOutside 降采样策略：
 * - 与 [DownsampleStrategy.CENTER_OUTSIDE] 一样覆盖目标框，配合 ImageView 自身的
 *   `scaleType="centerCrop"` 由 GPU 直接裁切，省掉 Glide CPU 端 `CenterCrop` 软件位图拷贝；
 * - 永不在 CPU 放大（`scale <= 1.0`），小图交由 GPU 双线性采样放大；
 * - 硬限解码单边不超过 [maxEdge]（默认 4096px），保证 API 29+ 启用
 *   [Downsampler.ALLOW_HARDWARE_CONFIG] 时即使遇到超宽本地快照也不会触发 AHardwareBuffer 纹理上限失败。
 */
internal class BoundedCenterOutsideDownsampleStrategy(
    private val maxEdge: Int = DEFAULT_MAX_EDGE,
) : DownsampleStrategy() {

    override fun getScaleFactor(
        sourceWidth: Int,
        sourceHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int,
    ): Float {
        if (sourceWidth <= 0 || sourceHeight <= 0 || requestedWidth <= 0 || requestedHeight <= 0) {
            return 1f
        }
        var scale = min(
            1.0,
            max(
                requestedWidth.toDouble() / sourceWidth.toDouble(),
                requestedHeight.toDouble() / sourceHeight.toDouble(),
            ),
        )
        if (maxEdge > 0) {
            val outMax = max(sourceWidth * scale, sourceHeight * scale)
            if (outMax > maxEdge) {
                scale *= maxEdge.toDouble() / outMax
            }
        }
        val minValidScale = 1.0 / min(sourceWidth, sourceHeight).toDouble()
        return min(1.0, max(scale, minValidScale)).toFloat()
    }

    override fun getSampleSizeRounding(
        sourceWidth: Int,
        sourceHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int,
    ): SampleSizeRounding = SampleSizeRounding.QUALITY

    override fun equals(other: Any?): Boolean =
        this === other || (other is BoundedCenterOutsideDownsampleStrategy && maxEdge == other.maxEdge)

    override fun hashCode(): Int = maxEdge

    companion object {
        /** Android 10+ (GLES 3.0+) GPU 安全纹理单边保底下限。 */
        const val DEFAULT_MAX_EDGE: Int = 4096

        @JvmField
        val INSTANCE: BoundedCenterOutsideDownsampleStrategy =
            BoundedCenterOutsideDownsampleStrategy(DEFAULT_MAX_EDGE)
    }
}

/**
 * 为已设置 `scaleType="centerCrop"` 且不需要 CPU 端位图变换（非打码、非像素取色）的列表缩略图
 * 启用 API 29+ 零拷贝 `Bitmap.Config.HARDWARE` 解码：
 * - 消除 `CenterCrop` 的软件位图分配与 CPU 重绘；
 * - 消除滚屏首帧 RenderThread `Sync (Upload Bitmaps)` 阻塞；
 * - 避免同一张缩略图同时占用 CPU Native Heap 与 GPU 纹理显存（省 ~50% 内存）。
 */
@JvmName("applyHardwareCenterCropThumbnail")
fun <T> RequestBuilder<T>.applyHardwareCenterCropThumbnail(
    enabled: Boolean = true,
): RequestBuilder<T> {
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        return this
    }
    return dontTransform()
        .downsample(BoundedCenterOutsideDownsampleStrategy.INSTANCE)
        .set(Downsampler.ALLOW_HARDWARE_CONFIG, true)
}
