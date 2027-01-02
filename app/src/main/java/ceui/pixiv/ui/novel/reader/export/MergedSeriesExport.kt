package ceui.pixiv.ui.novel.reader.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.net.toFile
import ceui.lisa.R
import ceui.lisa.database.MergedSeriesExportDao
import ceui.lisa.database.MergedSeriesExportRecord
import ceui.pixiv.download.Downloads
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.config.ResolvedBucket
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.download.sanitize.FsSanitizer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

data class MergedSeriesExportTarget(
    val path: RelativePath,
    val overwrite: OverwritePolicy? = null,
    val beforePublish: (() -> Unit)? = null,
    val useDirectoryTemplate: Boolean = false,
)

internal data class MergedSeriesExportResult(
    val uri: Uri,
    val filename: String,
    val reused: Boolean,
    val retainedPrevious: Boolean,
    val supplementRange: String? = null,
    val noNewChapters: Boolean = false,
)

internal data class MergedSeriesSync(
    val scope: String,
    val storage: StorageChoice,
    val overwrite: OverwritePolicy,
    val original: MergedSeriesExportRecord?,
    val originalIds: List<Long>,
    val missing: List<Int>,
    val unchanged: MergedSeriesExportResult? = null,
)

internal data class MergedSeriesUpdate(
    val reuseWholeFile: Boolean,
    val prefixCount: Int,
    val retirePrevious: Boolean,
)

internal fun planMergedSeriesUpdate(
    policy: OverwritePolicy,
    previousChapters: List<String>?,
    chapters: List<String>,
    sameHeader: Boolean,
): MergedSeriesUpdate {
    val exact = sameHeader && previousChapters == chapters
    val prefixCount = if (sameHeader && previousChapters != null &&
        chapters.take(previousChapters.size) == previousChapters
    ) {
        previousChapters.size
    } else {
        0
    }
    return MergedSeriesUpdate(
        reuseWholeFile = exact && policy != OverwritePolicy.Rename,
        prefixCount = prefixCount,
        retirePrevious = previousChapters != null && policy != OverwritePolicy.Rename,
    )
}

@Singleton
class MergedSeriesExport internal constructor(
    private val context: Context,
    private val dao: MergedSeriesExportDao,
    private val downloads: Downloads,
    private val resolveLocation: () -> ResolvedBucket,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        dao: MergedSeriesExportDao,
    ) : this(context, dao, DownloadsRegistry.downloads, {
        DownloadsRegistry.store.loadOrFallback().resolve(Bucket.NovelSeries)
    })

    private val resolver get() = context.contentResolver
    private val publicationLock = Mutex()

    internal suspend fun planSync(
        accountId: Long,
        seriesId: Long,
        format: ExportFormat,
        target: MergedSeriesExportTarget,
        catalogue: List<Long>,
    ): MergedSeriesSync {
        val location = resolveLocation()
        val destination = FsSanitizer.clean(target.path)
        val legacyScope = exportScope(accountId, seriesId, format, location.storage, destination.directory.joinToString("/"))
        val scope = if (target.useDirectoryTemplate) {
            exportScope(accountId, seriesId, format, location.storage, directoryTemplate(location))
        } else {
            legacyScope
        }
        val original = previousExport(scope, destination, location.storage)
            ?: legacyScope.takeIf { it != scope }?.let { previousExport(it, destination, location.storage) }
        val originalIds = original?.orderedIds()
        check(original == null || originalIds != null) {
            context.getString(R.string.merge_novel_rebuild_required)
        }
        val knownIds = originalIds.orEmpty()
        val knownSet = knownIds.toSet()
        val outsideOriginal = catalogue.toSet() - knownSet
        val verifiedSupplements = dao.supplements(scope)
            .filter { it.orderedIds().orEmpty().any { id -> id in outsideOriginal } }
            .groupBy { it.scope }.values
            .mapNotNull { records ->
                val pending = records.firstOrNull { it.pending }
                if (pending != null) {
                    if (matches(Uri.parse(pending.uri), pending.fileDigest)) {
                        dao.publish(pending)
                        return@mapNotNull pending.copy(pending = false)
                    }
                    dao.clearPending(pending.scope)
                }
                records.firstOrNull { !it.pending && matches(Uri.parse(it.uri), it.fileDigest) }
            }
        val covered = knownSet.toMutableSet()
        verifiedSupplements.forEach { covered.addAll(it.orderedIds().orEmpty()) }
        val missing = catalogue.indices.filter { catalogue[it] !in covered }
        val unchanged = if (catalogue.isNotEmpty() && missing.isEmpty()) {
            val supplement = verifiedSupplements.maxByOrNull { record ->
                catalogue.indexOfLast { it in record.orderedIds().orEmpty() }
            }
            val current = supplement ?: original?.takeIf { matches(Uri.parse(it.uri), it.fileDigest) }
            checkNotNull(current) { context.getString(R.string.merge_novel_rebuild_required) }
            val ranges = supplement?.orderedIds()?.toSet()?.let { ids ->
                chapterRange(catalogue.indices.filter { catalogue[it] in ids })
            }
            result(Uri.parse(current.uri), destination.filename, reused = true).copy(
                supplementRange = ranges?.takeIf { it.isNotEmpty() },
                noNewChapters = true,
            )
        } else {
            null
        }
        return MergedSeriesSync(
            scope,
            location.storage,
            target.overwrite ?: location.overwrite,
            original,
            knownIds,
            missing,
            unchanged,
        )
    }

    internal suspend fun export(
        accountId: Long,
        seriesId: Long,
        format: ExportFormat,
        destination: RelativePath,
        content: MergedNovelContent,
        chapterIds: List<Long>,
        partial: Boolean,
        forceExport: Boolean,
        checkSession: () -> Unit,
        overwrite: OverwritePolicy? = null,
        beforePublish: (() -> Unit)? = null,
        sync: MergedSeriesSync? = null,
        catalogue: List<Long> = chapterIds,
        useDirectoryTemplate: Boolean = false,
        onImage: suspend (String, Int) -> Unit,
    ): MergedSeriesExportResult {
        val location = resolveLocation()
        val storage = sync?.storage ?: location.storage
        val policy = sync?.overwrite ?: overwrite ?: location.overwrite
        val cleanDestination = FsSanitizer.clean(destination)
        val legacyScope = exportScope(accountId, seriesId, format, storage, cleanDestination.directory.joinToString("/"))
        val scope = sync?.scope ?: if (useDirectoryTemplate) {
            exportScope(accountId, seriesId, format, storage, directoryTemplate(location))
        } else {
            legacyScope
        }
        // Reusing file fragments requires matching the renderer's structural version.
        val header = digestParts("1", content.displayTitle, content.author, content.sourceUrl, content.caption)
        check(chapterIds.size == content.chapters.size)
        val chapters = chapterIds.zip(content.chapters) { id, chapter ->
            digestParts(id.toString(), chapter.title, chapter.text)
        }
        if (sync != null && (sync.original != null || sync.missing.size != catalogue.size)) {
            val original = sync.original
            if (!partial && original != null && format != ExportFormat.Pdf &&
                original.headerDigest == header && catalogue == sync.originalIds + chapterIds
            ) {
                val source = snapshot(original)
                if (source != null) {
                    try {
                        val record = newRecord(
                            scope,
                            header,
                            original.chapterDigests.split(",") + chapters,
                            catalogue,
                        )
                        val updated = withStage {
                            try {
                                render(
                                    it,
                                    format,
                                    content,
                                    MergedNovelPrefix(source, sync.originalIds.size, includesPrefix = false),
                                    partial,
                                    onImage,
                                )
                            } catch (e: MergedNovelAppendUnavailable) {
                                Timber.w(e, "Cannot append to the previous merged novel export")
                                return@withStage null
                            }
                            publishStage(
                                it, destination, storage, format, record,
                                original.takeIf { policy != OverwritePolicy.Rename },
                                checkSession, beforePublish, requireReplacement = true,
                            )
                        }
                        if (updated != null) return updated
                    } finally {
                        source.delete()
                    }
                }
            }

            val range = chapterRange(sync.missing.take(chapterIds.size))
            val extension = ".${format.extension}"
            val stem = destination.filename.removeSuffix(extension)
            val label = context.getString(R.string.merge_novel_supplement_filename)
            val supplement = RelativePath(destination.directory + "$label $range - $stem$extension")
            val record = newRecord(
                digestParts(scope, "supplement", chapterIds.joinToString(",")),
                header,
                chapters,
                chapterIds,
                supplementFor = scope,
            ).takeUnless { partial }
            return withStage {
                render(it, format, content, null, partial, onImage)
                checkNotNull(publishStage(it, supplement, storage, format, record, null, checkSession, beforePublish))
                    .copy(supplementRange = range)
            }
        }

        val previous = if (partial) {
            null
        } else {
            previousExport(scope, cleanDestination, storage)
                ?: legacyScope.takeIf { it != scope }?.let { previousExport(it, cleanDestination, storage) }
        }
        val source = previous?.let(::snapshot)
        try {
            val plan = planMergedSeriesUpdate(
                policy,
                previous?.takeIf { source != null }?.chapterDigests?.split(","),
                chapters,
                previous?.headerDigest == header,
            )
            if (!forceExport && plan.reuseWholeFile && format != ExportFormat.Epub && previous != null) {
                checkSession()
                return result(Uri.parse(previous.uri), destination.filename, reused = true)
            }

            return withStage { stage ->
                val prefix = source?.takeIf { !forceExport && plan.prefixCount > 0 && format != ExportFormat.Pdf }
                    ?.let { MergedNovelPrefix(it, plan.prefixCount) }
                if (!forceExport && source != null && plan.prefixCount == chapters.size && format != ExportFormat.Epub) {
                    source.copyTo(stage, overwrite = true)
                } else {
                    render(stage, format, content, prefix, partial, onImage)
                }
                if (!forceExport && plan.reuseWholeFile && previous != null &&
                    stage.inputStream().use { it.sha256() } == previous.fileDigest
                ) {
                    checkSession()
                    return@withStage result(Uri.parse(previous.uri), destination.filename, reused = true)
                }

                checkNotNull(
                    publishStage(
                        stage,
                        destination,
                        storage,
                        format,
                        newRecord(scope, header, chapters, chapterIds).takeUnless { partial },
                        previous?.takeIf { plan.retirePrevious },
                        checkSession,
                        beforePublish,
                    )
                )
            }
        } finally {
            source?.delete()
        }
    }

    private fun exportScope(
        accountId: Long,
        seriesId: Long,
        format: ExportFormat,
        storage: StorageChoice,
        directory: String,
    ): String = digestParts(accountId.toString(), seriesId.toString(), format.extension, storage.toString(), directory)

    // Date and chapter count placeholders can change the rendered folder between runs.
    private fun directoryTemplate(location: ResolvedBucket): String =
        location.template.replace('\\', '/').substringBeforeLast('/', "")

    private fun newRecord(
        scope: String,
        header: String,
        digests: List<String>,
        ids: List<Long>,
        supplementFor: String? = null,
    ) = MergedSeriesExportRecord(
        scope = scope,
        pending = false,
        uri = "",
        headerDigest = header,
        chapterDigests = digests.joinToString(","),
        fileDigest = "",
        chapterIds = ids.joinToString(","),
        supplementFor = supplementFor,
    )

    private suspend fun render(
        stage: File,
        format: ExportFormat,
        content: MergedNovelContent,
        prefix: MergedNovelPrefix?,
        partial: Boolean,
        onImage: suspend (String, Int) -> Unit,
    ) {
        MergedNovelWriters.forFormat(format).render(
            context,
            content,
            prefix,
            requireImages = !partial,
            retryPolicy = EpubImageRetryPolicy.Batch(),
            onImageBundled = onImage,
        ) { write -> stage.outputStream().buffered().use(write) }
    }

    private inline fun <T> withStage(block: (File) -> T): T {
        val stage = File.createTempFile("series-export-", ".part", context.cacheDir)
        try {
            return block(stage)
        } finally {
            stage.delete()
        }
    }

    private suspend fun publishStage(
        stage: File,
        destination: RelativePath,
        storage: StorageChoice,
        format: ExportFormat,
        record: MergedSeriesExportRecord?,
        previous: MergedSeriesExportRecord?,
        checkSession: () -> Unit,
        beforePublish: (() -> Unit)?,
        requireReplacement: Boolean = false,
    ): MergedSeriesExportResult? = publicationLock.withLock {
        check(stage.length() > 0L) { context.getString(R.string.merge_novel_empty_output) }
        val fileDigest = stage.inputStream().use { it.sha256() }
        checkSession()
        val newUri = publish(stage, destination, storage, format, checkSession, beforePublish) { uri ->
            record?.let {
                dao.put(
                    it.copy(
                        uri = uri.toString(),
                        fileDigest = fileDigest,
                        pending = true,
                        replacesUri = previous?.uri?.takeIf { requireReplacement },
                    )
                )
            }
        }
        check(matches(newUri, fileDigest)) { context.getString(R.string.merge_novel_publish_failed) }

        val cleanDestination = FsSanitizer.clean(destination)
        val oldUri = previous?.let { Uri.parse(it.uri) }?.takeUnless { it == newUri }
        val restoreName = oldUri != null && displayName(oldUri) == cleanDestination.filename &&
            displayName(newUri) != cleanDestination.filename
        val retained = previous != null && oldUri != null &&
            (!matches(oldUri, previous.fileDigest) || !retire(oldUri))
        if (requireReplacement && retained) {
            record?.let { dao.clearPending(it.scope) }
            retire(newUri)
            return@withLock null
        }

        // A retry can recover the sibling by checksum even if its provider changes its URI on rename.
        val finalUri = if (restoreName && !retained) {
            restorePublishedName(newUri, cleanDestination, storage) ?: newUri
        } else {
            newUri
        }
        record?.let { dao.publish(it.copy(uri = finalUri.toString(), fileDigest = fileDigest)) }
        result(finalUri, destination.filename, retainedPrevious = retained)
    }

    private suspend fun previousExport(
        scope: String,
        destination: RelativePath,
        storage: StorageChoice,
    ): MergedSeriesExportRecord? {
        val committed = dao.find(scope, pending = false)
        val pending = dao.find(scope, pending = true)
        if (pending != null) {
            val stagedUri = Uri.parse(pending.uri)
            val publishedUri = if (matches(stagedUri, pending.fileDigest)) {
                stagedUri
            } else {
                // A provider can return a new URI when the verified sibling takes the original name.
                probe { downloads.findPublishedRaw(destination, storage) }
                    ?.takeIf { matches(it, pending.fileDigest) }
            }
            if (publishedUri != null) {
                val recoveredUri = if (pending.replacesUri != null) {
                    recoverReplacement(pending, committed, publishedUri, destination, storage)
                } else {
                    publishedUri
                }
                if (recoveredUri != null) {
                    val recovered = pending.copy(uri = recoveredUri.toString(), pending = false, replacesUri = null)
                    dao.publish(recovered)
                    return recovered
                }
            }
            dao.clearPending(scope)
        }
        return committed
    }

    private fun recoverReplacement(
        pending: MergedSeriesExportRecord,
        committed: MergedSeriesExportRecord?,
        published: Uri,
        destination: RelativePath,
        storage: StorageChoice,
    ): Uri? {
        val oldUri = Uri.parse(checkNotNull(pending.replacesUri))
        if (oldUri == published || matches(oldUri, pending.fileDigest)) return oldUri
        val originalIntact = committed != null && committed.uri == pending.replacesUri &&
            matches(oldUri, committed.fileDigest)
        val originalName = displayName(oldUri)
        if (originalIntact) {
            if (!retire(oldUri)) {
                retire(published)
                return null
            }
        } else if (!isGone(oldUri)) {
            retire(published)
            return null
        }
        val shouldRestoreName = originalName == destination.filename ||
            (originalName == null && isCollisionSibling(displayName(published), destination.filename))
        if (shouldRestoreName) {
            return restorePublishedName(published, destination, storage) ?: published
        }
        return published
    }

    private fun isGone(uri: Uri): Boolean = try {
        if (uri.scheme == "file") {
            !uri.toFile().exists()
        } else {
            val cursor = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null) {
                cursor.use { !it.moveToFirst() }
            } else {
                // DocumentsProvider.query catches FileNotFoundException and returns null for deleted documents.
                resolver.openFileDescriptor(uri, "r")?.use { false } ?: false
            }
        }
    } catch (_: FileNotFoundException) {
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Cannot access a merged novel export")
        false
    }

    private fun snapshot(record: MergedSeriesExportRecord): File? {
        val snapshot = File.createTempFile("series-original-", ".part", context.cacheDir)
        val copied = probe {
            openPublishedFile(Uri.parse(record.uri))?.use { input ->
                snapshot.outputStream().use { input.sha256(it) }
            } == record.fileDigest
        } == true
        if (copied) return snapshot
        snapshot.delete()
        return null
    }

    private suspend fun publish(
        source: File,
        destination: RelativePath,
        storage: StorageChoice,
        format: ExportFormat,
        checkSession: () -> Unit,
        beforePublish: (() -> Unit)?,
        remember: suspend (Uri) -> Unit,
    ): Uri {
        val handle = checkNotNull(
            downloads.openRaw(
                Bucket.NovelSeries,
                destination,
                format.mimeType,
                OverwritePolicy.Rename,
                storage,
            )
        )
        commitMergedSeriesFile(
            source,
            handle.stream,
            beforeCopy = {
                remember(handle.uri)
                checkSession()
            },
            finish = {
                beforePublish?.invoke()
                handle.onFinish()
            },
            abort = handle.onAbort,
        )
        return handle.uri
    }

    private fun matches(uri: Uri, digest: String): Boolean = probe {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == MediaStore.AUTHORITY) {
            val published = resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)
                ?.use { it.moveToFirst() && it.getInt(0) == 0 } == true
            if (!published) return@probe false
        }
        openPublishedFile(uri)?.use { it.sha256() } == digest
    } == true

    private fun openPublishedFile(uri: Uri): InputStream? =
        if (uri.scheme == "file") uri.toFile().inputStream() else resolver.openInputStream(uri)

    private fun retire(uri: Uri): Boolean = probe {
        when {
            uri.scheme == "file" -> uri.toFile().delete()
            DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.deleteDocument(resolver, uri)
            else -> resolver.delete(uri, null, null) > 0
        }
    } == true

    private fun restorePublishedName(uri: Uri, destination: RelativePath, storage: StorageChoice): Uri? = probe {
        if (downloads.findPublishedRaw(destination, storage) != null) return@probe null
        val name = destination.filename
        when {
            uri.scheme == "file" -> {
                val source = uri.toFile()
                val parent = source.parentFile ?: return@probe null
                val target = File(parent, name)
                if (!target.exists() && source.renameTo(target)) Uri.parse(target.toURI().toASCIIString()) else null
            }
            uri.authority == MediaStore.AUTHORITY -> {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
                uri.takeIf { resolver.update(it, values, null, null) > 0 }
            }
            DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.renameDocument(resolver, uri, name)
            else -> null
        }
    }

    private fun displayName(uri: Uri): String? = if (uri.scheme == "file") {
        uri.lastPathSegment
    } else {
        probe {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }
    }

    private fun result(
        uri: Uri,
        requestedName: String,
        reused: Boolean = false,
        retainedPrevious: Boolean = false,
    ): MergedSeriesExportResult =
        MergedSeriesExportResult(uri, displayName(uri) ?: requestedName, reused, retainedPrevious)

    private inline fun <T> probe(read: () -> T): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Cannot access a merged novel export")
        null
    }
}

internal suspend fun commitMergedSeriesFile(
    source: File,
    target: OutputStream,
    beforeCopy: suspend () -> Unit,
    finish: () -> Unit,
    abort: () -> Unit,
) {
    try {
        target.use { output ->
            beforeCopy()
            source.inputStream().use { it.copyTo(output) }
        }
        finish()
    } catch (failure: Throwable) {
        try {
            abort()
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

private fun isCollisionSibling(publishedName: String?, targetName: String): Boolean {
    if (publishedName == null || publishedName == targetName) return false
    val dot = targetName.lastIndexOf('.')
    val hasExt = dot in 1 until targetName.length
    val stem = if (hasExt) targetName.substring(0, dot) else targetName
    val ext = if (hasExt) targetName.substring(dot) else ""
    if (!publishedName.startsWith("$stem (") || !publishedName.endsWith(")$ext")) return false
    val counter = publishedName.substring(stem.length + 2, publishedName.length - ext.length - 1)
    return counter.isNotEmpty() && counter.all(Char::isDigit)
}

private fun MergedSeriesExportRecord.orderedIds(): List<Long>? {
    val ids = chapterIds?.split(",")?.map { value ->
        value.toLongOrNull()?.takeIf { it > 0L } ?: return null
    } ?: return null
    return ids.takeIf { it.size == chapterDigests.split(",").size && it.toSet().size == it.size }
}

private fun chapterRange(indices: List<Int>): String {
    val ranges = mutableListOf<IntRange>()
    for (index in indices) {
        val position = index + 1
        val last = ranges.lastOrNull()
        if (last != null && position == last.last + 1) {
            ranges[ranges.lastIndex] = last.first..position
        } else {
            ranges.add(position..position)
        }
    }
    return ranges.joinToString(", ") {
        if (it.first == it.last) it.first.toString() else "${it.first}–${it.last}"
    }
}

private fun digestParts(vararg parts: String?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part?.toByteArray(Charsets.UTF_8)
        digest.update(((bytes?.size ?: -1).toString() + ":").toByteArray(Charsets.US_ASCII))
        if (bytes != null) digest.update(bytes)
    }
    return digest.hex()
}

private fun InputStream.sha256(copy: OutputStream? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
        copy?.write(buffer, 0, count)
    }
    return digest.hex()
}

private fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
