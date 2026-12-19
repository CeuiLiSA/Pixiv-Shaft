package ceui.lisa.core

import java.io.IOException
import timber.log.Timber

/** Times the InputStream given to Glide. An active read can include OkHttp buffering and TLS I/O. */
internal class PixivImageBodyReadLog(
    private val traceId: String,
    private val contentLength: Long,
    private val bufferedBytes: () -> Long = { -1L },
    private val clockNs: () -> Long = System::nanoTime,
) {
    private data class Stall(
        val offsetBytes: Long,
        val durationNs: Long,
        val bytes: Long,
        val readWindow: ReadWindow? = null,
    )

    private data class ReadWindow(
        val startedAtNs: Long,
        val requestedBytes: Long,
        val bufferedBefore: Long,
        val bufferedAfter: Long,
    )

    private val openedAtNs = now()
    private var firstReadAtNs: Long? = null
    private var firstDataAtNs: Long? = null
    private var lastReadEndNs: Long? = null
    private var activeReadNs = 0L
    private var consumerGapNs = 0L
    private var readCalls = 0
    private var skipCalls = 0
    private var readBytes = 0L
    private var skippedBytes = 0L
    private var reachedEof = false
    private var readError: String? = null
    private var slowReadCount = 0
    private var slowGapCount = 0
    private val slowReads = mutableListOf<Stall>()
    private val slowGaps = mutableListOf<Stall>()

    fun now(): Long = clockNs()

    fun bufferSize(): Long = bufferedBytes()

    fun readFinished(
        startedAtNs: Long,
        requestedBytes: Long,
        bufferedBefore: Long,
        count: Long,
        skip: Boolean,
        failure: IOException? = null,
    ) {
        val endedAtNs = now()
        val durationNs = endedAtNs - startedAtNs
        val offset = readBytes + skippedBytes
        if (firstReadAtNs == null) firstReadAtNs = startedAtNs
        lastReadEndNs?.let { previousEnd ->
            val gapNs = startedAtNs - previousEnd
            consumerGapNs += gapNs
            if (gapNs >= STALL_NS) {
                slowGapCount++
                collect(slowGaps, Stall(offset, gapNs, 0))
            }
        }
        lastReadEndNs = endedAtNs
        activeReadNs += durationNs
        if (durationNs >= STALL_NS) {
            slowReadCount++
            val window = ReadWindow(startedAtNs, requestedBytes, bufferedBefore, bufferSize())
            collect(slowReads, Stall(offset, durationNs, count, window))
        }
        if (skip) {
            skipCalls++
            skippedBytes += count.coerceAtLeast(0)
        } else {
            readCalls++
            if (count > 0) {
                if (firstDataAtNs == null) firstDataAtNs = endedAtNs
                readBytes += count
            } else if (count == -1L) {
                reachedEof = true
            }
        }
        if (failure != null) readError = failure.javaClass.simpleName
    }

    fun closed(startedAtNs: Long) {
        val closedAtNs = now()
        val firstReadDelayMs = firstReadAtNs?.let { ms(it - openedAtNs) } ?: "-"
        val firstDataDelayMs = firstDataAtNs?.let { ms(it - openedAtNs) } ?: "-"
        val lastReadToCloseMs = lastReadEndNs?.let { ms(startedAtNs - it) } ?: "-"
        Timber.tag("PixivImageBodyRead").d(
            "trace=$traceId readCalls=$readCalls skipCalls=$skipCalls readBytes=$readBytes " +
                "skippedBytes=$skippedBytes contentLength=$contentLength eof=$reachedEof error=${readError ?: "-"} " +
                "streamReadyAtMs=${ms(openedAtNs)} firstReadDelayMs=$firstReadDelayMs firstDataDelayMs=$firstDataDelayMs " +
                "activeReadMs=${ms(activeReadNs)} consumerGapMs=${ms(consumerGapNs)} " +
                "lastReadToCloseMs=$lastReadToCloseMs closeMs=${ms(closedAtNs - startedAtNs)} " +
                "slowReadCount=$slowReadCount slowGapCount=$slowGapCount " +
                "topReads=${summarize(slowReads)} topGaps=${summarize(slowGaps)} " +
                "topReadWindows=${summarizeReadWindows()}",
        )
    }

    private fun collect(stalls: MutableList<Stall>, stall: Stall) {
        stalls.add(stall)
        stalls.sortByDescending { it.durationNs }
        if (stalls.size > 3) stalls.removeAt(stalls.lastIndex)
    }

    // offset in the body, elapsed milliseconds, bytes returned by the read.
    private fun summarize(stalls: List<Stall>): String =
        stalls.joinToString(",") { "${it.offsetBytes}:${ms(it.durationNs)}:${it.bytes}" }.ifEmpty { "-" }

    // Body offset, read start/end (monotonic ms), requested bytes, buffered bytes before/after.
    private fun summarizeReadWindows(): String = slowReads.joinToString(",") { stall ->
        val window = checkNotNull(stall.readWindow)
        "${stall.offsetBytes}:${ms(window.startedAtNs)}:${ms(window.startedAtNs + stall.durationNs)}:" +
            "${window.requestedBytes}:${window.bufferedBefore}:${window.bufferedAfter}"
    }.ifEmpty { "-" }

    private fun ms(ns: Long): Long = ns / 1_000_000

    private companion object {
        const val STALL_NS = 100_000_000L
    }
}
