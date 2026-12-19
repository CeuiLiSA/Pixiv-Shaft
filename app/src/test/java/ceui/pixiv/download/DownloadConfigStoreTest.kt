package ceui.pixiv.download

import android.app.Application
import android.content.Context
import ceui.lisa.activities.Shaft
import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.BucketDefaults
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.DownloadConfigJson
import ceui.pixiv.download.config.DownloadConfigStore
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import com.hjq.toast.Toaster
import com.hjq.toast.config.IToastInterceptor
import com.tencent.mmkv.MMKV
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [DownloadConfigStoreTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class DownloadConfigStoreTest {

    private val defaults = BucketDefaults(
        template = "fallback/{id}.{ext}",
        storage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images),
    )

    private val fallbackConfig = config("fallback/{id}.{ext}")

    private var previousShaftContext: Context? = null
    private var previousToastInterceptor: IToastInterceptor? = null
    private var lastToast: String? = null

    private fun config(template: String = "d/{id}.{ext}") =
        DownloadConfig(defaults = defaults.copy(template = template))

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        MemoryMMKV.reset()
        lastToast = null
        previousShaftContext = Shaft.getContext()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Toaster.init(app)
        previousToastInterceptor = Toaster.getInterceptor()
        Toaster.setInterceptor { params ->
            lastToast = params.text?.toString()
            true
        }
    }

    @After
    fun tearDown() {
        Toaster.setInterceptor(previousToastInterceptor)
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", previousShaftContext)
        MemoryMMKV.reset()
    }

    @Test
    fun `load parses stored JSON once and reuses the cache`() {
        val stored = config("stored/{id}.{ext}")
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, DownloadConfigJson.toJson(stored))
        val store = DownloadConfigStore({ fallbackConfig })

        val first = store.load()
        val second = store.loadOrFallback()
        val third = store.load()

        assertTrue(first is DownloadConfigStore.LoadResult.Ok)
        assertEquals(stored, first.config)
        assertEquals(stored, second)
        assertEquals(first, third)
        assertTrue(first.config === third.config)
        assertEquals(1, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `first run returns fresh fallback on every load without writing`() {
        var fallbackCalls = 0
        val store = DownloadConfigStore({
            fallbackCalls++
            config("fallback$fallbackCalls/{id}.{ext}")
        })

        val first = store.load()
        val second = store.load()

        assertTrue(first is DownloadConfigStore.LoadResult.FirstRun)
        assertTrue(second is DownloadConfigStore.LoadResult.FirstRun)
        assertEquals("fallback1/{id}.{ext}", first.config.defaults.template)
        assertEquals("fallback2/{id}.{ext}", second.config.defaults.template)
        assertEquals(2, fallbackCalls)
        assertEquals(2, MemoryMMKV.decodeCount.get())
        assertNull(MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY))
    }

    @Test
    fun `save updates cache for immediate reads without another decode`() {
        val store = DownloadConfigStore({ fallbackConfig })
        assertTrue(store.load() is DownloadConfigStore.LoadResult.FirstRun)
        val updated = config("saved/{id}.{ext}").copy(pageIndexFrom1 = false)

        store.save(updated)

        val loaded = store.load()
        assertTrue(loaded is DownloadConfigStore.LoadResult.Ok)
        assertEquals(updated, loaded.config)
        assertEquals(1, MemoryMMKV.decodeCount.get())
        assertEquals(
            DownloadConfigJson.toJson(updated),
            MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY),
        )
    }

    @Test
    fun `update applies on cached config, persists and refreshes cache`() {
        val stored = config("stored/{id}.{ext}")
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, DownloadConfigJson.toJson(stored))
        val store = DownloadConfigStore({ fallbackConfig })
        assertEquals(stored, store.loadOrFallback())

        val next = store.update { it.copy(pageIndexFrom1 = false, padPageNumber = true) }

        assertFalse(next.pageIndexFrom1)
        assertTrue(next.padPageNumber)
        assertEquals(1, MemoryMMKV.decodeCount.get())
        val loaded = store.load()
        assertTrue(loaded is DownloadConfigStore.LoadResult.Ok)
        assertEquals(next, loaded.config)
        assertEquals(1, MemoryMMKV.decodeCount.get())
        assertEquals(
            DownloadConfigJson.toJson(next),
            MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY),
        )
    }

    @Test
    fun `reset invalidates cache and reports FirstRun with fresh fallback`() {
        MemoryMMKV.put(
            DownloadConfigStore.DEFAULT_MMKV_ID,
            KEY,
            DownloadConfigJson.toJson(config("stored/{id}.{ext}")),
        )
        var fallbackCalls = 0
        val store = DownloadConfigStore({
            fallbackCalls++
            fallbackConfig
        })
        assertTrue(store.load() is DownloadConfigStore.LoadResult.Ok)
        assertEquals(1, MemoryMMKV.decodeCount.get())

        store.reset()

        assertNull(MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY))
        val loaded = store.load()
        assertTrue(loaded is DownloadConfigStore.LoadResult.FirstRun)
        assertEquals(fallbackConfig, loaded.config)
        assertEquals(1, fallbackCalls)
        assertEquals(2, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `corrupt payload is reported every time, preserved, and recovers when repaired`() {
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, "{not-json")
        var fallbackCalls = 0
        val store = DownloadConfigStore({
            fallbackCalls++
            fallbackConfig
        })

        val first = store.load()
        val second = store.load()

        assertTrue(first is DownloadConfigStore.LoadResult.Corrupt)
        assertTrue(second is DownloadConfigStore.LoadResult.Corrupt)
        assertEquals(fallbackConfig, first.config)
        assertEquals("{not-json", MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY))
        assertEquals(2, MemoryMMKV.decodeCount.get())

        val repaired = config("fixed/{id}.{ext}")
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, DownloadConfigJson.toJson(repaired))
        val recovered = store.load()
        assertTrue(recovered is DownloadConfigStore.LoadResult.Ok)
        assertEquals(repaired, recovered.config)
        assertEquals(3, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `decode failure is not cached so a later read can recover`() {
        val stored = config("stored/{id}.{ext}")
        MemoryMMKV.put(FAILING_ID, KEY, DownloadConfigJson.toJson(stored))
        MemoryMMKV.failingIds += FAILING_ID
        val store = DownloadConfigStore({ fallbackConfig }, FAILING_ID)

        val failed = store.load()
        assertTrue(failed is DownloadConfigStore.LoadResult.Corrupt)
        assertEquals(fallbackConfig, failed.config)
        assertEquals(1, MemoryMMKV.decodeCount.get())

        MemoryMMKV.failingIds -= FAILING_ID
        val recovered = store.load()
        assertTrue(recovered is DownloadConfigStore.LoadResult.Ok)
        assertEquals(stored, recovered.config)
        assertEquals(2, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `cached config is isolated from caller mutation`() {
        val perBucket = mutableMapOf<Bucket, BucketConfig>(
            Bucket.Novel to BucketConfig(template = "novel/{id}.txt"),
        )
        val store = DownloadConfigStore({ fallbackConfig })
        store.save(config().copy(perBucket = perBucket))

        perBucket[Bucket.Illust] = BucketConfig(template = "mutated/{id}.{ext}")
        val loaded = store.loadOrFallback()

        assertEquals(BucketConfig(template = "novel/{id}.txt"), loaded.perBucket[Bucket.Novel])
        assertNull(loaded.perBucket[Bucket.Illust])
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (loaded.perBucket as MutableMap<Bucket, BucketConfig>)[Bucket.Illust] =
                BucketConfig(template = "x")
        }
    }

    @Test
    fun `new store instance observes only persisted state, not another instance cache`() {
        // 缓存为 store 实例级，同一 mmkvId 按约束在进程内保持单例（经 DownloadsRegistry.store）；
        // 其他实例不会共享缓存，只能看到已经落盘的内容。
        val persisted = config("persisted/{id}.{ext}")
        MemoryMMKV.put("shared_id", KEY, DownloadConfigJson.toJson(persisted))
        val storeA = DownloadConfigStore({ config("fallbackA/{id}.{ext}") }, "shared_id")
        val storeB = DownloadConfigStore({ config("fallbackB/{id}.{ext}") }, "shared_id")
        assertEquals(persisted, storeA.loadOrFallback())
        assertEquals(persisted, storeB.loadOrFallback())

        storeB.save(config("b/{id}.{ext}"))

        assertEquals("b/{id}.{ext}", storeB.load().config.defaults.template)
        assertEquals(persisted, storeA.loadOrFallback())
        val storeC = DownloadConfigStore({ fallbackConfig }, "shared_id")
        assertEquals("b/{id}.{ext}", storeC.load().config.defaults.template)
    }

    @Test
    fun `concurrent loads parse once and all see the same config`() {
        val stored = config("stored/{id}.{ext}")
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, DownloadConfigJson.toJson(stored))
        val store = DownloadConfigStore({ fallbackConfig })
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (1..threads).map {
                pool.submit<DownloadConfig> {
                    start.await()
                    store.loadOrFallback()
                }
            }
            start.countDown()
            results.forEach { assertEquals(stored, it.get(5, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `concurrent saves keep cache consistent with persisted payload`() {
        val store = DownloadConfigStore({ fallbackConfig })
        store.load()
        val threads = 4
        val iterations = 20
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val tasks = (1..threads).map { thread ->
                pool.submit {
                    start.await()
                    repeat(iterations) { round ->
                        store.save(config("t$thread-$round/{id}.{ext}"))
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val persisted = DownloadConfigJson.fromJson(
            MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY)!!,
        )
        assertEquals(persisted, store.loadOrFallback())
        assertEquals(1, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `rejected encode clears cache, reports failure, and keeps previous persisted config`() {
        val old = config("old/{id}.{ext}")
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, DownloadConfigJson.toJson(old))
        val store = DownloadConfigStore({ fallbackConfig })
        assertEquals(old, store.loadOrFallback())
        assertEquals(1, MemoryMMKV.decodeCount.get())

        MemoryMMKV.rejectEncodeIds += DownloadConfigStore.DEFAULT_MMKV_ID
        store.save(config("new/{id}.{ext}"))

        assertNotNull(lastToast)
        assertEquals(DownloadConfigJson.toJson(old), MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY))
        val loaded = store.load()
        assertTrue(loaded is DownloadConfigStore.LoadResult.Ok)
        assertEquals(old, loaded.config)
        assertEquals(2, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `rejected encode on empty store leaves FirstRun`() {
        val store = DownloadConfigStore({ fallbackConfig })
        assertTrue(store.load() is DownloadConfigStore.LoadResult.FirstRun)
        assertEquals(1, MemoryMMKV.decodeCount.get())

        MemoryMMKV.rejectEncodeIds += DownloadConfigStore.DEFAULT_MMKV_ID
        store.save(config("new/{id}.{ext}"))

        assertNotNull(lastToast)
        assertNull(MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY))
        val loaded = store.load()
        assertTrue(loaded is DownloadConfigStore.LoadResult.FirstRun)
        assertEquals(fallbackConfig, loaded.config)
        assertEquals(2, MemoryMMKV.decodeCount.get())
    }

    @Test
    fun `failed update returns previous persisted config and reports failure`() {
        val old = config("old/{id}.{ext}")
        MemoryMMKV.put(DownloadConfigStore.DEFAULT_MMKV_ID, KEY, DownloadConfigJson.toJson(old))
        val store = DownloadConfigStore({ fallbackConfig })
        assertEquals(old, store.loadOrFallback())

        MemoryMMKV.rejectEncodeIds += DownloadConfigStore.DEFAULT_MMKV_ID
        val result = store.update { it.copy(pageIndexFrom1 = false, padPageNumber = true) }

        assertEquals(old, result)
        assertNotNull(lastToast)
        assertEquals(DownloadConfigJson.toJson(old), MemoryMMKV.raw(DownloadConfigStore.DEFAULT_MMKV_ID, KEY))
        assertEquals(old, store.loadOrFallback())
    }

    private companion object {
        const val KEY = "config"
        const val FAILING_ID = "failing_decode_v1"
    }

    @Implements(MMKV::class, isInAndroidSdk = false)
    class MemoryMMKV {

        @RealObject
        lateinit var real: MMKV

        @Implementation
        fun decodeString(key: String): String? = decodeString(key, null)

        @Implementation
        fun decodeString(key: String, defaultValue: String?): String? {
            decodeCount.incrementAndGet()
            val id = idOf(real)
            if (id in failingIds) throw IllegalStateException("MMKV not initialized")
            return synchronized(storage) { bucket(id)[key] as? String } ?: defaultValue
        }

        @Implementation
        fun encode(key: String, value: String): Boolean {
            val id = idOf(real)
            if (id in rejectEncodeIds) return false
            synchronized(storage) { bucket(id)[key] = value }
            return true
        }

        @Implementation
        fun removeValueForKey(key: String) {
            synchronized(storage) { bucket(idOf(real)).remove(key) }
        }

        private fun bucket(id: String): MutableMap<String, Any> =
            storage.getOrPut(id) { Collections.synchronizedMap(mutableMapOf()) }

        companion object {
            val decodeCount = AtomicInteger()
            val failingIds: MutableSet<String> = mutableSetOf()
            val rejectEncodeIds: MutableSet<String> = mutableSetOf()
            private val storage = mutableMapOf<String, MutableMap<String, Any>>()
            private val ids = IdentityHashMap<MMKV, String>()

            fun reset() {
                decodeCount.set(0)
                failingIds.clear()
                rejectEncodeIds.clear()
                synchronized(storage) { storage.clear() }
                synchronized(ids) { ids.clear() }
            }

            fun put(id: String, key: String, value: String) {
                synchronized(storage) {
                    storage.getOrPut(id) { Collections.synchronizedMap(mutableMapOf()) }[key] = value
                }
            }

            fun raw(id: String, key: String): String? =
                synchronized(storage) { storage[id]?.get(key) as? String }

            fun idOf(instance: MMKV): String =
                synchronized(ids) { ids[instance] ?: error("Unknown MMKV instance") }

            @JvmStatic
            @Implementation
            fun mmkvWithID(id: String): MMKV {
                val instance = ReflectionHelpers.callConstructor(
                    MMKV::class.java,
                    ClassParameter.from(Long::class.javaPrimitiveType, 0L),
                )
                synchronized(ids) { ids[instance] = id }
                synchronized(storage) {
                    storage.getOrPut(id) { Collections.synchronizedMap(mutableMapOf()) }
                }
                return instance
            }
        }
    }
}
