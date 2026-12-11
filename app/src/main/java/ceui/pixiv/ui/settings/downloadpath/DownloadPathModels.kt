package ceui.pixiv.ui.settings.downloadpath

import androidx.annotation.StringRes
import ceui.lisa.R
import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.template.DefaultTemplates
import ceui.pixiv.download.template.TemplateValidator

/**
 * 「下载路径 / 文件名」页的纯逻辑模型层：
 * - 预设目录、分类、匹配与无损切换
 * - 模板语法词法切分（供输入框高亮）
 * - 可视化积木与 DSL 模板的双向构建/解析引擎
 * - 校验报错的人话本地化映射
 */

internal enum class TopologyKind {
    CLASSIC,
    BY_AUTHOR,
    MULTI_PAGE_GROUP,
    MODERN,
    BY_DATE,
    AUTHOR_AND_DATE,
    R_FILTER,
    BY_SERIES,
    FLAT,
    MINIMAL,
    DETAILED,
}

internal enum class PresetGroup {
    RECOMMENDED,
    ORGANIZED,
    SPECIALIZED,
}

internal data class PresetMeta(
    val id: ConfigPresets.Id,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descRes: Int,
    val topology: TopologyKind,
    val group: PresetGroup,
    val featured: Boolean = false,
    val previewBucket: Bucket = Bucket.Illust,
)

internal data class QuickTemplateItem(
    @param:StringRes val labelRes: Int,
    val template: String,
)

internal data class InsertTokenItem(
    val insert: String,
    val codeLabel: String,
    @param:StringRes val humanLabelRes: Int,
    @param:StringRes val explainRes: Int,
    val isCondition: Boolean = false,
)

internal object DownloadPathCatalog {

    val USER_BUCKETS: List<Bucket> = listOf(
        Bucket.Illust,
        Bucket.Ugoira,
        Bucket.Novel,
        Bucket.NovelSeries,
        Bucket.Caption,
        Bucket.Backup,
        Bucket.Log,
    )

    val PRIMARY_BUCKETS: List<Bucket> = listOf(
        Bucket.Illust,
        Bucket.Ugoira,
        Bucket.Novel,
        Bucket.NovelSeries,
    )

    val SECONDARY_BUCKETS: List<Bucket> = listOf(
        Bucket.Caption,
        Bucket.Backup,
        Bucket.Log,
    )

    val PRESETS: List<PresetMeta> = listOf(
        PresetMeta(
            id = ConfigPresets.Id.ShaftClassic,
            titleRes = R.string.dp_preset_classic_title,
            descRes = R.string.dp_preset_classic_desc,
            topology = TopologyKind.CLASSIC,
            group = PresetGroup.RECOMMENDED,
            featured = true,
        ),
        PresetMeta(
            id = ConfigPresets.Id.ByAuthor,
            titleRes = R.string.dp_preset_by_author_title,
            descRes = R.string.dp_preset_by_author_desc,
            topology = TopologyKind.BY_AUTHOR,
            group = PresetGroup.RECOMMENDED,
            featured = true,
        ),
        PresetMeta(
            id = ConfigPresets.Id.ByAuthorMultiPageGroup,
            titleRes = R.string.dp_preset_multipage_title,
            descRes = R.string.dp_preset_multipage_desc,
            topology = TopologyKind.MULTI_PAGE_GROUP,
            group = PresetGroup.RECOMMENDED,
            featured = true,
        ),
        PresetMeta(
            id = ConfigPresets.Id.Modern,
            titleRes = R.string.dp_preset_modern_title,
            descRes = R.string.dp_preset_modern_desc,
            topology = TopologyKind.MODERN,
            group = PresetGroup.RECOMMENDED,
            featured = true,
        ),
        PresetMeta(
            id = ConfigPresets.Id.ByDate,
            titleRes = R.string.dp_preset_by_date_title,
            descRes = R.string.dp_preset_by_date_desc,
            topology = TopologyKind.BY_DATE,
            group = PresetGroup.ORGANIZED,
            featured = true,
        ),
        PresetMeta(
            id = ConfigPresets.Id.ByAuthorAndDate,
            titleRes = R.string.dp_preset_author_date_title,
            descRes = R.string.dp_preset_author_date_desc,
            topology = TopologyKind.AUTHOR_AND_DATE,
            group = PresetGroup.ORGANIZED,
        ),
        PresetMeta(
            id = ConfigPresets.Id.RFilter,
            titleRes = R.string.dp_preset_r_filter_title,
            descRes = R.string.dp_preset_r_filter_desc,
            topology = TopologyKind.R_FILTER,
            group = PresetGroup.ORGANIZED,
            featured = true,
        ),
        PresetMeta(
            id = ConfigPresets.Id.BySeries,
            titleRes = R.string.dp_preset_by_series_title,
            descRes = R.string.dp_preset_by_series_desc,
            topology = TopologyKind.BY_SERIES,
            group = PresetGroup.ORGANIZED,
            previewBucket = Bucket.Novel,
        ),
        PresetMeta(
            id = ConfigPresets.Id.Flat,
            titleRes = R.string.dp_preset_flat_title,
            descRes = R.string.dp_preset_flat_desc,
            topology = TopologyKind.FLAT,
            group = PresetGroup.SPECIALIZED,
        ),
        PresetMeta(
            id = ConfigPresets.Id.Minimal,
            titleRes = R.string.dp_preset_minimal_title,
            descRes = R.string.dp_preset_minimal_desc,
            topology = TopologyKind.MINIMAL,
            group = PresetGroup.SPECIALIZED,
        ),
        PresetMeta(
            id = ConfigPresets.Id.Detailed,
            titleRes = R.string.dp_preset_detailed_title,
            descRes = R.string.dp_preset_detailed_desc,
            topology = TopologyKind.DETAILED,
            group = PresetGroup.SPECIALIZED,
        ),
    )

    fun presetMeta(id: ConfigPresets.Id): PresetMeta = PRESETS.first { it.id == id }

    /**
     * 主页横滑画廊展示的精选方案：保留核心 6 套，若当前已激活某套非精选方案，
     * 把它一起带进来并放在显眼位置，确保主界面始终看得见「当前在用哪一套」。
     */
    fun featuredPresets(activeId: ConfigPresets.Id?): List<PresetMeta> {
        val base = PRESETS.filter { it.featured }.toMutableList()
        if (activeId != null && base.none { it.id == activeId }) {
            base.add(0, presetMeta(activeId))
        }
        return base
    }

    @StringRes
    fun bucketTitleRes(bucket: Bucket): Int = when (bucket) {
        Bucket.Illust -> R.string.download_path_bucket_illust
        Bucket.Ugoira -> R.string.download_path_bucket_ugoira
        Bucket.Novel -> R.string.download_path_bucket_novel
        Bucket.NovelSeries -> R.string.download_path_bucket_novel_series
        Bucket.Caption -> R.string.download_path_bucket_caption
        Bucket.Backup -> R.string.download_path_bucket_backup
        Bucket.Log -> R.string.download_path_bucket_log
        Bucket.TempCache -> R.string.download_path_bucket_log
    }

    @StringRes
    fun bucketShortLabelRes(bucket: Bucket): Int = when (bucket) {
        Bucket.Illust -> R.string.dp_bucket_short_illust
        Bucket.Ugoira -> R.string.dp_bucket_short_ugoira
        Bucket.Novel -> R.string.dp_bucket_short_novel
        Bucket.NovelSeries -> R.string.dp_bucket_short_novel_series
        Bucket.Caption -> R.string.dp_bucket_short_caption
        Bucket.Backup -> R.string.dp_bucket_short_backup
        Bucket.Log -> R.string.dp_bucket_short_log
        Bucket.TempCache -> R.string.dp_bucket_short_log
    }

    fun quickTemplatesFor(bucket: Bucket): List<QuickTemplateItem> = when (bucket) {
        Bucket.Illust -> listOf(
            QuickTemplateItem(R.string.download_path_teach_example_classic_label, DefaultTemplates.ILLUST),
            QuickTemplateItem(
                R.string.download_path_teach_example_flat_label,
                "Shaft/{title} {id}[?p>1: p{page}].{ext}",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_by_author_label,
                "Shaft/{author} ({author_id})/{title} {id}[?p>1: p{page}].{ext}",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_multi_page_group_label,
                "Shaft/{author} ({author_id})/[?p>1:{title} {id}/]{title} {id}[?p>1: p{page}].{ext}",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_date_label,
                "Shaft/{created:yyyy}/{created:yyyy-MM}/{title} {id}[?p>1: p{page}].{ext}",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_r18_label,
                "Shaft/[?R18:R18/][?AI:AI/]{author} ({author_id})/{title} {id}[?p>1: p{page}].{ext}",
            ),
        )
        Bucket.Ugoira -> listOf(
            QuickTemplateItem(R.string.download_path_quick_merge_default, DefaultTemplates.UGOIRA),
            QuickTemplateItem(
                R.string.download_path_teach_example_by_author_label,
                "Shaft/Ugoira/{author} ({author_id})/{title} {id}.gif",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_date_label,
                "Shaft/{created:yyyy}/{created:yyyy-MM}/{title} {id}.gif",
            ),
        )
        Bucket.Novel -> listOf(
            QuickTemplateItem(R.string.download_path_quick_merge_default, DefaultTemplates.NOVEL),
            QuickTemplateItem(
                R.string.download_path_teach_example_novel_series_label,
                "Shaft/Novels/{author}/[?series:{series}/{series_order} ]{title} {id}.txt",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_novel_series_flat_label,
                "Shaft/Novels/[?series:{series}/{series_order} ]{title} {id}.txt",
            ),
            QuickTemplateItem(
                R.string.download_path_teach_example_by_author_label,
                "Shaft/Novels/{author} ({author_id})/{title} {id}.txt",
            ),
        )
        Bucket.NovelSeries -> listOf(
            QuickTemplateItem(R.string.download_path_quick_merge_default, DefaultTemplates.NOVEL_SERIES),
            QuickTemplateItem(
                R.string.download_path_quick_merge_by_author,
                "Shaft/Novels/{author} ({author_id})/{series} 合集 1~{chapters} {id}.{ext}",
            ),
            QuickTemplateItem(
                R.string.download_path_quick_merge_by_series,
                "Shaft/Novels/{series}/{series} 合集 1~{chapters} {id}.{ext}",
            ),
            QuickTemplateItem(
                R.string.download_path_quick_merge_author_date,
                "Shaft/Novels/{author} ({author_id})/{created:yyyy-MM}/{series} 合集 1~{chapters} {id}.{ext}",
            ),
        )
        Bucket.Caption -> listOf(
            QuickTemplateItem(R.string.download_path_quick_merge_default, DefaultTemplates.CAPTION),
            QuickTemplateItem(
                R.string.download_path_teach_example_by_author_label,
                "ShaftDescriptions/{author} ({author_id})/{title}_{id}.txt",
            ),
        )
        Bucket.Backup -> listOf(
            QuickTemplateItem(R.string.download_path_quick_merge_default, DefaultTemplates.BACKUP),
            QuickTemplateItem(
                R.string.download_path_teach_example_date_label,
                "ShaftBackups/{created:yyyy-MM}/{title}_{created:yyyyMMdd_HHmmss}.json",
            ),
        )
        Bucket.Log -> listOf(
            QuickTemplateItem(R.string.download_path_quick_merge_default, DefaultTemplates.LOG),
            QuickTemplateItem(
                R.string.download_path_teach_example_date_label,
                "Shaft/Logs/{created:yyyy-MM}/{created:yyyyMMdd_HHmmss}.txt",
            ),
        )
        Bucket.TempCache -> emptyList()
    }

    fun insertVariablesFor(bucket: Bucket): List<InsertTokenItem> {
        val all = listOf(
            InsertTokenItem("{title}", "{title}", R.string.dp_block_title, R.string.download_path_teach_var_title),
            InsertTokenItem("{id}", "{id}", R.string.dp_block_id, R.string.download_path_teach_var_id),
            InsertTokenItem("{author}", "{author}", R.string.dp_block_author, R.string.download_path_teach_var_author),
            InsertTokenItem("{author_id}", "{author_id}", R.string.dp_block_author_id, R.string.download_path_teach_var_author_id),
            InsertTokenItem("{page}", "{page}", R.string.dp_block_page, R.string.download_path_teach_var_page),
            InsertTokenItem("{pages}", "{pages}", R.string.dp_block_pages, R.string.download_path_teach_var_pages),
            InsertTokenItem("{w}", "{w}", R.string.dp_block_width, R.string.download_path_teach_var_w),
            InsertTokenItem("{h}", "{h}", R.string.dp_block_height, R.string.download_path_teach_var_h),
            InsertTokenItem("{created:yyyyMMdd_HHmmss}", "{created:…}", R.string.dp_block_date, R.string.download_path_teach_var_created),
            InsertTokenItem("{series}", "{series}", R.string.dp_block_series, R.string.download_path_teach_var_series),
            InsertTokenItem("{series_order}", "{series_order}", R.string.dp_block_series_order, R.string.download_path_teach_var_series_order),
            InsertTokenItem("{chapters}", "{chapters}", R.string.dp_block_chapters, R.string.download_path_teach_var_chapters),
            InsertTokenItem("{ext}", "{ext}", R.string.dp_block_ext, R.string.download_path_teach_var_ext),
        )
        return when (bucket) {
            Bucket.Backup -> all.filter { it.codeLabel in setOf("{title}", "{created:…}") }
            Bucket.Log -> all.filter { it.codeLabel in setOf("{created:…}", "{title}") }
            Bucket.Illust -> all.filter { it.codeLabel !in setOf("{series}", "{series_order}", "{chapters}") }
            // Ugoira 与 Caption 的 ItemMeta 同样由 metaOf(illust) 构造，width / height / totalPages 均真实有效。
            Bucket.Ugoira -> all.filter {
                it.codeLabel !in setOf("{page}", "{pages}", "{series}", "{series_order}", "{chapters}")
            }
            Bucket.Caption -> all.filter {
                it.codeLabel !in setOf("{page}", "{series}", "{series_order}", "{chapters}")
            }
            Bucket.Novel -> all.filter { it.codeLabel !in setOf("{page}", "{pages}", "{w}", "{h}") }
            Bucket.NovelSeries -> all.filter { it.codeLabel !in setOf("{page}", "{pages}", "{w}", "{h}", "{series_order}") }
            Bucket.TempCache -> emptyList()
        }
    }

    fun insertConditionsFor(bucket: Bucket): List<InsertTokenItem> {
        val all = listOf(
            InsertTokenItem("[?p>1: p{page}]", "[?p>1:…]", R.string.dp_cond_multipage, R.string.download_path_teach_cond_multipage, isCondition = true),
            InsertTokenItem("[?R18:R18/]", "[?R18:R18/]", R.string.dp_cond_r18, R.string.download_path_teach_cond_r18, isCondition = true),
            InsertTokenItem("[?AI:AI/]", "[?AI:AI/]", R.string.dp_cond_ai, R.string.download_path_teach_cond_ai, isCondition = true),
            InsertTokenItem("[?!R18:safe/]", "[?!R18:safe/]", R.string.dp_cond_sfw, R.string.download_path_teach_cond_not_r18, isCondition = true),
            InsertTokenItem("[?!p>1:]", "[?!p>1:…]", R.string.dp_cond_singlepage, R.string.download_path_teach_cond_singlepage, isCondition = true),
            InsertTokenItem("[?series:{series}/]", "[?series:…]", R.string.dp_cond_series, R.string.download_path_teach_cond_series, isCondition = true),
        )
        return when (bucket) {
            Bucket.Illust, Bucket.Caption -> all.filter { it.codeLabel != "[?series:…]" }
            Bucket.Ugoira -> all.filter { it.codeLabel in setOf("[?R18:R18/]", "[?AI:AI/]", "[?!R18:safe/]") }
            Bucket.Novel -> all.filter { it.codeLabel in setOf("[?series:…]", "[?R18:R18/]", "[?!R18:safe/]") }
            Bucket.NovelSeries -> all.filter { it.codeLabel in setOf("[?R18:R18/]", "[?!R18:safe/]") }
            Bucket.Backup, Bucket.Log, Bucket.TempCache -> emptyList()
        }
    }
}

internal object DownloadPathRules {

    /** 精确检测当前配置是否完整命中某套官方预设，否则返回 null（自定义规则）。 */
    fun matchActivePreset(config: DownloadConfig): ConfigPresets.Id? {
        val images = config.defaults.storage
        val downloads = config.resolve(Bucket.Novel).storage
        return ConfigPresets.Id.entries.firstOrNull { id ->
            val preset = ConfigPresets.of(id, images, downloads)
            DownloadPathCatalog.USER_BUCKETS.all { bucket ->
                config.resolve(bucket).template == preset.resolve(bucket).template
            }
        }
    }

    /**
     * 套用整套预设，同时保留用户所有的存储位置、覆盖策略、Wi-Fi 限制和页码编号习惯。
     * 非图片桶仍按 [DownloadConfig.resolve] 规则自动落到 Downloads / SAF，避免相册卷拒收文本。
     */
    fun applyPresetPreservingUserPrefs(current: DownloadConfig, id: ConfigPresets.Id): DownloadConfig {
        val images = current.defaults.storage
        val downloads = current.resolve(Bucket.Novel).storage
        val preset = ConfigPresets.of(id, images, downloads)

        val mergedPerBucket = LinkedHashMap<Bucket, BucketConfig>()
        val allKeys = (current.perBucket.keys + preset.perBucket.keys).filter { it != Bucket.TempCache }
        for (bucket in allKeys) {
            val presetBucket = preset.perBucket[bucket]
            val currentBucket = current.perBucket[bucket]
            val resolvedStorage = currentBucket?.storage ?: presetBucket?.storage
            val normalizedStorage = when (bucket) {
                Bucket.Illust, Bucket.Ugoira -> resolvedStorage
                else -> resolvedStorage?.forDownloadsBucket()
            }
            val merged = BucketConfig(
                template = presetBucket?.template,
                storage = normalizedStorage,
                overwrite = currentBucket?.overwrite,
            )
            if (merged.template != null || merged.storage != null || merged.overwrite != null) {
                mergedPerBucket[bucket] = merged
            }
        }

        return DownloadConfig(
            version = current.version,
            defaults = current.defaults.copy(template = preset.defaults.template),
            perBucket = mergedPerBucket,
            wifiOnly = current.wifiOnly,
            pageIndexFrom1 = current.pageIndexFrom1,
            padPageNumber = current.padPageNumber,
        )
    }

    /**
     * 恢复全部桶的默认模板（等价于套用 [ConfigPresets.Id.ShaftClassic] 并清除其他桶的模板覆盖），
     * 同时保留用户的存储位置、冲突策略、Wi-Fi 与页码编号习惯。
     * 修正了旧版清空 perBucket 导致 Ugoira/Novel/Log 回退到插画模板的问题。
     */
    fun resetAllTemplatesPreservingPrefs(current: DownloadConfig): DownloadConfig =
        applyPresetPreservingUserPrefs(current, ConfigPresets.Id.ShaftClassic)

    /** 插画 / 动图 / 小说任一模板变化才影响可批量整理迁移的下载记录（#567 / #1363）。 */
    fun renameableTemplatesChanged(before: DownloadConfig, after: DownloadConfig): Boolean =
        listOf(Bucket.Illust, Bucket.Ugoira, Bucket.Novel).any { bucket ->
            before.resolve(bucket).template != after.resolve(bucket).template
        }
}

// ─────────────────────────── 可视化积木双向构建引擎 ───────────────────────────

internal enum class R18FolderMode { NONE, R18_ONLY, R18_AND_SFW }
internal enum class AiFolderMode { NONE, AI_ONLY, AI_AND_HUMAN }
internal enum class AuthorFolderMode { NONE, WITH_ID, NAME_ONLY }
internal enum class DateFolderMode { NONE, YEAR_MONTH, YEAR_AND_MONTH }

internal enum class NameSeparator(val token: String) {
    SPACE(" "),
    UNDERSCORE("_"),
    HYPHEN("-"),
}

internal enum class FilenameBlock(
    @param:StringRes val labelRes: Int,
) {
    TITLE(R.string.dp_block_title),
    ID(R.string.dp_block_id),
    ID_PREFIXED(R.string.dp_block_id_prefixed),
    AUTHOR(R.string.dp_block_author),
    AUTHOR_ID(R.string.dp_block_author_id),
    PAGE_MULTI_ONLY(R.string.dp_block_page_multi),
    PAGE_ALWAYS(R.string.dp_block_page_always),
    PAGES(R.string.dp_block_pages),
    DIMENSIONS(R.string.dp_block_dimensions),
    CREATED_DATE(R.string.dp_block_created_date),
    CREATED_DATETIME(R.string.dp_block_created_datetime),
    SERIES(R.string.dp_block_series),
    SERIES_ORDER(R.string.dp_block_series_order),
    CHAPTERS(R.string.dp_block_chapters),
}

internal data class VisualTemplateSpec(
    val rootFolder: String,
    val r18Folder: R18FolderMode = R18FolderMode.NONE,
    val aiFolder: AiFolderMode = AiFolderMode.NONE,
    val authorFolder: AuthorFolderMode = AuthorFolderMode.NONE,
    val dateFolder: DateFolderMode = DateFolderMode.NONE,
    val seriesFolder: Boolean = false,
    val multiPageFolder: Boolean = false,
    val filenameBlocks: List<FilenameBlock>,
    val separator: NameSeparator = NameSeparator.SPACE,
    val extension: String,
)

internal object VisualTemplateBuilder {

    fun defaultRootOptions(bucket: Bucket): List<String> = when (bucket) {
        Bucket.Illust -> listOf("Shaft", "ShaftImages", "Shaft/Illusts")
        Bucket.Ugoira -> listOf("Shaft", "ShaftImages", "Shaft/Ugoira")
        Bucket.Novel -> listOf("Shaft/Novels", "ShaftNovels", "Shaft")
        Bucket.NovelSeries -> listOf("Shaft/Novels", "ShaftNovels", "Shaft")
        Bucket.Caption -> listOf("ShaftDescriptions", "Shaft/Captions", "Shaft")
        Bucket.Backup -> listOf("ShaftBackups", "Shaft/Backups")
        Bucket.Log -> listOf("Shaft/Logs", "ShaftLogs")
        Bucket.TempCache -> listOf("Shaft")
    }

    fun availableBlocks(bucket: Bucket): List<FilenameBlock> = when (bucket) {
        Bucket.Illust -> listOf(
            FilenameBlock.TITLE,
            FilenameBlock.ID,
            FilenameBlock.PAGE_MULTI_ONLY,
            FilenameBlock.PAGE_ALWAYS,
            FilenameBlock.AUTHOR,
            FilenameBlock.AUTHOR_ID,
            FilenameBlock.PAGES,
            FilenameBlock.DIMENSIONS,
            FilenameBlock.CREATED_DATE,
            FilenameBlock.CREATED_DATETIME,
        )
        Bucket.Ugoira -> listOf(
            FilenameBlock.TITLE,
            FilenameBlock.ID,
            FilenameBlock.AUTHOR,
            FilenameBlock.AUTHOR_ID,
            FilenameBlock.DIMENSIONS,
            FilenameBlock.CREATED_DATE,
            FilenameBlock.CREATED_DATETIME,
        )
        Bucket.Novel -> listOf(
            FilenameBlock.SERIES_ORDER,
            FilenameBlock.TITLE,
            FilenameBlock.ID,
            FilenameBlock.AUTHOR,
            FilenameBlock.AUTHOR_ID,
            FilenameBlock.SERIES,
            FilenameBlock.CREATED_DATE,
            FilenameBlock.CREATED_DATETIME,
        )
        Bucket.NovelSeries -> listOf(
            FilenameBlock.SERIES,
            FilenameBlock.CHAPTERS,
            FilenameBlock.ID,
            FilenameBlock.AUTHOR,
            FilenameBlock.AUTHOR_ID,
            FilenameBlock.CREATED_DATE,
        )
        Bucket.Caption -> listOf(
            FilenameBlock.TITLE,
            FilenameBlock.ID,
            FilenameBlock.AUTHOR,
            FilenameBlock.AUTHOR_ID,
            FilenameBlock.PAGES,
            FilenameBlock.DIMENSIONS,
            FilenameBlock.CREATED_DATE,
        )
        Bucket.Backup -> listOf(
            FilenameBlock.TITLE,
            FilenameBlock.CREATED_DATETIME,
            FilenameBlock.CREATED_DATE,
        )
        Bucket.Log -> listOf(
            FilenameBlock.CREATED_DATETIME,
            FilenameBlock.CREATED_DATE,
            FilenameBlock.TITLE,
        )
        Bucket.TempCache -> emptyList()
    }

    fun defaultExtension(bucket: Bucket): String = when (bucket) {
        Bucket.Illust -> "{ext}"
        Bucket.Ugoira -> "gif"
        Bucket.Novel -> "txt"
        Bucket.NovelSeries -> "{ext}"
        Bucket.Caption -> "txt"
        Bucket.Backup -> "json"
        Bucket.Log -> "txt"
        Bucket.TempCache -> "{ext}"
    }

    fun defaultSpecFor(bucket: Bucket): VisualTemplateSpec =
        tryParse(DefaultTemplates.SOURCES.getValue(bucket), bucket) ?: VisualTemplateSpec(
            rootFolder = defaultRootOptions(bucket).first(),
            filenameBlocks = when (bucket) {
                Bucket.NovelSeries -> listOf(FilenameBlock.SERIES, FilenameBlock.CHAPTERS, FilenameBlock.ID)
                Bucket.Backup -> listOf(FilenameBlock.TITLE, FilenameBlock.CREATED_DATETIME)
                Bucket.Log -> listOf(FilenameBlock.CREATED_DATETIME)
                else -> listOf(FilenameBlock.TITLE, FilenameBlock.ID)
            },
            separator = NameSeparator.UNDERSCORE,
            extension = defaultExtension(bucket),
        )

    /** 将积木配置编译为严格合规的 DSL 模板字符串。 */
    fun build(spec: VisualTemplateSpec, bucket: Bucket): String {
        val sb = StringBuilder()
        val root = spec.rootFolder.trim().trim('/')
        if (root.isNotEmpty()) {
            sb.append(root).append('/')
        }
        when (spec.r18Folder) {
            R18FolderMode.NONE -> Unit
            R18FolderMode.R18_ONLY -> sb.append("[?R18:R18/]")
            R18FolderMode.R18_AND_SFW -> sb.append("[?R18:R18][?!R18:SFW]/")
        }
        when (spec.aiFolder) {
            AiFolderMode.NONE -> Unit
            AiFolderMode.AI_ONLY -> sb.append("[?AI:AI/]")
            AiFolderMode.AI_AND_HUMAN -> sb.append("[?AI:AI/][?!AI:Human/]")
        }
        when (spec.authorFolder) {
            AuthorFolderMode.NONE -> Unit
            AuthorFolderMode.WITH_ID -> sb.append("{author} ({author_id})/")
            AuthorFolderMode.NAME_ONLY -> sb.append("{author}/")
        }
        when (spec.dateFolder) {
            DateFolderMode.NONE -> Unit
            DateFolderMode.YEAR_MONTH -> sb.append("{created:yyyy-MM}/")
            DateFolderMode.YEAR_AND_MONTH -> sb.append("{created:yyyy}/{created:yyyy-MM}/")
        }
        if (spec.seriesFolder) {
            if (bucket == Bucket.NovelSeries) {
                sb.append("{series}/")
            } else if (spec.filenameBlocks.firstOrNull() == FilenameBlock.SERIES_ORDER) {
                sb.append("[?series:{series}/{series_order}${spec.separator.token}]")
            } else {
                sb.append("[?series:{series}/]")
            }
        }
        if (spec.multiPageFolder && bucket == Bucket.Illust) {
            sb.append("[?p>1:{title} {id}/]")
        }

        val effectiveBlocks = spec.filenameBlocks.ifEmpty {
            listOf(if (bucket == Bucket.Log) FilenameBlock.CREATED_DATETIME else FilenameBlock.ID)
        }
        val sep = spec.separator.token
        val seriesOrderEmittedInFolder = spec.seriesFolder &&
            bucket != Bucket.NovelSeries &&
            effectiveBlocks.firstOrNull() == FilenameBlock.SERIES_ORDER

        var hasEmittedFilenamePart = false
        var suppressNextSeparator = false
        effectiveBlocks.forEachIndexed { index, block ->
            if (index == 0 && seriesOrderEmittedInFolder) return@forEachIndexed
            if (block == FilenameBlock.PAGE_MULTI_ONLY) {
                val hasMoreAfter = index < effectiveBlocks.lastIndex
                when {
                    !hasEmittedFilenamePart && hasMoreAfter -> {
                        // 位于首位且后方还有字段：把分隔符包进条件块尾，单图时连分隔符一起消失，避免前导 `_`/`-`。
                        sb.append("[?p>1:p{page}").append(sep).append(']')
                        suppressNextSeparator = true
                    }
                    !hasEmittedFilenamePart -> {
                        sb.append("[?p>1:p{page}]")
                    }
                    else -> {
                        sb.append("[?p>1:").append(sep).append("p{page}]")
                    }
                }
                hasEmittedFilenamePart = true
                return@forEachIndexed
            }
            if (hasEmittedFilenamePart && !suppressNextSeparator) {
                sb.append(sep)
            }
            suppressNextSeparator = false
            sb.append(blockToken(block, sep))
            hasEmittedFilenamePart = true
        }

        val ext = when (bucket) {
            Bucket.Backup -> "json"
            Bucket.Log -> "txt"
            else -> spec.extension.ifBlank { defaultExtension(bucket) }
        }
        sb.append('.').append(ext)
        return sb.toString()
    }

    private fun blockToken(block: FilenameBlock, sep: String): String = when (block) {
        FilenameBlock.TITLE -> "{title}"
        FilenameBlock.ID -> "{id}"
        FilenameBlock.ID_PREFIXED -> "ID{id}"
        FilenameBlock.AUTHOR -> "{author}"
        FilenameBlock.AUTHOR_ID -> "{author_id}"
        FilenameBlock.PAGE_MULTI_ONLY -> "[?p>1:${sep}p{page}]"
        FilenameBlock.PAGE_ALWAYS -> "p{page}"
        FilenameBlock.PAGES -> "{pages}p"
        FilenameBlock.DIMENSIONS -> "{w}x{h}"
        FilenameBlock.CREATED_DATE -> "{created:yyyyMMdd}"
        FilenameBlock.CREATED_DATETIME -> "{created:yyyyMMdd_HHmmss}"
        FilenameBlock.SERIES -> "{series}"
        FilenameBlock.SERIES_ORDER -> "{series_order}"
        FilenameBlock.CHAPTERS -> "1~{chapters}"
    }

    /**
     * 尝试把现有模板字符串无损还原为 [VisualTemplateSpec]。
     * 完整支持 11 套官方预设（除含定制字面量的合集/详细模板外）以及本构造器产出的所有组合；
     * 若含自定义手写字面量或非常规语法，返回 null，由 UI 自动切至「高级模板」模式，不覆盖原模板。
     */
    fun tryParse(source: String, bucket: Bucket): VisualTemplateSpec? {
        if (source.isBlank()) return null

        // 1. 剥离后缀扩展名
        val lastDot = source.lastIndexOf('.')
        if (lastDot <= 0 || lastDot >= source.length - 1) return null
        val ext = source.substring(lastDot + 1)
        if (ext.contains('/') || ext.contains(']')) return null
        val withoutExt = source.substring(0, lastDot)

        // 2. 拆分目录层与文件名（注意 [?...] 内部可能包含 /，需跳过方括号深度）
        val splitIdx = findLastTopLevelSlash(withoutExt)
        val rawDir = if (splitIdx >= 0) withoutExt.substring(0, splitIdx + 1) else ""
        val rawFile = if (splitIdx >= 0) withoutExt.substring(splitIdx + 1) else withoutExt

        // 3. 解析目录部分（支持末尾紧贴文件名的条件目录块，如 [?R18:R18/][?p>1:{title} {id}/]）
        var dirPart = rawDir
        var filePart = rawFile

        // 有些模板写成 `Shaft/[?R18:R18/]{title}`，最后一个顶层斜杠在 `Shaft/` 处，
        // 后面的条件目录块落在了 filePart 开头，把它们剥回到 dirTokens 里。
        val dirTailConditions = mutableListOf<String>()
        while (filePart.startsWith("[?")) {
            val close = findMatchingBracket(filePart, 0)
            if (close < 0) return null
            val block = filePart.substring(0, close + 1)
            val colon = block.indexOf(':')
            if (colon < 0) return null
            val inner = block.substring(colon + 1, block.length - 1)
            if (inner.contains('/')) {
                dirTailConditions += block
                filePart = filePart.substring(close + 1)
            } else {
                break
            }
        }

        // 解析 dirPart + dirTailConditions
        var r18 = R18FolderMode.NONE
        var ai = AiFolderMode.NONE
        var author = AuthorFolderMode.NONE
        var date = DateFolderMode.NONE
        var seriesFolder = false
        var multiPageFolder = false
        var seriesOrderFromDir = false

        val dirSegments = splitTopLevelSegments(dirPart) + dirTailConditions
        val rootSegments = mutableListOf<String>()
        var seenDynamicDir = false

        var i = 0
        while (i < dirSegments.size) {
            val seg = dirSegments[i]
            when {
                seg == "[?R18:R18/]" -> {
                    r18 = R18FolderMode.R18_ONLY
                    seenDynamicDir = true
                }
                seg == "[?R18:R18][?!R18:SFW]" -> {
                    r18 = R18FolderMode.R18_AND_SFW
                    seenDynamicDir = true
                }
                seg == "[?AI:AI/]" && dirSegments.getOrNull(i + 1) == "[?!AI:Human/]" -> {
                    ai = AiFolderMode.AI_AND_HUMAN
                    seenDynamicDir = true
                    i++
                }
                seg == "[?AI:AI/]" -> {
                    ai = AiFolderMode.AI_ONLY
                    seenDynamicDir = true
                }
                seg == "{author} ({author_id})" -> {
                    author = AuthorFolderMode.WITH_ID
                    seenDynamicDir = true
                }
                seg == "{author}" -> {
                    author = AuthorFolderMode.NAME_ONLY
                    seenDynamicDir = true
                }
                seg == "{created:yyyy}" && dirSegments.getOrNull(i + 1) == "{created:yyyy-MM}" -> {
                    date = DateFolderMode.YEAR_AND_MONTH
                    seenDynamicDir = true
                    i++
                }
                seg == "{created:yyyy-MM}" -> {
                    date = DateFolderMode.YEAR_MONTH
                    seenDynamicDir = true
                }
                seg == "[?series:{series}/]" || (seg == "{series}" && bucket == Bucket.NovelSeries) -> {
                    seriesFolder = true
                    seenDynamicDir = true
                }
                seg.startsWith("[?series:{series}/{series_order}") && seg.endsWith("]") -> {
                    seriesFolder = true
                    seriesOrderFromDir = true
                    seenDynamicDir = true
                }
                seg == "[?p>1:{title} {id}/]" && bucket == Bucket.Illust -> {
                    multiPageFolder = true
                    seenDynamicDir = true
                }
                !seenDynamicDir && isPlainLiteralFolder(seg) -> {
                    rootSegments += seg
                }
                else -> return null
            }
            i++
        }

        // 4. 解析文件名部分
        val parsedFilename = parseFilenameBlocks(filePart) ?: return null
        val blocks = if (seriesOrderFromDir) {
            listOf(FilenameBlock.SERIES_ORDER) + parsedFilename.first
        } else {
            parsedFilename.first
        }

        val candidate = VisualTemplateSpec(
            rootFolder = rootSegments.joinToString("/"),
            r18Folder = r18,
            aiFolder = ai,
            authorFolder = author,
            dateFolder = date,
            seriesFolder = seriesFolder,
            multiPageFolder = multiPageFolder,
            filenameBlocks = blocks,
            separator = parsedFilename.second,
            extension = ext,
        )
        // 严格往返校验：只有重生成与原文完全一致才认领为无损积木，杜绝任何信息丢失！
        return if (build(candidate, bucket) == source) candidate else null
    }

    private fun parseFilenameBlocks(filePart: String): Pair<List<FilenameBlock>, NameSeparator>? {
        if (filePart.isEmpty()) return null
        // 依次尝试三种分隔符（优先推断出现过的分隔符）
        for (sep in NameSeparator.entries) {
            val blocks = parseFilenameWithSeparator(filePart, sep)
            if (blocks != null) return blocks to sep
        }
        return null
    }

    private fun parseFilenameWithSeparator(filePart: String, sep: NameSeparator): List<FilenameBlock>? {
        val result = mutableListOf<FilenameBlock>()
        var remaining = filePart
        val sepStr = sep.token

        // 1. 首位多图页码块（后置分隔符包在条件内，如 `[?p>1:p{page}_]{title}_{id}`）
        val leadingMultiWithSep = "[?p>1:p{page}$sepStr]"
        if (remaining.startsWith(leadingMultiWithSep)) {
            result += FilenameBlock.PAGE_MULTI_ONLY
            remaining = remaining.removePrefix(leadingMultiWithSep)
        } else if (remaining == "[?p>1:p{page}]") {
            return listOf(FilenameBlock.PAGE_MULTI_ONLY)
        }

        // 2. 拆解剩余部分：既支持常规分隔符，也支持紧贴在前一字段后的 `[?p>1:${sep}p{page}]`（位于中间或末尾）
        val inlineMulti = "[?p>1:${sepStr}p{page}]"
        if (remaining.isNotEmpty()) {
            val rawParts = splitFilenameParts(remaining, sepStr, inlineMulti) ?: return null
            for (part in rawParts) {
                val block = matchFilenameBlock(part, sepStr) ?: return null
                result += block
            }
        }
        return result.takeIf { it.isNotEmpty() }
    }

    /**
     * 按分隔符切分文件名，保护 `{...}` / `[?...]` 内部分隔符，并把粘在前段末尾的
     * `[?p>1:${sep}p{page}]` 拆成独立段，保证多图页码积木处于任意位置均可无损往返。
     */
    private fun splitFilenameParts(input: String, sep: String, inlineMulti: String): List<String>? {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var braceDepth = 0
        var bracketDepth = 0
        var idx = 0
        while (idx < input.length) {
            val c = input[idx]
            when {
                braceDepth == 0 && bracketDepth == 0 && input.startsWith(inlineMulti, idx) -> {
                    if (cur.isNotEmpty()) {
                        parts += cur.toString()
                        cur.clear()
                    }
                    parts += inlineMulti
                    idx += inlineMulti.length
                }
                c == '{' -> {
                    braceDepth++
                    cur.append(c)
                    idx++
                }
                c == '}' -> {
                    braceDepth = (braceDepth - 1).coerceAtLeast(0)
                    cur.append(c)
                    idx++
                }
                c == '[' -> {
                    bracketDepth++
                    cur.append(c)
                    idx++
                }
                c == ']' -> {
                    bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
                    cur.append(c)
                    idx++
                }
                braceDepth == 0 && bracketDepth == 0 && input.startsWith(sep, idx) -> {
                    if (cur.isNotEmpty()) {
                        parts += cur.toString()
                        cur.clear()
                    } else if (parts.lastOrNull() != inlineMulti) {
                        return null
                    }
                    idx += sep.length
                }
                else -> {
                    cur.append(c)
                    idx++
                }
            }
        }
        if (cur.isNotEmpty()) {
            parts += cur.toString()
        } else if (parts.isEmpty() || input.endsWith(sep)) {
            return null
        }
        return parts
    }

    private fun matchFilenameBlock(part: String, sepStr: String): FilenameBlock? = when (part) {
        "{title}" -> FilenameBlock.TITLE
        "{id}" -> FilenameBlock.ID
        "ID{id}" -> FilenameBlock.ID_PREFIXED
        "{author}" -> FilenameBlock.AUTHOR
        "{author_id}" -> FilenameBlock.AUTHOR_ID
        "[?p>1:${sepStr}p{page}]", "[?p>1:p{page}]" -> FilenameBlock.PAGE_MULTI_ONLY
        "p{page}" -> FilenameBlock.PAGE_ALWAYS
        "{pages}p" -> FilenameBlock.PAGES
        "{w}x{h}" -> FilenameBlock.DIMENSIONS
        "{created:yyyyMMdd}" -> FilenameBlock.CREATED_DATE
        "{created:yyyyMMdd_HHmmss}" -> FilenameBlock.CREATED_DATETIME
        "{series}" -> FilenameBlock.SERIES
        "{series_order}" -> FilenameBlock.SERIES_ORDER
        "1~{chapters}" -> FilenameBlock.CHAPTERS
        else -> null
    }

    private fun findLastTopLevelSlash(s: String): Int {
        var bracketDepth = 0
        var braceDepth = 0
        var last = -1
        for (i in s.indices) {
            when (s[i]) {
                '[' -> bracketDepth++
                ']' -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
                '{' -> braceDepth++
                '}' -> braceDepth = (braceDepth - 1).coerceAtLeast(0)
                '/' -> if (bracketDepth == 0 && braceDepth == 0) last = i
            }
        }
        return last
    }

    private fun findMatchingBracket(s: String, start: Int): Int {
        var depth = 0
        for (i in start until s.length) {
            if (s[i] == '[') {
                depth++
            } else if (s[i] == ']') {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }

    /**
     * 拆分目录段：先按顶层 `/` 拆，再把每段开头粘连的条件目录块（如
     * `[?R18:R18/][?AI:AI/]{author} ({author_id})`）逐一拆成独立段。
     */
    private fun splitTopLevelSegments(dirPart: String): List<String> {
        if (dirPart.isEmpty()) return emptyList()
        val rawSegments = mutableListOf<String>()
        val cur = StringBuilder()
        var bracketDepth = 0
        var braceDepth = 0
        for (c in dirPart) {
            when {
                c == '[' -> {
                    bracketDepth++
                    cur.append(c)
                }
                c == ']' -> {
                    bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
                    cur.append(c)
                }
                c == '{' -> {
                    braceDepth++
                    cur.append(c)
                }
                c == '}' -> {
                    braceDepth = (braceDepth - 1).coerceAtLeast(0)
                    cur.append(c)
                }
                c == '/' && bracketDepth == 0 && braceDepth == 0 -> {
                    if (cur.isNotEmpty()) {
                        rawSegments += cur.toString()
                        cur.clear()
                    }
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) rawSegments += cur.toString()

        val result = mutableListOf<String>()
        for (seg in rawSegments) {
            var rest = seg
            while (rest.startsWith("[?")) {
                val close = findMatchingBracket(rest, 0)
                if (close < 0) break
                val block = rest.substring(0, close + 1)
                val colon = block.indexOf(':')
                if (colon < 0) break
                val inner = block.substring(colon + 1, block.length - 1)
                if (inner.contains('/')) {
                    result += block
                    rest = rest.substring(close + 1)
                } else {
                    break
                }
            }
            if (rest.isNotEmpty()) result += rest
        }
        return result
    }

    private fun isPlainLiteralFolder(seg: String): Boolean =
        seg.isNotEmpty() && !seg.contains('{') && !seg.contains('}') && !seg.contains('[') && !seg.contains(']')
}

// ─────────────────────────── 模板语法词法高亮 ───────────────────────────

internal object TemplateSyntaxHighlighter {

    enum class TokenKind {
        VARIABLE,
        CONDITION,
        SLASH,
    }

    data class TokenSpan(val start: Int, val end: Int, val kind: TokenKind)

    fun tokenize(source: String): List<TokenSpan> {
        val spans = mutableListOf<TokenSpan>()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                c == '\\' && i + 1 < source.length -> i += 2
                c == '{' -> {
                    val end = source.indexOf('}', i + 1)
                    if (end > i) {
                        spans += TokenSpan(i, end + 1, TokenKind.VARIABLE)
                        i = end + 1
                    } else {
                        i++
                    }
                }
                c == '[' && i + 1 < source.length && source[i + 1] == '?' -> {
                    val colon = source.indexOf(':', i + 2)
                    if (colon > i) {
                        spans += TokenSpan(i, colon + 1, TokenKind.CONDITION)
                        i = colon + 1
                    } else {
                        i++
                    }
                }
                c == ']' -> {
                    spans += TokenSpan(i, i + 1, TokenKind.CONDITION)
                    i++
                }
                c == '/' -> {
                    spans += TokenSpan(i, i + 1, TokenKind.SLASH)
                    i++
                }
                else -> i++
            }
        }
        return spans
    }
}

// ─────────────────────────── 校验信息人话本地化 ───────────────────────────

internal object DownloadPathValidationLocalization {

    @StringRes
    fun localizedMessageResOrNull(issue: TemplateValidator.Issue): Int? {
        val msg = issue.message
        return when {
            msg == "Template is empty" -> R.string.dp_val_empty
            msg.contains("must end with a filename") -> R.string.dp_val_ends_with_slash
            msg.contains("Backup template must not contain {ext}") -> R.string.dp_val_backup_no_ext
            msg.contains("Backup template must end with .json") -> R.string.dp_val_backup_json
            msg.contains("Log template must not contain {ext}") -> R.string.dp_val_log_no_ext
            msg.contains("Log template must end with .txt") -> R.string.dp_val_log_txt
            msg.contains("no {ext} variable and no literal file extension") -> R.string.dp_val_warn_no_ext
            msg.contains("Illust template without {id}") -> R.string.dp_val_warn_no_id
            msg.contains("Invalid width in") -> R.string.dp_val_invalid_page_mask
            else -> null
        }
    }
}
