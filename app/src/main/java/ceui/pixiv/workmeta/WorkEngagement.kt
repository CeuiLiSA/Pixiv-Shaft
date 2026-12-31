package ceui.pixiv.workmeta

import android.database.sqlite.SQLiteDatabase
import com.google.gson.JsonObject

internal data class WorkEngagement(val views: Int?, val bookmarks: Int?)

internal data class EngagementObservation(val counts: WorkEngagement, val recordedAt: Long, val fetchedAt: Long = 0) {
    // A verified fetch outranks a timestamp from a download or visit made with a possibly cached value.
    val order: Long
        get() = if (fetchedAt > 0) FETCH_ORDER + fetchedAt.coerceAtMost(FETCH_ORDER - 1)
        else recordedAt.coerceIn(1L, FETCH_ORDER - 1)

    companion object {
        private const val FETCH_ORDER = 1L shl 62

        fun from(json: JsonObject, recordedAt: Long, fetchedAt: Long = 0): EngagementObservation? =
            countsFrom(json)?.let { EngagementObservation(it, recordedAt, fetchedAt) }

        fun countsFrom(json: JsonObject): WorkEngagement? {
            val views = json.count("total_view")
            val bookmarks = json.count("total_bookmarks")
            return if (views == null && bookmarks == null) null else WorkEngagement(views, bookmarks)
        }

        private fun JsonObject.count(name: String): Int? =
            get(name)?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()?.takeIf { it >= 0 }
    }
}

internal fun SQLiteDatabase.writeWorkEngagement(key: WorkMetadataKey, observation: EngagementObservation) {
    val (views, bookmarks) = observation.counts
    // The two fields can arrive independently. Record order even when the count itself is unchanged.
    val order = observation.order
    execSQL(
        """INSERT OR IGNORE INTO work_metadata_engagement(kind, work_id, views, view_order, bookmarks, bookmark_order)
            VALUES (?, ?, ?, ?, ?, ?)""",
        arrayOf<Any?>(key.kind.storageName, key.id, views, if (views == null) 0L else order,
            bookmarks, if (bookmarks == null) 0L else order),
    )
    if (views != null) {
        execSQL(
            "UPDATE work_metadata_engagement SET views = ?, view_order = ? WHERE kind = ? AND work_id = ? AND view_order < ?",
            arrayOf<Any>(views, order, key.kind.storageName, key.id, order),
        )
    }
    if (bookmarks != null) {
        execSQL(
            "UPDATE work_metadata_engagement SET bookmarks = ?, bookmark_order = ? WHERE kind = ? AND work_id = ? AND bookmark_order < ?",
            arrayOf<Any>(bookmarks, order, key.kind.storageName, key.id, order),
        )
    }
}

internal fun createWorkEngagementTable(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE work_metadata_engagement (
            kind TEXT NOT NULL, work_id INTEGER NOT NULL, views INTEGER, view_order INTEGER NOT NULL,
            bookmarks INTEGER, bookmark_order INTEGER NOT NULL, PRIMARY KEY(kind, work_id)
        ) WITHOUT ROWID""",
    )
}
