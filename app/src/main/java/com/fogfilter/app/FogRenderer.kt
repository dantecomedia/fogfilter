package com.fogfilter.app

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Values the shader needs, already mapped from the 0..1 UI sliders. */
data class RenderParams(
    val omega: Float = 0.8f,
    val t0: Float = 0.15f,
    val detail: Float = 1f,
    val sharpen: Float = 0.3f,
    val brightness: Float = 1f,
    val gamma: Float = 0.85f,
    val saturation: Float = 1.15f,
    val edge: Float = 0f,
    val mode: Int = 0,
    val split: Float = 0f,
    val autoExposure: Boolean = true,
    val fit: Boolean = false,
)

class FogRenderer(private val listener: Listener) : GLSurfaceView.Renderer {

    interface Listener {
        /** Called on the GL thread whenever a new camera SurfaceTexture is created. */
        fun onSurfaceTextureCreated(surfaceTexture: SurfaceTexture)
    }

    @Volatile var params = RenderParams()
    /** Total clockwise rotation from the raw sensor image to the current display orientation. */
    @Volatile var sensorToDisplay = 90
    private var lastApplied = -1
    @Volatile var bufferWidth = 1920
    @Volatile var bufferHeight = 1080

    private var surfaceTexture: SurfaceTexture? = null
    private var oesTex = 0
    private val texMatrix = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f,
            ))
            position(0)
        }

    private lateinit var progCam: GlProgram
    private lateinit var progDown: GlProgram
    private lateinit var progErode: GlProgram
    private lateinit var progBlur: GlProgram
    private lateinit var progFinal: GlProgram

    private val camFbo = Fbo()
    private val smallFbo = Fbo()
    private val erodeFbo = Fbo()
    private val blurFbo = Fbo()
    private var readBuf: ByteBuffer? = null

    private var viewW = 0
    private var viewH = 0
    private var frame = 0L

    // Scene statistics estimated on the CPU from the 1/8-res frame, smoothed over time.
    private val atmos = floatArrayOf(0.8f, 0.8f, 0.8f)
    private var autoGain = 1f

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // A fresh context: everything from a previous context is gone.
        surfaceTexture?.release()
        camFbo.forget(); smallFbo.forget(); erodeFbo.forget(); blurFbo.forget()

        progCam = GlProgram(Shaders.VERTEX_CAMERA, Shaders.FRAGMENT_CAMERA)
        progDown = GlProgram(Shaders.VERTEX_PASS, Shaders.FRAGMENT_DOWN)
        progErode = GlProgram(Shaders.VERTEX_PASS, Shaders.FRAGMENT_ERODE)
        progBlur = GlProgram(Shaders.VERTEX_PASS, Shaders.FRAGMENT_BLUR)
        progFinal = GlProgram(Shaders.VERTEX_PASS, Shaders.FRAGMENT_FINAL)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        oesTex = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        setLinearClamp(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)

        val st = SurfaceTexture(oesTex)
        surfaceTexture = st
        listener.onSurfaceTextureCreated(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width
        viewH = height
    }

    /** Sizes the processing buffers for an output of w x h, capped at 1920 on the long side. */
    private fun ensureBuffers(w: Int, h: Int) {
        val scale = min(1f, 1920f / max(w, h))
        val cw = max(16, (w * scale).roundToInt())
        val ch = max(16, (h * scale).roundToInt())
        if (cw == camFbo.width && ch == camFbo.height) return
        camFbo.ensure(cw, ch)
        val sw = (cw + 7) / 8
        val sh = (ch + 7) / 8
        smallFbo.ensure(sw, sh)
        erodeFbo.ensure(sw, sh)
        blurFbo.ensure(sw, sh)
        readBuf = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder())
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
        } catch (e: RuntimeException) {
            Log.w("FogFilter", "updateTexImage failed", e)
            return
        }
        st.getTransformMatrix(texMatrix)
        if (viewW == 0 || viewH == 0) return
        val p = params
        frame++

        // Some devices (most real phones) already rotate frames through the SurfaceTexture
        // matrix, others don't. Read what the matrix applies and rotate only by what's left.
        val applied = matrixRotation(texMatrix)
        if (applied != lastApplied) {
            Log.i("FogFilter", "SurfaceTexture matrix rotation: $applied")
            lastApplied = applied
        }
        val rot = (sensorToDisplay - applied + 360) % 360
        // Final upright image is the raw buffer rotated by sensorToDisplay in total.
        val swap = sensorToDisplay % 180 != 0
        val imgW = (if (swap) bufferHeight else bufferWidth).toFloat()
        val imgH = (if (swap) bufferWidth else bufferHeight).toFloat()
        val imgAspect = imgW / imgH

        // Output rectangle: whole view (Fill) or the largest rect with the camera's aspect (Fit).
        var outX = 0; var outY = 0; var outW = viewW; var outH = viewH
        if (p.fit) {
            if (imgAspect > viewW.toFloat() / viewH) {
                outH = (viewW / imgAspect).roundToInt(); outY = (viewH - outH) / 2
            } else {
                outW = (viewH * imgAspect).roundToInt(); outX = (viewW - outW) / 2
            }
        }
        ensureBuffers(outW, outH)

        // P0: camera -> camFbo (rotated, center-cropped)
        camFbo.bind()
        progCam.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(progCam.u("uTex"), 0)
        GLES20.glUniformMatrix4fv(progCam.u("uTexMatrix"), 1, false, texMatrix, 0)
        val rad = Math.toRadians(rot.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        GLES20.glUniformMatrix2fv(progCam.u("uRot"), 1, false, floatArrayOf(c, s, -s, c), 0)
        val viewAspect = outW.toFloat() / outH
        if (imgAspect > viewAspect) {
            GLES20.glUniform2f(progCam.u("uCrop"), viewAspect / imgAspect, 1f)
        } else {
            GLES20.glUniform2f(progCam.u("uCrop"), 1f, imgAspect / viewAspect)
        }
        drawQuad()

        // P1: downsample -> average colour + min channel
        smallFbo.bind()
        progDown.use()
        bindTex(camFbo.tex)
        GLES20.glUniform1i(progDown.u("uTex"), 0)
        GLES20.glUniform2f(progDown.u("uStep"), 1f / (4f * smallFbo.width), 1f / (4f * smallFbo.height))
        drawQuad()

        if (frame % 6L == 1L) estimateScene(p)

        // P2: erode dark channel
        erodeFbo.bind()
        progErode.use()
        bindTex(smallFbo.tex)
        GLES20.glUniform1i(progErode.u("uTex"), 0)
        GLES20.glUniform2f(progErode.u("uTexel"), 1f / smallFbo.width, 1f / smallFbo.height)
        drawQuad()

        // P3: smooth
        blurFbo.bind()
        progBlur.use()
        bindTex(erodeFbo.tex)
        GLES20.glUniform1i(progBlur.u("uTex"), 0)
        GLES20.glUniform2f(progBlur.u("uTexel"), 1f / erodeFbo.width, 1f / erodeFbo.height)
        drawQuad()

        // P4: final composite to screen
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport(outX, outY, outW, outH)
        progFinal.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, camFbo.tex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurFbo.tex)
        GLES20.glUniform1i(progFinal.u("uCam"), 0)
        GLES20.glUniform1i(progFinal.u("uLow"), 1)
        GLES20.glUniform2f(progFinal.u("uTexel"), 1f / camFbo.width, 1f / camFbo.height)
        GLES20.glUniform3f(progFinal.u("uA"), atmos[0], atmos[1], atmos[2])
        GLES20.glUniform1f(progFinal.u("uOmega"), p.omega)
        GLES20.glUniform1f(progFinal.u("uT0"), p.t0)
        GLES20.glUniform1f(progFinal.u("uDetail"), p.detail)
        GLES20.glUniform1f(progFinal.u("uSharpen"), p.sharpen)
        val gain = p.brightness * (if (p.autoExposure) autoGain else 1f)
        GLES20.glUniform1f(progFinal.u("uGain"), gain)
        GLES20.glUniform1f(progFinal.u("uGamma"), p.gamma)
        GLES20.glUniform1f(progFinal.u("uSat"), if (p.mode == 0) p.saturation else 1f)
        GLES20.glUniform1f(progFinal.u("uEdge"), p.edge)
        GLES20.glUniform1f(progFinal.u("uMode"), p.mode.toFloat())
        GLES20.glUniform1f(progFinal.u("uSplit"), p.split)
        drawQuad()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /**
     * Reads the 1/8-res frame back and estimates:
     *  - atmospheric light (fog colour): mean colour of the haziest 0.1%..1% of blocks,
     *    skipping the very top 0.1% so headlights/street lights don't dominate;
     *  - auto exposure: gain that brings the predicted mean dehazed luminance to mid-grey.
     */
    private fun estimateScene(p: RenderParams) {
        val buf = readBuf ?: return
        val w = smallFbo.width
        val h = smallFbo.height
        buf.position(0)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        val n = w * h
        if (n == 0) return

        val hist = IntArray(256)
        for (i in 0 until n) hist[buf.get(i * 4 + 3).toInt() and 0xff]++
        val topSkip = n / 1000
        val want = max(1, n / 100)
        var level = 255
        var acc = 0
        while (level > 0 && acc + hist[level] <= topSkip) { acc += hist[level]; level-- }
        val hi = level
        var taken = 0
        while (level > 0 && taken < want) { taken += hist[level]; level-- }
        val lo = level + 1

        var r = 0L; var g = 0L; var b = 0L; var cnt = 0
        for (i in 0 until n) {
            val a = buf.get(i * 4 + 3).toInt() and 0xff
            if (a in lo..hi) {
                r += buf.get(i * 4).toInt() and 0xff
                g += buf.get(i * 4 + 1).toInt() and 0xff
                b += buf.get(i * 4 + 2).toInt() and 0xff
                cnt++
            }
        }
        if (cnt > 0) {
            val k = 0.12f
            val nr = (r.toFloat() / cnt / 255f).coerceIn(0.2f, 1f)
            val ng = (g.toFloat() / cnt / 255f).coerceIn(0.2f, 1f)
            val nb = (b.toFloat() / cnt / 255f).coerceIn(0.2f, 1f)
            atmos[0] += (nr - atmos[0]) * k
            atmos[1] += (ng - atmos[1]) * k
            atmos[2] += (nb - atmos[2]) * k
        }

        // Predict mean luminance after dehazing to drive auto exposure.
        val am = max((atmos[0] + atmos[1] + atmos[2]) / 3f, 0.05f)
        var sumL = 0f
        var samples = 0
        var i = 0
        while (i < n) {
            val pr = (buf.get(i * 4).toInt() and 0xff) / 255f
            val pg = (buf.get(i * 4 + 1).toInt() and 0xff) / 255f
            val pb = (buf.get(i * 4 + 2).toInt() and 0xff) / 255f
            val pa = (buf.get(i * 4 + 3).toInt() and 0xff) / 255f
            val t = max(1f - p.omega * pa / am, p.t0)
            val jr = (pr - atmos[0]) / t + atmos[0]
            val jg = (pg - atmos[1]) / t + atmos[1]
            val jb = (pb - atmos[2]) / t + atmos[2]
            sumL += (0.299f * jr + 0.587f * jg + 0.114f * jb).coerceIn(0f, 1.5f)
            samples++
            i += 2
        }
        val mean = sumL / max(samples, 1)
        val target = (0.42f / max(mean, 0.02f)).coerceIn(0.75f, 3f)
        autoGain += (target - autoGain) * 0.1f
    }

    /**
     * Clockwise rotation (0/90/180/270) that the SurfaceTexture matrix applies to the buffer.
     * The matrix maps display texcoords (y up) to buffer texcoords, where t grows from the
     * buffer's first (top) row. We look at where the display's "right" direction lands in the
     * buffer image: right -> 0, up -> 90, left -> 180, down -> 270.
     */
    private fun matrixRotation(m: FloatArray): Int {
        val du = m[0]
        val dv = m[1]
        val deg = Math.toDegrees(kotlin.math.atan2(-dv.toDouble(), du.toDouble()))
        return (((deg / 90.0).roundToInt() * 90) % 360 + 360) % 360
    }

    private fun bindTex(tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    }

    private fun drawQuad() {
        quad.position(0)
        GLES20.glVertexAttribPointer(GlProgram.ATTR_POS, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(GlProgram.ATTR_POS)
        quad.position(2)
        GLES20.glVertexAttribPointer(GlProgram.ATTR_UV, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(GlProgram.ATTR_UV)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
}
