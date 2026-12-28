package ceui.pixiv.ui.comic.reader

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.databinding.CellComicPageBinding
import ceui.pixiv.imageloader.Disposable
import ceui.pixiv.imageloader.ImageLoadState
import ceui.pixiv.imageloader.ImageLoadTask
import ceui.pixiv.imageloader.PageImageSource
import ceui.pixiv.imageloader.observeState
import ceui.pixiv.ui.common.keyedDiffCallback
import ceui.pixiv.ui.task.TaskStatus
import ceui.pixiv.utils.loadZoomImage
import com.bumptech.glide.Glide
import com.github.panpf.zoomimage.util.OffsetCompat
import com.github.panpf.zoomimage.view.zoom.OnViewLongPressListener
import com.github.panpf.zoomimage.view.zoom.OnViewTapListener
import com.github.panpf.zoomimage.zoom.ContentScaleCompat
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 漫画页面适配器：依赖倒置后只接 [LifecycleOwner] 与函数引用，不再引用 Fragment / Settings。
 *
 * 职责单一：把 [ComicReaderV3ViewModel.ComicPage] 渲染到 [com.github.panpf.zoomimage.GlideZoomImageView]。
 * 加载链路：URL 由 [urlResolver] 决定 → [pageSourceResolver] 判定这一页的图从哪来：本地已下载 /
 * 本地 URL / 已缓存就直接读，需要网络才落到 V3 imageloader 的进程级共享任务(去重/跨导航保留)。
 *
 * 业务规则（preview vs original / fitMode 映射）由调用方注入，符合单向依赖。
 */
class ComicPagerAdapter(
    private val lifecycleOwner: LifecycleOwner,
    private val urlResolver: (ComicReaderV3ViewModel.ComicPage) -> String,
    private val pageSourceResolver: suspend (ComicReaderV3ViewModel.ComicPage, String) -> PageImageSource,
    private val contentScaleProvider: () -> ContentScaleCompat,
    private val onSingleTap: (TapZone) -> Unit,
    private val onLongPressPage: ((Int) -> Unit)? = null,
    private val onPageStatusChanged: ((Int, TaskStatus) -> Unit)? = null,
    // 下载进度环颜色随阅读器黑/白底变化,由调用方注入(依赖倒置,不引用 Settings)。
    private val indicatorColorProvider: () -> Int = { Color.WHITE },
    // 已知页像素尺寸（至少首页可从 Illust 元数据拿到），条漫模式下用于首帧精确占位。
    private val initialPageSizeProvider: ((Int) -> Pair<Int, Int>?)? = null,
) : ListAdapter<ComicReaderV3ViewModel.ComicPage, ComicPagerAdapter.PageHolder>(DIFF) {

    enum class TapZone { Left, Center, Right }

    var fillHeight: Boolean = false
    private var translatedPaths: Map<Int, String> = emptyMap()

    fun updateTranslatedPaths(paths: Map<Int, String>) {
        val previous = translatedPaths
        if (previous == paths) return
        translatedPaths = paths
        val changedPages = computeChangedTranslatedPages(previous, paths)
        if (changedPages.isEmpty()) return
        for (pos in 0 until itemCount) {
            if (getItem(pos).index in changedPages) {
                notifyItemChanged(pos, PAYLOAD_TRANSLATION)
            }
        }
    }

    private val knownPageSizes = HashMap<Pair<Int, String>, Pair<Int, Int>>()
    private var webtoonContainerWidth: Int = 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val binding = CellComicPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        if (parent.width > 0) webtoonContainerWidth = parent.width
        val itemHeight = if (fillHeight) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        binding.root.layoutParams = binding.root.layoutParams.apply {
            height = itemHeight
        }
        binding.image.layoutParams = binding.image.layoutParams.apply {
            height = if (fillHeight) {
                ViewGroup.LayoutParams.MATCH_PARENT
            } else {
                defaultPlaceholderHeight(parent.context)
            }
        }
        return PageHolder(
            lifecycleOwner = lifecycleOwner,
            binding = binding,
            fillHeight = fillHeight,
            urlResolver = urlResolver,
            pageSourceResolver = pageSourceResolver,
            translatedPathProvider = { pageIndex -> translatedPaths[pageIndex] },
            contentScaleProvider = contentScaleProvider,
            onSingleTap = onSingleTap,
            onLongPressPage = onLongPressPage,
            onPageStatusChanged = onPageStatusChanged,
            indicatorColorProvider = indicatorColorProvider,
            initialPageSizeProvider = initialPageSizeProvider,
            firstPageSizeProvider = {
                currentList.firstOrNull()?.let { firstPage ->
                    val translatedKey = translatedPaths[0]
                    (translatedKey?.let { knownPageSizes[0 to it] })
                        ?: knownPageSizes[0 to urlResolver(firstPage)]
                } ?: initialPageSizeProvider?.invoke(0)
            },
            knownPageSizes = knownPageSizes,
            containerWidthProvider = {
                val parentWidth = (binding.root.parent as? View)?.width ?: 0
                val selfWidth = binding.root.width
                when {
                    parentWidth > 0 -> parentWidth.also { webtoonContainerWidth = it }
                    selfWidth > 0 -> selfWidth.also { webtoonContainerWidth = it }
                    webtoonContainerWidth > 0 -> webtoonContainerWidth
                    else -> binding.root.resources.displayMetrics.widthPixels
                }
            },
        )
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_TRANSLATION)) {
            holder.bind(getItem(position))
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: PageHolder) {
        holder.clearObservers()
    }

    class PageHolder(
        private val lifecycleOwner: LifecycleOwner,
        val binding: CellComicPageBinding,
        private val fillHeight: Boolean,
        private val urlResolver: (ComicReaderV3ViewModel.ComicPage) -> String,
        private val pageSourceResolver: suspend (ComicReaderV3ViewModel.ComicPage, String) -> PageImageSource,
        private val translatedPathProvider: (Int) -> String?,
        private val contentScaleProvider: () -> ContentScaleCompat,
        private val onSingleTap: (TapZone) -> Unit,
        private val onLongPressPage: ((Int) -> Unit)?,
        private val onPageStatusChanged: ((Int, TaskStatus) -> Unit)?,
        private val indicatorColorProvider: () -> Int,
        private val initialPageSizeProvider: ((Int) -> Pair<Int, Int>?)?,
        private val firstPageSizeProvider: () -> Pair<Int, Int>?,
        private val knownPageSizes: MutableMap<Pair<Int, String>, Pair<Int, Int>>,
        private val containerWidthProvider: () -> Int,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var imageDisposable: Disposable? = null
        private var bindJob: Job? = null
        private var renderJob: Job? = null

        init {
            // 原图 ↔ 译图切换时同宽高比，保留当前缩放与平移位置，避免对比时弹回 fit。
            binding.image.zoomable.setKeepTransformWhenSameAspectRatioContentSizeChanged(true)
            // OffsetCompat 是 Kotlin value class，SAM lambda 不能转换成 mangled 方法名，
            // 必须用 object expression 显式覆盖。
            binding.image.onViewTapListener = object : OnViewTapListener {
                override fun onViewTap(view: android.view.View, touchPoint: OffsetCompat) {
                    val w = binding.image.width
                    val zone = when {
                        // 放大看细节时点边缘是在找位置，不是要翻页(#1172 误触)：一律按中间处理。
                        binding.image.zoomable.userTransformState.value.scaleX > 1f + ZOOMED_EPSILON -> TapZone.Center
                        w <= 0 -> TapZone.Center
                        touchPoint.x < w / 3f -> TapZone.Left
                        touchPoint.x > w * 2f / 3f -> TapZone.Right
                        else -> TapZone.Center
                    }
                    onSingleTap(zone)
                }
            }
            binding.image.onViewLongPressListener = object : OnViewLongPressListener {
                override fun onViewLongPress(view: android.view.View, touchPoint: OffsetCompat) {
                    val current = binding.root.tag as? ComicReaderV3ViewModel.ComicPage
                    if (current != null) onLongPressPage?.invoke(current.index)
                }
            }
            binding.reload.setOnClickListener {
                val current = binding.root.tag as? ComicReaderV3ViewModel.ComicPage ?: return@setOnClickListener
                // 重绑：bind 内对 Error 终态任务会 retry()（对齐旧 TaskPool removeTask 后重下）。
                bind(current)
            }
        }

        fun bind(page: ComicReaderV3ViewModel.ComicPage) {
            val previousPage = binding.root.tag as? ComicReaderV3ViewModel.ComicPage
            binding.root.tag = page
            val contentScale = contentScaleProvider()
            binding.image.zoomable.setContentScale(contentScale)

            clearObservers()
            if (previousPage != null && previousPage.index != page.index) {
                Glide.with(binding.image).clear(binding.image)
            }
            val url = urlResolver(page)
            val translatedFile = translatedPathProvider(page.index)
                ?.let(::File)
                ?.takeIf { it.isFile }
            if (!fillHeight) {
                applyInitialWebtoonHeight(
                    page = page,
                    primaryKey = translatedFile?.absolutePath ?: url,
                    fallbackKey = url,
                    contentScale = contentScale,
                )
            }
            binding.reload.visibility = View.GONE

            if (translatedFile != null) {
                Timber.d("[ComicPager] page=${page.index} translated hit file=${translatedFile.name}")
                renderImage(page, translatedFile.absolutePath, translatedFile, contentScale)
                binding.progress.visibility = View.GONE
                binding.reload.visibility = View.GONE
                onPageStatusChanged?.invoke(page.index, TaskStatus.Finished)
                return
            }

            // 进度环着色 + 归零(确定模式,复用时避免残留上一页的百分比)。
            val indicatorColor = indicatorColorProvider()
            binding.progress.setIndicatorColor(indicatorColor)
            binding.progress.trackColor = ColorUtils.setAlphaComponent(indicatorColor, 0x33)
            binding.progress.isIndeterminate = false
            binding.progress.setProgressCompat(0, false)
            binding.progress.visibility = View.VISIBLE

            // 判定统一走 PageImageSourceResolver：本地已下载 / 本地 URL / 已缓存 → 直读，不再重新下载。
            // 判定是挂起的（要查下载库），回来时这一格可能已被复用或重绑 —— tag 不是本页就整个丢弃。
            bindJob = lifecycleOwner.lifecycleScope.launch {
                val source = pageSourceResolver(page, url)
                if (binding.root.tag !== page) return@launch
                when (source) {
                    is PageImageSource.Local -> {
                        Timber.d("[ComicPager] page=${page.index} local hit origin=${source.origin}")
                        renderImage(page, url, source.renderModel, contentScale)
                        binding.progress.visibility = View.GONE
                        binding.reload.visibility = View.GONE
                        onPageStatusChanged?.invoke(page.index, TaskStatus.Finished)
                    }
                    is PageImageSource.Remote -> observeTask(page, url, source.task, contentScale)
                    PageImageSource.Unavailable -> {
                        binding.progress.visibility = View.GONE
                        binding.reload.visibility = View.VISIBLE
                        onPageStatusChanged?.invoke(
                            page.index,
                            TaskStatus.Error(IllegalStateException("page image url unavailable")),
                        )
                    }
                }
            }
        }

        private fun observeTask(
            page: ComicReaderV3ViewModel.ComicPage,
            url: String,
            task: ImageLoadTask,
            contentScale: ContentScaleCompat,
        ) {
            // 上一次失败的任务在(重新)绑定时重来一次，对齐旧 TaskPool「取到 errored 即重下」。
            if (task.state.value is ImageLoadState.Error) task.retry()
            // 已下好则秒显(共享/缓存命中)。
            task.currentFile?.let { renderImage(page, url, it, contentScale) }

            imageDisposable = task.observeState(lifecycleOwner) { state ->
                when (state) {
                    is ImageLoadState.Loading -> {
                        val indeterminate = state.totalBytes <= 0
                        binding.progress.isIndeterminate = indeterminate
                        if (!indeterminate) {
                            binding.progress.setProgressCompat(state.percent, true)
                        }
                        binding.progress.visibility = View.VISIBLE
                        binding.reload.visibility = View.GONE
                        onPageStatusChanged?.invoke(page.index, TaskStatus.Executing(state.percent))
                    }
                    is ImageLoadState.Success -> {
                        Timber.d("[ComicPager] page=${page.index} file ready size=${state.file.length()}")
                        renderImage(page, url, state.file, contentScale)
                        binding.progress.visibility = View.GONE
                        binding.reload.visibility = View.GONE
                        onPageStatusChanged?.invoke(page.index, TaskStatus.Finished)
                    }
                    is ImageLoadState.Error -> {
                        binding.progress.visibility = View.GONE
                        binding.reload.visibility = View.VISIBLE
                        val cause = state.cause
                        onPageStatusChanged?.invoke(
                            page.index,
                            TaskStatus.Error(if (cause is Exception) cause else Exception(cause)),
                        )
                    }
                    ImageLoadState.Idle -> Unit
                }
            }
        }

        private fun applyInitialWebtoonHeight(
            page: ComicReaderV3ViewModel.ComicPage,
            primaryKey: String,
            fallbackKey: String,
            contentScale: ContentScaleCompat,
        ) {
            val width = containerWidthProvider()
            val known = knownPageSizes[page.index to primaryKey]
                ?: knownPageSizes[page.index to fallbackKey]
                ?: initialPageSizeProvider?.invoke(page.index)
            val targetHeight = if (known != null) {
                computeWebtoonImageHeight(width, known.first, known.second, contentScale)
            } else {
                val prior = firstPageSizeProvider()
                val defaultHeight = defaultPlaceholderHeight(binding.root.context)
                if (prior != null && width > 0) {
                    val maxPrior = (binding.root.resources.displayMetrics.heightPixels * 0.7f)
                        .roundToInt()
                        .coerceAtLeast(defaultHeight)
                    computeWebtoonImageHeight(width, prior.first, prior.second, contentScale)
                        .coerceIn(defaultHeight, maxPrior)
                } else {
                    defaultHeight
                }
            }
            updateImageHeightIfNeeded(targetHeight)
        }

        private fun renderImage(
            page: ComicReaderV3ViewModel.ComicPage,
            url: String,
            model: Any,
            contentScale: ContentScaleCompat,
        ) {
            if (fillHeight) {
                binding.image.loadZoomImage(model)
                return
            }
            val sizeKey = page.index to url
            renderJob?.cancel()
            renderJob = lifecycleOwner.lifecycleScope.launch {
                val cached = knownPageSizes[sizeKey]
                val resolvedSize = cached ?: decodeModelBounds(binding.root.context, model)?.also {
                    knownPageSizes[sizeKey] = it
                }
                if (binding.root.tag !== page) return@launch
                val containerWidth = containerWidthProvider()
                val targetHeight = if (resolvedSize != null) {
                    computeWebtoonImageHeight(containerWidth, resolvedSize.first, resolvedSize.second, contentScale)
                } else {
                    binding.image.layoutParams.height
                }
                if (targetHeight > 0) {
                    updateImageHeightIfNeeded(targetHeight)
                }
                val overrideSize = computeWebtoonDecodeOverride(containerWidth, targetHeight)
                binding.image.zoomable.setContentScale(resolveWebtoonContentScale(contentScale, overrideSize))
                binding.image.loadZoomImage(
                    model = model,
                    overrideSize = overrideSize,
                    onDrawableReady = { drawable ->
                        syncWebtoonHeightFromDrawable(page, sizeKey, drawable, contentScale)
                    },
                )
            }
        }

        private fun syncWebtoonHeightFromDrawable(
            page: ComicReaderV3ViewModel.ComicPage,
            sizeKey: Pair<Int, String>,
            drawable: Drawable,
            contentScale: ContentScaleCompat,
        ) {
            if (fillHeight || binding.root.tag !== page) return
            val updatedSize = resolveSyncedDrawableSize(
                cachedSize = knownPageSizes[sizeKey],
                drawableWidth = drawable.intrinsicWidth,
                drawableHeight = drawable.intrinsicHeight,
            ) ?: return
            knownPageSizes[sizeKey] = updatedSize
            val targetHeight = computeWebtoonImageHeight(
                containerWidthProvider(),
                updatedSize.first,
                updatedSize.second,
                contentScale,
            )
            updateImageHeightIfNeeded(targetHeight)
        }

        private fun updateImageHeightIfNeeded(height: Int) {
            val lp = binding.image.layoutParams
            if (lp.height != height) {
                lp.height = height
                binding.image.layoutParams = lp
            }
        }

        fun clearObservers() {
            // 判定还没回来的话一并取消，避免结果落到已经复用给别人/已重绑的格子上。
            bindJob?.cancel()
            bindJob = null
            renderJob?.cancel()
            renderJob = null
            imageDisposable?.dispose()
            imageDisposable = null
        }
    }

    companion object {
        /** userTransform 是相对「适应屏幕」基准的倍率；留一点余量，别把回弹残差当成放大。 */
        private const val ZOOMED_EPSILON = 0.01f
        private const val PLACEHOLDER_HEIGHT_DP = 240f
        private const val RATIO_DRIFT_THRESHOLD = 0.05f

        /**
         * 条漫超长图底图解码上限：超过时 Glide 仅解预览层，清晰细节交给 GlideZoomImageView
         * 自带的 SubsamplingEngine 分块按需渲染，避免超长条漫触发 HWUI 纹理上限崩溃。
         */
        internal const val MAX_WEBTOON_DECODE_EDGE = 4096

        private val PAYLOAD_TRANSLATION = Any()

        private val DIFF = keyedDiffCallback<ComicReaderV3ViewModel.ComicPage, Int> { it.index }

        internal fun computeChangedTranslatedPages(
            previous: Map<Int, String>,
            current: Map<Int, String>,
        ): Set<Int> {
            val changed = HashSet<Int>()
            for ((page, oldPath) in previous) {
                if (current[page] != oldPath) changed += page
            }
            for ((page, newPath) in current) {
                if (previous[page] != newPath) changed += page
            }
            return changed
        }

        internal fun defaultPlaceholderHeight(context: Context): Int =
            (PLACEHOLDER_HEIGHT_DP * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

        internal fun computeWebtoonImageHeight(
            containerWidth: Int,
            imageWidth: Int,
            imageHeight: Int,
            contentScale: ContentScaleCompat,
        ): Int {
            if (containerWidth <= 0 || imageWidth <= 0 || imageHeight <= 0) {
                return ViewGroup.LayoutParams.WRAP_CONTENT
            }
            if (contentScale == ContentScaleCompat.Inside && imageWidth < containerWidth) {
                return imageHeight
            }
            return (containerWidth.toDouble() * imageHeight.toDouble() / imageWidth.toDouble())
                .roundToInt()
                .coerceAtLeast(1)
        }

        internal fun computeWebtoonDecodeOverride(
            containerWidth: Int,
            targetHeight: Int,
            maxDecodeEdge: Int = MAX_WEBTOON_DECODE_EDGE,
        ): Pair<Int, Int>? {
            if (containerWidth <= 0 || targetHeight <= 0 || targetHeight <= maxDecodeEdge) return null
            return containerWidth to maxDecodeEdge
        }

        /**
         * 超长条漫被 [computeWebtoonDecodeOverride] 限制底图尺寸后，Drawable 小于容器目标盒；
         * 若仍保留 [ContentScaleCompat.Inside]，ZoomImage 会以 1:1 原尺寸居中绘制降采样底图，
         * 导致上下出现大片黑边且不触发分块解码。切为 [ContentScaleCompat.Fit] 即可按已算好的
         * 目标高（含 Inside 小图原高）精确铺合容器并激活分块。
         */
        internal fun resolveWebtoonContentScale(
            contentScale: ContentScaleCompat,
            overrideSize: Pair<Int, Int>?,
        ): ContentScaleCompat =
            if (overrideSize != null && contentScale == ContentScaleCompat.Inside) {
                ContentScaleCompat.Fit
            } else {
                contentScale
            }

        /**
         * 用相对比例差判断 Drawable 比例是否与已记录尺寸漂移：
         * 超长条漫（高宽比 ≥ 15）被 Glide 向下取整 1px 时绝对比例差易超过 0.05，
         * 按相对比例差可避免误把降采样后的小尺寸写回缓存。
         */
        internal fun resolveSyncedDrawableSize(
            cachedSize: Pair<Int, Int>?,
            drawableWidth: Int,
            drawableHeight: Int,
        ): Pair<Int, Int>? {
            if (drawableWidth <= 0 || drawableHeight <= 0) return null
            if (cachedSize == null || cachedSize.first <= 0 || cachedSize.second <= 0) {
                return drawableWidth to drawableHeight
            }
            val drawableRatio = drawableHeight.toFloat() / drawableWidth.toFloat()
            val cachedRatio = cachedSize.second.toFloat() / cachedSize.first.toFloat()
            if (abs(drawableRatio - cachedRatio) / cachedRatio <= RATIO_DRIFT_THRESHOLD) {
                return null
            }
            val swappedRatio = cachedSize.first.toFloat() / cachedSize.second.toFloat()
            return if (abs(drawableRatio - swappedRatio) / swappedRatio <= RATIO_DRIFT_THRESHOLD) {
                // EXIF 90/270 度旋转：保留原像素规模，仅交换宽高。
                cachedSize.second to cachedSize.first
            } else {
                drawableWidth to drawableHeight
            }
        }

        internal fun applyExifOrientation(
            width: Int,
            height: Int,
            orientation: Int,
        ): Pair<Int, Int> =
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_TRANSVERSE -> height to width
                else -> width to height
            }

        private suspend fun decodeModelBounds(context: Context, model: Any): Pair<Int, Int>? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    when (model) {
                        is File -> BitmapFactory.decodeFile(model.absolutePath, options)
                        is Uri -> {
                            val filePath = model.path
                            if (model.scheme == "file" && !filePath.isNullOrEmpty()) {
                                BitmapFactory.decodeFile(filePath, options)
                            } else {
                                context.contentResolver.openInputStream(model)?.use { stream ->
                                    BitmapFactory.decodeStream(stream, null, options)
                                }
                            }
                        }
                        else -> null
                    }
                    if (options.outWidth <= 0 || options.outHeight <= 0) return@runCatching null
                    val orientation = readExifOrientation(context, model)
                    applyExifOrientation(options.outWidth, options.outHeight, orientation)
                }.getOrNull()
            }

        private fun readExifOrientation(context: Context, model: Any): Int =
            runCatching {
                when (model) {
                    is File -> ExifInterface(model.absolutePath)
                    is Uri -> {
                        val filePath = model.path
                        if (model.scheme == "file" && !filePath.isNullOrEmpty()) {
                            ExifInterface(filePath)
                        } else {
                            context.contentResolver.openInputStream(model)?.use { stream ->
                                ExifInterface(stream)
                            }
                        }
                    }
                    else -> null
                }?.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                ) ?: ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }
}
