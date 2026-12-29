package ceui.pixiv.ui.constellation

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure, allocation-free 2D Spring-Gravity simulation powering the Tag Constellation canvas at 120Hz.
 *
 * World coordinate system:
 * - Origin `(0, 0)` is the central Core Star.
 * - Satellites orbit at radial distances inversely proportional to NPMI affinity score so semantically
 *   tighter stars sit closer to the core, while pairwise Coulomb repulsion prevents visual overlap.
 * - Dragging any star stretches its elastic filament and dynamically detects Magnetic Fusion proximity
 *   against any other star (including the Core Star).
 */
class ConstellationPhysicsEngine {

    enum class ShockwaveKind {
        WARP,
        FOG_CLEAR,
        FUSION,
        SONAR,
    }

    class Body(
        val tag: String,
        var x: Float,
        var y: Float,
        var vx: Float = 0f,
        var vy: Float = 0f,
        var baseRadius: Float = 30f,
        var orbitRadius: Float = 200f,
        var orbitAngle: Float = 0f,
        var orbitSpeed: Float = 0.05f,
        var currentScale: Float = 0.01f,
        var targetScale: Float = 1f,
        var spawnDelay: Float = 0f,
        var spawnProgress: Float = 0f,
        var fogVeilAlpha: Float = 0f,
        var targetFogVeilAlpha: Float = 0f,
        var dragLift: Float = 0f,
        var highlightPulse: Float = 0f,
        val isCore: Boolean = false,
        var isExplored: Boolean = true,
        val affinityWeight: Float = 0.5f,
        val phaseOffset: Float = 0f,
    )

    data class FusionCandidate(
        val draggedTag: String,
        val targetTag: String,
        val charge: Float,
        val isLocked: Boolean,
        val midX: Float,
        val midY: Float,
    )

    class Shockwave(
        var x: Float,
        var y: Float,
        var maxRadius: Float,
        var progress: Float = 0f,
        var durationSec: Float = 0.72f,
        val kind: ShockwaveKind = ShockwaveKind.WARP,
        val color: Int = 0xFF7DD3FC.toInt(),
    )

    class Spark(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var life: Float,
        val maxLife: Float,
        val size: Float,
        val color: Int,
    )

    private val bodyList = ArrayList<Body>(24)
    private val bodyByTag = HashMap<String, Body>(32)
    private val activeShockwaves = ArrayList<Shockwave>(12)
    private val activeSparks = ArrayList<Spark>(80)

    val bodies: List<Body> get() = bodyList
    val shockwaves: List<Shockwave> get() = activeShockwaves
    val sparks: List<Spark> get() = activeSparks

    // Camera state in world space (center offset + zoom factor)
    var cameraX: Float = 0f
        private set
    var cameraY: Float = 0f
        private set
    var cameraZoom: Float = 1f
        private set

    var targetCameraX: Float = 0f
        private set
    var targetCameraY: Float = 0f
        private set
    var targetCameraZoom: Float = 1f
        private set

    // Pan inertia velocity in world units/sec
    private var panVelX: Float = 0f
    private var panVelY: Float = 0f

    // Interactive star drag state
    var draggedTag: String? = null
        private set
    private var dragTargetWorldX: Float = 0f
    private var dragTargetWorldY: Float = 0f

    var fusionCandidate: FusionCandidate? = null
        private set

    var elapsedTimeSec: Float = 0f
        private set

    var sonarActiveProgress: Float = -1f
        private set

    fun findBody(tag: String): Body? = bodyByTag[tag.lowercase()]

    fun loadGraph(
        graph: ConstellationGraph,
        animateWarp: Boolean = true,
    ) {
        val prevPositions = HashMap<String, Pair<Float, Float>>(bodyList.size)
        for (i in bodyList.indices) {
            val b = bodyList[i]
            prevPositions[b.tag.lowercase()] = b.x to b.y
        }

        bodyList.clear()
        bodyByTag.clear()
        draggedTag = null
        fusionCandidate = null

        val coreNode = graph.core
        val coreBody = Body(
            tag = coreNode.tag,
            x = 0f,
            y = 0f,
            baseRadius = CORE_RADIUS,
            orbitRadius = 0f,
            orbitAngle = 0f,
            orbitSpeed = 0f,
            currentScale = if (animateWarp) 0.52f else 1f,
            targetScale = 1f,
            spawnDelay = 0f,
            spawnProgress = if (animateWarp) 0.15f else 1f,
            fogVeilAlpha = 0f,
            targetFogVeilAlpha = 0f,
            isCore = true,
            isExplored = true,
            affinityWeight = 1f,
            phaseOffset = 0f,
        )
        bodyList.add(coreBody)
        bodyByTag[coreBody.tag.lowercase()] = coreBody

        val satellites = graph.satellites
        val maxScore = satellites.maxOfOrNull { it.affinityScore }?.coerceAtLeast(0.0001) ?: 1.0
        val minScore = satellites.minOfOrNull { it.affinityScore } ?: 0.0
        val scoreSpan = (maxScore - minScore).coerceAtLeast(0.0001)

        // Stratify satellites into balanced concentric rings with equal angular spacing,
        // staggered half-step offsets between rings, and uniform per-ring co-rotation so stars
        // NEVER catch up to each other or clump on outer orbits (and never leave a lonely 1-star ring).
        val count = satellites.size
        val ringRadii = floatArrayOf(RING_1_RADIUS, RING_2_RADIUS, RING_3_RADIUS)
        val ringSpeeds = floatArrayOf(0.016f, 0.010f, 0.006f)
        val ringPhaseOffsets = floatArrayOf(-0.30f, 0.18f, -0.52f)

        val ringCounts = IntArray(ringRadii.size)
        when {
            count <= 6 -> {
                ringCounts[0] = count
            }
            count <= 13 -> {
                val inner = min(5, count / 2)
                ringCounts[0] = inner
                ringCounts[1] = count - inner
            }
            else -> {
                ringCounts[0] = 5
                ringCounts[1] = 6
                ringCounts[2] = count - 11
            }
        }

        var globalIdx = 0
        for (rIdx in ringRadii.indices) {
            val inRing = ringCounts[rIdx]
            if (inRing <= 0) continue
            val angleStep = (2.0 * PI) / inRing.toDouble()
            for (slotInRing in 0 until inRing) {
                val idx = globalIdx++
                val node = satellites[idx]
                val normAffinity = if (count <= 1) {
                    0.85f
                } else {
                    ((node.affinityScore - minScore) / scoreSpan).toFloat().coerceIn(0f, 1f)
                }

                // Subtle deterministic radial breathing (±10dp) preserves organic feel without crowding
                val jitter = (((idx * 53) % 21) - 10).toFloat()
                val orbitRadius = ringRadii[rIdx] + jitter
                val baseAngle = (ringPhaseOffsets[rIdx] + slotInRing * angleStep).toFloat()

                val workScale = (ln(1.0 + max(1, node.workCount).toDouble()) / 12.0).toFloat().coerceIn(0f, 1f)
                val radius = SATELLITE_MIN_RADIUS +
                    (SATELLITE_MAX_RADIUS - SATELLITE_MIN_RADIUS) * (0.45f * normAffinity + 0.55f * workScale)

                val targetX = cos(baseAngle) * orbitRadius
                val targetY = sin(baseAngle) * orbitRadius * PORTRAIT_Y_STRETCH
                val prev = prevPositions[node.tag.lowercase()]

                val startX = if (animateWarp) {
                    if (prev != null) prev.first * 0.42f else targetX * 0.24f
                } else {
                    targetX
                }
                val startY = if (animateWarp) {
                    if (prev != null) prev.second * 0.42f else targetY * 0.24f
                } else {
                    targetY
                }

                val isFog = !node.isExplored
                val body = Body(
                    tag = node.tag,
                    x = startX,
                    y = startY,
                    vx = if (animateWarp) cos(baseAngle) * 240f else 0f,
                    vy = if (animateWarp) sin(baseAngle) * 240f * PORTRAIT_Y_STRETCH else 0f,
                    baseRadius = radius,
                    orbitRadius = orbitRadius,
                    orbitAngle = baseAngle,
                    // Identical angular speed for every star in the same ring prevents clumping forever!
                    orbitSpeed = ringSpeeds[rIdx],
                    currentScale = if (animateWarp) 0.12f else 1f,
                    targetScale = 1f,
                    spawnDelay = if (animateWarp) idx * 0.022f else 0f,
                    spawnProgress = if (animateWarp) 0f else 1f,
                    fogVeilAlpha = if (isFog) 1f else 0f,
                    targetFogVeilAlpha = if (isFog) 1f else 0f,
                    isCore = false,
                    isExplored = !isFog,
                    affinityWeight = normAffinity,
                    phaseOffset = idx * 0.73f,
                )
                bodyList.add(body)
                bodyByTag[body.tag.lowercase()] = body
            }
        }

        // Default zoom frames every occupied ring inside a portrait phone viewport without edge clipping
        val defaultZoom = defaultZoomForSatelliteCount(count)
        targetCameraX = 0f
        targetCameraY = 0f
        targetCameraZoom = defaultZoom
        panVelX = 0f
        panVelY = 0f
        if (animateWarp) {
            cameraZoom = defaultZoom + 0.24f
            spawnShockwave(0f, 0f, 440f, 0.78f, ShockwaveKind.WARP, 0xFF7DD3FC.toInt())
        } else {
            cameraX = 0f
            cameraY = 0f
            cameraZoom = defaultZoom
        }
    }

    fun markExplored(tag: String, burstColor: Int = 0xFF38BDF8.toInt()) {
        val body = findBody(tag) ?: return
        body.isExplored = true
        body.targetFogVeilAlpha = 0f
        body.highlightPulse = 1f
        spawnShockwave(body.x, body.y, body.baseRadius * 5.2f, 0.75f, ShockwaveKind.FOG_CLEAR, burstColor)
        spawnSparks(body.x, body.y, 18, burstColor, 190f)
    }

    fun triggerSonarPing(color: Int = 0xFFFBBF24.toInt()) {
        sonarActiveProgress = 0f
        spawnShockwave(0f, 0f, 480f, 1.15f, ShockwaveKind.SONAR, color)
        for (i in bodyList.indices) {
            val b = bodyList[i]
            if (!b.isCore && !b.isExplored) {
                b.highlightPulse = 1f
            }
        }
    }

    fun triggerFusionBurst(tagA: String, tagB: String, colorA: Int, colorB: Int) {
        val a = findBody(tagA)
        val b = findBody(tagB)
        val mx = if (a != null && b != null) (a.x + b.x) * 0.5f else 0f
        val my = if (a != null && b != null) (a.y + b.y) * 0.5f else 0f
        spawnShockwave(mx, my, 380f, 0.72f, ShockwaveKind.FUSION, colorA)
        spawnShockwave(mx, my, 240f, 0.52f, ShockwaveKind.FUSION, colorB)
        spawnSparks(mx, my, 26, colorA, 260f)
        spawnSparks(mx, my, 18, colorB, 210f)
        a?.let { it.highlightPulse = 1f }
        b?.let { it.highlightPulse = 1f }
    }

    fun screenToWorldX(screenX: Float, viewCenterX: Float): Float =
        (screenX - viewCenterX) / cameraZoom + cameraX

    fun screenToWorldY(screenY: Float, viewCenterY: Float): Float =
        (screenY - viewCenterY) / cameraZoom + cameraY

    fun worldToScreenX(worldX: Float, viewCenterX: Float): Float =
        (worldX - cameraX) * cameraZoom + viewCenterX

    fun worldToScreenY(worldY: Float, viewCenterY: Float): Float =
        (worldY - cameraY) * cameraZoom + viewCenterY

    fun hitTest(worldX: Float, worldY: Float, hitSlopWorld: Float = 16f): Body? {
        // Test dragged/satellites top-down before core so overlapping drag targets feel natural
        var best: Body? = null
        var bestDist = Float.MAX_VALUE
        for (i in bodyList.lastIndex downTo 0) {
            val b = bodyList[i]
            val r = b.baseRadius * b.currentScale + hitSlopWorld
            val d = hypot(worldX - b.x, worldY - b.y)
            if (d <= r && d < bestDist) {
                best = b
                bestDist = d
            }
        }
        return best
    }

    fun beginDrag(tag: String, worldX: Float, worldY: Float): Boolean {
        val body = findBody(tag) ?: return false
        draggedTag = body.tag
        dragTargetWorldX = worldX
        dragTargetWorldY = worldY
        panVelX = 0f
        panVelY = 0f
        return true
    }

    fun updateDrag(worldX: Float, worldY: Float) {
        if (draggedTag == null) return
        dragTargetWorldX = worldX
        dragTargetWorldY = worldY
    }

    /**
     * Ends star drag. Returns a locked [FusionCandidate] when released inside the fusion lock zone.
     */
    fun endDrag(): FusionCandidate? {
        val candidate = fusionCandidate?.takeIf { it.isLocked }
        draggedTag = null
        fusionCandidate = null
        return candidate
    }

    fun panByScreenDelta(dxScreen: Float, dyScreen: Float) {
        val dxWorld = -dxScreen / cameraZoom
        val dyWorld = -dyScreen / cameraZoom
        targetCameraX = (targetCameraX + dxWorld).coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
        targetCameraY = (targetCameraY + dyWorld).coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
        cameraX = targetCameraX
        cameraY = targetCameraY
        panVelX = 0f
        panVelY = 0f
    }

    fun flingCamera(velXScreenPerSec: Float, velYScreenPerSec: Float) {
        panVelX = (-velXScreenPerSec / cameraZoom).coerceIn(-1400f, 1400f)
        panVelY = (-velYScreenPerSec / cameraZoom).coerceIn(-1400f, 1400f)
    }

    fun zoomAroundScreenPoint(
        scaleFactor: Float,
        focalScreenX: Float,
        focalScreenY: Float,
        viewCenterX: Float,
        viewCenterY: Float,
    ) {
        val worldBeforeX = screenToWorldX(focalScreenX, viewCenterX)
        val worldBeforeY = screenToWorldY(focalScreenY, viewCenterY)
        val nextZoom = (targetCameraZoom * scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        cameraZoom = nextZoom
        targetCameraZoom = nextZoom
        val nextCamX = worldBeforeX - (focalScreenX - viewCenterX) / nextZoom
        val nextCamY = worldBeforeY - (focalScreenY - viewCenterY) / nextZoom
        cameraX = nextCamX.coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
        cameraY = nextCamY.coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
        targetCameraX = cameraX
        targetCameraY = cameraY
    }

    fun focusCameraOn(tag: String?, zoom: Float = 1.02f) {
        val b = tag?.let(::findBody)
        if (b != null) {
            targetCameraX = (b.x * 0.42f).coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
            targetCameraY = (b.y * 0.42f).coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
            targetCameraZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        } else {
            resetCamera()
        }
        panVelX = 0f
        panVelY = 0f
    }

    fun resetCamera() {
        targetCameraX = 0f
        targetCameraY = 0f
        targetCameraZoom = defaultZoomForSatelliteCount(max(0, bodyList.size - 1))
        panVelX = 0f
        panVelY = 0f
    }

    private fun defaultZoomForSatelliteCount(satelliteCount: Int): Float = when {
        satelliteCount >= 14 -> DEFAULT_ZOOM_TRIPLE
        satelliteCount > 6 -> DEFAULT_ZOOM_WIDE
        else -> DEFAULT_ZOOM_COMPACT
    }

    /**
     * Returns true while any interactive gesture, inertia, camera spring, warp bloom, fog dissolve,
     * shockwave, or spark burst needs full 120Hz cadence; false when only ambient orbital drift runs.
     */
    fun hasHighFrequencyActivity(): Boolean {
        if (draggedTag != null || activeShockwaves.isNotEmpty() || activeSparks.isNotEmpty() || sonarActiveProgress >= 0f) {
            return true
        }
        if (hypot(panVelX, panVelY) > 6f) return true
        if (abs(targetCameraX - cameraX) > 0.5f ||
            abs(targetCameraY - cameraY) > 0.5f ||
            abs(targetCameraZoom - cameraZoom) > 0.002f
        ) {
            return true
        }
        for (i in bodyList.indices) {
            val b = bodyList[i]
            if (b.spawnProgress < 0.995f || b.highlightPulse > 0.01f || b.dragLift > 0.01f) return true
            if (abs(b.fogVeilAlpha - b.targetFogVeilAlpha) > 0.015f) return true
            if (hypot(b.vx, b.vy) > 14f) return true
        }
        return false
    }

    fun step(rawDtSec: Float) {
        val dt = rawDtSec.coerceIn(0.001f, 0.033f)
        elapsedTimeSec += dt

        // 1. Camera pan inertia + exponential spring chase
        if (hypot(panVelX, panVelY) > 6f) {
            targetCameraX = (targetCameraX + panVelX * dt).coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
            targetCameraY = (targetCameraY + panVelY * dt).coerceIn(-MAX_CAMERA_PAN, MAX_CAMERA_PAN)
            val decay = exp(-5.4f * dt)
            panVelX *= decay
            panVelY *= decay
        } else {
            panVelX = 0f
            panVelY = 0f
        }
        val camAlpha = 1f - exp(-10.5f * dt)
        cameraX += (targetCameraX - cameraX) * camAlpha
        cameraY += (targetCameraY - cameraY) * camAlpha
        cameraZoom += (targetCameraZoom - cameraZoom) * camAlpha

        // 2. Active star physics: radial orbital spring + pairwise Coulomb repulsion + drag fusion
        val activeDragTag = draggedTag
        var draggedBody: Body? = null
        val n = bodyList.size

        for (i in 0 until n) {
            val b = bodyList[i]
            if (b.spawnDelay > 0f) {
                b.spawnDelay = max(0f, b.spawnDelay - dt)
            } else if (b.spawnProgress < 1f) {
                b.spawnProgress = min(1f, b.spawnProgress + dt * 3.1f)
            }

            // Smooth fog veil transition + highlight pulse decay
            b.fogVeilAlpha += (b.targetFogVeilAlpha - b.fogVeilAlpha) * (1f - exp(-7f * dt))
            if (b.highlightPulse > 0f) {
                b.highlightPulse = max(0f, b.highlightPulse - dt * 1.15f)
            }

            val isDragged = activeDragTag != null && b.tag.equals(activeDragTag, ignoreCase = true)
            if (isDragged) draggedBody = b
            val desiredLift = if (isDragged) 1f else 0f
            b.dragLift += (desiredLift - b.dragLift) * (1f - exp(-16f * dt))

            val easeSpawn = easeOutBack(b.spawnProgress)
            val desiredScale = b.targetScale * easeSpawn * (1f + 0.20f * b.dragLift)
            b.currentScale += (desiredScale - b.currentScale) * (1f - exp(-14f * dt))

            if (isDragged) {
                // Tight spring tracking finger so dragging feels responsive yet organic
                val follow = 1f - exp(-28f * dt)
                val nextX = b.x + (dragTargetWorldX - b.x) * follow
                val nextY = b.y + (dragTargetWorldY - b.y) * follow
                b.vx = (nextX - b.x) / dt
                b.vy = (nextY - b.y) / dt
                b.x = nextX
                b.y = nextY
                continue
            }

            if (b.isCore) {
                // Core star stays softly anchored at origin with elastic return after drag
                val ax = -b.x * CORE_ANCHOR_K
                val ay = -b.y * CORE_ANCHOR_K
                b.vx = (b.vx + ax * dt) * exp(-9.5f * dt)
                b.vy = (b.vy + ay * dt) * exp(-9.5f * dt)
                b.x += b.vx * dt
                b.y += b.vy * dt
                continue
            }

            // Gentle co-rotating orbital drift keeps the constellation spacious and alive
            b.orbitAngle += b.orbitSpeed * dt
            val floatOffset = sin(elapsedTimeSec * 1.25f + b.phaseOffset) * 5.0f
            val idealR = b.orbitRadius + floatOffset

            // Smooth spring directly toward the star's portrait-spaced orbital slot
            val slotX = cos(b.orbitAngle) * idealR
            val slotY = sin(b.orbitAngle) * idealR * PORTRAIT_Y_STRETCH
            val fx = (slotX - b.x) * SLOT_SPRING_K
            val fy = (slotY - b.y) * SLOT_SPRING_K

            b.vx = (b.vx + fx * dt) * exp(-DAMPING * dt)
            b.vy = (b.vy + fy * dt) * exp(-DAMPING * dt)
        }

        // 3. Pairwise Coulomb repulsion (skip colliding pair if actively fusing!)
        var bestFusion: FusionCandidate? = null
        if (draggedBody != null) {
            var bestDist = Float.MAX_VALUE
            for (i in 0 until n) {
                val other = bodyList[i]
                if (other === draggedBody) continue
                val d = hypot(other.x - draggedBody.x, other.y - draggedBody.y)
                val combinedR = draggedBody.baseRadius + other.baseRadius
                val attractR = combinedR * FUSION_ATTRACT_MULT
                val lockR = combinedR * FUSION_LOCK_MULT
                if (d < attractR && d < bestDist) {
                    bestDist = d
                    val charge = ((attractR - d) / (attractR - lockR * 0.65f)).coerceIn(0f, 1f)
                    bestFusion = FusionCandidate(
                        draggedTag = draggedBody.tag,
                        targetTag = other.tag,
                        charge = charge,
                        isLocked = d <= lockR,
                        midX = (draggedBody.x + other.x) * 0.5f,
                        midY = (draggedBody.y + other.y) * 0.5f,
                    )
                }
            }
            // Apply subtle magnetic pull on the targeted fusion star
            if (bestFusion != null) {
                val target = findBody(bestFusion.targetTag)
                if (target != null && !target.isCore) {
                    val dx = draggedBody.x - target.x
                    val dy = draggedBody.y - target.y
                    val d = hypot(dx, dy).coerceAtLeast(1f)
                    val pull = bestFusion.charge * 48f
                    target.vx += (dx / d) * pull * dt
                    target.vy += (dy / d) * pull * dt
                }
            }
        }
        fusionCandidate = bestFusion

        for (i in 0 until n) {
            val a = bodyList[i]
            for (j in i + 1 until n) {
                val b = bodyList[j]
                val isFusingPair = bestFusion != null && (
                    (a.tag == bestFusion.draggedTag && b.tag == bestFusion.targetTag) ||
                        (b.tag == bestFusion.draggedTag && a.tag == bestFusion.targetTag)
                    )
                if (isFusingPair) continue

                val dx = b.x - a.x
                val dy = b.y - a.y
                // Elliptical label-aware clearance: slightly taller vertically so a star never covers the label above it
                val scaledDy = dy / 1.16f
                val distSq = dx * dx + scaledDy * scaledDy
                val minDist = a.baseRadius + b.baseRadius + NODE_CLEARANCE
                if (distSq < minDist * minDist) {
                    val dist = sqrt(distSq).coerceAtLeast(0.5f)
                    val overlap = minDist - dist
                    val nx = dx / dist
                    val ny = (scaledDy / dist) * 1.16f
                    val force = overlap * REPULSION_K
                    if (!a.isCore && a !== draggedBody) {
                        a.vx -= nx * force * dt
                        a.vy -= ny * force * dt
                    }
                    if (!b.isCore && b !== draggedBody) {
                        b.vx += nx * force * dt
                        b.vy += ny * force * dt
                    }
                }
            }
        }

        // Integrate velocities for free satellites
        for (i in 0 until n) {
            val b = bodyList[i]
            if (b.isCore || b === draggedBody) continue
            b.x += b.vx * dt
            b.y += b.vy * dt
        }

        // 4. Advance shockwaves & sparks
        if (sonarActiveProgress >= 0f) {
            sonarActiveProgress += dt / 1.15f
            if (sonarActiveProgress > 1f) sonarActiveProgress = -1f
        }

        var swIdx = activeShockwaves.lastIndex
        while (swIdx >= 0) {
            val sw = activeShockwaves[swIdx]
            sw.progress += dt / sw.durationSec
            if (sw.progress >= 1f) {
                activeShockwaves.removeAt(swIdx)
            }
            swIdx--
        }

        var spIdx = activeSparks.lastIndex
        while (spIdx >= 0) {
            val sp = activeSparks[spIdx]
            sp.life -= dt
            if (sp.life <= 0f) {
                activeSparks.removeAt(spIdx)
            } else {
                sp.vx *= exp(-2.8f * dt)
                sp.vy *= exp(-2.8f * dt)
                sp.x += sp.vx * dt
                sp.y += sp.vy * dt
            }
            spIdx--
        }
    }

    private fun spawnShockwave(
        x: Float,
        y: Float,
        maxRadius: Float,
        durationSec: Float,
        kind: ShockwaveKind,
        color: Int,
    ) {
        if (activeShockwaves.size >= 10) activeShockwaves.removeAt(0)
        activeShockwaves.add(
            Shockwave(
                x = x,
                y = y,
                maxRadius = maxRadius,
                progress = 0f,
                durationSec = durationSec,
                kind = kind,
                color = color,
            ),
        )
    }

    private fun spawnSparks(x: Float, y: Float, count: Int, color: Int, maxSpeed: Float) {
        val baseAngle = elapsedTimeSec * 3.1f
        for (i in 0 until count) {
            if (activeSparks.size >= 72) activeSparks.removeAt(0)
            val frac = i.toFloat() / max(1, count).toFloat()
            val angle = baseAngle + frac * (2f * PI.toFloat()) + sin(i * 1.7f) * 0.25f
            val speed = maxSpeed * (0.42f + ((i * 37) % 100) / 145f)
            val maxLife = 0.45f + ((i * 19) % 100) / 260f
            activeSparks.add(
                Spark(
                    x = x,
                    y = y,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed,
                    life = maxLife,
                    maxLife = maxLife,
                    size = 2.4f + ((i * 13) % 4),
                    color = color,
                ),
            )
        }
    }

    private fun easeOutBack(t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        val c1 = 1.45f
        val c3 = c1 + 1f
        val u = clamped - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    companion object {
        const val CORE_RADIUS = 48f
        const val SATELLITE_MIN_RADIUS = 24f
        const val SATELLITE_MAX_RADIUS = 35f
        const val RING_1_RADIUS = 152f
        const val RING_2_RADIUS = 266f
        const val RING_3_RADIUS = 378f
        const val PORTRAIT_Y_STRETCH = 1.22f
        const val NODE_CLEARANCE = 56f
        const val MIN_ZOOM = 0.40f
        const val MAX_ZOOM = 2.15f
        const val MAX_CAMERA_PAN = 640f

        private const val DEFAULT_ZOOM_TRIPLE = 0.56f
        private const val DEFAULT_ZOOM_WIDE = 0.68f
        private const val DEFAULT_ZOOM_COMPACT = 0.88f
        private const val SLOT_SPRING_K = 10.5f
        private const val CORE_ANCHOR_K = 36f
        private const val REPULSION_K = 40f
        private const val DAMPING = 5.6f
        private const val FUSION_ATTRACT_MULT = 2.25f
        private const val FUSION_LOCK_MULT = 1.28f
    }
}
