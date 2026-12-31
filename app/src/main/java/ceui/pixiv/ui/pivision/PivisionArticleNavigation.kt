package ceui.pixiv.ui.pivision

import android.content.Context
import android.content.Intent
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Article
import ceui.pixiv.ui.navigation.TemplateRoute

/**
 * Pixivision 特辑文章的统一跳转入口：
 * - 常规特辑文章 URL（`https://www.pixivision.net/{lang}/a/{id}`）优先打开 V3 原生特辑页
 *   （[TemplateRoute.PIXIVISION_ARTICLE]），秒开封面幕布 + Cronet 加速解析；
 * - 非文章页（如标签列表 `/t/{id}`、AMP 故事 `/stories/{id}`）或用户显式点击「在内置浏览器中打开」时，
 *   走经过噪声拦截加速的 [TemplateRoute.WEB_LINK]。
 */
object PivisionArticleNavigation {

    const val EXTRA_THUMBNAIL = "pivision_thumbnail"
    const val EXTRA_PUBLISH_DATE = "pivision_publish_date"
    const val EXTRA_CATEGORY_LABEL = "pivision_category_label"
    const val EXTRA_CATEGORY_SLUG = "pivision_category_slug"

    @JvmStatic
    fun isArticleUrl(url: String?): Boolean = PivisionArticleParser.isPixivisionArticleUrl(url)

    @JvmStatic
    fun openArticle(context: Context, article: Article) {
        val url = article.article_url?.trim().orEmpty()
        if (url.isEmpty()) return
        openArticle(
            context = context,
            url = url,
            title = article.title,
            thumbnailUrl = article.thumbnail,
            publishDate = article.publish_date,
            categoryLabel = article.subcategory_label,
            categorySlug = article.category,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun openArticle(
        context: Context,
        url: String,
        title: String? = null,
        thumbnailUrl: String? = null,
        publishDate: String? = null,
        categoryLabel: String? = null,
        categorySlug: String? = null,
    ) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        if (!isArticleUrl(trimmed)) {
            openWebFallback(context, trimmed, title)
            return
        }
        val intent = Intent(context, TemplateActivity::class.java).apply {
            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PIXIVISION_ARTICLE.key)
            putExtra(Params.URL, PivisionArticleParser.normalizeArticleUrl(trimmed))
            if (!title.isNullOrBlank()) putExtra(Params.TITLE, title)
            if (!thumbnailUrl.isNullOrBlank()) putExtra(EXTRA_THUMBNAIL, thumbnailUrl)
            if (!publishDate.isNullOrBlank()) putExtra(EXTRA_PUBLISH_DATE, publishDate)
            if (!categoryLabel.isNullOrBlank()) putExtra(EXTRA_CATEGORY_LABEL, categoryLabel)
            if (!categorySlug.isNullOrBlank()) putExtra(EXTRA_CATEGORY_SLUG, categorySlug)
        }
        context.startActivity(intent)
    }

    @JvmStatic
    @JvmOverloads
    fun openWebFallback(
        context: Context,
        url: String,
        title: String? = null,
    ) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        val intent = Intent(context, TemplateActivity::class.java).apply {
            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.WEB_LINK.key)
            putExtra(Params.URL, trimmed)
            putExtra(Params.TITLE, title?.takeIf { it.isNotBlank() } ?: context.getString(R.string.pixiv_special))
            putExtra(Params.PREFER_PRESERVE, true)
        }
        context.startActivity(intent)
    }
}
