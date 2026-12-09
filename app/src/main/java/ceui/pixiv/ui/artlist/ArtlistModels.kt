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
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.withMirroredBookmarks
import com.google.gson.Gson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException

internal data class ArtlistCardItem(val list: Artlist) : FeedItem { override val feedKey: Any = list.id }
internal data class ArtlistHeaderItem(val list: Artlist) : FeedItem { override val feedKey: Any = "artlist_header" }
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
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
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

    fun setActiveTab(tab: ArtlistDetailTab) {
        if (mutableActiveTab.value == tab) return
        mutableActiveTab.value = tab
        saved["detail_tab"] = tab.key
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
    }

    fun hasActiveFilter(): Boolean =
        mutableTypeFilter.value != ArtlistWorkTypeFilter.ALL ||
            !mutableSelectedTag.value.isNullOrBlank() ||
            mutableSelectedArtistId.value != null

    fun toggleDescriptionExpanded() {
        val next = !mutableDescriptionExpanded.value
        mutableDescriptionExpanded.value = next
        saved["detail_desc_expanded"] = next
    }

    fun ensureEnrichmentLoaded(list: Artlist, communityCenter: CommunityCenter) {
        val viewerUid = SessionManager.loggedInUid
        val key = Triple(viewerUid, list.id, list.uid)
        if (enrichmentKey == key) return
        enrichmentKey = key
        enrichmentJob?.cancel()
        enrichmentJob = viewModelScope.launch {
            launch {
                if (!BuildConfig.IS_LITE && viewerUid > 0L && list.uid > 0L) {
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
            launch {
                if (list.uid <= 0L) return@launch
                val cached = ObjectPool.current<User>(list.uid)?.profile_image_urls?.findMaxSizeUrl()
                if (!cached.isNullOrBlank()) {
                    if (enrichmentKey == key) mutableOwnerAvatarUrl.value = cached
                    return@launch
                }
                val fetched = withContext(Dispatchers.IO) {
                    try {
                        Client.appApi.getUserProfile(list.uid).user?.profile_image_urls?.findMaxSizeUrl()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                if (enrichmentKey == key && !fetched.isNullOrBlank()) {
                    mutableOwnerAvatarUrl.value = fetched
                }
            }
            launch {
                val related = try {
                    ArtlistRepository.related(viewerUid, list.id, limit = 6).items.map {
                        withContext(Dispatchers.Default) { it.withFilteredCover() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (enrichmentKey == key && related.isNotEmpty()) {
                    mutableRelatedLists.value = related
                }
            }
            launch {
                if (list.commentCount > 0) {
                    mutableCommentCount.value = maxOf(mutableCommentCount.value, list.commentCount)
                    commentsStore.seedCount(list.commentCount)
                }
                if (!BuildConfig.IS_LITE && viewerUid > 0L && list.id > 0L) {
                    val summary = try {
                        PlazaRepository.api.commentSummary("artlist", list.id)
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

    fun resetEnrichment() {
        enrichmentKey = null
        enrichmentJob?.cancel()
        enrichmentJob = null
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
        val requestedScope = scope
        val page = ArtlistRepository.lists(uid, requestedScope, cursor?.toLongOrNull(), work?.id)
        if (scope != requestedScope) throw CancellationException("Artlist scope changed")
        val items = withContext(Dispatchers.Default) {
            page.items.map { it.withFilteredCover() }.map(::ArtlistCardItem)
        }
        ArtlistRepository.checkAccount(uid)
        FeedPage(items, page.nextBefore?.toString())
    }

    val works = FeedSource<String> { cursor ->
        val uid = SessionManager.loggedInUid
        var revision: Long
        var detail: Artlist? = null
        var page: ceui.lisa.model.ListIllust
        do {
            revision = ArtlistRepository.revision.value
            if (cursor == null) detail = ArtlistRepository.detail(uid, listId)
            page = ArtlistRepository.works(uid, listId, cursor)
        } while (revision != ArtlistRepository.revision.value)
        val items = withContext(Dispatchers.Default) {
            page.illusts.orEmpty().mapNotNull { IllustFeedItem.of(it) }
        }.withMirroredBookmarks()
        val header = detail?.let { raw ->
            val filtered = withContext(Dispatchers.Default) { raw.withFilteredCover() }
            listOf(ArtlistHeaderItem(filtered))
        }.orEmpty()
        val related = if (page.nextUrl == null) {
            try {
                ArtlistRepository.related(uid, listId, limit = 6).items.map {
                    withContext(Dispatchers.Default) { it.withFilteredCover() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val footer = if (related.isNotEmpty()) listOf(ArtlistRelatedItem(listId, related)) else emptyList()
        ArtlistRepository.checkAccount(uid)
        FeedPage(header + items + footer, page.nextUrl)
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
}

private fun Artlist.withFilteredCover(): Artlist = copy(cover = cover?.takeIf {
    IllustFeedItem.of(it) != null
})

internal data class ArtlistEditorState(
    val loading: Boolean = false,
    val saving: Boolean = false,
    val uploadProgress: Int? = null,
    val localCoverPath: String? = null,
    val serverCoverMediaId: String? = null,
    val serverCoverImage: ArtlistCoverImage? = null,
    val fallbackCover: Illust? = null,
    val coverCleared: Boolean = false,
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

    private fun savedCoverResume(): MediaUploadResume? =
        saved.get<String>("draft_cover_resume_json")?.let { json ->
            runCatching { gson.fromJson(json, MediaUploadResume::class.java) }.getOrNull()
        }

    private fun initialState(): ArtlistEditorState = ArtlistEditorState(
        localCoverPath = savedLocalCoverPath,
        serverCoverMediaId = savedServerCoverMediaId,
        serverCoverImage = savedServerCoverImage,
        fallbackCover = savedFallbackCover,
        coverCleared = savedCoverCleared,
    )

    private val mutable = MutableStateFlow(initialState())
    val state = mutable.asStateFlow()

    init { if (listId > 0 && saved.get<Boolean>("draft_loaded") != true) load() }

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
                saved["draft_loaded"] = true
                mutable.value = mutable.value.copy(
                    loading = false,
                    serverCoverMediaId = item.coverMediaId,
                    serverCoverImage = item.coverImage,
                    fallbackCover = item.cover,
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
                        ),
                    )
                } else {
                    ArtlistRepository.create(
                        uid,
                        ArtlistCreate(title, body, owner, requestId, coverMediaId = uploadedMediaId),
                    )
                }
                if (listId == 0L) {
                    saved["created_list_id"] = item.id
                    // A lost create response can be replayed after the user has amended the draft.
                    if (item.name != title ||
                        item.description != body ||
                        (uploadedMediaId != null && item.coverMediaId != uploadedMediaId)
                    ) {
                        item = ArtlistRepository.edit(
                            uid,
                            item.id,
                            ArtlistEdit(
                                name = title,
                                description = body,
                                coverMediaId = uploadedMediaId,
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
