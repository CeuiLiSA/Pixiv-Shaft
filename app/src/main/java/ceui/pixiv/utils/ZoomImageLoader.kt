package ceui.pixiv.utils

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.SystemClock
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.github.panpf.zoomimage.GlideZoomImageView
import java.io.File
import timber.log.Timber

/**
 * 统一向 [GlideZoomImageView] 加载本地图片（[File] / [Uri] / `file:///android_asset/...`）。
 *
 * 与主业务共用同一套 Glide 内存缓存与 [com.github.panpf.zoomimage.glide.GlideTileImageCache]；
 * 源文件已在本地，关闭 Glide 磁盘缓存（[DiskCacheStrategy.NONE]）避免额外复制一份大图落盘。
 */
fun GlideZoomImageView.loadZoomImage(
    model: Any,
    requestManager: RequestManager = Glide.with(this),
    skipMemoryCache: Boolean = false,
    thumbnailModel: Any? = null,
    overrideSize: Pair<Int, Int>? = null,
    onDrawableReady: ((Drawable) -> Unit)? = null,
    onSuccess: ((DataSource) -> Unit)? = null,
    onError: ((GlideException?) -> Unit)? = null,
) {
    var request = requestManager
        .load(model)
        .diskCacheStrategy(DiskCacheStrategy.NONE)
        .fitCenter()
        .skipMemoryCache(skipMemoryCache)

    if (overrideSize != null && overrideSize.first > 0 && overrideSize.second > 0) {
        request = request.override(overrideSize.first, overrideSize.second)
    }

    if (thumbnailModel != null) {
        request = request.thumbnail(
            requestManager
                .load(thumbnailModel)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .fitCenter(),
        )
    }

    if (onDrawableReady != null || onSuccess != null || onError != null) {
        request = request.listener(
            object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable>,
                    isFirstResource: Boolean,
                ): Boolean {
                    onError?.invoke(e)
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    onDrawableReady?.invoke(resource)
                    onSuccess?.invoke(dataSource)
                    return false
                }
            },
        )
    }

    request.into(this)
}

/**
 * 把原图提前解码进 Glide 内存缓存，让二级大图页（[GlideZoomImageView]）
 * 第一次打开就命中内存缓存、秒开不黑屏 —— 与主业务共享同一套内存缓存与 BitmapPool。
 *
 * 命中前提是预加载请求与大图页 [loadZoomImage] 产出同一个 Glide EngineKey：
 * 相同 model 类型（[File] vs [Uri]）、相同 [fitCenter] 变换与屏幕尺寸；
 * 用 applicationContext 避免请求挂在非 STARTED 的 Activity 生命周期上等待。
 */
object ZoomImagePreloader {

    @JvmStatic
    fun warm(context: Context, file: File) {
        if (!file.exists() || file.length() <= 0) return
        warmModel(context, file, file.name)
    }

    /** 详情页已确认可读的本地下载 Uri，与大图页加载本地 Uri 使用同一缓存键。 */
    @JvmStatic
    fun warmUri(context: Context, uri: Uri) {
        warmModel(context, uri, uri.lastPathSegment ?: uri.toString())
    }

    private fun warmModel(context: Context, model: Any, label: String) {
        val appCtx = context.applicationContext
        val dm = appCtx.resources.displayMetrics
        val startMs = SystemClock.elapsedRealtime()
        Glide.with(appCtx)
            .load(model)
            .diskCacheStrategy(DiskCacheStrategy.NONE)
            .fitCenter()
            .listener(
                object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>,
                        isFirstResource: Boolean,
                    ): Boolean {
                        Timber.w(e, "[ZoomPreload] FAIL %s ms=%d", label, SystemClock.elapsedRealtime() - startMs)
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable,
                        model: Any,
                        target: Target<Drawable>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean,
                    ): Boolean {
                        Timber.d(
                            "[ZoomPreload] READY %s ms=%d source=%s",
                            label,
                            SystemClock.elapsedRealtime() - startMs,
                            dataSource,
                        )
                        return false
                    }
                },
            )
            .preload(dm.widthPixels, dm.heightPixels)
        Timber.d("[ZoomPreload] warm %s size=%dx%d", label, dm.widthPixels, dm.heightPixels)
    }
}
