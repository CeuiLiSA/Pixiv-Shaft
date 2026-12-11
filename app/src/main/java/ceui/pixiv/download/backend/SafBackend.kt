package ceui.pixiv.download.backend

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.deleteDocument
import android.provider.DocumentsContract.isDocumentUri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import ceui.lisa.BuildConfig.BUILD_TYPE
import ceui.pixiv.download.model.RelativePath
import timber.log.Timber
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "SafBackend"
private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

/**
 * Strategy: write under a user-chosen tree URI ([treeUri]) using [DocumentFile].
 * Creates (or reuses) each intermediate directory implied by [RelativePath.directory],
 * then creates (or overwrites) the final file.
 */
class SafBackend(
    private val context: Context,
    private val treeUri: Uri,
) : StorageBackend {
    override val autoRenamesOnConflict: Boolean get() = true
    // 只保留最轻量的缓存：路径 -> DocumentFile
    private val directoryCache = ConcurrentHashMap<String, DocumentFile>()

    // 并发控制：只在创建期间存在
    private val creatingPaths = ConcurrentHashMap<String, CreatingState>()
    private val pathLocks = ConcurrentHashMap<String, Any>()
    private data class CreatingState(
        val future: CompletableFuture<DocumentFile>,  // 注意：直接存 DocumentFile，不是 PathNode
        val thread: Thread,
        val startTime: Long
    )
    /**
     * 对 createFile 因碰撞自动改名后返回的 document URI 做手术，剥掉
     * 提供者追加的 " (X)" 后缀，反推出已存在旧文件的 URI：
     * .../document/...%2Fphoto%20(1).jpg → .../document/...%2Fphoto.jpg
     * （能返回 "photo (1).jpg" 就说明目录里必有 "photo.jpg"。）
     *
     * 编解码必须用 [Uri.decode]/[Uri.encode]：URLDecoder 会把文件名里的
     * 字面 "+" 解码成空格，标题含 "+" 的作品会算错旧文件 URI，白白掉进
     * 慢速兜底。
     */
    private fun cleanFileNameInUri(uriString: String): String {
        val lastSlash = uriString.lastIndexOf('/')
        if (lastSlash == -1) return uriString

        val pathPart = uriString.substring(0, lastSlash + 1)
        val decodedFileName = Uri.decode(uriString.substring(lastSlash + 1))
        val cleanedFileName = decodedFileName
            .replace(Regex("\\(\\d+\\)(?=\\.\\w+$)"), "")  // 移除扩展名前的 (数字)
            .replace(Regex("\\s+(?=\\.\\w+$)"), "")        // 移除扩展名前的空格
        return pathPart + Uri.encode(cleanedFileName)
    }

    /** 防御性检查：URI 是否指向一个真实存在、且不是目录的 document。 */
    private fun isActualFile(uri: Uri): Boolean {
        if (!isDocumentUri(context, uri)) {
            return false
        }
        try {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null, null, null
            ).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    return DocumentsContract.Document.MIME_TYPE_DIR != cursor.getString(0)
                }
            }
        } catch (_: Exception) {
            return false
        }
        return false
    }

    /**
     * @wangwang-code
     * 利用createFile的特性，推到已有文件的URL，findExistingDocument作为兜底策略
     * **/
    override fun replace(relPath: RelativePath, mime: String): StorageBackend.WriteHandle {
        val parent = ensureDirectory(relPath.directory)
        val created = parent.createFile(mime, relPath.filename)
            ?: error("DocumentFile.createFile returned null for $relPath under $treeUri")
        if (created.name == relPath.filename) {
            return handleFor(created, mime)
        }
        // 碰撞：createFile 返回了自动改名的 " (X)" 文档。从它的 URI 反推旧文件
        // URI，删旧再重建 —— 常数次 IPC 完成真覆盖，不触碰 O(N) 的目录扫描。
        val cleanedUri = cleanFileNameInUri(created.uri.toString()).toUri()
        runCatching { created.delete() }
        if (isActualFile(cleanedUri)) {
            try {
                Timber.tag(TAG).d("replace: delete via cleaned uri %s", cleanedUri)
                if (deleteDocument(context.contentResolver, cleanedUri)) {
                    val fresh = parent.createFile(mime, relPath.filename)
                        ?: error("DocumentFile.createFile returned null for $relPath under $treeUri")
                    return handleFor(fresh, mime)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e)
            }
        }
        // URI 手术落空（提供者的重名规则和预期不符等）：按 externalstorage 的
        // docId 结构直接构造目标 URI 再试一次。
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val dirRelativePath = relPath.directory.joinToString("/")
        val dirDocId = if (dirRelativePath.isEmpty()) rootDocId else "$rootDocId/$dirRelativePath"
        val targetFileUri =
            DocumentsContract.buildDocumentUriUsingTree(treeUri, "$dirDocId/${relPath.filename}")
        if (isActualFile(targetFileUri)) {
            try {
                Timber.tag(TAG).d("replace: delete via direct doc id %s", targetFileUri)
                if (deleteDocument(context.contentResolver, targetFileUri)) {
                    val fresh = parent.createFile(mime, relPath.filename)
                        ?: error("DocumentFile.createFile returned null for $relPath under $treeUri")
                    return handleFor(fresh, mime)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e)
            }
        }
        // 仍然失败：O(N) 兜底，一次 query 拉全目录建 id 映射后按名删除。
        Timber.tag(TAG).w("replace: falling back to O(N) findExistingDocument for %s", relPath)
        val existing = findExistingDocument(parent, relPath.filename)
        if (existing != null && existing.isFile) {
            if (!existing.delete()) {
                Timber.tag(TAG).w("replace: stale file not deleted, provider will suffix: %s", existing.uri)
            }
        }

        val fresh = parent.createFile(mime, relPath.filename)
            ?: error("DocumentFile.createFile returned null for $relPath under $treeUri")
        return handleFor(fresh, mime)
    }

    override fun open(relPath: RelativePath, mime: String): StorageBackend.WriteHandle {
        val parent = ensureDirectory(relPath.directory)
        val doc = parent.createFile(mime, relPath.filename)
            ?: error("DocumentFile.createFile returned null for $relPath under $treeUri")
        return handleFor(doc, mime)
    }

    /**
     * Skip 探测：createFile 碰撞时提供者会自动加 " (X)" 后缀，比较返回名与请求名
     * 即可判定「已存在」，绕开 O(N) 的 findFile。探测文档用完即删。
     */
    override fun skipIfExists(relPath: RelativePath, mime: String): Boolean = try {
        val parent = ensureDirectory(relPath.directory)
        val probe = parent.createFile(mime, relPath.filename)
        if (probe == null) {
            false
        } else {
            val duplicate = probe.name != relPath.filename
            val deleted = runCatching { probe.delete() }.getOrDefault(false)
            if (!deleted) {
                // 探测文档删不掉会在目标名（或其 " (X)" 变体）下留一个 0 字节文件；
                // 留在目标名下时之后每次 Skip 都会碰撞成「已存在」。绝不能静默。
                Timber.tag(TAG).w("skipIfExists: probe not deleted, leaving %s", probe.uri)
            }
            duplicate
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.tag(TAG).w(e, "skipIfExists probe failed for %s — treating as not-exists", relPath)
        false
    }

    /**
     * 一次性拉子目录下的所有文件列表，后续可做缓存以缓解query的高时间成本
     * 其时间成本虽然仍是O(N)，但前面利用createFile碰撞可以规避调用本函数，其本函数可以做缓存
     * 关于缓存，冷调用必做，已有缓存，但是没命中（概率很低，因为只有碰撞出文件存在才会才有可能调用本函数）就query一次+刷新缓存
     */
    private fun findExistingDocument(parent: DocumentFile, displayName: String): DocumentFile? {
        val parentId = DocumentsContract.getDocumentId(parent.uri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(parent.uri, parentId)

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
        cursor?.use {
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)

            // 只存 ID，不创建 DocumentFile
            val idMap = HashMap<String, String>(it.count)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idIndex)
                val name = cursor.getString(nameIndex)
                idMap[name] = id
            }
            // 只有命中的时候，才根据 ID 构建唯一的 DocumentFile
            val targetId = idMap[displayName]
            return targetId?.let {
                DocumentFile.fromSingleUri(
                    context,
                    DocumentsContract.buildDocumentUriUsingTree(parent.uri, it)
                )
            }
        }
        return null
    }


    private fun handleFor(doc: DocumentFile, mime: String): StorageBackend.WriteHandle {
        // If openOutputStream throws, delete the empty document before
        // propagating so we don't leak 0-byte SAF files (issue #857).
        val stream = try {
            context.contentResolver.openOutputStream(doc.uri, "rwt")
                ?: error("openOutputStream returned null for ${doc.uri}")
        } catch (e: Exception) {
            runCatching { doc.delete() }
            throw e
        }
        val onFinish: () -> Unit = {
            // Best-effort gallery visibility: if the SAF tree maps to a real
            // path on shared storage, hand it to MediaScanner so the new file
            // shows up in the gallery without waiting for the next system rescan.
            // For trees on non-primary volumes (SD card, USB) we may not be able
            // to derive a path — in that case we skip silently.
            try {
                resolveFsPath(doc.uri)?.let { fsPath ->
                    if (SilentDownload.applies(mime)) {
                        // 低调下载:不主动通知 MediaScanner。扫描产生的行不归本 app 所有,
                        // Q+ 上事后回拨时间列会被权限拒绝,mtime 也常被 scoped storage 挡下。
                        // 干脆不广而告之 —— 文件立刻对相册 / 选图器完全不可见,等将来系统
                        // 全盘重扫时才以(尽力回拨过的)mtime 入库,不会出现在「最近」前排。
                        SilentDownload.backdateFile(File(fsPath))
                    } else {
                        MediaScannerConnection.scanFile(context, arrayOf(fsPath), arrayOf(mime), null)
                    }
                }
            } catch (e: Exception) {
                // 文档字节已落盘，扫描失败不应撤销下载。
                if (e is CancellationException) throw e
                Timber.w(e, "SafBackend: scan failed for %s", doc.uri)
            }
        }
        // On abort, delete the SAF document we just created (always
        // unconditional — createFile produced a fresh document we own).
        val onAbort: () -> Unit = {
            runCatching { doc.delete() }
        }
        return StorageBackend.WriteHandle(doc.uri, stream, onFinish, onAbort)
    }

    private fun resolveFsPath(docUri: Uri): String? = runCatching {
        // Only ExternalStorageProvider exposes "volume:relative" doc IDs we can
        // reliably translate to a filesystem path. Downloads/MediaStore/Drive
        // providers use opaque IDs — for those, defer to the next system rescan.
        if (docUri.authority != "com.android.externalstorage.documents") return@runCatching null
        val docId = DocumentsContract.getDocumentId(docUri)
        val parts = docId.split(":", limit = 2)
        if (parts.size != 2) return@runCatching null
        val (volume, relative) = parts
        val root = if (volume.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory().absolutePath
        } else {
            "/storage/$volume"
        }
        // Skip exists() — on scoped storage we may not have read access to
        // arbitrary public paths even though the file was just written via SAF.
        // MediaScannerConnection silently no-ops on missing paths anyway.
        File(root, relative).absolutePath
    }.getOrNull()

    override fun exists(relPath: RelativePath): Boolean {
        val parent = findDirectory(relPath.directory) ?: return false
        return parent.findFile(relPath.filename)?.exists() == true
    }

    override fun findExistingUri(relPath: RelativePath): Uri? {
        // 外部存储 provider 的 docId 与相对路径一一对应，直接构造目标 URI 单次查询 O(1) 判定，
        // 避免 DocumentFile.findFile 对目录内全部文件逐个发起 Binder IPC（未下载页每次必全扫）。
        if (treeUri.authority == EXTERNAL_STORAGE_AUTHORITY) {
            return buildExternalStorageDocUri(relPath)?.takeIf(::isActualFile)
        }
        return findUriByTreeQuery(relPath)
    }

    private fun buildExternalStorageDocUri(relPath: RelativePath): Uri? = runCatching {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val relative = relPath.joinTo()
        val targetDocId = when {
            relative.isEmpty() -> rootDocId
            rootDocId.endsWith(":") || rootDocId.endsWith("/") -> "$rootDocId$relative"
            else -> "$rootDocId/$relative"
        }
        DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDocId)
    }.getOrNull()

    private fun findUriByTreeQuery(relPath: RelativePath): Uri? {
        var parentDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        for (dir in relPath.directory) {
            parentDocId = findChildDocumentId(parentDocId, dir, expectDirectory = true) ?: return null
        }
        val fileDocId = findChildDocumentId(parentDocId, relPath.filename, expectDirectory = false) ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, fileDocId)
    }

    private fun findChildDocumentId(
        parentDocId: String,
        displayName: String,
        expectDirectory: Boolean,
    ): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idIdx < 0 || nameIdx < 0) return null
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIdx) != displayName) continue
                    val isDir = mimeIdx >= 0 &&
                        DocumentsContract.Document.MIME_TYPE_DIR == cursor.getString(mimeIdx)
                    if (isDir == expectDirectory) {
                        return cursor.getString(idIdx)
                    }
                }
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).d(e, "findChildDocumentId failed for %s under %s", displayName, parentDocId)
            null
        }
    }

    override fun delete(relPath: RelativePath): Boolean {
        val parent = findDirectory(relPath.directory) ?: return false
        val doc = parent.findFile(relPath.filename) ?: return false
        return doc.delete()
    }

    /**
     * 确保 [segments] 对应的目录树存在并返回其 document URI，供同树 `moveDocument`
     * 复用本实例的并发锁与目录缓存。
     */
    internal fun ensureDirectoryUri(segments: List<String>): Uri = ensureDirectory(segments).uri

    /**
     * @wangwang-code: 为createDirectory添加原子性检查，解决并发场景下多个线程同时请求同一目录路径时的竞争问题。
     * 同时为了避免频繁的锁操作，引入了新的缓存机制。考虑到内存占用问题，我们只缓存最近创建的几个目录。
     * **/
    private fun ensureDirectory(segments: List<String>): DocumentFile {
        val fullPath = segments.joinToString("/")

        // 1. 快速路径：缓存命中
        directoryCache[fullPath]?.let {
            recordStats(fullPath, "hit", -1)
            return it
        }

        // 2. 检查是否正在创建中（带超时保护）
        val state = creatingPaths[fullPath]
        if (state != null) {
            recordStats(fullPath, "waiting", -1)
            try {
                // 添加超时避免永久阻塞
                val result = state.future.get(30, java.util.concurrent.TimeUnit.SECONDS)
                recordStats(fullPath, "wait_success", -1)
                return result
            } catch (e: java.util.concurrent.TimeoutException) {
                recordStats(fullPath, "wait_timeout", -1)
                // 超时后尝试清理并重试
                creatingPaths.remove(fullPath, state)
                // 继续执行，让当前线程获得创建权
            } catch (e: Exception) {
                recordStats(fullPath, "wait_failed", -1)
                creatingPaths.remove(fullPath, state)
                // 失败后重试
            }
        }

        // 3. 获取创建权
        val lock = getLockForPath(fullPath)
        synchronized(lock) {
            // 双重检查
            directoryCache[fullPath]?.let {
                recordStats(fullPath, "hit_after_lock", -1)
                return it
            }

            // 再次检查创建状态
            val existingState = creatingPaths[fullPath]
            if (existingState != null) {
                try {
                    return existingState.future.get(30, java.util.concurrent.TimeUnit.SECONDS)
                } catch (e: java.util.concurrent.TimeoutException) {
                    creatingPaths.remove(fullPath, existingState)
                    // 超时后继续执行创建
                } catch (e: Exception) {
                    creatingPaths.remove(fullPath, existingState)
                    throw e
                }
            }

            // 检查磁盘是否已存在
            val existingDir = findDirectory(segments)
            if (existingDir != null) {
                // 发现已存在，放入缓存
                directoryCache[fullPath] = existingDir
                recordStats(fullPath, "exists_on_disk_fast", -1)
                return existingDir
            }

            // 当前线程获得创建权
            recordStats(fullPath, "creating", -1)
            val createFuture = CompletableFuture<DocumentFile>()
            val creatingState = CreatingState(
                future = createFuture,
                thread = Thread.currentThread(),
                startTime = System.currentTimeMillis()
            )
            creatingPaths[fullPath] = creatingState

            try {
                // 执行创建
                val startTime = System.currentTimeMillis()
                var cur = root()
                var currentPath = ""
                // 记录本次创建过程中缓存的中间路径，用于失败回滚
                val cachedIntermediatePaths = mutableListOf<String>()

                for (seg in segments) {
                    currentPath = if (currentPath.isEmpty()) seg else "$currentPath/$seg"

                    // 检查下级路径是否已缓存
                    val cached = directoryCache[currentPath]
                    if (cached != null) {
                        cur = cached
                    } else {
                        val existing = cur.findFile(seg)
                        cur = when {
                            existing == null -> {
                                cur.createDirectory(seg)
                                    ?: error("Could not create directory '$seg' under ${cur.uri}")
                            }
                            existing.isDirectory -> existing
                            else -> error("Path segment '$seg' exists but is not a directory")
                        }
                        // 缓存每一级路径，并记录以便回滚
                        directoryCache[currentPath] = cur
                        cachedIntermediatePaths.add(currentPath)
                    }
                }

                // 最终路径缓存
                directoryCache[fullPath] = cur

                if (BUILD_TYPE.contains("debug")) {
                    // 记录创建耗时
                    val duration = System.currentTimeMillis() - startTime
                    recordStats(fullPath, "created", duration)
                    if (duration > 100) {
                        Timber.tag("DirectoryCache").w("Slow creation: '$fullPath' took ${duration}ms")
                    }
                }

                // 创建完成，通知所有等待线程
                createFuture.complete(cur)
                // 清理创建状态
                creatingPaths.remove(fullPath, creatingState)

                return cur

            } catch (e: Exception) {
                // 创建失败，通知所有等待线程
                createFuture.completeExceptionally(e)
                // 清理创建状态（使用 remove(key, value) 确保只清理当前线程的状态）
                creatingPaths.remove(fullPath, creatingState)
                // 清除可能的部分缓存（只移除本次创建的路径）
                directoryCache.remove(fullPath)
                // 注意：中间路径缓存保留，因为可能被其他成功创建的线程使用
                // 如果中间路径创建失败，它们应该已经被回滚
                throw e
            }
        }
    }

    private fun getLockForPath(path: String): Any {
        // 使用 computeIfAbsent 确保线程安全
        return pathLocks.computeIfAbsent(path) { Any() }
    }

    private fun recordStats(path: String, event: String, duration: Long) {
        // 输出日志或收集统计
        if (BUILD_TYPE.contains("debug")) {
            Timber.tag("DirectoryCache").d("[$event] '$path' took ${duration}ms")
        }
    }

    private fun findDirectory(segments: List<String>): DocumentFile? {
        var cur: DocumentFile? = root()
        for (seg in segments) {
            cur = cur?.findFile(seg)?.takeIf { it.isDirectory } ?: return null
        }
        return cur
    }

    private fun root(): DocumentFile =
        DocumentFile.fromTreeUri(context, treeUri)
            ?: error("DocumentFile.fromTreeUri failed for $treeUri — tree not accessible")
}
