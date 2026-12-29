package ceui.pixiv.sticker

import android.app.Application
import ceui.pixiv.shaftapi.MediaHttpTransport
import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

sealed interface StickerState {
    data object Idle : StickerState
    data class Loading(val phase: String = "catalog", val bytes: Long = 0, val total: Long = 0) : StickerState
    data class Ready(val data: StickerStore.Ready) : StickerState
    data class Failed(val error: Exception) : StickerState
}

/**
 * Process-wide sticker manager with independent on-demand channels per remote source.
 *
 * - [StickerSource.SHAFT_CHAN]: first-party pack on `dl.pixshaft.com` (~3.9 MiB), stored under
 *   `noBackupFilesDir/stickers/sources/shaft-chan`.
 * - [StickerSource.WEAVER]: legacy emoji/animation packs on `api.pixshaft.com` + GitHub Release
 *   (~134 MiB), kept at the original `noBackupFilesDir/stickers` root so existing installs reuse
 *   every verified ZIP without re-downloading.
 *
 * 进程级服务，由 Hilt 以 @Singleton 构造并经
 * [ceui.pixiv.services.ServicesProvider.stickerRepository] 取用（不是 Kotlin `object`，
 * 见 ServicesProvider 的注释）。构造函数只存 [app]：磁盘目录、OkHttpClient 和 Gson 全部
 * `by lazy`，冷启动零开销，仅在用户实际打开对应 Tab 或展示该来源贴纸时才按需下载。
 */
@Singleton
class StickerRepository @Inject constructor(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson by lazy { Gson() }
    private val loggedLocalGenerations = ConcurrentHashMap<String, String>()

    private val api by lazy { MediaHttpTransport.apiClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).build() }
    private val storage by lazy { StickerDownloadSource.client(MediaHttpTransport.storageClient) }
    private val cdnStorage by lazy { StickerDownloadSource.cdnClient(MediaHttpTransport.storageClient) }

    private val channels: Map<StickerSource, SourceChannel> = mapOf(
        StickerSource.SHAFT_CHAN to SourceChannel(
            source = StickerSource.SHAFT_CHAN,
            storeProvider = {
                StickerStore(
                    root = File(app.noBackupFilesDir, "stickers/sources/shaft-chan"),
                    event = { event -> StickerLog.i("[shaft-chan] %s", event) },
                    source = StickerSource.SHAFT_CHAN,
                )
            },
            fetchCatalog = ::fetchShaftChanCatalog,
            probeRemoteCatalog = ::probeShaftChanCatalog,
            download = { pkg, dest, progress ->
                downloadArchive(cdnStorage, StickerDownloadSource.cdnUrl(pkg), pkg, dest, progress)
            },
        ),
        StickerSource.WEAVER to SourceChannel(
            source = StickerSource.WEAVER,
            storeProvider = {
                StickerStore(
                    root = File(app.noBackupFilesDir, "stickers"),
                    event = { event -> StickerLog.i(event) },
                    source = StickerSource.WEAVER,
                )
            },
            fetchCatalog = ::fetchWeaverCatalog,
            probeRemoteCatalog = ::probeWeaverCatalog,
            download = { pkg, dest, progress ->
                downloadArchive(storage, StickerDownloadSource.url(pkg), pkg, dest, progress)
            },
        ),
    )

    fun state(source: StickerSource): StateFlow<StickerState> = channels.getValue(source).state

    /** Legacy alias for Weaver source state. */
    val state: StateFlow<StickerState> get() = state(StickerSource.WEAVER)

    /**
     * Cold-start warm-up: publish any already-installed source from disk, and leave uninstalled
     * sources untouched (zero metadata requests, zero ZIP downloads).
     */
    fun warmUp() {
        channels.values.forEach { it.warmUp() }
    }

    fun prepare(source: StickerSource = StickerSource.WEAVER, recheck: Boolean = false) {
        channels.getValue(source).prepare(recheck)
    }

    /** Called on Glide's IO thread. Failure changes that source's gate; never starts a URL request. */
    fun localFile(model: LocalSticker): File {
        val source = StickerCatalog.sourceFor(model.stickerId)
        return channels.getValue(source).localFile(model)
    }

    private inner class SourceChannel(
        private val source: StickerSource,
        storeProvider: () -> StickerStore,
        private val fetchCatalog: (saved: StickerCatalog?) -> StickerCatalog,
        private val probeRemoteCatalog: (current: StickerCatalog) -> StickerCatalog?,
        private val download: (StickerPackage, File, (Long) -> Unit) -> Unit,
    ) {
        private val mutableState = MutableStateFlow<StickerState>(StickerState.Idle)
        val state: StateFlow<StickerState> = mutableState.asStateFlow()
        private val store by lazy(storeProvider)
        private var job: Job? = null
        private var warmJob: Job? = null

        @Volatile
        private var versionChecked = false

        @Synchronized
        fun warmUp() {
            if (job?.isActive == true || warmJob?.isActive == true || state.value !is StickerState.Idle) {
                StickerLog.d("warm_up_skipped source=%s state=%s", source, state.value.javaClass.simpleName)
                return
            }
            StickerLog.i("warm_up_start source=%s", source)
            warmJob = scope.launch {
                val coroutine = currentCoroutineContext()
                val ready = try {
                    store.reopen { coroutine.ensureActive() }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    StickerLog.w(error, "warm_up_failed source=%s", source)
                    null
                }
                if (ready == null) {
                    StickerLog.i("warm_up_idle source=%s installed=false", source)
                    return@launch
                }
                if (mutableState.compareAndSet(StickerState.Idle, StickerState.Ready(ready))) {
                    StickerLog.i(
                        "warm_up_ready source=%s generation=%s verified_files=%d",
                        source,
                        ready.generation,
                        ready.inventory.size,
                    )
                }
            }
        }

        @Synchronized
        fun prepare(recheck: Boolean = false) {
            if (job?.isActive == true || (!recheck && state.value is StickerState.Ready)) {
                StickerLog.d(
                    "prepare_join source=%s recheck=%s state=%s",
                    source,
                    recheck,
                    state.value.javaClass.simpleName,
                )
                return
            }
            warmJob?.cancel()
            StickerLog.i("prepare_start source=%s recheck=%s previous=%s", source, recheck, state.value.javaClass.simpleName)
            val previous = (state.value as? StickerState.Ready)?.data
            if (previous == null) mutableState.value = StickerState.Loading()
            job = scope.launch {
                try {
                    var prefetchedCatalog: StickerCatalog? = null
                    if (previous != null && store.isUnchanged(previous)) {
                        if (versionChecked) {
                            StickerLog.i(
                                "gate_reused source=%s generation=%s verified_files=%d",
                                source,
                                previous.generation,
                                previous.inventory.size,
                            )
                            mutableState.value = StickerState.Ready(previous)
                            return@launch
                        }
                        val probed = probeRemoteCatalog(previous.catalog)
                        if (probed == null) {
                            StickerLog.i(
                                "gate_reused source=%s generation=%s verified_files=%d",
                                source,
                                previous.generation,
                                previous.inventory.size,
                            )
                            mutableState.value = StickerState.Ready(previous)
                            return@launch
                        }
                        prefetchedCatalog = probed
                    }
                    if (previous != null) mutableState.value = StickerState.Loading()
                    val saved = try {
                        store.savedCatalog()
                    } catch (error: Exception) {
                        StickerLog.w(error, "Discarding invalid sticker catalog source=%s", source)
                        null
                    }
                    val catalog = prefetchedCatalog ?: try {
                        fetchCatalog(saved).also { versionChecked = true }
                    } catch (error: IOException) {
                        StickerLog.w(error, "offline_verify source=%s saved_catalog=%s", source, saved != null)
                        saved ?: throw error
                    }
                    val coroutine = currentCoroutineContext()
                    var lastProgressAt = 0L
                    var lastPhase = ""
                    val ready = store.prepare(
                        catalog = catalog,
                        download = download,
                        progress = { phase, bytes, total ->
                            mutableState.value = StickerState.Loading(phase, bytes, total)
                            if (phase != lastPhase || System.currentTimeMillis() - lastProgressAt >= 2000) {
                                StickerLog.i(
                                    "progress source=%s phase=%s bytes=%d total=%d percent=%d",
                                    source,
                                    phase,
                                    bytes,
                                    total,
                                    if (total == 0L) 0 else bytes * 100 / total,
                                )
                                lastPhase = phase
                                lastProgressAt = System.currentTimeMillis()
                            }
                        },
                        checkCancelled = { coroutine.ensureActive() },
                    )
                    mutableState.value = StickerState.Ready(ready)
                } catch (error: CancellationException) {
                    mutableState.value = StickerState.Idle
                    throw error
                } catch (error: Exception) {
                    StickerLog.e(error, "installation_failed source=%s state=%s", source, mutableState.value)
                    mutableState.value = StickerState.Failed(error)
                }
            }
        }

        fun markVersionChecked() {
            versionChecked = true
        }

        fun localFile(model: LocalSticker): File {
            val readyState = state.value as? StickerState.Ready ?: throw IOException("Stickers are not ready")
            val ready = readyState.data
            if (ready.generation != model.generation) throw IOException("Stale sticker image request")
            try {
                check(store.hasReadyMarker(model.generation)) { "Sticker generation is not ready" }
                val file = ready.file(model.stickerId, model.resourceSize)?.takeIf { it.isFile && it.length() > 0 }
                    ?: throw IOException("Local sticker is missing")
                val logKey = "${source.name}:${model.resourceSize}"
                if (loggedLocalGenerations.put(logKey, model.generation) != model.generation) {
                    StickerLog.i(
                        "local_resource_resolved source=LOCAL pack=%s resource_size=%d file=%s",
                        source,
                        model.resourceSize,
                        file.path,
                    )
                }
                return file
            } catch (error: Exception) {
                StickerLog.e(error, "local_file_failed source=%s sticker_id=%d generation=%s", source, model.stickerId, model.generation)
                mutableState.compareAndSet(readyState, StickerState.Failed(error))
                throw error
            }
        }
    }

    private fun fetchWeaverCatalog(saved: StickerCatalog?): StickerCatalog {
        val versions = gson.fromJson(weaverMetadata("stickers-version"), StickerVersions::class.java)
        StickerLog.i("versions latest=%s reuse_catalog=%s", versions.list, saved?.versions == versions)
        return if (saved?.versions == versions) {
            saved
        } else {
            StickerCatalog(
                versions,
                StickerCatalog.TYPES.associateWith { type ->
                    gson.fromJson(weaverMetadata("stickers?type=$type"), StickerPack::class.java)
                },
            )
        }
    }

    /** Returns updated catalog only when reachable AND remote versions differ; null means reuse disk. */
    private fun probeWeaverCatalog(current: StickerCatalog): StickerCatalog? = try {
        val versions = gson.fromJson(weaverMetadata("stickers-version"), StickerVersions::class.java)
        val superseded = versions != current.versions
        StickerLog.i("version_probe source=WEAVER superseded=%s latest=%s", superseded, versions.list)
        if (!superseded) {
            channels.getValue(StickerSource.WEAVER).markVersionChecked()
            null
        } else {
            StickerCatalog(
                versions,
                StickerCatalog.TYPES.associateWith { type ->
                    gson.fromJson(weaverMetadata("stickers?type=$type"), StickerPack::class.java)
                },
            ).also {
                it.validate(StickerSource.WEAVER)
                channels.getValue(StickerSource.WEAVER).markVersionChecked()
            }
        }
    } catch (error: Exception) {
        StickerLog.w(error, "version_probe_failed source=WEAVER")
        null
    }

    private fun fetchShaftChanCatalog(saved: StickerCatalog?): StickerCatalog {
        val raw = fetchBoundedText(cdnStorage, StickerCatalog.SHAFT_CHAN_CATALOG_URL, maxBytes = 1024 * 1024, label = "shaft-chan/catalog.json")
        val remote = gson.fromJson(raw, RemoteStickerCatalog::class.java)?.toStickerCatalog()
            ?: throw IOException("Empty Shaft-chan sticker catalog")
        val reuse = saved?.versions == remote.versions && saved.packages() == remote.packages()
        StickerLog.i("versions source=SHAFT_CHAN latest=%s reuse_catalog=%s", remote.versions.list, reuse)
        return if (reuse && saved != null) saved else remote
    }

    /** Returns updated catalog only when reachable AND remote version/package differs; null means reuse disk. */
    private fun probeShaftChanCatalog(current: StickerCatalog): StickerCatalog? = try {
        val raw = fetchBoundedText(cdnStorage, StickerCatalog.SHAFT_CHAN_CATALOG_URL, maxBytes = 1024 * 1024, label = "shaft-chan/catalog.json")
        val remote = gson.fromJson(raw, RemoteStickerCatalog::class.java)?.toStickerCatalog()
            ?: throw IOException("Empty Shaft-chan sticker catalog")
        channels.getValue(StickerSource.SHAFT_CHAN).markVersionChecked()
        val superseded = remote.versions != current.versions || remote.packages() != current.packages()
        StickerLog.i("version_probe source=SHAFT_CHAN superseded=%s latest=%s", superseded, remote.versions.list)
        if (superseded) remote else null
    } catch (error: Exception) {
        StickerLog.w(error, "version_probe_failed source=SHAFT_CHAN")
        null
    }

    private fun weaverMetadata(path: String): String = fetchBoundedText(
        client = api,
        url = "https://api.pixshaft.com/f/v1/$path",
        maxBytes = 8 * 1024 * 1024,
        label = path,
    )

    private fun fetchBoundedText(client: OkHttpClient, url: String, maxBytes: Int, label: String): String {
        StickerLog.i("metadata_start path=%s", label)
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Sticker metadata HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty sticker metadata")
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (output.size() + n > maxBytes) throw IOException("Sticker metadata too large")
                    output.write(buffer, 0, n)
                }
                StickerLog.i("metadata_complete path=%s bytes=%d", label, output.size())
                return output.toString("UTF-8")
            }
        }
    }

    private fun downloadArchive(
        client: OkHttpClient,
        url: String,
        pkg: StickerPackage,
        destination: File,
        progress: (Long) -> Unit,
    ) {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Sticker ZIP HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty sticker ZIP")
            if (body.contentLength() >= 0 && body.contentLength() != pkg.size) throw IOException("Sticker ZIP length mismatch")
            body.byteStream().use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytes = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        bytes += n
                        if (bytes > pkg.size) throw IOException("Sticker ZIP exceeds declared size")
                        output.write(buffer, 0, n)
                        progress(bytes)
                    }
                    output.fd.sync()
                    if (bytes != pkg.size) throw IOException("Incomplete sticker ZIP")
                }
            }
        }
    }
}
