package ceui.pixiv.ui.settings.downloadpath

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.FragmentManager
import ceui.lisa.R
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.template.PageNumbering
import ceui.pixiv.download.template.TemplateSamples
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.google.android.material.bottomsheet.BottomSheetBehavior

/**
 * 全部 11 套整理方案的分类 Bento 画廊 Sheet：
 * - 按「推荐常用 / 按分类与时间 / 极简与详尽」三组呈现，每卡带矢量目录拓扑图标、白话说明与真实路径示例；
 * - 选中态以主题浅底 + 1.5dp 强调描边 + 右上实心圆勾标识；
 * - 通过 `FragmentResult` 回传结果，转屏与重建后仍安全可靠。
 */
internal class PresetGallerySheet : V3BottomSheetBase() {

    override val maxHeightFraction: Float = 0.88f

    private var picked = false
    private var dismissRunnable: Runnable? = null
    private val cardViews = LinkedHashMap<ConfigPresets.Id, PresetCardHandles>()

    private data class PresetCardHandles(
        val card: LinearLayout,
        val icon: PresetTopologyIconView,
        val badge: FrameLayout,
    )

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        ) ?: return
        BottomSheetBehavior.from(sheet).maxWidth = requireContext().dp(MAX_SHEET_WIDTH_DP)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val v3 = V3Palette.from(ctx)
        val activeId = arguments?.getString(ARG_ACTIVE_PRESET_ID)
            ?.let { runCatching { ConfigPresets.Id.valueOf(it) }.getOrNull() }
        val numbering = DownloadsRegistry.store.loadOrFallback().pageNumbering

        val root = ConstraintLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            background = GradientDrawable().apply {
                val r = ctx.dpF(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(ctx.color(R.color.v3_bg))
            }
            clipToOutline = true
        }

        val handleId = View.generateViewId()
        val headerId = View.generateViewId()
        val dividerId = View.generateViewId()

        val dragHandle = View(ctx).apply {
            id = handleId
            background = shape(ctx.dpF(2f), v3.cardHairline)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(
            dragHandle,
            ConstraintLayout.LayoutParams(ctx.dp(36), ctx.dp(4)).apply {
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topMargin = ctx.dp(10)
            },
        )

        val header = LinearLayout(ctx).apply {
            id = headerId
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(ctx.dp(24), ctx.dp(2), ctx.dp(12), ctx.dp(14))
        }
        val titleCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(
            ctx.label(getString(R.string.dp_presets_sheet_title), 21f, 700, ctx.color(R.color.v3_text_1)).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            },
        )
        titleCol.addView(
            ctx.label(getString(R.string.dp_presets_sheet_subtitle), 13f, 400, ctx.color(R.color.v3_text_2)).apply {
                lineHeightRatio(1.4f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) },
        )
        header.addView(
            titleCol,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ctx.dp(8) },
        )
        header.addView(
            IconButton(
                context = ctx,
                drawable = R.drawable.ic_close_black_24dp,
                description = getString(R.string.rank_gate_sheet_close),
                tint = ctx.color(R.color.v3_text_2),
            ).apply {
                setOnClickListener { dismissAllowingStateLoss() }
            },
            LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)),
        )
        root.addView(
            header,
            ConstraintLayout.LayoutParams(0, -2).apply {
                topToBottom = handleId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topMargin = ctx.dp(6)
            },
        )

        val divider = View(ctx).apply {
            id = dividerId
            setBackgroundResource(R.drawable.hairline_divider)
        }
        root.addView(
            divider,
            ConstraintLayout.LayoutParams(0, 1).apply {
                topToBottom = headerId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(24))
        }

        cardViews.clear()
        val groups = listOf(
            PresetGroup.RECOMMENDED to R.string.dp_preset_group_recommended,
            PresetGroup.ORGANIZED to R.string.dp_preset_group_organized,
            PresetGroup.SPECIALIZED to R.string.dp_preset_group_specialized,
        )

        groups.forEachIndexed { groupIdx, (group, titleRes) ->
            val items = DownloadPathCatalog.PRESETS.filter { it.group == group }
            if (items.isEmpty()) return@forEachIndexed
            body.addView(
                buildGroupHeader(ctx, v3, getString(titleRes)),
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = ctx.dp(if (groupIdx == 0) 4 else 22)
                    bottomMargin = ctx.dp(10)
                },
            )
            items.forEachIndexed { idx, meta ->
                val handles = buildPresetCard(ctx, v3, meta, numbering, meta.id == activeId)
                cardViews[meta.id] = handles
                body.addView(
                    handles.card,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        if (idx > 0) topMargin = ctx.dp(10)
                    },
                )
            }
        }

        val scroll = NestedScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(
            scroll,
            ConstraintLayout.LayoutParams(0, ConstraintLayout.LayoutParams.WRAP_CONTENT).apply {
                constrainedHeight = true
                topToBottom = dividerId
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        return root
    }

    override fun onDestroyView() {
        dismissRunnable?.let { view?.removeCallbacks(it) }
        dismissRunnable = null
        cardViews.clear()
        super.onDestroyView()
    }

    private fun buildGroupHeader(ctx: Context, v3: V3Palette, title: String): View =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                View(ctx).apply { background = shape(ctx.dpF(2f), v3.primary) },
                LinearLayout.LayoutParams(ctx.dp(3), ctx.dp(15)).apply { marginEnd = ctx.dp(8) },
            )
            addView(
                ctx.label(title, 15f, 700, ctx.color(R.color.v3_text_1)).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
            )
        }

    private fun buildPresetCard(
        ctx: Context,
        v3: V3Palette,
        meta: PresetMeta,
        numbering: PageNumbering,
        selected: Boolean,
    ): PresetCardHandles {
        val iconView = PresetTopologyIconView(ctx, meta.topology)
        val checkBadge = FrameLayout(ctx).apply {
            background = shape(ctx.dpF(999f), v3.primary)
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_24dp)
                    imageTintList = ColorStateList.valueOf(v3.onPrimary)
                },
                FrameLayout.LayoutParams(ctx.dp(14), ctx.dp(14), Gravity.CENTER),
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconView, LinearLayout.LayoutParams(ctx.dp(42), ctx.dp(42)))
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ctx.label(getString(meta.titleRes), 15f, 600, ctx.color(R.color.v3_text_1)))
                    addView(
                        ctx.label(getString(meta.descRes), 12.5f, 400, ctx.color(R.color.v3_text_2)).apply {
                            lineHeightRatio(1.4f)
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) },
                    )
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = ctx.dp(12)
                    marginEnd = ctx.dp(8)
                },
            )
            addView(checkBadge, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)))
        }

        val samplePath = previewSamplePath(ctx, v3, meta, numbering)
        val previewBoxBg = ColorUtils.compositeColors(
            ctx.color(R.color.v3_surface_2),
            v3.cardFill,
        )
        val previewBox = ctx.label(samplePath, 12f, 500, ctx.color(R.color.v3_text_2)).apply {
            fontFeatureSettings = "tnum"
            lineHeightRatio(1.45f)
            background = shape(ctx.dpF(12f), previewBoxBg)
            setPadding(ctx.dp(12), ctx.dp(9), ctx.dp(12), ctx.dp(9))
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
            minimumHeight = ctx.dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = "${getString(meta.titleRes)}, ${getString(meta.descRes)}"
            addView(topRow, LinearLayout.LayoutParams(-1, -2))
            addView(previewBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })
            pressScale(0.97f)
        }

        val handles = PresetCardHandles(card, iconView, checkBadge)
        applyCardSelection(ctx, v3, handles, selected)

        card.setOnClickListener { view ->
            if (picked) return@setOnClickListener
            picked = true
            WitHaptics.selection(view)
            cardViews.forEach { (id, h) ->
                applyCardSelection(ctx, v3, h, id == meta.id)
            }
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                bundleOf(RESULT_PRESET_ID to meta.id.name),
            )
            if (motionEnabled()) {
                val r = Runnable { dismissAllowingStateLoss() }
                dismissRunnable = r
                view.postDelayed(r, 160L)
            } else {
                dismissAllowingStateLoss()
            }
        }
        return handles
    }

    private fun applyCardSelection(
        ctx: Context,
        v3: V3Palette,
        handles: PresetCardHandles,
        selected: Boolean,
    ) {
        handles.card.isSelected = selected
        handles.icon.setSelectedStyle(selected)
        handles.badge.isVisible = selected
        val bg = if (selected) {
            val fill = ColorUtils.compositeColors(v3.alpha15, v3.cardFill)
            shape(ctx.dpF(22f), fill, v3.textAccent, (ctx.dpF(1.5f)).toInt().coerceAtLeast(1))
        } else {
            ctx.card(22)
        }
        handles.card.background = ctx.ripple(bg, shape(ctx.dpF(22f), Color.WHITE))
    }

    private fun previewSamplePath(
        ctx: Context,
        v3: V3Palette,
        meta: PresetMeta,
        numbering: PageNumbering,
    ): CharSequence {
        val cfg = ConfigPresets.of(
            meta.id,
            StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images),
            StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads),
        )
        val template = cfg.resolve(meta.previewBucket).template
        return when (val r = TemplateSamples.preview(template, meta.previewBucket, TemplateSamples.PreviewScenario.DEFAULT, numbering)) {
            is TemplateSamples.Preview.Ok -> ctx.formatStyledPath(r.cleaned, v3)
            is TemplateSamples.Preview.Failure -> "⚠ ${r.message}"
        }
    }

    companion object {
        const val TAG = "PresetGallerySheet"
        const val REQUEST_KEY = "download_path_preset_gallery"
        const val RESULT_PRESET_ID = "preset_id"
        private const val ARG_ACTIVE_PRESET_ID = "active_preset_id"
        private const val MAX_SHEET_WIDTH_DP = 520

        fun show(fm: FragmentManager, activeId: ConfigPresets.Id?) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            PresetGallerySheet().apply {
                arguments = bundleOf(ARG_ACTIVE_PRESET_ID to activeId?.name)
            }.show(fm, TAG)
        }
    }
}
