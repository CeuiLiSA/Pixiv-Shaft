package ceui.lisa.activities

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.core.JavaAsync
import ceui.lisa.databinding.FragmentUserV3InfoBinding
import ceui.lisa.databinding.ItemV3ProfileChipBinding
import ceui.lisa.helper.WebLinkHelper
import ceui.lisa.helper.formatWebLinks
import ceui.lisa.models.UserDetailResponse
import ceui.lisa.models.WorkspaceBean
import ceui.lisa.utils.Common
import ceui.lisa.utils.LocalRuleDb
import ceui.lisa.utils.PixivOperate
import ceui.lisa.viewmodel.UserViewModel
import ceui.pixiv.api.model.WebUserDetail
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.ui.translate.appTranslateTargetLang
import ceui.pixiv.ui.translate.currentTranslator
import ceui.pixiv.ui.translate.onceThinkingPhase
import ceui.pixiv.ui.translate.promptTranslateFailedIfPossible
import ceui.pixiv.utils.Event
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowSurface
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/** 作者简介折叠阈值，与 V3 详情页简介一致。 */
private const val BIO_COLLAPSED_LINES = 5
private const val INFO_MAX_COLUMN_DP = 720

/**
 * V3 用户主页「资料」Tab（方案 A 模块化 V3 卡片 + 20/5 连通社交外链行 + 720dp 平板限宽）。
 *
 * 共享宿主 UserActivityV3 的 UserViewModel，简介译文、屏蔽开关与首屏浮岛实时双向同步。
 */
class UserV3InfoFragment : Fragment(), UserV3TopInsetConsumer {

    private var bindingRef: FragmentUserV3InfoBinding? = null
    private val binding get() = bindingRef!!
    private val userViewModel: UserViewModel by activityViewModels()
    private lateinit var palette: V3Palette
    private var hostTopInsetPx = 0

    private var bioExpanded = false
    private var bioOriginal: CharSequence? = null
    private var bioTranslating = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        bindingRef = FragmentUserV3InfoBinding.inflate(inflater, container, false)
        if (hostTopInsetPx > 0) {
            binding.root.updatePadding(top = hostTopInsetPx)
        }
        return binding.root
    }

    override fun setUserTopInset(topInsetPx: Int) {
        val clamped = topInsetPx.coerceAtLeast(0)
        if (hostTopInsetPx == clamped && bindingRef?.root?.paddingTop == clamped) return
        hostTopInsetPx = clamped
        bindingRef?.root?.updatePadding(top = clamped)
    }

    private var muteToggleGeneration = 0

    private val muteSwitchListener: android.widget.CompoundButton.OnCheckedChangeListener =
        android.widget.CompoundButton.OnCheckedChangeListener { _, isChecked ->
            val user = userViewModel.user.value?.user ?: return@OnCheckedChangeListener
            val desired = isChecked
            val generation = ++muteToggleGeneration
            val viewModel = userViewModel
            JavaAsync.appScope.launch(DbCallTracker.pageContextElement(this@UserV3InfoFragment)) {
                val success = try {
                    LocalRuleDb.execute {
                        if (desired) PixivOperate.muteUser(user) else PixivOperate.unMuteUser(user)
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Timber.w(e, "user mute toggle failed")
                    false
                }
                if (generation != muteToggleGeneration) return@launch
                if (success) {
                    viewModel.isUserMuted.postValue(desired)
                    viewModel.refreshEvent.postValue(Event(100, 0L))
                } else {
                    val current = viewModel.isUserMuted.value == true
                    val switch = bindingRef?.muteSwitch ?: return@launch
                    if (switch.isChecked != current) {
                        switch.setOnCheckedChangeListener(null)
                        switch.isChecked = current
                        switch.setOnCheckedChangeListener(muteSwitchListener)
                    }
                }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        palette = V3Palette.from(ctx)
        applyV3CardSurfaces()

        binding.root.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val w = right - left
            if (w > 0 && w != (oldRight - oldLeft)) {
                val basePad = ctx.dp(16)
                val sidePad = maxOf(basePad, (w - ctx.dp(INFO_MAX_COLUMN_DP)) / 2 + basePad)
                if (binding.infoContentColumn.paddingStart != sidePad) {
                    binding.infoContentColumn.updatePadding(left = sidePad, right = sidePad)
                }
            }
        }

        userViewModel.user.observe(viewLifecycleOwner) { data ->
            if (data != null) bindUserDetail(data)
        }
        userViewModel.webUserDetail.observe(viewLifecycleOwner) { detail ->
            if (detail != null) bindWebUserDetail(detail)
        }
        userViewModel.isUserMuted.observe(viewLifecycleOwner) { isMuted ->
            val checked = isMuted == true
            if (binding.muteSwitch.isChecked != checked) {
                binding.muteSwitch.setOnCheckedChangeListener(null)
                binding.muteSwitch.isChecked = checked
                binding.muteSwitch.setOnCheckedChangeListener(muteSwitchListener)
            }
        }
        userViewModel.isBioTranslated.observe(viewLifecycleOwner) {
            renderBioDisplay()
        }

        binding.bioTranslate.setOnClickListener { onBioTranslateClick() }
        binding.bioToggle.setOnClickListener {
            bioExpanded = !bioExpanded
            applyBioCollapseState()
        }
    }

    override fun onDestroyView() {
        clearPendingBioPreDraw()
        bioOriginal = null
        super.onDestroyView()
        bindingRef = null
    }

    private fun applyV3CardSurfaces() {
        val ctx = requireContext()
        val stroke = ctx.hairlinePx()
        val cardRadius = ctx.dpF(22f)

        binding.bioSection.background = palette.settingsCardBg(cardRadius, stroke)
        binding.profileCard.background = palette.settingsCardBg(cardRadius, stroke)
        binding.workspaceCard.background = palette.settingsCardBg(cardRadius, stroke)
        binding.muteStrip.background = palette.settingsCardBg(ctx.dpF(20f), stroke)

        val accentBar = { UserProfileV3Helper.sectionAccentBar(ctx, palette) }
        binding.bioAccentBar.background = accentBar()
        binding.socialsAccentBar.background = accentBar()
        binding.profileAccentBar.background = accentBar()
        binding.workspaceAccentBar.background = accentBar()

        binding.bioToggle.setTextColor(palette.textAccent)
        val translateIcon = ContextCompat.getDrawable(ctx, R.drawable.ic_baseline_translate_24)?.mutate()?.apply {
            setBounds(0, 0, ctx.dp(14), ctx.dp(14))
            setTint(ctx.color(R.color.v3_text_2))
        }
        binding.bioTranslate.setCompoundDrawablesRelative(translateIcon, null, null, null)
        binding.bioTranslate.compoundDrawablePadding = ctx.dp(5)
        binding.bioTranslate.pressScale(0.96f)
        styleBioTranslatePill(active = false)
    }

    private fun styleBioTranslatePill(active: Boolean) {
        val ctx = requireContext()
        val fill = if (active) palette.alpha20 else ctx.color(R.color.v3_surface_2)
        val stroke = if (active) palette.alpha30 else Color.TRANSPARENT
        val fg = if (active) palette.textAccent else ctx.color(R.color.v3_text_2)
        val bg = UserProfileV3Helper.pillDrawable(
            ctx.dpF(999f),
            fill,
            stroke,
            if (active) ctx.hairlinePx() else 0,
        )
        binding.bioTranslate.background = ZeroPaddingInsetDrawable(
            ctx.ripple(bg, shape(ctx.dpF(999f), Color.WHITE)),
            0,
            ctx.dp(5),
            0,
            ctx.dp(5),
        )
        binding.bioTranslate.setTextColor(fg)
        binding.bioTranslate.compoundDrawablesRelative[0]?.mutate()?.setTint(fg)
    }

    private fun bindBio(full: CharSequence) {
        bioOriginal = full
        binding.bioSection.isVisible = true
        binding.bio.movementMethod = LinkMovementMethod.getInstance()
        renderBioDisplay()
    }

    private fun renderBioDisplay() {
        val original = bioOriginal ?: return
        val translated = userViewModel.bioTranslatedText
        val showTranslated = userViewModel.isBioTranslated.value == true && !translated.isNullOrBlank()
        val display: CharSequence = if (showTranslated) formatWebLinks(translated) else original

        binding.bioTranslate.text = when {
            bioTranslating -> getString(R.string.string_translating)
            showTranslated -> getString(R.string.user_v3_bio_original)
            else -> getString(R.string.string_translate_caption)
        }
        styleBioTranslatePill(active = showTranslated || bioTranslating)
        applyBioCollapseState(display)
    }

    private fun onBioTranslateClick() {
        if (bioTranslating) return
        val plain = bioOriginal?.toString()?.trim().orEmpty()
        if (plain.isEmpty()) return

        if (userViewModel.bioTranslatedSource == plain && !userViewModel.bioTranslatedText.isNullOrBlank()) {
            userViewModel.isBioTranslated.value = userViewModel.isBioTranslated.value != true
            return
        }

        bioTranslating = true
        renderBioDisplay()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = currentTranslator().translateWithSource(
                    plain,
                    appTranslateTargetLang(),
                    onPhase = onceThinkingPhase(),
                )
                if (result.value.isBlank()) {
                    promptTranslateFailedIfPossible(null, activity = activity)
                } else {
                    userViewModel.bioTranslatedSource = plain
                    userViewModel.bioTranslatedText = result.value
                    userViewModel.isBioTranslated.value = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "UserV3InfoFragment bio translate failed")
                promptTranslateFailedIfPossible(e, activity = activity)
            } finally {
                bioTranslating = false
                if (bindingRef != null) {
                    renderBioDisplay()
                }
            }
        }
    }

    private fun applyBioCollapseState(displayOverride: CharSequence? = null) {
        val full = displayOverride ?: run {
            val original = bioOriginal ?: return
            val translated = userViewModel.bioTranslatedText
            val showTranslated = userViewModel.isBioTranslated.value == true && !translated.isNullOrBlank()
            if (showTranslated) formatWebLinks(translated) else original
        }
        binding.bio.maxLines = if (bioExpanded) Int.MAX_VALUE else BIO_COLLAPSED_LINES
        binding.bio.text = full
        binding.bio.scrollTo(0, 0)
        binding.bioToggle.setText(
            if (bioExpanded) R.string.v3_desc_collapse else R.string.v3_desc_expand,
        )
        clearPendingBioPreDraw()
        lateinit var request: OneShotPreDrawListener
        request = binding.bio.doOnPreDraw {
            if (binding.bio.getTag(R.id.v3_desc_predraw_listener) === request) {
                binding.bio.setTag(R.id.v3_desc_predraw_listener, null)
                val layout = binding.bio.layout
                if (layout != null) {
                    val overflow = layout.lineCount > BIO_COLLAPSED_LINES
                    binding.bioToggle.isVisible = overflow
                    if (!bioExpanded && overflow) {
                        val end = layout.getLineEnd(BIO_COLLAPSED_LINES - 1).coerceIn(0, full.length)
                        binding.bio.text = full.subSequence(0, end).trimEnd()
                    }
                }
            }
        }
        binding.bio.setTag(R.id.v3_desc_predraw_listener, request)
    }

    private fun clearPendingBioPreDraw() {
        (binding.bio.getTag(R.id.v3_desc_predraw_listener) as? OneShotPreDrawListener)
            ?.removeListener()
        binding.bio.setTag(R.id.v3_desc_predraw_listener, null)
    }

    private fun bindUserDetail(data: UserDetailResponse) {
        val user = data.user
        val isSelf = user.id == SessionManager.loggedInUid

        if (userViewModel.webUserDetail.value?.commentHtml.isNullOrEmpty() && !TextUtils.isEmpty(user.comment)) {
            bindBio(formatWebLinks(user.comment))
        }

        renderSocialSegmentedRows()
        setupProfileCard(data)
        setupWorkspaceCard(data.workspace)

        if (!isSelf) {
            binding.muteStrip.isVisible = true
            val isMuted = userViewModel.isUserMuted.value == true
            binding.muteSwitch.setOnCheckedChangeListener(null)
            binding.muteSwitch.isChecked = isMuted
            binding.muteSwitch.setOnCheckedChangeListener(muteSwitchListener)
        } else {
            binding.muteStrip.isVisible = false
        }
    }

    private fun bindWebUserDetail(detail: WebUserDetail) {
        if (!detail.commentHtml.isNullOrEmpty()) {
            bindBio(formatWebLinks(detail.commentHtml))
        }
        renderSocialSegmentedRows()
    }

    private fun renderSocialSegmentedRows() {
        val links = UserProfileV3Helper.collectSocialLinks(
            profile = userViewModel.user.value?.profile,
            webDetail = userViewModel.webUserDetail.value,
        )
        val group = binding.socialsGroup
        group.removeAllViews()
        if (links.isEmpty()) {
            binding.socialsCard.isVisible = false
            return
        }

        val ctx = requireContext()
        binding.socialsCard.isVisible = true
        binding.socialsTitle.text = "${getString(R.string.v3_label_social)} (${links.size})"

        val rowGap = ctx.dp(2)
        val text1 = ctx.color(R.color.v3_text_1)
        val text2 = ctx.color(R.color.v3_text_2)
        val rBig = ctx.dpF(11f)
        val rCut = ctx.dpF(4f)
        val iconRadii = floatArrayOf(rBig, rBig, rBig, rBig, rBig, rBig, rCut, rCut)

        links.forEachIndexed { index, link ->
            val style = UserProfileV3Helper.socialStyle(link.platformKey)
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(56)
                background = ctx.rowSurface(index, links.size)
                setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                isClickable = true
                isFocusable = true
                pressScale(0.985f)
                setOnClickListener { WebLinkHelper.openUrl(ctx, link.url) }
            }

            val badge = ImageView(ctx).apply {
                setImageResource(style.iconRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii = iconRadii
                    setColor(style.badgeBg(palette.isDark))
                }
                val pad = ctx.dp(7)
                setPadding(pad, pad, pad, pad)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(badge, LinearLayout.LayoutParams(ctx.dp(34), ctx.dp(34)))

            val copyCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            val titleTv = TextView(ctx).apply {
                text = link.label
                typeface = ctx.v3Font(600)
                textSize = 14f
                setTextColor(text1)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            val subText = if (link.hostHint.isNotBlank() && link.hostHint != link.label) {
                "${link.platformName} · ${link.hostHint}"
            } else {
                link.platformName
            }
            val subTv = TextView(ctx).apply {
                text = subText
                typeface = ctx.v3Font(400)
                textSize = 11.5f
                setTextColor(text2)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            copyCol.addView(titleTv)
            copyCol.addView(
                subTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(2) },
            )
            row.addView(
                copyCol,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = ctx.dp(12)
                    marginEnd = ctx.dp(8)
                },
            )

            val chevron = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_v3_chevron_24)
                imageTintList = ColorStateList.valueOf(text2)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(chevron, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            if (index > 0) lp.topMargin = rowGap
            group.addView(row, lp)
        }
    }

    private data class ProfileChipItem(
        val label: String,
        val value: String,
        val copyable: Boolean = false,
        val url: String? = null,
        val isGold: Boolean = false,
        val fullWidth: Boolean = false,
    )

    private fun setupProfileCard(data: UserDetailResponse) {
        val profile = data.profile
        val user = data.user
        binding.profileCard.isVisible = true

        val chips = mutableListOf<ProfileChipItem>()
        chips.add(ProfileChipItem("User ID", user.id.toString(), copyable = true))
        chips.add(ProfileChipItem("Account", "@${user.account.orEmpty()}", copyable = !user.account.isNullOrBlank()))

        if (!TextUtils.isEmpty(profile.gender)) {
            val genderText = when (profile.gender) {
                "male", "1" -> getString(R.string.male)
                "female", "2" -> getString(R.string.female)
                "0" -> getString(R.string.unknown_gender)
                else -> profile.gender
            }
            chips.add(ProfileChipItem("Gender", genderText))
        }
        if (!TextUtils.isEmpty(profile.region)) {
            chips.add(ProfileChipItem("Region", profile.region))
        }
        if (!TextUtils.isEmpty(profile.birth_day)) {
            chips.add(ProfileChipItem("Birthday", profile.birth_day))
        }
        if (!TextUtils.isEmpty(profile.job)) {
            chips.add(ProfileChipItem("Job", profile.job))
        }
        chips.add(
            ProfileChipItem(
                label = "Premium",
                value = if (user.is_premium == true) getString(R.string.user_v3_premium_chip) else "Standard",
                isGold = user.is_premium == true,
            ),
        )
        chips.add(
            ProfileChipItem(
                label = getString(R.string.user_v3_request_status_label),
                value = getString(
                    if (user.is_accept_request == true) {
                        R.string.user_v3_request_open_short
                    } else {
                        R.string.user_v3_request_closed_short
                    },
                ),
            ),
        )
        val pixivUrl = "https://www.pixiv.net/users/${user.id}"
        chips.add(ProfileChipItem("Pixiv URL", pixivUrl, url = pixivUrl, fullWidth = true))

        renderChipGrid(
            binding.profileGrid,
            chips.size,
            createChip = { createProfileChip(chips[it]) },
            isFullWidth = { chips[it].fullWidth },
        )
    }

    private fun createProfileChip(item: ProfileChipItem): View {
        val ctx = requireContext()
        val bd = ItemV3ProfileChipBinding.inflate(LayoutInflater.from(ctx))
        bd.root.background = ctx.ripple(
            shape(ctx.dpF(14f), ctx.color(R.color.v3_surface_2)),
            shape(ctx.dpF(14f), Color.WHITE),
        )
        bd.chipLabel.text = item.label
        bd.chipValue.text = item.value
        if (item.isGold) {
            bd.chipValue.setTextColor(UserProfileV3Helper.premiumPillPalette(palette.isDark).text)
        }
        when {
            !item.url.isNullOrBlank() -> {
                bd.chipValue.setTextColor(palette.textAccent)
                bd.root.setOnClickListener { WebLinkHelper.openUrl(ctx, item.url) }
            }
            item.copyable -> {
                bd.root.setOnClickListener { v ->
                    WitHaptics.tick(v)
                    Common.copy(ctx, item.value.removePrefix("@"))
                }
            }
        }
        return bd.root
    }

    private fun renderChipGrid(
        grid: LinearLayout,
        chipCount: Int,
        createChip: (Int) -> View,
        isFullWidth: (Int) -> Boolean = { false },
    ) {
        grid.doOnPreDraw { layoutChipGrid(grid, chipCount, createChip, isFullWidth) }
    }

    private fun layoutChipGrid(
        grid: LinearLayout,
        chipCount: Int,
        createChip: (Int) -> View,
        isFullWidth: (Int) -> Boolean,
    ) {
        if (bindingRef == null || !isAdded) return
        grid.removeAllViews()
        val ctx = requireContext()
        val rowGap = ctx.dp(8)
        val chipGap = ctx.dp(4)
        val halfSlotWidth = ((grid.width - chipGap * 2) / 2).coerceAtLeast(0)

        fun fitsHalfSlot(chip: View): Boolean {
            val bd = ItemV3ProfileChipBinding.bind(chip)
            val labelWidth = bd.chipLabel.paint.measureText(bd.chipLabel.text.toString())
            val valueWidth = bd.chipValue.paint.measureText(bd.chipValue.text.toString())
            val desiredWidth = maxOf(labelWidth, valueWidth).toInt() +
                bd.root.paddingLeft + bd.root.paddingRight
            return desiredWidth <= halfSlotWidth
        }

        var i = 0
        while (i < chipCount) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = rowGap }
            }

            val chip1 = createChip(i)
            val isLastSingle = i + 1 >= chipCount
            val fullWidth = isFullWidth(i)
            val chip1Fits = !fullWidth && !isLastSingle && fitsHalfSlot(chip1)
            val chip2 = if (chip1Fits) createChip(i + 1) else null
            val canPair = chip1Fits && chip2 != null && fitsHalfSlot(chip2)

            if (canPair) {
                chip1.layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = chipGap
                    }
                row.addView(chip1)

                val chip2View = checkNotNull(chip2)
                chip2View.layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = chipGap
                    }
                row.addView(chip2View)
                i++
            } else {
                makeChipWrappable(chip1)
                chip1.layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                row.addView(chip1)
            }
            grid.addView(row)
            i++
        }
    }

    @android.annotation.SuppressLint("InlinedApi")
    private fun makeChipWrappable(chip: View) {
        val bd = ItemV3ProfileChipBinding.bind(chip)
        bd.chipValue.maxLines = Int.MAX_VALUE
        bd.chipValue.ellipsize = null
        bd.chipValue.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
    }

    private fun setupWorkspaceCard(workspace: WorkspaceBean?) {
        if (workspace == null) return

        val items = mutableListOf<Pair<String, String>>()
        workspace.pc?.takeIf { it.isNotBlank() }?.let { items.add("PC" to it) }
        workspace.monitor?.takeIf { it.isNotBlank() }?.let { items.add("Monitor" to it) }
        workspace.tool?.takeIf { it.isNotBlank() }?.let { items.add("Tool" to it) }
        workspace.tablet?.takeIf { it.isNotBlank() }?.let { items.add("Tablet" to it) }
        workspace.scanner?.takeIf { it.isNotBlank() }?.let { items.add("Scanner" to it) }
        workspace.mouse?.takeIf { it.isNotBlank() }?.let { items.add("Mouse" to it) }
        workspace.printer?.takeIf { it.isNotBlank() }?.let { items.add("Printer" to it) }
        workspace.desktop?.takeIf { it.isNotBlank() }?.let { items.add("Desktop" to it) }
        workspace.music?.takeIf { it.isNotBlank() }?.let { items.add("Music" to it) }
        workspace.desk?.takeIf { it.isNotBlank() }?.let { items.add("Desk" to it) }
        workspace.chair?.takeIf { it.isNotBlank() }?.let { items.add("Chair" to it) }
        workspace.comment?.takeIf { it.isNotBlank() }?.let { items.add("Comment" to it) }

        if (items.isEmpty()) return

        binding.workspaceCard.isVisible = true
        renderChipGrid(
            binding.workspaceGrid,
            items.size,
            createChip = { createWorkspaceChip(items[it]) },
        )

        binding.workspaceHeaderToggle.setOnClickListener {
            val isVisible = binding.workspaceGrid.isVisible
            binding.workspaceGrid.isVisible = !isVisible
            binding.workspaceArrow.rotation = if (isVisible) 0f else 90f
        }
        binding.workspaceArrow.rotation = if (binding.workspaceGrid.isVisible) 90f else 0f
    }

    private fun createWorkspaceChip(data: Pair<String, String>): View {
        val ctx = requireContext()
        val bd = ItemV3ProfileChipBinding.inflate(LayoutInflater.from(ctx))
        bd.root.background = shape(ctx.dpF(14f), ctx.color(R.color.v3_surface_2))
        bd.chipLabel.text = data.first
        bd.chipValue.text = data.second
        return bd.root
    }
}
