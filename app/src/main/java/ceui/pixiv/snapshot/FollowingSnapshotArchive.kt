package ceui.pixiv.snapshot

import android.content.Context
import android.net.Uri
import androidx.annotation.Keep
import androidx.annotation.StringRes
import androidx.documentfile.provider.DocumentFile
import ceui.lisa.R
import com.google.gson.Gson
import com.google.gson.JsonParseException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Objects
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class FollowingSnapshotArchiveData(
    val sourceUid: Long,
    val capturedAt: Long,
    val snapshot: FollowingSnapshot,
)

internal class FollowingSnapshotException(
    @StringRes val userMessageRes: Int,
    message: String,
) : Exception(message)

/** 一份 .shaftfollow 只包含一个带版本和来源账号的名单记录。 */
internal object FollowingSnapshotArchive {
    const val MIME_TYPE = "application/vnd.pixivshaft.following-snapshot"
    val importMimeTypes get() = arrayOf(MIME_TYPE, "application/zip", "application/octet-stream")

    private const val ENTRY_NAME = "following-snapshot.json"
    private const val VERSION = 1
    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
    private val gson = Gson()

    fun fileName(sourceUid: Long, capturedAt: Long): String = "following-$sourceUid-$capturedAt.shaftfollow"

    fun read(context: Context, uri: Uri): FollowingSnapshotArchiveData =
        context.contentResolver.openInputStream(uri)?.use(::read)
            ?: throw SnapshotException("无法读取所选关注快照")

    fun read(input: InputStream): FollowingSnapshotArchiveData =
        ZipInputStream(input.buffered()).use { zip ->
            val entry = zip.nextEntry
            if (entry == null || entry.name != ENTRY_NAME || entry.isDirectory) {
                throw SnapshotException("不是有效的 .shaftfollow 关注快照")
            }

            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = zip.read(buffer)
            while (count != -1) {
                if (bytes.size() + count > MAX_ENTRY_BYTES) throw SnapshotException("关注快照文件过大")
                bytes.write(buffer, 0, count)
                count = zip.read(buffer)
            }
            if (zip.nextEntry != null) throw SnapshotException("关注快照包含额外条目")

            val manifest = try {
                gson.fromJson(bytes.toString(Charsets.UTF_8.name()), Manifest::class.java)
            } catch (error: JsonParseException) {
                throw SnapshotException("关注快照内容损坏", error)
            }
            val snapshot = manifest?.snapshot
            if (manifest == null || manifest.version != VERSION || manifest.sourceUid <= 0 ||
                manifest.capturedAt <= 0 || snapshot == null || snapshot.version != 1 ||
                (snapshot.publicAuthors == null && snapshot.privateAuthors == null) ||
                !validAuthors(snapshot.publicAuthors) || !validAuthors(snapshot.privateAuthors)
            ) throw SnapshotException("关注快照版本不受支持或名单无效")

            FollowingSnapshotArchiveData(manifest.sourceUid, manifest.capturedAt, snapshot)
        }

    fun write(context: Context, uri: Uri, data: FollowingSnapshotArchiveData) {
        val stream = openTruncatingOutputStream(context, uri)
            ?: throw FollowingSnapshotException(
                R.string.snapshot_following_export_destination_unavailable, "Could not open export destination",
            )
        stream.use { write(it, data) }
    }

    private fun openTruncatingOutputStream(context: Context, uri: Uri): OutputStream? = try {
        // Android 10+ 的默认 "w" 覆写已有 SAF 文件时不截断，会残留旧文件尾部字节；优先显式 "wt"。
        context.contentResolver.openOutputStream(uri, "wt")
    } catch (_: IllegalArgumentException) {
        context.contentResolver.openOutputStream(uri)
    } catch (_: UnsupportedOperationException) {
        context.contentResolver.openOutputStream(uri)
    }

    fun writeToDirectory(context: Context, treeUri: Uri, data: FollowingSnapshotArchiveData) {
        val directory = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw FollowingSnapshotException(
                R.string.snapshot_following_export_destination_unavailable, "Could not open export directory",
            )
        val name = fileName(data.sourceUid, data.capturedAt)
        val document = directory.createFile(MIME_TYPE, name)
            ?: throw FollowingSnapshotException(
                R.string.snapshot_following_export_destination_unavailable, "Could not create $name",
            )
        try {
            write(context, document.uri, data)
        } catch (error: Exception) {
            runCatching(document::delete).onFailure(error::addSuppressed)
            throw error
        }
    }

    fun write(output: OutputStream, data: FollowingSnapshotArchiveData) {
        ZipOutputStream(output.buffered()).use { zip ->
            val entry = ZipEntry(ENTRY_NAME)
            zip.putNextEntry(entry)
            val writer = zip.bufferedWriter(Charsets.UTF_8)
            gson.toJson(Manifest(VERSION, data.sourceUid, data.capturedAt, data.snapshot), writer)
            writer.flush()
            zip.closeEntry()
            if (entry.size > MAX_ENTRY_BYTES) {
                throw FollowingSnapshotException(
                    R.string.snapshot_following_export_file_too_large, "Following snapshot exceeds the archive size limit",
                )
            }
        }
    }

    private fun validAuthors(authors: List<FollowingSnapshotAuthor?>?): Boolean {
        if (authors == null) return true
        val ids = HashSet<Long>(authors.size)
        return authors.all { author ->
            author != null && author.id > 0 && Objects.nonNull(author.name) && ids.add(author.id)
        }
    }

    @Keep
    private data class Manifest(
        val version: Int,
        val sourceUid: Long,
        val capturedAt: Long,
        val snapshot: FollowingSnapshot?,
    )
}
