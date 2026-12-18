package ceui.pixiv.ui.folder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 拟物 3D 文件夹纯 Kotlin 内核单元测试：
 * - React Bits 224:176 比例与标签宽度约束；
 * - 对比度自适应标签字色（所有预设色与极端黑白纯色 >= 4.5:1）；
 * - 休息 / 偷看 / 展开姿态与袋底限位（防穿底）；
 * - 前盖动态角度受光（glint / dim）边界；
 * - `1/240s` 固定步长弹簧收敛、闭合前盖延迟、0° 碰撞弹性回震与无动画瞬间落地。
 */
class SkeuomorphicFolderMathTest {

    @Test
    fun `folder color presets parse cleanly and guarantee readable tab ink contrast`() {
        val sampleColors = FolderColorPresets.ALL.mapNotNull { FolderColorPresets.parseHexOrNull(it.hex) } +
            listOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFEE65E.toInt(), 0xFF03D0BF.toInt())

        assertNull(FolderColorPresets.parseHexOrNull(""))
        assertNull(FolderColorPresets.parseHexOrNull("#12345"))
        assertNotNull(FolderColorPresets.parseHexOrNull("#5227FF"))

        for (base in sampleColors) {
            for (dark in listOf(false, true)) {
                val p = FolderColorPalette.derive(base, isDarkSurface = dark)
                // 混合 tabInk 到 insideTop 上算真实对比度
                val fgOpaque = compositeOver(p.tabInkColor, p.insideTop)
                val ratio = FolderColorPalette.contrastRatio(fgOpaque, p.insideTop)
                assertTrue(
                    "tab ink contrast too low (${String.format("%.2f", ratio)}) for base=0x${base.toUInt().toString(16)} dark=$dark",
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun `folder geometry honors React Bits 224x176 aspect ratio and clamps tab width`() {
        val gNarrow = FolderGeometry.compute(left = 10f, top = 20f, width = 224f, preferredTabTextWidth = 4f)
        assertEquals(224f, gNarrow.bodyW, 0.01f)
        assertEquals(176f, gNarrow.bodyH, 0.01f)
        assertEquals(20f, gNarrow.tabH, 0.01f)
        assertEquals(15f, gNarrow.shoulder, 0.01f)
        assertTrue(gNarrow.tabW >= 224f * 0.34f - 0.01f)

        val gWide = FolderGeometry.compute(left = 0f, top = 0f, width = 224f, preferredTabTextWidth = 500f)
        assertTrue(gWide.tabW <= 224f * 0.62f + 0.01f)
        assertEquals(224f * 5f, gWide.perspectiveDepth, 0.01f)
    }

    @Test
    fun `card poses keep pocket cards above floor and fan out above pocket when open`() {
        val g = FolderGeometry.compute(0f, 0f, 224f)
        val floor = g.bodyH * 0.14f

        for (i in 0 until 5) {
            val rest = FolderPoseMath.targetCardPose(i, 5, FolderVisualState.REST, g)
            val peek = FolderPoseMath.targetCardPose(i, 5, FolderVisualState.PEEK, g)
            val open = FolderPoseMath.targetCardPose(i, 5, FolderVisualState.OPEN, g)

            assertTrue("rest card $i poked out floor: ${rest.y} > $floor", rest.y <= floor + 0.01f)
            assertTrue("peek card $i should rise above rest", peek.y < rest.y)
            assertTrue("open card $i should lift significantly above pocket", open.y < -g.bodyH * 0.30f)
        }

        val leftCard = FolderPoseMath.targetCardPose(0, 5, FolderVisualState.OPEN, g)
        val rightCard = FolderPoseMath.targetCardPose(4, 5, FolderVisualState.OPEN, g)
        assertTrue("left card x should be negative", leftCard.x < -g.bodyW * 0.35f)
        assertTrue("right card x should be positive", rightCard.x > g.bodyW * 0.35f)
        assertTrue("fan angles should mirror opposite signs", leftCard.rotationDeg < 0f && rightCard.rotationDeg > 0f)
    }

    @Test
    fun `flap dynamic lighting stays bounded across full tilt range`() {
        val rest = FolderPoseMath.computeFlapLighting(FolderPoseMath.ANGLE_REST)
        assertEquals(0f, rest.glintAlpha, 0.001f)
        assertEquals(0f, rest.dimAlpha, 0.001f)

        val open = FolderPoseMath.computeFlapLighting(FolderPoseMath.ANGLE_OPEN)
        assertTrue(open.glintAlpha in 0f..0.18f)
        assertTrue(open.dimAlpha in 0f..0.50f)
        assertTrue("opening flap downward should dim back face", open.dimAlpha > 0.15f)
    }

    @Test
    fun `spring engine settles to open and closed targets and delays flap on close`() {
        val g = FolderGeometry.compute(0f, 0f, 224f)
        val engine = FolderSpringEngine(bounce = 0.26f, maxCards = 5)

        // Snap to rest
        engine.setState(FolderVisualState.REST, cardCount = 4, geometry = g, animate = false)
        assertTrue(engine.isSettled())
        assertEquals(0f, engine.flapAngle.value, 0.01f)

        // Animate open
        engine.setState(FolderVisualState.OPEN, cardCount = 4, geometry = g, animate = true)
        assertFalse(engine.isSettled())
        var steps = 0
        while (engine.step(1f / 60f, g) && steps < 240) {
            steps++
        }
        assertTrue("spring should settle within 4s (took $steps frames)", engine.isSettled())
        assertEquals(FolderPoseMath.ANGLE_OPEN, engine.flapAngle.value, 0.1f)

        // Animate close: on first frame, flap must wait while cards begin tucking
        engine.setState(FolderVisualState.REST, cardCount = 4, geometry = g, animate = true)
        engine.step(1f / 60f, g)
        assertEquals(
            "flap should pause briefly while cards tuck back into pocket",
            FolderPoseMath.ANGLE_OPEN,
            engine.flapAngle.value,
            0.05f,
        )

        var closeSteps = 0
        while (engine.step(1f / 60f, g) && closeSteps < 240) {
            assertTrue("flap should never overshoot positive past 0°", engine.flapAngle.value <= 0.001f)
            closeSteps++
        }
        assertTrue("closing spring should settle cleanly", engine.isSettled())
        assertEquals(0f, engine.flapAngle.value, 0.05f)
    }

    private fun compositeOver(fgArgb: Int, bgArgb: Int): Int {
        val a = ((fgArgb ushr 24) and 0xFF) / 255f
        val inv = 1f - a
        val r = (((fgArgb ushr 16) and 0xFF) * a + ((bgArgb ushr 16) and 0xFF) * inv + 0.5f).toInt().coerceIn(0, 255)
        val g = (((fgArgb ushr 8) and 0xFF) * a + ((bgArgb ushr 8) and 0xFF) * inv + 0.5f).toInt().coerceIn(0, 255)
        val b = ((fgArgb and 0xFF) * a + (bgArgb and 0xFF) * inv + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
