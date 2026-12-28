package ceui.pixiv.ui.comic.reader

import android.graphics.Color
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
import com.github.panpf.zoomimage.util.OffsetCompat
import com.github.panpf.zoomimage.view.zoom.OnViewLongPressListener
import com.github.panpf.zoomimage.view.zoom.OnViewTapListener
import com.github.panpf.zoomimage.zoom.ContentScaleCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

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

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val binding = CellComicPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.image.layoutParams = binding.image.layoutParams.apply {
            height = if (fillHeight) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        return PageHolder(
            lifecycleOwner,
            binding,
            urlResolver,
            pageSourceResolver,
            translatedPathProvider = { pageIndex -> translatedPaths[pageIndex] },
            contentScaleProvider,
            onSingleTap,
            onLongPressPage,
            onPageStatusChanged,
            indicatorColorProvider,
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
        private val urlResolver: (ComicReaderV3ViewModel.ComicPage) -> String,
        private val pageSourceResolver: suspend (ComicReaderV3ViewModel.ComicPage, String) -> PageImageSource,
        private val translatedPathProvider: (Int) -> String?,
        private val contentScaleProvider: () -> ContentScaleCompat,
        private val onSingleTap: (TapZone) -> Unit,
        private val onLongPressPage: ((Int) -> Unit)?,
        private val onPageStatusChanged: ((Int, TaskStatus) -> Unit)?,
        private val indicatorColorProvider: () -> Int,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var imageDisposable: Disposable? = null
        private var bindJob: Job? = null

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
            binding.root.tag = page
            binding.image.zoomable.setContentScale(contentScaleProvider())

            clearObservers()
            binding.reload.visibility = View.GONE

            val translatedFile = translatedPathProvider(page.index)
                ?.let(::File)
                ?.takeIf { it.isFile }
            if (translatedFile != null) {
                Timber.d("[ComicPager] page=${page.index} translated hit file=${translatedFile.name}")
                binding.image.loadZoomImage(translatedFile)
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

            val url = urlResolver(page)
            // 判定统一走 PageImageSourceResolver：本地已下载 / 本地 URL / 已缓存 → 直读，不再重新下载。
            // 判定是挂起的（要查下载库），回来时这一格可能已被复用或重绑 —— tag 不是本页就整个丢弃。
            bindJob = lifecycleOwner.lifecycleScope.launch {
                val source = pageSourceResolver(page, url)
                if (binding.root.tag !== page) return@launch
                when (source) {
                    is PageImageSource.Local -> {
                        Timber.d("[ComicPager] page=${page.index} local hit origin=${source.origin}")
                        binding.image.loadZoomImage(source.renderModel)
                        binding.progress.visibility = View.GONE
                        binding.reload.visibility = View.GONE
                        onPageStatusChanged?.invoke(page.index, TaskStatus.Finished)
                    }
                    is PageImageSource.Remote -> observeTask(page, source.task)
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

        private fun observeTask(page: ComicReaderV3ViewModel.ComicPage, task: ImageLoadTask) {
            // 上一次失败的任务在(重新)绑定时重来一次，对齐旧 TaskPool「取到 errored 即重下」。
            if (task.state.value is ImageLoadState.Error) task.retry()
            // 已下好则秒显(共享/缓存命中)。
            task.currentFile?.let { binding.image.loadZoomImage(it) }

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
                        binding.image.loadZoomImage(state.file)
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

        fun clearObservers() {
            // 判定还没回来的话一并取消，避免结果落到已经复用给别人/已重绑的格子上。
            bindJob?.cancel()
            bindJob = null
            imageDisposable?.dispose()
            imageDisposable = null
        }
    }

    companion object {
        /** userTransform 是相对「适应屏幕」基准的倍率；留一点余量，别把回弹残差当成放大。 */
        private const val ZOOMED_EPSILON = 0.01f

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
    }
}
