package com.alienware377.hololoop.gl

import android.content.Context
import android.opengl.GLES30
import android.util.Log
import com.alienware377.hololoop.model.Subject
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp

/**
 * Focus on the person: a few times a second the depth of the shown picture is sampled on a
 * small grid (focus_probe.frag) and read back without waiting for the GPU (the reading is
 * picked up on the next drawing). [Subject] finds the main person's depth in it, and the
 * glass focus glides there. GL thread only.
 */
class FocusProbe(private val context: Context) {
    private val n = 24
    private var program = 0
    private var failed = false
    private var quadVbo = 0
    private var fbo = 0
    private var tex = 0
    private var pbo = 0
    private val uniforms = HashMap<String, Int>()

    private var pending = false
    private var lastProbeNs = 0L
    private var key: Any? = null
    private var target = Float.NaN     // the person's depth, as last measured (small wobbles ignored)
    private var shown = Float.NaN      // what the drawing uses, gliding toward [target]
    private var lastNs = 0L

    /** A reading is on its way: one more drawing picks it up. */
    val waiting get() = pending

    /**
     * The glass focus to draw with. [manual]: the Glass focus setting; [follow] 0..1: how far to
     * go from it toward keeping the person on the glass (at 1, [manual] 0.5 puts them on it).
     * [fresh]: a new video frame. [key] changes when the item does.
     */
    fun focus(key: Any?, depth: Int, depthLoc: Int, inverted: Boolean, fmap: FloatArray, manual: Float, follow: Float, fresh: Boolean): Float {
        val now = System.nanoTime()
        if (key !== this.key) { this.key = key; target = Float.NaN; shown = Float.NaN; pending = false; lastProbeNs = 0L }
        if (pending) collect()?.let { measured(Subject.depth(it, n)) }
        if (!failed && !pending && (fresh || target.isNaN()) && now - lastProbeNs > 250_000_000L) {
            probe(depth, depthLoc, inverted, fmap)
            lastProbeNs = now
        }
        if (!target.isNaN()) {
            if (shown.isNaN()) shown = target
            else {
                val dt = ((now - lastNs) / 1e9f).coerceIn(0f, 0.5f)
                val tau = if (abs(target - shown) > 0.15f) 0.4f else 1.0f
                shown += (target - shown) * (1f - exp(-dt / tau))
            }
        }
        lastNs = now
        val p = if (shown.isNaN()) 0.5f else shown
        return (manual + follow * (p - 0.5f)).coerceIn(0f, 1f)
    }

    private fun measured(s: Float) {
        target = when {
            target.isNaN() || abs(s - target) > 0.2f -> s     // a first look, or a new shot
            abs(s - target) > 0.03f -> target + (s - target) * 0.5f
            else -> target                                    // small wobble: stay put
        }
    }

    private fun probe(depth: Int, depthLoc: Int, inverted: Boolean, fmap: FloatArray) {
        if (program == 0 && !setUp()) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, n, n)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depth)
        GLES30.glUniform1i(loc("dtex"), 0)
        GLES30.glUniform1i(loc("depth_loc"), depthLoc)
        GLES30.glUniform1i(loc("depth_inversion"), if (inverted) 1 else 0)
        GLES30.glUniform3f(loc("mapU"), fmap[0], fmap[1], fmap[2])
        GLES30.glUniform3f(loc("mapV"), fmap[3], fmap[4], fmap[5])
        GLES30.glUniform4f(loc("contentRect"), fmap[7], fmap[8], fmap[9], fmap[10])
        GLES30.glUniform1f(loc("cells"), n.toFloat())
        GlUtil.bindQuadAttrib(program, quadVbo)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
        GLES30.glReadPixels(0, 0, n, n, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        pending = true
    }

    private fun collect(): FloatArray? {
        pending = false
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
        val buf = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, n * n * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
        val out = buf?.let { b -> FloatArray(n * n) { i -> (b.get(i * 4).toInt() and 0xFF) / 255f } }
        if (buf != null) GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        return out
    }

    private fun setUp(): Boolean {
        program = runCatching { GlUtil.program(context, "shaders/steady.vert", "shaders/focus_probe.frag") }
            .onFailure { Log.w("HoloLoop", "focus probe shader failed", it); failed = true }.getOrDefault(0)
        if (program == 0) return false
        quadVbo = GlUtil.fullscreenQuadVbo()
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0); tex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, n, n, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glGenFramebuffers(1, ids, 0); fbo = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        GLES30.glGenBuffers(1, ids, 0); pbo = ids[0]
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo)
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, n * n * 4, null, GLES30.GL_STREAM_READ)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        return true
    }

    private fun loc(name: String) = uniforms.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    fun release() {
        if (program != 0) GLES30.glDeleteProgram(program)
        if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (pbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(pbo), 0)
        if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        program = 0; tex = 0; fbo = 0; pbo = 0; quadVbo = 0; uniforms.clear(); failed = false
        pending = false; key = null; target = Float.NaN; shown = Float.NaN
    }
}
