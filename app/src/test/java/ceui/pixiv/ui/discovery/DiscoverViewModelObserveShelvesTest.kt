package ceui.pixiv.ui.discovery

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import ceui.lisa.activities.Shaft
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Settings
import ceui.loxia.User
import ceui.pixiv.api.API
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.discovery.DiscoveryPool
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.shaftapi.PixshaftApi
import java.lang.reflect.Proxy
import javax.inject.Provider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DiscoverViewModelObserveShelvesTest {

    @Test
    fun `observeShelves skips premature null and avoids re-delivering unchanged shelves on STOPPED to STARTED`() {
        val app = RuntimeEnvironment.getApplication()
        val prevSettings = Shaft.sSettings
        val prevContext = Shaft.getContext()
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        try {
            var pixshaftProviderCalls = 0
            var latestFetchCount = 0
            val fakeApi = Proxy.newProxyInstance(
                API::class.java.classLoader,
                arrayOf(API::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getNewWorks" -> {
                        latestFetchCount++
                        ListIllust().apply {
                            illusts = listOf(
                                Illust(
                                    id = 1000L + latestFetchCount,
                                    title = "t$latestFetchCount",
                                    type = "illust",
                                    user = User(id = 42L, name = "author"),
                                    page_count = 1,
                                    width = 800,
                                    height = 600,
                                    visible = true,
                                ),
                            )
                        }
                    }
                    else -> error("Unexpected API call: ${method.name}")
                }
            } as API

            val vm = DiscoverViewModel(
                appContext = app,
                discoveryPool = DiscoveryPool(app, ProfileManager(app)),
                settingsProvider = SettingsProvider { Settings() },
                apiProvider = Provider { fakeApi },
                pixshaftApiProvider = Provider {
                    pixshaftProviderCalls++
                    error("PixshaftApi must stay lazy when server topic shelf is not requested")
                },
                objectPool = ObjectPool,
            )

            // Constructing DiscoverViewModel must not eagerly touch PixshaftApi.
            assertEquals(0, pixshaftProviderCalls)

            val owner = object : LifecycleOwner {
                val registry = LifecycleRegistry(this)
                override val lifecycle: Lifecycle get() = registry
            }
            var topicCount = 0
            val deliveredLatestIds = mutableListOf<Long?>()
            vm.observeShelves(
                owner = owner,
                onTopicUpdates = { topicCount++ },
                onPrimeTags = {},
                onLatest = { list -> deliveredLatestIds += list.firstOrNull()?.id },
                onSiteRecommend = {},
                onRecentHot = {},
            )

            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            shadowOf(Looper.getMainLooper()).idle()

            // Before load runs, topicUpdates must not prematurely emit null.
            assertEquals(0, topicCount)
            assertEquals(emptyList<Long?>(), deliveredLatestIds)

            vm.reload(includeServerShelves = false)
            awaitCondition { topicCount == 1 && deliveredLatestIds.size == 1 }
            assertEquals(listOf(1001L), deliveredLatestIds)

            // Returning from a detail screen (STOPPED -> STARTED) must not re-deliver unchanged shelves.
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            shadowOf(Looper.getMainLooper()).idle()
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, topicCount)
            assertEquals(listOf(1001L), deliveredLatestIds)

            // An explicit reload that produces a fresh list must still be delivered.
            vm.reload(includeServerShelves = false)
            awaitCondition { deliveredLatestIds.size == 2 }
            assertEquals(listOf(1001L, 1002L), deliveredLatestIds)
            assertEquals(0, pixshaftProviderCalls)

            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        } finally {
            Shaft.sSettings = prevSettings
            ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Timed out waiting for condition")
            }
            Thread.sleep(10)
        }
    }
}
