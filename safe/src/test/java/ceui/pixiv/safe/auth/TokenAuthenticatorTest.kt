package ceui.pixiv.safe.auth

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenAuthenticatorTest {

    @Test
    fun `media 401 refreshes the media provider without replaying again`() {
        val provider = FakeProvider(current = "media-old", refreshed = "media-new")
        val response =
            unauthorized(
                request("https://api.pixshaft.com/v1/media/upload/init", "media-old"),
                reason = "access_token_expired",
                refreshable = true,
            )
        val authenticator = TokenAuthenticator(provider)
        val replay = authenticator.authenticate(null, response)!!
        assertEquals("api.pixshaft.com", replay.url.host)
        assertEquals("Bearer media-new", replay.header("Authorization"))
        assertEquals(1, provider.refreshCalls)
        assertNull(
            authenticator.authenticate(
                null,
                unauthorized(
                    replay,
                    "access_token_invalid",
                    true,
                    prior = response,
                ),
            )
        )
        assertEquals(1, provider.refreshCalls)
    }

    @Test
    fun `refreshable account 401 renews and replays with fresh bearer`() {
        val provider = FakeProvider(current = "old", refreshed = "new")
        val response =
            unauthorized(
                request("https://pixshaft.com/v1/account/translate", "old"),
                reason = "access_token_expired",
                refreshable = true,
            )

        val replay = TokenAuthenticator(provider).authenticate(null, response)

        assertEquals("Bearer new", replay?.header("Authorization"))
        assertEquals("2", replay?.header("X-Pixshaft-Auth-Version"))
        assertEquals(1, provider.refreshCalls)
    }

    @Test
    fun `second 401 is terminal and cannot loop`() {
        val provider = FakeProvider(current = "old", refreshed = "new")
        val first =
            unauthorized(
                request("https://pixshaft.com/v1/account/translate", "old"),
                "access_token_expired",
                true,
            )
        val second =
            unauthorized(
                request("https://pixshaft.com/v1/account/translate", "new"),
                "access_token_invalid",
                true,
                prior = first,
            )

        assertNull(TokenAuthenticator(provider).authenticate(null, second))
        assertEquals(0, provider.refreshCalls)
    }

    @Test
    fun `revoked session is cleared without refresh`() {
        val provider = FakeProvider(current = "old", refreshed = "new")
        val response =
            unauthorized(
                request("https://pixshaft.com/v1/account/translate", "old"),
                "session_revoked",
                false,
            )

        assertNull(TokenAuthenticator(provider).authenticate(null, response))
        assertEquals(1, provider.clearCalls)
        assertEquals(0, provider.refreshCalls)
    }

    @Test
    fun `late revocation of the replaced session keeps the new session`() {
        val provider = FakeProvider(current = "new")
        val response = unauthorized(
            request("https://pixshaft.com/v1/account/translate", "old"),
            "session_revoked",
            false,
        )

        assertNull(TokenAuthenticator(provider).authenticate(null, response))
        assertEquals(0, provider.clearCalls)
    }

    @Test
    fun `revocation clears only the matching request scoped session`() {
        val defaultProvider = FakeProvider(current = "default")
        val requestProvider = FakeProvider(current = "account-new")
        val request = request("https://pixshaft.com/v1/year-in-review", "account-old")
            .newBuilder()
            .tag(SessionProvider::class.java, requestProvider)
            .build()
        val authenticator = TokenAuthenticator(defaultProvider)

        assertNull(authenticator.authenticate(null, unauthorized(request, "session_revoked", false)))
        assertEquals("account-new", requestProvider.current)

        val currentRequest = request.newBuilder().header("Authorization", "Bearer account-new").build()
        assertNull(authenticator.authenticate(null, unauthorized(currentRequest, "session_revoked", false)))
        assertNull(requestProvider.current)
        assertEquals("default", defaultProvider.current)
    }

    @Test
    fun `history revocation clears only the request scoped bearer`() {
        val ordinary = FakeProvider(current = "ordinary")
        val history = FakeProvider(current = "history")
        val request = request("https://pixshaft.com/v2/history/changes", "history")
            .newBuilder().tag(SessionProvider::class.java, history).build()
        val response = unauthorized(request, "session_revoked", false)

        assertNull(TokenAuthenticator(ordinary).authenticate(null, response))
        assertEquals(0, ordinary.clearCalls)
        assertEquals(1, history.clearCalls)
    }

    @Test
    fun `missing session can bootstrap after auth-required 401`() {
        val provider = FakeProvider(current = null, bootstrap = "first")
        val response =
            unauthorized(
                request("https://pixshaft.com/v1/account/translate"),
                "auth_required",
                false,
            )

        val replay = TokenAuthenticator(provider).authenticate(null, response)

        assertEquals("Bearer first", replay?.header("Authorization"))
        assertEquals(1, provider.bootstrapCalls)
    }

    @Test
    fun `public route 401 is never treated as a session failure`() {
        val provider = FakeProvider(current = "old", refreshed = "new")
        val response =
            unauthorized(
                request("https://pixshaft.com/v1/config", "old"),
                "access_token_expired",
                true,
            )

        assertNull(TokenAuthenticator(provider).authenticate(null, response))
        assertEquals(0, provider.refreshCalls)
    }

    @Test
    fun `history search 401 refreshes only for POST`() {
        val provider = FakeProvider(current = "history-old", refreshed = "history-new")
        val authenticator = TokenAuthenticator(provider)
        val get = request("https://pixshaft.com/v2/history/search", "history-old")

        assertNull(authenticator.authenticate(null, unauthorized(get, "access_token_expired", true)))
        assertEquals(0, provider.refreshCalls)

        val post = get.newBuilder().post("{}".toRequestBody()).build()
        val replay = authenticator.authenticate(null, unauthorized(post, "access_token_expired", true))
        assertEquals("Bearer history-new", replay?.header("Authorization"))
        assertEquals(1, provider.refreshCalls)
    }

    @Test
    fun `sync v2 401 refreshes credentials from the request scoped account`() {
        val defaultProvider = FakeProvider(current = "default-token")
        val syncAccount = FakeProvider(current = "sync-old", refreshed = "sync-new")
        val request = request("https://pixshaft.com/v2/sync/changes", "sync-old")
            .newBuilder()
            .tag(SessionProvider::class.java, syncAccount)
            .build()

        val replay = TokenAuthenticator(defaultProvider).authenticate(
            null,
            unauthorized(request, "access_token_expired", true),
        )

        assertEquals("Bearer sync-new", replay?.header("Authorization"))
        assertEquals(1, syncAccount.refreshCalls)
        assertEquals(0, defaultProvider.refreshCalls)
    }

    private fun request(url: String, token: String? = null): Request {
        val builder = Request.Builder().url(url)
        if (token != null) builder.header("Authorization", "Bearer $token")
        return builder.build()
    }

    private fun unauthorized(
        request: Request,
        reason: String,
        refreshable: Boolean,
        prior: Response? = null,
    ): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .header("X-Pixshaft-Auth-Error", reason)
            .header("X-Pixshaft-Auth-Refreshable", refreshable.toString())
            .priorResponse(prior)
            .build()

    private class FakeProvider(
        var current: String?,
        private val refreshed: String? = null,
        private val bootstrap: String? = null,
    ) : SessionProvider {
        var refreshCalls: Int = 0
        var bootstrapCalls: Int = 0
        var clearCalls: Int = 0

        override fun currentAccessToken(): String? = current

        override fun accessTokenOrBootstrap(): String? {
            bootstrapCalls++
            current = bootstrap
            return bootstrap
        }

        override fun refreshAfter401(staleAccessToken: String): String? {
            refreshCalls++
            current = refreshed
            return refreshed
        }

        override fun clearCurrentSession() {
            clearCalls++
            current = null
        }
    }
}
