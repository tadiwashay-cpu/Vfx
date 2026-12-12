package com.vvfx.feature.effects.gl

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Minimal GL program wrapper. Unlike Media3's GlProgram it tolerates uniforms the driver optimised
 * away (glUniform* with location -1 is a no-op), which matters because which uniforms survive
 * compilation varies between GPUs.
 */
internal class FxProgram(vertexSource: String, fragmentSource: String) {
    val id: Int
    private val positionLocation: Int
    private val uniforms = HashMap<String, Int>()

    init {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vs)
        GLES20.glAttachShader(id, fs)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(id)
            GLES20.glDeleteProgram(id)
            throw IllegalStateException("FX program link failed: $log")
        }
        positionLocation = GLES20.glGetAttribLocation(id, "aPosition")
    }

    fun use() = GLES20.glUseProgram(id)

    private fun location(name: String): Int = uniforms.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }

    fun set1f(name: String, v: Float) {
        val l = location(name)
        if (l >= 0) GLES20.glUniform1f(l, v)
    }

    fun set2f(name: String, x: Float, y: Float) {
        val l = location(name)
        if (l >= 0) GLES20.glUniform2f(l, x, y)
    }

    fun set4f(name: String, x: Float, y: Float, z: Float, w: Float) {
        val l = location(name)
        if (l >= 0) GLES20.glUniform4f(l, x, y, z, w)
    }

    fun set3f(name: String, v: FloatArray) {
        val l = location(name)
        if (l >= 0) GLES20.glUniform3f(l, v[0], v[1], v[2])
    }

    /** [columnMajor] is a 3x3 matrix in GL (column-major) order. */
    /** Sets the first [count] elements of a `vec3` array uniform from [values] (3 floats each). */
    fun set3fv(name: String, values: FloatArray, count: Int) {
        val l = location(name)
        if (l >= 0 && count > 0) GLES20.glUniform3fv(l, count, values, 0)
    }

    /** Sets the first [count] elements of a `vec4` array uniform from [values] (4 floats each). */
    fun set4fv(name: String, values: FloatArray, count: Int) {
        val l = location(name)
        if (l >= 0 && count > 0) GLES20.glUniform4fv(l, count, values, 0)
    }

    fun setMat3(name: String, columnMajor: FloatArray) {
        val l = location(name)
        if (l >= 0) GLES20.glUniformMatrix3fv(l, 1, false, columnMajor, 0)
    }

    /** [columnMajor] is a 4x4 matrix in GL (column-major) order. */
    fun setMat4(name: String, columnMajor: FloatArray) {
        val l = location(name)
        if (l >= 0) GLES20.glUniformMatrix4fv(l, 1, false, columnMajor, 0)
    }

    /** Binds a `GL_TEXTURE_EXTERNAL_OES` texture (decoder output) to a samplerExternalOES. */
    fun bindExternalTexture(name: String, unit: Int, textureId: Int) {
        val l = location(name)
        if (l < 0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(l, unit)
    }

    fun bindTexture(name: String, unit: Int, textureId: Int) {
        val l = location(name)
        if (l < 0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(l, unit)
    }

    /** Draws the full-frame quad into the currently bound framebuffer. */
    fun drawQuad() {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionLocation)
    }

    fun delete() = GLES20.glDeleteProgram(id)

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("FX shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private val QUAD: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    }
}

/** An offscreen color texture with its framebuffer. */
internal class RenderTarget(val textureId: Int, val fboId: Int, val width: Int = 0, val height: Int = 0) {
    fun delete() {
        GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
    }

    companion object {
        /** A [width]x[height] texture (linear filtering, clamped edges) with a framebuffer on it. */
        fun create(width: Int, height: Int, highPrecision: Boolean): RenderTarget {
            val tex = androidx.media3.common.util.GlUtil.createTexture(width, height, highPrecision)
            val fbo = androidx.media3.common.util.GlUtil.createFboForTexture(tex)
            return RenderTarget(tex, fbo, width, height)
        }
    }
}

/** Recycles intermediate frame-sized render targets between passes. */
internal class RenderTargetPool(private val highPrecision: Boolean) {
    private val free = ArrayDeque<RenderTarget>()
    private val all = mutableListOf<RenderTarget>()
    var width = 0
        private set
    var height = 0
        private set

    fun ensureSize(w: Int, h: Int) {
        if (w == width && h == height) return
        release()
        width = w
        height = h
    }

    fun acquire(): RenderTarget {
        free.removeFirstOrNull()?.let { return it }
        return RenderTarget.create(width, height, highPrecision).also { all += it }
    }

    fun recycle(target: RenderTarget) {
        if (target !in free) free.addLast(target)
    }

    fun release() {
        all.forEach { it.delete() }
        all.clear()
        free.clear()
    }
}

/** Small matrix helpers producing GL column-major mat3 arrays. */
internal object Mat3 {
    val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** Converts a row-major 3x3 to column-major. */
    fun transpose(rowMajor: FloatArray): FloatArray = floatArrayOf(
        rowMajor[0], rowMajor[3], rowMajor[6],
        rowMajor[1], rowMajor[4], rowMajor[7],
        rowMajor[2], rowMajor[5], rowMajor[8],
    )

    /**
     * Inverse of "scale, rotate clockwise by [rotationDeg], then translate by (tx, ty) pixels" in
     * a y-up, frame-centred coordinate system. Positive [ty] here is up.
     */
    fun inverseTransform(scale: Float, rotationDeg: Float, tx: Float, ty: Float): FloatArray =
        transpose(inverseRowMajor(scale, rotationDeg, tx, ty))

    /** [inverseTransform] in row-major order; its first two rows are what the shaders' `uRows` take. */
    fun inverseRowMajor(scale: Float, rotationDeg: Float, tx: Float, ty: Float): FloatArray {
        val s = if (kotlin.math.abs(scale) < 1e-4f) 1e-4f else scale
        val theta = Math.toRadians(-rotationDeg.toDouble())
        // Inverse rotation is R(-theta).
        val c = kotlin.math.cos(-theta).toFloat()
        val sn = kotlin.math.sin(-theta).toFloat()
        return floatArrayOf(
            c / s, -sn / s, -(c * tx - sn * ty) / s,
            sn / s, c / s, -(sn * tx + c * ty) / s,
            0f, 0f, 1f,
        )
    }
}
