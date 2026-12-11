package ceui.pixiv.sync

import ceui.pixiv.safe.auth.BearerInterceptor
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.safe.auth.TokenAuthenticator
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
class CloudSyncProtocolTest {

    @Test
    fun `fetchMeta handles 200 and gracefully degrades 404 as disabled`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "enabled": true,
                          "generation": "gen_20261211",
                          "tombstoneRetentionDays": 90,
                          "maxBatchSize": 50,
                          "serverTime": 1765425000000,
                          "collections": { "mutes": 12, "synonyms": 5 }
                        }
                        """.trimIndent(),
                    ),
            )
            server.enqueue(MockResponse().setResponseCode(404))

            val sessions = FakeSessionProvider(token = "tok_1")
            val transport = createTransport(server, sessions)

            val meta = transport.fetchMeta(uid = 1001L)
            assertTrue(meta.enabled)
            assertEquals("gen_20261211", meta.generation)
            assertEquals(50, meta.maxBatchSize)
            assertEquals(12L, meta.collections[SyncCollections.MUTES])

            val req1 = server.takeRequest()
            assertEquals("/v2/sync/meta", req1.path)
            assertEquals("Bearer tok_1", req1.getHeader("Authorization"))
            assertEquals("2", req1.getHeader("X-Pixshaft-Auth-Version"))

            val disabledMeta = transport.fetchMeta(uid = 1001L)
            assertFalse(disabledMeta.enabled)
        }
    }

    @Test
    fun `fetchChanges refreshes bearer after 401 and parses records and tombstones`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .addHeader("X-Pixshaft-Auth-Error", "access_token_expired")
                    .addHeader("X-Pixshaft-Auth-Refreshable", "true"),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "generation": "gen_1",
                          "fromSeq": 10,
                          "throughSeq": 12,
                          "hasMore": false,
                          "resetRequired": false,
                          "items": [
                            {
                              "collection": "mutes",
                              "entityKey": "tag:ai",
                              "deleted": false,
                              "rev": 2,
                              "seq": 11,
                              "updatedAt": 1765425001000,
                              "payload": { "kind": "tag", "name": "AI", "effective": true }
                            },
                            {
                              "collection": "watch_later",
                              "entityKey": "illust:999",
                              "deleted": true,
                              "rev": 3,
                              "seq": 12,
                              "updatedAt": 1765425002000,
                              "payload": null
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )

            val sessions = FakeSessionProvider(token = "stale_tok", refreshed = "fresh_tok")
            val transport = createTransport(server, sessions)

            val page = transport.fetchChanges(
                uid = 1001L,
                collections = setOf(SyncCollections.MUTES, SyncCollections.WATCH_LATER),
                afterSeq = 10L,
                limit = 200,
                generation = "gen_1",
            )

            assertEquals("gen_1", page.generation)
            assertEquals(12L, page.throughSeq)
            assertEquals(2, page.items.size)
            assertFalse(page.items[0].deleted)
            assertTrue(page.items[1].deleted)
            assertNull(page.items[1].payloadJson)

            assertEquals("Bearer stale_tok", server.takeRequest().getHeader("Authorization"))
            val replayReq = server.takeRequest()
            assertEquals("Bearer fresh_tok", replayReq.getHeader("Authorization"))
            assertEquals(1, sessions.refreshCalls)
        }
    }

    @Test
    fun `pushMutations parses statuses and propagates 429 retryAfter`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "generation": "gen_1",
                          "throughSeq": 20,
                          "results": [
                            {
                              "opId": "op_1",
                              "collection": "reading_progress",
                              "entityKey": "novel:77",
                              "status": "merged",
                              "rev": 4,
                              "seq": 20,
                              "item": {
                                "collection": "reading_progress",
                                "entityKey": "novel:77",
                                "deleted": false,
                                "rev": 4,
                                "seq": 20,
                                "updatedAt": 2000,
                                "payload": { "kind": "novel", "novelId": 77, "charIndex": 1200, "completed": true }
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(429)
                    .addHeader("Retry-After", "45"),
            )

            val sessions = FakeSessionProvider(token = "tok_push")
            val transport = createTransport(server, sessions)

            val resp = transport.pushMutations(
                uid = 1001L,
                deviceId = "android_dev1",
                clientTimeMs = 1500L,
                mutations = listOf(
                    SyncMutationInput(
                        opId = "op_1",
                        collection = SyncCollections.READING_PROGRESS,
                        entityKey = "novel:77",
                        deleted = false,
                        clientUpdatedAt = 1500L,
                        baseRev = 3L,
                        payloadJson = """{"charIndex":1200,"completed":false,"kind":"novel","novelId":77}""",
                    ),
                ),
            )

            assertEquals(20L, resp.throughSeq)
            assertEquals(1, resp.results.size)
            assertEquals(SyncMutationStatus.MERGED, resp.results.single().status)
            assertEquals("novel:77", resp.results.single().authoritativeItem?.entityKey)

            var caught: SyncHttpException? = null
            try {
                transport.pushMutations(
                    uid = 1001L,
                    deviceId = "android_dev1",
                    clientTimeMs = 2000L,
                    mutations = emptyList(),
                )
            } catch (e: SyncHttpException) {
                caught = e
            }
            assertEquals(429, caught?.statusCode)
            assertEquals(45L, caught?.retryAfterSeconds)
        }
    }

    @Test
    fun `pushMutations omits unknown status receipts instead of treating them as INVALID`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "generation": "gen_1",
                          "throughSeq": 21,
                          "results": [
                            {
                              "opId": "op_unknown",
                              "collection": "mutes",
                              "entityKey": "tag:keep_me",
                              "status": "deferred_retry",
                              "rev": 0,
                              "seq": 0
                            },
                            {
                              "opId": "op_invalid",
                              "collection": "mutes",
                              "entityKey": "tag:bad",
                              "status": "invalid",
                              "rev": 0,
                              "seq": 0
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )

            val sessions = FakeSessionProvider(token = "tok_status")
            val transport = createTransport(server, sessions)
            val resp = transport.pushMutations(
                uid = 1001L,
                deviceId = "android_dev1",
                clientTimeMs = 1500L,
                mutations = emptyList(),
            )

            assertEquals(1, resp.results.size)
            assertEquals("tag:bad", resp.results.single().entityKey)
            assertEquals(SyncMutationStatus.INVALID, resp.results.single().status)
        }
    }

    private fun createTransport(
        server: MockWebServer,
        sessions: SessionProvider,
    ): CloudSyncTransport {
        val client = OkHttpClient.Builder()
            .addInterceptor(BearerInterceptor(sessions))
            .authenticator(TokenAuthenticator(sessions))
            .build()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(client)
            .addConverterFactory(GsonConverterFactory.create(CloudSyncJson.gson))
            .build()
            .create(CloudSyncApi::class.java)
        return CloudSyncTransport(
            apiProvider = { api },
            sessionProviderForUid = { sessions },
        )
    }

    private class FakeSessionProvider(
        private var token: String?,
        private val refreshed: String? = null,
    ) : SessionProvider {
        var refreshCalls = 0

        override fun currentAccessToken(): String? = token

        override fun accessTokenOrBootstrap(): String? = token

        override fun refreshAfter401(staleAccessToken: String): String? {
            refreshCalls++
            token = refreshed
            return refreshed
        }

        override fun clearCurrentSession() {
            token = null
        }
    }
}
