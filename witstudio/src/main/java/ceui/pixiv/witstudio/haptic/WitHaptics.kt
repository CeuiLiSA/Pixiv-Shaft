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
 * 调校取向——**拒绝低频闷重（绝不使用沉重的 `PRIMITIVE_THUD` 或高幅大震）**，以 X 轴线性马达的
 * 高频清脆原语（`TICK` / `LOW_TICK` / `QUICK_RISE` / `QUICK_FALL`）在轻盈甜区（`0.15..0.50`）
 * 塑造「水珠轻弹、瑞士表冠、弹簧微扣、方向上扬与轻落」的呼吸感与灵动层次。
 *
 * 工程原则：
 * 1. 绝不绕过系统「触感反馈」总开关：`performHapticFeedback` 原生受系统开关约束；
 *    `VibrationEffect.Composition` 在 API 33+ 走 `VibrationAttributes.USAGE_TOUCH`
 *    （走硬件低延迟 Touch 通道，并自动跟随系统触感总开关与强度滑块），API 31-32 显式校验
 *    `Settings.System.HAPTIC_FEEDBACK_ENABLED`。
 * 2. 双拍灵动韵律的间隙由 `view.postDelayed` 控时，不写进 composition pause 参数，
 *    100% 避开 HyperOS / MIUI HAL 吞掉 composition 内部停顿的硬件坑。
 * 3. 所有 Vibrator 调用均做异常隔离，OEM 权限/HAL 异常自动平滑降级到 `performHapticFeedback`。
 */
public object WitHaptics {

    /** 极细机械微刻度：滑块表冠步进、时间轴跨帧、液态玻璃菜单/底栏横扫、重选当前项。 */
    @JvmStatic
    public fun tick(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.26f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.20f)) return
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
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.38f)) return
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
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.48f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.36f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 方向感不对称开关：开启轻弹上扬（QUICK_RISE），关闭轻柔滑落（QUICK_FALL）。 */
    @JvmStatic
    public fun toggle(view: View, on: Boolean) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (on) {
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.38f)) return
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.44f)) return
            } else {
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, 0.26f)) return
                if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.24f)) return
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
     * 以「极轻前奏 + 36ms 清脆落扣」模拟拉过弹簧张力的“滴-嗒”感，轻快利落不死沉。
     */
    @JvmStatic
    public fun thresholdActivate(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    firstScale = 0.22f,
                    gapMs = 36L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.46f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.42f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.46f)) return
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

    /** 退回轻声解扣：越槛后又推回安全区，轻柔向下泄力，与 [thresholdActivate] 形成松紧反差。 */
    @JvmStatic
    public fun thresholdDeactivate(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, 0.24f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.20f)) return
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
     *
     * 坚决摒弃沉闷的 `THUD`，改用高频清脆微粒随 [intensity] 动态调幅；当动量较高
     * （`intensity >= 0.36f`，如快速甩列表到顶或用力拉液态玻璃撞墙）时，34ms 后追加一粒
     * `0.15f` 的微弱回弹余波，呈现出橡皮球轻碰微弹的灵动手感。
     */
    @JvmStatic
    @JvmOverloads
    public fun softBump(view: View, intensity: Float = 0.30f) {
        if (!view.isHapticFeedbackEnabled) return
        val clamped = intensity.coerceIn(0.15f, 0.50f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (clamped >= ELASTIC_REBOUND_THRESHOLD && playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    firstScale = clamped,
                    gapMs = 34L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    secondScale = 0.15f,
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

    /** 轻盈腾空弹起：回顶悬浮钮出发、多图收起回顶——先轻升起势，42ms 后细珠轻落收尾。 */
    @JvmStatic
    public fun springLift(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                    firstScale = 0.34f,
                    gapMs = 42L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.22f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.36f)) return
        }
        selection(view)
    }

    /** 清亮愉悦确认：批量入队、保存成功、书签打标——由轻到亮的上升双连珠，灵动清脆。 */
    @JvmStatic
    public fun confirm(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    firstScale = 0.24f,
                    gapMs = 52L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
                    secondScale = 0.46f,
                )
            ) {
                return
            }
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.46f)) return
        }
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(flag)
    }

    /** 轻短克制拦截：两粒递增变轻的回落微珠，拒绝死沉嗡嗡连震。 */
    @JvmStatic
    public fun reject(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playRhythm(
                    view = view,
                    firstPrimitive = VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                    firstScale = 0.34f,
                    gapMs = 45L,
                    secondPrimitive = VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                    secondScale = 0.20f,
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

    /** 水滴破壳轻弹：液态玻璃菜单、子菜单展开。 */
    @JvmStatic
    public fun contextOpen(view: View) {
        if (!view.isHapticFeedbackEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.32f)) return
            if (playPrimitive(view, VibrationEffect.Composition.PRIMITIVE_TICK, 0.32f)) return
        }
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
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
     * 双拍轻韵律：确认两颗原语都受硬件支持后，立即播第一拍，并通过 `view.postDelayed` 精确
     * 控时播第二拍（避开 HyperOS / MIUI HAL 吞掉 composition delay 的问题）。
     */
    @RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun playRhythm(
        view: View,
        firstPrimitive: Int,
        firstScale: Float,
        gapMs: Long,
        secondPrimitive: Int,
        secondScale: Float,
    ): Boolean {
        val vibrator = readyVibrator(view) ?: return false
        return runCatching {
            if (!vibrator.areAllPrimitivesSupported(firstPrimitive, secondPrimitive)) {
                return@runCatching false
            }
            vibrateOnePrimitive(vibrator, firstPrimitive, firstScale)
            view.postDelayed({
                if (!view.isAttachedToWindow || !view.isHapticFeedbackEnabled) return@postDelayed
                runCatching {
                    vibrateOnePrimitive(vibrator, secondPrimitive, secondScale)
                }
            }, gapMs)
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
}
