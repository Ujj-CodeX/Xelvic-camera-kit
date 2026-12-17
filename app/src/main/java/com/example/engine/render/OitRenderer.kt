package com.example.engine.render

import android.opengl.EGL14
import android.opengl.GLES30

/**
 * R7 four-layer OIT renderer (depth peeling).
 *
 * Four layer targets (RGBA8 colour + D24 depth). Pass `i` keeps fragments nearer than the previous
 * layer's peeled depth (`OitPolicy.keepFragment`) and stores the peeled depth via `GL_LESS` depth
 * writes; pass 0 peels against the opaque scene depth texture. The peeled layers are composited
 * farthest-to-nearest onto the scene with premultiplied-alpha blending.
 */
class OitRenderer {

    companion object {
        private const val VS_COMPOSITE = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            out vec2 vUv;
            void main() {
                vUv = aPosition * 0.5 + 0.5;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val FS_COMPOSITE = """#version 300 es
            precision mediump float;
            in vec2 vUv;
            uniform sampler2D uLayer;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uLayer, vUv);
            }
        """
    }

    private var compositeProgram = 0
    private var quadVao = 0
    private var quadVbo = 0
    private val layerFbos = IntArray(OitPolicy.MAX_LAYERS)
    private val layerColorTexs = IntArray(OitPolicy.MAX_LAYERS)
    private val layerDepthTexs = IntArray(OitPolicy.MAX_LAYERS)
    private var width = 0
    private var height = 0
    private var sceneDepthTexId = 0

    var targetsReady: Boolean = false
        private set
    var lastLayersRendered: Int = 0
        private set

    /** Owner-scoped estimate: `MAX_LAYERS` x (RGBA8 colour + D24 depth) at the current size. */
    val estimatedTargetBytes: Long
        get() = if (targetsReady) RtMemoryBudget.oitTargetBytes(width, height) else 0L

    /**
     * Releases the OIT layer targets when the feature is inactive. Keeps the composite program and
     * quad geometry, so reactivation is `ensureTargets` only. Must run on the GL thread; the
     * generation guard makes a queued trim a no-op after an EGL context loss.
     *
     * @return the estimated bytes released.
     */
    fun trimIdleTargets(resourceOwner: GlResourceOwner?, expectedContextGeneration: Int): Long {
        if (resourceOwner != null &&
            resourceOwner.contextGeneration != expectedContextGeneration
        ) {
            return 0L
        }
        if (!targetsReady) return 0L
        val bytes = estimatedTargetBytes
        releaseTargets(resourceOwner)
        return bytes
    }

    /** JVM-test seam: set the logical target state without an EGL context. Issues no GL calls. */
    internal fun setTargetStateForTest(width: Int, height: Int, ready: Boolean) {
        this.width = width
        this.height = height
        this.targetsReady = ready
    }

    /**
     * P4.2: after a successful composite the layer colour/depth attachments have no reader until the
     * next frame's `beginLayer` clears them. Invalidate both attachments per layer.
     */
    fun invalidateTransientFramebuffers(invalidator: GlFramebufferInvalidator) {
        if (!targetsReady) return
        for (i in 0 until OitPolicy.MAX_LAYERS) {
            if (layerFbos[i] != 0) {
                invalidator.invalidateColorAndDepth(layerFbos[i], "oitLayer$i")
            }
        }
    }

    fun init(resourceOwner: GlResourceOwner?) {
        if (compositeProgram != 0 || !hasActiveGlContext()) return
        try {
            compositeProgram = createProgram(VS_COMPOSITE, FS_COMPOSITE)
            if (compositeProgram == 0) return
            val vaos = IntArray(1)
            val vbos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            GLES30.glGenBuffers(1, vbos, 0)
            quadVao = vaos[0]
            quadVbo = vbos[0]
            if (quadVao == 0 || quadVbo == 0) return
            resourceOwner?.trackProgram(compositeProgram)
            resourceOwner?.trackVao(quadVao)
            resourceOwner?.trackBuffer(quadVbo)

            val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            val buffer = java.nio.ByteBuffer.allocateDirect(quad.size * 4)
                .order(java.nio.ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(quad)
            buffer.position(0)
            GLES30.glBindVertexArray(quadVao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, buffer, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        } catch (_: Throwable) {
            // Headless JVM test environment
        }
    }

    fun onContextLost() {
        compositeProgram = 0
        quadVao = 0
        quadVbo = 0
        layerFbos.fill(0)
        layerColorTexs.fill(0)
        layerDepthTexs.fill(0)
        width = 0
        height = 0
        sceneDepthTexId = 0
        targetsReady = false
        lastLayersRendered = 0
    }

    fun release(resourceOwner: GlResourceOwner?) {
        releaseTargets(resourceOwner)
        if (resourceOwner != null) {
            if (compositeProgram != 0) resourceOwner.queueDeleteProgram(compositeProgram)
            if (quadVao != 0) resourceOwner.queueDeleteVao(quadVao)
            if (quadVbo != 0) resourceOwner.queueDeleteBuffer(quadVbo)
        } else if (hasActiveGlContext()) {
            try {
                if (compositeProgram != 0) GLES30.glDeleteProgram(compositeProgram)
                if (quadVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0)
                if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            } catch (_: Throwable) {
            }
        }
        compositeProgram = 0
        quadVao = 0
        quadVbo = 0
    }

    fun ensureTargets(w: Int, h: Int, depthTexId: Int, resourceOwner: GlResourceOwner?): Boolean {
        if (!hasActiveGlContext()) return false
        if (w <= 0 || h <= 0 || depthTexId == 0 || compositeProgram == 0 || quadVao == 0) return false
        if (targetsReady && width == w && height == h && sceneDepthTexId == depthTexId) return true
        releaseTargets(resourceOwner)
        width = w
        height = h
        sceneDepthTexId = depthTexId
        return try {
            val fbos = IntArray(1)
            val texs = IntArray(1)
            for (i in 0 until OitPolicy.MAX_LAYERS) {
                GLES30.glGenTextures(1, texs, 0)
                layerColorTexs[i] = texs[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, layerColorTexs[i])
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
                )
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                resourceOwner?.trackTexture(layerColorTexs[i])

                GLES30.glGenTextures(1, texs, 0)
                layerDepthTexs[i] = texs[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, layerDepthTexs[i])
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GlDepthFormat.INTERNAL_FORMAT, w, h, 0,
                    GLES30.GL_DEPTH_COMPONENT, GLES30.GL_UNSIGNED_INT, null
                )
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                resourceOwner?.trackTexture(layerDepthTexs[i])

                GLES30.glGenFramebuffers(1, fbos, 0)
                layerFbos[i] = fbos[0]
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, layerFbos[i])
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, layerColorTexs[i], 0
                )
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                    GLES30.GL_TEXTURE_2D, layerDepthTexs[i], 0
                )
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    releaseTargets(resourceOwner)
                    return false
                }
                resourceOwner?.trackFramebuffer(layerFbos[i])
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            targetsReady = true
            true
        } catch (_: Throwable) {
            releaseTargets(resourceOwner)
            false
        }
    }

    fun beginLayer(index: Int): Boolean {
        if (!targetsReady || index !in 0 until OitPolicy.MAX_LAYERS) return false
        val fbo = layerFbos[index]
        if (fbo == 0) return false
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        return true
    }

    fun previousDepthTextureFor(index: Int): Int =
        if (index <= 0) sceneDepthTexId else layerDepthTexs[index - 1]

    /**
     * Composites the peeled layers farthest-to-nearest onto [targetFboId].
     *
     * The layer targets hold straight (non-premultiplied) alpha, so the composite uses the standard
     * `over` operator: `dst = src.rgb * src.a + dst * (1 - src.a)`. Walking the layers from farthest
     * to nearest reproduces the exact back-to-front sum for alpha-blended props while leaving the
     * opaque scene untouched where no layer wrote.
     *
     * [targetFboId] must be the framebuffer the scene pass is currently drawing into — the MSAA
     * target when MSAA is on, otherwise the resolve target — so the composite survives the resolve.
     */
    fun composite(targetFboId: Int): Boolean {
        if (!targetsReady || compositeProgram == 0 || targetFboId == 0) return false
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFboId)
            GLES30.glViewport(0, 0, width, height)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(false)
            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glUseProgram(compositeProgram)
            val layerLoc = GLES30.glGetUniformLocation(compositeProgram, "uLayer")
            GLES30.glBindVertexArray(quadVao)
            var layers = 0
            for (i in OitPolicy.MAX_LAYERS - 1 downTo 0) {
                if (layerColorTexs[i] == 0) continue
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, layerColorTexs[i])
                if (layerLoc != -1) GLES30.glUniform1i(layerLoc, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                layers++
            }
            GLES30.glBindVertexArray(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(true)
            lastLayersRendered = layers
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    private fun releaseTargets(resourceOwner: GlResourceOwner?) {
        for (i in 0 until OitPolicy.MAX_LAYERS) {
            if (layerFbos[i] != 0) resourceOwner?.queueDeleteFramebuffer(layerFbos[i])
            if (layerColorTexs[i] != 0) resourceOwner?.queueDeleteTexture(layerColorTexs[i])
            if (layerDepthTexs[i] != 0) resourceOwner?.queueDeleteTexture(layerDepthTexs[i])
        }
        if (resourceOwner == null && hasActiveGlContext()) {
            try {
                for (i in 0 until OitPolicy.MAX_LAYERS) {
                    if (layerFbos[i] != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(layerFbos[i]), 0)
                    if (layerColorTexs[i] != 0) {
                        GLES30.glDeleteTextures(1, intArrayOf(layerColorTexs[i]), 0)
                    }
                    if (layerDepthTexs[i] != 0) {
                        GLES30.glDeleteTextures(1, intArrayOf(layerDepthTexs[i]), 0)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        layerFbos.fill(0)
        layerColorTexs.fill(0)
        layerDepthTexs.fill(0)
        width = 0
        height = 0
        sceneDepthTexId = 0
        targetsReady = false
        lastLayersRendered = 0
    }

    private fun createProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        if (vs == 0 || fs == 0) return 0
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            GLES30.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun hasActiveGlContext(): Boolean {
        return try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            false
        }
    }
}