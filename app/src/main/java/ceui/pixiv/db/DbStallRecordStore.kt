package ceui.pixiv.db

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tencent.mmkv.MMKV
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 本地数据库耗时异常（>= SLOW_MS）的持久化记录条目。
 */
data class DbStallRecord(
    val id: String,
    val timestampMs: Long,
    val durationMs: Long,
    val firstRowMs: Long = -1L,
    val sql: String,
    val thread: String,
    val fromCurrentPage: Boolean,
    val hostPageName: String? = null,
    val callerSummary: String? = null,
    val inFlightCount: Int = 1,
    val clearGeneration: Long = 0L,
)

/**
 * 按标准化 SQL 去重聚合后的展示条目。
 */
data class DbStallDedupGroup(
    val normalizedSql: String,
    val count: Int,
    val latestTimestampMs: Long,
    val latestDurationMs: Long,
    val maxDurationMs: Long,
    val latestThread: String,
    val latestHostPageName: String?,
    val latestCallerSummary: String?,
    val anyFromCurrentPage: Boolean,
)

/**
 * 数据库耗时异常记录的持久化仓库（Hilt `@Singleton`）。
 *
 * - 使用独立 MMKV (`db_stall_records_v1`)，绝不写入 `AppDatabase`，避免数据库死锁/排队时
 *   写记录本身也跟着阻塞。
 * - 所有加载、批量写入、耗时回填与清空均在单线程串行后台执行器上完成，绝不在主线程做序列化或写盘。
 * - 未去重原始记录上限 [MAX_RECORDS] = 200 条，超出按 FIFO 淘汰最旧记录。
 */
@Singleton
class DbStallRecordStore @Inject constructor() {

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "db-stall-store").apply { isDaemon = true }
    }
    private val gson = Gson()
    private val listType = object : TypeToken<List<DbStallRecord>>() {}.type
    private val store: MMKV by lazy { MMKV.mmkvWithID(MMKV_ID) }

    private var loaded = false
    private val clearGeneration = AtomicLong(0L)
    private var appliedClearGeneration = 0L
    private val recordsBuffer = ArrayList<DbStallRecord>()

    private val _records = MutableStateFlow<List<DbStallRecord>>(emptyList())
    val records: StateFlow<List<DbStallRecord>> = _records.asStateFlow()

    fun currentClearGeneration(): Long = clearGeneration.get()

    fun ensureLoaded() {
        ioExecutor.execute {
            ensureLoadedOnWorker()
        }
    }

    /**
     * 批量写入或回填异常记录（串行后台执行，按调用方预分配的 [DbStallRecord.id] 幂等合并）。
     */
    fun recordBatch(items: List<DbStallRecord>) {
        if (items.isEmpty()) return
        ioExecutor.execute {
            ensureLoadedOnWorker()
            for (item in items) {
                upsertOnWorker(item)
            }
            persistAndEmitOnWorker()
        }
    }

    /**
     * 写入或回填单条异常记录（串行后台执行）。
     */
    fun recordOrUpdate(item: DbStallRecord) {
        ioExecutor.execute {
            ensureLoadedOnWorker()
            upsertOnWorker(item)
            persistAndEmitOnWorker()
        }
    }

    fun clearAll() {
        val targetGen = clearGeneration.incrementAndGet()
        ioExecutor.execute {
            loaded = true
            appliedClearGeneration = maxOf(appliedClearGeneration, targetGen)
            recordsBuffer.clear()
            persistAndEmitOnWorker()
        }
    }

    private fun upsertOnWorker(item: DbStallRecord) {
        if (item.clearGeneration < appliedClearGeneration) return
        val sanitized = item.copy(
            durationMs = item.durationMs.coerceAtLeast(0L),
            sql = item.sql.trim().take(MAX_SQL_LEN),
            inFlightCount = item.inFlightCount.coerceAtLeast(1),
        )
        val index = recordsBuffer.indexOfFirst { it.id == sanitized.id }
        if (index >= 0) {
            val old = recordsBuffer[index]
            recordsBuffer[index] = old.copy(
                durationMs = maxOf(old.durationMs, sanitized.durationMs),
                firstRowMs = if (sanitized.firstRowMs >= 0L) sanitized.firstRowMs else old.firstRowMs,
            )
        } else {
            recordsBuffer.add(0, sanitized)
            while (recordsBuffer.size > MAX_RECORDS) {
                recordsBuffer.removeAt(recordsBuffer.lastIndex)
            }
        }
    }

    private fun ensureLoadedOnWorker() {
        if (loaded) return
        loaded = true
        val raw = runCatching { store.decodeString(KEY_RECORDS_JSON, null) }.getOrNull()
        if (!raw.isNullOrBlank()) {
            val parsed: List<DbStallRecord>? = runCatching {
                gson.fromJson<List<DbStallRecord>>(raw, listType)
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                recordsBuffer.clear()
                recordsBuffer.addAll(parsed.sortedByDescending { it.timestampMs }.take(MAX_RECORDS))
            }
        }
        _records.value = recordsBuffer.toList()
    }

    private fun persistAndEmitOnWorker() {
        val snapshot = recordsBuffer.toList()
        runCatching {
            store.encode(KEY_RECORDS_JSON, gson.toJson(snapshot))
        }
        _records.value = snapshot
    }

    companion object {
        const val MAX_RECORDS = 200

        private const val MMKV_ID = "db_stall_records_v1"
        private const val KEY_RECORDS_JSON = "records_json"
        private const val MAX_SQL_LEN = 1000
        private fun appendRetraceFrameLine(sb: StringBuilder, frame: String) {
            val trimmed = frame.trim()
            val normalized = if (trimmed.startsWith("at ")) trimmed else "at $trimmed"
            sb.append("调用栈:\n    ").append(normalized).append('\n')
        }

        private val WHITESPACE_REGEX = Regex("\\s+")

        fun normalizeSql(sql: String): String =
            sql.trim().replace(WHITESPACE_REGEX, " ")

        fun deduplicate(list: List<DbStallRecord>): List<DbStallDedupGroup> {
            if (list.isEmpty()) return emptyList()
            val grouped = LinkedHashMap<String, MutableList<DbStallRecord>>()
            for (item in list) {
                val key = normalizeSql(item.sql)
                grouped.getOrPut(key) { ArrayList() }.add(item)
            }
            return grouped.entries.map { (key, items) ->
                val latest = items.maxByOrNull { it.timestampMs }!!
                val maxDur = items.maxOf { it.durationMs }
                DbStallDedupGroup(
                    normalizedSql = key,
                    count = items.size,
                    latestTimestampMs = latest.timestampMs,
                    latestDurationMs = latest.durationMs,
                    maxDurationMs = maxDur,
                    latestThread = latest.thread,
                    latestHostPageName = latest.hostPageName,
                    latestCallerSummary = latest.callerSummary,
                    anyFromCurrentPage = items.any { it.fromCurrentPage },
                )
            }.sortedByDescending { it.latestTimestampMs }
        }

        fun formatForCopy(records: List<DbStallRecord>, deduplicated: Boolean): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            val sb = StringBuilder()
            sb.append("本地数据库耗时异常记录 (导出时间: ").append(fmt.format(Date())).append(")\n")
            if (deduplicated) {
                val groups = deduplicate(records)
                sb.append("显示模式: 去重 (共 ").append(groups.size)
                    .append(" 类 / 原始 ").append(records.size).append(" 条)\n\n")
                groups.forEachIndexed { idx, g ->
                    sb.append("#").append(idx + 1)
                        .append(" [").append(g.count).append(" 次]")
                        .append(" 最大 ").append(g.maxDurationMs).append(" ms")
                        .append(" / 最近 ").append(g.latestDurationMs).append(" ms")
                        .append(" · ").append(fmt.format(Date(g.latestTimestampMs))).append('\n')
                    sb.append("来源: ").append(if (g.anyFromCurrentPage) "前台" else "后台")
                    g.latestHostPageName?.let { sb.append(" (").append(it).append(")") }
                    sb.append(" · 线程: ").append(g.latestThread).append('\n')
                    g.latestCallerSummary?.let { appendRetraceFrameLine(sb, it) }
                    sb.append("SQL: ").append(g.normalizedSql).append("\n\n")
                }
            } else {
                sb.append("显示模式: 全部 (共 ").append(records.size).append(" 条)\n\n")
                records.forEachIndexed { idx, r ->
                    sb.append("#").append(idx + 1)
                        .append(" ").append(fmt.format(Date(r.timestampMs)))
                        .append(" · 耗时 ").append(r.durationMs).append(" ms")
                    if (r.firstRowMs >= 0L) {
                        sb.append(" (首行 ").append(r.firstRowMs).append(" ms)")
                    }
                    sb.append('\n')
                    sb.append("来源: ").append(if (r.fromCurrentPage) "前台" else "后台")
                    r.hostPageName?.let { sb.append(" (").append(it).append(")") }
                    sb.append(" · 线程: ").append(r.thread)
                    sb.append(" · 在飞: ").append(r.inFlightCount).append('\n')
                    r.callerSummary?.let { appendRetraceFrameLine(sb, it) }
                    sb.append("SQL: ").append(r.sql).append("\n\n")
                }
            }
            return sb.toString().trimEnd()
        }
    }
}
