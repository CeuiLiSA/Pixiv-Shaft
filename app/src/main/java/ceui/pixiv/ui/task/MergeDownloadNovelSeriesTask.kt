package ceui.pixiv.ui.task

import android.content.Context
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.fragments.WebNovelParser
import ceui.lisa.http.fromJson
import ceui.loxia.Novel
import ceui.pixiv.api.API
import ceui.pixiv.api.model.NovelSeriesDetail
import ceui.pixiv.api.model.NovelSeriesResp
import ceui.pixiv.api.model.WebNovel
import ceui.pixiv.download.config.DownloadItems
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.bulk.FetchEvent
import ceui.pixiv.ui.novel.reader.export.ExportFormat
import ceui.pixiv.ui.novel.reader.export.MergedChapter
import ceui.pixiv.ui.novel.reader.export.MergedNovelContent
import ceui.pixiv.ui.novel.reader.export.MergedSeriesExport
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
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class MergeDownloadNovelSeriesTask @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: Provider<API>,
    private val sessionManager: SessionManager,
    private val settingsProvider: SettingsProvider,
    private val exports: MergedSeriesExport,
) {
    private val activeSeries = ConcurrentHashMap.newKeySet<Pair<Long, Long>>()

    fun bulkMergeNovelSeries(
        seriesDetail: NovelSeriesDetail,
        format: ExportFormat,
        stopSignal: AtomicBoolean,
        allowAutoEpub: Boolean = false,
        forceExport: Boolean = false,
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
                merge(account, seriesDetail, format, stopSignal, allowAutoEpub, forceExport, confirmFormat) {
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

        val (freshDetail, novels) = fetchCatalogue(seriesDetail, stopSignal, checkSession)
        val chapters = mutableListOf<MergedChapter>()
        val chapterIds = mutableListOf<Long>()
        for ((index, novel) in novels.withIndex()) {
            if (stopSignal.get()) break
            checkSession()
            val position = index + 1
            emit(FetchEvent.Networking(position, "/v1/novel/text?id=${novel.id}"))
            val started = System.currentTimeMillis()
            val webNovel = try {
                WebNovelParser.parsePixivObject(api.get().getNovelText(novel.id))?.novel
                    ?.takeIf { it.text != null }
                    ?: error(context.getString(R.string.merge_novel_chapter_unavailable, position))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(context.getString(R.string.merge_novel_chapter_unavailable, position), e)
            }
            checkSession()
            chapters += MergedChapter.numbered(
                position = position,
                rawTitle = novel.title.orEmpty(),
                text = DownloadNovelTask.replaceBrWithNewLine(webNovel.text),
                webNovel = webNovel,
            )
            chapterIds += novel.id
            emit(FetchEvent.ChapterMerged(position, novels.size, novel.title.orEmpty(), System.currentTimeMillis() - started))
            if (position < novels.size && !stopSignal.get()) {
                emit(FetchEvent.RateLimit(CHAPTER_DELAY_MS))
                delay(CHAPTER_DELAY_MS)
            }
        }

        if (chapters.isEmpty()) {
            emit(FetchEvent.Errored(context.getString(R.string.merge_download_failed_empty), 0))
            return
        }

        var effectiveFormat = format
        if (allowAutoEpub && format == ExportFormat.Txt &&
            settingsProvider.current()?.isDefaultNovelExportEpubOnImages == true &&
            chapters.any { it.webNovel?.let(::hasIllustrations) == true }
        ) {
            effectiveFormat = confirmFormat?.invoke(format) ?: run {
                emit(FetchEvent.Errored(context.getString(R.string.merge_novel_no_output), chapters.size))
                return
            }
        }

        val partial = chapters.size < novels.size
        val destination = DownloadItems.novelSeriesMergeDestination(
            seriesDetail = freshDetail,
            chapterCount = chapters.size,
            ext = effectiveFormat.extension,
            r18 = novels.any { (it.x_restrict ?: 0) > 0 },
        )
        val content = MergedNovelContent(
            displayTitle = freshDetail.title.orEmpty(),
            author = freshDetail.user?.name,
            sourceUrl = "https://www.pixiv.net/novel/series/$seriesId",
            caption = freshDetail.caption,
            chapters = chapters,
            documentId = "novel_series_$seriesId",
        )
        emit(FetchEvent.WritingFile(destination.filename))
        val output = exports.export(
            account, seriesId, effectiveFormat, destination, content, chapterIds,
            partial, forceExport, checkSession,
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
            ),
        ))
    }

    private suspend fun FlowCollector<FetchEvent>.fetchCatalogue(
        detail: NovelSeriesDetail,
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
            val response = if (url == null) {
                api.get().getNovelSeries(detail.id)
            } else {
                api.get().generalGet(url).fromJson(Shaft.sGson, NovelSeriesResp::class.java)
                    ?: error(context.getString(R.string.merge_novel_directory_incomplete))
            }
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
