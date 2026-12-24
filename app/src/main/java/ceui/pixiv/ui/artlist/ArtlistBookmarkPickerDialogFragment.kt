package ceui.pixiv.ui.artlist

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.VActivity
import ceui.lisa.core.Container
import ceui.lisa.core.PageData
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.widget.WitSegmentedControl
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ArtlistBookmarkPickerState(
    val restrict: String = "public",
    val selectedTag: String? = null,
    val ratingFilter: String = "all",
    val hideAlreadyAdded: Boolean = false,
    val bookmarkTags: List<String> = emptyList(),
    val items: List<Illust> = emptyList(),
    val existingWorkIds: Set<Long> = emptySet(),
    val selectedIds: List<Long> = emptyList(),
    val selectedPreviewUrls: List<String> = emptyList(),
    val loadingInitial: Boolean = true,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val initialError: Boolean = false,
    val initialErrorMessage: String? = null,
    val loadMoreError: Boolean = false,
    val submitting: Boolean = false,
    val submitCompleted: Int = 0,
    val submitTotal: Int = 0,
    val submitError: String? = null,
    val completedMessage: String? = null,
) {
    val remainingCapacity: Int
        get() = (MAX_ARTLIST_CAPACITY - existingWorkIds.size).coerceAtLeast(0)

    companion object {
        const val MAX_ARTLIST_CAPACITY = 1000
    }
}

internal enum class BookmarkTileEligibility {
    SELECTABLE,
    ALREADY_IN_LIST,
    UNAVAILABLE,
}

internal fun bookmarkEligibilityOf(illust: Illust, existingIds: Set<Long>): BookmarkTileEligibility = when {
    illust.id in existingIds -> BookmarkTileEligibility.ALREADY_IN_LIST
    (illust.restrict ?: 0) != 0 || illust.isUnavailable -> BookmarkTileEligibility.UNAVAILABLE
    else -> BookmarkTileEligibility.SELECTABLE
}

internal fun filterBookmarkPickerItems(
    items: List<Illust>,
    existingIds: Set<Long>,
    hideAlreadyAdded: Boolean,
    ratingFilter: String,
    maxR18: Int,
): List<Illust> = items.filter { illust ->
    val r18Level = illust.x_restrict ?: 0
    if (maxR18 <= 0 && r18Level > 0) return@filter false
    if (hideAlreadyAdded && illust.id in existingIds) return@filter false
    when (ratingFilter) {
        "sfw" -> r18Level == 0
        "nsfw" -> r18Level > 0
        else -> true
    }
}

@HiltViewModel
internal class ArtlistBookmarkPickerModel internal constructor(
    saved: SavedStateHandle,
    private val firstPageLoader: suspend (Long, String, String?) -> ListIllust,
    private val nextPageLoader: suspend (String) -> ListIllust,
    private val tagsLoader: suspend (Long, String) -> List<String>,
    private val existingIdsLoader: suspend (Long, Long) -> Set<Long>?,
    private val batchAdder: suspend (Long, Long, List<Illust>) -> ArtlistBatchAddResponse,
    viewerUidProvider: () -> Long,
    private val stringProvider: (Int, Array<out Any>) -> String,
) : ViewModel() {

    @Inject
    constructor(
        saved: SavedStateHandle,
        appApiProvider: Provider<API>,
        sessionManager: SessionManager,
        @ApplicationContext appContext: Context,
    ) : this(
        saved = saved,
        firstPageLoader = { uid, restrict, tag -> appApiProvider.get().getUserLikeIllust(uid, restrict, tag) },
        nextPageLoader = { url -> appApiProvider.get().getNextIllust(url) },
        tagsLoader = { uid, restrict ->
            appApiProvider.get().getAllIllustBookmarkTags(uid, restrict)
                .list
                .orEmpty()
                .mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) }
                .distinct()
        },
        existingIdsLoader = { uid, listId -> ArtlistRepository.workIds(uid, listId) },
        batchAdder = { uid, listId, chunk -> ArtlistRepository.addBatch(uid, listId, chunk) },
        viewerUidProvider = { sessionManager.loggedInUid },
        stringProvider = { resId, args ->
            if (args.isEmpty()) appContext.getString(resId) else appContext.getString(resId, *args)
        },
    )

    val listId: Long = saved[ArtlistBookmarkPickerDialogFragment.ARG_LIST_ID] ?: 0L
    val listName: String = saved[ArtlistBookmarkPickerDialogFragment.ARG_LIST_NAME] ?: ""
    val listIsNsfw: Boolean = saved[ArtlistBookmarkPickerDialogFragment.ARG_LIST_IS_NSFW] ?: false
    val viewerUid: Long = saved.get<Long>("picker_uid")
        ?: viewerUidProvider().also { saved["picker_uid"] = it }

    private val initialKnownIds: Set<Long> =
        saved.get<LongArray>(ArtlistBookmarkPickerDialogFragment.ARG_KNOWN_WORK_IDS)?.toSet().orEmpty()

    private val selectedById = LinkedHashMap<Long, Illust>()
    private val tagsCacheByRestrict = HashMap<String, List<String>>()
    private var nextUrl: String? = null
    private var autoHopCount = 0
    private var fetchJob: Job? = null
    private var tagsJob: Job? = null
    private var submitJob: Job? = null

    private val mutableState = MutableStateFlow(
        ArtlistBookmarkPickerState(existingWorkIds = initialKnownIds),
    )
    val state = mutableState.asStateFlow()

    @VisibleForTesting
    internal var maxR18Provider: () -> Int = { ArtlistRepository.r18 }

    init {
        if (listId > 0L && viewerUid > 0L) {
            loadExistingWorkIds()
            loadBookmarkTags("public")
            loadInitial()
        } else {
            mutableState.value = mutableState.value.copy(loadingInitial = false)
        }
    }

    private fun loadExistingWorkIds() {
        viewModelScope.launch {
            val remote = try {
                existingIdsLoader(viewerUid, listId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (remote != null) {
                val merged = mutableState.value.existingWorkIds + remote
                // Drop any pending selection that turned out to already exist in the artlist.
                val removedAny = selectedById.keys.removeAll(merged)
                mutableState.update { cur ->
                    cur.copy(
                        existingWorkIds = merged,
                        selectedIds = if (removedAny) selectedById.keys.toList() else cur.selectedIds,
                        selectedPreviewUrls = if (removedAny) buildPreviewUrls() else cur.selectedPreviewUrls,
                    )
                }
                if (mutableState.value.hideAlreadyAdded) {
                    maybeAutoFillVisible()
                }
            }
        }
    }

    private fun loadBookmarkTags(restrict: String) {
        val cached = tagsCacheByRestrict[restrict]
        if (cached != null) {
            mutableState.update { it.copy(bookmarkTags = cached) }
            return
        }
        tagsJob?.cancel()
        tagsJob = viewModelScope.launch {
            val loaded = try {
                tagsLoader(viewerUid, restrict)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            tagsCacheByRestrict[restrict] = loaded
            if (mutableState.value.restrict == restrict) {
                mutableState.update { it.copy(bookmarkTags = loaded) }
            }
        }
    }

    fun setRestrict(restrict: String) {
        if (mutableState.value.submitting || mutableState.value.restrict == restrict) return
        mutableState.update {
            it.copy(
                restrict = restrict,
                selectedTag = null,
                bookmarkTags = tagsCacheByRestrict[restrict].orEmpty(),
            )
        }
        loadBookmarkTags(restrict)
        loadInitial()
    }

    fun setTag(tag: String?) {
        val cleaned = tag?.trim()?.takeIf { it.isNotEmpty() }
        if (mutableState.value.submitting || mutableState.value.selectedTag == cleaned) return
        mutableState.update { it.copy(selectedTag = cleaned) }
        loadInitial()
    }

    fun setRatingFilter(rating: String) {
        if (mutableState.value.submitting || mutableState.value.ratingFilter == rating) return
        autoHopCount = 0
        mutableState.update { it.copy(ratingFilter = rating) }
        maybeAutoFillVisible()
    }

    fun toggleHideAlreadyAdded() {
        if (mutableState.value.submitting) return
        autoHopCount = 0
        mutableState.update { it.copy(hideAlreadyAdded = !it.hideAlreadyAdded) }
        maybeAutoFillVisible()
    }

    fun visibleItems(): List<Illust> {
        val cur = mutableState.value
        return filterBookmarkPickerItems(
            items = cur.items,
            existingIds = cur.existingWorkIds,
            hideAlreadyAdded = cur.hideAlreadyAdded,
            ratingFilter = cur.ratingFilter,
            maxR18 = maxR18Provider(),
        )
    }

    fun loadInitial() {
        if (viewerUid <= 0L) return
        fetchJob?.cancel()
        nextUrl = null
        autoHopCount = 0
        val cur = mutableState.value
        mutableState.value = cur.copy(
            items = emptyList(),
            loadingInitial = true,
            loadingMore = false,
            hasMore = false,
            initialError = false,
            initialErrorMessage = null,
            loadMoreError = false,
        )
        fetchJob = viewModelScope.launch {
            fetchPage(reset = true)
        }
    }

    fun loadMore(fromScroll: Boolean = false) {
        val cur = mutableState.value
        val cursor = nextUrl
        if (cur.loadingInitial || cur.loadingMore || cursor.isNullOrBlank()) return
        if (fromScroll && cur.loadMoreError) return
        if (!fromScroll) autoHopCount = 0
        mutableState.value = cur.copy(loadingMore = true, loadMoreError = false)
        fetchJob = viewModelScope.launch {
            fetchPage(reset = false)
        }
    }

    private fun maybeAutoFillVisible() {
        val cur = mutableState.value
        if (cur.loadingInitial || cur.loadingMore || cur.loadMoreError || !cur.hasMore) return
        if (autoHopCount >= MAX_AUTO_FILTER_HOPS) return
        if (visibleItems().size >= MIN_VISIBLE_AUTO_FILL) return
        autoHopCount++
        loadMore(fromScroll = true)
    }

    private suspend fun fetchPage(reset: Boolean) {
        val targetRestrict = mutableState.value.restrict
        val targetTag = mutableState.value.selectedTag
        val base = if (reset) emptyList() else mutableState.value.items
        val seen = base.mapTo(HashSet(base.size)) { it.id }
        try {
            val page = if (reset) {
                firstPageLoader(viewerUid, targetRestrict, targetTag)
            } else {
                nextPageLoader(nextUrl!!)
            }
            if (mutableState.value.restrict != targetRestrict || mutableState.value.selectedTag != targetTag) {
                return
            }
            val added = page.list.orEmpty().filter { seen.add(it.id) }
            nextUrl = page.nextUrl?.takeIf { it.isNotBlank() }
            mutableState.update { cur ->
                cur.copy(
                    items = if (reset) added else base + added,
                    loadingInitial = false,
                    loadingMore = false,
                    hasMore = nextUrl != null,
                    initialError = false,
                    initialErrorMessage = null,
                    loadMoreError = false,
                )
            }
            maybeAutoFillVisible()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mutableState.value.restrict != targetRestrict || mutableState.value.selectedTag != targetTag) {
                return
            }
            mutableState.update { cur ->
                if (reset) {
                    cur.copy(
                        loadingInitial = false,
                        loadingMore = false,
                        initialError = true,
                        initialErrorMessage = e.message?.takeIf { it.isNotBlank() },
                    )
                } else {
                    cur.copy(
                        loadingMore = false,
                        loadMoreError = true,
                    )
                }
            }
        }
    }

    /** Returns true if capacity limit prevented adding the item. */
    fun toggleSelection(illust: Illust): Boolean {
        val cur = mutableState.value
        if (cur.submitting) return false
        if (bookmarkEligibilityOf(illust, cur.existingWorkIds) != BookmarkTileEligibility.SELECTABLE) return false
        if (selectedById.containsKey(illust.id)) {
            selectedById.remove(illust.id)
        } else {
            if (selectedById.size >= cur.remainingCapacity) {
                return true
            }
            selectedById[illust.id] = illust
        }
        publishSelection()
        return false
    }

    /** Toggles selection across all selectable items currently visible. Returns true if capacity capped selection. */
    fun toggleSelectAllVisible(): Boolean {
        val cur = mutableState.value
        if (cur.submitting) return false
        val selectable = visibleItems().filter {
            bookmarkEligibilityOf(it, cur.existingWorkIds) == BookmarkTileEligibility.SELECTABLE
        }
        if (selectable.isEmpty()) return false
        val allAlreadySelected = selectable.all { selectedById.containsKey(it.id) }
        var capped = false
        if (allAlreadySelected) {
            selectable.forEach { selectedById.remove(it.id) }
        } else {
            val capacity = cur.remainingCapacity
            for (item in selectable) {
                if (selectedById.containsKey(item.id)) continue
                if (selectedById.size >= capacity) {
                    capped = true
                    break
                }
                selectedById[item.id] = item
            }
        }
        publishSelection()
        return capped
    }

    fun clearSelection() {
        if (mutableState.value.submitting || selectedById.isEmpty()) return
        selectedById.clear()
        publishSelection()
    }

    fun selectedIllusts(): List<Illust> = selectedById.values.toList()

    fun selectedNsfwCount(): Int = selectedById.values.count { (it.x_restrict ?: 0) > 0 }

    fun submitSelected(sfwOnly: Boolean = false) {
        if (mutableState.value.submitting) return
        val targets = selectedById.values
            .filter { !sfwOnly || (it.x_restrict ?: 0) == 0 }
        if (targets.isEmpty()) return

        mutableState.update {
            it.copy(
                submitting = true,
                submitCompleted = 0,
                submitTotal = targets.size,
                submitError = null,
            )
        }
        submitJob = viewModelScope.launch {
            var totalAdded = 0
            var totalSkipped = 0
            var totalUnavailable = 0
            var processed = 0
            val newlyAddedIds = HashSet<Long>()
            try {
                for (chunk in targets.chunked(BATCH_CHUNK_SIZE)) {
                    val res = batchAdder(viewerUid, listId, chunk)
                    totalAdded += res.addedCount
                    totalSkipped += res.skippedCount
                    totalUnavailable += res.unavailableCount
                    newlyAddedIds.addAll(res.addedIds)
                    newlyAddedIds.addAll(res.skippedIds)
                    chunk.forEach { selectedById.remove(it.id) }
                    processed += chunk.size
                    mutableState.update { cur ->
                        cur.copy(
                            existingWorkIds = cur.existingWorkIds + newlyAddedIds,
                            selectedIds = selectedById.keys.toList(),
                            selectedPreviewUrls = buildPreviewUrls(),
                            submitCompleted = processed.coerceAtMost(targets.size),
                        )
                    }
                    if (res.limitReached) break
                }
                val skippedTotal = totalSkipped + totalUnavailable
                val msg = when {
                    totalAdded > 0 && skippedTotal > 0 ->
                        stringProvider(R.string.artlist_bookmark_picker_done_mixed, arrayOf(totalAdded, skippedTotal))
                    totalAdded > 0 ->
                        stringProvider(R.string.artlist_bookmark_picker_done_added, arrayOf(totalAdded))
                    else ->
                        stringProvider(R.string.artlist_bookmark_picker_done_none, emptyArray())
                }
                mutableState.update { cur ->
                    cur.copy(
                        submitting = false,
                        completedMessage = msg,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.update { cur ->
                    cur.copy(
                        submitting = false,
                        submitError = e.message ?: stringProvider(R.string.artlist_network_error, emptyArray()),
                    )
                }
            }
        }
    }

    fun consumeCompletedMessage() {
        mutableState.update { it.copy(completedMessage = null) }
    }

    fun consumeSubmitError() {
        mutableState.update { it.copy(submitError = null) }
    }

    private fun publishSelection() {
        mutableState.update { cur ->
            cur.copy(
                selectedIds = selectedById.keys.toList(),
                selectedPreviewUrls = buildPreviewUrls(),
                submitError = null,
            )
        }
    }

    private fun buildPreviewUrls(): List<String> =
        selectedById.values
            .toList()
            .takeLast(3)
            .mapNotNull { it.image_urls?.square_medium ?: it.image_urls?.medium }

    companion object {
        private const val BATCH_CHUNK_SIZE = 30
        private const val MAX_AUTO_FILTER_HOPS = 4
        private const val MIN_VISIBLE_AUTO_FILL = 12
    }
}

/**
 * Full-screen V3 + Liquid Glass bookmark multi-picker launched directly from [ArtlistDetailFragment].
 * Lets the curator switch between Public / Private bookmarks, filter by Pixiv bookmark tag or SFW/R-18,
 * hide already-added works, multi-select across shelves with numbered order badges, and batch-add in one tap.
 */
@AndroidEntryPoint
class ArtlistBookmarkPickerDialogFragment : DialogFragment() {
    @Inject
    lateinit var settingsProvider: SettingsProvider

    private val model: ArtlistBookmarkPickerModel by viewModels()
    private val pickerGlide: RequestManager by lazy { Glide.with(this) }

    private var gridRecycler: RecyclerView? = null
    private var gridAdapter: BookmarkGridAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, android.R.style.Theme_NoTitleBar)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val dialog = ComponentDialog(ctx, theme)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(ctx.color(R.color.v3_bg)))
            @Suppress("DEPRECATION")
            statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            navigationBarColor = Color.TRANSPARENT
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = !palette.isDark
                isAppearanceLightNavigationBars = !palette.isDark
            }
        }
        dialog.onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!model.state.value.submitting) {
                        isEnabled = false
                        dismissAllowingStateLoss()
                    }
                }
            },
        )
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val isWide = resources.configuration.screenWidthDp >= 600
        val spanCount = if (isWide) 4 else 3

        val glassRoot = WitLiquidGlassLayout(ctx).apply {
            setBackgroundColor(ctx.color(R.color.v3_bg))
            quality = WitLiquidGlassQuality.fromOrdinal(settingsProvider.current()?.liquidGlassQuality ?: 0)
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }

        val pageColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }

        // ── Top Bar ──
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(12), ctx.dp(6))
        }
        val closePill = FrameLayout(ctx).apply {
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.cancel)
            pressScale(0.92f)
            val circle = View(ctx).apply {
                background = shape(
                    ctx.dpF(999f),
                    V3Palette.withAlpha(palette.cardFill, 0.88f),
                    palette.cardHairline,
                    ctx.hairlinePx(),
                )
            }
            val icon = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close_black_24dp)
                imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_1))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(circle, FrameLayout.LayoutParams(ctx.dp(38), ctx.dp(38), Gravity.CENTER))
            addView(icon, FrameLayout.LayoutParams(ctx.dp(20), ctx.dp(20), Gravity.CENTER))
            setOnClickListener { v ->
                if (model.state.value.submitting) return@setOnClickListener
                WitHaptics.tick(v)
                dismissAllowingStateLoss()
            }
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(8), 0, ctx.dp(8), 0)
        }
        val titleView = ctx.label(
            getString(R.string.artlist_bookmark_picker_title),
            18f,
            700,
            ctx.color(R.color.v3_text_1),
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val subtitleView = ctx.label("", 12f, 500, ctx.color(R.color.v3_text_2)).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        titleCol.addView(subtitleView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })

        val selectAllBtn = ctx.label(
            getString(R.string.artlist_bookmark_picker_select_page),
            12.5f,
            600,
            palette.textAccent,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            maxLines = 1
            setPadding(ctx.dp(13), ctx.dp(4), ctx.dp(13), ctx.dp(4))
            background = ZeroPaddingInsetDrawable(
                ctx.ripple(palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()), shape(ctx.dpF(999f), Color.WHITE)),
                0,
                ctx.dp(8),
                0,
                ctx.dp(8),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.selection(v)
                val capped = model.toggleSelectAllVisible()
                if (capped) {
                    Common.showToast(
                        getString(R.string.artlist_bookmark_picker_capacity_reached, model.state.value.remainingCapacity),
                    )
                }
            }
        }
        topBar.addView(closePill, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(selectAllBtn, LinearLayout.LayoutParams(-2, ctx.dp(48)).apply { marginStart = ctx.dp(4) })
        pageColumn.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        // ── Row 1 Filter Strip: Public/Private + Rating + Hide Added ──
        val primaryFilterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val primaryFilterScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            clipToPadding = false
            setPadding(ctx.dp(16), ctx.dp(2), ctx.dp(16), ctx.dp(2))
            addView(primaryFilterRow, FrameLayout.LayoutParams(-2, -2))
        }
        pageColumn.addView(primaryFilterScroll, LinearLayout.LayoutParams(-1, -2))

        // ── Row 2 Filter Strip: Pixiv Bookmark Tags (shown when tags exist) ──
        val tagFilterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tagFilterScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(ctx.dp(16), 0, ctx.dp(16), ctx.dp(4))
            addView(tagFilterRow, FrameLayout.LayoutParams(-2, -2))
            isVisible = false
        }
        pageColumn.addView(tagFilterScroll, LinearLayout.LayoutParams(-1, -2))

        pageColumn.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()),
        )

        // ── Main Grid Stage (720dp tablet column) ──
        val stageHost = FrameLayout(ctx)
        val stageColumn = FrameLayout(ctx)
        stageHost.addView(stageColumn, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        pageColumn.addView(stageHost, LinearLayout.LayoutParams(-1, 0, 1f))

        val adapter = BookmarkGridAdapter(
            glide = pickerGlide,
            onToggle = { illust, tileView ->
                val wasSelected = illust.id in model.state.value.selectedIds
                val capped = model.toggleSelection(illust)
                if (capped) {
                    Common.showToast(
                        getString(R.string.artlist_bookmark_picker_capacity_reached, model.state.value.remainingCapacity),
                    )
                } else {
                    WitHaptics.toggle(tileView, !wasSelected)
                }
            },
            onLongPressPreview = { illust -> openWorkPreview(illust) },
            onRetryLoadMore = { model.loadMore(fromScroll = false) },
        )
        gridAdapter = adapter

        val gridLayout = GridLayoutManager(ctx, spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.isFooterPosition(position)) spanCount else 1
            }
        }
        val recycler = RecyclerView(ctx).apply {
            layoutManager = gridLayout
            this.adapter = adapter
            itemAnimator = null
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(116))
            addItemDecoration(BookmarkGridSpacingDecoration(spanCount, ctx.dp(6)))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    val total = adapter.workCount
                    if (total == 0) return
                    val lastVisible = gridLayout.findLastVisibleItemPosition()
                    if (lastVisible >= total - PREFETCH_THRESHOLD) {
                        model.loadMore(fromScroll = true)
                    }
                }
            })
        }
        gridRecycler = recycler

        val skeleton = BookmarkPickerSkeletonView(ctx, spanCount)

        val statePanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ctx.dp(32), ctx.dp(36), ctx.dp(32), ctx.dp(96))
            isVisible = false
        }
        val stateIcon = ctx.iconTile(R.drawable.ic_baseline_bookmark_24, size = 56)
        val stateMsg = ctx.label("", 14f, 400, ctx.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.55f)
        }
        val stateActionBtn = ctx.artlistButton(getString(R.string.artlist_discover_retry), primary = true) {
            val cur = model.state.value
            when {
                cur.initialError -> model.loadInitial()
                cur.hasMore -> model.loadMore(fromScroll = false)
                else -> {
                    model.setRatingFilter("all")
                    if (cur.hideAlreadyAdded) model.toggleHideAlreadyAdded()
                }
            }
        }
        statePanel.addView(stateIcon, LinearLayout.LayoutParams(ctx.dp(56), ctx.dp(56)))
        statePanel.addView(stateMsg, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(14) })
        statePanel.addView(stateActionBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(18) })

        stageColumn.addView(recycler, FrameLayout.LayoutParams(-1, -1))
        stageColumn.addView(skeleton, FrameLayout.LayoutParams(-1, -1))
        stageColumn.addView(statePanel, FrameLayout.LayoutParams(-1, -1))

        glassRoot.addView(pageColumn)

        // ── Floating Liquid Glass Bottom Selection Dock ──
        val dockGlass = WitLiquidGlassView(ctx).apply {
            elevation = ctx.dpF(8f)
            tone = WitLiquidGlassView.Tone.THEME
            isGlassInteractive = true
        }
        val dockContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(8))
        }
        val idleHintView = ctx.label(
            getString(R.string.artlist_bookmark_picker_hint_idle),
            12.5f,
            500,
            ctx.color(R.color.v3_text_2),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val activeDockRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isVisible = false
        }
        val thumbStack = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val selectedCountLabel = ctx.label("", 13f, 700, ctx.color(R.color.v3_text_1)).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val clearSelectionBtn = ctx.label(getString(R.string.artlist_search_clear), 11.5f, 600, ctx.color(R.color.v3_text_2)).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = ctx.dp(24)
            maxLines = 1
            setPadding(0, ctx.dp(1), ctx.dp(8), ctx.dp(1))
            isClickable = true
            isFocusable = true
            pressScale(0.94f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                model.clearSelection()
            }
        }
        val selectionMetaCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(selectedCountLabel, LinearLayout.LayoutParams(-2, -2))
            addView(clearSelectionBtn, LinearLayout.LayoutParams(-2, -2))
        }
        val confirmAddBtn = ctx.label("", 14f, 700, palette.onPrimary).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minHeight = ctx.dp(44)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))
            background = ctx.ripple(
                palette.pillPrimary(ctx.dpF(999f)),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.selection(v)
                confirmAndSubmit()
            }
        }
        activeDockRow.addView(thumbStack, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(2) })
        activeDockRow.addView(
            selectionMetaCol,
            LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = ctx.dp(8)
                marginEnd = ctx.dp(10)
            },
        )
        activeDockRow.addView(confirmAddBtn, LinearLayout.LayoutParams(-2, -2))

        val submitProgressBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
            isVisible = false
        }
        val submitStatusLabel = ctx.label("", 13.5f, 600, ctx.color(R.color.v3_text_1)).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
        }
        val submitProgressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(palette.primary)
            progressBackgroundTintList = ColorStateList.valueOf(palette.alpha15)
        }
        submitProgressBox.addView(submitStatusLabel, LinearLayout.LayoutParams(-1, -2))
        submitProgressBox.addView(
            submitProgressBar,
            LinearLayout.LayoutParams(ctx.dp(220), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ctx.dp(8)
            },
        )

        dockContainer.addView(idleHintView, LinearLayout.LayoutParams(-2, -2))
        dockContainer.addView(activeDockRow, LinearLayout.LayoutParams(-2, -2))
        dockContainer.addView(submitProgressBox, LinearLayout.LayoutParams(-2, -2))
        dockGlass.addView(dockContainer, FrameLayout.LayoutParams(-2, -2))

        glassRoot.addView(
            dockGlass,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                marginStart = ctx.dp(16)
                marginEnd = ctx.dp(16)
                bottomMargin = ctx.dp(16)
            },
        )

        // Responsive 720dp column sizing
        stageHost.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val w = right - left
            val capped = minOf(w, ctx.dp(720))
            if (capped > 0 && stageColumn.layoutParams.width != capped) {
                stageColumn.layoutParams = FrameLayout.LayoutParams(capped, -1, Gravity.CENTER_HORIZONTAL)
            }
            val edgePad = maxOf(ctx.dp(16), (w - ctx.dp(720)) / 2 + ctx.dp(16))
            if (primaryFilterScroll.paddingStart != edgePad) {
                primaryFilterScroll.setPaddingRelative(edgePad, ctx.dp(2), edgePad, ctx.dp(2))
            }
            if (tagFilterScroll.paddingStart != edgePad) {
                tagFilterScroll.setPaddingRelative(edgePad, 0, edgePad, ctx.dp(4))
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(glassRoot) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            topBar.setPadding(
                ctx.dp(8) + sys.left,
                ctx.dp(8) + sys.top,
                ctx.dp(12) + sys.right,
                ctx.dp(6),
            )
            recycler.updatePadding(
                left = ctx.dp(12) + sys.left,
                right = ctx.dp(12) + sys.right,
                bottom = ctx.dp(116) + sys.bottom,
            )
            dockGlass.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = sys.bottom + ctx.dp(16)
            }
            insets
        }

        // Helper for rendering primary filter bar & bookmark tag strip
        var lastPrimaryKey: Any? = null
        var lastTagsKey: Any? = null
        var lastPreviewUrls: List<String>? = null

        fun styleSmallChip(
            chip: TextView,
            selected: Boolean,
            roseAccent: Boolean = false,
        ) {
            val fg = when {
                selected && roseAccent -> ArtlistRoseAccent.textColor(palette)
                selected -> palette.textAccent
                roseAccent -> ArtlistRoseAccent.textColor(palette)
                else -> ctx.color(R.color.v3_text_2)
            }
            val fill = when {
                selected && roseAccent -> ArtlistRoseAccent.badgeFill(palette)
                selected -> palette.alpha20
                else -> palette.alpha08
            }
            val stroke = when {
                selected && roseAccent -> ArtlistRoseAccent.badgeStroke(palette)
                selected -> palette.alpha30
                roseAccent -> ArtlistRoseAccent.badgeStroke(palette)
                else -> palette.alpha15
            }
            chip.typeface = ctx.v3Font(if (selected) 700 else 500)
            chip.setTextColor(fg)
            val pill = shape(ctx.dpF(999f), fill, stroke, ctx.hairlinePx())
            chip.background = ZeroPaddingInsetDrawable(
                ctx.ripple(pill, shape(ctx.dpF(999f), Color.WHITE)),
                0,
                ctx.dp(5),
                0,
                ctx.dp(5),
            )
            chip.isSelected = selected
        }

        fun buildSmallChip(
            text: CharSequence,
            selected: Boolean,
            roseAccent: Boolean = false,
            onClick: () -> Unit,
        ): TextView = ctx.label(text, 12.5f, if (selected) 700 else 500, ctx.color(R.color.v3_text_2)).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            isSingleLine = true
            minHeight = ctx.dp(42)
            setPadding(ctx.dp(12), ctx.dp(5), ctx.dp(12), ctx.dp(5))
            styleSmallChip(this, selected = selected, roseAccent = roseAccent)
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.selection(v)
                onClick()
            }
        }

        // Persistent segmented controls + trailing toggle chip so spring glides survive state emissions.
        val restrictControl = WitSegmentedControl(ctx).apply {
            setSegmentTextSizeSp(12.5f)
            setSegmentHorizontalPaddingPx(ctx.dp(11))
            setItems(
                listOf(
                    WitSegmentedControl.Item("public", getString(R.string.artlist_bookmark_picker_public)),
                    WitSegmentedControl.Item("private", getString(R.string.artlist_bookmark_picker_private)),
                ),
            )
            setOnSegmentSelectedListener(
                object : WitSegmentedControl.OnSegmentSelectedListener {
                    override fun onSelect(index: Int, key: String) {
                        model.setRestrict(key)
                    }
                },
            )
        }
        val ratingDivider = View(ctx).apply { setBackgroundColor(palette.cardHairline) }
        val ratingControl = ArtlistRatingSegmentedControl(
            context = ctx,
            options = listOf(
                ArtlistRatingSegmentedControl.Option("all", getString(R.string.artlist_rating_all)),
                ArtlistRatingSegmentedControl.Option("sfw", getString(R.string.artlist_rating_sfw)),
                ArtlistRatingSegmentedControl.Option("nsfw", getString(R.string.artlist_rating_nsfw), roseAccent = true),
            ),
            onSelect = { key -> model.setRatingFilter(key) },
        )
        val hideDivider = View(ctx).apply { setBackgroundColor(palette.cardHairline) }
        val hideAddedChip = buildSmallChip(
            getString(R.string.artlist_bookmark_picker_hide_added),
            selected = false,
        ) { model.toggleHideAlreadyAdded() }

        primaryFilterRow.addView(restrictControl, LinearLayout.LayoutParams(-2, -2))
        primaryFilterRow.addView(
            ratingDivider,
            LinearLayout.LayoutParams(ctx.dp(1).coerceAtLeast(1), ctx.dp(16)).apply {
                marginStart = ctx.dp(8)
                marginEnd = ctx.dp(8)
            },
        )
        primaryFilterRow.addView(ratingControl, LinearLayout.LayoutParams(-2, -2))
        primaryFilterRow.addView(
            hideDivider,
            LinearLayout.LayoutParams(ctx.dp(1).coerceAtLeast(1), ctx.dp(16)).apply {
                marginStart = ctx.dp(8)
                marginEnd = ctx.dp(8)
            },
        )
        primaryFilterRow.addView(hideAddedChip, LinearLayout.LayoutParams(-2, -2))

        fun rebuildPrimaryFilters(state: ArtlistBookmarkPickerState) {
            val allowR18 = ArtlistRepository.r18 > 0
            val key = listOf(state.restrict, state.ratingFilter, state.hideAlreadyAdded, allowR18)
            if (key == lastPrimaryKey) return
            val animate = lastPrimaryKey != null
            lastPrimaryKey = key

            restrictControl.selectKey(state.restrict, animate = animate)
            ratingDivider.isVisible = allowR18
            ratingControl.isVisible = allowR18
            if (allowR18) {
                ratingControl.selectKey(state.ratingFilter, animate = animate)
            }
            styleSmallChip(hideAddedChip, selected = state.hideAlreadyAdded)
        }

        fun rebuildTagFilters(state: ArtlistBookmarkPickerState) {
            val key = state.bookmarkTags to state.selectedTag
            if (key == lastTagsKey) return
            lastTagsKey = key
            tagFilterRow.removeAllViews()
            tagFilterScroll.isVisible = state.bookmarkTags.isNotEmpty()
            if (state.bookmarkTags.isEmpty()) return

            tagFilterRow.addView(
                buildSmallChip(
                    getString(R.string.artlist_bookmark_picker_all_tags),
                    selected = state.selectedTag == null,
                ) { model.setTag(null) },
                LinearLayout.LayoutParams(-2, -2),
            )
            state.bookmarkTags.forEach { tag ->
                tagFilterRow.addView(
                    buildSmallChip(
                        "#$tag",
                        selected = state.selectedTag == tag,
                    ) { model.setTag(if (state.selectedTag == tag) null else tag) },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(7) },
                )
            }
        }

        fun rebuildThumbStack(urls: List<String>) {
            if (urls == lastPreviewUrls) return
            lastPreviewUrls = urls
            thumbStack.removeAllViews()
            thumbStack.isVisible = urls.isNotEmpty()
            urls.forEachIndexed { idx, url ->
                val ring = FrameLayout(ctx).apply {
                    background = shape(ctx.dpF(10f), ctx.color(R.color.v3_bg), ctx.color(R.color.v3_bg), ctx.dp(2))
                    setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), ctx.dp(2))
                    elevation = ctx.dpF((idx + 1).toFloat())
                }
                val img = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = shape(ctx.dpF(8f), ctx.color(R.color.v3_surface_2))
                    clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                pickerGlide.load(GlideUtil.getUrl(url))
                    .override(ctx.dp(32), ctx.dp(32))
                    .centerCrop()
                    .into(img)
                ring.addView(img, FrameLayout.LayoutParams(-1, -1))
                thumbStack.addView(
                    ring,
                    LinearLayout.LayoutParams(ctx.dp(30), ctx.dp(30)).apply {
                        if (idx > 0) marginStart = -ctx.dp(10)
                    },
                )
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    subtitleView.text = getString(
                        R.string.artlist_bookmark_picker_subtitle,
                        model.listName,
                        state.remainingCapacity,
                    )
                    rebuildPrimaryFilters(state)
                    rebuildTagFilters(state)

                    val visible = model.visibleItems()
                    val selectableVisible = visible.filter {
                        bookmarkEligibilityOf(it, state.existingWorkIds) == BookmarkTileEligibility.SELECTABLE
                    }
                    val allVisibleSelected = selectableVisible.isNotEmpty() &&
                        selectableVisible.all { it.id in state.selectedIds }
                    selectAllBtn.isVisible = !state.loadingInitial && selectableVisible.isNotEmpty() && !state.submitting
                    selectAllBtn.text = getString(
                        if (allVisibleSelected) {
                            R.string.artlist_bookmark_picker_deselect_all
                        } else {
                            R.string.artlist_bookmark_picker_select_page
                        },
                    )

                    val showSkeleton = (state.loadingInitial && state.items.isEmpty()) ||
                        (visible.isEmpty() && state.loadingMore)
                    val showError = !state.loadingInitial && state.initialError && state.items.isEmpty()
                    val showEmpty = !state.loadingInitial && !state.loadingMore && !state.initialError && visible.isEmpty()
                    val showGrid = !showSkeleton && !showError && !showEmpty

                    skeleton.isVisible = showSkeleton
                    recycler.isVisible = showGrid
                    statePanel.isVisible = showError || showEmpty

                    if (showError) {
                        stateMsg.text = state.initialErrorMessage ?: getString(R.string.artlist_network_error)
                        stateActionBtn.setText(R.string.artlist_discover_retry)
                        stateActionBtn.isVisible = true
                    } else if (showEmpty) {
                        val allAlreadyIn = state.items.isNotEmpty() && state.hideAlreadyAdded
                        stateMsg.text = getString(
                            if (allAlreadyIn) {
                                R.string.artlist_bookmark_picker_empty_all_added
                            } else {
                                R.string.artlist_bookmark_picker_empty
                            },
                        )
                        if (state.hasMore) {
                            stateActionBtn.setText(R.string.artlist_bookmark_picker_load_more)
                            stateActionBtn.isVisible = true
                        } else {
                            stateActionBtn.setText(R.string.artlist_group_reset_filter)
                            stateActionBtn.isVisible = state.ratingFilter != "all" || state.hideAlreadyAdded
                        }
                    }

                    adapter.submit(
                        items = visible,
                        existingIds = state.existingWorkIds,
                        selectedIds = state.selectedIds,
                        hasMore = state.hasMore,
                        loadingMore = state.loadingMore,
                        loadMoreError = state.loadMoreError,
                    )

                    // Update Liquid Glass Bottom Dock
                    val count = state.selectedIds.size
                    submitProgressBox.isVisible = state.submitting
                    activeDockRow.isVisible = !state.submitting && count > 0
                    idleHintView.isVisible = !state.submitting && count == 0
                    if (state.submitting) {
                        submitStatusLabel.text = getString(
                            R.string.artlist_bookmark_picker_adding,
                            state.submitCompleted,
                            state.submitTotal,
                        )
                        submitProgressBar.max = state.submitTotal.coerceAtLeast(1)
                        submitProgressBar.progress = state.submitCompleted.coerceIn(0, submitProgressBar.max)
                    } else if (count > 0) {
                        rebuildThumbStack(state.selectedPreviewUrls)
                        selectedCountLabel.text = getString(R.string.artlist_bookmark_picker_selected_count, count)
                        confirmAddBtn.text = getString(R.string.artlist_bookmark_picker_confirm, count)
                    }

                    state.submitError?.let { err ->
                        model.consumeSubmitError()
                        Common.showToast(err)
                    }
                    state.completedMessage?.let { msg ->
                        model.consumeCompletedMessage()
                        WitHaptics.confirm(glassRoot)
                        Common.showToast(msg)
                        dismissAllowingStateLoss()
                    }
                }
            }
        }

        return glassRoot
    }

    private fun confirmAndSubmit() {
        val selected = model.selectedIllusts()
        if (selected.isEmpty() || model.state.value.submitting) return
        val nsfwCount = model.selectedNsfwCount()
        if (!model.listIsNsfw && nsfwCount > 0) {
            val sfwCount = selected.size - nsfwCount
            val builder = WitDialog.MessageDialogBuilder(requireContext())
                .setTitle(R.string.artlist_bookmark_picker_nsfw_guard_title)
                .setMessage(getString(R.string.artlist_bookmark_picker_nsfw_guard_msg, nsfwCount))
                .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            if (sfwCount > 0) {
                builder.addAction(
                    0,
                    getString(R.string.artlist_bookmark_picker_nsfw_guard_sfw_only, sfwCount),
                    WitDialogAction.ACTION_PROP_POSITIVE,
                ) { d, _ ->
                    d.dismiss()
                    model.submitSelected(sfwOnly = true)
                }
            }
            builder.addAction(
                0,
                getString(R.string.artlist_bookmark_picker_nsfw_guard_all, selected.size),
                if (sfwCount > 0) WitDialogAction.ACTION_PROP_NEUTRAL else WitDialogAction.ACTION_PROP_POSITIVE,
            ) { d, _ ->
                d.dismiss()
                model.submitSelected(sfwOnly = false)
            }
            builder.show()
            return
        }
        model.submitSelected(sfwOnly = false)
    }

    private fun openWorkPreview(illust: Illust) {
        val uuid = UUID.randomUUID().toString()
        Container.get().addPageToMap(PageData(uuid, null, listOf(illust)))
        startActivity(
            Intent(requireContext(), VActivity::class.java).apply {
                putExtra(Params.POSITION, 0)
                putExtra(Params.PAGE_UUID, uuid)
            },
        )
    }

    override fun onDestroyView() {
        gridRecycler?.adapter = null
        gridRecycler = null
        gridAdapter = null
        super.onDestroyView()
    }

    private class BookmarkGridAdapter(
        private val glide: RequestManager,
        private val onToggle: (Illust, View) -> Unit,
        private val onLongPressPreview: (Illust) -> Unit,
        private val onRetryLoadMore: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<Illust> = emptyList()
        private var existingIds: Set<Long> = emptySet()
        private var selectionOrderById: Map<Long, Int> = emptyMap()
        private var hasMore = false
        private var loadingMore = false
        private var loadMoreError = false

        init {
            setHasStableIds(true)
        }

        val workCount: Int get() = items.size

        fun isFooterPosition(position: Int): Boolean = hasFooter() && position == items.size

        private fun hasFooter(): Boolean = loadingMore || loadMoreError || hasMore

        fun submit(
            items: List<Illust>,
            existingIds: Set<Long>,
            selectedIds: List<Long>,
            hasMore: Boolean,
            loadingMore: Boolean,
            loadMoreError: Boolean,
        ) {
            val oldItems = this.items
            val oldExisting = this.existingIds
            val oldOrderMap = this.selectionOrderById
            val oldHadFooter = hasFooter()
            val oldFooterState = Triple(this.loadingMore, this.loadMoreError, this.hasMore)

            val newOrderMap = HashMap<Long, Int>(selectedIds.size)
            selectedIds.forEachIndexed { idx, id -> newOrderMap[id] = idx + 1 }
            val newHasFooter = loadingMore || loadMoreError || hasMore
            val newFooterState = Triple(loadingMore, loadMoreError, hasMore)

            val sameOrder = oldItems.size == items.size &&
                oldItems.indices.all { oldItems[it].id == items[it].id }
            val isTailAppend = !sameOrder &&
                items.size > oldItems.size &&
                oldItems.indices.all { oldItems[it].id == items[it].id }

            this.items = items
            this.existingIds = existingIds
            this.selectionOrderById = newOrderMap
            this.hasMore = hasMore
            this.loadingMore = loadingMore
            this.loadMoreError = loadMoreError

            when {
                sameOrder -> {
                    for (i in items.indices) {
                        val id = items[i].id
                        val orderChanged = oldOrderMap[id] != newOrderMap[id]
                        val existChanged = (id in oldExisting) != (id in existingIds)
                        if (orderChanged || existChanged) {
                            notifyItemChanged(i, PAYLOAD_SELECTION)
                        }
                    }
                    when {
                        !oldHadFooter && newHasFooter -> notifyItemInserted(items.size)
                        oldHadFooter && !newHasFooter -> notifyItemRemoved(items.size)
                        oldHadFooter && newHasFooter && oldFooterState != newFooterState ->
                            notifyItemChanged(items.size)
                    }
                }
                isTailAppend -> {
                    if (oldHadFooter) notifyItemRemoved(oldItems.size)
                    notifyItemRangeInserted(oldItems.size, items.size - oldItems.size)
                    for (i in oldItems.indices) {
                        val id = items[i].id
                        val orderChanged = oldOrderMap[id] != newOrderMap[id]
                        val existChanged = (id in oldExisting) != (id in existingIds)
                        if (orderChanged || existChanged) {
                            notifyItemChanged(i, PAYLOAD_SELECTION)
                        }
                    }
                    if (newHasFooter) notifyItemInserted(items.size)
                }
                else -> notifyDataSetChanged()
            }
        }

        override fun getItemCount(): Int = items.size + if (hasFooter()) 1 else 0

        override fun getItemId(position: Int): Long =
            if (isFooterPosition(position)) FOOTER_ITEM_ID else items[position].id

        override fun getItemViewType(position: Int): Int =
            if (isFooterPosition(position)) VIEW_FOOTER else VIEW_TILE

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == VIEW_FOOTER) {
                FooterHolder(BookmarkFooterView(parent.context))
            } else {
                TileHolder(BookmarkTileView(parent.context, glide))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is TileHolder -> {
                    val item = items[position]
                    val eligibility = bookmarkEligibilityOf(item, existingIds)
                    val order = selectionOrderById[item.id] ?: 0
                    holder.tile.bind(
                        illust = item,
                        eligibility = eligibility,
                        selectionOrder = order,
                        onToggle = { onToggle(item, holder.tile) },
                        onLongPress = { onLongPressPreview(item) },
                    )
                }
                is FooterHolder -> holder.footer.bind(loadingMore, loadMoreError, hasMore, onRetryLoadMore)
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (holder is TileHolder && position < items.size && payloads.contains(PAYLOAD_SELECTION)) {
                val item = items[position]
                val eligibility = bookmarkEligibilityOf(item, existingIds)
                val order = selectionOrderById[item.id] ?: 0
                holder.tile.bindSelectionState(
                    eligibility = eligibility,
                    selectionOrder = order,
                    onToggle = { onToggle(item, holder.tile) },
                )
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is TileHolder) holder.tile.recycle()
        }

        private class TileHolder(val tile: BookmarkTileView) : RecyclerView.ViewHolder(tile)
        private class FooterHolder(val footer: BookmarkFooterView) : RecyclerView.ViewHolder(footer)

        companion object {
            private const val VIEW_TILE = 0
            private const val VIEW_FOOTER = 1
            private const val FOOTER_ITEM_ID = -1L
            private const val PAYLOAD_SELECTION = "selection"
        }
    }

    private class BookmarkTileView(
        context: Context,
        private val glide: RequestManager,
    ) : FrameLayout(context) {
        private val palette = V3Palette.from(context)
        private var boundUrl: String? = null
        private var lastSelected = false

        private val frameBorder = View(context).apply {
            background = shape(
                context.dpF(14f),
                Color.TRANSPARENT,
                palette.primary,
                context.dpF(2.5f).toInt().coerceAtLeast(3),
            )
            isVisible = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val imageHost = FrameLayout(context).apply {
            background = shape(context.dpF(12f), context.color(R.color.v3_surface_2))
            clipToOutline = true
        }
        private val imageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val selectedTint = View(context).apply {
            setBackgroundColor(palette.alpha15)
            isVisible = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val r18Badge = context.label("R-18", 9.5f, 700, ArtlistRoseAccent.glassBadgeText()).apply {
            setPadding(context.dp(5), context.dp(2), context.dp(5), context.dp(2))
            background = shape(
                context.dpF(99f),
                ArtlistRoseAccent.glassBadgeFill(),
                ArtlistRoseAccent.glassBadgeStroke(),
                context.hairlinePx(),
            )
            isVisible = false
        }
        private val metaBadge = context.label("", 9.5f, 700, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
            background = shape(context.dpF(99f), 0xB3090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
            isVisible = false
        }
        private val checkBadge = context.label("", 11f, 700, palette.onPrimary).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            elevation = context.dpF(2f)
        }
        private val statusPill = context.label("", 10.5f, 700, Color.WHITE).apply {
            gravity = Gravity.CENTER
            setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
            maxLines = 1
            isVisible = false
        }

        init {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            isClickable = true
            isFocusable = true

            imageHost.addView(imageView, LayoutParams(-1, -1))
            imageHost.addView(selectedTint, LayoutParams(-1, -1))
            imageHost.addView(
                r18Badge,
                LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                    marginStart = context.dp(6)
                    topMargin = context.dp(6)
                },
            )
            imageHost.addView(
                metaBadge,
                LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                    marginStart = context.dp(6)
                    bottomMargin = context.dp(6)
                },
            )
            addView(imageHost, LayoutParams(-1, -1))
            addView(frameBorder, LayoutParams(-1, -1))
            addView(
                checkBadge,
                LayoutParams(context.dp(24), context.dp(24), Gravity.TOP or Gravity.END).apply {
                    marginEnd = context.dp(7)
                    topMargin = context.dp(7)
                },
            )
            addView(statusPill, LayoutParams(-2, -2, Gravity.CENTER))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, widthMeasureSpec)
        }

        fun bind(
            illust: Illust,
            eligibility: BookmarkTileEligibility,
            selectionOrder: Int,
            onToggle: () -> Unit,
            onLongPress: () -> Unit,
        ) {
            val url = illust.image_urls?.square_medium?.takeIf { it.isNotBlank() }
                ?: illust.image_urls?.medium?.takeIf { it.isNotBlank() }
            if (boundUrl != url) {
                boundUrl = url
                if (url != null) {
                    glide.load(GlideUtil.getUrl(url))
                        .centerCrop()
                        .placeholder(ColorDrawable(context.color(R.color.v3_surface_2)))
                        .into(imageView)
                } else {
                    glide.clear(imageView)
                    imageView.setImageDrawable(null)
                }
            }

            r18Badge.isVisible = (illust.x_restrict ?: 0) > 0
            when {
                illust.type == "ugoira" -> {
                    metaBadge.text = "GIF"
                    metaBadge.isVisible = true
                }
                illust.page_count > 1 -> {
                    metaBadge.text = "${illust.page_count}P"
                    metaBadge.isVisible = true
                }
                else -> metaBadge.isVisible = false
            }

            bindSelectionState(eligibility, selectionOrder, onToggle)
            setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                onLongPress()
                true
            }
        }

        fun bindSelectionState(
            eligibility: BookmarkTileEligibility,
            selectionOrder: Int,
            onToggle: () -> Unit,
        ) {
            val selected = selectionOrder > 0 && eligibility == BookmarkTileEligibility.SELECTABLE
            frameBorder.isVisible = selected
            selectedTint.isVisible = selected

            val targetScale = if (selected) 0.90f else 1f
            if (lastSelected != selected && motionEnabled()) {
                imageHost.animate().cancel()
                imageHost.animate().scaleX(targetScale).scaleY(targetScale).setDuration(140).start()
            } else {
                imageHost.animate().cancel()
                imageHost.scaleX = targetScale
                imageHost.scaleY = targetScale
            }
            lastSelected = selected

            when (eligibility) {
                BookmarkTileEligibility.SELECTABLE -> {
                    imageHost.alpha = 1f
                    statusPill.isVisible = false
                    checkBadge.isVisible = true
                    if (selected) {
                        checkBadge.text = selectionOrder.toString()
                        checkBadge.background = shape(context.dpF(99f), palette.primary, Color.WHITE, context.dpF(1.5f).toInt().coerceAtLeast(2))
                    } else {
                        checkBadge.text = ""
                        checkBadge.background = shape(context.dpF(99f), 0x4D090D16, 0xCCFFFFFF.toInt(), context.dpF(1.5f).toInt().coerceAtLeast(2))
                    }
                    setOnClickListener { onToggle() }
                }
                BookmarkTileEligibility.ALREADY_IN_LIST -> {
                    imageHost.alpha = 0.45f
                    checkBadge.isVisible = false
                    statusPill.isVisible = true
                    val green = context.color(R.color.v3_green)
                    statusPill.text = "✓ ${context.getString(R.string.artlist_bookmark_picker_already_in)}"
                    statusPill.setTextColor(Color.WHITE)
                    statusPill.background = shape(
                        context.dpF(99f),
                        V3Palette.withAlpha(green, 0.88f),
                        0x55FFFFFF,
                        context.hairlinePx(),
                    )
                    setOnClickListener(null)
                }
                BookmarkTileEligibility.UNAVAILABLE -> {
                    imageHost.alpha = 0.40f
                    checkBadge.isVisible = false
                    statusPill.isVisible = true
                    statusPill.text = context.getString(R.string.artlist_bookmark_picker_unavailable)
                    statusPill.setTextColor(0xE6FFFFFF.toInt())
                    statusPill.background = shape(context.dpF(99f), 0xB3090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
                    setOnClickListener(null)
                }
            }
        }

        fun recycle() {
            boundUrl = null
            lastSelected = false
            imageHost.animate().cancel()
            imageHost.scaleX = 1f
            imageHost.scaleY = 1f
            glide.clear(imageView)
        }
    }

    private class BookmarkFooterView(context: Context) : FrameLayout(context) {
        private val palette = V3Palette.from(context)
        private val progress = ProgressBar(context).apply {
            indeterminateTintList = ColorStateList.valueOf(palette.primary)
            isVisible = false
        }
        private val retryBtn = context.artlistButton(
            context.getString(R.string.artlist_cover_pick_load_more_retry),
            primary = false,
        ) {
            onRetry?.invoke()
        }.apply { isVisible = false }
        private var onRetry: (() -> Unit)? = null

        init {
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            addView(progress, LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER))
            addView(retryBtn, LayoutParams(-2, -2, Gravity.CENTER))
        }

        fun bind(loading: Boolean, error: Boolean, hasMore: Boolean, retry: () -> Unit) {
            progress.isVisible = loading
            retryBtn.isVisible = !loading && (error || hasMore)
            if (retryBtn.isVisible) {
                retryBtn.setText(
                    if (error) R.string.artlist_cover_pick_load_more_retry else R.string.artlist_bookmark_picker_load_more,
                )
            }
            onRetry = retry
        }
    }

    private class BookmarkGridSpacingDecoration(
        private val spanCount: Int,
        private val spacing: Int,
    ) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            val pos = parent.getChildAdapterPosition(view)
            if (pos == RecyclerView.NO_POSITION) return
            val adapter = parent.adapter as? BookmarkGridAdapter
            if (adapter != null && adapter.isFooterPosition(pos)) return
            val col = pos % spanCount
            outRect.left = col * spacing / spanCount
            outRect.right = spacing - (col + 1) * spacing / spanCount
            if (pos >= spanCount) outRect.top = spacing
        }
    }

    private class BookmarkPickerSkeletonView(
        context: Context,
        private val spanCount: Int,
    ) : FeedSkeletonView(context) {
        override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
            val pad = 12 * density
            val gap = 6 * density
            val tile = ((w - pad * 2f - gap * (spanCount - 1)) / spanCount).coerceAtLeast(32 * density)
            val radius = 12 * density
            var top = pad
            while (top < h) {
                for (col in 0 until spanCount) {
                    out.add(block(pad + col * (tile + gap), top, tile, tile, radius))
                }
                top += tile + gap
            }
        }
    }

    companion object {
        const val TAG = "ArtlistBookmarkPickerDialog"
        const val ARG_LIST_ID = "bookmark_picker_list_id"
        const val ARG_LIST_NAME = "bookmark_picker_list_name"
        const val ARG_LIST_IS_NSFW = "bookmark_picker_list_is_nsfw"
        const val ARG_KNOWN_WORK_IDS = "bookmark_picker_known_work_ids"
        private const val PREFETCH_THRESHOLD = 6

        fun newInstance(
            listId: Long,
            listName: String,
            listIsNsfw: Boolean,
            knownWorkIds: Collection<Long> = emptyList(),
        ): ArtlistBookmarkPickerDialogFragment = ArtlistBookmarkPickerDialogFragment().apply {
            arguments = bundleOf(
                ARG_LIST_ID to listId,
                ARG_LIST_NAME to listName,
                ARG_LIST_IS_NSFW to listIsNsfw,
                ARG_KNOWN_WORK_IDS to knownWorkIds.distinct().toLongArray(),
            )
        }
    }
}
