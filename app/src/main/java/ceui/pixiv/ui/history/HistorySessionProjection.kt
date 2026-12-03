package ceui.pixiv.ui.history

import ceui.pixiv.db.HistoryCursor
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistoryTarget
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.db.toCursor
import kotlinx.coroutines.flow.MutableStateFlow

internal class HistorySessionProjection {
    private data class Window(val next: String?, val boundary: HistoryCursor?, val updatedAt: Long)
    private data class Row(val record: HistoryRecord, val version: Long)
    private data class Snapshot(
        val viewer: HistoryViewer? = null,
        val generation: String? = null,
        val changes: String? = null,
        val windows: Map<String, Window> = emptyMap(),
        val rows: Map<HistoryTarget, Row> = emptyMap(),
    )

    private val state = MutableStateFlow(Snapshot())

    fun clear() {
        state.value = Snapshot()
    }

    fun hasCompleteCoverage(viewer: HistoryViewer, typeScope: String, now: Long, ttlMs: Long): Boolean {
        val cached = state.value.takeIf { it.viewer == viewer }?.windows?.get(typeScope) ?: return false
        return cached.next == null && now - cached.updatedAt in 0 until ttlMs
    }

    fun page(
        viewer: HistoryViewer,
        types: List<String>,
        search: String?,
        before: HistoryCursor?,
        limit: Int,
        visible: (HistoryRecord, Long) -> Boolean,
    ): List<HistoryRecord> {
        val snapshot = state.value
        if (snapshot.viewer != viewer) return emptyList()
        return snapshot.rows.values.asSequence()
            .filter { row ->
                val record = row.record
                record.targetType in types && (before == null || compare(record.toCursor(), before) > 0) &&
                    (
                        search == null || record.title?.contains(search, ignoreCase = true) == true ||
                            record.name?.contains(search, ignoreCase = true) == true ||
                            record.targetId.toString().contains(search)
                        )
            }
            .sortedWith { a, b -> compare(a.record.toCursor(), b.record.toCursor()) }
            .filter { visible(it.record, it.version) }
            .map { it.record }
            .take(limit).toList()
    }

    suspend fun reconcile(
        viewer: HistoryViewer,
        types: List<String>,
        boundary: HistoryCursor?,
        visible: List<HistoryTarget>,
        forceHead: Boolean,
        poll: Boolean,
        transport: HistoryV2Transport,
        stillCurrent: () -> Boolean,
    ): HistorySyncOutcome {
        val original = state.value.takeIf { it.viewer == viewer } ?: Snapshot(viewer)
        val changes = transport.changes(viewer, original.changes).usableBody()
            ?: return HistorySyncOutcome.Retry
        if (!stillCurrent()) return HistorySyncOutcome.Idle
        val restarted = changes.resetRequired || original.generation != changes.generation
        val latest = if (restarted) {
            Snapshot(viewer, changes.generation, changes.through)
        } else {
            original.copy(
                changes = changes.through,
                windows = if (changes.changes.any { it.op != "sync_pref" }) emptyMap() else original.windows,
                rows = original.rows.filterValues { row ->
                    changes.changes.none { change ->
                        val matches = when (change.op) {
                            "clear_all" -> true
                            "clear_type" -> change.targetType == row.record.targetType
                            "delete_one" ->
                                change.targetType == row.record.targetType &&
                                    change.targetId == row.record.targetId.toString()
                            else -> false
                        }
                        matches && (change.seq.toLongOrNull()?.let { it >= row.version } == true)
                    }
                },
            )
        }
        state.value = latest
        if (changes.hasMore) return HistorySyncOutcome.Retry

        val key = types.distinct().sorted().joinToString(",")
        val cached = latest.windows[key]
        if (poll && cached != null) return HistorySyncOutcome.Idle
        val now = System.currentTimeMillis()
        val head = forceHead || cached == null || now - cached.updatedAt >= 900_000
        val advance = !head && cached?.next != null && boundary != null &&
            (cached.boundary?.let { compare(boundary, it) >= 0 } == true)
        var next = latest
        var visibleKeys = visible
        if (head || advance) {
            val before = if (head) null else cached?.boundary
            val request = transport.windows(viewer, types, if (head) null else cached?.next)
            if (!stillCurrent()) return HistorySyncOutcome.Idle
            val page = request.usableBody()
            if (page == null) {
                if (request.code() == 409) state.value = Snapshot(viewer)
                return HistorySyncOutcome.Retry
            }
            if (page.status != "complete" || page.generation != changes.generation) return HistorySyncOutcome.Retry
            val returned = page.items.mapNotNull { item ->
                val id = item.targetId.toLongOrNull() ?: return@mapNotNull null
                val time = item.viewedAt?.toLongOrNull() ?: return@mapNotNull null
                val version = item.rowVersion?.toLongOrNull() ?: return@mapNotNull null
                val target = HistoryTarget(item.targetType, id)
                val previous = latest.rows[target]?.takeIf { it.version == version }
                val row = HistoryRecord(
                    viewer.uid,
                    target.type,
                    target.id,
                    time,
                    item.title,
                    previous?.record?.payload.orEmpty(),
                    item.thumbUrl,
                    item.name
                )
                target to Row(row, version)
            }
            if (returned.size != page.items.size) return HistorySyncOutcome.Retry
            val end = returned.lastOrNull()?.second?.record?.toCursor()
            val upper = if (page.nextCursor == null) null else end
            val members = latest.rows.filterValues { row ->
                val cursor = row.record.toCursor()
                row.record.targetType !in types || (before != null && compare(cursor, before) <= 0) ||
                    (upper != null && compare(cursor, upper) > 0)
            } + returned
            next = latest.copy(rows = members, windows = latest.windows + (key to Window(page.nextCursor, end, now)))
            state.value = next
            if (poll || visibleKeys.isEmpty()) visibleKeys = returned.take(8).map { it.first } + visibleKeys
        }

        val missing = visibleKeys.distinct().filter { next.rows[it]?.record?.payload == "" }.take(20)
        if (missing.isNotEmpty()) {
            val details = transport.details(viewer, missing.map { HistoryV2Key(it.type, it.id.toString()) }).usableBody()
                ?: return HistorySyncOutcome.Retry
            if (!stillCurrent()) return HistorySyncOutcome.Idle
            if (details.generation == next.generation) {
                val hydrated = details.items.mapNotNull { item ->
                    val id = item.targetId.toLongOrNull() ?: return@mapNotNull null
                    val target = HistoryTarget(item.targetType, id)
                    val old = next.rows[target] ?: return@mapNotNull null
                    val payload = item.payload ?: return@mapNotNull null
                    if (item.status != "found" || old.version != item.rowVersion?.toLongOrNull() ||
                        old.record.viewedAt != item.viewedAt?.toLongOrNull()
                    ) {
                        return@mapNotNull null
                    }
                    target to old.copy(record = old.record.copy(payload = payload.toString()))
                }
                next = next.copy(rows = next.rows + hydrated)
                state.value = next
                if (details.status == "partial") return HistorySyncOutcome.Retry
            }
        }
        return if (next.rows == original.rows) HistorySyncOutcome.Idle else HistorySyncOutcome.Updated
    }

    private fun compare(a: HistoryCursor, b: HistoryCursor): Int =
        compareValues(b.time, a.time).takeIf { it != 0 }
            ?: compareValues(a.type, b.type).takeIf { it != 0 }
            ?: compareValues(b.id, a.id)
}

internal fun <T> retrofit2.Response<T>.usableBody(): T? {
    errorBody()?.close()
    return body()
}
