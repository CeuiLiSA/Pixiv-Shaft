package ceui.pixiv.feeds

import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewPropertyAnimator
import android.widget.FrameLayout
import androidx.annotation.ColorInt
import androidx.annotation.LayoutRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewbinding.ViewBinding
import ceui.pixiv.feeds.databinding.FragmentFeedBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 列表页基类。子类只声明两件事：数据从哪来（[feedViewModel]）、每种条目怎么画（[onCreateRenderers]），
 * 刷新 / 翻页 / 空态 / 错误态 / 防重入全部由框架负责。
 *
 * ```
 * class XxxFragment : FeedFragment() {
 *     override val feedViewModel by feedViewModels { XxxFeedSource() }
 *     override fun onCreateRenderers() = listOf(xxxRenderer(), yyyRenderer())
 * }
 * ```
 *
 * ⚠️ 数据源 lambda（initialFetch / mapper）不要捕获 Fragment——它归 VM 长期持有，
 * 会把旋转前的旧 Fragment 实例钉在内存里（零捕获约定详见 [feedViewModels] 文档）。
 *
 * 需要 toolbar 等额外骨架时传自定义 [contentLayoutId]，布局里
 * `<include layout="@layout/fragment_feed"/>`（id 保持 feed_root）即可。
 */
abstract class FeedFragment(
    @LayoutRes contentLayoutId: Int,
) : Fragment(contentLayoutId) {

    // 必须用显式无参次构造而非主构造默认参数：主构造默认参数会让 Kotlin 子类调用
    // (IILkotlin/jvm/internal/DefaultConstructorMarker;)V 合成构造，Hilt_ 子类不会生成该签名，
    // 运行时会跳过 Hilt_ 基类 <init>()，导致 componentManagerLock == null 崩溃。
    constructor() : this(R.layout.fragment_feed)

    protected abstract val feedViewModel: FeedViewModel<*>

    /**
     * 列表状态流的收集任务。切 VM 时必须整套重启：collect 已经订阅的是旧 VM 的 StateFlow，
     * 只换字段的话新列表的数据永远到不了界面（旧 VM 也不再更新它）。
     */
    private var stateCollectJob: Job? = null

    /**
     * 视图是否已建。宿主拿到的 Fragment 数组可能含 FragmentManager 恢复的孤儿实例（从未 attach），
     * 在它身上取 ViewModelStore 会抛 ISE——碰 [feedViewModel] 之前先问这里。
     */
    protected val hasFeedView: Boolean
        get() = _binding != null

    /**
     * 重新订阅 [feedViewModel] 的状态流。默认只在 [onViewCreated] 订阅一次；子类把
     * [feedViewModel] 做成「随状态返回不同 VM」的 getter 时（标签屏蔽页的黑名单 / 白名单
     * 二级分段就是），切换后必须调本方法——旧订阅挂在旧 VM 的 StateFlow 上，收不到新数据。
     * 视图未创建时安全 no-op：下次 [onViewCreated] 会自然订阅当下生效的那个。
     */
    protected fun restartStateCollect() {
        if (!hasFeedView) return
        // 切到另一份 VM 时两个 VM 的 refreshGeneration 编号各自从 0 起步、可能恰好相等；
        // 清掉旧代号与可见性锚点，避免把两份无关名单当成同一代做跨名单 DiffUtil 动画且不回顶。
        lastCommittedGeneration = null
        pendingVisibilityAnchor = null
        stateCollectJob?.cancel()
        stateCollectJob = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 块内重新求值：子类的 getter 可能返回不同的 VM
                feedViewModel.uiState.collect { state -> render(state) }
            }
        }
    }

    /** 每种条目类型一个 Renderer；只在 onViewCreated 时调用一次。 */
    protected abstract fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>>

    /**
     * 裸 fragment_feed 形态下,是否给列表底部补 inset。铺到屏幕底的列表覆写为 true;
     * 只占半屏、上面还压着别的内容的货架(横向 rail 等)保持 false。
     * 具体补多少由宿主分发的 inset 决定:一般宿主是手势条/导航栏,首页是浮在内容之上、会跟随
     * 滚动收起的底栏高度(MainActivity 重写了分发给内容区的 inset)。
     * 带 toolbar 的骨架不受此开关影响(setUpToolbar 自理)。
     */
    protected open val applyBottomSafeInset: Boolean = false

    /**
     * 滚到底是否自动追加下一页。货架类（只展示第一页的横向 rail）覆写为 false：
     * 数据源照常带回真实 nextCursor（[FeedViewModel.currentCursor] 仍可交接给「查看更多」整页续读），
     * 只是本列表自己不再往后翻——对齐 legacy 那些 `initNextApi=null` + `setEnableLoadMore(false)` 的货架。
     */
    protected open val loadMoreEnabled: Boolean = true

    /**
     * 运行时翻页开关：默认委托 [loadMoreEnabled]。需要随会话/权益动态阻断与恢复翻页的页面
     * （例如付费榜单免费预览首屏）覆写本方法，并在条件变化时调用 [rerenderFeedState]。
     */
    protected open fun canLoadMore(state: FeedUiState): Boolean = loadMoreEnabled

    /**
     * 对 [FeedUiState.visibleItems] 做展示层裁剪或附加尾部卡片（如免费预览截断 + 升级卡）。
     * 默认原样返回 [visibleItems]，零额外分配。
     */
    protected open fun transformDisplayItems(
        visibleItems: List<FeedItem>,
        state: FeedUiState,
    ): List<FeedItem> = visibleItems

    /** 当前实际参与展示的条目（已应用 [transformDisplayItems]，不含框架的 AppendFooterItem）。 */
    protected fun displayedFeedItems(
        state: FeedUiState = feedViewModel.uiState.value,
    ): List<FeedItem> = transformDisplayItems(state.visibleItems, state)

    /** 立即按最新页面状态重跑一遍 [render]（例如权益升级后原地解锁列表并补检预取）。 */
    protected fun rerenderFeedState() {
        if (_binding != null) {
            render(feedViewModel.uiState.value)
        }
    }

    /**
     * 下拉刷新的**静态**开关（装配列表时读一次）。与 [loadMoreEnabled] 对称：横向 rail / 嵌在
     * 别人滚动容器里的货架覆写为 false（它们的手势归宿主，自己吃掉下拉会打架）。
     *
     * 运行时要开关（如进入本地过滤态时临时禁用下拉）用 [setRefreshEnabled]，别伸手进
     * `feedBinding.feedRefreshLayout`。
     */
    protected open val refreshEnabled: Boolean = true

    /**
     * 刷新换代后，即使复用旧条目也回到起点（如展示最新特辑的横向货架）。
     * 默认让 DiffUtil 保留浏览位置：refresh 也可能来自返回页面重查数据库或后台同步。
     * 完全换批 / 重排仍按原有规则清空重填并回顶，不受此开关影响。
     */
    protected open val resetScrollOnRefresh: Boolean = false

    /**
     * 首屏由骨架/加载态切入内容，或整代切换（切 tab / 切筛选）落盘时是否播放轻量层叠显现动效。
     * 横向货架会自动跳过；特定需要纯静态落盘的页面可覆写为 false。
     */
    protected open val revealMotionEnabled: Boolean = true

    private var activeRevealHandle: FeedRevealHandle? = null
    private var skeletonFadeOutAnimator: ViewPropertyAnimator? = null
    private var stateFadeInAnimator: ViewPropertyAnimator? = null

    /**
     * 运行时开关下拉刷新。用于「页面进入某种临时态就不该整页重刷」的场景——收藏标签页进入
     * 本地过滤态就是（列表此刻显示的是筛选结果，下拉刷新会把它整代换掉）。
     *
     * 有这个方法之前，唯一需要它的页面只能伸手进 `feedBinding.feedRefreshLayout.isEnabled = ...`：
     * 那是绕过框架直操内部 binding 的唯一一处，正是「缺了运行时钩子」逼出来的（静态的
     * [refreshEnabled] 只在装配时读一次，表达不了临时态）。view 未创建时安全 no-op。
     *
     * ⚠️ 不改 [refreshEnabled] 的取值：[rebuildList] 重装列表会按静态值回到默认，
     * 临时态的开关归调用方自己在重装后重新表达。
     */
    protected fun setRefreshEnabled(enabled: Boolean) {
        _binding?.feedRefreshLayout?.isEnabled = enabled
    }

    private var _binding: FragmentFeedBinding? = null
    protected val feedBinding: FragmentFeedBinding
        get() = checkNotNull(_binding) { "view 尚未创建或已销毁" }

    protected var feedAdapter: FeedAdapter? = null
        private set

    /** 宿主悬浮顶栏（如首页 soft scroll edge 顶栏）注入的顶部内容留白（px）。 */
    private var topContentInsetPx: Int = 0
    private var baseListPaddingTop: Int = 0
    private var appliedRefreshTopInsetPx: Int = -1

    /**
     * 设置宿主悬浮顶栏压住的顶部留白（px）：列表与首屏骨架以 `clipToPadding=false` 让出该高度，
     * 下拉刷新转圈同步下移至悬浮顶栏下方，同时内容滚动时可直接侵入顶栏与状态栏后方。
     * 视图创建前后均可调用，重复传入相同值自动幂等。
     */
    fun setTopContentInset(topPx: Int) {
        val clamped = topPx.coerceAtLeast(0)
        if (topContentInsetPx == clamped && _binding != null && appliedRefreshTopInsetPx == clamped) {
            return
        }
        topContentInsetPx = clamped
        _binding?.let(::applyTopContentInset)
    }

    private fun applyTopContentInset(binding: FragmentFeedBinding) {
        val listView = binding.feedListView
        val targetListTop = baseListPaddingTop + topContentInsetPx
        if (listView.paddingTop != targetListTop) {
            val wasAtTop = !listView.canScrollVertically(-1)
            listView.updatePadding(top = targetListTop)
            if (wasAtTop && listView.childCount > 0) {
                // scrollToPosition(0) 在 SGLM / LLM 上项 0 已部分可见时不会把偏移归零，
                // 导致筛选条/顶栏动态增高后首行卡片仍压在顶栏后；走 scrollFeedItemToOffset(0, 0) 精确对齐新 paddingTop。
                listView.scrollFeedItemToOffset(0, 0)
            }
        }
        if (binding.feedSkeleton.paddingTop != topContentInsetPx) {
            binding.feedSkeleton.updatePadding(top = topContentInsetPx)
        }
        if (topContentInsetPx != appliedRefreshTopInsetPx &&
            (topContentInsetPx > 0 || appliedRefreshTopInsetPx > 0)
        ) {
            appliedRefreshTopInsetPx = topContentInsetPx
            val density = resources.displayMetrics.density
            val startOffset = if (topContentInsetPx > 0) topContentInsetPx else -(40f * density).toInt()
            val endOffset = topContentInsetPx + (64f * density).toInt()
            binding.feedRefreshLayout.setProgressViewOffset(false, startOffset, endOffset)
        }
    }

    /** 首屏是否用瀑布流骨架图（否则 fallback 转圈圈）。在 onViewCreated 按布局定，render 只读它。 */
    private var skeletonEnabled: Boolean = false

    /** 首屏预建是否已发起过（见 [prewarmFirstScreen]）；每次首屏加载只发起一次。 */
    private var prewarmedFirstScreen = false

    /**
     * 首屏预建哪种条目（见 [prewarmFirstScreen]）；null = 本页不预建（默认）。
     *
     * 只给「首屏铺满同一种主力卡」的页面开：首屏要哪些类型得等数据到才知道，这里是替页面赌
     * 主力卡。按条目类型而不是下标指定 —— 0 号 renderer 常是页头（首页榜单条、详情页大图），
     * 一屏只出一个，预建 8 个全是白建，还白占 pool。
     */
    protected open val firstScreenPrewarmItemClass: Class<out FeedItem>?
        get() = null

    /**
     * 首屏预建几张：够铺满一屏或主要视距即可（见 [prewarmFirstScreen]）。
     * 默认 8 张；对于多列网格或需覆盖首次下滑视距的页面可自行调大。
     */
    protected open val firstScreenPrewarmCount: Int
        get() = FIRST_SCREEN_PREWARM

    /**
     * 每帧预建几张：默认 2 张（约 20~30ms）。轻量布局或需更快填满池子可适度调大。
     */
    protected open val prewarmPerFrame: Int
        get() = PREWARM_PER_FRAME

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val feedRoot = requireNotNull(view.findViewById<View>(R.id.feed_root)) {
            "自定义布局必须 <include layout=\"@layout/fragment_feed\"/>（id 保持 feed_root）"
        }
        val binding = FragmentFeedBinding.bind(feedRoot)
        _binding = binding
        baseListPaddingTop = binding.feedListView.paddingTop
        appliedRefreshTopInsetPx = -1
        if (topContentInsetPx > 0) {
            applyTopContentInset(binding)
        }

        // 裸 fragment_feed 自带列表底色，否则宿主布局的装饰背景（如 activity_multi_view_pager
        // 根上的 ?attr/colorPrimary）会从透明列表后面整页透出来；自定义 contentLayoutId 的页面
        // （fragment_toolbar_feed 等）背景归自己的根布局管，这里不越权覆盖。
        if (view === feedRoot) {
            feedRoot.setBackgroundColor(feedRootBackgroundColor)
        }

        // 底部 safe-area:裸 fragment_feed 铺到屏幕底,列表末尾会被手势条/导航栏(首页则是浮在内容
        // 之上的底栏)挡住。给列表补底部 systemBars inset(clipToPadding=false 已使末条能上滚)。
        // 只在裸 feed 形态生效:带 toolbar 的骨架由 setUpToolbar 自己吃 inset,重复套会多留一截。
        if (view === feedRoot && applyBottomSafeInset) {
            val listView = binding.feedListView
            val basePaddingBottom = listView.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(listView) { v, windowInsets ->
                val bottom = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
                v.updatePadding(bottom = basePaddingBottom + bottom)
                windowInsets
            }
            ViewCompat.requestApplyInsets(listView)
        }

        installList(binding)

        // 下拉刷新转圈 + 空态插画共用一份宿主配色（见 [FeedHost.theme]）。切主题/日夜都会重建
        // Activity → 走到这里重算，不用自己监听。
        val theme = feedTheme

        // 下拉刷新转圈：SwipeRefreshLayout 默认是 Material 蓝箭头 + #FAFAFA 近白底盘，既不跟主题
        // 也不跟日夜（这两个颜色 XML 设不了，只能在这里设，所以收口在基类——6 个 feed 布局都是
        // <include fragment_feed/>，共用同一个 feed_refresh_layout）。
        // 箭头取 accent，对齐宿主刷新头的既有取色惯例；底盘取 spinnerTrack（「隐约带主题色的
        // 不透明悬浮底」，语义正是这块浮起的小圆饼），不换的话暗色模式下是块白饼。
        // 宿主要保证两者日夜两支恒为「浅箭头深底 / 深箭头浅底」，对比度不会塌。
        binding.feedRefreshLayout.setColorSchemeColors(theme.accent)
        binding.feedRefreshLayout.setProgressBackgroundColorSchemeColor(theme.spinnerTrack)
        binding.feedRefreshLayout.isEnabled = refreshEnabled
        binding.feedRefreshLayout.setOnRefreshListener { feedViewModel.refresh() }
        binding.feedStateText.setOnClickListener { feedViewModel.refresh() }

        // 空态/错误态插画：两张图都是灰色描边，这里用宿主强调色 tint。accent 应当是
        // readability-adjusted 的主题色（深色→提亮、浅色→压深），比裸 ?attr/colorPrimary 柔和
        // 且日夜双模都可读；再压 60% alpha（SRC_IN）让它像插画而非实心色块。
        binding.feedEmptyImage.imageTintList =
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(theme.accent, EMPTY_IMAGE_ALPHA))

        restartStateCollect()

        // 网络恢复自动重试。「断网→有网」的迁移判定归宿主（[FeedHost.observeNetworkRestored]），
        // 本模块不认识任何网络状态实现；具体重试什么见 [onNetworkRestored]。
        FeedFramework.host.observeNetworkRestored(this) { onNetworkRestored() }
    }

    /**
     * 断网 → 有网的迁移回调（不含 observe 注册时的粘性首发）。
     *
     * 基类默认重试用户本来就无事可做的错误态：全屏错误整页重刷、追加错误续上 footer，两者幂等
     * 且不打扰。「有内容兜底的刷新失败」刻意不自动 refresh：整代替换会清表回顶，把正在浏览缓存
     * 内容的用户从半路拽走。
     *
     * 页面自己还有别的东西要在联网后补拉（如详情页那些懒加载区块，它们的触发信号只有 attach，
     * holder 停在屏幕内就再也不会重试）时覆写本方法，**记得调 super**。
     */
    protected open fun onNetworkRestored() {
        val state = feedViewModel.uiState.value
        when {
            state.showFullscreenError -> {
                val error = (state.refresh as LoadState.Error).throwable
                val suppressAutoRetry = FeedFramework.host.errorAction(this, error)?.hideRetryHint == true
                if (!suppressAutoRetry) feedViewModel.refresh()
            }
            state.append is LoadState.Error -> feedViewModel.retryAppend()
        }
    }

    /**
     * 装配列表：Renderer / Adapter / LayoutManager / 骨架图。[onViewCreated] 装一次，
     * [rebuildList] 在运行时换列表形态时重装。
     */
    private fun installList(binding: FragmentFeedBinding) {
        val listView = binding.feedListView
        // 重装时先卸掉上一轮留下的东西：decoration 会一层层叠加，骨架会重复堆在容器里
        while (listView.itemDecorationCount > 0) {
            listView.removeItemDecorationAt(0)
        }
        binding.feedSkeleton.removeAllViews()

        val adapter = FeedAdapter(
            renderers = onCreateRenderers() + AppendFooterRenderer(
                onRetry = { feedViewModel.retryAppend() },
                onContinue = { feedViewModel.continueAppend() },
            ),
            onNearEnd = {
                if (canLoadMore(feedViewModel.uiState.value)) feedViewModel.loadMore()
            },
        )
        feedAdapter = adapter
        lastCommittedGeneration = null

        val layoutManager = onCreateLayoutManager()
        // 首屏骨架图：按布局挑一种（瀑布流 / 竖向小说卡），null = 本页不用骨架 → render 里走转圈圈。
        val skeleton = onCreateSkeletonView(layoutManager)
        skeletonEnabled = skeleton != null
        if (skeleton != null) {
            binding.feedSkeleton.addView(
                skeleton,
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        listView.layoutManager = layoutManager
        // 必须是 setAdapter 而不是 swapAdapter：重装时 viewType 的含义会整个换掉（时间线卡和
        // 瀑布流卡都是 0 号），setAdapter 的 compatibleWithPrevious=false 会让 RecyclerView 清掉
        // 旧 pool，否则上一种卡的 ViewHolder 会被派给新 Renderer 当场 ClassCastException。
        // ⚠️ 由此推论：[onListReady] 里不要 setRecycledViewPool 装共享池——共享池 attachCount != 0
        // 时 setAdapter 不清它，[rebuildList] 就会串类型。
        listView.adapter = adapter
        onListReady(listView)
        // 必须记在 onListReady 之后：有的页面在那里主动 itemAnimator = null（历史页/事件页），
        // 记早了换代结束会把 DefaultItemAnimator 装回它们身上，等于替它们把动画又打开。
        listItemAnimator = listView.itemAnimator
    }

    /**
     * 运行时重装列表：换一套 Renderer / LayoutManager，**数据留在 VM 里不重拉**
     * （用于「同一份数据、两种排布」的页面，如动态页的时间线 ↔ 瀑布流切换）。
     *
     * 重装后当前 [FeedUiState] 会立刻重新 render 一遍，不必等下一次数据变化。
     * 与 legacy 换 adapter 的语义一致：滚动位置会回到顶部。view 未创建时安全 no-op。
     */
    protected fun rebuildList() {
        val binding = _binding ?: return
        cancelRevealAndChromeAnimations()
        installList(binding)
        render(feedViewModel.uiState.value)
    }

    /**
     * 仅更换排布，保留 renderer / adapter 和已缓存的 ViewHolder。插画列表的四种布局只改变
     * LayoutManager、间距和卡片尺寸；重建 adapter 会连横向排行榜头也一起销毁，封面重新加载时闪烁。
     * [rebindItems] 只通知画法随排布变化的条目，混排的头部和详情内容保持原状。
     */
    protected fun relayoutList(rebindItems: () -> Unit) {
        val binding = _binding ?: return
        val adapter = feedAdapter ?: return
        cancelRevealAndChromeAnimations()
        val listView = binding.feedListView
        listView.itemAnimator = null
        while (listView.itemDecorationCount > 0) {
            listView.removeItemDecorationAt(0)
        }
        binding.feedSkeleton.removeAllViews()
        val layoutManager = onCreateLayoutManager()
        val skeleton = onCreateSkeletonView(layoutManager)
        skeletonEnabled = skeleton != null
        if (skeleton != null) {
            binding.feedSkeleton.addView(
                skeleton,
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        listView.layoutManager = layoutManager
        onListReady(listView)
        rebindItems()
        render(feedViewModel.uiState.value)
        listView.doOnNextLayout {
            listView.post {
                if (_binding === binding && feedAdapter === adapter) {
                    listView.itemAnimator = listItemAnimator
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 懒加载 VM（feedViewModels(autoLoad = false)）的首屏在这里补：
        // 只有真正可见的 tab 会走到 RESUMED（宿主 pager 需 BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT），
        // ensureLoaded 幂等，失败后再次可见自动重试
        if (!feedViewModel.autoLoad) {
            feedViewModel.ensureLoaded()
        }
    }

    override fun onDestroyView() {
        cancelRevealAndChromeAnimations()
        stateCollectJob?.cancel()
        stateCollectJob = null
        feedAdapter = null
        _binding = null
        // 视图没了，这次提交也不会再来：锚点留着只会在重建后的第一次提交上莫名滚一下
        pendingVisibilityAnchor = null
        super.onDestroyView()
    }

    /** 宿主注入的配色（见 [FeedHost.theme]）。现取不缓存：主题 / 日夜切换会重建 Activity。 */
    protected val feedTheme: FeedTheme
        get() = FeedFramework.host.theme(requireContext())

    /**
     * 裸 fragment_feed（没给自定义 contentLayoutId 的页面）刷的列表底色。
     *
     * 默认取宿主配色的 [FeedTheme.rootBackground] —— 它应当就是宿主各页的统一底色。以前这里
     * 写死 legacy 的 fragment_center（夜间 #2A2A2A），比宿主 V3 底（夜间 #08080C）浅一大截，
     * 结果是：宿主布局明明写了 v3_bg（如动态页的 user_recmd_fragment），列表一 attach 就被这层
     * 基底盖成灰块，糊出一条撞色横带。PivisionFeedFragment / FollowingIllustFeedFragment
     * 都为此在 onViewCreated 里手动回刷过一遍——那类补丁现在改成覆写本属性即可。
     *
     * 是 @ColorInt 而不是 @ColorRes：嵌在主题派生色宿主里的列表（如动态页那张 sheet 用宿主
     * 算出来的 cardFill）要的是运行时算出来的色值，色值资源表达不了。
     */
    @get:ColorInt
    protected open val feedRootBackgroundColor: Int
        get() = feedTheme.rootBackground

    /**
     * 空列表时的文案，默认是通用的「居然啥也没有」。页面语义更具体时覆写
     *（如「稍后再看列表是空的」）。错误态文案不走这里——那条是框架统一的「点击重试」。
     */
    protected open val emptyStateText: CharSequence
        get() = getString(R.string.empty_list_1)

    /**
     * 空态下可选的动作按钮：`标题 to 点击动作`，返回 null 就只显示文案（默认）。
     *
     * 给那些「空是有原因、而且原因能一键去修」的页面用——光把原因写成一段话、再让用户自己
     * 去菜单里翻入口，等于把人堵在死胡同。只在空态显示；全屏错误态由框架按
     * [FeedHost.shouldSuggestNetworkTest] 决定是否显示「去网络测试」。
     */
    protected open val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() = null

    /** 默认竖排线性；网格用 [gridLayoutManager]，瀑布流直接返回 StaggeredGridLayoutManager。 */
    protected open fun onCreateLayoutManager(): RecyclerView.LayoutManager = LinearLayoutManager(requireContext())

    /** 列表就绪回调：加 ItemDecoration、共享 RecycledViewPool 等。 */
    protected open fun onListReady(listView: RecyclerView) {}

    /**
     * 首屏加载态画哪种骨架图；返回 null = 本页不用骨架，fallback 转圈圈。
     *
     * 默认只认瀑布流（[StaggeredGridLayoutManager]，列数跟随用户「每行几列」设置）——骨架必须
     * 长得像自己那张卡，卡形状不一样的列表各自覆写（如 `:app` 的 `NovelFeedFragment`
     * 给竖向小说卡）。返回的 View 由基类塞进 feed_skeleton 容器并随视图销毁。
     */
    protected open fun onCreateSkeletonView(
        layoutManager: RecyclerView.LayoutManager,
    ): FeedSkeletonView? = if (layoutManager is StaggeredGridLayoutManager) {
        FeedStaggeredSkeletonView(requireContext()).apply { spanCount = layoutManager.spanCount }
    } else {
        null
    }

    /**
     * 这一帧要不要转下拉刷新圈。默认「刷新中且已经出过首屏」——首屏自己有骨架 / 转圈兜底。
     *
     * 需要区分「用户下拉」和「程序化刷新」（冷启缓存→网络、resume 重刷、换数据源）的页面覆写它，
     * 让后者静默加载：框架自己分不出这两者（[FeedViewModel.refresh] 不带来源），而**事后**把
     * `isRefreshing` 改回 false 是没用的 —— [androidx.swiperefreshlayout.widget.SwipeRefreshLayout]
     * 的 true→false 会播一次缩圈动画，反而留下一闪。所以这个决定必须在这里、赋值之前做。
     */
    protected open fun shouldShowRefreshSpinner(state: FeedUiState): Boolean =
        state.refresh is LoadState.Loading && state.hasLoadedOnce

    /** 屏幕上有内容时刷新失败的提示，默认轻提示出人话文案；子类可覆盖。 */
    protected open fun onRefreshFailedWithContent(throwable: Throwable) {
        val context = requireContext()
        FeedFramework.host.showMessage(
            context,
            humanReadableErrorOf(throwable) ?: getString(R.string.list_load_failed_tap_retry),
        )
    }

    /**
     * 异常 → 人话，走宿主统一的映射（[FeedHost.humanReadableError]：服务端 user_message 优先，
     * 断网 / 超时 / SSL / 反序列化分档取本地化文案）。宿主没装 / 映射自身出岔子（HttpException
     * 错误体已被上一次渲染消费掉等）/ 映射出空白时返回 null，调用方退回框架通用文案——错误提示
     * 这条路上不允许再抛出第二个异常，所以宿主实现即便违约抛了也在这里被吃掉。
     */
    protected fun humanReadableErrorOf(throwable: Throwable): String? =
        runCatching { FeedFramework.host.humanReadableError(requireContext(), throwable) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    /** 回到列表顶部（tab 双击、toolbar 点击等场景）。view 未创建时安全 no-op。 */
    fun scrollToTop() {
        _binding?.feedListView?.smoothScrollToPosition(0)
    }

    /** 回顶 + 重新刷新（底栏当前 tab 再点等场景，对齐 legacy ListFragment.forceRefresh）。 */
    fun forceRefresh() {
        // 宿主（FragmentLeft/FragmentHolder 等）视图重建时会重新 new 一份 fragments 数组，
        // 而 pager 复用的是 FragmentManager 恢复的旧实例——数组里这份孤儿实例永不 attach。
        // 无 view 时安全 no-op：孤儿实例上碰 feedViewModel 会在取 ViewModelStore 时抛 ISE
        if (_binding == null) return
        scrollToTop()
        feedViewModel.refresh()
    }

    /** 已自动接好 [FeedRenderer.spanSize] 的 GridLayoutManager。 */
    protected fun gridLayoutManager(spanCount: Int): GridLayoutManager = GridLayoutManager(requireContext(), spanCount).also { manager ->
        manager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = feedAdapter?.spanSizeAt(position, spanCount) ?: 1
        }
    }

    /** [state.items] 的 diff 已经全部提交给 RecyclerView 之后回调——此时 adapter 的
     * itemCount/内容才真正反映这份 state，[RecyclerView.findViewHolderForAdapterPosition]
     * 才可能对新插入的条目命中。diff 本身在后台线程算，submitList 调用完立刻查 ViewHolder
     * 大概率还是旧数据（构造函数级的时间竞争）；需要「精确感知新条目已经上屏」的场景
     * （如新评论发出后滚回顶部高亮）在子类覆写，而不是自己拍延迟猜时机。默认 no-op。 */
    protected open fun onListCommitted(state: FeedUiState) {}

    /** 显隐变更前记下的滚动锚点，等这次提交落地后按它把位置接回来（见 [applyItemVisibility]）。 */
    private var pendingVisibilityAnchor: VisibilityAnchor? = null

    /**
     * 记下的一张卡：身份 + 卡片顶部相对列表 paddingTop 的高度 + 当时的刷新代号。
     *
     * 用身份而不是下标：条目增删会让下标整体错位，身份不会。
     */
    private data class VisibilityAnchor(
        val identity: Any,
        val offset: Int,
        val generation: Int,
    )

    /**
     * 批量翻条目的 [FeedItem.hidden]（[transform] 原样返回入参表示这条不变），并把滚动位置接回去。
     *
     * 条目不会被摘走：它们留在 [FeedUiState.items] 里，身份和位置都不变，只是不参与渲染
     *（见 [FeedUiState.visibleItems]）。所以「设置改回去把条目放回来」不需要暂存表，也不需要为了
     * 放回来重新拉一次数据。
     *
     * 位置还原是必要的：DiffUtil 只保证「可见卡片的内容不变」，上方条目增删会让整段内容整体
     * 上移 / 下移。方向按隐藏条目数的增减判：
     * - 变多（藏起来）：锚点还压在内容区顶部（offset <= 0）说明被藏的都在这张卡上方，按住它位置
     *   不动；否则被藏的正是顶部那张，让下面的内容自然顶上来——硬按回原位只会在顶部留一块空白。
     * - 变少（放回来）：内容整体下移，一律按锚点按住。
     *
     * [transform] 在主线程逐条求值，必须只依赖条目自身的字段（「同一条目在两种设置下该不该
     * 出现」），不要在里面做 IO，也不要为了改标记重新请求数据。
     *
     * @return 是否真的改了列表。一条都没变时不发新状态，也不碰滚动位置。
     */
    protected fun applyItemVisibility(transform: (FeedItem) -> FeedItem): Boolean {
        val before = feedViewModel.uiState.value
        if (before.items.isEmpty()) return false
        val hiddenBefore = before.items.count { it.hidden }
        // 屏上位置必须在改标记之前取：改完 diff 会把布局动掉，那时再问「哪张卡原来在哪」已经晚了
        val onScreen = captureOnScreenPositions()
        var changed = false
        feedViewModel.mutateItems { items ->
            var mutated: ArrayList<FeedItem>? = null
            items.forEachIndexed { index, item ->
                val next = transform(item)
                if (next === item) return@forEachIndexed
                (mutated ?: ArrayList(items).also { mutated = it })[index] = next
                changed = true
            }
            mutated ?: items
        }
        if (!changed) return false

        val after = feedViewModel.uiState.value
        val visibleIdentities = after.items.asSequence()
            .filterNot { it.hidden }
            .mapTo(HashSet()) { it.identity }
        // 锚点取「最靠上、且改完之后仍然显示」的那张：藏起来的那张没得对，只能往下找
        val anchor = onScreen.sortedBy { it.second }.firstOrNull { it.first in visibleIdentities }
        val hiding = after.items.count { it.hidden } > hiddenBefore
        pendingVisibilityAnchor = if (anchor != null && (!hiding || anchor.second <= 0)) {
            VisibilityAnchor(anchor.first, anchor.second, before.refreshGeneration)
        } else {
            null
        }
        return true
    }

    /** 屏上每张卡的「身份 + 顶部相对 paddingTop 的高度」；视图没建 / 还没排版时是空表。 */
    private fun captureOnScreenPositions(): List<Pair<Any, Int>> {
        val listView = _binding?.feedListView ?: return emptyList()
        val adapter = feedAdapter ?: return emptyList()
        val shown = adapter.currentList
        val out = ArrayList<Pair<Any, Int>>(listView.childCount)
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i) ?: continue
            val position = listView.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            val item = shown.getOrNull(position) ?: continue
            out += item.identity to (child.top - listView.paddingTop)
        }
        return out
    }

    /** 按 [applyItemVisibility] 记下的锚点把位置接回去；没有锚点 / 换代 / 那张卡已经不在时是 no-op。 */
    private fun restoreVisibilityAnchor(state: FeedUiState) {
        val anchor = pendingVisibilityAnchor ?: return
        pendingVisibilityAnchor = null
        // 换代了就不再按旧锚点跳：那张卡属于上一代，位置没有参考意义
        if (state.refreshGeneration != anchor.generation) return
        val listView = _binding?.feedListView ?: return
        val adapter = feedAdapter ?: return
        val index = adapter.currentList.indexOfFirst { it.identity == anchor.identity }
        if (index < 0) return
        listView.scrollFeedItemToOffset(index, anchor.offset)
    }

    /** 当前 adapter 已完成提交的代号；重装列表时清空，首次提交保留视图恢复的滚动位置。 */
    private var lastCommittedGeneration: Int? = null

    /** [installList] 记下的 itemAnimator 真值（含子类在 onListReady 里关掉动画的情形）。 */
    private var listItemAnimator: RecyclerView.ItemAnimator? = null

    /**
     * 提交一整代新内容：先同步清空再整段插入，**不让 DiffUtil 参与**。
     *
     * `submitList(null)` 会走 AsyncListDiffer 的同步快路（整段 remove），紧接着对空表
     * `submitList(新表)` 也是同步快路（整段 insert）—— 两次都不排后台 diff、不产生 move。
     * 跨代 diff 的害处见 [FeedUiState.refreshGeneration]。
     *
     * 这一段还必须关掉 itemAnimator，理由有两层：
     * - 观感：整段 remove + 整段 insert 会被 DefaultItemAnimator 演成一轮淡出淡入，而全新卡还得
     *   等 Glide 出图，动画只会把「有的秒显、有的后到」放得更明显。整代替换的正确观感是
     *   「内容就地换掉」，不是表演。
     * - 稳定性：整段增删 + SGLM 的 predictive animation 正是 `:app` 的 `StaggeredManager`
     *   专门吞 IndexOutOfBounds 的那个组合，没必要在这条路上惹它。
     *
     * ⚠️ 恢复必须 post 到下一帧，不能在 submitList 的回调里就地恢复：RecyclerView 是在
     * **layout 时**才读 mItemAnimator 决定播不播动画的，而不是在 notifyItemRange* 那一刻；
     * 上面两次提交都走同步快路，回调在本帧内就跑完了，就地恢复等于什么都没关掉。
     * post 的这一帧里点赞恰好落地也只是少一次局部动画，不影响正确性。
     */
    private fun commitNewGeneration(
        adapter: FeedAdapter,
        displayList: List<FeedItem>,
        state: FeedUiState,
    ) {
        val listView = feedBinding.feedListView
        // 恢复值取 installList 记下的真值，**不要**在这里 `val a = listView.itemAnimator` 捕获后再装回：
        // 那样两次换代若落在同一帧内（恢复的 post 还没跑），第二次捕获到的就是第一次摘空后的 null，
        // 它的 post 会把 animator 永久设成 null。取真值则重入多少次都幂等。
        listView.itemAnimator = null
        adapter.submitList(null)
        adapter.submitList(displayList) {
            // view 可能在这一帧后就销毁；listView 是捕获的强引用，post 照常跑，只是往一个已 detach
            // 的列表上设回 animator——无害且不泄漏（listView 随 view 一起回收）。
            listView.post { listView.itemAnimator = listItemAnimator }
            afterListCommitted(
                adapter = adapter,
                state = state,
                resetScroll = true,
                triggerReveal = displayList.isNotEmpty(),
                isFullSwap = true,
            )
        }
    }

    /**
     * 两条提交路径的共同收口：按页面策略处理刷新回顶，再回调子类并补检触底预取。
     */
    private fun afterListCommitted(
        adapter: FeedAdapter,
        state: FeedUiState,
        resetScroll: Boolean = false,
        triggerReveal: Boolean = false,
        isFullSwap: Boolean = false,
    ) {
        // 旧 view / rebuildList 换下来的 adapter 仍可能有后台 diff 在收尾。
        if (feedAdapter !== adapter) return
        // 头插新条目也走 DiffUtil，它会保留旧卡片的 anchor，把新内容留在屏幕外。
        // 需要展示新首项的页面显式启用刷新回顶；翻页和局部修改不推进代号。
        // 只在 commit 后记代号：后续 submitList 可能抢先提交，取消前一次的回调。
        val refreshed = lastCommittedGeneration != null && lastCommittedGeneration != state.refreshGeneration
        if (resetScroll || (resetScrollOnRefresh && refreshed)) {
            resetToTop(feedBinding.feedListView)
        }
        lastCommittedGeneration = state.refreshGeneration
        restoreVisibilityAnchor(state)
        if (triggerReveal) {
            triggerFeedRevealIfEligible(feedBinding.feedListView, isFullSwap = isFullSwap)
        }
        onListCommitted(state)
        rearmPaginationIfNearEnd()
    }

    private fun triggerFeedRevealIfEligible(listView: RecyclerView, isFullSwap: Boolean) {
        if (!revealMotionEnabled || !isSystemMotionEnabled()) return
        val lm = listView.layoutManager
        if (lm is LinearLayoutManager && lm.orientation == RecyclerView.HORIZONTAL) return
        if (lm is StaggeredGridLayoutManager && lm.orientation == StaggeredGridLayoutManager.HORIZONTAL) return
        activeRevealHandle?.cancel(resetViews = true)
        activeRevealHandle = FeedFramework.host.animateFeedReveal(listView, isFullSwap = isFullSwap)
    }

    private fun cancelRevealAndChromeAnimations() {
        activeRevealHandle?.cancel(resetViews = true)
        activeRevealHandle = null
        skeletonFadeOutAnimator?.cancel()
        skeletonFadeOutAnimator = null
        stateFadeInAnimator?.cancel()
        stateFadeInAnimator = null
        _binding?.let { b ->
            b.feedSkeleton.alpha = 1f
            b.feedStateContainer.alpha = 1f
            b.feedStateContainer.translationY = 0f
        }
    }

    private fun isSystemMotionEnabled(): Boolean {
        val ctx = context ?: return false
        return Settings.Global.getFloat(
            ctx.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) != 0f
    }

    /**
     * 列表提交后补一次「触底预取」检查。
     *
     * 常规翻页完全由 [FeedAdapter] 的 onBind 点火。但刷新把翻过多页的长列表换成一个**短前缀**
     * （首页被 mapper 过滤后只剩几条）时，走的是 DiffUtil 路径：只派发尾部 remove，顶部幸存的
     * holder 内容没变**不会重新 bind**，短列表又填不满屏、滚不动，onNearEnd 从此不再有机会
     * 点火——分页就这样被静默吃掉（PR #1059 真机复现）。这里用与 onBind 相同的判据
     * （[FeedAdapter.isNearEnd]）看一眼当前最后可见位置，已在预取区就主动补一次 loadMore。
     *
     * 时机：提交回调里 RecyclerView 刚 requestLayout、还没排版，此时读到的是旧布局；等这次
     * layout 结束再查（[doOnNextLayout]）。没有 pending layout（diff 零派发）就直接查。
     * 重复触发无害：[FeedViewModel.loadMore] 自带 reachedEnd / 刷新中 / 单飞守卫。
     */
    private fun rearmPaginationIfNearEnd() {
        if (!canLoadMore(feedViewModel.uiState.value)) return
        val listView = _binding?.feedListView ?: return
        if (listView.isLayoutRequested) {
            listView.doOnNextLayout { checkNearEndNow() }
        } else {
            checkNearEndNow()
        }
    }

    private fun checkNearEndNow() {
        if (!canLoadMore(feedViewModel.uiState.value)) return
        // adapter 现取：rebuildList 可能已经换过一轮，别拿提交时那个
        val adapter = feedAdapter ?: return
        val listView = _binding?.feedListView ?: return
        // 屏上一条都没有时没有「最后可见位置」可判。这既可能是真的空，也可能是条目全被页面
        // 按设置隐藏了——后者不补一次就永远停在一片空白上（没有 onBind 点火）。
        // 重复调用无害：[FeedViewModel.loadMore] 自带 reachedEnd / 刷新中 / 单飞守卫。
        if (adapter.itemCount == 0) {
            feedViewModel.loadMore()
            return
        }
        val lastVisible = when (val manager = listView.layoutManager) {
            is FeedIndexedLayoutManager -> manager.findLastVisibleFeedPosition()
            is StaggeredGridLayoutManager -> manager.findLastVisibleItemPositions(null).max()
            is LinearLayoutManager -> manager.findLastVisibleItemPosition()
            else -> return
        }
        if (lastVisible != RecyclerView.NO_POSITION && adapter.isNearEnd(lastVisible)) {
            feedViewModel.loadMore()
        }
    }

    /**
     * 把列表确定性地拨回顶部，并清掉 LayoutManager 的跨代残留。
     *
     * 清空→重填**不会**让 [StaggeredGridLayoutManager] 忘掉上一代的状态，三样都得手动清，
     * 少一样就是一个用户看得见的 bug：
     * - span 偏移 / lookup 是上一代的残留：某一列以为自己已经填到某个 y，新一代首屏那一列
     *   顶部就空出一大块黑的。[StaggeredGridLayoutManager.invalidateSpanAssignments] 是唯一
     *   能清掉「位置 → 列」那张表的公开 API，但它**清不掉各列自己的行缓存**。
     * - 各列的行缓存（`Span.mCachedStart` / `Span.mCachedEnd`）也是上一代的残留：SGLM 只在
     *   onLayoutChildren 里、且 `getChildCount() > 0` 时才重写它们；`Span.getEndLine` 会把
     *   缓存值原样当这一列的起排 y（不做任何合理性检查），而 `getNextSpan` 永远把条目放进
     *   「行更小」的那一列 —— 残留值是正数时那一列会整个空着，直到另一列内容超过它。
     *   能把行缓存整体归零的公开口只有 `setSpanCount`（唯一会 `new Span[]` 的那个）。
     * - `scrollToPosition(0)` 只给位置、不给偏移，SGLM 会拿旧 anchor 去凑出一个偏移 → 刷完
     *   停在「顶部偏下」而不是顶部。必须用 `scrollToPositionWithOffset(0, 0)` 把偏移也定死。
     *
     * ⚠️ 归零必须排在回顶**之前**（反了就是拿旧行去定新位置），且必须在布局之外调用：
     * `setSpanCount` 第一句就是 `assertNotInLayoutOrScroll`，在 onLayoutChildren 里调会抛
     * IllegalStateException。本方法目前只从 `submitList` 的提交回调里进，满足这个前提。
     *
     * （[androidx.recyclerview.widget.GridLayoutManager] 继承自 [LinearLayoutManager]，走同一支。）
     */
    private fun resetToTop(listView: RecyclerView) {
        when (val manager = listView.layoutManager) {
            is StaggeredGridLayoutManager -> {
                // invalidateSpanAssignments 只清「位置 → 列」那张表，清不掉各列自己的行缓存
                // （Span.mCachedStart / mCachedEnd）—— 后者要靠下面的 setSpanCount 抖动重建 mSpans。
                manager.invalidateSpanAssignments()
                // 只有「回顶那一刻位置 0 还在屏上、且已滑出顶部」才需要重建列状态：这时 SGLM 会把
                // paddingTop - getDecoratedStart(item0)（正数）当锚点偏移，经 cacheReferenceLineAndClear
                // 写进各列的参考行，某一列于是拿到正的起排 y（下一代数据进来时那一列顶部空出一块）。
                // 列表本来就在顶部（下拉刷新的常态）时这个偏移是 0，两列参考行都还是 paddingTop，
                // 抖了也是白抖；位置 0 已被回收时 SGLM 走 mInvalidateOffsets 的干净分支，同样不用。
                val firstVisible = manager.findViewByPosition(0)
                // 竖向 SGLM 里 getDecoratedStart(item0) 等于 getDecoratedTop(item0) - topMargin
                // （getDecoratedStart 是 OrientationHelper 的方法，LayoutManager 上没有）。
                val firstStart = firstVisible?.let {
                    manager.getDecoratedTop(it) -
                        ((it.layoutParams as? RecyclerView.LayoutParams)?.topMargin ?: 0)
                }
                if (firstStart != null && firstStart < listView.paddingTop) {
                    // 动画进行中重建列状态会让 SGLM 内部计数对不上（表现为子视图被清空的空白屏）：
                    // 先摘掉 animator，下一帧再装回。commitNewGeneration 那条路进来时它已经是 null
                    // （它自己摘了并在 post 里装回），所以这里的 null 判断让它不会被重复摘两次。
                    val animator = listView.itemAnimator
                    if (animator != null) {
                        listView.itemAnimator = null
                    }
                    // 抖一下列数 = 重建 mSpans（各列行缓存整体归零）。同帧内两次调用，中间不会有
                    // 布局落地，最终列数不变。
                    val spanCount = manager.spanCount
                    manager.setSpanCount(spanCount + 1)
                    manager.setSpanCount(spanCount)
                    if (animator != null) {
                        listView.post { listView.itemAnimator = animator }
                    }
                }
                manager.scrollToPositionWithOffset(0, 0)
            }

            is LinearLayoutManager -> manager.scrollToPositionWithOffset(0, 0)
            else -> manager?.scrollToPosition(0)
        }
    }

    protected fun refreshEmptyState() {
        if (_binding == null) return
        val state = feedViewModel.uiState.value
        if (state.showEmptyState) render(state)
    }

    /** adapter 现取不缓存：[rebuildList] 换过 adapter 之后，长活的 uiState collector 不能再往旧的提交。 */
    private fun render(state: FeedUiState) {
        val adapter = feedAdapter ?: return
        // 页面按当前设置临时隐藏的条目（[FeedItem.hidden]）不进列表：它们仍留在 state.items 里，
        // 设置改回去就原地回来——既不用页面自己攒暂存表，也不用重新拉数据。
        val visibleItems = state.visibleItems
        val contentItems = transformDisplayItems(visibleItems, state)
        val displayList = when {
            !canLoadMore(state) -> contentItems
            state.append is LoadState.Loading || state.append is LoadState.Error ->
                contentItems + AppendFooterItem(state.append)
            // 自动翻页预算用完：还有下一页，footer 变「点击加载更多」等用户点
            state.appendPaused -> contentItems + AppendFooterItem(state.append, paused = true)
            else -> contentItems
        }
        // 整代替换（下拉刷新 / 冷启的缓存→网络）**且新旧两代真的会撕**时才绕开 DiffUtil，
        // 见 [FeedUiState.refreshGeneration] 和 [needsCleanSwapAcrossGenerations]。
        // adapter 还空着（首屏、旋转重建、rebuildList 换过 adapter）时没有「旧代」可撕。
        val wasEmpty = adapter.itemCount == 0
        val newGeneration = state.refreshGeneration != lastCommittedGeneration
        if (newGeneration && adapter.itemCount > 0 && displayList.isNotEmpty() &&
            needsCleanSwapAcrossGenerations(adapter.currentList, displayList)
        ) {
            commitNewGeneration(adapter, displayList, state)
        } else {
            val revealFromEmpty = wasEmpty && displayList.isNotEmpty()
            adapter.submitList(displayList) {
                afterListCommitted(
                    adapter = adapter,
                    state = state,
                    triggerReveal = revealFromEmpty,
                    isFullSwap = false,
                )
            }
        }

        val binding = feedBinding
        binding.feedRefreshLayout.isRefreshing = shouldShowRefreshSpinner(state)

        // 首屏加载态里分帧预建 ViewHolder：别让它们全挤在「数据到达后首次 layout」那一帧上，
        // 那一帧往往正压在别的动画上（UActivity 入场头部淡入）。见 [prewarmFirstScreen]。
        if (!prewarmedFirstScreen && state.showFullscreenLoading) {
            prewarmedFirstScreen = true
            prewarmFirstScreen(binding.feedListView)
        }

        // 首屏加载：瀑布流 → 骨架图，其它 → 转圈圈。骨架退场切入真实列表时做轻柔溶出，避免 0ms 硬切。
        val showSkeleton = skeletonEnabled && state.showFullscreenLoading
        updateSkeletonVisibility(binding, showSkeleton = showSkeleton, hasContent = displayList.isNotEmpty())
        val showSpinner = state.showFullscreenLoading && !showSkeleton
        binding.feedLoading.isVisible = showSpinner

        val hostErrorAction = if (state.showFullscreenError) {
            FeedFramework.host.errorAction(this, (state.refresh as LoadState.Error).throwable)
        } else {
            null
        }
        val stateText = when {
            // 错误分档到文案（离线/超时/服务端 user_message/鉴权/426 升级……）：
            // 若宿主动作明确无需重试（如 426 版本过旧），不拼「点击重试」，直接展示升级指引。
            state.showFullscreenError -> {
                val baseText = humanReadableErrorOf((state.refresh as LoadState.Error).throwable)
                when {
                    hostErrorAction?.hideRetryHint == true ->
                        baseText ?: getString(R.string.list_load_failed_tap_retry)
                    baseText != null -> "$baseText\n${getString(R.string.feed_error_tap_retry)}"
                    else -> getString(R.string.list_load_failed_tap_retry)
                }
            }
            state.showEmptyState -> emptyStateText
            else -> null
        }
        binding.feedStateText.isVisible = stateText != null
        binding.feedStateText.text = stateText
        binding.feedStateText.setOnClickListener(
            if (hostErrorAction?.hideRetryHint == true) {
                View.OnClickListener { hostErrorAction.onClick() }
            } else {
                View.OnClickListener { feedViewModel.refresh() }
            },
        )
        // 插画跟着文案走：空态=宿主给的那张(没给就不画),错误态=框架自带的路障锥,
        // 加载态(只有 spinner)隐藏。
        // imageTintList(onViewCreated 设的派生色)在 setImageResource 后保留,两张图共用同一 tint。
        val stateImage = when {
            state.showFullscreenError -> R.drawable.ic_feed_error
            state.showEmptyState -> FeedFramework.host.emptyStateImage(requireContext())
            else -> 0
        }
        if (stateImage != 0) {
            binding.feedEmptyImage.setImageResource(stateImage)
        }
        binding.feedEmptyImage.isVisible = stateImage != 0

        // 动作按钮：空态走页面自己的 action；全屏错误先看宿主定制动作（如 426 去更新），
        // 再回退网络类错误（断网/超时/SSL）的「去网络测试」，其余保持纯「点击重试」。
        val action = when {
            state.showEmptyState -> emptyStateAction
            hostErrorAction != null -> hostErrorAction.label to hostErrorAction.onClick
            state.showFullscreenError &&
                FeedFramework.host.shouldSuggestNetworkTest(
                    requireContext(),
                    (state.refresh as LoadState.Error).throwable,
                ) ->
                getString(R.string.feed_state_go_network_test) to {
                    FeedFramework.host.openNetworkTest(requireContext())
                }
            else -> null
        }
        binding.feedStateAction.isVisible = action != null
        if (action != null) {
            binding.feedStateAction.text = action.first
            binding.feedStateAction.setOnClickListener { action.second() }
        } else {
            binding.feedStateAction.setOnClickListener(null)
        }

        val showStateBox = showSpinner || stateText != null
        updateStateContainerVisibility(binding, showStateBox = showStateBox, animateIn = stateText != null)

        // 有内容兜底时的刷新失败只提示一次，不打断浏览；已消费标记在 VM（旋转重建不重复提示）
        val refreshError = state.refresh as? LoadState.Error
        if (refreshError != null && state.items.isNotEmpty() &&
            feedViewModel.shouldNotifyRefreshError(refreshError)
        ) {
            onRefreshFailedWithContent(refreshError.throwable)
        }
    }

    private fun updateSkeletonVisibility(
        binding: FragmentFeedBinding,
        showSkeleton: Boolean,
        hasContent: Boolean,
    ) {
        val skeleton = binding.feedSkeleton
        if (showSkeleton) {
            skeletonFadeOutAnimator?.cancel()
            skeletonFadeOutAnimator = null
            skeleton.alpha = 1f
            skeleton.isVisible = true
            return
        }
        if (!skeleton.isVisible) return
        if (hasContent && revealMotionEnabled && isSystemMotionEnabled()) {
            // 淡出已在播时不要因首屏二次 render（补页/收藏态同步）重启计时器。
            if (skeletonFadeOutAnimator != null) return
            val anim = skeleton.animate()
                .alpha(0f)
                .setDuration(SKELETON_FADEOUT_MS)
                .withEndAction {
                    skeletonFadeOutAnimator = null
                    if (_binding === binding) {
                        skeleton.isVisible = false
                        skeleton.alpha = 1f
                    }
                }
            skeletonFadeOutAnimator = anim
            anim.start()
        } else {
            skeletonFadeOutAnimator?.cancel()
            skeletonFadeOutAnimator = null
            skeleton.isVisible = false
            skeleton.alpha = 1f
        }
    }

    private fun updateStateContainerVisibility(
        binding: FragmentFeedBinding,
        showStateBox: Boolean,
        animateIn: Boolean,
    ) {
        val container = binding.feedStateContainer
        if (!showStateBox) {
            stateFadeInAnimator?.cancel()
            stateFadeInAnimator = null
            container.isVisible = false
            container.alpha = 1f
            container.translationY = 0f
            return
        }
        if (container.isVisible) return
        container.isVisible = true
        if (animateIn && revealMotionEnabled && isSystemMotionEnabled()) {
            stateFadeInAnimator?.cancel()
            val offsetPx = 8f * resources.displayMetrics.density
            container.alpha = 0f
            container.translationY = offsetPx
            val anim = container.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(STATE_FADEIN_MS)
                .withEndAction {
                    stateFadeInAnimator = null
                    if (_binding === binding) {
                        container.alpha = 1f
                        container.translationY = 0f
                    }
                }
            stateFadeInAnimator = anim
            anim.start()
        } else {
            container.alpha = 1f
            container.translationY = 0f
        }
    }

    /**
     * 首屏加载态里分帧预建 ViewHolder。
     *
     * 目标不是「提前加载」而是**把首帧的建期开销挪出那一帧**：首次 `onLayoutChildren` 里
     * `createViewHolder` 是同步的，N 张卡 × 20~30ms 会整段占住主线程；而 UActivity 的入场头部
     * 淡入正好跑在那一段上（legacy View 动画按墙钟推进，主线程一停就冻住、恢复时直接跳）。
     * 预建过的 holder 进 pool，首次 layout 命中它 → 只走 bind（实测 1~2ms/卡）。
     *
     * 分帧（每帧 [PREWARM_PER_FRAME] 张）而不是一口气建完：加载态的骨架 shimmer 也是动画，
     * 一口气建 8 张是 200ms 级空白；分帧把它切成几次 ~60ms 的小顿 —— 加载态用户本来就在等，
     * 这个代价比入场淡入冻住再跳小得多。
     *
     * 数据一到就停手（[FeedViewModel.uiState] 的 showFullscreenLoading 变 false）：此后预建
     * 会和真正要发生的首次 layout 抢主线程，得不偿失。
     */
    private fun prewarmFirstScreen(listView: RecyclerView) {
        val itemClass = firstScreenPrewarmItemClass ?: return
        val count = firstScreenPrewarmCount
        val perFrame = prewarmPerFrame
        if (count <= 0 || perFrame <= 0) return
        val adapter = feedAdapter ?: return
        val viewType = adapter.viewTypeOf(itemClass) ?: return
        val pool = listView.recycledViewPool
        // pool 每个 viewType 默认只留 5 个，而我们是分帧一张张塞的（单次 count 很小）——
        // 不在入口一次性把上限抬到总量，第 6 个起会被直接丢掉，那几张卡仍会在提交后现建；
        // 预建量不超过默认上限时不覆写，避免把默认池容量压小。
        if (count > DEFAULT_RECYCLED_POOL_MAX) {
            pool.setMaxRecycledViews(viewType, count)
        }
        var remaining = count
        val step = object : Runnable {
            override fun run() {
                if (remaining <= 0 || _binding == null) return
                if (!feedViewModel.uiState.value.showFullscreenLoading) return
                // rebuildList 换了 adapter：viewType 的含义跟着换了，旧的 viewType 不能再用
                if (feedAdapter !== adapter) return
                val n = minOf(perFrame, remaining)
                adapter.prewarm(listView, pool, viewType, n)
                remaining -= n
                if (remaining > 0) listView.postOnAnimation(this)
            }
        }
        listView.postOnAnimation(step)
    }

    private companion object {
        /** 空态 / 错误态插画的 tint 透明度（0.6f 的 8bit 值）：像插画而不是实心色块。 */
        private const val EMPTY_IMAGE_ALPHA = 153

        /** RecyclerView.RecycledViewPool 单 viewType 默认上限（见 RecycledViewPool.DEFAULT_MAX_SCRAP）。 */
        private const val DEFAULT_RECYCLED_POOL_MAX = 5

        /** 首屏预建几张：够铺满一屏即可（见 [prewarmFirstScreen]）。 */
        private const val FIRST_SCREEN_PREWARM = 8

        /** 每帧预建几张：建 1 张 ~20~30ms，2 张≈一帧多一点，不至于让骨架 shimmer 明显停住。 */
        private const val PREWARM_PER_FRAME = 2
        private const val SKELETON_FADEOUT_MS = 140L
        private const val STATE_FADEIN_MS = 170L
    }
}
