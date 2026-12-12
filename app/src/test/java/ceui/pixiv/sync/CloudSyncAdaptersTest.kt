package ceui.pixiv.sync

import android.os.Looper
import ceui.lisa.database.ComicBookmarkDao
import ceui.lisa.database.ComicBookmarkEntity
import ceui.lisa.database.ComicReadingStatsDao
import ceui.lisa.database.ComicReadingStatsEntity
import ceui.lisa.database.MuteEntity
import ceui.lisa.database.NovelAnnotationDao
import ceui.lisa.database.NovelAnnotationEntity
import ceui.lisa.database.NovelBookmarkDao
import ceui.lisa.database.NovelBookmarkEntity
import ceui.lisa.database.NovelReadingStatsDao
import ceui.lisa.database.NovelReadingStatsEntity
import ceui.lisa.database.SearchDao
import ceui.lisa.database.SearchEntity
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.BackupUtils
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.EntityType
import ceui.pixiv.db.GeneralDao
import ceui.pixiv.db.GeneralEntity
import ceui.pixiv.db.RecordType
import ceui.pixiv.db.synonym.SynonymDao
import ceui.pixiv.db.synonym.SynonymTagEntity
import ceui.pixiv.db.synonym.SynonymTargetEntity
import ceui.pixiv.db.synonym.TargetWithSynonyms
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.WebSessionManagerTest.MemoryMMKV
import ceui.pixiv.sync.adapters.MutesSyncAdapter
import ceui.pixiv.sync.adapters.PinnedSyncAdapter
import ceui.pixiv.sync.adapters.PreferencesSyncAdapter
import ceui.pixiv.sync.adapters.ReadingMarksSyncAdapter
import ceui.pixiv.sync.adapters.ReadingProgressSyncAdapter
import ceui.pixiv.sync.adapters.SynonymsSyncAdapter
import ceui.pixiv.sync.adapters.WatchLaterSyncAdapter
import ceui.pixiv.ui.comic.reader.ComicReaderProgressStore
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import java.lang.reflect.Proxy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "mdpi",
    shadows = [MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class CloudSyncAdaptersTest {

    @Test
    fun `canonicalize sorts keys recursively and strips nulls`() {
        val iosJson = """{"z": 1, "a": {"d": true, "b": "hi", "n": null}, "empty": null}"""
        val androidJson = """{"a":{"b":"hi","d":true},"z":1}"""
        assertEquals(androidJson, CloudSyncJson.canonicalize(iosJson))
    }

    @Test
    fun `mutes adapter round-trips tags regex users works and AI rules without losing rich local JSON`() = runTest {
        val mutesTable = LinkedHashMap<Pair<Long, Int>, MuteEntity>()
        val searchDao = fakeSearchDao(mutesTable = mutesTable)
        val settings = Settings().apply {
            aiBlockExemptAuthorIds.add(888L)
            aiBlockExemptDisabledIds.add(888L)
            aiTagUserTags.add("MyCustomAi")
        }
        var invalidated = 0
        var persisted = 0

        val adapter = MutesSyncAdapter(
            searchDaoProvider = { searchDao },
            settingsProvider = SettingsProvider { settings },
            persistSettings = { persisted++ },
            onLocalMutesChanged = { invalidated++ },
        )

        // Pre-seed a muted regex tag and a rich muted illust locally.
        mutesTable["^spam.*".hashCode().toLong() to Params.MUTE_TAG] = MuteEntity().apply {
            id = "^spam.*".hashCode().toLong()
            type = Params.MUTE_TAG
            tagJson = CloudSyncJson.gson.toJson(
                TagsBean().apply {
                    name = "^spam.*"
                    filter_mode = 1
                    isEffective = true
                },
            )
            searchTime = 1_000L
        }
        val richIllustJson = CloudSyncJson.gson.toJson(
            Illust(
                id = 555L,
                title = "Rich Local Title",
                caption = "Long local caption that must not be downgraded",
                image_urls = ImageUrls(medium = "https://img/555.jpg"),
                user = User(id = 77L, user_id = 77L, name = "Artist77"),
            ),
        )
        mutesTable[555L to Params.MUTE_ILLUST] = MuteEntity().apply {
            id = 555L
            type = Params.MUTE_ILLUST
            tagJson = richIllustJson
            searchTime = 2_000L
        }

        val exported = adapter.readAllLocal().associateBy { it.entityKey }
        assertTrue("regex:^spam.*" in exported)
        assertTrue("illust:555" in exported)
        assertTrue("ai_exempt:888" in exported)
        assertTrue("ai_tag:mycustomai" in exported)

        // Apply remote thin illust:555 -> must keep rich local JSON, and add remote muted user:999 + delete ai_exempt:888.
        adapter.applyRemote(
            listOf(
                exported["illust:555"]!!,
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "user:999",
                    deleted = false,
                    updatedAt = 3_000L,
                    payloadJson = """{"kind":"user","userId":999,"name":"BlockedArtist"}""",
                ),
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "ai_exempt:888",
                    deleted = true,
                ),
            ),
        )

        assertEquals(richIllustJson, mutesTable[555L to Params.MUTE_ILLUST]?.tagJson)
        assertNotNull(mutesTable[999L to Params.MUTE_USER])
        assertFalse(888L in settings.aiBlockExemptAuthorIds)
        assertTrue(invalidated > 0)
        assertTrue(persisted > 0)
    }

    @Test
    fun `synonyms adapter round-trips targets and synonyms and cascades target delete`() = runTest {
        val targets = LinkedHashMap<Long, SynonymTargetEntity>()
        val synonyms = LinkedHashMap<Long, SynonymTagEntity>()
        val dao = fakeSynonymDao(targets, synonyms)
        val adapter = SynonymsSyncAdapter(synonymDaoProvider = { dao })

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.SYNONYMS,
                    entityKey = "target:eva",
                    deleted = false,
                    updatedAt = 1_000L,
                    payloadJson = """{"kind":"target","name":"EVA","createdAt":1000,"lastUsedAt":2000}""",
                ),
                SyncRecord(
                    collection = SyncCollections.SYNONYMS,
                    entityKey = "syn:eva:evangelion",
                    deleted = false,
                    updatedAt = 1_500L,
                    payloadJson = """{"kind":"synonym","targetName":"EVA","name":"Evangelion","remark":"新世纪福音战士"}""",
                ),
            ),
        )

        val local = adapter.readAllLocal().associateBy { it.entityKey }
        assertEquals(setOf("target:eva", "syn:eva:evangelion"), local.keys)

        // Remote target deletion cascades to local synonyms under that target.
        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.SYNONYMS,
                    entityKey = "target:eva",
                    deleted = true,
                ),
            ),
        )
        assertTrue(adapter.readAllLocal().isEmpty())
    }

    @Test
    fun `pinned adapter uses platform-neutral tag keys and syncs pinned users`() = runTest {
        val generalRows = LinkedHashMap<Pair<Long, Int>, GeneralEntity>()
        val searchRows = LinkedHashMap<Int, SearchEntity>()
        var pinnedUserRefresh = 0
        val adapter = PinnedSyncAdapter(
            generalDaoProvider = { fakeGeneralDao(generalRows) },
            searchDaoProvider = { fakeSearchDao(searchTable = searchRows) },
            onPinnedUsersChanged = { pinnedUserRefresh++ },
        )

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.PINNED,
                    entityKey = "tag:0:genshin hutao",
                    deleted = false,
                    updatedAt = 5_000L,
                    payloadJson = """{"kind":"tag","keyword":"Genshin  HuTao","searchType":0,"pinnedAt":5000}""",
                ),
                SyncRecord(
                    collection = SyncCollections.PINNED,
                    entityKey = "user:321",
                    deleted = false,
                    updatedAt = 6_000L,
                    payloadJson = """{"kind":"user","userId":321,"name":"PinArtist","avatarUrl":"https://img/u.jpg"}""",
                ),
            ),
        )

        assertEquals(1, pinnedUserRefresh)
        val exported = adapter.readAllLocal().associateBy { it.entityKey }
        assertEquals(setOf("tag:0:genshin hutao", "user:321"), exported.keys)

        // Unpin tag remotely.
        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.PINNED,
                    entityKey = "tag:0:genshin hutao",
                    deleted = true,
                ),
            ),
        )
        assertEquals(setOf("user:321"), adapter.readAllLocal().map { it.entityKey }.toSet())
    }

    @Test
    fun `watch later adapter reconstructs thin cross-platform illust and novel items`() = runTest {
        val generalRows = LinkedHashMap<Pair<Long, Int>, GeneralEntity>()
        var notifiedIllust = false
        var notifiedNovel = false
        val adapter = WatchLaterSyncAdapter(
            generalDaoProvider = { fakeGeneralDao(generalRows) },
            onWatchLaterChanged = { i, n ->
                if (i) notifiedIllust = true
                if (n) notifiedNovel = true
            },
        )

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.WATCH_LATER,
                    entityKey = "illust:101",
                    deleted = false,
                    updatedAt = 10_000L,
                    payloadJson = """{"kind":"illust","workId":101,"title":"Sunset","authorId":9,"authorName":"Alice","thumbUrl":"https://i/101.jpg","pageCount":3,"xRestrict":0}""",
                ),
                SyncRecord(
                    collection = SyncCollections.WATCH_LATER,
                    entityKey = "novel:202",
                    deleted = false,
                    updatedAt = 11_000L,
                    payloadJson = """{"kind":"novel","workId":202,"title":"Short Story","authorId":10,"authorName":"Bob","textLength":4500}""",
                ),
            ),
        )

        assertTrue(notifiedIllust)
        assertTrue(notifiedNovel)
        val storedIllust = CloudSyncJson.fromJsonOrNull(
            generalRows[101L to RecordType.WATCH_LATER]?.json,
            Illust::class.java,
        )
        assertEquals("Sunset", storedIllust?.title)
        assertEquals(3, storedIllust?.page_count)
        assertEquals(9L, storedIllust?.user?.id)

        val storedNovel = CloudSyncJson.fromJsonOrNull(
            generalRows[202L to RecordType.WATCH_LATER_NOVEL]?.json,
            Novel::class.java,
        )
        assertEquals("Short Story", storedNovel?.title)
        assertEquals(4500, storedNovel?.text_length)
    }

    @Test
    fun `reading progress merges completed union and respects newer lastReadTime without wiping local stats`() = runTest {
        val novelStats = LinkedHashMap<Long, NovelReadingStatsEntity>().apply {
            put(
                50L,
                NovelReadingStatsEntity(
                    novelId = 50L,
                    lastCharIndex = 800,
                    lastReadTime = 5_000L,
                    openCount = 7,
                    totalDurationMs = 99_000L,
                    completed = true,
                ),
            )
        }
        val novelMmkv = LinkedHashMap<Long, ReaderProgressStore.Progress>().apply {
            put(50L, ReaderProgressStore.Progress(charIndex = 800, pageIndex = 4, totalPages = 10, lastReadTime = 5_000L))
        }
        val comicStats = LinkedHashMap<Long, ComicReadingStatsEntity>()
        val comicMmkv = LinkedHashMap<Long, ComicReaderProgressStore.ComicProgress>()

        val adapter = ReadingProgressSyncAdapter(
            novelStatsDaoProvider = { fakeNovelStatsDao(novelStats) },
            comicStatsDaoProvider = { fakeComicStatsDao(comicStats) },
            readNovelMmkvProgress = { novelMmkv },
            applyNovelMmkvProgress = { id, ch, pct, ts ->
                val cur = novelMmkv[id]
                if (cur == null || cur.lastReadTime <= ts) {
                    novelMmkv[id] = ReaderProgressStore.Progress(ch, 0, 0, ts, pct)
                }
            },
            clearNovelMmkvProgress = { novelMmkv.remove(it) },
            readComicMmkvProgress = { comicMmkv },
            applyComicMmkvProgress = { id, page, total, ts ->
                comicMmkv[id] = ComicReaderProgressStore.ComicProgress(id, page, total, ts)
            },
            clearComicMmkvProgress = { comicMmkv.remove(it) },
        )

        // Remote has newer charIndex=2400 (ts=9000) but completed=false; local already had completed=true & duration=99000.
        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.READING_PROGRESS,
                    entityKey = "novel:50",
                    deleted = false,
                    updatedAt = 9_000L,
                    payloadJson = """{"kind":"novel","novelId":50,"charIndex":2400,"scrollPercent":80,"lastReadTime":9000,"completed":false}""",
                ),
                SyncRecord(
                    collection = SyncCollections.READING_PROGRESS,
                    entityKey = "comic:88",
                    deleted = false,
                    updatedAt = 7_000L,
                    payloadJson = """{"kind":"comic","illustId":88,"pageIndex":12,"totalPages":20,"lastReadTime":7000,"completed":true}""",
                ),
            ),
        )

        val mergedNovel = novelStats[50L]!!
        assertEquals(2400, mergedNovel.lastCharIndex)
        assertTrue(mergedNovel.completed) // union preserved!
        assertEquals(99_000L, mergedNovel.totalDurationMs) // local stats untouched!
        assertEquals(7, mergedNovel.openCount)
        assertEquals(2400, novelMmkv[50L]?.charIndex)

        val mergedComic = comicStats[88L]!!
        assertEquals(12, mergedComic.lastPageIndex)
        assertEquals(1, mergedComic.completed)
    }

    @Test
    fun `reading marks adapter round-trips bookmarks highlights notes and handles deletions`() = runTest {
        val novelBms = ArrayList<NovelBookmarkEntity>()
        val novelAnns = ArrayList<NovelAnnotationEntity>()
        val comicBms = ArrayList<ComicBookmarkEntity>()

        val adapter = ReadingMarksSyncAdapter(
            novelBookmarkDaoProvider = { fakeNovelBookmarkDao(novelBms) },
            novelAnnotationDaoProvider = { fakeNovelAnnotationDao(novelAnns) },
            comicBookmarkDaoProvider = { fakeComicBookmarkDao(comicBms) },
        )

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "novel_bm:10:420",
                    deleted = false,
                    updatedAt = 1_000L,
                    payloadJson = """{"kind":"novel_bookmark","novelId":10,"charIndex":420,"preview":"Chapter 2","createdTime":1000}""",
                ),
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "novel_hl:10:100:150",
                    deleted = false,
                    updatedAt = 2_000L,
                    payloadJson = """{"kind":"novel_highlight","novelId":10,"charStart":100,"charEnd":150,"excerpt":"quoted","color":-256,"createdTime":2000,"updatedTime":2000}""",
                ),
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "novel_note:10:100:150:3000",
                    deleted = false,
                    updatedAt = 3_500L,
                    payloadJson = """{"kind":"novel_note","novelId":10,"charStart":100,"charEnd":150,"excerpt":"quoted","note":"great line","color":-65536,"createdTime":3000,"updatedTime":3500}""",
                ),
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "comic_bm:20:5",
                    deleted = false,
                    updatedAt = 4_000L,
                    payloadJson = """{"kind":"comic_bookmark","illustId":20,"pageIndex":5,"totalPages":18,"note":"favorite spread","createdTime":4000}""",
                ),
            ),
        )

        val keys = adapter.readAllLocal().map { it.entityKey }.toSet()
        assertEquals(
            setOf("novel_bm:10:420", "novel_hl:10:100:150", "novel_note:10:100:150:3000", "comic_bm:20:5"),
            keys,
        )

        adapter.applyRemote(
            listOf(
                SyncRecord(collection = SyncCollections.READING_MARKS, entityKey = "novel_bm:10:420", deleted = true),
                SyncRecord(collection = SyncCollections.READING_MARKS, entityKey = "comic_bm:20:5", deleted = true),
            ),
        )
        assertEquals(
            setOf("novel_hl:10:100:150", "novel_note:10:100:150:3000"),
            adapter.readAllLocal().map { it.entityKey }.toSet(),
        )
    }

    @Test
    fun `preferences adapter only exports whitelist never leaks secrets and applies live`() = runTest {
        val settings = Settings().apply {
            aiTranslateApiKey = "sk-top-secret-key"
            aria2RpcSecret = "aria2-super-secret"
            isR18FilterDefaultEnable = false
            lineCount = 2
            translateTargetLanguage = "zh-CN"
        }
        var persisted = 0
        var r18Events = 0
        val adapter = PreferencesSyncAdapter(
            settingsProvider = SettingsProvider { settings },
            persistSettings = { persisted++ },
            onR18DefaultChanged = { r18Events++ },
        )

        val exported = adapter.readAllLocal()
        assertEquals(PreferencesSyncAdapter.WHITELIST_KEYS, exported.map { it.entityKey }.toSet())
        val allText = exported.joinToString("\n") { it.payloadJson.orEmpty() }
        assertFalse(allText.contains("sk-top-secret-key"))
        assertFalse(allText.contains("aria2-super-secret"))

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_R18_DEFAULT,
                    deleted = false,
                    payloadJson = """{"type":"bool","boolValue":true}""",
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_DISPLAY_LINE_COUNT,
                    deleted = false,
                    payloadJson = """{"type":"int","intValue":3}""",
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = "unknown.future_ios_key",
                    deleted = false,
                    payloadJson = """{"type":"string","stringValue":"ignored"}""",
                ),
            ),
        )

        assertTrue(settings.isR18FilterDefaultEnable)
        assertEquals(3, settings.lineCount)
        assertEquals("sk-top-secret-key", settings.aiTranslateApiKey)
        assertEquals("aria2-super-secret", settings.aria2RpcSecret)
        assertEquals(1, persisted)
        assertEquals(1, r18Events)
    }

    @Test
    fun `BackupUtils settingsWithoutSecrets scrubs API keys without mutating source`() {
        val original = Settings().apply {
            aiTranslateApiKey = "sk-live-secret"
            aria2RpcSecret = "rpc-secret"
            lineCount = 3
        }
        val scrubbed = BackupUtils.settingsWithoutSecrets(original)
        assertEquals("", scrubbed.aiTranslateApiKey)
        assertEquals("", scrubbed.aria2RpcSecret)
        assertEquals(3, scrubbed.lineCount)
        // Original object stays intact.
        assertEquals("sk-live-secret", original.aiTranslateApiKey)
        assertEquals("rpc-secret", original.aria2RpcSecret)
    }

    @Test
    fun `mutes adapter replaces case-variant tags without duplicates and swaps AI settings sets atomically`() = runTest {
        val mutesTable = LinkedHashMap<Pair<Long, Int>, MuteEntity>()
        val searchDao = fakeSearchDao(mutesTable = mutesTable)
        val settings = Settings().apply {
            aiBlockExemptAuthorIds.add(100L)
            aiTagUserTags.add("oldai")
        }
        val originalExemptSet = settings.aiBlockExemptAuthorIds
        val originalAiTagsSet = settings.aiTagUserTags

        mutesTable["ai".hashCode().toLong() to Params.MUTE_TAG] = MuteEntity().apply {
            id = "ai".hashCode().toLong()
            type = Params.MUTE_TAG
            tagJson = CloudSyncJson.gson.toJson(TagsBean().apply { name = "ai" })
            searchTime = 1_000L
        }

        val adapter = MutesSyncAdapter(
            searchDaoProvider = { searchDao },
            settingsProvider = SettingsProvider { settings },
            persistSettings = {},
            onLocalMutesChanged = {},
        )

        // Remote sends "AI" (same canonical key tag:ai, different hashCode) and new AI rules.
        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "tag:ai",
                    deleted = false,
                    updatedAt = 2_000L,
                    payloadJson = """{"kind":"tag","name":"AI","effective":true}""",
                ),
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "ai_exempt:200",
                    deleted = false,
                    payloadJson = """{"kind":"ai_exempt","userId":200,"enabled":true}""",
                ),
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "ai_tag:newai",
                    deleted = false,
                    payloadJson = """{"kind":"ai_tag","tag":"NewAI","custom":true,"enabled":true}""",
                ),
            ),
        )

        // Old lowercase row must be deleted -> only 1 tag row remains.
        assertEquals(1, mutesTable.size)
        assertNotNull(mutesTable["AI".hashCode().toLong() to Params.MUTE_TAG])

        // Settings sets must be swapped with fresh LinkedHashSet instances (no in-place mutation of original sets).
        assertNotSame(originalExemptSet, settings.aiBlockExemptAuthorIds)
        assertNotSame(originalAiTagsSet, settings.aiTagUserTags)
        assertEquals(setOf(100L), originalExemptSet)
        assertEquals(setOf("oldai"), originalAiTagsSet)
        assertEquals(setOf(100L, 200L), settings.aiBlockExemptAuthorIds)
        assertTrue("NewAI" in settings.aiTagUserTags)

        // Remote delete removes tag:ai completely.
        adapter.applyRemote(
            listOf(SyncRecord(collection = SyncCollections.MUTES, entityKey = "tag:ai", deleted = true)),
        )
        assertTrue(mutesTable.isEmpty())
    }

    @Test
    fun `mutes adapter syncs allow list under its own key prefix without touching block list payloads`() = runTest {
        val mutesTable = LinkedHashMap<Pair<Long, Int>, MuteEntity>()
        val searchDao = fakeSearchDao(mutesTable = mutesTable)
        val adapter = MutesSyncAdapter(
            searchDaoProvider = { searchDao },
            settingsProvider = SettingsProvider { Settings() },
            persistSettings = {},
            onLocalMutesChanged = {},
        )

        fun tagEntity(type: Int, name: String, regex: Boolean) = MuteEntity().apply {
            id = name.hashCode().toLong()
            this.type = type
            tagJson = CloudSyncJson.gson.toJson(
                TagsBean().apply {
                    this.name = name
                    filter_mode = if (regex) 1 else 0
                    isEffective = true
                },
            )
            searchTime = 1_000L
        }

        // 同名标签在黑白两份名单里各存一行，必须编出两个不同的 key。
        mutesTable["罗小黑".hashCode().toLong() to Params.MUTE_TAG] =
            tagEntity(Params.MUTE_TAG, "罗小黑", false)
        mutesTable["罗小黑".hashCode().toLong() to Params.MUTE_TAG_ALLOW] =
            tagEntity(Params.MUTE_TAG_ALLOW, "罗小黑", false)
        mutesTable["罗小黑.*".hashCode().toLong() to Params.MUTE_TAG_ALLOW] =
            tagEntity(Params.MUTE_TAG_ALLOW, "罗小黑.*", true)

        val exported = adapter.readAllLocal().associateBy { it.entityKey }
        assertEquals(setOf("tag:罗小黑", "allow:罗小黑", "allow_regex:罗小黑.*"), exported.keys)

        // payloadJson 类型是 String?（墓碑记录没有载荷），断言前先拍平成字符串。
        val blockPayload = exported.getValue("tag:罗小黑").payloadJson.orEmpty()
        val allowPayload = exported.getValue("allow:罗小黑").payloadJson.orEmpty()
        val allowRegexPayload = exported.getValue("allow_regex:罗小黑.*").payloadJson.orEmpty()

        // 黑名单 payload 里不能出现 allow —— 否则存量黑名单的内容哈希会变，触发全量重推。
        assertFalse(blockPayload.contains("\"allow\""))
        // 白名单必须是独立的 kind：老客户端认得 "tag"，会把它当成黑名单落库，等于把
        // 用户「放行」的意图反转成「屏蔽」。独立 kind 在老客户端没有对应分支，整条跳过。
        assertTrue(allowPayload.contains("\"kind\":\"tag_allow\""))
        assertTrue(allowRegexPayload.contains("\"kind\":\"tag_allow\""))
        assertFalse(allowPayload.contains("\"kind\":\"tag\""))

        // 远端推来同名白名单：落到 type = 5，黑名单那行原样不动。
        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "allow:罗小黑",
                    deleted = false,
                    updatedAt = 2_000L,
                    payloadJson = """{"kind":"tag_allow","name":"罗小黑","regex":false,"allow":true,"effective":true}""",
                ),
            ),
        )
        assertEquals(1, mutesTable.values.count { it.type == Params.MUTE_TAG })
        assertEquals(2, mutesTable.values.count { it.type == Params.MUTE_TAG_ALLOW })
        assertEquals(3, mutesTable.size)

        // 老客户端推上来的 tag payload（没有 allow 字段、kind 就是 "tag"）-> 仍按黑名单处理。
        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.MUTES,
                    entityKey = "tag:旧客户端",
                    deleted = false,
                    updatedAt = 3_000L,
                    payloadJson = """{"kind":"tag","name":"旧客户端","regex":false,"effective":true}""",
                ),
            ),
        )
        assertEquals(2, mutesTable.values.count { it.type == Params.MUTE_TAG })

        // 墓碑：白名单的删除记录必须能删掉本地那行（靠 allAllowTags 反查 key）。
        adapter.applyRemote(
            listOf(SyncRecord(collection = SyncCollections.MUTES, entityKey = "allow:罗小黑", deleted = true)),
        )
        assertEquals(1, mutesTable.values.count { it.type == Params.MUTE_TAG_ALLOW })
        assertEquals(3, mutesTable.size)
    }

    @Test
    fun `mutes adapter ignores unknown allow keys instead of failing`() = runTest {
        val mutesTable = LinkedHashMap<Pair<Long, Int>, MuteEntity>()
        val searchDao = fakeSearchDao(mutesTable = mutesTable)
        val adapter = MutesSyncAdapter(
            searchDaoProvider = { searchDao },
            settingsProvider = SettingsProvider { Settings() },
            persistSettings = {},
            onLocalMutesChanged = {},
        )

        // 本地没有对应行时的白名单删除记录：不能抛，也不能凭空造行。
        adapter.applyRemote(
            listOf(SyncRecord(collection = SyncCollections.MUTES, entityKey = "allow:不存在", deleted = true)),
        )
        assertTrue(mutesTable.isEmpty())
    }

    @Test
    fun `pinned adapter unpins whitespace or case variants sharing canonical tag key`() = runTest {
        val searchRows = LinkedHashMap<Int, SearchEntity>()
        val oldKeyword = "Genshin  HuTao"
        val oldId = oldKeyword.hashCode()
        searchRows[oldId] = SearchEntity().apply {
            id = oldId
            keyword = oldKeyword
            searchType = 0
            isPinned = true
            searchTime = 1_000L
        }

        val adapter = PinnedSyncAdapter(
            generalDaoProvider = { fakeGeneralDao(LinkedHashMap()) },
            searchDaoProvider = { fakeSearchDao(searchTable = searchRows) },
            onPinnedUsersChanged = {},
        )

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.PINNED,
                    entityKey = "tag:0:genshin hutao",
                    deleted = false,
                    updatedAt = 2_000L,
                    payloadJson = """{"kind":"tag","keyword":"genshin hutao","searchType":0,"pinnedAt":2000}""",
                ),
            ),
        )

        val stillPinned = searchRows.values.filter { it.isPinned }
        assertEquals(1, stillPinned.size)
        assertEquals("genshin hutao", stillPinned.single().keyword)
        assertFalse(searchRows[oldId]!!.isPinned)
    }

    @Test
    fun `reading marks adapter queries comic bookmarks table once per batch`() = runTest {
        val comicBms = ArrayList<ComicBookmarkEntity>()
        var getAllCalls = 0
        val countingDao = object : ComicBookmarkDao by fakeComicBookmarkDao(comicBms) {
            override fun getAll(): MutableList<ComicBookmarkEntity> {
                getAllCalls++
                return comicBms.toMutableList()
            }
        }
        val adapter = ReadingMarksSyncAdapter(
            novelBookmarkDaoProvider = { fakeNovelBookmarkDao(ArrayList()) },
            novelAnnotationDaoProvider = { fakeNovelAnnotationDao(ArrayList()) },
            comicBookmarkDaoProvider = { countingDao },
        )

        adapter.applyRemote(
            listOf(
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "comic_bm:1:0",
                    deleted = false,
                    payloadJson = """{"kind":"comic_bookmark","illustId":1,"pageIndex":0,"totalPages":10}""",
                ),
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "comic_bm:1:5",
                    deleted = false,
                    payloadJson = """{"kind":"comic_bookmark","illustId":1,"pageIndex":5,"totalPages":10}""",
                ),
                SyncRecord(
                    collection = SyncCollections.READING_MARKS,
                    entityKey = "comic_bm:2:3",
                    deleted = false,
                    payloadJson = """{"kind":"comic_bookmark","illustId":2,"pageIndex":3,"totalPages":8}""",
                ),
            ),
        )

        assertEquals(1, getAllCalls)
        assertEquals(3, comicBms.size)
    }

    @Test
    fun `ReaderProgressStore applyRemoteProgress clears stale page counters and skips local mutation trigger`() {
        MemoryMMKV.values.clear()
        ReaderProgressStore.resetForTest()
        try {
            // Android user reads in paged mode (page 1 of 20 = 10%).
            ReaderProgressStore.saveProgress(
                novelId = 777L,
                charIndex = 500,
                pageIndex = 1,
                totalPages = 20,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(10, ReaderProgressStore.peekReadingPercent(777L, 5000))
            val localRevAfterSave = ReaderProgressStore.localMutationRevisionLive.value ?: 0
            assertTrue(localRevAfterSave > 0)

            // Cold-start disk reload must NOT bump localMutationRevisionLive.
            ReaderProgressStore.resetForTest()
            ReaderProgressStore.loadFromDisk()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(localRevAfterSave, ReaderProgressStore.localMutationRevisionLive.value ?: 0)

            // iOS advances to charIndex=4500 (scrollPercent=90) at a newer timestamp.
            val applied = ReaderProgressStore.applyRemoteProgress(
                novelId = 777L,
                charIndex = 4500,
                scrollPercent = 90,
                lastReadTime = System.currentTimeMillis() + 5_000L,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(applied)
            assertEquals(0, ReaderProgressStore.loadLastPageIndex(777L))
            assertEquals(0, ReaderProgressStore.loadTotalPages(777L))
            assertEquals(90, ReaderProgressStore.peekReadingPercent(777L, 5000))
            assertFalse("page_777" in MemoryMMKV.values)
            assertFalse("total_777" in MemoryMMKV.values)
            // Remote write must NOT bump localMutationRevisionLive.
            assertEquals(localRevAfterSave, ReaderProgressStore.localMutationRevisionLive.value ?: 0)
        } finally {
            MemoryMMKV.values.clear()
            ReaderProgressStore.resetForTest()
        }
    }

    // ── Lightweight in-memory DAO fakes for pure JVM tests ───────────────────

    private fun fakeSearchDao(
        mutesTable: MutableMap<Pair<Long, Int>, MuteEntity> = LinkedHashMap(),
        searchTable: MutableMap<Int, SearchEntity> = LinkedHashMap(),
    ): SearchDao = Proxy.newProxyInstance(
        SearchDao::class.java.classLoader,
        arrayOf(SearchDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getAllMuteEntities" -> mutesTable.values.toList()
            "insertMuteTag", "updateMuteTag" -> {
                val e = args[0] as MuteEntity
                mutesTable[e.id to e.type] = e
                Unit
            }
            "deleteMuteEntity", "unMuteTag" -> {
                val e = args[0] as MuteEntity
                mutesTable.remove(e.id to e.type)
                Unit
            }
            // 标签规则按 type 分表读取。白名单（type = 5）走 allAllowTags——
            // 生产代码里 deleteTagRuleByKey 就是靠这两条反查 key 的。
            "getAllMutedTags" -> mutesTable.values.filter { it.type == Params.MUTE_TAG }
            "getAllAllowTags" -> mutesTable.values.filter { it.type == Params.MUTE_TAG_ALLOW }
            "getAllPinned" -> searchTable.values.filter { it.isPinned }
            "findSearchEntity", "getSearchEntity" -> searchTable[args[0] as Int]
            "insert" -> {
                val e = args[0] as SearchEntity
                searchTable[e.id] = e
                Unit
            }
            else -> throw UnsupportedOperationException("SearchDao.${method.name}")
        }
    } as SearchDao

    private fun fakeGeneralDao(
        rows: MutableMap<Pair<Long, Int>, GeneralEntity>,
    ): GeneralDao = Proxy.newProxyInstance(
        GeneralDao::class.java.classLoader,
        arrayOf(GeneralDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getByRecordType" -> {
                val type = args[0] as Int
                rows.values.filter { it.recordType == type }
            }
            "getByRecordTypeAndId" -> rows[(args[1] as Long) to (args[0] as Int)]
            "insert" -> {
                val e = args[0] as GeneralEntity
                rows[e.id to e.recordType] = e
                1L
            }
            "deleteByRecordTypeAndId" -> {
                rows.remove((args[1] as Long) to (args[0] as Int))
                Unit
            }
            else -> throw UnsupportedOperationException("GeneralDao.${method.name}")
        }
    } as GeneralDao

    private fun fakeSynonymDao(
        targets: MutableMap<Long, SynonymTargetEntity>,
        synonyms: MutableMap<Long, SynonymTagEntity>,
    ): SynonymDao {
        var nextTargetId = 1L
        var nextSynId = 1L
        return Proxy.newProxyInstance(
            SynonymDao::class.java.classLoader,
            arrayOf(SynonymDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAllWithSynonyms" -> targets.values.map { t ->
                    TargetWithSynonyms(t, synonyms.values.filter { it.targetId == t.id })
                }
                "getTargetByName" -> targets.values.firstOrNull { it.name == args[0] as String }
                "insertTarget" -> {
                    val t = args[0] as SynonymTargetEntity
                    val id = nextTargetId++
                    targets[id] = t.copy(id = id)
                    id
                }
                "renameTarget" -> {
                    val id = args[0] as Long
                    targets[id]?.let { targets[id] = it.copy(name = args[1] as String) }
                    Unit
                }
                "touchTarget" -> {
                    val id = args[0] as Long
                    targets[id]?.let { targets[id] = it.copy(lastUsedAt = args[1] as Long) }
                    Unit
                }
                "deleteTargetWithSynonyms" -> {
                    val id = args[0] as Long
                    targets.remove(id)
                    synonyms.values.removeAll { it.targetId == id }
                    Unit
                }
                "getSynonymsOfTarget" -> synonyms.values.filter { it.targetId == args[0] as Long }
                "insertSynonym" -> {
                    val s = args[0] as SynonymTagEntity
                    val id = nextSynId++
                    synonyms[id] = s.copy(id = id)
                    id
                }
                "updateSynonym" -> {
                    val id = args[0] as Long
                    synonyms[id]?.let { synonyms[id] = it.copy(name = args[1] as String, remark = args[2] as String?) }
                    Unit
                }
                "deleteSynonymById" -> {
                    synonyms.remove(args[0] as Long)
                    Unit
                }
                else -> throw UnsupportedOperationException("SynonymDao.${method.name}")
            }
        } as SynonymDao
    }

    private fun fakeNovelStatsDao(
        rows: MutableMap<Long, NovelReadingStatsEntity>,
    ): NovelReadingStatsDao = object : NovelReadingStatsDao {
        override suspend fun upsert(entity: NovelReadingStatsEntity) {
            rows[entity.novelId] = entity
        }
        override suspend fun get(novelId: Long): NovelReadingStatsEntity? = rows[novelId]
        override fun observe(novelId: Long) = throw UnsupportedOperationException()
        override suspend fun recent(limit: Int) = rows.values.take(limit)
        override suspend fun updateProgress(novelId: Long, charIndex: Int, pageIndex: Int, total: Int, time: Long) = 0
        override suspend fun totalReadingDuration(): Long? = null
        override suspend fun totalNovelsOpened(): Int = rows.size
        override suspend fun getAll(): List<NovelReadingStatsEntity> = rows.values.toList()
    }

    private fun fakeComicStatsDao(
        rows: MutableMap<Long, ComicReadingStatsEntity>,
    ): ComicReadingStatsDao = object : ComicReadingStatsDao {
        override fun upsert(entity: ComicReadingStatsEntity) {
            rows[entity.illustId] = entity
        }
        override fun getByIllust(illustId: Long): ComicReadingStatsEntity? = rows[illustId]
        override fun totalAllDurationMs(): Long = 0L
        override fun getAll(): MutableList<ComicReadingStatsEntity> = rows.values.toMutableList()
    }

    private fun fakeNovelBookmarkDao(
        rows: MutableList<NovelBookmarkEntity>,
    ): NovelBookmarkDao = object : NovelBookmarkDao {
        private var nextId = 1L
        override suspend fun insert(entity: NovelBookmarkEntity): Long {
            val id = if (entity.bookmarkId > 0L) entity.bookmarkId else nextId++
            rows.removeAll { it.bookmarkId == id }
            rows.add(entity.copy(bookmarkId = id))
            return id
        }
        override suspend fun update(entity: NovelBookmarkEntity) {
            rows.removeAll { it.bookmarkId == entity.bookmarkId }
            rows.add(entity)
        }
        override suspend fun delete(entity: NovelBookmarkEntity) {
            rows.removeAll { it.bookmarkId == entity.bookmarkId }
        }
        override suspend fun deleteById(id: Long): Int = if (rows.removeAll { it.bookmarkId == id }) 1 else 0
        override suspend fun deleteAllForNovel(novelId: Long): Int =
            if (rows.removeAll { it.novelId == novelId }) 1 else 0
        override suspend fun getForNovel(novelId: Long): List<NovelBookmarkEntity> =
            rows.filter { it.novelId == novelId }
        override fun observeForNovel(novelId: Long) = throw UnsupportedOperationException()
        override suspend fun existsAt(novelId: Long, charIndex: Int): Int =
            rows.count { it.novelId == novelId && it.charIndex == charIndex }
        override suspend fun recent(limit: Int): List<NovelBookmarkEntity> = rows.take(limit)
        override suspend fun getAll(): List<NovelBookmarkEntity> = rows.toList()
        override suspend fun deleteByNovelAndChar(novelId: Long, charIndex: Int): Int =
            if (rows.removeAll { it.novelId == novelId && it.charIndex == charIndex }) 1 else 0
    }

    private fun fakeNovelAnnotationDao(
        rows: MutableList<NovelAnnotationEntity>,
    ): NovelAnnotationDao = object : NovelAnnotationDao {
        private var nextId = 1L
        override suspend fun insert(entity: NovelAnnotationEntity): Long {
            val id = if (entity.annotationId > 0L) entity.annotationId else nextId++
            rows.removeAll { it.annotationId == id }
            rows.add(entity.copy(annotationId = id))
            return id
        }
        override suspend fun update(entity: NovelAnnotationEntity) {
            rows.removeAll { it.annotationId == entity.annotationId }
            rows.add(entity)
        }
        override suspend fun delete(entity: NovelAnnotationEntity) {
            rows.removeAll { it.annotationId == entity.annotationId }
        }
        override suspend fun deleteById(id: Long): Int = if (rows.removeAll { it.annotationId == id }) 1 else 0
        override suspend fun deleteAllForNovel(novelId: Long): Int =
            if (rows.removeAll { it.novelId == novelId }) 1 else 0
        override suspend fun getForNovel(novelId: Long): List<NovelAnnotationEntity> =
            rows.filter { it.novelId == novelId }
        override fun observeForNovel(novelId: Long) = throw UnsupportedOperationException()
        override suspend fun findExactRange(
            novelId: Long,
            charStart: Int,
            charEnd: Int,
            kind: Int,
        ): NovelAnnotationEntity? = rows.lastOrNull {
            it.novelId == novelId && it.charStart == charStart && it.charEnd == charEnd && it.kind == kind
        }
        override suspend fun recent(limit: Int): List<NovelAnnotationEntity> = rows.take(limit)
        override suspend fun countForNovel(novelId: Long): Int = rows.count { it.novelId == novelId }
        override suspend fun getAll(): List<NovelAnnotationEntity> = rows.toList()
        override suspend fun deleteExactRange(novelId: Long, charStart: Int, charEnd: Int, kind: Int): Int =
            if (rows.removeAll { it.novelId == novelId && it.charStart == charStart && it.charEnd == charEnd && it.kind == kind }) 1 else 0
        override suspend fun deleteExactNote(
            novelId: Long,
            charStart: Int,
            charEnd: Int,
            kind: Int,
            createdTime: Long,
        ): Int = if (
            rows.removeAll {
                it.novelId == novelId && it.charStart == charStart && it.charEnd == charEnd &&
                    it.kind == kind && it.createdTime == createdTime
            }
        ) {
            1
        } else {
            0
        }
    }

    private fun fakeComicBookmarkDao(
        rows: MutableList<ComicBookmarkEntity>,
    ): ComicBookmarkDao = object : ComicBookmarkDao {
        private var nextId = 1L
        override fun insert(entry: ComicBookmarkEntity): Long {
            val id = if (entry.bookmarkId > 0L) entry.bookmarkId else nextId++
            entry.bookmarkId = id
            rows.removeAll { it.bookmarkId == id }
            rows.add(entry)
            return id
        }
        override fun deleteById(id: Long) {
            rows.removeAll { it.bookmarkId == id }
        }
        override fun clearForIllust(illustId: Long) {
            rows.removeAll { it.illustId == illustId }
        }
        override fun observeForIllust(illustId: Long) = throw UnsupportedOperationException()
        override fun getAll(): MutableList<ComicBookmarkEntity> = rows.toMutableList()
        override fun deleteByIllustAndPage(illustId: Long, pageIndex: Int): Int =
            if (rows.removeAll { it.illustId == illustId && it.pageIndex == pageIndex }) 1 else 0
    }
}
