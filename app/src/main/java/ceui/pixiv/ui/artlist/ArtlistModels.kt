package ceui.pixiv.ui.artlist

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.community.UserCommunitySummary
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.plaza.PlazaCommentSummary
import ceui.pixiv.plaza.PlazaMessage
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.ui.CommentThreadExpansion
import ceui.pixiv.plaza.ui.CommunityCommentStore
import ceui.pixiv.plaza.ui.PlazaRepository
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.MediaObject
import ceui.pixiv.shaftapi.MediaUploadException
import ceui.pixiv.shaftapi.MediaUploadResume
import ceui.pixiv.shaftapi.MediaUploader
import ceui.pixiv.ui.common.CursorPage
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.canLoadNextPage
import ceui.pixiv.ui.common.fetchCursorBatch
import ceui.pixiv.ui.common.withMirroredBookmarks
import com.google.gson.Gson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException

internal data class ArtlistCardItem(val list: Artlist) : FeedItem { override val feedKey: Any = list.id }
internal data class ArtlistHeaderItem(val list: Artlist) : FeedItem { override val feedKey: Any = "artlist_header" }
internal data class ArtlistWorksHeaderItem(val list: Artlist) : FeedItem { override val feedKey: Any = "artlist_works_header" }
internal data class ArtlistOverviewItem(
    val list: Artlist,
    val insights: ArtlistDetailInsights,
    val ownerAvatarUrl: String?,
    val ownerCommunity: UserCommunitySummary?,
    val followingOwner: Boolean?,
    val followBusy: Boolean,
) : FeedItem {
    override val feedKey: Any = "artlist_overview"
}
internal data class ArtlistEmptyItem(
    val message: String,
    val canResetFilter: Boolean = false,
    val showQuickAdd: Boolean = false,
) : FeedItem {
    override val feedKey: Any = "artlist_empty"
}
internal data class ArtlistRelatedItem(val listId: Long, val lists: List<Artlist>) : FeedItem {
    override val feedKey: Any = "artlist_related"
}
internal data class ArtlistCommentsHeaderItem(val totalCount: Int) : FeedItem {
    override val feedKey: Any = "artlist_comments_header"
}
internal data class ArtlistCommentThreadItem(
    val comment: PlazaPost,
    val targetOwnerUid: Long,
    val expansion: CommentThreadExpansion?,
    val busyIds: Set<Long>,
) : FeedItem {
    override val feedKey: Any = "artlist_comment_${comment.id}"
}
internal data class ArtlistCommentsStateItem(
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val empty: Boolean = false,
    val error: PlazaMessage? = null,
    val hasItems: Boolean = false,
) : FeedItem {
    override val feedKey: Any = "artlist_comments_state"
}
internal data class ArtlistFilterStateItem(
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val hasItems: Boolean = false,
) : FeedItem {
    override val feedKey: Any = "artlist_filter_state"
}
internal data class ArtlistWorkFilterKey(
    val listId: Long,
    val viewerUid: Long,
    val typeFilter: ArtlistWorkTypeFilter,
    val selectedTag: String?,
    val selectedArtistId: Long?,
    val refreshGeneration: Int = 0,
)
internal data class ArtlistFilteredWorksState(
    val key: ArtlistWorkFilterKey? = null,
    val items: List<IllustFeedItem> = emptyList(),
    val nextUrl: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
)
internal data class ArtlistNotice(val message: String? = null, val finish: Boolean = false)
internal data class ArtlistBatchProgress(val completed: Int, val total: Int, val name: String, val error: String? = null)

/** Survives rotation; requests capture the initiating uid, never a Fragment or a view. */
internal class ArtlistModel(private val saved: SavedStateHandle) : ViewModel() {
    val listId: Long = saved[ArtlistNavigation.ID] ?: 0L
    val work: Illust? = saved.get<String>(ArtlistNavigation.WORK)?.let { Gson().fromJson(it, Illust::class.java) }
    private val workIds: LongArray? = saved[ArtlistNavigation.WORK_IDS]
    val picking: Boolean get() = work != null || workIds != null
    val batchPicking: Boolean get() = workIds != null
    var scope: String
        get() = if (picking) "mine" else saved[ArtlistNavigation.SCOPE] ?: "all"
        set(value) { saved[ArtlistNavigation.SCOPE] = value }
    private val mutableSearchActive = MutableStateFlow(
        !picking && saved.get<Boolean>("list_search_active") ?: (saved.get<Boolean>(ArtlistNavigation.START_SEARCH) == true),
    )
    val searchActive = mutableSearchActive.asStateFlow()
    private val mutableSearchQuery = MutableStateFlow(saved.get<String>("list_search_query") ?: "")
    val searchQuery = mutableSearchQuery.asStateFlow()
    private val mutableRatingFilter = MutableStateFlow(saved.get<String>("list_rating_filter") ?: "all")
    val ratingFilter = mutableRatingFilter.asStateFlow()
    private val mutableSortOrder = MutableStateFlow(saved.get<String>("list_sort_order") ?: "recent")
    val sortOrder = mutableSortOrder.asStateFlow()
    private val mutableSelectedGroupId = MutableStateFlow<Long?>(
        saved.get<Long>("list_selected_group_id")?.takeIf { it >= 0L },
    )
    val selectedGroupId = mutableSelectedGroupId.asStateFlow()
    private val mutableGroups = MutableStateFlow(ArtlistGroupsResponse())
    val groups = mutableGroups.asStateFlow()
    private val mutableGroupsLoading = MutableStateFlow(false)
    val groupsLoading = mutableGroupsLoading.asStateFlow()
    private val mutableSearchTotalCount = MutableStateFlow<Int?>(null)
    val searchTotalCount = mutableSearchTotalCount.asStateFlow()
    private var groupsJob: Job? = null
    private var lastGroupsKey: Triple<Long, String, Long>? = null

    fun setSearchActive(active: Boolean) {
        val next = !picking && active
        if (mutableSearchActive.value == next) return
        mutableSearchActive.value = next
        saved["list_search_active"] = next
        if (!next) {
            setSearchQuery("")
            mutableSearchTotalCount.value = null
            if (mutableSortOrder.value == "relevance") {
                setSortOrder("recent")
            }
        } else if (mutableSortOrder.value == "recent" && mutableSearchQuery.value.isNotBlank()) {
            setSortOrder("relevance")
        }
    }

    fun setSearchQuery(query: String) {
        if (mutableSearchQuery.value == query) return
        mutableSearchQuery.value = query
        saved["list_search_query"] = query
        if (query.isBlank()) {
            mutableSearchTotalCount.value = null
        }
    }

    fun setRatingFilter(rating: String) {
        val normalized = if (rating in listOf("all", "sfw", "nsfw")) rating else "all"
        if (mutableRatingFilter.value == normalized) return
        mutableRatingFilter.value = normalized
        saved["list_rating_filter"] = normalized
    }

    fun setSortOrder(sort: String) {
        val normalized = if (sort in listOf("recent", "popular", "updated", "relevance")) sort else "recent"
        if (mutableSortOrder.value == normalized) return
        mutableSortOrder.value = normalized
        saved["list_sort_order"] = normalized
    }

    fun setSelectedGroupId(groupId: Long?) {
        if (mutableSelectedGroupId.value == groupId) return
        mutableSelectedGroupId.value = groupId
        saved["list_selected_group_id"] = groupId ?: -1L
    }

    fun resetListFilters() {
        setRatingFilter("all")
        setSelectedGroupId(null)
        if (!mutableSearchActive.value) {
            setSortOrder("recent")
        }
    }

    fun hasActiveListFilter(): Boolean =
        mutableRatingFilter.value != "all" || mutableSelectedGroupId.value != null

    fun loadGroups(force: Boolean = false) {
        val uid = SessionManager.loggedInUid
        if (uid <= 0L) {
            mutableGroups.value = ArtlistGroupsResponse()
            lastGroupsKey = null
            return
        }
        val effectiveScope = when (scope) {
            "mine", "saved" -> scope
            else -> "all"
        }
        val key = Triple(uid, effectiveScope, ArtlistRepository.revision.value)
        if (!force && lastGroupsKey == key) return
        groupsJob?.cancel()
        mutableGroupsLoading.value = true
        groupsJob = viewModelScope.launch {
            try {
                val res = ArtlistRepository.groups(uid, effectiveScope)
                if (SessionManager.loggedInUid == uid) {
                    lastGroupsKey = key
                    mutableGroups.value = res
                    val activeGid = mutableSelectedGroupId.value
                    if (activeGid != null && activeGid > 0L && res.groups.none { it.id == activeGid }) {
                        setSelectedGroupId(null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep previous cached groups on transient network failure.
            } finally {
                mutableGroupsLoading.value = false
            }
        }
    }

    fun createGroup(name: String, isNsfw: Boolean, onDone: ((ArtlistGroup) -> Unit)? = null, onError: ((String) -> Unit)? = null) {
        val uid = account
        if (uid <= 0L) {
            onError?.invoke(Shaft.getContext().getString(R.string.artlist_login_required))
            return
        }
        viewModelScope.launch {
            try {
                val created = ArtlistRepository.createGroup(uid, name, isNsfw)
                loadGroups(force = true)
                onDone?.invoke(created)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError?.invoke(e.message ?: Shaft.getContext().getString(R.string.artlist_network_error))
            }
        }
    }

    fun createStarterGroups(sfwName: String, nsfwName: String, onDone: (() -> Unit)? = null, onError: ((String) -> Unit)? = null) {
        val uid = account
        if (uid <= 0L) {
            onError?.invoke(Shaft.getContext().getString(R.string.artlist_login_required))
            return
        }
        viewModelScope.launch {
            try {
                val existingNames = mutableGroups.value.groups.mapTo(HashSet()) { it.name.lowercase() }
                if (sfwName.lowercase() !in existingNames) {
                    ArtlistRepository.createGroup(uid, sfwName, isNsfw = false)
                }
                if (nsfwName.lowercase() !in existingNames) {
                    ArtlistRepository.createGroup(uid, nsfwName, isNsfw = true)
                }
                loadGroups(force = true)
                onDone?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError?.invoke(e.message ?: Shaft.getContext().getString(R.string.artlist_network_error))
            }
        }
    }

    fun updateGroup(groupId: Long, name: String, isNsfw: Boolean, onDone: ((ArtlistGroup) -> Unit)? = null, onError: ((String) -> Unit)? = null) {
        val uid = account
        if (uid <= 0L) return
        viewModelScope.launch {
            try {
                val updated = ArtlistRepository.updateGroup(uid, groupId, name = name, isNsfw = isNsfw)
                loadGroups(force = true)
                onDone?.invoke(updated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError?.invoke(e.message ?: Shaft.getContext().getString(R.string.artlist_network_error))
            }
        }
    }

    fun deleteGroup(groupId: Long, onDone: (() -> Unit)? = null, onError: ((String) -> Unit)? = null) {
        val uid = account
        if (uid <= 0L) return
        viewModelScope.launch {
            try {
                ArtlistRepository.deleteGroup(uid, groupId)
                if (mutableSelectedGroupId.value == groupId) {
                    setSelectedGroupId(null)
                }
                loadGroups(force = true)
                onDone?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError?.invoke(e.message ?: Shaft.getContext().getString(R.string.artlist_network_error))
            }
        }
    }

    fun assignGroupInList(list: Artlist, groupId: Long?, onDone: ((Artlist) -> Unit)? = null) {
        val uid = account
        if (uid <= 0L) return
        viewModelScope.launch {
            try {
                val raw = ArtlistRepository.assignGroup(uid, list.id, groupId)
                val merged = withContext(computeDispatcher) { raw.withFilteredCover() }
                loadGroups(force = true)
                if (account == uid && SessionManager.loggedInUid == uid) {
                    mutableQuickSaved.update { it + (merged.id to merged) }
                }
                val ctx = Shaft.getContext()
                val msg = if (merged.groupName != null) {
                    ctx.getString(R.string.artlist_group_assign_done, merged.groupName)
                } else {
                    ctx.getString(R.string.artlist_group_unassign_done)
                }
                mutableNotice.value = ArtlistNotice(msg)
                onDone?.invoke(merged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableNotice.value = ArtlistNotice(
                    e.message ?: Shaft.getContext().getString(R.string.artlist_network_error),
                )
            }
        }
    }
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val mutableSavingIds = MutableStateFlow<Set<Long>>(emptySet())
    val savingIds = mutableSavingIds.asStateFlow()
    private val mutableQuickSaved = MutableStateFlow<Map<Long, Artlist>>(emptyMap())
    val quickSaved = mutableQuickSaved.asStateFlow()
    private val mutableNotice = MutableStateFlow<ArtlistNotice?>(null)
    val notice = mutableNotice.asStateFlow()
    private val mutableBatchProgress = MutableStateFlow(workIds?.let { ids ->
        saved.get<String>("batch_name")?.let { name ->
            ArtlistBatchProgress(saved["batch_completed"] ?: 0, ids.size, name)
        }
    })
    val batchProgress = mutableBatchProgress.asStateFlow()

    private val mutableActiveTab = MutableStateFlow(
        ArtlistDetailTab.fromKey(saved.get<String>("detail_tab") ?: saved.get<String>(ArtlistNavigation.TAB)),
    )
    val activeTab = mutableActiveTab.asStateFlow()
    private val mutableTypeFilter = MutableStateFlow(ArtlistWorkTypeFilter.fromKey(saved["detail_type_filter"]))
    val typeFilter = mutableTypeFilter.asStateFlow()
    private val mutableSelectedTag = MutableStateFlow(saved.get<String>("detail_selected_tag"))
    val selectedTag = mutableSelectedTag.asStateFlow()
    private val mutableSelectedArtistId = MutableStateFlow(saved.get<Long>("detail_selected_artist_id")?.takeIf { it > 0L })
    val selectedArtistId = mutableSelectedArtistId.asStateFlow()
    private val mutableDescriptionExpanded = MutableStateFlow(saved.get<Boolean>("detail_desc_expanded") == true)
    val descriptionExpanded = mutableDescriptionExpanded.asStateFlow()

    private val mutableOwnerCommunity = MutableStateFlow<UserCommunitySummary?>(null)
    val ownerCommunity = mutableOwnerCommunity.asStateFlow()
    private val mutableOwnerAvatarUrl = MutableStateFlow<String?>(null)
    val ownerAvatarUrl = mutableOwnerAvatarUrl.asStateFlow()
    private val mutableRelatedLists = MutableStateFlow<List<Artlist>>(emptyList())
    val relatedLists = mutableRelatedLists.asStateFlow()
    private val mutableCommentCount = MutableStateFlow(0)
    val commentCount = mutableCommentCount.asStateFlow()
    private val mutableFilteredWorks = MutableStateFlow(ArtlistFilteredWorksState())
    val filteredWorks = mutableFilteredWorks.asStateFlow()

    val commentsStore: CommunityCommentStore = CommunityCommentStore(
        scope = viewModelScope,
        targetType = "artlist",
        targetId = listId,
    )

    var commentDraft: String
        get() = saved["detail_comment_draft"] ?: ""
        set(value) {
            saved["detail_comment_draft"] = value
        }

    private var enrichmentKey: Triple<Long, Long, Long>? = null
    private var enrichmentJob: Job? = null
    private var commentSummaryJob: Job? = null
    private var relatedKey: Pair<Long, Long>? = null
    private var relatedJob: Job? = null
    private var relatedFailed: Boolean = false
    private var filteredWorksJob: Job? = null

    @VisibleForTesting
    internal var isLiteOverride: Boolean? = null

    @VisibleForTesting
    internal var computeDispatcher: CoroutineDispatcher = Dispatchers.Default

    @VisibleForTesting
    internal var userProfileFetcher: suspend (Long) -> User? = { uid ->
        Client.appApi.getUserProfile(uid).user
    }

    @VisibleForTesting
    internal var commentSummaryFetcher: suspend (Long) -> PlazaCommentSummary = { id ->
        PlazaRepository.api.commentSummary("artlist", id)
    }

    fun setActiveTab(tab: ArtlistDetailTab) {
        if (mutableActiveTab.value == tab) return
        mutableActiveTab.value = tab
        saved["detail_tab"] = tab.key
        if (tab == ArtlistDetailTab.COMMENTS) {
            commentSummaryJob?.cancel()
            commentSummaryJob = null
        }
    }

    fun setTypeFilter(filter: ArtlistWorkTypeFilter) {
        if (mutableTypeFilter.value == filter) return
        mutableTypeFilter.value = filter
        saved["detail_type_filter"] = filter.key
    }

    fun toggleTagFilter(tag: String) {
        val next = if (mutableSelectedTag.value.equals(tag, ignoreCase = true)) null else tag
        mutableSelectedTag.value = next
        saved["detail_selected_tag"] = next
    }

    fun selectTagAndShowWorks(tag: String) {
        mutableSelectedTag.value = tag
        saved["detail_selected_tag"] = tag
        setActiveTab(ArtlistDetailTab.WORKS)
    }

    fun toggleArtistFilter(artistId: Long) {
        val next = if (mutableSelectedArtistId.value == artistId) null else artistId
        mutableSelectedArtistId.value = next
        saved["detail_selected_artist_id"] = next ?: 0L
    }

    fun selectArtistAndShowWorks(artistId: Long) {
        mutableSelectedArtistId.value = artistId
        saved["detail_selected_artist_id"] = artistId
        setActiveTab(ArtlistDetailTab.WORKS)
    }

    fun clearFilters() {
        mutableTypeFilter.value = ArtlistWorkTypeFilter.ALL
        saved["detail_type_filter"] = ArtlistWorkTypeFilter.ALL.key
        mutableSelectedTag.value = null
        saved["detail_selected_tag"] = null
        mutableSelectedArtistId.value = null
        saved["detail_selected_artist_id"] = 0L
        clearFilteredWorksState()
    }

    fun hasActiveFilter(): Boolean =
        mutableTypeFilter.value != ArtlistWorkTypeFilter.ALL ||
            !mutableSelectedTag.value.isNullOrBlank() ||
            mutableSelectedArtistId.value != null

    fun currentFilterKey(
        targetListId: Long = listId,
        refreshGeneration: Int = 0,
    ): ArtlistWorkFilterKey? {
        if (!hasActiveFilter() || targetListId <= 0L) return null
        return ArtlistWorkFilterKey(
            listId = targetListId,
            viewerUid = SessionManager.loggedInUid,
            typeFilter = mutableTypeFilter.value,
            selectedTag = mutableSelectedTag.value?.trim()?.takeIf { it.isNotEmpty() },
            selectedArtistId = mutableSelectedArtistId.value,
            refreshGeneration = refreshGeneration,
        )
    }

    fun clearFilteredWorksState() {
        filteredWorksJob?.cancel()
        filteredWorksJob = null
        if (mutableFilteredWorks.value != ArtlistFilteredWorksState()) {
            mutableFilteredWorks.value = ArtlistFilteredWorksState()
        }
    }

    /**
     * Loads full server-filtered results when the artlist has more pages not yet loaded locally.
     * Single-page or already-fully-loaded artlists filter instantaneously in memory with 0 requests.
     */
    fun syncFilteredWorks(
        list: Artlist?,
        unfilteredReachedEnd: Boolean,
        refreshGeneration: Int = 0,
        force: Boolean = false,
    ) {
        if (list == null || !hasActiveFilter() || list.insights == null || unfilteredReachedEnd) {
            clearFilteredWorksState()
            return
        }
        val key = currentFilterKey(list.id, refreshGeneration) ?: run {
            clearFilteredWorksState()
            return
        }
        val cur = mutableFilteredWorks.value
        if (!force && cur.key == key && (cur.loading || cur.error == null)) {
            return
        }
        filteredWorksJob?.cancel()
        mutableFilteredWorks.value = ArtlistFilteredWorksState(key = key, loading = true)
        filteredWorksJob = viewModelScope.launch {
            try {
                val batch = fetchCursorBatch(
                    cursor = null,
                    minItems = 1,
                    // 首次拉取也计数，保持原来「首页 + 最多 MAX_FILTER_EMPTY_PAGE_HOPS 次续拉」的上界。
                    maxPages = MAX_FILTER_EMPTY_PAGE_HOPS + 1,
                ) { cursor ->
                    // 首页带筛选条件，续页只认游标。
                    val page = ArtlistRepository.works(
                        uid = key.viewerUid,
                        id = key.listId,
                        cursor = cursor,
                        artist = key.selectedArtistId.takeIf { cursor == null },
                        type = key.typeFilter.apiParam.takeIf { cursor == null },
                        tag = key.selectedTag.takeIf { cursor == null },
                    )
                    val items = withContext(computeDispatcher) {
                        page.illusts.orEmpty().mapNotNull { it.toArtlistFeedItem() }
                    }.withMirroredBookmarks().filterIsInstance<IllustFeedItem>().distinctBy { it.illust.id }
                    CursorPage(items, page.nextUrl)
                }
                val items = batch.items
                val nextUrl = batch.nextCursor
                ArtlistRepository.checkAccount(key.viewerUid)
                if (currentFilterKey(key.listId, key.refreshGeneration) == key) {
                    mutableFilteredWorks.value = ArtlistFilteredWorksState(
                        key = key,
                        items = items,
                        nextUrl = nextUrl,
                        loading = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentFilterKey(key.listId, key.refreshGeneration) == key) {
                    mutableFilteredWorks.value = ArtlistFilteredWorksState(
                        key = key,
                        loading = false,
                        error = e.message ?: Shaft.getContext().getString(R.string.artlist_network_error),
                    )
                }
            }
        }
    }

    fun loadMoreFilteredWorks(retry: Boolean = false) {
        val cur = mutableFilteredWorks.value
        val key = cur.key ?: return
        val cursor = cur.nextUrl ?: return
        if (
            !canLoadNextPage(
                hasNextPage = true,
                loading = cur.loading,
                loadingMore = cur.loadingMore,
                hasError = cur.error != null,
                retry = retry,
            )
        ) {
            return
        }
        if (currentFilterKey(key.listId, key.refreshGeneration) != key) return
        filteredWorksJob?.cancel()
        mutableFilteredWorks.value = cur.copy(loadingMore = true, error = null)
        filteredWorksJob = viewModelScope.launch {
            try {
                val batch = fetchCursorBatch(
                    cursor = cursor,
                    minItems = 1,
                    maxPages = MAX_FILTER_EMPTY_PAGE_HOPS,
                ) { pageCursor ->
                    val page = ArtlistRepository.works(
                        uid = key.viewerUid,
                        id = key.listId,
                        cursor = pageCursor,
                    )
                    val fresh = withContext(computeDispatcher) {
                        page.illusts.orEmpty().mapNotNull { it.toArtlistFeedItem() }
                    }.withMirroredBookmarks().filterIsInstance<IllustFeedItem>()
                    CursorPage(fresh, page.nextUrl)
                }
                ArtlistRepository.checkAccount(key.viewerUid)
                if (currentFilterKey(key.listId, key.refreshGeneration) == key) {
                    val latest = mutableFilteredWorks.value
                    if (latest.key == key) {
                        val merged = (latest.items + batch.items).distinctBy { it.illust.id }
                        mutableFilteredWorks.value = latest.copy(
                            items = merged,
                            nextUrl = batch.nextCursor,
                            loadingMore = false,
                            error = null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentFilterKey(key.listId, key.refreshGeneration) == key) {
                    val latest = mutableFilteredWorks.value
                    if (latest.key == key) {
                        mutableFilteredWorks.value = latest.copy(
                            loadingMore = false,
                            error = e.message ?: Shaft.getContext().getString(R.string.artlist_network_error),
                        )
                    }
                }
            }
        }
    }

    fun applyFilteredBookmark(illustId: Long, liked: Boolean) {
        val cur = mutableFilteredWorks.value
        if (cur.items.isEmpty()) return
        var changed = false
        val updated = cur.items.map { item ->
            if (item.illust.id == illustId && (item.illust.is_bookmarked == true) != liked) {
                changed = true
                item.withBookmarked(liked)
            } else {
                item
            }
        }
        if (changed) {
            mutableFilteredWorks.value = cur.copy(items = updated)
        }
    }

    fun toggleDescriptionExpanded() {
        val next = !mutableDescriptionExpanded.value
        mutableDescriptionExpanded.value = next
        saved["detail_desc_expanded"] = next
    }

    fun ensureEnrichmentLoaded(
        list: Artlist,
        communityCenter: CommunityCenter,
        loadedWorks: List<IllustFeedItem> = emptyList(),
    ) {
        if (list.commentCount > 0) {
            mutableCommentCount.value = maxOf(mutableCommentCount.value, list.commentCount)
            commentsStore.seedCount(list.commentCount)
        }
        val viewerUid = SessionManager.loggedInUid
        val key = Triple(viewerUid, list.id, list.uid)
        if (enrichmentKey == key) return
        enrichmentKey = key
        enrichmentJob?.cancel()
        commentSummaryJob?.cancel()
        commentSummaryJob = null

        val isLite = isLiteOverride ?: BuildConfig.IS_LITE

        // 1. Apply synchronous cache hits immediately so the initial header bind avoids extra rebinds/requests.
        val cachedCommunity = if (!isLite && viewerUid > 0L && list.uid > 0L) {
            communityCenter.cachedUserCommunity(list.uid)
        } else {
            null
        }
        if (cachedCommunity != null) {
            mutableOwnerCommunity.value = cachedCommunity
        }

        val cachedAvatar = resolveCachedOwnerAvatar(viewerUid, list, loadedWorks)
        if (cachedAvatar != null) {
            mutableOwnerAvatarUrl.value = cachedAvatar
        }

        val needCommunity = !isLite && viewerUid > 0L && list.uid > 0L && cachedCommunity == null
        val needAvatar = viewerUid > 0L && list.uid > 0L && cachedAvatar == null
        val cState = commentsStore.state.value
        val needCommentSummary = !isLite &&
            viewerUid > 0L &&
            list.id > 0L &&
            list.commentCount <= 0 &&
            mutableActiveTab.value != ArtlistDetailTab.COMMENTS &&
            !cState.loading &&
            !cState.loadedOnce

        if (!needCommunity && !needAvatar && !needCommentSummary) {
            enrichmentJob = null
            return
        }

        enrichmentJob = viewModelScope.launch {
            if (needCommunity) {
                launch {
                    val summary = try {
                        communityCenter.loadUserCommunity(list.uid)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (enrichmentKey == key) {
                        mutableOwnerCommunity.value = summary
                    }
                }
            }
            if (needAvatar) {
                launch {
                    val fetchedUser = try {
                        userProfileFetcher(list.uid)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (fetchedUser != null && fetchedUser.id == list.uid && SessionManager.loggedInUid == viewerUid) {
                        ObjectPool.updateObjects(listOf(fetchedUser), isFullVersion = false, isTrusted = true)
                    }
                    val fetchedUrl = fetchedUser?.profile_image_urls?.findMaxSizeUrl()
                    if (enrichmentKey == key && !fetchedUrl.isNullOrBlank()) {
                        mutableOwnerAvatarUrl.value = fetchedUrl
                    }
                }
            }
            if (needCommentSummary) {
                commentSummaryJob = launch {
                    val summary = try {
                        commentSummaryFetcher(list.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (enrichmentKey == key && summary != null && !commentsStore.state.value.loadedOnce) {
                        mutableCommentCount.value = summary.totalCount
                        commentsStore.seedCount(summary.totalCount)
                    }
                }
            }
        }
    }

    /** Lazy, single-flight fetch for related artlists (only when Overview is shown or Works nears the end). */
    fun ensureRelatedLoaded(targetListId: Long = listId) {
        if (targetListId <= 0L) return
        val viewerUid = SessionManager.loggedInUid
        val key = viewerUid to targetListId
        if (relatedKey == key) return
        relatedKey = key
        relatedFailed = false
        relatedJob?.cancel()
        relatedJob = viewModelScope.launch {
            val related = try {
                val rawItems = ArtlistRepository.related(viewerUid, targetListId, limit = 6).items
                withContext(computeDispatcher) {
                    rawItems.map { it.withFilteredCover() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (relatedKey == key) relatedFailed = true
                return@launch
            }
            if (relatedKey == key) {
                mutableRelatedLists.value = related
            }
        }
    }

    fun resetRelatedIfFailed() {
        if (relatedFailed) {
            relatedKey = null
            relatedFailed = false
        }
    }

    private fun resolveCachedOwnerAvatar(
        viewerUid: Long,
        list: Artlist,
        loadedWorks: List<IllustFeedItem>,
    ): String? {
        val ownerUid = list.uid
        if (ownerUid <= 0L) return null
        list.ownerAvatarUrl?.takeIf { it.isNotBlank() }?.let { return it }
        if (ownerUid == viewerUid) {
            SessionManager.loggedInUser
                ?.takeIf { it.id == ownerUid }
                ?.profile_image_urls
                ?.findMaxSizeUrl()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        ObjectPool.current<User>(ownerUid)
            ?.profile_image_urls
            ?.findMaxSizeUrl()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return loadedWorks.firstNotNullOfOrNull { item ->
            item.illust.user
                ?.takeIf { it.id == ownerUid }
                ?.profile_image_urls
                ?.findMaxSizeUrl()
                ?.takeIf { it.isNotBlank() }
        }
    }

    fun resetEnrichment() {
        enrichmentKey = null
        enrichmentJob?.cancel()
        enrichmentJob = null
        commentSummaryJob?.cancel()
        commentSummaryJob = null
        relatedKey = null
        relatedJob?.cancel()
        relatedJob = null
        relatedFailed = false
        clearFilteredWorksState()
        mutableOwnerCommunity.value = null
        mutableOwnerAvatarUrl.value = null
        mutableRelatedLists.value = emptyList()
        mutableCommentCount.value = 0
        commentsStore.resetForAccountChange()
    }

    override fun onCleared() {
        commentsStore.clear()
        super.onCleared()
    }
    // The feed survives configuration changes, so its invalidation watermark must survive too.
    private var seenRevision = ArtlistRepository.revision.value
    fun consumeRevisionChange(revision: Long): Boolean {
        if (seenRevision == revision) return false
        seenRevision = revision
        return true
    }
    var account = saved.get<Long>("artlist_account") ?: SessionManager.loggedInUid
        private set

    init { saved["artlist_account"] = account }

    fun accountChanged(): Boolean {
        val next = SessionManager.loggedInUid
        if (next == account) return false
        // A picker selection belongs to its initiating account, including after restoration.
        if (!picking) {
            account = next
            saved["artlist_account"] = next
            mutableSavingIds.value = emptySet()
            mutableQuickSaved.value = emptyMap()
            mutableGroups.value = ArtlistGroupsResponse()
            lastGroupsKey = null
            setSelectedGroupId(null)
            resetEnrichment()
            clearFilters()
        }
        return true
    }

    fun addTo(list: Artlist) {
        if (mutableBusy.value) return
        val ids = workIds
        if (ids == null) {
            val selected = work ?: return
            mutate(finish = true) { uid ->
                val updated = ArtlistRepository.add(uid, list.id, selected)
                Shaft.getContext().getString(R.string.artlist_add_done, updated.name)
            }
            return
        }
        if (saved.get<Long>("batch_target") != list.id) {
            saved["batch_target"] = list.id
            saved["batch_completed"] = 0
        }
        saved["batch_name"] = list.name
        var completed = saved.get<Int>("batch_completed") ?: 0
        mutableBatchProgress.value = ArtlistBatchProgress(completed, ids.size, list.name)
        mutate(finish = true) { uid ->
            try {
                val start = completed
                for (index in start until ids.size) {
                    // The existing artlist API permits 60 writes per account per minute.
                    if (index > start) delay(1100)
                    ArtlistRepository.add(uid, list.id, Illust(id = ids[index]))
                    completed = index + 1
                    saved["batch_completed"] = completed
                    mutableBatchProgress.value = ArtlistBatchProgress(completed, ids.size, list.name)
                }
                Shaft.getContext().getString(R.string.artlist_add_done, list.name)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutableBatchProgress.value = ArtlistBatchProgress(completed, ids.size, list.name,
                    e.message ?: Shaft.getContext().getString(R.string.artlist_network_error))
                throw e
            }
        }
    }

    val lists = FeedSource<String> { cursor ->
        val uid = SessionManager.loggedInUid
        val inSearch = mutableSearchActive.value
        val requestedScope = if (inSearch) "all" else scope
        val requestedQuery = if (inSearch) mutableSearchQuery.value.trim().takeIf { it.isNotEmpty() } else null
        if (inSearch && requestedQuery == null) {
            mutableSearchTotalCount.value = null
            return@FeedSource FeedPage(emptyList(), null)
        }
        val requestedRating = if (ArtlistRepository.r18 > 0 || requestedScope == "mine" || requestedScope == "saved") {
            mutableRatingFilter.value
        } else {
            "all"
        }
        val requestedGroupId = if (!inSearch && (requestedScope == "mine" || requestedScope == "saved" || picking)) {
            mutableSelectedGroupId.value
        } else {
            null
        }
        val requestedSort = when {
            inSearch && requestedQuery != null -> mutableSortOrder.value.takeIf { it != "recent" } ?: "relevance"
            inSearch -> mutableSortOrder.value.takeIf { it != "relevance" } ?: "popular"
            requestedScope == "all" -> mutableSortOrder.value.takeIf { it != "relevance" } ?: "recent"
            else -> "recent"
        }
        val (beforeCursor, offsetCursor) = when {
            cursor == null -> null to null
            cursor.startsWith("o:") -> null to cursor.removePrefix("o:").toIntOrNull()
            cursor.startsWith("b:") -> cursor.removePrefix("b:").toLongOrNull() to null
            else -> cursor.toLongOrNull() to null
        }
        var effectiveGroupId = requestedGroupId
        val page = try {
            ArtlistRepository.lists(
                uid = uid,
                scope = requestedScope,
                before = beforeCursor,
                workId = work?.id,
                query = requestedQuery,
                groupId = effectiveGroupId,
                rating = requestedRating,
                sort = requestedSort,
                offset = offsetCursor,
            )
        } catch (e: ArtlistGroupNotFoundException) {
            if (effectiveGroupId == null || effectiveGroupId <= 0L) throw e
            // The filtered group was deleted remotely or on another screen: recover cleanly to All.
            if (mutableSelectedGroupId.value == effectiveGroupId) {
                setSelectedGroupId(null)
            }
            loadGroups(force = true)
            effectiveGroupId = null
            ArtlistRepository.lists(
                uid = uid,
                scope = requestedScope,
                before = beforeCursor,
                workId = work?.id,
                query = requestedQuery,
                groupId = null,
                rating = requestedRating,
                sort = requestedSort,
                offset = offsetCursor,
            )
        }
        val currentSearch = mutableSearchActive.value
        val currentScope = if (currentSearch) "all" else scope
        val currentQuery = if (currentSearch) mutableSearchQuery.value.trim().takeIf { it.isNotEmpty() } else null
        val currentSort = when {
            currentSearch && currentQuery != null -> mutableSortOrder.value.takeIf { it != "recent" } ?: "relevance"
            currentSearch -> mutableSortOrder.value.takeIf { it != "relevance" } ?: "popular"
            currentScope == "all" -> mutableSortOrder.value.takeIf { it != "relevance" } ?: "recent"
            else -> "recent"
        }
        if (currentSearch != inSearch || currentScope != requestedScope || currentQuery != requestedQuery ||
            currentSort != requestedSort ||
            (mutableRatingFilter.value != requestedRating && (ArtlistRepository.r18 > 0 || requestedScope == "mine" || requestedScope == "saved")) ||
            (!inSearch && (requestedScope == "mine" || requestedScope == "saved" || picking) && mutableSelectedGroupId.value != effectiveGroupId)
        ) {
            throw CancellationException("Artlist query changed")
        }
        if (cursor == null && inSearch) {
            mutableSearchTotalCount.value = page.totalCount ?: page.items.size
        } else if (!inSearch) {
            mutableSearchTotalCount.value = null
        }
        val items = withContext(Dispatchers.Default) {
            page.items.map { it.withFilteredCover() }.map(::ArtlistCardItem)
        }
        ArtlistRepository.checkAccount(uid)
        val nextCursor = page.nextOffset?.let { "o:$it" } ?: page.nextBefore?.let { "b:$it" }
        FeedPage(items, nextCursor)
    }

    val works = FeedSource<String> { cursor ->
        val uid = SessionManager.loggedInUid
        var revision: Long
        var detail: Artlist? = null
        var page: ceui.lisa.model.ListIllust
        do {
            revision = ArtlistRepository.revision.value
            if (cursor == null) {
                coroutineScope {
                    val detailDeferred = async { ArtlistRepository.detail(uid, listId) }
                    val worksDeferred = async { ArtlistRepository.works(uid, listId, null) }
                    detail = detailDeferred.await()
                    page = worksDeferred.await()
                }
            } else {
                page = ArtlistRepository.works(uid, listId, cursor)
            }
        } while (revision != ArtlistRepository.revision.value)
        val items = withContext(Dispatchers.Default) {
            page.illusts.orEmpty().mapNotNull { it.toArtlistFeedItem() }
        }.withMirroredBookmarks()
        val header = detail?.let { raw ->
            val filtered = withContext(Dispatchers.Default) { raw.withFilteredCover() }
            listOf(ArtlistHeaderItem(filtered))
        }.orEmpty()
        ArtlistRepository.checkAccount(uid)
        FeedPage(header + items, page.nextUrl)
    }

    fun toggleSaveInList(list: Artlist, communityCenter: CommunityCenter? = null) {
        val uid = account
        if (uid <= 0L || list.uid == uid) return
        if (list.id in mutableSavingIds.value) return
        val requestScope = scope
        mutableSavingIds.update { it + list.id }
        viewModelScope.launch {
            try {
                val raw = ArtlistRepository.save(uid, list.id, !list.saved)
                ArtlistRepository.checkAccount(uid)
                val sameSessionAndScope = account == uid &&
                    SessionManager.loggedInUid == uid &&
                    scope == requestScope
                if (sameSessionAndScope && ArtlistRepository.revision.value == seenRevision + 1L) {
                    // Absorb only the single revision bump caused by this save; concurrent
                    // external edits/deletions or a scope switch still trigger a refresh.
                    seenRevision = ArtlistRepository.revision.value
                }
                val merged = withContext(computeDispatcher) {
                    raw.withFilteredCover()
                }
                communityCenter?.invalidateUserCommunity(list.uid)
                if (account == uid && SessionManager.loggedInUid == uid && scope == requestScope) {
                    mutableQuickSaved.update { it + (merged.id to merged) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableNotice.value = ArtlistNotice(
                    e.message ?: Shaft.getContext().getString(R.string.artlist_network_error),
                )
            } finally {
                mutableSavingIds.update { it - list.id }
            }
        }
    }

    fun consumeQuickSaved(applied: Map<Long, Artlist>) {
        if (applied.isEmpty()) return
        mutableQuickSaved.update { current ->
            val next = current.toMutableMap()
            applied.forEach { (id, value) ->
                if (next[id] == value) next.remove(id)
            }
            next
        }
    }

    fun mutate(finish: Boolean = false, block: suspend (Long) -> String?) {
        if (mutableBusy.value) return
        val uid = account
        mutableBusy.value = true
        viewModelScope.launch {
            try {
                val message = block(uid)
                ArtlistRepository.checkAccount(uid)
                mutableNotice.value = ArtlistNotice(message, finish)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutableNotice.value = ArtlistNotice(e.message ?: Shaft.getContext().getString(R.string.artlist_network_error)) }
            finally { mutableBusy.value = false }
        }
    }
    fun consumeNotice() { mutableNotice.value = null }

    companion object {
        private const val MAX_FILTER_EMPTY_PAGE_HOPS = 2
    }
}

internal fun Illust.toArtlistFeedItem(): IllustFeedItem? = IllustFeedItem.of(this, skipAiFilter = true)

private fun Artlist.withFilteredCover(): Artlist = copy(cover = cover?.takeIf { it.toArtlistFeedItem() != null })

internal data class ArtlistEditorState(
    val loading: Boolean = false,
    val saving: Boolean = false,
    val workCount: Int = 0,
    val uploadProgress: Int? = null,
    val localCoverPath: String? = null,
    val serverCoverMediaId: String? = null,
    val serverCoverImage: ArtlistCoverImage? = null,
    val fallbackCover: Illust? = null,
    val coverCleared: Boolean = false,
    val isNsfw: Boolean = false,
    val groupId: Long? = null,
    val groupName: String? = null,
    val groupNsfw: Boolean = false,
    val availableGroups: List<ArtlistGroup> = emptyList(),
    val error: String? = null,
    val completed: Artlist? = null,
) {
    val hasCustomCover: Boolean
        get() = localCoverPath != null ||
            (!coverCleared && (serverCoverImage != null || !serverCoverMediaId.isNullOrBlank()))
}

internal typealias ArtlistCoverUploader = suspend (
    ContentResolver,
    Uri,
    MediaUploadResume?,
    suspend (MediaUploadResume) -> Unit,
    (Int) -> Unit,
    Long,
) -> MediaObject

internal class ArtlistEditorModel(private val saved: SavedStateHandle) : ViewModel() {
    private val gson = Gson()
    private val uid: Long = saved.get<Long>("editor_uid") ?: SessionManager.loggedInUid.also { saved["editor_uid"] = it }
    val editorUid: Long get() = uid
    val listId: Long = saved[ArtlistNavigation.ID] ?: 0L
    private val work = saved.get<String>(ArtlistNavigation.WORK)?.let { gson.fromJson(it, Illust::class.java) }
    var name: String
        get() = saved["draft_name"] ?: ""
        set(value) { saved["draft_name"] = value }
    var description: String
        get() = saved["draft_description"] ?: ""
        set(value) { saved["draft_description"] = value }

    private var savedServerCoverMediaId: String?
        get() = saved["draft_server_cover_media_id"]
        set(value) {
            saved["draft_server_cover_media_id"] = value
        }

    private var savedServerCoverImage: ArtlistCoverImage?
        get() = saved.get<String>("draft_server_cover_json")?.let { json ->
            runCatching { gson.fromJson(json, ArtlistCoverImage::class.java) }.getOrNull()
        }
        set(value) {
            saved["draft_server_cover_json"] = value?.let(gson::toJson)
        }

    private var savedFallbackCover: Illust?
        get() = saved.get<String>("draft_fallback_cover_json")?.let { json ->
            runCatching { gson.fromJson(json, Illust::class.java) }.getOrNull()
        }
        set(value) {
            saved["draft_fallback_cover_json"] = value?.let(gson::toJson)
        }

    private var savedLocalCoverPath: String?
        get() = saved["draft_local_cover_path"]
        set(value) {
            saved["draft_local_cover_path"] = value
        }

    private var savedUploadedCoverMediaId: String?
        get() = saved["draft_uploaded_cover_media_id"]
        set(value) {
            saved["draft_uploaded_cover_media_id"] = value
        }

    private var savedCoverCleared: Boolean
        get() = saved["draft_clear_cover"] ?: false
        set(value) {
            saved["draft_clear_cover"] = value
        }

    private var savedWorkCount: Int
        get() = saved["draft_work_count"] ?: 0
        set(value) {
            saved["draft_work_count"] = value
        }

    private var savedIsNsfw: Boolean
        get() = saved["draft_is_nsfw"] ?: false
        set(value) {
            saved["draft_is_nsfw"] = value
        }

    private var savedGroupId: Long?
        get() = saved.get<Long>("draft_group_id")?.takeIf { it > 0L }
        set(value) {
            saved["draft_group_id"] = value ?: 0L
        }

    private var savedGroupName: String?
        get() = saved["draft_group_name"]
        set(value) {
            saved["draft_group_name"] = value
        }

    private var savedGroupNsfw: Boolean
        get() = saved["draft_group_nsfw"] ?: false
        set(value) {
            saved["draft_group_nsfw"] = value
        }

    private var savedInitialGroupId: Long?
        get() = saved.get<Long>("draft_initial_group_id")?.takeIf { it > 0L }
        set(value) {
            saved["draft_initial_group_id"] = value ?: 0L
        }

    private var savedInitialIsNsfw: Boolean
        get() = saved["draft_initial_is_nsfw"] ?: false
        set(value) {
            saved["draft_initial_is_nsfw"] = value
        }

    private fun savedCoverResume(): MediaUploadResume? =
        saved.get<String>("draft_cover_resume_json")?.let { json ->
            runCatching { gson.fromJson(json, MediaUploadResume::class.java) }.getOrNull()
        }

    private fun initialState(): ArtlistEditorState = ArtlistEditorState(
        workCount = savedWorkCount,
        localCoverPath = savedLocalCoverPath,
        serverCoverMediaId = savedServerCoverMediaId,
        serverCoverImage = savedServerCoverImage,
        fallbackCover = savedFallbackCover,
        coverCleared = savedCoverCleared,
        isNsfw = savedIsNsfw,
        groupId = savedGroupId,
        groupName = savedGroupName,
        groupNsfw = savedGroupNsfw,
    )

    private val mutable = MutableStateFlow(initialState())
    val state = mutable.asStateFlow()

    init {
        if (listId > 0 && saved.get<Boolean>("draft_loaded") != true) load()
    }

    fun loadAvailableGroups() {
        if (uid <= 0L) return
        viewModelScope.launch {
            try {
                val res = ArtlistRepository.groups(uid, "mine")
                mutable.value = mutable.value.copy(availableGroups = res.groups)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Groups are optional in the editor.
            }
        }
    }

    fun setIsNsfw(nsfw: Boolean) {
        if (mutable.value.saving || savedIsNsfw == nsfw) return
        savedIsNsfw = nsfw
        mutable.value = mutable.value.copy(isNsfw = nsfw, error = null)
    }

    fun setSelectedGroup(group: ArtlistGroup?) {
        if (mutable.value.saving) return
        savedGroupId = group?.id
        savedGroupName = group?.name
        savedGroupNsfw = group?.isNsfw == true
        // Selecting an NSFW group naturally suggests marking an empty artlist as NSFW.
        val nextNsfw = if (group?.isNsfw == true) true else savedIsNsfw
        savedIsNsfw = nextNsfw
        mutable.value = mutable.value.copy(
            groupId = group?.id,
            groupName = group?.name,
            groupNsfw = group?.isNsfw == true,
            isNsfw = nextNsfw,
            error = null,
        )
    }

    fun createGroupAndSelect(
        groupName: String,
        isNsfw: Boolean,
        onDone: ((ArtlistGroup) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
    ) {
        if (uid <= 0L) {
            onError?.invoke(Shaft.getContext().getString(R.string.artlist_login_required))
            return
        }
        viewModelScope.launch {
            try {
                val created = ArtlistRepository.createGroup(uid, groupName, isNsfw)
                val updatedList = (mutable.value.availableGroups + created).distinctBy { it.id }
                mutable.value = mutable.value.copy(availableGroups = updatedList)
                setSelectedGroup(created)
                onDone?.invoke(created)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError?.invoke(e.message ?: Shaft.getContext().getString(R.string.artlist_network_error))
            }
        }
    }

    fun load() {
        if (mutable.value.loading) return
        mutable.value = mutable.value.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val item = ArtlistRepository.detail(uid, listId)
                if (item.uid != uid) throw IllegalStateException(Shaft.getContext().getString(R.string.artlist_forbidden))
                name = item.name
                description = item.description
                savedServerCoverMediaId = item.coverMediaId
                savedServerCoverImage = item.coverImage
                savedFallbackCover = item.cover
                savedWorkCount = item.workCount
                savedIsNsfw = item.explicitNsfw || item.isNsfw
                savedInitialIsNsfw = savedIsNsfw
                savedGroupId = item.groupId
                savedInitialGroupId = item.groupId
                savedGroupName = item.groupName
                savedGroupNsfw = item.groupNsfw
                saved["draft_loaded"] = true
                mutable.value = mutable.value.copy(
                    loading = false,
                    workCount = item.workCount,
                    serverCoverMediaId = item.coverMediaId,
                    serverCoverImage = item.coverImage,
                    fallbackCover = item.cover,
                    isNsfw = savedIsNsfw,
                    groupId = item.groupId,
                    groupName = item.groupName,
                    groupNsfw = item.groupNsfw,
                    error = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(loading = false, error = e.message)
            }
        }
    }

    fun setCroppedCover(path: String) {
        if (mutable.value.saving) return
        val previous = savedLocalCoverPath
        if (previous != null && previous != path) {
            ArtlistCoverCropIO.deleteTempCover(previous)
        }
        savedLocalCoverPath = path
        savedUploadedCoverMediaId = null
        saved.remove<String>("draft_cover_resume_json")
        savedCoverCleared = false
        mutable.value = mutable.value.copy(
            localCoverPath = path,
            coverCleared = false,
            error = null,
        )
    }

    fun restoreDefaultCover() {
        if (mutable.value.saving) return
        val previous = savedLocalCoverPath
        if (previous != null) {
            ArtlistCoverCropIO.deleteTempCover(previous)
        }
        savedLocalCoverPath = null
        savedUploadedCoverMediaId = null
        saved.remove<String>("draft_cover_resume_json")
        savedCoverCleared = true
        mutable.value = mutable.value.copy(
            localCoverPath = null,
            coverCleared = true,
            error = null,
        )
    }

    fun save(resolver: ContentResolver = Shaft.getContext().contentResolver) {
        if (mutable.value.saving || mutable.value.loading) return
        if (listId > 0 && saved.get<Boolean>("draft_loaded") != true) { load(); return }
        val title = name.trim()
        if (title.isEmpty() || title.codePointCount(0, title.length) > 60) {
            mutable.value = mutable.value.copy(error = Shaft.getContext().getString(R.string.artlist_name_required))
            return
        }
        val body = description.trim()
        if (body.codePointCount(0, body.length) > 1000) {
            mutable.value = mutable.value.copy(error = Shaft.getContext().getString(R.string.artlist_description_limit))
            return
        }
        val owner = SessionManager.loggedInAccount.value?.user?.name.orEmpty()
        val requestId = saved.get<String>("request_id") ?: UUID.randomUUID().toString().also { saved["request_id"] = it }
        val pendingLocal = savedLocalCoverPath
        val alreadyUploadedId = savedUploadedCoverMediaId
        val needsUpload = pendingLocal != null && alreadyUploadedId == null
        mutable.value = mutable.value.copy(
            saving = true,
            uploadProgress = if (needsUpload) 0 else null,
            error = null,
        )
        viewModelScope.launch {
            try {
                ArtlistRepository.checkAccount(uid)
                var uploadedMediaId = alreadyUploadedId
                if (pendingLocal != null && uploadedMediaId == null) {
                    val file = File(pendingLocal)
                    if (!file.isFile || file.length() <= 0L) {
                        savedLocalCoverPath = null
                        mutable.value = mutable.value.copy(localCoverPath = null)
                        throw MediaUploadException(MediaUploadException.Reason.READ)
                    }
                    val uploader = coverUploaderOverride ?: defaultCoverUploader
                    val media = uploader(
                        resolver,
                        Uri.fromFile(file),
                        savedCoverResume(),
                        { resume ->
                            withContext(Dispatchers.Main.immediate) {
                                saved["draft_cover_resume_json"] = gson.toJson(resume)
                            }
                        },
                        { percent ->
                            mutable.value = mutable.value.copy(uploadProgress = percent)
                        },
                        uid,
                    )
                    ArtlistRepository.checkAccount(uid)
                    uploadedMediaId = media.id
                    savedUploadedCoverMediaId = media.id
                    saved.remove<String>("draft_cover_resume_json")
                    mutable.value = mutable.value.copy(uploadProgress = 100)
                }

                val clearCover = savedCoverCleared && uploadedMediaId == null && !savedServerCoverMediaId.isNullOrBlank()
                val desiredNsfw = savedIsNsfw
                val desiredGroupId = savedGroupId
                val groupChanged = desiredGroupId != savedInitialGroupId
                val nsfwChanged = desiredNsfw != savedInitialIsNsfw
                val existingId = if (listId > 0) listId else saved.get<Long>("created_list_id") ?: 0L
                var item = if (existingId > 0) {
                    ArtlistRepository.edit(
                        uid,
                        existingId,
                        ArtlistEdit(
                            name = title,
                            description = body,
                            coverMediaId = uploadedMediaId,
                            clearCoverImage = if (clearCover) true else null,
                            isNsfw = if (nsfwChanged || listId == 0L) desiredNsfw else null,
                            groupId = if (groupChanged && desiredGroupId != null) desiredGroupId else null,
                            clearGroup = if (groupChanged && desiredGroupId == null) true else null,
                        ),
                    )
                } else {
                    ArtlistRepository.create(
                        uid,
                        ArtlistCreate(
                            name = title,
                            description = body,
                            ownerName = owner,
                            requestId = requestId,
                            coverMediaId = uploadedMediaId,
                            isNsfw = if (desiredNsfw) true else null,
                            groupId = desiredGroupId,
                        ),
                    )
                }
                if (listId == 0L) {
                    saved["created_list_id"] = item.id
                    // A lost create response can be replayed after the user has amended the draft.
                    if (item.name != title ||
                        item.description != body ||
                        (uploadedMediaId != null && item.coverMediaId != uploadedMediaId) ||
                        item.explicitNsfw != desiredNsfw ||
                        item.groupId != desiredGroupId
                    ) {
                        item = ArtlistRepository.edit(
                            uid,
                            item.id,
                            ArtlistEdit(
                                name = title,
                                description = body,
                                coverMediaId = uploadedMediaId,
                                isNsfw = if (item.explicitNsfw != desiredNsfw) desiredNsfw else null,
                                groupId = if (item.groupId != desiredGroupId) desiredGroupId else null,
                                clearGroup = if (item.groupId != null && desiredGroupId == null) true else null,
                            ),
                        )
                    }
                }
                if (work != null) item = ArtlistRepository.add(uid, item.id, work)
                ArtlistCoverCropIO.deleteTempCover(pendingLocal)
                savedLocalCoverPath = null
                savedUploadedCoverMediaId = null
                saved.remove<String>("draft_cover_resume_json")
                mutable.value = mutable.value.copy(
                    saving = false,
                    uploadProgress = null,
                    localCoverPath = null,
                    serverCoverMediaId = item.coverMediaId,
                    serverCoverImage = item.coverImage,
                    fallbackCover = item.cover,
                    coverCleared = false,
                    error = null,
                    completed = item,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(
                    saving = false,
                    uploadProgress = null,
                    error = mapSaveError(e),
                )
            }
        }
    }

    fun consumeResult() { mutable.value = mutable.value.copy(completed = null) }

    override fun onCleared() {
        if (mutable.value.completed == null) {
            ArtlistCoverCropIO.deleteTempCover(savedLocalCoverPath)
        }
        super.onCleared()
    }

    private fun mapSaveError(e: Exception): String {
        val ctx = Shaft.getContext()
        if (uid != SessionManager.loggedInUid) return ctx.getString(R.string.artlist_account_changed)
        return when (e) {
            is MediaUploadException -> when (e.reason) {
                MediaUploadException.Reason.SIZE -> ctx.getString(R.string.artlist_cover_too_large)
                MediaUploadException.Reason.TYPE,
                MediaUploadException.Reason.BOUNDS,
                MediaUploadException.Reason.DIMENSIONS,
                MediaUploadException.Reason.READ,
                -> ctx.getString(R.string.artlist_cover_invalid)
                else -> ctx.getString(R.string.artlist_cover_upload_failed)
            }
            is HttpException -> when (e.code()) {
                401 -> ctx.getString(R.string.artlist_login_required)
                429 -> ctx.getString(R.string.artlist_busy_error)
                413 -> ctx.getString(R.string.artlist_cover_too_large)
                415, 422 -> ctx.getString(R.string.artlist_cover_invalid)
                else -> ctx.getString(R.string.artlist_cover_upload_failed)
            }
            is IllegalStateException -> ctx.getString(R.string.artlist_account_changed)
            else -> e.message ?: ctx.getString(R.string.artlist_network_error)
        }
    }

    companion object {
        @VisibleForTesting
        internal var coverUploaderOverride: ArtlistCoverUploader? = null

        private val defaultCoverUploader: ArtlistCoverUploader = { resolver, uri, resume, onResume, onProgress, ownerUid ->
            MediaUploader.upload(
                resolver = resolver,
                uri = uri,
                resume = resume,
                onResume = onResume,
                onProgress = onProgress,
                ownerUid = ownerUid,
                scene = "artlist_cover",
            )
        }
    }
}
