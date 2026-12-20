package ceui.pixiv.imageloader

import androidx.core.util.AtomicFile
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import com.google.gson.Gson
import java.io.File
import java.io.IOException
import timber.log.Timber

/** A sparse original-image file with independently written slice prefixes. */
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
            saved.takeIf { saved.representation.url == url && saved.offsets.isValid(total, file.length()) }
        }.getOrNull()
    }

    fun save(representation: StageStore.Manifest, offsets: ParallelRangeTransfer.Offsets) {
        if (offsets.receivedBytes(representation.total) == 0L) {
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
