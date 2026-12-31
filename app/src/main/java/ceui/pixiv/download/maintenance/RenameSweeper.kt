package ceui.pixiv.download.maintenance

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadDao
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.RecordedPageProbe
import ceui.pixiv.download.StorageSpaceGuard
import ceui.pixiv.download.backend.AppCacheBackend
import ceui.pixiv.download.backend.MediaStoreBackend
import ceui.pixiv.download.backend.SafBackend
import ceui.pixiv.download.backend.SilentDownload
import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.DownloadItems
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.ActionKind
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.CurrentLocation
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.Decision
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.MediaStoreTable
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.StorageKind
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.ui.bulk.FetchEvent
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 按**最新下载设置**（存储位置 + 目录/命名模板 + 页码规则）整理并迁移已下载文件，
 * 并同步更新下载记录（issue #567 / #1363）。
 *
 * 两段式，**扫描阶段绝不写库、不改文件**：
 *   1. [plan]：读取一份不可变 [DownloadConfig] 快照，分页扫描 `illust_download_table`
 *      （插画 / 漫画 / 动图成品 / 已记录的小说），结合每条记录的真实磁盘位置与目标存储/模板，
 *      路由到最安全的最小动作：
 *      - [ActionKind.SYNC_DB_ONLY]：文件已在目标位置（或跨存储重叠于同一物理文件），仅同步 DB；
 *      - [ActionKind.RENAME_IN_PLACE]：同存储同目录仅改文件名（原地 rename，零拷贝）；
 *      - [ActionKind.MOVE_IN_PLACE]：同存储换目录（MediaStore `update(RELATIVE_PATH)` /
 *        SAF `moveDocument` / `File.renameTo`，不支持时平滑降级到安全拷贝迁移）；
 *      - [ActionKind.MIGRATE_CROSS_STORAGE]：跨存储或跨 SAF 树迁移（流式可取消拷贝 → 字节与落地名核验
 *        → 更新 DB → 删除源文件）。
 *   2. [commit]：逐条执行并通过 `Flow<FetchEvent>` 驱动 [ceui.pixiv.ui.bulk.FetchProgressDialog]；
 *      取消即停且绝不留下半成品目标文件，已完成项保持幂等（再跑一次自动跳过已符合项）。
 */
object RenameSweeper {

    private const val PAGE_SIZE = 200
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_EMIT_INTERVAL = 10
    private const val PROGRESS_EMIT_MS = 400L
    private const val TAG = "RenameSweeper"

    /** 一条确定要执行的整理 / 迁移计划项（不持有 illustGson，避免大库扫描 OOM）。 */
    data class Entry(
        val oldFileName: String,
        val newFileName: String,
        val filePath: String,
        val bucket: Bucket,
        val targetStorage: StorageChoice,
        val targetRelPath: RelativePath,
        val mime: String,
        val isNovelRecord: Boolean,
        val actionKind: ActionKind,
        val sourceSize: Long? = null,
    ) {
        /** 小说行主键固定为 `NOVEL_KEY + id`，不可替换为磁盘文件名，否则列表与查询无法识别小说。 */
        val targetDbFileName: String
            get() = if (isNovelRecord) oldFileName else newFileName
    }

    data class RenamePlan(
        val totalRows: Int,
        val entries: List<Entry>,
        /** 存储位置、目录、文件名和下载记录均已符合当前设置，无事可做。 */
        val alreadyMatching: Int,
        /** filePath 打不开 —— 文件已被删 / SAF 授权已失效。 */
        val fileMissing: Int,
        /** 导入进来的 stub 记录（illustGson 只有 id），得先补全元数据才有材料渲染新路径。 */
        val needsEnrich: Int,
        /** 多页作品但 page 列还没回填，渲染 {page} 会错页，跳过。 */
        val unknownPage: Int,
        /** 属于系列的小说且当前小说模板引用了 `{series_order}`，离线缺少序号，跳过以避免丢失序号。 */
        val unknownSeriesOrder: Int = 0,
        /** 目标文件名或目标路径与已有文件 / 另一条记录冲突。 */
        val nameConflicts: Int,
        /** 目标存储不可写（例如 SAF 自选目录权限已失效或缺少存储权限）。 */
        val targetUnwritable: Int = 0,
        /** illustGson 缺失 / 解析失败 / 扩展名无法识别 / 模板渲染失败。 */
        val broken: Int,
        /** 动图下载记录指向 app cache 里的中间 zip（内部文件），不参与迁移改名。 */
        val ugoiraCacheZips: Int,
    ) {
        val renameOnlyCount: Int
            get() = entries.count { it.actionKind == ActionKind.RENAME_IN_PLACE }

        val moveCount: Int
            get() = entries.count {
                it.actionKind == ActionKind.MOVE_IN_PLACE ||
                    it.actionKind == ActionKind.MIGRATE_CROSS_STORAGE
            }

        val syncDbOnlyCount: Int
            get() = entries.count { it.actionKind == ActionKind.SYNC_DB_ONLY }
    }

    /**
     * 只读扫描。阻塞式 DB + 文件探测，内部已切 [Dispatchers.IO]；[onProgress] 在 IO 线程
     * 回调（已扫描行数, 待处理数），UI 侧自己 post 回主线程。
     */
    suspend fun plan(
        context: Context,
        onProgress: (scanned: Int, toProcess: Int) -> Unit = { _, _ -> },
    ): RenamePlan {
        val appContext = context.applicationContext
        val dao = AppDatabase.getAppDatabase(appContext).downloadDao()
        val config = DownloadsRegistry.store.loadOrFallback()
        return plan(
            context = appContext,
            dao = dao,

            config = config,
            readMetadata = DownloadMetadata.from(appContext)::read,
            onProgress = onProgress,
        )
    }

    internal suspend fun plan(
        context: Context,
        dao: DownloadDao,
        config: DownloadConfig,
        backendFactory: (Context, StorageChoice) -> StorageBackend = ::defaultBackend,
        storageWritableCheck: (Context, StorageChoice, Int) -> Boolean = ::isStorageWritable,
        externalStorageRoot: String = Environment.getExternalStorageDirectory().absolutePath,
        documentsDir: String = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).absolutePath,

        sdkInt: Int = Build.VERSION.SDK_INT,
        readMetadata: (DownloadEntity) -> String? = { it.illustGson },
        onProgress: (scanned: Int, toProcess: Int) -> Unit = { _, _ -> },
    ): RenamePlan = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val candidates = mutableListOf<PlannedCandidate>()
        val claimedPrimaryKeys = HashSet<String>()
        val claimedDestinations = HashSet<String>()
        val backendCache = HashMap<StorageChoice, StorageBackend>()
        val writableCache = HashMap<StorageChoice, Boolean>()
        val safTreeDocIdCache = HashMap<Uri, String?>()

        fun backendFor(choice: StorageChoice): StorageBackend =
            backendCache.getOrPut(choice) { backendFactory(appContext, choice) }

        fun isWritable(choice: StorageChoice): Boolean =
            writableCache.getOrPut(choice) { storageWritableCheck(appContext, choice, sdkInt) }

        fun treeDocIdOf(treeUri: Uri): String? =
            safTreeDocIdCache.getOrPut(treeUri) {
                runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            }

        val novelTemplateUsesSeriesOrder = DownloadMigrationPathRules.templateUsesVariable(
            config.resolve(Bucket.Novel).template,
            "series_order",
        )

        var alreadyMatching = 0
        var fileMissing = 0
        var needsEnrich = 0
        var unknownPage = 0
        var unknownSeriesOrder = 0
        var nameConflicts = 0
        var targetUnwritable = 0
        var broken = 0
        var ugoiraCacheZips = 0
        var offset = 0

        while (true) {
            coroutineContext.ensureActive()
            val batch = dao.getAll(PAGE_SIZE, offset)
            if (batch.isEmpty()) break
            offset += batch.size
            for ((batchIdx, row) in batch.withIndex()) {
                if (batchIdx and 31 == 0) coroutineContext.ensureActive()
                val gson = readMetadata(row)
                if (gson.isNullOrEmpty()) {
                    broken++
                    continue
                }

                val isNovel = row.fileName.contains(Params.NOVEL_KEY)
                val resolvedTarget = if (isNovel) {
                    resolveNovelTarget(
                        appContext = appContext,
                        rowFilePath = row.filePath,
                        gson = gson,
                        config = config,
                        novelTemplateUsesSeriesOrder = novelTemplateUsesSeriesOrder,
                        externalStorageRoot = externalStorageRoot,
                        documentsDir = documentsDir,
                        sdkInt = sdkInt,
                    )
                } else {
                    resolveIllustOrUgoiraTarget(
                        appContext = appContext,
                        rowFileName = row.fileName,
                        rowFilePath = row.filePath,
                        rowPage = row.page,
                        gson = gson,
                        config = config,
                        externalStorageRoot = externalStorageRoot,
                        documentsDir = documentsDir,
                        sdkInt = sdkInt,
                    )
                }

                when (resolvedTarget) {
                    is TargetResolution.Skip -> {
                        when (resolvedTarget.reason) {
                            SkipReason.FILE_MISSING -> fileMissing++
                            SkipReason.NEEDS_ENRICH -> needsEnrich++
                            SkipReason.UNKNOWN_PAGE -> unknownPage++
                            SkipReason.UNKNOWN_SERIES_ORDER -> unknownSeriesOrder++
                            SkipReason.BROKEN -> broken++
                            SkipReason.UGOIRA_CACHE_ZIP -> ugoiraCacheZips++
                        }
                        continue
                    }

                    is TargetResolution.Ready -> {
                        val targetStorage = config.resolve(resolvedTarget.bucket).storage
                        val targetTreeDocId = (targetStorage as? StorageChoice.Saf)?.let { treeDocIdOf(it.treeUri) }
                        val targetPhysicalPath = DownloadMigrationPathRules.resolveTargetPhysicalPath(
                            storage = targetStorage,
                            relPath = resolvedTarget.targetRelPath,
                            externalStorageRoot = externalStorageRoot,
                            documentsDir = documentsDir,
                            safTreeAuthority = (targetStorage as? StorageChoice.Saf)?.treeUri?.authority,
                            safTreeDocId = targetTreeDocId,
                        )

                        val existingTargetMatchesSelf = if (
                            targetStorage is StorageChoice.Saf &&
                            resolvedTarget.current.storageKind == StorageKind.SAF &&
                            resolvedTarget.current.safTreeUri == targetStorage.treeUri &&
                            targetStorage.treeUri.authority != DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY
                        ) {
                            runCatching {
                                backendFor(targetStorage).findExistingUri(resolvedTarget.targetRelPath)?.toString() ==
                                    row.filePath
                            }.getOrDefault(false)
                        } else {
                            false
                        }

                        val newDbFileName = if (isNovel) row.fileName else resolvedTarget.targetRelPath.filename
                        val decision = DownloadMigrationPathRules.decideAction(
                            current = resolvedTarget.current,
                            targetStorage = targetStorage,
                            targetRelPath = resolvedTarget.targetRelPath,
                            mime = resolvedTarget.mime,
                            oldDbFileName = row.fileName,
                            newDbFileName = newDbFileName,
                            targetPhysicalPath = targetPhysicalPath,
                            targetTreeDocId = targetTreeDocId,
                            existingTargetMatchesSelf = existingTargetMatchesSelf,
                            sdkInt = sdkInt,
                        )

                        when (decision) {
                            Decision.AlreadyMatching -> {
                                alreadyMatching++
                                continue
                            }

                            is Decision.Execute -> {
                                val actionKind = decision.action
                                if (actionKind != ActionKind.SYNC_DB_ONLY && !isWritable(targetStorage)) {
                                    targetUnwritable++
                                    continue
                                }

                                val isCaseOnlySameFile = DownloadMigrationPathRules.isCaseOnlyFilenameDiff(
                                    resolvedTarget.current.canonicalPhysicalPath,
                                    targetPhysicalPath,
                                )
                                val destKey = destinationKey(targetStorage, resolvedTarget.targetRelPath)
                                if (destKey in claimedDestinations || (!isNovel && newDbFileName in claimedPrimaryKeys)) {
                                    nameConflicts++
                                    continue
                                }

                                val diskOccupancy = if (actionKind != ActionKind.SYNC_DB_ONLY && !isCaseOnlySameFile) {
                                    probeExistingTargetDistinctFromSource(
                                        context = appContext,
                                        sourceLocation = resolvedTarget.current,
                                        targetStorage = targetStorage,
                                        targetRelPath = resolvedTarget.targetRelPath,
                                        targetBackend = backendFor(targetStorage),
                                        targetPhysicalPath = targetPhysicalPath,
                                        sdkInt = sdkInt,
                                    )
                                } else {
                                    DiskTargetOccupancy.Free
                                }

                                val existingDbOwnerKey = if (
                                    !isNovel &&
                                    newDbFileName != row.fileName &&
                                    dao.getDownloadByFileName(newDbFileName) != null
                                ) {
                                    newDbFileName
                                } else {
                                    null
                                }

                                claimedDestinations.add(destKey)
                                if (!isNovel) {
                                    claimedPrimaryKeys.add(newDbFileName)
                                }
                                val entry = Entry(
                                    oldFileName = row.fileName,
                                    newFileName = resolvedTarget.targetRelPath.filename,
                                    filePath = row.filePath,
                                    bucket = resolvedTarget.bucket,
                                    targetStorage = targetStorage,
                                    targetRelPath = resolvedTarget.targetRelPath,
                                    mime = resolvedTarget.mime,
                                    isNovelRecord = isNovel,
                                    actionKind = actionKind,
                                    sourceSize = resolvedTarget.current.fileSize,
                                )
                                val currentPhysicalKey = DownloadMigrationPathRules
                                    .normalizePhysicalPath(resolvedTarget.current.canonicalPhysicalPath)
                                    ?.lowercase()
                                val targetPhysicalKey = DownloadMigrationPathRules
                                    .normalizePhysicalPath(targetPhysicalPath)
                                    ?.lowercase()
                                val vacatesDisk = actionKind != ActionKind.SYNC_DB_ONLY &&
                                    !DownloadMigrationPathRules.isSamePhysicalPathIgnoreCase(
                                        resolvedTarget.current.canonicalPhysicalPath,
                                        targetPhysicalPath,
                                    )
                                candidates += PlannedCandidate(
                                    entry = entry,
                                    currentPhysicalKey = currentPhysicalKey,
                                    targetPhysicalKey = targetPhysicalKey,
                                    existingDiskTarget = diskOccupancy,
                                    existingDbOwnerKey = existingDbOwnerKey,
                                    vacatesDisk = vacatesDisk,
                                    vacatesDbKey = !isNovel && newDbFileName != row.fileName,
                                )
                            }
                        }
                    }
                }
            }
            onProgress(offset, candidates.size)
        }

        val (orderedEntries, resolvedConflicts) = resolveAndOrderCandidates(candidates)
        nameConflicts += resolvedConflicts

        RenamePlan(
            totalRows = offset,
            entries = orderedEntries,
            alreadyMatching = alreadyMatching,
            fileMissing = fileMissing,
            needsEnrich = needsEnrich,
            unknownPage = unknownPage,
            unknownSeriesOrder = unknownSeriesOrder,
            nameConflicts = nameConflicts,
            targetUnwritable = targetUnwritable,
            broken = broken,
            ugoiraCacheZips = ugoiraCacheZips,
        )
    }

    /**
     * 执行整理与迁移。冷 flow，collect 才开跑；保证任何失败都不会毁掉原文件或让 DB 指向死链。
     */
    fun commit(context: Context, plan: RenamePlan): Flow<FetchEvent> {
        val appContext = context.applicationContext
        val dao = AppDatabase.getAppDatabase(appContext).downloadDao()
        return commit(appContext, dao, plan)
    }

    internal fun commit(
        context: Context,
        dao: DownloadDao,
        plan: RenamePlan,
        backendFactory: (Context, StorageChoice) -> StorageBackend = ::defaultBackend,
        externalStorageRoot: String = Environment.getExternalStorageDirectory().absolutePath,
        documentsDir: String = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).absolutePath,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Flow<FetchEvent> = flow {
        val appContext = context.applicationContext
        val total = plan.entries.size
        emit(FetchEvent.Started("organize-downloads", "$total files"))
        if (total == 0) {
            emit(FetchEvent.Done(0, 0L, 0))
            return@flow
        }

        val backendCache = HashMap<StorageChoice, StorageBackend>()
        fun backendFor(choice: StorageChoice): StorageBackend =
            backendCache.getOrPut(choice) { backendFactory(appContext, choice) }

        val startedAt = System.currentTimeMillis()
        var lastEmitAt = startedAt
        var done = 0
        var failed = 0
        var copiedKeptSource = 0
        var dbModified = false
        val legacyCleanupDirs = LinkedHashSet<File>()
        val safCleanupDirs = LinkedHashSet<SafParentRef>()

        try {
            for ((index, entry) in plan.entries.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (RecordedPageProbe.usableUri(appContext, entry.filePath) == null) {
                    failed++
                    emit(FetchEvent.Warning("skip ${entry.oldFileName} (source missing)"))
                    continue
                }

                val current = inspectCurrentLocation(
                    context = appContext,
                    filePath = entry.filePath,
                    externalStorageRoot = externalStorageRoot,
                    documentsDir = documentsDir,
                    sdkInt = sdkInt,
                )
                val targetTreeDocId = (entry.targetStorage as? StorageChoice.Saf)?.let {
                    runCatching { DocumentsContract.getTreeDocumentId(it.treeUri) }.getOrNull()
                }
                val targetPhysicalPath = DownloadMigrationPathRules.resolveTargetPhysicalPath(
                    storage = entry.targetStorage,
                    relPath = entry.targetRelPath,
                    externalStorageRoot = externalStorageRoot,
                    documentsDir = documentsDir,
                    safTreeAuthority = (entry.targetStorage as? StorageChoice.Saf)?.treeUri?.authority,
                    safTreeDocId = targetTreeDocId,
                )
                val isSamePhysical = DownloadMigrationPathRules.isSamePhysicalPathIgnoreCase(
                    current.canonicalPhysicalPath,
                    targetPhysicalPath,
                )
                val isCaseOnlySameFile = DownloadMigrationPathRules.isCaseOnlyFilenameDiff(
                    current.canonicalPhysicalPath,
                    targetPhysicalPath,
                )

                val targetBackend = backendFor(entry.targetStorage)

                // 预览到确认之间目标目录可能出现新文件，执行前再复查一次。
                if (entry.actionKind != ActionKind.SYNC_DB_ONLY &&
                    !isSamePhysical &&
                    targetExistsDistinctFromSource(
                        context = appContext,
                        sourceLocation = current,
                        targetStorage = entry.targetStorage,
                        targetRelPath = entry.targetRelPath,
                        targetBackend = targetBackend,
                        targetPhysicalPath = targetPhysicalPath,
                        sdkInt = sdkInt,
                    )
                ) {
                    failed++
                    emit(FetchEvent.Warning("skip ${entry.oldFileName} (target already exists)"))
                    continue
                }

                val outcome = try {
                    when (entry.actionKind) {
                        ActionKind.SYNC_DB_ONLY -> executeSyncDbOnly(
                            context = appContext,
                            dao = dao,
                            entry = entry,
                            current = current,
                            targetBackend = targetBackend,
                            sdkInt = sdkInt,
                        )

                        ActionKind.RENAME_IN_PLACE -> executeRenameInPlace(
                            context = appContext,
                            dao = dao,
                            entry = entry,
                            current = current,
                            targetBackend = targetBackend,
                            isCaseOnlySameFile = isCaseOnlySameFile,
                            isCrossStorageSamePhysical = isSamePhysical &&
                                !isSameStorageRepresentation(current, entry.targetStorage, sdkInt),
                            externalStorageRoot = externalStorageRoot,
                            documentsDir = documentsDir,
                            sdkInt = sdkInt,
                        )

                        ActionKind.MOVE_IN_PLACE -> executeMoveInPlace(
                            context = appContext,
                            dao = dao,
                            entry = entry,
                            current = current,
                            targetBackend = targetBackend,
                            targetPhysicalPath = targetPhysicalPath,
                            isSamePhysical = isSamePhysical,
                            externalStorageRoot = externalStorageRoot,
                            documentsDir = documentsDir,
                            sdkInt = sdkInt,
                            legacyCleanupDirs = legacyCleanupDirs,
                            safCleanupDirs = safCleanupDirs,
                        )

                        ActionKind.MIGRATE_CROSS_STORAGE -> executeCrossStorageMigrate(
                            context = appContext,
                            dao = dao,
                            entry = entry,
                            current = current,
                            targetBackend = targetBackend,
                            targetPhysicalPath = targetPhysicalPath,
                            isSamePhysical = isSamePhysical,
                            externalStorageRoot = externalStorageRoot,
                            documentsDir = documentsDir,
                            sdkInt = sdkInt,
                            legacyCleanupDirs = legacyCleanupDirs,
                            safCleanupDirs = safCleanupDirs,
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (StorageSpaceGuard.isOutOfSpace(e)) {
                        emit(
                            FetchEvent.Errored(
                                appContext.getString(R.string.rename_dl_progress_out_of_space),
                                index + 1,
                            ),
                        )
                        return@flow
                    }
                    Timber.tag(TAG).w(e, "整理迁移失败 %s", entry.oldFileName)
                    StepOutcome.Failed(e.message ?: "unexpected error")
                }

                when (outcome) {
                    is StepOutcome.Success -> {
                        if (outcome.dbUpdated) dbModified = true
                        done++
                    }

                    is StepOutcome.CopiedKeptSource -> {
                        dbModified = true
                        done++
                        copiedKeptSource++
                        emit(
                            FetchEvent.Warning(
                                "copied ${entry.targetRelPath.joinTo()} (old file kept due to permission)",
                            ),
                        )
                    }

                    is StepOutcome.Failed -> {
                        if (outcome.dbUpdatedDuringRollback) dbModified = true
                        failed++
                        emit(FetchEvent.Warning("skip ${entry.oldFileName} (${outcome.reason})"))
                    }
                }

                val now = System.currentTimeMillis()
                if ((index + 1) % PROGRESS_EMIT_INTERVAL == 0 ||
                    index + 1 == total ||
                    now - lastEmitAt >= PROGRESS_EMIT_MS
                ) {
                    lastEmitAt = now
                    emit(FetchEvent.Log("  ↳ processed ${index + 1}/$total · done=$done"))
                }
            }

            // 全部正常跑完后做一次 best-effort 空子目录清理，绝不删根目录或非空目录。
            cleanupEmptyLegacyDirectories(legacyCleanupDirs, externalStorageRoot)
            cleanupEmptySafDirectories(appContext, safCleanupDirs)

            if (copiedKeptSource > 0) {
                emit(
                    FetchEvent.Warning(
                        "$copiedKeptSource files copied to new location; old files could not be deleted automatically",
                    ),
                )
            }
            if (failed > 0) {
                emit(FetchEvent.Warning("$failed files skipped or failed"))
            }
        } finally {
            if (dbModified) ManagerReactive.pokeDoneTable()
        }
        emit(FetchEvent.Done(done, System.currentTimeMillis() - startedAt, done + failed))
    }.flowOn(Dispatchers.IO)

    // ---- 规划辅助 -----------------------------------------------------------

    private sealed interface DiskTargetOccupancy {
        data object Free : DiskTargetOccupancy
        data class Occupied(val uriString: String, val physicalKey: String?) : DiskTargetOccupancy
    }

    private data class PlannedCandidate(
        val entry: Entry,
        val currentPhysicalKey: String?,
        val targetPhysicalKey: String?,
        val existingDiskTarget: DiskTargetOccupancy,
        val existingDbOwnerKey: String?,
        val vacatesDisk: Boolean,
        val vacatesDbKey: Boolean,
    )

    /**
     * 对候选项做依赖解析与拓扑排序：
     * - 仅当目标被「同批另一条确定会腾出该位置的记录」占用时（例如多页作品切换 `pageIndexFrom1`
     *   导致 `p0→p1→p2→p3` 链式改名），排在腾出者之后依次执行，避免误报冲突；
     * - 目标被外部文件 / 未移动记录占用，或形成环（如 `A↔B` 互换）时，一律记为冲突跳过。
     */
    private fun resolveAndOrderCandidates(
        candidates: List<PlannedCandidate>,
    ): Pair<List<Entry>, Int> {
        if (candidates.isEmpty()) return emptyList<Entry>() to 0

        val n = candidates.size
        val diskVacatorByUri = HashMap<String, Int>(n)
        val diskVacatorByMediaId = HashMap<Long, Int>(n)
        val diskVacatorByPhysical = HashMap<String, Int>(n)
        val dbVacatorByOldKey = HashMap<String, Int>(n)

        for (i in 0 until n) {
            val c = candidates[i]
            if (c.vacatesDisk) {
                diskVacatorByUri.putIfAbsent(c.entry.filePath, i)
                mediaStoreNumericId(c.entry.filePath)?.let { diskVacatorByMediaId.putIfAbsent(it, i) }
                c.currentPhysicalKey?.let { diskVacatorByPhysical.putIfAbsent(it, i) }
            }
            if (c.vacatesDbKey) {
                dbVacatorByOldKey.putIfAbsent(c.entry.oldFileName, i)
            }
        }

        val rejected = BooleanArray(n)
        val deps = Array(n) { IntArray(0) }

        for (i in 0 until n) {
            val c = candidates[i]
            var diskBlocker = -1
            var dbBlocker = -1

            when (val occ = c.existingDiskTarget) {
                DiskTargetOccupancy.Free -> Unit
                is DiskTargetOccupancy.Occupied -> {
                    val vacator = diskVacatorByUri[occ.uriString]
                        ?: mediaStoreNumericId(occ.uriString)?.let { diskVacatorByMediaId[it] }
                        ?: occ.physicalKey?.let { diskVacatorByPhysical[it] }
                    if (vacator != null && vacator != i) {
                        diskBlocker = vacator
                    } else {
                        rejected[i] = true
                    }
                }
            }

            if (!rejected[i] && c.existingDbOwnerKey != null) {
                val vacator = dbVacatorByOldKey[c.existingDbOwnerKey]
                if (vacator != null && vacator != i) {
                    dbBlocker = vacator
                } else {
                    rejected[i] = true
                }
            }

            if (!rejected[i]) {
                deps[i] = when {
                    diskBlocker >= 0 && dbBlocker >= 0 && diskBlocker != dbBlocker -> intArrayOf(diskBlocker, dbBlocker)
                    diskBlocker >= 0 -> intArrayOf(diskBlocker)
                    dbBlocker >= 0 -> intArrayOf(dbBlocker)
                    else -> IntArray(0)
                }
            }
        }

        val dependents = Array(n) { mutableListOf<Int>() }
        val inDegree = IntArray(n)
        for (i in 0 until n) {
            if (rejected[i]) continue
            var blockedByRejected = false
            for (d in deps[i]) {
                if (rejected[d]) {
                    blockedByRejected = true
                    break
                }
            }
            if (blockedByRejected) {
                rejected[i] = true
                continue
            }
            inDegree[i] = deps[i].size
            for (d in deps[i]) {
                dependents[d].add(i)
            }
        }

        val queue = ArrayDeque<Int>()
        for (i in 0 until n) {
            if (!rejected[i] && inDegree[i] == 0) {
                queue.addLast(i)
            }
        }

        val ordered = ArrayList<Entry>(n)
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            ordered.add(candidates[u].entry)
            for (v in dependents[u]) {
                inDegree[v]--
                if (inDegree[v] == 0) {
                    queue.addLast(v)
                }
            }
        }

        return ordered to (n - ordered.size)
    }

    private enum class SkipReason {
        FILE_MISSING,
        NEEDS_ENRICH,
        UNKNOWN_PAGE,
        UNKNOWN_SERIES_ORDER,
        BROKEN,
        UGOIRA_CACHE_ZIP,
    }

    private sealed interface TargetResolution {
        data class Skip(val reason: SkipReason) : TargetResolution
        data class Ready(
            val bucket: Bucket,
            val targetRelPath: RelativePath,
            val mime: String,
            val current: CurrentLocation,
        ) : TargetResolution
    }

    private fun resolveNovelTarget(
        appContext: Context,
        rowFilePath: String,
        gson: String,
        config: DownloadConfig,
        novelTemplateUsesSeriesOrder: Boolean,
        externalStorageRoot: String,
        documentsDir: String,
        sdkInt: Int,
    ): TargetResolution {
        val novel = runCatching { Shaft.sGson.fromJson(gson, Novel::class.java) }.getOrNull()
        if (novel == null || novel.id <= 0L) return TargetResolution.Skip(SkipReason.BROKEN)
        if (RecordedPageProbe.usableUri(appContext, rowFilePath) == null) {
            return TargetResolution.Skip(SkipReason.FILE_MISSING)
        }
        val current = inspectCurrentLocation(
            context = appContext,
            filePath = rowFilePath,
            externalStorageRoot = externalStorageRoot,
            documentsDir = documentsDir,
            sdkInt = sdkInt,
        )
        val ext = DownloadMigrationPathRules.extractNovelExtension(current.displayName)
            ?: return TargetResolution.Skip(SkipReason.BROKEN)
        val inSeries = !novel.series?.title.isNullOrBlank()
        if (inSeries && novelTemplateUsesSeriesOrder) {
            return TargetResolution.Skip(SkipReason.UNKNOWN_SERIES_ORDER)
        }
        val targetRelPath = runCatching {
            DownloadItems.novelDestinationFromLoxia(novel, extOverride = ext, config = config)
        }.getOrNull() ?: return TargetResolution.Skip(SkipReason.BROKEN)
        return TargetResolution.Ready(
            bucket = Bucket.Novel,
            targetRelPath = targetRelPath,
            mime = DownloadMigrationPathRules.mimeForExtension(ext),
            current = current,
        )
    }

    private fun resolveIllustOrUgoiraTarget(
        appContext: Context,
        rowFileName: String,
        rowFilePath: String,
        rowPage: Int,
        gson: String,
        config: DownloadConfig,
        externalStorageRoot: String,
        documentsDir: String,
        sdkInt: Int,
    ): TargetResolution {
        if (gson.contains("\"shaft_imported\":true")) {
            return TargetResolution.Skip(SkipReason.NEEDS_ENRICH)
        }
        val bean = runCatching { Shaft.sGson.fromJson(gson, Illust::class.java) }.getOrNull()
        if (bean == null || bean.id <= 0L) return TargetResolution.Skip(SkipReason.BROKEN)

        if (bean.isGif() && rowFileName.endsWith(".zip", ignoreCase = true)) {
            return TargetResolution.Skip(SkipReason.UGOIRA_CACHE_ZIP)
        }

        val pageIndex = when {
            bean.isGif() -> 0
            rowPage >= 0 -> rowPage
            bean.page_count <= 1 -> 0
            else -> return TargetResolution.Skip(SkipReason.UNKNOWN_PAGE)
        }

        if (RecordedPageProbe.usableUri(appContext, rowFilePath) == null) {
            return TargetResolution.Skip(SkipReason.FILE_MISSING)
        }
        val current = inspectCurrentLocation(
            context = appContext,
            filePath = rowFilePath,
            externalStorageRoot = externalStorageRoot,
            documentsDir = documentsDir,
            sdkInt = sdkInt,
        )

        if (bean.isGif()) {
            val isMp4 = current.displayName?.endsWith(".mp4", ignoreCase = true) == true ||
                rowFileName.endsWith(".mp4", ignoreCase = true)
            val isGif = current.displayName?.endsWith(".gif", ignoreCase = true) == true ||
                rowFileName.endsWith(".gif", ignoreCase = true)
            if (!isMp4 && !isGif) {
                return TargetResolution.Skip(SkipReason.UGOIRA_CACHE_ZIP)
            }
            val targetRelPath = runCatching {
                DownloadItems.ugoiraRelativePath(bean, isMp4, config)
            }.getOrNull() ?: return TargetResolution.Skip(SkipReason.BROKEN)
            return TargetResolution.Ready(
                bucket = Bucket.Ugoira,
                targetRelPath = targetRelPath,
                mime = if (isMp4) "video/mp4" else "image/gif",
                current = current,
            )
        }

        // 重命名/迁移不会转码。按真实文件名后缀渲染，避免大图 JPEG 与原图 PNG 扩展名错位。
        val extension = extractImageExtension(current.displayName, rowFileName)
        val targetRelPath = runCatching {
            DownloadItems.illustRelativePath(bean, pageIndex, extension?.let { ".$it" }, config)
        }.getOrNull() ?: return TargetResolution.Skip(SkipReason.BROKEN)
        val finalExt = extension ?: extractImageExtension(targetRelPath.filename) ?: "png"
        return TargetResolution.Ready(
            bucket = Bucket.Illust,
            targetRelPath = targetRelPath,
            mime = DownloadMigrationPathRules.mimeForExtension(finalExt),
            current = current,
        )
    }

    // ---- 执行动作实现 -------------------------------------------------------

    private sealed interface StepOutcome {
        data class Success(val dbUpdated: Boolean = true) : StepOutcome
        data object CopiedKeptSource : StepOutcome
        data class Failed(
            val reason: String,
            val dbUpdatedDuringRollback: Boolean = false,
        ) : StepOutcome
    }

    private sealed interface InPlaceMoveResult {
        data class Moved(
            val newUri: String,
            /** SAF 同树移动前的父目录 URI；DB 写库失败回滚时复用，避免对已移走的旧 URI 调 findDocumentPath 落空。 */
            val safOriginalParentUri: Uri? = null,
        ) : InPlaceMoveResult

        data class Conflict(
            val reason: String,
            val liveUriAfterRollback: String? = null,
        ) : InPlaceMoveResult

        data object FallbackToCopy : InPlaceMoveResult
    }

    private sealed interface DiskRenameResult {
        data class Succeeded(val newUri: String) : DiskRenameResult

        /** 改名失败；若两步改名中途滞留或回滚导致 URI 变化，[liveUri] 为当前真实可读 URI。 */
        data class Failed(val liveUri: String? = null) : DiskRenameResult
    }

    private data class SafParentRef(
        val treeUri: Uri,
        val treeDocId: String,
        val dirDocId: String,
    )

    private fun executeSyncDbOnly(
        context: Context,
        dao: DownloadDao,
        entry: Entry,
        current: CurrentLocation,
        targetBackend: StorageBackend,
        sdkInt: Int,
    ): StepOutcome {
        val syncedUri = if (isSameStorageRepresentation(current, entry.targetStorage, sdkInt)) {
            entry.filePath
        } else {
            resolveSamePhysicalTargetUri(
                context = context,
                entry = entry,
                current = current,
                targetBackend = targetBackend,
                sdkInt = sdkInt,
            ) ?: return StepOutcome.Failed("cannot resolve target uri")
        }
        val dbOk = runCatching {
            dao.renameDownload(entry.oldFileName, entry.targetDbFileName, syncedUri)
        }.onFailure { Timber.tag(TAG).w(it, "同步记录失败 %s", entry.oldFileName) }.isSuccess
        return if (dbOk) StepOutcome.Success(dbUpdated = true) else StepOutcome.Failed("db update failed")
    }

    private fun executeRenameInPlace(
        context: Context,
        dao: DownloadDao,
        entry: Entry,
        current: CurrentLocation,
        targetBackend: StorageBackend,
        isCaseOnlySameFile: Boolean,
        isCrossStorageSamePhysical: Boolean,
        externalStorageRoot: String,
        documentsDir: String,
        sdkInt: Int,
    ): StepOutcome {
        val diskNameBefore = current.displayName
        val diskAlreadyMatching = diskNameBefore == entry.targetRelPath.filename
        val renamedPath = if (diskAlreadyMatching) {
            entry.filePath
        } else {
            val renameResult = runCatching {
                renameOnDisk(
                    context = context,
                    filePath = entry.filePath,
                    newName = entry.targetRelPath.filename,
                    caseOnly = isCaseOnlySameFile,
                    oldDisplayName = diskNameBefore,
                )
            }.onFailure { Timber.tag(TAG).w(it, "改名失败 %s", entry.oldFileName) }
                .getOrElse { DiskRenameResult.Failed() }
            when (renameResult) {
                is DiskRenameResult.Succeeded -> renameResult.newUri
                is DiskRenameResult.Failed -> {
                    val synced = syncDbUriAfterRollback(dao, entry, renameResult.liveUri)
                    return StepOutcome.Failed("rename failed", dbUpdatedDuringRollback = synced)
                }
            }
        }

        if (!diskAlreadyMatching) {
            val diskNameAfter = actualDisplayName(context, renamedPath)
            if (diskNameAfter != null && diskNameAfter != entry.targetRelPath.filename) {
                Timber.tag(TAG).w(
                    "改名落地名不符，回滚 %s -> %s (actual=%s)",
                    entry.oldFileName,
                    entry.targetRelPath.filename,
                    diskNameAfter,
                )
                val synced = rollbackDiskRename(context, dao, entry, renamedPath, diskNameBefore)
                return StepOutcome.Failed("target name conflict", dbUpdatedDuringRollback = synced)
            }
        }

        val finalDbPath = if (isCrossStorageSamePhysical) {
            resolveSamePhysicalTargetUri(
                context = context,
                entry = entry,
                current = inspectCurrentLocation(
                    context = context,
                    filePath = renamedPath,
                    externalStorageRoot = externalStorageRoot,
                    documentsDir = documentsDir,
                    sdkInt = sdkInt,
                ),
                targetBackend = targetBackend,
                sdkInt = sdkInt,
            ) ?: renamedPath
        } else {
            renamedPath
        }

        val dbOk = runCatching {
            dao.renameDownload(entry.oldFileName, entry.targetDbFileName, finalDbPath)
        }.onFailure { Timber.tag(TAG).w(it, "写库失败 %s", entry.targetDbFileName) }.isSuccess
        if (!dbOk) {
            val synced = if (!diskAlreadyMatching) {
                rollbackDiskRename(context, dao, entry, renamedPath, diskNameBefore)
            } else {
                false
            }
            return StepOutcome.Failed("db update failed", dbUpdatedDuringRollback = synced)
        }
        return StepOutcome.Success(dbUpdated = true)
    }

    private suspend fun executeMoveInPlace(
        context: Context,
        dao: DownloadDao,
        entry: Entry,
        current: CurrentLocation,
        targetBackend: StorageBackend,
        targetPhysicalPath: String?,
        isSamePhysical: Boolean,
        externalStorageRoot: String,
        documentsDir: String,
        sdkInt: Int,
        legacyCleanupDirs: MutableSet<File>,
        safCleanupDirs: MutableSet<SafParentRef>,
    ): StepOutcome {
        val moveResult: InPlaceMoveResult = when {
            entry.targetStorage is StorageChoice.MediaStore && sdkInt >= Build.VERSION_CODES.Q -> {
                tryMediaStoreInPlaceMove(context, entry, current, entry.targetStorage.collection)
            }

            entry.targetStorage is StorageChoice.Saf && targetBackend is SafBackend -> {
                trySafInTreeMove(
                    context = context,
                    entry = entry,
                    current = current,
                    safBackend = targetBackend,
                    targetTreeUri = entry.targetStorage.treeUri,
                    safCleanupDirs = safCleanupDirs,
                )
            }

            entry.targetStorage is StorageChoice.MediaStore && current.storageKind == StorageKind.LEGACY_FILE -> {
                tryLegacyFileMove(
                    context = context,
                    entry = entry,
                    targetCollection = entry.targetStorage.collection,
                    externalStorageRoot = externalStorageRoot,
                    legacyCleanupDirs = legacyCleanupDirs,
                )
            }

            else -> InPlaceMoveResult.FallbackToCopy
        }

        return when (moveResult) {
            is InPlaceMoveResult.Moved -> {
                val dbOk = runCatching {
                    dao.renameDownload(entry.oldFileName, entry.targetDbFileName, moveResult.newUri)
                }.onFailure { Timber.tag(TAG).w(it, "移动后写库失败 %s", entry.oldFileName) }.isSuccess
                if (!dbOk) {
                    val rollbackSynced = rollbackInPlaceMove(
                        context = context,
                        dao = dao,
                        entry = entry,
                        currentBefore = current,
                        movedUri = moveResult.newUri,
                        safOriginalParentUri = moveResult.safOriginalParentUri,
                        sdkInt = sdkInt,
                    )
                    StepOutcome.Failed("db update failed", dbUpdatedDuringRollback = rollbackSynced)
                } else {
                    StepOutcome.Success(dbUpdated = true)
                }
            }

            is InPlaceMoveResult.Conflict -> {
                val synced = syncDbUriAfterRollback(dao, entry, moveResult.liveUriAfterRollback)
                StepOutcome.Failed(moveResult.reason, dbUpdatedDuringRollback = synced)
            }

            InPlaceMoveResult.FallbackToCopy -> executeCrossStorageMigrate(
                context = context,
                dao = dao,
                entry = entry,
                current = current,
                targetBackend = targetBackend,
                targetPhysicalPath = targetPhysicalPath,
                isSamePhysical = isSamePhysical,
                externalStorageRoot = externalStorageRoot,
                documentsDir = documentsDir,
                sdkInt = sdkInt,
                legacyCleanupDirs = legacyCleanupDirs,
                safCleanupDirs = safCleanupDirs,
            )
        }
    }

    private fun tryMediaStoreInPlaceMove(
        context: Context,
        entry: Entry,
        current: CurrentLocation,
        collection: StorageChoice.MediaStore.Collection,
    ): InPlaceMoveResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return InPlaceMoveResult.FallbackToCopy
        val srcUri = Uri.parse(entry.filePath)
        val expectedRelDir = DownloadMigrationPathRules.targetMediaStoreRelativeDir(collection, entry.targetRelPath)
        val targetName = entry.targetRelPath.filename
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.RELATIVE_PATH, expectedRelDir)
            if (current.displayName != targetName) {
                put(MediaStore.MediaColumns.DISPLAY_NAME, targetName)
            }
        }
        val updated = try {
            context.contentResolver.update(srcUri, values, null, null)
        } catch (e: SecurityException) {
            Timber.tag(TAG).d(e, "MediaStore 原地移动无写权限，降级拷贝迁移 %s", entry.oldFileName)
            return InPlaceMoveResult.FallbackToCopy
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "MediaStore 原地移动异常，降级拷贝迁移 %s", entry.oldFileName)
            return InPlaceMoveResult.FallbackToCopy
        }
        if (updated <= 0) return InPlaceMoveResult.FallbackToCopy

        // 回读核验落地目录与落地名：防止 OEM/Scoped Storage 静默追加 (1) 后缀或改写目录名。
        val actualRelDir = queryString(context, srcUri, MediaStore.MediaColumns.RELATIVE_PATH)
        val actualName = queryString(context, srcUri, MediaStore.MediaColumns.DISPLAY_NAME)
        val dirOk = actualRelDir == null || DownloadMigrationPathRules.relativePathsEqual(actualRelDir, expectedRelDir)
        val nameOk = actualName == null || actualName == targetName
        if (!dirOk || !nameOk) {
            Timber.tag(TAG).w(
                "MediaStore 移动落地不符，回滚 %s -> %s/%s (actual=%s/%s)",
                entry.oldFileName,
                expectedRelDir,
                targetName,
                actualRelDir,
                actualName,
            )
            val restore = ContentValues().apply {
                current.mediaStoreRelativePath?.let { put(MediaStore.MediaColumns.RELATIVE_PATH, it) }
                current.displayName?.let { put(MediaStore.MediaColumns.DISPLAY_NAME, it) }
            }
            if (restore.size() > 0) {
                runCatching { context.contentResolver.update(srcUri, restore, null, null) }
            }
            return InPlaceMoveResult.Conflict("target conflict after move")
        }
        return InPlaceMoveResult.Moved(entry.filePath)
    }

    private fun trySafInTreeMove(
        context: Context,
        entry: Entry,
        current: CurrentLocation,
        safBackend: SafBackend,
        targetTreeUri: Uri,
        safCleanupDirs: MutableSet<SafParentRef>,
    ): InPlaceMoveResult {
        val srcUri = Uri.parse(entry.filePath)
        val srcParentUri = resolveSafParentDocumentUri(context, srcUri, targetTreeUri, current.safDocId)
            ?: return InPlaceMoveResult.FallbackToCopy
        val targetParentUri = runCatching {
            safBackend.ensureDirectoryUri(entry.targetRelPath.directory)
        }.getOrElse {
            Timber.tag(TAG).w(it, "SAF 创建目标目录失败 %s", entry.targetRelPath.directory)
            return InPlaceMoveResult.FallbackToCopy
        }

        val targetName = entry.targetRelPath.filename
        val oldDisplayName = current.displayName
        val needRename = oldDisplayName != null && oldDisplayName != targetName
        // moveDocument 会以旧文件名先落入目标目录：若目标目录已存在同名旧文件，跳过 moveDocument 走拷贝迁移直接落新名。
        if (needRename) {
            val intermediatePath = RelativePath(entry.targetRelPath.directory + oldDisplayName)
            if (runCatching { safBackend.findExistingUri(intermediatePath) != null }.getOrDefault(false)) {
                return InPlaceMoveResult.FallbackToCopy
            }
        }

        val movedUri = try {
            DocumentsContract.moveDocument(context.contentResolver, srcUri, srcParentUri, targetParentUri)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "SAF moveDocument 不支持或失败，降级拷贝迁移 %s", entry.oldFileName)
            return InPlaceMoveResult.FallbackToCopy
        } ?: return InPlaceMoveResult.FallbackToCopy

        val finalUri = if (needRename) {
            val caseOnlyRename = oldDisplayName.equals(targetName, ignoreCase = true)
            val renameResult = runCatching {
                renameSafDocument(
                    context = context,
                    docUri = movedUri,
                    newName = targetName,
                    caseOnly = caseOnlyRename,
                    oldDisplayName = oldDisplayName,
                )
            }.getOrElse { DiskRenameResult.Failed(liveUri = movedUri.toString()) }
            when (renameResult) {
                is DiskRenameResult.Succeeded -> Uri.parse(renameResult.newUri)
                is DiskRenameResult.Failed -> {
                    val liveBeforeMoveBack = renameResult.liveUri?.let(Uri::parse) ?: movedUri
                    val restoredUri = runCatching {
                        DocumentsContract.moveDocument(
                            context.contentResolver,
                            liveBeforeMoveBack,
                            targetParentUri,
                            srcParentUri,
                        )
                    }.getOrNull()
                    if (restoredUri != null && restoredUri.toString() == entry.filePath) {
                        return InPlaceMoveResult.FallbackToCopy
                    }
                    val finalLive = (restoredUri ?: liveBeforeMoveBack).toString()
                    return InPlaceMoveResult.Conflict(
                        reason = "rename after move failed",
                        liveUriAfterRollback = finalLive,
                    )
                }
            }
        } else {
            movedUri
        }

        val actualName = actualDisplayName(context, finalUri.toString())
        if (actualName != null && actualName != targetName) {
            Timber.tag(TAG).w(
                "SAF 移动落地名不符，回滚 %s -> %s (actual=%s)",
                entry.oldFileName,
                targetName,
                actualName,
            )
            var liveUri = finalUri
            if (needRename) {
                val rollbackCaseOnly = actualName.equals(oldDisplayName, ignoreCase = true)
                val renamedBack = runCatching {
                    renameSafDocument(
                        context = context,
                        docUri = liveUri,
                        newName = oldDisplayName,
                        caseOnly = rollbackCaseOnly,
                        oldDisplayName = actualName,
                    )
                }.getOrNull()
                liveUri = when (renamedBack) {
                    is DiskRenameResult.Succeeded -> Uri.parse(renamedBack.newUri)
                    is DiskRenameResult.Failed -> renamedBack.liveUri?.let(Uri::parse) ?: liveUri
                    null -> liveUri
                }
            }
            val restored = runCatching {
                DocumentsContract.moveDocument(context.contentResolver, liveUri, targetParentUri, srcParentUri)
            }.getOrNull()
            return InPlaceMoveResult.Conflict(
                reason = "target name conflict",
                liveUriAfterRollback = (restored ?: liveUri).toString(),
            )
        }

        recordSafCleanupDir(targetTreeUri, current.safDocId, safCleanupDirs)
        notifyMediaScannerAfterDirectMove(
            context = context,
            oldPhysicalPath = current.canonicalPhysicalPath,
            newUri = finalUri,
            mime = entry.mime,
        )
        return InPlaceMoveResult.Moved(finalUri.toString(), safOriginalParentUri = srcParentUri)
    }

    private fun tryLegacyFileMove(
        context: Context,
        entry: Entry,
        targetCollection: StorageChoice.MediaStore.Collection,
        externalStorageRoot: String,
        legacyCleanupDirs: MutableSet<File>,
    ): InPlaceMoveResult {
        val srcUri = Uri.parse(entry.filePath)
        val srcPath = srcUri.path ?: return InPlaceMoveResult.FallbackToCopy
        val srcFile = File(srcPath)
        if (!srcFile.isFile) return InPlaceMoveResult.Conflict("source missing")
        val targetFile = legacyTargetFile(externalStorageRoot, targetCollection, entry.targetRelPath)
        if (targetFile.exists() &&
            !DownloadMigrationPathRules.isSamePhysicalPathIgnoreCase(srcFile.absolutePath, targetFile.absolutePath)
        ) {
            return InPlaceMoveResult.Conflict("target already exists")
        }
        targetFile.parentFile?.mkdirs()
        if (!srcFile.renameTo(targetFile)) {
            return InPlaceMoveResult.FallbackToCopy
        }
        srcFile.parentFile?.let { legacyCleanupDirs.add(it) }
        notifyLegacyMediaScanner(context, oldFile = srcFile, newFile = targetFile, mime = entry.mime)
        return InPlaceMoveResult.Moved(Uri.fromFile(targetFile).toString())
    }

    private suspend fun executeCrossStorageMigrate(
        context: Context,
        dao: DownloadDao,
        entry: Entry,
        current: CurrentLocation,
        targetBackend: StorageBackend,
        targetPhysicalPath: String?,
        isSamePhysical: Boolean,
        externalStorageRoot: String,
        documentsDir: String,
        sdkInt: Int,
        legacyCleanupDirs: MutableSet<File>,
        safCleanupDirs: MutableSet<SafParentRef>,
    ): StepOutcome {
        // 防自删铁律：绝不对同一物理文件执行「拷贝 + 删源」。
        if (isSamePhysical) {
            return executeSyncDbOnly(context, dao, entry, current, targetBackend, sdkInt)
        }

        val srcUri = Uri.parse(entry.filePath)
        val input = runCatching { context.contentResolver.openInputStream(srcUri) }.getOrNull()
            ?: return StepOutcome.Failed("cannot open source stream")
        var bytesCopied = 0L
        val targetUri = input.use { src ->
            val handle = targetBackend.open(entry.targetRelPath, entry.mime)
            try {
                handle.stream.use { out ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = src.read(buffer)
                        if (read < 0) break
                        if (read > 0) {
                            out.write(buffer, 0, read)
                            bytesCopied += read
                        }
                    }
                    out.flush()
                }
                handle.onFinish()
                handle.uri
            } catch (t: Throwable) {
                runCatching { handle.onAbort() }
                if (t is CancellationException) throw t
                if (StorageSpaceGuard.isOutOfSpace(t)) throw t
                Timber.tag(TAG).w(t, "跨存储拷贝失败 %s -> %s", entry.oldFileName, entry.targetRelPath.joinTo())
                return StepOutcome.Failed(t.message ?: "copy failed")
            }
        }

        // 核验落地完整性 + 落地名/目录（防止静默追加 (1) 后缀或截断写坏）。
        val expectedSize = current.fileSize
        val sizeMismatch = (expectedSize != null && expectedSize > 0L && bytesCopied != expectedSize) ||
            (expectedSize == null && bytesCopied == 0L)
        if (sizeMismatch) {
            deleteUri(context, targetUri)
            return StepOutcome.Failed("copied size mismatch ($bytesCopied vs $expectedSize)")
        }

        val landed = inspectCurrentLocation(
            context = context,
            filePath = targetUri.toString(),
            externalStorageRoot = externalStorageRoot,
            documentsDir = documentsDir,
            sdkInt = sdkInt,
        )
        val landedNameMismatch = landed.displayName != null && landed.displayName != entry.targetRelPath.filename
        val landedDirMismatch = if (entry.targetStorage is StorageChoice.MediaStore && sdkInt >= Build.VERSION_CODES.Q) {
            val expectedRelDir = DownloadMigrationPathRules.targetMediaStoreRelativeDir(
                entry.targetStorage.collection,
                entry.targetRelPath,
            )
            landed.mediaStoreRelativePath != null &&
                !DownloadMigrationPathRules.relativePathsEqual(landed.mediaStoreRelativePath, expectedRelDir)
        } else {
            false
        }
        if (landedNameMismatch || landedDirMismatch) {
            Timber.tag(TAG).w(
                "拷贝落地路径不符，撤销目标 %s -> %s (actualName=%s, actualDir=%s)",
                entry.oldFileName,
                entry.targetRelPath.joinTo(),
                landed.displayName,
                landed.mediaStoreRelativePath,
            )
            deleteUri(context, targetUri)
            return StepOutcome.Failed("target conflict after copy")
        }

        // 新文件完整落盘并核验通过：更新 DB 指向新路径。DB 失败则撤销新文件，原文件丝毫无损。
        val dbOk = runCatching {
            dao.renameDownload(entry.oldFileName, entry.targetDbFileName, targetUri.toString())
        }.onFailure { Timber.tag(TAG).w(it, "迁移后写库失败 %s", entry.oldFileName) }.isSuccess
        if (!dbOk) {
            deleteUri(context, targetUri)
            return StepOutcome.Failed("db update failed")
        }

        // DB 已指向新文件：删除旧源文件。
        val sourceDeleted = deleteSourceUri(context, srcUri, current)
        return if (sourceDeleted) {
            if (current.storageKind == StorageKind.LEGACY_FILE) {
                srcUri.path?.let { File(it).parentFile }?.let { legacyCleanupDirs.add(it) }
            } else if (current.storageKind == StorageKind.SAF && current.safTreeUri != null) {
                recordSafCleanupDir(current.safTreeUri, current.safDocId, safCleanupDirs)
            }
            if (current.canonicalPhysicalPath != null &&
                !DownloadMigrationPathRules.isSamePhysicalPathIgnoreCase(
                    current.canonicalPhysicalPath,
                    targetPhysicalPath,
                )
            ) {
                runCatching {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(current.canonicalPhysicalPath),
                        null,
                        null,
                    )
                }
            }
            StepOutcome.Success(dbUpdated = true)
        } else {
            StepOutcome.CopiedKeptSource
        }
    }

    // ---- 回滚辅助 -----------------------------------------------------------

    private fun syncDbUriAfterRollback(
        dao: DownloadDao,
        entry: Entry,
        liveUri: String?,
    ): Boolean {
        if (liveUri.isNullOrEmpty() || liveUri == entry.filePath) return false
        return runCatching {
            dao.renameDownload(entry.oldFileName, entry.oldFileName, liveUri)
        }.isSuccess
    }

    /** 尽力把已改名的磁盘文件恢复到原名；若 SAF 等 provider 令最终 URI 变化，同步更新 DB filePath 防止死链。 */
    private fun rollbackDiskRename(
        context: Context,
        dao: DownloadDao,
        entry: Entry,
        currentPath: String,
        diskNameBefore: String?,
    ): Boolean {
        // 小说行 oldFileName 是 NOVEL_KEY + id，绝不能把磁盘文件名改回内部主键。
        if (diskNameBefore == null && entry.isNovelRecord) {
            return syncDbUriAfterRollback(dao, entry, currentPath)
        }
        val restoreTarget = diskNameBefore ?: entry.oldFileName
        val currentName = actualDisplayName(context, currentPath)
        val restoreCaseOnly = currentName != null &&
            currentName.equals(restoreTarget, ignoreCase = true) &&
            currentName != restoreTarget
        val result = runCatching {
            renameOnDisk(
                context = context,
                filePath = currentPath,
                newName = restoreTarget,
                caseOnly = restoreCaseOnly,
                oldDisplayName = currentName,
            )
        }.getOrElse { DiskRenameResult.Failed(liveUri = currentPath) }
        val effectivePath = when (result) {
            is DiskRenameResult.Succeeded -> result.newUri
            is DiskRenameResult.Failed -> result.liveUri ?: currentPath
        }
        return syncDbUriAfterRollback(dao, entry, effectivePath)
    }

    private fun rollbackInPlaceMove(
        context: Context,
        dao: DownloadDao,
        entry: Entry,
        currentBefore: CurrentLocation,
        movedUri: String,
        safOriginalParentUri: Uri?,
        sdkInt: Int,
    ): Boolean {
        val uri = runCatching { Uri.parse(movedUri) }.getOrNull() ?: return false
        val effectivePath: String = when {
            uri.scheme == "file" -> {
                val origPath = Uri.parse(entry.filePath).path
                val movedFile = uri.path?.let(::File)
                if (origPath != null && movedFile != null) {
                    val origFile = File(origPath)
                    origFile.parentFile?.mkdirs()
                    if (movedFile.renameTo(origFile)) Uri.fromFile(origFile).toString() else movedUri
                } else {
                    movedUri
                }
            }

            uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY && sdkInt >= Build.VERSION_CODES.Q -> {
                val restore = ContentValues().apply {
                    currentBefore.mediaStoreRelativePath?.let { put(MediaStore.MediaColumns.RELATIVE_PATH, it) }
                    currentBefore.displayName?.let { put(MediaStore.MediaColumns.DISPLAY_NAME, it) }
                }
                if (restore.size() > 0) {
                    runCatching { context.contentResolver.update(uri, restore, null, null) }
                }
                movedUri
            }

            uri.scheme == "content" && currentBefore.safTreeUri != null -> {
                val treeUri = currentBefore.safTreeUri
                val origParent = safOriginalParentUri ?: resolveSafParentDocumentUri(
                    context = context,
                    docUri = Uri.parse(entry.filePath),
                    treeUri = treeUri,
                    docId = currentBefore.safDocId,
                )
                val movedDocId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                val movedParent = resolveSafParentDocumentUri(
                    context = context,
                    docUri = uri,
                    treeUri = treeUri,
                    docId = movedDocId,
                )
                var liveUri = uri
                if (origParent != null && movedParent != null) {
                    val currentName = actualDisplayName(context, liveUri.toString())
                    val origName = currentBefore.displayName
                    if (origName != null && currentName != origName) {
                        val renameBack = runCatching {
                            renameSafDocument(
                                context = context,
                                docUri = liveUri,
                                newName = origName,
                                caseOnly = currentName != null && currentName.equals(origName, ignoreCase = true),
                                oldDisplayName = currentName,
                            )
                        }.getOrNull()
                        liveUri = when (renameBack) {
                            is DiskRenameResult.Succeeded -> Uri.parse(renameBack.newUri)
                            is DiskRenameResult.Failed -> renameBack.liveUri?.let(Uri::parse) ?: liveUri
                            null -> liveUri
                        }
                    }
                    val movedBack = runCatching {
                        DocumentsContract.moveDocument(
                            context.contentResolver,
                            liveUri,
                            movedParent,
                            origParent,
                        )
                    }.getOrNull()
                    if (movedBack != null) {
                        liveUri = movedBack
                    }
                }
                liveUri.toString()
            }

            else -> movedUri
        }
        return syncDbUriAfterRollback(dao, entry, effectivePath)
    }

    // ---- 位置探测与冲突检测 -------------------------------------------------

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic", "heif")

    /**
     * 按优先级从候选文件名提取已知图片后缀（不含点、小写）；无后缀或点号属于标题本身
     * （如 `Vol.1`）时返回 null，让调用方回退到原图 URL 扩展名。
     */
    internal fun extractImageExtension(vararg names: String?): String? {
        for (name in names) {
            if (name.isNullOrEmpty()) continue
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.lastIndex) continue
            val candidate = name.substring(dot + 1).lowercase()
            if (candidate in IMAGE_EXTENSIONS) return candidate
        }
        return null
    }

    internal fun inspectCurrentLocation(
        context: Context,
        filePath: String,
        externalStorageRoot: String = Environment.getExternalStorageDirectory().absolutePath,
        documentsDir: String = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).absolutePath,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): CurrentLocation {
        val uri = runCatching { Uri.parse(filePath) }.getOrNull()
            ?: return CurrentLocation(filePath, StorageKind.OTHER, displayName = null)

        if (uri.scheme == "file") {
            val file = uri.path?.let(::File)
            return CurrentLocation(
                uriString = filePath,
                storageKind = StorageKind.LEGACY_FILE,
                displayName = file?.name,
                canonicalPhysicalPath = DownloadMigrationPathRules.normalizePhysicalPath(file?.absolutePath),
                fileSize = file?.takeIf { it.isFile }?.length(),
            )
        }

        if (uri.scheme != "content") {
            return CurrentLocation(filePath, StorageKind.OTHER, displayName = null)
        }

        if (uri.authority == MediaStore.AUTHORITY) {
            return inspectMediaStoreLocation(context, uri, filePath, externalStorageRoot, sdkInt)
        }

        return inspectSafLocation(context, uri, filePath, externalStorageRoot, documentsDir)
    }

    @Suppress("DEPRECATION")
    private fun inspectMediaStoreLocation(
        context: Context,
        uri: Uri,
        filePath: String,
        externalStorageRoot: String,
        sdkInt: Int,
    ): CurrentLocation {
        val table = DownloadMigrationPathRules.mediaStoreTableFromPath(uri.encodedPath ?: uri.path)
        val projection = if (sdkInt >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.SIZE,
            )
        } else {
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.SIZE,
            )
        }

        var displayName: String? = null
        var relativePath: String? = null
        var dataPath: String? = null
        var size: Long? = null

        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) displayName = cursor.getString(nameIdx)
                    if (sdkInt >= Build.VERSION_CODES.Q) {
                        val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        if (relIdx >= 0 && !cursor.isNull(relIdx)) relativePath = cursor.getString(relIdx)
                    }
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (dataIdx >= 0 && !cursor.isNull(dataIdx)) dataPath = cursor.getString(dataIdx)
                    val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).takeIf { it >= 0L }
                    }
                }
            }
        }

        val (kind, dir) = DownloadMigrationPathRules.parseMediaStoreRelativePath(relativePath)
        val physical = DownloadMigrationPathRules.normalizePhysicalPath(dataPath)
            ?: if (!relativePath.isNullOrBlank() && !displayName.isNullOrBlank()) {
                DownloadMigrationPathRules.normalizePhysicalPath(
                    "${externalStorageRoot.trimEnd('/')}/${relativePath!!.trim('/')}/$displayName",
                )
            } else {
                null
            }

        return CurrentLocation(
            uriString = filePath,
            storageKind = kind,
            displayName = displayName,
            mediaStoreRelativePath = relativePath,
            mediaStoreTable = table,
            directory = dir,
            canonicalPhysicalPath = physical,
            fileSize = size,
        )
    }

    private fun inspectSafLocation(
        context: Context,
        uri: Uri,
        filePath: String,
        externalStorageRoot: String,
        documentsDir: String,
    ): CurrentLocation {
        var displayName: String? = null
        var size: Long? = null
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) displayName = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).takeIf { it >= 0L }
                    }
                }
            }
        }

        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        val treeUri = runCatching {
            if (DocumentsContract.isTreeUri(uri)) {
                val authority = uri.authority ?: return@runCatching null
                val treeDocId = DocumentsContract.getTreeDocumentId(uri)
                DocumentsContract.buildTreeDocumentUri(authority, treeDocId)
            } else {
                null
            }
        }.getOrNull()

        val physical = when (uri.authority) {
            DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY ->
                DownloadMigrationPathRules.resolveExternalStoragePhysicalPath(docId, externalStorageRoot, documentsDir)
            DownloadMigrationPathRules.DOWNLOADS_DOCUMENTS_AUTHORITY ->
                DownloadMigrationPathRules.resolveDownloadsDocumentPhysicalPath(docId)
            else -> null
        }

        return CurrentLocation(
            uriString = filePath,
            storageKind = StorageKind.SAF,
            displayName = displayName,
            canonicalPhysicalPath = physical,
            safAuthority = uri.authority,
            safTreeUri = treeUri,
            safDocId = docId,
            fileSize = size,
        )
    }

    private fun probeExistingTargetDistinctFromSource(
        context: Context,
        sourceLocation: CurrentLocation,
        targetStorage: StorageChoice,
        targetRelPath: RelativePath,
        targetBackend: StorageBackend,
        targetPhysicalPath: String?,
        sdkInt: Int,
    ): DiskTargetOccupancy {
        if (DownloadMigrationPathRules.isSamePhysicalPathIgnoreCase(
                sourceLocation.canonicalPhysicalPath,
                targetPhysicalPath,
            )
        ) {
            return DiskTargetOccupancy.Free
        }

        val targetPhysicalKey = DownloadMigrationPathRules.normalizePhysicalPath(targetPhysicalPath)?.lowercase()
        return when (targetStorage) {
            is StorageChoice.MediaStore -> {
                if (sdkInt < Build.VERSION_CODES.Q) {
                    val path = targetPhysicalPath ?: return DiskTargetOccupancy.Free
                    val file = File(path)
                    if (file.exists()) {
                        DiskTargetOccupancy.Occupied(Uri.fromFile(file).toString(), targetPhysicalKey)
                    } else {
                        DiskTargetOccupancy.Free
                    }
                } else {
                    val existing = runCatching { targetBackend.findExistingUri(targetRelPath) }.getOrNull()
                        ?: return DiskTargetOccupancy.Free
                    if (isSameMediaStoreRow(sourceLocation.uriString, existing)) return DiskTargetOccupancy.Free
                    // 仅当该行背后的文件真实存在才算冲突，孤儿 MediaStore 行不拦路。
                    if (RecordedPageProbe.usableUri(context, existing) != null) {
                        DiskTargetOccupancy.Occupied(existing.toString(), targetPhysicalKey)
                    } else {
                        DiskTargetOccupancy.Free
                    }
                }
            }

            is StorageChoice.Saf -> {
                val existing = runCatching { targetBackend.findExistingUri(targetRelPath) }.getOrNull()
                    ?: return DiskTargetOccupancy.Free
                if (existing.toString() == sourceLocation.uriString) {
                    DiskTargetOccupancy.Free
                } else {
                    DiskTargetOccupancy.Occupied(existing.toString(), targetPhysicalKey)
                }
            }

            StorageChoice.AppCache -> DiskTargetOccupancy.Free
        }
    }

    private fun targetExistsDistinctFromSource(
        context: Context,
        sourceLocation: CurrentLocation,
        targetStorage: StorageChoice,
        targetRelPath: RelativePath,
        targetBackend: StorageBackend,
        targetPhysicalPath: String?,
        sdkInt: Int,
    ): Boolean = probeExistingTargetDistinctFromSource(
        context = context,
        sourceLocation = sourceLocation,
        targetStorage = targetStorage,
        targetRelPath = targetRelPath,
        targetBackend = targetBackend,
        targetPhysicalPath = targetPhysicalPath,
        sdkInt = sdkInt,
    ) is DiskTargetOccupancy.Occupied

    private fun mediaStoreNumericId(uriString: String): Long? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY) return null
        return uri.lastPathSegment?.toLongOrNull()
    }

    private fun isSameMediaStoreRow(sourceUriString: String, targetUri: Uri): Boolean {
        if (sourceUriString == targetUri.toString()) return true
        val srcId = mediaStoreNumericId(sourceUriString) ?: return false
        if (targetUri.authority != MediaStore.AUTHORITY) return false
        val targetId = targetUri.lastPathSegment?.toLongOrNull() ?: return false
        return srcId == targetId
    }

    private fun isSameStorageRepresentation(
        current: CurrentLocation,
        targetStorage: StorageChoice,
        sdkInt: Int,
    ): Boolean = when (targetStorage) {
        is StorageChoice.MediaStore -> if (sdkInt >= Build.VERSION_CODES.Q) {
            current.storageKind == StorageKind.MEDIA_IMAGES ||
                current.storageKind == StorageKind.MEDIA_DOWNLOADS ||
                current.storageKind == StorageKind.MEDIA_OTHER
        } else {
            current.storageKind == StorageKind.LEGACY_FILE
        }

        is StorageChoice.Saf -> current.storageKind == StorageKind.SAF && current.safTreeUri == targetStorage.treeUri
        StorageChoice.AppCache -> false
    }

    private fun resolveSamePhysicalTargetUri(
        context: Context,
        entry: Entry,
        current: CurrentLocation,
        targetBackend: StorageBackend,
        sdkInt: Int,
    ): String? {
        runCatching { targetBackend.findExistingUri(entry.targetRelPath) }.getOrNull()?.let { existing ->
            val preferred = preferTypedMediaStoreUri(context, existing, entry.targetStorage, entry.mime, sdkInt)
            if (RecordedPageProbe.usableUri(context, preferred) != null) {
                return preferred.toString()
            }
        }
        // 物理文件已在目标位置但 MediaStore 尚未收录时（如曾用 SAF 低调写入），主动触发一次扫描收编。
        if (entry.targetStorage is StorageChoice.MediaStore &&
            sdkInt >= Build.VERSION_CODES.Q &&
            !current.canonicalPhysicalPath.isNullOrEmpty()
        ) {
            val scanned = scanSingleFileBlocking(context, current.canonicalPhysicalPath, entry.mime)
            val resolved = scanned
                ?: runCatching { targetBackend.findExistingUri(entry.targetRelPath) }.getOrNull()
            if (resolved != null) {
                val preferred = preferTypedMediaStoreUri(context, resolved, entry.targetStorage, entry.mime, sdkInt)
                if (RecordedPageProbe.usableUri(context, preferred) != null) {
                    return preferred.toString()
                }
            }
        }
        return null
    }

    /**
     * `MediaStoreBackend(Images).findExistingUri` 查的是 `MediaStore.Files` 视图（`.../file/<id>`），
     * 该视图不允许后续按 `RELATIVE_PATH = Pictures/...` 原地 update。若同 `_id` 在类型表
     * （Images / Video）中可读，优先升级为类型表 URI。
     */
    private fun preferTypedMediaStoreUri(
        context: Context,
        uri: Uri,
        targetStorage: StorageChoice,
        mime: String,
        sdkInt: Int,
    ): Uri {
        if (sdkInt < Build.VERSION_CODES.Q) return uri
        if (targetStorage !is StorageChoice.MediaStore ||
            targetStorage.collection != StorageChoice.MediaStore.Collection.Images
        ) {
            return uri
        }
        if (uri.authority != MediaStore.AUTHORITY) return uri
        if (DownloadMigrationPathRules.mediaStoreTableFromPath(uri.encodedPath ?: uri.path) != MediaStoreTable.FILES) {
            return uri
        }
        val id = uri.lastPathSegment?.toLongOrNull() ?: return uri
        val base = if (mime.startsWith("video/", ignoreCase = true)) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val typed = Uri.withAppendedPath(base, id.toString())
        return if (RecordedPageProbe.usableUri(context, typed) != null) typed else uri
    }

    private fun scanSingleFileBlocking(context: Context, path: String, mime: String): Uri? {
        val latch = CountDownLatch(1)
        val out = AtomicReference<Uri?>(null)
        return try {
            MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime)) { _, uri ->
                out.set(uri)
                latch.countDown()
            }
            if (latch.await(3, TimeUnit.SECONDS)) out.get() else null
        } catch (_: Throwable) {
            null
        }
    }

    // ---- 底层磁盘与 SAF 工具 -------------------------------------------------

    private fun actualDisplayName(context: Context, filePath: String): String? {
        val uri = runCatching { Uri.parse(filePath) }.getOrNull() ?: return null
        if (uri.scheme == "file") return uri.path?.let(::File)?.takeIf { it.exists() }?.name
        if (uri.scheme != "content") return null
        val column = if (uri.authority == MediaStore.AUTHORITY) {
            MediaStore.MediaColumns.DISPLAY_NAME
        } else {
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        }
        return queryString(context, uri, column)
    }

    private fun queryString(context: Context, uri: Uri, column: String): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val index = cursor.getColumnIndex(column)
            if (index < 0 || cursor.isNull(index)) null else cursor.getString(index)
        }
    }.getOrNull()

    private fun renameOnDisk(
        context: Context,
        filePath: String,
        newName: String,
        caseOnly: Boolean,
        oldDisplayName: String? = null,
    ): DiskRenameResult {
        val uri = Uri.parse(filePath)
        return when {
            uri.scheme == "file" -> {
                val src = File(uri.path ?: return DiskRenameResult.Failed())
                val parent = src.parentFile ?: return DiskRenameResult.Failed()
                val target = File(parent, newName)
                if (caseOnly) {
                    val temp = File(parent, "shaft_case_${UUID.randomUUID().toString().take(8)}_$newName")
                    if (!src.renameTo(temp)) return DiskRenameResult.Failed()
                    if (temp.renameTo(target)) {
                        DiskRenameResult.Succeeded(Uri.fromFile(target).toString())
                    } else {
                        if (temp.renameTo(src)) {
                            DiskRenameResult.Failed()
                        } else {
                            DiskRenameResult.Failed(liveUri = Uri.fromFile(temp).toString())
                        }
                    }
                } else {
                    when {
                        target.exists() -> DiskRenameResult.Failed()
                        src.renameTo(target) -> DiskRenameResult.Succeeded(Uri.fromFile(target).toString())
                        else -> DiskRenameResult.Failed()
                    }
                }
            }

            uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY -> {
                if (caseOnly) {
                    val tempName = "shaft_case_${UUID.randomUUID().toString().take(8)}_$newName"
                    val tempValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, tempName)
                    }
                    if (context.contentResolver.update(uri, tempValues, null, null) <= 0) {
                        return DiskRenameResult.Failed()
                    }
                    val finalValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                    }
                    if (context.contentResolver.update(uri, finalValues, null, null) > 0) {
                        DiskRenameResult.Succeeded(filePath)
                    } else {
                        oldDisplayName?.let { orig ->
                            runCatching {
                                context.contentResolver.update(
                                    uri,
                                    ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, orig) },
                                    null,
                                    null,
                                )
                            }
                        }
                        DiskRenameResult.Failed()
                    }
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                    }
                    if (context.contentResolver.update(uri, values, null, null) > 0) {
                        DiskRenameResult.Succeeded(filePath)
                    } else {
                        DiskRenameResult.Failed()
                    }
                }
            }

            uri.scheme == "content" -> renameSafDocument(
                context = context,
                docUri = uri,
                newName = newName,
                caseOnly = caseOnly,
                oldDisplayName = oldDisplayName,
            )

            else -> DiskRenameResult.Failed()
        }
    }

    private fun renameSafDocument(
        context: Context,
        docUri: Uri,
        newName: String,
        caseOnly: Boolean,
        oldDisplayName: String?,
    ): DiskRenameResult {
        if (!caseOnly) {
            val renamed = DocumentsContract.renameDocument(context.contentResolver, docUri, newName)
            return if (renamed != null) {
                DiskRenameResult.Succeeded(renamed.toString())
            } else {
                DiskRenameResult.Failed()
            }
        }
        val tempName = "shaft_case_${UUID.randomUUID().toString().take(8)}_$newName"
        val tempUri = DocumentsContract.renameDocument(context.contentResolver, docUri, tempName)
            ?: return DiskRenameResult.Failed()
        val finalUri = DocumentsContract.renameDocument(context.contentResolver, tempUri, newName)
        if (finalUri != null) {
            return DiskRenameResult.Succeeded(finalUri.toString())
        }
        val restoredUri = oldDisplayName?.let { orig ->
            runCatching { DocumentsContract.renameDocument(context.contentResolver, tempUri, orig) }.getOrNull()
        }
        return DiskRenameResult.Failed(liveUri = (restoredUri ?: tempUri).toString())
    }

    private fun deleteSourceUri(context: Context, uri: Uri, current: CurrentLocation): Boolean = try {
        when {
            uri.scheme == "file" -> uri.path?.let(::File)?.let { !it.exists() || it.delete() } ?: false
            uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY ->
                context.contentResolver.delete(uri, null, null) > 0
            uri.scheme == "content" -> DocumentsContract.deleteDocument(context.contentResolver, uri)
            else -> false
        }
    } catch (e: SecurityException) {
        Timber.tag(TAG).w(e, "无权删除原文件 %s (%s)", uri, current.displayName)
        false
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "删除原文件失败 %s", uri)
        false
    }

    private fun deleteUri(context: Context, uri: Uri) {
        runCatching {
            when {
                uri.scheme == "file" -> uri.path?.let(::File)?.delete()
                uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY ->
                    context.contentResolver.delete(uri, null, null)
                uri.scheme == "content" -> DocumentsContract.deleteDocument(context.contentResolver, uri)
            }
        }
    }

    private fun resolveSafParentDocumentUri(
        context: Context,
        docUri: Uri,
        treeUri: Uri,
        docId: String?,
    ): Uri? {
        if (treeUri.authority == DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY && docId != null) {
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
            val parentDocId = DownloadMigrationPathRules.parentExternalStorageDocId(docId) ?: return null
            if (!DownloadMigrationPathRules.isDocIdUnderTree(parentDocId, treeDocId, allowEqual = true)) {
                return null
            }
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val path = runCatching { DocumentsContract.findDocumentPath(context.contentResolver, docUri) }.getOrNull()
            val ids = path?.path
            if (ids != null && ids.size >= 2) {
                return DocumentsContract.buildDocumentUriUsingTree(treeUri, ids[ids.size - 2])
            }
        }
        return null
    }

    private fun recordSafCleanupDir(
        treeUri: Uri,
        docId: String?,
        out: MutableSet<SafParentRef>,
    ) {
        if (treeUri.authority != DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY || docId == null) return
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return
        val parentDocId = DownloadMigrationPathRules.parentExternalStorageDocId(docId) ?: return
        if (DownloadMigrationPathRules.isDocIdUnderTree(parentDocId, treeDocId, allowEqual = false)) {
            out.add(SafParentRef(treeUri, treeDocId, parentDocId))
        }
    }

    private fun cleanupEmptyLegacyDirectories(dirs: Set<File>, externalStorageRoot: String) {
        if (dirs.isEmpty()) return
        val protectedRoots = setOf(
            DownloadMigrationPathRules.normalizePhysicalPath(externalStorageRoot),
            DownloadMigrationPathRules.normalizePhysicalPath(
                File(externalStorageRoot, Environment.DIRECTORY_PICTURES).absolutePath,
            ),
            DownloadMigrationPathRules.normalizePhysicalPath(
                File(externalStorageRoot, Environment.DIRECTORY_DOWNLOADS).absolutePath,
            ),
            DownloadMigrationPathRules.normalizePhysicalPath(
                File(externalStorageRoot, Environment.DIRECTORY_DOCUMENTS).absolutePath,
            ),
            DownloadMigrationPathRules.normalizePhysicalPath(
                File(externalStorageRoot, Environment.DIRECTORY_DCIM).absolutePath,
            ),
            DownloadMigrationPathRules.normalizePhysicalPath(
                File(externalStorageRoot, Environment.DIRECTORY_MOVIES).absolutePath,
            ),
        ).filterNotNull().map { it.lowercase() }.toSet()

        val sorted = dirs.sortedByDescending { it.absolutePath.length }
        for (startDir in sorted) {
            var cur: File? = startDir
            while (cur != null) {
                val norm = DownloadMigrationPathRules.normalizePhysicalPath(cur.absolutePath)?.lowercase() ?: break
                if (norm in protectedRoots) break
                val underProtected = protectedRoots.any { root -> norm.startsWith("$root/") }
                if (!underProtected) break
                val children = cur.listFiles() ?: break
                if (children.isNotEmpty()) break
                if (!cur.delete()) break
                cur = cur.parentFile
            }
        }
    }

    private fun cleanupEmptySafDirectories(context: Context, refs: Set<SafParentRef>) {
        if (refs.isEmpty()) return
        val sorted = refs.sortedByDescending { it.dirDocId.length }
        for (ref in sorted) {
            var curDocId: String? = ref.dirDocId
            while (curDocId != null &&
                DownloadMigrationPathRules.isDocIdUnderTree(curDocId, ref.treeDocId, allowEqual = false)
            ) {
                if (!isSafDirEmpty(context, ref.treeUri, curDocId)) break
                val dirUri = DocumentsContract.buildDocumentUriUsingTree(ref.treeUri, curDocId)
                val deleted = runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, dirUri)
                }.getOrDefault(false)
                if (!deleted) break
                curDocId = DownloadMigrationPathRules.parentExternalStorageDocId(curDocId)
            }
        }
    }

    private fun isSafDirEmpty(context: Context, treeUri: Uri, dirDocId: String): Boolean {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        return runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                !cursor.moveToFirst()
            } ?: false
        }.getOrDefault(false)
    }

    private fun notifyMediaScannerAfterDirectMove(
        context: Context,
        oldPhysicalPath: String?,
        newUri: Uri,
        mime: String,
    ) {
        if (oldPhysicalPath != null) {
            runCatching { MediaScannerConnection.scanFile(context, arrayOf(oldPhysicalPath), null, null) }
        }
        if (newUri.authority == DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY) {
            val newDocId = runCatching { DocumentsContract.getDocumentId(newUri) }.getOrNull()
            val newPath = DownloadMigrationPathRules.resolveExternalStoragePhysicalPath(
                docId = newDocId,
                externalStorageRoot = Environment.getExternalStorageDirectory().absolutePath,
                documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).absolutePath,
            )
            if (newPath != null) {
                if (SilentDownload.applies(mime)) {
                    SilentDownload.backdateFile(File(newPath))
                } else {
                    runCatching {
                        MediaScannerConnection.scanFile(context, arrayOf(newPath), arrayOf(mime), null)
                    }
                }
            }
        }
    }

    private fun notifyLegacyMediaScanner(context: Context, oldFile: File, newFile: File, mime: String) {
        runCatching { MediaScannerConnection.scanFile(context, arrayOf(oldFile.absolutePath), null, null) }
        if (SilentDownload.applies(mime)) {
            SilentDownload.backdateFile(newFile)
        } else {
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(newFile.absolutePath), arrayOf(mime), null)
            }
        }
    }

    private fun legacyTargetFile(
        externalStorageRoot: String,
        collection: StorageChoice.MediaStore.Collection,
        relPath: RelativePath,
    ): File {
        val root = File(externalStorageRoot, DownloadMigrationPathRules.collectionRoot(collection))
        val dir = relPath.directory.fold(root) { acc, seg -> File(acc, seg) }
        return File(dir, relPath.filename)
    }

    private fun defaultBackend(context: Context, choice: StorageChoice): StorageBackend = when (choice) {
        is StorageChoice.MediaStore -> MediaStoreBackend(context, choice.collection)
        is StorageChoice.Saf -> SafBackend(context, choice.treeUri)
        StorageChoice.AppCache -> AppCacheBackend(context)
    }

    private fun isStorageWritable(context: Context, choice: StorageChoice, sdkInt: Int): Boolean = when (choice) {
        is StorageChoice.MediaStore -> if (sdkInt >= Build.VERSION_CODES.Q) {
            true
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }

        is StorageChoice.Saf -> runCatching {
            val hasPersist = context.contentResolver.persistedUriPermissions.any {
                it.uri == choice.treeUri && it.isWritePermission
            }
            if (!hasPersist) return@runCatching false
            DocumentFile.fromTreeUri(context, choice.treeUri)?.canWrite() == true
        }.getOrDefault(false)

        StorageChoice.AppCache -> true
    }

    private fun storageKey(choice: StorageChoice): String = when (choice) {
        is StorageChoice.MediaStore -> "ms:${choice.collection.name}"
        is StorageChoice.Saf -> "saf:${choice.treeUri}"
        StorageChoice.AppCache -> "cache"
    }

    private fun destinationKey(choice: StorageChoice, relPath: RelativePath): String =
        "${storageKey(choice)}|${relPath.joinTo().lowercase()}"
}
