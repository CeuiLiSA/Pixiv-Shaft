package ceui.lisa.transformer;

import androidx.annotation.Nullable;

import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy;

/**
 * 详情页图片降采样策略：在 {@link DownsampleStrategy#CENTER_INSIDE}（按展示框等比装入、不放大）
 * 的基础上，额外在解码阶段硬限单边上限与未压缩像素字节上限。
 *
 * <p>相比在解码后挂自定义 {@link com.bumptech.glide.load.resource.bitmap.BitmapTransformation}
 * （如 {@link LargeBitmapScaleTransformer}）：
 * <ul>
 *   <li>避免 {@code transform(...)} 覆盖 {@code optionalFitCenter()} 后回退到 Glide 默认的
 *       {@link DownsampleStrategy#CENTER_OUTSIDE} —— 后者在单 P 横图垫高盒（如 1080×1680）里
 *       会把横图解成 3920×1680（25 MB）而非实际展示的 1080×463（2 MB）；</li>
 *   <li>保持 Glide 的 {@code isScaleOnlyOrNoTransform == true}，配合 API 29+ 显式开启
 *       {@link com.bumptech.glide.load.resource.bitmap.Downsampler#ALLOW_HARDWARE_CONFIG} 启用零拷贝
 *       {@link android.graphics.Bitmap.Config#HARDWARE} 位图，消除滚屏每帧
 *       {@code prepareTree} 的 CPU→GPU 纹理反复上传与 Skia GPU 缓存抖动；</li>
 *   <li>在解码阶段直接完成降采样，同时兜住超长竖图 / 全景图超过 GPU 最大纹理边或 Canvas 绘制上限的风险。</li>
 * </ul>
 */
public final class BoundedCenterInsideDownsampleStrategy extends DownsampleStrategy {

    /** 现役 GPU 纹理单边普遍下限（与全景路径 PANORAMA_MAX_BITMAP_WIDTH 保持一致）。 */
    public static final int DEFAULT_MAX_EDGE = 8192;

    /** 单张解码位图未压缩像素上限（ARGB_8888 4 字节/像素，与原 LargeBitmapScaleTransformer 兜底一致）。 */
    public static final long DEFAULT_MAX_BYTES = 50L * 1024L * 1024L;

    public static final BoundedCenterInsideDownsampleStrategy INSTANCE =
            new BoundedCenterInsideDownsampleStrategy(DEFAULT_MAX_EDGE, DEFAULT_MAX_BYTES);

    private static final long BYTES_PER_PIXEL = 4L;

    private final int maxEdge;
    private final long maxBytes;

    public BoundedCenterInsideDownsampleStrategy(int maxEdge, long maxBytes) {
        this.maxEdge = maxEdge;
        this.maxBytes = maxBytes;
    }

    @Override
    public float getScaleFactor(int sourceWidth, int sourceHeight, int requestedWidth, int requestedHeight) {
        if (sourceWidth <= 0 || sourceHeight <= 0 || requestedWidth <= 0 || requestedHeight <= 0) {
            return 1f;
        }
        double scale = Math.min(
                1.0,
                Math.min(requestedWidth / (double) sourceWidth, requestedHeight / (double) sourceHeight)
        );
        double outWidth = sourceWidth * scale;
        double outHeight = sourceHeight * scale;
        if (maxEdge > 0) {
            double maxDim = Math.max(outWidth, outHeight);
            if (maxDim > maxEdge) {
                scale *= maxEdge / maxDim;
                outWidth = sourceWidth * scale;
                outHeight = sourceHeight * scale;
            }
        }
        if (maxBytes > 0) {
            double bytes = outWidth * outHeight * BYTES_PER_PIXEL;
            if (bytes > maxBytes) {
                scale *= Math.sqrt(maxBytes / bytes);
            }
        }
        // 防止极端纵横比把短边舍入到 0，导致 Downsampler 除零或 ImageDecoder.setTargetSize 抛异常。
        double minValidScale = 1.0 / Math.min(sourceWidth, sourceHeight);
        return (float) Math.min(1.0, Math.max(scale, minValidScale));
    }

    @Override
    public SampleSizeRounding getSampleSizeRounding(
            int sourceWidth, int sourceHeight, int requestedWidth, int requestedHeight) {
        return SampleSizeRounding.QUALITY;
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof BoundedCenterInsideDownsampleStrategy)) {
            return false;
        }
        BoundedCenterInsideDownsampleStrategy other = (BoundedCenterInsideDownsampleStrategy) obj;
        return maxEdge == other.maxEdge && maxBytes == other.maxBytes;
    }

    @Override
    public int hashCode() {
        return 31 * maxEdge + Long.hashCode(maxBytes);
    }
}
