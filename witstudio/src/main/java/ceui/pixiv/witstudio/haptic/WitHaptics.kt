package ceui.pixiv.witstudio.haptic

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi

/**
 * 统一「灵动轻脆」语义触感反馈引擎：
 *
 * 调校取向——**拒绝低频闷重（`THUD`）与长尾斜坡（`QUICK_RISE` 150ms / `QUICK_FALL` 100ms）**，
 * 全部基于 X 轴线性马达的超短高频原语（`TICK` ~5ms / `LOW_TICK` ~12ms / `CLICK` ~26ms）
 * 塑造零拖尾、颗粒分明、节奏灵动的手感层次。
 *
 * 工程原则：
 * 1. 绝不绕过系统「触感反馈」总开关：`performHapticFeedback` 原生受系统开关约束；
 *    `VibrationEffect.Composition` 在 API 33+ 走 `VibrationAttributes.USAGE_TOUCH`
 *    （走硬件低延迟 Touch 通道，并自动跟随系统触感总开关与强度滑块），API 31-32 显式校验
 *    `Settings.System.HAPTIC_FEEDBACK_ENABLED`。
 * 2. 双段韵律由 `view.postDelayed` 控时（避开 HyperOS / MIUI HAL 吞 composition delay），
 *    并结合 `Vibrator.getPrimitiveDurations` 与 HAL 起停底噪保证第一拍完整播完再进静默间隙，
 *    彻底杜绝第二拍把第一拍 `cancelled_superseded` 截断粘连。
 * 3. 所有 Vibrator 调用均做异常隔离，OEM 权限/HAL 异常自动平滑降级到 `performHapticFeedback`。
 */
public object WitHaptics {

    /** 语义触感通道：由应用内「触感反馈」设置统一门控，默认全开。 */
    public enum class Channel {
        CONTROLS,
        GESTURES,
        CONTENT_SETTLED,
        OUTCOMES,
        SCROLL_EDGE,
        PRESS,
    }

    @Volatile
    private var controlsEnabled: Boolean = true

    @Volatile
    private var gesturesEnabled: Boolean = true

    @Volatile
    private var contentSettledEnabled: Boolean = true

    @Volatile
    private var outcomesEnabled: Boolean = true

    @Volatile
    private var scrollEdgeEnabled: Boolean = true

    @Volatile
    private var pressEnabled: Boolean = true

    /** 双段触感的序号（仅主线程读写）：新的一段起播后，上一段还没落下的第二拍作废。 */
    private var rhythmSerial: Int = 0

    @JvmStatic
    public fun isChannelEnabled(channel: Channel): Boolean = when (channel) {
        Channel.CONTROLS -> controlsEnabled
        Channel.GESTURES -> gesturesEnabled
        Channel.CONTENT_SETTLED -> contentSettledEnabled
        Channel.OUTCOMES -> outcomesEnabled
        Channel.SCROLL_EDGE -> scrollEdgeEnabled
        Channel.PRESS -> pressEnabled
    }

    @JvmStatic
    public fun configure(
        controls: Boolean = controlsEnabled,
        gestures: Boolean = gesturesEnabled,
        contentSettled: Boolean = contentSettledEnabled,
        outcomes: Boolean = outcomesEnabled,
        scrollEdge: Boolean = scrollEdgeEnabled,
        press: Boolean = pressEnabled,
    ) {
        controlsEnabled = controls
        gesturesEnabled = gestures
        contentSettledEnabled = contentSettled
        outcomesEnabled = outcomes
        scrollEdgeEnabled = scrollEdge
        pressEnabled = press
    }

    private fun canPlay(view: View, channel: Channel): Boolean =
        view.isHapticFeedbackEnabled && isChannelEnabled(channel)

    /** 极细机械微刻度：滑块表冠步进、时间轴跨帧、液态玻璃菜单/底栏横扫、重选当前项。 */
    @JvmStatic
    public fun tick(view: View) {
        if (!canPlay(view, Channel.CONTROLS)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.26f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.22f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 清脆玻璃微动：Tab 切换、分段胶囊、筛选条选择、预设切换、把手吸附归位。 */
    @JvmStatic
    public fun selection(view: View) {
        if (!canPlay(view, Channel.CONTROLS)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.40f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.38f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 精准单粒磁吸卡扣：滤镜双极滑块穿过 0 点，比普通刻度更清亮一档、绝无重影。 */
    @JvmStatic
    public fun snapCenter(view: View) {
        if (!canPlay(view, Channel.CONTROLS)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.52f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.40f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 干脆不对称物理开关：开启清脆落锁（CLICK 0.45），关闭轻柔短收（LOW_TICK 0.30），零拖尾。 */
    @JvmStatic
    public fun toggle(view: View, on: Boolean) {
        if (!canPlay(view, Channel.CONTROLS)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (on) {
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.45f)) return
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.48f)) return
            } else {
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.30f)) return
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.24f)) return
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            view.performHapticFeedback(
                if (on) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF,
            )
            return
        }
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /**
     * 越槛灵动轻扣：下拉刷新拉过松手线、大图下拉跨过退出线、侧栏拖过半程。
     * 轻巧紧致的双短珠（`LOW_TICK 0.26` → `TICK 0.50`），清脆利落。
     */
    @JvmStatic
    public fun thresholdActivate(view: View) {
        if (!canPlay(view, Channel.GESTURES)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    firstScale = 0.26f,
                    silenceGapMs = 20L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.50f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.50f)) return
        }
        val flag = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                HapticFeedbackConstants.GESTURE_START
            else -> HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 退回轻声解扣：越槛后又推回安全区，短促极轻，与 [thresholdActivate] 形成明显反差。 */
    @JvmStatic
    public fun thresholdDeactivate(view: View) {
        if (!canPlay(view, Channel.GESTURES)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.24f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.20f)) return
        }
        val flag = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                HapticFeedbackConstants.GESTURE_END
            else -> HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /**
     * 轻盈弹性边界轻碰：列表按速度动态撞边、液态玻璃墙压撞墙、阅读器首尾页、滑块/缩放端停。
     * 高动量时追加一粒微弱回弹余波，呈现出轻快微弹而非闷重撞击的手感。
     */
    @JvmStatic
    @JvmOverloads
    public fun softBump(
        view: View,
        intensity: Float = 0.30f,
        channel: Channel = Channel.CONTROLS,
    ) {
        if (!canPlay(view, channel)) return
        val clamped = intensity.coerceIn(0.15f, 0.50f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (clamped >= ELASTIC_REBOUND_THRESHOLD && playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    firstScale = clamped,
                    silenceGapMs = 34L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    secondScale = 0.18f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, clamped)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, clamped * 0.85f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 轻盈腾空弹起：回顶悬浮钮出发、多图收起回顶——两粒由轻到亮的短促上扬珠。 */
    @JvmStatic
    public fun springLift(view: View) {
        if (!canPlay(view, Channel.CONTROLS)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    firstScale = 0.28f,
                    silenceGapMs = 38L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.46f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f)) return
        }
        selection(view)
    }

    /** 清亮愉悦确认：批量入队、保存成功、书签打标——干净利落的上升双连珠。 */
    @JvmStatic
    public fun confirm(view: View) {
        if (!canPlay(view, Channel.OUTCOMES)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    firstScale = 0.30f,
                    silenceGapMs = 48L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.52f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.48f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 轻短克制拦截：两粒递增变轻的短珠，绝不死沉嗡嗡连震。 */
    @JvmStatic
    public fun reject(view: View) {
        if (!canPlay(view, Channel.OUTCOMES)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    firstScale = 0.36f,
                    silenceGapMs = 52L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    secondScale = 0.22f,
                )
            ) {
                return
            }
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 长按触发：受「控件与导航」开关与系统触感开关约束。 */
    @JvmStatic
    public fun longPress(view: View) {
        if (!canPlay(view, Channel.CONTROLS)) return
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    /**
     * 拦截 Android `View.performLongClick()` 在 `onLongClick` 返回 `true` 后的默认 `LONG_PRESS` 振动：
     * 当「控件与导航」关闭时临时关掉 `isHapticFeedbackEnabled` 并在下一帧恢复，避免影响同一 View 的短按触感。
     */
    @JvmStatic
    public fun prepareLongClick(view: View) {
        if (!isChannelEnabled(Channel.CONTROLS) && view.isHapticFeedbackEnabled) {
            view.isHapticFeedbackEnabled = false
            view.post { view.isHapticFeedbackEnabled = true }
        }
    }

    /** 水滴破壳轻弹：液态玻璃菜单、子菜单展开。 */
    @JvmStatic
    public fun contextOpen(view: View) {
        if (!canPlay(view, Channel.CONTROLS)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.38f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.36f)) return
        }
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    /**
     * 内容就绪的「类 MacBook 触控板轻按回弹」两段触感（参考 ChatGPT 手机版流式回答收尾瞬间）：
     * 用于插画一级/二级详情页的高清原图加载落地、合焦呈现的刹那。
     *
     * 模拟 MacBook 触控板一次轻盈克制的「按下 → 弹起」机械回弹（零拖尾、零低频闷震）：
     * 1. 第一段（轻实按下）：`CLICK(0.46)`（~26ms 轻脆下压「咔」）；
     * 2. 舒展回弹间隙：叠入第一拍硬件时长与 HAL 起停窗口后留 `~72ms` 净空隙（Pixel 8 两拍起点相隔约 `140ms`）；
     * 3. 第二段（极轻回弹）：`TICK(0.28)`（~5ms 轻到刚好可感知的回弹「哒」），不支持 `TICK` 时退 `CLICK(0.24)`。
     *
     * @param stillActive 第二拍触发前的活性校验（校验当前 Fragment 仍在前台当前页），
     *        若在间隙内用户刚好滑走则静默中止，绝不跨页串震。
     */
    @JvmStatic
    @JvmOverloads
    public fun contentSettled(view: View, stillActive: (() -> Boolean)? = null) {
        if (!canPlay(view, Channel.CONTENT_SETTLED)) return
        if (stillActive != null && !stillActive()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    firstScale = 0.46f,
                    silenceGapMs = 72L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.28f,
                    stillActive = stillActive,
                )
            ) {
                return
            }
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    firstScale = 0.46f,
                    silenceGapMs = 72L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    secondScale = 0.24f,
                    stillActive = stillActive,
                )
            ) {
                return
            }
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    firstScale = 0.50f,
                    silenceGapMs = 92L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.26f,
                    stillActive = stillActive,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.44f)) return
        }
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        view.postDelayed({
            if (!view.isAttachedToWindow || !canPlay(view, Channel.CONTENT_SETTLED)) return@postDelayed
            if (stillActive != null && !stillActive()) return@postDelayed
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }, 140L)
    }

    /**
     * 收藏 / 关注按钮的「按下 → 松手」两段触感，与 [contentSettled] 同一套路，间隙更舒展：
     * 第一拍 `CLICK` 是按下的「咔」，隔 `110ms` 净空隙（Pixel 8 两拍起点相隔约 `178ms`）后，第二拍 `TICK` 是松手的「哒」，一重一轻。
     *
     * - [on] 为 true（收藏 / 关注）：`0.80 → 0.34`，手指主动按下，第一拍明显比内容落地更重；
     * - [on] 为 false（取消收藏 / 取关）：`0.36 → 0.22`，同一颗键轻按一下，比内容落地更轻一档。
     *
     * 不用 `THUD`：它在 Pixel 8 上长达 300ms，第二拍必然把它拦腰截断，两段会糊成一团。
     */
    @JvmStatic
    public fun pressRelease(view: View, on: Boolean) {
        if (!canPlay(view, Channel.PRESS)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isSystemHapticEnabled(view.context)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val press = if (on) 0.80f else 0.36f
            val release = if (on) 0.34f else 0.22f
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    firstScale = press,
                    silenceGapMs = 110L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = release,
                )
            ) {
                return
            }
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    firstScale = press,
                    silenceGapMs = 110L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
                    secondScale = release * 0.85f,
                )
            ) {
                return
            }
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    firstScale = press,
                    silenceGapMs = 130L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = release,
                )
            ) {
                return
            }
        }
        val serial = ++rhythmSerial
        view.performHapticFeedback(
            if (on) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.CONTEXT_CLICK,
        )
        view.postDelayed({
            if (serial != rhythmSerial) return@postDelayed
            if (!view.isAttachedToWindow || !canPlay(view, Channel.PRESS)) return@postDelayed
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }, 178L)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun playPrimitive(view: View, primitiveId: Int, scale: Float): Boolean {
        val vibrator = readyVibrator(view) ?: return false
        return runCatching {
            if (!vibrator.areAllPrimitivesSupported(primitiveId)) return@runCatching false
            vibrateOnePrimitive(vibrator, primitiveId, scale)
            true
        }.getOrDefault(false)
    }

    /**
     * 双段轻韵律：确认两颗原语都受硬件支持后立即播第一拍，并通过 `view.postDelayed` 精确控时播第二拍
     * （避开 HyperOS / MIUI HAL 吞掉 composition delay 的问题）。
     *
     * 调度延迟 = `max(第一拍硬件上报时长 + HAL 起停底噪, 最小起停窗口) + silenceGapMs`，确保任何机型上
     * 第一拍都完整 `finished` 后再隔出清晰的 [silenceGapMs] 静默空隙，绝不出现 `cancelled_superseded`。
     * 间隙内又起了新的一段（如连点收藏）时，旧的第二拍作废，不会去截断新的第一拍。
     */
    @RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun playRhythm(
        view: View,
        firstPrimitive: Int,
        firstScale: Float,
        silenceGapMs: Long,
        secondPrimitive: Int,
        secondScale: Float,
        stillActive: (() -> Boolean)? = null,
    ): Boolean {
        val vibrator = readyVibrator(view) ?: return false
        return runCatching {
            if (!vibrator.areAllPrimitivesSupported(firstPrimitive, secondPrimitive)) {
                return@runCatching false
            }
            val firstDurationMs = runCatching {
                vibrator.getPrimitiveDurations(firstPrimitive).firstOrNull()?.toLong() ?: 0L
            }.getOrDefault(0L)
            val delayMs = maxOf(firstDurationMs + HAL_OVERHEAD_MS, MIN_FIRST_BEAT_WINDOW_MS) + silenceGapMs
            val serial = ++rhythmSerial
            vibrateOnePrimitive(vibrator, firstPrimitive, firstScale)
            view.postDelayed({
                if (serial != rhythmSerial) return@postDelayed
                if (!view.isAttachedToWindow || !view.isHapticFeedbackEnabled) return@postDelayed
                if (stillActive != null && !stillActive()) return@postDelayed
                runCatching {
                    vibrateOnePrimitive(vibrator, secondPrimitive, secondScale)
                }
            }, delayMs)
            true
        }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun readyVibrator(view: View): Vibrator? {
        val context = view.context ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isSystemHapticEnabled(context)) {
            return null
        }
        val vibrator = obtainVibrator(context) ?: return null
        return if (runCatching { vibrator.hasVibrator() }.getOrDefault(false)) vibrator else null
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun vibrateOnePrimitive(vibrator: Vibrator, primitiveId: Int, scale: Float) {
        val effect = VibrationEffect.startComposition()
            .addPrimitive(primitiveId, scale.coerceIn(0.05f, 1f))
            .compose()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_TOUCH)
                .build()
            vibrator.vibrate(effect, attrs)
        } else {
            vibrator.vibrate(effect)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun obtainVibrator(context: Context): Vibrator? = runCatching {
        val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        manager?.defaultVibrator
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun isSystemHapticEnabled(context: Context): Boolean = runCatching {
        Settings.System.getInt(
            context.contentResolver,
            Settings.System.HAPTIC_FEEDBACK_ENABLED,
            1,
        ) != 0
    }.getOrDefault(true)

    private const val ELASTIC_REBOUND_THRESHOLD: Float = 0.36f
    private const val HAL_OVERHEAD_MS: Long = 38L
    private const val MIN_FIRST_BEAT_WINDOW_MS: Long = 44L
}
