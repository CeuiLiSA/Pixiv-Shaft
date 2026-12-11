@file:JvmName("CloudSyncAccess")

package ceui.pixiv.sync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.asFlow
import ceui.lisa.utils.BackupUtils
import ceui.pixiv.api.MoonAPI
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.session.SessionManager
import ceui.pixiv.sync.adapters.MutesSyncAdapter
import ceui.pixiv.sync.adapters.PinnedSyncAdapter
import ceui.pixiv.sync.adapters.PreferencesSyncAdapter
import ceui.pixiv.sync.adapters.ReadingMarksSyncAdapter
import ceui.pixiv.sync.adapters.ReadingProgressSyncAdapter
import ceui.pixiv.sync.adapters.SynonymsSyncAdapter
import ceui.pixiv.sync.adapters.WatchLaterSyncAdapter
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException

data class CloudSyncSnapshot(
    val enabled: Boolean = false,
    val currentUid: Long = 0L,
    val ownerUid: Long? = null,
    val syncState: SyncState = SyncState.Idle(uid = 0L, lastSyncAt = 0L, pendingCount = 0),
    val enabledCollections: Set<String> = SyncCollections.ALL.toSet(),
    val localCounts: Map<String, Int> = emptyMap(),
    val lastSyncAt: Long = 0L,
    val pendingCount: Int = 0,
)

sealed interface MoonImportResult {
    data class Imported(val muteCount: Int, val pinnedUserCount: Int, val version: Int) : MoonImportResult
    data object NotFound : MoonImportResult
    data object NotLoggedIn : MoonImportResult
    data class AccountMismatch(val ownerUid: Long, val currentUid: Long) : MoonImportResult
    data class Failed(val message: String) : MoonImportResult
}

enum class QrSyncHandoffResult {
    SYNCED,
    IN_PROGRESS,
    ACCOUNT_MISMATCH,
    SKIPPED,
}

/**
 * 跨端云同步业务协调器（Hilt `@Singleton`）。
 *
 * 职责：
 * - 生命周期内监听登录态与前台恢复，按节流策略驱动 [SyncEngine]；
 * - 承接业务写入点的轻量变更通知，防抖合批推送；
 * - 维护面向设置页的单一真源 [snapshot]（`StateFlow`）；
 * - 提供从旧版 `MoonSync` 单向拆解导入能力（去密钥、不重启进程）。
 */
@Singleton
class CloudSyncManager @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val engine: SyncEngine,
    private val prefs: CloudSyncPrefs,
    private val sessionManager: SessionManager,
    private val authSessionManager: AuthSessionManager,
    private val moonApi: Lazy<MoonAPI>,
    private val mutesAdapter: MutesSyncAdapter,
    private val synonymsAdapter: SynonymsSyncAdapter,
    private val pinnedAdapter: PinnedSyncAdapter,
    private val watchLaterAdapter: WatchLaterSyncAdapter,
    private val readingProgressAdapter: ReadingProgressSyncAdapter,
    private val readingMarksAdapter: ReadingMarksSyncAdapter,
    private val preferencesAdapter: PreferencesSyncAdapter,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val lastAutoSyncElapsedMs = AtomicLong(0L)

    private val adaptersByCollection: Map<String, SyncCollectionAdapter> = mapOf(
        SyncCollections.MUTES to mutesAdapter,
        SyncCollections.SYNONYMS to synonymsAdapter,
        SyncCollections.PINNED to pinnedAdapter,
        SyncCollections.WATCH_LATER to watchLaterAdapter,
        SyncCollections.READING_PROGRESS to readingProgressAdapter,
        SyncCollections.READING_MARKS to readingMarksAdapter,
        SyncCollections.PREFERENCES to preferencesAdapter,
    )

    private val _snapshot = MutableStateFlow(
        CloudSyncSnapshot(
            enabled = prefs.enabled,
            currentUid = sessionManager.loggedInUid,
            enabledCollections = prefs.enabledCollections(),
        ),
    )
    val snapshot: StateFlow<CloudSyncSnapshot> = _snapshot.asStateFlow()

    val isEnabled: Boolean get() = prefs.enabled

    @JvmOverloads
    fun start(initialActivity: Activity? = null) {
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            engine.state.collect { state ->
                refreshSnapshot(syncStateOverride = state)
            }
        }

        scope.launch {
            sessionManager.loggedInAccount.asFlow()
                .map { it.user?.id ?: 0L }
                .distinctUntilChanged()
                .collect { uid ->
                    refreshSnapshot(uidOverride = uid)
                    if (uid > 0L && prefs.enabled) {
                        maybeAutoSync(uid, force = false)
                    }
                }
        }

        // 仅监听小说本地用户写入版本（冷启磁盘预热与远端回写不触发），自动触发防抖同步。
        scope.launch {
            ceui.pixiv.ui.novel.reader.ReaderProgressStore.localMutationRevisionLive.asFlow()
                .drop(1)
                .collect {
                    notifyLocalChange(SyncCollections.READING_PROGRESS)
                }
        }

        // 前台切回（活跃 Activity 集合从空变为非空）时做低频节流同步（>= 5 分钟一次），保证 iOS 端改动及时拉回。
        // 用调用方传入的 initialActivity 初始化集合，避免延迟初始化晚于首个 Activity.onStart 导致应用内跳转误判前台切回。
        val app = appContext.applicationContext as? Application
        if (app != null) {
            val lifecycleLock = Any()
            val startedActivityIds = HashSet<Int>().apply {
                if (initialActivity != null && !initialActivity.isFinishing && !initialActivity.isDestroyed) {
                    add(System.identityHashCode(initialActivity))
                }
            }
            app.registerActivityLifecycleCallbacks(
                object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityStarted(activity: Activity) {
                        val returnedFromBackground = synchronized(lifecycleLock) {
                            val wasEmpty = startedActivityIds.isEmpty()
                            startedActivityIds.add(System.identityHashCode(activity))
                            wasEmpty
                        }
                        if (returnedFromBackground) {
                            val uid = sessionManager.loggedInUid
                            if (uid > 0L && prefs.enabled) {
                                scope.launch { maybeAutoSync(uid, force = false) }
                            }
                        }
                    }

                    override fun onActivityStopped(activity: Activity) {
                        synchronized(lifecycleLock) {
                            startedActivityIds.remove(System.identityHashCode(activity))
                        }
                    }

                    override fun onActivityDestroyed(activity: Activity) {
                        synchronized(lifecycleLock) {
                            startedActivityIds.remove(System.identityHashCode(activity))
                        }
                    }

                    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                    override fun onActivityResumed(activity: Activity) = Unit
                    override fun onActivityPaused(activity: Activity) = Unit
                    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                },
            )
        }

        scope.launch {
            refreshSnapshot(includeCounts = false)
            val uid = sessionManager.loggedInUid
            if (uid > 0L && prefs.enabled) {
                maybeAutoSync(uid, force = false)
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.enabled = enabled
        scope.launch {
            val uid = sessionManager.loggedInUid
            if (enabled && uid > 0L) {
                if (engine.getOwnerUid() == null) {
                    engine.bindOwner(uid)
                }
                refreshSnapshot(includeCounts = true)
                syncNowInternal(uid, forcePull = true)
            } else {
                engine.cancelPendingScheduledSync()
                refreshSnapshot(includeCounts = true)
            }
        }
    }

    fun setCollectionEnabled(collection: String, enabled: Boolean) {
        if (collection !in adaptersByCollection) return
        prefs.setCollectionEnabled(collection, enabled)
        scope.launch {
            refreshSnapshot(includeCounts = true)
            val uid = sessionManager.loggedInUid
            if (enabled && prefs.enabled && uid > 0L) {
                engine.scheduleDebouncedSync(uid, prefs.enabledCollections(), delayMs = 800L)
            }
        }
    }

    fun syncNow(forcePull: Boolean = true) {
        scope.launch {
            val uid = sessionManager.loggedInUid
            if (!prefs.enabled || uid <= 0L) {
                refreshSnapshot(includeCounts = true)
                return@launch
            }
            syncNowInternal(uid, forcePull = forcePull)
        }
    }

    fun switchSyncOwnerToCurrentAccount() {
        scope.launch {
            val uid = sessionManager.loggedInUid
            if (uid <= 0L) return@launch
            engine.bindOwner(uid, clearPreviousAccount = true)
            refreshSnapshot(includeCounts = true)
            if (prefs.enabled) {
                syncNowInternal(uid, forcePull = true)
            }
        }
    }

    fun refreshUiSnapshot() {
        scope.launch {
            refreshSnapshot(includeCounts = true)
        }
    }

    /** 若本机同步已绑定到其他账号，返回该 ownerUid；否则返回 null。 */
    suspend fun getMismatchedOwnerUid(uid: Long): Long? = withContext(Dispatchers.IO) {
        if (uid <= 0L) return@withContext null
        val owner = runCatching { engine.getOwnerUid() }.getOrNull()
        if (owner != null && owner != uid) owner else null
    }

    /**
     * 扫码登录授权前的云同步预推送：
     * - 未开启时自动为当前账号开启并绑定 owner（遇到其他账号绑定时绝不覆盖）；
     * - 在 [scope] 上启动一次同步推送，并在 [waitTimeoutMs] 内等待完成；
     * - 若超时，推送继续在后台完成并返回 [QrSyncHandoffResult.IN_PROGRESS]，不阻塞扫码登录授权。
     */
    suspend fun prepareForQrLoginHandoff(
        uid: Long,
        waitTimeoutMs: Long = 8_000L,
    ): QrSyncHandoffResult = withContext(Dispatchers.IO) {
        if (uid <= 0L || sessionManager.loggedInUid != uid) {
            return@withContext QrSyncHandoffResult.SKIPPED
        }
        val owner = runCatching { engine.getOwnerUid() }.getOrNull()
        if (owner != null && owner != uid) {
            refreshSnapshot(uidOverride = uid, includeCounts = false)
            return@withContext QrSyncHandoffResult.ACCOUNT_MISMATCH
        }
        if (owner == null) {
            runCatching { engine.bindOwner(uid) }
        }
        if (!prefs.enabled) {
            prefs.enabled = true
        }
        val collections = prefs.enabledCollections()
        if (collections.isEmpty()) {
            refreshSnapshot(uidOverride = uid, includeCounts = false)
            return@withContext QrSyncHandoffResult.SKIPPED
        }
        val syncJob = scope.launch {
            runCatching {
                syncNowInternal(uid, forcePull = false)
            }
        }
        val completed = withTimeoutOrNull(waitTimeoutMs) {
            syncJob.join()
            true
        } != null
        if (!completed) {
            return@withContext QrSyncHandoffResult.IN_PROGRESS
        }
        when (engine.state.value) {
            is SyncState.Synced -> QrSyncHandoffResult.SYNCED
            is SyncState.Idle -> QrSyncHandoffResult.SYNCED
            is SyncState.AccountMismatch -> QrSyncHandoffResult.ACCOUNT_MISMATCH
            else -> QrSyncHandoffResult.SKIPPED
        }
    }

    /**
     * 扫码 / PIN 登录落地后在后台静默开启云同步并立即拉取数据（对用户完全无感，不弹窗不提示）。
     * 运行在进程级 [scope] 上，登录页退出或切换 Activity 不会取消拉取。
     */
    fun enableAndPullAfterQrLogin(
        uid: Long,
        followUpSyncPending: Boolean = false,
    ) {
        if (uid <= 0L) return
        prefs.enabled = true
        scope.launch {
            if (sessionManager.loggedInUid != uid) return@launch
            val owner = runCatching { engine.getOwnerUid() }.getOrNull()
            if (owner != null && owner != uid) {
                refreshSnapshot(uidOverride = uid, includeCounts = false)
                return@launch
            }
            if (owner == null) {
                runCatching { engine.bindOwner(uid) }
            }
            val collections = prefs.enabledCollections()
            if (collections.isEmpty()) return@launch
            // 仅在确认会话已落位并即将真正发起同步时才记节流时间戳，防止早退误锁 5 分钟节流窗。
            lastAutoSyncElapsedMs.set(SystemClock.elapsedRealtime())
            runCatching { syncNowInternal(uid, forcePull = true) }
            if (followUpSyncPending && sessionManager.loggedInUid == uid && prefs.enabled) {
                kotlinx.coroutines.delay(6_000L)
                if (sessionManager.loggedInUid == uid && prefs.enabled) {
                    runCatching { syncNowInternal(uid, forcePull = true) }
                }
            }
        }
    }

    /**
     * 业务写入点轻量通知：仅在总开关及对应集合开启、且非远端回写期间，
     * 触发防抖同步（实际 diff 由 `reconcileLocalDiffs` 与 outbox 统一兜底，绝不阻塞调用线程）。
     */
    fun notifyLocalChange(collection: String) {
        if (!prefs.enabled || engine.isApplyingRemote) return
        if (!prefs.isCollectionEnabled(collection)) return
        val uid = sessionManager.loggedInUid
        if (uid <= 0L) return
        engine.scheduleDebouncedSync(uid, prefs.enabledCollections())
    }

    /**
     * 精确条目变更上报（可选快速路径，避免高频写如翻页时扫描全表）。
     */
    fun notifyEntityChanged(
        collection: String,
        entityKey: String,
        payloadJson: String?,
        deleted: Boolean,
        updatedAt: Long = System.currentTimeMillis(),
    ) {
        if (!prefs.enabled || engine.isApplyingRemote) return
        if (!prefs.isCollectionEnabled(collection)) return
        val uid = sessionManager.loggedInUid
        if (uid <= 0L) return
        scope.launch {
            val enqueued = if (deleted) {
                engine.enqueueLocalDelete(uid, collection, entityKey, updatedAt)
            } else if (payloadJson != null) {
                engine.enqueueLocalUpsert(uid, collection, entityKey, payloadJson, updatedAt)
            } else {
                false
            }
            if (enqueued) {
                engine.scheduleDebouncedSync(uid, prefs.enabledCollections())
            }
        }
    }

    /**
     * 从旧版 `MoonSync`（`/moon/v1/settings/{uid}`）单向拆解导入屏蔽规则、置顶作者与白名单偏好，
     * 不携带任何第三方密钥、不覆盖本地下载路径、也不重启进程；导入后若 Sync V2 已开启自动上推。
     */
    suspend fun importFromLegacyMoonSync(): MoonImportResult = withContext(Dispatchers.IO) {
        val uid = sessionManager.loggedInUid
        if (uid <= 0L) return@withContext MoonImportResult.NotLoggedIn

        val owner = engine.getOwnerUid()
        if (owner != null && owner != uid) {
            return@withContext MoonImportResult.AccountMismatch(ownerUid = owner, currentUid = uid)
        }

        val cloud = try {
            moonApi.get().getSettings(uid, authSessionManager.forAccount(uid))
        } catch (e: HttpException) {
            if (e.code() == 404) return@withContext MoonImportResult.NotFound
            return@withContext MoonImportResult.Failed("HTTP ${e.code()}")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext MoonImportResult.Failed(e.message ?: e.javaClass.simpleName)
        }

        val backup = runCatching {
            CloudSyncJson.gson.fromJson(cloud.payload, BackupUtils.BackupEntity::class.java)
        }.getOrNull() ?: return@withContext MoonImportResult.Failed("invalid_legacy_payload")

        var muteCount = 0
        var pinnedUserCount = 0

        // 1. 屏蔽规则
        val muteRecords = backup.muteEntityList.orEmpty().mapNotNull { MutesSyncAdapter.encodeMuteEntity(it) }
        if (muteRecords.isNotEmpty()) {
            mutesAdapter.applyRemote(muteRecords)
            muteCount = muteRecords.size
        }

        // 2. 置顶作者
        val pinnedRecords = backup.pinnedUserEntityList.orEmpty().mapNotNull { entity ->
            if (entity.id <= 0L) return@mapNotNull null
            val user = CloudSyncJson.fromJsonOrNull(entity.json, ceui.loxia.User::class.java)
            val payload = ceui.pixiv.sync.adapters.PinnedSyncPayload(
                kind = "user",
                userId = entity.id,
                name = user?.name?.takeIf { it.isNotBlank() },
                account = user?.account?.takeIf { it.isNotBlank() },
                avatarUrl = user?.profile_image_urls?.findMaxSizeUrl(),
                pinnedAt = entity.updatedTime.takeIf { it > 0L },
            )
            SyncRecord(
                collection = SyncCollections.PINNED,
                entityKey = PinnedSyncAdapter.userKey(entity.id),
                deleted = false,
                updatedAt = entity.updatedTime,
                payloadJson = CloudSyncJson.toCanonicalJson(payload),
            )
        }
        if (pinnedRecords.isNotEmpty()) {
            pinnedAdapter.applyRemote(pinnedRecords)
            pinnedUserCount = pinnedRecords.size
        }

        // 3. 仅导入跨端白名单偏好（绝不导入密钥、SAF 路径或平台专属项）
        backup.settings?.let { legacySettings ->
            val prefRecords = listOf(
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_R18_DEFAULT,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "bool",
                            boolValue = legacySettings.isR18FilterDefaultEnable,
                        ),
                    ),
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_AI_EXCLUDE,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "bool",
                            boolValue = legacySettings.isDeleteAIIllust,
                        ),
                    ),
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_AI_BLOCK_STRENGTH,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "int",
                            intValue = legacySettings.aiBlockStrength,
                        ),
                    ),
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_AI_EXEMPT_FOLLOWED,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "bool",
                            boolValue = legacySettings.isAiBlockExemptFollowedAuthors,
                        ),
                    ),
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_TRANSLATE_TARGET_LANG,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "string",
                            stringValue = legacySettings.translateTargetLanguage,
                        ),
                    ),
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_DISPLAY_LINE_COUNT,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "int",
                            intValue = legacySettings.lineCount,
                        ),
                    ),
                ),
                SyncRecord(
                    collection = SyncCollections.PREFERENCES,
                    entityKey = PreferencesSyncAdapter.KEY_DISPLAY_SHOW_LIKE_BUTTON,
                    deleted = false,
                    payloadJson = CloudSyncJson.toCanonicalJson(
                        ceui.pixiv.sync.adapters.PreferenceSyncPayload(
                            type = "bool",
                            boolValue = legacySettings.isShowLikeButton,
                        ),
                    ),
                ),
            )
            preferencesAdapter.applyRemote(prefRecords)
        }

        prefs.markMigratedFromMoon(uid)
        refreshSnapshot(includeCounts = true)
        if (prefs.enabled) {
            syncNowInternal(uid, forcePull = false)
        }
        MoonImportResult.Imported(
            muteCount = muteCount,
            pinnedUserCount = pinnedUserCount,
            version = cloud.version,
        )
    }

    private suspend fun maybeAutoSync(uid: Long, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastAutoSyncElapsedMs.get()
        if (!force && prev > 0L && now - prev < AUTO_SYNC_MIN_INTERVAL_MS) {
            return
        }
        if (lastAutoSyncElapsedMs.compareAndSet(prev, now)) {
            syncNowInternal(uid, forcePull = false)
        }
    }

    private suspend fun syncNowInternal(uid: Long, forcePull: Boolean) {
        val collections = prefs.enabledCollections()
        if (collections.isEmpty()) {
            refreshSnapshot(includeCounts = true)
            return
        }
        engine.syncNow(uid = uid, enabledCollections = collections, forcePull = forcePull)
        refreshSnapshot(includeCounts = true)
    }

    private suspend fun refreshSnapshot(
        uidOverride: Long? = null,
        syncStateOverride: SyncState? = null,
        includeCounts: Boolean = false,
    ) {
        val uid = uidOverride ?: sessionManager.loggedInUid
        val owner = runCatching { engine.getOwnerUid() }.getOrNull()
        val account = if (uid > 0L) runCatching { engine.getAccountState(uid) }.getOrNull() else null
        val enabledCollections = prefs.enabledCollections()
        val pending = if (uid > 0L) {
            runCatching { engine.pendingCount(uid, enabledCollections) }.getOrDefault(0)
        } else {
            0
        }
        val counts = if (includeCounts) {
            buildMap {
                for ((col, adapter) in adaptersByCollection) {
                    put(col, runCatching { adapter.readAllLocal().size }.getOrDefault(0))
                }
            }
        } else {
            _snapshot.value.localCounts
        }

        val currentState = syncStateOverride ?: engine.state.value
        val effectiveState = if (owner != null && uid > 0L && owner != uid) {
            SyncState.AccountMismatch(ownerUid = owner, currentUid = uid, pendingCount = pending)
        } else {
            currentState
        }

        _snapshot.value = CloudSyncSnapshot(
            enabled = prefs.enabled,
            currentUid = uid,
            ownerUid = owner,
            syncState = effectiveState,
            enabledCollections = enabledCollections,
            localCounts = counts,
            lastSyncAt = account?.lastSyncAt ?: 0L,
            pendingCount = pending,
        )
    }

    private companion object {
        const val TAG = "CloudSyncV2"
        const val AUTO_SYNC_MIN_INTERVAL_MS = 5 * 60 * 1000L
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface CloudSyncEntryPoint {
    fun cloudSyncManager(): CloudSyncManager
}

/** 供 Java / 非 Hilt 写入点按需取用 [CloudSyncManager]；单测或非 Hilt Application 下安全返回 null。 */
fun cloudSyncManagerOrNull(context: Context?): CloudSyncManager? {
    val app = context?.applicationContext ?: return null
    return runCatching {
        EntryPointAccessors.fromApplication(app, CloudSyncEntryPoint::class.java).cloudSyncManager()
    }.getOrNull()
}

fun notifyCloudSyncChanged(context: Context?, collection: String) {
    cloudSyncManagerOrNull(context)?.notifyLocalChange(collection)
}
