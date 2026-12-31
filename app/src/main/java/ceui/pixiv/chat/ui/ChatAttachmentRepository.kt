package ceui.pixiv.chat.ui

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import ceui.pixiv.plaza.PlazaImage
import com.tencent.mmkv.MMKV
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Persists only lightweight display aspect-ratio strings (e.g. `"0.4500"` or `"0.5625,1.3333"`),
 * scoped per `(viewerUid, authorUid, messageRef)`. Zero image bytes, zero signed URLs.
 */
internal interface ChatAttachmentLayoutStore {
    fun readAspects(key: String): List<Float>?
    fun writeAspects(key: String, aspects: List<Float>)
}

internal class MmkvChatAttachmentLayoutStore : ChatAttachmentLayoutStore {
    private val mmkv: MMKV?
        get() = runCatching { MMKV.mmkvWithID(MMKV_ID) }.getOrNull()

    override fun readAspects(key: String): List<Float>? {
        val raw = mmkv?.decodeString(key) ?: return null
        return parseAspects(raw)
    }

    override fun writeAspects(key: String, aspects: List<Float>) {
        val store = mmkv ?: return
        val encoded = encodeAspects(aspects) ?: return
        if (store.decodeString(key) == encoded) return
        store.encode(key, encoded)
        pruneIfNeeded(store)
    }

    private fun pruneIfNeeded(store: MMKV) {
        val keys = store.allKeys() ?: return
        if (keys.size <= MAX_PERSISTED_ENTRIES) return
        // Drop oldest ~20% arbitrarily when cap exceeded; values are pure layout hints.
        val dropCount = keys.size - (MAX_PERSISTED_ENTRIES * 4 / 5)
        for (i in 0 until dropCount) {
            store.removeValueForKey(keys[i])
        }
    }

    companion object {
        private const val MMKV_ID = "chat_attachment_layouts_v1"
        private const val MAX_PERSISTED_ENTRIES = 500

        internal fun encodeAspects(aspects: List<Float>): String? {
            if (aspects.isEmpty()) return null
            val valid = aspects.take(9).map { r ->
                if (r.isFinite() && r > 0.05f && r < 20f) r else 1f
            }
            return valid.joinToString(",") { String.format(Locale.US, "%.4f", it) }
        }

        internal fun parseAspects(raw: String): List<Float>? {
            if (raw.isBlank()) return null
            val parsed = raw.split(',').mapNotNull { token ->
                token.trim().toFloatOrNull()?.takeIf { it.isFinite() && it > 0.05f && it < 20f }
            }
            return parsed.takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * Process-wide Hilt singleton cache for chat image attachments:
 * 1. **RAM photo cache** (per `(viewerUid, authorUid, messageRef)`, expires 60s before COS URL expiry,
 *    auto-cleared on account switch): eliminates re-fetching & flicker on RecyclerView recycle or room re-entry.
 * 2. **Cancellation-isolated single-flight deduplication**: shared fetches run on a repository-owned
 *    `SupervisorJob` scope so cancelling one scrolled-away ViewHolder never cancels another waiter.
 * 3. **Persistent aspect-ratio layout cache** (MMKV, 0.01ms synchronous read, async IO write): preserves
 *    EXIF-corrected display proportions across cold restarts so placeholders render at exact final dimensions.
 */
@Singleton
class ChatAttachmentRepository internal constructor(
    private val layoutStore: ChatAttachmentLayoutStore,
    private val fetcher: suspend (authorUid: Long, messageRef: String) -> List<PlazaImage>,
    private val nowMs: () -> Long,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    @Inject
    constructor() : this(
        layoutStore = MmkvChatAttachmentLayoutStore(),
        fetcher = ChatImageViewer::images,
        nowMs = System::currentTimeMillis,
        ioDispatcher = Dispatchers.IO,
    )

    private data class PhotoCacheEntry(
        val photos: List<PlazaImage>,
        val expiresAtMs: Long,
    )

    private data class AspectCacheEntry(
        val aspects: List<Float>,
        val decodedVerified: Boolean,
    )

    private val repoScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()
    private var activeViewerUid: Long = 0L
    private val photoCache = object : LinkedHashMap<String, PhotoCacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PhotoCacheEntry>?): Boolean =
            size > MAX_MEMORY_PHOTO_ENTRIES
    }
    private val aspectCache = object : LinkedHashMap<String, AspectCacheEntry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AspectCacheEntry>?): Boolean =
            size > MAX_MEMORY_ASPECT_ENTRIES
    }
    private val inFlight = HashMap<String, Deferred<List<PlazaImage>>>()

    private fun cacheKey(viewerUid: Long, authorUid: Long, messageRef: String): String =
        "$viewerUid:$authorUid:$messageRef"

    private fun ensureViewerLocked(viewerUid: Long) {
        if (viewerUid > 0L && activeViewerUid != 0L && activeViewerUid != viewerUid) {
            photoCache.clear()
            aspectCache.clear()
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
        }
        if (viewerUid > 0L) activeViewerUid = viewerUid
    }

    /** Synchronous RAM hit for unexpired photos — lets `bind()` skip placeholder on recycle. */
    fun peekPhotos(viewerUid: Long, authorUid: Long, messageRef: String): List<PlazaImage>? {
        if (viewerUid <= 0L || authorUid <= 0L || messageRef.isBlank()) return null
        val key = cacheKey(viewerUid, authorUid, messageRef)
        val now = nowMs()
        synchronized(lock) {
            ensureViewerLocked(viewerUid)
            val entry = photoCache[key] ?: return null
            if (entry.expiresAtMs - EXPIRY_MARGIN_MS <= now) {
                photoCache.remove(key)
                return null
            }
            return entry.photos
        }
    }

    /**
     * Synchronous 0.01ms aspect lookup (RAM -> MMKV): lets `bind()` pre-measure the exact
     * photo count and height before the signed URL request even completes.
     */
    fun peekAspects(viewerUid: Long, authorUid: Long, messageRef: String): List<Float>? {
        if (viewerUid <= 0L || authorUid <= 0L || messageRef.isBlank()) return null
        val key = cacheKey(viewerUid, authorUid, messageRef)
        synchronized(lock) {
            ensureViewerLocked(viewerUid)
            aspectCache[key]?.let { return it.aspects }
        }
        val persisted = layoutStore.readAspects(key) ?: return null
        synchronized(lock) {
            if (activeViewerUid == 0L || activeViewerUid == viewerUid) {
                aspectCache[key] = AspectCacheEntry(persisted, decodedVerified = false)
            }
        }
        return persisted
    }

    /**
     * Loads attachment metadata with cancellation-isolated single-flight deduplication.
     * Preserves any previously learned EXIF-corrected aspect ratios even when signed URLs refresh.
     */
    suspend fun loadPhotos(
        viewerUid: Long,
        authorUid: Long,
        messageRef: String,
        forceRefresh: Boolean = false,
    ): List<PlazaImage> {
        if (viewerUid <= 0L || authorUid <= 0L || messageRef.isBlank()) return emptyList()
        if (!forceRefresh) {
            peekPhotos(viewerUid, authorUid, messageRef)?.let { return it }
        }

        val key = cacheKey(viewerUid, authorUid, messageRef)
        val deferred: Deferred<List<PlazaImage>> = synchronized(lock) {
            ensureViewerLocked(viewerUid)
            if (forceRefresh) {
                photoCache.remove(key)
            }
            inFlight[key] ?: repoScope.async {
                fetchAndStore(key, viewerUid, authorUid, messageRef)
            }.also { created ->
                inFlight[key] = created
                created.invokeOnCompletion {
                    synchronized(lock) {
                        if (inFlight[key] === created) inFlight.remove(key)
                    }
                }
            }
        }
        return deferred.await()
    }

    private suspend fun fetchAndStore(
        key: String,
        viewerUid: Long,
        authorUid: Long,
        messageRef: String,
    ): List<PlazaImage> {
        val loaded = fetcher(authorUid, messageRef).take(9)
        if (loaded.isEmpty()) return loaded

        val expiry = loaded.minOf { it.previewResource?.expiresAt ?: it.expiresAt }
        val serverAspects = loaded.map { p ->
            if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else 1f
        }
        val aspectsToPersist: List<Float>?
        synchronized(lock) {
            if (activeViewerUid == viewerUid) {
                photoCache[key] = PhotoCacheEntry(loaded, expiry)
                val existing = aspectCache[key]
                if (existing != null && existing.aspects.size == serverAspects.size && existing.decodedVerified) {
                    aspectsToPersist = null
                } else {
                    aspectCache[key] = AspectCacheEntry(serverAspects, decodedVerified = false)
                    aspectsToPersist = serverAspects
                }
            } else {
                aspectsToPersist = null
            }
        }
        if (aspectsToPersist != null) {
            layoutStore.writeAspects(key, aspectsToPersist)
        }
        return loaded
    }

    /**
     * Records the true EXIF-corrected aspect ratio decoded by Glide so rotated camera photos
     * never bounce between encoded and displayed orientation on future binds or URL refreshes.
     * Updates RAM synchronously and persists to MMKV off the main thread.
     */
    fun recordDecodedAspect(
        viewerUid: Long,
        authorUid: Long,
        messageRef: String,
        index: Int,
        totalCount: Int,
        decodedAspect: Float,
    ) {
        if (viewerUid <= 0L || authorUid <= 0L || messageRef.isBlank()) return
        if (!decodedAspect.isFinite() || decodedAspect <= 0.05f || decodedAspect >= 20f) return
        if (index !in 0 until totalCount) return

        val key = cacheKey(viewerUid, authorUid, messageRef)
        val cachedEntry = synchronized(lock) {
            ensureViewerLocked(viewerUid)
            aspectCache[key]
        }
        val persistedBase = if (cachedEntry == null) layoutStore.readAspects(key) else null

        val updated: List<Float>
        synchronized(lock) {
            ensureViewerLocked(viewerUid)
            val current = aspectCache[key]
            val baseList = (current?.aspects ?: persistedBase)
                ?.takeIf { it.size == totalCount }
                ?.toMutableList()
                ?: MutableList(totalCount) { 1f }
            if (current != null && current.decodedVerified && abs(decodedAspect / baseList[index] - 1f) <= 0.02f) {
                return
            }
            baseList[index] = decodedAspect
            updated = baseList
            aspectCache[key] = AspectCacheEntry(updated, decodedVerified = true)
        }
        repoScope.launch {
            layoutStore.writeAspects(key, updated)
        }
    }

    /**
     * Seeds EXIF-corrected local display proportions right as the user uploads photos so their
     * newly-sent message renders at the exact final dimensions on Frame 0 before mediaAPI returns.
     */
    fun seedUploadedAspects(
        viewerUid: Long,
        messageRef: String,
        aspects: List<Float>,
    ) {
        if (viewerUid <= 0L || messageRef.isBlank() || aspects.isEmpty()) return
        val normalized = aspects.take(9).map { r ->
            if (r.isFinite() && r > 0.05f && r < 20f) r else 1f
        }
        val key = cacheKey(viewerUid, viewerUid, messageRef)
        synchronized(lock) {
            ensureViewerLocked(viewerUid)
            aspectCache[key] = AspectCacheEntry(normalized, decodedVerified = true)
        }
        repoScope.launch {
            layoutStore.writeAspects(key, normalized)
        }
    }

    /** Fire-and-forget room prefetch; swallows non-cancellation failures silently. */
    suspend fun prefetch(viewerUid: Long, authorUid: Long, messageRef: String) {
        if (peekPhotos(viewerUid, authorUid, messageRef) != null) return
        try {
            loadPhotos(viewerUid, authorUid, messageRef)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Prefetch is best-effort; visible ViewHolders have their own retry path.
        }
    }

    companion object {
        private const val MAX_MEMORY_PHOTO_ENTRIES = 120
        private const val MAX_MEMORY_ASPECT_ENTRIES = 400
        private const val EXPIRY_MARGIN_MS = 60_000L

        /**
         * Reads display-oriented aspect ratio (`width / height` after EXIF rotation) from a local
         * content/file URI without decoding pixel buffers. EXIF failures degrade gracefully to
         * unrotated bounds instead of discarding valid image dimensions.
         */
        suspend fun readDisplayAspect(resolver: ContentResolver, uri: Uri): Float? =
            withContext(Dispatchers.IO) {
                val (rawW, rawH) = runCatching {
                    val opts = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                        inScaled = false
                    }
                    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    opts.outWidth to opts.outHeight
                }.getOrNull() ?: return@withContext null
                if (rawW <= 0 || rawH <= 0) return@withContext null

                val orientation = runCatching {
                    resolver.openInputStream(uri)?.use { input ->
                        ExifInterface(input).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL,
                        )
                    }
                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

                val rotated = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                    orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                    orientation == ExifInterface.ORIENTATION_TRANSVERSE
                val w = if (rotated) rawH else rawW
                val h = if (rotated) rawW else rawH
                w.toFloat() / h.toFloat()
            }
    }
}
