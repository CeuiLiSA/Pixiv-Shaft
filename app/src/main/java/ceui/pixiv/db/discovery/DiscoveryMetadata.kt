package ceui.pixiv.db.discovery

import androidx.annotation.WorkerThread
import ceui.lisa.database.AppDatabase
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.DiscoveryEntity
import ceui.pixiv.db.DiscoveryEvictionRow
import ceui.pixiv.db.DiscoveryMetadataRef
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkEngagement
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import ceui.pixiv.workmeta.coversWorkSnapshot
import ceui.pixiv.workmeta.isShareableWorkSnapshot
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import timber.log.Timber

internal data class DiscoveryWork(val row: DiscoveryEntity, val illust: Illust)

@Singleton
@WorkerThread
class DiscoveryMetadata @Inject constructor(
    private val db: AppDatabase,
    private val store: WorkMetadataStore,
    private val gson: Gson,
) {
    private val dao get() = db.discoveryDao()
    private val publication = ReentrantLock(true)

    internal fun publish(rows: List<DiscoveryEntity>, keep: Int, fetchedAt: Map<Long, Long> = emptyMap()) {
        if (rows.isEmpty()) return
        publication.withLock {
            val previous = rows.map { it.illustId }.chunked(PAGE_SIZE).flatMap(dao::metadataRefs)
            val staged = rows.chunked(PAGE_SIZE).flatMap { page ->
                recovering(page) {
                    val attached = stage(page, fetchedAt).associateBy { it.illustId }
                    page.map { attached[it.illustId] ?: it }
                }
            }
            val evicted = db.runInTransaction<List<DiscoveryEvictionRow>> {
                dao.insertAll(staged)
                if (dao.count() <= keep) return@runInTransaction emptyList()
                val rowsToEvict = dao.rowsToEvict(keep)
                for (batch in rowsToEvict.chunked(ID_QUERY_BATCH_SIZE)) {
                    dao.deleteByIds(batch.map { it.illustId })
                }
                rowsToEvict
            }
            val evictedRefs = evicted.mapNotNull { (id, revision) ->
                revision?.let { DiscoveryMetadataRef(id, it) }
            }
            for (batch in (previous + evictedRefs).chunked(PAGE_SIZE)) {
                recovering(Unit) { releaseUnused(batch.map(::pin)) }
            }
        }
    }

    /** Compare-and-update leaves refreshed, evicted and already attached rows alone. */
    internal fun adoptPage(after: Long, checkActive: () -> Unit): Long? {
        val page = dao.inlineAfter(after, PAGE_SIZE)
        if (page.isEmpty()) return null
        publication.withLock {
            checkActive()
            val original = page.associateBy { it.illustId }
            val staged = stage(page, emptyMap())
            val unused = db.runInTransaction<List<WorkMetadataStore.Pin>> {
                staged.mapNotNull { row ->
                    val previous = original.getValue(row.illustId)
                    val revision = requireNotNull(row.metadataRevision)
                    if (dao.detach(row.illustId, row.collectedTime, previous.illustJson, row.illustJson, revision) == 0) {
                        pin(DiscoveryMetadataRef(row.illustId, revision))
                    } else {
                        null
                    }
                }
            }
            releaseUnused(unused)
        }
        return page.last().illustId
    }

    internal fun reconcilePins(checkActive: () -> Unit) {
        store.forEachPinBatch(CONSUMER, checkActive) { pins ->
            publication.withLock { releaseUnused(pins) }
        }
    }

    private fun releaseUnused(pins: List<WorkMetadataStore.Pin>) {
        if (pins.isEmpty()) return
        val held = dao.metadataRefs(pins.map { it.reference.key.id }.distinct())
            .associate { it.illustId to it.metadataRevision }
        store.release(pins.filter { it.consumer == CONSUMER && held[it.reference.key.id] != it.reference.revision })
    }

    private data class Draft(
        val row: DiscoveryEntity,
        val key: WorkMetadataKey,
        val body: JsonObject,
        val raw: String,
        val shareable: Boolean,
    )

    private fun stage(rows: List<DiscoveryEntity>, fetchedAt: Map<Long, Long>): List<DiscoveryEntity> {
        val drafts = rows.mapNotNull { row ->
            val body = parse(row.illustJson) ?: return@mapNotNull null
            if (row.illustId <= 0 || !body.hasWorkId(row.illustId)) return@mapNotNull null
            stripViewerState(body)
            val raw = body.toString()
            if (!store.canStoreSnapshot(raw)) return@mapNotNull null
            Draft(row, workKey(row.illustId), body, raw, body.isShareableWorkSnapshot())
        }
        if (drafts.isEmpty()) return emptyList()
        // Restricted candidates are pinned for this pool alone and cannot seed shared lookups.
        val candidates = store.sharedSnapshotsFor(drafts.filter { it.shareable }.mapTo(linkedSetOf()) { it.key })
        val bodies = store.readAll(candidates.values.flatten().toSet(), timing = null, cacheMisses = false)
        val inputs = drafts.map { (row, key, body, raw, shareable) ->
            val preferred = if (!shareable) {
                null
            } else {
                candidates[key].orEmpty().firstOrNull { ref ->
                    val candidate = bodies[ref]?.let(::parse) ?: return@firstOrNull false
                    candidate.isShareableWorkSnapshot() && candidate.coversWorkSnapshot(body, localFields)
                }
            }
            val observation = if (shareable) {
                EngagementObservation.from(body, row.collectedTime, fetchedAt[row.illustId] ?: 0L)
            } else {
                null
            }
            WorkMetadataStore.SnapshotInput(key, raw, CONSUMER, row.collectedTime, observation, preferred)
        }
        return store.putSnapshots(inputs).zip(drafts) { snapshot, (row, _, body) ->
            row.copy(illustJson = summary(body), metadataRevision = snapshot.revision)
        }
    }

    /** Load only the selected rows and restore their sampling order. */
    internal fun readSelected(ids: List<Long>): List<DiscoveryWork> {
        val rows = ids.chunked(ID_QUERY_BATCH_SIZE).flatMap(dao::rows).associateBy { it.illustId }
        return materialize(ids.mapNotNull(rows::get))
    }

    internal fun materialize(rows: List<DiscoveryEntity>, forScoring: Boolean = false): List<DiscoveryWork> {
        val refs = rows.mapNotNullTo(linkedSetOf()) { row ->
            row.metadataRevision?.let { WorkMetadataStore.Reference(workKey(row.illustId), it) }
        }
        val values = recovering(emptyMap()) {
            store.readAll(refs, timing = null, cacheMisses = !forScoring)
        }
        val works = rows.mapNotNull { row ->
            val ref = row.metadataRevision?.let { WorkMetadataStore.Reference(workKey(row.illustId), it) }
            val body = ref?.let(values::get)?.let(::parse)?.takeIf { it.hasWorkId(row.illustId) }
            if (forScoring && ref != null && body == null) return@mapNotNull null
            val illust = recovering(null) {
                if (body == null) {
                    gson.fromJson(row.illustJson, Illust::class.java)
                } else {
                    val card = parse(row.illustJson)
                    for (field in engagementFields) {
                        val value = card?.get(field)
                        if (value == null) body.remove(field) else body.add(field, value)
                    }
                    stripViewerState(body)
                    gson.fromJson(body, Illust::class.java)
                }
            }
            illust?.takeIf { it.id > 0 && it.id == row.illustId }?.let { DiscoveryWork(row, it) }
        }
        if (!forScoring) return works
        val eligible = works.filter { (_, illust) ->
            illust.visible == true && (illust.restrict ?: 0) == 0 && illust.restriction_attributes.isNullOrEmpty()
        }.mapTo(linkedSetOf()) { workKey(it.row.illustId) }
        val counts = recovering(emptyMap<WorkMetadataKey, WorkEngagement>()) { store.readEngagement(eligible) }
        return works.map { work ->
            val latest = counts[workKey(work.row.illustId)] ?: return@map work
            work.copy(
                illust = work.illust.copy(
                    total_view = latest.views ?: work.illust.total_view,
                    total_bookmarks = latest.bookmarks ?: work.illust.total_bookmarks,
                )
            )
        }
    }

    private inline fun <T> recovering(fallback: T, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.w(error, "Could not complete discovery metadata operation")
        fallback
    } catch (error: LinkageError) {
        Timber.w(error, "Discovery metadata codec unavailable")
        fallback
    }

    private companion object {
        const val CONSUMER = "discovery:pool"
        const val PAGE_SIZE = 24
        const val ID_QUERY_BATCH_SIZE = 100
        val viewerFields = setOf("is_bookmarked", "is_followed", "is_muted")
        val engagementFields = setOf("total_view", "total_bookmarks")
        val localFields = viewerFields + engagementFields
        val summaryFields = engagementFields + setOf(
            "id", "title", "type", "image_urls", "width", "height", "page_count", "create_date",
            "visible", "restrict", "restriction_attributes", "x_restrict", "sanity_level", "illust_ai_type", "tags",
        )

        fun workKey(id: Long) = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, id)

        fun pin(row: DiscoveryMetadataRef) =
            WorkMetadataStore.Pin(WorkMetadataStore.Reference(workKey(row.illustId), row.metadataRevision), CONSUMER)

        fun parse(raw: String): JsonObject? = runCatching {
            JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()

        fun JsonObject.hasWorkId(id: Long): Boolean = this["id"]?.takeIf { it.isJsonPrimitive }
            ?.asString?.toLongOrNull() == id

        fun stripViewerState(body: JsonObject) {
            viewerFields.forEach(body::remove)
            (body["user"] as? JsonObject)?.let { author -> viewerFields.forEach(author::remove) }
        }

        fun summary(body: JsonObject): String = JsonObject().apply {
            for (field in summaryFields) body[field]?.let { add(field, it) }
            (body["user"] as? JsonObject)?.let { author ->
                val card = JsonObject()
                for (field in listOf("id", "name", "profile_image_urls")) author[field]?.let { card.add(field, it) }
                add("user", card)
            }
        }.toString()
    }
}
