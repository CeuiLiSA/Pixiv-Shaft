package ceui.pixiv.ui.pivision

import java.net.URI
import java.util.Locale
import kotlin.math.ceil
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * 纯 Kotlin 的 Pixivision 特辑 HTML 解析器（零 Android 依赖，可在 JVM 单测全量覆盖）。
 *
 * 覆盖 Pixivision 移动端 SSR 页面的全部核心结构：
 * - 页头元数据：`amsp__title`、`_category-label`、`time._date`、`_article-illust-eyecatch`、`amsp__description-text`
 * - 正文块：`_feature-article-body__pixiv_illust` / `heading` / `subheading` / `paragraph` /
 *   `image` / `article_thumbnail` / `quote` / `question` / `answer` / `article_card` /
 *   `button` / `link` / `booth_link` / `pixiv_novel` / `annotation` / `credit` / `caption` / `profile`
 * - 标签与关联推荐：`amsp__tags`、`amsp__header-tags`、`amsp__related-articles`
 */
object PivisionArticleParser {

    const val PIXIVISION_ORIGIN = "https://www.pixivision.net"

    private val ARTICLE_PATH_REGEX = Regex("^/(?:[a-z]{2}(?:-[a-z]{2})?/)?a/(\\d+)(?:/|$)", RegexOption.IGNORE_CASE)
    private val ARTWORK_ID_REGEX = Regex("/artworks/(\\d+)")
    private val LEGACY_ILLUST_ID_REGEX = Regex("[?&]illust_id=(\\d+)")
    private val USER_ID_REGEX = Regex("/users/(\\d+)")
    private val LEGACY_USER_ID_REGEX = Regex("[?&]id=(\\d+)")
    private val NOVEL_ID_REGEX = Regex("/novel/show\\.php\\?[^#]*id=(\\d+)")
    private val CATEGORY_SLUG_REGEX = Regex("/c/([a-z0-9_-]+)", RegexOption.IGNORE_CASE)
    private val CSS_BG_URL_REGEX = Regex("url\\(\\s*['\"]?([^)'\"]+)['\"]?\\s*\\)", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val UNSUPPORTED_WIDGET_CLASSES = setOf(
        "_feature-article-body__movie",
        "_feature-article-body__widget",
        "_feature-article-body__pager",
    )

    fun isPixivisionArticleUrl(rawUrl: String?): Boolean {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return false
        return runCatching {
            val uri = URI(url)
            val host = uri.host?.lowercase(Locale.US) ?: return false
            if (host != "www.pixivision.net" && host != "pixivision.net") return false
            ARTICLE_PATH_REGEX.containsMatchIn(uri.path.orEmpty())
        }.getOrDefault(false)
    }

    fun extractArticleId(rawUrl: String?): String? {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return null
        return runCatching {
            val uri = URI(url)
            ARTICLE_PATH_REGEX.find(uri.path.orEmpty())?.groupValues?.getOrNull(1)
        }.getOrNull()
    }

    fun normalizeArticleUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return trimmed
        val absolute = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$PIXIVISION_ORIGIN$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            else -> trimmed
        }
        return runCatching {
            val uri = URI(absolute)
            val host = uri.host?.lowercase(Locale.US) ?: return absolute
            val normalizedHost = if (host == "pixivision.net") "www.pixivision.net" else host
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val query = uri.rawQuery
                ?.split("&")
                ?.filter { param ->
                    val key = param.substringBefore('=').lowercase(Locale.US)
                    key.isNotEmpty() && !key.startsWith("utm_") && key != "ref"
                }
                ?.joinToString("&")
                ?.takeIf { it.isNotEmpty() }
            buildString {
                append("https://")
                append(normalizedHost)
                append(path)
                if (query != null) {
                    append('?')
                    append(query)
                }
            }
        }.getOrDefault(absolute)
    }

    fun parse(html: String, requestUrl: String): PivisionArticleDetail {
        val normalizedRequestUrl = normalizeArticleUrl(requestUrl)
        val doc = Jsoup.parse(html, normalizedRequestUrl)

        val canonicalRaw = doc.selectFirst("link[rel=canonical]")?.absUrl("href")?.takeIf { it.isNotBlank() }
            ?: normalizedRequestUrl
        val canonicalUrl = normalizeArticleUrl(canonicalRaw)
        val articleId = extractArticleId(canonicalUrl) ?: extractArticleId(normalizedRequestUrl)

        val header = doc.selectFirst("header.amsp__header") ?: doc.selectFirst(".amsp__header")
        val title = cleanText(
            header?.selectFirst("h1.amsp__title")?.text()
                ?: doc.selectFirst("h1.amsp__title")?.text()
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?: doc.title(),
        )

        val categoryAnchor = header?.selectFirst("._category-label a")
            ?: doc.selectFirst("._article-main ._category-label a")
        val categoryLabel = cleanText(
            categoryAnchor?.text()
                ?: header?.selectFirst("._category-label")?.text()
                ?: "",
        ).takeIf { it.isNotEmpty() }
        val categorySlug = categoryAnchor?.attr("href")
            ?.let { CATEGORY_SLUG_REGEX.find(it)?.groupValues?.getOrNull(1)?.lowercase(Locale.US) }
            ?: header?.selectFirst("._category-label")?.classNames()?.firstOrNull { cls ->
                cls != "_category-label" && cls != "invert" && cls != "large"
            }?.lowercase(Locale.US)

        val timeEl = header?.selectFirst("time._date") ?: doc.selectFirst("._article-main time._date")
        val publishDate = timeEl?.attr("datetime")?.trim()?.takeIf { it.isNotEmpty() }
            ?: cleanText(timeEl?.text().orEmpty()).takeIf { it.isNotEmpty() }

        val eyecatchImageUrl = resolveImageUrl(
            doc.selectFirst("._article-illust-eyecatch img.aie__image")
                ?: doc.selectFirst("._article-illust-eyecatch img"),
        ) ?: doc.selectFirst("meta[property=og:image]")?.absUrl("content")?.takeIf { it.isNotBlank() }

        val descriptionEl = doc.selectFirst(".amsp__description-text")
        val descriptionHtml = descriptionEl?.let(::cleanInlineHtml)
        val descriptionPlain = descriptionEl?.let { cleanParagraphPlain(it) }

        val bodyContainer = doc.selectFirst("._feature-article-body")
        val blocks = ArrayList<PivisionBlock>()
        var artworkCounter = 0
        var hasUnsupportedInteractive = false

        if (bodyContainer != null) {
            for (child in bodyContainer.children()) {
                val classes = child.classNames()
                if (classes.any { it in UNSUPPORTED_WIDGET_CLASSES }) {
                    hasUnsupportedInteractive = true
                    parseActionLinkBlock(child)?.let(blocks::add)
                    continue
                }
                when {
                    "_feature-article-body__pixiv_illust" in classes -> {
                        val parsed = parseArtworkBlock(child, artworkCounter + 1)
                        if (parsed != null) {
                            artworkCounter++
                            blocks.add(parsed)
                        }
                    }
                    "_feature-article-body__heading" in classes -> {
                        val text = cleanText(child.text())
                        if (text.isNotEmpty()) blocks.add(PivisionBlock.Heading(text, level = 1))
                    }
                    "_feature-article-body__subheading" in classes -> {
                        val text = cleanText(child.text())
                        if (text.isNotEmpty()) blocks.add(PivisionBlock.Heading(text, level = 2))
                    }
                    "_feature-article-body__paragraph" in classes ||
                        "_feature-article-body__annotation" in classes ||
                        "_feature-article-body__credit" in classes ||
                        "_feature-article-body__caption" in classes -> {
                        val textRoot = child.selectFirst("._medium-editor-text")
                            ?: child.selectFirst(".fabsp__paragraph")
                            ?: child
                        val plain = cleanParagraphPlain(textRoot)
                        if (!plain.isNullOrBlank()) {
                            blocks.add(
                                PivisionBlock.Paragraph(
                                    html = cleanInlineHtml(textRoot) ?: plain,
                                    plainText = plain,
                                ),
                            )
                        }
                    }
                    "_feature-article-body__quote" in classes ||
                        "_feature-article-body__question" in classes ||
                        "_feature-article-body__answer" in classes ||
                        "_feature-article-body__profile" in classes -> {
                        parseQuoteBlock(child, isQuestion = "_feature-article-body__question" in classes)
                            ?.let(blocks::add)
                    }
                    "_feature-article-body__image" in classes ||
                        "_feature-article-body__article_thumbnail" in classes -> {
                        parseEditorialImageBlock(child)?.let(blocks::add)
                    }
                    "_feature-article-body__article_card" in classes -> {
                        parseEmbeddedArticleBlock(child)?.let(blocks::add)
                    }
                    "_feature-article-body__button" in classes ||
                        "_feature-article-body__link" in classes ||
                        "_feature-article-body__booth_link" in classes ||
                        "_feature-article-body__pixiv_novel" in classes -> {
                        parseActionLinkBlock(child)?.let(blocks::add)
                    }
                    "_feature-article-body__comic_ad_banner" in classes ||
                        "_feature-article-body__table_of_contents" in classes -> {
                        // 广告横幅与网页锚点目录在原生页跳过，保持清爽阅读流
                    }
                    else -> {
                        // 兜底：未知文本/图片块尽量保底渲染，不静默丢内容
                        val imgBlock = parseEditorialImageBlock(child)
                        if (imgBlock != null) {
                            blocks.add(imgBlock)
                        } else {
                            val plain = cleanParagraphPlain(child)
                            if (!plain.isNullOrBlank()) {
                                blocks.add(
                                    PivisionBlock.Paragraph(
                                        html = cleanInlineHtml(child) ?: plain,
                                        plainText = plain,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        val tags = parseTags(doc)
        val relatedSections = parseRelatedSections(doc, articleId)
        val readMinutes = estimateReadMinutes(descriptionPlain, blocks)

        return PivisionArticleDetail(
            articleId = articleId,
            canonicalUrl = canonicalUrl,
            title = title,
            categoryLabel = categoryLabel,
            categorySlug = categorySlug,
            publishDate = publishDate,
            eyecatchImageUrl = eyecatchImageUrl,
            descriptionHtml = descriptionHtml,
            descriptionPlain = descriptionPlain,
            blocks = blocks,
            tags = tags,
            relatedSections = relatedSections,
            estimatedReadMinutes = readMinutes,
            hasUnsupportedInteractiveContent = hasUnsupportedInteractive,
        )
    }

    private fun parseArtworkBlock(container: Element, ordinalIndex: Int): PivisionBlock.Artwork? {
        val mainLink = container.selectFirst(".aiwsp__main a[href]")
            ?: container.selectFirst(".aiwsp__title a[href]")
        val artworkUrl = mainLink?.absUrl("href")?.takeIf { it.isNotBlank() }
            ?: mainLink?.attr("href")?.takeIf { it.isNotBlank() }
            ?: ""
        val illustId = extractIllustId(artworkUrl)

        val imgEl = container.selectFirst("img.aiwsp__illust")
            ?: container.selectFirst(".aiwsp__main img")
        val imageUrl = resolveImageUrl(imgEl) ?: return null
        val isVerticalLong = imgEl?.hasClass("aiwsp__illust--vertical-long") == true

        val title = cleanText(container.selectFirst(".aiwsp__title")?.text().orEmpty())
        val userAnchor = container.selectFirst(".aiwsp__user-name a[href]")
            ?: container.selectFirst(".aiwsp__info > a[href]")
        val userUrl = userAnchor?.absUrl("href").orEmpty()
        val artistId = extractUserId(userUrl)
        val artistName = cleanText(
            userAnchor?.text()
                ?: container.selectFirst(".aiwsp__user-name")?.text()?.removePrefix("by")
                ?: "",
        )
        val avatarUrl = resolveImageUrl(container.selectFirst("img.aiwsp__uesr-icon-image"))
            ?: resolveImageUrl(container.selectFirst(".aiwsp__info img"))

        val descEl = container.selectFirst(".aiwsp__description")
        val commentaryPlain = descEl?.let { cleanParagraphPlain(it) }
        val commentaryHtml = if (!commentaryPlain.isNullOrBlank()) cleanInlineHtml(descEl) else null

        return PivisionBlock.Artwork(
            ordinalIndex = ordinalIndex,
            illustId = illustId,
            title = title,
            artistId = artistId,
            artistName = artistName,
            artistAvatarUrl = avatarUrl,
            imageUrl = imageUrl,
            artworkUrl = artworkUrl.ifBlank {
                if (illustId > 0L) "https://www.pixiv.net/artworks/$illustId" else ""
            },
            isVerticalLong = isVerticalLong,
            commentaryHtml = commentaryHtml,
        )
    }

    private fun parseQuoteBlock(container: Element, isQuestion: Boolean): PivisionBlock.Quote? {
        val textEl = container.selectFirst(".answer-text")
            ?: container.selectFirst(".question-text")
            ?: container.selectFirst("._medium-editor-text")
            ?: container.selectFirst("blockquote")
            ?: container
        val plain = cleanParagraphPlain(textEl) ?: return null
        val html = cleanInlineHtml(textEl) ?: plain

        val avatarEl = container.selectFirst(".answer-icon .icon")
            ?: container.selectFirst(".question-icon .icon")
            ?: container.selectFirst(".icon[style]")
        val avatarUrl = avatarEl?.attr("style")
            ?.let { CSS_BG_URL_REGEX.find(it)?.groupValues?.getOrNull(1)?.trim() }
            ?.let { resolveRelativeUrl(it, container.baseUri()) }
            ?: resolveImageUrl(container.selectFirst("img"))

        val speaker = cleanText(
            container.selectFirst(".answer-name, .question-name, .profile-name, cite")?.text().orEmpty(),
        ).takeIf { it.isNotEmpty() }

        return PivisionBlock.Quote(
            html = html,
            plainText = plain,
            speakerLabel = speaker,
            avatarUrl = avatarUrl,
            isQuestion = isQuestion,
        )
    }

    private fun parseEditorialImageBlock(container: Element): PivisionBlock.EditorialImage? {
        val imgEl = container.selectFirst("img") ?: return null
        val imageUrl = resolveImageUrl(imgEl) ?: return null
        val linkUrl = container.selectFirst("a[href]")?.absUrl("href")?.takeIf { it.isNotBlank() }
        val caption = cleanText(
            container.selectFirst("figcaption, .caption, .fabsp__image-block__caption")?.text()
                ?: imgEl.attr("alt"),
        ).takeIf { it.isNotEmpty() }
        return PivisionBlock.EditorialImage(
            imageUrl = imageUrl,
            caption = caption,
            linkUrl = linkUrl,
        )
    }

    private fun parseEmbeddedArticleBlock(container: Element): PivisionBlock.EmbeddedArticle? {
        val card = container.selectFirst("article._article-card") ?: container
        val link = card.selectFirst("a.arcsp__thumbnail-link-area[href]")
            ?: card.selectFirst(".arcsp__title a[href]")
            ?: card.selectFirst("a[href*=/a/]")
            ?: return null
        val url = normalizeArticleUrl(link.absUrl("href").ifBlank { link.attr("href") })
        val title = cleanText(
            card.selectFirst(".arcsp__title")?.text()
                ?: card.selectFirst("h2, h3")?.text()
                ?: card.selectFirst("img")?.attr("alt")
                ?: link.text(),
        )
        if (title.isEmpty()) return null
        val thumb = resolveImageUrl(card.selectFirst("img.thm__image") ?: card.selectFirst("img"))
        val category = cleanText(card.selectFirst("._category-label")?.text().orEmpty()).takeIf { it.isNotEmpty() }
        return PivisionBlock.EmbeddedArticle(
            articleId = extractArticleId(url),
            title = title,
            url = url,
            thumbnailUrl = thumb,
            categoryLabel = category,
        )
    }

    private fun parseActionLinkBlock(container: Element): PivisionBlock.ActionLink? {
        val anchor = container.selectFirst("a[href]") ?: return null
        val rawHref = anchor.absUrl("href").ifBlank { anchor.attr("href") }.trim()
        if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:", ignoreCase = true)) {
            return null
        }
        val label = cleanText(anchor.text().ifBlank { container.text() })
        if (label.isEmpty()) return null
        val illustId = extractIllustId(rawHref)
        val novelId = extractNovelId(rawHref)
        val subtitle = cleanText(
            container.selectFirst(".sub, .description, p")?.text()
                ?.takeIf { it != label }
                ?: "",
        ).takeIf { it.isNotEmpty() }
        return PivisionBlock.ActionLink(
            label = label,
            url = rawHref,
            subtitle = subtitle,
            novelId = novelId,
            illustId = illustId,
        )
    }

    private fun parseTags(doc: Document): List<PivisionTag> {
        val result = ArrayList<PivisionTag>()
        val seen = HashSet<String>()
        val selectors = listOf(
            ".amsp__tags ._tag-list a",
            ".amsp__header-tags a",
        )
        for (selector in selectors) {
            for (anchor in doc.select(selector)) {
                val name = cleanText(
                    anchor.attr("data-gtm-tag").ifBlank { anchor.text() },
                )
                if (name.isEmpty()) continue
                val key = name.lowercase(Locale.ROOT)
                if (!seen.add(key)) continue
                val href = anchor.absUrl("href").takeIf { it.isNotBlank() }
                result.add(PivisionTag(name = name, url = href))
            }
        }
        return result
    }

    private fun parseRelatedSections(
        doc: Document,
        currentArticleId: String?,
    ): List<PivisionRelatedSection> {
        val sections = ArrayList<PivisionRelatedSection>()
        val seenGlobalIds = HashSet<String>()
        if (!currentArticleId.isNullOrBlank()) {
            seenGlobalIds.add(currentArticleId)
        }

        for (sectionEl in doc.select(".amsp__related-articles")) {
            val heading = cleanText(
                sectionEl.selectFirst(".amsp__related-articles__heading")?.text().orEmpty(),
            )
            val items = ArrayList<PivisionRelatedArticle>()
            for (card in sectionEl.select("article._article-related-card-test, article._article-card")) {
                val link = card.selectFirst("a[href*=/a/]") ?: continue
                val url = normalizeArticleUrl(link.absUrl("href").ifBlank { link.attr("href") })
                val id = extractArticleId(url)
                val dedupKey = id ?: url
                if (!seenGlobalIds.add(dedupKey)) continue
                val title = cleanText(
                    card.selectFirst(".arrctsp__title, .arcsp__title")?.text()
                        ?: card.selectFirst("img")?.attr("alt")
                        ?: link.text(),
                )
                if (title.isEmpty()) continue
                val thumb = resolveImageUrl(card.selectFirst("img.thm__image") ?: card.selectFirst("img"))
                val cat = cleanText(card.selectFirst("._category-label")?.text().orEmpty())
                    .takeIf { it.isNotEmpty() }
                items.add(
                    PivisionRelatedArticle(
                        articleId = id,
                        title = title,
                        url = url,
                        thumbnailUrl = thumb,
                        categoryLabel = cat,
                    ),
                )
            }
            if (items.isNotEmpty()) {
                sections.add(
                    PivisionRelatedSection(
                        title = heading,
                        articles = items,
                    ),
                )
            }
        }
        return sections
    }

    private fun resolveImageUrl(img: Element?): String? {
        if (img == null) return null
        val candidates = listOf(
            img.absUrl("src"),
            img.attr("data-src"),
            img.attr("data-original"),
            img.attr("src"),
        )
        val raw = candidates.firstOrNull { it.isNotBlank() && !it.startsWith("data:") } ?: return null
        return resolveRelativeUrl(raw, img.baseUri())
    }

    private fun resolveRelativeUrl(raw: String, baseUri: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("/") -> "$PIXIVISION_ORIGIN$trimmed"
            baseUri.isNotBlank() -> runCatching { URI(baseUri).resolve(trimmed).toString() }.getOrDefault(trimmed)
            else -> trimmed
        }
    }

    private fun extractIllustId(url: String): Long {
        if (url.isBlank()) return 0L
        val direct = ARTWORK_ID_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (direct != null && direct > 0L) return direct
        return LEGACY_ILLUST_ID_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    private fun extractUserId(url: String): Long {
        if (url.isBlank()) return 0L
        val direct = USER_ID_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (direct != null && direct > 0L) return direct
        return LEGACY_USER_ID_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    private fun extractNovelId(url: String): Long {
        if (url.isBlank()) return 0L
        return NOVEL_ID_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    private fun cleanInlineHtml(root: Element): String? {
        val clone = root.clone()
        clone.select("script, style, iframe, noscript").remove()
        // 清理空段落（Pixivision Medium Editor 末尾常带空 <p></p>）
        clone.select("p, div").forEach { el ->
            if (el.selectFirst("br, img") == null && cleanText(el.text()).isEmpty()) {
                el.remove()
            }
        }
        // 把相对 href 补全成绝对 URL，确保点击跳转正常
        clone.select("a[href]").forEach { a ->
            val abs = a.absUrl("href")
            if (abs.isNotBlank()) {
                a.attr("href", abs)
            }
        }
        val html = clone.html().trim()
        return html.takeIf { it.isNotEmpty() && cleanText(clone.text()).isNotEmpty() }
    }

    private fun cleanParagraphPlain(root: Element): String? {
        val clone = root.clone()
        clone.select("script, style, iframe, noscript").remove()
        clone.select("br").append("\\n")
        clone.select("p, div").forEach { el ->
            if (el.text().isNotBlank()) {
                el.append("\\n")
            }
        }
        val raw = clone.text()
            .replace("\\n", "\n")
            .lines()
            .map { line -> cleanText(line) }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
            .trim()
        return raw.takeIf { it.isNotEmpty() }
    }

    private fun cleanText(raw: String): String =
        raw.replace('\u00A0', ' ')
            .replace('\u2009', ' ')
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    internal fun estimateReadMinutes(
        descriptionPlain: String?,
        blocks: List<PivisionBlock>,
    ): Int {
        var charCount = descriptionPlain?.length ?: 0
        var visualWeightSeconds = 0
        for (block in blocks) {
            when (block) {
                is PivisionBlock.Artwork -> {
                    visualWeightSeconds += 12
                    charCount += block.title.length + (block.commentaryHtml?.length ?: 0) / 2
                }
                is PivisionBlock.Heading -> charCount += block.text.length
                is PivisionBlock.Paragraph -> charCount += block.plainText.length
                is PivisionBlock.Quote -> charCount += block.plainText.length
                is PivisionBlock.EditorialImage -> visualWeightSeconds += 8
                is PivisionBlock.EmbeddedArticle -> visualWeightSeconds += 4
                is PivisionBlock.ActionLink -> charCount += block.label.length
            }
        }
        // 中文/日文正文按 ~420 字/分钟 + 作品欣赏时间折算，至少 1 分钟
        val textSeconds = (charCount / 7.0)
        val totalMinutes = ceil((textSeconds + visualWeightSeconds) / 60.0).toInt()
        return totalMinutes.coerceAtLeast(1)
    }
}
