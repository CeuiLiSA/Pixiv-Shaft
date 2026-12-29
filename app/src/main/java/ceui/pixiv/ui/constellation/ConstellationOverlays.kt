package ceui.pixiv.ui.constellation

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.shaftapi.TagGraphItem
import ceui.pixiv.ui.common.openIllustsInViewer
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Supernova Dual-Tag Fusion Results Sheet (`Star A ✦ × ✦ Star B`).
 * Springs up right above the live starfield with a 2-column artwork masonry grid,
 * 1-tap full-screen viewer, save-as-channel, and deep Pixiv search.
 */
class ConstellationFusionSheet : V3BottomSheetBase() {

    private val model: ConstellationViewModel by viewModels({ requireParentFragment() })
    private val glide: RequestManager by lazy { Glide.with(this) }

    override val maxHeightFraction: Float = 0.86f

    private lateinit var orbAView: ImageView
    private lateinit var orbBView: ImageView
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var saveChannelBtn: TextView
    private lateinit var pixivSearchBtn: TextView
    private lateinit var loadingView: ProgressBar
    private lateinit var loadMoreBar: ProgressBar
    private lateinit var emptyLabel: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: FusionIllustAdapter

    private var currentPair: FusionPair? = null

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        BottomSheetBehavior.from(sheet).apply {
            maxWidth = requireContext().dp(620)
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        pinHostGlide(glide)
        adapter = FusionIllustAdapter(glide) { illusts, position ->
            WitHaptics.selection(recyclerView)
            openIllustsInViewer(illusts, position)
        }

        val r = ctx.dpF(28f)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF0E162B.toInt(), 0xFF070B16.toInt()),
            ).apply {
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(ctx.hairlinePx(), 0x387DD3FC)
            }
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(16))
        }

        // Handle bar
        val handle = View(ctx).apply {
            background = shape(ctx.dpF(99f), 0x45FFFFFF)
        }
        root.addView(
            handle,
            LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = ctx.dp(14)
            },
        )

        // Glowing Dual-Orb Fusion Header
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val orbStack = FrameLayout(ctx)
        orbAView = buildCircleOrb(ctx, 0xFF38BDF8.toInt())
        orbBView = buildCircleOrb(ctx, 0xFFFDE047.toInt())
        orbStack.addView(
            orbAView,
            FrameLayout.LayoutParams(ctx.dp(42), ctx.dp(42), Gravity.START or Gravity.CENTER_VERTICAL),
        )
        orbStack.addView(
            orbBView,
            FrameLayout.LayoutParams(ctx.dp(42), ctx.dp(42), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = ctx.dp(28)
            },
        )
        header.addView(orbStack, LinearLayout.LayoutParams(ctx.dp(74), ctx.dp(44)))

        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleText = ctx.label("", 16f, 700, Color.WHITE).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleText = ctx.label("", 11.5f, 500, 0xCCBAE6FD.toInt()).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
        }
        titleCol.addView(titleText, LinearLayout.LayoutParams(-1, -2))
        titleCol.addView(subtitleText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })
        header.addView(
            titleCol,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(10) },
        )

        val closeBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_black_24dp)
            imageTintList = ColorStateList.valueOf(0xCCFFFFFF.toInt())
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            background = ctx.ripple(shape(ctx.dpF(99f), 0x1EFFFFFF), shape(ctx.dpF(99f), Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale(0.92f)
            setOnClickListener {
                WitHaptics.tick(it)
                dismissAllowingStateLoss()
            }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(36)))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        // Quick Action Row: Save as Channel + Pixiv Deep Search
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        saveChannelBtn = ctx.label(
            ctx.getString(R.string.tag_constellation_fusion_save_channel),
            12f,
            700,
            0xFFFEF08A.toInt(),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(13), ctx.dp(7), ctx.dp(13), ctx.dp(7))
            background = ctx.ripple(
                shape(ctx.dpF(999f), 0x26FDE047, 0x55FDE047, ctx.hairlinePx()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.confirm(v)
                currentPair?.let { pair ->
                    val name = "${pair.starA.displayTitle} × ${pair.starB.displayTitle}"
                    model.saveFusionAsChannel(pair, name)
                }
            }
        }
        pixivSearchBtn = ctx.label(
            ctx.getString(R.string.tag_constellation_fusion_pixiv_search),
            12f,
            600,
            0xFFE2E8F0.toInt(),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(13), ctx.dp(7), ctx.dp(13), ctx.dp(7))
            background = ctx.ripple(
                shape(ctx.dpF(999f), 0x1FFFFFFF, 0x38FFFFFF, ctx.hairlinePx()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.selection(v)
                currentPair?.let { pair ->
                    startActivity(
                        Intent(ctx, SearchActivity::class.java)
                            .putExtra(Params.KEY_WORD, "${pair.starA.tag} ${pair.starB.tag}")
                            .putExtra(Params.INDEX, 0),
                    )
                }
            }
        }
        actions.addView(saveChannelBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(8) })
        actions.addView(pixivSearchBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(
            actions,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = ctx.dp(12)
                bottomMargin = ctx.dp(12)
            },
        )

        // Content Frame: Loading / Empty / 2-Column Staggered Artworks Grid
        val contentHost = FrameLayout(ctx)
        recyclerView = RecyclerView(ctx).apply {
            layoutManager = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL).apply {
                gapStrategy = StaggeredGridLayoutManager.GAP_HANDLING_MOVE_ITEMS_BETWEEN_SPANS
            }
            this.adapter = this@ConstellationFusionSheet.adapter
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, 0, 0, ctx.dp(18))
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                    val gap = ctx.dp(5)
                    outRect.set(gap, gap, gap, gap)
                }
            })
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    maybeTriggerLoadMore(rv)
                }

                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE && !rv.canScrollVertically(1)) {
                        maybeTriggerLoadMore(rv)
                    }
                }
            })
        }
        loadingView = ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(0xFF7DD3FC.toInt())
        }
        loadMoreBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(0xFF7DD3FC.toInt())
            isVisible = false
        }
        emptyLabel = ctx.label(
            ctx.getString(R.string.tag_constellation_fusion_empty),
            13f,
            500,
            0xB8CBD5E1.toInt(),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(20), ctx.dp(40), ctx.dp(20), ctx.dp(40))
            isVisible = false
        }
        contentHost.addView(recyclerView, FrameLayout.LayoutParams(-1, -1))
        contentHost.addView(loadingView, FrameLayout.LayoutParams(ctx.dp(34), ctx.dp(34), Gravity.CENTER))
        contentHost.addView(loadMoreBar, FrameLayout.LayoutParams(-1, ctx.dp(3), Gravity.BOTTOM))
        contentHost.addView(emptyLabel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        val maxGridHeight = (resources.displayMetrics.heightPixels * 0.62f).toInt()
        root.addView(contentHost, LinearLayout.LayoutParams(-1, maxGridHeight))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.uiState
                    .map { it.fusionState }
                    .distinctUntilChanged()
                    .collect { fusionState ->
                        renderFusionState(fusionState)
                    }
            }
        }
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        if (isAdded && !isStateSaved) {
            model.dismissFusion()
        }
    }

    private fun maybeTriggerLoadMore(rv: RecyclerView) {
        val ready = model.uiState.value.fusionState as? FusionFeedState.Ready ?: return
        if (!ready.hasMore || ready.isLoadingMore) return
        val lm = rv.layoutManager as? StaggeredGridLayoutManager ?: return
        val itemCount = lm.itemCount
        if (itemCount <= 0) return
        val maxLast = lm.findLastVisibleItemPositions(null).maxOrNull() ?: return
        if (maxLast >= itemCount - 6 || !rv.canScrollVertically(1)) {
            model.loadMoreFusionWorks()
        }
    }

    private fun renderFusionState(state: FusionFeedState) {
        val ctx = context ?: return
        when (state) {
            is FusionFeedState.Idle -> {
                loadMoreBar.isVisible = false
                if (isAdded) dismissAllowingStateLoss()
            }
            is FusionFeedState.Loading -> {
                bindPairHeader(state.pair)
                subtitleText.text = ctx.getString(R.string.tag_constellation_fusion_loading)
                loadingView.isVisible = true
                loadMoreBar.isVisible = false
                emptyLabel.isVisible = false
                recyclerView.isVisible = false
            }
            is FusionFeedState.Ready -> {
                bindPairHeader(state.pair)
                subtitleText.text = when (state.sourceKind) {
                    FusionSourceKind.EXACT_INTERSECTION -> ctx.getString(
                        R.string.tag_constellation_fusion_exact_count,
                        state.illusts.size,
                    )
                    FusionSourceKind.HYBRID_EXPANDED -> ctx.getString(
                        R.string.tag_constellation_fusion_hybrid_count,
                        state.exactMatchCount,
                        state.illusts.size,
                    )
                }
                loadingView.isVisible = false
                loadMoreBar.isVisible = state.isLoadingMore
                emptyLabel.isVisible = false
                recyclerView.isVisible = true
                adapter.submitList(state.illusts)
            }
            is FusionFeedState.Empty -> {
                bindPairHeader(state.pair)
                subtitleText.text = ctx.getString(R.string.tag_constellation_fusion_zero)
                loadingView.isVisible = false
                loadMoreBar.isVisible = false
                emptyLabel.isVisible = true
                emptyLabel.text = ctx.getString(R.string.tag_constellation_fusion_empty)
                recyclerView.isVisible = false
            }
            is FusionFeedState.Error -> {
                bindPairHeader(state.pair)
                subtitleText.text = ctx.getString(R.string.msg_load_fail)
                loadingView.isVisible = false
                loadMoreBar.isVisible = false
                emptyLabel.isVisible = true
                emptyLabel.text = ctx.getString(R.string.msg_load_fail)
                recyclerView.isVisible = false
            }
        }
    }

    private fun bindPairHeader(pair: FusionPair) {
        if (currentPair == pair) return
        currentPair = pair
        titleText.text = "${pair.starA.displayTitle} × ${pair.starB.displayTitle}"
        loadOrbThumb(orbAView, pair.starA.primaryPreviewUrl)
        loadOrbThumb(orbBView, pair.starB.primaryPreviewUrl)
    }

    private fun loadOrbThumb(target: ImageView, url: String?) {
        if (url.isNullOrBlank()) {
            glide.clear(target)
            target.setImageDrawable(null)
            return
        }
        glide.load(GlideUtil.getUrl(url))
            .circleCrop()
            .transition(DrawableTransitionOptions.withCrossFade(160))
            .into(target)
    }

    private fun buildCircleOrb(ctx: Context, strokeColor: Int): ImageView = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(ctx.dpF(999f), 0xFF15203B.toInt(), strokeColor, ctx.dp(2))
        setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), ctx.dp(2))
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setOval(0, 0, v.width, v.height)
            }
        }
    }

    private class FusionIllustAdapter(
        private val glide: RequestManager,
        private val onClick: (List<Illust>, Int) -> Unit,
    ) : ListAdapter<Illust, FusionIllustAdapter.VH>(ILLUST_DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = FrameLayout(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(-1, -2)
                background = shape(ctx.dpF(16f), 0xFF101930.toInt(), 0x28FFFFFF, ctx.hairlinePx())
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, ctx.dpF(16f))
                    }
                }
                isClickable = true
                isFocusable = true
                pressScale(0.97f)
            }
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val bottomScrim = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xCC060912.toInt(), Color.TRANSPARENT),
                )
            }
            val title = ctx.label("", 11.5f, 600, Color.WHITE).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val likes = ctx.label("", 10f, 600, 0xFFFDE68A.toInt()).apply {
                fontFeatureSettings = "tnum"
                setPadding(ctx.dp(7), ctx.dp(3), ctx.dp(7), ctx.dp(3))
                background = shape(ctx.dpF(99f), 0xAA070B16.toInt(), 0x33FFFFFF, ctx.hairlinePx())
            }
            card.addView(img, FrameLayout.LayoutParams(-1, ctx.dp(200)))
            card.addView(bottomScrim, FrameLayout.LayoutParams(-1, ctx.dp(56), Gravity.BOTTOM))
            card.addView(
                title,
                FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    setMargins(ctx.dp(10), 0, ctx.dp(10), ctx.dp(8))
                },
            )
            card.addView(
                likes,
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    setMargins(0, ctx.dp(8), ctx.dp(8), 0)
                },
            )
            return VH(card, img, title, likes)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            val ctx = holder.itemView.context
            val aspect = if (item.width > 0 && item.height > 0) {
                (item.height.toFloat() / item.width.toFloat()).coerceIn(0.75f, 1.55f)
            } else {
                1.18f
            }
            val colWidthPx = ((ctx.resources.displayMetrics.widthPixels - ctx.dp(52)) / 2f).coerceAtLeast(ctx.dpF(140f))
            val targetH = (colWidthPx * aspect).toInt().coerceIn(ctx.dp(140), ctx.dp(280))
            if (holder.img.layoutParams.height != targetH) {
                holder.img.layoutParams = FrameLayout.LayoutParams(-1, targetH)
            }
            val url = item.image_urls?.medium ?: item.image_urls?.square_medium
            if (!url.isNullOrBlank()) {
                glide.load(GlideUtil.getUrl(url))
                    .transition(DrawableTransitionOptions.withCrossFade(150))
                    .into(holder.img)
            } else {
                glide.clear(holder.img)
                holder.img.setImageDrawable(null)
            }
            holder.title.text = item.title.orEmpty()
            val bm = item.total_bookmarks ?: 0
            holder.likes.isVisible = bm > 0
            holder.likes.text = "♥ ${ConstellationTagNormalizer.formatCompactCount(bm)}"
            holder.itemView.setOnClickListener {
                onClick(currentList, holder.bindingAdapterPosition.coerceAtLeast(0))
            }
        }

        class VH(
            itemView: View,
            val img: ImageView,
            val title: TextView,
            val likes: TextView,
        ) : RecyclerView.ViewHolder(itemView)

        companion object {
            private val ILLUST_DIFF = object : DiffUtil.ItemCallback<Illust>() {
                override fun areItemsTheSame(oldItem: Illust, newItem: Illust): Boolean =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: Illust, newItem: Illust): Boolean =
                    oldItem.id == newItem.id &&
                        oldItem.title == newItem.title &&
                        oldItem.total_bookmarks == newItem.total_bookmarks
            }
        }
    }

    companion object {
        private const val TAG = "ConstellationFusionSheet"

        fun show(fm: FragmentManager) {
            if (fm.isStateSaved) return
            if (fm.findFragmentByTag(TAG) != null) return
            ConstellationFusionSheet().show(fm, TAG)
        }
    }
}

/**
 * Multilingual Jump-to-Any-Star Glass Search Sheet backed by `/v1/tags/suggest` + 30-Day Soul Tags.
 */
class ConstellationSearchSheet : V3BottomSheetBase() {

    private val model: ConstellationViewModel by viewModels({ requireParentFragment() })
    private val glide: RequestManager by lazy { Glide.with(this) }

    override val maxHeightFraction: Float = 0.80f

    private lateinit var searchInput: EditText
    private lateinit var loadingBar: ProgressBar
    private lateinit var soulSection: LinearLayout
    private lateinit var soulFlow: FlexboxLayout
    private lateinit var presetFlow: FlexboxLayout
    private lateinit var resultRecycler: RecyclerView
    private lateinit var suggestionAdapter: SuggestAdapter

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        BottomSheetBehavior.from(sheet).apply {
            maxWidth = requireContext().dp(560)
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        pinHostGlide(glide)
        suggestionAdapter = SuggestAdapter(glide) { item ->
            WitHaptics.confirm(resultRecycler)
            model.warpToTag(
                tag = item.name,
                knownPreviewUrl = item.preview.firstOrNull(),
                knownTranslation = item.translated_name,
            )
            dismissAllowingStateLoss()
        }

        val r = ctx.dpF(28f)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF0E162B.toInt(), 0xFF070B16.toInt()),
            ).apply {
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(ctx.hairlinePx(), 0x387DD3FC)
            }
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(18))
        }

        val handle = View(ctx).apply {
            background = shape(ctx.dpF(99f), 0x45FFFFFF)
        }
        root.addView(
            handle,
            LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = ctx.dp(14)
            },
        )

        val title = ctx.label(ctx.getString(R.string.tag_constellation_jump_title), 16.5f, 700, Color.WHITE)
        root.addView(title, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(12) })

        // Frosted Search Box
        val searchBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(12), ctx.dp(4))
            background = shape(ctx.dpF(18f), 0x1FFFFFFF, 0x387DD3FC, ctx.hairlinePx())
        }
        searchBox.addView(
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_search_black_24dp)
                imageTintList = ColorStateList.valueOf(0xCCBAE6FD.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginEnd = ctx.dp(10) },
        )
        searchInput = EditText(ctx).apply {
            hint = ctx.getString(R.string.tag_constellation_jump_hint)
            setHintTextColor(0x88CBD5E1.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = ctx.v3Font(500)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minimumHeight = ctx.dp(42)
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val q = text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) {
                        WitHaptics.confirm(v)
                        model.warpToTag(q)
                        dismissAllowingStateLoss()
                    }
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    model.onSearchQueryChanged(s?.toString().orEmpty())
                }
            })
        }
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f))
        loadingBar = ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(0xFF7DD3FC.toInt())
            isVisible = false
        }
        searchBox.addView(loadingBar, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))
        root.addView(searchBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(14) })

        // Quick-Jump Soul Tags + Curated Galactic Presets
        soulSection = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        soulSection.addView(
            ctx.label(ctx.getString(R.string.tag_constellation_soul_heading), 11.5f, 700, 0xFFFDE68A.toInt()),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(8) },
        )
        soulFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        soulSection.addView(soulFlow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(14) })

        soulSection.addView(
            ctx.label(ctx.getString(R.string.tag_constellation_presets_heading), 11.5f, 700, 0xCCBAE6FD.toInt()),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(8) },
        )
        presetFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        PRESET_STARS.forEach { (tag, labelText) ->
            presetFlow.addView(
                buildJumpChip(ctx, labelText, isSoul = false) {
                    WitHaptics.confirm(it)
                    model.warpToTag(tag = tag, knownTranslation = labelText)
                    dismissAllowingStateLoss()
                },
            )
        }
        soulSection.addView(presetFlow, LinearLayout.LayoutParams(-1, -2))
        root.addView(soulSection, LinearLayout.LayoutParams(-1, -2))

        resultRecycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = suggestionAdapter
            overScrollMode = View.OVER_SCROLL_NEVER
            isVisible = false
        }
        val listHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        root.addView(resultRecycler, LinearLayout.LayoutParams(-1, listHeight))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        model.onSearchQueryChanged("")
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.uiState
                        .map { Triple(it.searchQuery, it.searchSuggestions, it.isSearching) }
                        .distinctUntilChanged()
                        .collect { (query, suggestions, searching) ->
                            loadingBar.isVisible = searching
                            val hasQuery = query.isNotBlank()
                            soulSection.isVisible = !hasQuery
                            resultRecycler.isVisible = hasQuery
                            if (hasQuery) {
                                suggestionAdapter.submitList(suggestions)
                            }
                        }
                }
                launch {
                    model.uiState
                        .map { it.soulTags }
                        .distinctUntilChanged()
                        .collect { soulTags ->
                            bindSoulChips(soulTags)
                        }
                }
            }
        }
    }

    private fun bindSoulChips(soulTags: List<SoulTag>) {
        val ctx = context ?: return
        soulFlow.removeAllViews()
        if (soulTags.isEmpty()) {
            soulFlow.addView(
                ctx.label(ctx.getString(R.string.tag_constellation_soul_empty), 12f, 500, 0x88CBD5E1.toInt()),
            )
            return
        }
        soulTags.take(10).forEach { st ->
            soulFlow.addView(
                buildJumpChip(ctx, "★ ${st.displayTitle}", isSoul = true) {
                    WitHaptics.confirm(it)
                    model.warpToTag(st.tag, st.previewUrl, st.translatedName)
                    dismissAllowingStateLoss()
                },
            )
        }
    }

    private fun buildJumpChip(
        ctx: Context,
        text: String,
        isSoul: Boolean,
        onClick: (View) -> Unit,
    ): TextView = ctx.label(
        text,
        12.5f,
        600,
        if (isSoul) 0xFFFEF08A.toInt() else 0xFFE2E8F0.toInt(),
    ).apply {
        setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
        background = ctx.ripple(
            shape(
                ctx.dpF(999f),
                if (isSoul) 0x24FDE047 else 0x1AFFFFFF,
                if (isSoul) 0x55FDE047 else 0x33FFFFFF,
                ctx.hairlinePx(),
            ),
            shape(ctx.dpF(999f), Color.WHITE),
        )
        layoutParams = FlexboxLayout.LayoutParams(-2, -2).apply {
            marginEnd = ctx.dp(7)
            bottomMargin = ctx.dp(8)
        }
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        setOnClickListener(onClick)
    }

    private class SuggestAdapter(
        private val glide: RequestManager,
        private val onClick: (TagGraphItem) -> Unit,
    ) : ListAdapter<TagGraphItem, SuggestAdapter.VH>(SUGGEST_DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(8), ctx.dp(9), ctx.dp(8), ctx.dp(9))
                background = ctx.ripple(null, shape(ctx.dpF(14f), 0x24FFFFFF))
                isClickable = true
                isFocusable = true
            }
            val thumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = shape(ctx.dpF(99f), 0xFF17223B.toInt())
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setOval(0, 0, v.width, v.height)
                    }
                }
            }
            val textCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val title = ctx.label("", 14f, 600, Color.WHITE).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = ctx.label("", 11.5f, 500, 0x99CBD5E1.toInt()).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(title)
            textCol.addView(sub)
            val count = ctx.label("", 11.5f, 600, 0xCC7DD3FC.toInt()).apply {
                fontFeatureSettings = "tnum"
            }
            row.addView(thumb, LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38)).apply { marginEnd = ctx.dp(12) })
            row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ctx.dp(8) })
            row.addView(count, LinearLayout.LayoutParams(-2, -2))
            return VH(row, thumb, title, sub, count)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            val trans = item.translated_name?.trim()?.takeIf { it.isNotEmpty() && it != item.name }
            holder.title.text = trans ?: item.name
            holder.sub.isVisible = trans != null
            holder.sub.text = item.name
            holder.count.text = ConstellationTagNormalizer.formatCompactCount(item.work_count)
            val url = item.preview.firstOrNull { it.startsWith("https://") }
            if (url != null) {
                glide.load(GlideUtil.getUrl(url)).circleCrop().into(holder.thumb)
            } else {
                holder.thumb.setImageDrawable(null)
            }
            holder.itemView.setOnClickListener { onClick(item) }
        }

        class VH(
            itemView: View,
            val thumb: ImageView,
            val title: TextView,
            val sub: TextView,
            val count: TextView,
        ) : RecyclerView.ViewHolder(itemView)

        companion object {
            private val SUGGEST_DIFF = object : DiffUtil.ItemCallback<TagGraphItem>() {
                override fun areItemsTheSame(oldItem: TagGraphItem, newItem: TagGraphItem): Boolean =
                    oldItem.name == newItem.name

                override fun areContentsTheSame(oldItem: TagGraphItem, newItem: TagGraphItem): Boolean =
                    oldItem == newItem
            }
        }
    }

    companion object {
        private const val TAG = "ConstellationSearchSheet"

        private val PRESET_STARS = listOf(
            "初音ミク" to "初音未来",
            "星空" to "星空",
            "サイバーパンク" to "赛博朋克",
            "ブルーアーカイブ" to "蔚蓝档案",
            "透明感" to "透明感",
            "幻想" to "幻想",
            "水彩" to "水彩",
            "雨" to "雨景",
        )

        fun show(fm: FragmentManager) {
            if (fm.isStateSaved) return
            if (fm.findFragmentByTag(TAG) != null) return
            ConstellationSearchSheet().show(fm, TAG)
        }
    }
}
