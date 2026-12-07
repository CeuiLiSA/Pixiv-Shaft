package ceui.pixiv.login

import ceui.lisa.R
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.shaftapi.PixshaftApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class LoginInviteTest {

    private class InMemoryKv : InviteKeyValueStore {
        private val map = mutableMapOf<String, Any>()
        override fun getString(key: String): String? = map[key] as? String
        override fun putString(key: String, value: String) { map[key] = value }
        override fun getInt(key: String, defaultValue: Int): Int = map[key] as? Int ?: defaultValue
        override fun putInt(key: String, value: Int) { map[key] = value }
        override fun getLong(key: String, defaultValue: Long): Long = map[key] as? Long ?: defaultValue
        override fun putLong(key: String, value: Long) { map[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = map[key] as? Boolean ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun removeKeys(vararg keys: String) { keys.forEach(map::remove) }
    }

    private object DummySessionProvider : SessionProvider {
        override fun currentAccessToken(): String = "tok"
        override fun accessTokenOrBootstrap(): String = "tok"
        override fun refreshAfter401(staleAccessToken: String): String? = null
        override fun clearCurrentSession() {}
    }

    @Test
    fun `normalizeLoginInviteCode cleans spaces and case and rejects invalid codes`() {
        assertEquals("SHAFT2026", normalizeLoginInviteCode("  shaft 2026 "))
        assertEquals("A_B-12", normalizeLoginInviteCode("a_b-12"))
        assertNull(normalizeLoginInviteCode("abc"))
        assertNull(normalizeLoginInviteCode("BAD!"))
        assertNull(normalizeLoginInviteCode("A".repeat(33)))
    }

    @Test
    fun `PendingLoginInviteStore enforces armed flag, previousUid guard, and 24h TTL`() {
        var now = 1_000_000L
        val store = PendingLoginInviteStore(InMemoryKv()) { now }

        store.save(code = "shaft2026", plan = "pro", days = 7, previousUid = 111L)
        val saved = store.peekValid()
        assertNotNull(saved)
        assertEquals("SHAFT2026", saved?.code)
        assertFalse(saved!!.armed)
        // 未真正发起登录前不触发兑换
        assertNull(store.peekReadyFor(222L))

        store.markLoginInitiated(PendingLoginInviteStore.ENTRY_SIGNUP)
        // 原账号 111 退回主页时不误触发兑换
        assertNull(store.peekReadyFor(111L))
        // 新账号 222 登录成功时触发，并保留 signup 入口标记
        val ready = store.peekReadyFor(222L)
        assertNotNull(ready)
        assertEquals(PendingLoginInviteStore.ENTRY_SIGNUP, ready?.entryType)

        // 超过 24 小时自动过期并清理
        now += 24L * 60L * 60L * 1000L + 1L
        assertNull(store.peekValid())
        assertNull(store.peekReadyFor(222L))
    }

    @Test
    fun `LoginInviteRepository validates, redeems, updates plan, and parses mine state`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .client(OkHttpClient.Builder().build())
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(PixshaftApi::class.java)

            var updatedUid = 0L
            var updatedPlan: Nana7miPlan? = null
            val repo = LoginInviteRepository(
                api = { api },
                sessionProviderFor = { DummySessionProvider },
                updatePlan = { uid, plan ->
                    updatedUid = uid
                    updatedPlan = plan
                },
                flavorProvider = { "github" },
            )

            // 1. validate 200
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"valid":true,"code":"SHAFT2026","plan":"pro","days":7}"""),
            )
            val valOk = repo.validate("shaft2026")
            assertTrue(valOk is LoginInviteResult.Success)
            assertEquals("SHAFT2026", (valOk as LoginInviteResult.Success).value.code)
            assertEquals(7, valOk.value.days)

            // 2. redeem 200 updates RemoteAppConfig plan
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{
                          "redeemed":true,
                          "code":"SHAFT2026",
                          "entryType":"signup",
                          "grantedPlan":"pro",
                          "days":7,
                          "grantedUntil":1797225417000,
                          "plan":{"key":"pro","owned":"pro","ownedExpiresAt":1797225417000}
                        }""",
                    ),
            )
            val redeemOk = repo.redeem(uid = 8102L, code = "SHAFT2026", entryType = "signup")
            assertTrue(redeemOk is LoginInviteResult.Success)
            assertEquals(8102L, updatedUid)
            assertEquals("pro", updatedPlan?.owned)
            val redeemReq = server.takeRequest()
            // first request was validate, second is redeem
            assertEquals("/v1/invite-codes/validate", redeemReq.path)
            val actualRedeemReq = server.takeRequest()
            assertEquals("/v1/invite-codes/redeem", actualRedeemReq.path)
            assertEquals("github", actualRedeemReq.getHeader("X-Shaft-Flavor"))
            assertTrue(actualRedeemReq.body.readUtf8().contains(""""entryType":"signup""""))

            // 3. mutual_invite 409 → terminal failure with dedicated message
            server.enqueue(
                MockResponse()
                    .setResponseCode(409)
                    .setBody("""{"error":"mutual_invite"}"""),
            )
            val mutual = repo.redeem(uid = 8101L, code = "BOBCODE1", entryType = "login")
            assertTrue(mutual is LoginInviteResult.Failure)
            val mutualErr = (mutual as LoginInviteResult.Failure).error
            assertEquals("mutual_invite", mutualErr.code)
            assertEquals(R.string.login_invite_error_mutual, mutualErr.messageRes)
            assertTrue(mutualErr.terminal)
            server.takeRequest()

            // 3b. 403 uid_forbidden → transient auth race, must NOT be terminal
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setBody("""{"error":"uid_forbidden"}"""),
            )
            val uidMismatch = repo.redeem(uid = 8101L, code = "BOBCODE1", entryType = "login")
            assertTrue(uidMismatch is LoginInviteResult.Failure)
            val uidErr = (uidMismatch as LoginInviteResult.Failure).error
            assertEquals("uid_forbidden", uidErr.code)
            assertFalse(uidErr.terminal)
            server.takeRequest()

            // 3c. HTTP 408 Request Timeout → OkHttp auto-retries once; if both 408, must stay transient
            server.enqueue(MockResponse().setResponseCode(408).setBody(""))
            server.enqueue(MockResponse().setResponseCode(408).setBody(""))
            val timeoutRes = repo.redeem(uid = 8101L, code = "BOBCODE1", entryType = "login")
            assertTrue(timeoutRes is LoginInviteResult.Failure)
            assertFalse((timeoutRes as LoginInviteResult.Failure).error.terminal)
            server.takeRequest()
            server.takeRequest()

            // 4. fetchMine 200
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{
                          "uid":8101,
                          "code":"MYCODE88",
                          "disabled":false,
                          "plan":"pro",
                          "days":7,
                          "stats":{"total":2,"login":1,"signup":1},
                          "bound":{"code":"OPEN2026","entryType":"login","plan":"pro","days":7,"grantedUntil":1797000000000,"redeemedAt":1796000000000},
                          "records":[
                            {"uid":8102,"name":"Bob","entryType":"signup","plan":"pro","days":7,"redeemedAt":1796500000000}
                          ],
                          "totalRecords":2,
                          "hasMore":true
                        }""",
                    ),
            )
            val mine = repo.fetchMine(uid = 8101L)
            assertTrue(mine is LoginInviteResult.Success)
            val data = (mine as LoginInviteResult.Success).value
            assertEquals("MYCODE88", data.code)
            assertEquals(2, data.stats.total)
            assertEquals(1, data.stats.login)
            assertEquals(1, data.stats.signup)
            assertEquals("OPEN2026", data.bound?.code)
            assertEquals(1, data.records.size)
            assertEquals("Bob", data.records[0].name)
            assertTrue(data.hasMore)
        }
    }

    @Test
    fun `LoginInviteRedemptionManager retries transient error after backoff and clears on terminal or success`() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                val api = Retrofit.Builder()
                    .baseUrl(server.url("/"))
                    .client(OkHttpClient.Builder().build())
                    .addConverterFactory(GsonConverterFactory.create())
                    .build()
                    .create(PixshaftApi::class.java)

                var wall = 10_000L
                var elapsed = 1_000L
                var activeUid = 9001L
                val store = PendingLoginInviteStore(InMemoryKv()) { wall }
                val repo = LoginInviteRepository(
                    api = { api },
                    sessionProviderFor = { DummySessionProvider },
                    updatePlan = { _, _ -> },
                    flavorProvider = { "github" },
                )
                val toasts = mutableListOf<String>()
                val manager = LoginInviteRedemptionManager(
                    store = store,
                    repository = repo,
                    isLite = { false },
                    currentUid = { activeUid },
                    elapsedClock = { elapsed },
                    ioDispatcher = Dispatchers.Unconfined,
                    mainDispatcher = Dispatchers.Unconfined,
                    showToast = { toasts += it },
                )

                store.save("PROMO777", "pro", 7, previousUid = 0L)
                store.markLoginInitiated(PendingLoginInviteStore.ENTRY_SIGNUP)

                // First attempt: 503 transient → keep store, no toast, backoff active for (9001, PROMO777)
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"invite_code_unavailable"}"""))
                manager.redeemInternal(9001L) { resId, args -> "$resId:${args.joinToString(",")}" }
                assertNotNull(store.peekReadyFor(9001L))
                assertTrue(toasts.isEmpty())

                // Immediate retry for same (9001, PROMO777) within 30s backoff is skipped
                manager.redeemInternal(9001L) { resId, args -> "$resId:${args.joinToString(",")}" }
                assertEquals(1, server.requestCount)

                // Different account/code within 30s is NOT blocked by 9001's backoff
                activeUid = 9002L
                store.save("PROMO888", "pro", 7, previousUid = 0L)
                store.markLoginInitiated(PendingLoginInviteStore.ENTRY_LOGIN)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"redeemed":true,"code":"PROMO888","grantedPlan":"pro","days":7,"grantedUntil":1797230725578}"""),
                )
                manager.redeemInternal(9002L) { resId, args -> "$resId:${args.joinToString(",")}" }
                assertEquals(2, server.requestCount)
                assertNull(store.peekValid())
                assertTrue(toasts.isEmpty())
                val firstCelebration = manager.celebrations.value
                assertNotNull(firstCelebration)
                assertEquals(9002L, firstCelebration?.uid)
                assertEquals("PROMO888", firstCelebration?.code)
                assertEquals(7, firstCelebration?.days)
                assertEquals("pro", firstCelebration?.plan)
                assertEquals(1797230725578L, firstCelebration?.grantedUntil)
                assertTrue(manager.consumeCelebration(9002L, "PROMO888"))
                assertNull(manager.celebrations.value)
                assertFalse(manager.consumeCelebration(9002L, "PROMO888"))

                // Restore 9001 and verify retry works after backoff
                activeUid = 9001L
                store.save("PROMO777", "pro", 7, previousUid = 0L)
                store.markLoginInitiated(PendingLoginInviteStore.ENTRY_SIGNUP)
                elapsed += 31_000L
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"redeemed":true,"code":"PROMO777","grantedPlan":"pro","days":7}"""),
                )
                manager.redeemInternal(9001L) { resId, args -> "$resId:${args.joinToString(",")}" }
                assertNull(store.peekValid())
                assertTrue(toasts.isEmpty())
                assertEquals("PROMO777", manager.celebrations.value?.code)
                manager.clearCelebration()
                assertNull(manager.celebrations.value)

                // Terminal error still shows toast and does NOT emit success dialog
                store.save("PROMO999", "pro", 7, previousUid = 0L)
                store.markLoginInitiated(PendingLoginInviteStore.ENTRY_LOGIN)
                server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"already_redeemed"}"""))
                manager.redeemInternal(9001L) { resId, args -> "$resId:${args.joinToString(",")}" }
                assertNull(store.peekValid())
                assertNull(manager.celebrations.value)
                assertEquals(1, toasts.size)
                assertEquals("${R.string.login_invite_error_already_redeemed}:", toasts[0])
            }
        }

    @Test
    fun `LoginInviteRedemptionManager clears store immediately on Lite flavor`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .client(OkHttpClient.Builder().build())
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(PixshaftApi::class.java)

            val store = PendingLoginInviteStore(InMemoryKv()) { 10_000L }
            store.save("PROMO777", "pro", 7, previousUid = 0L)
            store.markLoginInitiated(PendingLoginInviteStore.ENTRY_LOGIN)

            val manager = LoginInviteRedemptionManager(
                store = store,
                repository = LoginInviteRepository(
                    api = { api },
                    sessionProviderFor = { DummySessionProvider },
                    updatePlan = { _, _ -> },
                    flavorProvider = { "google" },
                ),
                isLite = { true },
                currentUid = { 9001L },
                elapsedClock = { 1_000L },
                ioDispatcher = Dispatchers.Unconfined,
                mainDispatcher = Dispatchers.Unconfined,
                showToast = {},
            )

            manager.redeemInternal(9001L) { resId, _ -> resId.toString() }
            assertNull(store.peekValid())
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `LoginInviteRedemptionManager clears abandoned armed invite when returning on previousUid`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .client(OkHttpClient.Builder().build())
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(PixshaftApi::class.java)

            val store = PendingLoginInviteStore(InMemoryKv()) { 10_000L }
            store.save("PROMO777", "pro", 7, previousUid = 100L)
            store.markLoginInitiated(PendingLoginInviteStore.ENTRY_LOGIN)

            val manager = LoginInviteRedemptionManager(
                store = store,
                repository = LoginInviteRepository(
                    api = { api },
                    sessionProviderFor = { DummySessionProvider },
                    updatePlan = { _, _ -> },
                    flavorProvider = { "github" },
                ),
                isLite = { false },
                currentUid = { 100L },
                elapsedClock = { 1_000L },
                ioDispatcher = Dispatchers.Unconfined,
                mainDispatcher = Dispatchers.Unconfined,
                showToast = {},
            )

            manager.redeemInternal(100L) { resId, _ -> resId.toString() }
            assertNull(store.peekValid())
            assertEquals(0, server.requestCount)
        }
    }
}
