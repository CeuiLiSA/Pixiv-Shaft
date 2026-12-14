package ceui.pixiv.ui.artlist

import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.http.fromJson
import ceui.lisa.model.ListIllust
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.session.SessionManager
import ceui.pixiv.utils.fetchFullIllustDetail
import ceui.pixiv.utils.isFullDetail
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import retrofit2.Response
import java.io.IOException

internal class ArtlistGroupNotFoundException(message: String) : IOException(message)

object ArtlistRepository {
    private val errorGson = Gson()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    @androidx.annotation.VisibleForTesting
    internal var apiOverride: ArtlistApi? = null
    private val api get() = apiOverride ?: Client.artlists
    val r18: Int get() = if (Shaft.sSettings.isR18FilterTempEnable) 0 else 2

    internal fun checkAccount(uid: Long) {
        if (uid != SessionManager.loggedInUid) throw IOException(message(R.string.artlist_account_changed))
    }

    internal suspend fun <T : Any> call(uid: Long, write: Boolean = false, block: suspend () -> Response<T>): T {
        checkAccount(uid)
        if (write && uid <= 0) throw IOException(message(R.string.artlist_login_required))
        val response = try { block() } catch (e: CancellationException) { throw e }
        catch (e: IOException) { throw IOException(message(R.string.artlist_network_error), e) }
        checkAccount(uid)
        if (!response.isSuccessful) {
            throw buildHttpError(response)
        }
        val result = response.body() ?: throw IOException(message(R.string.artlist_network_error))
        if (write) changes.update { it + 1 }
        return result
    }

    suspend fun lists(
        uid: Long,
        scope: String,
        before: Long?,
        workId: Long?,
        authorUid: Long? = null,
        query: String? = null,
        groupId: Long? = null,
        rating: String? = null,
        sort: String? = null,
        offset: Int? = null,
    ) = call(uid) {
        api.lists(
            scope = scope,
            before = before,
            r18 = r18,
            contains = workId,
            author = authorUid,
            q = query?.trim()?.takeIf { it.isNotEmpty() },
            groupId = groupId,
            rating = rating?.takeIf { it != "all" },
            sort = sort?.takeIf { it.isNotBlank() && (it != "recent" || !query.isNullOrBlank()) },
            offset = offset,
        )
    }

    /**
     * Fetches the current user's personal artlist groups and SFW/NSFW counts.
     * Degrades cleanly to an empty response when talking to a pre-groups backend.
     */
    suspend fun groups(uid: Long, scope: String = "all"): ArtlistGroupsResponse {
        checkAccount(uid)
        if (uid <= 0L) return ArtlistGroupsResponse()
        val response = try {
            api.groups(scope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw IOException(message(R.string.artlist_network_error), e)
        }
        checkAccount(uid)
        if (response.isSuccessful) {
            return response.body() ?: ArtlistGroupsResponse()
        }
        val code = response.errorCode()
        if (response.code() == 404 || (response.code() == 400 && code == "invalid_parameter")) {
            return ArtlistGroupsResponse()
        }
        throw buildHttpError(response, code)
    }

    suspend fun createGroup(uid: Long, name: String, isNsfw: Boolean): ArtlistGroup =
        call(uid, true) { api.createGroup(uid, ArtlistGroupCreate(name = name, isNsfw = isNsfw)) }

    suspend fun updateGroup(
        uid: Long,
        groupId: Long,
        name: String? = null,
        isNsfw: Boolean? = null,
        sortOrder: Int? = null,
    ): ArtlistGroup = call(uid, true) {
        api.updateGroup(groupId, uid, ArtlistGroupEdit(name = name, isNsfw = isNsfw, sortOrder = sortOrder))
    }

    suspend fun deleteGroup(uid: Long, groupId: Long) =
        call(uid, true) { api.deleteGroup(groupId, uid) }

    suspend fun assignGroup(uid: Long, listId: Long, groupId: Long?): Artlist =
        call(uid, true) { api.assignGroup(listId, uid, r18, ArtlistGroupAssign(groupId = groupId ?: 0L)) }

    /**
     * Fetches the multi-lane discovery showcase payload from `GET /v1/artlists/discover`.
     * Falls back to legacy `/v1/artlists` scopes when the backend has no discover route.
     */
    suspend fun discover(
        uid: Long,
        limit: Int = 8,
        apiClient: ArtlistApi? = null,
        maxR18: Int = r18,
    ): ArtlistDiscoverResponse {
        require(limit in 1..20)
        val target = apiOverride ?: apiClient ?: api
        checkAccount(uid)
        val response = try {
            target.discover(maxR18, limit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw IOException(message(R.string.artlist_network_error), e)
        }
        checkAccount(uid)
        if (response.isSuccessful) {
            val showcase = response.body() ?: throw IOException(message(R.string.artlist_network_error))
            return showcase.copy(
                featured = showcase.featured.mapNotNull { it.withDiscoverCover(maxR18) },
                recommended = showcase.recommended.mapNotNull { it.withDiscoverCover(maxR18) },
                fresh = showcase.fresh.mapNotNull { it.withDiscoverCover(maxR18) },
            )
        }
        // Pre-discover backends route `/v1/artlists/discover` into `/v1/artlists/:id` (id = NaN -> 400)
        // or return 404; transparently fall back to legacy `/v1/artlists` scopes in both cases.
        val code = response.errorCode()
        if (response.code() != 404 && !(response.code() == 400 && code == "invalid_parameter")) {
            throw buildHttpError(response, code)
        }
        val visible = call(uid) { target.lists("all", null, maxR18, null, null) }.items
            .mapNotNull { it.withDiscoverCover(maxR18) }
        val featured = visible
            .sortedWith(compareByDescending<Artlist> { it.saveCount }.thenByDescending { it.workCount }.thenByDescending { it.id })
            .take(limit)
            .map { item ->
                val reason = if (item.saveCount >= 3) "trending" else "curated"
                item.copy(highlightReason = item.highlightReason ?: reason)
            }
        val fresh = visible
            .sortedWith(compareByDescending<Artlist> { if (it.updatedAt > 0L) it.updatedAt else it.createdAt }.thenByDescending { it.id })
            .take(limit)
            .map { item -> item.copy(highlightReason = item.highlightReason ?: "fresh") }
        val recommended = if (uid > 0L) {
            try {
                call(uid) { target.lists("recommended", null, maxR18, null, null) }.items
                    .mapNotNull { it.withDiscoverCover(maxR18) }
                    .take(limit)
                    .map { item ->
                        val reason = when {
                            item.overlapCount > 0 -> "overlap"
                            item.saveCount >= 2 -> "trending"
                            else -> "curated"
                        }
                        item.copy(highlightReason = item.highlightReason ?: reason)
                    }
            } catch (e: IOException) {
                checkAccount(uid)
                emptyList()
            }
        } else {
            emptyList()
        }
        return ArtlistDiscoverResponse(
            featured = featured,
            recommended = recommended,
            fresh = fresh,
        )
    }

    private fun Response<*>.errorCode(): String? = runCatching {
        errorBody()
            ?.fromJson(errorGson, JsonObject::class.java)
            ?.get("error")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
    }.getOrNull()

    private fun buildHttpError(response: Response<*>, code: String? = response.errorCode()): IOException {
        if (code == "artlist_group_not_found") {
            return ArtlistGroupNotFoundException(message(R.string.artlist_not_found))
        }
        val resource = when {
            code == "uid_forbidden" -> R.string.artlist_account_changed
            response.code() == 401 -> R.string.artlist_login_required
            response.code() == 403 -> R.string.artlist_forbidden
            response.code() == 404 -> R.string.artlist_not_found
            response.code() == 429 -> R.string.artlist_busy_error
            code == "artlist_group_duplicate" -> R.string.artlist_group_duplicate_error
            code == "artlist_group_limit" -> R.string.artlist_group_limit_error
            code == "artlist_limit" || code == "artlist_work_limit" -> R.string.artlist_limit_error
            code == "artlist_work_unavailable" -> R.string.artlist_work_unavailable
            code == "invalid_cover_media" -> R.string.artlist_cover_invalid
            response.code() == 400 -> R.string.artlist_invalid_error
            else -> R.string.artlist_network_error
        }
        return IOException(message(resource))
    }
    suspend fun userLists(uid: Long, authorUid: Long, before: Long?) =
        call(uid) { api.lists("user", before, r18, null, authorUid) }
    suspend fun byWork(uid: Long, workId: Long, limit: Int = 6) =
        call(uid) { api.byWork(workId, limit, r18) }
    suspend fun workCommunity(
        uid: Long,
        workId: Long,
        objectType: String = "illust",
        artlistLimit: Int = 6,
        plazaLimit: Int = 3,
    ) = call(uid) { api.workCommunity(workId, objectType, artlistLimit, plazaLimit, r18) }
    suspend fun related(uid: Long, id: Long, limit: Int = 6) =
        call(uid) { api.related(id, limit, r18) }
    suspend fun detail(uid: Long, id: Long) = call(uid) { api.detail(id, r18) }
    suspend fun works(
        uid: Long,
        id: Long,
        cursor: String?,
        artist: Long? = null,
        type: String? = null,
        tag: String? = null,
    ): ListIllust = if (cursor == null) {
        call(uid) { api.works(id, r18, artist, type, tag) }
    } else {
        require(pageListId(cursor) == id) { "Invalid artlist cursor" }
        nextWorks(cursor, uid)
    }

    /** Only these URLs may use first-party credentials; never replay them through Pixiv OAuth. */
    fun pageListId(url: String): Long? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" || parsed.host != "pixshaft.com" || parsed.port != 443 ||
            parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null) return null
        val match = Regex("/v1/artlists/([1-9][0-9]*)/works").matchEntire(parsed.encodedPath) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    suspend fun nextWorks(url: String, uid: Long = SessionManager.loggedInUid): ListIllust {
        require(pageListId(url) != null) { "Invalid artlist cursor" }
        return call(uid) { api.nextWorks(url) }
    }

    suspend fun create(uid: Long, body: ArtlistCreate) = call(uid, true) { api.create(uid, body) }
    suspend fun edit(uid: Long, id: Long, body: ArtlistEdit) = call(uid, true) { api.edit(id, uid, r18, body) }
    suspend fun workIds(uid: Long, id: Long): Set<Long>? {
        checkAccount(uid)
        val response = try {
            api.workIds(id, r18)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return null
        }
        checkAccount(uid)
        return if (response.isSuccessful) {
            response.body()?.workIds?.toSet()
        } else {
            null
        }
    }

    suspend fun add(uid: Long, id: Long, illust: Illust): Artlist {
        checkAccount(uid)
        // The picker passes a small Bundle; restore all page URLs before publishing the work.
        val full = if (illust.isFullDetail()) illust else fetchFullIllustDetail(illust.id, toUpdate = false)
            ?: throw IOException(message(R.string.artlist_work_unavailable))
        return call(uid, true) { api.add(id, uid, r18, ArtlistAdd(full)) }
    }

    /**
     * Adds up to 50 works to an artlist in a single atomic transaction via `POST /v1/artlists/:id/works/batch`.
     * Gracefully falls back to sequential `add()` calls if the backend has not been upgraded yet.
     */
    suspend fun addBatch(uid: Long, id: Long, illusts: List<Illust>): ArtlistBatchAddResponse {
        require(illusts.isNotEmpty())
        checkAccount(uid)
        if (uid <= 0L) throw IOException(message(R.string.artlist_login_required))
        val prepared = ArrayList<Illust>(illusts.size)
        val unavailable = ArrayList<Long>()
        for (item in illusts) {
            checkAccount(uid)
            if ((item.restrict ?: 0) != 0 || item.isUnavailable) {
                unavailable.add(item.id)
                continue
            }
            val full = if (item.isFullDetail()) {
                item
            } else {
                fetchFullIllustDetail(item.id, toUpdate = false)
            }
            if (full == null || (full.restrict ?: 0) != 0 || full.isUnavailable) {
                unavailable.add(item.id)
            } else {
                prepared.add(full)
            }
        }
        if (prepared.isEmpty()) {
            val current = detail(uid, id)
            return ArtlistBatchAddResponse(
                artlist = current,
                addedCount = 0,
                skippedCount = 0,
                unavailableCount = unavailable.size,
                unavailableIds = unavailable,
            )
        }
        val batchResult = submitPreparedBatch(uid, id, prepared)
        return batchResult.copy(
            unavailableCount = batchResult.unavailableCount + unavailable.size,
            unavailableIds = batchResult.unavailableIds + unavailable,
        )
    }

    private suspend fun submitPreparedBatch(
        uid: Long,
        id: Long,
        prepared: List<Illust>,
    ): ArtlistBatchAddResponse {
        val response = try {
            api.addBatch(id, uid, r18, ArtlistBatchAddRequest(prepared))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw IOException(message(R.string.artlist_network_error), e)
        }
        checkAccount(uid)
        if (response.isSuccessful) {
            val body = response.body() ?: throw IOException(message(R.string.artlist_network_error))
            if (body.addedCount > 0) changes.update { it + 1 }
            return body
        }
        // Large multi-page manga batches can exceed the server's 2MB bodyLimit (HTTP 413);
        // bisect transparently so every valid work still lands cleanly.
        if (response.code() == 413 && prepared.size > 1) {
            val mid = prepared.size / 2
            val first = submitPreparedBatch(uid, id, prepared.subList(0, mid))
            if (first.limitReached) return first
            val second = submitPreparedBatch(uid, id, prepared.subList(mid, prepared.size))
            return ArtlistBatchAddResponse(
                artlist = second.artlist,
                addedCount = first.addedCount + second.addedCount,
                skippedCount = first.skippedCount + second.skippedCount,
                unavailableCount = first.unavailableCount + second.unavailableCount,
                limitReached = first.limitReached || second.limitReached,
                addedIds = first.addedIds + second.addedIds,
                skippedIds = first.skippedIds + second.skippedIds,
                unavailableIds = first.unavailableIds + second.unavailableIds,
            )
        }
        val code = response.errorCode()
        if (response.code() != 404) {
            throw buildHttpError(response, code)
        }
        // Fallback for pre-batch backends: add one by one.
        var latestArtlist: Artlist? = null
        val addedIds = ArrayList<Long>(prepared.size)
        val unavailable = ArrayList<Long>()
        var limitReached = false
        for ((index, work) in prepared.withIndex()) {
            if (index > 0) kotlinx.coroutines.delay(1100L)
            try {
                latestArtlist = call(uid, true) { api.add(id, uid, r18, ArtlistAdd(work)) }
                addedIds.add(work.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (e.message == message(R.string.artlist_work_unavailable)) {
                    unavailable.add(work.id)
                } else if (e.message == message(R.string.artlist_limit_error)) {
                    limitReached = true
                    break
                } else {
                    throw e
                }
            }
        }
        val resolved = latestArtlist ?: detail(uid, id)
        return ArtlistBatchAddResponse(
            artlist = resolved,
            addedCount = addedIds.size,
            skippedCount = 0,
            unavailableCount = unavailable.size,
            limitReached = limitReached,
            addedIds = addedIds,
            unavailableIds = unavailable,
        )
    }
    suspend fun remove(uid: Long, id: Long, workId: Long) = call(uid, true) { api.remove(id, workId, uid, r18) }
    suspend fun save(uid: Long, id: Long, saved: Boolean, apiClient: ArtlistApi? = null) = call(uid, true) {
        val target = apiOverride ?: apiClient ?: api
        if (saved) {
            val user = SessionManager.loggedInUser
            val actor = ArtlistSaveActor(
                actorName = user?.name?.takeIf { it.isNotBlank() },
                actorAvatarUrl = user?.profile_image_urls?.medium?.takeIf { it.isNotBlank() },
            )
            target.save(id, uid, r18, actor)
        } else {
            target.unsave(id, uid, r18)
        }
    }
    suspend fun delete(uid: Long, id: Long) = call(uid, true) { api.delete(id, uid) }
    private fun message(id: Int) = Shaft.getContext().getString(id)
}

/** A discovery card needs an artwork that can also be shown in its detail gallery. */
private fun Artlist.withDiscoverCover(maxR18: Int): Artlist? {
    if (workCount <= 0) return null
    val visibleCover = (sequenceOf(cover).filterNotNull() + previewWorks.orEmpty())
        .firstOrNull { work ->
            (maxR18 > 0 || !IllustNovelFilter.hitsR18Filter(work)) &&
                safeDiscoverWorkUrl(work) != null &&
                !IllustNovelFilter.judgeTag(work)
        } ?: return null
    return if (visibleCover == cover) this else copy(cover = visibleCover)
}

internal fun safeDiscoverWorkUrl(work: Illust?): String? {
    if (work == null || work.isUnavailable || IllustNovelFilter.judgeR18Filter(work) ||
        IllustNovelFilter.judgeID(work) || IllustNovelFilter.judgeUserID(work)
    ) return null
    return work.image_urls?.let { it.medium?.takeIf(String::isNotBlank) ?: it.square_medium }
        ?.takeIf(String::isNotBlank)
}
