package ceui.pixiv.ui.publish

import ceui.pixiv.api.model.UploadTagsResponse
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import com.google.gson.Gson
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublishModelsAndDraftTest {

    private val gson = Gson()

    private fun validMedia(id: String = "m1", size: Long = 512_000L): PublishMediaItem = PublishMediaItem(
        id = id,
        uriString = "content://media/external/images/$id",
        displayName = "$id.jpg",
        mimeType = "image/jpeg",
        sizeBytes = size,
        width = 1206,
        height = 1200,
    )

    private fun validDraft(): PublishDraftData = PublishDraftData(
        media = listOf(validMedia()),
        title = "抱着我的小金砖",
        caption = "接好运",
        tags = listOf(
            PublishTagItem("パワーパフガールズ", "飞天小女警", 5356),
            PublishTagItem("可愛い", "可爱", 154286),
        ),
        guidelinesAcknowledged = true,
    )

    @Test
    fun `form fields match Pixiv iOS capture defaults byte-for-byte`() {
        val fields = PublishFormFields.buildTextFields(validDraft())
        assertEquals(
            listOf(
                "type" to "illust",
                "title" to "抱着我的小金砖",
                "caption" to "接好运",
                "visibility_scope" to "0",
                "x_restrict" to "none",
                "is_sexual" to "false",
                "illust_ai_type" to "1",
                "comment_access_control" to "0",
                "is_allow_citation_work" to "true",
                "tag_full_lock" to "0",
                "is_user_event" to "false",
                "tags[]" to "パワーパフガールズ",
                "tags[]" to "可愛い",
            ),
            fields,
        )
    }

    @Test
    fun `form fields match Pixiv iOS manga upload capture byte-for-byte`() {
        val mangaDraft = PublishDraftData(
            media = listOf(validMedia("m1"), validMedia("m2")),
            title = "明治深宫的塔菲",
            caption = "关注塔菲谢谢喵",
            tags = listOf(
                PublishTagItem("塔菲"),
                PublishTagItem("バーチャルYouTuber", "虚拟主播"),
            ),
            workType = PublishWorkType.MANGA,
            guidelinesAcknowledged = true,
        )
        assertEquals(
            listOf(
                "type" to "manga",
                "title" to "明治深宫的塔菲",
                "caption" to "关注塔菲谢谢喵",
                "visibility_scope" to "0",
                "x_restrict" to "none",
                "is_sexual" to "false",
                "illust_ai_type" to "1",
                "comment_access_control" to "0",
                "is_allow_citation_work" to "true",
                "tag_full_lock" to "0",
                "is_user_event" to "false",
                "tags[]" to "塔菲",
                "tags[]" to "バーチャルYouTuber",
            ),
            PublishFormFields.buildTextFields(mangaDraft),
        )
    }

    @Test
    fun `non-default settings map to exact Pixiv API enums including inverted tag_full_lock`() {
        val draft = validDraft().copy(
            ageRating = PublishAgeRating.R18,
            sfwSexualContent = PublishSexualContent.NONE,
            aiType = PublishAiType.AI_GENERATED,
            visibility = PublishVisibility.MYPIXIV,
            commentsEnabled = false,
            allowCitationWork = false,
            allowOthersEditTags = false,
            isUserEvent = true,
        )
        val map = PublishFormFields.buildTextFields(draft).groupBy({ it.first }, { it.second })

        assertEquals(listOf("r18"), map["x_restrict"])
        // R-18 强制 is_sexual=true 避免提交矛盾组合
        assertEquals(listOf("true"), map["is_sexual"])
        assertEquals(listOf("2"), map["illust_ai_type"])
        // 好P友对应 3（不是 2），私人对应 4
        assertEquals(listOf("3"), map["visibility_scope"])
        assertEquals(listOf("1"), map["comment_access_control"])
        assertEquals(listOf("false"), map["is_allow_citation_work"])
        // 禁止他人编辑标签 -> tag_full_lock = "1"
        assertEquals(listOf("1"), map["tag_full_lock"])
        assertEquals(listOf("true"), map["is_user_event"])

        assertEquals("1", PublishVisibility.LOGIN_ONLY.apiValue)
        assertEquals("4", PublishVisibility.PRIVATE.apiValue)
        assertEquals("r18g", PublishAgeRating.R18G.apiValue)
    }

    @Test
    fun `switching back from R-18 to all-ages preserves previous SFW sexual selection`() {
        val initial = validDraft().copy(
            ageRating = PublishAgeRating.ALL_AGES,
            sfwSexualContent = PublishSexualContent.NONE,
        )
        val r18 = initial.copy(ageRating = PublishAgeRating.R18)
        assertTrue(r18.isSexualContentLockedByRating)
        assertEquals(PublishSexualContent.CONTAINS, r18.effectiveSexualContent)

        val backToAllAges = r18.copy(ageRating = PublishAgeRating.ALL_AGES)
        assertFalse(backToAllAges.isSexualContentLockedByRating)
        assertEquals(PublishSexualContent.NONE, backToAllAges.effectiveSexualContent)
    }

    @Test
    fun `validator reports every missing or out-of-range constraint`() {
        val emptyIssues = PublishValidator.validate(PublishDraftData())
        assertTrue(PublishReadinessIssue.NO_IMAGES in emptyIssues)
        assertTrue(PublishReadinessIssue.TITLE_EMPTY in emptyIssues)
        assertTrue(PublishReadinessIssue.NO_TAGS in emptyIssues)
        assertTrue(PublishReadinessIssue.GUIDELINES_NOT_ACKNOWLEDGED in emptyIssues)

        assertTrue(PublishValidator.validate(validDraft()).isEmpty())

        val invalidMediaDraft = validDraft().copy(
            media = listOf(validMedia().copy(error = PublishMediaError.FILE_TOO_LARGE)),
        )
        assertTrue(PublishReadinessIssue.INVALID_IMAGE in PublishValidator.validate(invalidMediaDraft))

        val oversizedTotal = validDraft().copy(
            media = (1..7).map { validMedia("m$it", size = 31L * 1024L * 1024L) },
        )
        assertTrue(PublishReadinessIssue.TOTAL_SIZE_EXCEEDED in PublishValidator.validate(oversizedTotal))

        val longTitle = validDraft().copy(title = "a".repeat(33))
        assertTrue(PublishReadinessIssue.TITLE_TOO_LONG in PublishValidator.validate(longTitle))

        val tooManyTags = validDraft().copy(tags = (1..11).map { PublishTagItem("tag$it") })
        assertTrue(PublishReadinessIssue.TOO_MANY_TAGS in PublishValidator.validate(tooManyTags))
    }

    @Test
    fun `tag parser handles object tags, plain string tags, hashes and duplicates`() {
        val objJson = """
            {"tags":[
              {"name":"パワーパフガールズ","translated_name":"飞天小女警","work_count":5356},
              {"name":"#パワーパフガールズ","translated_name":"dup","work_count":1},
              {"name":"可愛い","translated_name":"可爱","work_count":154286},
              "オリジナル"
            ]}
        """.trimIndent()
        val parsed = PublishTagParser.parse(gson.fromJson(objJson, UploadTagsResponse::class.java))
        assertEquals(3, parsed.size)
        assertEquals("パワーパフガールズ", parsed[0].name)
        assertEquals("飞天小女警", parsed[0].translatedName)
        assertEquals(5356, parsed[0].workCount)
        assertEquals("可愛い", parsed[1].name)
        assertEquals("オリジナル", parsed[2].name)
        assertNull(parsed[2].translatedName)

        val emptyParsed = PublishTagParser.parse(gson.fromJson("""{"tags":[]}""", UploadTagsResponse::class.java))
        assertTrue(emptyParsed.isEmpty())
    }

    @Test
    fun `draft codec roundtrips full draft cleanly and ignores corrupt input`() {
        val original = validDraft().copy(
            workType = PublishWorkType.MANGA,
            ageRating = PublishAgeRating.R18G,
            aiType = PublishAiType.AI_GENERATED,
            visibility = PublishVisibility.LOGIN_ONLY,
            commentsEnabled = false,
            allowCitationWork = false,
            allowOthersEditTags = false,
            isUserEvent = true,
            media = listOf(validMedia("p1"), validMedia("p2").copy(willTranscodeTo = "JPG")),
        )
        val encoded = PublishDraftCodec.encode(original)
        val decoded = PublishDraftCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(original, decoded)
        assertEquals(PublishWorkType.MANGA, decoded!!.workType)

        // Legacy v1 draft JSON without work_type defaults cleanly to ILLUST
        val legacyDecoded = PublishDraftCodec.decode("""{"v":1,"title":"旧草稿","caption":""}""")
        assertNotNull(legacyDecoded)
        assertEquals(PublishWorkType.ILLUST, legacyDecoded!!.workType)
        assertNull(PublishDraftCodec.decode("{not-json"))
        assertNull(PublishDraftCodec.decode(""))
    }

    @Test
    fun `media preparer detects magic bytes, animated gif, and transcodable formats`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals(
            PublishMediaPreparer.DetectedKind.JPEG,
            PublishMediaPreparer.detectImageKind(jpeg, jpeg.size, null, "a.bin"),
        )
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertEquals(
            PublishMediaPreparer.DetectedKind.PNG,
            PublishMediaPreparer.detectImageKind(png, png.size, null, "a.bin"),
        )
        val webp = "RIFF1234WEBP".toByteArray(Charsets.US_ASCII)
        assertEquals(
            PublishMediaPreparer.DetectedKind.TRANSCODABLE,
            PublishMediaPreparer.detectImageKind(webp, webp.size, "image/webp", "a.webp"),
        )
        val heic = byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray(Charsets.US_ASCII)
        assertEquals(
            PublishMediaPreparer.DetectedKind.TRANSCODABLE,
            PublishMediaPreparer.detectImageKind(heic, heic.size, "image/heic", "a.heic"),
        )

        val staticGif = byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0, 0, 0, 0, 0)
        assertEquals(1, PublishMediaPreparer.countGifFrames(staticGif, staticGif.size))
        val animatedGif = staticGif + staticGif
        assertEquals(2, PublishMediaPreparer.countGifFrames(animatedGif, animatedGif.size))
    }

    @Test
    fun `aggregate upload tracker tracks multi-slot progress and handles slot rewrite without overflow`() {
        val percents = mutableListOf<Int>()
        val tracker = AggregateUploadTracker(totalBytes = 1000L) { _, _, pct ->
            percents += pct
        }
        tracker.updateSlot(0, 250L)
        tracker.updateSlot(0, 500L)
        // 模拟 slot 0 重试重传，总进度不会超过 100%
        tracker.updateSlot(0, 0L)
        tracker.updateSlot(0, 500L)
        tracker.updateSlot(1, 500L)
        assertEquals(100, percents.last())
        assertTrue(percents.all { it in 0..100 })
    }

    @Test
    fun `aggregate upload tracker resets trailing slots when full upload replays from slot 0`() {
        val emitted = mutableListOf<Pair<Long, Int>>()
        val tracker = AggregateUploadTracker(totalBytes = 1000L) { sent, _, pct ->
            emitted += sent to pct
        }
        // 第一轮写完 slot 0 和部分 slot 1 后触发 400 OAuth 重放
        tracker.updateSlot(0, 500L)
        tracker.updateSlot(1, 400L)
        assertEquals(900L to 90, emitted.last())

        // 重放从 slot 0 = 0L 重启，必须清零 slot 1 残留而不是停在 40%
        tracker.updateSlot(0, 0L)
        assertEquals(0L to 0, emitted.last())
        tracker.updateSlot(0, 500L)
        assertEquals(500L to 50, emitted.last())
        tracker.updateSlot(1, 500L)
        assertEquals(1000L to 100, emitted.last())
    }

    @Test
    fun `pruneStaleTempFiles deletes expired upload temps and keeps fresh or unrelated files`() {
        val dir = Files.createTempDirectory("publish_tmp_prune_test").toFile()
        try {
            val nowMs = 1_700_000_000_000L
            val staleUpload = File(dir, "upload_old_0.jpeg").apply {
                writeText("stale")
                setLastModified(nowMs - 2L * 60L * 60L * 1000L)
            }
            val freshUpload = File(dir, "upload_fresh_0.png").apply {
                writeText("fresh")
                setLastModified(nowMs - 5L * 60L * 1000L)
            }
            val unrelatedOld = File(dir, "other_file.tmp").apply {
                writeText("keep")
                setLastModified(nowMs - 5L * 60L * 60L * 1000L)
            }

            pruneStaleTempFiles(dir, nowMs = nowMs)

            assertFalse(staleUpload.exists())
            assertTrue(freshUpload.exists())
            assertTrue(unrelatedOld.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `publish route is disabled on Lite flavor and enabled on standard build`() {
        assertFalse(DiscoverRankPolicy.isAvailable(TemplateRoute.PUBLISH_ILLUST, isLite = true))
        assertTrue(DiscoverRankPolicy.isAvailable(TemplateRoute.PUBLISH_ILLUST, isLite = false))
    }
}
