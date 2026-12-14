package ceui.pixiv.ui.muted

import android.content.Context
import android.content.res.Configuration
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.Settings
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.witstudio.theme.V3Palette
import com.google.gson.Gson
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = HiltRobolectricTestApplication::class,
)
class TagRuleConflictDialogTest {

    private var prevSettings: Settings? = null
    private var prevContext: Context? = null
    private var prevGson: Gson? = null
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        prevGson = Shaft.sGson
        Shaft.sSettings = Settings()
        Shaft.sGson = Gson()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        IllustNovelFilter.invalidateMutedTags()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
    }

    @After
    fun tearDown() {
        IllustNovelFilter.invalidateMutedTags()
        AppDatabase.destroyInstance()
        db.close()
        Shaft.sSettings = prevSettings
        Shaft.sGson = prevGson
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    private fun rule(name: String, regex: Boolean = false) = TagsBean().apply {
        this.name = name
        filter_mode = if (regex) 1 else 0
    }

    private fun localizedContext(locale: Locale): Context {
        val base = RuntimeEnvironment.getApplication()
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }

    @Test
    fun `mixed batch targeting allow list still maps left keep-block button to EXISTING`() {
        // incoming[0] 只撞同名单(白名单)，incoming[1] 撞对侧名单(黑名单)：hits[0].sameList() 为 true，
        // 但整批存在跨名单冲突，左按钮文案是「保留黑名单」，对应方向必须是 Keep.EXISTING。
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("罗小黑战记"), rule("原神5000")),
            true,
            listOf(rule("原神")),
            listOf(rule("罗小黑")),
        )
        assertEquals(2, hits.size)
        assertTrue(hits[0].sameList())
        assertTrue(!hits[1].sameList())
        assertEquals(TagRuleConflict.Keep.EXISTING, TagRuleConflictDialog.resolveLeftChoice(hits))
    }

    @Test
    fun `batch cross-list header names the opposite list instead of incoming list`() {
        val ctx = localizedContext(Locale.ENGLISH)
        val palette = V3Palette.from(ctx)
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("LuoXiaoHeiMovie"), rule("Genshin5000")),
            false,
            emptyList(),
            listOf(rule("LuoXiaoHei"), rule("Genshin")),
        )
        val message = TagRuleConflictDialog.buildMessage(ctx, palette, hits).toString()
        val firstLine = message.lineSequence().first()
        assertTrue("Header should reference Allowed, got: $firstLine", firstLine.contains("Allowed"))
        assertTrue("Header should not say overlap Blocked, got: $firstLine", !firstLine.contains("Blocked"))
    }

    @Test
    fun `reordered English cross-list template styles all four tokens including arg 4`() {
        val ctx = localizedContext(Locale.ENGLISH)
        val palette = V3Palette.from(ctx)
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("R-18G")),
            true,
            listOf(rule("R-18")),
            emptyList(),
        )
        val spanned = TagRuleConflictDialog.buildMessage(ctx, palette, hits) as Spanned
        val text = spanned.toString()
        val spans = spanned.getSpans(0, text.length, ForegroundColorSpan::class.java)
        val styledSubstrings = spans.map { text.substring(spanned.getSpanStart(it), spanned.getSpanEnd(it)) }
        assertEquals(setOf("R-18", "Blocked", "R-18G", "Allowed"), styledSubstrings.toSet())
    }

    @Test
    fun `short tag name colliding with template words is styled at placeholder position only`() {
        val ctx = localizedContext(Locale.ENGLISH)
        val palette = V3Palette.from(ctx)
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(rule("ab")),
            false,
            listOf(rule("a")),
            emptyList(),
        )
        val spanned = TagRuleConflictDialog.buildMessage(ctx, palette, hits) as Spanned
        val text = spanned.toString()
        val quotedA = text.indexOf("“a”") + 1
        assertTrue(quotedA > 0)
        val spans = spanned.getSpans(0, text.length, ForegroundColorSpan::class.java)
        val aSpan = spans.firstOrNull {
            text.substring(spanned.getSpanStart(it), spanned.getSpanEnd(it)) == "a"
        }
        assertNotNull("Expected span on tag 'a' in: $text", aSpan)
        assertEquals(quotedA, spanned.getSpanStart(aSpan))
    }

    @Test
    fun `resolve deletes all untrimmed and trimmed conflicting rows by raw primary key`() {
        val existingTrimmed = rule("原神")
        val existingUntrimmed = rule("原神 ")
        PixivOperate.allowTag(existingTrimmed)
        PixivOperate.allowTag(existingUntrimmed)
        assertNotNull(db.searchDao().getAllowTagEntityByID("原神".hashCode()))
        assertNotNull(db.searchDao().getAllowTagEntityByID("原神 ".hashCode()))

        val incoming = rule("原神")
        val hits = TagRuleConflict.findIncomingConflicts(
            listOf(incoming),
            false,
            emptyList(),
            IllustNovelFilter.getAllowTags(),
        )
        assertEquals(2, hits.size)
        val toWrite = TagRuleConflictDialog.resolve(hits, TagRuleConflict.Keep.INCOMING, listOf(incoming))
        assertEquals(1, toWrite.size)
        assertNull(db.searchDao().getAllowTagEntityByID("原神".hashCode()))
        assertNull(db.searchDao().getAllowTagEntityByID("原神 ".hashCode()))
    }

    @Test
    fun `renameTagRule ignores null or empty newName and survives hashCode collision`() {
        val oldBean = rule("Aa")
        PixivOperate.muteTag(oldBean)

        // null / 空串不能触发 NPE 或写入坏行
        PixivOperate.renameTagRule(oldBean, TagsBean(), Params.MUTE_TAG)
        PixivOperate.renameTagRule(oldBean, rule(""), Params.MUTE_TAG)
        assertNotNull(db.searchDao().getTagMuteEntityByID("Aa".hashCode()))

        // "Aa" 与 "BB" 的 String.hashCode() 同为 2112，改名后不能被 deleteTagRule 误删
        assertEquals("Aa".hashCode(), "BB".hashCode())
        PixivOperate.renameTag(oldBean, rule("BB"))
        val saved = db.searchDao().getTagMuteEntityByID("BB".hashCode())
        assertNotNull(saved)
        assertTrue(saved!!.tagJson.contains("BB"))
    }
}
