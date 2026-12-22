package ceui.pixiv.shaftapi

import ceui.lisa.activities.Shaft
import ceui.lisa.model.ListIllust
import ceui.lisa.model.ListNovel
import ceui.lisa.model.ListNovelMarkers
import ceui.lisa.model.ListSimpleUser
import ceui.lisa.model.ListTrendingtag
import ceui.lisa.model.ListUser
import ceui.lisa.model.RecmdIllust
import ceui.lisa.models.IllustSearchResponse
import ceui.lisa.models.NovelSearchResponse
import ceui.lisa.models.UserDetailResponse
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.CommentResponse
import ceui.pixiv.api.model.HomeIllustResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.IllustResponse
import ceui.pixiv.api.model.IllustSeriesResp
import ceui.pixiv.api.model.NovelRecommendResponse
import ceui.pixiv.api.model.NovelResponse
import ceui.pixiv.api.model.NovelSeriesResp
import ceui.pixiv.api.model.SingleIllustResponse
import ceui.pixiv.api.model.SingleNovelResponse
import ceui.pixiv.api.model.TrendingTagsResponse
import ceui.pixiv.api.model.UserPreviewResponse
import ceui.pixiv.api.model.UserResponse
import ceui.pixiv.services.ServicesProvider
import java.lang.reflect.Type
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Converter
import retrofit2.Retrofit
import timber.log.Timber

/**
 * Stateless dispatcher extracting Pixiv [Illust] (incl. manga/ugoira), [Novel], [User], and
 * [WorkHarvester.UserDetailSnapshot] items from decoded Pixiv App API response models.
 * Shared by both [WorkHarvestConverterFactory] (typed Retrofit endpoints) and
 * [ceui.lisa.http.ResponseBodies.fromJson] (`API.generalGet` pagination & replay).
 *
 * Strictly allow-listed to public Pixiv response types; account/auth models and unrelated JSON
 * models return immediately.
 */
internal object WorkHarvestResponseObserver {

    fun isObservedType(clazz: Class<*>): Boolean =
        ListIllust::class.java.isAssignableFrom(clazz) ||
            ListNovel::class.java.isAssignableFrom(clazz) ||
            ListUser::class.java.isAssignableFrom(clazz) ||
            ListSimpleUser::class.java.isAssignableFrom(clazz) ||
            ListTrendingtag::class.java.isAssignableFrom(clazz) ||
            ListNovelMarkers::class.java.isAssignableFrom(clazz) ||
            IllustResponse::class.java == clazz ||
            HomeIllustResponse::class.java == clazz ||
            IllustSeriesResp::class.java == clazz ||
            NovelResponse::class.java == clazz ||
            NovelRecommendResponse::class.java == clazz ||
            NovelSeriesResp::class.java == clazz ||
            UserPreviewResponse::class.java == clazz ||
            UserResponse::class.java == clazz ||
            UserDetailResponse::class.java == clazz ||
            CommentResponse::class.java == clazz ||
            TrendingTagsResponse::class.java == clazz ||
            SingleIllustResponse::class.java == clazz ||
            SingleNovelResponse::class.java == clazz ||
            IllustSearchResponse::class.java == clazz ||
            NovelSearchResponse::class.java == clazz

    /**
     * Passive hook for call sites outside Retrofit converters (such as `ResponseBodies.fromJson`).
     * Never throws; becomes a no-op in headless unit tests where `Shaft.getContext()` is null.
     */
    fun observeFromApp(decoded: Any) {
        val harvester = runCatching {
            (Shaft.getContext()?.applicationContext as? ServicesProvider)?.workHarvester
        }.getOrNull() ?: return
        runCatching {
            dispatch(
                decoded = decoded,
                onIllusts = harvester::observeIllusts,
                onNovels = harvester::observeNovels,
                onUsers = harvester::observeUsers,
                onUserDetail = harvester::observeUserDetail,
            )
        }.onFailure { Timber.tag(WorkHarvester.TAG).w(it, "response observe dispatch failed") }
    }

    fun dispatch(
        decoded: Any,
        onIllusts: (List<Illust>) -> Unit,
        onNovels: (List<Novel>) -> Unit,
        onUsers: (List<User>) -> Unit = {},
        onUserDetail: (WorkHarvester.UserDetailSnapshot) -> Unit = {},
    ) {
        when (decoded) {
            is RecmdIllust -> {
                val ranking = decoded.ranking_illusts
                val main = decoded.list
                if (!ranking.isNullOrEmpty()) onIllusts(ranking)
                if (!main.isNullOrEmpty()) onIllusts(main)
            }
            is ListIllust -> {
                val items = decoded.list
                if (!items.isNullOrEmpty()) onIllusts(items)
            }
            is HomeIllustResponse -> {
                val ranking: List<Illust>? = decoded.ranking_illusts
                val main: List<Illust>? = decoded.illusts
                if (!ranking.isNullOrEmpty()) onIllusts(ranking)
                if (!main.isNullOrEmpty()) onIllusts(main)
            }
            is IllustResponse -> {
                val main: List<Illust>? = decoded.illusts
                if (!main.isNullOrEmpty()) onIllusts(main)
            }
            is IllustSeriesResp -> {
                val extras = listOfNotNull(
                    decoded.illust_series_first_illust,
                    decoded.illust_series_latest_illust,
                )
                if (extras.isNotEmpty()) onIllusts(extras)
                val items = decoded.illusts
                if (!items.isNullOrEmpty()) onIllusts(items)
            }
            is SingleIllustResponse -> {
                decoded.illust?.let { onIllusts(listOf(it)) }
            }
            is IllustSearchResponse -> {
                decoded.illust?.let { onIllusts(listOf(it)) }
            }
            is ListNovel -> {
                val ranking = decoded.ranking_novels
                val items = decoded.list
                if (!ranking.isNullOrEmpty()) onNovels(ranking)
                if (!items.isNullOrEmpty()) onNovels(items)
            }
            is NovelRecommendResponse -> {
                val ranking: List<Novel>? = decoded.ranking_novels
                val main: List<Novel>? = decoded.novels
                if (!ranking.isNullOrEmpty()) onNovels(ranking)
                if (!main.isNullOrEmpty()) onNovels(main)
            }
            is NovelResponse -> {
                val main: List<Novel>? = decoded.novels
                if (!main.isNullOrEmpty()) onNovels(main)
            }
            is NovelSeriesResp -> {
                val extras = listOfNotNull(
                    decoded.novel_series_first_novel,
                    decoded.novel_series_latest_novel,
                )
                if (extras.isNotEmpty()) onNovels(extras)
                val items = decoded.novels
                if (!items.isNullOrEmpty()) onNovels(items)
            }
            is SingleNovelResponse -> {
                decoded.novel?.let { onNovels(listOf(it)) }
            }
            is NovelSearchResponse -> {
                decoded.novel?.let { onNovels(listOf(it)) }
            }
            is ListNovelMarkers -> {
                val items = decoded.list?.mapNotNull { marker ->
                    runCatching { marker.novel }.getOrNull()
                }
                if (!items.isNullOrEmpty()) onNovels(items)
            }
            is UserPreviewResponse -> {
                val previews: List<ceui.pixiv.api.model.UserPreview>? = decoded.user_previews
                if (previews.isNullOrEmpty()) return
                val illusts = ArrayList<Illust>()
                val novels = ArrayList<Novel>()
                val users = ArrayList<User>()
                for (preview in previews) {
                    preview.user?.let { users.add(it) }
                    val previewIllusts: List<Illust>? = preview.illusts
                    if (!previewIllusts.isNullOrEmpty()) illusts.addAll(previewIllusts)
                    preview.novels?.let { if (it.isNotEmpty()) novels.addAll(it) }
                }
                if (illusts.isNotEmpty()) onIllusts(illusts)
                if (novels.isNotEmpty()) onNovels(novels)
                if (users.isNotEmpty()) onUsers(users)
            }
            is ListUser -> {
                val previews = decoded.user_previews ?: return
                val illusts = ArrayList<Illust>()
                val novels = ArrayList<Novel>()
                val users = ArrayList<User>()
                for (preview in previews) {
                    preview.user?.let { users.add(it) }
                    preview.illusts?.let { if (it.isNotEmpty()) illusts.addAll(it) }
                    preview.novels?.let { if (it.isNotEmpty()) novels.addAll(it) }
                }
                if (illusts.isNotEmpty()) onIllusts(illusts)
                if (novels.isNotEmpty()) onNovels(novels)
                if (users.isNotEmpty()) onUsers(users)
            }
            is ListSimpleUser -> {
                val items = decoded.list
                if (!items.isNullOrEmpty()) onUsers(items)
            }
            is CommentResponse -> {
                val comments: List<ceui.pixiv.api.model.Comment>? = decoded.comments
                val users = comments.orEmpty().mapNotNull { c ->
                    val commentUser: User? = c.user
                    commentUser?.takeIf { it.id > 0L }
                }
                if (users.isNotEmpty()) onUsers(users)
            }
            is UserResponse -> {
                val u = decoded.user ?: return
                val profile = decoded.profile ?: return
                onUserDetail(
                    WorkHarvester.UserDetailSnapshot(
                        id = u.id,
                        user = u.copy(),
                        profile = profile,
                        profile_publicity = decoded.profile_publicity,
                        workspace = decoded.workspace,
                        disabled_links = decoded.disabled_links,
                    ),
                )
            }
            is UserDetailResponse -> {
                val u = decoded.user ?: return
                val profile = decoded.profile ?: return
                onUserDetail(
                    WorkHarvester.UserDetailSnapshot(
                        id = u.id,
                        user = u.copy(),
                        profile = profile,
                        profile_publicity = decoded.profile_publicity,
                        workspace = decoded.workspace,
                        disabled_links = decoded.disabled_links,
                    ),
                )
            }
            is TrendingTagsResponse -> {
                val tags: List<ceui.pixiv.api.model.TrendingTag>? = decoded.trend_tags
                val illusts = tags.orEmpty().mapNotNull { it.illust }
                if (illusts.isNotEmpty()) onIllusts(illusts)
            }
            is ListTrendingtag -> {
                val illusts = decoded.list?.mapNotNull { it.illust }
                if (!illusts.isNullOrEmpty()) onIllusts(illusts)
            }
        }
    }
}

/**
 * Retrofit [Converter.Factory] decorator installed on Pixiv's App API client so every decoded
 * work- and user-bearing Pixiv response is passively observed by [WorkHarvester] without modifying
 * individual repositories or screens.
 *
 * Non-observed response types delegate directly to [delegate] with zero wrapper allocation.
 * Any callback exception is swallowed so harvesting can never affect Pixiv API parsing.
 */
internal class WorkHarvestConverterFactory(
    private val delegate: Converter.Factory,
    private val onIllusts: (List<Illust>) -> Unit,
    private val onNovels: (List<Novel>) -> Unit,
    private val onUsers: (List<User>) -> Unit = {},
    private val onUserDetail: (WorkHarvester.UserDetailSnapshot) -> Unit = {},
) : Converter.Factory() {

    override fun requestBodyConverter(
        type: Type,
        parameterAnnotations: Array<out Annotation>,
        methodAnnotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): Converter<*, RequestBody>? =
        delegate.requestBodyConverter(type, parameterAnnotations, methodAnnotations, retrofit)

    override fun stringConverter(
        type: Type,
        annotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): Converter<*, String>? = delegate.stringConverter(type, annotations, retrofit)

    override fun responseBodyConverter(
        type: Type,
        annotations: Array<out Annotation>,
        retrofit: Retrofit,
    ): Converter<ResponseBody, *>? {
        val base = delegate.responseBodyConverter(type, annotations, retrofit) ?: return null
        val rawClass = type as? Class<*> ?: return base
        if (!WorkHarvestResponseObserver.isObservedType(rawClass)) return base
        return Converter<ResponseBody, Any?> { body ->
            val decoded = base.convert(body)
            if (decoded != null) {
                runCatching {
                    WorkHarvestResponseObserver.dispatch(
                        decoded = decoded,
                        onIllusts = onIllusts,
                        onNovels = onNovels,
                        onUsers = onUsers,
                        onUserDetail = onUserDetail,
                    )
                }.onFailure { Timber.tag(WorkHarvester.TAG).w(it, "list observe dispatch failed") }
            }
            decoded
        }
    }
}
