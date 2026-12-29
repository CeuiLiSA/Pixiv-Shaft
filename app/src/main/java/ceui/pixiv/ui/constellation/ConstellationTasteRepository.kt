package ceui.pixiv.ui.constellation

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.db.SimpleSQLiteQuery
import ceui.lisa.database.AppDatabase
import ceui.lisa.helper.IllustNovelFilter
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.CorpusTopicUpdatesQuery
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.shaftapi.TagGraphItem
import ceui.pixiv.shaftapi.TagRelatedResponse
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.search.SearchRiskPolicy
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.StringReader
import java.util.LinkedHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.math.ln
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import timber.log.Timber

/**
 * Local-first taste & exploration engine combined with LRU-cached Tag Graph and hybrid dual-tag Fusion.
 */
@Singleton
class ConstellationTasteRepository @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val appDatabase: Lazy<AppDatabase>,
    private val profileManager: ProfileManager,
    private val pixshaftApiProvider: Provider<PixshaftApi>,
) {

    data class LocalTasteSnapshot(
        val soulTags: List<SoulTag>,
        val exploredKeys: Set<String>,
        val hitCountByKey: Map<String, Int>,
        val persistedDiscoveredCount: Int,
        val localEdgesByTag: Map<String, List<LocalCoTag>>,
    )

    data class LocalCoTag(
        val tag: String,
        val translatedName: String?,
        val coCount: Int,
        val previewUrl: String?,
    )

    sealed interface GraphFetchOutcome {
        data class Success(val graph: ConstellationGraph) : GraphFetchOutcome
        data class MaxTierRequired(val tag: String) : GraphFetchOutcome
        data class Failure(val message: String) : GraphFetchOutcome
    }

    data class FusionPaginationCursor(
        val primaryTag: String,
        val secondaryTag: String,
        val corpusNextCursor: String?,
        val corpusSkipAiParam: Boolean,
        val pixivExactNextUrl: String?,
        val pixivPartialNextUrl: String?,
        val pixivPartialTriggered: Boolean,
    ) {
        val hasMore: Boolean
            get() = !corpusNextCursor.isNullOrBlank() ||
                !pixivExactNextUrl.isNullOrBlank() ||
                !pixivPartialNextUrl.isNullOrBlank() ||
                !pixivPartialTriggered
    }

    data class FusionFetchOutcome(
        val illusts: List<Illust>,
        val exactMatchCount: Int,
        val sourceKind: FusionSourceKind,
        val nextCursor: FusionPaginationCursor? = null,
        val hasMore: Boolean = false,
    )

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val relatedCacheLock = Any()
    private val relatedCache = object : LinkedHashMap<String, TagRelatedResponse>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TagRelatedResponse>?): Boolean =
            size > MAX_RELATED_CACHE_SIZE
    }

    private val previewCacheLock = Any()
    private val tagPreviewCache = HashMap<String, String>(128)

    fun rememberTagPreview(tag: String, previewUrl: String?) {
        val url = previewUrl?.trim()?.takeIf { it.startsWith("https://") } ?: return
        val key = ConstellationTagNormalizer.canonicalKey(tag)
        if (key.isEmpty()) return
        synchronized(previewCacheLock) {
            if (tagPreviewCache.size >= 256) tagPreviewCache.clear()
            tagPreviewCache[key] = url
        }
    }

    fun cachedPreviewFor(tag: String): String? {
        val key = ConstellationTagNormalizer.canonicalKey(tag)
        if (key.isEmpty()) return null
        return synchronized(previewCacheLock) { tagPreviewCache[key] }
    }

    /**
     * Reads on-device 30-day browse history, mirrored bookmarks, search history, profile cache,
     * and persisted discovered fog stars on [Dispatchers.IO].
     */
    suspend fun loadLocalTasteSnapshot(uid: Long): LocalTasteSnapshot = withContext(Dispatchers.IO) {
        val mutedTags = try {
            IllustNovelFilter.getMutedTags()
        } catch (_: Throwable) {
            emptyList()
        }
        val persistedDiscovered = loadPersistedDiscoveredSet(uid)
        val exploredKeys = HashSet<String>(persistedDiscovered.size + 128).apply {
            addAll(persistedDiscovered)
        }
        val hitCountByKey = HashMap<String, Int>(128)
        val historyCountByTag = HashMap<String, Int>(128)
        val bookmarkCountByTag = HashMap<String, Int>(128)
        val scoreByTag = HashMap<String, Float>(128)
        val displayByKey = HashMap<String, String>(128)
        val translationByKey = HashMap<String, String>(128)
        val previewByKey = HashMap<String, String>(128)
        val coCounts = HashMap<String, HashMap<String, Int>>(64)

        val nowMs = System.currentTimeMillis()
        val cutoff30d = nowMs - THIRTY_DAYS_MS
        val db = try {
            appDatabase.get().openHelper.readableDatabase
        } catch (t: Throwable) {
            Timber.w(t, "constellation failed to open local db")
            null
        }

        if (db != null) {
            // 1. Last 30 days browse history (bounded to 120 most recent works; streaming JsonReader avoids DOM allocations)
            val historySql = """
                SELECT payload, viewed_at, thumbnail_url FROM browse_history
                WHERE viewer_uid = ? AND target_type IN ('illust', 'manga') AND viewed_at >= ?
                ORDER BY viewed_at DESC
                LIMIT 120
            """.trimIndent()
            try {
                db.query(SimpleSQLiteQuery(historySql, arrayOf<Any>(uid, cutoff30d))).use { c ->
                    while (c.moveToNext()) {
                        val payload = c.getString(0) ?: continue
                        val viewedAt = c.getLong(1)
                        val thumb = c.getString(2)?.takeIf { it.startsWith("https://") }
                        val ageDays = ((nowMs - viewedAt).coerceAtLeast(0L) / DAY_MS.toFloat()).coerceIn(0f, 30f)
                        val recencyWeight = 1.6f - (ageDays / 30f) * 0.85f
                        val parsedTags = extractTagsFromHistoryPayload(payload)
                        if (parsedTags.isEmpty()) continue
                        val validKeys = ArrayList<String>(parsedTags.size)
                        for ((name, trans) in parsedTags) {
                            if (ConstellationTagNormalizer.isNoiseTag(name)) continue
                            if (SearchRiskPolicy.shouldWithhold(name)) continue
                            if (mutedTags.isNotEmpty() && IllustNovelFilter.isTagNameMuted(name, mutedTags)) continue
                            val key = ConstellationTagNormalizer.canonicalKey(name)
                            if (key.isEmpty()) continue
                            validKeys.add(key)
                            exploredKeys.add(key)
                            displayByKey.putIfAbsent(key, name)
                            if (!trans.isNullOrBlank()) {
                                val tKey = ConstellationTagNormalizer.canonicalKey(trans)
                                if (tKey.isNotEmpty()) exploredKeys.add(tKey)
                                translationByKey.putIfAbsent(key, trans)
                            }
                            if (thumb != null) previewByKey.putIfAbsent(key, thumb)
                            hitCountByKey[key] = (hitCountByKey[key] ?: 0) + 1
                            historyCountByTag[key] = (historyCountByTag[key] ?: 0) + 1
                            scoreByTag[key] = (scoreByTag[key] ?: 0f) + recencyWeight * 2.2f
                        }
                        accumulateLocalCoOccurrence(validKeys, coCounts)
                    }
                }
            } catch (t: Throwable) {
                Timber.w(t, "constellation browse_history read skipped")
            }

            // 2. Mirrored bookmark tags (explores user's deeper long-term aesthetic stars)
            if (uid > 0L) {
                val shelves = listOf(
                    BookmarkShelf(uid, MirrorContentType.ILLUST, MirrorRestrict.PUBLIC).key,
                    BookmarkShelf(uid, MirrorContentType.ILLUST, MirrorRestrict.PRIVATE).key,
                )
                val bookmarkTagSql = """
                    SELECT MAX(displayName), MAX(NULLIF(translatedName, '')), COUNT(DISTINCT targetId) AS cnt
                    FROM bookmark_mirror_tag_table
                    WHERE shelfKey IN (?, ?)
                    GROUP BY tagName
                    ORDER BY cnt DESC, tagName ASC
                    LIMIT 140
                """.trimIndent()
                try {
                    db.query(SimpleSQLiteQuery(bookmarkTagSql, arrayOf<Any>(shelves[0], shelves[1]))).use { c ->
                        while (c.moveToNext()) {
                            val name = c.getString(0)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                            val trans = c.getString(1)?.trim()?.takeIf { it.isNotEmpty() }
                            val cnt = c.getInt(2).coerceAtLeast(1)
                            if (ConstellationTagNormalizer.isNoiseTag(name)) continue
                            if (SearchRiskPolicy.shouldWithhold(name)) continue
                            if (mutedTags.isNotEmpty() && IllustNovelFilter.isTagNameMuted(name, mutedTags)) continue
                            val key = ConstellationTagNormalizer.canonicalKey(name)
                            exploredKeys.add(key)
                            displayByKey.putIfAbsent(key, name)
                            if (trans != null) {
                                exploredKeys.add(ConstellationTagNormalizer.canonicalKey(trans))
                                translationByKey.putIfAbsent(key, trans)
                            }
                            hitCountByKey[key] = (hitCountByKey[key] ?: 0) + cnt
                            bookmarkCountByTag[key] = cnt
                            scoreByTag[key] = (scoreByTag[key] ?: 0f) + ln(1.0 + cnt).toFloat() * 2.6f
                        }
                    }
                } catch (t: Throwable) {
                    Timber.w(t, "constellation bookmark_mirror_tag_table read skipped")
                }
            }
        }

        // 3. Discovery ProfileManager cached interest tags + recent search history
        val profileTags = try {
            profileManager.cached()?.topTags(32).orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        for ((name, weight) in profileTags) {
            if (ConstellationTagNormalizer.isNoiseTag(name)) continue
            if (SearchRiskPolicy.shouldWithhold(name)) continue
            if (mutedTags.isNotEmpty() && IllustNovelFilter.isTagNameMuted(name, mutedTags)) continue
            val key = ConstellationTagNormalizer.canonicalKey(name)
            exploredKeys.add(key)
            displayByKey.putIfAbsent(key, name)
            scoreByTag[key] = (scoreByTag[key] ?: 0f) + weight.coerceIn(0.5f, 6f)
        }

        val personalSource = try {
            CorpusTopicSupport.resolvePersonalTopicSource(appContext)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        personalSource?.tags?.forEachIndexed { index, raw ->
            if (ConstellationTagNormalizer.isNoiseTag(raw)) return@forEachIndexed
            val key = ConstellationTagNormalizer.canonicalKey(raw)
            exploredKeys.add(key)
            displayByKey.putIfAbsent(key, raw)
            scoreByTag[key] = (scoreByTag[key] ?: 0f) + (3.2f - index * 0.18f).coerceAtLeast(0.6f)
        }

        previewByKey.forEach { (k, url) ->
            displayByKey[k]?.let { rememberTagPreview(it, url) }
        }

        val soulTags = scoreByTag.entries
            .sortedByDescending { it.value }
            .take(12)
            .mapNotNull { (key, score) ->
                val name = displayByKey[key] ?: return@mapNotNull null
                SoulTag(
                    tag = name,
                    translatedName = translationByKey[key],
                    score = score,
                    historyCount = historyCountByTag[key] ?: 0,
                    bookmarkCount = bookmarkCountByTag[key] ?: 0,
                    previewUrl = previewByKey[key] ?: cachedPreviewFor(name),
                )
            }

        val localEdgesByTag = HashMap<String, List<LocalCoTag>>(coCounts.size)
        for ((srcKey, map) in coCounts) {
            val list = map.entries
                .sortedByDescending { it.value }
                .take(12)
                .mapNotNull { (dstKey, cnt) ->
                    val dstName = displayByKey[dstKey] ?: return@mapNotNull null
                    LocalCoTag(
                        tag = dstName,
                        translatedName = translationByKey[dstKey],
                        coCount = cnt,
                        previewUrl = previewByKey[dstKey],
                    )
                }
            if (list.isNotEmpty()) localEdgesByTag[srcKey] = list
        }

        LocalTasteSnapshot(
            soulTags = soulTags,
            exploredKeys = exploredKeys,
            hitCountByKey = hitCountByKey,
            persistedDiscoveredCount = persistedDiscovered.size,
            localEdgesByTag = localEdgesByTag,
        )
    }

    fun markTagDiscovered(uid: Long, tag: String, translatedName: String?): Boolean {
        val key = ConstellationTagNormalizer.canonicalKey(tag)
        if (key.isEmpty()) return false
        val prefKey = prefKeyForUid(uid)
        val current = HashSet(prefs.getStringSet(prefKey, emptySet()).orEmpty())
        val added = current.add(key)
        val tKey = ConstellationTagNormalizer.canonicalKey(translatedName)
        if (tKey.isNotEmpty()) current.add(tKey)
        if (added) {
            // Keep persisted set bounded so SharedPreferences stays tiny
            val trimmed = if (current.size > 600) current.take(600).toSet() else current
            prefs.edit().putStringSet(prefKey, trimmed).apply()
        }
        return added
    }

    private fun loadPersistedDiscoveredSet(uid: Long): Set<String> =
        prefs.getStringSet(prefKeyForUid(uid), emptySet()).orEmpty()

    private fun prefKeyForUid(uid: Long): String = "discovered_tags_u_$uid"

    /**
     * Fetches the 1-hop constellation centered around [tag] via `/v1/tags/related` (LRU cached).
     */
    suspend fun fetchConstellation(
        tag: String,
        r18: Int,
        taste: LocalTasteSnapshot,
        knownCorePreviewUrl: String? = null,
        knownCoreTranslation: String? = null,
        newlyDiscoveredTags: Set<String> = emptySet(),
    ): GraphFetchOutcome = withContext(Dispatchers.IO) {
        val cleanTag = tag.trim()
        if (cleanTag.isEmpty()) {
            return@withContext GraphFetchOutcome.Failure("empty_tag")
        }
        rememberTagPreview(cleanTag, knownCorePreviewUrl)

        val response = try {
            fetchRelatedCached(cleanTag, r18, limit = 18)
        } catch (ce: CancellationException) {
            throw ce
        } catch (http: HttpException) {
            if (http.code() == 403 || http.code() == 426) {
                return@withContext GraphFetchOutcome.MaxTierRequired(cleanTag)
            }
            Timber.w(http, "constellation tagRelated HTTP %d for %s", http.code(), cleanTag)
            null
        } catch (t: Throwable) {
            Timber.w(t, "constellation tagRelated failed for %s", cleanTag)
            null
        }

        val mutedTags = try {
            IllustNovelFilter.getMutedTags()
        } catch (_: Throwable) {
            emptyList()
        }

        if (response != null && response.ok && !response.resolved_tag.isNullOrBlank()) {
            val resolvedTag = response.resolved_tag.trim()
            val coreTranslation = response.translated_name?.trim()?.takeIf { it.isNotEmpty() }
                ?: knownCoreTranslation
            var corePreview = knownCorePreviewUrl?.takeIf { it.startsWith("https://") }
                ?: cachedPreviewFor(resolvedTag)
                ?: cachedPreviewFor(cleanTag)

            // Resolve core thumbnail gracefully via suggest if we didn't already carry one from the previous hop
            if (corePreview == null) {
                corePreview = withTimeoutOrNull(1_600L) {
                    try {
                        pixshaftApiProvider.get().tagSuggest(q = resolvedTag, r18 = r18, limit = 3)
                            .items
                            .firstOrNull { it.name.equals(resolvedTag, ignoreCase = true) }
                            ?.preview
                            ?.firstOrNull { it.startsWith("https://") }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                }
                rememberTagPreview(resolvedTag, corePreview)
            }

            val soulKeySet = taste.soulTags.mapTo(HashSet()) { ConstellationTagNormalizer.canonicalKey(it.tag) }
            val satellites = ArrayList<ConstellationNode>(response.related.size)
            val seenSat = HashSet<String>(response.related.size)
            val seenDisplay = HashSet<String>(response.related.size)
            seenSat.add(ConstellationTagNormalizer.canonicalKey(resolvedTag))
            seenDisplay.add(ConstellationTagNormalizer.canonicalKey(coreTranslation ?: resolvedTag))

            for (item in response.related) {
                val name = item.name.trim()
                if (name.isEmpty()) continue
                if (SearchRiskPolicy.shouldWithhold(name)) continue
                if (mutedTags.isNotEmpty() && IllustNovelFilter.isTagNameMuted(name, mutedTags)) continue
                val key = ConstellationTagNormalizer.canonicalKey(name)
                val cleanTrans = item.translated_name?.trim()?.takeIf { it.isNotEmpty() }
                val displayKey = ConstellationTagNormalizer.canonicalKey(cleanTrans ?: name)
                // Deduplicate bilingual aliases that resolve to the exact same visible label (e.g. "レベッカ" & "Rebecca")
                if (!seenSat.add(key) || (displayKey.isNotEmpty() && !seenDisplay.add(displayKey))) continue

                val previews = item.preview.filter { it.startsWith("https://") }
                previews.firstOrNull()?.let { rememberTagPreview(name, it) }
                val transKey = ConstellationTagNormalizer.canonicalKey(cleanTrans)
                val aliasHit = item.aliases.any { ConstellationTagNormalizer.canonicalKey(it) in taste.exploredKeys }
                val explored = key in taste.exploredKeys ||
                    (transKey.isNotEmpty() && transKey in taste.exploredKeys) ||
                    aliasHit
                val hits = taste.hitCountByKey[key] ?: 0

                satellites.add(
                    ConstellationNode(
                        tag = name,
                        translatedName = cleanTrans,
                        aliases = item.aliases,
                        workCount = item.work_count,
                        coCount = item.co_count,
                        affinityScore = item.score,
                        previewUrls = previews,
                        isCore = false,
                        isExplored = explored,
                        historyHits = hits,
                        isSoulTag = key in soulKeySet,
                        newlyDiscovered = key in newlyDiscoveredTags,
                    ),
                )
                if (satellites.size >= MAX_SATELLITES) break
            }

            val coreKey = ConstellationTagNormalizer.canonicalKey(resolvedTag)
            val coreNode = ConstellationNode(
                tag = resolvedTag,
                translatedName = coreTranslation,
                workCount = response.work_count,
                coCount = 0,
                affinityScore = 1.0,
                previewUrls = listOfNotNull(corePreview ?: satellites.firstOrNull()?.primaryPreviewUrl),
                isCore = true,
                isExplored = true,
                historyHits = taste.hitCountByKey[coreKey] ?: 0,
                isSoulTag = coreKey in soulKeySet,
                newlyDiscovered = coreKey in newlyDiscoveredTags,
            )

            val maxScore = satellites.maxOfOrNull { it.affinityScore }?.coerceAtLeast(0.0001) ?: 1.0
            val edges = satellites.map { sat ->
                ConstellationEdge(
                    fromTag = coreNode.tag,
                    toTag = sat.tag,
                    weight = (sat.affinityScore / maxScore).toFloat().coerceIn(0.18f, 1f),
                    coCount = sat.coCount,
                    isPrimary = true,
                )
            }

            return@withContext GraphFetchOutcome.Success(
                ConstellationGraph(
                    core = coreNode,
                    satellites = satellites,
                    edges = edges,
                    r18Level = r18,
                    isLocalFallback = false,
                ),
            )
        }

        // Graceful local fallback if tag is ultra-niche or offline
        val localKey = ConstellationTagNormalizer.canonicalKey(cleanTag)
        val localNeighbors = taste.localEdgesByTag[localKey].orEmpty()
        if (localNeighbors.isNotEmpty()) {
            val coreNode = ConstellationNode(
                tag = cleanTag,
                translatedName = knownCoreTranslation,
                workCount = taste.hitCountByKey[localKey] ?: 1,
                previewUrls = listOfNotNull(knownCorePreviewUrl ?: cachedPreviewFor(cleanTag)),
                isCore = true,
                isExplored = true,
                historyHits = taste.hitCountByKey[localKey] ?: 1,
            )
            val maxCo = localNeighbors.maxOfOrNull { it.coCount }?.coerceAtLeast(1) ?: 1
            val sats = localNeighbors.map { n ->
                ConstellationNode(
                    tag = n.tag,
                    translatedName = n.translatedName,
                    workCount = taste.hitCountByKey[ConstellationTagNormalizer.canonicalKey(n.tag)] ?: n.coCount,
                    coCount = n.coCount,
                    affinityScore = n.coCount.toDouble() / maxCo,
                    previewUrls = listOfNotNull(n.previewUrl),
                    isCore = false,
                    isExplored = true,
                )
            }
            val edges = sats.map { sat ->
                ConstellationEdge(
                    fromTag = coreNode.tag,
                    toTag = sat.tag,
                    weight = sat.affinityScore.toFloat().coerceIn(0.25f, 1f),
                    coCount = sat.coCount,
                    isPrimary = true,
                )
            }
            return@withContext GraphFetchOutcome.Success(
                ConstellationGraph(
                    core = coreNode,
                    satellites = sats,
                    edges = edges,
                    r18Level = r18,
                    isLocalFallback = true,
                ),
            )
        }

        GraphFetchOutcome.Failure("no_graph_data")
    }

    /**
     * Prefetches `/v1/tags/related` for the top 4 satellites in background to weave luminous
     * secondary inter-satellite constellation web edges AND warm the cache for instant 0ms warps.
     */
    suspend fun fetchSecondaryCrossEdges(
        graph: ConstellationGraph,
        r18: Int,
    ): List<ConstellationEdge> = withContext(Dispatchers.IO) {
        if (graph.isLocalFallback || graph.satellites.size < 3) return@withContext emptyList()
        val satByKey = graph.satellites.associateBy { ConstellationTagNormalizer.canonicalKey(it.tag) }
        // Cap uncached background fan-out to 3 satellites (already-cached ones cost 0 network)
        val seeds = graph.satellites.take(3)
        val discovered = ArrayList<ConstellationEdge>()
        val seenPair = HashSet<String>()

        coroutineScope {
            val jobs = seeds.map { seed ->
                async {
                    val resp = withTimeoutOrNull(2_400L) {
                        try {
                            fetchRelatedCached(seed.tag, r18, limit = 14)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                    } ?: return@async emptyList<ConstellationEdge>()

                    val out = ArrayList<ConstellationEdge>()
                    val seedKey = ConstellationTagNormalizer.canonicalKey(seed.tag)
                    for (rel in resp.related) {
                        val relKey = ConstellationTagNormalizer.canonicalKey(rel.name)
                        val match = satByKey[relKey] ?: continue
                        if (relKey == seedKey) continue
                        out.add(
                            ConstellationEdge(
                                fromTag = seed.tag,
                                toTag = match.tag,
                                weight = (rel.score / 8.0).toFloat().coerceIn(0.15f, 0.72f),
                                coCount = rel.co_count,
                                isPrimary = false,
                            ),
                        )
                    }
                    out
                }
            }
            for (job in jobs) {
                for (edge in job.await()) {
                    val a = ConstellationTagNormalizer.canonicalKey(edge.fromTag)
                    val b = ConstellationTagNormalizer.canonicalKey(edge.toTag)
                    val pairKey = if (a < b) "$a|$b" else "$b|$a"
                    if (seenPair.add(pairKey)) {
                        discovered.add(edge)
                    }
                }
            }
        }
        discovered
    }

    /**
     * Resolves a rich default star for first-time users whose local history is empty.
     */
    suspend fun fetchDefaultFallbackStar(r18: Int): Pair<String, String?> = withContext(Dispatchers.IO) {
        val resp = withTimeoutOrNull(2_500L) {
            try {
                pixshaftApiProvider.get().corpusTags(limit = 20, minWorks = 50, r18 = r18)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
        val picked = resp?.tags?.firstOrNull { item ->
            !ConstellationTagNormalizer.isNoiseTag(item.name) &&
                !SearchRiskPolicy.shouldWithhold(item.name)
        }
        if (picked != null) {
            val preview = picked.preview.firstOrNull { it.startsWith("https://") }
            rememberTagPreview(picked.name, preview)
            picked.name to preview
        } else {
            "初音ミク" to null
        }
    }

    /**
     * Instant zero-Pixiv multilingual tag search via `/v1/tags/suggest`.
     */
    suspend fun searchTags(query: String, r18: Int): List<TagGraphItem> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext emptyList()
        val resp = withTimeoutOrNull(2_200L) {
            try {
                pixshaftApiProvider.get().tagSuggest(q = clean, r18 = r18, limit = 14)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } ?: return@withContext emptyList()

        val mutedTags = try {
            IllustNovelFilter.getMutedTags()
        } catch (_: Throwable) {
            emptyList()
        }
        resp.items.filter { item ->
            !SearchRiskPolicy.shouldWithhold(item.name) &&
                (mutedTags.isEmpty() || !IllustNovelFilter.isTagNameMuted(item.name, mutedTags))
        }.onEach { item ->
            rememberTagPreview(item.name, item.preview.firstOrNull())
        }
    }

    private data class CorpusDualPageResult(
        val illusts: List<Illust>,
        val nextCursor: String?,
        val skipAiParam: Boolean,
    )

    private data class PixivDualPageResult(
        val illusts: List<Illust>,
        val exactNextUrl: String?,
        val partialNextUrl: String?,
        val partialTriggered: Boolean,
    )

    private suspend fun fetchCorpusDualPage(
        primaryTag: String,
        secondaryTag: String,
        keysA: Set<String>,
        keysB: Set<String>,
        r18: Int,
        excludeAi: Boolean,
        cursor: String?,
        skipAiParam: Boolean,
    ): CorpusDualPageResult {
        suspend fun queryOnce(useAiParam: Boolean) = pixshaftApiProvider.get().corpusWorks(
            limit = 30,
            cursor = cursor,
            r18 = r18,
            tag = primaryTag,
            tag2 = secondaryTag,
            kind = "illust",
            sort = "popular",
            ai = if (useAiParam && excludeAi) "exclude" else null,
        )

        var resolvedSkipAi = skipAiParam
        val page = withTimeoutOrNull(4_500L) {
            try {
                queryOnce(useAiParam = !resolvedSkipAi)
            } catch (ce: CancellationException) {
                throw ce
            } catch (http: HttpException) {
                // Non-MAX preview rejects `ai=exclude` with 403/426; retry without `ai` and filter client-side.
                if (excludeAi && !resolvedSkipAi && (http.code() == 403 || http.code() == 426)) {
                    resolvedSkipAi = true
                    try {
                        queryOnce(useAiParam = false)
                    } catch (ce2: CancellationException) {
                        throw ce2
                    } catch (t2: Throwable) {
                        Timber.w(t2, "fusion corpusWorks retry without ai failed for %s x %s", primaryTag, secondaryTag)
                        null
                    }
                } else {
                    Timber.w(http, "fusion corpusWorks HTTP %d for %s x %s", http.code(), primaryTag, secondaryTag)
                    null
                }
            } catch (t: Throwable) {
                Timber.w(t, "fusion corpusWorks failed for %s x %s", primaryTag, secondaryTag)
                null
            }
        } ?: return CorpusDualPageResult(emptyList(), null, resolvedSkipAi)

        val matched = page.illusts.filter { work ->
            work.id > 0L &&
                !work.isUnavailable &&
                workMatchesTagKeys(work, keysA) &&
                workMatchesTagKeys(work, keysB) &&
                passesClientContentFilter(work, r18, excludeAi)
        }
        val next = page.next_cursor?.trim()?.takeIf { it.isNotEmpty() }
        return CorpusDualPageResult(matched, next, resolvedSkipAi)
    }

    /**
     * Hybrid Dual-Tag Fusion loader (`starA ∩ starB`) with full cursor pagination:
     * 1. Queries first-party `/v1/corpus/works?tag=rarer&tag2=other` (automatically retrying without
     *    `ai=exclude` if a non-MAX preview returns 403 and pulling a 2nd page when page 1 is sparse).
     * 2. Concurrently queries Pixiv's native exact-tag search (`"$tagA $tagB"`), checking filtered count
     *    AFTER `passesClientContentFilter` before deciding whether to also pull `partial_match_for_tags`.
     * 3. Preserves BOTH `corpusNextCursor` and Pixiv `next_url` so the results sheet scrolls seamlessly.
     * 4. Supplements with `/v1/corpus/topic-updates` only if exact matches are sparse AND exhausted.
     */
    suspend fun fetchFusionWorks(
        starA: ConstellationNode,
        starB: ConstellationNode,
        r18: Int,
        excludeAi: Boolean,
    ): FusionFetchOutcome = withContext(Dispatchers.IO) {
        val tagA = starA.tag.trim()
        val tagB = starB.tag.trim()
        val driveAFirst = starA.workCount <= 0 || (starB.workCount > 0 && starA.workCount <= starB.workCount)
        val primaryTag = if (driveAFirst) tagA else tagB
        val secondaryTag = if (driveAFirst) tagB else tagA

        val keysA = buildTagMatchKeys(starA)
        val keysB = buildTagMatchKeys(starB)

        val (corpusResult, pixivResult) = coroutineScope {
            val corpusJob = async {
                val p1 = fetchCorpusDualPage(
                    primaryTag = primaryTag,
                    secondaryTag = secondaryTag,
                    keysA = keysA,
                    keysB = keysB,
                    r18 = r18,
                    excludeAi = excludeAi,
                    cursor = null,
                    skipAiParam = false,
                )
                // If page 1 returned few filtered matches and the server still has a cursor, pull 1 more page now
                if (p1.illusts.size < 18 && !p1.nextCursor.isNullOrBlank()) {
                    val p2 = fetchCorpusDualPage(
                        primaryTag = primaryTag,
                        secondaryTag = secondaryTag,
                        keysA = keysA,
                        keysB = keysB,
                        r18 = r18,
                        excludeAi = excludeAi,
                        cursor = p1.nextCursor,
                        skipAiParam = p1.skipAiParam,
                    )
                    CorpusDualPageResult(
                        illusts = p1.illusts + p2.illusts,
                        nextCursor = p2.nextCursor,
                        skipAiParam = p2.skipAiParam,
                    )
                } else {
                    p1
                }
            }

            val pixivJob = async {
                if (SessionManager.loggedInUid <= 0L) {
                    return@async PixivDualPageResult(
                        illusts = emptyList(),
                        exactNextUrl = null,
                        partialNextUrl = null,
                        partialTriggered = true,
                    )
                }
                withTimeoutOrNull(6_000L) {
                    try {
                        val exactResp = Client.appApi.searchIllust(
                            word = "$tagA $tagB",
                            sort = "date_desc",
                            startDate = null,
                            endDate = null,
                            searchTarget = "exact_match_for_tags",
                            searchAiType = if (excludeAi) 1 else null,
                        )
                        val exactFiltered = exactResp.list.orEmpty().filter { work ->
                            work.id > 0L && !work.isUnavailable && passesClientContentFilter(work, r18, excludeAi)
                        }
                        val exactNext = exactResp.next_url?.trim()?.takeIf { it.isNotEmpty() }
                        if (exactFiltered.size >= 15) {
                            PixivDualPageResult(
                                illusts = exactFiltered,
                                exactNextUrl = exactNext,
                                partialNextUrl = null,
                                partialTriggered = false,
                            )
                        } else {
                            val partialResp = Client.appApi.searchIllust(
                                word = "$tagA $tagB",
                                sort = "date_desc",
                                startDate = null,
                                endDate = null,
                                searchTarget = "partial_match_for_tags",
                                searchAiType = if (excludeAi) 1 else null,
                            )
                            val partialFiltered = partialResp.list.orEmpty().filter { work ->
                                work.id > 0L && !work.isUnavailable && passesClientContentFilter(work, r18, excludeAi)
                            }
                            PixivDualPageResult(
                                illusts = (exactFiltered + partialFiltered).distinctBy { it.id },
                                exactNextUrl = exactNext,
                                partialNextUrl = partialResp.next_url?.trim()?.takeIf { it.isNotEmpty() },
                                partialTriggered = true,
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Timber.w(t, "fusion pixiv search skipped for %s x %s", tagA, tagB)
                        PixivDualPageResult(emptyList(), null, null, partialTriggered = true)
                    }
                } ?: PixivDualPageResult(emptyList(), null, null, partialTriggered = true)
            }

            corpusJob.await() to pixivJob.await()
        }

        val mergedExact = LinkedHashMap<Long, Illust>()
        for (work in corpusResult.illusts + pixivResult.illusts) {
            mergedExact.putIfAbsent(work.id, work)
        }

        val sortedExact = mergedExact.values.sortedByDescending { it.total_bookmarks ?: 0 }
        val exactCount = sortedExact.size
        val nextCursor = FusionPaginationCursor(
            primaryTag = primaryTag,
            secondaryTag = secondaryTag,
            corpusNextCursor = corpusResult.nextCursor,
            corpusSkipAiParam = corpusResult.skipAiParam,
            pixivExactNextUrl = pixivResult.exactNextUrl,
            pixivPartialNextUrl = pixivResult.partialNextUrl,
            pixivPartialTriggered = pixivResult.partialTriggered,
        )

        if (exactCount >= 12 || nextCursor.hasMore) {
            return@withContext FusionFetchOutcome(
                illusts = sortedExact,
                exactMatchCount = exactCount,
                sourceKind = FusionSourceKind.EXACT_INTERSECTION,
                nextCursor = nextCursor.takeIf { it.hasMore },
                hasMore = nextCursor.hasMore,
            )
        }

        // Supplement sparse exhausted intersections with blended topic-updates so the user always sees rich art
        val supplement = withTimeoutOrNull(3_500L) {
            try {
                pixshaftApiProvider.get().corpusTopicUpdates(
                    CorpusTopicUpdatesQuery(
                        tags = listOf(tagA, tagB),
                        r18 = r18,
                        limit = 30,
                        excludeAi = excludeAi,
                    ),
                ).illusts
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
        }.orEmpty()

        val combined = ArrayList<Illust>(sortedExact.size + supplement.size)
        val seenIds = HashSet<Long>(sortedExact.size + supplement.size)
        for (work in sortedExact) {
            if (seenIds.add(work.id)) combined.add(work)
        }
        for (work in supplement) {
            if (work.id <= 0L || work.isUnavailable) continue
            if (!passesClientContentFilter(work, r18, excludeAi)) continue
            if (seenIds.add(work.id)) combined.add(work)
        }

        FusionFetchOutcome(
            illusts = combined,
            exactMatchCount = exactCount,
            sourceKind = if (exactCount > 0 && combined.size == exactCount) {
                FusionSourceKind.EXACT_INTERSECTION
            } else {
                FusionSourceKind.HYBRID_EXPANDED
            },
            nextCursor = null,
            hasMore = false,
        )
    }

    /**
     * Fetches the next page of Dual-Tag Fusion results by advancing both `corpusWorks` (`next_cursor`)
     * and Pixiv search (`next_url` + lazy `partial_match_for_tags` transition).
     */
    suspend fun fetchNextFusionPage(
        starA: ConstellationNode,
        starB: ConstellationNode,
        r18: Int,
        excludeAi: Boolean,
        cursor: FusionPaginationCursor,
        existingIds: Set<Long>,
    ): FusionFetchOutcome = withContext(Dispatchers.IO) {
        val tagA = starA.tag.trim()
        val tagB = starB.tag.trim()
        val keysA = buildTagMatchKeys(starA)
        val keysB = buildTagMatchKeys(starB)
        val seen = HashSet<Long>(existingIds)
        val added = ArrayList<Illust>(32)

        var cur = cursor
        repeat(2) {
            if (!cur.hasMore) return@repeat

            val (corpusPage, pixivPage) = coroutineScope {
                val corpusJob = async {
                    val token = cur.corpusNextCursor
                    if (token.isNullOrBlank()) {
                        CorpusDualPageResult(emptyList(), null, cur.corpusSkipAiParam)
                    } else {
                        fetchCorpusDualPage(
                            primaryTag = cur.primaryTag,
                            secondaryTag = cur.secondaryTag,
                            keysA = keysA,
                            keysB = keysB,
                            r18 = r18,
                            excludeAi = excludeAi,
                            cursor = token,
                            skipAiParam = cur.corpusSkipAiParam,
                        )
                    }
                }

                val pixivJob = async {
                    if (SessionManager.loggedInUid <= 0L) {
                        return@async PixivDualPageResult(emptyList(), null, null, partialTriggered = true)
                    }
                    when {
                        !cur.pixivExactNextUrl.isNullOrBlank() -> {
                            val resp = withTimeoutOrNull(5_500L) {
                                try {
                                    Client.appApi.getNextIllust(cur.pixivExactNextUrl!!)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Timber.w(t, "fusion pixiv exact next page failed")
                                    null
                                }
                            }
                            val items = resp?.list.orEmpty().filter { work ->
                                work.id > 0L && !work.isUnavailable && passesClientContentFilter(work, r18, excludeAi)
                            }
                            PixivDualPageResult(
                                illusts = items,
                                exactNextUrl = resp?.next_url?.trim()?.takeIf { it.isNotEmpty() },
                                partialNextUrl = cur.pixivPartialNextUrl,
                                partialTriggered = cur.pixivPartialTriggered,
                            )
                        }

                        !cur.pixivPartialNextUrl.isNullOrBlank() -> {
                            val resp = withTimeoutOrNull(5_500L) {
                                try {
                                    Client.appApi.getNextIllust(cur.pixivPartialNextUrl!!)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Timber.w(t, "fusion pixiv partial next page failed")
                                    null
                                }
                            }
                            val items = resp?.list.orEmpty().filter { work ->
                                work.id > 0L && !work.isUnavailable && passesClientContentFilter(work, r18, excludeAi)
                            }
                            PixivDualPageResult(
                                illusts = items,
                                exactNextUrl = null,
                                partialNextUrl = resp?.next_url?.trim()?.takeIf { it.isNotEmpty() },
                                partialTriggered = true,
                            )
                        }

                        !cur.pixivPartialTriggered -> {
                            val resp = withTimeoutOrNull(5_500L) {
                                try {
                                    Client.appApi.searchIllust(
                                        word = "$tagA $tagB",
                                        sort = "date_desc",
                                        startDate = null,
                                        endDate = null,
                                        searchTarget = "partial_match_for_tags",
                                        searchAiType = if (excludeAi) 1 else null,
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Timber.w(t, "fusion pixiv partial transition failed")
                                    null
                                }
                            }
                            val items = resp?.list.orEmpty().filter { work ->
                                work.id > 0L && !work.isUnavailable && passesClientContentFilter(work, r18, excludeAi)
                            }
                            PixivDualPageResult(
                                illusts = items,
                                exactNextUrl = null,
                                partialNextUrl = resp?.next_url?.trim()?.takeIf { it.isNotEmpty() },
                                partialTriggered = true,
                            )
                        }

                        else -> PixivDualPageResult(emptyList(), null, null, partialTriggered = true)
                    }
                }

                corpusJob.await() to pixivJob.await()
            }

            val batchNew = ArrayList<Illust>(corpusPage.illusts.size + pixivPage.illusts.size)
            for (work in corpusPage.illusts + pixivPage.illusts) {
                if (seen.add(work.id)) batchNew.add(work)
            }
            batchNew.sortByDescending { it.total_bookmarks ?: 0 }
            added.addAll(batchNew)

            cur = cur.copy(
                corpusNextCursor = corpusPage.nextCursor,
                corpusSkipAiParam = corpusPage.skipAiParam,
                pixivExactNextUrl = pixivPage.exactNextUrl,
                pixivPartialNextUrl = pixivPage.partialNextUrl,
                pixivPartialTriggered = pixivPage.partialTriggered,
            )
            if (added.size >= 10) return@repeat
        }

        FusionFetchOutcome(
            illusts = added,
            exactMatchCount = added.size,
            sourceKind = FusionSourceKind.EXACT_INTERSECTION,
            nextCursor = cur.takeIf { it.hasMore },
            hasMore = cur.hasMore,
        )
    }

    private suspend fun fetchRelatedCached(
        tag: String,
        r18: Int,
        limit: Int,
    ): TagRelatedResponse {
        val cacheKey = "${ConstellationTagNormalizer.canonicalKey(tag)}|$r18|$limit"
        synchronized(relatedCacheLock) {
            relatedCache[cacheKey]?.let { return it }
        }
        val resp = pixshaftApiProvider.get().tagRelated(tag = tag, r18 = r18, limit = limit)
        if (resp.ok && !resp.resolved_tag.isNullOrBlank()) {
            synchronized(relatedCacheLock) {
                relatedCache[cacheKey] = resp
                val resolvedKey = "${ConstellationTagNormalizer.canonicalKey(resp.resolved_tag)}|$r18|$limit"
                relatedCache[resolvedKey] = resp
            }
        }
        return resp
    }

    private fun passesClientContentFilter(work: Illust, maxRestrict: Int, excludeAi: Boolean): Boolean {
        if ((work.x_restrict ?: 0) > maxRestrict) return false
        if (excludeAi && IllustNovelFilter.isAiWork(work)) return false
        return try {
            !IllustNovelFilter.judge(work) && !IllustNovelFilter.shouldHideAi(work, excludeAi)
        } catch (_: Throwable) {
            true
        }
    }

    companion object {
        private const val PREFS_NAME = "tag_constellation_explorer_v1"
        private const val MAX_RELATED_CACHE_SIZE = 56
        private const val MAX_SATELLITES = 16
        private const val DAY_MS = 86_400_000L
        private const val THIRTY_DAYS_MS = 30L * DAY_MS

        internal fun buildTagMatchKeys(node: ConstellationNode): Set<String> {
            val out = HashSet<String>(4 + node.aliases.size)
            val main = ConstellationTagNormalizer.canonicalKey(node.tag)
            if (main.isNotEmpty()) out.add(main)
            val trans = ConstellationTagNormalizer.canonicalKey(node.translatedName)
            if (trans.isNotEmpty()) out.add(trans)
            node.aliases.forEach { alias ->
                val k = ConstellationTagNormalizer.canonicalKey(alias)
                if (k.isNotEmpty()) out.add(k)
            }
            return out
        }

        internal fun workMatchesTagKeys(work: Illust, keys: Set<String>): Boolean {
            if (keys.isEmpty()) return false
            val tags = work.tags ?: return false
            for (tag in tags) {
                val n = ConstellationTagNormalizer.canonicalKey(tag.name)
                if (n.isNotEmpty() && n in keys) return true
                val tr = ConstellationTagNormalizer.canonicalKey(tag.translated_name)
                if (tr.isNotEmpty() && tr in keys) return true
            }
            return false
        }

        internal fun extractTagsFromHistoryPayload(payload: String): List<Pair<String, String?>> {
            if (payload.isBlank() || !payload.contains("\"tags\"")) return emptyList()
            return try {
                JsonReader(StringReader(payload)).use { reader ->
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) return emptyList()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val field = reader.nextName()
                        if (field != "tags") {
                            reader.skipValue()
                            continue
                        }
                        if (reader.peek() != JsonToken.BEGIN_ARRAY) return emptyList()
                        val out = ArrayList<Pair<String, String?>>(12)
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (out.size >= 16 || reader.peek() != JsonToken.BEGIN_OBJECT) {
                                reader.skipValue()
                                continue
                            }
                            var name: String? = null
                            var trans: String? = null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "name" -> {
                                        if (reader.peek() == JsonToken.STRING) {
                                            name = reader.nextString().trim().takeIf { it.isNotEmpty() }
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    "translated_name" -> {
                                        if (reader.peek() == JsonToken.STRING) {
                                            trans = reader.nextString().trim().takeIf { it.isNotEmpty() }
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                            if (name != null) out.add(name to trans)
                        }
                        // Stop immediately once top-level "tags" finishes — skips meta_pages/caption entirely!
                        return out
                    }
                    emptyList()
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }

        private fun accumulateLocalCoOccurrence(
            keys: List<String>,
            coCounts: HashMap<String, HashMap<String, Int>>,
        ) {
            val capped = min(keys.size, 8)
            for (i in 0 until capped) {
                val a = keys[i]
                for (j in i + 1 until capped) {
                    val b = keys[j]
                    if (a == b) continue
                    val mapA = coCounts.getOrPut(a) { HashMap() }
                    mapA[b] = (mapA[b] ?: 0) + 1
                    val mapB = coCounts.getOrPut(b) { HashMap() }
                    mapB[a] = (mapB[a] ?: 0) + 1
                }
            }
        }
    }
}
