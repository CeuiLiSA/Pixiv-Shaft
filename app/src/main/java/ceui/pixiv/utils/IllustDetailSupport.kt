package ceui.pixiv.utils

import androidx.lifecycle.LifecycleOwner
import ceui.lisa.BuildConfig
import androidx.lifecycle.lifecycleScope
import ceui.lisa.interfaces.Callback
import ceui.loxia.ImageUrls
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.api.model.MetaSinglePage
import ceui.pixiv.api.model.SingleIllustResponse
import ceui.pixiv.api.model.WebIllustBody
import ceui.pixiv.api.model.WebIllustPage
import ceui.pixiv.api.model.WebIllustUrls
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.session.SessionManager
import ceui.pixiv.session.WebSessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.URLDecoder

/**
 * issue #569: 详情页渲染 / 下载所需的字段是否齐全。
 *
 * 网页「按 Tag 筛选」等精简来源只给方图缩略图,缺分页图(meta_pages / meta_single_page),
 * 用它直接建多图分页或下原图会崩或残缺,需回 v1/illust/detail 拉完整版。
 * 头像缺失不在此判定内——已由 GlideUtil/IllustDownload 的空值兜底处理,不再单独触发整页重拉。
 */
fun Illust.isFullDetail(): Boolean {
    return if (page_count <= 1) {
        meta_single_page?.original_image_url?.isNotEmpty() == true
    } else {
        (meta_pages?.size ?: 0) >= page_count
    }
}

/**
 * issue #960: pixiv 的列表接口(动态 v2/illust/follow、收藏列表等)会不定期对部分作品返回
 * 空 caption(pixiv 侧行为,上游 pixivpy#363 同现象),而 [isFullDetail] 只看图片字段——
 * 列表 bean 一律判 full,详情页据此跳过回源,简介就时有时无。
 * 非空简介和 Web 已确认的空简介可直接使用；其余空简介在 detail 接口整体覆盖
 * ([ObjectPool.hasFullIllustVersion]) 前需要回 v1/illust/detail 补拉一次。
 */
fun Illust.hasTrustedCaption(): Boolean {
    return !caption.isNullOrEmpty() || isWebCaptionEmpty || ObjectPool.hasFullIllustVersion(id)
}

/**
 * issue #1433: GitHub 版检测到服务端因 restricted_mode 掐掉了简介（visible=true 但 caption 为空）。
 */
fun Illust.isRestrictedCaptionMissing(isLite: Boolean = BuildConfig.IS_LITE): Boolean =
    !isLite &&
        restriction_attributes?.contains("restricted_mode") == true &&
        caption.isNullOrEmpty() &&
        !isWebCaptionEmpty

internal fun Illust.withCachedRestrictedCaption(cached: Illust?): Illust {
    if (cached == null || !isRestrictedCaptionMissing()) return this
    return when {
        !cached.caption.isNullOrEmpty() -> copy(caption = cached.caption)
        cached.isWebCaptionEmpty -> copy(isWebCaptionEmpty = true)
        else -> this
    }
}

sealed class WebCaptionBackfillResult {
    data class Filled(val caption: String) : WebCaptionBackfillResult()
    object Empty : WebCaptionBackfillResult()
    object Unauthenticated : WebCaptionBackfillResult()
    object Failed : WebCaptionBackfillResult()
}

private fun handleUnauthenticatedWebCaption(
    requestUid: Long,
    requestCookie: String,
): WebCaptionBackfillResult {
    if (!isSameCaptionSession(requestUid, requestCookie)) return WebCaptionBackfillResult.Failed
    if (!WebSessionManager.recordFailure(requestUid, requestCookie)) {
        SessionManager.clearWebCookie()
    }
    return WebCaptionBackfillResult.Unauthenticated
}

private fun isSameCaptionSession(uid: Long, cookie: String): Boolean =
    SessionManager.loggedInUid == uid && WebSessionManager.getCookie() == cookie

/** 仅通过 Web 补全受限作品的简介，保留已有作品字段。 */
suspend fun fetchWebCaptionBackfill(illustId: Long): WebCaptionBackfillResult {
    if (BuildConfig.IS_LITE) return WebCaptionBackfillResult.Failed
    val requestUid = SessionManager.loggedInUid
    val requestCookie = WebSessionManager.getCookie()
    if (!SessionManager.isLoggedInWebCookie(requestCookie)) return WebCaptionBackfillResult.Unauthenticated
    val resp = try {
        Client.webApi.getWebIllust(illustId, cookie = requestCookie)
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        if (SessionManager.isUnauthenticatedWebSession(e)) {
            return handleUnauthenticatedWebCaption(requestUid, requestCookie)
        }
        Timber.e(e, "fetchWebCaptionBackfill failed illustId=%d", illustId)
        return WebCaptionBackfillResult.Failed
    }
    if (SessionManager.isUnauthenticatedWebResponse(resp)) {
        return handleUnauthenticatedWebCaption(requestUid, requestCookie)
    }
    if (!isSameCaptionSession(requestUid, requestCookie)) return WebCaptionBackfillResult.Failed
    val description = resp.body?.description
    if (resp.error != false || description == null) {
        Timber.d("fetchWebCaptionBackfill unavailable illust=%d error=%s msg=%s", illustId, resp.error, resp.message)
        return WebCaptionBackfillResult.Failed
    }
    val decoded = decodeWebDescription(description)
    val completed = ObjectPool.completeWebCaption(illustId, decoded) ?: return WebCaptionBackfillResult.Failed
    val caption = completed.caption.orEmpty()
    return if (caption.isEmpty()) WebCaptionBackfillResult.Empty else WebCaptionBackfillResult.Filled(caption)
}

/**
 * 回 v1/illust/detail 拉完整版,整体覆盖(isFullVersion)进 ObjectPool 并返回。
 * app-api 判作品不可见时走网页 ajax 兜底(#592);已删 / 兜底也拿不到 / 网络失败返回
 * null —— 此时不覆盖,保留池里已有数据,由调用方降级处理。
 * `toUpdate` 可选，不传入时仍保持进 ObjectPool。
 *
 * @param onTransportError 传输层异常(断网 / 超时 / HTTP 错误)的旁路出口。返回值仍是 null,
 *   绝大多数调用方只关心「拿没拿到」,照旧无视即可;需要把失败**呈现**给用户的调用方
 *   (详情页首屏)则要靠它区分「网络挂了」和「作品没了」——两者的错误态文案与后续动作
 *   完全不同,而 null 把这个区别抹平了。
 */
suspend fun fetchFullIllustDetail(
    illustId: Long,
    toUpdate: Boolean = true,
    allowArchiveFallback: Boolean = true,
    onTransportError: ((Throwable) -> Unit)? = null,
): Illust? {
    val fresh = try {
        Client.appApi.getIllustByID(illustId).illust?.copy(metadataFetchedAt = System.currentTimeMillis())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Timber.e(e, "fetchFullIllustDetail failed illustId=%d", illustId)
        if (allowArchiveFallback && CorpusArchiveFallback.isEligibleError(e)) {
            val archived = CorpusArchiveFallback.fetchArchivedIllust(illustId, updatePool = toUpdate)
            if (archived != null) return archived
        }
        onTransportError?.invoke(e)
        return null
    }
    val usable = if (fresh != null && fresh.id != 0L && fresh.visible == true) {
        fresh
    } else {
        // #592: app-api 应移动端商店政策把部分作品藏成 visible=false 的空壳(占位图
        // limit_unviewable),网页 ajax 不受此限 —— 兜底拉一份;真删除的作品 web 侧
        // 同样 error,此时再串行尝试 PixShaft 归档兜底(绝不与 Pixiv 并发)。
        fetchIllustViaWebApi(illustId) ?: run {
            if (allowArchiveFallback) {
                return CorpusArchiveFallback.fetchArchivedIllust(illustId, updatePool = toUpdate)
            }
            return null
        }
    }
    CorpusArchiveFallback.clearArchivedIllust(illustId)
    if (!toUpdate) {
        return usable.withCachedRestrictedCaption(ObjectPool.current<Illust>(illustId))
    }
    val merged = ObjectPool.updateIllustDetail(usable)
    merged.user?.let { ObjectPool.update(it) }
    return merged
}

/**
 * issue #592: 网页 ajax /ajax/illust/{id} 拉受限作品并映射成 [Illust]。
 * 多 P 的每页图址优先取 /ajax/illust/{id}/pages;该接口对 R18 需要网页 cookie,
 * 拿不到时按 pixiv 固定命名规则用 p0 原图地址推导 pN(gallery-dl 同方案)。
 * 拿不到 / 网络失败返回 null,不落池;协程取消照常向上抛。
 */
suspend fun fetchIllustViaWebApi(illustId: Long): Illust? {
    return try {
        val resp = Client.webApi.getWebIllust(illustId)
        val body = resp.body
        if (resp.error == true || body == null || body.urls?.original.isNullOrEmpty()) {
            Timber.d(
                "fetchIllustViaWebApi unavailable illust=%d error=%s msg=%s",
                illustId, resp.error, resp.message
            )
            null
        } else {
            val webPages = if (body.pageCount > 1) {
                try {
                    Client.webApi.getIllustPages(illustId).body
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.d(e, "fetchIllustViaWebApi pages failed illust=%d", illustId)
                    null
                }
            } else {
                null
            }
            body.toIllust(illustId, webPages).copy(metadataFetchedAt = System.currentTimeMillis()).also {
                Client.observeWorkHarvest(SingleIllustResponse(it))
            }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Timber.e(e, "fetchIllustViaWebApi failed illustId=%d", illustId)
        null
    }
}

/**
 * V2(Java/Rx 链)侧的桥:后台拉 web 兜底,成功先落池(isFullVersion),主线程回调;
 * 拿不到回调 null。见 PixivOperate.getIllustByID。
 *
 * 必须由调用方传入受管理的 [scope]（推荐优先用 [LifecycleOwner] 重载），
 * 宿主销毁时自动取消在途请求，避免无生命周期绑定的 `MainScope()` 泄漏上下文或向已销毁页面回调。
 */
@JvmOverloads
fun fetchWebIllustFallbackAsync(
    scope: CoroutineScope,
    illustId: Long,
    onResult: Callback<Illust?>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
): Job = scope.launch(mainDispatcher) {
    val bean = withContext(ioDispatcher) { fetchIllustViaWebApi(illustId) }
    ensureActive()
    if (bean != null) {
        ObjectPool.update(bean, isFullVersion = true)
        bean.user?.let { ObjectPool.update(it) }
    }
    onResult.doSomething(bean)
}

/**
 * [fetchWebIllustFallbackAsync] 的 [LifecycleOwner] 重载：绑定宿主 [LifecycleOwner.lifecycleScope]。
 */
fun fetchWebIllustFallbackAsync(
    owner: LifecycleOwner,
    illustId: Long,
    onResult: Callback<Illust?>,
): Job = fetchWebIllustFallbackAsync(
    scope = owner.lifecycleScope,
    illustId = illustId,
    onResult = onResult,
)

// 网页 description 里的外链包着站内跳转 <a href="/jump.php?<urlencoded>">,
// app 的 caption 渲染(fromHtml)会把它当相对路径,解开成真实地址。
private val WEB_JUMP_LINK = Regex("(?<=href=\")/jump\\.php\\?([^\"]+)(?=\")")

private fun decodeWebDescription(raw: String): String =
    raw.replace(WEB_JUMP_LINK) { m ->
        // 单条链接畸形(坏 % 序列)只保留原样,不让 IllegalArgumentException
        // 把整个 web 兜底炸回「无法显示」
        runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8") }
            .getOrDefault(m.value)
    }

/**
 * 网页 ajax 的时间戳是 UTC(+00:00),app-api 全是 JST(+09:00),而 DateParse 的展示
 * 逻辑直接取字符串本地部分 —— 不换算的话发布时间会差 9 小时。统一换算成 +09:00 形式;
 * 解析不动的字符串原样保留(展示层对非 25 位串有 FAKE_DATE 兜底)。
 */
private fun webDateToAppDate(webDate: String): String {
    return runCatching {
        val pattern = "yyyy-MM-dd'T'HH:mm:ssXXX"
        val parsed = java.text.SimpleDateFormat(pattern, java.util.Locale.US).parse(webDate)!!
        java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("GMT+09:00")
        }.format(parsed)
    }.getOrDefault(webDate)
}

private fun WebIllustUrls.toImageUrls(): ImageUrls {
    return ImageUrls(
        square_medium = thumb ?: thumb_mini ?: small,
        medium = small ?: regular,
        large = regular ?: original,
        original = original,
    )
}

private fun WebIllustBody.toIllust(illustId: Long, webPages: List<WebIllustPage>?): Illust {
    val body = this
    val metaSinglePage: MetaSinglePage
    val metaPages: List<MetaPage>
    if (body.pageCount <= 1) {
        metaSinglePage = MetaSinglePage(original_image_url = body.urls?.original)
        metaPages = emptyList()
    } else {
        // 多 P:app-api 的 meta_single_page 本来就是空对象,保持形状一致
        metaSinglePage = MetaSinglePage()
        metaPages = if (webPages != null && webPages.size >= body.pageCount &&
            webPages.all { !it.urls?.original.isNullOrEmpty() }
        ) {
            webPages.map { page -> MetaPage(image_urls = page.urls!!.toImageUrls()) }
        } else {
            (0 until body.pageCount).map { i ->
                MetaPage(
                    image_urls = ImageUrls(
                        square_medium = body.urls?.thumb?.replace("_p0", "_p$i"),
                        medium = body.urls?.small?.replace("_p0", "_p$i"),
                        large = body.urls?.regular?.replace("_p0", "_p$i"),
                        original = body.urls?.original?.replace("_p0", "_p$i"),
                    )
                )
            }
        }
    }
    return Illust(
        id = illustId,
        title = body.illustTitle,
        type = when (body.illustType) {
            2 -> "ugoira"
            1 -> "manga"
            else -> "illust"
        },
        caption = body.description?.let(::decodeWebDescription),
        restrict = body.restrict,
        x_restrict = body.xRestrict,
        sanity_level = body.sl,
        illust_ai_type = body.aiType,
        create_date = body.createDate?.let(::webDateToAppDate),
        page_count = body.pageCount,
        width = body.width,
        height = body.height,
        total_view = body.viewCount,
        total_bookmarks = body.bookmarkCount,
        is_bookmarked = body.bookmarkData != null,
        visible = true,
        tools = emptyList(),
        tags = body.tags?.tags?.mapNotNull { webTag ->
            webTag.tag?.let { tagName ->
                Tag(name = tagName, translated_name = webTag.translation?.values?.firstOrNull())
            }
        },
        user = User(
            id = body.userId?.toLongOrNull() ?: 0L,
            name = body.userName,
            account = body.userAccount,
        ),
        image_urls = body.urls?.toImageUrls(),
        meta_single_page = metaSinglePage,
        meta_pages = metaPages,
        comment_access_control = body.commentOff,
    )
}

/**
 * 网页 ajax `/ajax/illust/{id}/pages` 拉每一 P 的真实原图宽高（`[width, height]`,按页序）。
 * app-api 的 meta_pages 只有 image_urls、不带宽高;详情页多 P 靠它在下载前预置每页展示 ratio,
 * 消除「兜底高→自然高」的首帧跳(见 IllustAdapter.seedPageDimensions)。
 *
 * SFW 作品无 cookie 也能拿;R18 / 受限 / 删除作品或缺 cookie 时接口返回 error/空 → 返回 null,
 * 调用方沿用「图片解码后异步定高」的兜底,**不影响使用**。协程取消照常向上抛,不吞。
 *
 * R-18 作品在无有效网页登录时恒 404,这里据此早退、不发请求(见下方守卫)。
 */
suspend fun fetchIllustPageDimensions(bean: Illust): List<IntArray>? {
    val illustId = bean.id
    // 无有效网页登录(没有 `<uid>_<hash>` 形式的 PHPSESSID)时,R-18 作品的 /pages 恒 404 ——
    // 直接早退,不飞这笔注定失败的请求;调用方同样按 null 降级到「解码后异步定高」。
    // 带上有效 cookie 时不早退(能不能看到由账号自身的 R-18 设置决定,那是服务端的事)。
    if (bean.isR18File() && !SessionManager.hasWebCookie) {
        Timber.d("fetchIllustPageDimensions skip R18 without web cookie illust=%d", illustId)
        return null
    }
    return try {
        val resp = Client.webApi.getIllustPages(illustId)
        val pages = resp.body
        if (resp.error == true || pages.isNullOrEmpty()) {
            Timber.d(
                "fetchIllustPageDimensions unavailable illust=%d error=%s size=%s",
                illustId, resp.error, pages?.size
            )
            null
        } else {
            pages.map { intArrayOf(it.width, it.height) }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Timber.d(e, "fetchIllustPageDimensions failed illust=%d", illustId)
        null
    }
}
