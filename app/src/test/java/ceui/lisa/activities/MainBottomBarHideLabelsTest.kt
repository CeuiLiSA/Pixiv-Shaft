package ceui.lisa.activities

import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.coordinatorlayout.widget.CoordinatorLayout
import ceui.lisa.R
import ceui.lisa.databinding.ActivityCoverBinding
import ceui.lisa.fragments.SettingsCatalog
import ceui.lisa.utils.Settings
import ceui.pixiv.witstudio.widget.WitLiquidGlassTabBar
import com.google.android.material.navigation.NavigationBarView
import com.google.gson.Gson
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * 「隐藏底栏文字」（#1491）的设置与首页底栏契约测试：
 * 1. 新装与旧版升级均默认关闭，开启后可序列化持久化；
 * 2. 设置搜索可命中外观分类下的 `bottom_bar_hide_labels`；
 * 3. 液态玻璃悬浮与固定旧版底栏均支持实时热切换 `LABEL_VISIBILITY_UNLABELED` / `LABEL_VISIBILITY_AUTO`；
 * 4. 隐藏文字后悬浮底栏宽度不再被长英文标题撑宽，且图标在页签内垂直居中、文字不显示。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainBottomBarHideLabelsTest {

    private var prevSettings: Settings? = null

    @Before
    fun setUp() {
        prevSettings = Shaft.sSettings
    }

    @After
    fun tearDown() {
        Shaft.sSettings = prevSettings
    }

    @Test
    fun `新装与旧版升级均默认关闭且支持持久化`() {
        assertFalse(Settings().isBottomBarHideLabels)

        val legacy = Gson().fromJson("{\"bottomBarHideOnScroll\":false}", Settings::class.java)
        assertFalse(legacy.isBottomBarHideLabels)
        assertFalse(legacy.isBottomBarHideOnScroll)

        val enabled = Settings().apply { isBottomBarHideLabels = true }
        val restored = Gson().fromJson(Gson().toJson(enabled), Settings::class.java)
        assertTrue(restored.isBottomBarHideLabels)
    }

    @Test
    fun `设置搜索可命中隐藏底栏文字开关`() {
        val context = RuntimeEnvironment.getApplication()
        val queries = listOf("隐藏底栏文字", "底栏文字", "仅图标", "bottom bar", "label", "hide")
        for (query in queries) {
            val hits = SettingsCatalog.search(context, query)
            assertTrue(
                "搜索 '$query' 应命中 bottom_bar_hide_labels，实际命中: ${hits.map { it.rowId }}",
                hits.any { it.rowId == R.id.bottom_bar_hide_labels && it.category === SettingsCatalog.APPEARANCE },
            )
        }
    }

    @Test
    fun `液态玻璃与固定底栏均可实时热切换隐藏文字且紧凑居中`() {
        val settings = Settings().apply {
            bottomBarStyle = Settings.BOTTOM_BAR_STYLE_LIQUID_GLASS
            isBottomBarHideLabels = false
        }
        Shaft.sSettings = settings

        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val binding = ActivityCoverBinding.inflate(LayoutInflater.from(context))
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        ReflectionHelpers.setField(activity, "baseBind", binding)

        val menu = binding.navigationView.menu
        menu.add(Menu.NONE, R.id.action_1, Menu.NONE, "Recommended").setIcon(R.drawable.ic_tuijian)
        menu.add(Menu.NONE, R.id.action_2, Menu.NONE, "Discover").setIcon(R.drawable.ic_discover)
        menu.add(Menu.NONE, R.id.action_3, Menu.NONE, "What's New").setIcon(R.drawable.ic_dongtai)
        menu.add(Menu.NONE, R.id.action_5, Menu.NONE, "Me").setIcon(R.drawable.ic_me)

        fun layoutRoot() {
            binding.root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            binding.root.layout(0, 0, 1080, 1920)
        }

        // 1. 液态玻璃默认开启文字：先布局让 coordinatorLayout 拿到 1080px 宿主宽度，再应用样式测算
        layoutRoot()
        ReflectionHelpers.callInstanceMethod<Void>(activity, "applyBottomBarStyle")
        layoutRoot()
        assertEquals(NavigationBarView.LABEL_VISIBILITY_AUTO, binding.navigationView.labelVisibilityMode)
        val widthWithLabels = (binding.bottomBarFrame.layoutParams as CoordinatorLayout.LayoutParams).width
        assertTrue(
            "Expected non-zero label width when labels visible",
            WitLiquidGlassTabBar.measureMaxTabLabelWidthPx(binding.navigationView) > 0f,
        )

        // 2. 热切为隐藏文字：立即进入 UNLABELED、标签测量归零、悬浮胶囊收窄到紧凑宽度
        settings.isBottomBarHideLabels = true
        ReflectionHelpers.callInstanceMethod<Void>(activity, "applyBottomBarStyle")
        layoutRoot()
        assertEquals(NavigationBarView.LABEL_VISIBILITY_UNLABELED, binding.navigationView.labelVisibilityMode)
        assertEquals(0f, WitLiquidGlassTabBar.measureMaxTabLabelWidthPx(binding.navigationView), 0f)
        val widthWithoutLabels = (binding.bottomBarFrame.layoutParams as CoordinatorLayout.LayoutParams).width
        assertTrue(
            "Hiding long labels should allow compact pill width ($widthWithoutLabels <= $widthWithLabels)",
            widthWithoutLabels <= widthWithLabels,
        )

        // 验证每个页签内所有 TextView 都不可见，且图标在页签内垂直居中
        val menuView = binding.navigationView.getChildAt(0) as ViewGroup
        assertEquals(4, menuView.childCount)
        for (i in 0 until menuView.childCount) {
            val itemView = menuView.getChildAt(i)
            val labels = collectViews<TextView>(itemView)
            assertTrue("Expected label views inside NavigationBarItemView", labels.isNotEmpty())
            for (label in labels) {
                assertFalse(
                    "Tab $i label '${label.text}' should be hidden in UNLABELED mode",
                    isVisibleWithin(label, itemView),
                )
            }
            val icon = collectViews<ImageView>(itemView).first()
            val iconCenterY = centerYRelativeTo(icon, itemView)
            val itemCenterY = itemView.height / 2f
            assertTrue(
                "Tab $i icon should stay vertically centered (iconCenterY=$iconCenterY, itemCenterY=$itemCenterY)",
                abs(iconCenterY - itemCenterY) <= 4f,
            )
        }

        // 3. 切到固定（旧版）底栏再关闭隐藏文字：不因 styleKey 冲突漏刷新，立即恢复 AUTO
        settings.bottomBarStyle = Settings.BOTTOM_BAR_STYLE_CLASSIC
        ReflectionHelpers.callInstanceMethod<Void>(activity, "applyBottomBarStyle")
        assertEquals(NavigationBarView.LABEL_VISIBILITY_UNLABELED, binding.navigationView.labelVisibilityMode)

        settings.isBottomBarHideLabels = false
        ReflectionHelpers.callInstanceMethod<Void>(activity, "applyBottomBarStyle")
        assertEquals(NavigationBarView.LABEL_VISIBILITY_AUTO, binding.navigationView.labelVisibilityMode)
    }

    private inline fun <reified T : View> collectViews(root: View): List<T> {
        val result = ArrayList<T>()
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is T) result += view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
            }
        }
        return result
    }

    private fun isVisibleWithin(child: View, ancestor: View): Boolean {
        var current: View? = child
        while (current != null && current !== ancestor) {
            if (current.visibility != View.VISIBLE) return false
            current = current.parent as? View
        }
        return true
    }

    private fun centerYRelativeTo(child: View, ancestor: View): Float {
        var top = child.top.toFloat()
        var current = child.parent
        while (current is View && current !== ancestor) {
            top += current.top
            current = current.parent
        }
        return top + child.height / 2f
    }
}
