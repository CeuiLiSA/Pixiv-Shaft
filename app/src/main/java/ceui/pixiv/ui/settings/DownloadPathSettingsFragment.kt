package ceui.pixiv.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.template.PageNumbering
import ceui.pixiv.download.template.TemplateSamples
import ceui.pixiv.ui.library.LibraryFilterViews
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.settings.downloadpath.BucketTemplateEditorSheet
import ceui.pixiv.ui.settings.downloadpath.DownloadPathCatalog
import ceui.pixiv.ui.settings.downloadpath.DownloadPathSettingsViewModel
import ceui.pixiv.ui.settings.downloadpath.DownloadPathUiState
import ceui.pixiv.ui.settings.downloadpath.PathTreePreviewView
import ceui.pixiv.ui.settings.downloadpath.PresetGallerySheet
import ceui.pixiv.ui.settings.downloadpath.PresetMeta
import ceui.pixiv.ui.settings.downloadpath.PresetTopologyIconView
import ceui.pixiv.ui.settings.downloadpath.formatStyledPath
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowShape
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.materialswitch.MaterialSwitch
import com.hjq.toast.Toaster
import kotlinx.coroutines.launch

/**
 * 「下载路径 / 文件名」现代化 V3 页面：
 * - **所见即所得 Hero 舞台**：顶部实时目录树预览（支持多类型快切与多图/单图/R18/AI 场景切换），直达存储管理与单类型编辑；
 * - **一键整理方案**：横滑精选拓扑卡片画廊 +「全部 11 套」分类 Bento 画廊 Sheet，点选即刻联动预览树；
 * - **按类型微调**：20/5 连通分段行，点击进入「可视化积木 + 语法高亮高级模板」双模编辑工作台；
 * - **多图页码与维护**：整合页码起始（0/1）与补零可视化对比、直达存储管理、批量重命名旧文件与二次确认重置。
 */
class DownloadPathSettingsFragment : Fragment(R.layout.fragment_download_path_settings) {

    private val viewModel: DownloadPathSettingsViewModel by viewModels()

    /** 「把已下载文件重命名成当前格式」流程（issue #567）。 */
    private val renameFlow by lazy(LazyThreadSafetyMode.NONE) { RenameDownloadedFilesFlow(this) }

    // Hero 舞台句柄
    private lateinit var pageScrollView: NestedScrollView
    private lateinit var heroPresetBadge: TextView
    private lateinit var heroStorageChip: TextView
    private val heroBucketButtons = LinkedHashMap<Bucket, TextView>()
    private lateinit var heroTreeView: PathTreePreviewView
    private lateinit var heroScenarioStrip: LinearLayout
    private lateinit var heroScenarioScroll: HorizontalScrollView
    private lateinit var heroEditBtn: TextView

    // 重命名提醒横幅
    private lateinit var renameBanner: LinearLayout

    // 精选方案横滑画廊
    private lateinit var presetRail: LinearLayout
    private lateinit var presetScroll: HorizontalScrollView
    private var lastPresetRailSignature: String? = null

    // 分类型自定义列表行句柄
    private data class BucketRowHandles(
        val storageTag: TextView,
        val pathPreview: TextView,
    )
    private val bucketRowHandles = LinkedHashMap<Bucket, BucketRowHandles>()

    // 页码规则句柄
    private lateinit var pageIndexGroup: LibraryFilterViews.ChoiceGroup
    private lateinit var padPageSwitch: MaterialSwitch
    private lateinit var padCompareOffBox: LinearLayout
    private lateinit var padCompareOnBox: LinearLayout
    private lateinit var padCompareOffLines: TextView
    private lateinit var padCompareOnLines: TextView
    private var isBindingNumbering = false

    // 底部维护区句柄
    private lateinit var storageSummaryView: TextView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val scroll = view.findViewById<NestedScrollView>(R.id.scroll_view)
        pageScrollView = scroll
        setupV3Toolbar(view, getString(R.string.download_path_title), scroll)

        val host = view.findViewById<FrameLayout>(R.id.content_host)
        val column = buildPageColumn(ctx)
        host.addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        // 宽屏与平板收到 720dp 内容列居中，保持舒服的阅读行宽。
        host.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = minOf(right - left, ctx.dp(MAX_CONTENT_WIDTH_DP))
            if (column.layoutParams.width != width) {
                column.layoutParams = FrameLayout.LayoutParams(width, -2, Gravity.CENTER_HORIZONTAL)
            }
        }

        registerSheetResultListeners()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::renderState)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 用户可能从「管理存储位置」或系统设置页返回，刷新最新存储卷配置。
        viewModel.reloadFromStore()
    }

    override fun onDestroyView() {
        heroBucketButtons.clear()
        bucketRowHandles.clear()
        lastPresetRailSignature = null
        super.onDestroyView()
    }

    private fun registerSheetResultListeners() {
        childFragmentManager.setFragmentResultListener(
            PresetGallerySheet.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val idName = bundle.getString(PresetGallerySheet.RESULT_PRESET_ID) ?: return@setFragmentResultListener
            val presetId = runCatching { ConfigPresets.Id.valueOf(idName) }.getOrNull() ?: return@setFragmentResultListener
            val renameChanged = viewModel.applyPreset(presetId)
            Toaster.show(getString(R.string.download_path_preset_applied))
            if (renameChanged) {
                // 从全部方案 Sheet 返回后滚回顶部，让用户立即可见 Hero 新文件树与重命名引导横幅。
                pageScrollView.smoothScrollTo(0, 0)
            }
        }

        childFragmentManager.setFragmentResultListener(
            BucketTemplateEditorSheet.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val bucketName = bundle.getString(BucketTemplateEditorSheet.RESULT_BUCKET) ?: return@setFragmentResultListener
            val template = bundle.getString(BucketTemplateEditorSheet.RESULT_TEMPLATE) ?: return@setFragmentResultListener
            val bucket = runCatching { Bucket.valueOf(bucketName) }.getOrNull() ?: return@setFragmentResultListener
            val renameChanged = viewModel.saveBucketTemplate(bucket, template)
            Toaster.show(getString(R.string.download_path_saved))
            if (renameChanged) {
                renameFlow.promptAfterTemplateChange()
            }
        }
    }

    // ─────────────────────────── 页面骨架搭建 ───────────────────────────

    private fun buildPageColumn(ctx: Context): LinearLayout {
        val v3 = V3Palette.from(ctx)
        val parts = LibraryFilterViews(ctx)

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(14), 0, ctx.dp(32))

            // 1. Hero 实时文件树舞台
            addView(buildHeroStage(ctx, v3), insetMatchWidth(ctx))

            // 2. 条件出现：已修改命名规则时的批量重命名引导横幅
            renameBanner = buildRenameBanner(ctx, v3)
            addView(renameBanner, insetMatchWidth(ctx, top = 14))

            // 3. 一键整理方案横滑画廊
            addView(buildPresetsHeader(ctx, v3), insetMatchWidth(ctx, top = 26))
            presetScroll = buildPresetRail(ctx)
            addView(presetScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })

            // 4. 按类型自定义（常用内容 + 其他产物两组连通分段行）
            addView(
                buildSectionTitleWithSubtitle(
                    ctx,
                    getString(R.string.dp_section_buckets_title),
                    getString(R.string.dp_section_buckets_subtitle),
                ),
                insetMatchWidth(ctx, top = 26),
            )
            addView(
                buildBucketGroup(ctx, v3, DownloadPathCatalog.PRIMARY_BUCKETS),
                insetMatchWidth(ctx, top = 12),
            )
            addView(
                ctx.label(getString(R.string.dp_section_other_buckets), 12.5f, 600, ctx.color(R.color.v3_text_2)),
                insetMatchWidth(ctx, top = 16),
            )
            addView(
                buildBucketGroup(ctx, v3, DownloadPathCatalog.SECONDARY_BUCKETS),
                insetMatchWidth(ctx, top = 8),
            )

            // 5. 多图页码规则（起始页码 + 自动补零可视对比）
            addView(
                buildSectionTitleWithSubtitle(
                    ctx,
                    getString(R.string.dp_section_numbering_title),
                    getString(R.string.dp_section_numbering_subtitle),
                ),
                insetMatchWidth(ctx, top = 28),
            )
            addView(buildNumberingSection(ctx, v3, parts), insetMatchWidth(ctx, top = 12))

            // 6. 存储与维护工具
            addView(
                ctx.label(getString(R.string.dp_section_tools_title), 18f, 700, ctx.color(R.color.v3_text_1)).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
                insetMatchWidth(ctx, top = 28),
            )
            addView(buildToolsGroup(ctx, v3), insetMatchWidth(ctx, top = 12))
        }
    }

    // ── 1. Hero 实时文件树舞台 ──

    private fun buildHeroStage(ctx: Context, v3: V3Palette): LinearLayout {
        val heroBg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                ColorUtils.compositeColors(v3.alpha15, v3.cardFill),
                v3.cardFill,
            ),
        ).apply {
            cornerRadius = ctx.dpF(30f)
            setStroke(ctx.hairlinePx(), v3.cardHairline)
        }

        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = heroBg
            setPadding(ctx.dp(18), ctx.dp(18), ctx.dp(18), ctx.dp(14))
        }

        // 顶行：当前方案徽标 + 可直达存储管理的卷胶囊（使用 Flexbox 防止大字体互相挤压）
        val topMeta = FlexboxLayout(ctx).apply {
            flexWrap = FlexWrap.WRAP
            alignItems = com.google.android.flexbox.AlignItems.CENTER
        }
        heroPresetBadge = ctx.label("", 12.5f, 700, v3.textAccent).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = shape(ctx.dpF(999f), v3.alpha20, v3.alpha30, ctx.hairlinePx())
            setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
        }
        heroStorageChip = ctx.label("", 12f, 600, ctx.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = ctx.dp(48)
            val pill = shape(
                ctx.dpF(999f),
                ColorUtils.compositeColors(ctx.color(R.color.v3_surface_2), v3.cardFill),
                v3.cardHairline,
                ctx.hairlinePx(),
            )
            val insetY = ctx.dp(8)
            background = InsetDrawable(
                ctx.ripple(pill, shape(ctx.dpF(999f), Color.WHITE)),
                0,
                insetY,
                0,
                insetY,
            )
            setPadding(ctx.dp(12), ctx.dp(5) + insetY, ctx.dp(12), ctx.dp(5) + insetY)
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                WitHaptics.selection(it)
                openManageStorage()
            }
        }
        topMeta.addView(
            heroPresetBadge,
            FlexboxLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(8) },
        )
        topMeta.addView(heroStorageChip, FlexboxLayout.LayoutParams(-2, -2))
        hero.addView(topMeta, LinearLayout.LayoutParams(-1, -2))

        // 标题与一句话定位
        hero.addView(
            ctx.label(getString(R.string.dp_hero_title), 20f, 700, ctx.color(R.color.v3_text_1)).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) },
        )
        hero.addView(
            ctx.label(getString(R.string.dp_hero_subtitle), 13f, 400, ctx.color(R.color.v3_text_2)).apply {
                lineHeightRatio(1.45f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
        )

        // 作品类型快切胶囊条
        val bucketStrip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        heroBucketButtons.clear()
        DownloadPathCatalog.PRIMARY_BUCKETS.forEachIndexed { idx, bucket ->
            val btn = ctx.label(getString(DownloadPathCatalog.bucketShortLabelRes(bucket)), 13f, 500, ctx.color(R.color.v3_text_2)).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                minHeight = ctx.dp(48)
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    WitHaptics.selection(it)
                    viewModel.selectHeroBucket(bucket)
                }
            }
            heroBucketButtons[bucket] = btn
            bucketStrip.addView(
                btn,
                LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = ctx.dp(8) },
            )
        }
        hero.addView(
            HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(bucketStrip)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) },
        )

        // 核心文件树预览槽（长按一键复制完整渲染路径，保留旧版预览可复制能力）
        heroTreeView = PathTreePreviewView(ctx)
        val treeContainerBg = ColorUtils.compositeColors(ctx.color(R.color.v3_surface_2), v3.cardFill)
        val treeContainer = FrameLayout(ctx).apply {
            background = shape(ctx.dpF(18f), treeContainerBg, v3.cardHairline, ctx.hairlinePx())
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
            isLongClickable = true
            setOnLongClickListener {
                it.isHapticFeedbackEnabled = WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTROLS)
                copyHeroPreviewPath(heroTreeView)
                true
            }
            addView(heroTreeView, FrameLayout.LayoutParams(-1, -2))
        }
        hero.addView(treeContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) })

        // 预览底栏：左侧场景快切胶囊 + 右侧「编辑此规则 ›」直达入口
        val bottomRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroScenarioStrip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        heroScenarioScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(heroScenarioStrip)
        }
        heroEditBtn = ctx.label(getString(R.string.dp_hero_edit_this), 13f, 600, v3.textAccent).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(12), 0, ctx.dp(4), 0)
            background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                WitHaptics.selection(it)
                openBucketEditor(viewModel.state.value.heroBucket)
            }
        }
        bottomRow.addView(heroScenarioScroll, LinearLayout.LayoutParams(0, -2, 1f))
        bottomRow.addView(heroEditBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(6) })
        hero.addView(bottomRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6) })

        return hero
    }

    // ── 2. 批量重命名提醒横幅 ──

    private fun buildRenameBanner(ctx: Context, v3: V3Palette): LinearLayout {
        val fill = ColorUtils.compositeColors(v3.alpha15, v3.cardFill)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(ctx.dpF(22f), fill, v3.alpha30, ctx.hairlinePx())
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
            isVisible = false

            val top = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    ctx.iconTile(R.drawable.ic_v3_restart, size = 38),
                    LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38)),
                )
                addView(
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(ctx.label(getString(R.string.dp_rename_banner_title), 14.5f, 700, ctx.color(R.color.v3_text_1)))
                        addView(
                            ctx.label(getString(R.string.dp_rename_banner_body), 12.5f, 400, ctx.color(R.color.v3_text_2))
                                .apply { lineHeightRatio(1.4f) },
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
                        )
                    },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(12) },
                )
            }
            addView(top, LinearLayout.LayoutParams(-1, -2))

            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    ctx.pillButton(getString(R.string.rename_dl_go), primary = true) {
                        WitHaptics.selection(this)
                        viewModel.dismissRenameBanner()
                        renameFlow.start()
                    },
                )
                addView(
                    ctx.label(getString(R.string.rename_dl_later), 13.5f, 600, ctx.color(R.color.v3_text_2)).apply {
                        gravity = Gravity.CENTER
                        minHeight = ctx.dp(48)
                        setPadding(ctx.dp(16), 0, ctx.dp(16), 0)
                        background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
                        isClickable = true
                        isFocusable = true
                        pressScale()
                        setOnClickListener {
                            WitHaptics.tick(it)
                            viewModel.dismissRenameBanner()
                        }
                    },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) },
                )
            }
            addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })
        }
    }

    // ── 3. 一键整理方案横滑画廊 ──

    private fun buildPresetsHeader(ctx: Context, v3: V3Palette): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ctx.label(getString(R.string.dp_section_presets_title), 18f, 700, ctx.color(R.color.v3_text_1)).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            addView(
                ctx.label(
                    getString(R.string.dp_presets_view_all, DownloadPathCatalog.PRESETS.size),
                    13.5f,
                    600,
                    v3.textAccent,
                ).apply {
                    gravity = Gravity.CENTER
                    minHeight = ctx.dp(48)
                    setPadding(ctx.dp(12), 0, ctx.dp(4), 0)
                    background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
                    isClickable = true
                    isFocusable = true
                    pressScale()
                    setOnClickListener {
                        WitHaptics.selection(it)
                        PresetGallerySheet.show(childFragmentManager, viewModel.state.value.activePresetId)
                    }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }

    private fun buildPresetRail(ctx: Context): HorizontalScrollView {
        presetRail = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            setPadding(ctx.dp(16), ctx.dp(2), ctx.dp(16), ctx.dp(4))
        }
        return HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            addView(presetRail)
        }
    }

    private fun renderPresetRail(ctx: Context, v3: V3Palette, activeId: ConfigPresets.Id?, numbering: PageNumbering) {
        val sig = "$activeId|${numbering.indexFrom1}|${numbering.padded}"
        if (lastPresetRailSignature == sig) return
        lastPresetRailSignature = sig

        val featured = DownloadPathCatalog.featuredPresets(activeId)
        val cardWidthPx = ctx.dp(if (resources.configuration.fontScale >= 1.2f) 256 else 224)
        val previewBoxBg = ColorUtils.compositeColors(ctx.color(R.color.v3_surface_2), v3.cardFill)

        presetRail.removeAllViews()
        featured.forEachIndexed { idx, meta ->
            val selected = meta.id == activeId
            val cardBg = if (selected) {
                val fill = ColorUtils.compositeColors(v3.alpha15, v3.cardFill)
                shape(ctx.dpF(22f), fill, v3.textAccent, ctx.dpF(1.5f).toInt().coerceAtLeast(1))
            } else {
                ctx.card(22)
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    PresetTopologyIconView(ctx, meta.topology).apply { setSelectedStyle(selected) },
                    LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)),
                )
                addView(View(ctx), LinearLayout.LayoutParams(0, 0, 1f))
                if (selected) {
                    val badge = FrameLayout(ctx).apply {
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
                    addView(badge, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)))
                }
            }

            val sampleText = previewForPreset(ctx, v3, meta, numbering)
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ctx.ripple(cardBg, shape(ctx.dpF(22f), Color.WHITE))
                setPadding(ctx.dp(15), ctx.dp(14), ctx.dp(15), ctx.dp(14))
                isClickable = true
                isFocusable = true
                isSelected = selected
                contentDescription = "${getString(meta.titleRes)}, ${getString(meta.descRes)}"
                pressScale(0.97f)

                addView(topRow, LinearLayout.LayoutParams(-1, -2))
                addView(
                    ctx.label(getString(meta.titleRes), 15f, 600, ctx.color(R.color.v3_text_1)).apply {
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(11) },
                )
                addView(
                    ctx.label(getString(meta.descRes), 12f, 400, ctx.color(R.color.v3_text_2)).apply {
                        lineHeightRatio(1.4f)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
                )
                addView(
                    ctx.label(sampleText, 11.5f, 500, ctx.color(R.color.v3_text_2)).apply {
                        fontFeatureSettings = "tnum"
                        lineHeightRatio(1.35f)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        background = shape(ctx.dpF(11f), previewBoxBg)
                        setPadding(ctx.dp(10), ctx.dp(7), ctx.dp(10), ctx.dp(7))
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) },
                )

                setOnClickListener {
                    if (meta.id != viewModel.state.value.activePresetId) {
                        WitHaptics.selection(it)
                        viewModel.applyPreset(meta.id)
                        Toaster.show(getString(R.string.download_path_preset_applied))
                    } else {
                        WitHaptics.tick(it)
                    }
                }
            }

            presetRail.addView(
                card,
                LinearLayout.LayoutParams(cardWidthPx, -1).apply {
                    if (idx > 0) marginStart = ctx.dp(12)
                },
            )
        }
    }

    private fun previewForPreset(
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
            is TemplateSamples.Preview.Failure -> "⚠"
        }
    }

    // ── 4. 按文件类型微调（20/5 连通分段行） ──

    private fun buildBucketGroup(
        ctx: Context,
        v3: V3Palette,
        buckets: List<Bucket>,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        buckets.forEachIndexed { idx, bucket ->
            val shapeDrawable = ctx.rowShape(idx, buckets.size)
            val mask = ctx.rowShape(idx, buckets.size, Color.WHITE)

            val storageTag = ctx.label("", 11f, 600, v3.textAccent).apply {
                background = shape(ctx.dpF(999f), v3.alpha15)
                setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(8), ctx.dp(2))
            }
            val pathPreview = ctx.label("", 12.5f, 500, ctx.color(R.color.v3_text_2)).apply {
                fontFeatureSettings = "tnum"
                lineHeightRatio(1.4f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            bucketRowHandles[bucket] = BucketRowHandles(storageTag, pathPreview)

            val titleRow = FlexboxLayout(ctx).apply {
                flexWrap = FlexWrap.WRAP
                alignItems = com.google.android.flexbox.AlignItems.CENTER
                addView(
                    ctx.label(getString(DownloadPathCatalog.bucketTitleRes(bucket)), 15f, 600, ctx.color(R.color.v3_text_1)),
                    FlexboxLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(8) },
                )
                addView(storageTag, FlexboxLayout.LayoutParams(-2, -2))
            }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(68)
                background = ctx.ripple(shapeDrawable, mask)
                setPadding(ctx.dp(16), ctx.dp(13), ctx.dp(14), ctx.dp(13))
                isClickable = true
                isFocusable = true
                pressScale(0.985f)

                addView(
                    ctx.iconTile(bucketIconRes(bucket), size = 40),
                    LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)),
                )
                addView(
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(titleRow, LinearLayout.LayoutParams(-1, -2))
                        addView(pathPreview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) })
                    },
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        marginStart = ctx.dp(12)
                        marginEnd = ctx.dp(8)
                    },
                )
                addView(
                    ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_v3_chevron_24)
                        imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)),
                )
                setOnClickListener {
                    WitHaptics.selection(it)
                    openBucketEditor(bucket)
                }
            }
            addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply { if (idx > 0) topMargin = ctx.dp(2) },
            )
        }
    }

    // ── 5. 多图页码规则 ──

    private fun buildNumberingSection(
        ctx: Context,
        v3: V3Palette,
        parts: LibraryFilterViews,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL

        // 5a. 起始页码（直接铺在 v3_bg 底上的连通按钮组）
        addView(ctx.label(getString(R.string.setting_page_index), 14f, 600, ctx.color(R.color.v3_text_1)))
        pageIndexGroup = parts.connectedGroup(
            listOf(
                getString(R.string.dp_page_index_from_1_short),
                getString(R.string.dp_page_index_from_0_short),
            ),
        ) { idx ->
            if (!isBindingNumbering) {
                val target = idx == 0
                if (viewModel.state.value.config.pageIndexFrom1 != target) {
                    viewModel.setPageIndexFrom1(target)
                    viewModel.dismissRenameBanner()
                    renameFlow.promptAfterRuleChange()
                }
            }
        }
        addView(pageIndexGroup.view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })

        // 5b. 自动补零卡片（开关 + 双列可视化排序对比）
        val padCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), ctx.dp(16))
        }
        val (swRow, sw) = parts.switchRow(getString(R.string.download_path_pad_page_switch_label)) { target ->
            if (!isBindingNumbering && viewModel.state.value.config.padPageNumber != target) {
                viewModel.setPadPageNumber(target)
                viewModel.dismissRenameBanner()
                Toaster.show(
                    getString(
                        if (target) {
                            R.string.download_path_pad_page_toast_on
                        } else {
                            R.string.download_path_pad_page_toast_off
                        },
                    ),
                )
                renameFlow.promptAfterRuleChange()
            }
        }
        padPageSwitch = sw
        padCard.addView(swRow, LinearLayout.LayoutParams(-1, -2))

        padCard.addView(
            ctx.label(getString(R.string.dp_pad_page_short_desc), 12.5f, 400, ctx.color(R.color.v3_text_2)).apply {
                lineHeightRatio(1.45f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
        )

        val stackVertically = resources.configuration.screenWidthDp < 360 ||
            resources.configuration.fontScale >= 1.25f
        val compareContainer = LinearLayout(ctx).apply {
            orientation = if (stackVertically) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }

        val (offBox, offLines) = buildPadCompareCard(
            ctx = ctx,
            badgeText = getString(R.string.dp_pad_compare_off_badge),
            badgeColor = ctx.color(R.color.v3_text_2),
        )
        val (onBox, onLines) = buildPadCompareCard(
            ctx = ctx,
            badgeText = getString(R.string.dp_pad_compare_on_badge),
            badgeColor = ctx.color(R.color.v3_green),
        )
        padCompareOffBox = offBox
        padCompareOffLines = offLines
        padCompareOnBox = onBox
        padCompareOnLines = onLines

        if (stackVertically) {
            compareContainer.addView(offBox, LinearLayout.LayoutParams(-1, -2))
            compareContainer.addView(onBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
        } else {
            compareContainer.addView(offBox, LinearLayout.LayoutParams(0, -1, 1f))
            compareContainer.addView(onBox, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = ctx.dp(8) })
        }
        padCard.addView(compareContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

        padCard.addView(
            ctx.label(getString(R.string.download_path_pad_page_hint), 12f, 400, ctx.color(R.color.v3_text_2)).apply {
                lineHeightRatio(1.45f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) },
        )

        addView(padCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(14) })
    }

    private fun buildPadCompareCard(
        ctx: Context,
        badgeText: String,
        badgeColor: Int,
    ): Pair<LinearLayout, TextView> {
        val linesView = ctx.label("", 12f, 500, ctx.color(R.color.v3_text_1)).apply {
            typeface = Typeface.MONOSPACE
            lineHeightRatio(1.4f)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            addView(ctx.label(badgeText, 11.5f, 700, badgeColor))
            addView(linesView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6) })
        }
        return box to linesView
    }

    // ── 6. 存储与维护工具（3 条连通分段行） ──

    private fun buildToolsGroup(ctx: Context, v3: V3Palette): LinearLayout {
        val danger = ctx.color(R.color.v3_danger)
        val storageRow = buildToolRow(
            ctx = ctx,
            index = 0,
            total = 3,
            iconRes = R.drawable.ic_local_folder,
            iconTint = v3.textAccent,
            iconFill = v3.alpha15,
            title = getString(R.string.setting_storage_choice),
            titleColor = ctx.color(R.color.v3_text_1),
            subtitle = "",
            showChevron = true,
        ) {
            openManageStorage()
        }
        storageSummaryView = storageRow.second

        val renameRow = buildToolRow(
            ctx = ctx,
            index = 1,
            total = 3,
            iconRes = R.drawable.ic_v3_restart,
            iconTint = v3.textAccent,
            iconFill = v3.alpha15,
            title = getString(R.string.rename_dl_title),
            titleColor = ctx.color(R.color.v3_text_1),
            subtitle = getString(R.string.dp_tool_rename_subtitle),
            showChevron = true,
        ) {
            viewModel.dismissRenameBanner()
            renameFlow.start()
        }

        val resetRow = buildToolRow(
            ctx = ctx,
            index = 2,
            total = 3,
            iconRes = R.drawable.ic_delete_black_24dp,
            iconTint = danger,
            iconFill = ColorUtils.setAlphaComponent(danger, 0x1E),
            title = getString(R.string.download_path_btn_reset_all),
            titleColor = danger,
            subtitle = getString(R.string.dp_tool_reset_subtitle),
            showChevron = false,
        ) {
            confirmResetAll()
        }

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(storageRow.first, LinearLayout.LayoutParams(-1, -2))
            addView(renameRow.first, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })
            addView(resetRow.first, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })
        }
    }

    private fun buildToolRow(
        ctx: Context,
        index: Int,
        total: Int,
        @DrawableRes iconRes: Int,
        iconTint: Int,
        iconFill: Int,
        title: String,
        titleColor: Int,
        subtitle: String,
        showChevron: Boolean,
        onClick: () -> Unit,
    ): Pair<LinearLayout, TextView> {
        val subView = ctx.label(subtitle, 12.5f, 400, ctx.color(R.color.v3_text_2)).apply {
            lineHeightRatio(1.4f)
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(66)
            background = ctx.ripple(ctx.rowShape(index, total), ctx.rowShape(index, total, Color.WHITE))
            setPadding(ctx.dp(16), ctx.dp(13), ctx.dp(14), ctx.dp(13))
            isClickable = true
            isFocusable = true
            pressScale(0.985f)

            addView(
                ctx.iconTile(iconRes, size = 40, tint = iconTint, fill = iconFill),
                LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)),
            )
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ctx.label(title, 15f, 600, titleColor))
                    addView(subView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) })
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = ctx.dp(12)
                    marginEnd = ctx.dp(8)
                },
            )
            if (showChevron) {
                addView(
                    ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_v3_chevron_24)
                        imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)),
                )
            }
            setOnClickListener {
                WitHaptics.selection(it)
                onClick()
            }
        }
        return row to subView
    }

    // ─────────────────────────── 响应式状态渲染 ───────────────────────────

    private fun renderState(state: DownloadPathUiState) {
        val ctx = context ?: return
        val v3 = V3Palette.from(ctx)
        val config = state.config
        val numbering = config.pageNumbering

        // 1. Hero 舞台
        renderHero(ctx, v3, state)

        // 2. 重命名提醒横幅
        renameBanner.isVisible = state.showRenameBanner

        // 3. 精选方案画廊
        renderPresetRail(ctx, v3, state.activePresetId, numbering)

        // 4. 分类型概览行
        DownloadPathCatalog.USER_BUCKETS.forEach { bucket ->
            val handles = bucketRowHandles[bucket] ?: return@forEach
            val resolved = config.resolve(bucket)
            handles.storageTag.text = storageShortLabel(resolved.storage)
            handles.pathPreview.text = when (
                val r = TemplateSamples.preview(resolved.template, bucket, TemplateSamples.PreviewScenario.DEFAULT, numbering)
            ) {
                is TemplateSamples.Preview.Ok -> ctx.formatStyledPath(r.cleaned, v3)
                is TemplateSamples.Preview.Failure -> "⚠ ${r.message}"
            }
        }

        // 5. 多图页码规则与实时补零对比
        isBindingNumbering = true
        try {
            pageIndexGroup.select(if (config.pageIndexFrom1) 0 else 1)
            padPageSwitch.isChecked = config.padPageNumber
        } finally {
            isBindingNumbering = false
        }
        renderPadComparison(ctx, v3, config)

        // 6. 存储位置概况
        val imgLabel = storageShortLabel(config.resolve(Bucket.Illust).storage)
        val docLabel = storageShortLabel(config.resolve(Bucket.Novel).storage)
        storageSummaryView.text = getString(R.string.dp_tool_storage_summary, imgLabel, docLabel)
    }

    private fun renderHero(ctx: Context, v3: V3Palette, state: DownloadPathUiState) {
        val config = state.config
        val presetName = state.activePresetId?.let { getString(DownloadPathCatalog.presetMeta(it).titleRes) }
            ?: getString(R.string.dp_preset_custom_badge)
        heroPresetBadge.text = "✦ $presetName"

        val resolved = config.resolve(state.heroBucket)
        heroStorageChip.text = "${storageShortLabel(resolved.storage)} ›"

        // 更新桶切换胶囊态
        val insetY = ctx.dp(7)
        heroBucketButtons.forEach { (bucket, btn) ->
            val selected = bucket == state.heroBucket
            val bg = if (selected) {
                shape(ctx.dpF(999f), v3.alpha20, v3.alpha30, ctx.hairlinePx())
            } else {
                shape(ctx.dpF(999f), v3.alpha08, v3.alpha15, ctx.hairlinePx())
            }
            btn.isSelected = selected
            btn.typeface = ctx.v3Font(if (selected) 600 else 500)
            btn.setTextColor(if (selected) v3.textAccent else ctx.color(R.color.v3_text_2))
            btn.background = InsetDrawable(
                ctx.ripple(bg, shape(ctx.dpF(999f), Color.WHITE)),
                0,
                insetY,
                0,
                insetY,
            )
            btn.setPadding(ctx.dp(14), ctx.dp(6) + insetY, ctx.dp(14), ctx.dp(6) + insetY)
        }

        // 更新文件树内容
        val pages = TemplateSamples.previewPages(
            templateSource = resolved.template,
            bucket = state.heroBucket,
            scenario = state.heroScenario,
            numbering = config.pageNumbering,
            maxPages = 2,
        )
        when (pages) {
            is TemplateSamples.PagesPreview.Ok -> heroTreeView.renderPaths(
                storageLabel = storageTreeRootLabel(resolved.storage),
                pages = pages.pages,
                totalPages = pages.totalPages,
                morePagesText = if (pages.totalPages > pages.pages.size) {
                    getString(R.string.dp_tree_more_pages, pages.totalPages)
                } else {
                    null
                },
                compact = false,
            )
            is TemplateSamples.PagesPreview.Failure -> heroTreeView.renderError(pages.message)
        }

        // 更新场景切换微胶囊
        val scenarios = TemplateSamples.scenariosFor(state.heroBucket)
        heroScenarioStrip.removeAllViews()
        heroScenarioScroll.isVisible = scenarios.size > 1
        if (scenarios.size > 1) {
            val sInset = ctx.dp(9)
            scenarios.forEachIndexed { idx, scenario ->
                val selected = scenario == state.heroScenario
                val bg = if (selected) {
                    shape(ctx.dpF(999f), v3.alpha20, v3.alpha30, ctx.hairlinePx())
                } else {
                    shape(ctx.dpF(999f), v3.alpha08, v3.alpha15, ctx.hairlinePx())
                }
                val chip = ctx.label(
                    scenarioLabel(state.heroBucket, scenario),
                    11.5f,
                    if (selected) 600 else 500,
                    if (selected) v3.textAccent else ctx.color(R.color.v3_text_2),
                ).apply {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    minHeight = ctx.dp(48)
                    background = InsetDrawable(
                        ctx.ripple(bg, shape(ctx.dpF(999f), Color.WHITE)),
                        0,
                        sInset,
                        0,
                        sInset,
                    )
                    setPadding(ctx.dp(11), ctx.dp(4) + sInset, ctx.dp(11), ctx.dp(4) + sInset)
                    isClickable = true
                    isFocusable = true
                    isSelected = selected
                    pressScale()
                    setOnClickListener {
                        if (state.heroScenario != scenario) {
                            WitHaptics.selection(it)
                            viewModel.selectHeroScenario(scenario)
                        }
                    }
                }
                heroScenarioStrip.addView(
                    chip,
                    LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = ctx.dp(6) },
                )
            }
        }
    }

    private fun renderPadComparison(ctx: Context, v3: V3Palette, config: DownloadConfig) {
        val first = if (config.pageIndexFrom1) 1 else 0
        val second = 2
        val tenth = 10
        padCompareOffLines.text = "p$first.jpg\np$tenth.jpg  ←\np$second.jpg"
        padCompareOnLines.text = "p${first.toString().padStart(2, '0')}.jpg\n" +
            "p${second.toString().padStart(2, '0')}.jpg\n" +
            "p${tenth.toString().padStart(2, '0')}.jpg"

        val baseSurface = ColorUtils.compositeColors(ctx.color(R.color.v3_surface_2), v3.cardFill)
        val green = ctx.color(R.color.v3_green)
        val activeOffBg = shape(ctx.dpF(14f), baseSurface, v3.textAccent, ctx.hairlinePx())
        val idleBg = shape(ctx.dpF(14f), baseSurface)
        val activeOnBg = shape(
            ctx.dpF(14f),
            ColorUtils.compositeColors(ColorUtils.setAlphaComponent(green, 0x1A), v3.cardFill),
            ColorUtils.setAlphaComponent(green, 0x77),
            ctx.dpF(1.25f).toInt().coerceAtLeast(1),
        )

        if (config.padPageNumber) {
            padCompareOffBox.background = idleBg
            padCompareOffBox.alpha = 0.58f
            padCompareOnBox.background = activeOnBg
            padCompareOnBox.alpha = 1f
        } else {
            padCompareOffBox.background = activeOffBg
            padCompareOffBox.alpha = 1f
            padCompareOnBox.background = idleBg
            padCompareOnBox.alpha = 0.62f
        }
    }

    // ─────────────────────────── 交互动作 ───────────────────────────

    private fun openBucketEditor(bucket: Bucket) {
        val cfg = viewModel.state.value.config
        val resolved = cfg.resolve(bucket)
        BucketTemplateEditorSheet.show(
            fm = childFragmentManager,
            bucket = bucket,
            currentTemplate = resolved.template,
            storageLabel = storageShortLabel(resolved.storage),
            policyLabel = policyLabel(resolved.overwrite),
        )
    }

    private fun copyHeroPreviewPath(anchor: View) {
        val path = heroTreeView.copyablePath() ?: return
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("download_path_preview", path))
        WitHaptics.confirm(anchor)
        Toaster.show(getString(R.string.dp_preview_copied))
    }

    private fun openManageStorage() {
        val intent = Intent(requireContext(), TemplateActivity::class.java).apply {
            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANAGE_STORAGE_SETTINGS.key)
        }
        startActivity(intent)
    }

    private fun confirmResetAll() {
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.dp_reset_confirm_title)
            .setMessage(R.string.dp_reset_confirm_message)
            .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, R.string.download_path_btn_reset_all, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                val renameChanged = viewModel.resetAllTemplates()
                Toaster.show(getString(R.string.download_path_reset_done))
                if (renameChanged) {
                    renameFlow.promptAfterTemplateChange()
                }
            }
            .show()
    }

    // ─────────────────────────── 辅助方法 ───────────────────────────

    private fun buildSectionTitleWithSubtitle(ctx: Context, title: String, subtitle: String): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                ctx.label(title, 18f, 700, ctx.color(R.color.v3_text_1)).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
            )
            addView(
                ctx.label(subtitle, 12.5f, 400, ctx.color(R.color.v3_text_2)).apply {
                    lineHeightRatio(1.4f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) },
            )
        }

    private fun insetMatchWidth(ctx: Context, top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply {
            val edge = ctx.dp(16)
            marginStart = edge
            marginEnd = edge
            topMargin = ctx.dp(top)
        }

    private fun scenarioLabel(bucket: Bucket, scenario: TemplateSamples.PreviewScenario): String = when (scenario) {
        TemplateSamples.PreviewScenario.DEFAULT -> when (bucket) {
            Bucket.Novel -> getString(R.string.dp_scenario_novel_series)
            else -> getString(R.string.dp_scenario_multi_r18)
        }
        TemplateSamples.PreviewScenario.ILLUST_SINGLE_SFW -> getString(R.string.dp_scenario_single_sfw)
        TemplateSamples.PreviewScenario.ILLUST_MULTI_AI -> getString(R.string.dp_scenario_multi_ai)
        TemplateSamples.PreviewScenario.NOVEL_STANDALONE -> getString(R.string.dp_scenario_novel_standalone)
    }

    private fun storageShortLabel(choice: StorageChoice): String = when (choice) {
        is StorageChoice.MediaStore -> when (choice.collection) {
            StorageChoice.MediaStore.Collection.Images -> getString(R.string.dp_storage_short_pictures)
            StorageChoice.MediaStore.Collection.Downloads -> getString(R.string.dp_storage_short_downloads)
        }
        is StorageChoice.Saf -> getString(R.string.dp_storage_short_saf)
        StorageChoice.AppCache -> getString(R.string.download_path_storage_app_cache)
    }

    private fun storageTreeRootLabel(choice: StorageChoice): String = when (choice) {
        is StorageChoice.MediaStore -> when (choice.collection) {
            StorageChoice.MediaStore.Collection.Images -> getString(R.string.setting_storage_pictures)
            StorageChoice.MediaStore.Collection.Downloads -> getString(R.string.setting_storage_downloads)
        }
        is StorageChoice.Saf -> getString(R.string.setting_storage_saf)
        StorageChoice.AppCache -> getString(R.string.download_path_storage_app_cache)
    }

    private fun policyLabel(p: OverwritePolicy): String = when (p) {
        OverwritePolicy.Skip -> getString(R.string.download_path_policy_skip)
        OverwritePolicy.Replace -> getString(R.string.download_path_policy_replace)
        OverwritePolicy.Rename -> getString(R.string.download_path_policy_rename)
    }

    @DrawableRes
    private fun bucketIconRes(bucket: Bucket): Int = when (bucket) {
        Bucket.Illust -> R.drawable.ic_setcat_photo
        Bucket.Ugoira -> R.drawable.ic_baseline_play_arrow_24
        Bucket.Novel -> R.drawable.ic_baseline_menu_book_24
        Bucket.NovelSeries -> R.drawable.ic_baseline_list_24
        Bucket.Caption -> R.drawable.ic_baseline_comment_24
        Bucket.Backup -> R.drawable.ic_setcat_backup
        Bucket.Log -> R.drawable.ic_v3_info_outline_24
        Bucket.TempCache -> R.drawable.ic_v3_info_outline_24
    }

    companion object {
        private const val MAX_CONTENT_WIDTH_DP = 720
    }
}
