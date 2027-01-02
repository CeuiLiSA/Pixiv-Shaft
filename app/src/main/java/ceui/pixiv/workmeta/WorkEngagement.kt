package ceui.pixiv.workmeta

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import com.google.gson.JsonObject
import java.io.Closeable

internal data class WorkEngagement(val views: Int?, val bookmarks: Int?)

internal data class EngagementObservation(val counts: WorkEngagement, val recordedAt: Long, val fetchedAt: Long = 0) {
    // A verified fetch outranks a timestamp from a download or visit made with a possibly cached value.
    val order: Long
        get() = if (fetchedAt > 0) {
            FETCH_ORDER + fetchedAt.coerceAtMost(FETCH_ORDER - 1)
        } else {
            recordedAt.coerceIn(1L, FETCH_ORDER - 1)
        }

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

internal class WorkEngagementWriter(db: SQLiteDatabase) : Closeable {
    private val insert = db.compileStatement(
        """INSERT OR IGNORE INTO work_metadata_engagement(kind, work_id, views, view_order, bookmarks, bookmark_order)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6)""",
    )
    private val update = lazy(LazyThreadSafetyMode.NONE) {
        db.compileStatement(
            """UPDATE work_metadata_engagement SET
                    views = CASE WHEN view_order < ?4 THEN ?3 ELSE views END,
                    view_order = MAX(view_order, ?4),
                    bookmarks = CASE WHEN bookmark_order < ?6 THEN ?5 ELSE bookmarks END,
                    bookmark_order = MAX(bookmark_order, ?6)
                WHERE kind = ?1 AND work_id = ?2 AND (view_order < ?4 OR bookmark_order < ?6)""",
        )
    }

    fun write(key: WorkMetadataKey, views: EngagementObservation?, bookmarks: EngagementObservation?) {
        insert.bind(key, views, bookmarks)
        // Use the changed-row count because the table has no rowid.
        if (insert.executeUpdateDelete() != 0) return

        update.value.apply {
            bind(key, views, bookmarks)
            execute()
        }
    }

    private fun SQLiteStatement.bind(key: WorkMetadataKey, views: EngagementObservation?, bookmarks: EngagementObservation?) {
        bindString(1, key.kind.storageName)
        bindLong(2, key.id)
        bindCount(3, views?.counts?.views, views?.order ?: 0L)
        bindCount(5, bookmarks?.counts?.bookmarks, bookmarks?.order ?: 0L)
    }

    private fun SQLiteStatement.bindCount(index: Int, value: Int?, order: Long) {
        if (value == null) {
            bindNull(index)
            bindLong(index + 1, 0L)
        } else {
            bindLong(index, value.toLong())
            bindLong(index + 1, order)
        }
    }

    override fun close() {
        try {
            insert.close()
        } finally {
            if (update.isInitialized()) update.value.close()
        }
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
