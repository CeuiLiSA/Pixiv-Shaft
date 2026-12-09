package ceui.pixiv.ui.yearreview

import android.animation.Animator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.shaftapi.YearInReviewTag
import ceui.pixiv.shaftapi.YearInReviewTasteComparison
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import java.text.DateFormat
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal interface YearInReviewStoryCallbacks {
    fun onRetry()
    fun onItemClick(item: YearInReviewItem)
    fun onArtistClick(artistId: Long)
    fun onTagClick(keyword: String)
    fun onSavePoster(cardView: View, page: YearInReviewPage)
    fun onYearSelected(year: Int) = Unit
    fun onSeriesClick(seriesId: Long, type: String?) = Unit
    fun onArtlistClick(artlistId: Long) = Unit
}

internal class YearInReviewStoryAdapter(
    internal val context: Context,
    internal val callbacks: YearInReviewStoryCallbacks,
) : RecyclerView.Adapter<YearInReviewStoryAdapter.PageHolder>() {

    private var pages: List<YearInReviewPage> = emptyList()
    private var chapterColors: List<YearInReviewChapterColors> = emptyList()
    internal var media: YearInReviewMediaMap = YearInReviewMediaMap()
        private set
    internal var profile: YearInReviewViewerProfile = YearInReviewViewerProfile(null, null)
        private set
    private var topSafePaddingPx: Int = context.dp(92)
    private var bottomSafePaddingPx: Int = context.dp(100)

    internal val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
    internal val numbers = NumberFormat.getIntegerInstance(locale)
    internal val dateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM, locale).apply {
        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    }
    private val monthLongFormat = SimpleDateFormat("LLL", locale)
    private val monthShortLabels: List<String> = (1..12).map { it.toString() }

    fun submit(
        newPages: List<YearInReviewPage>,
        newColors: List<YearInReviewChapterColors>,
        newProfile: YearInReviewViewerProfile,
        newMedia: YearInReviewMediaMap,
    ) {
        pages = newPages
        chapterColors = newColors
        profile = newProfile
        media = newMedia
        notifyDataSetChanged()
    }

    fun updateMedia(newMedia: YearInReviewMediaMap) {
        if (media == newMedia) return
        media = newMedia
        if (pages.isNotEmpty()) {
            notifyItemRangeChanged(0, pages.size, PAYLOAD_MEDIA)
        }
    }

    fun updateProfile(newProfile: YearInReviewViewerProfile) {
        if (profile == newProfile) return
        profile = newProfile
        if (pages.isNotEmpty()) {
            notifyItemChanged(0, PAYLOAD_MEDIA)
            if (pages.size > 1) notifyItemChanged(pages.lastIndex, PAYLOAD_MEDIA)
        }
    }

    fun updateSafePadding(topPx: Int, bottomPx: Int) {
        if (topSafePaddingPx == topPx && bottomSafePaddingPx == bottomPx) return
        topSafePaddingPx = topPx
        bottomSafePaddingPx = bottomPx
        if (pages.isNotEmpty()) {
            notifyItemRangeChanged(0, pages.size, PAYLOAD_INSETS)
        }
    }

    fun pageAt(position: Int): YearInReviewPage? = pages.getOrNull(position)

    fun colorsAt(position: Int): YearInReviewChapterColors? = chapterColors.getOrNull(position)

    override fun getItemCount(): Int = pages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val scrollView = NestedScrollView(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val wrapper = FrameLayout(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        val column = LinearLayout(parent.context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        wrapper.addView(
            column,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL),
        )
        scrollView.addView(wrapper)
        return PageHolder(scrollView, column)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        val page = pages[position]
        val colors = chapterColors[position]
        holder.cancelAnimations()
        holder.applyPadding(topSafePaddingPx, bottomSafePaddingPx)
        holder.bind(page, colors)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        if (payloads.contains(PAYLOAD_INSETS)) {
            holder.applyPadding(topSafePaddingPx, bottomSafePaddingPx)
        }
        if (payloads.contains(PAYLOAD_MEDIA)) {
            holder.refreshMedia(media, profile)
        }
    }

    override fun onViewRecycled(holder: PageHolder) {
        holder.cancelAnimations()
        holder.clearImages()
        super.onViewRecycled(holder)
    }

    inner class PageHolder(
        val scrollView: NestedScrollView,
        val column: LinearLayout,
    ) : RecyclerView.ViewHolder(scrollView) {

        var exportTarget: View = column
            private set

        internal val context: Context get() = this@YearInReviewStoryAdapter.context
        internal val callbacks: YearInReviewStoryCallbacks get() = this@YearInReviewStoryAdapter.callbacks
        internal val numbers: NumberFormat get() = this@YearInReviewStoryAdapter.numbers
        internal val dateFormat: DateFormat get() = this@YearInReviewStoryAdapter.dateFormat
        internal val media: YearInReviewMediaMap get() = this@YearInReviewStoryAdapter.media
        internal val profile: YearInReviewViewerProfile get() = this@YearInReviewStoryAdapter.profile

        internal val staggerTargets = mutableListOf<View>()
        internal val countUpTargets = mutableListOf<Pair<TextView, Int>>()
        internal val customAnimations = mutableListOf<() -> Unit>()
        internal val finishCustomAnimations = mutableListOf<() -> Unit>()
        private val runningAnimators = mutableListOf<Animator>()
        internal val managedImageViews = mutableListOf<ImageView>()
        internal var mediaUpdaters = mutableListOf<(YearInReviewMediaMap, YearInReviewViewerProfile) -> Unit>()
        private var entrancePlayed = false

        init {
            scrollView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if ((right - left) != (oldRight - oldLeft)) {
                    applyPadding(topSafePaddingPx, bottomSafePaddingPx)
                }
            }
        }

        fun applyPadding(topPx: Int, bottomPx: Int) {
            val horiz = context.dp(20)
            scrollView.setPadding(horiz, topPx, horiz, bottomPx)
            val maxW = context.dp(520)
            val hostW = scrollView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
            val availW = (hostW - horiz * 2).coerceAtLeast(context.dp(240))
            val lp = column.layoutParams as FrameLayout.LayoutParams
            val targetW = minOf(availW, maxW)
            if (lp.width != targetW) {
                lp.width = targetW
                column.layoutParams = lp
            }
        }

        fun bind(page: YearInReviewPage, colors: YearInReviewChapterColors) {
            clearImages()
            column.removeAllViews()
            staggerTargets.clear()
            countUpTargets.clear()
            customAnimations.clear()
            finishCustomAnimations.clear()
            mediaUpdaters.clear()
            entrancePlayed = false
            exportTarget = column
            scrollView.scrollTo(0, 0)

            when (page) {
                is YearInReviewPage.Cover -> bindCover(page, colors)
                is YearInReviewPage.Browsing -> bindBrowsing(page, colors)
                is YearInReviewPage.Rhythm -> bindRhythm(page, colors)
                is YearInReviewPage.Revisited -> bindRevisited(page, colors)
                is YearInReviewPage.Actions -> bindActions(page, colors)
                is YearInReviewPage.Overlap -> bindOverlap(page, colors)
                is YearInReviewPage.Taste -> bindTaste(page, colors)
                is YearInReviewPage.Spectrum -> bindSpectrum(page, colors)
                is YearInReviewPage.Monthly -> bindMonthly(page, colors)
                is YearInReviewPage.Community -> bindCommunity(page, colors)
                is YearInReviewPage.Platform -> bindPlatform(page, colors)
                is YearInReviewPage.Library -> bindLibrary(page, colors)
                is YearInReviewPage.Reading -> bindReading(page, colors)
                is YearInReviewPage.Finale -> bindFinale(page, colors)
            }
            refreshMedia(media, profile)
        }

        fun refreshMedia(mediaMap: YearInReviewMediaMap, viewerProfile: YearInReviewViewerProfile) {
            mediaUpdaters.forEach { it(mediaMap, viewerProfile) }
        }

        fun playEntrance() {
            if (entrancePlayed) return
            entrancePlayed = true
            cancelAnimations()
            if (!motionEnabled()) {
                staggerTargets.forEach { v ->
                    v.alpha = 1f
                    v.translationY = 0f
                }
                countUpTargets.forEach { (tv, target) -> tv.text = numbers.format(target) }
                customAnimations.forEach { it() }
                return
            }

            val slidePx = context.dpF(18f)
            val interp = DecelerateInterpolator(2.2f)
            staggerTargets.forEachIndexed { idx, view ->
                view.animate().cancel()
                view.alpha = 0f
                view.translationY = slidePx
                view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay((idx * 48L).coerceAtMost(320L))
                    .setDuration(380L)
                    .setInterpolator(interp)
                    .start()
            }

            countUpTargets.forEachIndexed { idx, (tv, target) ->
                if (target <= 0) {
                    tv.text = numbers.format(0)
                    return@forEachIndexed
                }
                val anim = ValueAnimator.ofInt(0, target).apply {
                    startDelay = (idx * 70L).coerceAtMost(210L)
                    duration = 580L
                    interpolator = DecelerateInterpolator(2.4f)
                    addUpdateListener {
                        tv.text = numbers.format(it.animatedValue as Int)
                    }
                    start()
                }
                runningAnimators += anim
            }

            customAnimations.forEach { it() }
        }

        fun finishEntranceImmediately() {
            entrancePlayed = true
            cancelAnimations()
            staggerTargets.forEach { v ->
                v.alpha = 1f
                v.translationY = 0f
            }
            countUpTargets.forEach { (tv, target) -> tv.text = numbers.format(target) }
            finishCustomAnimations.forEach { it() }
        }

        fun cancelAnimations() {
            staggerTargets.forEach { it.animate().cancel() }
            runningAnimators.forEach { it.cancel() }
            runningAnimators.clear()
        }

        fun clearImages() {
            managedImageViews.forEach { iv ->
                runCatching { Glide.with(iv).clear(iv) }
                iv.tag = null
            }
            managedImageViews.clear()
        }

        // ── 1. 启幕封面 ──────────────────────────────────────────────────────────

        private fun bindCover(page: YearInReviewPage.Cover, c: YearInReviewChapterColors) {
            // 用户身份小胶囊
            val userBadge = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = shape(999f, c.chipFill, c.chipStroke, context.hairlinePx())
                setPadding(context.dp(6), context.dp(6), context.dp(14), context.dp(6))
            }
            val userAvatar = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val userNameTv = context.label("", 13f, 600, c.inkPrimary).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            userBadge.addView(userAvatar, LinearLayout.LayoutParams(context.dp(24), context.dp(24)))
            userBadge.addView(
                userNameTv,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) },
            )
            mediaUpdaters += { _, viewer ->
                if (viewer.name.isNullOrBlank()) {
                    userBadge.visibility = View.GONE
                } else {
                    userBadge.visibility = View.VISIBLE
                    userNameTv.text = viewer.name
                    loadCircleAvatar(userAvatar, viewer.avatarUrl, viewer.name, c)
                }
            }
            column.addView(
                userBadge,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = context.dp(16)
                },
            )
            staggerTargets += userBadge

            // 视觉焦点舞台：大号水印年份 + 两张微倾艺术明信片叠卡
            val artStage = FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
            }
            val watermarkYear = context.label(page.year.toString(), 98f, 800, c.inkWatermark).apply {
                gravity = Gravity.CENTER
                letterSpacing = -0.04f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            artStage.addView(watermarkYear, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))

            val backCard = buildCoverCard(c, angle = -8f, item = page.heroItems.getOrNull(1), year = page.year, isFront = false)
            val frontCard = buildCoverCard(c, angle = 7f, item = page.heroItems.getOrNull(0), year = page.year, isFront = true)

            val cardW = context.dp(122)
            val cardH = context.dp(160)
            artStage.addView(
                backCard,
                FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER).apply {
                    marginEnd = context.dp(46)
                    topMargin = context.dp(14)
                },
            )
            artStage.addView(
                frontCard,
                FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER).apply {
                    marginStart = context.dp(44)
                    bottomMargin = context.dp(8)
                },
            )
            column.addView(
                artStage,
                LinearLayout.LayoutParams(MATCH_PARENT, context.dp(212)).apply { bottomMargin = context.dp(18) },
            )
            staggerTargets += artStage

            // 居中主标题 + 统计截止说明
            val eyebrow = eyebrowLabel("YEAR IN REVIEW  ·  ${page.year}", c).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            column.addView(
                eyebrow,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(10) },
            )
            staggerTargets += eyebrow

            val title = context.label(
                context.getString(R.string.year_review_hero, page.year),
                32f,
                800,
                c.inkPrimary,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                lineHeightRatio(1.22f)
                ViewCompat.setAccessibilityHeading(this, true)
            }
            column.addView(
                title,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
            staggerTargets += title

            val subtitle = context.label(
                context.getString(R.string.year_review_banner_subtitle),
                15f,
                400,
                c.inkSecondary,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                lineHeightRatio(1.55f)
            }
            column.addView(
                subtitle,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
            )
            staggerTargets += subtitle

            val metaRow = FlexboxLayout(context).apply {
                flexWrap = FlexWrap.WRAP
                justifyContent = com.google.android.flexbox.JustifyContent.CENTER
            }
            page.asOf?.let { ts ->
                metaRow.addView(
                    pillTag(context.getString(R.string.year_review_as_of, dateFormat.format(Date(ts))), c),
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        setMargins(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                    },
                )
            }
            metaRow.addView(
                pillTag(context.getString(R.string.year_review_chapter_count, page.totalPages), c, highlight = true),
                FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    setMargins(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                },
            )
            if (page.hasLocalData) {
                metaRow.addView(
                    pillTag(context.getString(R.string.year_review_local_synced_pill), c),
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        setMargins(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                    },
                )
            }
            column.addView(
                metaRow,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) },
            )
            staggerTargets += metaRow

            if (page.availableYears.size > 1) {
                val yearRow = FlexboxLayout(context).apply {
                    flexWrap = FlexWrap.WRAP
                    justifyContent = com.google.android.flexbox.JustifyContent.CENTER
                }
                page.availableYears.forEach { yr ->
                    val selected = yr == page.year
                    val chip = context.label(yr.toString(), 13f, if (selected) 700 else 600, if (selected) c.onAccentFill else c.inkSecondary).apply {
                        fontFeatureSettings = "tnum"
                        minHeight = context.dp(36)
                        gravity = Gravity.CENTER
                        setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
                        background = context.ripple(
                            shape(999f, if (selected) c.accentFill else c.cardFill, if (selected) null else c.cardStroke, context.hairlinePx()),
                            shape(999f, Color.WHITE),
                        )
                        isClickable = !selected
                        isFocusable = true
                        if (!selected) {
                            setOnClickListener { callbacks.onYearSelected(yr) }
                            pressScale()
                        }
                    }
                    yearRow.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            setMargins(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                        },
                    )
                }
                column.addView(
                    yearRow,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += yearRow
            }
        }

        private fun buildCoverCard(
            c: YearInReviewChapterColors,
            angle: Float,
            item: YearInReviewItem?,
            year: Int,
            isFront: Boolean,
        ): FrameLayout {
            val container = FrameLayout(context).apply {
                rotation = angle
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    if (isFront) {
                        intArrayOf(c.accentFill, c.chartSecondary)
                    } else {
                        intArrayOf(c.cardElevatedFill, c.cardFill)
                    },
                ).apply {
                    cornerRadius = context.dpF(20f)
                    setStroke(context.dp(1).coerceAtLeast(1), c.cardStroke)
                }
                clipToOutline = true
                elevation = context.dpF(if (isFront) 10f else 4f)
            }

            val decor = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM
                setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val fg = if (isFront) c.onAccentFill else c.inkPrimary
            val fgMuted = ColorUtils.setAlphaComponent(fg, 190)
            decor.addView(context.label("PIXIV-SHAFT", 9f, 700, fgMuted).apply { letterSpacing = 0.14f })
            decor.addView(
                context.label(year.toString(), 28f, 800, fg).apply {
                    letterSpacing = -0.03f
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
            )
            container.addView(decor, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

            if (item != null) {
                val img = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    visibility = View.GONE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                container.addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                mediaUpdaters += { map, _ ->
                    bindCoverImage(img, map.coverFor(item.type, item.id))
                }
            }
            return container
        }

        // ── 2. 浏览足迹 ──────────────────────────────────────────────────────────

        private fun bindBrowsing(page: YearInReviewPage.Browsing, c: YearInReviewChapterColors) {
            addChapterHeader("BROWSING", context.getString(R.string.year_review_browsing), c)

            val browsing = page.browsing
            if (browsing == null) {
                addSourceStatusCard(page.source, c)
                return
            }

            // 巨幅数字 Hero 卡
            val heroCard = storyCard(c, elevated = true, radiusDp = 26)
            heroCard.addView(
                context.label(context.getString(R.string.year_review_history_records), 14f, 600, c.inkSecondary),
            )
            val bigNum = context.label(numbers.format(browsing.records), 58f, 800, c.accent).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = -0.03f
                lineHeightRatio(1.06f)
            }
            countUpTargets += bigNum to browsing.records
            heroCard.addView(
                bigNum,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
            )
            if (browsing.records == 0) {
                heroCard.addView(
                    context.label(context.getString(R.string.year_review_empty_browsing), 14f, 400, c.inkSecondary).apply {
                        lineHeightRatio(1.5f)
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
                )
            } else {
                val quickPills = buildList {
                    if (browsing.distinctCreatorsViewed > 0) {
                        add(context.getString(R.string.year_review_browsing_creators_pill, numbers.format(browsing.distinctCreatorsViewed)))
                    }
                    if (browsing.revisitedWorksCount > 0) {
                        add(context.getString(R.string.year_review_browsing_revisited_pill, numbers.format(browsing.revisitedWorksCount)))
                    }
                    if (browsing.avgPerActiveDay >= 1.0) {
                        val avgStr = String.format(locale, "%.1f", browsing.avgPerActiveDay)
                        add(context.getString(R.string.year_review_browsing_daily_avg, avgStr))
                    }
                }
                if (quickPills.isNotEmpty()) {
                    val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                    quickPills.forEach { text ->
                        flex.addView(
                            pillTag(text, c, highlight = true),
                            FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                                marginEnd = context.dp(8)
                                topMargin = context.dp(8)
                            },
                        )
                    }
                    heroCard.addView(
                        flex,
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
                    )
                }
            }
            column.addView(
                heroCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) },
            )
            staggerTargets += heroCard

            // 双列 Bento 卡：活跃天数 + 最长连续天数
            val bentoRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

            val activeCard = storyCard(c, radiusDp = 22)
            activeCard.addView(
                iconBadge(R.drawable.ic_history_black_24dp, c),
                LinearLayout.LayoutParams(context.dp(38), context.dp(38)),
            )
            val activeNum = context.label(numbers.format(browsing.activeDays), 34f, 800, c.inkPrimary).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = -0.02f
            }
            countUpTargets += activeNum to browsing.activeDays
            activeCard.addView(
                activeNum,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )
            activeCard.addView(
                context.label(context.getString(R.string.year_review_active_days), 13f, 500, c.inkSecondary).apply {
                    lineHeightRatio(1.35f)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
            )
            val yearRatio = (browsing.activeDays / 365f).coerceIn(0f, 1f)
            activeCard.addView(
                progressBarStrip(yearRatio, c.accentFill, c.chartTrack),
                LinearLayout.LayoutParams(MATCH_PARENT, context.dp(6)).apply { topMargin = context.dp(12) },
            )
            bentoRow.addView(activeCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))

            val streakCard = storyCard(c, radiusDp = 22)
            streakCard.addView(
                iconBadge(R.drawable.baseline_auto_awesome_24, c),
                LinearLayout.LayoutParams(context.dp(38), context.dp(38)),
            )
            val streakNum = context.label(numbers.format(browsing.longestStreak), 34f, 800, c.inkPrimary).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = -0.02f
            }
            countUpTargets += streakNum to browsing.longestStreak
            streakCard.addView(
                streakNum,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )
            streakCard.addView(
                context.label(context.getString(R.string.year_review_longest_streak), 13f, 500, c.inkSecondary).apply {
                    lineHeightRatio(1.35f)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
            )
            val streakStart = browsing.longestStreakStart?.takeIf(String::isNotBlank)
            val streakEnd = browsing.longestStreakEnd?.takeIf(String::isNotBlank)
            if (streakStart != null && streakEnd != null && browsing.longestStreak > 1) {
                streakCard.addView(
                    context.label(
                        context.getString(R.string.year_review_streak_range, shortIsoDate(streakStart), shortIsoDate(streakEnd)),
                        11.5f,
                        600,
                        c.accent,
                    ).apply {
                        fontFeatureSettings = "tnum"
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
                )
            }
            val streakRatio = if (browsing.activeDays > 0) {
                (browsing.longestStreak.toFloat() / browsing.activeDays.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            streakCard.addView(
                progressBarStrip(streakRatio, c.chartSecondary, c.chartTrack),
                LinearLayout.LayoutParams(MATCH_PARENT, context.dp(6)).apply { topMargin = context.dp(12) },
            )
            bentoRow.addView(
                streakCard,
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = context.dp(12) },
            )

            column.addView(
                bentoRow,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
            staggerTargets += bentoRow

            browsing.busiestDay?.takeIf { it.date.isNotBlank() && it.count > 0 }?.let { peak ->
                val peakRow = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                peakRow.addView(
                    pillTag(
                        context.getString(R.string.year_review_busiest_day_pill, shortIsoDate(peak.date), numbers.format(peak.count)),
                        c,
                        highlight = true,
                    ),
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        marginEnd = context.dp(8)
                        topMargin = context.dp(4)
                    },
                )
                if (browsing.burstDays > 0) {
                    peakRow.addView(
                        pillTag(
                            context.getString(R.string.year_review_burst_days_pill, numbers.format(browsing.burstDays)),
                            c,
                        ),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            topMargin = context.dp(4)
                        },
                    )
                }
                column.addView(
                    peakRow,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += peakRow
            }

            addCoverageFootnote(page.source, c)
        }

        // ── 3. 反复浏览画廊 ──────────────────────────────────────────────────────

        private fun bindRevisited(page: YearInReviewPage.Revisited, c: YearInReviewChapterColors) {
            addChapterHeader("REVISITED", context.getString(R.string.year_review_revisited), c)

            // Top 1 焦点艺术大卡
            val lead = page.leadItem
            val leadName = itemDisplayName(lead)
            val leadCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = context.ripple(
                    shape(context.dpF(24f), c.cardElevatedFill, c.cardStroke, context.hairlinePx()),
                    shape(context.dpF(24f), Color.WHITE),
                )
                clipToOutline = true
                isClickable = true
                isFocusable = true
                contentDescription = lead.retainedViewCount?.let { count ->
                    context.getString(R.string.year_review_retained_views, leadName, numbers.format(count))
                } ?: leadName
                setOnClickListener { callbacks.onItemClick(lead) }
                pressScale()
            }

            val coverFrame = FrameLayout(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(c.chipFill, c.cardFill),
                )
            }
            val coverPlaceholder = ImageView(context).apply {
                setImageResource(workIconFor(lead.type))
                imageTintList = ColorStateList.valueOf(c.accent)
                alpha = 0.55f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            coverFrame.addView(coverPlaceholder, FrameLayout.LayoutParams(context.dp(44), context.dp(44), Gravity.CENTER))

            val coverImage = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            coverFrame.addView(coverImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            mediaUpdaters += { map, _ ->
                bindCoverImage(coverImage, map.coverFor(lead.type, lead.id))
            }

            val badgeText = lead.retainedViewCount?.let { count ->
                context.getString(R.string.year_review_revisited_badge, numbers.format(count))
            } ?: context.getString(R.string.year_review_latest_view)
            val badgeView = context.label(badgeText, 12f, 700, Color.WHITE).apply {
                background = shape(999f, 0xA812121D.toInt(), 0x38FFFFFF, context.hairlinePx())
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                fontFeatureSettings = "tnum"
            }
            coverFrame.addView(
                badgeView,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    marginStart = context.dp(14)
                    topMargin = context.dp(14)
                },
            )
            leadCard.addView(coverFrame, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(196)))

            val leadFooter = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(18), context.dp(16), context.dp(14), context.dp(16))
            }
            val leadTitle = context.label(itemDisplayName(lead), 17f, 700, c.inkPrimary).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                lineHeightRatio(1.3f)
            }
            leadFooter.addView(leadTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            leadFooter.addView(chevronView(c.accent), LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
            leadCard.addView(leadFooter, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            column.addView(
                leadCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) },
            )
            staggerTargets += leadCard

            // 第 2、3 名与最近浏览
            page.secondaryItems.forEachIndexed { idx, item ->
                val sub = item.retainedViewCount?.let { count ->
                    context.getString(R.string.year_review_revisited_badge, numbers.format(count))
                } ?: context.getString(R.string.year_review_revisited)
                val row = compactWorkRow(
                    item = item,
                    eyebrow = "#${idx + 2}  ·  $sub",
                    c = c,
                )
                column.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += row
            }

            page.latestItem?.let { latest ->
                val row = compactWorkRow(
                    item = latest,
                    eyebrow = context.getString(R.string.year_review_latest_view),
                    c = c,
                )
                column.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += row
            }

            if (page.revisitedCreators.isNotEmpty()) {
                val creatorCard = storyCard(c, radiusDp = 22, padH = 16, padV = 14)
                creatorCard.addView(
                    context.label(context.getString(R.string.year_review_revisited_creators), 12f, 700, c.inkSecondary),
                )
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                page.revisitedCreators.forEach { creator ->
                    val name = itemDisplayName(creator)
                    val chip = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = context.dp(40)
                        background = context.ripple(
                            shape(999f, c.chipFill, c.chipStroke, context.hairlinePx()),
                            shape(999f, Color.WHITE),
                        )
                        setPadding(context.dp(6), context.dp(5), context.dp(12), context.dp(5))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { callbacks.onArtistClick(creator.id) }
                        pressScale()
                    }
                    val av = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    mediaUpdaters += { map, _ -> loadCircleAvatar(av, map.userAvatars[creator.id], name, c) }
                    chip.addView(av, LinearLayout.LayoutParams(context.dp(24), context.dp(24)))
                    val countSuffix = creator.retainedViewCount?.takeIf { it > 0 }?.let { " · ${numbers.format(it)}" }.orEmpty()
                    chip.addView(
                        context.label("$name$countSuffix", 12.5f, 600, c.inkPrimary).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            fontFeatureSettings = "tnum"
                        },
                        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(7) },
                    )
                    flex.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            topMargin = context.dp(8)
                        },
                    )
                }
                creatorCard.addView(
                    flex,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
                )
                column.addView(
                    creatorCard,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += creatorCard
            }
        }

        // ── 4. 作品操作与时光印记 ────────────────────────────────────────────────

        private fun bindActions(page: YearInReviewPage.Actions, c: YearInReviewChapterColors) {
            addChapterHeader("ACTIVITY", context.getString(R.string.year_review_actions), c)

            val totals = page.actions?.totals
            if (totals == null) {
                addSourceStatusCard(page.source, c, isActions = true)
                return
            }

            val totalPositive = totals.bookmark + totals.download + totals.follow
            val heroCard = storyCard(c, elevated = true, radiusDp = 24)
            heroCard.addView(
                context.label(context.getString(R.string.year_review_total_actions_label), 14f, 600, c.inkSecondary),
            )
            val totalTv = context.label(numbers.format(totalPositive), 52f, 800, c.accent).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = -0.03f
                lineHeightRatio(1.08f)
            }
            countUpTargets += totalTv to totalPositive
            heroCard.addView(
                totalTv,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )

            // 三色比例横条（收藏 / 下载 / 关注）
            val thirdColor = ColorUtils.blendARGB(c.accentFill, c.sparkle, 0.55f)
            if (totalPositive > 0) {
                val bar = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val segments = listOf(
                    totals.bookmark to c.accentFill,
                    totals.download to c.chartSecondary,
                    totals.follow to thirdColor,
                ).filter { it.first > 0 }
                segments.forEachIndexed { idx, (value, color) ->
                    if (idx > 0) bar.addView(Space(context), LinearLayout.LayoutParams(context.dp(4), MATCH_PARENT))
                    bar.addView(
                        View(context).apply { background = shape(999f, color) },
                        LinearLayout.LayoutParams(0, MATCH_PARENT, value.toFloat()),
                    )
                }
                heroCard.addView(
                    bar,
                    LinearLayout.LayoutParams(MATCH_PARENT, context.dp(8)).apply { topMargin = context.dp(14) },
                )
            }

            column.addView(
                heroCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
            )
            staggerTargets += heroCard

            // 三项核心计数卡片
            val grid = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val metrics = listOf(
                Triple(R.string.year_review_bookmarks, totals.bookmark, c.accentFill),
                Triple(R.string.year_review_downloads, totals.download, c.chartSecondary),
                Triple(R.string.year_review_follows, totals.follow, thirdColor),
            )
            metrics.forEachIndexed { idx, (labelRes, count, dotColor) ->
                val tile = storyCard(c, radiusDp = 20, padH = 14, padV = 14)
                val dot = View(context).apply {
                    background = shape(999f, dotColor)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                tile.addView(dot, LinearLayout.LayoutParams(context.dp(8), context.dp(8)))
                val num = context.label(numbers.format(count), 26f, 800, c.inkPrimary).apply {
                    fontFeatureSettings = "tnum"
                    letterSpacing = -0.02f
                    maxLines = 1
                    TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                        this,
                        13,
                        26,
                        1,
                        TypedValue.COMPLEX_UNIT_SP,
                    )
                }
                countUpTargets += num to count
                tile.addView(
                    num,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                tile.addView(
                    context.label(context.getString(labelRes), 12f, 500, c.inkSecondary).apply {
                        lineHeightRatio(1.3f)
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
                )
                grid.addView(
                    tile,
                    LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                        if (idx > 0) marginStart = context.dp(10)
                    },
                )
            }
            column.addView(
                grid,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
            )
            staggerTargets += grid

            // 取消收藏 / 取消关注 / 互动活跃节律（如有则如实展示，数据零丢失）
            val actions = page.actions
            val hasActionMeta = totals.unbookmark > 0 || totals.unfollow > 0 || actions.activeDays > 0
            if (hasActionMeta) {
                val removals = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                if (actions.activeDays > 0) {
                    removals.addView(
                        pillTag(
                            context.getString(
                                R.string.year_review_actions_rhythm_pill,
                                numbers.format(actions.activeDays),
                                numbers.format(actions.longestStreak.coerceAtLeast(1)),
                            ),
                            c,
                            highlight = true,
                        ),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            bottomMargin = context.dp(4)
                        },
                    )
                }
                if (totals.unbookmark > 0) {
                    removals.addView(
                        pillTag(
                            "${context.getString(R.string.year_review_unbookmarks)} · ${numbers.format(totals.unbookmark)}",
                            c,
                        ),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            bottomMargin = context.dp(4)
                        },
                    )
                }
                if (totals.unfollow > 0) {
                    removals.addView(
                        pillTag(
                            "${context.getString(R.string.year_review_unfollows)} · ${numbers.format(totals.unfollow)}",
                            c,
                        ),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            bottomMargin = context.dp(4)
                        },
                    )
                }
                column.addView(
                    removals,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += removals
            }

            // 最早与最近收藏
            page.firstBookmark?.let { first ->
                val row = compactWorkRow(first, context.getString(R.string.year_review_first_bookmark), c)
                column.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
                )
                staggerTargets += row
            }
            page.latestBookmark?.let { latest ->
                val row = compactWorkRow(latest, context.getString(R.string.year_review_latest_bookmark), c)
                column.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += row
            }

            addCoverageFootnote(page.source, c)
        }

        // ── 5. 浏览与互动交集 ────────────────────────────────────────────────────

        private fun bindOverlap(page: YearInReviewPage.Overlap, c: YearInReviewChapterColors) {
            addChapterHeader("OVERLAP", context.getString(R.string.year_review_overlap), c)

            val overlap = page.overlap
            val maxVal = maxOf(
                overlap.browsedAndBookmarkedWorks,
                overlap.browsedAndDownloadedWorks,
                overlap.browsedAndFollowedCreators,
                1,
            )
            val bookmarkDenom = maxOf(page.totalBookmarks, overlap.browsedAndBookmarkedWorks, maxVal)
            val downloadDenom = maxOf(page.totalDownloads, overlap.browsedAndDownloadedWorks, maxVal)
            val followDenom = maxOf(page.totalFollows, overlap.browsedAndFollowedCreators, maxVal)

            val ringColor1 = c.accentFill
            val ringColor2 = c.chartSecondary
            val ringColor3 = ColorUtils.blendARGB(c.accentFill, c.sparkle, 0.55f)

            val visualCard = storyCard(c, elevated = true, radiusDp = 26)
            val ringView = YearInReviewOverlapRingView(context).apply {
                bind(
                    metrics = listOf(
                        YearInReviewOverlapRingView.RingMetric(
                            ratio = overlap.browsedAndBookmarkedWorks.toFloat() / bookmarkDenom.toFloat(),
                            color = ringColor1,
                        ),
                        YearInReviewOverlapRingView.RingMetric(
                            ratio = overlap.browsedAndDownloadedWorks.toFloat() / downloadDenom.toFloat(),
                            color = ringColor2,
                        ),
                        YearInReviewOverlapRingView.RingMetric(
                            ratio = overlap.browsedAndFollowedCreators.toFloat() / followDenom.toFloat(),
                            color = ringColor3,
                        ),
                    ),
                    track = c.chartTrack,
                )
            }
            visualCard.addView(
                ringView,
                LinearLayout.LayoutParams(context.dp(172), context.dp(172)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = context.dp(6)
                    bottomMargin = context.dp(6)
                },
            )
            customAnimations += { ringView.playSweepAnimation() }
            finishCustomAnimations += { ringView.finishSweepImmediately() }
            column.addView(
                visualCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) },
            )
            staggerTargets += visualCard

            val rows = listOf(
                Triple(R.string.year_review_browsed_bookmarked, overlap.browsedAndBookmarkedWorks, ringColor1),
                Triple(R.string.year_review_browsed_downloaded, overlap.browsedAndDownloadedWorks, ringColor2),
                Triple(R.string.year_review_browsed_followed, overlap.browsedAndFollowedCreators, ringColor3),
            )
            rows.forEach { (labelRes, value, dotColor) ->
                val rowCard = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = shape(context.dpF(20f), c.cardFill, c.cardStroke, context.hairlinePx())
                    setPadding(context.dp(18), context.dp(16), context.dp(18), context.dp(16))
                }
                rowCard.addView(
                    View(context).apply {
                        background = shape(999f, dotColor)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(context.dp(10), context.dp(10)).apply { marginEnd = context.dp(12) },
                )
                rowCard.addView(
                    context.label(context.getString(labelRes), 14f, 500, c.inkPrimary).apply {
                        lineHeightRatio(1.35f)
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                val num = context.label(numbers.format(value), 24f, 800, c.accent).apply {
                    fontFeatureSettings = "tnum"
                }
                countUpTargets += num to value
                rowCard.addView(
                    num,
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(12) },
                )
                column.addView(
                    rowCard,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                staggerTargets += rowCard
            }

            page.tasteComparison?.let { cmp ->
                addTasteComparisonCard(cmp, c)
            }
        }

        private fun addTasteComparisonCard(cmp: YearInReviewTasteComparison, c: YearInReviewChapterColors) {
            val sharedArtists = cmp.sharedTopArtists.orEmpty().filter { it.id > 0L && !it.name.isNullOrBlank() }.take(4)
            val sharedTags = cmp.sharedTopTags.orEmpty().filter { !it.name.isNullOrBlank() || !it.translation.isNullOrBlank() }.take(5)
            val browsedOnly = cmp.browsedOnlyTags.orEmpty().filter { it.displayLabel().isNotBlank() }.take(4)
            val bookmarkedOnly = cmp.bookmarkedOnlyTags.orEmpty().filter { it.displayLabel().isNotBlank() }.take(4)
            if (sharedArtists.isEmpty() && sharedTags.isEmpty() && browsedOnly.isEmpty() && bookmarkedOnly.isEmpty()) return

            val card = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
            card.addView(context.label(context.getString(R.string.year_review_taste_compare_title), 13f, 700, c.inkPrimary))

            if (sharedArtists.isNotEmpty()) {
                card.addView(
                    context.label(context.getString(R.string.year_review_shared_artists_label), 11.5f, 600, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                sharedArtists.forEach { a ->
                    val chip = pillTag(a.name.orEmpty(), c, highlight = true).apply {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { callbacks.onArtistClick(a.id) }
                        pressScale()
                    }
                    flex.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(6)
                            topMargin = context.dp(6)
                        },
                    )
                }
                card.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

            if (sharedTags.isNotEmpty()) {
                card.addView(
                    context.label(context.getString(R.string.year_review_shared_tags_label), 11.5f, 600, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                sharedTags.forEach { t ->
                    val label = t.translation?.takeIf(String::isNotBlank) ?: t.name.orEmpty()
                    val kw = t.name?.takeIf(String::isNotBlank) ?: label
                    val chip = pillTag("#$label", c, highlight = true).apply {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { if (kw.isNotBlank()) callbacks.onTagClick(kw) }
                        pressScale()
                    }
                    flex.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(6)
                            topMargin = context.dp(6)
                        },
                    )
                }
                card.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

            if (browsedOnly.isNotEmpty()) {
                card.addView(
                    context.label(context.getString(R.string.year_review_browsed_only_tags), 11.5f, 600, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                browsedOnly.forEach { t ->
                    val kw = t.searchKeyword()
                    val chip = pillTag("#${t.displayLabel()}", c).apply {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { if (kw.isNotBlank()) callbacks.onTagClick(kw) }
                        pressScale()
                    }
                    flex.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(6)
                            topMargin = context.dp(6)
                        },
                    )
                }
                card.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

            if (bookmarkedOnly.isNotEmpty()) {
                card.addView(
                    context.label(context.getString(R.string.year_review_bookmarked_only_tags), 11.5f, 600, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                bookmarkedOnly.forEach { t ->
                    val kw = t.searchKeyword()
                    val chip = pillTag("#${t.displayLabel()}", c).apply {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { if (kw.isNotBlank()) callbacks.onTagClick(kw) }
                        pressScale()
                    }
                    flex.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(6)
                            topMargin = context.dp(6)
                        },
                    )
                }
                card.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

            column.addView(
                card,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
            staggerTargets += card
        }

        // ── 6. 常看画师与高频标签 ────────────────────────────────────────────────

        private fun bindTaste(page: YearInReviewPage.Taste, c: YearInReviewChapterColors) {
            val headingTitle = when {
                page.hasBothTabs -> context.getString(R.string.year_review_taste_title)
                page.hasActions -> context.getString(R.string.year_review_bookmark_favorites)
                else -> context.getString(R.string.year_review_browsing_favorites)
            }
            addChapterHeader("TASTE", headingTitle, c)

            var activeTab = page.defaultTab
            val dynamicContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val activeAvatarViews = mutableListOf<Pair<YearInReviewArtist, ImageView>>()

            fun populateTab(tab: TasteSourceTab) {
                activeTab = tab
                activeAvatarViews.forEach { (_, iv) ->
                    runCatching { Glide.with(iv).clear(iv) }
                    managedImageViews.remove(iv)
                }
                dynamicContainer.removeAllViews()
                activeAvatarViews.clear()
                val artists = if (tab == TasteSourceTab.ACTIONS) page.actionArtists else page.browsingArtists
                val tags = if (tab == TasteSourceTab.ACTIONS) page.actionTags else page.browsingTags

                if (artists.isNotEmpty()) {
                    val artistCard = storyCard(c, elevated = true, radiusDp = 22, padH = 14, padV = 14)
                    artistCard.addView(
                        context.label(context.getString(R.string.year_review_top_artists), 12f, 700, c.inkSecondary).apply {
                            setPadding(context.dp(6), 0, context.dp(6), context.dp(6))
                        },
                    )
                    artists.take(5).forEachIndexed { idx, artist ->
                        val row = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            minimumHeight = context.dp(56)
                            setPadding(context.dp(6), context.dp(8), context.dp(6), context.dp(8))
                            background = context.ripple(null, shape(context.dpF(14f), Color.WHITE))
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { callbacks.onArtistClick(artist.id) }
                            pressScale()
                        }
                        val rankTv = context.label(String.format(Locale.US, "%02d", idx + 1), 14f, 800, c.accent).apply {
                            fontFeatureSettings = "tnum"
                            gravity = Gravity.CENTER
                        }
                        row.addView(rankTv, LinearLayout.LayoutParams(context.dp(26), WRAP_CONTENT))

                        val avatar = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        loadCircleAvatar(avatar, media.userAvatars[artist.id], artist.name.orEmpty(), c)
                        activeAvatarViews += artist to avatar
                        row.addView(
                            avatar,
                            LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply {
                                marginStart = context.dp(8)
                                marginEnd = context.dp(12)
                            },
                        )

                        val nameTv = context.label(artist.name.orEmpty(), 15f, 600, c.inkPrimary).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        row.addView(nameTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                        if (artist.works > 0) {
                            row.addView(
                                context.label(
                                    context.getString(R.string.year_review_works_count_short, numbers.format(artist.works)),
                                    12f,
                                    600,
                                    c.inkSecondary,
                                ).apply { fontFeatureSettings = "tnum" },
                                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                                    marginStart = context.dp(8)
                                    marginEnd = context.dp(4)
                                },
                            )
                        }
                        row.addView(chevronView(c.inkSecondary), LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
                        artistCard.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    }
                    dynamicContainer.addView(artistCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }

                if (tags.isNotEmpty()) {
                    val tagCard = storyCard(c, radiusDp = 22)
                    tagCard.addView(
                        context.label(context.getString(R.string.year_review_top_tags), 12f, 700, c.inkSecondary),
                    )
                    val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                    tags.forEachIndexed { idx, tag ->
                        val labelText = tag.displayLabel()
                        val keyword = tag.searchKeyword()
                        if (labelText.isBlank()) return@forEachIndexed
                        val isTop = idx == 0
                        val chip = context.label(if (isTop) "✦ $labelText" else "#$labelText", if (isTop) 14f else 13f, if (isTop) 700 else 600, if (isTop) c.onAccentFill else c.accent).apply {
                            minHeight = context.dp(40)
                            gravity = Gravity.CENTER
                            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
                            background = context.ripple(
                                shape(999f, if (isTop) c.accentFill else c.chipFill, if (isTop) null else c.chipStroke, context.hairlinePx()),
                                shape(999f, Color.WHITE),
                            )
                            isClickable = true
                            isFocusable = true
                            setOnClickListener {
                                if (keyword.isNotBlank()) callbacks.onTagClick(keyword)
                            }
                            pressScale()
                        }
                        flex.addView(
                            chip,
                            FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                                marginEnd = context.dp(8)
                                topMargin = context.dp(8)
                            },
                        )
                    }
                    tagCard.addView(
                        flex,
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
                    )
                    dynamicContainer.addView(
                        tagCard,
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = if (artists.isNotEmpty()) context.dp(12) else 0
                        },
                    )
                }
            }

            if (page.hasBothTabs) {
                val toggle = buildSegmentedToggle(
                    firstLabel = context.getString(R.string.year_review_tab_bookmarks),
                    secondLabel = context.getString(R.string.year_review_tab_browsing),
                    firstSelected = activeTab == TasteSourceTab.ACTIONS,
                    c = c,
                ) { isFirst ->
                    val next = if (isFirst) TasteSourceTab.ACTIONS else TasteSourceTab.BROWSING
                    if (next != activeTab) {
                        populateTab(next)
                    }
                }
                column.addView(
                    toggle,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
                )
                staggerTargets += toggle
            }

            populateTab(activeTab)
            mediaUpdaters += { map, _ ->
                activeAvatarViews.forEach { (artist, imageView) ->
                    val url = map.userAvatars[artist.id]
                    if (url != null) {
                        loadCircleAvatar(imageView, url, artist.name.orEmpty(), c)
                    }
                }
            }

            column.addView(
                dynamicContainer,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )
            staggerTargets += dynamicContainer
        }

        // ── 7. 月度趋势（交互式动态柱状图） ──────────────────────────────────────

        private fun bindMonthly(page: YearInReviewPage.Monthly, c: YearInReviewChapterColors) {
            addChapterHeader("MONTHLY", context.getString(R.string.year_review_monthly), c)

            val availableModes = buildList {
                if (page.hasBrowsingSeries) add(MonthlySeriesMode.BROWSING to context.getString(R.string.year_review_browsing))
                if (page.hasBookmarkSeries) add(MonthlySeriesMode.BOOKMARKS to context.getString(R.string.year_review_bookmarks))
                if (page.hasDownloadSeries) add(MonthlySeriesMode.DOWNLOADS to context.getString(R.string.year_review_downloads))
            }
            var activeMode = availableModes.firstOrNull()?.first ?: MonthlySeriesMode.BROWSING
            fun activePeakMonthNumber(): Int? = when (activeMode) {
                MonthlySeriesMode.BROWSING -> page.peakBrowsingMonth?.month
                MonthlySeriesMode.BOOKMARKS -> page.peakBookmarkMonth?.month
                MonthlySeriesMode.DOWNLOADS -> page.peakDownloadMonth?.month
            }

            var selectedMonthNum = activePeakMonthNumber() ?: page.peakMonth?.month ?: page.months.last().month
            val monthMap = page.months.associateBy { it.month }

            // 焦点月份详情卡
            val detailCard = storyCard(c, elevated = true, radiusDp = 22)
            val detailTop = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val monthNameTv = context.label("", 24f, 800, c.inkPrimary)
            val peakBadge = context.label(
                context.getString(R.string.year_review_peak_month_badge),
                11f,
                700,
                c.onAccentFill,
            ).apply {
                background = shape(999f, c.accentFill)
                setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            }
            detailTop.addView(monthNameTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            detailTop.addView(peakBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            detailCard.addView(detailTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            val detailMetrics = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val browseCol = metricInlineCell(context.getString(R.string.year_review_browsing), c)
            val bookmarkCol = metricInlineCell(context.getString(R.string.year_review_bookmarks), c)
            val downloadCol = metricInlineCell(context.getString(R.string.year_review_downloads), c)
            val followCol = metricInlineCell(context.getString(R.string.year_review_follows), c)
            detailMetrics.addView(browseCol.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            detailMetrics.addView(bookmarkCol.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            detailMetrics.addView(downloadCol.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            detailMetrics.addView(followCol.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            detailCard.addView(
                detailMetrics,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )

            fun updateDetail(monthNum: Int) {
                selectedMonthNum = monthNum
                val data = monthMap[monthNum]
                val monthLabel = formatMonthName(monthNum)
                val browseStr = data?.browsing?.let(numbers::format) ?: "—"
                val bookmarkStr = data?.actions?.bookmark?.let(numbers::format) ?: "—"
                monthNameTv.text = monthLabel
                peakBadge.visibility = if (activePeakMonthNumber() == monthNum) View.VISIBLE else View.GONE
                browseCol.second.text = browseStr
                bookmarkCol.second.text = bookmarkStr
                downloadCol.second.text = data?.actions?.download?.let(numbers::format) ?: "—"
                followCol.second.text = data?.actions?.follow?.let(numbers::format) ?: "—"
                detailCard.contentDescription = context.getString(
                    R.string.year_review_month_detail,
                    monthLabel,
                    browseStr,
                    bookmarkStr,
                )
            }

            val chart = YearInReviewMonthlyChartView(context).apply {
                bind(page.months, monthShortLabels, activePeakMonthNumber(), selectedMonthNum, activeMode, c)
                setOnMonthSelectedListener { monthNum, _ -> updateDetail(monthNum) }
            }

            if (availableModes.size >= 2) {
                val toggle = buildMultiToggle(
                    labels = availableModes.map { it.second },
                    initialIndex = 0,
                    c = c,
                ) { idx ->
                    activeMode = availableModes[idx].first
                    val nextPeak = activePeakMonthNumber()
                    if (nextPeak != null) {
                        selectedMonthNum = nextPeak
                    }
                    chart.bind(page.months, monthShortLabels, nextPeak, selectedMonthNum, activeMode, c)
                    chart.playRevealAnimation()
                    updateDetail(selectedMonthNum)
                }
                column.addView(
                    toggle,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
                )
                staggerTargets += toggle
            }

            column.addView(
                detailCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
            staggerTargets += detailCard

            val chartCard = storyCard(c, radiusDp = 24, padH = 14, padV = 16)
            chartCard.addView(chart, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(188)))
            chartCard.addView(
                context.label(context.getString(R.string.year_review_monthly_hint), 12f, 500, c.inkSecondary).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )
            column.addView(
                chartCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
            staggerTargets += chartCard
            customAnimations += { chart.playRevealAnimation() }
            finishCustomAnimations += { chart.finishRevealImmediately() }

            updateDetail(selectedMonthNum)
        }

        // ── 8. 终章纪念卡 ────────────────────────────────────────────────────────

        private fun bindFinale(page: YearInReviewPage.Finale, c: YearInReviewChapterColors) {
            addChapterHeader("SUMMARY CARD", context.getString(R.string.year_review_finale_title), c)

            val ticket = YearInReviewTicketCardView(context).apply {
                applyChapterColors(c)
                setPadding(context.dp(22), context.dp(22), context.dp(22), context.dp(18))
            }
            exportTarget = ticket

            // 顶部：用户头像 + 名字 + 年份胶囊
            val headRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val avatar = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val ownerName = context.label(context.getString(R.string.year_review_title), 17f, 700, c.inkPrimary).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val ownerSub = context.label(
                context.getString(R.string.year_review_hero, page.year),
                12f,
                500,
                c.inkSecondary,
            )
            titleCol.addView(ownerName)
            titleCol.addView(ownerSub, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })

            val yearPill = context.label(page.year.toString(), 14f, 800, c.onAccentFill).apply {
                background = shape(999f, c.accentFill)
                setPadding(context.dp(12), context.dp(5), context.dp(12), context.dp(5))
                fontFeatureSettings = "tnum"
            }

            headRow.addView(
                avatar,
                LinearLayout.LayoutParams(context.dp(42), context.dp(42)).apply { marginEnd = context.dp(12) },
            )
            headRow.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            headRow.addView(yearPill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) })
            ticket.addView(headRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            mediaUpdaters += { _, viewer ->
                val displayName = viewer.name ?: context.getString(R.string.year_review_title)
                ownerName.text = displayName
                loadCircleAvatar(avatar, viewer.avatarUrl, displayName, c)
            }

            // 中部 2×2 核心数字网格
            val summaryStats = buildList {
                page.records?.let { add(R.string.year_review_history_records to it) }
                page.activeDays?.let {
                    val labelRes = if (page.activeDaysFromBrowsing) {
                        R.string.year_review_active_days
                    } else {
                        R.string.year_review_platform_presence_title
                    }
                    add(labelRes to it)
                }
                page.bookmarks?.let { add(R.string.year_review_bookmarks to it) }
                page.downloads?.let { add(R.string.year_review_downloads to it) }
                if (size < 4) page.follows?.let { add(R.string.year_review_follows to it) }
                if (size < 4) page.longestStreak?.let { add(R.string.year_review_longest_streak to it) }
            }.take(4)

            if (summaryStats.isNotEmpty()) {
                val statsContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                summaryStats.chunked(2).forEachIndexed { rowIdx, pair ->
                    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    pair.forEachIndexed { colIdx, (labelRes, value) ->
                        val box = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            background = shape(context.dpF(16f), c.chipFill, c.chipStroke, context.hairlinePx())
                            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                        }
                        val num = context.label(numbers.format(value), 26f, 800, c.inkPrimary).apply {
                            fontFeatureSettings = "tnum"
                            letterSpacing = -0.02f
                        }
                        countUpTargets += num to value
                        box.addView(num)
                        box.addView(
                            context.label(context.getString(labelRes), 11.5f, 500, c.inkSecondary).apply {
                                maxLines = 2
                                lineHeightRatio(1.25f)
                            },
                            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(3) },
                        )
                        row.addView(
                            box,
                            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                                if (colIdx > 0) marginStart = context.dp(10)
                            },
                        )
                    }
                    if (pair.size == 1) {
                        row.addView(
                            Space(context),
                            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = context.dp(10) },
                        )
                    }
                    statsContainer.addView(
                        row,
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            if (rowIdx > 0) topMargin = context.dp(10)
                        },
                    )
                }
                ticket.addView(
                    statsContainer,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) },
                )
            }

            // 精华亮点胶囊：Top 画师 / Top 标签 / 峰值月份 / 峰值小时 / 慧眼早发现 / 阅读 / 馆藏
            val highlights = buildList {
                page.topArtist?.name?.takeIf { it.isNotBlank() }?.let {
                    add(context.getString(R.string.year_review_top_artist_short, it))
                }
                page.topTag?.displayLabel()?.takeIf { it.isNotBlank() }?.let {
                    add("#$it")
                }
                page.peakMonth?.let { m ->
                    add(context.getString(R.string.year_review_peak_month_short, formatMonthName(m)))
                }
                page.peakHour?.takeIf { it in 0..23 }?.let { h ->
                    add(context.getString(R.string.year_review_finale_peak_hour, h))
                }
                page.earlyDiscoveryPct?.takeIf { it > 0 }?.let { pct ->
                    add(context.getString(R.string.year_review_finale_early_pct, pct))
                }
                page.readingDurationMs?.takeIf { it >= 60_000L }?.let { ms ->
                    add(context.getString(R.string.year_review_finale_reading, formatDurationMs(ms)))
                }
                if (size < 5) {
                    page.localLibraryWorks?.takeIf { it > 0 }?.let { count ->
                        add(context.getString(R.string.year_review_finale_library, numbers.format(count)))
                    }
                }
            }.take(5)
            if (highlights.isNotEmpty()) {
                val hlRow = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                highlights.forEach { text ->
                    hlRow.addView(
                        pillTag(text, c, highlight = true),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            topMargin = context.dp(8)
                        },
                    )
                }
                ticket.addView(
                    hlRow,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
            }

            // 票券虚线底栏区域（给 YearInReviewTicketCardView 62dp 虚线齿孔留位）
            val footerBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(28), 0, context.dp(4))
            }
            footerBar.addView(
                context.label("PIXIV-SHAFT", 11f, 800, c.accent).apply { letterSpacing = 0.16f },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
            )
            page.asOf?.let { ts ->
                footerBar.addView(
                    context.label(dateFormat.format(Date(ts)), 11.5f, 500, c.inkSecondary).apply {
                        fontFeatureSettings = "tnum"
                    },
                )
            }
            ticket.addView(
                footerBar,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )

            column.addView(
                ticket,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
            )
            staggerTargets += ticket

            // 保存图片到相册次操作胶囊
            val saveBtn = context.label(
                context.getString(R.string.year_review_save_card),
                14f,
                600,
                c.accent,
            ).apply {
                gravity = Gravity.CENTER
                minHeight = context.dp(48)
                setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(10))
                background = context.ripple(
                    shape(999f, c.chipFill, c.chipStroke, context.hairlinePx()),
                    shape(999f, Color.WHITE),
                )
                val icon = AppCompatResources.getDrawable(context, R.drawable.ic_save_image_24)?.mutate()?.apply {
                    setTint(c.accent)
                    setBounds(0, 0, context.dp(18), context.dp(18))
                }
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = context.dp(8)
                isClickable = true
                isFocusable = true
                setOnClickListener { callbacks.onSavePoster(ticket, page) }
                pressScale()
            }
            column.addView(
                saveBtn,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = context.dp(14)
                },
            )
            staggerTargets += saveBtn
        }

        // ── 通用构建零件 ──────────────────────────────────────────────────────────

        internal fun addChapterHeader(eyebrow: String, title: String, c: YearInReviewChapterColors) {
            val eyebrowTv = eyebrowLabel(eyebrow, c)
            column.addView(eyebrowTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            staggerTargets += eyebrowTv

            val titleTv = context.label(title, 28f, 800, c.inkPrimary).apply {
                lineHeightRatio(1.25f)
                ViewCompat.setAccessibilityHeading(this, true)
            }
            column.addView(
                titleTv,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )
            staggerTargets += titleTv
        }

        internal fun eyebrowLabel(text: String, c: YearInReviewChapterColors): TextView =
            context.label(text, 11.5f, 700, c.accent).apply {
                letterSpacing = 0.14f
            }

        internal fun storyCard(
            c: YearInReviewChapterColors,
            elevated: Boolean = false,
            radiusDp: Int = 22,
            padH: Int = 20,
            padV: Int = 18,
        ): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(
                context.dpF(radiusDp.toFloat()),
                if (elevated) c.cardElevatedFill else c.cardFill,
                c.cardStroke,
                context.hairlinePx(),
            )
            setPadding(context.dp(padH), context.dp(padV), context.dp(padH), context.dp(padV))
        }

        internal fun iconBadge(@DrawableRes iconRes: Int, c: YearInReviewChapterColors): FrameLayout {
            val r = context.dpF(14f)
            val cut = context.dpF(6f)
            return FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    cornerRadii = floatArrayOf(r, r, r, r, r, r, cut, cut)
                    setColor(c.chipFill)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(
                    ImageView(context).apply {
                        setImageResource(iconRes)
                        imageTintList = ColorStateList.valueOf(c.accent)
                    },
                    FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER),
                )
            }
        }

        internal fun progressBarStrip(ratio: Float, @ColorInt fill: Int, @ColorInt track: Int): FrameLayout =
            FrameLayout(context).apply {
                background = shape(999f, track)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                val bar = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val clamped = ratio.coerceIn(0f, 1f)
                    if (clamped > 0f) {
                        addView(
                            View(context).apply { background = shape(999f, fill) },
                            LinearLayout.LayoutParams(0, MATCH_PARENT, clamped.coerceAtLeast(0.05f)),
                        )
                    }
                    if (clamped < 1f) {
                        addView(Space(context), LinearLayout.LayoutParams(0, MATCH_PARENT, (1f - clamped).coerceAtLeast(0.001f)))
                    }
                }
                addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }

        internal fun pillTag(text: String, c: YearInReviewChapterColors, highlight: Boolean = false): TextView =
            context.label(text, 12f, 600, if (highlight) c.accent else c.inkSecondary).apply {
                background = shape(
                    999f,
                    if (highlight) c.chipFill else c.cardFill,
                    if (highlight) c.chipStroke else c.cardStroke,
                    context.hairlinePx(),
                )
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
            }

        internal fun compactWorkRow(
            item: YearInReviewItem,
            eyebrow: String,
            c: YearInReviewChapterColors,
        ): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(72)
                background = context.ripple(
                    shape(context.dpF(20f), c.cardFill, c.cardStroke, context.hairlinePx()),
                    shape(context.dpF(20f), Color.WHITE),
                )
                setPadding(context.dp(12), context.dp(10), context.dp(14), context.dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener { callbacks.onItemClick(item) }
                pressScale()
            }

            val thumbBox = FrameLayout(context).apply {
                background = shape(context.dpF(14f), c.chipFill, c.chipStroke, context.hairlinePx())
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val thumbIcon = ImageView(context).apply {
                setImageResource(workIconFor(item.type))
                imageTintList = ColorStateList.valueOf(c.accent)
                alpha = 0.65f
            }
            thumbBox.addView(thumbIcon, FrameLayout.LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER))

            val thumbImg = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.GONE
            }
            thumbBox.addView(thumbImg, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            row.addView(thumbBox, LinearLayout.LayoutParams(context.dp(52), context.dp(52)))

            val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(
                context.label(eyebrow, 11.5f, 600, c.accent).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val titleTv = context.label(itemDisplayName(item), 15f, 600, c.inkPrimary).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(
                titleTv,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(3) },
            )
            mediaUpdaters += { map, _ ->
                bindCoverImage(thumbImg, map.coverFor(item.type, item.id))
                if (item.title.isNullOrBlank() && item.name.isNullOrBlank()) {
                    map.titleFor(item.type, item.id)?.let { resolved ->
                        titleTv.text = resolved
                    }
                }
            }
            row.addView(
                textCol,
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    marginStart = context.dp(12)
                    marginEnd = context.dp(8)
                },
            )
            row.addView(chevronView(c.inkSecondary), LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
            return row
        }

        internal fun addSourceStatusCard(
            source: YearInReviewSource?,
            c: YearInReviewChapterColors,
            isActions: Boolean = false,
        ) {
            val msgRes = when (source?.status) {
                "disabled" -> R.string.year_review_source_disabled
                "pending" -> if (isActions) R.string.year_review_source_actions_pending else R.string.year_review_source_pending
                "not_linked" -> R.string.year_review_source_not_linked
                "no_coverage" -> R.string.year_review_source_no_coverage
                else -> R.string.year_review_source_unavailable
            }
            val card = storyCard(c, elevated = true, radiusDp = 24)
            card.addView(
                iconBadge(R.drawable.ic_history_black_24dp, c),
                LinearLayout.LayoutParams(context.dp(44), context.dp(44)),
            )
            card.addView(
                context.label(context.getString(msgRes), 16f, 600, c.inkPrimary).apply {
                    lineHeightRatio(1.45f)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )
            if (msgRes == R.string.year_review_source_pending ||
                msgRes == R.string.year_review_source_actions_pending ||
                msgRes == R.string.year_review_source_unavailable
            ) {
                val retryBtn = context.label(context.getString(R.string.retry), 14f, 600, c.onAccentFill).apply {
                    gravity = Gravity.CENTER
                    minHeight = context.dp(48)
                    setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(10))
                    background = context.ripple(shape(999f, c.accentFill), shape(999f, Color.WHITE))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { callbacks.onRetry() }
                    pressScale()
                }
                card.addView(
                    retryBtn,
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
                )
            }
            column.addView(
                card,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) },
            )
            staggerTargets += card
        }

        internal fun addCoverageFootnote(source: YearInReviewSource?, c: YearInReviewChapterColors) {
            val since = source?.countedSince ?: return
            val text = context.getString(
                if (source.truncated) R.string.year_review_truncated else R.string.year_review_counted_since,
                dateFormat.format(Date(since)),
            )
            val note = context.label(text, 12.5f, 500, c.inkSecondary).apply {
                lineHeightRatio(1.45f)
            }
            column.addView(
                note,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
            staggerTargets += note
        }

        private fun registerImageView(imageView: ImageView) {
            if (!managedImageViews.contains(imageView)) {
                managedImageViews += imageView
            }
        }

        internal fun buildSegmentedToggle(
            firstLabel: String,
            secondLabel: String,
            firstSelected: Boolean,
            c: YearInReviewChapterColors,
            onToggle: (firstSelected: Boolean) -> Unit,
        ): LinearLayout = buildMultiToggle(
            labels = listOf(firstLabel, secondLabel),
            initialIndex = if (firstSelected) 0 else 1,
            c = c,
        ) { idx -> onToggle(idx == 0) }

        internal fun buildMultiToggle(
            labels: List<String>,
            initialIndex: Int,
            c: YearInReviewChapterColors,
            onSelect: (index: Int) -> Unit,
        ): LinearLayout {
            val group = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                background = shape(999f, c.cardFill, c.cardStroke, context.hairlinePx())
                setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
            }
            var selectedIdx = initialIndex.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
            val buttons = labels.map { label ->
                context.label(label, 13f, 600, c.inkPrimary).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            }

            fun styleButtons() {
                buttons.forEachIndexed { idx, btn ->
                    val selected = idx == selectedIdx
                    btn.gravity = Gravity.CENTER
                    btn.minHeight = context.dp(42)
                    btn.setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                    btn.setTextColor(if (selected) c.onAccentFill else c.inkSecondary)
                    btn.typeface = context.v3Font(if (selected) 700 else 500)
                    btn.background = if (selected) shape(999f, c.accentFill) else null
                    btn.isSelected = selected
                }
            }
            buttons.forEachIndexed { idx, btn ->
                btn.setOnClickListener {
                    if (selectedIdx != idx) {
                        selectedIdx = idx
                        it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        styleButtons()
                        onSelect(idx)
                    }
                }
                group.addView(btn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            styleButtons()
            return group
        }

        internal fun metricInlineCell(label: String, c: YearInReviewChapterColors): Pair<LinearLayout, TextView> {
            val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val num = context.label("—", 20f, 800, c.accent).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this,
                    11,
                    20,
                    1,
                    TypedValue.COMPLEX_UNIT_SP,
                )
            }
            val caption = context.label(label, 11.5f, 500, c.inkSecondary).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            box.addView(num)
            box.addView(caption, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
            return box to num
        }

        internal fun chevronView(@ColorInt tint: Int): ImageView = ImageView(context).apply {
            setImageResource(R.drawable.ic_v3_chevron_24)
            imageTintList = ColorStateList.valueOf(tint)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        internal fun itemDisplayName(item: YearInReviewItem): String =
            item.title?.takeIf(String::isNotBlank)
                ?: item.name?.takeIf(String::isNotBlank)
                ?: context.getString(R.string.year_review_item_fallback, item.id.toString())

        @DrawableRes
        internal fun workIconFor(type: String?): Int = when (type) {
            "novel" -> R.drawable.ic_baseline_menu_book_24
            "user" -> R.drawable.ic_setcat_person
            else -> R.drawable.baseline_auto_awesome_24
        }

        internal fun formatMonthName(monthNum: Int): String {
            val cal = Calendar.getInstance(locale).apply {
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.MONTH, (monthNum - 1).coerceIn(0, 11))
            }
            return monthLongFormat.format(cal.time)
        }

        internal fun shortIsoDate(iso: String): String {
            val parts = iso.split('-')
            if (parts.size != 3) return iso
            val m = parts[1].toIntOrNull() ?: return iso
            val d = parts[2].toIntOrNull() ?: return iso
            return "$m/$d"
        }

        internal fun formatDurationMs(durationMs: Long): String {
            val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
            val totalMinutes = totalSeconds / 60L
            val hours = totalMinutes / 60L
            val minutes = totalMinutes % 60L
            return when {
                hours > 0L -> context.getString(R.string.year_review_reading_duration_hm, hours.toInt(), minutes.toInt())
                totalMinutes > 0L -> context.getString(R.string.year_review_reading_duration_m, totalMinutes.toInt())
                else -> context.getString(R.string.year_review_reading_duration_s, totalSeconds.toInt())
            }
        }

        internal fun bindCoverImage(imageView: ImageView, url: String?) {
            registerImageView(imageView)
            val key = "cover:${url.orEmpty()}"
            if (imageView.tag == key) return
            imageView.tag = key
            val glideUrl = url?.let { GlideUtil.getUrl(it) }
            if (glideUrl == null) {
                runCatching { Glide.with(imageView).clear(imageView) }
                imageView.visibility = View.GONE
                return
            }
            imageView.visibility = View.VISIBLE
            val baseRequest = Glide.with(imageView)
                .load(glideUrl)
                .transform(CenterCrop())
            val finalRequest = if (motionEnabled()) {
                baseRequest.transition(DrawableTransitionOptions.withCrossFade(220))
            } else {
                baseRequest
            }
            finalRequest.into(imageView)
        }

        internal fun loadCircleAvatar(
            imageView: ImageView,
            url: String?,
            fallbackName: String,
            c: YearInReviewChapterColors,
        ) {
            registerImageView(imageView)
            val key = "avatar:${url.orEmpty()}:$fallbackName:${c.accent}"
            if (imageView.tag == key) return
            imageView.tag = key
            val initialDrawable = createInitialBadgeDrawable(fallbackName, c)
            val glideUrl = url?.let { GlideUtil.getUrl(it) }
            if (glideUrl == null) {
                runCatching { Glide.with(imageView).clear(imageView) }
                imageView.setImageDrawable(initialDrawable)
                return
            }
            Glide.with(imageView)
                .load(glideUrl)
                .transform(CircleCrop())
                .placeholder(initialDrawable)
                .error(initialDrawable)
                .into(imageView)
        }

        private fun createInitialBadgeDrawable(name: String, c: YearInReviewChapterColors): android.graphics.drawable.Drawable {
            val letter = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "P"
            val side = context.dp(40)
            return object : android.graphics.drawable.Drawable() {
                private val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = c.chipFill
                }
                private val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = context.dpF(1.2f)
                    color = c.chipStroke
                }
                private val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = c.accent
                    textAlign = android.graphics.Paint.Align.CENTER
                    textSize = context.dpF(15f)
                    typeface = context.v3Font(700)
                }

                override fun draw(canvas: android.graphics.Canvas) {
                    val r = minOf(bounds.width(), bounds.height()) / 2f
                    val cx = bounds.exactCenterX()
                    val cy = bounds.exactCenterY()
                    canvas.drawCircle(cx, cy, r, bg)
                    canvas.drawCircle(cx, cy, r - stroke.strokeWidth / 2f, stroke)
                    val textY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                    canvas.drawText(letter, cx, textY, textPaint)
                }

                override fun setAlpha(alpha: Int) = Unit
                override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

                @Suppress("OVERRIDE_DEPRECATION")
                override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

                override fun getIntrinsicWidth(): Int = side
                override fun getIntrinsicHeight(): Int = side
            }
        }
    }

    private companion object {
        const val PAYLOAD_MEDIA = "media"
        const val PAYLOAD_INSETS = "insets"
    }
}
