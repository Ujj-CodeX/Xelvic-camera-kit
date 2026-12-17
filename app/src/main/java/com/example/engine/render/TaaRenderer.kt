package com.example.engine.render

import android.opengl.EGL14
import android.opengl.GLES30

/**
 * R5 rigid-only TAA resources.
 *
 * - Velocity: RGBA16F target (xy = UV motion, a = rigid-valid mask) with the scene depth texture
 *   attached, so occluded prop pixels are not marked.
 * - History: two RGBA16F textures; the resolve pass writes colour+depth into the write history and
 *   an RGBA8 resolve texture via MRT, then blits the RGBA8 attachment back to the scene FBO.
 *
 * The pass is entirely opt-in; `ensureTargets` fails closed when half-float render targets or the
 * scene depth texture are unavailable, and the caller then skips TAA for the frame.
 */
class TaaRenderer {

    companion object {
        private const val VS_VELOCITY = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            uniform mat4 uCurrentMVP;
            uniform mat4 uPrevMVP;
            out vec4 vCurrClip;
            out vec4 vPrevClip;
            void main() {
                vCurrClip = uCurrentMVP * vec4(aPosition, 1.0);
                vPrevClip = uPrevMVP * vec4(aPosition, 1.0);
                gl_Position = vCurrClip;
            }
        """

        private const val FS_VELOCITY = """#version 300 es
            precision highp float;
            in vec4 vCurrClip;
            in vec4 vPrevClip;
            out vec4 fragColor;
            void main() {
                if (vCurrClip.w <= 0.0001 || vPrevClip.w <= 0.0001) {
                    fragColor = vec4(0.0);
                    return;
                }
                vec2 currNdc = vCurrClip.xy / vCurrClip.w;
                vec2 prevNdc = vPrevClip.xy / vPrevClip.w;
                fragColor = vec4((currNdc - prevNdc) * 0.5, 0.0, 1.0);
            }
        """

        private const val VS_TAA_QUAD = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            out vec2 vUv;
            void main() {
                vUv = aPosition * 0.5 + 0.5;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val FS_TAA = """#version 300 es
            precision highp float;
            in vec2 vUv;
            uniform sampler2D uCurrent;
            uniform sampler2D uHistory;
            uniform sampler2D uVelocity;
            uniform sampler2D uDepth;
            uniform vec2 uTexel;
            uniform float uHistoryWeight;
            uniform float uNear;
            uniform float uFar;
            out vec4 fragColor;
            out vec4 fragHistory;

            float linearDepth(float d) {
                float z = d * 2.0 - 1.0;
                return (2.0 * uNear * uFar) / ((uFar + uNear) - z * (uFar - uNear));
            }

            void main() {
                vec4 current = texture(uCurrent, vUv);
                float linear = linearDepth(texture(uDepth, vUv).r);
                vec4 velocity = texture(uVelocity, vUv);
                vec3 rgb = current.rgb;

                if (velocity.a > 0.5 && uHistoryWeight > 0.0) {
                    vec2 prevUv = vUv - velocity.xy;
                    if (prevUv.x >= 0.0 && prevUv.x <= 1.0 &&
                        prevUv.y >= 0.0 && prevUv.y <= 1.0) {
                        vec3 minC = current.rgb;
                        vec3 maxC = current.rgb;
                        for (int y = -1; y <= 1; y++) {
                            for (int x = -1; x <= 1; x++) {
                                vec3 s = texture(uCurrent, vUv + vec2(float(x), float(y)) * uTexel).rgb;
                                minC = min(minC, s);
                                maxC = max(maxC, s);
                            }
                        }
                        vec4 history = texture(uHistory, prevUv);
                        float historyDepth = history.a;
                        bool depthOk = historyDepth <= 0.0 ||
                            abs(historyDepth - linear) <= max(0.02, linear * 0.02);
                        if (depthOk) {
                            rgb = mix(current.rgb, clamp(history.rgb, minC, maxC), uHistoryWeight);
                        }
                    }
                }
                fragColor = vec4(rgb, current.a);
                fragHistory = vec4(rgb, linear);
            }
        """
    }

    private var velocityProgram = 0
    private var resolveProgram = 0
    private var quadVao = 0
    private var quadVbo = 0
    private var uVelocityCurrent = -1
    private var uVelocityPrev = -1

    private var velocityFbo = 0
    private var velocityTex = 0
    private var resolveTex = 0
    private val resolveFbos = IntArray(2)
    private val historyTexs = IntArray(2)
    private var width = 0
    private var height = 0
    private var depthTexId = 0
    private var historyRead = 0
    private var historyValid = false

    var lastVelocityDrawCount: Int = 0
        private set
    var lastResolveExecuted: Boolean = false
        private set
    var targetsReady: Boolean = false
        private set

    /** Owner-scoped estimate: velocity + resolve + two history textures at the current size. */
    val estimatedTargetBytes: Long
        get() = if (targetsReady) RtMemoryBudget.taaTargetBytes(width, height) else 0L

    /**
     * Releases the TAA targets when the feature is inactive. Keeps the programs and VAO/VBO, so
     * reactivation is `ensureTargets` only (no shader recompilation). Must run on the GL thread.
     *
     * The generation guard makes a queued trim a no-op if the EGL context was lost between the
     * request and the GL-thread execution; deleting old-context names against the new context is the
     * invalid-delete failure class. [resourceOwner] may be null only in headless tests.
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
     * P4.2: invalidates the per-frame velocity and resolve colour attachments after `resolve` has
     * copied the result to the scene target. History textures are deliberate temporal state and are
     * never invalidated.
     */
    fun invalidateTransientFramebuffers(invalidator: GlFramebufferInvalidator) {
        if (!targetsReady) return
        if (velocityFbo != 0) invalidator.invalidateColor(velocityFbo, "taaVelocity")
        val resolveFbo = resolveFbos[historyRead]
        if (resolveFbo != 0) invalidator.invalidateColor(resolveFbo, "taaResolve")
    }

    fun init(resourceOwner: GlResourceOwner?) {
        if (velocityProgram != 0 || !hasActiveGlContext()) return
        try {
            velocityProgram = createProgram(VS_VELOCITY, FS_VELOCITY)
            resolveProgram = createProgram(VS_TAA_QUAD, FS_TAA)
            if (velocityProgram == 0 || resolveProgram == 0) {
                release(resourceOwner)
                return
            }
            uVelocityCurrent = GLES30.glGetUniformLocation(velocityProgram, "uCurrentMVP")
            uVelocityPrev = GLES30.glGetUniformLocation(velocityProgram, "uPrevMVP")

            val vaos = IntArray(1)
            val vbos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            GLES30.glGenBuffers(1, vbos, 0)
            quadVao = vaos[0]
            quadVbo = vbos[0]
            if (quadVao == 0 || quadVbo == 0) {
                release(resourceOwner)
                return
            }
            resourceOwner?.trackProgram(velocityProgram)
            resourceOwner?.trackProgram(resolveProgram)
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
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER, quad.size * 4, buffer, GLES30.GL_STATIC_DRAW
            )
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        } catch (_: Throwable) {
            release(resourceOwner)
        }
    }

    fun clearHistory() {
        historyValid = false
        historyRead = 0
        lastResolveExecuted = false
    }

    /** Resets handles after a context loss without issuing GL calls against the new context. */
    fun onContextLost() {
        velocityProgram = 0
        resolveProgram = 0
        quadVao = 0
        quadVbo = 0
        velocityFbo = 0
        velocityTex = 0
        resolveTex = 0
        resolveFbos.fill(0)
        historyTexs.fill(0)
        width = 0
        height = 0
        depthTexId = 0
        historyRead = 0
        historyValid = false
        targetsReady = false
        lastVelocityDrawCount = 0
        lastResolveExecuted = false
    }

    fun release(resourceOwner: GlResourceOwner?) {
        releaseTargets(resourceOwner)
        if (resourceOwner != null) {
            if (velocityProgram != 0) resourceOwner.queueDeleteProgram(velocityProgram)
            if (resolveProgram != 0) resourceOwner.queueDeleteProgram(resolveProgram)
            if (quadVao != 0) resourceOwner.queueDeleteVao(quadVao)
            if (quadVbo != 0) resourceOwner.queueDeleteBuffer(quadVbo)
        } else if (hasActiveGlContext()) {
            try {
                if (velocityProgram != 0) GLES30.glDeleteProgram(velocityProgram)
                if (resolveProgram != 0) GLES30.glDeleteProgram(resolveProgram)
                if (quadVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0)
                if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            } catch (_: Throwable) {
            }
        }
        velocityProgram = 0
        resolveProgram = 0
        quadVao = 0
        quadVbo = 0
    }

    fun ensureTargets(
        targetWidth: Int,
        targetHeight: Int,
        sceneDepthTextureId: Int,
        resourceOwner: GlResourceOwner?
    ): Boolean {
        if (!hasActiveGlContext()) return false
        if (targetWidth <= 0 || targetHeight <= 0 || sceneDepthTextureId == 0) return false
        if (targetsReady && width == targetWidth && height == targetHeight &&
            depthTexId == sceneDepthTextureId
        ) {
            return true
        }
        releaseTargets(resourceOwner)
        width = targetWidth
        height = targetHeight
        depthTexId = sceneDepthTextureId
        return try {
            val fbos = IntArray(1)
            val texs = IntArray(1)

            // Velocity target + the scene depth texture (depth test without depth writes).
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            velocityFbo = fbos[0]
            velocityTex = texs[0]
            if (velocityFbo == 0 || velocityTex == 0) {
                releaseTargets(resourceOwner)
                return false
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, velocityTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, width, height, 0,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, velocityFbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, velocityTex, 0
            )
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_TEXTURE_2D, sceneDepthTextureId, 0
            )
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                releaseTargets(resourceOwner)
                return false
            }
            resourceOwner?.trackFramebuffer(velocityFbo)
            resourceOwner?.trackTexture(velocityTex)

            // Shared RGBA8 resolve texture + two RGBA16F history textures.
            GLES30.glGenTextures(1, texs, 0)
            resolveTex = texs[0]
            if (resolveTex == 0) {
                releaseTargets(resourceOwner)
                return false
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, resolveTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            resourceOwner?.trackTexture(resolveTex)

            for (i in 0..1) {
                GLES30.glGenTextures(1, texs, 0)
                historyTexs[i] = texs[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, historyTexs[i])
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, width, height, 0,
                    GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
                )
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                resourceOwner?.trackTexture(historyTexs[i])

                GLES30.glGenFramebuffers(1, fbos, 0)
                resolveFbos[i] = fbos[0]
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, resolveFbos[i])
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, resolveTex, 0
                )
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT1,
                    GLES30.GL_TEXTURE_2D, historyTexs[i], 0
                )
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    releaseTargets(resourceOwner)
                    return false
                }
                resourceOwner?.trackFramebuffer(resolveFbos[i])
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            targetsReady = true
            historyValid = false
            historyRead = 0
            true
        } catch (_: Throwable) {
            releaseTargets(resourceOwner)
            false
        }
    }

    fun beginVelocity(): Boolean {
        if (!targetsReady || velocityProgram == 0) return false
        lastVelocityDrawCount = 0
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, velocityFbo)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(false)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(velocityProgram)
        return true
    }

    fun drawPrimitive(
        vao: Int,
        indexCount: Int,
        indexType: Int,
        currentMvp: FloatArray,
        previousMvp: FloatArray
    ) {
        if (!targetsReady || velocityProgram == 0 || vao == 0 || indexCount <= 0) return
        if (uVelocityCurrent != -1) {
            GLES30.glUniformMatrix4fv(uVelocityCurrent, 1, false, currentMvp, 0)
        }
        if (uVelocityPrev != -1) {
            GLES30.glUniformMatrix4fv(uVelocityPrev, 1, false, previousMvp, 0)
        }
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, indexType, 0)
        GLES30.glBindVertexArray(0)
        lastVelocityDrawCount++
    }

    /**
     * Resolves TAA into [sceneFboId]. Returns false when the targets are unavailable or the scene
     * handles are missing; the caller then leaves the current frame un-TAA'd.
     */
    fun resolve(
        sceneColorTextureId: Int,
        sceneFboId: Int,
        sceneDepthTextureId: Int,
        targetWidth: Int,
        targetHeight: Int,
        near: Float,
        far: Float,
        historyWeight: Float
    ): Boolean {
        lastResolveExecuted = false
        if (!targetsReady || resolveProgram == 0 || sceneColorTextureId == 0 || sceneFboId == 0) {
            return false
        }
        if (targetWidth != width || targetHeight != height) return false
        val write = 1 - historyRead
        if (resolveFbos[write] == 0) return false
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, resolveFbos[write])
            GLES30.glViewport(0, 0, width, height)
            GLES30.glDrawBuffers(
                2, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1), 0
            )
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(false)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GLES30.glColorMask(true, true, true, true)
            GLES30.glUseProgram(resolveProgram)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneColorTextureId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(
                GLES30.GL_TEXTURE_2D,
                if (historyValid) historyTexs[historyRead] else sceneColorTextureId
            )
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, velocityTex)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneDepthTextureId)

            GLES30.glUniform1i(GLES30.glGetUniformLocation(resolveProgram, "uCurrent"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(resolveProgram, "uHistory"), 1)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(resolveProgram, "uVelocity"), 2)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(resolveProgram, "uDepth"), 3)
            GLES30.glUniform2f(
                GLES30.glGetUniformLocation(resolveProgram, "uTexel"),
                1f / width,
                1f / height
            )
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(resolveProgram, "uHistoryWeight"),
                if (historyValid) historyWeight.coerceIn(0f, 1f) else 0f
            )
            GLES30.glUniform1f(GLES30.glGetUniformLocation(resolveProgram, "uNear"), near)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(resolveProgram, "uFar"), far)

            GLES30.glBindVertexArray(quadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindVertexArray(0)

            // Blit the RGBA8 resolve attachment back to the scene target (format-compatible).
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, resolveFbos[write])
            GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, sceneFboId)
            GLES30.glBlitFramebuffer(
                0, 0, width, height,
                0, 0, width, height,
                GLES30.GL_COLOR_BUFFER_BIT,
                GLES30.GL_NEAREST
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneFboId)
            GLES30.glDepthMask(true)

            for (unit in 3 downTo 0) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

            historyRead = write
            historyValid = true
            lastResolveExecuted = true
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    private fun releaseTargets(resourceOwner: GlResourceOwner?) {
        if (velocityFbo != 0) resourceOwner?.queueDeleteFramebuffer(velocityFbo)
        if (velocityTex != 0) resourceOwner?.queueDeleteTexture(velocityTex)
        if (resolveTex != 0) resourceOwner?.queueDeleteTexture(resolveTex)
        for (i in 0..1) {
            if (resolveFbos[i] != 0) resourceOwner?.queueDeleteFramebuffer(resolveFbos[i])
            if (historyTexs[i] != 0) resourceOwner?.queueDeleteTexture(historyTexs[i])
        }
        if (resourceOwner == null && hasActiveGlContext()) {
            try {
                if (velocityFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(velocityFbo), 0)
                if (velocityTex != 0) GLES30.glDeleteTextures(1, intArrayOf(velocityTex), 0)
                if (resolveTex != 0) GLES30.glDeleteTextures(1, intArrayOf(resolveTex), 0)
                for (i in 0..1) {
                    if (resolveFbos[i] != 0) {
                        GLES30.glDeleteFramebuffers(1, intArrayOf(resolveFbos[i]), 0)
                    }
                    if (historyTexs[i] != 0) {
                        GLES30.glDeleteTextures(1, intArrayOf(historyTexs[i]), 0)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        velocityFbo = 0
        velocityTex = 0
        resolveTex = 0
        resolveFbos.fill(0)
        historyTexs.fill(0)
        width = 0
        height = 0
        depthTexId = 0
        targetsReady = false
        historyValid = false
        historyRead = 0
    }

    private fun createProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        if (vs == 0 || fs == 0) return 0
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        // Fragment outputs are assigned in declaration order: fragColor=0, fragHistory=1.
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