package ceui.lisa.http

import android.content.Context
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLStreamHandlerFactory
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.chromium.net.CronetEngine
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.NetworkException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FirstPartyCronetInterceptorTest {

    @Test
    fun `shouldInterceptHost matches pixshaft and subdomains only`() {
        assertTrue(FirstPartyCronetInterceptor.shouldInterceptHost("pixshaft.com"))
        assertTrue(FirstPartyCronetInterceptor.shouldInterceptHost("API.PIXSHAFT.COM"))
        assertTrue(FirstPartyCronetInterceptor.shouldInterceptHost("media.pixshaft.com"))
        assertFalse(FirstPartyCronetInterceptor.shouldInterceptHost("app-api.pixiv.net"))
        assertFalse(FirstPartyCronetInterceptor.shouldInterceptHost("mypixshaft.com"))
        assertFalse(FirstPartyCronetInterceptor.shouldInterceptHost("pixshaft.com.example.com"))
        assertFalse(FirstPartyCronetInterceptor.shouldInterceptHost(null))
    }

    @Test
    fun `buildExperimentalOptions is null by default and maps all first-party hosts when pinned`() {
        assertNull(FirstPartyCronetInterceptor.buildExperimentalOptions(null))
        assertNull(FirstPartyCronetInterceptor.buildExperimentalOptions("  "))
        val json = FirstPartyCronetInterceptor.buildExperimentalOptions("104.18.0.1")!!
        assertTrue(json.contains("MAP pixshaft.com 104.18.0.1"))
        assertTrue(json.contains("MAP api.pixshaft.com 104.18.0.1"))
        assertTrue(json.contains("MAP media.pixshaft.com 104.18.0.1"))
    }

    @Test
    fun `non-pixshaft host bypasses Cronet and proceeds to OkHttp`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("from-okhttp"))
        server.start()
        try {
            val cronetCalls = AtomicInteger(0)
            val interceptor =
                FirstPartyCronetInterceptor(
                    context = dummyContext(),
                    engineProvider = FakeEngineProvider {
                        cronetCalls.incrementAndGet()
                        error("Should not acquire CronetEngine for non-pixshaft host")
                    },
                )
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val response = client.newCall(Request.Builder().url(server.url("/upload")).build()).execute()
            response.use {
                assertEquals(200, it.code)
                assertEquals("from-okhttp", it.body?.string())
            }
            assertEquals(0, cronetCalls.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `followRedirects false returns 302 without following redirect`() {
        val followCalled = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onRedirectReceived(
                    req,
                    fakeResponseInfo(302, "Found", "h2", mapOf("Location" to listOf("https://pixshaft.com/next"))),
                    "https://pixshaft.com/next",
                )
            }.also { it.onFollowRedirect = { followCalled.incrementAndGet() } }
        }
        val client =
            OkHttpClient.Builder()
                .followRedirects(false)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = false,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/redirect").build()).execute().use { resp ->
            assertEquals(302, resp.code)
            assertEquals("https://pixshaft.com/next", resp.header("Location"))
            assertEquals(Protocol.HTTP_2, resp.protocol)
            assertEquals(0, followCalled.get())
        }
    }

    @Test
    fun `retryOnConnectionFailure true retries transient pre-response NetworkException`() {
        val attempts = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                if (attempts.incrementAndGet() == 1) {
                    cb.onFailed(req, null, fakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, true))
                } else {
                    cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
                }
            }.apply {
                responseChunks = listOf("ok-after-retry".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .retryOnConnectionFailure(true)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        retryOnConnectionFailure = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://api.pixshaft.com/health").build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("ok-after-retry", resp.body?.string())
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun `retryOnConnectionFailure false does not retry`() {
        val attempts = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                attempts.incrementAndGet()
                cb.onFailed(req, null, fakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, true))
            }
        }
        val client =
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        retryOnConnectionFailure = false,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        try {
            client.newCall(Request.Builder().url("https://pixshaft.com/v1/fail").build()).execute()
            fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `streaming body enforces readTimeout`() {
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "http/1.1", emptyMap()))
            }.apply {
                stallOnRead = true
            }
        }
        val client =
            OkHttpClient.Builder()
                .readTimeout(120, TimeUnit.MILLISECONDS)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/slow-stream").build()).execute().use { resp ->
            assertEquals(Protocol.HTTP_1_1, resp.protocol)
            try {
                resp.body?.string()
                fail("Expected SocketTimeoutException")
            } catch (_: SocketTimeoutException) {
                // expected
            }
        }
    }

    @Test
    fun `401 triggers authenticator replay and attaches priorResponse`() {
        val attempts = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                if (attempts.incrementAndGet() == 1) {
                    cb.onResponseStarted(req, fakeResponseInfo(401, "Unauthorized", "h2", emptyMap()))
                } else {
                    cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
                }
            }.apply {
                responseChunks = listOf("""{"ok":true}""".toByteArray())
            }
        }
        val authenticator = okhttp3.Authenticator { _, response ->
            response.request.newBuilder().header("Authorization", "Bearer fresh").build()
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        authenticator = authenticator,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/protected").build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("""{"ok":true}""", resp.body?.string())
            assertEquals(401, resp.priorResponse?.code)
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun `empty PUT body without Content-Type skips UploadDataProvider`() {
        val uploadProviderSet = AtomicInteger(0)
        val engine = FakeCronetEngine(
            onUploadProviderSet = { uploadProviderSet.incrementAndGet() },
        ) { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        val emptyBody = okhttp3.RequestBody.create(null, ByteArray(0))
        client.newCall(Request.Builder().url("https://api.pixshaft.com/v1/plaza/blocks/123").put(emptyBody).build())
            .execute()
            .use { resp ->
                assertEquals(200, resp.code)
            }
        assertEquals(0, uploadProviderSet.get())
    }

    @Test
    fun `short error response after peekBody does not timeout on full read`() {
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(req, fakeResponseInfo(426, "Upgrade Required", "h2", emptyMap()))
            }.apply {
                responseChunks = listOf("""{"minVersionName":"4.9.99"}""".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .readTimeout(200, TimeUnit.MILLISECONDS)
                .addInterceptor { chain ->
                    val resp = chain.proceed(chain.request())
                    assertEquals("""{"minVersionName":"4.9.99"}""", resp.peekBody(4096).string())
                    resp
                }
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/probe/upgrade-required").build())
            .execute()
            .use { resp ->
                assertEquals(426, resp.code)
                assertEquals("""{"minVersionName":"4.9.99"}""", resp.body?.string())
            }
    }

    @Test
    fun `pre-response header timeout does not retry even when retryOnConnectionFailure is true`() {
        val attempts = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { _, _ ->
                attempts.incrementAndGet()
                // Never call onResponseStarted so awaitHeaders times out
            }
        }
        val client =
            OkHttpClient.Builder()
                .connectTimeout(50, TimeUnit.MILLISECONDS)
                .readTimeout(50, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        retryOnConnectionFailure = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        try {
            client.newCall(Request.Builder().url("https://pixshaft.com/v1/account/bind/request").build()).execute()
            fail("Expected SocketTimeoutException")
        } catch (_: SocketTimeoutException) {
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `redirected response updates Response request url to final location`() {
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(
                    req,
                    fakeResponseInfo(426, "Upgrade Required", "h2", emptyMap(), finalUrl = "https://external.example.com/blocked"),
                )
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/go").build()).execute().use { resp ->
            assertEquals("external.example.com", resp.request.url.host)
        }
    }

    @Test
    fun `null contextProvider on first-party host falls back to OkHttp without crashing`() {
        val contextCalls = AtomicInteger(0)
        val downstreamCalls = AtomicInteger(0)
        val interceptor =
            FirstPartyCronetInterceptor(
                contextProvider = {
                    contextCalls.incrementAndGet()
                    null
                },
            )
        val client =
            OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .addInterceptor { chain ->
                    downstreamCalls.incrementAndGet()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_2)
                        .code(200)
                        .message("OK")
                        .body(okhttp3.ResponseBody.create(null, "fallback-ok"))
                        .build()
                }
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/config").build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("fallback-ok", resp.body?.string())
        }
        assertEquals(1, contextCalls.get())
        assertEquals(1, downstreamCalls.get())
    }

    @Test
    fun `cross-origin redirect 401 does not invoke authenticator or replay bearer`() {
        val authCalls = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(
                    req,
                    fakeResponseInfo(
                        401,
                        "Unauthorized",
                        "h2",
                        emptyMap(),
                        finalUrl = "https://external.example.com/private",
                    ),
                )
            }
        }
        val authenticator = okhttp3.Authenticator { _, _ ->
            authCalls.incrementAndGet()
            error("Must not authenticate cross-origin 401")
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        authenticator = authenticator,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/go").build()).execute().use { resp ->
            assertEquals(401, resp.code)
            assertEquals("external.example.com", resp.request.url.host)
        }
        assertEquals(0, authCalls.get())
    }

    @Test
    fun `native Cronet ERROR_TIMED_OUT does not retry even when immediatelyRetryable is true`() {
        val attempts = AtomicInteger(0)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                attempts.incrementAndGet()
                cb.onFailed(req, null, fakeNetworkException(NetworkException.ERROR_TIMED_OUT, true))
            }
        }
        val client =
            OkHttpClient.Builder()
                .retryOnConnectionFailure(true)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        retryOnConnectionFailure = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        try {
            client.newCall(Request.Builder().url("https://pixshaft.com/v1/account/bind/request").build()).execute()
            fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `call canceled during authenticator refresh does not start replay`() {
        val attempts = AtomicInteger(0)
        lateinit var call: okhttp3.Call
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor, onStartSync = { attempts.incrementAndGet() }) { req, cb ->
                cb.onResponseStarted(req, fakeResponseInfo(401, "Unauthorized", "h2", emptyMap()))
            }
        }
        val authenticator = okhttp3.Authenticator { _, response ->
            call.cancel()
            response.request.newBuilder().header("Authorization", "Bearer fresh").build()
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        authenticator = authenticator,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        call = client.newCall(Request.Builder().url("https://pixshaft.com/v1/protected").build())
        try {
            call.execute()
            fail("Expected IOException for canceled call")
        } catch (_: IOException) {
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `same-origin 303 POST redirect then 401 replays as GET without body or upload provider`() {
        val authSeenMethods = mutableListOf<String>()
        val authSeenBodies = mutableListOf<Boolean>()
        val builtMethods = mutableListOf<String>()
        val builtUploadProviders = mutableListOf<Boolean>()
        var callIndex = 0
        val engine = FakeCronetEngine(
            onBuild = { method, hasUpload ->
                builtMethods.add(method)
                builtUploadProviders.add(hasUpload)
            },
        ) { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                callIndex++
                if (callIndex == 1) {
                    cb.onRedirectReceived(
                        req,
                        fakeResponseInfo(303, "See Other", "h2", mapOf("Location" to listOf("https://pixshaft.com/v1/target"))),
                        "https://pixshaft.com/v1/target",
                    )
                    cb.onResponseStarted(
                        req,
                        fakeResponseInfo(401, "Unauthorized", "h2", emptyMap(), finalUrl = "https://pixshaft.com/v1/target"),
                    )
                } else {
                    cb.onResponseStarted(
                        req,
                        fakeResponseInfo(200, "OK", "h2", emptyMap(), finalUrl = "https://pixshaft.com/v1/target"),
                    )
                }
            }.apply {
                onFollowRedirect = { }
            }
        }
        val authenticator = okhttp3.Authenticator { _, response ->
            authSeenMethods.add(response.request.method)
            authSeenBodies.add(response.request.body != null)
            response.request.newBuilder().header("Authorization", "Bearer fresh").build()
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        authenticator = authenticator,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        val postBody = okhttp3.RequestBody.create(null, "payload".toByteArray())
        client.newCall(
            Request.Builder()
                .url("https://pixshaft.com/v1/submit")
                .header("Content-Type", "text/plain")
                .post(postBody)
                .build(),
        )
            .execute()
            .use { resp ->
                assertEquals(200, resp.code)
                assertEquals(listOf("GET"), authSeenMethods)
                assertEquals(listOf(false), authSeenBodies)
                assertEquals(listOf("POST", "GET"), builtMethods)
                assertEquals(listOf(true, false), builtUploadProviders)
            }
    }

    @Test
    fun `same-origin 303 HEAD redirect preserves HEAD on 401 replay`() {
        val builtMethods = mutableListOf<String>()
        var callIndex = 0
        val engine = FakeCronetEngine(
            onBuild = { method, _ -> builtMethods.add(method) },
        ) { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                callIndex++
                if (callIndex == 1) {
                    cb.onRedirectReceived(
                        req,
                        fakeResponseInfo(303, "See Other", "h2", mapOf("Location" to listOf("https://pixshaft.com/v1/head2"))),
                        "https://pixshaft.com/v1/head2",
                    )
                    cb.onResponseStarted(
                        req,
                        fakeResponseInfo(401, "Unauthorized", "h2", emptyMap(), finalUrl = "https://pixshaft.com/v1/head2"),
                    )
                } else {
                    cb.onResponseStarted(
                        req,
                        fakeResponseInfo(200, "OK", "h2", emptyMap(), finalUrl = "https://pixshaft.com/v1/head2"),
                    )
                }
            }
        }
        val authenticator = okhttp3.Authenticator { _, response ->
            response.request.newBuilder().header("Authorization", "Bearer fresh").build()
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        authenticator = authenticator,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/head1").head().build())
            .execute()
            .use { resp ->
                assertEquals(200, resp.code)
                assertEquals(listOf("HEAD", "HEAD"), builtMethods)
            }
    }

    @Test
    fun `redirect hop resets phase timeout budget`() {
        var currentStatus = UrlRequest.Status.CONNECTING
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                currentStatus = UrlRequest.Status.WAITING_FOR_RESPONSE
                Thread.sleep(90)
                cb.onRedirectReceived(
                    req,
                    fakeResponseInfo(302, "Found", "h2", mapOf("Location" to listOf("https://pixshaft.com/v1/hop2"))),
                    "https://pixshaft.com/v1/hop2",
                )
                currentStatus = UrlRequest.Status.CONNECTING
                Thread.sleep(90)
                currentStatus = UrlRequest.Status.WAITING_FOR_RESPONSE
                Thread.sleep(90)
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
            }.apply {
                statusProvider = { currentStatus }
                responseChunks = listOf("hop-ok".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .connectTimeout(150, TimeUnit.MILLISECONDS)
                .readTimeout(150, TimeUnit.MILLISECONDS)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/hop1").build())
            .execute()
            .use { resp ->
                assertEquals(200, resp.code)
                assertEquals("hop-ok", resp.body?.string())
            }
    }

    @Test
    fun `separate connect and read phases each get full timeout budget`() {
        var currentStatus = UrlRequest.Status.CONNECTING
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                Thread.sleep(90)
                currentStatus = UrlRequest.Status.WAITING_FOR_RESPONSE
                Thread.sleep(90)
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
            }.apply {
                statusProvider = { currentStatus }
                responseChunks = listOf("ok".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .connectTimeout(150, TimeUnit.MILLISECONDS)
                .readTimeout(150, TimeUnit.MILLISECONDS)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/slow-but-valid").build())
            .execute()
            .use { resp ->
                assertEquals(200, resp.code)
                assertEquals("ok", resp.body?.string())
            }
    }

    @Test
    fun `late status callback from previous hop does not pollute next hop timeout`() {
        val hop1Polled = java.util.concurrent.CountDownLatch(1)
        val redirectCompleted = java.util.concurrent.CountDownLatch(1)
        val hop2Recognized = java.util.concurrent.CountDownLatch(1)
        val lateDelivered = java.util.concurrent.CountDownLatch(1)
        val redirected = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstHop2Poll = java.util.concurrent.atomic.AtomicBoolean(true)
        val hop1ListenerRef = java.util.concurrent.atomic.AtomicReference<UrlRequest.StatusListener?>(null)

        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                assertTrue("hop1 should be polled", hop1Polled.await(2, TimeUnit.SECONDS))
                cb.onRedirectReceived(
                    req,
                    fakeResponseInfo(302, "Found", "h2", mapOf("Location" to listOf("https://pixshaft.com/v1/hop2"))),
                    "https://pixshaft.com/v1/hop2",
                )
                redirected.set(true)
                redirectCompleted.countDown()
                assertTrue("hop2 should be recognized by awaitHeaders", hop2Recognized.await(2, TimeUnit.SECONDS))
                // Deliver hop 1's stale WAITING_FOR_RESPONSE AFTER hop 2 was recognized and cleared statusRef.
                hop1ListenerRef.get()?.onStatus(UrlRequest.Status.WAITING_FOR_RESPONSE)
                lateDelivered.countDown()
                // Sleep 90ms in hop 2 CONNECTING: < 200ms connectTimeout, but > 40ms readTimeout.
                Thread.sleep(90)
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
            }.apply {
                customGetStatus = { listener ->
                    if (!redirected.get()) {
                        hop1ListenerRef.compareAndSet(null, listener)
                        hop1Polled.countDown()
                        assertTrue("redirect should complete before hop2 poll", redirectCompleted.await(2, TimeUnit.SECONDS))
                    } else if (firstHop2Poll.compareAndSet(true, false)) {
                        // First hop 2 poll signals recognition, waits for hop 1's stale callback, and returns
                        // without writing CONNECTING so the waiting loop consumes whatever is in statusRef.
                        hop2Recognized.countDown()
                        assertTrue("late callback should finish", lateDelivered.await(2, TimeUnit.SECONDS))
                    } else {
                        listener?.onStatus(UrlRequest.Status.CONNECTING)
                    }
                }
                responseChunks = listOf("clean-hop2".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .connectTimeout(200, TimeUnit.MILLISECONDS)
                .readTimeout(40, TimeUnit.MILLISECONDS)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/hop1").build())
            .execute()
            .use { resp ->
                assertEquals(200, resp.code)
                assertEquals("clean-hop2", resp.body?.string())
                assertEquals(0L, lateDelivered.count)
            }
    }

    @Test
    fun `compressed response resets ResponseBody contentLength so bytes succeeds`() {
        val decodedBody = """{"items":["alpha","beta","gamma","delta"]}"""
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(
                    req,
                    fakeResponseInfo(
                        200,
                        "OK",
                        "h2",
                        mapOf(
                            "Content-Encoding" to listOf("br"),
                            "Content-Length" to listOf("12"),
                            "Content-Type" to listOf("application/json"),
                        ),
                    ),
                )
            }.apply {
                responseChunks = listOf(decodedBody.toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/compressed").build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertNull(resp.header("Content-Encoding"))
            assertNull(resp.header("Content-Length"))
            assertEquals(-1L, resp.body?.contentLength())
            assertEquals(decodedBody, String(resp.body!!.bytes()))
        }
    }

    @Test
    fun `HEAD response reports zero body length while preserving Content-Length header`() {
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(
                    req,
                    fakeResponseInfo(
                        200,
                        "OK",
                        "h2",
                        mapOf(
                            "Content-Length" to listOf("4096"),
                            "Content-Type" to listOf("image/jpeg"),
                        ),
                    ),
                )
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://api.pixshaft.com/health").head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("4096", resp.header("Content-Length"))
            assertEquals(0L, resp.body?.contentLength())
            assertEquals(0, resp.body!!.bytes().size)
        }
    }

    @Test
    fun `uncompressed response preserves Content-Length for truncation checks`() {
        val payload = "raw-image-bytes".toByteArray()
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(
                    req,
                    fakeResponseInfo(
                        200,
                        "OK",
                        "h2",
                        mapOf(
                            "Content-Length" to listOf(payload.size.toString()),
                            "Content-Type" to listOf("image/png"),
                        ),
                    ),
                )
            }.apply {
                responseChunks = listOf(payload)
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://media.pixshaft.com/a.png").build()).execute().use { resp ->
            assertEquals(payload.size.toString(), resp.header("Content-Length"))
            assertEquals(payload.size.toLong(), resp.body?.contentLength())
            assertEquals(payload.size, resp.body!!.bytes().size)
        }
    }

    @Test
    fun `stream error while backpressure queue is full surfaces real failure instead of readTimeout`() {
        val deliveredChunks = AtomicInteger(0)
        val queueFilled = java.util.concurrent.CountDownLatch(1)
        val readsAfterFailure = AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)

        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
            }.apply {
                customRead = { buffer ->
                    if (failed.get()) {
                        readsAfterFailure.incrementAndGet()
                    } else {
                        val idx = deliveredChunks.incrementAndGet()
                        executor.execute {
                            buffer.put("chunk-$idx|".toByteArray())
                            callback.onReadCompleted(this, fakeResponseInfo(200, "OK", "h2", emptyMap()), buffer)
                            if (idx == 32) {
                                failed.set(true)
                                callback.onFailed(
                                    this,
                                    null,
                                    fakeNetworkException(NetworkException.ERROR_CONNECTION_RESET, true),
                                )
                                queueFilled.countDown()
                            }
                        }
                    }
                }
            }
        }
        val client =
            OkHttpClient.Builder()
                .readTimeout(200, TimeUnit.MILLISECONDS)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://media.pixshaft.com/large.bin").build()).execute().use { resp ->
            assertTrue("Cronet should fill backpressure queue", queueFilled.await(2, TimeUnit.SECONDS))
            try {
                resp.body?.bytes()
                fail("Expected Cronet IOException, not clean EOF")
            } catch (e: SocketTimeoutException) {
                fail("Must surface real Cronet failure instead of SocketTimeoutException: ${e.message}")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("Cronet failed"))
            }
            assertEquals(0, readsAfterFailure.get())
        }
    }

    @Test
    fun `cross-origin redirect to external host strips first-party credentials and delegates to OkHttp`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("external-ok"))
        server.start()
        try {
            val externalUrl = server.url("/signed-object").toString()
            val followCalled = AtomicInteger(0)
            val engine = FakeCronetEngine { _, callback, executor ->
                FakeUrlRequest(callback, executor) { req, cb ->
                    cb.onRedirectReceived(
                        req,
                        fakeResponseInfo(
                            302,
                            "Found",
                            "h2",
                            mapOf("Location" to listOf(externalUrl)),
                            finalUrl = "https://pixshaft.com/v1/redirect",
                        ),
                        externalUrl,
                    )
                }.also { it.onFollowRedirect = { followCalled.incrementAndGet() } }
            }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(
                        FirstPartyCronetInterceptor(
                            context = dummyContext(),
                            followRedirects = true,
                            engineProvider = FakeEngineProvider { engine },
                        )
                    )
                    .build()

            val request =
                Request.Builder()
                    .url("https://pixshaft.com/v1/redirect")
                    .header("Authorization", "Bearer secret-token")
                    .header("X-Pixshaft-Auth-Version", "2")
                    .header("X-Shaft-App-Authorization", "dbg-secret")
                    .header("X-Shaft-Entitlement", "rank-ticket")
                    .header("X-Shaft-Sign", "hmac-sig")
                    .header("X-Shaft-App-Version", "45000")
                    .build()
            client.newCall(request).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("external-ok", resp.body?.string())
                assertEquals(302, resp.priorResponse?.code)
            }
            assertEquals(0, followCalled.get())
            val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertNull(recorded.getHeader("Authorization"))
            assertNull(recorded.getHeader("X-Pixshaft-Auth-Version"))
            assertNull(recorded.getHeader("X-Shaft-App-Authorization"))
            assertNull(recorded.getHeader("X-Shaft-Entitlement"))
            assertNull(recorded.getHeader("X-Shaft-Sign"))
            assertNull(recorded.getHeader("X-Shaft-App-Version"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `cross-origin redirect between first-party subdomains strips credentials and replays on Cronet`() {
        val followCalled = AtomicInteger(0)
        val seenHeadersByUrl = mutableListOf<Pair<String, Map<String, List<String>>>>()
        val engine = FakeCronetEngine(
            onBuildHeaders = { url, headers -> seenHeadersByUrl.add(url to headers) },
        ) { url, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                if (url.startsWith("https://pixshaft.com/")) {
                    cb.onRedirectReceived(
                        req,
                        fakeResponseInfo(
                            302,
                            "Found",
                            "h2",
                            mapOf("Location" to listOf("https://api.pixshaft.com/v1/next")),
                            finalUrl = url,
                        ),
                        "https://api.pixshaft.com/v1/next",
                    )
                } else {
                    cb.onResponseStarted(
                        req,
                        fakeResponseInfo(200, "OK", "h2", emptyMap(), finalUrl = url),
                    )
                }
            }.apply {
                onFollowRedirect = { followCalled.incrementAndGet() }
                responseChunks = listOf("media-ok".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        followRedirects = true,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        val request =
            Request.Builder()
                .url("https://pixshaft.com/v1/handoff")
                .header("Authorization", "Bearer primary-token")
                .header("X-Shaft-Entitlement", "rank-ticket")
                .header("X-Shaft-App-Version", "45000")
                .build()
        client.newCall(request).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("media-ok", resp.body?.string())
            assertEquals("api.pixshaft.com", resp.request.url.host)
            assertEquals(302, resp.priorResponse?.code)
        }
        assertEquals(0, followCalled.get())
        assertEquals(2, seenHeadersByUrl.size)
        val secondHeaders = seenHeadersByUrl[1].second
        assertNull(secondHeaders["Authorization"])
        assertNull(secondHeaders["X-Shaft-Entitlement"])
        assertEquals(listOf("45000"), secondHeaders["X-Shaft-App-Version"])
    }

    @Test
    fun `non-ASCII response header does not throw IllegalArgumentException`() {
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(
                    req,
                    fakeResponseInfo(
                        200,
                        "OK",
                        "h2",
                        mapOf("Content-Disposition" to listOf("attachment; filename=\"作品.png\"")),
                    ),
                )
            }.apply {
                responseChunks = listOf("ok".toByteArray())
            }
        }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        client.newCall(Request.Builder().url("https://media.pixshaft.com/file").build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("attachment; filename=\"作品.png\"", resp.header("Content-Disposition"))
            assertEquals("ok", resp.body?.string())
        }
    }

    @Test
    fun `fallback to OkHttp does not double-invoke interceptor authenticator on 401`() {
        val authCalls = AtomicInteger(0)
        val interceptor =
            FirstPartyCronetInterceptor(
                context = dummyContext(),
                authenticator = okhttp3.Authenticator { _, _ ->
                    authCalls.incrementAndGet()
                    null
                },
                engineProvider = object : FirstPartyCronetInterceptor.EngineProvider {
                    override fun acquire(context: Context): FirstPartyCronetInterceptor.EngineHandle? = null
                },
            )
        val client =
            OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_2)
                        .code(401)
                        .message("Unauthorized")
                        .body(okhttp3.ResponseBody.create(null, "denied"))
                        .build()
                }
                .build()

        client.newCall(Request.Builder().url("https://pixshaft.com/v1/protected").build()).execute().use { resp ->
            assertEquals(401, resp.code)
            assertEquals("denied", resp.body?.string())
        }
        assertEquals(0, authCalls.get())
    }

    @Test
    fun `concurrent onFailed and onResponseStarted does not hang response body read`() {
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                // Simulate onFailed settling before a late onResponseStarted arrives on another pool thread.
                cb.onFailed(req, null, fakeNetworkException(NetworkException.ERROR_CONNECTION_CLOSED, false))
                cb.onResponseStarted(req, fakeResponseInfo(200, "OK", "h2", emptyMap()))
            }
        }
        val client =
            OkHttpClient.Builder()
                .readTimeout(200, TimeUnit.MILLISECONDS)
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        retryOnConnectionFailure = false,
                        engineProvider = FakeEngineProvider { engine },
                    )
                )
                .build()

        try {
            client.newCall(Request.Builder().url("https://pixshaft.com/v1/race").build()).execute()
            fail("Expected IOException from settled onFailed")
        } catch (e: SocketTimeoutException) {
            fail("Must not time out when onFailed already settled: ${e.message}")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("Cronet failed"))
        }
    }

    @Test
    fun `authenticator exception closes 401 response and releases engine handle`() {
        val released = java.util.concurrent.CountDownLatch(1)
        val engine = FakeCronetEngine { _, callback, executor ->
            FakeUrlRequest(callback, executor) { req, cb ->
                cb.onResponseStarted(req, fakeResponseInfo(401, "Unauthorized", "h2", emptyMap()))
            }.apply {
                stallOnRead = true
            }
        }
        val provider =
            object : FirstPartyCronetInterceptor.EngineProvider {
                override fun acquire(context: Context): FirstPartyCronetInterceptor.EngineHandle =
                    object : FirstPartyCronetInterceptor.EngineHandle {
                        override val engine: CronetEngine = engine
                        override fun release() {
                            released.countDown()
                        }
                    }
            }
        val client =
            OkHttpClient.Builder()
                .addInterceptor(
                    FirstPartyCronetInterceptor(
                        context = dummyContext(),
                        authenticator = okhttp3.Authenticator { _, _ -> throw IOException("refresh boom") },
                        engineProvider = provider,
                    )
                )
                .build()

        try {
            client.newCall(Request.Builder().url("https://pixshaft.com/v1/protected").build()).execute()
            fail("Expected refresh IOException")
        } catch (e: IOException) {
            assertEquals("refresh boom", e.message)
        }
        assertTrue("EngineHandle must be released after authenticator throws", released.await(2, TimeUnit.SECONDS))
    }

    private fun dummyContext(): Context = RuntimeEnvironment.getApplication()

    private class FakeEngineProvider(
        private val supplier: () -> CronetEngine,
    ) : FirstPartyCronetInterceptor.EngineProvider {
        override fun acquire(context: Context): FirstPartyCronetInterceptor.EngineHandle =
            object : FirstPartyCronetInterceptor.EngineHandle {
                override val engine: CronetEngine = supplier()
                override fun release() = Unit
            }
    }

    private class FakeCronetEngine(
        private val onUploadProviderSet: () -> Unit = {},
        private val onBuild: (method: String, hasUploadProvider: Boolean) -> Unit = { _, _ -> },
        private val onBuildHeaders: (url: String, headers: Map<String, List<String>>) -> Unit = { _, _ -> },
        private val factory: (String, UrlRequest.Callback, Executor) -> UrlRequest,
    ) : CronetEngine() {
        override fun getVersionString(): String = "fake"
        override fun shutdown() = Unit
        override fun startNetLogToFile(fileName: String?, logAll: Boolean) = Unit
        override fun startNetLogToDisk(dirPath: String?, logAll: Boolean, maxSize: Int) = Unit
        override fun stopNetLog() = Unit
        override fun getGlobalMetricsDeltas(): ByteArray = ByteArray(0)
        override fun openConnection(url: java.net.URL?) = throw UnsupportedOperationException()
        override fun createURLStreamHandlerFactory(): URLStreamHandlerFactory = throw UnsupportedOperationException()
        override fun newUrlRequestBuilder(
            url: String,
            callback: UrlRequest.Callback,
            executor: Executor,
        ): UrlRequest.Builder =
            object : UrlRequest.Builder() {
                private var recordedMethod = "GET"
                private var hasUpload = false
                private val recordedHeaders = linkedMapOf<String, MutableList<String>>()
                override fun setHttpMethod(method: String?) = apply {
                    if (method != null) recordedMethod = method
                }
                override fun addHeader(header: String?, value: String?) = apply {
                    if (header != null && value != null) {
                        recordedHeaders.getOrPut(header) { mutableListOf() }.add(value)
                    }
                }
                override fun disableCache() = this
                override fun setPriority(priority: Int) = this
                override fun setUploadDataProvider(
                    uploadDataProvider: org.chromium.net.UploadDataProvider?,
                    executor: Executor?,
                ) = apply {
                    hasUpload = uploadDataProvider != null
                    onUploadProviderSet()
                }

                override fun allowDirectExecutor() = this
                override fun build(): UrlRequest {
                    onBuild(recordedMethod, hasUpload)
                    onBuildHeaders(url, recordedHeaders.mapValues { it.value.toList() })
                    return factory(url, callback, executor)
                }
            }
    }

    private class FakeUrlRequest(
        private val callback: UrlRequest.Callback,
        private val executor: Executor,
        private val onStartSync: (() -> Unit)? = null,
        private val startAction: (UrlRequest, UrlRequest.Callback) -> Unit,
    ) : UrlRequest() {
        var onFollowRedirect: (() -> Unit)? = null
        var responseChunks: List<ByteArray> = emptyList()
        var stallOnRead: Boolean = false
        var customRead: ((ByteBuffer) -> Unit)? = null
        var statusProvider: () -> Int = { -1 }
        var customGetStatus: ((StatusListener?) -> Unit)? = null
        private var chunkIndex = 0

        @Volatile
        private var canceled = false

        override fun start() {
            onStartSync?.invoke()
            executor.execute { startAction.invoke(this, callback) }
        }

        override fun followRedirect() {
            onFollowRedirect?.invoke()
        }

        override fun read(buffer: ByteBuffer) {
            val custom = customRead
            if (custom != null) {
                custom(buffer)
                return
            }
            if (stallOnRead) return
            executor.execute {
                if (canceled) return@execute
                if (chunkIndex < responseChunks.size) {
                    val chunk = responseChunks[chunkIndex++]
                    buffer.put(chunk)
                    callback.onReadCompleted(this, buildResponseInfo(200, "OK", "h2", emptyMap()), buffer)
                } else {
                    callback.onSucceeded(this, buildResponseInfo(200, "OK", "h2", emptyMap()))
                }
            }
        }

        override fun cancel() {
            canceled = true
            executor.execute {
                callback.onCanceled(this, null)
            }
        }

        override fun isDone(): Boolean = canceled
        override fun getStatus(listener: StatusListener?) {
            val custom = customGetStatus
            if (custom != null) {
                custom(listener)
                return
            }
            val status = statusProvider()
            if (status >= 0) {
                listener?.onStatus(status)
            }
        }
    }

    private fun fakeResponseInfo(
        code: Int,
        text: String,
        protocol: String,
        headers: Map<String, List<String>>,
        finalUrl: String = "https://pixshaft.com/",
    ): UrlResponseInfo = buildResponseInfo(code, text, protocol, headers, finalUrl)

    companion object {
        private fun buildResponseInfo(
            code: Int,
            text: String,
            protocol: String,
            headers: Map<String, List<String>>,
            finalUrl: String = "https://pixshaft.com/",
        ): UrlResponseInfo =
            object : UrlResponseInfo() {
                override fun getUrl(): String = finalUrl
                override fun getUrlChain(): List<String> = listOf(url)
                override fun getHttpStatusCode(): Int = code
                override fun getHttpStatusText(): String = text
                override fun getAllHeadersAsList(): List<Map.Entry<String, String>> =
                    headers.entries.flatMap { (k, vs) -> vs.map { java.util.AbstractMap.SimpleEntry(k, it) } }

                override fun getAllHeaders(): Map<String, List<String>> = headers
                override fun wasCached(): Boolean = false
                override fun getNegotiatedProtocol(): String = protocol
                override fun getProxyServer(): String = ""
                override fun getReceivedByteCount(): Long = 0L
            }
    }

    private fun fakeNetworkException(code: Int, retryable: Boolean): NetworkException =
        object : NetworkException("network error $code", null) {
            override fun getErrorCode(): Int = code
            override fun getCronetInternalErrorCode(): Int = -1
            override fun immediatelyRetryable(): Boolean = retryable
        }
}
