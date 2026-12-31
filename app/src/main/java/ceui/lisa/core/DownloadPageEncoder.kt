package ceui.lisa.core

import ceui.lisa.activities.Shaft
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.model.DownloadRecordSlim
import com.google.gson.Gson
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.lang.ref.WeakReference

/** Reuse only the artwork shared by pages. Gson still reads every task field on every write. */
class DownloadPageEncoder {
    private val gson = Shaft.sGson ?: Gson()
    private val entries = ArrayDeque<Entry>(CAPACITY)
    private val taskGson by lazy {
        val adapter = object : TypeAdapter<Illust>() {
            override fun write(out: JsonWriter, value: Illust) {
                out.jsonValue(encode(value, record = false))
            }

            override fun read(input: JsonReader): Illust = gson.getAdapter(Illust::class.java).read(input)
        }
        gson.newBuilder().registerTypeAdapter(Illust::class.java, adapter.nullSafe()).create()
    }

    fun encodeTask(item: DownloadItem): String =
        if (item.illust?.cacheable() == true) taskGson.toJson(item) else gson.toJson(item)

    fun encodeRecord(art: Illust): String =
        if (art.cacheable()) encode(art, record = true) else DownloadRecordSlim.createIllustJson(art)

    private fun Illust.cacheable(): Boolean =
        page_count > 1 && (meta_pages?.size ?: 0) <= 512 && (caption?.length ?: 0) <= MAX_CHARS

    private fun encode(art: Illust, record: Boolean): String {
        val entry = synchronized(entries) {
            entries.firstOrNull { it.owner.get() === art && it.snapshot == art } ?: Entry(art).also {
                if (entries.size == CAPACITY) entries.removeFirst()
                entries.addLast(it)
            }
        }
        // Different works can be encoded in parallel. Pages of the same work share the first result.
        return synchronized(entry) {
            val cached = if (record) entry.record else entry.task
            if (cached != null) return@synchronized cached
            val json = if (record) DownloadRecordSlim.createIllustJson(entry.snapshot) else gson.toJson(entry.snapshot)
            when {
                json.length > MAX_CHARS -> synchronized(entries) { entries.remove(entry) }
                record -> entry.record = json
                else -> entry.task = json
            }
            json
        }
    }

    private class Entry(art: Illust) {
        val owner = WeakReference(art)

        // User has mutable fields. List elements are immutable but the backing lists can change.
        val snapshot = art.copy(
            user = art.user?.copy(),
            meta_pages = art.meta_pages?.toList(),
            restriction_attributes = art.restriction_attributes?.toList(),
            tags = art.tags?.toList(),
            tools = art.tools?.toList(),
        )
        var task: String? = null
        var record: String? = null
    }

    private companion object {
        const val CAPACITY = 4
        const val MAX_CHARS = 128 * 1024
    }
}
