package com.vsu.upscaler.ui

import android.content.Context
import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max

/** GLES3 two-pass EASU-style reconstruction + CAS output surface for MediaProjection mode. */
class EasuCasGLSurfaceView(context: Context) : GLSurfaceView(context) {
    private val upscalerRenderer = EasuCasRenderer()

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setZOrderOnTop(true)
        setRenderer(upscalerRenderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        setPreserveEGLContextOnPause(true)
    }

    fun submitFrame(width: Int, height: Int, rgba: ByteBuffer) {
        upscalerRenderer.submitFrame(width, height, rgba)
        requestRender()
    }
}

private class EasuCasRenderer : GLSurfaceView.Renderer {
    private val positions = makeBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texCoords = makeBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
    private val lock = Any()
    private var pendingFrame: ByteBuffer? = null
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var hasFrame = false

    private var inputTexture = 0
    private var outputTexture = 0
    private var framebuffer = 0
    private var easuProgram = 0
    private var casProgram = 0
    private var inputWidth = 0
    private var inputHeight = 0
    private var outputWidth = 1
    private var outputHeight = 1
    private var ready = false

    fun submitFrame(width: Int, height: Int, data: ByteBuffer) {
        synchronized(lock) {
            pendingWidth = width
            pendingHeight = height
            pendingFrame = data.asReadOnlyBuffer()
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 0f)

        val vertex = """
            #version 300 es
            in vec2 aPosition;
            in vec2 aTexCoord;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """.trimIndent()

        val easu = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uInput;
            in vec2 vTexCoord;
            out vec4 outColor;
            vec3 tap(vec2 uv) { return texture(uInput, clamp(uv, vec2(0.0), vec2(1.0))).rgb; }
            void main() {
                vec2 px = 1.0 / vec2(textureSize(uInput, 0));
                vec3 c = tap(vTexCoord);
                vec3 n = tap(vTexCoord + vec2(0.0, -px.y));
                vec3 s = tap(vTexCoord + vec2(0.0,  px.y));
                vec3 w = tap(vTexCoord + vec2(-px.x, 0.0));
                vec3 e = tap(vTexCoord + vec2( px.x, 0.0));
                vec3 lo = min(c, min(min(n, s), min(w, e)));
                vec3 hi = max(c, max(max(n, s), max(w, e)));
                vec3 edge = abs((n + s) - (w + e));
                float edgeFactor = clamp(max(max(edge.r, edge.g), edge.b) * 2.0, 0.0, 0.5);
                vec3 smoothColor = (n + s + w + e + 4.0 * c) * 0.125;
                vec3 reconstructed = clamp(mix(smoothColor, c, edgeFactor), lo, hi);
                outColor = vec4(reconstructed, 1.0);
            }
        """.trimIndent()

        val cas = """
            #version 300 es
            precision mediump float;
            uniform sampler2D uInput;
            uniform float uSharpness;
            in vec2 vTexCoord;
            out vec4 outColor;
            void main() {
                vec2 px = 1.0 / vec2(textureSize(uInput, 0));
                vec3 c = texture(uInput, vTexCoord).rgb;
                vec3 n = texture(uInput, vTexCoord + vec2(0.0, -px.y)).rgb;
                vec3 s = texture(uInput, vTexCoord + vec2(0.0,  px.y)).rgb;
                vec3 w = texture(uInput, vTexCoord + vec2(-px.x, 0.0)).rgb;
                vec3 e = texture(uInput, vTexCoord + vec2( px.x, 0.0)).rgb;
                vec3 lo = min(c, min(min(n, s), min(w, e)));
                vec3 hi = max(c, max(max(n, s), max(w, e)));
                vec3 amp = clamp(min(lo, vec3(2.0) - hi) / max(hi, vec3(0.001)), 0.0, 1.0);
                vec3 weight = -amp * (clamp(uSharpness, 0.0, 1.0) * 0.2);
                vec3 sharpened = ((n + s + w + e) * weight + c) / (vec3(1.0) + 4.0 * weight);
                outColor = vec4(clamp(sharpened, 0.0, 1.0), 1.0);
            }
        """.trimIndent()

        easuProgram = createProgram(vertex, easu)
        casProgram = createProgram(vertex, cas)
        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        inputTexture = textures[0]
        outputTexture = textures[1]
        configureTexture(inputTexture)
        configureTexture(outputTexture)
        val fbo = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        framebuffer = fbo[0]
        ready = easuProgram != 0 && casProgram != 0 && framebuffer != 0
        allocateOutput()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        outputWidth = max(1, width)
        outputHeight = max(1, height)
        allocateOutput()
    }

    override fun onDrawFrame(gl: GL10?) {
        if (!ready) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }
        val next = synchronized(lock) {
            val item = pendingFrame?.let { Triple(pendingWidth, pendingHeight, it) }
            pendingFrame = null
            item
        }
        if (next != null) {
            val (w, h, pixels) = next
            if (w != inputWidth || h != inputHeight) {
                inputWidth = w
                inputHeight = h
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexture)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexture)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            hasFrame = true
        }
        if (!hasFrame) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        // Pass 1: reconstruct the lower-resolution mirrored frame at display resolution.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glUseProgram(easuProgram)
        bindQuad(easuProgram, inputTexture)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Pass 2: CAS sharpening, then present to the secure touch-through overlay.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glUseProgram(casProgram)
        bindQuad(casProgram, outputTexture)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(casProgram, "uSharpness"), 0.80f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    private fun allocateOutput() {
        if (outputTexture == 0 || framebuffer == 0) return
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outputTexture)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, outputWidth, outputHeight, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outputTexture, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Output framebuffer incomplete: 0x" + Integer.toHexString(status))
            ready = false
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun bindQuad(program: Int, texture: Int) {
        val p = GLES30.glGetAttribLocation(program, "aPosition")
        val t = GLES30.glGetAttribLocation(program, "aTexCoord")
        positions.position(0)
        GLES30.glEnableVertexAttribArray(p)
        GLES30.glVertexAttribPointer(p, 2, GLES30.GL_FLOAT, false, 0, positions)
        texCoords.position(0)
        GLES30.glEnableVertexAttribArray(t)
        GLES30.glVertexAttribPointer(t, 2, GLES30.GL_FLOAT, false, 0, texCoords)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uInput"), 0)
    }

    private fun configureTexture(texture: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        if (vs == 0 || fs == 0) return 0
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Program link failed: " + GLES30.glGetProgramInfoLog(program))
            GLES30.glDeleteProgram(program)
            return 0
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile failed: " + GLES30.glGetShaderInfoLog(shader))
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private const val TAG = "VSU_GLES"
        private fun makeBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(values); position(0) }
    }
}
