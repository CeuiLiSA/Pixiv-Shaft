package ceui.pixiv.ui.novel.reader.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.ItemReaderSeriesRowBinding
import ceui.lisa.databinding.SheetReaderSeriesBinding
import ceui.loxia.Novel
import ceui.pixiv.cache.SeriesCache
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 回调接口 — 父 Fragment 实现此接口以接收系列列表中的选中事件。
 */
interface SeriesNavCallback {
    fun onSeriesNovelSelected(novel: Novel)
}

internal fun seriesEpisodeLabel(position: Int, descending: Boolean, total: Int): String =
    if (descending && total > 0) {
        "${(total - position).coerceAtLeast(1)}"
    } else {
        "${position + 1}"
    }

class SeriesListViewModel(
    private val seriesId: Long,
) : ViewModel() {

    sealed class State {
        object Idle : State()
        object Loading : State()

        // total = 系列总话数(content_count)，firstNovelId = 第1话 id，用于判定列表方向后
        // 标真实话号（小说系列一般升序，但不写死，靠 first_novel 反查兜底）。
        data class Loaded(
            val novels: List<Novel>,
            val total: Int,
            val firstNovelId: Long?,
            val loadingMore: Boolean,
        ) : State()
        data class Error(val message: String) : State()
    }

    private val _state = MutableLiveData<State>(State.Idle)
    val state: LiveData<State> = _state

    fun load() {
        if (_state.value !is State.Idle) return
        _state.value = State.Loading
        viewModelScope.launch {
            var last: SeriesCache.SeriesData<Novel>? = null
            try {
                // 收集可随 sheet/ViewModel 取消；SeriesCache 后台会话继续填满共享缓存。
                SeriesCache.observeNovelSeries(seriesId).collect { entry ->
                    last = entry
                    // peek 仍为空说明后台会话还没把终态写入共享缓存。
                    _state.value = State.Loaded(
                        novels = entry.items,
                        total = entry.total,
                        firstNovelId = entry.firstEpisodeId,
                        loadingMore = SeriesCache.peekNovelSeries(seriesId) == null,
                    )
                }
                val finalEntry = last
                if (finalEntry == null) {
                    _state.value = State.Error("empty")
                } else {
                    _state.value = State.Loaded(
                        novels = finalEntry.items,
                        total = finalEntry.total,
                        firstNovelId = finalEntry.firstEpisodeId,
                        loadingMore = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.e(e, "SeriesListViewModel load failed series=$seriesId")
                val partial = last
                if (partial != null && partial.items.isNotEmpty()) {
                    _state.value = State.Loaded(
                        novels = partial.items,
                        total = partial.total,
                        firstNovelId = partial.firstEpisodeId,
                        loadingMore = false,
                    )
                } else {
                    _state.value = State.Error(e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    companion object {
        fun factory(seriesId: Long): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                SeriesListViewModel(seriesId) as T
        }
    }
}

class SeriesListSheet : BottomSheetDialogFragment() {

    // edgeToEdge:让 window 画到导航栏底下,内容背景才能延伸进底部 safe area。
    override fun getTheme(): Int = R.style.ThemeOverlay_App_BottomSheetDialog_EdgeToEdge

    private var bindingRef: SheetReaderSeriesBinding? = null
    private val binding get() = bindingRef!!

    private val seriesId: Long by lazy { requireArguments().getLong(ARG_SERIES_ID) }
    private val currentNovelId: Long by lazy { requireArguments().getLong(ARG_CURRENT_NOVEL_ID) }
    private val seriesTitle: String? by lazy { requireArguments().getString(ARG_SERIES_TITLE) }

    private val viewModel: SeriesListViewModel by lazy {
        ViewModelProvider(this, SeriesListViewModel.factory(seriesId))[SeriesListViewModel::class.java]
    }

    private var seriesAdapter: SeriesAdapter? = null
    private var scrolledToCurrent = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        bindingRef = SheetReaderSeriesBinding.inflate(inflater, container, false)
        binding.title.text = seriesTitle?.takeIf { it.isNotBlank() }
            ?: getString(R.string.series_sheet_title)

        if (seriesId == 0L) {
            showEmpty(getString(R.string.series_sheet_empty))
        } else {
            viewModel.load()
        }

        viewModel.state.observe(viewLifecycleOwner) { state ->
            when (state) {
                is SeriesListViewModel.State.Idle,
                is SeriesListViewModel.State.Loading -> {
                    binding.loading.isVisible = true
                    binding.empty.isVisible = false
                    binding.listContainer.isVisible = false
                    binding.count.isVisible = false
                }
                is SeriesListViewModel.State.Loaded -> {
                    if (state.novels.isEmpty() && !state.loadingMore) {
                        showEmpty(getString(R.string.series_sheet_empty))
                    } else if (state.novels.isEmpty()) {
                        binding.loading.isVisible = true
                        binding.empty.isVisible = false
                        binding.listContainer.isVisible = false
                        binding.count.isVisible = false
                    } else {
                        showList(state.novels, state.total, state.firstNovelId, state.loadingMore)
                    }
                }
                is SeriesListViewModel.State.Error -> {
                    showEmpty(getString(R.string.series_sheet_load_failed, state.message))
                }
            }
        }
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        ReaderSheetUi.applyExpandedHeight(this)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        seriesAdapter = null
        bindingRef = null
    }

    private fun showEmpty(msg: String) {
        binding.loading.isVisible = false
        binding.listContainer.isVisible = false
        binding.empty.text = msg
        binding.empty.isVisible = true
        binding.count.isVisible = false
    }

    private fun showList(
        novels: List<Novel>,
        total: Int,
        firstNovelId: Long?,
        loadingMore: Boolean,
    ) {
        binding.loading.isVisible = false
        binding.empty.isVisible = false
        binding.count.text = getString(R.string.series_sheet_count, novels.size)
        binding.count.isVisible = true
        binding.loadingMore.isVisible = loadingMore
        val accent = ceui.lisa.utils.Common.resolveThemeAttribute(
            requireContext(),
            androidx.appcompat.R.attr.colorPrimary,
        )
        val descending = firstNovelId != null && novels.isNotEmpty() &&
            novels.first().id != firstNovelId
        val effectiveTotal = if (total > 0) total else novels.size
        binding.listContainer.isVisible = true
        val adapter = seriesAdapter
        if (adapter == null) {
            binding.list.layoutManager = LinearLayoutManager(requireContext())
            val currentIndex = novels.indexOfFirst { it.id == currentNovelId }
            seriesAdapter = SeriesAdapter(
                novels.toMutableList(),
                currentIndex,
                accent,
                descending,
                effectiveTotal,
            ) { novel ->
                (parentFragment as? SeriesNavCallback)?.onSeriesNovelSelected(novel)
                dismissAllowingStateLoss()
            }.also { binding.list.adapter = it }
            maybeScrollToCurrent(currentIndex)
        } else {
            adapter.descending = descending
            adapter.total = effectiveTotal
            val oldSize = adapter.itemCount
            val appended = adapter.appendOrReplace(novels)
            val currentIndex = novels.indexOfFirst { it.id == currentNovelId }
            adapter.updateCurrentIndex(currentIndex)
            if (appended > 0) {
                adapter.notifyItemRangeInserted(oldSize, appended)
            }
            maybeScrollToCurrent(currentIndex)
        }
    }

    private fun maybeScrollToCurrent(currentIndex: Int) {
        if (scrolledToCurrent || currentIndex < 0) return
        scrolledToCurrent = true
        binding.list.post {
            (bindingRef?.list?.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(currentIndex, 0)
        }
    }

    private class SeriesAdapter(
        private val novels: MutableList<Novel>,
        private var currentIndex: Int,
        private val accent: Int,
        var descending: Boolean,
        var total: Int,
        private val onClick: (Novel) -> Unit,
    ) : RecyclerView.Adapter<SeriesAdapter.VH>() {

        /** @return 追加条数；全量替换时已内部 notify，返回 0。 */
        fun appendOrReplace(next: List<Novel>): Int {
            if (next.size < novels.size ||
                novels.indices.any { novels[it].id != next[it].id }
            ) {
                novels.clear()
                novels.addAll(next)
                notifyDataSetChanged()
                return 0
            }
            if (next.size == novels.size) return 0
            val start = novels.size
            novels.addAll(next.subList(start, next.size))
            return next.size - start
        }

        fun updateCurrentIndex(index: Int) {
            if (currentIndex == index) return
            val old = currentIndex
            currentIndex = index
            if (old >= 0 && old < novels.size) notifyItemChanged(old)
            if (index >= 0 && index < novels.size) notifyItemChanged(index)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemReaderSeriesRowBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            )
            return VH(binding)
        }

        override fun getItemCount(): Int = novels.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val novel = novels[position]
            val ctx = holder.itemView.context
            val isCurrent = position == currentIndex
            val textPrimary = ContextCompat.getColor(ctx, R.color.v3_text_1)
            val textSecondary = ContextCompat.getColor(ctx, R.color.v3_text_3)
            holder.binding.index.text = seriesEpisodeLabel(position, descending, total)
            holder.binding.seriesTitle.text = novel.title.orEmpty()
            holder.binding.seriesTitle.setTypeface(
                holder.binding.seriesTitle.typeface,
                if (isCurrent) Typeface.BOLD else Typeface.NORMAL,
            )
            holder.binding.seriesTitle.setTextColor(if (isCurrent) accent else textPrimary)
            holder.binding.index.setTextColor(if (isCurrent) accent else textSecondary)
            holder.binding.currentBadge.isVisible = isCurrent
            if (isCurrent) {
                holder.binding.currentBadge.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 999f
                    setColor(accent)
                }
            }
            holder.itemView.setOnClickListener {
                if (!isCurrent) onClick(novel)
            }
        }

        class VH(val binding: ItemReaderSeriesRowBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        const val TAG = "SeriesListSheet"
        private const val ARG_SERIES_ID = "series_id"
        private const val ARG_CURRENT_NOVEL_ID = "current_novel_id"
        private const val ARG_SERIES_TITLE = "series_title"

        fun newInstance(
            seriesId: Long,
            currentNovelId: Long,
            seriesTitle: String? = null,
        ) = SeriesListSheet().apply {
            arguments = Bundle().apply {
                putLong(ARG_SERIES_ID, seriesId)
                putLong(ARG_CURRENT_NOVEL_ID, currentNovelId)
                putString(ARG_SERIES_TITLE, seriesTitle)
            }
        }
    }
}
