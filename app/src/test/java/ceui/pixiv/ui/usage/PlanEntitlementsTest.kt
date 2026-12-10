package ceui.pixiv.ui.usage

import android.app.Application
import android.graphics.Color
import android.os.Looper
import androidx.core.graphics.ColorUtils
import ceui.lisa.BuildConfig
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.config.RemoteAppConfigPlanTest
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.AppConfigResponse
import ceui.pixiv.shaftapi.Nana7miPlan
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    application = Application::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class PlanEntitlementsTest {

    @Before
    fun setUp() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val account = AccountResponse().apply {
            access_token = "tok"
            user = User(id = 9527L, name = "Alice")
        }
        SessionManager.updateSession(account)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
    }

    @Test
    fun `effectiveOwnedTier respects owned field, expiry, and ignores search trial floor`() {
        val now = 1_700_000_000_000L
        assertEquals(MembershipTier.FREE, (null as Nana7miPlan?).effectiveOwnedTier(now))
        assertEquals(
            MembershipTier.FREE,
            Nana7miPlan(key = "max", owned = "free", source = "trial").effectiveOwnedTier(now),
        )
        assertEquals(
            MembershipTier.PRO,
            Nana7miPlan(key = "pro", owned = "pro", ownedExpiresAt = now + 60_000L).effectiveOwnedTier(now),
        )
        assertEquals(
            MembershipTier.FREE,
            Nana7miPlan(key = "pro", owned = "pro", ownedExpiresAt = now - 1L).effectiveOwnedTier(now),
        )
        assertEquals(
            MembershipTier.MAX,
            Nana7miPlan(key = "max", owned = "max", ownedExpiresAt = null).effectiveOwnedTier(now),
        )
        assertEquals(
            MembershipTier.FREE,
            Nana7miPlan(key = "max", owned = "max", ownedExpiresAt = now).effectiveOwnedTier(now),
        )
    }

    @Test
    fun `tier hierarchy enforces Free less than Pro less than Max`() {
        assertTrue(MembershipTier.FREE.satisfies(MembershipTier.FREE))
        assertFalse(MembershipTier.FREE.satisfies(MembershipTier.PRO))
        assertFalse(MembershipTier.FREE.satisfies(MembershipTier.MAX))

        assertTrue(MembershipTier.PRO.satisfies(MembershipTier.FREE))
        assertTrue(MembershipTier.PRO.satisfies(MembershipTier.PRO))
        assertFalse(MembershipTier.PRO.satisfies(MembershipTier.MAX))

        assertTrue(MembershipTier.MAX.satisfies(MembershipTier.FREE))
        assertTrue(MembershipTier.MAX.satisfies(MembershipTier.PRO))
        assertTrue(MembershipTier.MAX.satisfies(MembershipTier.MAX))
    }

    @Test
    fun `entitlements reactively unlock on plan upgrades and respect remote kill switch`() {
        assumeFalse(BuildConfig.IS_LITE)
        var now = System.currentTimeMillis()
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)
        ReflectionHelpers.setField(config, "fetchedForUid", 9527L)
        val entitlements = PlanEntitlements(config, isLite = false, clock = { now })

        // 默认未拉到 /v1/config 或服务端未开启：不感知门控，所有榜单放行
        assertFalse(entitlements.isRankGateEnabled)
        assertTrue(entitlements.hasAccess(MembershipTier.FREE))
        assertTrue(entitlements.hasAccess(MembershipTier.PRO))
        assertTrue(entitlements.hasAccess(MembershipTier.MAX))

        // 服务端显式下发 rankGateEnabled=true 动态开启门控：未订阅仅可访问 FREE
        config.apply(
            uid = 9527L,
            response = AppConfigResponse(uid = 9527L, rankGateEnabled = true),
        )
        assertTrue(entitlements.isRankGateEnabled)
        assertTrue(entitlements.hasAccess(MembershipTier.FREE))
        assertFalse(entitlements.hasAccess(MembershipTier.PRO))
        assertFalse(entitlements.hasAccess(MembershipTier.MAX))

        // 升级为 PRO：PRO 立刻解锁，MAX 仍受控
        val proExpiry = now + 86_400_000L
        config.updateNana7miPlan(
            9527L,
            Nana7miPlan(key = "pro", owned = "pro", ownedExpiresAt = proExpiry, source = "subscription"),
        )
        assertEquals(MembershipTier.PRO, entitlements.snapshot.value.tier)
        assertTrue(entitlements.hasAccess(MembershipTier.PRO))
        assertFalse(entitlements.hasAccess(MembershipTier.MAX))

        // 升级为 MAX：PRO 与 MAX 全部解锁
        config.updateNana7miPlan(
            9527L,
            Nana7miPlan(key = "max", owned = "max", ownedExpiresAt = now + 30 * 86_400_000L, source = "subscription"),
        )
        assertEquals(MembershipTier.MAX, entitlements.snapshot.value.tier)
        assertTrue(entitlements.hasAccess(MembershipTier.PRO))
        assertTrue(entitlements.hasAccess(MembershipTier.MAX))

        // 跨过到期时刻（未重启进程）：实时时钟校验自动回落 FREE
        now += 31 * 86_400_000L
        assertEquals(MembershipTier.FREE, entitlements.currentTier())
        assertFalse(entitlements.hasAccess(MembershipTier.PRO))

        // 服务端下发 rankGateEnabled=false 紧急关停：所有榜单立即免门控
        config.apply(
            uid = 9527L,
            response = AppConfigResponse(uid = 9527L, rankGateEnabled = false),
        )
        assertFalse(entitlements.snapshot.value.rankGateEnabled)
        assertTrue(entitlements.hasAccess(MembershipTier.PRO))
        assertTrue(entitlements.hasAccess(MembershipTier.MAX))

        // 服务端恢复 rankGateEnabled=true：门控重新生效
        config.apply(
            uid = 9527L,
            response = AppConfigResponse(uid = 9527L, rankGateEnabled = true),
        )
        assertTrue(entitlements.snapshot.value.rankGateEnabled)
        assertFalse(entitlements.hasAccess(MembershipTier.PRO))
    }

    @Test
    fun `lite flavor always bypasses rank gate`() {
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)
        val entitlements = PlanEntitlements(config, isLite = true, clock = { 1_700_000_000_000L })

        assertFalse(entitlements.isRankGateEnabled)
        assertTrue(entitlements.hasAccess(MembershipTier.PRO))
        assertTrue(entitlements.hasAccess(MembershipTier.MAX))
    }

    @Test
    fun `account switch and logout immediately drop previous account MAX entitlement`() {
        assumeFalse(BuildConfig.IS_LITE)
        val now = System.currentTimeMillis()
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)
        ReflectionHelpers.setField(config, "fetchedForUid", 9527L)
        val entitlements = PlanEntitlements(config, isLite = false, clock = { now })

        config.apply(
            uid = 9527L,
            response = AppConfigResponse(uid = 9527L, rankGateEnabled = true),
        )
        val maxPlan = Nana7miPlan(
            key = "max",
            owned = "max",
            ownedExpiresAt = now + 30 * 86_400_000L,
            source = "subscription",
        )
        config.updateNana7miPlan(9527L, maxPlan)
        assertEquals(MembershipTier.MAX, entitlements.currentTier())
        assertTrue(entitlements.hasAccess(MembershipTier.MAX))

        // 切到免费账号 B（服务端开启门控）：必须立刻降回 FREE，不能泄漏账号 A 的 MAX
        val accountB = AccountResponse().apply {
            access_token = "tok-b"
            user = User(id = 4321L, name = "Bob")
        }
        SessionManager.updateSession(accountB)
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setField(config, "fetchedForUid", 4321L)
        config.apply(
            uid = 4321L,
            response = AppConfigResponse(uid = 4321L, rankGateEnabled = true),
        )
        assertEquals(MembershipTier.FREE, entitlements.currentTier())
        assertEquals(MembershipTier.FREE, entitlements.snapshot.value.tier)
        assertFalse(entitlements.hasAccess(MembershipTier.PRO))
        assertFalse(entitlements.hasAccess(MembershipTier.MAX))

        // 切回账号 A：从按 uid 分键的本地缓存立即恢复 MAX
        val accountA = AccountResponse().apply {
            access_token = "tok-a"
            user = User(id = 9527L, name = "Alice")
        }
        SessionManager.updateSession(accountA)
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setField(config, "fetchedForUid", 9527L)
        assertEquals(MembershipTier.MAX, entitlements.currentTier())
        assertTrue(entitlements.hasAccess(MembershipTier.MAX))

        // 退出登录（uid=0）：必须立刻清空权益；门控开启时游客也受控
        SessionManager.updateSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setField(config, "fetchedForUid", 0L)
        config.apply(
            uid = 0L,
            response = AppConfigResponse(uid = null, rankGateEnabled = true),
        )
        assertEquals(MembershipTier.FREE, entitlements.currentTier())
        assertEquals(null, config.nana7miPlan)
        assertFalse(entitlements.hasAccess(MembershipTier.PRO))
    }

    @Test
    fun `forgetUid clears active account in-memory plan and emits FREE immediately`() {
        assumeFalse(BuildConfig.IS_LITE)
        val now = System.currentTimeMillis()
        val config = RemoteAppConfig()
        ReflectionHelpers.getField<AtomicBoolean>(config, "initialized").set(true)
        ReflectionHelpers.setField(config, "fetchedForUid", 9527L)
        val entitlements = PlanEntitlements(config, isLite = false, clock = { now })

        config.apply(
            uid = 9527L,
            response = AppConfigResponse(uid = 9527L, rankGateEnabled = true),
        )
        config.updateNana7miPlan(
            9527L,
            Nana7miPlan(key = "max", owned = "max", ownedExpiresAt = now + 86_400_000L, source = "subscription"),
        )
        assertEquals(MembershipTier.MAX, entitlements.snapshot.value.tier)
        assertTrue(entitlements.isRankGateEnabled)

        config.forgetUid(9527L)
        ReflectionHelpers.setField(config, "fetchedForUid", 9527L)
        assertEquals(MembershipTier.FREE, entitlements.snapshot.value.tier)
        assertEquals(null, config.nana7miPlan)
        assertFalse(entitlements.isRankGateEnabled)
    }

    @Test
    fun `brand solid pill colors satisfy WCAG AA 4_5 contrast with white text`() {
        val proContrast = ColorUtils.calculateContrast(Color.WHITE, PlanBrand.PRO.solidFill)
        val maxContrast = ColorUtils.calculateContrast(Color.WHITE, PlanBrand.MAX.solidFill)
        assertTrue("PRO solid pill contrast $proContrast < 4.5", proContrast >= 4.5)
        assertTrue("MAX solid pill contrast $maxContrast < 4.5", maxContrast >= 4.5)
    }
}
