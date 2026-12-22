package ceui.lisa.http

import ceui.lisa.activities.Shaft
import ceui.lisa.core.Manager
import ceui.lisa.utils.Settings
import ceui.pixiv.muzei.ShaftMuzeiArtProvider
import ceui.pixiv.ui.bulk.buildUgoiraHttpClient
import ceui.pixiv.ui.bulk.ugoiraHttpClient
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ImageMediaClientsRoutingTest.TestApplication::class)
class ImageMediaClientsRoutingTest {
    class TestApplication : Shaft() {
        val baseMarker = Interceptor { chain -> chain.proceed(chain.request()) }
        val cronetMarker = Interceptor { chain -> chain.proceed(chain.request()) }
        var useCronetImageClient = true
        var imageLoadingClientCalls = 0
        val baseClient: OkHttpClient by lazy {
            downloadProgress.install(OkHttpClient.Builder().addInterceptor(baseMarker)).build()
        }
        val imageClient: OkHttpClient by lazy {
            baseClient.newBuilder().addInterceptor(cronetMarker).build()
        }

        override fun onCreate() = Unit
        override fun getOkHttpClient(): OkHttpClient = baseClient
        override fun getImageLoadingOkHttpClient(): OkHttpClient {
            imageLoadingClientCalls++
            return if (useCronetImageClient) imageClient else baseClient
        }
    }

    private var savedContext: android.content.Context? = null
    private var savedSettings: Settings? = null
    private lateinit var savedHostMode: ImageHostManager.Mode

    @Before
    fun setUp() {
        savedContext = Shaft.getContext()
        savedSettings = Shaft.sSettings
        savedHostMode = ImageHostManager.getMode()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", savedContext)
        Shaft.sSettings = savedSettings
        ImageHostManager.setMode(savedHostMode)
    }

    @Test
    fun managerDownloadClientUsesImageLoadingClientAndPreservesAppInterceptors() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val manager = ReflectionHelpers.callConstructor(Manager::class.java)
        val downloadClient: OkHttpClient = ReflectionHelpers.callInstanceMethod(manager, "getDownloadOkHttpClient")

        assertTrue(
            "Manager download client must inherit imageLoadingOkHttpClient's Cronet interceptor",
            downloadClient.interceptors.contains(app.cronetMarker),
        )
        assertTrue(downloadClient.interceptors.contains(app.baseMarker))
        assertFalse(
            "Manager download client must strip display progress network interceptor",
            downloadClient.networkInterceptors.contains(app.downloadProgress.interceptor),
        )
        assertEquals(listOf(Protocol.HTTP_1_1), downloadClient.protocols)
    }

    @Test
    fun ugoiraHttpClientUsesImageLoadingClientWith120sReadTimeout() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val client = ugoiraHttpClient

        assertTrue(
            "Ugoira zip client must inherit imageLoadingOkHttpClient's Cronet interceptor",
            client.interceptors.contains(app.cronetMarker),
        )
        assertEquals(120_000, client.readTimeoutMillis)

        val built = buildUgoiraHttpClient(app.imageClient)
        assertTrue(built.interceptors.contains(app.cronetMarker))
        assertEquals(120_000, built.readTimeoutMillis)
    }

    @Test
    fun muzeiImageClientUsesImageLoadingClientWith120sReadTimeout() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val client = ShaftMuzeiArtProvider.imageClient

        assertTrue(
            "Muzei image client must inherit imageLoadingOkHttpClient's Cronet interceptor",
            client.interceptors.contains(app.cronetMarker),
        )
        assertEquals(120_000, client.readTimeoutMillis)

        val built = ShaftMuzeiArtProvider.buildImageClient(app.imageClient)
        assertTrue(built.interceptors.contains(app.cronetMarker))
        assertEquals(120_000, built.readTimeoutMillis)
    }

    @Test
    fun mediaClientsCachePerBaseAndRefreshWhenImageLoadingClientSwitches() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val manager = ReflectionHelpers.callConstructor(Manager::class.java)

        app.useCronetImageClient = false
        val ugoiraNonCf = ugoiraHttpClient
        val muzeiNonCf = ShaftMuzeiArtProvider.imageClient
        val managerNonCf: OkHttpClient = ReflectionHelpers.callInstanceMethod(manager, "getDownloadOkHttpClient")
        assertFalse(ugoiraNonCf.interceptors.contains(app.cronetMarker))
        assertFalse(muzeiNonCf.interceptors.contains(app.cronetMarker))
        assertFalse(managerNonCf.interceptors.contains(app.cronetMarker))
        assertSame(ugoiraNonCf, ugoiraHttpClient)
        assertSame(muzeiNonCf, ShaftMuzeiArtProvider.imageClient)
        assertSame(managerNonCf, ReflectionHelpers.callInstanceMethod(manager, "getDownloadOkHttpClient"))

        app.useCronetImageClient = true
        val ugoiraCf = ugoiraHttpClient
        val muzeiCf = ShaftMuzeiArtProvider.imageClient
        val managerCf: OkHttpClient = ReflectionHelpers.callInstanceMethod(manager, "getDownloadOkHttpClient")
        assertTrue(ugoiraCf.interceptors.contains(app.cronetMarker))
        assertTrue(muzeiCf.interceptors.contains(app.cronetMarker))
        assertTrue(managerCf.interceptors.contains(app.cronetMarker))
        assertSame(ugoiraCf, ugoiraHttpClient)
        assertSame(muzeiCf, ShaftMuzeiArtProvider.imageClient)
        assertSame(managerCf, ReflectionHelpers.callInstanceMethod(manager, "getDownloadOkHttpClient"))
    }

    @Test
    fun managerDownloadReadTimeoutDoesNotInitializeImageLoadingClient() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val manager = ReflectionHelpers.callConstructor(Manager::class.java)

        assertEquals(app.baseClient.readTimeoutMillis.toLong(), manager.downloadReadTimeoutMillis)
        assertEquals(
            "UI thread read-timeout query must not trigger Cronet image client initialization",
            0,
            app.imageLoadingClientCalls,
        )
    }

    @Test
    fun shaftGetImageLoadingOkHttpClientFallsBackToBaseWhenNotDirectCf() {
        val base = OkHttpClient()
        val shaft = object : Shaft() {
            override fun onCreate() = Unit
            override fun getOkHttpClient(): OkHttpClient = base
        }

        Shaft.sSettings = null
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
        assertSame(base, shaft.imageLoadingOkHttpClient)

        Shaft.sSettings = Settings().apply { isDirectConnect = false }
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
        assertSame(base, shaft.imageLoadingOkHttpClient)

        Shaft.sSettings = Settings().apply { isDirectConnect = true }
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
        assertSame(base, shaft.imageLoadingOkHttpClient)
    }

    @Test
    fun cronetCopyRequestHeadersStripsHopByHopHeadersAndKeepsMediaHeaders() {
        val headers = Headers.Builder()
            .add("Referer", "https://app-api.pixiv.net/")
            .add("User-Agent", "PixivAndroidApp/5.0.234")
            .add("Accept-Encoding", "identity")
            .add("Range", "bytes=65536-")
            .add("If-Range", "\"etag-v1\"")
            .add("Connection", "close")
            .add("connection", "keep-alive")
            .add("Keep-Alive", "timeout=5")
            .add("Proxy-Connection", "keep-alive")
            .add("Transfer-Encoding", "chunked")
            .add("Upgrade", "h2c")
            .build()

        val forwarded = mutableListOf<Pair<String, String>>()
        CronetInterceptor.copyRequestHeaders(headers) { name, value ->
            forwarded.add(name to value)
        }

        assertEquals(
            listOf(
                "Referer" to "https://app-api.pixiv.net/",
                "User-Agent" to "PixivAndroidApp/5.0.234",
                "Accept-Encoding" to "identity",
                "Range" to "bytes=65536-",
                "If-Range" to "\"etag-v1\"",
            ),
            forwarded,
        )
    }
}
