package ceui.pixiv.ui.developer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import timber.log.Timber

/**
 * OpenGL ES 2.0 3D 工牌渲染器：
 * - 影棚柔光箱环境反射 + PBR 漫反射/高光/清漆；
 * - 移植自 React Bits `Lanyard.jsx` 的全息彩虹光栅 + Voronoi 碎晶闪粉着色器（`HOLOGRAPHIC` 材质）；
 * - 编织织带微法线 + 丝绒边缘光泽；
 * - 金属圆环、金属扣具与立体斜边工牌。
 */
internal class LanyardGlRenderer(
    private val context: Context,
    private val physics: LanyardPhysics,
    private val simLock: Any,
    private val isDarkTheme: Boolean,
    private val bgColor: Int,
    private val accentColor: Int,
    private val motionEnabledProvider: () -> Boolean,
    private val onIdleStateChanged: (isCalm: Boolean) -> Unit,
) : GLSurfaceView.Renderer {

    @Volatile
    var finish: LanyardFinish = LanyardFinish.HOLOGRAPHIC

    @Volatile
    private var pendingResetIntro: Boolean = false

    @Volatile
    private var resetClockOnNextFrame: Boolean = true

    private var surfaceW = 1
    private var surfaceH = 1
    private var lastFrameNs = 0L
    private var lastReportedCalm = false

    private var bgProg: BgProgram? = null
    private var cardProg: CardProgram? = null
    private var solidProg: SolidProgram? = null
    private var strapProg: StrapProgram? = null

    private var frontTex = 0
    private var backTex = 0
    private var strapTex = 0

    private lateinit var bgQuadBuffer: FloatBuffer
    private lateinit var frontMesh: GlMesh
    private lateinit var backMesh: GlMesh
    private lateinit var edgeMesh: GlMesh
    private lateinit var ringMesh: GlMesh
    private lateinit var clampMesh: GlMesh
    private lateinit var bandIndexBuffer: ShortBuffer
    private var bandIndexCount = 0

    private val bandVertexArray = FloatArray(LanyardPhysics.SAMPLES * LanyardPhysics.BAND_COLUMNS.size * LanyardGeometry.FLOATS_PER_VERTEX)
    private val bandVertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(bandVertexArray.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private val themeColors = LanyardThemeColors.from(accentColor)
    private val bgR = Color.red(bgColor) / 255f
    private val bgG = Color.green(bgColor) / 255f
    private val bgB = Color.blue(bgColor) / 255f
    private val accentR = Color.red(accentColor) / 255f
    private val accentG = Color.green(accentColor) / 255f
    private val accentB = Color.blue(accentColor) / 255f
    private val strapSheenR = Color.red(themeColors.strapSheen) / 255f
    private val strapSheenG = Color.green(themeColors.strapSheen) / 255f
    private val strapSheenB = Color.blue(themeColors.strapSheen) / 255f

    fun requestReplayIntro() {
        pendingResetIntro = true
        resetClockOnNextFrame = true
    }

    /** 仅在从休眠态（RENDERMODE_WHEN_DIRTY）或 onResume 恢复时重置帧时钟，避免拖拽中截断 dt。 */
    fun markClockResetForWake() {
        resetClockOnNextFrame = true
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(bgR, bgG, bgB, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)
        GLES20.glEnable(GLES20.GL_CULL_FACE)
        GLES20.glCullFace(GLES20.GL_BACK)

        bgProg = BgProgram.create(buildProgram(BG_VERT, BG_FRAG))
        cardProg = CardProgram.create(buildProgram(MESH_VERT, CARD_FRAG))
        solidProg = SolidProgram.create(buildProgram(MESH_VERT, SOLID_FRAG))
        strapProg = StrapProgram.create(buildProgram(MESH_VERT, STRAP_FRAG))

        bgQuadBuffer = createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))

        val layout = physics.layout
        frontMesh = uploadMesh(LanyardGeometry.buildCardFace(layout, isFront = true))
        backMesh = uploadMesh(LanyardGeometry.buildCardFace(layout, isFront = false))
        edgeMesh = uploadMesh(LanyardGeometry.buildCardEdges(layout))
        ringMesh = uploadMesh(
            LanyardGeometry.buildTorus(
                radius = LanyardPhysics.RING_RADIUS,
                tube = LanyardPhysics.RING_TUBE,
                radialSegments = 16,
                tubularSegments = 48,
                rotateYRad = (PI * 0.5 - 0.7).toFloat(),
                offsetY = layout.ringY,
            ),
        )
        clampMesh = uploadMesh(LanyardGeometry.buildClampAssembly(physics.strapScale))

        val bandIndices = LanyardGeometry.buildBandIndices()
        bandIndexCount = bandIndices.size
        bandIndexBuffer = createShortBuffer(bandIndices)

        frontTex = uploadBitmap(ShaftCardTextureFactory.createFrontBitmap(context), repeatV = false)
        backTex = uploadBitmap(ShaftCardTextureFactory.createBackBitmap(context), repeatV = false)
        strapTex = uploadBitmap(ShaftCardTextureFactory.createStrapBitmap(context, themeColors), repeatV = true)

        lastFrameNs = System.nanoTime()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceW = width.coerceAtLeast(1)
        surfaceH = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, surfaceW, surfaceH)

        synchronized(simLock) {
            physics.frameViewport(surfaceW, surfaceH, intro = motionEnabledProvider())
            Matrix.perspectiveM(projMatrix, 0, LanyardPhysics.FOV_DEG, physics.cameraAspect, 0.1f, 200f)
            Matrix.setLookAtM(viewMatrix, 0, 0f, 0f, physics.cameraZ, 0f, 0f, 0f, 0f, 1f, 0f)
            Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)
        }
        lastFrameNs = System.nanoTime()
    }

    override fun onDrawFrame(gl: GL10?) {
        val nowNs = System.nanoTime()
        val dt = if (resetClockOnNextFrame || lastFrameNs == 0L) {
            resetClockOnNextFrame = false
            lastReportedCalm = false
            1f / 60f
        } else {
            (nowNs - lastFrameNs) / 1e9f
        }
        lastFrameNs = nowNs

        val motion = motionEnabledProvider()
        val cameraZ: Float
        val isCalm: Boolean

        synchronized(simLock) {
            if (pendingResetIntro) {
                pendingResetIntro = false
                physics.placeHanging(intro = motion)
            }
            val params = if (motion) DEFAULT_PARAMS else REDUCED_MOTION_PARAMS
            physics.step(dt, params)
            physics.body.quaternion.toMatrix4(
                modelMatrix,
                physics.body.position.x,
                physics.body.position.y,
                physics.body.position.z,
            )
            physics.updateBandAndClamp(bandVertexArray, tileRatio = 2f)
            cameraZ = physics.cameraZ
            isCalm = physics.calm > 1.2f && physics.grab == null && params.breeze <= 0f
        }

        if (isCalm != lastReportedCalm) {
            lastReportedCalm = isCalm
            onIdleStateChanged(isCalm)
        }

        bandVertexBuffer.position(0)
        bandVertexBuffer.put(bandVertexArray)
        bandVertexBuffer.position(0)

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        // 1) 背景影棚渐变层（关闭深度写入）
        drawBackdrop()

        // 2) 工牌正面、背面、立体斜边、金属连接环
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)
        val currentFinish = finish
        GLES20.glEnable(GLES20.GL_CULL_FACE)
        drawCardFace(frontMesh, frontTex, currentFinish, cameraZ)
        drawCardFace(backMesh, backTex, currentFinish, cameraZ)
        drawSolidMesh(
            mesh = edgeMesh,
            model = modelMatrix,
            mvp = mvpMatrix,
            baseR = 0.78f,
            baseG = 0.82f,
            baseB = 0.87f,
            metalness = currentFinish.metalness.coerceAtLeast(0.32f),
            roughness = currentFinish.roughness.coerceAtMost(0.30f),
            cameraZ = cameraZ,
        )
        drawSolidMesh(
            mesh = ringMesh,
            model = modelMatrix,
            mvp = mvpMatrix,
            baseR = 0.80f,
            baseG = 0.83f,
            baseB = 0.87f,
            metalness = 1f,
            roughness = 0.20f,
            cameraZ = cameraZ,
        )

        // 3) 金属扣具（Clamp + Eyelet）
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, physics.clampMatrix, 0)
        drawSolidMesh(
            mesh = clampMesh,
            model = physics.clampMatrix,
            mvp = mvpMatrix,
            baseR = 0.78f,
            baseG = 0.81f,
            baseB = 0.86f,
            metalness = 1f,
            roughness = 0.22f,
            cameraZ = cameraZ,
        )

        // 4) 双面弯曲编织挂绳
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        drawStrap(cameraZ)
        GLES20.glEnable(GLES20.GL_CULL_FACE)
    }

    private fun drawBackdrop() {
        val prog = bgProg ?: return
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glUseProgram(prog.handle)
        GLES20.glUniform3f(prog.uBg, bgR, bgG, bgB)
        GLES20.glUniform3f(prog.uAccent, accentR, accentG, accentB)
        GLES20.glUniform1f(prog.uDark, if (isDarkTheme) 1f else 0f)
        GLES20.glUniform1f(prog.uAspect, surfaceW.toFloat() / surfaceH.toFloat())

        GLES20.glEnableVertexAttribArray(prog.aPos)
        GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 0, bgQuadBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(prog.aPos)

        GLES20.glDepthMask(true)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
    }

    private fun drawCardFace(mesh: GlMesh, textureId: Int, look: LanyardFinish, cameraZ: Float) {
        val prog = cardProg ?: return
        GLES20.glUseProgram(prog.handle)
        GLES20.glUniformMatrix4fv(prog.uMvp, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(prog.uModel, 1, false, modelMatrix, 0)
        GLES20.glUniform3f(prog.uCamPos, 0f, 0f, cameraZ)
        GLES20.glUniform1f(prog.uRoughness, look.roughness)
        GLES20.glUniform1f(prog.uMetalness, look.metalness)
        GLES20.glUniform1f(prog.uClearcoat, look.clearcoat)
        GLES20.glUniform1f(prog.uFoilStrength, look.foilStrength)
        GLES20.glUniform1f(prog.uAspect, physics.layout.height / physics.layout.width)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(prog.uTex, 0)

        drawMeshIndexed(prog.attribs, mesh.vertices, mesh.indices, mesh.indexCount)
    }

    private fun drawSolidMesh(
        mesh: GlMesh,
        model: FloatArray,
        mvp: FloatArray,
        baseR: Float,
        baseG: Float,
        baseB: Float,
        metalness: Float,
        roughness: Float,
        cameraZ: Float,
    ) {
        val prog = solidProg ?: return
        GLES20.glUseProgram(prog.handle)
        GLES20.glUniformMatrix4fv(prog.uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(prog.uModel, 1, false, model, 0)
        GLES20.glUniform3f(prog.uCamPos, 0f, 0f, cameraZ)
        GLES20.glUniform3f(prog.uColor, baseR, baseG, baseB)
        GLES20.glUniform1f(prog.uMetalness, metalness)
        GLES20.glUniform1f(prog.uRoughness, roughness)

        drawMeshIndexed(prog.attribs, mesh.vertices, mesh.indices, mesh.indexCount)
    }

    private fun drawStrap(cameraZ: Float) {
        val prog = strapProg ?: return
        GLES20.glUseProgram(prog.handle)
        GLES20.glUniformMatrix4fv(prog.uMvp, 1, false, vpMatrix, 0)
        GLES20.glUniformMatrix4fv(prog.uModel, 1, false, identityMatrix, 0)
        GLES20.glUniform3f(prog.uCamPos, 0f, 0f, cameraZ)
        GLES20.glUniform3f(prog.uSheen, strapSheenR, strapSheenG, strapSheenB)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, strapTex)
        GLES20.glUniform1i(prog.uTex, 0)

        drawMeshIndexed(prog.attribs, bandVertexBuffer, bandIndexBuffer, bandIndexCount)
    }

    private fun drawMeshIndexed(
        attribs: MeshAttribs,
        verts: FloatBuffer,
        indices: ShortBuffer,
        indexCount: Int,
    ) {
        val stride = LanyardGeometry.FLOATS_PER_VERTEX * 4
        verts.position(0)
        GLES20.glEnableVertexAttribArray(attribs.aPos)
        GLES20.glVertexAttribPointer(attribs.aPos, 3, GLES20.GL_FLOAT, false, stride, verts)

        if (attribs.aNormal >= 0) {
            verts.position(3)
            GLES20.glEnableVertexAttribArray(attribs.aNormal)
            GLES20.glVertexAttribPointer(attribs.aNormal, 3, GLES20.GL_FLOAT, false, stride, verts)
        }
        if (attribs.aUv >= 0) {
            verts.position(6)
            GLES20.glEnableVertexAttribArray(attribs.aUv)
            GLES20.glVertexAttribPointer(attribs.aUv, 2, GLES20.GL_FLOAT, false, stride, verts)
        }

        indices.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, indices)

        GLES20.glDisableVertexAttribArray(attribs.aPos)
        if (attribs.aNormal >= 0) GLES20.glDisableVertexAttribArray(attribs.aNormal)
        if (attribs.aUv >= 0) GLES20.glDisableVertexAttribArray(attribs.aUv)
    }

    private fun uploadMesh(data: LanyardMeshData): GlMesh = GlMesh(
        vertices = createFloatBuffer(data.vertices),
        indices = createShortBuffer(data.indices),
        indexCount = data.indices.size,
    )

    private fun uploadBitmap(bitmap: Bitmap, repeatV: Boolean): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        try {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T,
                if (repeatV) GLES20.GL_REPEAT else GLES20.GL_CLAMP_TO_EDGE,
            )
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        } finally {
            bitmap.recycle()
        }
        return texId
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer = ByteBuffer
        .allocateDirect(data.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(data)
            position(0)
        }

    private fun createShortBuffer(data: ShortArray): ShortBuffer = ByteBuffer
        .allocateDirect(data.size * 2)
        .order(ByteOrder.nativeOrder())
        .asShortBuffer()
        .apply {
            put(data)
            position(0)
        }

    private fun buildProgram(vSrc: String, fSrc: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vSrc)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fSrc)
        if (v == 0 || f == 0) {
            if (v != 0) GLES20.glDeleteShader(v)
            if (f != 0) GLES20.glDeleteShader(f)
            return 0
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, v)
        GLES20.glAttachShader(program, f)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (status[0] == 0) {
            Timber.e("[lanyard] GL program link failed: %s", GLES20.glGetProgramInfoLog(program))
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Timber.e("[lanyard] GL shader compile failed: %s", GLES20.glGetShaderInfoLog(shader))
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private class GlMesh(
        val vertices: FloatBuffer,
        val indices: ShortBuffer,
        val indexCount: Int,
    )

    private class MeshAttribs(
        val aPos: Int,
        val aNormal: Int,
        val aUv: Int,
    ) {
        companion object {
            fun from(handle: Int): MeshAttribs = MeshAttribs(
                aPos = GLES20.glGetAttribLocation(handle, "aPos"),
                aNormal = GLES20.glGetAttribLocation(handle, "aNormal"),
                aUv = GLES20.glGetAttribLocation(handle, "aUv"),
            )
        }
    }

    private class BgProgram(
        val handle: Int,
        val aPos: Int,
        val uBg: Int,
        val uAccent: Int,
        val uDark: Int,
        val uAspect: Int,
    ) {
        companion object {
            fun create(handle: Int): BgProgram? = if (handle == 0) {
                null
            } else {
                BgProgram(
                    handle = handle,
                    aPos = GLES20.glGetAttribLocation(handle, "aPos"),
                    uBg = GLES20.glGetUniformLocation(handle, "uBg"),
                    uAccent = GLES20.glGetUniformLocation(handle, "uAccent"),
                    uDark = GLES20.glGetUniformLocation(handle, "uDark"),
                    uAspect = GLES20.glGetUniformLocation(handle, "uAspect"),
                )
            }
        }
    }

    private class CardProgram(
        val handle: Int,
        val attribs: MeshAttribs,
        val uMvp: Int,
        val uModel: Int,
        val uCamPos: Int,
        val uRoughness: Int,
        val uMetalness: Int,
        val uClearcoat: Int,
        val uFoilStrength: Int,
        val uAspect: Int,
        val uTex: Int,
    ) {
        companion object {
            fun create(handle: Int): CardProgram? = if (handle == 0) {
                null
            } else {
                CardProgram(
                    handle = handle,
                    attribs = MeshAttribs.from(handle),
                    uMvp = GLES20.glGetUniformLocation(handle, "uMvp"),
                    uModel = GLES20.glGetUniformLocation(handle, "uModel"),
                    uCamPos = GLES20.glGetUniformLocation(handle, "uCamPos"),
                    uRoughness = GLES20.glGetUniformLocation(handle, "uRoughness"),
                    uMetalness = GLES20.glGetUniformLocation(handle, "uMetalness"),
                    uClearcoat = GLES20.glGetUniformLocation(handle, "uClearcoat"),
                    uFoilStrength = GLES20.glGetUniformLocation(handle, "uFoilStrength"),
                    uAspect = GLES20.glGetUniformLocation(handle, "uAspect"),
                    uTex = GLES20.glGetUniformLocation(handle, "uTex"),
                )
            }
        }
    }

    private class SolidProgram(
        val handle: Int,
        val attribs: MeshAttribs,
        val uMvp: Int,
        val uModel: Int,
        val uCamPos: Int,
        val uColor: Int,
        val uMetalness: Int,
        val uRoughness: Int,
    ) {
        companion object {
            fun create(handle: Int): SolidProgram? = if (handle == 0) {
                null
            } else {
                SolidProgram(
                    handle = handle,
                    attribs = MeshAttribs.from(handle),
                    uMvp = GLES20.glGetUniformLocation(handle, "uMvp"),
                    uModel = GLES20.glGetUniformLocation(handle, "uModel"),
                    uCamPos = GLES20.glGetUniformLocation(handle, "uCamPos"),
                    uColor = GLES20.glGetUniformLocation(handle, "uColor"),
                    uMetalness = GLES20.glGetUniformLocation(handle, "uMetalness"),
                    uRoughness = GLES20.glGetUniformLocation(handle, "uRoughness"),
                )
            }
        }
    }

    private class StrapProgram(
        val handle: Int,
        val attribs: MeshAttribs,
        val uMvp: Int,
        val uModel: Int,
        val uCamPos: Int,
        val uSheen: Int,
        val uTex: Int,
    ) {
        companion object {
            fun create(handle: Int): StrapProgram? = if (handle == 0) {
                null
            } else {
                StrapProgram(
                    handle = handle,
                    attribs = MeshAttribs.from(handle),
                    uMvp = GLES20.glGetUniformLocation(handle, "uMvp"),
                    uModel = GLES20.glGetUniformLocation(handle, "uModel"),
                    uCamPos = GLES20.glGetUniformLocation(handle, "uCamPos"),
                    uSheen = GLES20.glGetUniformLocation(handle, "uSheen"),
                    uTex = GLES20.glGetUniformLocation(handle, "uTex"),
                )
            }
        }
    }

    companion object {
        private val DEFAULT_PARAMS = LanyardPhysicsParams(breeze = 0.45f)
        private val REDUCED_MOTION_PARAMS = LanyardPhysicsParams(breeze = 0f)

        private const val BG_VERT = """
attribute vec2 aPos;
varying vec2 vUv;
void main() {
  vUv = aPos * 0.5 + 0.5;
  gl_Position = vec4(aPos, 0.999, 1.0);
}
"""

        private const val BG_FRAG = """
precision mediump float;
uniform vec3 uBg;
uniform vec3 uAccent;
uniform float uDark;
uniform float uAspect;
varying vec2 vUv;
void main() {
  vec2 d = (vUv - vec2(0.5, 0.56)) * vec2(uAspect, 1.0);
  float dist = length(d);
  float spot = exp(-dist * dist * 3.2);
  float aura = exp(-dist * dist * 1.1);
  vec3 tint = mix(uAccent, vec3(0.06, 0.72, 0.96), 0.25);
  vec3 col = uBg;
  if (uDark > 0.5) {
    col += tint * (spot * 0.14 + aura * 0.05) + vec3(0.03) * spot;
  } else {
    // 浅色画廊：轻微压低四周明度并柔和染上主题色晕，让浅色卡片轮廓清晰跳出
    vec3 galleryEdge = mix(uBg * 0.93, mix(tint, vec3(0.88), 0.78), 0.35);
    col = mix(galleryEdge, mix(uBg, mix(tint, vec3(1.0), 0.84), 0.28), aura);
    col += vec3(0.015) * spot;
  }
  gl_FragColor = vec4(col, 1.0);
}
"""

        private const val MESH_VERT = """
attribute vec3 aPos;
attribute vec3 aNormal;
attribute vec2 aUv;
uniform mat4 uMvp;
uniform mat4 uModel;
varying vec3 vWorldPos;
varying vec3 vNormal;
varying vec2 vUv;
varying vec3 vAxisX;
varying vec3 vAxisY;
void main() {
  vec4 wp = uModel * vec4(aPos, 1.0);
  vWorldPos = wp.xyz;
  vNormal = normalize((uModel * vec4(aNormal, 0.0)).xyz);
  vAxisX = normalize((uModel * vec4(1.0, 0.0, 0.0, 0.0)).xyz);
  vAxisY = normalize((uModel * vec4(0.0, 1.0, 0.0, 0.0)).xyz);
  vUv = aUv;
  gl_Position = uMvp * vec4(aPos, 1.0);
}
"""

        // Adapted from React Bits Lanyard (MIT + Commons Clause, David Haz):
        // PBR studio lighting + clearcoat softbox reflections + holographic diffraction foil & sparkle.
        private const val CARD_FRAG = """
precision highp float;
uniform sampler2D uTex;
uniform vec3 uCamPos;
uniform float uRoughness;
uniform float uMetalness;
uniform float uClearcoat;
uniform float uFoilStrength;
uniform float uAspect;
varying vec3 vWorldPos;
varying vec3 vNormal;
varying vec2 vUv;
varying vec3 vAxisX;
varying vec3 vAxisY;

float foilHash(vec2 p) {
  p = fract(p * vec2(234.34, 435.345));
  p += dot(p, p + 34.23);
  return fract(p.x * p.y);
}

float foilBump(float t, float center, float width) {
  float x = (t - center) / width;
  return max(0.0, 1.0 - x * x);
}

vec3 foilSpectrum(float t) {
  return vec3(
    foilBump(t, 0.82, 0.32) + 0.4 * foilBump(t, 0.02, 0.12),
    foilBump(t, 0.50, 0.26),
    foilBump(t, 0.18, 0.24)
  );
}

vec3 foilGrating(float u, float spacing) {
  vec3 color = vec3(0.0);
  for (int m = 1; m <= 2; m++) {
    float order = float(m);
    float t = (spacing * abs(u) / order - 0.38) / 0.32;
    color += foilSpectrum(t) / order;
  }
  return color;
}

vec3 foilShard(vec2 p) {
  vec2 base = floor(p);
  float best = 9.0;
  float edge = 9.0;
  vec2 id = base;
  for (int j = -1; j <= 1; j++) {
    for (int i = -1; i <= 1; i++) {
      vec2 cell = base + vec2(float(i), float(j));
      vec2 site = cell + vec2(foilHash(cell), foilHash(cell + 7.31)) * 0.9 + 0.05;
      float d = length(site - p);
      if (d < best) {
        edge = best;
        best = d;
        id = cell;
      } else if (d < edge) {
        edge = d;
      }
    }
  }
  return vec3(foilHash(id + 3.17), foilHash(id + 11.73), edge - best);
}

// 仅对 > 0.92 的超高光做平滑压缩：0..0.92 保持 1:1 明亮 sRGB 质感不发灰，高光区不过曝截断
vec3 softHighlight(vec3 x) {
  vec3 over = max(x - 0.92, 0.0);
  return clamp(min(x, 0.92) + (0.08 * over) / (over + 0.08), 0.0, 1.0);
}

void main() {
  vec3 albedo = texture2D(uTex, vUv).rgb;
  vec3 N = normalize(vNormal);
  vec3 V = normalize(uCamPos - vWorldPos);
  vec3 Lkey = normalize(vec3(-2.6, 3.8, 6.2));
  vec3 Lfill = normalize(vec3(3.2, -1.2, 4.2));
  vec3 Ltop = normalize(vec3(0.4, 5.2, 6.5));

  float ndlKey = max(dot(N, Lkey), 0.0);
  float ndlFill = max(dot(N, Lfill), 0.0);
  float ndv = clamp(dot(N, V), 0.0, 1.0);

  // 明亮干净的影棚漫反射：正对时保持 ~0.94 通透珍珠白，绝不发灰也不过曝
  vec3 diffuse = albedo * (0.56 + 0.34 * ndlKey + 0.14 * ndlFill) * (1.0 - uMetalness * 0.45);

  // 柔光箱条状高光扫影：置于斜角反射带，平放清晰，晃动倾斜时扫过丝滑高光
  vec3 R = reflect(-V, N);
  float specExp = mix(160.0, 18.0, uRoughness);
  vec3 Hkey = normalize(Lkey + V);
  vec3 Htop = normalize(Ltop + V);
  float specKey = pow(max(dot(N, Hkey), 0.0), specExp);
  float specTop = pow(max(dot(N, Htop), 0.0), specExp * 0.7);

  float stripA = pow(max(0.0, 1.0 - abs(dot(R, normalize(vec3(0.68, 0.56, 0.47))) - 0.80) * 4.5), 5.0);
  float stripB = pow(max(0.0, 1.0 - abs(dot(R, normalize(vec3(-0.70, 0.46, 0.55))) - 0.82) * 5.0), 6.0);
  float fresnel = pow(1.0 - ndv, 3.8);

  vec3 specTint = mix(vec3(1.0), albedo * 1.12, uMetalness);
  vec3 specular = specTint * (specKey * 0.24 + specTop * 0.12 + (stripA * 0.32 + stripB * 0.24) * (0.25 + uClearcoat * 0.65 + uMetalness * 0.75));
  vec3 clearcoatRim = vec3(0.98, 0.99, 1.0) * fresnel * (0.14 * uClearcoat + 0.24 * uMetalness);
  vec3 color = diffuse + specular + clearcoatRim;

  // 全息彩虹光栅 + 细腻微晶闪粉（Holographic finish）：保留明亮虹彩，保护深色文字与 Shaft 徽章清晰可读
  if (uFoilStrength > 0.01) {
    vec2 foilP = vec2(vUv.x, (1.0 - vUv.y) * uAspect);
    vec3 shard = foilShard(foilP * 22.0);
    vec2 ray = foilP - vec2(-1.6, 2.6 * uAspect);
    float angle = atan(ray.y, ray.x) + (shard.x - 0.5) * 0.16;
    vec3 grating = normalize(vAxisX * cos(angle) + vAxisY * sin(angle));
    float spacing = 1.75 * (0.95 + shard.y * 0.1);
    vec3 rainbow = foilGrating(dot(Lkey + V, grating), spacing);
    rainbow += 0.55 * foilGrating(dot(Ltop + V, grating), spacing);
    rainbow *= 0.8 + 0.2 * smoothstep(0.0, 0.04, shard.z);
    rainbow = max(rainbow - 0.38 * min(rainbow.r, min(rainbow.g, rainbow.b)), 0.0);

    vec2 grid = foilP * 76.0;
    vec2 cell = floor(grid);
    vec2 jitter = vec2(foilHash(cell + 1.7), foilHash(cell + 9.2));
    float flake = smoothstep(0.20, 0.04, length(fract(grid) - jitter * 0.6 - 0.2)) * step(0.55, foilHash(cell + 4.4));
    vec3 facet = normalize(N + (vAxisX * (jitter.x - 0.5) + vAxisY * (jitter.y - 0.5)) * 0.75);
    float glint = pow(max(dot(reflect(-Lkey, facet), V), 0.0), 42.0);
    glint += 0.6 * pow(max(dot(reflect(-Ltop, facet), V), 0.0), 42.0);
    vec3 sparkle = flake * glint * (vec3(0.40) + foilGrating(dot(Lkey + V, grating) + jitter.x * 0.4, spacing) * 0.95);

    float luma = dot(albedo, vec3(0.2126, 0.7152, 0.0722));
    float chroma = max(albedo.r, max(albedo.g, albedo.b)) - min(albedo.r, min(albedo.g, albedo.b));
    float inkMask = smoothstep(0.28, 0.86, luma);
    float emblemProtect = 1.0 - smoothstep(0.14, 0.42, chroma) * 0.78;
    float foil = uFoilStrength * (0.04 + 0.96 * inkMask * emblemProtect);
    float tiltBoost = 0.68 + 0.58 * (1.0 - ndv);
    float tint = clamp(dot(rainbow, vec3(0.4)), 0.0, 1.0);
    color = color * (1.0 - foil * (0.06 + 0.14 * tint)) + (rainbow * 0.34 * tiltBoost + sparkle * 0.52) * foil;
  }

  gl_FragColor = vec4(softHighlight(color), 1.0);
}
"""

        private const val SOLID_FRAG = """
precision highp float;
uniform vec3 uCamPos;
uniform vec3 uColor;
uniform float uMetalness;
uniform float uRoughness;
varying vec3 vWorldPos;
varying vec3 vNormal;

vec3 softHighlight(vec3 x) {
  vec3 over = max(x - 0.92, 0.0);
  return clamp(min(x, 0.92) + (0.08 * over) / (over + 0.08), 0.0, 1.0);
}

void main() {
  vec3 N = normalize(vNormal);
  vec3 V = normalize(uCamPos - vWorldPos);
  vec3 Lkey = normalize(vec3(-2.6, 3.8, 6.2));
  vec3 Lfill = normalize(vec3(3.2, -1.2, 4.2));
  vec3 R = reflect(-V, N);

  float ndlKey = max(dot(N, Lkey), 0.0);
  float ndlFill = max(dot(N, Lfill), 0.0);
  float ndv = clamp(dot(N, V), 0.0, 1.0);

  // 拉丝银色铝合金影棚反射：明亮清透且保留金属明暗层次，不发黑也不死白
  float envBand1 = smoothstep(0.55, 0.94, dot(R, normalize(vec3(-0.68, 0.52, 0.52))));
  float envBand2 = smoothstep(0.58, 0.96, dot(R, normalize(vec3(0.72, -0.18, 0.67))));
  float envHorizon = smoothstep(-0.35, 0.65, R.y);
  float brush = 0.94 + 0.06 * sin(vWorldPos.x * 140.0);
  vec3 envLight = mix(vec3(0.36, 0.40, 0.46), vec3(0.80, 0.84, 0.90), envHorizon)
    + vec3(0.55) * envBand1 + vec3(0.38) * envBand2;

  vec3 H = normalize(Lkey + V);
  float spec = pow(max(dot(N, H), 0.0), mix(96.0, 18.0, uRoughness));
  float fresnel = pow(1.0 - ndv, 3.2);

  vec3 diffuse = uColor * (0.34 + 0.44 * ndlKey + 0.16 * ndlFill) * (1.0 - uMetalness * 0.75);
  vec3 metalRefl = uColor * envLight * brush * uMetalness;
  vec3 col = diffuse + metalRefl + mix(vec3(1.0), uColor, uMetalness) * (spec * 0.36 + fresnel * 0.24);
  gl_FragColor = vec4(softHighlight(col), 1.0);
}
"""

        private const val STRAP_FRAG = """
precision highp float;
uniform sampler2D uTex;
uniform vec3 uCamPos;
uniform vec3 uSheen;
varying vec3 vWorldPos;
varying vec3 vNormal;
varying vec2 vUv;
void main() {
  vec3 albedo = texture2D(uTex, vUv).rgb;
  vec3 N = normalize(vNormal);
  if (!gl_FrontFacing) N = -N;
  vec3 V = normalize(uCamPos - vWorldPos);
  vec3 Lkey = normalize(vec3(-2.5, 4.0, 6.0));
  vec3 Lfill = normalize(vec3(3.0, -1.0, 4.0));

  // 程序化编织纹理微明暗 + 随主题色染色的丝绒边缘光泽
  float weave = 0.94 + 0.06 * sin(vUv.x * 160.0) * sin(vUv.y * 220.0);
  float ndl = max(dot(N, Lkey), 0.0) * 0.65 + max(dot(N, Lfill), 0.0) * 0.22 + 0.34;
  float sheen = pow(1.0 - clamp(dot(N, V), 0.0, 1.0), 2.5) * 0.26;

  vec3 col = albedo * weave * ndl + uSheen * sheen;
  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""
    }
}
