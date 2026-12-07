package ceui.pixiv.login

import android.content.Context
import android.os.SystemClock
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.pixiv.session.SessionManager
import com.hjq.toast.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

data class LoginInviteCelebration(
    val uid: Long,
    val code: String,
    val plan: String,
    val days: Int,
    val entryType: String,
    val grantedUntil: Long,
)

/**
 * 登录/注册成功后的邀请码自动兑换协调器。
 *
 * 挂在 `MainActivity.onResume`（进程重启或回到主页后立即触发），单飞防重：
 *  - Lite (google) 渠道直接跳过并清理暂存码；
 *  - 兑换成功立即清理暂存码并发送 [celebrations] 事件，由前台宿主展示 witstudio 弹窗；
 *  - 业务终态拒绝（如已绑定过、自邀、已有 Max）立即清理暂存码并给出清晰提示；
 *  - 网络抖动、401 启动竞态或 5xx 保留暂存码并在退避窗口后自动重试，不丢奖励。
 */
@Singleton
class LoginInviteRedemptionManager internal constructor(
    private val store: PendingLoginInviteStore,
    private val repository: LoginInviteRepository,
    private val isLite: () -> Boolean,
    private val currentUid: () -> Long,
    private val elapsedClock: () -> Long,
    private val ioDispatcher: CoroutineDispatcher,
    private val mainDispatcher: CoroutineDispatcher,
    private val showToast: (String) -> Unit,
) {
    @Inject
    constructor(
        store: PendingLoginInviteStore,
        repository: LoginInviteRepository,
    ) : this(
        store = store,
        repository = repository,
        isLite = { BuildConfig.IS_LITE },
        currentUid = { SessionManager.loggedInUid },
        elapsedClock = SystemClock::elapsedRealtime,
        ioDispatcher = Dispatchers.IO,
        mainDispatcher = Dispatchers.Main,
        showToast = { msg -> Toaster.showLong(msg) },
    )

    private data class RetryBackoff(val uid: Long, val code: String, val untilElapsed: Long)

    private val mutex = Mutex()

    private val _celebrations = MutableStateFlow<LoginInviteCelebration?>(null)
    val celebrations: StateFlow<LoginInviteCelebration?> = _celebrations.asStateFlow()

    @Volatile
    private var backoff: RetryBackoff? = null

    fun consumeCelebration(uid: Long, code: String): Boolean {
        val current = _celebrations.value ?: return false
        if (current.uid != uid || current.code != code) return false
        return _celebrations.compareAndSet(current, null)
    }

    fun clearCelebration() {
        _celebrations.value = null
    }

    private fun isBackedOff(uid: Long, code: String): Boolean {
        val b = backoff ?: return false
        return b.uid == uid && b.code == code && elapsedClock() < b.untilElapsed
    }

    private val scope = CoroutineScope(
        SupervisorJob() + ioDispatcher +
            CoroutineExceptionHandler { _, err ->
                Timber.tag(TAG).w(err, "invite redemption worker failed")
            },
    )

    fun redeemPendingIfNeeded(context: Context) {
        if (isLite()) {
            store.clear()
            return
        }
        val uid = currentUid()
        if (uid <= 0L) return
        val valid = store.peekValid() ?: return
        if (!valid.armed) return
        if (valid.previousUid > 0L && valid.previousUid == uid) {
            // 「添加账号」未完成即回到原账号主页，说明该次登录入口未切号，清理残留邀请码避免误用到后续切换的本地号。
            store.clear()
            return
        }
        val pending = store.peekReadyFor(uid) ?: return
        if (isBackedOff(uid, pending.code)) return
        val resources = context.resources
        scope.launch {
            redeemInternal(uid) { resId, args ->
                if (args.isEmpty()) resources.getString(resId)
                else resources.getString(resId, *args)
            }
        }
    }

    internal suspend fun redeemInternal(
        uid: Long,
        resolveString: (Int, Array<out Any>) -> String,
    ) {
        if (!mutex.tryLock()) return
        try {
            if (isLite()) {
                store.clear()
                return
            }
            if (uid <= 0L || currentUid() != uid) return
            val valid = store.peekValid() ?: return
            if (!valid.armed) return
            if (valid.previousUid > 0L && valid.previousUid == uid) {
                store.clear()
                return
            }
            val pending = store.peekReadyFor(uid) ?: return
            if (isBackedOff(uid, pending.code)) return

            when (val result = withContext(ioDispatcher) { repository.redeem(uid, pending.code, pending.entryType) }) {
                is LoginInviteResult.Success -> {
                    store.clear()
                    backoff = null
                    val v = result.value
                    if (currentUid() == uid) {
                        _celebrations.value = LoginInviteCelebration(
                            uid = uid,
                            code = v.code,
                            plan = v.plan,
                            days = v.days,
                            entryType = v.entryType,
                            grantedUntil = v.grantedUntil,
                        )
                    }
                }

                is LoginInviteResult.Failure -> {
                    val err = result.error
                    if (err.terminal) {
                        store.clear()
                        backoff = null
                        val msg = resolveString(err.messageRes, emptyArray())
                        withContext(mainDispatcher) { showToast(msg) }
                    } else {
                        backoff = RetryBackoff(uid, pending.code, elapsedClock() + TRANSIENT_RETRY_BACKOFF_MS)
                        Timber.tag(TAG).w("transient invite redemption failure code=%s", err.code)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            mutex.unlock()
        }
    }

    companion object {
        private const val TAG = "LoginInviteRedeem"
        private const val TRANSIENT_RETRY_BACKOFF_MS = 30_000L
    }
}
