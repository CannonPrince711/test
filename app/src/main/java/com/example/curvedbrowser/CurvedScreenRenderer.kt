package com.example.curvedbrowser

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/**
 * Draws a dark 3D room and a big curved (cylindrical) screen.
 * The WebView is painted into [onSurface]'s Surface by the activity; that Surface feeds an
 * external OES texture which is mapped onto the curved mesh. Camera sits at the cylinder axis,
 * so looking around is a pure rotation (no stereo, no parallax).
 */
class CurvedScreenRenderer(
    private val texW: Int,
    private val texH: Int,
    private val onSurface: (Surface) -> Unit
) : GLSurfaceView.Renderer {

    companion object {
        const val RADIUS = 3f                       // distance from viewer to screen
        const val ARC = 1.75f                       // horizontal arc in radians (~100 degrees)
        const val SCREEN_H = RADIUS * ARC * 9f / 16f // keeps a 16:9 page undistorted
        private const val COLS = 48
        private const val FLOOR_Y = -1.8f
        private const val CEIL_Y = 3.4f
        private const val ROOM = 7f
    }

    /** World->eye rotation, written by the activity from the gyro, read on the GL thread. */
    @Volatile
    var viewMatrix: FloatArray = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private val proj = FloatArray(16)
    private val mvp = FloatArray(16)
    private val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private val frameAvailable = AtomicBoolean(false)
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var texId = 0

    private var screenProg = 0
    private var roomProg = 0

    private lateinit var screenMesh: FloatBuffer
    private lateinit var bezelMesh: FloatBuffer
    private lateinit var roomVerts: FloatBuffer
    private lateinit var roomIdx: ShortBuffer
    private lateinit var floorVerts: FloatBuffer
    private var meshVertexCount = 0

    // ---- shaders -------------------------------------------------------------------------

    private val screenVs =
        "attribute vec3 aPos;\n" +
        "attribute vec2 aUV;\n" +
        "uniform mat4 uMVP;\n" +
        "uniform mat4 uTex;\n" +
        "varying vec2 vUV;\n" +
        "void main(){\n" +
        "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
        "  vUV = (uTex * vec4(aUV, 0.0, 1.0)).xy;\n" +
        "}\n"

    private val screenFs =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vUV;\n" +
        "uniform samplerExternalOES uTexture;\n" +
        "void main(){ gl_FragColor = texture2D(uTexture, vUV); }\n"

    private val roomVs =
        "attribute vec3 aPos;\n" +
        "uniform mat4 uMVP;\n" +
        "varying vec3 vWorld;\n" +
        "void main(){\n" +
        "  vWorld = aPos;\n" +
        "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
        "}\n"

    private val roomFs =
        "precision mediump float;\n" +
        "varying vec3 vWorld;\n" +
        "uniform float uGrid;\n" +
        "uniform vec4 uSolid;\n" +
        "void main(){\n" +
        "  if (uSolid.a > 0.5) { gl_FragColor = uSolid; return; }\n" +
        "  float h = clamp((vWorld.y + 1.8) / 5.2, 0.0, 1.0);\n" +
        "  vec3 col = mix(vec3(0.04, 0.04, 0.08), vec3(0.10, 0.12, 0.22), h);\n" +
        "  if (uGrid > 0.5) {\n" +
        "    vec2 q = abs(fract(vWorld.xz) - 0.5);\n" +
        "    float line = smoothstep(0.455, 0.5, max(q.x, q.y));\n" +
        "    float fade = 1.0 - clamp(length(vWorld.xz) / 9.0, 0.0, 1.0);\n" +
        "    col = mix(vec3(0.03, 0.03, 0.06), vec3(0.2, 0.45, 0.95), line * fade);\n" +
        "  }\n" +
        "  gl_FragColor = vec4(col, 1.0);\n" +
        "}\n"

    // ---- GLSurfaceView.Renderer ----------------------------------------------------------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.02f, 0.02f, 0.04f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)

        screenProg = link(screenVs, screenFs)
        roomProg = link(roomVs, roomFs)

        screenMesh = buildCurved(RADIUS, ARC, SCREEN_H)
        bezelMesh = buildCurved(RADIUS + 0.02f, ARC + 0.07f, SCREEN_H + 0.14f)
        meshVertexCount = (COLS + 1) * 2

        val x = ROOM
        val corners = floatArrayOf(
            -x, FLOOR_Y, -x,  x, FLOOR_Y, -x,  x, CEIL_Y, -x,  -x, CEIL_Y, -x,
            -x, FLOOR_Y,  x,  x, FLOOR_Y,  x,  x, CEIL_Y,  x,  -x, CEIL_Y,  x
        )
        roomVerts = floatBuf(corners)
        val idx = shortArrayOf(
            0, 1, 2, 0, 2, 3,   // back
            4, 5, 6, 4, 6, 7,   // front
            0, 3, 7, 0, 7, 4,   // left
            1, 2, 6, 1, 6, 5,   // right
            0, 1, 5, 0, 5, 4,   // floor
            3, 2, 6, 3, 6, 7    // ceiling
        )
        roomIdx = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder())
            .asShortBuffer().apply { put(idx); position(0) }
        val fy = FLOOR_Y + 0.01f
        floorVerts = floatBuf(floatArrayOf(-x, fy, -x,  x, fy, -x,  -x, fy, x,  x, fy, x))

        // external texture that receives the WebView pixels
        surface?.release()
        surfaceTexture?.release()
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        texId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(texId)
        st.setDefaultBufferSize(texW, texH)
        st.setOnFrameAvailableListener { frameAvailable.set(true) }
        surfaceTexture = st
        val s = Surface(st)
        surface = s
        onSurface(s)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        Matrix.perspectiveM(proj, 0, 75f, width.toFloat() / height.toFloat(), 0.1f, 40f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture
        if (st != null && frameAvailable.getAndSet(false)) {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        }

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        Matrix.multiplyMM(mvp, 0, proj, 0, viewMatrix, 0)

        drawRoom()
        drawBezel()
        drawScreen()
    }

    // ---- drawing -------------------------------------------------------------------------

    private fun drawRoom() {
        GLES20.glUseProgram(roomProg)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(roomProg, "uMVP"), 1, false, mvp, 0)
        GLES20.glUniform4f(GLES20.glGetUniformLocation(roomProg, "uSolid"), 0f, 0f, 0f, 0f)
        val aPos = GLES20.glGetAttribLocation(roomProg, "aPos")
        GLES20.glEnableVertexAttribArray(aPos)

        // walls + ceiling (gradient)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(roomProg, "uGrid"), 0f)
        roomVerts.position(0)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 12, roomVerts)
        roomIdx.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, 36, GLES20.GL_UNSIGNED_SHORT, roomIdx)

        // glowing floor grid
        GLES20.glUniform1f(GLES20.glGetUniformLocation(roomProg, "uGrid"), 1f)
        floorVerts.position(0)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 12, floorVerts)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPos)
    }

    private fun drawBezel() {
        GLES20.glUseProgram(roomProg)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(roomProg, "uMVP"), 1, false, mvp, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(roomProg, "uGrid"), 0f)
        GLES20.glUniform4f(GLES20.glGetUniformLocation(roomProg, "uSolid"), 0.01f, 0.01f, 0.015f, 1f)
        val aPos = GLES20.glGetAttribLocation(roomProg, "aPos")
        GLES20.glEnableVertexAttribArray(aPos)
        bezelMesh.position(0)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 20, bezelMesh)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, meshVertexCount)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    private fun drawScreen() {
        GLES20.glUseProgram(screenProg)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(screenProg, "uMVP"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(screenProg, "uTex"), 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(screenProg, "uTexture"), 0)

        val aPos = GLES20.glGetAttribLocation(screenProg, "aPos")
        val aUV = GLES20.glGetAttribLocation(screenProg, "aUV")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUV)
        screenMesh.position(0)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 20, screenMesh)
        screenMesh.position(3)
        GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, 20, screenMesh)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, meshVertexCount)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUV)
    }

    // ---- helpers -------------------------------------------------------------------------

    /** Cylinder strip centred on -Z: interleaved x,y,z,u,v. v=1 is the top of the page. */
    private fun buildCurved(r: Float, arc: Float, h: Float): FloatBuffer {
        val data = FloatArray((COLS + 1) * 2 * 5)
        var i = 0
        for (c in 0..COLS) {
            val u = c / COLS.toFloat()
            val th = (u - 0.5f) * arc
            val x = r * sin(th)
            val z = -r * cos(th)
            data[i++] = x; data[i++] = h / 2; data[i++] = z; data[i++] = u; data[i++] = 1f
            data[i++] = x; data[i++] = -h / 2; data[i++] = z; data[i++] = u; data[i++] = 0f
        }
        return floatBuf(data)
    }

    private fun floatBuf(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(a); position(0) }

    private fun link(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Program link failed: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader compile failed: " + GLES20.glGetShaderInfoLog(s) }
        return s
    }
}
