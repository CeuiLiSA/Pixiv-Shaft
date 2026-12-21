package ceui.pixiv.download.config

import ceui.lisa.R
import ceui.lisa.activities.Shaft
import com.hjq.toast.Toaster
import com.tencent.mmkv.MMKV
import timber.log.Timber
import java.util.Collections

/**
 * MMKV-backed persistence for [DownloadConfig].
 *
 * First launch:
 *   [load] sees no stored value → returns `LoadResult.FirstRun(fallback())` without
 *   saving. Callers decide when to persist (usually after the user finishes the
 *   initial setup screen) by calling [save].
 *
 * Corrupt payload:
 *   [load] returns `LoadResult.Corrupt(fallback(), cause)` and does NOT overwrite
 *   the bad payload. UI can surface this and offer repair / re-import so the
 *   user doesn't silently lose their config to a schema bug.
 *
 * Normal path:
 *   [load] returns `LoadResult.Ok(config)`.
 *
 * Caching:
 *   A successful [LoadResult.Ok] is cached per store instance so hot paths
 *   (path rendering on the main thread) do not re-decode MMKV and re-parse
 *   JSON on every call. [save] / [update] / [reset] keep the cache in sync.
 *   [LoadResult.FirstRun] is never cached because its fallback depends on
 *   current legacy settings; [LoadResult.Corrupt] (including MMKV not
 *   initialised yet) is never cached so a later read can recover. Cached
 *   configs get an unmodifiable copy of [DownloadConfig.perBucket], so callers
 *   cannot mutate the shared snapshot through the map reference.
 *
 *   The cache is per store instance and never shared by mmkvId: production
 *   keeps one store per mmkvId for the process (through `DownloadsRegistry.store`);
 *   a new instance only observes persisted state, not unsaved cache held by
 *   another instance.
 */
class DownloadConfigStore(
    private val fallback: () -> DownloadConfig,
    mmkvId: String = DEFAULT_MMKV_ID,
) {

    private val store: MMKV by lazy { MMKV.mmkvWithID(mmkvId) }

    private val lock = Any()
    private var cached: LoadResult.Ok? = null

    sealed interface LoadResult {
        val config: DownloadConfig

        data class Ok(override val config: DownloadConfig) : LoadResult
        data class FirstRun(override val config: DownloadConfig) : LoadResult
        data class Corrupt(override val config: DownloadConfig, val cause: Throwable) : LoadResult
    }

    fun load(): LoadResult = synchronized(lock) {
        cached?.let { return it }
        val result = read()
        if (result is LoadResult.Ok) {
            cached = result
        }
        result
    }

    private fun read(): LoadResult {
        val raw = try {
            store.decodeString(KEY)
        } catch (t: Throwable) {
            // MMKV native error or not-yet-initialised — fall back without
            // claiming the stored payload is corrupt, since we never read it.
            Timber.e(t, "DownloadConfigStore.load: MMKV decodeString failed")
            return LoadResult.Corrupt(fallback(), t)
        } ?: return LoadResult.FirstRun(snapshot(fallback()))
        return try {
            LoadResult.Ok(snapshot(DownloadConfigJson.fromJson(raw)))
        } catch (t: Throwable) {
            LoadResult.Corrupt(fallback(), t)
        }
    }

    /** Convenience for callers that do not care about first-run / corrupt distinction. */
    fun loadOrFallback(): DownloadConfig = load().config

    fun save(config: DownloadConfig) {
        val failure = synchronized(lock) { persistLocked(snapshot(config)) }
        reportSaveFailure(failure)
    }

    /**
     * Applies [transform] to the current config and writes the result back
     * atomically. Returns the config that is actually persisted afterwards: if
     * the write fails, returns the previous config instead of the unpersisted
     * transform result.
     */
    fun update(transform: (DownloadConfig) -> DownloadConfig): DownloadConfig {
        val (result, failure) = synchronized(lock) {
            val previous = loadOrFallback()
            val next = snapshot(transform(previous))
            val error = persistLocked(next)
            if (error == null) next to null else previous to error
        }
        reportSaveFailure(failure)
        return result
    }

    fun reset() {
        synchronized(lock) {
            cached = null
            store.removeValueForKey(KEY)
        }
    }

    private fun persistLocked(snapshot: DownloadConfig): Throwable? =
        try {
            if (store.encode(KEY, DownloadConfigJson.toJson(snapshot))) {
                cached = LoadResult.Ok(snapshot)
                null
            } else {
                cached = null
                IllegalStateException("MMKV.encode returned false")
            }
        } catch (t: Throwable) {
            cached = null
            t
        }

    private fun reportSaveFailure(failure: Throwable?) {
        if (failure == null) return
        Timber.e(failure, "DownloadConfigStore.save failed")
        Toaster.show(
            Shaft.getContext().getString(
                R.string.download_settings_save_failed,
                failure.message ?: failure.javaClass.simpleName,
            )
        )
    }

    private fun snapshot(config: DownloadConfig): DownloadConfig =
        config.copy(perBucket = Collections.unmodifiableMap(LinkedHashMap(config.perBucket)))

    companion object {
        const val DEFAULT_MMKV_ID = "download_config_v1"
        private const val KEY = "config"
    }
}
