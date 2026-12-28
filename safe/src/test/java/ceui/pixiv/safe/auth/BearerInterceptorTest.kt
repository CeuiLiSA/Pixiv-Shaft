package ceui.pixiv.safe.auth

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BearerInterceptorTest {

    @Test
    fun `protected route receives bearer and protocol version`() {
        val paths =
            listOf(
                "/v1/account/translate",
                "/v1/media/upload/init",
                "/v1/media/upload/complete",
                "/v1/media/media-id/download-url",
                "/v1/artlists",
                "/v1/artlists/12/works",
                "/v1/artlists/12/save",
                "/v1/works/12345/community",
                "/v1/invite-codes/redeem",
                "/v1/invite-codes/me",
                "/v2/history/auth/device/challenge",
                "/v2/history/auth/device/continuity/challenge",
                "/v2/history/auth/device/continuity/register",
                "/v2/history/auth/resume/claim",
                "/v2/history/auth/legacy-upgrade/claim",
                "/v2/history/auth/pair/start",
                "/v2/history/auth/pair/claim",
                "/v2/history/auth/recovery/email/destination",
                "/v2/history/auth/recovery/email/status",
                "/v2/history/auth/recovery/status",
                "/v2/history/auth/recovery/email/start",
                "/v2/history/auth/recovery/email/confirm",
                "/v2/history/auth/recovery/start",
                "/v2/history/auth/recovery/claim",
                "/v2/history/changes",
                "/v2/history/windows",
                "/v2/history/search",
                "/v2/history/details",
                "/v2/history/mutations",
                "/v2/history/work-meta/check",
                "/v2/history/work-meta/submit",
                "/v2/sync/meta",
                "/v2/sync/changes",
                "/v2/sync/mutations",
                "/v2/auth/qr/scan",
                "/v2/auth/qr/approve",
                "/v2/auth/qr/reject",
            )
        val server = MockWebServer()
        paths.forEach { _ -> server.enqueue(MockResponse().setResponseCode(200)) }
        server.start()
        try {
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(BearerInterceptor(FakeProvider("access-token")))
                    .build()

            paths.forEach { path ->
                val requestBuilder = Request.Builder().url(server.url(path))
                if (path == "/v2/history/search") {
                    requestBuilder.post("""{"types":["illust"],"q":"summer"}""".toRequestBody("application/json".toMediaType()))
                }
                client.newCall(requestBuilder.build()).execute().close()
                val request = server.takeRequest()
                assertEquals(path, "Bearer access-token", request.getHeader("Authorization"))
                assertEquals(path, "2", request.getHeader("X-Pixshaft-Auth-Version"))
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `public route neither bootstraps nor receives bearer`() {
        val provider = FakeProvider("access-token")
        val server = MockWebServer()
        val paths = listOf(
            "/v1/config",
            "/v1/invite-codes/validate",
            "/v2/history/auth/token",
            "/v2/history/auth/logout",
            "/v2/history/search",
            "/v2/auth/qr/create",
            "/v2/auth/qr/poll",
            "/v2/auth/qr/cancel",
            "/v1/works/harvest/probe",
            "/v1/works/harvest/ingest",
        )
        paths.forEach { server.enqueue(MockResponse().setResponseCode(200)) }
        server.start()
        try {
            val client = OkHttpClient.Builder().addInterceptor(BearerInterceptor(provider)).build()
            paths.forEach { path ->
                client.newCall(Request.Builder().url(server.url(path)).build()).execute().close()
                assertNull(path, server.takeRequest().getHeader("Authorization"))
            }
            assertEquals(0, provider.bootstrapCalls)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `year in review refreshes credentials from the account scoped to the request`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .addHeader("X-Pixshaft-Auth-Error", "access_token_expired")
                    .addHeader("X-Pixshaft-Auth-Refreshable", "true"),
            )
            server.enqueue(MockResponse().setResponseCode(200))
            val defaultSessions = FakeProvider("different-account")
            val accountSessions = object : SessionProvider {
                override fun currentAccessToken() = "account-access"
                override fun accessTokenOrBootstrap() = currentAccessToken()
                override fun refreshAfter401(staleAccessToken: String): String {
                    assertEquals("account-access", staleAccessToken)
                    return "account-renewed"
                }
                override fun clearCurrentSession() {}
            }
            val client = OkHttpClient.Builder()
                .addInterceptor(BearerInterceptor(defaultSessions))
                .authenticator(TokenAuthenticator(defaultSessions))
                .build()
            val request = Request.Builder()
                .url(server.url("/v1/year-in-review"))
                .tag(SessionProvider::class.java, accountSessions)
                .build()

            client.newCall(request).execute().use { assertEquals(200, it.code) }
            assertEquals("Bearer account-access", server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer account-renewed", server.takeRequest().getHeader("Authorization"))
            assertEquals(0, defaultSessions.bootstrapCalls)
        }
    }

    private class FakeProvider(private var token: String?) : SessionProvider {
        var bootstrapCalls: Int = 0

        override fun currentAccessToken(): String? = token

        override fun accessTokenOrBootstrap(): String? {
            bootstrapCalls++
            return token
        }

        override fun refreshAfter401(staleAccessToken: String): String? = null

        override fun clearCurrentSession() {
            token = null
        }
    }
}
