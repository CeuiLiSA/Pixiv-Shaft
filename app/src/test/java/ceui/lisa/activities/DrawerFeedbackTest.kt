package ceui.lisa.activities

import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.MutableLiveData
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.utils.Settings
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.chat.ui.DemoChatListFragment
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.navigation.TemplateRouteFactory
import ceui.pixiv.ui.navigation.drawer.DrawerCustomization
import ceui.pixiv.ui.navigation.drawer.DrawerEntry
import ceui.pixiv.ui.navigation.drawer.DrawerGatesSource
import ceui.pixiv.ui.navigation.drawer.DrawerItem
import ceui.pixiv.ui.navigation.drawer.DrawerMenuBinder
import ceui.pixiv.ui.navigation.drawer.DrawerMenuListView
import ceui.pixiv.ui.navigation.drawer.DrawerMenuStore
import ceui.pixiv.ui.navigation.drawer.DrawerMenuViewModel
import ceui.pixiv.ui.navigation.drawer.DrawerRowView
import ceui.pixiv.ui.navigation.drawer.DrawerSection
import ceui.pixiv.ui.navigation.drawer.DrawerSheetLayout
import ceui.pixiv.ui.navigation.drawer.DrawerTileView
import ceui.pixiv.ui.navigation.drawer.toItems
import ceui.pixiv.witstudio.theme.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w320dp-notnight")
class DrawerFeedbackTest {
    private val account = ReflectionHelpers.getField<MutableLiveData<AccountResponse>>(SessionManager, "_loggedInAccount")
    private val original = account.value
    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
    private val gates = DrawerGatesSource(SessionManager, RemoteAppConfig(), ProfileManager(RuntimeEnvironment.getApplication()))
    private val settings = Settings()
    private lateinit var viewModel: DrawerMenuViewModel
    private val opened = mutableListOf<DrawerEntry>()

    @Before
    fun setUp() {
        viewModel = DrawerMenuViewModel(DrawerMenuStore(SettingsProvider { settings }) {}, gates)
    }

    @After
    fun restoreAccount() {
        account.value = original
    }

    private fun logIn(uid: Long?) {
        account.value = uid?.let { AccountResponse(access_token = "test", user = User(id = it)) }
        viewModel.refresh()
    }

    /** 高度给足，一次把全部条目都布局出来。 */
    private fun render(widthDp: Int = 240): DrawerMenuListView = DrawerMenuListView(context).apply {
        listener = DrawerMenuBinder(this, viewModel) { opened += it }
        submit(viewModel.uiState.value.toItems())
        measure(
            View.MeasureSpec.makeMeasureSpec(context.dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(context.dp(12000), View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun View.texts(): List<TextView> = when (this) {
        is TextView -> listOf(this)
        is android.view.ViewGroup -> children.flatMap { it.texts() }.toList()
        else -> emptyList()
    }

    private fun DrawerMenuListView.row(entry: DrawerEntry): DrawerRowView? =
        children.filterIsInstance<DrawerRowView>().firstOrNull { row ->
            row.texts().any { it.text.toString() == context.getString(entry.titleRes) }
        }

    @Test
    fun `反馈入口是最后一行，点开是与开发者的私聊`() {
        logIn(123L)
        val list = render()
        val row = list.row(DrawerEntry.DEVELOPER_FEEDBACK)
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        ReflectionHelpers.setField(activity, "mContext", activity)
        activity.drawerGates = gates
        if (BuildConfig.IS_LITE) {
            assertNull(row)
            activity.handleDrawerAction(R.id.nav_developer_feedback)
            assertNull(shadowOf(activity).nextStartedActivity)
            return
        }
        assertEquals(DrawerEntry.DEVELOPER_FEEDBACK, (viewModel.uiState.value.toItems().last() as DrawerItem.Row).entry)
        assertTrue(requireNotNull(row).performClick())
        assertEquals(listOf(DrawerEntry.DEVELOPER_FEEDBACK), opened)

        activity.handleDrawerAction(opened.single().actionId)
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(TemplateActivity::class.java.name, intent.component?.className)
        val route = TemplateRoute.fromKey(intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertEquals(TemplateRoute.CHAT, route)
        val chat = TemplateRouteFactory.create(requireNotNull(route), intent) as DemoChatListFragment
        assertEquals(31660292L, chat.requireArguments().getLong(DemoChatListFragment.ARG_PEER_UID))
    }

    @Test
    fun `换到开发者自己的账号或登出后反馈入口消失`() {
        logIn(123L)
        assertEquals(!BuildConfig.IS_LITE, render().row(DrawerEntry.DEVELOPER_FEEDBACK) != null)
        logIn(31660292L)
        assertNull(render().row(DrawerEntry.DEVELOPER_FEEDBACK))
        logIn(null)
        assertNull(render().row(DrawerEntry.DEVELOPER_FEEDBACK))
    }

    @Test
    @Config(qualifiers = "ru-w320dp-night")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `俄语两倍字体下标题换行而不截断，编辑控件不出界`() {
        val oldScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            logIn(123L)
            for (editing in listOf(false, true)) {
                viewModel.setEditing(editing)
                val list = render()
                val tiles = list.children.filterIsInstance<DrawerTileView>().toList()
                assertEquals(DrawerCustomization.DEFAULT_QUICK.size, tiles.size)
                tiles.forEach { tile ->
                    assertEquals("大字体下常用快捷卡应退回单列", list.width, tile.width)
                    tile.texts().filter { it.isVisible && it.text.isNotEmpty() }.forEach { title ->
                        for (line in 0 until title.lineCount) {
                            assertEquals(title.text.toString(), 0, title.layout.getEllipsisCount(line))
                        }
                        assertTrue(title.bottom <= tile.height)
                    }
                    tile.children.filter { it.isVisible }.forEach {
                        assertTrue(it.left >= 0 && it.right <= tile.width)
                    }
                }
                val rows = list.children.filterIsInstance<DrawerRowView>().toList()
                assertTrue(rows.size > 15)
                rows.forEach { row ->
                    row.texts().filter { it.isVisible && it.text.isNotEmpty() }.forEach { title ->
                        for (line in 0 until title.lineCount) {
                            assertEquals(title.text.toString(), 0, title.layout.getEllipsisCount(line))
                        }
                        assertTrue(title.bottom <= row.height)
                    }
                    row.children.filter { it.isVisible }.forEach {
                        assertTrue(it.left >= 0 && it.right <= row.width)
                    }
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(oldScale)
        }
    }

    @Test
    fun `编辑态隐藏的行进入已隐藏并可恢复`() {
        logIn(123L)
        viewModel.setEditing(true)
        val fans = context.getString(DrawerEntry.FANS.titleRes)
        fun click(description: Int) {
            val target = requireNotNull(render().row(DrawerEntry.FANS)).children
                .first { it.contentDescription == context.getString(description, fans) }
            assertTrue(target.performClick())
        }
        click(R.string.drawer_cd_hide)
        assertEquals(listOf(DrawerEntry.FANS), viewModel.uiState.value.layout.hidden)
        assertTrue(viewModel.uiState.value.customized)
        click(R.string.drawer_cd_show)
        assertTrue(viewModel.uiState.value.layout.hidden.isEmpty())
        assertFalse(viewModel.uiState.value.customized)
        assertTrue("编辑态点整行不跳转", opened.isEmpty())
    }

    @Test
    fun `读屏的上移下移与拖动等价，且不越过分组边界`() {
        logIn(123L)
        viewModel.setEditing(true)
        val records = { viewModel.uiState.value.layout.sections.first { it.section.key == "records" }.entries }
        val first = records().first()
        val second = records()[1]
        assertTrue(requireNotNull(render().row(first)).performAccessibilityAction(R.id.drawer_a11y_move_up, null))
        assertEquals("已经在组首，上移无效", first, records().first())
        assertTrue(requireNotNull(render().row(first)).performAccessibilityAction(R.id.drawer_a11y_move_down, null))
        assertEquals(listOf(second, first), records().take(2))
    }

    @Test
    fun `常用固定满后不再接受新的`() {
        logIn(123L)
        val rest = DrawerEntry.entries - DrawerCustomization.DEFAULT_QUICK.toSet()
        val candidates = rest.filter { gates.current().allows(it) }
        val room = DrawerCustomization.MAX_QUICK - DrawerCustomization.DEFAULT_QUICK.size
        candidates.take(room).forEach { assertTrue(viewModel.pin(it)) }
        assertFalse(viewModel.pin(candidates[room]))
        assertEquals(DrawerCustomization.MAX_QUICK, viewModel.uiState.value.layout.quick.size)
    }

    @Test
    fun `未读数只在浏览态显示`() {
        logIn(123L)
        viewModel.setUnreadCount(120)
        val shown = { render().texts().any { it.isVisible && it.text.toString() == "99+" } }
        assertTrue(shown())
        viewModel.setEditing(true)
        assertFalse(shown())
    }

    /** 只露出 [heightDp] 高，其余靠滚动；关掉列表动画，断言的是落定后的样子。 */
    private fun viewport(heightDp: Int): DrawerMenuListView = DrawerMenuListView(context).apply {
        itemAnimator = null
        listener = DrawerMenuBinder(this, viewModel) { opened += it }
        submit(viewModel.uiState.value.toItems())
        relayout(heightDp)
    }

    private fun DrawerMenuListView.relayout(heightDp: Int) {
        measure(
            View.MeasureSpec.makeMeasureSpec(context.dp(312), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(context.dp(heightDp), View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, measuredWidth, measuredHeight)
    }

    @Test
    fun `抽屉合上途中被回收的条目，再次出现时不带残留位移`() {
        logIn(123L)
        viewModel.setEditing(true)
        (DrawerEntry.defaultsOf(DrawerSection.MINE)).take(8).forEach(viewModel::hide)
        val list = viewport(500)
        list.scrollBy(0, 100_000)
        // 滑动合上抽屉：先跟手位移，合上后退出编辑，末尾的「已隐藏」整组被回收
        list.reveal(0.2f)
        viewModel.setEditing(false)
        list.submit(viewModel.uiState.value.toItems())
        list.relayout(500)
        // 再次拉开并从头翻到尾
        list.reveal(1f)
        list.scrollBy(0, -100_000)
        repeat(40) {
            list.children.forEach { assertEquals(0f, it.translationX, 0f) }
            list.scrollBy(0, context.dp(60))
        }
    }

    @Test
    fun `与屏外缓存里的邻居换位后，分段圆角仍与位置一致`() {
        logIn(123L)
        viewModel.setEditing(true)
        val section = viewModel.uiState.value.layout.sections.first()
        val last = section.entries.last()
        val beforeLast = section.entries[section.entries.size - 2]
        val list = viewport(500)
        // 先让组末行露面，再往回滚到它刚好出屏：此时它躺在 RecyclerView 的缓存里
        while (list.row(last) == null) list.scrollBy(0, context.dp(20))
        while (list.row(last) != null) list.scrollBy(0, -context.dp(4))
        assertTrue(requireNotNull(list.row(beforeLast)).performAccessibilityAction(R.id.drawer_a11y_move_down, null))
        list.relayout(500)
        list.scrollBy(0, context.dp(120))

        val items = viewModel.uiState.value.toItems()
        val rows = list.children.filterIsInstance<DrawerRowView>().toList()
        assertTrue(rows.isNotEmpty())
        rows.forEach { row ->
            val item = items[list.getChildAdapterPosition(row)] as DrawerItem.Row
            val expected = when {
                item.total <= 1 -> 0
                item.index == 0 -> 1
                item.index == item.total - 1 -> 2
                else -> 3
            }
            assertEquals(item.entry.key, expected, ReflectionHelpers.getField<Int>(row, "segment"))
        }
    }

    @Test
    fun `滚动途中回流的新状态不会让列表崩溃`() {
        logIn(123L)
        viewModel.setEditing(true)
        val list = viewport(500)
        // 刚松手的行还在归位动画里就被甩出屏幕：clearView 会在滚动过程中提交顺序，状态随即回流
        var fired = false
        list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = Unit
            override fun onChildViewDetachedFromWindow(view: View) {
                if (fired) return
                fired = true
                viewModel.hide(DrawerEntry.ABOUT)
                list.submit(viewModel.uiState.value.toItems())
            }
        })
        list.scrollBy(0, context.dp(400))
        assertTrue(fired)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(viewModel.uiState.value.toItems().size, list.adapter?.itemCount)
    }

    @Test
    fun `抽屉容器保证 64dp 最小留白且大屏封顶 296dp`() {
        fun measureDrawer(screenWidthDp: Int, startCutoutDp: Int = 0): Int {
            val drawer = DrawerLayout(context)
            val content = View(context)
            drawer.addView(content, DrawerLayout.LayoutParams(DrawerLayout.LayoutParams.MATCH_PARENT, DrawerLayout.LayoutParams.MATCH_PARENT))
            val sheet = DrawerSheetLayout(context).apply {
                startCutoutPx = context.dp(startCutoutDp)
            }
            drawer.addView(
                sheet,
                DrawerLayout.LayoutParams(
                    DrawerLayout.LayoutParams.MATCH_PARENT,
                    DrawerLayout.LayoutParams.MATCH_PARENT,
                    Gravity.START,
                ),
            )
            drawer.measure(
                View.MeasureSpec.makeMeasureSpec(context.dp(screenWidthDp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(context.dp(800), View.MeasureSpec.EXACTLY),
            )
            return sheet.measuredWidth
        }

        assertEquals("320dp 屏应留出 64dp 主页", context.dp(256), measureDrawer(320))
        assertEquals("360dp 屏应留出 64dp 主页而非占满 93%", context.dp(296), measureDrawer(360))
        assertEquals("412dp 屏应封顶 296dp", context.dp(296), measureDrawer(412))
        assertEquals("横屏挖孔补足宽度且不越界", context.dp(332), measureDrawer(800, startCutoutDp = 36))
    }

    @Test
    fun `常用快捷卡在 296dp 抽屉内排成 2 列并齐高，右列左缘在中线左侧`() {
        logIn(123L)
        // 296dp 抽屉减去两侧各 12dp padding = 272dp 内容宽
        val list = render(widthDp = 272)
        val tiles = list.children.filterIsInstance<DrawerTileView>().toList()
        assertEquals(4, tiles.size)
        val (t0, t1, t2, t3) = tiles
        assertEquals(0, t0.left)
        assertEquals(context.dp(8), t1.left - t0.right)
        assertEquals(list.width, t1.right)
        assertEquals("同行两张卡应齐高", t0.height, t1.height)
        assertEquals("两行之间应保留 8dp 竖向间距", context.dp(8), t2.top - t0.bottom)
        assertEquals(t2.height, t3.height)
        assertTrue("360dp 屏上右列左缘应在屏幕中线 180dp 左侧", t1.left + context.dp(12) < context.dp(180))
    }
}
