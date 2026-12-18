package ceui.pixiv.ui.developer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanyardPhysicsAndGeometryTest {

    @Test
    fun `intro drop swings under gravity and remains finite with unit quaternion`() {
        val physics = LanyardPhysics()
        physics.frameViewport(widthPx = 1080, heightPx = 2400, intro = true)
        val initialX = physics.body.position.x
        assertTrue("Intro should start swung out to the right", initialX > 0.5f)

        val params = LanyardPhysicsParams(breeze = 0f)
        repeat(180) {
            physics.step(1f / 60f, params)
        }

        assertTrue(physics.body.position.x.isFinite())
        assertTrue(physics.body.position.y.isFinite())
        assertTrue(physics.body.position.z.isFinite())
        val q = physics.body.quaternion
        val qLen = sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
        assertEquals(1f, qLen, 1e-3f)
        assertTrue("Card should swing back close to center after settling", abs(physics.body.position.x) < 0.5f)
    }

    @Test
    fun `grab drag pulls card physically and release preserves swing momentum`() {
        val physics = LanyardPhysics()
        physics.frameViewport(widthPx = 1080, heightPx = 2400, intro = false)
        val params = LanyardPhysicsParams(breeze = 0f)
        repeat(10) { physics.step(1f / 60f, params) }

        val cardNdcY = (physics.body.position.y / (physics.viewHeight * 0.5f)).coerceIn(-0.9f, 0.9f)
        val hit = physics.beginGrab(ndcX = 0f, ndcY = cardNdcY)
        assertNotNull("Ray at resting card center should hit card", hit)

        // Drag card strongly to the right
        repeat(15) {
            physics.moveGrab(ndcX = 0.65f, ndcY = cardNdcY + 0.15f)
            physics.step(1f / 60f, params)
        }
        assertTrue("Dragging right should pull card right", physics.body.position.x > 0.45f)

        // Release without flip -> card keeps velocity and swings back toward center
        physics.endGrab(shouldFlip = false, pressWorldPoint = null)
        assertNull(physics.grab)
        repeat(120) { physics.step(1f / 60f, params) }
        assertTrue("Card should recover back near center after release", abs(physics.body.position.x) < 0.6f)
    }

    @Test
    fun `tap flip toggles turn target between front and back`() {
        val physics = LanyardPhysics()
        physics.frameViewport(widthPx = 1080, heightPx = 2400, intro = false)
        val params = LanyardPhysicsParams(breeze = 0f)
        repeat(10) { physics.step(1f / 60f, params) }

        val cardNdcY = (physics.body.position.y / (physics.viewHeight * 0.5f)).coerceIn(-0.9f, 0.9f)
        val hit = physics.beginGrab(ndcX = 0.1f, ndcY = cardNdcY)
        assertNotNull(hit)

        physics.endGrab(shouldFlip = true, pressWorldPoint = hit!!.worldPoint)
        assertEquals(PI.toFloat(), abs(physics.turn), 1e-3f)
        repeat(90) { physics.step(1f / 60f, params) }
        assertTrue("Card should rotate near 180 deg", abs(abs(physics.twist) - PI.toFloat()) < 0.45f)

        // Flip back to front
        physics.flipCenter()
        assertEquals(0f, physics.turn, 1e-3f)
    }

    @Test
    fun `band and clamp updates produce finite vertices and valid mesh bounds`() {
        val physics = LanyardPhysics()
        physics.frameViewport(widthPx = 1080, heightPx = 2400, intro = false)
        physics.step(1f / 60f, LanyardPhysicsParams(breeze = 0.45f))

        val bandVerts = FloatArray(
            LanyardPhysics.SAMPLES * LanyardPhysics.BAND_COLUMNS.size * LanyardGeometry.FLOATS_PER_VERTEX,
        )
        physics.updateBandAndClamp(bandVerts, tileRatio = 2f)

        assertTrue("All band floats must be finite", bandVerts.all { it.isFinite() })
        assertTrue("Clamp matrix must be finite", physics.clampMatrix.all { it.isFinite() })

        // Verify strap V coordinates increase from 0 at top anchor to > 0 at bottom clamp (no GLUtils flipY inversion)
        val stride = LanyardGeometry.FLOATS_PER_VERTEX
        val topV = bandVerts[7]
        val bottomRowStart = (LanyardPhysics.SAMPLES - 1) * LanyardPhysics.BAND_COLUMNS.size * stride
        val bottomV = bandVerts[bottomRowStart + 7]
        assertEquals("Top of strap must sample Bitmap y=0 (v=0)", 0f, topV, 1e-4f)
        assertTrue("Bottom of strap must sample increasing v > 0 (actual=$bottomV)", bottomV > 0.5f)

        val bandIndices = LanyardGeometry.buildBandIndices()
        val vertCount = bandVerts.size / LanyardGeometry.FLOATS_PER_VERTEX
        assertTrue(bandIndices.all { it.toInt() in 0 until vertCount })
    }

    @Test
    fun `card front face triangles are non-inverted ccw and all meshes have valid indices`() {
        val layout = LanyardCardLayout()
        val front = LanyardGeometry.buildCardFace(layout, isFront = true)
        val back = LanyardGeometry.buildCardFace(layout, isFront = false)
        val edges = LanyardGeometry.buildCardEdges(layout)
        val ring = LanyardGeometry.buildTorus(LanyardPhysics.RING_RADIUS, LanyardPhysics.RING_TUBE)
        val clamp = LanyardGeometry.buildClampAssembly(LanyardPhysics.STRAP_WIDTH * 0.65f)

        listOf(front, back, edges, ring, clamp).forEach { mesh ->
            val vCount = mesh.vertices.size / LanyardGeometry.FLOATS_PER_VERTEX
            assertTrue(vCount > 0)
            assertTrue(mesh.indices.isNotEmpty())
            assertTrue(mesh.vertices.all { it.isFinite() })
            assertTrue(mesh.indices.all { it.toInt() in 0 until vCount })
        }

        // Verify front face winding (every triangle cross-product Z >= 0, i.e., no inverted faces around slot hole)
        val s = LanyardGeometry.FLOATS_PER_VERTEX
        var i = 0
        while (i < front.indices.size) {
            val i0 = front.indices[i].toInt() * s
            val i1 = front.indices[i + 1].toInt() * s
            val i2 = front.indices[i + 2].toInt() * s
            val ax = front.vertices[i1] - front.vertices[i0]
            val ay = front.vertices[i1 + 1] - front.vertices[i0 + 1]
            val bx = front.vertices[i2] - front.vertices[i0]
            val by = front.vertices[i2 + 1] - front.vertices[i0 + 1]
            val crossZ = ax * by - ay * bx
            assertTrue("Front face triangle at $i must be CCW (crossZ=$crossZ)", crossZ >= -1e-6f)
            i += 3
        }
    }

    @Test
    fun `theme strap colors preserve chromatic hue and maintain readable logo contrast across all presets`() {
        val chromaticPresets = listOf(
            0xFF686BDD.toInt(), // Index0 靛紫
            0xFF56BAEC.toInt(), // Index1 天蓝
            0xFF008BF3.toInt(), // Index2 Pixiv 蓝
            0xFF03D0BF.toInt(), // Index3 青绿
            0xFFFEE65E.toInt(), // Index4 盛夏黄
            0xFFFE83A2.toInt(), // Index5 樱粉
            0xFFF44336.toInt(), // Index6 绯红
            0xFF673AB7.toInt(), // Index7 深紫
            0xFF4CAF50.toInt(), // Index8 翠绿
            0xFFE91E63.toInt(), // Index9 莓红
        )
        val neutralPresets = listOf(
            0xFF4A4F5A.toInt(), // Index10 初雪白
            0xFFFFFFFF.toInt(), // 自定义纯白
            0xFF0E1014.toInt(), // 自定义纯黑
        )

        chromaticPresets.forEach { primary ->
            val colors = LanyardThemeColors.from(primary)
            val srcHsl = LanyardThemeColors.rgbToHsl(primary)
            val strapHsl = LanyardThemeColors.rgbToHsl(colors.strapBase)
            val hueDelta = minOf(
                abs(srcHsl[0] - strapHsl[0]),
                360f - abs(srcHsl[0] - strapHsl[0]),
            )
            assertTrue("Strap hue should match theme hue (src=${srcHsl[0]}, strap=${strapHsl[0]})", hueDelta < 5f)
            assertTrue("Chromatic strap should remain saturated (s=${strapHsl[1]})", strapHsl[1] >= 0.30f)

            val contrast = LanyardThemeColors.contrastRatio(colors.strapInk, colors.strapBase)
            assertTrue(
                "Strap logo contrast must be >= 3.4 for theme #${primary.toUInt().toString(16)} (actual=$contrast)",
                contrast >= 3.4,
            )
        }

        neutralPresets.forEach { primary ->
            val colors = LanyardThemeColors.from(primary)
            val contrast = LanyardThemeColors.contrastRatio(colors.strapInk, colors.strapBase)
            assertTrue(
                "Neutral strap contrast must be >= 4.5 for theme #${primary.toUInt().toString(16)} (actual=$contrast)",
                contrast >= 4.5,
            )
        }

        // 盛夏黄高亮度主题应自动切为深色墨水而非白字
        val yellowStrap = LanyardThemeColors.from(0xFFFEE65E.toInt())
        assertTrue(
            "Bright yellow strap should pick dark ink for legibility",
            LanyardThemeColors.relativeLuminance(yellowStrap.strapInk) < 0.1,
        )
    }
}
