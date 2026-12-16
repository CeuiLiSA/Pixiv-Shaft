package ceui.pixiv.ui.recommend

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import ceui.lisa.R
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanBrand
import ceui.pixiv.witstudio.theme.V3Palette
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RankUpgradeSheetTest {

    private fun themedContext(
        dark: Boolean = false,
        themeRes: Int = R.style.AppTheme_Index0,
        screenWidthDp: Int = 411,
        fontScale: Float = 1f,
        locale: Locale? = null,
    ): Context {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            this.screenWidthDp = screenWidthDp
            this.fontScale = fontScale
            if (locale != null) {
                setLocale(locale)
            }
        }
        return ContextThemeWrapper(app.createConfigurationContext(config), themeRes)
    }

    private fun View.allTexts(): List<String> = when (this) {
        is TextView -> listOf(text.toString())
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).allTexts() }
        else -> emptyList()
    }

    private fun View.findByTag(tag: String): View =
        requireNotNull(findViewWithTag<View>(tag)) { "Missing view with tag=$tag" }

    private fun View.perkText(): String {
        val row = this as ViewGroup
        return (row.getChildAt(1) as TextView).text.toString()
    }

    private fun View.perkSymbol(): String {
        val row = this as ViewGroup
        return (row.getChildAt(0) as TextView).text.toString()
    }

    private fun View.a11yInfo(): AccessibilityNodeInfoCompat {
        val info = AccessibilityNodeInfoCompat.obtain()
        onInitializeAccessibilityNodeInfo(info.unwrap())
        return info
    }

    @Test
    fun `selection resolver defaults to required tier, respects preference, and locks MAX for PRO owners`() {
        assertEquals(
            MembershipTier.PRO,
            resolveRankUpgradeSelectedTier(MembershipTier.FREE, MembershipTier.PRO, null),
        )
        assertEquals(
            MembershipTier.MAX,
            resolveRankUpgradeSelectedTier(MembershipTier.FREE, MembershipTier.MAX, null),
        )
        assertEquals(
            MembershipTier.MAX,
            resolveRankUpgradeSelectedTier(MembershipTier.FREE, MembershipTier.PRO, MembershipTier.MAX),
        )
        assertEquals(
            MembershipTier.PRO,
            resolveRankUpgradeSelectedTier(MembershipTier.FREE, MembershipTier.MAX, MembershipTier.PRO),
        )
        // 已持有 PRO 时不能回退选中 PRO，强制锁定 MAX
        assertEquals(
            MembershipTier.MAX,
            resolveRankUpgradeSelectedTier(MembershipTier.PRO, MembershipTier.MAX, MembershipTier.PRO),
        )
        assertFalse(isRankUpgradeTierSelectable(MembershipTier.PRO, MembershipTier.PRO))
        assertTrue(isRankUpgradeTierSelectable(MembershipTier.MAX, MembershipTier.PRO))
        assertTrue(isRankUpgradeTierSelectable(MembershipTier.PRO, MembershipTier.FREE))
        assertTrue(isRankUpgradeTierSelectable(MembershipTier.MAX, MembershipTier.FREE))
    }

    @Test
    fun `PRO ranking sheet shows both tiers, clearly warns about excluded MAX rankings, and toggles selection cleanly`() {
        val ctx = themedContext(dark = false)
        val spec = requireNotNull(DiscoverRankPolicy.specOf(TemplateRoute.NOVEL_LENGTH_RANK))
        var selectedCallback: MembershipTier? = null
        var checkoutTier: MembershipTier? = null

        val view = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PAGINATION,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = 20,
            referralAvailable = true,
            initialSelectedTier = MembershipTier.PRO,
            onSelectionChanged = { selectedCallback = it },
            onCheckout = { checkoutTier = it },
            onOpenReferral = {},
            onClose = {},
        )

        val proCard = view.findByTag(RankUpgradeSheetView.TAG_PLAN_PRO)
        val maxCard = view.findByTag(RankUpgradeSheetView.TAG_PLAN_MAX)
        val currentPerk = view.findByTag(RankUpgradeSheetView.TAG_PERK_CURRENT)
        val quotaPerk = view.findByTag(RankUpgradeSheetView.TAG_PERK_QUOTA)
        val proRanksPerk = view.findByTag(RankUpgradeSheetView.TAG_PERK_PRO_RANKS)
        val maxRanksPerk = view.findByTag(RankUpgradeSheetView.TAG_PERK_MAX_RANKS)
        val divider = view.findByTag(RankUpgradeSheetView.TAG_EXCLUSION_DIVIDER)
        val cta = view.findByTag(RankUpgradeSheetView.TAG_PRIMARY_CTA) as TextView

        // 初始：PRO 选中，MAX 未选
        assertEquals(MembershipTier.PRO, view.selectedTier)
        assertTrue(proCard.isSelected)
        assertFalse(maxCard.isSelected)
        assertEquals(RadioButton::class.java.name, proCard.a11yInfo().className)
        assertTrue(proCard.a11yInfo().isChecked)
        assertFalse(maxCard.a11yInfo().isChecked)

        // 即使默认选中 PRO，也一眼可见 MAX 深度榜单不在 PRO 内
        assertEquals("✓", currentPerk.perkSymbol())
        assertEquals(ctx.getString(spec.benefitLineRes), currentPerk.perkText())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_perk_quota_pro), quotaPerk.perkText())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_perk_ranks_pro), proRanksPerk.perkText())
        assertEquals("×", maxRanksPerk.perkSymbol())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_perk_ranks_max_excluded), maxRanksPerk.perkText())
        assertEquals(1f, divider.alpha, 0.001f)
        assertTrue(cta.text.toString().contains("PRO"))
        assertTrue(cta.text.toString().contains("9.9"))

        // 切换到 MAX：选中态翻转、MAX 深度榜单点亮为 ✓、CTA 同步切到 MAX 价格与跳转目标
        maxCard.performClick()
        assertEquals(MembershipTier.MAX, view.selectedTier)
        assertEquals(MembershipTier.MAX, selectedCallback)
        assertFalse(proCard.isSelected)
        assertTrue(maxCard.isSelected)
        assertFalse(proCard.a11yInfo().isChecked)
        assertTrue(maxCard.a11yInfo().isChecked)

        assertEquals("✓", currentPerk.perkSymbol())
        assertEquals(ctx.getString(spec.benefitLineRes), currentPerk.perkText())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_perk_quota_max), quotaPerk.perkText())
        assertEquals("✓", maxRanksPerk.perkSymbol())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_perk_ranks_max), maxRanksPerk.perkText())
        assertEquals(0f, divider.alpha, 0.001f)
        assertTrue(cta.text.toString().contains("MAX"))
        assertTrue(cta.text.toString().contains("19.9"))

        cta.performClick()
        assertEquals(MembershipTier.MAX, checkoutTier)

        // 切回 PRO 后点击 CTA 应聚焦 PRO
        proCard.performClick()
        assertEquals(MembershipTier.PRO, view.selectedTier)
        cta.performClick()
        assertEquals(MembershipTier.PRO, checkoutTier)
    }

    @Test
    fun `MAX ranking sheet defaults to MAX and explicitly warns if Free user selects PRO to compare`() {
        val ctx = themedContext(dark = true)
        val spec = requireNotNull(DiscoverRankPolicy.specOf(TemplateRoute.TAG_RANK))
        val view = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PAGINATION,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = 15,
            referralAvailable = false,
            initialSelectedTier = MembershipTier.MAX,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )

        val proCard = view.findByTag(RankUpgradeSheetView.TAG_PLAN_PRO)
        val maxCard = view.findByTag(RankUpgradeSheetView.TAG_PLAN_MAX)
        val currentPerk = view.findByTag(RankUpgradeSheetView.TAG_PERK_CURRENT)
        val requiredPill = view.findByTag(RankUpgradeSheetView.TAG_REQUIRED_PILL) as TextView

        assertEquals(MembershipTier.MAX, view.selectedTier)
        assertTrue(maxCard.isSelected)
        assertFalse(proCard.isSelected)
        assertTrue(requiredPill.text.toString().contains("MAX"))
        assertTrue(proCard.allTexts().contains(ctx.getString(R.string.rank_gate_sheet_plan_tag_excludes_this)))
        assertTrue(maxCard.allTexts().contains(ctx.getString(R.string.rank_gate_sheet_plan_tag_unlocks_this)))
        assertEquals(null, view.findViewWithTag<View>(RankUpgradeSheetView.TAG_REFERRAL_CTA))

        // 免费用户点击 PRO 对比：首行立刻明确告警本榜为 MAX 专享，PRO 不含此项
        proCard.performClick()
        assertTrue(proCard.isSelected)
        assertFalse(maxCard.isSelected)
        assertEquals("×", currentPerk.perkSymbol())
        assertEquals(
            ctx.getString(R.string.rank_gate_sheet_perk_current_excluded, ctx.getString(spec.titleRes)),
            currentPerk.perkText(),
        )
    }

    @Test
    fun `PRO owner viewing MAX ranking sees PRO marked as current and disabled while MAX stays selected`() {
        val ctx = themedContext(dark = false)
        val spec = requireNotNull(DiscoverRankPolicy.specOf(TemplateRoute.TAG_RANK))
        var checkoutTier: MembershipTier? = null

        val view = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PAGINATION,
            currentTier = MembershipTier.PRO,
            isGuest = false,
            previewCount = 15,
            referralAvailable = true,
            initialSelectedTier = MembershipTier.PRO, // 刻意传入 PRO，验证会自动收束到 MAX
            onSelectionChanged = {},
            onCheckout = { checkoutTier = it },
            onOpenReferral = {},
            onClose = {},
        )

        val proCard = view.findByTag(RankUpgradeSheetView.TAG_PLAN_PRO)
        val maxCard = view.findByTag(RankUpgradeSheetView.TAG_PLAN_MAX)
        val cta = view.findByTag(RankUpgradeSheetView.TAG_PRIMARY_CTA) as TextView

        assertEquals(MembershipTier.MAX, view.selectedTier)
        assertFalse(proCard.isEnabled)
        assertFalse(proCard.isClickable)
        assertFalse(proCard.isSelected)
        assertFalse(proCard.a11yInfo().isCheckable)
        assertTrue(proCard.allTexts().contains(ctx.getString(R.string.nana7mi_usage_plan_current)))

        assertTrue(maxCard.isEnabled)
        assertTrue(maxCard.isSelected)
        assertTrue(cta.text.toString().contains(ctx.getString(R.string.rank_gate_sheet_cta_upgrade, "MAX")))

        // 尝试点击已拥有的 PRO 卡不会改变选中态
        proCard.performClick()
        assertEquals(MembershipTier.MAX, view.selectedTier)
        cta.performClick()
        assertEquals(MembershipTier.MAX, checkoutTier)
    }

    @Test
    fun `plan cards arrange horizontally on standard phones and stack vertically on narrow or large-font configs`() {
        val spec = requireNotNull(DiscoverRankPolicy.specOf(TemplateRoute.MONTH_RANK))

        val normalView = RankUpgradeSheetView(
            context = themedContext(screenWidthDp = 411, fontScale = 1.0f),
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PAGINATION,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = 20,
            referralAvailable = true,
            initialSelectedTier = MembershipTier.PRO,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )
        val normalContainer = normalView.findByTag(RankUpgradeSheetView.TAG_PLAN_CONTAINER) as LinearLayout
        assertEquals(LinearLayout.HORIZONTAL, normalContainer.orientation)

        val largeFontView = RankUpgradeSheetView(
            context = themedContext(screenWidthDp = 411, fontScale = 2.0f),
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PAGINATION,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = 20,
            referralAvailable = true,
            initialSelectedTier = MembershipTier.PRO,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )
        val largeContainer = largeFontView.findByTag(RankUpgradeSheetView.TAG_PLAN_CONTAINER) as LinearLayout
        assertEquals(LinearLayout.VERTICAL, largeContainer.orientation)

        val narrowView = RankUpgradeSheetView(
            context = themedContext(screenWidthDp = 320, fontScale = 1.0f),
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PAGINATION,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = 20,
            referralAvailable = true,
            initialSelectedTier = MembershipTier.PRO,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )
        val narrowContainer = narrowView.findByTag(RankUpgradeSheetView.TAG_PLAN_CONTAINER) as LinearLayout
        assertEquals(LinearLayout.VERTICAL, narrowContainer.orientation)

        // 确认正常态与大字号竖排态均可完整测量且无崩溃
        for (v in listOf(normalView, largeFontView, narrowView)) {
            v.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
            )
            v.layout(0, 0, v.measuredWidth, v.measuredHeight)
            assertTrue(v.measuredHeight > 0)
            assertNotNull(v.findByTag(RankUpgradeSheetView.TAG_PRIMARY_CTA))
        }
    }

    @Test
    fun `brandContrastText satisfies WCAG AA 4_5 across day and night on representative and extreme themes`() {
        val samplePrimaries = listOf(
            0xFF6A4BC5.toInt(), // 默认紫
            0xFFFF6B9D.toInt(), // 樱桃粉
            0xFF03D0BF.toInt(), // 青绿
            0xFFFEE65E.toInt(), // 盛夏黄
            Color.WHITE, // 初雪白
            Color.BLACK, // 极暗自定义色
        )
        for (dark in listOf(false, true)) {
            val sheetBg = if (dark) 0xFF08080C.toInt() else 0xFFFAFAFA.toInt()
            for (primary in samplePrimaries) {
                val v3 = V3Palette(primary, isDark = dark)
                for (brand in listOf(PlanBrand.PRO, PlanBrand.MAX)) {
                    val selectedCardFill = ColorUtils.compositeColors(
                        brand.withAlpha(if (dark) 0.18f else 0.08f),
                        v3.cardFill,
                    )
                    val tonalPillBg = ColorUtils.compositeColors(
                        brand.tonalBadgeFill(dark),
                        selectedCardFill,
                    )
                    val surfaces = listOf(sheetBg, v3.cardFill, selectedCardFill, tonalPillBg)
                    for (bg in surfaces) {
                        val fg = brandContrastText(brand, bg, dark)
                        val ratio = ColorUtils.calculateContrast(fg, bg)
                        assertTrue(
                            "Contrast $ratio < 4.5 for dark=$dark primary=${Integer.toHexString(primary)} bg=${Integer.toHexString(bg)}",
                            ratio >= 4.5,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `daily recommendations sits first in Shaft rankings section and is absent from MAX perks copy`() {
        val ctx = themedContext(dark = false)
        val root = LayoutInflater.from(ctx).inflate(R.layout.fragment_new_center, null)
        val shaftSection = root.findViewById<ceui.pixiv.ui.discovery.DiscoverRankingsSection>(R.id.shaftRankSection)
        assertNotNull(shaftSection)
        var clickedHero: TemplateRoute? = null
        shaftSection.setOnRankClickListener { route -> clickedHero = route }
        val hero = shaftSection.findViewById<View>(R.id.discover_rank_hero)
        assertNotNull(hero)
        assertEquals(hero, shaftSection.getChildAt(1))
        hero.performClick()
        assertEquals(TemplateRoute.DAILY_RECOMMENDATIONS, clickedHero)

        assertFalse(ctx.getString(R.string.rank_gate_sheet_perk_ranks_max).contains("每日推荐"))
        assertFalse(ctx.getString(R.string.rank_gate_sheet_perk_ranks_max_excluded).contains("每日推荐"))
        assertFalse(ctx.getString(R.string.nana7mi_usage_plan_feature_ranks_max).contains("每日推荐"))
    }

    @Test
    fun `upgrade sheet perks copy covers every PRO ranking, MAX ranking, and MAX tag topic without omission`() {
        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.TRADITIONAL_CHINESE, Locale.ENGLISH)) {
            val ctx = themedContext(dark = false, locale = locale)
            val proPerk = ctx.getString(R.string.rank_gate_sheet_perk_ranks_pro)
            val usagePro = ctx.getString(R.string.nana7mi_usage_plan_feature_ranks_pro)
            val expectedProChips = listOf(
                R.string.month_rank,
                R.string.series_rank,
                R.string.wallpaper_rank,
                R.string.ugoira_rank,
                R.string.novel_length_rank,
                R.string.trending_artists,
                R.string.corpus_search_gate_title,
            ).map(ctx::getString)
            expectedProChips.forEach { name ->
                assertTrue("[$locale] PRO perks copy missing '$name': $proPerk", proPerk.contains(name))
            }
            val searchGateTitle = ctx.getString(R.string.corpus_search_gate_title)
            assertTrue("[$locale] Usage PRO feature copy missing '$searchGateTitle': $usagePro", usagePro.contains(searchGateTitle))

            val expectedMaxChips = listOf(
                R.string.tag_rank,
                R.string.corpus_library,
                R.string.artist_avg_rank,
                R.string.year_rank,
                R.string.consistent_artists_rank,
                R.string.conversion_works_rank,
                R.string.single_works_rank,
                R.string.gallery_works_rank,
            ).map(ctx::getString)
            val expectedTopics = listOf(
                R.string.corpus_topic_authors,
                R.string.corpus_topic_updates,
            ).map(ctx::getString)

            val maxPerk = ctx.getString(R.string.rank_gate_sheet_perk_ranks_max)
            val maxExcluded = ctx.getString(R.string.rank_gate_sheet_perk_ranks_max_excluded)
            (expectedMaxChips + expectedTopics).forEach { name ->
                assertTrue("[$locale] MAX perks copy missing '$name': $maxPerk", maxPerk.contains(name))
                assertTrue("[$locale] MAX excluded copy missing '$name': $maxExcluded", maxExcluded.contains(name))
            }

            val usageMax = ctx.getString(R.string.nana7mi_usage_plan_feature_ranks_max)
            val vaultTitle = ctx.getString(R.string.corpus_library)
            assertTrue("[$locale] Usage MAX feature copy missing '$vaultTitle': $usageMax", usageMax.contains(vaultTitle))
            expectedTopics.forEach { name ->
                assertTrue("[$locale] Usage MAX feature copy missing '$name': $usageMax", usageMax.contains(name))
            }

            val corpusBenefit = ctx.getString(R.string.rank_gate_benefit_corpus_library)
            assertTrue("[$locale] Corpus benefit missing '$vaultTitle': $corpusBenefit", corpusBenefit.contains(vaultTitle))
            assertFalse("[$locale] Corpus benefit must not mention quota-free: $corpusBenefit", corpusBenefit.contains("免额度"))
            assertFalse("[$locale] Corpus benefit must not mention quota-free: $corpusBenefit", corpusBenefit.contains("免額度"))
            assertFalse(
                "[$locale] Corpus benefit must not mention quota: $corpusBenefit",
                corpusBenefit.lowercase(Locale.ROOT).contains("quota"),
            )
        }
    }

    @Test
    fun `topic action trigger uses topic-accurate pill, status without fake preview count, and topic benefit`() {
        val ctx = themedContext(dark = false)
        val spec = requireNotNull(DiscoverRankPolicy.specOf(TemplateRoute.CORPUS_LIBRARY))

        val freeView = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.TOPIC_ACTION,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            referralAvailable = true,
            initialSelectedTier = MembershipTier.MAX,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )

        val requiredPill = freeView.findByTag(RankUpgradeSheetView.TAG_REQUIRED_PILL) as TextView
        val title = freeView.findByTag(RankUpgradeSheetView.TAG_TITLE) as TextView
        val status = freeView.findByTag(RankUpgradeSheetView.TAG_STATUS) as TextView
        val proCard = freeView.findByTag(RankUpgradeSheetView.TAG_PLAN_PRO)
        val maxCard = freeView.findByTag(RankUpgradeSheetView.TAG_PLAN_MAX)
        val currentPerk = freeView.findByTag(RankUpgradeSheetView.TAG_PERK_CURRENT)

        assertEquals(ctx.getString(R.string.rank_gate_sheet_required_pill_topic, "MAX"), requiredPill.text.toString())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_title_topic, "MAX"), title.text.toString())
        assertEquals(ctx.getString(R.string.rank_gate_sheet_status_free_topic, "MAX"), status.text.toString())
        assertFalse("Topic sheet should not claim a 30-item preview", status.text.toString().contains("30"))
        assertTrue(proCard.allTexts().contains(ctx.getString(R.string.rank_gate_sheet_plan_tag_excludes_topic)))
        assertTrue(maxCard.allTexts().contains(ctx.getString(R.string.rank_gate_sheet_plan_tag_unlocks_topic)))
        assertEquals(ctx.getString(R.string.rank_gate_sheet_perk_topic_benefit), currentPerk.perkText())

        // 免费用户点击 PRO 对比：告警指向「题材作者与精选更新」而非误导成「热门搜索」
        proCard.performClick()
        assertEquals("×", currentPerk.perkSymbol())
        assertEquals(
            ctx.getString(
                R.string.rank_gate_sheet_perk_current_excluded,
                ctx.getString(R.string.rank_gate_sheet_topic_name),
            ),
            currentPerk.perkText(),
        )

        val guestView = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.TOPIC_ACTION,
            currentTier = MembershipTier.FREE,
            isGuest = true,
            previewCount = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            referralAvailable = false,
            initialSelectedTier = MembershipTier.MAX,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )
        val guestStatus = guestView.findByTag(RankUpgradeSheetView.TAG_STATUS) as TextView
        assertEquals(ctx.getString(R.string.rank_gate_sheet_status_guest_topic, "MAX"), guestStatus.text.toString())
        assertFalse(guestStatus.text.toString().contains("30"))
    }

    @Test
    fun `picker trigger on tab-based MAX ranking uses general tab-and-filter title`() {
        val ctx = themedContext(dark = false, locale = Locale.SIMPLIFIED_CHINESE)
        val spec = requireNotNull(DiscoverRankPolicy.specOf(TemplateRoute.CONSISTENT_ARTISTS))
        val view = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = RankUpgradeSheet.Trigger.PICKER,
            currentTier = MembershipTier.FREE,
            isGuest = false,
            previewCount = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            referralAvailable = false,
            initialSelectedTier = MembershipTier.MAX,
            onSelectionChanged = {},
            onCheckout = {},
            onOpenReferral = {},
            onClose = {},
        )
        val title = view.findByTag(RankUpgradeSheetView.TAG_TITLE) as TextView
        assertEquals(ctx.getString(R.string.rank_gate_sheet_title_picker, "MAX"), title.text.toString())
        assertFalse(title.text.toString().contains("历史"))
    }
}
