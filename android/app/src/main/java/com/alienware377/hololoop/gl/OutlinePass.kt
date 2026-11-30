package com.alienware377.hololoop.gl

import android.content.Context
import android.opengl.GLES30
import android.util.Log
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Thicker outlines (outline.frag): near things' depth grows a few pixels sideways, into a
 * one-channel texture the 3D shader reads its depth from. Runs again only when the depth or
 * the sideways direction (quarter turns) changes. GL thread only.
 */
class OutlinePass(private val context: Context) {
    private var program = 0
    private var failed = false
    private var quadVbo = 0
    private var fbo = 0
    private var outTex = 0
    private var outW = 0
    private var outH = 0
    private val uniforms = HashMap<String, Int>()

    /** True when the last [apply] drew a new result (the depth after it changed). */
    var ran = false
        private set

    // what the texture holds now
    private var lastSrc = 0
    private var lastKey: Any? = null
    private var lastRadius = 0
    private var lastInv = false
    private var lastLoc = -1
    private var lastDx = 0f
    private var lastDy = 0f

    /**
     * Returns the texture to read depth from: [src] (size [w] x [h], depth half at [depthLoc]) with its
     * near things grown [radius] pixels along the picture's sideways direction, or [src] itself when off.
     * [dirU], [dirV]: how the picture uv moves per step across the shown picture (the framing map's first column).
     * [redo]: the depth changed since the last call. [key] changes when the item does.
     */
    fun apply(src: Int, w: Int, h: Int, depthLoc: Int, inverted: Boolean, radius: Int, dirU: Float, dirV: Float, redo: Boolean, key: Any?): Int {
        ran = false
        if (radius <= 0 || w <= 0 || h <= 0 || failed) return src
        if (program == 0) {
            program = runCatching { GlUtil.program(context, "shaders/steady.vert", "shaders/outline.frag") }
                .onFailure { Log.w("HoloLoop", "outline shader failed", it); failed = true }.getOrDefault(0)
            if (program == 0) return src
            quadVbo = GlUtil.fullscreenQuadVbo()
        }
        // one pixel sideways, in texture pixels: the depth half is half the texture one way
        var dx = dirU * (if (depthLoc >= 2) 0.5f else 1f) * w
        var dy = dirV * (if (depthLoc >= 2) 1f else 0.5f) * h
        val len = hypot(dx, dy)
        if (len < 1e-6f) return src
        dx /= len; dy /= len
        val turned = abs(dx - lastDx) > 1e-3f || abs(dy - lastDy) > 1e-3f
        if (!redo && !turned && src == lastSrc && key === lastKey && radius == lastRadius && inverted == lastInv && depthLoc == lastLoc && w == outW && h == outH) return outTex

        ensureTarget(w, h)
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
        GLES30.glUniform2f(loc("texel"), 1f / w, 1f / h)
        GLES30.glUniform2f(loc("step"), dx / w, dy / h)
        GLES30.glUniform4f(loc("area"), area[0], area[1], area[2], area[3])
        GLES30.glUniform1i(loc("radius"), radius.coerceIn(1, 8))
        GLES30.glUniform1i(loc("inverted"), if (inverted) 1 else 0)
        GlUtil.bindQuadAttrib(program, quadVbo)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        lastSrc = src; lastKey = key; lastRadius = radius; lastInv = inverted; lastLoc = depthLoc; lastDx = dx; lastDy = dy
        ran = true
        return outTex
    }

    private fun ensureTarget(w: Int, h: Int) {
        if (outTex != 0 && w == outW && h == outH) return
        val ids = IntArray(1)
        if (outTex == 0) { GLES30.glGenTextures(1, ids, 0); outTex = ids[0]; GLES30.glGenFramebuffers(1, ids, 0); fbo = ids[0] }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, w, h, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
        outW = w; outH = h
        lastSrc = 0   // nothing in it yet
    }

    private fun loc(name: String) = uniforms.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    fun release() {
        if (program != 0) GLES30.glDeleteProgram(program)
        if (outTex != 0) GLES30.glDeleteTextures(1, intArrayOf(outTex), 0)
        if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        program = 0; outTex = 0; fbo = 0; quadVbo = 0; outW = 0; outH = 0; lastSrc = 0; uniforms.clear(); failed = false
    }
}
