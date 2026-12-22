package ceui.pixiv.config

import android.app.Application
import android.os.Looper
import ceui.lisa.BuildConfig
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.AppConfigResponse
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.shaftapi.WorkHarvestConfig
import com.tencent.mmkv.MMKV
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class RemoteAppConfigPlanTest {

    @Before
    fun setUp() {
        MemoryMMKV.values.clear()
        val account = AccountResponse().apply {
            access_token = "tok"
            user = User(id = 8102L, name = "Bob")
        }
        SessionManager.updateSession(account)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        MemoryMMKV.values.clear()
    }

    @Test
    fun `stale cold-start config fetch does not overwrite newer updateNana7miPlan`() {
        assumeFalse(BuildConfig.IS_LITE)
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)

        val fetchedRevision = config.capturePlanRevision()

        // Invite redemption finishes first and publishes Pro
        val proPlan = Nana7miPlan(
            key = "pro",
            owned = "pro",
            ownedExpiresAt = System.currentTimeMillis() + 7 * 86_400_000L,
            source = "subscription",
        )
        config.updateNana7miPlan(8102L, proPlan)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("pro", config.nana7miPlanLive.value?.owned)

        // Older /v1/config response arrives later with Free -> must be ignored for plan
        val staleFree = Nana7miPlan(key = "free", owned = "free", source = "free")
        config.apply(
            uid = 8102L,
            response = AppConfigResponse(
                uid = 8102L,
                nana7miSearchEnabled = true,
                plan = staleFree,
            ),
            expectedPlanRevision = fetchedRevision,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("pro", config.nana7miPlanLive.value?.owned)
        assertEquals(true, config.nana7miSearchEnabled)

        // Subsequent fresh config fetch updates plan normally
        val freshRevision = config.capturePlanRevision()
        val maxPlan = Nana7miPlan(
            key = "max",
            owned = "max",
            ownedExpiresAt = System.currentTimeMillis() + 30 * 86_400_000L,
            source = "subscription",
        )
        config.apply(
            uid = 8102L,
            response = AppConfigResponse(uid = 8102L, plan = maxPlan),
            expectedPlanRevision = freshRevision,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("max", config.nana7miPlanLive.value?.owned)
    }

    @Test
    fun `lite build keeps nana7miPlan null and nana7miSearchEnabled false`() {
        assumeTrue(BuildConfig.IS_LITE)
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)

        val proPlan = Nana7miPlan(
            key = "pro",
            owned = "pro",
            ownedExpiresAt = System.currentTimeMillis() + 7 * 86_400_000L,
            source = "subscription",
        )
        config.updateNana7miPlan(8102L, proPlan)
        config.apply(
            uid = 8102L,
            response = AppConfigResponse(
                uid = 8102L,
                nana7miSearchEnabled = true,
                plan = proPlan,
                workHarvest = WorkHarvestConfig(enabled = true, probeBatchSize = 150, ingestBatchSize = 50),
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(config.nana7miPlanLive.value)
        assertNull(config.nana7miPlan)
        assertFalse(config.nana7miSearchEnabled)
        assertTrue(config.workHarvestConfig.enabled)
        assertEquals(150, config.workHarvestConfig.probeBatchSize)
    }

    @Implements(MMKV::class, isInAndroidSdk = false)
    class MemoryMMKV {
        @Implementation fun count(): Long = values.size.toLong()
        @Implementation fun containsKey(key: String): Boolean = values.containsKey(key)
        @Implementation fun removeValueForKey(key: String) { values.remove(key) }
        @Implementation fun decodeBool(key: String, defaultValue: Boolean): Boolean = values[key] as? Boolean ?: defaultValue
        @Implementation fun decodeString(key: String, defaultValue: String?): String? = values[key] as? String ?: defaultValue
        @Implementation fun encode(key: String, value: Boolean): Boolean {
            values[key] = value
            return true
        }
        @Implementation fun encode(key: String, value: String): Boolean {
            values[key] = value
            return true
        }

        companion object {
            val values = mutableMapOf<String, Any>()

            @JvmStatic
            @Implementation
            fun defaultMMKV(): MMKV = newInstance()

            @JvmStatic
            @Implementation
            fun mmkvWithID(mmapID: String): MMKV = newInstance()

            private fun newInstance(): MMKV = ReflectionHelpers.callConstructor(
                MMKV::class.java,
                ClassParameter.from(Long::class.javaPrimitiveType, 0L),
            )
        }
    }
}
