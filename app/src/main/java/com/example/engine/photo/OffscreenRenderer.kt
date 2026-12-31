package com.example.engine.photo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix as AndroidMatrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import android.util.Log
import com.example.engine.perception.MultiFaceSupport
import com.example.engine.pkg.UvRegistry
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbPoseEvaluator
import com.example.engine.render.GlDepthFormat
import com.example.engine.render.MsaaPolicy
import com.example.engine.render.RenderGraph
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledMaterial
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * OffscreenRenderer (README Section 14, Section 16 & Section 21 Step 9):
 *
 * - Owns an explicit EGL14 context and Pbuffer surface on the background photo worker thread.
 * - Defines and tests EGL context sharing (`sharedContext: EGLContext`), falling back cleanly to an
 *   isolated owned EGLContext if the driver rejects sharing or if no preview context is supplied.
 * - Preserves strict GL-thread/resource ownership rules via `renderGraph.resourceOwner.bindGlThread()`.
 * - Renders the evaluated `CompiledEffect` offscreen into a bound FBO (`GL_RGBA` + `GL_DEPTH_COMPONENT24`)
 *   and composites the result over the full-resolution photograph.
 * - Provides a documented, deterministic CPU fallback (`renderCpuFallback`) for simple sprite effects
 *   or incompatible/headless devices that uses the exact same `SceneEvaluator` world matrices,
 *   `FaceMeshRenderer` 3D vertices, and `FacePoseAdapter.createCameraProjection` matrix so photo
 *   placement matches preview intent without any filter-specific code paths.
 */
class OffscreenRenderer {

    companion object {
        private const val TAG = "OffscreenRenderer"
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        private const val DEFAULT_MAX_OFFSCREEN_DIMENSION = 2560

        /** R3.1: clamps the policy sample request to the device's `GL_MAX_SAMPLES` (1 = disabled). */
        internal fun effectiveStillSamples(requested: Int, maxSamples: Int): Int {
            if (requested < MsaaPolicy.MIN_SAMPLES || maxSamples < MsaaPolicy.MIN_SAMPLES) return 1
            return requested.coerceAtMost(maxSamples)
        }

        private const val VS_BASE_PHOTO = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            out vec2 vUv;
            void main() {
                vUv = aPosition * 0.5 + 0.5;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """

        private const val FS_BASE_PHOTO = """#version 300 es
            precision mediump float;
            in vec2 vUv;
            uniform sampler2D uTexture;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uTexture, vUv);
            }
        """
    }

    enum class RenderBackend {
        EGL_OFFSCREEN,
        CPU_FALLBACK
    }

    data class SharingReport(
        val sharingRequested: Boolean,
        val isSharingActive: Boolean,
        val isEglInitialized: Boolean,
        val sharedContextHandle: Long,
        val ownedContextHandle: Long,
        val fallbackToUnsharedContext: Boolean
    )

    data class OffscreenRenderOutput(
        val bitmap: Bitmap,
        val backendUsed: RenderBackend,
        val renderedNodeCount: Int,
        val sharingReport: SharingReport,
        val allocatedOverlayBytes: Long,
        /**
         * R3.1: effective still-capture MSAA sample count. `1` means AA is disabled — including
         * every CPU-fallback result, which must never claim MSAA parity.
         */
        val msaaSamples: Int = 1,
        /**
         * Category 10 W4 (P-W4.0/P-W4.3): true when this output could not apply facial texture
         * transfer. The CPU fallback has no camera sampling / landmark UV mapping, so transfer is
         * unavailable there and the authored texture is rendered instead (never a CPU pixel
         * readback), for the primary face and every additional face instance alike.
         */
        val facialTransferUnavailable: Boolean = false
    )

    val renderGraph = RenderGraph()

    var eglDisplay: EGLDisplay? = null
        private set
    var eglConfig: EGLConfig? = null
        private set
    var eglContext: EGLContext? = null
        private set
    var eglSurface: EGLSurface? = null
        private set

    var isEglInitialized: Boolean = false
        private set
    var sharingRequested: Boolean = false
        private set
    var isSharingActive: Boolean = false
        private set
    var fallbackToUnsharedContext: Boolean = false
        private set
    var sharedContextHandle: Long = 0L
        private set
    var eglPbufferWidth: Int = 0
        private set
    var eglPbufferHeight: Int = 0
        private set

    private var fboId: Int = 0
    private var fboColorTexId: Int = 0
    private var fboDepthRboId: Int = 0
    /**
     * Category 10 W4 (P-W4.0): independent camera-source copy of the base photo for facial
     * transfer. Separate from `fboColorTexId` (the scene render target) so the transfer shader
     * never samples the framebuffer it is writing to (no feedback loop).
     */
    private var cameraSourceTexId: Int = 0
    private var fboWidth: Int = 0
    private var fboHeight: Int = 0

    // R3.1: still-capture MSAA draw target; `fboId` is the single-sample resolve destination.
    private var msaaFboId: Int = 0
    private var msaaColorRboId: Int = 0
    private var msaaDepthRboId: Int = 0
    private var msaaWidth: Int = 0
    private var msaaHeight: Int = 0
    private var msaaSamples: Int = 1

    /** R3.1 telemetry: effective still-capture samples (1 = disabled). */
    var lastStillMsaaSamples: Int = 1
        private set
    var lastStillMsaaApplied: Boolean = false
        private set

    // R3.1: fullscreen blit program used to seed the MSAA draw target from the base photo.
    private var basePhotoProgram: Int = 0
    private var basePhotoVao: Int = 0
    private var basePhotoVbo: Int = 0
    private var basePhotoTexLoc: Int = -1

    // Pre-allocated matrix scratch arrays for background worker thread
    private val viewProjMatrix = FloatArray(16)
    private val nodeMvp = FloatArray(16)
    private val clipVec = FloatArray(4)
    private val worldVec = FloatArray(4)

    var lastPostApplicationCount: Int = 0
        private set
    var cpuPostApplicationCount: Int = 0
        private set

    private val photoStageOrderScratch = ArrayList<String>(8)
    val lastPhotoStageOrder: List<String>
        get() = photoStageOrderScratch

    private val renderedNodeIdsScratch = ArrayList<String>(64)
    val lastRenderedNodeIds: List<String>
        get() = renderedNodeIdsScratch

    private val missingAssetNodeIdsScratch = ArrayList<String>(16)
    val lastMissingAssetNodeIds: List<String>
        get() = missingAssetNodeIdsScratch

    /**
     * Initializes an explicitly owned EGL14 context and Pbuffer surface on the current worker thread.
     * Supports optional `sharedContext` for GPU texture/buffer sharing with the preview context,
     * and falls back cleanly to an isolated owned EGLContext if sharing is unsupported by the driver.
     */
    @Synchronized
    fun initEglContext(
        width: Int,
        height: Int,
        sharedContext: EGLContext? = null
    ): Boolean {
        val clampedW = width.coerceIn(1, DEFAULT_MAX_OFFSCREEN_DIMENSION)
        val clampedH = height.coerceIn(1, DEFAULT_MAX_OFFSCREEN_DIMENSION)
        val wantShare = sharedContext != null && sharedContext != EGL14.EGL_NO_CONTEXT && sharedContext.nativeHandle != 0L

        if (isEglInitialized &&
            eglPbufferWidth == clampedW &&
            eglPbufferHeight == clampedH &&
            sharingRequested == wantShare
        ) {
            return makeCurrent()
        }

        releaseEglOnly()
        sharingRequested = wantShare
        sharedContextHandle = if (wantShare && sharedContext != null) sharedContext.nativeHandle else 0L
        isSharingActive = false
        fallbackToUnsharedContext = false

        return try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == null || display == EGL14.EGL_NO_DISPLAY) {
                isEglInitialized = false
                return false
            }

            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                isEglInitialized = false
                return false
            }

            val configAttribs24 = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 24,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            var foundConfig = EGL14.eglChooseConfig(display, configAttribs24, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            if (!foundConfig) {
                val configAttribs16 = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_NONE
                )
                foundConfig = EGL14.eglChooseConfig(display, configAttribs16, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
            }
            if (!foundConfig) {
                isEglInitialized = false
                return false
            }

            val chosenConfig = configs[0]!!
            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )

            var ctx: EGLContext? = null
            if (wantShare && sharedContext != null) {
                ctx = EGL14.eglCreateContext(display, chosenConfig, sharedContext, contextAttribs, 0)
                if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT && ctx.nativeHandle != 0L) {
                    isSharingActive = true
                } else {
                    fallbackToUnsharedContext = true
                    ctx = EGL14.eglCreateContext(display, chosenConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
                }
            } else {
                ctx = EGL14.eglCreateContext(display, chosenConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            }

            if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
                isEglInitialized = false
                return false
            }

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, clampedW,
                EGL14.EGL_HEIGHT, clampedH,
                EGL14.EGL_NONE
            )
            val surface = EGL14.eglCreatePbufferSurface(display, chosenConfig, pbufferAttribs, 0)
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroyContext(display, ctx)
                isEglInitialized = false
                return false
            }

            if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, ctx)
                isEglInitialized = false
                return false
            }

            eglDisplay = display
            eglConfig = chosenConfig
            eglContext = ctx
            eglSurface = surface
            eglPbufferWidth = clampedW
            eglPbufferHeight = clampedH
            isEglInitialized = true

            // Bind GlResourceOwner to this background photo worker thread and initialize RenderGraph
            renderGraph.resourceOwner.bindGlThread()
            renderGraph.init()
            renderGraph.resize(clampedW, clampedH)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "EGL offscreen initialization unavailable (${t.message}), will use documented CPU fallback")
            renderGraph.resourceOwner.bindGlThread()
            isEglInitialized = false
            false
        }
    }

    /**
     * Tests and reports EGL context sharing state for diagnostics and unit verification.
     */
    @Synchronized
    fun verifyContextSharing(
        sharedContext: EGLContext? = null,
        testWidth: Int = 64,
        testHeight: Int = 64
    ): SharingReport {
        renderGraph.resourceOwner.bindGlThread()
        initEglContext(testWidth, testHeight, sharedContext)
        return getSharingReport()
    }

    fun getSharingReport(): SharingReport {
        val ctx = eglContext
        val ownedHandle = try {
            if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) ctx.nativeHandle else 0L
        } catch (_: Throwable) {
            0L
        }
        return SharingReport(
            sharingRequested = sharingRequested,
            isSharingActive = isSharingActive,
            isEglInitialized = isEglInitialized,
            sharedContextHandle = sharedContextHandle,
            ownedContextHandle = ownedHandle,
            fallbackToUnsharedContext = fallbackToUnsharedContext
        )
    }

    private fun makeCurrent(): Boolean {
        val disp = eglDisplay ?: return false
        val surf = eglSurface ?: return false
        val ctx = eglContext ?: return false
        if (!isEglInitialized || disp == EGL14.EGL_NO_DISPLAY || surf == EGL14.EGL_NO_SURFACE || ctx == EGL14.EGL_NO_CONTEXT) {
            return false
        }
        return try {
            val ok = EGL14.eglMakeCurrent(disp, surf, surf, ctx)
            if (ok) {
                renderGraph.resourceOwner.bindGlThread()
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /** Category 10 W4 (P-W4.0): creates/updates the independent camera-source texture copy. */
    private fun ensureCameraSourceCopy(width: Int, height: Int, flippedBaseBmp: Bitmap) {
        try {
            if (cameraSourceTexId == 0) {
                val texs = IntArray(1)
                GLES30.glGenTextures(1, texs, 0)
                if (texs[0] == 0) return
                cameraSourceTexId = texs[0]
                renderGraph.resourceOwner.trackTexture(cameraSourceTexId)
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraSourceTexId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, flippedBaseBmp, 0)
        } catch (_: Throwable) {
            cameraSourceTexId = 0
        }
    }

    private fun ensureOffscreenFbo(width: Int, height: Int, requestedSamples: Int): Boolean {
        renderGraph.resourceOwner.bindGlThread()
        if (fboId != 0 && fboWidth == width && fboHeight == height) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                // R3.1: the resolve target is reusable; (re)build the MSAA draw target if needed.
                ensureStillMsaa(width, height, requestedSamples)
                return true
            }
        }

        releaseFbo()

        val singleSampleReady = try {
            val fbos = IntArray(1)
            val texs = IntArray(1)
            val rbos = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            GLES30.glGenRenderbuffers(1, rbos, 0)

            fboId = fbos[0]
            fboColorTexId = texs[0]
            fboDepthRboId = rbos[0]

            // On JVM Robolectric stubs, glGenFramebuffers returns 0
            if (fboId == 0 || fboColorTexId == 0 || fboDepthRboId == 0) {
                releaseFbo()
                return false
            }

            renderGraph.resourceOwner.trackFramebuffer(fboId)
            renderGraph.resourceOwner.trackTexture(fboColorTexId)
            renderGraph.resourceOwner.trackRenderbuffer(fboDepthRboId)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboColorTexId)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                fboColorTexId,
                0
            )

            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, fboDepthRboId)
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GlDepthFormat.INTERNAL_FORMAT, width, height)
            GLES30.glFramebufferRenderbuffer(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_RENDERBUFFER,
                fboDepthRboId
            )

            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                releaseFbo()
                return false
            }

            fboWidth = width
            fboHeight = height
            true
        } catch (_: Throwable) {
            releaseFbo()
            false
        }
        if (singleSampleReady) ensureStillMsaa(width, height, requestedSamples)
        return singleSampleReady
    }

    /**
     * R3.1: builds the multisample still-capture draw target. `fboId`/`fboColorTexId` stay the
     * single-sample resolve/readback target, mirroring the live R3 path. Returns false and disables
     * MSAA when the device/sample count cannot satisfy the request — the still then renders
     * single-sample instead of silently claiming AA.
     */
    private fun ensureStillMsaa(width: Int, height: Int, requestedSamples: Int): Boolean {
        if (requestedSamples < MsaaPolicy.MIN_SAMPLES) {
            releaseStillMsaa()
            lastStillMsaaApplied = false
            lastStillMsaaSamples = 1
            return false
        }
        val maxSamples = try {
            val out = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_SAMPLES, out, 0)
            out[0]
        } catch (_: Throwable) {
            0
        }
        val samples = effectiveStillSamples(requestedSamples, maxSamples)
        if (samples < MsaaPolicy.MIN_SAMPLES) {
            releaseStillMsaa()
            lastStillMsaaApplied = false
            lastStillMsaaSamples = 1
            return false
        }
        if (msaaFboId != 0 && msaaSamples == samples && msaaWidth == width && msaaHeight == height) {
            lastStillMsaaApplied = true
            lastStillMsaaSamples = samples
            return true
        }

        releaseStillMsaa()
        try {
            val fbos = IntArray(1)
            val rbos = IntArray(2)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenRenderbuffers(2, rbos, 0)
            msaaFboId = fbos[0]
            msaaColorRboId = rbos[0]
            msaaDepthRboId = rbos[1]
            if (msaaFboId == 0 || msaaColorRboId == 0) {
                releaseStillMsaa()
                lastStillMsaaApplied = false
                lastStillMsaaSamples = 1
                return false
            }
            renderGraph.resourceOwner.trackFramebuffer(msaaFboId)
            renderGraph.resourceOwner.trackRenderbuffer(msaaColorRboId)
            if (msaaDepthRboId != 0) renderGraph.resourceOwner.trackRenderbuffer(msaaDepthRboId)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, msaaFboId)
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, msaaColorRboId)
            GLES30.glRenderbufferStorageMultisample(
                GLES30.GL_RENDERBUFFER, samples, GLES30.GL_RGBA8, width, height
            )
            GLES30.glFramebufferRenderbuffer(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_RENDERBUFFER, msaaColorRboId
            )
            if (msaaDepthRboId != 0) {
                GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, msaaDepthRboId)
                GLES30.glRenderbufferStorageMultisample(
                    GLES30.GL_RENDERBUFFER, samples, GlDepthFormat.INTERNAL_FORMAT, width, height
                )
                GLES30.glFramebufferRenderbuffer(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                    GLES30.GL_RENDERBUFFER, msaaDepthRboId
                )
            }
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                releaseStillMsaa()
                lastStillMsaaApplied = false
                lastStillMsaaSamples = 1
                return false
            }
            msaaWidth = width
            msaaHeight = height
            msaaSamples = samples
            lastStillMsaaApplied = true
            lastStillMsaaSamples = samples
            return true
        } catch (_: Throwable) {
            releaseStillMsaa()
            lastStillMsaaApplied = false
            lastStillMsaaSamples = 1
            return false
        }
    }

    private fun releaseStillMsaa() {
        try {
            if (msaaFboId != 0) {
                renderGraph.resourceOwner.queueDeleteFramebuffer(msaaFboId)
                msaaFboId = 0
            }
            if (msaaColorRboId != 0) {
                renderGraph.resourceOwner.untrackRenderbuffer(msaaColorRboId)
                GLES30.glDeleteRenderbuffers(1, intArrayOf(msaaColorRboId), 0)
                msaaColorRboId = 0
            }
            if (msaaDepthRboId != 0) {
                renderGraph.resourceOwner.untrackRenderbuffer(msaaDepthRboId)
                GLES30.glDeleteRenderbuffers(1, intArrayOf(msaaDepthRboId), 0)
                msaaDepthRboId = 0
            }
        } catch (_: Throwable) {
            msaaFboId = 0
            msaaColorRboId = 0
            msaaDepthRboId = 0
        }
        msaaWidth = 0
        msaaHeight = 0
        msaaSamples = 1
    }

    private fun releaseFbo() {
        releaseStillMsaa()
        try {
            if (fboId != 0) {
                GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
                renderGraph.resourceOwner.untrackFramebuffer(fboId)
                fboId = 0
            }
            if (fboColorTexId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(fboColorTexId), 0)
                renderGraph.resourceOwner.untrackTexture(fboColorTexId)
                fboColorTexId = 0
            }
            if (fboDepthRboId != 0) {
                GLES30.glDeleteRenderbuffers(1, intArrayOf(fboDepthRboId), 0)
                renderGraph.resourceOwner.untrackRenderbuffer(fboDepthRboId)
                fboDepthRboId = 0
            }
            if (cameraSourceTexId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(cameraSourceTexId), 0)
                renderGraph.resourceOwner.untrackTexture(cameraSourceTexId)
                cameraSourceTexId = 0
            }
        } catch (_: Throwable) {
            fboId = 0
            fboColorTexId = 0
            fboDepthRboId = 0
            cameraSourceTexId = 0
        }
        fboWidth = 0
        fboHeight = 0
    }

    /**
     * R3.1: seeds the multisample target with the base photo. The bitmap is uploaded into
     * `fboColorTexId` (the resolve texture) first, then blitted with a fullscreen quad so the
     * multisample colour attachment receives the correct bottom-left orientation before effects.
     */
    private fun drawBasePhotoQuad(textureId: Int, width: Int, height: Int) {
        if (!ensureBasePhotoResources()) return
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        // The triangle strip's second triangle is clockwise; culling must be off for a full quad.
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDepthMask(false)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glUseProgram(basePhotoProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        if (basePhotoTexLoc >= 0) GLES30.glUniform1i(basePhotoTexLoc, 0)
        GLES30.glBindVertexArray(basePhotoVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glDepthMask(true)
    }

    private fun ensureBasePhotoResources(): Boolean {
        if (basePhotoProgram != 0 && basePhotoVao != 0) return true
        return try {
            val program = createOffscreenProgram(VS_BASE_PHOTO, FS_BASE_PHOTO)
            if (program == 0) return false
            val vaos = IntArray(1)
            val vbos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            GLES30.glGenBuffers(1, vbos, 0)
            if (vaos[0] == 0 || vbos[0] == 0) {
                GLES30.glDeleteProgram(program)
                return false
            }
            basePhotoProgram = program
            basePhotoVao = vaos[0]
            basePhotoVbo = vbos[0]
            renderGraph.resourceOwner.trackProgram(basePhotoProgram)
            renderGraph.resourceOwner.trackVao(basePhotoVao)
            renderGraph.resourceOwner.trackBuffer(basePhotoVbo)

            val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            val buffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(quad)
            buffer.position(0)
            GLES30.glBindVertexArray(basePhotoVao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, basePhotoVbo)
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER, quad.size * 4, buffer, GLES30.GL_STATIC_DRAW
            )
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            basePhotoTexLoc = GLES30.glGetUniformLocation(basePhotoProgram, "uTexture")
            true
        } catch (_: Throwable) {
            releaseBasePhotoResources()
            false
        }
    }

    private fun releaseBasePhotoResources() {
        if (basePhotoProgram != 0) {
            renderGraph.resourceOwner.queueDeleteProgram(basePhotoProgram)
            basePhotoProgram = 0
        }
        if (basePhotoVao != 0) {
            renderGraph.resourceOwner.queueDeleteVao(basePhotoVao)
            basePhotoVao = 0
        }
        if (basePhotoVbo != 0) {
            renderGraph.resourceOwner.queueDeleteBuffer(basePhotoVbo)
            basePhotoVbo = 0
        }
        basePhotoTexLoc = -1
    }

    private fun createOffscreenProgram(vsSource: String, fsSource: String): Int {
        val vs = compileOffscreenShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileOffscreenShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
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

    private fun compileOffscreenShader(type: Int, source: String): Int {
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

    /**
     * Renders the evaluated `CompiledEffect` onto a copy of `baseBitmap` using either the owned
     * EGL offscreen FBO pipeline or the documented CPU fallback when EGL/FBO hardware is unavailable
     * or `forceCpuFallback` is requested.
     */
    @Synchronized
    fun renderToPhoto(
        baseBitmap: Bitmap,
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        sharedContext: EGLContext? = null,
        forceCpuFallback: Boolean = false,
        tierMaxTexSize: Int = 1024,
        visualConfig: RuntimeVisualConfig? = null,
        /** Category 10 W1 (P-W1.2): additional shared-effect face instances (capped at 2 total). */
        additionalInstances: List<FaceRenderInstance> = emptyList()
    ): OffscreenRenderOutput {
        val width = baseBitmap.width.coerceAtLeast(1)
        val height = baseBitmap.height.coerceAtLeast(1)

        // Ensure thread ownership is bound to the current photo worker thread
        renderGraph.resourceOwner.bindGlThread()

        // Guard: only visible additional faces, capped to MAX_SUPPORTED_FACES - 1 (primary is slot 0).
        val visibleAdditional = additionalInstances
            .asSequence()
            .filter { it.faceState.isVisible && it.faceState.fadeWeight >= 0.001f }
            .take(MultiFaceSupport.MAX_SUPPORTED_FACES - 1)
            .toList()

        if (!forceCpuFallback) {
            val eglReady = initEglContext(width, height, sharedContext)
            val requestedSamples = resolveStillSamples(effect)
            if (eglReady && ensureOffscreenFbo(width, height, requestedSamples)) {
                val eglResult = renderViaEglOffscreen(
                    baseBitmap, effect, faceState, evaluator, width, height, tierMaxTexSize,
                    visualConfig, visibleAdditional
                )
                if (eglResult != null) {
                    return eglResult
                }
            }
        } else {
            // Even when forcing CPU fallback, record sharing state cleanly
            sharingRequested = sharedContext != null && sharedContext != EGL14.EGL_NO_CONTEXT
            sharedContextHandle = if (sharingRequested && sharedContext != null) sharedContext.nativeHandle else 0L
        }

        // Documented CPU fallback for sprite/faceMesh/model effects or headless/incompatible devices.
        // R3.1: the software rasterizer has no MSAA; report AA disabled instead of faking parity.
        lastStillMsaaApplied = false
        lastStillMsaaSamples = 1
        // R2: still capture is a Capture target, so display-only overlay nodes are excluded.
        return renderCpuFallback(
            baseBitmap, effect, faceState, evaluator, tierMaxTexSize, visualConfig,
            renderOverlayNodes = false,
            additionalInstances = visibleAdditional
        )
    }

    /**
     * R3.1: authored sample policy (`MsaaPolicy.resolveSamples`); XACA never demotes MSAA via tiers.
     */
    private fun resolveStillSamples(effect: CompiledEffect): Int {
        // Stills are single-frame: TAA history is not temporal, so the TAA->MSAA fallback applies.
        return MsaaPolicy.resolveSamples(effect, tierDisablesMsaa = false, taaActive = false)
    }

    private fun renderViaEglOffscreen(
        baseBitmap: Bitmap,
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        width: Int,
        height: Int,
        tierMaxTexSize: Int,
        visualConfig: RuntimeVisualConfig? = null,
        additionalInstances: List<FaceRenderInstance> = emptyList()
    ): OffscreenRenderOutput? {
        return try {
            photoStageOrderScratch.clear()
            renderedNodeIdsScratch.clear()
            missingAssetNodeIdsScratch.clear()
            lastPostApplicationCount = 0
            cpuPostApplicationCount = 0

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glViewport(0, 0, width, height)

            // 1. Draw the base photo into the FBO first (uploaded to fboColorTexId in GL bottom-left orientation)
            val flipMatrix = AndroidMatrix().apply {
                postScale(1f, -1f, width / 2f, height / 2f)
            }
            val flippedBaseBmp = Bitmap.createBitmap(baseBitmap, 0, 0, width, height, flipMatrix, false)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboColorTexId)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, flippedBaseBmp, 0)
            // Category 10 W4 (P-W4.0): independent camera-source copy for facial transfer, so the
            // transfer shader never samples the scene FBO attachment it renders into.
            ensureCameraSourceCopy(width, height, flippedBaseBmp)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            if (flippedBaseBmp !== baseBitmap && !flippedBaseBmp.isRecycled) {
                flippedBaseBmp.recycle()
            }
            // R3.1: only take the multisample path when the base-photo blit is available; otherwise
            // render single-sample rather than lose the camera background.
            val useMsaa = msaaFboId != 0 && ensureBasePhotoResources()
            if (!useMsaa) {
                lastStillMsaaApplied = false
                lastStillMsaaSamples = 1
            }
            if (useMsaa) {
                // Draw the base photo into the multisample target, then run effects there.
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, msaaFboId)
                GLES30.glViewport(0, 0, width, height)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glDepthMask(true)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
                drawBasePhotoQuad(fboColorTexId, width, height)
            } else {
                GLES30.glDepthMask(true)
                GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
            }
            photoStageOrderScratch.add("BASE_PHOTO_FBO")

            // 2. Render scene effects & GPU PostRenderer (once) directly inside the FBO over the base photo
            val photoTimeSec = effect.photoPolicy.timeSec ?: renderGraph.lastFrameContext.renderTimeSec
            val photoFrameCtx = com.example.engine.render.DeterministicFrameContext.forPhoto(
                packageId = effect.packageId,
                photoTimeSec = photoTimeSec,
                explicitSeed = effect.photoPolicy.seed
            )
            lastPhotoFrameContext = photoFrameCtx
            val captureLeaseFiles = ArrayList<File>().apply {
                addAll(renderGraph.modelFilesFor(effect))
                for (instance in additionalInstances) {
                    addAll(renderGraph.modelFilesFor(instance.effect))
                }
            }
            renderGraph.modelCache.setLease(this, captureLeaseFiles)
            try {
                renderGraph.restoreEffectResourcesOnGlThread(effect, tierMaxTexSize)
                for (instance in additionalInstances) {
                    renderGraph.restoreEffectResourcesOnGlThread(instance.effect, tierMaxTexSize)
                }
                renderGraph.render(
                    effect = effect,
                    faceState = faceState,
                    evaluator = evaluator,
                    viewportWidth = width,
                    viewportHeight = height,
                    frameContext = photoFrameCtx,
                    visualConfig = visualConfig,
                    additionalInstances = additionalInstances,
                    // R2: still capture uses Capture-target semantics; overlay is display-only.
                    renderOverlayNodes = false,
                    // R1.2: explicit scene resources for custom `$scene` reads.
                    sceneFboId = fboId,
                    sceneColorTexId = fboColorTexId,
                    // Category 10 W4 (P-W4.0): independent camera source (never the scene target).
                    cameraColorTextureId = cameraSourceTexId,
                    // R3.1: render into the multisample target and resolve into `fboId`.
                    sceneMsaaFboId = if (useMsaa) msaaFboId else 0,
                    sceneMsaaSamples = if (useMsaa) msaaSamples else 1,
                    // R5: stills are single-frame; no temporal history/jitter. MSAA is the fallback.
                    allowTemporalFrame = false
                )
                // Resolve even when tier policy skipped the post/overlay stages, then read `fboId`.
                renderGraph.resolveSceneMsaaIfNeeded()
                GLES30.glFinish()
            } finally {
                renderGraph.modelCache.releaseLease(this)
            }
            photoStageOrderScratch.add("EFFECTS")
            renderedNodeIdsScratch.addAll(renderGraph.lastRenderedNodeIds)
            if (renderGraph.lastRenderedPostCount > 0) {
                lastPostApplicationCount = 1
                photoStageOrderScratch.add("POST_ONCE")
            }
            if (renderGraph.lastPassOrder.contains(RenderGraph.RenderPass.CAPTURE_SCREEN_NODES)) {
                photoStageOrderScratch.add("CAPTURE_SCREEN_NODES")
            }

            // 3. Read back the resolved single-sample FBO (no CPU double application of PostRenderer!)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            val pixelBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
            pixelBuf.rewind()

            val rawFboBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            rawFboBmp.copyPixelsFromBuffer(pixelBuf)
            val overlayBytes = rawFboBmp.allocationByteCount.toLong()

            val outputBmp = Bitmap.createBitmap(rawFboBmp, 0, 0, width, height, flipMatrix, false)
            if (outputBmp !== rawFboBmp && !rawFboBmp.isRecycled) {
                rawFboBmp.recycle()
            }

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

            val visibleRenderNodes = countVisibleRenderNodes(effect, evaluator) +
                additionalInstances.sumOf { countVisibleRenderNodes(it.effect, it.evaluator) }
            OffscreenRenderOutput(
                bitmap = outputBmp,
                backendUsed = RenderBackend.EGL_OFFSCREEN,
                renderedNodeCount = visibleRenderNodes,
                sharingReport = getSharingReport(),
                allocatedOverlayBytes = overlayBytes,
                msaaSamples = if (useMsaa) msaaSamples else 1
            )
        } catch (t: Throwable) {
            Log.w(TAG, "EGL FBO render failed (${t.message}), switching to documented CPU fallback")
            null
        }
    }

    var lastPhotoFrameContext: com.example.engine.render.DeterministicFrameContext =
        com.example.engine.render.DeterministicFrameContext.DEFAULT
        private set

    /**
     * Documented CPU Fallback (README Section 16 point 4):
     * Renders the evaluated `CompiledEffect` onto `baseBitmap` using the exact same `SceneEvaluator`
     * world matrices, `FaceMeshRenderer` 3D vertices, and `FacePoseAdapter.createCameraProjection`
     * camera projection matrix as the live OpenGL ES 3.0 pipeline.
     *
     * Enforces the Chunk B0 pass order:
     * 1. Base photo (`BASE_PHOTO`)
     * 2. Camera-pixel passes (`CAMERA_PIXEL_PASSES`: `faceMesh`, `eyeColor`) — before 3D props
     * 3. Opaque 3D/2D nodes (`OPAQUE_NODES`)
     * 4. Alpha lenses / transparent 3D/2D nodes (`TRANSPARENT_NODES`)
     * 5. Post-processing nodes (`POST_ONCE`, applied exactly once)
     * 6. Screen-space overlay nodes (`OVERLAY_NODES`)
     */
    fun renderCpuFallback(
        baseBitmap: Bitmap,
        effect: CompiledEffect,
        faceState: FaceState,
        evaluator: SceneEvaluator,
        tierMaxTexSize: Int = 1024,
        visualConfig: RuntimeVisualConfig? = null,
        /**
         * R2: still capture passes false so display-only overlay nodes never reach the Capture
         * target. Direct/live scene composition keeps the default true.
         */
        renderOverlayNodes: Boolean = true,
        /** Category 10 W1 (P-W1.2): additional shared-effect face instances (capped at 2 total). */
        additionalInstances: List<FaceRenderInstance> = emptyList()
    ): OffscreenRenderOutput {
        val width = baseBitmap.width.coerceAtLeast(1)
        val height = baseBitmap.height.coerceAtLeast(1)
        val outputBmp = cloneBitmapWithPixels(baseBitmap)

        val photoTimeSec = effect.photoPolicy.timeSec ?: renderGraph.lastFrameContext.renderTimeSec
        lastPhotoFrameContext = com.example.engine.render.DeterministicFrameContext.forPhoto(
            packageId = effect.packageId,
            photoTimeSec = photoTimeSec,
            explicitSeed = effect.photoPolicy.seed
        )

        photoStageOrderScratch.clear()
        renderedNodeIdsScratch.clear()
        missingAssetNodeIdsScratch.clear()
        lastPostApplicationCount = 0
        cpuPostApplicationCount = 0
        photoStageOrderScratch.add("BASE_PHOTO")

        // CPU has no W4 transfer. Render the independent authored capture canvas, not a face quad.
        if (effect.nodes.any { it.captureScreenRect != null }) {
            val effectiveMaxTex = visualConfig?.textureMaxSize ?: tierMaxTexSize
            val canvas = Canvas(outputBmp)
            val mvp = FloatArray(16)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            var drawn = 0
            var bytes = 0L
            photoStageOrderScratch.add("TRANSPARENT_NODES")
            for (node in effect.nodes.sortedBy { it.renderOrder }) {
                val rect = node.captureScreenRect ?: continue
                if (!node.baseVisible) continue
                val mat = com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
                if (mat?.facialTransfer != null) continue // authored island is already in base artwork
                val asset = (node.spriteAssetId ?: mat?.mapAssetId)?.let { effect.assets[it] }
                if (asset == null) {
                    if (node.spriteAssetId != null || mat?.mapAssetId != null) {
                        missingAssetNodeIdsScratch.add(node.id)
                    }
                    continue
                }
                val bitmap = decodeSampledBitmap(asset.localPath, effectiveMaxTex)
                if (bitmap == null) {
                    missingAssetNodeIdsScratch.add(node.id)
                    continue
                }
                try {
                    rect.writeMvp(mvp, width, height)
                    val left = (mvp[12] - mvp[0] * 0.5f + 1f) * width * 0.5f
                    val top = (1f - mvp[13] - mvp[5] * 0.5f) * height * 0.5f
                    val right = left + mvp[0] * width * 0.5f
                    val bottom = top + mvp[5] * height * 0.5f
                    paint.alpha = (node.baseOpacity * (mat?.opacity ?: 1f) * 255f).toInt().coerceIn(0, 255)
                    canvas.drawBitmap(bitmap, null, android.graphics.RectF(left, top, right, bottom), paint)
                    bytes += bitmap.allocationByteCount.toLong()
                    drawn++
                    renderedNodeIdsScratch.add(node.id)
                } finally {
                    bitmap.recycle()
                }
            }
            return OffscreenRenderOutput(
                bitmap = outputBmp, backendUsed = RenderBackend.CPU_FALLBACK,
                renderedNodeCount = drawn, sharingReport = getSharingReport(),
                allocatedOverlayBytes = bytes, facialTransferUnavailable =
                    facesUseFacialTransfer(effect, additionalInstances)
            )
        }

        val visibleAdditional = additionalInstances
            .asSequence()
            .filter { it.faceState.isVisible && it.faceState.fadeWeight >= 0.001f }
            .take(MultiFaceSupport.MAX_SUPPORTED_FACES - 1)
            .toList()
        val primaryVisible = faceState.isVisible && faceState.fadeWeight >= 0.001f
        val faces = ArrayList<FaceRenderInstance>(1 + visibleAdditional.size)
        if (primaryVisible) faces.add(FaceRenderInstance(effect, faceState, evaluator))
        faces.addAll(visibleAdditional)
        val hasFaceIndependentContent = effect.effectiveHasFaceIndependentNodes()
        if (faces.isEmpty() && !hasFaceIndependentContent) {
            return OffscreenRenderOutput(
                bitmap = outputBmp,
                backendUsed = RenderBackend.CPU_FALLBACK,
                renderedNodeCount = 0,
                sharingReport = getSharingReport(),
                allocatedOverlayBytes = 0L,
                msaaSamples = 1,
                // P-W4.3: the no-visible-face path must still report transfer usage from any
                // instance (same rule as the main CPU-fallback return below), never just primary.
                facialTransferUnavailable = facesUseFacialTransfer(effect, additionalInstances)
            )
        }

        val canvas = Canvas(outputBmp)
        val aspect = width.toFloat() / height.toFloat().coerceAtLeast(1f)
        // All faces of one still share projection parameters; use the first visible face state,
        // or the primary face state for face-independent-only renders.
        val projectionState = faces.firstOrNull()?.faceState ?: faceState
        val fovYViewDeg = projectionState.projectionParams.visibleViewFovYDeg(aspect)
        FacePoseAdapter.createCameraProjection(
            fovYDeg = fovYViewDeg,
            aspectRatio = aspect,
            near = projectionState.projectionParams.near,
            far = projectionState.projectionParams.far,
            frontFacing = projectionState.isFrontCamera,
            out = viewProjMatrix
        )

        val effectiveConfig = visualConfig
            ?: RuntimeVisualConfig(planId = null, variantId = null, textureMaxSize = tierMaxTexSize)
        val maxTex = effectiveConfig.textureMaxSize

        photoStageOrderScratch.add("CAMERA_PIXEL_PASSES")
        photoStageOrderScratch.add("OPAQUE_NODES")
        photoStageOrderScratch.add("TRANSPARENT_NODES")

        var renderedNodes = 0
        var transientAllocatedBytes = 0L

        // Helper: render a single global screen-space node (CAPTURE PRE_POST / POST_POST or DISPLAY_ONLY)
        // once per frame via ScreenLayoutSolver + SpriteRenderer.applyScreenSpaceToBitmap.
        fun drawCpuScreenSpaceNode(nodeIdx: Int, screenComp: com.example.engine.scene.CompiledScreenComposition) {
            val node = effect.nodes[nodeIdx]
            val mat = com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
            val opacity = (node.baseOpacity * effect.propertySlots.opacity[nodeIdx] *
                effect.propertySlots.visible[nodeIdx] * (mat?.opacity ?: 1f)).coerceIn(0f, 1f)
            if (opacity <= 0.001f) return
            val assetId = node.spriteAssetId ?: mat?.mapAssetId
            val asset = assetId?.let { effect.assets[it] }
            if (asset == null) {
                if (assetId != null) missingAssetNodeIdsScratch.add(node.id)
                return
            }
            val bmp = decodeSampledBitmap(asset.localPath, maxTex)
            if (bmp == null) {
                missingAssetNodeIdsScratch.add(node.id)
                return
            }
            try {
                transientAllocatedBytes += bmp.allocationByteCount.toLong()
                val dynFrame = effect.propertySlots.getDynamicParam(
                    "pass:${node.id}.frameIndex",
                    effect.propertySlots.getDynamicParam("sprite:${node.id}.frameIndex", Float.NaN)
                )
                val explicitFrameIndex = if (dynFrame.isFinite() && dynFrame >= 0f) {
                    kotlin.math.round(dynFrame).toInt()
                } else {
                    node.spriteFrameIndex
                }
                val posBase = nodeIdx * 3
                val extraTx = if (posBase + 1 < effect.propertySlots.position.size) effect.propertySlots.position[posBase] else 0f
                val extraTy = if (posBase + 1 < effect.propertySlots.position.size) effect.propertySlots.position[posBase + 1] else 0f
                val extraSx = if (posBase + 1 < effect.propertySlots.scale.size) effect.propertySlots.scale[posBase] else 1f
                val extraSy = if (posBase + 1 < effect.propertySlots.scale.size) effect.propertySlots.scale[posBase + 1] else 1f
                val instanceCount = node.particleCount.coerceIn(1, 32)
                val particleState = FloatArray(5)
                for (pIdx in 0 until instanceCount) {
                    com.example.engine.render.SpriteRenderer.evaluateParticleInstance(
                        node = node,
                        particleIndex = pIdx,
                        renderTimeSec = lastPhotoFrameContext.renderTimeSec,
                        outState5 = particleState
                    )
                    val instOpacity = (opacity * particleState[3]).coerceIn(0f, 1f)
                    if (instOpacity <= 1e-4f) continue
                    com.example.engine.render.SpriteRenderer.applyScreenSpaceToBitmap(
                        targetBitmap = outputBmp,
                        sourceBitmap = bmp,
                        composition = screenComp,
                        opacity = instOpacity,
                        blendMode = mat?.blend ?: "alpha",
                        isFrontCamera = projectionState.isFrontCamera,
                        intrinsicAssetWidth = asset.width.takeIf { it > 0 } ?: bmp.width,
                        intrinsicAssetHeight = asset.height.takeIf { it > 0 } ?: bmp.height,
                        rows = node.spriteRows,
                        cols = node.spriteCols,
                        fps = node.spriteFps,
                        loop = node.spriteLoop,
                        renderTimeSec = lastPhotoFrameContext.renderTimeSec,
                        frameCount = node.spriteFrameCount,
                        explicitFrameIndex = explicitFrameIndex,
                        startFrame = node.spriteStartFrame + particleState[4].toInt(),
                        colorTint = mat?.color,
                        offsetNormX = extraTx + particleState[0],
                        offsetNormY = extraTy + particleState[1],
                        scaleFactorX = extraSx * particleState[2],
                        scaleFactorY = extraSy * particleState[2]
                    )
                }
                renderedNodeIdsScratch.add(node.id)
                renderedNodes++
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }

        // Partition global screen-space nodes once per frame (never per face).
        val prePostCaptureScreenNodes = ArrayList<Pair<Int, com.example.engine.scene.CompiledScreenComposition>>()
        val postPostCaptureScreenNodes = ArrayList<Pair<Int, com.example.engine.scene.CompiledScreenComposition>>()
        val displayOnlyScreenSprites = ArrayList<Pair<Int, com.example.engine.scene.CompiledScreenComposition>>()
        for (i in effect.nodes.indices) {
            val node = effect.nodes[i]
            if (i >= evaluator.isNodeVisible.size || !evaluator.isNodeVisible[i]) continue
            if (!node.baseVisible) continue
            val sc = node.effectiveScreenComposition(effect.materials) ?: continue
            if (faces.isEmpty() && !effect.isNodeFaceIndependent(i)) continue
            when {
                sc.target == com.example.engine.scene.ScreenCompositionTarget.CAPTURE &&
                    sc.stage == com.example.engine.scene.ScreenCompositionStage.PRE_POST ->
                    prePostCaptureScreenNodes.add(i to sc)
                sc.target == com.example.engine.scene.ScreenCompositionTarget.CAPTURE &&
                    sc.stage == com.example.engine.scene.ScreenCompositionStage.POST_POST ->
                    postPostCaptureScreenNodes.add(i to sc)
                sc.target == com.example.engine.scene.ScreenCompositionTarget.DISPLAY_ONLY && node.type != "overlay" ->
                    displayOnlyScreenSprites.add(i to sc)
            }
        }
        prePostCaptureScreenNodes.sortBy { effect.nodes[it.first].renderOrder }
        postPostCaptureScreenNodes.sortBy { effect.nodes[it.first].renderOrder }
        displayOnlyScreenSprites.sortBy { effect.nodes[it.first].renderOrder }

        // Stage-major, face-minor order matching RenderGraph:
        // camera-pixel (all faces) -> opaque (all faces) -> transparent (all faces) -> pre-post screen once -> post once -> post-post screen once.
        val cameraPixelNodes = ArrayList<CpuFaceNode>()
        val opaqueNodes = ArrayList<CpuFaceNode>()
        val transparentNodes = ArrayList<CpuFaceNode>()
        for ((faceOrder, face) in faces.withIndex()) {
            val nodes = face.effect.nodes
            for (i in nodes.indices) {
                val node = nodes[i]
                if (!face.evaluator.isNodeVisible[i]) continue
                if (!node.baseVisible) continue
                // Global screen-space nodes render once per frame, never per face.
                if (node.effectiveScreenComposition(face.effect.materials) != null) continue
                when (node.type) {
                    "occluder", "post", "group", "overlay" -> Unit
                    "faceMesh", "eyeColor", "recolor" ->
                        cameraPixelNodes.add(CpuFaceNode(face, i, faceOrder))
                    else -> {
                        val mat = com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, face.effect.materials)
                        if (mat?.blend == "opaque") {
                            opaqueNodes.add(CpuFaceNode(face, i, faceOrder))
                        } else {
                            transparentNodes.add(CpuFaceNode(face, i, faceOrder))
                        }
                    }
                }
            }
        }
        // Per-face stable ordering within each stage.
        cameraPixelNodes.sortWith(compareBy<CpuFaceNode> { it.faceOrder }.thenBy { it.face.effect.nodes[it.nodeIdx].renderOrder })
        opaqueNodes.sortWith(compareBy<CpuFaceNode> { it.faceOrder }.thenBy { it.face.effect.nodes[it.nodeIdx].renderOrder })
        transparentNodes.sortWith { a, b ->
            val faceCmp = a.faceOrder.compareTo(b.faceOrder)
            if (faceCmp != 0) {
                faceCmp
            } else {
                val nodesA = a.face.effect.nodes
                val nodesB = b.face.effect.nodes
                val orderCmp = nodesA[a.nodeIdx].renderOrder.compareTo(nodesB[b.nodeIdx].renderOrder)
                if (orderCmp != 0) {
                    orderCmp
                } else {
                    val zA = a.face.evaluator.worldMatrices[a.nodeIdx * 16 + 14]
                    val zB = b.face.evaluator.worldMatrices[b.nodeIdx * 16 + 14]
                    zA.compareTo(zB)
                }
            }
        }

        fun drawNode(entry: CpuFaceNode) {
            val face = entry.face
            val faceEffect = face.effect
            val faceStateForDraw = face.faceState
            val faceEvaluator = face.evaluator
            val nodes = faceEffect.nodes
            val nodeIdx = entry.nodeIdx
            val node = nodes[nodeIdx]
            val opacity = (faceEffect.propertySlots.opacity[nodeIdx] * faceEffect.propertySlots.visible[nodeIdx]).coerceIn(0f, 1f)
            if (opacity <= 0.001f) return

            val mat = com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, faceEffect.materials)
            val worldOffset = nodeIdx * 16
            Matrix.multiplyMM(nodeMvp, 0, viewProjMatrix, 0, faceEvaluator.worldMatrices, worldOffset)

            when (node.type) {
                "sprite" -> {
                    val bytes = drawCpuSpriteNode(
                        outputBmp = outputBmp,
                        canvas = canvas,
                        node = node,
                        effect = faceEffect,
                        evaluator = faceEvaluator,
                        worldOffset = worldOffset,
                        opacity = opacity,
                        mat = mat,
                        width = width,
                        height = height,
                        isFrontCamera = faceStateForDraw.isFrontCamera,
                        maxTexSize = maxTex
                    )
                    if (bytes >= 0L) {
                        renderedNodes++
                        transientAllocatedBytes += bytes
                        renderedNodeIdsScratch.add(node.id)
                    }
                }
                "faceMesh" -> {
                    val bytes = drawCpuFaceMeshNode(
                        outputBmp = outputBmp,
                        canvas = canvas,
                        node = node,
                        effect = faceEffect,
                        faceState = faceStateForDraw,
                        opacity = opacity,
                        mat = mat,
                        width = width,
                        height = height,
                        aspect = aspect,
                        maxTexSize = maxTex
                    )
                    if (bytes >= 0L) {
                        renderedNodes++
                        transientAllocatedBytes += bytes
                        renderedNodeIdsScratch.add(node.id)
                    }
                }
                "eyeColor", "recolor" -> {
                    val modified = renderGraph.recolor.applyNodeToBitmap(
                        bitmap = outputBmp,
                        node = node,
                        effect = faceEffect,
                        faceState = faceStateForDraw,
                        opacity = opacity
                    )
                    if (modified > 0) {
                        renderedNodes++
                        renderedNodeIdsScratch.add(node.id)
                    }
                }
                "model" -> {
                    val bytes = drawCpuModelNode(
                        outputBmp = outputBmp,
                        canvas = canvas,
                        node = node,
                        effect = faceEffect,
                        evaluator = faceEvaluator,
                        worldOffset = worldOffset,
                        opacity = opacity,
                        mat = mat,
                        width = width,
                        height = height,
                        isFrontCamera = faceStateForDraw.isFrontCamera,
                        maxTexSize = maxTex
                    )
                    if (bytes >= 0L) {
                        renderedNodes++
                        transientAllocatedBytes += bytes
                        renderedNodeIdsScratch.add(node.id)
                    }
                }
            }
        }

        // Stage 1: camera-pixel passes for every visible face, primary first.
        for (entry in cameraPixelNodes) drawNode(entry)

        // Stage 2: opaque 3D/2D nodes for every visible face, primary first.
        for (entry in opaqueNodes) drawNode(entry)

        // Stage 3: transparent nodes for every visible face, primary first.
        for (entry in transparentNodes) drawNode(entry)

        // Stage 3a: PRE_POST capture screen-space sprites once per frame (before post-processing).
        for ((idx, sc) in prePostCaptureScreenNodes) {
            drawCpuScreenSpaceNode(idx, sc)
        }

        // Stage 3b: standalone custom recolor passes, per face in order.
        for (face in faces) {
            val faceEffect = face.effect
            val faceStateForDraw = face.faceState
            if (!faceEffect.passGraph.isCustomManifestGraph ||
                !faceStateForDraw.isVisible || faceStateForDraw.fadeWeight < 0.001f
            ) continue
            val passGraph = faceEffect.passGraph
            val nodes = faceEffect.nodes
            for ((pIdx, passNode) in passGraph.passes.withIndex()) {
                if (!passGraph.isPassEnabled(passNode)) continue
                val isStandaloneRecolor = (passNode.templateId == "recolor@1" ||
                    passNode.templateId == "pass.recolor@1" ||
                    passNode.templateId == "pixel.recolor@1" ||
                    passNode.templateId == "eyeColor@1") &&
                    nodes.none { it.id == passNode.id }
                if (!isStandaloneRecolor) continue
                val resolvedParams = passGraph.resolvePassParams(passNode, faceEffect.propertySlots, effectiveConfig)
                val maskRefId = passNode.parsedReads.firstOrNull {
                    it.kind == com.example.engine.render.RenderTargetRef.TargetKind.MASK
                }?.identifier ?: "iris"
                val cleanMaskId = maskRefId.removePrefix("\$mask:").trim().lowercase().replace('-', '_')
                val synthNode = com.example.engine.scene.CompiledNode(
                    index = nodes.size + pIdx,
                    id = passNode.id,
                    parentIndex = -1,
                    tags = emptyList(),
                    type = "recolor",
                    anchor = null,
                    basePosition = floatArrayOf(0f, 0f, 0f),
                    baseRotation = floatArrayOf(0f, 0f, 0f, 1f),
                    baseScale = floatArrayOf(1f, 1f, 1f),
                    rotationFollow = "none",
                    materialId = null,
                    baseVisible = true,
                    baseOpacity = 1f,
                    renderOrder = pIdx,
                    faceMeshRegion = "\$mask:$cleanMaskId",
                    postEffect = "recolor@1",
                    postParams = resolvedParams
                )
                val modified = renderGraph.recolor.applyNodeToBitmap(
                    bitmap = outputBmp,
                    node = synthNode,
                    effect = faceEffect,
                    faceState = faceStateForDraw,
                    opacity = 1.0f
                )
                if (modified > 0) {
                    renderedNodes++
                    renderedNodeIdsScratch.add(passNode.id)
                }
            }
        }

        // Execute PostRenderer on the composed scene EXACTLY ONCE, with the primary face state
        // (matches live: landmark-driven post follows the first visible face).
        val appliedPostCount = renderGraph.post.applyPostNodesToBitmap(
            composedBitmap = outputBmp,
            effect = effect,
            isNodeVisible = evaluator.isNodeVisible,
            faceState = faceState,
            regionMaskPass = renderGraph.regionMask,
            frameContext = lastPhotoFrameContext,
            visualConfig = effectiveConfig
        )
        if (appliedPostCount > 0) {
            lastPostApplicationCount = 1
            cpuPostApplicationCount = 1
            photoStageOrderScratch.add("POST_ONCE")
            for (i in effect.nodes.indices) {
                if (effect.nodes[i].type == "post" && evaluator.isNodeVisible[i] &&
                    effect.nodes[i].baseVisible
                ) {
                    renderedNodeIdsScratch.add(effect.nodes[i].id)
                }
            }
        }
        renderedNodes += appliedPostCount

        // Stage 7b: POST_POST capture-integrated screen-space sprites once per frame (strictly
        // after POST_ONCE and before OVERLAY_NODES; always included in Capture output).
        if (postPostCaptureScreenNodes.isNotEmpty()) {
            photoStageOrderScratch.add("CAPTURE_SCREEN_NODES")
            for ((idx, sc) in postPostCaptureScreenNodes) {
                drawCpuScreenSpaceNode(idx, sc)
            }
        }

        if (renderOverlayNodes) {
            photoStageOrderScratch.add("OVERLAY_NODES")
            for ((idx, sc) in displayOnlyScreenSprites) {
                drawCpuScreenSpaceNode(idx, sc)
            }
            val overlayList = ArrayList<Int>()
            for (i in effect.nodes.indices) {
                val node = effect.nodes[i]
                if (!evaluator.isNodeVisible[i]) continue
                if (!node.baseVisible) continue
                if (node.type == "overlay") overlayList.add(i)
            }
            overlayList.sortBy { effect.nodes[it].renderOrder }
            for (nodeIdx in overlayList) {
                val node = effect.nodes[nodeIdx]
                val mat = node.materialId?.let { effect.materials[it] }
                    ?: node.tags.firstNotNullOfOrNull { effect.materials[it] }
                val opacity = (effect.propertySlots.opacity[nodeIdx] * effect.propertySlots.visible[nodeIdx] * (mat?.opacity ?: 1f)).coerceIn(0f, 1f)
                if (opacity <= 0.001f) continue
                val dynFrame = effect.propertySlots.getDynamicParam(
                    "pass:${node.id}.frameIndex",
                    effect.propertySlots.getDynamicParam("sprite:${node.id}.frameIndex", Float.NaN)
                )
                val explicitFrameIndex = if (dynFrame.isFinite() && dynFrame >= 0f) {
                    kotlin.math.round(dynFrame).toInt()
                } else {
                    node.spriteFrameIndex
                }
                val assetId = node.spriteAssetId ?: mat?.mapAssetId
                val asset = assetId?.let { effect.assets[it] }
                if (asset != null) {
                    val bmpFile = File(asset.localPath)
                    if (bmpFile.exists()) {
                        val overlayBmp = BitmapFactory.decodeFile(bmpFile.absolutePath)
                        if (overlayBmp != null) {
                            transientAllocatedBytes += overlayBmp.allocationByteCount.toLong()
                            val instanceCount = node.particleCount.coerceIn(1, 32)
                            val overlayParticleState = FloatArray(5)
                            for (pIdx in 0 until instanceCount) {
                                com.example.engine.render.SpriteRenderer.evaluateParticleInstance(
                                    node = node,
                                    particleIndex = pIdx,
                                    renderTimeSec = lastPhotoFrameContext.renderTimeSec,
                                    outState5 = overlayParticleState
                                )
                                val pDx = overlayParticleState[0]
                                val pDy = overlayParticleState[1]
                                val pScale = overlayParticleState[2]
                                val pTwinkle = overlayParticleState[3]
                                val pFrameOffset = overlayParticleState[4].toInt()
                                val instOpacity = (opacity * pTwinkle).coerceIn(0f, 1f)
                                if (instOpacity <= 1e-4f) continue
                                com.example.engine.render.SpriteRenderer.applyOverlayToBitmap(
                                    targetBitmap = outputBmp,
                                    overlayBitmap = overlayBmp,
                                    fit = node.overlayFit,
                                    safeArea = node.overlaySafeArea,
                                    opacity = instOpacity,
                                    blendMode = mat?.blend ?: "alpha",
                                    isFrontCamera = faceState.isFrontCamera,
                                    rows = node.spriteRows,
                                    cols = node.spriteCols,
                                    fps = node.spriteFps,
                                    loop = node.spriteLoop,
                                    renderTimeSec = lastPhotoFrameContext.renderTimeSec,
                                    frameCount = node.spriteFrameCount,
                                    explicitFrameIndex = explicitFrameIndex,
                                    startFrame = node.spriteStartFrame + pFrameOffset,
                                    colorTint = mat?.color,
                                    offsetNormX = pDx,
                                    offsetNormY = pDy,
                                    scaleFactor = pScale
                                )
                            }
                            overlayBmp.recycle()
                        }
                    }
                }
                renderedNodeIdsScratch.add(node.id)
                renderedNodes++
            }
        }

        return OffscreenRenderOutput(
            bitmap = outputBmp,
            backendUsed = RenderBackend.CPU_FALLBACK,
            renderedNodeCount = renderedNodes,
            sharingReport = getSharingReport(),
            allocatedOverlayBytes = transientAllocatedBytes,
            // R3.1: the CPU rasterizer has no MSAA; never report fake parity.
            msaaSamples = 1,
            // Category 10 W4 (P-W4.0/P-W4.3): CPU fallback has no camera sampling / landmark UV
            // mapping; facial transfer is GL/EGL-only and the authored texture is rendered instead.
            facialTransferUnavailable = facesUseFacialTransfer(effect, visibleAdditional)
        )
    }

    /**
     * Category 10 W4 (P-W4.3): true when the primary effect or any additional face's effect
     * declares a facial-transfer material. Additional instances are checked by effect runtime, so
     * a face can never silently report transfer parity the CPU fallback did not apply.
     */
    private fun facesUseFacialTransfer(
        primaryEffect: CompiledEffect,
        additional: List<FaceRenderInstance>
    ): Boolean {
        if (primaryEffect.materials.values.any { it.facialTransfer != null }) return true
        return additional.any { instance ->
            instance.effect.materials.values.any { it.facialTransfer != null }
        }
    }

    /** One node belonging to one face instance, with the face's order in the render list. */
    private data class CpuFaceNode(
        val face: FaceRenderInstance,
        val nodeIdx: Int,
        val faceOrder: Int = 0
    )

    private fun drawCpuSpriteNode(
        outputBmp: Bitmap,
        canvas: Canvas,
        node: CompiledNode,
        effect: CompiledEffect,
        evaluator: SceneEvaluator,
        worldOffset: Int,
        opacity: Float,
        mat: CompiledMaterial?,
        width: Int,
        height: Int,
        isFrontCamera: Boolean,
        maxTexSize: Int
    ): Long {
        // Project the four quad edges through the node MVP. SceneEvaluator folds the pivot offset
        // into the local translation, so the projected local origin is the *quad centre*, not the
        // anchor; deriving the rect from the projected edges keeps the drawn rect aligned with the
        // GL quad for every pivot and is symmetric under perspective/rotation. With the default
        // centre pivot these reduce to the old centre = origin, halfW = |right - origin| values.
        val pivotScreen = projectLocalPointToScreen(nodeMvp, 0f, 0f, 0f, width, height) ?: return -1L
        val leftEdge = projectLocalPointToScreen(nodeMvp, -0.5f, 0f, 0f, width, height) ?: pivotScreen
        val rightEdge = projectLocalPointToScreen(nodeMvp, 0.5f, 0f, 0f, width, height) ?: pivotScreen
        val topEdge = projectLocalPointToScreen(nodeMvp, 0f, 0.5f, 0f, width, height) ?: pivotScreen
        val bottomEdge = projectLocalPointToScreen(nodeMvp, 0f, -0.5f, 0f, width, height) ?: pivotScreen

        val centerScreenX = (leftEdge[0] + rightEdge[0]) * 0.5f
        val centerScreenY = (topEdge[1] + bottomEdge[1]) * 0.5f
        val halfW = max(12f, hypot(rightEdge[0] - leftEdge[0], rightEdge[1] - leftEdge[1]) * 0.5f)
        val halfH = max(12f, hypot(topEdge[0] - bottomEdge[0], topEdge[1] - bottomEdge[1]) * 0.5f)

        val m00 = evaluator.worldMatrices[worldOffset + 0]
        val m01 = evaluator.worldMatrices[worldOffset + 1]
        val worldRollDeg = Math.toDegrees(atan2(m01.toDouble(), m00.toDouble())).toFloat()
        val screenRollDeg = if (isFrontCamera) worldRollDeg else -worldRollDeg

        val baseAlphaFloat = (opacity * (mat?.opacity ?: 1f)).coerceIn(0f, 1f)
        val hasExplicitColor = mat != null
        val tint = mat?.color ?: floatArrayOf(1f, 1f, 1f)
        val tintR = (tint.getOrElse(0) { 1f }.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val tintG = (tint.getOrElse(1) { 1f }.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val tintB = (tint.getOrElse(2) { 1f }.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val blendMode = mat?.blend ?: "alpha"

        val declaredAssetId = node.spriteAssetId ?: mat?.mapAssetId
        val asset = declaredAssetId?.let { effect.assets[it] }
        val spriteBmp = asset?.let { decodeSampledBitmap(it.localPath, maxTexSize) }
        if (declaredAssetId != null && spriteBmp == null) {
            missingAssetNodeIdsScratch.add(node.id)
            if (effect.visualContract != null) {
                return -1L
            }
        }
        val allocated = spriteBmp?.allocationByteCount?.toLong() ?: 0L

        val renderTimeSec = lastPhotoFrameContext.renderTimeSec
        val dynFrame = effect.propertySlots.getDynamicParam(
            "pass:${node.id}.frameIndex",
            effect.propertySlots.getDynamicParam("sprite:${node.id}.frameIndex", Float.NaN)
        )
        val explicitFrameIndex = if (dynFrame.isFinite() && dynFrame >= 0f) {
            kotlin.math.round(dynFrame).toInt()
        } else {
            node.spriteFrameIndex
        }

        val instanceCount = node.particleCount.coerceIn(1, 32)
        val pState = FloatArray(5)
        val uvRect = FloatArray(4)
        val uvWindow = FloatArray(4)
        // Phase 1 layout uses the intrinsic asset dimensions (same source as SceneEvaluator) so the
        // CPU and GL paths resolve identical fit/cover/tile geometry. Flip is applied at draw time
        // (canvas mirror / mirrored sampling) so the UV window stays positive for srcRect math.
        val spriteLayout = com.example.engine.render.SpriteRenderer.computeSpriteLayout(
            stretchMode = node.spriteStretch,
            boxWidthFW = node.spriteWidthFW,
            boxHeightFW = node.spriteHeightFW,
            texWidth = asset?.width?.takeIf { it > 0 } ?: (spriteBmp?.width ?: 0),
            texHeight = asset?.height?.takeIf { it > 0 } ?: (spriteBmp?.height ?: 0),
            flipH = false,
            flipV = false
        )
        val tileMode = node.spriteStretch.trim()
            .equals(com.example.engine.scene.CompiledNode.STRETCH_TILE, ignoreCase = true)
        val forceRasterBlend = blendMode.equals("overlay", ignoreCase = true) ||
            blendMode.equals("softlight", ignoreCase = true)

        for (pIdx in 0 until instanceCount) {
            com.example.engine.render.SpriteRenderer.evaluateParticleInstance(node, pIdx, renderTimeSec, pState)
            val pDx = pState[0]
            val pDy = pState[1]
            val pScale = pState[2]
            val pTwinkle = pState[3]
            val pFrameOffset = pState[4].toInt()
            val effectiveAlpha = (baseAlphaFloat * pTwinkle * 255f).roundToInt().coerceIn(0, 255)
            if (effectiveAlpha <= 1) continue

            com.example.engine.render.SpriteRenderer.computeFlipbookUvRect(
                rows = node.spriteRows,
                cols = node.spriteCols,
                fps = node.spriteFps,
                loop = node.spriteLoop,
                renderTimeSec = renderTimeSec,
                outRect4 = uvRect,
                frameCount = node.spriteFrameCount,
                explicitFrameIndex = explicitFrameIndex,
                startFrame = node.spriteStartFrame + pFrameOffset,
                texWidth = spriteBmp?.width ?: 0,
                texHeight = spriteBmp?.height ?: 0
            )
            com.example.engine.render.SpriteRenderer.composeSpriteUvWindow(uvRect, spriteLayout, uvWindow)
            // A single tile wider than the box is centre-cropped by the GL UV window; only repeat
            // when the window really spans more than one tile. Flip negates the scale, so compare
            // magnitudes.
            val tileRepeat = tileMode && abs(uvWindow[2]) > 1.0001f

            val instCx = centerScreenX + pDx * halfW * 2f
            val instCy = centerScreenY - pDy * halfH * 2f
            val instHalfW = (halfW * pScale).coerceAtLeast(4f)
            val instHalfH = (halfH * pScale).coerceAtLeast(4f)
            val dstRect = RectF(
                instCx - instHalfW,
                instCy - instHalfH,
                instCx + instHalfW,
                instCy + instHalfH
            )

            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = effectiveAlpha
                if (tintR < 250 || tintG < 250 || tintB < 250) {
                    colorFilter = PorterDuffColorFilter(Color.rgb(tintR, tintG, tintB), PorterDuff.Mode.MULTIPLY)
                }
                when (blendMode.lowercase()) {
                    "additive", "add" -> xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
                    "screen" -> xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    "multiply" -> xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                }
            }

            val probeX = instCx.roundToInt().coerceIn(0, width - 1)
            val probeY = instCy.roundToInt().coerceIn(0, height - 1)
            val beforePixel = outputBmp.getPixel(probeX, probeY)

            val srcRect = if (spriteBmp != null && spriteBmp.width > 0 && spriteBmp.height > 0) {
                val u0 = uvWindow[0]
                val v0 = uvWindow[1]
                val u1 = u0 + uvWindow[2]
                val v1 = v0 + uvWindow[3]
                val sLeft = (minOf(u0, u1) * spriteBmp.width).roundToInt().coerceIn(0, spriteBmp.width - 1)
                val sTop = (minOf(v0, v1) * spriteBmp.height).roundToInt().coerceIn(0, spriteBmp.height - 1)
                val sRight = (maxOf(u0, u1) * spriteBmp.width).roundToInt().coerceIn(sLeft + 1, spriteBmp.width)
                val sBottom = (maxOf(v0, v1) * spriteBmp.height).roundToInt().coerceIn(sTop + 1, spriteBmp.height)
                Rect(sLeft, sTop, sRight, sBottom)
            } else {
                null
            }

            canvas.save()
            if (abs(screenRollDeg) > 0.05f && screenRollDeg.isFinite()) {
                canvas.rotate(screenRollDeg, instCx, instCy)
            }
            // BUG-06: the 3D projection mirrors the front camera once, which in the GL path also
            // mirrors the quad's texture content. The CPU raster path must apply the same single
            // horizontal content mirror (XOR with the node's explicit flipH), otherwise a still
            // photo's front-camera sprite artwork is not WYSIWYG with preview.
            val effectiveFlipH = node.spriteFlipH != isFrontCamera
            if (effectiveFlipH || node.spriteFlipV) {
                // Mirror the drawn sprite about its centre (equivalent to the GL UV flip).
                canvas.scale(
                    if (effectiveFlipH) -1f else 1f,
                    if (node.spriteFlipV) -1f else 1f,
                    instCx,
                    instCy
                )
            }
            if (!forceRasterBlend) {
                if (spriteBmp != null) {
                    if (tileRepeat) {
                        // One tile tall, repeated horizontally at the texture's aspect.
                        val shader = BitmapShader(spriteBmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                        val tileHeightPx = (dstRect.bottom - dstRect.top).coerceAtLeast(1f)
                        val k = tileHeightPx / spriteBmp.height.toFloat()
                        shader.setLocalMatrix(AndroidMatrix().apply { setScale(k, k) })
                        paint.shader = shader
                        canvas.drawRect(dstRect, paint)
                    } else {
                        canvas.drawBitmap(spriteBmp, srcRect, dstRect, paint)
                    }
                } else {
                    paint.style = Paint.Style.FILL
                    val fillR = if (!hasExplicitColor && tintR == 255) 245 else tintR
                    val fillG = if (!hasExplicitColor && tintG == 255) 205 else tintG
                    val fillB = if (!hasExplicitColor && tintB == 255) 65 else tintB
                    paint.color = Color.argb(effectiveAlpha, fillR, fillG, fillB)
                    canvas.drawOval(dstRect, paint)
                }
            }
            canvas.restore()

            // Overlay/SoftLight are composited by the exact-equation rasterizer (matching the GL
            // approximation) rather than Canvas PorterDuff, so both backends agree. Also used when
            // the Canvas is a headless no-op stub.
            val canvasWrote = outputBmp.getPixel(probeX, probeY) != beforePixel
            if ((forceRasterBlend || !canvasWrote) && effectiveAlpha > 4) {
                val fallbackColor = Color.argb(
                    effectiveAlpha,
                    if (!hasExplicitColor && tintR == 255 && tintG == 255 && tintB == 255) 245 else tintR,
                    if (!hasExplicitColor && tintR == 255 && tintG == 255 && tintB == 255) 205 else tintG,
                    if (!hasExplicitColor && tintR == 255 && tintG == 255 && tintB == 255) 65 else tintB
                )
                rasterizeRectIntoBitmap(
                    target = outputBmp,
                    rect = dstRect,
                    spriteBmp = spriteBmp,
                    fallbackColor = fallbackColor,
                    effectiveAlpha = effectiveAlpha,
                    uvRect4 = uvWindow,
                    tintR = tintR,
                    tintG = tintG,
                    tintB = tintB,
                    blendMode = blendMode,
                    flipH = effectiveFlipH,
                    flipV = node.spriteFlipV,
                    tileMode = tileRepeat
                )
            }
        }

        spriteBmp?.recycle()
        return allocated
    }

    private fun drawCpuFaceMeshNode(
        outputBmp: Bitmap,
        canvas: Canvas,
        node: CompiledNode,
        effect: CompiledEffect,
        faceState: FaceState,
        opacity: Float,
        mat: CompiledMaterial?,
        width: Int,
        height: Int,
        aspect: Float,
        maxTexSize: Int
    ): Long {
        renderGraph.faceMesh.updateVertices(
            faceState = faceState,
            viewportAspect = aspect
        )

        val faceMeshMvp = FloatArray(16)
        val scratchInv = FloatArray(16)
        val scratchDelta = FloatArray(16)
        com.example.engine.render.FaceMeshRenderer.computePoseCorrectedMvp(
            viewProjectionMatrix = viewProjMatrix,
            faceState = faceState,
            outMvp = faceMeshMvp,
            scratchInvLandmark = scratchInv,
            scratchRigidDelta = scratchDelta
        )

        val livePos = renderGraph.faceMesh.livePositions
        val vertCount = UvRegistry.VERTEX_COUNT
        val screenVerts = FloatArray(vertCount * 2)
        for (v in 0 until vertCount) {
            val vx = livePos[v * 3]
            val vy = livePos[v * 3 + 1]
            val vz = livePos[v * 3 + 2]
            val p = projectLocalPointToScreen(faceMeshMvp, vx, vy, vz, width, height)
            if (p != null) {
                screenVerts[v * 2] = p[0]
                screenVerts[v * 2 + 1] = p[1]
            } else {
                return -1L
            }
        }

        val mapAsset = mat?.mapAssetId?.let { effect.assets[it] }
        val maskAsset = mat?.maskAssetId?.let { effect.assets[it] }
        val mapBmp = mapAsset?.let { decodeSampledBitmap(it.localPath, maxTexSize) }
        val maskBmp = maskAsset?.let { decodeSampledBitmap(it.localPath, maxTexSize) }
        if ((mat?.mapAssetId != null && mapBmp == null) || (mat?.maskAssetId != null && maskBmp == null)) {
            missingAssetNodeIdsScratch.add(node.id)
            if (effect.visualContract != null) {
                mapBmp?.recycle()
                maskBmp?.recycle()
                return -1L
            }
        }

        val effectiveOpacity = (opacity * (mat?.opacity ?: 1f)).coerceIn(0f, 1f)
        val effectiveAlpha = (effectiveOpacity * 255f).roundToInt().coerceIn(0, 255)

        val protectEyes = mat?.protectEyes ?: true
        val protectLips = mat?.protectLips ?: true
        val protectMouthInterior = mat?.protectMouthInterior ?: true
        val protectAny = protectEyes || protectLips || protectMouthInterior
        val blendMode = com.example.engine.render.FaceMeshRenderer.BlendMode.fromString(mat?.blend)
        val mouthOpenWeight = com.example.engine.render.FaceMeshRenderer.resolveMouthOpenWeight(faceState)
        val eyeBlinkWeight = com.example.engine.render.FaceMeshRenderer.resolveEyeBlinkWeight(faceState)

        val tris = UvRegistry.CANONICAL_TRIANGLES
        val uvs = UvRegistry.CANONICAL_UVS
        val protWeights = UvRegistry.VERTEX_PROTECTION_WEIGHTS

        var allocated = 0L
        if (mapBmp != null) allocated += mapBmp.allocationByteCount.toLong()
        if (maskBmp != null) allocated += maskBmp.allocationByteCount.toLong()

        val tint = mat?.color ?: floatArrayOf(0.9f, 0.35f, 0.55f, 1f)
        val tintR = tint.getOrElse(0) { 0.9f }.coerceIn(0f, 1f)
        val tintG = tint.getOrElse(1) { 0.35f }.coerceIn(0f, 1f)
        val tintB = tint.getOrElse(2) { 0.55f }.coerceIn(0f, 1f)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val triPath = Path()
        val scratchBaseRgb = FloatArray(3)
        val scratchSrcRgb = FloatArray(3)
        val scratchBlendedRgb = FloatArray(3)

        val triCount = tris.size / 3
        // Phase 4: honor the node's Face/Eye/EyeCorner/Mouth selection in the CPU still path.
        val partsMask = node.faceMeshPartsMask
        val partsPartition =
            if (partsMask == com.example.engine.render.FaceMeshParts.ALL) null
            else com.example.engine.render.FaceMeshParts.defaultPartition
        for (t in 0 until triCount) {
            if (partsPartition != null &&
                !com.example.engine.render.FaceMeshParts.triangleEnabled(t, partsMask, partsPartition)
            ) {
                continue
            }
            val i0 = tris[t * 3].toInt() and 0xFFFF
            val i1 = tris[t * 3 + 1].toInt() and 0xFFFF
            val i2 = tris[t * 3 + 2].toInt() and 0xFFFF

            val pAvg = ((protWeights[i0] + protWeights[i1] + protWeights[i2]) / 3f).coerceIn(0f, 1f)
            if (protectAny && pAvg < 0.25f) continue

            // Compute UV centroid to sample map and mask textures deterministically
            val uMid = ((uvs[i0 * 2] + uvs[i1 * 2] + uvs[i2 * 2]) / 3f).coerceIn(0f, 1f)
            val vMid = ((uvs[i0 * 2 + 1] + uvs[i1 * 2 + 1] + uvs[i2 * 2 + 1]) / 3f).coerceIn(0f, 1f)

            var sampleA = 1f
            var sampleR = tintR
            var sampleG = tintG
            var sampleB = tintB

            if (mapBmp != null) {
                val px = (uMid * (mapBmp.width - 1)).roundToInt().coerceIn(0, mapBmp.width - 1)
                val py = (vMid * (mapBmp.height - 1)).roundToInt().coerceIn(0, mapBmp.height - 1)
                val c = mapBmp.getPixel(px, py)
                if (Color.alpha(c) > 0) {
                    sampleA = Color.alpha(c) / 255f
                    sampleR = (Color.red(c) / 255f) * tintR
                    sampleG = (Color.green(c) / 255f) * tintG
                    sampleB = (Color.blue(c) / 255f) * tintB
                }
            }

            if (maskBmp != null) {
                val mx = (uMid * (maskBmp.width - 1)).roundToInt().coerceIn(0, maskBmp.width - 1)
                val my = (vMid * (maskBmp.height - 1)).roundToInt().coerceIn(0, maskBmp.height - 1)
                val mc = maskBmp.getPixel(mx, my)
                val maskWeight = max(Color.red(mc), Color.alpha(mc)) / 255f
                if (maskWeight > 0f) {
                    sampleA *= maskWeight
                }
            }

            if (protectAny) {
                var dynamicProtection = pAvg
                if (protectMouthInterior && mouthOpenWeight > 0.01f && vMid >= 0.62f && vMid <= 0.88f && uMid >= 0.34f && uMid <= 0.66f) {
                    dynamicProtection *= (1f - mouthOpenWeight * 0.90f).coerceIn(0f, 1f)
                }
                if (protectEyes && eyeBlinkWeight > 0.01f && vMid >= 0.28f && vMid <= 0.50f &&
                    ((uMid >= 0.16f && uMid <= 0.44f) || (uMid >= 0.56f && uMid <= 0.84f))
                ) {
                    dynamicProtection *= (1f - eyeBlinkWeight * 0.85f).coerceIn(0f, 1f)
                }
                sampleA *= dynamicProtection
            }

            val finalAlpha = (sampleA * effectiveOpacity).coerceIn(0f, 1f)
            val triAlpha = (finalAlpha * 255f).roundToInt().coerceIn(0, 255)
            if (triAlpha <= 2) continue

            val x0 = screenVerts[i0 * 2]
            val y0 = screenVerts[i0 * 2 + 1]
            val x1 = screenVerts[i1 * 2]
            val y1 = screenVerts[i1 * 2 + 1]
            val x2 = screenVerts[i2 * 2]
            val y2 = screenVerts[i2 * 2 + 1]

            val cx = ((x0 + x1 + x2) / 3f).roundToInt().coerceIn(0, width - 1)
            val cy = ((y0 + y1 + y2) / 3f).roundToInt().coerceIn(0, height - 1)
            val beforeC = outputBmp.getPixel(cx, cy)

            if (blendMode != com.example.engine.render.FaceMeshRenderer.BlendMode.ALPHA &&
                blendMode != com.example.engine.render.FaceMeshRenderer.BlendMode.OPAQUE
            ) {
                scratchBaseRgb[0] = Color.red(beforeC) / 255f
                scratchBaseRgb[1] = Color.green(beforeC) / 255f
                scratchBaseRgb[2] = Color.blue(beforeC) / 255f
                scratchSrcRgb[0] = sampleR
                scratchSrcRgb[1] = sampleG
                scratchSrcRgb[2] = sampleB
                com.example.engine.render.FaceMeshRenderer.blendRgbWithBase(
                    baseRgb = scratchBaseRgb,
                    srcRgb = scratchSrcRgb,
                    alpha = 1f,
                    blendMode = blendMode,
                    outRgb = scratchBlendedRgb
                )
                sampleR = scratchBlendedRgb[0]
                sampleG = scratchBlendedRgb[1]
                sampleB = scratchBlendedRgb[2]
            }

            val triColor = Color.argb(
                triAlpha,
                (sampleR * 255f).roundToInt().coerceIn(0, 255),
                (sampleG * 255f).roundToInt().coerceIn(0, 255),
                (sampleB * 255f).roundToInt().coerceIn(0, 255)
            )
            paint.color = triColor

            triPath.reset()
            triPath.moveTo(x0, y0)
            triPath.lineTo(x1, y1)
            triPath.lineTo(x2, y2)
            triPath.close()
            canvas.drawPath(triPath, paint)

            if (outputBmp.getPixel(cx, cy) == beforeC) {
                blendPixelPatchIntoBitmap(outputBmp, cx, cy, 2, triColor)
            }
        }

        mapBmp?.recycle()
        maskBmp?.recycle()
        return allocated
    }

    private fun drawCpuModelNode(
        outputBmp: Bitmap,
        canvas: Canvas,
        node: CompiledNode,
        effect: CompiledEffect,
        evaluator: SceneEvaluator,
        worldOffset: Int,
        opacity: Float,
        mat: CompiledMaterial?,
        width: Int,
        height: Int,
        isFrontCamera: Boolean = false,
        @Suppress("UNUSED_PARAMETER") maxTexSize: Int
    ): Long {
        val asset = node.modelAssetId?.let { effect.assets[it] }
        if (asset == null) {
            missingAssetNodeIdsScratch.add(node.id)
            return -1L
        }
        val file = File(asset.localPath)
        val glbModel = if (file.exists()) renderGraph.glbLoader.load(file) else null
        if (glbModel == null || glbModel.meshes.isEmpty()) {
            missingAssetNodeIdsScratch.add(node.id)
            if (effect.visualContract != null) {
                glbModel?.release(renderGraph.resourceOwner)
                return -1L
            }
        }

        val effectiveMat = mat ?: com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
        val effectiveAlpha = ((opacity * (effectiveMat?.opacity ?: 1f)).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val baseColor = effectiveMat?.color ?: floatArrayOf(0.88f, 0.72f, 0.22f, 1f)
        val r = (baseColor.getOrElse(0) { 0.88f }.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val g = (baseColor.getOrElse(1) { 0.72f }.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val b = (baseColor.getOrElse(2) { 0.22f }.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        val modelColor = Color.argb(effectiveAlpha, r, g, b)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = modelColor
        }

        val triPath = Path()
        var drewMesh = false
        val lighting = effect.lighting ?: com.example.engine.scene.CompiledLighting()
        val scratchAlbedo = FloatArray(3)
        val scratchNormal = FloatArray(3)
        val scratchLitRgb = FloatArray(3)
        val scratchEmissiveMap = FloatArray(3)

        if (glbModel != null && glbModel.meshes.isNotEmpty()) {
            val meshMvp = FloatArray(16)
            val nodeWorld = FloatArray(16)
            System.arraycopy(evaluator.worldMatrices, worldOffset, nodeWorld, 0, 16)

            // Category 10 W2 (P-W2.3): shared pose evaluation — base reset -> clips ->
            // expression joint bindings -> local/world matrices, identical to the GL path.
            // The CPU model instance is loaded per draw, so no per-face state is shared.
            GlbPoseEvaluator.evaluatePose(
                model = glbModel,
                node = node,
                rootWorldMatrix = nodeWorld,
                clips = effect.behaviorRunner.clips,
                signalSlots = effect.signalBus.slotValues
            )

            fun isMeshTranslucent(mesh: com.example.engine.render.GlbLoader.GlbMesh, subnodeName: String): Boolean {
                val glbMat = if (mesh.materialIndex in glbModel.materials.indices) glbModel.materials[mesh.materialIndex] else null
                val subMat = com.example.engine.render.ModelRenderer.resolveSubnodeMaterial(
                    node = node,
                    subnodeName = subnodeName,
                    glbMatName = glbMat?.name ?: "",
                    primaryMaterial = effectiveMat,
                    materials = effect.materials
                )
                val alphaMode = (glbMat?.alphaMode ?: "OPAQUE").uppercase()
                val blendMode = (subMat?.blend ?: "opaque").lowercase()
                val matOp = (subMat?.opacity ?: 1f) * (glbMat?.baseColorFactor?.getOrElse(3) { 1f } ?: 1f)
                return blendMode != "opaque" || alphaMode == "BLEND" || matOp < 0.999f || opacity < 0.999f
            }

            fun drawSingleMesh(mesh: com.example.engine.render.GlbLoader.GlbMesh, subnodeName: String, worldMat: FloatArray, mvpMat: FloatArray, glbNode: com.example.engine.render.GlbLoader.GlbNode? = null) {
                val basePos = mesh.cpuPositions
                val baseNorms = mesh.cpuNormals
                val uvs = mesh.cpuTexCoords
                val idx = mesh.cpuIndices
                val idxInt = mesh.cpuIndicesInt
                val vertCount = basePos.size / 3
                if (vertCount < 3) return

                // Category 10 W2 (P-W2.3): CPU parity — apply morph targets (positions + normals)
                // and skeletal skinning using the shared GlbMorph / GlbSkinning math. Static
                // meshes keep the exact historical path.
                var pos = basePos
                var norms = baseNorms
                val hasMorph = mesh.morphTargets.isNotEmpty()
                if (hasMorph) {
                    val weightSize = maxOf(com.example.engine.render.GlbLoader.MAX_MORPH_TARGETS, mesh.morphTargets.size)
                    val weights = if (node.morphBindings.isNotEmpty()) {
                        val out = mesh.cpuMorphWeights?.takeIf { it.size >= weightSize }
                            ?: FloatArray(weightSize).also { mesh.cpuMorphWeights = it }
                        com.example.engine.render.GlbMorph.computeWeights(
                            mesh, node.morphBindings, effect.signalBus.slotValues, out
                        )
                        out
                    } else {
                        mesh.defaultMorphWeights
                    }
                    val morphed = mesh.cpuMorphedPositions
                        ?: FloatArray(basePos.size).also { mesh.cpuMorphedPositions = it }
                    com.example.engine.render.GlbMorph.computePositions(mesh, weights, morphed)
                    pos = morphed
                    if (mesh.hasMorphNormalTargets && baseNorms.isNotEmpty()) {
                        val morphedNormals = mesh.cpuMorphedNormals
                            ?: FloatArray(baseNorms.size).also { mesh.cpuMorphedNormals = it }
                        com.example.engine.render.GlbMorph.computeNormals(mesh, weights, morphedNormals)
                        norms = morphedNormals
                    }
                }

                val hasSkin = mesh.cpuJoints.isNotEmpty() && mesh.cpuWeights.isNotEmpty()
                if (hasSkin && glbNode != null) {
                    val skinIdx = glbNode.skinIndex
                    val skin = if (skinIdx in glbModel.skins.indices) glbModel.skins[skinIdx] else null
                    if (skin != null) {
                        val palette = FloatArray(com.example.engine.render.GlbLoader.MAX_JOINTS * 16)
                        val jointCount = com.example.engine.render.GlbSkinning.computePalette(
                            skin, glbModel.nodes, palette
                        )
                        if (jointCount > 0) {
                            val skinnedPos = FloatArray(pos.size)
                            val skinnedNorms = if (norms.isNotEmpty()) FloatArray(norms.size) else norms
                            for (v in 0 until vertCount) {
                                com.example.engine.render.GlbSkinning.skinPosition(
                                    position = pos, posOffset = v * 3,
                                    joints = mesh.cpuJoints, jointOffset = v * 4,
                                    weights = mesh.cpuWeights, weightOffset = v * 4,
                                    palette = palette, paletteJointCount = jointCount,
                                    out = skinnedPos, outOffset = v * 3
                                )
                                if (skinnedNorms.isNotEmpty()) {
                                    com.example.engine.render.GlbSkinning.skinNormal(
                                        normal = norms, normalOffset = v * 3,
                                        joints = mesh.cpuJoints, jointOffset = v * 4,
                                        weights = mesh.cpuWeights, weightOffset = v * 4,
                                        palette = palette, paletteJointCount = jointCount,
                                        out = skinnedNorms, outOffset = v * 3
                                    )
                                }
                            }
                            pos = skinnedPos
                            norms = skinnedNorms
                        }
                    }
                }

                val glbMat = if (mesh.materialIndex in glbModel.materials.indices) glbModel.materials[mesh.materialIndex] else null
                val subMat = com.example.engine.render.ModelRenderer.resolveSubnodeMaterial(
                    node = node,
                    subnodeName = subnodeName,
                    glbMatName = glbMat?.name ?: "",
                    primaryMaterial = effectiveMat,
                    materials = effect.materials
                )
                val usePbr = (subMat?.template == "pbr@1") ||
                    (subMat?.template != "unlit@1" && com.example.engine.render.ModelRenderer.hasActiveGlbPbr(glbModel, subMat, glbMat))
                val useLambert = !usePbr && (subMat?.template == "lambert@1")

                val matCol = subMat?.color
                val glbCol = glbMat?.baseColorFactor
                val factorR = (matCol?.getOrElse(0) { 1f } ?: 1f) * (glbCol?.getOrElse(0) { 1f } ?: 1f)
                val factorG = (matCol?.getOrElse(1) { 1f } ?: 1f) * (glbCol?.getOrElse(1) { 1f } ?: 1f)
                val factorB = (matCol?.getOrElse(2) { 1f } ?: 1f) * (glbCol?.getOrElse(2) { 1f } ?: 1f)
                val factorA = (glbCol?.getOrElse(3) { 1f } ?: 1f)
                val subOpacity = (opacity * (subMat?.opacity ?: 1f) * factorA).coerceIn(0f, 1f)
                val meshAlpha = (subOpacity * 255f).roundToInt().coerceIn(0, 255)
                if (meshAlpha <= 2) return

                val alphaMode = (glbMat?.alphaMode ?: "OPAQUE").uppercase()
                val alphaCutoff = glbMat?.alphaCutoff ?: 0.5f

                val texIdx = when {
                    glbMat != null && glbMat.baseColorTextureIndex in glbModel.cpuTextureBitmaps.indices -> glbMat.baseColorTextureIndex
                    mesh.materialIndex in glbModel.cpuTextureBitmaps.indices -> mesh.materialIndex
                    glbModel.cpuTextureBitmaps.isNotEmpty() -> 0
                    else -> -1
                }
                val texBmp = if (texIdx >= 0) glbModel.cpuTextureBitmaps[texIdx] else null
                val mrBmp = if (glbMat != null && glbMat.metallicRoughnessTextureIndex in glbModel.cpuTextureBitmaps.indices) {
                    glbModel.cpuTextureBitmaps[glbMat.metallicRoughnessTextureIndex]
                } else null
                val occBmp = if (glbMat != null && glbMat.occlusionTextureIndex in glbModel.cpuTextureBitmaps.indices) {
                    glbModel.cpuTextureBitmaps[glbMat.occlusionTextureIndex]
                } else null
                val emBmp = if (glbMat != null && glbMat.emissiveTextureIndex in glbModel.cpuTextureBitmaps.indices) {
                    glbModel.cpuTextureBitmaps[glbMat.emissiveTextureIndex]
                } else null

                val met = when {
                    subMat != null && subMat.hasExplicitMetallic -> subMat.metallic
                    glbMat != null -> glbMat.metallicFactor
                    subMat != null -> subMat.metallic
                    else -> 0.0f
                }
                val rough = when {
                    subMat != null && subMat.hasExplicitRoughness -> subMat.roughness
                    glbMat != null -> glbMat.roughnessFactor
                    subMat != null -> subMat.roughness
                    else -> 0.45f
                }
                val em = when {
                    subMat != null && subMat.hasExplicitEmissive -> subMat.emissive
                    glbMat != null -> glbMat.emissiveFactor
                    subMat != null -> subMat.emissive
                    else -> floatArrayOf(0f, 0f, 0f)
                }

                fun sampleBitmapAtUv(bmp: Bitmap?, u: Float, v: Float): Int? {
                    if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
                    val px = (u * (bmp.width - 1)).roundToInt().coerceIn(0, bmp.width - 1)
                    val py = (v * (bmp.height - 1)).roundToInt().coerceIn(0, bmp.height - 1)
                    return bmp.getPixel(px, py)
                }

                fun shadeAndDrawTriangle(i0: Int, i1: Int, i2: Int) {
                    val p0 = projectLocalPointToScreen(mvpMat, pos[i0 * 3], pos[i0 * 3 + 1], pos[i0 * 3 + 2], width, height) ?: return
                    val p1 = projectLocalPointToScreen(mvpMat, pos[i1 * 3], pos[i1 * 3 + 1], pos[i1 * 3 + 2], width, height) ?: return
                    val p2 = projectLocalPointToScreen(mvpMat, pos[i2 * 3], pos[i2 * 3 + 1], pos[i2 * 3 + 2], width, height) ?: return

                    var sR = factorR
                    var sG = factorG
                    var sB = factorB
                    var sA = subOpacity
                    var hasUv = false
                    var uMid = 0.5f
                    var vMid = 0.5f
                    if (uvs.size >= (maxOf(i0, i1, i2) + 1) * 2) {
                        hasUv = true
                        uMid = (uvs[i0 * 2] + uvs[i1 * 2] + uvs[i2 * 2]) / 3f
                        vMid = (uvs[i0 * 2 + 1] + uvs[i1 * 2 + 1] + uvs[i2 * 2 + 1]) / 3f
                        uMid -= kotlin.math.floor(uMid)
                        vMid -= kotlin.math.floor(vMid)
                    }
                    if (hasUv) {
                        val c = sampleBitmapAtUv(texBmp, uMid, vMid)
                        if (c != null) {
                            sR *= (Color.red(c) / 255f)
                            sG *= (Color.green(c) / 255f)
                            sB *= (Color.blue(c) / 255f)
                            sA *= (Color.alpha(c) / 255f)
                        }
                    }
                    if (alphaMode == "MASK" && sA < alphaCutoff) return
                    val triAlpha = if (alphaMode == "MASK") 255 else (sA.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    if (triAlpha <= 2) return

                    var triMet = met
                    var triRough = rough
                    var triAo = 1f
                    var hasEmMap = false
                    if (hasUv) {
                        val mrC = sampleBitmapAtUv(mrBmp, uMid, vMid)
                        if (mrC != null) {
                            triMet = (triMet * (Color.blue(mrC) / 255f)).coerceIn(0f, 1f)
                            triRough = (triRough * (Color.green(mrC) / 255f)).coerceIn(0.04f, 1f)
                        }
                        val occC = sampleBitmapAtUv(occBmp, uMid, vMid)
                        if (occC != null) {
                            triAo = (Color.red(occC) / 255f).coerceIn(0f, 1f)
                        }
                        val emC = sampleBitmapAtUv(emBmp, uMid, vMid)
                        if (emC != null) {
                            scratchEmissiveMap[0] = Color.red(emC) / 255f
                            scratchEmissiveMap[1] = Color.green(emC) / 255f
                            scratchEmissiveMap[2] = Color.blue(emC) / 255f
                            hasEmMap = true
                        }
                    }

                    if (usePbr || useLambert) {
                        var lnx = 0f; var lny = 0.25f; var lnz = 0.968f
                        if (norms.size >= (maxOf(i0, i1, i2) + 1) * 3) {
                            lnx = (norms[i0 * 3] + norms[i1 * 3] + norms[i2 * 3]) / 3f
                            lny = (norms[i0 * 3 + 1] + norms[i1 * 3 + 1] + norms[i2 * 3 + 1]) / 3f
                            lnz = (norms[i0 * 3 + 2] + norms[i1 * 3 + 2] + norms[i2 * 3 + 2]) / 3f
                        }
                        scratchNormal[0] = worldMat[0] * lnx + worldMat[4] * lny + worldMat[8] * lnz
                        scratchNormal[1] = worldMat[1] * lnx + worldMat[5] * lny + worldMat[9] * lnz
                        scratchNormal[2] = worldMat[2] * lnx + worldMat[6] * lny + worldMat[10] * lnz
                        if (isFrontCamera) {
                            scratchNormal[0] = -scratchNormal[0]
                        }
                        if (scratchNormal[2] < 0f && ((subMat?.doubleSided ?: true) || (glbMat?.doubleSided ?: true))) {
                            scratchNormal[0] = -scratchNormal[0]
                            scratchNormal[1] = -scratchNormal[1]
                            scratchNormal[2] = -scratchNormal[2]
                        }
                        scratchAlbedo[0] = sR
                        scratchAlbedo[1] = sG
                        scratchAlbedo[2] = sB
                        val sheen = subMat?.fresnelSheen ?: 0.15f
                        if (usePbr) {
                            com.example.engine.render.MaterialRegistry.evaluatePbrColor(
                                albedoRgb = scratchAlbedo,
                                normal = scratchNormal,
                                metallic = triMet,
                                roughness = triRough,
                                emissiveRgb = em,
                                lighting = lighting,
                                outRgb = scratchLitRgb,
                                occlusion = triAo,
                                fresnelSheen = sheen,
                                emissiveMapRgb = if (hasEmMap) scratchEmissiveMap else null
                            )
                        } else {
                            com.example.engine.render.MaterialRegistry.evaluateLambertColor(
                                texRgb = scratchAlbedo,
                                normal = scratchNormal,
                                lighting = lighting,
                                outRgb = scratchLitRgb,
                                fresnelSheen = sheen,
                                includeSpecular = true
                            )
                        }
                        sR = scratchLitRgb[0]
                        sG = scratchLitRgb[1]
                        sB = scratchLitRgb[2]
                    }

                    paint.color = Color.argb(
                        triAlpha,
                        (sR * 255f).roundToInt().coerceIn(0, 255),
                        (sG * 255f).roundToInt().coerceIn(0, 255),
                        (sB * 255f).roundToInt().coerceIn(0, 255)
                    )
                    triPath.reset()
                    triPath.moveTo(p0[0], p0[1])
                    triPath.lineTo(p1[0], p1[1])
                    triPath.lineTo(p2[0], p2[1])
                    triPath.close()
                    canvas.drawPath(triPath, paint)
                    drewMesh = true
                }

                if (idxInt != null && idxInt.size >= 3) {
                    val triCount = idxInt.size / 3
                    for (t in 0 until triCount) {
                        shadeAndDrawTriangle(
                            idxInt[t * 3].coerceIn(0, vertCount - 1),
                            idxInt[t * 3 + 1].coerceIn(0, vertCount - 1),
                            idxInt[t * 3 + 2].coerceIn(0, vertCount - 1)
                        )
                    }
                } else if (idx != null && idx.size >= 3) {
                    val triCount = idx.size / 3
                    for (t in 0 until triCount) {
                        val i0 = (idx[t * 3].toInt() and 0xFFFF).coerceIn(0, vertCount - 1)
                        val i1 = (idx[t * 3 + 1].toInt() and 0xFFFF).coerceIn(0, vertCount - 1)
                        val i2 = (idx[t * 3 + 2].toInt() and 0xFFFF).coerceIn(0, vertCount - 1)
                        shadeAndDrawTriangle(i0, i1, i2)
                    }
                } else {
                    val triCount = vertCount / 3
                    for (t in 0 until triCount) {
                        shadeAndDrawTriangle(t * 3, t * 3 + 1, t * 3 + 2)
                    }
                }
            }

            if (glbModel.nodes.isNotEmpty()) {
                for (translucentPass in 0..1) {
                    val wantTranslucent = translucentPass == 1
                    for (glbNode in glbModel.nodes) {
                        val primitives = glbModel.meshesForGltfMeshIndex(glbNode.meshIndex)
                        if (primitives.isNotEmpty()) {
                            Matrix.multiplyMM(meshMvp, 0, viewProjMatrix, 0, glbNode.worldMatrix, 0)
                            for (mesh in primitives) {
                                if (isMeshTranslucent(mesh, glbNode.name) == wantTranslucent) {
                                    drawSingleMesh(mesh, glbNode.name, glbNode.worldMatrix, meshMvp, glbNode)
                                }
                            }
                        }
                    }
                }
            } else {
                System.arraycopy(nodeMvp, 0, meshMvp, 0, 16)
                for (translucentPass in 0..1) {
                    val wantTranslucent = translucentPass == 1
                    for (mesh in glbModel.meshes) {
                        if (isMeshTranslucent(mesh, "") == wantTranslucent) {
                            drawSingleMesh(mesh, "", nodeWorld, meshMvp)
                        }
                    }
                }
            }
            glbModel.release(renderGraph.resourceOwner)
        }

        // Also ensure a visible projected core at the model's 3D anchor
        val center = projectLocalPointToScreen(nodeMvp, 0f, 0f, 0f, width, height) ?: return -1L
        val edge = projectLocalPointToScreen(nodeMvp, 0.4f, 0f, 0f, width, height)
        val radiusPx = if (edge != null) {
            hypot(edge[0] - center[0], edge[1] - center[1]).coerceIn(12f, width * 0.35f)
        } else {
            (width * 0.06f).coerceAtLeast(12f)
        }
        val probeX = center[0].roundToInt().coerceIn(0, width - 1)
        val probeY = center[1].roundToInt().coerceIn(0, height - 1)
        val beforeCenter = outputBmp.getPixel(probeX, probeY)
        if (!drewMesh) {
            canvas.drawCircle(center[0], center[1], radiusPx, paint)
        }
        if (outputBmp.getPixel(probeX, probeY) == beforeCenter && effectiveAlpha > 4) {
            blendPixelPatchIntoBitmap(outputBmp, probeX, probeY, radiusPx.roundToInt().coerceIn(10, 48), paint.color)
        }
        return 0L
    }

    private fun cloneBitmapWithPixels(source: Bitmap): Bitmap {
        val w = source.width.coerceAtLeast(1)
        val h = source.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun rasterizeRectIntoBitmap(
        target: Bitmap,
        rect: RectF,
        spriteBmp: Bitmap?,
        fallbackColor: Int,
        effectiveAlpha: Int,
        uvRect4: FloatArray? = null,
        tintR: Int = 255,
        tintG: Int = 255,
        tintB: Int = 255,
        blendMode: String = "alpha",
        flipH: Boolean = false,
        flipV: Boolean = false,
        tileMode: Boolean = false
    ) {
        val w = target.width
        val h = target.height
        val xStart = rect.left.roundToInt().coerceIn(0, w - 1)
        val xEnd = rect.right.roundToInt().coerceIn(0, w - 1)
        val yStart = rect.top.roundToInt().coerceIn(0, h - 1)
        val yEnd = rect.bottom.roundToInt().coerceIn(0, h - 1)
        val rw = (xEnd - xStart).coerceAtLeast(1)
        val rh = (yEnd - yStart).coerceAtLeast(1)
        val fbU0 = uvRect4?.getOrElse(0) { 0f } ?: 0f
        val fbV0 = uvRect4?.getOrElse(1) { 0f } ?: 0f
        val fbUScale = uvRect4?.getOrElse(2) { 1f } ?: 1f
        val fbVScale = uvRect4?.getOrElse(3) { 1f } ?: 1f

        for (y in yStart..yEnd) {
            var localV = (y - yStart).toFloat() / rh.toFloat()
            if (flipV) localV = 1f - localV
            var v = fbV0 + localV * fbVScale
            if (tileMode) v -= floor(v) else v = v.coerceIn(0f, 1f)
            for (x in xStart..xEnd) {
                var localU = (x - xStart).toFloat() / rw.toFloat()
                if (flipH) localU = 1f - localU
                var u = fbU0 + localU * fbUScale
                // Tile repeats (GL_REPEAT); everything else clamps like the default wrap.
                if (tileMode) u -= floor(u) else u = u.coerceIn(0f, 1f)
                val srcColor: Int
                if (spriteBmp != null && spriteBmp.width > 0 && spriteBmp.height > 0) {
                    val sx = (u * spriteBmp.width.toFloat()).toInt().coerceIn(0, spriteBmp.width - 1)
                    val sy = (v * spriteBmp.height.toFloat()).toInt().coerceIn(0, spriteBmp.height - 1)
                    val c = spriteBmp.getPixel(sx, sy)
                    val texA = Color.alpha(c)
                    if (texA <= 0) continue
                    val a = ((texA / 255f) * effectiveAlpha).roundToInt().coerceIn(0, 255)
                    val r = ((Color.red(c) * tintR) / 255).coerceIn(0, 255)
                    val g = ((Color.green(c) * tintG) / 255).coerceIn(0, 255)
                    val b = ((Color.blue(c) * tintB) / 255).coerceIn(0, 255)
                    srcColor = Color.argb(a, r, g, b)
                } else {
                    srcColor = fallbackColor
                }
                blendSinglePixel(target, x, y, srcColor, blendMode)
            }
        }
    }

    private fun blendPixelPatchIntoBitmap(target: Bitmap, cx: Int, cy: Int, radius: Int, srcColor: Int) {
        val w = target.width
        val h = target.height
        val x0 = (cx - radius).coerceIn(0, w - 1)
        val x1 = (cx + radius).coerceIn(0, w - 1)
        val y0 = (cy - radius).coerceIn(0, h - 1)
        val y1 = (cy + radius).coerceIn(0, h - 1)
        for (y in y0..y1) {
            for (x in x0..x1) {
                blendSinglePixel(target, x, y, srcColor)
            }
        }
    }

    private fun blendSinglePixel(target: Bitmap, x: Int, y: Int, srcColor: Int, blendMode: String = "alpha") {
        val srcA = Color.alpha(srcColor)
        if (srcA <= 0) return
        val dstColor = target.getPixel(x, y)
        val dstR = Color.red(dstColor)
        val dstG = Color.green(dstColor)
        val dstB = Color.blue(dstColor)
        val srcR = Color.red(srcColor)
        val srcG = Color.green(srcColor)
        val srcB = Color.blue(srcColor)

        // Overlay/SoftLight use GL ES fixed-function approximations that the sprite GL path also
        // uses (`SpriteRenderer.glBlendModeFor`). Evaluate the same equations here so the CPU
        // fallback and the GPU agree; a bit-exact Overlay/SoftLight needs destination sampling and
        // is out of Phase 1 scope.
        when (blendMode.lowercase()) {
            "overlay" -> {
                val a = srcA / 255f
                val outR = (SpriteRenderer.blendOverlay(srcR / 255f, dstR / 255f, a) * 255f).roundToInt()
                val outG = (SpriteRenderer.blendOverlay(srcG / 255f, dstG / 255f, a) * 255f).roundToInt()
                val outB = (SpriteRenderer.blendOverlay(srcB / 255f, dstB / 255f, a) * 255f).roundToInt()
                val outA = (a * a + (Color.alpha(dstColor) / 255f) * (1f - a)) * 255f
                target.setPixel(
                    x, y,
                    Color.argb(
                        outA.roundToInt().coerceIn(0, 255),
                        outR.coerceIn(0, 255), outG.coerceIn(0, 255), outB.coerceIn(0, 255)
                    )
                )
                return
            }
            "softlight" -> {
                val a = srcA / 255f
                val outR = (SpriteRenderer.blendSoftLight(srcR / 255f, dstR / 255f, a) * 255f).roundToInt()
                val outG = (SpriteRenderer.blendSoftLight(srcG / 255f, dstG / 255f, a) * 255f).roundToInt()
                val outB = (SpriteRenderer.blendSoftLight(srcB / 255f, dstB / 255f, a) * 255f).roundToInt()
                val outA = ((Color.alpha(dstColor) / 255f) * (1f + a)) * 255f
                target.setPixel(
                    x, y,
                    Color.argb(
                        outA.roundToInt().coerceIn(0, 255),
                        outR.coerceIn(0, 255), outG.coerceIn(0, 255), outB.coerceIn(0, 255)
                    )
                )
                return
            }
        }

        val (blendR, blendG, blendB) = when (blendMode.lowercase()) {
            "additive", "add" -> Triple(
                (dstR + srcR).coerceAtMost(255),
                (dstG + srcG).coerceAtMost(255),
                (dstB + srcB).coerceAtMost(255)
            )
            "screen" -> Triple(
                255 - ((255 - dstR) * (255 - srcR)) / 255,
                255 - ((255 - dstG) * (255 - srcG)) / 255,
                255 - ((255 - dstB) * (255 - srcB)) / 255
            )
            "multiply" -> Triple(
                (dstR * srcR) / 255,
                (dstG * srcG) / 255,
                (dstB * srcB) / 255
            )
            else -> Triple(srcR, srcG, srcB)
        }

        val invA = 255 - srcA
        val outR = (blendR * srcA + dstR * invA) / 255
        val outG = (blendG * srcA + dstG * invA) / 255
        val outB = (blendB * srcA + dstB * invA) / 255
        val outA = max(srcA, Color.alpha(dstColor))
        target.setPixel(x, y, Color.argb(outA.coerceIn(0, 255), outR.coerceIn(0, 255), outG.coerceIn(0, 255), outB.coerceIn(0, 255)))
    }

    /**
     * Projects a 3D point `(lx, ly, lz, 1)` through `mvpMatrix` into 2D photo pixel coordinates `(px, py)`.
     */
    fun projectLocalPointToScreen(
        mvpMatrix: FloatArray,
        lx: Float,
        ly: Float,
        lz: Float,
        viewportWidth: Int,
        viewportHeight: Int
    ): FloatArray? {
        worldVec[0] = lx
        worldVec[1] = ly
        worldVec[2] = lz
        worldVec[3] = 1.0f
        Matrix.multiplyMV(clipVec, 0, mvpMatrix, 0, worldVec, 0)
        val w = clipVec[3]
        if (w <= 0.0001f || !w.isFinite()) return null
        val ndcX = clipVec[0] / w
        val ndcY = clipVec[1] / w
        val screenX = (ndcX * 0.5f + 0.5f) * viewportWidth.toFloat()
        val screenY = (0.5f - ndcY * 0.5f) * viewportHeight.toFloat()
        return floatArrayOf(screenX, screenY, clipVec[2] / w)
    }

    private fun countVisibleRenderNodes(effect: CompiledEffect, evaluator: SceneEvaluator): Int {
        var count = 0
        for (i in effect.nodes.indices) {
            val n = effect.nodes[i]
            if (evaluator.isNodeVisible[i] && n.type != "occluder" && n.type != "group") {
                val op = effect.propertySlots.opacity[i] * effect.propertySlots.visible[i]
                if (op > 0.001f) count++
            }
        }
        return count
    }

    private fun decodeSampledBitmap(path: String, maxDimension: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return try {
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            var sampleSize = 1
            val maxEdge = max(boundsOpts.outWidth, boundsOpts.outHeight)
            val targetMax = maxDimension.coerceAtLeast(64)
            while (maxEdge / sampleSize > targetMax) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseEglOnly() {
        try {
            val disp = eglDisplay
            if (disp != null && disp != EGL14.EGL_NO_DISPLAY) {
                // GL teardown requires this renderer's context to be current on this thread. If the
                // pbuffer surface is gone, `makeCurrent` fails and every glDelete* below would be a
                // GL call with no current context — skip it; the handles die with the context.
                if (makeCurrent()) {
                    releaseFbo()
                    releaseBasePhotoResources()
                    renderGraph.release()
                }
                EGL14.eglMakeCurrent(
                    disp,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                val surf = eglSurface
                if (surf != null && surf != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(disp, surf)
                }
                val ctx = eglContext
                if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(disp, ctx)
                }
                EGL14.eglTerminate(disp)
            }
        } catch (_: Throwable) {
            // Safe cleanup even on stub/headless JVM
        } finally {
            eglDisplay = null
            eglSurface = null
            eglContext = null
            eglConfig = null
            isEglInitialized = false
            isSharingActive = false
            eglPbufferWidth = 0
            eglPbufferHeight = 0
        }
    }

    @Synchronized
    fun release() {
        releaseEglOnly()
    }
}
