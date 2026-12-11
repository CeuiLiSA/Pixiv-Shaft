package ceui.pixiv.ui.settings.downloadpath

import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.BucketDefaults
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.template.DefaultTemplates
import ceui.pixiv.download.template.PageNumbering
import ceui.pixiv.download.template.TemplateSamples
import ceui.pixiv.download.template.TemplateValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPathModelsTest {

    private val images = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images)
    private val downloads = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads)

    @Test
    fun `matchActivePreset recognizes every official preset and returns null on customization`() {
        for (id in ConfigPresets.Id.entries) {
            val cfg = ConfigPresets.of(id, images, downloads)
            assertEquals("Preset $id should match", id, DownloadPathRules.matchActivePreset(cfg))
        }

        val customized = ConfigPresets.of(ConfigPresets.Id.ByAuthor, images, downloads)
            .withBucket(Bucket.Caption, BucketConfig(template = "Custom/{title}_{id}.txt"))
        assertNull(DownloadPathRules.matchActivePreset(customized))
    }

    @Test
    fun `applyPresetPreservingUserPrefs keeps numbering, wifi, overwrite and per-bucket storage`() {
        val current = DownloadConfig(
            defaults = BucketDefaults(
                template = DefaultTemplates.ILLUST,
                storage = images,
                overwrite = OverwritePolicy.Skip,
            ),
            perBucket = mapOf(
                Bucket.Novel to BucketConfig(storage = downloads, overwrite = OverwritePolicy.Rename),
                Bucket.Ugoira to BucketConfig(storage = downloads),
            ),
            wifiOnly = true,
            pageIndexFrom1 = false,
            padPageNumber = true,
        )

        val next = DownloadPathRules.applyPresetPreservingUserPrefs(current, ConfigPresets.Id.Modern)
        assertEquals(ConfigPresets.Id.Modern, DownloadPathRules.matchActivePreset(next))
        assertTrue(next.wifiOnly)
        assertFalse(next.pageIndexFrom1)
        assertTrue(next.padPageNumber)
        assertEquals(OverwritePolicy.Skip, next.defaults.overwrite)
        assertEquals(downloads, next.resolve(Bucket.Ugoira).storage)
        assertEquals(downloads, next.resolve(Bucket.Novel).storage)
        assertEquals(OverwritePolicy.Rename, next.resolve(Bucket.Novel).overwrite)
        // 非图片桶绝不回落到相册卷
        assertEquals(downloads, next.resolve(Bucket.Backup).storage)
        assertEquals(downloads, next.resolve(Bucket.Log).storage)
    }

    @Test
    fun `resetAllTemplatesPreservingPrefs restores defaults template even after applying Modern preset`() {
        val modern = DownloadPathRules.applyPresetPreservingUserPrefs(
            DownloadConfig(
                defaults = BucketDefaults(
                    template = DefaultTemplates.ILLUST,
                    storage = images,
                    overwrite = OverwritePolicy.Skip,
                ),
                wifiOnly = true,
                pageIndexFrom1 = false,
                padPageNumber = true,
            ),
            ConfigPresets.Id.Modern,
        )

        val reset = DownloadPathRules.resetAllTemplatesPreservingPrefs(modern)
        assertEquals(DefaultTemplates.ILLUST, reset.resolve(Bucket.Illust).template)
        assertEquals(DefaultTemplates.UGOIRA, reset.resolve(Bucket.Ugoira).template)
        assertEquals(DefaultTemplates.NOVEL, reset.resolve(Bucket.Novel).template)
        assertEquals(DefaultTemplates.NOVEL_SERIES, reset.resolve(Bucket.NovelSeries).template)
        assertEquals(DefaultTemplates.CAPTION, reset.resolve(Bucket.Caption).template)
        assertEquals(DefaultTemplates.BACKUP, reset.resolve(Bucket.Backup).template)
        assertEquals(DefaultTemplates.LOG, reset.resolve(Bucket.Log).template)
        assertEquals(ConfigPresets.Id.ShaftClassic, DownloadPathRules.matchActivePreset(reset))
        assertTrue(reset.wifiOnly)
        assertFalse(reset.pageIndexFrom1)
        assertTrue(reset.padPageNumber)
        assertEquals(OverwritePolicy.Skip, reset.defaults.overwrite)
    }

    @Test
    fun `VisualTemplateBuilder round-trips default templates and standard presets losslessly`() {
        val roundTripPresets = listOf(
            ConfigPresets.Id.ShaftClassic,
            ConfigPresets.Id.Modern,
            ConfigPresets.Id.Flat,
            ConfigPresets.Id.ByDate,
            ConfigPresets.Id.ByAuthor,
            ConfigPresets.Id.ByAuthorAndDate,
            ConfigPresets.Id.ByAuthorMultiPageGroup,
            ConfigPresets.Id.BySeries,
            ConfigPresets.Id.Minimal,
            ConfigPresets.Id.RFilter,
        )
        for (id in roundTripPresets) {
            val cfg = ConfigPresets.of(id, images, downloads)
            for (bucket in listOf(Bucket.Illust, Bucket.Ugoira, Bucket.Novel, Bucket.Caption, Bucket.Backup, Bucket.Log)) {
                val src = cfg.resolve(bucket).template
                val spec = VisualTemplateBuilder.tryParse(src, bucket)
                assertNotNull("Expected lossless visual parse for $id / $bucket: $src", spec)
                assertEquals(src, VisualTemplateBuilder.build(spec!!, bucket))
            }
        }
    }

    @Test
    fun `VisualTemplateBuilder returns null on arbitrary custom literal templates`() {
        val custom = "MyPixiv/[?R18:NSFW_Folder/]【{author}】{title}__custom_{id}.{ext}"
        assertNull(VisualTemplateBuilder.tryParse(custom, Bucket.Illust))
    }

    @Test
    fun `VisualTemplateBuilder always produces valid templates across combinations`() {
        val spec = VisualTemplateSpec(
            rootFolder = "",
            r18Folder = R18FolderMode.R18_AND_SFW,
            aiFolder = AiFolderMode.AI_AND_HUMAN,
            authorFolder = AuthorFolderMode.WITH_ID,
            dateFolder = DateFolderMode.YEAR_AND_MONTH,
            multiPageFolder = true,
            filenameBlocks = listOf(
                FilenameBlock.TITLE,
                FilenameBlock.ID,
                FilenameBlock.DIMENSIONS,
                FilenameBlock.PAGE_MULTI_ONLY,
            ),
            separator = NameSeparator.HYPHEN,
            extension = "{ext}",
        )
        val built = VisualTemplateBuilder.build(spec, Bucket.Illust)
        val validation = TemplateValidator.validate(built, Bucket.Illust)
        assertTrue("Expected valid built template: $built, errors=${validation.errors}", validation.ok)
        assertEquals(spec, VisualTemplateBuilder.tryParse(built, Bucket.Illust))
    }

    @Test
    fun `TemplateSamples previewPages differentiates scenarios and page numbering`() {
        val template = "Shaft/[?R18:R18/][?AI:AI/][?p>1:{title} {id}/]{title}_{id}[?p>1:_p{page}].{ext}"

        val multiR18Padded = TemplateSamples.previewPages(
            template,
            Bucket.Illust,
            TemplateSamples.PreviewScenario.DEFAULT,
            PageNumbering(indexFrom1 = true, padded = true),
        ) as TemplateSamples.PagesPreview.Ok
        assertEquals(2, multiR18Padded.pages.size)
        assertTrue(multiR18Padded.pages[0].directory.contains("R18"))
        assertTrue(multiR18Padded.pages[0].filename.endsWith("_p01.jpg"))
        assertTrue(multiR18Padded.pages[1].filename.endsWith("_p02.jpg"))

        val singleSfw = TemplateSamples.previewPages(
            template,
            Bucket.Illust,
            TemplateSamples.PreviewScenario.ILLUST_SINGLE_SFW,
            PageNumbering(indexFrom1 = true, padded = true),
        ) as TemplateSamples.PagesPreview.Ok
        assertEquals(1, singleSfw.pages.size)
        assertFalse(singleSfw.pages[0].directory.contains("R18"))
        assertFalse(singleSfw.pages[0].directory.contains("AI"))
        assertFalse(singleSfw.pages[0].filename.contains("_p"))

        val multiAiZeroBased = TemplateSamples.previewPages(
            template,
            Bucket.Illust,
            TemplateSamples.PreviewScenario.ILLUST_MULTI_AI,
            PageNumbering(indexFrom1 = false, padded = false),
        ) as TemplateSamples.PagesPreview.Ok
        assertEquals(2, multiAiZeroBased.pages.size)
        assertTrue(multiAiZeroBased.pages[0].directory.contains("AI"))
        assertTrue(multiAiZeroBased.pages[0].filename.endsWith("_p0.jpg"))
        assertTrue(multiAiZeroBased.pages[1].filename.endsWith("_p1.jpg"))
    }

    @Test
    fun `TemplateSyntaxHighlighter tokenizes variables, conditions and slashes accurately`() {
        val src = "Shaft/[?R18:R18/]{author}/{title}_{id}[?p>1:_p{page}].{ext}"
        val tokens = TemplateSyntaxHighlighter.tokenize(src)
        val vars = tokens.filter { it.kind == TemplateSyntaxHighlighter.TokenKind.VARIABLE }
            .map { src.substring(it.start, it.end) }
        val conds = tokens.filter { it.kind == TemplateSyntaxHighlighter.TokenKind.CONDITION }
            .map { src.substring(it.start, it.end) }

        assertEquals(listOf("{author}", "{title}", "{id}", "{page}", "{ext}"), vars)
        assertEquals(listOf("[?R18:", "]", "[?p>1:", "]"), conds)
    }

    @Test
    fun `VisualTemplateBuilder handles leading and middle multi-page block cleanly without stray separator`() {
        val leading = VisualTemplateSpec(
            rootFolder = "Shaft",
            filenameBlocks = listOf(FilenameBlock.PAGE_MULTI_ONLY, FilenameBlock.TITLE, FilenameBlock.ID),
            separator = NameSeparator.UNDERSCORE,
            extension = "{ext}",
        )
        val leadingSrc = VisualTemplateBuilder.build(leading, Bucket.Illust)
        assertEquals("Shaft/[?p>1:p{page}_]{title}_{id}.{ext}", leadingSrc)
        assertEquals(leading, VisualTemplateBuilder.tryParse(leadingSrc, Bucket.Illust))
        val singlePreview = TemplateSamples.preview(
            leadingSrc,
            Bucket.Illust,
            TemplateSamples.PreviewScenario.ILLUST_SINGLE_SFW,
            PageNumbering(indexFrom1 = true, padded = false),
        ) as TemplateSamples.Preview.Ok
        assertFalse(
            "Single-page filename must not start with separator: ${singlePreview.cleaned.filename}",
            singlePreview.cleaned.filename.startsWith("_"),
        )

        val middle = VisualTemplateSpec(
            rootFolder = "Shaft",
            filenameBlocks = listOf(FilenameBlock.TITLE, FilenameBlock.PAGE_MULTI_ONLY, FilenameBlock.ID),
            separator = NameSeparator.UNDERSCORE,
            extension = "{ext}",
        )
        val middleSrc = VisualTemplateBuilder.build(middle, Bucket.Illust)
        assertEquals("Shaft/{title}[?p>1:_p{page}]_{id}.{ext}", middleSrc)
        assertEquals(middle, VisualTemplateBuilder.tryParse(middleSrc, Bucket.Illust))
    }

    @Test
    fun `catalog retains full legacy variables, created timestamp format, and flat illust example`() {
        val backupVars = DownloadPathCatalog.insertVariablesFor(Bucket.Backup)
        assertTrue(backupVars.any { it.insert == "{created:yyyyMMdd_HHmmss}" })

        val ugoiraVars = DownloadPathCatalog.insertVariablesFor(Bucket.Ugoira).map { it.insert }.toSet()
        assertTrue(setOf("{w}", "{h}", "{ext}", "{created:yyyyMMdd_HHmmss}").all { it in ugoiraVars })

        val captionVars = DownloadPathCatalog.insertVariablesFor(Bucket.Caption).map { it.insert }.toSet()
        assertTrue(setOf("{w}", "{h}", "{pages}").all { it in captionVars })

        val captionConds = DownloadPathCatalog.insertConditionsFor(Bucket.Caption).map { it.codeLabel }.toSet()
        assertTrue("[?p>1:…]" in captionConds && "[?!p>1:…]" in captionConds)

        val illustQuick = DownloadPathCatalog.quickTemplatesFor(Bucket.Illust).map { it.template }
        assertTrue("Shaft/{title} {id}[?p>1: p{page}].{ext}" in illustQuick)

        // #1363 纳入小说整理迁移：小说模板变更也应触发重命名/整理追问。
        val base = ConfigPresets.of(ConfigPresets.Id.ShaftClassic, images, downloads)
        val novelChanged = base.withBucket(Bucket.Novel, BucketConfig(template = "Shaft/Novels/{title}_{id}.txt"))
        assertTrue(DownloadPathRules.renameableTemplatesChanged(base, novelChanged))
    }
}
