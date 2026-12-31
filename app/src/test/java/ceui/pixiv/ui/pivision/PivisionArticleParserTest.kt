package ceui.pixiv.ui.pivision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PivisionArticleParserTest {

    @Test
    fun `url detection and normalization handles article, tag, and tracking params`() {
        assertTrue(PivisionArticleParser.isPixivisionArticleUrl("https://www.pixivision.net/zh/a/12212"))
        assertTrue(PivisionArticleParser.isPixivisionArticleUrl("https://pixivision.net/zh-tw/a/10000/?utm_source=app"))
        assertTrue(PivisionArticleParser.isPixivisionArticleUrl("https://www.pixivision.net/a/12345"))
        assertFalse(PivisionArticleParser.isPixivisionArticleUrl("https://www.pixivision.net/zh/t/1032"))
        assertFalse(PivisionArticleParser.isPixivisionArticleUrl("https://www.pixivision.net/zh/stories/10000"))
        assertFalse(PivisionArticleParser.isPixivisionArticleUrl("https://www.pixiv.net/artworks/148180401"))
        assertFalse(PivisionArticleParser.isPixivisionArticleUrl(null))

        assertEquals("12212", PivisionArticleParser.extractArticleId("https://www.pixivision.net/zh/a/12212?utm_medium=1"))
        assertNull(PivisionArticleParser.extractArticleId("https://www.pixivision.net/zh/c/illustration"))

        assertEquals(
            "https://www.pixivision.net/zh/a/12212",
            PivisionArticleParser.normalizeArticleUrl("http://pixivision.net/zh/a/12212?utm_source=pixiv&utm_campaign=x"),
        )
        assertEquals(
            "https://www.pixivision.net/zh/a/11563",
            PivisionArticleParser.normalizeArticleUrl("/zh/a/11563"),
        )
    }

    @Test
    fun `parse extracts spotlight artworks, artists, tags, and related sections cleanly`() {
        val html = """
            <!doctype html>
            <html>
            <head>
              <link rel="canonical" href="https://www.pixivision.net/zh/a/12212">
            </head>
            <body>
              <article class="_article-main">
                <header class="amsp__header">
                  <div class="_article-illust-eyecatch">
                    <img class="aie__image" src="https://embed.pixiv.net/pixivision/zh/a/12212/ogimage.jpg">
                  </div>
                  <div class="amsp__sub-info">
                    <span class="_category-label invert spotlight"><a href="/zh/c/illustration">插画</a></span>
                    <time class="_date" datetime="2026-12-31">2026.12.31</time>
                  </div>
                  <h1 class="amsp__title">盛装打扮，华丽登场 - 派对礼服插画特辑 -</h1>
                  <ul class="amsp__header-tags _tag-list">
                    <li><a href="/zh/t/1032" data-gtm-tag="礼服裙">礼服裙</a></li>
                  </ul>
                </header>
                <div class="amsp__description-text">
                  <p>华丽的派对场合，当然少不了漂亮的派对礼服。</p>
                  <p></p>
                </div>
                <div class="_feature-article-body">
                  <div class="_feature-article-body__pixiv_illust">
                    <div class="_article-illust-work">
                      <div class="aiwsp__info">
                        <a href="https://www.pixiv.net/users/42956154?utm_source=pixivision">
                          <img src="https://i.pximg.net/user-profile/img/avatar1.jpg" class="aiwsp__uesr-icon-image">
                        </a>
                        <div class="aiwsp__title-container">
                          <h2 class="aiwsp__title">
                            <a href="https://www.pixiv.net/artworks/148180401?utm_source=pixivision">イブ・クリス</a>
                          </h2>
                          <p class="aiwsp__user-name">by&thinsp;<a href="https://www.pixiv.net/users/42956154">piyopoyo</a></p>
                        </div>
                      </div>
                      <div class="aiwsp__main">
                        <a href="https://www.pixiv.net/artworks/148180401">
                          <img src="https://i.pximg.net/c/768x1200_80/img-master/img/148180401_p0_master1200.jpg" class="aiwsp__illust aiwsp__illust--vertical-long">
                        </a>
                      </div>
                      <p class="aiwsp__description">丝绸质感与灯光反射极为精致。</p>
                    </div>
                  </div>
                  <div class="_feature-article-body__pixiv_illust">
                    <div class="_article-illust-work">
                      <div class="aiwsp__info">
                        <a href="https://www.pixiv.net/users/42956154">
                          <img src="https://i.pximg.net/user-profile/img/avatar1.jpg" class="aiwsp__uesr-icon-image">
                        </a>
                        <div class="aiwsp__title-container">
                          <h2 class="aiwsp__title"><a href="https://www.pixiv.net/artworks/142935475">夜宴</a></h2>
                          <p class="aiwsp__user-name">by <a href="https://www.pixiv.net/users/42956154">piyopoyo</a></p>
                        </div>
                      </div>
                      <div class="aiwsp__main">
                        <a href="https://www.pixiv.net/artworks/142935475">
                          <img src="https://i.pximg.net/c/768x1200_80/img-master/img/142935475_p0_master1200.jpg" class="aiwsp__illust">
                        </a>
                      </div>
                    </div>
                  </div>
                </div>
                <div class="amsp__tags">
                  <ul class="_tag-list">
                    <li><a href="/zh/t/1032" data-gtm-tag="礼服裙">礼服裙</a></li>
                    <li><a href="/zh/t/1108" data-gtm-tag="晚礼服">晚礼服</a></li>
                  </ul>
                </div>
                <div class="amsp__related-articles">
                  <div class="amsp__related-articles__heading">晚礼服相关最新文章</div>
                  <ul class="_article-related-card-test-list">
                    <li>
                      <article class="_article-related-card-test">
                        <a href="/zh/a/12212"><img class="thm__image" src="https://i.pximg.net/self.jpg"></a>
                        <p class="arrctsp__title"><a href="/zh/a/12212">重复自身应被去重</a></p>
                      </article>
                    </li>
                    <li>
                      <article class="_article-related-card-test">
                        <a href="/zh/a/11365"><img class="thm__image" src="https://i.pximg.net/rel1.jpg"></a>
                        <p class="arrctsp__title"><a href="/zh/a/11365">蓝VS红长裙插画特辑</a></p>
                      </article>
                    </li>
                  </ul>
                </div>
              </article>
            </body>
            </html>
        """.trimIndent()

        val detail = PivisionArticleParser.parse(html, "https://www.pixivision.net/zh/a/12212")

        assertEquals("12212", detail.articleId)
        assertEquals("盛装打扮，华丽登场 - 派对礼服插画特辑 -", detail.title)
        assertEquals("插画", detail.categoryLabel)
        assertEquals("illustration", detail.categorySlug)
        assertEquals("2026-12-31", detail.publishDate)
        assertEquals("https://embed.pixiv.net/pixivision/zh/a/12212/ogimage.jpg", detail.eyecatchImageUrl)
        assertEquals("华丽的派对场合，当然少不了漂亮的派对礼服。", detail.descriptionPlain)

        assertEquals(2, detail.artworkBlocks.size)
        assertEquals(1, detail.distinctArtistCount)
        val first = detail.artworkBlocks[0]
        assertEquals(1, first.ordinalIndex)
        assertEquals(148180401L, first.illustId)
        assertEquals(42956154L, first.artistId)
        assertEquals("イブ・クリス", first.title)
        assertEquals("piyopoyo", first.artistName)
        assertTrue(first.isVerticalLong)
        assertTrue(first.commentaryHtml.orEmpty().contains("丝绸质感"))

        assertEquals(listOf("礼服裙", "晚礼服"), detail.tags.map { it.name })
        assertEquals(1, detail.relatedSections.size)
        assertEquals("晚礼服相关最新文章", detail.relatedSections[0].title)
        assertEquals(1, detail.relatedSections[0].articles.size)
        assertEquals("11365", detail.relatedSections[0].articles[0].articleId)
        assertEquals("https://www.pixivision.net/zh/a/11365", detail.relatedSections[0].articles[0].url)
        assertTrue(detail.hasRenderableBody)
        assertFalse(detail.hasUnsupportedInteractiveContent)
    }

    @Test
    fun `parse handles editorial headings, judge answers, images, embedded cards, novels, and widgets`() {
        val html = """
            <html>
            <body>
              <header class="amsp__header">
                <span class="_category-label"><a href="/zh/c/manga">漫画</a></span>
                <h1 class="amsp__title">精选专题与评审寄语</h1>
              </header>
              <div class="_feature-article-body">
                <div class="_feature-article-body__heading"><h3>评审介绍</h3></div>
                <div class="_feature-article-body__subheading"><h4>VOFAN 奖</h4></div>
                <div class="_feature-article-body__paragraph">
                  <div class="fabsp__paragraph _medium-editor-text"><p>本次评审集结五位创作者。</p></div>
                </div>
                <div class="_feature-article-body__image">
                  <img src="https://i.pximg.net/imgaz/upload/20240701/805974873.jpg" alt="评审合影">
                </div>
                <div class="_feature-article-body__answer">
                  <div class="answer">
                    <div class="answer-icon">
                      <div class="icon" style="background-image: url(https://i.pximg.net/imgaz/upload/20240701/413463075.jpg);"></div>
                    </div>
                    <div class="answer-text">配色带有怀旧底片氛围。</div>
                  </div>
                </div>
                <div class="_feature-article-body__article_card">
                  <article class="_article-card">
                    <a href="/zh/a/11563" class="arcsp__thumbnail-link-area">
                      <img class="thm__image" src="https://i.pximg.net/imgaz/upload/thumb.jpg">
                    </a>
                    <span class="_category-label">漫画</span>
                    <div class="arcsp__title">精选汉化漫画⑩</div>
                  </article>
                </div>
                <div class="_feature-article-body__pixiv_novel">
                  <a href="https://www.pixiv.net/novel/show.php?id=22991100">阅读原作小说</a>
                </div>
                <div class="_feature-article-body__movie">
                  <a href="https://www.youtube.com/watch?v=demo">观看宣传片</a>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()

        val detail = PivisionArticleParser.parse(html, "https://www.pixivision.net/zh/a/10000")
        assertEquals("manga", detail.categorySlug)
        assertTrue(detail.hasUnsupportedInteractiveContent)
        assertEquals(8, detail.blocks.size)

        assertEquals(PivisionBlock.Heading("评审介绍", 1), detail.blocks[0])
        assertEquals(PivisionBlock.Heading("VOFAN 奖", 2), detail.blocks[1])
        assertTrue(detail.blocks[2] is PivisionBlock.Paragraph)
        val img = detail.blocks[3] as PivisionBlock.EditorialImage
        assertEquals("https://i.pximg.net/imgaz/upload/20240701/805974873.jpg", img.imageUrl)
        assertEquals("评审合影", img.caption)

        val quote = detail.blocks[4] as PivisionBlock.Quote
        assertEquals("https://i.pximg.net/imgaz/upload/20240701/413463075.jpg", quote.avatarUrl)
        assertEquals("配色带有怀旧底片氛围。", quote.plainText)

        val embedded = detail.blocks[5] as PivisionBlock.EmbeddedArticle
        assertEquals("11563", embedded.articleId)
        assertEquals("https://www.pixivision.net/zh/a/11563", embedded.url)
        assertEquals("精选汉化漫画⑩", embedded.title)

        val novelLink = detail.blocks[6] as PivisionBlock.ActionLink
        assertEquals(22991100L, novelLink.novelId)
    }

    @Test
    fun `empty html marks article as non-renderable for graceful fallback`() {
        val detail = PivisionArticleParser.parse("<html><body></body></html>", "https://www.pixivision.net/zh/a/99999")
        assertFalse(detail.hasRenderableBody)
    }
}
