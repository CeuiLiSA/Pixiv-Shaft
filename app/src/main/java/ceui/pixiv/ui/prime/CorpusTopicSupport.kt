package ceui.pixiv.ui.prime

import android.content.Context
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.SearchEntity
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.Common
import ceui.lisa.utils.SearchTypeUtil
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.services.appServices
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.pinned.splitSearchTerms
import ceui.pixiv.ui.search.SearchRiskPolicy
import ceui.pixiv.ui.usage.MembershipTier
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** 个人「标签精选」的数据来源（决定真实、克制的标题与副标题文案）。 */
enum class PersonalTopicSourceKind {
    /** 来自用户显式置顶的标签。 */
    PINNED,

    /** 无置顶标签时，回落到近期关键词搜索历史。 */
    RECENT_SEARCH,

    /** 既无置顶也无搜索历史时，回落到本地兴趣画像的高分题材标签。 */
    PROFILE,
}

data class PersonalTopicSource(
    val kind: PersonalTopicSourceKind,
    val tags: List<String>,
) {
    /** 签名用于检测用户新增/删除置顶或搜索后是否需要重拉货架。 */
    val signature: String get() = "${kind.name}:${tags.joinToString("\u001F")}"
}

/**
 * `v1/corpus/topic-authors` 与 `v1/corpus/topic-updates` 的公共门控、标签提纯与轻量请求工具。
 *
 * 约定：
 * - Lite（Google Play）渠道不展示自建语料库功能；
 * - 所有入参标签先过长度（≤ 128）、屏蔽标签与 [SearchRiskPolicy] 检查；
 * - 内联货架 / 横条请求必须带短超时并静默降级，绝不拖慢或打断宿主主流程（搜索 / 发现页）。
 */
object CorpusTopicSupport {

    const val MAX_TAG_LENGTH = 128
    private const val RECENT_HISTORY_SCAN_LIMIT = 40
    private const val STRIP_TIMEOUT_MS = 550L
    private const val OR_OPERATOR = "OR"
    private const val AND_OPERATOR = "AND"
    private val USERS_BOOKMARK_MODIFIER = Regex("^\\d+users入り$", RegexOption.IGNORE_CASE)

    @JvmStatic
    fun isAvailable(): Boolean = !BuildConfig.IS_LITE

    /** 当前是否具备调用 MAX 语料专题接口（`topic-authors` / `topic-updates`）的权限。 */
    @JvmStatic
    fun hasTopicAccess(context: Context? = runCatching { Shaft.getContext() }.getOrNull()): Boolean =
        hasTierAccess(MembershipTier.MAX, context)

    /**
     * 当前是否具备调用第一方需要指定会员等级接口的权限（Lite 渠道恒 false；未开启服务端鉴权时放行）。
     */
    @JvmStatic
    fun hasTierAccess(
        required: MembershipTier,
        context: Context? = runCatching { Shaft.getContext() }.getOrNull(),
    ): Boolean {
        if (!isAvailable() || context == null) return false
        return runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                CorpusTopicGate.CorpusTopicGateEntryPoint::class.java,
            ).planEntitlements().hasAccess(required)
        }.getOrDefault(false)
    }

    /** 校验单个 Pixiv 标签（作品详情 / 热度标签 / 热门搜索里的标签本身可含空格，如 `Blue Archive`）。 */
    @JvmStatic
    fun normalizeSingleTopicTag(raw: String?): String? {
        val tag = raw?.trim().orEmpty()
        if (tag.isEmpty() || tag.length > MAX_TAG_LENGTH) return null
        if (tag.equals(OR_OPERATOR, ignoreCase = true)) return null
        if (SearchRiskPolicy.shouldWithhold(tag)) return null
        return tag
    }

    /**
     * 从搜索框关键字提取单标签：多词组合（`原神 胡桃`）、排除词（`-AI`）、纯数字 ID、链接和风控词一律返回 null。
     */
    @JvmStatic
    fun extractSingleSearchTag(keyword: String?): String? {
        val terms = splitSearchTerms(keyword)
        if (terms.size != 1) return null
        val single = terms.single()
        if (single.startsWith("-") || single.equals(AND_OPERATOR, ignoreCase = true)) return null
        if (Common.isNumeric(single)) return null
        if (single.startsWith("http://", ignoreCase = true) ||
            single.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        return normalizeSingleTopicTag(single)
    }

    /**
     * 从置顶搜索记录中提纯主题标签：
     * 优先保留单标签置顶项（最精准），剩余名额再用置顶组合中的单个词补齐，最多 [CorpusTopicNavigation.MAX_TAGS] 个。
     */
    @JvmStatic
    @JvmOverloads
    fun extractTopicTagsFromPinned(
        pinned: List<SearchEntity>,
        mutedTags: List<TagsBean> = emptyList(),
    ): List<String> {
        val singles = mutableListOf<String>()
        val comboTerms = mutableListOf<String>()
        for (entity in pinned) {
            if (entity.searchType != SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD) continue
            val terms = splitSearchTerms(entity.keyword)
            if (terms.size == 1) {
                val single = terms.single()
                if (!single.startsWith("-") && !single.equals(AND_OPERATOR, ignoreCase = true)) {
                    singles += single
                }
            } else if (terms.size > 1) {
                for (rawTerm in terms) {
                    val cleaned = rawTerm.trim('(', ')', '（', '）')
                    if (cleaned.isEmpty() ||
                        cleaned.startsWith("-") ||
                        cleaned.equals(AND_OPERATOR, ignoreCase = true) ||
                        USERS_BOOKMARK_MODIFIER.matches(cleaned)
                    ) {
                        continue
                    }
                    comboTerms += cleaned
                }
            }
        }
        return collectCleanTags(singles + comboTerms, mutedTags)
    }

    /** 从近期未置顶的关键词搜索历史中提纯单标签（忽略组合、纯数字、链接、屏蔽与风控词）。 */
    @JvmStatic
    @JvmOverloads
    fun extractTopicTagsFromHistory(
        recent: List<SearchEntity>,
        mutedTags: List<TagsBean> = emptyList(),
    ): List<String> {
        val candidates = recent.asSequence()
            .filter { it.searchType == SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD }
            .mapNotNull { extractSingleSearchTag(it.keyword) }
            .toList()
        return collectCleanTags(candidates, mutedTags)
    }

    internal fun collectCleanTags(
        candidates: Iterable<String>,
        mutedTags: List<TagsBean> = emptyList(),
        limit: Int = CorpusTopicNavigation.MAX_TAGS,
    ): List<String> {
        if (limit <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        for (raw in candidates) {
            val tag = normalizeSingleTopicTag(raw) ?: continue
            if (Common.isNumeric(tag)) continue
            if (tag.startsWith("http://", ignoreCase = true) ||
                tag.startsWith("https://", ignoreCase = true)
            ) {
                continue
            }
            if (mutedTags.isNotEmpty() && IllustNovelFilter.isTagNameMuted(tag, mutedTags)) continue
            if (seen.add(tag) && seen.size >= limit) break
        }
        return seen.toList()
    }

    /**
     * 按优先级为当前用户解析「标签精选」的标签源：
     * 1. 置顶标签（显式偏好）
     * 2. 最近搜索过的单标签（近期主动兴趣）
     * 3. 本地兴趣画像高分标签（收藏 / 浏览隐式偏好）
     *
     * 需在后台线程调用（读 Room 与画像缓存）。
     */
    suspend fun resolvePersonalTopicSource(context: Context): PersonalTopicSource? {
        if (!isAvailable()) return null
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            val dao = AppDatabase.getAppDatabase(appContext).searchDao()
            val mutedTags = runCatching { IllustNovelFilter.getMutedTags() }.getOrElse { emptyList() }

            val pinnedTags = extractTopicTagsFromPinned(dao.getAllPinned(), mutedTags)
            if (pinnedTags.isNotEmpty()) {
                return@withContext PersonalTopicSource(PersonalTopicSourceKind.PINNED, pinnedTags)
            }

            val recentTags = extractTopicTagsFromHistory(
                dao.getRecentUnpinned(RECENT_HISTORY_SCAN_LIMIT),
                mutedTags,
            )
            if (recentTags.isNotEmpty()) {
                return@withContext PersonalTopicSource(PersonalTopicSourceKind.RECENT_SEARCH, recentTags)
            }

            val profileTags = runCatching {
                appContext.appServices().profileManager.cached()
                    ?.topTags(CorpusTopicNavigation.MAX_TAGS * 2)
                    ?.map { it.first }
                    .orEmpty()
            }.getOrElse { emptyList() }
            val cleanProfileTags = collectCleanTags(profileTags, mutedTags)
            if (cleanProfileTags.isNotEmpty()) {
                return@withContext PersonalTopicSource(PersonalTopicSourceKind.PROFILE, cleanProfileTags)
            }
            null
        }
    }

    fun titleFor(context: Context, kind: PersonalTopicSourceKind): String = when (kind) {
        PersonalTopicSourceKind.PINNED -> context.getString(R.string.corpus_topic_updates_pinned_title)
        PersonalTopicSourceKind.RECENT_SEARCH -> context.getString(R.string.corpus_topic_updates_recent_title)
        PersonalTopicSourceKind.PROFILE -> context.getString(R.string.corpus_topic_updates_profile_title)
    }

    /**
     * 副标题展示前 2 个真实标签名 + 总数，让用户一眼知道这批精选从哪来。
     * 例：「フリーナ · 原神 等 6 个标签」/「フリーナ · 原神」/「#フリーナ」。
     */
    @JvmStatic
    fun formatTagSummary(context: Context, tags: List<String>): String = when {
        tags.isEmpty() -> ""
        tags.size == 1 -> "#${tags[0]}"
        tags.size == 2 -> "${tags[0]} · ${tags[1]}"
        else -> context.getString(
            R.string.corpus_topic_tag_summary_more,
            tags[0],
            tags[1],
            tags.size,
        )
    }

    /** 挂起版校验：若风控词库尚未预热，切到 Default 线程完成一次性 AES-GCM 解密，避免卡住进页动效。 */
    suspend fun normalizeSingleTopicTagOffMain(raw: String?): String? {
        if (!SearchRiskPolicy.isWarmedUp()) {
            withContext(Dispatchers.Default) { SearchRiskPolicy.warmUp() }
        }
        return normalizeSingleTopicTag(raw)
    }

    /** 已预热时同步执行（零帧延迟）；未预热时在后台预热风控词库再回主线程交付，避免阻塞 `onViewCreated`。 */
    fun withNormalizedSingleTopicTag(
        scope: CoroutineScope,
        raw: String?,
        onResolved: (String?) -> Unit,
    ) {
        if (SearchRiskPolicy.isWarmedUp()) {
            onResolved(normalizeSingleTopicTag(raw))
            return
        }
        scope.launch {
            onResolved(normalizeSingleTopicTagOffMain(raw))
        }
    }

    /** 同 [withNormalizedSingleTopicTag]，用于批量清洗路由传入的标签列表。 */
    fun withCleanTags(
        scope: CoroutineScope,
        rawTags: List<String>,
        limit: Int = CorpusTopicNavigation.MAX_TAGS,
        onResolved: (List<String>) -> Unit,
    ) {
        if (SearchRiskPolicy.isWarmedUp()) {
            onResolved(collectCleanTags(rawTags, emptyList(), limit))
            return
        }
        scope.launch {
            val cleaned = withContext(Dispatchers.Default) {
                collectCleanTags(rawTags, emptyList(), limit)
            }
            onResolved(cleaned)
        }
    }

    /**
     * 并发内联「题材作者」横条的轻量拉取：
     * - 只做单次热缓存拉取 + 短超时（不跑 10 秒轮询，避免拖慢主列表首屏）；
     * - 过滤掉无可见作品或被屏蔽的作者；
     * - 任何异常或超时静默返回空列表，绝不影响主列表渲染。
     */
    suspend fun fetchTopicAuthorsForStrip(
        tag: String?,
        r18: Int = corpusMaxRestrict(),
        timeoutMs: Long = STRIP_TIMEOUT_MS,
        hasMaxAccess: Boolean = hasTopicAccess(),
        limit: Int? = null,
    ): List<UserPreview> {
        if (!isAvailable() || !hasMaxAccess) return emptyList()
        val cleanTag = normalizeSingleTopicTagOffMain(tag) ?: return emptyList()
        return try {
            val page = withTimeoutOrNull(timeoutMs) {
                Client.pixshaft.corpusTopicAuthors(cleanTag, r18, limit)
            } ?: return emptyList()
            if (page.authors.isEmpty()) return emptyList()
            withContext(Dispatchers.Default) {
                page.authors.mapNotNull { preview ->
                    val user = preview.user ?: return@mapNotNull null
                    if (user.id <= 0L) return@mapNotNull null
                    val visible = preview.illusts.filter { IllustFeedItem.of(it) != null }
                    if (visible.isEmpty()) return@mapNotNull null
                    preview.copy(illusts = visible)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.d(t, "fetchTopicAuthorsForStrip skipped for tag=%s", cleanTag)
            emptyList()
        }
    }

    /** 瀑布流页（可走本地模糊/豁免）是否应直接请求服务端排除 AI 作品。 */
    internal fun shouldExcludeAiOnServerForFeed(): Boolean {
        val settings = Shaft.sSettings ?: return false
        return settings.isDeleteAIIllust && !settings.isAiBlockClientSide
    }

    /** 发现页横向货架（不画模糊层，非豁免 AI 一律剔除）是否应直接请求服务端排除 AI 作品。 */
    internal fun shouldExcludeAiOnServerForRail(): Boolean {
        val settings = Shaft.sSettings ?: return false
        return settings.isDeleteAIIllust &&
            settings.enabledAiBlockExemptAuthorCount == 0 &&
            !settings.isAiBlockExemptFollowedAuthors
    }

    internal fun corpusAiQueryParam(excludeAi: Boolean): String? = if (excludeAi) "exclude" else null
}
