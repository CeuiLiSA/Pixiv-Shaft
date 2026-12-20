package ceui.pixiv.download

import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.ImageHostManager
import ceui.lisa.http.isReadTimeoutFailure
import ceui.pixiv.imageloader.ImageReadPause
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/**
 * Writes one representation into a scratch file. The original GET supplies the first slice,
 * and Range requests fetch the rest. A strong ETag, when available, pins the representation.
 * The caller owns the output and publishes it.
 */
internal class ParallelRangeTransfer(
    private val client: Call.Factory,
    val total: Long,
    val headerWaitMs: Long,
    private val etag: String?,
    private val tailStartDelayMs: Long,
    private val lastModified: String? = null,
    private val allowEdgeJump: Boolean = false,
) {
    private val rangeRequests = AtomicInteger()
    val rangeRequestCount: Int get() = rangeRequests.get()
    data class Offsets(val headEnd: Long, val tailEnd: Long)

    var offsets = Offsets(0, total / 2)
        private set

    suspend fun write(
        firstCall: Call,
        firstResponse: Response,
        output: File,
        onProgress: (Long, Long) -> Unit,
    ) = transfer(firstCall, firstResponse, onProgress) { input, range, progress ->
        RandomAccessFile(output, "rw").use { file ->
            file.seek(range.first)
            copyRange(input, range, progress) { buffer, count -> file.write(buffer, 0, count) }
        }
    }

    suspend fun resume(
        request: Request,
        output: File,
        saved: Offsets,
        onProgress: (Long, Long) -> Unit,
    ) {
        val midpoint = total / 2
        var written = saved.headEnd + saved.tailEnd - midpoint
        var reported = written
        onProgress(written, total)
        val progress: (Long) -> Unit = { count ->
            written += count
            if (written == total || written - reported >= PROGRESS_INTERVAL_BYTES) {
                reported = written
                onProgress(written, total)
            }
        }
        val head = Slice(saved.headEnd, midpoint - 1, progress)
        val tail = Slice(saved.tailEnd, total - 1, progress)
        try {
            for (slice in listOf(head, tail)) {
                if (!slice.complete) {
                    readRange(request, slice, writeRange = { input, range, advanced ->
                        RandomAccessFile(output, "rw").use { file ->
                            file.seek(range.first)
                            copyRange(input, range, advanced) { buffer, count -> file.write(buffer, 0, count) }
                        }
                    })
                }
            }
        } finally {
            offsets = Offsets(head.next, tail.next)
        }
    }

    suspend fun write(
        firstCall: Call,
        firstResponse: Response,
        output: ByteArray,
        onProgress: (Long, Long) -> Unit,
    ) {
        require(output.size.toLong() == total)
        transfer(firstCall, firstResponse, onProgress) { input, range, progress ->
            var offset = range.first.toInt()
            copyRange(input, range, progress) { buffer, count ->
                buffer.copyInto(output, offset, endIndex = count)
                offset += count
            }
        }
    }

    private suspend fun transfer(
        firstCall: Call,
        firstResponse: Response,
        onProgress: (Long, Long) -> Unit,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
    ) {
        val progressLock = Any()
        var written = 0L
        var reported = 0L
        val progress: (Long) -> Unit = { count ->
            synchronized(progressLock) {
                written += count
                if (written == total || written - reported >= PROGRESS_INTERVAL_BYTES) {
                    reported = written
                    onProgress(written, total)
                }
            }
        }

        val request = firstResponse.request
        val midpoint = total / 2
        val head = Slice(0, midpoint - 1, progress)
        val tail = Slice(midpoint, total - 1, progress)
        val originalBody = firstResponse.body ?: throw IOException("Missing original response body")
        val prefetchedBody = originalBody as? CronetInterceptor.StreamingImageBody
        val readPause = request.tag(ImageReadPause::class.java)
        val rawOriginalInput = originalBody.byteStream()
        val originalInput = if (prefetchedBody == null && readPause != null) {
            readPause.gate(rawOriginalInput, firstCall)
        } else {
            rawOriginalInput
        }
        var originalConsumed = false
        val standbyLock = Any()
        var frontDone = false
        var backStarted = false
        val jump = AtomicReference<CronetInterceptor.ImageEdgeAffinity?>()
        val tailCall = AtomicReference<Call?>()
        try {
            coroutineScope {
                val watcher = if (allowEdgeJump && etag != null) {
                    launch(transferDispatcher) {
                        while (!head.complete || !tail.complete) {
                            readPause?.awaitResume()
                            val before = head.next + tail.next
                            delay(EDGE_JUMP_SAMPLE_MS)
                            if (readPause?.isPaused == true || (head.complete && tail.complete)) continue
                            if (head.next + tail.next - before >= EDGE_JUMP_MIN_BYTES) continue
                            val route = CronetInterceptor.selectOriginalImageRecovery(firstResponse) ?: return@launch
                            if (!edgeJumpSlot.tryAcquire()) continue
                            try {
                                if (!verifyEdgeJump(request, route)) {
                                    Timber.tag("PixivImageRanges").d("original edge jump declined ip=%s ALPN=%s", route.ip, route.mode.id)
                                    return@launch
                                }
                                if (readPause?.isPaused == true || (head.complete && tail.complete)) return@launch
                                if (head.next + tail.next - before >= EDGE_JUMP_MIN_BYTES) continue
                                jump.set(route)
                                Timber.tag("PixivImageRanges").i("original edge jump ip=%s ALPN=%s", route.ip, route.mode.id)
                                firstCall.cancel()
                                tailCall.get()?.cancel()
                                return@launch
                            } finally {
                                if (jump.get() == null) edgeJumpSlot.release()
                            }
                        }
                    }
                } else {
                    null
                }
                val back = async(transferDispatcher) {
                    if (tailStartDelayMs > 0) delay(tailStartDelayMs)
                    val shouldStart = synchronized(standbyLock) {
                        if (tailStartDelayMs > 0 && frontDone) {
                            false
                        } else if (prefetchedBody?.pausePrefetchAt(midpoint) == false) {
                            // The original already reached the split point. Let it finish.
                            false
                        } else {
                            backStarted = true
                            true
                        }
                    }
                    if (!shouldStart) return@async
                    if (tailStartDelayMs > 0) {
                        Timber.tag("PixivImageRanges").d("standby range start from=%d host=%s", midpoint, request.url.host)
                    }
                    val register: (Call) -> Unit = { call ->
                        tailCall.set(call)
                        if (jump.get() != null) call.cancel()
                    }
                    val failure = tryRead { readRange(request, tail, writeRange, register) }
                    if (failure is StalledSlice && !tail.complete && jump.get() == null) {
                        tryRead { rescue(request, tail, failure, writeRange, register) }
                    }
                }
                val front = async(transferDispatcher) {
                    val failure = tryRead { readOriginal(firstCall, originalInput, 0, head, writeRange) }
                    if (failure != null) firstCall.cancel()
                    if (tailStartDelayMs > 0) {
                        val cancelStandby = synchronized(standbyLock) {
                            frontDone = true
                            !backStarted
                        }
                        if (cancelStandby) back.cancel()
                    }
                    failure == null
                }

                val originalAvailable = front.await()
                if (tailStartDelayMs == 0L || synchronized(standbyLock) { backStarted }) {
                    back.await()
                }
                watcher?.cancelAndJoin()
                val replacement = jump.get()?.let { route ->
                    request.newBuilder().tag(CronetInterceptor.ImageEdgeAffinity::class.java, route).build()
                }
                if (!head.complete || !tail.complete) {
                    withContext(transferDispatcher) {
                        if (replacement == null && originalAvailable && !tail.complete) {
                            prefetchedBody?.resumePrefetch()
                            if (synchronized(standbyLock) { backStarted }) {
                                Timber.tag("PixivImageRanges").d(
                                    "continue original from=%d host=%s",
                                    midpoint,
                                    request.url.host,
                                )
                            }
                            val failure = tryRead { readOriginal(firstCall, originalInput, midpoint, tail, writeRange) }
                            originalConsumed = failure == null
                            if (failure != null) firstCall.cancel()
                        }
                        // Preserve both slices and request only gaps if the original socket stopped.
                        for (slice in listOf(head, tail)) {
                            if (!slice.complete) {
                                Timber.tag("PixivImageRanges").d(
                                    "fill gap from=%d to=%d host=%s",
                                    slice.next,
                                    slice.end,
                                    request.url.host,
                                )
                                if (replacement == null || tryRead { readRange(replacement, slice, writeRange) } != null) {
                                    if (!slice.complete) readRange(request, slice, writeRange)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            if (jump.get() != null) edgeJumpSlot.release()
            offsets = Offsets(head.next, tail.next)
            if (!originalConsumed) firstCall.cancel()
        }
    }

    private class Slice(start: Long, val end: Long, private val progress: (Long) -> Unit) {
        @Volatile var next = start
        private var reported = start
        val complete: Boolean get() = next > end

        fun advanceTo(offset: Long) {
            next = maxOf(next, offset)
            if (next > reported) {
                progress(next - reported)
                reported = next
            }
        }
    }

    private suspend fun tryRead(read: suspend () -> Unit): IOException? = try {
        read()
        null
    } catch (failure: IOException) {
        currentCoroutineContext().ensureActive()
        failure
    }

    private suspend fun rescue(
        request: Request,
        slice: Slice,
        stall: StalledSlice,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
        register: (Call) -> Unit,
    ) {
        Timber.tag("PixivImageRanges").d(
            "range rescue phase=%s from=%d to=%d host=%s",
            stall.phase,
            slice.next,
            slice.end,
            request.url.host,
        )
        readRange(request, slice, writeRange, register)
    }

    private suspend fun readOriginal(
        call: Call,
        input: InputStream,
        from: Long,
        slice: Slice,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
    ) {
        var position = from
        call.readCancellable {
            writeRange(input, from..slice.end) { count ->
                position += count
                slice.advanceTo(position)
            }
        }
    }

    private suspend fun readRange(
        request: Request,
        slice: Slice,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
        register: (Call) -> Unit = {},
    ) {
        val range = slice.next..slice.end
        val readPause = request.tag(ImageReadPause::class.java)
        readPause?.awaitResume()
        val timing = ImageRangeRequestTiming()
        val call = client.newCall(
            request.newBuilder()
                .header("Range", "bytes=${range.first}-${range.last}")
                .header("Accept-Encoding", "identity")
                .tag(ImageRangeRequestTiming::class.java, timing)
                .apply {
                    val validator = etag ?: lastModified
                    if (validator == null) removeHeader("If-Range") else header("If-Range", validator)
                }
                .build(),
        )
        register(call)
        try {
            readWithWatchdog(call, timing) {
                rangeRequests.incrementAndGet()
                call.execute().use { response ->
                    timing.responseReceived()
                    val rangeHeader = StageStore.parseContentRange(response.header("Content-Range"))
                    if (response.code == 200 || response.code == 416) {
                        throw InvalidImageRange("HTTP ${response.code} for $range")
                    }
                    if (response.code != 206) {
                        throw IOException("HTTP ${response.code} for image range $range")
                    }
                    if (response.request.url != request.url ||
                        (etag != null && response.header("ETag") != etag) ||
                        (lastModified != null && response.header("Last-Modified") != lastModified) ||
                        !response.hasIdentityEncoding() ||
                        rangeHeader != StageStore.ContentRange(range.first, range.last, total)
                    ) {
                        throw InvalidImageRange("Unexpected image range: $range")
                    }
                    val body = response.body ?: throw IOException("Missing range response body")
                    val length = body.contentLength()
                    if (length >= 0 && length != range.last - range.first + 1) {
                        throw IOException("Unexpected range length: $length")
                    }
                    val rawInput = body.byteStream()
                    val input = if (body !is CronetInterceptor.StreamingImageBody && readPause != null) {
                        readPause.gate(rawInput, call)
                    } else {
                        rawInput
                    }
                    writeRange(input, range) { count ->
                        slice.advanceTo(slice.next + count)
                    }
                    if (input.read() != -1) throw InvalidImageRange("Image range exceeds $range")
                }
            }
        } catch (failure: IOException) {
            // If framing failed at EOF, the last attempt did not produce a valid complete range.
            if (slice.complete && (readPause == null || failure is InvalidImageRange)) slice.next = range.first
            throw failure
        }
    }

    private suspend fun verifyEdgeJump(request: Request, route: CronetInterceptor.ImageEdgeAffinity): Boolean {
        val validator = etag ?: return false
        val probe = client.newCall(
            request.newBuilder()
                .header("Range", "bytes=0-0")
                .header("If-Range", validator)
                .header("Accept-Encoding", "identity")
                .tag(CronetInterceptor.ImageEdgeAffinity::class.java, route)
                .build(),
        )
        return withTimeoutOrNull(EDGE_JUMP_PROBE_MS) {
            var valid = false
            tryRead {
                probe.readCancellable {
                    probe.execute().use { response ->
                        if (response.request.url == request.url && matchesEdgeJumpProbe(response, validator, total)) {
                            val input = response.body?.byteStream()
                            valid = input != null && input.read() >= 0 && input.read() == -1
                        }
                    }
                }
            }
            valid
        } == true
    }

    private suspend fun readWithWatchdog(
        call: Call,
        timing: ImageRangeRequestTiming,
        read: () -> Unit,
    ) = coroutineScope {
        // The watchdog must run even when every transfer worker is blocked on network I/O.
        val watcher = launch(Dispatchers.Default) {
            while (true) {
                val limit = timing.current
                if (limit.phase == ImageRangeRequestTiming.Phase.BODY) return@launch
                val remainingNs = limit.atNs - System.nanoTime()
                if (remainingNs > 0) {
                    timing.awaitPhaseChange((remainingNs + 999_999) / 1_000_000)
                } else if (timing.expire(limit)) {
                    call.cancel()
                    return@launch
                }
            }
        }
        try {
            call.readCancellable(read)
        } catch (failure: IOException) {
            val deadline = timing.current
            if (deadline.expired || (deadline.phase != ImageRangeRequestTiming.Phase.BODY && isReadTimeoutFailure(failure))) {
                throw StalledSlice(deadline.phase, failure)
            }
            throw failure
        } finally {
            watcher.cancel()
        }
    }

    private class StalledSlice(val phase: ImageRangeRequestTiming.Phase, cause: IOException) :
        IOException("Image slice stalled during $phase", cause)

    class InvalidImageRange(message: String) : IOException(message)

    private fun copyRange(
        input: InputStream,
        range: LongRange,
        progress: (Int) -> Unit,
        write: (ByteArray, Int) -> Unit,
    ) {
        var remaining = range.last - range.first + 1
        val buffer = ByteArray(minOf(16 * 1024L, remaining).toInt())
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count <= 0) throw IOException("Truncated image range: $range")
            write(buffer, count)
            remaining -= count
            progress(count)
        }
    }

    // These operations run on the IO dispatcher, and cancellation also closes a blocked socket read.
    private suspend fun Call.readCancellable(block: () -> Unit) = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        try {
            block()
            continuation.resume(Unit)
        } catch (failure: Exception) {
            continuation.resumeWithException(failure)
        }
    }

    companion object {
        private const val PROGRESS_INTERVAL_BYTES = 64L * 1024
        private const val CF_IMMEDIATE_SPLIT_BYTES = 256L * 1024
        private const val CF_STANDBY_TAIL_DELAY_MS = 350L
        private const val EDGE_JUMP_SAMPLE_MS = 5_000L
        private const val EDGE_JUMP_MIN_BYTES = 5 * 64 * 1024L
        private const val EDGE_JUMP_PROBE_MS = 2_500L
        private val edgeJumpSlot = Semaphore(1)
        private val transferDispatcher = Dispatchers.IO

        internal fun matchesEdgeJumpProbe(response: Response, etag: String, total: Long): Boolean =
            response.code == 206 && response.header("ETag") == etag && response.hasIdentityEncoding() &&
                StageStore.parseContentRange(response.header("Content-Range")) == StageStore.ContentRange(0, 0, total)

        fun from(client: Call.Factory, response: Response, allowEdgeJump: Boolean = false): ParallelRangeTransfer? {
            if (response.code != 200 || response.cacheResponse != null || !response.hasIdentityEncoding() ||
                response.request.header("Range") != null ||
                response.header("Accept-Ranges").equals("none", ignoreCase = true)
            ) {
                return null
            }
            val total = response.body?.contentLength() ?: return null
            if (total < 2) return null
            val etag = response.header("ETag")?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' }
            val tailDelayMs = if (ImageHostManager.isCloudflareEdgeMode() && total < CF_IMMEDIATE_SPLIT_BYTES) {
                CF_STANDBY_TAIL_DELAY_MS
            } else {
                0L
            }
            return ParallelRangeTransfer(client, total, headerWaitMs(response), etag, tailDelayMs, allowEdgeJump = allowEdgeJump)
        }

        fun headerWaitMs(response: Response): Long =
            (response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(0)

        private fun Response.hasIdentityEncoding(): Boolean =
            header("Content-Encoding")?.equals("identity", ignoreCase = true) != false
    }
}
