package ceui.pixiv.safe.auth

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoonAuthenticationTest {
    @Test
    fun refreshesTheTaggedAccountsBearerWhenUploading() {
        MockWebServer().use { server ->
            val defaultSessions = sessions("default")
            val accountSessions = sessions("owner")
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(BearerInterceptor(defaultSessions))
                    .authenticator(TokenAuthenticator(defaultSessions))
                    .build()
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .addHeader("X-Pixshaft-Auth-Error", "access_token_expired")
                    .addHeader("X-Pixshaft-Auth-Refreshable", "true"),
            )
            server.enqueue(MockResponse())
            val request =
                Request.Builder()
                    .url(server.url("/moon/v1/settings/12"))
                    .put("{}".toRequestBody())
                    .tag(SessionProvider::class.java, accountSessions)
                    .build()
            client.newCall(request).execute().use { assertEquals(200, it.code) }
            assertEquals("Bearer owner", server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer owner-refreshed", server.takeRequest().getHeader("Authorization"))

            server.enqueue(MockResponse())
            client.newCall(Request.Builder().url(server.url("/moon/health")).build())
                .execute().close()
            assertNull(server.takeRequest().getHeader("Authorization"))
        }
    }

    private fun sessions(accessToken: String): SessionProvider =
        object : SessionProvider {
            override fun currentAccessToken() = accessToken

            override fun accessTokenOrBootstrap() = accessToken

            override fun refreshAfter401(staleAccessToken: String) = "$accessToken-refreshed"

            override fun clearCurrentSession() = Unit
        }
}
