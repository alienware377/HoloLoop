package com.alienware377.hololoop.gl

import android.content.Context
import android.opengl.GLES30
import android.util.Log
import com.alienware377.hololoop.model.DepthCurve
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The depth curve (depth_curve.frag): the picture's depth goes through the nine-dot curve into a
 * one-channel texture the 3D shader, and the focus probe, read their depth from. One small pass over
 * the depth half; it runs again only when the depth or the curve changed. Off or flat, nothing is
 * allocated and nothing runs. GL thread only.
 */
class DepthCurvePass(private val context: Context) {
    private var program = 0
    private var failed = false
    private var quadVbo = 0
    private var fbo = 0
    private var outTex = 0
    private var lutTex = 0
    private var outW = 0
    private var outH = 0
    private val uniforms = HashMap<String, Int>()
    private var triedWide = false
    private var wide = false

    /** True when the last [apply] drew a new result. */
    var changed = false
        private set

    // what the texture holds now
    private var lastSrc = 0
    private var lastKey: Any? = null
    private var lastInv = false
    private var lastLoc = -1
    private var lastPts: List<Int>? = null

    /**
     * Returns the texture to read depth from: [src] (size [w] x [h], depth half at [depthLoc]) with its
     * depth sent through the curve of [pts]. [inverted]: white is far in [src]. [redo]: the depth changed
     * since the last call. [key] changes when the item does. Call [idle] instead while the curve is off.
     */
    fun apply(src: Int, w: Int, h: Int, depthLoc: Int, inverted: Boolean, pts: List<Int>, redo: Boolean, key: Any?): Int {
        changed = false
        if (w <= 0 || h <= 0 || failed) return src
        if (program == 0) {
            program = runCatching { GlUtil.program(context, "shaders/steady.vert", "shaders/depth_curve.frag") }
                .onFailure { Log.w("HoloLoop", "depth curve shader failed", it); failed = true }.getOrDefault(0)
            if (program == 0) return src
            quadVbo = GlUtil.fullscreenQuadVbo()
        }
        val newCurve = pts != lastPts
        if (!redo && !newCurve && src == lastSrc && key === lastKey && inverted == lastInv && depthLoc == lastLoc && w == outW && h == outH) return outTex
        if (!ensureTarget(w, h)) return src
        if (newCurve) uploadLut(pts)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0), 0)
        // the depth half only (the colour half of this texture is never read)
        val area = when (depthLoc) {
            0 -> floatArrayOf(0f, 0.5f, 1f, 1f)
            1 -> floatArrayOf(0f, 0f, 1f, 0.5f)
            2 -> floatArrayOf(0.5f, 0f, 1f, 1f)
            else -> floatArrayOf(0f, 0f, 0.5f, 1f)
        }
        GLES30.glViewport((area[0] * w).toInt(), (area[1] * h).toInt(), ((area[2] - area[0]) * w).toInt(), ((area[3] - area[1]) * h).toInt())
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, src)
        GLES30.glUniform1i(loc("depth"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        GLES30.glUniform1i(loc("lut"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform2f(loc("texel"), 1f / w, 1f / h)
        GLES30.glUniform1i(loc("inverted"), if (inverted) 1 else 0)
        GlUtil.bindQuadAttrib(program, quadVbo)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        lastSrc = src; lastKey = key; lastInv = inverted; lastLoc = depthLoc; lastPts = pts
        changed = true
        return outTex
    }

    /** The curve is off or flat: let go of the textures, and start over when it comes back. */
    fun idle() {
        changed = false
        if (outTex == 0 && lutTex == 0) return
        freeTextures()
    }

    private fun ensureTarget(w: Int, h: Int): Boolean {
        if (outTex != 0 && w == outW && h == outH) return true
        val ids = IntArray(1)
        if (outTex == 0) { GLES30.glGenTextures(1, ids, 0); outTex = ids[0]; GLES30.glGenFramebuffers(1, ids, 0); fbo = ids[0] }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        // 16-bit floats when the phone can draw into them (decided once), else 8 bits
        if (!triedWide || wide) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
            wide = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
            if (!triedWide) Log.i("HoloLoop", "depth curve output: " + if (wide) "16-bit float" else "8-bit")
            triedWide = true
        }
        if (!wide) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, w, h, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                Log.w("HoloLoop", "depth curve target incomplete")
                failed = true
                return false
            }
        }
        outW = w; outH = h
        lastSrc = 0   // nothing in it yet
        return true
    }

    private fun uploadLut(pts: List<Int>) {
        if (lutTex == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0); lutTex = ids[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
            // a float texture cannot be filtered everywhere: the shader reads two entries and mixes them itself
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        val buf = ByteBuffer.allocateDirect(DepthCurve.LUT_SIZE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(DepthCurve.lut(pts)).position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R32F, DepthCurve.LUT_SIZE, 1, 0, GLES30.GL_RED, GLES30.GL_FLOAT, buf)
    }

    private fun loc(name: String) = uniforms.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    private fun freeTextures() {
        if (outTex != 0) GLES30.glDeleteTextures(1, intArrayOf(outTex), 0)
        if (lutTex != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTex), 0)
        if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        outTex = 0; lutTex = 0; fbo = 0; outW = 0; outH = 0; lastSrc = 0; lastPts = null
    }

    fun release() {
        freeTextures()
        if (program != 0) GLES30.glDeleteProgram(program)
        if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        program = 0; quadVbo = 0; uniforms.clear(); failed = false; triedWide = false; wide = false
    }
}
