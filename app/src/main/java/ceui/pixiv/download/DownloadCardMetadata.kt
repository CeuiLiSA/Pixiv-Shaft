package ceui.pixiv.download

import android.util.LruCache
import androidx.annotation.Keep
import ceui.pixiv.api.model.ObjectType
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

/** Fields used to bind a completed download card. Full work models are loaded for actions that need them. */
internal data class DownloadCardMetadata(
    val title: String?,
    val authorName: String?,
    val authorId: Long,
    val coverUrl: String?,
    val isUgoira: Boolean,
)

internal class DownloadCardMetadataCache {
    private val gson = Gson()

    // Exact JSON is the key so current revisions and legacy rows take the same path.
    private val cache = object : LruCache<String, DownloadCardMetadata>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: DownloadCardMetadata): Int =
            (
                key.length + (value.title?.length ?: 0) + (value.authorName?.length ?: 0) +
                    (value.coverUrl?.length ?: 0)
                ) * 2 + 256
    }

    fun read(json: String): DownloadCardMetadata? {
        cache.get(json)?.let { return it }
        val fields = runCatching { gson.fromJson(json, Fields::class.java) }.getOrNull() ?: return null
        val cover = fields.imageUrls
        val card = DownloadCardMetadata(
            title = fields.title,
            authorName = fields.user?.name,
            authorId = fields.user?.id ?: 0,
            coverUrl = cover?.let { it.squareMedium ?: it.medium ?: it.large },
            isUgoira = fields.type == ObjectType.GIF,
        )
        if (json.length <= 32 * 1024) cache.put(json, card)
        return card
    }

    @Keep
    private class Fields(
        val title: String?,
        val user: User?,
        val type: String?,
        @SerializedName("image_urls") val imageUrls: Cover?,
    )

    @Keep
    private class User(val id: Long, val name: String?)

    @Keep
    private class Cover(
        @SerializedName("square_medium") val squareMedium: String?,
        val medium: String?,
        val large: String?,
    )
}
