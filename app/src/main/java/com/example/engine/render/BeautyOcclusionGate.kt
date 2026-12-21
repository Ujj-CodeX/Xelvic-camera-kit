package com.example.engine.render

import android.opengl.EGL14
import android.opengl.GLES30
import com.example.engine.pkg.UvRegistry
import com.example.engine.signal.FaceState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** P4.6b: seam over `GL_ANY_SAMPLES_PASSED` queries so the gate is testable headlessly. */
interface OcclusionQueryBackend {
    fun hasActiveGlContext(): Boolean
    fun genQuery(): Int
    fun deleteQuery(queryId: Int)
    fun beginQuery(queryId: Int)
    fun endQuery()
    fun isResultAvailable(queryId: Int): Boolean
    /** Sample count for a completed query (0 = no sample passed). */
    fun resultSamples(queryId: Int): Int
}

/** Real GLES3 backend: non-blocking `GL_ANY_SAMPLES_PASSED`. Never waits on a query. */
class GlOcclusionQueryBackend : OcclusionQueryBackend {
    private val scratch = IntArray(1)

    override fun hasActiveGlContext(): Boolean = try {
        val ctx = EGL14.eglGetCurrentContext()
        ctx != null && ctx != EGL14.EGL_NO_CONTEXT
    } catch (_: Throwable) {
        false
    }

    override fun genQuery(): Int = try {
        scratch[0] = 0
        GLES30.glGenQueries(1, scratch, 0)
        val id = scratch[0]
        scratch[0] = 0
        id
    } catch (_: Throwable) {
        0
    }

    override fun deleteQuery(queryId: Int) {
        if (queryId == 0) return
        try {
            scratch[0] = queryId
            GLES30.glDeleteQueries(1, scratch, 0)
            scratch[0] = 0
        } catch (_: Throwable) {
        }
    }

    override fun beginQuery(queryId: Int) {
        GLES30.glBeginQuery(GLES30.GL_ANY_SAMPLES_PASSED, queryId)
    }

    override fun endQuery() {
        GLES30.glEndQuery(GLES30.GL_ANY_SAMPLES_PASSED)
    }

    override fun isResultAvailable(queryId: Int): Boolean = try {
        scratch[0] = 0
        GLES30.glGetQueryObjectuiv(queryId, GLES30.GL_QUERY_RESULT_AVAILABLE, scratch, 0)
        scratch[0] != 0
    } catch (_: Throwable) {
        false
    }

    override fun resultSamples(queryId: Int): Int = try {
        scratch[0] = 0
        GLES30.glGetQueryObjectuiv(queryId, GLES30.GL_QUERY_RESULT, scratch, 0)
        scratch[0]
    } catch (_: Throwable) {
        -1
    }
}

/** Draws the depth-tested query mesh; returns false when the mesh/GL state could not be issued. */
interface OcclusionQueryDrawer {
    fun drawQueryMesh(
        faceState: FaceState,
        viewProjectionMatrix: FloatArray,
        viewportAspect: Float,
        targetFboId: Int,
        queryId: Int,
        backend: OcclusionQueryBackend
    ): Boolean
    fun onContextLost() {}
    fun release(resourceOwner: GlResourceOwner?) {}
}

/**
 * P4.6b — opt-in, one-frame-late `GL_ANY_SAMPLES_PASSED` occlusion gate for mask-driven beauty
 * passes. Disabled by default until device validation.
 *
 * After opaque rendering, a depth-only, colour-masked draw of a conservative face-region mesh is
 * tested against the scene depth with a non-blocking query. On the next frame the previous result
 * is read **only** when it is already available; the pass is skipped only when that query proved
 * zero visible samples **and** the current face signature matches the queried frame. Visible,
 * partial, unknown, stale, unsupported or context-changed coverage always draws.
 */
class BeautyOcclusionGate(
    private val resourceOwner: GlResourceOwner? = null,
    var backend: OcclusionQueryBackend = GlOcclusionQueryBackend(),
    private val drawer: OcclusionQueryDrawer = GlOcclusionQueryDrawer(resourceOwner)
) {
    companion object {
        const val REASON_OCCLUDED = "occluded"
        private const val CENTER_TOLERANCE = 0.02f
        private const val SIZE_TOLERANCE = 0.10f
        private val FACE_OVAL_EXPR =
            RegionMaskPass.MaskExpr.LandmarkLoop("face_oval", RegionMaskPass.DEFAULT_FEATHER_NORM)
    }

    /** Opt-in. False (disabled) until device validation approves the query cost/lag trade-off. */
    var enabled: Boolean = false

    var lastQueryIssued: Boolean = false
        private set
    var lastQueryResultAvailable: Boolean = false
        private set
    var lastOccluded: Boolean = false
        private set
    /** Why the last frame's result could not be used, or null. */
    var lastStaleReason: String? = null
        private set
    var skippedBeautyPassCount: Int = 0
        private set

    // Pending (in-flight) query.
    private var pendingQuery: Int = 0
    private var pendingGeneration: Int = -1
    private var pendingCenterX: Float = 0f
    private var pendingCenterY: Float = 0f
    private var pendingSize: Float = 0f

    // Last accepted result (valid for exactly one frame: the frame after the query).
    private var resultValid: Boolean = false
    private var resultFrame: Long = -1L
    private var frameCounter: Long = 0L
    private var resultGeneration: Int = -1
    private var resultCenterX: Float = 0f
    private var resultCenterY: Float = 0f
    private var resultSize: Float = 0f

    private var frameGeneration: Int = -1
    private var supportedGeneration: Int = -1
    private var supported: Boolean = false
    private val boundsScratch = FloatArray(4)

    /** Starts a render frame, captures the context generation and polls the previous query. */
    fun beginFrame() {
        lastQueryIssued = false
        skippedBeautyPassCount = 0
        lastStaleReason = null
        frameCounter++
        frameGeneration = resourceOwner?.contextGeneration ?: -1
        if (pendingQuery == 0) return
        val owner = resourceOwner
        val generationOk = owner == null || owner.contextGeneration == pendingGeneration
        if (owner != null && !owner.isCurrentThreadTheBoundGlThread()) {
            // Not the bound GL thread: never touch the query name here.
            pendingQuery = 0
            resultValid = false
            lastOccluded = false
            lastStaleReason = "notGlThread"
            return
        }
        if (!generationOk) {
            // The query name belongs to a dead context: drop it without issuing GL calls.
            pendingQuery = 0
            resultValid = false
            lastOccluded = false
            lastStaleReason = "contextChanged"
            return
        }
        if (!enabled) {
            discardPending("disabled")
            return
        }
        if (!hasActiveGl()) {
            discardPending("noGlContext")
            return
        }
        if (!backend.isResultAvailable(pendingQuery)) {
            // One-frame-late only: a result that is not ready is stale, never waited for.
            discardPending("resultNotReady")
            return
        }
        val samples = backend.resultSamples(pendingQuery)
        backend.deleteQuery(pendingQuery)
        resourceOwner?.untrackQuery(pendingQuery)
        pendingQuery = 0
        if (samples < 0) {
            resultValid = false
            lastOccluded = false
            lastStaleReason = "resultUnavailable"
            return
        }
        lastQueryResultAvailable = true
        resultValid = true
        lastOccluded = samples == 0
        resultFrame = frameCounter
        resultGeneration = pendingGeneration
        resultCenterX = pendingCenterX
        resultCenterY = pendingCenterY
        resultSize = pendingSize
    }

    private fun discardPending(reason: String) {
        val q = pendingQuery
        pendingQuery = 0
        if (q != 0) {
            if (hasActiveGl()) backend.deleteQuery(q)
            resourceOwner?.untrackQuery(q)
        }
        resultValid = false
        lastOccluded = false
        lastStaleReason = reason
    }

    /**
     * Issues the conservative face-region occlusion query after opaque rendering. Returns true
     * when a query was begun and ended this frame. The draw is depth-only, colour-masked, no depth
     * write, `GL_LEQUAL` against the scene depth; the drawer restores GL state afterwards.
     */
    fun issueQuery(
        faceState: FaceState,
        regionMask: RegionMaskPass,
        viewProjectionMatrix: FloatArray,
        viewportAspect: Float,
        targetFboId: Int
    ): Boolean {
        lastQueryIssued = false
        if (!enabled || targetFboId == 0) return false
        if (!faceState.isVisible || pendingQuery != 0) return false
        if (!hasActiveGl()) return false
        if (!isSupportedInCurrentContext()) return false
        val bounds = boundsScratch
        if (!regionMask.computeMaskViewBounds(FACE_OVAL_EXPR, faceState, bounds)) return false
        val cx = (bounds[0] + bounds[2]) * 0.5f
        val cy = (bounds[1] + bounds[3]) * 0.5f
        val size = maxOf(bounds[2] - bounds[0], bounds[3] - bounds[1])
        if (!size.isFinite() || size <= 0f) return false

        val queryId = backend.genQuery()
        if (queryId == 0) {
            supported = false
            supportedGeneration = frameGeneration
            return false
        }
        resourceOwner?.trackQuery(queryId)
        val issued = try {
            drawer.drawQueryMesh(faceState, viewProjectionMatrix, viewportAspect, targetFboId, queryId, backend)
        } catch (_: Throwable) {
            false
        }
        if (!issued) {
            if (hasActiveGl()) backend.deleteQuery(queryId)
            resourceOwner?.untrackQuery(queryId)
            return false
        }
        pendingQuery = queryId
        pendingGeneration = frameGeneration
        pendingCenterX = cx
        pendingCenterY = cy
        pendingSize = size
        lastQueryIssued = true
        return true
    }

    /**
     * Returns [REASON_OCCLUDED] only when the previous frame's query proved zero visible samples
     * AND the current face signature matches the queried frame; otherwise null (draw).
     */
    fun shouldSkipBeauty(faceState: FaceState, regionMask: RegionMaskPass): String? {
        if (!enabled || !resultValid || !lastOccluded) return null
        if (resultFrame != frameCounter) return null
        if (resourceOwner != null && resourceOwner.contextGeneration != resultGeneration) return null
        if (faceState.landmarks == null) return null
        val bounds = boundsScratch
        if (!regionMask.computeMaskViewBounds(FACE_OVAL_EXPR, faceState, bounds)) return null
        val cx = (bounds[0] + bounds[2]) * 0.5f
        val cy = (bounds[1] + bounds[3]) * 0.5f
        val size = maxOf(bounds[2] - bounds[0], bounds[3] - bounds[1])
        if (!size.isFinite() || size <= 0f || resultSize <= 0f) return null
        if (abs(cx - resultCenterX) > CENTER_TOLERANCE) return null
        if (abs(cy - resultCenterY) > CENTER_TOLERANCE) return null
        if (abs(size - resultSize) / resultSize > SIZE_TOLERANCE) return null
        return REASON_OCCLUDED
    }

    internal fun noteSkipped() {
        skippedBeautyPassCount++
    }

    fun onContextLost() {
        // Handles belong to the dead context: drop them without issuing GL calls.
        pendingQuery = 0
        resultValid = false
        lastOccluded = false
        resultGeneration = -1
        supported = false
        supportedGeneration = -1
        drawer.onContextLost()
    }

    fun release(resourceOwner: GlResourceOwner? = null) {
        val owner = resourceOwner ?: this.resourceOwner
        if (pendingQuery != 0) {
            if (owner != null) owner.queueDeleteQuery(pendingQuery) else if (hasActiveGl()) backend.deleteQuery(pendingQuery)
            pendingQuery = 0
        }
        drawer.release(owner)
        resultValid = false
        lastOccluded = false
    }

    private fun hasActiveGl(): Boolean = try {
        val owner = resourceOwner
        val threadOk = owner == null || owner.isCurrentThreadTheBoundGlThread()
        threadOk && backend.hasActiveGlContext()
    } catch (_: Throwable) {
        false
    }

    private fun isSupportedInCurrentContext(): Boolean {
        if (supportedGeneration == frameGeneration) return supported
        // Probe once per context generation with a throwaway query.
        val probe = try {
            backend.genQuery()
        } catch (_: Throwable) {
            0
        }
        supportedGeneration = frameGeneration
        if (probe == 0) {
            supported = false
            return false
        }
        backend.deleteQuery(probe)
        supported = true
        return true
    }
}

/**
 * GLES3 drawer for [BeautyOcclusionGate]: owns the depth-only query program/VAO/VBO/IBO (tracked
 * through [GlResourceOwner]) and draws the conservative face-region mesh inside the query.
 */
class GlOcclusionQueryDrawer(
    private val resourceOwner: GlResourceOwner?
) : OcclusionQueryDrawer {

    companion object {
        private const val REGION_EXPAND = 1.35f
        private const val REGION_Z_FACTOR = 0.95f
        private const val VS_QUERY = """#version 300 es
            layout(location = 0) in vec3 aPos;
            uniform mat4 uMVP;
            void main() {
                gl_Position = uMVP * vec4(aPos, 1.0);
            }
        """
        private const val FS_QUERY = """#version 300 es
            precision mediump float;
            out vec4 fragOut;
            void main() {
                fragOut = vec4(0.0);
            }
        """
    }

    private var program: Int = 0
    private var vao: Int = 0
    private var vbo: Int = 0
    private var ibo: Int = 0
    private val positionsScratch = FloatArray(UvRegistry.VERTEX_COUNT * 3)
    private val mvpScratch = FloatArray(16)
    private val invLandmarkScratch = FloatArray(16)
    private val rigidDeltaScratch = FloatArray(16)
    private val intScratch = IntArray(1)
    private val intScratch4 = IntArray(4)
    private val boolScratch = BooleanArray(4)
    private var vertexBuffer: ByteBuffer? = null

    override fun drawQueryMesh(
        faceState: FaceState,
        viewProjectionMatrix: FloatArray,
        viewportAspect: Float,
        targetFboId: Int,
        queryId: Int,
        backend: OcclusionQueryBackend
    ): Boolean {
        if (!ensureGlResources()) return false
        if (!buildRegionMesh(faceState, viewProjectionMatrix, viewportAspect)) return false
        val prevDrawFbo = intScratch
        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, prevDrawFbo, 0)
        val depthTestWas = GLES30.glIsEnabled(GLES30.GL_DEPTH_TEST)
        val blendWas = GLES30.glIsEnabled(GLES30.GL_BLEND)
        val cullWas = GLES30.glIsEnabled(GLES30.GL_CULL_FACE)
        GLES30.glGetIntegerv(GLES30.GL_DEPTH_FUNC, intScratch4, 0)
        val prevDepthFunc = intScratch4[0]
        GLES30.glGetBooleanv(GLES30.GL_DEPTH_WRITEMASK, boolScratch, 0)
        val prevDepthMask = boolScratch[0]
        GLES30.glGetBooleanv(GLES30.GL_COLOR_WRITEMASK, boolScratch, 0)
        val prevColorMask = booleanArrayOf(boolScratch[0], boolScratch[1], boolScratch[2], boolScratch[3])
        var ended = false
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFboId)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthFunc(GLES30.GL_LEQUAL)
            GLES30.glDepthMask(false)
            GLES30.glColorMask(false, false, false, false)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GLES30.glUseProgram(program)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uMVP"), 1, false, mvpScratch, 0)
            GLES30.glBindVertexArray(vao)
            backend.beginQuery(queryId)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, UvRegistry.INDEX_COUNT, GLES30.GL_UNSIGNED_SHORT, 0)
            backend.endQuery()
            ended = true
        } catch (_: Throwable) {
        } finally {
            try {
                GLES30.glBindVertexArray(0)
                GLES30.glColorMask(prevColorMask[0], prevColorMask[1], prevColorMask[2], prevColorMask[3])
                GLES30.glDepthMask(prevDepthMask)
                GLES30.glDepthFunc(prevDepthFunc)
                if (blendWas) GLES30.glEnable(GLES30.GL_BLEND) else GLES30.glDisable(GLES30.GL_BLEND)
                if (cullWas) GLES30.glEnable(GLES30.GL_CULL_FACE) else GLES30.glDisable(GLES30.GL_CULL_FACE)
                if (depthTestWas) GLES30.glEnable(GLES30.GL_DEPTH_TEST) else GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, prevDrawFbo[0])
            } catch (_: Throwable) {
            }
        }
        if (!ended) {
            // beginQuery succeeded but endQuery/draw failed: the drawer's caller deletes the query.
            return false
        }
        return true
    }

    override fun onContextLost() {
        program = 0
        vao = 0
        vbo = 0
        ibo = 0
    }

    override fun release(resourceOwner: GlResourceOwner?) {
        val owner = resourceOwner
        if (owner != null) {
            if (program != 0) owner.queueDeleteProgram(program)
            if (vao != 0) owner.queueDeleteVao(vao)
            if (vbo != 0) owner.queueDeleteBuffer(vbo)
            if (ibo != 0) owner.queueDeleteBuffer(ibo)
        }
        program = 0
        vao = 0
        vbo = 0
        ibo = 0
    }

    private fun ensureGlResources(): Boolean {
        if (program != 0 && vao != 0 && vbo != 0 && ibo != 0) return true
        program = createProgram(VS_QUERY, FS_QUERY)
        if (program == 0) return false
        resourceOwner?.trackProgram(program)
        val vaos = IntArray(1); GLES30.glGenVertexArrays(1, vaos, 0)
        val vbos = IntArray(1); GLES30.glGenBuffers(1, vbos, 0)
        val ibos = IntArray(1); GLES30.glGenBuffers(1, ibos, 0)
        vao = vaos[0]; vbo = vbos[0]; ibo = ibos[0]
        if (vao == 0 || vbo == 0 || ibo == 0) return false
        resourceOwner?.trackVao(vao)
        resourceOwner?.trackBuffer(vbo)
        resourceOwner?.trackBuffer(ibo)
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, UvRegistry.VERTEX_COUNT * 3 * 4, null, GLES30.GL_DYNAMIC_DRAW)
        val tris = UvRegistry.CANONICAL_TRIANGLES
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
        val sb = ByteBuffer.allocateDirect(tris.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        sb.put(tris).position(0)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, tris.size * 2, sb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 3 * 4, 0)
        GLES30.glBindVertexArray(0)
        return true
    }

    /**
     * Builds the conservative face-region mesh in camera space and its pose-corrected MVP: the
     * 468 face-mesh vertices expanded about the centroid and moved slightly toward the camera, so
     * the queried region is a superset of the beauty mask (never hides a visible pixel).
     */
    private fun buildRegionMesh(
        faceState: FaceState,
        viewProjectionMatrix: FloatArray,
        viewportAspect: Float
    ): Boolean {
        if (!FaceMeshRenderer.unprojectLandmarksToCameraSpace(
                faceState = faceState,
                viewportAspect = viewportAspect,
                pushBackFW = 0f,
                outPositions = positionsScratch,
                outBuffer = null
            )
        ) return false
        val count = UvRegistry.VERTEX_COUNT
        var cx = 0f; var cy = 0f; var cz = 0f
        for (i in 0 until count) {
            cx += positionsScratch[i * 3]
            cy += positionsScratch[i * 3 + 1]
            cz += positionsScratch[i * 3 + 2]
        }
        cx /= count; cy /= count; cz /= count
        for (i in 0 until count) {
            val b = i * 3
            positionsScratch[b] = cx + (positionsScratch[b] - cx) * REGION_EXPAND
            positionsScratch[b + 1] = cy + (positionsScratch[b + 1] - cy) * REGION_EXPAND
            positionsScratch[b + 2] = cz + (positionsScratch[b + 2] - cz) * REGION_Z_FACTOR
        }
        val bytes = count * 3 * 4
        var buf = vertexBuffer
        if (buf == null || buf.capacity() < bytes) {
            buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
            vertexBuffer = buf
        }
        buf.clear()
        val fb = buf.asFloatBuffer()
        fb.put(positionsScratch, 0, count * 3)
        fb.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, bytes, fb)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        FaceMeshRenderer.computePoseCorrectedMvp(
            viewProjectionMatrix = viewProjectionMatrix,
            faceState = faceState,
            outMvp = mvpScratch,
            scratchInvLandmark = invLandmarkScratch,
            scratchRigidDelta = rigidDeltaScratch
        )
        return true
    }

    private fun createProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }
}
