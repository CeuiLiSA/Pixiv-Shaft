package ceui.pixiv.ui.pivision

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import ceui.pixiv.api.Client
import ceui.pixiv.api.ClientManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import timber.log.Timber

/**
 * Pixivision 原生特辑文章抓取与两级缓存仓库（Hilt 进程级单例）。
 *
 * 加速链路：
 * 1. 内存 [LruCache]（24 篇，30 分钟 TTL）：回看或旋转屏幕零等待；
 * 2. 磁盘 HTML 缓存（`cacheDir/pivision_articles/`，6 小时 TTL，上限 40 份）：二次进文章 ~15ms 离线直出；
 * 3. 网络层走 [Client.pivisionHttpClient]（自动复用直连 Cronet H3/ECH + 优选 Cloudflare 边缘 IP），
 *    仅拉取 ~50KB 纯 HTML，不加载任何第三方统计/广告/社交脚本与 1.4MB 封面壳。
 */
@Singleton
class PivisionArticleRepository @Inject constructor(
    @ApplicationContext private val appContext: Context,
) {

    private data class MemoryEntry(
        val detail: PivisionArticleDetail,
        val fetchedAtElapsedMs: Long,
    )

    private val memoryCache = LruCache<String, MemoryEntry>(MEMORY_CACHE_MAX_ENTRIES)
    private val cacheLock = Any()

    private val diskCacheDir: File by lazy {
        File(appContext.cacheDir, DISK_CACHE_DIR_NAME).apply { mkdirs() }
    }

    fun peekCached(rawUrl: String): PivisionArticleDetail? {
        val normalized = PivisionArticleParser.normalizeArticleUrl(rawUrl)
        synchronized(cacheLock) {
            val entry = memoryCache.get(normalized) ?: return null
            if (SystemClock.elapsedRealtime() - entry.fetchedAtElapsedMs > MEMORY_TTL_MS) {
                memoryCache.remove(normalized)
                return null
            }
            return entry.detail
        }
    }

    suspend fun loadArticle(
        rawUrl: String,
        forceRefresh: Boolean = false,
    ): PivisionArticleDetail = withContext(Dispatchers.IO) {
        val normalizedUrl = PivisionArticleParser.normalizeArticleUrl(rawUrl)
        if (!forceRefresh) {
            peekCached(normalizedUrl)?.let { return@withContext it }
            readFreshDiskHtml(normalizedUrl)?.let { cachedHtml ->
                val parsed = PivisionArticleParser.parse(cachedHtml, normalizedUrl)
                storeMemory(normalizedUrl, parsed)
                return@withContext parsed
            }
        }

        val html = fetchArticleHtml(normalizedUrl)
        val parsed = PivisionArticleParser.parse(html, normalizedUrl)
        storeMemory(normalizedUrl, parsed)
        writeDiskHtml(normalizedUrl, html)
        parsed
    }

    private fun fetchArticleHtml(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ClientManager.WEB_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", buildAcceptLanguageHeader())
            .get()
            .build()

        Client.pivisionHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} loading $url")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) {
                throw IOException("Empty HTML body for $url")
            }
            return body
        }
    }

    private fun buildAcceptLanguageHeader(): String {
        val locale = Locale.getDefault()
        val tag = locale.toLanguageTag().ifBlank { "zh-CN" }
        return "$tag,zh;q=0.9,ja;q=0.8,en;q=0.7"
    }

    private fun storeMemory(normalizedUrl: String, detail: PivisionArticleDetail) {
        val entry = MemoryEntry(detail = detail, fetchedAtElapsedMs = SystemClock.elapsedRealtime())
        synchronized(cacheLock) {
            memoryCache.put(normalizedUrl, entry)
            if (detail.canonicalUrl != normalizedUrl) {
                memoryCache.put(detail.canonicalUrl, entry)
            }
        }
    }

    private fun diskFileFor(normalizedUrl: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalizedUrl.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
        return File(diskCacheDir, "$hex.html")
    }

    private fun readFreshDiskHtml(normalizedUrl: String): String? = runCatching {
        val file = diskFileFor(normalizedUrl)
        if (!file.isFile) return null
        val ageMs = System.currentTimeMillis() - file.lastModified()
        if (ageMs < 0L || ageMs > DISK_TTL_MS) {
            file.delete()
            return null
        }
        file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.onFailure { err ->
        Timber.tag(TAG).w(err, "Failed to read cached pivision html")
    }.getOrNull()

    private fun writeDiskHtml(normalizedUrl: String, html: String) {
        runCatching {
            if (!diskCacheDir.exists()) diskCacheDir.mkdirs()
            val target = diskFileFor(normalizedUrl)
            val tmp = File(diskCacheDir, "${target.name}.${System.nanoTime()}.tmp")
            try {
                tmp.writeText(html, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(html, Charsets.UTF_8)
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            pruneDiskCacheIfNeeded()
        }.onFailure { err ->
            Timber.tag(TAG).w(err, "Failed to persist pivision html cache")
        }
    }

    private fun pruneDiskCacheIfNeeded() {
        val files = diskCacheDir.listFiles { f -> f.isFile && f.name.endsWith(".html") } ?: return
        if (files.size <= DISK_CACHE_MAX_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - DISK_CACHE_MAX_FILES)
            .forEach { it.delete() }
    }

    private companion object {
        const val TAG = "PivisionArticleRepo"
        const val MEMORY_CACHE_MAX_ENTRIES = 24
        const val MEMORY_TTL_MS = 30L * 60L * 1000L
        const val DISK_CACHE_DIR_NAME = "pivision_articles"
        const val DISK_CACHE_MAX_FILES = 40
        const val DISK_TTL_MS = 6L * 60L * 60L * 1000L
    }
}
