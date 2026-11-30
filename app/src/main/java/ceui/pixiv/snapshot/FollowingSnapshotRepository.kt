package ceui.pixiv.snapshot

import androidx.annotation.Keep
import androidx.core.util.AtomicFile
import ceui.lisa.R
import ceui.pixiv.db.mirror.BookmarkMirrorDao
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.FollowingSnapshotMirrorRow
import com.google.gson.Gson
import com.google.gson.JsonParseException
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@Keep
internal data class FollowingSnapshotAuthor(val id: Long, val name: String, val account: String?)

@Keep
internal data class FollowingSnapshot(
    val publicAuthors: List<FollowingSnapshotAuthor>?,
    val privateAuthors: List<FollowingSnapshotAuthor>?,
    val automatic: Boolean,
    val version: Int = 1,
)

internal data class FollowingSnapshotRecord(
    val id: String,
    val capturedAt: Long,
    val sourceUid: Long,
    val imported: Boolean,
)

internal data class FollowingSnapshotSummary(
    val record: FollowingSnapshotRecord,
    val automatic: Boolean?,
    val publicCount: Int?,
    val privateCount: Int?,
)

internal data class FollowingSnapshotHistory(
    val records: List<FollowingSnapshotRecord>,
    val selected: FollowingSnapshotRecord?,
    val snapshot: FollowingSnapshot?,
)

internal enum class FollowingSnapshotImportResult { ADDED, DUPLICATE, OUTSIDE_RETENTION }

/** 文件读写与镜像读取共用 BookmarkMirrorService 的串行 dispatcher。 */
internal class FollowingSnapshotRepository(private val root: File) {

    private val gson = Gson()

    fun save(
        ownerUid: Long,
        publicShelf: BookmarkShelf?,
        privateShelf: BookmarkShelf?,
        dao: BookmarkMirrorDao,
        automatic: Boolean,
        createInitial: Boolean,
    ): Boolean {
        if (publicShelf == null && privateShelf == null) return false
        val records = records(ownerUid)
        val newestLocal = records.firstOrNull { !it.imported }
        if (automatic) {
            val previous = newestLocal?.let { read(ownerUid, it.id) }
            if (previous == null && !createInitial) return false
            if (previous != null &&
                !membershipChanged(publicShelf, previous.publicAuthors, dao) &&
                !membershipChanged(privateShelf, previous.privateAuthors, dao)
            ) return false
        }

        val snapshot = FollowingSnapshot(
            publicShelf?.let { readAuthors(dao, it) },
            privateShelf?.let { readAuthors(dao, it) },
            automatic,
        )
        val time = maxOf(System.currentTimeMillis(), (newestLocal?.capturedAt ?: 0L) + 1)
        val record = FollowingSnapshotRecord(time.toString(), time, ownerUid, imported = false)
        val expired = (records + record).sortedWith(recordOrder).drop(MAX_SNAPSHOTS)
        if (record in expired) throw SnapshotException("已保留 50 份时间更新的关注快照")
        write(ownerUid, record.id, snapshot)
        prune(ownerUid, expired)
        return true
    }

    fun history(ownerUid: Long, requestedId: String?): FollowingSnapshotHistory {
        val records = retainedRecords(ownerUid)
        val selected = records.firstOrNull { it.id == requestedId } ?: records.firstOrNull()
        return FollowingSnapshotHistory(records, selected, selected?.let { read(ownerUid, it.id) })
    }

    fun summaries(ownerUid: Long): List<FollowingSnapshotSummary> =
        retainedRecords(ownerUid).map { record ->
            val snapshot = read(ownerUid, record.id)
            FollowingSnapshotSummary(record, snapshot?.automatic, snapshot?.publicAuthors?.size, snapshot?.privateAuthors?.size)
        }

    fun export(ownerUid: Long, id: String): FollowingSnapshotArchiveData {
        val record = retainedRecords(ownerUid).firstOrNull { it.id == id }
            ?: throw FollowingSnapshotException(
                R.string.snapshot_following_snapshot_missing, "Following snapshot no longer exists",
            )
        val snapshot = read(ownerUid, record.id)
            ?: throw FollowingSnapshotException(
                R.string.snapshot_following_read_failed, "Could not read following snapshot",
            )
        return FollowingSnapshotArchiveData(record.sourceUid, record.capturedAt, snapshot)
    }

    fun import(ownerUid: Long, data: FollowingSnapshotArchiveData): FollowingSnapshotImportResult {
        val records = retainedRecords(ownerUid)
        val local = records.firstOrNull { !it.imported && it.capturedAt == data.capturedAt }
        if (data.sourceUid == ownerUid && local != null && read(ownerUid, local.id) == data.snapshot) {
            return FollowingSnapshotImportResult.DUPLICATE
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(gson.toJson(data.snapshot).toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        val id = "${data.capturedAt}-${data.sourceUid}-$digest"
        if (records.any { it.id == id && read(ownerUid, it.id) == data.snapshot }) {
            return FollowingSnapshotImportResult.DUPLICATE
        }

        val imported = FollowingSnapshotRecord(id, data.capturedAt, data.sourceUid, imported = true)
        val ordered = (records.filterNot { it.id == id } + imported).sortedWith(recordOrder)
        val expired = ordered.drop(MAX_SNAPSHOTS)
        if (imported in expired) return FollowingSnapshotImportResult.OUTSIDE_RETENTION

        write(ownerUid, id, data.snapshot)
        prune(ownerUid, expired)
        return FollowingSnapshotImportResult.ADDED
    }

    fun delete(ownerUid: Long, ids: Set<String>): Int =
        records(ownerUid).count { it.id in ids && delete(ownerUid, it) }

    fun purge(ownerUid: Long) {
        if (!directory(ownerUid).deleteRecursively()) throw IOException("Could not delete following snapshots")
    }

    private fun write(ownerUid: Long, id: String, snapshot: FollowingSnapshot) {
        val target = file(ownerUid, id)
        val atomicFile = AtomicFile(target)
        val output = atomicFile.startWrite()
        try {
            val writer = output.bufferedWriter(Charsets.UTF_8)
            gson.toJson(snapshot, writer)
            writer.flush()
            atomicFile.finishWrite(output)
        } catch (error: Exception) {
            atomicFile.failWrite(output)
            throw error
        }
        if (!target.isFile) throw IOException("Could not commit following snapshot")

    }

    private fun retainedRecords(ownerUid: Long): List<FollowingSnapshotRecord> {
        val records = records(ownerUid)
        prune(ownerUid, records.drop(MAX_SNAPSHOTS))
        return records.take(MAX_SNAPSHOTS)
    }

    private fun records(ownerUid: Long): List<FollowingSnapshotRecord> {
        val files = directory(ownerUid).listFiles().orEmpty()
        // 写入与读取串行，遗留的临时文件来自已经中断的写入。
        files.filter { it.name.endsWith(".json.new") }.forEach { it.delete() }
        return files.mapNotNull { file ->
            if (!file.isFile || !file.name.endsWith(".json")) return@mapNotNull null
            val id = file.name.removeSuffix(".json")
            val localTime = id.toLongOrNull()
            if (localTime != null && localTime > 0) {
                FollowingSnapshotRecord(id, localTime, ownerUid, imported = false)
            } else {
                val match = importedId.matchEntire(id) ?: return@mapNotNull null
                val time = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val sourceUid = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                FollowingSnapshotRecord(id, time, sourceUid, imported = true)
            }
        }.sortedWith(recordOrder)
    }

    private fun prune(ownerUid: Long, expired: List<FollowingSnapshotRecord>) {
        expired.forEach { delete(ownerUid, it) }
    }

    private fun delete(ownerUid: Long, record: FollowingSnapshotRecord): Boolean {
        val file = file(ownerUid, record.id)
        AtomicFile(file).delete()
        if (!file.exists()) return true
        Timber.w("Could not delete following snapshot %s", record.id)
        return false
    }

    private fun read(ownerUid: Long, id: String): FollowingSnapshot? = try {
        AtomicFile(file(ownerUid, id)).openRead().bufferedReader(Charsets.UTF_8).use {
            gson.fromJson(it, FollowingSnapshot::class.java)?.takeIf { snapshot -> snapshot.version == 1 }
        }
    } catch (error: IOException) {
        Timber.w(error, "Could not read following snapshot %s", id)
        null
    } catch (error: JsonParseException) {
        Timber.w(error, "Could not decode following snapshot %s", id)
        null
    }

    private fun directory(ownerUid: Long): File = File(root, ownerUid.toString())
    private fun file(ownerUid: Long, id: String): File = File(directory(ownerUid), "$id.json")

    private fun readAuthors(dao: BookmarkMirrorDao, shelf: BookmarkShelf): List<FollowingSnapshotAuthor> =
        buildList {
            var afterSeq = Long.MAX_VALUE
            var afterId = Long.MAX_VALUE
            do {
                val rows = dao.followingSnapshotRows(shelf.key, afterSeq, afterId, READ_PAGE_SIZE)
                rows.forEach { add(author(it)) }
                val last = rows.lastOrNull() ?: break
                afterSeq = last.bookmarkSeq
                afterId = last.targetId
            } while (rows.size == READ_PAGE_SIZE)
        }

    private fun author(row: FollowingSnapshotMirrorRow): FollowingSnapshotAuthor {
        val account = try {
            gson.fromJson(row.payloadJson, MirrorPayload::class.java)?.user?.account
        } catch (_: JsonParseException) {
            null
        }
        return FollowingSnapshotAuthor(row.targetId, row.authorName, account)
    }

    @Keep
    private class MirrorPayload(val user: MirrorUser?)

    @Keep
    private class MirrorUser(val account: String?)

    companion object {
        private const val MAX_SNAPSHOTS = 50
        private const val READ_PAGE_SIZE = 128
        private val importedId = Regex("([1-9][0-9]*)-([1-9][0-9]*)-[0-9a-f]{64}")
        private val recordOrder = compareByDescending<FollowingSnapshotRecord> { it.capturedAt }
            .thenBy { it.imported }
            .thenBy { it.id }

        private fun membershipChanged(
            shelf: BookmarkShelf?,
            previous: List<FollowingSnapshotAuthor>?,
            dao: BookmarkMirrorDao,
        ): Boolean {
            // 未就绪的镜像不能作为清空名单的信号。只比较作者身份和所属可见性。
            if (shelf == null) return false
            if (previous == null) return true
            val current = dao.followingSnapshotIds(shelf.key)
            if (current.size != previous.size) return true
            val previousIds = previous.mapTo(HashSet(previous.size)) { it.id }
            return current.any { it !in previousIds }
        }
    }
}
