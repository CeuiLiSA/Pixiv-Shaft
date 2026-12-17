package ceui.pixiv.ui.developer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 程序化 3D 网格生成器（纯 JVM 数学，输出 OpenGL ES 2.0 交错顶点格式 `px, py, pz, nx, ny, nz, u, v`）：
 * - 带真实顶部挂绳开槽（slot hole）与圆角斜边的工牌本体 + 正背面 UV 平面；
 * - 穿过卡槽的金属圆环（Torus）；
 * - 连接织带的金属夹扣（Clamp）与挂耳圆环（Eyelet）；
 * - 织带索引缓冲（72×4 网格）。
 */
internal class LanyardMeshData(
    val vertices: FloatArray,
    val indices: ShortArray,
)

internal object LanyardGeometry {

    const val FLOATS_PER_VERTEX = 8

    /** 构建正/背面卡片平面（含真实顶部挂绳孔洞，UV 精确映射 `[0,1]×[0,1]`，y 朝下贴合 Android Bitmap）。 */
    fun buildCardFace(layout: LanyardCardLayout, isFront: Boolean): LanyardMeshData {
        val outer = sampleRoundedRect(
            cx = 0f,
            cy = 0f,
            w = layout.width - LanyardPhysics.BEVEL * 1.4f,
            h = layout.height - LanyardPhysics.BEVEL * 1.4f,
            r = max(layout.cornerRadius - LanyardPhysics.BEVEL * 0.7f, 0.01f),
            cornerSteps = 10,
        )
        val hole = sampleRoundedRect(
            cx = 0f,
            cy = layout.slotY,
            w = layout.slotWidth + LanyardPhysics.BEVEL * 0.8f,
            h = layout.slotHeight + LanyardPhysics.BEVEL * 0.8f,
            r = (layout.slotHeight + LanyardPhysics.BEVEL * 0.8f) * 0.5f,
            cornerSteps = 10,
        )
        // 外环与孔洞均按相同点数（44 点）从右中点逆时针采样，直接做星形拓扑环带连面，保证零退化且无孔洞遮挡
        val count = outer.size / 2
        val halfZ = LanyardPhysics.THICKNESS * 0.5f + LanyardPhysics.BEVEL + 0.0008f
        val z = if (isFront) halfZ else -halfZ
        val nz = if (isFront) 1f else -1f

        val verts = FloatArray(count * 2 * FLOATS_PER_VERTEX)
        for (i in 0 until count) {
            val ox = outer[i * 2]
            val oy = outer[i * 2 + 1]
            val hx = hole[i * 2]
            val hy = hole[i * 2 + 1]
            putCardVertex(verts, i, ox, oy, z, nz, layout, isFront)
            putCardVertex(verts, count + i, hx, hy, z, nz, layout, isFront)
        }

        val indices = ShortArray(count * 6)
        var ptr = 0
        for (i in 0 until count) {
            val next = (i + 1) % count
            val o0 = i
            val o1 = next
            val h0 = count + i
            val h1 = count + next
            if (isFront) {
                indices[ptr++] = o0.toShort()
                indices[ptr++] = o1.toShort()
                indices[ptr++] = h0.toShort()
                indices[ptr++] = o1.toShort()
                indices[ptr++] = h1.toShort()
                indices[ptr++] = h0.toShort()
            } else {
                indices[ptr++] = o0.toShort()
                indices[ptr++] = h0.toShort()
                indices[ptr++] = o1.toShort()
                indices[ptr++] = o1.toShort()
                indices[ptr++] = h0.toShort()
                indices[ptr++] = h1.toShort()
            }
        }
        return LanyardMeshData(verts, indices)
    }

    /** 构建卡片厚边（外缘斜边 + 内孔壁），让卡片翻面与倾斜时呈现立体厚度高光。 */
    fun buildCardEdges(layout: LanyardCardLayout): LanyardMeshData {
        val outerFlat = sampleRoundedRect(
            cx = 0f,
            cy = 0f,
            w = layout.width - LanyardPhysics.BEVEL * 1.4f,
            h = layout.height - LanyardPhysics.BEVEL * 1.4f,
            r = max(layout.cornerRadius - LanyardPhysics.BEVEL * 0.7f, 0.01f),
            cornerSteps = 10,
        )
        val outerMid = sampleRoundedRect(
            cx = 0f,
            cy = 0f,
            w = layout.width,
            h = layout.height,
            r = layout.cornerRadius,
            cornerSteps = 10,
        )
        val holeFlat = sampleRoundedRect(
            cx = 0f,
            cy = layout.slotY,
            w = layout.slotWidth + LanyardPhysics.BEVEL * 0.8f,
            h = layout.slotHeight + LanyardPhysics.BEVEL * 0.8f,
            r = (layout.slotHeight + LanyardPhysics.BEVEL * 0.8f) * 0.5f,
            cornerSteps = 10,
        )
        val holeMid = sampleRoundedRect(
            cx = 0f,
            cy = layout.slotY,
            w = layout.slotWidth,
            h = layout.slotHeight,
            r = layout.slotHeight * 0.5f,
            cornerSteps = 10,
        )

        val zFace = LanyardPhysics.THICKNESS * 0.5f + LanyardPhysics.BEVEL
        val zSide = LanyardPhysics.THICKNESS * 0.5f
        val builder = MeshBuilder()

        // 外缘：前斜边 + 中立边 + 后斜边
        appendClosedStrip(builder, outerFlat, zFace, outerMid, zSide, outward = true, nzSign = 0.55f)
        appendClosedStrip(builder, outerMid, zSide, outerMid, -zSide, outward = true, nzSign = 0f)
        appendClosedStrip(builder, outerMid, -zSide, outerFlat, -zFace, outward = true, nzSign = -0.55f)

        // 顶部开槽内壁
        appendClosedStrip(builder, holeFlat, zFace, holeMid, zSide, outward = false, nzSign = 0.45f)
        appendClosedStrip(builder, holeMid, zSide, holeMid, -zSide, outward = false, nzSign = 0f)
        appendClosedStrip(builder, holeMid, -zSide, holeFlat, -zFace, outward = false, nzSign = -0.45f)

        return builder.build()
    }

    /** 构建圆环（金属连接环 & 扣具挂耳），支持绕 Y 轴偏转与 Y 轴平移。 */
    fun buildTorus(
        radius: Float,
        tube: Float,
        radialSegments: Int = 16,
        tubularSegments: Int = 44,
        rotateYRad: Float = 0f,
        offsetY: Float = 0f,
    ): LanyardMeshData {
        val verts = FloatArray((tubularSegments + 1) * (radialSegments + 1) * FLOATS_PER_VERTEX)
        val indices = ShortArray(tubularSegments * radialSegments * 6)
        val cosRy = cos(rotateYRad)
        val sinRy = sin(rotateYRad)

        var vPtr = 0
        for (i in 0..tubularSegments) {
            val u = i.toFloat() / tubularSegments.toFloat()
            val phi = u * (PI * 2.0).toFloat()
            val cosP = cos(phi)
            val sinP = sin(phi)
            for (j in 0..radialSegments) {
                val v = j.toFloat() / radialSegments.toFloat()
                val theta = v * (PI * 2.0).toFloat()
                val cosT = cos(theta)
                val sinT = sin(theta)

                val lx = (radius + tube * cosT) * cosP
                val ly = (radius + tube * cosT) * sinP
                val lz = tube * sinT

                val lnx = cosT * cosP
                val lny = cosT * sinP
                val lnz = sinT

                // 绕 Y 轴旋转
                val rx = lx * cosRy + lz * sinRy
                val ry = ly + offsetY
                val rz = -lx * sinRy + lz * cosRy

                val rnx = lnx * cosRy + lnz * sinRy
                val rny = lny
                val rnz = -lnx * sinRy + lnz * cosRy

                verts[vPtr++] = rx
                verts[vPtr++] = ry
                verts[vPtr++] = rz
                verts[vPtr++] = rnx
                verts[vPtr++] = rny
                verts[vPtr++] = rnz
                verts[vPtr++] = u
                verts[vPtr++] = v
            }
        }

        var iPtr = 0
        val stride = radialSegments + 1
        for (i in 0 until tubularSegments) {
            for (j in 0 until radialSegments) {
                val a = i * stride + j
                val b = (i + 1) * stride + j
                val c = (i + 1) * stride + (j + 1)
                val d = i * stride + (j + 1)
                indices[iPtr++] = a.toShort()
                indices[iPtr++] = b.toShort()
                indices[iPtr++] = d.toShort()
                indices[iPtr++] = b.toShort()
                indices[iPtr++] = c.toShort()
                indices[iPtr++] = d.toShort()
            }
        }
        return LanyardMeshData(verts, indices)
    }

    /** 构建连接织带与金属环的立体倒角金属扣具（Clamp + Eyelet 合并为单个 draw call）。 */
    fun buildClampAssembly(strapScale: Float): LanyardMeshData {
        val builder = MeshBuilder()
        val w = strapScale * 1.2f
        val h = LanyardPhysics.CLAMP_BODY
        val halfD = 0.024f
        val bevel = 0.011f
        val centerY = LanyardPhysics.EYELET_RADIUS + h * 0.5f - 0.004f

        val innerRing = sampleRoundedRect(0f, centerY, w - bevel * 2f, h - bevel * 2f, 0.022f, 6)
        val outerRing = sampleRoundedRect(0f, centerY, w, h, 0.030f, 6)

        // 前后盖面
        appendConvexFan(builder, innerRing, centerY, halfD, nz = 1f)
        appendConvexFan(builder, innerRing, centerY, -halfD, nz = -1f)
        // 斜边与厚边
        appendClosedStrip(builder, innerRing, halfD, outerRing, halfD - bevel, outward = true, nzSign = 0.6f)
        appendClosedStrip(builder, outerRing, halfD - bevel, outerRing, -(halfD - bevel), outward = true, nzSign = 0f)
        appendClosedStrip(builder, outerRing, -(halfD - bevel), innerRing, -halfD, outward = true, nzSign = -0.6f)

        // 底部金属挂耳环（Eyelet）
        val eyelet = buildTorus(
            radius = LanyardPhysics.EYELET_RADIUS,
            tube = 0.011f,
            radialSegments = 12,
            tubularSegments = 28,
            rotateYRad = 0f,
            offsetY = 0f,
        )
        builder.appendMesh(eyelet)
        return builder.build()
    }

    /** 预建织带索引缓冲（SAMPLES × 4 网格）。 */
    fun buildBandIndices(samples: Int = LanyardPhysics.SAMPLES): ShortArray {
        val cols = LanyardPhysics.BAND_COLUMNS.size
        val indices = ShortArray((samples - 1) * (cols - 1) * 6)
        var ptr = 0
        for (i in 0 until samples - 1) {
            for (c in 0 until cols - 1) {
                val a = i * cols + c
                indices[ptr++] = a.toShort()
                indices[ptr++] = (a + cols).toShort()
                indices[ptr++] = (a + 1).toShort()
                indices[ptr++] = (a + 1).toShort()
                indices[ptr++] = (a + cols).toShort()
                indices[ptr++] = (a + cols + 1).toShort()
            }
        }
        return indices
    }

    /** 按统一逆时针参数序采样圆角矩形轮廓（4 × (cornerSteps + 1) 个点）。 */
    private fun sampleRoundedRect(
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        r: Float,
        cornerSteps: Int,
    ): FloatArray {
        val rr = min(r, min(w * 0.5f, h * 0.5f)).coerceAtLeast(0.001f)
        val hw = w * 0.5f - rr
        val hh = h * 0.5f - rr
        val ptsPerCorner = cornerSteps + 1
        val out = FloatArray(ptsPerCorner * 4 * 2)
        var ptr = 0

        // 4 个角逆时针：右上 (0..90°)、左上 (90..180°)、左下 (180..270°)、右下 (270..360°)
        val centersX = floatArrayOf(cx + hw, cx - hw, cx - hw, cx + hw)
        val centersY = floatArrayOf(cy + hh, cy + hh, cy - hh, cy - hh)
        val startAngles = floatArrayOf(0f, (PI * 0.5).toFloat(), PI.toFloat(), (PI * 1.5).toFloat())
        val quarter = (PI * 0.5).toFloat()

        for (corner in 0 until 4) {
            val ox = centersX[corner]
            val oy = centersY[corner]
            val a0 = startAngles[corner]
            for (s in 0..cornerSteps) {
                val angle = a0 + quarter * (s.toFloat() / cornerSteps.toFloat())
                out[ptr++] = ox + cos(angle) * rr
                out[ptr++] = oy + sin(angle) * rr
            }
        }
        return out
    }

    private fun putCardVertex(
        out: FloatArray,
        vertexIndex: Int,
        x: Float,
        y: Float,
        z: Float,
        nz: Float,
        layout: LanyardCardLayout,
        isFront: Boolean,
    ) {
        val base = vertexIndex * FLOATS_PER_VERTEX
        val rawU = (x + layout.width * 0.5f) / layout.width
        val u = if (isFront) rawU else 1f - rawU
        val v = 1f - (y + layout.height * 0.5f) / layout.height
        out[base] = x
        out[base + 1] = y
        out[base + 2] = z
        out[base + 3] = 0f
        out[base + 4] = 0f
        out[base + 5] = nz
        out[base + 6] = u.coerceIn(0f, 1f)
        out[base + 7] = v.coerceIn(0f, 1f)
    }

    private fun appendClosedStrip(
        builder: MeshBuilder,
        ringA: FloatArray,
        zA: Float,
        ringB: FloatArray,
        zB: Float,
        outward: Boolean,
        nzSign: Float,
    ) {
        val count = ringA.size / 2
        val base = builder.vertexCount
        for (i in 0 until count) {
            val prev = (i + count - 1) % count
            val next = (i + 1) % count
            val tx = ringA[next * 2] - ringA[prev * 2]
            val ty = ringA[next * 2 + 1] - ringA[prev * 2 + 1]
            // 逆时针轮廓的外法线是 (ty, -tx)
            var nx = if (outward) ty else -ty
            var ny = if (outward) -tx else tx
            var nz = nzSign
            val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-5f)
            nx /= len
            ny /= len
            nz /= len

            builder.addVertex(ringA[i * 2], ringA[i * 2 + 1], zA, nx, ny, nz, 0.5f, 0.5f)
            builder.addVertex(ringB[i * 2], ringB[i * 2 + 1], zB, nx, ny, nz, 0.5f, 0.5f)
        }
        for (i in 0 until count) {
            val next = (i + 1) % count
            val a0 = base + i * 2
            val b0 = a0 + 1
            val a1 = base + next * 2
            val b1 = a1 + 1
            if (outward) {
                builder.addTri(a0, b0, a1)
                builder.addTri(a1, b0, b1)
            } else {
                builder.addTri(a0, a1, b0)
                builder.addTri(a1, b1, b0)
            }
        }
    }

    private fun appendConvexFan(
        builder: MeshBuilder,
        ring: FloatArray,
        centerY: Float,
        z: Float,
        nz: Float,
    ) {
        val count = ring.size / 2
        val centerIdx = builder.addVertex(0f, centerY, z, 0f, 0f, nz, 0.5f, 0.5f)
        val start = builder.vertexCount
        for (i in 0 until count) {
            builder.addVertex(ring[i * 2], ring[i * 2 + 1], z, 0f, 0f, nz, 0.5f, 0.5f)
        }
        for (i in 0 until count) {
            val next = (i + 1) % count
            if (nz > 0f) {
                builder.addTri(centerIdx, start + i, start + next)
            } else {
                builder.addTri(centerIdx, start + next, start + i)
            }
        }
    }

    private class MeshBuilder {
        private val verts = ArrayList<Float>(1024)
        private val inds = ArrayList<Short>(512)

        val vertexCount: Int get() = verts.size / FLOATS_PER_VERTEX

        fun addVertex(
            px: Float,
            py: Float,
            pz: Float,
            nx: Float,
            ny: Float,
            nz: Float,
            u: Float,
            v: Float,
        ): Int {
            val id = vertexCount
            verts.add(px)
            verts.add(py)
            verts.add(pz)
            verts.add(nx)
            verts.add(ny)
            verts.add(nz)
            verts.add(u)
            verts.add(v)
            return id
        }

        fun addTri(a: Int, b: Int, c: Int) {
            inds.add(a.toShort())
            inds.add(b.toShort())
            inds.add(c.toShort())
        }

        fun appendMesh(mesh: LanyardMeshData) {
            val offset = vertexCount
            for (f in mesh.vertices) verts.add(f)
            for (s in mesh.indices) inds.add((s.toInt() + offset).toShort())
        }

        fun build(): LanyardMeshData = LanyardMeshData(
            vertices = verts.toFloatArray(),
            indices = inds.toShortArray(),
        )
    }
}
