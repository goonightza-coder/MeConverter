package com.goonightza.meconverter.engine

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/**
 * Noise filter on the GPU, in the same pass that already resizes the picture (so it costs almost no time).
 * Edge-preserving: each pixel is averaged only with neighbours of a similar colour, so grain goes and edges stay.
 * The encoder chip then spends its bits on the picture instead of on noise. SDR only.
 */
class Denoise(private val strength: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(strength, useHdr)

    private class Program(strength: Float, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val prog: GlProgram = try { GlProgram(VS, FS) } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        private var w = 1; private var h = 1
        init {
            prog.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            val id = GlUtil.create4x4IdentityMatrix()
            prog.setFloatsUniform("uTransformationMatrix", id); prog.setFloatsUniform("uTexTransformationMatrix", id)
            // colour distance that still counts as "the same surface": grows with the measured noise
            val s = 0.02f + strength * 0.07f
            prog.setFloatUniform("uInv", -0.5f / (s * s))
        }
        override fun configure(inputWidth: Int, inputHeight: Int): Size { w = inputWidth; h = inputHeight; return Size(inputWidth, inputHeight) }
        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                prog.use()
                prog.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                prog.setFloatsUniform("uTexel", floatArrayOf(1f / w, 1f / h))
                prog.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e, presentationTimeUs) }
        }
        override fun release() { super.release(); try { prog.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) } }
    }

    companion object {
        private const val VS = """#version 100
attribute vec4 aFramePosition;
uniform mat4 uTransformationMatrix;
uniform mat4 uTexTransformationMatrix;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = uTransformationMatrix * aFramePosition;
  vec4 p = vec4(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5, 0.0, 1.0);
  vTexSamplingCoord = (uTexTransformationMatrix * p).xy;
}"""
        private const val FS = """#version 100
precision mediump float;
uniform sampler2D uTexSampler;
uniform vec2 uTexel;
uniform float uInv;
varying vec2 vTexSamplingCoord;
void tap(vec2 o, float sw, vec3 c0, inout vec3 sum, inout float ws) {
  vec3 c = texture2D(uTexSampler, vTexSamplingCoord + o * uTexel).rgb;
  vec3 d = c - c0;
  float w = sw * exp(uInv * dot(d, d) / 3.0);
  sum += c * w; ws += w;
}
void main() {
  vec4 c0 = texture2D(uTexSampler, vTexSamplingCoord);
  vec3 sum = c0.rgb; float ws = 1.0;
  tap(vec2(1.0, 0.0), 0.9, c0.rgb, sum, ws); tap(vec2(-1.0, 0.0), 0.9, c0.rgb, sum, ws);
  tap(vec2(0.0, 1.0), 0.9, c0.rgb, sum, ws); tap(vec2(0.0, -1.0), 0.9, c0.rgb, sum, ws);
  tap(vec2(1.0, 1.0), 0.65, c0.rgb, sum, ws); tap(vec2(-1.0, 1.0), 0.65, c0.rgb, sum, ws);
  tap(vec2(1.0, -1.0), 0.65, c0.rgb, sum, ws); tap(vec2(-1.0, -1.0), 0.65, c0.rgb, sum, ws);
  tap(vec2(2.0, 0.0), 0.4, c0.rgb, sum, ws); tap(vec2(-2.0, 0.0), 0.4, c0.rgb, sum, ws);
  tap(vec2(0.0, 2.0), 0.4, c0.rgb, sum, ws); tap(vec2(0.0, -2.0), 0.4, c0.rgb, sum, ws);
  gl_FragColor = vec4(sum / ws, c0.a);
}"""
    }
}

/**
 * Softens just enough before a reduction that is not a clean half (like 1080 → 720): one GPU resize step reads only
 * 2×2 source pixels per new pixel, so at 2/3 fine detail (fabric, leaves, small text) came out slightly off — VMAF
 * 73 on one such scene on the OnePlus 10T (3.0/3.1) while the rest scored 98–100. A tent filter as wide as the step,
 * like a proper resize does. 9 texture reads per pixel, before the picture gets smaller.
 */
class AntiAlias(private val stepX: Float, private val stepY: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(stepX, stepY, useHdr)

    private class Program(private val sx: Float, private val sy: Float, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val prog: GlProgram = try { GlProgram(VS, FS) } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) }
        private var w = 1; private var h = 1
        init {
            prog.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            val id = GlUtil.create4x4IdentityMatrix()
            prog.setFloatsUniform("uTransformationMatrix", id); prog.setFloatsUniform("uTexTransformationMatrix", id)
        }
        override fun configure(inputWidth: Int, inputHeight: Int): Size { w = inputWidth; h = inputHeight; return Size(inputWidth, inputHeight) }
        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                prog.use()
                prog.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                prog.setFloatsUniform("uOff", floatArrayOf(sx / w, sy / h))
                prog.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e, presentationTimeUs) }
        }
        override fun release() { super.release(); try { prog.delete() } catch (e: GlUtil.GlException) { throw VideoFrameProcessingException(e) } }
    }

    companion object {
        /** The extra softening for a reduction from [from] to [to] pixels (0 = none needed). */
        fun step(from: Int, to: Int): Float { val r = to.toFloat() / from.coerceAtLeast(1); return if (r <= 0.5f || r >= 0.95f) 0f else (1f / r - 1f).coerceIn(0f, 1f) }
        private const val VS = """#version 100
attribute vec4 aFramePosition;
uniform mat4 uTransformationMatrix;
uniform mat4 uTexTransformationMatrix;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = uTransformationMatrix * aFramePosition;
  vec4 p = vec4(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5, 0.0, 1.0);
  vTexSamplingCoord = (uTexTransformationMatrix * p).xy;
}"""
        private const val FS = """#version 100
precision mediump float;
uniform sampler2D uTexSampler;
uniform vec2 uOff;
varying vec2 vTexSamplingCoord;
vec4 t(float x, float y) { return texture2D(uTexSampler, vTexSamplingCoord + vec2(x, y) * uOff); }
void main() {
  vec4 c = t(0.0, 0.0) * 4.0
    + (t(1.0, 0.0) + t(-1.0, 0.0) + t(0.0, 1.0) + t(0.0, -1.0)) * 2.0
    + (t(1.0, 1.0) + t(-1.0, 1.0) + t(1.0, -1.0) + t(-1.0, -1.0));
  gl_FragColor = c / 16.0;
}"""
    }
}
