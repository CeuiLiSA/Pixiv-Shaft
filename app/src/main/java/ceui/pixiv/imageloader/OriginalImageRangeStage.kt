package ceui.pixiv.imageloader

import androidx.core.util.AtomicFile
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import com.google.gson.Gson
import java.io.File
import java.io.IOException
import timber.log.Timber

/** A sparse original-image file with two independently written prefixes. */
internal class OriginalImageRangeStage(directory: File, key: String) {
    private val rangeKey = "$key.ranges"
    val file = StageStore.partFile(directory, rangeKey)
    private val metadata = AtomicFile(StageStore.metaFile(directory, rangeKey))
    private val gson = Gson()

    data class Checkpoint(
        val representation: StageStore.Manifest,
        val offsets: ParallelRangeTransfer.Offsets,
    )

    fun read(url: String): Checkpoint? {
        if (!file.isFile) return null
        return runCatching {
            val saved = metadata.openRead().bufferedReader(Charsets.UTF_8).use { gson.fromJson(it, Checkpoint::class.java) }
                ?: return null
            val total = saved.representation.total
            val midpoint = total / 2
            val length = file.length()
            saved.takeIf {
                saved.representation.url == url && total >= 2 && length <= total &&
                    saved.offsets.headEnd in 0..minOf(midpoint, length) &&
                    saved.offsets.tailEnd in midpoint..total &&
                    (saved.offsets.tailEnd == midpoint || saved.offsets.tailEnd <= length) &&
                    (saved.offsets.headEnd > 0 || saved.offsets.tailEnd > midpoint)
            }
        }.getOrNull()
    }

    fun save(representation: StageStore.Manifest, offsets: ParallelRangeTransfer.Offsets) {
        if (offsets.headEnd == 0L && offsets.tailEnd == representation.total / 2) {
            clear()
            return
        }
        try {
            val output = metadata.startWrite()
            try {
                output.write(gson.toJson(Checkpoint(representation, offsets)).toByteArray(Charsets.UTF_8))
                metadata.finishWrite(output)
            } catch (failure: IOException) {
                metadata.failWrite(output)
                throw failure
            }
        } catch (failure: IOException) {
            Timber.w(failure, "[ResumableFetcher] could not save image range offsets")
        }
    }

    fun clear() {
        file.delete()
        metadata.delete()
    }
}
