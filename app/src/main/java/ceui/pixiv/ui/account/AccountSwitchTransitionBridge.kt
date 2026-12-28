package ceui.pixiv.ui.account

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.annotation.ColorInt
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 账号切换跨 Activity 无缝 Shader 交接载荷。
 *
 * 由 [AccountSwitchV3Fragment] 离场段结束时写入 [AccountSwitchTransitionBridge]，
 * 在紧接着冷启/重建的 `MainActivity.onCreate` 中一次性消费并立即清空，保证离场幕布与入场绽放
 * 在头像、配色、旋转相位上逐像素衔接，且旋屏或异常重进不会重复播放。
 */
data class AccountSwitchHandoff(
    val targetUid: Long,
    val displayName: String,
    val handle: String,
    val switchingCaption: String,
    val isPremium: Boolean,
    val avatarBitmap: Bitmap?,
    @ColorInt val accentColor: Int,
    @ColorInt val textAccentColor: Int,
    @ColorInt val veilColor: Int,
    val isDark: Boolean,
    val shaderTimeSeconds: Float,
    val createdAtUptimeMs: Long,
)

/**
 * 账号切换两段式 Shader 动效的进程级一次性交接桥（由 Hilt 单例管理，零静态可变状态）。
 */
@Singleton
class AccountSwitchTransitionBridge @Inject constructor() {

    private val pending = AtomicReference<AccountSwitchHandoff?>(null)

    fun stage(handoff: AccountSwitchHandoff) {
        pending.set(handoff)
    }

    /**
     * 原子消费待播的入场绽放载荷；超过 [MAX_HANDOFF_AGE_MS] 的过期载荷直接丢弃，
     * 防止异常中止后在后续某次正常返回主页时误触转场。
     */
    @JvmOverloads
    fun consume(nowUptimeMs: Long = SystemClock.uptimeMillis()): AccountSwitchHandoff? {
        val handoff = pending.getAndSet(null) ?: return null
        val age = nowUptimeMs - handoff.createdAtUptimeMs
        return if (age in 0L..MAX_HANDOFF_AGE_MS) handoff else null
    }

    fun clear() {
        pending.set(null)
    }

    companion object {
        internal const val MAX_HANDOFF_AGE_MS: Long = 5_000L
    }
}
