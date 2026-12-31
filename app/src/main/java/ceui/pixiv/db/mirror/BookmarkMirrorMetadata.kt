package ceui.pixiv.db.mirror

import androidx.annotation.WorkerThread
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/** Publishes immutable work versions before the Room rows that own them. */
@Singleton
@WorkerThread
class BookmarkMirrorMetadata @Inject constructor(
    private val db: AppDatabase,
    private val store: WorkMetadataStore,
    private val downloads: DownloadMetadata,
) {
    private val dao get() = db.bookmarkMirrorDao()
    private val publication = ReentrantLock(true)

    internal fun writePage(
        rows: List<BookmarkMirrorEntity>,
        tags: List<BookmarkMirrorTagEntity>,
        replacing: List<String> = emptyList(),
        fetched: Boolean = false,
    ) {
        if (rows.isEmpty()) return
        val first = rows.first()
        if (kind(first.contentType) == null) {
            db.runInTransaction {
                if (replacing.isNotEmpty()) dao.deleteTargetAndTags(
                    first.ownerUid, first.contentType, first.targetId, replacing,
                )
                dao.writePage(rows, tags)
            }
            return
        }
        val drafts = rows.mapNotNull(::draft)
        val published = publication.withLock {
            val previous = if (replacing.isEmpty()) {
                pinsFor(first.shelfKey, rows.map { it.targetId })
            } else {
                replacing.flatMap { pinsFor(it, listOf(first.targetId)) }
            }
            val staged = stage(drafts, fetched)
            val byId = staged.associateBy { it.second.targetId }
            db.runInTransaction {
                if (replacing.isNotEmpty()) dao.deleteTargetAndTags(
                    first.ownerUid, first.contentType, first.targetId, replacing,
                )
                dao.writePage(rows.map { byId[it.targetId]?.second ?: it }, tags)
            }
            releaseAfterCommit(previous)
            staged
        }
        offerDownloadSharing(published)
    }

    internal fun deleteTarget(ownerUid: Long, contentType: Int, id: Long, shelves: List<String>): Int =
        publication.withLock {
            val old = if (kind(contentType) != null) shelves.flatMap { pinsFor(it, listOf(id)) } else emptyList()
            dao.deleteTargetAndTags(ownerUid, contentType, id, shelves).also { releaseAfterCommit(old) }
        }

    internal fun clearShelf(shelf: BookmarkShelf) = publication.withLock {
        dao.clearShelf(shelf.key)
        clearPins(listOf(shelf))
    }

    internal fun purgeOwner(ownerUid: Long) = publication.withLock {
        dao.purgeOwner(ownerUid)
        clearPins(BookmarkShelf.allOf(ownerUid))
    }

    private fun clearPins(shelves: List<BookmarkShelf>) = finishPublication {
        for (shelf in shelves) {
            if (kind(shelf.contentType.code) == null) continue
            for (eligible in listOf(true, false)) store.removeConsumer(consumer(shelf.key, eligible))
        }
    }

    internal fun reconcilePins(checkActive: () -> Unit) {
        store.forEachPinBatch(PREFIX, checkActive) { pins ->
            publication.withLock { releaseUnused(pins) }
        }
    }

    private fun pinsFor(shelf: String, ids: List<Long>): List<WorkMetadataStore.Pin> {
        val workKind = BookmarkShelf.parse(shelf)?.contentType?.code?.let(::kind) ?: return emptyList()
        return dao.metadataRefs(shelf, ids).flatMap { row ->
            val ref = WorkMetadataStore.Reference(WorkMetadataKey(workKind, row.targetId), row.metadataRevision)
            listOf(WorkMetadataStore.Pin(ref, consumer(shelf, true)), WorkMetadataStore.Pin(ref, consumer(shelf, false)))
        }
    }

    private fun releaseAfterCommit(pins: List<WorkMetadataStore.Pin>) = finishPublication { releaseUnused(pins) }

    private fun releaseUnused(pins: List<WorkMetadataStore.Pin>) {
        val released = pins.groupBy { it.consumer.substringAfter(PREFIX).substringAfter(':') }
            .flatMap { (shelf, group) ->
                val held = dao.metadataRefs(shelf, group.map { it.reference.key.id }.distinct())
                    .associate { it.targetId to it.metadataRevision }
                group.filter { held[it.reference.key.id] != it.reference.revision }
            }
        store.release(released)
    }

    /** Returns the rowid cursor; compare-and-update leaves refreshed or removed rows alone. */
    internal fun adoptPage(after: Long, checkActive: () -> Unit): Long? {
        val page = dao.inlineMetadataPage(after, PAGE_SIZE)
        val drafts = page.mapNotNull {
            checkActive()
            draft(it.row)
        }
        val adopted = publication.withLock {
            val stored = stage(drafts, fetched = false, allowInlineFallback = false)
            db.runInTransaction<List<Pair<Draft, BookmarkMirrorEntity>>> {
                stored.filter { (draft, row) ->
                    dao.detachMetadata(row.shelfKey, row.targetId, draft.row.payloadJson,
                        row.payloadJson, requireNotNull(row.metadataRevision), row.previewUrl.orEmpty()) != 0
                }
            }.also { committed ->
                val held = committed.mapTo(hashSetOf()) { (_, row) -> row.shelfKey to row.targetId }
                val orphaned = stored.filterNot { (_, row) -> row.shelfKey to row.targetId in held }
                releaseAfterCommit(orphaned.map { (draft, row) ->
                    WorkMetadataStore.Pin(requireNotNull(reference(row)), consumer(row.shelfKey, draft.shareable))
                })
            }
        }
        offerDownloadSharing(adopted, synchronous = true)
        return page.lastOrNull()?.rowId
    }

    internal fun materialize(rows: List<BookmarkMirrorEntity>): List<BookmarkMirrorEntity> {
        val refs = rows.mapNotNullTo(linkedSetOf(), ::reference)
        if (refs.isEmpty()) return rows
        val values = finishPublication(emptyMap()) { store.readAll(refs) }
        return rows.map { row ->
            val raw = reference(row)?.let(values::get) ?: return@map row
            finishPublication(row) {
                val content = JsonParser.parseString(raw).asJsonObject
                val summary = JsonParser.parseString(row.payloadJson).asJsonObject
                for (field in rowFields) restoreField(content, summary, field)
                val author = content["user"] as? JsonObject
                val authorSummary = summary["user"] as? JsonObject
                if (author != null) {
                    for (field in viewerFields) restoreField(author, authorSummary, field)
                }
                row.copy(payloadJson = content.toString())
            }
        }
    }

    private fun offerDownloadSharing(
        rows: List<Pair<Draft, BookmarkMirrorEntity>>,
        synchronous: Boolean = false,
    ) = finishPublication {
        val shareable = rows.filter { (draft, _) -> draft.shareable }
        if (shareable.isEmpty()) return@finishPublication
        val present = db.downloadDao().downloadWorkIdsAmong(shareable.map { it.second.targetId }.distinct()).toHashSet()
        var updated = false
        try {
            for ((_, row) in shareable) {
                if (row.targetId !in present) continue
                val input = DownloadMetadata.HistorySnapshot(requireNotNull(reference(row)), row.syncedAt)
                if (synchronous) {
                    if (downloads.shareSnapshot(input) > 0) updated = true
                } else {
                    downloads.offerSharing(input)
                }
            }
        } finally {
            if (updated) ManagerReactive.pokeDoneTable()
        }
    }

    private fun stage(
        drafts: List<Draft>,
        fetched: Boolean,
        allowInlineFallback: Boolean = true,
    ): List<Pair<Draft, BookmarkMirrorEntity>> {
        if (drafts.isEmpty()) return emptyList()
        val persist = {
            val keys = drafts.filter { it.shareable }.mapTo(linkedSetOf()) { it.key }
            val candidates = store.sharedSnapshotsFor(keys)
            val bodies = store.readAll(candidates.values.flatten().toSet())
            val inputs = drafts.map { draft ->
                val matching = candidates[draft.key].orEmpty().firstOrNull { ref ->
                    val candidate = bodies[ref]?.let(::parse) ?: return@firstOrNull false
                    isShareable(candidate) && covers(candidate, draft.body)
                }
                val time = draft.row.syncedAt
                val engagement = if (draft.shareable) {
                    EngagementObservation.from(draft.body, time, if (fetched) time else 0)
                } else null
                WorkMetadataStore.SnapshotInput(draft.key, draft.raw, consumer(draft.row.shelfKey, draft.shareable),
                    time, engagement, matching)
            }
            store.putSnapshots(inputs).zip(drafts) { snapshot, draft ->
                draft to draft.row.copy(payloadJson = draft.summary, metadataRevision = snapshot.revision,
                    previewUrl = draft.preview)
            }
        }
        return if (allowInlineFallback) finishPublication(emptyList(), persist) else persist()
    }

    private data class Draft(
        val row: BookmarkMirrorEntity,
        val key: WorkMetadataKey,
        val body: JsonObject,
        val raw: String,
        val summary: String,
        val preview: String,
        val shareable: Boolean,
    )

    private fun draft(row: BookmarkMirrorEntity): Draft? {
        val kind = kind(row.contentType) ?: return null
        if (row.metadataRevision != null || row.targetId <= 0) return null
        val body = parse(row.payloadJson) ?: return null
        if (body["id"]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull() != row.targetId) return null
        val author = body["user"] as? JsonObject
        val summary = JsonObject()
        for (field in summaryFields) body[field]?.let { summary.add(field, it) }
        if (author != null) {
            val authorSummary = JsonObject()
            for (field in authorFields) author[field]?.let { authorSummary.add(field, it) }
            summary.add("user", authorSummary)
        }
        for (field in viewerFields) {
            body.remove(field)
            author?.remove(field)
        }
        val raw = body.toString()
        if (!store.canStoreSnapshot(raw)) return null
        val urls = body["image_urls"] as? JsonObject
        val preview = row.previewUrl ?: (urls?.get("medium") ?: urls?.get("square_medium"))
            ?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        return Draft(row, WorkMetadataKey(kind, row.targetId), body, raw, summary.toString(), preview,
            row.isVisible && isShareable(body))
    }

    private inline fun finishPublication(work: () -> Unit) = finishPublication(Unit, work)

    private inline fun <T> finishPublication(fallback: T, work: () -> T): T = try {
        work()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.w(error, "Could not complete bookmark mirror metadata operation")
        fallback
    } catch (error: LinkageError) {
        Timber.w(error, "Bookmark mirror metadata codec unavailable")
        fallback
    }

    private companion object {
        const val PREFIX = "bookmark_mirror:"
        const val PAGE_SIZE = 32
        val viewerFields = setOf("is_bookmarked", "is_followed", "is_muted")
        val rowFields = viewerFields + setOf("visible", "total_view", "total_bookmarks")
        val summaryFields = rowFields + setOf("id", "title", "type", "image_urls", "page_count",
            "width", "height", "create_date", "x_restrict", "restrict", "sanity_level", "restriction_attributes",
            "illust_ai_type", "novel_ai_type", "text_length")
        val authorFields = viewerFields + setOf("id", "user_id", "name", "profile_image_urls")

        fun kind(contentType: Int): WorkMetadataKey.Kind? = when (MirrorContentType.of(contentType)) {
            MirrorContentType.ILLUST -> WorkMetadataKey.Kind.ILLUST
            MirrorContentType.NOVEL -> WorkMetadataKey.Kind.NOVEL
            else -> null
        }

        fun reference(row: BookmarkMirrorEntity): WorkMetadataStore.Reference? {
            val revision = row.metadataRevision ?: return null
            val kind = kind(row.contentType) ?: return null
            return WorkMetadataStore.Reference(WorkMetadataKey(kind, row.targetId), revision)
        }

        fun consumer(shelf: String, shareable: Boolean): String =
            if (shareable) "${PREFIX}shared:$shelf" else "${PREFIX}shelf:$shelf"

        fun parse(raw: String): JsonObject? = runCatching {
            JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()

        fun isShareable(body: JsonObject): Boolean =
            body["visible"]?.takeIf { it.isJsonPrimitive }?.asBoolean == true &&
                (body["restrict"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull() ?: 0) == 0 &&
                body["restriction_attributes"]?.let { it.isJsonArray && it.asJsonArray.size() == 0 } != false

        fun covers(candidate: JsonObject, source: JsonObject): Boolean = source.entrySet().all { (name, value) ->
            name in rowFields || contains(candidate[name], value)
        }

        fun contains(candidate: JsonElement?, source: JsonElement): Boolean = when {
            source.isJsonNull -> true
            candidate is JsonObject && source is JsonObject -> covers(candidate, source)
            else -> candidate == source
        }

        fun restoreField(target: JsonObject, summary: JsonObject?, field: String) {
            val value = summary?.get(field)
            if (value == null) target.remove(field) else target.add(field, value)
        }
    }
}
