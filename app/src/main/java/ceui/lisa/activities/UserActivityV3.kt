package ceui.lisa.activities

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.content.ContextCompat
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import ceui.lisa.R
import ceui.lisa.core.JavaAsync
import ceui.lisa.database.SearchDao
import ceui.lisa.databinding.ActivityUserV3Binding
import ceui.lisa.helper.UserIllustJumpHelper
import ceui.lisa.helper.WebLinkHelper
import ceui.lisa.helper.formatWebLinks
import ceui.lisa.http.ErrorCtrl
import ceui.lisa.models.UserDetailResponse
import ceui.lisa.utils.Common
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.LocalRuleDb
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.SystemBarMetrics
import ceui.lisa.viewmodel.UserViewModel
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.actions.PixivActions
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.WebUserDetail
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.db.EntityWrapper
import ceui.pixiv.db.mirror.FollowingArtistPassiveCache
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.realCoverUrl
import ceui.pixiv.ui.common.tryOpenNovelReaderDirect
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.ui.prime.CorpusNavigation
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.currentCorpusUserTier
import ceui.pixiv.ui.translate.appTranslateTargetLang
import ceui.pixiv.ui.translate.currentTranslator
import ceui.pixiv.ui.translate.onceThinkingPhase
import ceui.pixiv.ui.translate.promptTranslateFailedIfPossible
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.ui.user.UserShortcutHelper
import ceui.pixiv.ui.user.UserTagSearchSheet
import ceui.pixiv.utils.Event
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.widgets.FeedBackToTopFab
import ceui.pixiv.widgets.ProgressTextButton
import ceui.pixiv.widgets.applyV3RefreshTheme
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.bumptech.glide.Glide
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

private const val KEY_TAB_KINDS = "user_v3_tab_kinds"
private const val KEY_USER_INTERACTED_TABS = "user_v3_interacted_tabs"
private const val KEY_AUTO_SELECTED_COMMUNITY_TAB = "user_v3_auto_selected_community_tab"
private const val HEADER_BIO_COLLAPSED_LINES = 2
private const val HEADER_SOCIAL_MAX_ICONS = 4
private const val USER_HEADER_MAX_COLUMN_DP = 720

/**
 * V3 用户主页悬浮顶栏（Toolbar + TabLayout）高度注入契约：
 * 让各 Tab 内部内容留出顶部悬浮头高度，AppBar 收起后列表项与筛选条直接穿透 TabLayout / Toolbar
 * 与状态栏后方，触发 iOS 26 hard 顶部均匀毛玻璃。
 */
interface UserV3TopInsetConsumer {
    fun setUserTopInset(topInsetPx: Int)
}

/** 计算 feeds 列表相对于其 LayoutManager 顶部 padding 已滚出的精确像素（兼容瀑布流与齐行布局）。 */
internal fun computeRecyclerScrolledFromTop(rv: RecyclerView, maxNeededPx: Int): Int {
    if (maxNeededPx <= 0 || !rv.canScrollVertically(-1)) return 0
    val lm = rv.layoutManager ?: return 0
    val child0 = lm.findViewByPosition(0) ?: return maxNeededPx
    val topMargin = (child0.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
    val firstStart = lm.getDecoratedTop(child0) - topMargin
    val scrolled = (lm.paddingTop - firstStart).coerceAtLeast(0)
    return scrolled.coerceAtMost(maxNeededPx)
}

/**
 * 插画/漫画列表首屏加载完后回调宿主(UserV3WorkTabFragment / 其他实现方),
 * 让「标签筛选条」复用同一份数据聚合 tag,避免再单独打一次 user/illusts。
 */
interface UserIllustFirstPageListener {
    fun onUserIllustFirstPage(illusts: List<ceui.pixiv.api.model.Illust>)
}

/** 小说侧的同款首屏回调(issue #996:小说 Tab 也有标签筛选条),约定同上。 */
interface UserNovelFirstPageListener {
    fun onUserNovelFirstPage(novels: List<ceui.loxia.Novel>)
}

@AndroidEntryPoint
class UserActivityV3 : BaseActivity<ActivityUserV3Binding>() {

    private var userId = 0L
    private lateinit var mUserViewModel: UserViewModel

    @Inject lateinit var entityWrapper: EntityWrapper

    @Inject lateinit var searchDaoLazy: dagger.Lazy<SearchDao>

    @Inject lateinit var followingArtistPassiveCache: FollowingArtistPassiveCache

    @Inject lateinit var communityCenter: ceui.pixiv.community.CommunityCenter

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var folderRepository: ceui.pixiv.db.folder.UserFolderRepository

    private var artistFolderCount: Int = 0
    private lateinit var palette: V3Palette

    // Tab 期望顺序:插画 · [漫画] · [漫画系列] · [小说] · [小说系列] · 收藏 · [画单] · [广场] · [约稿中] · 资料。
    private enum class TabKind { ILLUST, MANGA, MANGA_SERIES, NOVEL, NOVEL_SERIES, COLLECTION, ARTLIST, PLAZA, REQUEST, INFO }

    private val tabKinds = mutableListOf<TabKind>()
    private var pagerAdapter: FragmentStateAdapter? = null
    private var novelBannerLoading = false

    private val tabCounts = mutableMapOf<TabKind, Int>()
    private var lastAppBarOffset = 0
    private var pinnedTopChromeHeightPx = 0
    private var intrudingBehavior: IntrudingScrollingBehavior? = null
    private var communitySummary: ceui.pixiv.community.UserCommunitySummary? = null
    private var seenFollowRevision: Long = -1L
    private var userInteractedWithTabs = false
    private var autoSelectedCommunityTab = false
    private var programmaticTabSwitch = false
    private var lastObservedPixivFollowed: Boolean? = null

    private var topBarOverHero: Boolean? = null
    private var headerBioExpanded = false
    private var headerBioOriginal: CharSequence? = null
    private var headerBioTranslating = false

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        savedInstanceState?.getIntArray(KEY_TAB_KINDS)?.let { saved ->
            tabKinds.clear()
            saved.mapTo(tabKinds) { TabKind.entries[it] }
        }
        if (savedInstanceState != null) {
            userInteractedWithTabs = savedInstanceState.getBoolean(KEY_USER_INTERACTED_TABS, false)
            autoSelectedCommunityTab = savedInstanceState.getBoolean(KEY_AUTO_SELECTED_COMMUNITY_TAB, false)
        }
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putIntArray(KEY_TAB_KINDS, tabKinds.map { it.ordinal }.toIntArray())
        outState.putBoolean(KEY_USER_INTERACTED_TABS, userInteractedWithTabs)
        outState.putBoolean(KEY_AUTO_SELECTED_COMMUNITY_TAB, autoSelectedCommunityTab)
    }

    override fun onDestroy() {
        clearPendingHeaderBioPreDraw()
        super.onDestroy()
    }

    override fun initLayout(): Int = R.layout.activity_user_v3

    override fun bindView(root: View): ActivityUserV3Binding = ActivityUserV3Binding.bind(root)

    override fun initBundle(bundle: Bundle) {
        userId = Params.getUserId(bundle)
    }

    override fun initModel() {
        mUserViewModel = ViewModelProvider(this)[UserViewModel::class.java]
        mUserViewModel.user.observe(this) { data ->
            if (data != null) displayUser(data)
        }
        mUserViewModel.webUserDetail.observe(this) { detail ->
            if (detail != null) displayWebUserDetail(detail)
        }
        mUserViewModel.isUserMuted.observe(this) { muted ->
            renderMutedBanner(muted == true)
        }
        mUserViewModel.isBioTranslated.observe(this) {
            renderHeaderBioDisplay()
        }

        // 屏蔽/拉黑标记走 Room：挪到 IO 线程，避免主线程连接池竞争导致 ANR。
        lifecycleScope.launch(Dispatchers.IO) {
            val dao = searchDaoLazy.get()
            val muted = dao.getUserMuteEntityByID(userId) != null
            val blocked = dao.getBlockMuteEntityByID(userId) != null
            mUserViewModel.isUserMuted.postValue(muted)
            mUserViewModel.isUserBlocked.postValue(blocked)
        }

        ObjectPool.get<User>(userId).observe(this) { user ->
            val wasFollowed = lastObservedPixivFollowed
            val nowFollowed = user.is_followed == true
            lastObservedPixivFollowed = nowFollowed
            updateFollowState(user)
            if (wasFollowed == false && nowFollowed && userId != SessionManager.loggedInUid) {
                val summary = communitySummary
                if (summary != null && (summary.artlistCount > 0 || summary.plazaPostCount > 0)) {
                    lifecycleScope.launch { communityCenter.syncFollowQuietly(userId) }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    communityCenter.followChanges.collect { change ->
                        if (change.targetUid != userId) return@collect
                        seenFollowRevision = communityCenter.followRevision.value
                        val cur = communitySummary ?: return@collect
                        val updated = cur.copy(
                            following = change.following,
                            followerCount = change.followerCount ?: cur.followerCount,
                            followedBy = change.followedBy ?: cur.followedBy,
                        )
                        communitySummary = updated
                        renderCommunityHeader(updated)
                    }
                }
                launch {
                    communityCenter.followRevision.collect { rev ->
                        if (seenFollowRevision >= 0L && rev != seenFollowRevision) {
                            seenFollowRevision = rev
                            loadUserCommunitySummary()
                        }
                    }
                }
            }
        }
        FollowVisibility.changes.observe(this) { changed ->
            if (changed == userId) {
                ObjectPool.get<User>(userId).value?.let { updateFollowState(it) }
            }
        }
        val uid = SessionManager.loggedInUid
        if (uid > 0L && userId > 0L && userId != uid) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    folderRepository.observeItemFolderIds(
                        ceui.pixiv.db.folder.FolderItemKey.artist(userId),
                        uid,
                    ).collect { ids ->
                        artistFolderCount = ids.size
                        renderFolderButtonState()
                    }
                }
            }
        }
    }

    override fun initView() {
        palette = V3Palette.from(this)
        val statusBarH = SystemBarMetrics.statusBarHeight(this)
        val initialToolbarH = statusBarH + dp(52)
        val initialTabH = dp(46)
        baseBind.toolbar.setPadding(0, statusBarH, 0, 0)
        baseBind.profileSkeleton.setStatusBarHeight(statusBarH)
        baseBind.toolbarSpacer.updateLayoutParams<ViewGroup.LayoutParams> { height = initialToolbarH }
        baseBind.toolbarLayout.minimumHeight = initialToolbarH
        baseBind.tabSpacer.updateLayoutParams<ViewGroup.LayoutParams> { height = initialTabH }
        syncGlassQuality()

        val behavior = IntrudingScrollingBehavior(
            pinnedHeightProvider = { effectivePinnedSpacerHeightPx() },
            allowIntrudeProvider = { isLiveGlassEnabled() },
        )
        intrudingBehavior = behavior
        (baseBind.viewPager.layoutParams as? CoordinatorLayout.LayoutParams)?.let { lp ->
            lp.behavior = behavior
            baseBind.viewPager.layoutParams = lp
        }

        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(
                    fm: androidx.fragment.app.FragmentManager,
                    f: Fragment,
                    v: View,
                    savedInstanceState: Bundle?,
                ) {
                    val bg = getColor(R.color.v3_bg)
                    v.findViewById<View?>(R.id.refreshLayout)?.setBackgroundColor(bg)
                    v.findViewById<View?>(ceui.pixiv.feeds.R.id.feed_root)?.setBackgroundColor(bg)
                    if (f.parentFragment == null) {
                        applyTopInsetToTabFragment(f, pinnedTopChromeHeightPx)
                    }
                }
            },
            true,
        )

        setupVariantAHeaderTheme()
        setupHeaderInteractions()

        baseBind.appBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
        baseBind.appBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) {
                syncAppBarCollapse(lastAppBarOffset)
                intrudingBehavior?.syncPosition(baseBind.userCoordinator, baseBind.viewPager)
            }
        }
        baseBind.tabLayout.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val h = bottom - top
            if (h > 0 && h != (oldBottom - oldTop)) {
                if (baseBind.tabSpacer.layoutParams.height != h) {
                    baseBind.tabSpacer.updateLayoutParams<ViewGroup.LayoutParams> { height = h }
                }
                syncTopChromeMetrics()
            }
        }
        baseBind.identitySheet.addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
            val w = right - left
            if (w > 0 && w != (oldRight - oldLeft)) {
                val maxCol = dp(USER_HEADER_MAX_COLUMN_DP)
                val basePad = dp(18)
                val sidePad = maxOf(basePad, (w - maxCol) / 2 + basePad)
                if (baseBind.profileHeader.paddingStart != sidePad) {
                    baseBind.profileHeader.updatePadding(left = sidePad, right = sidePad)
                }
            }
        }

        FeedBackToTopFab.installForHost(this, baseBind.appBar)
        setupViewPager()
        setupRefresh()
        applyTopBarVisualStyle(overHero = true)
        syncTopChromeMetrics()
    }

    private fun setupVariantAHeaderTheme() {
        val stroke = hairlinePx()
        val bgColor = color(R.color.v3_bg)

        baseBind.bannerPlaceholder.background = palette.bannerPlaceholder()
        baseBind.bannerNovelBadge.background = UserProfileV3Helper.pillDrawable(
            dpF(999f),
            0x7212111A,
            0x3DFFFFFF,
            stroke,
        )

        // 28dp 顶圆角浮岛身份 Sheet
        baseBind.identitySheet.background = UserProfileV3Helper.floatingSheetBackground(this, palette, bgColor)

        // UID 一键复制胶囊
        baseBind.uidCopyPill.background = ripple(
            UserProfileV3Helper.pillDrawable(dpF(8f), color(R.color.v3_surface_2), Color.TRANSPARENT, 0),
            shape(dpF(8f), Color.WHITE),
        )
        baseBind.uidCopyPill.pressScale(0.96f)

        // 语义状态徽标（官方 / Premium / 互相关注 / 好P友 / 社区互关 / 约稿中）
        val officialColors = UserProfileV3Helper.officialPillPalette(palette.isDark)
        baseBind.badgeOfficial.background = UserProfileV3Helper.pillDrawable(
            dpF(999f),
            officialColors.fill,
            officialColors.stroke,
            stroke,
        )
        baseBind.badgeOfficial.setTextColor(officialColors.text)

        val premiumColors = UserProfileV3Helper.premiumPillPalette(palette.isDark)
        baseBind.badgePremiumChip.background = UserProfileV3Helper.pillDrawable(
            dpF(999f),
            premiumColors.fill,
            premiumColors.stroke,
            stroke,
        )
        baseBind.badgePremiumChip.setTextColor(premiumColors.text)

        val accentPill = UserProfileV3Helper.pillDrawable(
            dpF(999f),
            palette.alpha15,
            palette.alpha30,
            stroke,
        )
        baseBind.badgeFollowsYou.background = accentPill
        baseBind.badgeFollowsYou.setTextColor(palette.textAccent)

        baseBind.badgeMypixiv.background = UserProfileV3Helper.pillDrawable(
            dpF(999f),
            color(R.color.v3_surface_2),
            palette.cardHairline,
            stroke,
        )
        baseBind.badgeMypixiv.setTextColor(color(R.color.v3_text_2))

        baseBind.badgeCommunityFollowsYou.background = UserProfileV3Helper.pillDrawable(
            dpF(999f),
            palette.alpha15,
            palette.alpha30,
            stroke,
        )
        baseBind.badgeCommunityFollowsYou.setTextColor(palette.textAccent)

        val reqColors = UserProfileV3Helper.requestPillPalette(palette.isDark)
        baseBind.badgeRequestChip.background = ripple(
            UserProfileV3Helper.pillDrawable(dpF(999f), reqColors.fill, reqColors.stroke, stroke),
            shape(dpF(999f), Color.WHITE),
        )
        baseBind.badgeRequestChip.setTextColor(reqColors.text)
        baseBind.badgeRequestChip.pressScale(0.96f)

        // 屏蔽提示横幅
        val dangerColors = UserProfileV3Helper.dangerBannerPalette(palette.isDark)
        baseBind.mutedBanner.background = UserProfileV3Helper.pillDrawable(
            dpF(16f),
            dangerColors.fill,
            dangerColors.stroke,
            stroke,
        )
        baseBind.mutedBannerText.setTextColor(dangerColors.text)
        val dangerSolid = color(R.color.v3_danger)
        baseBind.mutedUnmuteBtn.background = ripple(
            shape(dpF(999f), dangerSolid),
            shape(dpF(999f), Color.WHITE),
        )
        baseBind.mutedUnmuteBtn.setTextColor(if (palette.isDark) 0xFF2B0F14.toInt() else Color.WHITE)
        baseBind.mutedUnmuteBtn.pressScale(0.96f)

        // 主次操作按钮
        baseBind.follow.background = ripple(palette.pillPrimary(dpF(999f)), shape(dpF(999f), Color.WHITE))
        baseBind.follow.setTextColor(palette.onPrimary)
        baseBind.follow.pressScale(0.96f)

        baseBind.unfollow.background = ripple(
            palette.pillSecondary(dpF(999f), stroke),
            shape(dpF(999f), Color.WHITE),
        )
        baseBind.unfollow.setTextColor(palette.textAccent)
        baseBind.unfollow.pressScale(0.96f)

        baseBind.selfProfileBtn.background = ripple(
            palette.settingsCardBg(dpF(999f), stroke),
            shape(dpF(999f), Color.WHITE),
        )
        baseBind.selfProfileBtn.pressScale(0.96f)

        val sqBg = ripple(palette.settingsCardBg(dpF(14f), stroke), shape(dpF(14f), Color.WHITE))
        baseBind.msgBtn.background = sqBg
        baseBind.msgBtn.imageTintList = ColorStateList.valueOf(color(R.color.v3_text_1))
        baseBind.msgBtnWrap.pressScale(0.94f)
        baseBind.folderBtnWrap.pressScale(0.94f)
        renderFolderButtonState()

        // 4 格对称 Bento 统计卡
        baseBind.metricsBento.background = palette.settingsCardBg(dpF(20f), stroke)

        // 首屏简介微胶囊（展开 / 翻译）
        styleHeaderBioMicroPill(baseBind.headerBioToggle, active = false)
        styleHeaderBioMicroPill(baseBind.headerBioTranslate, active = false)
        baseBind.headerBioToggle.pressScale(0.96f)
        baseBind.headerBioTranslate.pressScale(0.96f)
        val translateDrawable = ContextCompat.getDrawable(this, R.drawable.ic_baseline_translate_24)?.mutate()?.apply {
            setBounds(0, 0, dp(14), dp(14))
            setTint(color(R.color.v3_text_2))
        }
        baseBind.headerBioTranslate.setCompoundDrawablesRelative(translateDrawable, null, null, null)
        baseBind.headerBioTranslate.compoundDrawablePadding = dp(5)

        // 去胶囊排印下划线 Tab 栏 + 底缘 1px 轻分割线
        baseBind.tabLayout.setSelectedTabIndicatorColor(palette.textAccent)
        baseBind.tabLayout.tabRippleColor = ColorStateList.valueOf(palette.alpha15)
        val tabBorder = android.graphics.drawable.LayerDrawable(
            arrayOf(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(palette.cardHairline)
                },
            ),
        ).apply {
            setLayerGravity(0, Gravity.BOTTOM)
            setLayerHeight(0, stroke)
        }
        baseBind.tabLayout.background = tabBorder
        baseBind.profileSkeleton.setSelfProfile(userId == SessionManager.loggedInUid)
    }

    private fun styleHeaderBioMicroPill(view: TextView, active: Boolean) {
        val fill = if (active) palette.alpha20 else color(R.color.v3_surface_2)
        val strokeColor = if (active) palette.alpha30 else Color.TRANSPARENT
        val textColor = if (active) palette.textAccent else color(R.color.v3_text_2)
        val pill = UserProfileV3Helper.pillDrawable(dpF(999f), fill, strokeColor, if (active) hairlinePx() else 0)
        view.background = ZeroPaddingInsetDrawable(
            ripple(pill, shape(dpF(999f), Color.WHITE)),
            0,
            dp(4),
            0,
            dp(4),
        )
        view.setTextColor(textColor)
        view.compoundDrawablesRelative[0]?.mutate()?.setTint(textColor)
    }

    private fun setupHeaderInteractions() {
        baseBind.navBackBtn.setOnClickListener { finish() }
        baseBind.navBackBtn.pressScale(0.92f)
        baseBind.searchTagAction.pressScale(0.92f)
        baseBind.moreAction.pressScale(0.92f)

        baseBind.searchTagAction.setOnClickListener {
            val profile = mUserViewModel.user.value?.profile
            val activeName = baseBind.viewPager.currentItem
                .takeIf { it in tabKinds.indices }
                ?.let { tabKinds[it].name }
            val category = UserProfileV3Helper.pickTagSearchCategory(
                activeTabName = activeName,
                totalIllusts = profile?.total_illusts ?: 0,
                totalManga = profile?.total_manga ?: 0,
                totalNovels = profile?.total_novels ?: 0,
            )
            UserTagSearchSheet.show(supportFragmentManager, userId, category)
        }

        baseBind.uidCopyPill.setOnClickListener { v ->
            WitHaptics.tick(v)
            Common.copy(mContext, userId.toString())
        }

        baseBind.badgeRequestChip.setOnClickListener {
            switchToTab(TabKind.REQUEST)
        }

        baseBind.selfProfileBtn.setOnClickListener {
            switchToTab(TabKind.INFO)
        }

        baseBind.folderBtnWrap.setOnClickListener {
            openArtistFolderPicker()
        }

        baseBind.mutedUnmuteBtn.setOnClickListener { v ->
            val user = mUserViewModel.user.value?.user ?: return@setOnClickListener
            WitHaptics.tick(v)
            JavaAsync.appScope.launch(DbCallTracker.pageContextElement(this@UserActivityV3)) {
                try {
                    LocalRuleDb.execute { PixivOperate.unMuteUser(user) }
                    mUserViewModel.isUserMuted.postValue(false)
                    mUserViewModel.refreshEvent.postValue(Event(100, 0L))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Timber.w(e, "UserActivityV3 unmute from banner failed")
                }
            }
        }

        baseBind.headerBioToggle.setOnClickListener {
            headerBioExpanded = !headerBioExpanded
            applyHeaderBioCollapseState()
        }

        baseBind.headerBioTranslate.setOnClickListener {
            onHeaderBioTranslateClick()
        }
    }

    private fun openArtistFolderPicker() {
        val data = mUserViewModel.user.value ?: return
        if (userId == SessionManager.loggedInUid || SessionManager.loggedInUid <= 0L || data.user.id <= 0L) return
        ceui.pixiv.ui.folder.showItemFolderPickerSheet(
            context = this,
            lifecycleScope = lifecycleScope,
            repository = folderRepository,
            snapshot = ceui.pixiv.db.folder.FolderItemSnapshot.fromArtist(
                artistId = data.user.id,
                name = data.user.name.orEmpty(),
                account = data.user.account.orEmpty(),
                avatarUrl = data.user.profile_image_urls?.medium.orEmpty(),
            ),
        )
    }

    private fun renderFolderButtonState() {
        if (!::palette.isInitialized) return
        val stroke = hairlinePx()
        val hasFolders = artistFolderCount > 0
        val btnBg = if (hasFolders) {
            UserProfileV3Helper.pillDrawable(dpF(14f), palette.alpha15, palette.alpha30, stroke)
        } else {
            palette.settingsCardBg(dpF(14f), stroke)
        }
        baseBind.folderBtn.background = ripple(btnBg, shape(dpF(14f), Color.WHITE))
        baseBind.folderBtn.imageTintList = ColorStateList.valueOf(
            if (hasFolders) palette.textAccent else color(R.color.v3_text_1),
        )

        baseBind.folderCountBadge.isVisible = hasFolders
        if (hasFolders) {
            baseBind.folderCountBadge.text = if (artistFolderCount > 99) "99+" else artistFolderCount.toString()
            baseBind.folderCountBadge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(palette.primary)
                setStroke(dp(2), color(R.color.v3_bg))
            }
            baseBind.folderCountBadge.setTextColor(palette.onPrimary)
        }
    }

    private fun renderMutedBanner(isMuted: Boolean) {
        val isSelf = userId == SessionManager.loggedInUid
        baseBind.mutedBanner.isVisible = isMuted && !isSelf
    }

    private fun applyTopBarVisualStyle(overHero: Boolean) {
        if (topBarOverHero == overHero) return
        topBarOverHero = overHero
        val stroke = hairlinePx()
        if (overHero) {
            val pillFill = 0x7212111A
            val pillStroke = 0x3DFFFFFF
            baseBind.navBackPill.background = UserProfileV3Helper.pillDrawable(dpF(999f), pillFill, pillStroke, stroke)
            baseBind.searchTagPill.background = UserProfileV3Helper.pillDrawable(dpF(999f), pillFill, pillStroke, stroke)
            baseBind.morePill.background = UserProfileV3Helper.pillDrawable(dpF(999f), pillFill, pillStroke, stroke)
            val whiteTint = ColorStateList.valueOf(Color.WHITE)
            baseBind.navBackIcon.imageTintList = whiteTint
            baseBind.searchTagIcon.imageTintList = whiteTint
            baseBind.moreIcon.imageTintList = whiteTint
        } else {
            val rippleBg = { ripple(null, shape(dpF(999f), Color.WHITE)) }
            baseBind.navBackPill.background = rippleBg()
            baseBind.searchTagPill.background = rippleBg()
            baseBind.morePill.background = rippleBg()
            val fgTint = ColorStateList.valueOf(color(R.color.v3_text_1))
            baseBind.navBackIcon.imageTintList = fgTint
            baseBind.searchTagIcon.imageTintList = fgTint
            baseBind.moreIcon.imageTintList = fgTint
        }
        WindowInsetsControllerCompat(window, baseBind.root).isAppearanceLightStatusBars =
            if (overHero) false else !palette.isDark
    }

    private fun isLiveGlassEnabled(): Boolean =
        WitLiquidGlassQuality.fromOrdinal(Shaft.sSettings.liquidGlassQuality).isLiveEnabled

    private fun syncGlassQuality() {
        val quality = WitLiquidGlassQuality.fromOrdinal(Shaft.sSettings.liquidGlassQuality)
        baseBind.glassHost.quality = quality
        baseBind.topScrollEdge.quality = quality
        intrudingBehavior?.syncPosition(baseBind.userCoordinator, baseBind.viewPager)
    }

    private fun effectiveToolbarHeightPx(): Int {
        val measured = baseBind.toolbar.height
        return if (measured > 0) {
            measured
        } else {
            SystemBarMetrics.statusBarHeight(this) + dp(52)
        }
    }

    private fun effectiveTabHeightPx(): Int {
        val measured = baseBind.tabLayout.height
        return if (measured > 0) measured else dp(46)
    }

    private fun effectivePinnedSpacerHeightPx(): Int {
        val spacerToolbarH = baseBind.toolbarSpacer.height
        val spacerTabH = baseBind.tabSpacer.height
        return if (spacerToolbarH > 0 && spacerTabH > 0) {
            spacerToolbarH + spacerTabH
        } else {
            effectiveToolbarHeightPx() + effectiveTabHeightPx()
        }
    }

    private fun syncTopChromeMetrics() {
        val toolbarH = effectiveToolbarHeightPx()
        val tabH = effectiveTabHeightPx()
        val totalPinned = toolbarH + tabH
        baseBind.topScrollEdge.anchorHeightPx = totalPinned
        if (pinnedTopChromeHeightPx != totalPinned) {
            pinnedTopChromeHeightPx = totalPinned
            for (fragment in supportFragmentManager.fragments) {
                if (fragment.parentFragment == null) {
                    applyTopInsetToTabFragment(fragment, totalPinned)
                }
            }
        }
        syncAppBarCollapse(lastAppBarOffset)
        intrudingBehavior?.syncPosition(baseBind.userCoordinator, baseBind.viewPager)
    }

    private fun applyTopInsetToTabFragment(fragment: Fragment, topInsetPx: Int) {
        when (fragment) {
            is UserV3TopInsetConsumer -> fragment.setUserTopInset(topInsetPx)
            is FeedFragment -> fragment.setTopContentInset(topInsetPx)
        }
    }

    private fun syncAppBarCollapse(verticalOffset: Int) {
        lastAppBarOffset = verticalOffset
        baseBind.refreshLayout.isEnabled = verticalOffset >= 0
        val collapseRange = baseBind.appBar.totalScrollRange
        val absOffset = kotlin.math.abs(verticalOffset)
        val progress = if (collapseRange > 0) {
            (absOffset.toFloat() / collapseRange.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        // 吸顶迷你身份栏在折叠中后段丝滑淡入，隐藏时禁点击避免误触
        val miniAlpha = ((progress - 0.48f) / 0.36f).coerceIn(0f, 1f)
        baseBind.toolbarMiniIdentity.alpha = miniAlpha
        val miniInteractive = miniAlpha > 0.35f
        baseBind.toolbarMiniFollow.isClickable = miniInteractive
        baseBind.toolbarMiniFollow.isFocusable = miniInteractive

        // 收起末段淡出整个身份头，避免残留在毛玻璃后方
        baseBind.identityContainer.alpha = if (progress <= 0.72f) {
            1f
        } else {
            (1f - (progress - 0.72f) / 0.28f).coerceIn(0f, 1f)
        }

        val toolbarH = effectiveToolbarHeightPx()
        val tabH = effectiveTabHeightPx()
        val appBarBottom = baseBind.appBar.bottom.takeIf { it > 0 } ?: (toolbarH + tabH)
        val tabTop = (appBarBottom - tabH).coerceAtLeast(toolbarH)
        baseBind.tabLayout.translationY = tabTop.toFloat()

        // 顶部均匀毛玻璃实顶栏：静止看 Banner 时 alpha=0，上滑进入浮岛区后平滑渐显
        val edge = baseBind.topScrollEdge
        val fadeStart = dp(44).toFloat()
        val fadeRange = dp(56).coerceAtLeast(1).toFloat()
        val targetAlpha = ((absOffset.toFloat() - fadeStart) / fadeRange).coerceIn(0f, 1f)
        val wasZero = edge.alpha <= 0f
        if (kotlin.math.abs(edge.alpha - targetAlpha) > 0.004f) {
            edge.alpha = targetAlpha
            if (wasZero != (targetAlpha <= 0f)) {
                baseBind.glassHost.invalidate()
            }
        }
        val tabPinned = tabTop <= toolbarH
        edge.visualAnchorHeightPx = if (tabPinned) toolbarH + tabH else toolbarH
        edge.hairlineAlpha = if (tabPinned) {
            1f
        } else {
            val hairlineFadeRange = dp(24).coerceAtLeast(1).toFloat()
            ((tabTop - toolbarH).toFloat() / hairlineFadeRange).coerceIn(0f, 1f)
        }

        applyTopBarVisualStyle(overHero = targetAlpha < 0.55f)
    }

    private class IntrudingScrollingBehavior(
        private val pinnedHeightProvider: () -> Int,
        private val allowIntrudeProvider: () -> Boolean,
    ) : CoordinatorLayout.Behavior<View>() {
        private val clipRect = Rect()

        override fun layoutDependsOn(
            parent: CoordinatorLayout,
            child: View,
            dependency: View,
        ): Boolean = dependency is AppBarLayout

        override fun onLayoutChild(
            parent: CoordinatorLayout,
            child: View,
            layoutDirection: Int,
        ): Boolean {
            parent.onLayoutChild(child, layoutDirection)
            syncPosition(parent, child)
            return true
        }

        override fun onDependentViewChanged(
            parent: CoordinatorLayout,
            child: View,
            dependency: View,
        ): Boolean {
            syncPosition(parent, child)
            return false
        }

        fun syncPosition(parent: CoordinatorLayout, child: View) {
            val appBar = parent.getDependencies(child).firstOrNull { it is AppBarLayout } as? AppBarLayout
                ?: return
            val pinned = pinnedHeightProvider().coerceAtLeast(0)
            val targetTranslationY = (appBar.bottom - pinned).coerceAtLeast(0).toFloat()
            if (child.translationY != targetTranslationY) {
                child.translationY = targetTranslationY
            }
            val shouldClipBelowPinned = !allowIntrudeProvider() || targetTranslationY > 0.5f
            if (shouldClipBelowPinned && child.width > 0 && child.height > 0) {
                val clipTop = pinned.coerceAtMost(child.height)
                if (clipRect.top != clipTop ||
                    clipRect.right != child.width ||
                    clipRect.bottom != child.height ||
                    child.clipBounds == null
                ) {
                    clipRect.set(0, clipTop, child.width, child.height)
                    child.clipBounds = clipRect
                }
            } else if (child.clipBounds != null) {
                child.clipBounds = null
            }
        }
    }

    private fun setupRefresh() {
        baseBind.refreshLayout.applyV3RefreshTheme()
        var appliedToolbarHeight = -1
        baseBind.toolbar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val start = v.height
            if (start <= 0 || start == appliedToolbarHeight) return@addOnLayoutChangeListener
            appliedToolbarHeight = start
            if (baseBind.toolbarSpacer.layoutParams.height != start) {
                baseBind.toolbarSpacer.updateLayoutParams<ViewGroup.LayoutParams> { height = start }
            }
            if (baseBind.toolbarLayout.minimumHeight != start) {
                baseBind.toolbarLayout.minimumHeight = start
            }
            baseBind.refreshLayout.setProgressViewOffset(
                false,
                start,
                start + DensityUtil.dp2px(64f),
            )
            syncTopChromeMetrics()
        }
        baseBind.refreshLayout.setOnRefreshListener { refreshUserDetail() }
    }

    private fun refreshUserDetail() {
        lifecycleScope.launch {
            try {
                val userResponse = withContext(Dispatchers.IO) { Client.appApi.getUserDetailV2(userId) }
                ObjectPool.updateUser(userResponse.user)
                mUserViewModel.novelBannerFetched = false
                mUserViewModel.novelBannerNovel = null
                mUserViewModel.user.value = userResponse
                writeBackSelfProfile(userResponse)
                followingArtistPassiveCache.recordUserDetail(userResponse)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorCtrl.handleError(e)
            } finally {
                baseBind.refreshLayout.isRefreshing = false
            }
        }
        loadUserCommunitySummary(force = true)
    }

    private fun writeBackSelfProfile(userResponse: UserDetailResponse) {
        if (userId != SessionManager.loggedInUid) return
        SessionManager.ingestFreshUser(userResponse.user, userId)
    }

    override fun initData() {
        val alreadyLoaded = mUserViewModel.user.value != null
        baseBind.profileSkeleton.isVisible = !alreadyLoaded
        baseBind.profileSkeleton.alpha = 1f
        lifecycleScope.launch {
            try {
                val userResponse = withContext(Dispatchers.IO) { Client.appApi.getUserDetailV2(userId) }
                ObjectPool.updateUser(userResponse.user)
                mUserViewModel.user.value = userResponse
                writeBackSelfProfile(userResponse)
                followingArtistPassiveCache.recordUserDetail(userResponse)
                runCatching {
                    entityWrapper.visitUser(this@UserActivityV3, userResponse.user)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val archived = if (ceui.pixiv.utils.CorpusArchiveFallback.isEligibleError(e)) {
                    ceui.pixiv.utils.CorpusArchiveFallback.fetchArchivedArtistDetail(userId)
                } else {
                    null
                }
                if (archived != null) {
                    ObjectPool.updateUser(archived.user)
                    mUserViewModel.user.value = archived
                    Common.showToast(getString(R.string.corpus_archive_artist_recovered))
                } else {
                    ErrorCtrl.handleError(e)
                    buildAllTabs(
                        hasIllust = true,
                        hasManga = false,
                        hasMangaSeries = false,
                        hasNovel = false,
                        hasNovelSeries = false,
                        hasRequest = false,
                    )
                }
            } finally {
                dismissProfileSkeleton()
            }
        }
        lifecycleScope.launch {
            try {
                val followDetail = withContext(Dispatchers.IO) { Client.appApi.getFollowDetail(userId) }
                FollowVisibility.writeRemote(userId, followRestrictOf(followDetail))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorCtrl.handleError(e)
            }
        }
        lifecycleScope.launch {
            try {
                val resp = Client.webApi.getWebUserDetail(userId)
                resp.body?.let {
                    mUserViewModel.webUserDetail.value = it
                    followingArtistPassiveCache.recordWebUserDetail(userId, it)
                }
            } catch (e: Exception) {
                Timber.d(e, "Web user detail fetch failed for user=$userId")
            }
        }
        loadUserCommunitySummary()
    }

    private fun loadUserCommunitySummary(force: Boolean = false) {
        if (ceui.lisa.BuildConfig.IS_LITE || !SessionManager.isLoggedIn || userId <= 0L) return
        lifecycleScope.launch {
            seenFollowRevision = communityCenter.followRevision.value
            val summary = communityCenter.loadUserCommunity(userId, force = force) ?: return@launch
            communitySummary = summary
            applyCommunitySummary(summary)
        }
    }

    private fun applyCommunitySummary(summary: ceui.pixiv.community.UserCommunitySummary) {
        val isSelf = userId == SessionManager.loggedInUid
        updateTabCount(TabKind.ARTLIST, summary.artlistCount)
        updateTabCount(TabKind.PLAZA, summary.plazaPostCount)
        renderCommunityHeader(summary)

        if (tabKinds.isNotEmpty()) {
            insertCommunityTabsIfNeeded(summary, isSelf)
            refreshTabTitles()
            maybeFocusCommunityTab(summary)
        }
    }

    private fun insertCommunityTabsIfNeeded(
        summary: ceui.pixiv.community.UserCommunitySummary,
        isSelf: Boolean,
    ) {
        val showArtlist = summary.artlistCount > 0 || isSelf
        val showPlaza = summary.plazaPostCount > 0 || isSelf
        val collectionIdx = tabKinds.indexOf(TabKind.COLLECTION)
        if (collectionIdx < 0) return
        var insertAt = collectionIdx + 1
        if (showArtlist) {
            if (!tabKinds.contains(TabKind.ARTLIST)) {
                ensureConditionalTab(TabKind.ARTLIST, insertAt)
            }
            insertAt = tabKinds.indexOf(TabKind.ARTLIST) + 1
        }
        if (showPlaza && !tabKinds.contains(TabKind.PLAZA)) {
            ensureConditionalTab(TabKind.PLAZA, insertAt)
        }
    }

    private fun maybeFocusCommunityTab(summary: ceui.pixiv.community.UserCommunitySummary) {
        if (userInteractedWithTabs || autoSelectedCommunityTab) return
        val profile = mUserViewModel.user.value?.profile ?: return
        val hasPixivWorks =
            profile.total_illusts > 0 || profile.total_manga > 0 || profile.total_novels > 0
        if (hasPixivWorks) return
        val preferred = when {
            summary.artlistCount > 0 -> TabKind.ARTLIST
            summary.plazaPostCount > 0 -> TabKind.PLAZA
            else -> return
        }
        val index = tabKinds.indexOf(preferred)
        if (index >= 0 && baseBind.viewPager.currentItem != index) {
            autoSelectedCommunityTab = true
            runProgrammaticTabChange { baseBind.viewPager.setCurrentItem(index, false) }
        }
    }

    private inline fun runProgrammaticTabChange(block: () -> Unit) {
        val prev = programmaticTabSwitch
        programmaticTabSwitch = true
        try {
            block()
        } finally {
            programmaticTabSwitch = prev
        }
    }

    private fun renderCommunityHeader(summary: ceui.pixiv.community.UserCommunitySummary) {
        val isSelf = userId == SessionManager.loggedInUid
        if (!isSelf && summary.followedBy) {
            baseBind.badgeCommunityFollowsYou.isVisible = true
            baseBind.badgeCommunityFollowsYou.setText(
                if (summary.following) {
                    R.string.community_mutual_followed
                } else {
                    R.string.community_follows_you_badge
                },
            )
        } else {
            baseBind.badgeCommunityFollowsYou.isVisible = false
        }
        syncBadgesRowVisibility()
        mUserViewModel.user.value?.let { renderBentoMetrics(it) }
    }

    private fun syncBadgesRowVisibility() {
        baseBind.badgesRow.isVisible =
            baseBind.badgePremiumChip.isVisible ||
            baseBind.badgeFollowsYou.isVisible ||
            baseBind.badgeMypixiv.isVisible ||
            baseBind.badgeCommunityFollowsYou.isVisible ||
            baseBind.badgeRequestChip.isVisible
    }

    override fun hideStatusBar(): Boolean = true

    private fun setupViewPager() {
        pagerAdapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = tabKinds.size

            override fun createFragment(position: Int): Fragment = when (tabKinds[position]) {
                TabKind.ILLUST ->
                    UserV3WorkTabFragment.newInstance(userId, UserTagSearchSheet.CATEGORY_ILLUSTS)
                TabKind.MANGA ->
                    UserV3WorkTabFragment.newInstance(userId, UserTagSearchSheet.CATEGORY_MANGA)
                TabKind.MANGA_SERIES -> ceui.pixiv.ui.user.UserMangaSeriesFeedFragment.newInstance(userId, false)
                TabKind.NOVEL ->
                    UserV3WorkTabFragment.newInstance(userId, UserTagSearchSheet.CATEGORY_NOVELS)
                TabKind.NOVEL_SERIES -> ceui.pixiv.ui.user.UserNovelSeriesFeedFragment.newInstance(userId, false)
                TabKind.COLLECTION -> UserV3CollectionFragment.newInstance(userId)
                TabKind.ARTLIST -> ceui.pixiv.ui.user.UserCommunityArtlistsFragment.newInstance(userId)
                TabKind.PLAZA -> ceui.pixiv.ui.user.UserCommunityPlazaFragment.newInstance(userId)
                TabKind.REQUEST -> ceui.pixiv.ui.user.RequestPlanFeedFragment.newInstance(userId)
                TabKind.INFO -> UserV3InfoFragment()
            }

            override fun getItemId(position: Int): Long = tabKinds[position].ordinal.toLong()

            override fun containsItem(itemId: Long): Boolean =
                tabKinds.any { it.ordinal.toLong() == itemId }
        }
        baseBind.viewPager.adapter = pagerAdapter

        runProgrammaticTabChange {
            TabLayoutMediator(baseBind.tabLayout, baseBind.viewPager) { tab, position ->
                tab.text = tabTitle(tabKinds[position], selected = position == baseBind.viewPager.currentItem)
            }.attach()
        }
        baseBind.viewPager.registerOnPageChangeCallback(object : androidx.viewpager2.widget.ViewPager2.OnPageChangeCallback() {
            override fun onPageScrollStateChanged(state: Int) {
                if (state == androidx.viewpager2.widget.ViewPager2.SCROLL_STATE_DRAGGING) {
                    userInteractedWithTabs = true
                }
            }
        })
        baseBind.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                if (tab != null) {
                    if (!programmaticTabSwitch) {
                        userInteractedWithTabs = true
                    }
                    tabKinds.getOrNull(tab.position)?.let { kind ->
                        tab.text = tabTitle(kind, selected = true)
                    }
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {
                if (tab != null) {
                    tabKinds.getOrNull(tab.position)?.let { kind ->
                        tab.text = tabTitle(kind, selected = false)
                    }
                }
            }

            override fun onTabReselected(tab: TabLayout.Tab?) {
                if (tab == null) return
                val pos = tab.position
                val itemId = tabKinds.getOrNull(pos)?.ordinal?.toLong() ?: return
                val frag = supportFragmentManager.findFragmentByTag("f$itemId")
                when (frag) {
                    is FeedFragment -> frag.scrollToTop()
                    else -> {
                        frag?.view?.findViewById<RecyclerView?>(ceui.pixiv.feeds.R.id.feed_list_view)
                            ?.smoothScrollToPosition(0)
                    }
                }
            }
        })
    }

    private fun switchToTab(kind: TabKind, collapseHeader: Boolean = false) {
        val idx = tabKinds.indexOf(kind)
        if (idx >= 0) {
            userInteractedWithTabs = true
            baseBind.viewPager.setCurrentItem(idx, true)
            if (collapseHeader) {
                baseBind.appBar.setExpanded(false, true)
            }
        }
    }

    private fun dismissProfileSkeleton() {
        val skeleton = baseBind.profileSkeleton
        if (!skeleton.isVisible) return
        skeleton.animate().cancel()
        if (motionEnabled()) {
            skeleton.animate()
                .alpha(0f)
                .setDuration(180L)
                .withEndAction {
                    skeleton.isVisible = false
                    skeleton.alpha = 1f
                }
                .start()
        } else {
            skeleton.isVisible = false
            skeleton.alpha = 1f
        }
    }

    private fun tabTitle(kind: TabKind, selected: Boolean): CharSequence {
        val base = when (kind) {
            TabKind.ILLUST -> getString(R.string.string_246)
            TabKind.MANGA -> getString(R.string.string_233)
            TabKind.MANGA_SERIES -> getString(R.string.string_230)
            TabKind.NOVEL -> getString(R.string.string_237)
            TabKind.NOVEL_SERIES -> getString(R.string.string_257)
            TabKind.COLLECTION -> getString(R.string.v3_label_bookmarks)
            TabKind.ARTLIST -> getString(R.string.artlist_title)
            TabKind.PLAZA -> getString(R.string.plaza_title)
            TabKind.REQUEST -> getString(R.string.request_tab_title)
            TabKind.INFO -> getString(R.string.v3_label_profile_details)
        }
        val count = tabCounts[kind]
        return SpannableStringBuilder(base).apply {
            if (selected) {
                setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0,
                    base.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            if (count != null) {
                append(" ")
                val start = length
                append(UserProfileV3Helper.formatCompactShort(count))
                setSpan(RelativeSizeSpan(0.84f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(
                    ForegroundColorSpan(if (selected) palette.textAccent else color(R.color.v3_text_2)),
                    start,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }

    private fun refreshTabTitles() {
        val selectedPos = baseBind.tabLayout.selectedTabPosition.coerceAtLeast(0)
        for (i in tabKinds.indices) {
            baseBind.tabLayout.getTabAt(i)?.text = tabTitle(tabKinds[i], selected = i == selectedPos)
        }
    }

    private fun updateTabCount(kind: TabKind, count: Int) {
        if (count > 0) tabCounts[kind] = count else tabCounts.remove(kind)
    }

    private fun buildAllTabs(
        hasIllust: Boolean,
        hasManga: Boolean,
        hasMangaSeries: Boolean,
        hasNovel: Boolean,
        hasNovelSeries: Boolean,
        hasRequest: Boolean,
    ) {
        if (tabKinds.isNotEmpty()) return
        if (hasIllust) tabKinds.add(TabKind.ILLUST)
        if (hasManga) tabKinds.add(TabKind.MANGA)
        if (hasMangaSeries) tabKinds.add(TabKind.MANGA_SERIES)
        if (hasNovel) tabKinds.add(TabKind.NOVEL)
        if (hasNovelSeries) tabKinds.add(TabKind.NOVEL_SERIES)
        tabKinds.add(TabKind.COLLECTION)
        val summary = communitySummary
        if (!ceui.lisa.BuildConfig.IS_LITE && summary != null) {
            val isSelf = userId == SessionManager.loggedInUid
            if (summary.artlistCount > 0 || isSelf) tabKinds.add(TabKind.ARTLIST)
            if (summary.plazaPostCount > 0 || isSelf) tabKinds.add(TabKind.PLAZA)
        }
        if (hasRequest) tabKinds.add(TabKind.REQUEST)
        tabKinds.add(TabKind.INFO)
        runProgrammaticTabChange { pagerAdapter?.notifyItemRangeInserted(0, tabKinds.size) }
    }

    private fun ensureConditionalTab(kind: TabKind, insertIndex: Int) {
        if (tabKinds.contains(kind) || insertIndex < 0 || insertIndex > tabKinds.size) return
        val currentId = baseBind.viewPager.currentItem
            .takeIf { it in tabKinds.indices }
            ?.let { tabKinds[it].ordinal.toLong() }
        tabKinds.add(insertIndex, kind)
        runProgrammaticTabChange {
            pagerAdapter?.notifyItemInserted(insertIndex)
            if (currentId != null) {
                val restored = tabKinds.indexOfFirst { it.ordinal.toLong() == currentId }
                if (restored >= 0 && restored != baseBind.viewPager.currentItem) {
                    baseBind.viewPager.setCurrentItem(restored, false)
                }
            }
        }
    }

    private fun updateFollowState(user: User) {
        val isSelf = userId == SessionManager.loggedInUid
        if (isSelf) {
            baseBind.follow.isVisible = false
            baseBind.unfollow.isVisible = false
            baseBind.selfProfileBtn.isVisible = true
            baseBind.toolbarMiniFollow.isVisible = false
            return
        }
        baseBind.selfProfileBtn.isVisible = false
        val followed = user.is_followed == true
        if (followed) {
            val label = getString(followedLabelRes(userId))
            baseBind.follow.isVisible = false
            baseBind.unfollow.isVisible = true
            baseBind.unfollow.text = label
            baseBind.unfollow.setOnClick {
                playToggleHaptic(it, false)
                unfollowUser(it, userId)
            }
            baseBind.unfollow.setOnLongClickListener {
                WitHaptics.prepareLongClick(it)
                PixivActions.switchFollowVisibility(userId)
                true
            }
            bindMiniFollowButton(followed = true, label = label)
        } else {
            val label = getString(R.string.follow)
            baseBind.unfollow.isVisible = false
            baseBind.follow.isVisible = true
            baseBind.follow.text = label
            baseBind.follow.setOnClick {
                playToggleHaptic(it, true)
                followUser(it, userId, PixivActions.defaultFollowRestrict())
            }
            baseBind.follow.setOnLongClickListener {
                WitHaptics.prepareLongClick(it)
                followUser(it as ProgressTextButton, userId, Params.TYPE_PRIVATE)
                true
            }
            bindMiniFollowButton(followed = false, label = label)
        }
    }

    private fun bindMiniFollowButton(followed: Boolean, label: String) {
        val btn = baseBind.toolbarMiniFollow
        btn.isVisible = true
        btn.text = label
        val fill = if (followed) {
            palette.pillSecondary(dpF(999f), hairlinePx())
        } else {
            palette.pillPrimary(dpF(999f))
        }
        btn.background = ZeroPaddingInsetDrawable(
            ripple(fill, shape(dpF(999f), Color.WHITE)),
            0,
            dp(4),
            0,
            dp(4),
        )
        btn.setTextColor(if (followed) palette.textAccent else palette.onPrimary)
        btn.setOnClickListener { v ->
            if (baseBind.toolbarMiniIdentity.alpha <= 0.35f) return@setOnClickListener
            if (followed) {
                playToggleHaptic(v, false)
                PixivActions.setUserFollow(userId = userId, follow = false)
            } else {
                playToggleHaptic(v, true)
                PixivActions.setUserFollow(
                    userId = userId,
                    follow = true,
                    restrict = PixivActions.defaultFollowRestrict(),
                )
            }
        }
        btn.setOnLongClickListener { v ->
            if (baseBind.toolbarMiniIdentity.alpha <= 0.35f) return@setOnLongClickListener false
            WitHaptics.prepareLongClick(v)
            if (followed) {
                PixivActions.switchFollowVisibility(userId)
            } else {
                PixivActions.setUserFollow(userId = userId, follow = true, restrict = Params.TYPE_PRIVATE)
            }
            true
        }
    }

    private fun displayUser(data: UserDetailResponse) {
        val isSelf = userId == SessionManager.loggedInUid
        val profile = data.profile
        val user = data.user

        updateTabCount(TabKind.ILLUST, profile.total_illusts)
        updateTabCount(TabKind.MANGA, profile.total_manga)
        updateTabCount(TabKind.MANGA_SERIES, profile.total_illust_series)
        updateTabCount(TabKind.NOVEL, profile.total_novels)
        updateTabCount(TabKind.NOVEL_SERIES, profile.total_novel_series)
        updateTabCount(TabKind.COLLECTION, profile.total_illust_bookmarks_public)

        val isNovelistOnly =
            profile.total_illusts == 0 && profile.total_manga == 0 && profile.total_novels > 0
        val isAcceptRequest = user.is_accept_request == true

        if (tabKinds.isEmpty()) {
            buildAllTabs(
                hasIllust = !isNovelistOnly,
                hasManga = profile.total_manga > 0,
                hasMangaSeries = profile.total_illust_series > 0,
                hasNovel = profile.total_novels > 0,
                hasNovelSeries = profile.total_novel_series > 0,
                hasRequest = isAcceptRequest,
            )
            communitySummary?.let { maybeFocusCommunityTab(it) }
        } else {
            if (profile.total_manga > 0) ensureConditionalTab(TabKind.MANGA, 1)
            if (profile.total_illust_series > 0) {
                val mangaIndex = tabKinds.indexOf(TabKind.MANGA)
                ensureConditionalTab(
                    TabKind.MANGA_SERIES,
                    if (mangaIndex >= 0) mangaIndex + 1 else tabKinds.indexOf(TabKind.COLLECTION),
                )
            }
            if (profile.total_novels > 0) {
                ensureConditionalTab(TabKind.NOVEL, tabKinds.indexOf(TabKind.COLLECTION))
            }
            if (profile.total_novel_series > 0) {
                ensureConditionalTab(TabKind.NOVEL_SERIES, tabKinds.indexOf(TabKind.COLLECTION))
            }
            communitySummary?.let {
                insertCommunityTabsIfNeeded(it, isSelf)
                maybeFocusCommunityTab(it)
            }
            if (isAcceptRequest) {
                ensureConditionalTab(TabKind.REQUEST, tabKinds.indexOf(TabKind.INFO))
            }
        }
        refreshTabTitles()

        // Top-right artist tag search button visible whenever artist has works
        val hasAnyWorks = profile.total_illusts > 0 || profile.total_manga > 0 || profile.total_novels > 0
        baseBind.searchTagAction.isVisible = hasAnyWorks

        // Banner
        val bannerUrl = profile.background_image_url
        if (!bannerUrl.isNullOrEmpty()) {
            baseBind.bannerNovelBadge.isVisible = false
            showBanner(bannerUrl) { openImageDetail(bannerUrl, "user_${user.id}_profile_banner") }
        } else if (isNovelistOnly) {
            val picked = mUserViewModel.novelBannerNovel
            when {
                picked != null -> bindNovelCoverBanner(picked)
                !mUserViewModel.novelBannerFetched -> loadNovelCoverBanner()
            }
        } else {
            baseBind.bannerNovelBadge.isVisible = false
        }

        // Avatar + Toolbar mini avatar
        val headModel = GlideUtil.getHead(user)
        Glide.with(mContext).load(headModel).into(baseBind.userAvatar)
        Glide.with(mContext).load(headModel).into(baseBind.toolbarMiniAvatar)
        val avatarUrl = user.profile_image_urls?.findMaxSizeUrl()
        if (!avatarUrl.isNullOrEmpty()) {
            baseBind.avatarWrap.setOnClickListener {
                openImageDetail(avatarUrl, "user_${user.id}_avatar")
            }
        }

        // Premium ring + badge + chip
        val isPremium = user.is_premium == true
        baseBind.premiumRing.isVisible = isPremium
        baseBind.premiumBadge.isVisible = isPremium
        baseBind.badgePremiumChip.isVisible = isPremium
        if (user.isOfficial()) {
            baseBind.badgeOfficial.isVisible = true
        }
        baseBind.badgeRequestChip.isVisible = isAcceptRequest
        syncBadgesRowVisibility()

        // Name, handle, UID
        baseBind.userName.text = user.name
        baseBind.userHandle.text = "@${user.account}"
        baseBind.userUidText.text = getString(R.string.user_v3_uid_format, user.id)
        baseBind.toolbarTitle.text = user.name

        baseBind.userName.setOnClickListener { Common.copy(mContext, user.id.toString()) }
        baseBind.userName.setOnLongClickListener {
            WitHaptics.prepareLongClick(it)
            Common.copy(mContext, user.name)
            true
        }

        // Action row visibility
        if (isSelf) {
            baseBind.follow.isVisible = false
            baseBind.unfollow.isVisible = false
            baseBind.selfProfileBtn.isVisible = true
            baseBind.folderBtnWrap.isVisible = false
            baseBind.msgBtnWrap.isVisible = false
            baseBind.toolbarMiniFollow.isVisible = false
        } else {
            baseBind.selfProfileBtn.isVisible = false
            baseBind.folderBtnWrap.isVisible = SessionManager.loggedInUid > 0L && user.id > 0L
        }

        // More menu
        baseBind.moreAction.isVisible = true
        baseBind.moreAction.setOnClickListener { showMoreMenu(data, isSelf) }

        // 4 格对称 Bento 统计条
        renderBentoMetrics(data)

        // 首屏简介 + 外链快条（WebUserDetail 到达后会用 commentHtml 与更多外链覆写补全）
        if (mUserViewModel.webUserDetail.value?.commentHtml.isNullOrEmpty() && !TextUtils.isEmpty(user.comment)) {
            bindHeaderBio(formatWebLinks(user.comment))
        }
        renderHeaderSocialIcons()
    }

    private fun renderBentoMetrics(data: UserDetailResponse) {
        val isSelf = userId == SessionManager.loggedInUid
        val profile = data.profile
        val totalWorks = profile.total_illusts + profile.total_manga + profile.total_novels
        val metrics = UserProfileV3Helper.buildBentoMetrics(
            isSelf = isSelf,
            totalWorks = totalWorks,
            totalFollowing = profile.total_follow_users,
            totalMypixiv = profile.total_mypixiv_users,
            totalPublicBookmarks = profile.total_illust_bookmarks_public,
            community = communitySummary,
        )

        val container = baseBind.metricsBento
        container.removeAllViews()
        val hairlineColor = palette.cardHairline
        val numColor = color(R.color.v3_text_1)
        val lblColor = color(R.color.v3_text_2)

        metrics.forEachIndexed { index, metric ->
            if (index > 0) {
                val divider = View(this).apply {
                    setBackgroundColor(hairlineColor)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                container.addView(
                    divider,
                    LinearLayout.LayoutParams(hairlinePx(), dp(26)),
                )
            }
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(44)
                setPadding(dp(4), dp(2), dp(4), dp(2))
                background = ripple(null, shape(dpF(12f), Color.WHITE))
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { onMetricClick(metric.kind, data.user.id, isSelf) }
            }
            val numTv = TextView(this).apply {
                text = UserProfileV3Helper.formatMetricValue(metric.count)
                typeface = v3Font(700)
                setTextColor(numColor)
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = false
                fontFeatureSettings = "tnum"
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this,
                    11,
                    17,
                    1,
                    TypedValue.COMPLEX_UNIT_SP,
                )
            }
            val lblTv = TextView(this).apply {
                text = metricLabel(metric.kind)
                typeface = v3Font(500)
                setTextColor(lblColor)
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            cell.addView(numTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(22)))
            cell.addView(
                lblTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) },
            )
            container.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun metricLabel(kind: UserBentoMetricKind): String = when (kind) {
        UserBentoMetricKind.WORKS -> getString(R.string.user_v3_metric_works)
        UserBentoMetricKind.FOLLOWING -> getString(R.string.v3_label_following)
        UserBentoMetricKind.MYPIXIV -> getString(R.string.v3_label_mypixiv)
        UserBentoMetricKind.PUBLIC_BOOKMARKS -> getString(R.string.v3_label_bookmarks)
        UserBentoMetricKind.COMMUNITY_FOLLOWING -> getString(R.string.user_community_following_label)
        UserBentoMetricKind.COMMUNITY_FOLLOWERS -> getString(R.string.user_community_followers_label)
    }

    private fun onMetricClick(kind: UserBentoMetricKind, uid: Long, isSelf: Boolean) {
        when (kind) {
            UserBentoMetricKind.WORKS -> {
                val target = tabKinds.firstOrNull {
                    it == TabKind.ILLUST || it == TabKind.MANGA || it == TabKind.NOVEL
                } ?: tabKinds.firstOrNull()
                if (target != null) switchToTab(target, collapseHeader = true)
            }
            UserBentoMetricKind.FOLLOWING -> {
                startActivity(
                    Intent(mContext, TemplateActivity::class.java).apply {
                        putExtra(Params.USER_ID, uid)
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.FOLLOWING.key)
                    },
                )
            }
            UserBentoMetricKind.MYPIXIV -> {
                startActivity(
                    Intent(mContext, TemplateActivity::class.java).apply {
                        putExtra(Params.USER_ID, uid)
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NICE_FRIENDS.key)
                    },
                )
            }
            UserBentoMetricKind.PUBLIC_BOOKMARKS -> switchToTab(TabKind.COLLECTION)
            UserBentoMetricKind.COMMUNITY_FOLLOWING -> {
                ceui.pixiv.community.ui.CommunityFollowsFragment.open(
                    this,
                    ceui.pixiv.community.CommunityFollowKind.FOLLOWING,
                )
            }
            UserBentoMetricKind.COMMUNITY_FOLLOWERS -> {
                if (isSelf) {
                    ceui.pixiv.community.ui.CommunityFollowsFragment.open(
                        this,
                        ceui.pixiv.community.CommunityFollowKind.FOLLOWERS,
                    )
                } else {
                    val target = when {
                        tabKinds.contains(TabKind.PLAZA) -> TabKind.PLAZA
                        tabKinds.contains(TabKind.ARTLIST) -> TabKind.ARTLIST
                        else -> null
                    }
                    if (target != null) switchToTab(target)
                }
            }
        }
    }

    // ── Header Bio + In-place Translation + Social Quick Strip ────────

    private fun bindHeaderBio(full: CharSequence) {
        headerBioOriginal = full
        baseBind.headerBioText.isVisible = true
        baseBind.headerBioText.movementMethod = LinkMovementMethod.getInstance()
        baseBind.headerBioTranslate.isVisible = true
        renderHeaderBioDisplay()
        syncHeaderBioPanelVisibility()
    }

    private fun renderHeaderBioDisplay() {
        val original = headerBioOriginal ?: return
        val translated = mUserViewModel.bioTranslatedText
        val showTranslated = mUserViewModel.isBioTranslated.value == true && !translated.isNullOrBlank()
        val displayText: CharSequence = if (showTranslated) formatWebLinks(translated) else original

        baseBind.headerBioText.setTextColor(
            color(if (showTranslated) R.color.v3_text_1 else R.color.v3_text_2),
        )
        baseBind.headerBioTranslate.text = when {
            headerBioTranslating -> getString(R.string.string_translating)
            showTranslated -> getString(R.string.user_v3_bio_original)
            else -> getString(R.string.string_translate_caption)
        }
        styleHeaderBioMicroPill(baseBind.headerBioTranslate, active = showTranslated || headerBioTranslating)
        applyHeaderBioCollapseState(displayText)
    }

    private fun applyHeaderBioCollapseState(sourceText: CharSequence? = null) {
        val displayText = sourceText ?: run {
            val original = headerBioOriginal ?: return
            val translated = mUserViewModel.bioTranslatedText
            val showTranslated = mUserViewModel.isBioTranslated.value == true && !translated.isNullOrBlank()
            if (showTranslated) formatWebLinks(translated) else original
        }
        baseBind.headerBioText.maxLines = if (headerBioExpanded) Int.MAX_VALUE else HEADER_BIO_COLLAPSED_LINES
        baseBind.headerBioText.text = displayText
        baseBind.headerBioText.scrollTo(0, 0)
        baseBind.headerBioToggle.setText(
            if (headerBioExpanded) R.string.v3_desc_collapse else R.string.v3_desc_expand,
        )
        clearPendingHeaderBioPreDraw()
        lateinit var request: OneShotPreDrawListener
        request = baseBind.headerBioText.doOnPreDraw {
            if (baseBind.headerBioText.getTag(R.id.v3_desc_predraw_listener) === request) {
                baseBind.headerBioText.setTag(R.id.v3_desc_predraw_listener, null)
                val layout = baseBind.headerBioText.layout
                if (layout != null) {
                    val overflow = layout.lineCount > HEADER_BIO_COLLAPSED_LINES
                    baseBind.headerBioToggle.isVisible = overflow
                    if (!headerBioExpanded && overflow) {
                        val end = layout.getLineEnd(HEADER_BIO_COLLAPSED_LINES - 1)
                            .coerceIn(0, displayText.length)
                        val trimmed = displayText.subSequence(0, end).trimEnd()
                        val ellipsized = SpannableStringBuilder(trimmed)
                        if (trimmed.length < displayText.length) {
                            ellipsized.append("…")
                        }
                        baseBind.headerBioText.text = ellipsized
                    }
                }
            }
        }
        baseBind.headerBioText.setTag(R.id.v3_desc_predraw_listener, request)
    }

    private fun clearPendingHeaderBioPreDraw() {
        (baseBind.headerBioText.getTag(R.id.v3_desc_predraw_listener) as? OneShotPreDrawListener)
            ?.removeListener()
        baseBind.headerBioText.setTag(R.id.v3_desc_predraw_listener, null)
    }

    private fun onHeaderBioTranslateClick() {
        if (headerBioTranslating) return
        val plain = headerBioOriginal?.toString()?.trim().orEmpty()
        if (plain.isEmpty()) return

        if (mUserViewModel.bioTranslatedSource == plain && !mUserViewModel.bioTranslatedText.isNullOrBlank()) {
            mUserViewModel.isBioTranslated.value = mUserViewModel.isBioTranslated.value != true
            return
        }

        headerBioTranslating = true
        renderHeaderBioDisplay()
        lifecycleScope.launch {
            try {
                val translated = currentTranslator().translateWithSource(
                    plain,
                    appTranslateTargetLang(),
                    onPhase = onceThinkingPhase(),
                )
                if (translated.value.isBlank()) {
                    promptTranslateFailedIfPossible(null, activity = this@UserActivityV3)
                } else {
                    mUserViewModel.bioTranslatedSource = plain
                    mUserViewModel.bioTranslatedText = translated.value
                    mUserViewModel.isBioTranslated.value = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "UserActivityV3 bio translate failed")
                promptTranslateFailedIfPossible(e, activity = this@UserActivityV3)
            } finally {
                headerBioTranslating = false
                if (!isFinishing && !isDestroyed) {
                    renderHeaderBioDisplay()
                }
            }
        }
    }

    private fun renderHeaderSocialIcons() {
        val links = UserProfileV3Helper.collectSocialLinks(
            profile = mUserViewModel.user.value?.profile,
            webDetail = mUserViewModel.webUserDetail.value,
        )
        val strip = baseBind.headerSocialIcons
        strip.removeAllViews()
        if (links.isEmpty()) {
            strip.isVisible = false
            syncHeaderBioPanelVisibility()
            return
        }

        strip.isVisible = true
        val visibleLinks = links.take(HEADER_SOCIAL_MAX_ICONS)
        val overflowCount = links.size - visibleLinks.size
        val stroke = hairlinePx()

        visibleLinks.forEach { link ->
            val style = UserProfileV3Helper.socialStyle(link.platformKey)
            val holder = FrameLayout(this).apply {
                contentDescription = "${link.platformName}: ${link.label}"
                isClickable = true
                isFocusable = true
                pressScale(0.92f)
                setOnClickListener { WebLinkHelper.openUrl(this@UserActivityV3, link.url) }
            }
            val iconBox = ImageView(this).apply {
                setImageResource(style.iconRes)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val pad = dp(6)
                setPadding(pad, pad, pad, pad)
                background = ripple(
                    UserProfileV3Helper.pillDrawable(
                        dpF(9f),
                        style.badgeBg(palette.isDark),
                        palette.cardHairline,
                        stroke,
                    ),
                    shape(dpF(9f), Color.WHITE),
                )
            }
            holder.addView(iconBox, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            strip.addView(holder, LinearLayout.LayoutParams(dp(34), dp(36)))
        }

        if (overflowCount > 0) {
            val more = TextView(this).apply {
                text = "+$overflowCount"
                typeface = v3Font(700)
                textSize = 11f
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                setTextColor(color(R.color.v3_text_2))
                background = ZeroPaddingInsetDrawable(
                    ripple(
                        UserProfileV3Helper.pillDrawable(
                            dpF(9f),
                            palette.cardFill,
                            palette.cardHairline,
                            stroke,
                        ),
                        shape(dpF(9f), Color.WHITE),
                    ),
                    dp(3),
                    dp(4),
                    dp(3),
                    dp(4),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.92f)
                setOnClickListener { switchToTab(TabKind.INFO) }
            }
            strip.addView(more, LinearLayout.LayoutParams(dp(34), dp(36)))
        }
        syncHeaderBioPanelVisibility()
    }

    private fun syncHeaderBioPanelVisibility() {
        val hasBio = headerBioOriginal != null
        val hasSocial = baseBind.headerSocialIcons.isVisible
        baseBind.headerBioPanel.isVisible = hasBio || hasSocial
        baseBind.headerBioToolbar.isVisible = hasBio || hasSocial
    }

    // ── Banner Helpers ────────────────────────────────────────────────

    private fun showBanner(url: String, onClick: () -> Unit) {
        baseBind.bannerImage.isVisible = true
        Glide.with(mContext).load(GlideUtil.getUrl(url)).into(baseBind.bannerImage)
        baseBind.bannerStage.setOnClickListener { onClick() }
    }

    private fun bindNovelCoverBanner(novel: Novel) {
        val cover = novel.realCoverUrl ?: return
        baseBind.bannerNovelBadge.isVisible = true
        showBanner(cover) {
            if (tryOpenNovelReaderDirect(novel.id)) return@showBanner
            startActivity(
                Intent(this, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOVEL_DETAIL.key)
                    putExtra(Params.NOVEL_ID, novel.id)
                },
            )
        }
    }

    private fun loadNovelCoverBanner() {
        if (novelBannerLoading) return
        novelBannerLoading = true
        lifecycleScope.launch {
            val resp = try {
                Client.appApi.getUserCreatedNovels(userId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                Timber.w(ex, "拉取小说封面 banner 失败")
                null
            } finally {
                novelBannerLoading = false
            } ?: return@launch

            mUserViewModel.novelBannerFetched = true
            val novel = resp.novels.firstOrNull { it.realCoverUrl != null } ?: return@launch
            mUserViewModel.novelBannerNovel = novel
            bindNovelCoverBanner(novel)
        }
    }

    private fun displayWebUserDetail(detail: WebUserDetail) {
        val isSelf = userId == SessionManager.loggedInUid

        if (!isSelf && detail.followedBack == true) {
            baseBind.badgeFollowsYou.isVisible = true
        }
        if (detail.isMypixiv == true) {
            baseBind.badgeMypixiv.isVisible = true
        }
        if (detail.official == true) {
            baseBind.badgeOfficial.isVisible = true
        }
        syncBadgesRowVisibility()

        if (!detail.commentHtml.isNullOrEmpty()) {
            bindHeaderBio(formatWebLinks(detail.commentHtml))
        }
        renderHeaderSocialIcons()

        if (!ceui.lisa.BuildConfig.IS_LITE && !isSelf && detail.canSendMessage == true &&
            SessionManager.isLoggedIn
        ) {
            baseBind.msgBtnWrap.isVisible = true
            baseBind.msgBtnWrap.setOnClick {
                val intent = Intent(mContext, TemplateActivity::class.java)
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CHAT.key)
                intent.putExtra(TemplateActivity.EXTRA_CHAT_PEER_UID, userId)
                startActivity(intent)
            }
        }
    }

    // ── More Liquid Glass Menu ────────────────────────────────────────

    private fun showMoreMenu(data: UserDetailResponse, isSelf: Boolean) {
        val anchor = baseBind.moreAction
        val isMuted = mUserViewModel.isUserMuted.value == true

        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            transparentBackground = true
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert

            if (!isSelf && SessionManager.loggedInUid > 0L && data.user.id > 0L) {
                val folderLabel = if (artistFolderCount > 0) {
                    getString(R.string.folders_add_to_folder_count, artistFolderCount)
                } else {
                    getString(R.string.folders_add_to_folder)
                }
                item(folderLabel, R.drawable.ic_v3_folder_add_24) {
                    openArtistFolderPicker()
                }
            }

            val hasIllust = data.profile.total_illusts > 0
            val hasManga = data.profile.total_manga > 0
            if (hasIllust && hasManga) {
                submenu(getString(R.string.user_menu_jump_works)) {
                    item("跳转到插画…") {
                        jumpTo(data.user.id, UserIllustJumpHelper.Kind.ILLUST, TemplateRoute.USER_ILLUSTS)
                    }
                    item("跳转到漫画…") {
                        jumpTo(data.user.id, UserIllustJumpHelper.Kind.MANGA, TemplateRoute.USER_MANGA)
                    }
                }
            } else if (hasIllust) {
                item("跳转到插画…") {
                    jumpTo(data.user.id, UserIllustJumpHelper.Kind.ILLUST, TemplateRoute.USER_ILLUSTS)
                }
            } else if (hasManga) {
                item("跳转到漫画…") {
                    jumpTo(data.user.id, UserIllustJumpHelper.Kind.MANGA, TemplateRoute.USER_MANGA)
                }
            }
            item(getString(R.string.string_436)) {
                val intent = Intent(this@UserActivityV3, TemplateActivity::class.java)
                intent.putExtra(Params.USER_ID, data.user.id)
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.RELATED_USERS.key)
                startActivity(intent)
            }
            if (CorpusTopicSupport.isAvailable() && data.user.id > 0L) {
                item(getString(R.string.corpus_artist_works_menu_entry)) {
                    analytics.corpusEntry(
                        entry = Analytics.CorpusEntry.USER_PROFILE_MENU,
                        scope = Analytics.CorpusScope.ARTIST_WORKS,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
                    CorpusNavigation.openArtistWorks(
                        context = this@UserActivityV3,
                        artistId = data.user.id,
                        artistName = data.user.name,
                        artistAvatarUrl = data.user.profile_image_urls?.medium,
                    )
                }
            }
            if (hasIllust && hasManga) {
                submenu(getString(R.string.bulk_user_menu_download_all_grouped)) {
                    item(getString(R.string.bulk_type_illust)) {
                        startBatchFetch(
                            userIdLong = data.user.id,
                            type = ceui.pixiv.db.queue.WorkType.ILLUST,
                            authorName = data.user.name ?: "user",
                        )
                    }
                    item(getString(R.string.bulk_type_manga)) {
                        startBatchFetch(
                            userIdLong = data.user.id,
                            type = ceui.pixiv.db.queue.WorkType.MANGA,
                            authorName = data.user.name ?: "user",
                        )
                    }
                }
            } else if (hasIllust) {
                item(getString(R.string.bulk_user_menu_download_all_illust)) {
                    startBatchFetch(
                        userIdLong = data.user.id,
                        type = ceui.pixiv.db.queue.WorkType.ILLUST,
                        authorName = data.user.name ?: "user",
                    )
                }
            } else if (hasManga) {
                item(getString(R.string.bulk_user_menu_download_all_manga)) {
                    startBatchFetch(
                        userIdLong = data.user.id,
                        type = ceui.pixiv.db.queue.WorkType.MANGA,
                        authorName = data.user.name ?: "user",
                    )
                }
            }
            item(getString(R.string.bulk_user_menu_open_download_manager)) {
                val intent = Intent(this@UserActivityV3, TemplateActivity::class.java)
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DOWNLOAD_MANAGER.key)
                startActivity(intent)
            }
            if (UserShortcutHelper.isSupported(this@UserActivityV3)) {
                item(getString(R.string.add_to_home_screen)) {
                    UserShortcutHelper.pin(this@UserActivityV3, data.user)
                }
            }
            val userPinned = entityWrapper.isUserPinned(data.user.id)
            item(getString(if (userPinned) R.string.unpin_user else R.string.pin_user)) {
                if (userPinned) {
                    entityWrapper.unpinUser(applicationContext, data.user.id)
                    Common.showToast(getString(R.string.unpin_user_success))
                } else {
                    entityWrapper.pinUser(applicationContext, data.user)
                    Common.showToast(getString(R.string.pinned_user_added, data.user.name.orEmpty()))
                }
            }
            if (!isSelf) {
                item(
                    if (isMuted) {
                        getString(R.string.cancel_block_this_users_work)
                    } else {
                        getString(R.string.block_this_users_work)
                    },
                ) {
                    val nowMuted = !isMuted
                    val user = data.user
                    val viewModel = mUserViewModel
                    JavaAsync.appScope.launch(DbCallTracker.pageContextElement(this@UserActivityV3)) {
                        try {
                            LocalRuleDb.execute {
                                if (nowMuted) PixivOperate.muteUser(user) else PixivOperate.unMuteUser(user)
                            }
                            viewModel.isUserMuted.postValue(nowMuted)
                            viewModel.refreshEvent.postValue(Event(100, 0L))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Timber.w(e, "UserActivityV3 user mute toggle failed")
                        }
                    }
                }
                item(getString(R.string.pixiv_block_menu)) {
                    ceui.pixiv.ui.user.PixivBlockOperate.showBlockDialog(this@UserActivityV3, data.user, isMuted) {
                        mUserViewModel.isUserMuted.value = true
                        mUserViewModel.refreshEvent.value = Event(100, 0L)
                    }
                }
            }
        }
    }

    private fun startBatchFetch(userIdLong: Long, type: String, authorName: String) {
        val typeLabel = getString(
            if (type == ceui.pixiv.db.queue.WorkType.MANGA) {
                R.string.bulk_type_manga
            } else {
                R.string.bulk_type_illust
            },
        )
        val source = ceui.pixiv.ui.bulk.AuthorWorksSource(
            userId = userIdLong,
            type = type,
        )
        val taskName = getString(R.string.bulk_task_name, authorName, typeLabel)
        ceui.pixiv.ui.bulk.FetchProgressDialog.show(
            supportFragmentManager,
            ceui.pixiv.ui.bulk.bulkEnqueueIllusts(this, source, taskName),
        )
    }

    private fun jumpTo(userID: Long, kind: UserIllustJumpHelper.Kind, route: TemplateRoute) {
        UserIllustJumpHelper.showJumpDialog(this, userID, kind) { offset, pickedDate ->
            if (isFinishing || isDestroyed) return@showJumpDialog
            val intent = Intent(this, TemplateActivity::class.java)
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, route.key)
            intent.putExtra(Params.USER_ID, userID)
            intent.putExtra(Params.INITIAL_OFFSET, offset)
            if (pickedDate != null) intent.putExtra(Params.TARGET_DATE, pickedDate)
            startActivity(intent)
        }
    }

    private fun openImageDetail(imageUrl: String, saveName: String) {
        startActivity(
            Intent(mContext, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.IMAGE_DETAIL.key)
                putExtra(Params.URL, imageUrl)
                putExtra(Params.TITLE, saveName)
            },
        )
    }
}
