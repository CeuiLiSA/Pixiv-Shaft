package ceui.pixiv.ui.folder

import ceui.pixiv.db.folder.FolderMaterial
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * React Bits `Folder` 拟物化几何、配色、姿态与弹簧物理纯 Kotlin 内核。
 *
 * 刻意不依赖 Android View/Context，便于在 JVM 单元测试中直接验证：
 * - 有机贝塞尔标签肩部几何（224×176 基准比例）
 * - 三种材质（Solid / Glass / Matte）与对比度自适应标签文字色
 * - 休息 / 偷看 / 扇形展开三态插片姿态与袋底限位（防穿底）
 * - `1/240s` 固定步长半隐式欧拉弹簧求解、前盖延迟闭合与 0° 回弹阻尼
 */
data class FolderColorPreset(
    val hex: String,
    val labelResKey: String,
)

object FolderColorPresets {
    /** 第 0 项空串表示跟随当前应用主题色；其余 8 色兼顾浅/深色背景与拟物质感。 */
    val ALL: List<FolderColorPreset> = listOf(
        FolderColorPreset("", "theme"),
        FolderColorPreset("#5227FF", "violet"),
        FolderColorPreset("#3B82F6", "cobalt"),
        FolderColorPreset("#0EA5E9", "sky"),
        FolderColorPreset("#10B981", "emerald"),
        FolderColorPreset("#F59E0B", "amber"),
        FolderColorPreset("#F43F5E", "rose"),
        FolderColorPreset("#A855F7", "orchid"),
        FolderColorPreset("#64748B", "slate"),
    )

    fun parseHexOrNull(hex: String?): Int? {
        val raw = hex?.trim().orEmpty()
        if (raw.length != 7 || raw[0] != '#') return null
        val rgb = raw.substring(1).toIntOrNull(16) ?: return null
        return (0xFF shl 24) or (rgb and 0x00FFFFFF)
    }
}

/** 从文件夹基色派生的全部拟物表面色值（纯 ARGB 位运算，JVM 单测零依赖）。 */
data class FolderColorPalette(
    val baseColor: Int,
    val insideTop: Int,
    val insideBottom: Int,
    val frontTop: Int,
    val frontBottom: Int,
    val frontMatte: Int,
    val glassFillTop: Int,
    val glassFillBottom: Int,
    val glassRimStroke: Int,
    val solidTopHighlight: Int,
    val solidBorderStroke: Int,
    val tabInkColor: Int,
    val pocketShadowColor: Int,
    val contactShadowColor: Int,
) {
    companion object {
        private const val PURE_BLACK = 0xFF000000.toInt()
        private const val PURE_WHITE = 0xFFFFFFFF.toInt()

        fun derive(baseColor: Int, isDarkSurface: Boolean): FolderColorPalette {
            val opaque = baseColor or (0xFF shl 24)
            val insideTop = mixRgb(opaque, PURE_BLACK, 0.10f)
            val insideBottom = mixRgb(opaque, PURE_BLACK, 0.24f)
            val frontTop = mixRgb(opaque, PURE_WHITE, 0.13f)
            val frontBottom = mixRgb(opaque, PURE_BLACK, 0.08f)
            val frontMatte = mixRgb(opaque, PURE_BLACK, 0.03f)

            val glassTop = withAlpha(mixRgb(opaque, PURE_WHITE, 0.24f), if (isDarkSurface) 0.56f else 0.62f)
            val glassBottom = withAlpha(mixRgb(opaque, PURE_BLACK, 0.06f), if (isDarkSurface) 0.66f else 0.72f)
            val glassRim = withAlpha(PURE_WHITE, if (isDarkSurface) 0.44f else 0.66f)
            val solidHighlight = withAlpha(PURE_WHITE, if (isDarkSurface) 0.34f else 0.48f)
            val solidBorder = withAlpha(
                if (isDarkSurface) PURE_WHITE else PURE_BLACK,
                if (isDarkSurface) 0.14f else 0.10f,
            )

            // 标签文字直接按真实 WCAG 2.1 对比度二选一（纯白 vs 纯黑），数学上对全部 24-bit RGB 恒保证 >= sqrt(21) ≈ 4.58:1。
            val lightInk = PURE_WHITE
            val darkInk = PURE_BLACK
            val tabInk = if (contrastRatio(darkInk, insideTop) >= contrastRatio(lightInk, insideTop)) {
                darkInk
            } else {
                lightInk
            }

            return FolderColorPalette(
                baseColor = opaque,
                insideTop = insideTop,
                insideBottom = insideBottom,
                frontTop = frontTop,
                frontBottom = frontBottom,
                frontMatte = frontMatte,
                glassFillTop = glassTop,
                glassFillBottom = glassBottom,
                glassRimStroke = glassRim,
                solidTopHighlight = solidHighlight,
                solidBorderStroke = solidBorder,
                tabInkColor = tabInk,
                pocketShadowColor = withAlpha(PURE_BLACK, 0.28f),
                contactShadowColor = withAlpha(PURE_BLACK, if (isDarkSurface) 0.48f else 0.24f),
            )
        }

        fun mixRgb(a: Int, b: Int, t: Float): Int {
            val f = t.coerceIn(0f, 1f)
            val inv = 1f - f
            val ar = (a ushr 16) and 0xFF
            val ag = (a ushr 8) and 0xFF
            val ab = a and 0xFF
            val br = (b ushr 16) and 0xFF
            val bg = (b ushr 8) and 0xFF
            val bb = b and 0xFF
            val r = (ar * inv + br * f + 0.5f).toInt().coerceIn(0, 255)
            val g = (ag * inv + bg * f + 0.5f).toInt().coerceIn(0, 255)
            val bl = (ab * inv + bb * f + 0.5f).toInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }

        fun withAlpha(argb: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            return (a shl 24) or (argb and 0x00FFFFFF)
        }

        /** WCAG 2.1 sRGB 相对亮度（0.0 = 纯黑，1.0 = 纯白）。 */
        fun relativeLuminance(argb: Int): Double {
            fun linear(channel: Int): Double {
                val c = channel / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            val r = linear((argb ushr 16) and 0xFF)
            val g = linear((argb ushr 8) and 0xFF)
            val b = linear(argb and 0xFF)
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
            val l1 = relativeLuminance(fgArgb)
            val l2 = relativeLuminance(bgArgb)
            val hi = max(l1, l2)
            val lo = min(l1, l2)
            return (hi + 0.05) / (lo + 0.05)
        }
    }
}

/** React Bits 224×176 + 20px 顶部有机标签的比例几何。 */
data class FolderGeometry(
    val left: Float,
    val top: Float,
    val bodyW: Float,
    val bodyH: Float,
    val tabH: Float,
    val cornerR: Float,
    val shoulder: Float,
    val tabX: Float,
    val tabW: Float,
    val frontTopY: Float,
    val frontH: Float,
    val docW: Float,
    val docH: Float,
    val perspectiveDepth: Float,
) {
    val right: Float get() = left + bodyW
    val bodyTopY: Float get() = top + tabH
    val bottomY: Float get() = top + tabH + bodyH
    val centerX: Float get() = left + bodyW * 0.5f

    companion object {
        const val BASE_WIDTH = 224f
        const val BASE_HEIGHT = 176f
        const val BASE_TAB_HEIGHT = 20f
        const val BASE_TOTAL_HEIGHT = BASE_HEIGHT + BASE_TAB_HEIGHT

        /** 按给定文件夹绘制区域计算全部几何参数。 */
        fun compute(
            left: Float,
            top: Float,
            width: Float,
            preferredTabTextWidth: Float = 0f,
        ): FolderGeometry {
            val safeW = width.coerceAtLeast(1f)
            val scale = safeW / BASE_WIDTH
            val bodyH = BASE_HEIGHT * scale
            val tabH = BASE_TAB_HEIGHT * scale
            val cornerR = 12f * scale
            val shoulder = tabH * 0.75f
            val tabX = left + cornerR * 0.45f
            val minTabW = safeW * 0.34f
            val maxTabW = safeW * 0.62f
            val desiredTabW = preferredTabTextWidth + shoulder * 2.2f + 16f * scale
            val tabW = desiredTabW.coerceIn(minTabW, maxTabW)
            val frontTopY = top + tabH + bodyH * 0.28f
            val frontH = bodyH * 0.72f
            val docW = safeW * 0.52f
            val docH = docW * 1.18f
            val perspective = max(safeW, bodyH) * 5f
            return FolderGeometry(
                left = left,
                top = top,
                bodyW = safeW,
                bodyH = bodyH,
                tabH = tabH,
                cornerR = cornerR,
                shoulder = shoulder,
                tabX = tabX,
                tabW = tabW,
                frontTopY = frontTopY,
                frontH = frontH,
                docW = docW,
                docH = docH,
                perspectiveDepth = perspective,
            )
        }
    }
}

/** 单张卡片相对文件夹口袋中心的目标姿态。 */
data class FolderCardPose(
    val x: Float = 0f,
    val y: Float = 0f,
    val rotationDeg: Float = 0f,
    val scale: Float = 1f,
)

/** 前盖 3D 翻折时的动态受光参数（直接对应 React Bits `facing = sin*0.5 + cos*0.86`）。 */
data class FlapLighting(
    val glintAlpha: Float,
    val dimAlpha: Float,
)

enum class FolderVisualState {
    REST,
    PEEK,
    OPEN,
}

object FolderPoseMath {
    const val ANGLE_REST = 0f
    const val ANGLE_PEEK = -15f
    const val ANGLE_OPEN = -64f

    // React Bits FLAP_REST 基准偏移：轻微错落叠放于文件夹口袋内
    private val REST_OFFSETS_X = floatArrayOf(0.15f, -0.16f, 0.0f, 0.23f, -0.23f)
    private val REST_OFFSETS_Y = floatArrayOf(0.00f, 0.04f, 0.08f, 0.06f, 0.07f)
    private val REST_ROTATIONS = floatArrayOf(3.0f, -3.5f, 0.5f, 5.0f, -5.5f)

    // React Bits OPEN 扇形微扰数组
    private val SPREAD_TURN = floatArrayOf(4f, -5f, 3f, -6f, 5f, -3f)
    private val SPREAD_DROP = floatArrayOf(0.03f, -0.04f, 0.05f, -0.02f, 0.04f, -0.05f)

    fun targetFlapAngle(state: FolderVisualState): Float = when (state) {
        FolderVisualState.REST -> ANGLE_REST
        FolderVisualState.PEEK -> ANGLE_PEEK
        FolderVisualState.OPEN -> ANGLE_OPEN
    }

    /** 计算前盖在 [angleDeg] 倾角下的高光 glint 与暗面 dim 强度。 */
    fun computeFlapLighting(angleDeg: Float): FlapLighting {
        val rad = angleDeg * (PI / 180.0)
        val facing = (sin(rad) * 0.5 + cos(rad) * 0.86).toFloat()
        val light = facing / 0.86f
        val glint = ((light - 1f) * 0.9f).coerceIn(0f, 0.18f)
        val dim = ((1f - light) * 0.22f).coerceIn(0f, 0.50f)
        return FlapLighting(glintAlpha = glint, dimAlpha = dim)
    }

    /**
     * 计算第 [index] 张卡片（共 [count] 张，1..5）在 [state] 下的目标姿态。
     * 所有坐标均为相对口袋基准锚点 `(centerX, restBaselineY)` 的像素偏移。
     */
    fun targetCardPose(
        index: Int,
        count: Int,
        state: FolderVisualState,
        geometry: FolderGeometry,
    ): FolderCardPose {
        val clampedIdx = index.coerceIn(0, REST_OFFSETS_X.lastIndex)
        val n = count.coerceIn(1, REST_OFFSETS_X.size)
        val bodyW = geometry.bodyW
        val bodyH = geometry.bodyH

        val restX = REST_OFFSETS_X[clampedIdx] * bodyW
        val restY = REST_OFFSETS_Y[clampedIdx] * bodyH
        val restRot = REST_ROTATIONS[clampedIdx]

        return when (state) {
            FolderVisualState.REST -> FolderCardPose(
                x = restX,
                y = clampPocketY(restY, geometry),
                rotationDeg = restRot,
                scale = 0.94f,
            )

            FolderVisualState.PEEK -> FolderCardPose(
                x = restX * 1.28f,
                y = clampPocketY(restY - bodyH * 0.12f, geometry),
                rotationDeg = restRot * 1.55f,
                scale = 1.0f,
            )

            FolderVisualState.OPEN -> {
                val u = if (n == 1) 0f else (clampedIdx.toFloat() / (n - 1).toFloat()) * 2f - 1f
                val spreadSpan = when (n) {
                    1 -> 0f
                    2 -> bodyW * 0.34f
                    3 -> bodyW * 0.39f
                    else -> bodyW * 0.42f
                }
                val arcDrop = (u * u) * bodyH * 0.10f
                val dropJitter = SPREAD_DROP[clampedIdx % SPREAD_DROP.size] * bodyH
                val turnJitter = SPREAD_TURN[clampedIdx % SPREAD_TURN.size]
                val fanAngle = u * (if (n <= 2) 11f else 17f) + turnJitter * 0.55f
                FolderCardPose(
                    x = u * spreadSpan,
                    y = -bodyH * 0.48f + arcDrop + dropJitter,
                    rotationDeg = fanAngle,
                    scale = 1.05f,
                )
            }
        }
    }

    /** 防止卡片在休息/偷看态从文件夹底边漏出。 */
    fun clampPocketY(y: Float, geometry: FolderGeometry): Float {
        val maxY = geometry.bodyH * 0.14f
        return min(y, maxY)
    }
}

/** 单自由度半隐式欧拉弹簧状态。 */
class ScalarSpring(
    var value: Float = 0f,
    var velocity: Float = 0f,
    var target: Float = 0f,
) {
    fun snap(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    fun step(dt: Float, omega: Float, zeta: Float) {
        val force = -omega * omega * (value - target) - 2f * zeta * omega * velocity
        velocity += force * dt
        value += velocity * dt
    }

    fun isSettled(posEps: Float = 0.05f, velEps: Float = 0.2f): Boolean =
        abs(value - target) <= posEps && abs(velocity) <= velEps
}

/** 驱动单张卡片 X / Y / Rotation / Scale 的 4 通道弹簧组。 */
class CardSpringGroup {
    val x = ScalarSpring()
    val y = ScalarSpring()
    val rot = ScalarSpring()
    val scale = ScalarSpring(value = 1f, target = 1f)
    var delayRemaining: Float = 0f

    fun snap(pose: FolderCardPose) {
        x.snap(pose.x)
        y.snap(pose.y)
        rot.snap(pose.rotationDeg)
        scale.snap(pose.scale)
        delayRemaining = 0f
    }

    fun setTarget(pose: FolderCardPose, delaySeconds: Float = 0f) {
        x.target = pose.x
        y.target = pose.y
        rot.target = pose.rotationDeg
        scale.target = pose.scale
        delayRemaining = delaySeconds.coerceAtLeast(0f)
    }

    fun step(dt: Float, omega: Float, zeta: Float, clampFloorY: Float?) {
        if (delayRemaining > 0f) {
            delayRemaining = (delayRemaining - dt).coerceAtLeast(0f)
            return
        }
        x.step(dt, omega, zeta)
        y.step(dt, omega, zeta)
        rot.step(dt, omega, zeta)
        scale.step(dt, omega, zeta)
        if (clampFloorY != null && y.value > clampFloorY) {
            y.value = clampFloorY
            if (y.velocity > 0f) y.velocity = 0f
        }
    }

    fun isSettled(): Boolean =
        delayRemaining <= 0f &&
            x.isSettled(0.08f, 0.3f) &&
            y.isSettled(0.08f, 0.3f) &&
            rot.isSettled(0.04f, 0.2f) &&
            scale.isSettled(0.002f, 0.01f)
}

/**
 * 文件夹整机弹簧物理引擎（前盖 3D 翻折 + 最多 5 张卡片 + 按压弹性缩放）。
 *
 * 复刻 React Bits 的关键手感细节：
 * 1. `1/240s` 固定物理子步，任意刷新率（60/90/120Hz）表现逐帧一致；
 * 2. 闭合时前盖比卡片延迟 `0.055 + 0.025 * count` 秒，先让卡片缩回口袋再「咔嗒」盖上；
 * 3. 前盖回到 `0°` 闭合面时按 `restitution = 0.20 + 0.35 * bounce` 轻弹回正，拒绝硬撞停死。
 */
class FolderSpringEngine(
    val bounce: Float = 0.26f,
    maxCards: Int = 5,
) {
    val flapAngle = ScalarSpring()
    val pressScale = ScalarSpring(value = 1f, target = 1f)
    val cards: Array<CardSpringGroup> = Array(maxCards) { CardSpringGroup() }

    private var flapDelayRemaining: Float = 0f
    private var activeCardCount: Int = 0
    private var currentState: FolderVisualState = FolderVisualState.REST

    private val omega: Float = (2.0 * PI * 2.15).toFloat()
    private val zeta: Float = (1f - 0.72f * bounce).coerceIn(0.28f, 0.96f)
    private val restitution: Float = (0.20f + 0.35f * bounce).coerceIn(0.15f, 0.55f)

    fun setState(
        state: FolderVisualState,
        cardCount: Int,
        geometry: FolderGeometry,
        animate: Boolean,
    ) {
        val previous = currentState
        currentState = state
        activeCardCount = cardCount.coerceIn(0, cards.size)
        val targetAngle = FolderPoseMath.targetFlapAngle(state)

        if (!animate) {
            flapAngle.snap(targetAngle)
            flapDelayRemaining = 0f
            pressScale.snap(1f)
            for (i in 0 until activeCardCount) {
                cards[i].snap(FolderPoseMath.targetCardPose(i, activeCardCount, state, geometry))
            }
            return
        }

        val closingFromOpen = previous == FolderVisualState.OPEN && state == FolderVisualState.REST
        flapAngle.target = targetAngle
        flapDelayRemaining = if (closingFromOpen && activeCardCount > 0) {
            0.055f + 0.024f * activeCardCount
        } else {
            0f
        }

        for (i in 0 until activeCardCount) {
            val pose = FolderPoseMath.targetCardPose(i, activeCardCount, state, geometry)
            val stagger = when (state) {
                FolderVisualState.OPEN -> i * 0.026f
                FolderVisualState.REST -> if (previous == FolderVisualState.OPEN) {
                    (activeCardCount - 1 - i) * 0.018f
                } else {
                    0f
                }
                FolderVisualState.PEEK -> i * 0.012f
            }
            cards[i].setTarget(pose, stagger)
        }
    }

    fun setPressed(pressed: Boolean, animate: Boolean) {
        val target = if (pressed) 0.972f else 1f
        if (animate) {
            pressScale.target = target
        } else {
            pressScale.snap(target)
        }
    }

    /** 推进物理时钟 [dtSeconds] 秒；返回 `true` 表示仍在运动中需要下一帧。 */
    fun step(dtSeconds: Float, geometry: FolderGeometry): Boolean {
        val clampedDt = dtSeconds.coerceIn(0f, MAX_FRAME_DT)
        if (clampedDt <= 0f) return !isSettled()

        val floorClamp = if (currentState == FolderVisualState.OPEN) {
            null
        } else {
            geometry.bodyH * 0.14f
        }

        var remaining = clampedDt
        while (remaining > 0f) {
            val h = min(FIXED_STEP, remaining)
            remaining -= h

            pressScale.step(h, omega * 1.35f, 0.82f)

            if (flapDelayRemaining > 0f) {
                flapDelayRemaining = (flapDelayRemaining - h).coerceAtLeast(0f)
            } else {
                flapAngle.step(h, omega, zeta)
                // 前盖关闭撞到 0° 基准面时产生轻微拟物弹性回震
                if (flapAngle.value > 0f) {
                    flapAngle.value = 0f
                    if (flapAngle.velocity > 6f) {
                        flapAngle.velocity = -flapAngle.velocity * restitution
                    } else {
                        flapAngle.velocity = 0f
                    }
                }
            }

            for (i in 0 until activeCardCount) {
                cards[i].step(h, omega, zeta, floorClamp)
            }
        }

        val settled = isSettled()
        if (settled) {
            flapAngle.snap(flapAngle.target)
            pressScale.snap(pressScale.target)
            for (i in 0 until activeCardCount) {
                val c = cards[i]
                c.x.snap(c.x.target)
                c.y.snap(c.y.target)
                c.rot.snap(c.rot.target)
                c.scale.snap(c.scale.target)
            }
        }
        return !settled
    }

    fun isSettled(): Boolean {
        if (flapDelayRemaining > 0f) return false
        if (!flapAngle.isSettled(0.06f, 0.25f)) return false
        if (!pressScale.isSettled(0.002f, 0.01f)) return false
        for (i in 0 until activeCardCount) {
            if (!cards[i].isSettled()) return false
        }
        return true
    }

    companion object {
        const val FIXED_STEP = 1f / 240f
        const val MAX_FRAME_DT = 1f / 20f
    }
}

/** 按材质判断前盖是否允许透出后方插片。 */
fun FolderMaterial.isTranslucentFront(): Boolean = this == FolderMaterial.GLASS
