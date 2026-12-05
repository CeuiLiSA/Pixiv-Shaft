package ceui.pixiv.auth

import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.safe.auth.AuthSession
import ceui.pixiv.safe.auth.RefreshCoordinator
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.safe.auth.TokenStore
import ceui.pixiv.ui.history.HistoryV2Origin
import ceui.pixiv.ui.history.HistoryV2Token
import com.google.gson.JsonParser
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal class HistoryContinuitySession(val id: String, val receipt: String?)

@Singleton
class HistoryV2Credentials internal constructor(
    private val history: BrowseHistory,
    private val origin: HistoryV2Origin,
    storeFactory: () -> TokenStore,
) {
    @Inject constructor(history: BrowseHistory, origin: HistoryV2Origin) : this(
        history,
        origin,
        { TokenStore("pixshaft-history-auth-v2") },
    )

    private val lock = Any()
    private val store by lazy(storeFactory)
    private var loaded = false
    private var session: AuthSession? = null
    private var sessionOwner = history.viewer.value.takeIf { it.uid > 0 }
    private var refreshOwner: HistoryViewer? = null
    private var refresher: RefreshCoordinator? = null

    init {
        val initial = history.viewer.value
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var owner = initial
            history.viewer.collect { next ->
                if (owner != next && owner.uid > 0) {
                    val previous = synchronized(lock) {
                        load()?.takeIf { it.uid == owner.uid && (sessionOwner == null || sessionOwner == owner) }
                            ?.also { clear() }
                    }
                    if (previous != null) {
                        launch {
                            runCatching {
                                origin.api().logout(LogoutRequest(previous.refreshToken, previous.deviceId))
                                    .errorBody()?.close()
                            }
                        }
                    }
                }
                owner = next
            }
        }
    }

    internal fun isCurrent(viewer: HistoryViewer): Boolean = viewer.uid > 0 && history.isCurrentViewer(viewer)

    internal fun requireCurrent(viewer: HistoryViewer) {
        if (!isCurrent(viewer)) throw CancellationException("History account changed")
    }

    internal fun hasCredentials(viewer: HistoryViewer): Boolean = current(viewer) != null

    internal fun continuity(viewer: HistoryViewer): HistoryContinuitySession? =
        current(viewer)?.let { HistoryContinuitySession(it.sessionId, it.historyContinuityReceipt) }

    internal fun saveContinuity(viewer: HistoryViewer, expectedSessionId: String, receipt: String): Boolean =
        synchronized(lock) {
            val current = current(viewer)?.takeIf { it.sessionId == expectedSessionId } ?: return false
            val updated = current.copy(historyContinuityReceipt = receipt)
            if (runCatching { store.save(updated) }.isFailure) return false
            session = updated
            true
        }

    internal fun accept(
        viewer: HistoryViewer,
        payload: HistoryV2Token,
        deviceId: String,
        onlyIfAbsent: Boolean = false,
    ): Boolean {
        requireCurrent(viewer)
        if (deviceId.isBlank()) return false
        val credential = payload.session(viewer.uid, deviceId) ?: return false
        return synchronized(lock) {
            if (!isCurrent(viewer)) return false
            val active = current(viewer)
            if (onlyIfAbsent && active != null) return true
            val sameSession = active?.takeIf { it.sessionId == credential.sessionId }
            if (sameSession != null && sameSession.generation >= credential.generation) return true
            save(viewer, credential.copy(historyContinuityReceipt = sameSession?.historyContinuityReceipt))
        }
    }

    internal fun forAccount(viewer: HistoryViewer, sessionId: String? = null): SessionProvider = object : SessionProvider {
        private var sent: String? = null

        private fun scopedSession(): AuthSession? = current(viewer)?.takeIf {
            sessionId == null || it.sessionId == sessionId
        }

        override fun currentAccessToken(): String? = scopedSession()?.accessToken

        override fun accessTokenOrBootstrap(): String? = currentAccessToken().also { sent = it }

        override fun refreshAfter401(staleAccessToken: String): String? = ifCurrent(viewer) {
            if (scopedSession() == null) {
                null
            } else {
                coordinator(viewer).refresh(staleAccessToken)?.takeIf { it == scopedSession()?.accessToken }
            }
        }.also { sent = it }

        override fun clearCurrentSession() {
            synchronized(lock) {
                val current = scopedSession()
                if (current != null && current.accessToken == sent) clear()
            }
        }
    }

    private inline fun ifCurrent(viewer: HistoryViewer, action: () -> String?): String? {
        if (!isCurrent(viewer)) return null
        return action()?.takeIf { isCurrent(viewer) }
    }

    private fun current(viewer: HistoryViewer): AuthSession? = synchronized(lock) {
        if (!isCurrent(viewer) || (sessionOwner != null && sessionOwner != viewer)) return@synchronized null
        load()?.takeIf { it.uid == viewer.uid && it.refreshExpiresAt > System.currentTimeMillis() }
            ?.also { sessionOwner = viewer }
    }

    private fun coordinator(viewer: HistoryViewer): RefreshCoordinator = synchronized(lock) {
        if (refreshOwner == viewer) refresher?.let { return@synchronized it }
        RefreshCoordinator(
            currentAccessToken = { current(viewer)?.accessToken },
            performRefresh = { refresh(viewer) },
        ).also {
            refreshOwner = viewer
            refresher = it
        }
    }

    private fun refresh(viewer: HistoryViewer): String? {
        val stale = current(viewer) ?: return null
        val attempt = synchronized(lock) {
            if (currentGeneration(viewer, stale) == null) return null
            runCatching { store.refreshAttempt(stale.sessionId, stale.generation) }.getOrNull()
        } ?: return null
        if (!isCurrent(viewer)) return null
        val response = runCatching {
            origin.api().refresh(
                attempt,
                RefreshSessionRequest(refreshToken = stale.refreshToken, deviceId = stale.deviceId),
            ).execute()
        }.getOrNull() ?: return null
        if (!response.isSuccessful) {
            val error = response.errorBody()?.use { body ->
                if (response.code() != 400) {
                    null
                } else {
                    runCatching { JsonParser.parseReader(body.charStream()).asJsonObject["error"]?.asString }.getOrNull()
                }
            }
            if (error == "invalid_grant" || error == "token_reuse_detected") {
                synchronized(lock) { if (currentGeneration(viewer, stale) != null) clear() }
            }
            return null
        }
        val result = response.body()?.session(viewer.uid, stale.deviceId) ?: return null
        if (result.sessionId != stale.sessionId || result.generation <= stale.generation) return null
        return synchronized(lock) {
            val current = currentGeneration(viewer, stale) ?: return null
            val withReceipt = result.copy(historyContinuityReceipt = current.historyContinuityReceipt)
            if (save(viewer, withReceipt)) result.accessToken else null
        }
    }

    private fun currentGeneration(viewer: HistoryViewer, expected: AuthSession): AuthSession? =
        current(viewer)?.takeIf { it.sessionId == expected.sessionId && it.generation == expected.generation }

    private fun load(): AuthSession? {
        if (!loaded) {
            session = runCatching { store.load() }.getOrNull()
            loaded = true
        }
        return session
    }

    private fun save(viewer: HistoryViewer, credential: AuthSession): Boolean {
        if (runCatching { store.save(credential) }.isFailure) return false
        loaded = true
        sessionOwner = viewer
        session = credential
        runCatching { store.clearRefreshAttempt() }
        return true
    }

    private fun clear() {
        loaded = true
        sessionOwner = null
        session = null
        refreshOwner = null
        refresher = null
        runCatching { store.clear() }
    }

    private fun HistoryV2Token.session(uid: Long, deviceId: String): AuthSession? {
        if (scope != "history:sync" || tokenType != "Bearer" || this.uid != uid || generation < 1 ||
            sessionId.isBlank() || !accessToken.startsWith("ps_history_at_") ||
            !refreshToken.startsWith("ps_history_rt_") || accessExpiresAt <= 0 ||
            refreshExpiresAt < accessExpiresAt || refreshExpiresAt <= System.currentTimeMillis()
        ) {
            return null
        }
        return AuthSession(uid, sessionId, deviceId, accessToken, accessExpiresAt, refreshToken, refreshExpiresAt, generation)
    }
}
