package ceui.pixiv.ui.publish

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.Glide

/**
 * 画廊级作品画布舞台：
 * - 空态：26dp 主题浅染虚线 Hero 工作台，清晰说明格式与上限，单一实色主操作「从相册选择插画」；
 * - 有图态：顶部 26dp 自适应比例封面舞台（含分辨率/体积/格式毛玻璃角标、设为封面、放大预览、单图异常提示）
 *   + 下方可长按拖拽排序的横向胶片条（`ItemTouchHelper`）与末尾虚线「+ 添加」槽 + 200MB 总量计量条。
 */
internal class PublishArtworkStageView(
    context: Context,
    private val kit: PublishStudioKit,
    private val onAddImages: () -> Unit,
    private val onSelectPreview: (Int) -> Unit,
    private val onOpenLightbox: (Int) -> Unit,
    private val onPromoteCover: (Int) -> Unit,
    private val onMoveMedia: (from: Int, to: Int) -> Unit,
    private val onRemoveMedia: (String) -> Unit,
) : LinearLayout(context) {

    private val palette: V3Palette = kit.palette
    private var currentItems: List<PublishMediaItem> = emptyList()
    private var currentPreviewIndex: Int = 0
    private var locked: Boolean = false
    private var currentQuotaRatio: Float = 0.03f

    // ── Empty Hero ──
    private val emptyHero: LinearLayout

    // ── Populated Gallery Stage ──
    private val galleryContainer: LinearLayout
    private val heroFrame: FrameLayout
    private val heroImage: ImageView
    private val heroPageBadge: TextView
    private val heroMetaBadge: TextView
    private val heroSetCoverBtn: TextView
    private val heroZoomBtn: FrameLayout
    private val heroErrorBanner: LinearLayout
    private val heroErrorText: TextView
    private val heroErrorRemoveBtn: TextView
    private val filmstripRecycler: RecyclerView
    private val filmstripAdapter: FilmstripAdapter
    private val quotaSummaryText: TextView
    private val quotaHintText: TextView
    private val quotaFillView: View
    private val quotaTrack: FrameLayout
    private val inspectingHint: TextView

    init {
        orientation = VERTICAL

        // ── 1. Empty Studio Dropzone (26dp rounded Hero) ──
        val emptyBg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                ColorUtils.compositeColors(palette.alpha10, palette.cardFill),
                palette.cardFill,
            ),
        ).apply {
            cornerRadius = context.dpF(26f)
            setStroke(
                context.dpF(1.5f).toInt().coerceAtLeast(1),
                palette.alpha30,
                context.dpF(8f),
                context.dpF(6f),
            )
        }
        emptyHero = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = emptyBg
            setPadding(context.dp(24), context.dp(28), context.dp(24), context.dp(24))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!locked) {
                    WitHaptics.tick(it)
                    onAddImages()
                }
            }

            val icon = context.iconTile(
                icon = R.drawable.ic_publish_illust_24,
                size = 56,
                tint = palette.textAccent,
                fill = ColorUtils.compositeColors(palette.alpha20, palette.cardFill),
            )
            addView(icon, LayoutParams(context.dp(56), context.dp(56)))

            val title = context.label(
                context.getString(R.string.publish_stage_empty_title),
                18f,
                700,
                kit.text1,
            ).apply { gravity = Gravity.CENTER }
            addView(title, LayoutParams(-2, -2).apply { topMargin = context.dp(14) })

            val sub = context.label(
                context.getString(R.string.publish_stage_empty_subtitle),
                13f,
                400,
                kit.text2,
            ).apply {
                gravity = Gravity.CENTER
                lineHeightRatio(1.45f)
            }
            addView(sub, LayoutParams(-1, -2).apply { topMargin = context.dp(6) })

            val pickCta = context.pillButton(
                text = context.getString(R.string.publish_stage_pick_cta),
                primary = true,
                icon = R.drawable.ic_upscale_add_photo,
            ) {
                if (!locked) {
                    WitHaptics.selection(this)
                    onAddImages()
                }
            }
            addView(pickCta, LayoutParams(-2, -2).apply { topMargin = context.dp(18) })

            val specRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
            }
            listOf(
                context.getString(R.string.publish_spec_formats),
                context.getString(R.string.publish_spec_max_pages, PublishLimits.MAX_IMAGES),
                context.getString(R.string.publish_spec_max_size),
            ).forEachIndexed { idx, spec ->
                val chip = context.label(spec, 11f, 500, kit.text2).apply {
                    fontFeatureSettings = "tnum"
                    setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
                    background = shape(context.dpF(999f), kit.surfaceIdleOnCard)
                }
                specRow.addView(
                    chip,
                    LayoutParams(-2, -2).apply {
                        if (idx > 0) marginStart = context.dp(6)
                    },
                )
            }
            addView(specRow, LayoutParams(-1, -2).apply { topMargin = context.dp(16) })
        }
        addView(emptyHero, LayoutParams(-1, -2))

        // ── 2. Populated Gallery Container ──
        galleryContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            isVisible = false
        }

        // Hero Preview Frame (26dp rounded)
        heroFrame = FrameLayout(context).apply {
            background = shape(
                context.dpF(26f),
                ColorUtils.compositeColors(palette.alpha08, palette.cardFill),
                palette.cardHairline,
                context.hairlinePx(),
            )
            clipToOutline = true
        }
        heroImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.publish_stage_zoom_desc)
            setOnClickListener {
                if (currentItems.isNotEmpty()) {
                    WitHaptics.tick(it)
                    onOpenLightbox(currentPreviewIndex)
                }
            }
        }
        heroFrame.addView(heroImage, FrameLayout.LayoutParams(-1, context.dp(256)))

        // Top overlay row (Cover / Page pill + Set as cover + Zoom)
        val topOverlay = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
        }
        heroPageBadge = context.label("", 12f, 700, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(11), context.dp(6), context.dp(11), context.dp(6))
            background = shape(context.dpF(999f), 0xB8101018.toInt())
        }
        topOverlay.addView(heroPageBadge, LayoutParams(-2, -2))
        topOverlay.addView(View(context), LayoutParams(0, 1, 1f))

        heroSetCoverBtn = context.label(
            context.getString(R.string.publish_stage_set_as_cover),
            12f,
            600,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(34)
            setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
            background = context.ripple(
                shape(context.dpF(999f), palette.primary),
                shape(context.dpF(999f), Color.WHITE),
            )
            isVisible = false
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                if (!locked && currentPreviewIndex > 0) {
                    WitHaptics.selection(it)
                    onPromoteCover(currentPreviewIndex)
                }
            }
        }
        topOverlay.addView(heroSetCoverBtn, LayoutParams(-2, -2).apply { marginEnd = context.dp(8) })

        heroZoomBtn = FrameLayout(context).apply {
            minimumWidth = context.dp(36)
            minimumHeight = context.dp(36)
            background = context.ripple(
                shape(999f, 0xB8101018.toInt()),
                shape(999f, Color.WHITE),
            )
            contentDescription = context.getString(R.string.publish_stage_zoom_desc)
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                if (currentItems.isNotEmpty()) {
                    WitHaptics.tick(it)
                    onOpenLightbox(currentPreviewIndex)
                }
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_baseline_remove_red_eye_24)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER),
            )
        }
        topOverlay.addView(heroZoomBtn, LayoutParams(context.dp(36), context.dp(36)))
        heroFrame.addView(topOverlay, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Bottom-start metadata pill
        heroMetaBadge = context.label("", 11.5f, 600, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
            background = shape(context.dpF(999f), 0xB8101018.toInt())
        }
        heroFrame.addView(
            heroMetaBadge,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(context.dp(12), 0, context.dp(12), context.dp(12))
            },
        )

        // Invalid image alert banner inside hero bottom
        heroErrorBanner = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ColorUtils.setAlphaComponent(kit.danger, 0xEB))
            setPadding(context.dp(14), context.dp(10), context.dp(10), context.dp(10))
            isVisible = false
        }
        heroErrorText = context.label("", 12.5f, 600, Color.WHITE)
        heroErrorBanner.addView(heroErrorText, LayoutParams(0, -2, 1f))
        heroErrorRemoveBtn = context.label(
            context.getString(R.string.publish_stage_remove_invalid),
            12f,
            700,
            kit.danger,
        ).apply {
            setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
            background = shape(context.dpF(999f), Color.WHITE)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val target = currentItems.getOrNull(currentPreviewIndex) ?: return@setOnClickListener
                if (!locked) {
                    WitHaptics.tick(it)
                    onRemoveMedia(target.id)
                }
            }
        }
        heroErrorBanner.addView(heroErrorRemoveBtn, LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        heroFrame.addView(heroErrorBanner, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        galleryContainer.addView(heroFrame, LayoutParams(-1, -2))

        // Draggable Filmstrip RecyclerView
        filmstripAdapter = FilmstripAdapter()
        filmstripRecycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            adapter = filmstripAdapter
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val touchHelper = ItemTouchHelper(
            object : ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
                0,
            ) {
                override fun isLongPressDragEnabled(): Boolean = !locked && currentItems.size > 1

                override fun getDragDirs(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                ): Int {
                    if (locked || viewHolder.itemViewType != VIEW_TYPE_MEDIA) return 0
                    return super.getDragDirs(recyclerView, viewHolder)
                }

                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder,
                ): Boolean {
                    if (viewHolder.itemViewType != VIEW_TYPE_MEDIA || target.itemViewType != VIEW_TYPE_MEDIA) {
                        return false
                    }
                    val from = viewHolder.bindingAdapterPosition
                    val to = target.bindingAdapterPosition
                    if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                    if (!filmstripAdapter.moveItemLocally(from, to)) return false
                    WitHaptics.tick(recyclerView)
                    onMoveMedia(from, to)
                    return true
                }

                override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                    super.onSelectedChanged(viewHolder, actionState)
                    if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                        WitHaptics.selection(viewHolder.itemView)
                        if (motionEnabled()) {
                            viewHolder.itemView.animate().scaleX(1.07f).scaleY(1.07f).setDuration(120).start()
                        }
                    }
                }

                override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                    super.clearView(recyclerView, viewHolder)
                    if (motionEnabled()) {
                        viewHolder.itemView.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                    }
                    // 拖拽结束后刷新序号/封面徽标，避免在拖拽过程中触发全量刷新打断手势。
                    filmstripAdapter.refreshOrderBadges()
                }

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
            },
        )
        touchHelper.attachToRecyclerView(filmstripRecycler)

        galleryContainer.addView(
            filmstripRecycler,
            LayoutParams(-1, context.dp(86)).apply { topMargin = context.dp(12) },
        )

        // Quota & Reorder hint row
        val metaRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        quotaSummaryText = context.label("", 12f, 600, kit.text2).apply {
            fontFeatureSettings = "tnum"
        }
        quotaHintText = context.label(
            context.getString(R.string.publish_stage_drag_hint),
            11.5f,
            400,
            kit.text2,
        )
        metaRow.addView(quotaSummaryText, LayoutParams(0, -2, 1f))
        metaRow.addView(quotaHintText, LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        galleryContainer.addView(metaRow, LayoutParams(-1, -2).apply { topMargin = context.dp(8) })

        // 3dp total quota meter
        quotaTrack = FrameLayout(context).apply {
            background = shape(context.dpF(99f), context.getColor(R.color.v3_progress_track))
        }
        quotaFillView = View(context).apply {
            background = shape(context.dpF(99f), palette.primary)
        }
        quotaTrack.addView(quotaFillView, FrameLayout.LayoutParams(0, -1))
        quotaTrack.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            val newW = r - l
            if (newW > 0 && newW != oldR - oldL) {
                applyQuotaBarWidth(newW)
            }
        }
        galleryContainer.addView(quotaTrack, LayoutParams(-1, context.dp(3)).apply { topMargin = context.dp(6) })

        addView(galleryContainer, LayoutParams(-1, -2))

        inspectingHint = context.label("", 12f, 500, palette.textAccent).apply {
            isVisible = false
        }
        addView(inspectingHint, LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
    }

    fun render(state: PublishUiState) {
        locked = state.isInputLocked
        val items = state.draft.media
        val previewIndex = state.safePreviewIndex
        currentItems = items
        currentPreviewIndex = previewIndex

        inspectingHint.isVisible = state.inspectingMediaCount > 0
        if (state.inspectingMediaCount > 0) {
            inspectingHint.text = context.getString(R.string.publish_stage_inspecting, state.inspectingMediaCount)
        }

        if (items.isEmpty()) {
            emptyHero.isVisible = true
            galleryContainer.isVisible = false
            return
        }

        emptyHero.isVisible = false
        galleryContainer.isVisible = true

        val active = items[previewIndex]
        if (heroImage.tag != active.uriString) {
            heroImage.tag = active.uriString
            Glide.with(this)
                .load(Uri.parse(active.uriString))
                .into(heroImage)
        }

        heroPageBadge.text = if (previewIndex == 0) {
            if (items.size > 1) {
                context.getString(R.string.publish_stage_cover_multi, items.size)
            } else {
                context.getString(R.string.publish_stage_cover_single)
            }
        } else {
            context.getString(R.string.publish_stage_page_index, previewIndex + 1, items.size)
        }
        heroSetCoverBtn.isVisible = previewIndex > 0 && !locked

        val dims = if (active.width > 0 && active.height > 0) "${active.width} × ${active.height}" else "—"
        val sizeText = PublishFormatters.formatFileSize(active.sizeBytes)
        val formatSuffix = if (active.willTranscodeTo != null) {
            context.getString(R.string.publish_stage_transcode_badge, active.willTranscodeTo)
        } else {
            active.shortFormatLabel
        }
        heroMetaBadge.text = "$dims · $sizeText · $formatSuffix"
        heroMetaBadge.isVisible = active.error == null

        if (active.error != null) {
            heroErrorBanner.isVisible = true
            heroErrorText.text = mediaErrorText(active.error)
        } else {
            heroErrorBanner.isVisible = false
        }

        val totalBytes = state.draft.totalSizeBytes
        val exceeded = totalBytes > PublishLimits.MAX_TOTAL_BYTES
        quotaSummaryText.text = context.getString(
            R.string.publish_stage_quota_summary,
            items.size,
            PublishFormatters.formatFileSize(totalBytes),
        )
        quotaSummaryText.setTextColor(if (exceeded) kit.danger else kit.text2)
        quotaHintText.isVisible = items.size > 1
        quotaFillView.background = shape(context.dpF(99f), if (exceeded) kit.danger else palette.primary)
        currentQuotaRatio = (totalBytes.toFloat() / PublishLimits.MAX_TOTAL_BYTES.toFloat()).coerceIn(0.03f, 1f)
        applyQuotaBarWidth(quotaTrack.width)

        filmstripAdapter.submit(items, previewIndex)
    }

    private fun applyQuotaBarWidth(trackWidth: Int) {
        if (trackWidth <= 0) return
        val targetW = (trackWidth * currentQuotaRatio).toInt().coerceAtLeast(context.dp(8))
        if (quotaFillView.layoutParams.width != targetW) {
            quotaFillView.layoutParams = FrameLayout.LayoutParams(targetW, -1)
        }
    }

    private fun mediaErrorText(error: PublishMediaError): String = when (error) {
        PublishMediaError.FILE_TOO_LARGE -> context.getString(R.string.publish_media_err_too_large)
        PublishMediaError.ANIMATED_GIF_UNSUPPORTED -> context.getString(R.string.publish_media_err_animated_gif)
        PublishMediaError.UNSUPPORTED_FORMAT -> context.getString(R.string.publish_media_err_unsupported)
        PublishMediaError.UNREADABLE -> context.getString(R.string.publish_media_err_unreadable)
    }

    private inner class FilmstripAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: MutableList<PublishMediaItem> = mutableListOf()
        private var selectedIndex: Int = 0
        private var lastLocked: Boolean = false

        fun moveItemLocally(from: Int, to: Int): Boolean {
            if (from !in items.indices || to !in items.indices || from == to) return false
            val moved = items.removeAt(from)
            items.add(to, moved)
            selectedIndex = when {
                selectedIndex == from -> to
                from < selectedIndex && selectedIndex <= to -> selectedIndex - 1
                to <= selectedIndex && selectedIndex < from -> selectedIndex + 1
                else -> selectedIndex
            }
            notifyItemMoved(from, to)
            return true
        }

        fun refreshOrderBadges() {
            if (items.isNotEmpty()) {
                notifyItemRangeChanged(0, items.size)
            }
        }

        fun submit(newItems: List<PublishMediaItem>, newSelected: Int) {
            if (items == newItems && selectedIndex == newSelected && lastLocked == locked) return
            val oldItems = items.toList()
            val oldSelected = selectedIndex
            val oldLocked = lastLocked
            val oldHadAdd = oldItems.size < PublishLimits.MAX_IMAGES
            val newHadAdd = newItems.size < PublishLimits.MAX_IMAGES

            items = newItems.toMutableList()
            selectedIndex = newSelected
            lastLocked = locked

            if (oldItems == newItems && oldHadAdd == newHadAdd) {
                if (oldLocked != locked) {
                    if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
                } else if (oldSelected != newSelected) {
                    if (oldSelected in items.indices) notifyItemChanged(oldSelected)
                    if (newSelected in items.indices) notifyItemChanged(newSelected)
                }
                return
            }

            val diff = DiffUtil.calculateDiff(
                object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = oldItems.size + if (oldHadAdd) 1 else 0
                    override fun getNewListSize(): Int = newItems.size + if (newHadAdd) 1 else 0
                    override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                        val oldIsAdd = oldPos >= oldItems.size
                        val newIsAdd = newPos >= newItems.size
                        if (oldIsAdd || newIsAdd) return oldIsAdd && newIsAdd
                        return oldItems[oldPos].id == newItems[newPos].id
                    }

                    override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                        val oldIsAdd = oldPos >= oldItems.size
                        val newIsAdd = newPos >= newItems.size
                        if (oldIsAdd || newIsAdd) return oldIsAdd && newIsAdd
                        return oldItems[oldPos] == newItems[newPos] &&
                            (oldPos == oldSelected) == (newPos == newSelected) &&
                            (oldPos == 0) == (newPos == 0) &&
                            oldLocked == locked
                    }
                },
            )
            diff.dispatchUpdatesTo(this)
        }

        private fun showAddSlot(): Boolean = items.size < PublishLimits.MAX_IMAGES

        override fun getItemCount(): Int = items.size + if (showAddSlot()) 1 else 0

        override fun getItemViewType(position: Int): Int =
            if (position < items.size) VIEW_TYPE_MEDIA else VIEW_TYPE_ADD

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == VIEW_TYPE_MEDIA) {
                MediaTileHolder(createMediaTile(parent.context))
            } else {
                AddTileHolder(createAddTile(parent.context))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is MediaTileHolder) {
                holder.bind(items[position], position, position == selectedIndex)
            } else if (holder is AddTileHolder) {
                holder.itemView.setOnClickListener {
                    if (!locked) {
                        WitHaptics.tick(it)
                        onAddImages()
                    }
                }
            }
        }

        private fun createMediaTile(ctx: Context): FrameLayout = FrameLayout(ctx).apply {
            val side = ctx.dp(78)
            layoutParams = RecyclerView.LayoutParams(side, side).apply {
                marginEnd = ctx.dp(8)
                topMargin = ctx.dp(4)
            }
            clipToOutline = true
        }

        private fun createAddTile(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
            val side = ctx.dp(78)
            layoutParams = RecyclerView.LayoutParams(side, side).apply {
                topMargin = ctx.dp(4)
            }
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = ctx.dpF(14f)
                setColor(ColorUtils.compositeColors(palette.alpha08, palette.cardFill))
                setStroke(
                    ctx.dpF(1.2f).toInt().coerceAtLeast(1),
                    palette.alpha30,
                    ctx.dpF(5f),
                    ctx.dpF(4f),
                )
            }
            isClickable = true
            isFocusable = true
            pressScale()
            contentDescription = ctx.getString(R.string.publish_stage_add_more)
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_add_black_24dp)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(ctx.dp(22), ctx.dp(22)),
            )
            addView(
                ctx.label(ctx.getString(R.string.publish_stage_add_short), 11f, 600, palette.textAccent),
                LayoutParams(-2, -2).apply { topMargin = ctx.dp(2) },
            )
        }
    }

    private inner class MediaTileHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container) {
        private val thumb = ImageView(container.context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        private val borderOverlay = View(container.context)
        private val indexPill = container.context.label("", 10f, 700, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(container.context.dp(6), container.context.dp(2), container.context.dp(6), container.context.dp(2))
        }
        private val errorTint = View(container.context).apply {
            setBackgroundColor(ColorUtils.setAlphaComponent(kit.danger, 0x88))
            isVisible = false
        }
        private val removeBtn = FrameLayout(container.context).apply {
            minimumWidth = container.context.dp(28)
            minimumHeight = container.context.dp(28)
            contentDescription = container.context.getString(R.string.publish_stage_remove_image)
            isClickable = true
            isFocusable = true
            addView(
                FrameLayout(container.context).apply {
                    background = shape(999f, 0xBF101018.toInt())
                    addView(
                        ImageView(container.context).apply {
                            setImageResource(R.drawable.ic_close_black_24dp)
                            imageTintList = ColorStateList.valueOf(Color.WHITE)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        FrameLayout.LayoutParams(container.context.dp(12), container.context.dp(12), Gravity.CENTER),
                    )
                },
                FrameLayout.LayoutParams(container.context.dp(20), container.context.dp(20), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, container.context.dp(4), container.context.dp(4), 0)
                },
            )
        }

        init {
            container.background = shape(container.context.dpF(14f), kit.surfaceIdleOnCard)
            container.addView(thumb, FrameLayout.LayoutParams(-1, -1))
            container.addView(errorTint, FrameLayout.LayoutParams(-1, -1))
            container.addView(borderOverlay, FrameLayout.LayoutParams(-1, -1))
            container.addView(
                indexPill,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                    setMargins(container.context.dp(4), 0, 0, container.context.dp(4))
                },
            )
            container.addView(
                removeBtn,
                FrameLayout.LayoutParams(container.context.dp(32), container.context.dp(32), Gravity.TOP or Gravity.END),
            )
        }

        fun bind(item: PublishMediaItem, position: Int, isSelected: Boolean) {
            val ctx = container.context
            if (thumb.tag != item.uriString) {
                thumb.tag = item.uriString
                Glide.with(thumb)
                    .load(Uri.parse(item.uriString))
                    .centerCrop()
                    .into(thumb)
            }
            errorTint.isVisible = !item.isValid
            borderOverlay.background = when {
                !item.isValid -> shape(ctx.dpF(14f), Color.TRANSPARENT, kit.danger, ctx.dp(2))
                isSelected -> shape(ctx.dpF(14f), Color.TRANSPARENT, palette.textAccent, ctx.dpF(2.5f).toInt())
                else -> shape(ctx.dpF(14f), Color.TRANSPARENT, palette.cardHairline, ctx.hairlinePx())
            }
            indexPill.text = if (position == 0) {
                ctx.getString(R.string.publish_stage_cover_tag)
            } else {
                (position + 1).toString()
            }
            indexPill.background = shape(
                ctx.dpF(999f),
                if (position == 0) palette.primary else 0xB8101018.toInt(),
            )
            indexPill.setTextColor(if (position == 0) palette.onPrimary else Color.WHITE)

            container.setOnClickListener {
                WitHaptics.tick(it)
                onSelectPreview(position)
            }
            removeBtn.isVisible = !locked
            removeBtn.setOnClickListener {
                if (!locked) {
                    WitHaptics.tick(it)
                    onRemoveMedia(item.id)
                }
            }
        }
    }

    private class AddTileHolder(view: View) : RecyclerView.ViewHolder(view)

    companion object {
        private const val VIEW_TYPE_MEDIA = 0
        private const val VIEW_TYPE_ADD = 1
    }
}
