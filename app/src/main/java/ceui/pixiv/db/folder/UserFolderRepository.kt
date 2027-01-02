package ceui.pixiv.db.folder

import android.content.Context
import ceui.lisa.R
import ceui.lisa.utils.Params
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.mirror.BookmarkMirrorDao
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.Artlist
import ceui.pixiv.ui.artlist.ArtlistApi
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.Response
import timber.log.Timber

/** 文件夹云端接口业务错误，携带可读文案与后端错误码。 */
class FolderApiException(
    val code: String,
    val httpStatus: Int,
    message: String,
) : IOException(message)

/**
 * 统一自定义文件夹仓库（#1463）。
 *
 * 云端 `/v1/folders` 为真源；本地 Room（`user_folder_table` / `user_folder_item_table`）为账号隔离
 * 镜像缓存。一个文件夹内可同时归类已关注画师（`artist`）、画单（`artlist`）与 Pixiv 收藏标签
 * （`bookmark_tag`）。所有写操作直写云端成功后同步落地本地镜像；读取一律观察 Room Flow。
 */
@Singleton
class UserFolderRepository @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val dao: UserFolderDao,
    private val mirrorDao: BookmarkMirrorDao,
    private val folderApiProvider: Provider<UserFolderApi>,
    private val artlistApiProvider: Provider<ArtlistApi>,
    private val appApiProvider: Provider<API>,
    private val sessionManager: SessionManager,
) {
    private val syncMutex = Mutex()
    private val lastSyncedAtByUid = ConcurrentHashMap<Long, Long>()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val _lastSyncError = MutableStateFlow<String?>(null)
    val lastSyncError: StateFlow<String?> = _lastSyncError.asStateFlow()

    private fun currentUid(): Long = sessionManager.loggedInUid

    private fun userShelfKeys(ownerUid: Long): List<String> = listOf(
        BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key,
        BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key,
    )

    private fun bookmarkShelfKey(ownerUid: Long, workType: String, restrict: String): String {
        val contentType = if (workType.equals("novel", ignoreCase = true)) {
            MirrorContentType.NOVEL
        } else {
            MirrorContentType.ILLUST
        }
        val r = if (restrict.equals("private", ignoreCase = true)) {
            MirrorRestrict.PRIVATE
        } else {
            MirrorRestrict.PUBLIC
        }
        return BookmarkShelf(ownerUid, contentType, r).key
    }

    // ─────────────────────────── 观察流（Room 真源镜像） ───────────────────────────

    fun observeFolderSummaries(ownerUid: Long = currentUid()): Flow<List<UserFolderSummary>> {
        if (ownerUid <= 0L) return MutableStateFlow(emptyList())
        return combine(
            dao.observeFolders(ownerUid),
            dao.observeOwnerItems(ownerUid),
        ) { folders, items ->
            val itemsByFolder = items.groupBy { it.folderId }
            folders.map { folder ->
                val folderItems = itemsByFolder[folder.id].orEmpty()
                buildSummary(folder, folderItems)
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeFolderSummary(folderId: Long, ownerUid: Long = currentUid()): Flow<UserFolderSummary?> {
        if (ownerUid <= 0L || folderId <= 0L) return MutableStateFlow(null)
        return combine(
            dao.observeFolder(ownerUid, folderId),
            dao.observeFolderItems(ownerUid, folderId),
        ) { folder, items ->
            folder?.let { buildSummary(it, items) }
        }.flowOn(Dispatchers.IO)
    }

    fun observeFolderItems(folderId: Long, ownerUid: Long = currentUid()): Flow<List<UserFolderItemEntity>> {
        if (ownerUid <= 0L || folderId <= 0L) return MutableStateFlow(emptyList())
        return dao.observeFolderItems(ownerUid, folderId).flowOn(Dispatchers.IO)
    }

    fun observeItemFolderIds(itemKey: String, ownerUid: Long = currentUid()): Flow<Set<Long>> {
        if (ownerUid <= 0L || itemKey.isBlank()) return MutableStateFlow(emptySet())
        return dao.observeItemFolderIds(ownerUid, itemKey)
            .map { it.toSet() }
            .flowOn(Dispatchers.IO)
    }

    /** 批量观察所有画师所属文件夹徽章（`artistId -> List<FolderBadge>`），零 N+1。 */
    fun observeArtistBadges(ownerUid: Long = currentUid()): Flow<Map<Long, List<FolderBadge>>> {
        if (ownerUid <= 0L) return MutableStateFlow(emptyMap())
        return dao.observeBadgesByType(ownerUid, FolderItemType.ARTIST.apiValue)
            .map { rows ->
                val grouped = LinkedHashMap<Long, MutableList<FolderBadge>>()
                for (row in rows) {
                    val artistId = row.targetId.toLongOrNull() ?: continue
                    grouped.getOrPut(artistId) { ArrayList(2) }.add(
                        FolderBadge(
                            folderId = row.folderId,
                            name = row.folderName,
                            colorHex = row.colorHex,
                            material = FolderMaterial.fromCode(row.material),
                        ),
                    )
                }
                grouped
            }
            .flowOn(Dispatchers.IO)
    }

    /** 批量观察指定类型对象所属文件夹徽章（`itemKey -> List<FolderBadge>`）。 */
    fun observeItemBadges(
        itemType: FolderItemType,
        ownerUid: Long = currentUid(),
    ): Flow<Map<String, List<FolderBadge>>> {
        if (ownerUid <= 0L) return MutableStateFlow(emptyMap())
        return dao.observeBadgesByType(ownerUid, itemType.apiValue)
            .map { rows ->
                val grouped = LinkedHashMap<String, MutableList<FolderBadge>>()
                for (row in rows) {
                    grouped.getOrPut(row.itemKey) { ArrayList(2) }.add(
                        FolderBadge(
                            folderId = row.folderId,
                            name = row.folderName,
                            colorHex = row.colorHex,
                            material = FolderMaterial.fromCode(row.material),
                        ),
                    )
                }
                grouped
            }
            .flowOn(Dispatchers.IO)
    }

    suspend fun countUnfiledFollowingArtists(ownerUid: Long = currentUid()): Int =
        withContext(Dispatchers.IO) {
            if (ownerUid <= 0L) return@withContext 0
            mirrorDao.countUnfiledFollowingArtists(userShelfKeys(ownerUid), ownerUid)
        }

    suspend fun listItemFolderIds(itemKey: String, ownerUid: Long = currentUid()): Set<Long> =
        withContext(Dispatchers.IO) {
            if (ownerUid <= 0L || itemKey.isBlank()) return@withContext emptySet()
            dao.listItemFolderIdsSync(ownerUid, itemKey).toSet()
        }

    suspend fun listFolderItemKeys(folderId: Long, ownerUid: Long = currentUid()): Set<String> =
        withContext(Dispatchers.IO) {
            if (ownerUid <= 0L || folderId <= 0L) return@withContext emptySet()
            dao.listFolderItemsSync(ownerUid, folderId).map { it.itemKey }.toSet()
        }

    fun observeDistinctItemCount(ownerUid: Long = currentUid()): Flow<Int> {
        if (ownerUid <= 0L) return MutableStateFlow(0)
        return dao.observeDistinctItemCount(ownerUid).flowOn(Dispatchers.IO)
    }

    suspend fun findFolder(folderId: Long, ownerUid: Long = currentUid()): UserFolderEntity? =
        withContext(Dispatchers.IO) {
            if (ownerUid <= 0L || folderId <= 0L) return@withContext null
            dao.findFolderSync(ownerUid, folderId)
        }

    // ─────────────────────────── 云端同步与写入 ───────────────────────────

    /**
     * 拉取云端全部文件夹与成员快照并原子写入本地 Room 镜像。
     * 同一账号短时间内重复调用走单飞冷却（`force = true` 强制刷新）。
     */
    suspend fun syncFromServer(ownerUid: Long = currentUid(), force: Boolean = false): Result<Unit> {
        if (ownerUid <= 0L) return Result.success(Unit)
        return syncMutex.withLock {
            val now = System.currentTimeMillis()
            val last = lastSyncedAtByUid[ownerUid] ?: 0L
            if (!force && now - last < SYNC_COOLDOWN_MS) {
                return@withLock Result.success(Unit)
            }
            _syncing.value = true
            try {
                if (ownerUid != currentUid()) {
                    return@withLock Result.success(Unit)
                }
                val payload = requireBody(folderApiProvider.get().list(uid = ownerUid, includeItems = 1))
                if (ownerUid != currentUid() || payload.folders.any { it.uid > 0L && it.uid != ownerUid }) {
                    return@withLock Result.success(Unit)
                }
                val folderEntities = payload.folders.map { it.toEntity(ownerUid) }
                val itemEntities = payload.folders.flatMap { dto ->
                    val source = dto.items ?: dto.previewCards
                    source.map { it.toEntity(dto.id, ownerUid) }
                }
                withContext(Dispatchers.IO) {
                    dao.replaceOwnerSnapshot(ownerUid, folderEntities, itemEntities)
                }
                lastSyncedAtByUid[ownerUid] = System.currentTimeMillis()
                _lastSyncError.value = null
                Result.success(Unit)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.w(e, "UserFolderRepository: syncFromServer failed")
                _lastSyncError.value = e.message
                Result.failure(e)
            } finally {
                _syncing.value = false
            }
        }
    }

    suspend fun syncFolderDetail(folderId: Long, ownerUid: Long = currentUid()): Result<UserFolderSummary> {
        if (ownerUid <= 0L || folderId <= 0L) {
            return Result.failure(
                FolderApiException("invalid_parameter", 400, appContext.getString(R.string.folders_err_invalid_folder)),
            )
        }
        return runSuspendCatching {
            requireUid(ownerUid)
            val detail = try {
                requireBody(folderApiProvider.get().get(folderId = folderId, uid = ownerUid))
            } catch (e: FolderApiException) {
                if (e.code == "folder_not_found") {
                    withContext(Dispatchers.IO) {
                        dao.deleteFolder(ownerUid, folderId)
                    }
                }
                throw e
            }
            requireUid(ownerUid)
            if (detail.folder.uid > 0L && detail.folder.uid != ownerUid) {
                throw FolderApiException("uid_forbidden", 403, appContext.getString(R.string.folders_err_account_switched))
            }
            val folderEntity = detail.folder.toEntity(ownerUid)
            val itemEntities = detail.items.map { it.toEntity(folderEntity.id, ownerUid) }
            withContext(Dispatchers.IO) {
                dao.replaceFolderWithItems(ownerUid, folderEntity, itemEntities)
            }
            buildSummary(folderEntity, itemEntities)
        }
    }

    suspend fun createFolder(
        name: String,
        description: String = "",
        colorHex: String = "",
        material: FolderMaterial = FolderMaterial.SOLID,
        requestId: String = UUID.randomUUID().toString(),
        ownerUid: Long = currentUid(),
    ): Result<UserFolderEntity> = runSuspendCatching {
        requireUid(ownerUid)
        val dto = requireBody(
            folderApiProvider.get().create(
                uid = ownerUid,
                body = FolderCreateRequest(
                    name = name.trim(),
                    description = description.trim(),
                    colorHex = colorHex.trim(),
                    material = material.code,
                    requestId = requestId,
                ),
            ),
        )
        requireUid(ownerUid)
        val entity = dto.toEntity(ownerUid)
        withContext(Dispatchers.IO) {
            dao.upsertFolder(entity)
        }
        entity
    }

    suspend fun updateFolder(
        folderId: Long,
        name: String? = null,
        description: String? = null,
        colorHex: String? = null,
        material: FolderMaterial? = null,
        sortOrder: Int? = null,
        ownerUid: Long = currentUid(),
    ): Result<UserFolderEntity> = runSuspendCatching {
        requireUid(ownerUid)
        val dto = requireBody(
            folderApiProvider.get().update(
                folderId = folderId,
                uid = ownerUid,
                body = FolderUpdateRequest(
                    name = name?.trim(),
                    description = description?.trim(),
                    colorHex = colorHex?.trim(),
                    material = material?.code,
                    sortOrder = sortOrder,
                ),
            ),
        )
        requireUid(ownerUid)
        val entity = dto.toEntity(ownerUid)
        withContext(Dispatchers.IO) {
            dao.upsertFolder(entity)
        }
        entity
    }

    suspend fun deleteFolder(folderId: Long, ownerUid: Long = currentUid()): Result<Unit> = runSuspendCatching {
        requireUid(ownerUid)
        requireBody(folderApiProvider.get().delete(folderId = folderId, uid = ownerUid))
        requireUid(ownerUid)
        withContext(Dispatchers.IO) {
            dao.deleteFolder(ownerUid, folderId)
        }
    }

    suspend fun reorderFolders(orderedIds: List<Long>, ownerUid: Long = currentUid()): Result<Unit> = runSuspendCatching {
        requireUid(ownerUid)
        val resp = requireBody(
            folderApiProvider.get().reorder(
                uid = ownerUid,
                body = FolderReorderRequest(folderIds = orderedIds),
            ),
        )
        requireUid(ownerUid)
        val entities = resp.folders.map { it.toEntity(ownerUid) }
        withContext(Dispatchers.IO) {
            if (entities.isNotEmpty()) {
                dao.upsertFolders(entities)
            }
        }
    }

    suspend fun updateFolderItems(
        folderId: Long,
        add: List<FolderItemSnapshot> = emptyList(),
        removeKeys: List<String> = emptyList(),
        ownerUid: Long = currentUid(),
    ): Result<UserFolderSummary> = runSuspendCatching {
        requireUid(ownerUid)
        val enrichedAdd = enrichSnapshotsWithLocalPreviews(ownerUid, add)
        val addPayloads = enrichedAdd.map { it.toApiPayload() }
        val dedupedRemove = removeKeys.distinct()
        val api = folderApiProvider.get()

        // 单次请求遵循后端 MAX_BATCH_ITEMS=200 上限；超出时按 ≤150 分批（先删后增以释放容量）。
        var latestDetail: FolderDetailResponse? = null
        if (addPayloads.size + dedupedRemove.size <= BATCH_CHUNK_SIZE) {
            latestDetail = requireBody(
                api.updateItems(
                    folderId = folderId,
                    uid = ownerUid,
                    body = FolderUpdateItemsRequest(add = addPayloads, removeKeys = dedupedRemove),
                ),
            )
        } else {
            for (chunk in dedupedRemove.chunked(BATCH_CHUNK_SIZE)) {
                requireUid(ownerUid)
                latestDetail = requireBody(
                    api.updateItems(
                        folderId = folderId,
                        uid = ownerUid,
                        body = FolderUpdateItemsRequest(removeKeys = chunk),
                    ),
                )
            }
            for (chunk in addPayloads.chunked(BATCH_CHUNK_SIZE)) {
                requireUid(ownerUid)
                latestDetail = requireBody(
                    api.updateItems(
                        folderId = folderId,
                        uid = ownerUid,
                        body = FolderUpdateItemsRequest(add = chunk),
                    ),
                )
            }
        }

        val detail = latestDetail ?: requireBody(api.get(folderId = folderId, uid = ownerUid))
        requireUid(ownerUid)
        val folderEntity = detail.folder.toEntity(ownerUid)
        val itemEntities = detail.items.map { it.toEntity(folderEntity.id, ownerUid) }
        withContext(Dispatchers.IO) {
            dao.replaceFolderWithItems(ownerUid, folderEntity, itemEntities)
        }
        buildSummary(folderEntity, itemEntities)
    }

    suspend fun removeItemFromFolder(
        folderId: Long,
        itemKey: String,
        ownerUid: Long = currentUid(),
    ): Result<Unit> = runSuspendCatching {
        requireUid(ownerUid)
        requireBody(
            folderApiProvider.get().removeItem(
                folderId = folderId,
                uid = ownerUid,
                itemKey = itemKey,
            ),
        )
        requireUid(ownerUid)
        val now = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            dao.deleteItem(ownerUid, folderId, itemKey)
            dao.touchFolders(ownerUid, listOf(folderId), now)
        }
    }

    suspend fun restoreItemToFolder(
        folderId: Long,
        snapshot: FolderItemSnapshot,
        ownerUid: Long = currentUid(),
    ): Result<UserFolderSummary> = updateFolderItems(
        folderId = folderId,
        add = listOf(snapshot),
        ownerUid = ownerUid,
    )

    suspend fun setItemFolders(
        snapshot: FolderItemSnapshot,
        targetFolderIds: List<Long>,
        ownerUid: Long = currentUid(),
    ): Result<Set<Long>> = runSuspendCatching {
        requireUid(ownerUid)
        val enriched = enrichSnapshotsWithLocalPreviews(ownerUid, listOf(snapshot)).first()
        val resp = requireBody(
            folderApiProvider.get().setItemMemberships(
                uid = ownerUid,
                body = FolderItemMembershipsRequest(
                    item = enriched.toApiPayload(),
                    folderIds = targetFolderIds.distinct(),
                ),
            ),
        )
        requireUid(ownerUid)
        val now = System.currentTimeMillis()
        val needsFullSync = withContext(Dispatchers.IO) {
            dao.replaceItemMemberships(
                ownerUid = ownerUid,
                itemKey = resp.itemKey.ifBlank { enriched.itemKey },
                targetFolderIds = resp.folderIds,
                snapshot = enriched,
                timestampMs = now,
            )
        }
        if (needsFullSync) {
            syncFromServer(ownerUid, force = true)
        }
        resp.folderIds.toSet()
    }

    /** 账号切换或登出清数据时级联清理该账号的全部本地文件夹镜像。 */
    fun purgeOwnerSync(ownerUid: Long) {
        if (ownerUid <= 0L) return
        lastSyncedAtByUid.remove(ownerUid)
        dao.purgeOwner(ownerUid)
    }

    // ─────────────────────────── 水合与统一多选候选项加载 ───────────────────────────

    /**
     * 将文件夹里的 `artist` 成员水合为完整 [UserPreview]（优先取关注镜像中的完整 3 作品预览，
     * 镜像缺失时用云端快照构造兜底卡片，确保始终立即可见）。
     */
    suspend fun hydrateArtistUserPreviews(
        items: List<UserFolderItemEntity>,
        ownerUid: Long = currentUid(),
    ): Map<Long, UserPreview> = withContext(Dispatchers.IO) {
        val artistItems = items.filter { it.type == FolderItemType.ARTIST }
        if (artistItems.isEmpty()) return@withContext emptyMap()
        val artistIds = artistItems.mapNotNull { it.numericTargetId }.distinct()
        val mirroredById = HashMap<Long, UserPreview>()
        if (ownerUid > 0L && artistIds.isNotEmpty()) {
            val shelves = userShelfKeys(ownerUid)
            for (chunk in artistIds.chunked(400)) {
                val rows = mirrorDao.findFollowingRowsByArtistIds(shelves, chunk)
                for (row in rows) {
                    if (mirroredById.containsKey(row.targetId)) continue
                    runCatching {
                        folderGson.fromJson(row.payloadJson, UserPreview::class.java)
                    }.getOrNull()?.let { parsed ->
                        mirroredById[row.targetId] = parsed
                    }
                }
            }
        }
        val result = LinkedHashMap<Long, UserPreview>(artistItems.size)
        for (item in artistItems) {
            val artistId = item.numericTargetId ?: continue
            result[artistId] = mirroredById[artistId] ?: syntheticUserPreview(item, artistId)
        }
        result
    }

    /**
     * 加载「添加内容 → 已关注画师」候选项列表：
     * 优先读本地关注镜像（零网络延迟、支持数千画师）；若本地镜像尚未同步，
     * 自动兜底分页拉取 Pixiv 公开关注列表（最多 5 页 / 150 位），消除首次使用死胡同。
     */
    suspend fun loadFollowedArtistCandidates(
        ownerUid: Long = currentUid(),
    ): Result<List<FolderPickerCandidate>> = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L) return@withContext Result.success(emptyList())
        val rows = mirrorDao.findFollowingRowsForPicker(userShelfKeys(ownerUid))
        if (rows.isNotEmpty()) {
            val seen = HashSet<Long>(rows.size)
            val candidates = ArrayList<FolderPickerCandidate>(rows.size)
            for (row in rows) {
                if (!seen.add(row.targetId)) continue
                val preview = runCatching {
                    folderGson.fromJson(row.payloadJson, UserPreview::class.java)
                }.getOrNull()
                val snapshot = if (preview != null && preview.user != null) {
                    FolderItemSnapshot.fromUserPreview(preview)
                } else {
                    FolderItemSnapshot.fromArtist(
                        artistId = row.targetId,
                        name = row.authorName.ifBlank { "ID ${row.targetId}" },
                    )
                }
                candidates.add(
                    FolderPickerCandidate(
                        snapshot = snapshot,
                        secondaryLabel = snapshot.subtitle,
                        searchText = "${snapshot.title} ${snapshot.subtitle} ${snapshot.targetId}".lowercase(Locale.ROOT),
                    ),
                )
            }
            return@withContext Result.success(candidates)
        }

        // 本地关注镜像为空时，兜底直拉 Pixiv 公开关注（不触碰悄悄关注，严守隐私边界）
        runSuspendCatching {
            val api = appApiProvider.get()
            val seen = HashSet<Long>()
            val candidates = ArrayList<FolderPickerCandidate>()
            var offset: Int? = null
            var pages = 0
            while (pages < FALLBACK_FOLLOWING_MAX_PAGES) {
                val resp = api.getFollowUser(ownerUid, Params.TYPE_PUBLIC, offset)
                val list = resp.list.orEmpty()
                if (list.isEmpty()) break
                for (preview in list) {
                    val user = preview.user ?: continue
                    if (user.id <= 0L || !seen.add(user.id)) continue
                    val snapshot = FolderItemSnapshot.fromUserPreview(
                        UserPreview(
                            user = user,
                            illusts = preview.illusts.orEmpty(),
                            novels = preview.novels.orEmpty(),
                        ),
                    )
                    candidates.add(
                        FolderPickerCandidate(
                            snapshot = snapshot,
                            secondaryLabel = snapshot.subtitle,
                            searchText = "${snapshot.title} ${snapshot.subtitle} ${snapshot.targetId}".lowercase(Locale.ROOT),
                        ),
                    )
                }
                if (resp.nextUrl.isNullOrBlank()) break
                offset = (offset ?: 0) + list.size
                pages++
            }
            candidates
        }
    }

    /** 加载「添加内容 → 画单」候选项列表（当前用户的自建 + 收藏画单）。 */
    suspend fun loadArtlistCandidates(
        ownerUid: Long = currentUid(),
    ): Result<List<FolderPickerCandidate>> = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L) return@withContext Result.success(emptyList())
        val api = artlistApiProvider.get()
        val collected = LinkedHashMap<Long, Artlist>()
        var succeededScopes = 0
        var lastError: Throwable? = null
        for (scope in listOf("mine", "saved")) {
            runCatching {
                var before: Long? = null
                var pages = 0
                while (pages < 4) {
                    val resp = api.lists(
                        scope = scope,
                        before = before,
                        r18 = 1,
                        contains = null,
                    )
                    if (!resp.isSuccessful) {
                        if (pages == 0) {
                            throw FolderApiException(
                                "http_${resp.code()}",
                                resp.code(),
                                appContext.getString(R.string.folders_err_sync_http, resp.code()),
                            )
                        }
                        break
                    }
                    val page = resp.body() ?: break
                    for (artlist in page.items) {
                        collected.putIfAbsent(artlist.id, artlist)
                    }
                    before = page.nextBefore
                    if (before == null || page.items.isEmpty()) break
                    pages++
                }
                succeededScopes++
            }.onFailure { e ->
                if (e is CancellationException) throw e
                lastError = e
                Timber.w(e, "UserFolderRepository: loadArtlistCandidates scope=%s failed", scope)
            }
        }
        if (succeededScopes == 0 && lastError != null) {
            return@withContext Result.failure(lastError!!)
        }
        val candidates = collected.values.map { artlist ->
            val snapshot = FolderItemSnapshot.fromArtlist(artlist, ownerUid)
            val mineTag = appContext.getString(
                if (artlist.uid == ownerUid) R.string.folders_badge_artlist_mine else R.string.folders_badge_artlist_saved,
            )
            FolderPickerCandidate(
                snapshot = snapshot,
                secondaryLabel = "${artlist.workCount} · ${artlist.ownerName}",
                badgeText = mineTag,
                searchText = "${artlist.name} ${artlist.ownerName} ${artlist.description}".lowercase(Locale.ROOT),
            )
        }
        Result.success(candidates)
    }

    /**
     * 加载「添加内容 → 收藏标签」候选项列表。
     *
     * 1. 优先拉取 Pixiv 真实用户收藏标签（`bookmark-tags/illust` 与 `bookmark-tags/novel` + `getNextTags`
     *    翻页，标记 `source = "pixiv"`，并优先用本地收藏镜像补一张作品缩略图），确保用户自己的 Pixiv
     *    收藏分类始终排在最前且打开时直达真实 Pixiv 收藏标签接口；
     * 2. 再合并本地收藏镜像中的作品标签（`source = "mirror"`，去重追加），让从未使用过 Pixiv
     *    收藏标签的用户也能按常用收藏作品标签归类。
     */
    suspend fun loadBookmarkTagCandidates(
        ownerUid: Long = currentUid(),
    ): Result<List<FolderPickerCandidate>> = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L) return@withContext Result.success(emptyList())
        val byKey = LinkedHashMap<String, FolderPickerCandidate>()

        val shelfConfigs = listOf(
            Triple(MirrorContentType.ILLUST, MirrorRestrict.PUBLIC, "illust" to "public"),
            Triple(MirrorContentType.ILLUST, MirrorRestrict.PRIVATE, "illust" to "private"),
            Triple(MirrorContentType.NOVEL, MirrorRestrict.PUBLIC, "novel" to "public"),
            Triple(MirrorContentType.NOVEL, MirrorRestrict.PRIVATE, "novel" to "private"),
        )

        val api = appApiProvider.get()
        var pixivSucceeded = 0
        var lastPixivError: Throwable? = null

        // 1. 优先拉取真实 Pixiv 用户收藏标签（含翻页；未访问过悄悄书架时绝不静默请求悄悄接口）
        for ((contentType, restrict, pair) in shelfConfigs) {
            val (workType, restrictApi) = pair
            val shelfKey = BookmarkShelf(ownerUid, contentType, restrict).key
            val allowPrivateFetch = restrict == MirrorRestrict.PUBLIC || mirrorDao.findState(shelfKey) != null
            if (!allowPrivateFetch) continue

            val fetchResult = runSuspendCatching {
                val collected = ArrayList<ceui.lisa.models.TagsBean>()
                val first = if (workType == "novel") {
                    api.getAllNovelBookmarkTags(ownerUid, restrictApi)
                } else {
                    api.getAllIllustBookmarkTags(ownerUid, restrictApi)
                }
                collected.addAll(first.list.orEmpty())
                var nextUrl = first.nextUrl
                var pages = 1
                while (!nextUrl.isNullOrBlank() && pages < BOOKMARK_TAG_MAX_PAGES) {
                    val nextPage = try {
                        api.getNextTags(nextUrl)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Timber.w(e, "UserFolderRepository: bookmark tag next page failed")
                        break
                    }
                    collected.addAll(nextPage.list.orEmpty())
                    nextUrl = nextPage.nextUrl
                    pages++
                }
                collected
            }
            fetchResult.onSuccess { tags ->
                pixivSucceeded++
                val badge = buildBookmarkTagBadge(workType, restrictApi)
                for (tagBean in tags) {
                    val tag = tagBean.name?.trim().orEmpty()
                    if (tag.isEmpty()) continue
                    val previewUrl = findTopBookmarkPreviewUrl(tag, workType, restrictApi, ownerUid)
                    val snapshot = FolderItemSnapshot.fromBookmarkTag(
                        tagName = tag,
                        workType = workType,
                        restrict = restrictApi,
                        count = tagBean.count.coerceAtLeast(0),
                        translatedName = tagBean.translated_name.orEmpty(),
                        previewImageUrl = previewUrl,
                        source = FolderItemKey.BOOKMARK_TAG_SOURCE_PIXIV,
                    )
                    byKey.putIfAbsent(
                        snapshot.itemKey,
                        FolderPickerCandidate(
                            snapshot = snapshot,
                            secondaryLabel = buildString {
                                if (!tagBean.translated_name.isNullOrBlank()) {
                                    append(tagBean.translated_name)
                                    if (tagBean.count > 0) append(" · ")
                                }
                                if (tagBean.count > 0) append(tagBean.count)
                            },
                            badgeText = badge,
                            searchText = "$tag ${tagBean.translated_name.orEmpty()} $badge".lowercase(Locale.ROOT),
                        ),
                    )
                }
            }.onFailure { err ->
                lastPixivError = err
                Timber.w(err, "UserFolderRepository: fetch Pixiv bookmark tags %s/%s failed", workType, restrictApi)
            }
        }

        // 2. 合并本地收藏镜像标签（零网络延迟、自带作品封面预览；同名以真实 Pixiv 收藏标签优先）
        var hasMirrorTags = false
        for ((contentType, restrict, pair) in shelfConfigs) {
            val shelfKey = BookmarkShelf(ownerUid, contentType, restrict).key
            val localRows = mirrorDao.findMirroredTagSummaries(shelfKey, limit = 160)
            if (localRows.isNotEmpty()) hasMirrorTags = true
            val badge = buildBookmarkTagBadge(pair.first, pair.second)
            for (row in localRows) {
                val tag = row.displayName.trim()
                if (tag.isEmpty()) continue
                val previewUrl = row.previewUrl ?: extractPreviewUrlFromPayload(row.legacyPayloadJson, contentType)
                val snapshot = FolderItemSnapshot.fromBookmarkTag(
                    tagName = tag,
                    workType = pair.first,
                    restrict = pair.second,
                    count = row.hitCount,
                    translatedName = row.translatedName,
                    previewImageUrl = previewUrl,
                    source = FolderItemKey.BOOKMARK_TAG_SOURCE_MIRROR,
                )
                byKey.putIfAbsent(
                    snapshot.itemKey,
                    FolderPickerCandidate(
                        snapshot = snapshot,
                        secondaryLabel = buildString {
                            if (row.translatedName.isNotBlank()) {
                                append(row.translatedName)
                                append(" · ")
                            }
                            append(row.hitCount)
                        },
                        badgeText = badge,
                        searchText = "$tag ${row.translatedName} $badge".lowercase(Locale.ROOT),
                    ),
                )
            }
        }

        if (pixivSucceeded == 0 && !hasMirrorTags && lastPixivError != null) {
            return@withContext Result.failure(lastPixivError!!)
        }
        Result.success(byKey.values.toList())
    }

    /** 为尚未带封面图的收藏标签项，从本地收藏镜像中补一张真实收藏作品缩略图。 */
    suspend fun findTopBookmarkPreviewUrl(
        tagName: String,
        workType: String,
        restrict: String,
        ownerUid: Long = currentUid(),
    ): String = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L || tagName.isBlank()) return@withContext ""
        val shelfKey = bookmarkShelfKey(ownerUid, workType, restrict)
        val sample = mirrorDao.findLatestPreviewForTag(shelfKey, tagName.trim().lowercase(Locale.ROOT))
            ?: return@withContext ""
        sample.previewUrl?.let { return@withContext it }
        val contentType = if (workType.equals("novel", ignoreCase = true)) {
            MirrorContentType.NOVEL
        } else {
            MirrorContentType.ILLUST
        }
        extractPreviewUrlFromPayload(sample.legacyPayloadJson, contentType)
    }

    // ─────────────────────────── 内部工具 ───────────────────────────

    private suspend fun enrichSnapshotsWithLocalPreviews(
        ownerUid: Long,
        snapshots: List<FolderItemSnapshot>,
    ): List<FolderItemSnapshot> = withContext(Dispatchers.IO) {
        if (ownerUid <= 0L || snapshots.isEmpty()) return@withContext snapshots
        val artistIdsNeedingPreview = snapshots
            .filter {
                it.itemType == FolderItemType.ARTIST &&
                    (it.previewImageUrl.isBlank() || it.avatarUrl.isBlank())
            }
            .mapNotNull { it.targetId.toLongOrNull() }
            .distinct()
        val artistMirrorById = HashMap<Long, FolderItemSnapshot>()
        if (artistIdsNeedingPreview.isNotEmpty()) {
            val shelves = userShelfKeys(ownerUid)
            for (chunk in artistIdsNeedingPreview.chunked(400)) {
                val rows = mirrorDao.findFollowingRowsByArtistIds(shelves, chunk)
                for (row in rows) {
                    if (artistMirrorById.containsKey(row.targetId)) continue
                    val parsed = runCatching {
                        folderGson.fromJson(row.payloadJson, UserPreview::class.java)
                    }.getOrNull()
                    if (parsed?.user != null) {
                        artistMirrorById[row.targetId] = FolderItemSnapshot.fromUserPreview(parsed)
                    }
                }
            }
        }

        snapshots.map { snap ->
            when {
                snap.itemType == FolderItemType.ARTIST &&
                    (snap.previewImageUrl.isBlank() || snap.avatarUrl.isBlank()) -> {
                    val mirrored = snap.targetId.toLongOrNull()?.let { artistMirrorById[it] }
                    if (mirrored != null) {
                        snap.copy(
                            avatarUrl = snap.avatarUrl.ifBlank { mirrored.avatarUrl },
                            previewImageUrl = snap.previewImageUrl.ifBlank { mirrored.previewImageUrl },
                            subtitle = snap.subtitle.ifBlank { mirrored.subtitle },
                        )
                    } else {
                        snap
                    }
                }

                snap.itemType == FolderItemType.BOOKMARK_TAG && snap.previewImageUrl.isBlank() -> {
                    val meta = FolderItemKey.parseBookmarkTagMeta(snap.metaJson)
                    val preview = findTopBookmarkPreviewUrl(
                        tagName = snap.targetId,
                        workType = meta.workType,
                        restrict = meta.restrict,
                        ownerUid = ownerUid,
                    )
                    if (preview.isNotBlank()) snap.copy(previewImageUrl = preview) else snap
                }

                else -> snap
            }
        }
    }

    private fun extractPreviewUrlFromPayload(
        payloadJson: String?,
        contentType: MirrorContentType,
    ): String {
        if (payloadJson.isNullOrBlank()) return ""
        return runCatching {
            if (contentType == MirrorContentType.NOVEL) {
                val novel = folderGson.fromJson(payloadJson, Novel::class.java)
                novel?.image_urls?.medium ?: novel?.image_urls?.square_medium ?: ""
            } else {
                val illust = folderGson.fromJson(payloadJson, Illust::class.java)
                illust?.image_urls?.medium ?: illust?.image_urls?.square_medium ?: ""
            }
        }.getOrDefault("")
    }

    private fun buildBookmarkTagBadge(workType: String, restrict: String): String {
        val resId = when {
            workType == "novel" && restrict == "private" -> R.string.folders_badge_btag_novel_private
            workType == "novel" -> R.string.folders_badge_btag_novel_public
            restrict == "private" -> R.string.folders_badge_btag_illust_private
            else -> R.string.folders_badge_btag_illust_public
        }
        return appContext.getString(resId)
    }

    private fun syntheticUserPreview(item: UserFolderItemEntity, artistId: Long): UserPreview {
        val cleanAccount = item.subtitle.removePrefix("@").ifBlank { null }
        val knownFollowState = ObjectPool.currentUserFollowed(artistId)
        val user = User(
            id = artistId,
            name = item.title.ifBlank { "ID $artistId" },
            account = cleanAccount,
            profile_image_urls = item.avatarUrl.takeIf { it.isNotBlank() }?.let { ImageUrls(medium = it) },
            is_followed = knownFollowState,
        )
        return UserPreview(user = user, illusts = emptyList(), novels = emptyList())
    }

    private fun buildSummary(
        folder: UserFolderEntity,
        items: List<UserFolderItemEntity>,
    ): UserFolderSummary {
        var artistCount = 0
        var artlistCount = 0
        var bookmarkTagCount = 0
        for (item in items) {
            when (item.type) {
                FolderItemType.ARTIST -> artistCount++
                FolderItemType.ARTLIST -> artlistCount++
                FolderItemType.BOOKMARK_TAG -> bookmarkTagCount++
            }
        }
        return UserFolderSummary(
            folder = folder,
            itemCount = items.size,
            artistCount = artistCount,
            artlistCount = artlistCount,
            bookmarkTagCount = bookmarkTagCount,
            previewCards = items.take(MAX_PREVIEW_CARDS).map { it.toPreview() },
        )
    }

    private fun requireUid(uid: Long) {
        if (uid <= 0L) {
            throw FolderApiException("auth_required", 401, appContext.getString(R.string.folders_err_auth_required))
        }
        if (uid != currentUid()) {
            throw FolderApiException("uid_forbidden", 403, appContext.getString(R.string.folders_err_account_switched))
        }
    }

    private suspend inline fun <T> runSuspendCatching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun <T> requireBody(response: Response<T>): T {
        if (response.isSuccessful) {
            return response.body()
                ?: throw FolderApiException("empty_body", response.code(), appContext.getString(R.string.folders_err_empty_body))
        }
        val code = parseErrorCode(response)
        val msg = when (code) {
            "folder_limit" -> appContext.getString(R.string.folders_err_folder_limit)
            "folder_item_limit" -> appContext.getString(R.string.folders_err_item_limit)
            "folder_not_found" -> appContext.getString(R.string.folders_err_not_found)
            "folder_forbidden", "uid_forbidden" -> appContext.getString(R.string.folders_err_forbidden)
            "domain_frozen" -> appContext.getString(R.string.folders_err_domain_frozen)
            "rate_limited" -> appContext.getString(R.string.folders_err_rate_limited)
            else -> appContext.getString(R.string.folders_err_sync_http, response.code())
        }
        throw FolderApiException(code, response.code(), msg)
    }

    private fun parseErrorCode(response: Response<*>): String {
        val raw = runCatching { response.errorBody()?.string() }.getOrNull().orEmpty()
        if (raw.isBlank()) return "http_${response.code()}"
        return runCatching {
            JsonParser.parseString(raw).asJsonObject.get("error")?.asString
        }.getOrNull().orEmpty().ifBlank { "http_${response.code()}" }
    }

    private fun FolderDto.toEntity(ownerUid: Long): UserFolderEntity = UserFolderEntity(
        id = id,
        ownerUid = if (uid > 0L) uid else ownerUid,
        name = name,
        description = description,
        colorHex = colorHex,
        material = material,
        sortOrder = sortOrder,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun FolderItemDto.toEntity(folderId: Long, ownerUid: Long): UserFolderItemEntity =
        UserFolderItemEntity(
            folderId = folderId,
            ownerUid = ownerUid,
            itemKey = itemKey,
            itemType = itemType,
            targetId = targetId,
            title = title,
            subtitle = subtitle,
            avatarUrl = avatarUrl,
            previewImageUrl = previewImageUrl,
            metaJson = metaJson.ifBlank { "{}" },
            addedAt = addedAt,
        )

    companion object {
        const val MAX_PREVIEW_CARDS = 5
        private const val SYNC_COOLDOWN_MS = 20_000L
        private const val BATCH_CHUNK_SIZE = 150
        private const val FALLBACK_FOLLOWING_MAX_PAGES = 5
        private const val BOOKMARK_TAG_MAX_PAGES = 10
    }
}
