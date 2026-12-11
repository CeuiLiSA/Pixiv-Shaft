package ceui.pixiv.download.template

import ceui.pixiv.download.model.Author
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.Flag
import ceui.pixiv.download.model.ItemMeta
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.download.sanitize.FsSanitizer
import java.time.Instant

/**
 * Sample metadata per bucket for UI template previews. Calling [preview] lets
 * the settings screen show the user exactly what path their template will
 * produce, post-sanitization.
 */
object TemplateSamples {

    enum class PreviewScenario {
        /** 默认代表样本：插画为 4P R18 多图，小说为系列第 3 章，其余类型为其唯一样本。 */
        DEFAULT,

        /** 单图全年龄插画，用于直观对比 `[?p>1:...]` 与 `[?R18:...]` 未触发时的路径。 */
        ILLUST_SINGLE_SFW,

        /** AI 生成多图插画，用于直观对比 `[?AI:...]` 触发时的路径。 */
        ILLUST_MULTI_AI,

        /** 单篇全年龄小说，用于对比 `[?series:...]` 与 `[?R18:...]` 未触发时的路径。 */
        NOVEL_STANDALONE,
    }

    private val CREATED = Instant.parse("2024-08-15T09:32:10Z")

    val ILLUST_SAMPLE = ItemMeta(
        id = 123456789L,
        title = "夏日/祭り・花火",
        author = Author(55555L, "藍染 <Aizen>"),
        createdAt = CREATED,
        page = 1,
        totalPages = 4,
        width = 1920, height = 1080,
        flags = setOf(Flag.R18, Flag.Original),
    )

    val ILLUST_SINGLE_SFW_SAMPLE = ItemMeta(
        id = 987654321L,
        title = "青空と入道雲",
        author = Author(24680L, "星野ミカ"),
        createdAt = CREATED,
        page = 0,
        totalPages = 1,
        width = 2480, height = 3508,
        flags = setOf(Flag.Original),
    )

    val ILLUST_MULTI_AI_SAMPLE = ItemMeta(
        id = 112233445L,
        title = "Neon City 2099",
        author = Author(67890L, "SynthArt"),
        createdAt = CREATED,
        page = 0,
        totalPages = 3,
        width = 2048, height = 2048,
        flags = setOf(Flag.AI),
    )

    val NOVEL_SAMPLE = ItemMeta(
        id = 7777777L,
        title = "Example Novel: Chapter 1",
        author = Author(12345L, "Example Author"),
        createdAt = CREATED,
        flags = setOf(Flag.R18, Flag.Series),
        seriesTitle = "Example Series",
        seriesOrder = 3,
        seriesTotal = 12,
    )

    val NOVEL_STANDALONE_SAMPLE = ItemMeta(
        id = 6666666L,
        title = "雨の降る夜に",
        author = Author(34567L, "白石"),
        createdAt = CREATED,
        flags = emptySet(),
    )

    /**
     * 合并下载的合集文件：id / title 都是**系列**的，`{chapters}` 是这份合集里的
     * 章节数。没有单篇序号，所以不给 seriesOrder——模板里写了 `{series_order}`
     * 的话预览就是空串，和真实渲染一致。
     */
    val NOVEL_SERIES_SAMPLE = ItemMeta(
        id = 1234567L,
        title = "Example Series",
        author = Author(12345L, "Example Author"),
        createdAt = CREATED,
        flags = setOf(Flag.Series),
        seriesTitle = "Example Series",
        seriesTotal = 12,
    )

    val UGOIRA_SAMPLE = ItemMeta(
        id = 88888L,
        title = "うごイラ sample",
        author = Author(999L, "Ugoira Artist"),
        createdAt = CREATED,
        flags = setOf(Flag.Animated),
    )

    /** 备份桶：`{title}` 是备份类型名，不是作品标题（见 DownloadItems.backupDestination）。 */
    val BACKUP_SAMPLE = ItemMeta(
        id = 0L,
        title = "Shaft-Backup",
        author = Author(0L, ""),
        createdAt = CREATED,
    )

    /** 日志桶：`{title}` 固定为 `log`，文件名主要靠 `{created}` 生成。 */
    val LOG_SAMPLE = ItemMeta(
        id = 0L,
        title = "log",
        author = Author(0L, ""),
        createdAt = CREATED,
    )

    private val DEFAULT_EXT: Map<Bucket, String> = mapOf(
        Bucket.Illust to "jpg",
        Bucket.Ugoira to "gif",
        Bucket.Novel to "txt",
        Bucket.NovelSeries to "txt",
        Bucket.Caption to "txt",
        Bucket.Backup to "json",
        Bucket.Log to "txt",
        Bucket.TempCache to "bin",
    )

    fun scenariosFor(bucket: Bucket): List<PreviewScenario> = when (bucket) {
        Bucket.Illust -> listOf(
            PreviewScenario.DEFAULT,
            PreviewScenario.ILLUST_SINGLE_SFW,
            PreviewScenario.ILLUST_MULTI_AI,
        )
        Bucket.Novel -> listOf(
            PreviewScenario.DEFAULT,
            PreviewScenario.NOVEL_STANDALONE,
        )
        else -> listOf(PreviewScenario.DEFAULT)
    }

    fun sampleFor(bucket: Bucket, scenario: PreviewScenario = PreviewScenario.DEFAULT): ItemMeta = when (bucket) {
        Bucket.Novel -> when (scenario) {
            PreviewScenario.NOVEL_STANDALONE -> NOVEL_STANDALONE_SAMPLE
            else -> NOVEL_SAMPLE
        }
        Bucket.NovelSeries -> NOVEL_SERIES_SAMPLE
        Bucket.Ugoira -> UGOIRA_SAMPLE
        Bucket.Backup -> BACKUP_SAMPLE
        Bucket.Log -> LOG_SAMPLE
        Bucket.Illust -> when (scenario) {
            PreviewScenario.ILLUST_SINGLE_SFW -> ILLUST_SINGLE_SFW_SAMPLE
            PreviewScenario.ILLUST_MULTI_AI -> ILLUST_MULTI_AI_SAMPLE
            else -> ILLUST_SAMPLE
        }
        else -> ILLUST_SAMPLE
    }

    fun preview(templateSource: String, bucket: Bucket): Preview =
        preview(templateSource, bucket, PreviewScenario.DEFAULT, numbering = null)

    fun preview(
        templateSource: String,
        bucket: Bucket,
        scenario: PreviewScenario,
        numbering: PageNumbering? = null,
    ): Preview = try {
        val template = Template.compile(templateSource)
        val meta = sampleFor(bucket, scenario)
        val ext = DEFAULT_EXT.getValue(bucket)
        val raw = if (numbering != null) {
            template.render(meta, ext, numbering)
        } else {
            template.render(meta, ext)
        }
        val cleaned = FsSanitizer.clean(raw)
        Preview.Ok(raw = raw, cleaned = cleaned)
    } catch (e: Exception) {
        Preview.Failure(e.message ?: "compile error")
    }

    /**
     * 为文件树预览一次渲染多页样本：若样本为多图插画（[ItemMeta.totalPages] > 1），
     * 依次渲染第 1 页与第 2 页（0-based index 0 与 1），让用户直观看到多张图片在目录里的排布与页码格式。
     */
    fun previewPages(
        templateSource: String,
        bucket: Bucket,
        scenario: PreviewScenario = PreviewScenario.DEFAULT,
        numbering: PageNumbering? = null,
        maxPages: Int = 2,
    ): PagesPreview = try {
        val template = Template.compile(templateSource)
        val baseMeta = sampleFor(bucket, scenario)
        val ext = DEFAULT_EXT.getValue(bucket)
        val count = if (bucket == Bucket.Illust && baseMeta.totalPages > 1) {
            minOf(baseMeta.totalPages, maxPages.coerceAtLeast(1))
        } else {
            1
        }
        val pages = (0 until count).map { pageIdx ->
            val meta = if (bucket == Bucket.Illust && baseMeta.totalPages > 1) {
                baseMeta.copy(page = pageIdx)
            } else {
                baseMeta
            }
            val raw = if (numbering != null) {
                template.render(meta, ext, numbering)
            } else {
                template.render(meta, ext)
            }
            FsSanitizer.clean(raw)
        }
        PagesPreview.Ok(pages = pages, totalPages = baseMeta.totalPages)
    } catch (e: Exception) {
        PagesPreview.Failure(e.message ?: "compile error")
    }

    sealed interface Preview {
        data class Ok(val raw: RelativePath, val cleaned: RelativePath) : Preview
        data class Failure(val message: String) : Preview
    }

    sealed interface PagesPreview {
        data class Ok(val pages: List<RelativePath>, val totalPages: Int) : PagesPreview
        data class Failure(val message: String) : PagesPreview
    }
}
