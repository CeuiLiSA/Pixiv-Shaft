package ceui.pixiv.download.maintenance

import android.net.Uri
import android.os.Build
import android.os.Environment
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.download.template.TemplateNode
import ceui.pixiv.download.template.TemplateParser

/**
 * 既有下载文件迁移 / 整理的纯逻辑路径比对与动作路由规则（issue #1363）。
 *
 * 刻意与 ContentResolver / Room 解耦，所有关键判定（目录比对、MediaStore 集合匹配、
 * SAF ExternalStorage docId 拼装、跨存储同物理文件防自删、动作路由）均可直接跑纯 JVM 单测。
 */
object DownloadMigrationPathRules {

    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    const val DOWNLOADS_DOCUMENTS_AUTHORITY = "com.android.providers.downloads.documents"

    enum class StorageKind {
        MEDIA_IMAGES,
        MEDIA_DOWNLOADS,
        MEDIA_OTHER,
        SAF,
        LEGACY_FILE,
        OTHER,
    }

    enum class MediaStoreTable {
        IMAGES,
        VIDEO,
        DOWNLOADS,
        FILES,
        UNKNOWN,
    }

    enum class ActionKind {
        /** 磁盘位置已符合最新设置（含源与目标指向同一物理文件），仅同步 DB 的 fileName / filePath。 */
        SYNC_DB_ONLY,

        /** 同存储、同目录，仅改文件名（原地 rename，零拷贝）。 */
        RENAME_IN_PLACE,

        /** 同存储换目录（可选同时改名）：MediaStore update RELATIVE_PATH / SAF moveDocument / File.renameTo。 */
        MOVE_IN_PLACE,

        /** 跨存储或跨 SAF 树迁移：安全拷贝 → 完整性与落地名校验 → 更新 DB → 删除源文件。 */
        MIGRATE_CROSS_STORAGE,
    }

    sealed interface Decision {
        data object AlreadyMatching : Decision
        data class Execute(val action: ActionKind) : Decision
    }

    data class CurrentLocation(
        val uriString: String,
        val storageKind: StorageKind,
        val displayName: String?,
        /** MediaStore 原始 RELATIVE_PATH（如 `Pictures/ShaftImages/`），仅 MediaStore 行有值。 */
        val mediaStoreRelativePath: String? = null,
        val mediaStoreTable: MediaStoreTable? = null,
        /** 相对于存储根的子目录段（不透明 provider 拿不到时为 null）。 */
        val directory: List<String>? = null,
        /** 规范化物理路径（能安全推导时非 null），用于检测源和目标是否重叠于同一物理文件。 */
        val canonicalPhysicalPath: String? = null,
        val safAuthority: String? = null,
        val safTreeUri: Uri? = null,
        val safDocId: String? = null,
        val fileSize: Long? = null,
    )

    private val NOVEL_EXTENSIONS = setOf("txt", "md", "epub", "pdf")

    fun extractNovelExtension(vararg names: String?): String? {
        for (name in names) {
            if (name.isNullOrEmpty()) continue
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.lastIndex) continue
            val ext = name.substring(dot + 1).lowercase()
            if (ext in NOVEL_EXTENSIONS) return ext
        }
        return null
    }

    fun mimeForExtension(ext: String?): String = when (ext?.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "avif" -> "image/avif"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "mp4" -> "video/mp4"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        "epub" -> "application/epub+zip"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    fun mediaStoreTableFromPath(encodedOrDecodedPath: String?): MediaStoreTable {
        val path = encodedOrDecodedPath?.lowercase() ?: return MediaStoreTable.UNKNOWN
        return when {
            "/images/" in path -> MediaStoreTable.IMAGES
            "/video/" in path -> MediaStoreTable.VIDEO
            "/downloads" in path -> MediaStoreTable.DOWNLOADS
            "/file" in path -> MediaStoreTable.FILES
            else -> MediaStoreTable.UNKNOWN
        }
    }

    fun collectionRoot(collection: StorageChoice.MediaStore.Collection): String = when (collection) {
        StorageChoice.MediaStore.Collection.Images -> Environment.DIRECTORY_PICTURES
        StorageChoice.MediaStore.Collection.Downloads -> Environment.DIRECTORY_DOWNLOADS
    }

    fun targetMediaStoreRelativeDir(
        collection: StorageChoice.MediaStore.Collection,
        relPath: RelativePath,
    ): String = (listOf(collectionRoot(collection)) + relPath.directory).joinToString("/") + "/"

    fun relativePathsEqual(a: String, b: String): Boolean =
        a.trim('/').equals(b.trim('/'), ignoreCase = true)

    fun parseMediaStoreRelativePath(relativePath: String?): Pair<StorageKind, List<String>?> {
        if (relativePath.isNullOrBlank()) return StorageKind.MEDIA_OTHER to null
        val segments = relativePath.split('/', '\\').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return StorageKind.MEDIA_OTHER to null
        return when {
            segments.first().equals(Environment.DIRECTORY_PICTURES, ignoreCase = true) ->
                StorageKind.MEDIA_IMAGES to segments.drop(1)
            segments.first().equals(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true) ||
                segments.first().equals("Downloads", ignoreCase = true) ->
                StorageKind.MEDIA_DOWNLOADS to segments.drop(1)
            else -> StorageKind.MEDIA_OTHER to segments
        }
    }

    fun isCompatibleMediaStoreTableForInPlaceUpdate(
        table: MediaStoreTable?,
        targetCollection: StorageChoice.MediaStore.Collection,
        mime: String,
    ): Boolean = when (targetCollection) {
        StorageChoice.MediaStore.Collection.Downloads -> table == MediaStoreTable.DOWNLOADS
        StorageChoice.MediaStore.Collection.Images -> if (mime.startsWith("video/", ignoreCase = true)) {
            table == MediaStoreTable.VIDEO
        } else {
            table == MediaStoreTable.IMAGES
        }
    }

    fun normalizePhysicalPath(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val normalized = raw.replace('\\', '/').replace(Regex("/+"), "/")
        return if (normalized.length > 1) normalized.trimEnd('/') else normalized
    }

    fun isSamePhysicalPathIgnoreCase(a: String?, b: String?): Boolean {
        val na = normalizePhysicalPath(a) ?: return false
        val nb = normalizePhysicalPath(b) ?: return false
        return na.equals(nb, ignoreCase = true)
    }

    /**
     * 两条物理路径指向同一文件（目录忽略大小写、文件名精确一致）。
     * 共享存储上目录大小写不敏感，但文件名精确匹配用于判断用户是否刻意修改了文件名大小写。
     */
    fun isSamePhysicalPathFilenameCaseSensitive(a: String?, b: String?): Boolean {
        val na = normalizePhysicalPath(a) ?: return false
        val nb = normalizePhysicalPath(b) ?: return false
        val aSlash = na.lastIndexOf('/')
        val bSlash = nb.lastIndexOf('/')
        if (aSlash < 0 || bSlash < 0) return na == nb
        val aDir = na.substring(0, aSlash)
        val bDir = nb.substring(0, bSlash)
        val aName = na.substring(aSlash + 1)
        val bName = nb.substring(bSlash + 1)
        return aDir.equals(bDir, ignoreCase = true) && aName == bName
    }

    fun isSameParentDirIgnoreCase(a: String?, b: String?): Boolean {
        val na = normalizePhysicalPath(a) ?: return false
        val nb = normalizePhysicalPath(b) ?: return false
        val aSlash = na.lastIndexOf('/')
        val bSlash = nb.lastIndexOf('/')
        if (aSlash < 0 || bSlash < 0) return false
        return na.substring(0, aSlash).equals(nb.substring(0, bSlash), ignoreCase = true)
    }

    /** 同一物理文件（忽略大小写相等），但文件名大小写不同。 */
    fun isCaseOnlyFilenameDiff(a: String?, b: String?): Boolean =
        isSamePhysicalPathIgnoreCase(a, b) && !isSamePhysicalPathFilenameCaseSensitive(a, b)

    fun directoriesEqualIgnoreCase(a: List<String>, b: List<String>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (!a[i].equals(b[i], ignoreCase = true)) return false
        }
        return true
    }

    fun buildExternalStorageDocId(rootDocId: String, relPath: RelativePath): String {
        val relative = relPath.joinTo()
        return when {
            relative.isEmpty() -> rootDocId
            rootDocId.endsWith(":") || rootDocId.endsWith("/") -> "$rootDocId$relative"
            else -> "$rootDocId/$relative"
        }
    }

    fun buildExternalStorageDirDocId(rootDocId: String, directory: List<String>): String {
        if (directory.isEmpty()) return rootDocId
        val relDir = directory.joinToString("/")
        return when {
            rootDocId.endsWith(":") || rootDocId.endsWith("/") -> "$rootDocId$relDir"
            else -> "$rootDocId/$relDir"
        }
    }

    /**
     * 从 ExternalStorageProvider docId（如 `primary:Pictures/Shaft/a.jpg` 或 `primary:a.jpg`）
     * 计算父目录 docId（`primary:Pictures/Shaft` 或 `primary:`）。无法安全解析时返回 null。
     */
    fun parentExternalStorageDocId(docId: String?): String? {
        if (docId.isNullOrEmpty()) return null
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val rel = docId.substring(colon + 1).trimEnd('/')
        if (rel.isEmpty()) return null
        val slash = rel.lastIndexOf('/')
        val parentRel = if (slash < 0) "" else rel.substring(0, slash)
        return docId.substring(0, colon + 1) + parentRel
    }

    /** 判断 [docId] 是否严格位于 [treeDocId] 之下（可用于同树 `moveDocument` 或空目录清理守卫）。 */
    fun isDocIdUnderTree(docId: String?, treeDocId: String?, allowEqual: Boolean = true): Boolean {
        if (docId.isNullOrEmpty() || treeDocId.isNullOrEmpty()) return false
        val colonA = docId.indexOf(':')
        val colonB = treeDocId.indexOf(':')
        if (colonA <= 0 || colonB <= 0) return false
        val volA = docId.substring(0, colonA)
        val volB = treeDocId.substring(0, colonB)
        if (!volA.equals(volB, ignoreCase = true)) return false
        val relA = docId.substring(colonA + 1).trim('/')
        val relB = treeDocId.substring(colonB + 1).trim('/')
        if (relB.isEmpty()) {
            return allowEqual || relA.isNotEmpty()
        }
        if (relA.equals(relB, ignoreCase = true)) return allowEqual
        return relA.length > relB.length &&
            relA.regionMatches(0, relB, 0, relB.length, ignoreCase = true) &&
            relA[relB.length] == '/'
    }

    /** 比较两个 ExternalStorage docId：卷名和目录段忽略大小写，最后文件名精确区分大小写。 */
    fun externalStorageDocIdsMatch(actualDocId: String, expectedDocId: String): Boolean {
        val colonA = actualDocId.indexOf(':')
        val colonB = expectedDocId.indexOf(':')
        if (colonA <= 0 || colonB <= 0) return actualDocId == expectedDocId
        val volA = actualDocId.substring(0, colonA)
        val volB = expectedDocId.substring(0, colonB)
        if (!volA.equals(volB, ignoreCase = true)) return false
        val relA = actualDocId.substring(colonA + 1).trim('/')
        val relB = expectedDocId.substring(colonB + 1).trim('/')
        val slashA = relA.lastIndexOf('/')
        val slashB = relB.lastIndexOf('/')
        val dirA = if (slashA < 0) "" else relA.substring(0, slashA)
        val dirB = if (slashB < 0) "" else relB.substring(0, slashB)
        val nameA = if (slashA < 0) relA else relA.substring(slashA + 1)
        val nameB = if (slashB < 0) relB else relB.substring(slashB + 1)
        return dirA.equals(dirB, ignoreCase = true) && nameA == nameB
    }

    /** 比较两个 ExternalStorage 目录 docId（忽略大小写与尾部斜杠）。 */
    fun externalStorageDirDocIdsEqual(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        val colonA = a.indexOf(':')
        val colonB = b.indexOf(':')
        if (colonA <= 0 || colonB <= 0) return a.equals(b, ignoreCase = true)
        val volA = a.substring(0, colonA)
        val volB = b.substring(0, colonB)
        val relA = a.substring(colonA + 1).trim('/')
        val relB = b.substring(colonB + 1).trim('/')
        return volA.equals(volB, ignoreCase = true) && relA.equals(relB, ignoreCase = true)
    }

    fun resolveExternalStoragePhysicalPath(
        docId: String?,
        externalStorageRoot: String,
        documentsDir: String,
    ): String? {
        if (docId.isNullOrEmpty()) return null
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val relative = docId.substring(colon + 1).trim('/')
        val root = when {
            volume.equals("primary", ignoreCase = true) -> externalStorageRoot.trimEnd('/')
            volume.equals("home", ignoreCase = true) -> documentsDir.trimEnd('/')
            else -> "/storage/$volume"
        }
        return normalizePhysicalPath(if (relative.isEmpty()) root else "$root/$relative")
    }

    fun resolveDownloadsDocumentPhysicalPath(docId: String?): String? {
        if (docId.isNullOrEmpty() || !docId.startsWith("raw:/")) return null
        return normalizePhysicalPath(docId.removePrefix("raw:"))
    }

    fun resolveTargetPhysicalPath(
        storage: StorageChoice,
        relPath: RelativePath,
        externalStorageRoot: String,
        documentsDir: String,
        safTreeAuthority: String? = null,
        safTreeDocId: String? = null,
    ): String? = when (storage) {
        is StorageChoice.MediaStore -> {
            val rootDir = collectionRoot(storage.collection)
            normalizePhysicalPath(
                (listOf(externalStorageRoot.trimEnd('/'), rootDir) + relPath.segments).joinToString("/"),
            )
        }
        is StorageChoice.Saf -> when (safTreeAuthority) {
            EXTERNAL_STORAGE_AUTHORITY -> {
                val targetDocId = safTreeDocId?.let { buildExternalStorageDocId(it, relPath) }
                resolveExternalStoragePhysicalPath(targetDocId, externalStorageRoot, documentsDir)
            }
            DOWNLOADS_DOCUMENTS_AUTHORITY -> {
                val base = resolveDownloadsDocumentPhysicalPath(safTreeDocId)
                base?.let { normalizePhysicalPath("$it/${relPath.joinTo()}") }
            }
            else -> null
        }
        StorageChoice.AppCache -> null
    }

    /**
     * 决定对一条既有记录执行何种迁移/整理动作。
     *
     * @param existingTargetMatchesSelf 仅当无法静态对比源与目标位置（例如不透明 SAF provider）时，
     *   调用方通过 `targetBackend.findExistingUri(targetRelPath) == sourceUri` 传入判定结果。
     */
    fun decideAction(
        current: CurrentLocation,
        targetStorage: StorageChoice,
        targetRelPath: RelativePath,
        mime: String,
        oldDbFileName: String,
        newDbFileName: String,
        targetPhysicalPath: String?,
        targetTreeDocId: String? = null,
        existingTargetMatchesSelf: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Decision {
        val dbKeyMatches = oldDbFileName == newDbFileName

        return when (targetStorage) {
            is StorageChoice.MediaStore -> decideForMediaStore(
                current = current,
                collection = targetStorage.collection,
                targetRelPath = targetRelPath,
                mime = mime,
                dbKeyMatches = dbKeyMatches,
                targetPhysicalPath = targetPhysicalPath,
                sdkInt = sdkInt,
            )

            is StorageChoice.Saf -> decideForSaf(
                current = current,
                targetTreeUri = targetStorage.treeUri,
                targetRelPath = targetRelPath,
                dbKeyMatches = dbKeyMatches,
                targetPhysicalPath = targetPhysicalPath,
                targetTreeDocId = targetTreeDocId,
                existingTargetMatchesSelf = existingTargetMatchesSelf,
            )

            StorageChoice.AppCache -> Decision.AlreadyMatching
        }
    }

    private fun decideForMediaStore(
        current: CurrentLocation,
        collection: StorageChoice.MediaStore.Collection,
        targetRelPath: RelativePath,
        mime: String,
        dbKeyMatches: Boolean,
        targetPhysicalPath: String?,
        sdkInt: Int,
    ): Decision {
        if (sdkInt >= Build.VERSION_CODES.Q) {
            val expectedRelDir = targetMediaStoreRelativeDir(collection, targetRelPath)
            val isSourceMediaStore = current.storageKind == StorageKind.MEDIA_IMAGES ||
                current.storageKind == StorageKind.MEDIA_DOWNLOADS ||
                current.storageKind == StorageKind.MEDIA_OTHER

            if (isSourceMediaStore) {
                val canInPlace = isCompatibleMediaStoreTableForInPlaceUpdate(
                    current.mediaStoreTable,
                    collection,
                    mime,
                )
                val dirMatches = current.mediaStoreRelativePath != null &&
                    relativePathsEqual(current.mediaStoreRelativePath, expectedRelDir)
                val nameMatches = current.displayName == targetRelPath.filename

                if (dirMatches && nameMatches &&
                    (canInPlace || current.mediaStoreTable == MediaStoreTable.FILES)
                ) {
                    return if (dbKeyMatches) {
                        Decision.AlreadyMatching
                    } else {
                        Decision.Execute(ActionKind.SYNC_DB_ONLY)
                    }
                }
                if (canInPlace) {
                    return if (dirMatches) {
                        Decision.Execute(ActionKind.RENAME_IN_PLACE)
                    } else {
                        Decision.Execute(ActionKind.MOVE_IN_PLACE)
                    }
                }
                if (isSamePhysicalPathIgnoreCase(current.canonicalPhysicalPath, targetPhysicalPath)) {
                    return if (isCaseOnlyFilenameDiff(current.canonicalPhysicalPath, targetPhysicalPath)) {
                        Decision.Execute(ActionKind.RENAME_IN_PLACE)
                    } else if (dirMatches && nameMatches && dbKeyMatches) {
                        Decision.AlreadyMatching
                    } else {
                        Decision.Execute(ActionKind.SYNC_DB_ONLY)
                    }
                }
                return Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE)
            }

            // 源是 SAF / file://，目标是 Q+ MediaStore：先检测是否重叠于同一物理文件
            if (isSamePhysicalPathIgnoreCase(current.canonicalPhysicalPath, targetPhysicalPath)) {
                return if (isCaseOnlyFilenameDiff(current.canonicalPhysicalPath, targetPhysicalPath)) {
                    Decision.Execute(ActionKind.RENAME_IN_PLACE)
                } else {
                    Decision.Execute(ActionKind.SYNC_DB_ONLY)
                }
            }
            return Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE)
        }

        // pre-Q: MediaStoreBackend 实际落盘在 public file:// 路径
        if (current.storageKind == StorageKind.LEGACY_FILE) {
            if (isSamePhysicalPathFilenameCaseSensitive(current.canonicalPhysicalPath, targetPhysicalPath)) {
                return if (dbKeyMatches) {
                    Decision.AlreadyMatching
                } else {
                    Decision.Execute(ActionKind.SYNC_DB_ONLY)
                }
            }
            return if (isSameParentDirIgnoreCase(current.canonicalPhysicalPath, targetPhysicalPath)) {
                Decision.Execute(ActionKind.RENAME_IN_PLACE)
            } else {
                Decision.Execute(ActionKind.MOVE_IN_PLACE)
            }
        }
        if (isSamePhysicalPathIgnoreCase(current.canonicalPhysicalPath, targetPhysicalPath)) {
            return if (isCaseOnlyFilenameDiff(current.canonicalPhysicalPath, targetPhysicalPath)) {
                Decision.Execute(ActionKind.RENAME_IN_PLACE)
            } else {
                Decision.Execute(ActionKind.SYNC_DB_ONLY)
            }
        }
        return Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE)
    }

    private fun decideForSaf(
        current: CurrentLocation,
        targetTreeUri: Uri,
        targetRelPath: RelativePath,
        dbKeyMatches: Boolean,
        targetPhysicalPath: String?,
        targetTreeDocId: String?,
        existingTargetMatchesSelf: Boolean,
    ): Decision {
        if (current.storageKind == StorageKind.SAF) {
            val sameTree = current.safTreeUri != null && current.safTreeUri == targetTreeUri

            // ExternalStorageProvider: 凭 docId 精确判定目录与文件名
            if (targetTreeUri.authority == EXTERNAL_STORAGE_AUTHORITY &&
                current.safAuthority == EXTERNAL_STORAGE_AUTHORITY &&
                targetTreeDocId != null &&
                current.safDocId != null
            ) {
                val expectedDocId = buildExternalStorageDocId(targetTreeDocId, targetRelPath)
                if (externalStorageDocIdsMatch(current.safDocId, expectedDocId)) {
                    return if (sameTree && dbKeyMatches) {
                        Decision.AlreadyMatching
                    } else {
                        Decision.Execute(ActionKind.SYNC_DB_ONLY)
                    }
                }
                if (sameTree) {
                    val srcParentDocId = parentExternalStorageDocId(current.safDocId)
                    val targetParentDocId = buildExternalStorageDirDocId(targetTreeDocId, targetRelPath.directory)
                    return if (externalStorageDirDocIdsEqual(srcParentDocId, targetParentDocId)) {
                        Decision.Execute(ActionKind.RENAME_IN_PLACE)
                    } else {
                        Decision.Execute(ActionKind.MOVE_IN_PLACE)
                    }
                }
            }

            // 跨树或任意 provider 的物理路径重合防自删
            if (isSamePhysicalPathIgnoreCase(current.canonicalPhysicalPath, targetPhysicalPath)) {
                return when {
                    isCaseOnlyFilenameDiff(current.canonicalPhysicalPath, targetPhysicalPath) ->
                        Decision.Execute(ActionKind.RENAME_IN_PLACE)
                    sameTree && dbKeyMatches -> Decision.AlreadyMatching
                    else -> Decision.Execute(ActionKind.SYNC_DB_ONLY)
                }
            }

            if (existingTargetMatchesSelf) {
                return if (sameTree && dbKeyMatches) {
                    Decision.AlreadyMatching
                } else {
                    Decision.Execute(ActionKind.SYNC_DB_ONLY)
                }
            }

            if (sameTree) {
                if (current.directory != null) {
                    val dirMatches = directoriesEqualIgnoreCase(current.directory, targetRelPath.directory)
                    val nameMatches = current.displayName == targetRelPath.filename
                    return when {
                        dirMatches && nameMatches -> if (dbKeyMatches) {
                            Decision.AlreadyMatching
                        } else {
                            Decision.Execute(ActionKind.SYNC_DB_ONLY)
                        }
                        dirMatches -> Decision.Execute(ActionKind.RENAME_IN_PLACE)
                        else -> Decision.Execute(ActionKind.MOVE_IN_PLACE)
                    }
                }
                return Decision.Execute(ActionKind.MOVE_IN_PLACE)
            }
            return Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE)
        }

        // 源是 MediaStore / file://，目标是 SAF：先查物理路径是否重合（例如 SAF 选了 Pictures）
        if (isSamePhysicalPathIgnoreCase(current.canonicalPhysicalPath, targetPhysicalPath)) {
            return if (isCaseOnlyFilenameDiff(current.canonicalPhysicalPath, targetPhysicalPath)) {
                Decision.Execute(ActionKind.RENAME_IN_PLACE)
            } else {
                Decision.Execute(ActionKind.SYNC_DB_ONLY)
            }
        }
        return Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE)
    }

    /** 检查模板 AST 是否引用了指定变量（如小说模板中的 `series_order`）。 */
    fun templateUsesVariable(templateSource: String, varName: String): Boolean {
        val nodes = runCatching { TemplateParser(templateSource).parseAll() }.getOrNull() ?: return false
        return nodesUseVariable(nodes, varName)
    }

    private fun nodesUseVariable(nodes: List<TemplateNode>, varName: String): Boolean {
        for (node in nodes) {
            when (node) {
                is TemplateNode.Variable -> if (node.name == varName) return true
                is TemplateNode.Conditional -> if (nodesUseVariable(node.body, varName)) return true
                is TemplateNode.Literal -> Unit
            }
        }
        return false
    }
}
