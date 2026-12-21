package ceui.pixiv.download

import ceui.lisa.http.CronetAlpnMode
import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.ImageHostManager
import ceui.lisa.http.isReadTimeoutFailure
import ceui.pixiv.imageloader.ImageReadPause
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Protocol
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
    private val fourWayMinBytes: Long = FOUR_WAY_MIN_BYTES,
    private val maxSlices: Int = 4,
    private val acceptRangesBytes: Boolean = false,
    private val allowConnectionRecovery: Boolean = true,
    private val lowSpeedPolicy: LowSpeedPolicy = LowSpeedPolicy(),
    private val hostThrottleMemory: HostThrottleMemory? = null,
) {
    internal data class SplitPolicy(
        val tailStartDelayMs: Long = 0L,
        val fourWayMinBytes: Long = FOUR_WAY_MIN_BYTES,
    )
    private val rangeRequests = AtomicInteger()
    val rangeRequestCount: Int get() = rangeRequests.get()
    private val lowSpeedReconnects = AtomicInteger()
    val lowSpeedReconnectCount: Int get() = lowSpeedReconnects.get()
    private val freshClient: Call.Factory by lazy { FreshConnectionFactory.of(client) }
    private val serverAcceptedRange = AtomicBoolean(false)
    private val serverRejectedRange = AtomicBoolean(false)
    data class Offsets(val headEnd: Long, val tailEnd: Long, val sliceEnds: List<Long>? = null) {
        fun ends(): List<Long> = sliceEnds ?: listOf(headEnd, tailEnd)

        fun isValid(total: Long, fileLength: Long): Boolean {
            if (total < 2 || fileLength > total || (sliceEnds != null && (sliceEnds.size != 4 || total < 4))) return false
            val boundaries = sliceBoundaries(total, sliceEnds != null)
            val ends = ends()
            return ends.indices.all { index ->
                val start = boundaries[index]
                val end = ends[index]
                end in start..boundaries[index + 1] && (end == start || end <= fileLength)
            } && ends.indices.any { ends[it] > boundaries[it] }
        }

        fun receivedBytes(total: Long): Long =
            ends().zip(sliceBoundaries(total, sliceEnds != null)) { end, start -> end - start }.sum()
    }

    var offsets = Offsets(0, total / 2)
        private set
    private var switchedEdge = false

    suspend fun writeDownload(
        call: Call,
        response: Response,
        output: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        if (allowEdgeJump || tailStartDelayMs > 0L) {
            try {
                write(call, response, output, onProgress)
            } catch (rejected: InvalidImageRange) {
                if (!switchedEdge) throw rejected
                // The probe passed but a later range did not. Resume validated gaps on the original edge.
                downloadSlices(response.request, output, offsets, onProgress)
            }
            return
        }
        val sliceCount = resolveSliceCount(total, fourWayMinBytes, maxSlices)
        val boundaries = sliceBoundariesForCount(total, sliceCount)
        val body = checkNotNull(response.body)
        val prefetchedBody = body as? CronetInterceptor.StreamingImageBody
        val originalInput = body.byteStream()
        val headMonitor = LowSpeedMonitor(lowSpeedPolicy)
        var headOriginalClean = false
        try {
            downloadSlices(
                request = response.request,
                output = output,
                boundaries = boundaries,
                sliceStarts = boundaries.dropLast(1),
                onProgress = onProgress,
                readHead = { head, write ->
                    if (sliceCount > 1) {
                        prefetchedBody?.pausePrefetchAt(head.end + 1)
                    }
                    headOriginalClean = readOriginalWithRecovery(
                        request = response.request,
                        call = call,
                        input = originalInput,
                        from = 0,
                        slice = head,
                        writeRange = write,
                        monitor = headMonitor,
                        useHeaderWatchdog = false,
                    )
                },
                continueOriginalTail = { slices, write ->
                    if (!headOriginalClean || sliceCount <= 1 ||
                        serverAcceptedRange.get() || !serverRejectedRange.get() ||
                        slices.drop(1).any { it.next != it.start }
                    ) {
                        false
                    } else {
                        val head = slices.first()
                        prefetchedBody?.resumePrefetch()
                        val remainingTail = Slice(head.end + 1, total - 1) { delta, _ ->
                            var left = delta
                            for (slice in slices.drop(1)) {
                                if (left <= 0L) break
                                val capacity = (slice.end + 1) - slice.next
                                if (capacity <= 0L) continue
                                val step = minOf(left, capacity)
                                slice.advanceTo(slice.next + step)
                                left -= step
                            }
                        }
                        readOriginalWithRecovery(
                            request = response.request,
                            call = call,
                            input = originalInput,
                            from = head.end + 1,
                            slice = remainingTail,
                            writeRange = write,
                            monitor = headMonitor,
                            useHeaderWatchdog = false,
                        )
                        true
                    }
                },
            )
        } finally {
            call.cancel()
        }
    }

    suspend fun downloadSlices(
        request: Request,
        output: File,
        saved: Offsets,
        onProgress: (Long, Long) -> Unit,
    ) {
        val boundaries = sliceBoundaries(total, saved.sliceEnds != null)
        downloadSlices(
            request = request,
            output = output,
            boundaries = boundaries,
            sliceStarts = saved.ends(),
            onProgress = onProgress,
            readHead = null,
            continueOriginalTail = null,
        )
    }

    private suspend fun downloadSlices(
        request: Request,
        output: File,
        boundaries: List<Long>,
        sliceStarts: List<Long>,
        onProgress: (Long, Long) -> Unit,
        readHead: (suspend (Slice, (InputStream, LongRange, (Int) -> Unit) -> Unit) -> Unit)?,
        continueOriginalTail: (suspend (List<Slice>, (InputStream, LongRange, (Int) -> Unit) -> Unit) -> Boolean)?,
    ) {
        val lock = Any()
        var written = sliceStarts.indices.sumOf { index -> sliceStarts[index] - boundaries[index] }
        val slices = sliceStarts.mapIndexed { index, end ->
            Slice(end, boundaries[index + 1] - 1) { count, _ ->
                synchronized(lock) {
                    written += count
                    onProgress(written, total)
                }
            }
        }
        Timber.tag("PixivDownloadEdge").d(
            "Transfer ip=%s slices=%d incomplete=%d received=%d total=%d",
            request.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip,
            slices.size,
            slices.count { !it.complete },
            written,
            total,
        )
        val write: (InputStream, LongRange, (Int) -> Unit) -> Unit = { input, range, progress ->
            RandomAccessFile(output, "rw").use { file ->
                file.seek(range.first)
                copyRange(input, range, progress) { buffer, count -> file.write(buffer, 0, count) }
            }
        }
        try {
            coroutineScope {
                val failures = slices.mapIndexedNotNull { index, slice ->
                    if (slice.complete) return@mapIndexedNotNull null
                    async(transferDispatcher) {
                        tryRead {
                            if (index == 0 && readHead != null) {
                                readHead(slice, write)
                            } else {
                                readRangeWithRecovery(
                                    request = request,
                                    slice = slice,
                                    writeRange = write,
                                    useHeaderWatchdog = false,
                                )
                            }
                        }
                    }
                }.mapNotNull { it.await() }
                if (failures.isNotEmpty()) {
                    val onlyRejectedRanges = failures.all { it is InvalidImageRange }
                    val salvaged = if (onlyRejectedRanges && continueOriginalTail != null) {
                        continueOriginalTail(slices, write)
                    } else {
                        false
                    }
                    if (!salvaged) {
                        val failure = failures.firstOrNull(::isReadTimeoutFailure) ?: failures.first()
                        throw failure
                    }
                }
            }
        } finally {
            offsets = computeOffsets(slices, total / 2)
        }
    }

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
        var written = saved.receivedBytes(total)
        var reported = written
        onProgress(written, total)
        val progress: (Long, Boolean) -> Unit = { count, completed ->
            written += count
            if (written == total || (completed && written > reported) || written - reported >= PROGRESS_INTERVAL_BYTES) {
                reported = written
                onProgress(written, total)
            }
        }
        val boundaries = sliceBoundaries(total, saved.sliceEnds != null)
        val slices = saved.ends().mapIndexed { index, end ->
            Slice(end, boundaries[index + 1] - 1, progress)
        }
        try {
            for (slice in slices) {
                if (!slice.complete) {
                    readRangeWithRecovery(
                        request = request,
                        slice = slice,
                        writeRange = { input, range, advanced ->
                            RandomAccessFile(output, "rw").use { file ->
                                file.seek(range.first)
                                copyRange(input, range, advanced) { buffer, count -> file.write(buffer, 0, count) }
                            }
                        },
                    )
                }
            }
        } finally {
            offsets = computeOffsets(slices, total / 2)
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

    private class RoundGate {
        class Round(val route: CronetInterceptor.ImageEdgeAffinity?, val epoch: Int)

        private val lock = Any()
        private val calls = mutableSetOf<Call>()
        private var current = Round(null, 0)

        val round: Round get() = synchronized(lock) { current }

        fun register(call: Call, epoch: Int) {
            val cancel = synchronized(lock) {
                if (epoch != current.epoch) {
                    true
                } else {
                    calls.add(call)
                    false
                }
            }
            if (cancel) call.cancel()
        }

        fun unregister(call: Call) {
            synchronized(lock) { calls.remove(call) }
        }

        fun switchTo(route: CronetInterceptor.ImageEdgeAffinity): Round = synchronized(lock) {
            calls.forEach { it.cancel() }
            calls.clear()
            Round(route, current.epoch + 1).also { current = it }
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
        val progress: (Long, Boolean) -> Unit = { count, completed ->
            synchronized(progressLock) {
                written += count
                if (written == total || (completed && written > reported) || written - reported >= PROGRESS_INTERVAL_BYTES) {
                    reported = written
                    onProgress(written, total)
                }
            }
        }

        val request = firstResponse.request
        val midpoint = total / 2
        val sliceCount = resolveSliceCount(total, fourWayMinBytes, maxSlices)
        val slices = sliceBoundariesForCount(total, sliceCount).zipWithNext { start, end ->
            Slice(start, end - 1, progress)
        }
        val head = slices.first()
        val tail = slices.last()
        val allComplete = { slices.all { it.complete } }
        val progressBytes = { slices.sumOf { it.next } }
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
        val gate = RoundGate()
        val initialRound = gate.round
        val watcherEligible = allowEdgeJump && (etag != null || lastModified != null)
        val edgeJumpActive = AtomicBoolean(watcherEligible)
        val headMonitor = LowSpeedMonitor(lowSpeedPolicy)
        try {
            coroutineScope {
                val watcher = if (watcherEligible) {
                    launch(transferDispatcher) {
                        try {
                            Timber.tag(TAG).i("original edge jump armed host=%s slices=%d", request.url.host, slices.size)
                            var currentRoute: CronetInterceptor.ImageEdgeAffinity? = null
                            var currentIp = request.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip
                            var currentProtocol = firstResponse.protocol
                            val triedIps = mutableSetOf<String>()
                            currentIp?.let { triedIps += it }
                            val roundRates = mutableListOf<Pair<CronetInterceptor.ImageEdgeAffinity, Long>>()
                            var peakRate = 0L
                            var slowStreak = 0
                            var samples = 0
                            var cooldown = 0
                            var rounds = 0
                            var roundRecorded = false
                            var roundStartAt = System.nanoTime()
                            var roundStartBytes = progressBytes()
                            var lastAt = roundStartAt
                            var lastBytes = roundStartBytes
                            run {
                                while (!allComplete()) {
                                    readPause?.awaitResume()
                                    delay(EDGE_JUMP_SAMPLE_MS)
                                    if (readPause?.isPaused == true || allComplete()) {
                                        lastAt = System.nanoTime()
                                        lastBytes = progressBytes()
                                        continue
                                    }
                                    if (readPause?.isThrottled() == true) {
                                        // 主动限速期间不跳转：慢是钳制造成的，不代表边缘变差。
                                        lastAt = System.nanoTime()
                                        lastBytes = progressBytes()
                                        slowStreak = 0
                                        continue
                                    }
                                    val now = System.nanoTime()
                                    val bytesNow = progressBytes()
                                    val elapsed = (now - lastAt).coerceAtLeast(1_000_000L)
                                    val rate = (bytesNow - lastBytes).coerceAtLeast(0) * 1_000_000_000L / elapsed
                                    lastAt = now
                                    lastBytes = bytesNow
                                    samples++
                                    if (rate > peakRate) peakRate = rate
                                    val relativeSlow = peakRate >= EDGE_JUMP_PEAK_MIN_RATE &&
                                        rate * 100 <= peakRate * EDGE_JUMP_SLOW_PERCENT
                                    val absoluteSlow = samples > EDGE_JUMP_WARMUP_SAMPLES && rate < EDGE_JUMP_FLOOR_RATE
                                    if (!relativeSlow && !absoluteSlow) {
                                        slowStreak = 0
                                        continue
                                    }
                                    slowStreak++
                                    if (slowStreak < EDGE_JUMP_SLOW_STREAK) continue
                                    if (cooldown > 0) {
                                        cooldown--
                                        continue
                                    }
                                    val roundNanos = (now - roundStartAt).coerceAtLeast(1L)
                                    val roundRate = (bytesNow - roundStartBytes).coerceAtLeast(0) * 1_000_000_000L / roundNanos
                                    val settle = rounds >= EDGE_JUMP_MAX_ROUNDS
                                    val measured = currentRoute
                                    if (measured != null && rounds >= 1 && !roundRecorded) {
                                        roundRates += measured to roundRate
                                        roundRecorded = true
                                    }
                                    val route: CronetInterceptor.ImageEdgeAffinity?
                                    if (settle) {
                                        val learned = roundRates.maxByOrNull { it.second }?.first
                                        if (learned == null) {
                                            Timber.tag(TAG).i("original edge jump settled: no measured edge")
                                            return@launch
                                        }
                                        if (learned.ip == currentRoute?.ip && learned.mode == currentRoute?.mode) {
                                            Timber.tag(TAG).i(
                                                "original edge jump settled ip=%s ALPN=%s rounds=%d rates=%s",
                                                learned.ip,
                                                learned.mode.id,
                                                rounds,
                                                roundRates.map { it.first.ip to it.second },
                                            )
                                            return@launch
                                        }
                                        route = learned
                                    } else {
                                        route = CronetInterceptor.selectOriginalImageRecovery(
                                            firstResponse,
                                            triedIps,
                                            currentProtocol,
                                        )
                                        if (route == null ||
                                            (route.ip == currentRoute?.ip && route.mode == currentRoute?.mode)
                                        ) {
                                            Timber.tag(TAG).i("original edge jump unavailable host=%s", request.url.host)
                                            return@launch
                                        }
                                    }
                                    if (!settle) {
                                        Timber.tag(TAG).i(
                                            "original edge jump probing ip=%s ALPN=%s round=%d",
                                            route.ip,
                                            route.mode.id,
                                            rounds + 1,
                                        )
                                        if (!verifyEdgeJump(request, route)) {
                                            Timber.tag(TAG).d(
                                                "original edge jump declined ip=%s ALPN=%s retryInSamples=%d",
                                                route.ip,
                                                route.mode.id,
                                                EDGE_JUMP_RETRY_SAMPLES,
                                            )
                                            triedIps += route.ip
                                            cooldown = EDGE_JUMP_RETRY_SAMPLES
                                            slowStreak = 0
                                            continue
                                        }
                                    }
                                    if (readPause?.isPaused == true || allComplete()) return@launch
                                    val switched = gate.switchTo(route)
                                    switchedEdge = true
                                    rounds++
                                    triedIps += route.ip
                                    if (settle) {
                                        Timber.tag(TAG).i(
                                            "original edge jump fixed ip=%s ALPN=%s rounds=%d rates=%s",
                                            route.ip,
                                            route.mode.id,
                                            rounds,
                                            roundRates.map { it.first.ip to it.second },
                                        )
                                        return@launch
                                    }
                                    Timber.tag(TAG).i(
                                        "original edge jump ip=%s ALPN=%s round=%d epoch=%d",
                                        route.ip,
                                        route.mode.id,
                                        rounds,
                                        switched.epoch,
                                    )
                                    currentRoute = route
                                    currentIp = route.ip
                                    currentProtocol = when (route.mode) {
                                        CronetAlpnMode.H3 -> Protocol.QUIC
                                        CronetAlpnMode.H2 -> Protocol.HTTP_2
                                        else -> Protocol.HTTP_1_1
                                    }
                                    peakRate = 0
                                    slowStreak = 0
                                    samples = 0
                                    cooldown = 0
                                    roundRecorded = false
                                    roundStartAt = System.nanoTime()
                                    roundStartBytes = progressBytes()
                                    lastAt = roundStartAt
                                    lastBytes = roundStartBytes
                                }
                            }
                        } finally {
                            edgeJumpActive.set(false)
                        }
                    }
                } else {
                    if (allowEdgeJump) {
                        Timber.tag(TAG).i(
                            "original edge jump disabled: no strong ETag or Last-Modified host=%s etag=%s lastModified=%s",
                            request.url.host,
                            etag,
                            lastModified,
                        )
                    }
                    null
                }
                try {
                    gate.register(firstCall, initialRound.epoch)
                    if (slices.size > 2) {
                        // Four-way transfers only read the first quarter from the original GET.
                        prefetchedBody?.pausePrefetchAt(head.end + 1)
                    }
                    val backs = slices.drop(1).map { slice ->
                        val coordinateStandby = slices.size == 2 && slice === tail
                        async(transferDispatcher) {
                            if (coordinateStandby) {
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
                                    Timber.tag(TAG).d("standby range start from=%d host=%s", midpoint, request.url.host)
                                }
                            }
                            val register: (Call) -> Unit = { call -> gate.register(call, initialRound.epoch) }
                            val isCurrent: () -> Boolean = { gate.round.epoch == initialRound.epoch }
                            val failure = tryRead {
                                readRangeWithRecovery(
                                    request = request,
                                    slice = slice,
                                    writeRange = writeRange,
                                    register = register,
                                    isRoundCurrent = isCurrent,
                                    edgeJumpActive = edgeJumpActive,
                                )
                            }
                            if (failure is StalledSlice && !slice.complete && gate.round.epoch == initialRound.epoch) {
                                tryRead {
                                    rescue(request, slice, failure, writeRange, register, isCurrent, edgeJumpActive)
                                }
                            }
                        }
                    }
                    val front = async(transferDispatcher) {
                        var stayedOnOriginal = false
                        val failure = tryRead {
                            stayedOnOriginal = readOriginalWithRecovery(
                                request = request,
                                call = firstCall,
                                input = originalInput,
                                from = 0,
                                slice = head,
                                writeRange = writeRange,
                                monitor = headMonitor,
                                register = { call -> gate.register(call, initialRound.epoch) },
                                isRoundCurrent = { gate.round.epoch == initialRound.epoch },
                                edgeJumpActive = edgeJumpActive,
                            )
                        }
                        if (failure != null) firstCall.cancel()
                        if (tailStartDelayMs > 0 && slices.size == 2) {
                            val cancelStandby = synchronized(standbyLock) {
                                frontDone = true
                                !backStarted
                            }
                            if (cancelStandby) backs.last().cancel()
                        }
                        failure == null && stayedOnOriginal
                    }

                    val originalAvailable = front.await()
                    if (slices.size > 1 && (tailStartDelayMs == 0L || synchronized(standbyLock) { backStarted })) {
                        backs.forEach { it.await() }
                    }

                    var seenRound = initialRound
                    while (!allComplete()) {
                        val round = gate.round
                        if (round !== seenRound && round.route != null) {
                            seenRound = round
                            val replacement = request.newBuilder()
                                .tag(CronetInterceptor.ImageEdgeAffinity::class.java, round.route)
                                .build()
                            coroutineScope {
                                slices.filter { !it.complete }.forEach { slice ->
                                    launch(transferDispatcher) {
                                        val register: (Call) -> Unit = { call -> gate.register(call, round.epoch) }
                                        val isCurrent: () -> Boolean = { gate.round.epoch == round.epoch }
                                        val failure = tryRead {
                                            readRangeWithRecovery(
                                                request = replacement,
                                                slice = slice,
                                                writeRange = writeRange,
                                                register = register,
                                                isRoundCurrent = isCurrent,
                                                edgeJumpActive = edgeJumpActive,
                                            )
                                        }
                                        if (gate.round.epoch != round.epoch) return@launch
                                        if (failure is StalledSlice && !slice.complete) {
                                            val rescued = tryRead {
                                                rescue(
                                                    replacement,
                                                    slice,
                                                    failure,
                                                    writeRange,
                                                    register,
                                                    isCurrent,
                                                    edgeJumpActive,
                                                )
                                            }
                                            if (rescued != null && gate.round.epoch == round.epoch) throw rescued
                                        } else if (failure != null && !slice.complete) {
                                            throw failure
                                        }
                                    }
                                }
                            }
                            continue
                        }
                        val roundEpoch = round.epoch
                        withContext(transferDispatcher) {
                            val canContinueTwoWay = slices.size == 2 && originalAvailable &&
                                !tail.complete && gate.round.epoch == roundEpoch
                            val canContinueNWay = slices.size > 2 && originalAvailable &&
                                !serverAcceptedRange.get() && serverRejectedRange.get() &&
                                slices.drop(1).all { it.next == it.start } &&
                                gate.round.epoch == roundEpoch
                            if (canContinueTwoWay) {
                                prefetchedBody?.resumePrefetch()
                                if (synchronized(standbyLock) { backStarted }) {
                                    Timber.tag(TAG).d("continue original from=%d host=%s", midpoint, request.url.host)
                                }
                                var stayedOnOriginal = false
                                val failure = tryRead {
                                    stayedOnOriginal = readOriginalWithRecovery(
                                        request = request,
                                        call = firstCall,
                                        input = originalInput,
                                        from = midpoint,
                                        slice = tail,
                                        writeRange = writeRange,
                                        monitor = headMonitor,
                                        register = { call -> gate.register(call, roundEpoch) },
                                        isRoundCurrent = { gate.round.epoch == roundEpoch },
                                        edgeJumpActive = edgeJumpActive,
                                    )
                                }
                                originalConsumed = failure == null && stayedOnOriginal
                                if (failure != null) firstCall.cancel()
                            } else if (canContinueNWay) {
                                prefetchedBody?.resumePrefetch()
                                Timber.tag(TAG).d(
                                    "continue original after range rejected from=%d host=%s",
                                    head.end + 1,
                                    request.url.host,
                                )
                                val remainingTail = Slice(head.end + 1, total - 1) { delta, _ ->
                                    var left = delta
                                    for (slice in slices.drop(1)) {
                                        if (left <= 0L) break
                                        val capacity = (slice.end + 1) - slice.next
                                        if (capacity <= 0L) continue
                                        val step = minOf(left, capacity)
                                        slice.advanceTo(slice.next + step)
                                        left -= step
                                    }
                                }
                                var stayedOnOriginal = false
                                val failure = tryRead {
                                    stayedOnOriginal = readOriginalWithRecovery(
                                        request = request,
                                        call = firstCall,
                                        input = originalInput,
                                        from = head.end + 1,
                                        slice = remainingTail,
                                        writeRange = writeRange,
                                        monitor = headMonitor,
                                        register = { call -> gate.register(call, roundEpoch) },
                                        isRoundCurrent = { gate.round.epoch == roundEpoch },
                                        edgeJumpActive = edgeJumpActive,
                                    )
                                }
                                originalConsumed = failure == null && stayedOnOriginal
                                if (failure != null) firstCall.cancel()
                            }
                            // Preserve the slices and request only gaps if the original socket stopped.
                            var interrupted = false
                            for (slice in slices) {
                                if (interrupted || slice.complete) continue
                                Timber.tag(TAG).d(
                                    "fill gap from=%d to=%d host=%s",
                                    slice.next,
                                    slice.end,
                                    request.url.host,
                                )
                                try {
                                    readRangeWithRecovery(
                                        request = request,
                                        slice = slice,
                                        writeRange = writeRange,
                                        register = { call -> gate.register(call, roundEpoch) },
                                        isRoundCurrent = { gate.round.epoch == roundEpoch },
                                        edgeJumpActive = edgeJumpActive,
                                    )
                                } catch (failure: IOException) {
                                    if (gate.round.epoch != roundEpoch) {
                                        interrupted = true
                                    } else {
                                        throw failure
                                    }
                                }
                            }
                        }
                        if (gate.round.epoch != roundEpoch) continue
                        break
                    }
                } finally {
                    watcher?.cancelAndJoin()
                }
            }
        } finally {
            offsets = computeOffsets(slices, midpoint)
            if (!originalConsumed) firstCall.cancel()
        }
    }

    private fun computeOffsets(slices: List<Slice>, midpoint: Long): Offsets {
        val head = slices.first()
        if (slices.size == 1) {
            val received = head.next
            return if (received <= midpoint) Offsets(received, midpoint) else Offsets(midpoint, received)
        }
        if (slices.size == 2) return Offsets(head.next, slices.last().next)
        val headEnd = if (head.complete) slices[1].next else head.next
        val middle = slices[2]
        val tailEnd = if (middle.complete) slices[3].next else maxOf(midpoint, middle.next)
        return Offsets(headEnd, tailEnd, slices.map { it.next })
    }

    private class Slice(val start: Long, val end: Long, private val progress: (Long, Boolean) -> Unit) {
        @Volatile var next = start
        private var reported = start
        val complete: Boolean get() = next > end

        fun advanceTo(offset: Long) {
            next = maxOf(next, offset)
            if (next > reported) {
                val delta = next - reported
                reported = next
                progress(delta, complete)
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
        isRoundCurrent: () -> Boolean = { true },
        edgeJumpActive: AtomicBoolean? = null,
    ) {
        Timber.tag("PixivImageRanges").d(
            "range rescue phase=%s from=%d to=%d host=%s",
            stall.phase,
            slice.next,
            slice.end,
            request.url.host,
        )
        readRangeWithRecovery(
            request = request,
            slice = slice,
            writeRange = writeRange,
            register = register,
            isRoundCurrent = isRoundCurrent,
            edgeJumpActive = edgeJumpActive,
            forceFirstFresh = true,
        )
    }

    private suspend fun readOriginalWithRecovery(
        request: Request,
        call: Call,
        input: InputStream,
        from: Long,
        slice: Slice,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
        monitor: LowSpeedMonitor,
        useHeaderWatchdog: Boolean = true,
        register: (Call) -> Unit = {},
        isRoundCurrent: () -> Boolean = { true },
        edgeJumpActive: AtomicBoolean? = null,
    ): Boolean {
        val readPause = request.tag(ImageReadPause::class.java)
        val canMonitor = allowConnectionRecovery && total >= MIN_LOW_SPEED_RECOVERY_BYTES
        val lowSpeedTriggered = AtomicBoolean(false)
        if (canMonitor && from == 0L) {
            monitor.beginAttempt(System.nanoTime(), from)
        }
        val readFailure = coroutineScope {
            val speedWatcher = if (canMonitor) {
                launch(Dispatchers.Default) {
                    while (!slice.complete) {
                        readPause?.awaitResume()
                        delay(lowSpeedPolicy.sampleIntervalMs)
                        if (slice.complete) return@launch
                        if (readPause?.isPaused == true || readPause?.isThrottled() == true ||
                            edgeJumpActive?.get() == true
                        ) {
                            monitor.pauseTick(System.nanoTime(), slice.next)
                            continue
                        }
                        if (serverRejectedRange.get()) return@launch
                        if (!acceptRangesBytes && !serverAcceptedRange.get()) {
                            // Do not cancel the original 200 stream before Range support is confirmed.
                            monitor.pauseTick(System.nanoTime(), slice.next)
                            continue
                        }
                        val remaining = slice.end - slice.next + 1
                        when (val verdict = monitor.sample(System.nanoTime(), slice.next, remaining)) {
                            is LowSpeedMonitor.Verdict.Reconnect -> {
                                Timber.tag(TAG).i(
                                    "low-speed reconnect original host=%s range=%d-%d rate=%dB/s peak=%dB/s attempt=%d reason=%s",
                                    request.url.host,
                                    slice.next,
                                    slice.end,
                                    verdict.rateBps,
                                    verdict.peakRateBps,
                                    verdict.attempt,
                                    verdict.reason,
                                )
                                lowSpeedTriggered.set(true)
                                call.cancel()
                                return@launch
                            }
                            LowSpeedMonitor.Verdict.SettledNoImprovement -> return@launch
                            LowSpeedMonitor.Verdict.KeepReading -> Unit
                        }
                    }
                }
            } else {
                null
            }
            try {
                tryRead { readOriginal(call, input, from, slice, writeRange) }
            } finally {
                speedWatcher?.cancel()
            }
        }
        if (readFailure == null) return true
        if (lowSpeedTriggered.get() && !slice.complete && !serverRejectedRange.get() && isRoundCurrent()) {
            call.cancel()
            lowSpeedReconnects.incrementAndGet()
            readRangeWithRecovery(
                request = request,
                slice = slice,
                writeRange = writeRange,
                useHeaderWatchdog = useHeaderWatchdog,
                register = register,
                isRoundCurrent = isRoundCurrent,
                edgeJumpActive = edgeJumpActive,
                forceFirstFresh = true,
                existingMonitor = monitor,
            )
            return false
        }
        throw readFailure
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

    private suspend fun readRangeWithRecovery(
        request: Request,
        slice: Slice,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
        useHeaderWatchdog: Boolean = true,
        register: (Call) -> Unit = {},
        isRoundCurrent: () -> Boolean = { true },
        edgeJumpActive: AtomicBoolean? = null,
        forceFirstFresh: Boolean = false,
        existingMonitor: LowSpeedMonitor? = null,
    ) {
        val monitor = existingMonitor ?: LowSpeedMonitor(lowSpeedPolicy)
        var forceFresh = forceFirstFresh
        while (!slice.complete) {
            val lowSpeedTriggered = AtomicBoolean(false)
            val failure = tryRead {
                readRangeOnce(
                    request = request,
                    slice = slice,
                    writeRange = writeRange,
                    useHeaderWatchdog = useHeaderWatchdog,
                    register = register,
                    edgeJumpActive = edgeJumpActive,
                    forceFresh = forceFresh,
                    monitor = monitor,
                    lowSpeedTriggered = lowSpeedTriggered,
                )
            }
            if (failure == null) return
            if (lowSpeedTriggered.get() && !slice.complete && !serverRejectedRange.get() && isRoundCurrent()) {
                lowSpeedReconnects.incrementAndGet()
                forceFresh = true
                continue
            }
            throw failure
        }
    }

    private suspend fun readRangeOnce(
        request: Request,
        slice: Slice,
        writeRange: (InputStream, LongRange, (Int) -> Unit) -> Unit,
        useHeaderWatchdog: Boolean,
        register: (Call) -> Unit,
        edgeJumpActive: AtomicBoolean?,
        forceFresh: Boolean,
        monitor: LowSpeedMonitor,
        lowSpeedTriggered: AtomicBoolean,
    ) {
        val range = slice.next..slice.end
        val readPause = request.tag(ImageReadPause::class.java)
        readPause?.awaitResume()
        val timing = ImageRangeRequestTiming()
        val useFresh = forceFresh || hostThrottleMemory?.isThrottled(request.url.host) == true
        val callFactory = if (useFresh) freshClient else client
        val call = callFactory.newCall(
            request.newBuilder()
                .header("Range", "bytes=${range.first}-${range.last}")
                .header("Accept-Encoding", "identity")
                .tag(ImageRangeRequestTiming::class.java, timing)
                .apply {
                    if (useFresh) FreshConnectionFactory.markFreshRequest(this)
                    val validator = etag ?: lastModified
                    if (validator == null) removeHeader("If-Range") else header("If-Range", validator)
                }
                .build(),
        )
        register(call)
        val canMonitor = allowConnectionRecovery && total >= MIN_LOW_SPEED_RECOVERY_BYTES
        val bodyStarted = CompletableDeferred<Unit>()
        coroutineScope {
            val speedWatcher = if (canMonitor) {
                launch(Dispatchers.Default) {
                    bodyStarted.await()
                    while (!slice.complete) {
                        readPause?.awaitResume()
                        delay(lowSpeedPolicy.sampleIntervalMs)
                        if (slice.complete) return@launch
                        if (readPause?.isPaused == true || readPause?.isThrottled() == true ||
                            edgeJumpActive?.get() == true
                        ) {
                            monitor.pauseTick(System.nanoTime(), slice.next)
                            continue
                        }
                        val remaining = slice.end - slice.next + 1
                        val verdict = monitor.sample(System.nanoTime(), slice.next, remaining)
                        if (monitor.consumeValidatedSpeedup()) {
                            hostThrottleMemory?.markThrottled(request.url.host)
                            Timber.tag(TAG).i(
                                "low-speed recovery verified speedup host=%s range=%d-%d",
                                request.url.host,
                                slice.next,
                                slice.end,
                            )
                        }
                        when (verdict) {
                            is LowSpeedMonitor.Verdict.Reconnect -> {
                                Timber.tag(TAG).i(
                                    "low-speed reconnect slice host=%s range=%d-%d rate=%dB/s peak=%dB/s attempt=%d reason=%s",
                                    request.url.host,
                                    slice.next,
                                    slice.end,
                                    verdict.rateBps,
                                    verdict.peakRateBps,
                                    verdict.attempt,
                                    verdict.reason,
                                )
                                lowSpeedTriggered.set(true)
                                call.cancel()
                                return@launch
                            }
                            LowSpeedMonitor.Verdict.SettledNoImprovement -> {
                                Timber.tag(TAG).i(
                                    "low-speed recovery settled host=%s range=%d-%d",
                                    request.url.host,
                                    slice.next,
                                    slice.end,
                                )
                                return@launch
                            }
                            LowSpeedMonitor.Verdict.KeepReading -> Unit
                        }
                    }
                }
            } else {
                null
            }
            try {
                val read = {
                    rangeRequests.incrementAndGet()
                    call.execute().use { response ->
                        timing.responseReceived()
                        val rangeHeader = StageStore.parseContentRange(response.header("Content-Range"))
                        if (response.code == 200 || response.code == 416) {
                            if (!serverAcceptedRange.get()) serverRejectedRange.set(true)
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
                        serverAcceptedRange.set(true)
                        if (canMonitor) {
                            monitor.beginAttempt(System.nanoTime(), slice.next)
                            bodyStarted.complete(Unit)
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
                if (useHeaderWatchdog) readWithWatchdog(call, timing, read) else call.readCancellable(read)
                if (canMonitor && monitor.onAttemptFinished(System.nanoTime(), slice.next)) {
                    hostThrottleMemory?.markThrottled(request.url.host)
                    Timber.tag(TAG).i(
                        "low-speed recovery verified fast finish host=%s range=%d-%d",
                        request.url.host,
                        range.first,
                        range.last,
                    )
                }
            } catch (failure: IOException) {
                // If framing failed at EOF, the last attempt did not produce a valid complete range.
                if (slice.complete && (failure is InvalidImageRange || !call.isCanceled())) slice.next = range.first
                throw failure
            } finally {
                speedWatcher?.cancel()
            }
        }
    }

    internal suspend fun verifyEdgeJump(request: Request, route: CronetInterceptor.ImageEdgeAffinity): Boolean {
        val validator = etag ?: lastModified ?: return false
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
            val failure = tryRead {
                probe.readCancellable {
                    probe.execute().use { response ->
                        if (response.request.url == request.url && matchesEdgeJumpProbe(response, etag, lastModified, total)) {
                            val input = response.body?.byteStream()
                            valid = input != null && input.read() >= 0 && input.read() == -1
                        } else {
                            Timber.tag(TAG).i(
                                "original edge jump probe mismatch ip=%s code=%d etag=%s lastModified=%s contentRange=%s total=%d",
                                route.ip,
                                response.code,
                                response.header("ETag"),
                                response.header("Last-Modified"),
                                response.header("Content-Range"),
                                total,
                            )
                        }
                    }
                }
            }
            if (failure != null) {
                Timber.tag(TAG).i("original edge jump probe failed ip=%s error=%s", route.ip, failure.message)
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
        private const val TAG = "PixivImageRanges"
        private const val PROGRESS_INTERVAL_BYTES = 64L * 1024
        internal const val STANDBY_SPLIT_THRESHOLD_BYTES = 256L * 1024
        internal const val STANDBY_TAIL_DELAY_MS = 350L
        internal const val NON_DIRECT_MEDIUM_TAIL_DELAY_MS = 600L
        private const val EDGE_JUMP_SAMPLE_MS = 1_000L
        private const val EDGE_JUMP_SLOW_STREAK = 2
        private const val EDGE_JUMP_WARMUP_SAMPLES = 2
        private const val EDGE_JUMP_PEAK_MIN_RATE = 64L * 1024
        private const val EDGE_JUMP_FLOOR_RATE = 256L * 1024
        private const val EDGE_JUMP_SLOW_PERCENT = 30L
        private const val EDGE_JUMP_RETRY_SAMPLES = 3
        private const val EDGE_JUMP_MAX_ROUNDS = 2
        private const val EDGE_JUMP_PROBE_MS = 2_500L
        internal const val FOUR_WAY_MIN_BYTES = 1024L * 1024
        internal const val NON_DIRECT_FOUR_WAY_MIN_BYTES = 4L * 1024 * 1024
        internal const val MIN_LOW_SPEED_RECOVERY_BYTES = 256L * 1024
        private val transferDispatcher = Dispatchers.IO

        internal fun policyFor(total: Long, directConnect: Boolean): SplitPolicy = when {
            total < STANDBY_SPLIT_THRESHOLD_BYTES -> SplitPolicy(
                tailStartDelayMs = STANDBY_TAIL_DELAY_MS,
                fourWayMinBytes = if (directConnect) FOUR_WAY_MIN_BYTES else NON_DIRECT_FOUR_WAY_MIN_BYTES,
            )
            !directConnect && total < NON_DIRECT_FOUR_WAY_MIN_BYTES -> SplitPolicy(
                tailStartDelayMs = NON_DIRECT_MEDIUM_TAIL_DELAY_MS,
                fourWayMinBytes = NON_DIRECT_FOUR_WAY_MIN_BYTES,
            )
            else -> SplitPolicy(
                tailStartDelayMs = 0L,
                fourWayMinBytes = if (directConnect) FOUR_WAY_MIN_BYTES else NON_DIRECT_FOUR_WAY_MIN_BYTES,
            )
        }

        private fun resolveSliceCount(total: Long, fourWayMinBytes: Long, maxSlices: Int): Int = when {
            maxSlices <= 1 || total < 2 -> 1
            maxSlices >= 4 && total >= fourWayMinBytes && total >= 4 -> 4
            else -> 2
        }

        private fun sliceBoundariesForCount(total: Long, sliceCount: Int): List<Long> = when (sliceCount) {
            1 -> listOf(0L, total)
            4 -> sliceBoundaries(total, fourWay = true)
            else -> sliceBoundaries(total, fourWay = false)
        }

        private fun sliceBoundaries(total: Long, fourWay: Boolean): List<Long> {
            val midpoint = total / 2
            return if (fourWay) {
                listOf(0, midpoint / 2, midpoint, midpoint + (total - midpoint) / 2, total)
            } else {
                listOf(0, midpoint, total)
            }
        }

        internal fun matchesEdgeJumpProbe(
            response: Response,
            etag: String?,
            lastModified: String?,
            total: Long,
        ): Boolean {
            if (response.code != 206 || !response.hasIdentityEncoding()) return false
            if (StageStore.parseContentRange(response.header("Content-Range")) != StageStore.ContentRange(0, 0, total)) {
                return false
            }
            return if (etag != null) {
                response.header("ETag") == etag
            } else {
                lastModified != null && response.header("Last-Modified") == lastModified
            }
        }

        fun from(
            client: Call.Factory,
            response: Response,
            allowEdgeJump: Boolean = false,
            directConnect: Boolean = true,
            maxSlices: Int = 4,
            allowConnectionRecovery: Boolean = true,
            lowSpeedPolicy: LowSpeedPolicy = LowSpeedPolicy(),
            hostThrottleMemory: HostThrottleMemory? = null,
        ): ParallelRangeTransfer? {
            if (response.code != 200 || response.cacheResponse != null || !response.hasIdentityEncoding() ||
                response.request.header("Range") != null ||
                response.header("Accept-Ranges").equals("none", ignoreCase = true)
            ) {
                return null
            }
            val total = response.body?.contentLength() ?: return null
            if (total < 2) return null
            val etag = response.header("ETag")?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' }
            val lastModified = response.header("Last-Modified")?.takeIf { it.isNotBlank() }
            val hostThrottled = hostThrottleMemory?.isThrottled(response.request.url.host) == true
            val policy = policyFor(total, directConnect || hostThrottled)
            return ParallelRangeTransfer(
                client = client,
                total = total,
                headerWaitMs = headerWaitMs(response),
                etag = etag,
                tailStartDelayMs = policy.tailStartDelayMs,
                lastModified = lastModified,
                allowEdgeJump = allowEdgeJump && directConnect && ImageHostManager.isCloudflareEdgeMode(),
                fourWayMinBytes = policy.fourWayMinBytes,
                maxSlices = maxSlices,
                acceptRangesBytes = response.header("Accept-Ranges").equals("bytes", ignoreCase = true),
                allowConnectionRecovery = allowConnectionRecovery,
                lowSpeedPolicy = lowSpeedPolicy,
                hostThrottleMemory = hostThrottleMemory,
            )
        }

        fun headerWaitMs(response: Response): Long =
            (response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(0)

        private fun Response.hasIdentityEncoding(): Boolean =
            header("Content-Encoding")?.equals("identity", ignoreCase = true) != false
    }
}
