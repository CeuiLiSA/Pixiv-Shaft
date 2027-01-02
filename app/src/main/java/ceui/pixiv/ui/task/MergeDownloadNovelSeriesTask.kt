package ceui.pixiv.ui.task

import android.content.Context
import ceui.lisa.R
import ceui.loxia.Novel
import ceui.pixiv.api.model.NovelSeriesDetail
import ceui.pixiv.api.model.WebNovel
import ceui.pixiv.download.config.DownloadItems
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.bulk.FetchEvent
import ceui.pixiv.ui.novel.NovelSeriesContentSource
import ceui.pixiv.ui.novel.reader.export.ExportFormat
import ceui.pixiv.ui.novel.reader.export.MergedChapter
import ceui.pixiv.ui.novel.reader.export.MergedNovelContent
import ceui.pixiv.ui.novel.reader.export.MergedSeriesExport
import ceui.pixiv.ui.novel.reader.export.MergedSeriesExportTarget
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MergeDownloadNovelSeriesTask @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionManager: SessionManager,
    private val settingsProvider: SettingsProvider,
    private val exports: MergedSeriesExport,
) {
    private val activeSeries = ConcurrentHashMap.newKeySet<Pair<Long, Long>>()

    fun bulkMergeNovelSeries(
        seriesDetail: NovelSeriesDetail,
        format: ExportFormat,
        stopSignal: AtomicBoolean,
        source: NovelSeriesContentSource,
        allowAutoEpub: Boolean = false,
        forceExport: Boolean = false,
        exportTarget: ((ExportFormat) -> MergedSeriesExportTarget)? = null,
        confirmFormat: (suspend (ExportFormat) -> ExportFormat?)? = null,
    ): Flow<FetchEvent> {
        val account = sessionManager.loggedInUid
        val series = seriesDetail.id
        return flow {
            val key = account to series
            if (!activeSeries.add(key)) {
                emit(FetchEvent.Errored(context.getString(R.string.merge_novel_already_running), 0))
                return@flow
            }
            try {
                merge(
                    account,
                    seriesDetail,
                    format,
                    stopSignal,
                    allowAutoEpub,
                    forceExport,
                    source,
                    exportTarget,
                    confirmFormat,
                ) {
                    check(sessionManager.loggedInUid == account) {
                        context.getString(R.string.merge_novel_account_changed)
                    }
                }
            } finally {
                activeSeries.remove(key)
            }
        }.flowOn(Dispatchers.IO)
    }

    private suspend fun FlowCollector<FetchEvent>.merge(
        account: Long,
        seriesDetail: NovelSeriesDetail,
        format: ExportFormat,
        stopSignal: AtomicBoolean,
        allowAutoEpub: Boolean,
        forceExport: Boolean,
        source: NovelSeriesContentSource,
        exportTarget: ((ExportFormat) -> MergedSeriesExportTarget)?,
        confirmFormat: (suspend (ExportFormat) -> ExportFormat?)?,
        checkSession: () -> Unit,
    ) {
        checkSession()
        val startedAt = System.currentTimeMillis()
        val seriesId = seriesDetail.id
        emit(FetchEvent.Started(
            taskName = "merge-novel-series --format=${format.extension}",
            subtitle = "/novel/series/$seriesId",
        ))

        val (freshDetail, novels) = fetchCatalogue(seriesDetail, source, stopSignal, checkSession)
        val catalogue = novels.map { it.id }
        if (catalogue.isEmpty() || stopSignal.get()) {
            emit(FetchEvent.Errored(context.getString(R.string.merge_download_failed_empty), 0))
            return
        }
        fun targetFor(selected: ExportFormat, count: Int = catalogue.size): MergedSeriesExportTarget =
            exportTarget?.invoke(selected) ?: MergedSeriesExportTarget(
                DownloadItems.novelSeriesMergeDestination(
                    seriesDetail = freshDetail,
                    chapterCount = count,
                    ext = selected.extension,
                    r18 = novels.any { (it.x_restrict ?: 0) > 0 },
                ),
                useDirectoryTemplate = true,
            )

        var effectiveFormat = format
        var target = targetFor(format)
        var sync = if (forceExport) null else exports.planSync(account, seriesId, format, target, catalogue)
        val autoEpub = allowAutoEpub && format == ExportFormat.Txt &&
            settingsProvider.current()?.isDefaultNovelExportEpubOnImages == true
        if (autoEpub && sync?.original == null && sync?.unchanged == null && !forceExport) {
            val epubTarget = targetFor(ExportFormat.Epub)
            val epub = exports.planSync(account, seriesId, ExportFormat.Epub, epubTarget, catalogue)
            if (epub.original != null) {
                sync = epub
                target = epubTarget
                effectiveFormat = ExportFormat.Epub
            }
        }
        checkSession()
        sync?.unchanged?.let {
            emit(
                FetchEvent.Done(
                    total = 0,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                    pageCount = 0,
                    export = FetchEvent.ExportedFile(
                        it.uri,
                        it.filename,
                        effectiveFormat.mimeType,
                        reused = true,
                        partial = false,
                        supplementRange = it.supplementRange,
                        noNewChapters = true,
                    ),
                )
            )
            return
        }

        val positions = sync?.missing ?: catalogue.indices.toList()
        val fetched = linkedMapOf<Int, MergedChapter>()
        for ((offset, index) in positions.withIndex()) {
            if (stopSignal.get()) break
            val novel = novels[index]
            val position = index + 1
            checkSession()
            emit(FetchEvent.Networking(position, "/v1/novel/text?id=${novel.id}"))
            val started = System.currentTimeMillis()
            val webNovel = try {
                source.chapter(novel.id)?.takeIf { it.text != null }
                    ?: error(context.getString(R.string.merge_novel_chapter_unavailable, position))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(context.getString(R.string.merge_novel_chapter_unavailable, position), e)
            }
            checkSession()
            fetched[index] = MergedChapter.numbered(
                position = position,
                rawTitle = novel.title.orEmpty(),
                text = DownloadNovelTask.replaceBrWithNewLine(webNovel.text),
                webNovel = webNovel,
            )
            emit(FetchEvent.ChapterMerged(position, novels.size, novel.title.orEmpty(), System.currentTimeMillis() - started))
            if (offset < positions.lastIndex && !stopSignal.get()) {
                emit(FetchEvent.RateLimit(CHAPTER_DELAY_MS))
                delay(CHAPTER_DELAY_MS)
            }
        }

        if (fetched.isEmpty()) {
            emit(FetchEvent.Errored(context.getString(R.string.merge_download_failed_empty), 0))
            return
        }

        if (autoEpub && effectiveFormat == ExportFormat.Txt && sync?.original == null &&
            positions.size == catalogue.size && fetched.values.any { it.webNovel?.let(::hasIllustrations) == true }
        ) {
            effectiveFormat = confirmFormat?.invoke(format) ?: run {
                emit(FetchEvent.Errored(context.getString(R.string.merge_novel_no_output), fetched.size))
                return
            }
            if (effectiveFormat != format) {
                target = targetFor(effectiveFormat)
                sync = null
            }
        }

        val partial = fetched.size < positions.size
        if (partial && (sync == null || sync.missing.size == catalogue.size)) {
            target = targetFor(effectiveFormat, fetched.size)
        }
        val chapters = fetched.values.toList()
        val chapterIds = fetched.keys.map { catalogue[it] }
        val content = MergedNovelContent(
            displayTitle = freshDetail.title.orEmpty(),
            author = freshDetail.user?.name,
            sourceUrl = source.seriesUrl(seriesId),
            caption = freshDetail.caption,
            chapters = chapters,
            documentId = "novel_series_$seriesId",
        )
        emit(FetchEvent.WritingFile(target.path.filename))
        val output = exports.export(
            accountId = account,
            seriesId = seriesId,
            format = effectiveFormat,
            destination = target.path,
            content = content,
            chapterIds = chapterIds,
            partial = partial,
            forceExport = forceExport,
            checkSession = checkSession,
            overwrite = target.overwrite,
            beforePublish = target.beforePublish,
            sync = sync,
            catalogue = catalogue,
            useDirectoryTemplate = target.useDirectoryTemplate,
        ) { key, bytes ->
            emit(FetchEvent.ImageFetched(key, bytes))
        }
        if (output.retainedPrevious) {
            emit(FetchEvent.Warning(context.getString(R.string.merge_novel_previous_retained)))
        }
        emit(FetchEvent.Done(
            total = chapters.size,
            elapsedMs = System.currentTimeMillis() - startedAt,
            pageCount = chapters.size,
            export = FetchEvent.ExportedFile(
                output.uri,
                output.filename,
                effectiveFormat.mimeType,
                output.reused,
                partial,
                supplementRange = output.supplementRange,
            ),
        ))
    }

    private suspend fun FlowCollector<FetchEvent>.fetchCatalogue(
        detail: NovelSeriesDetail,
        source: NovelSeriesContentSource,
        stopSignal: AtomicBoolean,
        checkSession: () -> Unit,
    ): Pair<NovelSeriesDetail, List<Novel>> {
        val novels = linkedMapOf<Long, Novel>()
        val cursors = hashSetOf<String>()
        var latest = detail
        var expectedCount = 0
        var next: String? = null
        var index = 0
        do {
            if (stopSignal.get()) return latest to emptyList()
            checkSession()
            index++
            emit(FetchEvent.Networking(index, "/v1/novel/series?series_id=${detail.id}"))
            val started = System.currentTimeMillis()
            val url = next
            val response = source.page(detail.id, url)
            checkSession()
            if (url == null) {
                response.novel_series_detail?.let {
                    latest = it
                    expectedCount = it.content_count
                }
            }
            val page = response.displayList
            page.forEach { novels.putIfAbsent(it.id, it) }
            emit(FetchEvent.PageReceived(index, page.size, System.currentTimeMillis() - started, novels.size))
            next = response.next_url?.takeIf { it.isNotBlank() }
            if (next != null) {
                check(page.isNotEmpty() && cursors.add(next)) {
                    context.getString(R.string.merge_novel_directory_incomplete)
                }
                delay(SERIES_PAGE_DELAY_MS)
            }
        } while (next != null)
        check(novels.keys.none { it <= 0L } && (expectedCount <= 0 || novels.size >= expectedCount)) {
            context.getString(R.string.merge_novel_directory_incomplete)
        }
        return latest to novels.values.toList()
    }

    private companion object {
        const val CHAPTER_DELAY_MS = 1500L
        const val SERIES_PAGE_DELAY_MS = 1000L
    }
}

private fun hasIllustrations(webNovel: WebNovel): Boolean =
    !webNovel.illusts.isNullOrEmpty() || !webNovel.images.isNullOrEmpty()
