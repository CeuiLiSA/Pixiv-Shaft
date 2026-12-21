package ceui.pixiv.imageloader

import android.content.Context
import ceui.lisa.activities.Shaft
import ceui.lisa.http.CloudflareIpv4Ranges
import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.ImageHostManager
import ceui.lisa.http.PixivHeaders
import ceui.lisa.utils.Params
import ceui.pixiv.cache.OriginalImageCacheManager
import ceui.pixiv.download.FreshConnectionFactory
import ceui.pixiv.download.HostThrottleMemory
import ceui.pixiv.download.ImageHeaderHedgeCall
import ceui.pixiv.download.ImageIntegrityValidator
import ceui.pixiv.download.LowSpeedPolicy
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/**
 * 原图断点续传加载器：基于原生 OkHttp 支持 Range 请求头与 .part 临时文件追加写入，
 * 完成后原子提交至原图专属缓存目录。
 */
class ResumableOkHttpFetcher internal constructor(
    private val clientProvider: () -> OkHttpClient,
    private val contextProvider: () -> Context,
    private val cacheDirProvider: () -> File,
    private val stagingDirProvider: () -> File,
    private val directConnectProvider: () -> Boolean,
    private val lowSpeedPolicy: LowSpeedPolicy,
    private val hostThrottleMemory: HostThrottleMemory,
) : ImageFetcher {

    constructor(
        clientProvider: () -> OkHttpClient = { (Shaft.getContext() as Shaft).imageLoadingOkHttpClient },
        contextProvider: () -> Context = { Shaft.getContext() },
        cacheDirProvider: () -> File = { OriginalImageCacheManager.getCacheDir(contextProvider()) },
        stagingDirProvider: () -> File = { OriginalImageCacheManager.getStagingDir(contextProvider()) },
        directConnectProvider: () -> Boolean = { Shaft.sSettings?.isDirectConnect == true },
    ) : this(
        clientProvider = clientProvider,
        contextProvider = contextProvider,
        cacheDirProvider = cacheDirProvider,
        stagingDirProvider = stagingDirProvider,
        directConnectProvider = directConnectProvider,
        lowSpeedPolicy = LowSpeedPolicy(),
        hostThrottleMemory = HostThrottleMemory(),
    )

    companion object : ImageFetcher {
        private val defaultInstance = ResumableOkHttpFetcher()

        override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File =
            defaultInstance.fetch(url, onProgress)

        override suspend fun fetchWithProgress(url: String, onProgress: (ImageFetcher.Progress) -> Unit): File =
            defaultInstance.fetchWithProgress(url, onProgress)

        override suspend fun fetchWithProgress(
            url: String,
            readPause: ImageReadPause?,
            onProgress: (ImageFetcher.Progress) -> Unit,
        ): File = defaultInstance.fetchWithProgress(url, readPause, onProgress)
    }

    override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File =
        fetchWithProgress(url) { onProgress(it.percent) }

    // 调用方是 ImageTaskRegistry.scope（Main.immediate）：从查缓存、读 .part / manifest 起就全在 IO 上做。
    override suspend fun fetchWithProgress(url: String, onProgress: (ImageFetcher.Progress) -> Unit): File =
        fetchWithProgress(url, null, onProgress)

    override suspend fun fetchWithProgress(
        url: String,
        readPause: ImageReadPause?,
        onProgress: (ImageFetcher.Progress) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val cacheDir = cacheDirProvider()
        val cached = OriginalImageCacheManager.find(cacheDir, url)
        if (cached != null) {
            Timber.d("[ResumableFetcher] cache hit url=${url.substringAfterLast('/')}")
            onProgress(ImageFetcher.Progress(99, cached.length(), cached.length()))
            return@withContext cached
        }

        val stagingDir = stagingDirProvider()
        if (!stagingDir.exists()) {
            stagingDir.mkdirs()
        }

        OriginalImageCacheManager.withStage(stagingDir, StageStore.keyForUrl(url)) {
            fetchToCache(url, cacheDir, stagingDir, readPause, onProgress, allowResume = true)
        }
    }

    private suspend fun fetchToCache(
        url: String,
        cacheDir: File,
        stagingDir: File,
        readPause: ImageReadPause?,
        onProgress: (ImageFetcher.Progress) -> Unit,
        allowResume: Boolean,
    ): File {
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        var existingLen = if (allowResume && partFile.isFile) partFile.length() else 0L
        var manifest = if (existingLen > 0) StageStore.readManifest(metaFile) else null

        if (manifest != null && manifest.total > 0 && existingLen > manifest.total) {
            Timber.w("[ResumableFetcher] stage overshoot existing=$existingLen total=${manifest.total}, reset")
            StageStore.clear(stagingDir, key)
            existingLen = 0L
            manifest = null
        }

        val networkUrl = ImageHostManager.rewrite(url)
        val pixivHeaders = PixivHeaders()

        val reqBuilder = Request.Builder()
            .url(networkUrl)
            .header(Params.MAP_KEY_SMALL, Params.IMAGE_REFERER)
            .header(Params.USER_AGENT, Params.PHONE_MODEL)
            .header("x-client-time", pixivHeaders.xClientTime)
            .header("x-client-hash", pixivHeaders.xClientHash)
            .tag(ImageReadPause::class.java, readPause)

        if (existingLen > 0) {
            reqBuilder.header("Range", "bytes=$existingLen-")
            reqBuilder.tag(CronetInterceptor.ImageEdgeAffinity::class.java, savedImageEdge(manifest?.imageEdgeIp))
            if (manifest != null && manifest.validator != null &&
                (
                    manifest.validatorType == StageStore.VALIDATOR_ETAG ||
                        manifest.validatorType == StageStore.VALIDATOR_LASTMOD
                    )
            ) {
                reqBuilder.header("If-Range", manifest.validator)
            }
        }

        val request = reqBuilder.build()
        val client = clientProvider()
        val rangeStage = OriginalImageRangeStage(stagingDir, key)
        val checkpoint = if (allowResume) rangeStage.read(url) else null
        if (checkpoint != null) {
            val resumed = resumeRanges(client, request, rangeStage, checkpoint, cacheDir, stagingDir, onProgress)
            if (resumed != null) return resumed
        }
        rangeStage.clear()

        val throttledHost = hostThrottleMemory.isThrottled(request.url.host)
        val initialClient = if (throttledHost) FreshConnectionFactory.of(client) else client
        val initialRequest = if (throttledHost) {
            FreshConnectionFactory.markFreshRequest(request.newBuilder()).build()
        } else {
            request
        }
        val call = if (allowResume && existingLen == 0L) {
            ImageHeaderHedgeCall(initialClient, initialRequest)
        } else {
            initialClient.newCall(initialRequest)
        }
        var response: Response? = null
        return try {
            response = runInterruptible {
                readPause?.awaitRunning(call)
                call.execute()
            }
            val responseRequest = response.request
            val imageEdgeIp = responseRequest.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip
            val parallel = if (allowResume && existingLen == 0L) {
                ParallelRangeTransfer.from(
                    client = client,
                    response = response,
                    allowEdgeJump = true,
                    directConnect = directConnectProvider(),
                    lowSpeedPolicy = lowSpeedPolicy,
                    hostThrottleMemory = hostThrottleMemory,
                )
            } else {
                null
            }
            if (parallel != null) {
                val scratch = rangeStage.file
                val representation = StageStore.buildManifest(
                    url,
                    response.header("ETag")?.takeUnless { it.startsWith("W/", ignoreCase = true) },
                    response.header("Last-Modified"),
                    parallel.total,
                ).copy(imageEdgeIp = imageEdgeIp)
                try {
                    parallel.write(call, response, scratch) { written, total ->
                        val percent = ((written * 100) / total).toInt().coerceIn(0, 99)
                        onProgress(ImageFetcher.Progress(percent, written, total))
                    }
                    val integrity = ImageIntegrityValidator.validateAndRepair(scratch, scratch.length())
                    if (!integrity.isValid) {
                        rangeStage.clear()
                        throw IOException("Image integrity check failed: ${integrity.reason}")
                    }
                    currentCoroutineContext().ensureActive()
                    Timber.d(
                        "[ResumableFetcher] parallel image complete bytes=%d rangeRequests=%d headerWaitMs=%d",
                        scratch.length(),
                        parallel.rangeRequestCount,
                        parallel.headerWaitMs,
                    )
                    return OriginalImageCacheManager.commit(cacheDir, stagingDir, url, scratch)
                } finally {
                    val offsets = parallel.offsets
                    if (scratch.isFile && offsets.headEnd > 0 && offsets.receivedBytes(parallel.total) == offsets.headEnd) {
                        try {
                            RandomAccessFile(scratch, "rw").use { it.setLength(offsets.headEnd) }
                            if (scratch.renameTo(partFile)) {
                                StageStore.writeManifest(metaFile, representation)
                            }
                        } catch (failure: IOException) {
                            Timber.d(failure, "[ResumableFetcher] could not preserve image prefix")
                        }
                    }
                    if (scratch.isFile) rangeStage.save(representation, offsets) else rangeStage.clear()
                    response.close()
                }
            }
            val code = response.code
            if (!response.isSuccessful && code != 416) {
                throw IOException("HTTP $code ${response.message}")
            }

            val body = response.body
            val contentLength = body?.contentLength() ?: -1L
            val contentRange = response.header("Content-Range")

            val decision = StageStore.decideWrite(code, contentRange, contentLength, existingLen)
            Timber.d(
                "[ResumableFetcher] url=${url.substringAfterLast('/')} code=$code mode=${decision.mode} start=${decision.startOffset} total=${decision.total}"
            )

            var fullResponseBytes = -1L
            when (decision.mode) {
                StageStore.WriteMode.ABORT -> {
                    StageStore.clear(stagingDir, key)
                    throw IOException("Resume aborted (code=$code), restart fresh")
                }

                StageStore.WriteMode.ALREADY_COMPLETE -> {
                    onProgress(ImageFetcher.Progress(99, existingLen, decision.total))
                }

                StageStore.WriteMode.FRESH, StageStore.WriteMode.APPEND -> {
                    val responseBody = body ?: throw IOException("Empty response body")
                    StageStore.writeManifest(
                        metaFile,
                        StageStore.buildManifest(
                            url,
                            response.header("ETag"),
                            response.header("Last-Modified"),
                            decision.total
                        ).copy(imageEdgeIp = imageEdgeIp)
                    )

                    val append = decision.mode == StageStore.WriteMode.APPEND
                    var written = if (append) decision.startOffset else 0L
                    val total = decision.total
                    val progressLock = Any()
                    var effectiveTotal = if (total > 0) total else -1L
                    var lastReportedPercent = -1
                    var lastReportedBytes = written

                    // Keep the byte count, total and callback ordered across the reader and probe.
                    fun reportProgress(force: Boolean = false) {
                        val percent = if (effectiveTotal > 0) ((written * 100) / effectiveTotal).toInt().coerceIn(0, 99) else 0
                        if (force || percent != lastReportedPercent || written - lastReportedBytes >= 64 * 1024) {
                            lastReportedPercent = percent
                            lastReportedBytes = written
                            onProgress(ImageFetcher.Progress(percent, written, effectiveTotal))
                        }
                    }
                    reportProgress()

                    coroutineScope {
                        val probeJob = if (total <= 0) {
                            launch(Dispatchers.IO) {
                                probeTotalBytes(client, responseRequest)?.let { probed ->
                                    synchronized(progressLock) {
                                        effectiveTotal = probed
                                        reportProgress(force = true)
                                    }
                                }
                            }
                        } else {
                            null
                        }
                        try {
                            runInterruptible {
                                val rawInput = responseBody.byteStream()
                                val input = if (responseBody !is CronetInterceptor.StreamingImageBody && readPause != null) {
                                    readPause.gate(rawInput, call)
                                } else {
                                    rawInput
                                }
                                input.use { inputStream ->
                                    FileOutputStream(partFile, append).use { outputStream ->
                                        val buffer = ByteArray(16384)
                                        while (true) {
                                            val bytesRead = inputStream.read(buffer)
                                            if (bytesRead == -1) break
                                            outputStream.write(buffer, 0, bytesRead)
                                            synchronized(progressLock) {
                                                written += bytesRead
                                                reportProgress()
                                            }
                                        }
                                        outputStream.flush()
                                    }
                                }
                            }
                        } finally {
                            probeJob?.cancel()
                        }
                    }
                    if (written != lastReportedBytes) {
                        reportProgress(force = true)
                    }

                    if (decision.total >= 0) {
                        val stagedLen = partFile.length()
                        if (stagedLen != decision.total) {
                            StageStore.clear(stagingDir, key)
                            throw IOException("Stage length mismatch: stagedLen=$stagedLen != expected=${decision.total}")
                        }
                    }

                    if (!append) fullResponseBytes = written
                }
            }

            response.close()
            val integrity = ImageIntegrityValidator.validateAndRepair(partFile, fullResponseBytes)
            currentCoroutineContext().ensureActive()
            if (!integrity.isValid) {
                StageStore.clear(stagingDir, key)
                if (integrity.needsFreshDownload && allowResume) {
                    return fetchToCache(url, cacheDir, stagingDir, readPause, onProgress, allowResume = false)
                }
                throw IOException("Image integrity check failed: ${integrity.reason}")
            }
            if (integrity.repaired) {
                Timber.tag("ImageIntegrity").i("[ResumableFetcher] ${integrity.reason}")
            }
            OriginalImageCacheManager.commit(cacheDir, stagingDir, url, partFile)
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } finally {
            response?.close()
        }
    }

    private suspend fun resumeRanges(
        client: OkHttpClient,
        request: Request,
        stage: OriginalImageRangeStage,
        saved: OriginalImageRangeStage.Checkpoint,
        cacheDir: File,
        stagingDir: File,
        onProgress: (ImageFetcher.Progress) -> Unit,
    ): File? {
        val representation = saved.representation
        val transfer = ParallelRangeTransfer(
            client = client,
            total = representation.total,
            headerWaitMs = 0,
            etag = representation.validator.takeIf { representation.validatorType == StageStore.VALIDATOR_ETAG },
            tailStartDelayMs = 0,
            lastModified = representation.validator.takeIf { representation.validatorType == StageStore.VALIDATOR_LASTMOD },
            acceptRangesBytes = true,
            lowSpeedPolicy = lowSpeedPolicy,
            hostThrottleMemory = hostThrottleMemory,
        )
        try {
            val pinnedRequest = request.newBuilder()
                .tag(CronetInterceptor.ImageEdgeAffinity::class.java, savedImageEdge(representation.imageEdgeIp))
                .build()
            transfer.resume(pinnedRequest, stage.file, saved.offsets) { written, total ->
                val percent = ((written * 100) / total).toInt().coerceIn(0, 99)
                onProgress(ImageFetcher.Progress(percent, written, total))
            }
            val integrity = ImageIntegrityValidator.validateAndRepair(stage.file, representation.total)
            currentCoroutineContext().ensureActive()
            if (!integrity.isValid) {
                stage.clear()
                return null
            }
            return OriginalImageCacheManager.commit(cacheDir, stagingDir, representation.url, stage.file)
        } catch (rejected: ParallelRangeTransfer.InvalidImageRange) {
            currentCoroutineContext().ensureActive()
            Timber.d(rejected, "[ResumableFetcher] saved ranges no longer match the response")
            stage.clear()
            return null
        } finally {
            if (stage.file.isFile) stage.save(representation, transfer.offsets) else stage.clear()
        }
    }

    private fun savedImageEdge(ip: String?): CronetInterceptor.ImageEdgeAffinity? =
        ip?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4)?.let { CronetInterceptor.ImageEdgeAffinity(it) }

    private suspend fun probeTotalBytes(client: OkHttpClient, originalRequest: Request): Long? {
        val probeRequest = originalRequest.newBuilder()
            .header("Range", "bytes=0-0")
            .removeHeader("If-Range")
            .build()
        val call = client.newCall(probeRequest)
        return try {
            runInterruptible {
                probeRequest.tag(ImageReadPause::class.java)?.awaitRunning(call)
                call.execute().use { resp ->
                    if (resp.code != 206) {
                        Timber.d("[ResumableFetcher] size probe ignored (HTTP %d)", resp.code)
                        return@runInterruptible null
                    }
                    val total = StageStore.parseContentRange(resp.header("Content-Range"))?.total ?: -1L
                    if (total > 0) {
                        Timber.d("[ResumableFetcher] size probe total=%d", total)
                        total
                    } else {
                        null
                    }
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (e: IOException) {
            Timber.d(e, "[ResumableFetcher] size probe failed")
            null
        }
    }
}
