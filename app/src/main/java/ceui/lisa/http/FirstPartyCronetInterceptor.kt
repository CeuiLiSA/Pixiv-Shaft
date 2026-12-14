package ceui.lisa.http

import android.content.Context
import ceui.lisa.activities.Shaft
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import okio.BufferedSource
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
            var response = executeWithRetries(chain, context, currentRequest, callDeadlineNanos)
            if (priorResponse != null) {
                response = response.newBuilder().priorResponse(priorResponse).build()
            }
            if (response.code != 401 ||
                authenticator === Authenticator.NONE ||
                !isSameOrigin(initialRequest.url, response.request.url)
            ) {
                return response
            }
            val followUp = authenticator.authenticate(null, response) ?: return response
            if (!isSameOrigin(initialRequest.url, followUp.url) ||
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
                throw IOException("Too many follow-up requests: $followUpCount")
            }
            priorResponse = response.newBuilder().body(null).build()
            response.body?.close()
            currentRequest = followUp
        }
    }

    private fun executeWithRetries(
        chain: Interceptor.Chain,
        context: Context,
        request: Request,
        callDeadlineNanos: Long?,
    ): Response {
        val canRetryBody = request.body == null || !request.body!!.isOneShot()
        val maxAttempts = if (retryOnConnectionFailure && canRetryBody) 2 else 1

        var attempt = 0
        while (true) {
            attempt++
            val handle = engineProvider.acquire(context) ?: return chain.proceed(request)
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
    ): Response {
        val handleReleased = AtomicBoolean(false)
        fun releaseHandleOnce() {
            if (handleReleased.compareAndSet(false, true)) {
                handle.release()
            }
        }

        var requestStarted = false
        try {
            val url = request.url.toString()
            val method = request.method
            val startNanos = System.nanoTime()

            val headersLatch = CountDownLatch(1)
            val responseInfoRef = arrayOfNulls<UrlResponseInfo>(1)
            val preResponseErrorRef = arrayOfNulls<IOException>(1)
            val redirectStopped = AtomicBoolean(false)
            val responseStarted = AtomicBoolean(false)
            val urlRequestRef = arrayOfNulls<UrlRequest>(1)

            val effectiveMethodRef = java.util.concurrent.atomic.AtomicReference(method)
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
                    onCancelRequest = { urlRequestRef[0]?.cancel() },
                )

            val callback =
                object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        req: UrlRequest,
                        info: UrlResponseInfo,
                        newLocationUrl: String,
                    ) {
                        if (followRedirects) {
                            synchronized(hopLock) {
                                if (phaseTimedOutHop.get() == hopGeneration.get()) {
                                    return
                                }
                                val status = info.httpStatusCode
                                val curMethod = effectiveMethodRef.get()
                                val convertToGet =
                                    (status == 303 && !curMethod.equals("GET", ignoreCase = true) && !curMethod.equals("HEAD", ignoreCase = true)) ||
                                        ((status == 301 || status == 302) && curMethod.equals("POST", ignoreCase = true))
                                if (convertToGet) {
                                    effectiveMethodRef.set("GET")
                                    droppedBodyOnRedirect.set(true)
                                }
                                hopGeneration.incrementAndGet()
                                req.followRedirect()
                            }
                        } else {
                            responseInfoRef[0] = info
                            redirectStopped.set(true)
                            headersLatch.countDown()
                            req.cancel()
                        }
                    }

                    override fun onResponseStarted(req: UrlRequest, info: UrlResponseInfo) {
                        responseInfoRef[0] = info
                        responseStarted.set(true)
                        headersLatch.countDown()
                        req.read(ByteBuffer.allocateDirect(READ_BUFFER_BYTES))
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
                        if (!responseStarted.get() && !redirectStopped.get()) {
                            preResponseErrorRef[0] = ioError
                            headersLatch.countDown()
                        } else {
                            streamingSource.onError(ioError)
                        }
                        releaseHandleOnce()
                    }

                    override fun onCanceled(req: UrlRequest, info: UrlResponseInfo?) {
                        if (redirectStopped.get()) {
                            streamingSource.onCompleted()
                        } else if (!responseStarted.get()) {
                            if (preResponseErrorRef[0] == null) {
                                preResponseErrorRef[0] = IOException("Canceled")
                            }
                            headersLatch.countDown()
                        } else {
                            streamingSource.onError(IOException("Canceled"))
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
                val contentType = body.contentType()?.toString() ?: request.header("Content-Type")
                if (bytes.isNotEmpty() || contentType != null) {
                    builder.setUploadDataProvider(UploadDataProviders.create(bytes), sExecutor)
                    if (request.header("Content-Type") == null) {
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
            urlRequestRef[0] = urlRequest
            urlRequest.start()
            requestStarted = true

            awaitHeaders(
                chain = chain,
                urlRequest = urlRequest,
                headersLatch = headersLatch,
                hopGeneration = hopGeneration,
                hopLock = hopLock,
                phaseTimedOutHop = phaseTimedOutHop,
                startNanos = startNanos,
                callDeadlineNanos = callDeadlineNanos,
            )

            val preError = preResponseErrorRef[0]
            if (preError != null) {
                throw PreResponseFailure(preError)
            }

            val info = responseInfoRef[0]
                ?: throw PreResponseFailure(IOException("No response received"))

            val responseHeaders = buildResponseHeaders(info)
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
                if (redirectStopped.get()) {
                    streamingSource.close()
                    ByteArray(0).let { empty ->
                        Buffer().write(empty).asResponseBody(contentTypeOf(info), 0L)
                    }
                } else {
                    val contentLength =
                        info.allHeaders["content-length"]?.firstOrNull()?.toLongOrNull() ?: -1L
                    streamingSource.buffer().asResponseBody(contentTypeOf(info), contentLength)
                }

            val finalUrl = info.url?.toHttpUrlOrNull() ?: request.url
            val finalMethod = effectiveMethodRef.get()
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

            return Response.Builder()
                .request(effectiveRequest)
                .protocol(okProtocol)
                .code(info.httpStatusCode)
                .message(info.httpStatusText ?: "")
                .headers(responseHeaders)
                .body(responseBody)
                .build()
        } catch (t: Throwable) {
            if (!requestStarted) {
                releaseHandleOnce()
            }
            throw t
        }
    }

    private fun awaitHeaders(
        chain: Interceptor.Chain,
        urlRequest: UrlRequest,
        headersLatch: CountDownLatch,
        hopGeneration: AtomicInteger,
        hopLock: Any,
        phaseTimedOutHop: AtomicInteger,
        startNanos: Long,
        callDeadlineNanos: Long?,
    ) {
        val connectMs = chain.connectTimeoutMillis().toLong()
        val writeMs = if (chain.request().body != null) chain.writeTimeoutMillis().toLong() else 0L
        val readMs = chain.readTimeoutMillis().toLong()

        val statusRef = java.util.concurrent.atomic.AtomicReference(-1L) // packed: (hop shl 32) | (status & 0xffffffffL)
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
        private val queue = ArrayBlockingQueue<Any>(MAX_QUEUED_CHUNKS)
        private val lock = ReentrantLock()
        private var pausedReq: UrlRequest? = null
        private var pausedBuffer: ByteBuffer? = null
        private var closed = false

        @Volatile private var eofReached = false

        @Volatile private var terminalError: IOException? = null
        private var pendingChunk: ByteArray? = null
        private var pendingOffset = 0

        fun onBytesRead(req: UrlRequest, buf: ByteBuffer) {
            buf.flip()
            val len = buf.remaining()
            val bytes = ByteArray(len)
            buf.get(bytes)
            buf.clear()

            lock.withLock {
                if (closed) {
                    req.cancel()
                    return
                }
                if (len > 0) {
                    queue.put(bytes)
                }
                if (queue.remainingCapacity() > 0) {
                    req.read(buf)
                } else {
                    pausedReq = req
                    pausedBuffer = buf
                }
            }
        }

        fun onCompleted() {
            queue.offer(EOF_SENTINEL)
        }

        fun onError(error: IOException) {
            queue.offer(error)
        }

        override fun read(sink: Buffer, byteCount: Long): Long {
            require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
            if (closed) throw IOException("closed")
            if (byteCount == 0L) return 0L
            terminalError?.let { throw it }
            if (eofReached) return -1L

            while (true) {
                val chunk = pendingChunk
                if (chunk != null) {
                    val available = chunk.size - pendingOffset
                    val toRead = minOf(byteCount, available.toLong()).toInt()
                    sink.write(chunk, pendingOffset, toRead)
                    pendingOffset += toRead
                    if (pendingOffset >= chunk.size) {
                        pendingChunk = null
                        pendingOffset = 0
                    }
                    maybeResumeCronetRead()
                    return toRead.toLong()
                }

                val item = pollNextItem()
                when (item) {
                    is ByteArray -> {
                        pendingChunk = item
                        pendingOffset = 0
                    }

                    EOF_SENTINEL -> {
                        eofReached = true
                        return -1L
                    }

                    is IOException -> {
                        terminalError = item
                        throw item
                    }

                    else -> throw IOException("Unexpected stream state")
                }
            }
        }

        private fun pollNextItem(): Any {
            val readDeadlineNanos =
                if (readTimeoutMs > 0L) {
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs)
                } else {
                    null
                }

            while (true) {
                if (closed) throw IOException("closed")
                if (isCallCanceled()) {
                    onCancelRequest()
                    throw IOException("Canceled")
                }
                val now = System.nanoTime()
                if (callDeadlineNanos != null && now >= callDeadlineNanos) {
                    onCancelRequest()
                    throw InterruptedIOException("timeout")
                }
                if (readDeadlineNanos != null && now >= readDeadlineNanos) {
                    onCancelRequest()
                    throw SocketTimeoutException("Read timed out")
                }

                val waitMs = computeWaitMillis(CANCEL_POLL_MILLIS, now, readDeadlineNanos, callDeadlineNanos)
                val item =
                    try {
                        queue.poll(waitMs, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        onCancelRequest()
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("interrupted").apply { initCause(e) }
                    }
                if (item != null) {
                    return item
                }
            }
        }

        private fun maybeResumeCronetRead() {
            var reqToResume: UrlRequest? = null
            var bufToResume: ByteBuffer? = null
            lock.withLock {
                if (!closed && pausedReq != null && pausedBuffer != null && queue.remainingCapacity() > 0) {
                    reqToResume = pausedReq
                    bufToResume = pausedBuffer
                    pausedReq = null
                    pausedBuffer = null
                }
            }
            if (reqToResume != null && bufToResume != null) {
                reqToResume!!.read(bufToResume!!)
            }
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            lock.withLock {
                if (closed) return
                closed = true
                pausedReq = null
                pausedBuffer = null
            }
            onCancelRequest()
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
                        createEngineHandle(context.applicationContext, latestIp)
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
        private val EOF_SENTINEL = Any()

        internal val FIRST_PARTY_CF_HOSTS: List<String> =
            listOf("pixshaft.com", "api.pixshaft.com", "media.pixshaft.com")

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

        private fun buildResponseHeaders(info: UrlResponseInfo): Headers {
            val builder = Headers.Builder()
            for ((key, values) in info.allHeaders) {
                if (key.equals("content-encoding", ignoreCase = true) ||
                    key.equals("content-length", ignoreCase = true)
                ) {
                    continue
                }
                for (value in values) {
                    builder.add(key, value)
                }
            }
            return builder.build()
        }

        private fun mapProtocol(protocol: String?): Protocol =
            when {
                protocol.equals("h2", ignoreCase = true) -> Protocol.HTTP_2
                else -> Protocol.HTTP_1_1
            }

        private fun contentTypeOf(info: UrlResponseInfo): MediaType? {
            val raw = info.allHeaders["content-type"]?.firstOrNull() ?: return null
            return raw.toMediaTypeOrNull()
        }
    }
}
