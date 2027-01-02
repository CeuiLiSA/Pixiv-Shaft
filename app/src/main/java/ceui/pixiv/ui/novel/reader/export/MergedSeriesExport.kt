package ceui.pixiv.ui.novel.reader.export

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
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

internal data class MergedSeriesExportResult(
    val uri: Uri,
    val filename: String,
    val reused: Boolean,
    val retainedPrevious: Boolean,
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
        onImage: suspend (String, Int) -> Unit,
    ): MergedSeriesExportResult {
        val location = resolveLocation()
        val storage = location.storage
        val scope = digestParts(
            accountId.toString(),
            seriesId.toString(),
            format.extension,
            storage.toString(),
            FsSanitizer.clean(destination).directory.joinToString("/"),
        )
        // Reusing file fragments requires matching the renderer's structural version.
        val header = digestParts("1", content.displayTitle, content.author, content.sourceUrl, content.caption)
        val chapters = chapterIds.zip(content.chapters) { id, chapter ->
            digestParts(id.toString(), chapter.title, chapter.text)
        }
        val previous = if (partial) null else previousExport(scope)
        val source = previous?.let { snapshot(it) }

        try {
            val plan = planMergedSeriesUpdate(
                location.overwrite,
                previous?.takeIf { source != null }?.chapterDigests?.split(","),
                chapters,
                previous?.headerDigest == header,
            )
            if (!forceExport && plan.reuseWholeFile && format != ExportFormat.Epub && previous != null) {
                checkSession()
                return result(Uri.parse(previous.uri), destination.filename, reused = true)
            }

            val stage = File.createTempFile("series-export-", ".part", context.cacheDir)
            try {
                val prefix = source?.takeIf { plan.prefixCount > 0 && format != ExportFormat.Pdf }
                    ?.let { MergedNovelPrefix(it, plan.prefixCount) }
                if (source != null && plan.prefixCount == chapters.size && format != ExportFormat.Epub) {
                    source.copyTo(stage, overwrite = true)
                } else {
                    MergedNovelWriters.forFormat(format).render(
                        context,
                        content,
                        prefix,
                        requireImages = !partial,
                        retryPolicy = EpubImageRetryPolicy.Batch(),
                        onImageBundled = onImage,
                    ) { write -> stage.outputStream().buffered().use(write) }
                }
                check(stage.length() > 0L) { context.getString(R.string.merge_novel_empty_output) }
                val fileDigest = stage.inputStream().use { it.sha256() }
                if (!forceExport && plan.reuseWholeFile && previous != null && previous.fileDigest == fileDigest) {
                    checkSession()
                    return result(Uri.parse(previous.uri), destination.filename, reused = true)
                }

                return publicationLock.withLock {
                    checkSession()
                    val newUri = publish(stage, destination, storage, format, checkSession) { uri ->
                        if (!partial) {
                            dao.put(
                                MergedSeriesExportRecord(
                                    scope,
                                    true,
                                    uri.toString(),
                                    header,
                                    chapters.joinToString(","),
                                    fileDigest,
                                )
                            )
                        }
                    }
                    check(matches(newUri, fileDigest)) { context.getString(R.string.merge_novel_publish_failed) }
                    if (!partial) {
                        dao.publish(
                            MergedSeriesExportRecord(
                                scope,
                                false,
                                newUri.toString(),
                                header,
                                chapters.joinToString(","),
                                fileDigest,
                            )
                        )
                    }

                    // Publish first. MediaStore in-place replace truncates immediately, and
                    // the SAF replace implementation can delete the original before writing.
                    val retained = if (plan.retirePrevious && previous != null && previous.uri != newUri.toString()) {
                        val oldUri = Uri.parse(previous.uri)
                        !matches(oldUri, previous.fileDigest) || !retire(oldUri)
                    } else {
                        false
                    }
                    result(newUri, destination.filename, retainedPrevious = retained)
                }
            } finally {
                stage.delete()
            }
        } finally {
            source?.delete()
        }
    }

    private suspend fun previousExport(scope: String): MergedSeriesExportRecord? {
        val pending = dao.find(scope, pending = true)
        if (pending != null) {
            if (matches(Uri.parse(pending.uri), pending.fileDigest)) {
                dao.publish(pending)
                return pending.copy(pending = false)
            }
            dao.clearPending(scope)
        }
        return dao.find(scope, pending = false)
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
        commitMergedSeriesFile(source, handle.stream, {
            remember(handle.uri)
            checkSession()
        }, handle.onFinish, handle.onAbort)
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

    private fun result(
        uri: Uri,
        requestedName: String,
        reused: Boolean = false,
        retainedPrevious: Boolean = false,
    ): MergedSeriesExportResult {
        val filename = if (uri.scheme == "file") {
            uri.lastPathSegment
        } else {
            probe {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }
        }
        return MergedSeriesExportResult(uri, filename ?: requestedName, reused, retainedPrevious)
    }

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
