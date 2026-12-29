package ceui.pixiv.ui.constellation

import ceui.loxia.Tag
import ceui.pixiv.api.model.Illust
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstellationEngineTest {

    private fun sampleGraph(): ConstellationGraph {
        val core = ConstellationNode(
            tag = "初音ミク",
            translatedName = "初音未来",
            workCount = 240_000,
            isCore = true,
            isExplored = true,
        )
        val satellites = listOf(
            ConstellationNode(tag = "VOCALOID", translatedName = "VOCALOID", workCount = 190_000, coCount = 85_000, affinityScore = 9.4, isExplored = true),
            ConstellationNode(tag = "星空", translatedName = "星空", workCount = 95_000, coCount = 12_000, affinityScore = 7.2, isExplored = false),
            ConstellationNode(tag = "雪ミク", translatedName = "雪未来", workCount = 65_000, coCount = 34_000, affinityScore = 8.1, isExplored = true),
            ConstellationNode(tag = "サイバーパンク", translatedName = "赛博朋克", workCount = 42_000, coCount = 3_800, affinityScore = 5.5, isExplored = false),
            ConstellationNode(tag = "透明感", translatedName = "透明感", workCount = 58_000, coCount = 4_900, affinityScore = 6.1, isExplored = false),
        )
        val edges = satellites.map { sat ->
            ConstellationEdge(fromTag = core.tag, toTag = sat.tag, weight = (sat.affinityScore / 10.0).toFloat(), coCount = sat.coCount)
        }
        return ConstellationGraph(core = core, satellites = satellites, edges = edges)
    }

    @Test
    fun `physics engine settles satellites without overlap and preserves fog state`() {
        val engine = ConstellationPhysicsEngine()
        val graph = sampleGraph()
        engine.loadGraph(graph, animateWarp = false)
        repeat(120) { engine.step(1f / 60f) }

        assertEquals(6, engine.bodies.size)
        val coreBody = requireNotNull(engine.findBody("初音ミク"))
        assertTrue(coreBody.isCore)
        assertTrue(hypot(coreBody.x, coreBody.y) < 4f)

        val fogBody = requireNotNull(engine.findBody("星空"))
        assertFalse(fogBody.isExplored)
        assertTrue(fogBody.fogVeilAlpha > 0.9f)

        // All pairs respect physical separation
        for (i in engine.bodies.indices) {
            for (j in i + 1 until engine.bodies.size) {
                val a = engine.bodies[i]
                val b = engine.bodies[j]
                val dist = hypot(a.x - b.x, a.y - b.y)
                assertTrue(
                    "Nodes ${a.tag} and ${b.tag} overlapped (dist=$dist)",
                    dist >= (a.baseRadius + b.baseRadius) * 0.95f,
                )
            }
        }
    }

    @Test
    fun `dragging star onto another locks magnetic fusion and returns locked pair on release`() {
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(sampleGraph(), animateWarp = false)
        repeat(30) { engine.step(1f / 60f) }

        val target = requireNotNull(engine.findBody("星空"))
        assertTrue(engine.beginDrag("VOCALOID", target.x, target.y))
        repeat(25) {
            engine.updateDrag(target.x, target.y)
            engine.step(1f / 60f)
        }

        val liveCandidate = engine.fusionCandidate
        assertNotNull("Expected active magnetic fusion candidate", liveCandidate)
        assertEquals("VOCALOID", liveCandidate!!.draggedTag)
        assertEquals("星空", liveCandidate.targetTag)
        assertTrue("Expected fusion candidate to lock at close distance", liveCandidate.isLocked)
        assertTrue(liveCandidate.charge > 0.8f)

        val fused = engine.endDrag()
        assertNotNull(fused)
        assertEquals("VOCALOID", fused!!.draggedTag)
        assertEquals("星空", fused.targetTag)
        assertNull(engine.fusionCandidate)
    }

    @Test
    fun `marking fog star explored spawns reveal shockwave and fades fog veil`() {
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(sampleGraph(), animateWarp = false)
        val fog = requireNotNull(engine.findBody("星空"))
        assertFalse(fog.isExplored)

        engine.markExplored("星空")
        assertTrue(fog.isExplored)
        assertTrue(engine.shockwaves.any { it.kind == ConstellationPhysicsEngine.ShockwaveKind.FOG_CLEAR })
        assertTrue(engine.sparks.isNotEmpty())

        repeat(90) { engine.step(1f / 60f) }
        assertTrue("Expected fog veil alpha to decay near 0, got ${fog.fogVeilAlpha}", fog.fogVeilAlpha < 0.05f)
    }

    @Test
    fun `camera focal zoom preserves world point under focal screen coordinate`() {
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(sampleGraph(), animateWarp = false)
        val cx = 200f
        val cy = 400f
        val focalX = 310f
        val focalY = 260f

        val beforeX = engine.screenToWorldX(focalX, cx)
        val beforeY = engine.screenToWorldY(focalY, cy)
        engine.zoomAroundScreenPoint(1.5f, focalX, focalY, cx, cy)
        val afterX = engine.screenToWorldX(focalX, cx)
        val afterY = engine.screenToWorldY(focalY, cy)

        assertEquals(beforeX, afterX, 0.05f)
        assertEquals(beforeY, afterY, 0.05f)
    }

    @Test
    fun `tag normalizer filters generic noise, milestones, and R18 tags`() {
        assertTrue(ConstellationTagNormalizer.isNoiseTag("女の子"))
        assertTrue(ConstellationTagNormalizer.isNoiseTag("オリジナル10000users入り"))
        assertTrue(ConstellationTagNormalizer.isNoiseTag("R-18"))
        assertFalse(ConstellationTagNormalizer.isNoiseTag("サイバーパンク"))
        assertFalse(ConstellationTagNormalizer.isNoiseTag("Blue Archive"))
        assertEquals("12.4万", ConstellationTagNormalizer.formatCompactCount(124_000))
        assertEquals("3.5k", ConstellationTagNormalizer.formatCompactCount(3_500))
    }

    @Test
    fun `dual-tag match keys and history payload extraction work accurately`() {
        val payload = """{"id":1,"tags":[{"name":"初音ミク","translated_name":"初音未来"},{"name":"星空","translated_name":null}]}"""
        val extracted = ConstellationTasteRepository.extractTagsFromHistoryPayload(payload)
        assertEquals(listOf("初音ミク" to "初音未来", "星空" to null), extracted)

        val starA = ConstellationNode(tag = "初音ミク", translatedName = "初音未来")
        val starB = ConstellationNode(tag = "星空", aliases = listOf("starry sky"))
        val keysA = ConstellationTasteRepository.buildTagMatchKeys(starA)
        val keysB = ConstellationTasteRepository.buildTagMatchKeys(starB)

        val matchingWork = Illust(
            id = 42L,
            tags = listOf(Tag(name = "初音ミク", translated_name = "初音未来"), Tag(name = "starry sky")),
        )
        val partialWork = Illust(
            id = 43L,
            tags = listOf(Tag(name = "初音ミク")),
        )
        assertTrue(
            ConstellationTasteRepository.workMatchesTagKeys(matchingWork, keysA) &&
                ConstellationTasteRepository.workMatchesTagKeys(matchingWork, keysB),
        )
        assertFalse(
            ConstellationTasteRepository.workMatchesTagKeys(partialWork, keysA) &&
                ConstellationTasteRepository.workMatchesTagKeys(partialWork, keysB),
        )
    }

    @Test
    fun `16 satellites remain widely dispersed across rings after prolonged orbital drift`() {
        val core = ConstellationNode(tag = "core", workCount = 100_000, isCore = true, isExplored = true)
        val sats = (1..16).map { i ->
            ConstellationNode(
                tag = "tag_$i",
                workCount = 80_000 - i * 3_000,
                coCount = 10_000 - i * 400,
                affinityScore = 10.0 - i * 0.4,
                isExplored = i % 2 == 0,
            )
        }
        val graph = ConstellationGraph(
            core = core,
            satellites = sats,
            edges = sats.map { ConstellationEdge(core.tag, it.tag, 0.5f, it.coCount) },
        )
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(graph, animateWarp = false)
        // Simulate 10 full seconds of orbital drift
        repeat(600) { engine.step(1f / 60f) }

        for (i in engine.bodies.indices) {
            for (j in i + 1 until engine.bodies.size) {
                val a = engine.bodies[i]
                val b = engine.bodies[j]
                val dist = hypot(a.x - b.x, a.y - b.y)
                val minExpected = a.baseRadius + b.baseRadius + 40f
                assertTrue(
                    "Nodes ${a.tag} and ${b.tag} clustered too closely (dist=$dist < $minExpected)",
                    dist >= minExpected,
                )
            }
        }
    }

    @Test
    fun `12 satellites pack into 2 balanced rings that fit portrait viewport without clipping`() {
        val core = ConstellationNode(tag = "core", workCount = 100_000, isCore = true, isExplored = true)
        val sats = (1..12).map { i ->
            ConstellationNode(
                tag = "sat_$i",
                workCount = 60_000 - i * 2_000,
                coCount = 8_000 - i * 300,
                affinityScore = 9.0 - i * 0.4,
                isExplored = i % 3 == 0,
            )
        }
        val graph = ConstellationGraph(
            core = core,
            satellites = sats,
            edges = sats.map { ConstellationEdge(core.tag, it.tag, 0.5f, it.coCount) },
        )
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(graph, animateWarp = false)
        repeat(300) { engine.step(1f / 60f) }

        val maxScreenX = engine.bodies.maxOf { kotlin.math.abs(it.x) * engine.cameraZoom }
        assertTrue("Expected all 12 satellites inside 205dp portrait half-width, got maxScreenX=$maxScreenX", maxScreenX < 195f)
        for (i in engine.bodies.indices) {
            for (j in i + 1 until engine.bodies.size) {
                val a = engine.bodies[i]
                val b = engine.bodies[j]
                val dist = hypot(a.x - b.x, a.y - b.y)
                assertTrue(
                    "12-star layout too close: ${a.tag} & ${b.tag} dist=$dist",
                    dist >= a.baseRadius + b.baseRadius + 40f,
                )
            }
        }
    }

    @Test
    fun `clow card ritual math flips front and back faces cleanly and settles centered`() {
        assertTrue(ClowCardRitualMath.isFrontFaceVisible(0f))
        assertTrue(ClowCardRitualMath.isFrontFaceVisible(-360f))
        assertTrue(ClowCardRitualMath.isFrontFaceVisible(-720f))
        assertFalse(ClowCardRitualMath.isFrontFaceVisible(180f))
        assertFalse(ClowCardRitualMath.isFrontFaceVisible(-180f))
        assertFalse(ClowCardRitualMath.isFrontFaceVisible(-540f))

        val start = ClowCardRitualMath.evaluateSummonPose(0f)
        assertTrue("Expected card to start tiny, got scale=${start.scale}", start.scale < 0.2f)
        assertEquals(-720f, start.rotationYDeg, 0.5f)
        assertFalse(start.isSettled)

        val impact = ClowCardRitualMath.evaluateSummonPose(ClowCardRitualMath.IMPACT_TIME_SEC + 0.02f)
        assertTrue("Expected prismatic flash near impact", impact.flashAlpha > 0.4f)

        val settled = ClowCardRitualMath.evaluateSummonPose(ClowCardRitualMath.SUMMON_DURATION_SEC + 0.2f)
        assertTrue(settled.isSettled)
        assertEquals(1f, settled.scale, 0.001f)
        assertEquals(0f, settled.rotationYDeg, 0.001f)
        assertEquals(0f, settled.rotationZDeg, 0.001f)
        assertEquals(0f, settled.translationYFrac, 0.001f)
    }

    @Test
    fun `warping to an existing satellite preserves screen position continuity and glides smoothly to center`() {
        val engine = ConstellationPhysicsEngine()
        val initialGraph = sampleGraph()
        engine.loadGraph(initialGraph, animateWarp = false)
        repeat(90) { engine.step(1f / 60f) }

        val cx = 205f
        val cy = 440f
        val fogBefore = requireNotNull(engine.findBody("星空"))
        val coreBefore = requireNotNull(engine.findBody("初音ミク"))
        val fogScreenBeforeX = engine.worldToScreenX(fogBefore.x, cx)
        val fogScreenBeforeY = engine.worldToScreenY(fogBefore.y, cy)
        val coreScreenBeforeX = engine.worldToScreenX(coreBefore.x, cx)
        val coreScreenBeforeY = engine.worldToScreenY(coreBefore.y, cy)

        // Warp to "星空" as the new core with "初音ミク" as a returning satellite
        val nextCore = ConstellationNode(tag = "星空", workCount = 95_000, isCore = true, isExplored = true)
        val nextSats = listOf(
            ConstellationNode(tag = "初音ミク", workCount = 240_000, coCount = 12_000, affinityScore = 8.5, isExplored = true),
            ConstellationNode(tag = "銀河", workCount = 45_000, coCount = 4_200, affinityScore = 7.0, isExplored = false),
        )
        val nextGraph = ConstellationGraph(
            core = nextCore,
            satellites = nextSats,
            edges = nextSats.map { ConstellationEdge(nextCore.tag, it.tag, 0.7f, it.coCount) },
        )

        engine.loadGraph(nextGraph, animateWarp = true)
        val promotedCore = requireNotNull(engine.findBody("星空"))
        val returningSat = requireNotNull(engine.findBody("初音ミク"))

        // Frame 0 continuity: ZERO jump in screen coordinates for promoted core & returning old core!
        assertEquals(fogScreenBeforeX, engine.worldToScreenX(promotedCore.x, cx), 0.5f)
        assertEquals(fogScreenBeforeY, engine.worldToScreenY(promotedCore.y, cy), 0.5f)
        assertEquals(coreScreenBeforeX, engine.worldToScreenX(returningSat.x, cx), 0.5f)
        assertEquals(coreScreenBeforeY, engine.worldToScreenY(returningSat.y, cy), 0.5f)

        // Over ~1.5s of smooth glide, promoted core settles smoothly into dead-center screen
        repeat(100) { engine.step(1f / 60f) }
        assertEquals(cx, engine.worldToScreenX(promotedCore.x, cx), 2.5f)
        assertEquals(cy, engine.worldToScreenY(promotedCore.y, cy), 2.5f)
    }

    @Test
    fun `markExplored is idempotent and does not double spawn fog reveal bursts`() {
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(sampleGraph(), animateWarp = false)

        engine.markExplored("星空")
        val shockwavesAfterFirst = engine.shockwaves.size
        val sparksAfterFirst = engine.sparks.size
        assertEquals(1, shockwavesAfterFirst)
        assertTrue(sparksAfterFirst > 0)

        // Calling a second time (e.g., bindGraph + FogCleared event) must be a no-op
        engine.markExplored("星空")
        assertEquals(shockwavesAfterFirst, engine.shockwaves.size)
        assertEquals(sparksAfterFirst, engine.sparks.size)
    }

    @Test
    fun `warping from far panned camera preserves exact Frame-0 screen position without clamp jump`() {
        val engine = ConstellationPhysicsEngine()
        engine.loadGraph(sampleGraph(), animateWarp = false)
        repeat(60) { engine.step(1f / 60f) }

        val targetBefore = requireNotNull(engine.findBody("星空"))
        val panSign = if (targetBefore.x >= 0f) 1f else -1f
        engine.panByScreenDelta(panSign * 560f, 0f)
        repeat(10) { engine.step(1f / 60f) }

        val cx = 205f
        val cy = 440f
        val beforeScreenX = engine.worldToScreenX(targetBefore.x, cx)
        val beforeScreenY = engine.worldToScreenY(targetBefore.y, cy)

        val nextGraph = ConstellationGraph(
            core = ConstellationNode(tag = "星空", workCount = 95_000, isCore = true, isExplored = true),
            satellites = listOf(
                ConstellationNode(tag = "初音ミク", workCount = 240_000, coCount = 12_000, affinityScore = 8.5, isExplored = true),
            ),
            edges = listOf(ConstellationEdge("星空", "初音ミク", 0.8f, 12_000)),
        )
        engine.loadGraph(nextGraph, animateWarp = true)
        val promoted = requireNotNull(engine.findBody("星空"))
        assertEquals(beforeScreenX, engine.worldToScreenX(promoted.x, cx), 0.5f)
        assertEquals(beforeScreenY, engine.worldToScreenY(promoted.y, cy), 0.5f)

        repeat(140) { engine.step(1f / 60f) }
        assertEquals(cx, engine.worldToScreenX(promoted.x, cx), 3.0f)
        assertEquals(cy, engine.worldToScreenY(promoted.y, cy), 3.0f)
    }
}
