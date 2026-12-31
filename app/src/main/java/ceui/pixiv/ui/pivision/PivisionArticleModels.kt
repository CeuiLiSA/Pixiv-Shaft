package ceui.pixiv.ui.pivision

/**
 * 列表 / 发现页货架点击特辑卡片时已知的轻量预览信息，
 * 让详情页在 HTML 回来前的第 0 毫秒就能铺出封面幕布、标题与分类胶囊。
 */
data class PivisionArticlePreview(
    val articleUrl: String,
    val title: String? = null,
    val thumbnailUrl: String? = null,
    val publishDate: String? = null,
    val categoryLabel: String? = null,
    val categorySlug: String? = null,
)

data class PivisionTag(
    val name: String,
    val url: String? = null,
)

data class PivisionRelatedArticle(
    val articleId: String?,
    val title: String,
    val url: String,
    val thumbnailUrl: String? = null,
    val categoryLabel: String? = null,
)

data class PivisionRelatedSection(
    val title: String,
    val articles: List<PivisionRelatedArticle>,
)

sealed class PivisionBlock {
    data class Artwork(
        val ordinalIndex: Int,
        val illustId: Long,
        val title: String,
        val artistId: Long,
        val artistName: String,
        val artistAvatarUrl: String?,
        val imageUrl: String,
        val artworkUrl: String,
        val isVerticalLong: Boolean = false,
        val commentaryHtml: String? = null,
    ) : PivisionBlock()

    data class Heading(
        val text: String,
        val level: Int,
    ) : PivisionBlock()

    data class Paragraph(
        val html: String,
        val plainText: String,
    ) : PivisionBlock()

    data class Quote(
        val html: String,
        val plainText: String,
        val speakerLabel: String? = null,
        val avatarUrl: String? = null,
        val isQuestion: Boolean = false,
    ) : PivisionBlock()

    data class EditorialImage(
        val imageUrl: String,
        val caption: String? = null,
        val linkUrl: String? = null,
    ) : PivisionBlock()

    data class EmbeddedArticle(
        val articleId: String?,
        val title: String,
        val url: String,
        val thumbnailUrl: String?,
        val categoryLabel: String?,
    ) : PivisionBlock()

    data class ActionLink(
        val label: String,
        val url: String,
        val subtitle: String? = null,
        val novelId: Long = 0L,
        val illustId: Long = 0L,
    ) : PivisionBlock()
}

data class PivisionArticleDetail(
    val articleId: String?,
    val canonicalUrl: String,
    val title: String,
    val categoryLabel: String?,
    val categorySlug: String?,
    val publishDate: String?,
    val eyecatchImageUrl: String?,
    val descriptionHtml: String?,
    val descriptionPlain: String?,
    val blocks: List<PivisionBlock>,
    val tags: List<PivisionTag>,
    val relatedSections: List<PivisionRelatedSection>,
    val estimatedReadMinutes: Int,
    val hasUnsupportedInteractiveContent: Boolean = false,
) {
    val artworkBlocks: List<PivisionBlock.Artwork>
        get() = blocks.filterIsInstance<PivisionBlock.Artwork>()

    val distinctArtistCount: Int
        get() = artworkBlocks
            .mapNotNull { block ->
                when {
                    block.artistId > 0L -> "id:${block.artistId}"
                    block.artistName.isNotBlank() -> "name:${block.artistName}"
                    else -> null
                }
            }
            .distinct()
            .size

    val editorialImageCount: Int
        get() = blocks.count { it is PivisionBlock.EditorialImage }

    val hasRenderableBody: Boolean
        get() = blocks.isNotEmpty() || !descriptionPlain.isNullOrBlank()
}

enum class PivisionBentoMetricKind {
    WORKS,
    ARTISTS,
    IMAGES,
    TAGS,
    READ_MINUTES,
    RELATED,
}

data class PivisionBentoMetric(
    val kind: PivisionBentoMetricKind,
    val count: Int,
)
