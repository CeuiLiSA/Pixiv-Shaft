package ceui.pixiv.ui.folder

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.pixiv.db.folder.FolderItemSnapshot
import ceui.pixiv.db.folder.FolderMaterial
import ceui.pixiv.db.folder.FolderOverviewFilter
import ceui.pixiv.db.folder.FolderSortMode
import ceui.pixiv.db.folder.UserFolderEntity
import ceui.pixiv.db.folder.UserFolderRepository
import ceui.pixiv.db.folder.UserFolderSummary
import ceui.pixiv.session.SessionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class FoldersUiState(
    val allFolders: List<UserFolderSummary> = emptyList(),
    val visibleFolders: List<UserFolderSummary> = emptyList(),
    val filter: FolderOverviewFilter = FolderOverviewFilter.ALL,
    val sortMode: FolderSortMode = FolderSortMode.CUSTOM,
    val unfiledArtistCount: Int = 0,
    val totalDistinctItems: Int = 0,
    val openFolderId: Long? = null,
    val syncing: Boolean = false,
    val initialSyncDone: Boolean = false,
    val loggedIn: Boolean = true,
)

sealed interface FoldersUiEvent {
    data class Toast(
        val message: String? = null,
        @StringRes val fallbackRes: Int = R.string.folders_err_action_failed,
    ) : FoldersUiEvent
    data class OpenDetail(val folderId: Long) : FoldersUiEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FoldersViewModel @Inject constructor(
    private val repository: UserFolderRepository,
    private val sessionManager: SessionManager,
) : ViewModel() {

    private val ownerUid: Long get() = sessionManager.loggedInUid
    private val ownerUidState = MutableStateFlow(sessionManager.loggedInUid)

    private val filterState = MutableStateFlow(FolderOverviewFilter.ALL)
    private val sortState = MutableStateFlow(FolderSortMode.CUSTOM)
    private val openFolderIdState = MutableStateFlow<Long?>(null)
    private val unfiledCountState = MutableStateFlow(0)
    private val initialSyncDoneState = MutableStateFlow(sessionManager.loggedInUid <= 0L)

    private val _events = MutableSharedFlow<FoldersUiEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<FoldersUiEvent> = _events.asSharedFlow()

    private val summariesAndDistinctFlow = ownerUidState.flatMapLatest { uid ->
        combine(
            repository.observeFolderSummaries(uid),
            repository.observeDistinctItemCount(uid),
        ) { folders, distinctCount -> Triple(uid, folders, distinctCount) }
    }

    val uiState: StateFlow<FoldersUiState> = combine(
        summariesAndDistinctFlow,
        filterState,
        sortState,
        openFolderIdState,
        combine(
            unfiledCountState,
            repository.syncing,
            initialSyncDoneState,
        ) { unfiled, syncing, initDone -> Triple(unfiled, syncing, initDone) },
    ) { (uid, folders, distinctCount), filter, sortMode, openId, (unfiled, syncing, initDone) ->
        val filtered = when (filter) {
            FolderOverviewFilter.ALL -> folders
            FolderOverviewFilter.HAS_ARTISTS -> folders.filter { it.artistCount > 0 }
            FolderOverviewFilter.HAS_COLLECTIONS -> folders.filter { it.collectionCount > 0 }
        }
        val sorted = when (sortMode) {
            FolderSortMode.CUSTOM -> filtered.sortedWith(
                compareBy<UserFolderSummary> { it.folder.sortOrder }
                    .thenByDescending { it.folder.updatedAt }
                    .thenByDescending { it.id },
            )
            FolderSortMode.RECENT_UPDATED -> filtered.sortedByDescending { it.folder.updatedAt }
            FolderSortMode.MOST_ITEMS -> filtered.sortedWith(
                compareByDescending<UserFolderSummary> { it.itemCount }
                    .thenByDescending { it.folder.updatedAt },
            )
            FolderSortMode.NAME_ASC -> filtered.sortedBy { it.name.lowercase() }
        }
        val validOpenId = openId?.takeIf { id -> sorted.any { it.id == id } }
        FoldersUiState(
            allFolders = folders,
            visibleFolders = sorted,
            filter = filter,
            sortMode = sortMode,
            unfiledArtistCount = unfiled,
            totalDistinctItems = distinctCount,
            openFolderId = validOpenId,
            syncing = syncing,
            initialSyncDone = initDone || folders.isNotEmpty(),
            loggedIn = uid > 0L,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = FoldersUiState(loggedIn = ownerUid > 0L, initialSyncDone = ownerUid <= 0L),
    )

    init {
        refresh(force = false)
    }

    fun refresh(force: Boolean = true) {
        val uid = ownerUid
        ownerUidState.value = uid
        if (uid <= 0L) {
            initialSyncDoneState.value = true
            return
        }
        viewModelScope.launch {
            try {
                repository.syncFromServer(uid, force = force)
                    .onFailure { err ->
                        if (force) {
                            _events.tryEmit(FoldersUiEvent.Toast(err.message))
                        }
                    }
            } finally {
                initialSyncDoneState.value = true
            }
            refreshUnfiledCount()
        }
    }

    fun refreshUnfiledCount() {
        val uid = ownerUid
        if (uid <= 0L) return
        viewModelScope.launch {
            unfiledCountState.value = repository.countUnfiledFollowingArtists(uid)
        }
    }

    fun setFilter(filter: FolderOverviewFilter) {
        filterState.value = filter
        openFolderIdState.value = null
    }

    fun setSortMode(mode: FolderSortMode) {
        sortState.value = mode
    }

    fun setOpenFolder(folderId: Long?) {
        openFolderIdState.value = folderId
    }

    fun toggleOpenFolder(folderId: Long) {
        openFolderIdState.value = if (openFolderIdState.value == folderId) null else folderId
    }

    suspend fun createFolderResult(
        name: String,
        description: String,
        colorHex: String,
        material: FolderMaterial,
        requestId: String,
        openAfterCreate: Boolean = false,
    ): Result<UserFolderEntity> {
        val result = repository.createFolder(
            name = name,
            description = description,
            colorHex = colorHex,
            material = material,
            requestId = requestId,
        )
        result.onSuccess { entity ->
            if (openAfterCreate) {
                _events.tryEmit(FoldersUiEvent.OpenDetail(entity.id))
            }
        }
        return result
    }

    suspend fun updateFolderResult(
        folderId: Long,
        name: String,
        description: String,
        colorHex: String,
        material: FolderMaterial,
    ): Result<UserFolderEntity> = repository.updateFolder(
        folderId = folderId,
        name = name,
        description = description,
        colorHex = colorHex,
        material = material,
    )

    fun createFolder(
        name: String,
        description: String,
        colorHex: String,
        material: FolderMaterial,
        openAfterCreate: Boolean = false,
        onCreated: ((UserFolderEntity) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repository.createFolder(
                name = name,
                description = description,
                colorHex = colorHex,
                material = material,
            ).onSuccess { entity ->
                onCreated?.invoke(entity)
                if (openAfterCreate) {
                    _events.tryEmit(FoldersUiEvent.OpenDetail(entity.id))
                }
            }.onFailure { err ->
                _events.tryEmit(FoldersUiEvent.Toast(err.message))
            }
        }
    }

    fun updateFolder(
        folderId: Long,
        name: String,
        description: String,
        colorHex: String,
        material: FolderMaterial,
        onDone: (() -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repository.updateFolder(
                folderId = folderId,
                name = name,
                description = description,
                colorHex = colorHex,
                material = material,
            ).onSuccess {
                onDone?.invoke()
            }.onFailure { err ->
                _events.tryEmit(FoldersUiEvent.Toast(err.message))
            }
        }
    }

    fun deleteFolder(folderId: Long, onDeleted: (() -> Unit)? = null) {
        viewModelScope.launch {
            repository.deleteFolder(folderId)
                .onSuccess {
                    if (openFolderIdState.value == folderId) {
                        openFolderIdState.value = null
                    }
                    refreshUnfiledCount()
                    onDeleted?.invoke()
                }
                .onFailure { err ->
                    _events.tryEmit(FoldersUiEvent.Toast(err.message))
                }
        }
    }

    fun moveFolder(folderId: Long, delta: Int) {
        val current = uiState.value.allFolders.sortedWith(
            compareBy<UserFolderSummary> { it.folder.sortOrder }
                .thenByDescending { it.folder.updatedAt }
                .thenByDescending { it.id },
        )
        val idx = current.indexOfFirst { it.id == folderId }
        if (idx < 0) return
        val targetIdx = (idx + delta).coerceIn(0, current.lastIndex)
        if (targetIdx == idx) return
        val reordered = current.map { it.id }.toMutableList()
        val moved = reordered.removeAt(idx)
        reordered.add(targetIdx, moved)
        sortState.value = FolderSortMode.CUSTOM
        viewModelScope.launch {
            repository.reorderFolders(reordered)
                .onFailure { err ->
                    _events.tryEmit(FoldersUiEvent.Toast(err.message))
                }
        }
    }

    suspend fun updateFolderItemsResult(
        folderId: Long,
        add: List<FolderItemSnapshot>,
        removeKeys: List<String>,
    ): Result<UserFolderSummary> {
        val result = repository.updateFolderItems(folderId, add = add, removeKeys = removeKeys)
        if (result.isSuccess) {
            refreshUnfiledCount()
        }
        return result
    }

    fun updateFolderItems(
        folderId: Long,
        add: List<FolderItemSnapshot>,
        removeKeys: List<String>,
        onDone: (() -> Unit)? = null,
    ) {
        viewModelScope.launch {
            updateFolderItemsResult(folderId, add = add, removeKeys = removeKeys)
                .onSuccess { onDone?.invoke() }
                .onFailure { err ->
                    _events.tryEmit(FoldersUiEvent.Toast(err.message))
                }
        }
    }
}
