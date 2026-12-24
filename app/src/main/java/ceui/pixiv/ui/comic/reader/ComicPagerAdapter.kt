package ceui.pixiv.ui.comic.reader

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Drawable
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

    private val knownPageSizes = HashMap<Int, Pair<Int, Int>>()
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
            contentScaleProvider = contentScaleProvider,
            onSingleTap = onSingleTap,
            onLongPressPage = onLongPressPage,
            onPageStatusChanged = onPageStatusChanged,
            indicatorColorProvider = indicatorColorProvider,
            initialPageSizeProvider = initialPageSizeProvider,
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

    override fun onViewRecycled(holder: PageHolder) {
        holder.clearObservers()
    }

    class PageHolder(
        private val lifecycleOwner: LifecycleOwner,
        val binding: CellComicPageBinding,
        private val fillHeight: Boolean,
        private val urlResolver: (ComicReaderV3ViewModel.ComicPage) -> String,
        private val pageSourceResolver: suspend (ComicReaderV3ViewModel.ComicPage, String) -> PageImageSource,
        private val contentScaleProvider: () -> ContentScaleCompat,
        private val onSingleTap: (TapZone) -> Unit,
        private val onLongPressPage: ((Int) -> Unit)?,
        private val onPageStatusChanged: ((Int, TaskStatus) -> Unit)?,
        private val indicatorColorProvider: () -> Int,
        private val initialPageSizeProvider: ((Int) -> Pair<Int, Int>?)?,
        private val knownPageSizes: MutableMap<Int, Pair<Int, Int>>,
        private val containerWidthProvider: () -> Int,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var imageDisposable: Disposable? = null
        private var bindJob: Job? = null
        private var renderJob: Job? = null

        init {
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
            if (!fillHeight) {
                applyInitialWebtoonHeight(page, contentScale)
            }
            binding.reload.visibility = View.GONE
            // 进度环着色 + 归零(确定模式,复用时避免残留上一页的百分比)。
            val indicatorColor = indicatorColorProvider()
            binding.progress.setIndicatorColor(indicatorColor)
            binding.progress.trackColor = ColorUtils.setAlphaComponent(indicatorColor, 0x33)
            binding.progress.isIndeterminate = false
            binding.progress.setProgressCompat(0, false)
            binding.progress.visibility = View.VISIBLE

            val url = urlResolver(page)
            // 判定统一走 PageImageSourceResolver：本地已下载 / 本地 URL / 已缓存 → 直读，不再重新下载。
            // 判定是挂起的（要查下载库），回来时这一格可能已被复用或重绑 —— tag 不是本页就整个丢弃。
            bindJob = lifecycleOwner.lifecycleScope.launch {
                val source = pageSourceResolver(page, url)
                if (binding.root.tag !== page) return@launch
                when (source) {
                    is PageImageSource.Local -> {
                        Timber.d("[ComicPager] page=${page.index} local hit origin=${source.origin}")
                        renderImage(page, source.renderModel, contentScale)
                        binding.progress.visibility = View.GONE
                        binding.reload.visibility = View.GONE
                        onPageStatusChanged?.invoke(page.index, TaskStatus.Finished)
                    }
                    is PageImageSource.Remote -> observeTask(page, source.task, contentScale)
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
            task: ImageLoadTask,
            contentScale: ContentScaleCompat,
        ) {
            // 上一次失败的任务在(重新)绑定时重来一次，对齐旧 TaskPool「取到 errored 即重下」。
            if (task.state.value is ImageLoadState.Error) task.retry()
            // 已下好则秒显(共享/缓存命中)。
            task.currentFile?.let { renderImage(page, it, contentScale) }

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
                        renderImage(page, state.file, contentScale)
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
            contentScale: ContentScaleCompat,
        ) {
            val width = containerWidthProvider()
            val known = knownPageSizes[page.index] ?: initialPageSizeProvider?.invoke(page.index)
            val targetHeight = if (known != null) {
                computeWebtoonImageHeight(width, known.first, known.second, contentScale)
            } else {
                val prior = knownPageSizes[0] ?: initialPageSizeProvider?.invoke(0)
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
            model: Any,
            contentScale: ContentScaleCompat,
        ) {
            if (fillHeight) {
                binding.image.loadZoomImage(model)
                return
            }
            renderJob?.cancel()
            renderJob = lifecycleOwner.lifecycleScope.launch {
                val cached = knownPageSizes[page.index]
                val resolvedSize = cached ?: decodeModelBounds(binding.root.context, model)?.also {
                    knownPageSizes[page.index] = it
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
                binding.image.loadZoomImage(
                    model = model,
                    overrideSize = overrideSize,
                    onDrawableReady = { drawable ->
                        syncWebtoonHeightFromDrawable(page, drawable, contentScale)
                    },
                )
            }
        }

        private fun syncWebtoonHeightFromDrawable(
            page: ComicReaderV3ViewModel.ComicPage,
            drawable: Drawable,
            contentScale: ContentScaleCompat,
        ) {
            if (fillHeight || binding.root.tag !== page) return
            val dw = drawable.intrinsicWidth
            val dh = drawable.intrinsicHeight
            if (dw <= 0 || dh <= 0) return
            val cached = knownPageSizes[page.index]
            val drawableRatio = dh.toFloat() / dw.toFloat()
            val needsUpdate = cached == null ||
                abs(drawableRatio - cached.second.toFloat() / cached.first.toFloat()) > RATIO_DRIFT_THRESHOLD
            if (!needsUpdate) return
            val updatedSize = if (cached != null && abs(drawableRatio - cached.first.toFloat() / cached.second.toFloat()) <= RATIO_DRIFT_THRESHOLD) {
                // EXIF 90/270 度旋转：保留原像素规模，仅交换宽高。
                cached.second to cached.first
            } else {
                dw to dh
            }
            knownPageSizes[page.index] = updatedSize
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

        private val DIFF = keyedDiffCallback<ComicReaderV3ViewModel.ComicPage, Int> { it.index }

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

        private suspend fun decodeModelBounds(context: Context, model: Any): Pair<Int, Int>? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    when (model) {
                        is File -> BitmapFactory.decodeFile(model.absolutePath, options)
                        is Uri -> {
                            if (model.scheme == "file" && !model.path.isNullOrEmpty()) {
                                BitmapFactory.decodeFile(model.path, options)
                            } else {
                                context.contentResolver.openInputStream(model)?.use { stream ->
                                    BitmapFactory.decodeStream(stream, null, options)
                                }
                            }
                        }
                        else -> null
                    }
                    (options.outWidth to options.outHeight).takeIf { it.first > 0 && it.second > 0 }
                }.getOrNull()
            }
    }
}
