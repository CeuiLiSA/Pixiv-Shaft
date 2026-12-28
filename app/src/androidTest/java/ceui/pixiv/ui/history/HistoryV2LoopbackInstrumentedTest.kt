package ceui.pixiv.ui.history

import android.util.Log
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Settings
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.auth.AccountSessionProvider
import ceui.pixiv.auth.HistoryV2Credentials
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryOperation
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistoryTarget
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.safe.auth.AuthSession
import ceui.pixiv.safe.auth.BearerInterceptor
import ceui.pixiv.safe.auth.TokenAuthenticator
import ceui.pixiv.safe.auth.TokenStore
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.historyAccountUids
import ceui.pixiv.shaftapi.PixshaftApi
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.Lazy
import java.net.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response as HttpResponse
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST

/** Exercises the real app coordinator and Retrofit protocol against an isolated loopback server. */
@RunWith(AndroidJUnit4::class)
class HistoryV2LoopbackInstrumentedTest {
    @Test
    fun sameAccountReloginDoesNotDropLogoutEmission(): Unit = runBlocking {
        withTimeout(5_000) {
            val uid = 48_730_006L
            val signedIn = Shaft.sGson.fromJson("""{"user":{"id":$uid}}""", AccountResponse::class.java)
            val session = MutableLiveData(signedIn)
            val initialRead = CompletableDeferred<Unit>()
            val resumeCollector = CompletableDeferred<Unit>()
            val events = async {
                session.historyAccountUids().onEach {
                    initialRead.complete(Unit)
                    resumeCollector.await()
                }.take(3).toList()
            }
            initialRead.await()
            withContext(Dispatchers.Main) {
                session.value = AccountResponse()
                session.value = signedIn
            }
            resumeCollector.complete(Unit)
            assertEquals(listOf(uid, 0L, uid), events.await())
        }
    }

    @Test
    fun upgradeAndAccountSwitchKeepHistorySessionsSeparate(): Unit = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).build()
        val accountA = 48_730_006L
        val accountB = 48_730_007L
        val account = MutableStateFlow(accountB)
        val store = TokenStore("pixshaft-history-switch-test")
        val logouts = LinkedBlockingQueue<String>()
        val refreshStarted = CountDownLatch(1)
        val finishRefresh = CountDownLatch(1)
        val now = System.currentTimeMillis()
        val rotated = HistoryV2Token(
            scope = "history:sync", uid = accountA, generation = 2, tokenType = "Bearer",
            sessionId = "session-a", accessToken = "ps_history_at_a_rotated", refreshToken = "ps_history_rt_a_rotated",
            accessExpiresAt = now + 60_000, refreshExpiresAt = now + 120_000,
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1)
            if (request.url.encodedPath.endsWith("/refresh")) {
                refreshStarted.countDown()
                check(finishRefresh.await(10, TimeUnit.SECONDS))
                response.code(200).message("OK")
                    .body(Shaft.sGson.toJson(rotated).toResponseBody("application/json".toMediaType())).build()
            } else {
                logouts.add(request.url.encodedPath)
                response.code(204).message("No content").body("".toResponseBody()).build()
            }
        }.build()
        val api = Retrofit.Builder().baseUrl("http://127.0.0.1/").client(client)
            .addConverterFactory(GsonConverterFactory.create(Shaft.sGson)).build().create(HistoryV2Api::class.java)
        val origin = HistoryV2Origin({ api }, { true })
        val history = BrowseHistory(
            Lazy { database },
            SettingsProvider { Settings() },
            Lazy { error("No sync expected") },
            { account.value },
            account
        )
        val legacy = AuthSession(
            accountA, "session-a", "device", "ps_history_at_a", now + 60_000,
            "ps_history_rt_a", now + 120_000, 1, historyContinuityReceipt = "receipt-a",
        )
        try {
            store.forAccount(accountA).clear()
            store.forAccount(accountB).clear()
            store.save(legacy)
            val attempt = store.refreshAttempt(legacy.sessionId, legacy.generation)
            val credentials = HistoryV2Credentials(history, origin) { store }
            val viewerB = history.viewer.value
            assertTrue(
                credentials.accept(
                    viewerB,
                    HistoryV2Token(
                        scope = "history:sync", uid = accountB, generation = 1, tokenType = "Bearer",
                        sessionId = "session-b", accessToken = "ps_history_at_b", refreshToken = "ps_history_rt_b",
                        accessExpiresAt = now + 60_000, refreshExpiresAt = now + 120_000,
                    ),
                    "device"
                )
            )
            assertNull(store.load())

            account.value = accountA
            waitFor("switched to A") { history.viewer.value.uid == accountA }
            val viewerA = history.viewer.value
            val reloaded = HistoryV2Credentials(history, origin) { store }
            assertEquals("receipt-a", reloaded.continuity(viewerA)?.receipt)
            assertEquals(attempt, store.forAccount(accountA).refreshAttempt(legacy.sessionId, legacy.generation))
            assertNull(credentials.forAccount(viewerB).accessTokenOrBootstrap())
            assertTrue(logouts.isEmpty())

            val oldProvider = reloaded.forAccount(viewerA)
            val refresh = async(Dispatchers.IO) { oldProvider.refreshAfter401(legacy.accessToken) }
            try {
                assertTrue(withContext(Dispatchers.IO) { refreshStarted.await(5, TimeUnit.SECONDS) })
                account.value = accountB
                waitFor("switched to B during A refresh") { history.viewer.value.uid == accountB }
            } finally {
                finishRefresh.countDown()
            }
            assertNull(refresh.await())
            assertEquals("ps_history_at_b", reloaded.forAccount(history.viewer.value).accessTokenOrBootstrap())
            account.value = accountA
            waitFor("switched to A after refresh") { history.viewer.value.uid == accountA }
            val returned = reloaded.forAccount(history.viewer.value)
            assertEquals(rotated.accessToken, returned.accessTokenOrBootstrap())

            reloaded.logout(accountA)
            assertNull(returned.accessTokenOrBootstrap())
            assertEquals("/v2/history/auth/logout", logouts.poll(5, TimeUnit.SECONDS))
            account.value = accountB
            waitFor("switched back to B") { history.viewer.value.uid == accountB }
            assertEquals("ps_history_at_b", reloaded.forAccount(history.viewer.value).accessTokenOrBootstrap())
            assertNull(store.forAccount(accountA).load())
        } finally {
            store.clear()
            store.forAccount(accountA).clear()
            store.forAccount(accountB).clear()
            database.close()
        }
    }

    @Test
    fun rejectedPayloadsAreIsolatedAndAnIncompleteReceiptRetriesTheSameMutation(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val db = Lazy { database }
        val tokens = TokenStore("pixshaft-history-queue-receipt-test").apply { clear() }
        val account = MutableStateFlow(48_730_005L)
        val preferences = Settings().apply {
            isSaveViewHistory = true
            isCloudHistorySync = true
            isCloudHistoryConsentShown = true
        }
        val settings = SettingsProvider { preferences }
        val mutations = LinkedBlockingQueue<HistoryV2Mutation>()
        val attempts = AtomicInteger()
        val jsonType = "application/json".toMediaType()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val response = HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1)
                if (request.url.encodedPath == "/v2/history/mutations") {
                    val buffer = Buffer()
                    requireNotNull(request.body).writeTo(buffer)
                    val mutation = Shaft.sGson.fromJson(buffer.readUtf8(), HistoryV2Mutation::class.java)
                    val rejection = when (mutation.operationId) {
                        "bad-encoding" -> 400 to """{"error":"invalid_payload_encoding"}"""
                        "bad-key" -> 400 to """{"error":"invalid_payload_key"}"""
                        "oversize" -> 413 to """{"error":"payload_too_large","limit":1048576}"""
                        else -> null
                    }
                    mutations.add(mutation)
                    if (rejection != null) {
                        val (status, body) = rejection
                        response.code(status).message("Rejected").body(body.toResponseBody(jsonType)).build()
                    } else {
                        val receipt = JsonObject().apply {
                            addProperty("operationId", mutation.operationId)
                            addProperty("generation", "history-generation")
                            addProperty("status", "accepted")
                            addProperty("observedThrough", "2")
                            if (attempts.incrementAndGet() > 1) addProperty("through", "base2")
                        }
                        response.code(200).message("OK").body(receipt.toString().toResponseBody(jsonType)).build()
                    }
                } else {
                    response.code(204).message("No content").body("".toResponseBody()).build()
                }
            }.build()
        val api = Retrofit.Builder().baseUrl("http://127.0.0.1/").client(client)
            .addConverterFactory(GsonConverterFactory.create(Shaft.sGson)).build().create(HistoryV2Api::class.java)
        val origin = HistoryV2Origin({ api }, { true })
        lateinit var sync: HistorySync
        val history = BrowseHistory(db, settings, Lazy { sync }, { account.value }, account)
        val credentials = HistoryV2Credentials(history, origin) { tokens }
        val viewer = history.viewer.value
        val now = System.currentTimeMillis()
        try {
            val token = HistoryV2Token(
                scope = "history:sync",
                uid = viewer.uid,
                generation = 1,
                tokenType = "Bearer",
                sessionId = "session",
                accessToken = "ps_history_at_test",
                refreshToken = "ps_history_rt_test",
                accessExpiresAt = now + 60_000,
                refreshExpiresAt = now + 120_000,
            )
            assertTrue(credentials.accept(viewer, token, "device"))
            val cloud = database.cloudHistoryDao()
            assertTrue(cloud.applyChanges(viewer.uid, "history-generation", null, "change1", 1, "base1", true, emptyList()))
            val local = database.localHistoryDao()
            val rejectedIds = listOf("bad-encoding", "bad-key", "oversize")
            rejectedIds.forEachIndexed { index, id ->
                val targetId = index + 1L
                val row = HistoryRecord(viewer.uid, "illust", targetId, now, "title", """{"title":"title"}""")
                local.record(
                    row,
                    HistoryOperation(id, viewer.uid, viewer.generation, now, "upsert", "illust", targetId, now, row.payload),
                )
            }
            local.enqueue(HistoryOperation("pref-op", viewer.uid, viewer.generation, now, "sync_pref", enabled = true))
            sync = HistorySync(db, history, settings, HistoryV2Transport(credentials, origin), Lazy { error("No enrollment expected") })

            assertEquals(rejectedIds, List(3) { mutations.poll(5, TimeUnit.SECONDS)?.operationId })
            val first = requireNotNull(mutations.poll(5, TimeUnit.SECONDS))
            assertEquals("pref-op", first.operationId)
            assertEquals("base1", first.base)
            assertEquals("base1", cloud.syncState(viewer.uid)?.mutationBase)
            assertEquals(3, local.countByUid(viewer.uid))
            database.openHelper.readableDatabase.query(
                "SELECT viewer_uid, operation_id, stage, error FROM browse_history_dead_letter ORDER BY target_id",
            ).use { cursor ->
                for ((operationId, error) in listOf(
                    "bad-encoding" to "invalid_payload_encoding",
                    "bad-key" to "invalid_payload_key",
                )) {
                    assertTrue(cursor.moveToNext())
                    assertEquals(viewer.uid, cursor.getLong(0))
                    assertEquals(operationId, cursor.getString(1))
                    assertEquals("upload", cursor.getString(2))
                    assertEquals(error, cursor.getString(3))
                }
                assertFalse(cursor.moveToNext())
            }
            assertNull("An incomplete receipt must not trigger immediate replay", mutations.poll(2, TimeUnit.SECONDS))
            sync.wakeQueue(viewer)
            assertEquals(first, mutations.poll(5, TimeUnit.SECONDS))
            waitFor("Accepted replay advanced the cursor and removed the queued mutation") {
                cloud.syncState(viewer.uid)?.mutationBase == "base2" && cloud.prepareNextOperation(viewer.uid, 0) == null
            }
        } finally {
            account.value = 0L
            tokens.forAccount(viewer.uid).clear()
            database.close()
        }
    }

    @Test
    fun workMetaChecksAndRetriesIndependentlyOfTheBrowseMutation(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val db = Lazy { database }
        val tokens = TokenStore("pixshaft-history-work-meta-test").apply { clear() }
        val account = MutableStateFlow(48_730_006L)
        val preferences = Settings().apply {
            isSaveViewHistory = true
            isCloudHistorySync = true
            isCloudHistoryConsentShown = true
        }
        val settings = SettingsProvider { preferences }
        val calls = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
        val submits = AtomicInteger()
        val firstSubmit = CountDownLatch(1)
        val finalMutation = CountDownLatch(1)
        val jsonType = "application/json".toMediaType()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath.substringAfter("/v2/history/")
            val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            val json = JsonParser.parseString(body).asJsonObject
            val targetId = json["targetId"].asInt
            calls.add(path to json)
            val (code, reply) = when (path) {
                "mutations" -> 200 to JsonObject().apply {
                    addProperty("operationId", json["operationId"].asString)
                    addProperty("generation", "history-generation")
                    addProperty("status", "accepted")
                    addProperty("observedThrough", (targetId + 1).toString())
                    addProperty("through", "base" + (targetId + 1))
                    if (targetId == 4) finalMutation.countDown()
                }.toString()
                "work-meta/check" -> when (targetId) {
                    1 -> 200 to """{"ok":true,"needMeta":false,"reason":"verified"}"""
                    4 -> 404 to """{"error":"not_found"}"""
                    else -> 200 to """{"ok":true,"needMeta":true,"reason":"check_unavailable"}"""
                }
                "work-meta/submit" -> when {
                    targetId == 3 -> 400 to """{"error":"invalid_payload_key"}"""
                    submits.incrementAndGet() == 1 -> {
                        firstSubmit.countDown()
                        check(finalMutation.await(5, TimeUnit.SECONDS))
                        503 to """{"error":"work_pack_unavailable"}"""
                    }
                    else -> 200 to """{"ok":true,"queued":0,"skipped":1}"""
                }
                else -> error("Unexpected history call: $path")
            }
            HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("Fixture")
                .apply { if (code == 503) header("Retry-After", "1") }
                .body(reply.toResponseBody(jsonType)).build()
        }.build()
        val api = Retrofit.Builder().baseUrl("http://127.0.0.1/").client(client)
            .addConverterFactory(GsonConverterFactory.create(Shaft.sGson)).build().create(HistoryV2Api::class.java)
        val origin = HistoryV2Origin({ api }, { true })
        lateinit var sync: HistorySync
        val history = BrowseHistory(db, settings, Lazy { sync }, { account.value }, account)
        val credentials = HistoryV2Credentials(history, origin) { tokens }
        val viewer = history.viewer.value
        val now = System.currentTimeMillis()
        try {
            val token = HistoryV2Token(
                scope = "history:sync",
                uid = viewer.uid,
                generation = 1,
                tokenType = "Bearer",
                sessionId = "session-work-meta",
                accessToken = "ps_history_at_test",
                refreshToken = "ps_history_rt_test",
                accessExpiresAt = now + 60_000,
                refreshExpiresAt = now + 120_000,
            )
            assertTrue(credentials.accept(viewer, token, "device"))
            val cloud = database.cloudHistoryDao()
            assertTrue(cloud.applyChanges(viewer.uid, "history-generation", null, "change1", 1, "base1", true, emptyList()))
            fun recordVisit(targetId: Long) {
                val payload = """{"id":$targetId,"title":"title","user":{"id":7,"is_followed":true},"is_bookmarked":false}"""
                val row = HistoryRecord(viewer.uid, "illust", targetId, now, "title", payload)
                database.localHistoryDao().record(
                    row,
                    HistoryOperation("visit-$targetId", viewer.uid, viewer.generation, now, "upsert", "illust", targetId, now, payload),
                )
            }
            recordVisit(1)
            recordVisit(2)
            sync = HistorySync(db, history, settings, HistoryV2Transport(credentials, origin), Lazy { error("No enrollment expected") })
            assertTrue(firstSubmit.await(5, TimeUnit.SECONDS))
            recordVisit(3)
            recordVisit(4)
            sync.wakeQueue(viewer)

            waitFor("Work metadata retries and the old-server fallback complete") {
                calls.any { (path, json) -> path == "work-meta/check" && json["targetId"].asInt == 4 } &&
                    cloud.nextWorkMeta(viewer.uid) == null
            }
            val mutations = calls.filter { it.first == "mutations" }.map { it.second }
            assertEquals(listOf(1, 2, 3, 4), mutations.map { it["targetId"].asInt })
            assertEquals("viewer_state", mutations.first()["payloadMode"]?.asString)
            assertFalse(mutations.first()["payload"].asJsonObject.has("title"))
            assertTrue(mutations.all { !it["payload"].asJsonObject["is_bookmarked"].asBoolean })
            assertEquals("base5", cloud.syncState(viewer.uid)?.mutationBase)
            val checked = calls.filter { it.first == "work-meta/check" }.map { it.second }
            assertEquals(listOf(1, 2, 3, 4), checked.map { it["targetId"].asInt })
            assertEquals("217645ae", checked.first()["hint"].asJsonObject["digest"].asString)
            val submitted = calls.filter { it.first == "work-meta/submit" }.map { it.second }
            assertEquals(listOf(2, 2, 3), submitted.map { it["targetId"].asInt })
            assertEquals(submitted[0], submitted[1])
            assertTrue(
                submitted.all {
                    val payload = it["payload"].asJsonObject
                    !it.has("operationId") && !payload.has("is_bookmarked") && !payload["user"].asJsonObject.has("is_followed")
                },
            )
            database.openHelper.readableDatabase.query(
                "SELECT operation_id, stage, error FROM browse_history_dead_letter",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("visit-3", cursor.getString(0))
                assertEquals("work_meta_submit", cursor.getString(1))
                assertEquals("invalid_payload_key", cursor.getString(2))
                assertFalse(cursor.moveToNext())
            }
        } finally {
            account.value = 0
            tokens.forAccount(viewer.uid).clear()
            database.close()
        }
    }

    @Test
    fun viewerStateMutationReplaysIdenticallyAndWorkMetaAuthLossReportsPermissionRequired(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val db = Lazy { database }
        val tokens = TokenStore("pixshaft-history-viewer-state-replay-test").apply { clear() }
        val account = MutableStateFlow(48_730_008L)
        val preferences = Settings().apply {
            isSaveViewHistory = true
            isCloudHistorySync = true
            isCloudHistoryConsentShown = true
        }
        val settings = SettingsProvider { preferences }
        val mutations = LinkedBlockingQueue<HistoryV2Mutation>()
        val checks = AtomicInteger()
        val mutationAttempts = AtomicInteger()
        val jsonType = "application/json".toMediaType()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath.substringAfter("/v2/history/")
            val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            val response = HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1)
            when (path) {
                "work-meta/check" -> {
                    val json = JsonParser.parseString(body).asJsonObject
                    checks.incrementAndGet()
                    val needMeta = json["targetId"].asInt == 2
                    response.code(200).message("OK")
                        .body("""{"ok":true,"needMeta":$needMeta}""".toResponseBody(jsonType)).build()
                }
                "mutations" -> {
                    val mutation = Shaft.sGson.fromJson(body, HistoryV2Mutation::class.java)
                    mutations.add(mutation)
                    val attempt = mutationAttempts.incrementAndGet()
                    val receipt = JsonObject().apply {
                        addProperty("operationId", mutation.operationId)
                        addProperty("generation", "history-generation")
                        addProperty("status", "accepted")
                        addProperty("observedThrough", if (mutation.targetId == "1") "2" else "3")
                        if (attempt != 1) addProperty("through", if (mutation.targetId == "1") "base2" else "base3")
                    }
                    response.code(200).message("OK").body(receipt.toString().toResponseBody(jsonType)).build()
                }
                "work-meta/submit" -> response.code(401).message("Unauthorized")
                    .header("X-Pixshaft-Auth-Error", "session_revoked")
                    .body("""{"error":"session_revoked"}""".toResponseBody(jsonType)).build()
                else -> response.code(204).message("No content").body("".toResponseBody()).build()
            }
        }.build()
        val api = Retrofit.Builder().baseUrl("http://127.0.0.1/").client(client)
            .addConverterFactory(GsonConverterFactory.create(Shaft.sGson)).build().create(HistoryV2Api::class.java)
        val origin = HistoryV2Origin({ api }, { true })
        lateinit var sync: HistorySync
        val history = BrowseHistory(db, settings, Lazy { sync }, { account.value }, account)
        val credentials = HistoryV2Credentials(history, origin) { tokens }
        val viewer = history.viewer.value
        val now = System.currentTimeMillis()
        try {
            val token = HistoryV2Token(
                scope = "history:sync",
                uid = viewer.uid,
                generation = 1,
                tokenType = "Bearer",
                sessionId = "session-viewer-state",
                accessToken = "ps_history_at_test",
                refreshToken = "ps_history_rt_test",
                accessExpiresAt = now + 60_000,
                refreshExpiresAt = now + 120_000,
            )
            assertTrue(credentials.accept(viewer, token, "device"))
            val cloud = database.cloudHistoryDao()
            assertTrue(cloud.applyChanges(viewer.uid, "history-generation", null, "change1", 1, "base1", true, emptyList()))
            val local = database.localHistoryDao()
            val payload1 = """{"id":1,"title":"title","is_bookmarked":true,"user":null}"""
            local.record(
                HistoryRecord(viewer.uid, "illust", 1, now, "title", payload1),
                HistoryOperation("visit-1", viewer.uid, viewer.generation, now, "upsert", "illust", 1, now, payload1),
            )
            sync = HistorySync(db, history, settings, HistoryV2Transport(credentials, origin), Lazy { error("No enrollment expected") })

            val first = requireNotNull(mutations.poll(5, TimeUnit.SECONDS))
            assertEquals("viewer_state", first.payloadMode)
            assertEquals(true, first.payload?.get("is_bookmarked")?.asBoolean)
            assertFalse(first.payload?.has("title") == true)
            assertNull("Incomplete receipt must wait before replay", mutations.poll(1, TimeUnit.SECONDS))

            sync.wakeQueue(viewer)
            val replayed = requireNotNull(mutations.poll(5, TimeUnit.SECONDS))
            assertEquals(first, replayed)
            assertEquals(1, checks.get())
            waitFor("Replayed viewer_state mutation finished") {
                cloud.syncState(viewer.uid)?.mutationBase == "base2"
            }

            val payload2 = """{"id":2,"title":"title2","is_bookmarked":false}"""
            local.record(
                HistoryRecord(viewer.uid, "illust", 2, now + 1, "title2", payload2),
                HistoryOperation("visit-2", viewer.uid, viewer.generation, now + 1, "upsert", "illust", 2, now + 1, payload2),
            )
            sync.wakeQueue(viewer)
            waitFor("Work-meta 401 session_revoked cleared credentials and recorded permission loss") {
                !credentials.hasCredentials(viewer) &&
                    sync.reconcile(viewer, listOf("illust"), null, emptyList()) == HistorySyncOutcome.PermissionRequired
            }
        } finally {
            account.value = 0
            tokens.forAccount(viewer.uid).clear()
            database.close()
        }
    }

    @Test
    fun newUidAutomaticallyTrustsOnlyTheFirstConsentingDevice(): Unit = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("historyFixturePort")?.toIntOrNull()
        assumeTrue("Supply the isolated loopback fixture port through adb reverse", port != null && port in 1..65_535)
        val fixture = Fixture(requireNotNull(port), owner = 48_730_003L, firstDeviceEnrollment = true)
        val nodes = mutableListOf<Node>()
        try {
            val first = fixture.node("first-enrollment", cloudConsent = false).also(nodes::add)
            val id = 9_872_000_000L + System.currentTimeMillis() % 1_000_000L
            first.history.recordIllust(Illust(id = id, type = "illust", title = "Before consent"))
            waitFor("browsing remained local before consent") { first.rows().any { it.targetId == id } }
            assertFalse(first.devices.hasCredentials(first.viewer))
            assertTrue(fixture.firstEnrollmentStatuses().isEmpty())

            assertEquals(HistoryEnablePermission.Granted, first.sync.checkEnablePermission(first.viewer))
            assertTrue(first.devices.hasCredentials(first.viewer))
            assertFalse(first.history.syncRequested())
            assertEquals(listOf(201), fixture.firstEnrollmentStatuses())
            fixture.withCloudReadFailure(first, 503, null) {
                assertEquals(HistoryEnablePermission.Unavailable, first.sync.checkEnablePermission(first.viewer))
            }

            first.enableCloudSync()
            waitFor("first enrollment initialized the local cloud baseline before browsing") {
                withContext(Dispatchers.IO) {
                    first.database.cloudHistoryDao().syncState(first.viewer.uid)?.changesCursor?.isNotBlank() == true
                }
            }
            first.history.recordIllust(Illust(id = id + 1, type = "illust", title = "After first enrollment"))
            waitFor("a new visit was uploaded after first enrollment") {
                first.transport.details(first.viewer, listOf(HistoryV2Key("illust", (id + 1).toString())))
                    .body()?.items?.singleOrNull()?.status == "found"
            }

            val restarted = fixture.node("first-enrollment", cloudConsent = false).also(nodes::add)
            assertFalse(restarted.devices.hasCredentials(restarted.viewer))
            restarted.enableCloudSync()
            waitFor("the original installation recovered its committed trust with its existing key") {
                restarted.devices.hasCredentials(restarted.viewer)
            }
            assertEquals(listOf(201, 201), fixture.firstEnrollmentStatuses())

            val other = fixture.node("competing-enrollment").also(nodes::add)
            waitFor("the second installation was denied automatic trust") {
                fixture.firstEnrollmentStatuses().contains(403)
            }
            assertFalse(other.devices.hasCredentials(other.viewer))
            waitFor("the denied device may still pair interactively") {
                other.sync.reconcile(other.viewer, listOf("illust"), null, emptyList()) ==
                    HistorySyncOutcome.PermissionRequired
            }

            assertTrue(other.sync.checkEnablePermission(other.viewer) is HistoryEnablePermission.NeedsVerification)
            val pair = restarted.devices.startPair(restarted.viewer)
            other.devices.claimPair(other.viewer, other.devices.preparePair(other.viewer, pair.code))
            assertTrue(other.devices.hasCredentials(other.viewer))
            assertEquals(
                "found",
                other.transport.details(other.viewer, listOf(HistoryV2Key("illust", (id + 1).toString())))
                    .body()?.items?.singleOrNull()?.status
            )
        } finally {
            nodes.forEach { it.close() }
        }
    }

    @Test
    fun verifiedAndroidVisitsSyncAcrossTwoIndependentRoomDatabases(): Unit = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("historyFixturePort")?.toIntOrNull()
        assumeTrue("Supply the isolated loopback fixture port through adb reverse", port != null && port in 1..65_535)
        val fixture = Fixture(requireNotNull(port))
        val nodes = mutableListOf<Node>()
        try {
            val writer = fixture.node("a").also(nodes::add)
            val reader = fixture.node("b").also(nodes::add)
            verify(writer, fixture, rejectMismatchedUid = true)
            assertEquals(
                HistoryDeviceCapabilities(pairing = true, recovery = true, emailRecovery = true),
                reader.devices.capabilities(reader.viewer),
            )
            assertFalse(reader.devices.hasCredentials(reader.viewer))
            waitFor("the second unpaired device also offers manual authorization") {
                reader.sync.reconcile(reader.viewer, listOf("illust"), null, emptyList()) ==
                    HistorySyncOutcome.PermissionRequired
            }
            assertNull(writer.continuityReceipt())
            assertTrue(writer.transport.changes(writer.viewer, null).isSuccessful)
            val pair = writer.devices.startPair(writer.viewer)
            assertEquals(8, pair.code.length)
            assertTrue(!writer.continuityReceipt().isNullOrBlank())
            assertEquals(1, fixture.continuityRegistrations())
            val noLocalKey = writer.accessWithoutKey()
            val denied = runCatching { noLocalKey.startPair(writer.viewer) }.exceptionOrNull()
            assertEquals(403, (denied as? HistoryDeviceException)?.status)
            assertEquals(1, fixture.continuityRegistrations())
            val pairAttempt = reader.devices.preparePair(reader.viewer, pair.code)
            reader.devices.claimPair(reader.viewer, pairAttempt)
            reader.devices.claimPair(reader.viewer, pairAttempt)
            assertTrue(reader.devices.hasCredentials(reader.viewer))
            reader.refreshClaimedSession()
            assertNull(reader.continuityReceipt())
            Log.i(TAG, "Protected pair enrollment and unprompted history sync used separate authorization")
            waitFor("writer initialized its change cursor before browsing") {
                withContext(Dispatchers.IO) {
                    writer.database.cloudHistoryDao().syncState(OWNER)?.changesCursor?.isNotEmpty() == true
                }
            }

            val tabs = listOf(listOf("illust", "manga"), listOf("novel"), listOf("user"))
            assertTrue(reader.rows().isEmpty())
            for (types in tabs) {
                assertTrue(reader.sync.reconcile(reader.viewer, types, null, emptyList(), forceHead = true) != HistorySyncOutcome.Retry)
            }
            assertTrue(reader.sync.hasCompleteCloudCoverage(reader.viewer, tabs.first()))
            reader.setSaveHistory(false)
            assertFalse(reader.sync.hasCompleteCloudCoverage(reader.viewer, tabs.first()))
            assertTrue(reader.sync.reconcile(reader.viewer, tabs.first(), null, emptyList()) != HistorySyncOutcome.Retry)
            assertTrue(reader.sync.hasCompleteCloudCoverage(reader.viewer, tabs.first()))
            reader.setSaveHistory(true)
            val originalWindowReads = fixture.requests.count { it.path == "/v2/history/windows" }
            val originalDetailReads = fixture.requests.count { it.path == "/v2/history/details" }
            val originalChangesReads = fixture.requests.count { it.path == "/v2/history/changes" }
            assertEquals(HistorySyncOutcome.Idle, reader.sync.reconcile(reader.viewer, tabs.first(), null, emptyList(), poll = true))
            assertEquals(originalChangesReads + 1, fixture.requests.count { it.path == "/v2/history/changes" })
            assertEquals(originalWindowReads, fixture.requests.count { it.path == "/v2/history/windows" })
            assertEquals(originalDetailReads, fixture.requests.count { it.path == "/v2/history/details" })

            val id = 9_871_000_000L + System.currentTimeMillis() % 1_000_000L
            writer.history.recordIllust(Illust(id = id, type = "illust", title = "Loopback illustration"))
            writer.history.recordIllust(Illust(id = id, type = "manga", title = "Loopback manga"))
            writer.history.recordNovel(Novel(id = id, title = "Loopback novel"))
            writer.history.recordUser(User(id = id, name = "Loopback user"))
            val keys = TYPES.map { HistoryV2Key(it, id.toString()) }
            waitFor("all four outbound mutations visible on server") {
                val response = writer.transport.details(writer.viewer, keys)
                response.isSuccessful && response.body()?.items?.count { it.status == "found" } == TYPES.size
            }
            assertTrue(fixture.requests.any { it.path == "/v2/history/mutations" && it.status == 200 })
            assertTrue(fixture.requests.any { it.path == "/v2/history/changes" && it.status == 200 })
            Log.i(TAG, "Four content types were committed through the normal Android browse writers")

            val localBeforeSearch = reader.rows()
            val search = reader.sync.searchOnline(reader.viewer, tabs.first(), "  Loopback  ") as HistoryOnlineSearchResult.Page
            assertFalse(search.partial)
            assertEquals(setOf(HistoryTarget("illust", id), HistoryTarget("manga", id)), search.rows.map { it.target }.toSet())
            assertTrue(search.rows.all { it.payload.isEmpty() })
            assertTrue(fixture.requests.any { it.path == "/v2/history/search" && it.method == "POST" && !it.hasUrlQuery })
            assertEquals(localBeforeSearch, reader.rows())
            assertEquals(
                HistoryOnlineSearchResult.RestartRequired,
                reader.sync.searchOnline(reader.viewer, tabs.first(), "Loopback", "expired", search.generation),
            )
            assertEquals(localBeforeSearch, reader.rows())

            for (types in tabs) {
                waitFor("idle tab poll loaded summary and detail for " + types.joinToString()) {
                    reader.sync.reconcile(reader.viewer, types, null, emptyList(), poll = true)
                    reader.rows().filter { it.targetType in types && it.targetId == id }.count {
                        it.payload.isNotBlank()
                    } == types.size
                }
            }
            assertEquals(TYPES.toSet(), reader.rows().filter { it.targetId == id }.map { it.targetType }.toSet())
            assertTrue(fixture.requests.any { it.path == "/v2/history/windows" && it.status == 200 })
            Log.i(TAG, "Idle polling hydrated each affected tab after the remote write")

            val deleted = reader.rows().single { it.target == HistoryTarget("novel", id) }
            reader.history.delete(listOf(deleted))
            assertTrue(reader.rows().none { it.target == deleted.target })
            waitFor("delete receipt visible on server") {
                reader.transport.details(reader.viewer, listOf(HistoryV2Key("novel", id.toString())))
                    .body()?.items?.singleOrNull()?.status == "missing"
            }
            waitFor("deletion event applied on the first Android client") {
                writer.sync.reconcile(writer.viewer, listOf("novel"), null, emptyList(), forceHead = true)
                writer.rows().none { it.target == deleted.target }
            }
            assertEquals(3, writer.rows().count { it.targetId == id })
            Log.i(TAG, "Delete was accepted by the server and reconciled onto the original Room timeline")

            assertTrue(writer.sync.clearCloud(writer.viewer))
            waitFor("explicit cloud clear visible on server") {
                writer.transport.details(writer.viewer, keys)
                    .body()?.items?.all { it.status == "missing" } == true
            }
            assertEquals(3, writer.rows().count { it.targetId == id })
            Log.i(TAG, "Explicit cloud clear preserved the initiating client's local records")
            val retainedKey = HistoryV2Key("illust", (id + 1).toString())
            writer.history.recordIllust(Illust(id = id + 1, type = "illust", title = "Retained through recovery"))
            waitFor("record was synced before recovery") {
                writer.transport.details(writer.viewer, listOf(retainedKey))
                    .body()?.items?.singleOrNull()?.status == "found"
            }

            val recovered = fixture.node("recovered").also(nodes::add)
            assertFalse(recovered.devices.hasCredentials(recovered.viewer))
            val maskedDestination = writer.devices.recoveryEmailDestination(writer.viewer)
            assertTrue(maskedDestination != "history-$OWNER@example.invalid")
            writer.invalidateContinuityForTest()
            val setupWindow = writer.devices.startRecoveryEmail(writer.viewer)
            val models = ViewModelStore()
            try {
                val setup = withContext(Dispatchers.Main) {
                    HistoryDeviceViewModel(writer.history, writer.devices).also {
                        models.put("setup", it)
                        it.open(writer.viewer, openEmail = false)
                    }
                }
                waitFor("trusted device resumed setup without sending another code") {
                    setup.state.value.screen == HistoryDeviceScreen.ConfirmEmail
                }
                assertEquals(setupWindow, setup.state.value.emailWindow)
            } finally {
                withContext(Dispatchers.Main) { models.clear() }
            }
            assertEquals(2, fixture.continuityRegistrations())
            assertTrue(!writer.continuityReceipt().isNullOrBlank() && writer.continuityReceipt() != invalidReceipt)
            val emailCode = fixture.pendingMail()
            val offlineCode = writer.devices.confirmRecoveryEmail(writer.viewer, " $emailCode ").code
            assertEquals(2, fixture.continuityRegistrations())

            reader.accessWithoutKey().registerRetainedDevice(reader.viewer)
            recovered.devices.registerRetainedDevice(recovered.viewer)
            assertNull(reader.continuityReceipt())
            assertEquals(2, fixture.continuityRegistrations())
            reader.devices.registerRetainedDevice(reader.viewer)
            val retained = reader.continuityReceipt()
            assertTrue(!retained.isNullOrBlank())
            reader.devices.registerRetainedDevice(reader.viewer)
            assertTrue(retained == reader.continuityReceipt())
            assertEquals(3, fixture.continuityRegistrations())

            val recoveryAttempt = recovered.devices.prepareSavedRecovery(recovered.viewer, offlineCode)
            recovered.devices.claimRecovery(recovered.viewer, recoveryAttempt)
            recovered.devices.claimRecovery(recovered.viewer, recoveryAttempt)
            assertTrue(recovered.devices.hasCredentials(recovered.viewer))
            assertTrue(recovered.transport.changes(recovered.viewer, null).isSuccessful)
            assertEquals(
                "found",
                recovered.transport.details(recovered.viewer, listOf(retainedKey))
                    .body()?.items?.singleOrNull()?.status
            )
            assertTrue(fixture.recoverySendStatuses().isEmpty())
            assertFalse(fixture.hasPendingMail())

            val emailed = fixture.node("email-recovery").also(nodes::add)
            val other = fixture.node("other-recovery").also(nodes::add)
            val lockedWindow = emailed.devices.startRecovery(emailed.viewer)
            assertFalse(lockedWindow.canClaim)
            assertEquals(setupWindow.expiresAt, lockedWindow.expiresAt)
            assertFalse(fixture.hasPendingMail())
            fixture.expireRecoveryMail()
            verifyEmailRecovery(emailed, other, fixture)
            assertEquals(
                "found",
                emailed.transport.details(emailed.viewer, listOf(retainedKey))
                    .body()?.items?.singleOrNull()?.status
            )
            Log.i(TAG, "Android verified both independent recovery methods and one-device email issuance")

            assertCloudAuthorizationOutcomes(emailed, recovered, fixture)
        } finally {
            nodes.forEach { device -> device.close() }
        }
    }

    private suspend fun assertCloudAuthorizationOutcomes(emailed: Node, recovered: Node, fixture: Fixture) {
        suspend fun assertOutcome(
            node: Node,
            status: Int,
            authError: String?,
            expected: HistorySyncOutcome,
        ) {
            fixture.withCloudReadFailure(node, status, authError) {
                assertEquals(expected, node.sync.reconcile(node.viewer, listOf("illust"), null, emptyList()))
            }
            assertEquals(expected == HistorySyncOutcome.Retry, node.devices.hasCredentials(node.viewer))
        }

        assertOutcome(emailed, 503, null, HistorySyncOutcome.Retry)
        assertOutcome(emailed, 429, null, HistorySyncOutcome.Retry)
        assertOutcome(emailed, 401, "access_token_expired", HistorySyncOutcome.Retry)
        assertOutcome(emailed, 403, null, HistorySyncOutcome.Retry)
        assertOutcome(emailed, 403, "history_verification_required", HistorySyncOutcome.PermissionRequired)
        assertEquals(
            HistorySyncOutcome.PermissionRequired,
            emailed.sync.reconcile(emailed.viewer, listOf("illust"), null, emptyList()),
        )
        assertOutcome(recovered, 401, "session_revoked", HistorySyncOutcome.PermissionRequired)
    }

    private suspend fun verifyEmailRecovery(emailed: Node, other: Node, fixture: Fixture) {
        val models = ViewModelStore()
        try {
            val stale = withContext(Dispatchers.Main) {
                HistoryDeviceViewModel(emailed.history, emailed.devices).also {
                    models.put("stale", it)
                    it.open(emailed.viewer, openEmail = false)
                }
            }
            waitFor("email recovery menu was opened") { stale.state.value.screen == HistoryDeviceScreen.Menu }
            withContext(Dispatchers.Main) { stale.chooseEmailRecovery() }
            waitFor("email recovery was ready to send") {
                stale.state.value.screen == HistoryDeviceScreen.RecoverByEmail && !stale.state.value.busy
            }
            assertNull(stale.state.value.emailWindow)

            fixture.failRecoverySend = true
            try {
                withContext(Dispatchers.Main) { stale.primary() }
                waitFor("failed delivery allowed a retry") { !stale.state.value.busy }
                assertEquals(R.string.history_device_email_recovery_send_failed, stale.state.value.error)
                assertNull(stale.state.value.emailWindow)
            } finally {
                fixture.failRecoverySend = false
            }

            val requestedAt = System.currentTimeMillis()
            val window = emailed.devices.startRecovery(emailed.viewer)
            assertTrue(window.canClaim)
            val expiry = requireNotNull(window.expiresAt)
            assertTrue(expiry - requestedAt in 899_000L..905_000L)
            val code = fixture.pendingMail()
            assertTrue(code.matches(Regex("[0-9]{8}")))

            withContext(Dispatchers.Main) { stale.primary() }
            waitFor("already-sent response switched the stale form to code entry") { stale.state.value.acceptsInput }
            assertNull(stale.state.value.error)
            assertEquals(window, stale.state.value.emailWindow)
            assertTrue(fixture.recoverySendStatuses().contains(409))
            val priorSends = fixture.recoverySendStatuses().size
            val reopened = withContext(Dispatchers.Main) {
                models.clear()
                HistoryDeviceViewModel(emailed.history, emailed.devices).also {
                    models.put("reopened", it)
                    it.open(emailed.viewer, openEmail = true)
                }
            }
            waitFor("reopening entered code input without sending again") { reopened.state.value.acceptsInput }
            assertEquals(HistoryDeviceScreen.RecoverByEmail, reopened.state.value.screen)
            assertEquals(expiry, reopened.state.value.emailWindow?.expiresAt)
            assertEquals(true, reopened.state.value.emailAvailable)
            assertEquals("ready", reopened.state.value.emailWindow?.emailState)
            assertEquals(priorSends, fixture.recoverySendStatuses().size)

            val otherWindow = other.devices.recoveryEmailStatus(other.viewer)
            assertEquals(expiry, otherWindow.expiresAt)
            assertFalse(otherWindow.canClaim)
            val locked = HistoryRecoveryWindow(expiry, canClaim = false)
            assertEquals(locked, other.devices.startRecovery(other.viewer))
            val foreignAttempt = other.devices.prepareEmailRecovery(other.viewer, code)
            val denied = runCatching { other.devices.claimRecovery(other.viewer, foreignAttempt) }.exceptionOrNull()
            assertEquals(403, (denied as? HistoryDeviceException)?.status)
            assertFalse(fixture.hasPendingMail())

            withContext(Dispatchers.Main) {
                reopened.draft(code)
                reopened.primary()
            }
            waitFor("emailed code authorized its issuing device") { reopened.state.value.screen == HistoryDeviceScreen.Complete }
            assertTrue(emailed.devices.hasCredentials(emailed.viewer))
            assertTrue(emailed.transport.changes(emailed.viewer, null).isSuccessful)
            assertEquals(locked, other.devices.startRecovery(other.viewer))
            assertFalse(fixture.hasPendingMail())
        } finally {
            withContext(Dispatchers.Main) { models.clear() }
        }
    }

    private suspend fun verify(node: Node, fixture: Fixture, rejectMismatchedUid: Boolean = false) {
        assertTrue(node.sync.available(node.viewer))
        assertFalse(node.sync.hasCredentials(node.viewer))
        waitFor("the unpaired device offers manual authorization") {
            node.sync.reconcile(node.viewer, listOf("illust"), null, emptyList()) == HistorySyncOutcome.PermissionRequired
        }
        val attempt = node.beginFixtureEnrollment()
        assertFalse(node.claimFixtureEnrollment(attempt))
        if (rejectMismatchedUid) {
            assertEquals(409, fixture.attest(attempt.nonce, OTHER))
            assertFalse(node.claimFixtureEnrollment(attempt))
        }
        assertEquals(204, fixture.attest(attempt.nonce, OWNER))
        assertTrue(node.claimFixtureEnrollment(attempt))
        assertTrue(node.sync.hasCredentials(node.viewer))
    }

    internal suspend fun waitFor(message: String, predicate: suspend () -> Boolean) {
        try {
            withTimeout(18_000) {
                while (!predicate()) delay(100)
            }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(message, error)
        }
    }

    internal class Fixture(
        port: Int,
        private val owner: Long = OWNER,
        private val firstDeviceEnrollment: Boolean = false,
    ) {
        val requests = ConcurrentLinkedQueue<SeenRequest>()
        private val base = "http://127.0.0.1:$port/"
        private val jsonType = "application/json".toMediaType()

        @Volatile private var readFailure: CloudReadFailure? = null

        @Volatile var failRecoverySend = false

        private val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(6, TimeUnit.SECONDS)
            .addInterceptor(BearerInterceptor(FixedToken(null)))
            .authenticator(TokenAuthenticator(FixedToken(null)))
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header("X-History-Fixture-Scenario", if (firstDeviceEnrollment) "first-enrollment" else "recovery")
                    .build()
                val failure = readFailure?.takeIf {
                    request.url.encodedPath == "/v2/history/changes" &&
                        request.header("Authorization") == it.authorization
                }
                val response = if (failRecoverySend && request.url.encodedPath == "/v2/history/auth/recovery/start") {
                    HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(503).message("Delivery failed")
                        .body("""{"error":"history_recovery_send_failed"}""".toResponseBody(jsonType))
                        .build()
                } else if (failure == null) {
                    chain.proceed(request)
                } else {
                    val body = JsonObject().apply { addProperty("error", failure.reason ?: "history_verification_required") }
                    HttpResponse.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(failure.status)
                        .message("Fixture cloud read failure")
                        .body(body.toString().toResponseBody(jsonType))
                        .apply {
                            failure.reason?.let { header("X-Pixshaft-Auth-Error", it) }
                            if (failure.reason == "access_token_expired") header("X-Pixshaft-Auth-Refreshable", "true")
                        }
                        .build()
                }
                requests += SeenRequest(request.url.encodedPath, response.code, request.method, request.url.encodedQuery != null)
                response
            }.build()
        private val retrofit = Retrofit.Builder().baseUrl(base).client(transport)
            .addConverterFactory(GsonConverterFactory.create(Shaft.sGson)).build()
        private val api = retrofit.create(HistoryV2Api::class.java)
        private val config = retrofit.create(PixshaftApi::class.java)
        private val enrollment = retrofit.create(FixtureEnrollmentApi::class.java)

        suspend fun withCloudReadFailure(
            node: Node,
            status: Int,
            reason: String?,
            block: suspend () -> Unit,
        ) {
            val token = withContext(Dispatchers.IO) { requireNotNull(node.tokens.load()).accessToken }
            readFailure = CloudReadFailure("Bearer $token", status, reason)
            try {
                block()
            } finally {
                readFailure = null
            }
        }

        private class CloudReadFailure(val authorization: String, val status: Int, val reason: String?)

        suspend fun node(label: String, cloudConsent: Boolean = true): Node {
            val ordinary = call(
                "ordinary",
                JsonObject().apply {
                    addProperty("uid", owner)
                    addProperty("device", label)
                }
            )
            assertTrue("Fixture ordinary endpoint status " + ordinary.status, ordinary.status in 200..299)
            val body = requireNotNull(ordinary.body)
            val ordinaryToken = body.get("access_token").asString
            val deviceId = body.get("device_id").asString
            val capability: suspend (Long) -> Boolean = { uid ->
                config.appConfig(uid, BuildConfig.FLAVOR).historyV2Enabled == true
            }
            val origin = HistoryV2Origin(
                { api },
                capability,
                ordinaryAccount = { FixedToken(ordinaryToken, deviceId) },
                deviceEnrollment = { uid ->
                    val flags = config.appConfig(uid, BuildConfig.FLAVOR)
                    HistoryDeviceCapabilities(
                        pairing = flags.historyDeviceEnrollmentEnabled == true,
                        recovery = flags.historyRecoveryEnabled == true,
                        emailRecovery = flags.historyRecoveryEmailEnabled == true,
                    )
                },
                firstDeviceEnrollment = { uid ->
                    firstDeviceEnrollment && config.appConfig(uid, BuildConfig.FLAVOR).historyFirstDeviceEnrollmentEnabled == true
                },
            )
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            val db = Lazy { database }
            val settings = Settings().apply {
                isSaveViewHistory = true
                isCloudHistorySync = false
                isCloudHistoryConsentShown = false
            }
            val preferences = SettingsProvider { settings }
            val store = TokenStore("pixshaft-history-loopback-$label").apply { clear() }
            val tokens = store.forAccount(owner).apply { clear() }
            lateinit var sync: HistorySync
            val account = MutableStateFlow(owner)
            val history = BrowseHistory(db, preferences, Lazy { sync }, { account.value }, account)
            val credentials = HistoryV2Credentials(history, origin) { store }
            val retrofitTransport = HistoryV2Transport(credentials, origin)
            lateinit var devices: HistoryDeviceAccess
            sync = HistorySync(db, history, preferences, retrofitTransport, Lazy { devices })
            assertNotNull(history.viewer.value.takeIf { it.uid == owner })
            devices = HistoryDeviceAccess(origin, credentials, HistoryDeviceKey("history-test-$label"), sync)
            return Node(
                database, history, sync, retrofitTransport, devices, tokens, account,
                enrollment, "Bearer $ordinaryToken", credentials, origin, deviceId, settings,
            ).also { if (cloudConsent) it.enableCloudSync(updatePreference = false) }
        }

        suspend fun attest(nonce: String, uid: Long): Int =
            call(
                "attest",
                JsonObject().apply {
                    addProperty("nonce", nonce)
                    addProperty("uid", uid)
                }
            ).status

        fun continuityRegistrations(): Int = requests.count {
            it.path == "/v2/history/auth/device/continuity/register" && it.status in 200..299
        }

        fun firstEnrollmentStatuses(): List<Int> = requests.filter { it.path == "/v2/history/auth/first/claim" }
            .map { it.status }

        fun recoverySendStatuses(): List<Int> = requests.filter {
            it.path == "/v2/history/auth/recovery/start"
        }.map { it.status }

        suspend fun pendingMail(): String {
            val response = recoveryMailRequest("recovery-mail")
            assertEquals(200, response.status)
            return requireNotNull(response.body?.get("code")?.asString)
        }

        suspend fun hasPendingMail(): Boolean = when (val status = recoveryMailRequest("recovery-mail").status) {
            200 -> true
            404 -> false
            else -> throw AssertionError("Unexpected fixture inbox status " + status)
        }

        suspend fun expireRecoveryMail() {
            assertEquals(200, recoveryMailRequest("expire-recovery-mail").status)
        }

        private suspend fun recoveryMailRequest(path: String): FixtureResponse =
            call(path, JsonObject().apply { addProperty("uid", owner) })

        private suspend fun call(path: String, body: JsonObject): FixtureResponse = withContext(Dispatchers.IO) {
            val request = Request.Builder().url(base + "__history_fixture/" + path)
                .post(body.toString().toRequestBody(jsonType)).build()
            transport.newCall(request).execute().use { response ->
                val json = response.body?.string()?.takeIf(String::isNotBlank)
                    ?.let { JsonParser.parseString(it).asJsonObject }
                FixtureResponse(response.code, json)
            }
        }
    }

    internal data class Node(
        val database: AppDatabase,
        val history: BrowseHistory,
        val sync: HistorySync,
        val transport: HistoryV2Transport,
        val devices: HistoryDeviceAccess,
        val tokens: TokenStore,
        private val account: MutableStateFlow<Long>,
        private val enrollment: FixtureEnrollmentApi,
        private val ordinaryAuthorization: String,
        private val credentials: HistoryV2Credentials,
        private val origin: HistoryV2Origin,
        private val deviceId: String,
        private val settings: Settings,
    ) {
        fun enableCloudSync(updatePreference: Boolean = true) {
            settings.isCloudHistorySync = true
            settings.isCloudHistoryConsentShown = true
            if (updatePreference) history.updateSyncPreference(true) else sync.wakeQueue(viewer)
        }

        fun accessWithoutKey() = HistoryDeviceAccess(origin, credentials, HistoryDeviceKey("history-test-absent"), sync)

        suspend fun continuityReceipt(): String? = withContext(Dispatchers.IO) {
            tokens.load()?.historyContinuityReceipt
        }

        suspend fun refreshClaimedSession() = withContext(Dispatchers.IO) {
            val previous = requireNotNull(tokens.load())
            assertEquals(deviceId, previous.deviceId)
            val session = credentials.forAccount(viewer)
            assertTrue(session.refreshAfter401(previous.accessToken) != null)
            val fresh = requireNotNull(tokens.load())
            assertEquals(deviceId, fresh.deviceId)
            assertTrue(fresh.generation > previous.generation)
        }

        suspend fun invalidateContinuityForTest() = withContext(Dispatchers.IO) {
            val scoped = requireNotNull(credentials.continuity(viewer))
            assertTrue(credentials.saveContinuity(viewer, scoped.id, invalidReceipt))
        }

        suspend fun beginFixtureEnrollment(): FixtureChallenge {
            val response = enrollment.start(ordinaryAuthorization)
            response.errorBody()?.close()
            assertEquals(201, response.code())
            return requireNotNull(response.body())
        }

        suspend fun claimFixtureEnrollment(attempt: FixtureChallenge): Boolean {
            val response = enrollment.claim(ordinaryAuthorization, FixtureClaim(attempt.nonce))
            response.errorBody()?.close()
            val token = response.body() ?: return false
            return withContext(Dispatchers.IO) {
                credentials.accept(viewer, token, deviceId)
            }.also { accepted ->
                if (accepted) sync.wakeQueue(viewer)
            }
        }

        fun setSaveHistory(enabled: Boolean) {
            settings.isSaveViewHistory = enabled
        }

        fun close() {
            account.value = 0L
            tokens.clear()
            database.close()
        }
        val viewer: HistoryViewer get() = history.viewer.value
        suspend fun rows(): List<HistoryRecord> = withContext(Dispatchers.IO) {
            history.page(viewer.uid, TYPES, null, null, 100)
        }
    }

    internal interface FixtureEnrollmentApi {
        @Headers("X-Pixshaft-Auth-Version: 2")
        @POST("v2/history/auth/start")
        suspend fun start(@Header("Authorization") bearer: String): Response<FixtureChallenge>

        @Headers("X-Pixshaft-Auth-Version: 2")
        @POST("v2/history/auth/session")
        suspend fun claim(
            @Header("Authorization") bearer: String,
            @Body claim: FixtureClaim,
        ): Response<HistoryV2Token>
    }

    internal data class FixtureChallenge(val nonce: String, val state: String? = null)
    internal data class FixtureClaim(val nonce: String)

    internal data class SeenRequest(val path: String, val status: Int, val method: String, val hasUrlQuery: Boolean)
    private data class FixtureResponse(val status: Int, val body: JsonObject?)

    private class FixedToken(
        private val token: String?,
        override val requestDeviceId: String? = null,
    ) : AccountSessionProvider {
        override fun currentAccessToken(): String? = token
        override fun accessTokenOrBootstrap(): String? = token
        override fun refreshAfter401(staleAccessToken: String): String? = null
        override fun clearCurrentSession() = Unit
    }

    private companion object {
        const val TAG = "HistoryV2Loopback"
        val invalidReceipt = "A".repeat(43)
        const val OWNER = 48_730_001L
        const val OTHER = 48_730_002L
        val TYPES = listOf("illust", "manga", "novel", "user")
    }
}
