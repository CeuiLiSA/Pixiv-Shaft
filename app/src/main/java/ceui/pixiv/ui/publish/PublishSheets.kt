package ceui.pixiv.ui.publish

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Params
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.utils.loadZoomImage
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.Glide
import com.github.panpf.zoomimage.GlideZoomImageView

enum class PublishInfoTopic {
    GUIDELINES,
    WORK_TYPE,
    AGE_RATING,
    SEXUAL_CONTENT,
    AI_GENERATED,
    CITATION_WORK,
    USER_EVENT,
}

/**
 * 轻量 V3 说明面板（替代 Pixiv 原版打断创作流的黑底强制弹窗与跳转页）。
 */
class PublishInfoSheet : V3BottomSheetBase() {

    override val maxHeightFraction: Float = 0.80f

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val kit = PublishStudioKit(ctx)
        val topicName = arguments?.getString(ARG_TOPIC) ?: PublishInfoTopic.GUIDELINES.name
        val topic = runCatching { PublishInfoTopic.valueOf(topicName) }.getOrDefault(PublishInfoTopic.GUIDELINES)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_v3_sheet_top)
            setPadding(ctx.dp(20), ctx.dp(10), ctx.dp(20), ctx.dp(16))
        }

        val handle = View(ctx).apply { setBackgroundResource(R.drawable.bg_sheet_drag_handle) }
        root.addView(
            handle,
            LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = ctx.dp(16)
            },
        )

        val (iconRes, titleRes, bullets, linkUrl, linkLabelRes) = contentFor(topic)

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ctx.iconTile(
                icon = iconRes,
                size = 44,
                tint = kit.palette.textAccent,
                fill = ColorUtils.compositeColors(kit.palette.alpha15, kit.bgColor),
            ),
            LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)),
        )
        header.addView(
            ctx.label(getString(titleRes), 20f, 700, kit.text1),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(12) },
        )
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroll = NestedScrollView(ctx).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(16), 0, ctx.dp(8))
        }
        val card = kit.studioCard(16)
        bullets.forEachIndexed { idx, resId ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            val dot = View(ctx).apply {
                background = shape(999f, kit.palette.primary)
            }
            row.addView(
                dot,
                LinearLayout.LayoutParams(ctx.dp(6), ctx.dp(6)).apply {
                    topMargin = ctx.dp(8)
                    marginEnd = ctx.dp(10)
                },
            )
            row.addView(
                ctx.label(getString(resId), 14f, 400, kit.text1).apply { lineHeightRatio(1.55f) },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            card.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx > 0) topMargin = ctx.dp(12)
                },
            )
        }
        body.addView(card, LinearLayout.LayoutParams(-1, -2))

        if (topic == PublishInfoTopic.GUIDELINES) {
            val warnFill = ColorUtils.compositeColors(
                ColorUtils.setAlphaComponent(kit.danger, if (kit.palette.isDark) 0x2E else 0x1A),
                kit.bgColor,
            )
            val warnText = ctx.label(
                getString(R.string.publish_guidelines_penalty),
                13f,
                500,
                kit.contrastText(kit.danger, warnFill),
            ).apply {
                lineHeightRatio(1.5f)
                setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
                background = shape(ctx.dpF(16f), warnFill)
            }
            body.addView(warnText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })
        }

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        if (linkUrl != null && linkLabelRes != null) {
            val linkBtn = ctx.pillButton(getString(linkLabelRes), primary = false) {
                val intent = Intent(ctx, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.WEB_LINK.key)
                    putExtra(Params.URL, linkUrl)
                    putExtra(Params.TITLE, getString(linkLabelRes))
                }
                startActivity(intent)
                dismissAllowingStateLoss()
            }
            root.addView(linkBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })
        }

        val okBtn = ctx.pillButton(getString(R.string.publish_sheet_understood), primary = true) {
            dismissAllowingStateLoss()
        }
        root.addView(okBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })
        return root
    }

    private data class TopicSpec(
        val iconRes: Int,
        val titleRes: Int,
        val bullets: List<Int>,
        val linkUrl: String? = null,
        val linkLabelRes: Int? = null,
    )

    private fun contentFor(topic: PublishInfoTopic): TopicSpec = when (topic) {
        PublishInfoTopic.GUIDELINES -> TopicSpec(
            iconRes = R.drawable.ic_publish_shield_24,
            titleRes = R.string.publish_guidelines_title,
            bullets = listOf(
                R.string.publish_guidelines_rule_1,
                R.string.publish_guidelines_rule_2,
                R.string.publish_guidelines_rule_3,
            ),
            linkUrl = PublishLimits.PIXIV_GUIDELINES_URL,
            linkLabelRes = R.string.publish_guidelines_terms_link,
        )
        PublishInfoTopic.WORK_TYPE -> TopicSpec(
            iconRes = R.drawable.ic_publish_illust_24,
            titleRes = R.string.publish_info_work_type_title,
            bullets = listOf(
                R.string.publish_info_work_type_1,
                R.string.publish_info_work_type_2,
            ),
        )
        PublishInfoTopic.AGE_RATING -> TopicSpec(
            iconRes = R.drawable.ic_publish_shield_24,
            titleRes = R.string.publish_info_age_title,
            bullets = listOf(
                R.string.publish_info_age_all,
                R.string.publish_info_age_r18,
                R.string.publish_info_age_r18g,
            ),
        )
        PublishInfoTopic.SEXUAL_CONTENT -> TopicSpec(
            iconRes = R.drawable.ic_v3_info_outline_24,
            titleRes = R.string.publish_info_sexual_title,
            bullets = listOf(
                R.string.publish_info_sexual_1,
                R.string.publish_info_sexual_2,
            ),
        )
        PublishInfoTopic.AI_GENERATED -> TopicSpec(
            iconRes = R.drawable.baseline_auto_awesome_24,
            titleRes = R.string.publish_info_ai_title,
            bullets = listOf(
                R.string.publish_info_ai_1,
                R.string.publish_info_ai_2,
            ),
        )
        PublishInfoTopic.CITATION_WORK -> TopicSpec(
            iconRes = R.drawable.ic_collections_black_24dp,
            titleRes = R.string.publish_info_citation_title,
            bullets = listOf(
                R.string.publish_info_citation_1,
                R.string.publish_info_citation_2,
            ),
        )
        PublishInfoTopic.USER_EVENT -> TopicSpec(
            iconRes = R.drawable.ic_loyalty_black_24dp,
            titleRes = R.string.publish_info_event_title,
            bullets = listOf(
                R.string.publish_info_event_1,
                R.string.publish_info_event_2,
            ),
        )
    }

    companion object {
        private const val TAG = "PublishInfoSheet"
        private const val ARG_TOPIC = "topic"

        fun show(fm: FragmentManager, topic: PublishInfoTopic) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            PublishInfoSheet().apply {
                arguments = bundleOf(ARG_TOPIC to topic.name)
            }.show(fm, TAG)
        }
    }
}

/**
 * 全屏作品灯箱预览：支持双指缩放、左右滑翻页、查看分辨率与文件体积；
 * 编辑态支持设为封面/移除，详情预览进入的只读态隐藏编辑按钮。
 */
class PublishMediaLightboxDialog : DialogFragment() {

    private var activeSpring: SpringAnimation? = null
    private var lightboxProgress: Float = 1f
    private var isDismissing: Boolean = false
    private var backdropView: View? = null
    private var pagerView: ViewPager2? = null
    private var topChromeView: View? = null
    private var bottomChromeView: View? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val dialog = ComponentDialog(ctx, R.style.AppTheme)
        dialog.window?.apply {
            requestFeature(Window.FEATURE_NO_TITLE)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(0)
            @Suppress("DEPRECATION")
            statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            navigationBarColor = Color.TRANSPARENT
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        dialog.onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    dismissAnimated()
                }
            },
        )
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }

    override fun onDestroyView() {
        activeSpring?.cancel()
        activeSpring = null
        backdropView = null
        pagerView = null
        topChromeView = null
        bottomChromeView = null
        super.onDestroyView()
    }

    private fun applyLightboxFrame(p: Float) {
        val clamped = p.coerceIn(0f, 1f)
        lightboxProgress = clamped
        backdropView?.alpha = clamped
        val scale = PublishPreviewMotionMath.lerp(0.93f, 1f, clamped)
        pagerView?.apply {
            scaleX = scale
            scaleY = scale
            alpha = PublishPreviewMotionMath.smoothstep(PublishPreviewMotionMath.segment(clamped, 0f, 0.5f))
        }
        val chromeAlpha = PublishPreviewMotionMath.smoothstep(PublishPreviewMotionMath.segment(clamped, 0.25f, 0.90f))
        topChromeView?.alpha = chromeAlpha
        bottomChromeView?.alpha = chromeAlpha
    }

    private fun dismissAnimated(afterExit: (() -> Unit)? = null) {
        if (isDismissing) return
        isDismissing = true
        activeSpring?.cancel()
        activeSpring = null
        if (!motionEnabled() || backdropView == null) {
            if (isAdded) {
                afterExit?.invoke()
                dismissAllowingStateLoss()
            }
            return
        }
        val startP = lightboxProgress.coerceIn(0.01f, 1f)
        val spring = SpringAnimation(FloatValueHolder(startP * PublishPreviewMotionMath.SPRING_SCALE)).apply {
            spring = SpringForce(0f).apply {
                stiffness = PublishPreviewMotionMath.EXIT_STIFFNESS
                dampingRatio = PublishPreviewMotionMath.EXIT_DAMPING
            }
            minimumVisibleChange = PublishPreviewMotionMath.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                applyLightboxFrame((value / PublishPreviewMotionMath.SPRING_SCALE).coerceIn(0f, 1f))
            }
            addEndListener { _, canceled, _, _ ->
                if (activeSpring === this) activeSpring = null
                if (!canceled && isAdded) {
                    afterExit?.invoke()
                    dismissAllowingStateLoss()
                }
            }
        }
        activeSpring = spring
        spring.start()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val uris = arguments?.getStringArrayList(ARG_URIS).orEmpty()
        val metas = arguments?.getStringArrayList(ARG_METAS).orEmpty()
        val ids = arguments?.getStringArrayList(ARG_IDS).orEmpty()
        val readOnly = arguments?.getBoolean(ARG_READ_ONLY, false) ?: false
        val initialIndex = (arguments?.getInt(ARG_INDEX) ?: 0).coerceIn(0, (uris.size - 1).coerceAtLeast(0))

        val root = FrameLayout(ctx).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val backdrop = View(ctx).apply {
            setBackgroundColor(0xFF0A0A0F.toInt())
        }
        backdropView = backdrop
        root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))

        val pager = ViewPager2(ctx).apply {
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount(): Int = uris.size
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val img = GlideZoomImageView(parent.context).apply {
                        layoutParams = ViewGroup.LayoutParams(-1, -1)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    return object : RecyclerView.ViewHolder(img) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val img = holder.itemView as GlideZoomImageView
                    img.loadZoomImage(
                        model = Uri.parse(uris[position]),
                        requestManager = Glide.with(this@PublishMediaLightboxDialog),
                    )
                }
            }
            setCurrentItem(initialIndex, false)
        }
        pagerView = pager
        root.addView(pager, FrameLayout.LayoutParams(-1, -1))

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(12))
            setBackgroundColor(0x880A0A0F.toInt())
        }
        topChromeView = topBar
        val counterText = ctx.label("", 15f, 700, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
        }
        val closeBtn = FrameLayout(ctx).apply {
            minimumWidth = ctx.dp(48)
            minimumHeight = ctx.dp(48)
            contentDescription = getString(R.string.publish_lightbox_close)
            background = ctx.ripple(shape(999f, 0x33FFFFFF), shape(999f, Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissAnimated() }
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.CENTER),
            )
        }
        topBar.addView(counterText, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(closeBtn, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bottomBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB80A0A0F.toInt())
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(16))
        }
        bottomChromeView = bottomBar
        val metaText = ctx.label("", 12.5f, 500, 0xCCFFFFFF.toInt()).apply {
            fontFeatureSettings = "tnum"
        }
        bottomBar.addView(metaText, LinearLayout.LayoutParams(-1, -2))

        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isVisible = !readOnly
        }
        val setCoverBtn = ctx.label(getString(R.string.publish_stage_set_as_cover), 14f, 600, palette.onPrimary).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(44)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            background = shape(ctx.dpF(999f), palette.primary)
            isClickable = true
            isFocusable = true
            pressScale()
        }
        val removeBtn = ctx.label(getString(R.string.publish_lightbox_remove), 14f, 600, Color.WHITE).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(44)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            background = shape(ctx.dpF(999f), ColorUtils.setAlphaComponent(ctx.color(R.color.v3_danger), 0xCC))
            isClickable = true
            isFocusable = true
            pressScale()
        }
        actionRow.addView(setCoverBtn, LinearLayout.LayoutParams(-2, -2))
        actionRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        actionRow.addView(removeBtn, LinearLayout.LayoutParams(-2, -2))
        bottomBar.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })
        root.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        fun syncPage(pos: Int) {
            counterText.text = if (pos == 0) {
                getString(R.string.publish_lightbox_cover_header, pos + 1, uris.size)
            } else {
                "${pos + 1} / ${uris.size}"
            }
            metaText.text = metas.getOrNull(pos).orEmpty()
            if (!readOnly) {
                setCoverBtn.isVisible = pos > 0
                setCoverBtn.setOnClickListener {
                    WitHaptics.selection(it)
                    dismissAnimated {
                        if (isAdded) {
                            parentFragmentManager.setFragmentResult(
                                REQUEST_KEY,
                                bundleOf(RESULT_PROMOTE_INDEX to pos),
                            )
                        }
                    }
                }
                removeBtn.setOnClickListener {
                    val targetId = ids.getOrNull(pos) ?: return@setOnClickListener
                    WitHaptics.tick(it)
                    dismissAnimated {
                        if (isAdded) {
                            parentFragmentManager.setFragmentResult(
                                REQUEST_KEY,
                                bundleOf(RESULT_REMOVE_ID to targetId),
                            )
                        }
                    }
                }
            }
        }

        syncPage(initialIndex)
        pager.registerOnPageChangeCallback(
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) = syncPage(position)
            },
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.updatePadding(top = bars.top + ctx.dp(12))
            bottomBar.updatePadding(bottom = bars.bottom + ctx.dp(16))
            insets
        }

        if (savedInstanceState == null && motionEnabled()) {
            applyLightboxFrame(0f)
            root.doOnPreDraw {
                if (backdropView == null || isDismissing) return@doOnPreDraw
                val spring = SpringAnimation(FloatValueHolder(0f)).apply {
                    spring = SpringForce(PublishPreviewMotionMath.SPRING_SCALE).apply {
                        stiffness = PublishPreviewMotionMath.ENTER_STIFFNESS
                        dampingRatio = PublishPreviewMotionMath.ENTER_DAMPING
                    }
                    minimumVisibleChange = PublishPreviewMotionMath.SPRING_MIN_VISIBLE_CHANGE
                    addUpdateListener { _, value, _ ->
                        applyLightboxFrame((value / PublishPreviewMotionMath.SPRING_SCALE).coerceIn(0f, 1f))
                    }
                    addEndListener { _, canceled, _, _ ->
                        if (activeSpring === this) activeSpring = null
                        if (!canceled && !isDismissing) applyLightboxFrame(1f)
                    }
                }
                activeSpring = spring
                spring.start()
            }
        } else {
            applyLightboxFrame(1f)
        }
        return root
    }

    companion object {
        const val TAG = "PublishMediaLightboxDialog"
        const val REQUEST_KEY = "publish_lightbox_request"
        const val RESULT_PROMOTE_INDEX = "promote_index"
        const val RESULT_REMOVE_ID = "remove_id"
        private const val ARG_URIS = "uris"
        private const val ARG_METAS = "metas"
        private const val ARG_IDS = "ids"
        private const val ARG_INDEX = "index"
        private const val ARG_READ_ONLY = "read_only"

        fun show(fm: FragmentManager, items: List<PublishMediaItem>, index: Int, readOnly: Boolean = false) {
            if (fm.isStateSaved || items.isEmpty() || fm.findFragmentByTag(TAG) != null) return
            PublishMediaLightboxDialog().apply {
                arguments = bundleOf(
                    ARG_URIS to ArrayList(items.map { it.uriString }),
                    ARG_IDS to ArrayList(items.map { it.id }),
                    ARG_METAS to ArrayList(
                        items.map { item ->
                            val dims = if (item.width > 0 && item.height > 0) "${item.width} × ${item.height}" else "—"
                            "$dims · ${PublishFormatters.formatFileSize(item.sizeBytes)} · ${item.shortFormatLabel} · ${item.displayName}"
                        },
                    ),
                    ARG_INDEX to index,
                    ARG_READ_ONLY to readOnly,
                )
            }.show(fm, TAG)
        }
    }
}
