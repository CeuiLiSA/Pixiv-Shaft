package ceui.lisa.http

import android.content.Context
import ceui.lisa.activities.Shaft
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import okhttp3.Authenticator
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.NetworkException
import org.chromium.net.UploadDataProviders
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import timber.log.Timber

/**
 * 专用于第一方域名（`pixshaft.com` / `*.pixshaft.com`）的轻量 Cronet 拦截器：
 * - 独立于 [CronetEdgeRouter]，不受 Pixiv 直连开关与 Pixiv 边缘 IP 容灾影响；
 * - 仅启用 HTTP/2 + HTTP/1.1（关闭 QUIC），保留 Cronet BoringSSL 的 `X25519MLKEM768` 后量子混合密钥交换；
 * - 遵循 [CfPreferredEdgeStore] 优选 IP（未配置时走系统 DNS）；
 * - 1:1 对齐 OkHttp 的超时（connect / write / read / call）、重定向（`followRedirects`）、失败重试（`retryOnConnectionFailure`）与流式响应语义。
 */
class FirstPartyCronetInterceptor(
    private val contextProvider: () -> Context? = { Shaft.getContext() },
    private val followRedirects: Boolean = true,
    private val retryOnConnectionFailure: Boolean = true,
    private val authenticator: Authenticator = Authenticator.NONE,
    private val engineProvider: EngineProvider = DefaultEngineProvider,
) : Interceptor {

    constructor(
        context: Context,
        followRedirects: Boolean = true,
        retryOnConnectionFailure: Boolean = true,
        authenticator: Authenticator = Authenticator.NONE,
        engineProvider: EngineProvider = DefaultEngineProvider,
    ) : this(
        contextProvider = { context },
        followRedirects = followRedirects,
        retryOnConnectionFailure = retryOnConnectionFailure,
        authenticator = authenticator,
        engineProvider = engineProvider,
    )

    interface EngineHandle {
        val engine: CronetEngine
        fun release()
    }

    interface EngineProvider {
        fun acquire(context: Context): EngineHandle?
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val initialRequest = chain.request()
        if (!shouldInterceptHost(initialRequest.url.host)) {
            return chain.proceed(initialRequest)
        }
        val context = contextProvider() ?: return chain.proceed(initialRequest)

        val callDeadlineNanos = computeCallDeadlineNanos(chain)
        var currentRequest = initialRequest
        var priorResponse: Response? = null
        var followUpCount = 0

        while (true) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            if (callDeadlineNanos != null && System.nanoTime() >= callDeadlineNanos) {
                throw InterruptedIOException("timeout")
            }
            val result = executeWithRetries(chain, context, currentRequest, callDeadlineNanos)
            val response = attachPriorResponse(result.response, priorResponse)
            if (result.handledByFallback) {
                return response
            }

            val crossOriginLocation = result.crossOriginRedirectUrl
            if (crossOriginLocation != null) {
                val nextRequest = buildCrossOriginRedirectRequest(response, crossOriginLocation)
                    ?: return response
                if (chain.call().isCanceled()) {
                    response.body?.close()
                    throw IOException("Canceled")
                }
                if (callDeadlineNanos != null && System.nanoTime() >= callDeadlineNanos) {
                    response.body?.close()
                    throw InterruptedIOException("timeout")
                }
                if (++followUpCount > MAX_FOLLOW_UPS) {
                    response.body?.close()
                    throw ProtocolException("Too many follow-up requests: $followUpCount")
                }
                priorResponse = response.newBuilder().body(null).build()
                response.body?.close()
                if (!shouldInterceptHost(nextRequest.url.host)) {
                    return attachPriorResponse(chain.proceed(nextRequest), priorResponse)
                }
                currentRequest = nextRequest
                continue
            }

            if (response.code != 401 ||
                authenticator === Authenticator.NONE ||
                !isSameOrigin(initialRequest.url, response.request.url)
            ) {
                return response
            }
            val followUp =
                try {
                    authenticator.authenticate(null, response)
                } catch (t: Throwable) {
                    response.body?.close()
                    throw t
                } ?: return response
            if (followUp.body?.isOneShot() == true ||
                !isSameOrigin(initialRequest.url, followUp.url) ||
                !shouldInterceptHost(followUp.url.host)
            ) {
                return response
            }
            if (chain.call().isCanceled()) {
                response.body?.close()
                throw IOException("Canceled")
            }
            if (callDeadlineNanos != null && System.nanoTime() >= callDeadlineNanos) {
                response.body?.close()
                throw InterruptedIOException("timeout")
            }
            if (++followUpCount > MAX_FOLLOW_UPS) {
                response.body?.close()
                throw ProtocolException("Too many follow-up requests: $followUpCount")
            }
            priorResponse = response.newBuilder().body(null).build()
            response.body?.close()
            currentRequest = followUp
        }
    }

    private data class AttemptResult(
        val response: Response,
        val crossOriginRedirectUrl: String? = null,
        val handledByFallback: Boolean = false,
    )

    private fun executeWithRetries(
        chain: Interceptor.Chain,
        context: Context,
        request: Request,
        callDeadlineNanos: Long?,
    ): AttemptResult {
        val canRetryBody = request.body == null || !request.body!!.isOneShot()
        val maxAttempts = if (retryOnConnectionFailure && canRetryBody) 2 else 1

        var attempt = 0
        while (true) {
            attempt++
            val handle =
                engineProvider.acquire(context)
                    ?: return AttemptResult(response = chain.proceed(request), handledByFallback = true)
            try {
                return executeAttempt(chain, request, handle, callDeadlineNanos)
            } catch (e: PreResponseFailure) {
                val hasBudget = callDeadlineNanos == null || System.nanoTime() < callDeadlineNanos
                val shouldRetry =
                    attempt < maxAttempts &&
                        !chain.call().isCanceled() &&
                        hasBudget &&
                        isRetryablePreResponseError(e.causeError)
                if (!shouldRetry) {
                    throw e.causeError
                }
                Timber.tag(TAG).d(
                    "↻ retry %s %s (%s)",
                    request.method,
                    request.url.encodedPath,
                    e.causeError.message,
                )
            }
        }
    }

    private fun executeAttempt(
        chain: Interceptor.Chain,
        request: Request,
        handle: EngineHandle,
        callDeadlineNanos: Long?,
    ): AttemptResult {
        val handleReleased = AtomicBoolean(false)
        fun releaseHandleOnce() {
            if (handleReleased.compareAndSet(false, true)) {
                handle.release()
            }
        }

        var requestStarted = false
        var responseHandedOff = false
        var activeUrlRequest: UrlRequest? = null
        var activeStreamingSource: CronetStreamingSource? = null
        try {
            val url = request.url.toString()
            val method = request.method
            val startNanos = System.nanoTime()

            val headersLatch = CountDownLatch(1)
            val callbackLock = Any()
            var headersSettled = false
            var responseInfo: UrlResponseInfo? = null
            var preResponseError: IOException? = null
            var redirectStopped = false
            var responseStarted = false
            var crossOriginRedirectTarget: String? = null
            val urlRequestRef = AtomicReference<UrlRequest?>(null)

            val currentHopUrl = AtomicReference(request.url)
            val effectiveMethodRef = AtomicReference(method)
            val droppedBodyOnRedirect = AtomicBoolean(false)
            val hopGeneration = AtomicInteger(0)
            val hopLock = Any()
            val phaseTimedOutHop = AtomicInteger(-1)

            val readTimeoutMs = chain.readTimeoutMillis().toLong()
            val streamingSource =
                CronetStreamingSource(
                    readTimeoutMs = readTimeoutMs,
                    callDeadlineNanos = callDeadlineNanos,
                    isCallCanceled = { chain.call().isCanceled() },
                    onCancelRequest = { urlRequestRef.get()?.cancel() },
                )
            activeStreamingSource = streamingSource

            val callback =
                object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        req: UrlRequest,
                        info: UrlResponseInfo,
                        newLocationUrl: String,
                    ) {
                        if (followRedirects) {
                            val hopUrl = currentHopUrl.get()
                            val resolvedTarget =
                                hopUrl.resolve(newLocationUrl) ?: newLocationUrl.toHttpUrlOrNull()
                            if (resolvedTarget != null && isSameOrigin(hopUrl, resolvedTarget)) {
                                synchronized(hopLock) {
                                    if (phaseTimedOutHop.get() == hopGeneration.get()) {
                                        return
                                    }
                                    val status = info.httpStatusCode
                                    val curMethod = effectiveMethodRef.get()
                                    if (shouldConvertRedirectToGet(status, curMethod)) {
                                        effectiveMethodRef.set("GET")
                                        droppedBodyOnRedirect.set(true)
                                    }
                                    currentHopUrl.set(resolvedTarget)
                                    hopGeneration.incrementAndGet()
                                    req.followRedirect()
                                }
                                return
                            }
                        }
                        val settledHere =
                            synchronized(callbackLock) {
                                if (headersSettled) {
                                    false
                                } else {
                                    headersSettled = true
                                    responseInfo = info
                                    redirectStopped = true
                                    if (followRedirects) {
                                        crossOriginRedirectTarget = newLocationUrl
                                    }
                                    true
                                }
                            }
                        if (settledHere) {
                            headersLatch.countDown()
                            req.cancel()
                        }
                    }

                    override fun onResponseStarted(req: UrlRequest, info: UrlResponseInfo) {
                        val shouldStartRead =
                            synchronized(callbackLock) {
                                if (headersSettled) {
                                    false
                                } else {
                                    headersSettled = true
                                    responseInfo = info
                                    responseStarted = true
                                    true
                                }
                            }
                        if (shouldStartRead) {
                            headersLatch.countDown()
                            req.read(ByteBuffer.allocateDirect(READ_BUFFER_BYTES))
                        }
                    }

                    override fun onReadCompleted(
                        req: UrlRequest,
                        info: UrlResponseInfo,
                        byteBuffer: ByteBuffer,
                    ) {
                        streamingSource.onBytesRead(req, byteBuffer)
                    }

                    override fun onSucceeded(req: UrlRequest, info: UrlResponseInfo) {
                        streamingSource.onCompleted()
                        releaseHandleOnce()
                    }

                    override fun onFailed(
                        req: UrlRequest,
                        info: UrlResponseInfo?,
                        error: CronetException,
                    ) {
                        val ioError = IOException("Cronet failed: ${error.message}", error)
                        val reportToStream =
                            synchronized(callbackLock) {
                                if (!headersSettled) {
                                    headersSettled = true
                                    preResponseError = ioError
                                    false
                                } else {
                                    responseStarted
                                }
                            }
                        if (reportToStream) {
                            streamingSource.onError(ioError)
                        } else {
                            headersLatch.countDown()
                        }
                        releaseHandleOnce()
                    }

                    override fun onCanceled(req: UrlRequest, info: UrlResponseInfo?) {
                        var reportCompleted = false
                        var reportToStream = false
                        synchronized(callbackLock) {
                            when {
                                redirectStopped -> reportCompleted = true
                                !headersSettled -> {
                                    headersSettled = true
                                    if (preResponseError == null) {
                                        preResponseError = IOException("Canceled")
                                    }
                                }
                                responseStarted -> reportToStream = true
                            }
                        }
                        when {
                            reportCompleted -> streamingSource.onCompleted()
                            reportToStream -> streamingSource.onError(IOException("Canceled"))
                            else -> headersLatch.countDown()
                        }
                        releaseHandleOnce()
                    }
                }

            val builder = handle.engine.newUrlRequestBuilder(url, callback, sExecutor)
            val headers = request.headers
            for (i in 0 until headers.size) {
                val name = headers.name(i)
                if (request.body != null && name.equals("Content-Length", ignoreCase = true)) {
                    continue
                }
                builder.addHeader(name, headers.value(i))
            }

            val body = request.body
            if (body != null) {
                val buffer = Buffer()
                body.writeTo(buffer)
                val bytes = buffer.readByteArray()
                val existingContentType = request.header("Content-Type")?.takeIf { it.isNotBlank() }
                val contentType = body.contentType()?.toString() ?: existingContentType
                if (bytes.isNotEmpty() || contentType != null) {
                    builder.setUploadDataProvider(UploadDataProviders.create(bytes), sExecutor)
                    if (existingContentType == null) {
                        builder.addHeader("Content-Type", contentType ?: "application/octet-stream")
                    }
                } else {
                    builder.addHeader("Content-Length", "0")
                }
                builder.setHttpMethod(method)
            } else if (!method.equals("GET", ignoreCase = true)) {
                builder.setHttpMethod(method)
            }

            if (chain.call().isCanceled()) throw IOException("Canceled")
            if (callDeadlineNanos != null && System.nanoTime() >= callDeadlineNanos) {
                throw InterruptedIOException("timeout")
            }
            val urlRequest = builder.build()
            urlRequestRef.set(urlRequest)
            activeUrlRequest = urlRequest
            urlRequest.start()
            requestStarted = true

            awaitHeaders(
                chain = chain,
                hasRequestBody = request.body != null,
                urlRequest = urlRequest,
                headersLatch = headersLatch,
                hopGeneration = hopGeneration,
                hopLock = hopLock,
                phaseTimedOutHop = phaseTimedOutHop,
                startNanos = startNanos,
                callDeadlineNanos = callDeadlineNanos,
            )

            val preError: IOException?
            val settledInfo: UrlResponseInfo?
            val stoppedForRedirect: Boolean
            val crossOriginTarget: String?
            synchronized(callbackLock) {
                preError = preResponseError
                settledInfo = responseInfo
                stoppedForRedirect = redirectStopped
                crossOriginTarget = crossOriginRedirectTarget
            }

            if (preError != null) {
                throw PreResponseFailure(preError)
            }
            if (chain.call().isCanceled()) {
                throw IOException("Canceled")
            }

            val info = settledInfo
                ?: throw PreResponseFailure(IOException("No response received"))

            val finalUrl = info.url?.toHttpUrlOrNull() ?: request.url
            val finalMethod = effectiveMethodRef.get()
            val hasEmptyBody = stoppedForRedirect || hasEmptyResponseBody(finalMethod, info.httpStatusCode)
            val transparentEncoding = !hasEmptyBody && hasTransparentContentEncoding(info)
            val responseHeaders = buildResponseHeaders(info, stripEncodingAndLength = transparentEncoding)
            val okProtocol = mapProtocol(info.negotiatedProtocol)
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            Timber.tag(TAG).d(
                "←── %s %s%s %d %s [%dms]",
                method,
                request.url.host,
                request.url.encodedPath,
                info.httpStatusCode,
                info.negotiatedProtocol ?: "-",
                elapsedMs,
            )
            val responseBody: ResponseBody =
                if (stoppedForRedirect) {
                    streamingSource.close()
                    Buffer().asResponseBody(contentTypeOf(info), 0L)
                } else {
                    val contentLength =
                        when {
                            hasEmptyBody -> 0L
                            transparentEncoding -> -1L
                            else ->
                                headerValues(info, "content-length")
                                    .firstOrNull()
                                    ?.toLongOrNull()
                                    ?.takeIf { it >= 0L }
                                    ?: -1L
                        }
                    streamingSource.buffer().asResponseBody(contentTypeOf(info), contentLength)
                }

            val dropBody = droppedBodyOnRedirect.get()
            val effectiveRequest =
                if (finalUrl != request.url || finalMethod != method || dropBody) {
                    val nextBody = if (dropBody) null else request.body
                    request.newBuilder()
                        .url(finalUrl)
                        .method(finalMethod, nextBody)
                        .apply {
                            if (dropBody) {
                                removeHeader("Content-Length")
                                removeHeader("Content-Type")
                                removeHeader("Content-Encoding")
                                removeHeader("Content-Language")
                                removeHeader("Content-Location")
                                removeHeader("Transfer-Encoding")
                            }
                        }
                        .build()
                } else {
                    request
                }

            val response =
                Response.Builder()
                    .request(effectiveRequest)
                    .protocol(okProtocol)
                    .code(info.httpStatusCode)
                    .message(info.httpStatusText ?: "")
                    .headers(responseHeaders)
                    .body(responseBody)
                    .build()
            responseHandedOff = true
            return AttemptResult(response = response, crossOriginRedirectUrl = crossOriginTarget)
        } catch (t: Throwable) {
            if (!requestStarted) {
                releaseHandleOnce()
            } else if (!responseHandedOff) {
                activeStreamingSource?.close() ?: activeUrlRequest?.cancel()
            }
            throw t
        }
    }

    private fun awaitHeaders(
        chain: Interceptor.Chain,
        hasRequestBody: Boolean,
        urlRequest: UrlRequest,
        headersLatch: CountDownLatch,
        hopGeneration: AtomicInteger,
        hopLock: Any,
        phaseTimedOutHop: AtomicInteger,
        startNanos: Long,
        callDeadlineNanos: Long?,
    ) {
        val connectMs = chain.connectTimeoutMillis().toLong()
        val writeMs = if (hasRequestBody) chain.writeTimeoutMillis().toLong() else 0L
        val readMs = chain.readTimeoutMillis().toLong()

        val statusRef = AtomicReference(-1L) // packed: (hop shl 32) | (status & 0xffffffffL)
        var seenHop = hopGeneration.get()
        var currentPhase = -1
        var phaseDeadlineNanos: Long? =
            when {
                connectMs > 0L -> startNanos + TimeUnit.MILLISECONDS.toNanos(connectMs)
                readMs > 0L -> startNanos + TimeUnit.MILLISECONDS.toNanos(readMs)
                else -> null
            }

        while (headersLatch.count != 0L) {
            if (chain.call().isCanceled()) {
                urlRequest.cancel()
                throw IOException("Canceled")
            }
            val currentHop = hopGeneration.get()
            if (currentHop != seenHop) {
                seenHop = currentHop
                currentPhase = -1
                statusRef.set(-1L)
                val hopStartNanos = System.nanoTime()
                phaseDeadlineNanos =
                    when {
                        connectMs > 0L -> hopStartNanos + TimeUnit.MILLISECONDS.toNanos(connectMs)
                        readMs > 0L -> hopStartNanos + TimeUnit.MILLISECONDS.toNanos(readMs)
                        else -> null
                    }
            }
            val queryHop = seenHop
            urlRequest.getStatus(
                object : UrlRequest.StatusListener() {
                    override fun onStatus(status: Int) {
                        if (status >= 0 && hopGeneration.get() == queryHop) {
                            statusRef.set((queryHop.toLong() shl 32) or (status.toLong() and 0xFFFF_FFFFL))
                        }
                    }
                }
            )
            val now = System.nanoTime()
            val packed = statusRef.get()
            val statusHop = if (packed >= 0L) (packed ushr 32).toInt() else -1
            val status = if (statusHop == seenHop) packed.toInt() else -1
            if (status >= 0) {
                val nextPhase =
                    when {
                        status >= UrlRequest.Status.WAITING_FOR_RESPONSE -> 2
                        status == UrlRequest.Status.SENDING_REQUEST -> 1
                        else -> 0
                    }
                if (nextPhase > currentPhase) {
                    currentPhase = nextPhase
                    val phaseMs =
                        when (nextPhase) {
                            2 -> readMs
                            1 -> if (writeMs > 0L) writeMs else readMs
                            else -> connectMs
                        }
                    phaseDeadlineNanos = if (phaseMs > 0L) now + TimeUnit.MILLISECONDS.toNanos(phaseMs) else null
                }
            }

            if (callDeadlineNanos != null && now >= callDeadlineNanos) {
                urlRequest.cancel()
                throw InterruptedIOException("timeout")
            }
            if (phaseDeadlineNanos != null && now >= phaseDeadlineNanos) {
                val canceledForHop =
                    synchronized(hopLock) {
                        if (hopGeneration.get() != seenHop) {
                            false
                        } else {
                            phaseTimedOutHop.set(seenHop)
                            urlRequest.cancel()
                            true
                        }
                    }
                if (!canceledForHop) {
                    continue
                }
                throw PreResponseFailure(SocketTimeoutException("timeout"))
            }
            val waitMs = computeWaitMillis(CANCEL_POLL_MILLIS, now, phaseDeadlineNanos, callDeadlineNanos)
            try {
                headersLatch.await(waitMs, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                urlRequest.cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted").apply { initCause(e) }
            }
        }
    }

    private class PreResponseFailure(val causeError: IOException) : IOException(causeError.message, causeError)

    private class CronetStreamingSource(
        private val readTimeoutMs: Long,
        private val callDeadlineNanos: Long?,
        private val isCallCanceled: () -> Boolean,
        private val onCancelRequest: () -> Unit,
    ) : Source {
        private val lock = ReentrantLock()
        private val stateChanged = lock.newCondition()
        private val chunks = ArrayDeque<ByteArray>()
        private var pausedReq: UrlRequest? = null
        private var pausedBuffer: ByteBuffer? = null
        private var closed = false
        private var completed = false
        private var terminalError: IOException? = null
        private var pendingChunk: ByteArray? = null
        private var pendingOffset = 0

        fun onBytesRead(req: UrlRequest, buf: ByteBuffer) {
            buf.flip()
            val len = buf.remaining()
            val bytes = if (len > 0) ByteArray(len).also { buf.get(it) } else null
            buf.clear()

            var shouldCancel = false
            var shouldReadMore = false
            lock.withLock {
                if (closed || completed || terminalError != null) {
                    shouldCancel = closed
                } else {
                    if (bytes != null) {
                        chunks.addLast(bytes)
                        stateChanged.signalAll()
                    }
                    if (chunks.size < MAX_QUEUED_CHUNKS) {
                        shouldReadMore = true
                    } else {
                        pausedReq = req
                        pausedBuffer = buf
                    }
                }
            }
            if (shouldCancel) {
                req.cancel()
            } else if (shouldReadMore) {
                req.read(buf)
            }
        }

        fun onCompleted() {
            lock.withLock {
                if (!completed && terminalError == null) {
                    completed = true
                    pausedReq = null
                    pausedBuffer = null
                    stateChanged.signalAll()
                }
            }
        }

        fun onError(error: IOException) {
            lock.withLock {
                if (!completed && terminalError == null) {
                    terminalError = error
                    pausedReq = null
                    pausedBuffer = null
                    stateChanged.signalAll()
                }
            }
        }

        override fun read(sink: Buffer, byteCount: Long): Long {
            require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
            if (byteCount == 0L) {
                lock.withLock {
                    if (closed) throw IOException("closed")
                }
                return 0L
            }

            while (true) {
                val chunk = pendingChunk
                if (chunk != null) {
                    lock.withLock {
                        if (closed) throw IOException("closed")
                    }
                    if (isCallCanceled()) {
                        onCancelRequest()
                        throw IOException("Canceled")
                    }
                    val available = chunk.size - pendingOffset
                    val toRead = minOf(byteCount, available.toLong()).toInt()
                    sink.write(chunk, pendingOffset, toRead)
                    pendingOffset += toRead
                    if (pendingOffset >= chunk.size) {
                        pendingChunk = null
                        pendingOffset = 0
                    }
                    return toRead.toLong()
                }

                val next = takeNextChunkOrThrow() ?: return -1L
                pendingChunk = next
                pendingOffset = 0
            }
        }

        private fun takeNextChunkOrThrow(): ByteArray? {
            val readDeadlineNanos =
                if (readTimeoutMs > 0L) {
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs)
                } else {
                    null
                }

            var nextChunk: ByteArray? = null
            var reachedEof = false
            var reqToResume: UrlRequest? = null
            var bufToResume: ByteBuffer? = null
            var cancelReason: IOException? = null
            var interrupted: InterruptedException? = null

            lock.withLock {
                while (true) {
                    if (closed) throw IOException("closed")
                    if (isCallCanceled()) {
                        cancelReason = IOException("Canceled")
                        break
                    }
                    if (chunks.isNotEmpty()) {
                        nextChunk = chunks.removeFirst()
                        if (!completed &&
                            terminalError == null &&
                            pausedReq != null &&
                            pausedBuffer != null &&
                            chunks.size < MAX_QUEUED_CHUNKS
                        ) {
                            reqToResume = pausedReq
                            bufToResume = pausedBuffer
                            pausedReq = null
                            pausedBuffer = null
                        }
                        break
                    }
                    terminalError?.let { throw it }
                    if (completed) {
                        reachedEof = true
                        break
                    }
                    val now = System.nanoTime()
                    if (callDeadlineNanos != null && now >= callDeadlineNanos) {
                        cancelReason = InterruptedIOException("timeout")
                        break
                    }
                    if (readDeadlineNanos != null && now >= readDeadlineNanos) {
                        cancelReason = SocketTimeoutException("Read timed out")
                        break
                    }

                    val waitMs = computeWaitMillis(CANCEL_POLL_MILLIS, now, readDeadlineNanos, callDeadlineNanos)
                    try {
                        stateChanged.await(waitMs, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        interrupted = e
                        break
                    }
                }
            }

            if (interrupted != null) {
                onCancelRequest()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted").apply { initCause(interrupted) }
            }
            if (cancelReason != null) {
                onCancelRequest()
                throw cancelReason!!
            }
            if (reqToResume != null && bufToResume != null) {
                reqToResume!!.read(bufToResume!!)
            }
            return if (reachedEof) null else nextChunk
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            val shouldCancel =
                lock.withLock {
                    if (closed) {
                        false
                    } else {
                        closed = true
                        pausedReq = null
                        pausedBuffer = null
                        stateChanged.signalAll()
                        true
                    }
                }
            if (shouldCancel) {
                onCancelRequest()
            }
        }
    }

    private object DefaultEngineProvider : EngineProvider {
        private val lock = Any()

        @Volatile
        private var currentHandle: ManagedHandle? = null

        @Volatile
        private var unavailable = false

        override fun acquire(context: Context): EngineHandle? {
            if (unavailable) return null
            val desiredIp = CfPreferredEdgeStore.activeIpv4OrNull()
            val existing = currentHandle
            if (existing != null && existing.pinnedIp == desiredIp && existing.tryRetain()) {
                return existing
            }
            synchronized(lock) {
                if (unavailable) return null
                val latestIp = CfPreferredEdgeStore.activeIpv4OrNull()
                val current = currentHandle
                if (current != null && current.pinnedIp == latestIp && current.tryRetain()) {
                    return current
                }
                val created =
                    try {
                        createEngineHandle(context.applicationContext ?: context, latestIp)
                    } catch (t: Throwable) {
                        unavailable = true
                        Timber.tag(TAG).e(t, "First-party CronetEngine unavailable, falling back to OkHttp")
                        return null
                    }
                currentHandle = created
                current?.retire()
                created.tryRetain()
                return created
            }
        }

        fun invalidate() {
            synchronized(lock) {
                val old = currentHandle
                currentHandle = null
                old?.retire()
            }
        }

        private fun createEngineHandle(appContext: Context, pinnedIp: String?): ManagedHandle {
            val builder = org.chromium.net.ExperimentalCronetEngine.Builder(appContext)
            buildExperimentalOptions(pinnedIp)?.let { builder.setExperimentalOptions(it) }
            builder
                .enableHttp2(true)
                .enableQuic(false)
                .enableBrotli(true)
                .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0)
            return ManagedHandle(pinnedIp, builder.build())
        }
    }

    private class ManagedHandle(
        val pinnedIp: String?,
        override val engine: CronetEngine,
    ) : EngineHandle {
        private val refCount = AtomicInteger(1)
        private val retired = AtomicBoolean(false)

        fun tryRetain(): Boolean {
            while (true) {
                val current = refCount.get()
                if (current <= 0) return false
                if (refCount.compareAndSet(current, current + 1)) return true
            }
        }

        fun retire() {
            if (retired.compareAndSet(false, true)) {
                release()
            }
        }

        override fun release() {
            if (refCount.decrementAndGet() == 0) {
                sShutdownExecutor.execute {
                    runCatching { engine.shutdown() }
                        .onFailure { Timber.tag(TAG).w("Shutdown first-party CronetEngine failed: %s", it.message) }
                }
            }
        }
    }

    companion object {
        private const val TAG = "FirstPartyCronet"
        private const val CANCEL_POLL_MILLIS = 50L
        private const val READ_BUFFER_BYTES = 32 * 1024
        private const val MAX_QUEUED_CHUNKS = 32
        private const val MAX_FOLLOW_UPS = 20

        internal val FIRST_PARTY_CF_HOSTS: List<String> =
            listOf("pixshaft.com", "api.pixshaft.com", "media.pixshaft.com", "dl.pixshaft.com")

        private val sExecutor: ExecutorService =
            Executors.newCachedThreadPool(daemonThreadFactory("first-party-cronet-"))

        private val sShutdownExecutor: ExecutorService =
            Executors.newSingleThreadExecutor(daemonThreadFactory("first-party-cronet-shutdown-"))

        private fun daemonThreadFactory(prefix: String): ThreadFactory {
            val counter = AtomicInteger(1)
            return ThreadFactory { r ->
                Thread(r, prefix + counter.getAndIncrement()).apply { isDaemon = true }
            }
        }

        @JvmStatic
        fun shouldInterceptHost(host: String?): Boolean {
            if (host.isNullOrEmpty()) return false
            val lower = host.lowercase(Locale.US)
            return lower == "pixshaft.com" || lower.endsWith(".pixshaft.com")
        }

        @JvmStatic
        @JvmOverloads
        fun installOn(
            builder: OkHttpClient.Builder,
            contextProvider: () -> Context? = { Shaft.getContext() },
            followRedirects: Boolean = true,
            retryOnConnectionFailure: Boolean = true,
            authenticator: Authenticator = Authenticator.NONE,
        ): OkHttpClient.Builder =
            builder.addInterceptor(
                FirstPartyCronetInterceptor(
                    contextProvider = contextProvider,
                    followRedirects = followRedirects,
                    retryOnConnectionFailure = retryOnConnectionFailure,
                    authenticator = authenticator,
                )
            )

        @JvmStatic
        fun onPreferredEdgeChanged() {
            DefaultEngineProvider.invalidate()
        }

        internal fun buildExperimentalOptions(pinnedIp: String?): String? {
            if (pinnedIp.isNullOrBlank()) return null
            val rules = FIRST_PARTY_CF_HOSTS.joinToString(", ") { host -> "MAP $host $pinnedIp" }
            return "{\"HostResolverRules\":{\"host_resolver_rules\":\"$rules\"}}"
        }

        private fun computeCallDeadlineNanos(chain: Interceptor.Chain): Long? {
            val timeout = chain.call().timeout()
            return when {
                timeout.hasDeadline() -> timeout.deadlineNanoTime()
                timeout.timeoutNanos() > 0L -> System.nanoTime() + timeout.timeoutNanos()
                else -> null
            }
        }

        @JvmStatic
        fun isSameOrigin(a: okhttp3.HttpUrl, b: okhttp3.HttpUrl): Boolean =
            a.scheme == b.scheme && a.host == b.host && a.port == b.port

        @JvmStatic
        fun isTrustedOrigin(url: okhttp3.HttpUrl): Boolean =
            url.isHttps && url.port == 443 && shouldInterceptHost(url.host)

        private fun computeWaitMillis(
            pollMillis: Long,
            nowNanos: Long,
            deadlineA: Long?,
            deadlineB: Long?,
        ): Long {
            var minRemainingMs = pollMillis
            if (deadlineA != null) {
                minRemainingMs = minOf(minRemainingMs, TimeUnit.NANOSECONDS.toMillis(deadlineA - nowNanos))
            }
            if (deadlineB != null) {
                minRemainingMs = minOf(minRemainingMs, TimeUnit.NANOSECONDS.toMillis(deadlineB - nowNanos))
            }
            return maxOf(1L, minRemainingMs)
        }

        private fun isRetryablePreResponseError(error: IOException): Boolean {
            if (error is InterruptedIOException) return false
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                if (current is NetworkException) {
                    val code = current.errorCode
                    return code != NetworkException.ERROR_INTERNET_DISCONNECTED &&
                        code != NetworkException.ERROR_NETWORK_CHANGED &&
                        code != NetworkException.ERROR_TIMED_OUT &&
                        current.immediatelyRetryable()
                }
                if (current is CronetException) return false
                current = current.cause
                depth++
            }
            return false
        }

        private fun shouldConvertRedirectToGet(status: Int, method: String): Boolean =
            (status == 303 && !method.equals("GET", ignoreCase = true) && !method.equals("HEAD", ignoreCase = true)) ||
                ((status == 301 || status == 302) && method.equals("POST", ignoreCase = true))

        private fun buildCrossOriginRedirectRequest(response: Response, location: String): Request? {
            val previousRequest = response.request
            val targetUrl = previousRequest.url.resolve(location) ?: return null
            val status = response.code
            val method = previousRequest.method
            val preserveMethodAndBody = status == 307 || status == 308
            if (preserveMethodAndBody && previousRequest.body?.isOneShot() == true) {
                return null
            }
            val keepOriginalMethod =
                preserveMethodAndBody ||
                    method.equals("GET", ignoreCase = true) ||
                    method.equals("HEAD", ignoreCase = true)
            val nextMethod = if (keepOriginalMethod) method else "GET"
            val nextBody = if (preserveMethodAndBody) previousRequest.body else null
            return previousRequest.newBuilder()
                .url(targetUrl)
                .method(nextMethod, nextBody)
                .apply {
                    if (nextBody == null && previousRequest.body != null) {
                        removeHeader("Content-Length")
                        removeHeader("Content-Type")
                        removeHeader("Content-Encoding")
                        removeHeader("Content-Language")
                        removeHeader("Content-Location")
                        removeHeader("Transfer-Encoding")
                    }
                    if (!isSameOrigin(previousRequest.url, targetUrl)) {
                        removeHeader("Authorization")
                        removeHeader("X-Pixshaft-Auth-Version")
                        removeHeader("X-Shaft-App-Authorization")
                        removeHeader("X-Shaft-Entitlement")
                        removeHeader("X-Shaft-Sign")
                    }
                    if (!shouldInterceptHost(targetUrl.host)) {
                        removeHeader("X-Shaft-App-Version")
                    }
                }
                .build()
        }

        private fun attachPriorResponse(response: Response, prior: Response?): Response {
            if (prior == null) return response
            val existingPrior = response.priorResponse
            val mergedPrior =
                if (existingPrior != null) {
                    attachPriorResponse(existingPrior, prior)
                } else {
                    prior
                }
            return response.newBuilder().priorResponse(mergedPrior).build()
        }

        private fun headerValues(info: UrlResponseInfo, name: String): List<String> =
            info.allHeadersAsList.mapNotNull { entry ->
                if (entry.key.equals(name, ignoreCase = true)) entry.value else null
            }

        private fun hasTransparentContentEncoding(info: UrlResponseInfo): Boolean =
            headerValues(info, "content-encoding").any {
                it.isNotBlank() && !it.equals("identity", ignoreCase = true)
            }

        private fun hasEmptyResponseBody(method: String, statusCode: Int): Boolean =
            method.equals("HEAD", ignoreCase = true) ||
                statusCode == 204 ||
                statusCode == 304 ||
                statusCode in 100..199

        private fun buildResponseHeaders(
            info: UrlResponseInfo,
            stripEncodingAndLength: Boolean,
        ): Headers {
            val builder = Headers.Builder()
            for (entry in info.allHeadersAsList) {
                val key = entry.key
                if (stripEncodingAndLength &&
                    (
                        key.equals("content-encoding", ignoreCase = true) ||
                            key.equals("content-length", ignoreCase = true)
                        )
                ) {
                    continue
                }
                builder.addUnsafeNonAscii(key, entry.value)
            }
            return builder.build()
        }

        private fun mapProtocol(protocol: String?): Protocol =
            when {
                protocol.equals("h2", ignoreCase = true) -> Protocol.HTTP_2
                else -> Protocol.HTTP_1_1
            }

        private fun contentTypeOf(info: UrlResponseInfo): MediaType? {
            val raw = headerValues(info, "content-type").firstOrNull() ?: return null
            return raw.toMediaTypeOrNull()
        }
    }
}
