package ceui.pixiv.ui.navigation.drawer

import ceui.lisa.utils.Settings
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.ABOUT
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.DISCOVERY
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.DOWNLOADS
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.EVENT_HISTORY
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.FANS
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.HISTORY
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.ILLUST_BOOKMARKS
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.MUTED
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.NOTIFICATIONS
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.SETTINGS
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.SNAPSHOTS
import ceui.pixiv.ui.navigation.drawer.DrawerEntry.WATCHLIST
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DrawerCustomizationTest {

    private val github = DrawerGates(
        isLite = false,
        isDebug = false,
        discoveryReady = true,
        referralEnabled = true,
        feedbackEnabled = true,
    )
    private val lite = github.copy(isLite = true, feedbackEnabled = false)
    private val default = DrawerCustomization.DEFAULT

    private fun DrawerCustomization.rows(section: DrawerSection, gates: DrawerGates = github) =
        layout(gates).sections.firstOrNull { it.section == section }?.entries.orEmpty()

    @Test
    fun `每个有资格的入口恰好出现一次`() {
        for (gates in listOf(github, lite, github.copy(isDebug = true))) {
            val layout = default.hide(FANS).pin(WATCHLIST).layout(gates)
            val shown = layout.quick + layout.sections.flatMap { it.entries } + layout.hidden
            assertEquals(DrawerEntry.entries.filter(gates::allows).toSet(), shown.toSet())
            assertEquals(shown.size, shown.toSet().size)
        }
    }

    @Test
    fun `Lite 渠道不出现借号与社区入口`() {
        val shown = default.layout(lite).sections.flatMap { it.entries }
        assertTrue(shown.none { it.section == DrawerSection.USAGE || it.section == DrawerSection.EXPERIMENTAL })
        assertFalse(DrawerEntry.PUBLISH_ILLUST in shown)
        assertFalse(DrawerEntry.DEVELOPER_FEEDBACK in shown)
    }

    @Test
    fun `隐藏后恢复回到原来的位置`() {
        val hidden = default.hide(SNAPSHOTS)
        assertFalse(SNAPSHOTS in hidden.rows(DrawerSection.RECORDS))
        assertEquals(listOf(SNAPSHOTS), hidden.layout(github).hidden)
        assertEquals(default, hidden.show(SNAPSHOTS))
    }

    @Test
    fun `隐藏常用入口会同时移出常用，恢复后回到分组而不是常用`() {
        val restored = default.hide(HISTORY).show(HISTORY)
        assertFalse(HISTORY in restored.layout(github).quick)
        assertEquals(HISTORY, restored.rows(DrawerSection.RECORDS).first())
    }

    @Test
    fun `清空常用与从没改过是两回事`() {
        val cleared = DrawerCustomization.DEFAULT_QUICK.fold(default) { acc, entry -> acc.unpin(entry) }
        assertTrue(cleared.layout(github).quick.isEmpty())
        assertTrue(DrawerCustomization.decode(cleared.encode()).layout(github).quick.isEmpty())
    }

    @Test
    fun `分组排序不挪动看不见的入口`() {
        // 下载与历史固定在常用、通知被隐藏：拖的只是剩下几行
        val base = default.hide(NOTIFICATIONS)
        val dragged = base.reorderSection(DrawerSection.RECORDS, listOf(EVENT_HISTORY, SNAPSHOTS, MUTED))
        assertEquals(listOf(EVENT_HISTORY, SNAPSHOTS, MUTED), dragged.rows(DrawerSection.RECORDS))
        assertEquals(
            listOf(HISTORY, DOWNLOADS, EVENT_HISTORY, NOTIFICATIONS, SNAPSHOTS, MUTED),
            dragged.show(NOTIFICATIONS).unpin(HISTORY).unpin(DOWNLOADS).rows(DrawerSection.RECORDS),
        )
    }

    @Test
    fun `拖回默认顺序就不再算自定义`() {
        val rows = default.rows(DrawerSection.OTHERS)
        val moved = default.reorderSection(DrawerSection.OTHERS, rows.reversed())
        assertTrue(moved != default)
        assertEquals(default, moved.reorderSection(DrawerSection.OTHERS, rows))
        val quick = DrawerCustomization.DEFAULT_QUICK
        assertEquals(default, default.reorderQuick(quick.reversed()).reorderQuick(quick))
    }

    @Test
    fun `存档之后新增的入口落在默认邻居后面`() {
        // 旧版本存档：那时还没有「离线快照」与「浏览历史」
        val old = """{"order":{"records":["event_history","muted","notifications","downloads"]}}"""
        val rows = DrawerCustomization.decode(old).copy(quick = emptyList()).rows(DrawerSection.RECORDS)
        assertEquals(listOf(HISTORY, EVENT_HISTORY, MUTED, NOTIFICATIONS, DOWNLOADS, SNAPSHOTS), rows)
    }

    @Test
    fun `门控恢复后入口回到用户放的位置`() {
        val custom = default.pin(DISCOVERY)
        assertFalse(DISCOVERY in custom.layout(github.copy(discoveryReady = false)).quick)
        assertEquals(DISCOVERY, custom.layout(github).quick.last())
    }

    @Test
    fun `编码往返一致，默认值编码为空串`() {
        val custom = default.hide(FANS).pin(WATCHLIST).unpin(SETTINGS)
            .reorderSection(DrawerSection.OTHERS, listOf(ABOUT, SETTINGS))
        assertEquals(custom, DrawerCustomization.decode(custom.encode()))
        assertEquals("", default.encode())
    }

    @Test
    fun `坏数据与未知 key 不影响其余部分`() {
        assertEquals(default, DrawerCustomization.decode(null))
        assertEquals(default, DrawerCustomization.decode("{oops"))
        assertEquals(
            setOf(FANS),
            DrawerCustomization.decode("""{"hidden":["fans","gone_in_v9"],"order":{"nope":["fans"],"mine":7}}""").hidden,
        )
    }

    @Test
    fun `入口 key 是持久化契约`() {
        assertEquals(
            listOf(
                "publish_illust", "illust_bookmarks", "novel_bookmarks", "watch_later", "artlists", "folders",
                "pinned_content", "feature_list", "watchlist", "novel_markers", "following", "fans", "community_follows",
                "usage", "login_invite", "referral",
                "history", "downloads", "snapshots", "notifications", "muted", "event_history",
                "settings", "qr_login", "ai_upscale", "local_manga_translate", "reverse_search", "about",
                "discovery", "local_novel", "network_test", "liquid_glass_debug",
                "developer_feedback",
            ),
            DrawerEntry.entries.map { it.key },
        )
        assertEquals(
            listOf("mine", "usage", "records", "others", "experimental", "contact"),
            DrawerSection.entries.map { it.key },
        )
        assertEquals(DrawerEntry.entries.size, DrawerEntry.entries.map { it.actionId }.toSet().size)
    }

    @Test
    fun `存取都走 Settings，还原备份后 reload 跟上`() {
        var settings = Settings()
        var saves = 0
        val store = DrawerMenuStore(SettingsProvider { settings }) { saves++ }
        store.update { it.hide(FANS) }
        store.update { it.hide(FANS) }
        assertEquals("没有变化不重复落盘", 1, saves)
        assertEquals(setOf(FANS), DrawerMenuStore(SettingsProvider { settings }) {}.customization.value.hidden)

        settings = Settings().apply { drawerCustomization = default.hide(ABOUT).encode() }
        store.reload()
        assertEquals(setOf(ABOUT), store.customization.value.hidden)
        assertNull(default.layout(github).sections.firstOrNull { it.entries.isEmpty() })
        assertEquals(ILLUST_BOOKMARKS, default.layout(github).quick.first())
    }
}
