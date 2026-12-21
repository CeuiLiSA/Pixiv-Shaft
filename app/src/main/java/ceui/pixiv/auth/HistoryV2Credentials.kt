package ceui.pixiv.auth

import android.content.Context
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.safe.auth.AuthSession
import ceui.pixiv.safe.auth.RefreshCoordinator
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.safe.auth.TokenStore
import ceui.pixiv.ui.history.HistoryV2Origin
import ceui.pixiv.ui.history.HistoryV2Token
import com.google.gson.JsonParser
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var legacyMigrated = false
    private var session: AuthSession? = null
    private var sessionOwner: HistoryViewer? = null
    private var loggedOutViewer: HistoryViewer? = null
    private var refreshOwner: HistoryViewer? = null
    private var refresher: RefreshCoordinator? = null

    init {
        scope.launch {
            history.viewer.collect {
                synchronized(lock) {
                    // Read the latest viewer under the lock so a delayed emission cannot evict a new session.
                    val current = history.viewer.value
                    if (sessionOwner != current) {
                        sessionOwner = null
                        session = null
                    }
                    if (refreshOwner != current) {
                        refreshOwner = null
                        refresher = null
                    }
                }
            }
        }
    }

    internal fun logout(uid: Long) {
        if (uid <= 0) return
        val previous = synchronized(lock) {
            val viewer = history.viewer.value
            if (viewer.uid == uid) loggedOutViewer = viewer
            val legacy = store.load()?.takeIf { it.uid == uid }
            val credential = accountStore(uid).load()?.takeIf { it.uid == uid } ?: legacy
            if (legacy != null) store.clear()
            clear(uid)
            credential
        } ?: return
        scope.launch {
            runCatching {
                origin.api().logout(LogoutRequest(previous.refreshToken, previous.deviceId)).errorBody()?.close()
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
            if (runCatching { accountStore(viewer.uid).save(updated) }.isFailure) return false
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
                if (current != null && current.accessToken == sent) clear(viewer.uid)
            }
        }
    }

    private inline fun ifCurrent(viewer: HistoryViewer, action: () -> String?): String? {
        if (!isCurrent(viewer)) return null
        return action()?.takeIf { isCurrent(viewer) }
    }

    private fun current(viewer: HistoryViewer): AuthSession? = synchronized(lock) {
        if (!isCurrent(viewer) || loggedOutViewer == viewer) return@synchronized null
        if (sessionOwner != viewer) {
            val migrationComplete = migrateLegacy()
            session = runCatching { accountStore(viewer.uid).load() }.getOrNull()
            sessionOwner = viewer.takeIf { migrationComplete || session != null }
        }
        session?.takeIf { it.uid == viewer.uid && it.refreshExpiresAt > System.currentTimeMillis() }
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
            runCatching { accountStore(viewer.uid).refreshAttempt(stale.sessionId, stale.generation) }.getOrNull()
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
                synchronized(lock) { if (currentGeneration(viewer, stale) != null) clear(viewer.uid) }
            }
            return null
        }
        val result = response.body()?.session(viewer.uid, stale.deviceId) ?: return null
        if (result.sessionId != stale.sessionId || result.generation <= stale.generation) return null
        return synchronized(lock) {
            // A completed rotation must be saved even if the user switched away during the request.
            // The old slot may only be updated while it still holds the exact session being rotated.
            val account = accountStore(viewer.uid)
            val current = runCatching { account.load() }.getOrNull()?.takeIf {
                it.uid == viewer.uid && it.sessionId == stale.sessionId && it.generation == stale.generation
            } ?: return null
            val withReceipt = result.copy(historyContinuityReceipt = current.historyContinuityReceipt)
            if (!persist(account, withReceipt)) return null
            if (sessionOwner?.uid == viewer.uid) session = withReceipt
            result.accessToken.takeIf { isCurrent(viewer) }
        }
    }

    private fun currentGeneration(viewer: HistoryViewer, expected: AuthSession): AuthSession? =
        current(viewer)?.takeIf { it.sessionId == expected.sessionId && it.generation == expected.generation }

    private fun migrateLegacy(): Boolean {
        if (!legacyMigrated) {
            legacyMigrated = runCatching { store.migrateLegacySession() }.isSuccess
        }
        return legacyMigrated
    }

    private fun accountStore(uid: Long): TokenStore = store.forAccount(uid)

    private fun save(viewer: HistoryViewer, credential: AuthSession): Boolean {
        if (!isCurrent(viewer) || loggedOutViewer == viewer) return false
        if (!persist(accountStore(viewer.uid), credential)) return false
        sessionOwner = viewer
        session = credential
        migrateLegacy()
        return true
    }

    private fun persist(account: TokenStore, credential: AuthSession): Boolean {
        if (runCatching { account.save(credential) }.isFailure) return false
        runCatching { account.clearRefreshAttempt() }
        return true
    }

    private fun clear(uid: Long) {
        if (sessionOwner?.uid == uid) {
            sessionOwner = null
            session = null
        }
        if (refreshOwner?.uid == uid) {
            refreshOwner = null
            refresher = null
        }
        accountStore(uid).clear()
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

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface HistoryV2CredentialsEntryPoint {
    fun historyV2Credentials(): HistoryV2Credentials
}

fun logoutHistoryAccount(context: Context, uid: Long) {
    runCatching {
        EntryPointAccessors.fromApplication(context, HistoryV2CredentialsEntryPoint::class.java)
            .historyV2Credentials().logout(uid)
    }.onFailure { Timber.tag("HistoryV2Credentials").w(it, "Could not clear history session for uid=%d", uid) }
}
