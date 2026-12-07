package ceui.pixiv.login

import com.tencent.mmkv.MMKV
import javax.inject.Inject
import javax.inject.Singleton

data class PendingLoginInvite(
    val code: String,
    val plan: String,
    val days: Int,
    val entryType: String,
    val savedAt: Long,
    val previousUid: Long,
    val armed: Boolean,
)

internal interface InviteKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)
    fun getLong(key: String, defaultValue: Long): Long
    fun putLong(key: String, value: Long)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun removeKeys(vararg keys: String)
}

private class MmkvInviteKeyValueStore : InviteKeyValueStore {
    private val mmkv: MMKV by lazy { MMKV.mmkvWithID(MMKV_ID) }

    override fun getString(key: String): String? = mmkv.decodeString(key)
    override fun putString(key: String, value: String) { mmkv.encode(key, value) }
    override fun getInt(key: String, defaultValue: Int): Int = mmkv.decodeInt(key, defaultValue)
    override fun putInt(key: String, value: Int) { mmkv.encode(key, value) }
    override fun getLong(key: String, defaultValue: Long): Long = mmkv.decodeLong(key, defaultValue)
    override fun putLong(key: String, value: Long) { mmkv.encode(key, value) }
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = mmkv.decodeBool(key, defaultValue)
    override fun putBoolean(key: String, value: Boolean) { mmkv.encode(key, value) }
    override fun removeKeys(vararg keys: String) {
        mmkv.removeValuesForKeys(keys)
    }

    companion object {
        private const val MMKV_ID = "pixshaft_login_invite"
    }
}

/**
 * 持久化登录流程中用户校验通过的邀请码。
 *
 * 登录 OAuth 跳转外部浏览器或应用在 `Common.restart()` 后重启进程时，内存态会丢失；
 * 落盘到独立 MMKV 实例并附带 24 小时 TTL、`armed`（确实发起了登录/注册）以及 `previousUid`
 * （防已登录态打开「添加账号」又返回时误触发给旧账号兑换），确保邀请码只对真正完成的新登录生效。
 */
@Singleton
class PendingLoginInviteStore internal constructor(
    private val kv: InviteKeyValueStore,
    private val clock: () -> Long,
) {
    @Inject
    constructor() : this(
        kv = MmkvInviteKeyValueStore(),
        clock = System::currentTimeMillis,
    )

    fun save(
        code: String,
        plan: String,
        days: Int,
        previousUid: Long = 0L,
    ) {
        val normalized = normalizeLoginInviteCode(code) ?: return
        kv.putString(KEY_CODE, normalized)
        kv.putString(KEY_PLAN, plan.ifBlank { DEFAULT_PLAN })
        kv.putInt(KEY_DAYS, days.coerceAtLeast(1))
        kv.putString(KEY_ENTRY_TYPE, ENTRY_LOGIN)
        kv.putLong(KEY_SAVED_AT, clock())
        kv.putLong(KEY_PREVIOUS_UID, previousUid.coerceAtLeast(0L))
        kv.putBoolean(KEY_ARMED, false)
    }

    /** 用户真正点击「登录」或「注册」入口时调用，记录入口类型并激活待兑换状态。 */
    fun markLoginInitiated(entryType: String) {
        val current = peekValid() ?: return
        val normalizedEntry = if (entryType == ENTRY_SIGNUP) ENTRY_SIGNUP else ENTRY_LOGIN
        kv.putString(KEY_ENTRY_TYPE, normalizedEntry)
        kv.putLong(KEY_SAVED_AT, clock())
        kv.putBoolean(KEY_ARMED, true)
        // 保底回写规范化后的字段，避免旧版本部分缺键
        kv.putString(KEY_CODE, current.code)
    }

    /** 读取未过期的待用邀请码（供登录页展示横幅或编辑）。 */
    fun peekValid(): PendingLoginInvite? {
        val code = normalizeLoginInviteCode(kv.getString(KEY_CODE)) ?: return null
        val savedAt = kv.getLong(KEY_SAVED_AT, 0L)
        val now = clock()
        if (savedAt <= 0L || now - savedAt > TTL_MS || savedAt - now > CLOCK_SKEW_TOLERANCE_MS) {
            clear()
            return null
        }
        val plan = kv.getString(KEY_PLAN)?.takeIf { it.isNotBlank() } ?: DEFAULT_PLAN
        val days = kv.getInt(KEY_DAYS, DEFAULT_DAYS).coerceAtLeast(1)
        val entryType = kv.getString(KEY_ENTRY_TYPE)?.takeIf { it == ENTRY_SIGNUP } ?: ENTRY_LOGIN
        val previousUid = kv.getLong(KEY_PREVIOUS_UID, 0L).coerceAtLeast(0L)
        val armed = kv.getBoolean(KEY_ARMED, false)
        return PendingLoginInvite(
            code = code,
            plan = plan,
            days = days,
            entryType = entryType,
            savedAt = savedAt,
            previousUid = previousUid,
            armed = armed,
        )
    }

    /** 仅返回已激活且匹配新登录账号 [uid] 的待兑换邀请码。 */
    fun peekReadyFor(uid: Long): PendingLoginInvite? {
        if (uid <= 0L) return null
        val pending = peekValid() ?: return null
        if (!pending.armed) return null
        if (pending.previousUid > 0L && pending.previousUid == uid) return null
        return pending
    }

    fun clear() {
        kv.removeKeys(
            KEY_CODE,
            KEY_PLAN,
            KEY_DAYS,
            KEY_ENTRY_TYPE,
            KEY_SAVED_AT,
            KEY_PREVIOUS_UID,
            KEY_ARMED,
        )
    }

    companion object {
        const val ENTRY_LOGIN = "login"
        const val ENTRY_SIGNUP = "signup"
        const val DEFAULT_PLAN = "pro"
        const val DEFAULT_DAYS = 7

        private const val TTL_MS = 24L * 60L * 60L * 1000L
        private const val CLOCK_SKEW_TOLERANCE_MS = 10L * 60L * 1000L

        private const val KEY_CODE = "code"
        private const val KEY_PLAN = "plan"
        private const val KEY_DAYS = "days"
        private const val KEY_ENTRY_TYPE = "entry_type"
        private const val KEY_SAVED_AT = "saved_at"
        private const val KEY_PREVIOUS_UID = "previous_uid"
        private const val KEY_ARMED = "armed"

        /** 退出登录时清理尚未兑现的旧邀请码，避免前一个账号未联网时留下的码串到下一个账号。 */
        fun clearPersisted() {
            runCatching {
                MmkvInviteKeyValueStore().removeKeys(
                    KEY_CODE,
                    KEY_PLAN,
                    KEY_DAYS,
                    KEY_ENTRY_TYPE,
                    KEY_SAVED_AT,
                    KEY_PREVIOUS_UID,
                    KEY_ARMED,
                )
            }
        }
    }
}

private val INVITE_CODE_REGEX = Regex("^[A-Z0-9_-]{4,32}$")

/** 与服务端 `normalizeInviteCode` 一致的本地格式清理：去空白、转大写、校验字符集与长度。 */
fun normalizeLoginInviteCode(raw: String?): String? {
    if (raw == null || raw.length > 100) return null
    val cleaned = raw.trim().uppercase().replace(Regex("\\s+"), "")
    return cleaned.takeIf { INVITE_CODE_REGEX.matches(it) }
}

/** 展示用档位名，只认固定两档，避免未知字符串挤坏界面。 */
fun invitePlanDisplayLabel(plan: String?): String = when (plan?.lowercase()) {
    "max" -> "MAX"
    else -> "PRO"
}
