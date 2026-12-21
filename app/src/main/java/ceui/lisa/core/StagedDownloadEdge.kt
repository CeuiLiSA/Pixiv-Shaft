package ceui.lisa.core

import ceui.lisa.http.CfPreferredEdgeStore
import ceui.lisa.http.CloudflareIpv4Ranges
import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity
import ceui.pixiv.download.FreshConnectionFactory
import ceui.pixiv.download.HostThrottleMemory
import ceui.pixiv.download.LowSpeedMonitor
import ceui.pixiv.download.LowSpeedPolicy
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import ceui.pixiv.imageloader.OriginalImageRangeStage
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BiConsumer
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/**
 * Routing, Range-slicing, and low-speed fresh-connection recovery state for one staged download.
 *
 * Works across both Cloudflare direct multi-edge mode (Cronet edge jumping + Range slices) and
 * standard HTTP/1.1 hosts (Pixiv official Fastly, mirrors like i.pixiv.re/cat/nl, custom proxies,
 * and non-direct proxy paths).
 */
internal class StagedDownloadEdge @JvmOverloads constructor(
    private val client: Call.Factory,
    private val directConnect: Boolean = true,
    val isCloudflareEdge: Boolean = true,
    private val maxSlices: Int = 4,
    private val hostThrottleMemory: HostThrottleMemory? = null,
    private val lowSpeedPolicy: LowSpeedPolicy = LowSpeedPolicy(),
) {
    private val freshClient: Call.Factory by lazy { FreshConnectionFactory.of(client) }
    private var previousResponse: Response? = null
    private var originalCall: Call? = null

    fun startSlices(
        response: Response,
        url: String,
        stageFile: File,
        metaFile: File,
        progress: BiConsumer<Long, Long>,
    ): Long {
        val call = originalCall ?: return -1L
        val ip = responseIp(response)
        val acceptRanges = response.header("Accept-Ranges")
        if (acceptRanges.equals("none", ignoreCase = true)) return -1L
        val acceptRangesBytes = acceptRanges.equals("bytes", ignoreCase = true)
        val initial = ParallelRangeTransfer.from(
            client = client,
            response = response,
            directConnect = directConnect,
            maxSlices = maxSlices,
            lowSpeedPolicy = lowSpeedPolicy,
            hostThrottleMemory = hostThrottleMemory,
        ) ?: return -1L
        if (initial.total < MIN_SPLIT_BYTES) return -1L
        val manifest = StageStore.buildManifest(
            url,
            response.header("ETag"),
            response.header("Last-Modified"),
            initial.total,
            ip,
        )
        val hasStrongValidator = resumeValidatorHeader(manifest) != null
        val hostThrottled = hostThrottleMemory?.isThrottled(response.request.url.host) == true
        val effectiveTailStartDelayMs = when {
            !acceptRangesBytes -> maxOf(
                ParallelRangeTransfer.policyFor(initial.total, directConnect || hostThrottled).tailStartDelayMs,
                ParallelRangeTransfer.NON_DIRECT_MEDIUM_TAIL_DELAY_MS,
            )
            hostThrottled -> 0L
            else -> ParallelRangeTransfer.policyFor(initial.total, directConnect).tailStartDelayMs
        }
        val effectiveFourWayMinBytes = when {
            !acceptRangesBytes -> Long.MAX_VALUE
            hostThrottled -> ParallelRangeTransfer.FOUR_WAY_MIN_BYTES
            else -> ParallelRangeTransfer.policyFor(initial.total, directConnect).fourWayMinBytes
        }
        val stage = rangeStage(stageFile)
        val directory = checkNotNull(stage.file.parentFile)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create staged image directory")
        }
        stage.clear()
        val allowEdgeJump = isCloudflareEdge &&
            ip != null &&
            hasStrongValidator &&
            CfPreferredEdgeStore.DefaultBackend.loadConfigured().isBlank()
        val transfer = sliceTransfer(
            manifest = manifest,
            allowEdgeJump = allowEdgeJump,
            tailStartDelayMs = effectiveTailStartDelayMs,
            fourWayMinBytes = effectiveFourWayMinBytes,
            maxSlices = maxSlices,
            acceptRangesBytes = acceptRangesBytes,
        )
        try {
            finishSlices(stage, stageFile, metaFile, manifest, transfer) {
                transfer.writeDownload(call, response, stage.file, progress::accept)
            }
        } catch (rejected: ParallelRangeTransfer.InvalidImageRange) {
            stage.clear()
            throw rejected
        }
        return transfer.total
    }

    fun resumeSlices(
        request: Request,
        url: String,
        stageFile: File,
        metaFile: File,
        retry: Boolean,
        progress: BiConsumer<Long, Long>,
    ): Long {
        val stage = rangeStage(stageFile)
        val saved = stage.read(url) ?: return -1L
        val manifest = saved.representation
        val transfer = sliceTransfer(manifest, acceptRangesBytes = true)
        val preferred = CfPreferredEdgeStore.DefaultBackend.loadConfigured().isNotBlank()
        val previous = previousResponse?.takeIf { responseIp(it) == manifest.imageEdgeIp }
        val original = if (!isCloudflareEdge || preferred) {
            null
        } else {
            previous?.request?.tag(ImageEdgeAffinity::class.java)
                ?: manifest.imageEdgeIp?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4)?.let(::ImageEdgeAffinity)
        }
        return try {
            finishSlices(stage, stageFile, metaFile, manifest, transfer, saved.offsets) {
                val candidate = if (isCloudflareEdge && retry && !preferred && previous != null &&
                    saved.offsets.receivedBytes(manifest.total) < manifest.total
                ) {
                    CronetInterceptor.selectOriginalImageRecovery(previous)
                } else {
                    null
                }
                if (candidate != null && transfer.verifyEdgeJump(request, candidate)) {
                    Timber.tag(TAG).i("Reconnect missing slices via %s", candidate.ip)
                    try {
                        transfer.downloadSlices(request.withEdge(candidate), stage.file, saved.offsets, progress::accept)
                    } catch (rejected: ParallelRangeTransfer.InvalidImageRange) {
                        Timber.tag(TAG).d(rejected, "Reconnect edge %s rejected a slice", candidate.ip)
                        transfer.downloadSlices(request.withEdge(original), stage.file, transfer.offsets, progress::accept)
                    }
                } else {
                    transfer.downloadSlices(request.withEdge(original), stage.file, saved.offsets, progress::accept)
                }
            }
            transfer.total
        } catch (rejected: ParallelRangeTransfer.InvalidImageRange) {
            Timber.tag(TAG).d(rejected, "Saved download slices no longer match the response")
            stage.clear()
            -1L
        }
    }

    /**
     * Reads a resumed `206 Partial Content` append stream into [stageFile], watching throughput and
     * automatically switching to a fresh TCP connection with `Range: bytes=<offset>-` if the
     * current connection gets throttled.
     */
    @Throws(IOException::class)
    fun resumePrefix(
        baseRequest: Request,
        initialResponse: Response,
        manifest: StageStore.Manifest,
        stageFile: File,
        startOffset: Long,
        total: Long,
        isDisposed: BooleanSupplier,
        progress: BiConsumer<Long, Long>,
    ): Long {
        val initialCall = originalCall ?: return -1L
        if (total <= startOffset || initialResponse.header("Accept-Ranges").equals("none", ignoreCase = true)) {
            return -1L
        }
        val validator = resumeValidatorHeader(manifest)?.let { manifest.validator }
        val monitor = LowSpeedMonitor(lowSpeedPolicy)
        val job = CoroutineScope(Dispatchers.IO).async {
            var currentCall: Call = initialCall
            var currentResponse: Response = initialResponse
            var ownsResponse = false
            var offset = startOffset
            try {
                while (offset < total) {
                    if (isDisposed.asBoolean) return@async offset
                    val body = currentResponse.body ?: throw IOException("Empty response body")
                    val lowSpeedTriggered = AtomicBoolean(false)
                    val written = AtomicLong(offset)
                    monitor.beginAttempt(System.nanoTime(), offset)
                    val failure = coroutineScope {
                        val speedWatcher = launch(Dispatchers.Default) {
                            while (written.get() < total) {
                                if (isDisposed.asBoolean) {
                                    currentCall.cancel()
                                    return@launch
                                }
                                delay(lowSpeedPolicy.sampleIntervalMs)
                                val currentBytes = written.get()
                                if (currentBytes >= total) return@launch
                                if (isDisposed.asBoolean) {
                                    currentCall.cancel()
                                    return@launch
                                }
                                val remaining = total - currentBytes
                                when (val verdict = monitor.sample(System.nanoTime(), currentBytes, remaining)) {
                                    is LowSpeedMonitor.Verdict.Reconnect -> {
                                        Timber.tag(TAG).i(
                                            "low-speed reconnect prefix host=%s offset=%d total=%d rate=%dB/s peak=%dB/s attempt=%d reason=%s",
                                            baseRequest.url.host,
                                            currentBytes,
                                            total,
                                            verdict.rateBps,
                                            verdict.peakRateBps,
                                            verdict.attempt,
                                            verdict.reason,
                                        )
                                        lowSpeedTriggered.set(true)
                                        currentCall.cancel()
                                        return@launch
                                    }
                                    LowSpeedMonitor.Verdict.SettledNoImprovement -> return@launch
                                    LowSpeedMonitor.Verdict.KeepReading -> Unit
                                }
                                if (monitor.consumeValidatedSpeedup()) {
                                    hostThrottleMemory?.markThrottled(baseRequest.url.host)
                                }
                            }
                        }
                        try {
                            try {
                                Manager.openStageStream(stageFile, offset).use { output ->
                                    val input = body.byteStream()
                                    val buffer = ByteArray(16 * 1024)
                                    while (true) {
                                        if (isDisposed.asBoolean) {
                                            currentCall.cancel()
                                            return@coroutineScope null
                                        }
                                        val count = input.read(buffer)
                                        if (count == -1) break
                                        if (isDisposed.asBoolean) {
                                            currentCall.cancel()
                                            return@coroutineScope null
                                        }
                                        output.write(buffer, 0, count)
                                        val nowWritten = written.addAndGet(count.toLong())
                                        progress.accept(nowWritten, total)
                                    }
                                    output.flush()
                                }
                                null
                            } catch (error: IOException) {
                                error
                            }
                        } finally {
                            speedWatcher.cancelAndJoin()
                        }
                    }
                    offset = written.get()
                    if (isDisposed.asBoolean) return@async offset
                    if (failure == null) {
                        if (offset < total) {
                            throw IOException("Truncated resumed stream: $offset/$total")
                        }
                        if (monitor.onAttemptFinished(System.nanoTime(), offset)) {
                            hostThrottleMemory?.markThrottled(baseRequest.url.host)
                        }
                        return@async offset
                    }
                    if (!lowSpeedTriggered.get() || offset >= total) {
                        throw failure
                    }
                    if (ownsResponse) currentResponse.close()
                    val reconnectReq = FreshConnectionFactory.markFreshRequest(
                        baseRequest.newBuilder()
                            .header("Range", "bytes=$offset-")
                            .header("Accept-Encoding", "identity")
                            .apply {
                                if (validator != null) header("If-Range", validator) else removeHeader("If-Range")
                            },
                    ).build()
                    val nextCall = freshClient.newCall(reconnectReq)
                    val nextResponse = nextCall.execute()
                    val decision = StageStore.decideWrite(
                        nextResponse.code,
                        nextResponse.header("Content-Range"),
                        nextResponse.body?.contentLength() ?: -1L,
                        offset,
                    )
                    val encoding = nextResponse.header("Content-Encoding")
                    val identity = encoding == null || encoding.equals("identity", ignoreCase = true)
                    val validatorHeader = resumeValidatorHeader(manifest)
                    val validatorMatches = validatorHeader == null || nextResponse.header(validatorHeader) == manifest.validator
                    if (decision.mode != StageStore.WriteMode.APPEND ||
                        decision.startOffset != offset ||
                        (decision.total >= 0 && decision.total != total) ||
                        !identity ||
                        !validatorMatches
                    ) {
                        nextResponse.close()
                        throw ParallelRangeTransfer.InvalidImageRange("Fresh reconnect range mismatch at $offset")
                    }
                    currentCall = nextCall
                    currentResponse = nextResponse
                    ownsResponse = true
                }
                offset
            } finally {
                if (ownsResponse) currentResponse.close()
            }
        }
        return try {
            runBlocking { job.await() }
        } catch (interrupted: InterruptedException) {
            job.cancel()
            runBlocking { job.join() }
            throw interrupted
        }
    }

    private fun sliceTransfer(
        manifest: StageStore.Manifest,
        allowEdgeJump: Boolean = false,
        tailStartDelayMs: Long = 0L,
        fourWayMinBytes: Long = ParallelRangeTransfer.FOUR_WAY_MIN_BYTES,
        maxSlices: Int = this.maxSlices,
        acceptRangesBytes: Boolean = false,
    ) = ParallelRangeTransfer(
        client = client,
        total = manifest.total,
        headerWaitMs = 0,
        etag = manifest.validator.takeIf { manifest.validatorType == StageStore.VALIDATOR_ETAG },
        tailStartDelayMs = tailStartDelayMs,
        lastModified = manifest.validator.takeIf { manifest.validatorType == StageStore.VALIDATOR_LASTMOD },
        allowEdgeJump = allowEdgeJump,
        fourWayMinBytes = fourWayMinBytes,
        maxSlices = maxSlices,
        acceptRangesBytes = acceptRangesBytes,
        allowConnectionRecovery = true,
        lowSpeedPolicy = lowSpeedPolicy,
        hostThrottleMemory = hostThrottleMemory,
    )

    private fun finishSlices(
        stage: OriginalImageRangeStage,
        stageFile: File,
        metaFile: File,
        manifest: StageStore.Manifest,
        transfer: ParallelRangeTransfer,
        saved: ParallelRangeTransfer.Offsets? = null,
        download: suspend () -> Unit,
    ) {
        val job = CoroutineScope(Dispatchers.IO).async {
            try {
                download()
            } finally {
                val offsets = transfer.offsets
                // A cancellation during the route probe has not started writing any new slices.
                stage.save(manifest, if (offsets.receivedBytes(manifest.total) == 0L && saved != null) saved else offsets)
            }
        }
        try {
            runBlocking { job.await() }
        } catch (interrupted: InterruptedException) {
            job.cancel()
            runBlocking { job.join() }
            throw interrupted
        }
        if (transfer.offsets.receivedBytes(manifest.total) != manifest.total || stage.file.length() != manifest.total) {
            throw IOException("Incomplete staged image slices")
        }
        StageStore.writeManifest(metaFile, manifest)
        if (!stage.file.renameTo(stageFile)) throw IOException("Could not promote staged image slices")
        stage.clear()
    }

    @Throws(IOException::class)
    fun execute(
        request: Request,
        manifest: StageStore.Manifest?,
        offset: Long,
        retry: Boolean,
        isDisposed: BooleanSupplier,
    ): Response? {
        val savedIp = manifest?.imageEdgeIp?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4)
        val previous = previousResponse?.takeIf { responseIp(it) == savedIp }
        val preferred = CfPreferredEdgeStore.DefaultBackend.loadConfigured().isNotBlank()
        if (isCloudflareEdge && retry && !preferred && offset > 0 && manifest != null && manifest.total > offset &&
            resumeValidatorHeader(manifest) != null && previous != null
        ) {
            val candidate = CronetInterceptor.selectOriginalImageRecovery(previous)
            if (candidate != null && !isDisposed.asBoolean) {
                val alternative = try {
                    client.newCall(request.withEdge(candidate)).execute()
                } catch (error: IOException) {
                    Timber.tag(TAG).d(error, "Reconnect edge %s failed", candidate.ip)
                    null
                }
                if (alternative != null) {
                    if (!isDisposed.asBoolean && responseIp(alternative) == candidate.ip &&
                        alternative.request.url == request.url &&
                        matchesResume(alternative, manifest, offset)
                    ) {
                        Timber.tag(TAG).i(
                            "Reconnect %s → %s at %d via %s",
                            savedIp,
                            candidate.ip,
                            offset,
                            alternative.protocol,
                        )
                        return alternative.also { previousResponse = it }
                    }
                    alternative.close()
                    Timber.tag(TAG).d("Reconnect edge %s rejected at %d", candidate.ip, offset)
                }
            }
        }
        if (isDisposed.asBoolean) return null
        val original = if (isCloudflareEdge && !preferred && savedIp != null) {
            previous?.request?.tag(ImageEdgeAffinity::class.java) ?: ImageEdgeAffinity(savedIp)
        } else {
            null
        }
        val useFresh = !isCloudflareEdge &&
            (retry || hostThrottleMemory?.isThrottled(request.url.host) == true)
        val routed = request.withEdge(original).let { req ->
            if (useFresh) FreshConnectionFactory.markFreshRequest(req.newBuilder()).build() else req
        }
        val call = (if (useFresh) freshClient else client).newCall(routed)
        val response = call.execute()
        if (offset > 0 && manifest != null && response.code == 206 && responseIp(response) != savedIp &&
            (response.request.url != request.url || !matchesResume(response, manifest, offset))
        ) {
            response.close()
            throw ParallelRangeTransfer.InvalidImageRange("Cannot resume staged download on a different edge")
        }
        originalCall = call
        return response.also { previousResponse = it }
    }

    private fun Request.withEdge(affinity: ImageEdgeAffinity?): Request =
        newBuilder().tag(ImageEdgeAffinity::class.java, affinity).build()

    companion object {
        private const val TAG = "PixivDownloadEdge"
        private const val MIN_SPLIT_BYTES = 256L * 1024

        /**
         * Bounds per-file Range slices as download concurrency rises so high concurrency (e.g.
         * 16-32 parallel files) does not spawn 64-128 slice threads or starve Dispatchers.IO,
         * while still keeping per-stream low-speed fresh-connection resume active on every file.
         */
        @JvmStatic
        fun maxSlicesForConcurrency(activeDownloads: Int): Int = when {
            activeDownloads <= 4 -> 4
            activeDownloads <= 8 -> 2
            else -> 1
        }

        private fun rangeStage(file: File): OriginalImageRangeStage =
            OriginalImageRangeStage(checkNotNull(file.parentFile), file.name.removeSuffix(".part"))

        @JvmStatic
        fun clearSlices(stageFile: File) = rangeStage(stageFile).clear()

        @JvmStatic
        fun responseIp(response: Response): String? = response.request.tag(ImageEdgeAffinity::class.java)?.ip

        internal fun matchesResume(response: Response, manifest: StageStore.Manifest, offset: Long): Boolean {
            if (response.code != 206 || response.body == null || offset <= 0L || offset >= manifest.total) return false
            val encoding = response.header("Content-Encoding")
            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) return false
            val expectedRange = StageStore.ContentRange(offset, manifest.total - 1, manifest.total)
            if (StageStore.parseContentRange(response.header("Content-Range")) != expectedRange) return false
            val length = response.body?.contentLength() ?: -1
            if (length >= 0 && length != manifest.total - offset) return false
            val validatorHeader = resumeValidatorHeader(manifest) ?: return false
            return response.header(validatorHeader) == manifest.validator
        }

        private fun resumeValidatorHeader(manifest: StageStore.Manifest): String? {
            val validator = manifest.validator?.takeIf { it.isNotBlank() } ?: return null
            return when (manifest.validatorType) {
                StageStore.VALIDATOR_ETAG -> "ETag".takeIf { validator.startsWith('"') && validator.endsWith('"') }
                StageStore.VALIDATOR_LASTMOD -> "Last-Modified"
                else -> null
            }
        }
    }
}
