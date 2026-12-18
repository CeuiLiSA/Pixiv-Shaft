package ceui.pixiv.ui.developer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * 移植自 React Bits `Lanyard`（`https://reactbits.dev/components/lanyard`）的纯 JVM 3D 刚体与
 * XPBD 弹性挂绳物理引擎：支持入场甩入、手指任意点抓取拖拽、抛甩动量、点击 180° 翻面与微风轻晃。
 *
 * 全程复用 scratch 向量/四元数，120Hz 物理子步迭代零堆分配；不依赖 Android 框架，可直接走 JVM 单测。
 */
internal data class Vec3(
    var x: Float = 0f,
    var y: Float = 0f,
    var z: Float = 0f,
) {
    fun set(x: Float, y: Float, z: Float): Vec3 {
        this.x = x
        this.y = y
        this.z = z
        return this
    }

    fun copy(o: Vec3): Vec3 = set(o.x, o.y, o.z)

    fun add(o: Vec3): Vec3 = set(x + o.x, y + o.y, z + o.z)

    fun sub(o: Vec3): Vec3 = set(x - o.x, y - o.y, z - o.z)

    fun subVectors(a: Vec3, b: Vec3): Vec3 = set(a.x - b.x, a.y - b.y, a.z - b.z)

    fun addScaled(o: Vec3, s: Float): Vec3 = set(x + o.x * s, y + o.y * s, z + o.z * s)

    fun scale(s: Float): Vec3 = set(x * s, y * s, z * s)

    fun negate(): Vec3 = set(-x, -y, -z)

    fun dot(o: Vec3): Float = x * o.x + y * o.y + z * o.z

    fun crossVectors(a: Vec3, b: Vec3): Vec3 {
        val ax = a.x
        val ay = a.y
        val az = a.z
        val bx = b.x
        val by = b.y
        val bz = b.z
        return set(
            ay * bz - az * by,
            az * bx - ax * bz,
            ax * by - ay * bx,
        )
    }

    fun lengthSq(): Float = x * x + y * y + z * z

    fun length(): Float = sqrt(lengthSq())

    fun distanceTo(o: Vec3): Float {
        val dx = x - o.x
        val dy = y - o.y
        val dz = z - o.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    fun normalize(): Vec3 {
        val len = length()
        if (len > 1e-9f) {
            val inv = 1f / len
            x *= inv
            y *= inv
            z *= inv
        }
        return this
    }

    fun setLength(target: Float): Vec3 {
        val len = length()
        if (len > 1e-9f) {
            val s = target / len
            x *= s
            y *= s
            z *= s
        }
        return this
    }

    fun lerpVectors(a: Vec3, b: Vec3, t: Float): Vec3 = set(
        a.x + (b.x - a.x) * t,
        a.y + (b.y - a.y) * t,
        a.z + (b.z - a.z) * t,
    )

    fun applyQuat(q: Quat): Vec3 {
        val vx = x
        val vy = y
        val vz = z
        val qx = q.x
        val qy = q.y
        val qz = q.z
        val qw = q.w
        val ix = qw * vx + qy * vz - qz * vy
        val iy = qw * vy + qz * vx - qx * vz
        val iz = qw * vz + qx * vy - qy * vx
        val iw = -qx * vx - qy * vy - qz * vz
        x = ix * qw + iw * -qx + iy * -qz - iz * -qy
        y = iy * qw + iw * -qy + iz * -qx - ix * -qz
        z = iz * qw + iw * -qz + ix * -qy - iy * -qx
        return this
    }
}

internal data class Quat(
    var x: Float = 0f,
    var y: Float = 0f,
    var z: Float = 0f,
    var w: Float = 1f,
) {
    fun set(x: Float, y: Float, z: Float, w: Float): Quat {
        this.x = x
        this.y = y
        this.z = z
        this.w = w
        return this
    }

    fun copy(o: Quat): Quat = set(o.x, o.y, o.z, o.w)

    fun identity(): Quat = set(0f, 0f, 0f, 1f)

    fun invert(): Quat = set(-x, -y, -z, w)

    fun normalize(): Quat {
        val len = sqrt(x * x + y * y + z * z + w * w)
        if (len > 1e-9f) {
            val inv = 1f / len
            x *= inv
            y *= inv
            z *= inv
            w *= inv
        } else {
            identity()
        }
        return this
    }

    fun setFromAxisAngle(ax: Float, ay: Float, az: Float, angleRad: Float): Quat {
        val half = angleRad * 0.5f
        val s = sin(half)
        return set(ax * s, ay * s, az * s, cos(half))
    }

    fun multiply(b: Quat): Quat {
        val ax = x
        val ay = y
        val az = z
        val aw = w
        val bx = b.x
        val by = b.y
        val bz = b.z
        val bw = b.w
        return set(
            ax * bw + aw * bx + ay * bz - az * by,
            ay * bw + aw * by + az * bx - ax * bz,
            az * bw + aw * bz + ax * by - ay * bx,
            aw * bw - ax * bx - ay * by - az * bz,
        )
    }

    fun premultiply(a: Quat): Quat {
        val ax = a.x
        val ay = a.y
        val az = a.z
        val aw = a.w
        val bx = x
        val by = y
        val bz = z
        val bw = w
        return set(
            ax * bw + aw * bx + ay * bz - az * by,
            ay * bw + aw * by + az * bx - ax * bz,
            az * bw + aw * bz + ax * by - ay * bx,
            aw * bw - ax * bx - ay * by - az * bz,
        )
    }

    /** 将四元数写入列主序 4×4 矩阵（OpenGL 格式）。 */
    fun toMatrix4(out: FloatArray, tx: Float, ty: Float, tz: Float) {
        val x2 = x + x
        val y2 = y + y
        val z2 = z + z
        val xx = x * x2
        val xy = x * y2
        val xz = x * z2
        val yy = y * y2
        val yz = y * z2
        val zz = z * z2
        val wx = w * x2
        val wy = w * y2
        val wz = w * z2

        out[0] = 1f - (yy + zz)
        out[1] = xy + wz
        out[2] = xz - wy
        out[3] = 0f

        out[4] = xy - wz
        out[5] = 1f - (xx + zz)
        out[6] = yz + wx
        out[7] = 0f

        out[8] = xz + wy
        out[9] = yz - wx
        out[10] = 1f - (xx + yy)
        out[11] = 0f

        out[12] = tx
        out[13] = ty
        out[14] = tz
        out[15] = 1f
    }
}

internal enum class LanyardFinish(
    val roughness: Float,
    val metalness: Float,
    val clearcoat: Float,
    val foilStrength: Float,
) {
    GLOSSY(roughness = 0.36f, metalness = 0f, clearcoat = 1f, foilStrength = 0f),
    HOLOGRAPHIC(roughness = 0.28f, metalness = 0.08f, clearcoat = 1f, foilStrength = 1f),
    METALLIC(roughness = 0.30f, metalness = 0.78f, clearcoat = 0.55f, foilStrength = 0.18f),
    MATTE(roughness = 0.84f, metalness = 0f, clearcoat = 0.08f, foilStrength = 0f),
}

internal data class LanyardCardLayout(
    val width: Float = 1.6f,
    val height: Float = 2.25f,
    val cornerRadius: Float = 0.117f,
    val slotWidth: Float = 0.34f,
    val slotHeight: Float = 0.07f,
    val slotY: Float = 2.25f / 2f - 0.13f,
    val ringY: Float = 2.25f / 2f - 0.055f,
    val hangY: Float = (2.25f / 2f - 0.055f) + LanyardPhysics.RING_RADIUS,
)

internal data class LanyardPhysicsParams(
    val gravity: Float = 40f,
    val hold: Float = 40f * 3.85f,
    val stiffness: Float = 40f * 10f * LanyardPhysics.JOINTS,
    val spring: Float = 40f * 0.25f * LanyardPhysics.JOINTS,
    val bandDamping: Float = 40f * 0.19f * LanyardPhysics.JOINTS,
    val linearDrag: Float = 1.0f,
    val angularDrag: Float = 1.732f,
    val air: Float = 0.15f,
    val broadside: Float = 0.5f,
    val spinAir: Float = 0.03f,
    val nodeDrag: Float = 2f,
    val nodeAir: Float = 0.2f,
    val twist: Float = 30f,
    val twistDamping: Float = 3f,
    val grip: Float = 40f,
    val gripDamping: Float = 6f,
    val breeze: Float = 0.45f,
)

internal class LanyardGrab(
    val local: Vec3,
    val rotation: Quat,
    val reach: Float,
    val from: Vec3,
    val target: Vec3,
)

internal class LanyardBody {
    val position = Vec3()
    val previous = Vec3()
    val velocity = Vec3()
    val quaternion = Quat()
    val previousQuaternion = Quat()
    val angular = Vec3()
    var mass: Float = 1f
    val inverseInertia = Vec3(1f, 1f, 1f)
    val hang = Vec3()
}

internal data class LanyardPickResult(
    val worldPoint: Vec3,
    val distance: Float,
)

/**
 * 完整的 3D 工牌与弹性挂绳物理仿真状态。
 * 坐标系：右手系，+X 向右，+Y 向上，+Z 朝向相机（与 React Bits / Three.js 完全一致）。
 */
internal class LanyardPhysics(
    val layout: LanyardCardLayout = LanyardCardLayout(),
) {
    val nodes = Array(JOINTS + 1) { Vec3() }
    val previous = Array(JOINTS + 1) { Vec3() }
    val velocities = Array(JOINTS + 1) { Vec3() }
    val lengths = FloatArray(JOINTS)
    val impulses = FloatArray(JOINTS)
    val anchor = Vec3()
    val body = LanyardBody()

    var rest: Float = 0.5f
    var grab: LanyardGrab? = null
    var turn: Float = 0f
    var twist: Float = 0f
    var twistRaw: Float = 0f
    var calm: Float = 0f
    var elapsedTime: Float = 0f

    // 透视相机参数（与 Lanyard.jsx frameView 完全对齐）
    var cameraZ: Float = 8.5f
        private set
    var cameraAspect: Float = 0.5f
        private set
    var viewHeight: Float = 4.0f
        private set
    var viewWidth: Float = 2.0f
        private set
    var strapScale: Float = STRAP_WIDTH * 0.65f
        private set

    // 挂绳采样与扣具姿态输出（供 GL 渲染复用）
    val bandPoints = Array(SAMPLES) { Vec3() }
    val bandSides = Array(SAMPLES) { Vec3() }
    val clampPosition = Vec3()
    val clampMatrix = FloatArray(16)

    // Scratch 缓冲（零 GC）
    private val a = Vec3()
    private val b = Vec3()
    private val c = Vec3()
    private val d = Vec3()
    private val e = Vec3()
    private val f = Vec3()
    private val g = Vec3()
    private val pin = Vec3()
    private val qScratch = Quat()
    private val rScratch = Quat()
    private val mouth = Vec3()
    private val tuck = Vec3()
    private val workTangent = Vec3()
    private val workToCamera = Vec3()
    private val workUp = Vec3()
    private val workAcross = Vec3()
    private val workFacing = Vec3()
    private val workEnd = Vec3()
    private val splineControls = Array(JOINTS + 3) { Vec3() }
    private val splineLengths = FloatArray(SPLINE_ARC_STEPS + 1)
    private val splineTmp = Vec3()

    private var placed = false

    fun frameViewport(widthPx: Int, heightPx: Int, intro: Boolean, forceReset: Boolean = false) {
        val aspect = widthPx.coerceAtLeast(1).toFloat() / heightPx.coerceAtLeast(1).toFloat()
        cameraAspect = aspect

        // 竖屏手机上卡片占屏宽约 64%~68%、留足上方挂绳与底部材质切换栏空间
        var vh = layout.height / CARD_VIEW_SIZE
        val minimumWidth = layout.width / 0.66f
        if (vh * aspect < minimumWidth) {
            vh = minimumWidth / aspect
        }
        viewHeight = vh
        viewWidth = vh * aspect
        cameraZ = (vh * 0.5f) / tan((FOV_DEG * PI / 360.0).toFloat())

        val anchorY = vh * 0.5f + 0.25f
        val cardTop = vh * 0.5f - vh * STRAP_DROP_FRACTION
        val hangTop = cardTop + (layout.hangY - layout.height * 0.5f)
        anchor.set(0f, anchorY, 0f)
        configureBody((anchorY - hangTop).coerceAtLeast(0.5f))
        nodes[0].copy(anchor)
        previous[0].copy(anchor)

        if (!placed || forceReset) {
            placeHanging(intro)
            placed = true
        }
    }

    private fun configureBody(strapLength: Float) {
        rest = strapLength / JOINTS
        val w = layout.width
        val h = layout.height
        val t = THICKNESS + BEVEL * 2f
        body.mass = 1f
        body.inverseInertia.set(
            12f / (h * h + t * t),
            12f / (w * w + t * t),
            12f / (w * w + h * h),
        )
        body.hang.set(0f, layout.hangY, 0f)
    }

    fun placeHanging(intro: Boolean) {
        grab = null
        nodes[0].copy(anchor)
        for (i in 1..JOINTS) {
            nodes[i].copy(nodes[i - 1])
            if (intro) {
                nodes[i].x += rest
            } else {
                nodes[i].y -= rest
            }
        }
        body.quaternion.identity()
        if (intro) {
            body.quaternion.setFromAxisAngle(0f, 0f, 1f, (PI / 2.0).toFloat())
        }
        body.hang.set(0f, layout.hangY, 0f)
        a.copy(body.hang).applyQuat(body.quaternion)
        body.position.copy(nodes[JOINTS]).sub(a)
        body.previous.copy(body.position)
        body.previousQuaternion.copy(body.quaternion)
        body.velocity.set(0f, 0f, 0f)
        body.angular.set(0f, 0f, 0f)
        for (i in 0..JOINTS) {
            previous[i].copy(nodes[i])
            velocities[i].set(0f, 0f, 0f)
        }
        lengths.fill(rest)
        turn = 0f
        twist = 0f
        twistRaw = 0f
        calm = 0f
    }

    fun step(dtRaw: Float, params: LanyardPhysicsParams) {
        val dt = dtRaw.coerceIn(1f / 240f, 1f / 30f)
        elapsedTime += dt
        val steps = max(1, ceil((dt / MAX_STEP - 1e-6f).toDouble()).toInt())
        val h = dt / steps
        val windX = params.breeze * (sin(elapsedTime * 0.53f) * 0.7f + sin(elapsedTime * 1.31f + 1.7f) * 0.3f) * 3f
        val windZ = params.breeze * sin(elapsedTime * 0.37f + 0.6f) * 2f
        val activeGrab = grab
        val nodeDrag = exp(-params.nodeDrag * h)
        val linearDrag = exp(-params.linearDrag * h)
        val angularDrag = exp(-params.angularDrag * h)

        for (s in 0 until steps) {
            for (i in 1 until JOINTS) {
                val v = velocities[i]
                v.y -= params.gravity * h
                v.x += windX * h
                v.z += windZ * h
                previous[i].copy(nodes[i])
                nodes[i].addScaled(v, h)
            }

            body.previous.copy(body.position)
            body.previousQuaternion.copy(body.quaternion)
            val q = body.quaternion
            if (activeGrab != null) {
                qScratch.copy(activeGrab.rotation).multiply(rScratch.copy(q).invert())
                if (qScratch.w < 0f) {
                    qScratch.set(-qScratch.x, -qScratch.y, -qScratch.z, -qScratch.w)
                }
                a.set(qScratch.x, qScratch.y, qScratch.z).scale(2f * params.grip)
                a.addScaled(body.angular, -params.gripDamping)
                body.angular.addScaled(applyInverseInertia(a, b), h)
            }

            val up = a.set(0f, 1f, 0f).applyQuat(q)
            val front = b.set(-up.x * up.z, -up.y * up.z, 1f - up.z * up.z)
            if (front.lengthSq() > 1e-3f) {
                val facing = d.set(0f, 0f, 1f).applyQuat(q)
                val raw = atan2(e.crossVectors(front, facing).dot(up), front.dot(facing))
                var turned = raw - twistRaw
                val twoPi = (PI * 2.0).toFloat()
                if (turned > PI) {
                    turned -= twoPi
                } else if (turned < -PI) {
                    turned += twoPi
                }
                twist += turned
                twistRaw = raw
            }
            if (activeGrab == null) {
                val spin = body.angular.dot(up)
                body.angular.addScaled(up, (params.twist * (turn - twist) - params.twistDamping * spin) * h)
            }

            body.velocity.y -= params.gravity * h
            body.velocity.x += windX * 0.35f * h
            body.velocity.z += windZ * 0.35f * h
            body.position.addScaled(body.velocity, h)
            rotateBody(body.quaternion, f.copy(body.angular).scale(h))

            impulses.fill(0f)
            if (activeGrab != null) {
                pin.lerpVectors(activeGrab.from, activeGrab.target, (s + 1f) / steps.toFloat())
            }
            for (iter in 0 until ITERATIONS) {
                for (i in 0 until JOINTS) solveSegment(i, h, params)
                if (activeGrab != null) solvePin(activeGrab, pin)
            }

            val invH = 1f / h
            for (i in 1 until JOINTS) {
                val v = velocities[i].subVectors(nodes[i], previous[i]).scale(invH * nodeDrag)
                v.scale(1f / (1f + params.nodeAir * v.length() * h))
            }
            body.velocity.subVectors(body.position, body.previous).scale(invH)
            qScratch.copy(body.previousQuaternion).invert().premultiply(body.quaternion)
            val sign = if (qScratch.w < 0f) -1f else 1f
            body.angular.set(qScratch.x, qScratch.y, qScratch.z).scale(2f * invH * sign)

            val normal = a.set(0f, 0f, 1f).applyQuat(body.quaternion)
            val across = body.velocity.dot(normal)
            val along = b.copy(body.velocity).addScaled(normal, -across)
            along.scale(1f / (1f + params.air * along.length() * h))
            body.velocity
                .copy(along)
                .addScaled(normal, across / (1f + params.broadside * abs(across) * h))
                .scale(linearDrag)
            body.angular.scale(angularDrag / (1f + params.spinAir * body.angular.length() * h))

            if (body.velocity.lengthSq() > 3600f) body.velocity.setLength(60f)
            if (body.angular.lengthSq() > 1600f) body.angular.setLength(40f)

            nodes[JOINTS].copy(body.hang).applyQuat(body.quaternion).add(body.position)
            for (i in 0 until JOINTS) {
                lengths[i] = nodes[i].distanceTo(nodes[i + 1])
            }
        }

        if (activeGrab != null) {
            activeGrab.from.copy(activeGrab.target)
        }

        val finiteCheck = body.position.x + body.position.y + body.position.z + body.quaternion.w
        if (!finiteCheck.isFinite()) {
            placeHanging(intro = false)
            return
        }

        var energy = body.velocity.lengthSq() + body.angular.lengthSq() * 0.3f
        for (i in 1 until JOINTS) {
            energy += velocities[i].lengthSq() * 0.05f
        }
        calm = if (energy < 2e-4f) calm + dt else 0f
    }

    /** 根据屏幕归一化坐标 `ndcX ∈ [-1, 1], ndcY ∈ [-1, 1]`（+Y 向上）向 3D 工牌发射拾取射线。 */
    fun pickCard(ndcX: Float, ndcY: Float, touchPadding: Float = 0.22f): LanyardPickResult? {
        val dir = rayDirection(ndcX, ndcY, Vec3())
        val origin = Vec3(0f, 0f, cameraZ)

        val invQ = Quat().copy(body.quaternion).invert()
        val localOrigin = Vec3().subVectors(origin, body.position).applyQuat(invQ)
        val localDir = Vec3().copy(dir).applyQuat(invQ)
        if (abs(localDir.z) < 1e-5f) return null
        val t = -localOrigin.z / localDir.z
        if (t <= 0.1f) return null

        val hitX = localOrigin.x + localDir.x * t
        val hitY = localOrigin.y + localDir.y * t
        val halfW = layout.width * 0.5f + touchPadding
        val halfH = layout.height * 0.5f + touchPadding
        if (abs(hitX) > halfW || abs(hitY) > halfH) return null

        val worldHit = Vec3(
            origin.x + dir.x * t,
            origin.y + dir.y * t,
            origin.z + dir.z * t,
        )
        return LanyardPickResult(worldHit, t)
    }

    fun beginGrab(ndcX: Float, ndcY: Float): LanyardPickResult? {
        val hit = pickCard(ndcX, ndcY) ?: return null
        val invQ = Quat().copy(body.quaternion).invert()
        val local = Vec3().subVectors(hit.worldPoint, body.position).applyQuat(invQ)
        grab = LanyardGrab(
            local = local,
            rotation = Quat().copy(body.quaternion),
            reach = hit.distance,
            from = Vec3().copy(hit.worldPoint),
            target = Vec3().copy(hit.worldPoint),
        )
        calm = 0f
        return hit
    }

    fun moveGrab(ndcX: Float, ndcY: Float) {
        val active = grab ?: return
        val dir = rayDirection(ndcX, ndcY, a)
        active.target.set(
            dir.x * active.reach,
            dir.y * active.reach,
            cameraZ + dir.z * active.reach,
        )
        // 限制极远拖拽距离，避免把卡片拉出视野外
        val maxStretch = rest * JOINTS * 2.2f + layout.height
        val dx = active.target.x - anchor.x
        val dy = active.target.y - anchor.y
        val dz = active.target.z - anchor.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        if (dist > maxStretch && dist > 1e-5f) {
            val s = maxStretch / dist
            active.target.set(anchor.x + dx * s, anchor.y + dy * s, anchor.z + dz * s)
        }
        calm = 0f
    }

    fun endGrab(shouldFlip: Boolean, pressWorldPoint: Vec3?) {
        grab = null
        if (shouldFlip && pressWorldPoint != null) {
            flip(pressWorldPoint)
        }
        calm = 0f
    }

    fun flip(worldPoint: Vec3) {
        val up = a.set(0f, 1f, 0f).applyQuat(body.quaternion)
        var direction = if (turn > 0f) -1f else 1f
        if (turn == 0f) {
            val away = c.set(worldPoint.x, worldPoint.y, worldPoint.z - cameraZ).normalize()
            val rel = b.subVectors(worldPoint, body.position)
            direction = if (d.crossVectors(rel, away).dot(up) < 0f) -1f else 1f
        }
        turn = if (turn == 0f) (PI * direction).toFloat() else 0f
        body.angular.addScaled(up, FLIP_SPIN * direction)
        calm = 0f
    }

    fun flipCenter() {
        val up = a.set(0f, 1f, 0f).applyQuat(body.quaternion)
        val direction = if (turn > 0f) -1f else 1f
        turn = if (turn == 0f) (PI * direction).toFloat() else 0f
        body.angular.addScaled(up, FLIP_SPIN * direction)
        calm = 0f
    }

    /**
     * 更新 72 点 Centripetal Catmull-Rom 织带采样点、顶点缓冲（position/normal/uv）与金属扣具变换矩阵。
     * 直接写入预先分配的 [bandVertices]（stride = 8 float: px, py, pz, nx, ny, nz, u, v），零 GC。
     */
    fun updateBandAndClamp(bandVertices: FloatArray, tileRatio: Float) {
        val hang = nodes[JOINTS]
        val reach = EYELET_RADIUS + CLAMP_BODY + 0.05f
        var guide = JOINTS - 1
        while (guide > 0 && nodes[guide].distanceTo(hang) < reach * 1.1f) {
            guide--
        }
        val axis = workUp.subVectors(nodes[guide], hang)
        if (axis.lengthSq() < 1e-8f) {
            axis.set(0f, 1f, 0f).applyQuat(body.quaternion)
        }
        axis.normalize()
        mouth.copy(hang).addScaled(axis, reach)
        tuck.copy(hang).addScaled(axis, EYELET_RADIUS + CLAMP_BODY * 0.35f)

        var controlCount = 0
        for (i in 0..guide) {
            splineControls[controlCount++].copy(nodes[i])
        }
        splineControls[controlCount++].copy(mouth)
        splineControls[controlCount++].copy(tuck)

        val curveLength = sampleCentripetalSpline(controlCount)
        val held = (1f - mouth.distanceTo(tuck) / max(curveLength, 0.001f)).coerceAtLeast(0.05f)
        val restLength = rest * JOINTS
        val repeats = restLength / max(strapScale * tileRatio, 0.001f)
        val dynamicWidth = strapScale / max(1f, curveLength / max(restLength, 0.001f)).pow(0.35f)

        for (i in 0 until SAMPLES) {
            val prevIdx = max(0, i - 1)
            val nextIdx = min(SAMPLES - 1, i + 1)
            workTangent.subVectors(bandPoints[nextIdx], bandPoints[prevIdx])
            if (workTangent.lengthSq() < 1e-12f) workTangent.set(0f, -1f, 0f)
            workTangent.normalize()

            workToCamera.set(-bandPoints[i].x, -bandPoints[i].y, cameraZ - bandPoints[i].z).normalize()
            val side = bandSides[i].crossVectors(workToCamera, workTangent)
            if (side.lengthSq() < 1e-10f) {
                if (i > 0) side.copy(bandSides[i - 1]) else side.set(1f, 0f, 0f)
            }
            side.normalize()
            if (i > 0 && side.dot(bandSides[i - 1]) < 0f) side.negate()

            val tNorm = i.toFloat() / (SAMPLES - 1).toFloat()
            val angle = -twist * min(1f, tNorm / held).pow(1.3f)
            workFacing.crossVectors(workTangent, side)
            val cosA = cos(angle)
            val sinA = sin(angle)
            workAcross.set(
                side.x * cosA + workFacing.x * sinA,
                side.y * cosA + workFacing.y * sinA,
                side.z * cosA + workFacing.z * sinA,
            )
            workFacing.crossVectors(workTangent, workAcross)

            val p = bandPoints[i]
            // Android GLUtils.texImage2D 不做 flipY（Bitmap y=0 在 v=0），自上而下需让 v 从 0 递增到 repeats，
            // 才能保证织带上的 Shaft 蜗牛 Logo 正向直立。
            val vCoord = tNorm * repeats
            for (col in 0 until BAND_COLUMNS.size) {
                val idx = (i * BAND_COLUMNS.size + col) * 8
                val offset = (BAND_COLUMNS[col] - 0.5f) * dynamicWidth
                val bendCos = BAND_BEND_COS[col]
                val bendSin = BAND_BEND_SIN[col]
                bandVertices[idx] = p.x + workAcross.x * offset
                bandVertices[idx + 1] = p.y + workAcross.y * offset
                bandVertices[idx + 2] = p.z + workAcross.z * offset
                bandVertices[idx + 3] = workFacing.x * bendCos + workAcross.x * bendSin
                bandVertices[idx + 4] = workFacing.y * bendCos + workAcross.y * bendSin
                bandVertices[idx + 5] = workFacing.z * bendCos + workAcross.z * bendSin
                bandVertices[idx + 6] = BAND_COLUMNS[col]
                bandVertices[idx + 7] = vCoord
            }
        }
        workEnd.copy(workAcross)

        // 计算金属扣具的局部正交基 (across, axis, facing) → 列主序 4×4 矩阵
        workAcross.copy(workEnd).addScaled(axis, -workEnd.dot(axis))
        if (workAcross.lengthSq() < 1e-8f) {
            workAcross.set(1f, 0f, 0f)
        } else {
            workAcross.normalize()
        }
        workFacing.crossVectors(workAcross, axis).normalize()
        clampPosition.copy(hang)

        clampMatrix[0] = workAcross.x
        clampMatrix[1] = workAcross.y
        clampMatrix[2] = workAcross.z
        clampMatrix[3] = 0f

        clampMatrix[4] = axis.x
        clampMatrix[5] = axis.y
        clampMatrix[6] = axis.z
        clampMatrix[7] = 0f

        clampMatrix[8] = workFacing.x
        clampMatrix[9] = workFacing.y
        clampMatrix[10] = workFacing.z
        clampMatrix[11] = 0f

        clampMatrix[12] = hang.x
        clampMatrix[13] = hang.y
        clampMatrix[14] = hang.z
        clampMatrix[15] = 1f
    }

    private fun rayDirection(ndcX: Float, ndcY: Float, out: Vec3): Vec3 {
        val halfH = viewHeight * 0.5f
        val halfW = viewWidth * 0.5f
        return out.set(ndcX * halfW, ndcY * halfH, -cameraZ).normalize()
    }

    private fun applyInverseInertia(vector: Vec3, out: Vec3): Vec3 {
        rScratch.copy(body.quaternion).invert()
        out.copy(vector).applyQuat(rScratch)
        out.set(
            out.x * body.inverseInertia.x,
            out.y * body.inverseInertia.y,
            out.z * body.inverseInertia.z,
        )
        return out.applyQuat(body.quaternion)
    }

    private fun rotateBody(q: Quat, w: Vec3) {
        val qx = q.x
        val qy = q.y
        val qz = q.z
        val qw = q.w
        q.x += 0.5f * (w.x * qw + w.y * qz - w.z * qy)
        q.y += 0.5f * (w.y * qw + w.z * qx - w.x * qz)
        q.z += 0.5f * (w.z * qw + w.x * qy - w.y * qx)
        q.w += 0.5f * (-w.x * qx - w.y * qy - w.z * qz)
        q.normalize()
    }

    private fun bodyWeight(r: Vec3, normal: Vec3): Float {
        c.crossVectors(r, normal)
        return 1f / body.mass + c.dot(applyInverseInertia(c, d))
    }

    private fun pushBody(r: Vec3, impulse: Vec3) {
        body.position.addScaled(impulse, 1f / body.mass)
        rotateBody(body.quaternion, applyInverseInertia(e.crossVectors(r, impulse), f))
    }

    private fun solveSegment(i: Int, h: Float, params: LanyardPhysicsParams) {
        val nodeA = nodes[i]
        val wa = if (i == 0) 0f else NODE_WEIGHT
        val isLast = i == JOINTS - 1
        val r = g
        val nodeB = if (isLast) {
            r.copy(body.hang).applyQuat(body.quaternion)
            b.copy(body.position).add(r)
        } else {
            nodes[i + 1]
        }
        val delta = a.subVectors(nodeB, nodeA)
        val length = delta.length()
        val stretch = length - rest
        if (stretch <= 0f || length < 1e-6f) return
        val normal = delta.scale(1f / length)
        val wb = if (isLast) bodyWeight(r, normal) else NODE_WEIGHT
        val rate = (length - lengths[i]) / h
        val tension = params.hold * tanh((params.stiffness * stretch / params.hold).toDouble()).toFloat() +
            params.spring * stretch +
            params.bandDamping * max(0f, rate)
        val room = tension * h * h - impulses[i]
        if (room <= 0f) return
        val lambda = min(stretch / (wa + wb), room)
        impulses[i] += lambda
        if (wa > 0f) nodeA.addScaled(normal, lambda * wa)
        if (isLast) {
            pushBody(r, normal.scale(-lambda))
        } else {
            nodeB.addScaled(normal, -lambda * wb)
        }
    }

    private fun solvePin(activeGrab: LanyardGrab, target: Vec3) {
        val r = g.copy(activeGrab.local).applyQuat(body.quaternion)
        val delta = a.copy(target).sub(body.position).sub(r)
        val distance = delta.length()
        if (distance < 1e-6f) return
        val normal = delta.scale(1f / distance)
        val lambda = distance / bodyWeight(r, normal)
        pushBody(r, normal.scale(lambda))
    }

    /** 弧长重参数化 Centripetal Catmull-Rom 样条，返回曲线总长。 */
    private fun sampleCentripetalSpline(controlCount: Int): Float {
        var total = 0f
        splineLengths[0] = 0f
        evalCentripetal(controlCount, 0f, splineTmp)
        var prevX = splineTmp.x
        var prevY = splineTmp.y
        var prevZ = splineTmp.z
        for (k in 1..SPLINE_ARC_STEPS) {
            val u = k.toFloat() / SPLINE_ARC_STEPS.toFloat()
            evalCentripetal(controlCount, u, splineTmp)
            val dx = splineTmp.x - prevX
            val dy = splineTmp.y - prevY
            val dz = splineTmp.z - prevZ
            total += sqrt(dx * dx + dy * dy + dz * dz)
            splineLengths[k] = total
            prevX = splineTmp.x
            prevY = splineTmp.y
            prevZ = splineTmp.z
        }

        val safeTotal = max(total, 1e-5f)
        var cursor = 0
        for (i in 0 until SAMPLES) {
            val targetDist = (i.toFloat() / (SAMPLES - 1).toFloat()) * safeTotal
            while (cursor < SPLINE_ARC_STEPS - 1 && splineLengths[cursor + 1] < targetDist) {
                cursor++
            }
            val l0 = splineLengths[cursor]
            val l1 = splineLengths[cursor + 1]
            val frac = if (l1 > l0 + 1e-6f) (targetDist - l0) / (l1 - l0) else 0f
            val u = (cursor + frac) / SPLINE_ARC_STEPS.toFloat()
            evalCentripetal(controlCount, u, bandPoints[i])
        }
        return total
    }

    private fun evalCentripetal(count: Int, uRaw: Float, out: Vec3) {
        val segs = count - 1
        if (segs <= 0) {
            out.copy(splineControls[0])
            return
        }
        val scaled = uRaw.coerceIn(0f, 1f) * segs
        var seg = scaled.toInt()
        if (seg >= segs) seg = segs - 1
        val localT = (scaled - seg).coerceIn(0f, 1f)

        val p1 = splineControls[seg]
        val p2 = splineControls[seg + 1]
        val p0 = if (seg > 0) {
            splineControls[seg - 1]
        } else {
            a.set(
                p1.x * 2f - p2.x,
                p1.y * 2f - p2.y,
                p1.z * 2f - p2.z,
            )
        }
        val p3 = if (seg + 2 < count) {
            splineControls[seg + 2]
        } else {
            b.set(
                p2.x * 2f - p1.x,
                p2.y * 2f - p1.y,
                p2.z * 2f - p1.z,
            )
        }

        var dt0 = sqrt(p0.distanceTo(p1).coerceAtLeast(1e-6f))
        var dt1 = sqrt(p1.distanceTo(p2).coerceAtLeast(1e-6f))
        var dt2 = sqrt(p2.distanceTo(p3).coerceAtLeast(1e-6f))
        if (dt1 < 1e-4f) dt1 = 1f
        if (dt0 < 1e-4f) dt0 = dt1
        if (dt2 < 1e-4f) dt2 = dt1

        out.set(
            cubicHermite(p0.x, p1.x, p2.x, p3.x, dt0, dt1, dt2, localT),
            cubicHermite(p0.y, p1.y, p2.y, p3.y, dt0, dt1, dt2, localT),
            cubicHermite(p0.z, p1.z, p2.z, p3.z, dt0, dt1, dt2, localT),
        )
    }

    private fun cubicHermite(
        x0: Float,
        x1: Float,
        x2: Float,
        x3: Float,
        dt0: Float,
        dt1: Float,
        dt2: Float,
        t: Float,
    ): Float {
        var t1 = (x1 - x0) / dt0 - (x2 - x0) / (dt0 + dt1) + (x2 - x1) / dt1
        var t2 = (x2 - x1) / dt1 - (x3 - x1) / (dt1 + dt2) + (x3 - x2) / dt2
        t1 *= dt1
        t2 *= dt1
        val c0 = x1
        val c1 = t1
        val c2 = -3f * x1 + 3f * x2 - 2f * t1 - t2
        val c3 = 2f * x1 - 2f * x2 + t1 + t2
        return c0 + t * (c1 + t * (c2 + t * c3))
    }

    companion object {
        const val JOINTS = 4
        const val SAMPLES = 72
        const val FOV_DEG = 24f
        const val THICKNESS = 0.022f
        const val BEVEL = 0.008f
        const val STRAP_WIDTH = 0.36f
        const val RING_RADIUS = 0.095f
        const val RING_TUBE = 0.015f
        const val EYELET_RADIUS = 0.038f
        const val CLAMP_BODY = 0.155f

        private const val NODE_WEIGHT = 20f
        private const val MAX_STEP = 1f / 960f
        private const val ITERATIONS = 2
        private const val FLIP_SPIN = 9f
        private const val CARD_VIEW_SIZE = 0.56f
        private const val STRAP_DROP_FRACTION = 0.27f
        private const val SPLINE_ARC_STEPS = 96

        val BAND_COLUMNS = floatArrayOf(0f, 0.07f, 0.93f, 1f)
        private val BAND_BEND = floatArrayOf(-0.95f, -0.28f, 0.28f, 0.95f)
        val BAND_BEND_COS = FloatArray(BAND_BEND.size) { cos(BAND_BEND[it]) }
        val BAND_BEND_SIN = FloatArray(BAND_BEND.size) { sin(BAND_BEND[it]) }
    }
}
