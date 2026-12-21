package ceui.lisa.core

import ceui.lisa.http.CfPreferredEdgeStore
import ceui.lisa.http.CloudflareIpv4Ranges
import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import ceui.pixiv.imageloader.OriginalImageRangeStage
import java.io.File
import java.io.IOException
import java.util.function.BiConsumer
import java.util.function.BooleanSupplier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/** Routing state for one staged download and its existing silent reconnect. */
internal class StagedDownloadEdge(private val client: Call.Factory) {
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
        val ip = responseIp(response) ?: return -1L
        val initial = ParallelRangeTransfer.from(client, response) ?: return -1L
        if (initial.total < MIN_SPLIT_BYTES || !response.header("Accept-Ranges").equals("bytes", ignoreCase = true)) {
            return -1L
        }
        val manifest = StageStore.buildManifest(
            url,
            response.header("ETag"),
            response.header("Last-Modified"),
            initial.total,
            ip,
        )
        if (resumeValidatorHeader(manifest) == null) return -1L
        val stage = rangeStage(stageFile)
        val directory = checkNotNull(stage.file.parentFile)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create staged image directory")
        }
        stage.clear()
        val transfer = sliceTransfer(
            manifest,
            allowEdgeJump = CfPreferredEdgeStore.DefaultBackend.loadConfigured().isBlank(),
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
        val transfer = sliceTransfer(manifest)
        val preferred = CfPreferredEdgeStore.DefaultBackend.loadConfigured().isNotBlank()
        val previous = previousResponse?.takeIf { responseIp(it) == manifest.imageEdgeIp }
        val original = if (preferred) {
            null
        } else {
            previous?.request?.tag(ImageEdgeAffinity::class.java)
                ?: manifest.imageEdgeIp?.takeIf(CloudflareIpv4Ranges::isCloudflareIpv4)?.let(::ImageEdgeAffinity)
        }
        return try {
            finishSlices(stage, stageFile, metaFile, manifest, transfer, saved.offsets) {
                val candidate = if (retry && !preferred && previous != null &&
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

    private fun sliceTransfer(manifest: StageStore.Manifest, allowEdgeJump: Boolean = false) = ParallelRangeTransfer(
        client = client,
        total = manifest.total,
        headerWaitMs = 0,
        etag = manifest.validator.takeIf { manifest.validatorType == StageStore.VALIDATOR_ETAG },
        tailStartDelayMs = 0,
        lastModified = manifest.validator.takeIf { manifest.validatorType == StageStore.VALIDATOR_LASTMOD },
        allowEdgeJump = allowEdgeJump,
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
        if (retry && !preferred && offset > 0 && manifest != null && manifest.total > offset &&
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
        val original = if (!preferred && savedIp != null) {
            previous?.request?.tag(ImageEdgeAffinity::class.java) ?: ImageEdgeAffinity(savedIp)
        } else {
            null
        }
        val call = client.newCall(request.withEdge(original))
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
