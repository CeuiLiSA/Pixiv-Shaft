package ceui.pixiv.download

import ceui.lisa.http.isReadTimeoutFailure
import ceui.pixiv.imageloader.ImageReadPause
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/** Race one backup GET when the first request takes too long to receive headers. */
internal class ImageHeaderHedgeCall(
    private val factory: Call.Factory,
    private val originalRequest: Request,
    private var primary: Call? = null,
) : Call {
    private val lock = Any()
    private val primaryCall: Call = primary ?: factory.newCall(
        originalRequest.newBuilder()
            .tag(ImageRangeRequestTiming::class.java, ImageRangeRequestTiming(onRequestSent = ::onPrimaryRequestSent))
            .build(),
    ).also { primary = it }
    private var backup: Call? = null
    private var timer: Job? = null
    private var activeRace: Callback? = null
    private var activeCallback: Callback? = null
    private var executed = false
    private var canceled = false
    private var finished = false
    private var failures = 0

    override fun request(): Request = primaryCall.request()

    override fun timeout() = primaryCall.timeout()

    override fun enqueue(responseCallback: Callback) {
        val race = object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                synchronized(lock) {
                    if (finished) return
                    failures++
                    if (!canceled && failures == 1) {
                        if (backup != null) return
                        if (isReadTimeoutFailure(e)) {
                            timer?.cancel()
                            timer = scheduleBackup(0, this)
                            return
                        }
                    }
                    finished = true
                    timer?.cancel()
                }
                responseCallback.onFailure(this@ImageHeaderHedgeCall, e)
            }

            override fun onResponse(call: Call, response: Response) {
                val accepted = synchronized(lock) {
                    if (finished || canceled) {
                        false
                    } else {
                        finished = true
                        // Cancel the timer only if it is still waiting to start the backup.
                        if (backup == null) timer?.cancel()
                        true
                    }
                }
                if (!accepted) {
                    response.close()
                    if (isCanceled()) onFailure(call, IOException("Image request canceled"))
                    return
                }
                if (call === primaryCall) backup?.cancel() else primaryCall.cancel()
                responseCallback.onResponse(this@ImageHeaderHedgeCall, response)
            }
        }

        synchronized(lock) {
            check(!executed) { "Already executed" }
            executed = true
            activeRace = race
            activeCallback = responseCallback
            primaryCall.enqueue(race)
        }
    }

    private fun onPrimaryRequestSent() {
        synchronized(lock) {
            if (finished || canceled || backup != null || timer != null) return
            val race = activeRace ?: return
            timer = scheduleBackup(HEADER_STALL_MS, race)
        }
    }

    private fun scheduleBackup(delayMs: Long, race: Callback): Job = CoroutineScope(Dispatchers.Default).launch {
        if (delayMs > 0) delay(delayMs)
        originalRequest.tag(ImageReadPause::class.java)?.awaitResume()
        val extra = synchronized(lock) {
            if (finished || canceled || backup != null) return@launch
            factory.newCall(originalRequest.newBuilder().tag(Backup::class.java, Backup()).build())
                .also { backup = it }
        }
        Timber.tag("PixivImageRanges").d("header hedge host=%s", originalRequest.url.host)
        extra.enqueue(race)
    }

    override fun execute(): Response {
        val result = CompletableFuture<Response>()
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.completeExceptionally(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (!result.complete(response)) response.close()
            }
        })
        return try {
            result.get()
        } catch (interrupted: InterruptedException) {
            cancel()
            if (!result.cancel(false)) result.thenAccept { it.close() }
            throw InterruptedIOException("Interrupted while waiting for image headers").apply { initCause(interrupted) }
        } catch (failure: ExecutionException) {
            throw failure.cause as IOException
        }
    }

    override fun cancel() {
        val pendingCallback: Callback?
        val extra = synchronized(lock) {
            canceled = true
            timer?.cancel()
            val activeBackup = backup
            if (!finished && failures > 0 && activeBackup == null) {
                finished = true
                pendingCallback = activeCallback
            } else {
                pendingCallback = null
            }
            activeBackup
        }
        primaryCall.cancel()
        extra?.cancel()
        pendingCallback?.onFailure(this, IOException("Canceled"))
    }

    override fun isCanceled(): Boolean = synchronized(lock) { canceled }

    override fun isExecuted(): Boolean = synchronized(lock) { executed }

    override fun clone(): Call = ImageHeaderHedgeCall(factory, originalRequest)

    internal class Backup

    companion object {
        const val HEADER_STALL_MS = 1_500L
    }
}
